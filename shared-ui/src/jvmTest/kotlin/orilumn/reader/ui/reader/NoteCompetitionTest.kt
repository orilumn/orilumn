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
 * 输的那条沿自己的候选链找次优位置。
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
}
