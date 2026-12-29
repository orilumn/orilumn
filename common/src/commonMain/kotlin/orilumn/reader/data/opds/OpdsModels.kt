package orilumn.reader.data.opds

/**
 * OPDS 1（Atom）目录模型（数据层）：只保留浏览目录与书单需要的字段。
 * 解析时所有链接已按 feed 最终地址解析成绝对 URL。
 */
data class OpdsFeed(
    val id: String? = null,
    val title: String = "",
    val updated: String? = null,
    /** feed 级 logo/icon（Atom 标准字段），已解析成绝对地址；服务器没给为 null。 */
    val logo: String? = null,
    val links: List<OpdsLink> = emptyList(),
    val entries: List<OpdsEntry> = emptyList(),
)

data class OpdsLink(
    val rel: String? = null,
    val href: String,
    val type: String? = null,
    val title: String? = null,
)

data class OpdsEntry(
    val id: String? = null,
    val title: String = "",
    val authors: List<String> = emptyList(),
    val summary: String? = null,
    val categories: List<String> = emptyList(),
    val links: List<OpdsLink> = emptyList(),
)

/** 条目作者展示文案：多个作者用顿号连接，无作者为空串。 */
val OpdsEntry.authorText: String
    get() = authors.joinToString("、")

/**
 * 当前页的下一页链接（OPDS 标准 rel="next"）；没有下一页返回 null。
 * 地址已由解析器解析成绝对 URL，调用方直接拿去 fetch 即可翻页。
 */
val OpdsFeed.nextHref: String?
    get() = links.firstOrNull { it.rel == "next" }?.href
        ?: links.firstOrNull { it.rel?.contains("next", ignoreCase = true) == true }?.href

/** 上一页链接（OPDS 分页约定 rel="previous"）；服务器没给返回 null。地址已解析成绝对 URL。 */
val OpdsFeed.previousHref: String?
    get() = links.firstOrNull { it.rel == "previous" }?.href

/** 首页链接（rel="first"）；服务器没给返回 null。地址已解析成绝对 URL。 */
val OpdsFeed.firstHref: String?
    get() = links.firstOrNull { it.rel == "first" }?.href

/** 上级目录链接（rel="up"）：当前 feed 的上一级目录；服务器没给返回 null。地址已解析成绝对 URL。 */
val OpdsFeed.upHref: String?
    get() = links.firstOrNull { it.rel == "up" }?.href

/**
 * 搜索模板链接（OPDS 搜索约定）：rel="search" 且 href 含 `{searchTerms}` 占位符。
 * 指向 OSD 描述文档的 search 链接不含占位符、不算模板。服务器没给返回 null，
 * 调用方据此决定显不显示搜索入口。地址已由解析器解析成绝对 URL（占位符原样保留）。
 */
val OpdsFeed.searchHref: String?
    get() = links.firstOrNull { it.rel == "search" && it.href.contains("{searchTerms}") }?.href

/** 用搜索模板拼查询地址：关键词 trim 后按 RFC 3986 百分号编码替换 `{searchTerms}`；无模板返回 null。 */
fun OpdsFeed.buildSearchUrl(query: String): String? {
    val template = searchHref ?: return null
    val q = query.trim()
    if (q.isEmpty()) return null
    return template.replace("{searchTerms}", percentEncode(q))
}

private const val PERCENT_HEX = "0123456789ABCDEF"

/**
 * RFC 3986 百分号编码：非保留字符 `[A-Za-z0-9-._~]` 原样保留，其余按 UTF-8 字节编成 `%XX`。
 * 搜索词进的是 URL 路径段（`/opds/search/<词>`），按最严口径编码对路径与查询都安全。
 */
internal fun percentEncode(text: String): String {
    val out = StringBuilder(text.length)
    for (byte in text.encodeToByteArray()) {
        val v = byte.toInt() and 0xFF
        val ch = v.toChar()
        val keep = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
            ch == '-' || ch == '.' || ch == '_' || ch == '~'
        if (keep) {
            out.append(ch)
        } else {
            out.append('%').append(PERCENT_HEX[v ushr 4]).append(PERCENT_HEX[v and 0x0F])
        }
    }
    return out.toString()
}

/**
 * 进入下一级目录的链接：优先 `rel="subsection"`，退而求其次接受指向 Atom feed 的链接。
 * 指向当前条目的 `alternate` 链接不当作目录入口。
 */
val OpdsEntry.navigationHref: String?
    get() = links.firstOrNull { it.rel == "subsection" }?.href
        ?: links.firstOrNull { it.rel?.contains("subsection", ignoreCase = true) == true }?.href
        ?: links.firstOrNull {
            it.rel != "alternate" &&
                it.type?.contains("application/atom+xml", ignoreCase = true) == true
        }?.href

/**
 * 封面图链接：优先全尺寸 image、退而求其次 thumbnail（OPDS 标准 rel
 * `http://opds-spec.org/image` / `http://opds-spec.org/image/thumbnail`）；thumbnail 往往只有
 * 几十像素宽，放大后发糊，且调用方有自己的采样解码，所以全尺寸图优先。
 * href 已由解析器解析成绝对地址。服务器没给返回 null，由调用方回退占位。
 */
val OpdsEntry.coverHref: String?
    get() = links.firstOrNull { it.rel?.endsWith("image", ignoreCase = true) == true }?.href
        ?: links.firstOrNull { it.rel?.contains("image/thumbnail", ignoreCase = true) == true }?.href

/** 下载类链接（OPDS acquisition 系列 rel）。 */
val OpdsEntry.acquisitionLinks: List<OpdsLink>
    get() = links.filter { it.rel?.contains("acquisition", ignoreCase = true) == true }

/**
 * EPUB 下载链接（首期只收 EPUB，承接方案 §8）：类型 `application/epub+zip` 的第一条
 * acquisition 链接（分号后的参数如 charset 截掉再比）；服务器没给 EPUB 链接返回 null，
 * 调用方据此不显示下载入口。href 已由解析器解析成绝对地址。
 */
val OpdsEntry.epubAcquisition: OpdsLink?
    get() = acquisitionLinks.firstOrNull {
        it.type?.substringBefore(';')?.trim()?.lowercase() == "application/epub+zip"
    }

/**
 * 下载格式短标签（EPUB / PDF 等）；没有类型信息时返回 null。
 * 分号后的参数（如 charset）截掉再比，大小写不敏感。
 */
private fun OpdsLink.formatLabelOf(): String? {
    val type = type?.substringBefore(';')?.trim()?.lowercase() ?: return null
    return when (type) {
        "application/epub+zip" -> "EPUB"
        "application/pdf" -> "PDF"
        "application/x-mobipocket-ebook" -> "MOBI"
        "application/vnd.amazon.ebook" -> "AZW3"
        "text/plain" -> "TXT"
        else -> type.substringAfter('/').substringAfter('+').uppercase().takeIf { it.isNotEmpty() }
    }
}

/** 条目首个下载链接的格式短标签；没有下载链接或没有类型信息时返回 null。 */
val OpdsEntry.formatLabel: String?
    get() = acquisitionLinks.firstOrNull()?.formatLabelOf()

/**
 * 条目全部可用格式（去重、保持 feed 顺序，如 EPUB · PDF）：详情弹窗的格式清单纯展示，
 * 下载入口目前仍只认 EPUB（[epubAcquisition]），其余格式将来接入后据此逐个出按钮。
 */
val OpdsEntry.availableFormats: List<String>
    get() = acquisitionLinks.mapNotNull { it.formatLabelOf() }.distinct()

/**
 * 是否像「最近添加」分类条目：标题含「最近」，或含英文 recent / new 系词。
 * 首次进入书库的默认落点用：服务器根目录给了这样的分类就自动进入，没给就留在根目录
 * （服务器自己的默认呈现）。只看标题、不写死任何服务器的路径。
 */
val OpdsEntry.recentlyAddedHint: Boolean
    get() {
        val t = title.trim()
        if (t.contains("最近")) return true
        val lower = t.lowercase()
        return lower.contains("recent") || lower.contains("new")
    }

/**
 * 是否「单字索引」目录：单字条目至少占整列的 4/5——书籍/作者/分类按字母排的索引，
 * 条目基本都是单个字母/数字/汉字，允许混进「全部」这类显示名多个字、实际同属索引的
 * 个别条目（Calibre-Web 的「字母排序书籍」即 59 个单字 + 1 个「全部」，后者指向
 * letter/00，与其余字母格同构）。UI 据此把这类目录画成围绕单个字的小网格（不出
 * 右箭头）；单字条目少的普通目录不算。标题带空格的按 trim 后算一个字。
 */
val OpdsFeed.isSingleCharIndex: Boolean
    get() {
        if (entries.isEmpty()) return false
        val singles = entries.count { it.title.trim().length == 1 }
        return singles * 5 >= entries.size * 4
    }
