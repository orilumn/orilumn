package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 合并框的外轮廓与点击区（`docs/批注空白区与定位-重构方案.md` §3.5 第 3～5 条）的单元测试。
 *
 * 覆盖：单区候选就是自己的框、L 形变宽处的外轮廓角点、两段之间的空档算点击区、
 * 空档只在两段横向重叠的那一截里算。
 */
class NoteOutlineTest {

    private fun candidate(segments: List<Rect>): NoteSlotCandidate {
        val rect = Rect(
            segments.minOf { it.left },
            segments.minOf { it.top },
            segments.maxOf { it.right },
            segments.maxOf { it.bottom },
        )
        return NoteSlotCandidate(
            annotationId = 1L,
            regionId = 0,
            rect = rect,
            side = NoteSide.RIGHT,
            slotClass = NoteSlotClass.SIDE,
            segments = segments.mapIndexed { i, r -> NoteSlotSegment(i, r, 1, 4) },
        )
    }

    private val inkRects = listOf(Rect(100f, 0f, 140f, 40f))

    @Test
    fun `单区候选的外轮廓就是框本身`() {
        val rect = Rect(200f, 0f, 300f, 40f)
        val c = NoteSlotCandidate(
            annotationId = 1L,
            regionId = 0,
            rect = rect,
            side = NoteSide.RIGHT,
            slotClass = NoteSlotClass.SIDE,
        )
        assertEquals(
            listOf(
                Offset(200f, 0f),
                Offset(300f, 0f),
                Offset(300f, 40f),
                Offset(200f, 40f),
            ),
            noteOutlinePolygon(listOf(rect)),
        )
        assertTrue("框里算点中", noteClickContains(c, inkRects, Offset(250f, 20f)))
        assertTrue("原文墨迹算点中", noteClickContains(c, inkRects, Offset(120f, 20f)))
        assertFalse("框与原文之间不算点中", noteClickContains(c, inkRects, Offset(170f, 20f)))
    }

    @Test
    fun `L 形变宽处的外轮廓沿连接带走，宽出来的那块也在框内`() {
        val narrow = Rect(200f, 0f, 300f, 40f)
        val wide = Rect(0f, 40f, 600f, 80f)
        val c = candidate(listOf(narrow, wide))
        assertEquals(
            listOf(
                Offset(200f, 0f),
                Offset(300f, 0f),
                Offset(300f, 40f),
                Offset(600f, 40f),
                Offset(600f, 80f),
                Offset(0f, 80f),
                Offset(0f, 40f),
                Offset(200f, 40f),
            ),
            noteOutlinePolygon(listOf(narrow, wide)),
        )
        assertTrue("宽出来的那块算点中", noteClickContains(c, inkRects, Offset(50f, 60f)))
        assertTrue("并集里都算点中", noteClickContains(c, inkRects, Offset(350f, 60f)))
        assertFalse("窄段那一行、框右侧不算点中", noteClickContains(c, inkRects, Offset(350f, 20f)))
    }

    @Test
    fun `两段之间的空档在横向重叠范围内算点击区`() {
        val upper = Rect(200f, 0f, 300f, 40f)
        val lower = Rect(200f, 60f, 280f, 100f)
        val c = candidate(listOf(upper, lower))
        val pieces = noteOutlinePieces(listOf(upper, lower))
        assertEquals(3, pieces.size)
        assertEquals("空档只补在横向重叠的那一截", Rect(200f, 40f, 280f, 60f), pieces[1])
        assertEquals(
            listOf(
                Offset(200f, 0f),
                Offset(300f, 0f),
                Offset(300f, 40f),
                Offset(280f, 40f),
                Offset(280f, 100f),
                Offset(200f, 100f),
            ),
            noteOutlinePolygon(listOf(upper, lower)),
        )
        assertTrue("空档里算点中", noteClickContains(c, inkRects, Offset(250f, 50f)))
        assertFalse("空档右侧（不重叠的那截）不算点中", noteClickContains(c, inkRects, Offset(290f, 50f)))
        assertFalse("空档下方之外不算点中", noteClickContains(c, inkRects, Offset(250f, 110f)))
    }
}
