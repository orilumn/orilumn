package orilumn.reader.engine.text

import orilumn.reader.data.font.FontFamilyRole
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.io.Logger
import kotlin.math.roundToInt

/**
 * Computes layout constants from the "effective reading settings" (a pure projection, no side
 * effects) — S19 migrated the pure projection into commonMain, replacing the old Android
 * `android.graphics.Color` / `android.text.TextPaint` usages with pure ARGB/HSL math.
 *
 * Input: a snapshot of the settings actually effective for the current book after
 * [ReaderSettings.applyOverlay]. Output: font sizes, line spacing, paragraph gap, theme
 * foreground/background colors, reading margins, three font aliases and reader-specific
 * typography flags. Consumed by [orilumn.reader.engine.BoxChapterLayouter] and related engine code.
 *
 * Color scheme: composed from [ReaderSettings.scheme] (day/night). Day: 「原书」= 白底黑字
 * （书里写了的整页底色 / 正文 `color` 由回读层与级联覆盖），具体主题 = [ReaderSettings.bgOverride]
 * / [ReaderSettings.fgOverride]，空则白底 / 黑字；夜间由白天底色与墨色推导。
 */
data class TypographicProfile(
    /** Body font size (px), = fontSize base x fontScale relative factor. */
    val bodyPx: Float,
    /** Heading base font size relative to the body (h6); h1=x2.0, h6=x1.4, gradating by level. */
    val headingScale: Float,
    /** Quote-block font size relative to the body. */
    val quoteScale: Float,
    /** Code font size relative to the body. */
    val codeScale: Float,
    /** 行距倍数（CSS `line-height`）。**`null` = 读者没配** ⇒ UI 层不发行距声明，书自己的
     *  `line-height` 生效（书没写时由引擎初值 1.5 兜底）；任何实数照原样发（0 就是 0）。 */
    val lineSpacing: Float?,
    /** 首行缩进（em）：`null` = 读者没设过（ReaderUiSheet 不发声明，书的缩进原样）；0 与 N 都发声明。 */
    val firstLineIndentEm: Float?,
    /** Theme body-text color (ARGB). */
    val fgColor: Int,
    /** Theme background color (ARGB). */
    val bgColor: Int,
    /** Quote text color (slightly lighter than the body). */
    val quoteColor: Int,
    /** Reading left/right margin (px). */
    val marginLeft: Int,
    val marginRight: Int,
    /** Reading top/bottom margin (px). */
    val marginTop: Int,
    val marginBottom: Int,
    /**
     * 字体替换槽（空 = 不替换，跟随系统/原书）。正文/标题按书私有（换书不沿用），
     * [fontCode]、[fontSerif]/[fontSans] 与 [fontKaiti]/[fontFangsong] 是全局项（换书沿用，
     * 见 ReaderSettings）。
     */
    val fontBody: String,
    val fontTitle: String,
    val fontCode: String,
    /**
     * 读者对 CSS 通用族 `serif` / `sans-serif` 的替换族（空 = 平台默认候选链）。
     * 由 `StyleComputer` 在展开 `font-family` 值时把通用关键字前置替换（原关键字留栈尾兜底），
     * 即浏览器「默认字体」的语义：只改通用名的含义；原书设置下书的具名字体照旧生效，
     * 现代 / 传统主题下则由主题层接管字族（见 `modern.css` / `traditional.css`）。
     */
    val fontSerif: String = "",
    val fontSans: String = "",
    /** 书内楷体 / 仿宋族名的全局接管目标族（空 = 不接管；只作用于书本来源的族栈）。 */
    val fontKaiti: String = "",
    val fontFangsong: String = "",
    /** 用户在该族选的字重（族名 → CSS 字重）：UI 层发 `font-weight` 声明（`ReaderUiSheet.fontRules`）。
     *  `FontPoolSync` 用它决定预装哪几档面。 */
    val fontWeightAnchors: Map<String, Int> = emptyMap(),
    /** 同上但**按槽位隔离**：key = "fontTitle|族名"。
     *  只服务正文 / 标题两个按书私有的槽；全局字体槽只挑字族，字重由排版主题决定。 */
    val fontWeightAnchorsBySlot: Map<String, Int> = emptyMap(),
    /** Master switch to follow the original book styles. */
    val useOriginalStyle: Boolean,
    /** 排版主题 key ("original" | "modern" | "traditional"); drives the theme layer stylesheet
     *  (tier 42) and, via [build], the effective 首行缩进/段间距 for the UI layer. */
    val layoutTheme: String,
    /** Cover stretch switch (true = stretch fullscreen). */
    val coverStretch: Boolean,
    /** 段间距（**绝对值 em，0..2**）：`null` = 读者没配 ⇒ 引擎不覆盖（书/主题/UA 的 p-li 边距原样）；
     *  `N` = p/li 上下外边距固定 N em（绝对值，不随书放大缩小）。 */
    val paragraphSpacingEm: Float?,
    /** 疏密：p/li 之外一切块级纵边距乘算 (1.0 = 原书节奏，0 = 结构块边距清零)。 */
    val paragraphGapScale: Float,
    /** 字间距（em）：`null` = 读者没配 ⇒ 引擎**按书**（正文段落自己的 `letter-spacing`，
     *  书没写就是 0）；`N` = 读者覆盖，全章按 N em 排（-0.2..0.2，槽位 /500）。
     *  由断行器与绘制侧同源消费（见 `BoxChapterLayouter.chapterLetterSpacingEm`）。 */
    val letterSpacingEm: Float?,
    /** CJK–Latin automatic spacing in em (0..1.0)：中英之间的那道缝。 */
    val cjkLatinSpacingEm: Float = 0f,
    /**
     * 相邻标点空白压缩开关（默认打开）：打开后才允许压缩相邻标点之间的空白
     * （左墨左槽收右侧空隙，上限 0.5em）；关闭 ⇒ 不压缩。只在绘制侧无条件
     * 施加（只减不增），不进断行预留。
     */
    val adjacentPunctSingleWidth: Boolean = true,
    /**
     * TrueType 强制自动微调（全局开关，默认关）：开启后逐字落墨对含 `glyf` 表的字体
     * 强制启用自动微调；进分页键、触发重排，切排版主题不重置。
     */
    val forceAutoHint: Boolean = false,
    /**
     * 平台层实测的 dp→物理像素倍率（口径见 [build]）。
     *
     * 引擎画布恒为物理像素，读者设置（dp）已在 [build] 里乘过它；书里**图片资源自身的像素
     * 尺寸**按 CSS px 语义解释（浏览器/其它阅读器同口径），故这里保留倍率，供排版/渲染层把
     * 图片固有尺寸换算到画布像素（`NormalFlowLayout.replacedUsedSize` 一族）。
     * 倍率一律由平台层实测后传入，内核只做乘法，不猜设备参数。
     */
    val density: Float = 1f,
    /**
     * 是否画书里 `body` 的整页**底色**（阅读主题 = 原书，且不是夜间模式）。
     *
     * 背景**图**不受此开关影响，始终传播到整页（见 `BoxDrawer.drawOnPage`）；只有底色受控：
     *  - 阅读主题 = 原书（[ReaderSettings.readingThemeOriginal]）⇒ 听书，画出书的 `body` 底色；
     *    书没写底色时页面就是白纸（读者色彩槽此时不参与，见 [build] 的 `colors`）；
     *  - 读者选了具体阅读主题（精白 / 象牙白 / 自定义…）⇒ 页面底色归阅读主题，书底色不画；
     *  - 夜间模式是读者显式选择 ⇒ 一律不画书的亮色底。
     *
     * 该判断落在回读层（`BookDocumentController.pageBackgrounds`），不进分页键：颜色本就
     * 刻意排除在 `LayoutParamKey` 之外，换主题不重排，只重栅格。
     */
    val useBookPageColor: Boolean = true,
) {

    /** 主题感知链接色（Z4 单源）：暗底亮青 (#71B8FF) / 亮底深蓝 (#1A66CC)，按背景亮度判定。
     *  平板 `CssLayouter.linkColorHex` 与桌面 `DesktopReaderHost.linkColorHex()` 公式平移后
     *  统一委托本属性，两端同一份颜色决策。 */
    val linkColorHex: String
        get() {
            val lum = (0.299 * red(bgColor) + 0.587 * green(bgColor) + 0.114 * blue(bgColor)) / 255.0
            return if (lum < 0.5) "#71B8FF" else "#1A66CC"
        }

    /**
     * 通用族替换表（`serif`→[fontSerif]、`sans-serif`→[fontSans]、`monospace`→[fontCode]），
     * 只含读者真配了的项。
     *
     * 三个槽是**同一条通道**：读者只改 CSS 通用关键字的含义，具体族由全局设置决定；
     * 原书设置下书的具名字体一概不动，主题模式下由主题层接管字族。等宽走 [fontCode]
     * ——「代码用什么字体」和「衬线/无衬线是哪一族」
     * 是同一个问题（通用名 → 读者全局选择的族），只是槽不同；因此书里任何地方写
     * `font-family: monospace`（不只 `pre/code` 标签）都落在这个槽上。
     *
     * 消费方是 `StyleComputer`：解析 `font-family` 时把通用关键字替换成读者选的族并**保留原关键字
     * 在栈尾**兜底。没配 ⇒ 空表 ⇒ 完全维持原行为（平台的 serif/sans-serif/monospace 候选链）。
     */
    val genericFontAliases: Map<String, String>
        get() {
            val out = LinkedHashMap<String, String>(3)
            if (fontSerif.isNotBlank()) out["serif"] = fontSerif.trim()
            if (fontSans.isNotBlank()) out["sans-serif"] = fontSans.trim()
            if (fontCode.isNotBlank()) out["monospace"] = fontCode.trim()
            return out
        }

    /**
     * 排印角色族映射表（楷体 / 仿宋角色 → 读者选定的族），只含非空槽。
     *
     * 与 [genericFontAliases] 同属「级联后族名替换」通道，但只作用于**书本来源**的族栈：
     * 书里写 `KaiTi` / `楷体` / `FangSong` 等已知名称时，由 `StyleComputer` 在该项前插入读者
     * 选定族并保留原族名作逐字形回退。空表 = 不接管。
     */
    val fontRoleAliases: Map<FontFamilyRole, String>
        get() {
            val out = LinkedHashMap<FontFamilyRole, String>(2)
            if (fontKaiti.isNotBlank()) out[FontFamilyRole.KAITI] = fontKaiti.trim()
            if (fontFangsong.isNotBlank()) out[FontFamilyRole.FANGSONG] = fontFangsong.trim()
            return out
        }

    /**
     * 行首全角空格（U+3000）是否量成零宽 —— **排版策略，单源在本属性**。
     *
     * - 现代 / 传统：`true`。缩进只由 CSS `text-indent` 决定，书里手打在段首的 `　　` 不再叠加；
     * - 原书：`false`。书没写 `text-indent` 时，手打的 `　　` **就是**它的缩进，吃掉等于改书。
     *
     * 渲染层只提供机制（`SkiaRunMeasurer.advances` / `LineAligner` 的同名形参），不认主题；
     * 排版层（[orilumn.reader.engine.BoxChapterLayouter] 一族）读本属性，把判定随断行器与
     * `DrawLine` 一起下发，保证量画同源。
     */
    val ignoreLeadingFullWidthSpace: Boolean get() = !useOriginalStyle

    companion object {
        /** 「原书」书没写背景色时的页面底色：白纸。 */
        private const val WHITE_PAGE_BG: Int = 0xFFFFFFFF.toInt()

        /** 「原书」书没写文字色时的正文字色：纯黑。 */
        private const val BLACK_TEXT_FG: Int = 0xFF000000.toInt()

        /**
         * 现代主题的默认行距。
         *
         * 行距有滑块（读者可调）⇒ 按层叠纪律，它的生效值只能有一处来源：存进 [ReaderSettings]、
         * 由 UI 层（tier 44）发 `line-height` 声明（主题层 asset 不写行距）。切主题时写成本书的
         * 显式值，面板读数即该值；读者拖滑块即覆盖。再次点击当前主题不重置，只有切到别的模式
         * 再切回来时才回到本预设。
         */
        const val MODERN_LINE_SPACING = 1.4

        /**
         * 现代主题的默认段间距（绝对值 em）。
         *
         * 段间距有滑块（读者可调）⇒ 切主题时必须写成本书的**显式值**，滑块读数即生效值；
         * 用 `null` 表示「听主题层」会让面板回落到原书实测或 `0`，滑块不再反映实际段距
         * （现代主题实际是 `p,li{margin:1em 0}` 的 1em）。引擎 `paragraphEm = 1.0` 直接把
         * `p`/`li` 上下外边距定为 1em，与主题层同值；书当作标题用的段落例外照旧不接管。
         */
        const val MODERN_PARAGRAPH_SPACING = 1.0

        /** 传统主题的默认行距（口径同 [MODERN_LINE_SPACING]）。 */
        const val TRADITIONAL_LINE_SPACING = 1.5

        /**
         * Computes layout constants from the effective settings (pure projection).
         *
         * Unit convention: font sizes/margins/gaps in the settings are stored in **dp** (aligned
         * with HTML/CSS, consistent across devices); [density] is the current device
         * dp→physical-pixel factor, converting dp to **physical pixels** for the shaping layer
         * (`px = dp x density`). pageWidth is injected by the caller in physical pixels
         * (View.getWidth); the whole lower engine works in physical pixels — both conventions match.
         */
        fun build(s: ReaderSettings, density: Float = 1f): TypographicProfile {
            // 切排版主题时，withLayoutTheme 按目标模式重置本书私有排版项（字号、正文字体 /
            // 标题字体及其字重、行距、段间距、疏密、缩进、字距）；四向页边距属于读者几何，
            // 任何主题切换都不动（保留默认值或读者已调过的值）。全局项不动。
            // 不可调的基线（字体族、首行缩进、对齐）仍由主题层 `traditional.css` / `modern.css` 声明。
            // 此处一律原样透传存储值：滑块值即生效值，用户拖滑块永远是最高优先级。
            // 原书设置 = `layoutTheme == "original"` ⇒ 主题层整张不加载，书自己的 CSS 说了算。
            val original = s.layoutTheme == "original"
            val body = dpToPxF(s.fontSize.toDouble() * ReaderSettings.fontScaleToRatio(s.fontScale), density)
            val (bg, fg, quote) = colors(s)
            return TypographicProfile(
                bodyPx = body,
                headingScale = 1.4f,
                quoteScale = 1.0f,
                codeScale = 0.92f,
                lineSpacing = s.lineSpacing?.toFloat(),
                firstLineIndentEm = s.firstLineIndent?.coerceIn(0.0, 10.0)?.toFloat(),
                fgColor = fg,
                bgColor = bg,
                quoteColor = withAlpha(fg, 0.72f),
                marginLeft = dpToPx(s.marginLeft, density),
                marginRight = dpToPx(s.marginRight, density),
                marginTop = dpToPx(s.marginTop, density),
                marginBottom = dpToPx(s.marginBottom, density),
                // 字体槽: 预设写 "" = 不替换 (跟原书); 用户选字体后写入非空值 → 生效.
                fontBody = s.fontBody,
                fontTitle = s.fontTitle,
                fontCode = s.fontCode,
                // 通用族替换（衬线/无衬线）与楷体/仿宋角色映射：纯全局项，换书沿用
                // （只挑字族，字重由主题 / 书按角色决定）。
                fontSerif = s.fontSerif,
                fontSans = s.fontSans,
                fontKaiti = s.fontKaiti,
                fontFangsong = s.fontFangsong,
                fontWeightAnchors = s.fontWeightAnchors,
                fontWeightAnchorsBySlot = s.fontWeightAnchorsBySlot,
                useOriginalStyle = original,
                layoutTheme = s.layoutTheme,
                coverStretch = s.coverStretch,
                // 段间距/字距: 同样原样透传, 用户可随时调整.
                paragraphSpacingEm = s.paragraphSpacing?.coerceIn(0.0, 2.0)?.toFloat(),
                paragraphGapScale = (s.paragraphGap / 100f).toFloat(),
                letterSpacingEm = s.letterSpacing?.let { Math.round(it.coerceIn(-100.0, 100.0)) / 500f },
                cjkLatinSpacingEm = (s.cjkLatinSpacing.coerceIn(0.0, 100.0) / 100f).toFloat(),
                adjacentPunctSingleWidth = s.adjacentPunctSingleWidth,
                forceAutoHint = s.forceAutoHint,
                density = density,
                // 阅读主题 = 原书才听书的 body 底色；夜间是显式选择，一律让位。
                useBookPageColor = s.readingThemeOriginal && s.scheme != "night",
            )
        }

        /**
         * 切排版主题：**按目标模式重置本书的排版参数**，但保留全局设置与读者几何（四向页边距）。
         * 详见 `docs/设置模型整改计划.md` §3.5。
         *
         * 重置范围（全部是本书私有项）：
         * - 字体：正文 / 标题字族与它们的按槽字重（全局的衬线 / 无衬线 / 等宽 / 楷体 / 仿宋槽不动）；
         * - 字号：`fontSize` / `fontScale`；
         * - 间距页：首行缩进、行距、段间距、疏密；
         * - 文字页：字间距、混排字距。
         *
         * **四向页边距不在重置范围**：它要么是默认值，要么是读者自己调过的值；现代 / 传统 /
         * 原书三者互切一律原样保留，不读书的 CSS，也不因切到原书模式而回退或套用书的页边距。
         *
         * 各模式自己的预设：
         * - 传统：行距 [TRADITIONAL_LINE_SPACING]，段间距 0（p/li 边距清零，靠主题层缩进分
         *   段落），疏密 100；缩进 / 字族仍由主题层 `traditional.css` 声明，读者层不钉显式值。
         * - 现代：行距 [MODERN_LINE_SPACING]，段间距 [MODERN_PARAGRAPH_SPACING]（1.0，
         *   `p`/`li` 上下 1em，与主题层的 `p,li{margin:1em 0}` 同值；显式写入使滑块
         *   显示生效值，不用 `null` 表示「不改变」），疏密 100；缩进 / 字族由
         *   `modern.css` 声明。
         * - 原书设置：排版项回到「不声明」，书的 CSS 重新说了算；页边距仍保持读者的现值。
         *
         * **全局项不碰（唯一例外：切回原书时阅读主题也回到原书）**：`fontSerif` / `fontSans` /
         * `fontCode` / `fontKaiti` / `fontFangsong`、亮度、笔记族、开关族都不在此范围；
         * 阅读主题只有 `readingThemeOriginal`
         * 在切到原书时置真（现代 / 传统不动它），读者上一次选的底色 / 墨色原样保留给具体主题。
         * 全局字体槽只挑字族，字重由排版主题决定。
         *
         * 重新点击当前模式直接返回原设置（不重置、不提交），见调用方同一判断。
         */
        @JvmStatic
        fun withLayoutTheme(s: ReaderSettings, theme: String): ReaderSettings {
            // 相同模式不产生任何副作用：把它当成一个「无操作」按钮。
            if (s.layoutTheme == theme) return s
            val base = ReaderSettings.DEFAULT
            val (lineSpacing, paragraphSpacing) = when (theme) {
                "traditional" -> TRADITIONAL_LINE_SPACING to 0.0
                "modern" -> MODERN_LINE_SPACING to MODERN_PARAGRAPH_SPACING
                else -> base.lineSpacing to base.paragraphSpacing
            }
            return s.copy(
                layoutTheme = theme,
                // 切回原书：阅读主题也回到原书（书的整页底色/文字色才跟着回来）；
                // 现代 / 传统不碰阅读主题——我们没有为它们保留单独的颜色设置。
                readingThemeOriginal = if (theme == "original") true else s.readingThemeOriginal,
                // 字体：正文 / 标题回到该模式自己的字族来源（主题层或书），按槽字重一并清掉。
                fontBody = "",
                fontTitle = "",
                fontWeightAnchors = base.fontWeightAnchors,
                fontWeightAnchorsBySlot = base.fontWeightAnchorsBySlot,
                // 字号。
                fontSize = base.fontSize,
                fontScale = base.fontScale,
                // 间距页。
                firstLineIndent = base.firstLineIndent,
                lineSpacing = lineSpacing,
                paragraphSpacing = paragraphSpacing,
                paragraphGap = base.paragraphGap,
                // 页边距：读者几何，保留默认值或读者已调过的值，任何主题切换都不动。
                marginTop = s.marginTop,
                marginBottom = s.marginBottom,
                marginLeft = s.marginLeft,
                marginRight = s.marginRight,
                // 文字页。
                letterSpacing = base.letterSpacing,
                cjkLatinSpacing = base.cjkLatinSpacing,
                adjacentPunctSingleWidth = base.adjacentPunctSingleWidth,
            )
        }

        /** dp -> physical pixels (Int): the whole engine unifies this conversion
         * `px = dp x density` here, avoiding scattered reimplementation. */
        fun dpToPx(dp: Int, density: Float): Int = (dp * density).roundToInt()

        /** dp -> physical pixels (Float): for fractional scenarios like the body font size. */
        fun dpToPxF(dp: Double, density: Float): Float = (dp * density).toFloat()

        /** Composes the theme colors: night uses a dark background with light text, day the
         * reverse; overrides take priority.
         *
         * When in night mode and a day-background override exists, we automatically generate a
         * darkened night version from the day version via HSL: invert lightness, clamp saturation
         * and lightness, keep original hue; this preserves the base color's temperature.
         */
        private fun colors(s: ReaderSettings): Triple<Int, Int, Int> {
            // 「原书」只听书：读者色彩槽（[ReaderSettings.bgOverride] / [ReaderSettings.fgOverride]）
            // 是给具体阅读主题的，原书一概不消费 —— 否则切一次别的主题再切回原书，页面还带着
            // 那个主题的颜色（「原书跟着其他主题变」）。书里的整页底色由回读层画，书里的正文
            // `color` 由级联给；书没写背景/文字色时落到白底黑字。
            val original = s.readingThemeOriginal
            val dayBg = if (original) WHITE_PAGE_BG
            else s.bgOverride.takeIf { it.isNotBlank() }?.let(::parseColor) ?: WHITE_PAGE_BG
            val dayFg = if (original) BLACK_TEXT_FG
            else s.fgOverride.takeIf { it.isNotBlank() }?.let(::parseColor) ?: BLACK_TEXT_FG
            return when (s.scheme) {
                "night" -> {
                    val nightBg = if (dayBg != 0) nightBackgroundOf(dayBg) else 0xFF121212.toInt()
                    // Text is handled independently of the background: mirror the day ink's luminance
                    // (day concentrates to #222222, night dilutes to #DDDDDD); no HSL hue transform for text.
                    val nightFg = nightForegroundOf(dayFg)
                    Triple(nightBg, nightFg, withAlpha(nightFg, 0.72f))
                }
                else -> Triple(dayBg, dayFg, withAlpha(dayFg, 0.72f))
            }
        }

        /**
         * Generate a night-mode background color from a day-mode background color using HSL inversion:
         * invert lightness, clamp saturation and lightness to avoid pure black/overly saturated colors,
         * keep the original hue. Text remains independent (fixed light/dark based on scheme).
         *
         * If the day background is already dark (lightness < 0.5) return it unchanged.
         * Algorithm: HSL (not HSV) to preserve hue, keep color temperature consistent.
         */
        @JvmStatic
        fun nightBackgroundOf(dayColor: Int): Int {
            val l = hslLightness(dayColor)
            if (l < 0.5f) {
                // Day background is already dark, do nothing
                return dayColor
            }
            val (h, s) = hslHueSaturation(dayColor, l)
            var newL = 1.0f - l
            var newS = s
            // Clamp saturation to avoid over-saturated dark colors which are harsh on eyes
            newS = minOf(newS, 0.12f)
            // Clamp lightness to avoid pure black (helps reduce OLED flicker and improves contrast)
            newL = maxOf(newL, 0.08f)
            return hslToRgb(h, newS, newL)
        }

        /**
         * HSL 明度（0..1），**全仓「颜色暗不暗」的唯一判据**。
         *
         * 抽出来是为了让 [nightBackgroundOf] 与 [isDarkBackground] 共用同一阈值
         * （`l < 0.5`）：两个用途一旦各写一份，日后改阈值就会漏改一处，
         * 出现「夜间背景按 A 判暗、状态栏图标按 B 判亮」的错位。
         */
        private fun hslLightness(color: Int): Float {
            val r = red(color) / 255f
            val g = green(color) / 255f
            val b = blue(color) / 255f
            return (maxOf(r, g, b) + minOf(r, g, b)) / 2f
        }

        /** 色相与饱和度（0..1），依赖已算好的 [hslLightness] 以免重复扫通道。 */
        private fun hslHueSaturation(color: Int, l: Float): Pair<Float, Float> {
            val r = red(color) / 255f
            val g = green(color) / 255f
            val b = blue(color) / 255f
            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            if (max == min) return 0f to 0f
            val d = max - min
            val s = if (l > 0.5f) d / (2 - max - min) else d / (max + min)
            val h = when (max) {
                r -> ((g - b) / d + if (g < b) 6 else 0) / 6f
                g -> ((b - r) / d + 2) / 6f
                b -> ((r - g) / d + 4) / 6f
                else -> 0f
            }
            return h to s
        }

        /**
         * 这个颜色算不算**暗色**（背景用）。判据与 [nightBackgroundOf] 的「已暗则原样保留」同一阈值。
         *
         * 层级：**排版层**背景色单源的派生查询。调用方是用户层（Android 状态栏图标明暗），
         * 但**判据本身不许下沉到调用方重写** —— 一旦下游自己算一遍灰度，就会与夜间背景
         * 的暗色判定分叉。
         */
        @JvmStatic
        fun isDarkBackground(color: Int): Boolean = hslLightness(color) < 0.5f

        /**
         * 系统栏图标该用**深色**（true）还是**浅色**（false）。
         *
         * 语义对齐 Android 的 `WindowInsetsControllerCompat.isAppearanceLightStatusBars`：
         * true = 「状态栏底色是亮的」⇒ 系统画深色图标。
         *
         * **为什么不看 `scheme`**：夜间模式下 [colors] 必给暗底（[nightBackgroundOf] 保证），
         * 所以 `scheme != "night"` 在**夜间**一直是对的；但 `day` 分支的底色是白纸或
         * [ReaderSettings.bgOverride] 原值，用户可以用滑块调深、可以存深色自定义预设 ——
         * 那时底色是暗的而 `scheme` 仍是 `day`，
         * 判「深色图标」就画在暗底上，**看不见**。故必须按**实际底色**判。
         *
         * ⚠ **边界**：书中 CSS 自带的背景图会铺在底色之上。本函数只看纯色底色，
         * 故「深色底 + 浅色背景图」时图标色仍可能不合 —— 背景图非设置项（书里 HTML 自带），
         * 要判就得采样位图，超出本函数职责，不在这里猜。
         */
        @JvmStatic
        fun wantsLightBarIcons(s: ReaderSettings): Boolean = !isDarkBackground(colors(s).first)

        /** Convert HSL (h: 0..1, s: 0..1, l: 0..1) to packed ARGB Int. */
        private fun hslToRgb(h: Float, s: Float, l: Float): Int {
            val r: Float
            val g: Float
            val b: Float
            if (s == 0f) {
                r = l
                g = l
                b = l
            } else {
                fun hue2rgb(p: Float, q: Float, t: Float): Float {
                    var tt = t
                    if (tt < 0) tt += 1
                    if (tt > 1) tt -= 1
                    return when {
                        tt < 1 / 6f -> p + (q - p) * 6 * tt
                        tt < 1 / 2f -> q
                        tt < 2 / 3f -> p + (q - p) * (2 / 3f - tt) * 6
                        else -> p
                    }
                }
                val q = if (l < 0.5f) l * (1 + s) else l + s - l * s
                val p = 2 * l - q
                r = hue2rgb(p, q, h + 1 / 3f)
                g = hue2rgb(p, q, h)
                b = hue2rgb(p, q, h - 1 / 3f)
            }
            return argb(255, (r * 255).toInt(), (g * 255).toInt(), (b * 255).toInt())
        }

        /**
         * Map a day-mode (dark) ink to a night-mode (light) ink by mirroring its luminance.
         * Text is independent from the background transform: day concentrates (#222222) ↔ night
         * dilutes (#DDDDDD). Ink is grayscale, so an exact mirror of the gray channel keeps it neutral.
         */
        @JvmStatic
        fun nightForegroundOf(dayColor: Int): Int {
            val gray = ((red(dayColor) + green(dayColor) + blue(dayColor)) / 3).coerceIn(0, 255)
            val light = (255 - gray).coerceIn(160, 255)
            return argb(255, light, light, light)
        }

        /**
         * Parses `#RGB` / `#ARGB` / `#RRGGBB` / `#AARRGGBB` hex into a packed ARGB Int
         * (RGB triple is always opaque, matching Android's `Color.parseColor`). On any malformed
         * input the default night-safe ink is returned instead of throwing (a pure equivalent of
         * the previous `Color.parseColor` call never crashing the profile build).
         */
        private fun parseColor(hex: String): Int = runCatching {
            val h = hex.trim().removePrefix("#")
            when (h.length) {
                3 -> argb(255, hexNibble(h, 0), hexNibble(h, 1), hexNibble(h, 2))
                4 -> argb(hexNibble(h, 0), hexNibble(h, 1), hexNibble(h, 2), hexNibble(h, 3))
                6 -> argb(255, hexByte(h, 0), hexByte(h, 2), hexByte(h, 4))
                8 -> argb(hexByte(h, 0), hexByte(h, 2), hexByte(h, 4), hexByte(h, 6))
                else -> error("invalid hex length")
            }
            // 脏书 CSS 颜色回退保留（渲染层不为一个颜色炸整章），但记 w——否则与书内声明
            // 不一致且无迹可查。失败是按书稀有事件，非高频，可打。
        }.onFailure { Logger.w("Orilumn.CSS", "parseColor fallback $hex ${it.message}") }
            .getOrElse { 0xFF2B2B2B.toInt() }

        /** Expands a single hex digit into a full channel (`f` → `0xff`), per `Color.parseColor`'s `#rgb` rule. */
        private fun hexNibble(h: String, i: Int): Int {
            val v = h[i].digitToInt(16)
            return v * 17
        }

        /** Reads a 2-nibble channel starting at [i]. */
        private fun hexByte(h: String, i: Int): Int =
            h[i].digitToInt(16) * 16 + h[i + 1].digitToInt(16)

        private fun withAlpha(color: Int, alpha: Float): Int =
            argb((alpha * 255).toInt(), red(color), green(color), blue(color))

        // ---- pure ARGB helpers (replacing android.graphics.Color) ----
        private fun red(c: Int): Int = (c ushr 16) and 0xFF
        private fun green(c: Int): Int = (c ushr 8) and 0xFF
        private fun blue(c: Int): Int = c and 0xFF
        private fun argb(a: Int, r: Int, g: Int, b: Int): Int =
            (a shl 24) or (r shl 16) or (g shl 8) or b
    }
}