package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新版空白区布点的真机回归（2026-12-16）。
 *
 * 这些用例从 [noteBubblePlacements] 公共入口走完整条管道（切空白区 → 候选 → 落位），
 * 覆盖真机上用户指出的几处几何：侧位从区可见边界留 1em、窄侧位压到最小留白仍用本行，
 * 以及跨行选区上下同距时上方优先的候选规则（后者在 [NoteCandidatesTest] 里逐条断言）。
 */
class NoteBlankPlacementRegressionsTest {

    private fun rect(left: Float, top: Float, right: Float, bottom: Float) =
        Rect(left, top, right, bottom)

    @Test
    fun `本行左侧窄空白压到最小留白后仍优先于远处隔行`() {
        // 真机行 17：行带 2006.5–2093.5，左侧空白 20.6–218.5（宽 197.9），
        // 四字批注整句宽约 193.6，1em 留白时只够 3 个字，旧逻辑直接丢掉本行侧位、跑去远处隔行。
        val body = 57.22f
        val lines = listOf(
            NoteTextLine(
                rect = rect(125f, 1942f, 1137f, 2011f),
                blockId = 0,
                index = 0,
                charFirst = 0,
                charLast = 30,
                baseline = 1996.5f,
                inkTop = 1955.5f,
                inkBottom = 2006.5f,
                inkLeft = 126f,
                inkRight = 1110f,
            ),
            NoteTextLine(
                rect = rect(217.5f, 2011f, 1715f, 2080f),
                blockId = 0,
                index = 1,
                charFirst = 0,
                charLast = 30,
                baseline = 2065.5f,
                inkTop = 2024.5f,
                inkBottom = 2075.5f,
                inkLeft = 218.502f,
                inkRight = 1714f,
            ),
            NoteTextLine(
                rect = rect(125f, 2080f, 1715f, 2149f),
                blockId = 0,
                index = 2,
                charFirst = 0,
                charLast = 30,
                baseline = 2134.5f,
                inkTop = 2093.5f,
                inkBottom = 2144.5f,
                inkLeft = 125f,
                inkRight = 1715f,
            ),
        )
        val textInk = listOf(
            rect(126f, 1955.5f, 1110f, 2006.5f),
            rect(218.502f, 2024.5f, 1714f, 2075.5f),
            rect(125f, 2093.5f, 1715f, 2144.5f),
        )
        val notes = listOf(
            NoteInk(
                annotationId = 1L,
                text = "首次听说",
                argb = 0xff8800.toInt(),
                rects = listOf(rect(826.2f, 2011f, 919f, 2080f)),
            ),
        )
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 0f,
            contentRight = 1840f,
            contentBottom = 2300f,
            pageRight = 1840f,
            fontPx = body,
            pageBottom = 2300f,
            noteFramed = false,
        ).single()
        assertFalse("不能退回小图标：$bubble", bubble.compact)
        assertTrue("应落在本行左侧空白里，实际 left=${bubble.leftPx}", bubble.leftPx < 30f)
        assertTrue(
            "框右缘要留在本行左侧区里，实际 right=${bubble.leftPx + bubble.widthPx}",
            bubble.leftPx + bubble.widthPx <= 218.5f + 0.5f,
        )
        assertTrue(
            "纵向应在本行行带里，实际 top=${bubble.topPx}",
            bubble.topPx >= 2006.5f - 0.5f && bubble.topPx < 2093.5f,
        )
        assertEquals("整句一行", 1, bubble.maxLines)
    }

    @Test
    fun `高亮带右缘比字墨迹宽时侧位仍从带边留出 1em`() {
        // 真机行 4：「了」的选区末字墨迹到 420，高亮带铺到 447。右侧空白从 447 起，
        // 旧逻辑按字墨迹 420 量再夹到区边 447，框边直接贴住高亮带、引线没有间隔。
        val body = 57.22f
        val m = NoteMetrics(NoteStyle.forBody(body), framed = false)
        val lines = listOf(
            NoteTextLine(
                rect = rect(125f, 1114f, 447f, 1183f),
                blockId = 0,
                index = 0,
                charFirst = 0,
                charLast = 40,
                baseline = 1168.5f,
                inkTop = 1128.5f,
                inkBottom = 1173.5f,
                inkLeft = 134f,
                inkRight = 420f,
            ),
            NoteTextLine(
                rect = rect(125f, 1183f, 1715f, 1252f),
                blockId = 0,
                index = 1,
                charFirst = 0,
                charLast = 40,
                baseline = 1237.5f,
                inkTop = 1196.5f,
                inkBottom = 1247.5f,
                inkLeft = 127f,
                inkRight = 1715f,
            ),
        )
        val textInk = listOf(
            rect(134f, 1128.5f, 420f, 1173.5f),
            rect(127f, 1196.5f, 1715f, 1247.5f),
        )
        val notes = listOf(
            NoteInk(
                annotationId = 1L,
                text = "此处原书排版漏了句号和换行",
                argb = 0xff3366cc.toInt(),
                rects = listOf(rect(355f, 1114f, 420f, 1183f)),
            ),
        )
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 0f,
            contentRight = 1840f,
            contentBottom = 1252f,
            pageRight = 1840f,
            fontPx = body,
            pageBottom = 1300f,
            noteFramed = false,
            highlightBands = listOf(rect(125f, 1114f, 447f, 1183f)),
            contentTop = 1114f,
        ).single()
        assertFalse("不能退回小图标：$bubble", bubble.compact)
        assertEquals("框左缘从高亮带右缘 447 再留 1em（透明框扣内缩）", 447f + m.nearGapX, bubble.leftPx, 0.5f)
        assertEquals(
            "可见字缘离高亮带边正好 1em",
            447f + m.sideGap,
            bubble.leftPx + m.padX,
            0.5f,
        )
        assertTrue(
            "右缘不能越过版心右侧，实际 ${bubble.leftPx + bubble.widthPx}",
            bubble.leftPx + bubble.widthPx <= 1840f,
        )
    }

    @Test
    fun `上方角位从上一行可见字缘再留出 1em`() {
        // 真机「晨曦」：选区在带缩进的行，上一行末字墨迹到 420，右上区的左界就是 420。
        // 旧逻辑把框左缘夹到区界 420，直接贴住上一行文字；现在还要从区界再留 1em。
        val body = 57.22f
        val m = NoteMetrics(NoteStyle.forBody(body), framed = false)
        val lines = listOf(
            NoteTextLine(
                rect = rect(125f, 1666f, 447f, 1735f),
                blockId = 0,
                index = 0,
                charFirst = 0,
                charLast = 30,
                baseline = 1720f,
                inkTop = 1679.7f,
                inkBottom = 1724.7f,
                inkLeft = 125f,
                inkRight = 420f,
            ),
            NoteTextLine(
                rect = rect(217.5f, 1735f, 1715f, 1804f),
                blockId = 0,
                index = 1,
                charFirst = 0,
                charLast = 30,
                baseline = 1789f,
                inkTop = 1748.7f,
                inkBottom = 1793.7f,
                inkLeft = 218.5f,
                inkRight = 1715f,
            ),
        )
        val textInk = listOf(
            rect(134f, 1679.7f, 420f, 1724.7f),
            rect(218.5f, 1748.7f, 1715f, 1793.7f),
        )
        val notes = listOf(
            NoteInk(
                annotationId = 1L,
                text = "晨曦里的第一缕光",
                argb = 0xff3366cc.toInt(),
                rects = listOf(rect(217.5f, 1735f, 872.2f, 1804f)),
            ),
        )
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 0f,
            contentRight = 1840f,
            contentBottom = 1804f,
            pageRight = 1840f,
            fontPx = body,
            pageBottom = 1840f,
            noteFramed = false,
            contentTop = 1666f,
        ).single()
        assertFalse("不能退回小图标：$bubble", bubble.compact)
        assertTrue("应落在选区上方，实际 top=${bubble.topPx}", bubble.topPx < 1735f)
        assertEquals(
            "右上框左缘 = 上一行可见字缘 420 + 区界留白（透明框折算到可见字缘 1em）",
            420f + m.nearGapX,
            bubble.leftPx,
            0.5f,
        )
        assertEquals(420f + m.sideGap, bubble.leftPx + m.padX, 0.5f)
    }

    @Test
    fun `下方角位从下一行可见字缘再留出 1em`() {
        // 真机「协调的交响乐」：选区在倒数第二行，下一行短行右侧空白从 788 起。
        // 旧逻辑 max(区左界, x1+1em) 会取 788 让框贴住下一行文字；现在从区左界再留 1em。
        val body = 57.22f
        val m = NoteMetrics(NoteStyle.forBody(body), framed = false)
        val lines = listOf(
            NoteTextLine(
                rect = rect(125f, 2218f, 1715f, 2287f),
                blockId = 0,
                index = 0,
                charFirst = 0,
                charLast = 40,
                baseline = 2272f,
                inkTop = 2231.7f,
                inkBottom = 2276.7f,
                inkLeft = 125f,
                inkRight = 1715f,
            ),
            NoteTextLine(
                rect = rect(125f, 2287f, 815f, 2356f),
                blockId = 0,
                index = 1,
                charFirst = 0,
                charLast = 12,
                baseline = 2341f,
                inkTop = 2300.7f,
                inkBottom = 2345.7f,
                inkLeft = 129f,
                inkRight = 788f,
            ),
        )
        val textInk = listOf(
            rect(125f, 2231.7f, 1715f, 2276.7f),
            rect(129f, 2300.7f, 788f, 2345.7f),
        )
        val notes = listOf(
            NoteInk(
                annotationId = 1L,
                text = "协调的交响乐",
                argb = 0xff3366cc.toInt(),
                rects = listOf(rect(734.4f, 2218f, 1050f, 2287f)),
            ),
        )
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 0f,
            contentRight = 1840f,
            contentBottom = 2356f,
            pageRight = 1840f,
            fontPx = body,
            pageBottom = 2400f,
            noteFramed = false,
            contentTop = 2218f,
        ).single()
        assertFalse("不能退回小图标：$bubble", bubble.compact)
        assertTrue("应落在选区下方，实际 top=${bubble.topPx}", bubble.topPx >= 2287f - 0.5f)
        assertEquals(
            "右下框左缘 = 下一行可见字缘 788 + 区界留白（透明框折算到可见字缘 1em）",
            788f + m.nearGapX,
            bubble.leftPx,
            0.5f,
        )
        assertEquals(788f + m.sideGap, bubble.leftPx + m.padX, 0.5f)
    }
}
