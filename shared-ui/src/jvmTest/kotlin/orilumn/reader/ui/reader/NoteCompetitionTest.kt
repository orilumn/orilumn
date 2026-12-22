package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 单区竞争与区内排列（`docs/批注空白区与定位-重构方案.md` §4）的单元测试。
 *
 * 覆盖：全部放得下时按原文位置分配（不按长短抢位）、放不下时先取最多条数再长优先、
 * 2 条 / 3 条的同时放下、竖排 / 横排互不重叠、1em 通道被占时少放一条、
 * 输的那条沿自己的候选链找次优位置；以及 §4.4 跨区扩展框与已放批注的冲突裁决
 * （长优先挤掉已放的、更短的不挤、占通道同样算冲突、一次挤掉多条）。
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
        corridor: Rect? = null,
    ): NoteSlotCandidate {
        // 缺省通道：框朝原文那一侧留 1em（右侧 = 框左边那段）。
        val c = corridor ?: when (side) {
            NoteSide.LEFT, NoteSide.ABOVE_LEFT, NoteSide.BELOW_LEFT ->
                Rect(rect.right, rect.top, rect.right + metrics.em, rect.bottom)
            NoteSide.ABOVE ->
                Rect(rect.left, rect.bottom, rect.right, rect.bottom + metrics.em)
            NoteSide.BELOW ->
                Rect(rect.left, rect.top - metrics.em, rect.right, rect.top)
            else ->
                Rect(rect.left - metrics.em, rect.top, rect.left, rect.bottom)
        }
        return NoteSlotCandidate(
            annotationId = id,
            regionId = regionId,
            rect = rect,
            side = side,
            slotClass = if (rect.top < 0f) NoteSlotClass.ADJACENT else NoteSlotClass.SIDE,
            corridor = NoteCorridor(
                left = c.left - rect.left,
                top = c.top - rect.top,
                right = c.right - rect.left,
                bottom = c.bottom - rect.top,
            ),
        )
    }

    private fun claim(
        id: Long,
        textLength: Int,
        c: NoteSlotCandidate,
        sourceTop: Float = 0f,
        sourceLeft: Float = 0f,
    ) = NoteRegionClaim(
        annotationId = id,
        textLength = textLength,
        candidate = c,
        sourceTop = sourceTop,
        sourceLeft = sourceLeft,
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
            corridor = Rect(100f, 1213.3f, 700f, 1213.3f + unframed.em),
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
            corridor = Rect(100f, gapTop + unframed.lineH, 400f, gapTop + unframed.lineH + unframed.em),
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
            corridor = Rect(
                blockerRect.left - unframed.em,
                blockerRect.top,
                blockerRect.left,
                blockerRect.bottom,
            ),
        )
        val placed = packNoteRegion(gap, listOf(claim(313L, 12, note)), unframed, listOf(blocker))
        assertEquals("透明框不该被别的区透明框的行距挡住：$placed", 1, placed.size)
        assertEquals(note.rect, placed[0].rect)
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
    fun `占住别人的 1em 通道不算同时放下`() {
        // 右侧那条的框伸进左侧那条的 1em 通道；左侧那条只能往左让，让不出去就淘汰。
        // 区左缘就卡在「再往左让就出区」的位置上（§4.2：避让只能挪到区里）。
        val area = region(rect = Rect(248f, 0f, 310f, 20f))
        val rightNote = candidate(2L, Rect(280f, 0f, 310f, 20f), side = NoteSide.RIGHT)
        val leftNote = candidate(
            1L,
            Rect(250f, 0f, 270f, 20f),
            side = NoteSide.LEFT,
            corridor = Rect(270f, 0f, 282f, 20f),
        )
        val placed = pack(area, claim(1L, 2, leftNote), claim(2L, 30, rightNote))
        assertEquals(1, placed.size)
        assertEquals("通道被占的那条要淘汰", 2L, placed[0].annotationId)
    }

    @Test
    fun `方形区按货架式排列，一行放不下换下一行且越过行间通道`() {
        // 宽高比 100:80 接近方形 → 货架式：先横排，排不下再换行。
        val area = region(kind = NoteRegionKind.PARAGRAPH_GAP, rect = Rect(0f, 0f, 100f, 80f))
        // 正上位：1em 通道在框下方，会探进下一行，换行时必须越过它。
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
        // 第三条换行：顶要越过上一行的框与 1em 通道（20 + 11.52 = 31.52）。
        assertTrue("换行要越过上一行的通道", placed[2].rect.top >= 31.52f - NOTE_GEOM_EPS)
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

    /** 手工造一个跨区扩展框候选（§3.5：**一个矩形框**）；通道默认在框上方 1em（正下族）。 */
    private fun expandedCandidate(
        id: Long,
        rect: Rect,
        regionId: Int,
        side: NoteSide = NoteSide.BELOW,
        corridorLeft: Boolean = false,
    ): NoteSlotCandidate {
        val c = if (corridorLeft) {
            Rect(rect.left - metrics.em, rect.top, rect.left, rect.bottom)
        } else {
            Rect(rect.left, rect.top - metrics.em, rect.right, rect.top)
        }
        return NoteSlotCandidate(
            annotationId = id,
            regionId = regionId,
            rect = rect,
            side = side,
            slotClass = NoteSlotClass.SKIP_LINE,
            lines = 2,
            corridor = NoteCorridor(
                left = c.left - rect.left,
                top = c.top - rect.top,
                right = c.right - rect.left,
                bottom = c.bottom - rect.top,
            ),
            expanded = true,
        )
    }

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
        val evictedBy = HashMap<Long, Long>()
        val placed = assignNoteSlots(notes, chains, listOf(tight, roomy), metrics, evictedBy)
        assertEquals(setOf(1L, 2L), placed.keys)
        assertEquals("长扩展框占上位", expanded.rect, placed.getValue(1L).rect)
        assertEquals("短批注被挤到次优区", 1, placed.getValue(2L).regionId)
        assertEquals(shortNext.rect, placed.getValue(2L).rect)
        assertEquals(1L, evictedBy[2L])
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
        val evictedBy = HashMap<Long, Long>()
        val placed = assignNoteSlots(
            notes,
            mapOf(1L to listOf(expanded), 2L to listOf(shortC)),
            listOf(tight, roomy),
            metrics,
            evictedBy,
        )
        assertEquals("只有长的那条落位", setOf(2L), placed.keys)
        assertEquals(shortC.rect, placed.getValue(2L).rect)
        assertTrue("不许挤掉已放的", evictedBy.isEmpty())
    }

    @Test
    fun `占住已放批注的 1em 通道同样算冲突，按长优先挤掉`() {
        // 扩展框与已放框隔着 10px（远大于 marginX），但自己的 1em 通道压上去了：
        // §4.3「占住别人的通道不算同时放下」→ 进 §4.1 竞争，长的赢。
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
            corridorLeft = true,
        )
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 30f, 196f, 50f))),
        )
        val evictedBy = HashMap<Long, Long>()
        val placed = assignNoteSlots(
            notes,
            mapOf(1L to listOf(expanded), 2L to listOf(shortC, shortNext)),
            listOf(zero, one, roomy),
            metrics,
            evictedBy,
        )
        assertEquals(setOf(1L, 2L), placed.keys)
        assertEquals("通道冲突也要按长优先裁决", expanded.rect, placed.getValue(1L).rect)
        assertEquals("被挤掉的是短批注、挤它的是长扩展框", 1L, evictedBy[2L])
        assertEquals("挤掉的走次优", shortNext.rect, placed.getValue(2L).rect)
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
        val evictedBy = HashMap<Long, Long>()
        val placed = assignNoteSlots(
            notes,
            mapOf(
                1L to listOf(expanded, longFallback),
                2L to listOf(shortC, shortNext),
            ),
            listOf(tight, roomy, far),
            metrics,
            evictedBy,
        )
        assertEquals(setOf(1L, 2L), placed.keys)
        assertEquals("扩展框排第一时，已放单区落位要提升回扩展框", expanded.rect, placed.getValue(1L).rect)
        assertEquals("被挤掉的短批注走次优", shortNext.rect, placed.getValue(2L).rect)
        assertEquals(1L, evictedBy[2L])
    }

    @Test
    fun `扩展框同时挤掉两条更弱的已放批注，两条各自找次优`() {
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
        val evictedBy = HashMap<Long, Long>()
        val placed = assignNoteSlots(
            notes,
            mapOf(
                1L to listOf(expanded),
                2L to listOf(aC, aNext),
                3L to listOf(bC, bNext),
            ),
            listOf(zero, one, roomy),
            metrics,
            evictedBy,
        )
        assertEquals(setOf(1L, 2L, 3L), placed.keys)
        assertEquals(expanded.rect, placed.getValue(1L).rect)
        assertEquals(mapOf(2L to 1L, 3L to 1L), evictedBy)
        assertEquals(aNext.rect, placed.getValue(2L).rect)
        assertEquals(bNext.rect, placed.getValue(3L).rect)
    }

    @Test
    fun `单区落位被竞争推开后，名次更高的扩展框仍要回头争取，被挤掉的沿链走次优`() {
        // 真机 ch=373「就像」：第一阶段单区框被同区两条短批注推开，落位槽位成了副本
        // （at(newRect)）；第二阶段「名次更高的扩展框仍要回头争取」（§4.4.3）按身份
        // 找回名次会失败，扩展框被永远挡在门外，批注留在推开的远位、引线绕半页。
        // 被挤掉的短批注同理：cursor 必须按记下的名次越过让出的位置（§4.1 第 6 条）。
        val wide = region(id = 0, rect = Rect(0f, 0f, 700f, 40f))
        val roomy = region(id = 1, rect = Rect(0f, 60f, 700f, 100f))
        val c2 = candidate(2L, Rect(50f, 5f, 150f, 25f), regionId = 0)
        val c3 = candidate(3L, Rect(200f, 5f, 300f, 25f), regionId = 0)
        val c2next = candidate(2L, Rect(50f, 65f, 150f, 85f), regionId = 1)
        val c3next = candidate(3L, Rect(200f, 65f, 300f, 85f), regionId = 1)
        val c1 = candidate(1L, Rect(40f, 5f, 340f, 25f), regionId = 0)
        val expanded = expandedCandidate(1L, Rect(40f, 5f, 340f, 25f), regionId = 0)
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 20f, 196f, 40f))),
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
            NoteInk(annotationId = 3L, text = "也短", argb = 0, rects = listOf(Rect(100f, 10f, 196f, 30f))),
        )
        val chains = mapOf(
            1L to listOf(expanded, c1),
            2L to listOf(c2, c2next),
            3L to listOf(c3, c3next),
        )
        val evictedBy = HashMap<Long, Long>()
        val placed = assignNoteSlots(notes, chains, listOf(wide, roomy), metrics, evictedBy)
        assertEquals(setOf(1L, 2L, 3L), placed.keys)
        assertEquals("名次更高的扩展框要回头争取，不能留在被推开的单区位", expanded.rect, placed.getValue(1L).rect)
        assertEquals("被挤掉的短批注沿候选链走次优区", 1, placed.getValue(2L).regionId)
        assertEquals(c2next.rect, placed.getValue(2L).rect)
        assertEquals("另一条被挤掉的同样沿链走次优区", 1, placed.getValue(3L).regionId)
        assertEquals(c3next.rect, placed.getValue(3L).rect)
        assertEquals(mapOf(2L to 1L, 3L to 1L), evictedBy)
        // 同一输入重跑一遍，结果必须逐字相同（稳定性）。
        val again = assignNoteSlots(notes, chains, listOf(wide, roomy), metrics)
        assertEquals(placed.keys, again.keys)
        assertEquals(placed.getValue(1L).rect, again.getValue(1L).rect)
        assertEquals(placed.getValue(2L).rect, again.getValue(2L).rect)
        assertEquals(placed.getValue(3L).rect, again.getValue(3L).rect)
    }

    @Test
    fun `被挤掉且落位曾被推开的批注，cursor 越过让出的名次走次优`() {
        // 驱逐找回「让出的位置」不能按身份比较：被竞争推开的槽位是副本，链里找不到它，
        // cursor 不推进就会退回同一个首选位再被推开一次（§4.1 第 6 条：沿候选链找次优）。
        val wide = region(id = 0, rect = Rect(0f, 0f, 700f, 40f))
        val roomy = region(id = 1, rect = Rect(0f, 60f, 700f, 100f))
        // 原文顺序：note3 先占 (50..150)，note2 的首选 (140..240) 被它推开到右侧（副本），
        // note1 的单区 (300..400) 不冲突、按身份留在首选位。
        val c3 = candidate(3L, Rect(50f, 5f, 150f, 25f), regionId = 0)
        val c2 = candidate(2L, Rect(140f, 5f, 240f, 25f), regionId = 0)
        val c2next = candidate(2L, Rect(50f, 65f, 150f, 85f), regionId = 1)
        val c1 = candidate(1L, Rect(300f, 5f, 400f, 25f), regionId = 0)
        // note1 名次更高的扩展框压在 note2 被推开的落位上（162.67.. 一带）。
        val expanded = expandedCandidate(1L, Rect(160f, 5f, 260f, 25f), regionId = 0)
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 20f, 196f, 40f))),
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 10f, 196f, 30f))),
            NoteInk(annotationId = 3L, text = "也短", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
        )
        val chains = mapOf(
            1L to listOf(expanded, c1),
            2L to listOf(c2, c2next),
            3L to listOf(c3),
        )
        val evictedBy = HashMap<Long, Long>()
        val placed = assignNoteSlots(notes, chains, listOf(wide, roomy), metrics, evictedBy)
        assertEquals(setOf(1L, 2L, 3L), placed.keys)
        assertEquals("扩展框按长优先占位", expanded.rect, placed.getValue(1L).rect)
        assertEquals("被挤掉的走次优区，不是退回首选位再被推开", 1, placed.getValue(2L).regionId)
        assertEquals(c2next.rect, placed.getValue(2L).rect)
        assertEquals("挤掉扩展框的是长批注", 1L, evictedBy[2L])
    }

    @Test
    fun `被挤掉且落位曾被推开的批注，名次按记下的下标越过让出的位置`() {
        // 单独钉驱逐路径的名次找回：note2 的首选被 note3 推开（落位是副本），
        // note1 的扩展框挤掉它时，链里按身份找不到那个副本 → 名次找回失败，
        // cursor 不推进 → note2 退回首选位 (140..240) 再被推开一次，而不是沿链走次优（§4.1 第 6 条）。
        val wide = region(id = 0, rect = Rect(0f, 0f, 700f, 40f))
        val roomy = region(id = 1, rect = Rect(0f, 60f, 700f, 100f))
        // note3 先占 (50..150)；note2 首选 (140..240) 被推开到 (151.152..251.152)（副本）；
        // note1 的单区 (300..400) 不冲突、按身份留在首选位。
        val c3 = candidate(3L, Rect(50f, 5f, 150f, 25f), regionId = 0)
        val c2 = candidate(2L, Rect(140f, 5f, 240f, 25f), regionId = 0)
        val c2next = candidate(2L, Rect(50f, 65f, 150f, 85f), regionId = 1)
        val c1 = candidate(1L, Rect(300f, 5f, 400f, 25f), regionId = 0)
        // note1 名次更高的扩展框压在 note2 被推开的落位上。
        val expanded = expandedCandidate(1L, Rect(160f, 5f, 260f, 25f), regionId = 0)
        val notes = listOf(
            NoteInk(annotationId = 1L, text = "很长的一条批注文字", argb = 0, rects = listOf(Rect(100f, 20f, 196f, 40f))),
            NoteInk(annotationId = 2L, text = "短", argb = 0, rects = listOf(Rect(100f, 10f, 196f, 30f))),
            NoteInk(annotationId = 3L, text = "也短", argb = 0, rects = listOf(Rect(100f, 0f, 196f, 20f))),
        )
        val chains = mapOf(
            1L to listOf(expanded, c1),
            2L to listOf(c2, c2next),
            3L to listOf(c3),
        )
        val evictedBy = HashMap<Long, Long>()
        val placed = assignNoteSlots(notes, chains, listOf(wide, roomy), metrics, evictedBy)
        assertEquals(setOf(1L, 2L, 3L), placed.keys)
        assertEquals("扩展框按长优先占位", expanded.rect, placed.getValue(1L).rect)
        assertEquals("被挤掉的沿链走次优区，不是退回首选位再被推开", 1, placed.getValue(2L).regionId)
        assertEquals(c2next.rect, placed.getValue(2L).rect)
        assertEquals("note3 没被挤，留在原位", c3.rect, placed.getValue(3L).rect)
        assertEquals(1L, evictedBy[2L])
    }

    @Test
    fun `自我退位释放单区占位后，被它推开的批注回自然位重竞`() {
        // ④a 的镜像情形（真机 ch=373「就像」00:48 回归）：短批注 2 的首选是扩展框（链首），
        // 第一阶段只能先用次选单区位 (20..120) 占位，把长批注 4 的单区候选 (100..300) 右推到 121.15；
        // 第二阶段短批注 2 升级占住扩展框 (400..560)、释放自己的单区占位——但长批注 4 被推走的位置
        // 再没人回头修正，引线从远处绕回锚点。§4.4「循环直到稳定」：占位释放后，同区被推离自然位
        // 的批注要回候选链重竞，落回自然位（④a 修的是「被推开后按链找回名次」，这里是反向的占位释放）。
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
        assertEquals("短批注升级占住扩展框", expanded2.rect, placed.getValue(2L).rect)
        assertEquals("长批注回自然位，不被释放的幽灵占位推到远处", single4.rect, placed.getValue(4L).rect)
        // 同一输入重跑一遍，结果必须逐字相同（稳定性）。
        val again = assignNoteSlots(notes, chains, listOf(area), metrics)
        assertEquals(placed.getValue(2L).rect, again.getValue(2L).rect)
        assertEquals(placed.getValue(4L).rect, again.getValue(4L).rect)
    }
}
