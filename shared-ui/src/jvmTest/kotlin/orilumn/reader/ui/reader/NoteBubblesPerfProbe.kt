package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.engine.skia.LineWindowDrawer
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.system.measureNanoTime

/**
 * 布点性能探针：不含断言，只打印各阶段耗时、文字测量次数与候选规模。
 *
 * 默认**不跑**（CI 与日常回归不受影响）：`ORILUMN_PERF=1 ./gradlew :shared-ui:jvmTest \
 * --tests "orilumn.reader.ui.reader.NoteBubblesPerfProbe"`。
 *
 * 基线（2026-10-24，10 条批注 / 30 行 / 723 个逐字墨迹）：单页 3886 次文字测量；
 * 目标见 `docs/新版批注规则-改造方案.md` §4.7（≤ 40 次、JVM ≤ 10ms）。
 *
 * `probe()` 只量布点本身（候选 / 摆位 / 引线，矩形页面模型）；
 * `fullPage()` 量**整页批注处理的总时间**——直接调生产的 [computePageNotes]
 * （后台车道跑的就是它），页面几何换成真 `LineWindowDrawer` 整形的 DrawLine，
 * 几何 / 逐字墨迹 / 障碍 / 高亮带 / 布点 / 引线全链都在内。
 */
class NoteBubblesPerfProbe {

    /**
     * 本线程累计分配字节数：真机上「每条候选 0.12ms」最可疑的就是短命对象太多
     * （JVM 有逃逸分析，光看耗时看不出来，所以直接量分配）。
     */
    private fun allocatedBytes(): Long {
        val mx = ManagementFactory.getThreadMXBean() as? ThreadMXBean ?: return 0L
        return mx.currentThreadAllocatedBytes
    }

    private class CountingSizer(
        private val delegate: NoteTextSizer = EstimatedNoteTextSizer,
        /** 每次测量额外消耗的纳秒：模拟 Compose TextMeasurer 的真实成本。 */
        private val fakeCostNanos: Long = 0L,
    ) : NoteTextSizer {
        var natural = 0
        var fits = 0
        override fun naturalWidth(text: String, fontPx: Float): Float {
            natural++
            burn(fakeCostNanos)
            return delegate.naturalWidth(text, fontPx)
        }

        override fun fit(text: String, fontPx: Float, widthPx: Float, maxLines: Int): NoteTextFit {
            fits++
            burn(fakeCostNanos)
            return delegate.fit(text, fontPx, widthPx, maxLines)
        }

        val calls: Int get() = natural + fits

        private fun burn(nanos: Long) {
            if (nanos <= 0L) return
            val end = System.nanoTime() + nanos
            while (System.nanoTime() < end) {
                // busy wait
            }
        }
    }

    private class CountingFront(private val inner: NoteTextSizer) : NoteTextSizer {
        var queries = 0
        override fun naturalWidth(text: String, fontPx: Float): Float {
            queries++
            return inner.naturalWidth(text, fontPx)
        }

        override fun fit(text: String, fontPx: Float, widthPx: Float, maxLines: Int): NoteTextFit {
            queries++
            return inner.fit(text, fontPx, widthPx, maxLines)
        }
    }

    private class Page(
        val lines: List<Rect>,
        val glyphs: List<Rect>,
        val textLines: List<NoteTextLine>,
    )

    private fun page(rows: Int = 30, chars: Int = 26): Page {
        val glyphs = ArrayList<Rect>()
        val lines = ArrayList<Rect>()
        val textLines = ArrayList<NoteTextLine>()
        val left = 72f
        val charW = 40f
        val lineH = 69f
        val inkH = 48f
        var y = 60f
        var block = 0
        var inBlock = 0
        for (row in 0 until rows) {
            val n = when (row % 9) {
                8 -> 14
                5 -> 19
                else -> chars
            }
            val top = y + (lineH - inkH) / 2f
            for (c in 0 until n) {
                glyphs += Rect(left + c * charW, top, left + (c + 1) * charW, top + inkH)
            }
            val lineRect = Rect(left, y, left + n * charW, y + lineH)
            lines += lineRect
            textLines += NoteTextLine(rect = lineRect, blockId = block, index = row)
            inBlock++
            if (inBlock >= 3 + (row % 5)) {
                block++
                inBlock = 0
                y += lineH + 22f
            } else {
                y += lineH
            }
        }
        return Page(lines, glyphs, textLines)
    }

    private fun notes(page: Page, n: Int, short: Boolean = false): List<NoteInk> {
        // 每条批注用不同文字：真实页面上一页十条批注不会都是同一句话，
        // 缓存命中率必须按「每条各自不同」来量，否则数字会虚高。
        val base = if (short) "短批注第" else "这一段批注要读完才看得明白，不能只剩几个字。第"
        return (0 until n).map { i ->
            val row = (i * 3 + 2) % page.textLines.size
            val line = page.textLines[row].rect
            val startX = line.left + 80f + (i % 4) * 120f
            val ink = listOf(Rect(startX, line.top + 10f, startX + 160f, line.top + 58f))
            NoteInk(
                annotationId = i + 1L,
                text = "$base${i + 1}条",
                argb = 0xFF3366CC.toInt(),
                rects = ink,
                arrowRects = page.glyphs.filter { g -> ink.any { g.overlaps(it) } },
            )
        }
    }

    private fun run(noteCount: Int, fakeMeasureNanos: Long, short: Boolean = false) {
        val page = page()
        val notes = notes(page, noteCount, short)
        val metrics = NoteMetrics.forBody(48f)
        val contentRight = 1128f

        var freeRects: List<Rect> = emptyList()
        val freeTime = measureNanoTime {
            freeRects = maximalFreeRects(
                bounds = Rect(metrics.edge, metrics.edge, 1200f - metrics.edge, 1800f - metrics.edge),
                obstacles = page.lines.map {
                    Rect(it.left - metrics.marginX, it.top - metrics.marginY, it.right + metrics.marginX, it.bottom + metrics.marginY)
                },
                minW = metrics.em * 1.2f,
                minH = metrics.lineH,
            )
        }

        val counter = CountingSizer(fakeCostNanos = fakeMeasureNanos)
        val sizer = CountingFront(CachingNoteTextSizer(counter))
        val candTime = measureNanoTime {
            for (n in notes) {
                noteCandidates(
                    note = n,
                    lines = page.textLines,
                    freeRects = freeRects,
                    metrics = metrics,
                    sizer = sizer,
                    charWidthPx = 48f,
                    contentRight = contentRight,
                )
            }
        }
        val candQueries = sizer.queries
        val candCalls = counter.calls
        sizer.queries = 0
        counter.natural = 0
        counter.fits = 0

        fun place(): List<NoteBubble> = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = page.lines, textLines = page.textLines, arrowInk = page.glyphs),
            contentLeft = 72f,
            contentRight = contentRight,
            contentBottom = 1700f,
            pageRight = 1200f,
            fontPx = 48f,
            pageBottom = 1800f,
            noteTextSizer = sizer,
        )
        // 先跑一次热身（JIT 未预热时单次数字没有参考价值），再取 3 次里最快的一次。
        var out: List<NoteBubble> = place()
        sizer.queries = 0
        counter.natural = 0
        counter.fits = 0
        var placeTime = Long.MAX_VALUE
        var placeTries = 0
        var placeAlloc = 0L
        var round = 0
        while (round < 3) {
            val allocBefore = allocatedBytes()
            val start = System.nanoTime()
            out = place()
            val spent = System.nanoTime() - start
            if (spent < placeTime) {
                placeTime = spent
                placeTries = noteArrowRouteTries
                placeAlloc = allocatedBytes() - allocBefore
            }
            round++
        }

        val bubbleRects = out.filterNot { it.compact }.associate { b ->
            b.annotationId to Rect(b.leftPx, b.topPx, b.leftPx + b.widthPx, b.topPx + b.heightPx)
        }
        var arrows = 0
        // 与生产同构：先前画的引线要算交叉，后画的才可能被「赢不了就放弃」掐掉。
        fun routeAll() {
            arrows = 0
            val drawn = ArrayList<NoteArrow>(out.size)
            for (b in out) {
                if (b.compact) continue
                val ink = notes.first { it.annotationId == b.annotationId }.arrowInk
                val self = bubbleRects.getValue(b.annotationId)
                val others = bubbleRects.filterKeys { it != b.annotationId }.values.toList()
                val a = routeNoteArrow(
                    bubble = self,
                    inkRects = ink,
                    glyphs = page.glyphs,
                    solids = emptyList(),
                    otherBubbles = others,
                    drawnArrows = drawn,
                    lineH = metrics.lineH,
                    side = null,
                )
                if (a != null) {
                    arrows++
                    drawn += a
                }
            }
        }
        noteArrowRouteTries = 0
        routeAll()
        var routeTime = Long.MAX_VALUE
        var routeTries = 0
        var routeAlloc = 0L
        var routeRound = 0
        while (routeRound < 3) {
            noteArrowRouteTries = 0
            val allocBefore = allocatedBytes()
            val start = System.nanoTime()
            routeAll()
            val spent = System.nanoTime() - start
            if (spent < routeTime) {
                routeTime = spent
                routeTries = noteArrowRouteTries
                routeAlloc = allocatedBytes() - allocBefore
            }
            routeRound++
        }
        println(
            "PERF notes=$noteCount kind=${if (short) "短" else "长"} fake=${fakeMeasureNanos / 1000}us " +
                "free=${freeTime / 1_000_000}ms " +
                "candidates=${candTime / 1_000_000}ms candQueries=$candQueries candReal=$candCalls " +
                "place=${placeTime / 1_000_000}ms placeQueries=${sizer.queries} " +
                "placeTries=$placeTries placeAlloc=${placeAlloc / 1024}KB " +
                "placeReal=${counter.calls}(${counter.natural}/${counter.fits}) " +
                "route=${routeTime / 1_000_000}ms tries=$routeTries routeAlloc=${routeAlloc / 1024}KB " +
                "arrows=$arrows bubbles=${out.size} " +
                "compact=${out.count { it.compact }} freeRects=${freeRects.size} glyphs=${page.glyphs.size}",
        )
    }

    @Test
    fun probe() {
        assumeTrue("性能探针默认不跑：设 ORILUMN_PERF=1", System.getenv("ORILUMN_PERF") != null)
        for (n in listOf(1, 10)) {
            for (short in listOf(false, true)) {
                run(n, fakeMeasureNanos = 0L, short = short)
                run(n, fakeMeasureNanos = 300_000L, short = short)
            }
        }
    }

    // ---- 整页总时间：生产同一份 computePageNotes + 真 LineWindowDrawer 几何 ----

    /**
     * 一页真实的 DrawLine：30 行密排正文（与 [page] 同一套疏密：每段 3~7 行、段后空 22px），
     * 字号 40、行盒 69，字符坐标连续（`charBase` 累加），批注区间按它落位。
     *
     * 与 [page] 的矩形模型不同，这里行框 / 逐字墨迹 / 划线带都由 [LineWindowDrawer]
     * 真整形量出——整页总时间的「几何」一段必须走生产同一条路才有数。
     */
    private fun drawLinePage(rows: Int = 30): List<DrawLine> {
        val pool = "床前明月光疑是地上霜举头望明月低头思故乡此曲只应天上有"
        val fontSize = 40f
        val lineH = 69f
        val lines = ArrayList<DrawLine>(rows)
        var y = 60f
        var charBase = 0
        var block = 0
        var inBlock = 0
        for (row in 0 until rows) {
            val n = when (row % 9) {
                8 -> 14
                5 -> 19
                else -> 26
            }
            val text = buildString(n) {
                for (c in 0 until n) append(pool[(row * 7 + c) % pool.length])
            }
            lines += DrawLine(
                text = text,
                range = 0 until n,
                yTop = y.toInt(),
                yBottom = (y + lineH).toInt(),
                alignment = TextAlign.LEFT,
                fontSizePx = fontSize,
                lineHeightRatio = lineH / fontSize,
                tag = "p",
                families = emptyList(),
                weight = 400,
                italic = false,
                monospace = false,
                letterSpacingEm = 0f,
                lineWidthPx = (n * fontSize).toInt(),
                charBase = charBase,
                blockId = block,
            )
            charBase += n
            inBlock++
            if (inBlock >= 3 + (row % 5)) {
                block++
                inBlock = 0
                y += lineH + 22f
            } else {
                y += lineH
            }
        }
        return lines
    }

    /** [noteCount] 条带批注文字的标注：高亮 / 划线各半，单行 / 跨两行各半，文字逐条不同。 */
    private fun annotatedPage(lines: List<DrawLine>, noteCount: Int, short: Boolean): List<Annotation> {
        val starts = ArrayList<Int>(lines.size + 1)
        var acc = 0
        for (l in lines) {
            starts += acc
            acc += l.text.length
        }
        starts += acc
        val base = if (short) "短批注第" else "这一段批注要读完才看得明白，不能只剩几个字。第"
        return (0 until noteCount).map { i ->
            val row = (i * 3 + 2) % lines.size
            val span = if (i % 2 == 0) 1 else 2
            val kind = if (i % 2 == 0) AnnotationKind.Highlight else AnnotationKind.Underline
            Annotation(
                id = i + 1L,
                bookId = 0,
                chapter = 0,
                charStart = starts[row],
                charEnd = starts[minOf(row + span, lines.size)],
                kind = kind,
                color = null,
                lineStyle = if (i % 4 == 1) AnnotationLineStyle.Wavy else AnnotationLineStyle.Straight,
                note = "$base${i + 1}条",
                quote = null,
            )
        }
    }

    /**
     * 整页批注处理的**总时间**：生产 [computePageNotes] 一次跑完几何、墨迹、障碍、
     * 高亮带、布点与引线的全部开销（= 后台车道 [PageNoteLane.compute] 的实体）。
     *
     * 热身一轮（JIT 与抽屉内部缓存），再取 3 轮里最快的一轮；`fake` 给每次真实文字
     * 测量补一份耗时，模拟真机实测尺子的成本。
     */
    private fun runFullPage(noteCount: Int, fakeMeasureNanos: Long, short: Boolean) {
        val lines = drawLinePage()
        val annotations = annotatedPage(lines, noteCount, short)
        val content = PageContent(
            lines = lines,
            pageImages = null,
            imageBitmaps = emptyMap(),
            pageBackgrounds = null,
            bgImages = emptyMap(),
            rasterKey = null,
            pageFrameLead = 0,
        )
        val drawer = LineWindowDrawer()
        var out: List<NoteBubble> = emptyList()
        var best = Long.MAX_VALUE
        var bestAlloc = 0L
        var bestReal = 0
        // 每轮换新尺子：录取的必须是**冷页**（这一页第一次算）的成本——生产车道虽共用
        // 尺子，但每页批注文字都不同，跨页基本全 miss，等价于冷缓存。
        for (round in 0 until 4) {
            val counter = CountingSizer(fakeCostNanos = fakeMeasureNanos)
            val sizer = CachingNoteTextSizer(counter)
            val allocBefore = allocatedBytes()
            val start = System.nanoTime()
            out = computePageNotes(
                content = content,
                chapter = 0,
                charStart = 0,
                charEnd = lines.sumOf { it.text.length },
                annotations = annotations,
                drawer = drawer,
                contentLeft = 72f,
                contentTop = 60f,
                contentRight = 1128f,
                contentBottom = 1700f,
                pageWidth = 1200f,
                pageHeight = 1800f,
                textSizer = sizer,
                bodyFontPx = 40f,
                fontScale = 1f,
                collapseAll = false,
                iconEmPx = 45f,
                noteFramed = false,
            )
            val spent = System.nanoTime() - start
            if (round > 0 && spent < best) {
                best = spent
                bestAlloc = allocatedBytes() - allocBefore
                bestReal = counter.calls
            }
        }
        val placed = out.count { !it.compact }
        println(
            "FULL notes=$noteCount kind=${if (short) "短" else "长"} fake=${fakeMeasureNanos / 1000}us " +
                "total=${best / 1_000_000}ms alloc=${bestAlloc / 1024}KB " +
                "realMeasures=$bestReal place=${placed} compact=${out.size - placed} " +
                "glyphs=${lines.sumOf { it.text.length }}",
        )
    }

    @Test
    fun fullPage() {
        assumeTrue("性能探针默认不跑：设 ORILUMN_PERF=1", System.getenv("ORILUMN_PERF") != null)
        for (n in listOf(1, 10)) {
            for (short in listOf(false, true)) {
                runFullPage(n, fakeMeasureNanos = 0L, short = short)
                runFullPage(n, fakeMeasureNanos = 300_000L, short = short)
            }
        }
    }
}
