package orilumn.reader.engine.skia

import orilumn.reader.engine.ImageBoundsReader
import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.WhiteSpaceNormalize
import orilumn.reader.engine.css.cssHexToArgb
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.laying.ClipRect
import orilumn.reader.engine.laying.NormalFlowLayout
import orilumn.reader.engine.laying.ParagraphShapeRef
import orilumn.reader.engine.laying.TableCellLayout
import orilumn.reader.engine.laying.TableRowLayout
import kotlin.math.roundToInt

/**
 * 表格行 → Skia 窗：把已塑形的单元格逐行展开成 [DrawLine]（文本）+ [PageBackground]
 * 边框矩形，随正文行窗一起交付双端绘制/点按。
 *
 * 背景：Compose 阅读面（shared-ui `ReaderPageCanvas`）只消费行窗 + 背景 + 插图，
 * 表行从不产出 [DrawLine]（替换叶），故此前表体零像素（仅 caption 块可见）。
 * 本展开让单元格文本走与正文完全同一的量画路径（`LineWindowDrawer` + `LineHitTest`），
 * 同 helper 双路一致；边框逐边绘制（只画有宽且 style 非 NONE 的边，色跟随书内 CSS
 * `border-color`，未声明回退 `currentColor`；遗留 Android `drawTableRow` 仍为固定 `#ff999999`）。
 *
 * - 断行几何不动：行宽/对齐/字号与塑形侧（`shapeGeometry` 的 cell 宽）同源，
 *   此处只投影、不重排；
 * - 字符流不动：`charBase` 按行首 + 单元格累计文本长换算，与分页 `rowChars` 同账；
 * - 无 shape 的格（桌面旧路径未塑形）/ `empty-cells: hide` 空格直接跳过（与遗留绘制同式）。
 */
object TableCellLines {

    /**
     * 单元格边框色的**未声明回退**（`BoxPageRenderer.tableBorderPaint` 同值）。
     * 书内 CSS 声明了 `border-color` 时一律以 CSS 为准（见 [emitCellBorders]）；此值仅用于
     * 书未声明颜色、而有宽度的边（遗留绘制同式）。
     */
    const val BORDER_ARGB: Int = 0xFF999999.toInt()

    /**
     * @param rowTop 行顶的章节绝对 Y（行 FlowedLine.yTop）。
     * @param rowHeight 行高（行 `replaceableHeight`；边框框高）。
     * @param rowCharBase 行文本[0]的章内 char（行 FlowedLine.charStart）。
     * @param styleOf 任一元素的计算样式（重路径喂整章表，轻路径喂懒级联）。
     * @param fallback 行/叶样式（格样式缺失时的字号/字族回退）。
     */
    fun expand(
        table: TableRowLayout,
        rowTop: Int,
        rowHeight: Int,
        rowCharBase: Int,
        styleOf: (MarkupElement) -> ComputedStyle?,
        fallback: ComputedStyle,
        letterSpacingEm: Float,
        inkColor: Int = 0xFF000000.toInt(),
        imageLoader: ImageBoundsReader? = null,
        chapterHref: String = "",
        /**
         * 混排字距（em，0 = 关）。
         *
         * **追加在形参表末尾**（不是紧跟 [letterSpacingEm]）：本方法的调用点里有按位置传参的
         * 旧写法（`..., letterSpacingEm, inkColor, imageLoader, href`），插在中间会把后面的
         * `Int` 实参静默重绑到 `Float` 形参上 —— 症状是「墨色变成一个浮点偏移」而非编译错误。
         */
        cjkLatinSpacingEm: Float = 0f,
        density: Float = 1f,
        /** 行首全角空格零宽（排版策略；与正文断行侧同一个值，见 `TypographicProfile`）。 */
        ignoreLeadingFullWidthSpace: Boolean = false,
        /** 相邻标点空白压缩开关（默认打开 ⇒ 左槽收右侧空隙 0.5em；关闭 ⇒ 不压缩）。 */
        adjacentPunctSingleWidth: Boolean = true,
    ): CellWindow {
        val lines = ArrayList<DrawLine>()
        val borders = ArrayList<PageBackground>()
        val images = ArrayList<PageImage>()
        var acc = 0
        for (cell in table.cells) {
            acc = emitCell(cell, rowTop, rowTop + rowHeight.coerceAtLeast(1), rowCharBase + acc, table.emptyCellsHide, styleOf, fallback, letterSpacingEm, inkColor, lines, borders, images, imageLoader, chapterHref, acc, cjkLatinSpacingEm, density, ignoreLeadingFullWidthSpace = ignoreLeadingFullWidthSpace, adjacentPunctSingleWidth = adjacentPunctSingleWidth)
        }
        return CellWindow(lines, borders, images)
    }

    /**
     * 多行表展开（含 `rowspan` 视觉跨度）：相邻同表行叶按文档序成组，
     * 跨行格的边框从首行顶直画到末行底（文本仍顶端对齐，只占首行带）。
     * 窗口外缺失的后续行按已有行钳制（保守单带回退）。
     */
    fun expandTable(
        frames: List<RowFrame>,
        styleOf: (MarkupElement) -> ComputedStyle?,
        letterSpacingEm: Float,
        inkColor: Int = 0xFF000000.toInt(),
        imageLoader: ImageBoundsReader? = null,
        chapterHref: String = "",
        /** 混排字距（em）；同样**追加在末尾**，理由见 [expand]。 */
        cjkLatinSpacingEm: Float = 0f,
        density: Float = 1f,
        /** 行首全角空格零宽（排版策略；与正文断行侧同一个值，见 `TypographicProfile`）。 */
        ignoreLeadingFullWidthSpace: Boolean = false,
        /** 相邻标点空白压缩开关（默认打开 ⇒ 左槽收右侧空隙 0.5em；关闭 ⇒ 不压缩）。 */
        adjacentPunctSingleWidth: Boolean = true,
    ): TableWindow {
        val byLine = HashMap<Int, List<DrawLine>>()
        val borders = ArrayList<PageBackground>()
        val imagesByLine = HashMap<Int, List<PageImage>>()
        var i = 0
        while (i < frames.size) {
            var j = i
            // 同表成组（tableEl 恒等；null 各自成组，跨表不串跨度）。
            while (j + 1 < frames.size && frames[j + 1].tableEl != null && frames[j + 1].tableEl === frames[i].tableEl) j++
            for (k in i..j) {
                val f = frames[k]
                val lines = ArrayList<DrawLine>()
                val frameImages = ArrayList<PageImage>()
                var acc = 0
                for (cell in f.table.cells) {
                    val spanLast = (k + cell.rowSpan.coerceAtLeast(1) - 1).coerceAtMost(j)
                    // E12：跨行格底取**所跨末行**自己的偏移（`tr{position:relative}` 时不串行）。
                    val spanBottom = frames[spanLast].rowTop + frames[spanLast].offY +
                        frames[spanLast].rowHeight.coerceAtLeast(1)
                    acc = emitCell(cell, f.rowTop + f.offY, spanBottom, f.rowCharBase + acc, f.table.emptyCellsHide, styleOf, f.fallbackStyle, letterSpacingEm, inkColor, lines, borders, frameImages, imageLoader, chapterHref, acc, cjkLatinSpacingEm, density, f.clip, f.offX, ignoreLeadingFullWidthSpace, adjacentPunctSingleWidth)
                }
                if (lines.isNotEmpty()) byLine[f.lineIdx] = lines
                if (frameImages.isNotEmpty()) imagesByLine[f.lineIdx] = frameImages
            }
            i = j + 1
        }
        return TableWindow(byLine, borders, imagesByLine)
    }

    /** 一表行的展开输入（调用方按文档序供给；`tableEl` 为所属 `<table>`，分组防跨表）。 */
    data class RowFrame(
        val table: TableRowLayout,
        val lineIdx: Int,
        val rowTop: Int,
        val rowHeight: Int,
        val rowCharBase: Int,
        val fallbackStyle: ComputedStyle,
        val tableEl: MarkupElement?,
        /**
         * E11：本行内容所受的 `overflow` 祖先裁剪（行叶内容裁剪：含 `<table>` 与更外层裁剪盒），
         * 与 [rowTop] 同一坐标系。格内文本行/格图/格边框一并带上（渲染层画布裁剪）。
         */
        val clip: ClipRect? = null,
        /**
         * E12：本行（`<table>`/`<tr>` 链上）的**累积相对定位偏移** X（`position: relative` 只落墨、
         * 不改排版，故行的流位置 [rowTop] 不动，横向坐标在此处平移）。
         */
        val offX: Int = 0,
        /** E12：同上，Y 向偏移（调用方加在 [rowTop] 上）。 */
        val offY: Int = 0,
    )

    /** 多行展开结果：行下标 → 单元格文本行；行下标 → 单元格图片；边框矩形（均章节绝对 Y）。 */
    data class TableWindow(
        val lines: Map<Int, List<DrawLine>>,
        val borders: List<PageBackground>,
        val images: Map<Int, List<PageImage>> = emptyMap(),
    )

    /** 所属 `<table>`（逐级上找；无即 null，调用方分组用）。 */
    fun tableAncestorOf(el: MarkupElement?): MarkupElement? {
        var n = el?.parent
        while (n != null && n.tag != "table") n = n.parent
        return n
    }

    /**
     * 单格发射：**逐块**（Q15，格内 `<p>`/`<div>`…各自成块、纵向堆叠）把各块文本行推进 [lines]，
     * 边框 `[rowTop, spanBottom)` 进 [borders]；返回推进后的累计字符偏移（供下一格 `charBase`）。
     *
     * 几何口径：
     * - 格自身的 border+padding 走 [insetTop] / [xCell] / [cellContentW]（行高预算侧对称，见
     *   `NormalFlowLayout.buildTableRows`）；
     * - 块再叠自己的 [orilumn.reader.engine.laying.TableCellBlock.top]（块间静态间隙＋折叠外边距，
     *   排版与塑形两侧由 `stackTableCellBlocks` 算出同值）与
     *   [orilumn.reader.engine.laying.TableCellBlock.edgeH]（逐层容器内缩）；
     * - 字号/字族/tag 逐块取 [orilumn.reader.engine.laying.TableCellBlock.style] 与块元素 tag ——
     *   **不能**沿用格的：`<td><p style="font-size:2em">` 的行必须按 `p` 的 2em 画。
     *
     * `charBase` 逐块推进（块内偏移 = 之前各块已发射的塑形文本长度），故点按/选区在格内
     * 多块时仍落在正确的章内字符上。
     *
     * `vertical-align: middle/bottom` 在行带内整体下移（跨行格 `spanBottom` 已是所跨末行底）。
     */
    private fun emitCell(
        cell: TableCellLayout,
        rowTop: Int,
        spanBottom: Int,
        cellBase: Int,
        hideEmpty: Boolean,
        styleOf: (MarkupElement) -> ComputedStyle?,
        fallback: ComputedStyle,
        letterSpacingEm: Float,
        inkColor: Int,
        lines: MutableList<DrawLine>,
        borders: MutableList<PageBackground>,
        images: MutableList<PageImage>,
        imageLoader: ImageBoundsReader?,
        chapterHref: String,
        acc: Int,
        /** 混排字距（em，0 = 关）：逐块写进 [DrawLine]，断行侧已按同值预留版心。 */
        cjkLatinSpacingEm: Float,
        density: Float = 1f,
        /** E11：本格的 `overflow` 祖先裁剪（[RowFrame.clip]）；null = 不裁。 */
        clip: ClipRect? = null,
        /** E12：本行的累积相对定位偏移 X（[RowFrame.offX]；横向几何在此平移）。 */
        offX: Int = 0,
        /** 行首全角空格零宽（排版策略；与正文断行侧同一个值，见 `TypographicProfile`）。 */
        ignoreLeadingFullWidthSpace: Boolean = false,
        /** 相邻标点空白压缩开关（默认打开 ⇒ 左槽收右侧空隙 0.5em；关闭 ⇒ 不压缩）。 */
        adjacentPunctSingleWidth: Boolean = true,
    ): Int {
        val blocks = cell.blocks
        if (blocks.isEmpty()) return acc
        if (hideEmpty && cell.textLength == 0) return acc
        val cs = styleOf(cell.el) ?: fallback
        val lineStart = lines.size
        val imgStart = images.size
        // 单元格内容框相对行带顶/左的内缩 = 边框 + 内边距（与行高预算 padding.vertical +
        // border.vertical 对称；缺此则文本贴顶、内边距全堆在行带底部）。
        val insetTop = (cs.border.top + cs.padding.top).roundToInt()
        val xCell = cell.x + (cs.border.left + cs.padding.left).roundToInt() + offX
        val cellContentW = (cell.width - (cs.border.horizontal + cs.padding.horizontal).roundToInt()).coerceAtLeast(1)
        var charAcc = 0
        for (b in blocks) {
            val shape = b.shape ?: continue
            val bs = b.style
            val blockTag = b.el.tag
            val baseSize = shape.shapeFontSizePx.takeIf { it > 0f } ?: bs.fontSizePx
            val xLeft = xCell + b.edgeH
            val lineW = (cellContentW - b.edgeH).coerceAtLeast(1)
            val nowrap = !WhiteSpaceNormalize.wraps(bs.whiteSpace)
            val yBlock = rowTop + insetTop + b.top
            // 独图块（块级 img 的 replaceable 形，如 `img{display:block}` 书的 td>img）：无文本行，
            // 不进下面的占位配对（shape 文本为空），直接按 used 落图（与正文独图叶同口径；
            // x 独占即块左，y 取块顶；高度塑形侧 replaceableBottom 已进预算，两侧同值）。
            // 必须在空文本跳过之前 —— replaceable 形恒无 shape 文本。
            if (shape.isReplaceable && b.el.tag == "img") {
                // 槽位照占（块 textLength 恒 1，与行级 rowChars / 轻路径计槽同账），再看能不能落图。
                charAcc += b.textLength
                val src = b.el.attrs["src"]
                if (imageLoader == null || chapterHref.isBlank() || src == null) continue
                val imgStyle = styleOf(b.el) ?: bs
                // E10：隐藏的独图块不落图（槽位照占）。
                if (imgStyle.visibilityHidden) continue
                val used = NormalFlowLayout.replacedUsedSize(b.el, imgStyle, lineW, imageLoader, chapterHref, density = density)
                val w = used.first.coerceAtLeast(1)
                val h = used.second.coerceAtLeast(1)
                images.add(
                    PageImage(
                        src = src,
                        chapterHref = chapterHref,
                        xLeft = xLeft,
                        yTop = yBlock,
                        yBottom = yBlock + h,
                        widthPx = w,
                        heightPx = h,
                        clip = clip,
                    ),
                )
                continue
            }
            val text = shape.shapeText
            if (text.isEmpty()) continue
            val hidden = emitCellImages(b, text, shape, bs, styleOf, yBlock, xLeft, lineW, imageLoader, chapterHref, images, density, clip)
            for (k in 0 until shape.shapeLineCount) {
                val s = shape.shapeLineStart(k)
                val e = shape.shapeLineEnd(k)
                if (s < 0 || e <= s || e > text.length) continue
                lines.add(
                    DrawLine(
                        text = text,
                        deviceScale = density,
                        range = s until e,
                        yTop = yBlock + shape.shapeLineTop(k),
                        yBottom = yBlock + shape.shapeLineBottom(k),
                        alignment = shape.shapeAlignment,
                        fontSizePx = baseSize,
                        lineHeightRatio = bs.lineHeightRatio,
                        tag = blockTag,
                        families = bs.fontFamilies,
                        weight = bs.fontWeight,
                        italic = bs.italic,
                        monospace = bs.monospace || blockTag == "pre",
                        letterSpacingEm = letterSpacingEm,
                        cjkLatinSpacingEm = cjkLatinSpacingEm,
                        lineWidthPx = lineW,
                        xLeft = xLeft,
                        listMarker = null,
                        inkColor = inkColor,
                        colorRuns = shape.shapeColorRuns,
                        fontRuns = shape.shapeFontRuns,
                        // 行内盒（背景/边框/内边距）随形透传（与正文两路径同源 shape.inlineBoxRuns；
                        // 漏传取默认空表 ⇒ 表内行内装饰不画）。
                        inlineBoxRuns = shape.inlineBoxRuns,
                        // 首行缩进：断行侧已按 `bs.textIndentPx` 预留（`shapeGeometry` 单源），
                        // 绘制侧必须同一值，否则「缩进占了位置却没画」= 首行白白短一截
                        // （真书单元格里书自己写的 `text-indent` 即此例）。
                        // 逐行缩进表优先（多行嵌入批注的段首行按换算缩进）；无表回退旧首行口径。
                        firstLineIndentPx = if (shape.shapeHasLineIndents()) shape.shapeLineIndent(k)
                            else if (k == 0) bs.textIndentPx else 0f,
                        nowrap = nowrap,
                        baselineShifts = shape.shapeBaselineShifts,
                        textShadow = shape.shapeTextShadow,
                        emphasis = shape.shapeEmphasis,
                        emphasisUnder = shape.shapeEmphasisUnder,
                        alpha = shape.shapeAlpha,
                        charBase = cellBase + charAcc,
                        // **Q20**：断词收尾随行读 **shape**（格内块两路都由 `fillTableRowCells`
                        // 塑形，形状即单源；轻路径不回填 `TableCellBlock.hyphenAtEnd`，读块会漏）。
                        // 漏传取默认 `false` ⇒ `LineAligner.hyphenW == 0` ⇒ 落墨整块跳过。
                        hyphenAtEnd = shape.shapeLineHyphenAtEnd(k),
                        // 挤压比例随行读 **shape**（同 Q20 理由：轻路径不回填
                        // `TableCellBlock.squeezeRatios`，读块会漏）。漏传取默认 0 ⇒
                        // `LineAligner` 一点不挤 ⇒ 画比量宽 ⇒ 右溢被裁。
                        squeezeRatio = shape.shapeLineSqueezeRatio(k),
                        rubyRuns = shape.shapeRubyRuns,
                        decorationRuns = shape.shapeDecorationRuns,
                        imgHidden = hidden[k] ?: emptyList(),
                        // E10：`visibility: hidden` 覆盖区间随形透传（格内块与正文同源）。
                        visibilityHiddenRuns = shape.visibilityHiddenRuns,
                        // E11：格内容的 `overflow` 祖先裁剪（同格各块同值）。
                        clip = clip,
                        // 行首全角空格零宽：与断行侧（shapeGeometry）同一个排版策略。
                        ignoreLeadingFullWidthSpace = ignoreLeadingFullWidthSpace,
                        adjacentPunctTargetEm = if (adjacentPunctSingleWidth) 1.0f else 0f,
                    ),
                )
            }
            charAcc += text.length
        }
        emitCellBorders(cell, rowTop, spanBottom, cs, borders, clip, offX)
        // 单元格垂直对齐（`vertical-align: middle/bottom`；默认顶端）：内容整体在
        // [行顶+内缩, spanBottom) 内下移；跨行格 spanBottom 已是所跨末行底。
        val align = cs.verticalAlign
        if ((align == orilumn.reader.engine.css.VerticalAlign.MIDDLE || align == orilumn.reader.engine.css.VerticalAlign.BOTTOM) && spanBottom > rowTop + insetTop) {
            var contentBottom = rowTop + insetTop
            for (i in lineStart until lines.size) contentBottom = maxOf(contentBottom, lines[i].yBottom)
            for (i in imgStart until images.size) contentBottom = maxOf(contentBottom, images[i].yBottom)
            val avail = spanBottom - (rowTop + insetTop)
            val off = if (align == orilumn.reader.engine.css.VerticalAlign.MIDDLE) {
                (avail - (contentBottom - (rowTop + insetTop))) / 2
            } else {
                avail - (contentBottom - (rowTop + insetTop))
            }
            if (off > 0) {
                for (i in lineStart until lines.size) {
                    lines[i] = lines[i].shiftedBy(off)
                }
                for (i in imgStart until images.size) {
                    images[i] = images[i].shiftedBy(off)
                }
            }
        }
        // 与修复前同口径：推进量按**实际塑形并发射**的字符数（格内块被塑形器跳过时不为它虚记）。
        return acc + charAcc
    }

    /**
     * **块内**图片进 [PageImage]（表格图缺口的补齐）：shape 文本内 U+FFFC 占位按文档序
     * 配对 [orilumn.reader.engine.laying.TableCellBlock.imageRoot] 范围内的 `img`（Q15：逐块配对，
     * 故 `<td><p><img></p></td>` 的占位仍能找到图；配整格子树会在格内多块时按错图）。
     * x 取块内容左，y/h 取占位所在行，
     * 宽高经 [NormalFlowLayout.replacedUsedSize] 与正文图同口径。无 loader/href 时不产出。
     */
    private fun emitCellImages(
        block: orilumn.reader.engine.laying.TableCellBlock,
        text: String,
        shape: ParagraphShapeRef,
        cs: ComputedStyle,
        styleOf: (MarkupElement) -> ComputedStyle?,
        yBlock: Int,
        xLeft: Int,
        lineW: Int,
        imageLoader: ImageBoundsReader?,
        chapterHref: String,
        images: MutableList<PageImage>,
        density: Float = 1f,
        /** E11：格内容的 `overflow` 祖先裁剪（[PageImage.clip]）。 */
        clip: ClipRect? = null,
    ): Map<Int, List<IntRange>> {
        val hidden = HashMap<Int, MutableList<IntRange>>()
        if (imageLoader == null || chapterHref.isBlank() || cs.visibilityHidden) return hidden
        val imgEls = ArrayList<MarkupElement>()
        fun walk(n: MarkupElement) {
            for (c in n.children) {
                if (c.tag == "img") imgEls.add(c)
                walk(c)
            }
        }
        val root = block.imageRoot
        walk(root)
        if (imgEls.isEmpty()) return hidden
        var imgIdx = 0
        for (k in 0 until shape.shapeLineCount) {
            val s = shape.shapeLineStart(k)
            val e = shape.shapeLineEnd(k)
            if (s < 0 || e <= s || e > text.length) continue
            for (j in s until e) {
                if (imgIdx >= imgEls.size) return hidden
                if (text[j] != '￼') continue
                val imgEl = imgEls[imgIdx++]
                val src = imgEl.attrs["src"] ?: continue
                val imgStyle = styleOf(imgEl) ?: cs
                // E10：`visibility: hidden` 的替换叶不落图（占位字符由 `visibilityHiddenRuns` 一并隐去）。
                if (imgStyle.visibilityHidden) continue
                val used = NormalFlowLayout.replacedUsedSize(
                    imgEl, imgStyle, lineW, imageLoader, chapterHref, density = density,
                )
                val w = used.first.coerceAtLeast(1)
                val h = used.second.coerceAtLeast(1)
                // x 按占位行内比例推进（独占图 fraction=0 即块左；与叶级近似同级）。
                // y/h 取占位所在行。
                val x = xLeft + ((j - s).toFloat() / (e - s).coerceAtLeast(1) * lineW).roundToInt()
                val yTop = yBlock + shape.shapeLineTop(k)
                images.add(
                    PageImage(
                        src = src,
                        chapterHref = chapterHref,
                        xLeft = x,
                        yTop = yTop,
                        yBottom = yTop + h,
                        widthPx = w,
                        heightPx = h,
                        clip = clip,
                    ),
                )
                hidden.getOrPut(k) { ArrayList() }.add(j..j)
            }
        }
        return hidden
    }

    /**
     * 单元格逐边框（与 [BoxDrawer.emitEdge] 同口径）：只画有宽且 style 非 NONE 的边，
     * 每边一条细填充带（色取该边声明色，无则 currentColor，再无则中性灰）。
     * 旧整框矩形会把只声明 `border-top` 的格画成四面（Rust 简介表 regression）。
     */
    private fun emitCellBorders(
        cell: TableCellLayout,
        rowTop: Int,
        spanBottom: Int,
        cs: ComputedStyle,
        borders: MutableList<PageBackground>,
        /** E11：格边框同样受 `overflow` 祖先裁剪（渲染层画布裁剪）。 */
        clip: ClipRect? = null,
        /** E12：本行的累积相对定位偏移 X（[RowFrame.offX]；格边框横向几何在此平移）。 */
        offX: Int = 0,
    ) {
        val bw = cs.border
        // E10：`visibility: hidden` 的格不画边框（底色同理由 shape 的 `visibilityHiddenRuns` 覆盖文本）。
        if (cs.visibilityHidden) return
        val bc = cs.borderColors
        val bs = cs.borderStyles
        val cur = cs.colorHex
        fun argbOf(c: String?): Int = c?.let { cssHexToArgb(it) }
            ?: cur?.let { cssHexToArgb(it) } ?: BORDER_ARGB
        // 缺 style 声明按 SOLID（与 BoxDrawer.emitEdge 同口径）。
        fun solid(s: orilumn.reader.engine.css.BorderStyle?) =
            (s ?: orilumn.reader.engine.css.BorderStyle.SOLID) != orilumn.reader.engine.css.BorderStyle.NONE
        val l = cell.x + offX
        val r = cell.x + cell.width.coerceAtLeast(1) + offX
        val b = spanBottom.coerceAtLeast(rowTop + 1)
        val tw = bw.top.roundToInt()
        if (tw > 0 && solid(bs?.top)) {
            borders.add(PageBackground(left = l, yTop = rowTop, yBottom = rowTop + tw, right = r, argb = argbOf(bc?.top), border = true, clip = clip))
        }
        val bw2 = bw.bottom.roundToInt()
        if (bw2 > 0 && solid(bs?.bottom)) {
            borders.add(PageBackground(left = l, yTop = b - bw2, yBottom = b, right = r, argb = argbOf(bc?.bottom), border = true, clip = clip))
        }
        val lw = bw.left.roundToInt()
        if (lw > 0 && solid(bs?.left)) {
            borders.add(PageBackground(left = l, yTop = rowTop, yBottom = b, right = l + lw, argb = argbOf(bc?.left), border = true, clip = clip))
        }
        val rw = bw.right.roundToInt()
        if (rw > 0 && solid(bs?.right)) {
            borders.add(PageBackground(left = r - rw, yTop = rowTop, yBottom = b, right = r, argb = argbOf(bc?.right), border = true, clip = clip))
        }
    }

    /** 一行的展开结果：单元格文本行 + 单元格边框矩形 + 单元格图片（均章节绝对 Y）。 */
    data class CellWindow(
        val lines: List<DrawLine>,
        val borders: List<PageBackground>,
        val images: List<PageImage> = emptyList(),
    )
}
