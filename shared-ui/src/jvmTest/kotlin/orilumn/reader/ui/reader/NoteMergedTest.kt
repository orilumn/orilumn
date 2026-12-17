package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨区合并成 L 形（`docs/批注空白区与定位-重构方案.md` §3.5）的单元测试。
 *
 * 覆盖：同侧相邻区往下接、另一侧不算同侧（断开就不合并）、跨段间距区排出 L、
 * 超过 4 个行带仍放不下就不生成候选；以及竖直位（正上 / 正下）的合并
 * （2026-12-17 用户定口：「放不下 → 先试合并」对所有位置都有效）。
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

        // 竖直位现在也试合并（2026-12-17 定口），候选链里会多出竖直合并候选；
        // 本用例只看侧位合并。
        val merged = list.filter { it.segments.isNotEmpty() && it.slotClass == NoteSlotClass.SIDE }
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

    // ── 竖直位合并（2026-12-17 用户定口：「放不下 → 先试合并」对所有位置都有效）──

    /** 选区落在指定行上的墨迹（横向 100..140，纵向取那一行的行带）。 */
    private fun inkOn(text: String, top: Float, bottom: Float) = NoteInk(
        annotationId = 1L,
        text = text,
        argb = 0,
        rects = listOf(Rect(100f, top, 140f, bottom)),
        charStart = 0,
        charEnd = 14,
    )

    /** 一条行带里（宽 60、高 40）排得下的字数：整句超过它才需要合并。 */
    private fun bandChars(text: String): Int = charsPerLine(60f, text, 0f) * perBand(40f)

    @Test
    fun `正下隔行放不进一条行带，先试向下并区`() {
        // 选区在第 0 行；第 2、3 行各有右侧行带区（隔行 = 正下，没有角位）。
        val lines = lines(4)
        val regions = listOf(
            region(0, NoteRegionKind.LINE_SIDE, Rect(140f, 80f, 200f, 120f), lineIndex = 2),
            region(1, NoteRegionKind.LINE_SIDE, Rect(140f, 120f, 200f, 160f), lineIndex = 3),
        )
        val text = "批".repeat(bandChars("批批批批批批批批批批") + 2)
        val list = noteSlotCandidates(ink(text), lines, regions, metrics, sizer)

        // 单区都放不下；只有第 2 行那条出合并候选（第 3 行下面没有区可接）。
        assertEquals(1, list.size)
        val c = list[0]
        assertTrue("放不下应先试合并", c.segments.isNotEmpty())
        assertEquals(NoteSlotClass.SKIP_LINE, c.slotClass)
        assertEquals(NoteSide.BELOW, c.side)
        assertEquals(1, c.lineDistance)
        assertEquals(2, c.segments.size)
        assertEquals("两段吃掉的字加起来就是整句", text.length, c.segments.sumOf { it.chars })
        assertEquals(c.segments.sumOf { it.lines }, c.lines)
        assertEquals("源段（离原文最近）在最上", 0, c.segments[0].regionId)
        assertEquals(1, c.segments[1].regionId)
        // 首尾相接：源段下缘 = 下一段上缘；每段都落在自己的区里。
        assertEquals(c.segments[0].rect.bottom, c.segments[1].rect.top, 0.01f)
        for (seg in c.segments) {
            val region = regions.first { it.id == seg.regionId }
            assertTrue("段不许越过区的上缘", seg.rect.top >= region.rect.top - 0.01f)
            assertTrue("段不许越过区的下缘", seg.rect.bottom <= region.rect.bottom + 0.01f)
            assertTrue("段不许越过区的左缘", seg.rect.left >= region.rect.left - 0.01f)
            assertTrue("段不许越过区的右缘", seg.rect.right <= region.rect.right + 0.01f)
        }
        // 并集 = 各段的外接矩形；正下的通道是并集上缘朝原文那条 1em（相对框上缘为负）。
        assertEquals(c.segments[0].rect.top, c.rect.top, 0.01f)
        assertEquals(c.segments.last().rect.bottom, c.rect.bottom, 0.01f)
        assertTrue("正下合并要留纵向引线通道", c.corridor.top < 0f && c.corridor.bottom - c.corridor.top > 0f)
    }

    @Test
    fun `正上隔行合并时上面的行带排头部，源段基线对齐排尾巴`() {
        // 选区在第 3 行；第 0、1 行各有右侧行带区（第 1 行那条 = 隔一行正上）。
        val lines = lines(4)
        val regions = listOf(
            region(0, NoteRegionKind.LINE_SIDE, Rect(140f, 0f, 200f, 40f), lineIndex = 0),
            region(1, NoteRegionKind.LINE_SIDE, Rect(140f, 40f, 200f, 80f), lineIndex = 1),
        )
        val text = "批".repeat(bandChars("批批批批批批批批批批") + 2)
        val note = inkOn(text, 120f, 160f)
        val list = noteSlotCandidates(note, lines, regions, metrics, sizer)

        // 单区都放不下；只有第 1 行那条出上行合并候选（第 0 行上面没有区可接）。
        assertEquals(1, list.size)
        val c = list[0]
        assertEquals(NoteSlotClass.SKIP_LINE, c.slotClass)
        assertEquals(NoteSide.ABOVE, c.side)
        assertEquals(1, c.lineDistance)
        assertEquals(2, c.segments.size)
        assertEquals(text.length, c.segments.sumOf { it.chars })
        // 文字从上往下排：上面的行带（区 0）吃头部，源段（区 1）拿尾巴、落在最下。
        assertEquals("头部排在上面的区", 0, c.segments[0].regionId)
        assertEquals("尾巴留给源段", 1, c.segments[1].regionId)
        assertEquals(c.segments.sumOf { it.lines }, c.lines)
        // 源段的框顶对齐自己行带的基线（§3.4 上方批注）；上面的段夹进自己的行带、落在源段上方。
        // 基线对齐把源段压到行带底部时两段之间留出空档，由外轮廓的连接带补上。
        assertTrue("上面的段不许压到源段", c.segments[0].rect.bottom <= c.segments[1].rect.top + 0.01f)
        assertEquals("空档由连接带补进外轮廓", 3, noteOutlinePieces(c.segments.map { it.rect }).size)
        for (seg in c.segments) {
            val region = regions.first { it.id == seg.regionId }
            assertTrue("段不许越过区的上缘", seg.rect.top >= region.rect.top - 0.01f)
            assertTrue("段不许越过区的下缘", seg.rect.bottom <= region.rect.bottom + 0.01f)
        }
        // 正上的通道是并集下缘朝原文那条 1em（在框下缘之外）。
        assertTrue("正上合并要留纵向引线通道", c.corridor.top > 0f && c.corridor.bottom - c.corridor.top > 0f)
    }

    @Test
    fun `上面没有上下连续的区域时，上行合并不成立也不出候选`() {
        val lines = lines(4)
        val regions = listOf(
            // 区 0 的下缘（30）够不到区 1 行带的上缘（40）：上下不连续，不能接。
            region(0, NoteRegionKind.LINE_SIDE, Rect(140f, 0f, 200f, 30f), lineIndex = 0),
            region(1, NoteRegionKind.LINE_SIDE, Rect(140f, 40f, 200f, 80f), lineIndex = 1),
        )
        val note = inkOn("批".repeat(bandChars("批批批批批批批批批批") + 2), 120f, 160f)
        val list = noteSlotCandidates(note, lines, regions, metrics, sizer)
        assertTrue("断链就不合并，单区又放不下：一个候选都不出", list.isEmpty())
    }

    @Test
    fun `整条管道：放不进单区的长批注按合并框落下，不退回小图标`() {
        // 第 0 行整行是字（没有行侧区），选区压在上面；第 1～3 行只有左半有字，
        // 右半各出一条行侧区。100 字的批注任何单区都放不下，只能走相邻角位向下合并。
        val body = 16f
        val lines = (0 until 4).map { i ->
            NoteTextLine(
                rect = Rect(0f, i * 40f, 600f, i * 40f + 40f),
                blockId = 0,
                index = i,
                charFirst = 0,
                charLast = 14,
            )
        }
        val textInk = listOf(
            Rect(10f, 8f, 590f, 32f),
            Rect(100f, 48f, 300f, 72f),
            Rect(100f, 88f, 300f, 112f),
            Rect(100f, 128f, 300f, 152f),
        )
        val notes = listOf(
            NoteInk(
                annotationId = 7L,
                text = "批".repeat(100),
                argb = 0xff3366cc.toInt(),
                rects = listOf(Rect(100f, 8f, 300f, 32f)),
                charStart = 0,
                charEnd = 14,
            ),
        )
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 0f,
            contentRight = 600f,
            contentBottom = 160f,
            pageRight = 600f,
            fontPx = body,
            pageBottom = 160f,
            contentTop = 0f,
        ).single()
        assertFalse("不能退回小图标：$bubble", bubble.compact)
        assertEquals("合并框要带出各段", 2, bubble.segments.size)
        assertEquals("各段吃掉的字加起来就是整句", 100, bubble.segments.sumOf { it.chars })
        assertEquals("两段首尾相接", bubble.segments[0].rect.bottom, bubble.segments[1].rect.top, 0.01f)
        assertEquals(bubble.segments.sumOf { it.lines }, bubble.maxLines)
        assertEquals("点击区沿外轮廓的各块铺", 2, bubble.hitRects.size)
    }
}
