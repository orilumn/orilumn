package orilumn.reader.engine.css

import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 表格单元格（`td` / `th` 里的段落）不听主题 / 读者的「正文首行缩进」与「正文两端对齐」：
 * 格子是窄栏，两字缩进会吃掉半格、两端对齐会把字距撑开（真书《Kotlin 官方教程》「基本类型」
 * 表：格子内容宽约 140px，2em 缩进 80px ⇒ 「整数」被拆成「整 / 数」；`Byte、Short、`
 * 被拉出大空隙）。书自己对格子里的段落写了对齐 / 缩进就照书的，沉默则随容器（通常左对齐、
 * 不缩进，与浏览器默认一致）。
 *
 * 与 `ListItemParagraphIndentTest` 同型：判据是**结构**（祖先里有没有 `td`/`th`），
 * 不是靠选择器写窄 —— tier 42 的主题声明比作者层高，选择器收窄拦不住。
 */
class TableCellParagraphIndentTest {

    /** 主题的最小替身：正文两端对齐 + 首行缩进两字（与 `traditional.css` 同义）。 */
    private val theme = LightCssParser().parse(
        "p, div, li, blockquote, dd { text-align: justify; }\np { text-indent: 2em; }",
    )

    private val ua = LightCssParser().parse("")

    private fun text(value: String) = MarkupElement("#text", text = value)

    private fun para(value: String) = MarkupElement("p", children = listOf(text(value)))

    private fun link(el: MarkupElement) {
        for (c in el.children) {
            c.parent = el
            link(c)
        }
    }

    private data class Sample(
        val tdParagraph: ComputedStyle,
        val thParagraph: ComputedStyle,
        val nestedParagraph: ComputedStyle,
        val bodyParagraph: ComputedStyle,
    )

    /**
     * 一棵「表格 + 表外正文」的最小树：`td > p`、`th > p`、`td > div > p`、`body > p`。
     */
    private fun compute(
        author: String = "",
        theme: StyleSheet? = this.theme,
        ui: String? = null,
    ): Sample {
        val tdP = para("整数")
        val thP = para("类别")
        val nestedP = para("说明")
        val bodyP = para("表外的正文段落")
        val td = MarkupElement("td", children = listOf(tdP))
        val th = MarkupElement("th", children = listOf(thP))
        val div = MarkupElement("div", children = listOf(nestedP))
        val td2 = MarkupElement("td", children = listOf(div))
        val tr = MarkupElement("tr", children = listOf(th, td, td2))
        val table = MarkupElement("table", children = listOf(tr))
        val body = MarkupElement("body", children = listOf(table, bodyP))
        link(body)
        val styles = StyleComputer(
            16f,
            ua,
            listOf(LightCssParser().parse(author)),
            theme = theme,
            ui = ui?.let { LightCssParser().parse(it) },
        ).compute(body)
        return Sample(styles.getValue(tdP), styles.getValue(thP), styles.getValue(nestedP), styles.getValue(bodyP))
    }

    @Test
    fun `传统风格下单元格段落不吃读者首行缩进_表外正文照旧两字`() {
        val s = compute(ui = "p { text-indent: 2em; }")
        assertEquals("td 段落不缩进", 0f, s.tdParagraph.textIndentPx, 0.01f)
        assertEquals("th 段落不缩进", 0f, s.thParagraph.textIndentPx, 0.01f)
        assertEquals("格内容器段落也不缩进", 0f, s.nestedParagraph.textIndentPx, 0.01f)
        assertEquals("表外正文仍是两字", 2f * 16f, s.bodyParagraph.textIndentPx, 0.01f)
    }

    @Test
    fun `书给单元格段落写了缩进就听书的`() {
        val s = compute(author = "td p { text-indent: 0.5em; }")
        assertEquals(0.5f * 16f, s.tdParagraph.textIndentPx, 0.01f)
        assertEquals("th 没写仍不缩进", 0f, s.thParagraph.textIndentPx, 0.01f)
    }

    @Test
    fun `单元格段落默认左对齐_表外正文仍两端对齐`() {
        val s = compute(author = "td { text-align: left; } th { text-align: left; }")
        assertEquals(TextAlign.LEFT, s.tdParagraph.textAlign)
        assertEquals(TextAlign.LEFT, s.thParagraph.textAlign)
        assertEquals("格内容器段落同样左对齐", TextAlign.LEFT, s.nestedParagraph.textAlign)
        assertEquals("表外正文仍两端对齐", TextAlign.JUSTIFY, s.bodyParagraph.textAlign)
    }

    @Test
    fun `书沉默时单元格段落也左对齐`() {
        val s = compute()
        assertEquals(TextAlign.LEFT, s.tdParagraph.textAlign)
        assertEquals(TextAlign.LEFT, s.nestedParagraph.textAlign)
    }

    @Test
    fun `书给格子写了两端对齐时就两端对齐`() {
        val s = compute(author = "td { text-align: justify; }")
        assertEquals(TextAlign.JUSTIFY, s.tdParagraph.textAlign)
    }

    @Test
    fun `读者显式写的对齐仍优先于书与主题`() {
        // UI / 自定义样式是读者当下的意志；本规则只在胜者是主题基线时接管。
        val s = compute(author = "td { text-align: left; }", ui = "p { text-align: justify; }")
        assertEquals(TextAlign.JUSTIFY, s.tdParagraph.textAlign)
    }

    @Test
    fun `原书风格下单元格段落照书_书沉默就不缩进`() {
        val s = compute(author = "td > p { text-indent: 1em; }", theme = null)
        assertEquals("书写了就照书", 1f * 16f, s.tdParagraph.textIndentPx, 0.01f)
        assertEquals("书沉默的格子不缩进", 0f, s.nestedParagraph.textIndentPx, 0.01f)
    }
}
