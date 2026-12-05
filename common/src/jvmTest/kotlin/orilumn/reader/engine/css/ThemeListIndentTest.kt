package orilumn.reader.engine.css

import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 排版主题接管列表的 2rem 逐级缩进（tier 42）。
 *
 * 书里常用负的左边距抵消 UA 的 `padding-left: 2em`（真书《茅盾文学奖全集》的 `.toc3`
 * 即 `margin: 0.8em 1em 0.8em -2em`）。原书模式下净缩进为 0；主题模式必须由主题层
 * 把左边距归零并重新声明 2rem 内边距，书的负 margin 不能把主题缩进吃掉。
 *
 * 用 rem 是为了不跟列表自身的小字号（`.toc3` 82%）一起缩小，从而与正文首行缩进对齐。
 */
class ThemeListIndentTest {

    private class Tree(
        val styles: Map<MarkupElement, ComputedStyle>,
        val outerOl: MarkupElement,
        val innerOl: MarkupElement,
        val emptyOl: MarkupElement,
    )

    private fun tree(theme: String?): Tree {
        val ua = LightCssParser().parse(
            ReaderStylesheets.ua().replace(ReaderStylesheets.LINK_COLOR_TOKEN, "#0000ff"),
        )
        val themeSheet = theme?.let { LightCssParser().parse(ReaderStylesheets.theme(it)!!) }
        val author = LightCssParser().parse(
            """
            ol { padding: 0 auto; }
            .toc3 { margin: 0.8em 1em 0.8em -2em; font-size: 82%; }
            .hr { width: 50%; margin: 2em 0 0 0.5em; padding: 0; height: 2px; }
            """.trimIndent(),
        )
        val innerLi = MarkupElement("li")
        val innerOl = MarkupElement("ol", children = listOf(innerLi))
        val outerLi = MarkupElement("li", children = listOf(innerOl))
        val outerOl = MarkupElement("ol", attrs = mapOf("class" to "toc3"), children = listOf(outerLi))
        // 空 `<ol class="hr">` 是书用来画脚注分隔线的装饰，没有子节点。
        val emptyOl = MarkupElement("ol", attrs = mapOf("class" to "hr"))
        val body = MarkupElement("body", children = listOf(outerOl, emptyOl))
        innerLi.parent = innerOl
        innerOl.parent = outerLi
        outerLi.parent = outerOl
        outerOl.parent = body
        emptyOl.parent = body
        val styles = StyleComputer(16f, ua, listOf(author), theme = themeSheet).compute(body)
        return Tree(styles, outerOl, innerOl, emptyOl)
    }

    @Test
    fun `原书负 margin 抵消 UA 的列表缩进`() {
        val t = tree(null)
        val font = 0.82f * 16f
        val st = t.styles[t.outerOl]!!
        assertEquals(-2f * font, st.margin.left, 0.01f)
        assertEquals(2f * font, st.padding.left, 0.01f)
        assertEquals(0f, st.margin.left + st.padding.left, 0.01f)
    }

    @Test
    fun `传统与现代表都把列表左边距归零并给 2rem 内边距`() {
        for (theme in listOf("traditional", "modern")) {
            val t = tree(theme)
            val st = t.styles[t.outerOl]!!
            assertEquals("$theme 的左边距", 0f, st.margin.left, 0.01f)
            assertEquals("$theme 的 2rem 内边距", 2f * 16f, st.padding.left, 0.01f)
        }
    }

    @Test
    fun `主题的列表缩进逐级累加`() {
        val t = tree("traditional")
        val outer = t.styles[t.outerOl]!!
        val inner = t.styles[t.innerOl]!!
        assertEquals(2f * 16f, outer.padding.left, 0.01f)
        assertEquals(2f * 16f, inner.padding.left, 0.01f)
        assertEquals(0f, outer.margin.left, 0.01f)
        assertEquals(0f, inner.margin.left, 0.01f)
        assertEquals(4f * 16f, outer.padding.left + inner.padding.left, 0.01f)
    }

    /**
     * 真书用空 `<ol class="hr">` 画脚注之间的红线（`width:50%` + 2px 高）。
     * 主题若给所有 `ol` 加 2rem 内边距，红线会跟着变长——主题只管有内容的列表。
     */
    @Test
    fun `主题不给空列表加内边距_脚注分隔线保持原长`() {
        for (theme in listOf("traditional", "modern")) {
            val t = tree(theme)
            val st = t.styles[t.emptyOl]!!
            assertEquals("$theme 的空列表左内边距", 0f, st.padding.left, 0.01f)
            assertEquals("$theme 的空列表左边距", 0.5f * 16f, st.margin.left, 0.01f)
        }
    }
}
