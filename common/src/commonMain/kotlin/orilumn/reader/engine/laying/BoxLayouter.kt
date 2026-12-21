package orilumn.reader.engine.laying

import orilumn.reader.engine.ImageBoundsReader
import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.StyleComputer
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.paging.BookLayout

/**
 * S3 — box-flow layouter entry point.
 *
 * Computes per-node styles (real cascade), flattens the body into paragraph blocks, flows them into a
 * continuous line stream via [NormalFlowLayout], and wraps it as a [BookLayout] ([BoxBookLayout]) ready
 * for the existing Paginator. It deliberately produces only the line-level geometry [BookLayout]
 * exposes — rendering/pagination consume the same interface, so nothing here touches drawing yet.
 *
 * @param rootFontPx the base/UA body font size (root for `rem` and default size).
 * @param breaker the text shaper (production: the engine-skia `InhouseParagraphBreaker`; tests: a deterministic fake).
 */
class BoxLayouter(
    private val rootFontPx: Float,
    private val breaker: ParagraphBreaker,
    private val density: Float = 1f,
) {
    /**
     * Lays a body tree out as a continuous [BookLayout] line stream.
     *
     * @param root the body tree.
     * @param widthPx content width (px) for line breaking.
     * @param authorSheets parsed chapter stylesheets to participate in the cascade.
     * @param uaSheet reading-profile UA sheet; empty means author + inline only.
     */
    fun layout(root: MarkupElement, widthPx: Int, authorSheets: List<orilumn.reader.engine.css.StyleSheet>, uaSheet: orilumn.reader.engine.css.StyleSheet = orilumn.reader.engine.css.StyleSheet(emptyList())): BookLayout {
        val styleMap = StyleComputer(rootFontPx, uaSheet, authorSheets).compute(root)
        return layoutWith(root, widthPx, styleMap)
    }

    /** Same as [layout] but with a precomputed style map (allows tests to reuse one cascade). */
    fun layoutWith(root: MarkupElement, widthPx: Int, styleMap: Map<MarkupElement, ComputedStyle>): BookLayout =
        BoxBookLayout(layoutBoxes(root, widthPx, styleMap))

    /**
     * Full box-model layout: returns the continuous line stream **and** the box tree (for
     * background/border drawing via [BoxDrawer]).
     *
     * @param root the body tree.
     * @param widthPx content width (px) for line breaking.
     * @param styleMap per-node computed styles from the cascade.
     * @param classify block classification (default: tag blocks + cascaded CSS display:block).
     *   Callers with a [StyleComputer] should pass [NormalFlowLayout.heavyClassify] so the display gate
     *   stays symmetric with the light path.
     */
    fun layoutBoxes(
        root: MarkupElement,
        widthPx: Int,
        styleMap: Map<MarkupElement, ComputedStyle>,
        classify: BlockClassify = BlockClassify { el -> NormalFlowLayout.defaultBlock(el) || styleMap[el]?.displayBlock == true },
        imageLoader: ImageBoundsReader? = null,
        chapterHref: String = "",
        /** P3-c 生成内容查找（空即无，旧路径）。 */
        genOf: GenOf = EmptyGen,
        /** `::first-letter` 伪元素查找（null = 无该规则；章节开关决定，老书零开销）。 */
        firstLetterOf: FirstLetterOf? = null,
        /** P3：一页内容高（px）；> 0 时施加替换叶高度预算（口径乙）。0 = 不约束（旧行为）。 */
        contentH: Int = 0,
        /** 隐藏判定；默认 = styleMap 的 display:none 口径。上层（engine-skia 重路径）可组合
         *  产品规则（P3-3：自家弹注注释容器判隐藏），机制留在本层、规则不进 laying。 */
        hidden: HiddenCheck? = null,
    ): BoxLayoutResult =
        NormalFlowLayout.layout(
            root, styleMap, breaker, widthPx, classify,
            hidden ?: HiddenCheck { styleMap[it]?.displayNone == true },
            imageLoader, chapterHref, density, genOf, firstLetterOf, contentH,
        )
}