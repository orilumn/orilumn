package orilumn.reader.net

import orilumn.reader.io.Logger
import orilumn.reader.io.extractArchiveFiles
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

/** Wi-Fi 页可下载的一条源文件（书或字体），id 只在本服务内解释。 */
data class TransferFile(
    val id: String,
    val fileName: String,
    val sizeBytes: Long? = null,
)

/**
 * 通用局域网文件传输服务（common/net）：本地页的局域网分页使用。
 *
 * 与旧版简单上传/下载页不同，这里把浏览器端做成书库视图：
 * - 导入页显示服务端书库，浏览器上传后先落暂存、检查重复，再由用户确认导入；
 * - 导出页显示本次可导出的书库条目，浏览器点击下载。
 *
 * 网络服务模式可同时挂书库与字体两类内容，页面顶部提供切换；
 * 一次性的本地导入/导出仍只挂一个类型（旧构造器）。
 *
 * 页面进出即启停（`start`/`stop`）；网络服务模式下由前台服务常驻持有，
 * 页面只显示状态，不再负责启停。
 */
class FileTransferServer(
    private val uploadDirPath: String,
    private val title: String,
    private val scopes: List<TransferScope>,
    private val defaultScopeId: String = scopes.firstOrNull()?.kind?.id.orEmpty(),
) {
    init {
        require(scopes.isNotEmpty()) { "at least one transfer scope is required" }
    }

    /** 兼容旧调用：只挂一类内容的页面（无切换标签）。 */
    constructor(
        uploadDirPath: String,
        title: String,
        acceptExtensions: Set<String>,
        uploadEnabled: Boolean,
        /** 旧的直接导入回调，保留兼容；新浏览器导入走 inspect/importUploads。 */
        onUpload: (name: String, absolutePath: String) -> Unit = { _, _ -> },
        listDownloads: suspend () -> List<TransferFile> = { emptyList() },
        /** 按源 id 给真实文件路径；服务按块读盘直写响应，不把整本书读进内存。 */
        readDownload: suspend (String) -> String? = { null },
        /** 浏览器端书库/导出列表。 */
        listLibrary: suspend () -> List<TransferItem> = { emptyList() },
        /** 书库分类。 */
        listTags: suspend () -> List<TransferTag> = { emptyList() },
        /** 书库封面；返回 null 表示无封面。 */
        readCover: suspend (String) -> ByteArray? = { null },
        /** 导入前检查暂存文件与书库的关系。 */
        inspectUploads: suspend (List<String>) -> List<TransferInspectItem> = { emptyList() },
        /** 用户确认后执行导入。 */
        importUploads: suspend (List<String>, List<String>) -> TransferImportResult =
            { _, _ -> TransferImportResult() },
        /** 取消暂存文件。 */
        discardUploads: suspend (List<String>) -> Unit = {},
    ) : this(
        uploadDirPath = uploadDirPath,
        title = title,
        scopes = listOf(
            TransferScope(
                kind = TransferKind(
                    id = DEFAULT_KIND_ID,
                    label = title,
                    extensions = acceptExtensions,
                    uploadEnabled = uploadEnabled,
                ),
                listLibrary = listLibrary,
                listTags = listTags,
                readCover = readCover,
                listDownloads = listDownloads,
                readDownload = readDownload,
                inspectUploads = { paths, onProgress -> inspectUploads(paths).also { onProgress(0, paths.size) } },
                importUploads = { paths, replacePaths, onProgress -> importUploads(paths, replacePaths).also { onProgress(0, paths.size) } },
                discardUploads = discardUploads,
            ),
        ),
    )

    private val tag = "Orilumn.Wifi"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    /** 长任务进度快照：浏览器用本轮生成的 token 轮询。 */
    private val progressStates = MutableStateFlow<Map<String, TransferProgress>>(emptyMap())
    /** 下载准备任务：token -> 状态与完成后的临时成品文件。 */
    private val downloadJobs = MutableStateFlow<Map<String, DownloadJob>>(emptyMap())
    /** 正在后台运行的下载准备协程：取消下载时用它中止准备。 */
    private val downloadTasks = MutableStateFlow<Map<String, Job>>(emptyMap())
    private val crcTable = IntArray(256) { n ->
        var c = n
        repeat(8) { c = if (c and 1 != 0) 0xEDB88320.toInt() xor (c ushr 1) else c ushr 1 }
        c
    }
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 生产入口：绑定 0.0.0.0 的 [PORT] 起连续端口，返回电脑侧可开的 `"ip:port"`。 */
    fun start(): String? {
        val ip = lanIpv4()
        if (ip == null) {
            Logger.w(tag, "no lan ipv4")
            return null
        }
        for (candidate in PORT..PORT + 9) {
            val bound = runCatching { bindAndStart("0.0.0.0", candidate) }.getOrNull() ?: continue
            return "$ip:$bound"
        }
        Logger.w(tag, "bind port range $PORT..${PORT + 9} failed")
        return null
    }

    /**
     * 按指定端口启动（网络服务面板使用）：只绑这一个端口，不向后找空缺，
     * 端口被占用时由调用方提示读者换端口或点“随机”。
     */
    fun startOn(port: Int): StartResult {
        val ip = lanIpv4()
        if (ip == null) {
            Logger.w(tag, "no lan ipv4")
            return StartResult.NoLan
        }
        val bound = runCatching { bindAndStart("0.0.0.0", port) }.getOrNull()
            ?: return StartResult.PortUnavailable
        return StartResult.Ok("$ip:$bound")
    }

    /** 指定端口启动的结果：成功给地址，失败区分“没有局域网”和“端口不可用”。 */
    sealed interface StartResult {
        data class Ok(val address: String) : StartResult
        data object NoLan : StartResult
        data object PortUnavailable : StartResult
    }

    /** 绑定并启动（单测用 `bindAndStart("127.0.0.1", 0)` 避开局域网依赖）。 */
    fun bindAndStart(host: String, port: Int): Int {
        runCatching { server?.stop(0, 500) }
        server = null
        val eng = embeddedServer(CIO, port = port, host = host) { module() }
        eng.start(wait = false)
        server = eng
        FileSystem.SYSTEM.createDirectories(uploadDirPath.toPath())
        if (port != 0) return port
        return runBlocking {
            repeat(100) {
                val actual = eng.engine.resolvedConnectors().firstOrNull()?.port ?: 0
                if (actual != 0) return@runBlocking actual
                delay(20)
            }
            port
        }
    }

    /** 停服并清空暂存目录。 */
    fun stop() {
        runCatching { server?.stop(0, 500) }
        server = null
        runCatching { jobScope.cancel() }
        jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        downloadTasks.value = emptyMap()
        downloadJobs.value = emptyMap()
        runCatching {
            val fs = FileSystem.SYSTEM
            fs.listOrNull(uploadDirPath.toPath())?.forEach { runCatching { fs.delete(it) } }
        }
    }

    private fun scopeOf(kindId: String?): TransferScope =
        scopes.firstOrNull { it.kind.id == kindId }
            ?: scopes.firstOrNull { it.kind.id == defaultScopeId }
            ?: scopes.first()

    private fun ApplicationCall.scope(): TransferScope =
        scopeOf(request.queryParameters["kind"])

    private fun setDownloadJob(token: String, job: DownloadJob) {
        val now = System.currentTimeMillis()
        val current = downloadJobs.value
        val expired = current.filterValues {
            it.status.state != "preparing" && now - it.atMillis > DOWNLOAD_STATUS_TTL_MS
        }
        expired.values.forEach { old ->
            old.filePath?.let { p -> runCatching { FileSystem.SYSTEM.delete(p.toPath()) } }
        }
        val previous = current[token]
        if (previous != null && previous.filePath != job.filePath) {
            previous.filePath?.let { p -> runCatching { FileSystem.SYSTEM.delete(p.toPath()) } }
        }
        downloadJobs.update { it - expired.keys + (token to job) }
    }

    private fun updateDownloadStatus(token: String, transform: (TransferDownloadStatus) -> TransferDownloadStatus) {
        val now = System.currentTimeMillis()
        downloadJobs.update { map ->
            val job = map[token] ?: return@update map
            if (job.status.state != "preparing") return@update map
            map + (token to job.copy(status = transform(job.status), atMillis = now))
        }
    }

    /** 用户取消后：标记任务为 canceled、删掉临时成品，并中止仍在运行的准备协程。 */
    private fun cancelDownloadJob(token: String): TransferDownloadStatus? {
        val job = downloadJobs.value[token] ?: return null
        if (job.status.state != "preparing") return job.status
        runCatching { downloadTasks.value[token]?.cancel() }
        downloadTasks.update { it - token }
        val previous = job.status
        val canceled = TransferDownloadStatus(
            state = "canceled",
            step = "已取消下载",
            message = "已取消下载",
            done = previous.done,
            total = previous.total,
            itemIndex = previous.itemIndex,
            itemCount = previous.itemCount,
        )
        setDownloadJob(
            token,
            job.copy(
                status = canceled,
                filePath = null,
                fileName = null,
                atMillis = System.currentTimeMillis(),
            ),
        )
        return canceled
    }

    private fun failDownloadJob(token: String, tempPath: String?, message: String) {
        if (tempPath != null) runCatching { FileSystem.SYSTEM.delete(tempPath.toPath()) }
        val previous = downloadJobs.value[token]?.status
        if (previous == null || previous.state == "canceled") return
        setDownloadJob(
            token,
            DownloadJob(
                status = TransferDownloadStatus(
                    state = "failed",
                    step = message,
                    message = message,
                    done = previous.done,
                    total = 100,
                    itemIndex = previous.itemIndex,
                    itemCount = previous.itemCount,
                ),
                atMillis = System.currentTimeMillis(),
            ),
        )
    }

    private fun finishDownloadJob(token: String, job: DownloadJob) {
        val current = downloadJobs.value[token]?.status
        if (current == null || current.state == "canceled") {
            job.filePath?.let { p -> runCatching { FileSystem.SYSTEM.delete(p.toPath()) } }
            return
        }
        val count = job.status.itemCount
        setDownloadJob(
            token,
            job.copy(
                status = TransferDownloadStatus(
                    state = "ready",
                    step = "准备完成",
                    done = 100,
                    total = 100,
                    itemIndex = if (count > 0) count else job.status.itemIndex,
                    itemCount = count,
                ),
                atMillis = System.currentTimeMillis(),
            ),
        )
    }

    /** 后台把一次下载准备成临时成品：单本走导出/读取，多选打 ZIP；完成后状态切到 ready。 */
    private suspend fun prepareDownloadJob(
        scope: TransferScope,
        token: String,
        job: DownloadJob,
        ids: List<String>,
        asZip: Boolean,
    ) {
        val tempPath = job.filePath ?: return
        try {
            FileSystem.SYSTEM.sink(tempPath.toPath()).buffer().use { sink ->
                if (asZip) {
                    val catalog = scope.listDownloads().associateBy { it.id }
                    val entries = ids.mapNotNull { catalog[it] }
                    if (entries.isEmpty()) throw IllegalStateException("没有可下载的条目")
                    writeZip(
                        scope = scope,
                        entries = entries,
                        write = { bytes, offset, length -> sink.write(bytes, offset, length) },
                        onEntryStart = { index, count, name ->
                            val label = name.substringBeforeLast('.', name)
                            updateDownloadStatus(token) {
                                it.copy(
                                    step = "正在准备《$label》…",
                                    done = 0,
                                    total = 100,
                                    itemIndex = index + 1,
                                    itemCount = count,
                                )
                            }
                        },
                        onPrepareProgress = { index, count, name, stage, done, total ->
                            val label = name.substringBeforeLast('.', name)
                            val (step, rawPct) = downloadStageProgress(label, stage, done, total, sawWork = false)
                            val pct = (rawPct / 100.0 * 75.0).toInt().coerceIn(0, 74)
                            updateDownloadStatus(token) {
                                it.copy(
                                    step = step,
                                    done = pct,
                                    total = 100,
                                    itemIndex = index + 1,
                                    itemCount = count,
                                )
                            }
                        },
                        onPackProgress = { index, count, name, fraction ->
                            val pct = (75.0 + fraction.coerceIn(0.0, 1.0) * 24.0).toInt().coerceIn(75, 99)
                            updateDownloadStatus(token) {
                                it.copy(
                                    step = "正在打包（${index + 1}/$count）：$name",
                                    done = pct,
                                    total = 100,
                                    itemIndex = index + 1,
                                    itemCount = count,
                                )
                            }
                        },
                    )
                } else {
                    val meta = scope.listDownloads().firstOrNull { it.id == ids[0] }
                        ?: throw IllegalStateException("文件不存在或已被移除")
                    prepareSingle(scope, token, meta) { bytes, offset, length ->
                        sink.write(bytes, offset, length)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            finishDownloadJob(token, job)
        } catch (e: CancellationException) {
            runCatching { FileSystem.SYSTEM.delete(tempPath.toPath()) }
            throw e
        } catch (t: Throwable) {
            failDownloadJob(token, tempPath, t.message ?: "下载失败")
        }
    }

    private fun downloadStageProgress(
        label: String,
        stage: TransferDownloadStage,
        done: Long,
        total: Long,
        sawWork: Boolean,
    ): Pair<String, Double> {
        val ratio = if (total > 0) (done.toDouble() / total.toDouble()).coerceIn(0.0, 1.0) else 0.0
        return when (stage) {
            TransferDownloadStage.Prepare -> "正在准备《$label》…" to 5.0
            TransferDownloadStage.Bake -> "正在烘焙修订《$label》（$done/$total）" to (10.0 + 50.0 * ratio)
            TransferDownloadStage.Package -> "正在打包《$label》（$done/$total）" to (60.0 + 30.0 * ratio)
            TransferDownloadStage.Copy -> "正在准备《$label》…" to
                if (sawWork) 90.0 + 9.0 * ratio else 99.0 * ratio
        }
    }

    private suspend fun prepareSingle(
        scope: TransferScope,
        token: String,
        meta: TransferFile,
        write: (ByteArray, Int, Int) -> Unit,
    ) {
        val label = meta.fileName.substringBeforeLast('.', meta.fileName)
        currentCoroutineContext().ensureActive()
        val stream = scope.streamDownload
        if (stream != null) {
            var sawWork = false
            var lastPct = 0
            val onProgress: (TransferDownloadStage, Long, Long) -> Unit = { stage, done, total ->
                if (stage != TransferDownloadStage.Prepare && stage != TransferDownloadStage.Copy) sawWork = true
                val (step, rawPct) = downloadStageProgress(label, stage, done, total, sawWork)
                val pct = maxOf(lastPct, rawPct.toInt().coerceIn(0, 99))
                lastPct = pct
                updateDownloadStatus(token) {
                    it.copy(step = step, done = pct, total = 100, itemIndex = 1, itemCount = 1)
                }
            }
            val ok = stream(meta.id, { chunk -> if (chunk.isNotEmpty()) write(chunk, 0, chunk.size) }, onProgress)
            currentCoroutineContext().ensureActive()
            if (!ok) throw IllegalStateException("文件不存在或已被移除")
        } else {
            val path = scope.readDownload(meta.id) ?: throw IllegalStateException("文件不存在或已被移除")
            val source = FileSystem.SYSTEM.source(path.toPath()).buffer()
            try {
                val sourceSize = runCatching { FileSystem.SYSTEM.metadataOrNull(path.toPath())?.size ?: 0L }.getOrDefault(0L)
                var doneBytes = 0L
                val buf = ByteArray(STREAM_BUF)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = source.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        write(buf, 0, n)
                        doneBytes += n
                        val pct = if (sourceSize > 0) {
                            (doneBytes.toDouble() / sourceSize * 99).toInt().coerceIn(0, 99)
                        } else {
                            99
                        }
                        updateDownloadStatus(token) {
                            it.copy(step = "正在准备《$label》…", done = pct, total = 100, itemIndex = 1, itemCount = 1)
                        }
                    }
                }
            } finally {
                runCatching { source.close() }
            }
        }
    }

    private fun Application.module() {
        routing {
            // 书库会随应用内的导入不断变化：页面与列表接口一律禁用缓存，
            // 否则浏览器重载时可能拿回旧的 HTML/JSON，刚导入的书一直不出现。
            get("/") {
                call.response.header("Cache-Control", "no-store")
                call.respondText(page(), ContentType.Text.Html)
            }
            get("/api/library") {
                call.response.header("Cache-Control", "no-store")
                val scope = call.scope()
                val items = runCatching { scope.listLibrary() }.getOrDefault(emptyList())
                call.respondText(json.encodeToString(items), ContentType.Application.Json)
            }
            get("/api/tags") {
                call.response.header("Cache-Control", "no-store")
                val scope = call.scope()
                val tags = runCatching { scope.listTags() }.getOrDefault(emptyList())
                call.respondText(json.encodeToString(tags), ContentType.Application.Json)
            }
            get("/api/cover/{id}") {
                val scope = call.scope()
                val id = call.parameters["id"] ?: ""
                val bytes = runCatching { scope.readCover(id) }.getOrNull()
                if (bytes == null || bytes.isEmpty()) {
                    call.respondText("not found", status = HttpStatusCode.NotFound)
                    return@get
                }
                call.respondBytes(bytes, ContentType.Image.JPEG)
            }
            post("/api/upload") {
                val scope = call.scope()
                if (!scope.kind.uploadEnabled) {
                    call.respondText("{\"error\":\"当前任务仅支持下载，不支持上传\"}", ContentType.Application.Json, HttpStatusCode.Forbidden)
                    return@post
                }
                val raw = call.request.queryParameters["name"] ?: ""
                val sanitized = FontUploadServer.sanitizeFileName(raw)
                val ext = sanitized.substringAfterLast('.', "").lowercase()
                val fileExts = scope.kind.extensions.map { it.lowercase() }.toSet()
                val archiveExts = scope.kind.archiveExtensions.map { it.lowercase() }.toSet()
                if (ext !in fileExts && ext !in archiveExts) {
                    call.respondText("{\"error\":\"不支持的文件格式：.$ext\"}", ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@post
                }
                val target = uniqueTarget(sanitized, fileExts + archiveExts)
                val size = runCatching { streamToFile(call.receiveChannel(), target.toString()) }.getOrDefault(-1)
                if (size <= 0) {
                    runCatching { FileSystem.SYSTEM.delete(target) }
                    call.respondText("{\"error\":\"文件上传失败，请重试\"}", ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@post
                }
                if (ext in archiveExts) {
                    val extracted = runCatching {
                        extractArchiveEntries(target, fileExts, uploadDirPath.toPath())
                    }
                    runCatching { FileSystem.SYSTEM.delete(target) }
                    val items = extracted.getOrNull()
                    if (items == null) {
                        call.respondText("{\"error\":\"压缩包无法读取\"}", ContentType.Application.Json, HttpStatusCode.BadRequest)
                        return@post
                    }
                    if (items.isEmpty()) {
                        val want = fileExts.sorted().joinToString("/") { ".$it" }
                        call.respondText(
                            "{\"error\":\"压缩包中没有可导入的 $want 文件\"}",
                            ContentType.Application.Json,
                            HttpStatusCode.BadRequest,
                        )
                        return@post
                    }
                    Logger.i(tag, "received archive ${target.name} (${size}B) -> ${items.size} files")
                    call.respondText(json.encodeToString(TransferStagedBatch(items)), ContentType.Application.Json)
                    return@post
                }
                Logger.i(tag, "received ${target.name} (${size}B)")
                val staged = TransferStagedItem(path = target.toString(), name = target.name, sizeBytes = size)
                call.respondText(json.encodeToString(staged), ContentType.Application.Json)
            }
            get("/api/progress") {
                call.response.header("Cache-Control", "no-store")
                val token = call.request.queryParameters["token"].orEmpty()
                val snapshot = progressStates.value[token] ?: TransferProgress()
                call.respondText(json.encodeToString(snapshot), ContentType.Application.Json)
            }
            get("/api/download-status") {
                call.response.header("Cache-Control", "no-store")
                val token = call.request.queryParameters["token"].orEmpty()
                val status = downloadJobs.value[token]?.status
                    ?: TransferDownloadStatus(
                        state = "unknown",
                        step = "下载任务不存在或已过期",
                        message = "下载任务不存在或已过期",
                    )
                call.respondText(json.encodeToString(status), ContentType.Application.Json)
            }
            post("/api/download-prepare") {
                val scope = call.scope()
                val req = runCatching { json.decodeFromString<TransferPrepareRequest>(call.receiveText()) }
                    .getOrDefault(TransferPrepareRequest())
                val token = req.token.trim()
                if (token.isEmpty()) {
                    call.respondText(
                        "{\"error\":\"缺少下载任务标识\"}",
                        ContentType.Application.Json,
                        HttpStatusCode.BadRequest,
                    )
                    return@post
                }
                if (downloadJobs.value[token]?.status?.state == "preparing") {
                    call.respondText(
                        "{\"error\":\"该下载任务正在处理\"}",
                        ContentType.Application.Json,
                        HttpStatusCode.Conflict,
                    )
                    return@post
                }
                val catalog = scope.listDownloads().associateBy { it.id }
                val ids = req.ids.map { it.trim() }.filter { it in catalog }.distinct()
                if (ids.isEmpty()) {
                    call.respondText(
                        "{\"error\":\"没有可下载的条目\"}",
                        ContentType.Application.Json,
                        HttpStatusCode.BadRequest,
                    )
                    return@post
                }
                val asZip = req.zip || ids.size > 1
                val first = catalog.getValue(ids[0])
                val fileName = if (asZip) "${scope.kind.label}.zip" else first.fileName
                val tempDir = uploadDirPath.toPath()
                FileSystem.SYSTEM.createDirectories(tempDir)
                val tempPath = (tempDir / ("download-" + System.nanoTime() + ".tmp")).toString()
                val step = if (asZip) {
                    "正在准备打包下载（${ids.size} ${scope.kind.itemUnit}）…"
                } else {
                    "正在准备《${first.fileName.substringBeforeLast('.', first.fileName)}》…"
                }
                val initial = TransferDownloadStatus(
                    state = "preparing",
                    step = step,
                    done = 0,
                    total = 100,
                    itemIndex = 1,
                    itemCount = ids.size,
                )
                val job = DownloadJob(
                    status = initial,
                    filePath = tempPath,
                    fileName = fileName,
                    atMillis = System.currentTimeMillis(),
                )
                setDownloadJob(token, job)
                val task = jobScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        prepareDownloadJob(scope, token, job, ids, asZip)
                    } finally {
                        downloadTasks.update { it - token }
                    }
                }
                downloadTasks.update { it + (token to task) }
                task.start()
                call.respondText(json.encodeToString(initial), ContentType.Application.Json)
            }
            post("/api/download-cancel") {
                call.response.header("Cache-Control", "no-store")
                val token = call.request.queryParameters["token"].orEmpty().trim()
                if (token.isEmpty()) {
                    call.respondText(
                        "{\"error\":\"缺少下载任务标识\"}",
                        ContentType.Application.Json,
                        HttpStatusCode.BadRequest,
                    )
                    return@post
                }
                val status = cancelDownloadJob(token)
                if (status == null) {
                    call.respondText(
                        "{\"error\":\"下载任务不存在或已过期\"}",
                        ContentType.Application.Json,
                        HttpStatusCode.NotFound,
                    )
                    return@post
                }
                call.respondText(json.encodeToString(status), ContentType.Application.Json)
            }
            get("/download-ready/{token}") {
                val token = call.parameters["token"].orEmpty()
                val job = downloadJobs.value[token]
                if (job == null) {
                    call.respondText("下载任务不存在或已过期", status = HttpStatusCode.NotFound)
                    return@get
                }
                if (job.status.state == "preparing") {
                    call.respondText("文件仍在准备中", status = HttpStatusCode.Conflict)
                    return@get
                }
                val filePath = job.filePath
                val fileName = job.fileName
                if (job.status.state != "ready" || filePath == null || fileName == null) {
                    call.respondText(job.status.message ?: "下载失败", status = HttpStatusCode.NotFound)
                    return@get
                }
                val path = filePath.toPath()
                if (!FileSystem.SYSTEM.exists(path)) {
                    call.respondText("文件不存在或已被移除", status = HttpStatusCode.NotFound)
                    return@get
                }
                val encoded = encodeFileName(fileName)
                val ext = fileName.substringAfterLast('.', "bin").filter { it.isLetterOrDigit() }.ifBlank { "bin" }
                val fallback = asciiFallbackName(fileName, ext)
                call.response.header("Cache-Control", "no-store")
                call.response.header(
                    "Content-Disposition",
                    "attachment; filename*=UTF-8''$encoded; filename=\"$fallback\"",
                )
                val size = runCatching { FileSystem.SYSTEM.metadataOrNull(path)?.size ?: 0L }.getOrDefault(0L)
                call.respondBytesWriter(
                    contentType = ContentType.Application.OctetStream,
                    status = HttpStatusCode.OK,
                    contentLength = size,
                ) {
                    val source = FileSystem.SYSTEM.source(path).buffer()
                    try {
                        val buf = ByteArray(STREAM_BUF)
                        while (true) {
                            val n = source.read(buf)
                            if (n < 0) break
                            if (n > 0) writeFully(buf, 0, n)
                        }
                        flush()
                    } finally {
                        runCatching { source.close() }
                    }
                }
            }
            post("/api/inspect") {
                val scope = call.scope()
                if (!scope.kind.uploadEnabled) {
                    call.respondText("{\"error\":\"当前任务仅支持下载，不支持上传\"}", ContentType.Application.Json, HttpStatusCode.Forbidden)
                    return@post
                }
                val token = call.request.queryParameters["token"]
                val req = runCatching { json.decodeFromString<TransferImportRequest>(call.receiveText()) }
                    .getOrDefault(TransferImportRequest())
                val items = runCatching {
                    scope.inspectUploads(req.paths) { done, total ->
                        token?.let { key ->
                            progressStates.update { it + (key to TransferProgress(done, total)) }
                        }
                    }
                }.getOrDefault(emptyList())
                token?.let { key -> progressStates.update { it - key } }
                call.respondText(json.encodeToString(TransferInspectResult(items)), ContentType.Application.Json)
            }
            post("/api/import") {
                val scope = call.scope()
                if (!scope.kind.uploadEnabled) {
                    call.respondText("{\"error\":\"当前任务仅支持下载，不支持上传\"}", ContentType.Application.Json, HttpStatusCode.Forbidden)
                    return@post
                }
                val token = call.request.queryParameters["token"]
                val req = runCatching { json.decodeFromString<TransferImportRequest>(call.receiveText()) }
                    .getOrDefault(TransferImportRequest())
                val result = runCatching {
                    scope.importUploads(req.paths, req.replacePaths) { done, total ->
                        token?.let { key ->
                            progressStates.update { it + (key to TransferProgress(done, total)) }
                        }
                    }
                }.getOrElse { TransferImportResult(failed = req.paths.size, note = it.message) }
                token?.let { key -> progressStates.update { it - key } }
                call.respondText(json.encodeToString(result), ContentType.Application.Json)
            }
            post("/api/discard") {
                val scope = call.scope()
                val req = runCatching { json.decodeFromString<TransferImportRequest>(call.receiveText()) }
                    .getOrDefault(TransferImportRequest())
                runCatching { scope.discardUploads(req.paths) }
                call.respondText("{}", ContentType.Application.Json)
            }
            post("/api/delete") {
                val scope = call.scope()
                if (!scope.kind.deletable) {
                    call.respondText(
                        "{\"error\":\"当前列表不支持删除\"}",
                        ContentType.Application.Json,
                        HttpStatusCode.Forbidden,
                    )
                    return@post
                }
                val req = runCatching { json.decodeFromString<TransferDeleteRequest>(call.receiveText()) }
                    .getOrDefault(TransferDeleteRequest())
                val ids = req.ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (ids.isEmpty()) {
                    call.respondText(
                        "{\"error\":\"缺少要删除的条目\"}",
                        ContentType.Application.Json,
                        HttpStatusCode.BadRequest,
                    )
                    return@post
                }
                val deleted = ids.count { id -> runCatching { scope.deleteItem(id) }.getOrDefault(false) }
                if (deleted == 0) {
                    call.respondText(
                        "{\"error\":\"条目不存在或不能删除\"}",
                        ContentType.Application.Json,
                        HttpStatusCode.NotFound,
                    )
                    return@post
                }
                call.respondText(
                    json.encodeToString(TransferDeleteResult(deleted = deleted)),
                    ContentType.Application.Json,
                )
            }
            // 下载中转页：由 `sandbox="allow-scripts allow-downloads"` 的 iframe 加载（不透明源），
            // 收到页面递来的下载地址后直接点一个 `<a download>`，由浏览器自己下载。
            // 这样既不会把局域网 HTTP 下载当成「不安全下载」拦掉，也不用先把整本书读进内存。
            get("/api/dl-helper") {
                call.respondText(downloadHelperPage(), ContentType.Text.Html)
            }
            // 浏览器拖出：拖拽开始时只能同步给出一个下载地址，无法等待 progressively 准备；
            // 单本直接流式返回，多本按 store ZIP 流式打包，由浏览器交给系统文件管理器落盘。
            get("/api/drag-download") {
                val scope = call.scope()
                val ids = call.request.queryParameters["ids"].orEmpty()
                    .split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                val catalog = scope.listDownloads().associateBy { it.id }
                val entries = ids.mapNotNull { catalog[it] }
                if (entries.isEmpty()) {
                    call.respondText("文件不存在或已被移除", status = HttpStatusCode.NotFound)
                    return@get
                }
                val asZip = entries.size > 1
                val fileName = if (asZip) "${scope.kind.label}.zip" else entries[0].fileName
                val encoded = encodeFileName(fileName)
                val ext = fileName.substringAfterLast('.', "bin").filter { it.isLetterOrDigit() }.ifBlank { "bin" }
                val fallback = asciiFallbackName(fileName, ext)
                call.response.header("Cache-Control", "no-store")
                call.response.header(
                    "Content-Disposition",
                    "attachment; filename*=UTF-8''$encoded; filename=\"$fallback\"",
                )
                call.respondBytesWriter(
                    contentType = ContentType.Application.OctetStream,
                    status = HttpStatusCode.OK,
                    contentLength = null,
                ) {
                    if (asZip) {
                        val chunks = Channel<ByteArray>(4)
                        coroutineScope {
                            val producer = launch(Dispatchers.IO) {
                                try {
                                    writeZip(
                                        scope = scope,
                                        entries = entries,
                                        write = { bytes, offset, length ->
                                            if (length > 0) runBlocking {
                                                chunks.send(bytes.copyOfRange(offset, offset + length))
                                            }
                                        },
                                    )
                                    chunks.close()
                                } catch (t: Throwable) {
                                    chunks.close(t)
                                }
                            }
                            try {
                                for (chunk in chunks) {
                                    writeFully(chunk, 0, chunk.size)
                                    flush()
                                }
                            } finally {
                                producer.cancel()
                            }
                        }
                    } else {
                        val meta = entries[0]
                        val path = if (scope.prepareDownload != null) {
                            runCatching {
                                scope.prepareDownload.invoke(meta.id) { _, _, _ -> }
                            }.getOrNull()
                        } else {
                            runCatching { scope.readDownload(meta.id) }.getOrNull()
                        }
                        if (path != null) {
                            val source = FileSystem.SYSTEM.source(path.toPath()).buffer()
                            try {
                                val buf = ByteArray(STREAM_BUF)
                                while (true) {
                                    val n = source.read(buf)
                                    if (n < 0) break
                                    if (n > 0) writeFully(buf, 0, n)
                                }
                            } finally {
                                runCatching { source.close() }
                            }
                        } else if (scope.streamDownload != null) {
                            val stream = scope.streamDownload
                            val chunks = Channel<ByteArray>(4)
                            coroutineScope {
                                val producer = launch(Dispatchers.Default) {
                                    try {
                                        val ok = stream(meta.id, { chunk ->
                                            if (chunk.isNotEmpty()) runBlocking { chunks.send(chunk) }
                                        }, { _, _, _ -> })
                                        if (ok) chunks.close() else chunks.close(IllegalStateException("文件不存在或已被移除"))
                                    } catch (t: Throwable) {
                                        chunks.close(t)
                                    }
                                }
                                try {
                                    for (chunk in chunks) writeFully(chunk, 0, chunk.size)
                                } finally {
                                    producer.cancel()
                                }
                            }
                        }
                    }
                    flush()
                }
            }
            // 兼容旧直链：页面下载已改走 prepare/ready，这里保留直接读源文件的能力。
            get("/download/{id}") {
                val scope = call.scope()
                val id = call.parameters["id"] ?: ""
                val meta = scope.listDownloads().firstOrNull { it.id == id }
                if (meta == null) {
                    call.respondText("文件不存在或已被移除", status = HttpStatusCode.NotFound)
                    return@get
                }
                val encoded = encodeFileName(meta.fileName)
                val ext = meta.fileName.substringAfterLast('.', "bin").filter { it.isLetterOrDigit() }.ifBlank { "bin" }
                val fallback = asciiFallbackName(meta.fileName, ext)
                call.response.header(
                    "Content-Disposition",
                    "attachment; filename*=UTF-8''$encoded; filename=\"$fallback\"",
                )
                call.respondBytesWriter(
                    contentType = ContentType.Application.OctetStream,
                    status = HttpStatusCode.OK,
                    contentLength = null,
                ) {
                    flush()
                    val stream = scope.streamDownload
                    if (stream != null) {
                        val chunks = Channel<ByteArray>(4)
                        coroutineScope {
                            val producer = launch(Dispatchers.Default) {
                                try {
                                    val ok = stream(meta.id, { chunk ->
                                        if (chunk.isNotEmpty()) runBlocking { chunks.send(chunk) }
                                    }, { _, _, _ -> })
                                    if (ok) chunks.close() else chunks.close(IllegalStateException("文件不存在或已被移除"))
                                } catch (t: Throwable) {
                                    chunks.close(t)
                                }
                            }
                            try {
                                for (chunk in chunks) {
                                    writeFully(chunk, 0, chunk.size)
                                    flush()
                                }
                            } finally {
                                producer.cancel()
                            }
                        }
                        return@respondBytesWriter
                    }
                    val path = runCatching { scope.readDownload(meta.id) }.getOrNull()
                        ?: return@respondBytesWriter
                    val source = FileSystem.SYSTEM.source(path.toPath()).buffer()
                    try {
                        val buf = ByteArray(STREAM_BUF)
                        while (true) {
                            val n = source.read(buf)
                            if (n < 0) break
                            if (n > 0) writeFully(buf, 0, n)
                        }
                    } finally {
                        runCatching { source.close() }
                    }
                }
            }
        }
    }


    /**
     * 解开上传的压缩包，只提取扩展名在 [allowedExtensions] 内的文件到暂存目录。
     * 不支持的文件、目录与系统垃圾条目静默跳过；同名条目自动加序号。失败时清掉本次已写出的半成品。
     */
    private fun extractArchiveEntries(
        archive: okio.Path,
        allowedExtensions: Set<String>,
        uploadDir: okio.Path,
    ): List<TransferStagedItem> =
        extractArchiveFiles(archive.toString(), uploadDir.toString(), allowedExtensions).map {
            TransferStagedItem(path = it.path, name = it.name, sizeBytes = it.sizeBytes)
        }

    private fun uniqueTarget(sanitized: String, extensions: Set<String>): okio.Path {
        val fs = FileSystem.SYSTEM
        val base = sanitized.ifBlank { "upload.${extensions.firstOrNull() ?: "bin"}" }
        val dir = uploadDirPath.toPath()
        fs.createDirectories(dir)
        var candidate = dir / base
        var n = 1
        while (fs.exists(candidate)) {
            val stem = base.substringBeforeLast('.', base)
            val ext = base.substringAfterLast('.', "")
            candidate = dir / "$stem-$n.$ext"
            n++
        }
        return candidate
    }

    private suspend fun streamToFile(channel: ByteReadChannel, absolutePath: String): Long {
        var size = 0L
        val buf = ByteArray(STREAM_BUF)
        FileSystem.SYSTEM.sink(absolutePath.toPath()).buffer().use { sink ->
            while (true) {
                val n = channel.readAvailable(buf)
                if (n < 0) break
                if (n == 0) continue
                sink.write(buf, 0, n)
                size += n
            }
        }
        return size
    }

    /**
     * 写出无压缩 ZIP（store）：逐本准备源文件并立即写入压缩包，边读边写，不把整批书读进内存。
     * 每本的准备阶段、准备进度与打包进度分别回调，网页据此显示「当前书百分比 + 第 n/N 本」两条进度。
     */
    private suspend fun writeZip(
        scope: TransferScope,
        entries: List<TransferFile>,
        write: (ByteArray, Int, Int) -> Unit,
        onEntryStart: (index: Int, count: Int, name: String) -> Unit = { _, _, _ -> },
        onPrepareProgress: (
            index: Int,
            count: Int,
            name: String,
            stage: TransferDownloadStage,
            done: Long,
            total: Long,
        ) -> Unit = { _, _, _, _, _, _ -> },
        onPackProgress: (index: Int, count: Int, name: String, fraction: Double) -> Unit = { _, _, _, _ -> },
    ) {
        val fs = FileSystem.SYSTEM
        val prepare = scope.prepareDownload
        val count = entries.size
        var bytesWritten = 0L
        val central = ArrayList<ZipCentralEntry>()
        for ((index, meta) in entries.withIndex()) {
            currentCoroutineContext().ensureActive()
            val name = meta.fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "download" }
            onEntryStart(index, count, name)
            val path = if (prepare != null) {
                runCatching {
                    prepare(meta.id) { stage, done, total ->
                        onPrepareProgress(index, count, name, stage, done, total)
                    }
                }.getOrNull()
            } else {
                runCatching { scope.readDownload(meta.id) }.getOrNull()
            } ?: throw IllegalStateException("文件不存在：${meta.fileName}")
            currentCoroutineContext().ensureActive()
            val size = runCatching { fs.metadataOrNull(path.toPath())?.size ?: 0L }.getOrDefault(0L)
            val packWork = maxOf(size, 1L) * 2
            var packDone = 0L
            val nameBytes = name.encodeToByteArray()
            val offset = bytesWritten
            // 先过一遍算出 CRC 与长度，再写标准 store 条目（不带 data descriptor，
            // 兼容 Windows/Java 等只接受 deflated 数据描述符的解压器）。
            var crc = 0
            var entrySize = 0L
            val check = fs.source(path.toPath()).buffer()
            try {
                val buf = ByteArray(STREAM_BUF)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = check.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        crc = crc32Update(crc, buf, n)
                        entrySize += n
                        packDone += n
                        onPackProgress(index, count, name, packDone.toDouble() / packWork)
                    }
                }
                if (entrySize == 0L) {
                    packDone += 1
                    onPackProgress(index, count, name, packDone.toDouble() / packWork)
                }
            } finally {
                runCatching { check.close() }
            }
            val local = ByteArray(30 + nameBytes.size)
            local.putLe32(0, 0x04034b50L)
            local.putLe16(4, 20)
            local.putLe16(6, 0x0800)
            local.putLe16(8, 0)
            local.putLe16(10, 0)
            local.putLe16(12, 0x21)
            local.putLe32(14, crc.toLong() and 0xFFFFFFFFL)
            local.putLe32(18, entrySize)
            local.putLe32(22, entrySize)
            local.putLe16(26, nameBytes.size)
            local.putLe16(28, 0)
            nameBytes.copyInto(local, 30)
            write(local, 0, local.size)
            bytesWritten += local.size
            val source = fs.source(path.toPath()).buffer()
            try {
                val buf = ByteArray(STREAM_BUF)
                var wrote = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = source.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        write(buf, 0, n)
                        bytesWritten += n
                        wrote += n
                        packDone += n
                        onPackProgress(index, count, name, packDone.toDouble() / packWork)
                    }
                }
                if (wrote == 0L) {
                    packDone += 1
                    onPackProgress(index, count, name, packDone.toDouble() / packWork)
                }
            } finally {
                runCatching { source.close() }
            }
            central += ZipCentralEntry(nameBytes, crc, entrySize, offset)
        }
        val cdOffset = bytesWritten
        var cdSize = 0L
        for (e in central) {
            val h = ByteArray(46 + e.name.size)
            h.putLe32(0, 0x02014b50L)
            h.putLe16(4, 20)
            h.putLe16(6, 20)
            h.putLe16(8, 0x0800)
            h.putLe16(10, 0)
            h.putLe16(12, 0)
            h.putLe16(14, 0x21)
            h.putLe32(16, e.crc.toLong() and 0xFFFFFFFFL)
            h.putLe32(20, e.size)
            h.putLe32(24, e.size)
            h.putLe16(28, e.name.size)
            h.putLe16(30, 0)
            h.putLe16(32, 0)
            h.putLe16(34, 0)
            h.putLe16(36, 0)
            h.putLe32(38, 0L)
            h.putLe32(42, e.offset)
            e.name.copyInto(h, 46)
            write(h, 0, h.size)
            cdSize += h.size
            bytesWritten += h.size
        }
        val end = ByteArray(22)
        end.putLe32(0, 0x06054b50L)
        end.putLe16(4, 0)
        end.putLe16(6, 0)
        end.putLe16(8, central.size)
        end.putLe16(10, central.size)
        end.putLe32(12, cdSize)
        end.putLe32(16, cdOffset)
        end.putLe16(20, 0)
        write(end, 0, end.size)
    }

    private fun crc32Update(prev: Int, data: ByteArray, len: Int): Int {
        var c = prev.inv()
        for (i in 0 until len) {
            c = crcTable[(c xor (data[i].toInt() and 0xFF)) and 0xFF] xor (c ushr 8)
        }
        return c.inv()
    }

    private suspend fun page(): String {
        val defaultScope = scopes.firstOrNull { it.kind.id == defaultScopeId } ?: scopes.first()
        val items = runCatching { defaultScope.listLibrary() }.getOrDefault(emptyList())
        val tags = runCatching { defaultScope.listTags() }.getOrDefault(emptyList())
        val initial = json.encodeToString(items).replace("</", "<\\/")
        val initialTags = json.encodeToString(tags).replace("</", "<\\/")
        val kindMetas = scopes.map {
            TransferKindMeta(
                id = it.kind.id,
                label = it.kind.label,
                extensions = it.kind.extensions.map(String::lowercase).sorted(),
                archives = it.kind.archiveExtensions.map(String::lowercase).sorted(),
                upload = it.kind.uploadEnabled,
                categories = it.kind.categories,
                itemUnit = it.kind.itemUnit,
                listOnly = it.kind.listOnly,
                batchDownload = it.kind.batchDownload,
                deletable = it.kind.deletable,
            )
        }
        val kindsJson = json.encodeToString(kindMetas).replace("</", "<\\/")
        val defaultKind = defaultScope.kind.id
        val canUpload = scopes.any { it.kind.uploadEnabled }
        val accept = (defaultScope.kind.extensions + defaultScope.kind.archiveExtensions)
            .joinToString(",") { ".$it" }
        val gridIcon = """<svg viewBox="0 0 24 24" width="18" height="18" fill="currentColor" aria-hidden="true"><path d="M3 11V3h8v8zm0 10v-8h8v8zm10-10V3h8v8zm0 10v-8h8v8z"/></svg>"""
        val listIcon = """<svg viewBox="0 0 24 24" width="18" height="18" fill="currentColor" aria-hidden="true"><path d="M3 13h2v-2H3zm0 4h2v-2H3zm0-8h2V7H3zm4 4h14v-2H7zm0 4h14v-2H7zM7 7v2h14V7z"/></svg>"""
        return """
            <!DOCTYPE html><html lang="zh"><head><meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>${escape(title)}</title><style>
            :root{--bg:#f5f1ea;--fg:#222;--muted:#666;--card:#fff;--line:#ddd;--accent:#1a5fb4;--ok:#1a7f37;--bad:#c0392b;--warn:#9a6700;--panel:#fff;}
            body{font-family:system-ui,sans-serif;margin:0;background:var(--bg);color:var(--fg)}
            .wrap{max-width:1100px;margin:0 auto;padding:14px 24px 24px}
            .top{position:sticky;top:0;z-index:15;background:var(--bg);padding:10px 0 18px}
            .head{display:flex;align-items:center;justify-content:space-between;gap:12px;margin:0 0 14px;flex-wrap:wrap}
            h1{font-size:24px;margin:0}
            .tabs{display:flex;gap:8px;margin:0;flex-wrap:wrap}
            .tab{border:1px solid var(--line);background:var(--card);color:var(--fg);padding:6px 16px;border-radius:999px;font-size:14px;cursor:pointer}
            .tab.on{background:#2b2b2b;color:#fff;border-color:#2b2b2b}
            .bar{display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin:0;padding:0}
            .spacer{flex:1}
            button,.btn{border:1px solid var(--line);background:var(--card);color:var(--fg);padding:8px 12px;border-radius:8px;cursor:pointer;text-decoration:none;font-size:14px}
            button.primary{background:#2b2b2b;color:#fff;border-color:#2b2b2b} button:disabled{opacity:.5;cursor:default}
            .iconBtn{width:40px;height:40px;padding:0;display:inline-flex;align-items:center;justify-content:center}
            .menuWrap{position:relative}
            .menu{position:absolute;right:0;top:44px;min-width:220px;max-height:360px;overflow:auto;background:var(--panel);border:1px solid var(--line);border-radius:10px;box-shadow:0 8px 24px rgba(0,0,0,.12);padding:8px;z-index:20;display:none}
            .menu.open{display:block}
            .menuRow{display:flex;gap:8px;padding:4px 0}
            .menuRow button{flex:1;padding:6px 8px}
            .menuItem{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:8px;border-radius:6px;cursor:pointer;font-size:14px}
            .menuItem:hover{background:#f2eee7}
            .mark{width:18px;height:18px;border:1px solid #bbb;border-radius:3px;display:inline-flex;align-items:center;justify-content:center;font-size:12px;color:#fff}
            .mark.on{background:#222;border-color:#222}
            .grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(160px,1fr));gap:12px}
            .list .item{display:flex;gap:12px;align-items:center;padding:10px;border:1px solid var(--line);border-radius:10px;background:var(--card);margin-bottom:8px}
            .card{border:1px solid var(--line);border-radius:10px;background:var(--card);overflow:hidden}
            #books .card,#books .item{cursor:pointer;user-select:none;-webkit-tap-highlight-color:transparent}
            #books .card:hover,#books .item:hover{border-color:#bbb}
            .card.selected,.list .item.selected{border-color:var(--accent);box-shadow:0 0 0 2px var(--accent);position:relative;z-index:1}
            .list .item.selected{background:#edf4ff}
            .cover{width:100%;aspect-ratio:2/3;background:#e6e0d6;display:flex;align-items:center;justify-content:center;color:#777;font-size:13px}
            .cover img{width:100%;height:100%;object-fit:cover;display:block}
            .meta{padding:8px}.name{font-size:14px;line-height:1.3;word-break:break-word}.detail{font-size:12px;color:var(--muted);margin-top:4px}
            .card .meta .name{display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:3;overflow:hidden}
            .card .meta .detail{display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:3;overflow:hidden}
            .list .cover{width:56px;min-width:56px;aspect-ratio:2/3;border-radius:4px;overflow:hidden}
            .fontItem{align-items:flex-start;gap:14px}
            .fontItem:hover{border-color:#bbb}
            .fontItem.selected{background:#edf4ff}
            .fontItem .fontName{flex:0 0 272px;width:272px;min-width:0;line-height:1.5}
            .fontItem .fontName .name{display:block;margin:0;color:inherit;text-decoration:none;word-break:break-word;overflow-wrap:anywhere}
            .fontItem .weights{flex:1 1 0;min-width:0;font-size:12px;color:var(--muted);line-height:1.5;white-space:normal;word-break:break-word;overflow-wrap:anywhere}
            .danger{border-color:var(--bad);color:var(--bad)}
            @media(max-width:560px){.fontItem .fontName{flex:0 0 190px;width:190px}}
            .dropMask{position:fixed;inset:0;background:rgba(26,95,180,.16);display:none;align-items:center;justify-content:center;z-index:25;pointer-events:none}
            .dropMask.show{display:flex}
            .dropBox{background:var(--card);border:2px dashed var(--accent);border-radius:14px;padding:22px 28px;font-size:16px;color:var(--fg);box-shadow:0 12px 32px rgba(0,0,0,.15)}
            .dragging{opacity:.55}
            .status{font-size:12px;margin-top:4px}.ok{color:var(--ok)}.bad{color:var(--bad)}.warn{color:var(--warn)}
            .progressStep{font-size:14px;line-height:1.5;word-break:break-word}
            .progressBar{height:8px;background:#eee;border-radius:999px;overflow:hidden;margin:12px 0 6px}
            .progressFill{height:100%;width:0;background:var(--accent);border-radius:999px;transition:width .15s linear}
            .progressFill.bad{background:var(--bad)}
            .progressMeta{display:flex;justify-content:space-between;gap:12px;font-size:12px;color:var(--muted)}
            .progressItem{margin-top:12px}
            .panel{position:fixed;inset:0;background:rgba(0,0,0,.35);display:none;align-items:center;justify-content:center;padding:10vh 16px 16px;z-index:30}
            .dialog{background:var(--card);max-width:760px;width:100%;max-height:80vh;overflow:auto;border-radius:12px;padding:16px}
            .row{display:flex;justify-content:space-between;gap:12px;padding:8px 0;border-bottom:1px solid var(--line);font-size:14px}
            .muted{color:var(--muted)} #summary{font-size:14px;line-height:1.4} #summary p{margin:0} #summary p+p{margin-top:8px} .actions{display:flex;gap:8px;justify-content:flex-end;margin-top:12px;flex-wrap:wrap}
            input[type=file]{display:none}
            </style></head><body><div class="wrap">
            <div class="top">
            <div class="head"><h1>${escape(title)}</h1><div class="tabs" id="kindTabs"></div><span class="spacer"></span></div>
            <div class="bar">
              ${if (canUpload) """<button class="primary" id="pick">导入</button><input id="file" type="file" multiple accept="$accept">""" else ""}
              <button id="downloadSelected" title="下载选中的条目" style="display:none" disabled>下载</button>
              <button id="deleteSelected" class="danger" title="删除选中的条目" style="display:none" disabled>删除</button>
              <button id="selectAll" title="全选当前列表">全选</button>
              <button id="invertSelection" title="反选当前列表">反选</button>
              <span id="msg" class="muted" role="status" aria-live="polite"></span>
              <span class="spacer"></span>
              <button id="viewBtn" class="iconBtn" title="网格/列表">$gridIcon</button>
              <div class="menuWrap" id="tagWrap">
                <button id="tagBtn">分类显示 ▼</button>
                <div id="tagMenu" class="menu"></div>
              </div>
              <button id="sortBtn">导入时间 ▼</button>
            </div>
            </div>
            <div id="books" class="grid"></div>
            </div>
            <div class="dropMask" id="dropMask"><div class="dropBox" id="dropBox">松开导入文件</div></div>
            <div class="panel" id="panel"><div class="dialog">
              <h2 style="margin:0 0 12px;font-size:18px">导入确认</h2>
              <div id="summary" class="muted"></div>
              <div id="confirmList"></div>
              <div class="actions">
                <button class="primary" id="cancelImport">取消</button>
                <button id="allImport">确定</button>
              </div>
            </div></div>
            <div class="panel" id="confirmPanel"><div class="dialog" style="max-width:420px">
              <h2 id="confirmTitle" style="margin:0 0 8px;font-size:18px">删除</h2>
              <div id="confirmText" class="muted"></div>
              <div class="actions">
                <button id="confirmCancel">取消</button>
                <button class="danger" id="confirmOk">删除</button>
              </div>
            </div></div>
            <div class="panel" id="progressPanel"><div class="dialog" style="max-width:420px">
              <h2 id="progressTitle" style="margin:0 0 8px;font-size:18px">处理中</h2>
              <div id="progressStep" class="progressStep"></div>
              <div class="progressBar"><div id="progressFill" class="progressFill"></div></div>
              <div class="progressMeta"><span id="progressCount"></span><span id="progressPct">0%</span></div>
              <div id="progressItem" class="progressItem" style="display:none">
                <div class="progressBar"><div id="progressItemFill" class="progressFill"></div></div>
                <div class="progressMeta"><span>打包进度</span><span id="progressItemCount">0/0</span></div>
              </div>
              <div class="actions"><button id="progressCancel" style="display:none">取消</button><button class="primary" id="progressDone" style="display:none" disabled>完成</button></div>
            </div></div>
            <script>
            const KINDS=$kindsJson;
            const DEFAULT_KIND='$defaultKind';
            const initial=$initial;
            const initialTags=$initialTags;
            const GRID_ICON='$gridIcon';
            const LIST_ICON='$listIcon';
            // 标签 id 在 JSON 里是数字，而书 id 与「未分类」占位符都是字符串。
            // 统一在入口转成字符串：否则 Set 里 0 与 '0'、5 与 '5' 不相等，
            // 筛选会静默丢书（这条链路已经反复栽过，别再靠调用点各自记得转）。
            const UNTAGGED='0';
            function normalizeTags(list){return (list||[]).map(t=>({id:String(t.id),name:String(t.name??'')}))}
            function normalizeLibrary(list){return (list||[]).map(x=>Object.assign({},x,{tagIds:(x.tagIds||[]).map(String)}))}
            let view='grid', kind=DEFAULT_KIND, library=normalizeLibrary(initial), tags=normalizeTags(initialTags), staged=[], inspect=[];
            let sort='added';
            let selectedIds=new Set();
            let dragInternal=false;
            let confirmAction=null;
            let tagFilter=new Set([UNTAGGED,...tags.map(t=>t.id)]);
            const cachedByKind={};
            cachedByKind[kind]={library:library,tags:tags};
            let pendingKind=kind;
            const books=document.getElementById('books'), msg=document.getElementById('msg');
            const panel=document.getElementById('panel'), confirmList=document.getElementById('confirmList'), summary=document.getElementById('summary');
            const confirmPanel=document.getElementById('confirmPanel'), confirmText=document.getElementById('confirmText'), confirmTitle=document.getElementById('confirmTitle'), confirmOk=document.getElementById('confirmOk'), confirmCancel=document.getElementById('confirmCancel');
            const progressPanel=document.getElementById('progressPanel'), progressTitle=document.getElementById('progressTitle'), progressStep=document.getElementById('progressStep'), progressFill=document.getElementById('progressFill'), progressCount=document.getElementById('progressCount'), progressPct=document.getElementById('progressPct'), progressDone=document.getElementById('progressDone');
            const progressItem=document.getElementById('progressItem'), progressItemFill=document.getElementById('progressItemFill'), progressItemCount=document.getElementById('progressItemCount');
            const progressCancel=document.getElementById('progressCancel');
            let progressRunning=false, progressSeq=0, progressItemTotal=0, progressCancelHandler=null;
            const kindTabs=document.getElementById('kindTabs');
            const viewBtn=document.getElementById('viewBtn'), tagBtn=document.getElementById('tagBtn'), tagMenu=document.getElementById('tagMenu'), sortBtn=document.getElementById('sortBtn');
            const tagWrap=document.getElementById('tagWrap');
            const pick=document.getElementById('pick'), file=document.getElementById('file');
            const deleteSelected=document.getElementById('deleteSelected'), downloadSelected=document.getElementById('downloadSelected');
            const selectAllBtn=document.getElementById('selectAll'), invertBtn=document.getElementById('invertSelection');
            function esc(s){return String(s??'').replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;')}
            function currentKind(){return KINDS.find(k=>k.id===kind)||KINDS[0]}
            function currentExts(){return (currentKind().extensions||[]).map(e=>String(e).toLowerCase())}
            function currentUploadExts(){return currentExts().concat((currentKind().archives||[]).map(e=>String(e).toLowerCase()))}
            function itemUnit(k){const d=KINDS.find(x=>x.id===k); return d?d.itemUnit:'个'}
            // 页面上只显示名称，去掉 .epub 这类本类型扩展名；下载文件名仍用原名。
            function bookName(s){
              const text=String(s??''); const lower=text.toLowerCase();
              for(const ext of currentExts()){ if(lower.endsWith('.'+ext)) return text.slice(0,text.length-ext.length-1); }
              return text;
            }
            function setMsg(text,cls='muted'){msg.className=cls;msg.textContent=text||''}
            function newProgressToken(){ return Date.now()+'-'+(++progressSeq); }
            function setProgressBar(done,total,percentOnly){
              const ratio=total>0?Math.max(0,Math.min(1,done/total)):0;
              progressFill.style.width=Math.round(ratio*100)+'%';
              progressCount.textContent=percentOnly?'':(total>0?(Math.floor(Math.min(done,total))+'/'+total):'');
              progressPct.textContent=Math.round(ratio*100)+'%';
            }
            function setItemProgress(index,count){
              progressItemTotal=Math.max(0,Math.floor(Number(count)||0));
              if(progressItemTotal>0){
                const n=Math.max(0,Math.min(Math.floor(Number(index)||0),progressItemTotal));
                progressItem.style.display='';
                progressItemFill.style.width=Math.round(n/progressItemTotal*100)+'%';
                progressItemCount.textContent=n+'/'+progressItemTotal;
              }else{
                progressItem.style.display='none';
                progressItemFill.style.width='0%';
                progressItemCount.textContent='';
              }
            }
            function showProgress(title,step,done,total,itemIndex,itemCount,percentOnly,onCancel){
              progressRunning=true;
              progressPanel.style.display='flex';
              progressTitle.textContent=title;
              progressStep.className='progressStep';
              progressStep.textContent=step||'';
              progressDone.style.display='none';
              progressDone.disabled=true;
              progressCancelHandler=(typeof onCancel==='function')?onCancel:null;
              progressCancel.style.display=progressCancelHandler?'':'none';
              progressCancel.disabled=false;
              progressCancel.textContent='取消';
              progressFill.className='progressFill';
              progressItemFill.className='progressFill';
              setProgressBar(done||0,total||0,percentOnly===true);
              setItemProgress(itemIndex||0,itemCount||0);
            }
            function updateProgress(step,done,total,itemIndex,itemCount,percentOnly){
              if(!progressRunning) return;
              progressStep.className='progressStep';
              progressStep.textContent=step||'';
              setProgressBar(done||0,total||0,percentOnly===true);
              if(itemCount!==undefined) setItemProgress(itemIndex||0,itemCount||0);
            }
            function finishProgress(title,result,failed){
              progressRunning=false;
              progressCancelHandler=null;
              progressCancel.style.display='none';
              progressCancel.disabled=true;
              progressPanel.style.display='flex';
              progressTitle.textContent=title;
              progressStep.className='progressStep '+(failed?'bad':'ok');
              progressStep.textContent=result||'';
              progressFill.className='progressFill'+(failed?' bad':'');
              progressFill.style.width='100%';
              progressCount.textContent='';
              progressPct.textContent='100%';
              if(progressItemTotal>0){
                progressItemFill.className='progressFill'+(failed?' bad':'');
                if(!failed){
                  progressItemFill.style.width='100%';
                  progressItemCount.textContent=progressItemTotal+'/'+progressItemTotal;
                }
              }
              progressDone.style.display='';
              progressDone.disabled=false;
              progressDone.focus();
            }
            function closeProgress(){
              if(progressRunning) return;
              progressPanel.style.display='none';
            }
            async function pollProgress(token,onUpdate){
              let stopped=false;
              async function tick(){
                if(stopped) return;
                try{
                  const r=await fetch('/api/progress?token='+encodeURIComponent(token));
                  if(r.ok){ const d=await r.json(); onUpdate(Number(d.done||0),Number(d.total||0),d); }
                }catch(e){}
                if(!stopped) setTimeout(tick,200);
              }
              tick();
              return function(){ stopped=true; };
            }
            // ---- 下载 ----
            // 单本、多选文件夹、多选 ZIP 统一走同一套两段进度弹窗：上方进度条是当前这一本的处理百分比，
            // 下方进度条是第 n 本 / 下载总数。所有下载都先由服务端准备成临时成品（含修订版烘焙与逐本打包），
            // 状态变成 ready 后再交给浏览器下载或写入所选文件夹，不再边准备边发正文。
            // 多选在支持 File System Access API 时先选目标文件夹，逐本准备并写入；
            // 局域网 HTTP 拿不到文件夹授权时，多选逐本准备并写入单个 ZIP，由浏览器原生下载。
            // Chromium 会把局域网 HTTP 下载当成「不安全下载」拦掉，所以原生下载交给 sandbox iframe 以不透明源发起。
            var dlFrame=null, dlHelper=null, dlReady=false, dlBusy=false;
            var dlCanceled=false, dlActiveToken=null, dlAbortController=null, dlCancelPromise=null;
            function isChromium(){
              return /Chrome\/|Chromium\/|Edg\//.test(navigator.userAgent);
            }
            function ensureHelper(){
              if(dlHelper) return dlHelper;
              dlHelper=new Promise(function(resolve){
                var done=false;
                function finish(){ if(done) return; done=true; resolve(); }
                dlFrame=document.createElement('iframe');
                dlFrame.setAttribute('sandbox','allow-scripts allow-downloads');
                dlFrame.style.display='none';
                dlFrame.onload=function(){dlReady=true;finish();};
                dlFrame.src='/api/dl-helper';
                document.body.appendChild(dlFrame);
                // 中转页迟迟不就绪就退回原生下载，不让下载卡在等待里。
                setTimeout(finish,3000);
              });
              return dlHelper;
            }
            function itemFileName(item){return String(item.name||('download.'+(currentExts()[0]||'bin')))}
            function itemLabel(item){return bookName(itemFileName(item))}
            function nativeDownload(url,fileName){
              var a=document.createElement('a');
              a.href=url; a.download=fileName;
              document.body.appendChild(a); a.click(); document.body.removeChild(a);
            }
            async function triggerDownload(url,fileName){
              if(isChromium()){
                await ensureHelper();
                if(dlReady && dlFrame && dlFrame.contentWindow){
                  dlFrame.contentWindow.postMessage({type:'url',url:url,name:fileName},'*');
                  return;
                }
              }
              nativeDownload(url,fileName);
            }
            function hideProgress(){
              progressRunning=false;
              progressCancelHandler=null;
              progressCancel.style.display='none';
              progressPanel.style.display='none';
            }
            function resetDownloadCancel(){
              dlCanceled=false; dlActiveToken=null; dlAbortController=null; dlCancelPromise=null;
            }
            function cancelServerDownload(token){
              if(!token) return Promise.resolve();
              return fetch('/api/download-cancel?token='+encodeURIComponent(token),{method:'POST'}).catch(function(){});
            }
            function requestDownloadCancel(){
              if(dlCanceled) return;
              dlCanceled=true;
              const token=dlActiveToken;
              if(dlAbortController){ try{ dlAbortController.abort(); }catch(e){} }
              dlCancelPromise=token?cancelServerDownload(token):Promise.resolve();
              hideProgress();
            }
            function finishCanceledDownload(){ hideProgress(); }
            function readyUrl(k,token){
              return '/download-ready/'+encodeURIComponent(token)+'?kind='+encodeURIComponent(k);
            }
            async function prepareDownload(k,token,ids,zip){
              const r=await fetch('/api/download-prepare?kind='+encodeURIComponent(k),{
                method:'POST',headers:{'Content-Type':'application/json'},
                body:JSON.stringify({token:token,ids:ids,zip:zip})
              });
              const data=await r.json().catch(function(){return {}});
              if(!r.ok) throw new Error(data.error||('HTTP '+r.status));
              return data;
            }
            function showDownloadStatus(d,fallbackStep,itemIndex,itemCount,scale){
              const step=(d&&d.step)?d.step:(fallbackStep||'正在准备…');
              const total=Number(d&&d.total)||100;
              const done=Math.max(0,Math.min(Number(d&&d.done)||0,total));
              const idx=(itemIndex!==undefined&&itemIndex!==null)?itemIndex:(Number(d&&d.itemIndex)||1);
              const cnt=(itemCount!==undefined&&itemCount!==null)?itemCount:(Number(d&&d.itemCount)||1);
              updateProgress(step,done*(scale===undefined?1:scale),total,idx,cnt,true);
            }
            async function waitDownloadReady(token,onStatus){
              const deadline=Date.now()+30*60*1000;
              while(Date.now()<deadline){
                if(dlCanceled) return {ok:false,canceled:true,message:'已取消下载'};
                try{
                  const r=await fetch('/api/download-status?token='+encodeURIComponent(token),{cache:'no-store'});
                  if(r.ok){
                    const d=await r.json();
                    if(dlCanceled) return {ok:false,canceled:true,message:'已取消下载'};
                    if(d.state==='ready') return {ok:true};
                    if(d.state==='canceled') return {ok:false,canceled:true,message:d.message||d.step||'已取消下载'};
                    if(d.state==='failed'||d.state==='unknown'){
                      return {ok:false,message:d.message||d.step||'下载失败'};
                    }
                    if(onStatus) onStatus(d);
                  }
                }catch(e){}
                if(dlCanceled) return {ok:false,canceled:true,message:'已取消下载'};
                await new Promise(function(resolve){setTimeout(resolve,200);});
              }
              if(dlCanceled) return {ok:false,canceled:true,message:'已取消下载'};
              return {ok:false,message:'等待下载超时'};
            }
            async function downloadIntoDirectory(k,items,unit,dir){
              resetDownloadCancel();
              showProgress('准备下载','正在准备（1/'+items.length+'）…',0,100,1,items.length,true,requestDownloadCancel);
              let ok=0; const failed=[];
              for(let i=0;i<items.length;i++){
                if(dlCanceled) break;
                const item=items[i], name=itemFileName(item), label=itemLabel(item);
                const token=newProgressToken();
                dlActiveToken=token;
                let writable=null;
                let canceledItem=false;
                try{
                  const initial=await prepareDownload(k,token,[String(item.id)],false);
                  if(dlCanceled){
                    await cancelServerDownload(token);
                    canceledItem=true;
                    break;
                  }
                  updateProgress((initial&&initial.step)||('正在准备《'+label+'》…'),0,100,i+1,items.length,true);
                  const ready=await waitDownloadReady(token,function(d){
                    showDownloadStatus(d,'正在准备《'+label+'》…',i+1,items.length,0.8);
                  });
                  if(dlCanceled || ready.canceled){
                    if(dlCancelPromise) await dlCancelPromise;
                    canceledItem=true;
                    break;
                  }
                  if(!ready.ok) throw new Error(ready.message||'下载失败');
                  if(dlCanceled){
                    if(dlCancelPromise) await dlCancelPromise;
                    canceledItem=true;
                    break;
                  }
                  const writeStep='正在写入（'+(i+1)+'/'+items.length+'）：'+label;
                  updateProgress(writeStep,80,100,i+1,items.length,true);
                  dlAbortController=(typeof AbortController==='function')?new AbortController():null;
                  const res=await fetch(readyUrl(k,token),dlAbortController?{signal:dlAbortController.signal}:undefined);
                  if(!res.ok) throw new Error('HTTP '+res.status);
                  const total=Number(res.headers.get('Content-Length')||item.sizeBytes||0);
                  const handle=await dir.getFileHandle(name,{create:true});
                  writable=await handle.createWritable();
                  let loaded=0;
                  if(res.body && res.body.getReader){
                    const reader=res.body.getReader();
                    while(true){
                      if(dlCanceled) throw new Error('已取消下载');
                      const chunk=await reader.read();
                      if(chunk.done) break;
                      await writable.write(chunk.value);
                      loaded+=chunk.value.length;
                      const frac=total>0?Math.min(loaded/total,1):0;
                      updateProgress(writeStep,80+20*frac,100,i+1,items.length,true);
                    }
                  }else{
                    const buf=await res.arrayBuffer();
                    await writable.write(buf);
                  }
                  if(dlCanceled) throw new Error('已取消下载');
                  await writable.close(); writable=null;
                  ok++;
                  updateProgress(writeStep,100,100,i+1,items.length,true);
                }catch(e){
                  if(writable){ try{ await writable.abort(); }catch(_){} }
                  if(dlCanceled || canceledItem || (e&&e.name==='AbortError')){
                    canceledItem=true;
                    if(dlCancelPromise) await dlCancelPromise;
                  }else{
                    failed.push(name+' '+(e&&e.message?e.message:e));
                  }
                }finally{
                  dlActiveToken=null;
                  dlAbortController=null;
                }
                if(canceledItem || dlCanceled) break;
              }
              if(dlCanceled){
                if(dlCancelPromise) await dlCancelPromise;
                finishCanceledDownload();
              }else if(!ok) finishProgress('准备下载','下载失败：'+(failed[0]||'无法写入文件'),true);
              else if(failed.length) finishProgress('准备下载','下载完成：'+ok+' '+unit+'，失败 '+failed.length+' '+unit,true);
              else finishProgress('准备下载','下载完成：'+ok+' '+unit,false);
            }
            async function downloadSingle(k,item){
              resetDownloadCancel();
              const token=newProgressToken();
              dlActiveToken=token;
              const label=itemLabel(item);
              const fallbackStep='正在准备《'+label+'》…';
              showProgress('准备下载',fallbackStep,0,100,1,1,true,requestDownloadCancel);
              try{
                await prepareDownload(k,token,[String(item.id)],false);
                if(dlCanceled){
                  await cancelServerDownload(token);
                  finishCanceledDownload();
                  return;
                }
                const ready=await waitDownloadReady(token,function(d){ showDownloadStatus(d,fallbackStep,1,1); });
                if(dlCanceled || ready.canceled){
                  if(dlCancelPromise) await dlCancelPromise;
                  finishCanceledDownload();
                  return;
                }
                if(!ready.ok){ finishProgress('准备下载','下载失败：'+ready.message,true); return; }
                dlActiveToken=null;
                updateProgress('准备完成，正在交给浏览器下载…',100,100,1,1,true);
                await triggerDownload(readyUrl(k,token),itemFileName(item));
                hideProgress();
              }catch(e){
                if(dlCanceled){
                  if(dlCancelPromise) await dlCancelPromise;
                  finishCanceledDownload();
                }else{
                  finishProgress('准备下载','下载失败：'+(e&&e.message?e.message:e),true);
                }
              }finally{
                dlActiveToken=null;
              }
            }
            async function downloadZip(k,items){
              resetDownloadCancel();
              const token=newProgressToken();
              dlActiveToken=token;
              const fallbackStep='正在准备打包下载（'+items.length+' '+itemUnit(k)+'）…';
              showProgress('准备下载',fallbackStep,0,100,1,items.length,true,requestDownloadCancel);
              try{
                await prepareDownload(k,token,items.map(x=>String(x.id)),true);
                if(dlCanceled){
                  await cancelServerDownload(token);
                  finishCanceledDownload();
                  return;
                }
                const ready=await waitDownloadReady(token,function(d){ showDownloadStatus(d,fallbackStep); });
                if(dlCanceled || ready.canceled){
                  if(dlCancelPromise) await dlCancelPromise;
                  finishCanceledDownload();
                  return;
                }
                if(!ready.ok){ finishProgress('准备下载','下载失败：'+ready.message,true); return; }
                dlActiveToken=null;
                updateProgress('准备完成，正在交给浏览器下载…',100,100,items.length,items.length,true);
                await triggerDownload(readyUrl(k,token),currentKind().label+'.zip');
                hideProgress();
              }catch(e){
                if(dlCanceled){
                  if(dlCancelPromise) await dlCancelPromise;
                  finishCanceledDownload();
                }else{
                  finishProgress('准备下载','下载失败：'+(e&&e.message?e.message:e),true);
                }
              }finally{
                dlActiveToken=null;
              }
            }
            async function downloadSelectedItems(){
              if(dlBusy) return;
              const items=filtered().filter(x=>selectedIds.has(String(x.id)) && x.downloadable!==false);
              if(!items.length){ setMsg('没有可下载的条目','bad'); return; }
              const k=kind, unit=itemUnit(k);
              dlBusy=true;
              try{
                if(items.length===1){
                  await downloadSingle(k,items[0]);
                  return;
                }
                if(typeof window.showDirectoryPicker==='function'){
                  resetDownloadCancel();
                  showProgress('准备下载','请选择目标文件夹…',0,100,1,items.length,true,requestDownloadCancel);
                  let dir=null;
                  try{
                    dir=await window.showDirectoryPicker({mode:'readwrite'});
                  }catch(e){
                    if(e&&e.name==='AbortError'){ hideProgress(); return; }
                    finishProgress('准备下载','无法选择目标文件夹：'+(e&&e.message?e.message:e),true);
                    return;
                  }
                  await downloadIntoDirectory(k,items,unit,dir);
                  return;
                }
                await downloadZip(k,items);
              }catch(e){
                if(progressRunning) finishProgress('准备下载','下载失败：'+(e&&e.message?e.message:e),true);
                else setMsg('下载失败：'+(e&&e.message?e.message:e),'bad');
              }finally{
                dlBusy=false;
              }
            }
            function coverHtml(item){
              if(item.hasCover) return '<img loading="lazy" draggable="false" src="/api/cover/'+encodeURIComponent(item.id)+'?kind='+encodeURIComponent(kind)+'" alt="">';
              return '<div>'+(currentKind().categories?'无封面':'字体')+'</div>';
            }
            function sortModes(){return currentKind().categories?['added','read','name']:['added','name']}
            function sortLabel(){return sort==='added'?'导入时间':sort==='read'?'阅读时间':'名称'}
            function filtered(){
              let items=library.filter(item=>{
                if(!currentKind().categories) return true;
                const ids=item.tagIds||[];
                return (tagFilter.has(UNTAGGED) && ids.length===0) || ids.some(id=>tagFilter.has(id));
              });
              items=[...items].sort((a,b)=>{
                if(sort==='name') return String(a.name||'').localeCompare(String(b.name||''),'zh-Hans-CN-u-co-pinyin');
                if(sort==='read') return (Number(b.readTime||0)-Number(a.readTime||0)) || (Number(b.addedAt||0)-Number(a.addedAt||0));
                return (Number(b.addedAt||0)-Number(a.addedAt||0));
              });
              return items;
            }
            function renderTagMenu(){
              if(!currentKind().categories){
                tagWrap.style.display='none';
                tagMenu.classList.remove('open');
                return;
              }
              tagWrap.style.display='';
              const allIds=new Set([UNTAGGED,...tags.map(t=>t.id)]);
              tagMenu.innerHTML='<div class="menuRow"><button id="tagAll">全选</button><button id="tagInv">反选</button></div>'
                +'<div class="menuItem" data-id="'+UNTAGGED+'"><span>未分类</span><span class="mark '+(tagFilter.has(UNTAGGED)?'on':'')+'">'+(tagFilter.has(UNTAGGED)?'✓':'')+'</span></div>'
                +tags.map(t=>'<div class="menuItem" data-id="'+esc(t.id)+'"><span>'+esc(t.name)+'</span><span class="mark '+(tagFilter.has(t.id)?'on':'')+'">'+(tagFilter.has(t.id)?'✓':'')+'</span></div>').join('');
              tagMenu.querySelector('#tagAll').onclick=(e)=>{e.stopPropagation(); tagFilter=new Set(allIds); renderTagMenu(); render();};
              tagMenu.querySelector('#tagInv').onclick=(e)=>{e.stopPropagation(); const next=new Set(); allIds.forEach(id=>{if(!tagFilter.has(id)) next.add(id)}); tagFilter=next; renderTagMenu(); render();};
              tagMenu.querySelectorAll('.menuItem').forEach(el=>el.onclick=(e)=>{e.stopPropagation(); const id=String(el.dataset.id); if(tagFilter.has(id)) tagFilter.delete(id); else tagFilter.add(id); renderTagMenu(); render();});
            }
            function renderKindTabs(){
              kindTabs.innerHTML=KINDS.map(k=>'<button class="tab '+(k.id===kind?'on':'')+'" data-id="'+esc(k.id)+'">'+esc(k.label)+'</button>').join('');
              kindTabs.style.display=KINDS.length>1?'':'none';
              kindTabs.querySelectorAll('.tab').forEach(el=>el.onclick=()=>switchKind(el.dataset.id));
            }
            function syncKindControls(){
              if(pick) pick.style.display=currentKind().upload?'':'none';
              if(file) file.accept=currentUploadExts().map(e=>'.'+e).join(',');
              if(viewBtn) viewBtn.style.display=currentKind().listOnly?'none':'';
              if(downloadSelected) downloadSelected.style.display=currentKind().batchDownload?'':'none';
              if(deleteSelected) deleteSelected.style.display=currentKind().deletable?'':'none';
              updateSelectionButtons();
              sortBtn.textContent=sortLabel()+' ▼';
            }
            function switchKind(next){
              if(next===kind) return;
              kind=next;
              const cached=cachedByKind[kind];
              library=cached?cached.library:[];
              tags=cached?cached.tags:[];
              staged=[]; inspect=[];
              selectedIds.clear();
              sort='added';
              const valid=new Set([UNTAGGED,...tags.map(t=>t.id)]);
              tagFilter=new Set(valid);
              renderKindTabs();
              renderTagMenu();
              syncKindControls();
              setMsg('');
              render();
              refresh();
            }
            function updateSelectionButtons(){
              const n=selectedIds.size;
              if(downloadSelected){
                downloadSelected.disabled=n===0;
                downloadSelected.textContent=n>0?('下载 ('+n+')'):'下载';
              }
              if(deleteSelected){
                deleteSelected.disabled=n===0;
                deleteSelected.textContent=n>0?('删除 ('+n+')'):'删除';
              }
            }
            function toggleSelection(id){
              id=String(id);
              if(selectedIds.has(id)) selectedIds.delete(id); else selectedIds.add(id);
              const row=books.querySelector('[data-id="'+id+'"]');
              if(row) row.classList.toggle('selected',selectedIds.has(id));
              updateSelectionButtons();
            }
            function selectAllItems(){
              filtered().forEach(item=>selectedIds.add(String(item.id)));
              render();
            }
            function invertItems(){
              filtered().forEach(item=>{
                const id=String(item.id);
                if(selectedIds.has(id)) selectedIds.delete(id); else selectedIds.add(id);
              });
              render();
            }
            function closeConfirm(){
              confirmPanel.style.display='none';
              confirmAction=null;
            }
            function askConfirm(title,text,onOk){
              confirmTitle.textContent=title;
              confirmText.textContent=text;
              confirmAction=onOk;
              confirmPanel.style.display='flex';
            }
            function deleteSelectedItems(){
              const ids=Array.from(selectedIds);
              if(!ids.length) return;
              const isBook=!currentKind().listOnly;
              const title=isBook?'删除书籍':'删除字体';
              const text=isBook
                ?('删除选中的 '+ids.length+' 本书？书籍及其阅读记录会一并删除，且无法恢复。')
                :('删除选中的 '+ids.length+' 个字体？每个字体的全部字重都会被删除。');
              askConfirm(title,text,function(){
                setMsg('正在删除…');
                (async function(){
                  try{
                    const r=await fetch('/api/delete?kind='+encodeURIComponent(kind),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({ids:ids})});
                    const data=await r.json().catch(function(){return {}});
                    if(!r.ok || !Number(data.deleted)) throw new Error(data.error||('HTTP '+r.status));
                    selectedIds.clear(); updateSelectionButtons();
                    setMsg('已删除 '+data.deleted+' '+itemUnit(kind),'ok');
                    await refresh();
                  }catch(e){ setMsg('删除失败：'+(e&&e.message?e.message:e),'bad'); }
                })();
              });
            }
            // 网格卡片：标题最多 3 行，标题 + 作者合计最多 4 行；作者上限随标题行数收缩。
            function clampGridMeta(){
              if(currentKind().listOnly || view!=='grid') return;
              books.querySelectorAll('.card .meta').forEach(function(meta){
                const name=meta.querySelector('.name');
                if(!name) return;
                const style=getComputedStyle(name);
                const lineHeight=parseFloat(style.lineHeight)||parseFloat(style.fontSize)*1.3||18;
                const titleLines=Math.min(3,Math.max(1,Math.round(name.getBoundingClientRect().height/lineHeight)));
                const detail=meta.querySelector('.detail');
                if(!detail) return;
                const allowed=Math.max(0,4-titleLines);
                if(allowed<=0){ detail.style.display='none'; }
                else{ detail.style.display=''; detail.style.webkitLineClamp=String(Math.min(3,allowed)); }
              });
            }
            function render(){
              const items=filtered();
              const listOnly=currentKind().listOnly;
              // 选中集合只对当前可见条目生效：换筛选/分类后不留下看不见的选中项。
              const visibleIds=new Set(items.map(x=>String(x.id)));
              for(const id of Array.from(selectedIds)){ if(!visibleIds.has(id)) selectedIds.delete(id); }
              updateSelectionButtons();
              books.className=listOnly?'list':(view==='grid'?'grid':'list');
              if(viewBtn){
                viewBtn.style.display=listOnly?'none':'';
                viewBtn.innerHTML=view==='grid'?GRID_ICON:LIST_ICON;
                viewBtn.title=view==='grid'?'网格':'列表';
              }
              sortBtn.textContent=sortLabel()+' ▼';
              const canDragOut=!!currentKind().batchDownload;
              books.innerHTML=items.map(item=>{
                const detail=item.detail?'<div class="detail">'+esc(item.detail)+'</div>':'';
                const selected=selectedIds.has(String(item.id))?' selected':'';
                const draggable=canDragOut&&item.downloadable!==false?' draggable="true"':'';
                // 字体没有封面图：字体名与字重分成两列，字体列固定宽度，字重只在自己的列内折行。
                if(listOnly){
                  const weightsHtml=item.detail?'<div class="weights">'+esc(item.detail)+'</div>':'<div class="weights"></div>';
                  return '<div class="item fontItem'+selected+'" data-id="'+esc(item.id)+'"'+draggable+'><div class="fontName"><span class="name">'+esc(bookName(item.name))+'</span></div>'+weightsHtml+'</div>';
                }
                return '<div class="'+(view==='grid'?'card':'item')+selected+'" data-id="'+esc(item.id)+'"'+draggable+'><div class="cover">'+coverHtml(item)+'</div><div class="meta"><div class="name">'+esc(bookName(item.name))+'</div>'+detail+'</div></div>';
              }).join('') || '<div class="muted">暂无内容</div>';
              books.querySelectorAll('[data-id]').forEach(function(row){
                const id=String(row.dataset.id);
                row.classList.toggle('selected',selectedIds.has(id));
                if(canDragOut&&row.draggable){
                  row.ondragstart=function(e){
                    const dragged=library.find(x=>String(x.id)===id);
                    if(!dragged){ e.preventDefault(); return; }
                    const picked=selectedIds.has(id)
                      ? filtered().filter(x=>selectedIds.has(String(x.id))&&x.downloadable!==false)
                      : [dragged];
                    const list=picked.length?picked:[dragged];
                    dragInternal=true;
                    try{
                      e.dataTransfer.effectAllowed='copy';
                      const many=list.length>1;
                      const rawName=many?currentKind().label+'.zip':itemFileName(list[0]);
                      const fileName=rawName.replace(/[\\/:*?"<>|]/g,'_');
                      const mime=many?'application/zip':(currentKind().id==='book'?'application/epub+zip':'application/octet-stream');
                      const url=location.origin+'/api/drag-download?kind='+encodeURIComponent(kind)+'&ids='+list.map(x=>encodeURIComponent(String(x.id))).join(',');
                      e.dataTransfer.setData('DownloadURL',mime+':'+fileName+':'+url);
                      e.dataTransfer.setData('text/plain',list.map(itemFileName).join('\n'));
                    }catch(_){}
                    row.classList.add('dragging');
                  };
                  row.ondragend=function(){
                    row.classList.remove('dragging');
                    setTimeout(function(){ dragInternal=false; },0);
                  };
                }
                row.onclick=function(){ toggleSelection(id); };
              });
              if(!listOnly && view==='grid') requestAnimationFrame(clampGridMeta);
            }
            async function refresh(){
              const k=kind;
              try{
                const [lr,tr]=await Promise.all([
                  fetch('/api/library?kind='+encodeURIComponent(k)),
                  fetch('/api/tags?kind='+encodeURIComponent(k)),
                ]);
                if(k!==kind) return;
                if(lr.ok){library=normalizeLibrary(await lr.json());}
                if(tr.ok){
                  tags=normalizeTags(await tr.json());
                  const valid=new Set([UNTAGGED,...tags.map(t=>t.id)]);
                  // 再做一次 String() 兜底：即便将来有人在别处塞进数字 id，也不会因此丢书。
                  tagFilter=new Set([...tagFilter].map(String).filter(id=>valid.has(id)));
                  if(tagFilter.size===0) tagFilter=valid;
                }
                cachedByKind[k]={library:library,tags:tags};
                const validIds=new Set(library.map(x=>String(x.id)));
                for(const id of Array.from(selectedIds)){ if(!validIds.has(id)) selectedIds.delete(id); }
                updateSelectionButtons();
                renderTagMenu(); render();
              }catch(e){}
            }
            viewBtn.onclick=()=>{view=view==='grid'?'list':'grid';render()};
            if(selectAllBtn) selectAllBtn.onclick=selectAllItems;
            if(invertBtn) invertBtn.onclick=invertItems;
            if(downloadSelected) downloadSelected.onclick=downloadSelectedItems;
            if(deleteSelected) deleteSelected.onclick=deleteSelectedItems;
            confirmCancel.onclick=closeConfirm;
            confirmOk.onclick=function(){ const fn=confirmAction; closeConfirm(); if(fn) fn(); };
            confirmPanel.onclick=function(e){ if(e.target===confirmPanel) closeConfirm(); };
            tagBtn.onclick=(e)=>{e.stopPropagation(); tagMenu.classList.toggle('open');};
            sortBtn.onclick=()=>{const modes=sortModes(); let i=modes.indexOf(sort); if(i<0) i=0; sort=modes[(i+1)%modes.length]; render();};
            document.addEventListener('click',()=>tagMenu.classList.remove('open'));
            tagMenu.onclick=(e)=>e.stopPropagation();
            renderKindTabs(); renderTagMenu(); syncKindControls(); render();
            if(isChromium()) ensureHelper();
            // 内嵌的 initial 只是首帧数据：页面一到就再拉一次实时书库，
            // 应用内导入的新书在浏览器刷新/切回标签页后立即出现。
            refresh();
            window.addEventListener('pageshow',function(e){ if(e.persisted) refresh(); });
            window.addEventListener('resize',clampGridMeta);
            document.addEventListener('visibilitychange',function(){ if(document.visibilityState==='visible') refresh(); });
            window.addEventListener('focus',function(){ refresh(); });
            ${if (canUpload) """
            if(pick&&file){
              pick.onclick=()=>{ if(currentKind().upload) file.click(); };
              function uploadOne(f,uploadKind,onProgress){
                return new Promise(function(resolve,reject){
                  const xhr=new XMLHttpRequest();
                  xhr.open('POST','/api/upload?kind='+encodeURIComponent(uploadKind)+'&name='+encodeURIComponent(f.name));
                  xhr.upload.onprogress=function(e){ if(e.lengthComputable) onProgress(e.loaded); };
                  xhr.onload=function(){
                    let data={};
                    try{ data=JSON.parse(xhr.responseText||'{}'); }catch(_){}
                    if(xhr.status<200||xhr.status>=300){ reject(new Error(data.error||('HTTP '+xhr.status))); return; }
                    resolve(data);
                  };
                  xhr.onerror=function(){ reject(new Error('网络错误')); };
                  xhr.send(f);
                });
              }
              async function uploadFiles(files){
                files=[...(files||[])]; if(!files.length) return;
                const acceptExts=currentUploadExts();
                const accepted=files.filter(function(f){
                  const lower=String(f&&f.name||'').toLowerCase();
                  return acceptExts.some(function(ext){ return lower.endsWith('.'+ext); });
                });
                if(!accepted.length){ setMsg('不支持的文件格式','bad'); return; }
                files=accepted;
                const uploadKind=kind; pendingKind=uploadKind;
                staged=[]; inspect=[];
                const totalBytes=files.reduce((a,f)=>a+Number(f.size||0),0);
                let uploaded=0, firstError='';
                showProgress('导入','正在上传 1/'+files.length+'：'+files[0].name,0,totalBytes>0?totalBytes:files.length);
                for(let i=0;i<files.length;i++){
                  const f=files[i];
                  const step='正在上传 '+(i+1)+'/'+files.length+'：'+f.name;
                  updateProgress(step,totalBytes>0?uploaded:i,totalBytes>0?totalBytes:files.length);
                  try{
                    const data=await uploadOne(f,uploadKind,function(loaded){
                      if(totalBytes>0) updateProgress(step,uploaded+loaded,totalBytes);
                    });
                    if(data&&Array.isArray(data.items)){ for(const item of data.items) staged.push(item); }
                    else{ staged.push(data); }
                  }catch(e){
                    if(!firstError) firstError=f.name+' '+(e&&e.message?e.message:e);
                  }
                  uploaded+=Number(f.size||0);
                  updateProgress(step,totalBytes>0?Math.min(uploaded,totalBytes):i+1,totalBytes>0?totalBytes:files.length);
                }
                if(!staged.length){ finishProgress('导入','上传失败：'+(firstError||'没有可导入的文件'),true); return; }
                const token=newProgressToken();
                updateProgress('正在检查书库（0/'+staged.length+'）',0,staged.length);
                const stopPoll=await pollProgress(token,function(done,total){
                  updateProgress('正在检查书库（'+done+'/'+(total||staged.length)+'）',done,total||staged.length);
                });
                let ir;
                try{
                  ir=await fetch('/api/inspect?kind='+encodeURIComponent(uploadKind)+'&token='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({paths:staged.map(s=>s.path)})});
                }catch(e){
                  stopPoll(); finishProgress('导入','检查失败：'+(e&&e.message?e.message:e),true); return;
                }
                stopPoll();
                let idata={};
                try{ idata=await ir.json(); }catch(_){}
                if(!ir.ok){ finishProgress('导入','检查失败：'+(idata.error||('HTTP '+ir.status)),true); return; }
                inspect=idata.items||[];
                const dups=inspect.filter(i=>i.freshness!=='fresh');
                if(!dups.length){ await doImport(uploadKind, staged.map(s=>s.path), []); return; }
                progressRunning=false; progressPanel.style.display='none';
                showConfirm(uploadKind);
              }
              file.onchange=async()=>{
                const files=[...file.files]; file.value='';
                await uploadFiles(files);
              };
              // 从系统拖入文件：页面任意位置松手即走同一套上传/检查/导入流程（支持多文件）。
              const dropMask=document.getElementById('dropMask'), dropBox=document.getElementById('dropBox');
              let dropDepth=0;
              function hasFiles(e){
                const t=e.dataTransfer&&e.dataTransfer.types;
                return !!t&&Array.from(t).indexOf('Files')>=0;
              }
              function hideDrop(){ dropDepth=0; dropMask.classList.remove('show'); }
              window.addEventListener('dragenter',function(e){
                if(dragInternal||!hasFiles(e)||!currentKind().upload) return;
                e.preventDefault();
                dropDepth++;
                dropBox.textContent='松开导入'+currentKind().label;
                dropMask.classList.add('show');
              });
              window.addEventListener('dragover',function(e){
                if(dragInternal||!hasFiles(e)||!currentKind().upload) return;
                e.preventDefault();
                e.dataTransfer.dropEffect='copy';
                dropMask.classList.add('show');
              });
              window.addEventListener('dragleave',function(e){
                if(dragInternal||!hasFiles(e)||!currentKind().upload) return;
                dropDepth=Math.max(0,dropDepth-1);
                if(dropDepth===0) dropMask.classList.remove('show');
              });
              window.addEventListener('drop',function(e){
                if(dragInternal||!hasFiles(e)||!currentKind().upload) return;
                e.preventDefault();
                hideDrop();
                uploadFiles([...(e.dataTransfer.files||[])]);
              });
            }
            function showConfirm(confirmKind){
              const dups=inspect.filter(i=>i.freshness!=='fresh');
              const scopeText=dups.length<inspect.length?'部分':'所选';
              const summaryText=scopeText+'书籍与书架中现有书籍重复。';
              const mergeText='导入书架中已有书籍会自动合并用户设置、笔记、书签和修订。';
              const warnText='注意，如果导入的书籍用第三方编辑器修改过，会导致现有笔记、书签和修订位置出错。';
              summary.innerHTML='<p>'+esc(summaryText)+'</p><p>'+esc(mergeText)+'</p><p><b>'+esc(warnText)+'</b></p>';
              confirmList.innerHTML=inspect.map(i=>{
                const tag=i.freshness==='fresh'?'<span class="ok">全新</span>':(i.freshness==='newer'?'<span class="warn">比库中新</span>':'<span class="warn">已在库中</span>');
                return '<div class="row"><div><div>'+esc(bookName(i.name))+'</div><div class="muted">'+esc(i.author||'')+'</div></div><div>'+tag+'</div></div>';
              }).join('');
              panel.style.display='flex';
              document.getElementById('cancelImport').focus();
            }
            async function doImport(importKind, paths, replacePaths){
              panel.style.display='none';
              showProgress('导入','正在导入（0/'+paths.length+'）',0,paths.length);
              const token=newProgressToken();
              const stopPoll=await pollProgress(token,function(done,total){
                updateProgress('正在导入（'+done+'/'+(total||paths.length)+'）',done,total||paths.length);
              });
              try{
                const r=await fetch('/api/import?kind='+encodeURIComponent(importKind)+'&token='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({paths,replacePaths})});
                const data=await r.json().catch(function(){return {}});
                stopPoll();
                if(!r.ok) throw new Error(data.error||('HTTP '+r.status));
                const unit=itemUnit(importKind);
                const parts=[];
                if(data.imported>0) parts.push('成功导入 '+data.imported+' '+unit);
                if(data.duplicates>0) parts.push('跳过重复 '+data.duplicates+' '+unit);
                if(data.failed>0) parts.push('失败 '+data.failed+' '+unit);
                staged=[]; inspect=[]; if(importKind===kind) await refresh();
                finishProgress('导入', parts.join('，')||data.note||'没有可导入的文件', Number(data.failed||0)>0);
              }catch(e){
                stopPoll(); finishProgress('导入','导入失败：'+(e&&e.message?e.message:e),true);
              }
            }
            document.getElementById('cancelImport').onclick=async()=>{
              panel.style.display='none';
              await fetch('/api/discard?kind='+encodeURIComponent(pendingKind),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({paths:staged.map(s=>s.path)})});
              staged=[]; inspect=[];
            };
            document.getElementById('allImport').onclick=()=>doImport(pendingKind, staged.map(s=>s.path), inspect.filter(i=>i.freshness!=='fresh').map(i=>i.path));
            """ else ""}
            progressCancel.onclick=()=>{
              if(!progressRunning || !progressCancelHandler) return;
              progressCancel.disabled=true;
              progressCancel.textContent='取消中…';
              const handler=progressCancelHandler;
              try{ handler(); }catch(e){}
            };
            progressDone.onclick=closeProgress;
            </script></body></html>
        """.trimIndent()
    }
    /**
     * 下载中转页：由 sandbox iframe 加载，只做一件事——把页面递来的下载地址点成一次原生下载。
     *
     * 为什么不在页面里直接 `a.click()`：Chrome/Edge 对「从不安全来源发起的 HTTP 下载」直接拦，
     * 改由不透明源发起可以避开这条判定；文件仍由浏览器直接下载，不经过额外的缓冲或中转。
     */
    private fun downloadHelperPage(): String = """
        <!DOCTYPE html><html lang="zh"><head><meta charset="utf-8"><title>download</title></head><body>
        <script>
        window.addEventListener('message', function (e) {
          var m = e.data || {};
          if (m.type !== 'url' || !m.url) return;
          try {
            var a = document.createElement('a');
            a.href = m.url;
            if (m.name) a.download = m.name;
            document.body.appendChild(a);
            a.click();
            document.body.removeChild(a);
          } catch (err) {}
        });
        </script></body></html>
    """.trimIndent()

    private fun mimePage(name: String): String = "<!DOCTYPE html><html lang=\"zh\"><meta charset=\"utf-8\"><body>" +
        "<p style='color:#1a7f37'>${escape(name)} 已上传，正在导入</p>" +
        "<p><a href='/'>继续上传文件</a></p></body></html>"

    companion object {
        /** Wi-Fi 文件传输端口起点（避开字体上传页的 8080）。 */
        const val PORT = 8090

        private const val STREAM_BUF = 1024 * 1024

        /** 已完成的下载成品保留时长：过期项与临时文件在下次登记任务时清理；准备中的任务不清理。 */
        private const val DOWNLOAD_STATUS_TTL_MS = 10 * 60 * 1000L

        /** 旧单类型构造器使用的默认类别 id（页面上不显示切换标签）。 */
        private const val DEFAULT_KIND_ID = "default"

        private fun escape(text: String): String = text
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;")

        /**
         * RFC 5987 的 percent-encoding：只有 ASCII 字母、数字和 `-_.` 原样保留，其余字节一律 `%XX`。
         * 不能按 `Char.isLetterOrDigit()` 判断：它把 0x80–0xFF 的拉丁字母也算作字母，
         * 中文名的 UTF-8 字节（如 `E4`）会原样混进响应头，浏览器解析不了 `filename*`，
         * 只好退回 `filename="download.epub"`。
         */
        private fun encodeFileName(name: String): String = name.encodeToByteArray().joinToString("") { b ->
            val v = b.toInt() and 0xFF
            val c = v.toChar()
            if (v < 0x80 && (c.isLetterOrDigit() || c in "-_.")) c.toString()
            else "%" + v.toString(16).uppercase().padStart(2, '0')
        }

        /** 只认 `filename=` 的老客户端用它：书名本身是 ASCII 就照用，否则退回 `download.<扩展名>`。 */
        private fun asciiFallbackName(name: String, ext: String): String {
            val ascii = name.filter { it.code in 0x20..0x7E && it != '"' && it != '\\' }
            return if (ascii.substringBeforeLast('.', "").isNotBlank()) ascii else "download.$ext"
        }
    }
}

private data class DownloadJob(
    val status: TransferDownloadStatus,
    val filePath: String? = null,
    val fileName: String? = null,
    val atMillis: Long,
)

private data class ZipCentralEntry(
    val name: ByteArray,
    val crc: Int,
    val size: Long,
    val offset: Long,
)

private fun ByteArray.putLe16(offset: Int, value: Int) {
    this[offset] = (value and 0xFF).toByte()
    this[offset + 1] = ((value ushr 8) and 0xFF).toByte()
}

private fun ByteArray.putLe32(offset: Int, value: Long) {
    this[offset] = (value and 0xFF).toByte()
    this[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    this[offset + 2] = ((value ushr 16) and 0xFF).toByte()
    this[offset + 3] = ((value ushr 24) and 0xFF).toByte()
}
