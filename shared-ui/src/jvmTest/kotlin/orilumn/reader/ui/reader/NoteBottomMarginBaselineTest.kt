package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 桌面日志 2026-12-27 10:59 ch=373 id=11「这是新增的一个批注…」的两个复现：
 *
 * 1. 落在下方段间距区（区 39，line=27，34px 高）：推算基线（邻行 27 基线 + 一个行盒高）
 *    落在区外，单区候选被夹到区顶（lo），基线对齐丢失；应先串到下方页边距带（区 40）
 *    扩框对齐，而不是贴区边。
 * 2. 引线从下方页边距带上行，隔着一行正文：锚点两字中缝（x=617）与隔行两字中缝
 *    对齐，竖直线穿过两道字缝是干净的，应画直线，不应绕成两折。
 */
class NoteBottomMarginBaselineTest {

    private fun rect(l: Float, t: Float, r: Float, b: Float) = Rect(l, t, r, b)

    @Test
    fun `下方段间距区基线够不着时串页边距带对齐，不贴区边`() {
        val metrics = NoteMetrics(NoteStyle(fontPx = 24f), framed = false)
        val lines = listOf(
            NoteTextLine(
                rect = rect(130.5f, 1242f, 989f, 1284f),
                blockId = 194,
                index = 0,
                charFirst = 4750,
                charLast = 4810,
                baseline = 1275f,
                inkLeft = 143.5f,
                inkRight = 988f,
            ),
            NoteTextLine(
                rect = rect(75f, 1284f, 989f, 1326f),
                blockId = 194,
                index = 1,
                charFirst = 4811,
                charLast = 4850,
                baseline = 1317f,
                inkLeft = 75f,
                inkRight = 989f,
            ),
        )
        val regions = listOf(
            NoteBlankRegion(39, NoteRegionKind.PARAGRAPH_GAP, rect(12f, 1323f, 1052f, 1357f), 1, 194),
            NoteBlankRegion(40, NoteRegionKind.PAGE_MARGIN, rect(75f, 1357f, 989f, 1435f), 1, 194),
        )
        val note = NoteInk(
            annotationId = 11L,
            text = "这是新增的一个批注",
            argb = 0,
            rects = listOf(rect(588.7f, 1242f, 645.3f, 1284f)),
            charStart = 4796,
            charEnd = 4798,
        )
        val candidates = noteSlotCandidates(
            ink = note,
            lines = lines,
            regions = regions,
            metrics = metrics,
            sizer = EstimatedNoteTextSizer,
            contentLeft = 75f,
            contentRight = 989f,
        )
        val below = candidates.filter { it.side == NoteSide.BELOW }
        assertTrue("应有下方候选：$candidates", below.isNotEmpty())
        val chosen = below.first()
        // 推算基线 = 邻行 27 基线 1317 + 行高 42 = 1359；框顶 = 基线 - baselineInset。
        val expectedTop = 1359f - metrics.baselineInset
        assertTrue(
            "串页边距带扩框对齐后框顶应等于推算基线对齐值 ${expectedTop}，实际 ${chosen.rect.top}（候选 $candidates）",
            chosen.expanded && kotlin.math.abs(chosen.rect.top - expectedTop) <= 0.01f,
        )
    }

    @Test
    fun `隔行两字中缝对齐时竖直线穿过两道字缝，不绕两折`() {
        val bubble = rect(12f, 1320.6f, 983.4f, 1353.8f)
        val anchorGlyphs = listOf(
            rect(588.7f, 1242f, 617f, 1284f),
            rect(617f, 1242f, 645.3f, 1284f),
        )
        // 隔行（line 27）两字墨迹收窄，缝在 614..620，中点 617 与锚点中缝对齐。
        val interveningGlyphs = listOf(
            rect(588f, 1288f, 614f, 1315f),
            rect(620f, 1288f, 645f, 1315f),
        )
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = anchorGlyphs,
            glyphs = anchorGlyphs + interveningGlyphs,
            lineH = 33.12f,
            side = NoteSide.BELOW,
            lineBoxes = listOf(rect(130.5f, 1242f, 989f, 1284f), rect(75f, 1284f, 989f, 1326f)),
            bubbleSolid = false,
            noteLines = 1,
        )
        assertTrue("引线要画出来：$arrow", arrow != null)
        val straight = arrow as? NoteArrow.Straight
        assertTrue(
            "两字中缝对齐时应画一条竖直线走缝（614..620），实际：$arrow",
            straight != null && straight.start.x in 614f..620f && straight.end.x in 614f..620f,
        )
    }

    @Test
    fun `隔行两字墨迹相接时竖直线走缝坐标，不绕两折`() {
        val bubble = rect(12f, 1320.6f, 983.4f, 1353.8f)
        val anchorGlyphs = listOf(
            rect(588.7f, 1242f, 617f, 1284f),
            rect(617f, 1242f, 645.3f, 1284f),
        )
        // 隔行两字墨迹相接于 617（±2px 退开都落进字里），缝坐标本身贴边可走。
        val interveningGlyphs = listOf(
            rect(588f, 1288f, 617f, 1315f),
            rect(617f, 1288f, 645f, 1315f),
        )
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = anchorGlyphs,
            glyphs = anchorGlyphs + interveningGlyphs,
            lineH = 33.12f,
            side = NoteSide.BELOW,
            lineBoxes = listOf(rect(130.5f, 1242f, 989f, 1284f), rect(75f, 1284f, 989f, 1326f)),
            bubbleSolid = false,
            noteLines = 1,
        )
        assertTrue("引线要画出来：$arrow", arrow != null)
        val straight = arrow as? NoteArrow.Straight
        assertTrue(
            "墨迹相接时应画一条竖直线走缝坐标 617，实际：$arrow",
            straight != null && kotlin.math.abs(straight.start.x - 617f) <= 0.5f &&
                kotlin.math.abs(straight.end.x - 617f) <= 0.5f,
        )
    }
}
