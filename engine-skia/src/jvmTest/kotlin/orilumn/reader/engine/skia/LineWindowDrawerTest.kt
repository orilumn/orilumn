package orilumn.reader.engine.skia

import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.css.TextShadow
import orilumn.reader.engine.layout.ListMarkers
import orilumn.reader.engine.skia.SkParagraphFactory
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color
import org.jetbrains.skia.Rect
import org.jetbrains.skia.paragraph.ParagraphBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.roundToInt

class LineWindowDrawerTest {

    private val contentLeft = 20f
    private val contentWidth = 320

    private fun lineHeightPx(fontSizePx: Float, ratio: Float): Int =
        (fontSizePx * ratio).toInt()

    private fun drawAndScan(
        lines: List<DrawLine>,
        width: Int = 400,
        height: Int = 200,
        clip: Rect? = null,
        contentLeft: Float = this.contentLeft,
    ): Bitmap {
        // 说明：本机 awt runtimes 里 SkParagraph 的 _nPaint 对 Surface 的 raster canvas 是空操作
        //（probe 验证过：同一段落画到 Bitmap 背衬 canvas 即有墨）；软件栅格化走 Bitmap→Canvas
        // 这一合法路径，Android 上的 `Bitmap`/软件绘制目标与此同构。
        val bitmap = Bitmap()
        bitmap.allocN32Pixels(width, height, true)
        val canvas = Canvas(bitmap)
        canvas.clear(Color.WHITE)
        LineWindowDrawer().drawLines(canvas, contentLeft, lines, clip)
        return bitmap
    }

    /** 整张位图里**深色**（亮度 < 128）的像素数：浅色阴影不算，只数看得见的墨。 */
    private fun darkInk(bmp: Bitmap): Int {
        val px = requireNotNull(bmp.peekPixels())
        var n = 0
        for (y in 0 until bmp.height) {
            for (x in 0 until bmp.width) {
                val c = px.getColor(x, y)
                val lum = ((c shr 16 and 0xFF) + (c shr 8 and 0xFF) + (c and 0xFF)) / 3
                if (lum < 128) n++
            }
        }
        return n
    }

    /** 位图里最暗像素的亮度（0..255）：用来区分「按 currentColor 落墨」与「误用黑色」。 */
    private fun minLuminance(bmp: Bitmap): Int {
        val px = requireNotNull(bmp.peekPixels())
        var min = 255
        for (y in 0 until bmp.height) {
            for (x in 0 until bmp.width) {
                val c = px.getColor(x, y)
                val lum = ((c shr 16 and 0xFF) + (c shr 8 and 0xFF) + (c and 0xFF)) / 3
                if (lum < min) min = lum
            }
        }
        return min
    }

    /** 在内容区横向条带 [xLo,xHi) 内有墨的 y 行序。 */
    private fun inkRows(bmp: Bitmap, xLo: Int, xHi: Int, height: Int): Set<Int> {
        val px = requireNotNull(bmp.peekPixels())
        val rows = linkedSetOf<Int>()
        for (y in 0 until height) {
            for (x in xLo until xHi) {
                if (px.getColor(x, y) != Color.WHITE) {
                    rows += y
                    break
                }
            }
        }
        return rows
    }

    private fun bandHasInk(bmp: Bitmap, yLo: Int, yHi: Int, xLo: Int, xHi: Int): Boolean {
        val px = requireNotNull(bmp.peekPixels())
        for (y in yLo until yHi) {
            for (x in xLo until xHi) {
                if (px.getColor(x, y) != Color.WHITE) return true
            }
        }
        return false
    }

    /** 条带 [xLo,xHi) × [yLo,yHi) 内有墨的最小 x（无墨返回 Int.MAX_VALUE）。 */
    private fun minInkX(bmp: Bitmap, yLo: Int, yHi: Int, xLo: Int, xHi: Int): Int {
        val px = requireNotNull(bmp.peekPixels())
        for (x in xLo until xHi) {
            for (y in yLo until yHi) {
                if (px.getColor(x, y) != Color.WHITE) return x
            }
        }
        return Int.MAX_VALUE
    }

    /** 与 LineWindowDrawer 同法实测 marker 文本宽度（同 paragraphStyle 的 SkParagraph）。 */
    private fun measureMarker(text: String): Int {
        val style = SkParagraphFactory.paragraphStyle(
            TextAlign.LEFT, 16f, 2f, "p", emptyList(), 400, false, false, 0f,
        )
        val p = ParagraphBuilder(style, SkParagraphFactory.defaultCollection()).addText(text).build()
        try {
            p.layout(Float.MAX_VALUE)
            return (p.lineMetrics.getOrNull(0)?.right ?: 0.0).roundToInt().coerceAtLeast(1)
        } finally {
            p.close()
        }
    }

    private fun sampleLine(text: String, alignment: TextAlign): DrawLine {
        val fontSizePx = 16f
        return DrawLine(
            text = text,
            range = 0 until text.length,
            yTop = 0,
            yBottom = lineHeightPx(fontSizePx, 2f),
            alignment = alignment,
            fontSizePx = fontSizePx,
            lineHeightRatio = 2f,
            tag = "p",
            families = emptyList(),
            weight = 400,
            italic = false,
            monospace = false,
            letterSpacingEm = 0f,
            lineWidthPx = contentWidth,
        )
    }

    /**
     * 锁：**绘制器必须把 `DrawLine.squeezeRatio` 透传给 [LineAligner]**（V6 变异）。
     *
     * ## 这条链有三个跳跃点，只锁了两个
     *
     * `BrokenLine.squeezeRatio`（断行侧算）→ `DrawLine.squeezeRatio`（形状搬进行流）→
     * `LineAligner` 形参 `squeezeRatio`（绘制侧用）。中间那一跳已由
     * `app` 的 `SkiaDrawLineWindowCoherenceTest.squeezeRatioIsCarriedByIncrementalAndTempWindows`
     * 钉住（逐窗逐值比对）；最后一跳在 2026-10-03 的变异验证里查出**全仓无锁**
     * （把 `LineWindowDrawer.paintText` 的 `squeezeRatio = line.squeezeRatio` 改成 `0f`，
     * `engine-skia` + `common` + `app` 全量测试**仍然全绿**）⇒ 本条补上。
     *
     * ## 后果与判据为什么长这样
     *
     * 断行侧已按挤压后的宽度预留了版心，绘制侧不挤就画得**比预留宽** ⇒ 右溢被裁。
     * **必须用 LEFT 而不是 JUSTIFY**：JUSTIFY 会把挤出来的 slack 重新摊回去，
     * 右缘两版都钉在版心 ⇒ 差异被完全抹掉，这把锁会变成恒绿。
     *
     * 判据取**两次绘制的墨迹右缘之差**，并与额度独立复算值对账（不是与生产输出比）：
     * 差值只由「挤了多少」决定，与字体墨迹的左右边距无关 ⇒ 不受 inkRight 余量影响。
     */
    @Test
    fun `绘制器把 squeezeRatio 透传给 Aligner 墨迹右缘因此收窄`() {
        val fs = 40f
        val text = "中文，中文；ab 中文，中文；ab"
        val ratio = 0.6f
        val m = SkiaRunMeasurer()
        val fam = listOf("STSong", "serif")

        // 额度独立复算（与 PunctuationSqueezeLockTest 同款：自己调 widths、自己乘 ratio）。
        val adv = m.advances(text, fs, 0f, "p", fam, 400, false, false, emptyList(), emptyList())
        val caps = PunctuationSqueeze.widths(
            text, 0, text.length, adv, 0, m, fs, 0f, "p", fam, 400, false, false, emptyList(),
            PunctuationSqueeze.DEFAULT_MAX_EM,
        )
        val expectedShrink = caps.sumOf { PunctuationSqueeze.slotSqueeze(it, ratio).toDouble() }.toFloat()
        assertTrue("语料必须真的能挤（额度 ${caps.toList()}）", expectedShrink > 1f)

        fun inkRightX(squeezeRatio: Float): Int {
            val bmp = drawAndScan(
                listOf(
                    DrawLine(
                        text = text, range = 0 until text.length, yTop = 0, yBottom = 70,
                        alignment = TextAlign.LEFT, fontSizePx = fs, lineHeightRatio = 1.5f,
                        tag = "p", families = fam, weight = 400, italic = false, monospace = false,
                        letterSpacingEm = 0f, lineWidthPx = 1200, squeezeRatio = squeezeRatio,
                    ),
                ),
                width = 1200, height = 100,
            )
            val px = requireNotNull(bmp.peekPixels())
            var maxX = -1
            for (x in 0 until 1200) for (y in 0 until 100) {
                if (px.getColor(x, y) != Color.WHITE) { maxX = max(x, maxX); break }
            }
            assertTrue("ratio=$squeezeRatio 这一版必须有墨，否则这把锁验的是空气", maxX > 0)
            return maxX
        }

        val plain = inkRightX(0f)
        val squeezed = inkRightX(ratio)
        val got = (plain - squeezed).toFloat()
        // 光栅化量化到整像素 ⇒ 容差 2px；比例 0.6、cap 0.5em ⇒ 实挤约 12px，差异远超容差。
        assertEquals(
            "墨迹右缘必须比不挤时窄「额度 × 比例」= $expectedShrink px（实测收窄 $got px）。" +
                "绘制器漏传 squeezeRatio ⇒ 画比量宽 ⇒ 右溢被裁",
            expectedShrink, got, 2f,
        )
    }

    // 每个画出的行都是单一字形行（无二次折行），且行数 == 区间数。
    private fun assertSingleRowPerDrawLine(lines: List<DrawLine>, widthPx: Int) {
        for (line in lines) {
            val style = SkParagraphFactory.paragraphStyle(
                line.alignment, line.fontSizePx, line.lineHeightRatio,
                line.tag, line.families, line.weight, line.italic, line.monospace, line.letterSpacingEm,
            )
            val paragraph = ParagraphBuilder(style, SkParagraphFactory.defaultCollection())
                .addText(line.text.substring(line.range))
                .build()
            try {
                paragraph.layout(widthPx.coerceAtLeast(1).toFloat())
                assertEquals("每 DrawLine 必须正好画一行", 1, paragraph.lineNumber)
            } finally {
                paragraph.close()
            }
        }
    }

    @Test
    fun genericFamiliesResolveToConcreteCandidates() {
        // CSS 通用族在桌面 FontMgr 下不可直接匹配（matchNull → 空字形、无法栅格），必须被展开成
        // 真实候选族（个别候选在特定平台未安装时由 FontCollection 按字形跳过）；且按「普通浏览器
        // 通用族回退」排列：serif 含 CJK 衬线候选、sans-serif 含 CJK 无衬线候选，CJK 字形经系统
        // CJK 衬线/无衬线落到与浏览器一致的结果。空栈回到默认实族（几何基线不漂移）。
        val fm = SkParagraphFactory.defaultFontMgr()
        val serif = SkParagraphFactory.resolveFamilies("p", listOf("serif"), false, fm)
        val sans = SkParagraphFactory.resolveFamilies("p", listOf("sans-serif"), false, fm)
        val mono = SkParagraphFactory.resolveFamilies("code", emptyList(), false, fm)
        val default = SkParagraphFactory.resolveFamilies("p", emptyList(), false, fm)
        for (fams in listOf(serif, sans, mono, default)) {
            assertTrue("通用族必须展开成至少一个实族", fams.isNotEmpty())
            for (f in fams) {
                assertFalse(
                    "不得把通用关键字原样传给 FontCollection（会画不出字形）",
                    f.lowercase() in setOf("serif", "sans-serif", "monospace", "cursive", "fantasy"),
                )
            }
        }
        assertTrue("serif 通用族应含 CJK 衬线候选", serif.any { it.contains("Songti", ignoreCase = true) || it.contains("STSong", ignoreCase = true) })
        assertTrue("serif 通用族应含 Noto CJK 衬线候选（认不出通用名的平台靠它）", serif.any { it.contains("Noto Serif CJK", ignoreCase = true) })
        assertTrue("sans-serif 通用族应含 Noto CJK 无衬线", sans.any { it.contains("Noto Sans CJK", ignoreCase = true) })
        assertTrue("sans-serif 通用族应含 CJK 无衬线候选", sans.any { it.contains("PingFang", ignoreCase = true) })
        assertEquals("空栈应落成单一默认实族（几何基线不漂移）", 1, default.size)
    }

    @Test
    fun codeStackHonorsNonEmptyFamilies() {
        // 回归“无法修改字体（代码槽）”：代码族非空栈即 honor（书内 code 字体与用户代码槽），
        // 空栈才回 monospace 默认。
        val fm = SkParagraphFactory.defaultFontMgr()
        val named = SkParagraphFactory.resolveFamilies("code", listOf("霞鹜文楷"), false, fm)
        assertTrue("具名栈首名必须保留", named.first() == "霞鹜文楷")
        val mono = SkParagraphFactory.resolveFamilies("pre", emptyList(), true, fm)
        assertTrue("空栈仍回 monospace", mono.isNotEmpty())
    }

    @Test
    fun rustBodyStackFallsToCjkSerifAndRasterizes() {
        // 回归：Rust 程序设计语言 正文 `font-family: "思源宋体 VF", …, "Times New Roman", serif`
        // 在未装思源宋体的机器上必须沿整栈走到尾部 `serif`（CJK 衬线），而不是只取首名退化成默认黑体。
        val rustBody = listOf("思源宋体 VF", "思源宋体 SC", "思源宋体 CN", "思源宋体", "DK-SONGTI", "STSong", "SimSong", "Times New Roman", "serif")
        val fm = SkParagraphFactory.defaultFontMgr()
        val resolved = SkParagraphFactory.resolveFamilies("p", rustBody, false, fm)
        assertTrue("尾部 serif 须展开出 CJK 衬线候选（Songti SC / STSong）", resolved.any { it.contains("Songti", ignoreCase = true) || it.contains("STSong", ignoreCase = true) })
        // 栅格化冒烟：经整栈按字形回退，CJK 应有墨（修复前只取首名「思源宋体 VF」→ 未装 → 默认无衬线）。
        val line = DrawLine(
            text = "中文测试", range = 0 until 4, yTop = 0, yBottom = lineHeightPx(16f, 2f),
            alignment = TextAlign.LEFT, fontSizePx = 16f, lineHeightRatio = 2f,
            tag = "p", families = rustBody, weight = 400, italic = false,
            monospace = false, letterSpacingEm = 0f, lineWidthPx = contentWidth,
        )
        val bmp = drawAndScan(listOf(line))
        assertTrue("整栈回退应让 CJK 字形着墨", bandHasInk(bmp, 0, 40, contentLeft.toInt() + 1, contentLeft.toInt() + contentWidth))
    }

    @Test
    fun firstLineIndentLeavesLeftGutterBlank() {
        // 首行缩进绘制：缩进带内无墨，文本区有墨；无缩进对照组 gutter 有墨。
        val plain = sampleLine("Hello world", TextAlign.LEFT)
        val plainBmp = drawAndScan(listOf(plain))
        assertTrue("对照：无缩进行首有墨", bandHasInk(plainBmp, 0, 32, contentLeft.toInt(), contentLeft.toInt() + 30))
        val indented = plain.copy(firstLineIndentPx = 60f)
        val bmp = drawAndScan(listOf(indented))
        assertFalse(
            "缩进带 [20,80) 内须无墨",
            bandHasInk(bmp, 0, 32, contentLeft.toInt(), contentLeft.toInt() + 60),
        )
        assertTrue(
            "文本落在缩进之后",
            bandHasInk(bmp, 0, 32, contentLeft.toInt() + 60, contentLeft.toInt() + contentWidth),
        )
    }

    @Test
    fun baselineShiftMovesInkVertically() {
        // P1-2: 上标位移（+0.5em）须把字形墨迹抬高，基线不动（对照组同行同字）。
        val plain = sampleLine("H", TextAlign.LEFT)
        val xLo = contentLeft.toInt()
        val plainTop = inkRows(drawAndScan(listOf(plain)), xLo, xLo + 60, 200).minOrNull()
            ?: error("对照行须有墨")
        val shifted = plain.copy(
            baselineShifts = listOf(orilumn.reader.engine.laying.BaselineShift(0, 1, 0.5f)),
        )
        val shiftedTop = inkRows(drawAndScan(listOf(shifted)), xLo, xLo + 60, 200).minOrNull()
            ?: error("位移行须有墨")
        assertTrue("上标墨迹须更高（行首 $plainTop → $shiftedTop）", shiftedTop < plainTop - 2)
    }

    @Test
    fun stackAbsoluteYFromBreakerRanges() {
        // 由断行器给出的区间堆成绝对 Y 窗口，逐带检查落墨，且窗口下无越界墨迹。
        val text = "line one\nline two\nline three"
        val breaker = bodyParagraphBreaker(0.02f)
        val broken = breaker.breakLines(text, 16f, 2f, contentWidth, TextAlign.LEFT, "p", emptyList(), 400, false, false)
        assertEquals(3, broken.size)
        val lineHeight = lineHeightPx(16f, 2f)
        val drawLines = broken.mapIndexed { i, l ->
            DrawLine(
                text = text, range = l.range,
                yTop = i * lineHeight, yBottom = (i + 1) * lineHeight,
                alignment = TextAlign.LEFT, fontSizePx = 16f, lineHeightRatio = 2f,
                tag = "p", families = emptyList(), weight = 400, italic = false,
                monospace = false, letterSpacingEm = 0.02f, lineWidthPx = contentWidth,
            )
        }
        assertSingleRowPerDrawLine(drawLines, contentWidth)

        val bmp = drawAndScan(drawLines, height = 200)
        val scanLo = contentLeft.toInt()
        val scanHi = contentLeft.toInt() + 200
        val inkY = inkRows(bmp, scanLo, scanHi, 200)
        assertTrue("至少三行都应有字形墨迹", inkY.isNotEmpty())
        val (lo, hi) = inkY.first() to inkY.last()
        assertTrue("墨迹起点应在第一行带内", lo in 0 until lineHeight)
        val lastBottom = 3 * lineHeight
        assertTrue("墨迹不得越过最后一行底线", hi < lastBottom)
        for (band in 0 until 3) {
            val bandY = (band * lineHeight until (band + 1) * lineHeight).any { it in inkY }
            assertTrue("行带 #$band 应着墨（绝对Y落位正确）", bandY)
        }
        for (band in 0 until 3) {
            assertTrue("行带 #$band 全带扫描应有着墨", bandHasInk(bmp, band * lineHeight, (band + 1) * lineHeight, scanLo, scanHi))
        }
    }

    @Test
    fun lastLineInclusiveRangeNeverThrows() {
        // 回归（平板 0.144.6 首装崩回书架）：增量路径曾把开区间 end 直接拼成 s..e，
        // 末行 substring 越界（begin 111, end 151, length 150）崩 activity。
        // 绘制端钳位后：合法末行照画、超界区间只跳行不抛。
        val text = "a".repeat(150)
        val lineHeight = lineHeightPx(16f, 2f)
        fun line(range: IntRange, alignment: TextAlign = TextAlign.JUSTIFY) = DrawLine(
            text = text, range = range,
            yTop = 0, yBottom = lineHeight,
            alignment = alignment, fontSizePx = 16f, lineHeightRatio = 2f,
            tag = "p", families = emptyList(), weight = 400, italic = false,
            monospace = false, letterSpacingEm = 0f, lineWidthPx = contentWidth,
        )
        // 合法末行闭区间 + 历史错误形态（多含一位）+ 完全越界，三种都不许抛。
        drawAndScan(listOf(line(111 until 150)))
        drawAndScan(listOf(line(111..150)))
        drawAndScan(listOf(line(111..200)))
    }

    @Test
    fun colorAndFontRunsMergeAndInkInBand() {        // 行内着色 + 行内 face 同时存在（正文里的显色 `<code>`）：合并切段绘制不崩、颜色落在区间内、
        // 只画在行带内。无 runs 对照不得出现该颜色。
        val red = 0xFFFF0000.toInt()
        val text = "abCDef"
        val line = sampleLine(text, TextAlign.LEFT).copy(
            colorRuns = listOf(orilumn.reader.engine.css.ColorRun(1, 4, red)),
            fontRuns = listOf(orilumn.reader.engine.css.FontRun(2, 4, listOf("Courier"), "code", 400, false, true)),
        )
        val bmp = drawAndScan(listOf(line))
        assertTrue("合并段必须有着墨", bandHasInk(bmp, 0, lineHeightPx(16f, 2f), contentLeft.toInt(), contentLeft.toInt() + contentWidth))
        val hit = findColorRect(bmp, red)
        assertTrue("着色段的红必须被画出（color+font 合并段）, hit=$hit", hit != null)
        // 着色区间 [1,4)；同一行无 runs 对照没有红。
        val plain = drawAndScan(listOf(sampleLine(text, TextAlign.LEFT)))
        assertTrue("无 runs 对照不得出现红", findColorRect(plain, red) == null)
    }

    @Test
    fun fontOnlyRunsInkAndFillBand() {
        // 只有行内 face 段（无着色）：整行照画，段内不得因换 style 而丢字形。
        val text = "abcXYdef"
        val line = sampleLine(text, TextAlign.LEFT).copy(
            fontRuns = listOf(orilumn.reader.engine.css.FontRun(3, 5, listOf("Courier"), "code", 400, false, true)),
        )
        val bmp = drawAndScan(listOf(line))
        assertTrue("仅 fontRuns 行仍须整行着墨", bandHasInk(bmp, 0, lineHeightPx(16f, 2f), contentLeft.toInt(), contentLeft.toInt() + contentWidth))
        // LEFT 对齐下文本左缘恒在 contentLeft，与无 runs 对照一致（push/popStyle 不破坏布局）。
        val plain = drawAndScan(listOf(sampleLine(text, TextAlign.LEFT)))
        val inkXLo = minInkX(bmp, 0, lineHeightPx(16f, 2f), contentLeft.toInt(), contentLeft.toInt() + contentWidth)
        val plainLo = minInkX(plain, 0, lineHeightPx(16f, 2f), contentLeft.toInt(), contentLeft.toInt() + contentWidth)
        assertTrue("行内段不改变文本左缘（$plainLo vs $inkXLo）", (inkXLo - plainLo) <= 1)
    }

    @Test
    fun fontSizeRunsPaintInBandAtOwnSize() {
        // 行内字号段（`<small>/<sub>` 等）按段自己的字号整形绘制：整行照画、段内有墨，不崩、
        // 不因字号换 style 丢失字形（回归"行内字号整条丢失"的绘制侧）。
        val text = "abXdef"
        val line = sampleLine(text, TextAlign.LEFT).copy(
            fontRuns = listOf(orilumn.reader.engine.css.FontRun(2, 3, emptyList(), "small", 400, false, false, 8f)),
        )
        val bmp = drawAndScan(listOf(line))
        assertTrue("字号段行仍须整行着墨", bandHasInk(bmp, 0, lineHeightPx(16f, 2f), contentLeft.toInt(), contentLeft.toInt() + contentWidth))
        // 无 runs 对照同位置左缘一致（push/popStyle 不破坏布局）。
        val plain = drawAndScan(listOf(sampleLine(text, TextAlign.LEFT)))
        val inkXLo = minInkX(bmp, 0, lineHeightPx(16f, 2f), contentLeft.toInt(), contentLeft.toInt() + contentWidth)
        val plainLo = minInkX(plain, 0, lineHeightPx(16f, 2f), contentLeft.toInt(), contentLeft.toInt() + contentWidth)
        assertTrue("字号段不改变文本左缘（$plainLo vs $inkXLo）", (inkXLo - plainLo) <= 1)
    }

    private fun findColorRect(bmp: Bitmap, argb: Int): Pair<Int, Int>? {
        val px = requireNotNull(bmp.peekPixels())
        for (y in 0 until bmp.height) {
            for (x in 0 until bmp.width) {
                if (px.getColor(x, y) == argb) return x to y
            }
        }
        return null
    }

    @Test
    fun clipBuildsOnlyVisibleBand() {
        val fontSizePx = 16f
        val lineHeight = lineHeightPx(fontSizePx, 2f)
        val lines = (0 until 3).map { i ->
            DrawLine(
                text = "line $i", range = 0 until ("line $i").length,
                yTop = i * lineHeight, yBottom = (i + 1) * lineHeight,
                alignment = TextAlign.LEFT, fontSizePx = fontSizePx, lineHeightRatio = 2f,
                tag = "p", families = emptyList(), weight = 400, italic = false,
                monospace = false, letterSpacingEm = 0f, lineWidthPx = contentWidth,
            )
        }
        // 窗口只盖住第一个行带：其余行带裁剪。
        val bmp = drawAndScan(lines, height = 200, clip = Rect.makeLTRB(0f, 0f, 400f, lineHeight.toFloat()))
        val scanLo = contentLeft.toInt()
        val scanHi = contentLeft.toInt() + 200
        val inkY = inkRows(bmp, scanLo, scanHi, 200)
        assertTrue("第一行带内应有墨", inkY.isNotEmpty())
        assertTrue("窗口外行不得漏墨", inkY.all { it < lineHeight })
    }

    @Test
    fun alignmentPaintsWithinBandPerSemantics() {
        val left = sampleLine("alpha", TextAlign.LEFT)
        val center = sampleLine("alpha", TextAlign.CENTER)
        val justify = sampleLine("The quick brown fox jumps over the lazy dog and keeps running without stopping.", TextAlign.JUSTIFY)

        val bmpLeft = drawAndScan(listOf(left))
        assertTrue("LEFT 行左缘应起墨", bandHasInk(bmpLeft, 3, 14, contentLeft.toInt() + 1, contentLeft.toInt() + 30))

        // CENTER：内容左缘保持白，居中处有墨。
        val bmpCenter = drawAndScan(listOf(center))
        assertTrue("CENTER 行左缘保持空", !bandHasInk(bmpCenter, 3, 14, contentLeft.toInt() + 1, contentLeft.toInt() + 40))
        val cLo = contentLeft.toInt() + contentWidth / 2 - 60
        val cHi = contentLeft.toInt() + contentWidth / 2 + 60
        assertTrue("CENTER 行中段应有墨", bandHasInk(bmpCenter, 3, 14, cLo, cHi))

        // JUSTIFY：中部行（非末行）应铺满到右缘与左缘（与 Android kJustify 同向）。
        val bmpJust = drawAndScan(listOf(justify))
        assertTrue("JUSTIFY 行左缘应起墨", bandHasInk(bmpJust, 3, 14, contentLeft.toInt() + 1, contentLeft.toInt() + 30))
        assertTrue("JUSTIFY 行右缘应收墨", bandHasInk(bmpJust, 3, 14, contentLeft.toInt() + contentWidth - 30, contentLeft.toInt() + contentWidth - 1))
    }

    @Test
    fun xLeftShiftsTextRightOfTheContentBand() {
        // P1：xLeft>0 的行整体右移 —— 文本相对内容区从 contentLeft+xLeft 起画，左缘条带保持空白。
        val bmp = drawAndScan(listOf(sampleLine("alpha", TextAlign.LEFT).copy(xLeft = 40)))
        assertFalse("xLeft 前的条带应保持白", bandHasInk(bmp, 3, 14, contentLeft.toInt() + 1, contentLeft.toInt() + 39))
        assertTrue("xLeft 起的条带着墨", bandHasInk(bmp, 3, 14, contentLeft.toInt() + 41, contentLeft.toInt() + 120))
    }

    @Test
    fun shapeDiscMarkerIsVectorSizedNotGlyphSized() {
        // 矢量圆点：墨迹宽度恒约 shapeMarkerWidthPx（16px 字 → 9px），不随字库 "•" 字形走。
        val mk = ListMarkers.ListMarker(ListMarkers.Kind.DISC, "•", ListMarkers.Position.OUTSIDE, 1, 1)
        val bmp = drawAndScan(listOf(sampleLine("alpha", TextAlign.LEFT).copy(listMarker = mk)))
        val lo = minInkX(bmp, 2, 30, 0, contentLeft.toInt() - 1)
        val hi = maxInkX(bmp, 2, 30, 0, contentLeft.toInt() - 1, 200)
        assertTrue("沟槽应有墨", lo <= hi)
        val w = hi - lo + 1
        assertTrue("矢量圆点墨宽约 9px，实际 $w（字形 • 会宽得多）", w in 7..12)
    }

    @Test
    fun shapeCircleMarkerIsHollow() {
        // 矢量空心圈：环有墨、圆心留白——字形 "○" 做不到这个判据。
        val mk = ListMarkers.ListMarker(ListMarkers.Kind.CIRCLE, "○", ListMarkers.Position.OUTSIDE, 1, 1)
        val bmp = drawAndScan(listOf(sampleLine("alpha", TextAlign.LEFT).copy(listMarker = mk)))
        val px = requireNotNull(bmp.peekPixels())
        val markerW = ListMarkers.shapeMarkerWidthPx(16f)
        val gap = ListMarkers.markerGapPx(16f)
        val cx = (contentLeft + 0 - markerW - gap + markerW / 2f).toInt()
        val cy = 16
        assertTrue("圈环应有墨", bandHasInk(bmp, cy - 6, cy + 6, cx - 6, cx + 6))
        assertEquals("圈心须留白（空心判据）", org.jetbrains.skia.Color.WHITE, px.getColor(cx, cy))
    }

    @Test
    fun shapeSquareMarkerIsFilled() {
        // 矢量方块：实心填满 markerW 见方。
        val mk = ListMarkers.ListMarker(ListMarkers.Kind.SQUARE, "▪", ListMarkers.Position.OUTSIDE, 1, 1)
        val bmp = drawAndScan(listOf(sampleLine("alpha", TextAlign.LEFT).copy(listMarker = mk)))
        val markerW = ListMarkers.shapeMarkerWidthPx(16f)
        val gap = ListMarkers.markerGapPx(16f)
        val x0 = (contentLeft - markerW - gap).toInt()
        assertTrue("方块应填满", bandHasInk(bmp, 16 - 4, 16 + 4, x0, x0 + markerW))
    }

    @Test
    fun outsideMarkerHangsInTheGutterLeftOfText() {        // P1：OUTSIDE marker 在沟槽悬垂（文本左缘左侧 markerW+gap），文本左缘位置不变。
        val plain = drawAndScan(listOf(sampleLine("alpha", TextAlign.LEFT)))
        assertFalse("无 marker 时沟槽应空白", bandHasInk(plain, 2, 30, 0, contentLeft.toInt() - 1))

        val mk = ListMarkers.ListMarker(ListMarkers.Kind.DISC, "•", ListMarkers.Position.OUTSIDE, 1, 1)
        val bmp = drawAndScan(listOf(sampleLine("alpha", TextAlign.LEFT).copy(listMarker = mk)))
        assertTrue("OUTSIDE marker 应悬垂于沟槽", bandHasInk(bmp, 2, 30, 0, contentLeft.toInt() - 1))
        assertTrue("文本左缘应起墨（marker 不挤占文本）", bandHasInk(bmp, 3, 14, contentLeft.toInt() + 1, contentLeft.toInt() + 30))
    }

    @Test
    fun insideMarkerEmbedsInlineAndPushesTextRight() {
        // P1：INSIDE marker 行首内嵌，文本向右让 markerW+gap（近似平板 LeadingMarginSpan）。
        val plain = drawAndScan(listOf(sampleLine("alpha", TextAlign.LEFT)))
        val mk = ListMarkers.ListMarker(ListMarkers.Kind.DECIMAL, "1", ListMarkers.Position.INSIDE, 1, 1)
        val bmp = drawAndScan(listOf(sampleLine("alpha", TextAlign.LEFT).copy(listMarker = mk)))
        val mw = measureMarker("1")
        val gap = ListMarkers.markerGapPx(16f)
        // INSIDE 不悬垂沟槽。
        assertFalse("INSIDE marker 不得进沟槽", bandHasInk(bmp, 2, 30, 0, contentLeft.toInt() - 1))
        // marker 字形内嵌在行首。
        assertTrue("INSIDE marker 应内嵌于行首", bandHasInk(bmp, 2, 30, contentLeft.toInt(), contentLeft.toInt() + mw))
        // 文本被向右推 markerW+gap：原位置（无 marker 行同段）在 INSIDE 时空白，新位置有墨。
        assertTrue("无 marker 时同一 x 条带着墨", bandHasInk(plain, 2, 30, contentLeft.toInt() + 1, contentLeft.toInt() + mw + gap))
        assertTrue("INSIDE 后文本右移后的条带着墨", bandHasInk(bmp, 2, 30, contentLeft.toInt() + mw + gap + 2, contentLeft.toInt() + mw + gap + 60))
    }

    @Test
    fun outsideMarkerRectCoversTheGutterUpToText() {
        // 旁注布点要避开的区域：圆点本身 + 它与正文之间的沟槽（右缘贴正文起点）。
        val mk = ListMarkers.ListMarker(ListMarkers.Kind.DECIMAL, "1", ListMarkers.Position.OUTSIDE, 1, 1)
        val line = sampleLine("alpha", TextAlign.LEFT).copy(listMarker = mk, xLeft = 40)
        val rects = LineWindowDrawer().markerRects(listOf(line), 0, 0 until line.text.length)
        assertEquals(1, rects.size)
        val r = rects.single()
        val w = measureMarker("1")
        val gap = ListMarkers.markerGapPx(16f)
        assertEquals((40 - w - gap).toFloat(), r.left, 0.01f)
        assertEquals(40f, r.right, 0.01f)
        assertEquals(0f, r.top, 0.01f)
        assertEquals(line.yBottom.toFloat(), r.bottom, 0.01f)
    }

    /**
     * 锁：**浅色 `text-shadow` 不能被画成黑重影**。
     *
     * 书里常写 `text-shadow: 0 1px 1px #eff`（几乎看不见的浅色阴影）。颜色解码器只认 6/8 位
     * 十六进制，三位简写 `#eff` 解不出时会**回落成黑色**，在字下方压一层黑重影 ⇒ 整行凭空变粗。
     * 这个缺陷曾被误判成「标题字重不对」，去改字体解析（实际字体与浏览器逐像素一致）。
     *
     * 判据：浅色阴影的深色像素数与**无阴影**持平；不写颜色（`currentColor`＝墨色）才应该变多。
     */
    @Test
    fun lightTextShadowIsNotPaintedBlack() {
        // 墨色故意不用纯黑：这样「未声明颜色」时若误用黑色，能被下面的最暗亮度判据抓到。
        val base = sampleLine("国国国", TextAlign.LEFT).copy(inkColor = 0xFF453E31.toInt())
        val light = base.copy(textShadow = TextShadow(0f, 1f, 1f, "#ffeeffff"))
        val current = base.copy(textShadow = TextShadow(0f, 1f, 1f, null))

        val noShadow = darkInk(drawAndScan(listOf(base), height = 120))
        val withLight = darkInk(drawAndScan(listOf(light), height = 120))
        val withCurrent = darkInk(drawAndScan(listOf(current), height = 120))

        assertTrue(
            "浅色阴影被画成了深色重影：有阴影 $withLight，无阴影 $noShadow",
            withLight <= noShadow + 3,
        )
        assertTrue(
            "未声明颜色时应按 currentColor 落墨：$withCurrent vs $noShadow",
            withCurrent > noShadow,
        )
        // 墨色 #453E31 的亮度约 60；一旦阴影误用黑色，会出现亮度 0 的像素。
        val darkest = minLuminance(drawAndScan(listOf(current), height = 120))
        assertTrue(
            "未声明颜色时阴影必须用 currentColor（墨色），不能回落成纯黑：最暗亮度 $darkest",
            darkest >= 40,
        )
    }

    @Test
    fun shapeMarkerRectUsesTheVectorWidth() {
        // 矢量圆点的占位宽跟着 shapeMarkerWidthPx，不跟字库 "•" 的字形宽走（量画同源）。
        val mk = ListMarkers.ListMarker(ListMarkers.Kind.DISC, "•", ListMarkers.Position.OUTSIDE, 1, 1)
        val line = sampleLine("alpha", TextAlign.LEFT).copy(listMarker = mk)
        val r = LineWindowDrawer().markerRects(listOf(line), 0, 0 until line.text.length).single()
        val w = ListMarkers.shapeMarkerWidthPx(16f)
        // xLeft=0：沟槽整个在内容区外 ⇒ 落墨被钉在左缘（0..w），占位矩形跟着走。
        assertEquals(0f, r.left, 0.01f)
        assertEquals(w.toFloat(), r.right, 0.01f)
    }

    /**
     * 锁：**形状 marker 与首字墨迹同中线，且不随行高漂移**。
     *
     * 浏览器把 marker 当行内字形画：Chrome 实测 `line-height:1` 与 `3` 时圆点中线都钉在
     * 基线 −0.36em（与行高无关）。旧实现取行盒中线 `(yTop+yBottom)/2`：行盒按主字面（族栈里
     * 先命中的拉丁字体）的 ascent/descent 算，CJK 字形却由回退面出 ⇒ 圆点偏下，行高越大越明显。
     *
     * 判据取**同一行里 marker 墨迹中线与首字墨迹中线之差**：两个墨迹都来自同一次栅格化，
     * 与字体、字号、栅格化差异无关；再对 `line-height` 1 与 2 各测一次，差值必须一致。
     */
    @Test
    fun shapeMarkerSharesFirstGlyphInkCenterAtAnyLineHeight() {
        fun centers(ratio: Float): Pair<Float, Float> {
            val text = "周克芹"
            // 字号放大到 40px：行盒中线与 CJK 墨迹中线的差（0.05–0.09em）放大成 3px 量级，
            // 不再是栅格化取整能淹没的量。族栈落到通用 sans-serif（拉丁面出 ascent/descent），
            // CJK 字形由回退面出 —— 这正是旧实现（行盒中线）偏移的来源。
            val fs = 40f
            val left = 120f
            val line = sampleLine(text, TextAlign.LEFT).copy(
                fontSizePx = fs,
                // 行顶下移：字号 40 时 CJK 墨迹会高出 y=0 被画布裁掉，墨迹中线随之偏下（假偏移）。
                yTop = 60,
                yBottom = 60 + lineHeightPx(fs, ratio),
                lineHeightRatio = ratio,
                families = listOf("sans-serif"),
                listMarker = ListMarkers.ListMarker(
                    ListMarkers.Kind.CIRCLE, "○", ListMarkers.Position.OUTSIDE, 1, 1,
                ),
            )
            val bmp = drawAndScan(listOf(line), height = 260, contentLeft = left)
            val w = ListMarkers.shapeMarkerWidthPx(fs)
            val gap = ListMarkers.markerGapPx(fs)
            // 沟槽够宽（left 远大于 markerW+gap），marker 不会被钉到画布左缘。
            val markerX = (left - w - gap).toInt()
            fun center(rows: Set<Int>) = (rows.min() + rows.max()) / 2f
            val marker = center(inkRows(bmp, markerX, markerX + w, 260))
            val glyph = center(inkRows(bmp, left.toInt() + 1, left.toInt() + 100, 260))
            return marker to glyph
        }

        val (m1, g1) = centers(1f)
        val (m2, g2) = centers(2f)
        assertTrue(
            "marker 中线必须贴首字墨迹中线：marker=$m1 glyph=$g1",
            kotlin.math.abs(m1 - g1) <= 1.5f,
        )
        // 行盒高度取整到整 px（16 / 32），中线允许 1px 的取整差；旧实现这里是 8px 级的漂移。
        assertEquals("行高变化不应让 marker 相对文字漂移", m1 - g1, m2 - g2, 1.0f)
    }

    @Test
    fun outsideMarkerClippedByContentEdgeIsPinnedToIt() {
        // 书的负 margin 把列表拉出内容区：悬垂 marker 不再被页面裁剪切掉半个字形，
        // 而是钉在画布左缘落墨（默认 contentLeft=0 时即内容区左缘），占位矩形同步。
        val mk = ListMarkers.ListMarker(ListMarkers.Kind.CIRCLE, "○", ListMarkers.Position.OUTSIDE, 1, 1)
        val w = ListMarkers.shapeMarkerWidthPx(16f)
        val gap = ListMarkers.markerGapPx(16f)
        val margin = (w + gap) / 2
        val line = sampleLine("alpha", TextAlign.LEFT).copy(listMarker = mk, xLeft = margin)
        val r = LineWindowDrawer().markerRects(listOf(line), 0, 0 until line.text.length).single()
        assertEquals(0f, r.left, 0.01f)
        assertEquals(margin.toFloat(), r.right, 0.01f)
        assertTrue("沟槽不足时 marker 原本会越出内容区", margin < w + gap)
    }

    @Test
    fun outsideMarkerRectClampsInContentCoordinates() {
        // 落墨侧钉在画布左缘（页面坐标 0），markerRects 返回内容区相对坐标：
        // 钳制位置 = -contentLeft，旁注避让框才和画出来的位置一致。
        val mk = ListMarkers.ListMarker(ListMarkers.Kind.CIRCLE, "○", ListMarkers.Position.OUTSIDE, 1, 1)
        val w = ListMarkers.shapeMarkerWidthPx(16f)
        val line = sampleLine("alpha", TextAlign.LEFT).copy(listMarker = mk, xLeft = 0)
        val r = LineWindowDrawer()
            .markerRects(listOf(line), 0, 0 until line.text.length, contentLeft = 5f)
            .single()
        assertEquals(-5f, r.left, 0.01f)
        assertEquals((w - 5).toFloat(), r.right, 0.01f)
    }

    @Test
    fun insideMarkerRectCoversTheInlineShift() {
        // INSIDE marker 把正文推右 markerW+gap：占位矩形从正文起点一直覆盖到正文新位置。
        val mk = ListMarkers.ListMarker(ListMarkers.Kind.DECIMAL, "1", ListMarkers.Position.INSIDE, 1, 1)
        val line = sampleLine("alpha", TextAlign.LEFT).copy(listMarker = mk, xLeft = 40)
        val r = LineWindowDrawer().markerRects(listOf(line), 0, 0 until line.text.length).single()
        val w = measureMarker("1")
        val gap = ListMarkers.markerGapPx(16f)
        assertEquals(40f, r.left, 0.01f)
        assertEquals((40 + w + gap).toFloat(), r.right, 0.01f)
    }

    @Test
    fun markerRectSkipsLinesWithoutMarkerAndOutsideTheRange() {
        val plain = sampleLine("alpha", TextAlign.LEFT)
        assertEquals(0, LineWindowDrawer().markerRects(listOf(plain), 0, 0 until plain.text.length).size)
        val mk = ListMarkers.ListMarker(ListMarkers.Kind.DISC, "•", ListMarkers.Position.OUTSIDE, 1, 1)
        val marked = sampleLine("alpha", TextAlign.LEFT).copy(listMarker = mk, charBase = 100)
        val drawer = LineWindowDrawer()
        assertEquals(1, drawer.markerRects(listOf(marked), 0, 100 until 105).size)
        assertEquals(0, drawer.markerRects(listOf(marked), 0, 0 until 5).size)
        assertEquals(0, drawer.markerRects(listOf(marked), 0, IntRange.EMPTY).size)
    }

    /** 有墨列的最大 x（无墨返回 Int.MIN_VALUE）。 */
    private fun maxInkX(bmp: Bitmap, yLo: Int, yHi: Int, xLo: Int, xHi: Int, height: Int): Int {
        val px = requireNotNull(bmp.peekPixels())
        for (x in xHi - 1 downTo xLo) {
            for (y in yLo until yHi) {
                if (px.getColor(x, y) != Color.WHITE) return x
            }
        }
        return Int.MIN_VALUE
    }

    @Test
    fun textShadowOffsetsInk() {
        // P3-a: 行阴影按位移复画（此处 dx=10 无模糊）：阴影墨迹伸到字形右缘之外。
        val line = sampleLine("H", TextAlign.LEFT)
        val xLo = contentLeft.toInt()
        val xHi = xLo + 120
        val plainMax = maxInkX(drawAndScan(listOf(line)), 0, 40, xLo, xHi, 200)
        assertTrue("对照行须有墨", plainMax > xLo)
        val shadowed = drawAndScan(
            listOf(line.copy(textShadow = orilumn.reader.engine.css.TextShadow(10f, 0f, 0f, "#ff000000"))),
        )
        val shadowMax = maxInkX(shadowed, 0, 40, xLo, xHi, 200)
        assertTrue("阴影墨迹须右伸超字形 (plain=$plainMax shadow=$shadowMax)", shadowMax >= plainMax + 8)
    }

    @Test
    fun emphasisDotsSitAboveGlyphs() {
        // P3-a: 着重号点在字形上方（对照行顶条带空白）。
        val xLo = contentLeft.toInt()
        val plain = drawAndScan(listOf(sampleLine("H", TextAlign.LEFT)))
        val plainTop = inkRows(plain, xLo, xLo + 60, 200).minOrNull() ?: error("对照行须有墨")
        val dotted = drawAndScan(
            listOf(sampleLine("H", TextAlign.LEFT).copy(emphasis = orilumn.reader.engine.css.EmphasisStyle.DOT)),
        )
        assertTrue(
            "着重号须在字形之上 (glyphTop=$plainTop)",
            bandHasInk(dotted, 0, plainTop, xLo, xLo + 60),
        )
        assertTrue("对照行顶条带须空白", !bandHasInk(plain, 0, plainTop, xLo, xLo + 60))
    }

    @Test
    fun alphaBlendsTowardBackground() {
        // P3-a: alpha=0.5 黑字盖白底 → 灰（非白非黑），同坐标对照为纯黑。
        val line = sampleLine("H", TextAlign.LEFT)
        val xLo = contentLeft.toInt()
        val plain = drawAndScan(listOf(line))
        val px = requireNotNull(plain.peekPixels())
        var gx = -1
        var gy = -1
        outer@ for (y in 0 until 40) {
            for (x in xLo until xLo + 60) {
                if (px.getColor(x, y) == Color.BLACK) {
                    gx = x
                    gy = y
                    break@outer
                }
            }
        }
        assertTrue("对照须有纯黑字像素", gx >= 0)
        val faded = drawAndScan(listOf(line.copy(alpha = 0.5f)))
        val fc = requireNotNull(faded.peekPixels()).getColor(gx, gy)
        assertTrue("alpha 行同坐标须有墨", fc != Color.WHITE)
        assertTrue("alpha 行须变灰而非纯黑 (c=$fc)", fc != Color.BLACK)
    }
}