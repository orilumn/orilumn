package orilumn.reader.engine

import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.html.MarkupElement

/**
 * 脚注弹窗内容（排版层·下 纯模型）：只带注文正文，不含返回/关闭等 UI 语义。
 *
 * 术语沿用读者口语：指向注文章节（结构上是尾注 endnote）的链接也按脚注办，
 * 弹层不区分脚注与尾注（见 `docs/TODO-未尽事宜.md` 相关条目）。
 */
data class FootnoteContent(val text: String)

/**
 * 书内脚注的判定与注文抽取（排版层·下，纯函数、KMP 共享）。
 *
 * 只读 [MarkupElement] 树，不触碰分页/渲染；宿主负责按 href 解析目标章并调用这里。
 * 抽取口径是「目标片段所在块容器的可见文本」：目标锚与回链标记剥掉，块/`<br>` 保留换行，
 * 隐藏节点与脚注 ruby 注音跳过。
 */
object Footnotes {

    private val NOTE_TOKEN = Regex("""(?<![a-z])(?:notes?|noteref|fn|ftnref|ftn|ednref|edn)(?![a-z])""")
    // 只认带分隔符的 n.0001 / n_1 / n-1（注记锚常见写法）；不带分隔符的 n1 可能是普通小节 id。
    private val NOTE_N_ID = Regex("""(?:^|[^a-z])n[._\-]\d""")
    private val MARKER_CHARS = Regex("""^[\s\p{P}\p{S}\p{N}\u00A0]+$""")
    private val WHITESPACE = Regex("""[\s\u00A0]+""")
    private val MARKER_WORDS = setOf(
        "back", "return", "top", "back to text", "return to text", "note", "notes",
        "返回", "返回正文", "回到正文", "回到原文", "上页",
    )

    private val EXTRACT_BLOCK_TAGS = HtmlTreeConverter.BLOCK_TAGS + setOf(
        "table", "thead", "tbody", "tfoot", "tr", "td", "th", "caption",
    )

    private val SKIP_TAGS = setOf(
        "script", "style", "head", "title", "noscript", "template", "rt", "rp",
    )

    private val NON_NOTE_FALLBACK_TAGS = setOf(
        "h1", "h2", "h3", "h4", "h5", "h6", "nav", "figure", "figcaption",
        "table", "thead", "tbody", "tfoot", "tr", "td", "th", "caption",
    )

    /**
     * 点击的链接是否按脚注处理：[sourceAnchor] 是正文里被点的 `<a>`，[targetRoot] 是目标章
     * 的根节点，[targetFragment] 是链接 `#` 后的片段 id。
     *
     * 判据是「源锚有注记标记 / 目标节点及祖先有注记标记 / 片段 id 像注记锚」任一项；
     * 都没有时再给上标引用留一条保守兜底（目标块是普通段落、不是标题/目录/图表）。
     */
    fun isFootnoteReference(
        sourceAnchor: MarkupElement?,
        targetRoot: MarkupElement?,
        targetFragment: String?,
    ): Boolean {
        val fragment = targetFragment?.takeIf { it.isNotBlank() } ?: return false
        val targetNode = targetRoot?.let { findAnchor(it, fragment) }
        val sourceMarked = sourceAnchor != null && elementHasNoteSignal(sourceAnchor)
        val targetMarked = targetNode != null && targetNode.ancestorsOrRoot.any(::elementHasNoteSignal)
        val fragmentMarked = hasNoteSignal(fragment)
        if (sourceMarked || targetMarked || fragmentMarked) return true
        if (sourceAnchor == null || targetNode == null) return false
        // 兜底：`<sup><a>…</a></sup>` 或 `<a><sup>…</sup></a>` 这类上标引用，
        // 且目标块是普通段落（排除标题 / 目录 / 图注表格）才按脚注弹窗。
        if (!hasSuperscriptMark(sourceAnchor)) return false
        val block = blockContainerOf(targetNode)
        if (block.tag in NON_NOTE_FALLBACK_TAGS) return false
        val text = plainTextOf(block).trim()
        return text.isNotEmpty() && text.length <= 2000
    }

    /**
     * 抽取 [markup] 里片段 [fragment] 对应的注文。
     *
     * [isBacklinkHref] 判定目标块内的 `<a href>` 是否指回原正文（宿主按书目 spine 解析后传入）；
     * 指回原正文且文字只是标记的锚（`[1]`、`①`、`↩`、空锚等）会剥掉，不进入注文。
     * 找不到目标片段或抽不出任何可见文字时回 null。
     */
    fun extractContent(
        markup: MarkupElement,
        fragment: String,
        isBacklinkHref: (String) -> Boolean = { false },
    ): FootnoteContent? {
        val target = findAnchor(markup, fragment) ?: return null
        val block = blockContainerOf(target)
        val lines = ArrayList<String>()
        val line = StringBuilder()

        fun flushLine() {
            val text = WHITESPACE.replace(line.toString(), " ").trim()
            line.setLength(0)
            if (text.isNotEmpty()) lines.add(text)
        }

        fun appendText(raw: String) {
            val collapsed = WHITESPACE.replace(raw, " ")
            if (collapsed.isEmpty()) return
            if (line.isEmpty()) {
                val t = collapsed.trimStart()
                if (t.isNotEmpty()) line.append(t)
            } else {
                val t = if (line.last() == ' ' && collapsed.first() == ' ') {
                    collapsed.dropWhile { it == ' ' }
                } else {
                    collapsed
                }
                line.append(t)
            }
        }

        fun skip(el: MarkupElement): Boolean {
            if (el.tag in SKIP_TAGS) return true
            val style = el.attrs["style"]?.lowercase()?.replace(" ", "").orEmpty()
            if (style.contains("display:none") || style.contains("visibility:hidden")) return true
            if (el.attrs["aria-hidden"]?.equals("true", ignoreCase = true) == true) return true
            val isTarget = el !== block && fragment in anchorKeysOf(el)
            val markerText = if (el.tag == "a" || isTarget) looksLikeMarker(visibleTextOf(el)) else false
            if (isTarget && markerText) return true
            if (el.tag == "a") {
                val href = el.attrs["href"]?.trim().orEmpty()
                if (href.isNotEmpty() && isBacklinkHref(href) && markerText) return true
            }
            return false
        }

        fun walk(el: MarkupElement) {
            if (skip(el)) return
            if (el.isText) {
                appendText(el.text)
                return
            }
            if (el.tag == "br") {
                flushLine()
                return
            }
            val isBlock = el !== block && el.tag in EXTRACT_BLOCK_TAGS
            if (isBlock) flushLine()
            for (c in el.children) walk(c)
            if (isBlock) flushLine()
        }

        walk(block)
        flushLine()
        if (lines.isEmpty()) return null
        return FootnoteContent(lines.joinToString("\n"))
    }

    private fun findAnchor(root: MarkupElement, fragment: String): MarkupElement? {
        var hit: MarkupElement? = null
        fun walk(el: MarkupElement) {
            if (hit != null) return
            if (fragment in anchorKeysOf(el)) {
                hit = el
                return
            }
            for (c in el.children) walk(c)
        }
        walk(root)
        return hit
    }

    private fun blockContainerOf(el: MarkupElement): MarkupElement {
        var cur: MarkupElement? = el
        var fallback: MarkupElement = el
        while (cur != null && cur.tag != "body") {
            if (cur.tag in EXTRACT_BLOCK_TAGS) return cur
            fallback = cur
            cur = cur.parent
        }
        return fallback
    }

    private fun elementHasNoteSignal(el: MarkupElement): Boolean {
        for ((k, v) in el.attrs) {
            val key = k.lowercase()
            if (key == "style" || key == "href" || key == "src" || key == "lang" || key == "dir") continue
            if (key == "class" || key == "id" || key == "name" || key == "epub:type" || key == "role" ||
                key == "title" || key.startsWith("aria-") || key.startsWith("data-")
            ) {
                if (hasNoteSignal(v)) return true
            }
        }
        return false
    }

    private fun hasNoteSignal(raw: String): Boolean {
        if (raw.isBlank()) return false
        val s = raw.lowercase()
        if (s.contains("footnote") || s.contains("endnote") || s.contains("rearnote") ||
            s.contains("noteref") || s.contains("ftnref") || s.contains("ednref") ||
            s.contains("lnkback") || s.contains("linkback") || s.contains("backlink")
        ) {
            return true
        }
        return NOTE_TOKEN.containsMatchIn(s) || NOTE_N_ID.containsMatchIn(s)
    }

    private fun hasSuperscriptMark(anchor: MarkupElement): Boolean {
        // 上标既可能包在链接里（`<a><sup>[1]</sup></a>`），也可能在链接外（`<sup><a>1</a></sup>`）。
        if (anchor.ancestorsOrRoot.any { it.tag == "sup" }) return true
        fun walk(el: MarkupElement): Boolean {
            if (el.tag == "sup") return true
            for (c in el.children) if (walk(c)) return true
            return false
        }
        return walk(anchor)
    }

    private fun visibleTextOf(el: MarkupElement): String {
        if (el.isText) return el.text
        val sb = StringBuilder()
        fun walk(n: MarkupElement) {
            if (n.isText) sb.append(n.text)
            else if (n.tag == "br") sb.append('\n')
            else for (c in n.children) walk(c)
        }
        walk(el)
        return sb.toString()
    }

    private fun plainTextOf(el: MarkupElement): String {
        if (el.isText) return el.text
        val sb = StringBuilder()
        fun walk(n: MarkupElement) {
            if (n.isText) sb.append(n.text)
            else if (n.tag == "br") sb.append('\n')
            else for (c in n.children) walk(c)
        }
        walk(el)
        return sb.toString()
    }

    private fun looksLikeMarker(raw: String): Boolean {
        val s = raw.trim()
        if (s.isEmpty()) return true
        if (s.length <= 12 && MARKER_CHARS.matches(s)) return true
        val l = s.lowercase()
        if (l in MARKER_WORDS) return true
        if (l.length <= 20 && (l.startsWith("return") || l.startsWith("back"))) return true
        if (s.startsWith("返回") || s.startsWith("回到")) return true
        return false
    }
}
