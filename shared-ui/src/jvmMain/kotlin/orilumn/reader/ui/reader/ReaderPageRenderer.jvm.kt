package orilumn.reader.ui.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.toComposeImageBitmap
import orilumn.reader.engine.skia.DecodedImage
import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.engine.skia.PageBackground
import orilumn.reader.engine.skia.SkiaRenderConfig
import orilumn.reader.io.Logger
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Image as SkiaImage

/**
 * Desktop（JVM）actual：**离屏栅格整页 → skia Image → 画布**。
 *
 * P0a 之前这里是**直画**（行窗口直接交给 `LineWindowDrawer`，无离屏、无位图）。
 * 改成离屏不是为了好看，是三条硬需求：
 *  1. 翻页动画要「整页一张图」当纹理，桌面原来根本没有这个东西；
 *  2. 插图已下沉进渲染器（与 Android 同形），若仍直画就会「插图在 Compose 层、文字在离屏层」
 *     双真相，卷曲时插图不跟着卷；
 *  3. 有了整页图才能挂多页缓存（P0b），翻页邻页位图提前就绪。
 *
 * 代价：每页多一次整页拷贝（毫秒级 memcpy）。绘制顺序/几何见 [drawPageContent]（两端共用一份）。
 *
 * 平台差异只剩最后一跳：本端 `nativeCanvas` 就是 skia Canvas，缓存直接持 skia [SkiaImage]
 * 并按 1:1 贴回（动画层要纹理时也正是它，Skia runtime effect 可直接当子着色器）；
 * Android 那边 `nativeCanvas` 是 `android.graphics.Canvas`，必须桥成 `android.graphics.Bitmap`。
 */
@Composable
actual fun rememberReaderPageRenderer(): ReaderPageRenderer = remember { JvmReaderPageRenderer() }

/**
 * 同一张 skia Image 的 Compose 包装只建一次（最近 8 张，够覆盖翻页两页 + 预栅格的邻页）。
 *
 * `toComposeImageBitmap()` 每次都新建一个 `SkiaBackedImage` **包装**（像素同一份，实例不同）。
 * 而翻页动画层判「图换没换」是按**实例**来的（贴图缓存、纹理画笔都以实例为准），包装每帧
 * 新建就等于「每帧换了一张图」：贴图缓存每帧失效、整页纹理每帧重建 —— 这正是桌面卷曲
 * 卡在 20～40fps 的那个坑。这里把包装与 skia Image 绑定，实例就稳定了。
 *
 * 只持最近 8 张：页图被池淘汰时 `close()` 已经释放像素，这里的包装不会把像素留住。
 */
private val wrapperRing = arrayOfNulls<Pair<SkiaImage, ImageBitmap>>(8)
private var wrapperRingNext = 0

/** skia Image → Compose [ImageBitmap]（Desktop actual，零拷贝 backing）。 */
actual fun skiaImageToImageBitmap(image: SkiaImage): ImageBitmap? = runCatching {
    if (image.width <= 0 || image.height <= 0) return@runCatching null
    synchronized(wrapperRing) {
        for (w in wrapperRing) {
            if (w != null && w.first === image) return@synchronized w.second
        }
        val fresh = image.toComposeImageBitmap()
        wrapperRing[wrapperRingNext] = image to fresh
        wrapperRingNext = (wrapperRingNext + 1) % wrapperRing.size
        fresh
    }
}.getOrNull()

/**
 * 页位图缓存预算的**字节下限**（真正的上限按 [PAGE_CACHE_PAGES] 算，见下）。
 *
 * 留着它是为了小窗口：窗口 610×953 时一页约 9MB，7 页 63MB 与这个下限基本重合；
 * 更小的窗口不该把池压到连两页都放不下。
 */
private const val PAGE_CACHE_BYTES = 64L * 1024 * 1024

/**
 * 池里常驻几页：**与平板同口径**。
 *
 * 平板上限是 100MB、单页约 14.6MB（内容区 1590×2400）≈ 6.9 页，故取 7。
 * 桌面不按字节估，是因为同一份代码要同时服务 10MB 页和 48MB 页：写死 64MB 时
 * 5K 全屏只装得下 1.3 页（日志 `pool=1/48MB`），预栅格刚补进来的目标页会被当前页
 * 自己挤掉 ⇒ 每次翻页必然重栅格，动画里插进 20–55ms 的同步开销。
 */
private const val PAGE_CACHE_PAGES = 7

private class JvmReaderPageRenderer : ReaderPageRenderer {
    // 命中判据 / 池容量 / 淘汰 / 离屏 surface 生命周期全在 store 里（可脱离 GUI 直测，见
    // PageRasterStoreTest）；本 actual 只剩最后一跳：把 store 给的 skia Image 贴回画布。
    private val store = PageRasterStore<SkiaImage>(
        maxBytes = PAGE_CACHE_BYTES,
        sizeOf = { it.width * it.height * 4L },
        onEvict = { runCatching { it.close() } },
        // 恒等：nativeCanvas 就是 skia，零拷贝直接持 Image（动画层要纹理时也正是它）。
        encode = { it },
        // 按页数对齐平板（见 [PAGE_CACHE_PAGES]）：一页多大由这一页自己报上来。
        capacityFor = { pageBytes -> maxOf(PAGE_CACHE_BYTES, PAGE_CACHE_PAGES * pageBytes) },
    )

    override fun drawLines(
        canvas: Canvas,
        contentLeft: Float,
        lines: List<DrawLine>,
        pageRectLeft: Float,
        pageRectTop: Float,
        pageRectRight: Float,
        pageRectBottom: Float,
        pageBg: Int,
        backgrounds: List<PageBackground>,
        bgImages: Map<String, DecodedImage>,
        images: List<PageImageSlot>,
        contentRevision: Int,
        rasterKey: PageRasterKey?,
        onMiss: (() -> Unit)?,
    ): ImageBitmap? {
        val r = store.obtain(
            key = rasterKey,
            onMiss = onMiss,
            spec = PageRasterSpec(
                lines = lines,
                backgrounds = backgrounds,
                bgImages = bgImages,
                images = images,
                pageBg = pageBg,
                contentLeft = contentLeft,
                pageRectLeft = pageRectLeft,
                pageRectTop = pageRectTop,
                pageRight = pageRectRight,
                pageBottom = pageRectBottom,
                contentRevision = contentRevision,
                rasterScale = PAGE_RASTER_SCALE,
                renderConfigGeneration = rasterKey?.renderConfigGeneration ?: SkiaRenderConfig.generation,
            ),
        )
        if (r == null) {
            // 栅格化是显示路径，坏了不该崩阅读（对齐 skiaImageToImageBitmap 的回退口径）。
            Logger.w("Orilumn.Desktop", "page-raster FAILED n=${lines.size} imgs=${images.size}")
            return null
        }
        // 只在真的栅格化时记一条：命中是每帧都发生的显示路径，逐帧写盘本身就是帧时间的一部分。
        if (!r.cacheHit) {
            val (pages, bytes) = store.stats()
            Logger.w(
                "Orilumn.Desktop",
                "page-raster n=${lines.size} imgs=${images.size} ${r.value.width}x${r.value.height} " +
                    "${r.rasterMs}ms hit=false pool=$pages/${bytes / 1024 / 1024}MB",
            )
        }
        // 贴回整页（含页边距）。栅格缩放 = 1 时是 1:1（坐标取整避免亚像素抖动）；
        // 小于 1（代理位图）时按页放大，LINEAR 采样避免锯齿。
        val img = r.value
        val dstL = pageRectLeft.toInt().toFloat()
        val dstT = pageRectTop.toInt().toFloat()
        val dstW = (pageRectRight - pageRectLeft).toInt()
        val dstH = (pageRectBottom - pageRectTop).toInt()
        if (img.width == dstW && img.height == dstH) {
            canvas.skiaCanvas.drawImage(img, dstL, dstT)
        } else {
            canvas.skiaCanvas.drawImageRect(
                img,
                Rect.makeWH(img.width.toFloat(), img.height.toFloat()),
                Rect.makeLTRB(dstL, dstT, dstL + dstW, dstT + dstH),
                SamplingMode.LINEAR,
                Paint(),
                false,
            )
        }
        return skiaImageToImageBitmap(img)
    }

    /** 预栅格：与 [drawLines] 共用同一个 store，故同样限 UI 线程（见接口 KDoc）。 */
    override fun preraster(
        lines: List<DrawLine>,
        contentLeft: Float,
        pageRectLeft: Float,
        pageRectTop: Float,
        pageRectRight: Float,
        pageRectBottom: Float,
        pageBg: Int,
        backgrounds: List<PageBackground>,
        bgImages: Map<String, DecodedImage>,
        images: List<PageImageSlot>,
        contentRevision: Int,
        rasterKey: PageRasterKey?,
    ): Boolean {
        if (rasterKey == null) return false
        if (lines.isEmpty() && images.isEmpty() && backgrounds.isEmpty()) return false
        val r = store.obtain(
            key = rasterKey,
            onMiss = null,
            spec = PageRasterSpec(
                lines = lines,
                backgrounds = backgrounds,
                bgImages = bgImages,
                images = images,
                pageBg = pageBg,
                contentLeft = contentLeft,
                pageRectLeft = pageRectLeft,
                pageRectTop = pageRectTop,
                pageRight = pageRectRight,
                pageBottom = pageRectBottom,
                contentRevision = contentRevision,
                rasterScale = PAGE_RASTER_SCALE,
                renderConfigGeneration = rasterKey?.renderConfigGeneration ?: SkiaRenderConfig.generation,
            ),
        )
        if (r == null) {
            Logger.w("Orilumn.Desktop", "preraster FAILED n=${lines.size} imgs=${images.size}")
            return false
        }
        val (pages, bytes) = store.stats()
        Logger.w(
            "Orilumn.Desktop",
            "preraster n=${lines.size} imgs=${images.size} ${r.rasterMs}ms hit=${r.cacheHit} " +
                "pool=$pages/${bytes / 1024 / 1024}MB",
        )
        return true
    }
}