package orilumn.reader.engine.skia

import orilumn.reader.engine.css.ColorRun
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.layout.ListMarkers
import orilumn.reader.engine.laying.RubyRun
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.abs

/**
 * 覆盖率 LUT 的像素契约：不透明字形的边缘覆盖率按曲线抬高、彩色保色相、半透明不碰；
 * 并锁住正文 / 连字符 / 列表 marker / 注音四条落墨路径真的接进了 LUT（接线断了会全绿假象）。
 */
class TextCoverageLutTest {

    @Before
    fun setUp() {
        TextCoverageLut.enabled = true
        SkiaRenderConfig.setTextCoverageLut(true)
        SkiaRenderConfig.setSongtiHorizontalEmbolden(false)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(1f)
    }

    @After
    fun tearDown() {
        TextCoverageLut.enabled = true
        SkiaRenderConfig.setTextCoverageLut(true)
        SkiaRenderConfig.setSongtiHorizontalEmbolden(false)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(1f)
    }

    private fun font(size: Float = 40f): Font = Font(latinTypeface(), size)

    private val latinTypefaceCache: Typeface by lazy {
        for (mgr in SkiaFontPool.managers()) {
            val n = runCatching { mgr.familiesCount }.getOrDefault(0)
            for (i in 0 until n) {
                val family = runCatching { mgr.getFamilyName(i) }.getOrNull() ?: continue
                if (family == "Last Resort") continue
                val tf = runCatching { mgr.matchFamilyStyle(family, FontStyle.NORMAL) }.getOrNull() ?: continue
                val probe = Font(tf, 24f)
                if (probe.getUTF32Glyph('H'.code) != 0.toShort() && probe.getUTF32Glyph('a'.code) != 0.toShort()) {
                    probe.close()
                    return@lazy tf
                }
                probe.close()
            }
        }
        error("宿主找不到含拉丁字形的系统字体")
    }

    private fun latinTypeface(): Typeface = latinTypefaceCache

    private fun renderDirect(
        ink: Int,
        lut: Boolean,
        bg: Int = Color.WHITE,
        width: Int = 420,
        height: Int = 120,
        text: String = "Hamburgefonstiv 0123",
    ): Bitmap {
        TextCoverageLut.enabled = lut
        val bmp = Bitmap()
        bmp.allocN32Pixels(width, height, true)
        val canvas = Canvas(bmp)
        canvas.clear(bg)
        val paint = Paint().apply { color = ink; isAntiAlias = true }
        val f = font()
        TextCoverageLut.draw(canvas, Rect.makeLTRB(0f, 0f, width.toFloat(), height.toFloat()), ink) { _ ->
            canvas.drawString(text, 8f, 80f, f, paint)
        }
        return bmp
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

    private fun inkSumRegion(bmp: Bitmap, xLo: Int, xHi: Int, yLo: Int, yHi: Int): Long {
        val px = requireNotNull(bmp.peekPixels())
        var ink = 0L
        for (y in yLo.coerceAtLeast(0) until yHi.coerceAtMost(bmp.height)) {
            for (x in xLo.coerceAtLeast(0) until xHi.coerceAtMost(bmp.width)) {
                val c = px.getColor(x, y)
                val lum = ((c shr 16 and 0xFF) + (c shr 8 and 0xFF) + (c and 0xFF)) / 3
                ink += 255 - lum
            }
        }
        return ink
    }

    @Test
    fun `opaque coverage rises while colored ink keeps its hue`() {
        val blackOff = renderDirect(0xFF000000.toInt(), lut = false)
        val blackOn = renderDirect(0xFF000000.toInt(), lut = true)
        val inkOff = inkSum(blackOff)
        val inkOn = inkSum(blackOn)
        assertTrue("对照组必须有墨", inkOff > 0)
        assertTrue("不透明黑色字形总墨量必须上升（off=$inkOff on=$inkOn）", inkOn > inkOff)

        val redOff = renderDirect(0xFFFF0000.toInt(), lut = false)
        val redOn = renderDirect(0xFFFF0000.toInt(), lut = true)
        assertTrue("红色字形总墨量也必须上升", inkSum(redOn) > inkSum(redOff))
        // 白底上的纯红：覆盖率变化只改变与白的混合比例，R 恒 255 且 G == B。
        val px = requireNotNull(redOn.peekPixels())
        for (y in 0 until redOn.height) for (x in 0 until redOn.width) {
            val c = px.getColor(x, y)
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            assertEquals("彩色墨迹的色相不得被 alpha 表带偏 (x=$x,y=$y)", 255, r)
            assertEquals("彩色墨迹的色相不得被 alpha 表带偏 (x=$x,y=$y)", g, b)
        }
    }

    @Test
    fun `translucent ink is untouched`() {
        val off = renderDirect(0x80000000.toInt(), lut = false)
        val on = renderDirect(0x80000000.toInt(), lut = true)
        val po = requireNotNull(off.peekPixels())
        val pn = requireNotNull(on.peekPixels())
        var diff = 0
        for (y in 0 until off.height) for (x in 0 until off.width) {
            if (po.getColor(x, y) != pn.getColor(x, y)) diff++
        }
        assertEquals("半透明墨色的图层 alpha = 墨色 alpha × 覆盖率，不得套覆盖表", 0, diff)
    }

    @Test
    fun `alpha table matches formula on transparent target`() {
        val off = renderDirect(0xFF000000.toInt(), lut = false, bg = 0x00000000, text = "Hamburgefonstiv")
        val on = renderDirect(0xFF000000.toInt(), lut = true, bg = 0x00000000, text = "Hamburgefonstiv")
        val po = requireNotNull(off.peekPixels())
        val pn = requireNotNull(on.peekPixels())
        var changed = 0
        for (y in 0 until off.height) for (x in 0 until off.width) {
            val a0 = (po.getColor(x, y) ushr 24) and 0xFF
            val a1 = (pn.getColor(x, y) ushr 24) and 0xFF
            val expected = (a0 + TextCoverageLut.CONTRAST * a0 * (255 - a0) / 255.0 + 0.5).toInt().coerceIn(0, 255)
            assertTrue("alpha 查表不符：a0=$a0 a1=$a1 expected=$expected", abs(a1 - expected) <= 1)
            if (a0 != a1) changed++
        }
        assertTrue("必须真的改到边缘覆盖率像素（changed=$changed）", changed > 100)
    }

    private fun drawLines(lines: List<DrawLine>, lut: Boolean, width: Int = 420, height: Int = 140): Bitmap {
        TextCoverageLut.enabled = lut
        val bmp = Bitmap()
        bmp.allocN32Pixels(width, height, true)
        val canvas = Canvas(bmp)
        canvas.clear(Color.WHITE)
        LineWindowDrawer().drawLines(canvas, 60f, lines, null)
        return bmp
    }

    private fun baseLine(text: String, range: IntRange = text.indices, yTop: Int = 0, yBottom: Int = 100): DrawLine =
        DrawLine(
            text = text, range = range, yTop = yTop, yBottom = yBottom,
            alignment = TextAlign.LEFT, fontSizePx = 40f, lineHeightRatio = 2f,
            tag = "p", families = emptyList(), weight = 400, italic = false, monospace = false,
            letterSpacingEm = 0f, lineWidthPx = 280,
        )

    @Test
    fun `body glyphs go through the coverage LUT`() {
        val line = baseLine("Hamburgefonstiv 0123")
        val off = drawLines(listOf(line), lut = false)
        val on = drawLines(listOf(line), lut = true)
        assertTrue("正文总墨量必须上升（off=${inkSum(off)} on=${inkSum(on)}）", inkSum(on) > inkSum(off))
    }

    @Test
    fun `hyphen goes through the coverage LUT`() {
        val text = "hyphenation"
        val range = 0 until 1
        val line = baseLine(text, range).copy(hyphenAtEnd = true, lineWidthPx = 400)
        val aligner = LineAligner()
        val placement = aligner.align(
            text, range, 40f, 400f, 0f, "p", emptyList(), 400, false, false, hyphenAtEnd = true,
        )
        val hyX = 60f + aligner.hyphenXOf(placement)
        val w = placement.hyphenWidth
        assertTrue("测试行必须预留连字符并落位（hyX=$hyX w=$w）", w > 0f && hyX.isFinite())
        val off = drawLines(listOf(line), lut = false, width = 520)
        val on = drawLines(listOf(line), lut = true, width = 520)
        val lo = hyX.toInt() - 1
        val hi = (hyX + w).toInt() + 2
        val inkOff = inkSumRegion(off, lo, hi, 0, 140)
        val inkOn = inkSumRegion(on, lo, hi, 0, 140)
        assertTrue("连字符区必须有墨（off=$inkOff）", inkOff > 0)
        assertTrue("连字符的墨迹必须走覆盖率 LUT（off=$inkOff on=$inkOn）", inkOn > inkOff)
    }

    @Test
    fun `list marker text goes through the coverage LUT`() {
        val mk = ListMarkers.ListMarker(ListMarkers.Kind.DECIMAL, "1", ListMarkers.Position.OUTSIDE, 1, 1)
        // 空正文只留 marker：隔离 marker 的 ParagraphBuilder 路径。
        val line = baseLine("", IntRange(0, -1)).copy(listMarker = mk, lineWidthPx = 200)
        val off = drawLines(listOf(line), lut = false)
        val on = drawLines(listOf(line), lut = true)
        val inkOff = inkSum(off)
        val inkOn = inkSum(on)
        assertTrue("marker 单独必须有墨（off=$inkOff）", inkOff > 0)
        assertTrue("marker 字形必须走覆盖率 LUT（off=$inkOff on=$inkOn）", inkOn > inkOff)
    }

    @Test
    fun `config switch bypasses coverage LUT even when debug switch is on`() {
        val baselineOff = renderDirect(0xFF000000.toInt(), lut = false)
        val ref = inkSum(baselineOff)
        SkiaRenderConfig.setTextCoverageLut(false)
        TextCoverageLut.enabled = true
        val bmp = Bitmap()
        bmp.allocN32Pixels(baselineOff.width, baselineOff.height, true)
        val canvas = Canvas(bmp)
        canvas.clear(Color.WHITE)
        val paint = Paint().apply { color = 0xFF000000.toInt(); isAntiAlias = true }
        TextCoverageLut.draw(canvas, Rect.makeLTRB(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat()), 0xFF000000.toInt()) { _ ->
            canvas.drawString("Hamburgefonstiv 0123", 8f, 80f, font(), paint)
        }
        assertEquals("设置关掉 LUT 后像素必须回到未增强基线", ref, inkSum(bmp))
    }

    @Test
    fun `ruby goes through the coverage LUT`() {
        // 基字用透明色隐藏，只留注音落墨，隔离 drawRuby 的 ParagraphBuilder 路径。
        val line = baseLine("a").copy(
            colorRuns = listOf(ColorRun(0, 1, 0x00000000)),
            rubyRuns = listOf(RubyRun(0, 1, "ruby", 20f)),
        )
        val off = drawLines(listOf(line), lut = false)
        val on = drawLines(listOf(line), lut = true)
        val inkOff = inkSum(off)
        val inkOn = inkSum(on)
        assertTrue("注音单独必须有墨（off=$inkOff）", inkOff > 0)
        assertTrue("注音字形必须走覆盖率 LUT（off=$inkOff on=$inkOn）", inkOn > inkOff)
    }
}
