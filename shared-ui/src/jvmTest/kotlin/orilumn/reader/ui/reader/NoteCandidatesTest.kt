package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 候选分类与名次（`docs/批注空白区与定位-重构方案.md` §3）的单元测试。
 *
 * 只测纯几何：侧位 / 相邻 / 隔行的分类、字数与行数距离、1em 规则、上下左右与重叠的先后、
 * 基线对齐与「没有锚定行」的贴边。竞争（同区多条）与合并在后面的步骤里测。
 */
class NoteCandidatesTest {

    private val metrics = NoteMetrics.forBody(16f)
    private val sizer = EstimatedNoteTextSizer

    private fun rect(left: Float, top: Float, right: Float, bottom: Float) =
        Rect(left, top, right, bottom)

    private fun line(
        top: Float,
        bottom: Float,
        blockId: Int = 0,
        index: Int = 0,
        charFirst: Int = 0,
        charLast: Int = 14,
        baseline: Float = bottom,
    ) = NoteTextLine(
        rect = Rect(0f, top, 600f, bottom),
        blockId = blockId,
        index = index,
        charFirst = charFirst,
        charLast = charLast,
        baseline = baseline,
    )

    private fun region(
        id: Int,
        kind: NoteRegionKind,
        r: Rect,
        lineIndex: Int,
        blockId: Int = 0,
    ) = NoteBlankRegion(id = id, kind = kind, rect = r, lineIndex = lineIndex, blockId = blockId)

    private fun ink(
        r: Rect,
        charStart: Int = -1,
        charEnd: Int = -1,
        text: String = "想法",
    ) = NoteInk(
        annotationId = 1L,
        text = text,
        argb = 0,
        rects = listOf(r),
        charStart = charStart,
        charEnd = charEnd,
    )

    private fun candidates(
        ink: NoteInk,
        lines: List<NoteTextLine>,
        regions: List<NoteBlankRegion>,
    ) = noteSlotCandidates(ink, lines, regions, metrics, sizer)

    @Test
    fun `侧位压过相邻，哪怕字数远得多`() {
        // 这一行的字到 140 为止，150 之后才是空白区（区不会切在字里面）。
        val lines = listOf(
            line(0f, 40f, blockId = 0),
            NoteTextLine(
                Rect(0f, 80f, 600f, 120f),
                blockId = 1,
                index = 1,
                charFirst = 0,
                charLast = 14,
                inkRight = 140f,
            ),
        )
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 0, charEnd = 15)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 80f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(150f, 80f, 600f, 120f), lineIndex = 1),
            ),
        )
        assertTrue(list.isNotEmpty())
        assertEquals(NoteSlotClass.SIDE, list[0].slotClass)
        assertEquals(NoteSide.RIGHT, list[0].side)
        assertTrue(list.any { it.slotClass == NoteSlotClass.ADJACENT })
        // 右侧框左缘 = 字墨迹右缘 + 1em。
        assertEquals(140f + metrics.em, list[0].rect.left, 0.01f)
    }

    @Test
    fun `同为侧位时右侧优先`() {
        val lines = listOf(line(0f, 40f))
        val note = ink(rect(100f, 0f, 140f, 40f), charStart = 0, charEnd = 15)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 100f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(140f, 0f, 600f, 40f), lineIndex = 0),
            ),
        )
        assertEquals(2, list.size)
        assertEquals(NoteSide.RIGHT, list[0].side)
        assertEquals(0, list[0].charDistance)
        assertEquals(NoteSide.LEFT, list[1].side)
        assertEquals(0, list[1].charDistance)
        // 左侧框右缘 = 字墨迹左缘 − 1em。
        assertEquals(100f - metrics.em, list[1].rect.right, 0.01f)
    }

    @Test
    fun `侧位之间比字数`() {
        val lines = listOf(line(0f, 40f, charFirst = 0, charLast = 30))
        // 选区从第 20 字开始、到第 30 字结束：到行首 20 字，到行末 0 字。
        val note = ink(rect(300f, 0f, 400f, 40f), charStart = 20, charEnd = 31)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 300f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(400f, 0f, 600f, 40f), lineIndex = 0),
            ),
        )
        assertEquals(NoteSide.RIGHT, list[0].side)
        assertEquals(0, list[0].charDistance)
        assertEquals(20, list[1].charDistance)
    }

    @Test
    fun `相邻时上方优先`() {
        val lines = listOf(
            line(0f, 40f, blockId = 0),
            line(80f, 120f, blockId = 1, index = 1),
            line(160f, 200f, blockId = 2, index = 2),
        )
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 80f), lineIndex = 0),
                region(1, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 120f, 600f, 160f), lineIndex = 1),
            ),
        )
        val first = list.first()
        val second = list.first { it.side.isAboveSlot != first.side.isAboveSlot }
        assertTrue("第一条应是上方", first.side.isAboveSlot)
        assertTrue("第二条应是下方", !second.side.isAboveSlot)
        assertEquals(NoteSlotClass.ADJACENT, first.slotClass)
        assertEquals(1, first.lineDistance)
    }

    @Test
    fun `隔行先比行数，再比上下`() {
        val lines = (0 until 6).map { i -> line(i * 40f, i * 40f + 40f, blockId = i, index = i) }
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(
                // 选区在第 2 行：上面隔 2 行（第 0 行），下面隔 3 行（第 5 行）。
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 600f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(0f, 200f, 600f, 240f), lineIndex = 5),
            ),
        )
        assertEquals(NoteSlotClass.SKIP_LINE, list[0].slotClass)
        assertEquals(2, list[0].lineDistance)
        assertTrue(list[0].side.isAboveSlot)
        assertEquals(3, list[1].lineDistance)
    }

    @Test
    fun `相邻压过更近的隔行（不做跨类翻盘）`() {
        val lines = (0 until 5).map { i -> line(i * 40f, i * 40f + 40f, blockId = i, index = i) }
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(
                // 选区在第 2 行：上面的区隔 2 行，下面的区紧挨着。
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 600f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(0f, 120f, 600f, 160f), lineIndex = 3),
            ),
        )
        assertEquals(NoteSlotClass.ADJACENT, list[0].slotClass)
        assertTrue(!list[0].side.isAboveSlot)
        // 隔行候选排在所有相邻候选之后（不做跨类翻盘）。
        val firstSkip = list.indexOfFirst { it.slotClass == NoteSlotClass.SKIP_LINE }
        assertTrue(firstSkip > 0)
        assertTrue(list.drop(firstSkip).all { it.slotClass == NoteSlotClass.SKIP_LINE })
    }

    @Test
    fun `相邻的右上右下留 1em，右优先左`() {
        val lines = listOf(line(0f, 40f, blockId = 0), line(80f, 120f, blockId = 1, index = 1))
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 80f), lineIndex = 0)),
        )
        assertEquals(2, list.size)
        assertEquals(NoteSide.ABOVE_RIGHT, list[0].side)
        assertEquals(100f + metrics.em, list[0].rect.left, 0.01f)
        assertEquals(NoteSide.ABOVE_LEFT, list[1].side)
        assertEquals(140f - metrics.em, list[1].rect.right, 0.01f)
    }

    @Test
    fun `错不开 1em 时原文贴行首才允许正上`() {
        val lines = listOf(line(0f, 40f, blockId = 0), line(80f, 120f, blockId = 1, index = 1))
        val gap = region(0, NoteRegionKind.PARAGRAPH_GAP, rect(100f, 40f, 140f, 80f), lineIndex = 0)

        // 贴行首（charStart == 行首字）：四个斜角都放不下，退成正上。
        val atStart = candidates(
            ink(rect(100f, 80f, 140f, 120f), charStart = 0, charEnd = 5),
            lines,
            listOf(gap),
        )
        assertEquals(1, atStart.size)
        assertEquals(NoteSide.ABOVE, atStart[0].side)
        assertEquals(100f, atStart[0].rect.left, 0.01f)

        // 不在行首 / 行末：不许正上，宁可不生成候选。
        val middle = candidates(
            ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10),
            lines,
            listOf(gap),
        )
        assertTrue(middle.isEmpty())
    }

    @Test
    fun `整句放不下的区不生成候选`() {
        val lines = listOf(line(0f, 40f, blockId = 0), line(80f, 120f, blockId = 1, index = 1))
        val list = candidates(
            ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10),
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 30f, 80f), lineIndex = 0)),
        )
        assertTrue(list.isEmpty())
    }

    @Test
    fun `没有锚定行的区贴住靠原文那一侧的区边`() {
        val lines = listOf(
            line(0f, 40f, blockId = 0),
            line(80f, 120f, blockId = 1, index = 1),
            line(160f, 200f, blockId = 2, index = 2),
        )
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val above = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 80f), lineIndex = 0)),
        ).first()
        assertEquals(80f - above.rect.height, above.rect.top, 0.01f)

        val below = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 120f, 600f, 160f), lineIndex = 1)),
        ).first()
        assertEquals(120f, below.rect.top, 0.01f)
    }

    @Test
    fun `侧位按原文行基线对齐首行`() {
        val lines = listOf(line(0f, 40f, baseline = 100f))
        val note = ink(rect(100f, 0f, 140f, 40f), charStart = 0, charEnd = 15)
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(140f, 0f, 600f, 120f), lineIndex = 0)),
        )
        // 区高 40 放得下一行旁注；框顶 = 基线 − (首行字墨迹高 + 顶部内缩)。
        val c = list.first { it.anchorLine == 0 }
        assertEquals(100f - metrics.inkTopInset - metrics.inkH, c.rect.top, 0.01f)
    }

    @Test
    fun `隔行的上下午位置比与原文的 x 轴重叠`() {
        val lines = (0 until 4).map { i -> line(i * 40f, i * 40f + 40f, blockId = i, index = i) }
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(90f, 0f, 300f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 120f, 40f), lineIndex = 0),
            ),
        )
        assertEquals(2, list.size)
        assertTrue(list[0].overlapX > list[1].overlapX)
        assertEquals(0, list[0].regionId)
    }
}
