package orilumn.reader.engine.skia

import orilumn.reader.engine.ImageLoader
import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.FontRun
import orilumn.reader.engine.css.WhiteSpace
import orilumn.reader.engine.css.cssHexToArgb
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.laying.BaselineShift
import orilumn.reader.engine.laying.BlockClassify
import orilumn.reader.engine.laying.EmptyGen
import orilumn.reader.engine.laying.FloatLead
import orilumn.reader.engine.laying.GenOf
import orilumn.reader.engine.laying.HiddenCheck
import orilumn.reader.engine.laying.HIDDEN_NONE
import orilumn.reader.engine.laying.StyledSegment
import orilumn.reader.engine.laying.adjustLineHeightsForInlineImages
import orilumn.reader.engine.laying.NormalFlowLayout
import orilumn.reader.engine.laying.RubyRun
import orilumn.reader.engine.laying.ShapeFontRequest
import orilumn.reader.engine.laying.ShapedGeometry
import orilumn.reader.engine.laying.TextDecorationRun
import orilumn.reader.engine.laying.adjustLineHeightsForRuby
import orilumn.reader.engine.laying.breakWrappedLines
import orilumn.reader.engine.laying.capFloatOf
import orilumn.reader.engine.laying.firstLetterUnitLength
import orilumn.reader.engine.laying.collectBaselineShifts
import orilumn.reader.engine.laying.collectColorRuns
import orilumn.reader.engine.laying.collectFontRuns
import orilumn.reader.engine.laying.collectInlineBoxRuns
import orilumn.reader.engine.laying.inlineImageEls
import orilumn.reader.engine.laying.collectRubyRuns
import orilumn.reader.engine.laying.collectTextDecorationRuns
import orilumn.reader.engine.laying.collectVisibilityHiddenRuns
import orilumn.reader.engine.laying.effectiveOpacity
import orilumn.reader.engine.laying.normalizeAnonymousRun
import orilumn.reader.engine.laying.styledSegments
import orilumn.reader.engine.laying.wsOfNode
import orilumn.reader.engine.layout.ListMarkers
import orilumn.reader.engine.text.TypographicProfile

/**
 * C2-P2b-2: 段落纯几何整形（无画笔、无字体池）—— 断行与落墨几何的**单源**。
 *
 * 同样的文本抽取、同样的伴生 runs、同一个 `InhouseParagraphBreaker` 断行、同样的注音行高增量；
 * 不建 `TextPaint`、不碰平台类型。重路径（`BoxChapterLayouter.shapeLeaf`）、轻路径与临时页
 * 都经本函数塑形 ⇒ 两端几何逐字节同源。
 *
 * @param isBlock 块判定（两侧同规则，单源 `orilumn.reader.engine.html.BLOCK_TAGS`）。
 */
fun shapeGeometry(
    el: MarkupElement,
    rootStyle: ComputedStyle,
    styles: Map<MarkupElement, ComputedStyle>,
    profile: TypographicProfile,
    widthPx: Int,
    listMarker: ListMarkers.ListMarker? = null,
    imageLoader: ImageLoader? = null,
    chapterHref: String = "",
    ancestorStyleOf: ((MarkupElement) -> ComputedStyle?)? = null,
    genOf: GenOf = EmptyGen,
    floatLead: FloatLead? = null,
    /** 行内图行高：classify/hidden 喂全即与盒流同口径配对 U+FFFC；缺省只用 isBlock＋不过滤。 */
    classify: BlockClassify? = null,
    hidden: HiddenCheck = HIDDEN_NONE,
    /**
     * `::first-letter` 伪元素计算样式查找（原发元素 → 样式；null = 无/未命中）。
     * 只对本叶根求一次：有命中就先分段（见 `styledSegments` 的 `firstLetter`），无则全程零开销。
     */
    firstLetterOf: ((MarkupElement) -> ComputedStyle?)? = null,
    /**
     * P3：分页层给该替换叶的高度上限（口径乙）。调用方喂 `LayoutBox.replaceableFitH`，
     * 与盒流测量同值 —— 量画同源的唯一渠道（见 `docs/分页高度约束与断页规则-方案.md` §5）。
     */
    replaceableFitH: Int? = null,
    /**
     * 本章**实际生效**的字间距（em）：由 [orilumn.reader.engine.BoxChapterLayouter] 与盒流按同一
     * 判据算出（读者没配 ⇒ 书的正文段落实测值）。缺省 = 读者设置（测试/直调）。
     * ⚠ 不能按叶自己去读样式：盒流全章共用一个断行器，塑形必须与它同值，否则量画分叉。
     */
    letterSpacingEm: Float = profile.letterSpacingEm ?: 0f,
    isBlock: (MarkupElement) -> Boolean,
    /**
     * 合成匿名 run 叶的源子节点包装（见 [NormalFlowLayout.anonymousRunWrapper]）。
     * 仅当按同一段表模板归一后的文本与匿名叶一致时启用；否则安全回退原叶行为。
     */
    anonymousSource: MarkupElement? = null,
): ShapedGeometry {
    // Replaceable (img) leaf: no text to shape — a synthetic single line whose height is the
    // resolved image height. The box flow already sized the geo; this shape only reports it.
    // Only reached for block-level img (CSS display:block); inline img never becomes its own leaf.
    if (el.tag == "img") {
        return ShapedGeometry(
            isReplaceable = true,
            replaceableBottom = NormalFlowLayout.replaceableHeightOf(el, rootStyle, widthPx, imageLoader, chapterHref, replaceableFitH, profile.density),
        )
    }
    // An anonymous text leaf belongs to its container block, so pair it with the parent's tag
    // (e.g. "入门指南" inside <h2> uses the heading font).
    val pairTag = if (el.tag == "#text") el.parent?.tag else el.tag
    // 取画笔请求（只装配不消费：未来卷曲凭它取 face）。
    val fontRequest = ShapeFontRequest(
        pairTag, rootStyle.fontFamilies, rootStyle.fontWeight, rootStyle.italic, rootStyle.monospace,
    )
    val leafWs = styles[el]?.whiteSpace
        ?: el.parent?.let { styles[it]?.whiteSpace }
        ?: rootStyle.whiteSpace
    val lookupStyle: (MarkupElement) -> ComputedStyle? = { n ->
        if (n === anonymousSource) null else styles[n] ?: ancestorStyleOf?.invoke(n)
    }
    val anonymous: Pair<MarkupElement, List<StyledSegment>>? = if (el.isText && anonymousSource != null) {
        val wrapper = anonymousSource
        val expected = normalizeAnonymousRun(el.text, leafWs)
        val segs = styledSegments(
            wrapper,
            { n -> if (n === wrapper) leafWs else lookupStyle(n)?.whiteSpace ?: leafWs },
            { lookupStyle(it)?.displayNone == true },
            { isBlock(it) },
            leafWs,
            genOf,
            lookupStyle,
            firstLetterOf = null,
        )
        if (segs.text == expected) wrapper to segs.segments else null
    } else null
    val root = anonymous?.first ?: el
    val sb = StringBuilder()
    if (anonymous == null) emitPlainText(el, styles, sb, rootStyle, genOf, isBlock)
    val text = if (anonymous != null) anonymous.second.joinToString("") { it.text } else sb.toString()
    if (text.isEmpty()) {
        return ShapedGeometry(
            text = "",
            alignment = rootStyle.textAlign,
            fontSizePx = rootStyle.fontSizePx.coerceAtLeast(1f),
            listMarker = listMarker,
            fontRequest = fontRequest,
        )
    }
    // 行内 face 段（`<code>`/`<strong>` 等）：与着色同构的同一遍历产出，断行与绘制按它整形。
    // 五家收集器同根同参：段表算一次共享（`precomputed`），各家折叠不变；文本/表/img 根走各自
    // 早退分支，共享表恒为 null 不浪费。P3-c 起这张表还负责 `::first-letter`：命中即把首字单列
    // 一段（携带伪元素样式），五家收集器一次到位（文本与字符数不变，只多一个段边界）。
    val sharedSegs: List<StyledSegment>? = when {
        anonymous != null -> anonymous.second
        el.isText || el.tag == "table" || el.tag == "img" -> null
        else -> styledSegments(
            el,
            { n -> wsOfNode(n, styles, el, rootStyle.whiteSpace) },
            { styles[it]?.displayNone == true },
            { isBlock(it) },
            leafWs,
            genOf,
            { styles[it] },
            firstLetterOf = firstLetterOf,
        ).segments
    }
    val fontRuns = fontRunsOf(root, styles, rootStyle, genOf, isBlock, sharedSegs)
    // P1-2: 行内基线位移段（sub/sup 等）：不断行几何，随段整形使量画一致。
    val baselineShifts = baselineShiftsOf(root, styles, rootStyle, genOf, isBlock, sharedSegs)
    // 行内盒（背景/边框）：横向 `padding`/`border` **参与断行宽度** ⇒ 必须断行前算好，
    // 且断行侧（本处）与绘制侧（`ShapedGeometry.inlineBoxRuns`）**同一份**（量画同源）。
    // 样式回退同 alpha：表外祖先按懒级联取。
    val inlineBoxes = inlineBoxRunsOf(
        root, styles, rootStyle, genOf, isBlock, sharedSegs,
        styleOf = lookupStyle,
    )
    // P1-2: white-space 断行单源（NOWRAP/PRE 不换行；与盒流同式）。
    // Whole-paragraph single-style break (canonical semantics): code-like mono 解析走
    // 级联 monospace 标志（与盒流 `style.monospace || tag == "pre"` 同式）。
    // 正文断行单源（与 BoxChapterLayouter 的两处接线同口）。
    val bodyBreaker = bodyParagraphBreaker(
        letterSpacingEm, profile.cjkLatinSpacingEm,
        // 与重路径断行器同一个排版策略（现代 / 传统吃掉行首全角空格，原书保留）。
        ignoreLeadingFullWidthSpace = profile.ignoreLeadingFullWidthSpace,
    )
    // E21 残留修复：`::first-letter{float:left}` 首字下沉（与盒流 `NormalFlowLayout` 同一份推算）。
    val capFloat = if (el.isText) {
        null
    } else {
        firstLetterOf?.invoke(el)?.let { capSt ->
            capFloatOf(
                capSt, rootStyle, text.substring(0, firstLetterUnitLength(text).coerceAtMost(text.length)),
                bodyBreaker,
            )
        }
    }
    // 多行嵌入批注的段落计划：与重路径同份段表（sharedSegs / 匿名段表）导出。
    val notePlan = orilumn.reader.engine.laying.NoteParagraphPlan.fromSegments(
        sharedSegs ?: anonymous?.second.orEmpty(),
    )
    val broken = breakWrappedLines(
        bodyBreaker,
        text, rootStyle, widthPx.coerceAtLeast(1),
        floatLead, pairTag, fontRuns, rootStyle.textIndentPx, baselineShifts,
        inlineBoxes, capFloat, notePlan,
    )
    val lineIndents = orilumn.reader.engine.laying.lineIndentsFor(
        broken, notePlan, rootStyle.textIndentPx,
        orilumn.reader.engine.laying.inlineBoxLeadInsetPx(inlineBoxes),
    )
    // P6-b: 叠排注音 runs（与 text 同构遍历；无注音回空表零回归）＋行高增量（与重路径同式）。
    val rubyRuns = rubyRunsOf(root, styles, rootStyle, genOf, isBlock, sharedSegs)
    val grownHeights = adjustLineHeightsForRuby(broken, broken.map { it.heightPx }, rubyRuns)
    // 行内图行高（渲染内核单源 laying/ImageLineHeights）：shape 自带终高，行窗/分页/格高同源。
    // 注音增量先合入 broken 副本再算图高，两者取高（与盒流 breakLeafLines 同口径）。
    // 图元素表与文本抽取同一遍历 → 与 U+FFFC 出现序一一对应；算一次存进 shape，绘制侧共用。
    val inlineImgs = if (text.indexOf('\uFFFC') >= 0) {
        inlineImageEls(root, classify ?: BlockClassify(isBlock), hidden)
    } else {
        emptyList()
    }
    val imageHeights = adjustLineHeightsForInlineImages(
        text,
        broken.mapIndexed { i, b ->
            orilumn.reader.engine.laying.BrokenLine(b.range, grownHeights.getOrElse(i) { b.heightPx })
        },
        root, styles, classify ?: BlockClassify(isBlock), hidden,
        widthPx, imageLoader, chapterHref,
        profile.density,
        // 轻路径窗口化表缺块级子树后代（表格内图）：经级联懒算真样式，不崩。
        resolveStyle = ancestorStyleOf,
        images = inlineImgs,
    )
    // Whole-paragraph single-style break (canonical semantics): code-like blocks resolve mono
    // exactly like the skia font stack ([SkParagraphFactory] CODE_TAGS rule).
    return ShapedGeometry(
        text = text,
        capFloat = capFloat,
        lineRanges = broken.map { it.range },
        lineHeights = imageHeights,
        // Q20：断词收尾随行搬进 shape（增量/临时页没有 LayoutBox 可读，见
        // [orilumn.reader.engine.laying.ParagraphShapeRef.shapeLineHyphenAtEnd]）。
        lineHyphenAtEnd = broken.map { it.hyphenAtEnd },
        // 标点挤压比例随行搬进 shape（同 Q20 理由，见
        // [orilumn.reader.engine.laying.ParagraphShapeRef.shapeLineSqueezeRatio]）。
        lineSqueezeRatio = broken.map { it.squeezeRatio },
        lineIndents = lineIndents,
        listMarker = listMarker,
        alignment = rootStyle.textAlign,
        fontSizePx = rootStyle.fontSizePx.coerceAtLeast(1f),
        colorRuns = colorRunsOf(root, styles, rootStyle.colorHex?.let(::cssHexToArgb), rootStyle.whiteSpace, genOf, isBlock, sharedSegs),
        fontRuns = fontRuns,
        baselineShifts = baselineShifts,
        // P3-a: 行阴影（currentColor 按块墨色解）＋着重号＋祖先 opacity（回退绘制同式）。
        // 手工 hex（`"#%08x".format` 是 JVM-only）：负数按补码 8 位，与 format 同串。
        textShadow = rootStyle.textShadow?.let { sh ->
            val argb = sh.colorHex?.let(::cssHexToArgb)
                ?: rootStyle.colorHex?.let(::cssHexToArgb) ?: profile.fgColor
            orilumn.reader.engine.css.TextShadow(sh.dx, sh.dy, sh.blur, "#" + argb.toUInt().toString(16).padStart(8, '0'))
        },
        emphasis = rootStyle.emphasisStyle,
        emphasisUnder = rootStyle.emphasisUnder,
        // 样式表命中即用；表外（匿名叶/内联表未覆盖的祖先）按根块→祖先回退。
        alpha = effectiveOpacity(root) { n ->
            if (anonymous != null && n === root) null else styles[n] ?: ancestorStyleOf?.invoke(n) ?: rootStyle
        },
        rubyRuns = rubyRuns,
        // 下划线区间（与 text 同构遍历；无下划线回空表零回归）。
        // **样式回退与 inlineBoxes/alpha 同口径**：装饰会沿祖先链**穿过块边界**传播
        // （`<a href><p>abc</p></a>` 的 abc 带链接下划线），而轻路径的 `styles` 只含叶根子树
        // （`LightPrepare.inlineStyles` 不含祖先）⇒ 不喂 `ancestorStyleOf` 就会把祖先那层装饰
        // 整个丢掉。症状：首开（临时表/增量塑形）看不到下划线，再开（磁盘表 canonical 全表）才有。
        decorationRuns = decorationRunsOf(
            root, styles, rootStyle, genOf, isBlock, sharedSegs,
            styleOf = lookupStyle,
        ),
        // 行内盒（背景/边框；无装饰回空表零回归）。样式回退同 alpha：表外祖先按懒级联取。
        inlineBoxRuns = inlineBoxes,
        // 叶内行内 `<img>`（U+FFFC 序）：页面图几何/占位隐藏共用（见 ParagraphShapeRef）。
        inlineImages = inlineImgs,
        // E10 `visibility: hidden` 覆盖区间（与叶文本同一段表；无隐藏声明的子树回空表零开销）。
        visibilityHiddenRuns = if (styles.any { it.value.visibilityHidden } || rootStyle.visibilityHidden) {
            collectVisibilityHiddenRuns(
                root, styles, rootStyle.visibilityHidden,
                { lookupStyle(it)?.displayNone == true }, { isBlock(it) },
                leafWs,
                genOf, sharedSegs,
                styleOf = lookupStyle,
            )
        } else {
            emptyList()
        },
        fontRequest = fontRequest,
    )
}

/** `shapeOf` 的文本抽取（同跳过规则；块判定由调用方经 [isBlock] 喂）。 */
fun emitPlainText(
    el: MarkupElement,
    styles: Map<MarkupElement, ComputedStyle>,
    sb: StringBuilder,
    rootStyle: ComputedStyle,
    genOf: GenOf = EmptyGen,
    isBlock: (MarkupElement) -> Boolean,
) {
    if (el.isText) {
        sb.append(normalizeAnonymousRun(el.text, rootStyle.whiteSpace))
        return
    }
    sb.append(
        styledSegments(
            el,
            { n -> wsOfNode(n, styles, el, rootStyle.whiteSpace) },
            { styles[it]?.displayNone == true },
            { isBlock(it) },
            styles[el]?.whiteSpace ?: rootStyle.whiteSpace,
            genOf,
            { styles[it] },
        ).text,
    )
}

/** 着色伴生（与文本抽取同一遍历骨架）。 */
fun colorRunsOf(
    el: MarkupElement,
    styles: Map<MarkupElement, ComputedStyle>,
    baseArgb: Int? = null,
    rootWs: WhiteSpace = WhiteSpace.NORMAL,
    genOf: GenOf = EmptyGen,
    isBlock: (MarkupElement) -> Boolean,
    /** 预计算段表（`shapeGeometry` 一次分段五家共享；null 即现算）。 */
    segs: List<StyledSegment>? = null,
) = collectColorRuns(
    el,
    styles,
    { styles[it]?.displayNone == true },
    { isBlock(it) },
    baseArgb,
    rootWs,
    genOf,
    precomputed = segs,
)

/** 字体伴生（只发与块自身 face 不同的段）。 */
fun fontRunsOf(
    el: MarkupElement,
    styles: Map<MarkupElement, ComputedStyle>,
    base: ComputedStyle,
    genOf: GenOf = EmptyGen,
    isBlock: (MarkupElement) -> Boolean,
    /** 预计算段表（`shapeGeometry` 一次分段五家共享；null 即现算）。 */
    segs: List<StyledSegment>? = null,
) = collectFontRuns(
    el,
    styles,
    { styles[it]?.displayNone == true },
    { isBlock(it) },
    FontRun(
        0, 0,
        base.fontFamilies,
        if (el.isText) el.parent?.tag else el.tag,
        base.fontWeight, base.italic, base.monospace,
        base.fontSizePx,
    ),
    base.whiteSpace,
    genOf,
    precomputed = segs,
)

/** 基线位移伴生（只发非基线段）。 */
fun baselineShiftsOf(
    el: MarkupElement,
    styles: Map<MarkupElement, ComputedStyle>,
    base: ComputedStyle,
    genOf: GenOf = EmptyGen,
    isBlock: (MarkupElement) -> Boolean,
    /** 预计算段表（`shapeGeometry` 一次分段五家共享；null 即现算）。 */
    segs: List<StyledSegment>? = null,
): List<BaselineShift> = collectBaselineShifts(
    el,
    styles,
    { styles[it]?.displayNone == true },
    { isBlock(it) },
    base.whiteSpace,
    genOf,
    precomputed = segs,
)

/** 叠排注音伴生（无注音回空表）。 */
fun rubyRunsOf(
    el: MarkupElement,
    styles: Map<MarkupElement, ComputedStyle>,
    base: ComputedStyle,
    genOf: GenOf = EmptyGen,
    isBlock: (MarkupElement) -> Boolean,
    /** 预计算段表（`shapeGeometry` 一次分段五家共享；null 即现算）。 */
    segs: List<StyledSegment>? = null,
) = collectRubyRuns(
    el,
    styles,
    { styles[it]?.displayNone == true },
    { isBlock(it) },
    base.whiteSpace,
    genOf,
    precomputed = segs,
)

/** 下划线伴生（无下划线回空表）。 */
fun decorationRunsOf(
    el: MarkupElement,
    styles: Map<MarkupElement, ComputedStyle>,
    base: ComputedStyle,
    genOf: GenOf = EmptyGen,
    isBlock: (MarkupElement) -> Boolean,
    /** 预计算段表（`shapeGeometry` 一次分段多家共享；null 即现算）。 */
    segs: List<StyledSegment>? = null,
    /** 样式回退（默认读 [styles] 表；轻路径喂懒级联 —— 祖先块上的装饰也要进栈）。 */
    styleOf: ((MarkupElement) -> ComputedStyle?)? = null,
) = collectTextDecorationRuns(
    el,
    styles,
    { styles[it]?.displayNone == true },
    { isBlock(it) },
    base.whiteSpace,
    genOf,
    precomputed = segs,
    styleOf = styleOf,
)

/** 行内盒伴生（无背景/边框回空表）。样式回退与 alpha 同口径：表外祖先走懒级联。 */
fun inlineBoxRunsOf(
    el: MarkupElement,
    styles: Map<MarkupElement, ComputedStyle>,
    base: ComputedStyle,
    genOf: GenOf = EmptyGen,
    isBlock: (MarkupElement) -> Boolean,
    /** 预计算段表（`shapeGeometry` 一次分段多家共享；null 即现算）。 */
    segs: List<StyledSegment>? = null,
    styleOf: ((MarkupElement) -> ComputedStyle?)? = null,
) = collectInlineBoxRuns(
    el,
    styles,
    { styles[it]?.displayNone == true },
    { isBlock(it) },
    base.whiteSpace,
    genOf,
    precomputed = segs,
    styleOf = styleOf,
)
