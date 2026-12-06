package orilumn.reader.engine.css

import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 书用硬换行（`<br>`）把 `<p>` 排成「一行一条」的版权信息 / 清单时，主题 / UI 的正文首行
 * 缩进只推第一条、后续硬换行行顶格，整块反而错位。
 *
 * 判据是**书自己声明了缩进**：书的 `.normalp{text-indent:0}` 就是作者对这块行式排版的明确
 * 判断，读者主题不接管。书沉默的段落照旧吃读者缩进；列表项的项目行另由「列表项第一段
 * 齐左」这条结构规则处理（见 [ListItemParagraphIndentTest]）。
 *
 * `<br>` 是软回车（Word 的 Shift+Enter）：只换行、不另起段，所以硬换行后的行不重新缩进，
 * 一段只吃一次首行缩进。
 */
class LineOrientedParagraphIndentTest {

    private val theme = LightCssParser().parse(
        "p { text-indent: 2em; }",
    )

    private fun node(tag: String, attrs: Map<String, String> = emptyMap(), children: List<MarkupElement> = emptyList()) =
        MarkupElement(tag, attrs, children)

    private fun link(el: MarkupElement) {
        for (c in el.children) {
            c.parent = el
            link(c)
        }
    }

    private fun text(value: String) = MarkupElement("#text", text = value)

    private fun br() = node("br")

    private fun compute(
        p: MarkupElement,
        author: String,
        ui: String? = null,
    ): ComputedStyle {
        val body = node("body", children = listOf(p))
        link(body)
        return StyleComputer(
            16f,
            LightCssParser().parse("p { margin: 1em 0; }"),
            listOf(LightCssParser().parse(author)),
            theme = theme,
            ui = ui?.let { LightCssParser().parse(it) },
        ).compute(body)[p]!!
    }

    @Test
    fun `书声明了缩进的硬换行段落不听主题缩进`() {
        val p = node(
            "p",
            mapOf("class" to "normalp"),
            listOf(text("出版：浙江出版集团"), br(), text("浙江 杭州"), br()),
        )
        val st = compute(p, ".normalp { text-indent: 0em; }")
        assertEquals(0f, st.textIndentPx, 0.01f)
    }

    @Test
    fun `书声明了缩进的硬换行段落也不听读者 UI 缩进`() {
        val p = node(
            "p",
            mapOf("class" to "normalp"),
            listOf(text("DNA-BN：ECFP"), br(), text("最后修订：")),
        )
        val st = compute(p, ".normalp { text-indent: 0em; }", ui = "p { text-indent: 3em; }")
        assertEquals(0f, st.textIndentPx, 0.01f)
    }

    @Test
    fun `没有硬换行的正常段落仍按主题缩进`() {
        val p = node("p", mapOf("class" to "normalp"), listOf(text("这是一段会自己折行的正文。")))
        val st = compute(p, ".normalp { text-indent: 0em; }")
        assertEquals(2f * 16f, st.textIndentPx, 0.01f)
    }

    @Test
    fun `书自己写的缩进在硬换行段落里照旧生效`() {
        val p = node(
            "p",
            mapOf("class" to "normalp"),
            listOf(text("第一行"), br(), text("第二行")),
        )
        val st = compute(p, ".normalp { text-indent: 1em; }")
        assertEquals(1f * 16f, st.textIndentPx, 0.01f)
    }

    @Test
    fun `书没声明缩进的硬换行段落仍吃读者缩进`() {
        // 列表项里靠 `<br>` 分出的正文段就落在这里：书没对它们表态，读者缩进照旧，
        // 段落之间的层次不会被「硬换行不缩进」一刀切掉。
        val p = node(
            "p",
            emptyMap(),
            listOf(text("附属于列表的正文段落"), br(), text("另一个正文段落")),
        )
        val st = compute(p, "p { margin: 0; }")
        assertEquals(2f * 16f, st.textIndentPx, 0.01f)
    }

    @Test
    fun `硬换行包在行内容器里也认得出`() {
        val p = node(
            "p",
            mapOf("class" to "normalp"),
            listOf(node("span", children = listOf(text("第一行"), br(), text("第二行")))),
        )
        val st = compute(p, ".normalp { text-indent: 0em; }")
        assertEquals(0f, st.textIndentPx, 0.01f)
    }

    @Test
    fun `硬换行只是换行_不另起一段的缩进`() {
        // `<br>` 是软回车（Word 里的 Shift+Enter）：只换行，不算另起一段，所以同一段里
        // 后面的行不重复缩进。列表项的项目行也一样——整块齐左，`<br>` 不会把它推出两字。
        val p = node(
            "p",
            emptyMap(),
            listOf(text("第一行"), br(), text("第二行")),
        )
        val st = compute(p, "p { margin: 0; }")
        assertEquals("整段只吃一次首行缩进", 2f * 16f, st.textIndentPx, 0.01f)
    }
}
