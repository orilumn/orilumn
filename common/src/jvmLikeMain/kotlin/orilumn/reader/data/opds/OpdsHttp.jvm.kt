package orilumn.reader.data.opds

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** JVM 系平台实际：HttpURLConnection，支持 Basic 认证与跨协议重定向。 */
actual fun createOpdsHttpTransport(): OpdsHttpTransport = JvmOpdsHttpTransport()

private const val TEXT_ACCEPT =
    "application/atom+xml, application/opds+xml, application/xml, text/xml;q=0.9, */*;q=0.8"
private const val BINARY_ACCEPT = "image/*,*/*;q=0.8"
private const val JSON_ACCEPT = "application/json, */*;q=0.8"

/** 下载循环的内部产出（字节数、最终地址），由外层 fold 成 [OpdsDownloadResult]。 */
private data class DownloadOutcome(val bytes: Long, val url: String)

/** 传输层内部失败：消息直接进 UI 文案，与 [OpdsHttpResult.Failure] 同口径。 */
private class TransportFailure(message: String) : RuntimeException(message)

private class JvmOpdsHttpTransport : OpdsHttpTransport {
    override suspend fun get(url: String, username: String?, password: String?): OpdsHttpResult =
        withContext(Dispatchers.IO) {
            runCatching {
                execute(url, username, password, TEXT_ACCEPT) { connection, current ->
                    val contentType = connection.contentType
                    val body = connection.inputStream.use { stream ->
                        String(stream.readBytes(), charset(contentTypeName(contentType)))
                    }
                    OpdsHttpResponse(
                        status = connection.responseCode,
                        body = body,
                        contentType = contentType,
                        finalUrl = current,
                    )
                }
            }.fold(
                onSuccess = { OpdsHttpResult.Success(it) },
                onFailure = { OpdsHttpResult.Failure(it.message ?: "请求失败") },
            )
        }

    override suspend fun post(
        url: String,
        username: String?,
        password: String?,
        body: String,
        contentType: String,
    ): OpdsHttpResult =
        withContext(Dispatchers.IO) {
            val payload = body.encodeToByteArray()
            runCatching {
                execute(url, username, password, JSON_ACCEPT, method = "POST", body = payload, contentType = contentType) {
                    connection, current ->
                    val responseContentType = connection.contentType
                    val text = runCatching {
                        connection.inputStream.use { stream ->
                            String(stream.readBytes(), charset(contentTypeName(responseContentType)))
                        }
                    }.getOrDefault("")
                    OpdsHttpResponse(
                        status = connection.responseCode,
                        body = text,
                        contentType = responseContentType,
                        finalUrl = current,
                    )
                }
            }.fold(
                onSuccess = { OpdsHttpResult.Success(it) },
                onFailure = { OpdsHttpResult.Failure(it.message ?: "请求失败") },
            )
        }

    override suspend fun getBytes(url: String, username: String?, password: String?): OpdsBytesResult =
        withContext(Dispatchers.IO) {
            runCatching {
                execute(url, username, password, BINARY_ACCEPT) { connection, current ->
                    OpdsBytesResponse(
                        status = connection.responseCode,
                        bytes = connection.inputStream.use { it.readBytes() },
                        contentType = connection.contentType,
                        finalUrl = current,
                    )
                }
            }.fold(
                onSuccess = { OpdsBytesResult.Success(it) },
                onFailure = { OpdsBytesResult.Failure(it.message ?: "请求失败") },
            )
        }

    override suspend fun download(
        url: String,
        username: String?,
        password: String?,
        sink: okio.BufferedSink,
        onProgress: (Long, Long?) -> Unit,
    ): OpdsDownloadResult =
        withContext(Dispatchers.IO) {
            runCatching {
                execute(url, username, password, BINARY_ACCEPT) { connection, current ->
                    val total = connection.contentLengthLong.takeIf { it > 0 }
                    val input = connection.inputStream
                    val chunk = ByteArray(64 * 1024)
                    var written = 0L
                    while (true) {
                        // InputStream.read(ByteArray)：至多搬一块、阻塞到有数据、源耗尽回 -1——块间查取消、报进度。
                        val read = input.read(chunk)
                        if (read < 0) break
                        sink.write(chunk, 0, read)
                        written += read
                        onProgress(written, total)
                        // 阻塞读打断不了，但块间能：取消在这里生效，残文件由调用方清。
                        coroutineContext.ensureActive()
                    }
                    DownloadOutcome(written, current)
                }
            }.fold(
                onSuccess = { OpdsDownloadResult.Success(it.bytes, it.url) },
                onFailure = { OpdsDownloadResult.Failure(it.message ?: "下载失败") },
            )
        }

    /** 重定向/超时/认证共用循环：只有最终 2xx 才回调 [handle]（拿到连接与最终地址）；失败抛 [TransportFailure]。
     * POST 时带请求体（重定向后按同方法同体重发）。 */
    private suspend fun <T> execute(
        initialUrl: String,
        username: String?,
        password: String?,
        accept: String,
        method: String = "GET",
        body: ByteArray? = null,
        contentType: String? = null,
        handle: suspend (connection: HttpURLConnection, finalUrl: String) -> T,
    ): T {
        var current = initialUrl
        var redirects = 0
        try {
            while (true) {
                val connection = (URL(current).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    instanceFollowRedirects = false
                    connectTimeout = 10_000
                    readTimeout = 20_000
                    setRequestProperty("Accept", accept)
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("User-Agent", "Orilumn")
                    if (!username.isNullOrEmpty() || !password.isNullOrEmpty()) {
                        val token = "${username.orEmpty()}:${password.orEmpty()}".encodeUtf8().base64()
                        setRequestProperty("Authorization", "Basic $token")
                    }
                    if (body != null) {
                        doOutput = true
                        if (contentType != null) setRequestProperty("Content-Type", contentType)
                        setRequestProperty("Content-Length", body.size.toString())
                    }
                }
                try {
                    if (body != null) connection.outputStream.use { it.write(body) }
                    val code = connection.responseCode
                    if (code in 300..399) {
                        val location = connection.getHeaderField("Location")
                        if (location.isNullOrBlank()) {
                            throw TransportFailure("服务器重定向缺少地址（HTTP $code）")
                        }
                        if (redirects >= 5) {
                            throw TransportFailure("重定向次数过多")
                        }
                        current = resolveUrl(current, location)
                        redirects++
                        continue
                    }
                    if (code !in 200..299) {
                        throw TransportFailure(httpErrorMessage(code))
                    }
                    return handle(connection, current)
                } finally {
                    connection.disconnect()
                }
            }
        } catch (e: IOException) {
            throw TransportFailure("网络连接失败：${e.message ?: "无法连接服务器"}")
        } catch (e: IllegalArgumentException) {
            throw TransportFailure("书库地址无效：${e.message ?: "格式不正确"}")
        }
    }

    private fun contentTypeName(contentType: String?): String = contentType
        ?.substringAfter("charset=", "")
        ?.substringBefore(';')
        ?.trim()
        ?.trim('"')
        ?.takeIf { it.isNotEmpty() }
        ?: "UTF-8"

    private fun charset(name: String): java.nio.charset.Charset =
        runCatching { java.nio.charset.Charset.forName(name) }.getOrDefault(Charsets.UTF_8)

    private fun httpErrorMessage(code: Int): String = when (code) {
        401, 403 -> "认证失败（HTTP $code）"
        404 -> "书库地址不存在（HTTP 404）"
        else -> "服务器返回 HTTP $code"
    }
}
