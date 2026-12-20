package orilumn.reader.data.opds

/** 一次 HTTP GET 成功拿到的文本响应（已跟随重定向）。 */
data class OpdsHttpResponse(
    val status: Int,
    val body: String,
    val contentType: String?,
    val finalUrl: String,
)

sealed interface OpdsHttpResult {
    data class Success(val response: OpdsHttpResponse) : OpdsHttpResult
    data class Failure(val message: String) : OpdsHttpResult
}

/**
 * 出站 HTTP 传输（平台适配层）：common 只定义契约，JVM 系平台（Android/桌面）
 * 共用 jvmLikeMain 的 HttpURLConnection 实现。
 */
interface OpdsHttpTransport {
    suspend fun get(url: String, username: String?, password: String?): OpdsHttpResult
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
