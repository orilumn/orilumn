package orilumn.reader.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import orilumn.reader.data.settings.ReaderSettingsStore
import orilumn.reader.io.Logger
import orilumn.reader.net.FileTransferServer
import orilumn.reader.ui.filemanager.FileManagerKind
import orilumn.reader.ui.filemanager.FileManagerMode
import orilumn.reader.ui.filemanager.FileManagerRequest
import orilumn.reader.ui.filemanager.createTransferServer
import orilumn.reader.ui.network.NetworkServiceHost
import orilumn.reader.ui.network.NetworkServiceState
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.random.Random

private const val TAG = "Orilumn.NetworkService.Desktop"
private const val PREF_PORT = "network_service_port"
private const val PREF_AUTO_START = "network_service_auto_start"
private const val CONTROL_PORT = 18123
private const val TOKEN_FILE = "network-service.token"

/** 握手轮询间隔。 */
private const val POLL_INTERVAL_MS = 1000L

/** 等后台进程出现的时间：只有系统确实已装载自启项时才等，避免“启动中”空转。 */
private const val PROCESS_APPEAR_WAIT_MS = 20_000L

/** 后台进程已经存在、但控制端口还没响应时，最多等它冷启动多久。 */
private const val COLD_START_WAIT_MS = 90_000L

/** 只在启动/停止动作里等控制端口时，给“进程即将出现”留的短窗口。 */
private const val PROCESS_PROBE_MS = 1_500L

/** 桌面网络服务：GUI 通过 localhost 控制已运行的无窗口服务进程。 */
internal class DesktopNetworkServiceHost(
    private val store: DesktopShelfStore,
    private val shelfHost: DesktopShelfHost,
) : NetworkServiceHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(loadInitialState())
    override val state: StateFlow<NetworkServiceState> = _state
    private var handshake: Job? = null

    override val autoStartLabel: String = "随系统启动"
    override val showsBackgroundSettings: Boolean = false

    override fun hintLines(): List<String> = listOf(
        "网络服务打开后，同一局域网内所有电脑（包括本机）均可通过浏览器管理本机书库，目前仅支持上传和下载。",
        "网络服务在独立后台进程中运行，关闭 Orilumn 窗口不会停止服务；可在应用内关闭，或在系统任务管理器/进程管理器中结束 Orilumn 后台服务进程。",
        "开启“随系统启动”后，登录系统后会自动在后台启动网络服务，不会弹出窗口。",
    )

    init {
        // GUI 可能比后台服务先起来（登录时两者都由系统拉起），首屏不能直接判“已停止”。
        handshake = scope.launch { handshakeWithHeadless() }
    }

    private fun loadInitialState(): NetworkServiceState {
        val port = store.loadPref(PREF_PORT, "0").toIntOrNull() ?: 0
        val auto = store.loadPref(PREF_AUTO_START, "false").toBoolean()
        // “随系统启动”开着时，后台服务本该由系统拉起：先如实显示“启动中”，
        // 等握手确认是运行中还是确实没有进程，避免首屏误报“已停止”。
        return NetworkServiceState(port = port, autoStart = auto, starting = auto)
    }

    private fun persist(port: Int = _state.value.port, autoStart: Boolean = _state.value.autoStart) {
        store.savePref(PREF_PORT, port.toString())
        store.savePref(PREF_AUTO_START, autoStart.toString())
    }

    fun close() {
        scope.cancel()
    }

    override fun setRunning(running: Boolean) {
        handshake?.cancel()
        scope.launch {
            when {
                running && _state.value.running -> Unit
                running -> startOrDelegate()
                else -> stopOrDelegate()
            }
        }
    }

    override fun setAutoStart(enabled: Boolean) {
        persist(autoStart = enabled)
        _state.update { it.copy(autoStart = enabled) }
        scope.launch {
            val result = DesktopAutoStart.setEnabled(enabled)
            if (result != null) _state.update { it.copy(error = result) }
            else _state.update { it.copy(error = null) }
        }
    }

    override fun setPort(port: Int) {
        if (port !in 1024..65535) return
        handshake?.cancel()
        persist(port = port)
        _state.update { it.copy(port = port, error = null) }
        scope.launch {
            if (_state.value.running || _state.value.starting) {
                val resp = DesktopNetworkControl.send("set-port", mapOf("port" to port.toString()))
                if (resp?.ok == true) {
                    refresh()
                } else {
                    // 控制端口没起来（后台进程可能还在冷启动）：交给启动流程等它，别再判成停止。
                    _state.update { it.copy(running = false, starting = false, address = null) }
                    startOrDelegate(port)
                }
            }
        }
    }

    override fun randomPort(): Int {
        val port = Random.nextInt(20000, 60000)
        setPort(port)
        return port
    }

    override fun openInBrowser(url: String) {
        runCatching {
            val desktop = java.awt.Desktop.getDesktop()
            desktop.browse(java.net.URI(url))
        }.onFailure { Logger.w(TAG, "open browser failed: ${it.message}") }
    }

    private suspend fun refresh() {
        val status = DesktopNetworkControl.status()
        if (status != null) applyStatus(status) else settleStopped()
    }

    private fun applyStatus(status: ControlStatus) {
        _state.update {
            it.copy(
                running = status.running,
                starting = status.starting,
                address = status.address,
                port = status.port.takeIf { p -> p > 0 } ?: it.port,
                autoStart = store.loadPref(PREF_AUTO_START, "false").toBoolean(),
                error = status.error,
            )
        }
    }

    private fun settleStopped(error: String? = null) {
        _state.update { it.copy(running = false, starting = false, address = null, error = error) }
    }

    /**
     * 首屏握手：控制端口没响应时先看后台进程是否已经在（只是还在冷启动），
     * 或“随系统启动”下再给 launchd 一点拉起时间；期间如实显示“启动中”，
     * 只有确认没有后台进程才落“已停止”。
     */
    private suspend fun handshakeWithHeadless() {
        val began = System.currentTimeMillis()
        // 只有自启项真的被系统装载、且进程还没出现时才等；用户删过或卸载了自启项，
        // 就不能把“启动中”空转几十秒再翻成“已停止”。
        val autoStart = store.loadPref(PREF_AUTO_START, "false").toBoolean()
        val launchPending = autoStart && DesktopAutoStart.isLaunchPending()
        var waitingProcessLogged = false
        while (true) {
            val status = DesktopNetworkControl.status()
            if (status != null) {
                applyStatus(status)
                if (!status.starting) {
                    Logger.i(TAG, "handshake: control up, running=${status.running}, address=${status.address}")
                    return
                }
            } else {
                val elapsed = System.currentTimeMillis() - began
                val alive = DesktopNetworkService.isHeadlessProcessAlive()
                when {
                    alive -> {
                        if (!waitingProcessLogged) {
                            waitingProcessLogged = true
                            Logger.i(TAG, "handshake: headless process alive, waiting for control port")
                        }
                        _state.update { it.copy(running = false, starting = true, address = null, error = null) }
                        if (elapsed > COLD_START_WAIT_MS) {
                            Logger.w(TAG, "handshake: cold start timed out")
                            settleStopped("后台网络服务启动超时，请关闭后重试")
                            return
                        }
                    }
                    launchPending && elapsed < PROCESS_APPEAR_WAIT_MS -> {
                        _state.update { it.copy(running = false, starting = true, address = null, error = null) }
                    }
                    else -> {
                        // 自启项已装载却始终没等到进程：这是真的没起来，给一句原因，
                        // 不让“启动中”无声无息地翻成“已停止”。
                        settleStopped(
                            if (launchPending) "后台网络服务未能启动，可在本页手动打开" else null,
                        )
                        return
                    }
                }
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    /** 等控制端口可用；后台进程在冷启动时最多等 [timeoutMs]，确认没进程就提前返回。 */
    private suspend fun awaitControl(timeoutMs: Long): ControlStatus? {
        val began = System.currentTimeMillis()
        while (true) {
            DesktopNetworkControl.status()?.let { return it }
            val elapsed = System.currentTimeMillis() - began
            if (elapsed >= timeoutMs) return null
            if (!DesktopNetworkService.isHeadlessProcessAlive() && elapsed >= PROCESS_PROBE_MS) return null
            delay(POLL_INTERVAL_MS)
        }
    }

    private suspend fun startOrDelegate(port: Int = ensurePort()) {
        _state.update { it.copy(starting = true, error = null, port = port) }
        // 后台进程可能已经在冷启动（登录时 launchd 先拉起它）：等它就绪，别再起第二个。
        var status = awaitControl(COLD_START_WAIT_MS)
        if (status == null) {
            if (DesktopNetworkService.isHeadlessProcessAlive()) {
                settleStopped("后台网络服务启动超时，请关闭后重试")
                return
            }
            if (!DesktopNetworkService.launchHeadlessProcess()) {
                settleStopped("无法启动后台网络服务进程")
                return
            }
            status = awaitControl(COLD_START_WAIT_MS)
            if (status == null) {
                settleStopped("后台网络服务未响应")
                return
            }
        }
        if (status.running && status.port == port) {
            applyStatus(status)
            return
        }
        val resp = DesktopNetworkControl.send("start", mapOf("port" to port.toString()))
        if (resp?.ok == true) refresh()
        else settleStopped(resp?.error ?: "无法控制已运行的网络服务")
    }

    private suspend fun stopOrDelegate() {
        val resp = DesktopNetworkControl.send("stop")
        if (resp?.ok == true) refresh()
        else _state.update { it.copy(running = false, starting = false, address = null, error = resp?.error) }
    }

    private fun ensurePort(): Int {
        val current = _state.value.port
        if (current in 1024..65535) return current
        val p = Random.nextInt(20000, 60000)
        persist(port = p)
        _state.update { it.copy(port = p) }
        return p
    }
}

internal data class ControlStatus(
    val running: Boolean,
    val starting: Boolean = false,
    val address: String? = null,
    val port: Int = 0,
    val error: String? = null,
)

internal data class ControlResponse(val ok: Boolean, val error: String? = null, val status: ControlStatus? = null)

internal object DesktopNetworkControl {
    private fun tokenFile(): File = File(DesktopPaths.root, TOKEN_FILE)

    fun ensureToken(): String {
        val f = tokenFile()
        if (f.isFile) return runCatching { f.readText().trim() }.getOrNull().takeUnless { it.isNullOrBlank() }
            ?: createToken(f)
        return createToken(f)
    }

    private fun createToken(f: File): String {
        f.parentFile.mkdirs()
        val token = UUID.randomUUID().toString() + UUID.randomUUID().toString()
        f.writeText(token)
        return token
    }

    fun readToken(): String? = runCatching { tokenFile().takeIf { it.isFile }?.readText()?.trim() }.getOrNull()?.takeUnless { it.isBlank() }

    fun status(): ControlStatus? = send("status")?.status

    fun send(action: String, params: Map<String, String> = emptyMap()): ControlResponse? {
        val token = readToken() ?: return null
        return runCatching {
            val url = URL("http://127.0.0.1:$CONTROL_PORT/control")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 500
                readTimeout = 1000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            val body = buildString {
                append("token=").append(enc(token))
                append("&action=").append(enc(action))
                for ((k, v) in params) append('&').append(enc(k)).append('=').append(enc(v))
            }
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.readText().orEmpty()
            parseResponse(text)
        }.getOrNull()
    }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    private fun parseResponse(text: String): ControlResponse {
        fun field(name: String): String? = Regex("\"$name\"\\s*:\\s*(\"(?:\\\\.|[^\"])*\"|true|false|null|-?\\d+)").find(text)?.groupValues?.get(1)?.let {
            when {
                it == "true" -> "true"
                it == "false" -> "false"
                it == "null" -> null
                it.startsWith('"') -> it.substring(1, it.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
                else -> it
            }
        }
        val ok = field("ok") == "true"
        val error = field("error")
        val hasStatus = text.contains("\"status\"")
        val status = if (hasStatus) ControlStatus(
            running = field("running") == "true",
            starting = field("starting") == "true",
            address = field("address"),
            port = field("port")?.toIntOrNull() ?: 0,
            error = field("statusError"),
        ) else null
        return ControlResponse(ok, error, status)
    }

    fun jsonResponse(resp: ControlResponse): String {
        val status = resp.status
        val statusJson = if (status == null) "null" else """{"running":${status.running},"starting":${status.starting},"address":${jsonStr(status.address)},"port":${status.port},"statusError":${jsonStr(status.error)}}"""
        return """{"ok":${resp.ok},"error":${jsonStr(resp.error)},"status":$statusJson}"""
    }

    private fun jsonStr(s: String?): String = if (s == null) "null" else "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

internal object DesktopNetworkService {
    private const val HEADLESS_ARG = "--headless-network-service"

    /** 后台服务进程是否已经在（可能只是还没加载完、控制端口未监听）。 */
    fun isHeadlessProcessAlive(): Boolean = runCatching {
        ProcessHandle.allProcesses().anyMatch { handle ->
            val info = handle.info()
            info.arguments().orElse(EMPTY_ARGS).any { it == HEADLESS_ARG } ||
                info.commandLine().orElse("").contains(HEADLESS_ARG)
        }
    }.getOrDefault(false)

    private val EMPTY_ARGS = emptyArray<String>()

    fun runHeadless() {
        DesktopPaths.ensure()
        val store = DesktopShelfStore(DesktopPaths.root)
        runBlocking { store.load() }
        val shelfHost = DesktopShelfHost(store)
        val service = HeadlessNetworkService(store, shelfHost)
        val token = DesktopNetworkControl.ensureToken()
        val server = ControlHttpServer(token, service)
        val started = server.start()
        if (!started) {
            Logger.w(TAG, "control server already running or port unavailable")
            return
        }
        val autoStart = store.loadPref(PREF_AUTO_START, "false").toBoolean()
        val port = store.loadPref(PREF_PORT, "0").toIntOrNull() ?: 0
        if (autoStart && port in 1024..65535) service.start(port)
        Runtime.getRuntime().addShutdownHook(thread(start = false) {
            runCatching { service.stop() }
            runCatching { server.stop() }
        })
        Logger.i(TAG, "headless network service ready")
        try { Thread.currentThread().join() } catch (_: InterruptedException) {}
    }

    fun launchHeadlessProcess(): Boolean {
        val cmd = runCatching { DesktopAutoStart.launchCommand() }.getOrElse {
            Logger.w(TAG, "build launch command failed: ${it.message}")
            return false
        }
        return runCatching {
            ProcessBuilder(cmd)
                .directory(File(System.getProperty("user.dir")))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            true
        }.onFailure { Logger.w(TAG, "launch headless failed: ${it.message}") }.getOrDefault(false)
    }
}

private class HeadlessNetworkService(
    private val store: DesktopShelfStore,
    private val shelfHost: DesktopShelfHost,
) {
    @Volatile private var server: FileTransferServer? = null
    @Volatile private var status: ControlStatus = loadStatus()

    private fun loadStatus(): ControlStatus = ControlStatus(
        running = false,
        port = store.loadPref(PREF_PORT, "0").toIntOrNull() ?: 0,
        error = null,
    )

    @Synchronized
    fun status(): ControlStatus = status

    @Synchronized
    fun start(port: Int): ControlStatus {
        if (port !in 1024..65535) {
            status = status.copy(running = false, starting = false, error = "端口号需在 1024–65535 之间")
            return status
        }
        stopServerOnly()
        status = status.copy(running = false, starting = true, port = port, error = null)
        store.savePref(PREF_PORT, port.toString())
        val settingsDir = DesktopPaths.settingsDir.absolutePath
        val host = DesktopFileManagerHost(store, shelfHost)
        val srv = host.createTransferServer(
            kinds = listOf(FileManagerKind.Book, FileManagerKind.Font),
            requestFor = { kind ->
                val settings = runCatching {
                    ReaderSettingsStore(settingsDir).load()
                }.getOrNull()
                val includeNotes = settings?.exportNotes ?: true
                val includeBookSettings = settings?.exportBookSettings ?: true
                val includeBookmarks = settings?.exportBookmarks ?: true
                val includeRevisions = settings?.exportRevisions ?: true
                FileManagerRequest(
                    mode = FileManagerMode.Export,
                    kind = kind,
                    includeNotes = includeNotes,
                    includeBookSettings = includeBookSettings,
                    includeBookmarks = includeBookmarks,
                    includeRevisions = includeRevisions,
                    bakeRevisions = includeRevisions && (settings?.exportRevisionsIntoText ?: false),
                )
            },
        )
        return when (val result = srv.startOn(port)) {
            is FileTransferServer.StartResult.Ok -> {
                server = srv
                status = ControlStatus(running = true, starting = false, address = result.address, port = port, error = null)
                status
            }
            FileTransferServer.StartResult.NoLan -> {
                status = ControlStatus(running = false, starting = false, address = null, port = port, error = "没有可用的局域网连接，请先连接网络")
                status
            }
            FileTransferServer.StartResult.PortUnavailable -> {
                status = ControlStatus(running = false, starting = false, address = null, port = port, error = "端口 $port 已被占用，请换一个端口或点“随机”")
                status
            }
        }
    }

    @Synchronized
    fun stop(): ControlStatus {
        stopServerOnly()
        status = status.copy(running = false, starting = false, address = null, error = null)
        return status
    }

    @Synchronized
    private fun stopServerOnly() {
        runCatching { server?.stop() }
        server = null
    }
}

private class ControlHttpServer(
    private val token: String,
    private val service: HeadlessNetworkService,
) {
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    fun start(): Boolean {
        return runCatching {
            val ss = ServerSocket(CONTROL_PORT, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            running = true
            thread(isDaemon = true, name = "orilumn-network-control") {
                while (running) {
                    val socket = runCatching { ss.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { handle(socket) }
                }
            }
            true
        }.getOrDefault(false)
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handle(socket: java.net.Socket) {
        socket.use { s ->
            s.soTimeout = 2000
            val rawIn = s.getInputStream()
            val requestLine = readAsciiLine(rawIn) ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = readAsciiLine(rawIn) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            val len = headers["content-length"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val bodyBytes = ByteArray(len)
            var read = 0
            while (read < len) {
                val n = rawIn.read(bodyBytes, read, len - read)
                if (n <= 0) break
                read += n
            }
            val body = String(bodyBytes, 0, read, StandardCharsets.UTF_8)
            val resp = if (!requestLine.startsWith("POST /control ")) {
                ControlResponse(ok = false, error = "not found")
            } else {
                handleControl(body)
            }
            val json = DesktopNetworkControl.jsonResponse(resp)
            val bytes = json.toByteArray(StandardCharsets.UTF_8)
            val out = s.getOutputStream()
            val header = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            out.write(header.toByteArray(StandardCharsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
    }

    private fun readAsciiLine(input: java.io.InputStream): String? {
        val buf = java.io.ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString(StandardCharsets.UTF_8.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString(StandardCharsets.UTF_8.name())
    }

    private fun handleControl(body: String): ControlResponse {
        val params = parseForm(body)
        if (params["token"] != token) return ControlResponse(ok = false, error = "unauthorized")
        return when (params["action"]) {
            "status" -> ControlResponse(ok = true, status = service.status())
            "start" -> {
                val port = params["port"]?.toIntOrNull() ?: service.status().port
                ControlResponse(ok = true, status = service.start(port))
            }
            "set-port" -> {
                val port = params["port"]?.toIntOrNull() ?: return ControlResponse(ok = false, error = "bad port")
                ControlResponse(ok = true, status = service.start(port))
            }
            "stop" -> ControlResponse(ok = true, status = service.stop())
            else -> ControlResponse(ok = false, error = "unknown action")
        }
    }

    private fun parseForm(body: String): Map<String, String> {
        if (body.isBlank()) return emptyMap()
        return body.split('&').mapNotNull {
            val idx = it.indexOf('=')
            if (idx < 0) null else java.net.URLDecoder.decode(it.substring(0, idx), "UTF-8") to java.net.URLDecoder.decode(it.substring(idx + 1), "UTF-8")
        }.toMap()
    }
}
