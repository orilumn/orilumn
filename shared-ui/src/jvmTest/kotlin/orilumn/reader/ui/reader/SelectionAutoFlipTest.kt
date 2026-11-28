package orilumn.reader.ui.reader

import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.skia.DrawLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        widthPx: Float = 1000f,
        contentLeftPx: Float = 100f,
        contentRightPx: Float = 900f,
        pastTextPx: Float = 16f,
        edgePx: Float = 24f,
        startY: Float = 100f,
        endY: Float = 700f,
        cornerPx: Float = 40f,
    ): SelectionFlipZone = selectionFlipZone(
        widthPx, contentLeftPx, contentRightPx, pastTextPx, edgePx,
        startY, endY, cornerPx, moveEpsPx = 1f,
    )

    @Test
    fun `flip band starts past the text column not at the screen edge`() {
        // 正文 100..900，触发带从正文缘再往外 16px（左右各一条），屏幕保底带 24px。
        // 内容首末 100/700，贴角范围 40px ⇒ 上角 y<=140、下角 y>=660。
        val z = zone()
        assertEquals(-1, z.directionOf(0f, 100f, -4f, 0f))
        assertEquals(-1, z.directionOf(84f, 140f, -4f, 0f))
        assertEquals(0, z.directionOf(85f, 100f, -4f, 0f))
        assertEquals(0, z.directionOf(500f, 100f, -4f, 0f))
        assertEquals(0, z.directionOf(915f, 700f, 4f, 0f))
        assertEquals(1, z.directionOf(916f, 660f, 4f, 0f))
        assertEquals(1, z.directionOf(1000f, 700f, 4f, 0f))
    }

    @Test
    fun `line end stays out of the band with default margins`() {
        // 默认边距 50dp、屏宽 1200px、密度 2 ⇒ 正文右缘在 1100px；行末的字不该落进触发带。
        val z = zone(
            widthPx = 1200f,
            contentLeftPx = 100f,
            contentRightPx = 1100f,
            pastTextPx = 8f * 2f,
            edgePx = 12f * 2f,
            startY = 100f,
            endY = 800f,
        )
        assertEquals(0, z.directionOf(1100f, 760f, 4f, 0f))
        assertEquals(0, z.directionOf(1090f, 760f, 4f, 0f))
        assertEquals(1, z.directionOf(1116f, 760f, 4f, 0f))
    }

    @Test
    fun `zero margins fall back to a screen edge band`() {
        val z = zone(contentLeftPx = 0f, contentRightPx = 1000f)
        assertEquals(24f, z.left)
        assertEquals(976f, z.right)
        assertEquals(-1, z.directionOf(10f, 100f, -4f, 0f))
        assertEquals(1, z.directionOf(990f, 700f, 4f, 0f))
    }

    @Test
    fun `re-arming needs the finger back inside the text column`() {
        val z = zone()
        // 带里（含边界）不算退回正文区；回差只看 x，不受内容首末 y 变化影响。
        assertEquals(false, z.hasLeftBand(84f, 6f))
        assertEquals(false, z.hasLeftBand(90f, 6f))
        assertEquals(true, z.hasLeftBand(91f, 6f))
        assertEquals(true, z.hasLeftBand(909f, 6f))
        assertEquals(false, z.hasLeftBand(910f, 6f))
    }

    @Test
    fun `only the content corners with an outward move flip`() {
        val z = zone()
        // 左右带里但不是内容首末：整条竖带不再能翻（原来沿任意一行拖到页边都会误翻）。
        assertEquals(0, z.directionOf(10f, 400f, -4f, 0f))
        assertEquals(0, z.directionOf(990f, 400f, 4f, 0f))
        // 到了角上但方向相反 / 停住：都不算「想跨页」。
        assertEquals(0, z.directionOf(10f, 100f, 4f, 0f))
        assertEquals(0, z.directionOf(10f, 100f, 0f, 4f))
        assertEquals(0, z.directionOf(990f, 700f, -4f, 0f))
        assertEquals(0, z.directionOf(990f, 700f, 0f, -4f))
        assertEquals(0, z.directionOf(10f, 100f, -0.5f, 0f))
        // 左上朝左 / 朝上，右下朝右 / 朝下：才成立。
        assertEquals(-1, z.directionOf(10f, 100f, -2f, 0f))
        assertEquals(-1, z.directionOf(10f, 100f, 0f, -2f))
        assertEquals(1, z.directionOf(990f, 700f, 2f, 0f))
        assertEquals(1, z.directionOf(990f, 700f, 0f, 2f))
    }

    @Test
    fun `content edges include images so blank corners still trigger`() {
        val lines = listOf(line("Hello", 0..4, yTop = 200, charBase = 0))
        val image = orilumn.reader.engine.skia.PageImage(
            src = "pic.png", chapterHref = "a.xhtml", xLeft = 0,
            yTop = 100, yBottom = 180, widthPx = 200, heightPx = 80,
        )
        assertEquals(100f to 240f, selectionContentEdgeY(lines, listOf(image), null, 0))
        // shift 与命中同口径：章节绝对 Y 减页位移。
        assertEquals(100f to 140f, selectionContentEdgeY(lines, null, null, 100))
    }

    @Test
    fun `empty page has no content edges`() {
        assertNull(selectionContentEdgeY(emptyList(), null, null, 0))
    }

    @Test
    fun `short page splits at the middle so a y cannot trigger both sides`() {
        val z = zone(startY = 100f, endY = 140f, cornerPx = 40f)
        assertEquals(-1, z.directionOf(10f, 100f, -4f, 0f))
        assertEquals(0, z.directionOf(10f, 130f, -4f, 0f))
        assertEquals(1, z.directionOf(990f, 140f, 4f, 0f))
        assertEquals(0, z.directionOf(990f, 110f, 4f, 0f))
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
