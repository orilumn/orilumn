package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨区扩展框（`docs/批注空白区与定位-重构方案.md` §3.5，2026-12-17 用户定口）的单元测试。
 *
 * 覆盖：单区放不下整句时逐个串连续空白区扩出**一个矩形框**（够放即停、框 = 各区
 * 并集里的最大矩形、不压正文墨迹）；顶满版心的行切断连续性——仅页边距可扩展时
 * 不扩展；向上链（正上角位）同样扩得出矩形框。
 */
class NoteExpandTest {

    private val metrics = NoteMetrics.forBody(16f)
    private val sizer = EstimatedNoteTextSizer

    private fun line(top: Float, bottom: Float, inkRight: Float = 400f, index: Int = 0) = NoteTextLine(
        rect = Rect(0f, top, 600f, bottom),
        blockId = 0,
        index = index,
        charFirst = 0,
        charLast = 14,
        baseline = bottom,
        inkLeft = 0f,
        inkRight = inkRight,
    )

    private fun region(id: Int, r: Rect, lineIndex: Int) = NoteBlankRegion(
        id = id,
        kind = NoteRegionKind.LINE_SIDE,
        rect = r,
        lineIndex = lineIndex,
        blockId = 0,
    )

    private fun ink(text: String, inkRect: Rect = Rect(0f, 0f, 400f, 40f)) = NoteInk(
        annotationId = 1L,
        text = text,
        argb = 0,
        rects = listOf(inkRect),
        charStart = 0,
        charEnd = 14,
    )

    /** 三条 40px 行（墨迹到 x=400，第 1 行可改）+ 每行右侧的行侧空白区。 */
    private fun columnPage(inkRightOfLine1: Float = 400f): Pair<List<NoteTextLine>, List<NoteBlankRegion>> {
        val lines = listOf(
            line(0f, 40f, inkRight = 400f, index = 0),
            line(40f, 80f, inkRight = inkRightOfLine1, index = 1),
            line(80f, 120f, inkRight = 400f, index = 2),
        )
        // 行侧区 = 行带减去本行墨迹：墨迹到哪，区就从哪起。
        val regions = listOf(
            region(0, Rect(400f, 0f, 690f, 40f), lineIndex = 0),
            region(1, Rect(inkRightOfLine1, 40f, 690f, 80f), lineIndex = 1),
            region(2, Rect(400f, 80f, 690f, 120f), lineIndex = 2),
        )
        return lines to regions
    }

    @Test
    fun `单区放不下时串连续空白区扩出一个矩形框`() {
        val (lines, regions) = columnPage()
        // 60 字：单区（两行高，约 46 字）放不下整句，串两个区（约 115 字）放得下。
        val text = "批".repeat(60)
        val list = noteSlotCandidates(
            ink(text), lines, regions, metrics, sizer, contentLeft = 0f, contentRight = 600f,
        )

        val side = list.filter { it.slotClass == NoteSlotClass.SIDE && it.expanded }
        assertEquals("侧位应有扩展框候选", 1, side.size)
        val c = side.single()
        // 框是**一个矩形**：整句在扩展框（两个区，290×80）里折行放下的实际尺寸。
        val box = noteBoxFit(
            text, metrics, 290f - metrics.nearGapX, 80f, sizer, completeOnly = true,
        )
        assertTrue("扩展框应放得下整句", box.complete)
        assertEquals(400f + metrics.nearGapX, c.rect.left, 0.01f)
        assertEquals(box.width, c.rect.width, 0.01f)
        assertEquals(box.height, c.rect.height, 0.01f)
        assertEquals(box.lines, c.lines)
        // 侧位按锚定行基线起排（与单区同一把尺），夹在扩展框里。
        val top = (40f - (metrics.inkTopInset + metrics.inkH))
            .coerceIn(0f, 80f - box.height)
        assertEquals(top, c.rect.top, 0.01f)
        // 框不压正文墨迹：横向范围在每一行墨迹右缘之外。
        for (l in lines) {
            if (l.rect.bottom > c.rect.top && l.rect.top < c.rect.bottom) {
                assertTrue("扩展框不许压正文墨迹", l.inkRight <= c.rect.left + 0.01f)
            }
        }
        // 通道 = 框朝原文那一侧的 1em 带（存相对偏移，取回绝对坐标）。
        val corridor = c.corridor.at(c.rect)
        assertEquals(400f, corridor.left, 0.01f)
        assertEquals(400f + metrics.nearGapX, corridor.right, 0.01f)
    }

    @Test
    fun `顶满版心的行切断连续性，仅页边距可扩展时不扩展`() {
        // 第 1 行墨迹顶到版心右缘（600）：它右侧只剩页边距——链停在这一行，
        // 既不并进它的行带、也不跳过它去串第 2 行（2026-12-17 用户定口）。
        val (lines, regions) = columnPage(inkRightOfLine1 = 600f)
        val text = "批".repeat(60)
        val list = noteSlotCandidates(
            ink(text), lines, regions, metrics, sizer, contentLeft = 0f, contentRight = 600f,
        )
        assertTrue("满行切断链：不应有扩展框候选", list.none { it.expanded })

        // 短批注不受影响：单区放得下就照常出单区候选。
        val short = noteSlotCandidates(
            ink("批".repeat(20)), lines, regions, metrics, sizer, contentLeft = 0f, contentRight = 600f,
        )
        assertTrue("短批注应仍有单区候选", short.any { !it.expanded })
    }

    @Test
    fun `正上角位向上串区，扩出的也是一个矩形框`() {
        val (lines, regions) = columnPage()
        // 选区在末行（line 2），批注往正上方找：从 line 1 的区向上串 line 0 的区。
        val text = "批".repeat(60)
        val list = noteSlotCandidates(
            ink(text, inkRect = Rect(0f, 80f, 400f, 120f)),
            lines, regions, metrics, sizer, contentLeft = 0f, contentRight = 600f,
        )
        val expanded = list.filter { it.expanded }
        assertEquals("向上链应出一个扩展框候选", 1, expanded.size)
        val c = expanded.single()
        assertTrue("扩展框方向应在上方", c.side.isAboveSlot)
        // 框 = 整句在扩展框（line 0 + line 1 两个区，290×80）里折行的实际矩形。
        val box = noteBoxFit(
            text, metrics, 290f - metrics.nearGapX, 80f, sizer, completeOnly = true,
        )
        assertTrue(box.complete)
        assertEquals(400f + metrics.nearGapX, c.rect.left, 0.01f)
        assertEquals(box.width, c.rect.width, 0.01f)
        assertEquals(box.height, c.rect.height, 0.01f)
        // 纵向按 verticalTop 的基线口径（上方对齐末行），夹在扩展框里。
        val frame = Rect(400f, 0f, 690f, 80f)
        val expectedTop = verticalTop(frame, lines, 1, box.lines, box.height, true, metrics)
        assertEquals(expectedTop, c.rect.top, 0.01f)
        assertTrue("扩展框不许越过扩展范围", c.rect.bottom <= frame.bottom + 0.01f)
    }
}
