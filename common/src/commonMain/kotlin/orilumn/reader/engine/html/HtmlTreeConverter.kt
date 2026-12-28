package orilumn.reader.engine.html

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.nodes.TextNode

/**
 * Converts chapter XHTML → [MarkupElement] semantic tree (pure, unit-testable).
 *
 * Uses Ksoup (jsoup's KMP port) HTML5 fault-tolerant parser exclusively, which:
 * - Accepts well-formed XHTML (most EPUBs)
 * - Repairs malformed XHTML (unclosed tags, bare `&`, comments with internal `--`)
 * - Preserves element structure so layout never sees a flat text blob
 *
 * Whitelist strategy: whitelisted tags are kept semantically; non-whitelisted tags are
 * "de-shelled" — only their child nodes pass through and the tag's own attributes are dropped,
 * eliminating messy-book interfering styles at the source. Layout-relevant style info is kept in
 * [MarkupElement.attrs]'s inline `style` value for later parsing by the CSS cascade.
 *
 * **改了这里的树形语义（标签映射 / 属性取舍 / 文本切分）必须同步 bump
 * [orilumn.reader.engine.ChapterStructureCodec.TREE_VERSION]**：开书会优先复用导入时落盘的
 * 结构缓存，版本不动的改动对已有书完全无效（SVG 封面图整章空白就是这么来的）。
 */
class HtmlTreeConverter(
    /**
     * 是否同时记下原始标签 / 属性（[MarkupElement.sourceTag] / [MarkupElement.sourceAttrs]）。
     *
     * 默认关闭：排版只看白名单语义，阅读路径不必为保真输出多存一份属性表。需要把未改动的
     * 原始标签 / 属性原样写回（保真序列化 / 往返测试）时，调用方显式打开。
     */
    private val preserveSource: Boolean = false,
) {

    /**
     * Parses XHTML with Ksoup, returning the body tree and CSS sources.
     */
    private fun parse(xhtml: String): ParsedResult {
        val cleaned = xhtml.trimStart('\uFEFF', ' ', '\t', '\n', '\r')
        val doc = Ksoup.parse(cleaned)
        val report = CfiReport()
        val tree = bodyTree(doc, report)
        // The lazy-cascade path (`StyleComputer.resolve`) walks MarkupElement.parent for inheritance and
        // container-width propagation, so the parent chain MUST be populated here for every node.
        tree?.let { fillParents(it, null) }
        val css = collectCssSources(doc)
        return ParsedResult(tree, css, report)
    }

    /** 一次解析的产物：树 + CSS 来源 + CFI 生成守卫记录（见 [CfiReport]）。 */
    private class ParsedResult(
        val tree: MarkupElement?,
        val css: Pair<List<String>, List<String>>,
        val report: CfiReport,
    )

    /**
     * 解析期记录的 CFI 生成守卫（可行性分析 §5 P4-5）：CFI 按 DOM 子节点计数走，
     * 我们的树与 DOM 有两类分歧（见 [ParsedChapter.cfiDivergence]）；导出侧生成 CFI
     * 前必须确认无分歧、且 body 在标准步位（[ParsedChapter.bodyStep]）。只在 parse 内
     * 单次使用、随解析创建，不在实例上留状态（转换器实例可被多处复用）。
     */
    private class CfiReport {
        var divergence: Boolean = false
        var bodyStep: Int = 0
    }

    /** Fills [MarkupElement.parent] for the whole subtree (roots have null). Single DFS after build, so
     *  every consumer — full-chapter and lazy — sees a consistent ancestor chain. */
    private fun fillParents(node: MarkupElement?, parent: MarkupElement?) {
        if (node == null) return
        node.parent = parent
        for (c in node.children) fillParents(c, node)
    }

    /**
     * Converts a chapter XHTML to its body [MarkupElement] tree only (legacy entry point).
     *
     * `<head>`/`<style>`/`<script>` content is intentionally dropped here, just like before; callers
     * that need the chapter's author stylesheets should use [convertWithStyles] instead.
     */
    fun convert(xhtml: String): MarkupElement? = parse(xhtml).tree

    /**
     * Parses a chapter and returns both the body [MarkupElement] tree and the chapter's CSS sources
     * (embedded `<style>` text and `rel=stylesheet` `<link>` hrefs) as a [ParsedChapter].
     *
     * The body tree is identical to [convert]; this is the entry point the typesetting engine uses
     * so author stylesheets can reach the cascade. Ksoup preserves element structure even for
     * malformed XHTML — callers never see a flat text blob.
     */
    fun convertWithStyles(xhtml: String): ParsedChapter? {
        val r = parse(xhtml)
        val (styles, linkHrefs) = r.css
        return r.tree?.let {
            ParsedChapter(
                tree = it,
                styles = styles,
                linkHrefs = linkHrefs,
                cfiDivergence = r.report.divergence,
                bodyStep = r.report.bodyStep,
            )
        }
    }

    // ------------------------------------------------------------------
    // Ksoup helpers
    // ------------------------------------------------------------------

    private fun bodyTree(doc: com.fleeksoft.ksoup.nodes.Document, report: CfiReport): MarkupElement? {
        val body = doc.body()
        val html = doc.children().firstOrNull { it.tagName().equals("html", ignoreCase = true) }
        // bodyStep：body 在 html 元素子节点里的 CFI 偶数步（2*(i+1)）。解析器归一化为
        // head+body → 典型 4；畸形结构（body 不在 html 直属子节点）找不到 → 0，CFI 生成侧 fail-closed。
        if (html != null) {
            val idx = html.children().indexOf(body)
            if (idx >= 0) report.bodyStep = 2 * (idx + 1)
        }
        return MarkupElement(
            "body",
            // 根 body 的 class/id 保留进级联（`body.xxx …` 选择器与 body id 锚点，浏览器标准行为；
            // 无属性即与旧 tree 逐字一致）。`style` 也保留：EPUB 里大量整页背景
            // （`<body style="background:url(...)...">`）就写在这里，丢掉等于整页背景消失；
            // 体级其它内联声明按作者层正常参与级联（浏览器同式）。
            attribs(body, "class", "id", "bgcolor", "background", "style", "text"),
            // 直接挂在 body 下的文字（`<body>零散文字<p>…</p></body>`）也要进来：只取 `children()`
            // 等于把这几截文字整段丢掉——书里看得见的位置突然什么都不剩，更谈不上选中、修改。
            // `childNodesInOrder` 与块级分支同一口径（文本按文档序、`<style>` 之类照旧跳过）。
            children = childNodesInOrder(body, report),
            sourceTag = sourceTagOf("body"),
            sourceAttrs = rawAttrs(body),
            // `<html>` 不进盒树（会多一层盒、改变全书版面）；只把它的属性记在根上，
            // 供级联按 CSS 2.1 §14.2 在 `body` 没写背景时补整页底色/背景图。
            htmlAttrs = html?.let { attribs(it, "class", "id", "bgcolor", "background", "style", "text") }.orEmpty(),
        )
    }

    /** 原始属性全量（导出用；[attribs] 只留排版需要的那一部分）。 */
    private fun rawAttrs(el: Element): Map<String, String>? =
        if (preserveSource) el.attributes().associate { it.key to it.value } else null

    private fun sourceTagOf(tag: String): String? = if (preserveSource) tag else null

    /** svg 子树里是否含位图 `<image>`（含 `<g>` 等容器下的）。 */
    private fun containsSvgImage(el: Element): Boolean =
        el.children().any { it.tagName().lowercase() == "image" || containsSvgImage(it) }

    private fun collectCssSources(doc: com.fleeksoft.ksoup.nodes.Document): Pair<List<String>, List<String>> {
        val styles = doc.select("style").mapNotNull { it.data().trim().takeIf { s -> s.isNotEmpty() } }
        val linkHrefs = doc.select("link[rel~=stylesheet]").mapNotNull {
            it.attr("href").trim().takeIf { h -> h.isNotEmpty() }
        }
        return styles to linkHrefs
    }

    private fun toMarkup(el: Element, report: CfiReport): MarkupElement? {
        val tag = el.tagName().lowercase()
        val raw = rawAttrs(el)
        return when (tag) {
            "body", "html" -> MarkupElement(
                "body",
                // P3-b: body 的表示型背景属性保留（bgcolor/background 下沉进级联）；
                // 内联 `style` 同样保留（整页背景常写在这里，丢体级内联样式等于丢整页背景）。
                attribs(el, "bgcolor", "background", "style"),
                children = el.children().mapNotNull { toMarkup(it, report) },
                sourceTag = sourceTagOf("body"),
                sourceAttrs = raw,
            )
            "style", "script", "head", "title", "link", "meta" -> null
            // `ol` keeps its start / reversed / type attributes (list numbering) — handled before the
            // generic block branch because `reversed` is a boolean attribute whose raw value is ""
            // and would otherwise be dropped by attribs().
            "ol" -> MarkupElement(
                tag, olAttrs(el), childNodesInOrder(el, report),
                sourceTag = sourceTagOf(tag), sourceAttrs = raw,
            )
            in BLOCK_TAGS -> MarkupElement(
                tag,
                attribs(el, "style", "align", "class", "id", "bgcolor", "background", "cite", "value", "summary"),
                childNodesInOrder(el, report),
                sourceTag = sourceTagOf(tag),
                sourceAttrs = raw,
            )
            // `a` additionally keeps its `href` (link target) and `name` (anchor target) so the render
            // layer can build link/anchor navigation.
            "a" -> MarkupElement(
                tag, attribs(el, "style", "title", "class", "id", "href", "name"), childNodesInOrder(el, report),
                sourceTag = sourceTagOf(tag), sourceAttrs = raw,
            )
            in INLINE_TAGS -> MarkupElement(
                tag, attribs(el, "style", "title", "class", "id", "cite", "datetime"), childNodesInOrder(el, report),
                sourceTag = sourceTagOf(tag), sourceAttrs = raw,
            )
            // `br` keeps `clear`（HTML4 表示型布尔/关键字属性）so `br clear="all"` can later drive
            // block-level float clearing (P4); preservation happens here, consumption is later.
            "br" -> MarkupElement("br", attribs(el, "clear"), sourceTag = sourceTagOf(tag), sourceAttrs = raw)
            "img" -> MarkupElement(
                "img", attribs(el, "src", "alt", "title", "style", "width", "height", "border", "align", "class", "srcset", "sizes"),
                sourceTag = sourceTagOf(tag), sourceAttrs = raw,
            )
            // EPUB 的 SVG 封面：`<svg viewBox=… width="100%" height="100%"><image xlink:href=…/></svg>`。
            // 位图子项转成块级容器里的 `img`（见下一条），无位图子项的内联矢量 svg 仍按未知标签脱壳。
            "svg" -> if (containsSvgImage(el)) {
                MarkupElement(
                    "div", attribs(el, "class", "id", "style"), children = childNodesInOrder(el, report),
                    sourceTag = sourceTagOf(tag), sourceAttrs = raw,
                )
            } else {
                MarkupElement(
                    tag = STRIP_TAG, children = childNodesInOrder(el, report),
                    sourceTag = sourceTagOf(tag), sourceAttrs = raw,
                )
            }
            // SVG `<image>` → `img`：`xlink:href`/`href` 即图片地址；宽高在 SVG 用户坐标系里，
            // 不是 CSS px，故不拿来当尺寸，统一按视口宽（`width:100%`）等比缩放（`meet` 语义）。
            "image" -> {
                val href = el.attr("xlink:href").ifEmpty { el.attr("href") }.trim()
                if (href.isEmpty()) {
                    MarkupElement(tag = STRIP_TAG, children = childNodesInOrder(el, report), sourceTag = sourceTagOf(tag), sourceAttrs = raw)
                } else {
                    MarkupElement(
                        "img",
                        mapOf("src" to href, "style" to "width:100%;height:auto"),
                        sourceTag = sourceTagOf(tag), sourceAttrs = raw,
                    )
                }
            }
            // Tables are preserved as a nested structure (table > section/row > cell) instead of being
            // flattened, so the box layer can build a real 2D grid. Cells keep their colspan/rowspan.
            // colgroup/col are kept as column metadata: TableGridModel reads only tr/section children,
            // so they pass through layout untouched yet remain available to a future column model.
            "table", "thead", "tbody", "tfoot", "tr" ->
                MarkupElement(
                    tag,
                    attribs(el, "style", "align", "class", "id", "border", "bgcolor", "background", "summary", "cellpadding", "cellspacing", "valign"),
                    childNodesInOrder(el, report),
                    sourceTag = sourceTagOf(tag),
                    sourceAttrs = raw,
                )
            "colgroup", "col" ->
                MarkupElement(
                    tag, attribs(el, "style", "align", "class", "id", "span", "width"), childNodesInOrder(el, report),
                    sourceTag = sourceTagOf(tag), sourceAttrs = raw,
                )
            "td", "th", "caption" ->
                MarkupElement(
                    tag, cellAttrs(el), childNodesInOrder(el, report),
                    sourceTag = sourceTagOf(tag), sourceAttrs = raw,
                )
            else -> MarkupElement(
                tag = STRIP_TAG,
                children = childNodesInOrder(el, report),
                sourceTag = sourceTagOf(el.tagName()),
                sourceAttrs = raw,
            )
        }
    }

    /**
     * Collects child DOM nodes in document order, interleaving element children with text runs.
     * Uses [TextNode.getWholeText] (not `.text()`) so raw whitespace inside `<pre>` and code blocks
     * is preserved — Ksoup's `.text()` would fold it.
     *
     * 跳过节点（注释/CDATA/PI）与剥丢元素（`<style>`/`<script>` 等）都会让树与 DOM 的子节点
     * 计数分叉（见 [ParsedChapter.cfiDivergence]）：文本跨跳过节点合并、元素被剥丢时记上守卫。
     * 守卫只读不改树——树形语义不变，不需动 TREE_VERSION。
     */
    private fun childNodesInOrder(el: Element, report: CfiReport): List<MarkupElement> {
        val out = ArrayList<MarkupElement>()
        val text = StringBuilder()
        var skipped = false
        for (node in el.childNodes()) {
            when (node) {
                is Element -> {
                    if (text.isNotEmpty()) { out.add(MarkupElement("#text", text = text.toString())); text.setLength(0) }
                    val child = toMarkup(node, report)
                    // 剥丢的元素（body 内的 style/script 等）：DOM 仍计为元素子节点，树里没了 → 元素序分叉。
                    if (child == null) report.divergence = true
                    child?.let { out.add(it) }
                }
                is TextNode -> {
                    // 文本跨跳过节点合并：DOM 拆成两个文本节点、这里并成一个 → 文本子节点序分叉。
                    if (skipped && text.isNotEmpty()) report.divergence = true
                    text.append(node.getWholeText())
                }
                else -> skipped = true // comments, data nodes, etc. — skip
            }
        }
        if (text.isNotEmpty()) out.add(MarkupElement("#text", text = text.toString()))
        return out
    }

    /** `ol` list-numbering attributes; adds `reversed` (a boolean attr whose raw value is "") so
     *  the box/render layers can do ordered-list numbering. */
    private fun olAttrs(el: Element): Map<String, String> {
        val out = HashMap(attribs(el, "style", "align", "class", "id", "start", "type"))
        if (el.hasAttr("reversed")) out["reversed"] = "true"
        return out
    }

    /** `td`/`th`/`caption` HTML4 表示型属性：网格（colspan/rowspan）+ 单元格外观（bgcolor/background/
     *  valign）+ 无障碍（scope/headers）。`nowrap` 是布尔属性（原始值为 ""），仿 [olAttrs] 特判保留。 */
    private fun cellAttrs(el: Element): Map<String, String> {
        val out = HashMap(
            attribs(el, "style", "align", "class", "id", "colspan", "rowspan", "bgcolor", "background", "valign", "scope", "headers", "width", "height"),
        )
        if (el.hasAttr("nowrap")) out["nowrap"] = "true"
        return out
    }

    private fun attribs(el: Element, vararg names: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (n in names) {
            val v = el.attr(n)
            if (v.isNotEmpty()) out[n] = v
        }
        // Global semantic attributes, captured on any element so downstream box/render/nav layers and
        // attribute selectors can see them: canonical `lang` (prefer xml:lang, fall back to lang),
        // text direction `dir`, EPUB structure role `epub:type`, ARIA `role`, and the generic
        // `aria-*`/`data-*` prefixes.
        val xmlLang = el.attr("xml:lang")
        val lang = el.attr("lang")
        when {
            xmlLang.isNotEmpty() -> out["lang"] = xmlLang
            lang.isNotEmpty() -> out["lang"] = lang
        }
        el.attr("dir").takeIf { it.isNotEmpty() }?.let { out["dir"] = it }
        el.attr("epub:type").takeIf { it.isNotEmpty() }?.let { out["epub:type"] = it }
        el.attr("role").takeIf { it.isNotEmpty() }?.let { out["role"] = it }
        for (a in el.attributes()) {
            val k = a.key
            if (k.startsWith("aria-") || k.startsWith("data-")) out[k] = a.value
        }
        return out
    }

    companion object {
        /** Tag marker for a de-shelled container (see stripWrapper). */
        const val STRIP_TAG = ""

        /** Block-level tags (affect paragraph splitting). Kept at least as wide as the box authority
         *  set `NormalFlowLayout.BLOCK_TAGS` so every known box block survives parsing as a semantic
         *  node instead of being de-shelled into bare text. */
        val BLOCK_TAGS = setOf(
            "p", "div", "blockquote", "pre", "h1", "h2", "h3", "h4", "h5", "h6",
            "ul", "ol", "li", "section", "header", "footer", "figure", "figcaption",
            "article", "aside", "nav", "dl", "dt", "dd", "address", "hr",
            "main", "hgroup", "details", "summary",
        )

        /** Inline tags (follow the text flow; do not split paragraphs).
         *  `kbd`/`samp`/`tt` stay semantic alongside `code` so the UA sheet's
         *  `code, kbd, samp, tt { font-family: monospace }` reaches the cascade instead of
         *  being de-shelled (tag dropped, monospace lost). EPUB2/3 附加行内标签
         *  （s/del/ins/abbr/acronym/dfn/cite/var/mark/time/data/bdi/bdo/wbr/ruby/rt/rp）一并
         *  保留语义，UA 层给出对应默认渲染。P6-b：注音结构标签（rbc/rtc/rb）透明行内容器，
         *  子文本顺排，叠排配对见 [RubyRuns]。 */
        val INLINE_TAGS = setOf(
            "strong", "b", "em", "i", "u", "a", "code", "kbd", "samp", "tt",
            "span", "sub", "sup", "q", "small", "big",
            "s", "del", "ins", "abbr", "acronym", "dfn", "cite", "var",
            "mark", "time", "data", "bdi", "bdo", "wbr", "ruby", "rt", "rp",
            "rbc", "rtc", "rb",
        )
    }
}
