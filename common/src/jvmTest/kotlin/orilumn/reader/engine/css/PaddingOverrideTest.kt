package orilumn.reader.engine.css

import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rust 书 `blockquote{padding:0.5rem;padding-bottom:0.2rem}` 的上下不对称是书自己写的，
 * 引擎必须忠实还原（单边声明覆盖简写对应槽位，其余槽位保留简写值）。
 */
class PaddingOverrideTest {

    @Test
    fun `简写加单边覆盖上下按书算`() {
        val bq = MarkupElement("blockquote")
        val root = MarkupElement("body", children = listOf(bq))
        val styles = StyleComputer(
            18f,
            StyleSheet(emptyList()),
            listOf(LightCssParser().parse("blockquote{margin:0.5rem 0;padding:0.5rem;padding-bottom:0.2rem}")),
        ).compute(root)
        val st = styles[bq]!!
        assertEquals(0.5f * 18f, st.padding.top, 0.001f)
        assertEquals(0.5f * 18f, st.padding.left, 0.001f)
        assertEquals(0.2f * 18f, st.padding.bottom, 0.001f)
        assertEquals(0.5f * 18f, st.margin.top, 0.001f)
    }

    @Test
    fun `padding auto 整条丢弃_保留 UA 左内边距`() {
        val li = MarkupElement("li")
        val ol = MarkupElement("ol", mapOf("class" to "toc3"), listOf(li))
        val body = MarkupElement("body", children = listOf(ol))
        ol.parent = body
        li.parent = ol
        val ua = LightCssParser().parse(
            ReaderStylesheets.ua().replace(ReaderStylesheets.LINK_COLOR_TOKEN, "#0000ff"),
        )
        val author = LightCssParser().parse(
            """
            ol { padding: 0 auto; }
            .toc3 { margin: 0.8em 1em 0.8em -2em; }
            """.trimIndent(),
        )
        val st = StyleComputer(16f, ua, listOf(author)).compute(body)[ol]!!
        // `padding: 0 auto` 非法 ⇒ 整条丢弃，UA 的 2em 左内边距必须保留。
        assertEquals(2f * 16f, st.padding.left, 0.001f)
        assertEquals(0f, st.padding.top, 0.001f)
        assertEquals(-2f * 16f, st.margin.left, 0.001f)
    }

    @Test
    fun `padding 单边 auto 与负值都丢弃`() {
        val ol = MarkupElement("ol")
        val body = MarkupElement("body", children = listOf(ol))
        ol.parent = body
        val ua = LightCssParser().parse(
            ReaderStylesheets.ua().replace(ReaderStylesheets.LINK_COLOR_TOKEN, "#0000ff"),
        )
        val author = LightCssParser().parse(
            """
            ol { padding-left: auto; padding: 1em -2px; }
            """.trimIndent(),
        )
        val st = StyleComputer(16f, ua, listOf(author)).compute(body)[ol]!!
        // 负值让整条简写作废（top 也不能留下 1em）；单边 auto 同样丢弃。
        assertEquals(2f * 16f, st.padding.left, 0.001f)
        assertEquals(0f, st.padding.top, 0.001f)
    }
}
