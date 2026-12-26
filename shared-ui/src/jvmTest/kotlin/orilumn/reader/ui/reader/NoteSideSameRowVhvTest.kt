package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真机 ch373 p7 id=324（2026-12-25 落盘日志）的引线路由复刻：
 * 高亮带铺满整行盒（1423~1492），单行框在同行右侧（607.8~888.7），
 * 邻框 id=322 先画、它的横线（y≈1493）压在下方缝上。
 *
 * 逐字墨迹日志里没有，升部 38 / 降部 16 / 字缝 1px 是按霞鹜文楷注释盒高反推的估计
 * （扫描校准后能复现真机 Elbow，拐点差 2px 以内）。
 */
class NoteSideSameRowVhvTest {

    private fun rect(left: Float, top: Float, right: Float, bottom: Float) =
        Rect(left, top, right, bottom)

    private val bubble = rect(607.8f, 1435.2f, 888.7f, 1492.1f)
    private val highlight = rect(311.4f, 1423.0f, 405.2f, 1492.0f)
    private val lineAbove = rect(217.5f, 1354f, 1202.9f, 1423f)
    private val lineTarget = rect(217.5f, 1423f, 592.9f, 1492f)
    private val lineBelow = rect(217.5f, 1492f, 1715.9f, 1561f)
    private val lineH = 69f

    // 选区两字：基线 1477.5，升部 38、降部 16、字缝 1px、字宽 46.9。
    private val selGlyphs = listOf(
        rect(312.4f, 1439.5f, 357.3f, 1493.5f),
        rect(359.3f, 1439.5f, 404.2f, 1493.5f),
    )
    // 选区之后同一行还有 4 个字（到 inkR≈565）——横线走它们身上就不干净。
    private val continuation = listOf(
        rect(406.2f, 1439.5f, 451.1f, 1493.5f),
        rect(453.1f, 1439.5f, 498.0f, 1493.5f),
        rect(500.0f, 1439.5f, 544.9f, 1493.5f),
        rect(546.9f, 1439.5f, 564.0f, 1493.5f),
    )

    // 整行逐字墨迹（字宽 46.9、字缝 1px、升部 38、降部 16）。与高亮重叠的字不算障碍
    //（生产口径：选区字本来就不是障碍），所以上一行压进高亮顶缘的那几个字会被排除。
    private fun glyphRow(baseline: Float, x0: Float, x1: Float): List<Rect> {
        val out = mutableListOf<Rect>()
        var x = x0
        while (x + 46.9f <= x1 + 0.01f) {
            out += rect(x + 1f, baseline - 38f, x + 45.9f, baseline + 16f)
            x += 46.9f
        }
        return out
    }

    private val glyphs = selGlyphs + continuation +
        glyphRow(1408.5f, 217.5f, 1202.9f) + glyphRow(1546.5f, 217.5f, 1715.9f)
    private val otherBubbles = listOf(
        rect(892.8f, 1435.2f, 1568.7f, 1492.1f),
        rect(1615.1f, 1435.2f, 1758.0f, 1492.1f),
    )

    // id=322（ABOVE，先画）的引线：框底竖一截、y≈1493 横过、竖着扎进下一行。
    private val drawn322 = NoteArrow.Elbow(
        listOf(Offset(921f, 1492f), Offset(921f, 1493f), Offset(458f, 1493f), Offset(458f, 1573f)),
    )

    private fun route(trace: MutableList<String>? = null) = routeNoteArrow(
        bubble = bubble,
        inkRects = listOf(highlight),
        glyphs = glyphs,
        otherBubbles = otherBubbles,
        drawnArrows = listOf(drawn322),
        lineH = lineH,
        side = NoteSide.RIGHT,
        lineBoxes = listOf(lineAbove, lineTarget, lineBelow),
        targetInk = selGlyphs,
        cornerInk = listOf(highlight),
        noteLines = 1,
        bubbleSolid = true,
        halfGap = 7.5f,
        trace = trace,
    )

    private fun summarize(a: NoteArrow?): String = when (a) {
        null -> "none"
        is NoteArrow.Straight -> "Straight (${a.start.x},${a.start.y})→(${a.end.x},${a.end.y})"
        is NoteArrow.Elbow -> "Elbow " + a.points.joinToString { "(${it.x},${it.y})" }
        is NoteArrow.Rounded -> "Rounded " + a.points.joinToString { "(${it.x},${it.y})" } +
            " radii=" + a.radii
        else -> a.toString()
    }

    @Test
    fun `id324 same-row right note routes above the head gap`() {
        val trace = mutableListOf<String>()
        val arrow = route(trace)
        val lines = buildString {
            appendLine("arrow=${summarize(arrow)}")
            trace.forEach { appendLine("  trace: $it") }
        }
        println(lines)
        java.io.File("build/note324-vhv.txt").writeText(lines)
        assertTrue("应画得出箭头", arrow != null)
    }
}
