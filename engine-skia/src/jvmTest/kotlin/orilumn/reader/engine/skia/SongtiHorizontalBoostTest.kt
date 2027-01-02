package orilumn.reader.engine.skia

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Typeface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** 宋体横画增强：族名识别、幅度默认态，以及“只加厚横画、不加宽字形”的像素契约。 */
class SongtiHorizontalBoostTest {

    @Before
    fun setUp() {
        SkiaRenderConfig.setTextCoverageLut(false)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(0f)
    }

    @After
    fun tearDown() {
        SkiaRenderConfig.setTextCoverageLut(true)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(0f)
    }

    @Test
    fun `songti family recognition covers common families only`() {
        for (name in listOf(
            "Songti SC", "Songti TC", "STSong", "SimSun", "NSimSun", "宋体-简", "思源宋体",
            "Source Han Serif SC", "Noto Serif CJK SC", "Noto Serif SC",
        )) {
            assertTrue("应识别为宋体类：$name", SongtiHorizontalBoost.isSongtiFamily(name))
        }
        for (name in listOf(
            "Noto Sans CJK SC", "Source Han Sans SC", "PingFang SC", "Heiti SC", "SimHei",
            "Arial", "Times New Roman", "Hiragino Sans", "FangSong", "FangSong_GB2312",
            "STFangsong", "仿宋", "仿宋_GB2312", "华文仿宋", "FZFS", null, "",
        )) {
            assertFalse("不应识别为宋体类：$name", SongtiHorizontalBoost.isSongtiFamily(name))
        }
    }

    @Test
    fun `localized family names are inspected before deciding songti`() {
        assertTrue(
            "默认英文族名不命中、中文族名命中也要识别（屏显臻宋）",
            SongtiHorizontalBoost.isSongtiFamilyNames(listOf("Clear Han Serif", "屏显臻宋")),
        )
        assertTrue(SongtiHorizontalBoost.isSongtiFamilyNames(listOf("????", "屏显臻宋")))
        assertFalse(
            "任一本地化族名是仿宋即排除",
            SongtiHorizontalBoost.isSongtiFamilyNames(listOf("Some Song", "Fake", "仿宋")),
        )
        assertFalse(SongtiHorizontalBoost.isSongtiFamilyNames(listOf("Clear Han Serif", "????")))
    }

    @Test
    fun `songti strength defaults off and dilation follows font family and strength`() {
        val songti = findSongtiTypeface()
        assumeTrue("宿主没有宋体类测试字体，跳过像素用例", songti != null)
        val f = Font(songti!!, 50f)
        try {
            assertEquals("默认幅度为 0", 0f, SkiaRenderConfig.songtiHorizontalEmboldenStrength, 0f)
            assertEquals(0f, SongtiHorizontalBoost.verticalDilationPx(f), 0f)
            SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(1f)
            val base = SongtiHorizontalBoost.verticalDilationPx(f)
            assertTrue("宋体字体拉满幅度后应产生纵向扩边", base > 0f)
            SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(0.5f)
            assertEquals("幅度应等比缩小纵向扩边", base * 0.5f, SongtiHorizontalBoost.verticalDilationPx(f), 1e-4f)
            SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(2f)
            assertEquals("上限 2 对应原 200%", base * 2f, SongtiHorizontalBoost.verticalDilationPx(f), 1e-4f)
            SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(0f)
            assertEquals("幅度 0 表示不增强", 0f, SongtiHorizontalBoost.verticalDilationPx(f), 0f)
        } finally {
            f.close()
        }
    }

    @Test
    fun `vertical dilation thickens horizontal stroke without widening it`() {
        val songti = findSongtiTypeface()
        assumeTrue("宿主没有含测试汉字的宋体字体，跳过像素用例", songti != null)
        val off = renderGlyph(songti!!, "一", strength = 0f)
        val on = renderGlyph(songti, "一", strength = 1f)
        val boxOff = inkBox(off)
        val boxOn = inkBox(on)
        assertTrue("对照组必须有墨", boxOff.width > 0 && boxOff.height > 0)
        assertEquals("纵向扩边不得加宽横画", boxOff.width, boxOn.width)
        assertTrue(
            "纵向扩边不得压薄横画（off=${boxOff.height} on=${boxOn.height}）",
            boxOn.height >= boxOff.height,
        )
        assertTrue("横画总墨量必须上升（off=${inkSum(off)} on=${inkSum(on)}）", inkSum(on) > inkSum(off))
    }

    @Test
    fun `strength changes pixels continuously and only along y`() {
        val songti = findSongtiTypeface()
        assumeTrue("宿主没有含测试汉字的宋体字体，跳过像素用例", songti != null)
        val off = renderGlyph(songti!!, "一", strength = 0f)
        val low = renderGlyph(songti, "一", strength = 0.2f)
        val mid = renderGlyph(songti, "一", strength = 0.6f)
        val high = renderGlyph(songti, "一", strength = 1.0f)
        val inkOff = inkSum(off)
        val inkLow = inkSum(low)
        val inkMid = inkSum(mid)
        val inkHigh = inkSum(high)
        assertTrue("低幅度也必须比关闭更厚（off=$inkOff low=$inkLow）", inkLow > inkOff)
        assertTrue("幅度 20%→60% 必须真的改变像素（low=$inkLow mid=$inkMid）", inkMid > inkLow)
        assertTrue("幅度 60%→100% 必须真的改变像素（mid=$inkMid high=$inkHigh）", inkHigh > inkMid)
        val boxOff = inkBox(off)
        val boxLow = inkBox(low)
        val boxHigh = inkBox(high)
        assertEquals("增强不得改变字宽（low）", boxOff.width, boxLow.width)
        assertEquals("增强不得改变字宽（high）", boxOff.width, boxHigh.width)
    }

    @Test
    fun `strength 1_2 through 2 still changes pixels`() {
        val songti = findSongtiTypeface()
        assumeTrue("宿主没有含测试汉字的宋体字体，跳过像素用例", songti != null)
        val inks = listOf(1.2f, 1.4f, 1.6f, 1.8f, 2.0f).map { s ->
            s to inkSum(renderGlyph(songti!!, "一", strength = s))
        }
        for (i in 1 until inks.size) {
            assertTrue(
                "幅度 ${inks[i - 1].first}→${inks[i].first} 必须真的改变像素（${inks[i - 1].second}→${inks[i].second}）",
                inks[i].second > inks[i - 1].second,
            )
        }
    }

    @Test
    fun `non songti font is untouched by the strength`() {
        val latin = findLatinTypeface()
        assumeTrue("宿主没有拉丁测试字体，跳过", latin != null)
        val off = renderGlyph(latin!!, "H", strength = 0f)
        val on = renderGlyph(latin, "H", strength = 1f)
        val po = requireNotNull(off.peekPixels())
        val pn = requireNotNull(on.peekPixels())
        var diff = 0
        for (y in 0 until off.height) for (x in 0 until off.width) {
            if (po.getColor(x, y) != pn.getColor(x, y)) diff++
        }
        assertEquals("非宋体字体不得被横画增强改动", 0, diff)
    }

    private fun renderGlyph(tf: Typeface, text: String, strength: Float): Bitmap {
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(strength)
        val bmp = Bitmap()
        bmp.allocN32Pixels(180, 120, true)
        val canvas = Canvas(bmp)
        canvas.clear(Color.WHITE)
        val font = Font(tf, 60f)
        try {
            val paint = Paint().apply { color = 0xFF000000.toInt(); isAntiAlias = true }
            TextCoverageLut.draw(canvas, Rect.makeLTRB(0f, 0f, 180f, 120f), 0xFF000000.toInt(), font) { alphaScale ->
                paint.color = TextCoverageLut.scaleAlpha(0xFF000000.toInt(), alphaScale)
                canvas.drawString(text, 40f, 80f, font, paint)
            }
        } finally {
            font.close()
        }
        return bmp
    }

    private data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left + 1
        val height: Int get() = bottom - top + 1
    }

    private fun inkBox(bmp: Bitmap): Box {
        val px = requireNotNull(bmp.peekPixels())
        var l = Int.MAX_VALUE; var t = Int.MAX_VALUE; var r = -1; var b = -1
        for (y in 0 until bmp.height) for (x in 0 until bmp.width) {
            val c = px.getColor(x, y)
            val lum = ((c shr 16 and 0xFF) + (c shr 8 and 0xFF) + (c and 0xFF)) / 3
            if (lum < 240) { if (x < l) l = x; if (x > r) r = x; if (y < t) t = y; if (y > b) b = y }
        }
        return if (r < 0) Box(0, 0, -1, -1) else Box(l, t, r, b)
    }

    private fun inkSum(bmp: Bitmap): Long {
        val px = requireNotNull(bmp.peekPixels())
        var ink = 0L
        for (y in 0 until bmp.height) for (x in 0 until bmp.width) {
            val c = px.getColor(x, y)
            val lum = ((c shr 16 and 0xFF) + (c shr 8 and 0xFF) + (c and 0xFF)) / 3
            ink += 255 - lum
        }
        return ink
    }

    private fun findSongtiTypeface(): Typeface? {
        for (mgr in SkiaFontPool.managers()) {
            val n = runCatching { mgr.familiesCount }.getOrDefault(0)
            for (i in 0 until n) {
                val family = runCatching { mgr.getFamilyName(i) }.getOrNull() ?: continue
                if (!SongtiHorizontalBoost.isSongtiFamily(family)) continue
                val tf = runCatching { mgr.matchFamilyStyle(family, FontStyle.NORMAL) }.getOrNull() ?: continue
                val probe = Font(tf, 24f)
                if (probe.getUTF32Glyph('一'.code) != 0.toShort()) {
                    probe.close()
                    return tf
                }
                probe.close()
            }
        }
        return null
    }

    private fun findLatinTypeface(): Typeface? {
        for (mgr in SkiaFontPool.managers()) {
            val n = runCatching { mgr.familiesCount }.getOrDefault(0)
            for (i in 0 until n) {
                val family = runCatching { mgr.getFamilyName(i) }.getOrNull() ?: continue
                if (family == "Last Resort" || SongtiHorizontalBoost.isSongtiFamily(family)) continue
                val tf = runCatching { mgr.matchFamilyStyle(family, FontStyle.NORMAL) }.getOrNull() ?: continue
                val probe = Font(tf, 24f)
                if (probe.getUTF32Glyph('H'.code) != 0.toShort()) {
                    probe.close()
                    return tf
                }
                probe.close()
            }
        }
        return null
    }
}
