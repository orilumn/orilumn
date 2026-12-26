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

    private fun ink(
        text: String,
        inkRect: Rect = Rect(0f, 0f, 400f, 40f),
        charStart: Int = 0,
        charEnd: Int = 14,
    ) = NoteInk(
        annotationId = 1L,
        text = text,
        argb = 0,
        rects = listOf(inkRect),
        charStart = charStart,
        charEnd = charEnd,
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
        // charEnd 取 15（选区盖到行末那个字）：原文贴行末时扩展框照留 1rem 通道。
        // 不贴行首 / 行末时删通道另有用例（见文件末两条）。
        val list = noteSlotCandidates(
            ink(text, charEnd = 15), lines, regions, metrics, sizer,
            contentLeft = 0f, contentRight = 600f,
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
        // 通道 = 框朝原文那一侧的 1rem 带（存相对偏移，取回绝对坐标）。
        val corridor = c.corridor.at(c.rect)
        assertEquals(400f, corridor.left, 0.01f)
        assertEquals(400f + metrics.nearGapX, corridor.right, 0.01f)
    }

    @Test
    fun `第一个放得下的框比框矮时继续串，直到框得住框、基线对齐落位`() {
        // 2026-12-25：透明框（无底色 / 边框）的容量口径不计透明行距，第一个「放得下」的框
        // 可能比框本身矮——verticalTop 的夹取区间塌成区顶，基线对齐被静默丢弃
        // （真机 ch=373「还是要改成距离优先…」：框 97.8 < 框高 99.4，首行基线浮高 ~12px）。
        // 停止条件收紧为「框高装得下框本身」；串无可串时退回第一个放得下的框（候选不丢）。
        val m = NoteMetrics(NoteStyle.forBody(16f), framed = false)
        val lines = listOf(
            line(0f, 23f, index = 0),
            line(23f, 46f, index = 1),
            line(46f, 69f, index = 2),
            line(69f, 92f, index = 3),
        )
        val regions = listOf(
            region(0, Rect(400f, 0f, 690f, 23f), 0),
            region(1, Rect(400f, 23f, 690f, 46f), 1),
            region(2, Rect(400f, 46f, 690f, 69f), 2),
            region(3, Rect(400f, 69f, 690f, 92f), 3),
        )
        val text = "批".repeat(60)
        val list = noteSlotCandidates(
            ink(text, inkRect = Rect(0f, 0f, 400f, 23f)), lines, regions, m, sizer,
            contentLeft = 0f, contentRight = 600f,
        )
        val c = list.single { it.expanded && it.regionId == 1 }
        // 第一个放得下的框（区 1+2，高 46）比框高（3 × 行高 ≈ 47.7）矮 → 继续串到区 3
        // （框高 69 ≥ 47.7）。下方首行基线对齐锚定行（第 1 行）基线，夹在框里——
        // 旧口径在这里把 top 钉在区顶（23），本用例按对齐值断言。
        val expectedTop = lines[1].baseline - m.baselineInset
        assertEquals(expectedTop, c.rect.top, 0.01f)
        assertTrue("框不得越过扩展范围", c.rect.bottom <= 92f + 0.01f)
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
    fun `无锚定行的向上扩展框按推算行基线落位`() {
        // 2026-12-25 用户定口：合并空白区（扩展框）无锚定行时，最靠近原文的行对齐推算行
        // （原文行基线向外推一个行盒高），夹进扩展框；不再贴框底。
        val lines = listOf(
            line(0f, 40f, index = 0),
            line(40f, 80f, index = 1),
            line(80f, 120f, index = 2),
        )
        val regions = listOf(
            NoteBlankRegion(0, NoteRegionKind.PARAGRAPH_GAP, Rect(400f, 0f, 690f, 44f), 0, 0),
            NoteBlankRegion(1, NoteRegionKind.PARAGRAPH_GAP, Rect(400f, 44f, 690f, 88f), 1, 0),
        )
        val text = "批".repeat(55)
        val list = noteSlotCandidates(
            ink(text, inkRect = Rect(0f, 80f, 400f, 120f)),
            lines, regions, metrics, sizer, contentLeft = 0f, contentRight = 600f,
        )
        val expanded = list.filter { it.expanded }
        assertEquals("向上链应出一个扩展框候选", 1, expanded.size)
        val c = expanded.single()
        assertTrue("扩展框方向应在上方", c.side.isAboveSlot)
        // 三行框：末行基线 = 推算行（120 − 40 = 80），框顶 = 80 − 基线内缩 − 2 × 行高。
        val est = lines[2].baseline - lines[2].rect.height
        assertEquals(est - metrics.baselineInset - 2 * metrics.lineH, c.rect.top, 0.01f)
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
        val expectedTop = verticalTop(frame, lines[1].baseline, box.lines, box.height, true, metrics)
        assertEquals(expectedTop, c.rect.top, 0.01f)
        assertTrue("扩展框不许越过扩展范围", c.rect.bottom <= frame.bottom + 0.01f)
    }

    @Test
    fun `单行选区不贴行首行末时，侧位扩展框也不留 1rem 通道`() {
        // 2026-12-26 用户定口：串区扩出的框与单区同走这条——原文不贴这一侧行首 / 行末时
        // 只让出最小留白，通道也不记（竞争不再替它占走廊）。
        val (lines, regions) = columnPage()
        val text = "批".repeat(60)
        // 选区只在第 1 行（ink 中心 y=20）；首字距行首 3 字、末字距行末 5 字，两侧都不贴。
        val list = noteSlotCandidates(
            ink(text, charStart = 3, charEnd = 10), lines, regions, metrics, sizer,
            contentLeft = 0f, contentRight = 600f,
        )
        val side = list.filter { it.slotClass == NoteSlotClass.SIDE && it.expanded }
        assertEquals("侧位应有且仅有一个扩展框候选", 1, side.size)
        val c = side.single()
        assertEquals(
            "扩展框只让出最小留白",
            400f + NOTE_MIN_MARGIN_PX,
            c.rect.left,
            0.01f,
        )
        assertEquals("不贴行首 / 行末：通道不记", NoteCorridor(), c.corridor)
    }

    @Test
    fun `多行选区的侧位扩展框仍留 1rem 通道`() {
        // 同一条定口的另一头：只有单行选区删通道，选区跨两行时扩展框照留 1rem。
        val (lines, regions) = columnPage()
        val text = "批".repeat(60)
        // ink 中心 y=40 落在第 1、2 行交界上：两行都算选区行。
        val list = noteSlotCandidates(
            ink(text, inkRect = Rect(0f, 0f, 400f, 80f), charStart = 3, charEnd = 10),
            lines, regions, metrics, sizer, contentLeft = 0f, contentRight = 600f,
        )
        val side = list.filter { it.slotClass == NoteSlotClass.SIDE && it.expanded }
        assertTrue("侧位应有扩展框候选：$side", side.isNotEmpty())
        assertTrue("多行选区的扩展框仍记 1rem 通道", side.all { it.corridor != NoteCorridor() })
    }
}
