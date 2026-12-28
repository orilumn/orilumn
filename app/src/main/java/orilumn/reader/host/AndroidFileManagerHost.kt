package orilumn.reader.host

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.flow.first
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.DeletedAnnotation
import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.data.bookmark.DeletedBookmark
import orilumn.reader.data.revision.DeletedRevision
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.settings.BookSettings
import orilumn.reader.data.settings.BookSettingsStore
import orilumn.reader.data.book.BookImporter
import orilumn.reader.data.book.BookRepository
import orilumn.reader.data.epub.EpubFingerprint
import orilumn.reader.data.epub.importKey
import orilumn.reader.data.epub.readEpubFingerprint
import orilumn.reader.engine.epub.BookEpubExporter
import orilumn.reader.ui.filemanager.ImportLibraryBook
import orilumn.reader.ui.filemanager.inspectBookImports
import java.util.concurrent.ConcurrentHashMap
import orilumn.reader.data.font.FontFace
import orilumn.reader.data.font.preferredFace
import orilumn.reader.data.font.weightSummary
import orilumn.reader.data.font.FontRepository
import orilumn.reader.io.Logger
import orilumn.reader.io.extractArchiveFiles
import orilumn.reader.net.TransferDownloadStage
import orilumn.reader.ui.filemanager.CoverLoader
import orilumn.reader.ui.filemanager.FileExportOutcome
import orilumn.reader.ui.filemanager.FileExportStage
import orilumn.reader.ui.filemanager.FileImportOutcome
import orilumn.reader.ui.filemanager.FileManagerCopy
import orilumn.reader.ui.filemanager.FileManagerHost
import orilumn.reader.ui.filemanager.FileManagerKind
import orilumn.reader.ui.filemanager.FileManagerMode
import orilumn.reader.ui.filemanager.FileManagerRequest
import orilumn.reader.ui.filemanager.FsEntry
import orilumn.reader.ui.filemanager.ImportCandidate
import orilumn.reader.ui.filemanager.ImportFreshness
import orilumn.reader.ui.filemanager.ImportInspection
import orilumn.reader.ui.filemanager.TransferSource
import orilumn.reader.ui.filemanager.classifyImportVersion
import orilumn.reader.ui.filemanager.duplicateExportNames
import orilumn.reader.ui.filemanager.leafName
import orilumn.reader.ui.filemanager.sanitizeExportFileName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Android 文件管理器宿主（平台壳）：目录枚举、导入/导出与上次目录记忆。
 *
 * 数据仍走既有书库/字体管线（[BookImporter]/[FontRepository]），不产生第二套事实来源；
 * 调用方须先在入口处取得存储访问权限，未取得时不得打开文件管理器。
 */
class AndroidFileManagerHost(
    private val context: Context,
    private val repository: BookRepository,
    private val importer: BookImporter,
    private val fontRepository: FontRepository,
    private val prefs: SharedPreferences,
    private val requestAccess: (onResult: (Boolean) -> Unit) -> Unit,
) : FileManagerHost {

    /** 图标模式封面缓存：一次目录浏览里同一文件只解析一次，避免反复读整本 EPUB。 */
    /** 图标模式的封面：缩略图 + 限流 + 失败也记账，见 [CoverLoader]。 */
    private val coverLoader = CoverLoader()

    /** 各存储卷的系统显示名，由 roots() 刷新；面包屑沿用同一说法。 */
    @Volatile
    private var volumeLabels: Map<String, String> = emptyMap()

    override suspend fun roots(): List<FsEntry> = withContext(Dispatchers.IO) {
        // 只列系统存储卷：应用私有书库/字库/缓存不是读者要浏览的文件系统，
        // 它们既不能作为导入来源，也没有必要占一排入口。
        if (!context.hasAllFilesAccess()) return@withContext emptyList()
        val internal = Environment.getExternalStorageDirectory()?.absolutePath
        val volumes = buildList {
            internal?.let { add(FsEntry(FileManagerCopy.INTERNAL_STORAGE, it, true)) }
            androidVolumes().forEach { (label, dir) ->
                val path = dir.absolutePath
                if (path == internal || !dir.isDirectory || !dir.canRead()) return@forEach
                add(FsEntry(label, path, true))
            }
        }.distinctBy { it.path }
        volumeLabels = volumes.associate { it.path to it.name }
        volumes
    }

    /**
     * 可移动卷（SD 卡、U 盘等），两路来源合并去重：
     *
     * 1. 系统卷列表：优先用 `directory`；Android 11+ 某些机型会返回 null，
     *    再用卷 UUID 拼 `/storage/<UUID>` 兜底——U 盘常见这条路径存在但 `directory` 为空。
     * 2. 各卷上的应用私有目录反推卷根，覆盖老系统与系统没给出路径的情况。
     */
    private fun androidVolumes(): List<Pair<String, File>> {
        val found = linkedMapOf<String, Pair<String, File>>() // 卷根路径 → (显示名, 目录)
        val labelByUuidPath = mutableMapOf<String, String>()
        val manager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        manager?.storageVolumes.orEmpty().forEach { volume ->
            val label = volume.getDescription(context).orEmpty()
            val uuid = volume.uuid?.takeIf { it.isNotBlank() }
            if (uuid != null) labelByUuidPath["/storage/$uuid"] = label
            val candidates = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    volume.directory?.let(::add)
                }
                if (uuid != null) add(File("/storage/$uuid"))
            }
            val dir = candidates.firstOrNull { it.isDirectory && it.canRead() } ?: return@forEach
            found[dir.absolutePath] = label.ifBlank { dir.name } to dir
        }

        val marker = "/Android/data/"
        context.getExternalFilesDirs(null).orEmpty().forEach { appDir ->
            val path = appDir?.absolutePath ?: return@forEach
            val cut = path.indexOf(marker)
            if (cut <= 0) return@forEach
            val dir = File(path.substring(0, cut))
            if (dir.absolutePath in found) return@forEach
            if (!dir.isDirectory || !dir.canRead()) return@forEach
            found[dir.absolutePath] = (labelByUuidPath[dir.absolutePath] ?: "存储卡") to dir
        }
        return found.values.toList()
    }

    override fun displayName(path: String): String {
        val storage = Environment.getExternalStorageDirectory()?.absolutePath
        return volumeLabels[path]
            ?: if (storage != null && path == storage) FileManagerCopy.INTERNAL_STORAGE
            else leafName(path)
    }

    override suspend fun listDirectory(path: String): List<FsEntry> = withContext(Dispatchers.IO) {
        val dir = File(path)
        if (!dir.isDirectory) return@withContext emptyList()
        dir.listFiles().orEmpty().mapNotNull { file ->
            runCatching {
                FsEntry(
                    name = file.name,
                    path = file.absolutePath,
                    isDirectory = file.isDirectory,
                    sizeBytes = if (file.isFile) file.length() else null,
                    isHidden = file.isHidden || file.name.startsWith("."),
                )
            }.getOrNull()
        }
    }

    override suspend fun coverForPath(path: String): ImageBitmap? =
        withContext(Dispatchers.IO) { coverLoader.load(path) }

    override suspend fun isAccessibleDirectory(path: String): Boolean = withContext(Dispatchers.IO) {
        File(path).let { it.isDirectory && it.canRead() }
    }

    override fun loadLastDirectory(mode: FileManagerMode): String? =
        prefs.getString(keyOf(mode), null)?.takeIf { it.isNotBlank() }

    override fun saveLastDirectory(mode: FileManagerMode, path: String) {
        prefs.edit().putString(keyOf(mode), path).apply()
    }

    override fun transferTempDir(): String =
        File(context.cacheDir, "file_transfer").apply { mkdirs() }.absolutePath

    override suspend fun importPaths(
        kind: FileManagerKind,
        paths: List<String>,
        replacePaths: Set<String>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): FileImportOutcome = withContext(Dispatchers.IO) {
        var imported = 0
        var failed = 0
        var duplicates = 0
        when (kind) {
            FileManagerKind.Book -> {
                // 可变清单：替换掉一本旧书或新导入一本后立即同步，避免同批里同书名的两份文件
                // 各自重复/覆盖一次；这也是「默认查重、明确要求更新才覆盖」的落点。
                val existing = repository.allBooks().toMutableList()
                paths.forEachIndexed { index, path ->
                    val fingerprint = cachedFingerprint(path)
                    val key = fingerprint?.importKey
                    val isDerived = key?.isDerived == true
                    val matches = if (key != null) {
                        existing.filter { key.isSameAs(it.toImportBookKey()) }
                    } else {
                        emptyList()
                    }
                    val replace = if (isDerived) matches.isNotEmpty() else path in replacePaths && matches.isNotEmpty()
                    if (!isDerived && matches.isNotEmpty() && !replace) {
                        duplicates++
                    } else {
                        // 同一本书更新：沿用被替换旧书的记录与附件合并；只有成功后才清理多余的重复旧记录。
                        val target = if (replace) matches.firstOrNull() else null
                        val result = importer.importPath(path, replaceBookId = target?.id)
                        if (result.isSuccess) {
                            // 谱系已在 BookImporter.importBytes 内按指纹补写，这里不再重复写。
                            val importedId = result.getOrNull() ?: target?.id
                            if (replace) {
                                matches.filter { it.id != target?.id }.forEach { old ->
                                    // 旧文件由下次启动的孤儿清理删除，避免误删仍在阅读页打开的路径。
                                    BookImporter.deleteCover(old.coverPath)
                                    repository.removeBook(old)
                                    existing.remove(old)
                                }
                                target?.let { existing.remove(it) }
                            }
                            imported++
                            importedId?.let { id ->
                                repository.getBook(id)?.let(existing::add)
                            }
                        } else {
                            failed++
                        }
                    }
                    deleteTemp(path)
                    onProgress(index + 1, paths.size)
                }
            }
            FileManagerKind.Font -> {
                paths.forEachIndexed { index, path ->
                    runCatching { fontRepository.importFile(File(path)) }
                        .onSuccess { faces -> if (faces.isEmpty()) failed++ else imported++ }
                        .onFailure { failed++ }
                    deleteTemp(path)
                    onProgress(index + 1, paths.size)
                }
            }
        }
        FileImportOutcome(imported = imported, failed = failed, duplicates = duplicates)
    }

    private fun cachedFingerprint(path: String): EpubFingerprint? {
        val file = File(path)
        if (!file.isFile) return null
        val identity = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        fingerprintCache[identity]?.let { return it }
        val fp = runCatching { readEpubFingerprint(path) }.getOrNull() ?: return null
        if (fingerprintCache.size >= 512) fingerprintCache.clear()
        fingerprintCache[identity] = fp
        return fp
    }

    override suspend fun expandImportArchives(
        kind: FileManagerKind,
        paths: List<String>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): List<String> = withContext(Dispatchers.IO) {
        if (kind.archiveExtensions.isEmpty()) {
            onProgress(paths.size, paths.size)
            return@withContext paths
        }
        val out = mutableListOf<String>()
        val dir = transferTempDir()
        paths.forEachIndexed { index, path ->
            val ext = path.substringAfterLast('.', "").lowercase()
            if (ext in kind.archiveExtensions) {
                val extracted = runCatching {
                    extractArchiveFiles(path, dir, kind.extensions)
                }.getOrDefault(emptyList())
                extracted.forEach { out += it.path }
            } else {
                out += path
            }
            onProgress(index + 1, paths.size)
        }
        out
    }

    override suspend fun inspectImport(
        kind: FileManagerKind,
        paths: List<String>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): ImportInspection = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        if (kind != FileManagerKind.Book) {
            val fresh = paths.mapIndexed { index, path ->
                onProgress(index + 1, paths.size)
                ImportCandidate(path, leafName(path))
            }
            return@withContext ImportInspection(fresh = fresh)
        }
        val books = repository.allBooks().map { ImportLibraryBook(it.id, it.title, it.author, it.filePath, it.sourceUid, it.derivedFromUid, it.derivedEditionId) }
        inspectBookImports(
            paths = paths,
            books = books,
            onProgress = onProgress,
            readFingerprint = { path -> cachedFingerprint(path) },
            readLibraryVersion = { book -> cachedFingerprint(book.filePath)?.versionAtMillis },
        ).also {
            Logger.i(
                "Orilumn.Import",
                "对照书库 ${paths.size} 本耗时 ${System.currentTimeMillis() - startedAt}ms",
            )
        }
    }

    override suspend fun sources(request: FileManagerRequest): List<TransferSource> =
        withContext(Dispatchers.IO) {
            when (request.kind) {
                FileManagerKind.Book -> request.sourceIds.mapNotNull { raw ->
                    val id = raw.toLongOrNull() ?: return@mapNotNull null
                    repository.getBook(id)?.let { book ->
                        TransferSource(
                            id = raw,
                            fileName = sanitizeExportFileName(book.title, FileManagerKind.Book),
                            sizeBytes = File(book.filePath).takeIf { it.isFile }?.length(),
                            detail = book.author?.takeIf { it.isNotBlank() },
                            hasCover = !book.coverPath.isNullOrBlank(),
                        )
                    }
                }
                FileManagerKind.Font -> {
                    val wanted = request.sourceIds.toSet()
                    fontRepository.list()
                        .filter { it.id.toString() in wanted && it.source == FontFace.SOURCE_IMPORTED }
                        .mapNotNull { face ->
                            val path = face.path ?: return@mapNotNull null
                            TransferSource(
                                id = face.id.toString(),
                                fileName = File(path).name,
                                sizeBytes = File(path).takeIf { it.isFile }?.length(),
                                detail = face.familyName,
                            )
                        }
                }
            }
        }

    override suspend fun libraryItems(kind: FileManagerKind): List<TransferSource> =
        withContext(Dispatchers.IO) {
            when (kind) {
                FileManagerKind.Book -> {
                    val links = repository.bookTagLinks().first()
                    val tagIdsByBook = links.groupBy({ it.bookId }, { it.tagId })
                    repository.allBooks().map { book ->
                        TransferSource(
                            id = book.id.toString(),
                            fileName = sanitizeExportFileName(book.title, FileManagerKind.Book),
                            sizeBytes = File(book.filePath).takeIf { it.isFile }?.length(),
                            detail = book.author?.takeIf { it.isNotBlank() },
                            hasCover = !book.coverPath.isNullOrBlank(),
                            tagIds = tagIdsByBook[book.id].orEmpty(),
                            addedAt = book.addedAt,
                            readTime = book.readTime,
                        )
                    }
                }
                FileManagerKind.Font -> {
                    val faces = fontRepository.list()
                    // 远程管理只列已导入字体：系统字体不在这里展示，也不提供下载/删除。
                    // 同一族只占一行，字体名与字重分两列。
                    faces
                        .filter { it.source == FontFace.SOURCE_IMPORTED }
                        .groupBy { it.familyName }
                        .mapNotNull { (family, rows) ->
                            val face = rows.preferredFace() ?: return@mapNotNull null
                            val path = face.path ?: rows.firstNotNullOfOrNull { it.path }
                                ?: return@mapNotNull null
                            val extension = File(path).extension.lowercase().takeIf { it.isNotBlank() }
                            TransferSource(
                                id = face.id.toString(),
                                // 下载名用族名 + 代表面真实后缀。
                                fileName = extension?.let { "$family.$it" } ?: family,
                                sizeBytes = File(path).takeIf { it.isFile }?.length(),
                                detail = rows.weightSummary().takeIf { it.isNotBlank() },
                            )
                        }
                }
            }
        }

    override suspend fun libraryTags(kind: FileManagerKind): List<Pair<Long, String>> =
        withContext(Dispatchers.IO) {
            if (kind != FileManagerKind.Book) return@withContext emptyList()
            repository.bookTags().first().map { it.id to it.name }
        }

    override suspend fun deleteLibraryItem(kind: FileManagerKind, id: String): Boolean =
        withContext(Dispatchers.IO) {
            when (kind) {
                FileManagerKind.Book -> {
                    val bookId = id.toLongOrNull() ?: return@withContext false
                    val book = repository.getBook(bookId) ?: return@withContext false
                    repository.removeBook(book)
                    runCatching { File(book.filePath).delete() }
                    BookImporter.deleteCover(book.coverPath)
                    true
                }
                FileManagerKind.Font -> {
                    val fontId = id.toLongOrNull() ?: return@withContext false
                    val face = fontRepository.list()
                        .firstOrNull { it.id == fontId && it.source == FontFace.SOURCE_IMPORTED }
                        ?: return@withContext false
                    runCatching { fontRepository.deleteFamily(face.familyName) }.isSuccess
                }
            }
        }

    override suspend fun coverForSource(request: FileManagerRequest, sourceId: String): ByteArray? =
        withContext(Dispatchers.IO) {
            if (request.kind != FileManagerKind.Book) return@withContext null
            val id = sourceId.toLongOrNull() ?: return@withContext null
            val original = repository.getBook(id)?.coverPath ?: return@withContext null
            // 远程管理页与书架一致：优先缩略图，尚未补齐时回退原图。
            val thumb = BookImporter.thumbPathFor(original)
            val cover = sequenceOf(thumb, original)
                .filterNotNull()
                .map(::File)
                .firstOrNull { it.isFile }
                ?: return@withContext null
            runCatching { cover.readBytes() }.getOrNull()
        }

    override suspend fun sourcePath(request: FileManagerRequest, sourceId: String): String? =
        prepareSource(request, sourceId) { _, _, _ -> }

    override suspend fun prepareSource(
        request: FileManagerRequest,
        sourceId: String,
        onProgress: (stage: TransferDownloadStage, done: Long, total: Long) -> Unit,
    ): String? =
        withContext(Dispatchers.IO) {
            when (request.kind) {
                FileManagerKind.Book -> {
                    val id = sourceId.toLongOrNull() ?: return@withContext null
                    val book = repository.getBook(id) ?: return@withContext null
                    val original = book.filePath.takeIf { File(it).isFile } ?: return@withContext null
                    exportBookCopy(request, id, original, onProgress)
                }
                FileManagerKind.Font -> {
                    val id = sourceId.toLongOrNull() ?: return@withContext null
                    fontRepository.list()
                        .firstOrNull { it.id == id && it.source == FontFace.SOURCE_IMPORTED }
                        ?.path
                        ?.takeIf { File(it).isFile }
                }
            }
        }

    /**
     * 书副本导出（笔记附件）：源路径仍是书库原件本身（无笔记时
     * 无需产物）；导出失败也退回原件路径——调用方按「已在目标位置/原件」处理。
     */
    private suspend fun exportBookCopy(
        request: FileManagerRequest,
        id: Long,
        original: String,
        onProgress: (stage: TransferDownloadStage, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): String? = withContext(Dispatchers.IO) {
        val payload = loadExportPayload(request, id) ?: return@withContext original
        if (payload.isEmpty) return@withContext original
        val output = exportTempPath(id)
        if (BookEpubExporter.export(
                original,
                output,
                payload.annotations,
                payload.removed,
                payload.bookmarks,
                payload.bookmarkRemoved,
                payload.settings,
                payload.revisions,
                payload.revisionRemoved,
                bakeRevisions = request.bakeRevisions,
                derivedAtMillis = System.currentTimeMillis(),
                onProgress = { stage, done, total ->
                    onProgress(
                        when (stage) {
                            BookEpubExporter.Progress.Prepare -> TransferDownloadStage.Prepare
                            BookEpubExporter.Progress.Bake -> TransferDownloadStage.Bake
                            BookEpubExporter.Progress.Package -> TransferDownloadStage.Package
                        },
                        done,
                        total,
                    )
                },
            )
        ) {
            output
        } else {
            runCatching { File(output).delete() }
            original
        }
    }

    private data class ExportPayload(
        val annotations: List<Annotation>,
        val removed: List<DeletedAnnotation>,
        val bookmarks: List<Bookmark>,
        val bookmarkRemoved: List<DeletedBookmark>,
        val revisions: List<TextRevision>,
        val revisionRemoved: List<DeletedRevision>,
        val settings: BookSettings?,
    ) {
        val isEmpty: Boolean
            get() = annotations.isEmpty() && removed.isEmpty() && bookmarks.isEmpty() &&
                bookmarkRemoved.isEmpty() && revisions.isEmpty() && revisionRemoved.isEmpty() &&
                (settings == null || settings.isEmpty)
    }

    private suspend fun loadExportPayload(request: FileManagerRequest, id: Long): ExportPayload? = try {
        ExportPayload(
            annotations = if (request.includeNotes) repository.annotationsForBook(id) else emptyList(),
            removed = if (request.includeNotes) repository.deletedAnnotationsForBook(id) else emptyList(),
            bookmarks = if (request.includeBookmarks) repository.bookmarksForBook(id) else emptyList(),
            bookmarkRemoved = if (request.includeBookmarks) {
                repository.deletedBookmarksForBook(id)
            } else {
                emptyList()
            },
            revisions = if (request.includeRevisions) repository.textRevisionsForBook(id) else emptyList(),
            revisionRemoved = if (request.includeRevisions) {
                repository.deletedRevisionsForBook(id)
            } else {
                emptyList()
            },
            settings = if (request.includeBookSettings) {
                BookSettingsStore(File(context.filesDir, "settings").absolutePath).load(id)
            } else {
                null
            },
        )
    } catch (e: Exception) {
        Logger.w("Orilumn.Export", "读取导出内容失败 book=$id ${e::class.simpleName}")
        null
    }

    override suspend fun streamSource(
        request: FileManagerRequest,
        sourceId: String,
        emit: (ByteArray) -> Unit,
        onProgress: (stage: TransferDownloadStage, done: Long, total: Long) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        when (request.kind) {
            FileManagerKind.Book -> {
                val id = sourceId.toLongOrNull() ?: return@withContext false
                val book = repository.getBook(id) ?: return@withContext false
                val original = book.filePath.takeIf { File(it).isFile } ?: return@withContext false
                val payload = loadExportPayload(request, id)
                if (payload == null || payload.isEmpty) return@withContext streamFile(original, emit, onProgress)
                val temp = exportTempPath(id)
                val exported = BookEpubExporter.export(
                    original, temp, payload.annotations, payload.removed,
                    payload.bookmarks, payload.bookmarkRemoved, payload.settings,
                    payload.revisions, payload.revisionRemoved,
                    bakeRevisions = request.bakeRevisions,
                    derivedAtMillis = System.currentTimeMillis(),
                    onProgress = { stage, done, total ->
                        onProgress(
                            when (stage) {
                                BookEpubExporter.Progress.Prepare -> TransferDownloadStage.Prepare
                                BookEpubExporter.Progress.Bake -> TransferDownloadStage.Bake
                                BookEpubExporter.Progress.Package -> TransferDownloadStage.Package
                            },
                            done,
                            total,
                        )
                    },
                )
                if (exported) {
                    val ok = streamFile(temp, emit, onProgress)
                    runCatching { File(temp).delete() }
                    return@withContext ok
                }
                runCatching { File(temp).delete() }
                var emitted = false
                val ok = BookEpubExporter.exportStreaming(
                    original,
                    { chunk ->
                        emitted = true
                        emit(chunk)
                    },
                    payload.annotations,
                    payload.removed,
                    payload.bookmarks,
                    payload.bookmarkRemoved,
                    payload.settings,
                    payload.revisions,
                    payload.revisionRemoved,
                )
                if (ok || emitted) true else streamFile(original, emit, onProgress)
            }
            FileManagerKind.Font -> {
                val fontId = sourceId.toLongOrNull() ?: return@withContext false
                val path = fontRepository.list()
                    .firstOrNull { it.id == fontId && it.source == FontFace.SOURCE_IMPORTED }
                    ?.path
                    ?.takeIf { File(it).isFile }
                    ?: return@withContext false
                streamFile(path, emit, onProgress)
            }
        }
    }

    private fun streamFile(
        path: String,
        emit: (ByteArray) -> Unit,
        onProgress: ((TransferDownloadStage, Long, Long) -> Unit)?,
    ): Boolean = try {
        val total = File(path).length()
        var done = 0L
        onProgress?.invoke(TransferDownloadStage.Copy, 0, total)
        File(path).inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) {
                    emit(buf.copyOf(n))
                    done += n
                    onProgress?.invoke(TransferDownloadStage.Copy, done, total)
                }
            }
        }
        true
    } catch (e: Exception) {
        Logger.w("Orilumn.Export", "流式读取失败 ${e::class.simpleName}")
        false
    }

    /** 清掉过期的历史导出临时产物。 */
    private fun cleanExpiredTempArtifacts() {
        val dir = File(transferTempDir()).apply { mkdirs() }
        val now = System.currentTimeMillis()
        dir.listFiles()
            ?.filter {
                // "revised-" 是书副本临时文件的改名前旧前缀，一并清理，不留孤儿文件。
                (it.name.startsWith("export-") || it.name.startsWith("revised-")) &&
                    now - it.lastModified() > REVISED_TTL_MS
            }
            ?.forEach { runCatching { it.delete() } }
    }

    /** 导出副本临时 EPUB：每次取唯一文件名，读方（本地复制 / 浏览器下载）用完前不会被同名覆盖。 */
    private fun exportTempPath(bookId: Long): String {
        cleanExpiredTempArtifacts()
        return File.createTempFile("export-$bookId-", ".epub", File(transferTempDir())).absolutePath
    }

    override suspend fun exportSources(
        request: FileManagerRequest,
        destinationDirs: List<String>,
        overwrite: Boolean,
        onProgress: (done: Int, total: Int) -> Unit,
        onStage: (stage: FileExportStage, done: Int, total: Int) -> Unit,
    ): FileExportOutcome = withContext(Dispatchers.IO) {
        val sources = sources(request)
        if (sources.isEmpty()) return@withContext FileExportOutcome(note = "没有找到要导出的内容")
        // 同一批里书名/文件名可能重名：这些目标也要先问一次，读者确认后才让后一个覆盖前一个。
        val duplicateNames = duplicateExportNames(sources.map { it.fileName })
        val total = sources.size * destinationDirs.size
        var done = 0
        var written = 0
        var overwritten = 0
        var failed = 0
        val conflicts = linkedSetOf<String>()

        // 先统一检查同名目标（含源文件本身）：有冲突就一个都不写，等用户确认覆盖后整体重试。
        onStage(FileExportStage.Check, 0, total)
        if (!overwrite) {
            var checked = 0
            for (dir in destinationDirs) {
                for (src in sources) {
                    val target = File(dir, src.fileName)
                    val duplicated = src.fileName.lowercase() in duplicateNames
                    if (!duplicated && !target.exists()) {
                        checked++
                        onStage(FileExportStage.Check, checked, total)
                        continue
                    }
                    conflicts += target.absolutePath
                    checked++
                    onStage(FileExportStage.Check, checked, total)
                }
            }
            if (conflicts.isNotEmpty()) {
                return@withContext FileExportOutcome(conflicts = conflicts.toList())
            }
        }
        onStage(FileExportStage.Check, total, total)

        val sourcePaths = LinkedHashMap<String, String?>()
        onStage(FileExportStage.Prepare, 0, sources.size)
        sources.forEachIndexed { index, src ->
            sourcePaths[src.id] = sourcePath(request, src.id)
            onStage(FileExportStage.Prepare, index + 1, sources.size)
        }
        // 导出副本（笔记附件）的源是临时文件：若目标恰好是书库原件
        // （读者把导出目录选成了库目录），仍按「已在目标位置」处理，绝不让副本盖掉原件。
        val originalPaths = if (request.includeNotes || request.includeBookSettings ||
            request.includeBookmarks || request.includeRevisions
        ) {
            sources.mapNotNull { src ->
                src.id.toLongOrNull()?.let { id -> repository.getBook(id)?.filePath }?.let { src.id to it }
            }.toMap()
        } else {
            emptyMap()
        }
        onStage(FileExportStage.Copy, 0, total)
        for (dir in destinationDirs) {
            for (src in sources) {
                val target = File(dir, src.fileName)
                val existed = target.exists()
                val source = sourcePaths[src.id]
                // 目标目录就是库目录时，源文件与目标可能是同一个文件：copyTo 会先删目标，
                // 等于删掉源文件本身。确认覆盖后按「已在目标位置」处理，不重复写盘。
                val same = source != null && runCatching {
                    val targetCanonical = target.canonicalFile
                    File(source).canonicalFile == targetCanonical ||
                        originalPaths[src.id]?.let { File(it).canonicalFile == targetCanonical } == true
                }.getOrDefault(false)
                val ok = source != null && (same || runCatching {
                    target.parentFile?.mkdirs()
                    File(source).copyTo(target, overwrite = true)
                }.isSuccess)
                done++
                onProgress(done, total)
                onStage(FileExportStage.Copy, done, total)
                if (!ok) failed++ else if (existed) overwritten++ else written++
            }
        }
        // 清理本次导出的临时文件（审查 §7.1-2）：书副本（export-）、批注集合（annotations-）
        // 与旧前缀（revised-）产物都是本次请求现造的临时文件，复制完即删，
        // 不依赖过期清理（只在下一次创建时触发、还受 1 小时 TTL）。
        // 前缀 + 临时目录双守卫：书库原件绝不在此列。
        val tempDir = File(transferTempDir()).canonicalPath
        sourcePaths.values.filterNotNull().forEach { path ->
            val file = File(path)
            if ((file.name.startsWith("export-") || file.name.startsWith("annotations-") ||
                    file.name.startsWith("revised-")) &&
                runCatching { file.canonicalPath.startsWith(tempDir) }.getOrDefault(false)
            ) {
                runCatching { file.delete() }
            }
        }
        FileExportOutcome(written = written, failed = failed, overwritten = overwritten)
    }

    override fun needsAllFilesAccess(): Boolean = !context.hasAllFilesAccess()

    override fun requestAllFilesAccess(onResult: (Boolean) -> Unit) = requestAccess(onResult)

    override fun deleteTempUpload(path: String) { deleteTemp(path) }

    /** 上传落到暂存目录的文件，导入后即清理；用户自己目录里的文件不动。 */
    private fun deleteTemp(path: String) {
        if (path.startsWith(transferTempDir())) runCatching { File(path).delete() }
    }

    private fun keyOf(mode: FileManagerMode): String =
        if (mode == FileManagerMode.Import) KEY_IMPORT_DIR else KEY_EXPORT_DIR

    companion object {
        const val KEY_IMPORT_DIR = "file_manager_import_dir"
        const val KEY_EXPORT_DIR = "file_manager_export_dir"
        private const val REVISED_TTL_MS = 60L * 60 * 1000
        private val fingerprintCache = ConcurrentHashMap<String, EpubFingerprint>()
    }
}
