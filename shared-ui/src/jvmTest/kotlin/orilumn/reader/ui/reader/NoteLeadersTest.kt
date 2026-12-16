package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新布点管道的引线形状（`docs/批注空白区与定位-重构方案.md` §5）单元测试。
 *
 * 覆盖：侧位横线、正上 / 正下竖线、1em 角位弧、超过 1em 的先横后竖、横向重叠直接竖线、
 * 隔行不画弧、行首页边距绕行、合并 L 从最近一段出线、多行批注的出线高度。
 */
class NoteLeadersTest {

    private val metrics = NoteMetrics.forBody(16f)

    private fun line(
        top: Float = 0f,
        bottom: Float = 40f,
        charFirst: Int = 0,
        charLast: Int = 14,
    ) = NoteTextLine(
        rect = Rect(0f, top, 600f, bottom),
        blockId = 0,
        index = 0,
        charFirst = charFirst,
        charLast = charLast,
        baseline = bottom,
    )

    private fun ink(r: Rect, charStart: Int = -1, charEnd: Int = -1) = NoteInk(
        annotationId = 1L,
        text = "想法",
        argb = 0,
        rects = listOf(r),
        charStart = charStart,
        charEnd = charEnd,
    )

    private fun slot(
        rect: Rect,
        side: NoteSide,
        slotClass: NoteSlotClass,
        lines: Int = 1,
        anchorLine: Int = 0,
        segments: List<NoteSlotSegment> = emptyList(),
    ) = NoteSlotCandidate(
        annotationId = 1L,
        regionId = 0,
        rect = rect,
        side = side,
        slotClass = slotClass,
        anchorLine = anchorLine,
        lines = lines,
        segments = segments,
    )

    private fun leader(
        candidate: NoteSlotCandidate,
        target: Rect,
        lines: List<NoteTextLine> = listOf(line()),
        note: NoteInk = ink(target),
        bounds: Rect? = null,
    ) = noteLeaderFor(candidate, note, lines, metrics, bounds)

    private val target = Rect(100f, 10f, 140f, 30f)

    @Test
    fun `侧位右是一条横线，从框左边到字的右边`() {
        val box = Rect(151.52f, 12f, 220f, 28f)
        val l = leader(slot(box, NoteSide.RIGHT, NoteSlotClass.SIDE), target)!!
        assertTrue(l is NoteArrow.Straight)
        l as NoteArrow.Straight
        assertEquals(151.52f, l.start.x, 0.01f)
        assertEquals(140f, l.end.x, 0.01f)
        assertEquals(20f, l.start.y, 0.01f)
        assertEquals(l.start.y, l.end.y, 0.01f)
    }

    @Test
    fun `侧位左是一条横线，从框右边到字的左边`() {
        val box = Rect(20f, 12f, 88f, 28f)
        val l = leader(slot(box, NoteSide.LEFT, NoteSlotClass.SIDE), target)!!
        assertTrue(l is NoteArrow.Straight)
        l as NoteArrow.Straight
        assertEquals(88f, l.start.x, 0.01f)
        assertEquals(100f, l.end.x, 0.01f)
        assertEquals(20f, l.start.y, 0.01f)
    }

    @Test
    fun `多行批注从离原文最近那一行的竖中线出线`() {
        // 四行框：圆心 31.79，但离 target 中线（20）最近的是第二行（23.85）。
        val box = Rect(151.52f, 0f, 220f, metrics.lineH * 4f)
        val l = leader(slot(box, NoteSide.RIGHT, NoteSlotClass.SIDE, lines = 4), target)!!
        l as NoteArrow.Straight
        assertEquals(box.top + metrics.lineH * 1.5f, l.start.y, 0.01f)
    }

    @Test
    fun `正上是一条竖线，横向落在框与字的横向重叠里`() {
        val box = Rect(95f, -30f, 160f, 5f)
        val l = leader(slot(box, NoteSide.ABOVE, NoteSlotClass.ADJACENT), target)!!
        assertTrue(l is NoteArrow.Straight)
        l as NoteArrow.Straight
        assertEquals(120f, l.start.x, 0.01f)
        assertEquals(5f, l.start.y, 0.01f)
        assertEquals(10f, l.end.y, 0.01f)
    }

    @Test
    fun `角位边正好在 1em 上时画 1 比 4 椭圆弧，落点在收角带里`() {
        val box = Rect(111.52f, -30f, 180f, 5f)
        val l = leader(slot(box, NoteSide.ABOVE_RIGHT, NoteSlotClass.ADJACENT), target)!!
        assertTrue(l is NoteArrow.Arc)
        l as NoteArrow.Arc
        assertTrue("起点切线水平（从框的竖边横出去）", l.startHorizontal)
        assertEquals(111.52f, l.start.x, 0.01f)
        assertEquals(105.76f, l.end.x, 0.01f)
        assertEquals(10f, l.end.y, 0.01f)
        // 单行批注从框的竖边中点横出去（2026-12-11 定口）。
        assertEquals(box.center.y, l.start.y, 0.01f)
    }

    @Test
    fun `角位超过 1em 画先横后竖的折线`() {
        val box = Rect(150f, -30f, 220f, 5f)
        val l = leader(slot(box, NoteSide.ABOVE_RIGHT, NoteSlotClass.ADJACENT), target)!!
        assertTrue(l is NoteArrow.Elbow)
        l as NoteArrow.Elbow
        assertEquals(3, l.points.size)
        assertEquals(150f, l.points[0].x, 0.01f)
        assertEquals(l.points[0].y, l.points[1].y, 0.01f)
        assertEquals(105.76f, l.points[1].x, 0.01f)
        assertEquals(105.76f, l.points[2].x, 0.01f)
        assertEquals(10f, l.points[2].y, 0.01f)
    }

    @Test
    fun `横向与原文重叠时直接画竖线，不硬折 L`() {
        val box = Rect(105f, -30f, 180f, 5f)
        val l = leader(slot(box, NoteSide.ABOVE_RIGHT, NoteSlotClass.ADJACENT), target)!!
        assertTrue(l is NoteArrow.Straight)
        l as NoteArrow.Straight
        assertEquals(122.5f, l.start.x, 0.01f)
        assertEquals(l.start.x, l.end.x, 0.01f)
        assertEquals(5f, l.start.y, 0.01f)
        assertEquals(10f, l.end.y, 0.01f)
    }

    @Test
    fun `隔行即使边在 1em 上也只画折线，不画弧`() {
        val box = Rect(60f, 40f, 128.48f, 70f)
        val l = leader(slot(box, NoteSide.BELOW_LEFT, NoteSlotClass.SKIP_LINE, lines = 1), target)!!
        assertTrue("隔行不画四角弧", l is NoteArrow.Elbow)
        l as NoteArrow.Elbow
        assertEquals(128.48f, l.points[0].x, 0.01f)
        assertEquals(134.24f, l.points[1].x, 0.01f)
        assertEquals(30f, l.points[2].y, 0.01f)
    }

    @Test
    fun `原文贴行首、框伸进页边距时走页边距里的弧`() {
        val box = Rect(5f, -30f, 120f, 5f)
        val bounds = Rect(5f, 0f, 595f, 800f)
        val l = leader(
            slot(box, NoteSide.ABOVE, NoteSlotClass.ADJACENT),
            target,
            note = ink(target, charStart = 0),
            bounds = bounds,
        )!!
        assertTrue(l is NoteArrow.Arc)
        l as NoteArrow.Arc
        assertTrue("从框底竖着出去", !l.startHorizontal)
        assertEquals(5f, l.start.x, 0.01f)
        assertEquals(5f, l.start.y, 0.01f)
        assertEquals(100f, l.end.x, 0.01f)
        assertEquals(20f, l.end.y, 0.01f)
    }

    @Test
    fun `框没伸进页边距时不做绕行，仍是正上竖线`() {
        val box = Rect(40f, -30f, 160f, 5f)
        val bounds = Rect(5f, 0f, 595f, 800f)
        val l = leader(
            slot(box, NoteSide.ABOVE, NoteSlotClass.ADJACENT),
            target,
            note = ink(target, charStart = 0),
            bounds = bounds,
        )!!
        assertTrue(l is NoteArrow.Straight)
    }

    @Test
    fun `合并 L 从离原文最近的那一段出线`() {
        val first = Rect(151.52f, 0f, 220f, 30f)
        val second = Rect(151.52f, 40f, 220f, 70f)
        val box = Rect(151.52f, 0f, 220f, 70f)
        val candidate = slot(
            box, NoteSide.RIGHT, NoteSlotClass.SIDE, lines = 4,
            segments = listOf(
                NoteSlotSegment(0, first, lines = 2, chars = 8),
                NoteSlotSegment(1, second, lines = 2, chars = 6),
            ),
        )
        val l = leader(candidate, target)!!
        l as NoteArrow.Straight
        assertEquals("从第一段（最近）出线", 151.52f, l.start.x, 0.01f)
        assertEquals(first.top + metrics.lineH * 1.5f, l.start.y, 0.01f)
        assertEquals(140f, l.end.x, 0.01f)
    }

    @Test
    fun `真实候选接上引线：右侧 1em 处横着指回原文`() {
        val note = ink(Rect(100f, 29.06f, 140f, 40f))
        val regions = listOf(
            NoteBlankRegion(
                id = 0,
                kind = NoteRegionKind.LINE_SIDE,
                rect = Rect(151.52f, 0f, 600f, 40f),
                lineIndex = 0,
                blockId = 0,
            ),
        )
        val candidate = noteSlotCandidates(note, listOf(line()), regions, metrics)
            .first { it.side == NoteSide.RIGHT }
        val l = noteLeaderFor(candidate, note, listOf(line()), metrics)!!
        assertTrue(l is NoteArrow.Straight)
        l as NoteArrow.Straight
        assertEquals(candidate.rect.left, l.start.x, 0.01f)
        assertEquals(140f, l.end.x, 0.01f)
        assertTrue("从框边横着出去", l.start.y == l.end.y)
    }
}
