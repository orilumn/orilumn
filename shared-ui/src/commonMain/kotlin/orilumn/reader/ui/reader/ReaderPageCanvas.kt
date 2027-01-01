package orilumn.reader.ui.reader

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.TextMeasurer
import orilumn.reader.engine.skia.SkiaRenderConfig
import kotlin.math.roundToInt
/**
 * S28 阅读画布：「画布」平移——把 [ReaderHost.pageLines] 给出的行窗口经 [ReaderPageRenderer]
 *（平台缝：Desktop 用 skia Canvas / Android 用 skia 离屏，但都共 [orilumn.reader.engine.skia.LineWindowDrawer]
 * 断行与字体集合）画到 CMP Canvas 上，替换掉旧 Android `BodyPageView` 的 StaticLayout 渲染。
 *
 * 几何约定：宿主行是**章节绝对 Y**，本画布按窗口首行 ([ReaderMath.shiftToPageFrame]) 平移到内容区顶部，
 * 再落位到物理页坐标（[contentLeft/Top] 是版心位置）；[pageRectLeft/Top/Right/Bottom] 是**整页**
 * （含页边距）边界，窗口外行由裁剪丢弃。文字墨色以 [inkColor] 为准：行数据是 `remember(pos)` 锁死的，换主题色常常不触发
 * 重排版（分页键故意排除颜色），绘制时盖章是唯一与重排/缓存路径无关的落墨点；[DrawLine.inkColor]
 * 只做版式侧回退（旧直绘路径）。底色由 [pageBg] 打底（Android 离屏 surface / 桌面 Compose 背景同色）。
 *
 * 内容整体由一个 [PageContent] 持有（[Immutable] + 值相等）：早先拆成 `lines`/`pageImages`/
 * `imageBitmaps`/`pageBackgrounds`/`bgImages`/`rasterKey` 六个参数，列表/映射都是 Compose 眼里的
 * **不稳定**类型。强跳过虽能按实例比，但每次重组都新建的实例仍会拖累判断，且参数一多极易漏传；
 * 收成一个不可变值对象后，内容未变即整体跳过（`==` 短路到同一实例），翻页帧不再重走 drawLines。
 */
@Composable
internal fun ReaderPageCanvas(
    /** 一页的全部绘制输入（行窗口 + 插图几何/位图 + 盒背景 + 背景图 + 页身份键）。null = 空页。 */
    content: PageContent?,
    contentLeft: Float,
    contentTop: Float,
    pageRectLeft: Float,
    pageRectTop: Float,
    pageRectRight: Float,
    pageRectBottom: Float,
    pageBg: Int,
    /** 文本墨色（ARGB Int，调用方喂主题 fgColor）：逐帧盖章，与行数据的版式缓存无关。 */
    inkColor: Int = 0xFF000000.toInt(),
    modifier: Modifier = Modifier,
    /**
     * 版式版本号（`ReaderScreen.contentRevision` 同源）：
     * 字重这类"只换字形、不断行"的变更会产出与当前页结构完全相等的行数据，
     * 强跳过下相等即整棵跳过、零像素重画；此处用版本号做 key，
     * 推送即重建画布发射器、必重画（与数据是否相等无关）。
     */
    contentRevision: Int = 0,
    /**
     * 未命中、即将真正栅格化时回调一次（`线程调度原则.md` §5「唯一钩子」：
     * 栅格属总则第 1 档的「渲染」半边，必须与翻页同权抢占后台预排）。
     * 由 [ReaderScreen] 接宿主钩子；默认 null = 不抢占。
     */
    onMiss: (() -> Unit)? = null,
    /**
     * 渲染器（栅格 + 多页位图缓存的宿主）。默认在本组件位置 remember。
     *
     * 调用方**翻页双页时应显式传入同一个实例**：本组件在 current/target 两个
     * 组合位置各被调用一次，各自 remember 会得到两个渲染器、两个互不相通的
     * 页位图池（每池只养得起当前这一页，回翻必重栅格）。提到调用方一处
     * remember 后两页共用一池，才能真正挡住「翻回去又画一遍」。
     */
    renderer: ReaderPageRenderer? = null,
    /**
     * 页**覆盖层**（旁注 + 页码，用户层数据）：与页栅格分两张图，理由见 `PageOverlay.kt`。
     * null / 空 ⇒ 不画覆盖层。
     */
    overlay: PageOverlayContent? = null,
    /** 覆盖层栅格缓存（每个页槽一份，见 [rememberPageOverlayLayer]）。 */
    overlayLayer: PageOverlayLayer? = null,
    /**
     * 覆盖层栅格的尺寸（px）：**整页**，不是版心——旁注落在左右留白、页码落在下边距，
     * 都在版心之外（见 `PageOverlay.kt`）。0 = 退回版心大小（只画版心内的覆盖层）。
     */
    overlayWidthPx: Int = 0,
    overlayHeightPx: Int = 0,
    /** 覆盖层文字量/画同源用的尺子（`rememberTextMeasurer` 那一台）。 */
    overlayTextMeasurer: TextMeasurer? = null,
    /**
     * 本次真正画出来的两张图（页栅格 + 覆盖层，**同一帧、同一绘制相位**）：
     * 翻页卷曲层直接把它们当纹理，不再另截图（见 `curl/FlipCurlLayer.kt`）。
     * 是普通回调（不是 Compose 状态）：写在 draw 相位，读它的也在 draw 相位，不触重组。
     *
     * 交出去的是 [RasterTexture]（图 + 内容代数）：覆盖层那张位图会被原地重画
     * （见 `PageOverlayLayer`），光看实例判不出「像素换了」，下游贴图缓存必须按代数判废。
     */
    onImages: ((page: RasterTexture?, overlay: RasterTexture?) -> Unit)? = null,
    /**
     * 只生产纹理、不画到屏幕（翻页时目标槽专用）。
     *
     * 卷曲层的目标槽永远被当前槽或卷曲层盖住，但它必须**画一次**才能把页栅格与覆盖层
     * 发布给卷曲层。真画到屏幕等于把一张整页图传上 GPU（5K 下约 50ms + 覆盖层 50ms），
     * 白付。这里把画布换成一个 1×1 的离屏位图：渲染器照样返回整页位图、覆盖层照样生成，
     * 只是落笔被裁到 1 像素。
     */
    publishOnly: Boolean = false,
) {
    val localRenderer = rememberReaderPageRenderer()
    val renderer = renderer ?: localRenderer
    // 覆盖层贴图的画柄缓存：翻页动画一帧重画一次，桌面每帧重建纹理的代价见 [RasterDrawCache]。
    // 放在 key(contentRevision) 之外，图换了由缓存自己按实例判废。
    val overlayRaster = remember { RasterDrawCache() }
    // 只发布不显示时的落笔目标（1×1 离屏位图，见 [publishOnly]）。
    val publishOnlyCanvas = remember(publishOnly) {
        if (publishOnly) Canvas(ImageBitmap(1, 1)) else null
    }
    // 修订号 + 渲染配置代次版本化：只包画布发射器（渲染器实例保留在 key 之外，Android 离屏
    // surface 不重建、其页缓存另经 contentRevision 与渲染代次显式失效，见各 actual）。
    // 覆盖率 LUT 切换不改 contentRevision，靠渲染代次重建发射器让页栅格与覆盖层同时重画。
    val renderConfigGeneration = SkiaRenderConfig.generation
    key(contentRevision, renderConfigGeneration) {
    Canvas(modifier = modifier) {
        val list = content?.lines
        val imgs = content?.pageImages?.takeIf { it.isNotEmpty() }
        val rawBgs = content?.pageBackgrounds?.takeIf { it.isNotEmpty() }
        // 页面侧三类皆空 = 没有页栅格可画；但覆盖层（旁注/页码）可能还在，别一起丢掉。
        val noPage = list.isNullOrEmpty() && imgs == null && rawBgs == null
        // 章节绝对 Y → 页面坐标系：锚点取本页**行内容**（文本行、插图）最小者，再上抬页首缺口。
        // 替换块（img）不产出 DrawLine：纯图页、或插图单独占行（它比其后首个文本行更靠上）时，
        // 只取行最小值会让首图 dstTop 为负而跑到屏外，故行与图取最小。
        // 页首缺口（[PageContent.pageFrameLead]）与分页预算同源：帧顶 = 行顶 − 缺口，绘制必须
        // 从帧顶对齐，页首装饰（margin-top/border/padding）才画得全且末行不越栅格。
        // 盒背景/边框**不进锚点**：BoxDrawer 对本页内起止的箱子放宽到 border-box（可越出页带），
        // 那是装饰，页外部分由栅格（恰为 contentH）裁掉；若让它参与锚点，整页被重复下推。
        val lineMin = list?.takeIf { it.isNotEmpty() }?.minOf { it.yTop }
        val imgMin = imgs?.minOf { it.yTop }
        val anchorY = if (noPage) {
            null
        } else {
            ReaderMath.pageAnchorY(
                lineMin = lineMin,
                imgMin = imgMin,
                bgMin = rawBgs?.minOf { it.yTop },
                frameLead = content?.pageFrameLead ?: 0,
            )
        }
        val shift = (anchorY ?: contentTop.roundToInt()) - contentTop.roundToInt()
        // 盒背景/边框与文本同一 shift（章节绝对 Y → 页坐标），渲染器画在文字之下；
        // E11：裁剪区随背景/图同步平移（`shiftedBy` 单源）。
        val bgs = rawBgs?.map { it.shiftedBy(-shift) }.orEmpty()
        // P0a：插图与文本同一 shift 一并下沉进渲染器（整页一张位图，动画与静止同像素）。
        // 槽位**逐项保留**（含 decoded=null 的占位槽）——map 表达不了「有图未解出」，
        // 而那正是首帧常态；漏一个就是静默空白。
        val imageBitmaps = content?.imageBitmaps
        val slots = imgs?.map { PageImageSlot(it.shiftedBy(-shift), imageBitmaps?.get(it)) }
            .orEmpty()
        val frame = if (!list.isNullOrEmpty()) ReaderMath.shiftToPageFrame(list, shift) else emptyList()
        // 主题墨色盖章：行自带墨色只在“恰好重排过”时才新鲜，绘制时按当前主题统一覆盖，
        // 换色即时生效且不触发布局/分页缓存失效（键里本来就没有颜色）。
        val inked = if (frame.any { it.inkColor != inkColor }) {
            frame.map { if (it.inkColor != inkColor) it.copy(inkColor = inkColor) else it }
        } else {
            frame
        }
        val pageImage = if (anchorY == null) {
            null
        } else {
            renderer.drawLines(
                canvas = publishOnlyCanvas ?: drawContext.canvas,
                contentLeft = contentLeft,
                lines = inked,
                pageRectLeft = pageRectLeft,
                pageRectTop = pageRectTop,
                pageRectRight = pageRectRight,
                pageRectBottom = pageRectBottom,
                pageBg = pageBg,
                backgrounds = bgs,
                bgImages = content?.bgImages ?: emptyMap(),
                images = slots,
                contentRevision = contentRevision,
                rasterKey = content?.rasterKey,
                onMiss = onMiss,
            )
        }
        // 覆盖层：透明底整页图，画在页栅格之上。键含内容 + 尺寸 + 密度（改任一项都要重画）。
        val overlayTexture = if (overlay != null && overlayLayer != null &&
            overlayTextMeasurer != null && !overlay.isEmpty
        ) {
            val ow = if (overlayWidthPx > 0) overlayWidthPx else (pageRectRight - pageRectLeft).toInt()
            val oh = if (overlayHeightPx > 0) overlayHeightPx else (pageRectBottom - pageRectTop).toInt()
            overlayLayer.obtain(
                key = listOf(overlay, ow, oh, density),
                widthPx = ow,
                heightPx = oh,
                density = this,
                layoutDirection = layoutDirection,
            ) {
                drawPageOverlay(overlay, overlayTextMeasurer)
            }
        } else {
            null
        }
        if (overlayTexture != null && publishOnlyCanvas == null) {
            drawRasterCached(overlayRaster, overlayTexture, Offset.Zero)
        }
        onImages?.invoke(pageImage?.let { RasterTexture(it) }, overlayTexture)
    }
    }
}
