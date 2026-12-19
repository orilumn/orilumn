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

    @Test
    fun `隔行向下扩展框的收窄通道不挤掉上一行锚点的正右候选`() {
        // 真机 2026-12-17 ch=373 页 4274-4889（世界按日志几何等比搭）：
        // 长批注 45 字（锚「修复」在行 18），任何单区放不下整句，串 20/21 行右侧扩成两行框；
        // 短批注 4 字（锚「变化呢？」在行 19 行尾附近），第一候选是本行正右单区。
        // 旧口径：扩展框的竖直通道按框全宽留（框顶上方 1em 整条 604.5→1819.4），
        // 压住短批注的正右槽位 → §4.1 长先占 → 短批注被挤去 22em 外的左边距，引线还交叉。
        // 新口径（§4.3，2026-12-17）：竖直通道只留框与锚字（「修复」677→769）的交集带，
        // 正右槽位不再冲突，两条各就各位。
        // 正文字号 57.22：真机旁注字号 ≈41.2（扩展框高 113.8 ÷ 2 行），57.22 × 0.72 ≈ 41.2。
        val body = 57.22f
        // 行盒与墨迹缘取自真机 NOTE-DBG-LINE（i=17..22）。
        val lines = listOf(
            NoteTextLine(rect(125f, 1423f, 1715f, 1492f), 0, 0, 0, 34, 1477.5f, inkTop = 1437.5f, inkBottom = 1486.5f, inkLeft = 128f, inkRight = 1715f),
            NoteTextLine(rect(125f, 1492f, 1091f, 1561f), 0, 1, 0, 20, 1546.5f, inkTop = 1506.5f, inkBottom = 1555.5f, inkLeft = 130f, inkRight = 1064f),
            NoteTextLine(rect(217.5f, 1561f, 1367.5f, 1630f), 0, 2, 0, 24, 1615.5f, inkTop = 1575.5f, inkBottom = 1624.5f, inkLeft = 240.5f, inkRight = 1345.5f),
            NoteTextLine(rect(217.5f, 1630f, 631.5f, 1699f), 0, 3, 0, 8, 1684.5f, inkTop = 1644.5f, inkBottom = 1693.5f, inkLeft = 217.5f, inkRight = 604.5f),
            NoteTextLine(rect(217.5f, 1699f, 493.5f, 1768f), 0, 4, 0, 5, 1753.5f, inkTop = 1713.5f, inkBottom = 1762.5f, inkLeft = 218.5f, inkRight = 462.5f),
            NoteTextLine(rect(217.5f, 1768f, 1715f, 1837f), 0, 5, 0, 32, 1822.5f, inkTop = 1782.5f, inkBottom = 1831.5f, inkLeft = 218.5f, inkRight = 1715f),
        )
        val textInk = lines.map { rect(it.inkLeft, it.inkTop, it.inkRight, it.inkBottom) }
        val notes = listOf(
            NoteInk(
                annotationId = 1L,
                text = "还是要改成距离优先，页面/段落上方优先，短行右侧优先，折行少优先。空间不足直接折叠成图标。",
                argb = 0xff1e88e4.toInt(),
                rects = listOf(rect(677f, 1492f, 769f, 1561f)),
                charStart = 12,
                charEnd = 14,
            ),
            NoteInk(
                annotationId = 2L,
                text = "弹性形变",
                argb = 0xfffb8c00.toInt(),
                rects = listOf(rect(1137.5f, 1561f, 1321.5f, 1630f)),
                charStart = 19,
                charEnd = 23,
            ),
        )
        val placed = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 20.6f,
            contentRight = 1819.4f,
            contentBottom = 1900f,
            pageRight = 1840f,
            fontPx = body,
            pageBottom = 1900f,
            noteFramed = false,
            contentTop = 1423f,
        )
        val short = placed.single { it.annotationId == 2L }
        val long = placed.single { it.annotationId == 1L }

        assertFalse("短批注不能退回小图标：$short", short.compact)
        assertFalse("长批注不能退回小图标：$long", long.compact)
        assertEquals("短批注一行放下", 1, short.maxLines)
        assertEquals("长批注在扩展框里两行", 2, long.maxLines)
        assertTrue(
            "短批注应落在自己这行的正右空白（锚字右缘 1321.5 之外），实际 left=${short.leftPx}",
            short.leftPx > 1321.5f,
        )
        assertTrue(
            "短批注纵向应在本行行带里（1555.5–1644.5），实际 top=${short.topPx}",
            short.topPx >= 1551f && short.topPx < 1645f,
        )
        assertTrue(
            "长批注框应在下方两行（顶 1643.7 附近），实际 top=${long.topPx}",
            long.topPx > 1630f && long.topPx < 1700f,
        )
        val overlapX = minOf(short.leftPx + short.widthPx, long.leftPx + long.widthPx) -
            maxOf(short.leftPx, long.leftPx)
        val overlapY = minOf(short.topPx + short.heightPx, long.topPx + long.heightPx) -
            maxOf(short.topPx, long.topPx)
        assertTrue("两条批注不该叠在一起（重叠 ${overlapX}×${overlapY}）", overlapX <= 0f || overlapY <= 0f)
    }

    @Test
    fun `透明框落进比旁注行高矮一点的段间距区，而不是上一行行侧区`() {
        // 真机 ch=373「多小？」（id=320）：上一段末行与下一段首行之间的段间距高 56.3px，
        // 按字墨迹高 39.1px 收进区表、够一行透明框；整行行盒高 56.9px 比区高 0.6px。
        // 旧逻辑在竞争按框高筛候选，段间距区第一候选被整条丢掉，只能落上一行行侧区。
        val body = 57.22f
        val m = NoteMetrics(NoteStyle.forBody(body), framed = false)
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
        val textInk = lines.map { rect(it.inkLeft, it.inkTop, it.inkRight, it.inkBottom) }
        val notes = listOf(
            NoteInk(
                annotationId = 320L,
                text = "多小？",
                argb = 0xff3366cc.toInt(),
                rects = listOf(rect(1435.1f, 1203f, 1574.6f, 1268f)),
                charStart = 30,
                charEnd = 33,
            ),
        )
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 125f,
            contentRight = 1715f,
            contentBottom = 1268f,
            pageRight = 1840f,
            fontPx = body,
            pageBottom = 1400f,
            noteFramed = false,
            contentTop = 1092f,
        ).single()
        assertFalse("不能退回小图标：$bubble", bubble.compact)
        val inkTop = bubble.topPx + m.inkTopInset
        val inkBottom = inkTop + m.inkHeight(bubble.maxLines)
        assertTrue(
            "字墨迹要落进段间距区 1157.0–1213.3（上一行行侧区在 1099.5）：top=$inkTop bottom=$inkBottom",
            inkTop >= 1157f - 0.5f && inkBottom <= 1213.3f + 0.5f,
        )
    }
}
