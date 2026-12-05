package orilumn.reader.engine.skia

import orilumn.reader.engine.css.cssHexToArgb
import orilumn.reader.engine.laying.BackgroundTiles
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.PaintMode
import org.jetbrains.skia.RRect
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import kotlin.math.roundToInt

/**
 * P3-a: 盒背景/边框绘制单源（JVM 直画与 Android 离屏 surface 共用）。
 *
 * - 方形即旧矩形路径（逐字节一致）；圆角走 `RRect`（CSS 钳制已在 [BoxDrawer] 完成）。
 * - 均匀边框＋圆角走描边环（`strokeWidthPx`）；其余走填充带。
 * - 阴影走位移叠画（blur>0 时 3 层阶梯近似；skija 无 drop-shadow 原语）。
 * - alpha 统一乘（setAlphaf）。
 *
 * P3-b: 背景图（`image` 非空且 `bg.bgSrc` 非空时）：底色之上、边框/文字之下按
 * `size/repeat/position` 平铺（尺寸见 [BackgroundTiles]），裁在**绘制区**（`background-clip`，
 * 默认 border-box）内；平铺原点取**定位区**（`background-origin`，未裁剪整盒），
 * 跨页撕裂也按整盒原点，翻页不断纹。`image` 缺失即纯色旧路径。
 */
fun Canvas.drawPageBackground(
    bg: PageBackground,
    xOff: Float,
    yOff: Float,
    image: Image? = null,
    /**
     * 整页高（画布坐标 px，**含页边距**；-1 = 不知道，按盒几何画）。
     *
     * CSS 2.1 §14.2 的根元素背景传播：画布 = 视口，不是 body 那点内容框。分页后视口就是
     * 一整页（含页边距），故仅当调用方知道页尺寸时才铺满；未知时退回盒几何（旧行为）。
     */
    pageH: Float = -1f,
    /** 整页宽（画布坐标 px，含页边距；≤0 = 未知，横向退回盒几何）。 */
    pageW: Float = -1f,
) {
    val argb = bg.argb
    // 根元素背景铺满整页：直接用画布 [0, pageW] × [0, pageH]，不再看盒四缘
    //（也不做 xOff/yOff 平移）。页边距属于「画布」，不属于 body 的盒。
    val fillsPage = bg.pageFill && pageH > 0f
    val l = if (fillsPage) 0f else xOff + bg.left
    val t = if (fillsPage) 0f else yOff + bg.yTop.toFloat()
    val r = if (fillsPage && pageW > 0f) pageW else xOff + bg.right
    val b = if (fillsPage) pageH else yOff + bg.yBottom.toFloat()
    if (r <= l || b <= t) return
    // CSS Backgrounds 3 §2.8：底色与背景图都画在**绘制区**（background-clip）内，
    // 默认 border-box 时与本 rect 重合（旧路径零变化）；阴影仍按 border-box 画。
    val clipArea = if (fillsPage) null else bg.bgClip
    val pl = if (fillsPage) 0f else xOff + (clipArea?.left ?: bg.left)
    val pr = if (fillsPage && pageW > 0f) pageW else xOff + (clipArea?.right ?: bg.right)
    val pt = if (clipArea != null) maxOf(t, yOff + clipArea.top) else t
    val pb = if (clipArea != null) minOf(b, yOff + clipArea.bottom) else b
    val paintRadii = clipArea?.radii ?: bg.radii
    // 阴影先画（形下）：位移＋阶梯模糊近似。
    bg.shadow?.let { sh ->
        val sc = sh.colorHex?.let(::cssHexToArgb) ?: return@let
        if (sh.blur <= 0f) {
            val shadowPaint = Paint().apply { color = withBgAlpha(sc, bg.alpha) }
            drawShape(shadowPaint, l + sh.dx, t + sh.dy, r + sh.dx, b + sh.dy, bg.radii.skiaArray(), 0f)
        } else {
            for (k in 3 downTo 1) {
                val e = sh.blur * k / 6f
                val layerPaint = Paint().apply { color = withBgAlpha(sc, (bg.alpha * 0.3f / k).coerceIn(0f, 1f)) }
                drawShape(layerPaint, l + sh.dx - e, t + sh.dy - e, r + sh.dx + e, b + sh.dy + e, bg.radii.grown(e), 0f)
            }
        }
    }
    val paint = Paint().apply {
        color = withBgAlpha(argb, bg.alpha)
        if (bg.strokeWidthPx > 0f) {
            mode = PaintMode.STROKE
            strokeWidth = bg.strokeWidthPx.coerceAtLeast(1f)
        }
    }
    if (bg.strokeWidthPx > 0f) {
        // 渲染层·圆角均匀边框：CSS 的边框整条落在 border-box 内侧（环带 [r−w, r]），
        // 而 Skia 的 STROKE 以路径为中线、两侧各画 w/2。故路径内缩 w/2、半径同步 −w/2，
        // 与行内盒 `LineWindowDrawer.uniformRing` 同一口径。
        // 反例（真书《制作说明》卡片）：路径压在 border-box 外沿时，页首一侧的半条边
        // 落在栅格外被裁掉，顶边框只剩一半宽，圆角也缺一段弧。
        val inset = bg.strokeWidthPx / 2f
        if (r - inset <= l + inset || b - inset <= t + inset) return
        drawShape(paint, l + inset, t + inset, r - inset, b - inset, bg.radii.grown(-inset), 0f)
    } else {
        drawShape(paint, pl, pt, pr, pb, paintRadii.skiaArray(), 0f)
    }
    // P3-b: 背景图（底色之上；边框环是独立 rect，后画即在上，合规范层序）。
    if (image != null && !bg.bgSrc.isNullOrBlank() && image.width > 0 && image.height > 0) {
        drawBgTiles(this, bg, pl, pt, pr, pb, paintRadii, xOff, yOff, image, fillsPage, pageH, pageW)
    }
}

/** P3-b: 背景图平铺（调用方已保证 image 有效；绘制区内逐幅贴图）。 */
private fun drawBgTiles(
    canvas: Canvas,
    bg: PageBackground,
    l: Float,
    t: Float,
    r: Float,
    b: Float,
    radii: orilumn.reader.engine.css.CornerRadius,
    xOff: Float,
    yOff: Float,
    image: Image,
    fillsPage: Boolean = false,
    pageH: Float = -1f,
    pageW: Float = -1f,
) {
    // 定位区（background-origin）：平铺原点与 size 的 % 都以它为基准，未裁剪、跨页连续。
    // 根元素背景传播到画布时，定位区就是整页（含页边距）：作者写 `100% auto; center bottom`
    // 想的是「这一页」，页边距是读者的，不该拿去缩作者的图。
    val pos = bg.bgPos
    val aLeft = if (fillsPage) 0f else xOff + (pos?.left ?: bg.left)
    val aRight = if (fillsPage && pageW > 0f) pageW else xOff + (pos?.right ?: bg.right)
    val anchorTop = if (fillsPage) 0f else yOff + (pos?.top ?: bg.yTop).toFloat()
    val anchorBottom = if (fillsPage) pageH else yOff + (pos?.bottom ?: bg.yBottom).toFloat()
    // 退化（旧 PageBackground 构造）即回落本 rect。
    val aTop = if (anchorBottom > anchorTop) anchorTop else t
    val aBottom = if (anchorBottom > anchorTop) anchorBottom else b
    val tiles = BackgroundTiles.tiles(
        aLeft.roundToInt(), aTop.roundToInt(),
        aRight.roundToInt(), aBottom.roundToInt(),
        image.width, image.height, bg.bgRepeat, bg.bgPosition, bg.bgSize,
        // 绘制区（background-clip）：平铺只铺到这里。
        clipLeft = l.roundToInt(), clipTop = t.roundToInt(),
        clipRight = r.roundToInt(), clipBottom = b.roundToInt(),
    )
    if (tiles.isEmpty()) return
    val saved = canvas.save()
    try {
        val skRadii = radii.skiaArray()
        if (skRadii.all { it == 0f }) {
            canvas.clipRect(Rect.makeLTRB(l, t, r, b))
        } else {
            canvas.clipRRect(RRect.makeComplexLTRB(l, t, r, b, skRadii), true)
        }
        val paint = Paint().apply { alpha = (255f * bg.alpha).roundToInt().coerceIn(0, 255) }
        val src = Rect.makeWH(image.width.toFloat(), image.height.toFloat())
        for (tile in tiles) {
            // 本页裁剪带之外的幅跳过（跨页撕裂的页外部分不画）。
            if (tile.right <= l || tile.left >= r || tile.bottom <= t || tile.top >= b) continue
            canvas.drawImageRect(
                image, src,
                Rect.makeLTRB(tile.left.toFloat(), tile.top.toFloat(), tile.right.toFloat(), tile.bottom.toFloat()),
                SamplingMode.MITCHELL, paint, false,
            )
        }
    } finally {
        canvas.restoreToCount(saved)
    }
}

/** P3-a alpha 合成（1 即原文）。 */
private fun withBgAlpha(argb: Int, alpha: Float): Int {
    if (alpha >= 1f) return argb
    if (alpha <= 0f) return argb and 0x00FFFFFF
    val a = ((argb ushr 24) * alpha).toInt().coerceIn(0, 255)
    return (a shl 24) or (argb and 0x00FFFFFF)
}

/** P3-a: `CornerRadius` → Skia 的 8 元半径数组（每角 x/y 各一）。块盒与行内盒共用。 */
internal fun orilumn.reader.engine.css.CornerRadius.skiaArray(): FloatArray {
    val v = floatArrayOf(topLeft, topLeft, topRight, topRight, bottomRight, bottomRight, bottomLeft, bottomLeft)
    return v
}

/** 每角半径同加 [e]（可负；钳到 ≥0）。阴影扩层与「描边内缩半宽」共用。 */
internal fun orilumn.reader.engine.css.CornerRadius.grown(e: Float): FloatArray {
    val v = skiaArray()
    for (i in v.indices) v[i] = (v[i] + e).coerceAtLeast(0f)
    return v
}

/** 方形走 drawRect（旧路径），圆角走 RRect（描边环由 paint mode 决定）。 */
private fun Canvas.drawShape(paint: Paint, l: Float, t: Float, r: Float, b: Float, radii: FloatArray, strokeWidthPx: Float) {
    val square = radii.all { it == 0f }
    if (square && strokeWidthPx <= 0f) {
        drawRect(org.jetbrains.skia.Rect.makeLTRB(l, t, r, b), paint)
    } else {
        drawRRect(RRect.makeComplexLTRB(l, t, r, b, radii), paint)
    }
}
