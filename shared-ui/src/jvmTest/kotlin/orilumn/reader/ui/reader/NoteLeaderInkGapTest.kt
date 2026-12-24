package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.min

/**
 * 引线横段离字墨迹的留白（2026-12-24 用户定口）。
 *
 * 现场问题（真机 ch=373，日志 2026-12-24 19:39:39，id=6）：批注框顶 522 正压在上一行
 * 字底上，隔行的横段贴着框边走，于是**紧贴正文、中间一点空白都没有**。规则要求：
 * 横段在行间穿行时走两行正中间（离字半个空档）；量不到那条缝时，离字墨迹让开**同一个数**
 * ——全页相邻两行字墨迹空档的中位数除以 2（[interlineHalfGap]）。
 *
 * 同一行的横线（正右 / 正左、框与原文同一行）不在这条里，用户定口「不动」。
 */
class NoteLeaderInkGapTest {

    private fun rect(l: Float, t: Float, r: Float, b: Float) = Rect(l, t, r, b)

    /** 一行字：宽 37、步进 40，字与字之间留 3px 字缝（竖段要从缝里穿下去）。 */
    private fun glyphRow(y0: Float, y1: Float, x0: Float, x1: Float): List<Rect> = buildList {
        var x = x0
        while (x < x1) {
            add(rect(x, y0, min(x + 37f, x1), y1))
            x += 40f
        }
    }

    private fun arrowPoints(a: NoteArrow): List<androidx.compose.ui.geometry.Offset> = when (a) {
        is NoteArrow.Straight -> listOf(a.start, a.end)
        is NoteArrow.Arc -> listOf(a.start, a.end)
        is NoteArrow.Elbow -> a.points
        is NoteArrow.Curve -> listOf(a.start, a.end)
        is NoteArrow.Rounded -> a.points
    }

    @Test
    fun `half gap is half the median ink gap between adjacent lines`() {
        fun line(block: Int, top: Float, inkTop: Float, inkBottom: Float, blank: Boolean = false) =
            NoteTextLine(
                rect = rect(0f, top, 600f, top + 40f),
                blockId = block,
                inkTop = inkTop,
                inkBottom = inkBottom,
                blank = blank,
            )
        val lines = listOf(
            line(0, 0f, 8f, 32f),
            line(0, 40f, 48f, 72f),     // 缝 16
            line(0, 80f, 88f, 112f),    // 缝 16
            line(1, 160f, 168f, 192f),  // 段间距 56：跨块，不算行距
            line(1, 200f, 208f, 232f),  // 缝 16
        )
        assertEquals("段间距不混进来：中位数 16 的一半", 8f, interlineHalfGap(lines), 0.01f)
        assertEquals(
            "空行没有墨迹：跳过，只用剩下那一对",
            8f,
            interlineHalfGap(
                listOf(
                    line(0, 0f, 8f, 32f),
                    line(0, 40f, 48f, 72f),    // 缝 16
                    line(0, 80f, 88f, 112f, blank = true),
                    line(0, 120f, 128f, 152f),
                ),
            ),
            0.01f,
        )
        assertEquals("数不出来就没有这把尺子", 0f, interlineHalfGap(emptyList()), 0.01f)
    }

    @Test
    fun `interline run keeps half a gap off the ink when no gap is measurable`() {
        // 复刻 id=6 的几何：框顶正压在上一行字底上，框下面那一行横向够不着横段，
        // [arrowGapMidYs] 量不到缝。横段于是按半个行距（8）从字底让开。
        val boxes = listOf(
            rect(0f, 0f, 600f, 40f),
            rect(0f, 40f, 600f, 80f),    // 选区所在行
            rect(0f, 80f, 600f, 120f),   // 框顶压着它字底（112）的那一行
            rect(400f, 120f, 457f, 160f),// 横向够不着横段的短行
            rect(150f, 160f, 600f, 200f),
        )
        val selection = glyphRow(48f, 72f, 100f, 200f)
        val glyphs = glyphRow(8f, 32f, 0f, 300f) + selection +
            glyphRow(88f, 112f, 0f, 300f) + glyphRow(128f, 152f, 400f, 457f) +
            glyphRow(168f, 192f, 150f, 450f)
        val bubble = rect(300f, 112f, 900f, 192f)

        fun run(halfGap: Float): List<androidx.compose.ui.geometry.Offset> {
            val arrow = routeNoteArrow(
                bubble = bubble,
                inkRects = selection,
                glyphs = glyphs,
                lineH = 30f,
                side = NoteSide.RIGHT,
                lineBoxes = boxes,
                targetInk = selection,
                cornerInk = selection,
                bubbleSolid = false,
                halfGap = halfGap,
            )
            assertTrue("隔行错开的批注要画出引线", arrow != null)
            return arrowPoints(arrow!!)
        }

        val pts = run(halfGap = 8f)
        assertEquals("横段 + 竖段：$pts", 3, pts.size)
        assertEquals("横段是水平的：$pts", pts[0].y, pts[1].y, 0.01f)
        assertEquals("横段离上一行字底让开半个行距：$pts", 112f + 8f, pts[0].y, 0.5f)
        // 没有这把尺子时照旧贴框边（旧行为，钉住「改动只影响量不到缝这一支」）。
        val old = run(halfGap = 0f)
        assertEquals("没给留白就贴框边：$old", 112f, old[0].y, 0.5f)
        assertTrue("让开以后横段真的离字更远：$old → $pts", pts[0].y > old[0].y)
    }
}
