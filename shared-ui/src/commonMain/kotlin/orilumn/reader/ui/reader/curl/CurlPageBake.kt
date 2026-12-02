package orilumn.reader.ui.reader.curl

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import orilumn.reader.ui.reader.RasterTexture
import kotlin.math.roundToInt

/**
 * 翻页动画整页快照的采样倍率（相对页坐标），**只在大页面上生效**（见 [bakeScaleFor]）。
 *
 * 5K 全屏时，一帧要过 GPU 的是两张页栅格（4920×2560，各约 50MB）+ 两张覆盖层
 * （5120×2880，各约 56MB）≈ 212MB，超出 Skia 在这台机器上的纹理缓存预算（130～160MB），
 * 于是**每帧都被逐出再重传**，一帧 200ms 上下。缩到 0.5 倍后总量约 56MB，一次变成 60fps：
 * 这是缓存预算的悬崖，不是线性成本（0.75 倍 168MB 仍然慢）。
 *
 * 快照只服务**翻页动画**：静止页照旧全分辨率，画质不受影响。
 */
internal const val CURL_BAKE_SCALE: Float = 0.5f

/**
 * 多大的页才值得降到 [CURL_BAKE_SCALE]（像素面积）。
 *
 * 定这条线的不是「分辨率高低」，而是**每帧要过 GPU 的字节总量**：平板内容区
 * 1590×2400（约 3.8MP）时两张页栅格 + 两张覆盖层合计约 60MB，本来就在纹理缓存预算内，
 * 降采样只有画质损失；5K 全屏（4920×2560 + 5120×2880，约 27MP）才会撑爆缓存。
 *
 * 取 8MP（约 4K）作分界：桌面 5K 全屏降半，平板与桌面小窗维持原样的全分辨率快照。
 */
private const val CURL_BAKE_HALF_MIN_PIXELS: Float = 8_000_000f

/** 该页尺寸下的快照采样倍率（见 [CURL_BAKE_HALF_MIN_PIXELS]）。 */
internal fun bakeScaleFor(pageW: Float, pageH: Float): Float =
    if (pageW * pageH >= CURL_BAKE_HALF_MIN_PIXELS) CURL_BAKE_SCALE else 1f

/**
 * 该页是否走半分辨率快照（= 翻页起手要先烤两张约 200ms 的图，见 [bakeScaleFor]）。
 *
 * 只有这种情况才值得让动画等快照：平板与小窗的快照就是全分辨率、一帧内就位，
 * 等了反而只是把翻页推迟两帧（见 `FlipController.snapshotReady`）。
 */
internal fun usesHalfResSnapshot(pageW: Float, pageH: Float): Boolean =
    bakeScaleFor(pageW, pageH) < 1f

/**
 * 交给卷曲网格的一张**不透明整页**贴图 + 它在页坐标里的左上角。
 *
 * 正文页栅格只占版心（左上角非 0），封面与烤图是整页（左上角 0）。
 *
 * @param uvScale 图像素 / 页坐标。烤图按 [CURL_BAKE_SCALE] 采样时 < 1：
 *   网格的纹理坐标是页坐标，采样前要乘上它才能落到图上（见 `CurlMesh.textureStrip`）。
 */
internal class CurlMeshTexture(
    val texture: RasterTexture,
    val texLeft: Float,
    val texTop: Float,
    val uvScale: Float = 1f,
)

/**
 * 网格路径的贴图：页栅格与覆盖层**先合成成一张不透明整页图**（[CurlPageBake.textureOf]）。
 *
 * ## 为什么不在网格上分两遍画
 *
 * 覆盖层（旁注 + 页码）是**透明底**的整页图。第二遍用 `drawVertices` 把它贴到卷起来的纸上时，
 * 透明像素在桌面端会被「抬」成顶点色（白）：卷起的那张纸整个刷成纯白，只剩旁注还看得见 ——
 * 读者报的「反面没有文字，只有批注」就是它。合成一张**不透明**整页图就没有透明像素可抬，
 * 两个平台的绘制语义也就一致了（顶点色 × 着色器 / 顶点色打底，两种实现的结果都是这张图本身）。
 *
 * 顺带还省掉每帧一遍 `drawVertices`：一帧原来要贴「页栅格 + 覆盖层」两次。
 *
 * ## 尺寸：大页面（5K）翻页动画用半分辨率快照
 *
 * 采样倍率由 [bakeScaleFor] 按页面积决定：大页面在每次翻页开始时把「页栅格 + 覆盖层」
 * 合成一张半分辨率整页快照，**动画期间只贴这一张**（见 `Curl3D.drawCurl3DFrame`）；
 * 小页面（平板、桌面小窗）与静止页仍是全分辨率。
 *
 * ## 复用
 *
 * 半分辨率快照按**页身份**留在 [CurlSnapshotCache] 里（见那里的说明）：连续翻页每次只需
 * 新烤一张，回翻一张都不用烤。缓存里存的是 JPEG 字节，命中时解出来的纹理只在**本页本次
 * 翻页**期间留着（[hitKey] / [hitSheet]），翻完随 [clear] 丢掉 —— 常驻的只有那几份字节。
 * 全分辨率快照太大（5K 一页约 50MB），只在本次翻页里留一张。
 */
internal class CurlPageBake(
    /**
     * 跨翻页复用的快照缓存（见 [CurlSnapshotCache]）。null = 只在本次翻页里缓存一张
     * （测试与封面路径）。
     */
    private val cache: CurlSnapshotCache? = null,
) {

    private var baked: CurlMeshTexture? = null
    /** 共享缓存命中（或刚烤好入缓存）的那一张，只在本页**本次翻页**期间复用。 */
    private var hitKey: String? = null
    private var hitSheet: CurlMeshTexture? = null
    private var fromPage: RasterTexture? = null
    private var fromOverlay: RasterTexture? = null
    private var paperArgb: Int = 0
    private var pageW: Int = 0
    private var pageH: Int = 0
    private var texLeft: Float = 0f
    private var texTop: Float = 0f
    private var scale: Float = 1f

    /** 累计真正烤过几张（诊断用，见 [CurlPerf]）；只增不减，会话结束时由调用方取差值。 */
    internal var bakedCount: Int = 0
        private set

    /** 累计烤图耗时（纳秒，诊断用）。 */
    internal var bakedNanosTotal: Long = 0L
        private set

    /**
     * 网格要贴的那张图：整页不透明快照（见类注释）。
     *
     * @param pageW/pageH 页尺寸（页坐标，像素）
     * @param texLeft/texTop 页栅格在页坐标里的左上角（页槽自己的事，见 `FlipCurlLayer`）
     * @param scale 采样倍率；默认按页面积自动取（见 [bakeScaleFor]）
     */
    fun textureOf(
        images: CurlPageImages,
        pageW: Float,
        pageH: Float,
        paperArgb: Int,
        texLeft: Float,
        texTop: Float,
        scale: Float = bakeScaleFor(pageW, pageH),
    ): CurlMeshTexture? {
        val page = images.page ?: return null
        // **始终烤整页**，没有覆盖层也烤：网格只认一种材料（整页不透明图），页边距就是
        // 图里的纸色。页栅格只有版心那么大，让网格自己去补页边距，等于在纸上多出两条
        // 材料边，每条都要靠 1px 外推去盖抗锯齿缝 —— 读者报的「卷筒与纸正面交界处一条
        // 接缝线」就是这类缝。整页图没有材料边，网格只需贴一张图。
        val overlay = images.overlay
        val w = pagePixel(pageW)
        val h = pagePixel(pageH)
        val k = scale.coerceIn(0.125f, 1f)
        // 半分辨率快照按页身份跨翻页复用；全分辨率快照太大（一页几十 MB），仍是本次专用。
        val key = cacheKey(images, overlay, paperArgb, w, h, texLeft, texTop, k)
        if (key != null) {
            // 同一页本次翻页内只认一张：缓存里是 JPEG 字节，每取一次就解码一次，
            // 逐帧去取等于一秒解几十遍（见 [CurlSnapshotCache]）。
            if (key == hitKey) hitSheet?.let { return it }
            cache?.get(key)?.let { hit ->
                hitKey = key
                hitSheet = hit
                return hit
            }
        }
        baked?.let { cached ->
            if (key == null && fromPage == page && fromOverlay == overlay &&
                this.paperArgb == paperArgb &&
                this.pageW == w && this.pageH == h &&
                this.texLeft == texLeft && this.texTop == texTop &&
                this.scale == k
            ) {
                return cached
            }
        }
        // 不透明白底：整页图一旦有透明像素，网格那条路径就会把它画成白色。
        val mark = kotlin.time.TimeSource.Monotonic.markNow()
        val outW = (w * k).roundToInt().coerceAtLeast(1)
        val outH = (h * k).roundToInt().coerceAtLeast(1)
        val out = ImageBitmap(outW, outH, ImageBitmapConfig.Argb8888, hasAlpha = false)
        CanvasDrawScope().draw(
            density = Density(1f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = Canvas(out),
            size = Size(outW.toFloat(), outH.toFloat()),
        ) {
            drawRect(Color(paperArgb))
            // 两张图都按页坐标铺：页栅格从版心左上角起，覆盖层整页。
            // 采样用 `Low`（双线性）：缩小两倍时与 `Medium` 肉眼几乎无差，但省一次 mipmap 生成。
            drawImage(
                image = page.image,
                srcOffset = IntOffset.Zero,
                srcSize = IntSize(page.image.width, page.image.height),
                dstOffset = IntOffset((texLeft * k).roundToInt(), (texTop * k).roundToInt()),
                dstSize = IntSize(
                    (page.image.width * k).roundToInt().coerceAtLeast(1),
                    (page.image.height * k).roundToInt().coerceAtLeast(1),
                ),
                filterQuality = FilterQuality.Low,
            )
            overlay?.let {
                drawImage(
                    image = it.image,
                    srcOffset = IntOffset.Zero,
                    srcSize = IntSize(it.image.width, it.image.height),
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(
                        (it.image.width * k).roundToInt().coerceAtLeast(1),
                        (it.image.height * k).roundToInt().coerceAtLeast(1),
                    ),
                    filterQuality = FilterQuality.Low,
                )
            }
        }
        val fresh = CurlMeshTexture(RasterTexture(out), 0f, 0f, uvScale = k)
        if (key != null && cache != null) {
            cache.put(key, fresh)
            hitKey = key
            hitSheet = fresh
        } else {
            baked = fresh
            fromPage = page
            fromOverlay = overlay
            this.paperArgb = paperArgb
            this.pageW = w
            this.pageH = h
            this.texLeft = texLeft
            this.texTop = texTop
            this.scale = k
        }
        bakedCount++
        val took = mark.elapsedNow().inWholeNanoseconds
        bakedNanosTotal += took
        return fresh
    }

    /**
     * 共享缓存的键；null = 这张不走共享缓存（全分辨率快照、封面这类没有页身份的槽）。
     *
     * 页身份取 `PageContent.rasterKey.id`（章 / 字符区间 / 视口 / 修订号 / 主题色），
     * 页内容一变 id 就变；覆盖层（旁注 / 页码）的像素由它的内容签名代表
     * （`CurlPageImages.overlayKey`，见那里的说明）。
     */
    private fun cacheKey(
        images: CurlPageImages,
        overlay: RasterTexture?,
        paperArgb: Int,
        w: Int,
        h: Int,
        texLeft: Float,
        texTop: Float,
        k: Float,
    ): String? {
        if (k >= 1f) return null
        val id = images.contentKey ?: return null
        return "$id|${images.overlayKey ?: if (overlay == null) "" else "?"}|" +
            "$paperArgb|${w}x$h|$texLeft,$texTop|$k"
    }

    /** 丢掉本次翻页专用的烤图（共享缓存不受影响，见 [CurlSnapshotCache]）。 */
    fun clear() {
        baked = null
        hitKey = null
        hitSheet = null
        fromPage = null
        fromOverlay = null
    }
}

/** 页尺寸取整（网格的纹理坐标是页坐标，整页烤图必须与页同尺寸）。 */
private fun pagePixel(size: Float): Int = size.roundToInt().coerceAtLeast(1)
