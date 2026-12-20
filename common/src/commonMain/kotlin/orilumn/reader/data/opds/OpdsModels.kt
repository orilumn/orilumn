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
 * 封面图链接：优先 thumbnail、退而求其次全尺寸 image（OPDS 标准 rel
 * `http://opds-spec.org/image/thumbnail` / `http://opds-spec.org/image`）；href 已由解析器
 * 解析成绝对地址。服务器没给返回 null，由调用方回退占位。
 */
val OpdsEntry.coverHref: String?
    get() = links.firstOrNull { it.rel?.contains("image/thumbnail", ignoreCase = true) == true }?.href
        ?: links.firstOrNull { it.rel?.endsWith("image", ignoreCase = true) == true }?.href

/** 下载类链接（OPDS acquisition 系列 rel）。 */
val OpdsEntry.acquisitionLinks: List<OpdsLink>
    get() = links.filter { it.rel?.contains("acquisition", ignoreCase = true) == true }

/** 下载格式短标签（EPUB / PDF 等）；没有类型信息时返回 null。 */
val OpdsEntry.formatLabel: String?
    get() {
        val type = acquisitionLinks.firstOrNull()?.type?.substringBefore(';')?.trim()?.lowercase()
            ?: return null
        return when (type) {
            "application/epub+zip" -> "EPUB"
            "application/pdf" -> "PDF"
            "application/x-mobipocket-ebook" -> "MOBI"
            "application/vnd.amazon.ebook" -> "AZW3"
            "text/plain" -> "TXT"
            else -> type.substringAfter('/').substringAfter('+').uppercase().takeIf { it.isNotEmpty() }
        }
    }
