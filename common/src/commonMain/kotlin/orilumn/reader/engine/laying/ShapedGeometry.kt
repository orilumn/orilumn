package orilumn.reader.engine.laying

import orilumn.reader.engine.css.ColorRun
import orilumn.reader.engine.css.EmphasisStyle
import orilumn.reader.engine.css.FontRun
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.css.TextShadow
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.layout.ListMarkers

/**
 * C2-P2b-1: 纯几何形状（无画笔），[ParagraphShapeRef] 的 common 实现。
 *
 * `shapeGeometry()`（engine-skia）产出它；编排代码只认接口持有它 —— 两端几何逐字节同源。
 */
data class ShapedGeometry(
    override val text: String = "",
    val lineRanges: List<IntRange> = emptyList(),
    val lineHeights: List<Int> = emptyList(),
    /**
     * **Q20** 与 [lineRanges] 同长同序：该行是否断词收尾（见
     * [ParagraphShapeRef.shapeLineHyphenAtEnd]）。由 `shapeGeometry` 从断行器的
     * [BrokenLine.hyphenAtEnd] 直接搬来 —— 断行器已为连字符预留版心，漏传 = 画不出。
     */
    val lineHyphenAtEnd: List<Boolean> = emptyList(),
    /**
     * 与 [lineRanges] 同长同序：该行的**标点挤压比例**（`[0,1]`，0 = 不挤，见
     * [ParagraphShapeRef.shapeLineSqueezeRatio]）。由 `shapeGeometry` 从断行器的
     * [orilumn.reader.engine.laying.BrokenLine.squeezeRatio] 直接搬来 —— 断行器是「挤着算宽度」
     * 才定下断点的，漏传 = 画比量宽 ⇒ 右溢被裁。
     */
    val lineSqueezeRatio: List<Float> = emptyList(),
    /** 与 [lineRanges] 同长同序：逐行缩进（首行含行内盒左内缩折入值，见 [ParagraphShapeRef.shapeLineIndent]）。 */
    val lineIndents: List<Float> = emptyList(),
    override val isReplaceable: Boolean = false,
    /** Mutable: the light path's rowspan redistribution resolves table-row heights after shaping. */
    override var replaceableBottom: Int = 0,
    override val replaceableCharEnd: Int = 1,
    override val listMarker: ListMarkers.ListMarker? = null,
    override val alignment: TextAlign = TextAlign.LEFT,
    override val fontSizePx: Float = 0f,
    override val colorRuns: List<ColorRun> = emptyList(),
    override val fontRuns: List<FontRun> = emptyList(),
    override val baselineShifts: List<BaselineShift> = emptyList(),
    override val textShadow: TextShadow? = null,
    override val emphasis: EmphasisStyle = EmphasisStyle.NONE,
    override val emphasisUnder: Boolean = false,
    override val alpha: Float = 1f,
    override val rubyRuns: List<RubyRun> = emptyList(),
    override val decorationRuns: List<TextDecorationRun> = emptyList(),
    /** 行内盒 spans（叶文本坐标系；空 = 无行内背景/边框）。 */
    override val inlineBoxRuns: List<InlineBoxRun> = emptyList(),
    /** E21 残留修复：`::first-letter{float:left}` 首字下沉盒（null = 无）。 */
    val capFloat: CapFloat? = null,
    /**
     * E10 `visibility: hidden` 覆盖区间（叶文本坐标系；空 = 全叶可见）。
     * 隐藏字符不落墨但保留占位（见 [ParagraphShapeRef.shapeVisibilityHiddenRuns]）。
     */
    override val visibilityHiddenRuns: List<IntRange> = emptyList(),
    /** 叶内行内 `<img>`（文档序 = [text] 里 U+FFFC 的出现序；空 = 无）。 */
    val inlineImages: List<MarkupElement> = emptyList(),
    override val fontRequest: ShapeFontRequest = ShapeFontRequest(null, emptyList(), 400, false, false),
) : ParagraphShapeRef {
    override val shapeText: String get() = text
    override val shapeLineCount: Int get() = lineCount
    override fun shapeLineStart(k: Int): Int = lineStart(k)
    override fun shapeLineEnd(k: Int): Int = lineEnd(k)
    override fun shapeLineTop(k: Int): Int = lineTop(k)
    override fun shapeLineBottom(k: Int): Int = lineBottom(k)
    override fun shapeLineHyphenAtEnd(k: Int): Boolean =
        if (isReplaceable) false else lineHyphenAtEnd.getOrElse(k) { false }
    override fun shapeLineSqueezeRatio(k: Int): Float =
        if (isReplaceable) 0f else lineSqueezeRatio.getOrElse(k) { 0f }
    override fun shapeLineIndent(k: Int): Float =
        if (isReplaceable) 0f else lineIndents.getOrElse(k) { 0f }
    override fun shapeHasLineIndents(): Boolean = !isReplaceable && lineIndents.isNotEmpty()
    override val shapeFontSizePx: Float get() = fontSizePx
    override val shapeAlignment: TextAlign get() = alignment
    override val shapeColorRuns: List<ColorRun> get() = colorRuns
    override val shapeFontRuns: List<FontRun> get() = fontRuns
    override val shapeBaselineShifts: List<BaselineShift> get() = baselineShifts
    override val shapeRubyRuns: List<RubyRun> get() = rubyRuns
    override val shapeDecorationRuns: List<TextDecorationRun> get() = decorationRuns
    override val shapeInlineBoxRuns: List<InlineBoxRun> get() = inlineBoxRuns
    override val shapeCapFloat: CapFloat? get() = capFloat
    override val shapeVisibilityHiddenRuns: List<IntRange> get() = visibilityHiddenRuns
    override val shapeInlineImages: List<MarkupElement> get() = inlineImages
    override val shapeAlpha: Float get() = alpha
    override val shapeEmphasis: EmphasisStyle get() = emphasis
    override val shapeEmphasisUnder: Boolean get() = emphasisUnder
    override val shapeTextShadow: TextShadow? get() = textShadow

    /** Cumulative line tops in the shape's own coordinates (line 0 sits at 0). */
    private val lineTops: IntArray by lazy {
        val tops = IntArray(lineRanges.size)
        var y = 0
        for (i in lineRanges.indices) {
            tops[i] = y
            y += lineHeights.getOrElse(i) { 1 }.coerceAtLeast(1)
        }
        tops
    }

    override val lineCount: Int get() = if (isReplaceable) 1 else lineRanges.size

    override fun lineTop(k: Int): Int = if (isReplaceable) 0 else lineTops.getOrElse(k) { 0 }

    override fun lineBottom(k: Int): Int =
        if (isReplaceable) replaceableBottom
        else lineTop(k) + lineHeights.getOrElse(k) { 1 }.coerceAtLeast(1)

    override fun lineStart(k: Int): Int = if (isReplaceable) 0 else lineRanges.getOrElse(k) { 0..0 }.first

    override fun lineEnd(k: Int): Int =
        if (isReplaceable) replaceableCharEnd else lineRanges.getOrElse(k) { 0..0 }.last + 1
}
