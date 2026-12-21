package orilumn.reader.data.opds

/** 一次 HTTP GET 成功拿到的文本响应（已跟随重定向）。 */
data class OpdsHttpResponse(
    val status: Int,
    val body: String,
    val contentType: String?,
    val finalUrl: String,
)

/** 一次 HTTP GET 成功拿到的二进制响应（已跟随重定向）；字节不解码，原样交给调用方。 */
class OpdsBytesResponse(
    val status: Int,
    val bytes: ByteArray,
    val contentType: String?,
    val finalUrl: String,
)

sealed interface OpdsHttpResult {
    data class Success(val response: OpdsHttpResponse) : OpdsHttpResult
    data class Failure(val message: String) : OpdsHttpResult
}

sealed interface OpdsBytesResult {
    data class Success(val response: OpdsBytesResponse) : OpdsBytesResult
    data class Failure(val message: String) : OpdsBytesResult
}

/** 一次流式下载的结果：bytes = 写入目标的总字节数；finalUrl = 重定向后的最终地址。 */
sealed interface OpdsDownloadResult {
    data class Success(val bytes: Long, val finalUrl: String) : OpdsDownloadResult
    data class Failure(val message: String) : OpdsDownloadResult
}

/**
 * 出站 HTTP 传输（平台适配层）：common 只定义契约，JVM 系平台（Android/桌面）
 * 共用 jvmLikeMain 的 HttpURLConnection 实现。
 */
interface OpdsHttpTransport {
    suspend fun get(url: String, username: String?, password: String?): OpdsHttpResult

    /**
     * POST 一个文本请求体（Calibre 批注推送等 JSON 接口）：与 [get] 同一套重定向/认证语义，
     * 重定向后按同方法同体重发；[contentType] 写进 Content-Type（如 `application/json`）。
     * 响应体按文本解出（服务器 2xx 空响应体也当成功）。
     */
    suspend fun post(
        url: String,
        username: String?,
        password: String?,
        body: String,
        contentType: String,
    ): OpdsHttpResult

    /** 二进制抓取（logo 图片等）：与 [get] 同一套重定向/认证语义，响应体保留原始字节。 */
    suspend fun getBytes(url: String, username: String?, password: String?): OpdsBytesResult

    /**
     * 流式下载（书文件等大响应体）：响应体分块写入 [sink]（sink 生命周期由调用方持有），
     * 进度经 [onProgress] 上报（已写字节、Content-Length 或 null）；与 [get] 同一套重定向/认证语义。
     * 取消在块之间生效；失败或取消后的残文件由调用方清理。
     */
    suspend fun download(
        url: String,
        username: String?,
        password: String?,
        sink: okio.BufferedSink,
        onProgress: (written: Long, total: Long?) -> Unit,
    ): OpdsDownloadResult
}

expect fun createOpdsHttpTransport(): OpdsHttpTransport

sealed interface OpdsFetchResult {
    data class Success(val feed: OpdsFeed, val finalUrl: String) : OpdsFetchResult
    data class Failure(val message: String) : OpdsFetchResult
}

/** OPDS 目录客户端（数据层）：取 feed → 解析 → 统一错误文案。 */
class OpdsClient(
    private val transport: OpdsHttpTransport = createOpdsHttpTransport(),
) {
    companion object {
        /** logo 字节上限：超过按抓取失败处理，防把超大图拉进内存。 */
        const val MAX_LOGO_BYTES = 2 * 1024 * 1024

        /** 封面字节上限：Calibre-Web 实测全尺寸封面单张约 1.7MB（thumbnail 与 image 同图），2MB 太紧，封面单独放宽。 */
        const val MAX_COVER_BYTES = 8 * 1024 * 1024
    }

    /**
     * 抓取书库 logo 字节：根 feed → feed 级 logo/icon → 图片字节。
     * 任一环节缺失、类型不是 image 系、或超过 [MAX_LOGO_BYTES] 都返回 null，由调用方回退占位；
     * 不抛异常——logo 是锦上添花，不该让添加/浏览主流程失败。
     */
    suspend fun fetchLogoBytes(
        url: String,
        username: String? = null,
        password: String? = null,
    ): ByteArray? {
        val logoUri = (fetch(url, username, password) as? OpdsFetchResult.Success)?.feed?.logo ?: return null
        return imageBytes(logoUri, username, password, MAX_LOGO_BYTES)
    }

    /**
     * 抓取单张条目封面（href 来自条目的 [coverHref]，已是绝对地址）：类型不是 image 系、
     * 或超过 [MAX_COVER_BYTES] 都返回 null，由调用方保持占位；不抛异常。
     */
    suspend fun fetchCoverBytes(
        href: String,
        username: String? = null,
        password: String? = null,
    ): ByteArray? = imageBytes(href, username, password, MAX_COVER_BYTES)

    /**
     * 流式下载（书文件本体）：认证/重定向语义与 [fetch] 一致；进度经 [onProgress]
     * 上报（已写字节、总字节或 null，总字节来自 Content-Length，分块传输时没有）。
     * 失败回 [OpdsDownloadResult.Failure]，不抛。
     */
    suspend fun download(
        href: String,
        username: String? = null,
        password: String? = null,
        sink: okio.BufferedSink,
        onProgress: (written: Long, total: Long?) -> Unit = { _, _ -> },
    ): OpdsDownloadResult = transport.download(href, username, password, sink, onProgress)

    /** 二进制抓取 + image 系过滤 + 大小上限：任一不满足返回 null。 */
    private suspend fun imageBytes(
        url: String,
        username: String?,
        password: String?,
        maxBytes: Int,
    ): ByteArray? =
        when (val result = transport.getBytes(url, username, password)) {
            is OpdsBytesResult.Failure -> null
            is OpdsBytesResult.Success -> {
                val response = result.response
                val type = response.contentType?.substringBefore(';')?.trim()?.lowercase()
                if (type != null && !type.startsWith("image/")) null
                else response.bytes.takeIf { it.isNotEmpty() && it.size <= maxBytes }
            }
        }
    suspend fun fetch(
        url: String,
        username: String? = null,
        password: String? = null,
    ): OpdsFetchResult {
        val target = runCatching { orilumn.reader.data.source.normalizeBookSourceUrl(url) }.getOrElse {
            return OpdsFetchResult.Failure(it.message ?: "书库地址无效")
        }
        return when (val result = transport.get(target, username, password)) {
            is OpdsHttpResult.Failure -> OpdsFetchResult.Failure(result.message)
            is OpdsHttpResult.Success -> {
                val response = result.response
                val base = response.finalUrl.ifBlank { target }
                runCatching { OpdsParser().parse(response.body, base) }
                    .fold(
                        onSuccess = { OpdsFetchResult.Success(it, base) },
                        onFailure = { error ->
                            OpdsFetchResult.Failure(
                                when (error) {
                                    is OpdsFormatException -> error.message ?: "无法解析 OPDS 目录"
                                    else -> "无法解析 OPDS 目录"
                                },
                            )
                        },
                    )
            }
        }
    }
}
