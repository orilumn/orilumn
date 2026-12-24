package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import kotlin.math.abs
import kotlin.math.max
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 距离优先布点（2026-12-07 用户定稿）的单元测试。
 *
 * 这里只测 [NotePlacement.kt] 里的纯几何口径：距离 → 方向 → 1rem 引线走廊 → 折行数，
 * 以及共用空白时的滑动与联合布放。候选生成（空白切分、规则 4 的错开判定）由 `NoteBubblesTest` 覆盖。
 */
class NotePlacementTest {

    private fun rect(left: Float, top: Float, right: Float, bottom: Float) =
        Rect(left, top, right, bottom)

    private fun note(id: Long, ink: Rect = rect(0f, 0f, 40f, 20f)) = NoteInk(
        annotationId = id,
        text = "想法",
        argb = 0xFF000000.toInt(),
        rects = listOf(ink),
    )

    private fun cand(
        id: Long,
        box: Rect,
        free: Rect = rect(0f, 0f, 1000f, 1000f),
        side: NoteSide = NoteSide.BELOW,
        distance: Float = 2f,
        lines: Int = 1,
        corridorEnough: Boolean = true,
        anchor: NoteAnchorGeometry? = null,
        nearCeilX: Float = Float.POSITIVE_INFINITY,
    ) = NoteCandidate(
        annotationId = id,
        rect = box,
        freeRect = free,
        lines = lines,
        complete = true,
        shownChars = 5,
        fixedSide = side,
        ring = 0,
        distance = distance,
        corridorEnough = corridorEnough,
        anchor = anchor,
        nearCeilX = nearCeilX,
    )

    /** 选区 0..40、墨迹上下缘 0 / 20 的锚点几何：给「横向压住原文多少」用。 */
    private val anchor = NoteAnchorGeometry(
        firstInkTop = 0f,
        baseInkBottom = 20f,
        baseRowCenterY = 10f,
        cornerRightX = 30f,
        cornerLeftX = 10f,
        firstGlyphLeft = 0f,
        lastGlyphRight = 40f,
    )

    @Test
    fun `distance beats direction`() {
        val nearRight = cand(1, rect(100f, 0f, 140f, 20f), side = NoteSide.RIGHT, distance = 2f)
        val farAbove = cand(2, rect(100f, 0f, 140f, 20f), side = NoteSide.ABOVE, distance = 9f)
        val ordered = listOf(farAbove, nearRight).sortedWith(notePlacementOrder())
        assertEquals("距离绝对第一，方向不能翻盘", listOf(1L, 2L), ordered.map { it.annotationId })
    }

    @Test
    fun `distance within half a pixel is a tie and direction decides`() {
        val above = cand(1, rect(0f, 0f, 40f, 20f), side = NoteSide.ABOVE, distance = 2.2f)
        val below = cand(2, rect(0f, 0f, 40f, 20f), side = NoteSide.BELOW, distance = 2f)
        val ordered = listOf(below, above).sortedWith(notePlacementOrder())
        assertEquals(
            "0.5px 内算同距，按「上 → 右 → 下 → 左」",
            listOf(NoteSide.ABOVE, NoteSide.BELOW),
            ordered.map { it.side },
        )
    }

    /**
     * 2026-12-12 用户定口「上方与下方空白等高时，上方应优先」（真机「弹簧」）：
     * 上方 17px、下方 15px 这种只差框自己那点内缩的距离算同距，交给方向决胜；
     * 上方真远出一大截（40px）时照样输给下方。
     */
    @Test
    fun `above wins when its visible gap is only slightly farther`() {
        val m = NoteMetrics(NoteStyle(fontPx = 20f), framed = false)
        val src = rect(100f, 100f, 300f, 140f)
        fun rank(side: NoteSide, gap: Float): Float = noteRankDistance(
            solid = if (side == NoteSide.ABOVE) {
                rect(100f, 100f - gap - 40f, 300f, 100f - gap)
            } else {
                rect(100f, 140f + gap, 300f, 140f + gap + 40f)
            },
            inks = listOf(src),
            side = side,
            metrics = m,
            sideOneLine = true,
            retreatLines = 0,
            fallbackLineH = 20f,
        )
        assertTrue(
            "3px 的差是行盒内缩造成的，算同距：上 ${rank(NoteSide.ABOVE, 17f)} < 下 ${rank(NoteSide.BELOW, 15f)}",
            rank(NoteSide.ABOVE, 17f) < rank(NoteSide.BELOW, 15f),
        )
        assertTrue(
            "上方真远 40px 时不能让优惠翻盘",
            rank(NoteSide.ABOVE, 40f) > rank(NoteSide.BELOW, 15f),
        )
    }

    @Test
    fun `one em corridor beats fewer lines and x containment is not a criterion`() {
        val narrow = cand(3, rect(0f, 0f, 40f, 20f), corridorEnough = false)
        val wide = cand(4, rect(0f, 0f, 40f, 20f), corridorEnough = true, lines = 3)
        assertEquals(
            "1rem 走廊够了优先于折行更少",
            listOf(4L, 3L),
            listOf(narrow, wide).sortedWith(notePlacementOrder()).map { it.annotationId },
        )
    }

    @Test
    fun `fewer wrapped lines wins when distance direction and corridor tie`() {
        val three = cand(1, rect(0f, 0f, 40f, 20f), lines = 3)
        val one = cand(2, rect(0f, 0f, 40f, 20f), lines = 1)
        assertEquals(
            "以上都相同才比折行数",
            listOf(2L, 1L),
            listOf(three, one).sortedWith(notePlacementOrder()).map { it.annotationId },
        )
    }

    /**
     * 2026-12-13 用户定口（真机「拉动弹簧」）：上下摆法里，**横向压住原文更多**的格子优先，
     * 哪怕旁边有一格离得更近——框贴着版心右缘、和所选长句一个字的交叠都没有时，读者看不出
     * 它在说哪一段（左边明明还空着）。右侧 / 左侧那一列不在此列，短行右侧取位不受影响。
     */
    @Test
    fun `below box overlapping the selection beats a nearer staggered one`() {
        val note = note(1)
        val nearRight = cand(
            1,
            rect(46f, 22f, 86f, 42f),
            side = NoteSide.BELOW_RIGHT,
            distance = 2f,
            anchor = anchor,
        )
        val under = cand(
            1,
            rect(0f, 60f, 40f, 80f),
            side = NoteSide.BELOW,
            distance = 30f,
            anchor = anchor,
        )
        val placed = placeNotesByDistance(
            notes = listOf(note),
            candidatesByNote = mapOf(1L to listOf(nearRight, under)),
            marginX = 0f,
            marginY = 0f,
            em = 10f,
        )
        assertEquals(
            "横向压住原文的格子要赢过离得近但完全错开的格子",
            under.rect,
            placed.single().candidate.rect,
        )
    }

    /** 两块都压着原文时仍按距离：这条规则只负责「有没有压住」，不翻越距离。 */
    @Test
    fun `distance still decides between boxes that both overlap the selection`() {
        val note = note(1)
        val nearer = cand(
            1,
            rect(0f, 60f, 40f, 80f),
            side = NoteSide.BELOW,
            distance = 6f,
            anchor = anchor,
        )
        val farther = cand(
            1,
            rect(10f, 90f, 50f, 110f),
            side = NoteSide.BELOW,
            distance = 9f,
            anchor = anchor,
        )
        val placed = placeNotesByDistance(
            notes = listOf(note),
            candidatesByNote = mapOf(1L to listOf(farther, nearer)),
            marginX = 0f,
            marginY = 0f,
            em = 10f,
        )
        assertEquals("都压着原文时离得近的先", nearer.rect, placed.single().candidate.rect)
    }

    @Test
    fun `nearer note takes the only shared slot`() {
        val slot = rect(0f, 0f, 40f, 20f)
        val near = cand(1, slot, free = slot, distance = 2f)
        val far = cand(2, slot, free = slot, distance = 30f)
        val placed = placeNotesByDistance(
            notes = listOf(note(1), note(2)),
            candidatesByNote = mapOf(1L to listOf(near), 2L to listOf(far)),
            marginX = 1f,
            marginY = 1f,
            em = 10f,
        )
        assertEquals("只有一格时归离自己原文最近的那条", listOf(1L), placed.map { it.note.annotationId })
    }

    @Test
    fun `overlapping candidates do not both get placed when there is no room`() {
        val a = cand(1, rect(0f, 0f, 40f, 20f), free = rect(0f, 0f, 40f, 20f), distance = 2f)
        val b = cand(2, rect(0f, 0f, 40f, 20f), free = rect(0f, 0f, 40f, 20f), distance = 3f)
        val placed = placeNotesByDistance(
            notes = listOf(note(1), note(2)),
            candidatesByNote = mapOf(1L to listOf(a), 2L to listOf(b)),
            marginX = 1f,
            marginY = 1f,
            em = 10f,
        )
        assertEquals(1, placed.size)
    }

    @Test
    fun `non overlapping candidates both get placed`() {
        val a = cand(1, rect(0f, 0f, 40f, 20f), free = rect(0f, 0f, 40f, 20f), distance = 2f)
        val b = cand(2, rect(60f, 0f, 100f, 20f), free = rect(60f, 0f, 100f, 20f), distance = 3f)
        val placed = placeNotesByDistance(
            notes = listOf(note(1), note(2)),
            candidatesByNote = mapOf(1L to listOf(a), 2L to listOf(b)),
            marginX = 1f,
            marginY = 1f,
            em = 10f,
        )
        assertEquals(2, placed.size)
        assertFalse(
            "两条不能重叠",
            placed[0].candidate.conflicts(placed[1].candidate, 1f, 1f),
        )
    }

    @Test
    fun `slide within blank moves along the band to the nearest free slot`() {
        val free = rect(0f, 0f, 200f, 20f)
        val blocked = cand(2, rect(0f, 0f, 40f, 20f), free = free, distance = 0f)
        val moving = cand(1, rect(0f, 0f, 40f, 20f), free = free)
        val slid = slideWithinBlank(
            c = moving,
            anchors = listOf(rect(0f, 30f, 80f, 50f)),
            placed = listOf(blocked),
            marginX = 1f,
            marginY = 1f,
            em = 10f,
        )
        assertTrue("横带里应能向右滑出一格", slid != null)
        assertEquals("滑到被占格右缘 + 间距", 41f, slid!!.rect.left, 0.5f)
        assertEquals("横向滑动不改纵向位置", 0f, slid.rect.top, 0.5f)
        assertFalse("滑完不能压住已放的那条", slid.conflicts(blocked, 1f, 1f))
        assertEquals(
            "滑动后的名次距离要跟着实际距离走（否则滑到远处还自称贴在原文边上）",
            slid.distance,
            slid.rankDistance,
            0.01f,
        )
    }

    @Test
    fun `slide gives up when the blank cannot hold the box`() {
        val free = rect(0f, 0f, 30f, 20f)
        val c = cand(1, rect(0f, 0f, 40f, 20f), free = free)
        val slid = slideWithinBlank(
            c = c,
            anchors = listOf(rect(0f, 30f, 80f, 50f)),
            placed = emptyList(),
            marginX = 1f,
            marginY = 1f,
            em = 10f,
        )
        assertEquals("空白比框窄时滑不动", null, slid)
    }

    private fun anchorBelow() = NoteAnchorGeometry(
        firstInkTop = 100f,
        baseInkBottom = 130f,
        baseRowCenterY = 115f,
        cornerRightX = 120f,
        cornerLeftX = 200f,
        firstGlyphLeft = 80f,
        lastGlyphRight = 240f,
        glyphs = listOf(rect(80f, 100f, 240f, 130f)),
    )

    @Test
    fun `corner side prefers left when both sides can stagger one em`() {
        val anchor = anchorBelow()
        // 框下沿正好在原文上方，左右两侧都错得开 1rem：按右侧突出记左上。
        assertEquals(NoteSide.ABOVE_LEFT, anchor.sideOf(rect(130f, 70f, 190f, 100f)))
        assertEquals(NoteSide.BELOW_LEFT, anchor.sideOf(rect(130f, 130f, 190f, 160f)))
        // 只有右侧错得开 1rem：右上 / 右下。
        assertEquals(NoteSide.ABOVE_RIGHT, anchor.sideOf(rect(200f, 70f, 260f, 100f)))
        assertEquals(NoteSide.BELOW_RIGHT, anchor.sideOf(rect(200f, 130f, 260f, 160f)))
    }

    /**
     * 2026-12-12 用户定口：正上 / 正下留不满 1rem 的格子直接淘汰。
     * 框比原文宽、原文没有 ≥1rem 的凸出（画不出 L）时，12px 的缝（真机「弹簧」）不成立；
     * 留满 1rem 才放行。
     */
    @Test
    fun `plain above or below box needs one em of vertical gap`() {
        val src = rect(80f, 100f, 240f, 130f)
        val anchor = anchorBelow()
        val snug = rect(70f, 142f, 250f, 162f)   // 离字墨迹 12px
        val roomy = rect(70f, 150f, 250f, 170f)  // 离字墨迹 20px = 1rem
        assertFalse(
            "12px 的缝画不出 1rem 引线，不能落位",
            noteVerticalGapOk(snug, src, 20f, false, anchor, 20f),
        )
        assertTrue(
            "留满 1rem 就成立",
            noteVerticalGapOk(roomy, src, 20f, false, anchor, 20f),
        )
    }

    /** 框整个落在原文右侧：L 的竖段走那条走廊，竖直近侧 2px 就够（规则 4）。 */
    @Test
    fun `staggered box draws an L and does not need the near vertical gap`() {
        val src = rect(80f, 100f, 240f, 130f)
        val staggered = rect(260f, 132f, 430f, 152f)
        assertTrue(
            "整条框在原文一侧，引线改画 L",
            noteVerticalGapOk(staggered, src, 20f, false, anchorBelow(), 20f),
        )
    }

    /**
     * 2026-12-12 真机「拉动弹簧」：错开的框挤在上一条批注与原文之间，框底正好压在字墨迹上
     * （0 空档），L 的横段没有地方走，画出来只剩一个钩子。错开不等于可以贴住。
     */
    @Test
    fun `staggered box touching the ink is rejected`() {
        val src = rect(80f, 100f, 240f, 130f)
        val touching = rect(260f, 130f, 430f, 150f)
        assertFalse(
            "gap = 0 的错开框画不出横段，不能落位",
            noteVerticalGapOk(touching, src, 20f, false, anchorBelow(), 20f),
        )
    }

    /**
     * 2026-12-12 真机「拉动弹簧」：选区很长、批注框窄，框横着压在原文上。此时原文从框两侧
     * 各伸出去一大截，「凸出 ≥ 1rem」为真，但框底下没有横向走廊——L 的竖段无处落脚。
     * 这种框仍要整条 1rem；只有整条框落在原文一侧时才免。
     */
    @Test
    fun `overlapping box still needs one em even when the source protrudes`() {
        val src = rect(80f, 100f, 240f, 130f)
        val snug = rect(100f, 132f, 270f, 152f)
        assertFalse(
            "框压在原文上，凸出再多也不是 L 的走廊",
            noteVerticalGapOk(snug, src, 20f, false, anchorBelow(), 20f),
        )
        val roomy = rect(100f, 150f, 270f, 170f)
        assertTrue(
            "留满 1rem 才成立",
            noteVerticalGapOk(roomy, src, 20f, false, anchorBelow(), 20f),
        )
    }

    /** 原文贴行首 / 行末的页边距例外本来就是 2px 近侧，不受这道门槛约束。 */
    @Test
    fun `margin exception keeps the two pixel placement`() {
        val src = rect(80f, 100f, 240f, 130f)
        val snug = rect(70f, 142f, 250f, 162f)
        assertTrue(
            "页边距 L 是另一条引线路径",
            noteVerticalGapOk(snug, src, 20f, snugMargin = true, anchorBelow(), 20f),
        )
    }

    /**
     * 滑动的横向走廊门槛量到**看得见的边**，与生成端同一把尺子（2026-12-12 统一）：
     * 透明框只让出 0.65em（1em − 0.35em 内缩）；旧滑动端按框边多要 0.35em（1em），
     * 同一条几何生成端活着、滑动端却判死。
     *
     * 几何：横带宽 45（按 2px 外扩后 49，放不下「框 40 + 1rem = 50」、刚好放得下
     * 「框 40 + 0.65em = 46.5」），走廊实量 7px（≥ 0.65em、< 1rem）。
     * 旧尺所有格子都死（返回 null）；新尺 x=105 那格活。
     */
    @Test
    fun `slide corridor is measured to the visible edge like generation`() {
        // bodyPx 显式同 em：本题量的是「量到可见边」的口径，通道宽度按 em=10 调几何。
        val metrics = NoteMetrics(NoteStyle(fontPx = 10f), framed = false, bodyPx = 10f)
        val src = rect(90f, 100f, 140f, 130f)
        val free = rect(100f, 84f, 145f, 96f)
        val c = cand(1, rect(102f, 84f, 142f, 104f), free = free)
        val slid = slideWithinBlank(
            c = c,
            anchors = listOf(src),
            placed = emptyList(),
            marginX = 1f,
            marginY = 1f,
            em = 10f,
            metrics = metrics,
        )
        assertNotNull("可见边走廊口径下应有可放的格子", slid)
        assertEquals("滑到走廊 7px 的那一格", 105f, slid!!.rect.left, 0.5f)
    }

    /**
     * 滑动后的名次与生成端**同一套公式**（2026-12-12 统一）：上方位置扣掉框底那段
     * 看不见的行距（[NoteMetrics.verticalBottomLead]，2026-12-09「弹簧」定口）；
     * 旧滑动端不扣，同一格贴字位置在滑动端被排远一截。
     *
     * 几何：框在原文上方（无锚点、方向固定 ABOVE），竖直只有两格可放——
     * y=82.1（离字墨迹 8px，靠可见边走廊 7px ≥ 0.65em 才进得来）与 y=77.6（12.5px）。
     * 新口径下前者名次 = 8 − 3.9 = 4.1 获胜；旧口径它进不来、只能拿到 12.5 的那格。
     */
    @Test
    fun `slid rank subtracts the invisible bottom lead like generation`() {
        // bodyPx 显式同 em：本题量的是名次公式，通道宽度按 em=10 调几何。
        val metrics = NoteMetrics(NoteStyle(fontPx = 10f), framed = false, bodyPx = 10f)
        val src = rect(80f, 100f, 140f, 130f)
        val free = rect(100f, 78f, 146f, 92f)
        val c = cand(1, rect(105f, 82.1f, 145f, 102.1f), free = free, side = NoteSide.ABOVE)
        val slid = slideWithinBlank(
            c = c,
            anchors = listOf(src),
            placed = emptyList(),
            marginX = 1f,
            marginY = 1f,
            em = 10f,
            metrics = metrics,
        )
        assertNotNull(slid)
        assertEquals("过得了可见边走廊的贴字格应获胜", 82.1f, slid!!.rect.top, 0.5f)
        val solidBottom = 82.1f + metrics.inkTopInset + metrics.inkHeight(1)
        val expected = max(
            0f,
            (100f - solidBottom) - metrics.verticalBottomLead - metrics.em * NOTE_UP_BIAS_EM,
        )
        assertEquals("名次 = 可见空档 − 框底看不见行距 − 上方优惠（与生成端同公式）", expected, slid.rankDistance, 0.01f)
    }

    @Test
    fun `rule 4 rejects a snug box that neither offsets nor keeps one em`() {
        val ink = rect(0f, 100f, 100f, 140f)
        assertFalse(
            "贴着原文（0 空档）、两侧只各凸出 2px ⇒ 画不出引线",
            noteRule4Ok(rect(2f, 80f, 98f, 100f), ink, 10f),
        )
        assertTrue(
            "推到 1rem 外可以画直引线",
            noteRule4Ok(rect(10f, 70f, 90f, 90f), ink, 10f),
        )
        assertTrue(
            "原文凸出框外 1rem ⇒ 竖段落在框外那一侧，贴着放也画得出来",
            noteRule4Ok(rect(10f, 80f, 110f, 100f), ink, 10f),
        )
        assertFalse(
            "框比原文宽（两侧都不凸出）不算错开",
            noteRule4Ok(rect(-5f, 80f, 105f, 100f), ink, 10f),
        )
        assertTrue(
            "原文贴行首 / 行末：引线走页边距那一侧，允许贴着放",
            noteRule4Ok(rect(10f, 80f, 90f, 100f), ink, 10f, snugMargin = true),
        )
    }

    /**
     * 真机 2026-12-11「拉动弹簧」：高亮带 654px 宽，批注 312px 宽，批注整个落在带子里。
     * 旧实现把「框离原文左端 171px」当成「原文在左边凸出 171px」，规则 4 直接放行，
     * 批注就贴着高亮带坐了进去。包含关系不是错开：两侧都没有原文凸出框外。
     */
    @Test
    fun `rule 4 does not treat a box contained in a wide source as staggered`() {
        val ink = rect(686f, 1782.5f, 1340f, 1827.5f)
        val band = rect(686f, 1768f, 1340f, 1836f)
        val box = rect(857f, 1737.6f, 1169f, 1778f)
        assertFalse(
            "框整个在原文里、竖直只差 4.5px：必须按「近侧留 1rem」处理",
            noteRule4Ok(box, ink, 44.1f, srcUnion = band),
        )
        assertTrue(
            "原文右边凸出框外 1rem 以上才是真的错开",
            noteRule4Ok(rect(900f, 1737.6f, 1400f, 1778f), ink, 44.1f, srcUnion = band),
        )
    }

    @Test
    fun `share blank moves a note into the free slot beside the placed one`() {
        val free = rect(0f, 0f, 200f, 20f)
        val n1 = note(1, rect(10f, 20f, 50f, 40f))
        val n2 = note(2, rect(60f, 20f, 100f, 40f))
        val slot = rect(0f, 0f, 40f, 20f)
        val c1 = cand(1, slot, free = free, distance = 2f)
        val c2 = cand(2, slot, free = free, distance = 2f)
        val result = shareBlankNotes(
            notes = listOf(n1, n2),
            choices = listOf(NoteChoice(n1, c1)),
            candidatesByNote = mapOf(1L to listOf(c1), 2L to listOf(c2)),
            marginX = 1f,
            marginY = 1f,
            em = 10f,
        )
        assertEquals("原本没放下的第二条也要共用这块空白", setOf(1L, 2L), result.map { it.note.annotationId }.toSet())
        val byId = result.associateBy { it.note.annotationId }
        val b1 = byId.getValue(1L).candidate
        val b2 = byId.getValue(2L).candidate
        assertFalse("共用空白的两条不能重叠", b1.conflicts(b2, 1f, 1f))
        assertEquals("两条都留在同一块空白里", free, b1.freeRect)
        assertEquals("两条都留在同一块空白里", free, b2.freeRect)
        assertTrue("第二条滑到第一条旁边", abs(b2.rect.left - b1.rect.left) >= 40f)
    }

    /** 规则 6/7（2026-12-07 用户定口）：同距、同一块空白里的争抢，文字多的那条先占。 */
    @Test
    fun `same blank at the same distance goes to the longer note`() {
        val blank = rect(0f, 0f, 200f, 20f)
        val other = rect(0f, 200f, 200f, 300f)
        val short = NoteInk(1, "短", 0, listOf(rect(0f, 20f, 40f, 40f)))
        val long = NoteInk(2, "长".repeat(8), 0, listOf(rect(0f, 40f, 40f, 60f)))
        // 两条的最近去处都是 blank、都离原文 2px，框互相重叠（这块空白只放得下一条）。
        // 短的那条方向名次更好（上 vs 右下）——不看长度就是它先占（真机 313 / 318 的形态）。
        val candidates = mapOf(
            1L to listOf(
                cand(1, rect(0f, 0f, 40f, 19f), free = blank, side = NoteSide.ABOVE, distance = 2f),
                cand(1, rect(0f, 200f, 40f, 219f), free = other, distance = 40f),
            ),
            2L to listOf(
                cand(2, rect(0f, 0f, 190f, 19f), free = blank, side = NoteSide.BELOW_RIGHT, distance = 2f),
                cand(2, rect(0f, 200f, 190f, 219f), free = other, distance = 41f),
            ),
        )
        val placed = placeNotesByDistance(
            notes = listOf(short, long),
            candidatesByNote = candidates,
            marginX = 0f,
            marginY = 0f,
            em = 10f,
        )
        val byId = placed.associateBy { it.note.annotationId }
        assertEquals("长批注拿走这块空白", blank, byId.getValue(2L).candidate.freeRect)
        assertEquals(2f, byId.getValue(2L).candidate.distance, 0.01f)
        assertEquals("短批注退到自己的下一个位置", 40f, byId.getValue(1L).candidate.distance, 0.01f)
    }

    /** 同一块空白只看长度（2026-12-08 用户定口）：长批注先占，即使它比短的那条远。 */
    @Test
    fun `a longer note takes the blank even when the short one is much nearer`() {
        val blank = rect(0f, 0f, 200f, 20f)
        val other = rect(0f, 200f, 200f, 300f)
        val short = NoteInk(1, "短", 0, listOf(rect(0f, 20f, 40f, 40f)))
        val long = NoteInk(2, "长".repeat(8), 0, listOf(rect(0f, 40f, 40f, 60f)))
        // 两条最近的候选都在这块空白里：距离只决定「用不用这块空白」，谁占由内容长度定。
        val candidates = mapOf(
            1L to listOf(
                cand(1, rect(0f, 0f, 40f, 19f), free = blank, side = NoteSide.ABOVE, distance = 2f),
                cand(1, rect(0f, 200f, 40f, 219f), free = other, distance = 40f),
            ),
            2L to listOf(
                cand(2, rect(0f, 0f, 190f, 19f), free = blank, distance = 11f),
                cand(2, rect(0f, 200f, 190f, 219f), free = other, distance = 41f),
            ),
        )
        val placed = placeNotesByDistance(
            notes = listOf(short, long),
            candidatesByNote = candidates,
            marginX = 0f,
            marginY = 0f,
            em = 10f,
        )
        val byId = placed.associateBy { it.note.annotationId }
        assertEquals("长的先占这块空白", blank, byId.getValue(2L).candidate.freeRect)
        assertEquals(11f, byId.getValue(2L).candidate.distance, 0.01f)
        assertEquals("短批注退到自己的下一个位置", 40f, byId.getValue(1L).candidate.distance, 0.01f)
    }

    /**
     * 这块空白一条长、一条短，加起来放不下 ⇒ **内容长的先占**（2026-12-08 用户定口），
     * 不算距离、不算净代价。真机「修复 / 变化」就是这种形态：长批注回到脚边，
     * 短批注退到自己下一个位置。
     */
    @Test
    fun `long note takes back the blank from the short one`() {
        val blank = rect(0f, 0f, 200f, 60f)
        val longElsewhere = rect(0f, 200f, 200f, 300f)
        val shortElsewhere = rect(300f, 200f, 500f, 300f)
        val short = NoteInk(1, "短", 0, listOf(rect(0f, 80f, 40f, 100f)))
        val long = NoteInk(2, "长".repeat(8), 0, listOf(rect(0f, 120f, 40f, 140f)))
        val candidates = mapOf(
            1L to listOf(
                cand(1, rect(0f, 0f, 40f, 40f), free = blank, side = NoteSide.ABOVE, distance = 2f),
                cand(1, rect(300f, 200f, 340f, 240f), free = shortElsewhere, distance = 90f),
            ),
            2L to listOf(
                cand(2, rect(0f, 0f, 190f, 40f), free = blank, side = NoteSide.BELOW, distance = 60f),
                cand(2, rect(0f, 200f, 190f, 240f), free = longElsewhere, distance = 300f),
            ),
        )
        val greedy = placeNotesByDistance(listOf(short, long), candidates, marginX = 0f, marginY = 0f, em = 10f)
        assertEquals(
            "长的在同块空白里先占",
            60f,
            greedy.first { it.note.annotationId == 2L }.candidate.distance,
            0.01f,
        )
        val result = shareBlankNotes(listOf(short, long), greedy, candidates, marginX = 0f, marginY = 0f, em = 10f)
        val byId = result.associateBy { it.note.annotationId }
        assertEquals("长批注拿回这块空白", blank, byId.getValue(2L).candidate.freeRect)
        assertEquals(60f, byId.getValue(2L).candidate.distance, 0.01f)
        assertEquals("短批注退到自己的下一个位置", 90f, byId.getValue(1L).candidate.distance, 0.01f)
    }

    /**
     * 真机「不足以引发质的形变。／变化呢？」（2026-12-09）：两条**都放得进**这块空白，
     * 只是各自最近的那一格重叠 —— 长的先占，短的退到自己下一个位置。
     *
     * 以前这里走「全体最远那条尽量近」的排列：短批注的近格 6px、长批注被挤到同块空白里
     * 更远的一格（还要多折一行），最远那条只有 40px，比「长的占近格、短的退到 90px」
     * （最远 90px）更「均衡」——于是短批注赢。规则 6 不这么算：争同一处时只看内容长度。
     */
    @Test
    fun `longest note keeps the shared spot when both fit in the blank`() {
        val blank = rect(0f, 0f, 300f, 60f)
        val shortElsewhere = rect(380f, 200f, 500f, 280f)
        val short = NoteInk(1, "变化呢", 0, listOf(rect(60f, 80f, 140f, 100f)))
        val long = NoteInk(2, "相邻批注左右留引线空间。", 0, listOf(rect(0f, 60f, 60f, 80f)))
        val candidates = mapOf(
            1L to listOf(
                // 短批注最近的一格：整个落在长批注那一格里面（75% 面积）。
                cand(1, rect(60f, 10f, 140f, 50f), free = blank, side = NoteSide.ABOVE, distance = 6f),
                cand(1, rect(380f, 200f, 460f, 240f), free = shortElsewhere, distance = 90f),
            ),
            2L to listOf(
                cand(2, rect(0f, 0f, 180f, 40f), free = blank, side = NoteSide.BELOW, distance = 11f),
                // 同一块空白里更远的一格：和短批注近格横向错开，两条能并排放得下。
                cand(2, rect(150f, 0f, 290f, 40f), free = blank, distance = 40f),
            ),
        )
        val choices = listOf(
            NoteChoice(long, candidates.getValue(2L)[0]),
            NoteChoice(short, candidates.getValue(1L)[1]),
        )
        val result = shareBlankNotes(
            listOf(short, long),
            choices,
            candidates,
            marginX = 0f,
            marginY = 0f,
            em = 10f,
        )
        val byId = result.associateBy { it.note.annotationId }
        assertEquals(
            "长批注保住自己最近的那格（不该为了让短批注贴近而被推到同块空白更远处）",
            11f,
            byId.getValue(2L).candidate.distance,
            0.01f,
        )
        assertEquals(1, byId.getValue(2L).candidate.lines)
        assertEquals("短批注退到自己下一个位置", 90f, byId.getValue(1L).candidate.distance, 0.01f)
    }

    /** 没有净代价预算（2026-12-08 用户定口）：短批注让位要走多远都不参与，长的照样先占。 */
    @Test
    fun `long note takes the blank even when the short one has to move far`() {
        val blank = rect(0f, 0f, 200f, 60f)
        val longElsewhere = rect(0f, 200f, 200f, 300f)
        val shortElsewhere = rect(300f, 200f, 500f, 300f)
        val short = NoteInk(1, "短", 0, listOf(rect(0f, 80f, 40f, 100f)))
        val long = NoteInk(2, "长".repeat(8), 0, listOf(rect(0f, 120f, 40f, 140f)))
        val candidates = mapOf(
            1L to listOf(
                cand(1, rect(0f, 0f, 40f, 40f), free = blank, side = NoteSide.ABOVE, distance = 2f),
                // 让位要多走 198px，长批注只省下 5px ⇒ 净值 193 远超 3 行高（41.4px）。
                cand(1, rect(300f, 200f, 340f, 240f), free = shortElsewhere, distance = 200f),
            ),
            2L to listOf(
                cand(2, rect(0f, 0f, 190f, 40f), free = blank, side = NoteSide.BELOW, distance = 60f),
                cand(2, rect(0f, 200f, 190f, 240f), free = longElsewhere, distance = 65f),
            ),
        )
        val greedy = placeNotesByDistance(listOf(short, long), candidates, marginX = 0f, marginY = 0f, em = 10f)
        val result = shareBlankNotes(listOf(short, long), greedy, candidates, marginX = 0f, marginY = 0f, em = 10f)
        val byId = result.associateBy { it.note.annotationId }
        assertEquals("长批注先占这块空白", 60f, byId.getValue(2L).candidate.distance, 0.01f)
        assertEquals("短批注退到自己下一个位置", 200f, byId.getValue(1L).candidate.distance, 0.01f)
    }

    /**
     * C 案的边界（真机「弹簧」旁那两条）：长批注自己另有更近的位置，换到这块空白反而更远
     * ⇒ 不换，两条都留在原处。不能因为「它更长」就把贴着自己原文的短批注推开。
     */
    @Test
    fun `long note does not evict a closer short note when it would get farther`() {
        val blank = rect(0f, 0f, 200f, 60f)
        val longBetter = rect(0f, 200f, 200f, 260f)
        val shortElsewhere = rect(300f, 200f, 500f, 260f)
        val short = NoteInk(1, "短", 0, listOf(rect(0f, 80f, 40f, 100f)))
        val long = NoteInk(2, "长".repeat(8), 0, listOf(rect(0f, 120f, 40f, 140f)))
        val candidates = mapOf(
            1L to listOf(
                cand(1, rect(0f, 0f, 40f, 40f), free = blank, side = NoteSide.ABOVE, distance = 2f),
                cand(1, rect(300f, 200f, 340f, 240f), free = shortElsewhere, distance = 90f),
            ),
            2L to listOf(
                cand(2, rect(0f, 0f, 190f, 40f), free = blank, side = NoteSide.BELOW, distance = 60f),
                // 长批注自己最近的格子就在别处（40px），比这块空白（60px）还近。
                cand(2, rect(0f, 200f, 190f, 240f), free = longBetter, distance = 40f),
            ),
        )
        val greedy = placeNotesByDistance(listOf(short, long), candidates, marginX = 0f, marginY = 0f, em = 10f)
        assertEquals("短批注先拿近处那格", 2f, greedy.first { it.note.annotationId == 1L }.candidate.distance, 0.01f)
        assertEquals("长批注先拿自己更近的位置", 40f, greedy.first { it.note.annotationId == 2L }.candidate.distance, 0.01f)
        val result = shareBlankNotes(listOf(short, long), greedy, candidates, marginX = 0f, marginY = 0f, em = 10f)
        val byId = result.associateBy { it.note.annotationId }
        assertEquals("短批注保住近处那格", 2f, byId.getValue(1L).candidate.distance, 0.01f)
        assertEquals("长批注留在自己更近的位置", 40f, byId.getValue(2L).candidate.distance, 0.01f)
    }

    /**
     * 真机 313 / 318（2026-12-11）：短批注被更长的 317 从自己的空白挤出来后，临时落进
     * 313 这块空白；两条一行框只上下错开十几像素，`mostlyOverlapping` 判不成争抢，
     * 穷举两种顺序又都排不下，结果它继续占着这块空白，313 被迫折两行。
     *
     * 修法：整组排不下时，只把「最近的候选就在这块空白里」的批注当主人先排；
     * 「当前落在此、最近候选在别处」的退路批注请回它自己下一个位置（不得多折一行）。
     */
    @Test
    fun `fallback note is evicted from the blank whose owner it blocks`() {
        val blank = rect(0f, 0f, 400f, 70f)
        val shortHome = rect(0f, 200f, 80f, 240f)
        val shortAlt = rect(500f, 0f, 700f, 100f)
        // 短批注最近的家（被另一条更长、也是这块空白主人的 317 占着）
        val occupied = NoteInk(3, "占位", 0, listOf(rect(0f, 320f, 40f, 340f)))
        val occupiedCand = cand(3, rect(0f, 200f, 80f, 240f), free = shortHome, distance = 5f)
        val long = NoteInk(1, "相邻批注左右留引线空间。", 0, listOf(rect(0f, 120f, 60f, 140f)))
        val short = NoteInk(2, "弹性形变", 0, listOf(rect(300f, 140f, 340f, 160f)))
        val longOwn = cand(1, rect(0f, 0f, 380f, 40f), free = blank, side = NoteSide.BELOW, distance = 10f)
        // 和短批注那一格只压住 10px：按 50% 面积门槛判不成争抢。
        val shortInBlank = cand(2, rect(190f, 30f, 270f, 70f), free = blank, side = NoteSide.ABOVE, distance = 30f)
        // 短批注的最近家：另一块空白（被占位批注占着）。
        val shortOwn = cand(2, rect(0f, 200f, 80f, 240f), free = shortHome, distance = 5f)
        // 请出这块空白后可去的位置：右侧那块空白，仍是一行。
        val shortNext = cand(2, rect(500f, 0f, 580f, 40f), free = shortAlt, side = NoteSide.RIGHT, distance = 60f)
        // 长批注被短批注挤走后目前只能折两行的格子（仍在同一块空白里）。
        val longTwoLines = cand(1, rect(0f, 0f, 180f, 70f), free = blank, side = NoteSide.BELOW, distance = 40f, lines = 2)
        val candidates = mapOf(
            1L to listOf(longOwn, longTwoLines),
            2L to listOf(shortOwn, shortInBlank, shortNext),
            3L to listOf(occupiedCand),
        )
        // 当前状态 = 真机：短批注占着长批注的空白，长批注被挤到同块空白里折两行。
        val choices = listOf(
            NoteChoice(long, longTwoLines),
            NoteChoice(short, shortInBlank),
            NoteChoice(occupied, occupiedCand),
        )
        val result = shareBlankNotes(
            notes = listOf(long, short, occupied),
            choices = choices,
            candidatesByNote = candidates,
            marginX = 0f,
            marginY = 0f,
            em = 10f,
        )
        val byId = result.associateBy { it.note.annotationId }
        assertEquals("长批注拿回自己最近的一行格子", 10f, byId.getValue(1L).candidate.distance, 0.01f)
        assertEquals(1, byId.getValue(1L).candidate.lines)
        assertEquals("退路批注请到自己的下一个位置", 60f, byId.getValue(2L).candidate.distance, 0.01f)
        assertEquals(1, byId.getValue(2L).candidate.lines)
        assertEquals("占位批注不动", 5f, byId.getValue(3L).candidate.distance, 0.01f)
    }

    /**
     * C 案（规则 7）：一次让位只挪被这块空白挤到的批注。两条短批注本来放在别处、
     * 长批注去拿这块空白时，它们不该被顺手挪远。
     */
    @Test
    fun `long note takes the blank without moving notes that already sit elsewhere`() {
        val blank = rect(0f, 0f, 200f, 60f)
        val longElsewhere = rect(0f, 400f, 200f, 460f)
        val aElsewhere = rect(300f, 100f, 500f, 160f)
        val bElsewhere = rect(300f, 200f, 500f, 260f)
        val long = NoteInk(1, "长".repeat(8), 0, listOf(rect(0f, 120f, 40f, 140f)))
        val a = NoteInk(2, "短甲", 0, listOf(rect(0f, 200f, 40f, 220f)))
        val b = NoteInk(3, "短乙", 0, listOf(rect(0f, 280f, 40f, 300f)))
        val candidates = mapOf(
            1L to listOf(
                cand(1, rect(0f, 0f, 190f, 40f), free = blank, side = NoteSide.BELOW, distance = 30f),
                cand(1, rect(0f, 400f, 190f, 440f), free = longElsewhere, distance = 200f),
            ),
            2L to listOf(
                cand(2, rect(0f, 0f, 40f, 40f), free = blank, side = NoteSide.ABOVE, distance = 12f),
                cand(2, rect(300f, 100f, 340f, 140f), free = aElsewhere, distance = 20f),
            ),
            3L to listOf(
                // 和短甲在块内抢同一格，所以贪心先把短乙放到别处（80px）。
                cand(3, rect(20f, 0f, 60f, 40f), free = blank, side = NoteSide.ABOVE, distance = 12f),
                cand(3, rect(300f, 200f, 340f, 240f), free = bElsewhere, distance = 80f),
            ),
        )
        val notes = listOf(long, a, b)
        val greedy = placeNotesByDistance(notes, candidates, marginX = 0f, marginY = 0f, em = 10f)
        val greedyById = greedy.associateBy { it.note.annotationId }
        // 贪心：同块空白里长的先占（30px），两条短的各自退到下一个位置。
        assertEquals(30f, greedyById.getValue(1L).candidate.distance, 0.01f)
        assertEquals(20f, greedyById.getValue(2L).candidate.distance, 0.01f)
        assertEquals(80f, greedyById.getValue(3L).candidate.distance, 0.01f)
        val result = shareBlankNotes(notes, greedy, candidates, marginX = 0f, marginY = 0f, em = 10f)
        val byId = result.associateBy { it.note.annotationId }
        assertEquals("长批注拿回这块空白", 30f, byId.getValue(1L).candidate.distance, 0.01f)
        assertEquals("短甲被挤到下一个位置", 20f, byId.getValue(2L).candidate.distance, 0.01f)
        assertEquals("短乙本来就在别处，不顺手挪", 80f, byId.getValue(3L).candidate.distance, 0.01f)
    }

    /**
     * 有序竞争（2026-12-11）：「拉动弹簧」、「变化呢？」与「修复」争同一块空白，
     * 最长的「修复」赢走以后，让位的两条各自按**全部候选**的距离找次优——
     * 不能只在「与这块空白相交」的候选里挑，否则下方（或右侧）另一块空白里更近的位置会被漏掉，
     * 批注被迫退到同一块空白边缘的远处（真机：「拉动弹簧…」下方 11px 的位置被漏，
     * 退到 162px 外，还挤掉了「变化呢？」右侧的行）。
     */
    @Test
    fun `pushed note takes its own next best spot outside the blank`() {
        val blank = rect(0f, 0f, 400f, 40f)
        val below = rect(0f, 200f, 200f, 300f)
        val short = NoteInk(1, "短", 0, listOf(rect(60f, 60f, 100f, 80f)))
        val long = NoteInk(2, "长".repeat(8), 0, listOf(rect(0f, 40f, 60f, 60f)))
        val candidates = mapOf(
            1L to listOf(
                // 最近一格整个落在长批注那一格里：两条争的是同一处。
                cand(1, rect(10f, 5f, 50f, 38f), free = blank, side = NoteSide.ABOVE, distance = 2f),
                // 下方另一块空白里的次优位置：比同块空白里剩下的那一格近得多。
                cand(1, rect(0f, 200f, 40f, 238f), free = below, distance = 10f),
                // 同一块空白里还空着、但离原文很远的边缘格。
                cand(1, rect(200f, 0f, 240f, 33f), free = blank, side = NoteSide.ABOVE, distance = 40f),
            ),
            2L to listOf(
                cand(2, rect(0f, 4f, 190f, 39f), free = blank, side = NoteSide.BELOW, distance = 4f),
                cand(2, rect(0f, 200f, 190f, 239f), free = below, distance = 300f),
            ),
        )
        val notes = listOf(short, long)
        val greedy = placeNotesByDistance(notes, candidates, marginX = 0f, marginY = 0f, em = 10f)
        val result = shareBlankNotes(notes, greedy, candidates, marginX = 0f, marginY = 0f, em = 10f)
        val byId = result.associateBy { it.note.annotationId }
        assertEquals("长批注赢走这块空白", 4f, byId.getValue(2L).candidate.distance, 0.01f)
        assertEquals("让位的那条去自己全部候选里的次优（下方 10px）", 10f, byId.getValue(1L).candidate.distance, 0.01f)
        assertEquals(below, byId.getValue(1L).candidate.freeRect)
    }

    /**
     * 共用一块空白时，**压在原文脚下**的那一格先给这条批注自己（2026-12-13 用户定口）：
     * 借这块空白落脚、离自己原文更近的另一条改到旁边，不能把长批注挤到版心右缘
     * （真机「拉动弹簧」：328 的框被 329 挤到最右，和所选长句一个字都不交叠）。
     *
     * 这块空白高 20、竖直门槛 10：贴着原文的框永远留不出 1rem，只有候选表里那一格
     * （横向压住原文、竖缝只有 3px）能让它坐在原文正下方；按纯距离均衡，短批注的近位会把
     * 这一格占掉，长批注只能滑到空白右端（不在原文横向范围里）。
     */
    @Test
    fun `shared blank keeps the note over its own source before the nearer slot`() {
        val blank = rect(50f, 0f, 400f, 20f)
        val long = NoteInk(1, "想法", 0, listOf(rect(0f, -23f, 200f, -3f)))
        val short = NoteInk(2, "想法", 0, listOf(rect(0f, 0f, 40f, 20f)))
        val longAnchor = NoteAnchorGeometry(
            firstInkTop = -23f,
            baseInkBottom = -3f,
            baseRowCenterY = -13f,
            cornerRightX = 20f,
            cornerLeftX = 180f,
            firstGlyphLeft = 0f,
            lastGlyphRight = 200f,
        )
        val overOwn = cand(1, rect(90f, 0f, 190f, 19f), free = blank, distance = 20f, anchor = longAnchor)
        // 长批注当前被挤到空白最右端：横向完全不在自己原文的范围里。
        val pushedRight = cand(1, rect(300f, 0f, 400f, 19f), free = blank, distance = 250f, anchor = longAnchor)
        val near = cand(2, rect(55f, 0f, 95f, 19f), free = blank, side = NoteSide.RIGHT, distance = 15f)
        val far = cand(2, rect(310f, 0f, 350f, 19f), free = blank, side = NoteSide.RIGHT, distance = 250f)
        val result = shareBlankNotes(
            notes = listOf(long, short),
            // 现状：纯按距离均衡，短批注占住近位，长批注被挤到空白最右端。
            choices = listOf(NoteChoice(long, pushedRight), NoteChoice(short, near)),
            candidatesByNote = mapOf(1L to listOf(overOwn), 2L to listOf(near, far)),
            marginX = 0f,
            marginY = 0f,
            em = 10f,
            minVerticalGap = 10f,
        )
        val byId = result.associateBy { it.note.annotationId }
        val a = byId.getValue(1L).candidate
        val b = byId.getValue(2L).candidate
        assertEquals("长批注拿回自己原文脚下那一格", rect(90f, 0f, 190f, 19f), a.rect)
        assertTrue(
            "短批注让到这一格右边（实际 ${b.rect.left}），不再把长批注挤出去",
            b.rect.left >= 190f - 0.01f,
        )
    }

    /**
     * 真机「就像 / 尝试」（2026-12-14）：长批注（「就像」，17 字）最近的格子与短批注（「尝试」，
     * 6 字）的近位重叠，长的应当先占；短批注让到别处后，「长的先占」这个方案就该定下来。
     *
     * 退路方案（把组员互相错开、让最委屈的那条尽量近）不能反过来把长的推回空白右端：
     * 两条都放得下时，短批注挪到别处虽然更「均衡」，仍要先满足长度规则。真机「尝试」占着近位、
     * 「就像」被挤到版心右缘，就是这一步被退路方案的均衡分翻了盘；借地方的第三条批注一直
     * 落在这块空白上，两遍处理这块空白时退路方案都重算一次，于是两遍都回到同一处。
     *
     * 坐标取自真机日志；两条距离按现场关系取值（短批注以这块空白为最近、第三条以别处为家），
     * 不是为了复刻原始数值——长度规则只看「谁以这块空白为近位」，与距离大小无关。
     */
    @Test
    fun `longest note keeps the contested slot when a fallback is evicted`() {
        val blank = rect(561f, 1285f, 1816.3f, 1363f)
        val rightBlank = rect(1163f, 1147f, 1816.3f, 1363f)
        val upperBlank = rect(188f, 1152f, 1816.3f, 1225f)
        val long = NoteInk(322, "x轴要加权重，否则太容易隔行了。", 0, listOf(rect(358.9f, 1423f, 451.7f, 1492f)))
        val short = NoteInk(324, "加个批注看看", 0, listOf(rect(309.5f, 1285f, 401.5f, 1354f)))
        val fallback = NoteInk(320, "多小？", 0, listOf(rect(1528.5f, 1354f, 1668.2f, 1423f)))

        val longHere = cand(322, rect(589.4f, 1297.5f, 1363.9f, 1363f), free = blank, distance = 180.15f)
        val longRight = cand(322, rect(1191.4f, 1231.9f, 1794.5f, 1363f), free = rightBlank, distance = 500f, lines = 2)
        val shortHere = cand(324, rect(589.4f, 1286.7f, 911.6f, 1352.3f), free = blank, side = NoteSide.RIGHT, distance = 204.5f, nearCeilX = 911.6f)
        val shortElsewhere = cand(324, rect(216.9f, 1159.5f, 539.1f, 1225f), free = upperBlank, side = NoteSide.ABOVE, distance = 350f)
        val borrowed = cand(320, rect(1438.6f, 1297.2f, 1602.2f, 1362.7f), free = rightBlank, distance = 400f)
        val ownHome = cand(320, rect(1516.5f, 1159.5f, 1680.2f, 1225f), free = upperBlank, distance = 500f)

        val result = shareBlankNotes(
            notes = listOf(long, short, fallback),
            // 现状：短批注占着近位，长批注被挤到版心右缘，借地方的第三条压在这块空白上。
            choices = listOf(
                NoteChoice(short, shortHere),
                NoteChoice(long, longRight),
                NoteChoice(fallback, borrowed),
            ),
            candidatesByNote = mapOf(
                322L to listOf(longHere, longRight),
                324L to listOf(shortHere, shortElsewhere),
                320L to listOf(borrowed, ownHome),
            ),
            marginX = 4.75f,
            marginY = 4.75f,
            em = 47.5f,
            minVerticalGap = 47.5f,
        )
        val byId = result.associateBy { it.note.annotationId }
        assertEquals("长批注先占争抢的那一格", longHere.rect, byId.getValue(322L).candidate.rect)
        assertTrue(
            "短批注让开近位（实际 ${byId.getValue(324L).candidate.rect}）",
            byId.getValue(324L).candidate.rect != shortHere.rect,
        )
    }
}
