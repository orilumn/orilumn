package orilumn.reader.engine

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.skia.WindowedBookLayout
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 行首全角空格（U+3000）策略的**端到端接线锁**：排版层读 `TypographicProfile` 下发判定，
 * 断行器与每行绘制指令必须拿到同一个值。
 *
 * 只锁机制单测（`LeadingFullWidthSpaceTest`）不够：上一版就是机制做好了、却没有任何调用方
 * 打开开关，功能实际全关。这里从 `BoxChapterLayouter.layout` 一路走到 [WindowedBookLayout]
 * 的绘制行窗口，确认：
 *  - 现代 / 传统：断行按零宽排、绘制行也标记为忽略（否则量画失配）；
 *  - 原书：两边都保留实宽，手打空格真的形成缩进（首行容纳的字更少）。
 */
class LeadingFullWidthSpaceWiringTest {

    private val body = "　　这一段正文以两个手打的全角空格开头，后面跟着足够多的汉字，" +
        "用来让首行真的会断行，从而看出手打空格到底占不占版面。"

    private fun html() = """<html><body><p>$body</p></body></html>"""

    private fun layout(theme: String): ChapterLayouter.ChapterLayoutProduct {
        val profile = TypographicProfile.build(ReaderSettings.DEFAULT.copy(layoutTheme = theme), density = 1f)
        return BoxChapterLayouter().layout(
            markup = HtmlTreeConverter().convert(html())!!,
            cssBundle = null,
            profile = profile,
            contentW = 320,
            contentH = 640,
        )!!
    }

    private fun lines(theme: String) = (layout(theme).layout as WindowedBookLayout).skiaLineWindow()!!

    @Test
    fun `现代传统：断行与绘制都忽略行首全角空格`() {
        for (theme in listOf("modern", "traditional")) {
            val lines = lines(theme)
            assertTrue("[$theme] 前提：必须真的画出文本行", lines.isNotEmpty())
            lines.values.forEach {
                assertTrue("[$theme] 绘制行必须与断行侧同一策略", it.ignoreLeadingFullWidthSpace)
            }
        }
    }

    @Test
    fun `原书：断行与绘制都保留行首全角空格`() {
        val lines = lines("original")
        assertTrue("前提：必须真的画出文本行", lines.isNotEmpty())
        lines.values.forEach {
            assertFalse("原书下手打空格就是书的缩进，不能被吃掉", it.ignoreLeadingFullWidthSpace)
        }
    }

    @Test
    fun `原书首行容纳的字比现代少（手打空格真的占宽）`() {
        val modernFirst = layout("modern").layout.getLineEnd(0)
        val originalFirst = layout("original").layout.getLineEnd(0)
        assertTrue(
            "现代首行应多排下两个零宽的全角空格（现代 $modernFirst / 原书 $originalFirst）",
            modernFirst > originalFirst,
        )
    }
}
