package orilumn.reader.ui.reader

import androidx.compose.ui.input.pointer.PointerEventType
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.engine.skia.LineWindowDrawer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** D-8 / 3.3：选区拖到本页首末角自动翻页的纯几何（触发带 + 新页靠边字接力）。 */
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
        firstTop: Float = 100f,
        firstBottom: Float = 140f,
        lastTop: Float = 660f,
        lastBottom: Float = 700f,
        cornerPx: Float = 40f,
        firstNextTop: Float? = null,
        lastPrevBottom: Float? = null,
    ): SelectionFlipZone = selectionFlipZone(
        firstGlyphLeft = firstLeft,
        firstGlyphRight = firstRight,
        firstGlyphTop = firstTop,
        firstGlyphBottom = firstBottom,
        lastGlyphLeft = lastLeft,
        lastGlyphRight = lastRight,
        lastGlyphTop = lastTop,
        lastGlyphBottom = lastBottom,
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
        // 首字 100..118 / 100..140、末字 882..900 / 660..700：
        // 左边界 118、角带 y<=120；右边界 882、角带 y>=680。
        val z = zone()
        assertEquals(-1, side(z,118f, 120f, -4f, 0f))
        assertEquals(0, side(z,119f, 120f, -4f, 0f))
        assertEquals(0, side(z,118f, 121f, -4f, 0f))
        assertEquals(0, side(z,881f, 680f, 4f, 0f))
        assertEquals(1, side(z,882f, 680f, 4f, 0f))
        assertEquals(1, side(z,990f, 700f, 4f, 0f))
        assertEquals(0, side(z,882f, 679f, 4f, 0f))
    }

    @Test
    fun `short last line triggers at its own last glyph`() {
        // 末行只有几个字：末字右缘 218，触发边界 200 —— 不用拖到版心右缘 900。
        val z = zone(lastLeft = 200f, lastRight = 218f)
        assertEquals(0, side(z,199f, 680f, 4f, 0f))
        assertEquals(1, side(z,200f, 680f, 4f, 0f))
        assertEquals(1, side(z,900f, 680f, 4f, 0f))
    }

    @Test
    fun `indented first line triggers at its own first glyph`() {
        val z = zone(firstLeft = 200f, firstRight = 218f)
        assertEquals(0, side(z,219f, 120f, -4f, 0f))
        assertEquals(-1, side(z,218f, 120f, -4f, 0f))
    }

    @Test
    fun `one char tolerance uses the real glyph width`() {
        val z = zone(firstLeft = 100f, firstRight = 140f)
        assertEquals(140f, z.left)
        assertEquals(-1, side(z,140f, 120f, -4f, 0f))
        assertEquals(0, side(z,141f, 120f, -4f, 0f))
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
    fun `long press drift inside slop does not start a selection drag`() {
        // 长按允许手指在点击松弛内漂移；没越过松弛就不能开始累计朝页边的趋势。
        assertFalse(selectionDragStarted(0f, 0f, 23f, 0f, 24f))
        assertFalse(selectionDragStarted(0f, 0f, 0f, 24f, 24f))
        assertTrue(selectionDragStarted(0f, 0f, 25f, 0f, 24f))
        assertTrue(selectionDragStarted(0f, 0f, 0f, -25f, 24f))
    }

    @Test
    fun `a new page only rearms the same-direction corner not the relaxed back band`() {
        assertTrue(selectionFlipRearmsOnNewPage(true, false, true))
        assertFalse(selectionFlipRearmsOnNewPage(true, true, true))
        assertFalse(selectionFlipRearmsOnNewPage(true, false, false))
        assertFalse(selectionFlipRearmsOnNewPage(false, false, true))
    }

    @Test
    fun `selection menu opens only on a real release`() {
        assertTrue(selectionMenuOpensOnPointer(PointerEventType.Release, false))
        assertFalse(selectionMenuOpensOnPointer(PointerEventType.Unknown, false))
        assertFalse(selectionMenuOpensOnPointer(PointerEventType.Move, false))
        assertFalse(selectionMenuOpensOnPointer(PointerEventType.Release, true))
    }

    @Test
    fun `only the glyph corners with an outward move flip`() {
        val z = zone()
        // 左右靠边但不是首末字所在角：整条竖带不再能翻。
        assertEquals(0, side(z,10f, 400f, -4f, 0f))
        assertEquals(0, side(z,990f, 400f, 4f, 0f))
        // 到了角上但方向相反 / 停住：都不算「想跨页」。
        assertEquals(0, side(z,10f, 120f, 4f, 0f))
        assertEquals(0, side(z,10f, 120f, 0f, 4f))
        assertEquals(0, side(z,990f, 680f, -4f, 0f))
        assertEquals(0, side(z,990f, 680f, 0f, -4f))
        assertEquals(0, side(z,10f, 120f, -0.5f, 0f))
        // 左上朝左 / 朝上，右下朝右 / 朝下：才成立。
        assertEquals(-1, side(z,10f, 120f, -2f, 0f))
        assertEquals(-1, side(z,10f, 120f, 0f, -2f))
        assertEquals(1, side(z,990f, 680f, 2f, 0f))
        assertEquals(1, side(z,990f, 680f, 0f, 2f))
    }

    @Test
    fun `approach stays latched while the finger rests in the corner`() {
        val z = zone()
        // 朝左上攒够趋势后，手指停在角上（最后一帧位移 0）不能把翻页取消掉。
        var a = SelectionFlipApproach().update(z, 10f, 120f, -4f, 0f)
        assertEquals(-1, a.direction(z.moveEpsPx))
        a = a.update(z, 10f, 120f, 0f, 0f)
        assertEquals(-1, a.direction(z.moveEpsPx))
        // 微幅回正只是扣减，不该一下撤销。
        a = a.update(z, 10f, 120f, 0.5f, 0f)
        assertEquals(-1, a.direction(z.moveEpsPx))
        // 离开角点才清零，下次重新攒。
        a = a.update(z, 500f, 400f, 0f, 0f)
        assertEquals(0, a.direction(z.moveEpsPx))
        assertEquals(0, SelectionFlipApproach().update(z, 10f, 120f, 4f, 0f).direction(z.moveEpsPx))
    }

    @Test
    fun `short page splits at the middle so a y cannot trigger both sides`() {
        val z = zone(firstTop = 100f, firstBottom = 140f, lastTop = 160f, lastBottom = 200f)
        assertEquals(120f, z.top)
        assertEquals(180f, z.bottom)
        assertEquals(-1, side(z,10f, 120f, -4f, 0f))
        assertEquals(0, side(z,10f, 121f, -4f, 0f))
        assertEquals(1, side(z,990f, 180f, 4f, 0f))
        assertEquals(0, side(z,990f, 179f, 4f, 0f))
    }

    @Test
    fun `corner stops at the glyph half so neighbouring lines never trigger`() {
        // 首行下半 / 末行上半（以及相邻行）都不算角：沿这些位置拖到右边只扩选，不翻页。
        val z = zone(
            firstTop = 60f, firstBottom = 100f, lastTop = 600f, lastBottom = 640f,
            cornerPx = 60f, firstNextTop = 120f, lastPrevBottom = 580f,
        )
        assertEquals(80f, z.top)
        assertEquals(620f, z.bottom)
        assertEquals(-1, side(z,10f, 80f, -4f, 0f))
        assertEquals(0, side(z,10f, 81f, -4f, 0f))
        assertEquals(0, side(z,990f, 619f, 4f, 0f))
        assertEquals(1, side(z,990f, 620f, 4f, 0f))
    }

    @Test
    fun `flip zone anchors to the page last line not the selected middle line`() {
        val lines = listOf(
            line("0123456789", 0..9, yTop = 0, yBottom = 40, charBase = 0),
            line("0123456789", 0..9, yTop = 40, yBottom = 80, charBase = 10),
            line("01234", 0..4, yTop = 80, yBottom = 120, charBase = 20),
        )
        val drawer = LineWindowDrawer()
        // 选区停在中间行，但触发区仍按整页首 / 末行的首末字定位。
        val (firstLine, lastLine) = selectionFlipPageLines(lines)!!
        val firstChar = firstLine.charBase + firstLine.range.first
        val lastChar = lastLine.charBase + lastLine.range.last
        val first = drawer.decorLineRects(lines, 0, firstChar..firstChar).first()
        val last = drawer.decorLineRects(lines, 0, lastChar..lastChar).last()
        val middleEnd = drawer.decorLineRects(lines, 0, 16..16).last()
        val z = selectionFlipZoneFromDecor(
            first = first,
            last = last,
            lines = lines,
            contentLeft = 0f,
            shift = 0,
            cornerPx = 40f,
            moveEpsPx = 1f,
        )
        // 末行很短，右边界在它的末字处；中间行拖到自己的行末 / 右侧边都不会翻。
        assertTrue(z.right < middleEnd.rect.right)
        assertEquals(0, side(z, middleEnd.rect.right, 60f, 4f, 0f))
        assertEquals(0, side(z, 990f, 60f, 4f, 0f))
        assertEquals(0, side(z, z.right - 1f, 100f, 4f, 0f))
        assertEquals(1, side(z, z.right, 100f, 4f, 0f))
        assertEquals(0, side(z, z.right, 79f, 4f, 0f))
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
