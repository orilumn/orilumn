package orilumn.reader.data.font

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S6 — font subfamily metric + nearest-weight/style selection (pure JVM, no Android).
 */
class FontMatchingTest {

    private fun face(subfamily: String, family: String = "Source Han Sans", id: Long = 0): FontFace =
        FontFace(
            id = id,
            familyName = family,
            displayName = "$family-$subfamily",
            subfamily = subfamily,
            source = FontFace.SOURCE_IMPORTED,
            path = "/fonts/$family-$subfamily.ttf",
            lang = "cjk",
        )

    // ---- SubfamilyMetric weights ----

    @Test
    fun `subfamily 名映射到 CSS 字重`() {
        assertEquals(400, SubfamilyMetric.weight("Regular"))
        assertEquals(400, SubfamilyMetric.weight(""))
        assertEquals(700, SubfamilyMetric.weight("Bold"))
        assertEquals(300, SubfamilyMetric.weight("Light"))
        assertEquals(500, SubfamilyMetric.weight("Medium"))
        assertEquals(600, SubfamilyMetric.weight("SemiBold"))
        assertEquals(800, SubfamilyMetric.weight("ExtraBold"))
        assertEquals(900, SubfamilyMetric.weight("Black"))
        assertEquals(509, SubfamilyMetric.weight("509R"))
    }

    @Test
    fun `文件自报字重压过名字`() {
        // 寒蝉端黑宋 Soft 名字不含字重词，OS/2 却是 900；思源黑体 Normal OS/2=350；
        // 阿里巴巴 Black OS/2=1000 夹到 900。名字只用于展示，不能决定 CSS 数字。
        assertEquals(900, SubfamilyMetric.weight("Soft", 900))
        assertEquals(350, SubfamilyMetric.weight("Normal", 350))
        assertEquals(900, SubfamilyMetric.weight("115 Black", 1000))
        assertEquals(400, SubfamilyMetric.weight("Regular", 0)) // 旧行无 OS/2 才回退名字
    }

    @Test
    fun `选面用 OS 二字重而不是名字`() {
        val soft = face("Soft", id = 1).copy(weightClass = 900)
        val regular = face("Regular", id = 2).copy(weightClass = 400)
        assertEquals(soft.id, FontFaceMatcher.choose(listOf(soft, regular), 900, false)?.id)
        assertEquals(regular.id, FontFaceMatcher.choose(listOf(soft, regular), 400, false)?.id)
    }

    @Test
    fun `中文字重名映射到 CSS 字重`() {
        // Sarasa/苹方中文记录口径（与 FontParser.localizedName 同源）。
        assertEquals(400, SubfamilyMetric.weight("常规体"))
        assertEquals(700, SubfamilyMetric.weight("粗体"))
        assertEquals(600, SubfamilyMetric.weight("中粗体"))
        assertEquals(500, SubfamilyMetric.weight("中等"))
        assertEquals(500, SubfamilyMetric.weight("中黑体"))
        assertEquals(300, SubfamilyMetric.weight("细体"))
        assertEquals(200, SubfamilyMetric.weight("特细体"))
        assertEquals(100, SubfamilyMetric.weight("纤细体"))
        assertEquals(200, SubfamilyMetric.weight("极细体"))
        assertEquals(800, SubfamilyMetric.weight("特粗体"))
        assertEquals(900, SubfamilyMetric.weight("黑体"))
        assertTrue(SubfamilyMetric.italic("斜体"))
        assertTrue(SubfamilyMetric.italic("粗斜体"))
        assertFalse(SubfamilyMetric.italic("粗体"))
    }

    @Test
    fun `Hiragino W 档映射到 CSS 字重`() {
        // Hiragino Sans W0–W9 / 明朝 W3·W6：单数字档（可选 W 前缀）×100，
        // 否则 W3→3 这类非法锚点选了也永远生效不了。
        assertEquals(100, SubfamilyMetric.weight("W0"))
        assertEquals(300, SubfamilyMetric.weight("W3"))
        assertEquals(600, SubfamilyMetric.weight("W6"))
        assertEquals(900, SubfamilyMetric.weight("W9"))
        // 多位数字仍沿厂商内码口径，不进档位规则。
        assertEquals(509, SubfamilyMetric.weight("509R"))
    }

    @Test
    fun `数字前缀不盖过样式词`() {
        // 阿里巴巴普惠体 3.0：35..115 非 CSS 字重，样式词说了算；否则正文 400 会选中 Black。
        assertEquals(100, SubfamilyMetric.weight("35 Thin"))
        assertEquals(300, SubfamilyMetric.weight("45 Light"))
        assertEquals(400, SubfamilyMetric.weight("55 Regular"))
        assertEquals(500, SubfamilyMetric.weight("65 Medium"))
        assertEquals(600, SubfamilyMetric.weight("75 SemiBold"))
        assertEquals(700, SubfamilyMetric.weight("85 Bold"))
        assertEquals(800, SubfamilyMetric.weight("95 ExtraBold"))
        assertEquals(900, SubfamilyMetric.weight("105 Heavy"))
        assertEquals(900, SubfamilyMetric.weight("115 Black"))
    }

    @Test
    fun `普惠体各档按样式词对号入座`() {
        val family = listOf(
            face("55 Regular", id = 1),
            face("85 Bold", id = 2),
            face("95 ExtraBold", id = 3),
            face("105 Heavy", id = 4),
            face("115 Black", id = 5),
        )
        assertEquals(1L, FontFaceMatcher.choose(family, 400, false)?.id)
        assertEquals(2L, FontFaceMatcher.choose(family, 700, false)?.id)
        assertEquals(3L, FontFaceMatcher.choose(family, 800, false)?.id)
        assertEquals(5L, FontFaceMatcher.choose(family, 900, false)?.id)
    }

    @Test
    fun `同字重多名按规范名决胜而非落库行序`() {
        // 思源黑体 Normal(OS/2 350) 与 Regular(400) 都归一到 CSS 400，且 Normal 先入库；
        // 不能因为行序靠前就把「选 Regular」画成 Normal。同档有 Black/Heavy 两名时选 Black
        // （普惠体已覆盖）；思源只有 Heavy 就仍选 Heavy。
        val sourceHan = listOf(
            face("Bold", id = 1), face("ExtraLight", id = 2), face("Heavy", id = 3),
            face("Light", id = 4), face("Medium", id = 5), face("Normal", id = 6), face("Regular", id = 7),
        )
        assertEquals(7L, FontFaceMatcher.choose(sourceHan, 400, false)?.id)
        assertEquals(5L, FontFaceMatcher.choose(sourceHan, 500, false)?.id)
        assertEquals(1L, FontFaceMatcher.choose(sourceHan, 700, false)?.id)
        assertEquals(3L, FontFaceMatcher.choose(sourceHan, 900, false)?.id)
        assertTrue(SubfamilyMetric.canonicalRank("Regular") < SubfamilyMetric.canonicalRank("Normal"))
        assertTrue(SubfamilyMetric.canonicalRank("Black") < SubfamilyMetric.canonicalRank("Heavy"))
    }

    @Test
    fun `宽度变体不能占住 normal 槽`() {
        // 寒蝉端黑宋实测：Compact/Wide 面 OS/2 宽度=7，若它们占住 400/500 档，
        // Skia 以 FontWidth.NORMAL 匹配时会跳过，300/400/500/700 全回落到 Bold。
        val faces = listOf(
            face("Compact Regular", id = 1).copy(weightClass = 400, widthClass = 7),
            face("Regular", id = 2).copy(weightClass = 400, widthClass = 5),
            face("Compact Medium", id = 3).copy(weightClass = 500, widthClass = 7),
            face("Medium", id = 4).copy(weightClass = 500, widthClass = 5),
            face("Bold", id = 5).copy(weightClass = 700, widthClass = 5),
        )
        assertEquals(2L, FontFaceMatcher.choose(faces, 400, false)?.id)
        assertEquals(4L, FontFaceMatcher.choose(faces, 500, false)?.id)
        assertEquals(5L, FontFaceMatcher.choose(faces, 700, false)?.id)
        // 一族只有宽度变体时仍要选它，不能因为宽度不匹配就没有面可用。
        assertEquals(1L, FontFaceMatcher.choose(listOf(faces[0]), 400, false)?.id)
        assertEquals(7, SubfamilyMetric.widthClass("Wide Medium"))
    }

    @Test
    fun `italic 识别`() {
        assertTrue(SubfamilyMetric.italic("Italic"))
        assertTrue(SubfamilyMetric.italic("Oblique"))
        assertTrue(SubfamilyMetric.italic("Bold Italic"))
        assertFalse(SubfamilyMetric.italic("Regular"))
        assertFalse(SubfamilyMetric.italic(""))
    }

    // ---- FontFaceMatcher selection ----

    @Test
    fun `存在真实Bold时 font-weight bold 选中它`() {
        val family = listOf(face("Regular", id = 1), face("Bold", id = 2))
        assertEquals(2L, FontFaceMatcher.choose(family, 700, false)?.id)
        assertEquals(1L, FontFaceMatcher.choose(family, 400, false)?.id)
    }

    @Test
    fun `缺失目标字重时回退最近字重`() {
        // only Regular (400): a 700 request falls back to Regular
        val only = listOf(face("Regular", id = 1))
        assertEquals(1L, FontFaceMatcher.choose(only, 700, false)?.id)
        // Regular + Medium: 700 request picks Medium (500, nearest)
        val withMedium = listOf(face("Regular", id = 1), face("Medium", id = 2))
        assertEquals(2L, FontFaceMatcher.choose(withMedium, 700, false)?.id)
    }

    @Test
    fun `斜体优先于字重完全匹配`() {
        // Request bold-italic: a Bold Italic face is chosen even against a plain Bold closer in weight.
        val faces = listOf(face("Bold", id = 1), face("Bold Italic", id = 2))
        assertEquals(2L, FontFaceMatcher.choose(faces, 700, true)?.id)
        // No italic face exists: falls back to a non-italic face for an italic request.
        val noItalic = listOf(face("Regular", id = 1), face("Bold", id = 2))
        assertEquals(2L, FontFaceMatcher.choose(noItalic, 700, true)?.id)
    }

    @Test
    fun `空家族返回null`() {
        assertNull(FontFaceMatcher.choose(emptyList(), 400, false))
    }
}