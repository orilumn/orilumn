package orilumn.reader.engine.css

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主题给「引用块 / 表格」的前后呼吸：与 `pre` / 代码块同一档上下段距（1rem ≈ 正文一个字号），
 * 且只声明上下、不碰左右。
 *
 * 起因：真书《Kotlin 官方教程》「基本类型」页 —— `+=`、`-=` 那条提示是 `<blockquote>`，
 * 书把它写成 `margin: 1em 0 0 2em`（下边归零），下面紧跟一段文字再贴一张表；表格则
 * **谁都没给边距**（主题没有、UA 没有、书也没有），于是「表头上紧贴正文、框线压着上一行」。
 *
 * 圆桌：主题层（tier 42）出声明，表内不写死绝对值——纵边距照旧随疏密滑块乘算（见
 * `P1StyleComputationTest` 的 blockquote 一条）。只写 `margin-top`/`margin-bottom` 是因为
 * 左右两边是书的版面意图（引用块的 2em 左缩进、表格的 `margin:auto` 居中），主题动了就歪。
 */
class ThemeBlockMarginsTest {

    private fun profile(theme: String) = TypographicProfile.build(
        ReaderSettings.DEFAULT.copy(layoutTheme = theme),
        density = 1f,
    )

    private fun styleOf(theme: String, tag: String, author: String = ""): ComputedStyle {
        val p = profile(theme)
        val el = MarkupElement(tag, children = listOf(MarkupElement("#text", text = "测试")))
        val body = MarkupElement("body", children = listOf(el))
        el.parent = body
        val engine = StyleComputer(
            p.bodyPx,
            uaSheetFromProfile(p),
            if (author.isEmpty()) emptyList() else listOf(LightCssParser().parse(author)),
            themeSheetFromProfile(p),
        )
        return engine.compute(body).getValue(el)
    }

    @Test
    fun `传统与现代表格引用块都有与正文一致的上下段距`() {
        for (theme in listOf("traditional", "modern")) {
            val p = profile(theme)
            for (tag in listOf("blockquote", "table")) {
                val s = styleOf(theme, tag)
                assertEquals("$theme/$tag 上边距应为正文一个字", p.bodyPx, s.margin.top, 0.5f)
                assertEquals("$theme/$tag 下边距应为正文一个字", p.bodyPx, s.margin.bottom, 0.5f)
            }
        }
    }

    @Test
    fun `主题不碰引用块的左缩进`() {
        // UA 给 blockquote 2.5em 左缩进，主题只声明上下 ⇒ 左边仍是 UA 的值。
        val body = profile("traditional").bodyPx
        val s = styleOf("traditional", "blockquote")
        assertEquals(2.5f * body, s.margin.left, 0.5f)
    }

    @Test
    fun `书写的左右边距与表格居中保留`() {
        // 真书形态：`blockquote{margin:1em 0 0 2em}`、`table{width:90%;margin:0 auto}`。
        // 主题接管上下（书的 0 下边距被补成一字），左右照书：2em 缩进、表格 auto 居中。
        val body = profile("traditional").bodyPx
        val bq = styleOf("traditional", "blockquote", author = "blockquote { margin: 1em 0 0 2em; }")
        assertEquals(2f * body, bq.margin.left, 0.5f)
        assertEquals(0f, bq.margin.right, 0.5f)
        assertEquals("书的 0 下边距被主题补成一字", body, bq.margin.bottom, 0.5f)

        val table = styleOf("traditional", "table", author = "table { width: 90%; margin: 0 auto; }")
        assertTrue("表格仍靠 auto 左边距居中", table.marginLeftAuto)
        assertTrue("表格仍靠 auto 右边距居中", table.marginRightAuto)
    }

    @Test
    fun `原书风格不加载主题_表格不会被凭空加边距`() {
        // 原书听书：表格边距回到「谁都没写」= 0（浏览器默认），引用块仍走 UA 的 1em。
        val body = profile("original").bodyPx
        val table = styleOf("original", "table")
        assertEquals(0f, table.margin.top, 0.5f)
        assertEquals(0f, table.margin.bottom, 0.5f)
        val bq = styleOf("original", "blockquote")
        assertEquals(body, bq.margin.top, 0.5f)
        assertFalse("引用块的 UA 左缩进不是 auto", bq.marginLeftAuto)
    }
}
