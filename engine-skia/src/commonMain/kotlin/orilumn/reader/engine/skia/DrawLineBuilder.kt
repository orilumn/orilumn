package orilumn.reader.engine.skia

import orilumn.reader.engine.ImageBoundsReader
import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.cssHexToArgb
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.layout.ListMarkers
import orilumn.reader.engine.laying.BlockClassify
import orilumn.reader.engine.laying.BoxDrawer
import orilumn.reader.engine.laying.BoxLayoutResult
import orilumn.reader.engine.laying.DrawKind
import orilumn.reader.engine.laying.HiddenCheck
import orilumn.reader.engine.laying.LayoutBox
import orilumn.reader.engine.laying.NormalFlowLayout
import orilumn.reader.engine.laying.contentClip
import orilumn.reader.engine.laying.effectiveOpacity
import orilumn.reader.engine.laying.inlineBoxLeadInsetPx
import orilumn.reader.engine.laying.inlineImageEls
import kotlin.math.roundToInt

/**
 * Q1 输出端单源：把盒式布局结果投影成 [DrawLine] 绘制指令（章节绝对 Y）。
 *
 * 原先只在桌面 `DesktopReaderHost`（S32）里私有实现；Q1-a 平移到 engine-skia 共享，
 * 桌面和平板共用这一份「盒叶 → 每行 DrawLine」，文本逐行在 [LineWindowDrawer] 用
 * [SkParagraphFactory] 单行整形绘制（区间即盒流塑形输入区间 `leafText`，几何不漂移）。
 *
 * 约定（对齐 BoxPageRenderer 旧绘制语义）：
 *  - `xLeft` = 表叶 contentLeft + 自身 border.left + padding.left（P3）；
 *  - `listMarker` 只挂首个载体叶（firstCarrierSet）的首行（P3 与平板「每 <li> 只画一个 bullet」
 *    同一标的）；
 *  - 替换块（img/table）不产出 DrawLine —— 行仍由盒流占位，像素绘制由宿主层叠加。
 */
object DrawLineBuilder {

    fun build(
        result: BoxLayoutResult,
        styleMap: Map<MarkupElement, ComputedStyle>,
        classify: BlockClassify,
        hidden: HiddenCheck,
        letterSpacingEm: Float,
        /**
         * 混排字距（em）—— 与 [letterSpacingEm] 同类但**独立开关**：
         * `letterSpacing` 是 CSS 属性（每码本都加），混排字距是**注入式**的（只在边界处加，
         * 且可能吃掉一个手打空格），两者口径不同，不能合成一个形参。
         *
         * 插在 [letterSpacingEm] **之后**（不像 [LineAligner.align] 那样只能追加到末尾）是因为本
         * 函数的形参**除 `letterSpacingEm` 外全带默认值**：越过 `letterSpacingEm` 的调用点必须用
         * 命名实参，而形参类型两两不同（`Float` / `Int`），类型检查能挡住错位。
         * ⚠ 但 `letterSpacingEm` 之后**紧邻**的那一个仍可能被位置实参静默吃掉：
         *   `build(..., 0f, ink)` 会把 `ink`（Int）绑到本形参（Float）——那个会**编译报错**（类型不符），
         *   所以这一个是安全的；真正危险的形状是「新形参与旧形参同类型且紧邻」，那种才会无声改语义。
         */
        cjkLatinSpacingEm: Float = 0f,
        /** 文本墨色（ARGB Int，调用方喂 TypographicProfile.fgColor），逐行写入 DrawLine。 */
        inkColor: Int = 0xFF000000.toInt(),
        /** P3-c 生成内容查找（空即无，旧路径；调用方喂与塑形同一 phase-1 结果）。 */
        genOf: orilumn.reader.engine.laying.GenOf = orilumn.reader.engine.laying.EmptyGen,
        /** `::first-letter` 伪元素查找（null = 无该规则；必须与塑形同源，否则首字画错字号）。 */
        firstLetterOf: orilumn.reader.engine.laying.FirstLetterOf? = null,
        /** 显示密度（只影响虚线边框的段/隙比例，见 [DrawLine.deviceScale]）。 */
        deviceScale: Float = 1f,
        /**
         * 行内图占位隐藏判据（null = 不隐，占位字形照旧）：只有真能贴出来的槽位才隐
         * U+FFFC 字形，缺 loader/href/src 时保留占位，避免「字没了图也没有」。
         */
        imageLoader: ImageBoundsReader? = null,
        chapterHref: String = "",
        /**
         * 行首全角空格（U+3000）是否量成零宽 —— **排版层下发的策略**（调用方喂
         * `TypographicProfile.ignoreLeadingFullWidthSpace`：现代 / 传统开、原书关）。
         * 本投影只把判定写进每行 [DrawLine]；断行侧必须用同一个值（否则量画失配）。
         */
        ignoreLeadingFullWidthSpace: Boolean = false,
        /**
         * 相邻标点空白压缩开关（默认打开）：打开后才允许压缩相邻标点之间的空白
         * （左墨左槽收右侧空隙，上限 0.5em）；关闭 ⇒ 不压缩。逐行写进
         * [DrawLine.adjacentPunctTargetEm]。
         */
        adjacentPunctSingleWidth: Boolean = true,
    ): Map<Int, DrawLine> {
        val out = HashMap<Int, DrawLine>()
        val leaves = ArrayList<LayoutBox>()
        fun collect(boxes: List<LayoutBox>) {
            for (b in boxes) if (b.isContainer) collect(b.childBoxes) else leaves.add(b)
        }
        collect(result.boxes)
        // P3：carriers 按盒叶（文档序）一次性求；marker 每叶同一 common 规则（ListMarkers.markerForLeaf）。
        val carriers = ListMarkers.firstCarrierSet(leaves.mapNotNull { it.el })
        val anonymousOrdinals = NormalFlowLayout.anonymousLeafOrdinals(leaves.mapNotNull { it.el })
        // E10 快筛：整章有没有 `visibility: hidden` 声明（无则每叶回空表，零额外遍历）。
        val anyVisibilityHidden = styleMap.any { it.value.visibilityHidden }
        for ((leafIndex, leaf) in leaves.withIndex()) {
            if (leaf.ranges.isEmpty() || leaf.table != null || leaf.replaceableHeight != 0) continue
            val el = leaf.el ?: continue
            val anonymousSource = anonymousOrdinals[el]?.let { ord ->
                NormalFlowLayout.resolveAnonymousRunSource(
                    el, ord, styleMap, classify, hidden, genOf, leaf.style.whiteSpace,
                )
            }
            val root = anonymousSource ?: el
            val text = NormalFlowLayout.leafText(
                el, styleMap, classify, hidden, genOf, anonymousSource = anonymousSource,
            )
            if (text.isEmpty()) continue
            val style = leaf.style
            val mono = style.monospace || el.tag == "pre"
            val tag = if (el.isText) el.parent?.tag ?: el.tag else el.tag
            val w = NormalFlowLayout.innerBreakWidth(style, leaf.contentWidth)
            // P3：xLeft = 表叶 contentLeft + 自身 border.left + padding.left（对齐平板 BoxPageRenderer xOff）.
            val xLeft = leaf.contentLeft + (style.border.left + style.padding.left).roundToInt()
            val marker = ListMarkers.markerForLeaf(el, carriers) { styleMap[it] }
            // 着色区间按叶一次算好（行循环内复用；无着色叶回空表零开销）。
            val runs = NormalFlowLayout.leafColorRuns(el, styleMap, classify, hidden, genOf, firstLetterOf = firstLetterOf, anonymousSource = anonymousSource)
            // 行内 face 段同样按叶一次算好（`<code>`/`<strong>` 等异 face 段；纯种叶回空表零开销）。
            val fontRuns = NormalFlowLayout.leafFontRuns(el, styleMap, classify, hidden, genOf, firstLetterOf = firstLetterOf, anonymousSource = anonymousSource)
            // P1-2: 行内基线位移同样按叶一次算好（纯基线叶回空表零开销）。
            val shifts = NormalFlowLayout.leafBaselineShifts(el, styleMap, classify, hidden, genOf, firstLetterOf = firstLetterOf, anonymousSource = anonymousSource)
            // P6-b: 叠排注音 runs 同样按叶一次算好（无注音叶回空表零开销；绘制侧按行过滤）。
            val rubyRuns = NormalFlowLayout.leafRubyRuns(el, styleMap, classify, hidden, genOf, firstLetterOf = firstLetterOf, anonymousSource = anonymousSource)
            // 下划线区间同样按叶一次算好（无下划线叶回空表零开销）。
            val decorationRuns = NormalFlowLayout.leafTextDecorationRuns(el, styleMap, classify, hidden, genOf, firstLetterOf = firstLetterOf, anonymousSource = anonymousSource)
            // 行内盒（背景/边框）同样按叶一次算好（无装饰叶回空表零开销）。
            val inlineBoxes = NormalFlowLayout.leafInlineBoxRuns(el, styleMap, classify, hidden, genOf, firstLetterOf = firstLetterOf, anonymousSource = anonymousSource)
            // E10 `visibility: hidden` 覆盖区间（无隐藏声明叶回空表零开销）。
            val visHidden = if (anyVisibilityHidden || style.visibilityHidden) {
                NormalFlowLayout.leafVisibilityHiddenRuns(el, styleMap, classify, hidden, genOf, firstLetterOf = firstLetterOf, anonymousSource = anonymousSource)
            } else {
                emptyList()
            }
            // 行内图槽位（U+FFFC）：与页面图几何同一份文档序（叶内行内 `<img>`）。
            // 只有真能贴图的槽位才把占位字形隐掉（见 [inlineImageHiddenRanges]）。
            val imgPositions = if (text.indexOf('\uFFFC') >= 0) inlineImagePositions(text) else IntArray(0)
            val inlineImgs = if (imgPositions.isNotEmpty()) inlineImageEls(root, classify, hidden) else emptyList()
            // 首行缩进只给叶首行（断行侧同值已减宽，绘制侧右移同值）。
            //
            // **有符号**（E8）：负值是悬挂缩进（CSS 2.1 §16.1）—— 首行**左移** `|indent|`，
            // 断行侧的首行可用宽相应加宽 `|indent|`（见 [orilumn.reader.engine.laying.ParagraphBreaker.breakLines]）。
            // 曾在此钳零 ⇒ 断行侧按加宽排、绘制侧按 0 落位 ⇒ 量画失配（文字压回缩进里）。
            //
            // **行内盒的「起始于叶首字符」左边内边距折在这里**（`inlineBoxLeadInsetPx`）：
            // 它与 text-indent 语义相同（首行起始位移 + 首行减宽），断行侧在
            // [orilumn.reader.engine.laying.breakLeafLines] 折了同一份，两处共用同一函数 ⇒ 量画同源。
            val indent = style.textIndentPx + inlineBoxLeadInsetPx(inlineBoxes)
            // P1-2: 不换行段绘制侧以无限宽整形（与 breakLeafLines 一致）。
            val nowrap = !orilumn.reader.engine.css.WhiteSpaceNormalize.wraps(style.whiteSpace)
            // P3-a: 行阴影（currentColor 按叶墨色解）＋着重号＋祖先 opacity。
            val shadow = style.textShadow?.let { sh ->
                val argb = sh.colorHex?.let(::cssHexToArgb) ?: style.colorHex?.let(::cssHexToArgb) ?: inkColor
                orilumn.reader.engine.css.TextShadow(sh.dx, sh.dy, sh.blur, "#%08x".format(argb))
            }
            val alpha = effectiveOpacity(root) { n ->
                if (anonymousSource != null && n === root) null else styleMap[n]
            }
            // E11：本叶内容（文本行）所受的 `overflow` 祖先裁剪（含叶自身裁剪盒；无声明即 null）。
            // 盒流后 `clipRect` 已由 `applyInheritedClips` 填好，叶内各行共用同一值。
            val contentClip = leaf.contentClip()
            // P4-c2: 行文本在章内的字符基址（盒流行 FlowedLine.charStart 章内全局，减首区间起点即叶 text[0] 位置）。
            val firstFl = result.lines.getOrNull(leaf.firstLineIndex)
            val charBase = if (firstFl != null && leaf.ranges.isNotEmpty()) firstFl.charStart - leaf.ranges.first().first else 0
            for ((i, r) in leaf.ranges.withIndex()) {
                val lineIdx = leaf.firstLineIndex + i
                val fl = result.lines.getOrNull(lineIdx) ?: continue
                if (r.first < 0 || r.last >= text.length) continue
                // P4-a2: 环绕前导行按收缩宽整形（与塑形同宽），x 右移悬浮偏移；
                // 余行原宽原位（命中反查经 lineWidthPx 自动同源）。
                val lead = leaf.floatLead
                val intruded = lead != null && i < lead.lines
                // E21 残留修复：`::first-letter{float:left}` 首字下沉 —— 首字占首行，**第 1 行起**
                // 收窄并右移一个下沉盒宽（与 [orilumn.reader.engine.laying.breakWrappedLines] 同式）。
                val cap = leaf.capFloat
                val capIntruded = cap != null && i in 1..cap.lines
                val lineW = when {
                    intruded -> lead!!.widthPx
                    capIntruded -> (w - cap!!.widthPx).coerceAtLeast(1)
                    else -> w
                }
                val lineX = xLeft + when {
                    intruded -> lead!!.xOffPx.roundToInt()
                    capIntruded -> cap!!.widthPx
                    else -> 0
                }
                out[lineIdx] = DrawLine(
                    text = text,
                    range = r,
                    // E12：`position: relative` 的绘制偏移（不改流几何：分页/占位不受影响）。
                    yTop = fl.yTop + leaf.relOffsetY,
                    yBottom = fl.yBottom + leaf.relOffsetY,
                    alignment = style.textAlign,
                    fontSizePx = style.fontSizePx,
                    lineHeightRatio = style.lineHeightRatio,
                    tag = tag,
                    families = style.fontFamilies,
                    weight = style.fontWeight,
                    italic = style.italic,
                    monospace = mono,
                    letterSpacingEm = letterSpacingEm,
                    cjkLatinSpacingEm = cjkLatinSpacingEm,
                    adjacentPunctTargetEm = if (adjacentPunctSingleWidth) 1.0f else 0f,
                    lineWidthPx = lineW,
                    xLeft = lineX + leaf.relOffsetX,
                    capFloat = leaf.capFloat,
                    // marker 与叶同生死（`visibility: hidden` 的 `<li>` 不画 bullet；占位照旧）。
                    listMarker = if (lineIdx == leaf.firstLineIndex && !style.visibilityHidden) marker else null,
                    inkColor = inkColor,
                    colorRuns = runs,
                    fontRuns = fontRuns,
                    // 逐行缩进表优先（多行嵌入批注的段首行按换算缩进，断行侧已按此减宽）；
                    // 无表时回退旧口径：只首行带叶缩进（+ 行内盒左内缩）。
                    firstLineIndentPx = if (leaf.lineIndents.isNotEmpty()) {
                        leaf.lineIndents.getOrElse(i) { 0f }
                    } else if (lineIdx == leaf.firstLineIndex) indent else 0f,
                    nowrap = nowrap,
                    // **下标必须是 `i`（叶内行序），不是 `lineIdx`（章内全局行序）**。
                    //
                    // `leaf.hyphenAtEnd` 与 `leaf.ranges` 同长同序 ⇒ 两者都从 0 起；
                    // 而 `lineIdx = leaf.firstLineIndex + i`，`firstLineIndex` 是
                    // **章内全局**首行号（`NormalFlowLayout` 里 `box.firstLineIndex = out.size`，
                    // `out` 是全章 `FlowedLine` 表）。用 `lineIdx` 去索引一张长度 = 叶行数的表
                    // ⇒ **只有首行号恰等于叶内行号的叶才对得上**，其余一律 `getOrElse` 落空 →
                    // `hyphenAtEnd` 恒 false ⇒ 断词行**永远画不出 `-`**。
                    // 实测（Rust 书 22 章、版心 1600）：正文拉丁词内断行 253 行，丢连字符 253 行（100%）。
                    // 单段小探针（`firstLineIndex` 从 0 起）恰好对上，故旧锁全绿也没暴露。
                    hyphenAtEnd = leaf.hyphenAtEnd.getOrElse(i) { false },
                    // 挤压比例：**下标口径与 `hyphenAtEnd` 完全同款**（叶内行序 `i`，不是章内
                    // 全局行序 `lineIdx`）—— 理由同上，换成 `lineIdx` 会让绝大多数叶取到 0。
                    squeezeRatio = leaf.squeezeRatios.getOrElse(i) { 0f },
                    baselineShifts = shifts,
                    textShadow = shadow,
                    emphasis = style.emphasisStyle,
                    emphasisUnder = style.emphasisUnder,
                    alpha = alpha,
                    charBase = charBase,
                    rubyRuns = rubyRuns,
                    decorationRuns = decorationRuns,
                    inlineBoxRuns = inlineBoxes,
                    deviceScale = deviceScale,
                    visibilityHiddenRuns = visHidden,
                    imgHidden = if (inlineImgs.isEmpty()) {
                        emptyList()
                    } else {
                        inlineImageHiddenRanges(
                            imgPositions, r, inlineImgs,
                            styleOf = { styleMap[it] }, leafStyle = style,
                            breakW = w,
                            imageLoader = imageLoader, chapterHref = chapterHref,
                            density = deviceScale,
                        )
                    },
                    clip = contentClip,
                    // 旁注布点按块序号判「本段 / 相邻段」（方案 §1.5）：一叶即一块，文档序 0 起。
                    blockId = leafIndex,
                    ignoreLeadingFullWidthSpace = ignoreLeadingFullWidthSpace,
                )
            }
        }
        return out
    }

    /**
     * 本页可视窗口内的 `<img>` 替换叶几何（章节绝对 Y，与 [DrawLine] 同一坐标系）。
     *
     * 与 Android `BoxPageRenderer.pageImages` 同口径（xLeft = contentLeft + 自身左 border/padding、
     * used 宽经标准替换尺寸、行高即盒高），供尚无自有图片管线的宿主（桌面）复用：文本行走 [build]
     * 的 DrawLine 窗口，图片从不行——这里把图几何交出去，阅读面异步解码贴图。
     */
    fun pageImages(
        result: BoxLayoutResult,
        firstLine: Int,
        lastLineExclusive: Int,
        imageLoader: ImageBoundsReader? = null,
        chapterHref: String = "",
        density: Float = 1f,
    ): List<PageImage> {
        if (firstLine < 0 || lastLineExclusive <= firstLine) return emptyList()
        val pageEnd = minOf(lastLineExclusive, result.lines.size)
        if (firstLine >= pageEnd) return emptyList()
        val leaves = ArrayList<LayoutBox>()
        fun collect(boxes: List<LayoutBox>) {
            for (b in boxes) if (b.isContainer) collect(b.childBoxes) else leaves.add(b)
        }
        collect(result.boxes)
        val out = ArrayList<PageImage>()
        for (leaf in leaves) {
            if (leaf.replaceableHeight <= 0 || leaf.table != null) continue
            // E10：隐藏的替换叶不落图（占位照旧）。
            if (leaf.style.visibilityHidden) continue
            val el = leaf.el
            if (el == null || el.tag != "img") continue
            val gearIndex = leaf.firstLineIndex
            if (gearIndex < firstLine || gearIndex >= pageEnd) continue
            val src = el.attrs["src"] ?: continue
            if (chapterHref.isBlank()) continue
            val line = result.lines.getOrNull(gearIndex) ?: continue
            val xOff = leaf.contentLeft + (leaf.style.border.left + leaf.style.padding.left).roundToInt()
            val breakW = NormalFlowLayout.innerBreakWidth(leaf.style, leaf.contentWidth)
            // P3：绘制与测量读**同一**高度预算（盒上的 replaceableFitH）——量画同值的唯一渠道。
            val usedW = NormalFlowLayout.replacedUsedSize(
                el, leaf.style, breakW, imageLoader, chapterHref, leaf.replaceableFitH, density,
            ).first.coerceAtLeast(1)
            out.add(
                PageImage(
                    src = src,
                    chapterHref = chapterHref,
                    // 横向落位（`text-align` / `margin: auto`）与平板同一份：[replacedImageInsetX]。
                    xLeft = xOff + replacedImageInsetX(leaf.style, leaf.contentWidth, usedW) + leaf.relOffsetX,
                    // E12：`position: relative` 的绘制偏移（同叶文本行）。
                    yTop = line.yTop + leaf.relOffsetY,
                    yBottom = line.yTop + leaf.relOffsetY + leaf.replaceableHeight.coerceAtLeast(1),
                    widthPx = usedW,
                    heightPx = leaf.replaceableHeight.coerceAtLeast(1),
                    // E11：`overflow` 祖先裁剪（同叶文本行；无声明即 null）。
                    clip = leaf.contentClip(),
                ),
            )
        }
        return out
    }

    /**
     * 本页可视窗口内的盒背景/边框几何（章节绝对 Y，与 [DrawLine] 同一坐标系）。
     *
     * [orilumn.reader.engine.laying.BoxDrawer.drawOnPage] 单源：跨页撕裂按页可视带裁剪，
     * 推挤到他页的块不再出现；hex 解析失败的直接丢弃（回主题底，不崩版式）。
     * P3-b: 背景图随同一 rect 携带（`chapterHref` 为解码基准；缺失即纯色旧路径）。
     */
    fun pageBackgrounds(
        result: BoxLayoutResult,
        firstLine: Int,
        lastLineExclusive: Int,
        chapterHref: String = "",
        density: Float = 1f,
    ): List<PageBackground> {
        if (firstLine < 0 || lastLineExclusive <= firstLine) return emptyList()
        val pageEnd = minOf(lastLineExclusive, result.lines.size)
        if (firstLine >= pageEnd) return emptyList()
        val bandTop = result.lines[firstLine].yTop
        val bandBottom = result.lines[pageEnd - 1].yBottom
        if (bandBottom <= bandTop) return emptyList()
        return BoxDrawer.drawOnPage(
            result.boxes, firstLine, pageEnd, bandTop, bandBottom, density,
        ).mapNotNull { r ->
            val argb = cssHexToArgb(r.colorHex) ?: return@mapNotNull null
            PageBackground(
                left = r.left,
                yTop = r.top,
                yBottom = r.bottom,
                right = r.right,
                argb = argb,
                border = r.kind == DrawKind.BORDER,
                radii = r.radii,
                alpha = r.alpha,
                shadow = r.shadow,
                strokeWidthPx = r.strokeWidthPx,
                bgSrc = r.bgImage?.url,
                bgChapterHref = chapterHref,
                bgRepeat = r.bgImage?.repeat ?: orilumn.reader.engine.css.BackgroundRepeat.REPEAT,
                bgPosition = r.bgImage?.position ?: orilumn.reader.engine.css.BackgroundPosition(),
                bgSize = r.bgImage?.size ?: orilumn.reader.engine.css.BackgroundSize(),
                bgPos = r.bgPos,
                bgClip = r.bgClip,
                pageFill = r.pageFill,
                // E11：`overflow` 祖先裁剪随指令带上（渲染层画布裁剪；null = 不裁）。
                clip = r.clip,
            )
        }
    }
}