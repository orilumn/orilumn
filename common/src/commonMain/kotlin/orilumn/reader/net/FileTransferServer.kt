package orilumn.reader.net

import orilumn.reader.io.Logger
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer

/** Wi-Fi 页可下载的一条源文件（书或字体），id 只在本服务内解释。 */
data class TransferFile(
    val id: String,
    val fileName: String,
    val sizeBytes: Long? = null,
)

/**
 * 通用局域网文件传输服务（common/net）：本地页的 Wi-Fi 分页使用。
 *
 * 与旧 `FontUploadServer` 的区别是**作用域由调用方锁定**：
 * - 导入页只接受本类型扩展名的上传（书籍 `.epub` / 字体 `.ttf` 等）；
 * - 导出页只列出调用方给的源条目，按 id 下载，不接受任意路径。
 *
 * token 走查询参数 `?t=`，页面里的上传/下载链接都自带 token；无 token 一律 403。
 * 页面进出即启停（`start`/`stop`），首版不做后台常驻。
 */
class FileTransferServer(
    private val uploadDirPath: String,
    private val token: String,
    private val title: String,
    private val acceptExtensions: Set<String>,
    private val uploadEnabled: Boolean,
    private val onUpload: (name: String, absolutePath: String) -> Unit = { _, _ -> },
    private val listDownloads: suspend () -> List<TransferFile> = { emptyList() },
    /** 按源 id 给真实文件路径；服务按块读盘直写响应，不把整本书读进内存。 */
    private val readDownload: suspend (String) -> String? = { null },
) {
    private val tag = "Orilumn.Wifi"
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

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
        runCatching {
            val fs = FileSystem.SYSTEM
            fs.listOrNull(uploadDirPath.toPath())?.forEach { runCatching { fs.delete(it) } }
        }
    }

    private fun Application.module() {
        routing {
            get("/") {
                if (!authorized(call.request.queryParameters["t"])) {
                    call.respondText("访问被拒绝：令牌缺失或无效", status = HttpStatusCode.Forbidden)
                    return@get
                }
                call.respondText(importPage(), ContentType.Text.Html)
            }
            post("/upload") {
                if (!authorized(call.request.queryParameters["t"])) {
                    call.respondText("访问被拒绝：令牌缺失或无效", status = HttpStatusCode.Forbidden)
                    return@post
                }
                if (!uploadEnabled) {
                    call.respondText("当前任务仅支持下载，不支持上传", status = HttpStatusCode.Forbidden)
                    return@post
                }
                val raw = call.request.queryParameters["name"] ?: ""
                val sanitized = FontUploadServer.sanitizeFileName(raw)
                val ext = sanitized.substringAfterLast('.', "").lowercase()
                if (ext !in acceptExtensions) {
                    call.respondText("不支持的文件格式：.$ext", status = HttpStatusCode.BadRequest)
                    return@post
                }
                val target = uniqueTarget(sanitized)
                val size = runCatching { streamToFile(call.receiveChannel(), target.toString()) }.getOrDefault(-1)
                if (size <= 0) {
                    runCatching { FileSystem.SYSTEM.delete(target) }
                    call.respondText("文件上传失败，请重试", status = HttpStatusCode.BadRequest)
                    return@post
                }
                Logger.i(tag, "received ${target.name} (${size}B)")
                runCatching { onUpload(target.name, target.toString()) }
                call.respondText(mimePage(target.name), ContentType.Text.Html)
            }
            get("/download/{id}") {
                if (!authorized(call.request.queryParameters["t"])) {
                    call.respondText("访问被拒绝：令牌缺失或无效", status = HttpStatusCode.Forbidden)
                    return@get
                }
                val id = call.parameters["id"] ?: ""
                val meta = listDownloads().firstOrNull { it.id == id }
                val path = meta?.let { readDownload(it.id) }
                if (meta == null || path == null) {
                    call.respondText("文件不存在或已被移除", status = HttpStatusCode.NotFound)
                    return@get
                }
                call.response.header(
                    "Content-Disposition",
                    "attachment; filename*=UTF-8''${encodeFileName(meta.fileName)}",
                )
                // 流式直出：按块读盘写响应，大文件不占整份内存。
                call.respondBytesWriter(
                    contentType = ContentType.Application.OctetStream,
                    status = HttpStatusCode.OK,
                    contentLength = meta.sizeBytes,
                ) {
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

    private fun authorized(value: String?): Boolean = value != null && value == token

    private fun uniqueTarget(sanitized: String): okio.Path {
        val fs = FileSystem.SYSTEM
        val base = sanitized.ifBlank { "upload.${acceptExtensions.firstOrNull() ?: "bin"}" }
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

    private suspend fun importPage(): String {
        val accept = acceptExtensions.joinToString(",") { ".$it" }
        val total = listDownloads()
        val downloadSection = if (!uploadEnabled && total.isNotEmpty()) {
            val rows = total.joinToString("") { f ->
                "<div class='item'><a href=\"download/${escape(f.id)}?t=${escape(token)}\">${escape(f.fileName)}</a></div>"
            }
            "<h2>可下载文件</h2><div class='list'>$rows</div>"
        } else {
            ""
        }
        return """
            <!DOCTYPE html><html lang="zh"><head><meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>$title</title><style>
            body{font-family:system-ui,sans-serif;max-width:560px;margin:40px auto;padding:0 20px;color:#222}
            h1{font-size:20px}h2{font-size:17px;margin-top:28px}
            .drop{background:#2b2b2b;color:#fff;border:none;border-radius:10px;padding:16px 20px;text-align:center;font-size:16px;cursor:pointer}
            .drop:hover{background:#414141}
            .list{margin-top:12px}.item{display:flex;justify-content:space-between;padding:10px 0;border-bottom:1px solid #eee}
            .item a{color:#1a5fb4;text-decoration:none}.ok{color:#1a7f37}.err{color:#c0392b}
            </style></head><body>
            <h1>$title</h1>
            ${if (uploadEnabled) """
                <p>请选择要上传的文件（$accept），可多选；上传完成后将自动导入。</p>
                <div class="drop" id="drop">点击选择文件</div>
                <input type="file" id="file" multiple accept="$accept" style="display:none">
                <div class="list" id="list"></div>
                <script>
                const token='${escape(token)}',drop=document.getElementById('drop'),file=document.getElementById('file'),list=document.getElementById('list');
                drop.onclick=()=>file.click();
                file.onchange=async()=>{
                  const files=[...file.files];file.value='';
                  if(!files.length)return;
                  const labels=files.map(f=>{
                    const row=document.createElement('div');row.className='item';
                    row.innerHTML='<span>'+f.name+'</span><span class="ok">排队…</span>';list.appendChild(row);
                    return [f,row.lastChild];
                  });
                  let i=0;
                  const worker=async()=>{
                    while(i<labels.length){
                      const [f,label]=labels[i++];label.textContent='上传中…';
                      try{
                        const r=await fetch('upload?t='+encodeURIComponent(token)+'&name='+encodeURIComponent(f.name),{method:'POST',body:f});
                        if(!r.ok) throw new Error('HTTP '+r.status);
                        label.className='ok';label.textContent='成功';
                      }catch(e){label.className='err';label.textContent='失败';}
                    }
                  };
                  await Promise.all(labels.slice(0,4).map(worker));
                };
                </script>
            """ else "<p>请在电脑浏览器中点击下方文件进行下载。</p>$downloadSection"}
            </body></html>
        """.trimIndent()
    }

    private fun mimePage(name: String): String = "<!DOCTYPE html><html lang=\"zh\"><meta charset=\"utf-8\"><body>" +
        "<p style='color:#1a7f37'>${escape(name)} 已上传，正在导入</p>" +
        "<p><a href='?t=${escape(token)}'>继续上传文件</a></p></body></html>"

    companion object {
        /** Wi-Fi 文件传输端口起点（避开字体上传页的 8080）。 */
        const val PORT = 8090

        private const val STREAM_BUF = 1024 * 1024

        private fun escape(text: String): String = text
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;")

        private fun encodeFileName(name: String): String = name.encodeToByteArray().joinToString("") { b ->
            val v = b.toInt() and 0xFF
            if (v.toChar().isLetterOrDigit() || v.toChar() in "-_.") v.toChar().toString()
            else "%" + v.toString(16).uppercase().padStart(2, '0')
        }
    }
}
