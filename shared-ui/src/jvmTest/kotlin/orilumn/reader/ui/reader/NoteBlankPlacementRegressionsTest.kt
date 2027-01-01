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
 * 覆盖真机上用户指出的几处几何：侧位从区可见边界留 1rem、窄侧位压到最小留白仍用本行，
 * 以及跨行选区上下同距时上方优先的候选规则（后者在 [NoteCandidatesTest] 里逐条断言）。
 */
class NoteBlankPlacementRegressionsTest {

    private fun rect(left: Float, top: Float, right: Float, bottom: Float) =
        Rect(left, top, right, bottom)

    @Test
    fun `本行左侧窄空白压到最小留白后仍优先于远处隔行`() {
        // 真机行 17：行带 2006.5–2093.5，左侧空白 20.6–218.5（宽 197.9），
        // 四字批注整句宽约 193.6，1rem 留白时只够 3 个字，旧逻辑直接丢掉本行侧位、跑去远处隔行。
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
    fun `高亮带右缘比字墨迹宽时侧位仍从带边留出 1rem`() {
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
        assertEquals("框左缘从高亮带右缘 447 再留 1rem（透明框扣内缩）", 447f + m.nearGapX, bubble.leftPx, 0.5f)
        assertEquals(
            "可见字缘离高亮带边正好 1rem",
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
    fun `行末标点的落墨带比字墨迹宽时侧位从带边留出 1rem 且引线够长`() {
        // 真机 id=335（2027-01-01）：修订（划线）+ 批注，行末「。」的墨迹只到 415.4，
        // 落墨带铺到整字格右缘 446.3。划线不会进 highlightBands 障碍，旧候选只按字墨迹
        // 415.4 量 1rem，框边落在 457.1，离带边只剩约 10.8px，横线短得几乎看不见、
        // 还被 `shortTail` 判成画不下而绕成框顶 stub。侧位必须从本条自己的落墨带边量。
        val body = 57.22f
        val m = NoteMetrics(NoteStyle.forBody(body), framed = false)
        val lines = listOf(
            NoteTextLine(
                rect = rect(215f, 1024f, 1715.9f, 1092f),
                blockId = 0,
                index = 0,
                charFirst = 0,
                charLast = 30,
                baseline = 1077.5f,
                inkTop = 1038f,
                inkBottom = 1086.5f,
                inkLeft = 216f,
                inkRight = 1714f,
            ),
            NoteTextLine(
                rect = rect(125f, 1092f, 446.3f, 1160f),
                blockId = 0,
                index = 1,
                charFirst = 0,
                charLast = 30,
                baseline = 1145.5f,
                inkTop = 1104f,
                inkBottom = 1155f,
                inkLeft = 133f,
                inkRight = 415.4f,
            ),
            NoteTextLine(
                rect = rect(215f, 1160f, 1715.9f, 1228f),
                blockId = 1,
                index = 2,
                charFirst = 31,
                charLast = 60,
                baseline = 1213.5f,
                inkTop = 1174.5f,
                inkBottom = 1217.5f,
                inkLeft = 216f,
                inkRight = 1714f,
            ),
        )
        val textInk = listOf(
            rect(216f, 1038f, 1714f, 1086.5f),
            rect(133f, 1104f, 415.4f, 1155f),
            rect(216f, 1174.5f, 1714f, 1217.5f),
        )
        val band = rect(354.5f, 1092f, 446.3f, 1160f)
        val underline = rect(354.5f, 1151.5f, 446.3f, 1155.5f)
        val period = rect(401.4f, 1136.46f, 415.4f, 1149.46f)
        val notes = listOf(
            NoteInk(
                annotationId = 335L,
                text = "此处原书排版漏了句号和换行",
                argb = 0xff8a2be2.toInt(),
                rects = listOf(band),
                arrowRects = listOf(period),
                rowBoxEntry = true,
                underlineRects = listOf(underline),
                charStart = 18,
                charEnd = 31,
            ),
        )
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = listOf(period)),
            contentLeft = 0f,
            contentRight = 1840f,
            contentBottom = 1300f,
            pageRight = 1840f,
            fontPx = body,
            pageBottom = 1300f,
            noteFramed = false,
            contentTop = 1086.5f,
        ).single()
        assertFalse("不能退回小图标：$bubble", bubble.compact)
        assertEquals("框左缘从落墨带右缘 446.3 再留 1rem（透明框扣内缩）", 446.3f + m.nearGapX, bubble.leftPx, 0.5f)
        assertEquals(
            "可见字缘离落墨带边正好 1rem",
            446.3f + m.sideGap,
            bubble.leftPx + m.padX,
            0.5f,
        )
        val arrow = bubble.arrow
        assertTrue("应从框左侧画一条水平直线，实际=$arrow", arrow is NoteArrow.Straight)
        val straight = arrow as NoteArrow.Straight
        assertEquals("起点落在框左边", bubble.leftPx, straight.start.x, 0.5f)
        assertEquals("终点停在落墨带边", 446.3f, straight.end.x, 0.5f)
        assertEquals("横线水平", straight.start.y, straight.end.y, 0.01f)
        assertTrue(
            "横线落在锚行竖向范围内：y=${straight.start.y}",
            straight.start.y in 1092f..1160f,
        )
        assertTrue(
            "横段要有足够长度，不再只剩几像素：${straight.end.x - straight.start.x}",
            straight.start.x - straight.end.x >= m.nearGapX - 1f,
        )
    }

    @Test
    fun `上方角位从上一行可见字缘再留出 1rem`() {
        // 真机「晨曦」：选区在带缩进的行，上一行末字墨迹到 420，右上区的左界就是 420。
        // 旧逻辑把框左缘夹到区界 420，直接贴住上一行文字；现在还要从区界再留 1rem。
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
            "右上框左缘 = 上一行可见字缘 420 + 区界留白（透明框折算到可见字缘 1rem）",
            420f + m.nearGapX,
            bubble.leftPx,
            0.5f,
        )
        assertEquals(420f + m.sideGap, bubble.leftPx + m.padX, 0.5f)
    }

    @Test
    fun `下方角位从下一行可见字缘再留出 1rem`() {
        // 真机「协调的交响乐」：选区在倒数第二行，下一行短行右侧空白从 788 起。
        // 旧逻辑 max(区左界, x1+1em) 会取 788 让框贴住下一行文字；现在从区左界再留 1rem。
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
            obstacles = NoteObstacles(
                textInk = textInk,
                textLines = lines,
                arrowInk = textInk,
                // 用例是真机页的片段：真机上版心上方还有正文，这里用一个图形障碍代表。
                // 不填的话上边距带（2026-12-23 起切带）成了巨型幻影空白区，
                // 同距「上优先下」会把下方角位翻到版心上方去。
                figures = listOf(rect(0f, 0f, 1840f, 2218f)),
            ),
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
            "右下框左缘 = 下一行可见字缘 788 + 区界留白（透明框折算到可见字缘 1rem）",
            788f + m.nearGapX,
            bubble.leftPx,
            0.5f,
        )
        assertEquals(788f + m.sideGap, bubble.leftPx + m.padX, 0.5f)
    }

    @Test
    fun `隔行向下扩展框不挤掉上一行锚点的正右候选`() {
        // 真机 2026-12-17 ch=373 页 4274-4889（世界按日志几何等比搭）：
        // 长批注 45 字（锚「修复」在行 18），任何单区放不下整句，串 20/21 行右侧扩成两行框；
        // 短批注 4 字（锚「变化呢？」贴行尾，按 2026-12-19 侧位优先口径右侧优先），第一候选是本行正右单区。
        // 2026-12-27 起删掉 1rem 通道独占规则，竞争只按实际矩形判冲突：
        // 扩展框与短批注的正右槽位错开不重叠，两条各就各位。
        // 正文字号 57.22：真机旁注字号 ≈41.2（扩展框高 113.8 ÷ 2 行），57.22 × 0.72 ≈ 41.2。
        val body = 57.22f
        // 行盒与墨迹缘取自真机 NOTE-DBG-LINE（i=17..22）。
        val lines = listOf(
            NoteTextLine(rect(125f, 1423f, 1715f, 1492f), 0, 0, 0, 34, 1477.5f, inkTop = 1437.5f, inkBottom = 1486.5f, inkLeft = 128f, inkRight = 1715f),
            NoteTextLine(rect(125f, 1492f, 1091f, 1561f), 0, 1, 0, 20, 1546.5f, inkTop = 1506.5f, inkBottom = 1555.5f, inkLeft = 130f, inkRight = 1064f),
            NoteTextLine(rect(217.5f, 1561f, 1367.5f, 1630f), 0, 2, 0, 22, 1615.5f, inkTop = 1575.5f, inkBottom = 1624.5f, inkLeft = 240.5f, inkRight = 1345.5f),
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
            obstacles = NoteObstacles(
                textInk = textInk,
                textLines = lines,
                arrowInk = textInk,
                // 同上：片段世界的版心上方用图形障碍占住，别让上边距带成幻影空白区。
                figures = listOf(rect(0f, 0f, 1840f, 1423f)),
            ),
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
    fun `段间距与下一行行侧区同名次时整段空白优先，批注折两行落进段间距并上移一行`() {
        // 真机 2026-12-19 ch=373 页 4404-4834（id=317 锚「修复」行 11）：
        // 「修复」下（行 11 后）的段间距整行宽、高 67，放不下 45 字批注（需两行）；
        // 向下只能串到行 12 右侧窄行侧区（x=1245→1819.4），交集把框收窄成页边竖框、
        // 要折 4 行，不应采用。下一个可用的整段空白是行 12「如何才能让弹簧……」
        // 下方的段间距（同样高 67、整行宽），向下串到行 13 右侧短行空白
        // （x=511→1819.4）得到两行宽框（顶 1498.3、左 511），正是原行 13 右侧
        // 两行框往上平移一行。
        // 这个段间距扩展框与行 13 行侧区的单区候选名次其余项全平（d=1、下方、
        // 隔 1 行、横向 0）；旧排序把「单区先于扩展框」放在「区类型」前，单区先取、
        // 段间距空着；改为整段空白优先于伸进同一片空白的行侧区后，段间距扩展框
        // 排第一并由竞争第二阶段提回。
        // 行盒、墨迹缘与段界取自真机 NOTE-DBG-LINE / NOTE-DBG-REGION / NOTE-DBG-NOTE。
        val body = 57.22f
        val lines = listOf(
            NoteTextLine(rect(125f, 1203f, 1715f, 1268f), 0, 0, 0, 420, 1251.3f, inkTop = 1203f, inkBottom = 1268f, inkLeft = 127f, inkRight = 1713f),
            NoteTextLine(rect(125f, 1268f, 1715f, 1333f), 0, 1, 0, 420, 1316.3f, inkTop = 1268f, inkBottom = 1333f, inkLeft = 128f, inkRight = 1713f),
            NoteTextLine(rect(125f, 1333f, 999f, 1398f), 0, 2, 0, 420, 1381.3f, inkTop = 1333f, inkBottom = 1387.3f, inkLeft = 127f, inkRight = 971f),
            NoteTextLine(rect(125f, 1444f, 1275f, 1509f), 1, 3, 0, 420, 1492.3f, inkTop = 1454.3f, inkBottom = 1498.3f, inkLeft = 156f, inkRight = 1245f),
            NoteTextLine(rect(125f, 1555f, 539f, 1620f), 2, 4, 0, 420, 1603.3f, inkTop = 1565.3f, inkBottom = 1608.3f, inkLeft = 127f, inkRight = 511f),
            NoteTextLine(rect(125f, 1666f, 401f, 1731f), 3, 5, 0, 420, 1714.3f, inkTop = 1666f, inkBottom = 1731f, inkLeft = 127f, inkRight = 370f),
            NoteTextLine(rect(125f, 1777f, 1715f, 1842f), 4, 6, 0, 420, 1825.3f, inkTop = 1777f, inkBottom = 1842f, inkLeft = 128f, inkRight = 1713f),
        )
        val textInk = lines.map { rect(it.inkLeft, it.inkTop, it.inkRight, it.inkBottom) }
        val notes = listOf(
            NoteInk(
                annotationId = 317L,
                text = "还是要改成距离优先，页面/段落上方优先，短行右侧优先，折行少优先。空间不足直接折叠成图标。",
                argb = 0xff1e88e4.toInt(),
                rects = listOf(rect(585f, 1333f, 677f, 1398f)),
                arrowRects = listOf(rect(585f, 1333f, 677f, 1398f)),
                charStart = 373,
                charEnd = 375,
            ),
        )
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 20.6f,
            contentRight = 1819.4f,
            contentBottom = 1900f,
            pageRight = 1840f,
            fontPx = body,
            pageBottom = 1900f,
            noteFramed = false,
            contentTop = 1203f,
        ).single()
        assertFalse("不能退回小图标：$bubble", bubble.compact)
        assertEquals("原句仍折成两行，不因收窄的相邻扩展框折成四行", 2, bubble.maxLines)
        // 2026-12-25 推算行改按区邻行：区上缘坐的行 12（基线 1492.3）推一个行盒高 = 1557.3，
        // 在扩展框内；首行基线对齐它，框顶 = 1557.3 − 基线内缩（透明口径 0.99em）。
        // 旧值 1498.3 是框顶——推算线（选区末行推）在框外、夹取 coincident 到框顶的巧合。
        val noteEm = body * NOTE_BUBBLE_FONT_RATIO
        assertEquals(
            "首行基线对齐区邻行推算行（1492.3 + 65 = 1557.3），框顶 = 推算 − 基线内缩",
            1557.3f - noteEm * (NOTE_BUBBLE_INK_TOP_RATIO + NOTE_BUBBLE_INK_RATIO),
            bubble.topPx,
            0.5f,
        )
        // 折行框按新规则收窄到两行的最小宽度，不再铺满扩展框：左缘对齐锚点选区左缘 585。
        assertEquals(
            "折行框收窄后对齐锚点选区左缘 585",
            585.0f,
            bubble.leftPx,
            0.5f,
        )
    }

    @Test
    fun `有底色时扩展框远侧留半字空隙，开放边不留（真机 ch=373「修复」同几何）`() {
        // 与上一条同一现场几何（ch=373 页 4404-4834，id=317 锚「修复」），只把底色打开：
        // 扩展框左缘 511 是行 13 字尾墨迹缘（非行带边界）→ 留 0.5em；右缘 1819.4 与
        // 行带边界重合（页边距、开放边）→ 不留。折两行、收窄后仍放得下，碰不到压向 0。
        val body = 57.22f
        val m = NoteMetrics(NoteStyle.forBody(body), framed = true)
        val lines = listOf(
            NoteTextLine(rect(125f, 1203f, 1715f, 1268f), 0, 0, 0, 420, 1251.3f, inkTop = 1203f, inkBottom = 1268f, inkLeft = 127f, inkRight = 1713f),
            NoteTextLine(rect(125f, 1268f, 1715f, 1333f), 0, 1, 0, 420, 1316.3f, inkTop = 1268f, inkBottom = 1333f, inkLeft = 128f, inkRight = 1713f),
            NoteTextLine(rect(125f, 1333f, 999f, 1398f), 0, 2, 0, 420, 1381.3f, inkTop = 1333f, inkBottom = 1387.3f, inkLeft = 127f, inkRight = 971f),
            NoteTextLine(rect(125f, 1444f, 1275f, 1509f), 1, 3, 0, 420, 1492.3f, inkTop = 1454.3f, inkBottom = 1498.3f, inkLeft = 156f, inkRight = 1245f),
            NoteTextLine(rect(125f, 1555f, 539f, 1620f), 2, 4, 0, 420, 1603.3f, inkTop = 1565.3f, inkBottom = 1608.3f, inkLeft = 127f, inkRight = 511f),
            NoteTextLine(rect(125f, 1666f, 401f, 1731f), 3, 5, 0, 420, 1714.3f, inkTop = 1666f, inkBottom = 1731f, inkLeft = 127f, inkRight = 370f),
            NoteTextLine(rect(125f, 1777f, 1715f, 1842f), 4, 6, 0, 420, 1825.3f, inkTop = 1777f, inkBottom = 1842f, inkLeft = 128f, inkRight = 1713f),
        )
        val textInk = lines.map { rect(it.inkLeft, it.inkTop, it.inkRight, it.inkBottom) }
        val notes = listOf(
            NoteInk(
                annotationId = 317L,
                text = "还是要改成距离优先，页面/段落上方优先，短行右侧优先，折行少优先。空间不足直接折叠成图标。",
                argb = 0xff1e88e4.toInt(),
                rects = listOf(rect(585f, 1333f, 677f, 1398f)),
                arrowRects = listOf(rect(585f, 1333f, 677f, 1398f)),
                charStart = 373,
                charEnd = 375,
            ),
        )
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 20.6f,
            contentRight = 1819.4f,
            contentBottom = 1900f,
            pageRight = 1840f,
            fontPx = body,
            pageBottom = 1900f,
            noteFramed = true,
            contentTop = 1203f,
        ).single()
        assertFalse("不能退回小图标：$bubble", bubble.compact)
        assertEquals("整句仍折两行：收窄 0.5em 后放得下，不压向 0", 2, bubble.maxLines)
        // 折行框按新规则收窄到两行的最小宽度，不再铺满扩展框：左缘对齐锚点选区左缘 585。
        assertEquals(
            "折行框收窄后对齐锚点选区左缘 585",
            585.0f,
            bubble.leftPx,
            0.5f,
        )
        // 与透明框同一条推算行规则：区上缘邻行（行 12）基线 + 一个行盒高 = 1557.3，首行对齐它。
        assertEquals(
            "落位与透明框同一格（顶不动）：首行基线 = 1557.3",
            1557.3f - body * NOTE_BUBBLE_FONT_RATIO * (NOTE_BUBBLE_INK_TOP_RATIO + NOTE_BUBBLE_INK_RATIO),
            bubble.topPx,
            0.5f,
        )
        assertTrue(
            "收窄后的框不越过版心右缘：${bubble.leftPx + bubble.widthPx}",
            bubble.leftPx + bubble.widthPx <= 1819.4f + 0.5f,
        )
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
        // §2.4 / §3.4：透明框按推算基线（下一行基线 − 行盒高）落位，字墨迹顶可探出
        // 段间距区上缘（上一行行侧区在 1099.5），但墨迹底不压下一行墨迹顶 1213.3。
        val inferred = lines[1].baseline - lines[1].rect.height
        assertEquals(
            "框顶按推算基线落位（不是贴上一行行侧区）：top=${bubble.topPx}",
            inferred - m.baselineInset,
            bubble.topPx,
            0.5f,
        )
        assertTrue(
            "字墨迹底不压下一行墨迹顶 1213.3：top=$inkTop bottom=$inkBottom",
            inkTop >= 1092f - 0.5f && inkBottom <= 1213.3f + 0.5f,
        )
    }

    @Test
    fun `首行批注在版心内上沿空白不足一行时落进上边距带`() {
        // 2026-12-23 用户定口：上下边距也作为空白区（取与版心同宽的部分）。
        // 首行墨迹顶着版心上缘（版心内空白不足一行旁注高），上边距带是首行批注唯一的
        // 上方位置：框应落进版心上方、底边贴版心上缘，横向不越版心。
        val body = 48f
        val m = NoteMetrics(NoteStyle.forBody(body), framed = false)
        val lines = listOf(
            NoteTextLine(
                rect = rect(50f, 100f, 550f, 140f),
                blockId = 0,
                index = 0,
                charFirst = 0,
                charLast = 10,
                baseline = 134f,
                inkTop = 102f,
                inkBottom = 138f,
                inkLeft = 50f,
                inkRight = 550f,
            ),
        )
        val textInk = listOf(rect(50f, 102f, 550f, 138f))
        val notes = listOf(
            NoteInk(
                annotationId = 1L,
                text = "测试批注",
                argb = 0xff8800.toInt(),
                rects = listOf(rect(200f, 102f, 320f, 138f)),
            ),
        )
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 50f,
            contentRight = 550f,
            contentBottom = 140f,
            pageRight = 600f,
            fontPx = body,
            pageBottom = 240f,
            noteFramed = false,
            contentTop = 100f,
        ).single()
        assertFalse("不能退回小图标：$bubble", bubble.compact)
        assertTrue(
            "框要落在版心上方（上边距带 ${m.edge}–100）：top=${bubble.topPx}",
            bubble.topPx >= m.edge - 0.5f,
        )
        // §2.4：透明框的上下透明行距可探出上边距带，整框底可伸进版心上缘；
        // 判据是字墨迹底不压版心上缘（推算基线 = 首行基线 − 行盒高 = 94）。
        val inkBottom = bubble.topPx + m.inkTopInset + m.inkHeight(bubble.maxLines)
        assertTrue(
            "字墨迹底贴版心上缘、不压首行墨迹：inkBottom=$inkBottom",
            inkBottom <= 100f + 0.5f,
        )
        assertTrue("横向在版心宽内：left=${bubble.leftPx}", bubble.leftPx >= 50f - 0.5f)
        assertTrue(
            "横向不越版心右缘：right=${bubble.leftPx + bubble.widthPx}",
            bubble.leftPx + bubble.widthPx <= 550f + 0.5f,
        )
    }

    @Test
    fun `末行批注落进下边距带而不是更远的正上`() {
        // 下边距带对末行选区是相邻（角位，d=0），上边距带要隔一行（正上，d=1）：
        // 按名次距离，批注应落进下边距带、顶边贴版心下缘。
        val body = 48f
        val m = NoteMetrics(NoteStyle.forBody(body), framed = false)
        val lines = listOf(
            NoteTextLine(
                rect = rect(50f, 100f, 550f, 140f),
                blockId = 0,
                index = 0,
                charFirst = 0,
                charLast = 10,
                baseline = 134f,
                inkTop = 102f,
                inkBottom = 138f,
                inkLeft = 50f,
                inkRight = 550f,
            ),
            NoteTextLine(
                rect = rect(50f, 160f, 550f, 200f),
                blockId = 0,
                index = 1,
                charFirst = 10,
                charLast = 20,
                baseline = 194f,
                inkTop = 162f,
                inkBottom = 198f,
                inkLeft = 50f,
                inkRight = 550f,
            ),
        )
        val textInk = listOf(rect(50f, 102f, 550f, 138f), rect(50f, 162f, 550f, 198f))
        val notes = listOf(
            NoteInk(
                annotationId = 1L,
                text = "测试批注",
                argb = 0xff8800.toInt(),
                rects = listOf(rect(200f, 162f, 320f, 198f)),
            ),
        )
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 50f,
            contentRight = 550f,
            contentBottom = 200f,
            pageRight = 600f,
            fontPx = body,
            pageBottom = 300f,
            noteFramed = false,
            contentTop = 100f,
        ).single()
        assertFalse("不能退回小图标：$bubble", bubble.compact)
        assertTrue(
            "顶边应贴版心下缘（落进下边距带 200–${300f - m.edge}）：top=${bubble.topPx}",
            bubble.topPx >= 200f - 0.5f && bubble.topPx <= 200f + 0.5f,
        )
        assertTrue("横向在版心宽内：left=${bubble.leftPx}", bubble.leftPx >= 50f - 0.5f)
        assertTrue(
            "横向不越版心右缘：right=${bubble.leftPx + bubble.widthPx}",
            bubble.leftPx + bubble.widthPx <= 550f + 0.5f,
        )
    }
}
