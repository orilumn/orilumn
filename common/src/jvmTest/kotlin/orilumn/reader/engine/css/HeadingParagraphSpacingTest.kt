package orilumn.reader.engine.css

import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 书把 `<p>` 当标题用（显式居中 / 靠右，或放在居中容器里）时，段间距 / 主题段距 / 正文首行
 * 缩进都不接管：书的上下边距与缩进要保住。
 *
 * 真书《茅盾文学奖全集》的 `历届获奖名单`：`<p class="intitle">第 N 届茅盾文学奖获奖篇目<br/>
 * <span class="sptxt">（19xx—19xx）</span></p>` 由书声明 `text-align:center`、`text-indent:0`、
 * `margin:1.7em 0 1.2em`。传统主题的段间距预设 0 会把上下边距清零，现代主题的
 * `p,li{margin:1em 0}` 也会盖掉书值，首行缩进还把居中标题推向右半行。
 */
class HeadingParagraphSpacingTest {

    private val ua = LightCssParser().parse("p { margin: 1em 0; }")
    private val theme = LightCssParser().parse(
        "p, li { margin: 1em 0; }\np { text-indent: 2em; }\np, div, li { text-align: justify; }",
    )

    private fun node(tag: String, attrs: Map<String, String> = emptyMap(), children: List<MarkupElement> = emptyList()) =
        MarkupElement(tag, attrs, children)

    private fun link(el: MarkupElement) {
        for (c in el.children) {
            c.parent = el
            link(c)
        }
    }

    private fun compute(
        body: MarkupElement,
        author: String,
        paragraphEm: Float?,
    ): Map<MarkupElement, ComputedStyle> {
        link(body)
        return StyleComputer(
            16f,
            ua,
            listOf(LightCssParser().parse(author)),
            theme = theme,
            paragraphEm = paragraphEm,
        ).compute(body)
    }

    private fun paragraph(attrs: Map<String, String> = emptyMap()) =
        node("p", attrs, listOf(node("#text")))

    private val intitleCss =
        ".intitle { font-size: 110%; text-align: center; text-indent: 0em; margin-top: 1.7em; margin-bottom: 1.2em; }"

    @Test
    fun `traditional paragraph spacing does not zero book heading margins`() {
        val p = paragraph(mapOf("class" to "intitle"))
        val out = compute(node("body", children = listOf(p)), intitleCss, paragraphEm = 0f)
        val st = out[p]!!
        assertEquals(TextAlign.CENTER, st.textAlign)
        // 字号 110% × 16 = 17.6；1.7em / 1.2em 按标题字号解。
        assertEquals(1.7f * 17.6f, st.margin.top, 0.01f)
        assertEquals(1.2f * 17.6f, st.margin.bottom, 0.01f)
        assertEquals(0f, st.textIndentPx, 0.01f)
    }

    @Test
    fun `modern theme margins do not replace book heading margins`() {
        val p = paragraph(mapOf("class" to "intitle"))
        val out = compute(node("body", children = listOf(p)), intitleCss, paragraphEm = null)
        val st = out[p]!!
        assertEquals(TextAlign.CENTER, st.textAlign)
        assertEquals(1.7f * 17.6f, st.margin.top, 0.01f)
        assertEquals(1.2f * 17.6f, st.margin.bottom, 0.01f)
        assertEquals(0f, st.textIndentPx, 0.01f)
    }

    @Test
    fun `plain body paragraph still follows paragraph spacing and indent`() {
        val p = paragraph()
        val out = compute(node("body", children = listOf(p)), "", paragraphEm = 0f)
        val st = out[p]!!
        assertEquals(0f, st.margin.top, 0.01f)
        assertEquals(0f, st.margin.bottom, 0.01f)
        assertEquals(32f, st.textIndentPx, 0.01f) // 2em × 16
    }

    @Test
    fun `centered paragraph without book margins keeps theme baseline but no body indent`() {
        val p = paragraph(mapOf("class" to "centered"))
        val out = compute(
            node("body", children = listOf(p)),
            ".centered { text-align: center; }",
            paragraphEm = 0f,
        )
        val st = out[p]!!
        assertEquals(TextAlign.CENTER, st.textAlign)
        assertEquals(16f, st.margin.top, 0.01f) // UA / 主题 1em，而不是段间距 0
        assertEquals(16f, st.margin.bottom, 0.01f)
        assertEquals(0f, st.textIndentPx, 0.01f)
    }

    @Test
    fun `paragraph inside centered container keeps its book margins`() {
        val p = paragraph(mapOf("class" to "body"))
        val div = node("div", mapOf("class" to "center"), listOf(p))
        val out = compute(
            node("body", children = listOf(div)),
            ".center { text-align: center; }\n.body { margin-top: 1.5em; margin-bottom: 0.5em; }",
            paragraphEm = 0f,
        )
        val st = out[p]!!
        assertEquals(TextAlign.CENTER, st.textAlign)
        assertEquals(1.5f * 16f, st.margin.top, 0.01f)
        assertEquals(0.5f * 16f, st.margin.bottom, 0.01f)
        assertEquals(0f, st.textIndentPx, 0.01f)
    }

    @Test
    fun `explicitly left paragraph inside centered container stays body text`() {
        val p = paragraph(mapOf("class" to "body"))
        val div = node("div", mapOf("class" to "center"), listOf(p))
        val out = compute(
            node("body", children = listOf(div)),
            ".center { text-align: center; }\n.body { text-align: left; }",
            paragraphEm = 0f,
        )
        val st = out[p]!!
        // 书显式 left = 正文流 → 仍由主题两端对齐 / 段间距 / 缩进接管。
        assertEquals(TextAlign.JUSTIFY, st.textAlign)
        assertEquals(0f, st.margin.top, 0.01f)
        assertEquals(32f, st.textIndentPx, 0.01f)
    }

    @Test
    fun `shorthand book margins and padding survive traditional paragraph spacing`() {
        val p = paragraph(mapOf("class" to "title"))
        val out = compute(
            node("body", children = listOf(p)),
            ".title { text-align: center; text-indent: 0em; margin: 1.7em 0 1.2em; padding: 0.7em; }",
            paragraphEm = 0f,
        )
        val st = out[p]!!
        // 简写 margin 也要听书：段间距 0（传统主题预设）不能把它清零。
        assertEquals(1.7f * 16f, st.margin.top, 0.01f)
        assertEquals(1.2f * 16f, st.margin.bottom, 0.01f)
        // 内边距主题从不声明，书值原样保留。
        assertEquals(0.7f * 16f, st.padding.top, 0.01f)
        assertEquals(0.7f * 16f, st.padding.bottom, 0.01f)
    }

    @Test
    fun `shorthand book margins survive modern theme margin shorthand`() {
        val p = paragraph(mapOf("class" to "title"))
        val out = compute(
            node("body", children = listOf(p)),
            ".title { text-align: center; text-indent: 0em; margin: 1.7em 0 1.2em; padding: 0.7em; }",
            paragraphEm = null,
        )
        val st = out[p]!!
        // 主题的 `p,li { margin: 1em 0 }` 提成简写后压过书的简写；标题式段落仍听书。
        assertEquals(1.7f * 16f, st.margin.top, 0.01f)
        assertEquals(1.2f * 16f, st.margin.bottom, 0.01f)
        assertEquals(0.7f * 16f, st.padding.top, 0.01f)
        assertEquals(0.7f * 16f, st.padding.bottom, 0.01f)
    }
}
