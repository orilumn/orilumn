package orilumn.reader.engine.html

/**
 * XHTML semantic-tree node (pure logic, zero Android dependency, JVM unit-testable).
 *
 * Built by [HtmlTreeConverter] from the chapter XHTML; it is a stable intermediate representation
 * between parsing and layout: both the legacy `CssLayouter` (span materialization) and the new box
 * engine ([orilumn.reader.engine.laying.NormalFlowLayout]) depend only on this tree rather than raw XML,
 * decoupling parsing from rendering, and malformed-book tolerance is concentrated in this layer.
 *
 * @property tag the tag name (lowercased localName; `#text` denotes a plain-text leaf, `br` a forced line-break node).
 * @property attrs the attribute map (keeps the raw `style`, parsed by the CSS cascade in `StyleComputer`).
 * @property children child nodes; a text leaf's text is stored directly in [text].
 * @property text the text carried by this node itself (only `#text` leaves have a value; empty for other nodes).
 */
class MarkupElement(
    val tag: String,
    val attrs: Map<String, String> = emptyMap(),
    val children: List<MarkupElement> = emptyList(),
    val text: String = "",
    /**
     * 原始 XHTML 标签名 / 属性（导出用；排版一律看 [tag] / [attrs]）。
     *
     * 解析层会剥掉不认识的标签壳、只留白名单属性；正常渲染不受影响，但导出修订版 EPUB
     * 需要把读者没改到的结构原样写回去（`svg` / `epub:type` / 自定义属性等）。
     * 只有解析器建出来的、**没换过标签和属性**的节点带这两项；重放新建或改写的节点为 null。
     */
    val sourceTag: String? = null,
    val sourceAttrs: Map<String, String>? = null,
    /**
     * 章根（`body`）上记下的 `<html>` 元素属性（`class` / `id` / `style` / `bgcolor` /
     * `background`）。树本身仍以 `body` 为根，排版不清算 html 的盒；这里只为
     * CSS 2.1 §14.2 的根背景传播服务：`body` 没写背景时，用 html 的声明补整页底色/背景图。
     * 非根节点恒为空。
     */
    val htmlAttrs: Map<String, String> = emptyMap(),
) {
    /**
     * 复制节点。未换标签 / 属性时沿用 [sourceTag]/[sourceAttrs]，换过就丢掉
     * ——否则导出会把旧标签的原始属性写到一个新标签上。
     */
    fun copyNode(
        tag: String = this.tag,
        attrs: Map<String, String> = this.attrs,
        children: List<MarkupElement> = this.children,
        text: String = this.text,
    ): MarkupElement {
        val keepSource = tag == this.tag && attrs == this.attrs
        return MarkupElement(
            tag,
            attrs,
            children,
            text,
            sourceTag = if (keepSource) sourceTag else null,
            sourceAttrs = if (keepSource) sourceAttrs else null,
            htmlAttrs = htmlAttrs,
        )
    }
    /** Parent node (null for the root). Filled once after build by the converter; readers walk up this
     *  chain for lazy cascade. Strong reference is safe: the tree is acyclic and immutable afterward. */
    var parent: MarkupElement? = null

    /** Cumulative length of all leaf text within the subtree (a `br` counts as 1 line-advance; tags excluded); used for progress conversion without materializing spans. */
    val textLength: Long by lazy {
        if (tag == "#text") text.length.toLong()
        else children.sumOf { it.textLength } + if (tag == "br") 1L else 0L
    }

    val isText: Boolean get() = tag == "#text"

    /**
     * Whether the subtree carries real reading content: non-empty char stream with at least one
     * non-whitespace character (pure cover/svg/blank chapters return false).
     *
     * Shared landing guard: both the Android host (`BookDocumentController.locateStart` and its
     * cross-chapter skips) and the desktop host (`DesktopReaderHost.open`) land on the first
     * significant chapter through this single source instead of duplicating the walk.
     */
    fun hasSignificantText(): Boolean {
        if (textLength <= 0) return false
        fun anyVisible(el: MarkupElement): Boolean {
            if (el.isText) return el.text.any { !it.isWhitespace() }
            // `br` carries no text itself (its +1 lives only in textLength); recurse otherwise.
            for (c in el.children) if (anyVisible(c)) return true
            return false
        }
        return anyVisible(this)
    }

    /**
     * 章节是否至少能画出一页：有正文，**或有插图**（`<img>` 可替换块）。
     *
     * 用于跳转/翻页的空章判定：整页插图章（卷封面、图版、作者像）没有文本，但它是
     * 读者该看到的一页，不能按「空章」跳过。书首仍然是正文先行——`bookStart()` 用
     * [hasSignificantText] 单独判。
     */
    fun hasVisibleContent(): Boolean = hasSignificantText() || anyReplaceable(this)

    private fun anyReplaceable(el: MarkupElement): Boolean {
        if (el.tag == "img") return true
        for (c in el.children) if (anyReplaceable(c)) return true
        return false
    }

    /** Walks from this node to the root (inclusive), nearest first. */
    val ancestorsOrRoot: Sequence<MarkupElement> get() = generateSequence(this) { it.parent }

    override fun toString(): String =
        if (tag == "#text") { if (text.length > 24) text.take(24) + "…" else text }
        else "<$tag>${children.size}"
}