package orilumn.reader.ui.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.engine.skia.DecodedImage
import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.engine.skia.PageBackground
import orilumn.reader.engine.skia.PageImage
import orilumn.reader.engine.skia.projectDecor

/**
 * 跨页缓存键（稳定身份，与几何无关）：同图跨页 `yTop/widthPx` 不同也命中。
 *
 * 键里刻意**不含几何**：插图在两页上可能尺寸/位置不同，但那是同一次解码，
 * 按几何分键会让同一张图重复解码、内存翻倍。
 */
internal fun imgKeyOf(img: PageImage): String = "${img.chapterHref}|${img.src}|${img.widthPx}"

/** 背景图缓存键。 */
internal fun bgKeyOf(href: String, src: String): String = "$href|$src"

/** 缺图重试次数上限（每个页身份；解码失败不无限重试）。 */
private const val IMAGE_RETRIES = 3

/** 缺图重试退避基数（ms，第 n 次等 n×该值）。给「图还没落盘/装载中」留出时间。 */
private const val IMAGE_RETRY_DELAY_MS = 400L

/**
 * 一页的绘制输入（用户层）：行窗口 + 插图 + 背景 + 页身份键。
 *
 * 抽它出来是为了 P1 的双页渲染——跟手滑动期间要同时持有**当前页与目标页**两套内容，
 * 而这在 P1 之前是不可能的：`ReaderScreen` 里 `pos → 页内容` 整段只对当前 `openPos`
 * 算一次，翻页又是 UP 时才换 `openPos`。数据结构与绘制路径都不变，只是把「对某个 pos
 * 求值」变成可复用的纯函数步骤（见 [rememberPageContent]）。
 *
 * 逐字段对应原 `ReaderScreen` 内联的那几段，语义与 remember 键**一字不改**
 * （本步是纯重构，验收线是像素全等——见设计文档 §11.1 第 2 步）。
 *
 * **[Immutable] + `data class`**：给 `ReaderPageCanvas` 当唯一内容入参用。Compose 的
 * 强跳过只能按实例比不稳定参数，而本类每次重组都会新建实例 ⇒ 不标不可变、不给值相等，
 * 画布每帧都无法跳过（每帧重走 drawLines）。标不可变后按值比较，字段多是 remember
 * 出来的同一实例，比较是廉价的短路相等。
 */
@Immutable
data class PageContent(
    val lines: List<DrawLine>?,
    val pageImages: List<PageImage>?,
    val imageBitmaps: Map<PageImage, DecodedImage>,
    val pageBackgrounds: List<PageBackground>?,
    val bgImages: Map<String, DecodedImage>,
    val rasterKey: PageRasterKey?,
    /**
     * 页首缺口（[ReaderHost.pageFrameLead]，px）：画布锚点 = `min(行, 图) - 本值`。
     * 进 `data class` 比较（同一 pos 恒同值，翻页即变），栅格键不含它——它由 pos 唯一决定。
     */
    val pageFrameLead: Int = 0,
)

/**
 * 对**任意** [pos] 求一页的绘制输入（commonMain）。
 *
 * 为什么是 `@Composable`：插图/背景图的解码是异步的（`LaunchedEffect` + 并发 `async`），
 * 首帧只有几何、位图后到。把它藏进一个 composable 后，调用方不必知道「哪些字段是同步的、
 * 哪些会晚一帧」，也不会漏抄 `remember` 键——这类漏抄的后果是静默的旧像素。
 *
 * @param pageWidthPx/pageHeightPx 栅格尺寸（**整页**，含页边距），进 [PageRasterKey]：
 *   视口变了像素就得重画。
 */
@Composable
fun rememberPageContent(
    host: ReaderHost,
    pos: ReaderPos?,
    contentRevision: Int,
    hostRevision: Int,
    /** 渲染配置代次（[orilumn.reader.engine.skia.SkiaRenderConfig.generation]）：进页栅格键。 */
    renderConfigGeneration: Long,
    pageWidthPx: Int,
    pageHeightPx: Int,
    bgColor: Int,
    inkColor: Int,
    imgCache: PageImageCache<DecodedImage>,
    bgCache: PageImageCache<DecodedImage>,
    /**
     * **这一页所属章**的标注（`AnnotationState.annotationsFor(pos.chapter).orEmpty()`）。
     * 只有 `pos.chapter == annotationChapter` 时才投影：区间是章内偏移，
     * 拿别章的列表去投会画到错字上（宁缺勿串）。
     */
    annotations: List<Annotation> = emptyList(),
    annotationChapter: Int = -1,
    /** 装饰修订号（增删改 +1），与标注列表一起作为投影的刷新键。 */
    decorRevision: Int = 0,
): PageContent? {
    val currentHost by rememberUpdatedState(host)
    // 不用 `if (pos == null) return null` 提前返回：那样 remember 的调用次数会随 pos
    // 摆动而变（Compose 允许条件 composable，但两个调用点共用本页时极易记错槽）。
    // 这里让 pos 可空贯穿始终，返回值末尾再判 null。

    // 行与审阅痕迹**必须同一次读取、同一组键**：两者分属不同坐标空间，错一拍就会画出
    // 「有 ¶ 却没上色」的中间帧——进出审阅模式时先看到黑 ¶、下一帧才变红绿或消失，
    // 就是引擎已换空间、而 UI 的痕迹表还停在旧一拍。快照缓存住这一对，等 pos / 版式号
    // 一起变时再整体刷新，任何中间重组都只会拿到一套自洽的「文字 + 痕迹」。
    val pageSnapshot = remember(pos, contentRevision, hostRevision) {
        pos?.let { p ->
            // 先取行：痕迹是否可用取决于本章是否真的套上了审阅空间，而那是版式建好后才成立的。
            currentHost.pageLines(p) to currentHost.reviewMarks(p.chapter)
        }
    }
    val rawLines = pageSnapshot?.first
    val reviewMarks = pageSnapshot?.second.orEmpty()
    // 标注投影（D-19 / §5.1）：先按章过滤，再把章内区间合进每一行；`DrawLine` 值变即
    // 触发栅格指纹失效，不需要额外动 contentRevision。投影在引擎里做（LineAligner 是 internal），
    // 这里只负责取内存态并调用纯函数。
    val activeAnnotations =
        if (pos != null && pos.chapter == annotationChapter) annotations else emptyList()
    val decorRanges = remember(activeAnnotations, decorRevision, reviewMarks) {
        if (reviewMarks.isEmpty()) {
            annotationDecorRanges(activeAnnotations)
        } else {
            annotationDecorRanges(activeAnnotations) + reviewDecorRanges(reviewMarks)
        }
    }
    val lines = remember(rawLines, decorRanges, pos?.chapter) {
        rawLines?.let { projectDecor(it, pos?.chapter ?: 0, decorRanges) }
    }
    // 盒背景/边框：与行同一切片口径，画布内画在文字之下（翻页即随 pos 刷新）。
    val pageBackgrounds = remember(pos, contentRevision, hostRevision) {
        pos?.let { runCatching { currentHost.pageBackgrounds(it) }.getOrNull() }
    }
    // 插图几何与位图：几何同步取（廉价）；位图跨页 LRU 缓存（`imgCache`，与几何无关的
    // 稳定身份为键），回访页首帧即有图；未命中才异步解码入库。翻页不再清空旧图。
    val pageImages = remember(pos, contentRevision, hostRevision) {
        pos?.let { runCatching { currentHost.pageImages(it) }.getOrNull() }
    }
    var imageBitmaps by remember(pos, contentRevision, hostRevision) {
        mutableStateOf(pageImages
            ?.mapNotNull { img -> imgCache.get(imgKeyOf(img))?.let { img to it } }
            ?.toMap(LinkedHashMap()) ?: emptyMap())
    }
    // 缺图重试：解码返回 null（图还没就绪 / 一次读失败）时 effect 的键不变就不会再跑，
    // 而栅格指纹随位图变化 ⇒ 灰占位会被缓存住，只有翻走再回来才好。这里给每个页身份
    // 有限次重试（退避递增），解码成功或到上限即停；键不变（同一页、同内容）才累计。
    var imageRetry by remember(pos, contentRevision, hostRevision, pageImages) { mutableStateOf(0) }
    LaunchedEffect(pos, contentRevision, hostRevision, pageImages, imageRetry) {
        if (imageRetry > 0) delay(IMAGE_RETRY_DELAY_MS * imageRetry)
        val imgs = pageImages?.takeIf { it.isNotEmpty() } ?: run {
            imageBitmaps = emptyMap()
            return@LaunchedEffect
        }
        val missing = imgs.filter { imgCache.get(imgKeyOf(it)) == null }
        if (missing.isEmpty()) {
            // 全命中：首帧已由上面的 remember 直接摆出，无灰闪、无重组。
            val full = imgs.mapNotNull { img -> imgCache.get(imgKeyOf(img))?.let { img to it } }
                .toMap(LinkedHashMap(imgs.size))
            if (full != imageBitmaps) imageBitmaps = full
            return@LaunchedEffect
        }
        // 并行解码（摄影类一页多图时串行要几秒，全程灰块）：每图一个 async，
        // 先全部并发再统一收敛，避免逐张 setState 反复重组。
        val deferred = missing.map { img ->
            async {
                img to runCatching { currentHost.loadPageImage(img) }.getOrNull()
            }
        }
        // 整批 putAll（不是逐条 put）：同一页的多图必须一起留下，否则后一条会把前一条
        // （同页仍在用）淘汰掉 ⇒ 同页只画得出一张图（见 PageImageCache.putAll）。
        imgCache.putAll(deferred.awaitAll().mapNotNull { (img, bmp) -> bmp?.let { imgKeyOf(img) to it } })
        imageBitmaps = imgs.mapNotNull { img -> imgCache.get(imgKeyOf(img))?.let { img to it } }
            .toMap(LinkedHashMap(imgs.size))
        // 仍有缺图 ⇒ 退避重取（上限 IMAGE_RETRIES）；成功了就停在当前位图。
        if (imgs.any { imgCache.get(imgKeyOf(it)) == null } && imageRetry < IMAGE_RETRIES) imageRetry++
    }

    // P3-b 背景图：按 url 跨页缓存（同上）；失败项直接缺席（該幅只留底色），不入库。
    // 首帧与插图同口径：**先按缓存直接摆出**。初始成空表时，回访页（翻回去/动画结束）会先
    // 按纯底色栅格一帧，等下面的 effect 把缓存里的位图塞进来再整页重栅格 —— 屏幕上就是
    // 「先出现背景色，随后才盖上底图」，而预栅格那条路（直接读缓存）此刻还因指纹不等而打不中。
    var bgImages by remember(pos, contentRevision, hostRevision) {
        mutableStateOf(
            pageBackgrounds?.mapNotNull { bg ->
                bg.bgSrc?.takeIf { it.isNotBlank() }?.let { bg.bgChapterHref to it }
            }?.distinct()?.mapNotNull { ref ->
                bgCache.get(bgKeyOf(ref.first, ref.second))?.let { bgKeyOf(ref.first, ref.second) to it }
            }?.toMap(LinkedHashMap()) ?: emptyMap(),
        )
    }
    var bgRetry by remember(pos, contentRevision, hostRevision, pageBackgrounds) { mutableStateOf(0) }
    LaunchedEffect(pos, contentRevision, hostRevision, pageBackgrounds, bgRetry) {
        if (bgRetry > 0) delay(IMAGE_RETRY_DELAY_MS * bgRetry)
        val refs = pageBackgrounds?.mapNotNull { bg ->
            bg.bgSrc?.takeIf { it.isNotBlank() }?.let { bg.bgChapterHref to it }
        }?.distinct().orEmpty()
        if (refs.isEmpty()) {
            bgImages = emptyMap()
            return@LaunchedEffect
        }
        val cached = refs.mapNotNull { ref ->
            bgCache.get(bgKeyOf(ref.first, ref.second))?.let { bgKeyOf(ref.first, ref.second) to it }
        }.toMap(LinkedHashMap(refs.size))
        val missing = refs.filter { bgCache.get(bgKeyOf(it.first, it.second)) == null }
        if (missing.isEmpty()) {
            if (cached != bgImages) bgImages = cached
            return@LaunchedEffect
        }
        val deferred = missing.map { ref ->
            async {
                bgKeyOf(ref.first, ref.second) to runCatching {
                    currentHost.loadBackgroundImage(ref.first, ref.second)
                }.getOrNull()
            }
        }
        // 整批 putAll：同页多背景图必须一起留下（见 PageImageCache.putAll）。
        bgCache.putAll(deferred.awaitAll().mapNotNull { (key, bmp) -> bmp?.let { key to it } })
        bgImages = refs.mapNotNull { ref -> bgCache.get(bgKeyOf(ref.first, ref.second))?.let { bgKeyOf(ref.first, ref.second) to it } }
            .toMap(LinkedHashMap(refs.size))
        if (refs.any { bgCache.get(bgKeyOf(it.first, it.second)) == null } && bgRetry < IMAGE_RETRIES) bgRetry++
    }

    // P0b 页身份键：页 + 视口 + 修订号 + 主题色 + 渲染配置代次 → 渲染器多页位图缓存的下标。
    // 少任何一项都会静默复用旧像素（视口变、字重变、换色、切覆盖率 LUT 都必须重画）。
    // 尺寸按**整页**记（含页边距），与 `PageRasterSpec` 的栅格尺寸同口径。
    val rasterKey = remember(
        pos, contentRevision, hostRevision, pageWidthPx, pageHeightPx, bgColor, inkColor, renderConfigGeneration,
    ) {
        pos?.let {
            PageRasterKey(
                chapter = it.chapter,
                charStart = it.slice.charStart,
                charEnd = it.slice.charEnd,
                widthPx = pageWidthPx,
                heightPx = pageHeightPx,
                contentRevision = contentRevision,
                bgColor = bgColor,
                inkColor = inkColor,
                renderConfigGeneration = renderConfigGeneration,
            )
        }
    }

    // 页首缺口：绘制帧顶相对本页首行行顶的距离（与分页预算同源的 `getPageFrameTop`）。
    // 取数同 [lines]（同一 pos + 修订号），失败/未实现回 0（= 旧口径，像素与修前一致）。
    val pageFrameLead = remember(pos, contentRevision, hostRevision) {
        pos?.let { runCatching { currentHost.pageFrameLead(it) }.getOrDefault(0) } ?: 0
    }

    if (pos == null) return null
    return PageContent(
        lines = lines,
        pageImages = pageImages,
        imageBitmaps = imageBitmaps,
        pageBackgrounds = pageBackgrounds,
        bgImages = bgImages,
        rasterKey = rasterKey,
        pageFrameLead = pageFrameLead,
    )
}

/**
 * 本页是否带书的**整页背景图**（`body` 的 `background-image` 传播到画布）。
 *
 * 页脚页码在**有整页背景图**的页上不画：页码落在这里会直接压在插图上看不清，也不该盖住
 * 作者排的整页画面。只有底色（无图）时照常显示页码。
 */
internal fun List<PageBackground>?.hasBookPageImage(): Boolean =
    this?.any { it.pageFill && !it.bgSrc.isNullOrBlank() } == true
