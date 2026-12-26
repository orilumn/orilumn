package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 候选分类与名次（`docs/批注空白区与定位-重构方案.md` §3）的单元测试。
 *
 * 只测纯几何：侧位 / 相邻 / 隔行的分类、字数与行数距离、1rem 规则、上下左右与重叠的先后、
 * 基线对齐与「没有锚定行」的贴边。竞争（同区多条）在后边的步骤里测。
 */
class NoteCandidatesTest {

    private val metrics = NoteMetrics.forBody(16f)
    private val unframedMetrics = NoteMetrics(NoteStyle.forBody(16f), framed = false)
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
        openLeft: Boolean = true,
        openRight: Boolean = true,
    ) = NoteBlankRegion(
        id = id,
        kind = kind,
        rect = r,
        lineIndex = lineIndex,
        blockId = blockId,
        openLeft = openLeft,
        openRight = openRight,
    )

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
        m: NoteMetrics = metrics,
    ) = noteSlotCandidates(ink, lines, regions, m, sizer)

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
        // 右侧框左缘 = 区的可见左界（150）+ 1rem；不能只按字墨迹 140 量，否则框会贴到区边。
        assertEquals(150f + metrics.nearGapX, list[0].rect.left, 0.01f)
    }

    @Test
    fun `同为侧位时右侧优先`() {
        // 选区铺满整行：同时贴行首与行末，两侧都获优先且同距，优先档打平，
        // 按 2026-12-19 用户定口仍取右（既有的「同距右优先左」）。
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
        assertEquals(0, list[0].sidePrefRank)
        assertEquals(0, list[0].charDistance)
        assertEquals(NoteSide.LEFT, list[1].side)
        assertEquals(0, list[1].sidePrefRank)
        assertEquals(0, list[1].charDistance)
        // 左侧框右缘 = 区可见右界 100 − 1rem。
        assertEquals(100f - metrics.nearGapX, list[1].rect.right, 0.01f)
    }

    @Test
    fun `侧位之间比字数`() {
        val lines = listOf(line(0f, 40f, charFirst = 0, charLast = 30))
        // 选区首字距行首 3 字（≤5，左侧仍可用）、未贴行末：两侧都不获优先，
        // 按字数距离比，近的先取（2026-12-19 用户定口：只有贴行首 / 行末才优先）。
        val note = ink(rect(300f, 0f, 400f, 40f), charStart = 3, charEnd = 21)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 300f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(400f, 0f, 600f, 40f), lineIndex = 0),
            ),
        )
        assertEquals(NoteSide.LEFT, list[0].side)
        assertEquals(3, list[0].charDistance)
        assertEquals(NoteSide.RIGHT, list[1].side)
        assertEquals(10, list[1].charDistance)
    }

    @Test
    fun `原文首字超过行首 5 个汉字宽度时不生成左侧`() {
        // 2026-12-17 用户定口：左侧资格门槛 5 个汉字宽度——首字距行首 6 字就不用左侧；
        // 恰好 5 字仍使用。右侧不设门槛，照常生成。
        val lines = listOf(line(0f, 40f, charFirst = 0, charLast = 30))
        val regions = listOf(
            region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 300f, 40f), lineIndex = 0),
            region(1, NoteRegionKind.LINE_SIDE, rect(400f, 0f, 600f, 40f), lineIndex = 0),
        )
        val over = candidates(ink(rect(300f, 0f, 400f, 40f), charStart = 6, charEnd = 10), lines, regions)
        assertTrue("首字距行首 6 字，不应生成左侧：$over", over.none { it.side == NoteSide.LEFT })
        assertTrue("右侧照常生成：$over", over.any { it.side == NoteSide.RIGHT })
        val atLimit = candidates(ink(rect(300f, 0f, 400f, 40f), charStart = 5, charEnd = 10), lines, regions)
        assertTrue("首字恰好距行首 5 字，左侧仍使用：$atLimit", atLimit.any { it.side == NoteSide.LEFT })
    }

    @Test
    fun `原文贴行首时左侧优先`() {
        // 2026-12-19 用户定口：只有原文贴行首时左侧优先（贴行末才轮到右侧优先）；
        // 本选区未贴行末，右侧不优先。
        val lines = listOf(line(0f, 40f, charFirst = 0, charLast = 30))
        val note = ink(rect(300f, 0f, 400f, 40f), charStart = 0, charEnd = 2)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 300f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(400f, 0f, 600f, 40f), lineIndex = 0),
            ),
        )
        assertEquals(2, list.size)
        assertEquals(NoteSide.LEFT, list[0].side)
        assertEquals(0, list[0].sidePrefRank)
        assertEquals(0, list[0].charDistance)
        assertEquals(NoteSide.RIGHT, list[1].side)
        assertEquals("右侧偏离 29 字，不获优先档", 6, list[1].sidePrefRank)
        assertEquals(29, list[1].charDistance)
    }

    @Test
    fun `原文贴行末时右侧优先`() {
        // 2026-12-19 用户定口：只有原文贴行末时右侧获硬优先；
        // 哪怕左侧字数距离更近（3 < 8），右侧仍排先——软优先档（2026-12-22）下
        // 左侧偏离 3 字只是软优先档 3，硬优先不论距离压过软优先。
        val lines = listOf(line(0f, 40f, charFirst = 0, charLast = 30))
        val note = ink(rect(300f, 0f, 400f, 40f), charStart = 3, charEnd = 31)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 300f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(400f, 0f, 600f, 40f), lineIndex = 0),
            ),
        )
        assertEquals(2, list.size)
        assertEquals(NoteSide.RIGHT, list[0].side)
        assertEquals(0, list[0].sidePrefRank)
        assertEquals(0, list[0].charDistance)
        assertEquals(NoteSide.LEFT, list[1].side)
        assertEquals("左侧偏离 3 字，软优先档 3", 3, list[1].sidePrefRank)
        assertEquals(3, list[1].charDistance)
    }

    @Test
    fun `右侧不贴行末不获优先，左侧软优先档排先`() {
        // 2026-12-19 用户定口：取消旧「末字偏离行末小于 10 字」门槛，未贴行末就不获硬优先；
        // 2026-12-22 软优先档：左侧偏离 3 字 → 软优先档 3（仍压过相邻 / 隔行），
        // 右侧偏离 8 字（≥6）→ 不获优先档，左侧按档排先（距离同向佐证：3 字 < 8 字）。
        val lines = listOf(line(0f, 40f, charFirst = 0, charLast = 30))
        val note = ink(rect(300f, 0f, 400f, 40f), charStart = 3, charEnd = 23)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 300f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(400f, 0f, 600f, 40f), lineIndex = 0),
            ),
        )
        assertEquals(2, list.size)
        assertEquals(NoteSide.LEFT, list[0].side)
        assertEquals(3, list[0].charDistance)
        assertEquals("左侧偏离 3 字，软优先档", 3, list[0].sidePrefRank)
        assertEquals(NoteSide.RIGHT, list[1].side)
        assertEquals(8, list[1].charDistance)
        assertEquals("右侧偏离 8 字，不获优先档", 6, list[1].sidePrefRank)
    }

    @Test
    fun `软优先档每偏离一字降一档，偏离 6 字起不获优先`() {
        // 2026-12-22 用户定口：档值 = min(偏离字数, 6)。右侧偏离 = 行末字符 − charEnd + 1。
        val lines = listOf(line(0f, 40f, charFirst = 0, charLast = 30))
        fun rightRank(charEnd: Int): Int {
            val note = ink(rect(300f, 0f, 400f, 40f), charStart = 3, charEnd = charEnd)
            val list = candidates(
                note,
                lines,
                listOf(region(0, NoteRegionKind.LINE_SIDE, rect(400f, 0f, 600f, 40f), lineIndex = 0)),
            )
            return list.first { it.side == NoteSide.RIGHT }.sidePrefRank
        }
        assertEquals("偏离 1 字 → 软优先档 1", 1, rightRank(30))
        assertEquals("偏离 3 字 → 软优先档 3", 3, rightRank(28))
        assertEquals("偏离 5 字 → 软优先档 5", 5, rightRank(26))
        assertEquals("偏离 6 字 → 不获优先档", 6, rightRank(25))
        assertEquals("偏离 10 字 → 不获优先档", 6, rightRank(21))
    }

    @Test
    fun `软优先档压过隔行正下，不论距离`() {
        // 2026-12-22 用户定口的后果（明示）：软优先档（偏离 1～5）不论距离压过相邻 /
        // 隔行；偏离 ≥6 不获优先才与隔行同场比远近（见「不获优先的侧位离得远，让位给隔行正下」）。
        // 本例右侧偏离 3 字（软优先档 3、横向整 em = 3 → d=2），下方隔一行 d=1——
        // 旧规则隔行先，新规则侧位按档先。
        val lines = listOf(
            line(0f, 40f, blockId = 0, charFirst = 0, charLast = 30),
            line(80f, 120f, blockId = 1, index = 1, charFirst = 0, charLast = 30),
            line(160f, 200f, blockId = 2, index = 2, charFirst = 0, charLast = 30),
        )
        val note = ink(rect(20f, 0f, 60f, 40f), charStart = 3, charEnd = 28)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(60f, 0f, 600f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 120f, 600f, 160f), lineIndex = 1),
            ),
        )
        assertEquals(2, list.size)
        assertEquals("软优先档侧位不论距离压过隔行正下", NoteSlotClass.SIDE, list[0].slotClass)
        assertEquals(NoteSide.RIGHT, list[0].side)
        assertEquals("右侧偏离 3 字，软优先档", 3, list[0].sidePrefRank)
        assertEquals("横向整 em = 偏离字数", 3, list[0].horizontalEm)
        assertEquals(NoteSlotClass.SKIP_LINE, list[1].slotClass)
        assertEquals(NoteSide.BELOW, list[1].side)
        assertEquals(1, list[1].lineDistance)
    }

    @Test
    fun `右侧放不下只能扩框时右侧优先作废，距离接手`() {
        // 2026-12-17 用户定口修订（优先条件按 12-19 口径：原文贴行末）：右侧获优先；
        // 但右侧是窄缝（宽 100），整句 30 字在单区放不下、要串上下相邻的两个区扩成
        // 扩展框（100×80）才放得下——右侧「放不下（需要合并其他空白区）」→ 右侧优先
        // 作废并让位，左侧排先（右侧虽贴行末、横向 0 字，仍排在让位档之后）。
        val lines = listOf(
            line(0f, 40f, charFirst = 0, charLast = 30),
            line(40f, 80f, index = 1, charFirst = 0, charLast = 30),
        )
        val note = ink(rect(200f, 0f, 300f, 40f), charStart = 3, charEnd = 31, text = "批".repeat(30))
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 200f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(300f, 0f, 400f, 40f), lineIndex = 0),
                region(2, NoteRegionKind.LINE_SIDE, rect(300f, 40f, 400f, 80f), lineIndex = 1),
            ),
        )
        assertEquals(2, list.size)
        assertEquals("右侧放不下、优先作废，距离近的左侧先取", NoteSide.LEFT, list[0].side)
        assertEquals(3, list[0].charDistance)
        assertFalse("左侧应是单区候选", list[0].expanded)
        assertEquals(NoteSide.RIGHT, list[1].side)
        assertTrue("右侧只能靠扩展框落位", list[1].expanded)
        assertEquals(0, list[1].charDistance)
        assertEquals("降档后右侧按不获优先档参与排序", 6, list[1].sidePrefRank)
    }

    @Test
    fun `右侧只能扩框时让位给下方隔一行`() {
        // 2026-12-17 用户定口修订 2（扩展框让位）：右侧单区放不下整句、只能串区扩框时，
        // 扩展框候选不再享受「侧位压过隔行」的类别优先，排到所有相邻 / 隔行之后——
        // 下方隔一行（行 2 的区，正对选区下方、单区放得下整句）先取；扩展框兜底。
        val lines = listOf(
            line(0f, 40f, charFirst = 0, charLast = 30),
            line(40f, 80f, index = 1, charFirst = 0, charLast = 30),
            line(80f, 120f, index = 2, charFirst = 0, charLast = 30),
        )
        val note = ink(rect(200f, 0f, 300f, 40f), charStart = 3, charEnd = 22, text = "批".repeat(30))
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(300f, 0f, 400f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(300f, 40f, 400f, 80f), lineIndex = 1),
                region(2, NoteRegionKind.LINE_SIDE, rect(0f, 80f, 250f, 120f), lineIndex = 2),
            ),
        )
        assertEquals(2, list.size)
        assertEquals("右侧只能扩框 → 让位，下方隔一行先取", NoteSlotClass.SKIP_LINE, list[0].slotClass)
        assertEquals(NoteSide.BELOW, list[0].side)
        assertEquals(1, list[0].lineDistance)
        assertEquals(NoteSide.RIGHT, list[1].side)
        assertTrue("右侧只剩扩展框", list[1].expanded)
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
        // 2026-12-17 口径：相邻 = 隔行数 0（旧口径是行距 1）。
        assertEquals(0, first.lineDistance)
        assertEquals(0, second.lineDistance)
    }

    @Test
    fun `不获优先的侧位离得远，让位给隔行正下`() {
        // 2026-12-19 用户定口：不获优先的侧位与隔行同场按勾股距离比远近。末字距行末
        // 11 字（≥6，右侧不获优先），横向整 em = 11 → d = round(11/2) = 6；段间距区隔一行
        // （d = 1）排先。旧规则侧位压过一切，这里翻盘。
        val lines = listOf(
            line(0f, 40f, blockId = 0),
            line(80f, 120f, blockId = 1, index = 1),
            line(160f, 200f, blockId = 2, index = 2),
        )
        val note = ink(rect(20f, 0f, 60f, 40f), charEnd = 4)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(60f, 0f, 600f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 120f, 600f, 160f), lineIndex = 1),
            ),
        )
        assertEquals(2, list.size)
        assertEquals("不获优先的远侧位让位给隔行正下", NoteSlotClass.SKIP_LINE, list[0].slotClass)
        assertEquals(NoteSide.BELOW, list[0].side)
        assertEquals(1, list[0].lineDistance)
        assertEquals("正下横向压住锚行", 0, list[0].horizontalEm)
        assertEquals(NoteSlotClass.SIDE, list[1].slotClass)
        assertEquals(NoteSide.RIGHT, list[1].side)
        assertEquals("侧位距离 = 横向整 em", 11, list[1].horizontalEm)
        assertEquals("右侧偏离 11 字，不获优先档", 6, list[1].sidePrefRank)
    }

    @Test
    fun `不获优先的侧位让位给相邻角位`() {
        // 2026-12-19 用户定口（相邻优先键已去掉）：角位框贴着锚行选区生成，横向 0
        // （d=0）仍排最前；不获优先的侧位末字距行末 11 字 → 横向整 em = 11 → d = 6，
        // 按距离让位。与「侧位压过相邻」同构，但那条右侧获优先、不论距离排先，
        // 这条不获优先、纯靠距离分先后。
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
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 0, charEnd = 4)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 80f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(150f, 80f, 600f, 120f), lineIndex = 1),
            ),
        )
        assertEquals(3, list.size)
        assertEquals("相邻角位贴住锚行（d=0），压过不获优先的远侧位", NoteSlotClass.ADJACENT, list[0].slotClass)
        assertEquals(NoteSlotClass.ADJACENT, list[1].slotClass)
        assertEquals("不获优先的侧位按距离让位", NoteSlotClass.SIDE, list[2].slotClass)
        assertEquals(NoteSide.RIGHT, list[2].side)
        assertEquals(11, list[2].horizontalEm)
    }

    @Test
    fun `名次距离按勾股平方和直接比，不开根号不取整`() {
        // 2026-12-22 用户定口：d = (横向整em / 2.5)² + (隔行数 + 折行惩罚)²，直接比浮点。
        // 推翻 2026-12-19 的「0.5 进位取整」——取整把远近不同的候选压成同档、交给区序号决胜。
        fun d(horizontalEm: Int, lineDistance: Int) = noteRankDistance(
            NoteSlotCandidate(
                annotationId = 1L,
                regionId = 0,
                rect = Rect.Zero,
                side = NoteSide.RIGHT,
                slotClass = NoteSlotClass.SIDE,
                horizontalEm = horizontalEm,
                lineDistance = lineDistance,
            )
        )
        // 纵向单独：隔 n 行 → d = n²。
        assertEquals("隔 0 行", 0f, d(0, 0), 1e-4f)
        assertEquals("隔 1 行", 1f, d(0, 1), 1e-4f)
        assertEquals("隔 2 行", 4f, d(0, 2), 1e-4f)
        assertEquals("隔 4 行", 16f, d(0, 4), 1e-4f)
        // 横向单独：h em → d = (h / 2.5)²（2026-12-22 由 /2 调大横向优先级）。
        assertEquals("横向 1rem", 0.16f, d(1, 0), 1e-4f)
        assertEquals("横向 2em", 0.64f, d(2, 0), 1e-4f)
        assertEquals("横向 5em = 4", 4f, d(5, 0), 1e-4f)
        // 合成。
        assertEquals("隔 1 行 + 2em", 1.64f, d(2, 1), 1e-4f)
        assertEquals("隔 1 行 + 3em", 2.44f, d(3, 1), 1e-4f)
        // 不再取整打平：旧公式 d(3,1) 与 d(4,0) 都进位成 2；新公式分开，隔 1 行 + 3em 更近。
        assertTrue("隔 1 行 + 3em(2.44) 近于横向 4em(2.56)", d(3, 1) < d(4, 0))
    }

    @Test
    fun `折行惩罚：多折一行等价多隔一行，折进行为在合成之前`() {
        // 2026-12-22 用户定口（所有框都罚）：纵向 = 隔行数 + (折行数 − 1) × NOTE_WRAP_LINE_PENALTY，k=1。
        // 候选默认 expanded=false（单区框）——惩罚不分单区 / 扩展框。
        fun d(horizontalEm: Int, lineDistance: Int, lines: Int) = noteRankDistance(
            NoteSlotCandidate(
                annotationId = 1L,
                regionId = 0,
                rect = Rect.Zero,
                side = NoteSide.LEFT,
                slotClass = NoteSlotClass.SIDE,
                horizontalEm = horizontalEm,
                lineDistance = lineDistance,
                lines = lines,
            )
        )
        // 横向 1rem → dx² = 0.16；纵向 = 隔行 + 折行。
        assertEquals("单行框惩罚为 0：纵向 1", 1.16f, d(1, 1, 1), 1e-4f)
        assertEquals("折 2 行：纵向 1+1=2", 4.16f, d(1, 1, 2), 1e-4f)
        assertEquals("折 4 行：纵向 1+3=4", 16.16f, d(1, 1, 4), 1e-4f)
        assertEquals("折 3 行 + 隔 2 行：纵向 2+2=4", 16f, d(0, 2, 3), 1e-4f)
        assertEquals("折行与隔行同档：隔 2 行（纵向2）= 折 2 行隔 1 行（纵向2）", d(0, 2, 1), d(0, 1, 2))
    }

    @Test
    fun `真机 ch=373「就像」：折行框抬到与单区同距附近，单区凭横向 0 略胜`() {
        // 2026-12-22 用户定口的动机例：折 4 行的框（横向 1rem、隔 1 行）折行惩罚后纵向抬到 4，
        // 与一行放得下的单区（横向 0、隔 4 行，纵向 4）几乎同距；单区横向 0、平方和更小，排前。
        fun candidate(expanded: Boolean, horizontalEm: Int, lineDistance: Int, lines: Int) = NoteSlotCandidate(
            annotationId = 4L,
            regionId = 7,
            regionKind = NoteRegionKind.LINE_SIDE,
            rect = Rect(0f, 0f, 90f, 40f * lines),
            side = NoteSide.LEFT,
            slotClass = NoteSlotClass.SIDE,
            sidePrefRank = 1,
            horizontalEm = horizontalEm,
            lineDistance = lineDistance,
            lines = lines,
            expanded = expanded,
        )
        val wrapped = candidate(expanded = true, horizontalEm = 1, lineDistance = 1, lines = 4)
        val single = candidate(expanded = false, horizontalEm = 0, lineDistance = 4, lines = 1)
        assertEquals("折行框纵向抬到 4：平方和 16.16", 16.16f, noteRankDistance(wrapped), 1e-4f)
        assertEquals("单区基准：平方和 16", 16f, noteRankDistance(single), 1e-4f)
        assertTrue(
            "单区平方和更小（横向 0），排在折行框前",
            noteSlotOrder().compare(single, wrapped) < 0,
        )
    }

    @Test
    fun `真机 ch=373：短行右侧（隔 1 行、横向 7em）凭距离胜正上方（隔 4 行）`() {
        // 2026-12-22 用户定口动机：旧公式把两者都进位成 d=4，靠区序号 3 < 8 让正上方赢，
        // 批注被推离锚点。新公式直接比平方和——短行右侧 8.84 < 正上方 16，距离自己定胜负。
        fun candidate(regionId: Int, horizontalEm: Int, lineDistance: Int, side: NoteSide) = NoteSlotCandidate(
            annotationId = 4L,
            regionId = regionId,
            regionKind = NoteRegionKind.LINE_SIDE,
            rect = Rect.Zero,
            side = side,
            slotClass = NoteSlotClass.SKIP_LINE,
            horizontalEm = horizontalEm,
            lineDistance = lineDistance,
        )
        val rightSide = candidate(regionId = 8, horizontalEm = 7, lineDistance = 1, side = NoteSide.RIGHT)
        val above = candidate(regionId = 3, horizontalEm = 0, lineDistance = 4, side = NoteSide.ABOVE)
        assertEquals("区8 短行右侧平方和 8.84", 8.84f, noteRankDistance(rightSide), 1e-4f)
        assertEquals("区3 正上方平方和 16", 16f, noteRankDistance(above), 1e-4f)
        assertTrue(
            "短行右侧（区8）凭距离排在正上方（区3）之前，不再靠区序号",
            noteSlotOrder().compare(rightSide, above) < 0,
        )
    }

    @Test
    fun `同名次时整段空白优先于行侧，同区类型内单区先于扩展框`() {
        fun candidate(kind: NoteRegionKind, expanded: Boolean, id: Int) = NoteSlotCandidate(
            annotationId = 1L,
            regionId = id,
            regionKind = kind,
            rect = Rect(0f, 0f, 100f, 40f),
            side = NoteSide.BELOW,
            slotClass = NoteSlotClass.SKIP_LINE,
            horizontalEm = 0,
            lineDistance = 1,
            expanded = expanded,
        )
        val order = noteSlotOrder()
        val gapExpanded = candidate(NoteRegionKind.PARAGRAPH_GAP, expanded = true, id = 1)
        val gapSingle = candidate(NoteRegionKind.PARAGRAPH_GAP, expanded = false, id = 2)
        val sideSingle = candidate(NoteRegionKind.LINE_SIDE, expanded = false, id = 3)
        val sideExpanded = candidate(NoteRegionKind.LINE_SIDE, expanded = true, id = 4)
        assertTrue(
            "同名次时整段空白的扩展框仍排在行侧单区前",
            order.compare(gapExpanded, sideSingle) < 0,
        )
        assertTrue(
            "同一区类型内单区先于扩展框（段间距）",
            order.compare(gapSingle, gapExpanded) < 0,
        )
        assertTrue(
            "同一区类型内单区先于扩展框（行侧）",
            order.compare(sideSingle, sideExpanded) < 0,
        )
    }

    @Test
    fun `同名次时段间距区优先于伸进它的行侧区`() {
        // 真机 ch=373：「弹簧」上方同时有上一块末行「去的。」的行侧区（顶得更高、区序号更小）
        // 与两块之间的段间距区，两者同属上方相邻、同横向距离；不按区类型优先，区序号会让
        // 行侧区永远赢，批注仍被摆在上一行字旁边，段间距区形同虚设。
        val lines = listOf(
            line(0f, 40f, blockId = 0),
            line(80f, 120f, blockId = 1, index = 1),
        )
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 600f, 80f), lineIndex = 0),
                region(1, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 80f), lineIndex = 0),
            ),
        )
        val above = list.filter { it.side.isAboveSlot && it.slotClass == NoteSlotClass.ADJACENT }
        assertTrue("上方相邻候选应至少有行侧与段间距两个：$list", above.size >= 2)
        assertEquals("段间距区排在行侧区前", NoteRegionKind.PARAGRAPH_GAP, above[0].regionKind)
        assertEquals(1, above[0].regionId)
        assertTrue("行侧区仍留在候选链里兜底", above.any { it.regionKind == NoteRegionKind.LINE_SIDE })
    }

    @Test
    fun `下方同名次时也优先用段间距区而不是下一行行侧区`() {
        val lines = listOf(
            line(0f, 40f, blockId = 0),
            line(80f, 120f, blockId = 1, index = 1),
        )
        val note = ink(rect(100f, 0f, 140f, 40f), charStart = 5, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 40f, 600f, 120f), lineIndex = 1),
                region(1, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 80f), lineIndex = 0),
            ),
        )
        val below = list.filter { !it.side.isAboveSlot && it.slotClass == NoteSlotClass.ADJACENT }
        assertTrue("下方相邻候选应至少有行侧与段间距两个：$list", below.size >= 2)
        assertEquals("段间距区排在下一行行侧区前", NoteRegionKind.PARAGRAPH_GAP, below[0].regionKind)
        assertEquals(1, below[0].regionId)
    }

    @Test
    fun `隔行先比行数，再比上下`() {
        val lines = (0 until 6).map { i -> line(i * 40f, i * 40f + 40f, blockId = i, index = i) }
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(
                // 选区在第 2 行：上面的区夹着第 1 行 = 隔 1 行，下面的区夹着第 3、4 行 = 隔 2 行
                // （2026-12-17 口径：隔行数 = 区与选区之间夹着的正文行数）。
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 600f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(0f, 200f, 600f, 240f), lineIndex = 5),
            ),
        )
        assertEquals(NoteSlotClass.SKIP_LINE, list[0].slotClass)
        assertEquals(1, list[0].lineDistance)
        assertTrue(list[0].side.isAboveSlot)
        assertEquals(2, list[1].lineDistance)
    }

    @Test
    fun `相邻角位贴住锚行时仍按距离排最前`() {
        val lines = (0 until 5).map { i -> line(i * 40f, i * 40f + 40f, blockId = i, index = i) }
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(
                // 选区在第 2 行：上面的区隔 1 行，下面的区紧挨着。
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 600f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(0f, 120f, 600f, 160f), lineIndex = 3),
            ),
        )
        assertEquals(NoteSlotClass.ADJACENT, list[0].slotClass)
        assertTrue(!list[0].side.isAboveSlot)
        // 相邻优先键已去掉（2026-12-19 用户定口）：角位框贴着锚行选区生成，横向 0
        // （d=0），隔行至少隔一行（d≥1）——排最前是距离序的自然结果，不是类别特权；
        // 角位框离锚行远时会让位（见「相邻角位离得远，让位给隔行正下」）。
        val firstSkip = list.indexOfFirst { it.slotClass == NoteSlotClass.SKIP_LINE }
        assertTrue(firstSkip > 0)
        assertTrue(list.drop(firstSkip).all { it.slotClass == NoteSlotClass.SKIP_LINE })
    }

    @Test
    fun `相邻角位离得远，让位给隔行正下`() {
        // 2026-12-19 用户定口（相邻优先键去掉）：区在选区另一侧时角位框离锚行远——
        // 真机 ch=373「就像」的右下列框离锚行十几个字宽，旧规则类别键仍把它排在隔行
        // 之前。现在同场比远近：角位横向 ≥3 em（d≥2）让位给隔行正下（横向 0，d=1）。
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
                // 区在第 2 行行带、却推到右边：相邻下的角位框左缘 = 区左界 + 1rem，
                // 离锚行选区（100,140）很远。
                region(0, NoteRegionKind.LINE_SIDE, rect(400f, 160f, 600f, 200f), lineIndex = 2),
                // 段间距区在选区下方隔一行：正下横向压住锚行（d=1）。
                region(1, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 200f, 600f, 240f), lineIndex = 2),
            ),
        )
        assertEquals(2, list.size)
        assertEquals("远角位让位给隔行正下", NoteSlotClass.SKIP_LINE, list[0].slotClass)
        assertEquals(NoteSide.BELOW, list[0].side)
        assertEquals(1, list[0].lineDistance)
        assertEquals("正下横向压住锚行", 0, list[0].horizontalEm)
        assertEquals(NoteSlotClass.ADJACENT, list[1].slotClass)
        assertTrue("角位框离锚行远，横向应 ≥3 em：${list[1].horizontalEm}", list[1].horizontalEm >= 3)
    }

    @Test
    fun `两侧通道都压住原文的角位按右上算`() {
        // 2026-12-17 用户定口（取代 12-16「两侧都能错开按左上算」）：批注左侧加 1rem 引线
        // 通道后能与原文在 x 轴上交叠就叫右上，走廊在框左侧；两侧通道都压住原文时按右上记。
        // 长选区正上方的窄框两侧都错得开，按新口径叫右上。
        val lines = listOf(line(0f, 40f, blockId = 0), line(80f, 120f, blockId = 1, index = 1))
        val note = ink(rect(100f, 80f, 300f, 120f), charStart = 5, charEnd = 20)
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 80f), lineIndex = 0)),
        )
        assertTrue("应生成角位候选：$list", list.isNotEmpty())
        assertTrue("两侧通道都交叠时叫右上：${list.map { it.side }}", list.all { it.side == NoteSide.ABOVE_RIGHT })
        for (c in list) {
            assertEquals(
                "右上走廊在框左侧",
                Rect(c.rect.left - metrics.nearGapX, c.rect.top, c.rect.left, c.rect.bottom),
                c.corridor.at(c.rect),
            )
        }
    }

    @Test
    fun `下方窄框左侧通道压住原文按右下算`() {
        // 2026-12-17 真机「拉动弹簧、扭动弹簧、破坏弹簧」（ch=373 id=328）：短框（约 288px）
        // 在长选区（约 655px）下方，旧判据「原文右缘比框右缘突出 ≥1em 才叫左」要求框宽
        // ≥ 选区宽 − 2em 才出得了右下，永远够不着，相邻下方只剩左下候选、批注被挤成正下隔行。
        // 新口径：右偏槽框左侧的 1rem 通道压在原文上 → 右下，引线从框左边横出去扎进原文。
        val lines = listOf(
            line(0f, 40f, blockId = 0),
            line(80f, 120f, blockId = 1, index = 1),
            line(160f, 200f, blockId = 2, index = 2),
        )
        val note = ink(rect(100f, 80f, 300f, 120f), charStart = 5, charEnd = 20)
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 120f, 600f, 160f), lineIndex = 1)),
        )
        assertTrue("应生成角位候选：$list", list.isNotEmpty())
        assertTrue("左侧通道压住原文叫右下：${list.map { it.side }}", list.all { it.side == NoteSide.BELOW_RIGHT })
        for (c in list) {
            assertEquals(
                "右下走廊在框左侧",
                Rect(c.rect.left - metrics.nearGapX, c.rect.top, c.rect.left, c.rect.bottom),
                c.corridor.at(c.rect),
            )
        }
    }

    @Test
    fun `相邻的右上右下留 1rem，右优先左`() {
        val lines = listOf(line(0f, 40f, blockId = 0), line(80f, 120f, blockId = 1, index = 1))
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 80f), lineIndex = 0)),
        )
        assertEquals(2, list.size)
        assertEquals(NoteSide.ABOVE_RIGHT, list[0].side)
        assertEquals(100f + metrics.nearGapX, list[0].rect.left, 0.01f)
        assertEquals(NoteSide.ABOVE_LEFT, list[1].side)
        assertEquals(140f - metrics.nearGapX, list[1].rect.right, 0.01f)
    }

    @Test
    fun `相邻位置一律不生成正上正下，贴行首也不例外`() {
        val lines = listOf(line(0f, 40f, blockId = 0), line(80f, 120f, blockId = 1, index = 1))
        val gap = region(0, NoteRegionKind.PARAGRAPH_GAP, rect(100f, 40f, 140f, 80f), lineIndex = 0)

        // 贴行首（charStart == 行首字）：四个斜角都放不下，相邻位置也不退成正上
        // （2026-12-17 用户定口：正上 / 正下只属于隔行，贴行首 / 行末没有例外）。
        val atStart = candidates(
            ink(rect(100f, 80f, 140f, 120f), charStart = 0, charEnd = 5),
            lines,
            listOf(gap),
        )
        assertTrue("相邻错不开角位就不用这个区，实际：$atStart", atStart.isEmpty())

        // 不在行首 / 行末：同样不生成。
        val middle = candidates(
            ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10),
            lines,
            listOf(gap),
        )
        assertTrue(middle.isEmpty())
    }

    @Test
    fun `正上框左缘对齐选区，整句放不下时贴空白区左界`() {
        // 2026-12-22 用户定口：夹不进时贴**空白区左界**，不贴右界。贴右界会在框左边留出
        // 一段没用的空白，与同页其他批注的左侧 margin 对不上（真机 ch=373「真正」：整句
        // 692 宽、区 152→901.5，夹到右头 219.5、离第 16 行字尾 67.5；「就像」「修复」都贴左界）。
        val lines = listOf(
            NoteTextLine(rect(0f, 0f, 600f, 40f), blockId = 0, index = 0, inkRight = 100f),
            line(40f, 80f, blockId = 1, index = 1),
            NoteTextLine(
                rect(0f, 80f, 600f, 120f), blockId = 2, index = 2,
                charFirst = 0, charLast = 14, inkRight = 500f,
            ),
        )
        // 选区在第 2 行、区在第 0 行 → 隔一行，只有正上；选区左缘 180 紧贴区右界 200。
        val note = ink(rect(180f, 80f, 200f, 120f), charStart = 5, charEnd = 10)

        val tight = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(100f, 0f, 200f, 40f), lineIndex = 0)),
        ).first()
        assertEquals(NoteSlotClass.SKIP_LINE, tight.slotClass)
        assertEquals("整句在选区左缘那儿放不下 → 贴空白区左界", 100f, tight.rect.left, 0.01f)

        val loose = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(100f, 0f, 600f, 40f), lineIndex = 0)),
        ).first()
        assertEquals("放得下 → 对齐选区左缘", 180f, loose.rect.left, 0.01f)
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
    fun `透明框按字墨迹落位，上下透明行距可探出无锚定行区`() {
        // 方案 §2.4：透明框的放不放得下与落位边界只看字墨迹（solidRect），
        // 行盒上下多出来的透明行距允许探出空白区外。
        val m = NoteMetrics(NoteStyle.forBody(16f), framed = false)
        val gapTop = 40f
        val lineHeight = 40f
        // 上方候选：邻行基线 − 行盒高 = 推算基线；框顶 = 推算基线 − 基线内缩。
        val desiredTop = gapTop - m.inkTopInset
        val neighborBaseline = desiredTop + m.baselineInset + lineHeight
        val lines = listOf(
            line(0f, 40f, blockId = 0, baseline = 40f),
            line(60f, 100f, blockId = 1, index = 1, baseline = neighborBaseline),
        )
        val note = ink(rect(100f, 60f, 140f, 100f), charStart = 5, charEnd = 10)
        val list = noteSlotCandidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 60f), lineIndex = 0)),
            m,
            sizer,
        )
        val c = list.first { it.regionKind == NoteRegionKind.PARAGRAPH_GAP && it.side.isAboveSlot }
        assertEquals("基线对齐应允许框顶吃进上透明行距", desiredTop, c.rect.top, 0.01f)
        assertEquals(
            "字墨迹顶贴区上缘",
            gapTop,
            m.solidRect(c.rect, c.lines).top,
            0.01f,
        )
    }

    @Test
    fun `段间距的推算基线探出区外时向上扩框对齐，不被区边夹掉`() {
        // 真机 ch=373 id=320「多小？」几何（透明框）：段间距区高 56.3，一行旁注行盒高 56.85。
        // 按字墨迹高虽能放进单区，推算基线对齐却要求墨迹顶探出 gapTop；上一行右侧的行侧区
        // 纵向与段间距连续，扩成一个矩形框后仍可按推算基线落位。
        val m = NoteMetrics(NoteStyle.forBody(57.22f), framed = false)
        val lines = listOf(
            NoteTextLine(
                rect = rect(125f, 1092f, 493f, 1157f),
                blockId = 184,
                index = 0,
                charFirst = 0,
                charLast = 8,
                baseline = 1140.3f,
                inkTop = 1092f,
                inkBottom = 1157f,
                inkLeft = 127f,
                inkRight = 465f,
            ),
            NoteTextLine(
                rect = rect(125f, 1203f, 1715f, 1268f),
                blockId = 186,
                index = 1,
                charFirst = 0,
                charLast = 40,
                baseline = 1251.3f,
                inkTop = 1213.3f,
                inkBottom = 1260.3f,
                inkLeft = 127f,
                inkRight = 1713f,
            ),
        )
        val regions = listOf(
            NoteBlankRegion(
                id = 0,
                kind = NoteRegionKind.LINE_SIDE,
                rect = rect(465f, 1092f, 1715f, 1213.3f),
                lineIndex = 0,
                blockId = 184,
            ),
            NoteBlankRegion(
                id = 1,
                kind = NoteRegionKind.PARAGRAPH_GAP,
                rect = rect(125f, 1157f, 1715f, 1213.3f),
                lineIndex = 0,
                blockId = 184,
            ),
        )
        val note = NoteInk(
            annotationId = 320L,
            text = "多小？",
            argb = 0,
            rects = listOf(rect(1435.1f, 1203f, 1574.6f, 1268f)),
            charStart = 30,
            charEnd = 33,
        )
        val list = noteSlotCandidates(
            note, lines, regions, m, sizer,
            contentLeft = 125f, contentRight = 1715f,
        )
        val expanded = list.filter { it.regionId == 1 && it.expanded }
        assertTrue("段间距单区基线被夹时应向上扩框：$list", expanded.isNotEmpty())
        assertTrue(
            "扩框后不应再留被夹掉基线的段间距单区候选：$list",
            list.none { it.regionId == 1 && !it.expanded },
        )
        val inferred = lines[1].baseline - lines[1].rect.height
        val expectedTop = inferred - m.baselineInset
        for (c in expanded) {
            assertTrue("扩框方向应在原文上方", c.side.isAboveSlot)
            assertEquals("扩展框按推算行基线落位", expectedTop, c.rect.top, 0.05f)
            assertTrue(
                "字墨迹允许探出段间距区上缘，但不压上一行墨迹",
                m.solidRect(c.rect, c.lines).top >= 1092f - 0.01f,
            )
        }
    }

    @Test
    fun `无锚定行的区推算行够不着时回退贴原文一侧区边`() {
        // 区矮于一个行距：推算基线落在区外，回退旧口径（贴原文一侧），不跳到对侧。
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
    fun `宽段间距里无锚定行的批注按推算行基线落位`() {
        // 2026-12-25 用户定口：段间距宽时，批注最靠近原文的行与推算行（原文行基线
        // 向外推一个行盒高）对齐——不贴原文、也不越过段间距去贴下一段。
        val lines = listOf(
            line(0f, 40f, blockId = 0, baseline = 32f),
            line(100f, 140f, blockId = 1, index = 1, baseline = 132f),
        )
        val above = candidates(
            ink(rect(100f, 100f, 140f, 140f), charStart = 5, charEnd = 10),
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 100f), lineIndex = 0)),
        ).first()
        // 上方：末行基线 = 原文首行基线 − 一个行盒高 = 132 − 40 = 92；框顶 = 92 − 基线内缩。
        val estAbove = 132f - 40f
        assertEquals(estAbove - metrics.baselineInset, above.rect.top, 0.01f)

        val below = candidates(
            ink(rect(100f, 0f, 140f, 40f), charStart = 5, charEnd = 10),
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 100f), lineIndex = 0)),
        ).first()
        // 下方：首行基线 = 原文末行基线 + 一个行盒高 = 32 + 40 = 72。
        val estBelow = 32f + 40f
        assertEquals(estBelow - metrics.baselineInset, below.rect.top, 0.01f)
    }

    @Test
    fun `隔行的段间距候选按区邻行推算基线、推算基线留在区内`() {
        // 2026-12-25 真机日志 id=4 / id=6：区与选区之间夹着正文行（隔行）时，参考行取
        // 选区首 / 末行会把推算基线推出区外、夹取推回区边、基线对齐静默丢失；改取区靠
        // 选区一侧的邻行，推算基线留在区内。
        val lines = listOf(
            line(0f, 40f, blockId = 0, baseline = 32f),
            line(100f, 140f, blockId = 1, index = 1, baseline = 132f),
            line(200f, 240f, blockId = 2, index = 2, baseline = 232f),
        )
        // 区坐在行 0 / 1 之间（lineIndex=0，竖直 [40,100]），选区在行 2：隔行数 = 2 − (0+1) = 1。
        val above = candidates(
            ink(rect(200f, 200f, 240f, 240f), charStart = 5, charEnd = 10),
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 40f, 600f, 100f), lineIndex = 0)),
        ).first()
        // 上方候选的邻行 = 区下缘坐的行 = 行 1；推算 = 132 − 40 = 92，在区 [40,100] 内。
        val est = 132f - 40f
        assertEquals(est - metrics.baselineInset, above.rect.top, 0.01f)

        // 区坐在行 1 / 2 之间（lineIndex=1，竖直 [140,200]），选区在行 0：隔行数 = (1+1) − 0 − 1 = 1。
        val below = candidates(
            ink(rect(0f, 0f, 40f, 40f), charStart = 5, charEnd = 10),
            lines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 140f, 600f, 200f), lineIndex = 1)),
        ).first()
        // 下方候选的邻行 = 区上缘坐的行 = 行 1；推算 = 132 + 40 = 172，在区 [140,200] 内。
        val estBelow = 132f + 40f
        assertEquals(estBelow - metrics.baselineInset, below.rect.top, 0.01f)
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
    fun `可测面时侧位按升部取锚、首行基线落在正文行基线上`() {
        // 模拟可测面：字形盒高 1.18em、升部 0.88em（半行距 0.1em）。
        val em = 10f
        val box = em * 1.18f
        val ascent = em * 0.88f
        val m = NoteMetrics(NoteStyle(fontPx = em), fontBoxPx = box, ascentPx = ascent)
        val lines = listOf(line(0f, 40f, baseline = 100f))
        val note = ink(rect(100f, 0f, 140f, 40f), charStart = 0, charEnd = 15)
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(140f, 0f, 600f, 120f), lineIndex = 0)),
            m,
        )
        val c = list.first { it.anchorLine == 0 }
        // 框顶 = 正文行基线 − (半行距 + 升部)；落墨首行基线 = 框顶 + 半行距 + 升部，
        // 恰等于正文行基线（方案 §3.4）。锚若误用字形盒高（inkH），整体浮高一个降部，此例即红。
        val halfLeading = (em * NOTE_BUBBLE_LINE_RATIO - box) / 2f
        assertEquals(100f - halfLeading - ascent, c.rect.top, 0.01f)
        assertEquals(100f, c.rect.top + halfLeading + ascent, 0.01f)
    }

    @Test
    fun `隔行的上下位置比与原文的横向整 em`() {
        val lines = (0 until 4).map { i -> line(i * 40f, i * 40f + 40f, blockId = i, index = i) }
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(400f, 0f, 600f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(90f, 0f, 300f, 40f), lineIndex = 0),
            ),
        )
        assertEquals(2, list.size)
        // 2026-12-17 口径：横向距离 = 隔开的字数换算整 em；压住锚行（0 em）的排前面。
        assertEquals(1, list[0].regionId)
        assertEquals(0, list[0].horizontalEm)
        assertTrue(list[1].horizontalEm > list[0].horizontalEm)
    }

    @Test
    fun `隔行正下的竖直通道只留框与锚字的横向交集带`() {
        // 真机 2026-12-17 ch=373：长批注的隔行向下扩展框远宽于锚字，旧口径的竖直通道按
        // 框全宽留，一路压进框上方那条行带，把锚行正右的单区候选挤了出去（短批注被赶到
        // 22em 外的页边距）。竖直通道只留框与锚字的横向交集带——引线的竖直落点必在锚字上。
        val lines = listOf(
            line(0f, 40f, blockId = 0, charLast = 20),
            line(80f, 120f, blockId = 1, index = 1, charLast = 20),
            line(160f, 200f, blockId = 2, index = 2, charLast = 20),
            line(240f, 280f, blockId = 3, index = 3, charLast = 20),
        )
        // 锚字在行 2（100→140）；正下隔行的区在行 4，框一行放得下 10 个字、远宽于锚字。
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 8, text = "一二三四五六七八九十")
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(0f, 240f, 600f, 280f), lineIndex = 3)),
        )
        val c = list.single()
        assertEquals(NoteSlotClass.SKIP_LINE, c.slotClass)
        assertTrue("框必须宽于锚字，否则本用例测不到收窄：${c.rect}", c.rect.right > 140.5f)
        assertEquals(
            "竖直通道 = 框与锚字的交集带（100→140），不是框全宽",
            rect(100f, c.rect.top - metrics.em, 140f, c.rect.top),
            c.corridor.at(c.rect),
        )
    }

    @Test
    fun `框与锚字横向不相交时竖直通道退回框全宽`() {
        // 例外支：区整体在锚字右侧，框与锚字横向无交集（引线只能从侧面绕），
        // 通道退回按框全宽留（保守，与旧口径一致）。
        val lines = listOf(
            line(0f, 40f, blockId = 0, charLast = 20),
            line(80f, 120f, blockId = 1, index = 1, charLast = 20),
            line(160f, 200f, blockId = 2, index = 2, charLast = 20),
            line(240f, 280f, blockId = 3, index = 3, charLast = 20),
        )
        val note = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 8, text = "一二三四五六七八九十")
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(300f, 240f, 600f, 280f), lineIndex = 3)),
        )
        val c = list.single()
        // 框左缘 = 锚字左缘 100 夹进区 [300, 600−框宽] → 300。
        assertEquals(300f, c.rect.left, 0.01f)
        assertEquals(
            "无交集 → 通道退回框全宽",
            rect(c.rect.left, c.rect.top - metrics.em, c.rect.right, c.rect.top),
            c.corridor.at(c.rect),
        )
    }

    @Test
    fun `透明框的侧位留白从空白区的可见边界量起`() {
        // 真机「了」：高亮带边 170 比末字墨迹 140 宽，旧逻辑按墨迹量再夹到区边，
        // 结果框边直接贴住高亮带。现在 1rem 从区的可见边界量起，可见字缘离区边正好 1rem。
        val m = NoteMetrics(NoteStyle.forBody(16f), framed = false)
        val lines = listOf(
            NoteTextLine(
                rect = rect(0f, 0f, 600f, 40f),
                inkLeft = 100f,
                inkRight = 140f,
                baseline = 40f,
            ),
        )
        val note = ink(rect(100f, 0f, 140f, 40f), charStart = 5, charEnd = 10)
        val list = noteSlotCandidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(170f, 0f, 600f, 40f), lineIndex = 0)),
            m,
            sizer,
        )
        val right = list.first { it.side == NoteSide.RIGHT }
        assertEquals(170f + m.nearGapX, right.rect.left, 0.01f)
        assertEquals("可见字缘离区边界正好 1rem", 170f + m.sideGap, right.rect.left + m.padX, 0.01f)
        assertEquals(
            "通道落在区边界与框左缘之间",
            Rect(170f, right.rect.top, right.rect.left, right.rect.bottom),
            right.corridor.at(right.rect),
        )
    }

    @Test
    fun `侧位 1rem 放不下整句时压到最小留白，仍优先用本行同侧空白`() {
        // 真机「首次听说」：本行左侧区宽 58，1rem 只够一行 3 个字；压到最小留白后整句一行放得下，
        // 不能因为没有 1rem 就把这条本行侧位丢掉、跑到远处隔行。
        // 选区首字距行首 3 字，在左侧 5 字资格门槛内（2026-12-17 用户定口），左侧照用。
        val lines = listOf(
            NoteTextLine(
                rect = rect(0f, 0f, 600f, 18f),
                charFirst = 0,
                charLast = 14,
                baseline = 18f,
            ),
        )
        val note = ink(rect(100f, 0f, 140f, 18f), charStart = 3, charEnd = 14, text = "首次听说")
        val side = region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 58f, 18f), lineIndex = 0)
        val list = candidates(note, lines, listOf(side))
        val left = list.firstOrNull { it.side == NoteSide.LEFT && it.slotClass == NoteSlotClass.SIDE }
        assertTrue("本行左侧区要生成本行侧位候选：$list", left != null)
        assertEquals("压到最小留白后右缘贴住区右缘 − 2px", 58f - NOTE_MIN_MARGIN_PX, left!!.rect.right, 0.01f)
        assertTrue("框不能越出区左缘", left.rect.left >= 0f - 0.01f)
    }

    @Test
    fun `单行选区不贴行首时行左不留 1rem 通道`() {
        // 2026-12-26 用户定口：那条 1rem 通道是给贴行首 / 行末的原文留的；单行选区、
        // 原文不在行首时，行左批注只让出最小留白，也不再记通道。
        val lines = listOf(line(0f, 40f, charFirst = 0, charLast = 30))
        val note = ink(rect(120f, 0f, 160f, 40f), charStart = 3, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 100f, 40f), lineIndex = 0)),
        )
        val left = list.first { it.side == NoteSide.LEFT && it.slotClass == NoteSlotClass.SIDE }
        assertEquals(
            "行左框右缘 = 区右缘 − 最小留白",
            100f - NOTE_MIN_MARGIN_PX,
            left.rect.right,
            0.01f,
        )
        assertEquals("不贴行首：通道不记", NoteCorridor(), left.corridor)
    }

    @Test
    fun `单行选区不贴行末时行右不留 1rem 通道`() {
        val lines = listOf(line(0f, 40f, charFirst = 0, charLast = 30))
        val note = ink(rect(120f, 0f, 160f, 40f), charStart = 3, charEnd = 10)
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(200f, 0f, 600f, 40f), lineIndex = 0)),
        )
        val right = list.first { it.side == NoteSide.RIGHT && it.slotClass == NoteSlotClass.SIDE }
        assertEquals(
            "行右框左缘 = 区左缘 + 最小留白",
            200f + NOTE_MIN_MARGIN_PX,
            right.rect.left,
            0.01f,
        )
        assertEquals("不贴行末：通道不记", NoteCorridor(), right.corridor)
    }

    @Test
    fun `单行选区贴行首时行左仍留 1rem 通道`() {
        val lines = listOf(line(0f, 40f, charFirst = 0, charLast = 30))
        val note = ink(rect(120f, 0f, 160f, 40f), charStart = 0, charEnd = 5)
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 100f, 40f), lineIndex = 0)),
        )
        val left = list.first { it.side == NoteSide.LEFT && it.slotClass == NoteSlotClass.SIDE }
        assertEquals(100f - metrics.nearGapX, left.rect.right, 0.01f)
        assertEquals(
            "贴行首：通道落在区右缘与框右缘之间",
            Rect(100f - metrics.nearGapX, left.rect.top, 100f, left.rect.bottom),
            left.corridor.at(left.rect),
        )
    }

    @Test
    fun `单行选区贴行末时行右仍留 1rem 通道`() {
        val lines = listOf(line(0f, 40f, charFirst = 0, charLast = 30))
        val note = ink(rect(120f, 0f, 160f, 40f), charStart = 3, charEnd = 31)
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(200f, 0f, 600f, 40f), lineIndex = 0)),
        )
        val right = list.first { it.side == NoteSide.RIGHT && it.slotClass == NoteSlotClass.SIDE }
        assertEquals(200f + metrics.nearGapX, right.rect.left, 0.01f)
        assertEquals(
            "贴行末：通道落在区左缘与框左缘之间",
            Rect(200f, right.rect.top, 200f + metrics.nearGapX, right.rect.bottom),
            right.corridor.at(right.rect),
        )
    }

    @Test
    fun `侧位排除按字墨迹量：行首承与行末全角标点让 advance 盒宽出墨迹时不掐掉本行侧位`() {
        // 真机「力大出奇迹」（ch=373）：选区占满整行，「力」advance 盒左缘比字墨迹左
        // 1px、「！」advance 盒右缘比字墨迹右 31px。区按字墨迹切；侧位排除检查若按
        // 布点墨迹（advance 盒）量，区缘会被误判成「咬进选区」，本行左右侧位全被掐掉，
        // 批注只能落到上一行角位。改按字墨迹同一把尺后，本行左右侧位都要生成。
        val lines = listOf(
            NoteTextLine(
                rect = rect(120f, 0f, 400f, 40f), // 行盒 = advance 盒
                charFirst = 0,
                charLast = 5,
                baseline = 40f,
                inkLeft = 121f,  // 首字墨迹左缘：行盒左缘右 1px
                inkRight = 369f, // 末字墨迹右缘：行盒右缘左 31px
            ),
        )
        val note = NoteInk(
            annotationId = 1L,
            text = "测试",
            argb = 0,
            rects = listOf(rect(120f, 0f, 400f, 40f)),      // 布点墨迹 = advance 盒
            arrowRects = listOf(rect(121f, 0f, 369f, 40f)), // 逐字墨迹（本行并集）
            charStart = 0,
            charEnd = 6,
        )
        val list = candidates(
            note,
            lines,
            listOf(
                // 左区右缘 = 字墨迹左缘（121），伸进 advance 盒左缘（120）以内 1px
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 121f, 40f), lineIndex = 0),
                // 右区左缘 = 字墨迹右缘（369），伸进 advance 盒右缘（400）以内 31px
                region(1, NoteRegionKind.LINE_SIDE, rect(369f, 0f, 600f, 40f), lineIndex = 0),
            ),
        )
        val left = list.firstOrNull { it.side == NoteSide.LEFT && it.slotClass == NoteSlotClass.SIDE }
        val right = list.firstOrNull { it.side == NoteSide.RIGHT && it.slotClass == NoteSlotClass.SIDE }
        assertTrue("本行左侧位要生成（旧口径会被 1px 承掐掉）：$list", left != null)
        assertTrue("本行右侧位要生成（旧口径会被 31px 标点空格掐掉）：$list", right != null)
        assertEquals("左侧框右缘 = 区右缘 − 1rem", 121f - metrics.nearGapX, left!!.rect.right, 0.01f)
        assertEquals("右侧框左缘 = 区左缘 + 1rem", 369f + metrics.nearGapX, right!!.rect.left, 0.01f)
    }

    @Test
    fun `角位右侧留白从区左界量起，右侧空间不够改左上`() {
        val lines = listOf(
            NoteTextLine(
                rect = rect(0f, 0f, 600f, 40f),
                inkLeft = 0f,
                inkRight = 200f,
                baseline = 40f,
            ),
            NoteTextLine(
                rect = rect(0f, 80f, 600f, 120f),
                charFirst = 0,
                charLast = 14,
                baseline = 120f,
            ),
        )
        val shortNote = ink(rect(100f, 80f, 140f, 120f), charStart = 5, charEnd = 10)
        val gap = region(0, NoteRegionKind.PARAGRAPH_GAP, rect(200f, 40f, 600f, 80f), lineIndex = 0)
        val right = candidates(shortNote, lines, listOf(gap)).first()
        assertEquals(NoteSide.ABOVE_RIGHT, right.side)
        // 区左界 200 是上一行末字墨迹缘：框左缘再留 1rem，不贴着上一行字摆。
        assertEquals(200f + metrics.nearGapX, right.rect.left, 0.01f)

        // 窄区里右侧放不下整句时，左上（贴区右界留 1rem）仍可生成，引线改从右侧出。
        val longLines = listOf(
            NoteTextLine(rect = rect(0f, 0f, 600f, 18f), inkLeft = 0f, inkRight = 180f, baseline = 18f),
            NoteTextLine(rect = rect(0f, 38f, 600f, 56f), charFirst = 0, charLast = 14, baseline = 56f),
        )
        val longNote = ink(rect(100f, 38f, 140f, 56f), charStart = 0, charEnd = 7, text = "批".repeat(7))
        val fallback = noteSlotCandidates(
            longNote,
            longLines,
            listOf(region(0, NoteRegionKind.PARAGRAPH_GAP, rect(0f, 18f, 180f, 38f), lineIndex = 0)),
            metrics,
            sizer,
        )
        val left = fallback.firstOrNull { it.side == NoteSide.ABOVE_LEFT }
        assertTrue("右上放不下时左上要能生成：$fallback", left != null)
        assertEquals(140f - metrics.nearGapX, left!!.rect.right, 0.01f)
        assertTrue("左上框不能贴区左界", left.rect.left >= 0f - 0.01f)
    }

    @Test
    fun `跨行选区隔行数两个方向都以首行为尺，同距上方优先`() {
        val lines = (0 until 5).map { i -> line(i * 40f, i * 40f + 40f, blockId = i, index = i) }
        // 选区跨第 2、3 行；上方有第 1 行的相邻区与第 0 行的隔行区，下方有第 4 行的区。
        val note = NoteInk(
            annotationId = 1L,
            text = "想法",
            argb = 0,
            rects = listOf(rect(100f, 80f, 140f, 120f), rect(160f, 120f, 200f, 160f)),
            charStart = 5,
            charEnd = 10,
        )
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 600f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.LINE_SIDE, rect(0f, 40f, 600f, 80f), lineIndex = 1),
                region(2, NoteRegionKind.LINE_SIDE, rect(0f, 160f, 600f, 200f), lineIndex = 4),
            ),
        )
        val aboveAdj = list.first { it.regionId == 1 }
        val belowSkip = list.first { it.regionId == 2 }
        val aboveSkip = list.first { it.regionId == 0 }
        // 2026-12-17 口径：两个方向都以首行（第 2 行）为同一把尺，夹在中间的选区行也算。
        assertEquals("首行上一行 = 隔 0 行", 0, aboveAdj.lineDistance)
        assertEquals(NoteSlotClass.ADJACENT, aboveAdj.slotClass)
        assertEquals("再往上一行 = 隔 1 行", 1, aboveSkip.lineDistance)
        assertEquals("下方的区在第 4 行，夹着选区的第 3 行 = 隔 1 行（不按末行算成 0）", 1, belowSkip.lineDistance)
        assertEquals(NoteSlotClass.SKIP_LINE, belowSkip.slotClass)
        assertTrue("同隔一行时上方排在前", list.indexOf(aboveSkip) < list.indexOf(belowSkip))
        assertTrue("相邻压过隔行", list.indexOf(aboveAdj) < list.indexOf(aboveSkip))
    }

    @Test
    fun `竖直候选横向压住锚行选区，不用整段并集`() {
        val lines = (0 until 4).map { i -> line(i * 40f, i * 40f + 40f, blockId = i, index = i) }
        // 折行选区：首行（第 1 行）选中部分在右 [300,500]，末行（第 2 行）选中部分在左
        // [100,300]；整段并集 [100,500] 比任何一条锚行都宽，横向对齐只认锚行。
        val note = NoteInk(
            annotationId = 1L,
            text = "想法",
            argb = 0,
            rects = listOf(rect(300f, 40f, 500f, 80f), rect(100f, 80f, 300f, 120f)),
            charStart = 5,
            charEnd = 10,
        )
        val list = candidates(
            note,
            lines,
            listOf(
                region(0, NoteRegionKind.LINE_SIDE, rect(0f, 0f, 600f, 40f), lineIndex = 0),
                region(1, NoteRegionKind.PARAGRAPH_GAP, rect(0f, -40f, 600f, 0f), lineIndex = -1),
                region(2, NoteRegionKind.LINE_SIDE, rect(0f, 120f, 600f, 160f), lineIndex = 3),
            ),
        )
        val gap = metrics.nearGapX
        // 上方相邻（区 0）：框左缘 = 首行选区左缘 300 + 1rem，不被末行行首 100 拉走。
        val above = list.first { it.regionId == 0 }
        assertEquals(300f + gap, above.rect.left, 0.01f)
        // 隔行正上（区 1，隔 1 行）：框左缘 = 首行选区左缘 300，不是并集左缘 100。
        val aboveSkip = list.first { it.regionId == 1 }
        assertEquals(300f, aboveSkip.rect.left, 0.01f)
        // 隔行正下（区 2，隔 1 行，只有正下没有角位）：压**末行**选区左缘 100，不是并集右缘 500。
        val below = list.first { it.regionId == 2 }
        assertEquals(NoteSide.BELOW, below.side)
        assertEquals(100f, below.rect.left, 0.01f)
    }

    // ── 远侧墨迹空隙（2026-12-22 用户定口）：有底色 / 边框时，远侧（非出线侧）与遇到的
    //    墨迹之间留 0.5em；空间不足压向 0；透明框与开放边（页边距）不留。近侧仍 1rem。

    private val farGapNote = "这是一条比较长的批注文字" // 12 个全角字：整句宽超过区宽，框会铺满可用宽

    @Test
    fun `有底色时侧位远侧与墨迹留半字空隙`() {
        val m = metrics // framed
        val lines = listOf(line(0f, 40f))
        val note = ink(rect(100f, 0f, 140f, 40f), charStart = 0, charEnd = 15, text = farGapNote)
        val areaRight = 260f
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(140f, 0f, areaRight, 40f), lineIndex = 0, openRight = false)),
        )
        val c = list.first { it.side == NoteSide.RIGHT && !it.expanded }
        // 近侧（出线侧）仍 1rem，不受这条影响。
        assertEquals(140f + m.nearGapX, c.rect.left, 0.01f)
        // 远侧与区右缘的墨迹留 0.5em、不贴住：框按收窄后的宽度折行。
        assertTrue("远侧必须留 0.5em 墨迹空隙：${c.rect}", areaRight - c.rect.right >= m.farInkGap - 0.01f)
        assertTrue(c.rect.right < areaRight - 0.01f)
    }

    @Test
    fun `有底色时远侧空间不足空隙压到零`() {
        val m = metrics
        val lines = listOf(line(0f, 40f))
        val note = ink(rect(100f, 0f, 140f, 40f), charStart = 0, charEnd = 15, text = farGapNote)
        // 区宽按「原宽每行 6 字（12 字折 2 行、容量恰 2 行 → 放得下）；收窄 0.5em 后每行
        // 只 5 字（要 3 行、超容量）→ 兜底回原宽，空隙压向 0。
        val edge = 140f + m.nearGapX
        val areaRight = edge + 6f * m.em + 0.5f * m.farInkGap + m.padTotal
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(140f, 0f, areaRight, 40f), lineIndex = 0, openRight = false)),
        )
        val c = list.first { it.side == NoteSide.RIGHT && !it.expanded }
        assertEquals(edge, c.rect.left, 0.01f)
        assertTrue("空间不足时远侧空隙应压到 0.5em 以下：${c.rect}", areaRight - c.rect.right < m.farInkGap - 0.01f)
    }

    @Test
    fun `透明框远侧不留空隙`() {
        val m = unframedMetrics
        val lines = listOf(line(0f, 40f))
        val note = ink(rect(100f, 0f, 140f, 40f), charStart = 0, charEnd = 15, text = farGapNote)
        val areaRight = 260f
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(140f, 0f, areaRight, 40f), lineIndex = 0, openRight = false)),
            m,
        )
        val c = list.first { it.side == NoteSide.RIGHT && !it.expanded }
        // 透明框 farInkGap = 0：按原宽折行铺满区、贴住区右缘（维持现状）。
        assertTrue(areaRight - c.rect.right < 0.01f)
    }

    @Test
    fun `远侧是页边距时不留空隙`() {
        val m = metrics
        val lines = listOf(line(0f, 40f))
        val note = ink(rect(100f, 0f, 140f, 40f), charStart = 0, charEnd = 15, text = farGapNote)
        val areaRight = 260f
        val list = candidates(
            note,
            lines,
            listOf(region(0, NoteRegionKind.LINE_SIDE, rect(140f, 0f, areaRight, 40f), lineIndex = 0)),
        )
        val c = list.first { it.side == NoteSide.RIGHT && !it.expanded }
        // 开放边（页边距）没有墨迹：不留空隙，按原宽折行贴住区右缘。
        assertTrue(areaRight - c.rect.right < 0.01f)
    }
}
