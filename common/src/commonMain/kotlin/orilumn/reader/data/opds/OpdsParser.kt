package orilumn.reader.data.opds

import orilumn.reader.xml.XmlElement
import orilumn.reader.xml.XmlParser

class OpdsFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * OPDS 1（Atom）解析器（数据层·纯逻辑）：把 XML 转成 [OpdsFeed]，
 * 相对链接按 feed 的最终 URL 解析成绝对地址。
 */
class OpdsParser {
    private val xmlParser = XmlParser()

    fun parse(xml: String, baseUrl: String): OpdsFeed {
        val doc = runCatching { xmlParser.parse(xml) }.getOrElse {
            throw OpdsFormatException("返回内容不是有效的 XML", it)
        }
        val root = doc.documentElement
        if (root.localName != "feed") {
            throw OpdsFormatException("不是有效的 OPDS 目录")
        }
        val rawTitle = cleanText(root.elementChildren("title").firstOrNull()?.textContent)
        // feed 级 logo 优先、icon 兜底（Atom 标准字段）；相对地址按 feed 最终 URL 解析。
        val logoUri = root.elementChildren("logo").firstOrNull()?.textContent
            ?.let(::cleanText)?.ifEmpty { null }
            ?: root.elementChildren("icon").firstOrNull()?.textContent
                ?.let(::cleanText)?.ifEmpty { null }
        val links = root.elementChildren("link").mapNotNull { parseLink(it, baseUrl) }
        val entries = root.elementChildren("entry").map { parseEntry(it, baseUrl) }
        return OpdsFeed(
            id = cleanText(root.elementChildren("id").firstOrNull()?.textContent).ifEmpty { null },
            title = rawTitle.ifEmpty { "未命名书库" },
            updated = cleanText(root.elementChildren("updated").firstOrNull()?.textContent).ifEmpty { null },
            logo = logoUri?.let { resolveUrl(baseUrl, it) },
            links = links,
            entries = entries,
        )
    }

    private fun parseEntry(entry: XmlElement, baseUrl: String): OpdsEntry {
        val authors = buildList {
            entry.elementChildren("author").forEach { author ->
                val name = author.firstDescendant("name")?.textContent ?: author.textContent
                cleanText(name).takeIf { it.isNotEmpty() }?.let(::add)
            }
            // 部分书库用 Dublin Core 的 dc:creator。
            entry.elementChildren("creator").forEach { creator ->
                cleanText(creator.textContent).takeIf { it.isNotEmpty() }?.let(::add)
            }
        }.distinct()
        val rawSummary = entry.elementChildren("summary").firstOrNull()?.textContent
            ?: entry.elementChildren("content").firstOrNull()?.textContent
        val categories = entry.elementChildren("category").mapNotNull { category ->
            val label = category.getAttribute("label").trim()
            val term = category.getAttribute("term").trim()
            label.ifEmpty { term }.ifEmpty { null }
        }
        return OpdsEntry(
            id = cleanText(entry.elementChildren("id").firstOrNull()?.textContent).ifEmpty { null },
            title = cleanText(entry.elementChildren("title").firstOrNull()?.textContent).ifEmpty { "未命名条目" },
            authors = authors,
            summary = rawSummary?.let { cleanText(stripServerTagsLine(it)) }?.ifEmpty { null },
            categories = categories,
            links = entry.elementChildren("link").mapNotNull { parseLink(it, baseUrl) },
        )
    }

    private fun parseLink(element: XmlElement, baseUrl: String): OpdsLink? {
        val href = element.getAttribute("href").trim()
            .ifEmpty { element.getAttribute("xlink:href").trim() }
            .ifEmpty {
                element.attributes.entries
                    .firstOrNull { (key, _) -> key.substringAfter(':') == "href" }
                    ?.value
                    ?.trim()
                    .orEmpty()
            }
        if (href.isEmpty()) return null
        return OpdsLink(
            rel = element.getAttribute("rel").trim().ifEmpty { null },
            href = resolveUrl(baseUrl, href),
            type = element.getAttribute("type").trim().ifEmpty { null },
            title = element.getAttribute("title").trim().ifEmpty { null },
        )
    }
}

/** Atom 文本里可能夹带 HTML 标签或换行，统一压成单行纯文本。 */
private fun cleanText(raw: String?): String {
    if (raw.isNullOrEmpty()) return ""
    val noTags = Regex("<[^>]*>").replace(raw, " ")
    return noTags
        .replace("&nbsp;", " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

/**
 * 去掉简介里部分书库（如 Calibre-Web）附带的「TAGS: …」元数据行：它与条目的
 * <category> 标签重复，且真正的简介紧跟在它后面，压成一行后会把简介埋住。
 * 只删整行都是 TAGS: 前缀的行（允许行首空白）；正文中间出现的「TAGS:」不动。
 * 转义 HTML 的正文里 <br/> 是字面文本，先换算行还原出行结构再删。
 */
private fun stripServerTagsLine(raw: String): String {
    val withBreaks = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE).replace(raw, "\n")
    return Regex("(?m)^[ \t]*TAGS[ \t]*:.*$").replace(withBreaks, "")
}

/**
 * 以 [baseUrl] 为基准解析 [href]（支持绝对地址、协议相对、根相对、相对路径、查询与锚点）。
 * 纯函数，供 OPDS 解析与单测使用。
 */
fun resolveUrl(baseUrl: String, href: String): String {
    val h = href.trim()
    if (h.isEmpty()) return baseUrl
    if (h.startsWith("http://", ignoreCase = true) || h.startsWith("https://", ignoreCase = true)) return h
    val schemeEnd = baseUrl.indexOf("://")
    if (schemeEnd < 0) return h
    val scheme = baseUrl.substring(0, schemeEnd)
    if (h.startsWith("//")) return "$scheme:$h"
    val afterScheme = baseUrl.substring(schemeEnd + 3)
    val authorityEnd = afterScheme.indexOf('/').let { if (it < 0) afterScheme.length else it }
    val authority = afterScheme.substring(0, authorityEnd)
    val rawPath = afterScheme.substring(authorityEnd)
        .substringBefore('#')
        .substringBefore('?')
        .ifEmpty { "/" }
    if (h.startsWith("#")) return baseUrl.substringBefore('#') + h
    if (h.startsWith("?")) return "$scheme://$authority$rawPath$h"
    if (h.startsWith("/")) {
        val pathEnd = firstQueryOrFragment(h)
        return if (pathEnd >= 0) {
            "$scheme://$authority${normalizePath(h.substring(0, pathEnd))}${h.substring(pathEnd)}"
        } else {
            "$scheme://$authority${normalizePath(h)}"
        }
    }
    val dir = rawPath.substringBeforeLast('/', "")
    val joined = "$dir/$h"
    val pathEnd = firstQueryOrFragment(joined)
    return if (pathEnd >= 0) {
        "$scheme://$authority${normalizePath(joined.substring(0, pathEnd))}${joined.substring(pathEnd)}"
    } else {
        "$scheme://$authority${normalizePath(joined)}"
    }
}

private fun firstQueryOrFragment(text: String): Int {
    val q = text.indexOf('?')
    val f = text.indexOf('#')
    return when {
        q < 0 -> f
        f < 0 -> q
        else -> minOf(q, f)
    }
}

private fun normalizePath(path: String): String {
    val startsSlash = path.startsWith("/")
    val trailingSlash = path.endsWith("/")
    val segments = ArrayList<String>()
    for (part in path.split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
            else -> segments.add(part)
        }
    }
    val joined = segments.joinToString("/")
    val prefix = if (startsSlash) "/" else ""
    return when {
        joined.isEmpty() && startsSlash -> "/"
        trailingSlash && joined.isNotEmpty() -> "$prefix$joined/"
        else -> "$prefix$joined"
    }
}
