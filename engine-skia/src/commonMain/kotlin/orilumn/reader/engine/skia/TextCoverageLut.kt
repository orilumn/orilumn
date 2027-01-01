package orilumn.reader.engine.skia

import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorFilter
import org.jetbrains.skia.Font
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import kotlin.math.roundToInt

/**
 * 字形覆盖率 LUT（渲染层·基础设施）：只调字形抗锯齿覆盖率的明暗曲线，不改轮廓与 advance。
 *
 * ## 为什么需要它
 *
 * Linux / Android 走 FreeType + Skia，macOS 走 CoreText；同字体同字号下 macOS 在光栅化阶段
 * 会做 stem darkening / gamma 校正，而 FreeType 的自动微调对 TTF 默认不加粗、Skia 默认的
 * mask contrast 又偏低（半覆盖像素约 0.35，Windows 风格为 0.46）⇒ 大中字号下 TTF 明显偏细、
 * 强制自动微调（只影响小字号的像素对齐）在平板约 46px 正文上墨量只 +1.6%。
 *
 * 这里按 Skia `SkSurfaceProps` 的 mask contrast 同一思路，对**不透明字形**的覆盖 alpha 做
 * `a' = a + c·a·(1-a)` 查表（弧顶拉高、端点 0/1 不动）：半覆盖边缘像素变实、笔画略增粗，
 * 字宽 / advance / 断行 / 分页完全不变。
 *
 * ## 为什么用 saveLayer + 颜色表
 *
 * Skiko 的 `SurfaceProps` 没有暴露 `textContrast` / `textGamma`，但 `saveLayer` 画笔的
 * `ColorFilter.makeTableARGB` 可在图层合成时对 alpha 做 256 级查表（RGB 表保持恒等）：
 * 图层先正常画不透明字形，restore 时按 LUT 把覆盖 alpha 映射后再叠回背景。这样任意背景色
 * 都能正确合成，且只影响字形覆盖率（调用方只把字形绘制包进本层，盒子/装饰不进来）。
 *
 * 只处理 alpha=255 的墨色：半透明墨色（`opacity` / `rgba`）的图层 alpha 是「墨色 alpha × 覆盖率」，
 * 对它做 LUT 会连墨色 alpha 一起抬高（实测 50% 黑正文墨量会涨 28% 而不是 6%），所以跳过并保持
 * 原样；阴影层同理跳过。
 *
 * 线程：原生 `ColorFilter` 建一次后只读；`Paint` 每次新建避免共享可变对象。
 */
internal object TextCoverageLut {

    /**
     * 覆盖率对比度增量 c（公式见类 KDoc）：0=关闭；0.5 把 50% 边缘覆盖抬到 62.5%。
     * 实测屏显臻宋 46.25px：c=0.5 总墨量 +6.6%、深色像素 +10.0%；c=1.0 约 +13.2% / +19.0%。
     */
    const val CONTRAST: Float = 0.5f

    /**
     * 进程级测试/调试开关（非用户设置）：关掉即回到未加 LUT 的原始字形绘制，
     * 供像素 A/B 与接线测试对照。生产恒为 true。
     */
    internal var enabled: Boolean = true

    private val alphaLut: ByteArray = ByteArray(256) { i ->
        val a = i / 255.0
        val boosted = a + CONTRAST * a * (1.0 - a)
        (boosted * 255.0 + 0.5).toInt().coerceIn(0, 255).toByte()
    }

    private val identityLut: ByteArray = ByteArray(256) { i -> i.toByte() }

    private val lutFilter: ColorFilter by lazy {
        ColorFilter.makeTableARGB(alphaLut, identityLut, identityLut, identityLut)
    }

    /**
     * 按字体度量给一段同基线字形算放宽的图层边界：左右各留 1–2em 吞下字面溢出/合成斜体顶移，
     * 上下在 ascent/descent 之外再放 0.3em。宁可略宽，不许裁掉字形。
     */
    fun glyphRunBounds(font: Font, baselineY: Float, minX: Float, maxX: Float): Rect {
        val fm = font.metrics
        val size = font.size.coerceAtLeast(1f)
        val pad = size * 0.3f + 2f
        return Rect.makeLTRB(
            minX - size - 2f,
            baselineY + minOf(fm.ascent, -size) - pad,
            maxX + size * 2f + 2f,
            baselineY + maxOf(fm.descent, size * 0.5f) + pad,
        )
    }

    /**
     * 把 [block] 里的字形绘制包进覆盖率 LUT 图层。仅当墨色完全不透明（alpha=255）时生效；
     * 半透明墨色原样绘制（见类 KDoc）。
     *
     * 宋体横画增强走 [block] 的 `alphaScale`：Skia 的字形掩膜绘制会把竖直基线吸附到整像素，
     * 小幅度下 `translate(±half)` 两遍会落在同一行（幅度 20%–100% 像素完全不变），跨越半像素
     * 又突然跳到上下各一行。这里改为**整像素竖移 + 按位移余量加权落墨**：基准一遍不透明，
     * 上/下第 j 像素各以 `half-(j-1)` 的 alpha 叠一遍；alpha 权重随幅度连续变化，因此 20%–300%
     * 每一档都有真实像素变化，且位移仍只在竖直方向（不改字宽/竖画宽度/分页）。
     *
     * @param bounds 图层边界（画布坐标，**含在任何斜切/平移之前**，调用方按字形包围盒放宽）。
     *   取太紧会裁掉字的溢出/斜体顶；宁可略宽。
     * @param block 实际落墨；参数为本次叠画的 alpha 倍率（1 = 原始墨色，仅横画增强会产生 <1 的半透明边层）。
     */
    inline fun draw(
        canvas: Canvas,
        bounds: Rect,
        inkArgb: Int,
        font: Font? = null,
        block: (alphaScale: Float) -> Unit,
    ) {
        val opaque = inkArgb ushr 24 == 0xFF
        val lut = opaque && SkiaRenderConfig.textCoverageLut && enabled
        val boostPx = if (opaque) SongtiHorizontalBoost.verticalDilationPx(font) else 0f
        if (!lut && boostPx <= 0f) {
            block(1f)
            return
        }
        val half = boostPx / 2f
        // 加权层会落到 half 向上取整的整像素偏移处；图层边界同样要按整像素放宽。
        val shiftPad = if (boostPx > 0f) kotlin.math.ceil(half) else 0f
        val layerBounds = if (boostPx > 0f) {
            Rect.makeLTRB(bounds.left, bounds.top - shiftPad, bounds.right, bounds.bottom + shiftPad)
        } else {
            bounds
        }
        val saveCount = if (lut) canvas.saveLayer(layerBounds, Paint().apply { colorFilter = lutFilter }) else -1
        try {
            if (boostPx > 0f) {
                block(1f)
                // 上下对称加权叠墨：第 j 像素的权重是「目标半扩边 half 越过该像素的余量」。
                var j = 1
                while (true) {
                    val w = (half - (j - 1)).coerceIn(0f, 1f)
                    if (w <= 0f) break
                    drawShifted(canvas, -j.toFloat()) { block(w) }
                    drawShifted(canvas, j.toFloat()) { block(w) }
                    j++
                }
            } else {
                block(1f)
            }
        } finally {
            if (lut) canvas.restoreToCount(saveCount)
        }
    }

    /** 按倍率缩放墨色 alpha（横画增强的加权边层用）；scale≥1 原样返回。 */
    fun scaleAlpha(argb: Int, scale: Float): Int {
        if (scale >= 1f) return argb
        if (scale <= 0f) return argb and 0x00FFFFFF
        val a = ((argb ushr 24) * scale).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (argb and 0x00FFFFFF)
    }

    /** 在竖直方向平移 [dy] 后执行一次绘制，保证画布状态复原。 */
    inline fun drawShifted(canvas: Canvas, dy: Float, block: () -> Unit) {
        canvas.save()
        try {
            canvas.translate(0f, dy)
            block()
        } finally {
            canvas.restore()
        }
    }
}
