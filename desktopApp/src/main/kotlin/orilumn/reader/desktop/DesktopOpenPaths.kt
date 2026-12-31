package orilumn.reader.desktop

import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.channels.FileLock
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 把命令行 / 文件管理器 / 系统事件给出的一条文件参数规整成真实存在的 EPUB 路径。
 *
 * 文件管理器在 Linux 上可能传 `file://` URI，也可能直接给本地路径；Windows 可能带引号。
 * 选项参数（`--network-service` 等）与不存在的路径一律丢弃。
 */
internal fun normalizeOpenPath(raw: String): String? {
    val trimmed = raw.trim().trim('"').trim('\'')
    if (trimmed.isEmpty() || trimmed.startsWith("-")) return null
    val file = if (trimmed.startsWith("file:", ignoreCase = true)) {
        runCatching { File(URI(trimmed)) }.getOrNull()
    } else {
        File(trimmed)
    } ?: return null
    return file.takeIf { it.isFile }?.absolutePath
}

/** 启动参数里可以打开的文件（保序去重；非选项且真实存在的文件）。 */
internal fun startupOpenPaths(args: Array<String>): List<String> =
    args.mapNotNull(::normalizeOpenPath).distinct()

/**
 * 桌面单实例协调（平台层·桌面壳）。
 *
 * 双击 EPUB 时系统会再拉起一次进程；已有实例在跑就通过本机回环 socket 把路径转过去，
 * 新进程立即退出，避免两个窗口同时写同一份书库 / 阅读进度。macOS 由系统把打开事件直接
 * 交给运行中的 App，但仍共用这把锁做兜底（例如命令行重复启动）。
 *
 * 锁文件放在数据根，内容为 `<端口>\n<随机令牌>\n`；只有持有排他文件锁的进程才会监听端口
 * 并信任带正确令牌的请求。锁文件可以残留：下次启动拿到锁后覆写即可。
 */
internal class DesktopSingleInstance(private val lockFile: File) : AutoCloseable {
    private var raf: RandomAccessFile? = null
    private var lock: FileLock? = null
    private var server: ServerSocket? = null
    private var token: String? = null

    /** 尝试成为主实例；成功后后台监听转发请求，并把收到的路径交给 [onOpen]。 */
    fun tryAcquire(onOpen: (List<String>) -> Unit): Boolean {
        lockFile.parentFile?.mkdirs()
        val file = RandomAccessFile(lockFile, "rw")
        val acquired = runCatching { file.channel.tryLock() }.getOrNull()
        if (acquired == null) {
            runCatching { file.close() }
            return false
        }
        val ss = runCatching {
            ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        }.getOrNull()
        if (ss == null) {
            runCatching { acquired.release() }
            runCatching { file.close() }
            return false
        }
        val secret = UUID.randomUUID().toString()
        raf = file
        lock = acquired
        server = ss
        token = secret
        runCatching {
            file.setLength(0L)
            file.write("${ss.localPort}\n$secret\n".toByteArray(Charsets.UTF_8))
            file.channel.force(true)
        }.onFailure {
            close()
            return false
        }
        thread(isDaemon = true, name = "orilumn-single-instance") {
            while (!ss.isClosed) {
                val socket = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true, name = "orilumn-single-instance-request") {
                    handleRequest(socket, secret, onOpen)
                }
            }
        }
        return true
    }

    /**
     * 把本次启动要打开的文件转给已运行的主实例。主实例可能刚拿到锁、还没写完端口，
     * 故在短时间内轮询重试；返回 true 表示主实例已确认接收，当前进程应直接退出。
     */
    fun forward(paths: List<String>): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        do {
            val info = readEndpoint()
            if (info != null && sendOnce(info.first, info.second, paths)) return true
            if (System.nanoTime() < deadline) {
                runCatching { Thread.sleep(50) }
            }
        } while (System.nanoTime() < deadline)
        return false
    }

    private fun readEndpoint(): Pair<Int, String>? {
        val lines = runCatching { lockFile.readLines(Charsets.UTF_8) }.getOrNull() ?: return null
        if (lines.size < 2) return null
        val port = lines[0].trim().toIntOrNull() ?: return null
        val secret = lines[1].trim()
        if (port !in 1..65535 || secret.isEmpty()) return null
        return port to secret
    }

    private fun sendOnce(port: Int, secret: String, paths: List<String>): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 500)
            socket.soTimeout = 1500
            val out = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
            out.write("AUTH $secret\n")
            out.write("ACTION ${if (paths.isEmpty()) "ACTIVATE" else "OPEN"}\n")
            for (path in paths) {
                val encoded = Base64.getEncoder().encodeToString(path.toByteArray(Charsets.UTF_8))
                out.write("PATH $encoded\n")
            }
            out.write("END\n")
            out.flush()
            val reply = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine()
            reply == "OK"
        }
    }.getOrDefault(false)

    private fun handleRequest(socket: Socket, secret: String, onOpen: (List<String>) -> Unit) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 2000
                val reader = s.getInputStream().bufferedReader(Charsets.UTF_8)
                val auth = reader.readLine() ?: return
                if (auth != "AUTH $secret") return
                val actionLine = reader.readLine() ?: return
                val action = actionLine.removePrefix("ACTION ")
                val paths = ArrayList<String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line == "END") break
                    if (action != "OPEN" || !line.startsWith("PATH ")) continue
                    val decoded = runCatching {
                        String(
                            Base64.getDecoder().decode(line.removePrefix("PATH ")),
                            Charsets.UTF_8,
                        )
                    }.getOrNull() ?: continue
                    paths += decoded
                }
                val out = s.getOutputStream()
                out.write("OK\n".toByteArray(Charsets.UTF_8))
                out.flush()
                when (action) {
                    "OPEN" -> if (paths.isNotEmpty()) onOpen(paths)
                    else -> Unit
                }
            }.onFailure {
                // 请求方断开 / 半包：不影响监听线程继续服务其他请求。
            }
        }
    }

    override fun close() {
        runCatching { server?.close() }
        server = null
        runCatching { lock?.release() }
        lock = null
        runCatching { raf?.close() }
        raf = null
        token = null
    }
}
