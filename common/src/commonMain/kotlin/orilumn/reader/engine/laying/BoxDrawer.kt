package orilumn.reader.engine.laying

import orilumn.reader.engine.css.BorderStyle
import kotlin.math.roundToInt

/**
 * Resolves a [LayoutBox] tree into an ordered list of [DrawRect]s for painting (pure geometry).
 *
 * This is the drawing **model**, independent of any canvas: given the border-box geometry of every
 * box (filled during the flow pass in [NormalFlowLayout]), it emits the background fills and the
 * four border-edge bands that a renderer would stroke. Living far from Android keeps it JVM-testable;
 * a future renderer only needs to clip to the page's line region and paint these rects in order.
 *
 * Emission order is parent-before-child so backgrounds of ancestor boxes always sit beneath their
 * descendants' content/borders.
 *
 * [drawOnPage] additionally gates each box by its line-range intersection with the target page and
 * clips every rect to the page's visible line band — so pushed/torn blocks never leak a background
 * strip across page boundaries.
 */
object BoxDrawer {

    /**
     * Produces the draw rects for [boxes] in paint order (ancestors first).
     * Unfiltered: every box in the tree contributes a rect if it carries a background or border.
     *
     * @param boxes the top-level boxes (e.g. the root container) from a [BoxLayoutResult].
     * @return the resolved paint rects; empty when nothing carries a background or border.
     */
    fun draw(boxes: List<LayoutBox>): List<DrawRect> =
        drawOnPage(boxes, pageStartLine = 0, pageEndLine = Int.MAX_VALUE, bandTop = Int.MIN_VALUE, bandBottom = Int.MAX_VALUE)

    /**
     * Produces the draw rects for [boxes] whose line ranges intersect the target page
     * `[pageStartLine, pageEndLine)`, clipped to the page's visible vertical band
     * `[bandTop, bandBottom]`.
     *
     * This is the single source of page-aware background/border painting: a box whose
     * [LayoutBox.firstLineIndex] is entirely outside the page is skipped (a block pushed to the
     * next page or belonging to a previous page). Clipping is per-box, not one-size:
     * a box that *starts/ends inside* the page keeps its full border-box (padding included,
     * margin never painted) even past the line band — otherwise a chapter-ending block would
     * lose its bottom padding despite empty page space below; only torn continuations
     * (starting before / ending after the page) are cut at the band so they never leak strips
     * across page boundaries.
     *
     * @param pageStartLine first line index of the page (inclusive).
     * @param pageEndLine exclusive last line index of the page.
     * @param bandTop the first line's top (layout y) — the page's visual top edge.
     * @param bandBottom the last line's bottom (layout y) — the page's visual bottom edge.
     *
     * 根元素（`body`）的背景按 CSS 2.1 §14.2 传播到整页画布，但**只传播背景图**：
     * 页面底色永远由阅读器自己的阅读主题决定（`profile.bgColor`），书里 `body` 的
     * `background-color` 一律不画 —— 否则透明底的书页插图会把书写的灰底透出来，
     * 压过读者的阅读主题。其他元素的背景色/图照旧，只动 `body` 自身。
     */
    fun drawOnPage(
        boxes: List<LayoutBox>,
        pageStartLine: Int,
        pageEndLine: Int,
        bandTop: Int,
        bandBottom: Int,
        deviceScale: Float = 1f,
    ): List<DrawRect> {
        if (bandBottom <= bandTop) return emptyList()
        val out = ArrayList<DrawRect>()
        for (box in boxes) {
            val isBody = box.el?.tag == "body"
            // CSS 2.1 §14.2：根元素（这里树根恒为 `body`）的背景图被传播到画布，
            // 不再按它自己的内容盒绘制。判定就放在绘制模型这一处，渲染层无感。
            emit(
                box, out, pageStartLine, pageEndLine, bandTop, bandBottom,
                deviceScale = deviceScale, isRoot = isBody,
                // 页面底色归阅读主题：body 自己的 background-color 不画（不降级成普通盒底，
                // 否则仍会盖住阅读器背景）。背景图照画。
                dropOwnColor = isBody,
            )
        }
        return out
    }

    private fun emit(
        box: LayoutBox,
        out: MutableList<DrawRect>,
        pageStartLine: Int,
        pageEndLine: Int,
        bandTop: Int,
        bandBottom: Int,
        parentAlpha: Float = 1f,
        deviceScale: Float = 1f,
        isRoot: Boolean = false,
        dropOwnColor: Boolean = false,
    ) {
        // Skip boxes whose lines don't intersect the target page — the block belongs entirely
        // to a different page (pushed via break-inside:avoid, or ended on a previous page).
        // 零行盒（[k,k)，如 clearfix/空盒——不产行但有 border-box）没有行可求交，按端点 k
        // 归属：k 落在 (pageStart, pageEnd] 才属本页（恰在两页交界的 k 归前一页，与其视觉上
        // 位于前页最后一行之后一致），否则非空盒的行相交判据会把它整块丢掉。
        if (box.firstLineIndex >= 0) {
            val emptyRange = box.lastLineExclusive <= box.firstLineIndex
            val offPage = if (emptyRange) {
                box.firstLineIndex <= pageStartLine || box.firstLineIndex > pageEndLine
            } else {
                box.lastLineExclusive <= pageStartLine || box.firstLineIndex >= pageEndLine
            }
            if (offPage) return
        }

        // 渲染层：页带裁剪只约束撕裂块。在本页内开始/结束的箱子，其 border-box（含 padding，
        // 不含 margin）归属本页可见区，不得一刀切——否则章末块底 padding 明明有页空间却被裁掉。
        // 撕裂延续（起于页前/止于页后）仍按页带裁剪，不向邻页漏底。
        val top = if (box.firstLineIndex >= pageStartLine) minOf(bandTop, box.contentTop) else bandTop
        val bottom =
            if (box.lastLineExclusive in (pageStartLine + 1)..pageEndLine) maxOf(bandBottom, box.contentBottom)
            else bandBottom

        // P3-a: 祖先链 opacity 连乘（本盒叠乘后传给后代；1 即旧路径）。
        val alpha = (parentAlpha * box.style.opacity.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        // E11：`overflow` 祖先裁剪 —— 只把矩形**随指令带上**交给渲染层裁（不做几何求交，见
        // `DrawRect.clip`）。无声明即 null，全链零像素回归。
        val clip = box.clipRect
        // E10：`visibility: hidden` 的盒**不画自身底色/边框**，但子树照走（后代可 `visibility: visible`
        // 翻回显形）；盒占位不受影响（layout 与绘制分离，`display:none` 才是去盒）。
        if (!box.style.visibilityHidden) {
            emitBackground(box, out, top, bottom, alpha, clip, canvasFill = isRoot, dropOwnColor = dropOwnColor)
            emitBorders(box, out, top, bottom, alpha, clip, deviceScale)
        }
        for (child in box.childBoxes) {
            emit(child, out, pageStartLine, pageEndLine, bandTop, bandBottom, alpha, deviceScale)
        }
    }

    /**
     * E12：页带随相对定位偏移平移。`Int.MIN_VALUE` / `Int.MAX_VALUE` 是「不裁」哨兵
     * （[draw] 用它们表示整章无页带），**不得参与加减** —— `Int.MAX_VALUE + dy` 会溢出成负号，
     * 于是整章绘制（非分页路径）上任何相对定位盒的底色/边框都被静默丢掉。
     */
    private fun shiftBand(v: Int, dy: Int): Int =
        if (dy == 0 || v == Int.MIN_VALUE || v == Int.MAX_VALUE) v else v + dy

    private fun emitBackground(
        box: LayoutBox,
        out: MutableList<DrawRect>,
        top: Int,
        bottom: Int,
        alpha: Float,
        clip: ClipRect?,
        canvasFill: Boolean = false,
        /** 根元素 `body`：只把背景图铺到整页，`background-color` 让位给阅读主题。 */
        dropOwnColor: Boolean = false,
    ) {
        val color = if (dropOwnColor) null else box.style.backgroundColorHex
        val shadow = box.style.boxShadow
        // P3-b: 背景图（url 为空即无图；随盒几何走同一 DrawRect，绘制层按 repeat/position/size 平铺）。
        val bgImage = box.style.backgroundImageUrl?.takeIf { it.isNotBlank() }?.let {
            BackgroundImage(it, box.style.backgroundRepeat, box.style.backgroundPosition, box.style.backgroundSize)
        }
        if (color == null && shadow == null && bgImage == null) return
        // CSS 2.1 §14.2：根元素（body）的背景传播到画布 —— 由渲染层铺满整页内容区
        // （[DrawRect.pageFill]），不按 body 那点内容高。`draw()` 的整章哨兵无从谈「整页」。
        val fillsCanvas = canvasFill && top != Int.MIN_VALUE && bottom != Int.MAX_VALUE && bottom > top
        if (box.contentWidth <= 0 || box.contentBottom <= box.contentTop) return
        val w = box.contentWidth
        val h = box.contentBottom - box.contentTop
        val radii = box.style.borderRadius.resolved(w, h, box.style.borderRadiusPct)
        val resolvedShadow = shadow?.copy(
            colorHex = shadow.colorHex ?: box.style.colorHex ?: FALLBACK_INK_HEX,
        )
        // CSS Backgrounds 3 §2.7/§2.8：定位区（origin）与绘制区（clip）各自解成像素矩形。
        // 底色与背景图都裁在绘制区；`background-position`/`background-size` 的基准是定位区。
        // 默认（origin=padding-box / clip=border-box）时绘制区就是本 rect ⇒ 只有非默认
        // clip 才解矩形，没有背景图的盒完全不解，热路径不增分配。
        val bgPos = if (bgImage != null) bgArea(box, box.style.backgroundOrigin, radii) else null
        val bgClip = if (box.style.backgroundClip == orilumn.reader.engine.css.BackgroundBox.BORDER) {
            null
        } else {
            bgArea(box, box.style.backgroundClip, radii)
        }
        // E12：`position: relative` 的绘制偏移 —— 盒几何与页带同平移，等价「先偏移再裁」。
        val dx = box.relOffsetX
        val dy = box.relOffsetY
        pushRect(
            out, DrawKind.BACKGROUND, box.contentTop + dy, box.contentLeft + dx, box.contentBottom + dy, box.contentLeft + w + dx,
            color ?: TRANSPARENT_HEX, shiftBand(top, dy), shiftBand(bottom, dy), radii, alpha, resolvedShadow, bgImage = bgImage,
            bgPos = bgPos?.shifted(dx, dy), bgClip = bgClip?.shifted(dx, dy), clip = clip, pageFill = fillsCanvas,
        )
    }

    /**
     * CSS Backgrounds 3 §2.7/§2.8：把 `background-origin` / `background-clip` 的关键字解成
     * 本盒的绝对像素矩形（border / padding / content 三选一）。
     *
     * 内层盒的圆角按「外层圆角 − 相邻两边内缩量」钳到 0（规范 §5.2 的内外圆角关系），
     * 只做圆形近似（椭圆圆角已按 `min(w,h)` 折成圆）。
     */
    private fun bgArea(
        box: LayoutBox,
        which: orilumn.reader.engine.css.BackgroundBox,
        outerRadii: orilumn.reader.engine.css.CornerRadius,
    ): BgArea {
        val st = box.style
        val b = st.border
        val p = st.padding
        var l = box.contentLeft
        var t = box.contentTop
        var r = box.contentLeft + box.contentWidth
        var bt = box.contentBottom
        // 每边的内缩量（px，边框/内边距都按四舍五入落到整像素，与盒几何同口径）。
        var inTop = 0f
        var inRight = 0f
        var inBottom = 0f
        var inLeft = 0f
        if (which != orilumn.reader.engine.css.BackgroundBox.BORDER) {
            val bt2 = b.top.roundToInt()
            val br2 = b.right.roundToInt()
            val bb2 = b.bottom.roundToInt()
            val bl2 = b.left.roundToInt()
            l += bl2; t += bt2; r -= br2; bt -= bb2
            inTop = bt2.toFloat(); inRight = br2.toFloat(); inBottom = bb2.toFloat(); inLeft = bl2.toFloat()
        }
        if (which == orilumn.reader.engine.css.BackgroundBox.CONTENT) {
            val pt = p.top.roundToInt()
            val pr = p.right.roundToInt()
            val pb = p.bottom.roundToInt()
            val pl = p.left.roundToInt()
            l += pl; t += pt; r -= pr; bt -= pb
            inTop += pt; inRight += pr; inBottom += pb; inLeft += pl
        }
        if (r < l) r = l
        if (bt < t) bt = t
        val rad = if (inTop == 0f && inRight == 0f && inBottom == 0f && inLeft == 0f) outerRadii else
            orilumn.reader.engine.css.CornerRadius(
                topLeft = (outerRadii.topLeft - maxOf(inTop, inLeft)).coerceAtLeast(0f),
                topRight = (outerRadii.topRight - maxOf(inTop, inRight)).coerceAtLeast(0f),
                bottomRight = (outerRadii.bottomRight - maxOf(inBottom, inRight)).coerceAtLeast(0f),
                bottomLeft = (outerRadii.bottomLeft - maxOf(inBottom, inLeft)).coerceAtLeast(0f),
            )
        return BgArea(l, t, r, bt, rad)
    }

    /** [BgArea] 随 `position: relative` 的绘制偏移平移。 */
    private fun BgArea.shifted(dx: Int, dy: Int): BgArea =
        if (dx == 0 && dy == 0) this else BgArea(left + dx, top + dy, right + dx, bottom + dy, radii)

    /** Fallback ink for currentColor when no text color is chained (matches the theme default). */
    const val FALLBACK_INK_HEX = "#ff000000"

    /** Transparent fill (shadow-only carrier: no visible fill, only its shadow paints). */
    const val TRANSPARENT_HEX = "#00000000"

    /**
     * Emits the border edges. Square boxes keep the legacy per-edge bands (byte-identical).
     * A rounded box with a UNIFORM border (same width/color/solid style on all edges) emits one
     * stroked ring (outer radii); non-uniform/dashed/dotted rounded borders fall back to square
     * bands (documented approximation — corners stick out over the rounded background).
     */
    private fun emitBorders(box: LayoutBox, out: MutableList<DrawRect>, bandTop: Int, bandBottom: Int, alpha: Float, clip: ClipRect?, deviceScale: Float = 1f) {
        val b = box.style.border
        if (box.contentWidth <= 0) return
        val st = box.style
        val current = st.colorHex ?: FALLBACK_INK_HEX
        val colors = st.borderColors
        val styles = st.borderStyles
        // E12：`position: relative` 的绘制偏移（盒几何与页带同平移）。
        val dx = box.relOffsetX
        val dy = box.relOffsetY
        val l = box.contentLeft + dx
        val r = box.contentLeft + box.contentWidth + dx
        val top = box.contentTop + dy
        val bottom = box.contentBottom + dy
        val bandT = shiftBand(bandTop, dy)
        val bandB = shiftBand(bandBottom, dy)
        val radii = st.borderRadius.resolved(box.contentWidth, (bottom - top).coerceAtLeast(0), st.borderRadiusPct)
        val ring = if (!radii.isSquare()) uniformRing(st, current) else null
        if (ring != null) {
            pushRect(out, DrawKind.BORDER, top, l, bottom, r, ring.colorHex, bandT, bandB, radii, alpha, null, ring.widthPx, clip = clip)
            return
        }
        // Horizontal edges: band runs x ∈ [l, r].
        emitEdge(axis = BorderEdgeAxis.HORIZONTAL, x0 = l, x1 = r, band0 = top, widthPx = b.top,
            color = colors?.top ?: current,
            style = styles?.top ?: BorderStyle.SOLID,
            out = out, bandTop = bandT, bandBottom = bandB, alpha = alpha, clip = clip, deviceScale = deviceScale)
        emitEdge(axis = BorderEdgeAxis.HORIZONTAL, x0 = l, x1 = r, band0 = bottom - b.bottom.roundToInt(), widthPx = b.bottom,
            color = colors?.bottom ?: current,
            style = styles?.bottom ?: BorderStyle.SOLID,
            out = out, bandTop = bandT, bandBottom = bandB, alpha = alpha, clip = clip, deviceScale = deviceScale)
        // Vertical edges: band runs y ∈ [top, bottom].
        emitEdge(axis = BorderEdgeAxis.VERTICAL, x0 = top, x1 = bottom, band0 = l, widthPx = b.left,
            color = colors?.left ?: current,
            style = styles?.left ?: BorderStyle.SOLID,
            out = out, bandTop = bandT, bandBottom = bandB, alpha = alpha, clip = clip, deviceScale = deviceScale)
        emitEdge(axis = BorderEdgeAxis.VERTICAL, x0 = top, x1 = bottom, band0 = r - b.right.roundToInt(), widthPx = b.right,
            color = colors?.right ?: current,
            style = styles?.right ?: BorderStyle.SOLID,
            out = out, bandTop = bandT, bandBottom = bandB, alpha = alpha, clip = clip, deviceScale = deviceScale)
    }

    /** Uniform solid border (width/color resolved, currentColor folded) or null. */
    private fun uniformRing(st: orilumn.reader.engine.css.ComputedStyle, current: String): Ring? {
        val b = st.border
        if (b.top <= 0f || b.top != b.right || b.top != b.bottom || b.top != b.left) return null
        val cTop = st.borderColors?.top ?: current
        val cRight = st.borderColors?.right ?: current
        val cBottom = st.borderColors?.bottom ?: current
        val cLeft = st.borderColors?.left ?: current
        if (cTop != cRight || cTop != cBottom || cTop != cLeft) return null
        val s = st.borderStyles
        val solid = { v: BorderStyle? -> (v ?: BorderStyle.SOLID) == BorderStyle.SOLID }
        if (!solid(s?.top) || !solid(s?.right) || !solid(s?.bottom) || !solid(s?.left)) return null
        return Ring(b.top, cTop)
    }

    private class Ring(val widthPx: Float, val colorHex: String)

    /**
     * Emits one edge band. [x0..x1] is the axis range (x for horizontal edges, y for vertical),
     * [band0] the band start on the cross axis and [widthPx] its thickness.
     *
     * 段几何（solid 整带 / dashed·dotted 分段 / none 跳过）已抽成单源 [borderEdgeRects] ——
     * E16：块盒与行内盒必须切出**同一种**虚线/点线，规则只准一份。本函数只负责
     * 「整像素圆整 + 页带夹取 + 落 `DrawRect`」；传入的 [widthPx] 先按历史口径取整，
     * 于是段坐标全为整数、输出与抽取前逐字节相同。
     */
    private fun emitEdge(
        axis: BorderEdgeAxis,
        x0: Int, x1: Int,
        band0: Int,
        widthPx: Float,
        color: String,
        style: BorderStyle,
        out: MutableList<DrawRect>,
        bandTop: Int,
        bandBottom: Int,
        alpha: Float = 1f,
        clip: ClipRect? = null,
        deviceScale: Float = 1f,
    ) {
        val w = widthPx.roundToInt().coerceAtLeast(1)
        if (widthPx <= 0f || x1 <= x0) return
        if (style == BorderStyle.NONE) return
        for (rc in borderEdgeRects(axis, x0.toFloat(), x1.toFloat(), band0.toFloat(), w.toFloat(), style, deviceScale)) {
            pushRect(
                out, DrawKind.BORDER,
                rc.top.roundToInt(), rc.left.roundToInt(), rc.bottom.roundToInt(), rc.right.roundToInt(),
                color, bandTop, bandBottom, alpha = alpha, clip = clip,
            )
        }
    }

    /** Clamps a rect to `[bandTop, bandBottom]` and appends if non-empty. */
    private fun pushRect(
        out: MutableList<DrawRect>,
        kind: DrawKind,
        top: Int,
        left: Int,
        bottom: Int,
        right: Int,
        color: String,
        bandTop: Int,
        bandBottom: Int,
        radii: orilumn.reader.engine.css.CornerRadius = orilumn.reader.engine.css.CornerRadius(),
        alpha: Float = 1f,
        shadow: orilumn.reader.engine.css.BoxShadow? = null,
        strokeWidthPx: Float = 0f,
        bgImage: BackgroundImage? = null,
        bgPos: BgArea? = null,
        bgClip: BgArea? = null,
        clip: ClipRect? = null,
        pageFill: Boolean = false,
    ) {
        val t = maxOf(top, bandTop)
        val b = minOf(bottom, bandBottom)
        if (b > t) out.add(DrawRect(kind, t, left, b, right, color, radii, alpha, shadow, strokeWidthPx, bgImage, bgPos, bgClip, clip, pageFill))
    }
}

/**
 * P3-a: 祖先链 opacity 连乘（根→叶；缺省样式按 1）。重/轻两路＋桌面三处同函数，
 * 与盒流几何无关，纯绘制合成。
 */
fun effectiveOpacity(
    el: orilumn.reader.engine.html.MarkupElement?,
    styleOf: (orilumn.reader.engine.html.MarkupElement) -> orilumn.reader.engine.css.ComputedStyle?,
): Float {
    var a = 1f
    var n = el
    while (n != null) {
        a *= styleOf(n)?.opacity?.coerceIn(0f, 1f) ?: 1f
        n = n.parent
    }
    return a.coerceIn(0f, 1f)
}
