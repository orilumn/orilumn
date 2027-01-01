package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.engine.skia.PageBackground
import orilumn.reader.engine.skia.PageImage
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.layout.ListMarkers

/**
 * 正文旁批注的落位与箭头（D-26 / D-28）。
 *
 * 这些断言只谈**旁注自己的义务**：不压四类障碍（文字 / 图形 / 表格 / 线条）、不互相重叠、
 * **整句可读优先**（放不下整句才允许截断，连一行都读不出就显示小图标）、页边距与版心内同一等候选；
 * 箭头按相对关系选直线 / 折线（最多三折）且必画（只有小图标形态与贴住墨迹时没有箭头）。
 *
 * 行几何 → 页坐标的换算（章内 Y 平移、章内字符区间 → 段内区间）在调用方完成，
 * 这里只吃**已经落到页坐标的墨迹矩形**。
 */
class NoteBubblesTest {

    private fun rect(left: Float, top: Float, right: Float, bottom: Float) =
        Rect(left, top, right, bottom)

    /** 线段是否穿过矩形内部（贴着边不算；用于断言引线不压障碍）。 */
    private fun segmentHits(a: Offset, b: Offset, r: Rect): Boolean {
        var t0 = 0f
        var t1 = 1f
        val dx = b.x - a.x
        val dy = b.y - a.y
        val p = floatArrayOf(-dx, dx, -dy, dy)
        val q = floatArrayOf(a.x - r.left, r.right - a.x, a.y - r.top, r.bottom - a.y)
        for (i in 0..3) {
            if (abs(p[i]) < 1e-6f) {
                if (q[i] <= 0f) return false
            } else {
                val t = q[i] / p[i]
                if (p[i] < 0f) {
                    if (t > t1) return false
                    if (t > t0) t0 = t
                } else {
                    if (t < t0) return false
                    if (t < t1) t1 = t
                }
            }
        }
        return t0 < t1
    }

    /** 线段是否进入矩形**内部**（贴边与从边上出发不算；用于断言引线不拐回自己的框）。 */
    private fun entersInterior(a: Offset, b: Offset, r: Rect): Boolean {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len = sqrt(dx * dx + dy * dy)
        if (len < 0.01f) return false
        val steps = max(1, (len / 2f).toInt())
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val x = a.x + dx * t
            val y = a.y + dy * t
            if (x > r.left + 0.05f && x < r.right - 0.05f &&
                y > r.top + 0.05f && y < r.bottom - 0.05f
            ) {
                return true
            }
        }
        return false
    }

    /** 两条线段是否真的穿过对方（端点相碰不算）。 */
    private fun segmentsCross(a: Offset, b: Offset, c: Offset, d: Offset): Boolean {
        fun cross(o: Offset, p: Offset, q: Offset): Float =
            (p.x - o.x) * (q.y - o.y) - (p.y - o.y) * (q.x - o.x)
        val d1 = cross(c, d, a)
        val d2 = cross(c, d, b)
        val d3 = cross(a, b, c)
        val d4 = cross(a, b, d)
        return ((d1 > 0f && d2 < 0f) || (d1 < 0f && d2 > 0f)) &&
            ((d3 > 0f && d4 < 0f) || (d3 < 0f && d4 > 0f))
    }

    /** 箭头折线化：直线与折线都按点列出来，供断言「不压字 / 两端接住」。 */
    /** 三次曲线在 [t] 处的点（与 `NoteBubbles.kt` 里的采样同一个公式）。 */
    private fun curveAt(curve: NoteArrow.Curve, t: Float): Offset {
        val u = 1f - t
        val a = u * u * u
        val b = 3f * u * u * t
        val c = 3f * u * t * t
        val d = t * t * t
        return Offset(
            a * curve.start.x + b * curve.c1.x + c * curve.c2.x + d * curve.end.x,
            a * curve.start.y + b * curve.c1.y + c * curve.c2.y + d * curve.end.y,
        )
    }

    private fun curveMidpoint(curve: NoteArrow.Curve): Offset = curveAt(curve, 0.5f)

    /** 点是否落在矩形**内部**（边界不算：箭头本来就停在行盒 / 字墨迹的边上）。 */
    private fun rectContains(r: Rect, p: Offset): Boolean =
        p.x > r.left && p.x < r.right && p.y > r.top && p.y < r.bottom

    /** 折线返回逐点；直线 / 曲线没有折点（曲线两端之间是弧），只给首尾。 */
    private fun arrowPoints(arrow: NoteArrow): List<Offset> = when (arrow) {
        is NoteArrow.Straight -> listOf(arrow.start, arrow.end)
        is NoteArrow.Elbow -> arrow.points
        is NoteArrow.Curve -> listOf(arrow.start, arrow.end)
        is NoteArrow.Arc -> listOf(arrow.start, arrow.end)
        // 圆弧折线量的是**骨架**：弧是往拐角里收的，骨架才是「从哪儿出、走哪条带子、落在哪」。
        is NoteArrow.Rounded -> arrow.points
    }

    /** 起点那一端的切线方向（沿第一条腿；弧线取 c1 - start）。 */
    private fun startDir(arrow: NoteArrow): Offset = when (arrow) {
        is NoteArrow.Curve -> arrow.c1 - arrow.start
        else -> arrowPoints(arrow).let { it[1] - it[0] }
    }

    /** 落点那一端的切线方向（沿最后一条腿；弧线取 end - c2）。 */
    private fun endDir(arrow: NoteArrow): Offset = when (arrow) {
        is NoteArrow.Curve -> arrow.end - arrow.c2
        else -> arrowPoints(arrow).let { it[it.size - 1] - it[it.size - 2] }
    }

    private val noteMetrics = NoteMetrics.forBody(20f)
    private val noteFont = noteMetrics.em
    private val noteLine = noteMetrics.lineH
    private val notePad = noteMetrics.padTotal

    /** 框内文字实际可用的行宽（与绘制侧同一口径：左内缩 + 该句的右内缩）。 */
    private fun noteTextWidth(b: NoteBubble): Float =
        b.widthPx - b.fontPx * NOTE_BUBBLE_PAD_RATIO - b.padRightPx

    private fun candidates(
        note: NoteInk,
        freeRects: List<Rect>,
        lines: List<NoteTextLine> = note.rects
            .sortedBy { it.top }
            .mapIndexed { i, r -> NoteTextLine(rect = r, blockId = 0, index = i) },
        otherRowLeft: Map<Int, Float> = emptyMap(),
        contentRight: Float = 600f,
    ) = noteCandidates(
        note = note,
        lines = lines,
        freeRects = freeRects,
        metrics = noteMetrics,
        otherRowLeft = otherRowLeft,
        contentRight = contentRight,
    )

    private fun noteInk(
        id: Long,
        rects: List<Rect>,
        text: String = "想法",
        argb: Int = 0xFF3366CC.toInt(),
        underline: List<Rect> = emptyList(),
        ink: List<Rect> = emptyList(),
    ) = NoteInk(
        annotationId = id,
        text = text,
        argb = argb,
        rects = rects,
        arrowRects = ink,
        underlineRects = underline,
    )

    private fun place(
        notes: List<NoteInk>,
        textInk: List<Rect> = emptyList(),
        figures: List<Rect> = emptyList(),
        tables: List<Rect> = emptyList(),
        strokes: List<Rect> = emptyList(),
        contentLeft: Float = 0f,
        contentRight: Float = 600f,
        contentBottom: Float = 800f,
        pageRight: Float = 700f,
        pageBottom: Float = contentBottom,
        textLines: List<NoteTextLine> = emptyList(),
        arrowInk: List<Rect> = emptyList(),
        sizer: NoteTextSizer = EstimatedNoteTextSizer,
        fontPx: Float = 20f,
        collapseAll: Boolean = false,
        iconEmPx: Float = NOTE_ICON_FONT_DP,
        noteFramed: Boolean = true,
    ) = noteBubblePlacements(
        noteInk = notes,
        obstacles = NoteObstacles(
            textInk = textInk,
            figures = figures,
            tables = tables,
            strokes = strokes,
            textLines = textLines,
            arrowInk = arrowInk,
        ),
        contentLeft = contentLeft,
        contentRight = contentRight,
        contentBottom = contentBottom,
        pageRight = pageRight,
        fontPx = fontPx,
        pageBottom = pageBottom,
        noteTextSizer = sizer,
        collapseAll = collapseAll,
        iconEmPx = iconEmPx,
        noteFramed = noteFramed,
    )

    private fun boxOf(b: NoteBubble) = rect(
        b.leftPx,
        b.topPx,
        b.leftPx + b.widthPx,
        b.topPx + b.maxLines * b.fontPx * NOTE_BUBBLE_LINE_RATIO,
    )

    /** 两个矩形之间的最短距离（相交为 0）。 */
    private fun gapBetween(a: Rect, b: Rect): Float {
        val dx = max(0f, max(a.left - b.right, b.left - a.right))
        val dy = max(0f, max(a.top - b.bottom, b.top - a.bottom))
        return sqrt(dx * dx + dy * dy)
    }

    @Test
    fun `short line puts the note to its right`() {
        // 行只占 200 / 600：这句话后面正好空着一截，旁注就该躺在那儿。
        // 所选文字正好是行尾，引线只能从框左侧横着出去，要留出 1rem 的箭头空档。
        val anchor = rect(0f, 0f, 200f, 40f)
        // 规则 3（2026-12-07 用户定口）：上下都紧挨着正文、没有相邻空档，短行后面那截空白才归右侧。
        val next = rect(0f, 40f, 600f, 80f)
        val bubbles = place(notes = listOf(noteInk(1, listOf(anchor))), textInk = listOf(anchor, next))
        assertEquals(1, bubbles.size)
        val b = bubbles.single()
        val m = NoteMetrics.forBody(20f)
        assertEquals("行尾摆法应留出箭头空档（1rem 按墨迹到墨迹算）", 200f + m.nearGapX, b.leftPx, 0.5f)
        assertTrue("应与自己那一行横向对齐，实际 top=${b.topPx}", b.topPx < 40f)
        assertEquals(1, b.maxLines)
        assertTrue(b.widthPx > 0f)
    }

    /** 正文以「。」收尾：行盒右缘是整字 advance 的末端，1rem 要从墨迹右缘量。 */
    @Test
    fun `right side gap starts at the trailing glyph ink`() {
        val line = rect(0f, 0f, 200f, 40f)
        val anchor = rect(160f, 5f, 180f, 35f)
        // 直接看候选：留白从**末字墨迹右缘**（180）量起，而不是行盒右缘（200）。
        val list = candidates(
            noteInk(1, listOf(anchor)),
            listOf(rect(0f, 0f, 600f, 800f)),
            listOf(NoteTextLine(rect = line, index = 0, inkRight = 180f)),
        )
        val right = list.first { it.side == NoteSide.RIGHT }
        assertEquals("留白应从末字墨迹右缘量起", 180f + noteMetrics.nearGapX, right.rect.left, 0.5f)
    }

    /** 左侧同理：行首缩进 / 引号的 advance 空白不算，从首字墨迹左缘往左留 1rem。 */
    @Test
    fun `left side gap starts at the leading glyph ink`() {
        val line = rect(100f, 0f, 500f, 40f)
        val anchor = rect(130f, 5f, 160f, 35f)
        val left = candidates(
            noteInk(1, listOf(anchor)),
            listOf(rect(0f, 0f, 128f, 800f)),
            listOf(NoteTextLine(rect = line, index = 0, inkLeft = 130f)),
        ).first { it.side == NoteSide.LEFT }
        assertEquals("留白应从首字墨迹左缘量起", 130f - noteMetrics.nearGapX, left.rect.right, 0.5f)
    }

    /** 行尾是「。」这类窄墨迹标点：高亮带铺到字格末端，1rem 要从带边量，探针才不会落进带子的外扩里。 */
    @Test
    fun `trailing band edge counts as the visible line end`() {
        val line = rect(0f, 0f, 210f, 40f)
        val band = rect(160f, 0f, 210f, 40f)
        // 空白从带的右缘 210 外扩 2px 后开始。只按末字墨迹 180 量，探针会停在 180+1rem < 210，
        // 整块空白被 `columnRects` 过滤掉（真机「原样。」就是这么丢掉正右的）。
        val list = candidates(
            noteInk(1, listOf(band)),
            listOf(rect(212f, 0f, 600f, 800f)),
            listOf(NoteTextLine(rect = line, index = 0, inkRight = 180f)),
        )
        val right = list.first { it.side == NoteSide.RIGHT }
        assertEquals("留白应从带的右缘量起", 210f + noteMetrics.nearGapX, right.rect.left, 0.5f)
    }

    /** 左侧同理：行首的带边（引号 / 括号的 advance）才是看得见的那条边。 */
    @Test
    fun `leading band edge counts as the visible line start`() {
        val line = rect(100f, 0f, 500f, 40f)
        val band = rect(120f, 0f, 300f, 40f)
        val list = candidates(
            noteInk(1, listOf(band)),
            listOf(rect(0f, 0f, 116f, 800f)),
            listOf(NoteTextLine(rect = line, index = 0, inkLeft = 140f)),
        )
        val left = list.first { it.side == NoteSide.LEFT }
        assertEquals("留白应从带的左缘量起", 120f - noteMetrics.nearGapX, left.rect.right, 0.5f)
    }

    /** 正右横线也停在看得见的带边上：高亮箭头不得扎进底色（规则第 9 条）。 */
    @Test
    fun `right leader stops at the band edge instead of the narrow glyph ink`() {
        // 真机「原样。」（2026-12-13）：末字「。」的墨迹只占字格左下角，高亮底色铺到 861。
        // 横线若停在墨迹 834，箭头会扎进高亮底色 27px；与布点同一把尺子，停在带边 861。
        val band = rect(723f, 1837f, 861f, 1906f)
        val period = rect(790f, 1852f, 834f, 1894f)
        val bubble = rect(887f, 1843.9f, 1076f, 1899.1f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(period),
            glyphs = listOf(period),
            lineH = 40f,
            side = NoteSide.RIGHT,
            lineBoxes = listOf(rect(0f, 1837f, 1820f, 1906f)),
            targetInk = listOf(period),
            cornerInk = listOf(band),
        )
        assertTrue("正右要画出横线，实际=$arrow", arrow is NoteArrow.Straight)
        val pts = arrowPoints(arrow!!)
        assertEquals("落点停在带边，不进高亮底色", band.right, pts.last().x, 0.5f)
    }

    /** 正左同理（行首的引号 / 括号 advance 比墨迹宽）。 */
    @Test
    fun `left leader stops at the band edge instead of the narrow glyph ink`() {
        val band = rect(100f, 1837f, 300f, 1906f)
        val quote = rect(110f, 1852f, 140f, 1894f)
        val bubble = rect(0f, 1843.9f, 86f, 1899.1f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(quote),
            glyphs = listOf(quote),
            lineH = 40f,
            side = NoteSide.LEFT,
            lineBoxes = listOf(rect(0f, 1837f, 1820f, 1906f)),
            targetInk = listOf(quote),
            cornerInk = listOf(band),
        )
        assertTrue("正左要画出横线，实际=$arrow", arrow is NoteArrow.Straight)
        val pts = arrowPoints(arrow!!)
        assertEquals("落点停在带边，不进高亮底色", band.left, pts.last().x, 0.5f)
    }

    /** 只收行两端的 advance 空白；行内词缝仍被障碍整段盖住，不算能放批注的空白。 */
    @Test
    fun `text line trims only its outer ends to glyph ink`() {
        val line = rect(0f, 0f, 100f, 40f)
        val glyphs = listOf(rect(0f, 10f, 20f, 30f), rect(60f, 10f, 80f, 30f))
        assertEquals(Rect(0f, 0f, 80f, 40f), trimTextLineInkX(listOf(line), glyphs).single())
        assertEquals(listOf(line), trimTextLineInkX(listOf(line), emptyList()))
    }

    @Test
    fun `mid line selection takes the line end blank on the right`() {
        // 新口径（§3.2）：侧位永远优先——行尾右侧那块空白即使隔着后面的字，仍按侧位先占；
        // 不再为了「就近」把批注放到下方（那是相邻类）。
        val anchor = rect(0f, 0f, 200f, 40f)
        val tail = rect(202f, 0f, 400f, 40f)
        val bubbles = place(notes = listOf(noteInk(1, listOf(anchor))), textInk = listOf(anchor, tail))
        val b = bubbles.single()
        assertTrue(
            "应落在行尾右侧的侧位：left=${b.leftPx} top=${b.topPx}",
            b.leftPx >= tail.right + noteMetrics.nearGapX - 0.5f,
        )
        assertTrue("框落在本行行带里：top=${b.topPx}", b.topPx < anchor.bottom + noteLine)
        assertTrue("整句要读完：$b", !b.compact)
        assertTrue("不压正文：${boxOf(b)}", !boxOf(b).overlaps(anchor) && !boxOf(b).overlaps(tail))
    }

    @Test
    fun `full line falls back to the gap below`() {
        // 满行右侧没地方（页面右缘就是版心右缘），往下看：段落之间的大空隙放得下整句。
        val first = rect(0f, 0f, 600f, 40f)
        val second = rect(0f, 200f, 600f, 240f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(first), "用几章来等")),
            textInk = listOf(first, second),
            pageRight = 600f,
        )
        assertEquals(1, bubbles.size)
        val b = bubbles.single()
        assertTrue("应落在行下方，实际 top=${b.topPx}", b.topPx >= 40f)
        assertTrue("应贴住下一行的上缘（留 margin），实际 top=${b.topPx}", b.topPx + b.maxLines * noteLine <= 200f)
        val box = boxOf(b)
        assertTrue("不该压住下一行：$box", !box.overlaps(second))
        val gap = gapBetween(box, second)
        assertTrue("框与下一行至少隔纵向 margin（障碍已外扩），实际 $gap", gap >= noteMetrics.marginY - 0.5f)
        val fit = noteTextFit(b.text, noteTextWidth(b), b.fontPx, b.maxLines)
        assertTrue("行间空隙够放整句，不该截断", fit.complete)
    }

    @Test
    fun `long note prefers the roomier blank at the same distance`() {
        // 同等距离下，整句放得下的空白胜过只能显示一截的：行间那点缝装不下，大空白能放下。
        val anchor = rect(0f, 100f, 500f, 140f)
        val long = "为什么有时显示，有时不显示？".repeat(12)
        val bubbles = place(notes = listOf(noteInk(1, listOf(anchor), text = long)), textInk = listOf(anchor))
        val b = bubbles.single()
        assertTrue("整句应能放下，实际 maxLines=${b.maxLines}", b.maxLines >= 4)
        val fit = noteTextFit(b.text, noteTextWidth(b), b.fontPx, b.maxLines)
        assertTrue("大空白里不该截断，实际 maxLines=${b.maxLines}", fit.complete)
        val box = rect(
            b.leftPx,
            b.topPx,
            b.leftPx + b.widthPx,
            b.topPx + b.maxLines * b.fontPx * NOTE_BUBBLE_LINE_RATIO,
        )
        assertTrue("旁注不该压住锚点墨迹：$box", !box.overlaps(anchor))
    }

    @Test
    fun `useless nearby sliver loses to a complete margin note`() {
        // 锚点右侧只有两行高、每行 3 个字的窄缝（7 个字读不全）；
        // 右侧页边距虽然远一点，但能整句放下。截断罚分 6u 让整句胜出。
        val anchor = rect(0f, 0f, 200f, 40f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor), text = "为什么有时显示")),
            textInk = listOf(anchor),
            figures = listOf(rect(0f, 45f, 300f, 800f), rect(300f, 0f, 400f, 40f)),
            contentRight = 300f,
            pageRight = 400f,
        )
        val b = bubbles.single()
        assertTrue("应去右侧页边距整句显示，实际 left=${b.leftPx} top=${b.topPx}", b.leftPx >= 300f)
        val fit = noteTextFit(b.text, noteTextWidth(b), b.fontPx, b.maxLines)
        assertTrue("整句应能读完，实际 maxLines=${b.maxLines}", fit.complete)
    }

    @Test
    fun `complete note across a full divider beats a truncated margin column`() {
        // 2026-11-22 真机「函数」：锚点在一行满行的行尾，上一行也是满行，
        // 正右只剩窄页边距列（折两行也读不完）；但窄列沿着页边距往上走，隔一条满行
        // 的上一行是短行，行尾有一整行长空白，能一行放下整句。
        // 旧实现：环 0 的截断候选一现成便落位，根本不会去要环 1 的整句。
        val top = rect(0f, 0f, 80f, 40f)
        val divider = rect(0f, 40f, 600f, 80f)
        val anchorLine = rect(0f, 80f, 600f, 120f)
        val anchor = rect(560f, 80f, 600f, 120f)
        val text = "函数就是功能呀，老外的词汇太贫乏了"
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor), text = text)),
            textInk = listOf(top, divider, anchorLine),
            textLines = listOf(
                NoteTextLine(top, blockId = 0, index = 0),
                NoteTextLine(divider, blockId = 0, index = 1),
                NoteTextLine(anchorLine, blockId = 0, index = 2),
            ),
            contentBottom = 130f,
            pageBottom = 130f,
        )
        val b = bubbles.single()
        val fit = noteTextFit(b.text, noteTextWidth(b), b.fontPx, b.maxLines)
        assertTrue("隔一条满行的长空白能放下整句，不该截断：$b", fit.complete)
        assertTrue("应落在满行上方的长空白里，而不是右侧窄列：$b", b.topPx < 80f)
    }

    @Test
    fun `tall gap fits more lines than it used to`() {
        // 空白够高就多放几行，不再死卡三行（D-28 第 3 部分）。
        val first = rect(0f, 0f, 600f, 40f)
        val long = "这是一句很长的批注，用来占满整块空白。".repeat(20)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(first), text = long)),
            textInk = listOf(first, rect(0f, 400f, 600f, 440f)),
            contentBottom = 800f,
        )
        val b = bubbles.single()
        assertTrue("空白区足够高时应放得下 4 行以上，实际 ${b.maxLines}", b.maxLines >= 4)
        assertTrue("框越过下一行上缘：$b", b.topPx + b.maxLines * b.fontPx * NOTE_BUBBLE_LINE_RATIO <= 400f)
    }

    @Test
    fun `anchor on another page is skipped`() {
        // 本页没有它的墨迹（锚点在别的页上），也就没有「旁边」。
        val bubbles = place(
            notes = listOf(noteInk(1, emptyList())),
            textInk = listOf(rect(0f, 0f, 200f, 40f)),
        )
        assertTrue(bubbles.isEmpty())
    }

    @Test
    fun `notes never overlap each other`() {
        // 两个锚点落在同一行：两张旁注不能叠在一起。
        val anchor = rect(0f, 0f, 600f, 40f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor)), noteInk(2, listOf(anchor))),
            textInk = listOf(anchor),
        )
        assertEquals(2, bubbles.size)
        val a = bubbles[0]
        val b = bubbles[1]
        val overlap = a.leftPx < b.leftPx + b.widthPx && b.leftPx < a.leftPx + a.widthPx &&
            a.topPx < b.topPx + b.maxLines * b.fontPx * NOTE_BUBBLE_LINE_RATIO &&
            b.topPx < a.topPx + a.maxLines * a.fontPx * NOTE_BUBBLE_LINE_RATIO
        assertTrue("旁注互相重叠：$a / $b", !overlap)
    }

    @Test
    fun `four dense notes all read in full`() {
        // 整页排满、只有右侧页边距可用：四条短批注都要完整读出、互不重叠、按锚点顺序排开。
        val lines = (0 until 20).map { i -> rect(0f, i * 40f, 600f, i * 40f + 40f) }
        val anchors = listOf(2, 7, 12, 17).map { lines[it] }
        val texts = listOf("用几章来", "交换", "用 val 声明", "用 var 声明")
        val bubbles = place(
            notes = texts.mapIndexed { i, text -> noteInk((i + 1).toLong(), listOf(anchors[i]), text) },
            textInk = lines,
            contentBottom = 800f,
        )
        assertEquals("四条都应显示，实际=$bubbles", 4, bubbles.size)
        val boxes = bubbles.map { b ->
            rect(
                b.leftPx,
                b.topPx,
                b.leftPx + b.widthPx,
                b.topPx + b.maxLines * b.fontPx * NOTE_BUBBLE_LINE_RATIO,
            )
        }
        for (i in bubbles.indices) {
            val b = bubbles[i]
            assertTrue("应落在右侧页边距，实际 left=${b.leftPx}", b.leftPx >= 600f - 0.5f)
            val fit = noteTextFit(b.text, noteTextWidth(b), b.fontPx, b.maxLines)
            assertTrue("批注应整句读出：${b.text} / maxLines=${b.maxLines}", fit.complete)
            for (j in i + 1 until bubbles.size) {
                assertTrue("页边距里的旁注互相重叠：${boxes[i]} / ${boxes[j]}", !boxes[i].overlaps(boxes[j]))
            }
        }
        // 位置顺序与锚点顺序一致（引线最短、不交叉）。
        assertTrue(
            "旁注顺序应与锚点一致，实际 tops=${bubbles.map { it.topPx }}",
            bubbles.map { it.topPx }.zipWithNext().all { (a, b) -> a <= b },
        )
    }

    @Test
    fun `margin notes with the same anchor stack instead of hiding`() {
        // 同一行两条批注、内容区排满：两条都要在、且不重叠（谁排在哪一格由各自的阶梯决定，
        // 2026-10-24 用户定口：不再把同行批注收进同一列）。
        val lines = (0 until 20).map { i -> rect(0f, i * 40f, 600f, i * 40f + 40f) }
        val bubbles = place(
            notes = listOf(
                noteInk(1, listOf(lines[7]), "第一条"),
                noteInk(2, listOf(lines[7]), "第二条"),
            ),
            textInk = lines,
            contentBottom = 800f,
        )
        assertEquals(2, bubbles.size)
        val boxes = bubbles.map { b -> boxOf(b) }
        assertTrue("两条页边距旁注不该重叠", !boxes[0].overlaps(boxes[1]))
        assertTrue("两条都不该退成小图标：$bubbles", bubbles.none { it.compact })
        for (b in bubbles) {
            assertTrue(
                "两条都该贴着这一行，实际 top=${b.topPx}",
                abs(b.topPx - 280f) <= 3 * 40f,
            )
        }
    }

    @Test
    fun `two notes on the same full line stay near it`() {
        // 整页排满、两条批注锚在同一行：一条占行右、一条占行左，都贴着这一行，谁都不退成小图标。
        val lines = (0 until 20).map { i -> rect(0f, i * 40f, 600f, i * 40f + 40f) }
        val bubbles = place(
            notes = listOf(
                noteInk(1, listOf(lines[7]), "第一条"),
                noteInk(2, listOf(lines[7]), "第二条"),
            ),
            textInk = lines,
            contentBottom = 800f,
        )
        assertEquals(2, bubbles.size)
        assertTrue("两条都该是正常旁注：$bubbles", bubbles.none { it.compact })
        assertTrue("两条不能重叠：$bubbles", !boxOf(bubbles[0]).overlaps(boxOf(bubbles[1])))
        // 两条各自贴着自己那一格，不重叠即可（2026-10-24 用户定口：取消同行收列）。
        for (b in bubbles) {
            assertTrue(
                "应贴着这一行（隔行不超过一行），实际 top=${b.topPx}",
                abs(b.topPx - 280f) <= 2 * 40f,
            )
        }
    }

    @Test
    fun `list marker gutter merges into the text line obstacle`() {
        // 圆点 + 沟槽与行框相接：合并后是一整块障碍，沟槽不会变成一条能塞旁注的假空白。
        val line = rect(120f, 100f, 300f, 140f)
        val marker = rect(100f, 100f, 120f, 140f)
        val merged = mergeTextLineRects(listOf(line, marker), 20f)
        assertEquals(1, merged.size)
        assertEquals(100f, merged.single().left, 0.01f)
        assertEquals(300f, merged.single().right, 0.01f)
    }

    @Test
    fun `list marker is an obstacle for the note box`() {
        // 页面只剩锚点左侧一条空白：圆点若不算障碍，旁注会正好压在圆点上。
        val line = rect(200f, 0f, 400f, 40f)
        val markerW = ListMarkers.shapeMarkerWidthPx(20f).toFloat()
        val markerGap = ListMarkers.markerGapPx(20f).toFloat()
        val marker = rect(200f - markerW - markerGap, 0f, 200f, 40f)

        fun placeWith(textInk: List<Rect>) = place(
            notes = listOf(noteInk(1, listOf(line), "交换")),
            textInk = textInk,
            contentLeft = 200f,
            contentRight = 400f,
            contentBottom = 40f,
            pageRight = 400f,
            pageBottom = 40f,
        ).single()

        val control = placeWith(listOf(line))
        assertTrue("对照：不算圆点时框会压住它，实际 ${boxOf(control)} vs $marker",
            boxOf(control).right > marker.left)

        val withMarker = placeWith(mergeTextLineRects(listOf(line, marker), 20f))
        assertTrue("圆点并入障碍后仍是正常旁注：$withMarker", !withMarker.compact)
        val box = boxOf(withMarker)
        assertTrue("框不该压住圆点：$box vs $marker", !box.overlaps(marker))
        val gap = gapBetween(box, marker)
        assertTrue("框与圆点至少隔横向 margin，实际 $gap", gap >= noteMetrics.marginX - 0.5f)
    }

    @Test
    fun `the left margin beside the row beats the below blank`() {
        // 新口径（§3.2）：左侧页边距是**侧位**，下方那条空档是相邻，侧位先占。
        val anchor = rect(100f, 0f, 500f, 40f)
        val sameRowRight = rect(500f, 0f, 600f, 40f)
        val next = rect(100f, 100f, 600f, 140f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor), "交换")),
            textInk = listOf(anchor, sameRowRight, next),
            contentLeft = 100f,
            pageRight = 600f,
        )
        val b = bubbles.single()
        assertTrue(
            "应先占本行左侧的页边距：left=${b.leftPx} top=${b.topPx}",
            boxOf(b).right <= anchor.left + 0.5f,
        )
        assertTrue("框落在本行行带里：top=${b.topPx}", b.topPx < anchor.bottom + noteLine)
        assertTrue("整句要读完：$b", !b.compact)
        assertTrue("不压正文：${boxOf(b)}", !boxOf(b).overlaps(anchor) && !boxOf(b).overlaps(next))
    }

    @Test
    fun `above blank is used when there is no below blank`() {
        // 锚点在页面最后一行：下方没有空白，只能用上方，且贴空白底部（离正文 margin）。
        val anchor = rect(0f, 700f, 600f, 740f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor), "交换")),
            textInk = listOf(anchor),
            contentBottom = 740f,
            pageRight = 600f,
            pageBottom = 740f,
        )
        val b = bubbles.single()
        assertTrue("应落在锚点上方，实际 top=${b.topPx}", b.topPx < 700f)
        assertTrue("框不该压到正文，实际 bottom=${b.topPx + b.maxLines * noteLine}", b.topPx + b.maxLines * noteLine <= 700f)
    }

    @Test
    fun `right blank clamps the box into its vertical range`() {
        // 右侧空白只有 160 高、且整行都在它的中段：垂直居中会被空白下缘挡住，框应 clamp 进空白。
        val anchor = rect(0f, 100f, 500f, 200f)
        val right = rect(510f, 0f, 600f, 160f)
        val list = candidates(
            note = noteInk(1, listOf(anchor), "交换交换交换"),
            freeRects = listOf(right),
        )
        val best = list.first { it.complete }
        assertEquals(NoteSide.RIGHT, best.side)
        assertTrue("应落在右侧空白，实际 left=${best.rect.left}", best.rect.left >= 500f)
        assertTrue("框应被 clamp 进空白下缘，实际 bottom=${best.rect.bottom}", best.rect.bottom <= 160f + 0.5f)
        assertTrue("框不该高过空白顶部，实际 top=${best.rect.top}", best.rect.top >= 0f)
    }

    @Test
    fun `placement is deterministic`() {
        // 同一页同一输入：两次调用结果完全一致（翻页回来不闪、不跳位）。
        val lines = (0 until 20).map { i -> rect(0f, i * 40f, 600f, i * 40f + 40f) }
        val notes = listOf(
            noteInk(1, listOf(lines[3]), "用几章来"),
            noteInk(2, listOf(lines[9]), "交换"),
            noteInk(3, listOf(lines[14]), "用 val 声明"),
        )
        fun run() = place(notes = notes, textInk = lines, contentBottom = 800f)
        assertEquals(run(), run())
    }

    @Test
    fun `full page falls back to the side margin`() {
        // 整页排满（行间无空隙、行满宽、页脚无空白）：退到右侧页边距，整句都要读得出来。
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(rect(0f, 0f, 600f, 40f)))),
            textInk = listOf(rect(0f, 0f, 600f, 40f), rect(0f, 40f, 600f, 80f)),
            contentBottom = 80f,
        )
        assertEquals(1, bubbles.size)
        val b = bubbles.single()
        assertTrue("应落在右侧页边距，实际 left=${b.leftPx}", b.leftPx > 600f)
        val fit = noteTextFit(b.text, noteTextWidth(b), b.fontPx, b.maxLines)
        assertTrue("页边距够宽时应整句显示，实际 maxLines=${b.maxLines}", fit.complete)
    }

    @Test
    fun `no space at all leaves a small icon instead of vanishing`() {
        // 连页边距都没有：不再让批注消失，改为锚点右下角的小省略号（新口径）。
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(rect(0f, 0f, 600f, 40f)))),
            textInk = listOf(rect(0f, 0f, 600f, 40f), rect(0f, 40f, 600f, 80f)),
            contentBottom = 80f,
            pageRight = 604f,
        )
        val b = bubbles.single()
        assertTrue("整页没空白时应退成小图标，实际=$b", b.compact)
        assertTrue("小图标不该有箭头", b.arrow == null)
        assertTrue("页右缘放不下线右端时，应退到线下方，实际 left=${b.leftPx} top=${b.topPx}",
            b.leftPx > 500f && b.topPx >= 39f)
    }

    @Test
    fun `one character wide slit becomes the small icon`() {
        // 右边距只有一个字宽：连「4 个字」都显示不了，退成小图标，不再产出省略号框。
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(rect(0f, 0f, 600f, 40f)), "用几章来")),
            textInk = listOf(rect(0f, 0f, 600f, 40f), rect(0f, 40f, 600f, 80f)),
            contentBottom = 80f,
            pageRight = 620f,
        )
        val b = bubbles.single()
        assertTrue("一字宽的缝应退成小图标，实际=$b", b.compact)
        assertTrue("小图标应有实体尺寸", b.widthPx > 0f)
    }

    @Test
    fun `near wrapped note beats a far single line footer`() {
        // 2026-10-26 规则 1 / 2：**环数先于折行数**——本行旁边折两行，也先于页脚那一行。
        // 页脚那一整块空白属于更远的环，只有本行 / 本段都放不下时才轮得到它。
        val anchorLine = rect(0f, 0f, 300f, 30f)
        val sameRowRight = rect(380f, 0f, 600f, 30f)
        val body = (0 until 17).map { i -> rect(0f, 35f + i * 40f, 600f, 75f + i * 40f) }
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchorLine), "用几章来测试视线")),
            textInk = listOf(anchorLine, sameRowRight) + body,
            contentBottom = 720f,
            pageBottom = 800f,
        )
        val b = bubbles.single()
        assertTrue("应留在本行附近的环里，实际 top=${b.topPx}", b.topPx < 200f)
        assertTrue("本行旁边放不下整句时会折行，实际 maxLines=${b.maxLines}", b.maxLines > 1)
        val fit = noteTextFit(b.text, noteTextWidth(b), b.fontPx, b.maxLines)
        assertTrue("必须读出整句，实际 maxLines=${b.maxLines}", fit.complete)
    }

    @Test
    fun `same line count keeps the nearer side margin`() {
        // 折行数相同时才比远近：页脚与页边距都是一行，页边距近，就该用页边距。
        val anchorLine = rect(0f, 0f, 300f, 30f)
        val sameRowRight = rect(380f, 0f, 600f, 30f)
        val body = (0 until 17).map { i -> rect(0f, 35f + i * 40f, 600f, 75f + i * 40f) }
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchorLine), "用几章")),
            textInk = listOf(anchorLine, sameRowRight) + body,
            contentBottom = 720f,
            pageBottom = 800f,
        )
        val b = bubbles.single()
        assertTrue("同是一行时应留在本行旁边（不跑到页脚），实际 left=${b.leftPx} top=${b.topPx}",
            b.leftPx > 300f && b.topPx < 200f)
    }

    @Test
    fun `shallow gap keeps the note readable next to the line start`() {
        // 行间空隙只够一行、页面没有右页边距。贴着放的一行框横向罩住了原文大半
        // （两侧都凸不出 1rem），规则 4 不许它贴着放；改折两行、让出右侧那条 L 的走廊，
        // 四个字照样读得完。
        val anchor = rect(0f, 0f, 80f, 30f)
        val next = rect(0f, 80f, 100f, 110f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor), "用几章来")),
            textInk = listOf(anchor, next),
            contentRight = 100f,
            contentBottom = 110f,
            pageRight = 100f,
            pageBottom = 110f,
        )
        val b = bubbles.single()
        assertTrue("这一行也应有旁注，实际=$b", !b.compact)
        val fit = noteTextFit(b.text, noteTextWidth(b), b.fontPx, b.maxLines)
        assertTrue("整句要读得完，实际 ${fit.shownChars}", fit.shownChars >= 4)
        assertTrue("引线要画得出来：$b", b.arrow != null)
    }

    @Test
    fun `far side keeps half em and tightens to two pixels`() {
        // 正右：近侧 1rem 不动，远侧首选 0.5em，压缩档 2px（空白本身已按 2px 外扩）。
        // 空白右缘取在前两档的分界上：首选档扣 0.5em 后每行只放 10 字（折 3 行），
        // 压缩档每行放 11 字（折 2 行）。框宽虽已收到同样行数的最小宽度，行数差仍能看出远侧留白。
        val free = rect(100f, 0f, 290f, 400f)
        val list = candidates(
            note = noteInk(1, listOf(rect(0f, 0f, 100f, 40f)), text = "这".repeat(21)),
            freeRects = listOf(free),
        )
        val right = list.filter { it.side == NoteSide.RIGHT }
        val preferred = right.single { it.marginTier == 0 }
        val tight = right.single { it.marginTier == 1 }
        assertTrue(
            "首选档远侧留 0.5em 后可用宽更窄、折行更多：preferred=${preferred.rect} tight=${tight.rect}",
            preferred.lines > tight.lines,
        )
        assertTrue(
            "压缩档折行更少且框不越过空白右缘：${tight.rect}",
            tight.rect.right <= free.right + 0.5f,
        )
    }

    @Test
    fun `above and below keep half em on both sides`() {
        // 正下：左右两侧是非出线侧，首选 0.5em、压缩档 2px（近侧的 1rem 见后面两个用例）。
        val free = rect(0f, 40f, 400f, 400f)
        val list = candidates(
            note = noteInk(1, listOf(rect(0f, 0f, 200f, 40f)), text = "这条批注要折成很多行才能把这块空白填满"),
            freeRects = listOf(free),
        )
        val below = list.filter { it.side == NoteSide.BELOW }
        // 同一块空白会同时给「行首 / 行末贴边例外」和常规档各发一格，这里只认远侧留白的两档。
        assertTrue(
            "首选档左边应留 0.5em（减去 2px 外扩）：${below.map { it.rect.left }}",
            below.any { it.marginTier == 0 && abs(it.rect.left - (free.left + noteMetrics.farGap - 2f)) <= 0.5f },
        )
        assertTrue(
            "压缩档左边只剩 2px：${below.map { it.rect.left }}",
            below.any { it.marginTier == 1 && abs(it.rect.left - free.left) <= 0.5f },
        )
    }

    @Test
    fun `mid line selection keeps the one em vertical gap below`() {
        // 选区落在行中间：两侧都是别的正文，正下那 1rem 仍是竖线引线的空档。
        val line = rect(0f, 0f, 600f, 40f)
        val list = candidates(
            note = noteInk(1, listOf(rect(200f, 0f, 400f, 40f)), text = "这条批注足够宽，整条压在选区上"),
            freeRects = listOf(rect(0f, 40f, 600f, 400f)),
            lines = listOf(NoteTextLine(rect = line, index = 0)),
        )
        val below = list.filter { it.side == NoteSide.BELOW }
        assertTrue("行中间也该有正下候选", below.isNotEmpty())
        assertEquals(
            "选区不贴行首 / 行末时，正下仍要外推 1rem 给竖线引线",
            40f + noteMetrics.preferredMargin,
            below.first().rect.top,
            0.5f,
        )
    }

    @Test
    fun `line end selection drops the one em gap and reaches into the margin`() {
        // 2026-11-23：选区是行末那几个字 ⇒ 右边就是页边空白，引线从那里竖着下去再横着停在
        // 端字行盒朝页边那一侧的边框上（2026-12-22 修订：横段不侵进行盒），
        // 正下不再外推 1rem：框贴到最小缝，并把右缘伸进页边空白一个「走廊」宽。
        val line = rect(0f, 0f, 600f, 40f)
        val list = candidates(
            note = noteInk(1, listOf(line), text = "想法"),
            freeRects = listOf(rect(0f, 40f, 640f, 400f)),
            lines = listOf(NoteTextLine(rect = line, index = 0)),
        )
        // 方向按框**当时的位置**算：行末那条把右缘伸进页边空白一个走廊宽，几何上已经是
        // 「右下 / 左下」，不再由生成端指定成正下（2026-12-08）。所以这里按「贴最小缝、且
        // 右缘伸进页边」认这一格，不按 side / left 挑——左侧同样贴缝的那一格会抢先。
        val snug = list
            .filter { it.rect.top <= 40f + 2f + 0.5f && it.rect.right > line.right }
            .maxByOrNull { it.rect.right }
        assertTrue("行末也该有贴到最小缝的正下候选", snug != null)
        assertEquals("行末不再外推 1rem，只留最小缝", 40f + 2f, snug!!.rect.top, 1f)
        assertTrue(
            "框右缘应伸进右侧页边空白一个走廊宽（L 的竖段），实际 right=${snug.rect.right}",
            snug.rect.right >= line.right + noteMarginLegPx(noteLine) - 1f,
        )
        assertTrue("伸出去以后仍要压住选区（否则就不是正下了），实际 left=${snug.rect.left}", snug.rect.left < line.right)
    }
    @Test
    fun `line end below note routes the leader as an L through the page margin`() {
        // 同一件事的另一半：布线要把竖段放进右侧页边空白，最后横着停在行盒朝页边那一侧的
        // 边框上（本例行盒即字框，也就是字的右缘）。
        val glyph = rect(0f, 0f, 600f, 40f)
        val leg = noteMarginLegPx(noteLine)
        val box = rect(600f + leg - 44f, 42f, 600f + leg, 64f)
        val arrow = routeNoteArrow(
            bubble = box,
            inkRects = listOf(glyph),
            lineH = noteLine,
            side = NoteSide.BELOW,
            lineBoxes = listOf(glyph),
            targetInk = listOf(glyph),
            marginSide = 1,
        )
        assertTrue("贴行末的正下要画出来（弧线或折线），实际=$arrow", arrow is NoteArrow.Elbow || arrow is NoteArrow.Curve)
        val pts = arrowPoints(arrow!!)
        assertTrue("竖段要落在选区右侧的页边空白里，实际=$pts", pts.first().x > glyph.right + 1f)
        assertEquals("首段竖直离开框边", 0f, startDir(arrow).x, 0.5f)
        assertEquals("末段横着停在行盒朝页边那一侧的边框上", glyph.right, pts.last().x, 0.5f)
        assertEquals("末段水平", 0f, endDir(arrow).y, 0.5f)
    }

    @Test
    fun `line start above note routes the leader as an L through the left margin`() {
        val glyph = rect(300f, 100f, 600f, 140f)
        val leg = noteMarginLegPx(noteLine)
        val box = rect(glyph.left - leg, 76f, glyph.left - leg + 44f, 98f)
        val arrow = routeNoteArrow(
            bubble = box,
            inkRects = listOf(glyph),
            lineH = noteLine,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(glyph),
            targetInk = listOf(glyph),
            marginSide = -1,
        )
        assertTrue("贴行首的正上要画出来（弧线或折线），实际=$arrow", arrow is NoteArrow.Elbow || arrow is NoteArrow.Curve)
        val pts = arrowPoints(arrow!!)
        assertTrue("竖段要落在选区左侧的页边空白里，实际=$pts", pts.first().x < glyph.left - 1f)
        assertEquals("首段竖直离开框边", 0f, startDir(arrow).x, 0.5f)
        assertEquals("末段横着停在行盒朝页边那一侧的边框上", glyph.left, pts.last().x, 0.5f)
        assertEquals("末段水平", 0f, endDir(arrow).y, 0.5f)
    }

    @Test
    fun `margin leg stops at the line box edge instead of stabbing into it`() {
        // 2026-12-22 用户定口，真机「不足以引发质的形变。」：行末的页边距 L 旧画法从页边空白
        // 竖下来、再横着扎进末字侧面——横段加箭头整截侵入了原文行盒（高亮底色铺满整行，
        // 「。」末字墨迹后面还挂着半格，那半格也在行盒里）。现在横段与箭头停在行盒朝页边
        // 那一侧的边框上、整条 L 右移那半格。这里按产线几何摆：行盒右缘 = 末字 ink 缘 + 半格。
        val glyphs = listOf(
            rect(400f, 200f, 440f, 240f),
            rect(444f, 200f, 476f, 240f),
            rect(480f, 200f, 492f, 240f),
        )
        val line = rect(100f, 200f, 492f + noteLine * 0.5f, 240f)
        val leg = noteMarginLegPx(noteLine)
        val reach = noteLine * 0.5f
        val arrow = routeNoteArrow(
            bubble = rect(300f, 156f, line.right + leg, 198f),
            inkRects = glyphs,
            glyphs = glyphs,
            lineH = noteLine,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(line),
            targetInk = glyphs,
            marginSide = 1,
        )
        assertTrue("贴行末的正上要画出来（弧线或折线），实际=$arrow", arrow is NoteArrow.Elbow || arrow is NoteArrow.Curve)
        val pts = arrowPoints(arrow!!)
        assertEquals("箭头停在行盒朝页边那一侧的边框上", line.right, pts.last().x, 0.5f)
        assertTrue(
            "横段整截在行盒外（旧画法末字 ink 缘 ${glyphs.maxOf { it.right }} 在行盒内）：$pts",
            pts.drop(1).all { it.x >= line.right - 0.5f },
        )
        assertTrue("箭头不碰末字墨迹：$pts", pts.last().x > glyphs.maxOf { it.right })
        assertEquals("竖段从行盒缘再外退一个 reach", line.right + reach, pts.first().x, 0.5f)
        // 行首镜像：行盒左缘比首字 ink 缘靠左一个侧边空隙，横段同样停在盒边、整条 L 左移。
        val leftGlyphs = listOf(
            rect(108f, 200f, 148f, 240f),
            rect(152f, 200f, 184f, 240f),
            rect(188f, 200f, 220f, 240f),
        )
        val leftLine = rect(100f, 200f, 500f, 240f)
        val mirror = routeNoteArrow(
            bubble = rect(leftLine.left - leg, 156f, 300f, 198f),
            inkRects = leftGlyphs,
            glyphs = leftGlyphs,
            lineH = noteLine,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(leftLine),
            targetInk = leftGlyphs,
            marginSide = -1,
        )
        assertTrue("贴行首的正上要画出来（弧线或折线），实际=$mirror", mirror is NoteArrow.Elbow || mirror is NoteArrow.Curve)
        val mpts = arrowPoints(mirror!!)
        assertEquals("箭头停在行盒朝页边那一侧的边框上", leftLine.left, mpts.last().x, 0.5f)
        assertTrue(
            "横段整截在行盒外（旧画法首字 ink 缘 ${leftGlyphs.minOf { it.left }} 在行盒内）：$mpts",
            mpts.drop(1).all { it.x <= leftLine.left + 0.5f },
        )
        assertTrue("箭头不碰首字墨迹：$mpts", mpts.last().x < leftGlyphs.minOf { it.left })
        assertEquals("竖段从行盒缘再外退一个 reach", leftLine.left - reach, mpts.first().x, 0.5f)
    }

    @Test
    fun `corner note in the page margin goes right then down`() {
        // 真机「在几章中」+「使用 val」（2026-11-24 用户定口）：框在左侧页边空白里、选区贴行首。
        // 先竖后横那条（顺页边空白竖到底、再横着扎进首字左侧）读者说形状是反的：左上角的框
        // 要**先向右画横线，再拐 90° 竖着下来**，箭头朝下指到首字上。竖段也不许扎进字缝——
        // 上一版就是在 x≈134.3 从「在」（右缘 133）与「几」（左缘 134.8）中间切下去。
        val glyphs = listOf(
            rect(99f, 1328.7f, 133f, 1362.7f),
            rect(134.8f, 1330.7f, 167.8f, 1362.7f),
            rect(169.5f, 1328.7f, 202.5f, 1362.7f),
            rect(206.3f, 1328.7f, 235.3f, 1362.7f),
        )
        val line = rect(100f, 1320f, 980f, 1371f)
        val box = rect(14.7f, 1236.8f, 98f, 1318f)
        val arrow = routeNoteArrow(
            bubble = box,
            inkRects = glyphs,
            glyphs = glyphs,
            lineH = 40.6f,
            side = NoteSide.ABOVE_LEFT,
            lineBoxes = listOf(line),
            targetInk = glyphs,
            marginSide = -1,
        )
        assertTrue(
            "页边距里的框先横后竖（弧线或折线），实际=$arrow",
            arrow is NoteArrow.Elbow || arrow is NoteArrow.Curve,
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("首段从框的右边横出去", box.right, pts[0].x, 0.5f)
        assertEquals("箭头落在行盒上边", line.top, pts.last().y, 0.5f)
        assertTrue(
            "竖段要指在首字上，不许落进「在」与「几」之间的字缝，实际=${pts.last().x}",
            pts.last().x > glyphs[0].left + 1f && pts.last().x < glyphs[0].right - 1f,
        )
    }

    @Test
    fun `short gap below note centres its horizontal leader in the visible gap`() {
        // 真机「相邻批注左右留引线空间。」（桌面日志 2026-12-24 13:47，id=5）：框整体落在选区
        // 正下方、竖向空档 9.2px 画不下竖腿，改画一条横线指回原文。旧画法横线贴在框顶（453.2），
        // 与字之间整截空着；规则第 10 条要它走在可见缝的正中，与框脱开的那一截用弧连
        // （2026-12-24 用户定口）。
        //
        // 缝的上缘按**字墨迹**量、不按高亮底色（2026-12-24 用户）：底色是整行行盒高
        // （402..444），比字底低一截；而且横段与高亮在 x 上不重合（高亮 75..330、横段 330..430.8），
        // 横段头上那一截是本行**没被选中**的正文。这里按逐字墨迹复现：选区两个字 + 它右边
        // 同一行的正文一个字（字底同取真机实测的 438）。
        val selectionGlyphs = listOf(
            rect(75f, 412f, 103f, 438f),
            rect(304.00552f, 429f, 314.00552f, 438f),
        )
        val rowGlyphs = selectionGlyphs + rect(335f, 412f, 363f, 438f)
        val rowInk = rect(75f, 402f, 330f, 444f)
        val trace = mutableListOf<String>()
        val arrow = routeNoteArrow(
            bubble = rect(430.8f, 453.2f, 730.2f, 486.4f),
            inkRects = listOf(rect(814f, 360f, 842f, 402f), rowInk),
            glyphs = rowGlyphs,
            lineH = 42f,
            side = NoteSide.RIGHT,
            lineBoxes = listOf(
                rect(75f, 360f, 842f, 402f),
                rect(75f, 402f, 842f, 444f),
                rect(75f, 444f, 446.8f, 486f),
            ),
            targetInk = selectionGlyphs,
            cornerInk = listOf(rowInk),
            marginSide = -1,
            noteLines = 1,
            trace = trace,
        )
        assertTrue("这条要画出引线，实际=$arrow", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals(
            "横线走在可见缝的正中（字墨迹下缘 438 ↔ 框顶 453.2），实际=$arrow trace=${trace.joinToString("; ")}",
            445.6f, pts.last().y, 0.6f,
        )
        assertEquals("箭头停在选区右缘", 330f, pts.last().x, 0.6f)
    }

    @Test
    fun `line end above note keeps the leader outside the selected text`() {
        // 真机「内 {}」（2026-11-24 用户定口）：选区在行末、框在上方。引线方向没错，但竖段
        // 必须落在「}」右侧的页边空白里；旧画法从框底直着下去，竖段夹在「内」与「{}」之间，
        // 看着就是画进正文里。这里按逐字墨迹复现：目标字不止一个时，端字要取选区最右那个。
        // 2026-12-22 用户定口追加：横段与箭头停在**行盒朝页边那一侧的边框**上、整体在行盒外
        // （真机「不足以引发质的形变。」：旧画法从页边侧横着扎进字侧面，横段整截侵进行盒）。
        // 行盒右缘按产线口径 = 末字的 advance 缘（「。」后面那半格也算行盒），框的页边距那头
        // 也从行盒缘伸出（与布点同源）。
        val glyphs = listOf(
            rect(400f, 200f, 440f, 240f),
            rect(444f, 200f, 476f, 240f),
            rect(476f, 200f, 508f, 240f),
        )
        val row = rect(400f, 200f, 508f, 240f)
        val line = rect(0f, 200f, 508f + noteLine * 0.5f, 240f)
        val leg = noteMarginLegPx(noteLine)
        val box = rect(420f, 156f, line.right + leg, 198f)
        val arrow = routeNoteArrow(
            bubble = box,
            inkRects = listOf(row),
            glyphs = glyphs,
            lineH = noteLine,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(line),
            targetInk = glyphs,
            marginSide = 1,
        )
        assertTrue("贴行末的正上要画出来（弧线或折线），实际=$arrow", arrow is NoteArrow.Elbow || arrow is NoteArrow.Curve)
        val pts = arrowPoints(arrow!!)
        assertTrue(
            "竖段要落在「}」右侧的页边空白里，不能画进正文，实际=$pts（选区右缘 ${row.right}）",
            pts.first().x > row.right + 1f && abs(startDir(arrow).x) < 0.5f,
        )
        assertEquals("末段横着停在行盒朝页边那一侧的边框上", line.right, pts.last().x, 0.5f)
        assertTrue(
            "横段整截要在行盒外、不侵入原文行盒：$pts",
            pts.drop(1).all { it.x >= line.right - 0.5f },
        )
        assertEquals("末段水平", 0f, endDir(arrow).y, 0.5f)
    }

    @Test
    fun `wrapped selection note skips a middle line through the right margin`() {
        // 2026-12-16 用户定口（折行选区）：批注与锚行（折行选区的首行）之间隔着正文、
        // 直上走不通时，框与行末原文同在右侧、右页边是一整条空白：引线先顺着页边距竖下去
        // （隔多少行都不切字），再横着停在行末字行盒朝页边那一侧的边框上（横段不侵进行盒）
        // ——与行首 / 行末例外同一画法。
        // 左侧不对称：框不在最左时竖段会落进字列、outward 不成立，落回枚举直着走字缝。
        val glyphs = listOf(
            rect(400f, 200f, 440f, 240f),
            rect(444f, 200f, 476f, 240f),
            rect(476f, 200f, 508f, 240f),
        )
        val row = rect(400f, 200f, 508f, 240f)
        // 行盒右缘按产线口径 = 末字 advance 缘（2026-12-22 定口：横段停在行盒朝页边那一侧
        // 的边框上、不侵进行盒；见「line end above note keeps the leader outside the selected text」）。
        val targetLine = rect(0f, 200f, 508f + noteLine * 0.5f, 240f)
        // 中间隔着一行正文：竖段直着下去会切它，只能走页边距。
        val midGlyph = rect(380f, 130f, 500f, 170f)
        val midLine = rect(0f, 126f, 600f, 174f)
        val leg = noteMarginLegPx(noteLine)
        val box = rect(420f, 60f, targetLine.right + leg, 104f)
        val arrow = routeNoteArrow(
            bubble = box,
            inkRects = listOf(row),
            glyphs = glyphs + midGlyph,
            lineH = noteLine,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(targetLine, midLine),
            targetInk = glyphs,
            marginSide = 1,
        )
        assertTrue(
            "贴行末的正上隔一行也要画出来（弧线或折线），实际=$arrow",
            arrow is NoteArrow.Elbow || arrow is NoteArrow.Curve,
        )
        val pts = arrowPoints(arrow!!)
        assertTrue(
            "竖段要落在「}」右侧的页边空白里、从中间那行右边绕过去，实际=$pts（选区右缘 ${row.right}）",
            pts.first().x > row.right + 1f && abs(startDir(arrow).x) < 0.5f,
        )
        assertEquals("末段横着停在行盒朝页边那一侧的边框上", targetLine.right, pts.last().x, 0.5f)
        assertTrue(
            "横段整截要在行盒外、不侵入原文行盒：$pts",
            pts.drop(1).all { it.x >= targetLine.right - 0.5f },
        )
        assertEquals("末段水平", 0f, endDir(arrow).y, 0.5f)
    }

    @Test
    fun `top note above a short gap goes right then down at the selection end`() {
        // 真机「使用 val」（2026-11-24 用户第二次定口，实测坐标）：框贴在行上方，缝只有 2~3px，
        // 竖着进的末段画不出箭头。旧画法从框底下顺页边竖下去、再横着扎进首字左侧，读者说形状
        // 是反的。要的是：从框的**右边**横出去、再 90° 竖着下来，箭头朝下落在选区末端外侧。
        // 左侧那条缝其实不是空白（列表项的项目符号占着），竖段挤在那里就成了「贴边」。
        val glyphs = listOf(
            rect(150f, 1645.7f, 185f, 1679.7f),
            rect(184.5f, 1647.7f, 215.5f, 1679.7f),
            rect(238.4f, 1656.7f, 256.4f, 1675.7f),
            rect(257.8f, 1655.7f, 274.8f, 1676.7f),
            rect(276.3f, 1649.7f, 292.3f, 1676.7f),
        )
        val row = rect(150f, 1645.7f, 292.3f, 1679.7f)
        val line = rect(100f, 1645.7f, 468f, 1679.7f)
        val box = rect(109.4f, 1602.4f, 273f, 1643f)
        val arrow = routeNoteArrow(
            bubble = box,
            inkRects = listOf(row),
            glyphs = glyphs,
            lineH = noteLine,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(line),
            targetInk = glyphs,
            marginSide = -1,
        )
        assertTrue("缝太短也要画出来（弧线或折线），实际=$arrow", arrow is NoteArrow.Elbow || arrow is NoteArrow.Curve)
        val pts = arrowPoints(arrow!!)
        assertEquals("横段从框的右边离开，实际=$pts", box.right, pts.first().x, 0.5f)
        assertEquals("先向右横", 0f, startDir(arrow).y, 0.5f)
        assertTrue("横段要向右走、够长才画得出箭头，实际=$arrow", startDir(arrow).x >= 5f)
        assertEquals("再竖着下来", 0f, endDir(arrow).x, 0.5f)
        assertTrue("箭头朝下", endDir(arrow).y > 1f)
        assertTrue(
            "竖段要落在选区末端的外侧，不许从首字左侧扎进去，实际=${pts.last().x}",
            pts.last().x >= 292.3f - 0.5f,
        )
    }

    @Test
    fun `line end margin route detours around a neighbour box and still enters sideways`() {
        // 2026-12-27 用户定口，真机 ch=373「多小？」id=14：行末选区上方隔行的批注原本要
        // 走右边距 L（竖下再横着停在小字行盒右缘 989），但右边距里横着另一条批注框
        // (730.3,1204.9,1029.7,1238.0)，直竖段全撞在框里，兜底只好先绕到原文上方再竖下。
        // 新口径：页边距通道被挡时从框的侧边横出去，在障碍外侧（右边距更深处）竖下来，
        // 末段仍横着指向行末原文，绝不从原文上方竖着扎下来。
        val duo = rect(932.3619f, 1240.4987f, 959.3619f, 1267.4987f)
        val xiao = rect(961.99976f, 1240.4987f, 988.99976f, 1267.4987f)
        val question = rect(75f, 1270f, 103f, 1305f)
        val line = rect(130.5f, 1235f, 989f, 1270f)
        val bubble = rect(932.4f, 1169.9f, 1015.8f, 1203f)
        val blocker = rect(730.3f, 1204.9f, 1029.7f, 1238f)
        val trace = mutableListOf<String>()
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(duo, xiao, question),
            glyphs = listOf(duo, xiao, question),
            otherBubbles = listOf(blocker),
            lineH = 24f,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(line),
            targetInk = listOf(duo, xiao),
            marginSide = 1,
            noteLines = 1,
            trace = trace,
        )
        assertTrue("行末页边距通道要画出引线，实际=$arrow trace=${trace.joinToString("; ")}", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertTrue(
            "末段必须横着从右边距指向小字行盒右缘，实际=$pts trace=${trace.joinToString("; ")}",
            abs(endDir(arrow).y) < 0.5f && endDir(arrow).x < -1f,
        )
        assertEquals("箭头停在行盒朝右边距那一侧的边框上", line.right, pts.last().x, 0.5f)
        assertEquals(
            "横段的高度落在小字墨迹里（不绕到字上方）",
            (xiao.top + xiao.bottom) * 0.5f,
            pts.last().y,
            0.5f,
        )
        assertEquals("从框朝页边距的右边横出去", bubble.right, pts.first().x, 0.5f)
        assertEquals("首段先横着走向页边距", 0f, startDir(arrow).y, 0.5f)
        assertTrue("竖段要绕到邻框外侧（右边距更深处），实际=$pts", pts.drop(1).dropLast(1).all { it.x >= blocker.right - 0.5f })
    }

    @Test
    fun `wrapped selection note above starts from the near side and runs down the right margin`() {
        // 2027-01-01 用户定口，真机 id=340（「现在批注中所有的换行符都会随批注保存。嵌入模式…」）：
        // 折行选区在页面中下部行末起跨四行，批注框在页顶横向罩住正文，但右缘 1472.1 没伸进
        // 右边距（行盒右缘 1715）。旧实现走不通页边距 L，兜底从左下角 (49,341) 远侧横穿到
        // 右侧原文，读者要求引线必须近侧画到近侧，且折行选区优先走左右页边距再横向指原文。
        val selection = listOf(
            rect(1388.3f, 1528f, 1715f, 1597f),
            rect(125f, 1597f, 1715f, 1666f),
            rect(125f, 1666f, 1715f, 1735f),
            rect(125f, 1735f, 263f, 1804f),
        )
        val rowGlyphs = listOf(
            rect(1389.27f, 1542.5f, 1435.27f, 1589.5f),
            rect(1436.06f, 1544.5f, 1480.06f, 1587.5f),
            rect(1529.64f, 1542.5f, 1574.64f, 1587.5f),
            rect(1576.42f, 1542.5f, 1620.42f, 1587.5f),
            rect(1670f, 1543.5f, 1715f, 1587.5f),
        )
        // 框与目标行之间隔着正文：直着在右侧竖下会切字，只有左边距空着（旧兜底正是从左下角绕）。
        val body = listOf(rect(125f, 807f, 1715f, 1528f))
        val targetRow = rect(125f, 1528f, 1715f, 1597f)
        val bubble = rect(20.6f, 113.3f, 1472.1f, 341f)
        val trace = mutableListOf<String>()
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = selection,
            glyphs = body + rowGlyphs,
            lineH = 56.925f,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(targetRow) + selection.drop(1),
            targetInk = rowGlyphs,
            marginSide = 1,
            noteLines = 4,
            trace = trace,
        )
        assertTrue("这条要画出引线，实际=$arrow trace=${trace.joinToString("; ")}", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("近侧从框的右边出线，不许从远侧左下角起画", bubble.right, pts.first().x, 0.5f)
        assertEquals("首段先横着朝右边距", 0f, startDir(arrow).y, 0.5f)
        assertTrue("首段向右出线，实际=$pts", startDir(arrow).x > 1f)
        assertTrue(
            "竖段要落在行末行盒右缘之外的右边距里，实际=$pts",
            pts.drop(1).dropLast(1).all { it.x >= targetRow.right + 14f },
        )
        assertEquals("末段横着停在行末行盒右缘", targetRow.right, pts.last().x, 0.5f)
        assertEquals("末段水平指向原文", 0f, endDir(arrow).y, 0.5f)
        assertTrue("末段从右向左指原文，实际=$pts", endDir(arrow).x < -1f)
    }

    @Test
    fun `line start margin route detours around a neighbour box and still enters sideways`() {
        // 与「多小？」左右镜像：行首选区、框上方，左边距里横着另一条批注框。
        // 新口径同样从框左侧横出去、在障碍外侧竖下、末段横着指向行首原文。
        val first = rect(300f, 1240.4987f, 327f, 1267.4987f)
        val second = rect(330f, 1240.4987f, 357f, 1267.4987f)
        val line = rect(300f, 1235f, 850f, 1270f)
        val bubble = rect(273.2f, 1169.9f, 356.6f, 1203f)
        val blocker = rect(259.3f, 1204.9f, 558.7f, 1238f)
        val trace = mutableListOf<String>()
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(first, second),
            glyphs = listOf(first, second),
            otherBubbles = listOf(blocker),
            lineH = 24f,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(line),
            targetInk = listOf(first, second),
            marginSide = -1,
            noteLines = 1,
            trace = trace,
        )
        assertTrue("行首页边距通道要画出引线，实际=$arrow trace=${trace.joinToString("; ")}", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertTrue(
            "末段必须横着从左边距指向首字行盒左缘，实际=$pts trace=${trace.joinToString("; ")}",
            abs(endDir(arrow).y) < 0.5f && endDir(arrow).x > 1f,
        )
        assertEquals("箭头停在行盒朝左边距那一侧的边框上", line.left, pts.last().x, 0.5f)
        assertEquals(
            "横段的高度落在首字墨迹里（不绕到字上方）",
            (first.top + first.bottom) * 0.5f,
            pts.last().y,
            0.5f,
        )
        assertEquals("从框朝页边距的左边横出去", bubble.left, pts.first().x, 0.5f)
        assertEquals("首段先横着走向页边距", 0f, startDir(arrow).y, 0.5f)
        assertTrue("竖段要绕到邻框外侧（左边距更深处），实际=$pts", pts.drop(1).dropLast(1).all { it.x <= blocker.left + 0.5f })
    }

    @Test
    fun `top left note leaves its box on the right side`() {
        // 真机「使用 val」（2026-11-24 用户定口）：框摆在左上角，近端那一头（选区行首）
        // 缩在框背后。旧画法从框的**左边**横出去、再竖下来，读者看到的是「引线从最左边拉过来」。
        // 出边按 §6.1 定：左下 / 左上从框的右边横出去。
        val glyphs = listOf(
            rect(300f, 200f, 340f, 240f),
            rect(340f, 200f, 380f, 240f),
            rect(380f, 200f, 420f, 240f),
            rect(420f, 200f, 460f, 240f),
            rect(460f, 200f, 500f, 240f),
        )
        val row = rect(300f, 200f, 500f, 240f)
        val line = rect(0f, 200f, 600f, 240f)
        val box = rect(330f, 156f, 430f, 198f)
        val arrow = routeNoteArrow(
            bubble = box,
            inkRects = listOf(row),
            glyphs = glyphs,
            lineH = noteLine,
            side = NoteSide.ABOVE_LEFT,
            lineBoxes = listOf(line),
            targetInk = glyphs,
            cornerInk = listOf(row),
        )
        assertTrue("左上角的短 L 应画成弧线或折线，实际=$arrow", arrow is NoteArrow.Elbow || arrow is NoteArrow.Curve)
        val pts = arrowPoints(arrow!!)
        assertEquals("起点从框的右边出去，实际=$pts", box.right, pts.first().x, 0.5f)
        assertTrue("整条引线都该在框的右边，不许从背面绕，实际=$pts", pts.all { it.x >= box.right - 0.5f })
        assertEquals("末端落在文字上沿", row.top, pts.last().y, 0.5f)
    }

    @Test
    fun `top right note leaves its box on the left side`() {
        // 与上一条对称：右上 / 右下从框的**左边**横出去（§6.1），近端缩在框背后时不改从右边绕。
        val glyphs = listOf(
            rect(300f, 200f, 340f, 240f),
            rect(340f, 200f, 380f, 240f),
            rect(380f, 200f, 420f, 240f),
            rect(420f, 200f, 460f, 240f),
        )
        val row = rect(300f, 200f, 460f, 240f)
        val line = rect(0f, 200f, 600f, 240f)
        val box = rect(370f, 156f, 470f, 198f)
        val arrow = routeNoteArrow(
            bubble = box,
            inkRects = listOf(row),
            glyphs = glyphs,
            lineH = noteLine,
            side = NoteSide.ABOVE_RIGHT,
            lineBoxes = listOf(line),
            targetInk = glyphs,
            cornerInk = listOf(row),
        )
        assertTrue("右上角的短 L 应画成弧线或折线，实际=$arrow", arrow is NoteArrow.Elbow || arrow is NoteArrow.Curve)
        val pts = arrowPoints(arrow!!)
        assertEquals("起点从框的左边出去，实际=$pts", box.left, pts.first().x, 0.5f)
        assertTrue("整条引线都该在框的左边，不许从背面绕，实际=$pts", pts.all { it.x <= box.left + 0.5f })
        assertEquals("末端落在文字上沿", row.top, pts.last().y, 0.5f)
    }

    @Test
    fun `a leader that crosses another text row keeps its right angle`() {
        // 2026-12-09 用户定口：框与要指的那一行之间还隔着别的正文行（非相邻）时，
        // 一折 L 不再收成「起点到终点」的单段弧线——那根弧会从中间那一行上扫过去，
        // 读者看不出它要穿到哪儿。隔行保留直角折线（先沿行间空白横着让开，再竖直落下去）。
        val row = rect(200f, 200f, 600f, 240f)
        val middle = rect(0f, 260f, 600f, 300f)
        val glyphs = listOf(
            rect(200f, 200f, 240f, 240f),
            rect(240f, 200f, 280f, 240f),
            rect(280f, 200f, 320f, 240f),
        )
        val box = rect(60f, 320f, 160f, 362f)
        val arrow = routeNoteArrow(
            bubble = box,
            inkRects = listOf(row),
            glyphs = glyphs,
            lineH = noteLine,
            side = NoteSide.BELOW_LEFT,
            lineBoxes = listOf(row, middle),
            targetInk = glyphs,
            cornerInk = listOf(row),
        )
        assertTrue("隔行的引线要画出来：$arrow", arrow != null)
        assertTrue("隔行的 L 保留直角折线，不画单段弧：$arrow", arrow !is NoteArrow.Curve)
    }

    @Test
    fun `interline note beside the text walks along its bubble then drops vertically`() {
        // 真机「就像」（2026-12-09 用户定口）：框在原文右上方、隔了一行，且与原文在 x 轴上
        // 完全错开。旧画法从框底竖着下去，只能贴着原文旁边那条字缝落下，末段只剩十几像素，
        // 圆角一吃箭头就成了斜的（读者看到的不是「垂直指向原文」）。新规则：横段贴着框边
        // 走，竖段再折下来落进原文，末段有一整行高，箭头才真的垂着指过去。
        val lines = listOf(
            rect(110f, 1285f, 1730f, 1354f),
            rect(110f, 1354f, 1730f, 1423f),
            rect(110f, 1423f, 1730f, 1492f),
        )
        val glyphs = listOf(
            // 第一行：框所在的那一行（「去」在竖段上方，够不着）。
            rect(358f, 1290f, 400f, 1352f),
            rect(404f, 1290f, 446f, 1352f),
            // 第二行：竖段要从「正」「如」「小」之间的字缝里穿下去。
            rect(360f, 1364f, 402f, 1421f),
            rect(407f, 1364f, 448f, 1421f),
            rect(454f, 1364f, 478f, 1421f),
            // 第三行：要指的原文（「就像」）。
            rect(360f, 1425f, 403f, 1490f),
            rect(407f, 1425f, 450f, 1490f),
        )
        val anchor = listOf(
            rect(358.9f, 1437.5f, 404.5f, 1482.5f),
            rect(405.5f, 1437.5f, 451.7f, 1482.5f),
        )
        val bubble = rect(601f, 1285f, 1280.5f, 1350f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = anchor,
            glyphs = glyphs,
            lineH = 58.65f,
            side = NoteSide.ABOVE_RIGHT,
            lineBoxes = lines,
            targetInk = glyphs.filter { it.top >= 1425f },
            cornerInk = listOf(rect(358.9f, 1423f, 451.7f, 1492f)),
        )
        assertTrue("隔行错开的批注要画出引线，实际=$arrow", arrow != null)
        assertTrue("隔行的 L 保留直角折线，不收成单段弧，实际=$arrow", arrow is NoteArrow.Elbow)
        val pts = arrowPoints(arrow!!)
        // §0.4 第 1 条：第一段必须垂直于它离开的那条框边——横段在框底以下时，先从底边竖着出去。
        assertEquals("起点落在框底边上，实际=$pts", bubble.bottom, pts.first().y, 0.5f)
        assertEquals("先从框底竖着出去", 0f, startDir(arrow).x, 0.5f)
        // 规则第 10 条：行间穿行的横段走两行正中间（上一行墨迹下缘 1352、下一行墨迹上缘 1364）。
        assertEquals("横段走在两行正中间，实际=$pts", 1358f, pts[1].y, 0.5f)
        assertEquals("再竖直落向原文，实际=$pts", 0f, endDir(arrow).x, 0.5f)
        assertTrue(
            "末段竖线要够长（旧画法只剩十几像素），实际=${abs(endDir(arrow).y)}",
            abs(endDir(arrow).y) >= noteLine,
        )
        assertTrue(
            "竖段落在原文的收角带里（0.5em 内缩），实际=${pts.last().x}",
            pts.last().x in 381.4f..429.2f,
        )
    }

    /** 「就像」那条批注的现场几何（真机日志 + 截图实测），供下面两条用例共用。 */
    private fun jiuXiangArrow(bubble: Rect, solid: Boolean): NoteArrow? {
        val lines = listOf(
            rect(110f, 1285f, 1730f, 1354f),
            rect(110f, 1354f, 1730f, 1423f),
            rect(110f, 1423f, 1730f, 1492f),
        )
        val glyphs = listOf(
            rect(358f, 1290f, 400f, 1352f),
            rect(404f, 1290f, 446f, 1352f),
            rect(360f, 1364f, 402f, 1421f),
            rect(407f, 1364f, 448f, 1421f),
            rect(454f, 1364f, 478f, 1421f),
            rect(360f, 1425f, 403f, 1490f),
            rect(407f, 1425f, 450f, 1490f),
        )
        val anchor = listOf(
            rect(358.9f, 1437.5f, 404.5f, 1482.5f),
            rect(405.5f, 1437.5f, 451.7f, 1482.5f),
        )
        return routeNoteArrow(
            bubble = bubble,
            inkRects = anchor,
            glyphs = glyphs,
            lineH = 58.65f,
            side = NoteSide.ABOVE_RIGHT,
            lineBoxes = lines,
            targetInk = glyphs.filter { it.top >= 1425f },
            cornerInk = listOf(rect(358.9f, 1423f, 451.7f, 1492f)),
            bubbleSolid = solid,
        )
    }

    @Test
    fun `transparent bubble lets the interline run sit in the mid gap`() {
        // 真机「就像」的框底（1363）已经压进两行之间那条缝，缝中线 1355.5 落在框底那一截
        // 行距里（这一行没有字）。框透明时那一截是空的，横段按规则第 10 条走正中；框有底 /
        // 边框时进框会被框盖住，只能贴框边。
        val edge = rect(601f, 1304.4f, 1280.5f, 1363f)
        val clear = jiuXiangArrow(edge, solid = false)
        val clearPts = arrowPoints(clear!!)
        assertEquals("透明框：横段走在两行正中间，实际=$clearPts", 1358f, clearPts.first().y, 0.5f)
        // §0.4 第 1 条：横段在框的行距里时，从**侧边**横着出去（水平 ⟂ 竖边），起点落在框边上。
        assertEquals("起点落在框的左边框上，实际=$clearPts", edge.left, clearPts.first().x, 0.5f)
        assertEquals("横着出去", 0f, startDir(clear).y, 0.5f)
        assertTrue("起点不许悬在框里，实际=$clearPts", clearPts.first().x <= edge.left + 0.5f)
        val framed = jiuXiangArrow(edge, solid = true)
        val framedPts = arrowPoints(framed!!)
        assertEquals("有底 / 边框：横段贴框边", edge.bottom, framedPts.first().y, 0.5f)
        assertEquals("起点落在框底边的收角带里", edge.left + 29.3f, framedPts.first().x, 0.5f)
    }

    @Test
    fun `an adjacent corner leader is still a single arc`() {
        // 同一个形状，中间没有别的正文行（框就贴在那一行的上方）：照旧收成单段弧线。
        val row = rect(300f, 200f, 500f, 240f)
        val glyphs = listOf(
            rect(300f, 200f, 340f, 240f),
            rect(340f, 200f, 380f, 240f),
            rect(380f, 200f, 420f, 240f),
            rect(420f, 200f, 460f, 240f),
            rect(460f, 200f, 500f, 240f),
        )
        val box = rect(330f, 156f, 430f, 198f)
        val arrow = routeNoteArrow(
            bubble = box,
            inkRects = listOf(row),
            glyphs = glyphs,
            lineH = noteLine,
            side = NoteSide.ABOVE_LEFT,
            lineBoxes = listOf(row),
            targetInk = glyphs,
            cornerInk = listOf(row),
        )
        assertTrue("相邻的短 L 收成单段弧线：$arrow", arrow is NoteArrow.Curve)
    }

    @Test
    fun `sentence punctuation trims the right padding`() {
        // 同为 3 个全角字宽：句末标点那一版右内缩收到 2px，框应窄出 padX - 2px。
        val plain = noteBoxFit("四字字", noteMetrics, 1000f, 1000f, EstimatedNoteTextSizer)
        val punct = noteBoxFit("四字。", noteMetrics, 1000f, 1000f, EstimatedNoteTextSizer)
        assertEquals(noteMetrics.padX - 2f, plain.width - punct.width, 0.01f)
        assertTrue(noteEndsWithSentencePunctuation("四字。”"))
        assertTrue(!noteEndsWithSentencePunctuation("四字"))
        // 2026-12-17 用户定口：半角 !?;: 不参与收紧——字形窄、右侧没有全角自带的那半格
        // 空白，收到 2px 会贴边；半角收尾的批注右内缩与正常文字相同。
        for (p in listOf('!', '?', ';', ':')) {
            assertTrue("半角 $p 不收紧", !noteEndsWithSentencePunctuation("四字$p"))
            assertEquals(noteMetrics.padX, noteMetrics.rightPadFor("四字$p"), 0.01f)
        }
    }

    @Test
    fun `small icon never covers its anchor ink`() {
        // 锚点就在页面最后一行：右下角放不下时也要绕开锚点墨迹，不能糊在字上。
        val anchor = rect(0f, 760f, 600f, 800f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor))),
            textInk = (0 until 20).map { i -> rect(0f, i * 40f, 600f, i * 40f + 40f) },
            contentBottom = 800f,
            pageRight = 604f,
        )
        val b = bubbles.single()
        assertTrue("整页排满应退成小图标，实际=$b", b.compact)
        val h = if (b.heightPx > 0f) b.heightPx else b.widthPx
        val box = rect(b.leftPx, b.topPx, b.leftPx + b.widthPx, b.topPx + h)
        assertTrue("小图标压到了锚点墨迹：box=$box ink=$anchor", !box.overlaps(anchor))
        assertTrue(
            "小图标应留在页面内：box=$box",
            box.left >= 0f && box.top >= 0f && box.right <= 604f && box.bottom <= 800f,
        )
    }

    @Test
    fun `first picker keeps its spot when a second note competes`() {
        // 两条批注抢同一块近处空白：先挑的拿走它，位置与单独放置时一模一样；后来者换到页边距。
        val anchor = rect(0f, 0f, 200f, 20f)
        val block = rect(0f, 220f, 600f, 800f)
        val alone = place(
            notes = listOf(noteInk(1, listOf(anchor))),
            textInk = listOf(anchor, block),
        )
        val both = place(
            notes = listOf(noteInk(1, listOf(anchor)), noteInk(2, listOf(anchor))),
            textInk = listOf(anchor, block),
        )
        assertEquals(2, both.size)
        assertEquals("先挑者的位置不该被后来者挤走", alone.single().leftPx, both[0].leftPx)
        assertEquals(alone.single().topPx, both[0].topPx)
        assertTrue("两条不能重叠", !boxOf(both[0]).overlaps(boxOf(both[1])))
        assertTrue("后来者应换到别的位置", both[1].topPx != both[0].topPx || both[1].leftPx != both[0].leftPx)
    }

    @Test
    fun `same line notes each find their own spot`() {
        // 新口径（§4.1）：同一块行侧空白先尝试都放下；放得下就一起落在这里，不按长短抢位。
        val anchor = rect(0f, 0f, 300f, 40f)
        val bubbles = place(
            notes = listOf(
                noteInk(1, listOf(anchor), "短"),
                noteInk(2, listOf(anchor), "也短"),
            ),
            textInk = listOf(anchor),
            pageRight = 700f,
            contentBottom = 800f,
            pageBottom = 800f,
        )
        assertEquals(2, bubbles.size)
        assertTrue(
            "两条都应落在本行右侧的侧位：${bubbles.map { "${it.leftPx},${it.topPx}" }}",
            bubbles.all { it.leftPx >= anchor.right + noteMetrics.nearGapX - 0.5f && it.topPx < anchor.bottom + noteLine },
        )
        assertTrue("两条都要能整句读完", bubbles.none { it.compact })
        assertTrue(
            "同行的两条都在同一行带里：${bubbles.map { it.topPx }}",
            bubbles.all { it.topPx < anchor.bottom + noteLine },
        )
        assertTrue("同行的两条不该重叠", !boxOf(bubbles[0]).overlaps(boxOf(bubbles[1])))
        assertTrue(
            "两条都不压正文：${bubbles.map { boxOf(it) }}",
            bubbles.none { boxOf(it).overlaps(anchor) },
        )
    }

    /** 新口径（§3.2）：同行两条短批注先抢本行右侧的侧位，抢不到的那条再落到本行下方。 */
    @Test
    fun `same row notes share the side blank or the row below`() {
        val row = rect(0f, 0f, 200f, 40f)
        val left = rect(20f, 0f, 60f, 40f)
        val right = rect(120f, 0f, 160f, 40f)
        val bubbles = place(
            notes = listOf(
                noteInk(1, listOf(left), "左边这条"),
                noteInk(2, listOf(right), "右边这条"),
            ),
            textInk = listOf(row),
            pageRight = 700f,
            contentBottom = 800f,
            pageBottom = 800f,
        )
        assertEquals(2, bubbles.size)
        val side = bubbles.firstOrNull { it.leftPx >= row.right + noteMetrics.nearGapX - 0.5f }
        assertTrue(
            "应有一条先占本行右侧的侧位：${bubbles.map { "${it.leftPx},${it.topPx}" }}",
            side != null,
        )
        assertTrue("两条都要能整句读完", bubbles.none { it.compact })
        assertTrue("两条都不能重叠", !boxOf(bubbles[0]).overlaps(boxOf(bubbles[1])))
        assertTrue(
            "两条都不压正文：${bubbles.map { boxOf(it) }}",
            bubbles.none { boxOf(it).overlaps(row) },
        )
        assertTrue(
            "两条都贴在本行上下这一带：top=${bubbles.map { it.topPx }}",
            bubbles.all { it.topPx < row.bottom + 2 * noteLine },
        )
    }

    @Test
    fun `band a few pixels short still holds the note next to its row`() {
        // 真机第 1 条：带子比一行只差几像素时，旧实现整条跳过，批注只好跑到三行以外。
        // 现在往下贴住锚点（少留这一侧的 margin），就在本行上方放下。
        val above = rect(0f, 40f, 100f, 80f)
        val row = rect(0f, 100f, 600f, 140f)
        val far = rect(0f, 0f, 600f, 20f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(row), "紧贴上方")),
            textInk = listOf(above, row),
            contentRight = 600f,
            contentBottom = 140f,
            pageRight = 620f,
            pageBottom = 140f,
        )
        val b = bubbles.single()
        assertTrue("不该退成小图标：$b", !b.compact)
        assertEquals(1, b.maxLines)
        val bottom = b.topPx + b.maxLines * b.fontPx * NOTE_BUBBLE_LINE_RATIO
        assertTrue("应紧贴本行上方，实际 top=${b.topPx} bottom=$bottom", b.topPx > 60f && bottom <= 100.5f)
        assertTrue("不该跑到页顶那条空白：top=${b.topPx}", b.topPx > far.bottom)
    }

    /** 规则 6 / 7：同行的两条长批注共用本行附近那块空白，互不重叠、各自整句读完。 */
    @Test
    fun `two notes on one row share the near blank without overlapping`() {
        val row = rect(0f, 100f, 600f, 140f)
        val right = rect(450f, 100f, 550f, 140f)
        val left = rect(300f, 100f, 400f, 140f)
        val bubbles = place(
            notes = listOf(
                noteInk(1, listOf(left), "左边这条批注写得比较长一些再多几个字"),
                noteInk(2, listOf(right), "右边这条也长"),
            ),
            textInk = listOf(row),
            figures = listOf(rect(0f, 0f, 280f, 600f)),
            contentBottom = 600f,
            pageBottom = 600f,
        )
        assertEquals(2, bubbles.size)
        val l = bubbles.first { it.text.startsWith("左边") }
        val r = bubbles.first { it.text.startsWith("右边") }
        assertTrue("两条都要能整句读完", !l.compact && !r.compact)
        assertTrue(
            "两条都贴在本行上下这一带：${l.topPx} / ${r.topPx}",
            listOf(l, r).all {
                boxOf(it).bottom >= row.top - noteMetrics.em - 0.5f &&
                    boxOf(it).top <= row.bottom + noteMetrics.em
            },
        )
        assertTrue("两条不能重叠：${l.leftPx} / ${r.leftPx}", !boxOf(l).overlaps(boxOf(r)))
    }

    /**
     * 规则 4（2026-12-07 用户定口）：上 / 下相邻的框要和原文在 x 上错开，并在原文凸出那侧
     * 留出 1rem 引线走廊。框从选区左缘再往外伸 1rem，选区的右半段因此完整露出来。
     */
    @Test
    fun `corner box overhangs the selection edge by one em`() {
        val row = rect(0f, 100f, 600f, 140f)
        val anchor = rect(300f, 100f, 400f, 140f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor), "用几章来")),
            textInk = listOf(row),
            // 上方留白只够贴着字放（放不下 1rem 竖直引线）：这一格才轮到 L 形的四角框。
            // 留白够时（2026-12-09 用户定口）先走「正上 1rem、横向对准锚点」，不再错开一个字。
            figures = listOf(rect(0f, 65f, 620f, 75f)),
            contentRight = 600f,
            contentBottom = 500f,
            pageRight = 620f,
            pageBottom = 500f,
        )
        val b = bubbles.single()
        val bottom = b.topPx + b.maxLines * noteLine
        assertTrue("应落在锚点上方：bottom=$bottom", bottom <= 100f + 0.5f)
        // 新口径（§3.2 第 3、4 项）：同距「上 → 右」优先，所以角位一般落在右上。
        // 1rem 从**墨迹到墨迹**算：框左缘 = 选区左缘 + 1rem，走廊在框与选区之间。
        assertEquals(
            "右上优先：框左缘 = 选区左缘 + 1rem，实际 left=${b.leftPx}",
            anchor.left + noteMetrics.nearGapX,
            b.leftPx,
            0.5f,
        )
        assertTrue(
            "选区左侧要留出 ≥1rem 走廊：left=${b.leftPx}",
            b.leftPx - anchor.left >= noteMetrics.nearGapX - 0.5f,
        )
        assertTrue("框不能整条跑到选区右边太远：left=${b.leftPx}", b.leftPx < anchor.right)
    }

    /**
     * 同一行多条批注时给左侧那条留引线空档（2026-10-24 用户定口）：
     * 落在这一行上方 / 下方的框，左缘不得越过左侧批注**第二个字的左缘**——
     * 也就是它第一个字的下方（或上方）要空出来，那条批注的画线才接得进去。
     */
    @Test
    fun `below and above boxes keep the left note first character clear`() {
        val row = rect(0f, 100f, 600f, 140f)
        // 右边这条很长：不加约束时「正下」会把框摊满整行、左缘一路压到页左。
        val ink = rect(300f, 100f, 400f, 140f)
        val longText = "长".repeat(42)
        val lines = listOf(NoteTextLine(rect = row, blockId = 0, index = 0))
        val band = rect(0f, 141f, 700f, 800f)
        // 左侧那条批注的首字在 100，第二个字左缘 = 100 + 一个汉字（正文 20px）。
        val reserve = 100f + 20f
        val unguarded = candidates(noteInk(1, listOf(ink), longText), listOf(band), lines)
        assertTrue(
            "没有左侧批注时本来可以摊到页左（对照组）：${unguarded.map { it.side to it.rect.left }}",
            unguarded.any {
                (it.side == NoteSide.BELOW || it.side == NoteSide.ABOVE) && it.rect.left < reserve
            },
        )
        val guarded = candidates(
            noteInk(1, listOf(ink), longText),
            listOf(band),
            lines,
            otherRowLeft = mapOf(0 to 100f),
        )
        val verticalSides = setOf(
            NoteSide.BELOW_RIGHT, NoteSide.ABOVE_RIGHT, NoteSide.BELOW, NoteSide.ABOVE,
        )
        assertTrue(
            "框左缘不得越过左侧批注第二个字的左缘：${guarded.filter { it.side in verticalSides }.map { it.side to it.rect.left }}",
            guarded.filter { it.side in verticalSides }.all { it.rect.left >= reserve - 0.5f },
        )
        assertTrue("约束不该让批注彻底没位置", guarded.isNotEmpty())
    }

    @Test
    fun `right side note keeps the left note first character clear`() {
        val row = rect(0f, 100f, 600f, 140f)
        val left = rect(100f, 100f, 120f, 140f)
        val right = rect(300f, 100f, 320f, 140f)
        val bubbles = place(
            notes = listOf(
                noteInk(1, listOf(left), "左边"),
                // 右这条写得很长：两个斜向都放不下一行，只能落到「正下」；正是它会摊到页左。
                noteInk(2, listOf(right), "长".repeat(42)),
            ),
            textInk = listOf(row),
            contentRight = 600f,
            contentBottom = 800f,
            pageRight = 620f,
            pageBottom = 800f,
        )
        val r = bubbles.single { it.annotationId == 2L }
        assertTrue("右边那条不能退成小图标：$r", !r.compact)
        assertTrue(
            "正下的框不能让过左侧批注首字那一格：left=${r.leftPx}",
            r.leftPx >= 100f + 20f - 0.5f,
        )
        assertTrue("左边那条仍在这页上", bubbles.any { it.annotationId == 1L })
    }

    /** 规则 8（2026-12-07 用户定口）：整句折行也放不下时直接塌成小图标，不再截断成两三行。 */
    @Test
    fun `page margin column collapses an over long note to the icon`() {
        val row = rect(0f, 100f, 600f, 140f)
        val ink = rect(100f, 100f, 300f, 140f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(ink), "这段批注相当长放进页边距会折很多行")),
            textInk = listOf(row),
            figures = listOf(
                rect(0f, 0f, 700f, 100f),
                rect(0f, 140f, 700f, 800f),
            ),
            contentBottom = 800f,
            pageRight = 700f,
            pageBottom = 800f,
        )
        val b = bubbles.single()
        assertTrue("页边距窄列放不下整句 ⇒ 小图标：$b", b.compact)
        assertEquals("图标尺寸固定", 1, b.maxLines)
        assertTrue("图标仍在页面内：$b", b.leftPx >= 0f && b.topPx >= 0f)
    }

    /**
     * 2026-10-24 用户定口：正右看的是「这一行右边还剩多少空白」，不是段末行身份。
     * 左对齐的短行（代码行 / 标题行）右边本来就是空白区，段中行也要先把正右排在第一位。
     */
    @Test
    fun `mid paragraph line with blank to the right takes the right side first`() {
        // 两行同属一段（blockId 相同）：基准行是段中行，但它右边离版心右缘还有 400。
        val row = rect(0f, 100f, 200f, 140f)
        val next = rect(0f, 160f, 600f, 200f)
        val ink = rect(0f, 100f, 200f, 140f)
        val lines = listOf(
            NoteTextLine(rect = row, blockId = 0, index = 0),
            NoteTextLine(rect = next, blockId = 0, index = 1),
        )
        // 右侧那一列只从本行开始：上方没有空档，距离相同才轮得到「上 → 右」的方向名次。
        val column = rect(202f, 100f, 700f, 155f)
        val below = rect(0f, 210f, 700f, 800f)
        val list = candidates(noteInk(1, listOf(ink), "短"), listOf(column, below), lines)
        val ordered = list.sortedWith(notePlacementOrder())
        assertEquals("段中行右边有空白时正右也是第一优先级", NoteSide.RIGHT, ordered.first().side)
    }

    @Test
    fun `code line inside one block still lands on its right`() {
        // pre code：三行同属一个块（段中行），左对齐、右边大片空白 ⇒ 正右第一。
        val rows = (0..2).map { rect(0f, it * 22f, 180f, it * 22f + 20f) }
        val lines = rows.mapIndexed { i, r -> NoteTextLine(rect = r, blockId = 3, index = i) }
        val ink = rect(0f, 22f, 120f, 42f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(ink), "这里")),
            textInk = rows,
            textLines = lines,
            contentRight = 600f,
            pageRight = 700f,
            pageBottom = 800f,
        )
        val b = bubbles.single()
        assertTrue("代码行右边有空白，旁注该落在右半边：left=${b.leftPx}", b.leftPx >= 180f)
        // 就近取位：右列里比所选行稍上 / 稍下的框可能更近，只要还贴着这组代码行即可。
        assertTrue("应贴在同一组代码行旁边：top=${b.topPx}", b.topPx < 66f)
    }

    @Test
    fun `full mid line can use its own right margin`() {
        // 满行的左右页边距**可以用**：只要真有空白，正右 / 正左照常生成；
        // 满行本身不再是「连候选都不生成」（2026-10-27 用户定口）。
        // 旧的四角名次 / 页边距档已随九条作废（2026-12-07），这里只看候选项还在不在。
        val row = rect(0f, 100f, 600f, 140f)
        val next = rect(0f, 160f, 600f, 200f)
        val ink = rect(100f, 100f, 300f, 140f)
        val lines = listOf(
            NoteTextLine(rect = row, blockId = 0, index = 0),
            NoteTextLine(rect = next, blockId = 0, index = 1),
        )
        val list = candidates(
            noteInk(1, listOf(ink), "短"),
            listOf(rect(600f + noteMetrics.sideGap, 0f, 700f, 800f), rect(0f, 210f, 700f, 800f)),
            lines,
        )
        val besideRow = list.filter {
            it.side == NoteSide.RIGHT && it.ring == 0 &&
                it.rect.bottom > row.top && it.rect.top < row.bottom
        }
        assertTrue("满行自己的右页边距要能生成：$besideRow", besideRow.isNotEmpty())
        assertTrue(
            "下一行的正右算本行相邻空间（对本行是右下）：${list.map { "${it.side}#${it.ring}" }}",
            list.any {
                it.side == NoteSide.BELOW_RIGHT && it.ring == 0 && it.rect.top >= row.bottom - 0.5f
            },
        )
    }

    /**
     * 规则 1（2026-12-07）：多行选区仍以**末行**为基准；末行上的另一条与跨行批注
     * 都落到末行下方最近的空白里，各自贴着自己的墨迹。
     */
    @Test
    fun `multi line anchor uses the last line as its base`() {
        val row0 = rect(0f, 0f, 500f, 40f)
        val row1 = rect(0f, 40f, 500f, 80f)
        val spans = rect(0f, 0f, 300f, 40f)
        val tail = rect(0f, 40f, 160f, 80f)
        val onLast = rect(300f, 40f, 480f, 80f)
        val bubbles = place(
            notes = listOf(
                noteInk(1, listOf(spans, tail), "跨行"),
                noteInk(2, listOf(onLast), "同一末行"),
            ),
            textInk = listOf(row0, row1),
            contentBottom = 800f,
            pageBottom = 800f,
        )
        assertEquals(2, bubbles.size)
        val spanning = bubbles.single { it.annotationId == 1L }
        val lastLine = bubbles.single { it.annotationId == 2L }
        // 新口径（§3.2）：侧位右侧只看**末行**。两条都先抢末行右侧那块空白（同一列上下叠放），
        // 仍以末行为基准，不再要求框横向压住选区。
        assertTrue(
            "末行那条应在末行右侧的侧位：left=${lastLine.leftPx}",
            lastLine.leftPx >= row1.right + noteMetrics.nearGapX - 0.5f,
        )
        assertTrue(
            "末行那条落在末行行带里：top=${lastLine.topPx}",
            lastLine.topPx >= row1.top - 0.5f && lastLine.topPx < row1.bottom + noteLine,
        )
        assertTrue(
            "跨行批注也以末行为基准、落在末行右侧：top=${spanning.topPx} left=${spanning.leftPx}",
            spanning.topPx >= row1.top - 0.5f && spanning.leftPx >= row1.right,
        )
        assertTrue("两条不能重叠", !boxOf(spanning).overlaps(boxOf(lastLine)))
        assertTrue(
            "两条都不压正文：${bubbles.map { boxOf(it) }}",
            bubbles.none { boxOf(it).overlaps(row0) || boxOf(it).overlaps(row1) },
        )
    }

    @Test
    fun `multi line note falls back to the first line when the last line has no room`() {
        // 2026-10-25 用户定口：批注位置先按末行；末行那一圈放不下，才试首行那一圈。
        // 「上一行偏右选到下一行偏左」的长选区里，末行右侧 / 下方常常全是字，首行右侧才是空的。
        val above = rect(0f, 0f, 600f, 40f)   // 上一行满行：首行上方没有空白
        val row0 = rect(0f, 40f, 300f, 80f)   // 首行短：右侧空着
        val row1 = rect(0f, 80f, 600f, 120f)   // 末行满：右 / 下 / 左都没地方
        val firstSel = rect(100f, 40f, 300f, 80f)
        val lastSel = rect(0f, 80f, 200f, 120f)
        val b = place(
            notes = listOf(noteInk(1, listOf(firstSel, lastSel), "想法")),
            textInk = listOf(above, row0, row1),
            contentBottom = 120f,
            pageRight = 600f,
            pageBottom = 120f,
            textLines = listOf(
                NoteTextLine(above, blockId = 0, index = 0),
                NoteTextLine(row0, blockId = 0, index = 1),
                NoteTextLine(row1, blockId = 0, index = 2),
            ),
        ).single()
        assertTrue("末行放不下就该落到首行那一圈：$b", !b.compact && b.topPx < row1.top)
        // 2026-10-25 用户定口（引线规则第 6 条）：位置由首行那一圈定下来，但框离**选区末尾**更近
        // （末行右端），引线就指末尾那一行，不再跟着「决定落位的那一行」走。
        val tip = arrowPoints(b.arrow!!).last()
        assertEquals("引线指向选区末尾（x≈200），实际 ${arrowPoints(b.arrow!!)}", 200f, tip.x, 0.5f)
        assertTrue("端点落在末行：$tip", tip.y >= row1.top - 0.5f)
    }

    /** 新口径（§3.2）：侧位永远优先——末行右侧有区就先占侧位，不再先看首行上方。 */
    @Test
    fun `multi line note takes the side blank of its last line`() {
        val row0 = rect(0f, 40f, 300f, 80f)
        val row1 = rect(0f, 80f, 200f, 120f)
        val firstSel = rect(0f, 40f, 300f, 80f)
        val lastSel = rect(0f, 80f, 200f, 120f)
        val b = place(
            notes = listOf(noteInk(1, listOf(firstSel, lastSel), "想法")),
            textInk = listOf(row0, row1),
            contentBottom = 120f,
            pageRight = 600f,
            pageBottom = 120f,
            textLines = listOf(
                NoteTextLine(row0, blockId = 0, index = 0),
                NoteTextLine(row1, blockId = 0, index = 1),
            ),
        ).single()
        assertTrue(
            "末行右侧是最近的侧位：left=${b.leftPx} top=${b.topPx}",
            !b.compact && b.leftPx >= row1.right + noteMetrics.nearGapX - 0.5f,
        )
        assertTrue("框落在末行行带里：top=${b.topPx}", b.topPx < row1.bottom + noteLine)
        assertTrue("应画得出引线：$b", b.arrow != null)
        assertTrue("不压正文：${boxOf(b)}", !boxOf(b).overlaps(row0) && !boxOf(b).overlaps(row1))
        val tip = arrowPoints(b.arrow!!).last()
        // 框贴着末行右侧，末行离框最近（noteArrowRow 按框到头 / 尾哪一行更近取），引线指末行。
        assertTrue("引线指末行：$tip", tip.y in row1.top - 0.5f..row1.bottom + 0.5f)
        assertTrue("端点落在末行选区范围内：$tip", tip.x in -0.5f..lastSel.right + 0.5f)
    }

    @Test
    fun `arrow follows the row it is asked to point at`() {
        // routeNoteArrow 只认调用方给的那一行（哪一行由「离选区开头近还是末尾近」定）。
        // 框高跨两行时不再按「与框纵向最近的那一行」倒向首行（两行都是 0 距离，旧实现取到列表第一个）。
        val firstRow = rect(100f, 100f, 300f, 140f)
        val lastRow = rect(100f, 140f, 500f, 180f)
        val bubble = rect(600f, 80f, 700f, 200f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(firstRow, lastRow),
            side = NoteSide.RIGHT,
            targetInk = listOf(lastRow),
        )
        assertTrue("应画得出箭头", arrow != null)
        val tip = arrowPoints(arrow!!).last()
        // 2026-12-12 起正右同行走竖横竖：末端竖着落进末行下边，x 落在末行收角带里
        // （离右端 0.5em 之内），不再钉在行盒右边上。
        assertEquals("引线指向末行末端", 500f, tip.x, 2.5f)
        assertTrue("端点落在末行内：$tip", tip.y in lastRow.top - 0.5f..lastRow.bottom + 0.5f)
    }

    @Test
    fun `multi line leader points at the nearer end of the selection`() {
        // 引线规则第 6 条（2026-10-25 用户定口）：位置定下来后，框离开头近就指首行、离末尾近就指末行。
        val lines = listOf(
            NoteTextLine(rect(100f, 0f, 500f, 40f), blockId = 0, index = 0),
            NoteTextLine(rect(100f, 40f, 300f, 80f), blockId = 0, index = 1),
        )
        val ink = listOf(rect(100f, 0f, 500f, 40f), rect(100f, 40f, 300f, 80f))
        // 框在左下：离选区开头（首字左上角 100,0）近 ⇒ 指首行。
        assertEquals(0, noteArrowRow(rect(0f, 40f, 90f, 80f), ink, lines))
        // 框在右下：离选区末尾（末字右下角 300,80）近 ⇒ 指末行。
        assertEquals(1, noteArrowRow(rect(320f, 40f, 400f, 80f), ink, lines))
        // 单行选区不用挑。
        assertEquals(0, noteArrowRow(rect(0f, 0f, 90f, 40f), listOf(ink[0]), lines))
    }

    @Test
    fun `near tie between the two ends points at the base (last) row`() {
        // 真机 ch=373 id=5「相邻批注左右留引线空间。」：选区跨两行，首行只剩行末一小段。
        // 框在选区下方偏右：离开头角点 113.3px、离末尾（窄字形，墨迹右缘 314 而非行盒 330）
        // 角点 117.1px——差不到一个行高。浮点零头判给首行，框上移 7px 锚行就翻向
        // （2026-12-24 日志：同一份墨迹，框 453.2 指末行、框 446.2 指首行）。
        // 定口：差一个行高以内算同样近，同样近仍贴基准行（末行）。
        val lines = listOf(
            NoteTextLine(rect(75f, 360f, 842f, 402f), blockId = 0, index = 5),
            NoteTextLine(rect(75f, 402f, 842f, 444f), blockId = 0, index = 6),
        )
        val ink = listOf(
            rect(814f, 370f, 841f, 396f),
            rect(75f, 412f, 103f, 438f),
            rect(304f, 429f, 314f, 438f),
        )
        val bubble = rect(430.8f, 446.2f, 730.2f, 479.4f)
        assertEquals("同样近仍贴基准行：指末行", 1, noteArrowRow(bubble, ink, lines))
    }

    /**
     * 规则 2（2026-12-07）：左右两侧距离相同时「右」先于「左」，即使右边只剩版心内一窄条。
     * 上下都用满行挡住，只看左右。
     */
    @Test
    fun `indented line with the selection on its right puts the note on the right`() {
        val above = rect(0f, 60f, 600f, 100f)
        val row = rect(300f, 100f, 520f, 120f)
        val below = rect(0f, 120f, 600f, 140f)
        val b = place(
            notes = listOf(noteInk(1, listOf(row), "短")),
            textInk = listOf(above, row, below),
            contentLeft = 40f,
            contentRight = 600f,
            pageRight = 640f,
            contentBottom = 800f,
            pageBottom = 800f,
        ).single()
        assertTrue("左右同距时正右先于正左：left=${b.leftPx}", b.leftPx >= 520f)
        assertTrue("不该退成小图标：$b", !b.compact)
    }

    @Test
    fun `upper row note keeps its spot when a lower row packs a group`() {
        // 行自上而下是硬顺序：上面那行的单条先算好，下面两行的那组不能先把它挤走。
        // 上面这行不是所在段落的末行，按新口径不再试正右，它按自己的阶梯落位即可；
        // 关键是位置与「单独放置」时完全一致。
        val row0 = rect(0f, 0f, 600f, 40f)
        val row1 = rect(0f, 60f, 600f, 100f)
        val leftInk = rect(0f, 60f, 300f, 100f)
        val rightInk = rect(300f, 60f, 600f, 100f)
        val figures = listOf(rect(600f, 100f, 700f, 800f))
        val alone = place(
            notes = listOf(noteInk(1, listOf(row0), "上")),
            textInk = listOf(row0, row1),
            figures = figures,
            contentBottom = 800f,
            pageBottom = 800f,
        ).single()
        val bubbles = place(
            notes = listOf(
                noteInk(1, listOf(row0), "上"),
                noteInk(2, listOf(leftInk), "下左"),
                noteInk(3, listOf(rightInk), "下右"),
            ),
            textInk = listOf(row0, row1),
            figures = figures,
            contentBottom = 800f,
            pageBottom = 800f,
        )
        assertEquals(3, bubbles.size)
        val upper = bubbles.single { it.annotationId == 1L }
        assertTrue("上面那行不该退成小图标：$upper", !upper.compact)
        assertEquals("上面那行的位置不该被下面那组挤走", alone.leftPx, upper.leftPx, 0.5f)
        assertTrue(
            // 为了给下面那条让出最小纵向间距，最多在同一块空白里上移不到一行；不能被挤到别的空白。
            "上面那行还在原来那块空白里：alone=${alone.topPx} together=${upper.topPx}",
            upper.topPx <= alone.topPx &&
                alone.topPx - upper.topPx < noteMetrics.lineH,
        )
        assertTrue("上面那行应先于下面那组落位：top=${upper.topPx}", upper.topPx < row1.top + 0.5f)
    }

    @Test
    fun `single line beats a nearer wrapped column`() {
        // 行右边只有一条窄而高的空白，会把这句话折成好几行；行上方 / 下方有宽空白能一行放下。
        // 同一圈里不折行优先：宁可去上下，也不为了「更靠右」先折行。
        // 规则 5 里右上在右下之前，这一页上方有空，所以落点在上方。
        val row = rect(0f, 200f, 200f, 240f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(row), "这条批注不该折行")),
            textInk = listOf(row),
            figures = listOf(
                rect(260f, 0f, 700f, 800f), // 右边只留 200..260 这条窄列
                rect(0f, 400f, 260f, 800f), // 下方空白到 400 为止
            ),
            contentBottom = 400f,
            pageBottom = 400f,
        )
        val b = bubbles.single()
        assertEquals("能一行放下就不该折行", 1, b.maxLines)
        val bottom = b.topPx + b.maxLines * noteLine
        assertTrue(
            "应落在行上方或下方（不进那条窄列），实际 top=${b.topPx} left=${b.leftPx}",
            bottom <= 200f + 0.5f || b.topPx >= 240f - 0.5f,
        )
    }

    /** 新口径（§3.2）：一行只有一条满行时，两条批注先抢行尾右侧那条侧位，抢不到的下到本行下方。 */
    @Test
    fun `rightmost note hugs its own line under distance first`() {
        val row = rect(194f, 0f, 634f, 69f)
        val leftInk = rect(194f, 0f, 404f, 69f)
        val rightInk = rect(542f, 0f, 634f, 69f)
        val bubbles = place(
            notes = listOf(
                noteInk(1, listOf(leftInk), "用 val 声明"),
                noteInk(2, listOf(rightInk), "只读的还能叫变量么？"),
            ),
            textInk = listOf(row),
            contentLeft = 125f,
            contentRight = 1715f,
            pageRight = 1840f,
            contentBottom = 2400f,
            pageBottom = 2400f,
        )
        val rightNote = bubbles.single { it.annotationId == 2L }
        val leftNote = bubbles.single { it.annotationId == 1L }
        assertTrue("右边那条先进行尾右侧的侧位：left=${rightNote.leftPx}", rightNote.leftPx >= row.right)
        assertTrue("左边那条贴在本行下方：top=${leftNote.topPx}", leftNote.topPx < 69f + 2 * noteLine)
        assertTrue(
            "两条都贴在本行这一带：${bubbles.map { it.topPx }}",
            bubbles.all { it.topPx >= 0f - 0.5f && it.topPx <= 69f + 2 * noteLine },
        )
        assertTrue("两条都要整句读完", bubbles.none { it.compact })
        assertTrue(
            "两条不能重叠：${boxOf(leftNote)} / ${boxOf(rightNote)}",
            !boxOf(leftNote).overlaps(boxOf(rightNote)),
        )
        assertTrue(
            "两条都不压正文：${bubbles.map { boxOf(it) }}",
            bubbles.none { boxOf(it).overlaps(row) },
        )
    }

    @Test
    fun `all notes fit in a shared blank and keep source order`() {
        // 新口径（§4.1）：同一块空白先尝试把候选都放下；都放得下就按原文位置关系分配，
        // 不再让最长那条先抢最近的一格把其余挤走。
        // 折行惩罚（2026-12-22 用户定口「所有框都罚」）追加：长批注折行多时会被抬档、
        // 让位给行数少的紧凑位置（即使横向更远）——原文顺序只对不折行的短批注严格成立。
        val above = rect(0f, 110f, 600f, 150f)
        val row = rect(0f, 170f, 600f, 210f)
        fun ink(id: Long, left: Float, right: Float, text: String) =
            noteInk(id, listOf(rect(left, 170f, right, 210f)), text)
        val bubbles = place(
            notes = listOf(
                ink(1, 60f, 110f, "函数就是功能呀！老外的词汇太贫乏了"),
                ink(2, 200f, 270f, "用几章来"),
                ink(3, 380f, 430f, "就是具体"),
                ink(4, 450f, 510f, "怎么讨论呢？讨论什么呢？以什么形式讨论呢？开个party可好？再长一点会怎样？折行呢？"),
            ),
            textInk = listOf(above, row),
            contentBottom = 600f,
            pageRight = 600f,
            pageBottom = 600f,
        )
        assertEquals(4, bubbles.size)
        assertTrue("四条都要能整句读完：$bubbles", bubbles.none { it.compact })
        assertTrue(
            "四条都还在本行下方这一带：${bubbles.map { it.topPx }}",
            bubbles.all { it.topPx >= row.bottom - 0.5f },
        )
        val byId = bubbles.sortedBy { it.annotationId }
        // note 4（最长）本会折 6 行压在自身墨迹下方；折行惩罚把它抬到左侧宽框折 2 行——
        // 它不再守原文横向顺序（被挪去行数少的紧凑位），故顺序只对前三条短批注断言。
        assertTrue(
            "不折行的三条按原文从左到右排：${byId.take(3).map { "${it.annotationId}@${it.leftPx}" }}",
            byId.take(3).zipWithNext().all { (a, b) -> a.leftPx <= b.leftPx + 0.5f },
        )
        for (i in bubbles.indices) {
            for (j in i + 1 until bubbles.size) {
                assertTrue(
                    "四条不能重叠：${boxOf(bubbles[i])} / ${boxOf(bubbles[j])}",
                    !boxOf(bubbles[i]).overlaps(boxOf(bubbles[j])),
                )
            }
        }
    }

    @Test
    fun `figure is an obstacle too`() {
        // 插图、背景图都算图形：铺满其他空白时，旁注退成小图标，不压图。
        val anchor = rect(0f, 0f, 200f, 40f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor))),
            textInk = listOf(anchor),
            figures = listOf(rect(200f, 0f, 600f, 800f), rect(0f, 41f, 200f, 800f)),
            pageRight = 600f,
        )
        val b = bubbles.single()
        assertTrue("图形占满时应退成小图标，实际=$b", b.compact)
    }

    @Test
    fun `block color is blank but its border is not`() {
        // 纯底色 / 内边距 / 页边距算空白；边框线与背景图、插图一起当障碍。
        val plain = PageBackground(left = 0, yTop = 0, yBottom = 100, right = 600, argb = 0x22FF0000)
        val plainObstacles = noteObstacles(
            textInk = emptyList(), pageImages = null, pageBackgrounds = listOf(plain),
            shift = 0, contentLeft = 0f,
        )
        assertTrue("块底色不该挡旁注", plainObstacles.all.isEmpty())

        val bordered = plain.copy(border = true)
        val borderedObstacles = noteObstacles(
            textInk = emptyList(), pageImages = null, pageBackgrounds = listOf(bordered),
            shift = 0, contentLeft = 0f,
        )
        assertEquals(1, borderedObstacles.strokes.size)

        val backdrop = plain.copy(bgSrc = "paper.png", bgChapterHref = "ch1.xhtml")
        val backdropObstacles = noteObstacles(
            textInk = emptyList(), pageImages = null, pageBackgrounds = listOf(backdrop),
            shift = 0, contentLeft = 0f,
        )
        assertEquals(1, backdropObstacles.figures.size)
    }

    @Test
    fun `image geometry lands on the page`() {
        val image = PageImage(
            src = "a.png", chapterHref = "ch1.xhtml",
            xLeft = 10, yTop = 120, yBottom = 220, widthPx = 100, heightPx = 100,
        )
        val obstacles = noteObstacles(
            textInk = emptyList(), pageImages = listOf(image), pageBackgrounds = null,
            shift = 100, contentLeft = 20f,
        )
        val figure = obstacles.figures.single()
        assertEquals(30f, figure.left, 0.01f)
        assertEquals(20f, figure.top, 0.01f)
        assertEquals(130f, figure.right, 0.01f)
        assertEquals(120f, figure.bottom, 0.01f)
    }

    @Test
    fun `bubble keeps the annotation color`() {
        val anchor = rect(0f, 0f, 200f, 40f)
        val argb = 0xFF123456.toInt()
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor), argb = argb)),
            textInk = listOf(anchor),
        )
        assertEquals(argb, bubbles.single().argb)
    }

    @Test
    fun `shifted ink lands on the page`() {
        // 章内 Y 平移由调用方完成：传进来已经是页坐标，旁注就按它放（不再自己减 shift）。
        val anchor = rect(20f, 0f, 220f, 40f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor))),
            textInk = listOf(anchor),
        )
        // 传进来已经是页坐标：框贴在锚点那一行旁边（这条只验坐标没被二次平移）。
        assertTrue(bubbles.single().topPx in 0f..60f)
    }

    @Test
    fun `dense page still shows the note in the side margin`() {
        // 复现用户报的「有时不显示」：整页排满、行与行之间没有空隙时，
        // 旁注仍应出现在左右页边距里，而不是整条消失。
        // §3.5（2026-12-17 定口）：整条批注在**一个矩形框**内折行；单区放不下时逐个串
        // 连续空白区向外扩展，但**顶满版心的行切断连续性**——整页排满时页边距列被一行行
        // 隔开、只剩页边距可扩展，就不扩：放得下的短批注仍落在页边距里整句显示，
        // 放不下的长批注退小图标——但照样显示，不算整条消失。
        val lines = (0 until 20).map { i ->
            rect(0f, i * 40f, 600f, i * 40f + 40f)
        }
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(lines[7]), text = "为何不显示？")),
            textInk = lines,
            contentBottom = 800f,
        )
        val b = bubbles.single()
        val box = rect(
            b.leftPx,
            b.topPx,
            b.leftPx + b.widthPx,
            b.topPx + b.maxLines * b.fontPx * NOTE_BUBBLE_LINE_RATIO,
        )
        assertTrue("应落在右侧页边距，实际 left=${b.leftPx}", b.leftPx >= 600f - 0.5f)
        assertTrue("旁注不该压正文", lines.none { it.overlaps(box) })
        val fit = noteTextFit(b.text, noteTextWidth(b), b.fontPx, b.maxLines)
        assertTrue("页边距里应整句显示，实际 maxLines=${b.maxLines}", fit.complete)

        // 同一条长批注：任何单区都放不下（页边距一列只有两行高）→ 退小图标，仍显示。
        val longBubbles = place(
            notes = listOf(noteInk(2, listOf(lines[7]), text = "为什么有时显示，有时不显示？")),
            textInk = lines,
            contentBottom = 800f,
        )
        assertTrue("长批注应退小图标：${longBubbles.single()}", longBubbles.single().compact)
    }

    @Test
    fun `margin notes keep anchor order when anchors are five pixels apart`() {
        // 两个锚点只隔 5px、且所在行排满：页边距里的框按锚点顺序排开，互不重叠。
        val textInk = ArrayList<Rect>()
        var y = 0f
        while (y < 800f) textInk += rect(0f, y, 600f, min(y + 40f, 800f)).also { y += 40f }
        // 把中间两行换成相隔 5px 的短句行（仍排满整宽，视线到页边距不被挡）。
        val first = rect(0f, 600f, 600f, 640f)
        val second = rect(0f, 645f, 600f, 685f)
        textInk.removeAll { it.top >= 600f && it.bottom <= 690f }
        textInk += first
        textInk += second
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(first), "第一条"), noteInk(2, listOf(second), "第二条")),
            textInk = textInk,
            contentBottom = 800f,
        )
        assertEquals(2, bubbles.size)
        val boxes = bubbles.map { b ->
            rect(
                b.leftPx,
                b.topPx,
                b.leftPx + b.widthPx,
                b.topPx + b.maxLines * b.fontPx * NOTE_BUBBLE_LINE_RATIO,
            )
        }
        assertTrue("两条页边距旁注不该重叠", !boxes[0].overlaps(boxes[1]))
        assertTrue("上面的锚点应排在上面", bubbles[0].topPx <= bubbles[1].topPx)
        for (b in bubbles) {
            assertTrue("应落在右侧页边距，实际 left=${b.leftPx}", b.leftPx >= 600f - 0.5f)
            val fit = noteTextFit(b.text, noteTextWidth(b), b.fontPx, b.maxLines)
            assertTrue("锚点很近时也要整句显示：${b.text}", fit.complete)
        }
    }

    @Test
    fun `placement does not mutate its inputs`() {
        // 纯函数只读输入：锚点墨迹、障碍列表都不该被旁注布点改写。
        val anchor = rect(0f, 0f, 200f, 40f)
        val inkRects = listOf(anchor)
        val note = noteInk(1, inkRects, "想法")
        val textInk = listOf(anchor, rect(0f, 80f, 600f, 120f))
        val inkCopy = inkRects.toList()
        val textCopy = textInk.toList()
        place(notes = listOf(note), textInk = textInk)
        assertEquals(inkCopy, note.rects)
        assertEquals(textCopy, textInk)
    }

    @Test
    fun `blank note is not a bubble`() {
        // 空批注不占页面：没写字就没有要显示的小字。
        val anchor = rect(0f, 0f, 200f, 40f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor), text = "   ")),
            textInk = listOf(anchor),
        )
        assertTrue(bubbles.isEmpty())
    }

    @Test
    fun `right side note with no walkable corridor falls back to a straight leader`() {
        // 2026-12-25 用户定口：左右侧批注（行首 / 行末除外）只允许竖横竖；旧⑤的
        // 「横竖横是标准画法」作废。本几何没有 lineBoxes——行间走廊只剩贴着框边的
        // 影子档（≤2px，10-31 / 12-18 定口不走），竖横竖立不住 → 枚举放开横出 / 横进
        // 兜底（箭头必画）：一条直线从框边横到字边。
        val bubble = rect(300f, 0f, 400f, 40f)
        val ink = rect(0f, 0f, 100f, 40f)
        val arrow = routeNoteArrow(bubble, listOf(ink))
        assertTrue("应画得出箭头", arrow != null)
        assertTrue("兜底应是直线：$arrow", arrow is NoteArrow.Straight)
        val pts = arrowPoints(arrow!!)
        assertEquals("直线两个点：$pts", 2, pts.size)
        assertEquals("起点落在框的左边：$pts", bubble.left, pts[0].x, 0.01f)
        assertEquals("终点落在字的右边：$pts", ink.right, pts[1].x, 0.01f)
        assertTrue("终点在字竖带内：$pts", pts[1].y in ink.top..ink.bottom)
    }

    @Test
    fun `right side note slips over the word with a tail-dropped leader`() {
        // 正右方向被行间那个字挡住时：横段走那个字**上方的缝**（2026-12-25 统一末折规则：
        // 省略末折、横箭头停字右缘外 2px；旧⑤的「从框边直接横出去」作废）。
        val bubble = rect(300f, 0f, 400f, 40f)
        val ink = rect(0f, 0f, 100f, 40f)
        val blocker = rect(150f, 10f, 250f, 60f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(ink),
            glyphs = listOf(blocker),
            lineH = 20f,
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("竖 stub + 横段：$pts", 3, pts.size)
        assertTrue("首段竖着出框：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertTrue("整条线走那个字上方的缝里：$pts", pts.all { it.y <= blocker.top - 0.5f })
        assertEquals("箭头停在字右缘外 2px：$pts", ink.right + 2f, pts[2].x, 0.01f)
    }

    @Test
    fun `left side note with no walkable corridor falls back to a straight leader`() {
        // 与正右对称（2026-12-25 统一末折规则）：没有行间走廊可走时，枚举兜底画一条直线。
        val bubble = rect(0f, 0f, 100f, 40f)
        val ink = rect(300f, 0f, 400f, 40f)
        val arrow = routeNoteArrow(bubble, listOf(ink))
        assertTrue("应画得出箭头", arrow != null)
        assertTrue("兜底应是直线：$arrow", arrow is NoteArrow.Straight)
        val pts = arrowPoints(arrow!!)
        assertEquals("直线两个点：$pts", 2, pts.size)
        assertEquals("起点落在框的右边：$pts", bubble.right, pts[0].x, 0.01f)
        assertEquals("终点落在字的左边：$pts", ink.left, pts[1].x, 0.01f)
        assertTrue("终点在字竖带内：$pts", pts[1].y in ink.top..ink.bottom)
    }

    @Test
    fun `left side note slips over the word with a tail-dropped leader`() {
        // 与上一条对称（2026-12-25 统一末折规则）：正左被字挡住时，横段从字上方跨过去。
        val bubble = rect(0f, 0f, 100f, 40f)
        val ink = rect(300f, 0f, 400f, 40f)
        val blocker = rect(150f, 10f, 250f, 60f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(ink),
            glyphs = listOf(blocker),
            lineH = 20f,
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("竖 stub + 横段：$pts", 3, pts.size)
        assertTrue("首段竖着出框：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertTrue("整条线走那个字上方的缝里：$pts", pts.all { it.y <= blocker.top - 0.5f })
        assertEquals("箭头停在字左缘外 2px：$pts", ink.left - 2f, pts[2].x, 0.01f)
    }

    @Test
    fun `right side note whose selection stops short of the line edge drops the tail`() {
        // 真机 ch373 行 17「原样。」（id=10）：选区不贴行末字（后面跟着 [10] 上标标记）、
        // 框在同一行右侧、行距紧。2026-12-25 统一末折规则：竖横竖的末折画不下时省略末折，
        // 横段从框顶竖 stub 出、走标记上方的缝，横箭头停选区右缘外 2px（旧⑤的「从框左边
        // 直接横出去」作废；也不再收成垂到行下方的弧）。
        val bubble = rect(739.6f, 871.8f, 862.4f, 906.9f)
        val sel = rect(607f, 864f, 691f, 906f)
        val marker = rect(691f, 864f, 723f, 889f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(sel),
            glyphs = listOf(sel, marker),
            // 真机行盒 861–914：行高 53。末折竖腿画不下 shortTail=13.25——省略末折的触发条件。
            lineH = 53f,
            side = NoteSide.RIGHT,
            lineBoxes = listOf(rect(75f, 864f, 725f, 906f), rect(75f, 906f, 725f, 948f)),
            bubbleSolid = false,
            noteLines = 1,
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("竖 stub + 横段：$pts", 3, pts.size)
        assertTrue("首段竖着出框：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertTrue("起点落在框顶：$pts", abs(pts[0].y - bubble.top) < 0.6f)
        assertEquals("末段是横的：$pts", pts[1].y, pts[2].y, 0.01f)
        assertEquals("箭头停在选区右缘外 2px：$pts", 693f, pts[2].x, 0.6f)
        assertTrue("箭头不垂到行下方：$pts", pts.all { it.y <= 906.5f })
    }

    @Test
    fun `side note pointing at the line-head character draws a straight horizontal leader`() {
        // 2026-12-12 用户定口（快路径③）：批注在行左侧、选区含该行**最左字**时直接画横线，
        // 不再做竖横竖 / 走廊计算；新定口优先于同日上午的竖横竖锁。护栏：落点在目标字
        // 墨迹竖带内（「变化呢？」否掉的「横线停在字顶上方」几何不会由此产生）。
        // 与 `a multi line note on the left exits through the interline corridor` 同一世界，
        // 差别只在选区左边没有正文——目标字就是行首字。
        val ink = listOf(
            rect(311.5f, 1299.5f, 354.5f, 1343.5f),
            rect(356.5f, 1300.5f, 401.5f, 1343.5f),
        )
        val above = listOf(rect(150f, 1240f, 192f, 1284f))
        val below = listOf(rect(150f, 1368.5f, 192f, 1412f))
        val arrow = routeNoteArrow(
            bubble = rect(21.3f, 1314.7f, 190.9f, 1432.0f),
            inkRects = ink,
            glyphs = ink + above + below,
            lineH = 58.65f,
            noteLines = 2,
            side = NoteSide.LEFT,
            lineBoxes = listOf(
                rect(0f, 1216f, 1920f, 1285f),
                rect(0f, 1285f, 1920f, 1354f),
                rect(0f, 1354f, 1920f, 1423f),
            ),
            targetInk = ink,
            cornerInk = listOf(rect(309.5f, 1285f, 401.5f, 1354f)),
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("一条横线就到：$pts", 2, pts.size)
        assertEquals("起点在框的右边：$pts", 190.9f, pts[0].x, 0.5f)
        // 落点停在**看得见的那条边**（高亮底色铺到整字格 309.5，字墨迹从 311.5 起）：
        // 与布点的留白同一把尺子，箭头不压到字上（2026-12-13 「原样。」）。
        assertEquals("终点停在行首字带边的左边：$pts", 309.5f, pts[1].x, 0.5f)
        assertEquals("横线水平：$pts", pts[0].y, pts[1].y, 0.01f)
        assertTrue(
            "落点在目标字墨迹竖带内：$pts",
            pts[0].y in ink[0].top..ink[0].bottom,
        )
    }

    @Test
    fun `side note pointing at the line-tail character draws a straight horizontal leader`() {
        // ③ 的右镜像：批注在行右侧、选区含该行**最右字**（整页字形作证目标字外面没有正文）
        // → 横线从框的左边直达字的侧边，不做竖横竖。
        val glyph = rect(200f, 140f, 240f, 180f)
        val bubble = rect(320f, 140f, 420f, 180f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(glyph),
            glyphs = listOf(glyph),
            side = NoteSide.RIGHT,
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("一条横线就到：$pts", 2, pts.size)
        assertEquals("起点在框的左边：$pts", bubble.left, pts[0].x, 0.01f)
        assertEquals("终点停在行末字的右边：$pts", glyph.right, pts[1].x, 0.01f)
        assertEquals("横线水平：$pts", pts[0].y, pts[1].y, 0.01f)
        assertTrue(
            "落点在目标字墨迹竖带内：$pts",
            pts[0].y in glyph.top..glyph.bottom,
        )
    }

    @Test
    fun `note above its text drops a vertical line from the bottom edge`() {
        val bubble = rect(0f, 0f, 100f, 40f)
        val ink = rect(0f, 100f, 100f, 140f)
        val straight = routeNoteArrow(bubble, listOf(ink)) as NoteArrow.Straight
        assertEquals(Offset(50f, 40f), straight.start)
        assertEquals(Offset(50f, 100f), straight.end)
    }

    @Test
    fun `note above the anchor enters vertically even when its blank row is to the right`() {
        // 真机「弹簧」：框落在上一行末的右侧空白里（布点 side=RIGHT），要指的原文在下面两行、
        // 横向还重叠——引线必须竖着扎进原文上边，不能横着从字边扎进去。
        val ink = rect(0f, 120f, 100f, 160f)
        // 中间那一行正文在上方留了一道字缝，竖线从缝里落下去。
        val above = listOf(rect(0f, 60f, 45f, 100f), rect(55f, 60f, 400f, 100f))
        val bubble = rect(0f, 0f, 300f, 40f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(ink),
            glyphs = above,
            lineH = 40f,
            side = NoteSide.RIGHT,
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("末端落在原文上边", ink.top, pts.last().y, 0.01f)
        assertTrue("末端必须是竖线：$pts", abs(pts[pts.size - 2].x - pts.last().x) < 0.01f)
        assertTrue("落点要落在原文的横向范围里：$pts", pts.last().x in ink.left..ink.right)
    }

    @Test
    fun `note above a word drops straight through the hairline gap of the line in between`() {
        // 真机「弹簧」（2026-12-07）：框落在原文上方第二行的行尾空白里，中间隔着整整一行
        // 正文（1080..1124）。那一行只有 1.5px 的字缝正对着原文——旧实现「贴字边 ±2px」在
        // 这么窄的缝里一步跨进隔壁字，缝一个候选也没有，引线只好从 140px 外那条宽缝绕下来
        // 再横着折回，箭头横着戳在字边上（读者两次要求「直接往下画直线」「末端要垂直」）。
        val target = rect(579.4f, 1148.5f, 668.9f, 1192.5f)
        val middle = listOf(
            rect(533.3f, 1080.5f, 577.3f, 1124.5f),
            rect(582.8f, 1080.5f, 622.8f, 1123.5f),
            rect(624.2f, 1081.5f, 668.2f, 1123.5f),
            rect(669.7f, 1080.5f, 714.7f, 1123.5f),
            rect(761.6f, 1080.5f, 804.6f, 1124.5f),
            rect(813.1f, 1113.5f, 822.1f, 1129.5f),
            rect(852.6f, 1081.5f, 895.6f, 1123.5f),
        )
        val bubble = rect(591.5f, 1016.4f, 1340.4f, 1075.0f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(target),
            glyphs = middle,
            lineH = 58.65f,
            side = NoteSide.ABOVE,
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("一条竖线直落，不该绕回：$pts", 2, pts.size)
        assertTrue("从中间那行正对原文的字缝里下去：$pts", pts.last().x in 622.9f..624.1f)
        assertEquals("箭头停在原文上边", target.top, pts.last().y, 0.01f)
    }

    @Test
    fun `note above the line start does not squeeze through the gap beside the punctuation`() {
        // 真机「尝试」（2026-12-09）：选区贴在行首，中间那一行的「么」与「，」之间只有 2px
        // 字缝，缝的中点离选区左缘才 4.5px——旧实现把它当正常入口，竖线正好落在高亮框的
        // 左边框上，读者看成「这条批注指着那个框」。0.5em 收角之后应该改走「，」与「对」
        // 之间那条缝（在收角区间里），箭头落进「尝」字。
        val ink = listOf(
            rect(311.5f, 1299.5f, 354.5f, 1343.5f),
            rect(356.5f, 1300.5f, 401.5f, 1343.5f),
        )
        val box = rect(0f, 1285f, 1920f, 1354f)
        val selection = rect(309.5f, 1285f, 401.5f, 1354f)
        val middle = listOf(
            rect(150f, 1240f, 230f, 1284f),
            rect(232f, 1240f, 313f, 1284f),
            rect(315f, 1266f, 336f, 1284f),
            rect(347f, 1240f, 411f, 1284f),
            rect(413f, 1240f, 495f, 1284f),
        )
        val arrow = routeNoteArrow(
            bubble = rect(228.5f, 1166.4f, 511.3f, 1225f),
            inkRects = ink,
            glyphs = middle,
            lineH = 43f,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(box),
            targetInk = ink,
            cornerInk = listOf(selection),
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("一条竖线直落：$pts", 2, pts.size)
        assertEquals("箭头停在行盒上边", box.top, pts.last().y, 0.01f)
        // 0.5em = 半个字高（22px）：落点得在选区左缘 22px 之外，不能贴着高亮框的左边框。
        assertTrue(
            "落点要收进 0.5em：pts=$pts，选区左缘=${selection.left}",
            pts.last().x >= selection.left + 22f - 0.5f,
        )
        assertTrue("还得落在字身上：$pts", pts.last().x in ink[0].left..ink[1].right)
    }

    /**
     * 真机 2026-12-11「尝试」：多行批注落在行首左边的页边距里，左侧出线取的是最近一行的
     * 中线（1344），可那条高度正好在高亮带里，横段走不过去——旧实现先横 26px、向下折 12px
     * 绕到行间走廊（1356）、再横回来、最后只剩 2px 竖着扎进去，读者看到「先平着走、
     * 忽然掉下去又爬回来」。
     *
     * 行间墨迹中线本来就是一条合法的侧边出线高度：从框右边平着出去，再竖着落到高亮带
     * 下边，只折一次。
     */
    @Test
    fun `a multi line note on the left exits through the interline corridor`() {
        val ink = listOf(
            rect(311.5f, 1299.5f, 354.5f, 1343.5f),
            rect(356.5f, 1300.5f, 401.5f, 1343.5f),
        )
        // 上一行墨迹下缘 1284、下一行墨迹上缘 1368.5：两条行间中线分别是 1291.75 / 1356。
        val above = listOf(rect(150f, 1240f, 192f, 1284f))
        val below = listOf(rect(150f, 1368.5f, 192f, 1412f))
        // 选区左边、同一行还有正文（267.5..311.5）：目标字不是行首字，③ 的行线豁免
        // （2026-12-12 定口：行首 / 行末字才直接横线）不适用，走廊出口照旧要算。
        val preceding = listOf(rect(267.5f, 1299.5f, 311.5f, 1343.5f))
        val boxes = listOf(
            rect(0f, 1216f, 1920f, 1285f),
            rect(0f, 1285f, 1920f, 1354f),
            rect(0f, 1354f, 1920f, 1423f),
        )
        val arrow = routeNoteArrow(
            bubble = rect(21.3f, 1314.7f, 190.9f, 1432.0f),
            inkRects = ink,
            glyphs = ink + above + below + preceding,
            lineH = 58.65f,
            noteLines = 2,
            side = NoteSide.LEFT,
            lineBoxes = boxes,
            targetInk = ink,
            cornerInk = listOf(rect(309.5f, 1285f, 401.5f, 1354f)),
        )
        val pts = arrowPoints(arrow!!)
        // 2026-12-22 用户定口：折行侧批注直接从框边横着出、横线走在行间墨迹中点上，
        // 箭头停在原文朝框那一侧的竖直边线上。这里看得见的那条边是 309.5（字墨迹从 311.5 起），
        // 与布点的留白同一把尺子；不再绕成「框底 → 行间 → 扎回原文底边」的竖横竖。
        assertEquals("一条横线就到：$pts", 2, pts.size)
        assertTrue("出口在框右边：$pts", abs(pts[0].x - 190.9f) <= 0.5f)
        assertTrue("出口高度走行间走廊（≈1356），不从 1344 掉下去：$pts", pts[0].y >= 1354f)
        // 整条线都贴在走廊上：旧实现先停在 1344，再向下折 12px 才回到走廊。
        assertTrue("横段不能先停在 1344：$pts", pts.all { it.y >= 1353.9f })
        assertTrue("横段沿 x 直走：$pts", abs(pts.last().x - 309.5f) <= 0.5f)
    }

    /**
     * 真机 2026-12-22「加个批注看看」（id=2，ch373 第 17 章）：两行扩展框沉在被标注行下方
     * （框 320.5–367.7，原文那一行 310–345），旧的竖横竖只能从框底下去、绕到下一行下面、
     * 再竖着扎回原文底边（真机日志：`Rounded (67,367),(67,382),(154,382),(154,345)`）。
     *
     * 2026-12-22 用户定口：折行侧批注改从框朝原文那一侧的边**直接横着出**，横线走在
     * **行间墨迹中点**上，箭头停在原文朝框那一侧的竖直边线上（够不到时停在其延长线上）。
     * 出线点跟着横线走，不钉在 0.5em 处。
     *
     * 行盒取真机日志的行几何；逐字墨迹按行盒上下各让 7px 摆（真机日志只给行盒与逐行墨迹
     * 左右缘，逐字上下缘日志里没有），这样两条行间中点是算得出来的定值。
     */
    @Test
    fun `a wrapped side note draws a horizontal leader on the interline ink midpoint`() {
        val lineH = 35f
        val boxes = listOf(
            rect(96f, 275f, 579f, 310f),
            rect(96f, 310f, 308.8f, 345f),
            rect(96f, 345f, 880f, 380f),
            rect(50f, 380f, 880f, 415f),
        )
        // 被标注的那两个字 + 同一行它左边的正文（目标字不是行首字，③ 的行线豁免不适用）。
        val selection = rect(142f, 317f, 193.8f, 338f)
        val preceding = rect(96f, 317f, 142f, 338f)
        // 上一行墨迹下缘 303、下一行墨迹上缘 352：两条行间中点分别是 310 / 345。
        val above = rect(96f, 282f, 568f, 303f)
        val below = rect(96f, 352f, 880f, 373f)
        val arrow = routeNoteArrow(
            bubble = rect(8.6f, 320.5f, 78.9f, 367.7f),
            inkRects = listOf(selection),
            glyphs = listOf(selection, preceding, above, below),
            lineH = lineH,
            noteLines = 2,
            side = NoteSide.LEFT,
            lineBoxes = boxes,
            targetInk = listOf(selection),
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("一条横线就到：$pts", 2, pts.size)
        assertTrue("从框右边出去，不从框底下去：$pts", abs(pts[0].x - 78.9f) <= 0.5f)
        // 出线点跟着横线走：被标注行与下一行之间那条缝的中点 345，落在框的跨度里。
        assertTrue("横线走在行间墨迹中点 345：$pts", abs(pts[0].y - 345f) <= 0.5f)
        assertTrue("整条线都在这条缝上：$pts", pts.all { abs(it.y - 345f) <= 0.5f })
        assertTrue("箭头停在原文左侧那条竖边线上：$pts", abs(pts.last().x - 142f) <= 0.5f)
        assertTrue("不再绕到下一行下面（旧画法要到 382）：$pts", pts.all { it.y < 380f })
    }

    /**
     * 真机 2026-12-11「拉动弹簧」：高亮带铺满整行行盒（1768..1836），批注的字墨迹却停在
     * 1782 附近——正好压进带子里 10px，引线也因此画不出来。高亮带必须和文字一样当障碍。
     */
    @Test
    fun `a note never sits on a painted highlight band`() {
        val band = rect(686f, 1768f, 1340f, 1836f)
        val above = NoteTextLine(
            rect = rect(217.5f, 1699f, 1715f, 1768f),
            blockId = 0,
            index = 21,
            inkTop = 1713.5f,
            inkBottom = 1758.5f,
            inkLeft = 218.5f,
            inkRight = 462.5f,
        )
        val anchor = NoteTextLine(
            rect = rect(217.5f, 1768f, 1715f, 1837f),
            blockId = 0,
            index = 22,
            inkTop = 1782.5f,
            inkBottom = 1832.5f,
            inkLeft = 218.5f,
            inkRight = 1715f,
        )
        val textInk = listOf(
            rect(218.5f, 1713.5f, 462.5f, 1758.5f),
            rect(218.5f, 1782.5f, 1715f, 1827.5f),
        )
        val glyphInk = listOf(rect(686.7f, 1782.5f, 1340.4f, 1827.5f))
        val bubbles = noteBubblePlacements(
            noteInk = listOf(NoteInk(328, "这是排比句吧？", 0, listOf(band), arrowRects = glyphInk)),
            obstacles = NoteObstacles(
                textInk = textInk,
                textLines = listOf(above, anchor),
                arrowInk = glyphInk,
            ),
            contentLeft = 217.5f,
            contentRight = 1715f,
            contentBottom = 2675f,
            pageRight = 1840f,
            fontPx = 61.4f,
            pageBottom = 2800f,
            noteFramed = false,
            highlightBands = listOf(band),
        )
        val b = bubbles.single()
        assertFalse("批注不该退成图标：$b", b.compact)
        val m = NoteMetrics(NoteStyle.forBody(61.4f), framed = false)
        val inkTop = b.topPx + m.inkTopInset
        val inkBottom = inkTop + m.inkHeight(b.maxLines)
        val inkRect = rect(b.leftPx, inkTop, b.leftPx + b.widthPx, inkBottom)
        assertTrue(
            "批注的字墨迹压在底色里：$inkRect，高亮带 $band，气泡=$b",
            !inkRect.overlaps(band),
        )
    }

    /**
     * 真机 2026-12-11「拉动弹簧」：贴着原文的窄缝（一行只放得下 4 个字）离原文 8.5px，
     * 七字批注只能折两行；正上方那块宽空白离原文 11px，整句一行放得下。
     *
     * 2026-12-13：窄缝整个罩在选区横向范围内（包含关系），按规则 4 不再算「横向错开」——
     * 它左右都没有 1rem 空白可走 L 形引线，只能外推 1rem 改画单根引线（真实距离因此变成
     * 42.48）；右侧伸出选区的宽空白仍可按「横向错开」贴着放（11px），一行位必须先排。
     * 折行现在按半个行高计入名次距离：真实距离不再更近的窄缝更不能靠 2.5px 抢走一行位。
     */
    @Test
    fun `a folded contained slot is pushed one em and loses to a one line overhang slot`() {
        val m = NoteMetrics.forBody(59f)
        val row = NoteTextLine(
            rect = rect(217.5f, 1768f, 1715f, 1837f),
            blockId = 0,
            index = 22,
            inkTop = 1782.5f,
            inkBottom = 1827.5f,
            inkLeft = 217.5f,
            inkRight = 1715f,
        )
        val sentence = rect(217.5f, 1782.5f, 1715f, 1827.5f)
        val note = NoteInk(
            annotationId = 328,
            text = "这是排比句吧？",
            argb = 0,
            rects = listOf(sentence),
        )
        val narrow = rect(372f, 1600f, 591f, 1774f)
        val wide = rect(513f, 1400f, 1818.8f, 1771.5f)
        val list = noteCandidates(
            note = note,
            lines = listOf(row),
            freeRects = listOf(narrow, wide),
            metrics = m,
            contentRight = 1818.8f,
            contentLeft = 217.5f,
        )
        val folded = list.filter { it.freeRect == narrow && it.lines == 2 }
            .minByOrNull { it.distance }
        val single = list.filter { it.freeRect == wide && it.lines == 1 }
            .minByOrNull { it.distance }
        assertTrue("一行位与两行位都要生成：$list", folded != null && single != null)
        assertEquals(
            "含在选区里的窄缝要外推 1rem（左右都没有 L 形走廊，不许贴着字放）",
            m.preferredMargin,
            row.inkTop - folded!!.rect.bottom,
            0.5f,
        )
        assertTrue(
            "外推 1rem 后窄缝不再更近：两行 ${folded.distance} / 一行 ${single!!.distance}",
            folded.distance > single.distance,
        )
        assertTrue(
            "多折一行要按半个行高计入名次：两行 ${folded.rankDistance} / 一行 ${single.rankDistance}" +
                "（真实距离 ${folded.distance} / ${single.distance}）",
            folded.rankDistance - single.rankDistance >=
                folded.distance - single.distance + 0.5f * m.lineH - 0.5f,
        )
        assertTrue(
            "一行位必须排在两行位前面：$list",
            list.indexOf(single) < list.indexOf(folded),
        )
    }

    @Test
    fun `note beside its word drops the tail and points at the selection edge`() {
        // 真机「变化」（2026-12-07）：框落在同一行的右侧、与原文几乎同一水平线。
        // 2026-12-25 统一末折规则：行间走廊紧时省略末折——竖 stub 出框、横段走线盒下方的缝、
        // 横箭头停选区右缘外 2px；不再画「贴着行盒顶横抹、两截竖线只剩几像素」的旧几何，
        // 也不再绕到上一行墨迹中间走完整竖横竖（那条横段更长）。
        val box = rect(125f, 1270f, 1715f, 1338f)
        val ink = rect(1115f, 1284.5f, 1205f, 1328.5f)
        val bubble = rect(1320f, 1270.1f, 1522.8f, 1328.8f)
        // 上一行正文：横穿只能从这两行之间过，按两行**墨迹**取中线 = (1192.5 + 1284.5) / 2 = 1238.5。
        val above = (0 until 34).map { i ->
            rect(180f + i * 45f, 1147.5f, 220f + i * 45f, 1192.5f)
        }
        // 「变化」右边还有「呢？】」这些字：直线横着扎进去会穿字，只能绕行间。
        val after = listOf(
            rect(1209f, 1284.5f, 1253f, 1328.5f),
            rect(1255f, 1284.5f, 1299f, 1328.5f),
        )
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(ink),
            glyphs = above + after,
            lineH = 58.65f,
            side = NoteSide.RIGHT,
            lineBoxes = listOf(box),
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("竖 stub + 横段：$pts", 3, pts.size)
        assertTrue("首段竖着出框：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertTrue("起点落在框底：$pts", abs(pts[0].y - bubble.bottom) < 0.01f)
        assertEquals("末段是横的：$pts", pts[1].y, pts[2].y, 0.01f)
        // 横段走线盒下方的缝（不贴字头、不进行的行盒）。
        assertTrue("横段在线盒下方：$pts", pts[1].y > box.bottom + 0.5f)
        assertEquals("箭头停在选区右缘外 2px：$pts", ink.right + 2f, pts[2].x, 0.5f)
        assertTrue("箭头不扎进选区：$pts", pts[2].x >= ink.right)
    }

    @Test
    fun `interline gap is measured between the ink bands around the run`() {
        // 真机 2026-12-13 15:47（PA2353，0.6.0）：「变化呢？」的橙色批注落在同一行右侧，
        // 引线正上方是红色批注「相邻批注左右留引线空间。」的小字，左端正文「么。」比它低 9px。
        // 2026-12-25 统一末折规则：上方候选被红批注占着（横段穿不过），省略末折走下方那条
        // 真缝——横段量本行字底（1620.5）与下一行字顶（1644）的中线，横箭头停选区右缘外 2px。
        val rows = listOf(
            rect(217f, 1354f, 1715f, 1423f),
            rect(217f, 1423f, 1715f, 1492f),
            rect(217f, 1492f, 1715f, 1561f),
            rect(217f, 1561f, 1715f, 1630f),
            rect(217f, 1630f, 1715f, 1699f),
        )
        fun grid(y0: Float, y1: Float, x0: Float, x1: Float) = buildList {
            var x = x0
            while (x < x1) {
                add(rect(x, y0, min(x + 46f, x1), y1))
                x += 46f
            }
        }
        // 上一行（「…那么。」）只到 x=1090：横段正上方那一小段里只有邻批注的字。
        val glyphs = grid(1368f, 1413f, 217f, 1715f) +
            grid(1436.5f, 1482.5f, 217f, 1340f) +
            grid(1506.5f, 1551.5f, 217f, 1090f) +
            grid(1575.5f, 1620.5f, 217f, 1345f) +
            grid(1644f, 1689f, 217f, 1715f)
        val ink = (0..3).map { i ->
            rect(1137.5f + i * 40.25f, 1575.5f, 1137.5f + (i + 1) * 40.25f, 1620.5f)
        }
        val redBubble = rect(1090f, 1496f, 1587f, 1551.2f)
        // 透明批注框（无底色、无边框）：看得见的是字墨迹，上下各收掉半截行距。
        val redInk = NoteMetrics(NoteStyle.forBody(56f), framed = false).solidRect(redBubble, 1)
        val wavy = rect(1137.5f, 1625f, 1298.5f, 1640f)
        val arrow = routeNoteArrow(
            bubble = rect(1371.5f, 1567.9f, 1560.5f, 1623.1f),
            inkRects = ink,
            glyphs = glyphs,
            otherBubbles = listOf(redBubble),
            otherInk = listOf(redInk),
            lineH = 55.2f,
            side = NoteSide.RIGHT,
            lineBoxes = rows,
            targetInk = ink,
            rowBoxEntry = true,
            underlineBands = listOf(wavy),
            pageLines = listOf(wavy),
            cornerInk = listOf(rect(1137.5f, 1561f, 1321.5f, 1630f)),
            noteLines = 1,
            bubbleSolid = false,
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("竖 stub + 横段：$pts", 3, pts.size)
        assertTrue("首段竖着出框：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertTrue("起点落在框底：$pts", abs(pts[0].y - 1623.1f) < 0.01f)
        assertEquals("末段是横的：$pts", pts[1].y, pts[2].y, 0.01f)
        val y = pts[1].y
        val inkBottom = ink.maxOf { it.bottom }
        assertEquals(
            "横段走本行字底与下一行字顶的中线：$pts",
            (inkBottom + 1644f) * 0.5f,
            y,
            0.6f,
        )
        assertTrue("横段仍在两行之间：$pts", y > inkBottom && y < 1644f)
        assertEquals("箭头停在选区右缘外 2px：$pts", 1323.5f, pts[2].x, 0.5f)
    }

    @Test
    fun `same row note threads the visible gap under its own row`() {
        // 真机 2026-12-13 22:41（PA2353，0.6.0）：313 的框比 15:47 那张低约 13px，框底探进
        // 目标行。2026-12-25 统一末折规则：省略末折、横段走框底往下的真缝（本行字底 1620.5
        // ↔ 下一行字顶 1644 的中线），横箭头停选区右缘外 2px；不再绕到红字上方走完整竖横竖。
        val rows = listOf(
            rect(217f, 1354f, 1715f, 1423f),
            rect(217f, 1423f, 1715f, 1492f),
            rect(217f, 1492f, 1715f, 1561f),
            rect(217f, 1561f, 1715f, 1630f),
            rect(217f, 1630f, 1715f, 1699f),
        )
        fun grid(y0: Float, y1: Float, x0: Float, x1: Float) = buildList {
            var x = x0
            while (x < x1) {
                add(rect(x, y0, min(x + 46f, x1), y1))
                x += 46f
            }
        }
        val glyphs = grid(1368f, 1413f, 217f, 1715f) +
            grid(1436.5f, 1482.5f, 217f, 1340f) +
            grid(1506.5f, 1551.5f, 217f, 1090f) +
            grid(1575.5f, 1620.5f, 217f, 1345f) +
            grid(1644f, 1689f, 217f, 1715f)
        val ink = (0..3).map { i ->
            rect(1137.5f + i * 40.25f, 1575.5f, 1137.5f + (i + 1) * 40.25f, 1620.5f)
        }
        val redBubble = rect(1090f, 1509f, 1587f, 1567f)
        val redInk = NoteMetrics(NoteStyle.forBody(56f), framed = false).solidRect(redBubble, 1)
        val wavy = rect(1137.5f, 1625f, 1298.5f, 1640f)
        val bubble = rect(1371.5f, 1567.9f, 1560.5f, 1623.1f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = ink,
            glyphs = glyphs,
            otherBubbles = listOf(redBubble),
            otherInk = listOf(redInk),
            lineH = 55.2f,
            side = NoteSide.RIGHT,
            lineBoxes = rows,
            targetInk = ink,
            rowBoxEntry = true,
            underlineBands = listOf(wavy),
            pageLines = listOf(wavy),
            cornerInk = listOf(rect(1137.5f, 1561f, 1321.5f, 1630f)),
            noteLines = 1,
            bubbleSolid = false,
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("竖 stub + 横段：$pts", 3, pts.size)
        assertTrue("首段竖着出框：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertTrue("起点落在框底：$pts", abs(pts[0].y - bubble.bottom) < 0.01f)
        assertEquals("末段是横的：$pts", pts[1].y, pts[2].y, 0.01f)
        val y = pts[1].y
        val inkBottom = ink.maxOf { it.bottom }
        assertTrue(
            "横段走框底往下的真缝（字底与下一行字顶之间）：$pts",
            y > inkBottom && y < 1644f,
        )
        assertEquals("箭头停在选区右缘外 2px：$pts", 1323.5f, pts[2].x, 0.5f)
    }

    @Test
    fun `note below its text rises from the top edge`() {
        val bubble = rect(0f, 200f, 100f, 240f)
        val ink = rect(0f, 100f, 100f, 140f)
        val straight = routeNoteArrow(bubble, listOf(ink)) as NoteArrow.Straight
        assertEquals(Offset(50f, 200f), straight.start)
        assertEquals(Offset(50f, 140f), straight.end)
    }

    @Test
    fun `narrow overlap still routes orthogonally and lands perpendicular`() {
        // 水平投影只重叠 0.5px（不足 1px），属于斜靠：不许画斜线，
        // 仍要「横平竖直 + 第一段 ⊥ 框边 + 最后一段 ⊥ 文字框边」。
        val bubble = rect(100.2f, 60f, 200f, 100f)
        val ink = rect(0f, 0f, 100.7f, 40f)
        val arrow = routeNoteArrow(bubble, listOf(ink))
        val points = arrowPoints(arrow!!)
        assertTrue("至少要接住两端：$points", points.size >= 2)
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            assertTrue("引线必须横平竖直：$a → $b", abs(a.x - b.x) < 0.01f || abs(a.y - b.y) < 0.01f)
        }
        // 起点在框上边（竖着出去），终点落在文字底边（竖着进来）。
        assertEquals("起点要在框的上边", bubble.top, points.first().y)
        assertTrue("起点 x 要落在框的横向范围里", points.first().x in bubble.left..bubble.right)
        assertEquals("终点要落在文字下边", ink.bottom, points.last().y)
        assertTrue("终点 x 要落在文字的横向范围里", points.last().x in ink.left..ink.right)
    }

    @Test
    fun `squeezed vertical leader turns into a left side L`() {
        // 真机第 2 条：框贴着文字、中间只剩几像素时，竖线几乎看不见（「讨论」那条 18px）。
        // 改为从框左边横着出去、到锚点起点字的左缘再竖下去——L 形至少看得见。
        val ink = rect(1000f, 80f, 1160f, 116f)
        val bubble = rect(1100f, 120f, 1500f, 160f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(ink),
            lineH = 20f,
            side = NoteSide.BELOW_RIGHT,
        )
        val pts = arrowPoints(arrow!!)
        assertTrue("挤在一起的短 L 应画成弧线或折线：$arrow", arrow is NoteArrow.Curve || arrow is NoteArrow.Elbow || arrow is NoteArrow.Rounded)
        assertEquals("起点从框左边出去", bubble.left, pts.first().x, 0.01f)
        assertEquals("末端接住文字底边", ink.bottom, pts.last().y, 0.01f)
        assertTrue("起点在框左边附近：$pts", pts.first().y >= bubble.top - 0.5f && pts.first().y <= bubble.bottom + 0.5f)
        assertTrue("落点在选区范围内：$pts", pts.last().x >= ink.left - 0.5f && pts.last().x <= ink.right + 0.5f)
    }

    @Test
    fun `a diagonal leader with no layout direction curves instead of folding a corner`() {
        // 2026-10-30 用户定口：没有布点方向的斜向引线（框斜对着正文）不再画直角折线，
        // 改画一段朝空白侧鼓出去的弧线；两端切线仍垂直于框边 / 行盒边（规则第 5 条）。
        val ink = rect(100f, 100f, 300f, 140f)
        val bubble = rect(400f, 400f, 800f, 480f)
        val arrow = routeNoteArrow(bubble, listOf(ink), lineH = 40f)
        val curve = arrow as? NoteArrow.Curve
        assertTrue("无方向的斜向引线要画成弧线：$arrow", curve != null)
        curve!!
        // 起点在框左边中点、横着出去；终点落在文字底边、竖着进来。
        assertEquals("起点落在框左边", bubble.left, curve.start.x, 0.01f)
        assertEquals("起点切线要横着", curve.start.y, curve.c1.y, 0.01f)
        assertEquals("终点落在文字底边", ink.bottom, curve.end.y, 0.01f)
        assertEquals("终点切线要竖着", curve.end.x, curve.c2.x, 0.01f)
        // 鼓向拐点那一侧（空白），不能反向鼓到框上 / 正文里去。
        val mid = curveMidpoint(curve)
        assertTrue(
            "弧线要落在 L 拐点的里侧（空白那一侧）：mid=$mid",
            !rectContains(ink, mid) && mid.x < bubble.left && mid.y > ink.bottom,
        )
        // 弧线上每一点都不许压字。
        for (i in 0..10) {
            val p = curveAt(curve, i / 10f)
            assertTrue("弧线不许压到正文：$p", !rectContains(ink, p))
        }
        // 和原来的 L 起点 / 终点是同一对端点，只是中间不再走直角。
        assertTrue("弧线两端之间必须是斜的：$curve", abs(curve.end.x - curve.start.x) > 1f)
    }

    @Test
    fun `a corner L keeps its right angle instead of becoming an arc`() {
        // 相邻交错位的短 L 统一改成起点到终点的单段弧线（内切弧），箭头顺弧末端切线。
        val ink = rect(100f, 100f, 260f, 140f)
        // 框在右下角，紧贴形成短 L。
        val bubble = rect(280f, 150f, 380f, 174f)
        val arrow = routeNoteArrow(bubble, listOf(ink), lineH = 20f, side = NoteSide.BELOW_RIGHT)
        val curve = arrow as? NoteArrow.Curve
        assertTrue("交错位 L 应直接画成弧线：$arrow", curve != null)
        curve!!
        assertEquals("终点落在文字下边", ink.bottom, curve.end.y, 0.5f)
        val endDir = curve.end - curve.c2
        assertTrue("箭头方向应顺弧末端切线指向原文：$endDir", endDir.getDistance() > 0.1f)
    }

    @Test
    fun `right side note stays a clean leader when the box is a few pixels off`() {
        // 真机第 7 条的遗留场景：正右没阻挡、框边与字墨迹中心只差几像素。2026-12-25 起
        // 左右侧只画竖横竖（旧⑤横线作废）：走廊够长就完整竖横竖竖着进字顶，画不下就
        // 省略末折、横箭头停字右缘外 2px；不再为凑 0.5em 折出 Z 形。
        val ink = rect(100f, 100f, 300f, 140f)
        for (dy in listOf(0f, 2f, 5f)) {
            val bubble = rect(340f, 100f + dy, 440f, 140f + dy)
            val arrow = routeNoteArrow(bubble, listOf(ink), lineH = 32f, side = NoteSide.RIGHT)
            assertTrue("应画得出箭头（dy=$dy）：$arrow", arrow != null)
            val pts = arrowPoints(arrow!!)
            assertTrue("不该折出 Z 形（dy=$dy）：$pts", pts.size <= 4)
            assertTrue("首段竖着出框（dy=$dy）：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
            assertTrue("起点落在框顶（dy=$dy）：$pts", abs(pts[0].y - bubble.top) < 0.01f)
            val tip = pts.last()
            assertTrue(
                "箭头从字顶上边进、或停字右缘外 2px（dy=$dy）：$tip",
                tip.y <= ink.top + 0.01f && tip.x in (ink.left - 0.5f)..(ink.right + 2.5f),
            )
        }
    }

    @Test
    fun `one line high box gets a tail-dropped leader`() {
        // 框只有一行高时（2026-12-25 统一末折规则）：走廊离框边够远就走省略末折的竖横——
        // 横段走字头上方的缝、横箭头停字右缘外 2px（旧⑤的「从框侧边直接横出去」作废）。
        val ink = rect(100f, 100f, 300f, 140f)
        for (dy in listOf(0f, 2f, 4f)) {
            val bubble = rect(340f, 104f + dy, 430f, 130f + dy)
            val arrow = routeNoteArrow(bubble, listOf(ink), lineH = 34f, side = NoteSide.RIGHT)
            assertTrue("应画得出箭头（dy=$dy）：$arrow", arrow != null)
            val pts = arrowPoints(arrow!!)
            assertEquals("竖 stub + 横段（dy=$dy）：$pts", 3, pts.size)
            assertTrue("首段竖着出框（dy=$dy）：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
            assertTrue("起点落在框顶（dy=$dy）：$pts", abs(pts[0].y - bubble.top) < 0.01f)
            assertEquals("箭头停在字右缘外 2px（dy=$dy）：$pts", ink.right + 2f, pts[2].x, 0.01f)
            assertTrue("横段走字头上方（dy=$dy）：$pts", pts[1].y <= ink.top + 0.01f)
        }
    }

    @Test
    fun `note directly below meets its text inside the horizontal overlap`() {
        // 真机第 5 条：正下方的批注要与选区**横向重叠的那一段**对齐，一条竖线解决，
        // 不该从框中心或某个字上随便拉一条再绕行。
        val ink = rect(100f, 100f, 500f, 140f)
        for (left in listOf(120f, 260f, 380f)) {
            val bubble = rect(left, 170f, left + 200f, 210f)
            val arrow = routeNoteArrow(bubble, listOf(ink), lineH = 32f, side = NoteSide.BELOW)
                as? NoteArrow.Straight
            assertTrue("正下方必须是一条竖线（left=$left）：$arrow", arrow != null)
            assertEquals("两端 x 要相同", arrow!!.start.x, arrow.end.x, 0.01f)
            assertEquals("起点在框上边", bubble.top, arrow.start.y, 0.01f)
            assertEquals("终点在文字下边", ink.bottom, arrow.end.y, 0.01f)
            val lo = max(bubble.left, ink.left)
            val hi = min(bubble.right, ink.right)
            assertTrue("竖线要落在横向重叠段里：x=${arrow.start.x}", arrow.start.x in lo..hi)
        }
    }

    @Test
    fun `note below right leaves through its top edge and never doubles back`() {
        // 真机第 4 条：右下批注先从左边出去、绕一圈再扎回文字右侧。
        // 框在文字右下时，正确走法是从框上边竖着出去、沿行间横穿、再竖着进文字。
        val ink = rect(150f, 64f, 230f, 84f)
        val rows = listOf(rect(0f, 64f, 600f, 84f), rect(0f, 96f, 600f, 116f))
        val bubble = rect(601f, 104f, 680f, 184f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(ink),
            glyphs = rows,
            lineH = 32f,
            side = NoteSide.BELOW_RIGHT,
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("第一段要竖着从框上边出去：$pts", bubble.top, pts.first().y, 0.01f)
        assertTrue("起点 x 要落在框的横向范围里：$pts", pts.first().x in bubble.left..bubble.right)
        for (i in 1 until pts.size) {
            assertTrue("引线骨架必须横平竖直：$pts", abs(pts[i - 1].x - pts[i].x) < 0.01f || abs(pts[i - 1].y - pts[i].y) < 0.01f)
            assertTrue("不许折回自己的框：$pts", !entersInterior(pts[i - 1], pts[i], bubble))
        }
        // 2026-12-08 用户定口（取代 2026-10-31 的「省掉末折」）：这一段行间空档只有 12px，
        // 竖段短到画不下箭头时，末折改画 1/4 横向椭圆弧——弧一直吃到落点，末端切线转斜，
        // 箭头顺着它斜着指向原文。
        assertTrue("末折画不下箭头时应改成圆弧收尾：$arrow", arrow is NoteArrow.Rounded)
        val drawn = roundedPolyline(arrow as NoteArrow.Rounded)
        val tip = drawn.last()
        assertEquals("弧末停在原文下边：$drawn", ink.bottom, tip.y, 0.01f)
        assertTrue("落点要落在原文的横向范围里：$drawn", tip.x in ink.left..ink.right)
        val d = tip - drawn[drawn.size - 2]
        assertTrue("箭头要顺着弧的切线斜着指：$d", abs(d.x) > 0.5f && abs(d.y) > 0.5f)
        val horizontal = pts.zipWithNext().first { (a, b) -> abs(a.y - b.y) < 0.01f }
        assertTrue("横段落在两行文字之间：$pts", horizontal.first.y > ink.bottom && horizontal.first.y < rows[1].top)
        // 文字在框的左边：第一段（竖线）之后第一段横线不许朝右（背离文字）跑。
        assertTrue("不许朝背离文字的方向起步：$pts", horizontal.second.x <= horizontal.first.x + 0.01f)
    }

    @Test
    fun `single line side note drops the hairline tail and stops outside the selection`() {
        // 2026-12-18 用户定口：行距紧时末折只剩两三个像素，省略末折、横箭头停选区右框外
        // 2px、与横段同向。2026-12-25 统一末折规则：这一支就是①'（竖 stub + 横段，框角
        // 那一折收圆角）；下方缝只剩 4px、走廊贴框边成影子（≤2px，10-31 定口不走）→
        // 上下同一把尺子，走上方那条干净走廊。对照「multi line note …」两条：多行 / 跨行靠
        // 末折落进目标行，省掉会指错行，照旧保末折。
        val ink = rect(309.5f, 1285f, 401.5f, 1354f)
        // 选区右侧、框左侧的同一行正文：挡住「从框竖直中点横出去」的那条线（单行侧默认中点
        // 出线，2026-12-11），引线退回框边竖着出、走行间走廊。
        val row = listOf(
            rect(405f, 1285f, 448f, 1354f),
            rect(452f, 1285f, 495f, 1354f),
            rect(499f, 1285f, 542f, 1354f),
            rect(546f, 1285f, 589f, 1354f),
        )
        // 紧邻的下一行：与上行之间只留 4px 缝（1354..1358）——下方走廊贴框边成影子，不走。
        val belowRow = listOf(
            rect(360f, 1358f, 430f, 1427f),
            rect(434f, 1358f, 504f, 1427f),
            rect(508f, 1358f, 578f, 1427f),
            rect(582f, 1358f, 640f, 1427f),
        )
        val arrow = routeNoteArrow(
            bubble = rect(599.8f, 1298.7f, 875.6f, 1356.5f),
            inkRects = listOf(ink),
            glyphs = listOf(ink) + row + belowRow,
            lineH = 69f,
            side = NoteSide.RIGHT,
            lineBoxes = listOf(rect(0f, 1285f, 1920f, 1354f), rect(0f, 1358f, 1920f, 1427f)),
            targetInk = listOf(ink),
            noteLines = 1,
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("竖 stub + 横段：$pts", 3, pts.size)
        assertTrue("首段竖着出框：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertEquals("横箭头停选区右框外 2px：$pts", 401.5f + 2f, pts.last().x, 0.5f)
        val d = endDir(arrow)
        assertTrue("箭头要沿横段指（与横线同向才是对齐）：$d", abs(d.y) < 0.5f && abs(d.x) > 0.5f)
    }

    @Test
    fun `blocked side note goes over the line instead of squeezing past the word`() {
        // 真机第 8 + 2 条：左右两侧与文字之间有字阻隔时，规则第 2 条要「下横上 / 上横下」：
        // 竖着从框的上 / 下边出去、沿行间横穿、再竖着进目标字，而不是横出 → 竖走 → 横进的之字形。
        val ink = rect(100f, 100f, 300f, 140f)
        val blocker = rect(304f, 100f, 334f, 140f)
        val bubble = rect(340f, 100f, 440f, 140f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(ink),
            glyphs = listOf(blocker),
            lineH = 32f,
            side = NoteSide.RIGHT,
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("下横上正好三段、四个点：$pts", 4, pts.size)
        assertTrue("第一段要竖着从框的上 / 下边出去：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertTrue("最后一段要竖着进目标字：$pts", abs(pts[2].x - pts[3].x) < 0.01f)
        assertTrue(
            "第一段要从框边出发：$pts",
            abs(pts[0].y - bubble.top) < 0.01f || abs(pts[0].y - bubble.bottom) < 0.01f,
        )
        for (i in 1 until pts.size) {
            assertTrue(
                "引线不该压住中间的字：${pts[i - 1]} → ${pts[i]}",
                !segmentHits(pts[i - 1], pts[i], blocker),
            )
        }
    }

    @Test
    fun `wide right note leaves from the end nearest the text, not its middle`() {
        // 真机「函数体」（2026-10-30）：框在正文右侧、同一行，中间隔着「写在大括号内 {}」，
        // 引线只能走「下横上」。框很宽，框心附近的字边又很多——它们曾把「0.5em 区间端头」
        // 挤出候选池，引线只好从框中间出去，白走三百多像素（用户：方向定了就取最短）。
        val row = rect(194f, 1328f, 701f, 1397f)
        val glyphs = mutableListOf<Rect>()
        var x = 194f
        for (w in listOf(46f, 46f, 46f, 46f, 46f, 46f, 46f, 23f, 23f, 46f, 46f)) {
            glyphs += rect(x, 1330f, x + w - 2f, 1395f)
            x += w
        }
        // 下一行的字边，右缘正好落在框心附近：候选池里挤满它们。
        var cx = 1100f
        while (cx <= 1240f) {
            glyphs += rect(cx - 200f, 1443f, cx, 1512f)
            cx += 20f
        }
        val ink = glyphs.take(3)
        val bubble = rect(740f, 1334f, 1656f, 1390f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = ink,
            glyphs = glyphs,
            lineH = 56f,
            side = NoteSide.RIGHT,
            lineBoxes = listOf(row, rect(900f, 1443f, 1240f, 1512f)),
            targetInk = ink,
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("竖 stub + 横段：$pts", 3, pts.size)
        assertTrue("首段竖着出框：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertEquals("起点要贴住框的左端（0.5em），不是框心：$pts", bubble.left + 28f, pts[0].x, 0.5f)
        assertEquals("起点落在框顶：$pts", bubble.top, pts[0].y, 0.5f)
        // 2026-12-25 统一末折规则：末折画不下时省略末折，横段走字头上方的缝、
        // 横箭头停选区右缘外 2px（旧口径「从框底出、走线盒下方的缝」作废）。
        assertEquals("箭头停在选区右缘外 2px：$pts", ink.maxOf { it.right } + 2f, pts[2].x, 0.5f)
        assertTrue("横段不扎进字墨迹（走字头上方）：$pts", pts[1].y <= 1330f + 0.01f)
    }

    @Test
    fun `leader takes the other side when another note blocks the middle of the gap`() {
        // 真机第 6 条 / 规则第 9 条：行间中线被别的批注占了，就走另一侧，不贴着字边抹过去。
        val anchorGlyph = rect(100f, 100f, 140f, 140f)
        val rowOne = listOf(anchorGlyph, rect(160f, 100f, 200f, 140f), rect(220f, 100f, 260f, 140f))
        val rowTwo = listOf(rect(100f, 172f, 140f, 212f), rect(160f, 172f, 200f, 212f))
        val bubble = rect(320f, 100f, 420f, 140f)
        // 另一条批注正好压在两行字之间（中线 y = 156）。
        val blocker = rect(270f, 136f, 400f, 158f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(anchorGlyph),
            glyphs = rowOne + rowTwo,
            otherBubbles = listOf(blocker),
            lineH = 32f,
            side = NoteSide.RIGHT,
        )
        val pts = arrowPoints(arrow!!)
        val crossing = pts.zipWithNext()
            .filter { (a, b) -> abs(a.y - b.y) < 0.01f && abs(a.x - b.x) > 1f }
            .map { (a, _) -> a.y }
        assertTrue(
            "中线被别的批注占了，要走另一侧：$pts",
            crossing.none { it > 140.5f && it < 171.5f },
        )
    }

    @Test
    fun `leader gives the upper gap to the note whose bubble is above`() {
        // 真机「函数体」/「内 {}」（2026-11-01）：同一行两条批注，上方那条的框占住了行间空白，
        // 两条引线平行挤在十几像素的缝里、只差 2px，看着像一条双线。上方那条先画、占住走廊，
        // 后画的那条必须让到正文行下方，不许再贴着它平行走。
        val row2 = listOf(rect(0f, 0f, 552f, 45f))
        val row3 = listOf(rect(0f, 100f, 138f, 145f), rect(140f, 100f, 552f, 145f))
        val row4 = listOf(rect(0f, 200f, 500f, 245f))
        val bubble = rect(600f, 100f, 1400f, 148f)
        // 上方那条批注的框：底边 60，它自己的引线横在 y=80。
        val aboveBubble = rect(450f, 0f, 1400f, 60f)
        // 上方那条已经画好的引线：竖着下到 y=80，再横到它自己的字上。
        val aboveArrow = NoteArrow.Elbow(
            listOf(Offset(820f, 60f), Offset(820f, 80f), Offset(470f, 80f)),
        )
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(row3.first()),
            glyphs = row2 + row3 + row4,
            otherBubbles = listOf(aboveBubble),
            drawnArrows = listOf(aboveArrow),
            lineH = 48f,
            side = NoteSide.RIGHT,
            lineBoxes = listOf(
                rect(0f, 0f, 552f, 45f),
                rect(0f, 100f, 552f, 145f),
                rect(0f, 200f, 500f, 245f),
            ),
            targetInk = listOf(row3.first()),
            cornerInk = listOf(row3.first()),
        )
        val pts = arrowPoints(arrow!!)
        val clear = 48f * 0.2f
        val parallelNear = pts.zipWithNext().any { (a, b) ->
            if (abs(a.y - b.y) >= 0.01f) return@any false
            if (abs(a.y - 80f) >= clear) return@any false
            min(max(a.x, b.x), 820f) - max(min(a.x, b.x), 470f) >= 1f
        }
        assertTrue("上方走廊已经让给上面的批注，不能再贴着它平行走：$pts", !parallelNear)
        assertTrue(
            "让出来的结果就是改走正文行下方：$pts",
            pts.zipWithNext().any { (a, b) ->
                abs(a.y - b.y) < 0.01f && a.y > 145f && a.y < 200f
            },
        )
    }

    @Test
    fun `arrow head arms stay inside a short last segment`() {
        // 真机第 3 条：末段只剩几个像素时，箭头臂长还按死 5dp 画，臂根就退到上一段上，
        // 看上去像「横线末端长了个竖箭头」。臂长必须夹在末段以内，半宽随之等比缩小。
        val end = Offset(100f, 100f)
        val shortTail = Offset(100f, 97f)
        val (base, half) = noteArrowHead(end, shortTail, headPx = 12f, halfPx = 6f)
        assertTrue("臂根不能退到末段之外：$base", abs(base.y - end.y) <= 3.01f)
        assertEquals("臂根要落在末段方向上", 100f, base.x, 0.01f)
        assertTrue("末段短时箭头也要等比缩窄：half=$half", half > 0f && half < 6f)
        // 末段够长时照旧用满箭头。
        val (base2, half2) = noteArrowHead(end, Offset(60f, 100f), headPx = 12f, halfPx = 6f)
        assertEquals("横线箭头：臂根在末端左侧 12px", 88f, base2.x, 0.01f)
        assertEquals(6f, half2, 0.01f)
    }

    @Test
    fun `pointBeforeEnd measures back from the end, not mirrored within the segment`() {
        // 2026-12-23：旧实现把段内比例用反（该用 1-f 却用了 f），锚点在所属段里被镜像到另一侧——
        // 箭头中轴因此偏出近一个整段（真机 id=5「不足以引发质的形变。」偏 6.8px）。钉死「距终点
        // back 弧长」的语义：锚点永远落在终点往回 back 的那一点，而不是段内镜像点。
        // 直线：终点 (20,0) 往回 5 → (15,0)（镜像错值 (5,0)）。
        val straight = listOf(Offset(0f, 0f), Offset(20f, 0f))
        val a = pointBeforeEnd(straight, 5f)
        assertEquals("直线往回 5：x", 15f, a.x, 0.01f)
        assertEquals("直线往回 5：y", 0f, a.y, 0.01f)
        // 三段折线、锚点落在中间长段里：终点 (20,0) 往回 8 → (12,0)（镜像错值 (18,0)）。
        val three = listOf(Offset(0f, 0f), Offset(10f, 0f), Offset(20f, 0f))
        val b = pointBeforeEnd(three, 8f)
        assertEquals("折线中间段往回 8：x", 12f, b.x, 0.01f)
        // 锚点落在靠终点那一小段里：终点 (10,10) 往回 3 → (10,7)（镜像错值 (10,3)）。
        val elbow = listOf(Offset(0f, 0f), Offset(10f, 0f), Offset(10f, 10f))
        val c = pointBeforeEnd(elbow, 3f)
        assertEquals("末段往回 3：x", 10f, c.x, 0.01f)
        assertEquals("末段往回 3：y", 7f, c.y, 0.01f)
        // 边界：back 超过总长退到首点；back≤0 退到终点。
        assertEquals("back 超总长退首点", 0f, pointBeforeEnd(three, 99f).x, 0.01f)
        assertEquals("back=0 退终点", 20f, pointBeforeEnd(three, 0f).x, 0.01f)
        assertEquals("back<0 退终点", 20f, pointBeforeEnd(three, -5f).x, 0.01f)
    }

    @Test
    fun `rounded arrow anchor follows the last arc instead of walking back into the previous leg`() {
        // 真机 id=5「不足以引发质的形变。」（2026-12-23）：箭头骨架 Rounded (145,661),(145,656),(126,656),(126,654)，
        // 末折圆弧半径 2px，短于一个箭头长 5px。沿整条圆角折线往回量 5px 会越过末段弧、落到前面
        // 那段横线上，锚点被拉到 (130,656)，箭头中轴只斜约 26°、与末段弧 45° 的切线错开，箭头 y 与
        // 引线末端对不齐；只量末段弧时锚点停在弧起点 (128,656)，中轴 (-2,-2) 顺着弧的末端切线。
        val arrow = NoteArrow.Rounded(
            points = listOf(
                Offset(145f, 661f),
                Offset(145f, 656f),
                Offset(126f, 656f),
                Offset(126f, 654f),
            ),
            radii = listOf(0f, 5f, 2f, 0f),
        )
        val anchor = roundedArrowAnchor(arrow, headPx = 5f)
        assertEquals("锚点停在末段弧起点", 128f, anchor.x, 0.05f)
        assertEquals("锚点停在末段弧起点", 656f, anchor.y, 0.05f)
        val dir = arrow.end - anchor
        val len = sqrt(dir.x * dir.x + dir.y * dir.y)
        assertEquals("中轴 x 顺弧末切线（-1/√2）", -0.7071f, dir.x / len, 0.01f)
        assertEquals("中轴 y 顺弧末切线（-1/√2）", -0.7071f, dir.y / len, 0.01f)
        val (base, half) = arcArrowHead(arrow.end, anchor, headPx = 5f, halfPx = 2.4f)
        assertEquals("箭头基线落在末段弧起点：x", anchor.x, base.x, 0.05f)
        assertEquals("箭头基线落在末段弧起点：y", anchor.y, base.y, 0.05f)
        assertTrue("箭头半宽随短末段等比缩窄：half=$half", half > 0f && half <= 2.4f)
    }

    @Test
    fun `leader crossing two lines goes through the middle of the gap`() {
        // 真机第 6 条：从两行字之间横穿时要走**正中间**，不贴着任何一边。
        val anchorGlyph = rect(0f, 100f, 40f, 140f)
        val rowOne = listOf(
            anchorGlyph,
            rect(60f, 100f, 100f, 140f),
            rect(120f, 100f, 160f, 140f),
            rect(180f, 100f, 220f, 140f),
        )
        val rowTwo = listOf(
            rect(0f, 152f, 40f, 192f),
            rect(60f, 152f, 100f, 192f),
            rect(120f, 152f, 160f, 192f),
        )
        val bubble = rect(260f, 100f, 360f, 140f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(anchorGlyph),
            glyphs = rowOne + rowTwo,
            lineH = 20f,
            side = NoteSide.RIGHT,
        )
        val pts = arrowPoints(arrow!!)
        for (i in 1 until pts.size) {
            for (g in rowOne + rowTwo) {
                assertTrue("引线不该压字：${pts[i - 1]} → ${pts[i]} 撞 $g", !segmentHits(pts[i - 1], pts[i], g))
            }
        }
        val crossing = pts.zipWithNext()
            .filter { (a, b) -> abs(a.y - b.y) < 0.01f && abs(a.x - b.x) > 1f }
            .map { (a, _) -> a.y }
            .firstOrNull { it > 140.5f && it < 151.5f }
        assertTrue("应在两行之间横穿，实际 $pts", crossing != null)
        assertEquals("横穿要走两行墨迹的正中间", 146f, crossing!!, 1.5f)
    }

    @Test
    fun `leader stays clear of a wavy underline lying in the gap`() {
        // 2026-10-31 真机「函数体」：波浪线比字墨迹低一截。按墨迹量出来的两行中线正好落在
        // 波峰上，引线横穿时压着线走。划线可以穿（2026-12-23），但横穿仍尽量走
        // 「线带下缘 → 下一行字顶」这段的正中间（引线规则第 10 条）。
        val xs = listOf(0f to 40f, 60f to 100f, 120f to 160f, 180f to 220f)
        fun row(top: Float) = xs.map { rect(it.first, top, it.second, top + 40f) }
        val rowOne = row(100f)
        val rowTwo = row(160f)
        val rowThree = row(220f)
        val anchorGlyph = rowOne.first()
        // 另一条批注的波浪线：挂在 rowOne 字底下方（比字墨迹低 12px）。
        val wavy = rect(60f, 136f, 220f, 152f)
        // 框挨着 rowThree：引线必须从下方穿上来，最近的那条缝就是 rowOne / rowTwo 之间。
        val arrow = routeNoteArrow(
            bubble = rect(260f, 220f, 360f, 260f),
            inkRects = listOf(anchorGlyph),
            glyphs = rowOne + rowTwo + rowThree,
            lineH = 20f,
            side = NoteSide.RIGHT,
            pageLines = listOf(wavy),
        )
        val pts = arrowPoints(arrow!!)
        for (i in 1 until pts.size) {
            assertTrue(
                "引线不该压到别人的波浪线：${pts[i - 1]} → ${pts[i]}",
                !segmentHits(pts[i - 1], pts[i], wavy),
            )
        }
        val crossing = pts.zipWithNext()
            .filter { (a, b) -> abs(a.y - b.y) < 0.01f && abs(a.x - b.x) > 1f }
            .map { (a, _) -> a.y }
            .firstOrNull { it > 140.5f && it < 159.5f }
        assertTrue("应在两行之间横穿，实际 $pts", crossing != null)
        assertEquals("横穿要走线带下缘与下一行之间的正中间", 156f, crossing!!, 1.5f)
    }

    @Test
    fun `leader may cross an underline to reach the target straight up`() {
        // 真机「修复」（2026-12-23）：批注框在原文正下方，中间隔着一行正文；目标字正下方的
        // 字缝是通畅的，可那行字挂着另一条批注的波浪线。旧规则把划线当硬障碍，竖线被逼着
        // 先借别处字缝上去再横移回来；现在允许穿下划线，应直接一根竖线指回原文。
        val rowOne = rect(0f, 80f, 400f, 120f)
        val rowTwo = rect(0f, 120f, 400f, 160f)
        val target = rect(120f, 90f, 180f, 110f)
        // 中间一行：x 100..160 是字缝，两侧是字；波浪线横跨整段字。
        val gapLeft = rect(60f, 130f, 100f, 150f)
        val gapRight = rect(160f, 130f, 200f, 150f)
        val wavy = rect(60f, 160f, 200f, 165f)
        val arrow = routeNoteArrow(
            bubble = rect(80f, 220f, 320f, 260f),
            inkRects = listOf(target),
            glyphs = listOf(target, gapLeft, gapRight),
            lineH = 40f,
            side = NoteSide.BELOW,
            lineBoxes = listOf(rowOne, rowTwo),
            targetInk = listOf(target),
            pageLines = listOf(wavy),
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("应直接一根竖线，不再绕行：$pts", 2, pts.size)
        assertTrue("要竖着指回原文：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertTrue("竖线穿过中间行的字缝：$pts", pts[0].x > 100f && pts[0].x < 160f)
        assertTrue(
            "竖线确实穿过了波浪线：$pts",
            pts[0].y > wavy.top && pts[1].y < wavy.bottom,
        )
    }

    @Test
    fun `underline note crossing the gap does not shave its own wavy underline`() {
        // 同一条批注自己的波浪线也一样：它比字墨迹低，折点不能从线边 1px 处抹过去，
        // 横段要落在「线带下缘 → 下一行」的正中间。
        val xs = listOf(0f to 40f, 60f to 100f, 120f to 160f, 180f to 220f)
        fun row(top: Float) = xs.map { rect(it.first, top, it.second, top + 40f) }
        val rowOne = row(100f)
        val rowTwo = row(160f)
        val rowThree = row(220f)
        val anchorGlyph = rowOne.first()
        val wavy = rect(60f, 136f, 220f, 152f)
        val arrow = routeNoteArrow(
            bubble = rect(260f, 220f, 360f, 260f),
            inkRects = listOf(anchorGlyph),
            glyphs = rowOne + rowTwo + rowThree,
            lineH = 20f,
            side = NoteSide.BELOW_RIGHT,
            lineBoxes = listOf(
                rect(0f, 90f, 600f, 156f),
                rect(0f, 156f, 600f, 216f),
                rect(0f, 216f, 600f, 276f),
            ),
            targetInk = listOf(anchorGlyph),
            rowBoxEntry = true,
            underlineBands = listOf(wavy),
            pageLines = listOf(wavy),
        )
        val pts = arrowPoints(arrow!!)
        for (i in 1 until pts.size) {
            assertTrue(
                "引线不该压到自己的波浪线：${pts[i - 1]} → ${pts[i]}",
                !segmentHits(pts[i - 1], pts[i], wavy),
            )
        }
        val crossing = pts.zipWithNext()
            .filter { (a, b) -> abs(a.y - b.y) < 0.01f && abs(a.x - b.x) > 1f }
            .map { (a, _) -> a.y }
            .firstOrNull { it > 140.5f && it < 159.5f }
        assertTrue("应在两行之间横穿，实际 $pts", crossing != null)
        assertEquals("横段不能贴着波浪线走：${pts}", 156f, crossing!!, 1.5f)
    }

    @Test
    fun `three bend route has four segments`() {
        // 两折无法避开时，三折（4 段、3 个拐点）也要能给出横平竖直的候选。
        val routes = noteElbowRoutes(
            start = Offset(0f, 0f),
            end = Offset(200f, 100f),
            obstacles = listOf(rect(80f, 30f, 120f, 70f)),
            bends = 3,
        )
        val first = routes.first()
        assertEquals("三折必须正好 4 段：$first", 5, first.size)
        for (i in 1 until first.size) {
            val a = first[i - 1]
            val b = first[i]
            assertTrue("折线必须横平竖直：$a → $b", abs(a.x - b.x) < 0.01f || abs(a.y - b.y) < 0.01f)
            assertTrue("折点不该退化：$a → $b", abs(a.x - b.x) > 0.01f || abs(a.y - b.y) > 0.01f)
        }
    }

    @Test
    fun `arrow takes one bend around a blocked straight line`() {
        // 直线被中间的字挡住；一折（横 + 竖）能绕开，就不该退到两折。
        val arrow = routeNoteArrow(
            bubble = rect(0f, 0f, 100f, 60f),
            inkRects = listOf(rect(300f, 100f, 400f, 130f)),
            glyphs = listOf(rect(180f, 35f, 220f, 160f)),
        )
        val elbow = arrow as NoteArrow.Elbow
        assertEquals("一折就够，不该用两折：${elbow.points}", 3, elbow.points.size)
        val corner = elbow.points[1]
        val orthogonalCorner = (abs(corner.x - elbow.start.x) < 0.01f && abs(corner.y - elbow.end.y) < 0.01f) ||
            (abs(corner.y - elbow.start.y) < 0.01f && abs(corner.x - elbow.end.x) < 0.01f)
        assertTrue("拐点必须与两端正交对齐：${elbow.points}", orthogonalCorner)
        for (i in 1 until elbow.points.size) {
            assertTrue(
                "引线不该压住别的字：${elbow.points}",
                !segmentHits(elbow.points[i - 1], elbow.points[i], rect(180f, 35f, 220f, 160f)),
            )
            assertTrue(
                "引线不该拐回自己的框：${elbow.points}",
                !entersInterior(elbow.points[i - 1], elbow.points[i], rect(0f, 0f, 100f, 60f)),
            )
        }
    }

    @Test
    fun `arrow takes two bends when both one bend shapes are blocked`() {
        // 三面围住的开口框：一折怎么走都要横穿左墙，只能先竖走、横穿、再竖下来。
        val walls = listOf(
            rect(150f, -20f, 250f, 10f),
            rect(150f, 45f, 250f, 70f),
            rect(150f, -20f, 165f, 70f),
        )
        val arrow = routeNoteArrow(
            bubble = rect(0f, 0f, 100f, 40f),
            inkRects = listOf(rect(300f, 20f, 400f, 35f)),
            solids = walls,
            lineH = 20f,
        )
        val elbow = arrow as NoteArrow.Elbow
        assertTrue("绕开三面墙至少要一个拐点：${elbow.points}", elbow.points.size >= 3)
        // 首末段必须各自垂直于框边，绕过一整条竖带要 4 折（5 段）。
        assertTrue("最多 4 折（5 段）：${elbow.points}", elbow.points.size <= 6)
        assertTrue(
            "得从墙外绕过去：${elbow.points}",
            elbow.points.any { it.y <= -20f || it.y >= 70f },
        )
        for (i in 1 until elbow.points.size) {
            val a = elbow.points[i - 1]
            val b = elbow.points[i]
            assertTrue("引线必须横平竖直：$a → $b", abs(a.x - b.x) < 0.01f || abs(a.y - b.y) < 0.01f)
            for (w in walls) {
                assertTrue("引线不该压住图形：$a → $b", !segmentHits(a, b, w))
            }
        }
    }

    /**
     * 引线规则第 7 条：**两个批注的引线不得交叉**。判据里交叉数排第一，
     * 所以哪怕多折一次、多绕一段，也要绕开已经画好的那条引线。
     */
    @Test
    fun `a leader goes around another leader instead of crossing it`() {
        // 框比文字高：出口除了正中对齐那三个点，还能从更上 / 更下的位置出去。
        val bubble = rect(400f, 60f, 500f, 180f)
        val ink = rect(100f, 100f, 300f, 140f)
        // 已经画好的一条竖引线，正挡在两者之间（把正对着的那几个出口全挡住）。
        val drawn = NoteArrow.Straight(Offset(350f, 105f), Offset(350f, 135f))
        // 下方一块图形：给折线一个「从下面绕」的落点（没有它，两折只能从正中间竖着穿过去）。
        val below = rect(340f, 160f, 380f, 180f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(ink),
            glyphs = listOf(below),
            drawnArrows = listOf(drawn),
            side = NoteSide.RIGHT,
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        for (i in 1 until pts.size) {
            assertTrue(
                "引线不该和已画引线交叉：$pts",
                !segmentsCross(pts[i - 1], pts[i], drawn.start, drawn.end),
            )
        }
    }

    @Test
    fun `arrow slips between two neighbouring characters`() {
        // 同一行两个字之间留出空隙：竖着落下来的引线可以从缝里穿过（行框会把它整行堵死）。
        val left = rect(150f, 100f, 170f, 120f)
        val right = rect(178f, 100f, 198f, 120f)
        val arrow = routeNoteArrow(
            bubble = rect(160f, -40f, 180f, 0f),
            inkRects = listOf(rect(160f, 200f, 180f, 220f)),
            glyphs = listOf(left, right),
        )
        val straight = arrow as NoteArrow.Straight
        assertTrue("引线不该压住左边的字", !segmentHits(straight.start, straight.end, left))
        assertTrue("引线不该压住右边的字", !segmentHits(straight.start, straight.end, right))
        // 穿过字行那一段必须落在两字的缝里（170..178）。
        fun xAt(y: Float) = straight.start.x +
            (straight.end.x - straight.start.x) * (y - straight.start.y) / (straight.end.y - straight.start.y)
        val top = xAt(100f)
        val bottom = xAt(120f)
        assertTrue(
            "引线应从两字之间穿过：x(100)=$top x(120)=$bottom，实际=$straight",
            top in 170f..178f && bottom in 170f..178f,
        )
    }

    @Test
    fun `arrow routes around a punctuation mark without touching it`() {
        // 标点只占字位的一小截：线从它外侧绕过去，不把整行当黑块。
        val char = rect(150f, 100f, 170f, 120f)
        val comma = rect(176f, 112f, 180f, 122f)
        val arrow = routeNoteArrow(
            bubble = rect(168f, -40f, 188f, 0f),
            inkRects = listOf(rect(168f, 200f, 188f, 220f)),
            glyphs = listOf(char, comma),
        )
        assertTrue("必须画箭头，实际=$arrow", arrow != null)
        val points = arrowPoints(arrow!!)
        for (i in 1 until points.size) {
            assertTrue("引线不该压住标点墨迹", !segmentHits(points[i - 1], points[i], comma))
            assertTrue("引线不该压住正文墨迹", !segmentHits(points[i - 1], points[i], char))
        }
        // 终点必须接住目标墨迹的边。
        val end = points.last()
        assertTrue("终点要落在墨迹边上：$end", abs(end.y - 200f) < 0.01f && end.x in 168f..188f)
    }

    @Test
    fun `note bubble text always carries an arrow`() {
        // 除小图标形态外「旁注有、箭头无」不允许出现。
        val anchor = rect(0f, 0f, 200f, 40f)
        val bubbles = place(notes = listOf(noteInk(1, listOf(anchor))), textInk = listOf(anchor))
        val b = bubbles.single()
        assertTrue("文字框必须有箭头，实际=$b", !b.compact && b.arrow != null)
    }

    @Test
    fun `right side arrow lands on the end of the selection`() {
        // 标注在右侧：箭头指向所选文字的**末端**（最右那个字），不再指向起点。
        val bubble = rect(320f, 100f, 420f, 140f)
        val start = rect(100f, 100f, 140f, 140f)
        val end = rect(260f, 100f, 300f, 140f)
        val arrow = routeNoteArrow(bubble, listOf(start, end), side = NoteSide.RIGHT)
        assertTrue("应画得出箭头", arrow != null)
        val tip = arrowPoints(arrow!!).last()
        // 2026-12-12 起竖横竖：末端竖着落进末字的收角带（离右缘 0.5em 之内），
        // 仍然落在末字身上、而不是起点那头。
        assertTrue("终点落在末字上：$tip", tip.x in end.left..end.right && tip.y in end.top..end.bottom)
        assertTrue("指向的是末端不是起点：$tip", tip.x > start.right)
    }

    @Test
    fun `below right arrow keeps its L when the near end is under the note box`() {
        // 标注在右下方，框宽到把整行的收角带都盖住，只露出选区开头那一头。
        // 短 L 交错位改成单段弧线（起点到终点），不再画直角折线。
        val bubble = rect(140f, 150f, 420f, 190f)
        val start = rect(100f, 100f, 140f, 140f)
        val end = rect(260f, 100f, 300f, 140f)
        val arrow = routeNoteArrow(bubble, listOf(start, end), side = NoteSide.BELOW_RIGHT)
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertTrue("短 L 应画成弧线或折线：$arrow", arrow is NoteArrow.Curve || arrow is NoteArrow.Elbow || arrow is NoteArrow.Rounded)
        assertEquals("终点落在文字下边", 140f, pts.last().y, 0.5f)
        // 2026-12-17 口径：改道点从框边往走廊里取（走廊内缘 +1px / 1/4 字 / 半字），取最短，
        // 落点由旧的「框边外半个字」（120）移到贴框边处（131）；仍在首字 0.5em 收角带
        // [120,140] 里、指选区另一头，不再指被框盖住的末端（260~300）。
        assertTrue(
            "近端被框盖住，改指选区另一头、落首字收角带：x=${pts.last().x}",
            pts.last().x in 120f..140f,
        )
    }

    @Test
    fun `above right arrow keeps its L when the near end is under the note box`() {
        // 同上，框在上方。短 L 交错位改成单段弧线。
        val bubble = rect(140f, 50f, 420f, 90f)
        val start = rect(100f, 100f, 140f, 140f)
        val end = rect(260f, 100f, 300f, 140f)
        val arrow = routeNoteArrow(bubble, listOf(start, end), side = NoteSide.ABOVE_RIGHT)
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertTrue("短 L 应画成弧线或折线：$arrow", arrow is NoteArrow.Curve || arrow is NoteArrow.Elbow || arrow is NoteArrow.Rounded)
        assertEquals("终点落在文字上边", 100f, pts.last().y, 0.5f)
        // 同 below 用例：2026-12-17 起改道点贴框边取，落点从 120 移到 131，仍在首字收角带里。
        assertTrue(
            "近端被框盖住，改指选区另一头、落首字收角带：x=${pts.last().x}",
            pts.last().x in 120f..140f,
        )
    }

    /**
     * 真机 ch373「拉动弹簧、扭动弹簧、破坏弹簧」批注「这是排比句吧？」（2026-12-23）：
     * 布点选右上（角位、相邻档、纵向近侧只留 2px），框落在选区首行正上方、横向罩住选区中段，
     * 左边留着 1rem 的 L 走廊。引线路由曾按「框与目标行的几何关系」把它重判成正上、从框底
     * 中点画一条竖直短线，角部 L 永远轮不到（实施方案：「四个角的角部 L 仍按布点方向走，
     * 不受这一条影响」，2026-12-07 定口）。现在：从框的**左边**横出去进走廊、拐下去，
     * 落在选区首行首字上。
     */
    @Test
    fun `adjacent above-right corner over its selection draws the corridor L, not a vertical line`() {
        val bubble = rect(433.8f, 871.8f, 627.8f, 906.9f)
        // 行盒（版面坐标取自真机日志）：行17（墨迹到 320.5 为止，走廊上方是空的）/
        // 行18 = 选区首行 / 行19 = 选区末行。
        val lineAbove = rect(130.5f, 864f, 322.5f, 906f)
        val lineTarget = rect(130.5f, 906f, 732f, 948f)
        val lineBelow = rect(75f, 948f, 732f, 990f)
        // 逐字墨迹：行17 整段、行18 前缀正文（130.5..417.2）+ 选区 14 字（417.2..732）、
        // 行19 的选区部分。
        val glyphs = buildList {
            add(rect(130.5f, 870f, 320.5f, 900f))
            add(rect(130.5f, 912f, 417.2f, 944f))
            var x = 417.2f
            repeat(14) {
                add(rect(x, 912f, x + 22.486f, 944f))
                x += 22.486f
            }
            add(rect(75f, 954f, 166.8f, 986f))
        }
        val selFirst = rect(417.2f, 906f, 732f, 948f)
        val underline = rect(417.2f, 944f, 732f, 947f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(selFirst, rect(75f, 948f, 166.8f, 990f)),
            glyphs = glyphs,
            lineH = 35f,
            side = NoteSide.ABOVE_RIGHT,
            lineBoxes = listOf(lineAbove, lineTarget, lineBelow),
            targetInk = listOf(selFirst),
            rowBoxEntry = true,
            underlineBands = listOf(underline),
            pageLines = listOf(underline),
            cornerInk = listOf(selFirst),
            marginSide = 1,
            noteLines = 1,
        )
        assertTrue("应画得出箭头：$arrow", arrow != null)
        val pts = arrowPoints(arrow!!)
        // 旧误判的形态：按「正上」从框底中点（x≈530.8）竖着扎一条短线。
        assertTrue(
            "角位不该退成竖直直线：$pts",
            !(pts.size == 2 && abs(pts[0].x - pts[1].x) < 0.5f),
        )
        // 出边由摆法定死：右上从框的左边横出去（「四角的出边由摆法定死，不许从背面绕」）。
        assertEquals("起点落在框的左边：$pts", bubble.left, pts[0].x, 0.5f)
        // 落点拐进左边的 L 走廊（框左缘与选区左缘之间那条 1rem 缝），落在选区首行首字上。
        assertTrue("落点应进左边的走廊：$pts", pts.last().x < bubble.left)
        // 划线标注不触墨（ARROW_NO_TOUCH_GAP_PX=2）：停在选区顶（906）外 2px = 904，
        // 横坐标仍在首字墨迹（417.2~439.7）身上。
        assertTrue(
            "落点在选区首行、首字身上：$pts",
            pts.last().x >= 416.7f && pts.last().x <= 440.2f &&
                pts.last().y >= 903.5f && pts.last().y <= 912.5f,
        )
    }

    @Test
    fun `single line corner note points at the near end of the line`() {
        // 2026-10-27 用户定口：右上角的默认位置是「首字右偏一个字」，框本来就贴着手边这几个字；
        // 引线要指「近哪头」那一头，不许横穿整行去找行尾（真机「以这种方式声明的变量」277px）。
        val glyphs = (0 until 5).map { rect(100f + it * 40f, 100f, 140f + it * 40f, 140f) }
        val bubble = rect(140f, 60f, 240f, 96f)
        val arrow = routeNoteArrow(bubble, glyphs, side = NoteSide.ABOVE_RIGHT)
        assertTrue("应画得出箭头", arrow != null)
        val points = arrowPoints(arrow!!)
        val tip = points.last()
        assertTrue("应指开头那个字，实际 x=${tip.x}", tip.x <= 170f)
        val len = points.zipWithNext().map { (a, b) -> abs(a.x - b.x) + abs(a.y - b.y) }.sum()
        assertTrue("引线要短，实际 $len：$points", len < 150f)
    }

    @Test
    fun `same corner offset gives the same leader for every note on the line`() {
        // 2026-10-27 用户定口：批注相对文字的缩进一样（都是首字右偏一个字），
        // 引线就该一样。旧实现把落点当成 0.5em 区间里的候选、按长短从几个比例里挑，
        // 同样的缩进会算出 2px / 8px / 14px 好几种横向。
        // 2026-12-17 口径：改道点改从框边往走廊里取（走廊内缘 +1px 起），落点从首字
        // 收角带边缘（120）移到贴框边处（131.8 / 131.0）；框高不同时走廊内缘略异，
        // 横向长度差 0.8px——一致性容差从 0.5px 放宽到 1px，「好几个像素几种落点」仍不允许。
        val glyphs = (0 until 5).map { rect(100f + it * 40f, 100f, 140f + it * 40f, 140f) }
        val cases = listOf(
            rect(140f, 60f, 240f, 96f),   // 上方，缝只有 4px
            rect(140f, 60f, 300f, 96f),   // 上方，框更宽（近端被框自己盖住）
            rect(140f, 144f, 240f, 184f), // 下方，缝同样只有 4px
        )
        val runs = cases.map { bubble ->
            val arrow = routeNoteArrow(
                bubble = bubble,
                inkRects = glyphs,
                side = if (bubble.top < 100f) NoteSide.ABOVE_RIGHT else NoteSide.BELOW_RIGHT,
            )
            assertTrue("应画得出箭头：$bubble", arrow != null)
            val points = arrowPoints(arrow!!)
            val tip = points.last()
            assertTrue("落点要在首字 0.5em 收角带 [120,140] 里，实际 x=${tip.x}", tip.x in 120f..140f)
            points.zipWithNext().map { (a, b) -> abs(a.x - b.x) }.sum()
        }
        assertEquals("同样缩进、同样一行，横向长度应一致：$runs", runs[0], runs[1], 1.0f)
        assertEquals("上方与下方摆法也应一致：$runs", runs[0], runs[2], 1.0f)
    }

    @Test
    fun `arrow stops at the line box edge instead of the glyph edge`() {
        // 引线规则第 9 条：引线和箭头画到**行盒边框**为止，不得侵入行盒内部。
        // 行盒上下一共比字多出 10px，箭头要停在行盒下边 150，而不是字的下边 140。
        val bubble = rect(140f, 220f, 420f, 260f)
        val glyph = rect(260f, 100f, 300f, 140f)
        val lineBox = rect(0f, 90f, 600f, 150f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(glyph),
            lineBoxes = listOf(lineBox),
            side = NoteSide.BELOW_RIGHT,
        )
        assertTrue("应画得出箭头", arrow != null)
        val tip = arrowPoints(arrow!!).last()
        assertEquals("箭头停在行盒下边", 150f, tip.y, 0.01f)
        assertTrue("横向仍落在末字附近，实际 x=${tip.x}", tip.x in 260f..300f)
    }

    @Test
    fun `underline note enters the line box but stops outside the underline`() {
        // 2026-10-28 用户定口：划线标注的箭头可以进行盒，但不得触及下划线或墨迹。
        // 行盒下边在 170，下划线在 144~148；箭头应停在 150（下划线外 2px），不再退到 170。
        val bubble = rect(140f, 220f, 420f, 260f)
        val glyph = rect(260f, 100f, 300f, 140f)
        val lineBox = rect(0f, 90f, 600f, 170f)
        val underline = rect(260f, 144f, 300f, 148f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(glyph),
            lineBoxes = listOf(lineBox),
            side = NoteSide.BELOW_RIGHT,
            rowBoxEntry = true,
            underlineBands = listOf(underline),
        )
        assertTrue("应画得出箭头", arrow != null)
        val tip = arrowPoints(arrow!!).last()
        assertEquals("箭头停在下划线外侧", 150f, tip.y, 0.01f)
        assertTrue("箭头应已进入行盒：y=${tip.y}", tip.y < lineBox.bottom)
    }

    @Test
    fun `underline note stops below the line even when the line is outside the line box`() {
        // 行高很紧时划线会画到行盒下边之外：箭头必须停在线下，不能为了「留在行盒里」压到线上。
        val bubble = rect(140f, 220f, 420f, 260f)
        val glyph = rect(260f, 100f, 300f, 140f)
        val lineBox = rect(0f, 90f, 600f, 145f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(glyph),
            lineBoxes = listOf(lineBox),
            side = NoteSide.BELOW_RIGHT,
            rowBoxEntry = true,
            underlineBands = listOf(rect(260f, 144f, 300f, 148f)),
        )
        assertTrue("应画得出箭头", arrow != null)
        val tip = arrowPoints(arrow!!).last()
        assertEquals("箭头停在线下 2px", 150f, tip.y, 0.01f)
        assertTrue("宁可停在行盒外，也不压线：y=${tip.y}", tip.y > lineBox.bottom)
    }

    @Test
    fun `underline note ignores another line's underline at a different x`() {
        // 真机 id=331：目标在末行，上一行选区末端的波浪线纵向距离落在行高容差内、
        // 横向却隔着整行。旧过滤只看 y，把别人的线并进禁触带，箭头被拉停在上一行线上。
        // 只认与目标字横向相交的划线，箭头应回到目标字顶外侧 2px。
        val glyph = rect(260f, 200f, 300f, 240f)
        val lineBox = rect(0f, 190f, 600f, 258f)
        val ownUnderline = rect(260f, 244f, 300f, 248f)
        val otherLineUnderline = rect(500f, 176f, 600f, 186f)
        val arrow = routeNoteArrow(
            bubble = rect(140f, 20f, 420f, 60f),
            inkRects = listOf(glyph),
            lineBoxes = listOf(lineBox),
            side = NoteSide.ABOVE_RIGHT,
            rowBoxEntry = true,
            underlineBands = listOf(ownUnderline, otherLineUnderline),
        )
        assertTrue("应画得出箭头", arrow != null)
        val tip = arrowPoints(arrow!!).last()
        assertEquals("箭头停在目标字顶外侧，不被别处的划线拉走", 198f, tip.y, 0.01f)
    }

    @Test
    fun `underline note from above stops just over the ink`() {
        // 从上往下进：只避开墨迹（下划线在字下方，不挡上面），停在字顶外 2px = 98。
        val bubble = rect(140f, 20f, 420f, 60f)
        val glyph = rect(260f, 100f, 300f, 140f)
        val lineBox = rect(0f, 90f, 600f, 170f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(glyph),
            lineBoxes = listOf(lineBox),
            side = NoteSide.ABOVE_RIGHT,
            rowBoxEntry = true,
            underlineBands = listOf(rect(260f, 144f, 300f, 148f)),
        )
        assertTrue("应画得出箭头", arrow != null)
        val tip = arrowPoints(arrow!!).last()
        assertEquals("箭头停在字顶外侧", 98f, tip.y, 0.01f)
        assertTrue("箭头应已进入行盒：y=${tip.y}", tip.y > lineBox.top)
    }

    @Test
    fun `corner note with bubble bottom sunk into the ink row still draws the corner L`() {
        // 真机 id=320「多小？」：角位 2px 竖缝从行盒量，框底沉进墨迹行 1px。旧守卫只认
        // 「框底严格在墨迹顶上方」，目标被跳过、角位 L 交兜底画成横戳 / 直穿（违第 2 / 9 条）。
        // 现在：横 stub 从框侧边中点出、竖段停在线墨迹顶外 2px（规则第 2 / 9 条）。
        val small = rect(1433f, 1964f, 1481f, 2005f)
        val mid = rect(1481f, 1964f, 1529f, 2005f)
        val big = rect(1529f, 1964f, 1577f, 2005f)
        val band = rect(1433f, 2008f, 1576f, 2012f)
        val rowGlyphs = listOf(
            rect(1290f, 1964f, 1338f, 2005f),
            rect(1338f, 1964f, 1386f, 2005f),
            rect(1386f, 1964f, 1433f, 2005f),
            small, mid, big,
            rect(1577f, 1964f, 1625f, 2005f),
            rect(1625f, 1964f, 1673f, 2005f),
        )
        val arrow = routeNoteArrow(
            bubble = rect(1490f, 1906f, 1602f, 1965f),
            inkRects = listOf(small, mid, big),
            glyphs = rowGlyphs,
            lineH = 57f,
            side = NoteSide.ABOVE_RIGHT,
            lineBoxes = listOf(rect(0f, 1962f, 1840f, 2013f)),
            targetInk = listOf(small, mid, big),
            rowBoxEntry = true,
            underlineBands = listOf(band),
            pageLines = listOf(band),
            cornerInk = listOf(small, mid, big),
            marginSide = 0,
            bubbleSolid = false,
            halfGap = 14f,
            noteLines = 1,
        )
        assertTrue("应画得出箭头：$arrow", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("横 stub 从框侧边出：$pts", 1490f, pts[0].x, 0.01f)
        assertEquals("竖段停在线墨迹顶外 2px：$pts", 1962f, pts.last().y, 0.01f)
        assertTrue("落点在框横向范围外：$pts", pts.last().x < 1490f)
    }

    @Test
    fun `highlight note still stops at the line box edge even with underline geometry`() {
        // 高亮标注没有「进行盒」的许可：即使传进来划线几何，也必须停在行盒边框上。
        val bubble = rect(140f, 220f, 420f, 260f)
        val glyph = rect(260f, 100f, 300f, 140f)
        val lineBox = rect(0f, 90f, 600f, 170f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(glyph),
            lineBoxes = listOf(lineBox),
            side = NoteSide.BELOW_RIGHT,
            underlineBands = listOf(rect(260f, 144f, 300f, 148f)),
        )
        assertTrue("应画得出箭头", arrow != null)
        val tip = arrowPoints(arrow!!).last()
        assertEquals("高亮标注仍停在行盒下边", 170f, tip.y, 0.01f)
    }

    @Test
    fun `highlight leader stops under the highlight band instead of running along it`() {
        // 真机 313（2026-12-07）：高亮选区带 (806.6,1134)-(1260.6,1202)，行框下边只到 1199.2，
        // 比高亮底色高两个多像素。竖进端点按行框量时那一点其实还在底色里，干净的 L 被判成
        // 「扎进自己的选区」，最后画出一条 285px 的横线贴着粉色底边走、带箭头压在底色上
        // （规则第 12 条明令不许）。端点要取行框与选区墨迹的**并集**，停在底色下边。
        val band = rect(806.6f, 1134f, 1260.6f, 1202f)
        val rowB = rect(125f, 1131.2f, 1260.6f, 1199.2f)
        val rowC = rect(125f, 1199.2f, 664f, 1267.2f)
        val glyphs = buildList {
            var x = 125f
            while (x < rowB.right) {
                add(rect(x, rowB.top, min(x + 39.3f, rowB.right), rowB.bottom))
                x += 41.27f
            }
            x = 125f
            while (x < rowC.right) {
                add(rect(x, rowC.top + 18.8f, min(x + 39.3f, rowC.right), rowC.bottom - 9.2f))
                x += 41.27f
            }
        }
        val bubble = rect(956f, 1204f, 1618.9f, 1262.7f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(band),
            glyphs = glyphs,
            lineH = 58.65f,
            side = NoteSide.BELOW_RIGHT,
            lineBoxes = listOf(rowB, rowC),
            targetInk = listOf(band),
            cornerInk = listOf(band),
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("竖段停在高亮带下边", 1202f, pts.last().y, 0.5f)
        assertTrue("落点要在选区的收角带里：$pts", pts.last().x in band.left..band.right)
        val trace = if (arrow is NoteArrow.Curve) {
            (0..12).map { curveAt(arrow, it / 12f) }
        } else {
            pts
        }
        for ((a, b) in trace.zipWithNext()) {
            val overlapY = min(max(a.y, b.y), band.bottom) - max(min(a.y, b.y), band.top)
            val overlapX = min(max(a.x, b.x), band.right) - max(min(a.x, b.x), band.left)
            assertTrue("任一段都不得压在高亮底色上：$pts", !(overlapY > 0.01f && overlapX > 0.01f))
        }
    }

    @Test
    fun `underline note entering from above still stops at the ink edge`() {
        // 下划线在字下方、够不着：引线不必为了那条线再往外让（那样只会把箭头推远）。
        // 2026-12-25 起左右侧只画竖横竖（旧⑤横线作废）：走廊在行盒上方时完整竖横竖、
        // 竖着进字顶上边（noTouch 2px），下划线在字下方、根本碰不到。
        val bubble = rect(340f, 100f, 620f, 140f)
        val glyph = rect(260f, 100f, 300f, 140f)
        val lineBox = rect(0f, 90f, 600f, 170f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(glyph),
            lineBoxes = listOf(lineBox),
            side = NoteSide.RIGHT,
            rowBoxEntry = true,
            underlineBands = listOf(rect(260f, 144f, 300f, 148f)),
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("竖 + 横 + 竖：$pts", 4, pts.size)
        assertTrue("首段竖着出框：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertTrue("起点落在框顶：$pts", abs(pts[0].y - bubble.top) < 0.01f)
        assertTrue("末段竖着进字：$pts", abs(pts[2].x - pts[3].x) < 0.01f)
        val tip = pts.last()
        assertTrue("箭头停在字墨迹上边外 2px：$tip", tip.y in (glyph.top - 2.5f)..(glyph.top + 0.01f))
        assertTrue("箭头落在字竖带里：$tip", tip.x in glyph.left..glyph.right)
        assertTrue("没为下划线让位（下划线在字下方 144..148）：$tip", tip.y < 144f)
    }

    @Test
    fun `a below note threads past another bubble without jogging for the half em inset`() {
        // 真机「讨论」（2026-10-28）：正下方的批注，竖线本来一条直线就到；但通道被左边
        // 另一条批注的框占到只差 2px，入口又被「离四角 0.5em」推到选区右边，于是为了
        // 让出口和入口对齐，来回折了两下（横移 7px 的 Z）。规则第 4 条是「尽量」，
        // 第 1 / 6 条要的是直线、段越少越好 ⇒ 入口突破那 6px，走一条竖线。
        val ink = listOf(rect(1323f, 1640f, 1365f, 1681f), rect(1369f, 1640f, 1412f, 1681f))
        val neighbour = rect(788f, 1750f, 1396f, 1796f)
        val arrow = routeNoteArrow(
            bubble = rect(788f, 1803f, 1823f, 1895f),
            inkRects = ink,
            lineBoxes = listOf(rect(0f, 1653f, 1920f, 1696f)),
            targetInk = ink,
            otherBubbles = listOf(neighbour),
            lineH = 43f,
            side = NoteSide.BELOW,
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("一条竖线就到，不该为凑半个字折成三段：$pts", 2, pts.size)
        assertTrue("竖线要走在邻框右边那条缝里：x=${pts.first().x}", pts.first().x >= 1396f)
    }

    @Test
    fun `a below note starts in the gap beside the neighbour bubble instead of looping round its own edge`() {
        // 真机「讨论」（2026-10-30，1780 宽的平板）：正下方的批注框横跨整行（330..1784），
        // 引线本来顺着 1545（左边那条批注框的右边 + 2px）就能上去，却从 1756（框右边内缩
        // 半个字）出去，贴着框底横移两百多像素再绕回「讨论」，又长又难看。
        // 两处原因：①出口候选按「离入口近」排，紧挨入口的那一串字边（入口那一行自己的字）
        // 全排前面，可它们竖不上去——正下方那条批注框横在中间；真正能走的 1545 离入口远，
        // 被六个名额截掉；②末折 6px 会被第 11 条删掉，择优却按模板折数算，
        // 于是「多一折但近一半」的 1545 输给「少一折但绕远」的 1756。
        // 改完以后：起点取最近的空白，而且离邻框的右边留出四分之一字的余量（不贴着框边抹过去，
        // 2026-10-30 用户：「可以距离其他批注框稍远一点」），引线只剩「竖 + 横」两段。
        val ink = listOf(rect(1321f, 1640f, 1365f, 1682f), rect(1369f, 1640f, 1412f, 1682f))
        // 上下几整行的逐字墨迹：真机上入口附近有几十个字，每个字贡献两条「贴字边」的出口坐标，
        // 6 / 12 个名额就是这样被占满的（这些字自己并不挡路，只是把候选挤掉）。
        // 位置照抄真机那一页：入口上方两行铺满整行，下方那行只到 x≈760（再往右是空白，
        // 引线正是从那片空白里上去的）。
        val crowd = buildList {
            for (i in 0 until 40) {
                val x = 220f + i * 44f
                if (x > 1700f) break
                add(rect(x, 1571f, x + 42f, 1613f))
                // 入口那一行在「讨论」这一段是空的（那是这条批注自己的字，不是障碍）
                if (x <= 1310f || x >= 1450f) add(rect(x, 1641f, x + 42f, 1682f))
                if (x <= 720f) add(rect(x, 1709f, x + 42f, 1751f))
            }
        }
        val bubble = rect(330f, 1819f, 1784f, 1932f)
        val others = listOf(
            rect(1238f, 1697f, 1430f, 1754f),
            rect(916f, 1697f, 1108f, 1754f),
            rect(796f, 1755f, 1543f, 1814f),
        )
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = ink,
            glyphs = crowd + ink,
            otherBubbles = others,
            lineH = 56f,
            side = NoteSide.BELOW,
            lineBoxes = listOf(rect(0f, 1653f, 1840f, 1696f)),
            targetInk = ink,
            rowBoxEntry = true,
            underlineBands = listOf(rect(1321f, 1685f, 1412f, 1688f)),
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        // 邻框（左边那条批注框）的右边是 1543，行高 56 ⇒ 余量 14px。
        val clear = 56f * 0.25f
        assertEquals("起点落在邻框右边留出余量的那条竖线上：$pts", 1543f + clear, pts.first().x, 1f)
        assertEquals("从框朝正文的那条边（上边）竖着出去", bubble.top, pts.first().y, 0.01f)
        // 正下 / 正上的末段一律竖着收尾（2026-12-07 用户定口）：竖段只剩几像素也照画，
        // 不再按第 11 条省掉（省掉就成了横线戳在字边上，看不出上下关系）。
        assertEquals("竖 + 横 + 最后那截竖段：$pts", 4, pts.size)
        assertTrue("整条引线不往右绕：$pts", pts.all { it.x <= 1543f + clear + 1f })
        assertEquals("最后一段是竖线：$pts", pts[pts.size - 2].x, pts.last().x, 0.01f)
        assertTrue("末端落在「讨论」的横向范围里：$pts", pts.last().x in 1321f..1412f)
        // 划线标注：竖着停在「墨迹 + 划线」这条禁触带的下缘外 2px，不压在下划线上。
        assertEquals("箭头停在划线下方 2px", 1688f + 2f, pts.last().y, 1f)
    }

    @Test
    fun `a diagonal leader drops the tail when the vertical is too short for an arrow`() {
        // 2026-12-08 用户定口：末折短到画不下箭头时先改画 1/4 横向椭圆弧（箭头顺着弧斜指原文）；
        // 这里的圆弧会压到字，退回「省掉末折」的兜底——箭头落在横段末端、方向随横段。
        // 真机「函数体」就是这么一根贴着波浪线的横线，末折 1px、箭头 0.9px，读者只看见线没有箭头。
        val glyph = rect(200f, 140f, 240f, 180f)
        val bubble = rect(320f, 185f, 420f, 193f)
        val arrow = routeNoteArrow(bubble, listOf(glyph), side = NoteSide.BELOW_RIGHT)
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertEquals("圆弧压到字、退回省末折，只剩横段：$pts", 2, pts.size)
        val tip = pts.last()
        assertEquals("横段在框侧边的中线上横着走", pts[0].y, tip.y, 0.01f)
        // 横着收尾时停在最近那条边框外，不伸到选区上方（否则箭头叠在选区底色上看不清）。
        assertEquals("停在该字右边框外 2px：x=${tip.x}", 240f + 2f, tip.x, 0.01f)
        // 箭头两臂夹在末段以内（规则 5 / 6）：横段 100px，臂长按 5dp、半宽 2.4dp 画得出来。
        val (_, half) = noteArrowHead(tip, pts[pts.size - 2], headPx = 5f, halfPx = 2.4f)
        assertTrue("箭头要画得出来：半宽 $half", half > 1f)
    }

    @Test
    fun `an underline note at a corner drops the tail when it cannot hold an arrow`() {
        // 下划线标注的箭头要进到行盒里、停在划线下缘外 2px，竖段因此比高亮短一截。
        // 2026-12-08 用户定口：末折短到画不下箭头时先改画 1/4 横向椭圆弧（箭头顺弧斜指原文）；
        // 这里的圆弧会压到字，退回「省掉末折」的兜底——箭头落在横段末端。
        for (bodyEm in listOf(28f, 32f, 36f, 40f, 48f)) {
            val noteEm = bodyEm * NOTE_BUBBLE_FONT_RATIO
            val noteLineH = noteEm * NOTE_BUBBLE_LINE_RATIO
            val baseline = 140f
            val glyph = rect(260f, baseline - bodyEm * 0.85f, 300f, baseline)
            val lineBox = rect(0f, baseline - bodyEm, 600f, baseline + bodyEm * 0.6f)
            val underline = rect(
                260f, baseline + bodyEm * 0.16f, 300f, baseline + bodyEm * 0.24f,
            )
            val bubbleTop = glyph.bottom + 2f
            val arrow = routeNoteArrow(
                bubble = rect(306f, bubbleTop, 406f, bubbleTop + noteLineH),
                inkRects = listOf(glyph),
                lineBoxes = listOf(lineBox),
                lineH = noteLineH,
                side = NoteSide.BELOW_RIGHT,
                rowBoxEntry = true,
                underlineBands = listOf(underline),
            )
            assertTrue("正文 ${bodyEm}px：应画得出箭头", arrow != null)
            val pts = arrowPoints(arrow!!)
            val tip = pts.last()
            if (pts.size >= 3 || arrow is NoteArrow.Curve) {
                // 竖段够长（这一档字号下画得下箭头）：照旧是 L，箭头停在下划线外 2px。
                assertEquals(
                    "正文 ${bodyEm}px：箭头停在下划线外 2px",
                    underline.bottom + 2f, tip.y, 0.01f,
                )
            } else {
                // 竖段画不下箭头：省掉末折，箭头沿横段指，横段仍在行盒顶上那条缝里。
                assertEquals("正文 ${bodyEm}px：只剩横段：$pts", 2, pts.size)
                assertEquals("正文 ${bodyEm}px：横段横着走", pts[0].y, tip.y, 0.01f)
            }
        }
    }

    @Test
    fun `a diagonal note gets an L shaped leader and a side note a vhv`() {
        // 引线规则第 1 / 2 条：上下左右摆法优先单线段，斜向摆法优先 L 形两段折线。
        val glyph = rect(200f, 140f, 240f, 180f)
        val diagonal = routeNoteArrow(
            bubble = rect(320f, 60f, 420f, 100f),
            inkRects = listOf(glyph),
            side = NoteSide.ABOVE_RIGHT,
        )
        assertTrue(
            "斜向摆法应是弧线（交错位）或 L 形：$diagonal",
            diagonal is NoteArrow.Elbow || diagonal is NoteArrow.Curve,
        )
        assertTrue("两端要接住：$diagonal", arrowPoints(diagonal!!).size >= 2)
        val straight = routeNoteArrow(
            bubble = rect(320f, 140f, 420f, 180f),
            inkRects = listOf(glyph),
            side = NoteSide.RIGHT,
        )
        // 2026-12-25 起正右同行批注只画竖横竖（旧⑤横线作废）：本几何没有真缝可走
        //（走廊贴框边成影子、≤2px 不走）→ 枚举兜底画一条直线；有真缝时才画①'。
        assertTrue("正右摆法无真缝时兜底直线：$straight", straight is NoteArrow.Straight)
        val spts = arrowPoints(straight!!)
        assertEquals("直线两个点：$spts", 2, spts.size)
        assertEquals("起点落在框的左边：$spts", 320f, spts[0].x, 0.01f)
        assertEquals("终点落在字的右边：$spts", glyph.right, spts[1].x, 0.01f)
    }

    @Test
    fun `a diagonal leader leaves from the box side even when the gap is wide`() {
        // 2026-10-27 用户定口：斜向画 L 是**约定**，不是「末段短到画不下才改道」的兜底。
        // 框离得远、末段够长时，路由器本来会从框底竖着出去再折（Z 形）；这里必须仍然
        // 从框的**侧边**横着出去，沿错开的那一个字走到选区角外侧，再竖着进字上。
        val glyph = rect(100f, 100f, 140f, 140f)
        val bubble = rect(300f, 20f, 400f, 60f)
        val arrow = routeNoteArrow(bubble, listOf(glyph), side = NoteSide.ABOVE_RIGHT)
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        assertTrue("斜向是弧线（交错位）或折线：$arrow", arrow is NoteArrow.Curve || arrow is NoteArrow.Elbow)
        assertEquals("从框的侧边出去，不是框底：$pts", bubble.left, pts[0].x, 0.01f)
        assertTrue(
            "起点落在框边内部、避开角点：$pts",
            pts[0].y > bubble.top + 0.01f && pts[0].y < bubble.bottom - 0.01f,
        )
        assertEquals("末端落在首字中心那一列", 120f, pts.last().x, 0.5f)
        assertEquals("末端接住字的上边", glyph.top, pts.last().y, 0.01f)
    }

    @Test
    fun `leader endpoints keep half an em away from the corners`() {
        // 引线规则第 4 条：起点与箭头末端不要画在框和文字选区的四个角点上，
        // 至少应向内偏移 0.5em。字高就是 1em，所以一个字的竖边只剩中点可用。
        val bubble = rect(400f, 100f, 500f, 200f)
        val glyph = rect(100f, 100f, 300f, 140f)
        val em = 40f
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(glyph),
            lineH = em,
            side = NoteSide.RIGHT,
        )
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        val start = pts.first()
        val end = pts.last()
        // 2026-12-25 起正右走竖横竖（旧⑤横线作废）：走廊够长就完整竖横竖、竖着进字顶上边。
        // 两端仍落在框 / 选区的侧边上、离上下角 0.5em（规则第 4 条不变）。
        assertEquals("起点落在框的上边", bubble.top, start.y, 0.01f)
        assertEquals("起点 x 离左角 0.5em", bubble.left + em * 0.5f, start.x, 0.5f)
        assertTrue("末端从选区上边进、离右角 0.5em：$end",
            end.y <= glyph.top + 0.01f && end.x in (glyph.right - em)..glyph.right)
        assertTrue("起点不该贴着框的角：$start", !hugsCorner(start, bubble, em))
        assertTrue("末端不该贴着选区的角：$end", !hugsCorner(end, glyph, em))
    }

    /** 这个端点是不是「贴着某个角」（落在边上、且离最近的角不到 0.5em）。 */
    private fun hugsCorner(p: Offset, r: Rect, em: Float): Boolean {
        val half = em * 0.5f - 0.01f
        val onVerticalEdge = abs(p.x - r.left) < 0.01f || abs(p.x - r.right) < 0.01f
        val onHorizontalEdge = abs(p.y - r.top) < 0.01f || abs(p.y - r.bottom) < 0.01f
        val nearY = min(abs(p.y - r.top), abs(p.y - r.bottom)) < half
        val nearX = min(abs(p.x - r.left), abs(p.x - r.right)) < half
        return (onVerticalEdge && nearY) || (onHorizontalEdge && nearX)
    }

    @Test
    fun `above-right beats below within the same ring and line count`() {
        // 同一环、同样不折行时，右上压过正下（2026-10-27 方向顺序
        // 「右上 → 右下 → 左上 → 左下 → 正右 → 正左 → 正上 → 正下」）。
        fun candidate(side: NoteSide, ring: Int, left: Float) = NoteCandidate(
            annotationId = 1,
            rect = rect(left, 0f, left + 60f, 24f),
            freeRect = rect(0f, 0f, 700f, 800f),
            lines = 1,
            complete = true,
            shownChars = 4,
            fixedSide = side,
            ring = ring,
            distance = 0f,
        )
        val aboveRight = candidate(NoteSide.ABOVE_RIGHT, 1, 100f)
        val below = candidate(NoteSide.BELOW, 1, 40f)
        val ordered = listOf(aboveRight, below).sortedWith(notePlacementOrder())
        assertEquals("右上应排在正下之前", NoteSide.ABOVE_RIGHT, ordered.first().side)
    }

    @Test
    fun `arrow is still drawn when every route is blocked`() {
        // 一堵墙横在中间：三种折线全撞上，也要按「穿得最少」照样画，不能留空。
        val arrow = routeNoteArrow(
            bubble = rect(0f, 0f, 100f, 40f),
            inkRects = listOf(rect(300f, 0f, 400f, 40f)),
            solids = listOf(rect(150f, -100f, 160f, 300f)),
        )
        assertTrue("除小图标外箭头必画，实际=$arrow", arrow != null)
    }

    @Test
    fun `arrow does not treat its own ink as an obstacle`() {
        // 锚点自己的墨迹当然不能挡住指向它的箭头。
        val ink = rect(300f, 0f, 400f, 40f)
        val arrow = routeNoteArrow(
            bubble = rect(0f, 0f, 100f, 40f),
            inkRects = listOf(ink),
            glyphs = listOf(ink),
        )
        assertTrue("应画得出箭头", arrow != null)
        // 2026-12-12 起正左走竖横竖；自己的墨迹不算障碍 ⇒ 箭头照样落到字的上边。
        val tip = arrowPoints(arrow!!).last()
        assertTrue("箭头落在自己的墨迹上：$tip", tip.x in ink.left..ink.right && tip.y in ink.top..ink.bottom)
    }

    @Test
    fun `arrow is drawn even when the bubble nearly touches the ink`() {
        // 2026-12-12 用户定口：删掉「贴住原文就不画线」的兜底，引线一律要画；
        // 布点不会再产出贴住墨迹的框（正上 / 正下留不满 1rem 的格子直接淘汰）。
        val arrow = routeNoteArrow(
            bubble = rect(0f, 0f, 100f, 40f),
            inkRects = listOf(rect(100.4f, 0f, 200f, 40f)),
        )
        assertTrue("贴着墨迹也要画出箭头，实际=$arrow", arrow != null)
    }

    @Test
    fun `arrow routing is deterministic`() {
        val glyphs = listOf(rect(150f, 10f, 250f, 30f), rect(150f, 110f, 250f, 130f))
        fun run() = routeNoteArrow(
            bubble = rect(0f, 0f, 100f, 40f),
            inkRects = listOf(rect(300f, 100f, 400f, 140f)),
            glyphs = glyphs,
        )
        assertEquals(run(), run())
    }

    @Test
    fun `tall narrow blank is tried when the wide one is only one line high`() {
        // 右侧同时有「宽但只有一行高」与「窄而很高」两块空白：宽的那块只能截断，
        // 窄的能折行读出整句。两个候选都要进列表，分配时整句优先选中窄的那块。
        val anchor = rect(0f, 100f, 200f, 140f)
        val text = "这条批注需要折成好几行才能完整读出而且字数还要更多一些"
        val wide = rect(200f, 100f, 600f, 120f)
        val tall = rect(220f, 100f, 320f, 400f)
        val list = candidates(
            note = noteInk(1, listOf(anchor), text = text),
            freeRects = listOf(wide, tall),
        )
        assertTrue("宽的空白应产出截断候选，实际=$list", list.any { !it.complete })
        val full = list.firstOrNull { it.complete }
        assertTrue("窄而高的空白应产出整句候选，实际=$list", full != null)
        assertTrue("整句候选应落在窄空白里，实际=${full!!.rect}", full.rect.width <= 101f)
        assertTrue("整句候选应有多行，实际 lines=${full.lines}", full.lines > 1)
    }

    @Test
    fun `long note below its text points at the end of the selection`() {
        // 批注比所选文字长、又紧贴下方：右下角不用避让，贴着本行放；
        // 引线最短优先——能直线就直线，终点落在所选文字**末端**的下边（不是左端的起点）。
        val row0 = rect(0f, 0f, 600f, 20f)
        val anchor = rect(40f, 0f, 80f, 20f)
        val row1 = rect(0f, 100f, 600f, 120f)
        val lines = listOf(
            NoteTextLine(rect = row0, blockId = 0, index = 0),
            NoteTextLine(rect = row1, blockId = 0, index = 1),
        )
        val b = place(
            notes = listOf(noteInk(1, listOf(anchor), "这条批注明显比选中的文字长很多")),
            textInk = listOf(row0, row1),
            textLines = lines,
            contentRight = 600f,
            pageRight = 600f,
            contentBottom = 400f,
            pageBottom = 400f,
        ).single()
        assertEquals("能一行放下就贴着本行放", 1, b.maxLines)
        // 新口径（§1）：同一块的两条行之间是行距，不单独建区；下方最近的区是下一行下面的
        // 段间距，所以框落到第二行下方——仍贴着自己的选区，不压正文。
        assertTrue("应落在第二行下方（行距不是区）：实际 top=${b.topPx}", b.topPx >= row1.bottom - 0.5f)
        assertTrue(
            "框不压两行正文：${boxOf(b)}",
            !boxOf(b).overlaps(row0) && !boxOf(b).overlaps(row1),
        )
        val arrow = b.arrow
        assertTrue("应画得出箭头", arrow != null)
        val pts = arrowPoints(arrow!!)
        if (arrow !is NoteArrow.Curve) {
            for (i in 1 until pts.size) {
                val a = pts[i - 1]
                val c = pts[i]
                assertTrue("引线必须横平竖直：$a → $c", abs(a.x - c.x) < 0.01f || abs(a.y - c.y) < 0.01f)
            }
        }
        val end = pts.last()
        assertEquals("末段要落在文字下边", anchor.bottom, end.y)
        // 引线规则第 4 条：末端落在所选文字的边上。2026-10-25 用户定口后斜向只偏一个字，
        // 短选区的框会压住选区一段，此时引线就近从框的左边进来，落点仍在**选区范围内**、
        // 不再要求贴住右角——绕到右角反而是多走一截。
        assertTrue(
            "终点要落在所选文字下面：actual x=${end.x}，选区 ${anchor.left}..${anchor.right}",
            end.x >= anchor.left - 0.5f && end.x <= anchor.right + 0.5f,
        )
    }

    @Test
    fun `complete margin candidate beats a nearby truncated sliver`() {
        // 锚点右侧只有一条能读出 5 个字的窄缝；远处页边距能放下整句。
        // 新口径：整句可读压过就近。
        val anchor = rect(0f, 100f, 200f, 140f)
        val text = "为什么有时显示"
        val slit = rect(200f, 100f, 296f, 125f)
        // 页边距在 2u 外（参考 §1.1 的 6u 交界）：整句仍该压过近处截断。
        val margin = rect(230f, 0f, 330f, 800f)
        val list = candidates(
            note = noteInk(1, listOf(anchor), text = text),
            freeRects = listOf(slit, margin),
        )
        assertTrue("窄缝的截断候选也应在列表里，实际=$list", list.any { !it.complete })
        // 排序里近处的折叠候选排在前面，但分配只认整句候选：整句候选必须存在且落在页边距。
        // 规则 5 的顺序里右上在右下之前，所以这里拿到的是右上。
        val best = list.first { it.complete }
        assertEquals(NoteSide.ABOVE_RIGHT, best.side)
        assertTrue("应落在页边距，实际 ${best.rect}", best.rect.left >= 200f)
    }

    @Test
    fun `narrow slit keeps a folded candidate down to one character`() {
        // 规则第 11 条：空间不够就折叠，最多折到一个字 + 省略号；只有连一个字都放不下才没有候选。
        val anchor = rect(0f, 100f, 200f, 140f)
        val slit = rect(200f, 100f, 240f, 125f)
        val list = candidates(note = noteInk(1, listOf(anchor), text = "用几章来"), freeRects = listOf(slit))
        assertTrue("窄缝也要留着折叠候选，实际=$list", list.isNotEmpty())
        assertTrue("折叠候选一定不是整句", list.none { it.complete })
        assertTrue("折叠后至少留一个字", list.all { it.shownChars >= 1 })
        // 宽度连一个字都放不下时，才真的没有候选。
        val tooTight = candidates(
            note = noteInk(1, listOf(anchor), text = "用几章来"),
            freeRects = listOf(rect(200f, 100f, 210f, 125f)),
        )
        assertTrue("连一个字都放不下就不该有候选，实际=$tooTight", tooTight.isEmpty())
    }

    @Test
    fun `short note is not truncated when the blank fits it`() {
        val anchor = rect(0f, 0f, 200f, 40f)
        val list = candidates(
            note = noteInk(1, listOf(anchor), text = "交换"),
            freeRects = listOf(rect(0f, 40f, 600f, 120f)),
        )
        val best = list.first()
        assertTrue(best.complete)
        assertEquals(1, best.lines)
        assertTrue("短批注不该带省略号，实际 width=${best.rect.width}", best.rect.width >= noteFont * 2f)
    }


    @Test
    fun `the side blank beside the row beats the next line`() {
        // 新口径（§3.2）：侧位永远优先。本行左侧那条页边距能放下，就先落在**本行**行带里，
        // 不再为了「下一行更近」把引线拉下去。
        val first = rect(100f, 0f, 400f, 40f)
        val second = rect(100f, 100f, 400f, 140f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(first), "交换")),
            textInk = listOf(first, second),
            contentLeft = 100f,
            contentRight = 400f,
            pageRight = 400f,
        )
        val b = bubbles.single()
        assertTrue(
            "侧位先占：框要在本行左侧的页边距里，实际 left=${b.leftPx} top=${b.topPx}",
            boxOf(b).right <= first.left + 0.5f,
        )
        assertTrue(
            "框落在本行行带里（行间距算进带高）：top=${b.topPx}",
            b.topPx < first.bottom + noteLine,
        )
        assertTrue("整句要读完：$b", !b.compact)
        assertTrue(
            "不压正文：${boxOf(b)}",
            !boxOf(b).overlaps(first) && !boxOf(b).overlaps(second),
        )
    }

    @Test
    fun `same paragraph left beats the adjacent paragraph`() {
        // 本段右侧 / 下方都被图挡住，只剩本段左侧；下一段下方虽然也有空白，但那是第 9 步。
        val row1 = rect(100f, 0f, 300f, 40f)
        val row2 = rect(100f, 40f, 300f, 80f)
        val nextBlock = rect(100f, 205f, 300f, 245f)
        val figure = rect(0f, 85f, 400f, 200f)
        val lines = listOf(
            NoteTextLine(row1, blockId = 0, index = 0),
            NoteTextLine(row2, blockId = 0, index = 1),
            NoteTextLine(nextBlock, blockId = 1, index = 2),
        )
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(row2), "交换")),
            textInk = listOf(row1, row2, nextBlock),
            figures = listOf(figure),
            contentLeft = 100f,
            contentRight = 300f,
            pageRight = 300f,
            textLines = lines,
        )
        val b = bubbles.single()
        assertTrue("本段左侧应压过相邻段：$b", !b.compact && b.leftPx < 100f)
    }

    @Test
    fun `small icon keeps the fixed size`() {
        // 兜底小图标：固定 16.5 号（宽 1em、高 0.64em）；热区另行放大，不改视觉尺寸。
        val anchor = rect(0f, 0f, 600f, 40f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor))),
            textInk = listOf(anchor, rect(0f, 40f, 600f, 80f)),
            contentBottom = 80f,
            pageRight = 604f,
        )
        val b = bubbles.single()
        assertTrue("应退成小椭圆：$b", b.compact)
        assertEquals(NOTE_ICON_FONT_DP, b.widthPx, 0.01f)
        assertEquals(NOTE_ICON_FONT_DP * 0.64f, b.heightPx, 0.01f)
    }

    /** 小图标是固定大小的记号：批注字号被拖大拖小，图标尺寸一律不动。 */
    @Test
    fun `small icon size ignores the note font size`() {
        val anchor = rect(0f, 0f, 600f, 40f)
        fun sizeAt(notePx: Float): Pair<Float, Float> {
            val b = place(
                notes = listOf(noteInk(1, listOf(anchor))),
                textInk = listOf(anchor, rect(0f, 40f, 600f, 80f)),
                contentBottom = 80f,
                pageRight = 604f,
                fontPx = notePx,
            ).single()
            return b.widthPx to b.heightPx
        }
        val tiny = sizeAt(7f)
        val huge = sizeAt(40f)
        assertEquals(NOTE_ICON_FONT_DP, tiny.first, 0.01f)
        assertEquals(NOTE_ICON_FONT_DP * 0.64f, tiny.second, 0.01f)
        assertEquals("批注字号变了，图标宽度也不该变", tiny.first, huge.first, 0.01f)
        assertEquals("批注字号变了，图标高度也不该变", tiny.second, huge.second, 0.01f)
    }

    /**
     * 折叠态小图标的底色必须是**实色**。
     *
     * 示例高亮色自带 45% 透明度（那是给正文铺底用的）。照原样铺记号，底下的划线 / 正文会透上来，
     * 用户看到的就是「高亮压在图标上面」（2026-11-02 真机）。合成到纸面后与纸上所见一致，
     * 但完全不透明；三点按**合成后**的明暗取色，否则浅底会挑出纸色三点（几乎看不见）。
     */
    @Test
    fun `collapsed icon fill is opaque and dots follow the composited colour`() {
        val paper = 0xFFFFFBF0.toInt()
        val ink = 0xFF222222.toInt()

        val pink = 0x73F48FB1.toInt()
        val fill = noteIconFillArgb(paper, pink)
        assertEquals("底色不能带透明度", 0xFF, (fill ushr 24) and 0xFF)
        assertEquals("合成结果应与 45% 标注色压纸面一致", blendOver(paper, pink, 0x73 / 255f), fill)
        assertEquals("浅粉底配正文墨色", ink, noteIconDotArgb(fill, ink, paper))

        val red = 0xFFE53935.toInt()
        val opaqueFill = noteIconFillArgb(paper, red)
        assertEquals("不透明标注色原样落地", red, opaqueFill)
        assertEquals("深红底配纸色", paper, noteIconDotArgb(opaqueFill, ink, paper))
    }

    @Test
    fun `note text fit reports complete and truncated capacities`() {
        val width = noteFont * 4f
        val complete = noteTextFit("四个字呢", width, noteFont, maxLines = 1)
        assertTrue(complete.complete)
        assertEquals(1, complete.lines)

        val cut = noteTextFit("四个字呢还有后续", width, noteFont, maxLines = 1)
        assertTrue(!cut.complete)
        assertEquals(4, cut.shownChars)
    }

    @Test
    fun `nearer in-content blank beats the farther page margin`() {
        // 同为整句候选：版心内下方那块贴着原文（名次距离 0），压过横向差 400px 的页边距。
        val anchor = rect(0f, 0f, 200f, 40f)
        val inContent = rect(0f, 40f, 600f, 100f)
        val margin = rect(600f, 0f, 700f, 100f)
        val list = candidates(
            note = noteInk(1, listOf(anchor), text = "交换"),
            freeRects = listOf(inContent, margin),
        )
        val best = list.first()
        assertTrue("更近的版心内空白先赢，实际=${best.side}@${best.rect}", best.freeRect == inContent)
        assertTrue("页边距只是偏好，候选仍应都是整句放得下的", list.all { it.complete })
    }

    @Test
    fun `maximal free rects keep the blank that spans staggered cuts`() {
        // 两个错位障碍：四块互斥切分会让跨过切口的大空白消失，MaxRects 仍应保留它。
        val bounds = rect(0f, 0f, 100f, 100f)
        val free = maximalFreeRects(
            bounds = bounds,
            obstacles = listOf(rect(0f, 40f, 60f, 60f), rect(40f, 0f, 100f, 20f)),
            minW = 2f,
            minH = 2f,
        )
        assertTrue("整页下半仍是空白，实际=$free", free.any { it.width >= 99f && it.top >= 59f })
        assertTrue("被两个障碍切过的地方不该丢干净，实际=$free", free.isNotEmpty())
    }

    @Test
    fun `maximal free rects contain no other free rect`() {
        val free = maximalFreeRects(
            bounds = rect(0f, 0f, 200f, 200f),
            obstacles = listOf(
                rect(20f, 30f, 80f, 90f),
                rect(120f, 40f, 180f, 70f),
                rect(30f, 130f, 90f, 170f),
            ),
            minW = 1f,
            minH = 1f,
        )
        for (a in free) {
            for (b in free) {
                if (a == b) continue
                val inside = b.left <= a.left + 0.5f && b.top <= a.top + 0.5f &&
                    b.right >= a.right - 0.5f && b.bottom >= a.bottom - 0.5f
                assertTrue("空闲矩形不该有包含关系：$a 被 $b 包含", !inside)
            }
        }
    }

    @Test
    fun `maximal free rects drop duplicates and keep the page blank`() {
        val free = maximalFreeRects(
            bounds = rect(0f, 0f, 100f, 100f),
            obstacles = listOf(rect(10f, 10f, 20f, 20f), rect(10f, 10f, 20f, 20f)),
            minW = 1f,
            minH = 1f,
        )
        assertEquals(free.size, free.distinct().size)
        // 这个障碍只切出四块极大的空白，不会因为重复障碍再翻倍。
        assertEquals(4, free.size)
    }

    @Test
    fun `maximal free rects drop fragments below the minimum`() {
        val free = maximalFreeRects(
            bounds = rect(0f, 0f, 100f, 100f),
            obstacles = listOf(rect(0f, 0f, 99f, 99f)),
            minW = 5f,
            minH = 5f,
        )
        assertTrue("装不下一个字的碎片应被丢掉，实际=$free", free.all { it.width >= 5f && it.height >= 5f })
    }

    @Test
    fun `free rect cache hits on identical inputs and recomputes on changed obstacles`() {
        FreeRectCache.clear()
        val bounds = rect(0f, 0f, 100f, 100f)
        val obstacles = listOf(rect(10f, 10f, 20f, 20f))
        var computes = 0
        fun compute(b: Rect, obs: List<Rect>, w: Float, h: Float) =
            maximalFreeRects(b, obs, w, h).also { computes++ }

        val first = FreeRectCache.getOrCompute(bounds, obstacles, 1f, 1f) { compute(bounds, obstacles, 1f, 1f) }
        // 同输入再问：命中同一实例，不现算。
        val second = FreeRectCache.getOrCompute(bounds, obstacles, 1f, 1f) { compute(bounds, obstacles, 1f, 1f) }
        assertEquals("命中应复用同一列表", first, second)
        assertEquals("命中不该现算", 1, computes)

        // 结构相等的不同列表实例（改批注文字后重建的障碍表）也算命中。
        val copy = obstacles.map { rect(it.left, it.top, it.right, it.bottom) }
        val third = FreeRectCache.getOrCompute(bounds, copy, 1f, 1f) { compute(bounds, copy, 1f, 1f) }
        assertEquals(first, third)
        assertEquals(1, computes)

        // 障碍变 → 现算；宽高变 → 现算。
        val grown = obstacles + rect(50f, 50f, 60f, 60f)
        val fourth = FreeRectCache.getOrCompute(bounds, grown, 1f, 1f) { compute(bounds, grown, 1f, 1f) }
        assertNotEquals("障碍变了不该复用", first, fourth)
        assertEquals(2, computes)
        // minW=50：宽 10px 的左侧条装不下，应被丢掉——结果与 first 不同。
        val fifth = FreeRectCache.getOrCompute(bounds, obstacles, 50f, 1f) { compute(bounds, obstacles, 50f, 1f) }
        assertNotEquals("最小宽变了不该复用", first, fifth)
        assertEquals(3, computes)
        FreeRectCache.clear()
    }

    @Test
    fun `free rect cache evicts beyond eight pages`() {
        FreeRectCache.clear()
        var computes = 0
        fun key(i: Float): Pair<Rect, List<Rect>> {
            val bounds = rect(0f, 0f, 100f, 100f + i)
            return bounds to listOf(rect(10f, 10f, 20f, 20f))
        }
        fun compute(bounds: Rect, obstacles: List<Rect>) =
            maximalFreeRects(bounds, obstacles, 1f, 1f).also { computes++ }

        // 塞满 8 页后再放第 9 页：最老的（键 0）应被挤掉。
        for (i in 0..8) {
            val (bounds, obstacles) = key(i.toFloat())
            FreeRectCache.getOrCompute(bounds, obstacles, 1f, 1f) { compute(bounds, obstacles) }
        }
        assertEquals("9 页各算一次", 9, computes)
        val (evictedBounds, evictedObstacles) = key(0f)
        FreeRectCache.getOrCompute(evictedBounds, evictedObstacles, 1f, 1f) { compute(evictedBounds, evictedObstacles) }
        assertEquals("被挤掉的老页要重算", 10, computes)
        // 最新的键 8 仍在缓存里。
        val (latestBounds, latestObstacles) = key(8f)
        FreeRectCache.getOrCompute(latestBounds, latestObstacles, 1f, 1f) { compute(latestBounds, latestObstacles) }
        assertEquals("最新一页仍命中", 10, computes)
        FreeRectCache.clear()
    }

    @Test
    fun `width estimate counts wide characters wider`() {
        val wide = estimatedNoteLines("为什么有时显示", widthPx = 100f, fontPx = 14.4f)
        val narrow = estimatedNoteLines("whynot", widthPx = 100f, fontPx = 14.4f)
        assertTrue("中文应比同字数的西文更宽，wide=$wide narrow=$narrow", wide > narrow)
        assertTrue(abs(wide - 2) <= 1)
    }

    /** 旁注样式可脱离正文单独设置字号、字体与留白（批注样式落地时只换这里）。 */
    @Test
    fun `note style overrides font size family and spacing`() {
        val style = NoteStyle(
            fontPx = 28f,
            fontFamily = "serif",
            marginXEm = 0.5f,
            marginYEm = 0.25f,
            sideGapRem = 1f,
            edgeEm = 0.25f,
        )
        val m = NoteMetrics(style, bodyPx = 40f)
        assertEquals(28f, m.em, 0.01f)
        assertEquals(28f * style.lineHeightRatio, m.lineH, 0.01f)
        assertEquals(14f, m.marginX, 0.01f)
        assertEquals(7f, m.marginY, 0.01f)
        assertEquals(40f, m.sideGap, 0.01f)
        assertEquals(7f, m.edge, 0.01f)
        // 同一块空白：字号变大后可用宽变窄，尺寸跟着变（不是写死的比例）。
        val text = "字".repeat(12)
        val def = noteBoxFit(text, NoteMetrics.forBody(20f), maxWidth = 200f, maxHeight = 100f)
        val big = noteBoxFit(text, m, maxWidth = 200f, maxHeight = 100f)
        assertTrue("大字号的框应更宽/更多行：def=${def.width}x${def.lines} big=${big.width}x${big.lines}",
            big.width != def.width || big.lines != def.lines)
    }

    /** 旁注度量：字号、行高、内缩、margin 都从正文主字号推出来。 */
    @Test
    fun `note metrics derive every size from the body font`() {
        val m = NoteMetrics.forBody(20f)
        assertEquals(14.4f, m.em, 0.01f)
        assertEquals(19.872f, m.lineH, 0.01f)
        assertEquals(5.04f, m.padX, 0.01f)
        assertEquals(10.08f, m.padTotal, 0.01f)
        assertEquals(1.44f, m.marginX, 0.01f)
        assertEquals(1.44f, m.marginY, 0.01f)
        assertEquals(20f, m.sideGap, 0.01f)
        assertEquals(7.2f, m.edge, 0.01f)
    }

    /** 整句一行放得下：框宽 = 文字宽 + 两侧内缩，不多占空白。 */
    @Test
    fun `short note shrinks to one line inside a wide blank`() {
        val m = NoteMetrics.forBody(20f)
        val size = noteBoxFit("用几章来", m, maxWidth = 200f, maxHeight = 100f)
        assertEquals(1, size.lines)
        // 4 个全角字 = 4 × em；再加两侧内缩。
        assertEquals(57.6f + m.padTotal, size.width, 0.01f)
        assertEquals(m.lineH, size.height, 0.01f)
        assertEquals(4, size.shownChars)
        assertTrue(size.complete)
        assertTrue(size.readable)
    }

    /** 2026-10-27 用户定口：满行的左右页边距可以用，但排在四个角之后。 */
    @Test
    fun `right side of a full row is available in its own margin column`() {
        val row0 = rect(0f, 0f, 600f, 40f)
        val row1 = rect(0f, 40f, 600f, 80f)
        val column = rect(600f, 0f, 700f, 800f)
        val below = rect(0f, 81.44f, 700f, 800f)
        val lines = listOf(
            NoteTextLine(rect = row0, blockId = 0, index = 0),
            NoteTextLine(rect = row1, blockId = 0, index = 1),
        )
        val midLine = candidates(
            note = noteInk(1, listOf(rect(0f, 0f, 200f, 40f)), "想法"),
            freeRects = listOf(column, below),
            lines = lines,
        )
        assertTrue(
            "满行自己的右页边距也要生成：${midLine.map { "${it.side}#${it.ring}" }}",
            midLine.any {
                it.side == NoteSide.RIGHT && it.ring == 0 &&
                    it.rect.bottom > row0.top && it.rect.top < row0.bottom
            },
        )
        assertTrue(
            "下一行的正右算相邻空间（对本行是右下）：${midLine.map { "${it.side}#${it.ring}" }}",
            midLine.any {
                it.side == NoteSide.BELOW_RIGHT && it.ring == 0 && it.rect.top >= row0.bottom - 0.5f
            },
        )
    }

    /** 方向名次：四个角 → 正右 → 正左 → 正上 → 正下（2026-10-27 用户定口）。 */
    @Test
    fun `direction order puts the four corners first and above below last`() {
        fun candidate(side: NoteSide) = NoteCandidate(
            annotationId = 1,
            rect = rect(100f, 100f, 160f, 124f),
            freeRect = rect(0f, 0f, 700f, 800f),
            lines = 1,
            complete = true,
            shownChars = 4,
            fixedSide = side,
            ring = 0,
            distance = 5f,
        )
        val sides = listOf(
            NoteSide.LEFT, NoteSide.BELOW, NoteSide.ABOVE_LEFT,
            NoteSide.ABOVE_RIGHT, NoteSide.RIGHT, NoteSide.ABOVE, NoteSide.BELOW_LEFT,
            NoteSide.BELOW_RIGHT,
        )
        val ordered = sides.map { candidate(it) }.sortedWith(notePlacementOrder())
        assertEquals(
            "距离相同时按「上 → 右 → 下 → 左」：${ordered.map { it.side }}",
            // 2026-12-07 用户定口（规则 2）：四个斜向归入各自的上下方向——上、右上、左上同一档；
            // 下、右下、左下同一档。同档里坐标相同，保持输入顺序（确定性）。
            listOf(
                NoteSide.ABOVE_LEFT,
                NoteSide.ABOVE_RIGHT,
                NoteSide.ABOVE,
                NoteSide.RIGHT,
                NoteSide.BELOW,
                NoteSide.BELOW_LEFT,
                NoteSide.BELOW_RIGHT,
                NoteSide.LEFT,
            ),
            ordered.map { it.side },
        )
    }

    /**
     * 规则 4（2026-12-07）：斜向框贴着那一行（只留 2px），并在原文凸出那一侧越过 1rem，
     * 给 L 形引线留横向走廊；框本身仍然贴着自己的锚点。
     */
    @Test
    fun `diagonal hugs the row and overhangs it for the L corridor`() {
        val row = rect(0f, 100f, 200f, 140f)
        val list = candidates(
            note = noteInk(1, listOf(row), "想法"),
            freeRects = listOf(rect(0f, 141.44f, 700f, 800f)),
        )
        // 同一块空白里还会有 1rem 的候选（2026-12-09 起名次排在贴着字之前）；
        // 这里要验的是**贴着字那一格**的几何，按距离把它挑出来。
        val belowRight = list.first { it.side == NoteSide.BELOW_RIGHT && it.distance < noteMetrics.em - 0.5f }
        assertEquals(
            "近侧贴着字（字墨迹外 0.1em）：top=${belowRight.rect.top}",
            140f + noteMetrics.marginY,
            belowRight.rect.top,
            0.5f,
        )
        assertEquals(
            "框右缘要越过选区右缘 1rem（墨迹到墨迹）：right=${belowRight.rect.right}",
            row.right + noteMetrics.nearGapX,
            belowRight.rect.right,
            0.5f,
        )
        assertTrue(
            "同一块空白里仍先给远侧 1rem 的候选：${list.filter { it.side == NoteSide.BELOW_RIGHT }.map { it.marginTier }}",
            belowRight.marginTier == 0,
        )
    }

    /**
     * 2026-11-29 用户定口（撤销 2026-10-28）：斜向「错开一个字」从**逐字墨迹**量，不从选区矩形量。
     *
     * 选区矩形右缘 330 含末字后侧留白 30px，墨迹右缘 300。框右缘从墨迹往左一个汉字 = 280，
     * 不再把那截留白算成正文。引线的 0.5em 收角仍按选区矩形量（引线规则第 4 条），
     * 落点 320、横向走廊 40px，L 形照常折得出来。
     */
    @Test
    fun `corner offset measures the glyph ink and the L corridor stays wide enough`() {
        val row = rect(100f, 0f, 600f, 20f)
        // 逐字墨迹：10 个字各 20 宽，右缘 300。
        val glyphs = (0 until 10).map { rect(100f + it * 20f, 0f, 120f + it * 20f, 20f) }
        // 选区矩形右缘 330：末字（墨迹 280~300）后面 30px 是字的后侧留白（斜体就是这样）。
        val boxes = (0 until 9).map { rect(100f + it * 20f, 0f, 120f + it * 20f, 20f) } +
            rect(280f, 0f, 330f, 20f)
        val note = NoteInk(
            annotationId = 1,
            text = "一二三四五六七八九十甲乙丙丁",
            argb = 0xFF3366CC.toInt(),
            rects = boxes,
            arrowRects = glyphs,
        )
        val lines = listOf(NoteTextLine(rect = row, blockId = 0, index = 0))
        val cands = candidates(
            note = note,
            freeRects = listOf(rect(0f, 22f, 700f, 800f)),
            lines = lines,
        )
        val belowLeft = cands.filter { it.side == NoteSide.BELOW_LEFT && it.ring == 0 }
        assertTrue("左下没生成：${cands.map { "${it.side}#${it.ring}" }}", belowLeft.isNotEmpty())
        // 墨迹右缘 300 − 一个汉字 20 = 280，不再按选区右缘 330 算成 310。
        assertEquals(
            "横向基准要按逐字墨迹量（墨迹右缘 300 − 一个汉字 20）：" +
                "right=${belowLeft.first().rect.right}",
            280f,
            belowLeft.first().rect.right,
            0.5f,
        )

        // 箭头这半段单独给一个中心在行右半的框（沿用用例原本「指行尾」的前提）：
        // 候选框本身很长、中心越过行中线会改指行首，那是另一个口径，不在这个用例里验。
        val bubble = rect(180f, belowLeft.first().rect.top, 280f, belowLeft.first().rect.bottom)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = glyphs,
            glyphs = glyphs,
            lineH = noteLine,
            side = NoteSide.BELOW_LEFT,
            lineBoxes = listOf(row),
            targetInk = glyphs,
            cornerInk = boxes,
        )
        assertTrue("四角引线要画出来（弧线或折线）：$arrow", arrow is NoteArrow.Elbow || arrow is NoteArrow.Curve)
        val pts = arrowPoints(arrow!!)
        // 2026-12-17 口径：改道点贴框边取（走廊内缘 +1px），落点 285——仍落在**末字墨迹**
        // （280~300）上，不按选区矩形收 0.5em 退到 320（那一带是字的后侧留白，箭头指着
        // 选区边框）。本用例的原意（横向基准按逐字墨迹量、不按选区矩形量）不变；
        // 「字心 290」是改道点贴框边之前的落点，现在取走廊里最短的干净点。
        val legX = pts.last().x
        assertTrue("竖段要落在末字墨迹（280~300）上，不退选区留白 320：$arrow", legX in 280f..300f)
        assertEquals(
            "横向走廊 = 框右缘到落点 = 5px：$arrow",
            5f,
            abs(legX - bubble.right),
            0.5f,
        )
        // 弧线的箭头方向由末端切线决定（与腿长无关，方向恒沿最后一条腿垂直进字），
        // 折线才要量竖段长度够不够画箭头。
        val tail = when (arrow) {
            is NoteArrow.Curve -> abs(arrow.end.y - arrow.c2.y) * 2f
            else -> abs(pts[pts.size - 1].y - pts[pts.size - 2].y)
        }
        assertTrue("末段竖线要够画箭头（≥8px）：$arrow", tail >= 8f)
    }

    /** 规则 6（2026-12-07）：侧边那一列够两条并肩时，后来的批注与先占的共用这一列。 */
    @Test
    fun `a later note shares the side column with the placed one`() {
        val row = rect(0f, 200f, 600f, 240f)
        val notes = listOf(
            noteInk(1, listOf(rect(0f, 200f, 40f, 240f)), "想法"),
            noteInk(2, listOf(rect(0f, 200f, 40f, 240f)), "也短"),
        )
        fun page(picked: List<NoteInk>) = place(
            notes = picked,
            textInk = listOf(row),
            figures = listOf(
                rect(0f, 0f, 600f, 198f),
                rect(0f, 241f, 600f, 800f),
                rect(600f, 0f, 700f, 186f),
                rect(600f, 254f, 700f, 800f),
            ),
            contentBottom = 800f,
            pageRight = 700f,
            pageBottom = 800f,
        )
        val both = page(notes)
        assertEquals("两条都要留住：$both", 2, both.size)
        assertTrue("两条都要整句读完：$both", both.none { it.compact })
        assertTrue(
            "两条都落在右侧那一列：left=${both.map { it.leftPx }}",
            both.all { it.leftPx >= 600f },
        )
        assertTrue(
            "都要贴着本行这一段：top=${both.map { it.topPx }}",
            both.all { it.topPx in 186f..231f },
        )
        assertTrue("两条不能重叠：$both", !boxOf(both[0]).overlaps(boxOf(both[1])))
    }

    /** 让位只能「刚好够」：移完留不下，就谁也别动（2026-10-24 用户定口）。 */
    @Test
    fun `no move when the column cannot hold both`() {
        val row = rect(0f, 200f, 600f, 240f)
        val notes = listOf(
            noteInk(1, listOf(rect(0f, 200f, 40f, 240f)), "想法"),
            noteInk(2, listOf(rect(0f, 200f, 40f, 240f)), "也短"),
        )
        fun page(picked: List<NoteInk>, bottomBlockerTop: Float) = place(
            notes = picked,
            textInk = listOf(row),
            figures = listOf(
                rect(0f, 0f, 600f, 198f),
                rect(0f, 241f, 600f, 800f),
                rect(600f, 0f, 700f, 205f),
                rect(600f, bottomBlockerTop, 700f, 800f),
            ),
            contentBottom = 800f,
            pageRight = 700f,
            pageBottom = 800f,
        )
        val alone = page(listOf(notes[0]), 231f).single()
        val both = page(notes, 231f)
        val first = both.first { it.annotationId == 1L }
        assertEquals("让不出空间就不该动先占那条", alone.leftPx, first.leftPx, 0.5f)
        assertEquals("让不出空间就不该动先占那条", alone.topPx, first.topPx, 0.5f)
    }

    /**
     * 规则 6（2026-12-07）：本行右侧那一列只要并一排就能放下，就留在本行，
     * 不去上一行 / 下一行的同一列。
     */
    @Test
    fun `making room on this row keeps both notes beside the anchor row`() {
        val row0 = rect(0f, 100f, 300f, 140f)
        val anchorRow = rect(0f, 220f, 300f, 260f)
        val row1 = rect(0f, 300f, 300f, 340f)
        val rows = listOf(row0, anchorRow, row1)
        val lines = rows.mapIndexed { i, r -> NoteTextLine(rect = r, blockId = 0, index = i) }
        val notes = listOf(
            noteInk(1, listOf(rect(100f, 220f, 140f, 260f)), "想法"),
            noteInk(2, listOf(rect(0f, 220f, 40f, 260f)), "也短"),
        )
        val both = place(
            notes = notes,
            textInk = rows,
            textLines = lines,
            figures = listOf(
                // 正文那一列除本行外全是「字」：正上 / 正下 放不下。
                rect(0f, 141f, 300f, 219f),
                rect(0f, 261f, 300f, 299f),
                // 右侧那一列只有本行上下这一段：正右放得下，右下 / 右上放不下。
                rect(300f, 0f, 700f, 200f),
                rect(300f, 282f, 700f, 800f),
            ),
            contentBottom = 800f,
            pageRight = 700f,
            pageBottom = 800f,
        )
        assertEquals("两条都要留住：$both", 2, both.size)
        assertTrue("两条都要整句读完：$both", both.none { it.compact })
        assertTrue(
            "两条都留在本行右侧那一列：left=${both.map { it.leftPx }}",
            both.all { it.leftPx >= 300f },
        )
        assertTrue(
            "不去隔行：top=${both.map { it.topPx }}",
            both.all { it.topPx > 200f && it.topPx < 280f },
        )
        assertTrue("两条不能重叠：$both", gapBetween(boxOf(both[0]), boxOf(both[1])) >= -0.05f)
    }

    /**
     * 2026-11-03 用户定口 + 2026-12-08 补充：本行上方那一格被同排右侧的框**压住十几像素**时，
     * 请其中一条往下挪一点点就够，不必自己跳到隔行去。两条争同一块空白时**内容长的先占**
     * （2026-12-08 用户定口），所以这次让位的是短的那条，长的留在自己那一格。
     *
     * 版面按真机（Kotlin 中文文档「函数体」）缩排：左边那条整句比本行还宽（遮住右侧
     * 那条的选区，规则第 8 条里的「来让位的那条」），以前它连请人让一让的资格都没有。
     *
     * 2026-12-19 更新：相邻优先键去掉——让位那条的次选按名次距离，r2 行带右侧的远角位
     * 不再压过「隔行正上」。
     */
    @Test
    fun `a sliver of overlap leaves the shorter note right above the row`() {
        val r0 = rect(100f, 783f, 322f, 839f)
        val r1 = rect(168f, 876f, 470f, 932f)
        val r2 = rect(168f, 969f, 744f, 1025f)
        val row = rect(156f, 1062f, 563f, 1118f)
        val below = rect(168f, 1155f, 1052f, 1211f)
        val rows = listOf(r0, r1, r2, row, below)
        val lines = rows.mapIndexed { i, r -> NoteTextLine(rect = r, blockId = 0, index = i) }
        // 字墨迹比行框矮一截（上 6 / 下 13，取真机那一页的比例）：本行上方那一格正好 50px 高。
        val ink = rows.map { rect(it.left, it.top + 6f, it.right, it.bottom - 13f) }
        val notes = listOf(
            noteInk(
                1L,
                listOf(rect(156f, 1062f, 267f, 1118f)),
                "英文只用个 body，中文光说“体”怎么感觉都不对！",
            ),
            // 选区离行末还差十几个像素（不是行首 / 行末的页边距例外），
            // 这条用例才谈得上「差一条缝就请对方让一让」——贴到行末时按例外走正上 / 正下，
            // 那条路不在本例的口径里。
            noteInk(
                2L,
                listOf(rect(452f, 1062f, 545f, 1118f)),
                "交换。试着把这一行批注拉得很长很长很长很长，还不够长，现在够了。",
            ),
        )
        fun page(ids: Set<Long>) = place(
            notes = notes.filter { it.annotationId in ids },
            textInk = rows,
            textLines = lines,
            arrowInk = ink,
            contentRight = 1281f,
            contentBottom = 1250f,
            pageRight = 1300f,
            pageBottom = 1250f,
            fontPx = 44f,
        )
        val alone = page(setOf(2L)).single()
        val both = page(setOf(1L, 2L))
        assertEquals("两条都要留住：$both", 2, both.size)
        val wide = both.first { it.annotationId == 1L }
        val neighbour = both.first { it.annotationId == 2L }
        // 新口径（2026-12-19 去掉相邻优先键）：让出右侧位后的次选按名次距离——r2 行带
        // 右侧的相邻角位离锚字 16 字宽（d=8），让位给「隔行正上」：r0 行带右侧那块
        // （横向 2 字宽、隔 2 行，d=2）赢过 r1 行带右侧的正上（横向 6 字宽、隔 1 行，d=3）。
        // 框仍在本行上方；不压任何一行字由本用例末尾的统一断言兜住。
        assertTrue(
            "长批注应落在隔行正上（r0 行带右侧，top 在 r0 上缘与 r1 上缘之间），实际 top=${wide.topPx}",
            wide.topPx >= r0.top && wide.topPx < r1.top,
        )
        assertTrue("长批注要在 r0 行带右缘之外：left=${wide.leftPx}", wide.leftPx >= r0.right - 0.5f)
        assertTrue(
            "右侧那条不跳到隔段去（单独 top=${alone.topPx}，现在 ${neighbour.topPx}）；两条=$both",
            neighbour.topPx < row.bottom + noteLine,
        )
        assertTrue(
            "右侧那条贴在本行右侧：left=${neighbour.leftPx}",
            neighbour.leftPx >= row.right + NoteMetrics(NoteStyle.forBody(44f)).nearGapX - 0.5f,
        )
        assertTrue("两条都要整句读完：$both", both.none { it.compact })
        assertTrue("两条不能重叠：$both", !boxOf(wide).overlaps(boxOf(neighbour)))
        assertTrue(
            "两条都不压字墨迹：$both",
            both.none { b -> ink.any { boxOf(b).overlaps(it) } },
        )
    }

    /** 2026-10-24 用户定口：让位后新批注**折行**也要能放下（不是只认一行）。 */
    @Test
    fun `make room can place a note that needs several lines`() {
        val row = rect(0f, 200f, 600f, 240f)
        val notes = listOf(
            noteInk(1, listOf(rect(100f, 200f, 140f, 240f)), "想法"),
            noteInk(2, listOf(rect(0f, 200f, 40f, 240f)), "也短也短也短"),
        )
        // 整页只有右侧那一列空白，且这一列只有本行上下这一段（宽约 5 个字）：
        // 这一句只能折成两行，让位也必须认折行。
        val page = place(
            notes = notes,
            textInk = listOf(row),
            figures = listOf(
                rect(0f, 0f, 700f, 200f),
                rect(0f, 242f, 600f, 282f),
                rect(0f, 282f, 700f, 800f),
            ),
            contentBottom = 800f,
            pageRight = 700f,
            pageBottom = 800f,
        )
        assertEquals("两条都要留住：$page", 2, page.size)
        assertTrue("两条都要整句读完：$page", page.none { it.compact })
        val first = page.first { it.annotationId == 1L }
        val second = page.first { it.annotationId == 2L }
        assertTrue("列窄，这句要折成多行：${second.maxLines}", second.maxLines >= 2)
        // 同一列叠放：正右从「行右 + 1rem」起，斜向摆法贴住空白左缘，两者相差不超过一个 1rem，
        // 但都在页边距那一列里（规则第 6 条），所以按「同一列」判，不按像素相等判。
        assertTrue(
            "让位后仍在同一列：${page.map { it.leftPx }}",
            abs(first.leftPx - second.leftPx) <= noteMetrics.sideGap + 0.5f,
        )
        val sorted = page.sortedBy { it.topPx }
        val gap = sorted[1].topPx - (sorted[0].topPx + sorted[0].maxLines * noteLine)
        // 带底色 / 边框的框本身就是边界，两个框可以边贴边（框内自带内边距），不再强留 0.1em。
        assertTrue("上下叠放且不重叠：gap=$gap", gap >= -0.5f)
    }

    /**
     * 规则第 8 条后半：上下让不动了（这一列只有一行高），就看**挡路框右侧**还有没有地方，
     * 让新批注贴着旧框右边站，而不是把新批注挤成小图标。
     */
    @Test
    fun `make room falls back to the space right of the blocking bubble`() {
        val row = rect(0f, 100f, 200f, 140f)
        val notes = listOf(
            noteInk(1, listOf(rect(0f, 100f, 40f, 140f)), "短"),
            noteInk(2, listOf(rect(60f, 100f, 100f, 140f)), "想法"),
        )
        // 右侧那一列只有本行这一行高（上下都被图挡住），横向却有整片空白：
        // 上下叠不下第二条，只能往第一条的右边找空。
        val page = place(
            notes = notes,
            textInk = listOf(row),
            figures = listOf(
                rect(0f, 0f, 700f, 100f),
                rect(0f, 141f, 700f, 800f),
            ),
            contentBottom = 800f,
            pageRight = 700f,
            pageBottom = 800f,
        )
        assertEquals("两条都要留住：$page", 2, page.size)
        assertTrue("两条都要整句读完：$page", page.none { it.compact })
        // 新口径（§4.2）：行侧区竖排——这一列只有一行高，两条短批注刚好上下贴边叠放
        // （框自带内边距，框与框之间可以边贴边），不再要求左右并排。
        assertTrue(
            "两条都贴在本行右侧那一列：${page.map { it.leftPx to it.widthPx }}",
            page.all { it.leftPx >= row.right + noteMetrics.nearGapX - 0.5f },
        )
        assertTrue(
            "两条在同一列：${page.map { it.leftPx }}",
            abs(page[0].leftPx - page[1].leftPx) < 0.5f,
        )
        val sorted = page.sortedBy { it.topPx }
        assertTrue(
            "上下叠放且不重叠：${page.map { it.topPx to it.heightPx }}",
            sorted[1].topPx >= sorted[0].topPx + sorted[0].heightPx - 0.5f,
        )
    }

    /**
     * 2026-10-24 用户定口：**上一行右侧那块空白，对本行来说就是右上角**——
     * 不能因为斜向基准点落在左边，就把正文右侧的大空白整块挤掉。
     */
    @Test
    fun `previous row right blank is an upper right for this row`() {
        val above = rect(0f, 60f, 300f, 100f)
        val full = rect(0f, 120f, 600f, 160f)
        val lines = listOf(
            NoteTextLine(rect = above, blockId = 0, index = 0),
            NoteTextLine(rect = full, blockId = 0, index = 1),
        )
        val list = candidates(
            note = noteInk(1, listOf(rect(0f, 120f, 80f, 160f)), "想法"),
            freeRects = listOf(rect(302f, 0f, 700f, 800f)),
            lines = lines,
        )
        // 规则第 5 条：上一行的左右属于本行相邻空间，所以它现在就落在第 0 圈；
        // 规则第 9 条：别的行的正右对本行就是斜向，所以侧别是「右上」而不是「正右」。
        val upperRight = list.filter { it.side == NoteSide.ABOVE_RIGHT && it.ring == 0 }
        assertTrue("上一行右侧该有候选：${list.map { "${it.side}#${it.ring}" }}", upperRight.isNotEmpty())
        assertTrue(
            "框落在上一行那一段：${upperRight.map { it.rect.top }}",
            upperRight.any { it.rect.bottom > 60f && it.rect.top < 100f },
        )
    }

    /**
     * 2026-10-25 用户定口：**本段落 = 空白连成一片的区域**，占满整个版心的行把空白切断，
     * 页边距上下相通也不算连成一片——所以隔着一行顶满版心的字，就不许再往那边的短行上放。
     */
    @Test
    fun `a full width line cuts the usable range`() {
        val row0 = rect(0f, 0f, 600f, 40f)
        val full = rect(0f, 40f, 600f, 80f)
        val short = rect(0f, 80f, 300f, 120f)
        val lines = listOf(
            NoteTextLine(rect = row0, blockId = 0, index = 0),
            NoteTextLine(rect = full, blockId = 1, index = 1),
            NoteTextLine(rect = short, blockId = 2, index = 2),
        )
        val list = candidates(
            note = noteInk(1, listOf(rect(0f, 0f, 100f, 40f)), "想法"),
            freeRects = listOf(rect(600f + noteMetrics.sideGap, 0f, 700f, 800f)),
            lines = lines,
        )
        assertTrue(
            "隔着顶满版心的行，不该再往那边的短行上放：${list.map { it.rect.top }}",
            list.none { it.rect.top >= 80f },
        )
    }

    /** 反过来：中间那行没顶满版心，两侧空白就连成一片，那边也算本段落可用范围。 */
    @Test
    fun `a short line keeps the usable range connected`() {
        val row0 = rect(0f, 0f, 600f, 40f)
        val shortMid = rect(0f, 40f, 300f, 80f)
        val short = rect(0f, 80f, 300f, 120f)
        val lines = listOf(
            NoteTextLine(rect = row0, blockId = 0, index = 0),
            NoteTextLine(rect = shortMid, blockId = 1, index = 1),
            NoteTextLine(rect = short, blockId = 2, index = 2),
        )
        val list = candidates(
            note = noteInk(1, listOf(rect(0f, 0f, 100f, 40f)), "想法"),
            freeRects = listOf(rect(600f + noteMetrics.sideGap, 0f, 700f, 800f)),
            lines = lines,
        )
        assertTrue(
            "空白连成一片时那边可以用：${list.map { it.rect.top }}",
            list.any { it.rect.top >= 80f },
        )
    }

    /**
     * 2026-10-27 用户定口：行距那点净空（不到 1rem）不再用来塞批注。
     *
     * 原先批注能贴进两行之间：近侧只留 0.1em，引线从框顶到字底只剩几像素，
     * 真机上箭头等于没画。现在宁可改走右侧页边距那一列。
     */
    @Test
    fun `a note no longer squeezes into a line gap narrower than one em`() {
        val row0 = rect(0f, 0f, 600f, 60f)
        val row1 = rect(0f, 60f, 600f, 120f)
        // 字墨迹只有 30 高：两行之间净空 30，扣掉近侧 1rem（14.4）就放不下一行旁注（19.87）。
        val glyphs = listOf(rect(0f, 15f, 600f, 45f), rect(0f, 75f, 600f, 105f))
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(rect(0f, 15f, 40f, 45f)), "想法")),
            textInk = listOf(row0, row1),
            textLines = listOf(
                NoteTextLine(rect = row0, blockId = 0, index = 0),
                NoteTextLine(rect = row1, blockId = 0, index = 1),
            ),
            arrowInk = glyphs,
            // 整行顶到版心右缘：版心内没有余地，只剩右侧页边距那一列。
            contentRight = 600f,
            pageRight = 700f,
        )
        val b = bubbles.single()
        assertTrue("不该把批注挤成小图标：$b", !b.compact)
        assertTrue(
            "该改走右侧页边距那一列：left=${b.leftPx}",
            b.leftPx >= 600f - 0.5f,
        )
    }

    /** 文字障碍只按**字墨迹**收纵向：横向保持整行，免得把词间小缝当成空白。 */
    @Test
    fun `text obstacles tighten to glyph ink vertically only`() {
        val line = rect(0f, 100f, 600f, 169f)
        val glyphs = listOf(rect(40f, 110f, 70f, 158f), rect(80f, 112f, 110f, 156f))
        val tight = tightTextInk(listOf(line), glyphs).single()
        assertEquals(0f, tight.left, 0.01f)
        assertEquals(600f, tight.right, 0.01f)
        assertEquals(110f, tight.top, 0.01f)
        assertEquals(158f, tight.bottom, 0.01f)
        assertEquals("没有逐字几何就原样保留行盒", listOf(line), tightTextInk(listOf(line), emptyList()))
    }

    /** 整句宽以实测为准：粗估偏窄时框必须跟着变宽，而不是画出来再被省略号截掉。 */
    @Test
    fun `measured sentence width drives the bubble width`() {
        val anchor = rect(0f, 0f, 200f, 40f)
        val measured = object : NoteTextSizer {
            override fun naturalWidth(text: String, fontPx: Float) =
                estimatedNoteTextWidth(text, fontPx) + 4f

            override fun fit(text: String, fontPx: Float, widthPx: Float, maxLines: Int) =
                noteTextFit(text, widthPx, fontPx, maxLines)
        }
        val b = place(
            notes = listOf(noteInk(1, listOf(anchor), text = "掌握基础")),
            textInk = listOf(anchor),
            sizer = measured,
        ).single()
        assertEquals(1, b.maxLines)
        assertEquals(4 * noteFont + 4f + notePad, b.widthPx, 0.01f)
        assertTrue(
            "实测宽已计入框宽，整句应完整显示",
            noteTextFit(b.text, noteTextWidth(b), b.fontPx, b.maxLines).complete,
        )
    }

    /** 整句一行放不下：折行后行数不变时框宽收窄到刚好放下这些行的最小宽度，不占满可用宽。 */
    @Test
    fun `long note wraps to the narrowest width for the same lines`() {
        val m = NoteMetrics.forBody(20f)
        val text = "字".repeat(30)
        val size = noteBoxFit(text, m, maxWidth = 200f, maxHeight = 100f)
        // 30 个全角字排 3 行，每行至少 10 个字宽；框不再铺满 200px 可用宽。
        assertEquals(10 * m.em + m.padX * 2f, size.width, 0.01f)
        assertEquals(3, size.lines)
        assertEquals(3 * m.lineH, size.height, 0.01f)
        assertTrue("30 个字 3 行应完整显示，实际 ${size.shownChars}", size.complete)
    }

    /** 收窄后不能再窄 1px：再窄就会多折一行或截断，保证收窄是「尽量短」且安全。 */
    @Test
    fun `wrapped note narrows only until one more pixel would wrap`() {
        val m = NoteMetrics.forBody(20f)
        val text = "批注折行时尽量缩短宽度，不占满整片空白。"
        val size = noteBoxFit(text, m, maxWidth = 180f, maxHeight = 100f)
        assertTrue("整句应完整显示，实际 ${size.shownChars}/${size.totalChars}", size.complete)
        assertTrue("这条批注应折成多行，实际 ${size.lines}", size.lines > 1)
        assertTrue("收窄后的框不应超过可用宽：${size.width}", size.width <= 180f + 0.01f)
        val inner = size.width - (m.padX + m.rightPadFor(text))
        val atNarrow = noteTextFit(text, inner, m.em, size.lines)
        assertEquals("收窄不能改变行数", size.lines, atNarrow.lines)
        assertTrue("收窄后仍应整句显示", atNarrow.complete)
        val oneLess = noteTextFit(text, inner - 1f, m.em, size.lines)
        assertTrue(
            "再窄 1px 应放不下或多折一行：inner=$inner fit=$oneLess",
            !oneLess.complete || oneLess.lines > size.lines,
        )
    }

    @Test
    fun `single line note keeps its natural width`() {
        val m = NoteMetrics.forBody(20f)
        val text = "四字短批注"
        val size = noteBoxFit(text, m, maxWidth = 1000f, maxHeight = 100f)
        assertEquals(1, size.lines)
        assertTrue(size.complete)
        assertEquals(
            "单行框宽仍按整句宽 + 内缩，不因收窄规则改动",
            EstimatedNoteTextSizer.naturalWidth(text, m.em) + m.padX + m.rightPadFor(text),
            size.width,
            0.01f,
        )
    }

    /** 非嵌入模式忽略首尾换行，内部硬换行必须参与排版，不能被单行强制截断。 */
    @Test
    fun `multiline note keeps hard lines without edge newlines`() {
        val m = NoteMetrics.forBody(20f)
        val size = noteBoxFit("\n首行\n第二行\n", m, maxWidth = 200f, maxHeight = m.lineH * 3f)
        assertEquals(2, size.lines)
        assertEquals(5, size.totalChars)
        assertTrue("两行硬换行都应完整显示，实际 ${size.shownChars}/${size.totalChars}", size.complete)
    }

    @Test
    fun `non-embedded multiline bubble is complete or collapses without ellipsis`() {
        val anchor = rect(0f, 100f, 200f, 140f)
        val bubble = place(
            notes = listOf(noteInk(1, listOf(anchor), text = "\n首行\n第二行\n")),
            textInk = listOf(anchor),
        ).single()
        assertFalse(bubble.compact)
        assertEquals("首行\n第二行", bubble.text)
        val textWidth = bubble.widthPx - bubble.fontPx * NOTE_BUBBLE_PAD_RATIO - bubble.padRightPx
        assertTrue(
            "完整多行必须能读完，不能靠省略号截断",
            noteTextFit(bubble.text, textWidth, bubble.fontPx, bubble.maxLines).complete,
        )

        val crowded = rect(0f, 0f, 200f, 140f)
        val collapsed = place(
            notes = listOf(noteInk(2, listOf(crowded), text = "首行\n第二行")),
            textInk = listOf(crowded),
            contentRight = 200f,
            pageRight = 200f,
            contentBottom = 140f,
            pageBottom = 140f,
        ).single()
        assertTrue("完整文本放不下时应退小图标，不加省略号", collapsed.compact)
    }

    /** 放在文字右侧要让出 sideGap（画水平箭头），可用宽比普通空白窄。 */
    @Test
    fun `right side keeps room for a horizontal arrow`() {
        val m = NoteMetrics.forBody(20f)
        val text = "字".repeat(13)
        // 右侧候选的可用宽已经在调用方扣掉 (sideGap − marginX)：普通宽度单行放得下，
        // 让出箭头空档后只能折两行；折行框会收窄到两行的最小宽度。
        val normal = noteBoxFit(text, m, maxWidth = 200f, maxHeight = 100f)
        val beside = noteBoxFit(text, m, maxWidth = 200f - (m.sideGap - m.marginX), maxHeight = 100f)
        assertEquals(1, normal.lines)
        assertEquals(2, beside.lines)
        assertTrue("右侧可用宽应更窄：normal=${normal.width} beside=${beside.width}", beside.width < normal.width)
    }

    /** 空白太窄，只能读 3 个字：不算可读，交给下一位或小图标。 */
    @Test
    fun `sliver that fits one character stops folding`() {
        val m = NoteMetrics.forBody(20f)
        // 2026-10-26 规则 4：**折出来的行数不得超过单行字数**。
        // 一行只放得下一个字时就只排一行，不再往竖里叠成一条；能读一个字就还画框。
        val size = noteBoxFit("字".repeat(10), m, maxWidth = m.em + m.padTotal, maxHeight = m.lineH * 3.5f)
        assertEquals("行数不得超过单行字数", 1, size.lines)
        assertEquals("只排一行就只读得到一个字", 1, size.shownChars)
        assertTrue("能读一个字就该显示", size.readable)
        assertTrue(!size.complete)
        // 连一个字都放不下（宽度被内缩吃光）才算不可用。
        val none = noteBoxFit("字".repeat(10), m, maxWidth = m.padTotal, maxHeight = m.lineH * 3.5f)
        assertTrue("一个字都放不下就不该出框", !none.readable)
    }

    /** 空白矮到放不下整句：按高度截断，但能读就先显示。 */
    @Test
    fun `blank height limits the lines and reports truncation`() {
        val m = NoteMetrics.forBody(20f)
        val size = noteBoxFit("字".repeat(30), m, maxWidth = 200f, maxHeight = m.lineH * 1.5f)
        assertEquals(1, size.lines)
        assertEquals(m.lineH, size.height, 0.01f)
        assertTrue(size.shownChars in 1..29)
        assertTrue(!size.complete)
        assertTrue(size.readable)
        assertEquals("放不下整句时不收窄，保留原可用宽", 200f, size.width, 0.01f)
    }

    /** 高／宽不够划出一行时返回空尺寸，不产生候选。 */
    @Test
    fun `blank smaller than one line yields no box`() {
        val m = NoteMetrics.forBody(20f)
        val short = noteBoxFit("用几章来", m, maxWidth = 200f, maxHeight = m.lineH * 0.5f)
        assertEquals(0, short.lines)
        assertEquals(0f, short.width, 0.01f)
        val narrow = noteBoxFit("用几章来", m, maxWidth = m.padTotal, maxHeight = 100f)
        assertEquals(0, narrow.lines)
        assertEquals(0f, narrow.width, 0.01f)
        val empty = noteBoxFit("  ", m, maxWidth = 200f, maxHeight = 100f)
        assertEquals(0, empty.lines)
        assertEquals(0, empty.totalChars)
    }

    /** 折叠所有批注：每条都退成小图标，不画文字框、不画引线，且仍贴着各自的原文右下角。 */
    @Test
    fun `collapse all turns every note into an icon at its own anchor`() {
        val a = rect(0f, 0f, 200f, 40f)
        val b = rect(0f, 300f, 500f, 340f)
        val bubbles = place(
            notes = listOf(
                noteInk(1, listOf(a), text = "第一句批注"),
                noteInk(2, listOf(b), text = "第二句批注"),
            ),
            textInk = listOf(a, b),
            collapseAll = true,
        )
        assertEquals("每条批注都还在", 2, bubbles.size)
        assertTrue("折叠态一律是小图标", bubbles.all { it.compact })
        assertTrue("小图标没有引线", bubbles.all { it.arrow == null })
        assertTrue("小图标只占一行", bubbles.all { it.maxLines == 1 })
        val byId = bubbles.associateBy { it.annotationId }
        listOf(1L to a, 2L to b).forEach { (id, anchor) ->
            val icon = byId.getValue(id)
            val iconRect = rect(icon.leftPx, icon.topPx, icon.leftPx + icon.widthPx, icon.topPx + icon.heightPx)
            // 图标咬住原文右端：左缘最多压进 0.3em，不多不少。
            val bite = icon.widthPx * 0.3f
            assertTrue(
                "图标应咬住原文右端（只许压进 0.3em）：$iconRect vs $anchor",
                iconRect.left <= anchor.right + 0.01f && iconRect.left >= anchor.right - bite - 0.01f,
            )
            assertTrue("图标应在原文下缘之下：$iconRect vs $anchor", iconRect.bottom >= anchor.bottom - 0.01f)
            val covered = min(iconRect.right, anchor.right) - max(iconRect.left, anchor.left)
            assertTrue("图标压住原文的部分只该是咬住的那 0.3em：$iconRect vs $anchor", covered <= bite + 0.01f)
        }
        val r1 = rect(
            byId.getValue(1L).leftPx, byId.getValue(1L).topPx,
            byId.getValue(1L).leftPx + byId.getValue(1L).widthPx,
            byId.getValue(1L).topPx + byId.getValue(1L).heightPx,
        )
        val r2 = rect(
            byId.getValue(2L).leftPx, byId.getValue(2L).topPx,
            byId.getValue(2L).leftPx + byId.getValue(2L).widthPx,
            byId.getValue(2L).topPx + byId.getValue(2L).heightPx,
        )
        assertTrue("两个图标不该叠在一起", !r1.overlaps(r2))
    }

    /** 折叠态：划线标注的小图标贴在线右端外侧，且与那条线**垂直居中**。 */
    @Test
    fun `collapsed icon hugs the right end of the underline and centres on it`() {
        val text = rect(100f, 200f, 400f, 240f)
        val line = rect(100f, 239f, 400f, 242f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(text), underline = listOf(line))),
            textInk = listOf(text),
            collapseAll = true,
        )
        val b = bubbles.single()
        val box = rect(b.leftPx, b.topPx, b.leftPx + b.widthPx, b.topPx + b.heightPx)
        assertEquals("图标应咬住线尾、左缘压进 0.3em：box=$box line=$line",
            line.right - b.widthPx * 0.3f, box.left, 0.5f)
        assertEquals(
            "图标应与划线垂直居中",
            (line.top + line.bottom) / 2f,
            (box.top + box.bottom) / 2f,
            0.5f,
        )
    }

    /** 折叠态：背景高亮没有线，图标要挂在「线会长在的那个高度」——被标注文字的下缘，同样居中。 */
    @Test
    fun `collapsed highlight icon sits where the underline would be`() {
        val text = rect(100f, 200f, 400f, 240f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(text))),
            textInk = listOf(text),
            collapseAll = true,
        )
        val b = bubbles.single()
        val box = rect(b.leftPx, b.topPx, b.leftPx + b.widthPx, b.topPx + b.heightPx)
        assertEquals("高亮没有线，图标左缘应咬住文字右端（压进 0.3em）：box=$box text=$text",
            text.right - b.widthPx * 0.3f, box.left, 0.5f)
        assertEquals(
            "高亮的等效划线就是文字下缘，图标应以它居中",
            text.bottom,
            (box.top + box.bottom) / 2f,
            0.5f,
        )
        // 只有左端那 0.3em 压在高亮上（咬住线尾），其余不该盖住字。
        val covered = min(box.right, text.right) - max(box.left, text.left)
        assertTrue("图标最多只该压住文字右端 0.3em：box=$box text=$text", covered <= b.widthPx * 0.3f + 0.01f)
    }

    /** 折叠态：跨行标注跟着**最后一行**那条线走，不会挂在第一行的线尾。 */
    @Test
    fun `collapsed icon follows the last underlined line of a wrapped annotation`() {
        val line1 = rect(100f, 239f, 500f, 242f)
        val line2 = rect(100f, 279f, 300f, 282f)
        val bubbles = place(
            notes = listOf(
                noteInk(
                    1,
                    listOf(rect(100f, 200f, 500f, 240f), rect(100f, 240f, 300f, 280f)),
                    underline = listOf(line1, line2),
                ),
            ),
            textInk = listOf(rect(100f, 200f, 500f, 240f), rect(100f, 240f, 300f, 280f)),
            collapseAll = true,
        )
        val b = bubbles.single()
        val box = rect(b.leftPx, b.topPx, b.leftPx + b.widthPx, b.topPx + b.heightPx)
        assertEquals("图标应咬住最后一行那条线的线尾：box=$box line2=$line2",
            line2.right - b.widthPx * 0.3f, box.left, 0.5f)
        assertEquals(
            "图标应与最后一行那条线垂直居中",
            (line2.top + line2.bottom) / 2f,
            (box.top + box.bottom) / 2f,
            0.5f,
        )
    }

    /** 折叠态下多条批注压在同一个锚点时，图标沿右下角往下错开，不互相盖住。 */
    @Test
    fun `collapsed icons on the same anchor stagger downward`() {
        val anchor = rect(0f, 0f, 200f, 40f)
        val bubbles = place(
            notes = listOf(
                noteInk(1, listOf(anchor), text = "第一条"),
                noteInk(2, listOf(anchor), text = "第二条"),
                noteInk(3, listOf(anchor), text = "第三条"),
            ),
            textInk = listOf(anchor),
            collapseAll = true,
        )
        assertEquals(3, bubbles.size)
        val rects = bubbles.map { b -> rect(b.leftPx, b.topPx, b.leftPx + b.widthPx, b.topPx + b.heightPx) }
        for (i in rects.indices) {
            for (j in i + 1 until rects.size) {
                assertTrue("图标 $i 与 $j 叠在一起了", !rects[i].overlaps(rects[j]))
            }
        }
    }

    /**
     * 真机复现（桌面样例页，2026-11-23）：`val popcorn = 5 // There are 5 boxes of` 与下一行
     * `popcorn` 上四条批注的落位。用户投诉三件事：
     *
     * - 「are」明明能摆在最近的左上，却被推得很远；
     * - 「of」在行尾，正上方那格本可以贴着字放（行盒上沿到字上沿那一段是行距，不是正文），
     *   旧实现从**行盒**量 1em，把它整条往外推了一整个字；
     * - 「boxes」那条占住了下一行「popcorn」上方的空，把 popcorn 的批注逼到最右边。
     *
     * 行框与字墨迹取自真机日志（设备像素，旁注字号 29.4、行盒 41px）：
     * 第 7 行（`val popcorn …`）行盒 799-840、字墨迹 807-836；第 8 行（`popcorn`）840-881。
     * 期望落位同样来自真机日志：of 正上、are 左上、boxes 下方、popcorn 左侧页边距。
     */
    @Test
    fun `sample page keeps are of boxes and popcorn near their anchors`() {
        // (行框, 字墨迹上缘, 字墨迹下缘)：整页正文，供算空白与引线避让。
        val rows = listOf(
            Triple(rect(151f, 200f, 481f, 251f), 209f, 243f),
            Triple(rect(151f, 285f, 481f, 336f), 294f, 328f),
            Triple(rect(185f, 421f, 754f, 472f), 430f, 465f),
            Triple(rect(100f, 523f, 586f, 574f), 532f, 567f),
            Triple(rect(100f, 608f, 200f, 659f), 617f, 651f),
            Triple(rect(132f, 717f, 345f, 758f), 724f, 752f),
            Triple(rect(132f, 758f, 345f, 799f), 766f, 795f),
            Triple(rect(132f, 799f, 902f, 840f), 807f, 836f),
            Triple(rect(132f, 840f, 247f, 881f), 853f, 877f),
            Triple(rect(132f, 881f, 869f, 922f), 889f, 918f),
            Triple(rect(132f, 922f, 934f, 963f), 930f, 956f),
            Triple(rect(132f, 963f, 329f, 1004f), 971f, 1000f),
            Triple(rect(132f, 1045f, 738f, 1086f), 1053f, 1082f),
            Triple(rect(132f, 1086f, 410f, 1127f), 1094f, 1118f),
            Triple(rect(132f, 1127f, 492f, 1168f), 1135f, 1164f),
            Triple(rect(132f, 1168f, 263f, 1209f), 1176f, 1202f),
            Triple(rect(132f, 1209f, 312f, 1250f), 1217f, 1246f),
            Triple(rect(132f, 1250f, 148f, 1291f), 1257f, 1285f),
            Triple(rect(185f, 1400f, 951f, 1451f), 1409f, 1444f),
            Triple(rect(185f, 1451f, 854f, 1502f), 1460f, 1495f),
            Triple(rect(100f, 1553f, 968f, 1604f), 1562f, 1597f),
            Triple(rect(100f, 1604f, 267f, 1655f), 1613f, 1647f),
        )
        val lines = rows.mapIndexed { i, (r, _, _) -> NoteTextLine(rect = r, blockId = 0, index = i) }
        val ink = rows.map { (r, top, bottom) -> rect(r.left, top, r.right, bottom) }
        val bubbles = place(
            notes = listOf(
                noteInk(13L, listOf(rect(656f, 799f, 705f, 840f)), "这个会放哪里?"),
                noteInk(14L, listOf(rect(738f, 799f, 836f, 840f)), "再加一个批注，看看放哪里。"),
                noteInk(15L, listOf(rect(853f, 799f, 885f, 840f)), "这里也有批注，会放在哪里呢?"),
                noteInk(16L, listOf(rect(132f, 840f, 247f, 881f)), "什么意思?"),
            ),
            textInk = ink,
            textLines = lines,
            arrowInk = ink,
            contentLeft = 100f,
            contentRight = 968f,
            contentBottom = 1875f,
            pageRight = 1068f,
            pageBottom = 1946f,
            fontPx = 40.84f,
        )
        val dbg = bubbles.joinToString(" | ") {
            "${it.annotationId}@(${it.leftPx.toInt()},${it.topPx.toInt()}-" +
                "${(it.leftPx + it.widthPx).toInt()},${boxOf(it).bottom.toInt()})"
        }
        assertEquals("四条都要留住：$dbg", 4, bubbles.size)
        assertTrue("四条都要整句读完：$dbg", bubbles.none { it.compact })
        // 新口径（§3.2）：候选按「类别 → 距离」贪心分配，别处先占走时后到的批注会落到隔行，
        // 所以不再要求「离自己墨迹 ≤ 1rem」；仍要求它落在附近（不超过 5 行）、不重叠、整句可读。
        val small = bubbles.first().fontPx
        val smallLine = small * NOTE_BUBBLE_LINE_RATIO
        val anchorInk = mapOf(
            13L to rect(656f, 799f, 705f, 840f),
            14L to rect(738f, 799f, 836f, 840f),
            15L to rect(853f, 799f, 885f, 840f),
            16L to rect(132f, 840f, 247f, 881f),
        )
        for (b in bubbles) {
            val gap = gapBetween(boxOf(b), anchorInk.getValue(b.annotationId))
            assertTrue(
                "批注 ${b.annotationId} 离自己的墨迹太远（${gap}px）：$dbg",
                gap <= 5f * smallLine,
            )
        }
        for (i in bubbles.indices) {
            for (j in i + 1 until bubbles.size) {
                assertTrue(
                    "批注 ${bubbles[i].annotationId} / ${bubbles[j].annotationId} 重叠：$dbg",
                    !boxOf(bubbles[i]).overlaps(boxOf(bubbles[j])),
                )
            }
        }
        // 「boxes」不许占住「popcorn」左上那一格（用户原话：它把 popcorn 的批注逼到了最右边）。
        val boxes = boxOf(bubbles.single { it.annotationId == 14L })
        val popcorn = boxOf(bubbles.single { it.annotationId == 16L })
        assertTrue(
            "boxes 不许压在 popcorn 左上的空上：$dbg",
            !boxes.overlaps(rect(132f, 799f, 247f, 840f)),
        )
        // 「popcorn」要留在本行附近、靠左半边，而不是被挤到页面右边去。
        assertTrue("popcorn 不许飞到右边：$dbg", popcorn.left < 500f)
        assertTrue(
            "popcorn 该贴着本行（`popcorn` 那一行 840-881）：$dbg",
            popcorn.bottom >= 840f - small && popcorn.top <= 881f + small,
        )
    }

    /**
     * 真机复现（2026-11-24「在几章中」）：紧邻的右下明明是空的，批注却被摆到下方 1rem 处。
     *
     * 这一屏的下一行很短（文字到 852 就结束），它右侧那块空白从行距里一直连到下面。
     * 「正下」那族的框落在空白带最左端时，左缘（854）已经越过「首字偏右一个字」（807），
     * 按最终几何它够得上「右下」的资格；但它比真正贴身的那格往左 13px，
     * 旧名次先比横向偏移，于是这个**往下推了 1em** 的框排到了前面。
     * 这里锁住：斜向内部先比真实距离，贴身那格赢。
     */
    @Test
    fun `the below right corner hugging the line beats the one pushed a line down`() {
        val lines = listOf(
            NoteTextLine(rect(163f, 1082f, 985f, 1133f), blockId = 0, index = 0, inkTop = 1090f, inkBottom = 1127f),
            NoteTextLine(rect(100f, 1167f, 1128f, 1218f), blockId = 0, index = 1, inkTop = 1175f, inkBottom = 1210f),
            NoteTextLine(rect(100f, 1218f, 1128f, 1269f), blockId = 0, index = 2, inkTop = 1226f, inkBottom = 1261f),
            NoteTextLine(rect(100f, 1269f, 852f, 1320f), blockId = 0, index = 3, inkTop = 1276f, inkBottom = 1312f),
            NoteTextLine(rect(100f, 1320f, 1108f, 1371f), blockId = 0, index = 4, inkTop = 1328f, inkBottom = 1363f),
            NoteTextLine(rect(100f, 1371f, 1108f, 1422f), blockId = 0, index = 5, inkTop = 1379f, inkBottom = 1414f),
        )
        val b = place(
            notes = listOf(noteInk(8, listOf(rect(785f, 1218f, 922f, 1269f)), "用几章来")),
            textInk = lines.map { it.rect },
            textLines = lines,
            contentLeft = 100f,
            contentRight = 1213f,
            contentBottom = 1507f,
            pageRight = 1264f,
            pageBottom = 1507f,
            fontPx = 22f,
        ).single()
        assertTrue(
            "该紧贴本行下沿（top≈1271），不是被推到下方 1rem（≈1291）；实际 top=${b.topPx} left=${b.leftPx}",
            b.topPx < 1276f,
        )
        assertTrue(
            "该落在右下角（左缘越过首字偏右一个字＝807）；实际 left=${b.leftPx}",
            b.leftPx > 807f,
        )
    }

    /**
     * 真机复现（桌面样例页 534×973，2026-11-23）：「of」的框底（797）到字顶（806.9）只剩十来个像素。
     *
     * 2026-12-08 定口（真机「不足以引发质的形变。」）：正上 / 正下的引线**一律竖着收尾**。
     * 竖缝短到画不下箭头也照画、箭头按末段缩，不再从框边竖下去、再横着扎进字的侧面——
     * 读者看到的是一条横线戳在字边上，看不出它指的是哪个字。
     */
    @Test
    fun `short vertical gap still points straight down at the word`() {
        val row = rect(132f, 799f, 901.7f, 840f)
        val of = listOf(
            rect(852.5f, 811.9f, 868.5f, 830.9f),
            rect(869.9f, 806.9f, 883.9f, 829.9f),
        )
        // 同一行左边还有「boxes」那五个字：它们是障碍，也是「引线为什么不能横着抹过来」的一半原因。
        val boxes = listOf(
            rect(755.3f, 806.9f, 770.3f, 830.9f),
            rect(770.7f, 811.9f, 786.7f, 830.9f),
            rect(787f, 812.9f, 804f, 829.9f),
            rect(803.4f, 811.9f, 819.4f, 830.9f),
            rect(820.8f, 811.9f, 834.8f, 830.9f),
        )
        val bubble = rect(628.34f, 756.42f, 1053.3f, 797f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = of,
            glyphs = of + boxes,
            lineH = 40.54f,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(row),
            targetInk = of,
            rowBoxEntry = true,
            underlineBands = listOf(rect(852.5f, 834f, 885.3f, 837f)),
            cornerInk = listOf(rect(852.5f, 799f, 885.3f, 840f)),
            pageLines = listOf(rect(852.5f, 834f, 885.3f, 837f)),
            otherBubbles = listOf(rect(390.63f, 756.42f, 609.76f, 797f)),
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("只画一根竖线（两段三点都不该有）：$pts", 2, pts.size)
        assertEquals("从框底竖着下去：$pts", bubble.bottom, pts[0].y, 0.01f)
        assertTrue("要竖：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertTrue("箭头朝下：$pts", pts[1].y > pts[0].y + 5f)
        assertTrue(
            "竖段要落在字身上（指向这个字，不是字的侧面）：$pts",
            pts[0].x >= of.first().left && pts[0].x <= of.last().right,
        )
        assertTrue("末段止于字的上沿：$pts", pts[1].y <= of.last().top + 2.5f)
    }

    /**
     * 真机 313（2026-12-08，章 373 / 页 4404-4834）：批注「相邻批注在左右侧留出引线空间。」
     * 的框落在原文正下方 6.7px（高亮底色下边 1329，框上边也是 1329），框比选区还宽、
     * 横向把选区末端（「。」）盖在下面。
     *
     * 高亮标注的箭头**不许进高亮底色**（规则第 9 条，没有例外），竖着进只剩 0~3px；
     * 框与选区横向错开、框左边到空白左界还有一条走廊时改画「先横后竖」的 L：
     * 从框左边横出去、在**框的横向范围之外**竖直落到行盒边框，箭头照样指着一个字。
     */
    @Test
    fun `below note leaves through the corridor and points up at a glyph`() {
        val row = rect(760f, 1266f, 1246f, 1329f)
        val glyphs = buildList {
            var x = 783f
            while (x < 1218f) {
                add(rect(x, 1279f, min(x + 43.5f, 1218f), 1322f))
                x += 43.5f
            }
        }
        val bubble = rect(1014.7f, 1329f, 1693f, 1389.3f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = glyphs,
            glyphs = glyphs,
            lineH = 60.2f,
            side = NoteSide.BELOW,
            lineBoxes = listOf(row),
            targetInk = glyphs,
            otherBubbles = listOf(rect(1247f, 1393.6f, 1454.6f, 1453.9f)),
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("落点停在行盒边框上（不进高亮底色）：$pts", row.bottom, pts.last().y, 0.01f)
        assertEquals("末段方向要竖（弧的末端切线沿竖腿）：$arrow", 0f, endDir(arrow).x, 0.01f)
        assertTrue("箭头朝上：$arrow", endDir(arrow).y < 0f)
        assertTrue("竖段要落在框的横向范围之外：$pts", pts.last().x < bubble.left - 0.5f)
        assertTrue(
            "竖段要落在一个字身上（不是字缝、也不是选区边框）：$pts",
            glyphs.any { it.left <= pts.last().x && it.right >= pts.last().x },
        )
        assertTrue("横向跨度不超过一个 em：$pts", abs(pts.first().x - pts.last().x) <= 60.2f + 0.5f)
    }

    /**
     * 真机「多小？」（2026-12-08）：选区「小幅度」后面紧跟着正文（「的时」），批注框在
     * 选区的右上。竖段落在选区的右边界时正好是「度」与「的」之间那条字缝，箭头看着像
     * 指着选区的边框；收进端字里也不能贴在它的左沿上（半个行高比一个汉字还宽，收进来
     * 又回到了字的边上）——落在**字心**才算指着这个字。
     */
    @Test
    fun `arrow lands on the centre of the last glyph instead of the selection border`() {
        val row = rect(132f, 799f, 901.7f, 840f)
        val sel = listOf(
            rect(800f, 806.9f, 844f, 830.9f),
            rect(844f, 806.9f, 888f, 830.9f),
            rect(888f, 806.9f, 932f, 830.9f),
        )
        // 选区后面紧跟着正文：竖段落在这条字缝里就是指着选区边框。
        val next = rect(932f, 806.9f, 976f, 830.9f)
        val bubble = rect(700f, 756.42f, 900f, 797f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = sel,
            glyphs = sel + next,
            lineH = 56f,
            side = NoteSide.ABOVE,
            lineBoxes = listOf(row),
            targetInk = sel,
            rowBoxEntry = true,
            underlineBands = listOf(rect(800f, 834f, 932f, 837f)),
            cornerInk = listOf(rect(800f, 799f, 932f, 840f)),
            pageLines = listOf(rect(800f, 834f, 932f, 837f)),
        )
        val pts = arrowPoints(arrow!!)
        val last = sel.last()
        assertEquals("箭头落在端字的字心：$pts", last.center.x, pts.last().x, 0.5f)
        assertTrue("落点要在端字里面，不能贴在字沿上：$pts", pts.last().x < last.right - 2f)
        assertTrue("也不能越过端字跑到字缝里：$pts", pts.last().x > last.left + 2f)
    }

    /**
     * 真机复现（桌面样例页 534×973，2026-11-23）：「boxes」的框（右下 795.3/750.5）正下方被
     * 「of」的框（628.3–1053.3 / 756.4–797）堵死，只有两块邻框之间 x≈610–628 那条竖缝能下去。
     *
     * 旧实现在这条缝上只按「离目标字近」截前 6 条候选，缝被一排字边挤掉，引线只好从框的最左端
     * （x≈420）出去、贴着框底横抹过去（用户：「明明放在左上角，引线为什么要从最左边拉过来？」）。
     */
    @Test
    fun `corner note leaves through the corridor beside the neighbouring bubble`() {
        val row = rect(132f, 799f, 901.7f, 840f)
        val boxes = listOf(
            rect(755.3f, 806.9f, 770.3f, 830.9f),
            rect(770.7f, 811.9f, 786.7f, 830.9f),
            rect(787f, 812.9f, 804f, 829.9f),
            rect(803.4f, 811.9f, 819.4f, 830.9f),
            rect(820.8f, 811.9f, 834.8f, 830.9f),
        )
        val bubble = rect(399.77f, 709.96f, 795.32f, 750.54f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = boxes,
            glyphs = boxes,
            lineH = 40.54f,
            side = NoteSide.ABOVE_LEFT,
            lineBoxes = listOf(row),
            targetInk = boxes,
            cornerInk = listOf(rect(737.9f, 799f, 836.2f, 840f)),
            otherBubbles = listOf(
                rect(390.63f, 756.42f, 609.76f, 797f),
                rect(628.34f, 756.42f, 1053.3f, 797f),
            ),
        )
        val pts = arrowPoints(arrow!!)
        assertEquals("第一段从框底竖着下去：$pts", bubble.bottom, pts[0].y, 0.01f)
        assertTrue(
            "起点要落在两块邻框之间那条缝里（610–628），不许从框的最左端绕：$pts",
            pts[0].x >= 609.76f && pts[0].x <= 628.34f,
        )
        val end = pts.last()
        assertTrue("末段要横着走到「boxes」上方：$pts", end.y in 795f..800f)
        assertTrue("箭头要落在「boxes」的横向范围里：$pts", end.x in 737.9f..836.2f)    }

    /**
     * 真机 2026-12-07（313 / 318）：313 的选区在满行行末，下一行只排了半行（右端 956），
     * 它脚下整块二维空白空着。若 1rem 走廊按「原文凸出多少」算（把下一行正文占掉的地方也算成
     * 走廊），贴身那格会被判成「走廊只有 2px」直接丢掉，313 只能退到上一行，「变化」于是
     * 占走了它脚边的位置。走廊必须按**真空白**量，长批注在同距争这块空白时先占。
     */
    @Test
    fun `long note keeps the blank right below its line and wins it over a short one`() {
        fun glyphRow(y0: Float, y1: Float, right: Float) = buildList {
            var x = 125f
            while (x < right) {
                add(rect(x, y0, min(x + 41.27f, right), y1))
                x += 41.27f
            }
        }
        val text = glyphRow(1079f, 1122f, 1715f) +
            glyphRow(1147f, 1190f, 1715f) +
            glyphRow(1218f, 1258f, 956f) +
            glyphRow(1288f, 1330f, 1715f)
        fun inkOnRow(y0: Float, y1: Float, left: Float, right: Float) = text.filter {
            it.top >= y0 && it.bottom <= y1 && it.right > left && it.left < right
        }
        val bubbles = place(
            notes = listOf(
                noteInk(
                    313,
                    listOf(rect(806.6f, 1134f, 1260.6f, 1202f)),
                    "不足以引发质的形变。",
                    ink = inkOnRow(1147f, 1190f, 806.6f, 1260.6f),
                ),
                noteInk(
                    318,
                    listOf(rect(1115f, 1270f, 1205f, 1338f)),
                    "变化",
                    ink = inkOnRow(1288f, 1330f, 1115f, 1205f),
                ),
            ),
            textInk = text,
            arrowInk = text,
            textLines = listOf(
                NoteTextLine(rect(125f, 1066f, 1715f, 1134f), 0, 0),
                NoteTextLine(rect(125f, 1134f, 1715f, 1202f), 0, 1),
                NoteTextLine(rect(125f, 1202f, 956f, 1270f), 0, 2),
                NoteTextLine(rect(125f, 1270f, 1715f, 1338f), 0, 3),
            ),
            contentLeft = 125f,
            contentRight = 1715f,
            contentBottom = 2800f,
            pageRight = 1840f,
            pageBottom = 2800f,
            fontPx = 62.5f,
        ).associateBy { it.annotationId }
        val long = bubbles.getValue(313)
        assertTrue("313 不该退成小图标：$long", !long.compact)
        // 新口径（§2.2）：行距不单独建区，313 落在**下一行右侧**那块空白里，与下一行文字同基线；
        // 框边仍要越过 956 那段短行正文的 1rem 真空，不压字。
        assertTrue(
            "313 落在下一行右侧的空白（top≈1225），实际 top=${long.topPx}",
            long.topPx >= 1202f - 0.5f && long.topPx < 1288f,
        )
        assertTrue(
            "313 的框落在短行右端之外（区从 956 那条字缘起算）：left=${long.leftPx}",
            long.leftPx >= 956f - 0.5f,
        )
        assertTrue(
            "313 不压正文：${boxOf(long)}",
            text.none { boxOf(long).overlaps(it) },
        )
        // 引线：高亮标注一律停在行盒 / 高亮底色的外侧（规则第 9 条，没有例外），
        // 不退回字墨迹；竖缝不够时靠「先横后竖」的 L 把它画出来。
        // 这块空白在合成数据里被 318 占住了 313 左边的走廊（真机 318 在下一格），
        // 所以这里只验端点在底色外侧；走廊可用时的形态见「below note leaves through the corridor」。
        val pts = arrowPoints(long.arrow!!)
        assertEquals("高亮端点停在行盒 / 底色外侧：$pts", 1202f, pts.last().y, 1f)
    }

    /**
     * 没有底色 / 边框时，**放不放得下**按字墨迹量，框本身不缩（2026-12-08 用户定口）。
     *
     * 批注自己的行距就是读者看到的默认间距，不能因为「框是透明的」就把它删掉：
     * 一行框仍是 1.38em（`lines × 行高`），只是判定空白够不够时看 0.95em 的字墨迹。
     */
    @Test
    fun `unframed fit measures the ink while the box keeps its line height`() {
        val body = 60.7f
        val unframed = NoteMetrics(NoteStyle.forBody(body), framed = false)
        val framed = NoteMetrics(NoteStyle.forBody(body), framed = true)
        // 两行正文之间 46px 的净空：字墨迹 41.5px 放得下，整行行盒 60.3px 放不下。
        val gap = 46f
        val fit = noteBoxFit("弹性形变", unframed, 600f, gap)
        assertEquals("一行字墨迹放得下 46px 空白", 1, fit.lines)
        assertEquals("框高仍是整行行盒，不缩成字墨迹", unframed.lineH, fit.height, 0.6f)
        assertEquals(
            "带底色 / 边框的框是实心的，仍按整行行盒算",
            0,
            noteBoxFit("弹性形变", framed, 600f, gap).lines,
        )
    }

    /**
     * 真机 2026-12-08（313 / 318）：旁注没有底色 / 边框时，「放不放得下」按字墨迹量。
     *
     * 「变化」正上方那段 46px 的段间空白，一行框 60.3px 放不下、字墨迹 41.5px 放得下：
     * 318 于是能落回「变化」正上方（横向错开 1rem 走 L 形引线），不再被挤到 110px 外；
     * 带底色 / 边框时框是实心的，仍按整行行盒判，挤不进这条缝。
     *
     * 2026-12-11 用户定口（名次横向差折半）之后，这条缝只在**右侧确实没有一行位**时才用：
     * 本行右边还有一行放得下的空档时，318 落在「变化」右侧同一行——横向差再大也是同一行，
     * 比挤进上方的段间缝更容易看出它指哪句。两种版面都在这里锁住。
     */
    @Test
    fun `an unframed note may sit in the paragraph gap above its line`() {
        fun glyphs(left: Float, y0: Float, y1: Float, right: Float) = buildList {
            var x = left
            while (x < right) {
                add(rect(x, y0, min(x + 41.27f, right), y1))
                x += 41.27f
            }
        }
        fun glyphRow(y0: Float, y1: Float, right: Float) = glyphs(125f, y0, y1, right)
        val text = glyphRow(1279f, 1322f, 1715f) +
            glyphRow(1344f, 1387f, 1715f) +
            glyphRow(1455f, 1498f, 1210f) +
            // 真机这一页「变化」下方紧贴着另一条长批注（蓝字），下方没有空白可用。
            // 这里用一行满宽墨迹占住，等价于「下方放不下」，把 318 逼回上方的段间空白。
            glyphRow(1513f, 1551f, 1715f)
        // 另一种版面：本行右侧也排满了正文，一行位不存在，318 只能进上方的段间缝。
        val textRightFilled = text + glyphs(1210f, 1455f, 1498f, 1715f)
        fun inkOnRow(y0: Float, y1: Float, left: Float, right: Float) = text.filter {
            it.top >= y0 && it.bottom <= y1 && it.right > left && it.left < right
        }
        fun placeFor(framed: Boolean, rightFilled: Boolean = false) = place(
            notes = listOf(
                noteInk(
                    313,
                    listOf(rect(780f, 1268f, 1247f, 1333f)),
                    "相邻批注在左右侧留出引线空间。",
                    ink = inkOnRow(1279f, 1322f, 780f, 1247f),
                ),
                noteInk(
                    318,
                    listOf(rect(1049f, 1444f, 1155f, 1509f)),
                    "变化",
                    ink = inkOnRow(1455f, 1498f, 1049f, 1155f),
                ),
            ),
            textInk = if (rightFilled) textRightFilled else text,
            arrowInk = if (rightFilled) textRightFilled else text,
            textLines = listOf(
                NoteTextLine(rect(125f, 1268f, 1715f, 1333f), 0, 0),
                NoteTextLine(rect(125f, 1333f, 1715f, 1398f), 0, 1),
                // 「变化」这一行在真机上另起一段（块号不同）：它上方那段才是**段间距区**
                // （行距本身不建区，§2.2）。
                NoteTextLine(rect(125f, 1444f, 1210f, 1509f), 1, 2),
                NoteTextLine(rect(125f, 1509f, 1715f, 1575f), 1, 3),
            ),
            contentLeft = 125f,
            contentRight = 1715f,
            contentBottom = 2800f,
            pageRight = 1840f,
            pageBottom = 2800f,
            fontPx = 60.7f,
            noteFramed = framed,
        ).associateBy { it.annotationId }
        val inkTop = NoteMetrics(NoteStyle.forBody(60.7f), framed = false).inkTopInset
        val unframed = placeFor(false).getValue(318)
        assertTrue("318 不该退成小图标：$unframed", !unframed.compact)
        // 本行右侧还有一行位：横向差折半后它比上方的段间缝更近，318 落在同一行右边。
        assertTrue(
            "318 该落在「变化」右侧同一行（右侧还有一行位）：left=${unframed.leftPx} top=${unframed.topPx}",
            unframed.leftPx > 1155f,
        )
        assertTrue(
            "318 不跳到隔行：top=${unframed.topPx}",
            unframed.topPx + inkTop < 1509f,
        )
        assertTrue(
            "318 的引线指向「变化」：${arrowPoints(unframed.arrow!!)}",
            arrowPoints(unframed.arrow!!).last().x in 1049f..1155f,
        )
        // 本行右侧排满正文（没有一行位）：退回上方的段间缝，引线末段竖着收尾，
        // 落在行盒边（1444）到字墨迹顶（1455）之间。
        val gap = placeFor(false, rightFilled = true).getValue(318)
        assertTrue("318 不该退成小图标：$gap", !gap.compact)
        assertTrue(
            "318 的字墨迹要落在「变化」上方（行盒顶 1444 之上）：top=${gap.topPx}",
            gap.topPx + inkTop < 1444f,
        )
        assertTrue(
            "318 的字墨迹底也要在「变化」的字墨迹顶（1455）之上：top=${gap.topPx}",
            gap.topPx + inkTop + NoteMetrics(NoteStyle.forBody(60.7f), framed = false)
                .inkHeight(gap.maxLines) <= 1455f + 1f,
        )
        val pts = arrowPoints(gap.arrow!!)
        assertEquals("末段要竖着：${gap.arrow}", 0f, endDir(gap.arrow!!).x, 0.5f)
        assertTrue("箭头要停在行盒边与字墨迹之间：$pts", pts.last().y in 1444f..1455f)
        assertTrue(
            "箭头要落在「变化」的横向范围里：$pts",
            pts.last().x in 1049f..1155f,
        )
        val framed = placeFor(true).getValue(318)
        assertTrue(
            "带底色 / 边框时整行行盒挤不进 46px 的缝：top=${framed.topPx} h=${framed.heightPx}",
            framed.compact || framed.topPx + inkTop >= 1444f,
        )
    }

    /**
     * 近侧那 1rem 量到读者**看得见的那条边**（2026-12-09 定口）。
     *
     * 有底色 / 边框时框边就是那条边：1rem 从正文墨迹到框边。框透明时框边看不见，
     * 框里那层 0.35em 内边距是纯空白，读者看到的是 1.35em——扣掉它，让批注的**字**
     * 离正文墨迹正好 1rem（引线的横段也随之短同样的 0.35em）。
     */
    @Test
    fun `the side gap ends at the visible edge of the bubble`() {
        val framed = NoteMetrics(NoteStyle.forBody(50f), framed = true)
        val unframed = NoteMetrics(NoteStyle.forBody(50f), framed = false)
        assertEquals("有框：1rem 停在框边", framed.sideGap, framed.nearGapX, 0.01f)
        assertEquals(
            "透明：框边只让出 1rem − 内边距，字才在 1rem 上",
            unframed.sideGap - unframed.padX,
            unframed.nearGapX,
            0.01f,
        )
    }

    /** 同一条几何、只切框的有无：透明框的**框边**更靠里，但批注的字仍在 1rem 上。 */
    @Test
    fun `a transparent note puts its text one em from the line`() {
        fun placeFramed(framed: Boolean): NoteBubble {
            val anchor = rect(0f, 0f, 200f, 40f)
            val next = rect(0f, 40f, 600f, 80f)
            return place(
                notes = listOf(noteInk(1, listOf(anchor))),
                textInk = listOf(anchor, next),
                noteFramed = framed,
            ).single()
        }
        val m = NoteMetrics(NoteStyle.forBody(20f), framed = false)
        val framed = placeFramed(true)
        val unframed = placeFramed(false)
        assertEquals("有框：框边在 1rem 处", 200f + m.sideGap, framed.leftPx, 0.5f)
        assertEquals("透明：框边让出内边距", 200f + m.sideGap - m.padX, unframed.leftPx, 0.5f)
        assertEquals("透明：批注的字仍在 1rem 处", 200f + m.sideGap, unframed.leftPx + m.padX, 0.5f)
    }

    /**
     * 真机 2026-12-09「尝试」：框生成时在行末 1rem 处，随后为「离锚点更近」横向滑进右边那片空白，
     * 一路滑到句号旁只剩 2px —— 读者看到的是「左侧没有空隙了」。
     *
     * 与这一行并排（纵向相交）的框，近侧那 1rem 是**硬约束**：就近滑动只能在它之外找位置。
     */
    @Test
    fun `sliding into the blank keeps one em from the line end`() {
        // 行盒 0..500，句号的墨迹只到 470：右侧空白从 470 + 2px 才开始。
        val row = NoteTextLine(rect(0f, 0f, 500f, 40f), blockId = 0, index = 0, inkLeft = 0f, inkRight = 470f)
        val anchor = rect(150f, 5f, 250f, 35f)
        val next = rect(0f, 40f, 600f, 80f)
        val bubbles = place(
            notes = listOf(noteInk(1, listOf(anchor), "加个批注看看")),
            textInk = listOf(rect(0f, 0f, 470f, 40f), next),
            arrowInk = listOf(anchor),
            textLines = listOf(row, NoteTextLine(next, blockId = 0, index = 1)),
        )
        val b = bubbles.single()
        val m = NoteMetrics.forBody(20f)
        assertTrue(
            "并排的框要留出行末 1rem，不能滑到 ${b.leftPx}",
            b.leftPx + 0.5f >= 470f + m.nearGapX,
        )
    }

    /**
     * 同上那条约束的单元级检查：原地被占、只能滑进空白时，也不许滑到行末 1rem 以内。
     *
     * 空白左缘（472）比候选原位（470 + 1rem）更靠左、也更靠近锚点：没有硬约束时它会滑到 472。
     */
    @Test
    fun `slide within a blank respects the near floor`() {
        val m = NoteMetrics.forBody(20f)
        val floor = 470f + m.nearGapX
        val blank = rect(472f, 0f, 700f, 200f)
        val c = NoteCandidate(
            annotationId = 1,
            rect = rect(floor, 0f, floor + 80f, 20f),
            freeRect = blank,
            lines = 1,
            complete = true,
            shownChars = 4,
            fixedSide = NoteSide.RIGHT,
            ring = 0,
            distance = m.nearGapX,
            nearFloorX = floor,
        )
        // 先到的那条占着框中右侧，逼它往旁边滑；左边那块（472）空着，也离锚点更近。
        val blocker = c.copy(
            annotationId = 2,
            rect = rect(560f, 0f, 640f, 20f),
            solid = rect(560f, 0f, 640f, 20f),
            nearFloorX = Float.NEGATIVE_INFINITY,
        )
        val slid = slideWithinBlank(
            c,
            listOf(rect(150f, 0f, 250f, 20f)),
            listOf(blocker),
            m.marginX,
            m.marginY,
            m.em,
            metrics = m,
        )
        assertTrue(
            "滑出来的位置也不能吃掉行末那 1rem：${slid?.rect?.left}",
            slid == null || slid.rect.left >= floor - 0.01f,
        )
    }

    /**
     * 整句连扩展也放不下时退小图标（2026-12-17 定口：框永远是一个矩形，
     * 单区放不下时逐个串连续空白区扩出矩形框——§3.5；扩完仍放不下按 §3.6 退）。
     * 这页右侧空白只有 54px 宽：一行折 4 字，规则 7 又把折行数封在 4 行——
     * 整句 20 字要 5 行，四个区串成一个框也装不下。
     */
    @Test
    fun `long note that fits no single region collapses to icon`() {
        // 四行正文都排到 x=140，右边只剩一条窄缝：整句在任何单区里都放不下。
        val rows = (0 until 4).map { i -> rect(0f, i * 40f, 140f, i * 40f + 40f) }
        val textLines = rows.mapIndexed { i, r -> NoteTextLine(r, blockId = 0, index = i) }
        val long = "批".repeat(20)
        val b = place(
            notes = listOf(noteInk(1, listOf(rows.first()), long)),
            textInk = rows,
            contentRight = 200f,
            pageRight = 200f,
            contentBottom = 160f,
            pageBottom = 160f,
            textLines = textLines,
            fontPx = 16f,
        ).single()

        assertTrue("任何单区都放不下时应退小图标：$b", b.compact)
        assertTrue("小图标不该有箭头", b.arrow == null)
    }

    /**
     * 真机「尝试」（2026-12-18 复查）：同行右侧单行批注。竖横竖的横段落进行间走廊、
     * 离框底只有一像素——引线从框底竖着出 1px 的 stub、横段贴着框底边框平行抹（影子），
     * 末折也只剩两像素。两条定口一起管这里：12-18「hairline 末腿不收弧」（省末折、
     * 横箭头与横段同向、停选区右边框外 2px）；10-31「横段会沿框边平行抹出影子时，
     * 出线口挪到它去向那一头的角上、先走一段再横走」——空地按**行进方向那一侧最近的
     * 可见墨迹**量（选区上缘在出线上方，按它量会让空地为负、整条角+stub 被跳过）。
     * 2026-12-25 统一末折规则后：贴框边的走廊（≤2px）直接不走，横段取真缝、影子自消。
     */
    @Test
    fun `side single-line leader never runs parallel along the bubble bottom border`() {
        // 真机现场：选区两字的墨迹 (309.5,1297)-(401.5,1343)、行盒 (309.5,1285)-(401.5,1354)；
        // 框 (599.8,1298.7)-(875.6,1354.5) 贴选区右边同一行，选区与框之间是同一行正文
        //（挡住「从框中点横出去」）；下一行正文顶 1368，框底往下的走廊还有十来像素空地。
        val band = rect(309.5f, 1285f, 401.5f, 1354f)
        val sel = listOf(rect(309.5f, 1297f, 355.5f, 1343f), rect(355.5f, 1297f, 401.5f, 1343f))
        val afterSel = listOf(
            rect(401.5f, 1297f, 447.5f, 1343f),
            rect(447.5f, 1297f, 493.5f, 1343f),
            rect(493.5f, 1297f, 539.5f, 1343f),
            rect(539.5f, 1297f, 558.5f, 1343f),
        )
        val prevRow = listOf(rect(217.5f, 1229f, 263.5f, 1275f), rect(263.5f, 1229f, 309.5f, 1275f))
        val nextRow = listOf(
            rect(218.5f, 1368f, 264.5f, 1414f),
            rect(264.5f, 1368f, 310.5f, 1414f),
            rect(400f, 1368f, 446f, 1414f),
            rect(450f, 1368f, 496f, 1414f),
            rect(500f, 1368f, 546f, 1414f),
            rect(550f, 1368f, 596f, 1414f),
        )
        val bubble = rect(599.8f, 1298.7f, 875.6f, 1354.5f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = sel,
            glyphs = prevRow + sel + afterSel + nextRow,
            lineH = 69f,
            side = NoteSide.RIGHT,
            lineBoxes = listOf(rect(217.5f, 1216f, 1183.5f, 1285f), band, rect(217.5f, 1354f, 1715f, 1423f)),
            targetInk = sel,
            cornerInk = sel,
            noteLines = 1,
        )
        assertTrue("引线条得画得出来", arrow != null)
        // 2026-12-25 统一末折规则：这一支就是①'（竖 stub + 横段，框角收圆角）；走廊取
        // 框底往下的真缝（离框底 6.8px），影子自然消失——10-31 的「出线口挪角」不再需要。
        val pts = arrowPoints(arrow!!)
        assertEquals("竖 stub + 横段：$pts", 3, pts.size)
        val tip = pts.last()
        assertTrue("出线仍在框底边：$pts", abs(pts[0].y - bubble.bottom) <= 1f)
        assertTrue("出线口落在框底横向范围内：$pts", pts[0].x in bubble.left..bubble.right)
        assertTrue("首段竖直：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        // 影子不能回来：贴着框底（8px 以内）的横段必须离边框至少 2px。
        val nearHoriz = pts.windowed(2).filter {
            abs(it[0].y - it[1].y) < 0.01f && abs(it[0].y - bubble.bottom) <= 8f
        }
        assertTrue("贴框横段必须让开边框：$pts", nearHoriz.all { it[0].y >= bubble.bottom + 2f })
        assertTrue("横段离框底要有一段看得见的 stub：$pts", tip.y >= bubble.bottom + 3f)
        // 箭头停选区右边框外 2px、落在选区下边外（不扎进底色、也不往下深挖）。
        assertEquals("箭头停选区右边框外 2px：$pts", band.right + 2f, tip.x, 0.5f)
        assertTrue("箭头落在选区下边外：$pts", tip.y in band.bottom..band.bottom + 12f)
        val d = endDir(arrow)
        assertTrue("箭头要沿横段指（与横线同向才是对齐）：$d", abs(d.y) < 0.5f && abs(d.x) > 0.5f)
    }

    /**
     * 真机「变化呢？」（2026-12-18 复查）：同行侧位单行批注，行间走廊紧、竖横竖的末腿
     * 只剩两三个像素。旧代码（侧位 minTail=1）把这种 hairline 末腿收成弧：弧看不见、
     * 箭头中轴落回横段，箭头与横线对不齐（真机末腿 4px、首腿 5.7px 正是这个形状）。
     * 12-18 定口把「不收弧」门槛扩到左右纯侧单行批注：末腿 <5px 省掉末折，横箭头与
     * 横段同向、停选区边框外 2px。2026-12-25 统一末折规则后：省末折这一支就是①'
     * （竖 stub + 横段、框角收圆角），箭头仍沿横段指；贴框边的走廊不走。
     */
    @Test
    fun `side single-line hairline geometry drops the tail onto the clean corridor`() {
        // 真机「尝试」的现场几何（见上一条用例）：选区带、框贴选区右边同一行、
        // 选区右侧到框之间是同一行正文（挡住「从框中点横出去」）、下一行正文与上行
        // 只留 4px 缝——引线从框底竖着出、走行间走廊，末腿只剩两三像素。
        // 差别只在框底抬高 2px（1356.5 → 1354.5）：首腿从 0.3px 长到一像素以上，
        // 旧代码（侧位门槛 1px）就会把这种末腿收成弧；真机「变化呢？」走的正是
        // 「首腿够长、末腿 hairline」这一支。
        val ink = rect(309.5f, 1285f, 401.5f, 1354f)
        val row = listOf(
            rect(405f, 1285f, 448f, 1354f),
            rect(452f, 1285f, 495f, 1354f),
            rect(499f, 1285f, 542f, 1354f),
            rect(546f, 1285f, 589f, 1354f),
        )
        val belowRow = listOf(
            rect(360f, 1358f, 430f, 1427f),
            rect(434f, 1358f, 504f, 1427f),
            rect(508f, 1358f, 578f, 1427f),
            rect(582f, 1358f, 640f, 1427f),
        )
        val bubble = rect(599.8f, 1296.7f, 875.6f, 1354.5f)
        val arrow = routeNoteArrow(
            bubble = bubble,
            inkRects = listOf(ink),
            glyphs = listOf(ink) + row + belowRow,
            lineH = 69f,
            side = NoteSide.RIGHT,
            lineBoxes = listOf(rect(0f, 1285f, 1920f, 1354f), rect(0f, 1358f, 1920f, 1427f)),
            targetInk = listOf(ink),
            cornerInk = listOf(ink),
            noteLines = 1,
        )
        assertTrue("应画得出箭头", arrow != null)
        // 2026-12-25 统一末折规则：①'（竖 stub + 横段，框角收圆角）。下方缝只 4px、走廊
        // 贴框边成影子（≤2px 不走）→ 上下同一把尺子，走上方那条干净走廊。
        val pts = arrowPoints(arrow!!)
        assertEquals("竖 stub + 横段：$pts", 3, pts.size)
        assertTrue("首段竖着出框：$pts", abs(pts[0].x - pts[1].x) < 0.01f)
        assertEquals("横箭头停选区右框外 2px：$pts", 401.5f + 2f, pts.last().x, 0.5f)
        val d = endDir(arrow)
        assertTrue("箭头要沿横段指（与横线同向才是对齐）：$d", abs(d.y) < 0.5f && abs(d.x) > 0.5f)
        // 贴着框底边框（2px 以内）的横段就是「平行影子」，不该存在（10-31 / 12-18 定口）。
        val parallel = pts.windowed(2).filter {
            abs(it[0].y - it[1].y) < 0.01f && abs(it[0].y - bubble.bottom) < 2f
        }
        assertTrue("引线不该贴着框边平行抹：$pts", parallel.isEmpty())
    }

    @Test
    fun `transparent bubble whose bottom nearly equals the gap mid still runs along the mid`() {
        // 真机「就像」（ch=373，2026-12-19）：橙色透明批注框底 1355.6 与上下两行墨迹中线
        // 1355.5 只差 0.1px（上一行字脚 1342、下一行字顶 1369）。旧判据要求中线高出框底
        // 半个像素以上才算「在框里」，这一截被判成框外后省略了不足 0.5px 的 stub，
        // 起止 y 却不同，正交校验失败退回枚举，横段落到框底上方贴着上一行字脚走。
        val rows = listOf(
            rect(217.5f, 1216f, 1183.5f, 1285f),
            rect(217.5f, 1285f, 585.5f, 1354f),
            rect(217.5f, 1354f, 1715f, 1423f),
            rect(125f, 1423f, 1715f, 1492f),
        )
        fun glyphRow(y0: Float, y1: Float, x0: Float, x1: Float, step: Float) = buildList {
            var x = x0
            while (x + 43f <= x1) {
                add(rect(x, y0, x + 43f, y1))
                x += step
            }
        }
        val anchor = listOf(
            rect(358.9f, 1437.5f, 404.5f, 1482.5f),
            rect(405.5f, 1437.5f, 451.7f, 1482.5f),
        )
        val glyphs = glyphRow(1230f, 1272f, 217.5f, 1183.5f, 46f) +
            glyphRow(1300f, 1342f, 217.5f, 558.5f, 46f) +
            glyphRow(1369f, 1411f, 217.5f, 1715f, 47f) +
            glyphRow(1437f, 1482f, 125f, 1715f, 47f)
        val wavy = rect(358.9f, 1481f, 451.7f, 1491f)
        fun route(solid: Boolean) = routeNoteArrow(
            bubble = rect(558.5f, 1298.7f, 1221.3f, 1355.6f),
            inkRects = anchor,
            glyphs = glyphs,
            lineH = 56.9f,
            side = NoteSide.ABOVE,
            lineBoxes = rows,
            targetInk = anchor,
            rowBoxEntry = true,
            underlineBands = listOf(wavy),
            pageLines = listOf(wavy),
            cornerInk = listOf(rect(358.9f, 1423f, 451.7f, 1492f)),
            noteLines = 1,
            bubbleSolid = solid,
        )
        val clear = route(solid = false)
        assertTrue("隔行错开的透明框要画得出引线：$clear", clear is NoteArrow.Elbow)
        val pts = arrowPoints(clear!!)
        val mid = (1342f + 1369f) * 0.5f
        assertEquals("横段走两行墨迹正中间，实际=$pts", mid, pts[0].y, 0.5f)
        assertEquals("横段保持水平，实际=$pts", pts[0].y, pts[1].y, 0.01f)
        assertEquals("透明框从左侧边横着出去，实际=$pts", 558.5f, pts[0].x, 0.5f)
        // 有底 / 边框时仍贴框底走（那条中线进框会被盖住）。
        val framed = route(solid = true)
        val framedPts = arrowPoints(framed!!)
        assertEquals("有框时横段贴框底，实际=$framedPts", 1355.6f, framedPts[0].y, 0.5f)
    }
}
