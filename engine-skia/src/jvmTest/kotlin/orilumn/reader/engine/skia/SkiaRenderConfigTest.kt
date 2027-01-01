package orilumn.reader.engine.skia

import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.Typeface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 进程级渲染配置锁：TrueType 强制自动微调只作用于含 `glyf` 表的面，
 * 且开关切换后取面缓存必须失效、重新包出带/不带强制微调的 Font。
 */
class SkiaRenderConfigTest {

    @Before
    fun resetBefore() {
        SkiaRenderConfig.setForceAutoHint(false)
    }

    @After
    fun resetAfter() {
        SkiaRenderConfig.setForceAutoHint(false)
    }

    /** 在宿主已装字体里找一张含/不含 `glyf` 表的 Typeface（找不到返 null）。 */
    private fun findTypeface(needGlyf: Boolean): Typeface? {
        for (mgr in SkiaFontPool.managers()) {
            val n = runCatching { mgr.familiesCount }.getOrDefault(0)
            for (i in 0 until n) {
                val family = runCatching { mgr.getFamilyName(i) }.getOrNull() ?: continue
                if (family == "Last Resort") continue
                val tf = runCatching { mgr.matchFamilyStyle(family, FontStyle.NORMAL) }.getOrNull() ?: continue
                val hasGlyf = runCatching { tf.getTableSize("glyf") > 0 }.getOrDefault(false)
                if (hasGlyf == needGlyf) return tf
                runCatching { tf.close() }
            }
        }
        return null
    }

    @Test
    fun `generation only advances on real value change`() {
        val g0 = SkiaRenderConfig.generation
        SkiaRenderConfig.setForceAutoHint(false)
        assertEquals("重复写同一值不应推进代次", g0, SkiaRenderConfig.generation)
        SkiaRenderConfig.setForceAutoHint(true)
        assertEquals(g0 + 1, SkiaRenderConfig.generation)
        assertTrue(SkiaRenderConfig.forceAutoHint)
        SkiaRenderConfig.setForceAutoHint(true)
        assertEquals("再次写 true 不推进", g0 + 1, SkiaRenderConfig.generation)
        SkiaRenderConfig.setForceAutoHint(false)
        assertEquals(g0 + 2, SkiaRenderConfig.generation)
        assertFalse(SkiaRenderConfig.forceAutoHint)
    }

    @Test
    fun `synthFont forces auto hint only for glyf typefaces`() {
        val ttf = findTypeface(needGlyf = true)
        assertNotNull("宿主至少需要装一个 TrueType（含 glyf）字体才能验证本开关", ttf)

        val off = SkParagraphFactory.synthFont(ttf!!, 24f, 400, false)
        assertFalse("默认关闭时不得强制微调", off.isAutoHintingForced)

        SkiaRenderConfig.setForceAutoHint(true)
        val on = SkParagraphFactory.synthFont(ttf, 24f, 400, false)
        assertTrue("开启后 TrueType 面必须强制自动微调", on.isAutoHintingForced)

        // CFF/OTF 面（无 glyf 表）不受开关影响；宿主没有 CFF 字体时只验 TrueType 部分。
        findTypeface(needGlyf = false)?.let { cff ->
            val cffFont = SkParagraphFactory.synthFont(cff, 24f, 400, false)
            assertFalse("CFF/OTF 字体不得被强制微调", cffFont.isAutoHintingForced)
        }
    }

    @Test
    fun `fallback font follows render config`() {
        SkiaRenderConfig.setForceAutoHint(false)
        assertFalse(SkParagraphFactory.fallbackFont().isAutoHintingForced)
        SkiaRenderConfig.setForceAutoHint(true)
        val f = SkParagraphFactory.fallbackFont()
        val tf = f.typeface
        val expected = tf == null || runCatching { tf.getTableSize("glyf") > 0 }.getOrDefault(false)
        assertEquals(
            "无面回退 Font() 也要与 synthFont 同口径（仅 TrueType / 无面时强制微调）",
            expected,
            f.isAutoHintingForced,
        )
    }

    @Test
    fun `glyph cache key changes with render generation`() {
        val painter = GlyphPainter()
        SkiaRenderConfig.setForceAutoHint(false)
        val off = painter.cacheKey(listOf("Probe"), 400, false, 24f, 'A'.code)
        SkiaRenderConfig.setForceAutoHint(true)
        val on = painter.cacheKey(listOf("Probe"), 400, false, 24f, 'A'.code)
        assertTrue("配置代次必须进逐字样式缓存键，否则切换开关后会复用旧字形", off != on)
        assertEquals("同代次下键应稳定", on, painter.cacheKey(listOf("Probe"), 400, false, 24f, 'A'.code))
    }

    @Test
    fun `measurer drops cached font when render config changes`() {
        val ttf = findTypeface(needGlyf = true)
        assertNotNull("宿主至少需要装一个 TrueType（含 glyf）字体才能验证本开关", ttf)
        val family = ttf!!.familyName

        SkiaRenderConfig.setForceAutoHint(false)
        val m = SkiaRunMeasurer()
        val off = m.faceForCp('H'.code, null, listOf(family), 400, false, false, 24f)
        assertNotNull(off)
        assertEquals("应命中 TTF 面本身", ttf.uniqueId, off!!.typeface?.uniqueId)
        assertFalse(off.isAutoHintingForced)

        SkiaRenderConfig.setForceAutoHint(true)
        val on = m.faceForCp('H'.code, null, listOf(family), 400, false, false, 24f)
        assertNotNull(on)
        assertEquals(ttf.uniqueId, on!!.typeface?.uniqueId)
        assertTrue("开关切换后不得复用旧的未强制微调 Font", on.isAutoHintingForced)

        SkiaRenderConfig.setForceAutoHint(false)
        val offAgain = m.faceForCp('H'.code, null, listOf(family), 400, false, false, 24f)
        assertNotNull(offAgain)
        assertFalse("关回去也不得复用旧的强制微调 Font", offAgain!!.isAutoHintingForced)
    }
}
