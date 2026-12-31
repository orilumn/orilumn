package orilumn.reader.engine.laying

import orilumn.reader.engine.css.FontRun
import orilumn.reader.engine.css.TextAlign
import kotlin.math.roundToInt

/**
 * The text-shaping seam (pure JVM, implementation-swappable).
 *
 * The block-flow layouter ([orilumn.reader.engine.laying.NormalFlowLayout]) only depends on this interface to turn a styled run
 * of text into line break offsets. The production real implementation is engine-skia's
 * [orilumn.reader.engine.skia.InhouseParagraphBreaker];
 * tests may substitute a deterministic fake to exercise flow/box logic on
 * the JVM without a font stack. This seam is what let the in-house breaker replace Skia
 * with zero impact on surrounding code.
 *
 * [alignment] must be applied by the shaper exactly as the drawing layer applies it, so the measured
 * geometry (line count / char ranges) always matches what the drawing layer paints — otherwise
 * page cuts and the drawn glyph positions fall out of phase.
 */
interface ParagraphBreaker {
    /**
     * Breaks a single text run into line char-ranges **and per-line heights** for the given text
     * size, line-height ratio and content width.
     *
     * The height is the authority the box flow uses to lay lines out, so the drawing shaper and the
     *  geometry must agree on it:
     *  - the production InhouseParagraphBreaker returns the CSS line box `round(fontSizePx x
     *    lineHeightRatio)` for EVERY line (first/interior/last), exactly matching what the
     *    drawing layer paints;
     *  - a deterministic fake (JVM tests) returns `round(fontSizePx x lineHeightRatio)`.
     *
     * @param text the run's text.
     * @param fontSizePx the run's font size (px), informing how many chars fit per line.
     * @param lineHeightRatio the run's CSS line-height ratio (relative to font-size).
     * @param widthPx the content width available for this run (px).
     * @param alignment the run's CSS `text-align`; must match the draw shaper (JUSTIFY affects char ranges).
     * @param tag the run's block tag (`h2`, `p`, `pre`, `code`, `#text`, …), for reader font pairing.
     * @param families the inherited CSS `font-family` stack in author order (generic keywords kept),
     *   for typeface pairing with fallback past uninstalled names.
     * @param weight the numeric CSS `font-weight` (100–900).
     * @param italic the CSS `font-style` italic flag.
     * @param monospace whether the run resolves to a monospace face; both paths must agree so line
     *   widths (and thus breaks) match what the shared shaper draws (量画同源，`shapeGeometry`)。
     * @return one [BrokenLine] per line, each carrying its char range into [text] and its height (px).
     */
    fun breakLines(text: CharSequence, fontSizePx: Float, lineHeightRatio: Float, widthPx: Int, alignment: TextAlign, tag: String?, families: List<String>, weight: Int, italic: Boolean, monospace: Boolean): List<BrokenLine>

    /**
     * [breakLines] with CSS `text-indent` for the run's first line only (px) — the shaper shortens
     * the first line by it, the drawer offsets the first line by it. Non-first lines are unaffected
     * on both sides.
     *
     * **负值合法（悬挂缩进 / E8）**：CSS 2.1 §16.1 的首行缩进是**有符号长度** —— `firstLineIndentPx < 0`
     * 时首行**左移** `|indent|`、首行可用宽**加宽** `|indent|`（`headPx = widthPx - indent` 本身就
     * 是这条式子，不需要另外分支），其余行仍按 `widthPx`。曾一律 `coerceAtLeast(0f)` 钳零
     * （10 个消费点）⇒ 悬挂缩进被静默吃掉、首行可用宽少一截 ⇒ 与浏览器断行分叉。
     * 量画两侧必须传**同一个有符号值**：断行侧按它算首行可用宽，绘制侧（[orilumn.reader.engine.skia.LineAligner]）
     * 按它定首行 `x0`。
     *
     * Default implementation delegates to the indent-agnostic overload (test fakes keep working
     * untouched); production [orilumn.reader.engine.skia.InhouseParagraphBreaker] overrides with real
     * `TextIndent` shaping. Callers that care about indent MUST call this overload.
     */
    fun breakLines(text: CharSequence, fontSizePx: Float, lineHeightRatio: Float, widthPx: Int, alignment: TextAlign, tag: String?, families: List<String>, weight: Int, italic: Boolean, monospace: Boolean, firstLineIndentPx: Float): List<BrokenLine> =
        breakLines(text, fontSizePx, lineHeightRatio, widthPx, alignment, tag, families, weight, italic, monospace)

    /**
     * [breakLines] with per-substring [FontRun]s ([orilumn.reader.engine.css.FontRun], same text
     * coordinates) — browser inline-run semantics: the run's substring is shaped under ITS face
     * (families/tag/weight/italic/mono), the rest under the base face. Breaking MUST shape under the
     * runs so line ranges match what [orilumn.reader.engine.skia.LineWindowDrawer] paints (it shapes the
     * same runs); shapers that never see runs stay on the simpler overloads via the default that
     * ignores them.
     *
     * Empty [fontRuns] ≡ the whole text uses [families]/[weight]/[italic]/[monospace] (byte-identical
     * to the single-style overloads — run-less callers are unaffected).
     *
     * @param baselineShifts P1-2 行内基线位移（[BaselineShift]，同文本坐标系；位移不改变宽度，
     *   只随段整形使量画一致；上标位移同时参与断行：上标不得落下一行开头；空 = 纯基线）。
     */
    fun breakLines(text: CharSequence, fontSizePx: Float, lineHeightRatio: Float, widthPx: Int, alignment: TextAlign, tag: String?, families: List<String>, weight: Int, italic: Boolean, monospace: Boolean, firstLineIndentPx: Float, fontRuns: List<FontRun>, baselineShifts: List<BaselineShift> = emptyList()): List<BrokenLine> =
        breakLines(text, fontSizePx, lineHeightRatio, widthPx, alignment, tag, families, weight, italic, monospace, firstLineIndentPx)

    /**
     * [breakLines] 再加一路**行内盒横向推进**（[InlineBoxEdge]，与 [text] 同坐标系）：行内元素的
     * 横向 `padding`/`border` 必须**参与断行宽度**（后续文字右移），与浏览器语义一致。
     *
     * 与 [fontRuns] 同一纪律：**量画必须走同一份推进量**，否则断行侧按「有推进」切行、绘制侧按
     * 「无推进」落位 ⇒ 画比量宽 ⇒ 右溢被裁（分页阅读器无横向滚动条，溢出 = 内容丢失）。
     *
     * 默认实现忽略推进量（测试假实现 / 不支持的断行器照旧编译、零改动）；生产
     * [orilumn.reader.engine.skia.InhouseParagraphBreaker] 覆写并按推进量断行。
     * 「盒起始于叶首字符」的左边内边距**不在本参数内**（折入 [firstLineIndentPx]，见
     * `inlineBoxLeadInsetPx`）。
     */
    fun breakLines(
        text: CharSequence,
        fontSizePx: Float,
        lineHeightRatio: Float,
        widthPx: Int,
        alignment: TextAlign,
        tag: String?,
        families: List<String>,
        weight: Int,
        italic: Boolean,
        monospace: Boolean,
        firstLineIndentPx: Float,
        fontRuns: List<FontRun>,
        baselineShifts: List<BaselineShift>,
        /** 行内盒横向推进（与 [text] 同坐标系；空 = 无行内横向内边距/边框）。 */
        inlineBoxEdges: List<InlineBoxEdge> = emptyList(),
    ): List<BrokenLine> =
        breakLines(text, fontSizePx, lineHeightRatio, widthPx, alignment, tag, families, weight, italic, monospace, firstLineIndentPx, fontRuns, baselineShifts)

    /**
     * 再加一路**逐行缩进表**（与 [text] 同坐标系；[lineIndents] 的键是行首偏移）：
     * 多行嵌入批注的硬换行段首行按换算缩进（方案 §8.5），其余行仍按 [firstLineIndentPx]
     * 只作用首行。键 `0` 覆盖首行（已含行内盒左内缩的折入值）；缺省空表 = 旧行为。
     */
    fun breakLines(
        text: CharSequence,
        fontSizePx: Float,
        lineHeightRatio: Float,
        widthPx: Int,
        alignment: TextAlign,
        tag: String?,
        families: List<String>,
        weight: Int,
        italic: Boolean,
        monospace: Boolean,
        firstLineIndentPx: Float,
        fontRuns: List<FontRun>,
        baselineShifts: List<BaselineShift>,
        inlineBoxEdges: List<InlineBoxEdge> = emptyList(),
        lineIndents: Map<Int, Float> = emptyMap(),
    ): List<BrokenLine> =
        breakLines(text, fontSizePx, lineHeightRatio, widthPx, alignment, tag, families, weight, italic, monospace, firstLineIndentPx, fontRuns, baselineShifts, inlineBoxEdges)

    /**
     * P6-a: 不换行时的首选宽度（px，shrink-to-fit 依据）。生产 Skia 实现真测字形宽度；
     * 默认实现按 1em/char 保守估计（CJK 精确、拉丁偏宽——永不窄于实需，双路恒一致）。
     *
     * [inlineBoxRuns] 的行内盒**横向内边距 / 边框同样占宽**（与断行侧同源）：漏掉就会让悬浮 /
     * 表格里的行内盒按「没有内边距」定宽，而落墨侧照样推开 ⇒ 内容溢出盒右缘。
     */
    fun preferredWidth(
        text: CharSequence,
        fontSizePx: Float,
        families: List<String>,
        weight: Int,
        italic: Boolean,
        monospace: Boolean,
        fontRuns: List<FontRun> = emptyList(),
        inlineBoxRuns: List<InlineBoxRun> = emptyList(),
    ): Float = text.length * fontSizePx + inlineBoxInsetTotalPx(inlineBoxRuns)

    /**
     * min-content 宽（px）：内容可在任意断点换行、且**不溢出**时所需的最小可用宽——浏览器
     * `width: min-content` 口径，即「最长不可断单元」的宽。
     *
     * 与 [preferredWidth]（max-content）同为 auto 分列 `cellPref` 的输入：先按 [minContentSegments]
     * 纯函数切出断行机会，再逐段用 [preferredWidth] 真测取最大。同一 [text]/[fontRuns] 下
     * `min ≤ max` 恒成立，且重/轻两路恒同（同断行器、同输入即同值）。
     *
     * 默认实现（测试 fake / 无字体栈）每段退化为 `段长 x fontSizePx`，仍确定性；
     * 生产 [orilumn.reader.engine.skia.InhouseParagraphBreaker] 的 [preferredWidth] 是真字形宽，
     * 故本方法在生产侧即真度量（Chrome 实测对齐，见 [minContentSegments]）。
     */
    fun minContentWidth(
        text: CharSequence,
        fontSizePx: Float,
        families: List<String>,
        weight: Int,
        italic: Boolean,
        monospace: Boolean,
        fontRuns: List<FontRun> = emptyList(),
        inlineBoxRuns: List<InlineBoxRun> = emptyList(),
    ): Float {
        if (text.isEmpty() || fontSizePx <= 0f) return 0f
        var best = 0f
        for (seg in minContentSegments(text)) {
            val w = preferredWidth(
                text.subSequence(seg.first, seg.last + 1),
                fontSizePx, families, weight, italic, monospace,
                fontRunsWithin(fontRuns, seg.first, seg.last + 1),
                sliceInlineBoxRuns(inlineBoxRuns, seg.first, seg.last + 1),
            )
            if (w > best) best = w
        }
        return best
    }
}

/**
 * [runs] 裁剪到 `[from, to)` 并平移到子串坐标系。
 *
 * 两处用途：[ParagraphBreaker.minContentWidth] 逐段度量，以及表格「折行富余回收」
 * （`NormalFlowLayout.reclaimColumnSlack`）逐行量宽 —— 后者要按行区间取同一份字体 run，
 * 否则行宽会按块起点坐标取到别的 run。
 */
fun fontRunsWithin(runs: List<FontRun>, from: Int, to: Int): List<FontRun> {
    if (runs.isEmpty()) return emptyList()
    var out: ArrayList<FontRun>? = null
    for (r in runs) {
        val s = maxOf(r.start, from)
        val e = minOf(r.endExclusive, to)
        if (e <= s) continue
        if (out == null) out = ArrayList(runs.size)
        out.add(r.copy(start = s - from, endExclusive = e - from))
    }
    return out ?: emptyList()
}

/**
 * One produced text line of a run: its char range into the run's text plus its height in px.
 *
 * @property hyphenAtEnd 本行是否**断词断点收尾** —— 行尾要补一个 [HYPHEN_GLYPH]（`hyphens: auto`
 *   的音节断词，或 `&shy;` 落在行末）。默认 false = 行尾无连字符。
 *
 *   **为什么必须显式携带**：断行侧为它**预留了版心**（[orilumn.reader.engine.skia.InhouseParagraphBreaker]
 *   把连字符宽算进判定宽），绘制侧若不知道，行尾那个连字符就会**溢出页宽被裁掉** ——
 *   分页阅读器没有横向滚动条，溢出 = 内容丢失（`NoLineExceedsContentWidthTest` 钉的同一条硬约束）。
 *   反过来绘制侧靠「自己重算断点」也不可靠：贪心断在哪由版心决定，绘制侧没有版心上下文。
 * @property squeezeRatio 本行**实际施加的标点挤压比例**（`[0,1]`，0 = 完全不挤）。
 *
 *   **为什么必须显式携带**：挤压参与**断点决策** —— 断行侧是「挤着算宽度」才敢把词完整留在
 *   同一行的（见 [orilumn.reader.engine.skia.InhouseParagraphBreaker.greedy]）。绘制侧若不知道
 *   用的是哪个比例，就得自己重算一遍断行 ⇒ 量画失配（画比量宽 ⇒ 右溢被裁，分页阅读器不能横向滚动）。
 *   反过来「绘制侧自己挤」也不行：那会让字位宽度与断点决策依据的宽度不是一个数。
 *
 *   ⇒ 两侧套**同一个比例**、乘**同一份额度表**（[orilumn.reader.engine.skia.PunctuationSqueeze.widths]）
 *   ⇒ 画 == 量（量画同源，教训 ⑩）。传递路径与 [hyphenAtEnd] 完全同款（shape / 盒流两路）。
 */
class BrokenLine(
    val range: IntRange,
    val heightPx: Int,
    val hyphenAtEnd: Boolean = false,
    val squeezeRatio: Float = 0f,
)

/**
 * Pure, **single-source** form of the uniform line height for a `fontSizePx x lineHeightRatio` run.
 * Both line-rebuild paths ([orilumn.reader.engine.BoxChapterLayouter.rebuildLinesFromShapes] and `rebuildLocalLines`)
 * compute a paragraph's last-line height from this, so the heavy and light paths can never fall out
 * of phase on the last line.
 */
fun lineHeightPx(fontSizePx: Float, lineHeightRatio: Float): Int {
    val ratio = if (lineHeightRatio > 0f) lineHeightRatio else 1f
    return (fontSizePx * ratio).roundToInt().coerceAtLeast(1)
}

/**
 * One produced text line in the global layout: char offsets refer to the whole laid-out stream, and
 * y offsets are relative to the content-area top.
 */
class FlowedLine(
    val charStart: Int,
    val charEnd: Int,
    val yTop: Int,
    val yBottom: Int,
    /** Whether this line begins a paragraph (block boundary) — the page-break anchor. */
    val paragraphStart: Boolean,
)