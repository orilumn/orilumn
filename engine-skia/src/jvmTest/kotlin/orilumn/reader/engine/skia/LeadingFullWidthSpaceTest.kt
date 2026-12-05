package orilumn.reader.engine.skia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 行首全角空格（U+3000）**不占版面**的回归锁。
 *
 * 中文书常把 `　　` 直接敲在段首当缩进，书自己的 CSS 又写了 `text-indent`，渲染出来是双份缩进；
 * 产品裁决：缩进只由 CSS 控制，行首的全角空格一律画成零宽（字符仍留在文本里）。
 *
 * 施加点在 [SkiaRunMeasurer.advances]（断行 / 对齐 / 簇位轨共用的唯一取宽出口），所以这里
 * 同时锁「量宽」与「落位」两层：
 *  - 量宽：段首与 `\n` 之后的全角空格 advance = 0，行中同字符仍是原宽；
 *  - 落位：[LineAligner.Placement.xs] 里首字的 x 只含 CSS 缩进，不含手打空格的宽。
 *
 * 反证（否则可能是恒假断言）：同一字符放在行中时必须量到实宽。
 */
class LeadingFullWidthSpaceTest {

    private val fam = listOf("STSong", "serif")
    private val fs = 20f
    private val m = SkiaRunMeasurer()

    private fun adv(text: String) = m.advances(text, fs, 0f, "p", fam, 400, false, false)

    @Test
    fun `段首全角空格 advance 为零`() {
        val a = adv("　　中")
        assertEquals("第一个段首全角空格", 0f, a[0], 1e-4f)
        assertEquals("第二个段首全角空格", 0f, a[1], 1e-4f)
        assertTrue("后面正文仍有实宽（反证）", a[2] > 0f)
    }

    @Test
    fun `硬换行后的全角空格同样零宽`() {
        val a = adv("中\n　　文")
        // 0=中 1=\n 2=全角空格 3=全角空格 4=文
        assertEquals(0f, a[2], 1e-4f)
        assertEquals(0f, a[3], 1e-4f)
        assertTrue("换行后的正文仍有实宽（反证）", a[4] > 0f)
    }

    @Test
    fun `行中的全角空格保持原宽`() {
        val a = adv("中　文")
        assertTrue("行中 U+3000 是作者真的想要的间隔，不得吃掉", a[1] > 0f)
    }

    @Test
    fun `段首全角空格不计入自然宽`() {
        val b = InhouseParagraphBreaker(0f)
        fun preferred(t: String) =
            b.preferredWidth(t, fs, fam, 400, false, false, emptyList(), emptyList())
        assertEquals(
            "段首两个全角空格与没有它们时自然宽相同",
            preferred("中").toDouble(), preferred("　　中").toDouble(), 1e-3,
        )
    }

    @Test
    fun `首行落位只含 CSS 缩进`() {
        val indent = 40f
        val text = "　　中文"
        val p = LineAligner().align(
            text, 0..3, fs, 500f, 0f, "p", fam, 400, false, false,
            firstLineIndentPx = indent,
        )
        assertEquals("首字（全角空格）落在缩进处", indent, p.xs[0], 1e-3f)
        assertEquals("第一个正文汉字也只在缩进处（空格零宽）", indent, p.xs[2], 1e-3f)
        assertTrue("正文汉字自身有实宽", p.xs[3] > p.xs[2])
    }

    @Test
    fun `无 CSS 缩进时行首全角空格不产生假缩进`() {
        val text = "　　中文"
        val p = LineAligner().align(
            text, 0..3, fs, 500f, 0f, "p", fam, 400, false, false,
            firstLineIndentPx = 0f,
        )
        assertEquals(0f, p.xs[0], 1e-3f)
        assertEquals("正文从行首开始", 0f, p.xs[2], 1e-3f)
    }
}
