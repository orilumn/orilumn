package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 单区竞争与区内排列（`docs/批注空白区与定位-重构方案.md` §4）的单元测试。
 *
 * 覆盖：全部放得下时选引线距离之和最短的安排（不按长短抢位）、放不下时先取最多条数再长优先、
 * 2 条 / 3 条的同时放下、竖排 / 横排互不重叠；
 * 同一片空白区的候选（含跨区扩展框与相撞的相邻行带候选）合并一起排，
 * 以及竞争输掉的那条删掉第一格、后面的候选依次顶上来。
 */
class NoteCompetitionTest {

    private val metrics = NoteMetrics.forBody(16f)

    private fun region(
        id: Int = 0,
        kind: NoteRegionKind = NoteRegionKind.LINE_SIDE,
        rect: Rect,
        lineIndex: Int = 0,
    ) = NoteBlankRegion(id = id, kind = kind, rect = rect, lineIndex = lineIndex, blockId = 0)

    private fun candidate(
        id: Long,
        rect: Rect,
        side: NoteSide = NoteSide.RIGHT,
        regionId: Int = 0,
    ): NoteSlotCandidate =
        NoteSlotCandidate(
            annotationId = id,
            regionId = regionId,
            rect = rect,
            side = side,
            slotClass = if (rect.top < 0f) NoteSlotClass.ADJACENT else NoteSlotClass.SIDE,
        )

    private fun claim(
        id: Long,
        textLength: Int,
        c: NoteSlotCandidate,
        sourceTop: Float = 0f,
        sourceLeft: Float = 0f,
        sourceRects: List<Rect> = emptyList(),
    ) = NoteRegionClaim(
        annotationId = id,
        textLength = textLength,
        candidate = c,
        sourceTop = sourceTop,
        sourceLeft = sourceLeft,
        sourceRects = sourceRects,
    )

    private fun pack(region: NoteBlankRegion, vararg claims: NoteRegionClaim) =
        packNoteRegion(region, claims.toList(), metrics)

    @Test
    fun `透明框按字墨迹高放进矮段间距区，带框仍按整行行盒`() {
        // 真机 ch=373：段间距区高 56.3（按字墨迹高 39.15 收进区表），透明框一行仍是整行行盒
        // 56.9；若按框高判放不下，段间距候选会被整条筛掉，批注只能退回上一行行侧区。
        val body = 57.22f
        val unframed = NoteMetrics(NoteStyle.forBody(body), framed = false)
        val framed = NoteMetrics(NoteStyle.forBody(body), framed = true)
        val area = region(kind = NoteRegionKind.PARAGRAPH_GAP, rect = Rect(0f, 1157f, 1800f, 1213.3f))
        val c = candidate(
            1L,
            Rect(100f, 1213.3f - unframed.lineH, 700f, 1213.3f),
            side = NoteSide.ABOVE,
        )
        val placed = packNoteRegion(area, listOf(claim(1L, 10, c)), unframed)
        assertEquals("透明框应按字墨迹高放下", 1, placed.size)
        assertEquals("框高仍是整行行盒，不缩成字墨迹", unframed.lineH, placed[0].rect.height, 0.01f)
        val solid = unframed.solidRect(placed[0].rect, 1)
        assertTrue("字墨迹要在段间距区内：$solid", solid.top >= area.rect.top - NOTE_GEOM_EPS)
        assertTrue("字墨迹要在段间距区内：$solid", solid.bottom <= area.rect.bottom + NOTE_GEOM_EPS)

        val framedPlaced = packNoteRegion(area, listOf(claim(1L, 10, c)), framed)
        assertTrue("带底色 / 边框按整行行盒判，挤不进矮区：$framedPlaced", framedPlaced.isEmpty())
    }

    @Test
    fun `跨区透明框只按字墨迹判相撞，相邻段间距区不被行侧框的行距挡掉`() {
        // 真机 ch=373：行侧区透明批注的框底压住段间距区顶，按整框 + 默认间距会拦下段间距里的
        // 候选；透明框上下那段行距什么都不画，只按字墨迹判相撞。
        val unframed = NoteMetrics(NoteStyle.forBody(16f), framed = false)
        val gapTop = 100f
        val gap = region(
            id = 0,
            kind = NoteRegionKind.PARAGRAPH_GAP,
            rect = Rect(0f, gapTop, 1000f, gapTop + unframed.lineH + 20f),
            lineIndex = 8,
        )
        val note = candidate(
            313L,
            Rect(100f, gapTop, 400f, gapTop + unframed.lineH),
            side = NoteSide.ABOVE,
            regionId = 0,
        )
        // 字墨迹之间还留出 marginY + 2px，但整框已咬进默认间距（整框判会相撞）。
        val blockerRect = Rect(
            0f,
            gapTop + unframed.inkH + unframed.marginY + 2f,
            99.9f,
            gapTop + unframed.inkH + unframed.marginY + 2f + unframed.lineH,
        )
        val blocker = candidate(
            324L,
            blockerRect,
            side = NoteSide.RIGHT,
            regionId = 1,
        )
        val placed = packNoteRegion(gap, listOf(claim(313L, 12, note)), unframed, listOf(blocker))
        assertEquals("透明框不该被别的区透明框的行距挡住：$placed", 1, placed.size)
        assertEquals(note.rect, placed[0].rect)
    }

    @Test
    fun `隔1行候选与上一行已放框不重叠时仍落隔1行（多小？）`() {
        // 真机 2026-12-27 ch=373「多小？」：行 30 已放长批注框 (730.3,1204.9,1029.7,1238.0)，
        // 「多小？」的隔 1 行候选框 (932.4,1169.9,1015.8,1203.0) 底边离上一行框顶还差 1.9px。
        // 旧规则按「占住别人的 1rem 纵向通道」拦下隔 1 行候选，把它推到隔 2 行；
        // 删掉通道独占规则后只按实际矩形判冲突，应落隔 1 行。
        val m = NoteMetrics.forBody(57.22f)
        val blockerRect = Rect(730.3f, 1204.9f, 1029.7f, 1238.0f)
        val adjacentRect = Rect(932.4f, 1169.9f, 1015.8f, 1203.0f)
        val skipRect = Rect(932.4f, 1134.9f, 1015.8f, 1168.0f)
        val blockerRegion = region(id = 0, rect = Rect(700f, 1200f, 1100f, 1245f), lineIndex = 30)
        val adjacentRegion = region(id = 1, rect = Rect(900f, 1160f, 1050f, 1210f), lineIndex = 32)
        val skipRegion = region(id = 2, rect = Rect(900f, 1125f, 1050f, 1175f), lineIndex = 33)
        val blocker = candidate(1L, blockerRect, side = NoteSide.RIGHT, regionId = 0)
        val adjacent = candidate(2L, adjacentRect, side = NoteSide.BELOW, regionId = 1)
        val skip = candidate(2L, skipRect, side = NoteSide.BELOW, regionId = 2)
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "相邻批注左右留引线空间。", argb = 0, rects = listOf(Rect(730f, 1180f, 1030f, 1200f))),
            NoteInk(annotationId = 2L, text = "多小？", argb = 0, rects = listOf(Rect(1030f, 1180f, 1080f, 1200f))),
        )
        val placed = assignNoteSlots(
            notes = notes,
            candidatesByNote = mapOf(1L to listOf(blocker), 2L to listOf(adjacent, skip)),
            regions = listOf(blockerRegion, adjacentRegion, skipRegion),
            metrics = m,
        )
        assertEquals("「多小？」应落隔 1 行候选", adjacentRect, placed.getValue(2L).rect)
        assertEquals("区域是隔 1 行那个", 1, placed.getValue(2L).regionId)
    }

    @Test
    fun `长短混合且放不下全部时长者先占，短的不放`() {
        val area = region(rect = Rect(200f, 0f, 500f, 40f))
        val short = candidate(1L, Rect(216f, 5f, 300f, 25f))
        val long = candidate(2L, Rect(216f, 5f, 420f, 25f))
        val placed = pack(area, claim(1L, 2, short), claim(2L, 30, long))
        assertEquals(1, placed.size)
        assertEquals(2L, placed[0].annotationId)
        assertEquals(long.rect, placed[0].rect)
    }

    @Test
    fun `全部放得下时按原文位置分配，短的不用给长的让位`() {
        val area = region(rect = Rect(200f, 0f, 900f, 40f))
        val short = candidate(1L, Rect(216f, 5f, 300f, 25f))
        val long = candidate(2L, Rect(216f, 5f, 420f, 25f))
        val placed = pack(
            area,
            claim(1L, 2, short, sourceTop = 0f, sourceLeft = 0f),
            claim(2L, 30, long, sourceTop = 10f, sourceLeft = 100f),
        )
        assertEquals(2, placed.size)
        val shortPlaced = placed.single { it.annotationId == 1L }
        val longPlaced = placed.single { it.annotationId == 2L }
        assertEquals("原文在前的短批注保留自己的首选位置", short.rect, shortPlaced.rect)
        assertTrue("长的批注让到右边", longPlaced.rect.left >= shortPlaced.rect.right - 0.01f)
        assertTrue("两条都在区里", longPlaced.rect.right <= area.rect.right + 0.01f)
        assertTrue("两条不许重叠", !shortPlaced.rect.overlaps(longPlaced.rect))
    }

    @Test
    fun `全部放得下时选引线距离之和最短的安排，不按原文上下顺序`() {
        // 两条都能放下：上方原文在右侧，下方原文在左侧；两条首选落在同一槽位。
        // 旧规则按原文上→下把左侧槽给上方批注；按引线距离之和最短应让下方左侧原文拿左槽。
        val area = region(kind = NoteRegionKind.PARAGRAPH_GAP, rect = Rect(0f, 40f, 600f, 80f))
        val upperRight = candidate(1L, Rect(100f, 40f, 200f, 60f), side = NoteSide.ABOVE)
        val lowerLeft = candidate(2L, Rect(100f, 40f, 200f, 60f), side = NoteSide.ABOVE)
        val placed = pack(
            area,
            claim(
                1L, 4, upperRight,
                sourceTop = 0f, sourceLeft = 400f,
                sourceRects = listOf(Rect(400f, 0f, 460f, 20f)),
            ),
            claim(
                2L, 4, lowerLeft,
                sourceTop = 10f, sourceLeft = 100f,
                sourceRects = listOf(Rect(100f, 10f, 160f, 30f)),
            ),
        )
        assertEquals(2, placed.size)
        val a = placed.single { it.annotationId == 1L }
        val b = placed.single { it.annotationId == 2L }
        assertEquals("下方左侧原文应拿左侧槽", 100f, b.rect.left, 0.01f)
        assertTrue("上方右侧原文应让到右侧槽：${a.rect}", a.rect.left >= b.rect.right - 0.01f)
    }

    @Test
    fun `窗口宽度微调后仍按最短引线距离，左右不翻边`() {
        val upper = Rect(400f, 0f, 460f, 20f)
        val lower = Rect(100f, 10f, 160f, 30f)
        fun placeIn(width: Float): Pair<Float, Float> {
            val area = region(kind = NoteRegionKind.PARAGRAPH_GAP, rect = Rect(0f, 40f, width, 80f))
            val upperRight = candidate(1L, Rect(100f, 40f, 200f, 60f), side = NoteSide.ABOVE)
            val lowerLeft = candidate(2L, Rect(100f, 40f, 200f, 60f), side = NoteSide.ABOVE)
            val placed = pack(
                area,
                claim(1L, 4, upperRight, sourceTop = 0f, sourceLeft = 400f, sourceRects = listOf(upper)),
                claim(2L, 4, lowerLeft, sourceTop = 10f, sourceLeft = 100f, sourceRects = listOf(lower)),
            )
            assertEquals("两种宽度都应全部放下", 2, placed.size)
            val a = placed.single { it.annotationId == 1L }
            val b = placed.single { it.annotationId == 2L }
            return a.rect.left to b.rect.left
        }
        val narrow = placeIn(320f)
        val wide = placeIn(520f)
        assertTrue("窄窗口：右侧原文仍在右槽", narrow.first > narrow.second)
        assertTrue("宽窗口：右侧原文仍在右槽", wide.first > wide.second)
    }

    @Test
    fun `放不下全部时仍按最多条数再长优先，不用引线距离之和`() {
        // 区里只能放下一条：短批注离原文更近、长批注更远，但放不下时仍按长优先。
        val area = region(rect = Rect(200f, 0f, 500f, 40f))
        val short = candidate(1L, Rect(216f, 5f, 300f, 25f))
        val long = candidate(2L, Rect(216f, 5f, 420f, 25f))
        val placed = pack(
            area,
            claim(
                1L, 2, short,
                sourceRects = listOf(Rect(216f, 30f, 300f, 50f)),
            ),
            claim(
                2L, 30, long,
                sourceRects = listOf(Rect(0f, 30f, 50f, 50f)),
            ),
        )
        assertEquals(listOf(2L), placed.map { it.annotationId })
    }

    @Test
    fun `放不下全部时先求同时放下最多条数，再比长短`() {
        val area = region(rect = Rect(200f, 0f, 380f, 40f))
        val long = candidate(3L, Rect(216f, 5f, 366f, 25f))
        val shortA = candidate(1L, Rect(216f, 5f, 286f, 25f))
        val shortB = candidate(2L, Rect(216f, 5f, 286f, 25f))
        val placed = pack(
            area,
            claim(1L, 2, shortA),
            claim(2L, 3, shortB),
            claim(3L, 30, long),
        )
        assertEquals("应选能同时放下两条短批注的方案", setOf(1L, 2L), placed.map { it.annotationId }.toSet())
        assertTrue("两条短批注不重叠", !placed[0].rect.overlaps(placed[1].rect))
    }

    @Test
    fun `高的行侧区竖排放下两条，第二条在第一条下面`() {
        val area = region(rect = Rect(200f, 0f, 600f, 100f))
        val long = candidate(2L, Rect(216f, 0f, 400f, 20f))
        val short = candidate(1L, Rect(216f, 0f, 300f, 20f))
        val placed = pack(
            area,
            claim(1L, 2, short, sourceTop = 0f),
            claim(2L, 30, long, sourceTop = 10f),
        )
        assertEquals(listOf(1L, 2L), placed.map { it.annotationId })
        assertTrue("第二条应在第一条下面", placed[1].rect.top >= placed[0].rect.bottom - 0.01f)
        assertTrue("两条不许重叠", !placed[0].rect.overlaps(placed[1].rect))
        assertTrue("第二条不许出区", placed[1].rect.bottom <= area.rect.bottom + 0.01f)
        // 竖排不横向挪动。
        assertEquals(216f, placed[1].rect.left, 0.01f)
    }

    @Test
    fun `宽扁的段间距区横排放下三条，依次往右不重叠`() {
        val area = region(kind = NoteRegionKind.PARAGRAPH_GAP, rect = Rect(0f, 40f, 600f, 80f))
        val long = candidate(3L, Rect(100f, 40f, 220f, 60f), side = NoteSide.ABOVE)
        val mid = candidate(2L, Rect(100f, 40f, 180f, 60f), side = NoteSide.ABOVE)
        val short = candidate(1L, Rect(100f, 40f, 160f, 60f), side = NoteSide.ABOVE)
        val placed = pack(
            area,
            claim(1L, 2, short),
            claim(2L, 12, mid),
            claim(3L, 30, long),
        )
        assertEquals(listOf(1L, 2L, 3L), placed.map { it.annotationId })
        for (i in 1 until placed.size) {
            assertTrue("第 ${i + 1} 条应在前面那条右边", placed[i].rect.left >= placed[i - 1].rect.right - 0.01f)
            assertTrue("两条不许重叠", !placed[i].rect.overlaps(placed[i - 1].rect))
        }
        assertTrue("三条都要在区里", placed.all { it.rect.right <= area.rect.right + 0.01f })
        // 横排不纵向挪动。
        assertTrue(placed.all { it.rect.top == 40f })
    }

    @Test
    fun `方形区按货架式排列，一行放不下换下一行`() {
        // 宽高比 100:80 接近方形 → 货架式：先横排，排不下再换行。
        val area = region(kind = NoteRegionKind.PARAGRAPH_GAP, rect = Rect(0f, 0f, 100f, 80f))
        val first = candidate(2L, Rect(0f, 0f, 40f, 20f), side = NoteSide.ABOVE)
        val second = candidate(3L, Rect(0f, 0f, 40f, 20f), side = NoteSide.ABOVE)
        val third = candidate(1L, Rect(0f, 0f, 40f, 20f), side = NoteSide.ABOVE)
        val placed = pack(
            area,
            claim(1L, 5, third),
            claim(2L, 20, first),
            claim(3L, 10, second),
        )
        assertEquals("三条都要放下，换行不能原地打转", 3, placed.size)
        assertEquals(listOf(1L, 2L, 3L), placed.map { it.annotationId })
        // 前两条同一行，一左一右。
        assertEquals(placed[0].rect.top, placed[1].rect.top, 0.01f)
        assertTrue(placed[1].rect.left >= placed[0].rect.right - 0.01f)
        // 第三条换行：顶要越过上一行的框下缘（20），只让开框本身。
        assertTrue("换行要越过上一行的框", placed[2].rect.top >= 20f - NOTE_GEOM_EPS)
        assertTrue("换行只让开框", placed[2].rect.top < 31.52f)
        for (i in placed.indices) {
            assertTrue("不许出区", placed[i].rect.right <= area.rect.right + 0.01f)
            assertTrue("不许出区", placed[i].rect.bottom <= area.rect.bottom + 0.01f)
            for (j in i + 1 until placed.size) {
                assertTrue("两条不许重叠", !placed[i].rect.overlaps(placed[j].rect))
            }
        }
    }

    @Test
    fun `输的那条沿自己的候选链找次优区`() {
        val tight = region(id = 0, rect = Rect(200f, 0f, 460f, 40f))
        val roomy = region(id = 1, rect = Rect(200f, 100f, 600f, 160f))
        val long = candidate(1L, Rect(216f, 5f, 420f, 25f), regionId = 0)
        val shortFirst = candidate(2L, Rect(216f, 5f, 300f, 25f), regionId = 0)
        val shortNext = candidate(
            2L,
            Rect(216f, 100f, 300f, 120f),
            side = NoteSide.RIGHT,
            regionId = 1,
        )
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
        )
        val placed = assignNoteSlots(
            notes = notes,
            candidatesByNote = mapOf(1L to listOf(long), 2L to listOf(shortFirst, shortNext)),
            regions = listOf(tight, roomy),
            metrics = metrics,
        )
        assertEquals(setOf(1L, 2L), placed.keys)
        assertEquals(0, placed.getValue(1L).regionId)
        assertEquals("短的那条要退到次优区", 1, placed.getValue(2L).regionId)
    }

    @Test
    fun `候选链走完的批注不落位`() {
        val area = region(id = 0, rect = Rect(200f, 0f, 460f, 40f))
        val long = candidate(1L, Rect(216f, 5f, 420f, 25f), regionId = 0)
        val short = candidate(2L, Rect(216f, 5f, 300f, 25f), regionId = 0)
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
        )
        val placed = assignNoteSlots(
            notes = notes,
            candidatesByNote = mapOf(1L to listOf(long), 2L to listOf(short)),
            regions = listOf(area),
            metrics = metrics,
        )
        assertEquals(setOf(1L), placed.keys)
    }

    // ── §4.4（2026-12-17 用户定口：竞争条件按 §4.1 / §4.3）：跨区扩展框与已放批注冲突时
    //    按「长 → 原文顺序 → id」裁决，输家（含已放好的）回自己的候选链找次优。

    /** 手工造一个跨区扩展框候选（§3.5：**一个矩形框**）。 */
    private fun expandedCandidate(
        id: Long,
        rect: Rect,
        regionId: Int,
        side: NoteSide = NoteSide.BELOW,
    ): NoteSlotCandidate =
        NoteSlotCandidate(
            annotationId = id,
            regionId = regionId,
            rect = rect,
            side = side,
            slotClass = NoteSlotClass.SKIP_LINE,
            lines = 2,
            expanded = true,
        )

    @Test
    fun `扩展框与已放批注冲突时按长优先裁决，挤掉的走自己的次优`() {
        // 区 0 窄，只放得下短批注的单区框；长批注只有跨区扩展框，框正压着短批注。
        // §4.1 长优先：扩展框占位，短批注被挤到区 1 的次优（2026-12-17 用户定口）。
        val tight = region(id = 0, rect = Rect(200f, 0f, 320f, 40f))
        val roomy = region(id = 1, rect = Rect(200f, 60f, 500f, 100f))
        val shortC = candidate(2L, Rect(216f, 5f, 300f, 25f), regionId = 0)
        val shortNext = candidate(2L, Rect(216f, 65f, 300f, 85f), regionId = 1)
        val expanded = expandedCandidate(1L, Rect(216f, 5f, 420f, 25f), regionId = 0)
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 30f, 196f, 50f))),
        )
        val chains = mapOf(
            1L to listOf(expanded),
            2L to listOf(shortC, shortNext),
        )

        val placed = assignNoteSlots(notes, chains, listOf(tight, roomy), metrics)
        assertEquals(setOf(1L, 2L), placed.keys)
        assertEquals("长扩展框占上位", expanded.rect, placed.getValue(1L).rect)
        assertEquals("短批注被挤到次优区", 1, placed.getValue(2L).regionId)
        assertEquals(shortNext.rect, placed.getValue(2L).rect)
        // 同一输入重跑一遍，结果必须逐字相同（稳定性）。
        val again = assignNoteSlots(notes, chains, listOf(tight, roomy), metrics)
        assertEquals(placed.keys, again.keys)
        assertEquals(placed.getValue(1L).rect, again.getValue(1L).rect)
        assertEquals(placed.getValue(2L).rect, again.getValue(2L).rect)
    }

    @Test
    fun `扩展框比已放批注短就不挤，自己认输走下一个候选`() {
        // 同一块空间：扩展框的只有 1 字、已放的那条 9 字——§4.1 长优先反过来，
        // 扩展框挤不动已放的，自己沿候选链认输（链走完 = 不落位 → 小图标）。
        val tight = region(id = 0, rect = Rect(200f, 0f, 320f, 40f))
        val roomy = region(id = 1, rect = Rect(200f, 60f, 500f, 100f))
        val shortC = candidate(2L, Rect(216f, 5f, 300f, 25f), regionId = 0)
        val expanded = expandedCandidate(1L, Rect(216f, 5f, 420f, 25f), regionId = 0)
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "短", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
            NoteInk(annotationId = 2L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 30f, 196f, 50f))),
        )

        val placed = assignNoteSlots(
            notes,
            mapOf(1L to listOf(expanded), 2L to listOf(shortC)),
            listOf(tight, roomy),
            metrics,
        )
        assertEquals("只有长的那条落位", setOf(2L), placed.keys)
        assertEquals(shortC.rect, placed.getValue(2L).rect)
    }

    @Test
    fun `扩展框与已放框相隔不重叠时不算冲突，各自留首选`() {
        // 扩展框与单区框只隔 10px、矩形不重叠：冲突只按实际矩形判，
        // 两条都留在自己的首选位置。
        val zero = region(id = 0, rect = Rect(200f, 0f, 360f, 40f))
        val one = region(id = 1, rect = Rect(360f, 0f, 500f, 40f))
        val roomy = region(id = 2, rect = Rect(200f, 60f, 500f, 100f))
        val shortC = candidate(2L, Rect(216f, 5f, 300f, 25f), regionId = 0)
        val shortNext = candidate(2L, Rect(216f, 65f, 300f, 85f), regionId = 2)
        val expanded = expandedCandidate(
            1L,
            Rect(310f, 5f, 430f, 25f),
            regionId = 0,
            side = NoteSide.RIGHT,
        )
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 30f, 196f, 50f))),
        )

        val placed = assignNoteSlots(
            notes,
            mapOf(1L to listOf(expanded), 2L to listOf(shortC, shortNext)),
            listOf(zero, one, roomy),
            metrics,
        )
        assertEquals(setOf(1L, 2L), placed.keys)
        assertEquals("扩展框留在首选位", expanded.rect, placed.getValue(1L).rect)
        assertEquals("单区框也留在首选位", shortC.rect, placed.getValue(2L).rect)
    }

    @Test
    fun `名次更高的扩展框会从第一阶段的单区落位提升回来，挤掉更弱的已放批注`() {
        // 候选链里扩展框排第一（如段间距区），单区候选排第二（第一阶段先放到这里）；
        // 扩展框仍要参与第二阶段竞争，不能在第一批装箱后就被「已放」挡在门外。
        val tight = region(id = 0, rect = Rect(200f, 0f, 320f, 40f))
        val roomy = region(id = 1, rect = Rect(200f, 60f, 500f, 100f))
        val far = region(id = 2, rect = Rect(200f, 300f, 500f, 340f))
        val shortC = candidate(2L, Rect(216f, 5f, 300f, 25f), regionId = 0)
        val shortNext = candidate(2L, Rect(216f, 65f, 300f, 85f), regionId = 1)
        val longFallback = candidate(1L, Rect(216f, 305f, 420f, 325f), regionId = 2)
        val expanded = expandedCandidate(1L, Rect(216f, 5f, 420f, 25f), regionId = 0)
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 30f, 196f, 50f))),
        )

        val placed = assignNoteSlots(
            notes,
            mapOf(
                1L to listOf(expanded, longFallback),
                2L to listOf(shortC, shortNext),
            ),
            listOf(tight, roomy, far),
            metrics,
        )
        assertEquals(setOf(1L, 2L), placed.keys)
        assertEquals("扩展框排第一时，已放单区落位要提升回扩展框", expanded.rect, placed.getValue(1L).rect)
        assertEquals("被挤掉的短批注走次优", shortNext.rect, placed.getValue(2L).rect)
    }

    @Test
    fun `同一空白区放不下全部时取最多条数，两条短批注留下、扩展框让位`() {
        // 扩展框与两条单区排在相邻行带同一片空白里：一起排时最多只能放下两条短批注（2 条 > 扩展框 1 条），
        // 按 §4.1 放不下全部时取最多条数，两条短批注留在各自首选位，扩展框这一格被删掉。
        val zero = region(id = 0, rect = Rect(200f, 0f, 310f, 40f))
        val one = region(id = 1, rect = Rect(310f, 0f, 500f, 40f))
        val roomy = region(id = 2, rect = Rect(200f, 60f, 500f, 100f))
        val aC = candidate(2L, Rect(216f, 5f, 300f, 25f), regionId = 0)
        val bC = candidate(3L, Rect(320f, 5f, 400f, 25f), regionId = 1)
        val aNext = candidate(2L, Rect(216f, 65f, 300f, 85f), regionId = 2)
        val bNext = candidate(3L, Rect(320f, 65f, 400f, 85f), regionId = 2)
        val expanded = expandedCandidate(1L, Rect(216f, 5f, 430f, 25f), regionId = 0)
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长很长很长很长很长的批注", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
            NoteInk(annotationId = 2L, text = "中等长度的一条批注", argb = 0, rects = listOf(Rect(100f, 30f, 196f, 50f))),
            NoteInk(annotationId = 3L, text = "短", argb = 0, rects = listOf(Rect(100f, 60f, 196f, 80f))),
        )

        val placed = assignNoteSlots(
            notes,
            mapOf(
                1L to listOf(expanded),
                2L to listOf(aC, aNext),
                3L to listOf(bC, bNext),
            ),
            listOf(zero, one, roomy),
            metrics,
        )
        assertEquals(setOf(2L, 3L), placed.keys)
        assertEquals("两条短批注都留在各自首选位", aC.rect, placed.getValue(2L).rect)
        assertEquals(bC.rect, placed.getValue(3L).rect)
    }

    @Test
    fun `同一空白区三条都能放下时一起排，短批注留首选、长扩展框让开`() {
        // 长批注的扩展框与两条短批注在同一片空白区：一起排全部放得下，
        // 按引线距离之和最短选安排——两条短批注留在首选位，扩展框往右让开。
        val wide = region(id = 0, rect = Rect(0f, 0f, 700f, 40f))
        val roomy = region(id = 1, rect = Rect(0f, 60f, 700f, 100f))
        val c2 = candidate(2L, Rect(50f, 5f, 150f, 25f), regionId = 0)
        val c3 = candidate(3L, Rect(200f, 5f, 300f, 25f), regionId = 0)
        val c2next = candidate(2L, Rect(50f, 65f, 150f, 85f), regionId = 1)
        val c3next = candidate(3L, Rect(200f, 65f, 300f, 85f), regionId = 1)
        val expanded = expandedCandidate(1L, Rect(40f, 5f, 340f, 25f), regionId = 0)
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 20f, 196f, 40f))),
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
            NoteInk(annotationId = 3L, text = "也短", argb = 0, rects = listOf(Rect(100f, 10f, 196f, 30f))),
        )
        val chains = mapOf(
            1L to listOf(expanded),
            2L to listOf(c2, c2next),
            3L to listOf(c3, c3next),
        )

        val placed = assignNoteSlots(notes, chains, listOf(wide, roomy), metrics)
        assertEquals(setOf(1L, 2L, 3L), placed.keys)
        assertEquals("两条短批注留在同一空白区的首选位", 0, placed.getValue(2L).regionId)
        assertEquals(c2.rect, placed.getValue(2L).rect)
        assertEquals(0, placed.getValue(3L).regionId)
        assertEquals(c3.rect, placed.getValue(3L).rect)
        val longRect = placed.getValue(1L).rect
        assertEquals("扩展框仍在原空白区", 0, placed.getValue(1L).regionId)
        assertTrue("扩展框让开短批注、不压着它：$longRect", longRect.left >= c3.rect.right - 0.01f)
        assertTrue("扩展框不出区：$longRect", longRect.right <= wide.rect.right + 0.01f)
        // 同一输入重跑一遍，结果必须逐字相同（稳定性）。
        val again = assignNoteSlots(notes, chains, listOf(wide, roomy), metrics)
        assertEquals(placed.keys, again.keys)
        assertEquals(placed.getValue(1L).rect, again.getValue(1L).rect)
        assertEquals(placed.getValue(2L).rect, again.getValue(2L).rect)
        assertEquals(placed.getValue(3L).rect, again.getValue(3L).rect)
    }

    @Test
    fun `跨区扩展框与单区候选同处一片空白时一起排，短批注留首选位、扩展框右移让开`() {
        // 真机 ch=373 id=200 扩展框 rect=(366.5,998.4,841.9,1064.6) 与 id=202 的首选
        // RIGHT/SIDE rect=(323.4,1040.4,389.2,1073.5) 重叠在同一片右侧空白区里。
        // 两者一起按 §4.1 排布：全部放得下时选引线距离之和最短的安排——id=202 留在右侧首选位，
        // id=200 扩展框只往右让开一点，既不变 far-right 也不把 id=202 挤到左侧换区。
        val r27 = region(id = 0, rect = Rect(366.5f, 984f, 990f, 1041f), lineIndex = 20)
        val r28 = region(id = 1, rect = Rect(12f, 1026f, 130.5f, 1083f), lineIndex = 21)
        val r29 = region(id = 2, rect = Rect(298.5f, 1032f, 990f, 1074f), lineIndex = 21)
        val expanded = expandedCandidate(200L, Rect(366.5f, 998.4f, 841.9f, 1064.6f), regionId = 0)
        val right202 = candidate(202L, Rect(323.4f, 1040.4f, 389.2f, 1073.5f), side = NoteSide.RIGHT, regionId = 2)
        val left202 = candidate(202L, Rect(39.8f, 1040.4f, 105.6f, 1073.5f), side = NoteSide.LEFT, regionId = 1)
        val notes = listOf(
            NoteInk(
                annotationId = 200L,
                text = "还是要改成距离优先，页面/段落上方优先。 短行右侧优先，折行少优先。",
                argb = 0,
                rects = listOf(Rect(635f, 906f, 691f, 948f)),
            ),
            NoteInk(
                annotationId = 202L,
                text = "测试",
                argb = 0,
                rects = listOf(Rect(130.5f, 1032f, 298.5f, 1074f)),
            ),
        )
        val placed = assignNoteSlots(
            notes,
            mapOf(200L to listOf(expanded), 202L to listOf(right202, left202)),
            listOf(r27, r28, r29),
            metrics,
        )
        assertEquals(setOf(200L, 202L), placed.keys)
        val shortRect = placed.getValue(202L).rect
        assertEquals("短批注留在右侧首选位、不去左侧换区", 2, placed.getValue(202L).regionId)
        assertEquals(right202.rect.left, shortRect.left, 0.01f)
        assertEquals(right202.rect.top, shortRect.top, 0.01f)
        val longRect = placed.getValue(200L).rect
        assertEquals("扩展框仍在原空白区", 0, placed.getValue(200L).regionId)
        assertEquals(expanded.rect.top, longRect.top, 0.01f)
        assertTrue("扩展框右移让开短批注、不压着它：$longRect / $shortRect", longRect.left >= shortRect.right)
    }

    @Test
    fun `同片空白区放不下全部时先定成员，留下的仍按引线距离之和最短摆位`() {
        // 真机 ch=373 00:25 日志：id=203 的首选 ABOVE_RIGHT/ADJACENT rect=(440.1,1040.4,619.5,1073.5)
        // 撞进 id=200 扩展框所在的右侧空白区，和 id=202 并成三姐妹。三姐妹里最多放下 2 条，
        // 长优先留下 id=200 与 id=202；留下的两条怎么摆仍按引线距离之和最短——id=202 留在右侧
        // 首选位、id=200 只右移让开，而不是按原文顺序把 id=202 推到远右 (875.2,...)。
        val r27 = region(id = 0, rect = Rect(366.5f, 984f, 990f, 1041f), lineIndex = 20)
        val r28 = region(id = 1, rect = Rect(12f, 1026f, 130.5f, 1083f), lineIndex = 21)
        val r29 = region(id = 2, rect = Rect(298.5f, 1032f, 990f, 1074f), lineIndex = 21)
        val r33 = region(id = 3, rect = Rect(646.5f, 1155f, 990f, 1209f), lineIndex = 24)
        val expanded = expandedCandidate(200L, Rect(366.5f, 998.4f, 841.9f, 1064.6f), regionId = 0)
        val right202 = candidate(202L, Rect(323.4f, 1040.4f, 389.2f, 1073.5f), side = NoteSide.RIGHT, regionId = 2)
        val left202 = candidate(202L, Rect(39.8f, 1040.4f, 105.6f, 1073.5f), side = NoteSide.LEFT, regionId = 1)
        val first203 = candidate(
            203L,
            Rect(440.1f, 1040.4f, 619.5f, 1073.5f),
            side = NoteSide.ABOVE_RIGHT,
            regionId = 2,
        )
        val next203 = candidate(
            203L,
            Rect(646.5f, 1166.4f, 825.9f, 1199.5f),
            side = NoteSide.BELOW,
            regionId = 3,
        )
        val notes = listOf(
            NoteInk(
                annotationId = 200L,
                text = "还是要改成距离优先，页面/段落上方优先。 短行右侧优先，折行少优先。",
                argb = 0,
                rects = listOf(Rect(635f, 906f, 691f, 948f)),
            ),
            NoteInk(
                annotationId = 202L,
                text = "测试",
                argb = 0,
                rects = listOf(Rect(130.5f, 1032f, 298.5f, 1074f)),
            ),
            NoteInk(
                annotationId = 203L,
                text = "这是排比句吧？",
                argb = 0,
                rects = listOf(Rect(415.1f, 1074f, 813.1f, 1116f)),
            ),
        )
        val placed = assignNoteSlots(
            notes,
            mapOf(
                200L to listOf(expanded),
                202L to listOf(right202, left202),
                203L to listOf(first203, next203),
            ),
            listOf(r27, r28, r29, r33),
            metrics,
        )
        assertEquals(setOf(200L, 202L, 203L), placed.keys)
        val shortRect = placed.getValue(202L).rect
        assertEquals("短批注留在右侧首选位，不被推到远右", right202.rect.left, shortRect.left, 0.01f)
        assertEquals(right202.rect.top, shortRect.top, 0.01f)
        assertEquals(2, placed.getValue(202L).regionId)
        val longRect = placed.getValue(200L).rect
        assertEquals("扩展框仍在原空白区", 0, placed.getValue(200L).regionId)
        assertEquals(expanded.rect.top, longRect.top, 0.01f)
        assertTrue("扩展框右移让开短批注：$longRect / $shortRect", longRect.left >= shortRect.right)
        assertEquals("放不下的第三条删掉这一格、沿候选链走次优", next203.rect, placed.getValue(203L).rect)
        assertEquals(3, placed.getValue(203L).regionId)
    }

    @Test
    fun `同一片空白区里已落位的框和后来轮到同区的批注一起排，不被当成已占直接淘汰`() {
        // 真机 ch=373：id=204「批注位置」第一轮落在 region=31 的 RIGHT/SIDE (659.9,...)，
        // id=203「这是排比句吧？」走到第 3 个候选 BELOW_RIGHT/ADJACENT 时才进同一片空白区。
        // 两条能并排放下（203 在 204 右侧留 1rem 引线通道），必须一起排，不能因为 204 已落位
        // 就把 203 这个候选删掉、把它推到下方隔行位。
        val r31 = region(id = 0, rect = Rect(635f, 1116f, 990f, 1158f), lineIndex = 23)
        val r33 = region(id = 1, rect = Rect(646.5f, 1155f, 990f, 1209f), lineIndex = 24)
        val tiny = region(id = 2, rect = Rect(0f, 0f, 10f, 10f))
        val first203 = candidate(
            203L,
            Rect(0f, 0f, 50f, 20f),
            side = NoteSide.ABOVE,
            regionId = 2,
        )
        val corner203 = candidate(
            203L,
            Rect(659.9f, 1124.4f, 839.3f, 1157.5f),
            side = NoteSide.BELOW_RIGHT,
            regionId = 0,
        )
        val next203 = candidate(
            203L,
            Rect(646.5f, 1166.4f, 825.9f, 1199.5f),
            side = NoteSide.BELOW,
            regionId = 1,
        )
        val right204 = candidate(
            204L,
            Rect(659.9f, 1124.4f, 773.7f, 1157.5f),
            side = NoteSide.RIGHT,
            regionId = 0,
        )
        val notes = listOf(
            NoteInk(
                annotationId = 203L,
                text = "这是排比句吧？",
                argb = 0,
                rects = listOf(Rect(415.1f, 1074f, 813.1f, 1116f)),
            ),
            NoteInk(
                annotationId = 204L,
                text = "批注位置",
                argb = 0,
                rects = listOf(Rect(551f, 1116f, 635f, 1158f)),
            ),
        )
        val placed = assignNoteSlots(
            notes,
            mapOf(
                203L to listOf(first203, corner203, next203),
                204L to listOf(right204),
            ),
            listOf(r31, r33, tiny),
            metrics,
        )
        assertEquals(setOf(203L, 204L), placed.keys)
        assertEquals("已落位的 204 留在原位", right204.rect, placed.getValue(204L).rect)
        assertEquals("203 留在同一片空白区的右下角位", 0, placed.getValue(203L).regionId)
        val rect203 = placed.getValue(203L).rect
        assertEquals(
            "203 贴在 204 右侧并保留 1rem 引线通道",
            right204.rect.right + metrics.preferredMargin,
            rect203.left,
            0.01f,
        )
        assertEquals(corner203.rect.top, rect203.top, 0.01f)
        assertTrue("203 不出区：$rect203", rect203.right <= r31.rect.right + 0.01f)
    }

    @Test
    fun `第一格竞争不过就删掉它，后面的候选依次顶上来`() {
        // 旧做法里「输的那条」只是把游标往前挪，位置让出来时回不去（真机 ch=373「这是排比句吧？」
        // 被顶到页边距）。新规则：输掉就把第一格从自己的链里删掉，后面的依次顶上来，
        // 下一轮拿新的第一格再比；删掉的位置不会再回来。
        val area = region(id = 0, rect = Rect(0f, 0f, 230f, 40f))
        val roomy = region(id = 1, rect = Rect(0f, 60f, 700f, 100f))
        // 长批注的扩展框压在短批注的首选位上；短批注的首选放不下、次优在 roomy 里。
        val first = candidate(2L, Rect(50f, 5f, 150f, 25f), regionId = 0)
        val next = candidate(2L, Rect(50f, 65f, 150f, 85f), regionId = 1)
        val expanded = expandedCandidate(1L, Rect(40f, 5f, 200f, 25f), regionId = 0)
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 20f, 196f, 40f))),
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
        )
        val placed = assignNoteSlots(
            notes,
            mapOf(1L to listOf(expanded), 2L to listOf(first, next)),
            listOf(area, roomy),
            metrics,
        )
        assertEquals(setOf(1L, 2L), placed.keys)
        assertEquals("长批注先挑，占住扩展框", expanded.rect, placed.getValue(1L).rect)
        assertEquals("短批注的首选删掉，顶上的次优落位", next.rect, placed.getValue(2L).rect)
        assertEquals("次优在另一个区", 1, placed.getValue(2L).regionId)
        // 同一输入重跑一遍，结果必须逐字相同（稳定性）。
        val again = assignNoteSlots(
            notes,
            mapOf(1L to listOf(expanded), 2L to listOf(first, next)),
            listOf(area, roomy),
            metrics,
        )
        assertEquals(placed.getValue(2L).rect, again.getValue(2L).rect)
    }

    @Test
    fun `短批注的扩展框直接占位，长批注留在自然位不被推走`() {
        // 真机 ch=373「就像」00:48 回归的同一组几何：短批注 2 的第一格就是扩展框 (400..560)，
        // 次选单区位 (20..120)；长批注 4 的单区候选 (100..300)。旧的两阶段做法先把短批注放到
        // 次选单区位、把长批注右推，等短批注升级占住扩展框、释放占位时，被推走的长批注没人
        // 回头修正，引线从远处绕回锚点。现在短批注第一轮就拿扩展框（名次最高的格子），
        // 长批注的首选从没被谁推走，不存在「幽灵占位」要释放。
        val area = region(id = 0, rect = Rect(0f, 0f, 600f, 40f))
        val single2 = candidate(2L, Rect(20f, 5f, 120f, 25f), side = NoteSide.ABOVE, regionId = 0)
        val expanded2 = expandedCandidate(2L, Rect(400f, 5f, 560f, 25f), regionId = 0)
        val single4 = candidate(4L, Rect(100f, 5f, 300f, 25f), side = NoteSide.ABOVE, regionId = 0)
        val notes = listOf(
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
            NoteInk(annotationId = 4L, text = "长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 30f, 196f, 50f))),
        )
        val chains = mapOf(
            2L to listOf(expanded2, single2),
            4L to listOf(single4),
        )
        val placed = assignNoteSlots(notes, chains, listOf(area), metrics)
        assertEquals(setOf(2L, 4L), placed.keys)
        assertEquals("短批注的第一格就是扩展框，直接占位", expanded2.rect, placed.getValue(2L).rect)
        assertEquals("长批注留在自然位", single4.rect, placed.getValue(4L).rect)
        // 同一输入重跑一遍，结果必须逐字相同（稳定性）。
        val again = assignNoteSlots(notes, chains, listOf(area), metrics)
        assertEquals(placed.getValue(2L).rect, again.getValue(2L).rect)
        assertEquals(placed.getValue(4L).rect, again.getValue(4L).rect)
    }

    @Test
    fun `同区排布时角位错到相邻批注右侧仍留 1rem 引线通道`() {
        // 同区里 RIGHT 批注 204 先占了左边，右下角位 203 一起排布时错到右边。
        // 它仍是右下角位，朝原文那一侧（左边）的 1rem 引线通道是硬性条件，
        // 不能按最小间距 0.1em 贴着 204 站，否则通道被堵、引线只能绕成短弧。
        val m = NoteMetrics.forBody(33.3f)
        val area = region(id = 31, rect = Rect(635f, 1116f, 990f, 1158f), lineIndex = 23)
        val placed204 = candidate(
            204L,
            Rect(659.9f, 1124.4f, 773.7f, 1157.5f),
            side = NoteSide.RIGHT,
            regionId = 31,
        )
        val corner203 = candidate(
            203L,
            Rect(659.9f, 1124.4f, 839.3f, 1157.5f),
            side = NoteSide.BELOW_RIGHT,
            regionId = 31,
        )
        val placed = packNoteRegion(
            area,
            listOf(claim(204L, 4, placed204, sourceTop = 0f), claim(203L, 7, corner203, sourceTop = 10f)),
            m,
        )
        assertEquals(2, placed.size)
        val r204 = placed.single { it.annotationId == 204L }.rect
        val r203 = placed.single { it.annotationId == 203L }.rect
        assertEquals(placed204.rect, r204)
        assertEquals(
            "右下角位错到右边后仍要留 1rem 引线通道",
            m.preferredMargin,
            r203.left - r204.right,
            0.01f,
        )
        assertTrue("排布后仍在区内：$r203", r203.right <= area.rect.right + 0.01f)
    }

    @Test
    fun `同区排布时角位错到相邻批注左侧仍留 1rem 引线通道`() {
        // 与上一条镜像：左下角位一起排布时错到右边批注的左侧，右侧朝原文的 1rem 通道同样不能挤掉。
        val m = NoteMetrics.forBody(33.3f)
        val area = region(id = 32, rect = Rect(0f, 1116f, 355f, 1158f), lineIndex = 23)
        val placed204 = candidate(
            204L,
            Rect(216.3f, 1124.4f, 330.1f, 1157.5f),
            side = NoteSide.LEFT,
            regionId = 32,
        )
        val corner203 = candidate(
            203L,
            Rect(150.7f, 1124.4f, 330.1f, 1157.5f),
            side = NoteSide.BELOW_LEFT,
            regionId = 32,
        )
        val placed = packNoteRegion(
            area,
            listOf(claim(204L, 4, placed204, sourceTop = 0f), claim(203L, 7, corner203, sourceTop = 10f)),
            m,
        )
        assertEquals(2, placed.size)
        val r204 = placed.single { it.annotationId == 204L }.rect
        val r203 = placed.single { it.annotationId == 203L }.rect
        assertEquals(placed204.rect, r204)
        assertEquals(
            "左下角位错到左边后仍要留 1rem 引线通道",
            m.preferredMargin,
            r204.left - r203.right,
            0.01f,
        )
        assertTrue("排布后仍在区内：$r203", r203.left >= area.rect.left - 0.01f)
    }
}
