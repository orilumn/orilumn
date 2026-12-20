package orilumn.reader.data.source

/**
 * 书库源（数据层）：用户配置的远程书库链接。
 *
 * 只描述「去哪里连、用什么身份连」，不包含远端目录缓存；凭据只存本机数据库，
 * 不写日志、不进导出文件。当前只服务 OPDS 1（Atom）目录浏览。
 */
data class BookSource(
    val id: Long = 0,
    val name: String,
    val baseUrl: String,
    val username: String? = null,
    val password: String? = null,
    val createdAt: Long = 0,
    /** 该源最后停留的目录地址（分类或搜索结果的绝对 URL）；为空表示首次进入，走根目录。 */
    val lastFeedUrl: String? = null,
    /** 上述目录的标题；根目录为 null（显示时回退服务器名）。 */
    val lastFeedTitle: String? = null,
)

/**
 * 把用户输入的书库地址整理成可请求的绝对 URL：
 * 空地址拒绝；缺协议头时补 `http://`（局域网 OPDS 常见）；只接受 http / https。
 *
 * 纯函数，数据库写入前与界面测试共用同一口径。
 */
fun normalizeBookSourceUrl(raw: String): String {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "书库地址不能为空" }
    val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
    val lower = withScheme.lowercase()
    require(lower.startsWith("http://") || lower.startsWith("https://")) {
        "书库地址只支持 http:// 或 https://"
    }
    val rest = withScheme.substringAfter("://").trim()
    require(rest.isNotEmpty() && !rest.startsWith("/")) { "书库地址格式不正确" }
    require(!rest.any { it.isWhitespace() }) { "书库地址不能包含空格" }
    return withScheme
}
