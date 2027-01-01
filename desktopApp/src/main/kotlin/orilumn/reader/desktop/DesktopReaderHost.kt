package orilumn.reader.desktop

import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.CalibreChapterSource
import orilumn.reader.data.book.BookReadingState
import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.data.epub.EpubResourceReader
import orilumn.reader.data.epub.TocItem
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.settings.BookSettings
import orilumn.reader.data.settings.BookSettingsStore
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.BookDocumentController
import orilumn.reader.engine.revision.InlineMarkup
import orilumn.reader.engine.revision.ReviewOverlay
import orilumn.reader.engine.revision.TableRowScope
import orilumn.reader.engine.revision.TextEditBlock
import orilumn.reader.engine.revision.TextEditPart
import orilumn.reader.engine.revision.TextEditPlan
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.ImageLoader
import orilumn.reader.engine.LinkTarget
import orilumn.reader.engine.NoteAnchorMetrics
import orilumn.reader.engine.NotePush
import orilumn.reader.engine.NoteSpec
import orilumn.reader.engine.paging.BookPageNumber
import orilumn.reader.engine.paging.PageSlice
import orilumn.reader.engine.skia.DecodedImage
import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.engine.skia.ImageCodec
import orilumn.reader.engine.skia.PageImage
import orilumn.reader.engine.text.TypographicProfile
import orilumn.reader.io.Logger
import orilumn.reader.ui.reader.ReaderHost
import orilumn.reader.ui.reader.ReaderPos
import orilumn.reader.ui.reader.ReviewMark
import orilumn.reader.ui.reader.TextEditOutcome
import orilumn.reader.ui.reader.TextRevisionDeleteOutcome
import orilumn.reader.ui.imageBitmapOf
import orilumn.reader.ui.reader.flattenTocItems
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import java.io.File

/**
 * S32 桌面阅读宿主：shared-ui [ReaderHost] 的 JVM 实现。
 *
 * C2-P3：与平板 [orilumn.reader.ui.reader.TabletReaderHost] 同构的薄壳 —— 翻页/跳读/
 * 增量编排/进度/存档全走共享 [BookDocumentController]（单编排宿主），本文件只剩
 * 平台接缝：zip 常驻打开、视口/分发器装配、书内字体预装、存档 map、图片解码。
 * 旧 584 行自研简化管线（单章整塑形 + 本地分页表复刻）已删除；后台 canonical/整书
 * 预排按同一优先级契约启用（F > 第一邻页 > 第二上页 > B1 > B2 > temp 预填 > P，
 * 全部由共享 `TaskScheduler` 排定；F 由 `findAdjacentPage` 调用线程同步塑形闭环，
 * 与平板同一语义）。
 */
class DesktopReaderHost(
    private val bookFile: String,
    private val bookId: Long,
    private val store: DesktopShelfStore,
    settings: ReaderSettings,
    private val density: Float,
    /** 全窗视口 px（控制器内部再减边距；与平板 `setViewport` 同语义，调用方传整窗，勿预减）。 */
    private val viewportW: Int,
    private val viewportH: Int,
    /** 打开锚点（章，章内字符）：目录跳转/设置重排的落位；null = 存档定位 → 章首。 */
    private val initialAnchor: Pair<Int, Int>? = null,
    /** 开书即进审阅视图（与平板同默认）：首屏直接按审阅空间排版，不必先排正常视图再切。 */
    private val initialReviewMode: Boolean = false,
    /** 分页表磁盘缓存根（与平板同一共享 Store/参数键/失效语义；null = 禁用）。 */
    private val cacheRoot: File? = null,
    /** 磁盘分页表构建号（与平板 versionCode 同职责：发版递增 → 旧构建的表统一失效；
     *  桌面无 versionCode，手动维护此常量，随发版递增）。 */
    private val diskCacheVersion: Int = DISK_CACHE_VERSION,
    /** F4b 共享字体库（用户字库 + 隐藏；`onDemandFonts` 追装与平板同式）。 */
    private val fontLibrary: orilumn.reader.data.font.FontLibrary,
    /** 本书私有设置存储（附件 settings 导入合并用）；null = 不导入设置。 */
    private val bookSettingsStore: BookSettingsStore? = null,
    /** 磁盘表落盘后定死本次生效排版；null = 不写全量快照。 */
    private val onPaginationTableWritten: ((Long) -> Unit)? = null,
) : ReaderHost {

    private var profile: TypographicProfile = run {
        // 渲染配置必须先于首次排版写入（宿主构造即可能开始后台分页）。
        orilumn.reader.engine.skia.SkiaRenderConfig.setTextCoverageLut(settings.textCoverageLut)
        orilumn.reader.engine.skia.SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(settings.songtiHorizontalEmboldenStrength)
        TypographicProfile.build(settings, density)
    }
    private val scopeJob = SupervisorJob()
    private val hostScope = CoroutineScope(scopeJob + Dispatchers.Default)
    private val ioScope = CoroutineScope(scopeJob + Dispatchers.IO)

    /** zip 常驻打开（控制器解析/取字节/字体全走它；[close] 时关闭）。 */
    private val reader: EpubResourceReader = ZipEpubResourceReader(bookFile)

    /** 全书页码数据的代际（Compose 快照状态；后台线程写、组合期读，快照系统负责可见性与重组）。
     *  声明在 controller 之前：controller 构造时就挂回调（回调体运行在之后，顺序只是让依赖关系直白）。 */
    private var pageNumberTick by mutableIntStateOf(0)

    private val controller = BookDocumentController(
        reader = reader,
        layouter = BoxChapterLayouter(imageLoader = ImageLoader(reader)),
        profile = profile,
        logTag = "Orilumn.Desktop",
        scope = hostScope,
        imageLoader = ImageLoader(reader),
        // 调度重构：应用级共享队列（排版 + 系统级字体扫描同池，抢占才有意义）。
        sharedScheduler = orilumn.reader.engine.AppTaskScheduler.scheduler,
    ).also {
        it.cacheRoot = cacheRoot?.absolutePath?.toPath()
        it.diskCacheVersion = diskCacheVersion
        it.setViewport(viewportW.coerceAtLeast(16), viewportH.coerceAtLeast(16))
        // 正文修订（与平板同一共享表）：开书整本读一次，章树载入与缓存失效都以它为准。
        it.textRevisionStore = store
        // F4b：用户字库追装（与平板 `topUpSkiaFonts` 同式；桌面无系统衬线补装，
        // CoreText 经系统集合自行回退）；书内字体见 `onBookFonts`。
        it.onDemandFonts = { demand -> topUpSkiaFonts(demand) }
        it.onBookFonts = { fonts -> syncBookFonts(fonts) }
        // 全书页码代际（见 [pageNumberRevision]）：引擎后台补齐章页数时推一拍。
        it.onPageCountsChanged = { pageNumberTick++ }
        it.onPaginationTableWritten = onPaginationTableWritten
    }

    private var opened = false
    private var openedAtCover = true

    /**
     * P2 读回：开书时缓存的附件条目（内存）。
     *
     * 进章时阅读面逐章核对导入笔记的区间（可行性分析 §3.2.1）：章内容指纹不符时重定位。
     * 无附件的书恒为空——进章核对零开销。
     */
    private var attachmentEntries: List<orilumn.reader.data.epub.ParsedAnnotationEntry> = emptyList()

    /** P4-4：Calibre 导入的引擎侧定位（原书空间、无批注标记口径）；只读互通，绝不回写。 */
    private val calibreSource = object : CalibreChapterSource {
        override suspend fun resolveHighlight(chapter: Int, startCfi: String?, endCfi: String?, text: String?): IntRange? =
            controller.resolveCalibreHighlight(chapter, startCfi, endCfi, text)

        override suspend fun projectionText(chapter: Int): String? = controller.calibreChapterProjection(chapter)
    }

    /** 开屏预装的书内字体全集（与用户面同池；`onBookFonts` 合并后比较，无变化即 false）。 */
    private var bookFontEntries: List<orilumn.reader.engine.skia.SkiaFontPool.EmbeddedFont> = emptyList()

    /** 装池签名（`FontPoolSync` 两段式：命中即翻页零 IO；有加载失败的不记名，下次重试）。 */
    private var lastPoolFaceSig: String? = null

    /**
     * 旁注字体要装进共用池的「族名 → 字重」（`noteFontPoolExtra`）。
     *
     * 旁注只作用于覆盖层、不进版式，但字形从共用池取：随 profile 一起更新，
     * 每次装池都带上，换批注字体后池里才有那个族。
     */
    private var noteFontExtra: Map<String, Int> =
        orilumn.reader.data.font.noteFontPoolExtra(settings.noteFont, settings.noteFontWeight)

    /** 目录（面板用；open() 后就绪）。 */
    val toc: List<TocItem> get() = controller.toc()

    // ---- ReaderHost ----

    override fun title(): String = controller.title()

    /** 第 1 档「渲染」半边的抢占钩子（见 `ReaderHost.onRasterMiss`）。 */
    override fun onRasterMiss() = controller.onForegroundRaster()

    override fun unitTitle(chapter: Int): String {
        val unit = controller.unitAt(chapter) ?: return ""
        return unit.title
            .ifEmpty { unit.hrefName.substringAfterLast('/').substringBefore('#').ifEmpty { "第 ${chapter + 1} 章" } }
    }

    override fun pageCount(chapter: Int): Int = controller.unitAt(chapter)?.pageSlices?.size ?: 0

    override fun bookPageNumber(pos: ReaderPos): BookPageNumber? =
        controller.bookPageNumber(pos.chapter, pos.slice)

    override fun chapterStartPages(): IntArray = controller.chapterStartPages()

    override fun tocItemStartPages(): IntArray = controller.tocItemStartPages()

    override fun pageNumberRevision(): Int = pageNumberTick

    override fun tocIndex(chapter: Int): Int {
        flatToc().indexOfFirst { it.index == chapter }.takeIf { it >= 0 }?.let { return it }
        return chapter
    }

    /** 当页标题 id 集合（目录抽屉定位当前项用；只读透传，与平板直调控制器同口径，用户层）。 */
    fun currentPageFragmentIds(chapter: Int, charStart: Int, charEnd: Int): Set<String> =
        controller.currentPageFragmentIds(chapter, charStart, charEnd)

    override suspend fun open(): ReaderPos? = openInternal(null)

    override suspend fun openPrepared(beforeLocate: suspend (chapter: Int) -> Unit): ReaderPos? =
        openInternal(beforeLocate)

    private suspend fun openInternal(beforeLocate: (suspend (chapter: Int) -> Unit)?): ReaderPos? =
        withContext(Dispatchers.Default) {
        if (!opened) {
            // P2 读回：开书先对账书内笔记（其他设备的笔记合并进本地）；失败不阻塞开书。
            // 附件条目缓存下来：进章时逐章核对导入笔记的区间（可行性分析 §3.2.1）。
            runCatching {
                store.importAnnotationsFromAttachment(bookId, reader, bookSettingsStore)
            }.getOrNull()?.let { attachmentEntries = it.entries }
            val savedLoc = store.loadProgress(bookId)
            val saved = savedLoc?.let { loc ->
                BookReadingState(
                    bookId = bookId,
                    chapter = loc.chapter,
                    locator = orilumn.reader.data.read.ReadingLocatorCodec.encode(
                        loc.chapter,
                        loc.char,
                        loc.atCover,
                    ),
                )
            }
            if (!controller.open(bookId, saved, reviewMode = initialReviewMode)) return@withContext null
            // P4-4 Calibre 互通：书内 Calibre 批注落入本地库（只读、绝不回写）；失败不阻塞开书。
            runCatching { store.importCalibreAnnotations(bookId, reader, calibreSource) }
            // 首排前给阅读面一次备好落位章标注/嵌入表的机会（读回、导入都已完成）。
            beforeLocate?.invoke(initialAnchor?.first ?: controller.startChapter)
            // 后台 canonical/整书预排（与平板同一分发器划分；落位不等它）。
            // 书内字体不预装：整形前 `onBookFonts` 回调给字节（与平板同式，首绘即对）。
            // 注：open 后默认 prewarm 恒跳过落位章（open 同步塑形，一次为准），此处不再调用。
            // R7: open-book B2 dispatch（epoch 去重；defer 门控在内）——远章不等改参即排（与平板同序）。
            controller.requestWholeBookRelayout()
            openedAtCover = (savedLoc == null || savedLoc.atCover)
            opened = true
        } else if (beforeLocate != null) {
            beforeLocate(initialAnchor?.first ?: controller.startChapter)
        }
        val anchor = initialAnchor
        if (anchor != null) {
            (landAnchor(anchor.first, anchor.second)
                ?: controller.locateStart()?.let { ReaderPos(it.first, it.second, atCover = openedAtCover) })?.let { landing ->
                // 落位即存档：一次性锚点就此转正，后续重建回退到存档定位。
                ioScope.launch {
                    store.saveProgress(
                        bookId,
                        ReadingLocator(
                            landing.chapter,
                            controller.originalOffset(landing.chapter, landing.slice.charStart),
                            atCover = false,
                        ),
                    )
                }
                return@withContext ReaderPos(landing.chapter, landing.slice, atCover = false)
            }
        }
        controller.locateStart()?.let { ReaderPos(it.first, it.second, atCover = openedAtCover) }
    }

    override suspend fun adjacent(pos: ReaderPos, direction: Int): ReaderPos? = withContext(Dispatchers.Default) {
        controller.findAdjacentPage(pos.chapter, pos.slice, direction)?.let { ReaderPos(it.first, it.second, atCover = false) }
    }

    /** 只读邻页查询：预栅格专用，**不推进指针、不抢占后台**（见 [ReaderHost.peekAdjacent]）。 */
    override suspend fun peekAdjacent(pos: ReaderPos, direction: Int): ReaderPos? = withContext(Dispatchers.Default) {
        controller.peekAdjacentPage(pos.chapter, pos.slice, direction)?.let { ReaderPos(it.first, it.second, atCover = false) }
    }

    override suspend fun neighborChapterStart(chapter: Int, direction: Int): ReaderPos? =
        withContext(Dispatchers.Default) {
            controller.finalizeOnLeave(chapter)
            controller.neighborChapterStart(chapter, direction)?.let { ReaderPos(it.first, it.second, atCover = false) }
        }

    override suspend fun pageAtFraction(fraction: Double): ReaderPos? = withContext(Dispatchers.Default) {
        val from = controller.locateStart()?.first ?: 0
        controller.finalizeOnLeave(from)
        controller.pageAtFraction(fraction)?.let { ReaderPos(it.first, it.second, atCover = false) }
    }

    override suspend fun chapterStart(index: Int): ReaderPos? = withContext(Dispatchers.Default) {
        val from = controller.locateStart()?.first ?: 0
        controller.finalizeOnLeave(from)
        controller.openChapterStart(index)?.let { ReaderPos(it.first, it.second, atCover = false) }
    }

    /** 目录跳转（含子章节 fragment；与平板 `jumpToToc` 同口径，经 engine `openTocItem` 落位）。 */
    suspend fun tocItem(index: Int, fragment: String?): ReaderPos? = withContext(Dispatchers.Default) {
        val from = controller.locateStart()?.first ?: 0
        controller.finalizeOnLeave(from)
        controller.openTocItem(index, fragment)?.let { ReaderPos(it.first, it.second, atCover = false) }
    }

    /** 标注清单跳转：落到包含该标注起点的页（与目录跳转同口径，经控制器 [BookDocumentController.openAtChar]）。 */
    suspend fun jumpToChar(chapter: Int, charOffset: Int): ReaderPos? = withContext(Dispatchers.Default) {
        val from = controller.locateStart()?.first ?: chapter
        controller.finalizeOnLeave(from)
        // 标注清单的锚点是原书空间；落位要的是渲染空间。
        controller.openAtChar(chapter, controller.renderedOffset(chapter, charOffset))
            ?.let { ReaderPos(it.first, it.second, atCover = false) }
    }

    override fun originalRangeOf(chapter: Int, start: Int, endExclusive: Int): IntRange =
        controller.originalRange(chapter, start, endExclusive)

    override fun renderedRangeOf(chapter: Int, start: Int, endExclusive: Int): IntRange =
        controller.renderedRange(chapter, start, endExclusive)

    /** 点按嵌入批注文字开卡用：这一展示偏移属于哪条批注。 */
    override fun noteKeyAt(chapter: Int, displayOffset: Int): Long? =
        controller.noteKeyAtDisplay(chapter, displayOffset)

    override fun noteAnchorMetrics(chapter: Int, start: Int, endExclusive: Int): NoteAnchorMetrics? =
        controller.noteAnchorMetrics(chapter, start, endExclusive)

    /** 选区上的行内结构（渲染空间，相对选区起点）：卡片回显标记文字用。 */
    override fun textEditSpans(chapter: Int, start: Int, endExclusive: Int): List<InlineMarkup.StyleSpan>? =
        controller.textEditSpans(chapter, start, endExclusive)

    /** 修订**原来**盖着的行内结构（卡片判「新写的标记」用，与审阅痕迹同源）。 */
    override fun textRevisionOriginalSpans(chapter: Int, revisionId: Long): List<InlineMarkup.StyleSpan>? =
        controller.textRevisionOriginalSpans(chapter, revisionId)

    /** 一条修订在审阅空间里的样子（修订清单行摘要，与审阅视图同一份数据）。 */
    override fun textRevisionReviewExcerpt(
        chapter: Int,
        revisionId: Long,
    ): ReviewOverlay.Excerpt? = controller.reviewExcerptOf(chapter, revisionId)

    /** 选区涉及的各块（卡片每行的块标记用）。 */
    override fun textEditBlocks(chapter: Int, start: Int, endExclusive: Int): List<TextEditBlock>? =
        controller.textEditBlocks(chapter, start, endExclusive)

    /** 审阅视图里拖选改过的表格中的某几行：卡片只列这几行（见 [TableRowScope]）。 */
    override fun tableRowScope(chapter: Int, revisionId: Long, start: Int, endExclusive: Int): TableRowScope? =
        controller.tableRowScope(chapter, revisionId, start, endExclusive)

    override suspend fun commitTextEdit(
        chapter: Int,
        start: Int,
        endExclusive: Int,
        text: String,
        styles: List<InlineMarkup.StyleSpan>?,
        currentPage: ReaderPos?,
        blocks: List<InlineMarkup.Segment>?,
        rowScope: TableRowScope?,
    ): TextEditOutcome = withContext(Dispatchers.Default) {
        applyTextPlan(
            chapter = chapter,
            plan = controller.planTextEdit(chapter, start, endExclusive, text, styles, blocks, rowScope),
            changeOldStart = start,
            changeOldEndExclusive = endExclusive,
            currentPage = currentPage,
        )
    }

    /** 审阅视图里表格和别的文字一起选：逐段规划，一次落库、一次重排（见 `TextEditPart`）。 */
    override suspend fun commitTextEdits(
        chapter: Int,
        parts: List<TextEditPart>,
        currentPage: ReaderPos?,
    ): TextEditOutcome = withContext(Dispatchers.Default) {
        applyTextPlan(
            chapter = chapter,
            plan = controller.planTextEditParts(chapter, parts),
            changeOldStart = parts.minOfOrNull { it.start } ?: 0,
            changeOldEndExclusive = parts.maxOfOrNull { it.endExclusive } ?: 0,
            currentPage = currentPage,
        )
    }

    /** 计划 → 一个事务落库 → 重读修订 → 只作废本章 → 重新载入重放并落位。 */
    private suspend fun applyTextPlan(
        chapter: Int,
        plan: TextEditPlan,
        changeOldStart: Int,
        changeOldEndExclusive: Int,
        currentPage: ReaderPos?,
    ): TextEditOutcome {
        when (plan) {
            is TextEditPlan.Rejected -> return TextEditOutcome.Rejected(plan.reason)
            is TextEditPlan.Ready -> {
                if (plan.noop) {
                    return TextEditOutcome.Success(null, plan.renderedStart, plan.renderedEndExclusive)
                }
                // 改前页首（坐标用**旧**修订表算）：改完按同一处内容落位，不按「改到哪儿」落位。
                val anchor = currentPageAnchor(chapter, currentPage)
                val saved = runCatching {
                    store.replaceTextRevisions(plan.deletedIds, plan.inserted)
                }.getOrNull()
                if (saved == null || (plan.inserted.isNotEmpty() && saved.size != plan.inserted.size)) {
                    return TextEditOutcome.Failed("保存失败")
                }
                controller.reloadTextRevisions()
                val pos = if (anchor != null) {
                    controller.reflowAfterContentChange(
                        chapter = chapter,
                        prevPageCharStart = anchor.first,
                        prevPageOriginalStart = anchor.second,
                        changeOldStart = changeOldStart,
                        changeOldEndExclusive = changeOldEndExclusive,
                        // 换了块形态（段落 ⇄ 标题 / 引用 / 列表 / 代码块）或改了整张表的行 / 列：
                        // 同样的文字会排成不同的行数，「页界没变」快路径按形态猜不准，一律正式重排。
                        structureChanged = plan.inserted.any { r ->
                            r.blockKinds.any { it.isNotEmpty() } ||
                                r.editedBlocks.firstOrNull()?.startsWith("T") == true
                        },
                    ) ?: reflowFallback(chapter, anchor.second)
                    ?: return TextEditOutcome.Failed("重排失败")
                } else {
                    controller.invalidateChapterContent(chapter)
                    runCatching { controller.openAtChar(chapter, plan.renderedStart) }.getOrNull()
                        ?: return TextEditOutcome.Failed("重排失败")
                }
                // 本章页数变了：页脚页码 / 目录页码跟着刷新（页码清单已在本章作废）。
                pageNumberTick++
                return TextEditOutcome.Success(
                    ReaderPos(pos.first, pos.second, atCover = false),
                    plan.renderedStart,
                    plan.renderedEndExclusive,
                )
            }
        }
    }

    /**
     * 删除一条正文修订（修订清单行左滑删除）：落库 → 重读修订 → 只作废该章。
     * 删的是当前阅读章时按**删除前的当前页首**重新落位，并把新落位交给阅读面；别的章不动当前页。
     */
    override suspend fun deleteTextRevision(
        revision: TextRevision,
        currentPage: ReaderPos?,
    ): TextRevisionDeleteOutcome =
        withContext(Dispatchers.Default) {
            // 先记当前页首（**原书**空间）：删除后按同一处内容重新落位，不把读者拽到清单行处。
            val anchor = currentPageAnchor(revision.chapter, currentPage)
            // 被删的那条修订在**旧**渲染空间占的区间（判「改掉的是不是只在当前页之内」）。
            val changeRange = controller.textRevisionRange(revision.chapter, revision)
            val removed = runCatching { store.deleteTextRevision(revision.id) }.isSuccess
            if (!removed) return@withContext TextRevisionDeleteOutcome.Failed
            controller.reloadTextRevisions()
            // 本章页数可能变了：页脚 / 目录页码跟着刷新。
            pageNumberTick++
            val pos = if (anchor != null) {
                val landed = controller.reflowAfterContentChange(
                    chapter = revision.chapter,
                    prevPageCharStart = anchor.first,
                    prevPageOriginalStart = anchor.second,
                    changeOldStart = changeRange.first,
                    changeOldEndExclusive = changeRange.last + 1,
                ) ?: reflowFallback(revision.chapter, anchor.second)
                landed?.let { ReaderPos(it.first, it.second, atCover = false) }
            } else {
                // 删的是别的章：只作废它的缓存，眼前这一页不动。
                controller.invalidateChapterContent(revision.chapter)
                null
            }
            TextRevisionDeleteOutcome.Success(pos)
        }

    /**
     * 正式重排失败（解析/排版没起来）时兜底：按改前页首对应的**原书偏移**重新落位。
     * 内容缓存已被重排清掉，若就此返回 null，阅读面会拿着没有版式的旧页去画——整页空白且不自愈。
     */
    private suspend fun reflowFallback(chapter: Int, originalOffset: Int): Pair<Int, PageSlice>? =
        runCatching {
            controller.openAtChar(chapter, controller.renderedOffset(chapter, originalOffset))
        }.getOrNull()

    /**
     * 改前当前页的落位锚点：([旧渲染空间页首], [同一处的原书坐标])。
     *
     * **当前页由调用方传入**：`locateStart` 是开书锚点，读者翻走以后仍停在开书那一章，
     * 用它判「在不在这一章」会把当前章的锚点误判成 null，只作废不重排 → 整页空白。
     * 旧调用方不传时仍退回开书锚点，保持兼容。
     */
    private suspend fun currentPageAnchor(chapter: Int, currentPage: ReaderPos?): Pair<Int, Int>? {
        val slice = if (currentPage != null) {
            if (currentPage.chapter != chapter) return null
            currentPage.slice
        } else {
            val (ch, page) = runCatching { controller.locateStart() }.getOrNull() ?: return null
            if (ch != chapter) return null
            page
        }
        return slice.charStart to controller.originalOffset(chapter, slice.charStart)
    }

    /** P4-c2u: 点按命中的链接查表（控制器轻路径样式化区间，同步廉价）。 */
    override fun linkTargetAt(chapter: Int, charOffset: Int): LinkTarget? =
        controller.linkTargetAt(chapter, charOffset)

    /** P4-c2u: 跟随书内链接（离开当前章先 finalizeOnLeave，与目录跳转同口径）。 */
    override suspend fun openLink(target: LinkTarget.InBook): ReaderPos? = withContext(Dispatchers.Default) {
        val from = controller.locateStart()?.first ?: target.chapterIndex
        controller.finalizeOnLeave(from)
        controller.openLinkTarget(target)?.let { ReaderPos(it.first, it.second, atCover = false) }
    }

    override suspend fun footnoteAt(
        chapter: Int,
        charOffset: Int,
    ): orilumn.reader.engine.FootnoteContent? = withContext(Dispatchers.Default) {
        controller.footnoteAt(chapter, charOffset)
    }

    override fun pageProgress(pos: ReaderPos): Double = controller.pageProgress(pos.chapter, pos.slice)

    override fun bookPageNumberAtFraction(fraction: Double): Int? =
        controller.bookPageNumberAtFraction(fraction)

    /** 全书封面（ covers/ 私有缓存；无/失败回 null）。 */
    override suspend fun coverImage(): ImageBitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val ref = store.getEntry(bookId)?.coverPath ?: return@runCatching null
            val bytes = File(ref).takeIf { it.isFile }?.readBytes() ?: return@runCatching null
            orilumn.reader.ui.imageBitmapOf(bytes)
        }.getOrNull()
    }

    /** 全书第一内容页（**导航**：openChapterStart 落位 + 逐出远章；
     *  封面页内前进翻页用。判定书首请用 [firstContentChapter]）。
     *  [textOnly]：从封面进正文要的是首个**正文章**，不能停在卷首的整页插图。 */
    override suspend fun bookStart(): ReaderPos? = withContext(Dispatchers.Default) {
        controller.openChapterStart(0, textOnly = true)?.let { ReaderPos(it.first, it.second, atCover = false) }
    }

    /** 首章正文号（纯查询懒解析转发；无导航副作用，见 ReaderHost.firstContentChapter）。 */
    override suspend fun firstContentChapter(): Int? = withContext(Dispatchers.Default) {
        controller.firstContentChapter()
    }

    override fun pageLines(pos: ReaderPos): List<DrawLine>? = controller.pageLines(pos.chapter, pos.slice)

    /** D-18：整章文本切片（同步；prepare 未就绪返回 null）。 */
    override fun textOf(chapter: Int, start: Int, endExclusive: Int): String? {
        val text = controller.chapterText(chapter) ?: return null
        val s = start.coerceIn(0, text.length)
        val e = endExclusive.coerceIn(s, text.length)
        return text.substring(s, e)
    }

    override fun textBlockEndsOf(chapter: Int): IntArray? = controller.chapterTextBlockEnds(chapter)

    override fun reviewBreakOffsets(chapter: Int): IntArray = controller.reviewBreakMarkers(chapter)

    // ---- 审阅视图（与平板同一份控制器实现） ----

    override fun setReviewMode(on: Boolean): Boolean = controller.setReviewMode(on)

    override fun isReviewMode(): Boolean = controller.reviewMode

    override fun reviewMarks(chapter: Int): List<ReviewMark> =
        controller.reviewMarks(chapter).mapNotNull { (range, deleted) ->
            if (range.isEmpty()) null else ReviewMark(range.first, range.last + 1, deleted)
        }

    /**
     * 切换审阅视图并按「同一处内容」重新落位（与平板 `TabletReaderHost` 同序）：
     * 换算在翻模式之前做，落位按新空间「页首最接近」选页。大章先按锚点行起临时页，
     * 随后后台排本章正典；短章整章排完落位。
     *
     * 模式没变（重复点按 / 本章没有修订可切）回 null，调用方只重绘痕迹、不落位。
     */
    suspend fun switchReviewMode(on: Boolean, chapter: Int, renderedCharStart: Int): ReaderPos? =
        withContext(Dispatchers.IO) {
            controller.switchReviewMode(on, chapter, renderedCharStart)
                ?.let { ReaderPos(it.first, it.second, atCover = false) }
        }

    override fun seamSpaceOffsets(chapter: Int): IntArray = controller.chapterTextSeamSpaces(chapter)

    // ---- 批注嵌入段落：批注表与开关转手给引擎（用户层的样式派生在 `NoteEmbedSpecs.kt`）----

    override fun setChapterNotes(chapter: Int, notes: List<NoteSpec>): NotePush =
        controller.setChapterNotes(chapter, notes)

    override fun setNoteEmbedEnabled(on: Boolean): Boolean = controller.setNoteEmbedEnabled(on)

    override fun invalidateAllNoteChapters() = controller.invalidateAllNoteChapters()

    override fun embeddedNoteIds(chapter: Int): Set<Long> = controller.embeddedNoteIds(chapter)

    override fun noteEmbedOffsets(chapter: Int): IntArray = controller.noteEmbedOffsets(chapter)

    override suspend fun noteEmbedRelayout(chapter: Int, originalAnchor: Int): ReaderPos? =
        withContext(Dispatchers.Default) {
            controller.relayoutAfterNoteChange(chapter, originalAnchor)
                ?.let { ReaderPos(it.first, it.second, atCover = false) }
        }

    override suspend fun repaintEmbeddedNotes(
        chapter: Int,
        displayAnchor: Int,
        originalAnchor: Int,
    ): ReaderPos? =
        withContext(Dispatchers.Default) {
            controller.repaintAfterNoteChange(chapter, displayAnchor, originalAnchor)
                ?.let { ReaderPos(it.first, it.second, atCover = false) }
        }

    // ---- 文本标注：转手给桌面 ShelfStore → 共享 LibraryDb（与平板同一条 CRUD 语义） ----

    override suspend fun annotationsForChapter(chapter: Int): List<Annotation> = try {
        store.annotationsForChapter(bookId, chapter).map(::toRenderedRange)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        emptyList()
    }

    override suspend fun annotationsForBook(): List<Annotation> = try {
        // 清单只显示原文摘录，不画装饰；坐标保持原书空间，跳转时再换算。
        store.annotationsForBook(bookId)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        emptyList()
    }

    /**
     * 读回核对（可行性分析 §3.2.1）：进章时按摘录核对导入笔记的区间；见 [ReaderHost.verifyChapterAnnotationPositions]。
     *
     * 投影空间被污染时一律不碰（偏移会算在别人的尺上）：审阅视图的痕迹字符、嵌入批注的
     * 批注字、本地修订下的渲染空间。章文本未就绪也不碰——本次不核对，下次进章再来。
     * 摘录按去掉接缝空白的可见口径生成，接缝空白位由控制器读出后交给数据层。
     */
    override suspend fun verifyChapterAnnotationPositions(chapter: Int): Boolean {
        if (attachmentEntries.isEmpty()) return false
        // 只核对有跨端身份的条目（无 uuid 的不核对，见编排侧）。
        if (attachmentEntries.none { it.chapter == chapter && it.uuid != null }) return false
        if (controller.reviewMode) return false
        if (controller.noteEmbedOffsets(chapter).isNotEmpty()) return false
        if (store.textRevisionsForChapter(bookId, chapter).isNotEmpty()) return false
        val text = controller.chapterText(chapter) ?: return false
        return store.verifyChapterAnnotationPositions(
            bookId, chapter, text, attachmentEntries, controller.chapterTextSeamSpaces(chapter),
        )
    }

    /** 阅读面判「这段字改过没有」用：本章修订换成**当前文字空间**（与选区同尺）。 */
    override suspend fun textRevisionsForChapter(chapter: Int): List<TextRevision> = try {
        store.textRevisionsForChapter(bookId, chapter).map { r ->
            // 审阅视图里点按 / 开卡认「整段」（原文 + 新文字），与修改卡带出的改后文字同尺。
            // 区间撑到整段时，`text` 也得换成整段的当前结果：最小替换文字配整段区间，
            // 卡里会少掉这一段没改的字（读者看到「输入区不显示那一段」，提交还会把那几个字删掉）。
            val rr = controller.textRevisionEditRange(chapter, r)
            val minimal = controller.textRevisionRange(chapter, r)
            val expanded = rr != minimal
            val shownText = controller.textRevisionReviewText(chapter, r)
            if (rr.first == r.charStart && rr.last + 1 == r.charEnd && !expanded && shownText == r.text) {
                r
            } else {
                r.copy(
                    charStart = rr.first,
                    charEnd = maxOf(rr.first, rr.last + 1),
                    text = shownText,
                    // 卡片文字换成整段结果时，结构也得换成**整段**那一份（最小修订那份偏移对不上）；
                    // 只是坐标换到展示空间（仍是最小修订）时，结构照旧留在最小文字上。
                    styles = if (expanded) r.editedStyles else r.styles,
                    // 这份是给阅读面的显示坐标，整段（原书空间）已经换算掉了，别再带出去。
                    editRange = null,
                )
            }
        }
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        emptyList()
    }

    /** 修订清单：全书正文修订（原书坐标），跳转时再由 [jumpToChar] 换算。 */
    override suspend fun textRevisionsForBook(): List<TextRevision>? = try {
        // 快照两列上线前写下的老行：区间还在原书空间，先按持久化章树把原文补回库再读清单。
        controller.backfillLegacyRevisionTexts()
        store.textRevisionsForBook(bookId)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        // 读失败**不能**报成空表：修订清单要显示「读取失败，点此重试」而不是「还没有修改过正文」。
        null
    }

    private fun toRenderedRange(annotation: Annotation): Annotation {
        val r = controller.renderedRange(annotation.chapter, annotation.charStart, annotation.charEnd)
        val end = if (r.isEmpty()) r.first else r.last + 1
        return if (r.first == annotation.charStart && end == annotation.charEnd) annotation
        else annotation.copy(charStart = r.first, charEnd = end)
    }

    private fun toOriginalRange(annotation: Annotation): Annotation {
        val r = controller.originalRange(annotation.chapter, annotation.charStart, annotation.charEnd)
        val end = if (r.isEmpty()) r.first else r.last + 1
        return if (r.first == annotation.charStart && end == annotation.charEnd) annotation
        else annotation.copy(charStart = r.first, charEnd = end)
    }

    override suspend fun addAnnotation(annotation: Annotation): Annotation? = try {
        val now = System.currentTimeMillis()
        val saved = store.addAnnotation(
            toOriginalRange(annotation).copy(
                bookId = bookId,
                createdAt = if (annotation.createdAt == 0L) now else annotation.createdAt,
                updatedAt = now,
            ),
        )
        toRenderedRange(saved)
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        // 失败原因不能只在界面上说「保存失败」：落一条日志，库里缺列 / 约束不满足才查得出来。
        Logger.w(TAG, "addAnnotation failed: ${t.message}")
        null
    }

    override suspend fun updateAnnotation(annotation: Annotation): Boolean = try {
        store.updateAnnotation(toOriginalRange(annotation).copy(updatedAt = System.currentTimeMillis()))
        true
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        Logger.w(TAG, "updateAnnotation failed: ${t.message}")
        false
    }

    override suspend fun deleteAnnotation(id: Long): Boolean = try {
        store.deleteAnnotation(id)
        true
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        Logger.w(TAG, "deleteAnnotation failed: ${t.message}")
        false
    }

    override suspend fun backfillAnnotationQuote(id: Long, quote: String): Boolean = try {
        // 只回填摘录、不碰 updatedAt：刷修改时间会是跨端合并的假信号（可行性分析 §1.1）。
        store.backfillAnnotationQuote(id, quote)
        true
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        Logger.w(TAG, "backfillAnnotationQuote failed: ${t.message}")
        false
    }

    // ---- 书签：与标注同一分层（锚点原书空间，换版面不漂） ----

    override suspend fun bookmarksForBook(): List<Bookmark>? = try {
        store.bookmarksForBook(bookId)
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        Logger.w(TAG, "bookmarksForBook failed: ${t.message}")
        null
    }

    override suspend fun addBookmark(bookmark: Bookmark): Bookmark? = try {
        val now = System.currentTimeMillis()
        store.addBookmark(
            bookmark.copy(
                bookId = bookId,
                createdAt = if (bookmark.createdAt == 0L) now else bookmark.createdAt,
            ),
        )
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        Logger.w(TAG, "addBookmark failed: ${t.message}")
        null
    }

    override suspend fun deleteBookmark(id: Long): Boolean = try {
        store.deleteBookmark(id)
        true
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        Logger.w(TAG, "deleteBookmark failed: ${t.message}")
        false
    }

    /** 页首缺口（绘制帧顶相对首行行顶的距离），画布/点按/预栅格三方同源（与平板同口径）。 */
    override fun pageFrameLead(pos: ReaderPos): Int = controller.pageFrameLead(pos.chapter, pos.slice)

    override fun pageImages(pos: ReaderPos): List<PageImage>? =
        controller.pageImages(pos.chapter, pos.slice)

    override fun pageBackgrounds(pos: ReaderPos): List<orilumn.reader.engine.skia.PageBackground>? =
        controller.pageBackgrounds(pos.chapter, pos.slice)

    override suspend fun loadPageImage(img: PageImage): DecodedImage? = withContext(Dispatchers.IO) {
        // P0a：与平板同一口径——正文插图解码结果统一是 skia `DecodedImage`（插图已下沉进
        // 整页位图）；取字节仍走控制器单源，失败回 null（阅读面画灰色占位）。
        // `decodeScaled` 只缩不放（源图更小时直接给全量解码结果，绘制侧 `drawImageRect` 兜住放大）。
        val bytes = controller.loadPageImageRaw(img) ?: return@withContext null
        ImageCodec.decodeScaled(bytes, img.widthPx.coerceAtLeast(1)) ?: ImageCodec.decode(bytes)
    }

    // P3-b: 背景图按需直解（取字节+解码全走控制器，与平板同一管线；失败回 null，該幅只留底色）。
    override suspend fun loadBackgroundImage(chapterHref: String, src: String): DecodedImage? = withContext(Dispatchers.IO) {
        controller.loadBackgroundImage(chapterHref, src)
    }

    override fun onSaveProgress(pos: ReaderPos) {
        // fire-and-forget：阅读面已防抖 500ms，这里只落盘。存档读显示位本身（与平板同口径，
        // 见 TabletReaderHost.onSaveProgress），不 finalize（存档不是离开，杀 temp 会话锁死大章）。
        ioScope.launch {
            if (bookId < 0) return@launch
            store.saveProgress(
                bookId,
                // 存档的锚点是**原书空间**：渲染空间的位置不能直接写进 locator。
                ReadingLocator(
                    pos.chapter,
                    controller.originalOffset(pos.chapter, pos.slice.charStart),
                    atCover = pos.atCover,
                ),
            )
        }
    }

    fun close() {
        scopeJob.cancel()
        // R13: 先停 controller 后台塑形（落盘由调用方保证在前）。
        runCatching { controller.close() }
        runCatching { reader.close() }
    }

    // ---- 平台接缝 ----

    /** 锚点落位（目录跳转/设置重建）：章内字符所在页；无内容回 null（调用方退回 locateStart）。 */
    private suspend fun landAnchor(chapter: Int, char: Int): ReaderPos? =
        controller.pageAtChar(chapter, char)?.let { ReaderPos(chapter, it, atCover = false) }

    /**
     * R15 设置两段式·第一段（用户层·壳，150ms 防抖落位即调）：本章轻刷新。换 profile → 追装字库池 →
     * `prepareRelayoutLight(anchorChar)` 行锚重算 → `bindReflow` 绑定，不碰他章、不跑 B2；
     * 同一字符在新分页表合位，不重建宿主、不丢内存位。视口/换书仍走重建（`initialAnchor` 路径）。
     */
    suspend fun previewToSettings(next: ReaderSettings, chapter: Int, anchorChar: Int): ReaderPos? =
        withContext(Dispatchers.Default) {
            applyProfile(next)
            orilumn.reader.io.Logger.w("Orilumn.Desktop",
                "previewToSettings body=${next.fontBody} anchors=${profile.fontWeightAnchors} ch=$chapter anchorChar=$anchorChar")
            val r = controller.prepareRelayoutLight(chapter, anchorChar) ?: run {
                orilumn.reader.io.Logger.w("Orilumn.Desktop", "previewToSettings NULL (stale/empty) ch=$chapter")
                return@withContext null
            }
            controller.bindReflow(r)
            ReaderPos(r.chapter, r.page, atCover = false)
        }

    /**
     * R15 设置两段式·第二段（用户层·壳，设置静默约 800ms 后调一次）：全套。`prepareRelayout`
     *（bump 代际废他章，B2 的 epoch 去重靠这一次续命）→ `bindReflow` → B2，与平板关面板全套同序。
     *
     * 桌面视口（拉窗口/拖分栏）的**停手收口**同走这里：拖动期间只 [applyViewportSize] 轻刷，
     * 松手后这一次调用补做「废他章 + 清旧指纹磁盘表 + 整书 B2」。
     */
    suspend fun commitRelayout(chapter: Int, anchorChar: Int): ReaderPos? =
        withContext(Dispatchers.Default) {
            val r = controller.prepareRelayout(chapter, anchorChar) ?: run {
                orilumn.reader.io.Logger.w("Orilumn.Desktop", "commitRelayout NULL (stale/empty) ch=$chapter")
                return@withContext null
            }
            controller.bindReflow(r)
            // 参数稳定点（面板外两段式提交）：版式指纹真变时
            // 清全书旧指纹磁盘表；指纹未变（夜间切换等非版式提交）是空操作，
            // 不误删当前参数下的有效磁盘表。
            controller.cleanStaleDiskTables()
            controller.requestWholeBookRelayout()
            ReaderPos(r.chapter, r.page)
        }

    /**
     * 视口两段式·第一段（拉窗口/拖分栏的每一帧）：只换视口 + 本章轻刷新，**不重建排版档案、
     * 不重同步字库池**。
     *
     * 为什么不能直接复用 [previewToSettings]：那条是**调参**路径，第一件事 `applyProfile` 会
     * 重建 profile 并把字库池按「槽位面」重装一遍（无按需档 ⇒ 池从 9 族缩到 6 族），
     * 紧接着锚页重排又按章需求把 3 族装回来 —— 一帧两趟全池重装（真机每趟 48–81 MB）。
     * 视口变化不动任何排版参数，profile 一个字节都没变，这趟纯属自伤：拖窗期日志里
     * 每帧两条 `skia fonts refreshed` 就是它。
     */
    suspend fun previewViewport(chapter: Int, anchorChar: Int): ReaderPos? =
        withContext(Dispatchers.Default) {
            val r = controller.prepareRelayoutLight(chapter, anchorChar) ?: run {
                Logger.w("Orilumn.Desktop", "previewViewport NULL (stale/empty) ch=$chapter")
                return@withContext null
            }
            controller.bindReflow(r)
            ReaderPos(r.chapter, r.page, atCover = false)
        }

    /** 视口手势开始/结束（见 `BookDocumentController.beginViewportGesture`）：手势期间后台让路。 */
    fun beginViewportGesture() = controller.beginViewportGesture()

    fun endViewportGesture() = controller.endViewportGesture()

    /**
     * 视口尺寸应用（**拉窗口/拖分栏的每一帧**）：只换视口，返回是否变化。
     *
     * 走控制器的 [BookDocumentController.setViewportLight]：**不清磁盘表**——那两件事
     * （旧指纹表清理 + 整书重排）是第三优先级，留给尺寸稳定后的 [commitRelayout]，
     * 否则拖一次窗口就是每帧把本书分页表整个删一遍。拖动期间的可见反馈由调用方的
     * 本章轻刷新（[previewToSettings]）负责，与调参同序。
     */
    suspend fun applyViewportSize(viewW: Int, viewH: Int): Boolean =
        withContext(Dispatchers.Default) {
            controller.setViewportLight(viewW.coerceAtLeast(16), viewH.coerceAtLeast(16))
        }

    /** 换 profile（两段共用）：重建 profile（字重随 UI 层声明进级联）→ 控制器持有 → 追装字库池。 */
    private suspend fun applyProfile(next: ReaderSettings) {
        // 先同步渲染配置再建 profile：本章轻刷新/整书重排按新代次重建 Font 缓存与分页键。
        orilumn.reader.engine.skia.SkiaRenderConfig.setTextCoverageLut(next.textCoverageLut)
        orilumn.reader.engine.skia.SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(next.songtiHorizontalEmboldenStrength)
        profile = TypographicProfile.build(next, density)
        controller.profile = profile
        noteFontExtra = orilumn.reader.data.font.noteFontPoolExtra(next.noteFont, next.noteFontWeight)
        topUpSkiaFonts(orilumn.reader.engine.css.FontDemand.EMPTY)
    }

    /**
     * 只换旁注字体（纯 UI 项，不重排）：更新装池需求后追装字库池。
     *
     * 旁注字形从共用池取，池不跟进就画成回退字体；池真变时 `topUpSkiaFonts` 会推
     * `NoteFontPool` 代次，覆盖层与量宽尺子据此重画 / 重建。
     */
    suspend fun syncNoteFontPool(next: ReaderSettings) {
        noteFontExtra = orilumn.reader.data.font.noteFontPoolExtra(next.noteFont, next.noteFontWeight)
        topUpSkiaFonts(orilumn.reader.engine.css.FontDemand.EMPTY)
    }

    /** 设置面板门控（共享收口 PanelRelayoutGate，平板同调）：开抑制 + 关按指纹整书。 */
    private val panelGate = orilumn.reader.engine.PanelRelayoutGate(controller)

    /** 面板打开：抑制后台 canonical + 快照版式指纹。 */
    fun setSettingsPanelOpen(open: Boolean) {
        if (open) panelGate.onPanelOpen()
    }

    /**
     * 面板关闭门控全套：版式真变了才 `finalizeRelayoutAll` 并绑定落位，不变回 null。
     * 调用方（面板 onDismiss）负责推送落位。
     */
    suspend fun finalizePanelSettings(chapter: Int, anchorChar: Int): ReaderPos? =
        withContext(Dispatchers.Default) {
            val r = panelGate.onPanelClose(chapter, anchorChar) ?: return@withContext null
            controller.bindReflow(r)
            ReaderPos(r.chapter, r.page, atCover = false)
        }

    /**
     * 面板读数（用户层·壳，与平板 `bookStyleReadings` 同调共享收口）：
     * 打开设置面板时按当前章量一次原书正文段落的首行缩进与行高，只更新会话只读读数
     * （面板滑块显示书的真实值），**不落盘、不进版式**。
     */
    suspend fun bookStyleReadings(settings: ReaderSettings, chapter: Int): ReaderSettings =
        withContext(Dispatchers.Default) {
            controller.bookStyleReadings(chapter, profile.bodyPx, settings, profile.density)
        }

    /**
     * F4b 用户字库追装（与平板 `topUpSkiaFonts` 同式，经共享 [FontPoolSync]）：
     * 控制器整形前回调，集合变化即 true（调用方作废重排，首绘即对）。
     */
    private suspend fun topUpSkiaFonts(demand: orilumn.reader.engine.css.FontDemand): Boolean =
        withContext(Dispatchers.IO) {
            val (changed, sig) = orilumn.reader.engine.skia.FontPoolSync.syncPool(
                profile = profile,
                demand = demand,
                bookEntries = bookFontEntries,
                lastSig = lastPoolFaceSig,
                loadFaces = {
                    runCatching { fontLibrary.reconcileOrphanFiles() }.getOrNull()
                        ?: runCatching { fontLibrary.list() }.getOrNull()
                },
                fileSize = { p -> java.io.File(p).takeIf { it.isFile }?.length() },
                fontBytes = { id -> fontLibrary.fontBytes(id) },
                // 旁注字体只作用于覆盖层（不进级联），但字形同样从共用池取：不进池就是回退字体。
                extraFamilies = noteFontExtra,
                logTag = "Orilumn.Desktop",
            )
            lastPoolFaceSig = sig
            // 池环境签名回填引擎：页面快照的键要比它（字体文件被删/换后旧快照不认）。
            controller.fontPoolSignature = sig
            // 池换过面 → 通知覆盖层：旁注字形与量宽度量都变了（见 `NoteFontPool`）。
            if (changed) orilumn.reader.ui.reader.NoteFontPool.bump()
            changed
        }

    /**
     * 整形前书内字体进池（与平板 `syncBookFonts` 同式：集合变化即走统一合并装载重排）。
     */
    private suspend fun syncBookFonts(fonts: List<orilumn.reader.engine.css.BookFont>): Boolean =
        withContext(Dispatchers.IO) {
            bookFontEntries = orilumn.reader.engine.skia.FontPoolSync.mergeBookFonts(bookFontEntries, fonts)
                ?: return@withContext false
            // 走统一合并装载（签名含书内部分，零变化即池不动）。
            topUpSkiaFonts(orilumn.reader.engine.css.FontDemand.EMPTY)
        }

    private fun flatToc(): List<TocItem> = flattenTocItems(toc)

    companion object {
        /** 磁盘分页表构建号：随桌面发版手动递增（职责同安卓 versionCode）。 */
        const val DISK_CACHE_VERSION = 1

        private const val TAG = "Orilumn.Annotation"
    }
}
