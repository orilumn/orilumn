package orilumn.reader.engine.skia

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 进程级渲染配置锁：文字覆盖率 LUT 开关的值变化推进渲染代次（缓存失效依赖它），
 * 重复写同一值不推进；逐字样式缓存键必须带代次。
 */
class SkiaRenderConfigTest {

    @Before
    fun resetBefore() {
        SkiaRenderConfig.setTextCoverageLut(true)
        SkiaRenderConfig.setSongtiHorizontalEmbolden(false)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(1f)
    }

    @After
    fun resetAfter() {
        SkiaRenderConfig.setTextCoverageLut(true)
        SkiaRenderConfig.setSongtiHorizontalEmbolden(false)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(1f)
    }

    @Test
    fun `generation only advances on real value change`() {
        assertTrue("默认开启", SkiaRenderConfig.textCoverageLut)
        val g0 = SkiaRenderConfig.generation
        SkiaRenderConfig.setTextCoverageLut(true)
        assertEquals("重复写同一值不应推进代次", g0, SkiaRenderConfig.generation)
        SkiaRenderConfig.setTextCoverageLut(false)
        assertEquals(g0 + 1, SkiaRenderConfig.generation)
        assertFalse(SkiaRenderConfig.textCoverageLut)
        SkiaRenderConfig.setTextCoverageLut(false)
        assertEquals("再次写 false 不推进", g0 + 1, SkiaRenderConfig.generation)
        SkiaRenderConfig.setTextCoverageLut(true)
        assertEquals(g0 + 2, SkiaRenderConfig.generation)
        assertTrue(SkiaRenderConfig.textCoverageLut)
    }

    @Test
    fun `songti horizontal embolden defaults off and advances generation`() {
        assertFalse("宋体横画增强默认关闭", SkiaRenderConfig.songtiHorizontalEmboldenEnabled)
        val g0 = SkiaRenderConfig.generation
        SkiaRenderConfig.setSongtiHorizontalEmbolden(false)
        assertEquals("重复写 false 不推进", g0, SkiaRenderConfig.generation)
        SkiaRenderConfig.setSongtiHorizontalEmbolden(true)
        assertEquals(g0 + 1, SkiaRenderConfig.generation)
        assertTrue(SkiaRenderConfig.songtiHorizontalEmboldenEnabled)
        SkiaRenderConfig.setSongtiHorizontalEmbolden(false)
        assertEquals(g0 + 2, SkiaRenderConfig.generation)
        assertFalse(SkiaRenderConfig.songtiHorizontalEmboldenEnabled)
    }

    @Test
    fun `songti strength defaults to 1 and advances generation on change`() {
        assertEquals(1f, SkiaRenderConfig.songtiHorizontalEmboldenStrength, 0f)
        val g0 = SkiaRenderConfig.generation
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(1f)
        assertEquals("重复写 1f 不推进", g0, SkiaRenderConfig.generation)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(1.5f)
        assertEquals(g0 + 1, SkiaRenderConfig.generation)
        assertEquals(1.5f, SkiaRenderConfig.songtiHorizontalEmboldenStrength, 0f)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(1.5f)
        assertEquals("重复写 1.5f 不推进", g0 + 1, SkiaRenderConfig.generation)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(0.5f)
        assertEquals(g0 + 2, SkiaRenderConfig.generation)
        assertEquals(0.5f, SkiaRenderConfig.songtiHorizontalEmboldenStrength, 0f)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(Float.NaN)
        assertEquals("非有限值按 0 处理", 0f, SkiaRenderConfig.songtiHorizontalEmboldenStrength, 0f)
    }

    @Test
    fun `glyph cache key changes with render generation`() {
        val painter = GlyphPainter()
        SkiaRenderConfig.setTextCoverageLut(true)
        val on = painter.cacheKey(listOf("Probe"), 400, false, 24f, 'A'.code)
        SkiaRenderConfig.setTextCoverageLut(false)
        val off = painter.cacheKey(listOf("Probe"), 400, false, 24f, 'A'.code)
        assertTrue("配置代次必须进逐字样式缓存键，否则切换开关后会复用旧字形", off != on)
        assertEquals("同代次下键应稳定", off, painter.cacheKey(listOf("Probe"), 400, false, 24f, 'A'.code))
    }
}
