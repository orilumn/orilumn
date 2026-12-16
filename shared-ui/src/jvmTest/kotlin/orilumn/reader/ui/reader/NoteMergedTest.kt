package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨区合并成 L 形（`docs/批注空白区与定位-重构方案.md` §3.5）的单元测试。
 *
 * 覆盖：同侧相邻区往下接、另一侧不算同侧（断开就不合并）、跨段间距区排出 L、
 * 超过 4 个行带仍放不下就不生成候选。
 */
class NoteMergedTest {

    private val metrics = NoteMetrics.forBody(16f)
    private val sizer = EstimatedNoteTextSizer

    private fun line(top: Float, bottom: Float, blockId: Int = 0, index: Int = 0) = NoteTextLine(
        rect = Rect(0f, top, 600f, bottom),
        blockId = blockId,
        index = index,
        charFirst = 0,
        charLast = 14,
        baseline = bottom,
    )

    private fun region(
        id: Int,
        kind: NoteRegionKind,
        r: Rect,
        lineIndex: Int,
        blockId: Int = 0,
    ) = NoteBlankRegion(id = id, kind = kind, rect = r, lineIndex = lineIndex, blockId = blockId)

    private fun ink(text: String) = NoteInk(
        annotationId = 1L,
        text = text,
        argb = 0,
        rects = listOf(Rect(100f, 0f, 140f, 40f)),
        charStart = 0,
        charEnd = 14,
    )

    /** 右侧窄区：框左缘从区左界留 [gap]（默认 1em），再扣两侧内缩后一行放得下几个字。 */
    private fun charsPerLine(regionWidth: Float, text: String, gap: Float = metrics.em): Int {
        val maxW = regionWidth - gap
        val inner = maxW - metrics.padX - metrics.rightPadFor(text)
        return (inner / metrics.em).toInt()
    }

    private fun perBand(bandHeight: Float): Int = metrics.lineCapacity(bandHeight)

    private fun rightStrips(count: Int, height: Float = 40f): List<NoteBlankRegion> =
        (0 until count).map { i ->
            region(
                i,
                NoteRegionKind.LINE_SIDE,
                Rect(140f, i * height, 200f, i * height + height),
                lineIndex = i,
            )
        }

    private fun lines(count: Int, height: Float = 40f, blockOf: (Int) -> Int = { it }) =
        (0 until count).map { i -> line(i * height, i * height + height, blockId = blockOf(i), index = i) }

    @Test
    fun `同侧的相邻区往下接，两段首尾相接`() {
        val lines = lines(4)
        val regions = rightStrips(4)
        val seed = "批".repeat(10)
        // 超过单区按最小留白（2px）也能放下的字数，才会真正需要向下并区。
        val need = charsPerLine(60f, seed, NOTE_MIN_MARGIN_PX) * perBand(40f) + 2
        val text = "批".repeat(need)
        val list = noteSlotCandidates(ink(text), lines, regions, metrics, sizer)

        val merged = list.filter { it.segments.isNotEmpty() }
        assertEquals(1, merged.size)
        val c = merged[0]
        assertEquals(NoteSlotClass.SIDE, c.slotClass)
        assertEquals(NoteSide.RIGHT, c.side)
        assertEquals(2, c.segments.size)
        assertEquals("两段吃掉的字加起来就是整句", text.length, c.segments.sumOf { it.chars })
        assertEquals(c.segments.sumOf { it.lines }, c.lines)
        // 首尾相接：第一段下缘 = 第二段上缘。
        assertEquals(c.segments[0].rect.bottom, c.segments[1].rect.top, 0.01f)
        // 每段都落在自己的区里。
        for (seg in c.segments) {
            val region = regions.first { it.id == seg.regionId }
            assertTrue("段不许越过区的左缘", seg.rect.left >= region.rect.left - 0.01f)
            assertTrue("段不许越过区的右缘", seg.rect.right <= region.rect.right + 0.01f)
            assertTrue("段不许越过区的上缘", seg.rect.top >= region.rect.top - 0.01f)
            assertTrue("段不许越过区的下缘", seg.rect.bottom <= region.rect.bottom + 0.01f)
        }
        // 并集 = 各段的外接矩形。
        assertEquals(c.segments[0].rect.top, c.rect.top, 0.01f)
        assertEquals(c.segments.last().rect.bottom, c.rect.bottom, 0.01f)
        assertEquals(c.segments.minOf { it.rect.left }, c.rect.left, 0.01f)
        assertEquals(c.segments.maxOf { it.rect.right }, c.rect.right, 0.01f)
    }

    @Test
    fun `另一侧或断开的区不算同侧，整句放不下就不生成候选`() {
        val lines = lines(2)
        // 第一段在右侧；第二行只有左侧的区（右缘正好贴着选区左缘），与右侧那段横向不重叠。
        val regions = listOf(
            region(0, NoteRegionKind.LINE_SIDE, Rect(140f, 0f, 200f, 40f), lineIndex = 0),
            region(1, NoteRegionKind.LINE_SIDE, Rect(0f, 40f, 100f, 80f), lineIndex = 1),
        )
        val text = "批".repeat(20)
        val list = noteSlotCandidates(ink(text), lines, regions, metrics, sizer)
        assertTrue("断开的区不许拼成一个框", list.isEmpty())
    }

    @Test
    fun `跨过段间距区时第二段变宽，排成 L 形`() {
        val lines = listOf(line(0f, 40f, blockId = 0), line(80f, 120f, blockId = 1, index = 1))
        val regions = listOf(
            region(0, NoteRegionKind.LINE_SIDE, Rect(140f, 0f, 200f, 40f), lineIndex = 0),
            region(1, NoteRegionKind.PARAGRAPH_GAP, Rect(0f, 40f, 600f, 80f), lineIndex = 0),
        )
        val seed = "批".repeat(10)
        // 窄区排满一段（第一段），剩下的比整行区一次能放下的少一点：
        // 整行区单独装不下整句（否则单区候选就够了），并起来刚好。
        val firstChars = charsPerLine(60f, seed) * perBand(40f)
        val gapChars = charsPerLine(600f, seed) * perBand(40f)
        val text = "批".repeat(firstChars + gapChars - 3)
        val list = noteSlotCandidates(ink(text), lines, regions, metrics, sizer)

        val merged = list.filter { it.segments.isNotEmpty() }
        assertEquals("整行区单独装不下、并起来才够", 1, merged.size)
        val c = merged[0]
        assertEquals(2, c.segments.size)
        val narrow = c.segments[0]
        val wide = c.segments[1]
        assertEquals("第二段来自段间距区", 1, wide.regionId)
        // L 的那一横：整行区从页内边起算，比上面那段宽。
        assertEquals(0f, wide.rect.left, 0.01f)
        assertTrue("第二段要比第一段宽", wide.rect.width > narrow.rect.width + 1f)
        assertEquals("段间距区从它的上缘接着排", 40f, wide.rect.top, 0.01f)
        assertTrue(wide.rect.bottom <= 80f + 0.01f)
        assertEquals(text.length, c.segments.sumOf { it.chars })
        assertEquals("并集取两段的最左缘", 0f, c.rect.left, 0.01f)
        // 单区候选不许出现：整行区自己排不下整句。
        assertTrue(list.none { it.segments.isEmpty() && it.regionId == 1 })
    }

    @Test
    fun `超过 4 个行带仍放不下，不生成候选`() {
        val lines = lines(6)
        val regions = rightStrips(6)
        val seed = "批".repeat(10)
        val over = charsPerLine(60f, seed, NOTE_MIN_MARGIN_PX) * perBand(40f) * NOTE_MAX_MERGE_BANDS + 1
        val text = "批".repeat(over)
        val list = noteSlotCandidates(ink(text), lines, regions, metrics, sizer)
        assertTrue("链条有上限，凑不满就不生成合并候选", list.none { it.segments.isNotEmpty() })
    }
}
