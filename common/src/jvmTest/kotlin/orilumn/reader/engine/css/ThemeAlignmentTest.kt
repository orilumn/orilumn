package orilumn.reader.engine.css

import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 主题的「正文两端对齐」不吞掉书显式写的**装饰性对齐**（center / right）。
 *
 * 真书《茅盾文学奖全集》的《许茂和他的女儿们》标题页：`<p class="type">·周克芹·</p>` 由书
 * 声明 `text-align: center`，传统 / 现代主题的 `p { text-align: justify }`（tier 42）此前把它
 * 拉成两端对齐。口径：主题只接管正文流（left / justify），书名页、作者署名、落款、图注这类
 * 版面位置仍听书；书没写 center/right 时照旧两端对齐。
 */
class ThemeAlignmentTest {

    private val ua = LightCssParser().parse("")
    private val theme = LightCssParser().parse("p, div, li, blockquote, dd, td { text-align: justify; }")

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
        author: String = "",
        ui: String? = null,
    ): Map<MarkupElement, ComputedStyle> {
        link(body)
        return StyleComputer(
            16f,
            ua,
            if (author.isEmpty()) emptyList() else listOf(LightCssParser().parse(author)),
            theme = theme,
            ui = ui?.let { LightCssParser().parse(it) },
        ).compute(body)
    }

    private fun body(vararg children: MarkupElement) = node("body", children = children.toList())

    private fun paragraph(attrs: Map<String, String> = emptyMap()) =
        node("p", attrs, listOf(node("#text")))

    @Test
    fun `book centered paragraph keeps center under theme justify`() {
        val p = paragraph(mapOf("class" to "type"))
        val out = compute(body(p), author = ".type { text-align: center; }")
        assertEquals(TextAlign.CENTER, out[p]!!.textAlign)
    }

    @Test
    fun `book right aligned paragraph keeps right`() {
        val p = paragraph(mapOf("class" to "signature"))
        val out = compute(body(p), author = ".signature { text-align: right; }")
        assertEquals(TextAlign.RIGHT, out[p]!!.textAlign)
    }

    @Test
    fun `book centered container keeps its paragraphs centered`() {
        val div = node("div", mapOf("class" to "center"), listOf(paragraph()))
        val p = div.children.single()
        val out = compute(body(div), author = ".center { text-align: center; }")
        assertEquals(TextAlign.CENTER, out[div]!!.textAlign)
        assertEquals(TextAlign.CENTER, out[p]!!.textAlign)
    }

    @Test
    fun `presentation align attribute is book intent too`() {
        val p = paragraph(mapOf("align" to "center"))
        val out = compute(body(p))
        assertEquals(TextAlign.CENTER, out[p]!!.textAlign)
    }

    @Test
    fun `book left alignment still yields theme justify`() {
        // 正文流上的 left 是排版偏好，主题应接管（否则许多书的全局 left 会让两端对齐失效）。
        val p = paragraph(mapOf("class" to "body-text"))
        val out = compute(body(p), author = ".body-text { text-align: left; }")
        assertEquals(TextAlign.JUSTIFY, out[p]!!.textAlign)
    }

    @Test
    fun `silent book still gets theme justify`() {
        val p = paragraph()
        val out = compute(body(p))
        assertEquals(TextAlign.JUSTIFY, out[p]!!.textAlign)
    }

    @Test
    fun `reader explicit justify is not replaced by book center`() {
        // 只有主题基线让位；UI / 自定义样式是读者显式意志，仍压过书。
        val p = paragraph(mapOf("class" to "type"))
        val out = compute(
            body(p),
            author = ".type { text-align: center; }",
            ui = "p { text-align: justify; }",
        )
        assertEquals(TextAlign.JUSTIFY, out[p]!!.textAlign)
    }
}
