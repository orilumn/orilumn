package orilumn.reader.engine.css

import kotlinx.serialization.Serializable

/**
 * The final, per-element computed style (flat, resolved to concrete values, pure JVM).
 *
 * Produced by [StyleComputer] from the cascade + inheritance. All lengths here are absolute pixels
 * (em/rem/% already resolved against the right font-size context), colors are `#rrggbb`, and
 * font-weight/font-style are collapsed to the bold/italic flags the typesetter consumes.
 */
/**
 * The 8 box edges; kept on one object so the vertical spacing ([top] + [bottom]) is easy to sum
 * and the horizontal one ([left] + [right]) trims the line-breaking width.
 */
@Serializable
data class Edges(
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
    val left: Float = 0f,
) {
    val vertical: Float get() = top + bottom
    val horizontal: Float get() = left + right
}

/** Text horizontal alignment within each line's content box. */
enum class TextAlign { LEFT, CENTER, RIGHT, JUSTIFY }

/**
 * Page-break preference.
 *
 * - [AUTO] — a break is allowed here (default).
 * - [AVOID] — the layout should avoid breaking here (`avoid` / `avoid-page`).
 * - [ALWAYS] — a break is **forced** (`always` / `page` / `left` / `right` / `recto` / `verso`; the
 *   single-column reader treats all of them as "start the next page").
 *
 * **[ALWAYS] used to be silently folded into [AUTO]**: `parseBreakRule` returned AVOID only for
 * values containing "avoid" and AUTO for everything else, so every `break-before: always` /
 * `page-break-before: always` (very common at EPUB chapter/section starts) was dropped on the floor.
 * The enum now carries the value; consumers are wired separately (see
 * `docs/分页高度约束与断页规则-方案.md`).
 */
enum class BreakRule { AUTO, AVOID, ALWAYS }

/** CSS `border-style` per edge. `hidden` is folded into [NONE] at parse (same drawing outcome). */
enum class BorderStyle { NONE, SOLID, DASHED, DOTTED, DOUBLE }

/** Per-edge `border-style`; each edge defaults to [BorderStyle.NONE]. */
@Serializable
data class BorderStyleEdges(
    val top: BorderStyle = BorderStyle.NONE,
    val right: BorderStyle = BorderStyle.NONE,
    val bottom: BorderStyle = BorderStyle.NONE,
    val left: BorderStyle = BorderStyle.NONE,
) {
    companion object {
        /** All four edges with the same [s]. */
        fun uniform(s: BorderStyle) = BorderStyleEdges(s, s, s, s)
    }
}

/** Per-edge resolved border colors (`#aarrggbb` hex); a null row value → currentColor (text color). */
@Serializable
data class BorderColorEdges(
    val top: String?,
    val right: String?,
    val bottom: String?,
    val left: String?,
) {
    constructor(uniform: String) : this(uniform, uniform, uniform, uniform)
}

/** Border corner radii (px). Consumed at draw time (P3); `%` lives in [ComputedStyle.borderRadiusPct]. */
@Serializable
data class CornerRadius(
    val topLeft: Float = 0f,
    val topRight: Float = 0f,
    val bottomRight: Float = 0f,
    val bottomLeft: Float = 0f,
) {
    /** True when every corner is zero (legacy square path, zero behavior change). */
    fun isSquare(): Boolean = topLeft == 0f && topRight == 0f && bottomRight == 0f && bottomLeft == 0f

    /**
     * P3-a: CSS corner clamping + `%` resolution. Percent radii resolve against
     * `min(boxW, boxH)` (circular approximation of the elliptical spec), then every
     * corner is clamped so adjacent corners never exceed the box dims
     * (`r1 + r2 <= dim` per edge, scaled down proportionally on overflow).
     */
    fun resolved(boxW: Int, boxH: Int, pct: CornerRadius = CornerRadius()): CornerRadius {
        if (isSquare() && pct.isSquare()) return this
        val base = minOf(boxW, boxH).toFloat().coerceAtLeast(0f)
        var tl = topLeft + pct.topLeft * base
        var tr = topRight + pct.topRight * base
        var br = bottomRight + pct.bottomRight * base
        var bl = bottomLeft + pct.bottomLeft * base
        // Clamp per edge (CSS Backgrounds §5.2.2 overflow fold-in).
        val top = tl + tr
        if (top > boxW && top > 0f) {
            val f = boxW / top
            tl *= f
            tr *= f
        }
        val bottom = bl + br
        if (bottom > boxW && bottom > 0f) {
            val f = boxW / bottom
            bl *= f
            br *= f
        }
        val left = tl + bl
        if (left > boxH && left > 0f) {
            val f = boxH / left
            tl *= f
            bl *= f
        }
        val right = tr + br
        if (right > boxH && right > 0f) {
            val f = boxH / right
            tr *= f
            br *= f
        }
        return CornerRadius(tl.coerceAtLeast(0f), tr.coerceAtLeast(0f), br.coerceAtLeast(0f), bl.coerceAtLeast(0f))
    }
}

/** CSS `box-shadow` (none when null; blur/offset in px; null color = currentColor). */
@Serializable
data class BoxShadow(
    val dx: Float,
    val dy: Float,
    val blur: Float,
    val colorHex: String?,
)

/** CSS `text-shadow` (none when null; blur/offset in px; null color = currentColor). */
@Serializable
data class TextShadow(
    val dx: Float,
    val dy: Float,
    val blur: Float,
    val colorHex: String?,
)

/** CSS `text-emphasis-style` (none = off). */
enum class EmphasisStyle { NONE, DOT, CIRCLE }
/** CSS `background-repeat` (initial `repeat`; non-inherited). */
enum class BackgroundRepeat { REPEAT, REPEAT_X, REPEAT_Y, NO_REPEAT }

/** CSS `background-size` 的整图关键字（`auto` 时按下面各轴的显式值算）。 */
enum class BackgroundSizeMode { AUTO, COVER, CONTAIN }

/**
 * CSS Backgrounds 3 `background-origin` / `background-clip` 的盒（§2.7 / §2.8）。
 *
 * - `BORDER`：border box；`PADDING`：padding box；`CONTENT`：content box。
 * - `origin` 初值 `PADDING`（定位区：`position` 的百分比与 `size` 的 `%`/`cover`/`contain`
 *   都按它解算）；`clip` 初值 `BORDER`（绘制区：底色与背景图都裁在这里）。
 */
@Serializable
enum class BackgroundBox { BORDER, PADDING, CONTENT }

/**
 * CSS `background-size`（非继承，初值 `auto auto`）。
 *
 * 每个轴只会有一种显式值：长度（[widthPx]/[heightPx]，已按设备密度换算到画布 px）
 * 或百分比（[widthPct]/[heightPct]，0..1，相对盒宽/盒高）；`-1` = `auto`。
 * 单值写法只给宽，高留 `auto` 按固有宽高比推。`cover`/`contain` 看 [mode]，
 * 此时四个数值字段无意义。
 */
@Serializable
data class BackgroundSize(
    val mode: BackgroundSizeMode = BackgroundSizeMode.AUTO,
    val widthPx: Float = -1f,
    val heightPx: Float = -1f,
    val widthPct: Float = -1f,
    val heightPct: Float = -1f,
) {
    /** 两轴都没给显式值（`auto auto` / 缺声明）。 */
    val isAuto: Boolean
        get() = mode == BackgroundSizeMode.AUTO &&
            widthPx < 0f && heightPx < 0f && widthPct < 0f && heightPct < 0f
}

/**
 * CSS `background-position` (initial `0% 0%`; non-inherited). Percent axes resolve against
 * `box - image` per CSS Backgrounds §3.6 (`x = l + xPct * (bw - imgW) + xOffsetPct * bw + xPx`);
 * px axes resolve at compute time (em/rem/unitless → px). Single-keyword shorthands default the
 * other axis to `center` per spec.
 *
 * [xOffsetPct]/[yOffsetPct] 只由**三/四值写法**产生（`right 10px bottom 20%`）：偏移量相对
 * 该边，百分比按盒宽/盒高折算，所以与 [xPct] 的「相对 box−image」是两个不同的基准。
 */
@Serializable
data class BackgroundPosition(
    val xPct: Float = 0f,
    val yPct: Float = 0f,
    val xPx: Float = 0f,
    val yPx: Float = 0f,
    /** 三/四值写法的百分比偏移（相对盒宽；带符号：right 边为负）。 */
    val xOffsetPct: Float = 0f,
    /** 三/四值写法的百分比偏移（相对盒高；带符号：bottom 边为负）。 */
    val yOffsetPct: Float = 0f,
)

/** CSS `white-space` (parsed in the compute layer; breaking semantics consumed with the breaker). */
enum class WhiteSpace { NORMAL, PRE, NOWRAP, PRE_WRAP, PRE_LINE }

/** CSS `float` (P4-a1 计算层；围排消费后续；非继承，初值 none）。 */
enum class FloatSide { NONE, LEFT, RIGHT }

/** CSS `clear` (P4-a1 计算层；消费后续；非继承，初值 none）。 */
enum class ClearSide { NONE, LEFT, RIGHT, BOTH }

/** CSS `text-transform`. */
enum class TextTransform { NONE, UPPERCASE, LOWERCASE, CAPITALIZE }

/** CSS `vertical-align` keyword (inline baseline offset; "现只有字号缩放" 的消费缺口). */
enum class VerticalAlign { BASELINE, SUB, SUPER, MIDDLE, TOP, BOTTOM, TEXT_TOP, TEXT_BOTTOM }

/** CSS `box-sizing`. */
enum class BoxSizing { CONTENT_BOX, BORDER_BOX }

/**
 * P3-c: `quotes` 未声明时的 UA 默认引号对（浏览器惯例 “…” ‘…’；`q` 引号补丁与
 * `open-quote` 关键字无作者 `quotes` 时的回退）。
 */
val DEFAULT_QUOTES: List<String> = listOf("\u201C", "\u201D", "\u2018", "\u2019")

/** CSS `overflow-x/y` (ancestor clipping is an later consumption point). */
enum class OverflowValue { VISIBLE, HIDDEN, CLIP, SCROLL, AUTO }

/**
 * CSS `top/right/bottom/left`（相对定位偏移，px；`null` = `auto`/未声明）。
 *
 * `%` 未支持：百分比要相对**包含块**的宽/高解算，而计算样式阶段拿不到包含块尺寸
 * （见账本 E12「残留」）。四个方向互相独立，`null` 与 `0` 语义不同（`left: 0` 会压过 `right`）。
 */
data class RelativeInset(
    val top: Float? = null,
    val right: Float? = null,
    val bottom: Float? = null,
    val left: Float? = null,
) {
    val isEmpty: Boolean get() = top == null && right == null && bottom == null && left == null
}

/** CSS `overflow-wrap`. */
enum class OverflowWrap { NORMAL, BREAK_WORD }

/** CSS `word-break`. */
enum class WordBreak { NORMAL, BREAK_ALL }

/** CSS `font-variant`（P2 计算层；small-caps 字形合成是后续消费点）。 */
enum class FontVariant { NORMAL, SMALL_CAPS }

/**
 * CSS `content` 生成内容项（P3-c；仅 `::before/::after` 伪元素消费，元素自身值不用）。
 * `none`/`normal` 即空表（无生成内容旧路径）。
 */
sealed class ContentItem {
    /** 字符串字面量（引号已去）。 */
    data class Str(val text: String) : ContentItem()
    /** `attr(name)`（缺失属性即空串）。 */
    data class Attr(val name: String) : ContentItem()
    /** `counter(name[, style])`（缺失计数器即 0）。 */
    data class Counter(val name: String, val style: String = "decimal") : ContentItem()
    /** `counters(name, sep[, style])`（嵌套作用域连接）。 */
    data class Counters(val name: String, val sep: String, val style: String = "decimal") : ContentItem()
    object OpenQuote : ContentItem()
    object CloseQuote : ContentItem()
    object NoOpenQuote : ContentItem()
    object NoCloseQuote : ContentItem()
}

/**
 * data class（而非普通 class）：匿名块等需要派生样式的消费点用 `copy()` 零改边
 * （见 [orilumn.reader.engine.laying.NormalFlowLayout]），全等语义无调用方依赖引用同一性。
 */
data class ComputedStyle(
    val fontSizePx: Float,
    val lineHeightRatio: Float,
    val colorHex: String? = null,
    val bold: Boolean = false,
    val italic: Boolean = false,
    /**
     * **本元素自己声明**的文本装饰（非继承；`none` = [TextDecoration.NONE]）。
     *
     * 后代文本仍会被祖先的装饰覆盖，但那是收集期沿树叠「装饰栈」的事
     * （[orilumn.reader.engine.laying.collectTextDecorationRuns]），不在这里。
     * 旧版这里是单个 `underline: Boolean`：`line-through` 被并成下划线、颜色/粗细/线型全无。
     */
    val decoration: TextDecoration = TextDecoration.NONE,
    val textIndentPx: Float = 0f,
    /** Outer separation from surrounding boxes; adjacent vertical margins collapse to the larger. */
    val margin: Edges = Edges(),
    /** `margin-left/right: auto` 标记（表/块水平居中用；auto 值本身按 0 计入 [margin]）。 */
    val marginLeftAuto: Boolean = false,
    val marginRightAuto: Boolean = false,
    /** Inner padding between the border and the content box. */
    val padding: Edges = Edges(),
    /**
     * `margin` 里的 `%` 分量（每边 0..1，`0f` = 该边不是百分比口径）；null = 整条外边距无 `%`。
     *
     * **为什么分开存**：CSS 2.1 §8.3 规定百分比的 margin **四个方向都按包含块的宽度**解析，
     * 而包含块宽要到排版递归里才知道。级联期拿不到它，只能把百分比原样带到排版层
     * （与 `widthPct` 同一个理由），由 [withResolvedEdges] 在知道包含块宽时换成 px。
     *
     * 与 [margin] 的关系：`%` 边在 [margin] 里仍留着旧的「按字号」近似值，只为兼容尚未
     * 接入 [withResolvedEdges] 的路径（表格单元格等）；解析后的值**替换**该边而不是相加。
     */
    val marginPct: Edges? = null,
    /** `padding` 里的 `%` 分量；语义同 [marginPct]（CSS 2.1 §8.4：四方向也按包含块**宽度**）。 */
    val paddingPct: Edges? = null,
    /** Border widths; colors via [borderColors] / currentColor, styles via [borderStyles]. */
    val border: Edges = Edges(),
    val backgroundColorHex: String? = null,
    /** CSS `background-image: url(...)` (raw url; null = none). Non-inherited; drawn from P3-b. */
    val backgroundImageUrl: String? = null,
    /** CSS `background-repeat` (initial repeat). Non-inherited. */
    val backgroundRepeat: BackgroundRepeat = BackgroundRepeat.REPEAT,
    /** CSS `background-position` (initial 0% 0%). Non-inherited. */
    val backgroundPosition: BackgroundPosition = BackgroundPosition(),
    /** CSS `background-size` (initial `auto auto`). Non-inherited. */
    val backgroundSize: BackgroundSize = BackgroundSize(),
    /**
     * CSS `background-origin` (initial `padding-box`)：**定位区**。
     * `background-position` 的百分比、`background-size` 的 `%`/`cover`/`contain` 都按此盒解算。
     */
    val backgroundOrigin: BackgroundBox = BackgroundBox.PADDING,
    /**
     * CSS `background-clip` (initial `border-box`)：**绘制区**。底色与背景图都裁在此盒内。
     * `text` 关键字不在范围（按初值处理）。
     */
    val backgroundClip: BackgroundBox = BackgroundBox.BORDER,
    /** Per-edge resolved border colors; null edge → currentColor (text color). Null object = none
     *  declared anywhere (still falls back to currentColor when the edge has a width). */
    val borderColors: BorderColorEdges? = null,
    /** Per-edge `border-style`; null = none declared → solid fallback (old behavior), so existing
     *  `border`-width-only books still draw. Explicit `none`/`hidden` edges never draw. */
    val borderStyles: BorderStyleEdges? = null,
    /** Border corner radii (px, 0 = square). Geometry only — drawn from P3. */
    val borderRadius: CornerRadius = CornerRadius(),
    /** Border corner radii (`%` fractions 0..1 of min(w,h); resolved+clamped at draw, P3-a). */
    val borderRadiusPct: CornerRadius = CornerRadius(),
    /** CSS `box-shadow` (null = none; drawn from P3-a). Non-inherited. */
    val boxShadow: BoxShadow? = null,
    /** CSS `text-shadow` (null = none; drawn from P3-a). Inherited. */
    val textShadow: TextShadow? = null,
    /** CSS `text-emphasis-style` incl. `-epub-` prefixed (NONE = off; drawn from P3-a). Inherited. */
    val emphasisStyle: EmphasisStyle = EmphasisStyle.NONE,
    /** CSS `text-emphasis-position: under` (default over). Inherited. */
    val emphasisUnder: Boolean = false,
    val textAlign: TextAlign = TextAlign.LEFT,
    /**
     * BCP47 语言标记（HTML `lang` 属性，**继承**），小写；空 = 未声明。
     *
     * S7 用来选断词表（[orilumn.reader.engine.laying.Hyphenator] 的 `lang` 形参）。
     *
     * **为什么放在样式层而不是断行器里另读**：`lang` 是**继承属性**（`<html lang="de">` 覆盖全篇），
     * 与 `fontFamily`/`textAlign` 走同一条继承链最自然，且断行器签名**不因此改变**
     * （S2 冻结：`BreakOpportunitySource` 由接线处按 tag/style 决定，source 内部不查样式）。
     *
     * 只取主语言子标签（`de-DE` → `de`），因为内置表按语言而非地区组织。
     */
    val lang: String = "",
    /** Paged-media break preferences; non-inherited (initial 0). */
    val breakInside: BreakRule = BreakRule.AUTO,
    val breakAfter: BreakRule = BreakRule.AUTO,
    val breakBefore: BreakRule = BreakRule.AUTO,
    /** Whether CSS `display` lays this element out as a block (block/list-item/flex/grid/table*);
     *  non-inherited; false when unspecified or `inline`. Applied block-ness is
     *  `tag-in-block-set || this`. */
    val displayBlock: Boolean = false,
    /** Whether CSS `display:none` hides this element entirely (no box, no text). Inherited: false.
     *  A hidden element and its subtree must contribute nothing to either layout path. */
    val displayNone: Boolean = false,
    /** Inherited CSS `font-family` — the first, non-generic family name from the value (for the
     *  browser-core font pairing). */
    val fontFamily: String? = null,
    /** Inherited full `font-family` stack in author order (generic keywords kept), so the font
     *  pairing can fall back past uninstalled names down to the trailing generic. Empty = unset. */
    val fontFamilies: List<String> = emptyList(),
    /** Inherited numeric CSS `font-weight` (100–900, default 400). */
    val fontWeight: Int = 400,
    /** Whether a monospace font-family (`font-family: monospace`/courier/…) resolves for this run;
     *  inherited. Let the block/draw shapers pick [android.graphics.Typeface.MONOSPACE] for it. */
    val monospace: Boolean = false,
    /** Resolved CSS `list-style-type` keyword ("" = undeclared). Non-inherited; read on the `ul/ol`
     *  element by [orilumn.reader.engine.layout.ListMarkers] to decide the list marker. */
    val listStyleType: String = "",
    /** Resolved CSS `list-style-position` ("" = undeclared, outside). Non-inherited. */
    val listStylePosition: String = "",
    /** Resolved CSS `width` in absolute px; null = auto (intrinsic sizing). Non-inherited.
     *  For `<img>` this also covers the HTML `width` attr (elevated to a low-tier cascade origin).
     *  NOTE: `%` values are NOT folded in here — they resolve against the containing-block width
     *  (unknown at cascade time), so they are carried separately in [widthPct]. */
    val widthPx: Float? = null,
    /** Resolved CSS `height` in absolute px; null = auto. Non-inherited.
     *  `%` against an auto-height containing block is indefinite per CSS 2.1 §10.6 — treated as
     *  auto (dropped at compute time), so this only ever holds px/em/rem/unitless. */
    val heightPx: Float? = null,
    /** CSS `width` as a containing-block percentage (e.g. `50` for `50%`); null = not %-specified. */
    val widthPct: Float? = null,
    /** Resolved `max-width` px; null = `none` (no constraint). Non-inherited. */
    val maxWidthPx: Float? = null,
    /** `max-width` as a containing-block percentage; null = not %-specified. */
    val maxWidthPct: Float? = null,
    /** Resolved `min-width` px; null = `0`. Non-inherited. */
    val minWidthPx: Float? = null,
    /** `min-width` as a containing-block percentage; null = not %-specified. */
    val minWidthPct: Float? = null,
    /** Resolved `max-height` px; null = `none`. `%` is indefinite (auto-height CB) → dropped. */
    val maxHeightPx: Float? = null,
    /** Resolved `min-height` px; null = `0`. `%` is indefinite (auto-height CB) → dropped. */
    val minHeightPx: Float? = null,
    /** CSS `white-space` (computed; consumption lands with the breaker). Non-inherited. */
    val whiteSpace: WhiteSpace = WhiteSpace.NORMAL,
    /** CSS `letter-spacing` (px; the reader's own letter-spacing is applied at shaping, separate). */
    val letterSpacingPx: Float = 0f,
    /** CSS `word-spacing` (px). */
    val wordSpacingPx: Float = 0f,
    /** CSS `text-transform`. Not consumed until leaf text assembly (char stream) — computed only. */
    val textTransform: TextTransform = TextTransform.NONE,
    /** CSS `vertical-align` keyword (inline baseline shift is a downstream consumption point). */
    val verticalAlign: VerticalAlign = VerticalAlign.BASELINE,
    /** CSS `box-sizing` (affects how width/height vs padding/border reconcile). */
    val boxSizing: BoxSizing = BoxSizing.CONTENT_BOX,
    /** CSS `opacity` (0..1; compositing lands with P3 draw). Non-inherited. */
    val opacity: Float = 1f,
    /** CSS `visibility: hidden` (subtree hidden but still occupies layout; consumption pending). */
    val visibilityHidden: Boolean = false,
    /** CSS `overflow-x/y` (ancestor clipping is a downstream consumption point). */
    val overflow: OverflowValue = OverflowValue.VISIBLE,
    /** CSS `position: relative` (absolute/static/fixed out of scope — 显式不做). */
    val positionRelative: Boolean = false,
    /**
     * CSS `top/right/bottom/left`（**相对定位**的四向偏移；`null` = `auto`/未声明）。
     * 只在 [positionRelative] 为真时生效；`%` 未支持（见账本 E12 残留）。Non-inherited.
     */
    val relativeInset: RelativeInset = RelativeInset(),
    /** CSS `overflow-wrap` (word breaking is a downstream breaker concern). */
    val overflowWrap: OverflowWrap = OverflowWrap.NORMAL,
    /** CSS `word-break`. */
    val wordBreak: WordBreak = WordBreak.NORMAL,
    /** CSS `direction: rtl` / `unicode-bidi` isolation marker — RTL flow is a separate milestone. */
    val directionRtl: Boolean = false,
    // ---- P2: font-variant / font-stretch (defaults = old rendering, computed only) ----
    /** CSS `font-variant`（small-caps 字形合成是后续消费点）。Inherited. */
    val fontVariant: FontVariant = FontVariant.NORMAL,
    /** CSS `font-stretch` 宽度比（1＝normal；condensed 系＜1，expanded 系＞1；字形压缩是后续消费点）。Inherited. */
    val fontStretch: Float = 1f,
    // ---- P1-2: table family (defaults = old geometry, §6 inv.3) ----
    /** CSS `border-spacing` horizontal/vertical (px). 0 = separate-but-touching (old behavior). */
    val borderSpacingH: Float = 0f,
    /** CSS `border-spacing` vertical (px). */
    val borderSpacingV: Float = 0f,
    /** CSS `border-collapse: collapse` (adjacent cell borders merge, spacing forced 0). */
    val borderCollapse: Boolean = false,
    /** CSS `caption-side: bottom` (default top). */
    val captionSideBottom: Boolean = false,
    /** CSS `empty-cells: hide` (empty cell backgrounds/borders skipped at draw). */
    val emptyCellsHide: Boolean = false,
    /** CSS `table-layout: fixed` (equal-split columns; default auto measures content). */
    val tableLayoutFixed: Boolean = false,
    // ---- P4-a1: float / clear (non-inherited; NONE = old block behavior) ----
    /** CSS `float`（围排消费后续；此处只落计算值）。 */
    val floatSide: FloatSide = FloatSide.NONE,
    /** CSS `clear`（消费后续；此处只落计算值）。 */
    val clearSide: ClearSide = ClearSide.NONE,
    // ---- P3-c: generated content + quotes/counters (defaults = old rendering, §6 inv.3) ----
    /** CSS `content`（null = none/normal，无生成内容；仅伪元素消费）。Non-inherited. */
    val content: List<ContentItem>? = null,
    /** CSS `quotes`（开/闭引号对表；null = UA 默认）。Inherited. */
    val quotes: List<String>? = null,
    /** CSS `counter-reset`（null = none）。Non-inherited. */
    val counterReset: Map<String, Int>? = null,
    /** CSS `counter-increment`（null = none）。Non-inherited. */
    val counterIncrement: Map<String, Int>? = null,
) {
    /** Any border edge with a positive width (drawn unless its style is explicitly none). */
    fun hasBorderEdges(): Boolean =
        border.top > 0f || border.right > 0f || border.bottom > 0f || border.left > 0f

    /** Whether this element paints anything in the box background/border slab (P3 compositing reads it). */
    fun hasPaintedSlab(): Boolean = backgroundColorHex != null || backgroundImageUrl != null || hasBorderEdges()

    /** 渲染层：纯背景填充（颜色或背景图）。只带边框、不带背景的块不得劫持祖先的背景属主，
     *  否则轻量路径下其行区画不出容器的底色（边框另按叶盒单画）。 */
    fun hasBackground(): Boolean = backgroundColorHex != null || backgroundImageUrl != null

    override fun toString(): String =
        "fs=${fontSizePx}px lh=${lineHeightRatio}" +
            if (colorHex != null) " color=$colorHex" else "" +
            listOfNotNull(
                bold.takeIf { it }?.let { "bold" },
                italic.takeIf { it }?.let { "italic" },
                decoration.lines.takeIf { it.isNotEmpty() }?.joinToString(",") { it.name.lowercase() },
            ).joinToString(" ", " [", "]")
}

/**
 * 把 [ComputedStyle.marginPct] / [ComputedStyle.paddingPct] 按包含块宽度解成像素
 * （CSS 2.1 §8.3 / §8.4：百分比外边距与内边距的**四个方向**都取包含块的**宽度**）。
 *
 * 无 `%` 分量时**原样返回同一个实例**（热路径零分配，非百分比书的每一处遍历都不受影响）。
 * 有 `%` 的边**替换**旧近似值，不与 [ComputedStyle.margin] 里按字号折出的旧值相加。
 *
 * 调用方：排版递归里知道包含块宽的那一层（[orilumn.reader.engine.laying.NormalFlowLayout] 的
 * 容器分支与自根向下折叠）。尚未接线的路径（表格单元格等）继续用旧近似，见各字段注释。
 */
fun ComputedStyle.withResolvedEdges(cbWidth: Int): ComputedStyle {
    val mp = marginPct
    val pp = paddingPct
    if (mp == null && pp == null) return this
    val w = cbWidth.toFloat()
    fun edge(px: Float, pct: Float): Float = if (pct != 0f) pct * w else px
    val m = if (mp != null) {
        Edges(edge(margin.top, mp.top), edge(margin.right, mp.right), edge(margin.bottom, mp.bottom), edge(margin.left, mp.left))
    } else margin
    val p = if (pp != null) {
        Edges(edge(padding.top, pp.top), edge(padding.right, pp.right), edge(padding.bottom, pp.bottom), edge(padding.left, pp.left))
    } else padding
    return copy(margin = m, padding = p, marginPct = null, paddingPct = null)
}
