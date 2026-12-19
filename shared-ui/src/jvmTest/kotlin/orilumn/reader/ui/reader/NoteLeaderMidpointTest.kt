package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 单行批注从左右两侧出线时，默认从批注框的竖直中点起笔。 */
class NoteLeaderMidpointTest {

    private fun points(arrow: NoteArrow): List<Offset> = when (arrow) {
        is NoteArrow.Straight -> listOf(arrow.start, arrow.end)
        is NoteArrow.Elbow -> arrow.points
        is NoteArrow.Curve -> listOf(arrow.start, arrow.c1, arrow.c2, arrow.end)
        is NoteArrow.Arc -> listOf(arrow.start, arrow.end)
        is NoteArrow.Rounded -> arrow.points
    }

    @Test
    fun `single line corner note leaves the side at the bubble middle`() {
        val ink = Rect(100f, 100f, 260f, 140f)
        val bubble = Rect(280f, 150f, 380f, 230f)
        val arrow = routeNoteArrow(bubble, listOf(ink), lineH = 40f, side = NoteSide.BELOW_RIGHT)
        assertNotNull("应画得出箭头", arrow)
        assertEquals("起点落在框左边", bubble.left, arrow!!.start.x, 0.5f)
        assertEquals("竖边中点", bubble.center.y, arrow.start.y, 0.5f)
    }

    @Test
    fun `single line corner arc starts at the bubble middle`() {
        // 相邻交错位的短 L 会收成一段弧线：弧线的起点同样要在框中点，不能落在弧的内侧。
        val ink = Rect(100f, 100f, 260f, 140f)
        val bubble = Rect(280f, 150f, 380f, 174f)
        val arrow = routeNoteArrow(bubble, listOf(ink), lineH = 20f, side = NoteSide.BELOW_RIGHT)
        assertTrue("相邻交错位应直接画成弧线：$arrow", arrow is NoteArrow.Curve)
        arrow!!
        assertEquals("起点落在框左边", bubble.left, arrow.start.x, 0.5f)
        assertEquals("弧线也从竖边中点起笔", bubble.center.y, arrow.start.y, 0.5f)
    }

    @Test
    fun `multi line corner note leaves the side at the row nearest the text`() {
        // 框有两行高（80px），原文在框的左下方：离原文最近的是第 2 行，不是整个框的中点。
        val lineH = 40f
        val ink = Rect(100f, 300f, 260f, 340f)
        val bubble = Rect(280f, 200f, 380f, 280f)
        val arrow = routeNoteArrow(
            bubble, listOf(ink), lineH = lineH, side = NoteSide.BELOW_RIGHT, noteLines = 2,
        )
        assertNotNull("应画得出箭头", arrow)
        assertEquals("起点落在框左边", bubble.left, arrow!!.start.x, 0.5f)
        assertEquals("从最近那一行的中线出线", bubble.top + lineH * 1.5f, arrow.start.y, 0.5f)
    }

    @Test
    fun `multi line right note leaves the side at the row nearest the text`() {
        // 正右同样适用：原文在框的左上方，最近的是第 1 行。
        val lineH = 40f
        val ink = Rect(100f, 100f, 260f, 140f)
        val bubble = Rect(280f, 200f, 380f, 280f)
        val arrow = routeNoteArrow(
            bubble, listOf(ink), lineH = lineH, side = NoteSide.RIGHT, noteLines = 2,
        )
        assertNotNull("应画得出箭头", arrow)
        assertEquals("起点落在框左边", bubble.left, arrow!!.start.x, 0.5f)
        assertEquals("从最近那一行的中线出线", bubble.top + lineH * 0.5f, arrow.start.y, 0.5f)
    }

    @Test
    fun `single line note above still leaves from the bottom edge`() {
        // 上下出线不动：框在原文上方时仍从框底竖着出去，不因为「左右中点」改到侧边。
        val ink = Rect(100f, 180f, 300f, 220f)
        val bubble = Rect(100f, 80f, 300f, 150f)
        val arrow = routeNoteArrow(bubble, listOf(ink), lineH = 40f, side = NoteSide.ABOVE)
        assertNotNull("应画得出箭头", arrow)
        val pts = points(arrow!!)
        assertEquals("起点仍在框底边", bubble.bottom, pts.first().y, 0.5f)
        assertTrue("起点 x 落在框的横向范围里", pts.first().x in bubble.left..bubble.right)
    }
}
