package orilumn.reader.ui.reader

import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.engine.skia.LineWindowDrawer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** D-8 / 3.3：选区拖到页边自动翻页的纯几何（触发带 + 新页靠边字接力）。 */
class SelectionAutoFlipTest {

    private fun line(
        text: String,
        range: IntRange,
        yTop: Int,
        yBottom: Int = yTop + 40,
        charBase: Int,
        xLeft: Int = 0,
    ): DrawLine = DrawLine(
        text = text,
        range = range,
        yTop = yTop,
        yBottom = yBottom,
        alignment = TextAlign.LEFT,
        fontSizePx = 18f,
        lineHeightRatio = 1.5f,
        tag = null,
        families = emptyList(),
        weight = 400,
        italic = false,
        monospace = false,
        letterSpacingEm = 0f,
        lineWidthPx = 300,
        charBase = charBase,
        xLeft = xLeft,
    )

    private fun zone(
        firstLeft: Float = 100f,
        firstRight: Float = 118f,
        lastLeft: Float = 882f,
        lastRight: Float = 900f,
        firstBottom: Float = 140f,
        lastTop: Float = 660f,
        cornerPx: Float = 40f,
        firstNextTop: Float? = null,
        lastPrevBottom: Float? = null,
    ): SelectionFlipZone = selectionFlipZone(
        firstGlyphLeft = firstLeft,
        firstGlyphRight = firstRight,
        lastGlyphLeft = lastLeft,
        lastGlyphRight = lastRight,
        firstGlyphBottom = firstBottom,
        lastGlyphTop = lastTop,
        cornerPx = cornerPx,
        moveEpsPx = 1f,
        firstNextTopPx = firstNextTop,
        lastPrevBottomPx = lastPrevBottom,
    )

    private fun side(
        z: SelectionFlipZone,
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        approach: SelectionFlipApproach = SelectionFlipApproach(),
    ): Int = approach.update(z, x, y, dx, dy).direction(z.moveEpsPx)

    @Test
    fun `trigger sticks to the first and last glyph not the page margin`() {
        // 首字 100..118、末字 882..900：左触发边界 118（首字左边 + 一个字宽），右边界 882。
        val z = zone()
        assertEquals(-1, side(z,118f, 140f, -4f, 0f))
        assertEquals(0, side(z,119f, 140f, -4f, 0f))
        assertEquals(-1, side(z,118f, 180f, -4f, 0f))
        assertEquals(0, side(z,118f, 181f, -4f, 0f))
        assertEquals(0, side(z,881f, 660f, 4f, 0f))
        assertEquals(1, side(z,882f, 660f, 4f, 0f))
        assertEquals(1, side(z,882f, 620f, 4f, 0f))
        assertEquals(0, side(z,882f, 619f, 4f, 0f))
    }

    @Test
    fun `short last line triggers at its own last glyph`() {
        // 末行只有几个字：末字右缘 218，触发边界 200 —— 不用拖到版心右缘 900。
        val z = zone(lastLeft = 200f, lastRight = 218f)
        assertEquals(0, side(z,199f, 660f, 4f, 0f))
        assertEquals(1, side(z,200f, 660f, 4f, 0f))
        assertEquals(1, side(z,900f, 660f, 4f, 0f))
    }

    @Test
    fun `indented first line triggers at its own first glyph`() {
        val z = zone(firstLeft = 200f, firstRight = 218f)
        assertEquals(0, side(z,219f, 140f, -4f, 0f))
        assertEquals(-1, side(z,218f, 140f, -4f, 0f))
    }

    @Test
    fun `one char tolerance uses the real glyph width`() {
        val z = zone(firstLeft = 100f, firstRight = 140f)
        assertEquals(140f, z.left)
        assertEquals(-1, side(z,140f, 140f, -4f, 0f))
        assertEquals(0, side(z,141f, 140f, -4f, 0f))
    }

    @Test
    fun `re-arming needs the finger back between the two glyph edges`() {
        val z = zone()
        assertEquals(false, z.hasLeftBand(118f, 6f))
        assertEquals(false, z.hasLeftBand(124f, 6f))
        assertEquals(true, z.hasLeftBand(125f, 6f))
        assertEquals(true, z.hasLeftBand(875f, 6f))
        assertEquals(false, z.hasLeftBand(882f, 6f))
    }

    @Test
    fun `only the glyph corners with an outward move flip`() {
        val z = zone()
        // 左右靠边但不是首末字所在行：整条竖带不再能翻。
        assertEquals(0, side(z,10f, 400f, -4f, 0f))
        assertEquals(0, side(z,990f, 400f, 4f, 0f))
        // 到了角上但方向相反 / 停住：都不算「想跨页」。
        assertEquals(0, side(z,10f, 140f, 4f, 0f))
        assertEquals(0, side(z,10f, 140f, 0f, 4f))
        assertEquals(0, side(z,990f, 660f, -4f, 0f))
        assertEquals(0, side(z,990f, 660f, 0f, -4f))
        assertEquals(0, side(z,10f, 140f, -0.5f, 0f))
        // 左上朝左 / 朝上，右下朝右 / 朝下：才成立。
        assertEquals(-1, side(z,10f, 140f, -2f, 0f))
        assertEquals(-1, side(z,10f, 140f, 0f, -2f))
        assertEquals(1, side(z,990f, 660f, 2f, 0f))
        assertEquals(1, side(z,990f, 660f, 0f, 2f))
    }

    @Test
    fun `approach stays latched while the finger rests in the corner`() {
        val z = zone()
        // 朝左上攒够趋势后，手指停在角上（最后一帧位移 0）不能把翻页取消掉。
        var a = SelectionFlipApproach().update(z, 10f, 140f, -4f, 0f)
        assertEquals(-1, a.direction(z.moveEpsPx))
        a = a.update(z, 10f, 140f, 0f, 0f)
        assertEquals(-1, a.direction(z.moveEpsPx))
        // 微幅回正只是扣减，不该一下撤销。
        a = a.update(z, 10f, 140f, 0.5f, 0f)
        assertEquals(-1, a.direction(z.moveEpsPx))
        // 离开角点才清零，下次重新攒。
        a = a.update(z, 500f, 400f, 0f, 0f)
        assertEquals(0, a.direction(z.moveEpsPx))
        assertEquals(0, SelectionFlipApproach().update(z, 10f, 140f, 4f, 0f).direction(z.moveEpsPx))
    }

    @Test
    fun `short page splits at the middle so a y cannot trigger both sides`() {
        val z = zone(firstBottom = 140f, lastTop = 160f, cornerPx = 40f)
        assertEquals(-1, side(z,10f, 140f, -4f, 0f))
        assertEquals(0, side(z,10f, 151f, -4f, 0f))
        assertEquals(1, side(z,990f, 160f, 4f, 0f))
        assertEquals(0, side(z,990f, 149f, 4f, 0f))
    }

    @Test
    fun `corner tolerance stops at the neighbouring line midpoint`() {
        // 行高只有 20 而角容差给到 60：倒数第二行不能被误当成末字右下角。
        val z = zone(
            firstBottom = 100f, lastTop = 600f, cornerPx = 60f,
            firstNextTop = 120f, lastPrevBottom = 580f,
        )
        assertEquals(110f, z.top)
        assertEquals(590f, z.bottom)
        assertEquals(-1, side(z,10f, 110f, -4f, 0f))
        assertEquals(0, side(z,10f, 111f, -4f, 0f))
        assertEquals(0, side(z,990f, 589f, 4f, 0f))
        assertEquals(1, side(z,990f, 590f, 4f, 0f))
    }

    @Test
    fun `flip zone anchors to the selected line not the page last line`() {
        val lines = listOf(
            line("0123456789", 0..9, yTop = 0, yBottom = 40, charBase = 0),
            line("0123456789", 0..9, yTop = 40, yBottom = 80, charBase = 10),
            line("01234", 0..4, yTop = 80, yBottom = 120, charBase = 20),
        )
        val drawer = LineWindowDrawer()
        // 选区在第二行 14..17；触发边界要看这一行的首末字，不是选区自身首末字。
        val first = drawer.decorLineRects(lines, 0, 10..10).first()
        val last = drawer.decorLineRects(lines, 0, 19..19).last()
        val selectedEnd = drawer.decorLineRects(lines, 0, 16..16).last()
        val z = selectionFlipZoneFromDecor(
            first = first,
            last = last,
            lines = lines,
            contentLeft = 0f,
            shift = 0,
            cornerPx = 40f,
            moveEpsPx = 1f,
        )
        // 右边界在本行真正的末字处，远在选区末字右侧；在选区里往右拖不该触发。
        assertTrue(z.right > selectedEnd.rect.right)
        assertEquals(0, side(z, selectedEnd.rect.right, 80f, 4f, 0f))
        assertEquals(0, side(z, z.right - 1f, 80f, 4f, 0f))
        assertEquals(1, side(z, z.right, 80f, 4f, 0f))
        assertEquals(0, side(z, z.right, 39f, 4f, 0f))
    }

    private fun backZone(
        widthPx: Float = 1000f,
        contentLeftPx: Float = 100f,
        contentRightPx: Float = 900f,
        pastTextPx: Float = 16f,
        edgePx: Float = 24f,
    ): SelectionFlipZone = selectionFlipBackZone(
        widthPx, contentLeftPx, contentRightPx, pastTextPx, edgePx,
    )

    @Test
    fun `flip back only needs the page edge on the side facing the original page`() {
        val b = backZone()
        // 回翻恢复成原来的条件：整条竖带都算，y 不限、也不用朝外走。
        assertEquals(-1, side(b, 84f, 400f, 0f, 0f))
        assertEquals(-1, side(b, 10f, 140f, 0f, 0f))
        assertEquals(1, side(b, 916f, 400f, 0f, 0f))
        assertEquals(1, side(b, 990f, 660f, 0f, 0f))
        // 还没到页边就不能翻。
        assertEquals(0, side(b, 85f, 400f, -8f, 0f))
        assertEquals(0, side(b, 915f, 400f, 8f, 0f))
    }

    @Test
    fun `flip back edge falls back to the screen edge with zero margins`() {
        val b = backZone(contentLeftPx = 0f, contentRightPx = 1000f)
        assertEquals(24f, b.left)
        assertEquals(976f, b.right)
        assertEquals(-1, side(b, 12f, 400f, 0f, 0f))
        assertEquals(1, side(b, 988f, 400f, 0f, 0f))
        assertEquals(0, side(b, 25f, 400f, 0f, 0f))
    }

    @Test
    fun `only the reverse side uses the relaxed edge band`() {
        val strict = zone()
        val back = backZone()
        // 本次手势还没翻过：两侧都按贴字位区，防误触。
        assertEquals(strict, selectionFlipZoneFor(strict, back, 0, 10f, 400f))
        assertEquals(strict, selectionFlipZoneFor(strict, back, 0, 990f, 660f))
        // 刚翻到下一页（lastSide=1）：向左回翻那一侧用宽松带，向右仍是贴字位区。
        assertEquals(back, selectionFlipZoneFor(strict, back, 1, 10f, 400f))
        assertEquals(strict, selectionFlipZoneFor(strict, back, 1, 990f, 400f))
        // 刚翻到上一页（lastSide=-1）：反过来。
        assertEquals(back, selectionFlipZoneFor(strict, back, -1, 990f, 400f))
        assertEquals(strict, selectionFlipZoneFor(strict, back, -1, 10f, 660f))
    }

    @Test
    fun `side offset picks first or last visible char of the nearest line`() {
        val lines = listOf(
            line("Hello", 0..4, yTop = 100, charBase = 10),
            line("world", 0..4, yTop = 200, charBase = 20),
        )
        // 手指在页边距里（y 比首行还高）也吸附到最近的首行。
        assertEquals(10, selectionSideOffset(lines, shift = 0, yPx = 50f, direction = -1))
        assertEquals(14, selectionSideOffset(lines, shift = 0, yPx = 50f, direction = 1))
        // 落在两行之间时取距离更近的第二行。
        assertEquals(20, selectionSideOffset(lines, shift = 0, yPx = 190f, direction = -1))
        assertEquals(24, selectionSideOffset(lines, shift = 0, yPx = 190f, direction = 1))
        // shift 是章节绝对 Y → 屏幕 Y 的平移，必须参与最近行判定。
        assertEquals(10, selectionSideOffset(lines, shift = 100, yPx = 50f, direction = -1))
        assertEquals(24, selectionSideOffset(lines, shift = 100, yPx = 150f, direction = 1))
    }

    @Test
    fun `side offset picks the outermost cell when a table row shares one y`() {
        // 表格一行三格并排：同一 y 上三条 DrawLine，右接续取最右一格、左接续取最左一格。
        // 只按 y 取第一条会永远退回第一格，跨页后选区反而向左缩。
        val cells = listOf(
            line("甲", 0..0, yTop = 100, charBase = 10, xLeft = 0),
            line("乙", 0..0, yTop = 100, charBase = 11, xLeft = 200),
            line("丙", 0..0, yTop = 100, charBase = 12, xLeft = 400),
        )
        assertEquals(10, selectionSideOffset(cells, shift = 0, yPx = 120f, direction = -1))
        assertEquals(12, selectionSideOffset(cells, shift = 0, yPx = 120f, direction = 1))
    }

    @Test
    fun `chapter boundary stops forward at end and backward at start`() {
        assertEquals(false, selectionAtChapterBoundary(0, 700, 2000, 1))
        assertEquals(true, selectionAtChapterBoundary(1300, 2000, 2000, 1))
        assertEquals(true, selectionAtChapterBoundary(0, 700, 2000, -1))
        assertEquals(false, selectionAtChapterBoundary(700, 1400, 2000, -1))
    }

    @Test
    fun `empty lines never produce an offset`() {
        assertNull(selectionSideOffset(emptyList(), 0, 100f, 1))
        val empty = line("", IntRange.EMPTY, yTop = 100, charBase = 5)
        assertNull(selectionSideOffset(listOf(empty), 0, 100f, 1))
    }

    // ---- 键盘视口里页面上下滚动的惯性 ----

    @Test
    fun `fling velocity is positive when the finger moved up`() {
        // 100ms 内手指从 y=500 移到 y=200（往上）⇒ 页面上滚，速度 +3000px/s。
        val v = pageFlingVelocityPxPerSec(listOf(0L to 500f, 100L to 200f))
        assertEquals(3000f, v, 0.5f)
    }

    @Test
    fun `fling velocity is negative when the finger moved down`() {
        val v = pageFlingVelocityPxPerSec(listOf(0L to 200f, 100L to 500f))
        assertEquals(-3000f, v, 0.5f)
    }

    @Test
    fun `fling velocity needs two samples with a real time span`() {
        assertEquals(0f, pageFlingVelocityPxPerSec(emptyList()), 0f)
        assertEquals(0f, pageFlingVelocityPxPerSec(listOf(120L to 400f)), 0f)
        // 时差为零（同一帧采到两次）不能除法爆炸。
        assertEquals(0f, pageFlingVelocityPxPerSec(listOf(120L to 400f, 120L to 200f)), 0f)
    }

    @Test
    fun `fling decays and keeps its direction`() {
        // 一帧（16ms）后速度按 e^-4.2*0.016 ≈ 0.935 衰减，方向不变。
        val after = pageFlingDecay(2000f, 0.016f)
        assertEquals(1870f, after, 1f)
        assertEquals(-1870f, pageFlingDecay(-2000f, 0.016f), 1f)
        // 0.5s 后还剩约 12%（2.1 个时间常数），1.5s 后基本停住，不会一直滑。
        assertEquals(245f, pageFlingDecay(2000f, 0.5f), 2f)
        assertEquals(0f, pageFlingDecay(2000f, 1.5f), 5f)
    }
}
