package orilumn.reader.engine

import orilumn.reader.collections.SyncLock
import orilumn.reader.collections.withLock
import orilumn.reader.data.book.BookReadingState
import orilumn.reader.data.settings.BookSettings
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.time.platformNowMs
import orilumn.reader.data.epub.EpubResourceReader
import orilumn.reader.data.epub.EpubParser
import orilumn.reader.data.revision.RevisionStyleSpan
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.engine.css.BookStyleProbe
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.css.LightCssParser
import orilumn.reader.engine.css.StyleComputer
import orilumn.reader.engine.css.StyleSheet
import orilumn.reader.engine.css.themeSheetFromProfile
import orilumn.reader.engine.css.uaSheetFromProfile
import orilumn.reader.engine.epub.CalibrePositionResolver
import orilumn.reader.engine.html.HEADING_TAGS
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.html.MarkupPaths
import orilumn.reader.engine.revision.BlockKind
import orilumn.reader.engine.revision.TextEditBlock
import orilumn.reader.engine.revision.ChapterRevisionMap
import orilumn.reader.engine.revision.InlineMarkup
import orilumn.reader.engine.revision.LeafTextEditor
import orilumn.reader.engine.revision.MeasuredDeltaFix
import orilumn.reader.engine.revision.ReviewOverlay
import orilumn.reader.engine.revision.RevisionBlocks
import orilumn.reader.engine.revision.TableReview
import orilumn.reader.engine.revision.TableReviewPlan
import orilumn.reader.engine.revision.TableRowInfo
import orilumn.reader.engine.revision.TableRowScope
import orilumn.reader.engine.revision.tableRowsOfRevision
import orilumn.reader.engine.revision.tableRowScopeOfDisplayedRows
import orilumn.reader.engine.revision.TextEditPlan
import orilumn.reader.engine.revision.TextEditPart
import orilumn.reader.engine.revision.TextEditPlanner
import orilumn.reader.engine.html.ParsedChapter
import orilumn.reader.engine.paging.BookLayout
import orilumn.reader.engine.paging.BookPageNumber
import orilumn.reader.engine.paging.PageSlice
import orilumn.reader.engine.paging.bookPageAtFraction
import orilumn.reader.engine.paging.bookPageNumberOf
import orilumn.reader.engine.paging.bookTotalPagesOf
import orilumn.reader.engine.paging.pageNearestStart
import orilumn.reader.engine.paging.chapterPageAtBookPage
import orilumn.reader.engine.paging.chapterStartPagesOf
import orilumn.reader.engine.paging.Paginator
import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.engine.skia.PagedLayout
import orilumn.reader.engine.skia.withReaderPageColor
import orilumn.reader.engine.text.LayoutParamKey
import orilumn.reader.engine.text.TypographicProfile
import orilumn.reader.engine.laying.ParagraphShapeRef
import orilumn.reader.io.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.Path
import okio.Path.Companion.toPath


/**
 * Backward cross-chapter entry anchor (C1-2): app-side projection of the shared
 * [backwardEntryAnchor] strategy onto [ChapterUnit]+markup. Tests keep calling this FQN.
 */
/** C2-P2b-4: public probe hook (was `internal`; `:app` probe tests live across the module seam). */
fun backwardEntryAnchorChar(unit: ChapterUnit, markup: MarkupElement): Int =
    backwardEntryAnchor(
        unit.paginationTable?.pages?.lastOrNull()?.charStart,
        unit.pageSlices.lastOrNull()?.charStart,
        markup.textLength,
    )


/**
 * Whole-book orchestration facade: lazy chapter layout, whole-book
 * progress conversion, page-flip advancement, and relayout anchoring.
 * It is the sole entry point between `ReaderActivity` and the engine internals.
 *
 * Key design: this class holds the reader and parses the book (the constructor only takes the
 * reader). Layout depends on the visible viewport size (width controls line wrapping, height
 * controls pagination), injected by the UI layer through [setViewport] after layout is ready.
 * Progress restore and whole-book progress conversion are based on each chapter's `textLength`
 * obtained during parsing, so no whole-book layout is needed.
 *
 * Threading model: [open]/[ensureChapterLayout] may be called on a background thread; layout is
 * serialized sideways with [Mutex] to avoid building the same chapter concurrently; the UI thread
 * only reads already-laid-out results.
 *
 * Priority contract (C1-2 定序；P2 全部收进 [TaskScheduler]，与桌面宿主同一顺序）：
 *  - **F 目标页**（最高，`PRIO_FLIP`=0 仅为参考值）：跑在调用方线程上——同步塑形并呈现，
 *    既不等后台也永不被后台抢；**不进队列**。翻页入口 [notifyFlip] 统杀其下全部池任务（唯一钩子）。
 *  - **第 2/3/4 档 = 邻页序列**（`PRIO_PAGE_NEXT`=10 / `PRIO_PAGE_PREV`=20 / `PRIO_PAGE_REST`=30）：
 *    序列由 [neighborSequence] 统一生成（原则 §3.1 的 `+1·dir, −1·dir, +2·dir, −2·dir, …`），
 *    d=1 两侧各占一档、d≥2 合为第三档；磁盘表路径用同键 `pg:<章>:<页>` 去重，只有第 2 档那侧
 *    才组装（见 [scheduleWindowPrefill]）。
 *  - **d=1 章外兜底**（`PRIO_EDGE_FORWARD`=第2档 / `PRIO_EDGE_BACKWARD`=第3档，原则 §3.3）：
 *    d=1 邻页越出本章时，加急整章排邻章。键 `edge:<章>` **与 B2 扫描的 `b2:<章>` 分域**——
 *    同一份工作、两种紧急度，共用键会被同键去重把加急件降级（见 [edgeKey]）。
 *  - **B1 本章全量**（`PRIO_B1_CHAPTER`=40，原则 §3.4 动态档）：同键 `b1:<章>` 提交替换孪生；
 *    目标页距章首 d=1 时升到 `PRIO_B1_URGENT`（=第2档），见 [b1PriorityFor] / [dispatchB1]。
 *  - **B2 其他章全量**（`PRIO_B2_CHAPTER`=50）：逐章任务，跳过当前章（B1 拥有），
 *    键 `b2:<章>`，按 [flipDir] 的 |章距| 交错序。
 *  - **A temp 邻页预排**（[tempPrefillJob] on [backgroundDispatcher]）：临时表侧邻页塑形。
 *    **D3 待改**：原则 §3 规定第 2/3/4 档按定义跑在临时表上，而本通道现在仍在池外，
 *    这三档对最延迟敏感的活等于没有执行体——见整改方案 D3b。
 *  - **P 解析预热**（`PRIO_PREWARM`=60，最低）：邻章/开书的 markup + 轻结构，无塑形，
 *    按 paramHash 幂等，同键 `pre:<章>` 去重。
 */class BookDocumentController(
    private val reader: EpubResourceReader,
    private val layouter: ChapterLayouter,
    var profile: TypographicProfile,
    private val logTag: String = "Orilumn.Engine",
    /** Coroutine scope the background canonical (chapter-head) full relayout runs on. Supply a
     *  lifecycle-bound scope from the UI layer so background work is cancelled on exit.
     *  [backgroundDispatcher] is where the heavy full-chapter canonical layout actually runs — it must
     *  be a background dispatcher (NOT the UI dispatcher), so a full-chapter shape never blocks the
     *  main thread / foreground page-flip. */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val backgroundDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
    /** Optional EPUB image loader for `<img>` rendering; null = images fall back to placeholders. */
    private val imageLoader: ImageLoader? = null,
    /**
     * **应用级共享队列**（宿主注入 [AppTaskScheduler.scheduler]）。null ⇒ 退回「每书一个池」
     * （绑定 [bgScope]，[close] 整池取消）——**测试与无宿主场景的兼容默认值**，语义与旧行为一致。
     *
     * 注入共享池时，[close] 只撤本控制器键域内的活（[controllerKeyPrefixes]），不惊动
     * 共享池里的其他书 / 系统级字体任务。
     */
    private val sharedScheduler: TaskScheduler? = null,
) {

    /**
     * 章字体需求回调（宿主实现）：任一整形发生**之前**调用，宿主把命中的导入面装进
     * skia 共用池。开屏后追装必见字体跳变，故需求先行；返回是否发生变化
     * （变化且已有版式时调用方作废重排，保证首绘即对）。
     */
    var onDemandFonts: suspend (orilumn.reader.engine.css.FontDemand) -> Boolean = { false }

    /**
     * P2-b: 书内字体就绪回调（宿主把字节合并入池；返回池是否变化）。
     * 与 [onDemandFonts] 同在整形前调用，变化即作废本章版式（字体度量一变几何全变）。
     */
    var onBookFonts: suspend (List<orilumn.reader.engine.css.BookFont>) -> Boolean = { false }

    /**
     * 正文修订来源（宿主注入；null = 本宿主不支持正文修改，行为与以前完全一致）。
     *
     * 开书时**整本读一次**并按章分组缓存（[revisionMaps]）：章树载入、分页表/页数/页快照的
     * 失效判据都要用到它，逐章现查既慢又容易在热路径上引入 suspend 点。
     * 修订提交后宿主调 [reloadTextRevisions] + [invalidateChapterContent]，本控制器自己重读，
     * 不需要宿主维护第二份缓存。
     */
    var textRevisionStore: orilumn.reader.data.revision.TextRevisionStore? = null

    /** 章号 → 本章修订表（含 `contentRev`）；空 = 全书无修订。 */
    private var revisionMaps: Map<Int, ChapterRevisionMap> = emptyMap()

    /**
     * 章号 → 整表结构修订 id → 审阅视图的行级对照（见 [TableReviewPlan]）。
     *
     * 只给「拖选改过的表格中的某几行」用：审阅空间的文字是「旧行 + 新行」的对照片，
     * 要知道读者拖到的是**改完的那张表**第几行，只能查这份计划。重排时重建（同一份
     * 计划既用于重放、也用于这里，见 `applyTextRevisions`）。
     */
    private var reviewTablePlans: Map<Int, Map<Long, TableReviewPlan>> = emptyMap()

    /**
     * 审阅视图开关（2026-11-08 用户定口：删除的字变红并划红色删除线，新增的字变绿）。
     *
     * 打开后本章按**审阅空间**排版：原文一字不删、新文字插在原区间之后，于是改动的痕迹都看得见。
     * 这就是「排版前的一步预处理」的另一个参数：文字变了，本章的分页当然要重算，`contentRev`
     * 随之换一份（见 [chapterContentRev]），分页表 / 页数 / 页快照按新版本各自成立、照常落盘。
     * 没有修订的章两种预处理结果逐字相同，版本号不变 ⇒ 切审阅**只重排有修订的章**。
     */
    var reviewMode: Boolean = false
        private set

    /**
     * 本次「审阅切换」往返共用的页首锚。
     *
     * 不能每次都用「当前页首页首 → 换空间 → 取该字所在行行首」重新推：两套文字的行界不同，
     * 行首取整在往返中会一次次往下落一行，反复开关页面就一路往回爬。这里把第一次切过去时的
     * 原文坐标和两个空间各自的页首记下来；只要读者没翻页 / 跳转（当前页首仍是记录值），
     * 切回来和再切过去都复用同一个锚，两个方向都回到第一次选定的页首。
     *
     * 任何翻页、跳转、字符滚动之外的版面变化（改字、调参、旋转）都会让记录作废，
     * 下一次切换按当时的页首重新取锚。
     */
    private data class ReviewSwitchAnchor(
        val chapter: Int,
        val originalChar: Int,
        val normalStart: Int,
        val reviewStart: Int,
    )
    private var reviewSwitchAnchor: ReviewSwitchAnchor? = null

    // ── 批注嵌入段落（方案 docs/批注嵌入段落-实施方案.md）────────────────────────
    //
    // 三件事：① 宿主推来的本章批注文字（原书锚点）；② 渲染 ↔ 展示 的插入映射；
    // ③ 章节内容版本里混入批注指纹（分页表/页数/快照随批注变化作废）。
    // 关闭嵌入时三者恒为中性值 ⇒ 版本号与旧行为逐字相同。

    /** 批注嵌入总开关（读者设置 `noteEmbed && !noteCollapseAll`）。关闭 = 覆盖层旧路径。 */
    private var noteEmbedOn: Boolean = false

    /** 章号 → 本章待嵌入的批注（原书空间锚点 + 已派生的样式输入）。 */
    private var noteSpecs: Map<Int, List<NoteSpec>> = emptyMap()

    /** 章号 → (内容版本, 渲染→展示插入表)。内容版本随修订/审阅/批注变化 ⇒ 键变即重算。 */
    private val noteDisplayMaps = HashMap<Int, Pair<Long, NoteDisplayMap?>>()

    /**
     * 设置批注嵌入总开关；返回 true 表示状态真的变了（调用方必须重排）。
     *
     * 关闭 → 打开：有批注的章全部作废（文字变了）。打开 → 关闭：同。
     */
    fun setNoteEmbedEnabled(on: Boolean): Boolean {
        if (noteEmbedOn == on) return false
        noteEmbedOn = on
        noteDisplayMaps.clear()
        invalidateAllNoteChapters()
        Logger.w(logTag, "note embed -> $on chapters=${noteSpecs.size}")
        return true
    }

    /**
     * 作废**全部已推批注的章**：横向内缩 / 批注文字全书同式派生，一章的几何变了，其余有批注
     * 的章也旧了。嵌入开关翻面（[setNoteEmbedEnabled]）与批注「边框 / 底色」跨有无边界
     * （内缩随之有无，断行变）都走这里。读者眼前那一章先留旧帧画着，等新页绑定再换
     * （见 [invalidateChapterContent] 的 holdFrame）。
     *
     * 调用方只在嵌入激活时调：嵌入关着没有嵌入版面，作废只会白丢旧表。
     */
    fun invalidateAllNoteChapters() {
        for (ch in noteSpecs.keys) invalidateChapterContent(ch, holdFrame = true)
        bookContentRev = computeBookContentRev()
    }

    /**
     * 推送/替换一章的批注嵌入表（方案 §5.2）。批注增删改、颜色/字体设置变化、切换审阅视图后
     * 由宿主重推；内容与上次相同则**零失效**。
     *
     * 分成两级失效：文字 / 锚点 / 字号字族 / 横向内缩变了（[noteEmbedFingerprint] 变）才作废
     * 本章内容与磁盘表（要重新分页）；字色、以及同侧的底色 / 描边开关只换像素时页界不动
     * （方案 §8.4），只丢内存版式，下一帧按同一张分页表重新塑形即可。底色 / 描边跨有无边界
     * 时内缩变（方案 §8.3）⇒ 指纹变 ⇒ 走上一级；其余有批注的章由调用方按
     * [invalidateAllNoteChapters] 一并作废。
     *
     * @return 推送的后果（[NotePush]）：[NotePush.RELAYOUT] = 版式真变了（调用方要按原书锚点
     *   重排本章）；[NotePush.REPAINT] = 只有颜色变（调用方要按同一张表重塑本章当前页，见
     *   [repaintAfterNoteChange]）；[NotePush.NONE] = 完全没变，或嵌入关着（表留着，下次打开直接用）。
     */
    fun setChapterNotes(chapter: Int, notes: List<NoteSpec>): NotePush {
        val old = noteSpecs[chapter].orEmpty()
        if (old == notes) return NotePush.NONE
        noteSpecs = if (notes.isEmpty()) noteSpecs - chapter else noteSpecs + (chapter to notes)
        noteDisplayMaps.remove(chapter)
        if (!noteEmbedOn) return NotePush.NONE
        val layoutChanged =
            noteEmbedFingerprint(true, old) != noteEmbedFingerprint(true, notes)
        if (layoutChanged) {
            Logger.w(logTag, "NOTE-PUSH ch=$chapter old=${old.size} new=${notes.size} " +
                "oldSpec=${old.map { "${it.key}:${it.charStart}-${it.charEnd}/${it.text.length}" }} " +
                "newSpec=${notes.map { "${it.key}:${it.charStart}-${it.charEnd}/${it.text.length}" }}")
            invalidateChapterContent(chapter, holdFrame = true)
            bookContentRev = computeBookContentRev()
            return NotePush.RELAYOUT
        }
        // 纯颜色变化（字色、同侧的底色 / 描边开关）：页界与字符偏移一个字节都没变（横向内缩
        // 没变），磁盘分页表照旧可用（内容版本不含颜色，见方案 §5.1）。读者眼前那一章的版式
        // **不在这里作废**：让它继续按旧色画，等 [repaintAfterNoteChange] 一次换成新色，中间
        // 不空一帧（真机 2026-12-14：在这里作废、又没有谁重塑，页面就停在空白页）。别的章没人看，
        // 而颜色只存在版式里，留着翻过去就是旧色，照旧作废。
        val unit = unitAt(chapter)
        if (unit != null && chapter != displayedChapter) unit.invalidateLayout()
        return NotePush.REPAINT
    }

    /** 交给 layouter 的本章批注表：关闭嵌入时恒空（旧路径零成本）。 */
    private fun notesForLayout(chapter: Int): List<NoteSpec> =
        if (noteEmbedOn) noteSpecs[chapter].orEmpty() else emptyList()

    /**
     * 渲染 ↔ 展示 的插入表（方案 §2.2）：同一锚点的批注按 (原书起点, id) 稳定排序、首尾相接。
     *
     * 关闭嵌入 / 无批注 / 无修订空间时返回 null（所有换算是恒等）。
     */
    private fun noteDisplayMap(chapter: Int): NoteDisplayMap? {
        if (!noteEmbedOn) return null
        val specs = noteSpecs[chapter].orEmpty()
        if (specs.isEmpty()) return null
        val key = chapterContentRev(chapter)
        noteDisplayMaps[chapter]?.let { if (it.first == key) return it.second }
        val cache = unitAt(chapter)?.structureCache
        val anchorsReady = cache != null && cache.leaves.isNotEmpty() &&
            cache.globalCharStarts.size == cache.leaves.size
        val map = NoteDisplayMap.build(embeddableNotes(chapter, specs)) { noteAnchorOf(chapter, it) }
        // 结构未就绪时「哪些批注真的进版面」还判不出来（表格行叶要跳过）：这种表不缓存，
        // 等结构建好（= 本章真正排过）后再算一遍，避免把带表格批注的偏移固定下来。
        if (anchorsReady) noteDisplayMaps[chapter] = key to map
        return map
    }

    /**
     * 本章**真正会进版面**的批注（方案 §10）：表格行叶里的首版不嵌入（行字符流由格内块拼出，
     * 注入点不同），既不注入、也不算进展示偏移——两处必须同一份，否则偏移整体错位。
     *
     * 结构缓存还没算出来时返回原表：那时本章还没有版面可对，等首次 prepare 建好结构后
     * 这里会重算（插入表按内容版本缓存，版本随结构就绪的首次排版一起变）。
     */
    private fun embeddableNotes(chapter: Int, specs: List<NoteSpec>): List<NoteSpec> {
        if (specs.isEmpty()) return specs
        val cache = unitAt(chapter)?.structureCache ?: return specs
        if (cache.leaves.isEmpty() || cache.globalCharStarts.size != cache.leaves.size) return specs
        val resolved = resolveNoteAnchors(specs, cache.leaves, cache.globalCharStarts) {
            noteAnchorOf(chapter, it)
        }
        if (resolved.size == specs.size) return specs
        val kept = HashSet<Long>(resolved.size * 2)
        for (r in resolved) kept.add(r.key)
        return specs.filter { it.key in kept }
    }

    /**
     * 本章**已嵌入正文**的批注 id（覆盖层据此让位，方案 §7）。
     *
     * 只回答引擎真的注入了的：表格里的批注首版不嵌入，覆盖层照旧画框。
     */
    fun embeddedNoteIds(chapter: Int): Set<Long> {
        if (!noteEmbedOn) return emptySet()
        val specs = noteSpecs[chapter].orEmpty()
        if (specs.isEmpty()) return emptySet()
        return embeddableNotes(chapter, specs).mapTo(HashSet()) { it.key }
    }

    /**
     * 本章批注字符在**展示空间**的偏移（升序）：复制 / 摘录要按它把批注字摘掉（方案 §9.2）。
     * 未嵌入 / 无批注 → 空表。
     */
    fun noteEmbedOffsets(chapter: Int): IntArray {
        val map = noteDisplayMap(chapter) ?: return IntArray(0)
        return map.displayOffsets()
    }

    /**
     * 批注嵌入变化后按**原书锚点**重排本章当前页（方案 §5.2）。
     *
     * [originalAnchor] 是读者眼前这一页页首的原书偏移（调用方在推新批注表**之前**取好）：
     * 展示偏移随插入变化，数字平移会把读者带偏，所以这里按新插入表重新换算展示锚点。
     */
    suspend fun relayoutAfterNoteChange(chapter: Int, originalAnchor: Int): Pair<Int, PageSlice>? {
        if (unitAt(chapter) == null) return null
        val display = renderedOffset(chapter, originalAnchor)
        Logger.w(logTag, "NOTE-RELAYOUT ch=$chapter anchor=$originalAnchor display=$display")
        invalidateChapterContent(chapter, holdFrame = true)
        return relayoutTo(chapter, display, nearestPageStart = false, tailBackfill = false)
    }

    /**
     * 批注嵌入只换**像素**（底色 / 描边 / 字色）后重塑本章当前页（方案 §8.4）。
     *
     * [displayAnchor] 是展示空间偏移：颜色不进插入表，这个数在**插入表没变**时指向同一个字。
     * 页界没变，所以分页表与内容版本都留着，只按同一张表把目标页塑一遍。
     *
     * [originalAnchor] 是同一页页首的原书偏移，只在快路径用不了时使用。两种空间的数不能互换：
     * 推断途中插入表已经被别的推表换过，展示偏移就指向了别的字，直接交给 [relayoutTo] 会把页面
     * 整体挪一截（真机 2026-12-14：打开「显示批注底色」后页面偏移）。
     *
     * 成形结果**先在锁内算好、最后才绑定**：算的这几十毫秒里读者继续看旧色，绑定之后才换新，
     * 中间不空一帧。走不了原位重塑（大章临时表在途 / 结构未就绪 / 表已作废）时退回按原书锚点
     * 重排——那条路会短暂空白，但一定收敛，不会像「只作废不重塑」那样停在白页。
     */
    suspend fun repaintAfterNoteChange(
        chapter: Int,
        displayAnchor: Int,
        originalAnchor: Int,
    ): Pair<Int, PageSlice>? {
        val unit = unitAt(chapter)
        Logger.w(logTag, "NOTE-REPAINT ch=$chapter display=$displayAnchor original=$originalAnchor")
        if (unit == null) return null
        repaintPageInPlace(unit, displayAnchor)?.let { return it }
        // 快路径没成：插入表可能已经换过，展示偏移不再可信 ⇒ 走原书锚点的正式重排。
        Logger.w(logTag, "NOTE-REPAINT slow ch=$chapter original=$originalAnchor")
        return relayoutAfterNoteChange(chapter, originalAnchor)
    }

    /**
     * 原位重塑一页：同一张表、同一页界，只把这一页的绘制模型按**当前**批注样式重新塑出来。
     *
     * 返回 null = 这条快路径用不了（没有可用的内存表 / 临时表会话在途 / 塑出来与表对不上），
     * 此时 unit 保持原样——调用方退回锚点重排。
     */
    private suspend fun repaintPageInPlace(unit: ChapterUnit, displayAnchor: Int): Pair<Int, PageSlice>? {
        val bc = layouter as? BoxChapterLayouter ?: return null
        if (viewW <= 0 || viewH <= 0) return null
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val paramHash = LayoutParamKey.fromProfile(profile, contentWidth, contentHeight).hash()
        val t0 = platformNowMs()
        return layoutMutex.withLock {
            val markup = unit.markup ?: return@withLock null
            // 临时表会话自己握着绘制源，锁内换布局会与它的翻页竞争：交给 [relayoutAfterNoteChange] 那条路。
            if (unit.inProgress != null) return@withLock null
            val table = unit.paginationTable?.takeIf {
                it.paramHash == paramHash && it.contentRev == chapterContentRev(unit.chapterIndex)
            } ?: return@withLock null
            bindChapterFor(unit)
            val prepare = bc.prepareLight(
                markup, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
                onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) },
                href = chapterHrefOf(unit),
                notes = notesForLayout(unit.chapterIndex),
                toRendered = { noteAnchorOf(unit.chapterIndex, it) },
            )
            val pageIndex = pageIndexForChar(table.pages, displayAnchor)
            val want = table.pages[pageIndex]
            val product = bc.incrementalLayoutForPage(
                prepare = prepare,
                profile = profile,
                contentW = contentWidth,
                contentH = contentHeight,
                table = table,
                targetPage = pageIndex,
                pagesToShape = 1,
                // 旧缓存里每段形状都带着**旧色**：这一页必须从新样式塑，不许命中它们。
                cache = HashMap(),
                prefillL2 = null,
            )
            val shaped = product.slices.getOrNull(pageIndex)
            if (shaped == null || shaped.firstLine < 0 ||
                shaped.charStart != want.charStart || shaped.charEnd != want.charEnd
            ) {
                Logger.w(logTag, "NOTE-REPAINT miss ch=${unit.chapterIndex} page=$pageIndex " +
                    "shaped=${shaped?.let { "[${it.charStart},${it.charEnd}) l=${it.firstLine}" }} " +
                    "table=[${want.charStart},${want.charEnd})")
                return@withLock null
            }
            // 旧色的成形结果一律不留：块形状 / 页产物 / 邻页回读 / 页快照都是「画出来的颜色」。
            unit.blockShapeCache = null
            unit.pageCache.clear()
            peekedReadback = null
            if (bookId >= 0) runCatching { pageSnapshotStore()?.clear(bookId) }
            unit.bind(product.layout, product.slices)
            unit.shapedPageFrom = pageIndex
            unit.shapedPageTo = (pageIndex + 1).coerceAtMost(table.pages.size)
            unit.pageCache[pageIndex] = ChapterUnit.PageProduct(product.layout, product.slices, paramHash)
            Logger.w(logTag, "NOTE-REPAINT ch=${unit.chapterIndex} page=$pageIndex t=${platformNowMs() - t0}ms")
            unit.chapterIndex to product.slices[pageIndex]
        }
    }

    /**
     * 切换审阅视图；返回 true 表示真的变了（调用方必须重排并重新落位）。
     *
     * 只作废**有修订**的章（解析态 + 版式）：没修订的章在两种视图里文字完全一样，重排纯属浪费。
     * 有修订的章按 [chapterContentRev] 的切换自然走「短章整章重排落盘、长章锚定页首排临时表」的
     * 常规路径，不改这一套调度。
     */
    fun setReviewMode(on: Boolean): Boolean {
        if (on == reviewMode) return false
        reviewMode = on
        // 模式变了，往返锚的「当前页首」语义也换了；由 switchReviewMode 落位后重新写入。
        reviewSwitchAnchor = null
        for (unit in chapters) {
            if ((revisionMaps[unit.chapterIndex]?.contentRev ?: 0L) == 0L) continue
            unit.evictParsedState()
            unit.invalidateLayout()
        }
        // 全书页数清单的文件头按内容版本成立（[bookContentRev]），而成败判据是**逐章**的：
        // 每条结论都带自己的章内容版本（[PageCountKey.rev]）。所以这里只换版本号，让「有修订的
        // 那几章」自然失效就够了——没修订的章两个空间页数逐页相同，整份作废会逼读者每次切换都
        // 重扫七百多章表头（真机 300ms），而且扫完前页码还会退回百分比。
        bookContentRev = computeBookContentRev()
        Logger.w(logTag, "review mode -> $on")
        return true
    }

    /** 全书修订指纹：页数清单是「整本一份」，任何一章的修订变了它就得整份作废。 */
    private var bookContentRev: Long = 0L

    /**
     * 本章内容版本（0 = 无修订）：分页表 / 页数 / 页快照的**章级**失效判据。
     *
     * 审阅视图也是「排版前的一步预处理」——它把本章文字变成另一份（原文全留 + 新文字插在后面），
     * 所以同一章在审阅空间里要有**另一个版本号**，分页表 / 页数 / 快照才不会拿正常视图的旧结论。
     * 没有修订的章，两种预处理的结果逐字相同 ⇒ 版本号仍是 0，切审阅不必重排它。
     */
    private fun chapterContentRev(chapter: Int): Long {
        val base = revisionMaps[chapter]?.contentRev ?: 0L
        var rev = if (!reviewMode || base == 0L) base else mixReviewSpace(base)
        // 批注嵌入（方案 §5.1）：锚点/长度/决定性样式进本章版本；无批注或关闭时恒 0，不动旧版本号。
        val notes = noteEmbedFingerprint(noteEmbedOn, noteSpecs[chapter].orEmpty())
        if (notes != 0L) rev = mixNoteSpace(rev, notes)
        return rev
    }

    /** 把批注嵌入的指纹混进内容版本号（与修订版本号不会互相撞车）。 */
    private fun mixNoteSpace(base: Long, notes: Long): Long {
        var h = base
        var x = notes
        repeat(8) {
            h = (h xor (x and 0xFF)) * 1099511628211L
            x = x ushr 8
        }
        for (c in "note-embed") {
            h = (h xor c.code.toLong()) * 1099511628211L
        }
        return if (h == 0L) 1L else h
    }

    /** 把审阅空间的盐混进内容版本号（FNV 一次性混入，稳定且不与任何真实版本号撞车）。 */
    private fun mixReviewSpace(base: Long): Long {
        var h = base
        for (c in "review-space") {
            h = (h xor c.code.toLong()) * 1099511628211L
        }
        return h
    }

    private fun computeBookContentRev(): Long {
        if (revisionMaps.isEmpty()) return 0L
        var h = -3750763034362895579L // FNV offset
        for (ch in revisionMaps.keys.sorted()) {
            var x = (ch.toLong() shl 32) or chapterContentRev(ch)
            repeat(8) {
                h = (h xor (x and 0xFF)) * 1099511628211L
                x = x ushr 8
            }
        }
        return h
    }

    /**
     * 重读全书修订（开书 / 宿主提交修订后调用）。
     *
     * 只改本控制器的修订表与页数清单基线；**章树与分页表的作废由宿主显式调
     * [invalidateChapterContent]**（一次提交可能只改一章，没必要动别的章）。
     *
     * 重读只换「库里那份表」：本章的**原文快照**（[ChapterRevisionMap.originalTexts] /
     * `originalBlockEnds`）是载入章树时按该章结构补出来的，库给不出来。整本替换成裸表会把
     * 其余各章打回「只有区间、没有原文」——它们随后不会重排（改的是别的章），审阅痕迹于是
     * 一条都给不出来：翻回前一页，红字绿字全变黑。内容没变的章因此沿用旧表的补齐结果。
     */
    suspend fun reloadTextRevisions() {
        reviewSwitchAnchor = null
        val store = textRevisionStore
        if (store == null || bookId < 0) {
            revisionMaps = emptyMap()
            bookContentRev = 0L
            return
        }
        val t0 = platformNowMs()
        val previous = revisionMaps
        revisionMaps = runCatching {
            store.textRevisionsForBook(bookId)
                .groupBy { it.chapter }
                .mapValues { (chapter, list) -> carryOverOverlay(previous[chapter], list) }
        }.onFailure {
            Logger.w(logTag, "revisions load FAIL book=$bookId ${it::class.simpleName}: ${it.message}")
        }.getOrElse { emptyMap() }
        bookContentRev = computeBookContentRev()
        Logger.w(logTag, "revisions loaded book=$bookId chapters=${revisionMaps.size} " +
            "total=${revisionMaps.values.sumOf { it.revisions.size }} t=${platformNowMs() - t0}ms")
    }

    /**
     * 库里的本章修订 → 本章修订表；内容与上一版相同（[ChapterRevisionMap.contentRev]）时
     * 把旧表的**原文快照**按修订内容逐条搬过来（见 [reloadTextRevisions]）。
     *
     * 判据用内容版本而不是「表实例相等」：清单两端的摘要（[TextRevision.originalText] /
     * [TextRevision.editedText]）与 id / 时间戳会变，却不进内容版本——它们不影响排版，
     * 不该因为一次清单回填就把全章的审阅痕迹抹掉。
     */
    private fun carryOverOverlay(
        previous: ChapterRevisionMap?,
        list: List<TextRevision>,
    ): ChapterRevisionMap {
        val fresh = ChapterRevisionMap(list)
        if (previous == null || previous.originalTexts.isEmpty()) return fresh
        if (fresh.contentRev != previous.contentRev) return fresh
        // 按内容认修订（区间 + 替换文字 + 样式 + 组号），不按位置 / id：两份表的排序键里
        // 有 id，删除后再加一条同内容的修订会让顺序换位，按位搬就会张冠李戴。
        val texts = HashMap<TextRevision, String>(list.size * 2)
        val kinds = HashMap<TextRevision, List<BlockKind>>(list.size * 2)
        val known = HashMap<RevisionContentKey, String>(previous.originalTexts.size * 2)
        for ((r, text) in previous.originalTexts) known[RevisionContentKey(r)] = text
        // 原书块形态与原文快照同源、同样不落库：不搬过来，翻回前一页时「只改了标记」的
        // 那几条修订就没痕迹了（红绿字同理，见上一段注释）。
        val knownKinds = HashMap<RevisionContentKey, List<BlockKind>>(previous.originalKinds.size * 2)
        for ((r, k) in previous.originalKinds) knownKinds[RevisionContentKey(r)] = k
        val spans = HashMap<TextRevision, List<InlineMarkup.StyleSpan>>(list.size * 2)
        val knownSpans =
            HashMap<RevisionContentKey, List<InlineMarkup.StyleSpan>>(previous.originalSpans.size * 2)
        for ((r, v) in previous.originalSpans) knownSpans[RevisionContentKey(r)] = v
        for (r in fresh.revisions) {
            val key = RevisionContentKey(r)
            known[key]?.let { texts[r] = it }
            knownKinds[key]?.let { kinds[r] = it }
            knownSpans[key]?.let { spans[r] = it }
        }
        if (texts.isEmpty()) return fresh
        return ChapterRevisionMap(list, previous.originalBlockEnds, texts, kinds, spans)
    }

    /** 修订的**排版内容**身份：决定原文快照能不能从上一版搬过来（见 [carryOverOverlay]）。 */
    private data class RevisionContentKey(
        val charStart: Int,
        val charEnd: Int,
        val text: String,
        val groupId: Long,
        val styles: List<RevisionStyleSpan>?,
    ) {
        constructor(r: TextRevision) : this(r.charStart, r.charEnd, r.text, r.groupId, r.styles)
    }

    /**
     * 给「加清单快照之前写下的老修订」补回原文（一次性迁移，可反复调用）。
     *
     * 修订一直是**外挂**在章树副本上的：原书文件与持久化章树一个字节都没动过，老行缺的只是
     * 提交时「选中的那一段」这份快照，不是原文本身。所以区间非空的旧行，原书文本仍在
     * `[charStart, charEnd)`，这里按与排版同尺的叶文本切出来写回库。
     *
     * 只读持久化的章树 + 结构文件，**不要求本章排过版**；没有结构文件（或结构失配）的章跳过，
     * 清单仍显示「（原文未记录）」。改文行退回当时存下的替换文字（老行本来就这么显示），
     * 两列都只在仍为空时写入，绝不覆盖读者刚提交的新快照。
     *
     * 区间为空的老行（只加字，公共前后缀被裁光）不再尝试：提交时就没记选区，
     * 无法分辨「在光标处插入」和「选中一句话改成更长的句子」，凭空猜会造假。
     *
     * @return 实际补上的行数。
     */
    suspend fun backfillLegacyRevisionTexts(): Int = withContext(Dispatchers.Default) {
        val store = textRevisionStore ?: return@withContext 0
        if (bookId < 0) return@withContext 0
        val all = runCatching { store.textRevisionsForBook(bookId) }.getOrNull() ?: return@withContext 0
        val legacy = all.filter {
            it.originalText.isEmpty() && it.editedText.isEmpty() && it.originalLength > 0
        }
        if (legacy.isEmpty()) return@withContext 0
        val bc = layouter as? BoxChapterLayouter ?: return@withContext 0
        val structures = structureStore() ?: return@withContext 0
        if (viewW <= 0 || viewH <= 0) return@withContext 0
        val contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val ns = "book_$bookId"
        val sheets = runCatching { structures.readSheets(ns) }.getOrNull() ?: return@withContext 0
        var filled = 0
        outer@ for ((chapter, rows) in legacy.groupBy { it.chapter }) {
            val file = runCatching { structures.readChapter(ns, chapter) }.getOrNull() ?: continue
            val texts = ArrayList<String>(file.sheetHashes.size)
            for (h in file.sheetHashes) {
                texts.add(sheets[h] ?: continue@outer)
            }
            if (texts.size != file.baseHrefs.size) continue
            val cache = ChapterStructureCache()
            if (!ChapterStructurePersist.apply(file.tree, file.structure, file.cssHash, cache)) continue
            val starts = cache.globalCharStarts
            val byLeaf = LinkedHashMap<Int, MutableList<orilumn.reader.data.revision.TextRevision>>()
            for (r in rows) {
                val li = leafOfOriginalStart(starts, r.charStart)
                if (li < 0) continue
                val leafEnd = if (li + 1 < starts.size) starts[li + 1] else Long.MAX_VALUE
                // 提交侧按叶拆段，老行也不该跨叶；真跨了就不猜，留给「原文未记录」。
                if (r.charEnd > leafEnd) continue
                byLeaf.getOrPut(li) { ArrayList() }.add(r)
            }
            if (byLeaf.isEmpty()) continue
            val leafTexts = bc.originalLeafTexts(
                cssBundle = CssBundle(texts, file.baseHrefs),
                profile = profile,
                contentW = contentW,
                contentH = contentH,
                structure = cache,
                leafIndices = byLeaf.keys,
            )
            var chapterFilled = 0
            for ((li, leafRows) in byLeaf) {
                val leafText = leafTexts[li] ?: continue
                val leafStart = starts[li].toInt()
                for (r in leafRows) {
                    val s = r.charStart - leafStart
                    val e = r.charEnd - leafStart
                    if (s < 0 || e > leafText.length) continue
                    val original = leafText.substring(s, e)
                    if (original.isEmpty()) continue
                    runCatching { store.fillLegacyRevisionSnapshot(r.id, original, r.text) }
                        .onSuccess {
                            filled++
                            chapterFilled++
                        }
                        .onFailure {
                            Logger.w(logTag, "revision backfill FAIL id=${r.id} ${it::class.simpleName}")
                        }
                }
            }
            Logger.d(logTag, "revision backfill ch=$chapter rows=${rows.size} filled=$chapterFilled")
        }
        if (filled > 0) {
            // 只补了清单快照：区间/替换文字未变，contentRev 不变，不触发任何重排。
            reloadTextRevisions()
        }
        filled
    }

    /** 原书偏移所在的叶下标（第一个「叶尾 > offset」）；空叶表返回 -1。 */
    private fun leafOfOriginalStart(starts: LongArray, offset: Int): Int {
        if (starts.isEmpty()) return -1
        var lo = 0
        var hi = starts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (starts[mid] <= offset) lo = mid else hi = mid - 1
        }
        return if (starts[lo] <= offset) lo else -1
    }

    /**
     * 作废一章的**内容派生状态**（正文修订提交后调用）：章树 / 结构 / 版式 / 分页表 / 页缓存全丢，
     * 下次落位按新内容重新载入重放并重排。别的章一概不动（修订只影响本章）。
     *
     * @param holdFrame `true` = 读者眼前那一章先留一份旧版式给绘制层（见
     *   [ChapterUnit.heldDrawLayout]）。批注表 / 开关变化用它：文字要重排，但重排完成前屏幕
     *   不能空一帧；新页 [ChapterUnit.bind] 后旧帧即放掉。
     *
     * 调用前宿主必须已经 `reloadTextRevisions()`（或至少让数据库里能读到新表）。
     */
    fun invalidateChapterContent(chapter: Int, holdFrame: Boolean = false) {
        noteDisplayMaps.remove(chapter)
        dropChapterContentCaches(chapter)
        val unit = unitAt(chapter)
        // 旧版式在 evict/invalidate 之后就没了，先把这一帧收好再动手。
        // 大章在临时表会话里时没有 `layout`，眼前那一页只来自 [ChapterUnit.tempRenderLayout]
        //（真机 2026-12-14：只认 layout 的写法在这里拿到 null，开关仍白屏）。
        val held = if (holdFrame && unit != null && chapter == displayedChapter) {
            val tempL = unit.tempRenderLayout
            val tempS = unit.tempRenderSlice
            val l = unit.layout
            val s = unit.pageSlices
            when {
                tempL != null && tempS != null -> tempL to listOf(tempS)
                l != null && s.isNotEmpty() -> l to s
                else -> null
            }
        } else null
        unit?.evictParsedState()
        unit?.invalidateLayout()
        if (held != null) unit?.holdDrawFrame(held.first, held.second)
        // 文字区间变了，旧锚的页首已不对应同一处内容。
        if (reviewSwitchAnchor?.chapter == chapter) reviewSwitchAnchor = null
        Logger.w(logTag, "revisions invalidate ch=$chapter rev=${chapterContentRev(chapter)} held=${held != null}")
    }

    /**
     * 只丢一章的**磁盘侧**内容派生物：当前参数指纹的分页表文件、页数清单里本章的结论，
     * 再派一趟定点补排。不动内存里的解析态与版式（调用方按需自己清）。
     */
    private fun dropChapterContentCaches(chapter: Int) {
        // 本章当前参数指纹的分页表文件直接删掉：**两个内容版本都删**（正常/审阅各一份，正文改过
        // 之后旧文字排出来的表页界/字符偏移全对不上）；别的参数指纹的表留着（回退参数时还有用）。
        if (bookId >= 0) {
            runCatching {
                val store = cacheStore() ?: return@runCatching
                val hash = currentParamHash()
                val deleted = store.deleteChapterTables("book_$bookId", chapter, hash)
                Logger.w(logTag, "revisions delete tables ch=$chapter hash=$hash deleted=$deleted")
            }.onFailure {
                Logger.w(logTag, "revisions delete table FAIL ch=$chapter ${it.message}")
            }
        }
        // 页数清单：本章的结论全作废（两个空间都作废——内容变了，两边页数都可能变），**只丢这一章**。
        // 其余章的结论照旧有效，全书页码不必整份重扫；本章由本函数末尾的定点补排补回来。
        pageCountsLock.withLock {
            if (diskPageCounts.keys.any { it.chapter == chapter }) {
                diskPageCounts = diskPageCounts.filterKeys { it.chapter != chapter }
            }
        }
        // 本章页数已作废：不在眼前时没人会替它重排，全书页码就会一直缺这一章（页脚退成百分比）。
        // 定点补排把它排回磁盘（在眼前时 B1/落位自己管，[repairMissingPageCounts] 会跳过）。
        repairMissingPageCounts("revision")
    }

    /**
     * 正文改动（提交一次修改 / 撤销一条修改）之后的落位。**先试「不重排」**（2026-11-08 用户定口）：
     *
     * 1. **页界没变就不重排**：读者只是换掉 / 删掉几个字，本章每一段的**行数都没增减**
     *    ⇒ 每页装的还是同一批行、页数也不变，只是改动之后的字符偏移整体平移了。
     *    这里只重塑当前页那一窗（反正重画也要塑），拿「重塑出来的页界 == 平移后的表」当判据：
     *    成立就把表原样留用（内容版本换新、写回磁盘），读者停在原页原位，页面不跳。
     * 2. 页界变了（增减了行 / 跨段并拆 / 改动跨了页 / 本章还在临时表会话里）就正式重排，
     *    锚点是**改动前的当前页页首**——与开关审阅模式同一条路：长章照常起临时表（页首那一行
     *    就是锚页的首行），短章整章排完落在含页首的那一页。绝不按「改到哪儿」落位：那会把读者
     *    拽到改动所在的页，看着就是乱跳（本函数存在的原因）。
     *
     * 调用前宿主必须已经 [reloadTextRevisions]（新修订表已可读），并且**用改动前的修订表**把
     * 落位锚点换算成原书坐标再传进来。
     *
     * @param chapter 改的是哪一章。
     * @param prevPageCharStart 改动前当前页的页首（**旧渲染空间**）；null = 读者不在这一章。
     * @param prevPageOriginalStart 同一处内容的**原书坐标**（落位用）。
     * @param changeOldStart / changeOldEndExclusive 改前选区（或撤掉的那条修订）在旧渲染空间的
     *   区间；只有整段落在当前页之内才可能「不重排」。
     * @param structureChanged 这次改动换了块形态（段落 / 标题 / 引用 / 列表 / 代码块）。形态一变，
     *   同样的文字也会排成不同的行数，**不能走「页界没变」快路径**——那一条只验页界平移是否成立，
     *   按形态变化去猜「没变」就是猜错；一律正式重排。
     * @return 新的落位（章 + 页）；null = 不在当前章，或重排失败。
     */
    suspend fun reflowAfterContentChange(
        chapter: Int,
        prevPageCharStart: Int?,
        prevPageOriginalStart: Int?,
        changeOldStart: Int,
        changeOldEndExclusive: Int,
        structureChanged: Boolean = false,
    ): Pair<Int, PageSlice>? {
        val unit = unitAt(chapter) ?: return null
        if (prevPageCharStart == null || prevPageOriginalStart == null) {
            invalidateChapterContent(chapter)
            return null
        }
        val bc = layouter as? BoxChapterLayouter
        val oldTable = unit.paginationTable
        val oldPageIndex = oldTable?.let { pageIndexForChar(it.pages, prevPageCharStart) } ?: -1
        val oldPage = oldTable?.pages?.getOrNull(oldPageIndex)
        val canTryFast = !structureChanged && bc != null && oldTable != null && oldPage != null &&
            unit.inProgress == null && oldTable.paramHash == currentParamHash() &&
            viewW > 0 && viewH > 0 &&
            changeOldStart >= prevPageCharStart &&
            changeOldEndExclusive <= oldPage.charEnd

        // 内容变了：解析态与版式一律作废。磁盘表先留着——快路径判成功后才换成平移后的新表；
        // 判失败再走 [dropChapterContentCaches] 把它删掉重排。
        unit.evictParsedState()
        unit.invalidateLayout()
        ensureMarkup(chapter)
        // 有修订却没能重放（没有持久化结构的章）时不许走快路径：那时树还是原文，比出来必然「没变」。
        val revisionsApplied = !revisionSpaceMissing(chapter)

        if (canTryFast && unit.markup != null && revisionsApplied) {
            fastReflowPreservingPage(unit, bc!!, oldTable!!, oldPageIndex)?.let { return it }
        }

        // 正式重排：按改前页首锚定。
        dropChapterContentCaches(chapter)
        Logger.w(logTag, "revisions reflow ch=$chapter rev=${chapterContentRev(chapter)} page=$oldPageIndex")
        val target = renderedOffset(chapter, prevPageOriginalStart).coerceAtLeast(0)
        clearFlipDir("content-change")
        preemptForNavigation()
        val rebuilt = ensureChapterLayout(chapter, target, headLift = false) ?: return null
        rebuilt.inProgress?.let { ip ->
            val p = ip.currentSlice ?: return@let
            logJumpLanding("content-change", chapter)
            evictFarChapters(keep = chapter)
            return chapter to p
        }
        val page = pageForChar(rebuilt, target, nearestStart = true) ?: rebuilt.firstPage() ?: return null
        logJumpLanding("content-change", chapter)
        evictFarChapters(keep = chapter)
        return chapter to page
    }

    /**
     * 「页界没变」快路径：把改动后的内容只按当前页那一窗重塑一次，验证页界确实与平移后的表一致。
     *
     * 成立时：表原样留用（字符偏移平移、内容版本换新、写回磁盘），读者停在原页原位。
     * 不成立时回 null，不写表、不绑定任何显示态（由调用方删表重排）；这一窗顺带算出来的
     * 结构与块形状都是**新文字**的，重排时照常复用，不是白算。
     */
    private suspend fun fastReflowPreservingPage(
        unit: ChapterUnit,
        bc: BoxChapterLayouter,
        table: ChapterPaginationTable,
        pageIndex: Int,
    ): Pair<Int, PageSlice>? {
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val paramHash = currentParamHash()
        val t0 = platformNowMs()
        return layoutMutex.withLock {
            val markup = unit.markup ?: return@withLock null
            if (viewW <= 0 || viewH <= 0) return@withLock null
            bindChapterFor(unit)
            val prepare = bc.prepareLight(
                markup, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
                onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) },
                href = chapterHrefOf(unit),
                notes = notesForLayout(unit.chapterIndex),
                toRendered = { noteAnchorOf(unit.chapterIndex, it) },
            )
            // 段数变了（并段 / 拆段）⇒ 块下标整体错位，表一个字符偏移都不能按「平移」算。
            if (prepare.totalBlocks != table.totalBlocks) {
                Logger.w(logTag, "content-change fast miss ch=${unit.chapterIndex} blocks=${prepare.totalBlocks}/${table.totalBlocks}")
                return@withLock null
            }
            val delta = prepare.totalChars - table.totalChars
            val rec = table.pages[pageIndex]
            // 版本号必须换成新的：字符偏移尽管没动（delta=0 时表原样返回），内容版本也变了。
            val shifted = table.shiftCharsFrom(pageIndex, delta)
                .copy(contentRev = chapterContentRev(unit.chapterIndex))
            // 按**平移后的表**塑这一窗：当前页页首仍被钉在原页首（改动在它之后），页尾则是本地
            // 重新分页算出来的。拿它与「旧页尾 + 本章字数差」比，就是「每段行数有没有变」的硬判据
            // ——行数没变，页还是断在原来那一行，字符自然只挪了 delta；行数变了它就对不上。
            val product = bc.incrementalLayoutForPage(
                prepare = prepare,
                profile = profile,
                contentW = contentWidth,
                contentH = contentHeight,
                table = shifted,
                targetPage = pageIndex,
                pagesToShape = FAST_REFLOW_VERIFY_PAGES,
                cache = unitShapeCache(unit),
                // 预填的形状是**旧文字**塑出来的，内容版本一变就不许用（见 WindowPrefillShapes）。
                prefillL2 = windowPrefillShapesFor(unit, shifted),
            )
            val shaped = product.slices.getOrNull(pageIndex)
            val ok = shaped != null && shaped.firstLine >= 0 &&
                shaped.charStart == rec.charStart &&
                shaped.charEnd == rec.charEnd + delta
            if (!ok) {
                Logger.w(logTag, "content-change fast miss ch=${unit.chapterIndex} page=$pageIndex delta=$delta " +
                    "shaped=${shaped?.let { "[${it.charStart},${it.charEnd}) l=${it.firstLine}..${it.lastLineExclusive}" }} " +
                    "table=[${rec.charStart},${rec.charEnd})")
                return@withLock null
            }
            val upto = minOf(pageIndex + FAST_REFLOW_VERIFY_PAGES, shifted.pages.size)
            unit.bindPaginationTable(shifted)
            unit.bind(product.layout, product.slices)
            unit.shapedPageFrom = pageIndex
            unit.shapedPageTo = upto
            unit.pageCache[pageIndex] = ChapterUnit.PageProduct(product.layout, product.slices, paramHash)
            // 表跟着换新：内容版本变了，旧表文件读不回来；趁手上这份是对的，直接写回。
            val cache = cacheStore()
            if (cache != null && bookId >= 0) {
                val file = cache.file("book_$bookId", unit.chapterIndex, paramHash, shifted.contentRev)
                runCatching { writePaginationTable(cache, shifted, file) }
                    .onFailure { Logger.e(logTag, "content-change write FAIL ch=${unit.chapterIndex} ${it.message}") }
            }
            notePageCountKnown(unit.chapterIndex, paramHash, shifted.totalPages)
            // 提交后 UI 要立刻把改后的文字重新选起来（靠整章文本）。小章顺手算出来（百毫秒级），
            // 大章这一笔太贵，仍交给后台投影——选不中只是少一次高亮，页面本身已经对了。
            if (prepare.totalBlocks in 1..SMALL_CHAPTER_BLOCKS) {
                runCatching { unit.putTextProjection(prepare.chapterTextProjection()) }
            }
            scheduleChapterTextProjection(unit, profile, contentWidth, contentHeight)
            Logger.w(logTag, "content-change kept pagination ch=${unit.chapterIndex} page=$pageIndex delta=$delta " +
                "pages=${shifted.totalPages} t=${platformNowMs() - t0}ms")
            unit.chapterIndex to product.slices[pageIndex]
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // 正文修改 v3：提交计划与坐标换算（方案 §8.8 / §8.9 第 5～7 步）
    // ─────────────────────────────────────────────────────────────────

    /**
     * 选区上的行内结构（**展示空间**，相对选区起点）：正文修改卡回显标记文字、提交时补回属性用。
     *
     * 审阅视图也能取：那里的叶子（`structureCache`）就是审阅空间的，区间与 `textOf` 同尺；
     * 展示空间比它多一层嵌入批注字符，先按插入表剥离再查结构，返回的相对偏移也换回展示尺。
     * 卡片那侧再按 ¶ 痕迹把偏移剥成读者读的文字（`ReviewBreakText`）。
     */
    fun textEditSpans(chapter: Int, start: Int, endExclusive: Int): List<InlineMarkup.StyleSpan>? {
        val display = noteDisplayMap(chapter) ?: return currentTextEditSpans(chapter, start, endExclusive)
        val from = display.toRender(start)
        val to = display.toRender(endExclusive)
        val spans = currentTextEditSpans(chapter, from, to) ?: return null
        if (spans.isEmpty() || to <= from) return emptyList()
        val base = display.toDisplayStart(from)
        return spans.mapNotNull { sp ->
            val s = display.toDisplayStart(from + sp.start) - base
            val e = display.toDisplay(from + sp.endExclusive) - base
            if (e > s) InlineMarkup.StyleSpan(s, e, sp.sig) else null
        }
    }

    /** [textEditSpans] 的当前文字空间内核（渲染空间 / 审阅空间，不含嵌入批注字符）。 */
    private fun currentTextEditSpans(
        chapter: Int,
        start: Int,
        endExclusive: Int,
    ): List<InlineMarkup.StyleSpan>? {
        val unit = unitAt(chapter) ?: return null
        val bc = layouter as? BoxChapterLayouter ?: return null
        val contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        return runCatching {
            bc.inlineSpansOfRange(
                cssBundle = unit.cssBundle,
                profile = profile,
                contentW = contentW,
                contentH = contentH,
                structure = unit.structureCache,
                from = start,
                to = endExclusive,
            )
        }.onFailure {
            // 取不到结构就按纯文本开卡（行为与引入标记之前一致），失败本身记一条，方便日后查。
            Logger.w(logTag, "textEditSpans failed ch=$chapter [$start,$endExclusive) review=$reviewMode: ${it::class.simpleName}")
        }.getOrNull()
    }

    /**
     * 审阅视图里「读者拖选的是整表修订中的哪几行」（只给卡片用；其余情形返回 null）。
     *
     * 审阅空间的表格是「旧行 + 新行」的对照片：删掉的行（红字）还在原处、新加的行（绿字）
     * 插在中间。卡片要显示的是**改完的那张表**里的行，所以这里顺着行级对照
     * （[TableReviewPlan]）把拖到的行折回新表行号。
     *
     * 返回 null 的几种情形都退回「整表卡片」（老行为）：
     * - 不是审阅视图 / 不是整表修订 / 拿不到行级对照（且折不过去）；
     * - 拖到的正好是整张表（那就是整表卡片本身）。
     *
     * 拖到的是**被删掉的行**（红字）时给一个插入位置（[TableRowScope.isInsertion]）：
     * 卡片空白——上次编辑的结果就是这一行不存在；读者要补行就在空白里写。
     * 选中的行里混着删掉的行时，删掉的那几行不占位置，卡片只列留下来的行。
     *
     * 行级对照建不出来（本章的修订还没套上审阅空间 / 表格结构对不上）时不再直接退整表：
     * 按**当前显示空间**里拖到的那几行换算（见 [tableRowScopeOfDisplayedRows]）。
     */
    fun tableRowScope(chapter: Int, revisionId: Long, start: Int, endExclusive: Int): TableRowScope? {
        if (!reviewMode) return null
        val map = revisionMaps[chapter] ?: return null
        val r = map.revisions.firstOrNull { it.id == revisionId } ?: return null
        if (r.editedBlocks.firstOrNull()?.startsWith("T") != true) return null
        val rows = tableRowsOfRevision(r) ?: return null
        val plan = reviewTablePlans[chapter]?.get(revisionId)
        if (plan == null) {
            val scope = rowScopeOfDisplayedRows(chapter, r, rows.size, start, endExclusive)
            Logger.d(
                logTag,
                "tableRowScope no plan ch=$chapter rev=$revisionId [$start,$endExclusive) → " +
                    (scope?.let { "rows ${it.firstRow}..${it.lastRow}" } ?: "null (whole table)"),
            )
            return scope
        }
        // 读者拖到的区间是展示空间；行级对照的 overlay 长度是审阅空间（不含嵌入批注）。
        val display = noteDisplayMap(chapter)
        val reviewStart = display?.toRender(start) ?: start
        val reviewEnd = display?.toRender(endExclusive) ?: endExclusive
        val tableStart = map.reviewInterval(r).first
        val s = reviewStart - tableStart
        val e = reviewEnd - tableStart
        if (s < 0 || s >= e || e > plan.overlay.length) return null
        var at = 0
        var first = -1
        var last = -1
        for ((i, row) in plan.rows.withIndex()) {
            val rowStart = at
            at += row.textLength
            if (at <= s) continue
            if (rowStart >= e) break
            if (first < 0) first = i
            last = i
        }
        if (first < 0 || last < first) return null
        val newIndices = (first..last).map { plan.rows[it].newIndex }
        // 选中的行里可能有读者删掉的行（红字）：它们不占位置，卡片只列留下来的那几行。
        val kept = newIndices.filter { it >= 0 }
        if (kept.isEmpty()) {
            // 选中的整段都是红字（读者删掉的行）：输入区空白，位置 = 这段前面还剩几行新表。
            val at = plan.rows.take(first).count { it.newIndex >= 0 }
            if (at > rows.size) return null
            return TableRowScope(revisionId, at, at - 1)
        }
        if (kept.zipWithNext().any { (a, b) -> b != a + 1 }) return null
        val firstRow = kept.first()
        val lastRow = kept.last()
        if (firstRow < 0 || lastRow >= rows.size) return null
        // 整张表：照旧走整表卡片（行数 / 列数都能改）。
        if (firstRow == 0 && lastRow == rows.size - 1) return null
        return TableRowScope(revisionId, firstRow, lastRow)
    }

    /**
     * 没有行级对照时的退路：按**当前显示空间**里拖到的表格行换算成改完那张表的行号。
     *
     * 显示空间是改完的那张表（修订已套上）就按行号原样对；显示的是原书那张表
     * （本章的修订还没套上审阅空间）就按修订落库的行来源折回。
     */
    private fun rowScopeOfDisplayedRows(
        chapter: Int,
        r: TextRevision,
        rowCount: Int,
        start: Int,
        endExclusive: Int,
    ): TableRowScope? {
        // 修订已套上 ⇒ 显示的就是改完的那张表；没套上 ⇒ 显示的是原书那张表。
        val applied = unitAt(chapter)?.hasTextRevisions == true
        if (applied) {
            val scope = rowScopeOfTableBlocks(chapter, r, rowCount, start, endExclusive)
            if (scope != null) return scope
        }
        // 没有排版块可问（本章结构还没落盘）时，按整章文本投影的块尾找行边界：
        // 表格一行就是一个叶，块尾落在整表区间里的那几个就是行。
        if (applied) return null
        val unit = unitAt(chapter) ?: return null
        unit.chapterText() ?: return null
        val ends = unit.chapterTextBlockEnds() ?: return null
        if (ends.isEmpty()) return null
        // 章文本投影与块尾是展示空间；修订区间还在原书空间，先按修订 + 批注插入表换过来。
        val shown = renderedRange(chapter, r.charStart, r.charEnd)
        val shownEnd = shown.last + 1
        val bounds = ArrayList<IntRange>(8)
        var from = shown.first
        for (end in ends) {
            if (end <= from) continue
            if (from >= shownEnd) break
            val e = minOf(end, shownEnd)
            if (e > from) bounds += from until e
            from = e
        }
        if (from != shownEnd || bounds.isEmpty()) return null
        val to = minOf(endExclusive, shownEnd)
        var first = -1
        var last = -1
        for ((i, b) in bounds.withIndex()) {
            if (b.last + 1 <= start) continue
            if (b.first >= to) break
            if (first < 0) first = i
            last = i
        }
        if (first < 0 || last < first) return null
        return tableRowScopeOfDisplayedRows(r, rowCount, first..last, displayedIsNewTable = false)
    }

    /** 有排版块时按块找行（块自带整表区间，行号就是它在表里的位置）。 */
    private fun rowScopeOfTableBlocks(
        chapter: Int,
        r: TextRevision,
        rowCount: Int,
        start: Int,
        endExclusive: Int,
    ): TableRowScope? {
        val touched = textEditBlocks(chapter, start, endExclusive)
            ?.filter { it.table != null && it.tableRange != null }
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val tableRange = touched.first().tableRange ?: return null
        val all = textEditBlocks(chapter, tableRange.first, tableRange.last + 1)
            ?.filter { it.table != null }
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val picked = ArrayList<Int>(touched.size)
        for (b in touched) {
            val i = all.indexOfFirst { it.start == b.start && it.endExclusive == b.endExclusive }
            if (i < 0) return null
            if (picked.lastOrNull() != i) picked += i
        }
        if (picked.isEmpty()) return null
        if (picked.zipWithNext().any { (a, b) -> b != a + 1 }) return null
        return tableRowScopeOfDisplayedRows(r, rowCount, picked.first()..picked.last(), displayedIsNewTable = true)
    }

    /**
     * 行范围卡片（只改整表修订中的某几行）→ 整张表的卡片分段。
     *
     * 卡片里的行按位置顶替旧修订里的那几行，其余行原样带过来——提交侧于是又回到
     * 「整张表」那条路：网格校验、行来源折算、样式补回都不用另开一套。
     * 卡片里整行删空（空文字且没有格结构）= 删掉这一行；一行都不剩 = 删掉整张表。
     *
     * @return null = 行号越界 / 旧修订的行数据对不上（调用方就地提示）。
     */
    private fun expandTableRowScope(
        r: TextRevision,
        scope: TableRowScope,
        text: String,
        styles: List<InlineMarkup.StyleSpan>?,
        blocks: List<InlineMarkup.Segment>?,
    ): RowExpansion? {
        val rows = tableRowsOfRevision(r) ?: return null
        // `lastRow = firstRow - 1` 是**插入**（读者点的是删掉的行，输入区从空白开始）：不顶替任何行。
        if (scope.firstRow < 0 || scope.firstRow > rows.size) return null
        if (scope.lastRow < scope.firstRow - 1 || scope.lastRow >= rows.size) return null
        // 卡片一行一个块；老调用方只给整串文字时按 `\n` 切（与卡片同一口径）。
        val card = blocks?.takeIf { it.isNotEmpty() }
            ?: text.split('\n').map { InlineMarkup.Segment(it) }
        val replacement = ArrayList<InlineMarkup.Segment>(card.size)
        for (p in card) {
            when {
                p.table != null -> replacement += p
                // 整行删空：这一行从表里拿掉。
                p.text.isEmpty() -> continue
                // 混进了非表格行：交给规划层按标准提示拒（不在这里猜）。
                else -> replacement += p
            }
        }
        val merged = ArrayList<InlineMarkup.Segment>(rows.size + replacement.size)
        merged += rows.subList(0, scope.firstRow)
        merged += replacement
        merged += rows.subList(scope.lastRow + 1, rows.size)
        // 卡片文字行与行之间隔一个 `\n`：前面那几行整体后移，行内结构才能落回正确的位置。
        val shift = rows.subList(0, scope.firstRow).sumOf { it.text.length } + scope.firstRow
        val moved = styles?.mapNotNull { sp ->
            val start = sp.start + shift
            val end = sp.endExclusive + shift
            if (end > start) InlineMarkup.StyleSpan(start, end, sp.sig) else null
        }
        return RowExpansion(
            // 一行不剩 = 删掉整张表：给一个空行，规划层才认得出「整表删空」。
            segments = if (merged.isEmpty()) listOf(InlineMarkup.Segment("")) else merged,
            styles = moved,
        )
    }

    /** 行范围卡片拼回整张表的结果（卡片分段 + 平移后的行内结构）。 */
    private class RowExpansion(
        val segments: List<InlineMarkup.Segment>,
        val styles: List<InlineMarkup.StyleSpan>?,
    )

    /**
     * 选区涉及的各块（渲染空间）：正文修改卡按它回显每行的块标记。
     *
     * 审阅视图照给：块形态是**元素**的属性（`p` / `h1` / `li` / `pre`），与文字是哪把尺无关；
     * 排版叶也还是同一批（审阅只是把叶的文字换成「原文 + 新字」）。读者就在审阅视图里改字，
     * 形态不跟着走，那一排块标记等于白写。
     */
    fun textEditBlocks(chapter: Int, start: Int, endExclusive: Int): List<TextEditBlock>? {
        val unit = unitAt(chapter) ?: return null
        val bc = layouter as? BoxChapterLayouter ?: return null
        val display = noteDisplayMap(chapter)
        val rawEnds = unit.chapterTextBlockEnds()
        val renderEnds = if (display == null) {
            rawEnds
        } else {
            rawEnds?.let { ends -> IntArray(ends.size) { display.toRender(ends[it]) } }
        }
        val from = display?.toRender(start) ?: start
        val to = display?.toRender(endExclusive) ?: endExclusive
        val blocks = runCatching {
            bc.blockKindsOfRange(
                cssBundle = unit.cssBundle,
                profile = profile,
                contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16),
                contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16),
                structure = unit.structureCache,
                blockEnds = renderEnds,
                from = from,
                to = to,
            )
        }
            .onFailure {
                Logger.w(logTag, "textEditBlocks failed ch=$chapter [$start,$endExclusive): ${it::class.simpleName}")
            }
            .getOrNull() ?: return null
        if (display == null) return blocks
        // 结构查询在渲染 / 审阅空间；对外块区间（表格行扩选、块首判定、选框）都用展示空间。
        return blocks.map { b ->
            val s = display.toDisplayStart(b.start)
            val e = display.toDisplayStart(b.endExclusive)
            b.copy(
                start = s,
                endExclusive = maxOf(s, e),
                tableRange = b.tableRange?.let { tr ->
                    val ts = display.toDisplayStart(tr.first)
                    val te = display.toDisplayStart(tr.last + 1)
                    ts until maxOf(ts, te)
                },
            )
        }
    }

    /**
     * 纯计算一次正文修改：校验 + 按叶拆段 + 与旧修订合并 + 公共前后缀裁剪。
     *
     * 入参 [displayStart] / [displayEndExclusive] 是**展示空间**（与 `chapterText` / 选区 / `PageSlice` 同尺）；
     * 入口先剥离嵌入批注换回当前文字空间（渲染 / 审阅），规划仍在当前空间做。
     * [text] 是输入区文字（跨段时用 `\n` 分隔，结果段数 = 换行符数 + 1）。
     * [blocks] 是卡片**按块切好**的分段（一块形态 + 一块文字）；null = 老调用方。不落库、不改内存。
     * [rowScope] 非空 = 审阅视图里只改整表修订中的某几行（卡片只列那几行），提交仍按整张表算。
     */
    fun planTextEdit(
        chapter: Int,
        displayStart: Int,
        displayEndExclusive: Int,
        text: String,
        styles: List<InlineMarkup.StyleSpan>? = null,
        blocks: List<InlineMarkup.Segment>? = null,
        rowScope: TableRowScope? = null,
    ): TextEditPlan {
        if (bookId < 0) return TextEditPlan.Rejected("书还没打开")
        val unit = unitAt(chapter) ?: return TextEditPlan.Rejected("本章尚未载入")
        val display = noteDisplayMap(chapter)
        val displayText = unit.chapterText() ?: return TextEditPlan.Rejected("本章内容尚未就绪")
        // 入参 / 选区是展示空间；规划与结构查询都在当前文字空间（渲染 / 审阅，不含嵌入批注）。
        // 入口先剥离嵌入批注，块尾同样换回当前空间，文本剪掉批注字后与结构同尺。
        val chapterText = stripEmbeddedNotes(displayText, display)
        val rawBlockEnds = unit.chapterTextBlockEnds()
        val blockEnds = if (display == null) {
            rawBlockEnds
        } else {
            rawBlockEnds?.let { ends -> IntArray(ends.size) { display.toRender(ends[it]) } }
        }
        val start = display?.toRender(displayStart) ?: displayStart
        val endExclusive = display?.toRender(displayEndExclusive) ?: displayEndExclusive
        val map = revisionMaps[chapter] ?: ChapterRevisionMap.EMPTY
        val now = platformNowMs()
        // 预归一要每叶的 `white-space`：拿不到（尚未绑定结构 / 非盒式排版）就退回普通模式。
        val leaves = unit.structureCache.leaves
        val wsOf: ((orilumn.reader.engine.html.MarkupElement) -> orilumn.reader.engine.css.WhiteSpace)? =
            (layouter as? BoxChapterLayouter)?.let { bc ->
                if (leaves.isEmpty()) null else runCatching {
                    bc.whiteSpaceResolver(
                        cssBundle = unit.cssBundle,
                        profile = profile,
                        contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16),
                        contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16),
                        structure = unit.structureCache,
                    )
                }.getOrNull()
            }
        val wsOfLeaf: (Int) -> orilumn.reader.engine.css.WhiteSpace = { i ->
            val leaf = leaves.getOrNull(i)
            if (leaf != null && wsOf != null) {
                wsOf(leaf)
            } else {
                orilumn.reader.engine.css.WhiteSpace.NORMAL
            }
        }
        val mergeableLeaf: (Int) -> Boolean = { i ->
            val leaf = leaves.getOrNull(i)
            leaf != null && orilumn.reader.engine.revision.RevisionBlocks.mergeableLeaf(leaf)
        }
        // 读者解析出来的样式区间（相对输入文字，属性已由调用方按原选区结构补回）：
        // 随修订一起落库。null = 这次提交没有样式信息（老路径：新字挂左邻）。
        val replacementStyles = styles
        // 当前文字空间（正常视图 = 渲染空间，审阅视图 = 审阅空间）上的一次规划。
        fun planInCurrentSpace(): TextEditPlan = TextEditPlanner.plan(
            bookId = bookId,
            chapter = chapter,
            chapterText = chapterText,
            blockEnds = blockEnds,
            start = start,
            endExclusive = endExclusive,
            replacement = text,
            map = map,
            groupId = now,
            now = now,
            replacementStyles = replacementStyles,
            wsOfLeaf = wsOfLeaf,
            mergeableLeaf = mergeableLeaf,
            blocks = blocks,
            currentKindOf = { i -> leaves.getOrNull(i)?.let { BlockKind.ofElement(it) } },
            // 「这一段现在的行内结构」：文字一字没改的块靠它判断结构也一模一样，
            // 不判就会白落一条内容相同的修订（跨块改字时每块带行内标记的段落都会中招）。
            currentSpansOf = { from, to -> currentTextEditSpans(chapter, from, to) },
            imageLeaf = { i -> leaves.getOrNull(i)?.tag == "img" },
            tableOfLeaf = { i ->
                val row = leaves.getOrNull(i)
                val bc = layouter as? BoxChapterLayouter
                if (row?.tag != "tr" || bc == null) {
                    null
                } else {
                    bc.tableRowInfoOf(
                        cssBundle = unit.cssBundle,
                        profile = profile,
                        contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16),
                        contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16),
                        structure = unit.structureCache,
                        row = row,
                    )
                }
            },
            // 整表修改：卡片把选区扩到整张表，规划层据此判断「这次改的是不是一整张表」。
            tableRangeOf = { i ->
                val bc = layouter as? BoxChapterLayouter
                if (leaves.getOrNull(i)?.tag != "tr" || bc == null) {
                    null
                } else {
                    bc.tableRangeOf(unit.structureCache, blockEnds, i)
                }
            },
        )
        if (!reviewMode) return toDisplayRange(chapter, planInCurrentSpace())
        // 审阅视图里只改整表修订中的某几行：卡片只列那几行，提交仍按**整张表**算。
        // 先把卡片里的行拼回整张表（其余行从旧修订里原样带过来），再走下面整表那条路，
        // 网格校验、行来源折算、样式补回全都照旧。
        val scopeRevision = rowScope?.let { sc -> map.revisions.firstOrNull { it.id == sc.revisionId } }
        if (rowScope != null && scopeRevision == null) {
            return TextEditPlan.Rejected("这张表上的修改已经不在了，请重新选中再改")
        }
        val expansion = if (rowScope != null && scopeRevision != null) {
            expandTableRowScope(scopeRevision, rowScope, text, styles, blocks)
                ?: return TextEditPlan.Rejected("这张表上的修改记录不完整，请先撤掉它再改")
        } else {
            null
        }
        // 审阅视图里的表格：表上压着整表结构修订（`editedBlocks` 首码大写 `T`）时，卡片打开的
        // 是**改完的那张表**（见宿主 `textRevisionEditRange` / `tryOpenReviewEditAt`），这里按
        // 原书区间重算。行来源要沿用旧修订的（`previousTable`），否则第一次改过的行会被当成新行。
        // 判据只看原书空间：选区换算回原书后落在某条整表修订的区间里，就说明点的是这张表。
        // 行范围卡片（[expansion] 非空）认的就是那一条修订，区间 / 行来源都直接取它。
        val originalStart = if (scopeRevision != null && expansion != null) {
            scopeRevision.charStart
        } else {
            map.toOriginalFromReview(start)
        }
        val originalEnd = if (scopeRevision != null && expansion != null) {
            scopeRevision.charEnd
        } else {
            map.toOriginalFromReview(endExclusive)
        }
        val previousTable = if (scopeRevision != null && expansion != null) {
            scopeRevision
        } else {
            map.revisions.firstOrNull { r ->
                r.editedBlocks.firstOrNull()?.startsWith("T") == true &&
                    originalStart >= r.charStart && originalEnd <= r.charEnd
            }
        }
        // 审阅空间里改字：页面文字是「原文 + 新文字」的展示版，但落库的修订必须按**原书空间**算
        // ——新文字替换的是原区间，不是「原文 + 新文字」那一串。所以先把章文本 / 块尾剪回原书空间
        // （剪掉新文字），选区换成原书区间（只选到新添的文字时抬到那条修订的原区间），再按普通规则提交；
        // 被碰到的旧修订整条删掉（新文字替换了它们覆盖的原区间）。
        val originalText = map.originalTextFromReview(chapterText)
        val originalEnds = blockEnds?.let { ends -> IntArray(ends.size) { map.toOriginalFromReview(ends[it]) } }
        val originalSel = if (expansion != null) {
            originalStart until originalEnd
        } else {
            map.originalEditRangeFromReview(start, endExclusive)
        }
        // 行范围卡片改了整张表：这一条修订整段作废（与「整表卡片」同一口径），
        // 否则表里其他改过的行会被当成新行、原有的行 / 格样式就丢了。
        val absorbed = if (expansion != null && previousTable != null) {
            val rr = map.reviewInterval(previousTable)
            map.revisionsTouchingReview(rr.first, rr.last + 1)
        } else {
            map.revisionsTouchingReview(start, endExclusive)
        }
        // 只选中「新添的文字」、而那条修订本来就是纯插入时，原书那一处一个字都没有（原区间是空的）：
        // 换算是等价的，按替换提交会被当成「没选字」拒掉。这一处改的是「插入什么」，
        // 按纯插入提交（撤掉旧插入、在原位置落一条新插入，方案 v3.1）。
        val insertionAt = if (originalSel.isEmpty()) {
            val point = absorbed.firstOrNull { it.isInsertion }?.charStart
                ?: return TextEditPlan.Rejected("请先选择要修改的文字")
            point
        } else {
            null
        }
        val base = if (insertionAt != null) {
            TextEditPlanner.planInsertion(
                bookId = bookId,
                chapter = chapter,
                chapterText = originalText,
                at = insertionAt,
                replacement = text,
                blockEnds = originalEnds,
                groupId = now,
                now = now,
                replacementStyles = replacementStyles,
                wsOfLeaf = wsOfLeaf,
                // 匿名 run（段落之外的零散文字）里插入的换行落成叶内 `<br>`，不拆块。
                mergeableLeaf = mergeableLeaf,
            )
        } else {
            TextEditPlanner.plan(
                bookId = bookId,
                chapter = chapter,
                chapterText = originalText,
                blockEnds = originalEnds,
                start = originalSel.first,
                endExclusive = originalSel.last + 1,
                replacement = text,
                // 旧修订单独删（见下）：这里给空表，让算法按「改原书这一段」算最小修订。
                map = ChapterRevisionMap.EMPTY,
                groupId = now,
                now = now,
                // 读者写出的行内标记同样要跟着落库：这一条修订的文字就是卡里的文字，
                // 区间本来就以它为尺，审阅视图也不例外。行范围卡片（[expansion]）的文字是
                // 拼回整张表之后的，样式也一起平移过。
                replacementStyles = expansion?.styles ?: replacementStyles,
                wsOfLeaf = wsOfLeaf,
                mergeableLeaf = mergeableLeaf,
                // 块级形态在这一支同样要落：读者就在审阅视图里改字，形态不跟着走等于白改。
                // 这里给的是「原书空间」的区间与块尾，但块的下标与排版叶一一对应（审阅只是把叶的
                // 文字换成「原文 + 新字」），所以叶下标仍按同一份结构取形态。
                blocks = expansion?.segments ?: blocks,
                currentKindOf = { i -> leaves.getOrNull(i)?.let { BlockKind.ofElement(it) } },
                // 同上：审阅空间的「现在结构」要把原书区间换算过去。这一段里压着修订时两边
                // 坐标对不上（新旧文字并列），给 null 退回老口径——多写一条，绝不误删结构。
                currentSpansOf = { from, to ->
                    val clear = map.revisions.none { r -> r.charStart < to && r.charEnd > from }
                    if (!clear) {
                        null
                    } else {
                        val rFrom = map.toReview(from, crossInsertions = true)
                        val rTo = map.toReview(to, crossInsertions = false)
                        if (rTo <= rFrom) null else currentTextEditSpans(chapter, rFrom, rTo)
                    }
                },
                imageLeaf = { i -> leaves.getOrNull(i)?.tag == "img" },
                tableOfLeaf = { i ->
                    val row = leaves.getOrNull(i)
                    val bc = layouter as? BoxChapterLayouter
                    if (row?.tag != "tr" || bc == null) {
                        null
                    } else {
                        bc.tableRowInfoOf(
                            cssBundle = unit.cssBundle,
                            profile = profile,
                            contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16),
                            contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16),
                            structure = unit.structureCache,
                            row = row,
                        )
                    }
                },
                // 审阅视图里改整表：选区 / 块尾都按原书空间算，叶起点也要换回原书空间
                // （审阅空间的起点被前面的修订撑开过），否则整表区间会错位。
                tableRangeOf = { i ->
                    val bc = layouter as? BoxChapterLayouter
                    val structure = unit.structureCache
                    if (leaves.getOrNull(i)?.tag != "tr" || bc == null) {
                        null
                    } else {
                        val originalStarts = LongArray(structure.globalCharStarts.size) {
                            map.toOriginalFromReview(structure.globalCharStarts[it].toInt()).toLong()
                        }
                        bc.tableRangeOf(structure, originalEnds, i, starts = originalStarts)
                    }
                },
                previousTable = previousTable,
            )
        }
        if (base !is TextEditPlan.Ready) return base
        val absorbedIds = absorbed.map { it.id }
        val absorbedSet = absorbedIds.toHashSet()
        // 改完重选哪一段：按**审阅空间**给回这一处修订整段（旧修订已删、新修订刚加，得按新表算）。
        // 审阅空间是「原文照排 + 改动就地插入」，所以这一段就是「原文那一段 + 新写的字」。
        val sel = runCatching {
            val kept = map.revisions.filter { it.id !in absorbedSet }
            val fresh = base.inserted
            // 对齐用的「原书那一串」：旧修订沿用打开时投影出来的那份，新落的那几条按原书文本截。
            val texts = HashMap<orilumn.reader.data.revision.TextRevision, String>(kept.size * 2)
            val kinds =
                HashMap<orilumn.reader.data.revision.TextRevision, List<BlockKind>>(kept.size * 2)
            val spans = HashMap<
                orilumn.reader.data.revision.TextRevision,
                List<InlineMarkup.StyleSpan>,
                >(kept.size * 2)
            for (r in kept) {
                map.originalTexts[r]?.let { texts[r] = it }
                map.originalKinds[r]?.let { kinds[r] = it }
                map.originalSpans[r]?.let { spans[r] = it }
            }
            for (r in fresh) {
                if (r.charEnd <= originalText.length) texts[r] = originalText.substring(r.charStart, r.charEnd)
            }
            val newMap = ChapterRevisionMap(
                kept + fresh,
                // 段界痕迹要用**原书**块尾定位：这里给的是剪回原书空间的块尾。
                originalBlockEnds = originalEnds ?: map.originalBlockEnds,
                originalTexts = texts,
                originalKinds = kinds,
                originalSpans = spans,
            )
            val first = fresh.firstOrNull()
            if (first == null) {
                newMap.toReview(originalSel.first) until newMap.toReview(originalSel.first)
            } else {
                newMap.reviewInterval(first)
            }
        }.getOrNull() ?: (map.toReview(originalSel.first) until map.toReview(originalSel.first))
        val result = base.copy(
            deletedIds = absorbedIds + base.deletedIds,
            renderedStart = sel.first,
            renderedEndExclusive = maxOf(sel.first, sel.last + 1),
            noop = base.noop && absorbedIds.isEmpty(),
        )
        return toDisplayRange(chapter, result)
    }

    /**
     * 一次提交里有多段（审阅视图里表格和别的文字一起选）：**逐段规划，合成一份计划**。
     *
     * 每段各自按当前显示空间算（与 [planTextEdit] 同一套规则），区间互不重叠；合起来仍是一份
     * [TextEditPlan.Ready]——一次事务删旧修订、插新修订，宿主只重排一次（见 [TextEditPart]）。
     * 任何一段被拒就整单拒（卡片不关、正文不动），不留半截修改。
     */
    fun planTextEditParts(chapter: Int, parts: List<TextEditPart>): TextEditPlan {
        if (parts.isEmpty()) return TextEditPlan.Rejected("请先选择要修改的文字")
        val deleted = LinkedHashSet<Long>()
        val inserted = ArrayList<TextRevision>()
        var start = Int.MAX_VALUE
        var end = -1
        for (part in parts) {
            val plan = planTextEdit(
                chapter,
                part.start,
                part.endExclusive,
                part.text,
                part.styles,
                part.blocks,
                part.rowScope,
            )
            when (plan) {
                is TextEditPlan.Rejected -> return plan
                is TextEditPlan.Ready -> {
                    deleted += plan.deletedIds
                    inserted += plan.inserted
                    start = minOf(start, plan.renderedStart)
                    end = maxOf(end, plan.renderedEndExclusive)
                }
            }
        }
        if (end < start) return TextEditPlan.Rejected("请先选择要修改的文字")
        return TextEditPlan.Ready(
            chapter = chapter,
            deletedIds = deleted.toList(),
            inserted = inserted,
            renderedStart = start,
            renderedEndExclusive = end,
            noop = inserted.isEmpty() && deleted.isEmpty(),
        )
    }

    /**
     * 阅读面拿回来的修订可能是宿主换过展示坐标的副本（`textRevisionsForChapter` 给点按 / 卡片用，
     * 删除时又原样递回来）：先按 id 找回修订表里那份原书空间的条目，换算才不会被展示坐标二次平移。
     */
    private fun canonicalRevision(chapter: Int, revision: orilumn.reader.data.revision.TextRevision):
        orilumn.reader.data.revision.TextRevision {
        val map = revisionMaps[chapter] ?: return revision
        map.revisions.firstOrNull { it === revision || it == revision }?.let { return it }
        if (revision.id != 0L) {
            map.revisions.firstOrNull { it.id == revision.id }?.let { return it }
        }
        return revision
    }

    /**
     * 本章某条修订在**展示空间**占的区间（当前文字空间 + 嵌入批注字符；审阅视图下是原区间 +
     * 紧随其后的新文字）。宿主与阅读面都按展示坐标点按 / 选区 / 删除，内部先算当前空间再换算。
     */
    fun textRevisionRange(chapter: Int, revision: orilumn.reader.data.revision.TextRevision): IntRange {
        val r = canonicalRevision(chapter, revision)
        val map = revisionMaps[chapter]
        val raw = when {
            map == null -> r.charStart until r.charEnd
            reviewMode -> map.reviewInterval(r)
            else -> map.renderedInterval(r)
        }
        return currentRangeToDisplay(chapter, raw)
    }

    /**
     * 点按 / 开卡用的修订区间（展示空间）：审阅视图下是这条修订的**整段**（提交时那段选区的
     * 原文 + 新文字），正常视图不受影响（同 [textRevisionRange]）。
     *
     * 修改卡带出的是「改后的整段文字」（`editedText`），冻结区间必须与它同尺：只给最小修订
     * （裁掉公共前后缀之后的那几个字）会出现「卡里有多出来的原文、选区里没有」，删原文 / 改旧内容
     * 提交无效（D-36 补记）。
     */
    fun textRevisionEditRange(chapter: Int, revision: orilumn.reader.data.revision.TextRevision): IntRange {
        val r = canonicalRevision(chapter, revision)
        val map = revisionMaps[chapter]
        val raw = when {
            map == null -> r.charStart until r.charEnd
            reviewMode -> map.reviewSegmentInterval(r)
            else -> map.renderedSegmentInterval(r)
        }
        return currentRangeToDisplay(chapter, raw)
    }

    /**
     * 一条修订在**当前文字空间**里「这一段的当前结果」：与 [textRevisionEditRange] 给的那段区间
     * 逐字对齐的那串字（修改卡初值、提交回填都用它）。
     *
     * 正常视图与「区间就是最小修订」时就是 `text` 本身。审阅视图里区间常被撑到**整段**
     * （两端被裁掉的公共字也带上，见 [ChapterRevisionMap.reviewSegmentInterval]），那时
     * `text` 只是最小替换文字——拿它当整段的内容，卡里会凭空少掉这一整段没改的字，提交时
     * 那几个字就真被删掉了。整段与最小一致时 `editedText` 才与 `text` 等价（`segmentSides`
     * 反推成功才撑段），所以只在撑段时取它。
     */
    fun textRevisionReviewText(chapter: Int, revision: orilumn.reader.data.revision.TextRevision): String {
        val r = canonicalRevision(chapter, revision)
        val map = revisionMaps[chapter] ?: return r.text
        if (!reviewMode) {
            // 正常视图：整段比最小修订宽时，卡片要的是整段的当前结果（最小替换文字配整段区间，
            // 卡里会少掉两端没改的字）。整段就是最小修订时仍是 `text`，与修复前一致。
            if (map.renderedSegmentInterval(r) == map.renderedInterval(r)) return r.text
            return r.editedText.ifEmpty { r.text }
        }
        if (map.reviewSegmentInterval(r) == map.reviewInterval(r)) return r.text
        return r.editedText.ifEmpty { r.text }
    }

    /**
     * 一条修订**原来**盖着的行内结构（坐标相对它的 `charStart`）。
     *
     * 与审阅视图的格式痕迹同一份来源（[ChapterRevisionMap.originalSpans]）：修改卡重开旧修订时
     * 靠它认出「读者这一次新写的标记」，把整段覆盖的新标记照实摊开，书本来就有的保持隐形。
     * 取不到（本章结构未载入 / 老数据没有投影）返回 null，卡片按纯文本开卡。
     *
     * 只给**文字逐字没变**（替换文本与原区间等长）的修订：只有这种修订两头坐标才对得上，
     * 别的修订回比没有意义。判据用**落库那条**的区间，不能用宿主发给阅读面的那份——
     * 审阅视图里那份的区间是「原文 + 痕迹 + 新字」，比替换文本长。
     */
    fun textRevisionOriginalSpans(
        chapter: Int,
        revisionId: Long,
    ): List<InlineMarkup.StyleSpan>? {
        val map = revisionMaps[chapter] ?: return null
        val r = map.revisions.firstOrNull { it.id == revisionId } ?: return null
        if (r.originalLength == 0 || r.text.length != r.originalLength) return null
        // 整段比最小修订宽时，卡片带出的是整段文字，这份结构只按最小修订记的，偏移对不上。
        val whole = r.editRange
        if (whole != null && (whole.first != r.charStart || whole.last + 1 != r.charEnd)) return null
        return map.originalSpans[r]
    }

    /**
     * 一条修订在**审阅空间**里的样子（修订清单的行摘要用）：与正文审阅视图**同一份**数据。
     *
     * 清单一行要画得与审阅视图完全一致（绿 `**`、划掉的红 `## `、¶），所以两边都从
     * [ChapterRevisionMap.reviewExcerpt] 取：只改了标记的修订按快照做字符差异本来就是一片空白，
     * 另算一套永远对不上。
     *
     * 取不到（本章结构未载入 / 老数据没有原文投影 / 快照反推不出整段）返回 null，清单退回
     * 「原文 / 改文」快照对齐——与正常视图无关：审阅视图没打开时这份数据照样成立。
     */
    fun reviewExcerptOf(chapter: Int, revisionId: Long): ReviewOverlay.Excerpt? {
        val map = revisionMaps[chapter] ?: return null
        val r = map.revisions.firstOrNull { it.id == revisionId } ?: return null
        return map.reviewExcerpt(r)
    }

    /** 本章内容版本（0 = 无修订）：宿主 / 分页表 / 页数 / 快照的失效判据。 */
    fun contentRevOf(chapter: Int): Long = chapterContentRev(chapter)

    /**
     * 本章当前**画面上的文字**是否真的带修订（修订表里有 ≠ 树里套上了）。
     *
     * 只差一种情况：章树已载入却是原文（结构缺失 / 重放失败，见 [replayRevisionsOnFreshStructure]）。
     * 那时若仍按修订表换算偏移，读者会在**原文**上看到被挪过的标注 / 选区 / 书签
     * （真机复报：改一处字，下面一串批注全部错位）。所以换算按树里真实的那份文字判：
     *  - 树还没载入 ⇒ 按修订表（载入即套上，跳转/清单换算照常）；
     *  - 树已载入、修订也套上了 ⇒ 按修订表；
     *  - 树已载入、却是原文 ⇒ 恒等（书里显示什么，偏移就是什么）。
     */
    private fun revisionSpaceActive(chapter: Int): Boolean {
        if (revisionMaps[chapter]?.isEmpty != false) return false
        val unit = unitAt(chapter) ?: return false
        return unit.markup == null || unit.hasTextRevisions
    }

    /**
     * 本章有修订却没重放上（树是原文）：此刻排出来的字符偏移是**原文**的，任何按内容版本
     * 落盘的产物（分页表 / 页快照）都不许写 —— 写了就把旧文字的分页钉在新版本号上，
     * 下次开书（结构就绪、修订套上了）会按它取页，文字与页界整体错位。
     */
    private fun revisionSpaceMissing(chapter: Int): Boolean =
        revisionMaps[chapter]?.isEmpty == false && !revisionSpaceActive(chapter)

    /**
     * 原书偏移 → **展示**偏移（章内）。
     *
     * ⚠ 命名债（方案 §2.1）：函数名里的 `rendered` 现在指「屏幕/展示」这一侧 —— UI、选区、命中、
     * `PageSlice`、`DrawLine` 都是展示空间，所以对外必须给展示坐标；内部先原书→渲染，再渲染→展示。
     */
    fun renderedOffset(chapter: Int, original: Int): Int {
        val r = renderOffsetOf(chapter, original)
        val map = noteDisplayMap(chapter) ?: return r
        return map.toDisplay(r)
    }

    /** 展示偏移 → 原书偏移（先展示→渲染，再渲染→原书）；落在批注内部的点钳到锚点。 */
    fun originalOffset(chapter: Int, rendered: Int): Int {
        val r = noteDisplayMap(chapter)?.toRender(rendered) ?: rendered
        return originalOffsetOfRendered(chapter, r)
    }

    /**
     * 展示偏移落在哪条**嵌入批注的文字**里（返回批注 id / `NoteSpec.key`）；不是批注字回 null。
     *
     * 点按开卡用：正文里的批注字排在原标注区间之后，按原标注区间命不中它。
     */
    fun noteKeyAtDisplay(chapter: Int, display: Int): Long? =
        noteDisplayMap(chapter)?.keyAt(display)

    /**
     * 折叠批注浮窗的段落度量：按展示空间标注区间 [start, endExclusive)（与
     * `annotationsForChapter` 同尺）回到原书锚点，再取锚点叶在当前 profile 下的已解析字号 /
     * 行高倍率 / 首行缩进 / 段前距（与嵌入多行批注同一份级联，方案 §8.5）。宿主不支持或本章
     * 结构未就绪时返回 null，浮窗退回默认行高。
     */
    fun noteAnchorMetrics(chapter: Int, start: Int, endExclusive: Int): NoteAnchorMetrics? {
        val unit = unitAt(chapter) ?: return null
        val markup = unit.markup ?: return null
        val bc = layouter as? BoxChapterLayouter ?: return null
        if (viewW <= 0 || viewH <= 0) return null
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val range = originalRange(chapter, start, endExclusive)
        val originalEnd = if (range.isEmpty()) range.first else range.last + 1
        val renderedAnchor = noteAnchorOf(chapter, originalEnd).coerceAtLeast(0)
        val cache = unit.structureCache
        val hasStructure = cache.lock.withLock {
            cache.leaves.isNotEmpty() && cache.globalCharStarts.size == cache.leaves.size
        }
        if (!hasStructure) {
            // 极端降级（快照命中且结构被驱逐）：先补一次轻准备把叶表 / 起点建好。
            val ok = runCatching {
                bc.prepareLight(
                    markup, unit.cssBundle, profile, contentWidth, cache, contentHeight,
                    onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) },
                    href = chapterHrefOf(unit),
                    notes = notesForLayout(chapter),
                    toRendered = { noteAnchorOf(chapter, it) },
                )
            }.isSuccess
            if (!ok) return null
        }
        return bc.noteAnchorMetrics(
            unit.cssBundle, profile, contentWidth, cache, contentHeight, renderedAnchor,
        )
    }

    /** 原书区间 → **展示**区间（区间起点不吞掉锚在它上面的批注，末端不含锚在同一处的批注）。 */
    fun renderedRange(chapter: Int, start: Int, endExclusive: Int): IntRange {
        val rr = renderRangeOf(chapter, start, endExclusive)
        val map = noteDisplayMap(chapter) ?: return rr
        val s = map.toDisplayStart(rr.first)
        val e = map.toDisplay(rr.last + 1)
        return s until maxOf(s, e)
    }

    /** 当前文字空间（渲染 / 审阅）区间 → **展示**区间；与 [renderedRange] 同一套边界口径。 */
    private fun currentRangeToDisplay(chapter: Int, range: IntRange): IntRange {
        val map = noteDisplayMap(chapter) ?: return range
        val s = map.toDisplayStart(range.first)
        val e = map.toDisplay(range.last + 1)
        return s until maxOf(s, e)
    }

    /** 修改计划里的结果区间是当前文字空间偏移：交给阅读面前换成展示空间。 */
    private fun toDisplayRange(chapter: Int, plan: TextEditPlan): TextEditPlan {
        if (plan !is TextEditPlan.Ready) return plan
        val map = noteDisplayMap(chapter) ?: return plan
        val s = map.toDisplayStart(plan.renderedStart)
        val e = if (plan.renderedEndExclusive <= plan.renderedStart) {
            s
        } else {
            map.toDisplay(plan.renderedEndExclusive)
        }
        return plan.copy(renderedStart = s, renderedEndExclusive = maxOf(s, e))
    }

    /** 展示空间章文本剥掉嵌入批注字符，得到当前文字空间（渲染 / 审阅）文本。 */
    private fun stripEmbeddedNotes(text: String, map: NoteDisplayMap?): String {
        if (map == null) return text
        val spans = map.spans()
        if (spans.isEmpty()) return text
        val out = StringBuilder(text.length)
        var from = 0
        var k = 0
        while (k + 1 < spans.size) {
            val s = spans[k].coerceIn(0, text.length)
            val e = spans[k + 1].coerceIn(s, text.length)
            if (s > from) out.append(text, from, s)
            from = maxOf(from, e)
            k += 2
        }
        if (from < text.length) out.append(text, from, text.length)
        return out.toString()
    }

    /** 展示区间 → 原书区间。 */
    fun originalRange(chapter: Int, start: Int, endExclusive: Int): IntRange {
        val map = noteDisplayMap(chapter) ?: return originalRangeOfRendered(chapter, start, endExclusive)
        val s = map.toRender(start)
        val e = map.toRender(endExclusive)
        return originalRangeOfRendered(chapter, s, e)
    }

    /** 原书偏移 → 渲染偏移（修订空间；批注嵌入之前的正典口径，方案里的「渲染空间」）。 */
    private fun renderOffsetOf(chapter: Int, original: Int): Int {
        if (!revisionSpaceActive(chapter)) return original
        val map = revisionMaps[chapter] ?: return original
        return if (reviewMode) map.toReview(original) else map.toRendered(original)
    }

    /**
     * 批注嵌入锚点（方案 §2.3）：**被标注原文的渲染末端**，不越过正好压在这里的纯插入。
     *
     * 与 [renderOffsetOf] 只差「锚点正好压着一条纯插入」这一刻：读者在那里补的换行 / 新字排在
     * 被标注的原文**之后**，批注跟着原文走，必须停在插入之前——越过它，批注就被排到下一行
     * （或下一段）的开头。口径与 [renderedRange] 的区间末端一致（`crossInsertions = false`）：
     * 高亮画到哪个字为止，批注就挂在哪之后。
     */
    private fun noteAnchorOf(chapter: Int, originalEnd: Int): Int {
        if (!revisionSpaceActive(chapter)) return originalEnd
        val map = revisionMaps[chapter] ?: return originalEnd
        return if (reviewMode) {
            map.toReview(originalEnd, crossInsertions = false)
        } else {
            map.toRendered(originalEnd, crossInsertions = false)
        }
    }

    private fun originalOffsetOfRendered(chapter: Int, rendered: Int): Int {
        if (!revisionSpaceActive(chapter)) return rendered
        val map = revisionMaps[chapter] ?: return rendered
        return if (reviewMode) map.toOriginalFromReview(rendered) else map.toOriginal(rendered)
    }

    private fun renderRangeOf(chapter: Int, start: Int, endExclusive: Int): IntRange {
        if (!revisionSpaceActive(chapter)) return start until endExclusive
        val map = revisionMaps[chapter] ?: return start until endExclusive
        if (!reviewMode) return map.toRenderedRange(start, endExclusive)
        val s = map.toReview(start, crossInsertions = true)
        val e = map.toReview(endExclusive, crossInsertions = false)
        return s until maxOf(s, e)
    }

    private fun originalRangeOfRendered(chapter: Int, start: Int, endExclusive: Int): IntRange {
        if (!revisionSpaceActive(chapter)) return start until endExclusive
        val map = revisionMaps[chapter] ?: return start until endExclusive
        if (!reviewMode) return map.toOriginalRange(start, endExclusive)
        val s = map.toOriginalFromReview(start)
        val e = map.toOriginalFromReview(endExclusive)
        return s until maxOf(s, e)
    }

    /**
     * 本章在审阅视图里的标记区间（**展示空间**，章内偏移）。
     *
     * 只标**真正变了**的字：被删掉的字是红字 + 红色删除线，新写进去的字是绿字；原文里本来就有的字、
     * 以及被删段界 / 新插段界落成的 ¶ 都算进各自那一侧（¶ 是被删 / 新写的一个字符）。
     * 由 UI 层转成装饰区间；引擎只给区间，不碰颜色与画法（渲染层的事）。
     *
     * 区间由修订表算出时是**审阅空间**的，必须再按嵌入批注的插入表换成**展示空间**：屏幕上的行、
     * `DrawLine.charBase` 与装饰都是展示坐标；嵌入批注之后还按审阅偏移给，红 / 绿就会整体左移一
     * 截，落在批注字上（真机 2026-12-15：「了」后面补了句号再给「了」加嵌入批注，绿色涂到批注
     * 头一个字上，句号反而不绿）。
     *
     * 只在**本章真的套上了审阅空间**时才给（`hasTextRevisions`）：没有持久化结构的章退回原文显示，
     * 这时按审阅空间给框会框错字，宁可一个框都不画。
     */
    fun reviewMarks(chapter: Int): List<Pair<IntRange, Boolean>> {
        val map = revisionMaps[chapter] ?: return emptyList()
        if (!reviewMode || map.isEmpty) return emptyList()
        if (unitAt(chapter)?.hasTextRevisions != true) return emptyList()
        val display = noteDisplayMap(chapter)
        val out = ArrayList<Pair<IntRange, Boolean>>(map.revisions.size * 2)
        for (r in map.revisions) {
            // 拿不到原书文字的那几条按渲染空间落的字（见 applyTextRevisions），没有红绿可画。
            map.paintedDeleted[r]?.let { spans -> appendSpans(out, spans, deleted = true, display) }
            map.paintedInserted[r]?.let { spans -> appendSpans(out, spans, deleted = false, display) }
        }
        return out
    }

    /**
     * 审阅空间区间 → 展示空间区间：起点用 [NoteDisplayMap.toDisplayStart]（等于锚点的批注算在
     * 起点之前，不吞掉紧挨着的批注），末端用 [NoteDisplayMap.toDisplay]（等于锚点的算在末端之后）。
     * 与 [renderedRange] 同一口径。
     */
    private fun appendSpans(
        out: MutableList<Pair<IntRange, Boolean>>,
        spans: IntArray,
        deleted: Boolean,
        display: NoteDisplayMap?,
    ) {
        // 批注字不是书里的字：痕迹区间换成展示空间后要把这些区间挖掉。批注锚点可以正好落在
        // 被删的一段字里面（标注末端在删除区间中段），不挖就会把读者那段批注整段涂红。
        val notes = display?.spans() ?: IntArray(0)
        var k = 0
        while (k + 1 < spans.size) {
            val s = display?.toDisplayStart(spans[k]) ?: spans[k]
            val e = display?.toDisplay(spans[k + 1]) ?: spans[k + 1]
            if (e > s) appendExcludingNotes(out, s, e, notes, deleted)
            k += 2
        }
    }

    /** 把 `[s, e)` 按批注区间 [notes]（升序位对）切开，只把书里的字交给审阅痕迹。 */
    private fun appendExcludingNotes(
        out: MutableList<Pair<IntRange, Boolean>>,
        s: Int,
        e: Int,
        notes: IntArray,
        deleted: Boolean,
    ) {
        var from = s
        var i = 0
        while (i + 1 < notes.size) {
            val ns = notes[i]
            val ne = notes[i + 1]
            i += 2
            if (ne <= from) continue
            if (ns >= e) break
            val cut = maxOf(from, minOf(ns, e))
            if (cut > from) out += (from until cut) to deleted
            from = maxOf(from, minOf(ne, e))
            if (from >= e) return
        }
        if (from < e) out += (from until e) to deleted
    }

    /**
     * 审阅空间里「段界痕迹」¶ 的字符偏移（**展示空间**，升序；本章没有段界改动也没有多段新文字
     * 时为空）。
     *
     * UI 取文字时（修改卡初值、复制、摘录）要跳过这些字符：¶ 是排版用的痕迹，不是书里的字。
     * 既含被删 / 新插段界处的那一个，也含新文字副本里每段末尾那个绿 ¶（[ChapterRevisionMap.reviewMarkOffsets]）。
     *
     * 修订表给的是审阅空间位置，嵌入批注之后要按插入表换成展示空间：跳过表拿去切的是
     * `chapterText`（展示空间），不换算就会跳过批注里的字、漏掉真正的 ¶。
     */
    fun reviewBreakMarkers(chapter: Int): IntArray {
        if (!reviewMode) return IntArray(0)
        val marks = revisionMaps[chapter]?.reviewMarkOffsets ?: return IntArray(0)
        if (marks.isEmpty()) return marks
        val display = noteDisplayMap(chapter) ?: return marks
        // 单字符位置：等于锚点的批注排在它之前（与 `spliceInjects` 的叶内插入同序）。
        return IntArray(marks.size) { display.toDisplayStart(marks[it]) }
    }



    /** 书内字体字节缓存（归一化 href → 去混淆后字节；null＝不可用，记得住不再试）。 */
    private val bookFontBytesCache = HashMap<String, ByteArray?>()

    /** 版式指纹基线：上次磁盘清理时的 [currentParamHash]（构造时按初始 profile 钉底，
     *  [setViewport] 注入真实视口后经 [cleanStaleDiskTables] 推进）。
     *  [cleanStaleDiskTables] 只在指纹偏离基线时才动磁盘：非版式提交（夜间模式
     *  切换、开书探针回填后与存量参数一致）零误删；换字体/调参/探针真回填
     *  新值（指纹变）才清旧指纹磁盘表。声明在 [init] 之前：基线在构造时钉底。 */
    @Volatile
    private var cleanBaselineParamHash: Long = 0L

    /**
     * P2-b: 章节书内字体（`@font-face` → 相对源 href 解析 → zip 取字节 →
     * IDPF 去混淆 → 魔数校验）。缺 CSS/无引用即空表；坏字体跳过并记日志，永不崩版式。
     */
    fun bookFontsFor(index: Int): List<orilumn.reader.engine.css.BookFont> {
        val unit = unitAt(index) ?: return emptyList()
        val bundle = unit.cssBundle ?: return emptyList()
        if (bundle.cssTexts.isEmpty()) return emptyList()
        val spineHref = book?.spine?.getOrNull(index)?.href ?: return emptyList()
        // P2: 与排版 parse 同视口（@media 下字体引用与规则同取舍）。
        val contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val viewport = orilumn.reader.engine.css.CssViewport(contentW, contentH)
        val sheets = bundle.cssTexts.map {
            orilumn.reader.engine.css.LightCssParser().parse(it, viewport)
        }
        val refs = orilumn.reader.engine.css.collectBookFonts(sheets, bundle.baseHrefs, spineHref, reader::resolveRelative)
        if (refs.isEmpty()) return emptyList()
        val obf = book?.obfuscatedFonts?.map { reader.normalizePath(it) }?.toSet() ?: emptySet()
        val uid = book?.uid ?: ""
        val out = ArrayList<orilumn.reader.engine.css.BookFont>()
        for (ref in refs) {
            val key = reader.normalizePath(ref.href)
            if (!bookFontBytesCache.containsKey(key)) {
                val raw = runCatching { reader.readBytes(ref.href) }.getOrNull()
                val bytes = if (raw == null || raw.isEmpty()) {
                    null
                } else {
                    val deob = if (key in obf) orilumn.reader.engine.css.deobfuscateIdpf(raw, uid) else raw
                    if (orilumn.reader.engine.css.sniffFontFormat(deob).isEmpty()) {
                        Logger.w(logTag, "book font skip unreadable href=${ref.href} family=${ref.family}")
                        null
                    } else deob
                }
                if (bytes == null) {
                    Logger.w(logTag, "book font miss href=${ref.href} family=${ref.family}")
                }
                bookFontBytesCache[key] = bytes
            }
            bookFontBytesCache[key]?.let { out.add(orilumn.reader.engine.css.BookFont(ref.family, it)) }
        }
        return out.distinct()
    }

    init {
        // If the layouter is a BoxChapterLayouter, inject the ImageLoader at construction time.
        (layouter as? BoxChapterLayouter)?.let { bc ->
            // ImageLoader is bound per-chapter via bindChapterContext before each layout call,
            // so we only need to ensure it exists here. BoxChapterLayouter was already constructed
            // with imageLoader in its constructor (passed from ReaderActivity), so nothing to do
            // here — but this init block documents the intent.
        }
        // 指纹基线钉底：构造时 profile 已知、视口未注入（0→内容盒钳 16px，
        // 是幻影指纹）；宿主紧随构造调 setViewport 注入真实视口，指纹随之
        // 偏离基线 —— 那次清理因 bookId 尚未设置（<0）不动磁盘，只把基线
        // 推进到真实指纹。此后开书探针回填/字体变更等面板外提交才谈得上
        // 「指纹真变 vs 一致」。
        cleanBaselineParamHash = currentParamHash()
    }

    private val parser = EpubParser()
    private val converter = HtmlTreeConverter()
    private val chapters: MutableList<ChapterUnit> = ArrayList()
    private val layoutMutex = Mutex()

    /** The parsed book (available after [open]). */
    var book: orilumn.reader.data.epub.EpubBook? = null
        private set

    /** Restored starting chapter (0 when there is no saved progress). */
    var startChapter: Int = 0
        private set

    /** Character offset within the starting chapter (used to locate the displayed page). */
    var startChar: Int = 0
        private set

    /** True when [startChapter] came from saved progress (not the chapter-0 default). */
    private var startFromSaved = false

    /** Saved locator's original-space char, converted only after the chapter is replayed. */
    private var savedOriginalChar: Int? = null

    private var viewW = 0
    private var viewH = 0

    /** P0 spike: retired per-chapter B1 slots — same-key scheduler submit (`b1:<chapter>`)
     *  replaces twins, preserving the one-slot-per-chapter dedup semantic. */

    /** True while the settings panel is open: the heavy background canonical full-chapter relayout is
     *  suppressed so it never contends with the foreground real-time temp shaping (they share CPU).
     *  On panel close, [finalizeRelayoutAll] re-runs the canonical/full relayout wholesale. */
    var deferCanonical: Boolean = false

    /**
     * 拉窗口 / 拖分栏手势在途（与 [deferCanonical] 同义、来源不同）：几何每帧都在变，整章 B1 /
     * 整书 B2 / 邻页预排产出的表下一帧就作废（纯孤儿），却会和第一优先级的锚页重排抢同一把
     * `layoutMutex` 与 CPU——实测拖窗时锚页重排被饿到 0.5–1.9 秒，肉眼就是「窗口先拉开、内容好久
     * 才出现」。故手势期间只跑锚页重排，其余一律让路（总则第三优先级让位第一优先级）。
     *
     * 生命周期归用户层（桌面壳）：尺寸开始变 → [beginViewportGesture]；收口那次重排前 →
     * [endViewportGesture]。与面板互不干扰（两者可同时成立）。
     */
    private var deferCanonicalForViewport: Boolean = false

    /** canonical（B1/B2/整书）此刻是否该让路：面板打开 **或** 视口手势在途。 */
    private val canonicalDeferred: Boolean get() = deferCanonical || deferCanonicalForViewport

    /**
     * 视口手势开始（第一优先级接管）：钳住后台 canonical，并就地砍掉已经派出去的低档活。
     *
     * 为什么必须砍而不是等它自己跑完：它们全都按**旧视口指纹**在排，几何一变就是废活；
     * 而锚页重排要跟同一把 `layoutMutex` 与同一批 CPU 争，等它跑完等于让读者盯着黑窗。
     * 幂等：手势内每帧都会调，只有第一次真正生效。
     */
    fun beginViewportGesture() {
        if (deferCanonicalForViewport) return
        deferCanonicalForViewport = true
        scheduler.cancelForRaster(TaskScheduler.PRIO_FLIP)
        Logger.w(logTag, "viewport gesture begin: background cancelled")
    }

    /** 视口手势结束（收口提交之前解抑）：后续 B1/B2 照常派发（B2 自己还有静默合并）。 */
    fun endViewportGesture() {
        if (!deferCanonicalForViewport) return
        deferCanonicalForViewport = false
        Logger.w(logTag, "viewport gesture end")
        // 手势期间被抑制的页数补排 / B2 缺口在这里补派（版式没变时不会再有整书重排派发）。
        resumeDeferredPageCounts("viewport-gesture-end")
    }

    /** Global layout epoch (P2): monotonically increasing; incremented on every [prepareRelayout].
     *  Every background job carries the epoch it was launched under and skips when it is stale
     *  (a newer params/target cycle superseded it). */
    @Volatile
    var layoutEpoch: Long = 0
        private set

    /** Epoch the most recently dispatched whole-book (B2) job was launched under; used to suppress
     *  re-dispatch of the same settled params (no churn while dragging). */
    @Volatile
    /** 派发层去重戳（D6）：挡滑块拖拽期的**重复派发**。
     *
     *  为什么留着（原则 §8 映射表末行曾把它列为待删散装变量，此处更正）：
     *  池的同键去重替代不了它。拖拽期每次改参都派一趟 B2，每趟 paramHash 都更新，
     *  于是同键孪生永远是「新的赢」，每一趟都会真的起跑；真正兜住的是任务体内的
     *  [b2ChapterTask] skip-fresh，但那已经在执行之后了。本戳在**派发之前**挡住，
     *  比任务体内的 no-op 便宜一个量级。P0 实测拖拽期约 37 次/分钟。
     *
     *  与 skip-fresh 的分工：一个挡派发、一个挡执行。两者都要。 */
    private var lastDispatchEpoch: Long = -1L

    /** 整书 B2 的静默合并计时（见 [requestWholeBookRelayout]）：新请求取消旧计时，只留最后一趟。 */
    private var b2DispatchJob: Job? = null

    /** The chapter most recently prepared by [prepareRelayout]; the B2 scan skips it (B1 owns its
     *  canonical pass). */
    @Volatile
    private var activeChapter: Int = -1

    /**
     * 读者**眼前**那一章的章号（最近一次落位/翻页的目标章）。[evictFarChapters] 绕开它。
     *
     * 为什么不能拿 [activeChapter] 顶替：后者只在开书与调参时写，翻页全程不动。读者一口气翻出
     * 30 章之后，`keep` 就落在读者身后很远的地方，于是后台 B2/`edge:` 任务收尾那次清扫把
     * **正在显示的那一章**的解析态（含 `layout`）一起清掉——`pageLines` 读不到版式 ⇒ 整页空白，
     * 且渲染路径只读不自愈，必须再翻一页（触发 ensure）才画得出来。真机日志指纹：
     * `non-Readback layout ch=N ... blank content` 恰好出现在 `edge:N+1` 完成之后 ~200ms，
     * 紧接着翻页日志里 `layoutLC=-1 pageSlices=7 laidOut=false`（= 只有 `evictParsedState`
     * 能造出这个组合）。
     *
     * 与开书白屏（见 [firstContentChapter]）是同一类事故：驱逐必须永远让开「正在渲染的章」。
     */
    @Volatile
    private var displayedChapter: Int = -1

    // ── 开书闸门（总则 §第一优先级：目标页出画面之前不启动任何整章重排）──
    //
    // 病根：开书时 [requestWholeBookRelayout]（宿主在 `open()` 之后立刻派）和
    // `startAnchorStream` 尾部的 `dispatchB1` + `requestWholeBookRelayout(force)` 都在锚页
    // **排版期间**就把整章全量的活塞进池里。真机实测：GIMP 落位章 ch18（2579 块）被
    // B2/B1 抢走两个槽，`layoutMutex` 上堵 15.9s，锚页 5.84s 才拿到锁，读者全程白屏。
    //
    // 闸门期间这些派发不执行，只**记账**（[openGateWantsB1] / [openGateWantsB2]）；锚页排完、
    // `ensureChapterLayout` 末尾由 [releaseOpenGate] 统一补派。出闸次序 = 原则次序：第 2/3 档邻页
    // （`scheduleWindowPrefill` / `scheduleTempPrefill`，在闸门内就已派）→ 本章全量 B1 → 其他章 B2。
    @Volatile
    private var openAnchorGate: Boolean = false

    /** 闸门期间被压下的「锚页章需要整章表」请求（出闸时补派 B1）。 */
    @Volatile
    private var openGateWantsB1: Boolean = false

    /**
     * R20 开书基线（墙钟）：[open] 写、落位（`logJumpLanding("open", …)`）读。
     * 0 = 本次没走过 [open]。**只放墙钟**：堆/CPU 采样探针的自身成本高于被测对象
     * （`Runtime.freeMemory` 一次全量 GC；`Debug.threadCpuTimeNanos` 首次 ≈1.2s），
     * 不能进开书热路径——教训记在 [BoxChapterLayouter.backfillBlockRanges] 的 R21 诊断注释里。
     */
    @Volatile
    private var openT0: Long = 0L

    /** R28：本次开书的续读锚点（`章@字符`），供 `jump: open ->` 自报，A/B 按它分组。 */
    @Volatile
    private var openAnchor: String = "-"

    /** 闸门期间被压下的「整书章扫描」请求（出闸时补派 B2）。 */
    @Volatile
    private var openGateWantsB2: Boolean = false

        /** **翻页方向记录**（原则 §3.2）：`+1` 上次向前翻页、`−1` 上次向后翻页、`0` **无记录**。
     *
     *  写入：
     *  - 翻页入口 [findAdjacentPage] 记当次 `direction`；[nextPageInChapter] / [prevPageInChapter]
     *    是真实的翻页动作，各自记 `+1` / `−1`（curl 邻页预渲染也走这两条）。
     *  - **开书（字段初值）、跳转、参数重排一律清 `0`**，见 [clearFlipDir]。
     *
     *  消费（三处，全按「非负即前向」判定，故 `0` 无需特判、自动归前向）：
     *  第 2/3 档邻页选择（[scheduleWindowPrefill]）、第 4 档本章排序、第 7 档章距排序
     *  （[orderRemainingChapters]）。清零后"下一页"回到 页码+1。
     *
     *  清零的理由：开书/跳转/调参这三个动作**本身不携带方向含义**，不该继承上一个动作的猜测。 */
    @Volatile
    private var flipDir: Int = 0

    /** 清除翻页方向记录（原则 §3.2）。落位型入口在**开始**时调用——落位完成后紧接着的那次翻页
     *  才是排序信号的来源，若在落位后写就等于用"跳转前"的猜测指导"跳转后"的首翻。 */
    private fun clearFlipDir(reason: String) {
        if (flipDir != 0) Logger.w(logTag, "flipDir cleared by $reason (was $flipDir)")
        flipDir = 0
    }


/** P1f/R13: controller-owned background scope (child of the injected [scope]'s Job).
     *  ALL background launches (prefill/B1/B2/prewarm/watchers, scheduler internals) run here so
     *  [close] cancels exactly this controller's background work — never the host's scope.
     *  Hosts call [close] on destroy; tests call it in teardown (leaked shapers otherwise pile up
     *  in the shared worker JVM and starve later timing-sensitive tests — observed flake). */
    private val bgScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + backgroundDispatcher)

    /** Cancels all background work owned by this controller. Idempotent; safe to call twice. */
    fun close() {
        // 闸门随控制器一起作废：控制器没了，记着"待补派"也无处可派。
        openAnchorGate = false
        openGateWantsB1 = false
        openGateWantsB2 = false
        // B1 续跑看门狗活到共享池的 scope 上（不是 bgScope），键域取消清不到它——必须显式作废代号，
        // 否则控制器关掉之后它还会补派整章全量。清表即让所有在途看门狗下一轮自行退场。
        b1ResumeLock.withLock { b1ResumeTokens.clear() }
        // 页数续跑看门狗同样活到共享池的 scope 上：换代号让在途那一轮退场。
        pageCountIdleResumeLock.withLock { pageCountIdleResumeSeq += 1 }
        rollingLaneLock.withLock { rollingLanes.clear() }
        // 页数快照的防抖落盘可能还挂着：关书前补一次，别把这一轮学到的章页数丢掉。
        countsWriteJob?.cancel()
        if (diskPageCountsHash != Long.MIN_VALUE) writePageCountsNow(diskPageCountsHash)
        // 目录页码同理：这一轮算出来的行别等防抖，关书前整份写一次。
        tocPagesWriteJob?.cancel()
        if (tocPagesHash != Long.MIN_VALUE) writeTocPagesNow(tocPagesHash)
        // 键域取消要先于 bgScope.cancel()：共享池的任务体不在 bgScope 上，不受后者影响。
        if (sharedScheduler != null) scheduler.cancelMatchingPrefixes(CONTROLLER_KEY_PREFIXES)
        bgScope.cancel()
    }

    /** Priority pool for ALL background layout work (P2.1/P2.4: page prefill, prev-chapter bump,
     *  B1, B2, parse prewarm). P0 spike measurements decided the shape; it is production since P1.
     *
     *  调度重构：宿主注入 [sharedScheduler]（[AppTaskScheduler.scheduler]，应用级单例）后，
     *  排版与系统级字体扫描共处同一队列；未注入（测试/无宿主）时退回每书一池（绑 [bgScope]，
     *  [close] 随 [bgScope] 整池取消，旧语义）。 */
    private val scheduler: TaskScheduler = sharedScheduler ?: TaskScheduler(
        bgScope,
        // 原则 §5：`max(1, cpuCount() - 2)` —— 给 UI / 目标页 / 系统各留一份。**上限 2** 是 P0 真机
        // 实测的拐点（平板：轻页在 0/1/2 并发下耗持平，重页由内容主导、与槽数无关），既然加槽
        // 买不到速度就不必给更多核去抢。
        // 过去这里是 `cpuCount() - 1`，比原则少留一份核，且无任何记录（疑手误）——本机 12 核时被
        // 上限夹住测不出差别，只有 3 核一类的小核设备才暴露（原则给 1 槽、旧代码给 2 槽），
        // 而那恰恰是最该保守的一档。D5 已改回 -2。
        // 翻页永不占槽（调用方线程同步跑），槽数只管后台活。
        maxSlots = shapingSlotsFor(platformCpuCount()),
    )


    /** P4: chapters whose markup + light structure were already prepped, chapter → the paramHash they
     *  were prepped under. A later change of the (paramHash-determining) typography throws it out; the
     *  light tree itself is structure-keyed (cssBundle + useOriginalStyle) so it survives. */
    private val preflightReadiness: MutableMap<Int, Long> = HashMap()

    /** Serializes access to the anchor-temp pagination state ([InProgressPagination] lists + the shared
     *  block shape cache) between the foreground flip thread and the background temp-prefill coroutine
     *  (整改 E). Shape calls are short (one page at a time), so lock contention is minimal.
     *  (C2-P2b: move-time switch to `SynchronizedObject`; `kotlin.concurrent` only resolves in
     *  common source sets, not in this JVM module.) */
    private val tempStateLock = SyncLock()

    /** The in-flight background temp-prefill job for the current anchor stream; a new initiate cancels
     *  it (keeps the prefetch window from stacking across rapid flips). */
    private var tempPrefillJob: kotlinx.coroutines.Job? = null

    /** P10 (§6.2): the (session identity + pointer) key of the last dispatched prefill, so a redundant
     *  re-dispatch for the SAME in-flight target is deduped instead of cancel/restart churn. */
    private var lastPrefillCursor: Long = -1L

    /** Book-level cache directory for persisted pagination tables. Set by [open] from the UI layer.
     *  Null means disk caching is disabled (fallback to legacy full-chapter layout).
     *  (C2-P0: okio Path, was `java.io.File`.) */
    var cacheRoot: Path? = null

    /** Monotonic build number stamped into every persisted pagination table (Android
     *  `versionCode`, desktop `DISK_CACHE_VERSION`; 0 = unset/legacy). Set by the host before
     *  [open]. Tables from other builds miss on read (upgrade invalidates uniformly); stale files
     *  are swept on open. */
    var diskCacheVersion: Int = 0

    /** Shared okio pagination store over [cacheRoot] (C1-2: the retired `File` adapter's logic now
     *  lives in common [PaginationCacheStore]). Null = disk caching disabled.
     *
     *  审阅视图照常读写：它是排版前的另一份预处理结果，表头带着空间相关的内容版本
     *  （见 [chapterContentRev]），写进去的表只有同一空间的同一版本才认领。 */
    private fun cacheStore(): PaginationCacheStore? =
        cacheRoot?.let { PaginationCacheStore(okio.FileSystem.SYSTEM, it, diskCacheVersion) }

    /** 磁盘表成功落盘后的宿主回调；只用于定死本次分页所用的全套私有排版。 */
    var onPaginationTableWritten: ((Long) -> Unit)? = null

    /** 写表并通知宿主；写失败时不触发定死。 */
    private fun writePaginationTable(cache: PaginationCacheStore, table: ChapterPaginationTable, file: okio.Path) {
        cache.write(table, file)
        if (bookId >= 0) {
            runCatching { onPaginationTableWritten?.invoke(bookId) }
                .onFailure { Logger.w(logTag, "pagination table written callback FAIL ${it.message}") }
        }
    }

    /** Shared okio chapter-structure store over [cacheRoot] (import-built, open-relinked).
     *  Null = structure persistence disabled (compute every time, as before). */
    private fun structureStore(): ChapterStructureStore? =
        cacheRoot?.let { ChapterStructureStore(okio.FileSystem.SYSTEM, it) }

    /** 当前页快照存储（每本一份、翻页覆盖）。Null = 关（无缓存目录）。
     *  审阅视图照常读写：快照的匹配判据里带着本章内容版本（含空间），空间不符自然不会被认领。 */
    private fun pageSnapshotStore(): PageSnapshotStore? =
        cacheRoot?.let { PageSnapshotStore(okio.FileSystem.SYSTEM, it) }

    /** 开书骨架存储（书脊 + 目录；只随书文件变化）。Null = 关（无缓存目录）。 */
    private fun bookIndexStore(): orilumn.reader.data.epub.EpubBookStore? =
        cacheRoot?.let { orilumn.reader.data.epub.EpubBookStore(okio.FileSystem.SYSTEM, it) }

    /** 本章作者样式哈希：快照键的一部分（书/样式换了，旧页面的行文本与盒子就都不作数）。 */
    private fun chapterCssHash(unit: ChapterUnit): Long? =
        unit.cssBundle?.let { ChapterStructureCodec.cssHashOf(it.cssTexts) }

    // ─────────────────────────────────────────────────────────────────
    // 字体需求清单（章号 → 该章作者 CSS 声明的族/字重/斜体）
    // ─────────────────────────────────────────────────────────────────
    //
    // 整形**之前**要先知道本章要用哪些字体（命中的导入面先进池，否则开屏后追装必见跳变）。
    // 清单只由作者 CSS 决定，落盘后开章直接查表，省掉每章一次重复解析；清单一律由
    // `ChapterFontDemandEntry.cssHash` 逐章校验，不符即当没存过（现算并覆盖）。

    /** 本书记忆中的清单（开书时载入，解析出来的新条目就地补齐并防抖落盘）。 */
    private val fontDemandByChapter = HashMap<Int, ChapterFontDemandEntry>()

    /** 清单落盘防抖：开一本书会逐章补齐，攒一小段再写一次。 */
    private var fontDemandWriteJob: kotlinx.coroutines.Job? = null

    private fun fontDemandStore(): ChapterFontDemandStore? =
        cacheRoot?.let { ChapterFontDemandStore(okio.FileSystem.SYSTEM, it) }

    /**
     * 本章字体需求：先查落盘清单（命中零解析），未命中才解析作者 CSS 并排队补写。
     *
     * @param unit 章单元（`cssBundle` 已绑定；为 null 即无作者样式，需求为空）。
     */
    private fun fontDemandFor(unit: ChapterUnit, bc: BoxChapterLayouter): orilumn.reader.engine.css.FontDemand {
        val bundle = unit.cssBundle ?: return orilumn.reader.engine.css.FontDemand.EMPTY
        val cssHash = ChapterStructureCodec.cssHashOf(bundle.cssTexts)
        val cached = fontDemandByChapter[unit.chapterIndex]
        if (cached != null && cached.cssHash == cssHash) {
            Logger.d(logTag, "FONT-DEMAND hit ch=${unit.chapterIndex} families=${cached.families.size}")
            return cached.toDemand()
        }
        val t0 = platformNowMs()
        val demand = bc.fontDemandFor(bundle)
        val cost = platformNowMs() - t0
        fontDemandByChapter[unit.chapterIndex] = ChapterFontDemandEntry.of(cssHash, demand)
        Logger.d(logTag, "FONT-DEMAND miss ch=${unit.chapterIndex} t=${cost}ms families=${demand.families.size}")
        scheduleFontDemandWrite()
        return demand
    }

    private fun scheduleFontDemandWrite() {
        val store = fontDemandStore() ?: return
        if (bookId < 0) return
        // 在**调用线程**上先拷一份：后台协程不再碰这张表（塑形线程仍在往里补条目，
        // 后台去读就是并发改 HashMap —— 拷出来的这份才是要写盘的快照）。
        val snapshot = HashMap(fontDemandByChapter)
        fontDemandWriteJob?.cancel()
        fontDemandWriteJob = bgScope.launch {
            delay(FONT_DEMAND_WRITE_DEBOUNCE_MS)
            store.write(bookId, diskCacheVersion, snapshot)
        }
    }

    /** 落盘防抖：读者连翻几页只写最后一页（写盘是后台活，但不该为每一格都写一次）。 */
    private var pageSnapshotJob: kotlinx.coroutines.Job? = null

    /** Current book's id, used as the disk-cache namespace. Set by [open]. */
    var bookId: Long = -1L
        private set

    /** Cover href inside the EPUB (if any). Bitmap decoding is the host's job (C2-P1:
     *  cover out of the controller; pagination never depends on it). */
    var coverHref: String? = null
        private set

    val chapterCount: Int get() = book?.spine?.size ?: 0

    // ---- Opening ----

    /**
     * Parses the whole book and restores the start position from saved progress
     * (lays out the target chapter).
     * Cover is NOT decoded here (C2-P1: host concern, see [coverHref]).
     * R13 invariant: ONE controller instance per book — [open] appends chapter skeletons and never
     * clears (no `close()` by design; both hosts construct a fresh controller per book). Reusing an
     * instance for a second book accumulates stale chapters/sessions. Do not call twice.
     * @param bookId Primary key of the book (<0 means don't read progress, start from beginning).
     * @param saved Saved progress record (common [BookReadingState]); null = start from beginning.
     */
    suspend fun open(
        bookId: Long,
        saved: orilumn.reader.data.book.BookReadingState?,
        /** 开书即进审阅视图（「审阅模式」默认打开）：首屏直接按审阅空间排版落位，不必先排一遍正常视图再切。 */
        reviewMode: Boolean = false,
    ): Boolean {
        clearFlipDir("open-book")
        this.bookId = bookId
        val t0 = platformNowMs()
        // 正文修订：一本书读一次，按章分组；章树载入与所有内容派生缓存都以它为准。
        reloadTextRevisions()
        // 开书即审阅：在**任何排版之前**定下空间，首屏就落在审阅空间的页上；
        // 反过来的顺序（先按正常视图排一遍再切）等于把锚页白排一次。
        if (reviewMode) setReviewMode(true)
        // 字体需求清单：一本书读一次（几 KB），开章时按章查表，省掉重复解析作者 CSS。
        fontDemandByChapter.clear()
        fontDemandStore()?.read(bookId, diskCacheVersion)?.let { fontDemandByChapter.putAll(it) }
        // 先试落盘骨架：书脊 + 目录只随书文件变化，命中就不必再读 container.xml / OPF / nav。
        // 判据（版本 / 构建号 / 资源身份）任一不符即 miss，重新解析并覆盖——宁可多解析一次，
        // 不可用旧骨架冒充新书。identity 为 null（非文件型 reader）时两侧都不缓存。
        val indexStore = bookIndexStore()
        val identity = reader.identity()
        val cachedBook = indexStore?.read(bookId, identity, diskCacheVersion)
        val parsedBook = cachedBook ?: (
            runCatching { parser.parse(reader) }
                .onFailure { Logger.e(logTag, "open parse FAIL bookId=$bookId ${it.message}") }
                .getOrNull() ?: return false
            )
        val t1 = platformNowMs()
        if (parsedBook.isEmpty) return false
        book = parsedBook
        // Lazy loading: only build the chapter skeletons, don't parse chapter bodies one by one
        // (bodies are parsed when ensureChapterLayout first needs them)
        for (spine in parsedBook.spine) {
            chapters.add(
                ChapterUnit(
                    chapterIndex = spine.index,
                    hrefName = spine.href.substringAfterLast('/'),
                ),
            )
        }
        val t2 = platformNowMs()
        coverHref = parsedBook.cover
        Logger.w(logTag, "open: chapters=${chapters.size} " +
            "parse=${t1 - t0}ms skeleton=${t2 - t1}ms spine0=${ctx(0)}" +
            (if (cachedBook != null) " src=index" else " src=epub"))
        // 骨架只写一次：解析出来的那一趟在后台落盘（前台不等）；命中时显然不用再写。
        if (cachedBook == null && indexStore != null && identity != null) {
            val parsed = parsedBook
            bgScope.launch {
                runCatching { indexStore.write(bookId, identity, diskCacheVersion, parsed) }
            }
        }
        // R20：开书墙钟基线，落位时随 `jump: open ->` 一起报，方便对齐开书总时长与其中排版那一段。
        openT0 = platformNowMs()
        // Version-stale disk tables (older build) can never hit again — sweep them now on a
        // background scope so the first screen isn't blocked; the running build's tables stay.
        if (bookId >= 0) {
            bgScope.launch { runCatching { cacheStore()?.sweepStale("book_$bookId") } }
        }

        // Restore progress (equal chapter weights)
        if (bookId >= 0 && saved != null) parseLocator(saved.locator)?.let { (ch, char) ->
            startChapter = ch.coerceIn(0, chapterCount - 1)
            startFromSaved = true
            // 存档的锚点是**原书空间**；排版 / 落位要的是应用修订后的渲染空间
            // （审阅视图下这份空间还要再换一次，由 renderedOffset 一并处理）。
            // 换算必须等章树重放（`originalTexts` 补齐）后再做：裸修订表下 `toReview`
            // 对区间内的原文字退回不含插入的兜底，页首会少几字、落到上一页。
            val original = char.coerceAtLeast(0)
            savedOriginalChar = original
            startChar = original
            Logger.w(logTag, "open: restore -> startCh=$startChapter originalChar=$original ${ctx(startChapter)}")
        }
        // R28：A/B 的可比性第一要件——把本次开书的锚点钉在日志里。
        // 续读位置会因采样途中翻页而漂移，跨锚点的 openT 不可比（R31 自己就走过
        // ch4@3242 → ch3@2075 → ch7@12982 → ch7@12091）。落位时随 `jump: open ->` 一起报，
        // 由 tools/abrun.py 按此分组，不一致直接拒绝出结论。
        openAnchor = "$startChapter@$startChar"
        // The landing chapter is owned by open (locateStart shapes it synchronously, exactly once):
        // background passes (prewarm/B2/preflight) must not duplicate it. Setting this here (it was
        // previously only set on relayout paths) arms their guards from the first screen on.
        activeChapter = startChapter.coerceIn(0, (chapterCount - 1).coerceAtLeast(0))
        // 开书闸门上闩：见字段注释。宿主在 `open()` 之后紧跟的 `requestWholeBookRelayout()` 由此
        // 变成记账而不是执行，直到 [ensureChapterLayout] 把锚页排完才补派。
        openAnchorGate = true
        openGateWantsB1 = false
        openGateWantsB2 = false
        return true
    }

    // ─────────────────────────────────────────────────────────────
    // 首章正文号（封面层判定书首的纯查询原料）
    // ─────────────────────────────────────────────────────────────

    /**
     * 全书第一个「含正文」章的下标（章 0 常是无文本的封面/标题页）。
     *
     * 封面层（ReaderScreen 封面 effect）只用它判定「当前是否落在书首」。
     * 历史上封面层调 `bookStart()`——实现是 `openChapterStart(0)` **导航**：
     * 逐章排版 + 落位首内容章 + `evictFarChapters(keep=首章, window=30)`
     * 逐出窗外远章；续读位在书首 ±30 章之外（真机：长生界 ch=89）时，
     * **正在渲染的续读章被逐出**，而封面丢弃落位结果、阅读面仍按续读位
     * 取页 → `pageLines` 的 `unit.layout` 为 null → 整页空白（白屏），
     * 且渲染路径不自愈（pageLines 只读不 ensure），点按翻页也无法恢复。
     *
     * @Volatile：宿主后台线程写，封面绘制线程读。
     */
    @Volatile
    private var firstContentChapterCache: Int? = null

    /**
     * 纯查询（懒解析）：缓存命中即回；未解析时从章 0 起找首个
     * `hasSignificantText` 的章并缓存。**只经 [ensureMarkup] 解析结构**
     * （幂等、无排版、无落位、无逐出）——比 `bookStart()`（导航：
     * 排版+落位+逐出）轻得多；且懒到封面首次查询才算，不碰
     * 「开书不解析正文」的 preflight 契约（见 OpenBookPreflightProbeTest）。
     * 未找到（全书无正文）回 null。
     */
    suspend fun firstContentChapter(): Int? {
        firstContentChapterCache?.let { return it }
        var ch = 0
        while (ch < chapters.size) {
            val markup = ensureMarkup(ch)
            if (markup != null && markup.hasSignificantText()) {
                firstContentChapterCache = ch
                return ch
            }
            ch++
        }
        return null
    }

    /**
     * 定位串解码单源见 [orilumn.reader.data.read.ReadingLocatorCodec]（写 `chapter:char`，
     * 读兼容 foliate JSON 旧行与 `chapter:char`）。
     */
    private fun parseLocator(locator: String?): Pair<Int, Int>? =
        orilumn.reader.data.read.ReadingLocatorCodec.decode(locator)

    /**
     * **面板读数**（两端宿主同调，`docs/设置模型整改计划.md` §3.3 / §3.4）：打开设置面板时按当前章
     * 量一次原书正文段落的缩进与行高，写进**只读读数** [ReaderSettings.probeIndent] /
     * [ReaderSettings.probeLineSpacing] 供滑块显示（读者没配该项时显示书的真实值；书没写行高
     * 就显示引擎初值 1.5，那本来就是生效值）。
     *
     * **只读**：不参与渲染、不进版式键、不落盘（`SettingsScope.SESSION_ONLY`）；读者一拖滑条才写
     * 成本书的显式值。开书路径零测量 —— 开书探针已退役（§3.7），「每本书先读原书」靠
     * 「没配就不发声明」让级联自己读，不靠量出来再回填。
     *
     * 读数口径是**书自己的**（UA + 作者样式裸级联），不含读者 UI 层；**首行缩进一项额外带上排版
     * 主题层**——传统/现代的 `p{text-indent}` 是「读者没拖缩进滑条时实际生效」的那一份，主题
     * 又刻意不把它写进 `ReaderSettings`（§3.4），只读裸级联会显示 0 而正文却有缩进。行距 / 段距 /
     * 字距仍只读书（主题层的行高由阅读参数另行覆盖，混进来会变成滑块回声）。探测失败原样返回。
     * 段间距读数含 UA 基线（`p { margin: 1em 0 }`）：书没写 margin 时引擎实际用的就是这 1em。
     */
    fun bookStyleReadings(
        chapter: Int,
        bodyPx: Float,
        base: ReaderSettings,
        density: Float = 1f,
    ): ReaderSettings {
        val snap = snapshotTypography(chapter, bodyPx, density) ?: return base
        return base.copy(
            probeIndent = snap.firstLineIndent,
            probeLineSpacing = snap.lineSpacing,
            probeParagraphSpacing = snap.paragraphSpacing,
            probeLetterSpacing = snap.letterSpacing,
        )
    }

    /** 原书排版快照（缩进/行距/段距）：UA+作者裸级联；缩进额外带排版主题层。失败回 null。 */
    private fun snapshotTypography(chapter: Int, bodyPx: Float, density: Float): BookStyleProbe.Snapshot? = runCatching {
        val unit = unitAt(chapter) ?: return@runCatching null
        val markup = unit.markup ?: return@runCatching null
        val sheets = (unit.cssBundle?.cssTexts ?: emptyList()).map { LightCssParser().parse(it) }
        // UA 层必须真加载：段间距读的是「引擎实际生效的段距」，书没写 margin 时生效值来自 UA 的 1em。
        val ua = uaSheetFromProfile(profile)
        val styles = StyleComputer(bodyPx, ua, sheets, pxScale = density).compute(markup)
        // 首行缩进要读**实际生效值**：主题层（传统 2em / 现代 0）压过书的作者声明，而它不写进
        // ReaderSettings，所以只在缩进这一项上再跑一次带主题层的级联；其余三项仍取上面那份。
        val theme = themeSheetFromProfile(profile)
        val indentStyles = if (theme == null) {
            styles
        } else {
            StyleComputer(bodyPx, ua, sheets, theme = theme, pxScale = density).compute(markup)
        }
        BookStyleProbe.snapshot(styles, root = markup, indentStyles = indentStyles)
    }.onFailure { Logger.w(logTag, "bookStyleReadings FAIL ch=$chapter ${it.message} → 回退 base") }
        .getOrNull()

    /** Start location after loading (null when there is no book/no chapter).
 *   Returns (chapter, page): starting from [startChapter], skips chapters with no laid-out
 *   content (cover/empty chapters) going forward, and within the located chapter aligns to the
 *   page for [startChar]; when there is no progress, falls back to the chapter's first page. */
    suspend fun locateStart(): Pair<Int, PageSlice>? {
        if (chapters.isEmpty()) {
            // 无章可落位：闸门不许因此留着（后台预排会永久停摆）。
            releaseOpenGate()
            return null
        }
        try {
            return locateStartLocked()
        } finally {
            // 兜底开闩。正常路径在 [ensureChapterLayout] 末尾已经开过了（那里才是"目标页成形"的
            // 真实时刻）；这里覆盖的是 locateStart 一个章都没排成的路径（无内容/无 markup）。
            // 闸门只该覆盖这一次锚页排版，卡住不释放等于后台预排永久停摆。
            releaseOpenGate()
        }
    }

    /** [locateStart] 的原体，闸门由外层 [locateStart] 统一开/关。 */
    private suspend fun locateStartLocked(): Pair<Int, PageSlice>? {
        var ch = startChapter.coerceIn(0, chapters.size - 1)
        var char = startChar
        while (ch < chapters.size) {
            // R5/S3: open restores the SAVED position — never head-lift a mid-chapter anchor
            // (rotation → new viewport → disk miss used to rebase block≤100 anchors to 0 and the
            // head page got persisted as progress, losing the position permanently).
            // Saved char is still original-space here: replay the chapter first, then convert,
            // otherwise review-space offsets inside a revision fall back without insertions.
            if (ch == startChapter && savedOriginalChar != null) {
                ensureMarkup(ch)
                char = renderedOffset(ch, savedOriginalChar!!).coerceAtLeast(0)
                startChar = char
                Logger.w(logTag, "locateStart: converted saved original=${savedOriginalChar} -> char=$char ch=$ch")
            }
            val unit = ensureChapterLayout(ch, char, headLift = false)
            val markup = unit?.markup
            if (unit != null && markup != null) {
                // 续读位可能是整页插图章（卷封面/图版）：它是读者上次真正停留的一页，
                // 不能按「无正文」跳过去。只有从书首扫描时才跳过插图页，落在首个正文章。
                val hasContent = if (startFromSaved && ch == startChapter) {
                    markup.hasVisibleContent()
                } else {
                    markup.hasSignificantText()
                } && unit.hasDrawableLayout()
                Logger.w(logTag, "locateStart: try ch=$ch ${ctx(unit)} hasContent=$hasContent char=$char")
                if (hasContent) {
                    // Anchor temp streaming: the anchor page is the current temp page.
                    val page = unit.inProgress?.currentSlice
                        ?: pageForChar(unit, char)
                        ?: unit.firstPage()
                    if (page != null) {
                        val p = pageKind(page)
                        Logger.w(logTag, "locateStart: FOUND ch=$ch ${ctx(unit)} page=$p total=${unit.pageSlices.size}")
                        logJumpLanding("open", ch)
                        return ch to page
                    }
                }
            }
            char = 0
            ch++
        }
        Logger.w(logTag, "locateStart: no start page found")
        return null
    }

    /** 开书闸门开闩：把闸门期间记下的整章重排请求按原则次序补派出去。
     *
     *  次序 = 第 2/3 档邻页（在闸门内已派，此刻通常已在池里跑或已跑完）→ 本章全量 B1 → 其他章 B2。
     *  B1 必须在 B2 之前：整书扫描显式跳过锚页章（"B1 owns the active chapter"），闸门把 B1 压下
     *  之后若只补 B2，落位章就永远拿不到自己的磁盘表。
     *
     *  幂等：闸门已开时直接返回，重复调用安全。 */
    private fun releaseOpenGate() {
        if (!openAnchorGate) return
        openAnchorGate = false
        val wantsB1 = openGateWantsB1
        val wantsB2 = openGateWantsB2
        openGateWantsB1 = false
        openGateWantsB2 = false
        if (!wantsB1 && !wantsB2) return
        val bc = layouter as? BoxChapterLayouter
        if (bc == null || viewW <= 0 || viewH <= 0) {
            Logger.w(logTag, "open gate released but no layouter/viewport (b1=$wantsB1 b2=$wantsB2)")
            return
        }
        val contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val paramHash = LayoutParamKey.fromProfile(profile, contentW, contentH).hash()
        Logger.w(logTag, "open gate released ch=$activeChapter b1=$wantsB1 b2=$wantsB2")
        if (wantsB1) {
            val unit = unitAt(activeChapter)
            val ip = unit?.inProgress
            if (unit != null && ip != null) {
                dispatchB1(unit, ip, layoutEpoch, bc, contentW, contentH, paramHash, tempHeadDistancePages(ip))
            }
        }
        if (wantsB2) requestWholeBookRelayout(force = true)
    }

    /** Chapter title text (kept local: only the title probe uses the joined string). */
    private fun collectText(el: orilumn.reader.engine.html.MarkupElement): String {
        return if (el.isText) el.text
        else el.children.joinToString("") { collectText(it) }
    }

    /** Injects the viewport size; returns whether it changed (a change requires relayout). */
    fun setViewport(width: Int, height: Int): Boolean {
        val changed = setViewportLight(width, height)
        // 视口尺寸变化（旋转屏幕/开书/尺寸稳定点）导致版面改变 → 指纹必变，走统一
        // 收口清全书旧指纹磁盘表（守卫恒过；内容盒在边距补偿下恰不变时指纹
        // 不变，旧表仍有效，不删才是对的）。
        if (changed) cleanStaleDiskTables()
        return changed
    }

    /**
     * 视口快速切换（拉窗口 / 拖分栏的**每一帧**）：只换 [viewW]/[viewH]，**不清磁盘表、
     * 不动代际**；返回是否变化。
     *
     * 为什么与 [setViewport] 分开：拖一次窗口是几百帧，每帧尺寸都是一张新指纹 ⇒
     * [cleanStaleDiskTables] 每帧把本书分页表目录整个预扫一遍再逐文件删，而下一帧的尺寸
     * 又让这批表重新作废——净效果是把读者攒下的同书分页表（换字号来回即命中）全删干净。
     * 故拖动期间只换尺寸 + 本章轻刷新（[prepareRelayoutLight]，第一优先级），尺寸稳定后
     * 才由 [cleanStaleDiskTables] 与整书 B2 收口（第三优先级）。
     *
     * 期间旧指纹表按 [LayoutParamKey] 寻址永远命中不到，是纯孤儿，晚删不产生错误页。
     */
    fun setViewportLight(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val changed = width != viewW || height != viewH
        viewW = width
        viewH = height
        return changed
    }

    /**
     * 版式参数（[LayoutParamKey] 指纹）真变时的磁盘分页表清理收口（排版层·上）。
     *
     * 指纹与基线 [cleanBaselineParamHash] 一致 = 空操作：当前参数下的磁盘表
     * 全部保留 —— 非版式提交（夜间模式切换、开书探针回填后与存量参数一致、
     * 原书设置快照无变化）零误删。指纹偏离 = 删除全书**旧指纹**磁盘表（读路径
     * 按当前指纹寻址，旧指纹文件永远命中不到，是纯孤儿）并推进基线；同指纹的
     * 历史表保留（参数回退即命中）。
     *
     * 调用点 = 参数稳定点：面板外提交的收口（平板轻刷新节流循环末尾、桌面
     * 两段式第二段 [orilumn.reader.desktop.DesktopReaderHost.commitRelayout]）；
     * [setViewport] 与 [finalizeRelayoutAll] 同走本入口（视口变化/面板关闭的
     * 指纹必变，守卫恒过）。
     */
    fun cleanStaleDiskTables() {
        val hash = currentParamHash()
        if (hash == cleanBaselineParamHash) return
        cleanBaselineParamHash = hash
        if (bookId < 0) return
        runCatching { cacheStore()?.cleanStaleParams("book_$bookId", hash) }
            .onFailure { Logger.w(logTag, "cleanStaleDiskTables FAIL ${it.message}") }
    }

    /** 字体集合变化（导入/删除/系统字体变更）后的全书磁盘表全清。字体度量不进
     *  [LayoutParamKey]（键只含族名/字重锚点，不含度量）→ [cleanStaleDiskTables]
     *  的指纹清理抓不到同指纹旧表：集合一变，旧表几何全旧 —— 「字体修改必须删
     *  旧表」按全清兜底。B2 随后按当前指纹逐章重写；内存已驻表的章被 skip-fresh
     *  跳过重写，下个会话首次访问经 fullLayout 重塑（纯预热损失，非正确性问题）。 */
    fun cleanAllDiskTables() {
        cleanBaselineParamHash = currentParamHash()
        if (bookId < 0) return
        runCatching { cacheStore()?.cleanBookAll(bookId.toString()) }
            .onFailure { Logger.w(logTag, "cleanAllDiskTables FAIL ${it.message}") }
        // 页面快照与分页表是同一份版式的两种落盘物：字体集合一变（度量变），表清了快照也必须清，
        // 否则下次开书会命中"按旧字形算出来的行几何"（参数键里只有族名，认不出这种变化）。
        runCatching { pageSnapshotStore()?.clear(bookId) }
            .onFailure { Logger.w(logTag, "cleanAllDiskTables snapshot FAIL ${it.message}") }
    }

    /**
     * 宿主字库池当前的环境签名（[orilumn.reader.engine.skia.FontPoolSync] 的 `sig`）。
     * 由宿主每次同步池后回填；进 [PageSnapshot] 的键，字体文件被删/换后旧快照即不认。
     * null = 宿主没提供（测试/未接线），此时快照不做这项校验。
     */
    var fontPoolSignature: String? = null

    // ---- Layout ----

    /** Parses and caches [ChapterUnit.markup] for [index] WITHOUT laying the chapter out, so callers
     *  can inspect content length / significance (or compute a tail anchor) before deciding how the
     *  chapter should be built. Idempotent; no-op when already parsed. */
    private suspend fun ensureMarkup(index: Int): MarkupElement? {
        val unit = unitAt(index) ?: return null
        bindChapterFor(unit)
        if (unit.markup != null) return unit.markup
        layoutMutex.withLock {
            if (unit.markup == null) {
                // Import-built file first: tree + CSS + structure with zero epub text IO.
                // Epub fallback (pre-persist path, media chapters): parse, bind, and let the first
                // prepareLight converge the file via onStructureComputed.
                if (loadPersistedChapter(unit) == null) readChapterInto(unit, index)
            }
        }
        return unit.markup
    }

    /** Epub fallback for [ensureMarkup] (the pre-persist path, unchanged). */
    private fun readChapterInto(unit: ChapterUnit, index: Int) {
        val tree = readChapter(index)
        if (tree != null) {
            // 有修订却没能从持久化结构载入（首次导入 / 改过版心后的媒体章）：结构里的叶表
            // 是重放的前提，缺了就只能按原文排。这里当场把结构算出来（排版本来也要付这一笔，
            // 顺手落盘供下次冷开书直接复用）再重放，别让读者看着「改的字没变」。
            val revised = replayRevisionsOnFreshStructure(unit, tree)
            unit.ensureMarkup(revised, chapterTitle(revised))
        }
    }

    /**
     * 缺持久化结构时的修订重放（[readChapterInto] 用）：先用**原文**算一遍结构并落盘，
     * 再在同一棵树的内存副本上重放本章修订。
     *
     * 为什么不能「先按原文显示、等下次开书再说」：修订表一旦载入，宿主给阅读面的标注 / 选区 /
     * 书签全按修订表换算（[renderedOffset] 等）。正文还是原文、换算却按修订走，读者会看到
     * 「改的字没变，下面一串批注全部错位」（真机复报）。所以要么正文真的带上修订，要么换算
     * 全身而退（见 [revisionSpaceActive]）—— 两件事这里一起做。
     *
     * 结构落盘的是**原文**那份（重放只改内存副本，见 [applyTextRevisions]），随后
     * `saveUnitStructure` 因 `hasTextRevisions` 跳过，磁盘上的树与结构永远对得上。
     *
     * 算不出结构（版心未知 / 无排版器 / 结构为空）就原样返回原文，并把
     * [ChapterUnit.revisionReplayTried] 记上，免得每次载入都为它白算一遍。
     */
    private fun replayRevisionsOnFreshStructure(unit: ChapterUnit, tree: MarkupElement): MarkupElement {
        if (revisionMaps[unit.chapterIndex]?.isEmpty != false) return tree
        if (unit.revisionReplayTried) return tree
        val bc = layouter as? BoxChapterLayouter ?: return tree
        val bundle = unit.cssBundle ?: return tree
        if (viewW <= 0 || viewH <= 0) return tree
        val contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        unit.revisionReplayTried = true
        val t0 = platformNowMs()
        val blocks = runCatching {
            bc.prepareLight(tree, bundle, profile, contentW, unit.structureCache, contentH, href = chapterHrefOf(unit)).totalBlocks
        }.getOrElse {
            Logger.w(logTag, "revision: ch=${unit.chapterIndex} structure build FAILED ${it::class.simpleName}")
            0
        }
        if (blocks <= 0) return tree
        // 结构已算好（原文那份）：落盘让下次冷开书直接「载入结构 + 重放」，不再走这条补救路径。
        persistUnitStructure(unit, tree, ChapterStructureCodec.cssHashOf(bundle.cssTexts), contentW, contentH)
        val revised = applyTextRevisions(unit, tree)
        Logger.w(logTag, "revision: ch=${unit.chapterIndex} replayed on freshly computed structure " +
            "applied=${unit.hasTextRevisions} t=${platformNowMs() - t0}ms")
        return revised
    }

    /**
     * Loads one chapter's import-built file: resolves sheet texts through the book's deduped map,
     * rebuilds the identical `CssBundle`, takes the persisted post-process tree as-is (no XML
     * re-parse, no preprocess), and relinks the structure onto it. Returns the tree on success,
     * null when anything is missing or inconsistent (caller falls back to epub).
     *
     * Atomicity: `apply` fills `unit.structureCache` only on full success and never touches
     * `markup`; `cssBundle`/`ensureMarkup` are assigned only after it succeeds — a null return
     * always leaves the unit pristine for the epub fallback (which asserts first-bind).
     */
    private suspend fun loadPersistedChapter(unit: ChapterUnit): MarkupElement? {
        if (bookId < 0) return null
        val store = structureStore() ?: return null
        val ns = "book_$bookId"
        val file = runCatching { store.readChapter(ns, unit.chapterIndex) }.getOrNull() ?: return null
        val sheets = runCatching { store.readSheets(ns) }.getOrNull() ?: return null
        val texts = file.sheetHashes.map { sheets[it] ?: return null }
        if (texts.size != file.baseHrefs.size) return null
        if (ChapterStructureCodec.cssHashOf(texts) != file.cssHash) return null
        // 视口口径：与视口无关的结构（键 0）任何版心都能用；带视口键的结构只在同一版心下成立
        // （作者 CSS 含视口相关媒体查询时，块/叶集合随版心变化）。版心未知时宁可不复用。
        val storedKey = file.structure.viewportKey
        if (storedKey == 0L) {
            if (ChapterStructurePersist.hasMediaRules(texts)) return null
        } else {
            if (viewW <= 0 || viewH <= 0) return null
            val contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
            val contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
            if (storedKey != ChapterStructurePersist.viewportKeyOf(contentW, contentH)) return null
        }
        if (!ChapterStructurePersist.apply(file.tree, file.structure, file.cssHash, unit.structureCache)) {
            return null
        }
        unit.cssBundle = CssBundle(texts, file.baseHrefs)
        val tree = applyTextRevisions(unit, file.tree)
        unit.ensureMarkup(tree, chapterTitle(tree))
        Logger.w(logTag, "open: ch=${unit.chapterIndex} chapter loaded from persist leaves=${file.structure.leafRefs.size}")
        return tree
    }

    /**
     * 把本章修订套到刚载入的章树上（正文修改 v3，方案 §8.5）。
     *
     * **只改内存**：结构缓存同步改成渲染空间（叶表 / 起点 / owner / 生成内容），章树换成重放后的副本；
     * 磁盘上的原树与结构一个字节都不动（[ChapterUnit.hasTextRevisions] 让 `saveUnitStructure` 跳过）。
     *
     * 失败（修订表非法、重放抛错）一律退回原树：宁可显示原文，也不能排出半套修订。
     */
    private fun applyTextRevisions(unit: ChapterUnit, tree: MarkupElement): MarkupElement {
        val map = revisionMaps[unit.chapterIndex] ?: run {
            reviewTablePlans = reviewTablePlans - unit.chapterIndex
            return tree
        }
        if (map.isEmpty) {
            reviewTablePlans = reviewTablePlans - unit.chapterIndex
            return tree
        }
        val bc = layouter as? BoxChapterLayouter ?: return tree
        val cache = unit.structureCache
        val contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val leafPaths = cache.leaves.map { MarkupPaths.nodePath(tree, it) }
        val starts = cache.globalCharStarts
        val t0 = platformNowMs()
        // 叶内修订带的块级形态（叶下标 → 目标形态）；合并修订的形态随 Merge 走，不在这里。
        val blockOfLeaf = HashMap<Int, BlockKind>(map.revisions.size)

        // 跨叶修订（段数变了）：按叶边界找首末叶，交给重放做合并 / 拆分（方案 D-34 修订版）。
        fun leafOfOffset(offset: Int): Int {
            var lo = 0
            var hi = starts.size - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (starts[mid] <= offset) lo = mid else hi = mid - 1
            }
            return lo
        }
        val merges = ArrayList<orilumn.reader.engine.revision.ChapterRevisionReplay.Merge>()
        val mergeIds = HashSet<Long>()
        // 整表结构修订：重放走专用通道（整表重建），绝不按叶分段落字。
        val tableEdits = ArrayList<orilumn.reader.engine.revision.ChapterRevisionReplay.TableEdit>()
        val tableEditIds = HashSet<Long>()
        // 整表结构修订的 id：审阅视图据此不按「原文 + 就地插入」展开，而是直接按结果整表重建
        // （见 `ChapterRevisionMap.structuralIds`）；正常视图不看这一项。
        val structuralIds = map.revisions
            .filter { it.editedBlocks.firstOrNull()?.startsWith("T") == true }
            .map { it.id }
            .toSet()
        // 原书空间的块尾（重放**之前**的叶起点）：并段 / 拆段时「哪几道段界在这一段里」要靠它。
        val blockEndsBefore = if (starts.size > 1) {
            IntArray(starts.size - 1) { starts[it + 1].toInt() }
        } else {
            IntArray(0)
        }
        // 审阅视图的修订表要在**重放之前**建好：排版（拆块 / 就地插入）与上色 / 换算必须是同一份。
        var reviewMap: ChapterRevisionMap? = null
        // 正常视图「只改标记」修订的原书行内结构（见下方投影）：修改卡重开旧修订时要用，
        // 与审阅痕迹同一份来源。只给文字逐字没变的修订算，数量通常很少，代价可以忽略。
        var normalSpans: Map<orilumn.reader.data.revision.TextRevision, List<InlineMarkup.StyleSpan>> =
            emptyMap()
        // 同一批修订盖住的原文（同一份叶投影）：修订清单的行摘要要按它摊出审阅空间那一段
        // （`ChapterRevisionMap.reviewExcerpt`）。审阅视图自己会建这一份，正常视图只有这里补。
        var normalTexts: Map<orilumn.reader.data.revision.TextRevision, String> = emptyMap()
        // 同一批修订盖住的那一块**原来**的形态：修订清单要把被删掉的 `- ` / `## ` 排出来
        // （`FormatTraces`）。审阅视图自己会建，正常视图也得有——清单是在正常视图里打开的，
        // 少了这份，删掉列表符号的修订在清单里就只剩一段看不出变化的文字（用户复报）。
        var normalKinds: Map<orilumn.reader.data.revision.TextRevision, List<BlockKind>> = emptyMap()
        // 整表结构修订 → 审阅视图的行级对照（删掉的行留在原处标红、新加的行标绿）。
        // 重放与修订表必须用同一份计划，所以在这里一次算好，两边共用。
        val tableReviewPlans = HashMap<Long, TableReviewPlan>(2)
        if (starts.isNotEmpty()) {
            if (reviewMode) {
                val indices = HashSet<Int>(map.revisions.size * 2)
                for (r in map.revisions) {
                    val a = leafOfOffset(r.charStart)
                    val b = if (r.originalLength == 0) a else leafOfOffset(r.charEnd - 1)
                    for (k in a..b) indices += k
                }
                val projections = bc.originalLeafProjections(
                    cssBundle = unit.cssBundle,
                    profile = profile,
                    contentW = contentW,
                    contentH = contentH,
                    structure = cache,
                    leafIndices = indices,
                )
                if (projections.isNotEmpty()) {
                    val leafTexts = projections.mapValues { it.value.text }
                    val texts =
                        HashMap<orilumn.reader.data.revision.TextRevision, String>(map.revisions.size * 2)
                    // 修订起点那一块**原来**的形态：只改标记的修订要把被删掉的标记排出来
                    // （`## 你好世界` 删掉 `## ` 时留一个红 `## `），见 `FormatTraces`。
                    val kinds = HashMap<orilumn.reader.data.revision.TextRevision, List<BlockKind>>(
                        map.revisions.size * 2,
                    )
                    // 这一段**原来**盖着哪些行内元素：只删掉 `**` / 反引号 / 链接这类标记的修订，
                    // 要把标记本身排进版面（同上，见 `FormatTraces`）。
                    val spans = HashMap<
                        orilumn.reader.data.revision.TextRevision,
                        List<InlineMarkup.StyleSpan>,
                        >(map.revisions.size * 2)
                    for (r in map.revisions) {
                        val a = leafOfOffset(r.charStart)
                        val b = if (r.originalLength == 0) a else leafOfOffset(r.charEnd - 1)
                        val t = originalRangeText(r, a, b, leafTexts, starts) ?: continue
                        texts[r] = t
                        cache.leaves.getOrNull(a)?.let { leaf ->
                            BlockKind.ofElement(leaf)?.let { kinds[r] = listOf(it) }
                        }
                        originalRangeSpans(r, a, b, projections, starts)?.let { spans[r] = it }
                    }
                    // 表格整表结构修订：按「旧行 + 新行」生成审阅对照，红绿直接落在表格里。
                    // 对不上（格结构取不到 / 行文字长度不符）就不给计划，退回直接显示新表。
                    val structuralOverlays =
                        HashMap<orilumn.reader.data.revision.TextRevision, ReviewOverlay.Plan>(2)
                    for (r in map.revisions) {
                        if (r.editedBlocks.firstOrNull()?.startsWith("T") != true) continue
                        val plan = buildTableReviewPlan(unit, r, bc, contentW, contentH, leafTexts, starts)
                            ?: continue
                        tableReviewPlans[r.id] = plan
                        structuralOverlays[r] = plan.overlay
                    }
                    reviewMap = ChapterRevisionMap(
                        map.revisions,
                        originalBlockEnds = blockEndsBefore,
                        originalTexts = texts,
                        originalKinds = kinds,
                        originalSpans = spans,
                        structuralIds = structuralIds,
                        structuralPlans = structuralOverlays,
                    )
                }
            } else {
                // 正常视图不建审阅表，但两类修订同样需要这一份原书投影：
                //  - **只改标记**（文字逐字没变）的：修改卡靠它区分「读者这次新写的标记」与
                //    「书本来就有的元素」（见 `FormatTraces.freshSpans` → `splitAmbientSpans`），
                //    清单靠它排行内标记痕迹；
                //  - **改了块形态**的：清单要排出被删 / 新写的块标记（`- ` / `## ` …），
                //    与文字改没改无关（`FormatTraces.block`）。少了这份，删掉列表符号的修订
                //    在清单里就只剩一段看不出变化的文字（用户复报）。
                // 其余改了字、又没动块形态的修订两头坐标不同，用不上，跳过——数量通常很少，
                // 投影的代价可以忽略。
                val projected = map.revisions.filter { r ->
                    (r.originalLength > 0 && r.text.length == r.originalLength) ||
                        r.blockKinds.isNotEmpty()
                }
                if (projected.isNotEmpty()) {
                    val indices = HashSet<Int>(projected.size * 2)
                    for (r in projected) {
                        val a = leafOfOffset(r.charStart)
                        val b = leafOfOffset(r.charEnd - 1)
                        for (k in a..b) indices += k
                    }
                    val projections = bc.originalLeafProjections(
                        cssBundle = unit.cssBundle,
                        profile = profile,
                        contentW = contentW,
                        contentH = contentH,
                        structure = cache,
                        leafIndices = indices,
                    )
                    if (projections.isNotEmpty()) {
                        val leafTexts = projections.mapValues { it.value.text }
                        val out = HashMap<
                            orilumn.reader.data.revision.TextRevision,
                            List<InlineMarkup.StyleSpan>,
                            >(projected.size * 2)
                        val texts = HashMap<orilumn.reader.data.revision.TextRevision, String>(
                            projected.size * 2,
                        )
                        val kinds = HashMap<
                            orilumn.reader.data.revision.TextRevision,
                            List<BlockKind>,
                            >(projected.size * 2)
                        for (r in projected) {
                            val a = leafOfOffset(r.charStart)
                            val b = leafOfOffset(r.charEnd - 1)
                            originalRangeText(r, a, b, leafTexts, starts)?.let { texts[r] = it }
                            originalRangeSpans(r, a, b, projections, starts)?.let { out[r] = it }
                            cache.leaves.getOrNull(a)?.let { leaf ->
                                BlockKind.ofElement(leaf)?.let { kinds[r] = listOf(it) }
                            }
                        }
                        normalSpans = out
                        normalTexts = texts
                        normalKinds = kinds
                    }
                }
            }

            // 行范围卡片要用同一份计划（读者拖选的那一行 → 改完的那张表第几行），在这里存下来。
            reviewTablePlans = if (reviewMode) {
                reviewTablePlans + (unit.chapterIndex to tableReviewPlans)
            } else {
                reviewTablePlans - unit.chapterIndex
            }

            // 段界要动（并段 / 拆段）的那几条走整叶重塑。重塑只认得**本组**那几条修订，
            // 所以同一片叶上的其他改动必须一起拼进这一组：重放会把各自的替换文字按原位拼回
            // 原叶文字，再按段界一次性拆块（见 ChapterRevisionReplay.composeLeaf）。
            // 早先只把撞车的那条踢回叶内落字，但重放处理合并组时不再走叶内落字，
            // 于是「同一段里两处修改」会被整组覆盖掉，只保住其中一处。
            val aOf = HashMap<orilumn.reader.data.revision.TextRevision, Int>(map.revisions.size)
            val bOf = HashMap<orilumn.reader.data.revision.TextRevision, Int>(map.revisions.size)
            for (r in map.revisions) {
                val a = leafOfOffset(r.charStart)
                aOf[r] = a
                bOf[r] = if (r.originalLength == 0) a else leafOfOffset(r.charEnd - 1)
            }
            // 整表结构修订（`editedBlocks` 首码大写 `T`）：走专用通道整表重建，绝不按叶分段落字
            // ——那会把整张表的文字塞进每一行。审阅视图同样落结构，只是不在表上画红绿 ¶。
            for (r in map.revisions) {
                if (r.editedBlocks.firstOrNull()?.startsWith("T") != true) continue
                val rows = r.editedBlocks.mapNotNull {
                    orilumn.reader.engine.revision.TableRowInfo.fromWire(it)
                }
                var ok = true
                when {
                    rows.isEmpty() && r.text.isNotEmpty() -> ok = false
                    rows.isNotEmpty() && rows.sumOf { it.textLength } != r.text.length -> ok = false
                }
                val a = aOf.getValue(r)
                val b = bOf.getValue(r)
                val leaf = cache.leaves.getOrNull(a)
                if (!ok || leaf == null || leaf.tag != "tr") {
                    Logger.w(
                        logTag,
                        "whole-table revision skipped ch=${unit.chapterIndex} rev=${r.id} " +
                            "range=[${r.charStart}, ${r.charEnd}) leaves=[$a, $b]",
                    )
                    tableEditIds += r.id
                    continue
                }
                tableEdits += orilumn.reader.engine.revision.ChapterRevisionReplay.TableEdit(
                    firstLeaf = a,
                    lastLeaf = b,
                    start = r.charStart - starts[a].toInt(),
                    endExclusive = r.charEnd - starts[a].toInt(),
                    text = r.text,
                    rows = rows,
                    revisionId = r.id,
                    styles = r.styles?.let(InlineMarkup::fromStored),
                    rowSources = r.rowSources?.takeIf { it.size == rows.size },
                    review = if (reviewMode) tableReviewPlans[r.id] else null,
                )
                tableEditIds += r.id
            }
            val needsBlocks = HashMap<orilumn.reader.data.revision.TextRevision, Boolean>(map.revisions.size)
            for (r in map.revisions) {
                needsBlocks[r] = if (reviewMode) {
                    reviewMap?.overlay(r)?.needsBlocks == true
                } else {
                    // 跨叶，或带段界（读者在段内新敲的换行）。段界不占字符，单看区间长度认不出来。
                    aOf.getValue(r) != bOf.getValue(r) ||
                        r.text.indexOf(RevisionBlocks.SEPARATOR) >= 0
                }
            }
            // 块级形态：叶内修订带的形态落在它起点的叶上（合并修订随 Merge 走）。
            for (r in map.revisions) {
                if (r.id in mergeIds || r.blockKinds.isEmpty()) continue
                val kind = BlockKind.fromWire(r.blockKinds.first()) ?: continue
                blockOfLeaf[aOf.getValue(r)] = kind
            }

            // 叶区间相交的修订归成一组：不分先后、也不分是合并还是叶内落字，一次性交给重放。
            // 整表结构修订走自己的通道，不参与合并分组（它的文字不是按段切的）。
            val grouped = map.revisions.filter { it.id !in tableEditIds }
            val parent = IntArray(grouped.size) { it }
            fun find(i: Int): Int {
                var x = i
                while (parent[x] != x) {
                    parent[x] = parent[parent[x]]
                    x = parent[x]
                }
                return x
            }
            fun union(i: Int, j: Int) {
                val x = find(i)
                val y = find(j)
                if (x != y) parent[y] = x
            }
            for (i in grouped.indices) {
                for (j in i + 1 until grouped.size) {
                    val ri = grouped[i]
                    val rj = grouped[j]
                    if (aOf.getValue(ri) <= bOf.getValue(rj) && aOf.getValue(rj) <= bOf.getValue(ri)) {
                        union(i, j)
                    }
                }
            }
            val groups = LinkedHashMap<Int, MutableList<orilumn.reader.data.revision.TextRevision>>()
            for ((i, r) in grouped.withIndex()) {
                groups.getOrPut(find(i)) { ArrayList() }.add(r)
            }

            for (group in groups.values) {
                if (group.none { needsBlocks[it] == true }) continue
                val first = group.minOf { aOf.getValue(it) }
                val last = group.maxOf { bOf.getValue(it) }
                // 不能合并的叶（图片 / 表格行 / 匿名叶）整组退回叶内落字；计划侧本就拒绝
                // 跨到这些块的选区，走到这里只可能是老数据，记一笔、不猜。
                if ((first..last).any {
                        val k = cache.leaves.getOrNull(it)
                        k == null || leafPaths.getOrNull(it) == null || !RevisionBlocks.mergeableLeaf(k)
                    }
                ) {
                    Logger.w(
                        logTag,
                        "revision merge conflict ch=${unit.chapterIndex} leaves=[$first, $last] " +
                            "ranges=${group.map { "[${it.charStart}, ${it.charEnd})" }}",
                    )
                    continue
                }
                for (r in group) {
                    val base = starts[first].toInt()
                    // 审阅视图：这一段在审阅空间的模样（原文各字原样在内，新写的字插在原位，
                    // 段界改成 ¶ + 块边界）。正常视图：修订文字本身就是整段替换。
                    val review = if (reviewMode) reviewMap?.overlay(r) else null
                    merges += orilumn.reader.engine.revision.ChapterRevisionReplay.Merge(
                        // 同组共用「组的首叶」：重放按首叶归组，各条若各报自己的首叶，
                        // 跨叶那条后面的叶内修订会落进另一个组、被整组覆盖掉。
                        firstLeaf = first,
                        lastLeaf = bOf.getValue(r),
                        start = r.charStart - base,
                        endExclusive = r.charEnd - base,
                        text = review?.text ?: if (reviewMode) {
                            r.text.replace(RevisionBlocks.SEPARATOR, '\n')
                        } else {
                            r.text
                        },
                        revisionId = r.id,
                        // 样式跟着文字走：审阅空间的文字不是修订文字那把尺，得先换算过去
                        // （保留字也有位置，见 ReviewOverlay.Plan.stylesInText），否则新字
                        // 不知道该落在哪，会粘进段首那个行内元素里（读者复报：新加的行成了代码样式）。
                        // 老修订没存样式（null）就保持「新字挂左邻」的老行为。
                        styles = r.styles?.let { stored ->
                            val spans = InlineMarkup.fromStored(stored)
                            review?.stylesInText(r.text, spans) ?: spans
                        },
                        // 块级形态按段对齐（数量对不上时重放自己会丢弃，宁可不改结构也不猜）。
                        // 审阅视图同样要带：读者就在审阅视图里改字，形态不跟着走等于白写。
                        kinds = r.blockKinds.takeIf { it.isNotEmpty() }?.map { BlockKind.fromWire(it) },
                    )
                    mergeIds += r.id
                }
            }
        }

        // 只在内存里修正 delta 用：叶下标 → 这一叶上真正被应用的修订。
        val revisionsByLeaf = LinkedHashMap<Int, MutableList<orilumn.reader.data.revision.TextRevision>>()
        // 表格行叶 → 卡片提交时落库的目标格结构（重放按它把新文字分回各格）。
        val rowTargets = HashMap<MarkupElement, orilumn.reader.engine.revision.TableRowInfo>()
        val result = runCatching {
            bc.replayRevisions(
                markup = tree,
                cssBundle = unit.cssBundle,
                profile = profile,
                contentW = contentW,
                contentH = contentH,
                structure = cache,
                leafPaths = leafPaths,
                editsForLeaf = { leafIndex, leafStart ->
                    // 叶的原书区间 = 本叶起点到下一叶起点（末叶到章尾）。跨叶修订走合并路径，
                    // 这里跳过；叶内修订不该越界，真出现就跳过并记日志，不猜。
                    val leafEnd = if (leafIndex + 1 < cache.leaves.size) {
                        cache.globalCharStarts[leafIndex + 1].toInt()
                    } else {
                        Int.MAX_VALUE
                    }
                    val out = ArrayList<LeafTextEditor.Edit>(2)
                    for (r in map.revisionsTouching(leafStart, leafEnd)) {
                        // 走合并路径的（段界要并 / 要拆）整段由重放处理，这里一律跳过；
                        // 整表结构修订同理（由 `tableEdits` 整表重建）。
                        if (r.id in mergeIds || r.id in tableEditIds) continue
                        if (reviewMode) {
                            val plan = reviewMap?.overlay(r)
                            if (plan == null) {
                                // 拿不到原书文字（对不上）：按正常视图落字，宁可不画红绿，
                                // 也不能排出「一半原文一半结果」的半套。
                                if (r.charEnd > leafEnd) {
                                    Logger.w(
                                        logTag,
                                        "revision crosses leaf boundary ch=${unit.chapterIndex} leaf=$leafIndex " +
                                            "range=[${r.charStart}, ${r.charEnd}) leafEnd=$leafEnd",
                                    )
                                    continue
                                }
                                out += LeafTextEditor.Edit(
                                    start = r.charStart - leafStart,
                                    endExclusive = r.charEnd - leafStart,
                                    text = r.text.replace(RevisionBlocks.SEPARATOR, '\n'),
                                )
                                continue
                            }
                            // 就地插入：原文一个字都不动，只把新写的字（含 ¶）插在原位。
                            // 只落本叶那几处；同一段跨几叶时各叶各落自己那几处。
                            //
                            // 叶尾（`at == leafEnd`）那一处默认归**下一叶**（下一叶的 `at >= leafStart`
                            // 会收下它）；但这条修订若也正好在本叶结束，下一叶的 `revisionsTouching`
                            // 看不到它（判据是 `charEnd > leafStart`），两叶都不落就把字吞了。
                            // 实测整段引用句的收尾引号就是这样消失的：审阅正文比换算表少两格，
                            // 切回正常视图时页首错一行。
                            //
                            // 例外（读者 2026-11-12 复报）：整条修订都在本叶、这一段又没有段界要动时，
                            // 整段重建一次，**保留字也套上修订后的行内结构**——读者给整段加斜体 /
                            // 粗体，审阅视图里就得看见斜体 / 粗体，不能只剩两个绿 `*`。
                            // 老修订没存样式（null）就仍走下面的就地插入，保持「新字挂左邻」的旧行为。
                            val storedStyles = r.styles
                            if (storedStyles != null &&
                                r.charStart >= leafStart &&
                                r.charEnd <= leafEnd &&
                                plan.text.indexOf(RevisionBlocks.SEPARATOR) < 0
                            ) {
                                out += LeafTextEditor.Edit(
                                    start = r.charStart - leafStart,
                                    endExclusive = r.charEnd - leafStart,
                                    text = plan.text,
                                    styles = plan.stylesInText(r.text, InlineMarkup.fromStored(storedStyles)),
                                )
                                continue
                            }
                            // 新字带不带行内样式：修订有显式样式时按区间落（新字落在元素外），
                            // 没有（老修订）就沿用「挂左邻」。区间先换算到审阅空间的偏移。
                            val reviewStyles = storedStyles?.let { stored ->
                                plan.stylesInReview(r.text, InlineMarkup.fromStored(stored))
                            }
                            for (ins in plan.insertions) {
                                val at = r.charStart + ins.at
                                if (at < leafStart || at > leafEnd) continue
                                if (at == leafEnd && r.charEnd != leafEnd) continue
                                val p = at - leafStart
                                val spans = if (ins.isTrace) {
                                    // 格式痕迹只是标记本身，不套修订的行内样式。
                                    null
                                } else {
                                    reviewStyles?.let { all ->
                                        val from = ins.at
                                        val to = ins.at + ins.text.length
                                        all.filter { it.start < to && it.endExclusive > from }.map {
                                            InlineMarkup.StyleSpan(
                                                (it.start - from).coerceAtLeast(0),
                                                (it.endExclusive - from).coerceAtMost(ins.text.length),
                                                it.sig,
                                            )
                                        }
                                    }
                                }
                                out += LeafTextEditor.Edit(
                                    start = p,
                                    endExclusive = p,
                                    text = ins.text,
                                    styles = spans,
                                )
                            }
                            continue
                        }
                        if (r.charEnd > leafEnd) {
                            Logger.w(
                                logTag,
                                "revision crosses leaf boundary ch=${unit.chapterIndex} leaf=$leafIndex " +
                                    "range=[${r.charStart}, ${r.charEnd}) leafEnd=$leafEnd",
                            )
                            continue
                        }
                        revisionsByLeaf.getOrPut(leafIndex) { ArrayList() }.add(r)
                        out += LeafTextEditor.Edit(
                            start = r.charStart - leafStart,
                            endExclusive = r.charEnd - leafStart,
                            styles = if (reviewMode || r.text.indexOf(RevisionBlocks.SEPARATOR) >= 0) {
                                null
                            } else {
                                r.styles?.let(InlineMarkup::fromStored)
                            },
                            // 段界本该由合并路径拆块；走到这里说明这一叶被占用了，
                            // 降级成段内换行（`<br>`）：文字不丢，只是不拆段。
                            text = if (r.text.indexOf(RevisionBlocks.SEPARATOR) >= 0) {
                                r.text.replace(RevisionBlocks.SEPARATOR, '\n')
                            } else {
                                r.text
                            },
                        )
                    }
                    // 表格行：目标格结构取本叶**最新**那条修订落库的形状（它的卡片看到的是
                    // 之前所有修订之后的整行文字）。审阅空间的文字与它不同尺，不给。
                    if (!reviewMode) {
                        val leaf = cache.leaves.getOrNull(leafIndex)
                        if (leaf != null && leaf.tag == "tr") {
                            val latest = map.revisionsTouching(leafStart, leafEnd)
                                .filter { it.id !in mergeIds && it.id !in tableEditIds }
                                .maxByOrNull { it.id }
                            latest?.editedBlocks
                                ?.firstNotNullOfOrNull { orilumn.reader.engine.revision.TableRowInfo.fromWire(it) }
                                ?.let { rowTargets[leaf] = it }
                        }
                    }
                    out
                },
                merges = merges,
                blockOfLeaf = { index -> blockOfLeaf[index] },
                tableOfRow = { leaf -> rowTargets[leaf] },
                tableEdits = tableEdits,
            )
        }.getOrElse {
            Logger.w(logTag, "revision replay failed ch=${unit.chapterIndex}: ${it::class.simpleName}")
            return tree
        }

        // 重放实测长度 vs 库里的 delta：存储的 delta 是提交时按预归一算的，节点边界空白折叠
        // 仍可能差一两个字（方案 §8.10 最大风险）。换算以实测为准，只改内存、不静默改库。
        // 审阅视图不修正：那里的叶增量是「插入长度」，与库里的替换增量不是一回事。
        val fixedRevisions = if (reviewMode) {
            null
        } else {
            MeasuredDeltaFix.apply(
                revisions = map.revisions,
                revisionsByLeaf = revisionsByLeaf,
                measuredLeafDeltas = result.measuredLeafDeltas,
                measuredById = result.measuredRevisionDeltas,
            ) { leaf, stored, measured, revisionId ->
                Logger.w(
                    logTag,
                    "revision delta drift ch=${unit.chapterIndex} leaf=$leaf stored=$stored " +
                        "measured=$measured rev=$revisionId",
                )
            }
        }
        // 审阅视图用「重放前」就建好的那份表（排版与换算必须是同一份）；正常视图换成实测修正过的。
        val nextMap = if (reviewMode) {
            reviewMap ?: ChapterRevisionMap(
                map.revisions,
                originalBlockEnds = blockEndsBefore,
                structuralIds = structuralIds,
            )
        } else {
            when {
                // delta 被实测修正过：实例换了，按 id 把「只改标记」的原书结构挪到新实例上。
                fixedRevisions != null -> {
                    val spansById = normalSpans.entries.associate { it.key.id to it.value }
                    val spans = if (spansById.isEmpty()) {
                        emptyMap()
                    } else {
                        fixedRevisions.mapNotNull { r -> spansById[r.id]?.let { r to it } }.toMap()
                    }
                    val textsById = normalTexts.entries.associate { it.key.id to it.value }
                    val texts = if (textsById.isEmpty()) {
                        emptyMap()
                    } else {
                        fixedRevisions.mapNotNull { r -> textsById[r.id]?.let { r to it } }.toMap()
                    }
                    val kindsById = normalKinds.entries.associate { it.key.id to it.value }
                    val kinds = if (kindsById.isEmpty()) {
                        emptyMap()
                    } else {
                        fixedRevisions.mapNotNull { r -> kindsById[r.id]?.let { r to it } }.toMap()
                    }
                    ChapterRevisionMap(
                        fixedRevisions,
                        originalBlockEnds = blockEndsBefore,
                        originalTexts = texts,
                        originalKinds = kinds,
                        originalSpans = spans,
                    )
                }
                // 拿到「只改标记」的原书结构：连同上一次载入补出来的原文快照一起挂上。
                normalSpans.isNotEmpty() || normalTexts.isNotEmpty() || normalKinds.isNotEmpty() ->
                    ChapterRevisionMap(
                        map.revisions,
                        originalBlockEnds = blockEndsBefore,
                        originalTexts = normalTexts + map.originalTexts,
                        originalKinds = normalKinds + map.originalKinds,
                        originalSpans = normalSpans + map.originalSpans,
                        structuralIds = map.structuralIds,
                    )
                else -> null
            }
        }
        if (nextMap != null) revisionMaps = revisionMaps + (unit.chapterIndex to nextMap)

        // 结构重链：叶按同序换成新树上的节点；owner / 生成内容的键都是**元素**，
        // 用重放给出的「旧节点 → 新节点」对照表换过去（合并 / 拆分后叶数会变，不能再按路径猜）。
        val bg = HashMap<MarkupElement, MarkupElement>(cache.leafToBackgroundOwner.size)
        val avoid = HashMap<MarkupElement, MarkupElement>(cache.leafToBreakInsideAvoidOwner.size)
        for (n in result.leaves.indices) {
            val oldIdx = result.leafOrigin.getOrNull(n) ?: continue
            val oldLeaf = cache.leaves.getOrNull(oldIdx) ?: continue
            val newLeaf = result.leaves[n]
            cache.leafToBackgroundOwner[oldLeaf]?.let { owner ->
                val mapped = if (owner === oldLeaf) newLeaf else result.elementMap[owner]
                if (mapped != null) bg[newLeaf] = mapped
            }
            cache.leafToBreakInsideAvoidOwner[oldLeaf]?.let { owner ->
                val mapped = if (owner === oldLeaf) newLeaf else result.elementMap[owner]
                if (mapped != null) avoid[newLeaf] = mapped
            }
        }
        val gen = HashMap<MarkupElement, Pair<String?, String?>>(cache.genStrings.size)
        for ((el, pair) in cache.genStrings) {
            val target = result.elementMap[el] ?: continue
            gen[target] = pair
        }
        // 重建 / 合并出来的叶沿用来源叶的生成内容（同一 tag/class，::before/::after 不变）。
        for (n in result.leaves.indices) {
            val oldIdx = result.leafOrigin.getOrNull(n) ?: continue
            val pair = cache.genStrings[cache.leaves.getOrNull(oldIdx) ?: continue] ?: continue
            gen[result.leaves[n]] = pair
        }
        cache.leaves = result.leaves
        cache.globalCharStarts = result.charStarts
        cache.leafToBackgroundOwner = bg
        cache.leafToBreakInsideAvoidOwner = avoid
        cache.genStrings = gen
        unit.hasTextRevisions = true
        Logger.w(
            logTag,
            "open: ch=${unit.chapterIndex} revisions=${map.revisions.size} merges=${merges.size} " +
                "degraded=${result.degradedLeaves} recompute=${result.needsRecompute} " +
                "t=${platformNowMs() - t0}ms",
        )
        return result.root
    }

    /**
     * 给一条整表结构修订生成**审阅视图的行级对照**（见 [TableReviewPlan]）。
     *
     * 旧行从重放前的叶表里取（每片 `tr` 叶一行），新行从 `editedBlocks` 的 `T…` / `t…` 短码取；
     * 两边文字必须与修订区间 / `text` 逐字对上，取不到就不给计划（退回直接显示新表、不画红绿）。
     */
    private fun buildTableReviewPlan(
        unit: ChapterUnit,
        r: TextRevision,
        bc: BoxChapterLayouter,
        contentW: Int,
        contentH: Int,
        leafTexts: Map<Int, String>,
        starts: LongArray,
    ): TableReviewPlan? {
        if (starts.isEmpty()) return null
        val cache = unit.structureCache
        val first = leafIndexAt(starts, r.charStart)
        val last = if (r.originalLength == 0) first else leafIndexAt(starts, r.charEnd - 1)
        if (first < 0 || last < first || last >= cache.leaves.size) return null
        val oldRows = ArrayList<TableReviewPlan.RowInfo>(last - first + 1)
        var oldTotal = 0
        for (k in first..last) {
            val leaf = cache.leaves.getOrNull(k) ?: return null
            if (leaf.tag != "tr") return null
            val leafText = leafTexts[k] ?: return null
            val from = if (k == first) r.charStart - starts[k].toInt() else 0
            val to = if (k == last) r.charEnd - starts[k].toInt() else leafText.length
            if (from < 0 || to > leafText.length || from > to) return null
            val text = leafText.substring(from, to)
            val info = bc.tableRowInfoOf(
                cssBundle = unit.cssBundle,
                profile = profile,
                contentW = contentW,
                contentH = contentH,
                structure = cache,
                row = leaf,
            ) ?: return null
            if (!info.covers(text)) return null
            oldRows += TableReviewPlan.RowInfo(text, info.cells)
            oldTotal += text.length
        }
        if (oldTotal != r.originalLength) return null
        val newRows = r.editedBlocks.mapNotNull { TableRowInfo.fromWire(it) }
        if (newRows.size != r.editedBlocks.size) return null
        if (newRows.sumOf { it.textLength } != r.text.length) return null
        val newInfos = ArrayList<TableReviewPlan.RowInfo>(newRows.size)
        var cursor = 0
        for (row in newRows) {
            val end = cursor + row.textLength
            if (end > r.text.length) return null
            newInfos += TableReviewPlan.RowInfo(r.text.substring(cursor, end), row.cells)
            cursor = end
        }
        if (cursor != r.text.length) return null
        return TableReview.plan(oldRows, newInfos, r.rowSources)
    }

    /** 原书偏移落在哪一片叶（[starts] 升序；调用方保证非空）。 */
    private fun leafIndexAt(starts: LongArray, offset: Int): Int {
        var lo = 0
        var hi = starts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= offset) lo = mid else hi = mid - 1
        }
        return lo
    }

    /**
     * 修订盖住的**原书文字**（原书空间；跨叶时各叶按顺序相连，段界不算字）。
     *
     * 零长度修订（纯插入）返回空串；叶文本缺项 / 越界（重放前的结构与库里的修订对不上）
     * 返回 null——调用方据此退回「不猜」的路径。
     */
    private fun originalRangeText(
        r: orilumn.reader.data.revision.TextRevision,
        firstLeaf: Int,
        lastLeaf: Int,
        leafTexts: Map<Int, String>,
        starts: LongArray,
    ): String? {
        if (r.originalLength == 0) return ""
        val old = StringBuilder(r.originalLength)
        for (k in firstLeaf..lastLeaf) {
            val text = leafTexts[k] ?: return null
            val from = if (k == firstLeaf) r.charStart - starts[k].toInt() else 0
            val to = if (k == lastLeaf) r.charEnd - starts[k].toInt() else text.length
            if (from < 0 || to > text.length || from > to) return null
            old.append(text, from, to)
        }
        return old.toString()
    }

    /**
     * 修订区间**原来**盖着哪些行内元素（坐标相对 [TextRevision.charStart]）。
     *
     * 与 [originalRangeText] 同一套叶投影：跨叶的按叶界拼起来，裁到修订区间以内。
     * 取不到任何一片叶的投影时返回 null（调用方据此「行内痕迹不画」），
     * 而不是空表（空表的意思是「原来就没有行内结构」，读者新写的标记会画成绿字）。
     */
    private fun originalRangeSpans(
        r: orilumn.reader.data.revision.TextRevision,
        firstLeaf: Int,
        lastLeaf: Int,
        projections: Map<Int, BoxChapterLayouter.LeafProjection>,
        starts: LongArray,
    ): List<InlineMarkup.StyleSpan>? {
        if (r.originalLength == 0) return emptyList()
        val out = ArrayList<InlineMarkup.StyleSpan>(4)
        var seen = false
        for (k in firstLeaf..lastLeaf) {
            val p = projections[k] ?: continue
            seen = true
            val leafStart = starts[k].toInt()
            val from = if (k == firstLeaf) r.charStart - leafStart else 0
            val to = if (k == lastLeaf) r.charEnd - leafStart else p.text.length
            if (from < 0 || to > p.text.length || from > to) continue
            val base = leafStart - r.charStart
            for (s in p.spans) {
                val a = maxOf(s.start, from)
                val b = minOf(s.endExclusive, to)
                if (b <= a) continue
                out += InlineMarkup.StyleSpan(base + a, base + b, s.sig)
            }
        }
        if (!seen) return null
        // 与 `InlineSpans.ofLeaf` 同序（起点升序、外层在前），痕迹的先后才稳定。
        return out.sortedWith(compareBy({ it.start }, { -it.endExclusive }))
    }

    /**
     * Binds the layouter's per-chapter href for [unit] before ANY layout/shape work that may touch
     *  `<img>` blocks (see [BoxChapterLayouter.bindChapterContext]).
     *
     *  Why: [readChapter] (the epub-fallback path) was the only caller of `bindChapterContext`, so
     *  a persist-loaded chapter on a cold process left `chapterHref` empty. `intrinsicSizeOf`
     *  then skipped the binary-bounds probe (`chapterHref.isNotBlank()` guard) and the image fell
     *  back to the "no intrinsic info" 300px / 2:1 box, which changed the pagination table
     *  (修复见分支 fix/photo-relayout-height，实测 5页↔4页)。当时主题还把无约束独图拉满宽，
     *  回退后果被放大成「半高图盒」；该主题规则已于 P3a 退役（见 `traditional.css` 编者注），
     *  但探图仍必须发生 —— 否则连自然尺寸都拿不到。
     *
     *  层级：排版层·上 编排——把正在铺排的章（spine href）喂给 排版层·下 的分层引擎上下文，
     *  不改形状/量测语义、不动用户层主题。廉价幂等（字符串赋值），热路径无感。
     */
    private fun bindChapterFor(unit: ChapterUnit) {
        val href = book?.spine?.getOrNull(unit.chapterIndex)?.href ?: return
        (layouter as? BoxChapterLayouter)?.bindChapterContext(href)
    }

    /**
     * 本章 spine href：`<img src>` / 背景图 url 的解析基准。
     *
     * **必须显式传给排版器**（`prepare` / `prepareLight` 的 `href` 形参），不能只靠
     * [bindChapterFor] 绑定可变字段：后台预排（B1/B2、文本投影）随时会把字段改成别的章，
     * 而本章的塑形/取图可能发生在其后（磁盘表增量页、临时页、翻页补塑形）。
     * 真机症状：图片按他章 href 解析到不存在的文件 ⇒ 灰占位、分页按 2:1 兜底尺寸算错。
     */
    private fun chapterHrefOf(unit: ChapterUnit): String =
        book?.spine?.getOrNull(unit.chapterIndex)?.href.orEmpty()

    /** Persists a freshly computed chapter structure so the next cold open relinks instead of
     *  re-walking the whole tree (`computeStructure` costs seconds on large chapters). Called with
     *  the cssHash + the viewport the cascade ran at; media-affected chapters are stored tagged
     *  with that viewport and only reused when it matches (see `ChapterStructurePersist`). */
    private fun saveUnitStructure(unit: ChapterUnit, cssHash: Long, contentW: Int, contentH: Int) {
        if (bookId < 0) return
        // 有正文修订的章，内存里的树是重放后的副本：落盘会把修订烧进原树，下次开书再套一遍。
        if (unit.hasTextRevisions) {
            Logger.w(logTag, "structure save SKIP ch=${unit.chapterIndex} (has text revisions)")
            return
        }
        val tree = unit.markup ?: return
        persistUnitStructure(unit, tree, cssHash, contentW, contentH)
    }

    /** The actual write behind [saveUnitStructure]; [tree] is the **original** tree (never the
     *  revision-replayed copy). Also used when the structure was just computed ahead of the chapter's
     *  markup being bound (see `replayRevisionsOnFreshStructure`). */
    private fun persistUnitStructure(
        unit: ChapterUnit,
        tree: MarkupElement,
        cssHash: Long,
        contentW: Int,
        contentH: Int,
    ) {
        if (bookId < 0) return
        val store = structureStore() ?: return
        val bundle = unit.cssBundle ?: return
        if (ChapterStructureCodec.cssHashOf(bundle.cssTexts) != cssHash) return
        val viewportKey = ChapterStructurePersist.viewportKeyOf(contentW, contentH)
        val ok = runCatching {
            ImportStructures.persistChapter(
                store,
                "book_$bookId",
                unit.chapterIndex,
                tree,
                bundle,
                unit.structureCache,
                viewportKey = viewportKey,
            )
        }.onFailure {
            Logger.w(logTag, "structure save FAILED ch=${unit.chapterIndex}: ${it::class.simpleName}: ${it.message}")
        }.getOrDefault(false)
        if (!ok) Logger.w(logTag, "structure save SKIP ch=${unit.chapterIndex} (inconsistent)")
    }

    // ─────────────────────────────────────────────────────────────────
    // 当前页快照（"这一页排好之后长什么样"落盘）
    // ─────────────────────────────────────────────────────────────────
    //
    // 目标：**冷开书不再为已经排过的同一页重付一次塑形**。分页表只记住"页在哪"，页面长什么样
    // （每行画什么字/画在哪/什么字号颜色装饰/盒子背景/插图槽位）此前只活在进程内存里，
    // 每次开书随 `ChapterUnit` 一起被丢弃 ⇒ 同样 21 块、同样参数，每次都要重新塑形一遍。
    //
    // 只存当前页、每本一份、异步覆盖（[schedulePageSnapshot]）：一本书关掉之后排版不会再变
    // （参数/版心/引擎版本任一变，键就变，直接判 miss），所以"上次那页"永远是对的。
    // 真正失效的判据只有一处：`PageSnapshot.matches`。

    /**
     * 目标页快照命中则直接绑定，跳过 `prepareLight` + 塑形。返回 true = 已绑定。
     *
     * 与磁盘表同一套幂等语义：切片列表按分页表铺开（未塑形页 firstLine=-1），
     * 只把**目标页**那条换成快照里的真实行号/块区间——和一次正常增量排版绑出来的形状完全一致。
     */
    private fun restorePageSnapshot(
        unit: ChapterUnit,
        table: ChapterPaginationTable,
        pageIndex: Int,
        paramHash: Long,
        contentWidth: Int,
        contentHeight: Int,
    ): Boolean {
        if (bookId < 0) return false
        val store = pageSnapshotStore() ?: return false
        val t0 = platformNowMs()
        val snap = store.read(bookId) ?: return false
        val cssHash = chapterCssHash(unit) ?: return false
        if (!snap.matches(
                layoutVersion = PaginationCacheCodec.LAYOUT_VERSION,
                appVersion = diskCacheVersion,
                bookId = bookId,
                chapterIndex = unit.chapterIndex,
                pageIndex = pageIndex,
                paramHash = paramHash,
                contentWidth = contentWidth,
                contentHeight = contentHeight,
                cssHash = cssHash,
                contentRev = chapterContentRev(unit.chapterIndex),
                fontSig = fontPoolSignature ?: "",
            ) ||
            // 同一页首字：分页表是正典，快照必须锚在同一页上（换表/换页序即不认）。
            table.pages.getOrNull(pageIndex)?.charStart != snap.charStart
        ) {
            Logger.d(logTag, "PAGE-SNAP miss ch=${unit.chapterIndex} page=$pageIndex " +
                "(have ch=${snap.chapterIndex} page=${snap.pageIndex} params=${snap.paramHash == paramHash} " +
                "view=${snap.contentWidth}x${snap.contentHeight} css=${snap.cssHash == cssHash} " +
                "fonts=${snap.fontSig == (fontPoolSignature ?: "")} " +
                "lv=${snap.layoutVersion == PaginationCacheCodec.LAYOUT_VERSION})")
            return false
        }
        val layout = PersistedPageLayout(snap)
        val slices = ArrayList<PageSlice>(table.pages.size)
        table.pages.forEachIndexed { i, rec ->
            slices += if (i == pageIndex) {
                PageSlice(
                    charStart = snap.charStart,
                    charEnd = snap.charEnd,
                    firstLine = snap.firstLine,
                    lastLineExclusive = snap.lastLineExclusive,
                    kind = PageSlice.Kind.TEXT,
                    blockStart = snap.blockStart,
                    blockEndExclusive = snap.blockEndExclusive,
                )
            } else {
                PageSlice(
                    charStart = rec.charStart,
                    charEnd = rec.charEnd,
                    firstLine = -1,
                    lastLineExclusive = -1,
                    kind = PageSlice.Kind.TEXT,
                    blockStart = rec.blockStart,
                    blockEndExclusive = rec.blockEndExclusive,
                )
            }
        }
        unit.bind(layout, slices)
        unit.shapedPageFrom = pageIndex
        unit.shapedPageTo = (pageIndex + 1).coerceAtMost(table.pages.size)
        unit.pageCache[pageIndex] = ChapterUnit.PageProduct(layout, slices, paramHash)
        Logger.w(logTag, "PAGE-SNAP hit ch=${unit.chapterIndex} page=$pageIndex " +
            "lines=${snap.lines.size} t=${platformNowMs() - t0}ms")
        return true
    }

    /**
     * 从**当前绑定的绘制布局**抓一份快照（调用方须持有 [layoutMutex]：布局/切片都在锁内换）。
     *
     * 只抓"确实来自分页表的那一页"：临时表会话（`inProgress != null`）的页切点与磁盘表不同，
     * 存下来会在下次开书冒充"第 N 页"——宁可这一轮不存。
     */
    private fun capturePageSnapshot(
        unit: ChapterUnit,
        charStart: Int,
        contentWidth: Int,
        contentHeight: Int,
    ): PageSnapshot? {
        if (bookId < 0) return null
        if (unit.inProgress != null) return null
        val layout = (unit.tempRenderLayout ?: unit.layout) as? PagedLayout ?: return null
        val table = unit.paginationTable ?: return null
        val pageIndex = unit.pageSlices.indexOfFirst {
            it.firstLine >= 0 && it.lastLineExclusive > it.firstLine &&
                it.charStart <= charStart && charStart < it.charEnd
        }
        if (pageIndex < 0) return null
        val slice = unit.pageSlices[pageIndex]
        // 分页表是正典：页首字与表不符说明这一页不是按表塑出来的（临时页/漂移），不存。
        if (table.pages.getOrNull(pageIndex)?.charStart != slice.charStart) return null
        val cssHash = chapterCssHash(unit) ?: return null
        return buildPageSnapshot(
            layout = layout,
            slice = slice,
            pageIndex = pageIndex,
            bookId = bookId,
            chapterIndex = unit.chapterIndex,
            paramHash = table.paramHash,
            appVersion = diskCacheVersion,
            contentWidth = contentWidth,
            contentHeight = contentHeight,
            cssHash = cssHash,
            contentRev = chapterContentRev(unit.chapterIndex),
            fontSig = fontPoolSignature ?: "",
        )
    }

    /**
     * 请求把"包含 [charStart] 的那一页"存成当前页快照。**异步 + 防抖**，读者连翻只写最后一页。
     *
     * 调用点在"这一页真的落位了"之后（开书落位 / 翻页落位）。写盘在 [bgScope] 上，
     * 不占前台；失败只记 w（快照是加速手段，永远不该让开书失败）。
     */
    fun schedulePageSnapshot(chapter: Int, charStart: Int) {
        if (bookId < 0 || cacheRoot == null) return
        pageSnapshotJob?.cancel()
        pageSnapshotJob = bgScope.launch {
            delay(PAGE_SNAPSHOT_DEBOUNCE_MS)
            val unit = unitAt(chapter) ?: return@launch
            if (viewW <= 0 || viewH <= 0) return@launch
            // 修订没重放上（树还是原文）：这一页的字符偏移与行几何都是原文的，落快照等于把错页钉住。
            if (revisionSpaceMissing(chapter)) return@launch
            val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
            val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
            val snap = layoutMutex.withLock { capturePageSnapshot(unit, charStart, contentWidth, contentHeight) }
                ?: return@launch
            val t0 = platformNowMs()
            pageSnapshotStore()?.write(bookId, snap)
            Logger.w(logTag, "PAGE-SNAP write ch=$chapter page=${snap.pageIndex} " +
                "lines=${snap.lines.size} t=${platformNowMs() - t0}ms")
        }
    }

    /**
     * 整章文本投影（长按选区用）**移出开书关键路径**：先把目标页画出来，绑定完成后在后台算完回填。
     *
     * 投影本身要跑一遍整章级联（实测大章 2444 元素 × ≈1ms ≈ 5s，占当时开书 6s 的绝大部分），
     * 但目标页渲染根本不需要它——它只服务长按选区的整章切句。开书该等的是排版，不是它。
     *
     * 后台**自建**一个轻 prepare（结构已绑定，组装百毫秒级）再投影：临时表会话持有的那个
     * `LightPrepare` 带着自己的懒级联缓存、且被塑形线程共用，不能跨线程拿来算。
     * 回填前用 [ChapterUnit.layoutEpoch] 确认版式没变过。
     *
     * 延迟只给大章：小章整章投影实测 60~120ms，落位后立刻算，读者按住 500ms 触发长按时
     * 已经就绪（否则「刚从清单跳过来就选不了」会有一段空窗）。大章级联可达数秒，仍先让
     * 锚页/首批预填把 CPU 拿走。
     *
     * 「在算」标记按版式代号记：在途期间版式换过代（[ChapterUnit.invalidateLayout]）时这一笔
     * 注定被丢弃，**不能继续占位**，要让紧随其后的重排按新代号另起一笔，否则本章会永远没有
     * 整章文本，长按选区静默失效。
     */
    private fun scheduleChapterTextProjection(
        unit: ChapterUnit,
        profile: TypographicProfile,
        contentW: Int,
        contentH: Int,
    ) {
        if (unit.chapterTextCache != null) return
        val epoch = unit.layoutEpoch
        // 同一版式下已经在算就不重复排；版式换过代则必须另起一笔（旧结果注定被丢弃）。
        if (unit.textProjectionInFlight && unit.textProjectionEpoch == epoch) return
        // 结构还没绑（页快照命中路径）时用磁盘表的末页块号估章的大小；两者都没有就按大章处理：
        // 宁可晚 1.2s，也不和开书抢 CPU。
        val blocks = if (unit.structureCache.structureBound) unit.structureCache.leaves.size
        else unit.paginationTable?.pages?.lastOrNull()?.blockEndExclusive ?: 0
        val small = blocks in 1..SMALL_CHAPTER_BLOCKS
        unit.textProjectionInFlight = true
        unit.textProjectionEpoch = epoch
        bgScope.launch {
            try {
                // 先让锚页/首批预填把 CPU 拿走：这一笔是"读者接下来才可能用到"的工作。
                // 小章不必等：整章级联只要百毫秒内，等 1.2s 反而制造「刚跳过来选不了」的空窗。
                if (!small) kotlinx.coroutines.delay(1200)
                val markup = unit.markup ?: return@launch
                val bundle = unit.cssBundle
                val bc = layouter as? BoxChapterLayouter ?: return@launch
                val t0 = platformNowMs()
                val light = bc.prepareLight(
                    markup, bundle, profile, contentW, unit.structureCache, contentH, href = chapterHrefOf(unit),
                    notes = notesForLayout(unit.chapterIndex),
                    toRendered = { noteAnchorOf(unit.chapterIndex, it) },
                )
                val projection = light.chapterTextProjection()
                if (unit.layoutEpoch == epoch && unit.chapterTextCache == null) unit.putTextProjection(projection)
                Logger.d(logTag, "text projection bg ch=${unit.chapterIndex} t=${platformNowMs() - t0}ms chars=${projection.text.length}")
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                Logger.w(logTag, "text projection failed ch=${unit.chapterIndex}: ${t::class.simpleName}")
            } finally {
                // 只有"当前那一笔"才能清在算标记：版式换代后已经另起了一笔，别把它一起清掉。
                if (unit.textProjectionEpoch == epoch) unit.textProjectionInFlight = false
            }
        }
    }

    /** Ensures a chapter is laid out (lazy): on first need, parses the body (ensureMarkup) then
     * lays it out.
     * @param targetChar Optional character offset within the chapter that we want to land on. Used
     *   by the incremental (disk-cache hit) path to shape only the page containing this offset
     *   instead of shaping the entire chapter. */
    suspend fun ensureChapterLayout(
        index: Int,
        targetChar: Int = 0,
        headLift: Boolean = true,
        /** 锚在章末时是否倒包临时页；见 [relayoutTo]（审阅切换要求页首不动，传 false）。 */
        tailBackfill: Boolean = true,
        /** 审阅切换：大章强制先建临时锚页，跳过磁盘命中；见 [buildLayout]。 */
        forceTemp: Boolean = false,
    ): ChapterUnit? {
        val unit = unitAt(index) ?: return null
        bindChapterFor(unit)
        if (unit.markup == null) ensureMarkup(index)
        // 整形前先备字体：本章需求命中的导入面进池（锁外 IO），池变则旧版式作废重排，
        // 首绘即对，开屏后不再跳变。
        if (unit.markup != null) {
            val bc = layouter as? BoxChapterLayouter
            if (bc != null && onDemandFonts(fontDemandFor(unit, bc))) {
                unit.invalidateLayout()
            }
            // P2-b: 书内字体先行入池（整形前；池变即旧版式作废，同用户字库语义）。
            if (bc != null && onBookFonts(bookFontsFor(index))) {
                unit.invalidateLayout()
            }
        }
        layoutMutex.withLock {
            if (viewW <= 0 || viewH <= 0) return unit
            if (unit.markup != null) {
                // R6: never consume a table bound under different params (a viewport change
                // pre-R5 is the only path that can leave one behind). Live temp sessions own
                // their lifecycle via profileSnapshot and are never killed here.
                if (unit.inProgress == null) {
                    unit.invalidateForParam(currentParamHash())
                }
                if (unit.laidOut && unit.inProgress != null) {
                    // Anchor temp streaming active — the current temp page is rendered from its own
                    // whole-block layout; further shaping happens on flip via [findAdjacentPage].
                } else if (unit.laidOut && unit.paginationTable != null && unit.layout != null) {
                    // Already laid out via disk-hit incremental path. Re-shape if the new targetChar
                    // falls outside the range of pages currently shaped.
                    ensurePageRangeShaped(unit, targetChar)
                } else if (!unit.laidOut) {
                    buildLayout(unit, targetChar, headLift, tailBackfill, forceTemp)
                }
            }
        }
        // R3 (S7): disk-path landing warms neighbor blocks in the background (temp path owns
        // its own prefill; direction follows the last flip, defaulting forward).
        if (viewW > 0 && viewH > 0 && unit.inProgress == null) {
            val t = unit.paginationTable
            if (t != null && unit.laidOut) {
                scheduleWindowPrefill(unit, pageIndexForChar(t.pages, targetChar), flipDir)
            }
        }
        // 开书闸门开闩点：**一次前台落位排版完成** = 目标页已经成形、可以画了。此刻之前不许有整章
        // 重排（见字段注释），此刻之后按原则次序补派。放在邻页派发**之后**，第 2/3 档就一定排在
        // B1/B2 前面（总则：目标页 > 邻页 > 本章全量 > 其他章）。
        // 幂等：非开书路径进来时闸门已开，这里什么也不做。
        //
        // 注意：这里**不能**顺手驱逐远章 —— 调用方可能是跨章 sweep（pageAtFraction），
        // active 还是旧章，驱逐会把刚建好的目标章当场清掉（markup=null），调用方判空跳过，
        // 远扫全灭、只能落在窗口内。驱逐由落位成功后显式 evictFarChapters(keep=landed) 做。
        releaseOpenGate()
        // 目录页码：本章页表已在内存（磁盘命中 / 小章前台全排 / 正典切片已发布）时顺手补齐本章
        // 目录行的落页；算过就只剩几次字段检查（见 [refreshTocPagesForChapter]）。
        if (unit.markup != null) refreshTocPagesForChapter(index, currentParamHash())
        return unit
    }

    /** Checks whether the page containing [targetChar] (plus a small look-ahead) has been shaped
     *  in the current incremental layout. If not, re-runs [BoxChapterLayouter.incrementalLayoutForPage]
     *  starting from the closest page index. */
    private fun ensurePageRangeShaped(unit: ChapterUnit, targetChar: Int, structureRetried: Boolean = false) {
        bindChapterFor(unit)
        // R6: same guard for direct callers (cross-chapter stub reshape). A mismatch invalidates
        // first, so the `?: return` below trips on the nulled table instead of shaping from it.
        if (unit.inProgress == null) {
            unit.invalidateForParam(currentParamHash())
        }
        val table = unit.paginationTable ?: return
        val boxLayouter = layouter as? BoxChapterLayouter ?: return
        val slices = unit.pageSlices
        if (slices.isEmpty()) return

        val targetPage = pageIndexForChar(table.pages, targetChar)

        // Stable windowing: if the target page is already inside the currently-shaped window (and has a
        // valid line index), keep it EXACTLY as-is — do NOT re-window/re-derive. Incremental pagination
        // points must stay fixed while flipping within a window; only crossing the window edge re-windows.
        if (targetPage in unit.shapedPageFrom until unit.shapedPageTo) {
            val cur = unit.pageSlices.getOrNull(targetPage)
            if (cur != null && cur.firstLine >= 0 && cur.lastLineExclusive > cur.firstLine) return
        }

        // R17: page-product cache hit — bind with zero shaping/assembly. The product is
        // deterministic given table + params (same edge-snap argument as the seam canary below),
        // so binding it equals a fresh shape; the hash check rejects stale param cycles.
        val tEnter = platformNowMs()
        val cachedHit = unit.pageCache[targetPage]
        if (cachedHit != null && cachedHit.paramHash == table.paramHash) {
            unit.bind(cachedHit.layout, cachedHit.slices)
            unit.shapedPageFrom = targetPage
            unit.shapedPageTo = (targetPage + 1).coerceAtMost(table.pages.size)
            Logger.w(logTag, "ensurePageRangeShaped ${ctx(unit)} page=$targetPage pagecache-hit t=${platformNowMs() - tEnter}ms")
            return
        }

        // Capture the old window's edges (they get replaced below) for the seam canary.
        val oldFrom = unit.shapedPageFrom
        val oldTo = unit.shapedPageTo
        val oldLast = unit.pageSlices.getOrNull(oldTo - 1)
        val oldFirst = unit.pageSlices.getOrNull(oldFrom)

        // Need to (re)shape this page and a few look-ahead pages.
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val t0 = platformNowMs()
        val prepare = boxLayouter.prepareLight(
            unit.markup!!, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
            onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) }, href = chapterHrefOf(unit),
            notes = notesForLayout(unit.chapterIndex),
            toRendered = { noteAnchorOf(unit.chapterIndex, it) },
        )
        // 结构与分页表必须同源：正典分页表的块号按**写表时的叶序**记下，而结构缓存走另一道
        // 手工版本闸门（`ChapterStructureCodec.STRUCTURE_VERSION`）。闸门漏 bump 会留下叶数不同
        // 的旧结构（2026-12-06 真书：`<br>` 单独成段开始算叶后，旧结构 9 叶 vs 新表 13 块）：
        // 末页的 blockStart 越界 ⇒ 增量窗口一块都圈不到 ⇒ 切片停在 stub ⇒ 整页空白。
        // 不同源时丢掉过期结构重算一次（幂等），重试仍不一致才按表继续（表是正典）。
        if (prepare.totalBlocks != table.totalBlocks) {
            if (!structureRetried) {
                Logger.w(logTag, "ensurePageRangeShaped ${ctx(unit)} structure/table blocks " +
                    "${prepare.totalBlocks}/${table.totalBlocks} → 丢弃过期结构重算")
                unit.structureCache.lock.withLock { unit.structureCache.reset() }
                unit.pageCache.clear()
                ensurePageRangeShaped(unit, targetChar, structureRetried = true)
                return
            }
            Logger.w(logTag, "ensurePageRangeShaped ${ctx(unit)} structure/table blocks " +
                "${prepare.totalBlocks}/${table.totalBlocks} 重算后仍不一致")
        }
        // 整章文本投影转后台：翻页路径更不能为长按选区这一笔（大章 ~5s）让读者等。
        scheduleChapterTextProjection(unit, profile, contentWidth, contentHeight)
        val tPrep = platformNowMs()
        val pagesToShape = 1
        val newProduct = boxLayouter.incrementalLayoutForPage(
            prepare = prepare,
            profile = profile,
            contentW = contentWidth,
            contentH = contentHeight,
            table = table,
            targetPage = targetPage,
            pagesToShape = pagesToShape,
            cache = unitShapeCache(unit),
            prefillL2 = windowPrefillShapesFor(unit, table),
        )
        unit.bind(newProduct.layout, newProduct.slices)
        unit.shapedPageFrom = targetPage
        unit.shapedPageTo = (targetPage + pagesToShape).coerceAtMost(table.pages.size)
        // R17: store the assembled product + trim to the pointer neighborhood (bounded memory).
        unit.pageCache[targetPage] =
            ChapterUnit.PageProduct(newProduct.layout, newProduct.slices, table.paramHash)
        unit.pageCache.keys.toList().forEach { p ->
            val stale = unit.pageCache[p]?.paramHash != table.paramHash
            if (stale || p < targetPage - 2 || p > targetPage + 2) unit.pageCache.remove(p)
        }
        Logger.w(logTag, "ensurePageRangeShaped ${ctx(unit)} page=$targetPage t=${platformNowMs() - t0}ms prep=${tPrep - t0}ms shape=${platformNowMs() - tPrep}ms")

        // Step 2 seam canary: when the new window directly abuts the old one, the shared boundary must
        // agree exactly (a gap/overlap between windows is the "missing lines" symptom). Both sides are
        // pinned to the disk table by incrementalLayoutForPage's edge snap, so any nonzero seam here is
        // a regression in the shared-boundary rule, not drift to be tuned.
        val newLastIdx = (targetPage + pagesToShape).coerceAtMost(table.pages.size) - 1
        if (targetPage == oldTo && oldLast != null && oldLast.firstLine >= 0) {
            val newFirst = newProduct.slices.getOrNull(targetPage)
            if (newFirst != null && newFirst.firstLine >= 0) {
                val seam = newFirst.charStart - oldLast.charEnd
                if (seam != 0) Logger.w(logTag, "ensurePageRangeShaped SEAM-FWD ${ctx(unit)} " +
                    "p${oldTo - 1}.charEnd=${oldLast.charEnd} p$targetPage.charStart=${newFirst.charStart} seam=$seam")
            }
        }
        if (targetPage + pagesToShape == oldFrom && oldFirst != null && oldFirst.firstLine >= 0) {
            val newLast = newProduct.slices.getOrNull(newLastIdx)
            if (newLast != null && newLast.firstLine >= 0) {
                val seam = newLast.charEnd - oldFirst.charStart
                if (seam != 0) Logger.w(logTag, "ensurePageRangeShaped SEAM-BWD ${ctx(unit)} " +
                    "p$newLastIdx.charEnd=${newLast.charEnd} p$oldFrom.charStart=${oldFirst.charStart} seam=$seam")
            }
        }
    }

    private fun buildLayout(
        unit: ChapterUnit,
        targetChar: Int = 0,
        headLift: Boolean = true,
        /** 锚在章末时是否倒包临时页；见 [relayoutTo]。 */
        tailBackfill: Boolean = true,
        /**
         * 审阅切换专用：**大章必须先给临时锚页**，不许一上来吃磁盘表/正典表（见 [switchReviewMode]）。
         *
         * 普通跳转的优先级是「磁盘表已就绪 → 直接用磁盘表」；切审阅不是普通跳转：它换的是本章
         * 文字，两套分页页界本来就不一样，落在一张正典页上会让页首跳掉。先按锚点行起一张临时页，
         * 读者看到的页首就停在原处；随后后台照常排本章正典（B1）并落盘，章内翻页一直留在临时表，
         * 只有跳转/离开本章/回到章首页才切到磁盘表（S5 口径）。
         *
         * 短章仍走磁盘/整章：短章整章重排本来就快，且整章表就是它的正典，没有「页首乱跳」问题。
         */
        forceTemp: Boolean = false,
    ) {
        // ensureChapterLayout 已在锁外备好 markup；到这里为 null 即锁间隙状态矛盾，抛而不吞。
        val markup = checkNotNull(unit.markup) { "buildLayout without markup ch=${unit.chapterIndex}" }
        val t0 = platformNowMs()
        runCatching {
            val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
            val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
            val paramHash = LayoutParamKey.fromProfile(profile, contentWidth, contentHeight).hash()
            val boxLayouter = layouter as? BoxChapterLayouter

            // 审阅切换要先知道章的大小才能决定走哪条路（大章临时表 / 短章磁盘整章）：做一次轻准备
            // （只建盒树、不塑形），磁盘命中分支本来也要建它，这里顺带复用，不重复劳动。
            val probe = if (forceTemp && boxLayouter != null) {
                boxLayouter.prepareLight(
                    markup, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
                    onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) },
                    href = chapterHrefOf(unit),
                    notes = notesForLayout(unit.chapterIndex),
                    toRendered = { noteAnchorOf(unit.chapterIndex, it) },
                )
            } else null
            val forceTempLarge = probe != null && probe.totalBlocks > SMALL_CHAPTER_BLOCKS

            // 磁盘命中判据（总则 1：命中磁盘表 → 同步渲染目标页）：先读缓存文件，再退回**内存里已
            // 绑定的本章表**——同一 paramHash 的表与文件同源（同一产者），有它就等于命中：不必回读
            // 缓存，更不该退回临时表。覆盖两种文件读不到的情形：缓存写入失败、bookId<0 / 无 store
            //（那时内存表就是唯一副本）。write-only 的 prewarm/B2 路径也正靠它「直接晋级整表」。
            val cache = cacheStore()
            val contentRev = chapterContentRev(unit.chapterIndex)
            val cacheFile = if (cache != null && bookId >= 0) {
                cache.file("book_$bookId", unit.chapterIndex, paramHash, contentRev)
            } else null
            val cached = if (forceTempLarge) null else {
                (if (cache != null) cacheFile?.let { cache.read(it, contentRev) } else null)
                    ?: unit.paginationTable?.takeIf {
                        it.paramHash == paramHash && it.contentRev == contentRev
                    }
            }

            if (cached != null) {
                // PaginationMode.LINE_DISK: the disk CFI table holds the authoritative line-level page
                // boundaries; foreground only shapes the target page's block range, never re-paginates.
                unit.bindPaginationTable(cached)
                val startPage = pageIndexForChar(cached.pages, targetChar)
                if (boxLayouter != null) {
                    // 先试"上次那一页"的绘制模型：命中就一步到位（不建 prepare、不塑形）。
                    // 用 runCatching 兜住：快照是加速手段，它自己出任何岔子都不许把开书拖下水。
                    val snapHit = runCatching {
                        restorePageSnapshot(unit, cached, startPage, paramHash, contentWidth, contentHeight)
                    }.getOrElse {
                        Logger.w(logTag, "PAGE-SNAP restore FAIL ch=${unit.chapterIndex}: ${it::class.simpleName}")
                        false
                    }
                    if (snapHit) {
                        Logger.w(logTag, "layout ${ctx(unit)} PAGE-SNAPSHOT page=$startPage t=${platformNowMs() - t0}ms")
                        // 选区用的整章文本投影照旧转后台：快照只解决"画出来"，
                        // 长按选区的整章切句不在这条路上。
                        scheduleChapterTextProjection(unit, profile, contentWidth, contentHeight)
                        return@runCatching
                    }
                    // 预排过的**页产物**（跨章边缘页 / 本章邻页装配）→ 零塑形、零 cascade 直接绑定。
                    // 与 [ensurePageRangeShaped] 的 R17 `pagecache-hit` 同源，只是发生在"本章刚绑表、
                    // 还没绑版式"这一刻（跨章落位必走这里）。判据除参数哈希外还比页首字：同一个 hash
                    // 下换过表（内容版本变化）时，页首字对不上就不认（宁可重塑，不许错页）。
                    val prefilled = unit.pageCache[startPage]?.takeIf { p ->
                        p.paramHash == cached.paramHash &&
                            p.slices.getOrNull(startPage)?.charStart == cached.pages[startPage].charStart &&
                            p.slices.getOrNull(startPage)?.firstLine?.let { it >= 0 } == true
                    }
                    if (prefilled != null) {
                        unit.bind(prefilled.layout, prefilled.slices)
                        unit.shapedPageFrom = startPage
                        unit.shapedPageTo = (startPage + 1).coerceAtMost(cached.pages.size)
                        Logger.w(
                            logTag,
                            "layout ${ctx(unit)} PAGE-PREFILL-HIT page=$startPage t=${platformNowMs() - t0}ms",
                        )
                        scheduleChapterTextProjection(unit, profile, contentWidth, contentHeight)
                        return@runCatching
                    }
                    // Light prepare only (box tree, no shaping) — the table tells us which blocks to shape.
                    // 审阅切换（短章）已经量过章大小（probe），直接复用，不重复建盒树。
                    val prep = probe ?: boxLayouter.prepareLight(
                        markup, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
                        onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) }, href = chapterHrefOf(unit),
                        notes = notesForLayout(unit.chapterIndex),
                        toRendered = { noteAnchorOf(unit.chapterIndex, it) },
                    )
                    val sp = platformNowMs()
                    val product = boxLayouter.incrementalLayoutForPage(
                        prepare = prep,
                        profile = profile,
                        contentW = contentWidth,
                        contentH = contentHeight,
                        table = cached,
                        targetPage = startPage,
                        pagesToShape = 1,
                        cache = unitShapeCache(unit),
                        prefillL2 = windowPrefillShapesFor(unit, cached),
                    )
                    Logger.w(logTag, "DISK-HIT shape t=${platformNowMs() - sp}ms shapedPages=${product.slices.count { it.firstLine >= 0 }} blocks=[${product.slices[startPage].blockStart},${product.slices[startPage].blockEndExclusive}) target=$startPage")
                    unit.bind(product.layout, product.slices)
                    unit.shapedPageFrom = startPage
                    // R9: honest window — only 1 page is shaped here (pagesToShape=1 above).
                    unit.shapedPageTo = (startPage + 1).coerceAtMost(cached.pages.size)
                    Logger.w(logTag, "layout ${ctx(unit)} DISK-HIT+INCREMENTAL page=$startPage t=${platformNowMs() - t0}ms")
                    // 选区用的整章文本投影转后台（见 scheduleChapterTextProjection）：目标页已绑定，
                    // 开书不必再等这一笔整章级联。
                    scheduleChapterTextProjection(unit, profile, contentWidth, contentHeight)
                } else {
                    // Legacy layouter: still full layout.
                    val product = layouter.layout(markup, unit.cssBundle, profile, contentWidth, contentHeight)
                        ?: error("layout failed")
                    unit.bindFull(product.layout, product.slices)
                    Logger.w(logTag, "layout ${ctx(unit)} DISK-HIT+LEGACY pages=${cached.totalPages} t=${platformNowMs() - t0}ms")
                }
            } else {
                // Disk miss. Try the anchor-based incremental path first for large chapters, so the
                // reader sees the target page immediately instead of blocking on a full-chapter shape.
                if (boxLayouter != null) {
                    // PaginationMode.BLOCK_TEMP: decide large/small via a cheap light prepare (no
                    // shaping). A large chapter's foreground threads only the current page's blocks
                    // through the temp table — never a full-chapter line-level layout.
                    // 审阅切换已经量过章大小（probe），直接复用，不重复建盒树。
                    val light = probe ?: boxLayouter.prepareLight(
                        markup, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
                        onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) }, href = chapterHrefOf(unit),
                        notes = notesForLayout(unit.chapterIndex),
                        toRendered = { noteAnchorOf(unit.chapterIndex, it) },
                    )
                    // 选区用的整章文本投影转后台（见 scheduleChapterTextProjection）：此刻最要紧的是
                    // 锚页流，整章级联（大章 ~5s）不该挡在这里。临时表在途用的是 `light` 自己的懒缓存，
                    // 后台另建一个轻 prepare 算，互不共享。
                    scheduleChapterTextProjection(unit, profile, contentWidth, contentHeight)
                    if (light.totalBlocks > SMALL_CHAPTER_BLOCKS) {
                        // anchorChar stays at the user's actual position — startAnchorStream anchors the
                        // temp stream there. A head-proximity lift (anchor to block 0) is designed but
                        // deferred (P8/§1); the backward window derives from the anchor page's own
                        // block/line (P10 head-edge), so correctness never depends on it. The lift only
                        // affects how closely the leading temp pages match the eventual canonical table.
                        val anchorBlock = light.blockIndexForChar(targetChar).coerceIn(0, light.totalBlocks - 1)
                        startAnchorStream(unit, targetChar, light, boxLayouter, paramHash, contentWidth, contentHeight, headLift = headLift, tailBackfill = tailBackfill)
                        Logger.w(logTag, "layout ${ctx(unit)} LARGE-ANCHOR anchorBlock=" +
                            "$anchorBlock blocks=${light.totalBlocks} " +
                            "forceTemp=$forceTempLarge t=${platformNowMs() - t0}ms")
                        return
                    }
                }

                // PaginationMode.LINE_DISK: small chapters line-level full-layout in foreground, then persist
                // straight to the disk CFI table.
                // Full layout, then persist the pagination table (small chapter / legacy layouter).
                // 批注嵌入必须走同一条通道：`layouter.layout()` 是旧的一次性入口（内部按无批注 prepare），
                // 用它排出来的页界比正文投影少掉批注字，页表与屏幕就对不上（批注「没嵌入」即此）。
                val product = if (boxLayouter != null) {
                    boxLayouter.prepare(
                        markup, unit.cssBundle, profile, contentWidth, contentHeight,
                        genStrings = boundGenStrings(unit), href = chapterHrefOf(unit),
                        notes = notesForLayout(unit.chapterIndex),
                        toRendered = { noteAnchorOf(unit.chapterIndex, it) },
                        structureCache = unit.structureCache,
                    ).let { boxLayouter.fullLayout(it, profile, contentWidth, contentHeight) }
                } else {
                    layouter.layout(markup, unit.cssBundle, profile, contentWidth, contentHeight)
                } ?: error("layout failed")
                val layout = product.layout
                val slices = product.slices
                val zeroPage = layout.lineCount <= 0
                unit.bindFull(layout, slices)
                // 空章（纯封面页/全空白）不落表，但页数是已知的 0 —— 全书页码要靠它凑齐。
                // 排版后零行（含 CSS 隐藏的导航页）同样按 0 页计：Paginator 仍给一空页用于落位，
                // 但那张占位空页不占全书页码。
                if (zeroPage || slices.isEmpty()) noteZeroPageChapter(unit.chapterIndex, paramHash)

                // Persist pagination table (with block ranges backfilled by BoxChapterLayouter).
                // 修订没重放上（树还是原文）时不许落表：这份页界是按原文排的，见 revisionSpaceMissing。
                if (cache != null && cacheFile != null && !zeroPage && slices.isNotEmpty() && slices[0].blockStart >= 0 &&
                    !revisionSpaceMissing(unit.chapterIndex)
                ) {
                    val totalChars = slices.last().charEnd
                    val table = ChapterPaginationTable.fromSlices(
                        chapterIndex = unit.chapterIndex,
                        paramHash = paramHash,
                        slices = slices,
                        totalBlocks = slices.maxOf { it.blockEndExclusive },
                        totalChars = totalChars,
                        contentRev = contentRev,
                    )
                    runCatching { writePaginationTable(cache, table, cacheFile) }
                        .onFailure { Logger.e(logTag, "cache write FAIL ch=${unit.chapterIndex} ${it.message}") }
                    unit.bindPaginationTable(table)
                    Logger.w(logTag, "layout ${ctx(unit)} DISK-WRITE pages=${table.totalPages} totalChars=$totalChars")
                    // 全书页码：本章页数从「未知」变已知（可能凑齐全书），记进快照并推一拍。
                    notePageCountKnown(unit.chapterIndex, paramHash, table.totalPages)
                }

                val totalH = if (layout.lineCount > 0) layout.getLineBottom(layout.lineCount - 1) else 0
                Logger.w(logTag, "layout ${ctx(unit)} view=${viewW}x$viewH lines=${layout.lineCount} totalH=$totalH pages=${slices.size} " +
                    "t=${platformNowMs() - t0}ms")
                Logger.d(logTag, "layout ${ctx(unit)} lines=${layout.lineCount} pages=${slices.size} t=${platformNowMs() - t0}ms")
            }
        }.onFailure {
            Logger.e(logTag, "layout FAIL ch=${unit.chapterIndex} ${ctx(unit)} ${it.message}", it)
            Logger.e(logTag, "layout FAIL ch=${unit.chapterIndex} ${it.message}", it)
            // 失败不再伪装空章节（bindSafeEmpty 已删）：抛，让调用链按失败处理。
            // 翻页线程上即崩（开发期暴露）；重排路径各自 runCatching 记 e 后丢弃本轮。
            throw it
        }
        // 版式已就绪（小章**全章排完** / 磁盘命中目标窗）→ 立即让用户层补栅方向侧那一张。
        // 大章磁盘未命中已在 [startAnchorStream] 处 `return`（临时表路径自带逐页信号），不到这里。
        notifyPrefillReady(unit.chapterIndex)
    }

    /** Chapters at or below this many blocks are laid out fully (small chapters are fast enough and a
 *  cleaner pagination than block-cut). Larger chapters use anchor-based incremental streaming. */
private val SMALL_CHAPTER_BLOCKS = 120

/**
 * 「页界没变」快路径要重塑几页（[BookDocumentController.reflowAfterContentChange]）。
 *
 * 当前页本身是要重画的，多塑一页是为了让**当前页的页尾不再落在窗口边上**：增量塑形会把
 * 窗口末页的页尾钉到下一页表首（好让下一个窗口接上），只塑 1 页时当前页的页尾就被钉死、
 * 变成恒等式，什么都判不出来。塑 2 页 ⇒ 当前页页尾由本地重新分页算出，拿它与
 * 「旧页尾 + 本章字数差」比，就是「每段行数有没有变」的硬判据；它若变了，当前页页尾立刻对不上。
 * 2 页的代价比整章重排便宜一个数量级。
 */
private val FAST_REFLOW_VERIFY_PAGES = 2

/**
 * 整书 B2 派发前的静默窗口（ms，第三优先级）。
 *
 * 见 [BookDocumentController.requestWholeBookRelayout]：请求只登记，静默这么久才真派。
 * 取值只需大于「一次拖窗/连点调参的抖动间隔」，又不能让开书后的整书预热慢到读者察觉
 * （翻到下一章前通常还有几百 ms）——1.2 s 是两者的折中。
 */
private val B2_DISPATCH_QUIET_MS = 1_200L

/**
 * 整书 B2 一趟最多补派几轮缺章（见 [BookDocumentController.requestWholeBookRelayout]）。
 *
 * 缺章的唯一成因是「整章任务被前台抢占后没人再派」：正常一趟扫完不该有缺章，所以第 2 轮起
 * 只在异常路径上跑。3 轮足够覆盖「补派途中又被翻页砍掉」的连续抢占，又不至于在真正的 bug
 * （每轮都失败）上无限打转。
 */
private val B2_RETRY_ROUNDS = 3

/**
 * 每轮补派前的冷却（ms）。
 *
 * 整章任务被一次跳章/翻页整批清空时（真机一次 jump 清掉 526 章），立刻重派只会马上再被清一次，
 * 白烧 CPU 还和前台抢锁。等读者停手、池子真空这么久之后再补，才补得上。
 */
private val B2_RETRY_COOLDOWN_MS = 1_500L

/**
 * 页数**定点**补排（[BookDocumentController.repairMissingPageCounts]）的静默窗口（ms）。
 *
 * 切审阅视图 / 提交修订之后那一拍，前台会 `cancelLowerThan(PRIO_B2_CHAPTER)` 清掉低优先级在途
 * 任务（真机见过刚派出的整章任务立刻 CANCEL）。等这一拍过去再派，才补得上；取值只需大于落位
 * 动画的抖动（比整书 B2 的 1.2 s 短：缺的通常只有几章，读者等着页码从百分比变回数字）。
 */
private val PAGE_COUNT_REPAIR_QUIET_MS = 500L

/** 页数定点补排最多补几轮（理由同 [B2_RETRY_ROUNDS]：只兜「被前台抢占」这一种异常）。 */
private val PAGE_COUNT_REPAIR_ROUNDS = 3

/**
 * 页数补排放手后，池真空续跑最多连续几轮**毫无进展且没被前台抢占**。
 *
 * 为什么还要续跑：B2 被面板/视口手势打断时可能只扫到一半；关面板/结束手势若版式没变，
 * 不会再派整书，读者继续翻页时 `layoutEpoch` 也不变——没有这只真空看门狗，页码前缀就永远停在
 * 缺的第一章（真机：2105 章从 00:47 一直缺到 01:05）。只要每轮还在补齐章节就不计数；
 * 连续几轮一章都补不上（真排版失败）才停，等下一次自然派发。
 */
private val PAGE_COUNT_IDLE_RESUME_ATTEMPTS = 3

/**
 * 当前页快照的写盘防抖（ms）：落位后静置这么久才写，读者连翻只写最后那一页。
 *
 * 取值只需大于"一次翻页动画 + 落位"的间隔（真机 300–600ms），又不能大到"翻一页就切走应用
 * 还没写下去"。0 也可用（每次落位都写），但翻页连击时会做几十次几十 KB 的无用写。
 */
private val PAGE_SNAPSHOT_DEBOUNCE_MS = 700L

/**
 * 字体需求清单的落盘防抖（ms）。开一本书会逐章补齐条目，攒 1.2s 再写一次；
 * 清单是纯缓存，进程被杀丢几条只是下次多解析一次，不影响正确性。
 */
private val FONT_DEMAND_WRITE_DEBOUNCE_MS = 1200L

/**
 * Header-lift threshold. When a large chapter's anchor block lies within the first
 * [HEAD_START_BLOCK_LIMIT] blocks (~5 pages at ~20 blocks/page), the anchor is *lifted to the
 * chapter head* (anchorChar = 0) and the temp table is streamed from block 0. This is nearly as fast
 * as a mid-chapter line-cut (only the leading ~5 pages are shaped) and yields page breaks identical to
 * the eventual canonical/disk table, avoiding the divergence a line-cut anchor introduces. Beyond the
 * threshold the anchor keeps a mid-chapter line-cut so deep jumps never shape the whole chapter.
 */
internal val HEAD_START_BLOCK_LIMIT = 100

/** P10 (§6): temp-window depth ±N around the current page — default 1 ("prev + cur + next"). A flip
 *  slides the window: the newly exposed side is backfilled by background pre-shape at depth 1 (down
 *  from the old `FLIP_AHEAD_PAGES = 4`), `tempNav`'s on-demand shaping covers when pre-shape hasn't
 *  landed, and the far end is evicted so the session never outgrows ~3 pages (+ the anchor torn pair).
 *  Window depth symmetric ⇒ forward/backward flip latency risk symmetric. */
private val TEMP_WINDOW_DEPTH = 1

/** 章首前向正典链采样（[seedHeadRootedEdges]）的页数上限：真书单章页数在数十量级，取远大于其的护栏，
 *  只防畸形内容（块数极多而逐页不推进）把前台线程钉死。 */
private val TEMP_HEAD_ROOTED_MAX_PAGES = 4096


// ─────────────────────────────────────────────────────────────────
// Anchor-based incremental layout (large-chapter, disk-miss)
// ─────────────────────────────────────────────────────────────────

/**
 * Starts anchor-based streaming for a large chapter whose disk table is missing. Immediately shows a
 * line-anchored anchor page (starting at the line containing [anchorChar], so that character stays on
 * the page's first line); forward and backward pages are pre-shaped in the background (整改 E), and the
 * canonical (chapter-head) full layout is computed in the background and persisted to disk.
 *
 * @param anchorChar any char whose line becomes the pagination baseline.
 */
private fun startAnchorStream(
    unit: ChapterUnit,
    anchorChar: Int,
    prepare: LightPrepare,
    bc: BoxChapterLayouter,
    paramHash: Long,
    contentW: Int,
    contentH: Int,
    /** When false the anchor is ALWAYS respected as-is — the relayout path requires this so the
     *  reflow preserves the reader's current position. Only [openChapterLayout] sets it true so a
     *  near-head anchor is lifted to the chapter head (P8/R2). */
    headLift: Boolean = true,
    /** 锚在章末时是否倒包成满页。见 [relayoutTo]：审阅切换要求页首不动，传 false。 */
    tailBackfill: Boolean = true,
) {
    bindChapterFor(unit)
    val last = (prepare.totalBlocks - 1).coerceAtLeast(0)
    val anchor = prepare.blockIndexForChar(anchorChar.coerceAtLeast(0)).coerceIn(0, last)
    // P8 (R2) head lift: the temp table is anchored at a LINE-CUT mid-chapter page by default, which
    // diverges from the canonical (chapter-head) table wherever the reader is near the chapter head.
    // When the requested anchor lies within the chapter's first HEAD_START_BLOCK_LIMIT blocks (≈ the
    // first ~5 pages), re-anchor at the TRUE chapter head (block 0 / char 0) so the temp pagination and
    // the background canonical share the same source — save→relocate and head-area flips then cannot
    // diverge. Cost: a near-head reader may retreat up to HEAD_START_BLOCK_LIMIT blocks (logged).
    val headLift = headLift && anchor > 0 && anchor <= HEAD_START_BLOCK_LIMIT
    if (headLift) {
        Logger.w(logTag, "head lift ch=${unit.chapterIndex} anchorBlock=$anchor <= $HEAD_START_BLOCK_LIMIT → re-anchor at chapter head (retreat ≤ $HEAD_START_BLOCK_LIMIT blocks)")
    }
    val anchorBlock = if (headLift) 0 else anchor
    val anchorCharAt = if (headLift) 0 else anchorChar.coerceAtLeast(0)
    // P9 (R5): freeze the profile at session birth — the live `profile` is swapped by a typography
    // tune outside tempStateLock, so temp shaping must read THIS snapshot uniformly. Immutable data
    // class, so a reference IS the snapshot (no copy needed).
    val snapshot = profile
    val ip = InProgressPagination(unit.chapterIndex, paramHash, anchorBlock, contentW, contentH, snapshot, prepare,
        contentRev = chapterContentRev(unit.chapterIndex))
    // This anchor stream is a NEW layout-parameter cycle. The per-block shape cache is keyed only by
    // leaf index, so a reused map would serve stale shapes shaped under the previous 行距/字号 —
    // Line-height changes (行距) would then never reflow live (paragraph margins don't live in the
    // shape and therefore did update, which is exactly the reported bug). Drop it so every block is
    // re-shaped with the new profile; the caller (incrementalLayoutForPage) recreates it on demand.
    unit.blockShapeCache = null
    val cache = unitShapeCache(unit)
    ip.shapes = cache

    // 修复 R1（出生窗）：挂起出生信号，锚点页仍在锁外成形（同步段 350–550ms，纯 CPU 不可中断），
    // 成形完成后在 tempStateLock 内整体原子提交（bindInProgress + 填窗 + setCurrentTempPage）。
    // 期间到达的翻页在 findAdjacentPage await 出生信号后重读状态，绝不对半初始化窗口 nav/按需成形。
    val birth = CompletableDeferred<Unit>()
    unit.tempBirth = birth
    // P2: this anchor stream is a new layout-parameter cycle; its B1 carries the epoch so a canonical
    // coroutine queued behind newer rounds skips the whole segment instead of shaping stale params.
    val epoch = layoutEpoch
    try {
        // Build the line-anchored anchor page first (locals, still outside any lock — the flip thread
        // is blocked on the birth signal, so this window can no longer be raced into).
        // 尾锚直达倒包：锚落在末块时前向灌注定撞顶（至多覆盖末块余行），跳过前向试探，
        // 直接倒包——省一次整块塑形+组装（旧路径先前向后倒包，白做一次）。
        // 非末块锚仍先前向灌：撞顶不满才倒包；灌满则保留前向页（与正向尾余页同源）。
        // 失败一律可观测 + 回退前向锚（原行为），出生永不因此落空：
        //   - total<=0 畸形章（跨章已跳过无正文章，理论不可达）：记 w 跳过；
        //   - 倒包返回 null：记 w 回退；
        //   - 倒包抛异常（tempShape/rebuildLocalLines 遇畸形内容）：记 e 回退——
        //     不包的话异常穿透 birth 直达 buildLayout 的 catch（ERROR + 空白章），
        //     回退接不住真正的失败模式。
        val tailAnchored = tailBackfill && anchorBlock >= prepare.totalBlocks - 1
        val anchorFwd = if (!tailAnchored) {
            bc.shapeAnchorPageForward(prepare, snapshot, contentW, contentH, anchorCharAt, cache)
        } else null
        // 尾锚倒包：前向灌撞到章末（无后继块）时，锚点页改由 shapeTempPageBackward 从文末
        // 倒包一整页——与 -1/-2/-3… 链同函数、同页界制式（backward-packed island）。
        // 前向灌只在"灌满整页"这一种情况下与正向尾余页同源，而撞顶不满是常态（锚在文末
        // 最后一行时恒为 1 行）；无磁盘表时本就没有 canonical 可兼容，倒包恒为满屏，
        // 且后向链从此页起向后铺（shapeNextBackward 以 Fwd(0) 为头缘），全链统一。
        // shapeTempPageBackward 失败则回退前向锚（原行为）。
        // C2-P2b-3: `withLock` 非内联，块里不能裸 `return` —— 超期标记外置，语义不变。
        // 开发期 fail-fast：倒包按构造必成（与前向同函数、同批块，只是遍历方向反了；
        // 前向能塑的块倒包必能塑，没有倒包特有的失败理由）——一旦失败必是底层回归，
        // 必须抛出来，不许静默回退藏掉。total<=0、返回 null、抛异常三条路都不吞：
        // null 在此抛，异常自然上抛（buildLayout 记 ERROR）。
        val tailPage: TempPage? = if (tailBackfill && (tailAnchored || (anchorFwd != null && anchorFwd.nextBlock >= prepare.totalBlocks))) {
            bc.shapeTempPageBackward(prepare, snapshot, contentW, contentH, prepare.totalBlocks, -1, cache)
                ?.also { page -> Logger.w(logTag, "anchor TAIL-BACKWARD ch=${unit.chapterIndex} blocks=[${page.slice.blockStart},${page.slice.blockEndExclusive}) chars=[${page.slice.charStart},${page.slice.charEnd})") }
                ?: error("anchor TAIL-BACKWARD null ch=${unit.chapterIndex} totalBlocks=${prepare.totalBlocks} anchorChar=$anchorCharAt")
        } else null
        // 尾包成功不再碰前向；非尾锚未撞顶走前向页。anchorFwd 为 null 只可能与 tailPage
        // 并存（尾锚直达必走上一分支）——到这里为 null 即状态矛盾，直接抛，不补塑遮掩。
        val anchorPage: TempPage
        val shapedFwdTo: Int
        val fwdFromLine: Int
        if (tailPage != null) {
            anchorPage = tailPage
            shapedFwdTo = prepare.totalBlocks
            fwdFromLine = 0
        } else {
            val fwd = checkNotNull(anchorFwd) { "anchorFwd null without tailPage ch=${unit.chapterIndex}" }
            anchorPage = fwd.page
            shapedFwdTo = fwd.nextBlock
            fwdFromLine = fwd.nextLine
        }
        val anchorBlockStart = anchorPage.slice.blockStart
        val anchorLineChar = anchorPage.slice.charStart
        val superseded = tempStateLock.withLock {
            if (unit.tempBirth !== birth) true else {
                val anchorTemp = anchorPage.copy(resumeBlock = shapedFwdTo, resumeLine = fwdFromLine)
                ip.forwardPages.add(anchorTemp)
                recordChainEdge(ip, anchorTemp)
                ip.shapedForwardTo = shapedFwdTo
                ip.forwardFromLine = fwdFromLine
                ip.anchorLineCharStart = anchorLineChar
                // 出生即在章首（anchorBlock==0）：锚点页就是 shapeAnchorPageForward 灌满的完整首页，
                // "到达章首"在出生那一刻已经发生——首翻回翻直达 Boundary 时即跨章，不再 waste 一下
                // re-root 到同一页（此前缺这行，在首页回翻形同翻不动）。 mid-章出生的会话不受影响，
                // 真正的回翻到达仍走 resolveHeadArrival（现象2）。
                if (anchorBlock == 0) ip.headLanded = true
                unit.bindInProgress(ip)
                unit.markLaidOut()
                // Forward whole-block pages are NOT shaped here synchronously — shaping them on the caller
                // thread made adjusting 行距/字号 stall (every block re-shapes after the cache is dropped
                // above). The background prefill below replenishes the FLIP_AHEAD window; if the reader
                // flips before it lands, tempNav shapes that page on demand as a fallback, so no blank is
                // ever shown.
                ip.forwardPages.firstOrNull()?.let { setCurrentTempPage(unit, ip, it) }
                false
            }
        }
        if (superseded) return // superseded by a newer stream; its commit wins
    } finally {
        // Every path (commit / supersede / invalidate / shape failure) releases the waiters and drops
        // the marker; a newer stream's marker is left in place.
        if (unit.tempBirth === birth) unit.tempBirth = null
        birth.complete(Unit)
    }

    // Background pre-shape (P10/§6.2): the temp session is a bounded sliding window ±1 from the
    // CURRENT pointer — keep the immediate forward AND backward neighbor shaped so the first flips in
    // either direction are served instantly. Each flip re-dispatches the prefill for the new pointer.
    // 视口手势期间跳过：±1 预排按**当前**几何塑形，下一帧尺寸变了就是废活，还和锚页抢槽。
    if (!deferCanonicalForViewport) scheduleTempPrefill(unit, ip)

    // Background: full-canonical layout from the chapter head (LINE_DISK), then persist. The passed-in
    // [prepare] is the light (unshaped) one used by the foreground temp pages, so the canonical pass
    // re-runs the heavy `prepare` to get the full-chapter line geometry that `fullLayout` needs.
    // While the settings panel is open (deferCanonical) this is skipped — only the foreground temp page
    // is live — and [finalizeRelayoutAll] (panel close) re-runs it, so live slider tweaks never contend
    // with a full-chapter shape. Runs on the dedicated canonicalDispatcher (single thread) so it never
    // competes with the foreground flip thread.
    if (!canonicalDeferred) {
        // 原则 §3.4：档位由「目标页距章首 d」决定。birth 这一刻通常还判不出（锚点页的前驱页
        // 尚未成形）→ 第 6 档；等 fillBackward 塑出前驱页后由 maybeBoostB1ForHeadProximity 升档。
        // B1 没派（表已新鲜）则不重扫整书——否则每次落位都把收敛中的 B2 打散重来，
        // B2 永不 drain，前台翻页长期与满槽后台抢 CPU。
        val b1Launched = dispatchB1(unit, ip, epoch, bc, contentW, contentH, paramHash, tempHeadDistancePages(ip))
        // Relaunch the whole-book pass behind this B1 (skip-fresh repositions cheaply; temp-live and
        // fresh chapters no-op). Unconditional: same-key dedup + skip-fresh bound the cost.
        if (b1Launched) requestWholeBookRelayout(force = true)
        // 开书闸门：这里 dispatchB1 只记账不执行，于是 `b1Launched` 恒 false、B2 这一趟不会走到。
        // 闸门压住 B1 的语义就是"B1 及其后面的 B2 一起延到锚页出画面"，所以在此显式记账。
        if (openAnchorGate) openGateWantsB2 = true
    } else {
        Logger.w(logTag, "canonical deferred (panel open) ch=${unit.chapterIndex}")
    }
}

/** 本章权威整章表（B1）的派发。档位由 [headDistancePages] 经 [b1PriorityFor] 定（原则 §3.4），
 *  并把「档位 + d」打进落盘日志——否则设备上无法核对升档是否真的发生了。
 *
 *  P3 queue-not-kill (R3, contract #6): keyed ONE SLOT PER CHAPTER. A new dispatch cancels only
 *  ITS OWN chapter's previous B1 (same chapter re-shaped with newer params — genuinely stale);
 *  ANY OTHER chapter's in-flight B1 is left running and finishes its persist. Until today a
 *  cross-chapter flip cancelled the just-tuned chapter's canonical wholesale, so returning to it
 *  re-temp'd instead of hitting its fresh disk table. Now it lands a disk hit.
 *
 *  抢占范围按**实际档位**给（`cancelLowerThan(priority)`）——加急档只砍比它更低的活，
 *  不误伤同为第 2/3 档的邻页与 d=1 跨章兜底。 */
private fun dispatchB1(
    unit: ChapterUnit,
    ip: InProgressPagination,
    epoch: Long,
    bc: BoxChapterLayouter,
    contentW: Int,
    contentH: Int,
    paramHash: Long,
    headDistancePages: Int?,
): Boolean {
    bindChapterFor(unit)
    // 派发层 skip-fresh（与 b2ChapterTask 执行层 skip-fresh 分工，D6 同理）：
    // 表已新鲜时整趟 B1 是纯浪费——更糟的是它连带 cancelLowerThan 杀在途 B2 +
    // 外层 force 整书重扫，把一个已收敛的 B2 又打散。直接不派。
    if (unit.paginationTable?.paramHash == paramHash) {
        Logger.w(logTag, "b1 skip-fresh ch=${unit.chapterIndex} (table already fresh)")
        return false
    }
    // 开书闸门：锚页还没排完就不许整章全量占槽（总则 §第一优先级）。记账 + 返回 false，
    // 让调用方知道这一趟没派出去——`requestWholeBookRelayout` 的 B2 压在这个返回上。
    if (openAnchorGate) {
        openGateWantsB1 = true
        Logger.w(logTag, "b1 deferred by open gate ch=${unit.chapterIndex}")
        return false
    }
    val priority = b1PriorityFor(headDistancePages)
    Logger.w(
        logTag,
        "b1 dispatch ch=${unit.chapterIndex} prio=$priority headDist=${headDistancePages ?: "?"}"
    )
    scheduler.cancelLowerThan(priority)
    scheduler.submit(TaskScheduler.Task(
        key = "b1:${unit.chapterIndex}",
        priority = priority,
        block = b1@{
        if (epoch != layoutEpoch) {
            Logger.w(logTag, "canonical superseded (epoch $epoch != $layoutEpoch) ch=${unit.chapterIndex}")
            return@b1
        }
        // 执行层 skip-fresh（与 b2ChapterTask 同式）：派发后、开工前表已新鲜
        // （B2 先落盘）则整趟白做，直接让出槽位。
        if (unit.paginationTable?.paramHash == paramHash) {
            Logger.w(logTag, "b1 skip-fresh at execution ch=${unit.chapterIndex}")
            return@b1
        }
        // P7: capture the task coroutine's context so the between-blocks checkpoint can
        // observe this task's cancellation even inside the nested runCatching/inner lambdas.
        val ctx = currentCoroutineContext()
        runCatching {
            val heavy = unit.markup?.let {
                bc.prepare(
                    it, unit.cssBundle, profile, contentW, contentH,
                    genStrings = boundGenStrings(unit), href = chapterHrefOf(unit),
                    notes = notesForLayout(unit.chapterIndex),
                    toRendered = { o -> noteAnchorOf(unit.chapterIndex, o) },
                    structureCache = unit.structureCache,
                )
            }
            // P1: chunk workers deleted (P13) — background canonical shapes sequentially;
            // per-block P7 checkpoints keep abandonment at block granularity, and the
            // scheduler pool (not intra-task fan-out) owns all parallelism now.
            val prod = heavy?.let {
                bc.fullLayout(it, profile, contentW, contentH) { ctx.ensureActive() }
            }
            if (prod != null) finishCanonicalBackground(unit, ip, prod, paramHash)
        }.onFailure { e ->
            // P7: a between-blocks cancel throws CancellationException — that is a TIMELY ABANDON,
            // not a failure. Never report it as FAIL (the per-chapter slot was re-used by design).
            if (e !is CancellationException) Logger.e(logTag, "canonical layout FAIL ch=${unit.chapterIndex} ${e.message}")
        }
        },
    ))
    // 让位后**能回来**：第 6 档低于第 1 档，栅格/翻页一刀就把它砍掉，而 B2 章扫描显式跳过
    // 锚页章（"B1 owns the active chapter"）——没人补派，本章就永远攒不出磁盘表。
    armB1Resume(unit.chapterIndex, epoch, paramHash)
    return true
}

// ── 本章全量（B1）的续跑看门狗 ────────────────────────────────────────────────
//
// 为什么必须有（原则 `docs/线程调度原则.md` §3.6 的缺省实现）：
//   第 6 档「本章全量」低于第 1 档，`notifyFlip()` / `onForegroundRaster()` 的
//   `cancelLowerThan(0)` / `cancelForRaster(0)` 会把它整趟砍掉；而整书 B2 **显式跳过锚页章**
//   （"B1 owns the active chapter"），于是没有任何补派路径。结果：读者正在读的那一章永远
//   落不了盘 → 下次开书落到该章恒走临时表 → 大章要整章重排（GIMP ch4 实测 LARGE-ANCHOR 10.0s）。
//   正确性不依赖后台（第 1 档兜底），但**下次开书的耗时**依赖这张表。
//
// 修法照抄 `SystemFontScanner.armResume` 的既有先例（`docs/字体发现与开书调度方案.md` §3.3
// 「光可续跑不够，还得能回来」）：挂 `TaskScheduler.submitWhenIdle`——它不在队列里，抢占清不到；
// 队列真空时再看一眼：表已新鲜就收工，仍在队/在跑就接着等，被砍掉了就补派一次。

/** 每章一份「在途 B1」的代号：新的派发换新代号 ⇒ 旧看门狗下一轮自行退场，不会叠加成多份。 */
private val b1ResumeTokens = HashMap<Int, Long>()
private val b1ResumeLock = SyncLock()
private var b1ResumeSeq = 0L

/** 为刚派出去的本章 B1 布防一次续跑看门狗（同一章重复派发 = 换代号，旧的作废）。 */
private fun armB1Resume(chapterIndex: Int, epoch: Long, paramHash: Long) {
    val token = b1ResumeLock.withLock {
        b1ResumeSeq += 1
        b1ResumeTokens[chapterIndex] = b1ResumeSeq
        b1ResumeSeq
    }
    armB1ResumeLoop(chapterIndex, epoch, paramHash, token)
}

private fun b1ResumeAlive(chapterIndex: Int, token: Long): Boolean =
    b1ResumeLock.withLock { b1ResumeTokens[chapterIndex] == token }

/**
 * 看门狗本体。**只在队列真空时**动手（`submitWhenIdle`），故不会与前台翻页/栅格抢槽。
 *
 * 每一轮都重新读取表与在途键：这是「状态表即 done 登记」的直接消费，不另存一份视图
 * （原则 §4：派发守卫各自就地判据）。
 */
private fun armB1ResumeLoop(chapterIndex: Int, epoch: Long, paramHash: Long, token: Long) {
    scheduler.submitWhenIdle {
        withContext(Dispatchers.Default) {
            if (!b1ResumeAlive(chapterIndex, token)) return@withContext
            if (layoutEpoch != epoch) {
                Logger.w(logTag, "b1 resume skip ch=$chapterIndex reason=epoch $epoch->$layoutEpoch")
                return@withContext
            }
            if (canonicalDeferred) {
                Logger.w(logTag, "b1 resume skip ch=$chapterIndex reason=deferred")
                return@withContext
            }
            // 开书闸门仍关着 ⇒ 出闸时 [releaseOpenGate] 自己会派 B1 并重新布防，此处不得抢跑。
            if (openAnchorGate) {
                Logger.w(logTag, "b1 resume skip ch=$chapterIndex reason=open-gate")
                return@withContext
            }
            val unit = unitAt(chapterIndex) ?: return@withContext
            if (unit.paginationTable?.paramHash == paramHash) return@withContext // 已落盘：收工
            if (scheduler.pendingPriority("b1:$chapterIndex") != null) {
                // 还在队里/在跑：接着看。它一动队列就不再真空，本轮等待是免费的。
                armB1ResumeLoop(chapterIndex, epoch, paramHash, token)
                return@withContext
            }
            // 临时会话已结束（读者离章/重锚）：不再越俎代庖，章外整章属第 7 档 B2 的活。
            val ip = unit.inProgress
            if (ip == null) {
                Logger.w(logTag, "b1 resume skip ch=$chapterIndex reason=no-temp")
                return@withContext
            }
            val bc = layouter as? BoxChapterLayouter ?: return@withContext
            Logger.w(logTag, "b1 resume on idle ch=$chapterIndex (preempted before persist)")
            dispatchB1(unit, ip, epoch, bc, ip.contentW, ip.contentH, paramHash, tempHeadDistancePages(ip))
        }
    }
}

/** 原则 §3.4 的**再评估**钩子：临时表侧的前驱页塑出之后，才知道锚点页是不是第 2 页。
 *  若是，把本章全量按加急档重派一次（同键 `b1:<章>`，池按调用序让新的孪生胜出）。
 *
 *  重派会取消在途的第 6 档 B1 重来——这是有意的取舍：交接点就剩一次翻页，此时后台那趟
 *  大概率还没排完，等它排完等于交接时手上没有表。只在 d 判定为 1 时才派；d 为 0（已在
 *  交接点，同步承接）/ 2（更深）/ null（判不出）一律不动。 */
private fun maybeBoostB1ForHeadProximity(unit: ChapterUnit, ip: InProgressPagination) {
    if (canonicalDeferred) return
    val d = tempHeadDistancePages(ip) ?: return
    if (d != 1) return
    val bc = layouter as? BoxChapterLayouter ?: return
    Logger.w(logTag, "b1 BOOST ch=${unit.chapterIndex} headDist=1 → 加急档（交接点临近）")
    dispatchB1(unit, ip, layoutEpoch, bc, ip.contentW, ip.contentH, ip.paramHash, d)
}

/** The shared per-block shape cache for [unit]'s current layout-parameter cycle (lazily created). */
private fun unitShapeCache(unit: ChapterUnit) =
    unit.blockShapeCache ?: HashMap<Int, orilumn.reader.engine.laying.ParagraphShapeRef>().also { unit.blockShapeCache = it }

/** Shapes the next backward whole-block temp page (nearest-to-head-edge first). Shares its boundary
 *  rule with [tempNav]'s backward-branch so foreground flips and background prefill build the SAME
 *  sequence (each page's end = the previous page's blockStart; the first page ends at/near the window
 *  head-edge block — [InProgressPagination.forwardPages][0], which is the anchor block until the
 *  bounding window slides past it). */
private fun shapeNextBackward(ip: InProgressPagination, bc: BoxChapterLayouter): TempPage? {
    val prep = ip.prepare
    val isFirst = ip.backwardPages.isEmpty()
    val head = ip.forwardPages.firstOrNull()
    // The page this one must END exactly where it STARTS: the window head-edge for the first backward
    // page, else the deepest backward page shaped so far. Using its real start char (not just its block
    // boundary) keeps the two pages tiling when that page's first line begins mid-block.
    val prevBlockStart = if (isFirst) (head?.blockStart ?: ip.anchorBlockStart) else ip.backwardPages.last().blockStart
    val prevLineCharStart = if (isFirst) (head?.slice?.charStart ?: ip.anchorLineCharStart) else ip.backwardPages.last().slice.charStart
    val prevBlockCharStart = prep.globalCharStarts[prevBlockStart].toInt()
    val lineCut = if (prevLineCharStart > prevBlockCharStart) prevLineCharStart else -1
    val endExcl = if (lineCut >= 0) prevBlockStart + 1 else prevBlockStart
    return shapeBackwardPage(ip, bc, endExcl, lineCut)
}

/** 倒包一页的**唯一入口**（预填与前台翻页共用同一页界制式）：pin = 本页必须**恰好**收到的字符，
 *  由调用方按「相邻前向页页首」折算成 `(endExclusive, lineCut)`——页首块或页首字符所在块 +1，
 *  `lineCut` = 页首字符（块内行切时）或 -1（块边界收页）。
 *
 *  页首游标取 [resolveBackwardStartCursor]（前向链边缓存 → 章首前向正典链 → 几何倒包），三条路都过
 *  [BoxChapterLayouter.shapeTempPageBackward] 内的 pin 自校验，故**本页页尾恒等于 pin**（区块 tiling
 *  不变量：既不留空洞丢字，也不重叠重字）。临时表的页界与磁盘表**同源**：轻路径前向链逐页等于重路径
 *  整章全量分页，故从章首起的倒包页就是 canonical 页页——两份分页在章内不再允许不同，交接时无缝。
 *  端到端见 `docs/分页高度约束与断页规则-方案.md` §12.7/§12.10。
 *
 *  只在 [tempStateLock] 内调用（读 `ip.prevStart`）。`endExclusive <= 0` 返回
 *  null = 章首不适用（非塑形失败，调用方据此返回 0 而非中止预填循环）；塑形失败抛（fail-fast）。 */
private fun shapeBackwardPage(ip: InProgressPagination, bc: BoxChapterLayouter, endExclusive: Int, lineCut: Int): TempPage? {
    if (endExclusive <= 0) return null
    val prep = ip.prepare
    val pinChar = if (lineCut >= 0) lineCut
        else prep.globalCharStarts.getOrElse(endExclusive) { prep.totalChars.toLong() }.toInt()
    val cursor = resolveBackwardStartCursor(ip, bc, pinChar)
    return bc.shapeTempPageBackward(
        prep, ip.profileSnapshot, ip.contentW, ip.contentH, endExclusive, lineCut, ip.shapes, cursor,
    ) ?: error("shapeBackwardPage FAIL ch=${ip.chapterIndex} endExclusive=$endExclusive lineCut=$lineCut pin=$pinChar")
}

/** 倒包页首来源（按优先级），前两级都**只来自临时表自己**；第三级才是几何倒包 + pin 自校验。
 *
 *  1. **本会话前向链边缓存** [InProgressPagination.prevStart]：读者往前翻时**实际看到的**那一页。回翻
 *     必须逐字回到它——已见过的页界不得漂移。
 *  2. **章首（块 0）起的前向正典链** [seedHeadRootedEdges]：临时表的页界与磁盘表**同源**。轻路径前向
 *     链与重路径整章全量分页逐页同值（JVM 真书 ch2 复算：14/14 页 `[start,end)` 逐字相等），所以从块 0
 *     前向塑形得到的「页尾 → 页首」边就是 canonical 页界。几何倒包只能猜回原像多解之一——真书 ch2 的
 *     13 个内部页界里 3 个会被估早 72~98 字，而每个估早的页首又成为下一页的 pin ⇒ 漂移逐页累积（真机
 *     倒包链相对磁盘表整体偏早至 ~600 字）。章首链把这条漂移从构造上消掉。
 *  3. **几何倒包**（`shapeTempPageBackward` 的估计 + pin 自校验）：pin **不是**正典页界时（中章起锚的
 *     行切页首、畸形章）用。页界仍严格 tiling（页尾恒等于 pin），只是不保证等于磁盘表。
 *
 *  **不读 `ip.canonicalSlices` / 磁盘表**：那等于把「后台正典何时算完」变成翻页结果的输入（同一手势
 *  因时机不同给出不同页界）。第 2 级是**确定性**的轻路径前向链（与后台何时算完无关），不是另一份时序
 *  相关的分页。读 `ip.prevStart` / 采样水位全程在 [tempStateLock] 内（写也只在锁内，无发布问题）。 */
private fun resolveBackwardStartCursor(ip: InProgressPagination, bc: BoxChapterLayouter, pinChar: Int): Pair<Int, Int>? {
    ip.prevStart[pinChar]?.let { return it }
    return seedHeadRootedEdges(ip, bc, pinChar)
}

/** 章首（块 0）起的前向正典链采样（见 [resolveBackwardStartCursor] 第 2 级）。
 *
 *  从块 0、首行起逐页 [BoxChapterLayouter.shapeTempPageForward]，登记 `prevStart[页尾字符] = (页首块, 块内行)`，
 *  直到某页页尾 ≥ [upToChar]：命中 ⇒ 返回该页首游标（= `upToChar` 所在页的页首）；越过 ⇒ 返回 null
 *  （`upToChar` 不是正典页界，交几何倒包）。采样水位 [InProgressPagination.headRootedTo] 兼作负缓存，
 *  已越过而未登记 ⇒ 直接 null，不重复整章前向塑形。
 *
 *  **只登记前向页**（与 [prevStart] 纪律一致：倒包页的页首不回写）。顺带把整章各块塑形进共享缓存
 *  （[InProgressPagination.shapes]），故这次采样也让后续回翻页的塑形变便宜。
 *
 *  只在 [tempStateLock] 内调用。 */
private fun seedHeadRootedEdges(ip: InProgressPagination, bc: BoxChapterLayouter, upToChar: Int): Pair<Int, Int>? {
    if (upToChar <= 0) return null
    if (upToChar <= ip.headRootedTo) return null // 已采样越过且未登记：非正典页界
    val prep = ip.prepare
    var b = 0
    var line = 0
    var guard = 0
    while (guard++ < TEMP_HEAD_ROOTED_MAX_PAGES) {
        val fwd = bc.shapeTempPageForward(prep, ip.profileSnapshot, ip.contentW, ip.contentH, b, ip.shapes, line)
            ?: error("seedHeadRootedEdges FAIL ch=${ip.chapterIndex} blk=$b line=$line")
        val s = fwd.page.slice
        // putIfAbsent：读者**实际看到过**的边（第 1 级）优先，采样只补空缺——否则会把读者见过的页界
        // 改成正典的，回翻当场「内容变了」（正是本要修的症状）。
        if (s.charEnd > s.charStart) ip.prevStart.putIfAbsent(s.charEnd, s.blockStart to s.firstLine)
        if (s.charEnd >= upToChar) {
            // 命中页尾恰好 = 目标 ⇒ 该边就是目标页的页首游标；越过 ⇒ 目标不是正典页界。
            ip.headRootedTo = maxOf(ip.headRootedTo, s.charEnd)
            return if (s.charEnd == upToChar) ip.prevStart[upToChar] else null
        }
        ip.headRootedTo = maxOf(ip.headRootedTo, s.charEnd)
        // 「游标永不停滞」（同 shapeTempPageForward 内 guard）：不推进即停，防死循环。
        if (fwd.nextBlock < b || (fwd.nextBlock == b && fwd.nextLine <= line)) break
        b = fwd.nextBlock
        line = fwd.nextLine
    }
    Logger.w(
        logTag,
        "head-rooted chain incomplete ch=${ip.chapterIndex} upTo=$upToChar reached=${ip.headRootedTo} " +
            "blocks=${prep.totalBlocks} chars=${prep.totalChars}",
    )
    return null
}

/** 前向链边登记（见 [InProgressPagination.prevStart]）：`prevStart[本页页尾] = 本页页首游标 (块, 行)`。
 *  前向塑形的**每一个**页面都要登记（含锚点页与失配补塑页）——回翻时据此重建即为同一页。
 *  只在 [tempStateLock] 内调用。 */
private fun recordChainEdge(ip: InProgressPagination, page: TempPage) {
    val s = page.slice
    if (s.blockStart >= 0 && s.charEnd > s.charStart) ip.prevStart[s.charEnd] = s.blockStart to s.firstLine
}

/** The window head-edge page: [InProgressPagination.forwardPages][0] (the anchor page until far-end
 *  eviction slides the window past it). Backward steps derive their packing front from this page's own
 *  block/line, never from the true anchor, so eviction of the anchor region stays correct. */
private fun headEdgePage(ip: InProgressPagination): TempPage? = ip.forwardPages.firstOrNull()

/** One background prefill step (P10 §6.2): shape exactly one temp page to replenish the sliding
 *  window ±1 from the CURRENT pointer — the immediate neighbor first, the immediate OTHER neighbor
 *  second. [lastDir] is the reader's most recent flip direction, so the page the reader is heading to
 *  is shaped FIRST (a backward flip re-dispatches a backward-first prefill; at birth there is no prior
 *  flip and the default forward-first stands). Only the page that will actually sit next to the
 *  CURRENT page is shaped (a page two+ slots out is outside the window and would just be evicted
 *  again), and every append runs [enforceTempWindow] so the window stays within its ±[TEMP_WINDOW_DEPTH]
 *  bound even mid-prefill. Returns whether any shaping happened (the caller loops until false, yielding
 *  between steps). Runs under [tempStateLock] so it is thread-safe with foreground tempNav. */
private fun stepTempPrefill(unit: ChapterUnit, ip: InProgressPagination, lastDir: Int): Boolean = tempStateLock.withLock {
    // layouter 是构造期装配不变量；配错时整轮预填停——此前静默，症状只剩"偶发翻页慢"。抛。
    val bc = checkNotNull(layouter as? BoxChapterLayouter) { "stepTempPrefill without BoxChapterLayouter" }
    val prep = ip.prepare
    val f = ip.forwardPages
    val b = ip.backwardPages
    // Forward neighbor (depth 1): the page right AFTER the current one in reading order.
    val forwardMissing = if (ip.curIsForward) ip.curIndex + 1 >= f.size else ip.curIndex == 0 && f.isEmpty()
    // Backward neighbor (depth 1): the page right BEFORE the current one (toward the chapter head).
    val backwardMissing = if (!ip.curIsForward) ip.curIndex + 1 >= b.size else ip.curIndex == 0 && b.isEmpty()

    // Both sides are filled by the rule pair below: 0 = not applicable (already present / out of
    // range), 1 = a page was shaped. Shaping failure throws (fail-fast) instead of the old
    // code-2 abort — a poisoned prefill must not silently stall the watermark.
    fun fillForward(): Int {
        if (!forwardMissing || ip.shapedForwardTo >= prep.totalBlocks) return 0
        // 前向侧已空：无尾可续，水位必陈旧——禁从水位盲塑（必跳页）。B0→F 的重建归 tempNav RE-ROOT。
        if (f.isEmpty()) return 0
        val tail = f.last()
        // 连续页以当前（尾）页分页点为原点（增量分页原则）；水位只做边界判定，不再是塑形依据。
        // 推不出（尾页非法）即窗口腐败，不塑形；漂移记 w（canary：按理恒为零）。
        val origin = tempResumeAfter(ip, bc, tail.slice) ?: run {
            Logger.e(logTag, "prefill fwd-no-origin DROP ch=${unit.chapterIndex} tail=b${tail.blockStart}[${tail.slice.charStart},${tail.slice.charEnd})")
            return 0
        }
        if (origin.first != ip.shapedForwardTo || origin.second != ip.forwardFromLine) {
            Logger.w(logTag, "prefill origin-drift ch=${unit.chapterIndex} derived=(${origin.first},${origin.second}) waterline=(${ip.shapedForwardTo},${ip.forwardFromLine})")
        }
        // 塑形失败编码 2 中止整轮：后台水位停推，前台下次翻页按需塑——延迟归因在此记 e。
        // 开发期 fail-fast：记 e 后抛（后台 SupervisorJob 收容，不连累前台；栈留痕）。
        val fwd = bc.shapeTempPageForward(prep, ip.profileSnapshot, ip.contentW, ip.contentH, origin.first, ip.shapes, origin.second)
            ?: error("stepTempPrefill fillForward FAIL ch=${unit.chapterIndex} origin=(${origin.first},${origin.second})")
        // 「游标永不停滞」canary（按理恒为零；源头是 shapeTempPageForward 内的 placedLines guard）：
        // 塑形点没越过入参原点 ⇒ 该页一个字符都没推进。追进去只会让窗口塞满同页副本、水位永不推进，
        // 症状是前向翻页原地不动（曾经的真实事故：宽屏全屏下超高整宽插图）。丢弃并记 w。
        if (fwd.nextBlock < origin.first || (fwd.nextBlock == origin.first && fwd.nextLine <= origin.second)) {
            Logger.w(logTag, "prefill fwd-stall DROP ch=${unit.chapterIndex} origin=(${origin.first},${origin.second}) next=(${fwd.nextBlock},${fwd.nextLine}) shaped=b${fwd.page.blockStart}[${fwd.page.slice.charStart},${fwd.page.slice.charEnd})")
            return 0
        }
        // 失配即窗口/水位已分叉：追加即跳页。丢弃（不追加、不推水位，不变量 intact），记 e 待查。
        if (!tempPagesTile(tail.slice, fwd.page.slice)) {
            Logger.e(logTag, "prefill fwd-stale-window DROP ch=${unit.chapterIndex} tail=b${tail.blockStart}[${tail.slice.charStart},${tail.slice.charEnd}) shaped=b${fwd.page.blockStart}[${fwd.page.slice.charStart},${fwd.page.slice.charEnd})")
            return 0
        }
        val appended = fwd.page.copy(resumeBlock = fwd.nextBlock, resumeLine = fwd.nextLine)
        f.add(appended)
        recordChainEdge(ip, appended)
        ip.shapedForwardTo = fwd.nextBlock
        ip.forwardFromLine = fwd.nextLine
        enforceTempWindow(ip)
        return 1
    }
    fun fillBackward(): Int {
        if (!backwardMissing) return 0
        // null = 章首不适用（无塑可出），非塑形失败；塑形失败已在 shapeNextBackward 内抛。
        val p = shapeNextBackward(ip, bc) ?: return 0
        b.add(p)
        if (p.blockStart == 0) ip.headReached = true
        enforceTempWindow(ip)
        // 原则 §3.4：前驱页刚成形，才知道指针页是不是第 2 页（其前驱从 block 0 起）。
        // 是则把本章全量升到加急档——交接点就剩一次翻页。d 判不出/更深时本函数静默返回。
        //
        // 承重前提：本函数已在 [tempStateLock] 内，而 [maybeBoostB1ForHeadProximity] 会再取一次
        // 同一把锁。这依赖 SyncLock 在各平台 actual 上**可重入**（JVM/Android/Desktop 是
        // `synchronized`，JVM 监视器可重入）。iOS actual 尚未落地，若将来不可重入则必须把本调用
        // 移到锁外（stepTempPrefill 返回后在调用方循环里判）。所幸链路上不做阻塞动作
        //（dispatchB1 只 submit，不等待），即便锁不可重入也只是自锁而非死锁——但仍须显式修。
        maybeBoostB1ForHeadProximity(unit, ip)
        return 1
    }
    // Direction-prioritized: the reader's NEXT page (the one in the direction of the last flip) is
    // replenished first, so a rapid second flip in the same direction is served from an already-shaped
    // window page instead of the opposite side winning the background slot.
    val order = if (lastDir >= 0) arrayOf(::fillForward, ::fillBackward) else arrayOf(::fillBackward, ::fillForward)
    for (fill in order) {
        when (fill()) {
            1 -> return@withLock true
            2 -> return@withLock false
        }
    }
    return@withLock false
}

/** Starts the background temp-window prefill for the current pointer. Each flip re-dispatches it so
 *  the window slides (P10 §6.2) — [lastDir] is that flip's direction and steers the shape order
 *  (direction-prioritized, see [stepTempPrefill]) — but a re-dispatch for the SAME in-flight target
 *  (pointer unchanged, e.g. a locate re-sync) is deduped. Cancels any previous prefill before
 *  launching. Runs on [backgroundDispatcher] so it never blocks the foreground flip thread. */
private fun scheduleTempPrefill(unit: ChapterUnit, ip: InProgressPagination, lastDir: Int = 0) {
    bindChapterFor(unit)
    val cursor = (ip.sessionId shl 32) or
        ((if (ip.curIsForward) 1L else 0L) shl 20) or
        ((lastDir and 0x3).toLong() shl 16) or ip.curIndex.toLong()
    if (cursor == lastPrefillCursor && tempPrefillJob?.isActive == true) return
    lastPrefillCursor = cursor
    tempPrefillJob?.cancel()
    tempPrefillJob = bgScope.launch(backgroundDispatcher) {
        try {
            // 无步数截断：循环在窗口补满（stepTempPrefill 回 false）时自然结束；
            // 每步只塑一页且前后邻均有界（章尾/章首），无死循环空间。
            var guard = 0
            while (true) {
                val stepped = stepTempPrefill(unit, ip, lastDir)
                if (!stepped) break
                guard++
                // 刚塑出一页版式 ⇒ 该页的像素可以开始生产了（阶梯里补的栅格档）。
                // 抛信号让用户层按方向补一张；不在此直接栅格（引擎线程不能碰画布）。
                onPrefillReadyListener?.invoke(unit.chapterIndex)
                kotlinx.coroutines.delay(4)
            }
            // 报块水位深度，否则第 4 档在临时表侧的推进幅度设备上不可见。
            val (fwd, total) = tempStateLock.withLock { ip.shapedForwardTo to ip.prepare.totalBlocks }
            Logger.d(logTag, "temp prefill done ch=${unit.chapterIndex} steps=$guard shapedFwdTo=$fwd/$total")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // superseded by a newer prefill or a new anchor stream — expected
        } catch (e: Exception) {
            Logger.e(logTag, "temp prefill FAIL ch=${unit.chapterIndex} ${e.message}")
        }
    }
}

/** Reuses [unit]'s cached full-chapter (heavy) prepare when [paramHash] is unchanged; rebuilds and
 *  caches otherwise. Heavy prepare performs full-chapter line shaping, so it is only used on paths that
 *  legitimately need it — relayout ([prepareRelayout]) and background canonical — never on the
 *  large-chapter foreground (which uses the cheap [BoxChapterLayouter.prepareLight]). */
private fun prepareFor(
    unit: ChapterUnit,
    box: BoxChapterLayouter,
    markup: orilumn.reader.engine.html.MarkupElement,
    contentWidth: Int,
    contentHeight: Int,
    paramHash: Long,
): ChapterPrepareResult {
    unit.prepareResult?.let { if (unit.paramHash == paramHash) return it }
    return box.prepare(
        markup, unit.cssBundle, profile, contentWidth, contentHeight,
        genStrings = boundGenStrings(unit), href = chapterHrefOf(unit),
        notes = notesForLayout(unit.chapterIndex),
        toRendered = { o -> noteAnchorOf(unit.chapterIndex, o) },
        structureCache = unit.structureCache,
    ).also { unit.bindPrepare(it, paramHash) }
}

/** P3: already-bound generated-content strings for heavy-prepare reuse. Valid only while the CSS
 *  matches the bound content (same gate the light path uses); null → the heavy path computes. */
private fun boundGenStrings(unit: ChapterUnit): Map<orilumn.reader.engine.html.MarkupElement, Pair<String?, String?>>? {
    val texts = unit.cssBundle?.cssTexts ?: return null
    if (unit.structureCache.boundCssHash != ChapterStructureCodec.cssHashOf(texts)) return null
    return unit.structureCache.genStrings.takeIf { it.isNotEmpty() }
}

/** The current temp page the navigation pointer refers to. Null = 指针越界（窗口腐败）或
 *  会话无页——调用方把 null 当"判不出"处理，但越界本身记 e（见 tempHeadDistancePages）。 */
private fun currentTempPage(ip: InProgressPagination): TempPage? =
    if (ip.curIsForward) ip.forwardPages.getOrNull(ip.curIndex)
    else ip.backwardPages.getOrNull(ip.curIndex)

private fun tempPointerValid(ip: InProgressPagination): Boolean =
    if (ip.curIsForward) ip.curIndex in ip.forwardPages.indices
    else ip.curIndex in ip.backwardPages.indices

private fun setCurrentTempPage(unit: ChapterUnit, ip: InProgressPagination, page: TempPage) {
    ip.setCurrent(page.slice)
    if (unit.inProgress === ip) unit.setTempRenderLayout(page.layout, page.slice)
}

/** Syncs the navigation pointer to the (currently displayed) temp page. The torn anchor pair shares a
 *  blockStart — [backwardPages][0] and [forwardPages][0] both start at the head block — so a
 *  blockStart-only match would re-route a backward-page slice onto the head-edge page and make a
 *  forward flip SKIP the head page. Disambiguate by (blockStart, charStart): every temp page owns a
 *  unique charStart. Falls back to blockStart only for a slice with no char match (stale/foreign). */
private fun locateTempPosition(ip: InProgressPagination, slice: PageSlice) {
    val bs = slice.blockStart
    if (bs >= 0) {
        val fi = ip.forwardPages.indexOfFirst { it.blockStart == bs && it.slice.charStart == slice.charStart }
        if (fi >= 0) { ip.curIsForward = true; ip.curIndex = fi; return }
        val bi = ip.backwardPages.indexOfFirst { it.blockStart == bs && it.slice.charStart == slice.charStart }
        if (bi >= 0) { ip.curIsForward = false; ip.curIndex = bi; return }
        val f2 = ip.forwardPages.indexOfFirst { it.blockStart == bs }
        if (f2 >= 0) { ip.curIsForward = true; ip.curIndex = f2; return }
        val b2 = ip.backwardPages.indexOfFirst { it.blockStart == bs }
        if (b2 >= 0) { ip.curIsForward = false; ip.curIndex = b2; return }
    }
}

/** 相接判据（排版层-上/增量分页）：两源页首尾相接即连续，块边界分隔符容忍 ±3 字（纯判据，不存状态）。 */
private fun tempPagesTile(prev: PageSlice, next: PageSlice): Boolean {
    if (prev.charStart == next.charStart && prev.charEnd == next.charEnd) return true
    val fwd = next.charStart - prev.charEnd
    val bwd = prev.charStart - next.charEnd
    return fwd in -3..3 || bwd in -3..3
}

/** 源页后继原点（排版层-上/增量分页）：返回 Triple(块, 行, dev)，dev = 后继首字 − 源页末字。
 *  行内取"首个起始不早于末字符的行"（行首/分隔符结尾的源页精确命中，dev≈0）；
 *  落到行中（陈旧源页）则取该行行首，dev 为负=重叠。下一块/空块/非法一律 fail-open 返回 null。
 *  纯判据，不存状态。 */
private fun tempResumeAfter(ip: InProgressPagination, bc: BoxChapterLayouter, src: PageSlice): Triple<Int, Int, Int>? {
    val prep = ip.prepare
    val total = prep.totalBlocks
    if (total <= 0 || src.blockEndExclusive <= 0) return null
    val gcs = prep.globalCharStarts
    if (gcs.size < total) return null
    val bl = (src.blockEndExclusive - 1).coerceIn(0, total - 1)
    val base = gcs[bl].toInt()
    val rel = src.charEnd - base
    if (rel < 0) return null
    val nextStart = if (bl + 1 < total) gcs[bl + 1].toInt() else prep.totalChars
    if (src.charEnd >= nextStart) {
        // 源页止于块末或块外：后继从下一块首行起（dev≤0 为源页越界的重叠量）。
        if (bl + 1 >= total) return null
        return Triple(bl + 1, 0, nextStart - src.charEnd)
    }
    val shape = try { bc.tempShape(ip.shapes, prep, bl, ip.profileSnapshot) } catch (_: Exception) { return null }
    if (shape.lineCount <= 0) return Triple(bl + 1, 0, nextStart - src.charEnd)
    val l0 = try { shape.lineStart(0) } catch (_: Exception) { return null }
    var gapK = -1
    var lapK = -1
    var i = 0
    while (i < shape.lineCount) {
        val ls = try { shape.lineStart(i) } catch (_: Exception) { return null } - l0
        if (ls >= rel && gapK < 0) gapK = i
        if (ls <= rel) lapK = i
        i++
    }
    // 精确（行首/分隔符结尾）优先取 gap 侧；行中（陈旧）取重叠侧，由调用方按 dev 裁决。
    if (gapK >= 0) {
        val ls = try { shape.lineStart(gapK) } catch (_: Exception) { return null } - l0
        if (ls - rel <= 3) return Triple(bl, gapK, (base + ls) - src.charEnd)
    }
    if (lapK >= 0) {
        val ls = try { shape.lineStart(lapK) } catch (_: Exception) { return null } - l0
        return Triple(bl, lapK, (base + ls) - src.charEnd)
    }
    return null
}

/** 前向失配修复（排版层-上/增量分页；S7 连续 miss 按需补塑，不废会话）：
 *  以源页末端为原点当场补塑真正的下一页，替换错位落页，并把窗口收敛到"源页→补塑页"链上
 *  （截掉错位页；水位=补塑页后继）。失败返回 null（调用方保留原落页 + 记 e）。全程持 tempStateLock。 */
private fun repairTempForwardGap(
    unit: ChapterUnit, ip: InProgressPagination, bc: BoxChapterLayouter, src: PageSlice, bad: PageSlice,
): Pair<Int, PageSlice>? {
    val prep = ip.prepare
    val resume = tempResumeAfter(ip, bc, src) ?: run {
        Logger.e(logTag, "tempNav fwd-repair-abort ch=${unit.chapterIndex} no-resume src=char[${src.charStart},${src.charEnd})")
        return null
    }
    // dev = 后继首字 − 源页末字：±3 内静默精确修复；[-100,3) 为行级近似（w 可见）；
    // 超出即两代分页口径分叉过大，不强行续接。
    if (resume.third < -100 || resume.third > 3) {
        Logger.e(logTag, "tempNav fwd-repair-abort ch=${unit.chapterIndex} dev-out-of-range src=char[${src.charStart},${src.charEnd}) resume=${resume.first},${resume.second} dev=${resume.third}")
        return null
    }
    val fwd = try {
        bc.shapeTempPageForward(prep, ip.profileSnapshot, ip.contentW, ip.contentH, resume.first, ip.shapes, resume.second)
    } catch (e: Exception) {
        Logger.e(logTag, "tempNav fwd-repair-abort ch=${unit.chapterIndex} shape-throw ${e.message}")
        return null
    } ?: run {
        Logger.e(logTag, "tempNav fwd-repair-abort ch=${unit.chapterIndex} shape-null resume=$resume")
        return null
    }
    val page = fwd.page.copy(resumeBlock = fwd.nextBlock, resumeLine = fwd.nextLine)
    // 塑形必须复现推导原点（分隔符容忍 ±3），否则是塑形非确定性回归，不装窗。
    val actual = page.slice.charStart - src.charEnd
    if (actual < resume.third - 3 || actual > resume.third + 3) {
        Logger.e(logTag, "tempNav fwd-repair-abort ch=${unit.chapterIndex} nondeterministic src=char[${src.charStart},${src.charEnd}) fixed=char[${page.slice.charStart},${page.slice.charEnd}) dev=${resume.third}")
        return null
    }
    val f = ip.forwardPages
    val b = ip.backwardPages
    val fi = f.indexOfFirst { it.slice.charStart == src.charStart && it.blockStart == src.blockStart }
    if (fi >= 0) {
        // 源页在前向侧：其后全是错位页，截掉，补塑页接上。
        while (f.size > fi + 1) f.removeAt(f.size - 1)
        f.add(page)
        ip.curIsForward = true
        ip.curIndex = f.size - 1
    } else {
        val bi = b.indexOfFirst { it.slice.charStart == src.charStart && it.blockStart == src.blockStart }
        if (bi >= 0) {
            // 源页在后向侧：其后（b[0..bi) + 全前向）皆错位，截掉，补塑页重建前向。
            repeat(bi) { b.removeAt(0) }
            f.clear()
            f.add(page)
            ip.curIsForward = true
            ip.curIndex = 0
        } else {
            // 源页已不在窗口（被裁）：窗口与显示分叉，前后皆不可信，重建（后向按需重塑）。
            b.clear()
            f.clear()
            f.add(page)
            ip.curIsForward = true
            ip.curIndex = 0
        }
    }
    ip.shapedForwardTo = fwd.nextBlock
    ip.forwardFromLine = fwd.nextLine
    recordChainEdge(ip, page)
    enforceTempWindow(ip)
    setCurrentTempPage(unit, ip, page)
    Logger.w(logTag, "tempNav fwd-repair ch=${unit.chapterIndex} src=char[${src.charStart},${src.charEnd}) bad=char[${bad.charStart},${bad.charEnd}) fixed=char[${page.slice.charStart},${page.slice.charEnd}) dev=${resume.third}")
    return unit.chapterIndex to page.slice
}

/** One unit of the temp window in reading order (headward → tailward). The anchor block's torn pair —
 *  `backwardPages[0]` + `forwardPages[0]`, the two pages sharing the anchor line-cut — is ONE unit so
 *  it is always kept or dropped together (§6.1). */
private sealed class WinUnit {
    data class Fwd(val idx: Int) : WinUnit()
    data class Bwd(val idx: Int) : WinUnit()
    object Pair : WinUnit()
}

/** P10 (§6.2): shrink the temp window back to ±[TEMP_WINDOW_DEPTH] around the current pointer. Only
 *  the FAR end (in reading order) is ever removed — the keep-set is a contiguous interval around the
 *  current page, so no middle page is ever hopped; the page under the pointer is never evicted; and
 *  the torn pair is atomic. After the rebuild the pointer is recovered by object identity. Runs under
 *  [tempStateLock]. */
private fun enforceTempWindow(ip: InProgressPagination) {
    val depth = TEMP_WINDOW_DEPTH
    val prep = ip.prepare
    val f = ip.forwardPages
    val b = ip.backwardPages
    if (f.isEmpty() && b.isEmpty()) return
    // A page whose first line is a line-cut of its first block shares that block with its backward
    // neighbor — they are the torn pair and must stay together.
    val head = f.firstOrNull()
    val torn = head != null && head.slice.charStart > prep.globalCharStarts[head.blockStart].toInt()
    val pair = torn && b.isNotEmpty()

    // Reading-order units, headward → tailward (the torn pair sits between backward[0] and forward[0]).
    val units = ArrayList<WinUnit>()
    for (k in b.size - 1 downTo 0) if (!pair || k != 0) units.add(WinUnit.Bwd(k))
    if (pair) units.add(WinUnit.Pair)
    for (k in 0 until f.size) if (!pair || k != 0) units.add(WinUnit.Fwd(k))
    if (units.isEmpty()) return

    val curUnit: WinUnit? =
        if (ip.curIsForward) (if (pair && ip.curIndex == 0) WinUnit.Pair else WinUnit.Fwd(ip.curIndex))
        else (if (pair && ip.curIndex == 0) WinUnit.Pair else WinUnit.Bwd(ip.curIndex))
    val curPos = units.indexOf(curUnit)
    if (curPos < 0) return

    val lo = (curPos - depth).coerceAtLeast(0)
    val hi = (curPos + depth).coerceAtMost(units.size - 1)
    val curPage = currentTempPage(ip) ?: return

    val keepF = ArrayList<Int>()
    val keepB = ArrayList<Int>()
    for (u in units.subList(lo, hi + 1)) when (u) {
        is WinUnit.Fwd -> keepF.add(u.idx)
        is WinUnit.Bwd -> keepB.add(u.idx)
        WinUnit.Pair -> { keepF.add(0); keepB.add(0) }
    }
    keepF.sort()
    keepB.sort() // ascending → nearest-to-head-edge first, the backward list's invariant
    if (keepF.size == f.size && keepB.size == b.size) return // window already within budget
    val newF = ArrayList<TempPage>(keepF.size)
    for (k in keepF) newF.add(f[k])
    val newB = ArrayList<TempPage>(keepB.size)
    for (k in keepB) newB.add(b[k])
    f.clear(); f.addAll(newF)
    b.clear(); b.addAll(newB)
    // 水位-窗口不变量（排版层-上/增量分页）：水位恒为前向尾的后继原点。尾裁剪若不断水位，
    // 下一次前向塑形（按需/prefill）必从陈旧水位起塑 → 整页跳过。倒回新尾；前向侧清空则
    // 水位失效（-1），前向重建只许走 RE-ROOT（fillForward 空窗守卫；按需侧见下）。
    val newTail = f.lastOrNull()
    if (newTail != null) {
        if (newTail.resumeBlock >= 0) {
            ip.shapedForwardTo = newTail.resumeBlock
            ip.forwardFromLine = newTail.resumeLine
        } else {
            Logger.e(logTag, "tempWindow rewind-unknown ch=${ip.chapterIndex} tail=b${newTail.blockStart} — 水位保持旧值")
        }
    } else {
        ip.shapedForwardTo = -1
        ip.forwardFromLine = 0
    }
    val fi = newF.indexOfFirst { it === curPage }
    val bi = newB.indexOfFirst { it === curPage }
    if (fi >= 0) { ip.curIsForward = true; ip.curIndex = fi }
    else if (bi >= 0) { ip.curIsForward = false; ip.curIndex = bi }
}

/** P8 probe/test accessor: the head-lift threshold ([HEAD_START_BLOCK_LIMIT]). Follows the
 *  [tempWindowSnapshot] precedent — android unit tests can't resolve main-source-set top-level internal
 *  declarations, only controller members. */
/** C2-P2b-4: public probe hook (was `internal`; `:app` probe tests live across the module seam). */
fun headStartBlockLimit(): Int = HEAD_START_BLOCK_LIMIT

/** Diagnostic snapshot of a chapter's temp window (P10 T7 probe + flip debugging): the kept page
 *  counts and block ranges, plus whether the head edge is torn. Reads under [tempStateLock]. Null when
 *  the chapter has no active temp session. */
fun tempWindowSnapshot(chapter: Int): TempWindowSnapshot? {
    val ip = unitAt(chapter)?.inProgress ?: return null
    return tempStateLock.withLock {
        val head = ip.forwardPages.firstOrNull()
        val torn = head != null && head.slice.charStart > ip.prepare.globalCharStarts[head.blockStart].toInt()
        TempWindowSnapshot(
            forwardPages = ip.forwardPages.size,
            backwardPages = ip.backwardPages.size,
            forwardBlocks = ip.forwardPages.map { it.blockStart to it.blockEndExclusive },
            backwardBlocks = ip.backwardPages.map { it.blockStart to it.blockEndExclusive },
            curIsForward = ip.curIsForward,
            curIndex = ip.curIndex,
            headEdgeTorn = torn,
        )
    }
}

/** A chapter's temp-window state, read atomically for probes/diagnostics. */
data class TempWindowSnapshot(
    val forwardPages: Int,
    val backwardPages: Int,
    val forwardBlocks: List<Pair<Int, Int>>,
    val backwardBlocks: List<Pair<Int, Int>>,
    val curIsForward: Boolean,
    val curIndex: Int,
    val headEdgeTorn: Boolean,
)

/** One step of temp navigation. Returns null at a chapter boundary (caller falls through to
 *  cross-chapter navigation). */
/** R2: last tempNav null-branch reason (diagnostic only; flip thread writes, flip thread reads). */
private var lastTempNavNull: String? = null

/** P1d: the single flip hook. Preempts all pool work below flip priority (page prefill
 *  tasks included — same-key resubmits reposition on the next landing); resubmits reposition
 *  via skip-fresh.
 *  P2.6: R18's `lastFlipMs` stamp is GONE — preemption never polls a clock (cancel-on-flip is
 *  unconditional, resume by resubmit), so the timestamp had no reader. R18 doctrine: cancel
 *  promptly, don't wait out bursts. */
private fun notifyFlip() {
    scheduler.cancelLowerThan(TaskScheduler.PRIO_FLIP)
}

/**
 * **栅格（第 1 档「渲染」半边）的抢占钩子** —— 与 [notifyFlip] 同一动作、不同触发源。
 *
 * 总则第 1 条把目标页定为「立即同步排版**渲染**」，即渲染与排版同属第 1 档；
 * `线程调度原则.md` §5 规定第 1 档入口统杀其下全部后台活（唯一钩子 = `notifyFlip`）。
 * 此前只有翻页/导航接了钩子，**栅格这半边漏接**：页位图未命中、真正栅格化时，
 * 第 7 档整章全量（b2，纯章距投机、紧急度最低）能全程压在绘制线程上。
 *
 * 实测（2 核 Linux 桌面，同一份代码、同一页）：
 * - 漏接（b2 与栅格并发）：单页栅格 3874 / 1626 / 671 ms；
 * - 隔离基准（无并发后台）：30–160 ms。
 *
 * 平板核多、槽位只占 2/8，同一缺陷不显形，但**两端同源**，故钩子进共享排版层。
 * 幂等可重入：被抢占的后台活按状态表/代际门自行重启（§3.6：低优可被无限推迟，不加 aging）。
 *
 * **但必须放行当前章的 ±1 页预排**（[TaskScheduler.cancelForRaster]，不是裸 [notifyFlip]）：
 * ±1 装配正是方向侧预栅格（`Preraster.kt`）的版式源，也是下一次翻页落位能命中
 * `pageCache` 快路径（`ensurePageRangeShaped` pagecache-hit）的前提。裸砍等于「反手掐掉
 * 自己下一步要用的 ±1」——真机（vivo PA2353）实测：连读翻页时每次落位都走同步重排
 * `shape=115–176ms`、`target-ready 137–308ms`，预栅格一次都不触发，形成冷稳态自锁；
 * 放行后同一序列 target-ready 回落到 32–40ms，预栅格正常命中。参见 `Preraster.kt`。
 */
fun onForegroundRaster() {
    scheduler.cancelForRaster(TaskScheduler.PRIO_FLIP)
}

/**
 * 预排出邻页版式后抛信号：**像素尚缺，用户层可据此按方向补一张栅格**
 * （`线程调度原则.md` §3 阶梯补的那一档）。
 *
 * ## 为什么需要
 *
 * 阶梯第 2/3/4 档全是**排版**（产出 `pageLines`），栅格不在体系内，于是像素只在页面
 * **被绘制时**才生产。实测单页栅格 p50 143ms、max 977ms，而翻页的 `target-ready`
 * p50 59ms —— 用户手指按下后要先等这张位图才动得了。
 *
 * 但预排出的邻页**用户下一步就要用**（§0 紧急度原则），像素该同号跟进而非等绘制。
 * moon+ 就是这么做的：页面静止时 `getPageShot()` 预先截好下一页（`tmpFlipShot2`），
 * 滑动时直接复用，于是感知零时延。
 *
 * ## 为什么由引擎抛、用户层执行
 *
 * 引擎跑后台线程且**不能碰画布**（`LineWindowDrawer`/`drawPageContent` 在本模块，但栅格
 * 产物要与 UI 的 `PageRasterStore` 共用离屏 surface，跨线程会出事）。故这里只抛信号，
 * 执行落在用户层的 UI 线程（见 `ReaderHost.observePrefillReady`）。
 *
 * **翻页只需一页**：由订阅方按方向取那一张（§3.2 方向记录），不在这里扇出。
 *
 * @param chapter 刚出版式的那一章。
 */
fun notifyPrefillReady(chapter: Int) {
    onPrefillReadyListener?.invoke(chapter)
}

/** 用户层注册的预排完成回调（`ReaderHost.observePrefillReady` 装进来）。非空即表示有订阅者。 */
@Volatile
var onPrefillReadyListener: ((Int) -> Unit)? = null

    /**
     * 导航/调参入口抢占（跳转五路 + prepareRelayout 共用）：砍掉在途低档活（整书 B2、
     * 预填充等），落位章的新布局独占 CPU/内存。砍掉过东西才把派发戳清零 —— 下次自然派发
     * （翻页尾/循环尾）即重扫补回被砍的章；池里没活时只取消（空转）不碰戳，收敛好的书
     * 跳转零扰动。落位后的补派走各路径已有的尾部分派（anchor 流 force / finalize 显式）。
     */
    private suspend fun preemptForNavigation() {
        if (scheduler.pendingCount() + scheduler.runningCount() > 0) {
            notifyFlip()
            lastDispatchEpoch = -1L
        }
    }

/** R3: immutable published neighbor shapes (chapter + paramHash keyed). Read-only after
 *  publication — safe to consult from any thread; stale entries are ignored by key check. */
@Volatile
private var windowPrefillL2: WindowPrefillShapes? = null

private data class WindowPrefillShapes(
    val chapterIndex: Int,
    val paramHash: Long,
    /** 这些形状是按**哪一版文字**塑出来的（见 [publishPrefillShapes]）。 */
    val contentRev: Long,
    val shapes: Map<Int, ParagraphShapeRef>,
)

/** R17 probe hook (C2-P2b-4 pattern): cached page indexes for [chapter]. */
fun pageCacheKeysForTest(chapter: Int): Set<Int> =
    unitAt(chapter)?.pageCache?.keys?.toSet() ?: emptySet()

/** R3 probe hook (C2-P2b-4 pattern): last published window-prefill snapshot, if any. */
fun windowPrefillSnapshotForTest(): Triple<Int, Long, Set<Int>>? =
    windowPrefillL2?.let { Triple(it.chapterIndex, it.paramHash, it.shapes.keys.toSet()) }

/** d=1 章外兜底任务的键（原则 §3.3）。**与整书章扫描的 [scanKey] 刻意分域**——
 * 两者是同一份工作（整章全量）但紧急度不同：兜底是"读者下一步就要翻过去"（第 2/3 档），
 * 章扫描是纯章距投机（第 7 档）。共用键时同键去重按"后来者胜"处理，章扫描那趟若后到就会把
 * 兜底降级回第 7 档，兜底随即被埋进章距序列——这正是"跨章跳过"旧规则想避开的困境，
 * 换个键才是真正的解法。 */
fun edgeKey(chapter: Int) = "edge:$chapter"

/**
 * 本控制器在（可能共享的）[TaskScheduler] 中拥有的**全部键域前缀**。
 *
 * [BookDocumentController.close] 在调度器为应用级共享时按此整域取消，避免误杀他书/系统任务。
 * 新增 dispatch 点时**必须同步登记**（键命名见：`b1:` 本章全量、`b2:` 整书章扫描、
 * `edge:` d=1 章外兜底、`pg:` 邻页装配、`pre:` 解析预热）。
 */
private val CONTROLLER_KEY_PREFIXES = listOf("b1:", "b2:", "edge:", "pre:", "pg:")

/** 邻页序列的一项（原则 §3.1）。序列本身是**有序**的，出队次序即优先级次序。 */
sealed class NeighborItem {
    /** 章内第 [index] 页（[tier] = 10/20/30，见 [TaskScheduler.PRIO_PAGE_*]）。 */
    data class Page(val index: Int, val tier: Int) : NeighborItem()

    /** d=1 越出本章 → 加急整章排邻章（[chapter] = 邻章号，[direction] = +1 顺方向侧 / −1 反方向侧，
     *  [tier] 同上）。§3.3。 */
    data class EdgeChapter(val chapter: Int, val tier: Int, val direction: Int) : NeighborItem()
}

/** 原则 §3.1 的**邻页序列**：从目标页出发，按距离 d = 1, 2, 3, … 逐层展开，每层先方向侧、
 *  后另一侧：`+1·dir, −1·dir, +2·dir, −2·dir, …`
 *
 *  档位分配：
 *  - **d = 1 顺方向侧** → 第 2 档（原则的「下一页」）
 *  - **d = 1 反方向侧** → 第 3 档（原则的「上一页」）
 *  - **d ≥ 2** → 第 4 档（本章其余页）
 *
 *  章边界（§3.3）：**只有 d=1 越界才升级**成 [NeighborItem.EdgeChapter]（加急整章排邻章）；
 *  d≥2 越界说明本章至少还剩两页，隔两页仍不翻就不值得为它动整章——该项直接丢弃。
 *
 *  第 4 档排到章尾，不设深度截断：总则要求按偏离度串行排全章（有界 drain 窗口已废）。
 *  指针前移一格，整段序列按新指针重派（同键替换），读者持续读，drain 就持续推进。
 *
 *  纯函数、无副作用：生产派发与 probe 验的是同一份判据。 */
fun neighborSequence(
    targetPage: Int,
    totalPages: Int,
    dir: Int,
    chapterIdx: Int,
    lastChapter: Int,
): List<NeighborItem> {
    if (totalPages <= 0) return emptyList()
    val out = ArrayList<NeighborItem>()
    for (d in 1..(totalPages + 1)) {
        val dirSide = targetPage + d * if (dir >= 0) 1 else -1
        val otherSide = targetPage - d * if (dir >= 0) 1 else -1
        for ((page, isDirSide) in listOf(dirSide to true, otherSide to false)) {
            val tier = when {
                d > 1 -> TaskScheduler.PRIO_PAGE_REST
                isDirSide -> TaskScheduler.PRIO_PAGE_NEXT
                else -> TaskScheduler.PRIO_PAGE_PREV
            }
            if (page in 0 until totalPages) {
                out.add(NeighborItem.Page(page, tier))
            } else if (d == 1) {
                val beyond = if (page >= totalPages) chapterIdx + 1 else chapterIdx - 1
                if (beyond in 0..lastChapter) {
                    out.add(NeighborItem.EdgeChapter(
                        chapter = beyond,
                        tier = if (isDirSide) {
                            TaskScheduler.PRIO_EDGE_FORWARD
                        } else {
                            TaskScheduler.PRIO_EDGE_BACKWARD
                        },
                        // 越到章后 ⇒ 邻章首页；越到章前 ⇒ 邻章末页。
                        direction = if (page >= totalPages) 1 else -1,
                    ))
                }
            }
            // d >= 2 越界：丢弃（§3.3）
        }
        // 序列已覆盖全章 + 两侧各一次越界，无需再远。
        if (d > totalPages) break
    }
    return out
}

/** 整书章扫描（B2，第 7 档）的键。与 [edgeKey] 必须分域，见该函数 KDoc。 */
fun scanKey(chapter: Int) = "b2:$chapter"

/** 原则 §3.4：目标页距章首的页数 d，决定本章全量的档位。**纯判定，无副作用。**
 *
 *  - `d == 0`（目标页就是章首页）→ 已在交接点，全量表走**同步承接**，不升档；
 *  - `d == 1`（目标页是第 2 页）→ **加急档**：交接点就剩一次翻页，而增量侧此刻还要逐页往后推
 *    （每页边界依赖前页尾部），全量一趟给出整章全部边界；
 *  - `d >= 2` 或 `null`（判不出）→ 第 6 档。d≥2 不升级，与 §3.3 同一把尺子：隔两页仍不翻，
 *    就不值得为它动整章。
 *
 *  @param headDistancePages d；`null` = 前驱页尚未成形、判不出（临时表侧刚birth时的常态）。 */
fun b1PriorityFor(headDistancePages: Int?): Int =
    if (headDistancePages == 1) TaskScheduler.PRIO_B1_URGENT else TaskScheduler.PRIO_B1_CHAPTER

/** 临时表侧的目标页距章首页数，**仅在可判定时**返回（原则 §3.4 只要 d==1 那一档）。
 *
 *  - `0` = 当前页从 block 0 起，即章首页；
 *  - `1` = 当前页的前驱页从 block 0 起，即当前页是第 2 页；
 *  - `null` = 前驱页还没塑出来，判不出（新锚流 birth 时就是这种——`stepTempPrefill` 的
 *    `fillBackward` 跑完之后才会变成 1 或"更深"）。
 *
 *  已判定为更深时返回 2（与 `null` 同档，调用方只需区分 ==1）。
 */
private fun tempHeadDistancePages(ip: InProgressPagination): Int? = tempStateLock.withLock {
    // 指针越界是窗口腐败（不是"判不出"）：记 e 后仍回 null（调用方按不升档处理，不断链）。
    if (!tempPointerValid(ip)) {
        Logger.e(logTag, "tempHeadDistance corrupt pointer ch=${ip.chapterIndex} fwd=${ip.curIsForward} idx=${ip.curIndex} f=${ip.forwardPages.size} b=${ip.backwardPages.size}")
        return@withLock null
    }
    val cur = currentTempPage(ip) ?: return@withLock null
    headDistanceFrom(cur.blockStart, previousTempPage(ip)?.blockStart)
}

/** Probe 缝（D7-4）：[chapter] 的 temp 块水位，无活会话时为 null。
 *  第 4 档在临时表侧唯一的执行体就是这个水位的推进，读它即观测该档。 */
fun tempWatermarkForProbe(chapter: Int): Int? =
    tempStateLock.withLock { unitAt(chapter)?.inProgress?.shapedForwardTo }

fun tempWindowStateForProbe(chapter: Int): String? =
    tempStateLock.withLock { unitAt(chapter)?.inProgress?.let { "fwd=${it.curIsForward} idx=${it.curIndex} f=${it.forwardPages.size} b=${it.backwardPages.size} wl=${it.shapedForwardTo}" } }

/** 原则 §3.4 的判据表（纯函数）：由「当前页起始块」与「前驱页起始块」定出目标页距章首的页数 d。
 *
 *  - `curBlockStart == 0` → `0`：当前页就是章首页，已在交接点，同步承接，不升档。
 *  - `prevBlockStart == null` → `null`：前驱页尚未塑出/不在窗口，**判不出**，不升档
 *    （宁可落到基档，也不猜——猜错会把整章活提到第 2 档去挤占翻页）。
 *  - `prevBlockStart == 0` → `1`：前驱页是章首页，当前页正是第 2 页 → 交接点临近，加急档。
 *  - 其余 → `2`：已判定为更深，与 `null` 同档。
 *
 *  抽成纯函数是为了能测：判据表本身极易写错（平板实测已错过一次，见 [previousTempPage]）。 */
fun headDistanceFrom(curBlockStart: Int, prevBlockStart: Int?): Int? = when {
    curBlockStart == 0 -> 0
    prevBlockStart == null -> null
    prevBlockStart == 0 -> 1
    else -> 2
}

/** 指针页在阅读顺序上的前驱页（窗口内）。null = 指针在头边或前驱已被淘汰出窗口。 */
private fun previousTempPage(ip: InProgressPagination): TempPage? {
    val prevIdx = ip.curIndex - 1
    return if (ip.curIsForward) {
        if (prevIdx >= 0) ip.forwardPages.getOrNull(prevIdx)
        // 跨列表边界：阅读顺序是 `Bwd(末) … Bwd(0), [Pair], Fwd(0), Fwd(1) …`（见 [enforceTempWindow]），
        // 所以 Fwd(0) 的前驱在**后向列表的末尾**，不在 forwardPages[-1]。
        // 这个边界正是章首页场景：目标页 = Fwd(0)（锚点页），其前驱 = 章首页（Bwd 末，blockStart 0）。
        // 漏掉它会让 [tempHeadDistancePages] 在最该升档的时候返回 null —— 实测平板上
        // 「跳到章第 2 页」BOOST 一次都不触发，就是这里。
        else ip.backwardPages.lastOrNull()
    } else {
        ip.backwardPages.getOrNull(prevIdx)
    }
}


// ── 滚动派发（原则 §第二优先级「串行排全章」）──
//
// 为什么不是"一次性把整段序列 submit 出去，让池自己排队"：池只有 2 槽（`maxSlots`），但**队列
// 深度**和 submit 次数是另一回事。151 页的章意味着一次落位 150 次 `scheduler.submit`，每次一个
// `scope.launch` 去抢调度器 mutex + 一次按优先级线性插入 + 一次同键 `removeAll` 全队列扫描。
// 落位频率是每次翻页都触发，于是纯调度开销按 O(序列长 × 落位频率) 涨，而真正在跑的永远只有 2 个。
// 滚动派发把这个 O(序列长) 降到 O(窗口)：在途 2 个 + 队列 1 个，跑完一个补一个。
//
// 不改 [TaskScheduler]：补派发生在**任务体内**（`finally` 里），池自己的 `pumpLocked()` 随后会把
// 队列里那一个启动起来，槽位记账、抢占、同键去重全部沿用既有语义。
/** 同时在途的滚动任务上限。与池的 `maxSlots` 同为 2：并发由池封顶，滚动窗口只管"队列别太深"。 */
private val ROLLING_WINDOW = 2

/** 滚动序列里的一步。 */
private class RollingStep(val key: String, val priority: Int, val body: suspend () -> Unit)

/** 滚动序列：一次落位、整章全量预排的有序步骤表 + 已发出的游标。 */
private class RollingLane(val chapter: Int, val steps: List<RollingStep>) {
    @Volatile
    var cursor: Int = 0
}

/** **按章分槽**的在滚链表（key = 章号）。**不能是单一全局槽**：多章会同时在滚——翻页落位章 A
 *  的链还在跑，目录恢复 / 跨章落位又把章 B 派了一遍。单一槽下，任意一次 B 的新落位都会顶掉 A 的
 *  链，A 剩余的整章预排被静默掐断（真机日志：目录恢复循环每 ~40ms 落位一次 ch0/ch1，
 *  ch18 的 150 步链在第一步之后就再没补派过）。
 *
 *  分槽后回到改动前的语义：**不同章互不干涉**，同一次落位仍然只有一条链。 */
private val rollingLanes = HashMap<Int, RollingLane>()
private val rollingLaneLock = SyncLock()

/** 换代：新落位装入**新对象**，旧链在跑完当前步后经 [nextRollingStep] 的身份判定自行断链——
 *  不需要显式取消，也不会去 cancel 新链。 */
private fun installRollingLane(lane: RollingLane) {
    rollingLaneLock.withLock { rollingLanes[lane.chapter] = lane }
}

/** 原子地"取下一步"：换代判定 + 游标推进必须在同一个临界区，否则并发补派会各拿同一个游标、
 *  重复发同一个键。[SyncLock.withLock] 非内联，所以用返回值表达，不用块内 `return`。 */
private fun nextRollingStep(lane: RollingLane): RollingStep? =
    rollingLaneLock.withLock {
        if (rollingLanes[lane.chapter] !== lane) return@withLock null
        val s = lane.steps.getOrNull(lane.cursor) ?: return@withLock null
        lane.cursor = lane.cursor + 1
        s
    }

/** 往池里放至多 [budget] 步。任务体的 `finally` 每次再调一次（budget=1），于是稳态是
 *  「在途 2 + 队列 1」。已换代的链取不到步，自然停止补派。
 *
 *  被抢占（[notifyFlip] 的 `cancelLowerThan(PRIO_FLIP)`）时不补派：补派会在抢占刚发生完的
 *  空池里立刻塞回一个第 4 档任务，抵消抢占。判据用协程自身的 `isActive`——任务被取消时为 false。 */
private fun pumpRolling(lane: RollingLane, budget: Int) {
    var issued = 0
    while (issued < budget) {
        val step = nextRollingStep(lane) ?: return
        scheduler.submit(TaskScheduler.Task(
            key = step.key,
            priority = step.priority,
            block = {
                try {
                    step.body()
                } finally {
                    if (currentCoroutineContext().isActive) pumpRolling(lane, budget = 1)
                }
            },
        ))
        issued++
    }
}

/** P2.1: disk-path neighbor prefill after a landing (rolling-dispatch edition). No-op on the temp
 *  path (its own prefill owns it) and without a table.
 *  The whole neighbor SEQUENCE comes from [neighborSequence] (原则 §3.1): d=1 direction side at
 *  第2档, d=1 other side at 第3档, d≥2 at 第4档, and a d=1 neighbor falling OUTSIDE this chapter
 *  becomes a full-layout of the adjacent chapter at that side's tier (原则 §3.3).
 *  The sequence is **rolled** through [pumpRolling] — 原则 §第二优先级 says 「串行排全章」, and
 *  the pool (2 slots) is the only concurrency source; what changed is that the rest of the sequence
 *  is no longer *submitted* up front. A new landing in the SAME chapter installs a fresh lane and the
 *  old chain stops at its next step (same-key submit still cancels the in-flight twin); a landing in a
 *  DIFFERENT chapter gets its own lane and leaves this one alone.
 *  No start delay (R18 doctrine: cancel promptly instead of waiting out bursts). */
private fun scheduleWindowPrefill(unit: ChapterUnit, targetPage: Int, dir: Int) {
    val table = unit.paginationTable ?: return
    if (unit.inProgress != null) return
    val total = table.pages.size
    if (total <= 0) return
    val chapterIdx = unit.chapterIndex
    val lastChapter = chapters.size - 1
    val bc = layouter as? BoxChapterLayouter
    val contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
    val contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
    val hash = LayoutParamKey.fromProfile(profile, contentW, contentH).hash()
    // 原则 §3.1：整段邻页序列按 +1、−1、+2、−2…… 排到章尾。**滚动派发**，不再一次性全 submit
    // （[pumpRolling]）：旧的写法把 151 页的章变成 150 个 `pg:` 任务同时躺在池队列里，代价有三——
    //  ① 每次落位再来一次「全序列同键替换」= O(序列长) 的全队列扫描 + 同样多的协程启动去抢
    //    调度器锁（`submit` 每次一个 `scope.launch`），真机日志里这是每次落位几百 ms 的纯开销；
    //  ② 队列深度 = 序列长度，池只有 2 槽时后面 148 个任务是纯占位；
    //  ③ 与总则「串行排全章」的字面要求相悖。
    val steps = ArrayList<RollingStep>(total + 2)
    for (item in neighborSequence(targetPage, total, dir, chapterIdx, lastChapter)) {
        when (item) {
            is NeighborItem.Page -> steps.add(RollingStep(
                key = "pg:$chapterIdx:${item.index}",
                priority = item.tier,
                // 三页窗口 {反侧, 当前, 方向侧} 需要**两侧**邻页的版式都能被读到：总则第 2 条
                // 把 d=1 两侧都列为第二优先级（方向侧 = 第2档「下一页」、反侧 = 第3档「上一页」），
                // 两侧都装配 product 进 `pageCache`。用户层预栅格只补**方向侧**像素（反侧＝上一刻的
                // 当前页，池中命中），但反侧版式仍要备好——回翻时显示路径直接读它。
                body = {
                    prefillPageTask(
                        chapterIdx, item.index, targetPage,
                        assemble = item.tier == TaskScheduler.PRIO_PAGE_NEXT ||
                            item.tier == TaskScheduler.PRIO_PAGE_PREV,
                    )
                },
            ))
            is NeighborItem.EdgeChapter -> {
                if (bc == null || unitAt(item.chapter) == null) continue
                // 在途就不重派（同 [preflightChapter] 的 `pre:<章>` 口径）。**长任务不能靠同键替换
                // 保鲜**：池在同键新孪生到来时会取消在跑的旧孪生（`TaskScheduler.kt:128`），对单页
                // 塑形是对的（指针动了旧的就没意义），对整章全量则是灾难——每次落位都重启一遍几秒的
                // 整章活，两个槽被长期占死，第 7 档的章扫描永远排不上。紧急度已由在途那个满足了。
                if (scheduler.runningKeys.contains(edgeKey(item.chapter))) continue
                steps.add(RollingStep(
                    key = edgeKey(item.chapter),
                    priority = item.tier,
                    // 整章兜底之后补**边缘那一页**（读者下一步就要画的那张）：§3.3 的兜底是
                    // "排邻章"，而读者真正需要的第一份产物就是这一页；表已在的章整章活是空转，
                    // 这一页却是翻页时现场要塑的（真机跨章落位 1654ms 的大头）。
                    body = {
                        b2ChapterTask(item.chapter, bc, contentW, contentH, hash)
                        prefillEdgePage(item.chapter, item.direction, hash)
                    },
                ))
            }
        }
    }
    if (steps.isEmpty()) return
    val lane = RollingLane(chapterIdx, steps)
    installRollingLane(lane)
    Logger.w(
        logTag,
        "pg rolling ch=$chapterIdx page=$targetPage dir=$dir steps=${steps.size} window=$ROLLING_WINDOW",
    )
    pumpRolling(lane, budget = ROLLING_WINDOW)
}

/** d=1 章外兜底，**临时表侧**（原则 §3.3）。与 [scheduleWindowPrefill] 的磁盘表侧同一套规则，
 *  只是判据来自 temp 会话而非分页表：
 *  - **缺上一页**：当前页 `blockStart == 0`，本章内没有更靠前的页 → 加急整章排上一章（第 3 档）。
 *  - **缺下一页**：块水位已到本章末尾且当前页已抵末尾 → 加急整章排下一章（第 2 档）。
 *
 *  两处都用**会话冻结的参数快照**（[InProgressPagination.profileSnapshot]，P9）算 hash——
 *  与 temp 页自身同参数，兜底排出来的表才能被后续落位复用；用会变的 `profile` 会算出
 *  另一个 hash，白排一遍。 */
private fun scheduleTempEdgePrefill(unit: ChapterUnit, ip: InProgressPagination) {
    val bc = layouter as? BoxChapterLayouter ?: return
    val chapterIdx = unit.chapterIndex
    val lastChapter = chapters.size - 1
    val totalBlocks = ip.prepare.totalBlocks
    val contentW = ip.contentW
    val contentH = ip.contentH
    val hash = LayoutParamKey.fromProfile(ip.profileSnapshot, contentW, contentH).hash()
    val (curBlockStart, curBlockEnd, atTail) = tempStateLock.withLock {
        // 坏指针直接不派邻章加急：判法同 tempHeadDistancePages（越界记 e，不断链）。
        if (!tempPointerValid(ip)) {
            Logger.e(logTag, "scheduleTempEdgePrefill corrupt pointer ch=${ip.chapterIndex} fwd=${ip.curIsForward} idx=${ip.curIndex}")
            return@withLock Triple(-1, -1, false)
        }
        val cur = currentTempPage(ip) ?: return@withLock Triple(-1, -1, false)
        Triple(cur.blockStart, cur.blockEndExclusive, ip.shapedForwardTo >= totalBlocks)
    }
    if (curBlockStart < 0) return
    fun submitEdge(beyond: Int, prio: Int, direction: Int) {
        if (beyond !in 0..lastChapter) return
        if (unitAt(beyond) == null) return
        scheduler.submit(TaskScheduler.Task(
            key = edgeKey(beyond),
            priority = prio,
            // 同磁盘表侧：整章兜底之后补邻章边缘页（见 [prefillEdgePage]）。
            block = {
                b2ChapterTask(beyond, bc, contentW, contentH, hash)
                prefillEdgePage(beyond, direction, hash)
            },
        ))
    }
    if (curBlockStart == 0) submitEdge(chapterIdx - 1, TaskScheduler.PRIO_EDGE_BACKWARD, -1)
    if (atTail && curBlockEnd >= totalBlocks) {
        submitEdge(chapterIdx + 1, TaskScheduler.PRIO_EDGE_FORWARD, 1)
    }
}

/** P2.1: one neighbor page — warm its blocks, merge-publish L2, and (priority side only)
 *  assemble + store the product. Skips (no-op) on temp-live / missing table / out-of-range:
 *  the S7 step-3 scope, checked live (state moves between dispatch and run). */
/** 落位级共享 light prepare：同一落位派发的几十个 `pg:` 任务曾各跑一次全章 light
 *  cascade（去 16 截断后放量，池槽会被 cascade 淹没）。同（章，表 hash，profile）
 *  inputs 相同 → 首个任务计算并发布，后续复用。last-writer-wins + 不可变结果，
 *  竞态 benign；参数/视口一变 key 即失配，回落重算（正确性仍由各任务既有守卫兜底）。 */
private data class WindowPrepKey(
    val chapter: Int,
    val hash: Long,
    /** 本章内容版本：正文改过（提交 / 撤销修订）后旧 prepare 里是旧文字，绝不许复用。 */
    val contentRev: Long,
    val profile: TypographicProfile,
)
@Volatile
private var windowPrepCache: Pair<WindowPrepKey, LightPrepare>? = null

/**
 * P2.1: 装配一个邻页（磁盘表路径）：预热该页的块、把塑形结果发布进 L2，方向侧还要组装成
 * 页产物进 `pageCache`（落位/预栅格都读它）。活会话章 / 无表 / 越界一律跳过（派发到执行之间
 * 状态会变，判据就地取）。
 *
 * @param isolated 邻章边缘页装配（[prefillEdgePage]）传 true：**不碰共享的落位侧缓存**。
 *  `windowPrepCache` 与 `windowPrefillL2` 都是单槽、按章判新鲜，邻章一写就把当前章的槽踢掉，
 *  当前章后续的 `pg:` 任务于是要重跑整章 light cascade——那是翻页热路径上的活，
 *  投机件不能挤它。孤立模式自建 prepare，塑形结果只喂本页组装（代价：多一次 cascade，几十毫秒）。
 */
private suspend fun prefillPageTask(
    chapterIdx: Int,
    page: Int,
    anchor: Int,
    assemble: Boolean,
    isolated: Boolean = false,
) {
    val u0 = unitAt(chapterIdx) ?: return
    bindChapterFor(u0)
    val table = u0.paginationTable ?: return
    if (u0.inProgress != null) return
    if (page !in 0 until table.pages.size) return
    val hash = table.paramHash
    val profileSnap = profile
    val markup = u0.markup ?: return
    val bc = layouter as? BoxChapterLayouter ?: return
    val ctx = currentCoroutineContext()
    // Snapshot guards + dims under a short lock; shaping runs lock-free into a private map.
    val snap = layoutMutex.withLock {
        if (u0.inProgress != null || u0.paginationTable !== table || u0.paramHash != hash) null
        else Triple(
            u0.cssBundle,
            (viewW - profileSnap.marginLeft - profileSnap.marginRight).coerceAtLeast(16),
            (viewH - profileSnap.marginTop - profileSnap.marginBottom).coerceAtLeast(16),
        )
    } ?: return
    val (css, cw, chh) = snap
    val rec = table.pages[page]
    val lo = rec.blockStart.coerceAtLeast(0)
    if (rec.blockEndExclusive <= lo) return
    // 同一落位的任务共享 light prepare（见 windowPrepCache）：各跑一次 cascade 是纯浪费。
    // 组装用的第二次 prepareLight 与此处同参，一并复用（原代码重复计算）。
    val prepKey = WindowPrepKey(chapterIdx, hash, chapterContentRev(chapterIdx), profileSnap)
    val lp = if (isolated) {
        bc.prepareLight(
            markup, css, profileSnap, cw, u0.structureCache, chh,
            onStructureComputed = { h, cw, chh -> saveUnitStructure(u0, h, cw, chh) },
            href = chapterHrefOf(u0),
            // 批注嵌入：页表与页首字符都是**展示空间**，装配窗口必须用同一份注入表塑形。
            notes = notesForLayout(chapterIdx),
            toRendered = { noteAnchorOf(chapterIdx, it) },
        )
    } else {
        windowPrepCache?.takeIf { it.first == prepKey }?.second
            ?: bc.prepareLight(
                markup, css, profileSnap, cw, u0.structureCache, chh,
                onStructureComputed = { h, cw, chh -> saveUnitStructure(u0, h, cw, chh) },
                href = chapterHrefOf(u0),
                notes = notesForLayout(chapterIdx),
                toRendered = { noteAnchorOf(chapterIdx, it) },
            ).also { windowPrepCache = prepKey to it }
    }
    val local = HashMap<Int, ParagraphShapeRef>()
    for (b in lo until rec.blockEndExclusive) {
        ctx.ensureActive()
        if (b < 0 || b >= lp.totalBlocks) continue
        if (!local.containsKey(b)) local[b] = bc.tempShape(local, lp, b, profileSnap)
    }
    if (local.isEmpty()) return
    if (!isolated) publishPrefillShapes(chapterIdx, hash, chapterContentRev(chapterIdx), local)
    // Non-priority side stays L2-warmed (shaping covered); assembly is priority-side only —
    // doubling it per landing cost more (device-measured) than the backward-hit rate covers.
    if (!assemble) return
    // Assemble with the just-warmed shapes as L1 (same params, deterministic) so assembly is
    // pure assembly cost. Reuses the shared landing prepare (same args as above, no second cascade).
    val prod = try {
        bc.incrementalLayoutForPage(
            prepare = lp,
            profile = profileSnap,
            contentW = cw,
            contentH = chh,
            table = table,
            targetPage = page,
            pagesToShape = 1,
            cache = local,
            prefillL2 = null,
        )
    } catch (e: CancellationException) {
        return // superseded — expected, stop burning CPU
    } catch (e: Exception) {
        Logger.e(logTag, "win-prefill assemble ch=$chapterIdx page=$page FAIL ${e.message}")
        return
    }
    // Live-object identity baseline — store only if no flip rebound meanwhile.
    val liveLayout = u0.layout
    val liveSlices = u0.pageSlices
    val stored = layoutMutex.withLock {
        val u2 = unitAt(chapterIdx)
        if (u2 == null || u2.inProgress != null || u2.paginationTable !== table ||
            u2.paramHash != hash || u2.layout !== liveLayout || u2.pageSlices !== liveSlices
        ) {
            false
        } else {
            u2.pageCache[page] = ChapterUnit.PageProduct(prod.layout, prod.slices, hash)
            u2.pageCache.keys.toList().forEach { k ->
                if (k < anchor - 2 || k > anchor + 2) u2.pageCache.remove(k)
            }
            true
        }
    }
    if (stored) {
        Logger.w(logTag, "${if (isolated) "edge-prefill" else "win-prefill"} ch=$chapterIdx page=$page cached")
        // ±1 页分页（装配）完成 → 抛信号让用户层立即补栅。两侧都经此路径（assemble 为真）：
        // 用户层只补方向侧那一张像素，反侧的版式供落位/回翻命中 `pageCache` 快路径。
        // 本函数跑在调度器线程，`onPrefillReadyListener` 会把执行切回 UI 线程（见 TabletReaderHost）。
        notifyPrefillReady(chapterIdx)
    }
}

/**
 * d=1 章外兜底（原则 §3.3）的**第二步**：把邻章**边缘那一页**装配成页产物。
 *
 * 为什么兜底不能只有"整章全量"：整章表的产物用完即弃（B2 只算表、不驻留），而读者下一次
 * 翻页要画的正是邻章边缘那一页——落位时得现场塑一页（真机跨章 `DISK-HIT shape` 80–160ms，
 * 冷章更久），再过一遍栅格（50–150ms），都计在「手指动了到动画开始」里。整章活几秒才完，
 * 读者早翻过去了；这一页几十到两百毫秒就能备好，且与整章活**同一档位**（第 2/3 档）。
 *
 * 产物落进 `pageCache`，两条消费者：
 *  - [peekAdjacentPage] 的跨章分支**只读**它（预栅格据此提前栅好邻章首页的像素）；
 *  - 落位 [buildLayout] 的 `PAGE-PREFILL-HIT` 快路径直接绑定它，跨章翻页几乎零塑形。
 *
 * 幂等：同一张表下这一页已有产物就返回（重复装配只是白烧 CPU）；表不新鲜 / 活会话章 /
 * 边缘页块区间非法都不动手。装配走 `isolated`（不碰当前章共用的单槽缓存，见 [prefillPageTask]）。
 */
private suspend fun prefillEdgePage(chapterIdx: Int, direction: Int, hash: Long) {
    val u = unitAt(chapterIdx) ?: return
    if (u.inProgress != null) return
    val table = u.paginationTable?.takeIf { it.paramHash == hash } ?: return
    if (table.pages.isEmpty()) return
    val page = if (direction > 0) 0 else table.pages.size - 1
    if (layoutMutex.withLock { u.pageCache[page]?.paramHash == hash }) return
    // 边缘页要塑形，先要解析态；解析是幂等 memo，后台几十毫秒（B2 扫过的章通常已在）。
    if (u.markup == null) ensureMarkup(chapterIdx)
    prefillPageTask(chapterIdx, page, page, assemble = true, isolated = true)
}

/** P2.1: merge warmed blocks into the published L2 snapshot (copy-on-write replace). */
private val prefillPublishMutex = Mutex()

private suspend fun publishPrefillShapes(
    chapterIdx: Int,
    hash: Long,
    contentRev: Long,
    extra: Map<Int, ParagraphShapeRef>,
) {
    if (extra.isEmpty()) return
    prefillPublishMutex.withLock {
        val cur = windowPrefillL2
        val merged = if (cur != null && cur.chapterIndex == chapterIdx && cur.paramHash == hash &&
            cur.contentRev == contentRev
        ) {
            HashMap(cur.shapes).also { it.putAll(extra) }
        } else HashMap(extra)
        windowPrefillL2 = WindowPrefillShapes(chapterIdx, hash, contentRev, merged)
    }
    Logger.w(logTag, "win-prefill ch=$chapterIdx +${extra.size} blocks")
}

/** R3: read-only L2 lookup for the incremental path — keyed by chapter + table hash. */
private fun windowPrefillShapesFor(unit: ChapterUnit, table: ChapterPaginationTable): Map<Int, ParagraphShapeRef>? {
    val s = windowPrefillL2 ?: return null
    if (s.chapterIndex != unit.chapterIndex || s.paramHash != table.paramHash) return null
    // 正文改过：表的内容版本一换，旧形状就是上一份文字的行几何，取来画就是「旧字新页」。
    if (s.contentRev != table.contentRev) return null
    return s.shapes
}

/** Window page spans shared by [tempWindowDiag] and the FLIP diagnostic (single format). */
private fun tempWinSpans(pages: List<TempPage>): String =
    if (pages.isEmpty()) "-" else pages.joinToString(",") {
        "b${it.blockStart}[${it.slice.charStart},${it.slice.charEnd})"
    }

/** R2: one-line temp pointer + window snapshot for cross-chapter diagnosis. */
private fun tempWindowDiag(ip: InProgressPagination): String {
    return "reason=${lastTempNavNull ?: "?"} " +
        "ptr=${if (ip.curIsForward) "F" else "B"}${ip.curIndex} " +
        "headLanded=${ip.headLanded} headReached=${ip.headReached} " +
        "anchorBlk=${ip.anchorBlockStart} shapedFwdTo=${ip.shapedForwardTo} " +
        "fwd[${tempWinSpans(ip.forwardPages)}] bwd[${tempWinSpans(ip.backwardPages)}]"
}

/** 前向塑形并接窗（排版层-上/增量分页）：从给定原点塑一页，记后继原点、推水位、追加到前向尾。
 *  返回追加页。null 即塑形器回归，抛（既有 fail-fast，不当越界吞）。 */
private fun shapeAndAppendForward(
    ip: InProgressPagination, bc: BoxChapterLayouter, startBlock: Int, startLine: Int, failTag: String,
): TempPage {
    val prep = ip.prepare
    val fwd = bc.shapeTempPageForward(prep, ip.profileSnapshot, ip.contentW, ip.contentH, startBlock, ip.shapes, startLine)
        ?: error("$failTag ch=${ip.chapterIndex} start=($startBlock,$startLine) waterline=${ip.shapedForwardTo} total=${prep.totalBlocks}")
    ip.shapedForwardTo = fwd.nextBlock
    ip.forwardFromLine = fwd.nextLine
    val page = fwd.page.copy(resumeBlock = fwd.nextBlock, resumeLine = fwd.nextLine)
    ip.forwardPages.add(page)
    recordChainEdge(ip, page)
    return page
}

private fun tempNav(unit: ChapterUnit, ip: InProgressPagination, slice: PageSlice, dir: Int): Pair<Int, PageSlice>? {
    bindChapterFor(unit)
    lastTempNavNull = null
    // C2-P2b-3: `withLock` 非内联，块里裸 `return` 全改 `return@withLock`，外层 `return` 接住表达式值。
    return tempStateLock.withLock {
    // Serialize with the background temp-prefill so list mutations + the shared shape cache are safe.
    // layouter 是构造期装配不变量；翻页热路径上类型不符即抛，不降级成"越章"。
    val bc = checkNotNull(layouter as? BoxChapterLayouter) { "tempNav without BoxChapterLayouter ch=${unit.chapterIndex}" }
    // P12 race hardening: [navigateAdjacentPage] snapshots [ip] WITHOUT this lock, so a relayout / leave
    // can bind a NEW session between that snapshot and this lock. Navigating the detached old session
    // would return a page that is no longer on the live session — 页面缺失/混乱. Relocate the displayed
    // slice in the LIVE session and navigate that one instead.
    val live = unit.inProgress ?: run { lastTempNavNull = "no-session"; return@withLock null }
    if (live !== ip) locateTempPosition(live, slice)
    val ip = live
    // NOTE: there is deliberately NO `headReached && dir<0` shortcut here. headReached remembers that a
    // background prefill / backward flip once produced a page starting at block 0, but it says nothing
    // about the CURRENT pointer position — the reader may be mid-forwardPages with valid in-chapter
    // pages behind. A blanket shortcut would hijack an ordinary in-chapter backward flip and jump it
    // cross-chapter the moment the head was ever pre-shaped (缺陷A). The true head boundary is handled
    // position-sensitively by [tempNavBackwardPointerStep] (endInc/endFor <= 0 → Boundary).
    val prep = ip.prepare
    if (dir > 0) {
        if (ip.curIsForward) {
            val next = ip.curIndex + 1
            if (next < ip.forwardPages.size) {
                ip.curIndex = next
            } else {
                if (ip.shapedForwardTo >= prep.totalBlocks) { lastTempNavNull = "fwd-tail"; Logger.w(logTag, "tempNav forward tail → null ch=${ip.chapterIndex}"); return@withLock null }
                // 连续页以当前（源）页分页点为原点（增量分页原则）；推不出（源页非法）则回退
                // 旧路（水位/void），落页校验 + 修复层兜底。漂移记 w（canary：按理恒为零）。
                val origin = tempResumeAfter(ip, bc, slice)
                if (origin != null) {
                    if (origin.first != ip.shapedForwardTo || origin.second != ip.forwardFromLine) {
                        Logger.w(logTag, "tempNav origin-drift ch=${ip.chapterIndex} derived=(${origin.first},${origin.second}) waterline=(${ip.shapedForwardTo},${ip.forwardFromLine})")
                    }
                    // 边界已前查：此处的 null 只可能是塑形器回归。抛，不当越界吞（丢内容翻页）。
                    shapeAndAppendForward(ip, bc, origin.first, origin.second, "tempNav fwd-shape-fail")
                    ip.curIndex = ip.forwardPages.size - 1
                } else if (ip.shapedForwardTo < 0) {
                    // 水位失效（前向侧曾被裁空）：无尾可续，从水位盲塑必崩（startBlock 越界）/必跳页。
                    // 后向非空则走 RE-ROOT 同式重建（后继原点，行切亦可）；双空即结构性 miss（S7 废表重走）。
                    val back0 = ip.backwardPages.firstOrNull()
                        ?: run { lastTempNavNull = "fwd-void"; return@withLock null }
                    val vorigin = tempResumeAfter(ip, bc, back0.slice)
                    val startBlock = vorigin?.first ?: back0.blockEndExclusive
                    val startLine = vorigin?.second ?: 0
                    if (startBlock < 0 || startBlock >= prep.totalBlocks) { lastTempNavNull = "reroot-tail"; Logger.w(logTag, "tempNav forward tail → null ch=${ip.chapterIndex}"); return@withLock null }
                    Logger.w(logTag, "tempNav RE-ROOT fwd (void-waterline) ch=${ip.chapterIndex} startBlock=$startBlock startLine=$startLine")
                    shapeAndAppendForward(ip, bc, startBlock, startLine, "tempNav reroot-shape-fail")
                    ip.curIndex = ip.forwardPages.size - 1
                } else {
                    // 边界已前查：此处的 null 只可能是塑形器回归。抛，不当越界吞（丢内容翻页）。
                    shapeAndAppendForward(ip, bc, ip.shapedForwardTo, ip.forwardFromLine, "tempNav fwd-shape-fail")
                    ip.curIndex = ip.forwardPages.size - 1
                }
            }
        } else {
            if (ip.curIndex > 0) ip.curIndex -= 1
            else {
                // Step past the last backward page into forwardPages[0]. That page may have been
                // EVICTED (the bounded window dropped the whole forward side while the reader was deep
                // backward) — re-root it on demand from the page at hand: the forward neighbor resumes
                // at the backward page's successor origin (block boundary, or mid-block line for a
                // line-cut page). (The anchor torn pair can never trigger this: pair atomicity keeps
                // backward[0] + forward[0] together, so the forward side is non-empty whenever the
                // nearest backward page is line-cut.)
                if (ip.forwardPages.isEmpty()) {
                    // 后向首个页若行切（撕裂对/行尾），块边界重启会丢其尾行：以后继原点为准，
                    // 推不出则回退旧式（落页校验 + 修复层兜底）。
                    val back0 = ip.backwardPages.firstOrNull()
                    val origin = back0?.let { tempResumeAfter(ip, bc, it.slice) }
                    val startBlock = origin?.first ?: back0?.blockEndExclusive ?: ip.shapedForwardTo
                    val startLine = origin?.second ?: 0
                    if (startBlock < 0 || startBlock >= prep.totalBlocks) { lastTempNavNull = "reroot-tail"; Logger.w(logTag, "tempNav forward tail → null ch=${ip.chapterIndex}"); return@withLock null }
                    Logger.w(logTag, "tempNav RE-ROOT fwd ch=${ip.chapterIndex} startBlock=$startBlock startLine=$startLine")
                    // Re-root the absolute forward front to this new head edge; subsequent flips append
                    // from here instead of the (deep, evicted) old front.
                    shapeAndAppendForward(ip, bc, startBlock, startLine, "tempNav reroot-shape-fail")
                }
                ip.curIsForward = true
                ip.curIndex = 0
            }
        }
    } else {
        // backward. The step's "anchor" inputs are the WINDOW HEAD-EDGE page (forward[0]) — the true
        // anchor until the bounded window slides past it (P10) — so backward packing stays correct
        // after far-end eviction redefines the head edge.
        val head = headEdgePage(ip)
        val headBlockStart = head?.blockStart ?: ip.anchorBlockStart
        val headLineCharStart = head?.slice?.charStart ?: ip.anchorLineCharStart
        val headBlockCharStart = prep.globalCharStarts[headBlockStart].toInt()
        val deepest = ip.backwardPages.lastOrNull()
        val deepestBlockCharStart = deepest?.let { prep.globalCharStarts[it.blockStart].toInt() } ?: -1
        when (val step = tempNavBackwardPointerStep(
            ip.curIsForward, ip.curIndex, headBlockStart, headLineCharStart, headBlockStart,
            headBlockCharStart, ip.backwardPages.size,
            deepest?.blockStart, deepest?.slice?.charStart ?: -1, deepestBlockCharStart,
        )) {
            is TempNavBackwardStep.Move -> {
                ip.curIsForward = step.curIsForward
                ip.curIndex = step.curIndex
                // 现象2 (内容不满): reaching block 0 (a prefilled/live backward page) IS the chapter-head
                // arrival — resolve it on THIS flip so the reader lands the FULL head page. The pointer
                // Move itself can land on a pre-shaped head page, so arrival is detected by the TARGET
                // page, not by the packing front (which already reached 0 ∈ backwardPages).
                if (!step.curIsForward) {
                    val target = ip.backwardPages.getOrNull(step.curIndex)
                    if (target != null && target.blockStart == 0) {
                        val landing = resolveHeadArrival(unit, ip)
                        if (landing == null) lastTempNavNull = "head-move-null"
                        return@withLock landing
                    }
                }
            }
            is TempNavBackwardStep.Shape -> {
                // 纯判据已保证 endExclusive>0 且不超全章：null 即回归，抛，不当边界吞。
                val p = shapeBackwardPage(ip, bc, step.endExclusive, step.lineCut)
                    ?: error("tempNav bwd-shape-fail ch=${ip.chapterIndex} endExclusive=${step.endExclusive} lineCut=${step.lineCut}")
                ip.backwardPages.add(p)
                if (p.blockStart == 0) ip.headReached = true
                ip.curIsForward = false
                ip.curIndex = ip.backwardPages.size - 1
                Logger.w(logTag, "tempNav backward shape ok blockStart=${p.blockStart} headReached=${ip.headReached} endExclusive=${step.endExclusive}")
                // 现象2: the whole-block packing descending to block 0 produces the SPARSE head page
                // (head blocks under-fill contentH). Never show it — resolve the head arrival on THIS flip
                // (canonical first page, or re-root temp at char 0 = a full head page per shapeAnchorPageForward).
                if (p.blockStart == 0) {
                    val landing = resolveHeadArrival(unit, ip)
                    if (landing == null) lastTempNavNull = "head-shape-null"
                    return@withLock landing
                }
            }
            TempNavBackwardStep.Boundary -> {
                // Step 3 (现象3): the TRUE chapter-head boundary. Block-0 arrivals are already resolved
                // on the arrival flip (Move/Shape above); this branch covers the remaining boundary
                // sources — the anchor itself sits AT the head (no backward page can precede it and the
                // arrival already happened at birth: headLanded is set in startAnchorStream), or the
                // reader is ON the (already re-rooted) full head page. A born-at-head session therefore
                // crosses on the FIRST boundary flip (headLanded=true from birth); a genuine arrival
                // re-roots first (headLanded set by resolveHeadArrival) and crosses on the next one —
                // never re-landing the identical page as a wasted flip.
                //   - canonical ready: finalize the temp session in place (bind the disk/full table) and
                //     land on the canonical page containing the current char — at the head that is the
                //     FULL canonical first page (char0..contentH), never a sparse head.
                //   - canonical not ready: re-root the temp stream AT the chapter head —
                //     shapeAnchorPageForward(0) fills the head page forward to contentH, so the head
                //     page is full and the forward stream rebuilds from char 0. Mark the session
                //     headLanded so the NEXT boundary (reader already on the full head) crosses straight
                //     to the previous chapter instead of re-landing the identical page (a wasted flip).
                if (ip.headLanded) {
                    lastTempNavNull = "head-landed"
                    Logger.w(logTag, "tempNav boundary head-landed → cross-chapter ch=${ip.chapterIndex}")
                    return@withLock null
                }
                val landing = resolveHeadArrival(unit, ip)
                if (landing == null) lastTempNavNull = "head-arrival-null"
                return@withLock landing
            }
        }
    }

    // P10 (§6.2): every pointer move slides the window and evicts the far end (never the current page,
    // never a torn pair), so the session stays bounded at ~±TEMP_WINDOW_DEPTH pages.
    enforceTempWindow(ip)
    currentTempPage(ip)?.let { setCurrentTempPage(unit, ip, it) }
    val cur = ip.currentSlice?.let { unit.chapterIndex to it }
    if (cur == null) lastTempNavNull = "no-current"
    // 前向落页必须与源页相接（排版层-上/增量分页）：失配即跳页，先按需补塑修复（S7 连续 miss，
    // 不废会话）；修不好才记 e 保留原落页。
    if (dir > 0 && cur != null && !tempPagesTile(slice, cur.second)) {
        repairTempForwardGap(unit, ip, bc, slice, cur.second)?.let { return@withLock it }
        Logger.e(logTag, "tempNav fwd-gap ch=${unit.chapterIndex} src=char[${slice.charStart},${slice.charEnd}) dst=char[${cur.second.charStart},${cur.second.charEnd}) fwd=[${tempWinSpans(ip.forwardPages)}] bwd=[${tempWinSpans(ip.backwardPages)}]")
    }
    return@withLock cur
    }
    // Unreachable: every path above returns inside the lock. Kept to satisfy the compiler's
    // control-flow analysis (non-inline `withLock` still needs the function-level tail).
    return null
}

/**
 * 现象2 fix (回章首页内容不满): the chapter-head ARRIVAL. Called on the flip that first reaches the true
 * chapter head (the backward page with blockStart==0), whether via [TempNavBackwardStep.Shape] (the
 * whole-block packing just produced the sparse head page) or [TempNavBackwardStep.Move] (a prefilled
 * head page). Resolving HERE — on the arrival flip, instead of one flip later at the Boundary — means
 * the reader lands directly on the FULL head page, never on the sparse [0,k) block page that under-fills
 * contentH. The old table is discarded and the session is re-anchored at char 0 exactly as the spec
 * requires ("回章首页时若有权威表未就绪，应废弃之前的临时表，以章头为锚点重启增量排版"):
 *   - canonical ready: finalize the temp session in place (bind the disk/full table) and land on the
 *     canonical page containing char 0 — the FULL canonical first page.
 *   - canonical not ready: re-root the temp stream AT the chapter head —
 *     shapeAnchorPageForward(0) fills the head page forward to contentH, so the head page is full and
 *     the forward stream rebuilds from char 0. Mark the session headLanded so the NEXT boundary (reader
 *     already on the full head) crosses straight to the previous chapter, not re-landing the same page.
 *     Sub-case: 本章磁盘表已就绪，但**本会话**没拿到正典副本（B1 被 skip-fresh，或上一代会话的 B1 晚到
 *     ——`ip` 已换代）。此时仍走重根：章首那一页两条路径逐字同源（同一段 `paginateFrom` 从 char 0 起
 *     切），读者看到的内容与磁盘表那一页相同，只是会话继续用临时表。字面偏离总则 1(d)，理由与代价见
 *     `docs/分页高度约束与断页规则-方案.md` §12.7 结论 2；这里记 w 以便落盘日志可判。
 * Returns null when the caller should fall through to cross-chapter.
 */
private fun resolveHeadArrival(unit: ChapterUnit, ip: InProgressPagination): Pair<Int, PageSlice>? {
    if (ip.canonicalLayout != null && ip.canonicalSlices.isNotEmpty()) {
        val posChar = 0 // arriving AT the head: land on the canonical page containing char 0 (page 0)
        finalizeTempOnLeave(unit, ip)
        val landing = unit.pageSlices.firstOrNull { it.charStart <= posChar && it.charEnd > posChar }
            ?: unit.pageSlices.firstOrNull()?.also {
                // 正典表首页空洞（首包容失败）：鲁棒着陆保留，但记 e（表错位）。
                Logger.e(logTag, "resolveHeadArrival canonical head hole ch=${ip.chapterIndex}, fallback first page")
            }
        if (landing != null) {
            Logger.w(logTag, "tempNav head-arrival → canonical head page ch=${ip.chapterIndex}")
            return unit.chapterIndex to landing
        }
        return null
    }
    if (unit.paginationTable?.paramHash == ip.paramHash) {
        // 表其实已就绪（本会话没拿到副本）：仍按「未就绪」重根——重根后章首页与磁盘表那一页逐字同源，
        // 读者可见内容无差（§12.7 结论 2）。此行是给落盘日志的判断标记，不是错误。
        Logger.w(logTag, "tempNav head-arrival → re-root temp stream (disk table already fresh, no session copy) ch=${ip.chapterIndex}")
    } else {
        Logger.w(logTag, "tempNav head-arrival → re-root temp stream at chapter head ch=${ip.chapterIndex}")
    }
    // layouter 装配不变量：头到达重根无处可降级（返回 null 会把读者丢到上一章），抛。
    val bc = checkNotNull(layouter as? BoxChapterLayouter) { "resolveHeadArrival without BoxChapterLayouter ch=${ip.chapterIndex}" }
    startAnchorStream(unit, 0, ip.prepare, bc, ip.paramHash, ip.contentW, ip.contentH)
    unit.inProgress?.headLanded = true
    val head = unit.inProgress?.currentSlice ?: ip.forwardPages.firstOrNull()?.slice
    if (head != null) {
        Logger.w(logTag, "tempNav head-arrival → full head page ch=${ip.chapterIndex} char=[${head.charStart},${head.charEnd})")
        return unit.chapterIndex to head
    }
    // 重根后仍无头页：startAnchorStream 出生失败。调用方当普通边界越章，不断链；记 e。
    Logger.e(logTag, "resolveHeadArrival re-root headless ch=${ip.chapterIndex} → cross-chapter")
    return null
}

/** When the reader leaves the temp table (reached the chapter head / tail / crosses chapters), abandon
 *  the temp pagination and switch to the disk (canonical) pagination per S5 ("翻到章头或离开→废除临时表、
 *  启用磁盘分页表"). Binding happens here on leave — never mid-chapter — so the current page is not
 *  re-rendered in place while the temp session is active. */
private fun finalizeTempOnLeave(unit: ChapterUnit, ip: InProgressPagination) {
    // 就绪判据与 [resolveHeadArrival] 一致：`layout` 非空 **且** slices 非空。两个字段都 `@Volatile`
    // 且写侧固定先 slices 后 layout，故「layout 非空 + slices 空」按说不该出现；此处仍按不变式判，
    // 真出现也只是走下面的磁盘表分支（比 `bindFull(layout, emptyList())` 出零页单元安全）。
    if (ip.canonicalLayout != null && ip.canonicalSlices.isNotEmpty()) {
        unit.bindFull(ip.canonicalLayout!!, ip.canonicalSlices)
        unit.clearInProgress()
        Logger.w(logTag, "temp 作废→磁盘 ${ctx(unit)} pages=${ip.canonicalSlices.size}")
        // Step 2 (temp→canonical handoff continuity): the handoff must never skip content the temp
        // session already showed. The canonical page that will contain the temp position must start AT
        // OR BEFORE the temp page's charStart (a landing page starting after it would drop the temp
        // page's beginning on re-entry). Structurally guaranteed by char-range containment below; the
        // check is a canary so a future boundary-source regression fails loudly, not silently.
        val tempStart = ip.currentSlice?.charStart
        if (tempStart != null) {
            val landing = ip.canonicalSlices.firstOrNull { it.charStart <= tempStart && it.charEnd > tempStart }
            if (landing != null && landing.charStart > tempStart) {
                Logger.w(logTag, "temp 作废→磁盘 CONTINUITY-FAIL ${ctx(unit)} tempStart=$tempStart " +
                    "canonicalLanding=[${landing.charStart},${landing.charEnd}) (temp 页首段会在重进时被跳过)")
            }
        }
    } else {
        // 本会话没拿到正典副本，但**本章磁盘表可能已就绪**：B1 的 skip-fresh 命中（另一路已落表），
        // 或上一代会话的 B1 在读者离开后才落盘（`ip` 已换代，`unit` 上的表才是权威）。此时按总则 1
        // 「若本章磁盘表已就绪，则立即切换到磁盘表」——**保留该表**，只清临时会话与旧版式：下一次
        // 进入即磁盘命中（[buildLayout] 用内存表直接塑目标页，连回读缓存文件都省了）。丢掉它就等于
        // 磁盘表已就绪却作废重排。
        val keep = unit.paginationTable?.takeIf { it.paramHash == ip.paramHash }
        unit.invalidateLayout()
        if (keep != null) {
            unit.bindPaginationTable(keep)
            Logger.w(logTag, "temp 作废→磁盘 ${ctx(unit)} pages=${keep.pages.size} (leave 时表已就绪; 会话副本未及发布/已换代)")
        } else {
            // Canonical not ready yet at leave: clear the temp session. Under P3 (queue-not-kill) the
            // chapter's own B1 is NOT cancelled by another chapter's dispatch, so it keeps running and
            // persists on the canonical thread even after we leave — the next entry into this chapter is
            // therefore usually a disk hit (S5), not a re-temp.
            Logger.w(logTag, "temp 作废→重排 ${ctx(unit)} (canonical 未就绪; P3 B1 仍在后台落盘)")
        }
    }
}

/**
 * 章内跳转命中磁盘表：把活着的临时会话收掉，改由磁盘表接住（同 S5 离章口径）。
 *  - 会话已拿到正典副本 ⇒ 绑正典整章、清会话（[finalizeTempOnLeave]）；
 *  - 只有 unit 上的表（本会话没拿到副本 / B1 被 skip-fresh）⇒ 保住这张表，其余作废，
 *    由随后的 [ensureChapterLayout] 从表里塑目标页。
 *
 * 不加 [layoutMutex]：这里只动会话与表引用，随后 ensure 路径自己持锁；与离章同序，不会与
 * [tempNav] 的锁序交叉（tempStateLock 是最内层）。
 */
private fun promoteTempToCanonical(unit: ChapterUnit, ip: InProgressPagination) {
    tempStateLock.withLock {
        if (unit.inProgress !== ip) return@withLock
        if (ip.canonicalLayout != null && ip.canonicalSlices.isNotEmpty()) {
            finalizeTempOnLeave(unit, ip)
            return@withLock
        }
        val keep = unit.paginationTable?.takeIf { it.paramHash == ip.paramHash }
        unit.invalidateLayout()
        if (keep != null) unit.bindPaginationTable(keep)
        Logger.w(logTag, "temp 作废→磁盘 ${ctx(unit)} pages=${keep?.pages?.size ?: 0} (章内跳转命中磁盘表)")
    }
}

/** P11 (S5 leave): finalize [unit]'s temp session if one is still present, serialized with in-session
 *  temp navigation — [tempNav]/[stepTempPrefill]/the anchor-commit all hold [tempStateLock]. Idempotent:
 *  a no-op once the session has been cleared. The flip leave path and the reader's jump paths route here. */
private fun finalizeTempSession(unit: ChapterUnit) {
    tempStateLock.withLock {
        (unit.inProgress ?: return@withLock).let { finalizeTempOnLeave(unit, it) }
    }
}

/** P11 public entry for the reader's three jump paths (TOC / seek / prev-next chapter / open book):
 *  abandon [chapter]'s live temp session BEFORE the jump resolves, so re-entering it can never land on the
 *  old anchor (perceived as a position bounce). Canonical ready → bind + clear; not ready → invalidate
 *  (P3 keeps its B1 persisting in the background, so the next entry is usually a disk hit). No-op when the
 *  chapter has no session; safe to call repeatedly (P6's gate may re-submit).
 *
 *  Save-ordering contract (C1-2; digests TODO「阅读定位不稳定」): progress persistence must ALWAYS go
 *  through this first ([TabletReaderHost.onSaveProgress] does) and only then read the displayed
 *  slice's char. The persisted char is therefore canonical-authoritative whenever the disk table is
 *  ready; a temp char is persisted only while canonical is still in flight (next entry re-lays-out
 *  rather than trusting it). The temp→canonical handoff canary in [finalizeTempOnLeave] fails loudly
 *  if a landing would ever start after the shown temp position. */
fun finalizeOnLeave(chapter: Int) {
    unitAt(chapter)?.let { finalizeTempSession(it) }
}

/** 本章排版后是否真有可绘制的行（正文或插图）。
 *
 *  [MarkupElement.hasVisibleContent] 只看解析树，看不到本书 CSS：书里用 `display:none` 隐藏的
 *  导航/标记页（如《克苏鲁神话》ch2 Landmarks，`.calibre5 { display: none }`）仍有文本节点，
 *  排版后却只有空块、lineCount == 0。跳转/翻页不能停在这样一张既无内容又无纹理的空白页上。
 *  尚未排版（无 layout / tempRenderLayout）时保守按有内容处理。 */
private fun ChapterUnit.hasDrawableLayout(): Boolean {
    val layout = layout ?: tempRenderLayout ?: return true
    return layout.lineCount > 0
}

/** Cross-chapter flip landing (shared by the temp-exhausted and the normal pageSlices paths): walks
 *  [direction] from [fromChapter] to the first content-bearing chapter and returns its ENTRY page —
 *  first page forward, LAST page backward ([backwardEntryAnchorChar]). Skips chapters with neither
 *  text nor an illustration (volume covers and plate pages are real content, not empty chapters).
 *  The target's markup is parsed BEFORE its first layout so the backward tail anchor can be computed
 *  ahead of building (no more head-anchored first build). */
private suspend fun crossChapterLanding(fromChapter: Int, direction: Int): Pair<Int, PageSlice>? {
    var next = fromChapter + direction
    // R2/D3: legit empty-chapter skips ride along so they are distinguishable from spurious cross jumps.
    val skipped = ArrayList<Int>()
    // R6: current layout params — stale tables are dropped before the anchor reads them
    // (backwardEntryAnchorChar below runs before ensureChapterLayout). Never kills live temp.
    val contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
    val contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
    val currentHash = LayoutParamKey.fromProfile(profile, contentW, contentH).hash()
    while (next in 0 until chapters.size) {
        val unit = unitAt(next)
        val markup = if (unit != null) ensureMarkup(next) else null
        if (unit == null || markup == null) { skipped.add(next); next += direction; continue }
        if (unit.inProgress == null) unit.invalidateForParam(currentHash)
        if (!markup.hasVisibleContent()) { skipped.add(next); next += direction; continue }
        val anchorChar = if (direction > 0) 0 else backwardEntryAnchorChar(unit, markup)
        ensureChapterLayout(next, anchorChar)
        if (!unit.hasDrawableLayout()) { skipped.add(next); next += direction; continue }
        var page = if (direction > 0) unit.pageSlices.firstOrNull() ?: unit.inProgress?.currentSlice
                   else unit.pageSlices.lastOrNull() ?: unit.inProgress?.currentSlice
        // A disk-hit landing may pick the LAST table page whose slice is an UNSHAPED stub (firstLine < 0)
        // when the anchor char fell outside the table's coverage (a page-0 window was shaped instead of
        // the tail). Re-ensure around the picked page's own charStart — always inside the table — so the
        // tail window gets shaped before we hand it to the renderer.
        if (page != null && page.firstLine < 0 && unit.paginationTable != null) {
            ensurePageRangeShaped(unit, page.charStart)
            page = if (direction > 0) unit.pageSlices.firstOrNull() else unit.pageSlices.lastOrNull()
        }
        if (page != null) {
            if (skipped.isNotEmpty()) Logger.w(logTag, "flip: 跨章跳过空章 dir=$direction from ch=$fromChapter skipped=$skipped")
            Logger.w(logTag, "flip: 跨章落位 dir=$direction -> ${ctx(unit)} page=${pageKind(page)} isTemp=${unit.inProgress != null}")
            return next to page
        }
        next += direction
    }
    Logger.w(logTag, "flip: 到书${if (direction > 0) "末" else "首"}边界，无目标 ch=$fromChapter")
    return null
}

/** Background completion of the canonical relayout: persist the disk table and keep it ready for the
 *  leave-time hand-off. The anchor-temp pages remain the live pagination for the whole session — the
 *  canonical (correct line-level) table is only activated when the reader reaches the chapter head /
 *  crosses chapters, via [finalizeTempOnLeave]. The current page is never re-rendered mid-chapter, so
 *  the temp↔canonical boundary cannot produce an in-place redraw or flash. */
    /** P1f: single source for freshness checks (R6 guards + completion gates below). */
    private fun currentParamHash(): Long {
        val cw = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val chh = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        return LayoutParamKey.fromProfile(profile, cw, chh).hash()
    }

    /**
     * 当前版式指纹（与磁盘分页表的 `paramHash` 同源，**含版心尺寸**）。
     *
     * 设置面板门控用：边距、字号、行距……任何一项变了都算换版面，必须整书重来。
     * 以前门控只看「不带宽高的 `LayoutParamKey`」，改边距时指纹不变 → 关面板不整书重排，
     * 旧表被清、新表没人排，页面页码（与目录页码）就从此停在半截。
     */
    fun layoutParamHash(): Long = currentParamHash()

/**
 * P2.6 状态表落点决议（替代 P1f 的计算式状态视图）：`ChapterStatus`/`PageState` 视图对已删——
 * 它们零消费者，只是三处派发守卫各自判据的第四份拷贝。三处守卫即状态表：
 * [scheduleWindowPrefill] 的有表门、[b2ChapterTask] 的 skip-fresh、[ensurePageRangeShaped] 的
 * pageCache fast-path。表本体留在 unit 上（`paginationTable`/`pageCache`，各自带 paramHash），
 * 调度池只管队列 + 在途键，不存第二份，故无同步 bug。改接线而不删视图，会在翻页热路径上
 * 每次调用重算 [currentParamHash]，而三处守卫本来就已持有该 hash。
 *
 * 原则依据：`线程调度原则.md` §4「状态表不集中另存……派发守卫各自就地判据，**不得**再写一份
 * 计算式状态视图——那是第四份拷贝，且会把它要避免的 paramHash 重算塞进翻页热路径」。
 */
private fun finishCanonicalBackground(
    unit: ChapterUnit,
    ip: InProgressPagination,
    product: ChapterLayouter.ChapterLayoutProduct,
    paramHash: Long,
) {
    val layout = product.layout
    val slices = product.slices
    // P1f: completion gate — a task outliving its param cycle must not bind stale results
    // (mid-shape param change; the fresh cycle re-queues via dirtyGen). Drop + log, no write.
    if (paramHash != currentParamHash()) {
        Logger.w(logTag, "layout ${ctx(unit)} CANONICAL-STALE-DROP ch=${unit.chapterIndex}")
        return
    }
    // 正文改过（内容版本换了）：这份整章结果是**上一份文字**排出来的，字符偏移全错，落表即毒。
    val rev = chapterContentRev(unit.chapterIndex)
    if (ip.contentRev != rev) {
        Logger.w(logTag, "layout ${ctx(unit)} CANONICAL-CONTENT-STALE-DROP ch=${unit.chapterIndex} " +
            "rev=${ip.contentRev}->$rev")
        return
    }
    val zeroPage = layout.lineCount <= 0
    if (zeroPage) noteZeroPageChapter(unit.chapterIndex, paramHash)
    val cache = cacheStore()
    val cacheFile = if (cache != null && bookId >= 0) {
        cache.file("book_$bookId", unit.chapterIndex, paramHash, rev)
    } else null
    if (cache != null && cacheFile != null && !zeroPage && slices.isNotEmpty() && slices[0].blockStart >= 0 &&
        !revisionSpaceMissing(unit.chapterIndex)
    ) {
        val totalChars = slices.last().charEnd
        val table = ChapterPaginationTable.fromSlices(
            chapterIndex = unit.chapterIndex,
            paramHash = paramHash,
            slices = slices,
            totalBlocks = slices.maxOf { it.blockEndExclusive },
            totalChars = totalChars,
            contentRev = rev,
        )
        runCatching { writePaginationTable(cache, table, cacheFile) }
            .onFailure { Logger.e(logTag, "canonical WRITE FAIL ch=${unit.chapterIndex} ${it.message}") }
        unit.bindPaginationTable(table)
        Logger.w(logTag, "layout ${ctx(unit)} CANONICAL-DISK-WRITE pages=${table.totalPages} totalChars=$totalChars")
        // 全书页码：本章正典页数落定（临时会话期间也能凭它给号），记进快照并推一拍。
        notePageCountKnown(unit.chapterIndex, paramHash, table.totalPages)
        // 不在单章写入后清空全书缓存；全局失效由专门时机处理
    }
    // 发布序（[InProgressPagination.canonicalLayout] 的规则）：先 slices 后 layout——layout 非空即
    // 「本会话已拿到完整正典」，读侧不会再看到「layout 非空 + slices 空」的半初始化副本。
    if (unit.inProgress === ip) {
        ip.canonicalSlices = slices
        ip.canonicalLayout = layout
        // 全书页码：本章正典页数/页号从「未知」变「已知」了（上面落表被跳过时磁盘上并没有表，
        // 读侧用的就是这份切片）。页数必须同时记进快照——这一章若只活在这份会话切片里，
        // 离开章节后就再也数不到它，全书页码前缀会永远缺一块。
        if (!zeroPage && slices.isNotEmpty()) notePageCountKnown(unit.chapterIndex, paramHash, slices.size)
        // 推一拍让页脚与目录立刻出数，不必等下一次翻页。
        notifyPageCountsChanged()
    } else {
        // 会话已换代（读者离开本章又回来）：ip 对象已作废，副本无处可读——交接点的权威是 unit 上的
        // 磁盘表（上面的 bindPaginationTable 已落），[finalizeTempOnLeave]/[resolveHeadArrival] 直接读它。
        Logger.w(logTag, "canonical ready for superseded temp session ch=${unit.chapterIndex} (disk table on unit)")
    }
    // 目录页码：本章正典刚算完（无论会话是否已换代），标记与页表都在内存，顺手把本章目录行算好。
    // 换代分支也必须算：否则这一章在目录里的小节要等读者再点进来一次才有页码（真机 GIMP 第 17 章）。
    refreshTocPagesForChapter(unit.chapterIndex, paramHash)
    // Intentionally no mid-session switch here: [finalizeTempOnLeave] activates the canonical table when
    // the reader leaves the temp session (head/tail/cross-chapter), so it is never re-rendered in place.
}

    /** R12: same-chapter fast relocate — the target char already lives in a shaped-valid window
     *  page (live temp session or disk window with real line indexes): move the pointer there and
     *  return it, skipping the target-chapter rebuild. Anything else (unshaped stub, stale
     *  params, no session/table) returns null for the full path, which stays chapter-scoped too.
     *  Pointer moves run under
     *  [tempStateLock] (temp branch) / [layoutMutex] (disk read) so a concurrent flip can't tear them. */
    private suspend fun fastRelocate(
        chapter: Int,
        anchorChar: Int,
        nearestPageStart: Boolean = false,
    ): Pair<Int, PageSlice>? {
        val unit = unitAt(chapter) ?: return null
        if (unit.markup == null) return null
        val cw = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val chh = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val currentHash = LayoutParamKey.fromProfile(profile, cw, chh).hash()
        // Live temp: find the window page containing the anchor and swing the pointer onto it.
        unit.inProgress?.let { ip ->
            if (ip.paramHash != currentHash) return@let
            val pages = ip.forwardPages + ip.backwardPages
            val hit = if (nearestPageStart) {
                pages.getOrNull(pageNearestStart(pages.map { it.slice }, anchorChar))
            } else {
                pages.firstOrNull { p -> p.slice.charStart <= anchorChar && anchorChar < p.slice.charEnd }
            } ?: return@let
            return tempStateLock.withLock {
                if (unit.inProgress !== ip) return@withLock null // session replaced meanwhile
                locateTempPosition(ip, hit.slice)
                setCurrentTempPage(unit, ip, hit)
                logJumpLanding("jump", chapter)
                chapter to hit.slice
            }
        }
        // Disk path: a shaped-valid window page (stubs carry firstLine = -1). Temp-live chapters
        // never fall through here (anchor outside the temp window means a clean-slate rebuild,
        // not a mixed-path landing).
        if (unit.inProgress != null) return null
        val t = unit.paginationTable
        if (t == null || t.paramHash != currentHash) return null
        return layoutMutex.withLock {
            val page = pageForChar(unit, anchorChar, nearestPageStart)
            // 行窗只成形本页：nearest 选中的相邻页若不在窗口内，回读读不到它的行（整页空白），
            // 交给整章路径重新成形。firstLine 有效不代表窗口内有这一页。
            val idx = page?.let { p -> unit.pageSlices.indexOfFirst { it.charStart == p.charStart } } ?: -1
            val inWindow = idx >= unit.shapedPageFrom && idx < unit.shapedPageTo
            if (page != null && inWindow && page.firstLine >= 0 && page.lastLineExclusive > page.firstLine) {
                logJumpLanding("jump", chapter)
                chapter to page
            } else null
        }
    }

    /**
     * 导航落位（目录 / 标注 / 修改清单 / 审阅切换 / 邻章）：把 [chapter] 排到 [anchorChar] 所在
     * （或页首最接近 [anchorChar]，见 [nearestPageStart]）的页并返回它。
     *
     * 只碰目标章：跳转不改版面，别的章已排好的版式与分页表原地保留；目标章在已成形窗口内命中时
     * 连它自己也不重排（[fastRelocate]）。调参后的整书重排走 [prepareRelayout]，不在这里。
     *
     * 调用方必须**在重排前**取好 anchorChar（旧的 [PageSlice] 重排后不可再用）。
     * @return (chapter, 落位页)；章不存在或排不出来时为 null。
     */
    suspend fun relayoutTo(
        chapter: Int,
        anchorChar: Int,
        nearestPageStart: Boolean = false,
        /**
         * 锚在章末时是否允许「倒包」：临时页从章尾往前灌满，避免最后一页只剩一两行。
         *
         * 跳转要的是「看到这一处」，倒包没问题；**审阅切换**要的是「页首不动」，
         * 倒包会把页首一下退到前几百字，读者看着像跳页，故切换传 false（前向锚页，
         * 页首就是锚点所在行，和正常视图的小尾页同形）。
         */
        tailBackfill: Boolean = true,
        /**
         * 审阅切换：**不许走磁盘表/正典表**，大章直接按锚点行建临时表（见 [buildLayout]）。
         *
         * 普通跳转命中磁盘表就落磁盘表（总则 1）；切审阅换的是本章文字，两套分页页界不同，
         * 落到正典页上页首就跳了。这里跳过快路径与临时表晋级，先给一张页首不动的临时锚页。
         */
        forceTemp: Boolean = false,
    ): Pair<Int, PageSlice>? {
        clearFlipDir("mid-jump")
        // 章内跳转：**磁盘表已就绪就必须落到磁盘表上**（总则 1）。跳转不是翻页，没有「章内恒走
        // 临时表」的豁免——临时表只是磁盘表就绪前的占位，就绪了还留在占位上，等于让读者看一张
        // 随时会被抛弃的分页。判据与会话结束（[finalizeTempOnLeave]）同源：本参数下 unit 上已有表，
        // 或本会话已拿到正典副本。
        val currentHash = currentParamHash()
        val targetUnit = unitAt(chapter)
        val liveTemp = targetUnit?.inProgress?.takeIf { it.paramHash == currentHash }
        val canonicalReady = targetUnit != null && (
            targetUnit.paginationTable?.paramHash == currentHash ||
                (liveTemp != null && liveTemp.canonicalLayout != null && liveTemp.canonicalSlices.isNotEmpty())
            )
        // 要求「页首不动」时不能走快路径：已成形窗口里那一页可能是章末倒包页，锚点落在页中，
        // 直接挪指针还是把页首留在几百字之前——必须从头按前向锚页重排一次。
        if (!forceTemp && tailBackfill && (liveTemp == null || !canonicalReady)) {
            // R12: fast path — target inside an already-shaped valid window: just move the pointer,
            // no nuke. Structural misses fall through to the full path below.
            fastRelocate(chapter, anchorChar, nearestPageStart)?.let { return it }
        }
        // 只清目标章，不再整书作废。跳转不改版面，别的章的版式和分页表照样有效；这里原来整书
        // 作废，是本入口早先兼作「调参后按原位置重排」留下的（那时全书几何都变了，整书作废才
        // 对）。调参早已有 prepareRelayout 负责，导航再整书作废只会把后台预排的成果成批扔掉，
        // 连内存里那张本来能命中的表也一起丢掉（缓存文件读不出来时就会退化成临时表）。
        // 目标章唯一需要整体重来的情形：临时表会话还活着、锚点却落在它的窗口外——那张表的
        // 页界从旧锚点起算，只能从新锚点重开。其余失配（参数变了、内容版本变了、落点页不在
        // 成形窗口）由 ensureChapterLayout / buildLayout 按章处理，已排好的部分能留则留。
        if (forceTemp) {
            // 审阅切换：本章文字换了空间，旧空间的表/版式/临时会话一律作废（临时表只保留当前
            // 空间的一份活会话；切回按锚重建）。随后 buildLayout 大章起临时锚页、短章整章排。
            targetUnit?.invalidateLayout()
        } else if (targetUnit?.inProgress != null) {
            if (canonicalReady && liveTemp != null) promoteTempToCanonical(targetUnit, liveTemp)
            else targetUnit.invalidateLayout()
        }
        val unit = ensureChapterLayout(
            chapter, anchorChar,
            headLift = false,
            tailBackfill = tailBackfill,
            forceTemp = forceTemp,
        ) ?: return null
        // Anchor temp streaming: return the anchor page directly.
        unit.inProgress?.let { ip ->
            val p = ip.currentSlice
            if (p != null) {
                logJumpLanding("jump", chapter)
                evictFarChapters(keep = chapter)
                return chapter to p
            }
        }
        val page = pageForChar(unit, anchorChar, nearestPageStart) ?: unit.firstPage() ?: return null
        // 换空间落位按「页首最接近」选页：锚点贴着新空间页尾时，选中的是**锚点所在页的下一页**，
        // 而上面成形的只是锚点所在页。落点页不在行窗里，阅读面回读就是一整页空白，要等翻一页
        // 重新成形才恢复。这里按落点页再成形一次，并回读成形后的新切片（旧对象可能还带着
        // firstLine = -1 的占位值）。
        val landed = if (nearestPageStart) {
            ensurePageRangeShaped(unit, page.charStart)
            unit.pageSlices.firstOrNull { it.charStart == page.charStart } ?: page
        } else {
            page
        }
        logJumpLanding("jump", chapter)
        evictFarChapters(keep = chapter)
        return chapter to landed
    }

    /** Clears layout caches for all laid-out chapters (markup is kept). The caller must set the
     * new [profile] first. */
    fun invalidateAllLayouts() {
        for (u in chapters) u.invalidateLayout()
        reviewSwitchAnchor = null
        Logger.w(logTag, "relayout: invalidated ${chapters.size} chapter layout(s)")
    }

    // ---- Progress / positioning ----

    /**
     * R5: rebinds a fresh in-memory pagination table from a small-chapter full product.
     * Always fixes the table + paramHash so the R6 reuse guard passes on subsequent flips.
     * Also drops the per-block shape cache: shapes are keyed by leaf without a param dimension
     * and fullLayout never populates this cache, so any entries predate this param cycle and would
     * poison later flips once the rebound hash lets the R6 guard pass. Pure memo loss.
     *
     * **[persist] 的判据是「参数周期是否稳定」，不是「谁在跑」**（紧急度与写盘归属是两根轴，
     * 见 `线程调度原则.md` §0）。预览路径参数每 16ms 一换，写下的表下一帧就作废，纯写放大 ⇒ false；
     * 关面板/尺寸稳定那一刻，这张表就是本参数周期的正典 ⇒ true。
     *
     * 小章**没有**后台正典可接手：它不建临时会话 ⇒ 没有 B1；B2 又按 skip-fresh（内存表新鲜）
     * 直接跳过。所以稳定点不写，磁盘就停在上一个指纹，且没人补（代价是重开书这一章重排一次）。
     */
    private fun rebindSmallTable(
        unit: ChapterUnit,
        layout: BookLayout,
        slices: List<PageSlice>,
        paramHash: Long,
        persist: Boolean,
    ) {
        unit.blockShapeCache = null
        if (layout.lineCount <= 0) {
            noteZeroPageChapter(unit.chapterIndex, paramHash)
            return
        }
        if (slices.isEmpty() || slices[0].blockStart < 0) return
        val table = ChapterPaginationTable.fromSlices(
            chapterIndex = unit.chapterIndex,
            paramHash = paramHash,
            slices = slices,
            totalBlocks = slices.maxOf { it.blockEndExclusive },
            totalChars = slices.last().charEnd,
            contentRev = chapterContentRev(unit.chapterIndex),
        )
        unit.bindPaginationTable(table)
        if (!persist) return
        // 完成门（同 [finishCanonicalBackground] P1f）：晚一步的参数变更会让这张表作废，不写。
        if (paramHash != currentParamHash()) {
            Logger.w(logTag, "small-table write skipped (param moved on) ch=${unit.chapterIndex}")
            return
        }
        val cache = cacheStore() ?: return
        if (bookId < 0) return
        // 修订没重放上（树还是原文）：页界按原文排的，不许落表（见 revisionSpaceMissing）。
        if (revisionSpaceMissing(unit.chapterIndex)) {
            Logger.w(logTag, "small-table write skipped (revision space missing) ch=${unit.chapterIndex}")
            return
        }
        val file = cache.file("book_$bookId", unit.chapterIndex, paramHash, table.contentRev)
        runCatching { writePaginationTable(cache, table, file) }
            .onFailure { Logger.e(logTag, "small-table write FAIL ch=${unit.chapterIndex} ${it.message}") }
        Logger.w(logTag, "layout ${ctx(unit)} SMALL-TABLE-WRITE pages=${table.totalPages} totalChars=${table.totalChars}")
    }

    /**
     * R4 (S1): preview-period light relayout — current chapter only. Same product as
     *  [prepareRelayout] for the anchor chapter, but touches nothing else: no epoch bump, no
     *  preflight void, no other-chapter invalidation, no B2. The panel-close / commit-settle path
     *  still goes through [prepareRelayout] + whole-book scan (S2). B1 dispatch inside
     *  [startAnchorStream] is unchanged (defer-gated as before). Callers are sequential
     *  (throttled loops), so no P7 stale check is needed — session supersede via tempBirth covers overlap.
     */
    suspend fun prepareRelayoutLight(chapter: Int, anchorChar: Int): ReflowResult? {
        clearFlipDir("param-preview")
        val unit = unitAt(chapter) ?: return null
        val markup = unit.markup ?: return null   // 无 markup：无事可做，副作用全免
        bindChapterFor(unit)
        activeChapter = chapter
        // 整形前先备字体（同 prepareRelayout；新字体预览依赖池跟进）。
        (layouter as? BoxChapterLayouter)?.let { bc ->
            onDemandFonts(fontDemandFor(unit, bc))
            onBookFonts(bookFontsFor(chapter))
        }
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val t0 = platformNowMs()
        Logger.w(logTag, "relayout-light ch=$chapter anchorChar=$anchorChar start")
        return runCatching {
            val bc = layouter as? BoxChapterLayouter
            if (bc != null) {
                val paramHash = LayoutParamKey.fromProfile(profile, contentWidth, contentHeight).hash()
                val light = bc.prepareLight(
                    markup, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
                    onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) },
                    href = chapterHrefOf(unit),
                    // 批注嵌入：锚点与页首都是展示空间（方案 §3.4）。
                    notes = notesForLayout(chapter),
                    toRendered = { noteAnchorOf(chapter, it) },
                )
                val tLight = platformNowMs()
                if (light.totalBlocks > SMALL_CHAPTER_BLOCKS) {
                    startAnchorStream(unit, anchorChar, light, bc, paramHash, contentWidth, contentHeight, headLift = false)
                    val tAnchor = platformNowMs()
                    val page = unit.inProgress?.currentSlice ?: return@runCatching null
                    Logger.w(logTag, "relayout-light ch=$chapter LARGE-ANCHOR prepareLight=${tLight - t0}ms anchorShape=${tAnchor - tLight}ms total=${platformNowMs() - t0}ms blocks=${light.totalBlocks}")
                    ReflowResult(chapter, null, emptyList(), page)
                } else {
                    val prep = prepareFor(unit, bc, markup, contentWidth, contentHeight, paramHash)
                    val product = bc.fullLayout(prep, profile, contentWidth, contentHeight)
                        ?: return@runCatching null
                    val slice = anchoredDiskPage(product.layout, product.slices, anchorChar)
                        ?: return@runCatching null
                    Logger.w(logTag, "relayout-light ch=$chapter SMALL-FULL prepareLight=${tLight - t0}ms fullLayout=${platformNowMs() - tLight}ms total=${platformNowMs() - t0}ms blocks=${light.totalBlocks}")
                    // R5: small chapters never enter the temp path, so rebind a fresh in-memory
                    // table here so the R6 guard passes on the next flip. No disk write: this is
                    // the drag-preview path and the params are still moving (see [rebindSmallTable]).
                    rebindSmallTable(unit, product.layout, product.slices, paramHash, persist = false)
                    ReflowResult(chapter, product.layout, product.slices, slice)
                }
            } else {
                val product = layouter.layout(markup, unit.cssBundle, profile, contentWidth, contentHeight)
                    ?: return@runCatching null
                // 非 Box 排版器同样是整章全量产物：落位取磁盘表里含锚点的那一页（同短章口径）。
                val slice = anchoredDiskPage(product.layout, product.slices, anchorChar)
                    ?: return@runCatching null
                ReflowResult(chapter, product.layout, product.slices, slice)
            }
        }.onFailure { Logger.e(logTag, "relayout-light FAIL ch=$chapter anchorChar=$anchorChar ${it.message}") }.getOrNull()
    }

    /**
     * Relayout after a settings change, keeping the position (a **no-flicker** variant):
     *  - clears layout caches only for **other** chapters, keeping the current chapter's old
     *    layout -> the page being shown stays drawable during relayout, no blank screen;
     *  - computes the current chapter's new layout on a background thread with the new [profile]
     *    and returns the product to be bound;
     *  - the caller atomically replaces it on the **main thread** via [ChapterUnit.bind] + setPage,
     *    so the old page stays visible until the new page is ready.
     */
    suspend fun prepareRelayout(chapter: Int, anchorChar: Int): ReflowResult? {
        clearFlipDir("param-change")
        val unit = unitAt(chapter) ?: return null
        val markup = unit.markup ?: return null   // 无 markup：无事可做，副作用全免
        // 调参同样第一优先：epoch 已 bump 使在途 B2 过期（执行后丢弃），此处再主动砍掉，
        // 免得它们排完整章才丢（纯浪费 CPU/内存峰值）。落位章的新 B1 与尾部分派不受影响。
        preemptForNavigation()
        layoutEpoch++
        val myEpoch = layoutEpoch
        activeChapter = chapter
        voidPreflight()
        bindChapterFor(unit)
        // 整形前先备字体（同 ensureChapterLayout；本函数产物必重建，无需作废）。
        (layouter as? BoxChapterLayouter)?.let { bc ->
            onDemandFonts(fontDemandFor(unit, bc))
            onBookFonts(bookFontsFor(chapter))
        }
        for ((i, u) in chapters.withIndex()) if (i != chapter) u.invalidateLayout()
        // The current chapter's layout is NOT invalidated here — the anchor path swaps only
        // tempRenderLayout (independent of unit.layout), so the page in view never flashes blank.
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val t0 = platformNowMs()
        Logger.w(logTag, "relayout ch=$chapter anchorChar=$anchorChar start")
        return runCatching {
            val bc = layouter as? BoxChapterLayouter
            if (bc != null) {
                val paramHash = LayoutParamKey.fromProfile(profile, contentWidth, contentHeight).hash()
                val light = bc.prepareLight(
                    markup, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
                    onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) },
                    href = chapterHrefOf(unit),
                    // 批注嵌入：锚点与页首都是展示空间（方案 §3.4）。
                    notes = notesForLayout(chapter),
                    toRendered = { noteAnchorOf(chapter, it) },
                )
                val tLight = platformNowMs()
                if (light.totalBlocks > SMALL_CHAPTER_BLOCKS) {
                    // Large chapter (or any chapter above the threshold): anchor-anchored immediate
                    // relayout, never a foreground full-chapter shape. An anchor page (top = the line
                    // containing anchorChar) is shaped synchronously for instant feedback while the
                    // background canonical continues the new-hash line-level pagination and persists it.
                    // This path does NOT write a pagination table (writes belong to background canonical
                    // only, per S5 §3.5).
                    val tA0 = platformNowMs()
                    // P7 — pure-CPU abandon point BEFORE the anchor shaping: if a newer relayout cycle
                    // (its own layoutEpoch bump) superseded this one while prepareLight ran, the anchor
                    // shape that follows is 350–550ms of non-interruptible pure CPU. Skip the whole
                    // stale segment — the newer cycle owns the anchor stream.
                    if (myEpoch != layoutEpoch) {
                        Logger.w(logTag, "relayout ch=$chapter stale (epoch $myEpoch != $layoutEpoch), skip anchor shape")
                        return@runCatching null
                    }
                    startAnchorStream(unit, anchorChar, light, bc, paramHash, contentWidth, contentHeight, headLift = false)
                    val tAnchor = platformNowMs()
                    val page = unit.inProgress?.currentSlice ?: return@runCatching null
                    Logger.w(logTag, "relayout ch=$chapter LARGE-ANCHOR prepareLight=${tLight - t0}ms anchorShape=${tAnchor - tA0}ms total=${platformNowMs() - t0}ms blocks=${light.totalBlocks}")
                    ReflowResult(chapter, null, emptyList(), page)
                } else {
                    // Small chapter: full line-level relayout; the settled path (panel close /
                    // viewport settled) is the canonical table for this param cycle, so persist it
                    // — nothing in the background will do it for a small chapter (no temp session ⇒
                    // no B1, and B2 skip-fresh returns early on a fresh in-memory table).
                    val prep = prepareFor(unit, bc, markup, contentWidth, contentHeight, paramHash)
                    val product = bc.fullLayout(prep, profile, contentWidth, contentHeight)
                        ?: return@runCatching null
                    val slice = anchoredDiskPage(product.layout, product.slices, anchorChar)
                        ?: return@runCatching null
                    Logger.w(logTag, "relayout ch=$chapter SMALL-FULL prepareLight=${tLight - t0}ms fullLayout=${platformNowMs() - tLight}ms total=${platformNowMs() - t0}ms blocks=${light.totalBlocks}")
                    // R5: same in-memory table rebind as the light path, but this is the settled
                    // param cycle ⇒ persist it (see [rebindSmallTable]).
                    rebindSmallTable(unit, product.layout, product.slices, paramHash, persist = true)
                    ReflowResult(chapter, product.layout, product.slices, slice)
                }
            } else {
                val product = layouter.layout(markup, unit.cssBundle, profile, contentWidth, contentHeight)
                    ?: return@runCatching null
                // 非 Box 排版器同样是整章全量产物：落位取磁盘表里含锚点的那一页（同短章口径）。
                val slice = anchoredDiskPage(product.layout, product.slices, anchorChar)
                    ?: return@runCatching null
                ReflowResult(chapter, product.layout, product.slices, slice)
            }
        }.onFailure { Logger.e(logTag, "relayout FAIL ch=$chapter anchorChar=$anchorChar epoch=$myEpoch ${it.message}") }.getOrNull()
    }

    /**
     * Panel-close finalization when a typography-affecting settings change actually happened:
     * relayout the whole book on the dedicated [canonicalDispatcher] (single thread, off the
     * foreground pool):
     *  1. current chapter FIRST — its new layout is computed via [prepareRelayout] (which keeps the
     *     old drawable layout bound until the caller atomically replaces it, so no blank page), and
     *     returned for the caller to bind on the main thread;
     *  2. then every other chapter full pre-layout. Incremental temp pagination cuts on block
     *     boundaries while the canonical pass cuts on lines, so the current chapter STILL needs its
     *     full pass afterwards — the two pageings differ.
     *
     * Returns the current chapter's relayout product (layout + slices + page) for the UI to bind on
     * the main thread — unlike the old `PageSlice` return, it must NOT be thrown away, or the unit is
     * left with no layout and the page renders blank.
     */
    suspend fun finalizeRelayoutAll(currentChapter: Int, anchorChar: Int): ReflowResult? {
        // The current chapter's old layout is intentionally NOT invalidated here: prepareRelayout keeps
        // it bound (it is the drawable page in view) and swaps in the fresh product when the caller
        // binds on the main thread. Other chapters get invalidated by prepareRelayout itself.
        val result = prepareRelayout(currentChapter, anchorChar)
        // 版式参数真正变化导致全局失效时，清全书旧磁盘分页表（统一收口：门控
        // 已保证指纹真变，守卫恒过；同指纹历史表保留，B2 逐章重写新指纹表）。
        cleanStaleDiskTables()
        // The wrap-up routes through the same epoch-ized B2 dispatch used by the params-settled point.
        requestWholeBookRelayout()
        return result
    }

    /** B2 trigger (P2): re-run the whole-book remaining-chapter scan with the CURRENT params. No-op when
     *  nothing changed since the last dispatch (epochs equal — no churn during a slider drag), when the
     *  canonical pass is deferred ([deferCanonical], settings panel open), or without a box layouter.
     *  P0 spike: the pass is a set of per-chapter pool tasks (was: one coroutine looping chapters on the
     *  single canonical thread); same-key submit replaces twins, order preserved FIFO within priority.
     *  R7: [force] bypasses the epoch dedup (B1-preempt relaunch); the dedup stamp is still refreshed. */
    fun requestWholeBookRelayout(force: Boolean = false) {
        val epoch = layoutEpoch
        if (!force && epoch <= lastDispatchEpoch) return
        if (canonicalDeferred) return
        // 开书闸门：整书章扫描是最低档的投机活，绝不能和锚页抢 `layoutMutex`（总则 §第一优先级）。
        // 记账后返回；[releaseOpenGate] 在锚页排完时补派。放在 deferCanonical 之后：面板开着
        // 的时候本来就不扫整书，没必要记账。
        if (openAnchorGate) {
            openGateWantsB2 = true
            Logger.w(logTag, "B2 deferred by open gate epoch=$epoch")
            return
        }
        val bc = layouter as? BoxChapterLayouter ?: return
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val paramHash = LayoutParamKey.fromProfile(profile, contentWidth, contentHeight).hash()
        lastDispatchEpoch = epoch
        val current = activeChapter
        // R7: B2 scans strict absolute-distance interleave from the active chapter, so a
        // flip-out-of-bounds into a nearby chapter lands on an already-laid-out one. Pure
        // function; correctness never depends on it (every non-current chapter still completes
        // its full pass + persist).
        val order = remainingScanOrder(current)
        // 派发**静默合并**：整书 B2 是第三优先级的最低档，一次拖窗/连点会连来好几趟请求，
        // 每趟都立刻撒 24 个整章任务 ⇒ 满槽后台把第一优先级的锚页重排挤到 0.5–1.9 秒
        // （真机日志：拖窗期每 1 秒就有一趟 B2 起跑，锚页重排全程在等锁）。故请求只登记，
        // 等**最后一次**请求之后静默 [B2_DISPATCH_QUIET_MS] 再真派；期间来的新请求直接
        // 取消旧计时（几何/参数又变了，上一趟已经没意义）。任务体里的 skip-fresh 挡执行，
        // 这里挡派发——两件事不重样。
        b2DispatchJob?.cancel()
        b2DispatchJob = bgScope.launch {
            delay(B2_DISPATCH_QUIET_MS)
            if (layoutEpoch != epoch) return@launch
            if (canonicalDeferred) {
                // 这一趟从未起跑：面板/视口手势把后台压住了。缺章不会自己回来，记账等
                // [resumeDeferredPageCounts]（关面板 / 结束手势）补派。
                pageCountRepairWanted = true
                Logger.w(logTag, "whole-book B2 deferred by canonical gate epoch=$epoch")
                return@launch
            }
            Logger.w(logTag, "whole-book B2 start epoch=$epoch paramHash=$paramHash skipCh=$current order=${order.take(8)}…")
            var submitted = 0
            for (i in order) {
                if (i == current) continue // B1 owns the active chapter's canonical pass
                scheduler.submit(TaskScheduler.Task(
                    key = scanKey(i),
                    priority = TaskScheduler.PRIO_B2_CHAPTER,
                    block = { b2ChapterTask(i, bc, contentWidth, contentHeight, paramHash) },
                ))
                submitted++
            }
            // P1a: pass-completion visibility (the producer rewrite dropped the old done-log).
            // Best-effort: a newer dispatch superseding this pass silences it.
            scheduler.awaitIdle()
            // 补派轮次：整章任务在首个挂起点被前台抢占（`cancelLowerThan` / `cancelForRaster`
            // 会把 B2 任务从 running 里 cancel）时，同一 epoch 不会再派它 —— 这一章就永远拿不到
            // 页数（762 章实测每趟稳定缺 1 章，先后是 ch426、ch348），全书页码前缀从此断掉。
            //
            // 判据只看**页数是否已知**（[chapterPageCountAt]，含页数清单），不是「内存里有没有表」：
            // 表和页数是两件事——表会被 [evictFarChapters] 丢掉引用、也可能被清缓存删掉，
            // 拿表当判据会把「已经算过、只是表不在了」的章当成缺章，一趟补派就变成重跑整本书。
            // 冷却 [B2_RETRY_COOLDOWN_MS]：整批任务被一次跳章/翻页清空时，立刻重派只会马上再被
            // 清一次（真机 13:19:40 一次 jump 清掉 526 章）；等读者停手、池子真空之后再补。
            // 有界：[B2_RETRY_ROUNDS] 轮，之后放手，交给下一次派发（开书 / 调参 / B1 看门狗）。
            var round = 0
            while (layoutEpoch == epoch && !canonicalDeferred) {
                val missingNow = b2MissingPageCounts(current, paramHash)
                if (missingNow.isEmpty()) break
                if (round >= B2_RETRY_ROUNDS) {
                    Logger.w(logTag, "whole-book B2 give up epoch=$epoch rounds=$round missing=${missingNow.size}")
                    break
                }
                delay(B2_RETRY_COOLDOWN_MS)
                if (layoutEpoch != epoch || canonicalDeferred) break
                val missing = b2MissingPageCounts(current, paramHash).toHashSet()
                if (missing.isEmpty()) break
                // 仍按章距交错次序补派（离锚页近的先齐），不是按章号。
                val rescan = order.filter { it in missing }
                if (rescan.isEmpty()) break
                round++
                Logger.w(logTag, "whole-book B2 retry round=$round epoch=$epoch missing=${rescan.size} ch=${rescan.take(8)}…")
                for (i in rescan) {
                    scheduler.submit(TaskScheduler.Task(
                        key = scanKey(i),
                        priority = TaskScheduler.PRIO_B2_CHAPTER,
                        block = { b2ChapterTask(i, bc, contentWidth, contentHeight, paramHash) },
                    ))
                    submitted++
                }
                scheduler.awaitIdle()
            }
            if (layoutEpoch == epoch) {
                // 有界轮次用完了仍缺：本 epoch 内 requestWholeBookRelayout 已被 lastDispatchEpoch
                // 挡回，没有第二次自然派发。挂真空看门狗补完，别让页码永久停在缺的第一章。
                if (b2MissingPageCounts(
                        if (displayedChapter >= 0) displayedChapter else current,
                        paramHash,
                    ).isNotEmpty()
                ) {
                    onPageCountsIncomplete("b2-exhausted")
                }
                Logger.w(logTag, "whole-book B2 pass drained epoch=$epoch submitted=$submitted rounds=$round")
                logMemoryBreakdown("b2-drained")
            }
        }
    }

    /**
     * 远章解析态驱逐（内存有界）：只保留落位章附近窗口，之外只留表（翻页的全部所需）。
     * markup/DOM/派生结构对远章是纯常驻（965 章即上百 MB），落位经 ensure 重建
     * （markup 重解析、结构重算，均幂等；磁盘命中章节只塑目标页）。
     * 跳过落位章与 live 会话章；B2 尾与落位尾各扫一次（O(chapters) 纯字段检查）。
     * 窗口 30 章 ≈ 数 MB 常驻；窗口外回翻付一次重解析（百 ms 级，远跳本就付排版费）。
     *
     * keep 默认取 [displayedChapter]（读者眼前那一章），**不是** [activeChapter]：后者只在开书/
     * 调参时写，翻页不动，读远之后按它清就是把正在显示的那一章清掉（整页空白，见字段注释）。
     * 循环里另按 [displayedChapter] / [keep] 双保险无条件跳过——调用方传错 keep 也不会清到眼前章。
     */
    private suspend fun evictFarChapters(
        keep: Int = if (displayedChapter >= 0) displayedChapter else activeChapter,
        window: Int = 30,
    ) {
        // keep 显式传落位章：跨章 sweep/跳转过程中 active 还是旧值，按 active 清会把刚建好的
        // 目标章毒死。B2 尾传默认（= 眼前章）；导航落位传 landed。
        // 与塑形侧同锁序（layoutMutex → structure 锁）：prepareLight 把整段 check-build-read
        // 包在 structure 锁里，清扫逐章同锁重置，无撕裂；从不反向持锁，无死锁。
        // 字段读写本身对并发读者 benign（引用原子 + 旧对象存活），锁只保 check-then-use 窗口
        // （如 buildLayout 的 markup 非空断言）与结构组的原子性。
        layoutMutex.withLock {
            for ((i, u) in chapters.withIndex()) {
                if (i == keep) continue
                // 眼前那一章永远不驱逐：它的版式就是屏幕上那一页的唯一绘制源，清掉即整页空白。
                if (i == displayedChapter) continue
                // 窗口内保留（回翻即时），之外才驱逐 —— 条件反了就是清近留远。
                val dist = if (i >= keep) i - keep else keep - i
                if (dist <= window) continue
                if (u.inProgress != null || u.tempBirth != null) continue
                u.structureCache.lock.withLock { u.evictParsedState() }
                // 驱逐的章没人看，重排期借来的旧帧也一起放掉（不随章常驻）。
                u.clearHeldDrawFrame()
            }
        }
    }

    /**
     * 常驻内存盘点（诊断常驻，不进热路径）：B2 落定后记一笔，定位堆增长来自哪一类常驻
     * （markup DOM / structure / layout / pageCache / table），再决定驱逐哪一层。
     * 只计数不估字节（节点数×经验值即可定级，精确称重走 hprof）。
     */
    private fun logMemoryBreakdown(why: String) {
        var withMarkup = 0
        var domNodes = 0L
        var withLayout = 0
        var withTable = 0
        var pageCacheEntries = 0
        var withStructure = 0
        for (u in chapters) {
            val m = u.markup
            if (m != null) {
                withMarkup++
                var n = 0
                fun walk(x: orilumn.reader.engine.html.MarkupElement) {
                    n++
                    for (c in x.children) walk(c)
                }
                walk(m)
                domNodes += n
            }
            if (u.layout != null) withLayout++
            if (u.paginationTable != null) withTable++
            pageCacheEntries += u.pageCache.size
            if (u.structureCache.key != Long.MIN_VALUE) withStructure++
        }
        Logger.w(logTag, "MEM $why chapters=${chapters.size} markup=$withMarkup domNodes=$domNodes " +
            "layouts=$withLayout tables=$withTable pageCacheEntries=$pageCacheEntries structured=$withStructure")
    }

    /** One B2 chapter pass (P0: was one loop iteration inside the whole-book coroutine; P2.1: also
     *  the body the prev-chapter second-priority bump reuses under B2's own key).
     *  Skip checks re-run at execution (state moves between dispatch and run). No quiet gate —
     *  R18 doctrine as ratified: a flip PREEMPTS this work ([notifyFlip]) rather than waiting it
     *  out, so the gate would only add latency (原则文档 §6: quiet 门删除，抢占代替等待). */
    private suspend fun b2ChapterTask(
        index: Int,
        bc: BoxChapterLayouter,
        contentW: Int,
        contentH: Int,
        paramHash: Long,
    ) {
        val u = unitAt(index) ?: return
        if (u.inProgress != null) return // a live temp session owns that chapter
        // R7: the disk table itself is the done-registry — a fresh table means this chapter
        // already completed under these params; shaping it again is pure waste.
        //
        // 但仍要把页数**记进快照**：这张表可能是别的路径绑上来的（prewarm / 上一次控制器留下的
        // unit），它的文件也可能早被清缓存删掉了。不记就等于给全书页码前缀留一个永久缺口
        // ——真机见过整整一章（762 章里的一章）因此从快照里消失。
        u.paginationTable?.takeIf { it.paramHash == paramHash }?.let { table ->
            // 补齐存档：内存表新鲜，但盘上可能没有可读文件——小章的稳定点重排现在会写盘（见
            // [rebindSmallTable]），可写盘失败、进程在写到一半时被杀、或旧版本留下的内存表都只
            // 活在内存里，而**没有任何后台路径会替它们补**（B2 一看见新鲜表就 return，B1 不服务
            // 小章）。这里顺手写一次，代价是一次几十字节的 IO；不补，下次开书这一章就要整章重排。
            val diskPages = runCatching {
                cacheStore()?.readPageCount("book_$bookId", index, paramHash, chapterContentRev(index))
            }.getOrNull()
            if (diskPages == null && !revisionSpaceMissing(index)) {
                val cache = cacheStore()
                if (cache != null && bookId >= 0) {
                    val file = cache.file("book_$bookId", index, paramHash, table.contentRev)
                    runCatching { writePaginationTable(cache, table, file) }
                        .onSuccess { Logger.w(logTag, "layout ${ctx(u)} FULL-PRELIM-BACKFILL pages=${table.totalPages}") }
                        .onFailure { Logger.e(logTag, "full prelim backfill WRITE FAIL ch=$index ${it.message}") }
                }
            }
            notePageCountKnown(index, paramHash, table.totalPages)
            return
        }
        // 磁盘表同样算「已排过」：开书时内存里只有落位章附近才绑表，远章一律没有内存表，
        // 不查盘就会把整本书重新排一遍（762 章实测每趟 40–80 秒后台满负荷，表内容一字不变）。
        // 只读 40 字节表头，判据与 `read` 同源（构建号 / 引擎几何 / 章号 / 参数指纹），
        // 换参数、换构建、坏表被清之后自然不命中，该重排的仍然重排。
        val diskPages = runCatching {
            cacheStore()?.readPageCount("book_$bookId", index, paramHash, chapterContentRev(index))
        }.getOrNull()
        if (diskPages != null) {
            notePageCountKnown(index, paramHash, diskPages)
            return
        }
        // R7: bodies parse lazily — an unparsed chapter has no markup to shape. Parse here.
        // (Parse itself carries no checkpoint: a task cancelled mid-parse drains it, then the
        // suspend checkpoint below aborts before shaping a whole chapter for nothing.)
        if (u.markup == null) ensureMarkup(index)
        currentCoroutineContext().ensureActive()
        val ctx = currentCoroutineContext()
        try {
            fullLayoutAndPersist(u, bc, contentW, contentH, paramHash) { ctx.ensureActive() }
        } catch (e: CancellationException) {
            // 取消**必须冒泡**，不能当成「本章已排完」吞掉：同 epoch 不会再派这一章（派发只按
            // epoch 去重），吞掉就是给页数清单留一个永久缺口。留一行痕，方便对账补派轮次。
            Logger.w(logTag, "whole-book ch=${u.chapterIndex} CANCEL (preempted before pass done)")
            throw e
        } catch (e: Exception) {
            Logger.e(logTag, "whole-book ch=${u.chapterIndex} FAIL ${e.message}")
        }
        // 本章落定（无论成败）后清扫远章：B2 自己就是堆积源，清扫频率与 B2 同步最省事。
        evictFarChapters()
    }

    /**
     * B2 补派扫描：本参数下**页数还未知**的章，就是这一趟漏掉的章。
     *
     * 判据是 [chapterPageCountAt]（内存表 / 正典切片 / 页数清单任一已知即可），**不是**「内存里
     * 有没有表」：表只是页数的来源之一，[evictFarChapters] 就会让表离开内存，
     * 而页数仍留在清单里。拿表当判据会把「算过但表不在了」的章误判成缺章，补派立刻退化成
     * 重跑整本书（真机一次补派 526 章）。
     *
     * 眼前章（B1 管）、活着的临时会话章（会话自己管）不抢。
     */
    private fun b2MissingPageCounts(current: Int, hash: Long): List<Int> {
        val missing = ArrayList<Int>()
        for (u in chapters) {
            val i = u.chapterIndex
            if (i == current) continue
            if (u.inProgress != null) continue
            if (chapterPageCountAt(i, hash) != null) continue
            missing.add(i)
        }
        return missing
    }

    /**
     * 页数**定点**补排（第三优先级）：只把当前空间里页数还未知的章排一遍落盘。
     *
     * 什么时候会缺：切审阅视图、提交/撤销修订之后——那几章的章内容版本变了（[PageCountKey.rev]
     * 对不上），旧结论作废，而它们多半不在眼前、内存里也没有当前空间的表。缺一章全书页码就整体
     * 显不出来（[bookTotalPages] 不估），所以必须有人把它们补上；但**只补这几章**——整书那一趟是
     * 七百多章，读者不该为一次切换白等几百毫秒到几秒。
     *
     * 与 [requestWholeBookRelayout] 同档优先级（[TaskScheduler.PRIO_B2_CHAPTER]）、同一套跳过判据：
     * [b2ChapterTask] 先查内存表再读 40 字节表头，真有当前版本的表就只记页数、不重排。
     *
     * 派发同样**静默合并 + 有界补派**：切换/落位那一拍的前台抢占会把刚派出去的整章任务 cancel 掉
     * （真机 `whole-book ch=24 CANCEL`），立刻重派只会再被砍一次；等读者停手再派，缺的章才补得上。
     */
    private fun repairMissingPageCounts(reason: String) {
        // 面板开着（抑制后台 canonical）：此刻派出去的整章任务也会被抑制，记账等关面板补派
        // （[resumeDeferredPageCounts]）。审阅开关就在笔记面板里，切换时就撞上这条路。
        if (canonicalDeferred) {
            pageCountRepairWanted = true
            Logger.w(logTag, "page-count repair deferred by panel reason=$reason")
            return
        }
        // 开书闸门：锚页还在排，补页数是投机活，记账等 [releaseOpenGate] 补派。
        if (openAnchorGate) {
            openGateWantsB2 = true
            Logger.w(logTag, "page-count repair deferred by open gate reason=$reason")
            return
        }
        val bc = layouter as? BoxChapterLayouter ?: return
        val hash = currentParamHash()
        // 快照基线还没建立（这一版还没算过页码）：让看门狗先建立基线再补缺章，别在这里丢请求。
        if (diskPageCountsHash != hash) {
            onPageCountsIncomplete(reason)
            return
        }
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        // 后一次请求取代前一次：缺章集合由当前状态现算，旧的那趟再跑也只是同样的结论。
        pageCountRepairJob?.cancel()
        pageCountRepairJob = bgScope.launch {
            delay(PAGE_COUNT_REPAIR_QUIET_MS)
            var round = 0
            while (true) {
                // 补到一半面板又开 / 视口手势开始：这趟整章任务会被抑制，记账等解抑后补派。
                if (canonicalDeferred) {
                    pageCountRepairWanted = true
                    Logger.w(logTag, "page-count repair deferred by panel reason=$reason round=$round")
                    return@launch
                }
                // 参数换了：缺章集合与页数快照整体作废，交给新参数那一趟。
                if (diskPageCountsHash != hash) return@launch
                val current = if (displayedChapter >= 0) displayedChapter else activeChapter
                val missing = b2MissingPageCounts(current, hash)
                if (missing.isEmpty()) return@launch
                if (round >= PAGE_COUNT_REPAIR_ROUNDS) {
                    Logger.w(logTag, "page-count repair give up reason=$reason rounds=$round missing=${missing.size}")
                    // 有界轮次只兜「连续被抢」；仍缺就交给真空看门狗，绝不让页码永久停在半截。
                    onPageCountsIncomplete(reason)
                    return@launch
                }
                val keep = missing.toHashSet()
                val order = remainingScanOrder(current).filter { it in keep }
                if (order.isEmpty()) return@launch
                Logger.w(logTag, "page-count repair reason=$reason round=$round missing=${order.size} ch=${order.take(8)}…")
                for (i in order) {
                    scheduler.submit(TaskScheduler.Task(
                        key = scanKey(i),
                        priority = TaskScheduler.PRIO_B2_CHAPTER,
                        block = { b2ChapterTask(i, bc, contentWidth, contentHeight, hash) },
                    ))
                }
                scheduler.awaitIdle()
                round++
                if (round < PAGE_COUNT_REPAIR_ROUNDS) delay(B2_RETRY_COOLDOWN_MS)
            }
        }
    }

    /**
     * 页数仍缺时的统一收尾（B2 / 定点补排的有界轮次都用完之后调用）：面板或视口手势正在压
     * 后台就记账等解抑，否则挂真空续跑看门狗。
     */
    internal fun onPageCountsIncomplete(reason: String) {
        if (canonicalDeferred) {
            pageCountRepairWanted = true
            return
        }
        armPageCountIdleResume(reason)
    }

    /**
     * 页数缺口的**真空续跑看门狗**（原则 `docs/线程调度原则.md` §3.6「让位后还得能回来」）。
     *
     * 什么时候挂：整书 B2 与 [repairMissingPageCounts] 各自的有界补派轮次都用完而页数仍缺。
     * 这两条路都会被前台抢占（`cancelLowerThan` / `cancelForRaster` 把整章任务从队列或 running
     * 里清掉），而同一 `layoutEpoch` 内 [requestWholeBookRelayout] 又被 `lastDispatchEpoch` 挡回，
     * 于是没有补派路径。真机（vivo PA2353，3880 章）B2 于 00:31 放手、缺 3652 章，直到 01:05
     * 读者偶然开关一次面板才补上——页码前缀整段停在缺的第一章。
     *
     * 怎么挂：`submitWhenIdle`（**不在队列里**，抢占清不到）。队列真空 = 读者此刻没在等后台，
     * 把缺章按章距交错补一轮；仍缺就换新代号再挂。连续
     * [PAGE_COUNT_IDLE_RESUME_ATTEMPTS] 轮**一章都没补上、且期间没有前台抢占**才收手——那是
     * 真排版失败（坏章 / 解析异常），继续重试只是空转；只要还有进展就一直续，不受轮数限制。
     */
    private fun armPageCountIdleResume(reason: String) {
        val token = pageCountIdleResumeLock.withLock { ++pageCountIdleResumeSeq }
        armPageCountIdleResumeLoop(reason, token)
    }

    private fun armPageCountIdleResumeAlive(token: Long): Boolean =
        pageCountIdleResumeLock.withLock { pageCountIdleResumeSeq == token }

    private fun armPageCountIdleResumeLoop(reason: String, token: Long) {
        scheduler.submitWhenIdle {
            withContext(Dispatchers.Default) {
                if (!armPageCountIdleResumeAlive(token)) return@withContext
                // 面板 / 视口手势 / 开书闸门压着：记账，等对应的解抑钩子补派。
                if (canonicalDeferred) {
                    pageCountRepairWanted = true
                    Logger.w(logTag, "page-count idle resume deferred by panel reason=$reason")
                    return@withContext
                }
                if (openAnchorGate) {
                    openGateWantsB2 = true
                    Logger.w(logTag, "page-count idle resume deferred by open gate reason=$reason")
                    return@withContext
                }
                val bc = layouter as? BoxChapterLayouter ?: return@withContext
                val hash = currentParamHash()
                // 快照基线还没建立 / 已换代：先让整扫把盘上已有结论收进快照（同步建立基线，
                // 盘内逐章表头在后台补齐）。已经有表的章整章任务只会读表头记页数，不会重排。
                if (diskPageCountsHash != hash) ensureDiskPageCounts(hash)
                val current = if (displayedChapter >= 0) displayedChapter else activeChapter
                val missing = b2MissingPageCounts(current, hash)
                if (missing.isEmpty()) {
                    pageCountIdleResumeLock.withLock {
                        if (pageCountIdleResumeHash == hash) pageCountIdleResumeAttempts = 0
                    }
                    return@withContext
                }
                val attempts = pageCountIdleResumeLock.withLock {
                    if (pageCountIdleResumeHash != hash) {
                        pageCountIdleResumeHash = hash
                        pageCountIdleResumeAttempts = 0
                    }
                    pageCountIdleResumeAttempts
                }
                if (attempts >= PAGE_COUNT_IDLE_RESUME_ATTEMPTS) {
                    Logger.w(logTag, "page-count idle resume give up reason=$reason " +
                        "attempts=$attempts missing=${missing.size}")
                    return@withContext
                }
                val keep = missing.toHashSet()
                val order = remainingScanOrder(current).filter { it in keep }
                if (order.isEmpty()) return@withContext
                val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
                val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
                // 被抢占（队列或 running 被清）不算失败：只要期间发生过一次前台抢占，这一轮
                // 零进展也照常续挂，否则读者连翻几页就能把看门狗耗到收手，页码又停回半截。
                val preemptBefore = scheduler.preemptGeneration
                Logger.w(logTag, "page-count idle resume reason=$reason attempt=${attempts + 1} " +
                    "missing=${order.size} ch=${order.take(8)}…")
                for (i in order) {
                    scheduler.submit(TaskScheduler.Task(
                        key = scanKey(i),
                        priority = TaskScheduler.PRIO_B2_CHAPTER,
                        block = { b2ChapterTask(i, bc, contentWidth, contentHeight, hash) },
                    ))
                }
                scheduler.awaitIdle()
                if (!armPageCountIdleResumeAlive(token)) return@withContext
                val fixed = order.count { chapterPageCountAt(it, hash) != null }
                if (fixed > 0) {
                    pageCountIdleResumeLock.withLock { pageCountIdleResumeAttempts = 0 }
                } else if (scheduler.preemptGeneration == preemptBefore) {
                    pageCountIdleResumeLock.withLock { pageCountIdleResumeAttempts += 1 }
                }
                delay(B2_RETRY_COOLDOWN_MS)
                // 新一代看门狗只留一条：期间已有更新的挂单 ⇒ 本轮直接退场。
                if (!armPageCountIdleResumeAlive(token)) return@withContext
                val next = pageCountIdleResumeLock.withLock {
                    if (pageCountIdleResumeSeq != token) Long.MIN_VALUE else ++pageCountIdleResumeSeq
                }
                if (next != Long.MIN_VALUE) armPageCountIdleResumeLoop(reason, next)
            }
        }
    }

    /** P4: once a flip lands in [chapter], pre-warm BOTH neighbors (the chapters a next out-of-bounds
     *  flip can enter) on the background P track: **parse + light cascade only** — no shaping, no table.
     *  Each [ensureChapterLayout] on the flip thread skips its parse when this already ran, so a
     *  cross-chapter flip's `crossChapterLanding` parse leaves the critical path and the landing is
     *  served by the existing window/anchor shaping alone. Idempotent (already-prepped → no-op;
     *  in-flight same-chapter → dedup), keyed by paramHash, cancelled+voided on [prepareRelayout]. */
    private fun preflightNeighbors(chapter: Int) {
        preflightChapter(chapter - 1)
        preflightChapter(chapter + 1)
    }

    private fun preflightChapter(index: Int) {
        if (index == activeChapter) return // B1/anchor owns the active chapter's passes
        val unit = unitAt(index) ?: return
        bindChapterFor(unit)
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val paramHash = LayoutParamKey.fromProfile(profile, contentWidth, contentHeight).hash()
        if (preflightReadiness[index] == paramHash) return // already prepped under these params
        if (scheduler.runningKeys.contains("pre:$index")) return // same target in flight
        // P2.4: pool task (same-key replace dedups in-flight twins — was per-index job slot).
        scheduler.submit(TaskScheduler.Task(
            key = "pre:$index",
            priority = TaskScheduler.PRIO_PREWARM,
            block = {
                try {
                    ensureMarkup(index)
                    val bc = layouter as? BoxChapterLayouter
                    if (bc != null && unit.markup != null) {
                        bc.prepareLight(unit.markup!!, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight, onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) }, href = chapterHrefOf(unit))
                    }
                    preflightReadiness[index] = paramHash
                } catch (_: CancellationException) {
                    // superseded by a param change (voidPreflight) — expected, never a FAIL
                } catch (e: Exception) {
                    Logger.e(logTag, "preflight FAIL ch=$index ${e.message}")
                }
            },
        ))
    }

    /** P4 abandon/re-deploy: a new params cycle voids every preflight readiness record and cancels the
     *  in-flight slots (the light tree is structure-keyed so the next re-preflight re-uses it cheaply).
     *  P2.4: pool tasks at/below prewarm priority go through the scheduler (prewarm only — B2 at 30
     *  survives by priority). */
    private fun voidPreflight() {
        preflightReadiness.clear()
        scheduler.cancelLowerThan(TaskScheduler.PRIO_B2_CHAPTER)
    }

    /** P5 (track P): prewarm a book open with the NON-landing chapters, so early flips out of the
     *  landing chapter find parsed markup + light structure waiting.
     *  Parses [chapter]'s markup + light structure (idempotent; records [preflightReadiness] like P4)
     *  and — when the disk table for the CURRENT params already exists — binds it and pre-shapes the
     *  page range around [targetChar], promoting the table directly. Never shapes without a table.
     *  Defaults to the open point's saved position (`startChapter`/`startChar`; no progress → chapter 0),
     *  which [open] then skips (see below).
     *
     *  The LANDING chapter is always skipped ([activeChapter], set by [open]): open shapes it
     *  synchronously exactly once, so any background twin would be pure duplication + CPU contention
     *  on the critical path. Prewarm only ever serves non-landing chapters.
     *
     *  The bookshelf layer taps a book and calls this before the reader opens; switching books abandons
     *  the old book's prewarm because each book owns its controller (single per-book slot). Later
     *  params (font/行距/尺寸) invalidate the readiness and the shape via [prepareRelayout]'s void.
     *  P2.4: pool task under the shared `pre:<index>` key (dedups with neighbor preflights for the
     *  same chapter — the richer open body wins the replace). */
    fun prewarmForOpen(chapter: Int = -1, targetChar: Int = -1) {
        val books = chapters.size
        val index = (if (chapter >= 0) chapter else startChapter).coerceIn(0, books - 1)
        val char = if (targetChar >= 0) targetChar else startChar
        if (books == 0) return
        val unit = unitAt(index) ?: return
        if (index == activeChapter) return // B1/anchor owns the active chapter's passes
        scheduler.submit(TaskScheduler.Task(
            key = "pre:$index",
            priority = TaskScheduler.PRIO_PREWARM,
            block = { prewarmChapterBody(index, char) },
        ))
    }

    /** P2.4: open-prewarm body (extracted: early returns don't survive inline task lambdas). */
    private suspend fun prewarmChapterBody(index: Int, char: Int) {
        val unit = unitAt(index) ?: return
        bindChapterFor(unit)
        var c = char
        try {
            ensureMarkup(index)
            val bc = layouter as? BoxChapterLayouter ?: return
            if (unit.markup == null) return
                val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
                val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
                if (contentHeight <= 16) return // viewport not laid out yet — nothing meaningful to warm
                val paramHash = LayoutParamKey.fromProfile(profile, contentWidth, contentHeight).hash()
                val prepLight = bc.prepareLight(
                    unit.markup!!, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
                    onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) },
                    href = chapterHrefOf(unit),
                    // 预热的页窗口要按展示空间塑形（页表是展示空间）。
                    notes = notesForLayout(index),
                    toRendered = { noteAnchorOf(index, it) },
                )
                preflightReadiness[index] = paramHash
                // Disk table ready under the current params → bind + pre-shape the FIRST page window so
                // the first screen is served without re-parsing/re-paginating (P10 "promote the full
                // table directly"). Mirrors buildLayout's disk-hit branch (a fresh chapter has empty
                // pageSlices, so ensurePageRangeShaped alone would early-return).
                val cache = cacheStore()
                val cacheFile = if (cache != null && bookId >= 0) {
                    cache.file("book_$bookId", index, paramHash, chapterContentRev(index))
                } else null
                val cached = if (cache != null) {
                    cacheFile?.let { cache.read(it, chapterContentRev(index)) }
                } else null
                if (cached != null && unit.paginationTable == null) {
                    unit.bindPaginationTable(cached)
                    // 表可以绑（它是本章交接点的权威，且不改变当前显示）；但**窗口预塑 `bind(layout,
                    // slices)` 必须避开活着的临时会话**：派发时判过 `index == activeChapter`，可任务真正
                    // 执行时读者可能已经跳进本章（此时 `unit.inProgress != null`），在章内绑磁盘版式 =
                    // 总则 1 禁止的章内切换（显示不会变——渲染走临时版式——但 `pageSlices`/`laidOut` 会
                    // 变成另一份分页的，随后读表路径读到的是错位的页）。留在会话里，由进入路径按需塑。
                    if (unit.inProgress != null) {
                        Logger.w(logTag, "prewarm ch=$index bind table only (live temp session; skip window pre-shape)")
                        return
                    }
                    c = c.coerceIn(0, (cached.totalChars - 1).coerceAtLeast(0))
                    val startPage = pageIndexForChar(cached.pages, c)
                    val product = bc.incrementalLayoutForPage(
                        prepare = prepLight,
                        profile = profile,
                        contentW = contentWidth,
                        contentH = contentHeight,
                        table = cached,
                        targetPage = startPage,
                        pagesToShape = 1,
                        cache = unitShapeCache(unit),
                        prefillL2 = windowPrefillShapesFor(unit, cached),
                    )
                    unit.bind(product.layout, product.slices)
                    unit.shapedPageFrom = startPage
                    unit.shapedPageTo = (startPage + 1).coerceAtMost(cached.pages.size)
                    Logger.w(logTag, "prewarm ch=$index DISK-HIT pre-shaped pages=${product.slices.size} targetPage=$startPage")
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // superseded by a newer prewarm / param change — expected, never a FAIL
                // (scheduler surfaces it as `spike-task cancel`).
            } catch (e: Exception) {
                Logger.e(logTag, "prewarm FAIL ch=$index ${e.message}")
            }
    }

    /** Full line-level canonical pre-layout of a non-current chapter: shape the whole chapter,
     *  persist the line-level pagination table to disk, then DROP the product (B2 只算表、不驻留）。
     *
     *  B2 是整书后台扫描（调度池任务），964 章的书若每章都 `bindFull` 全量版式常驻，堆无限涨
     *  （万族之劫 256MB/512MB 连爆即此）。表（KB 级）+ markup/结构是翻页的全部所需：
     *  落位时 `buildLayout` 走磁盘命中，只塑目标页；`crossChapterLanding` 等读表路径先
     *  `ensureChapterLayout` 再读 slices，自愈。调用方仅 [b2ChapterTask]（前台路径另有
     *  bind，见 `buildLayout`/`finishCanonicalBackground`），故此处不判 live 版式。
     */
    private fun fullLayoutAndPersist(unit: ChapterUnit, bc: BoxChapterLayouter, contentW: Int, contentH: Int, paramHash: Long, checkpoint: () -> Unit = {}) {
        bindChapterFor(unit)
        val markup = unit.markup ?: return
        // 进函数先钉住内容版本：整章排完可能已经是几秒后，中途读者改了正文就不能落表（见下的判据）。
        val rev = chapterContentRev(unit.chapterIndex)
        val prep = prepareFor(unit, bc, markup, contentW, contentH, paramHash)
        // P1: chunk workers deleted (P13) — sequential canonical for all sizes.
        val product = bc.fullLayout(prep, profile, contentW, contentH, checkpoint) ?: return
        val slices = product.slices
        // P1f: completion gate (same as canonical-background above) — stale product dropped.
        if (paramHash != currentParamHash()) {
            Logger.w(logTag, "layout ${ctx(unit)} FULL-PRELIM-STALE-DROP ch=${unit.chapterIndex}")
            return
        }
        // 正文改过（内容版本换了）：这一份是上一份文字排的，字符偏移全错，落表即毒。
        if (rev != chapterContentRev(unit.chapterIndex)) {
            Logger.w(logTag, "layout ${ctx(unit)} FULL-PRELIM-CONTENT-STALE-DROP ch=${unit.chapterIndex} " +
                "rev=$rev->${chapterContentRev(unit.chapterIndex)}")
            return
        }
        // 空章（纯封面页/全空白）不落表，但页数是已知的 0 —— 全书页码要靠它凑齐。
        // 排版后零行（含 CSS 隐藏的导航页）同样按 0 页计：Paginator 仍给一空页用于落位，
        // 但那张占位空页不占全书页码。
        val zeroPage = product.layout.lineCount <= 0
        if (zeroPage || slices.isEmpty()) noteZeroPageChapter(unit.chapterIndex, paramHash)
        val cache = cacheStore()
        val cacheFile = if (cache != null && bookId >= 0) {
            cache.file("book_$bookId", unit.chapterIndex, paramHash, rev)
        } else null
        if (cache != null && cacheFile != null && !zeroPage && slices.isNotEmpty() && slices[0].blockStart >= 0 &&
            !revisionSpaceMissing(unit.chapterIndex)
        ) {
            val table = ChapterPaginationTable.fromSlices(
                chapterIndex = unit.chapterIndex,
                paramHash = paramHash,
                slices = slices,
                totalBlocks = slices.maxOf { it.blockEndExclusive },
                totalChars = slices.last().charEnd,
                contentRev = rev,
            )
            runCatching { writePaginationTable(cache, table, cacheFile) }
                .onFailure { Logger.e(logTag, "full prelim WRITE FAIL ch=${unit.chapterIndex} ${it.message}") }
            unit.bindPaginationTable(table)
            Logger.w(logTag, "layout ${ctx(unit)} FULL-PRELIM pages=${table.totalPages} blocks=${slices.maxOf { it.blockEndExclusive }}")
            // 全书页码：B2 每扫完一章就多一个已知页数，全书总数随之逼近「齐」。
            notePageCountKnown(unit.chapterIndex, paramHash, table.totalPages)
            // 目录页码：本章页表与正文标记都在内存，顺手把本章目录行的落页算好落盘。
            refreshTocPagesForChapter(unit.chapterIndex, paramHash)
            // 不在每章写入后清空全书缓存：B2 是逐章后台计算，整本清空会破坏其他章尚未写入的新表
            // 只在参数变化等全局失效时机清理（如 finalizeRelayoutAll 后由调用方决定，或通过 sweepStale/trim 处理）
        }
        // R4: the heavy path never populates the shared per-block shape cache (it shapes via
        // shapeLeaf into locals), so any entries here predate this param cycle — or, if same-cycle,
        // are pure memo. Dropping is always safe; keeping risks stale-metric reuse on later flips.
        unit.blockShapeCache = null
        // B2 不 bind 版式产物：表已落盘+绑定，产物出函数即释放。常驻即全书堆爆炸（见本函数 KDoc）。
        // 翻页落位经 buildLayout 磁盘命中重塑目标页； laidOut 保持 false，ensure 路径自愈。
    }

    /**
     * Landing page for a **settings change / rotation** on a chapter that owns no temp session
     * (short chapter, or a non-Box layouter): the disk-table page that **contains the anchor**
     * (总则 §2「刷新显示当前锚点所在页面」). Pure rule lives in
     * [orilumn.reader.engine.paging.anchoredDiskPage] (gap/empty-line total, better unit-testable
     * in `common`); see there for why "nearest page head" is wrong and why the old scan could land
     * on the chapter's last page.
     */
    private fun anchoredDiskPage(
        layout: orilumn.reader.engine.paging.BookLayout,
        slices: List<PageSlice>,
        anchorChar: Int,
    ): PageSlice? = orilumn.reader.engine.paging.anchoredDiskPage(layout, slices, anchorChar)

    /**
     * A page starting at line [startLine], filling down to [contentH] (char-continuous tiling).
     * Rendered by the whole-chapter layout with the page's first line at the top.
     */
    private fun forwardPageFrom(layout: orilumn.reader.engine.paging.BookLayout, startLine: Int, contentH: Int): PageSlice? {
        val n = layout.lineCount
        if (n <= 0 || contentH <= 0 || startLine < 0 || startLine >= n) return null
        // 帧几何与 `Paginator.fillWholeLines` 同源（页首/页尾块装饰占页内空间）。
        val base = layout.getPageFrameTop(startLine)
        var end = startLine
        while (end < n && layout.getPageFrameBottom(end) - base <= contentH) end++
        if (end == startLine) end = startLine + 1
        val cs = layout.getLineStart(startLine)
        val ce = if (end < n) layout.getLineStart(end) else layout.length
        check(ce >= cs) { "forwardPageFrom inverted startLine=$startLine cs=$cs ce=$ce lines=$n" }
        return PageSlice(cs, ce, startLine, end, PageSlice.Kind.TEXT, -1, -1)
    }

    /**
     * The fullest page that ends exactly at line [endExclusive] (so the previous page always ends at
     * the current page's first line — no falling into the middle of a standard page). Near the chapter
     * head this naturally makes the title its own (possibly short) page; a return to line 0 keeps the
     * anchor at the head.
     */
    private fun backwardPageTo(layout: orilumn.reader.engine.paging.BookLayout, endExclusive: Int, contentH: Int): PageSlice? {
        if (endExclusive <= 0) return null
        val n = layout.lineCount
        if (n <= 0 || contentH <= 0) return null
        val e = endExclusive.coerceAtMost(n)
        var start = e - 1
        // 反向填充同样走帧几何：页尾钉死在行 [e-1]，问「再往上含一行 [start-1] 还装得下吗」。
        while (start > 0 && layout.getPageFrameBottom(e - 1) - layout.getPageFrameTop(start - 1) <= contentH) start--
        val cs = layout.getLineStart(start)
        val ce = if (e < n) layout.getLineStart(e) else layout.length
        return PageSlice(cs, ce.coerceAtLeast(cs), start, e, PageSlice.Kind.TEXT, -1, -1)
    }

    /** Relayout product (bound to the chapter and placed by the caller on the main thread).
     *  For a large-chapter anchor relayout [layout] is null and [slices] empty — the chapter is left
     *  in its anchor (temp) state rendered from [ChapterUnit.tempRenderLayout]; the caller must NOT bind
     *  the null layout (that would discard the old page still used for the back buffer). */
    class ReflowResult(
        val chapter: Int,
        val layout: orilumn.reader.engine.paging.BookLayout?,
        val slices: List<PageSlice>,
        val page: PageSlice,
    )

    /**
     * Q2/R5：锚点落位查询下沉（原桌面 `landAnchor`）：章内字符所在页；无内容回 null
     *（调用方退回 locateStart）。切片查找纯函数见 common [pageSliceAtChar]。
     */
    suspend fun pageAtChar(chapter: Int, char: Int): PageSlice? {
        // R5/S3: same no-lift rule as locateStart — a desktop landing anchor is positional.
        val unit = ensureChapterLayout(chapter, char, headLift = false) ?: return null
        return orilumn.reader.engine.paging.pageSliceAtChar(unit.pageSlices, char)
    }

    /**
     * Q2/R5：版式绑定下沉（原壳 `applyReflowResult` 的引擎半）：unit 变更收归控制器，
     * 壳不再触碰 [ChapterUnit]。true = 调用方应刷版本号并落位；false = unit 缺失直接返回。
     *
     * 唯一语义差：unit 存在但无产品版式（大章锚点保留旧版式）时，原壳会空刷一次版本号
     *（内容无变化，仅强制重取同一窗口），此处不再空刷——像素与定位完全一致。
     */
    fun bindReflow(r: ReflowResult): Boolean {
        val unit = unitAt(r.chapter) ?: return false
        if (unit.inProgress != null) return true
        val layout = r.layout ?: return false
        // r.layout is non-null only for full-chapter products (small-chapter/legacy relayout;
        // large chapters carry null and keep the anchor stream), so this is always a full bind.
        unit.bindFull(layout, r.slices)
        return true
    }

    fun pageProgress(chapter: Int, slice: PageSlice): Double {
        val total = chapters.size
        if (total <= 0) return 0.0
        // 有完整页码时**按页**：滑块位置 = 本页在全书里的中点位置（页码 1 起）。
        // 取中点而不是页首，和 [pageAtFraction] 的 floor 反查互为逆运算，且第一页不会正好
        // 落在 0（滑块拉到 0 是「进封面」的既有语义，别让首页误触）。
        val pn = bookPageNumber(chapter, slice)
        val pages = pn?.total
        if (pn != null && pages != null && pages > 0) {
            return ((pn.index - 0.5) / pages).coerceIn(0.0, 1.0)
        }
        // 页码不完整（换参数刚清空 / 还在排）时退回**按章**等权：
        // 章首 0、章末 1，全书 = 累计/章数。重排清空快照后这里自动回到这一支。
        val c = chapter.coerceIn(0, total - 1)
        return ((c + 1.0) / total).coerceIn(0.0, 1.0)
    }

    // ─────────────────────────────────────────────────────────────────
    // 全书累计页码（用户层「显示页码」）
    //
    // 排版层只回答「各章分页事实」，不认这个开关（开关是 ReaderSettings 的纯 UI 项）。
    // 本节的三个口径：
    //  1) 页数只取**正典分页**（当前参数下的章表 / 整章全量版式），没有就说不认识，**绝不估**；
    //  2) 全书总页数 = 各章页数之和，缺一章就整体置 null（半本书的和不是「共几页」）；
    //  3) 本页页号只表达「这页字在正典里的位置」：临时表会话期间若正典表已在，按本页首字符
    //     落在表里哪一页给号；**不承诺临时页与正典页界一一对应**（两表互斥，禁止对比）。
    // ─────────────────────────────────────────────────────────────────

    /**
     * 一条页数结论的主键：**哪一章**、在**哪个章内容版本**下。
     *
     * 为什么结论要按版本分开记：[chapterContentRev] 是章级的（有修订的章在正常/审阅两个空间各一份），
     * 而页数是同一套版式参数下的确定事实。按版本分开之后：
     *  - 切审阅 / 改一章只让**那几章**的结论失效，其余几百章的页数照旧可用；
     *  - 两个空间的结论可以同时在表里，来回切不必把对方挤掉（否则每切一次都要重排有修订的章）。
     */
    private data class PageCountKey(val chapter: Int, val rev: Long)

    /** 各章页数快照（章+版本 → 页数），只装**磁盘上**当前参数下的那部分；还活在内存里的章以
     *  [ChapterUnit.paginationTable] / 整章页切片为准（见 [chapterPageCountAt]）。后台扫描整体
     *  换引用，读者线程只读，无需锁。
     *
     * 同一章可能同时有正常空间与审阅空间两条结论（[PageCountKey.rev] 不同），读的时候只认当前
     * 版本那一条，对不上就是「这个空间还没算过」。 */
    @Volatile
    private var diskPageCounts: Map<PageCountKey, Int> = emptyMap()

    /** [diskPageCounts] 的写锁：扫描收尾整体换引用，与逐章落表时的补记互斥（读侧不加锁）。 */
    private val pageCountsLock = SyncLock()

    /** [diskPageCounts] 属于哪个参数指纹；指纹一变（调参/旋转/字体集合变更）整份作废重扫。 */
    @Volatile
    private var diskPageCountsHash: Long = Long.MIN_VALUE
    private var diskPageCountsJob: Job? = null

    /** 页数快照的防抖落盘（见 [schedulePageCountsWrite]）。 */
    private var countsWriteJob: Job? = null

    /** 页数定点补排（见 [repairMissingPageCounts]）：静默合并，后一次请求取代前一次。 */
    private var pageCountRepairJob: Job? = null

    /**
     * 面板开着时被抑制掉的补排请求（只记「有」，不记是哪几章：缺章集合关面板时按当前状态现算）。
     * 关面板解抑后由 [resumeDeferredPageCounts] 补派。
     */
    private var pageCountRepairWanted = false

    /** 真空续跑看门狗的代号：新的一轮换新代号，旧的下一轮自行退场，不叠加。 */
    private var pageCountIdleResumeSeq = 0L

    /** 上面那份看门狗状态（代号 / 连续无进展轮数 / 计数所属指纹）的锁，只在真空慢路径上碰。 */
    private val pageCountIdleResumeLock = SyncLock()

    /** 连续几轮续跑没有任何缺章被补上（见 [armPageCountIdleResume]）。 */
    private var pageCountIdleResumeAttempts = 0

    /** [pageCountIdleResumeAttempts] 属于哪个参数指纹：换参数后缺口本来就该重算，计数清零。 */
    private var pageCountIdleResumeHash = Long.MIN_VALUE

    /**
     * 本参数下**排完是 0 页**的章（纯封面页 / 只有 svg / 全空白）。
     *
     * 这类章永远不会落表，若按「没有表 = 未知」处理，全书总页数就永远凑不齐——一个空章能把
     * 整本书的页码全废掉。0 页是**已知事实**，不是未知。写少读多：后台排版线程记录，组合期
     * 逐章读，故用「整体换引用」的不可变集合，读侧不加锁。
     */
    @Volatile
    private var zeroPageChapters: Set<Int> = emptySet()

    /** [zeroPageChapters] 属于哪个参数指纹（指纹变了，上一轮的「0 页」结论不再作数）。 */
    @Volatile
    private var zeroPageHash: Long = Long.MIN_VALUE

    /**
     * 「全书页码所需数据变了」的信号：后台扫描补齐章页数、或某一章的正典表刚落（B1/B2/小章
     * 前台全排）时触发。
     *
     * 页码是**组合期**读的（同步、廉价），读者坐在第一页不动时没有任何重组由头——没有这一拍，
     * 页码要等下一次翻页才冒出来。宿主接这个信号推一次重组（跨线程安全，由宿主自行切线程）。
     */
    var onPageCountsChanged: (() -> Unit)? = null

    /**
     * 全书累计页码（用户层「第 n 页 / 共 m 页」的唯一数据源）。
     *
     * **同步、廉价**（O(章数) 加和 + 两次查表，不读盘）：只在阅读面组合期调用。磁盘扫描由
     * [ensureDiskPageCounts] 在后台搭车，本方法不等它。
     *
     * @return null = 本页暂时给不出页码（本章还没有当前参数下的正典分页 / 本页不在本章表里 /
     *   本章之前的某一章页数未知）。调用方应当**留白**，不要拿估算值凑。
     */
    fun bookPageNumber(chapter: Int, slice: PageSlice): BookPageNumber? {
        val hash = currentParamHash()
        ensureDiskPageCounts(hash)
        val unit = unitAt(chapter) ?: return null
        val idx = shownPageIndex(unit, slice, hash)
        if (idx < 0) return null
        return bookPageNumberOf(chapter, idx, chapters.size) { i -> chapterPageCountAt(i, hash) }
    }

    /**
     * 各章首页在全书的页码（章号 → 1 起；0 = 还不可算），目录面板用。
     *
     * 与 [bookPageNumber] 同一份页数快照、同一条口径：**能算的都给，遇到第一个未知章就停**
     * （它后面的章依赖它，不估）。换版式参数后快照按指纹整体作废，这里自然从空表重新长出来。
     */
    fun chapterStartPages(): IntArray {
        val hash = currentParamHash()
        ensureDiskPageCounts(hash)
        return chapterStartPagesOf(chapters.size) { i -> chapterPageCountAt(i, hash) }
    }

    /**
     * 目录每个扁平行的全书页码（1 起；0 = 暂不可算），顺序与 `flattenToc(toc())` 一致。
     *
     * 页码在**每一章排完的那一刻**就算好（那时正文标记与页表都在内存里），随参数指纹 + 内容
     * 版本落盘；打开目录只读一次这份小文件 + 各章页数，**不解析正文、不逐项查锚点**。
     *
     * 只存章内相对页号，章首页（各章页数加和）在这里现加：前面某章晚排完只会让整行页码晚一点
     * 出现，不会把已经算好的行作废。还没排到的章：分组行给章首页（事实），带 fragment 的子项
     * 留白，绝不拿章首冒充。
     */
    fun tocItemStartPages(): IntArray {
        val hash = currentParamHash()
        ensureDiskPageCounts(hash)
        ensureTocPages(hash)
        val chapterStarts = chapterStartPagesOf(chapters.size) { i -> chapterPageCountAt(i, hash) }
        val plan = tocPlanOf()
        val rev = bookContentRev
        val rel = tocPagesLock.withLock {
            if (tocPagesHash == hash && tocPagesRev == rev) tocPages else IntArray(0)
        }
        val out = IntArray(tocPlanRowCount)
        for (rows in plan) {
            if (rows.isEmpty()) continue
            val start = chapterStarts.getOrNull(rows[0].chapter) ?: 0
            for (r in rows) {
                if (r.row !in out.indices) continue
                val v = rel.getOrNull(r.row) ?: -1
                out[r.row] = when {
                    v >= 0 && start > 0 -> start + v
                    r.grouping -> start
                    else -> 0
                }
            }
        }
        return out
    }

    // ---- 目录页码：按章算好、随参数指纹 + 内容版本落盘 ----

    /** 目录一个扁平行：行号、所属章、是否分组行（无 fragment）。 */
    private class TocRowRef(
        val row: Int,
        val chapter: Int,
        val grouping: Boolean,
        val item: orilumn.reader.data.epub.TocItem,
    )

    /** [tocPlan] 对应的目录树实例（引用相等即同一份目录，无需重算）。 */
    private var tocPlanSource: List<orilumn.reader.data.epub.TocItem>? = null

    /** 每章一份「属于本章的扁平行」清单（行号与 `flattenToc` 同序）。 */
    private var tocPlan: Array<MutableList<TocRowRef>> = emptyArray()

    /** 目录扁平行总数（= `flattenToc` 的行数）。 */
    @Volatile
    private var tocPlanRowCount: Int = 0

    /** 目录页码表（每行**章内相对页号**，-1 = 还没算出来）。 */
    private val tocPagesLock = SyncLock()
    private var tocPagesHash: Long = Long.MIN_VALUE
    private var tocPagesRev: Long = Long.MIN_VALUE
    private var tocPages: IntArray = IntArray(0)

    /** 本参数 + 本内容版本下已经算过（无论算出与否）的章：翻页反复落位不重复解析正文。 */
    private val tocPagesDone = HashSet<Int>()
    private var tocPagesJob: Job? = null
    private var tocPagesWriteJob: Job? = null

    /** 目录树 → 每章一个行清单（惰性、幂等；同一份目录只走一遍）。 */
    private fun tocPlanOf(): Array<MutableList<TocRowRef>> = tocPagesLock.withLock {
        val toc = toc()
        if (tocPlanSource === toc && tocPlan.isNotEmpty()) return@withLock tocPlan
        val perChapter: Array<MutableList<TocRowRef>> = Array(chapters.size) { ArrayList<TocRowRef>() }
        var row = 0
        fun walk(items: List<orilumn.reader.data.epub.TocItem>) {
            for (item in items) {
                val r = row++
                val ch = item.index ?: -1
                if (ch in perChapter.indices) {
                    perChapter[ch].add(TocRowRef(r, ch, item.fragment.isNullOrBlank(), item))
                }
                walk(item.children)
            }
        }
        walk(toc)
        tocPlanSource = toc
        tocPlan = perChapter
        tocPlanRowCount = row
        perChapter
    }

    /**
     * 确保目录页码表属于 [hash]：换了参数指纹 / 内容版本 / 目录行数就整份重来（清空 + 后台读盘）。
     * 幂等；读盘在后台，本方法不等它。
     */
    private fun ensureTocPages(hash: Long) {
        tocPlanOf()
        val rev = bookContentRev
        val rowCount = tocPlanRowCount
        var reset = false
        tocPagesLock.withLock {
            if (tocPagesHash != hash || tocPagesRev != rev || tocPages.size != rowCount) {
                tocPagesHash = hash
                tocPagesRev = rev
                tocPages = IntArray(rowCount) { -1 }
                tocPagesDone.clear()
                reset = true
            }
        }
        if (!reset) return
        tocPagesJob?.cancel()
        val store = cacheStore() ?: return
        if (bookId < 0) return
        tocPagesJob = bgScope.launch {
            val loaded = runCatching { store.readTocPages("book_$bookId", hash, rev, rowCount) }
                .getOrNull() ?: return@launch
            val changed = tocPagesLock.withLock {
                if (tocPagesHash != hash || tocPagesRev != rev) return@withLock false
                val cur = tocPages
                if (cur.size != loaded.size) return@withLock false
                var any = false
                var next: IntArray? = null
                for (i in cur.indices) {
                    if (cur[i] >= 0 || loaded[i] < 0) continue
                    val n = next ?: cur.copyOf().also { next = it }
                    n[i] = loaded[i]
                    any = true
                }
                if (any) tocPages = next ?: cur
                any
            }
            if (changed) notifyPageCountsChanged()
        }
    }

    /**
     * 本章刚排完（页表 + 正文标记都在内存）：把本章目录行的章内页号一次算好，记进表并防抖落盘。
     *
     * 只在「本章还没算过」时动手（[tocPagesDone] 随参数指纹 + 内容版本清空），翻页反复落位只是
     * 几次字段检查。算不出来的行（本章认不出这个锚点）留 -1，不猜。
     */
    private fun refreshTocPagesForChapter(chapter: Int, hash: Long) {
        ensureTocPages(hash)
        val rev = bookContentRev
        val rows = tocPlanOf().getOrNull(chapter) ?: return
        if (rows.isEmpty()) return
        val pending = tocPagesLock.withLock {
            if (tocPagesHash != hash || tocPagesRev != rev || chapter in tocPagesDone) return@withLock false
            // 盘上读回来的行已经齐全（上一轮排完就落盘了）：直接记「算过」，别为了重算同一批
            // 数字再解析一遍正文——这一条让重开书后的首次导航回到零成本。
            val cur = tocPages
            var allKnown = true
            for (r in rows) {
                if (r.row >= cur.size || cur[r.row] < 0) {
                    allKnown = false
                    break
                }
            }
            if (allKnown) tocPagesDone.add(chapter)
            !allKnown
        }
        if (!pending) return
        val unit = unitAt(chapter) ?: return
        val markup = unit.markup ?: return
        val starts = canonicalPageStarts(chapter, hash)?.takeIf { it.isNotEmpty() } ?: return
        // 本章全部 fragment 一次定位（叶表索引只建一遍；逐项调 anchorCharStart 是平方级开销）。
        val fragments = ArrayList<String>()
        for (r in rows) {
            val f = r.item.fragment
            if (!f.isNullOrBlank()) fragments.add(f)
        }
        val anchors = if (fragments.isEmpty()) {
            IntArray(0)
        } else {
            lightPrepareForAnchor(chapter, markup)?.anchorCharStarts(fragments)
                ?: IntArray(fragments.size) { -1 }
        }
        val values = IntArray(rows.size) { -1 }
        var fi = 0
        for (i in rows.indices) {
            val r = rows[i]
            val f = r.item.fragment
            val char: Int? = if (!f.isNullOrBlank()) {
                val a = anchors.getOrNull(fi++) ?: -1
                if (a >= 0) a else contentFragmentIdCharStart(markup, f)
            } else {
                contentHeadingCharStart(markup, r.item.label)
            }
            if (char != null) values[i] = pageIndexForCharStart(starts, char)
        }
        val changed = tocPagesLock.withLock {
            if (tocPagesHash != hash || tocPagesRev != rev) return@withLock false
            val cur = tocPages
            var any = false
            var next: IntArray? = null
            for (i in rows.indices) {
                val row = rows[i].row
                if (row !in cur.indices) continue
                val v = values[i]
                if (cur[row] == v) continue
                val n = next ?: cur.copyOf().also { next = it }
                n[row] = v
                any = true
            }
            if (any) tocPages = next ?: cur
            tocPagesDone.add(chapter)
            any
        }
        if (changed) {
            notifyPageCountsChanged()
            scheduleTocPagesWrite(hash)
        }
    }

    /** 防抖落盘：整书 B2 会一章一章地补行，停手 700ms 后整份覆盖一次即可。 */
    private fun scheduleTocPagesWrite(hash: Long) {
        if (cacheStore() == null || bookId < 0) return
        if (tocPagesWriteJob?.isActive == true) return
        tocPagesWriteJob = bgScope.launch {
            delay(700)
            writeTocPagesNow(hash)
        }
    }

    /** 目录页码快照落盘（整份覆盖；每个目录行 4 字节）。 */
    private fun writeTocPagesNow(hash: Long) {
        val store = cacheStore() ?: return
        if (bookId < 0) return
        val rev = bookContentRev
        val snapshot = tocPagesLock.withLock {
            if (tocPagesHash == hash && tocPagesRev == rev) tocPages.copyOf() else null
        } ?: return
        if (snapshot.isEmpty()) return
        store.writeTocPages("book_$bookId", hash, snapshot, rev)
    }

    /** 本章正典分页的页首偏移；只认当前参数 + 内容版本，临时表不算正典。 */
    private fun canonicalPageStarts(chapter: Int, hash: Long): IntArray? {
        if (zeroPageHash == hash && chapter in zeroPageChapters) return IntArray(0)
        val unit = unitAt(chapter) ?: return null
        unit.paginationTable?.takeIf {
            it.paramHash == hash && it.contentRev == chapterContentRev(chapter)
        }?.let { table -> return IntArray(table.pages.size) { i -> table.pages[i].charStart } }
        val ip = unit.inProgress
        if (ip != null && ip.paramHash == hash && ip.canonicalSlices.isNotEmpty()) {
            return IntArray(ip.canonicalSlices.size) { i -> ip.canonicalSlices[i].charStart }
        }
        if (unit.inProgress == null && unit.pageSlices.isNotEmpty()) {
            return IntArray(unit.pageSlices.size) { i -> unit.pageSlices[i].charStart }
        }
        return null
    }

    /** 全书总页数；有一章页数未知就 null（页脚暂不显示总数，留给后续决定）。 */
    fun bookTotalPages(): Int? {
        val hash = currentParamHash()
        ensureDiskPageCounts(hash)
        return bookTotalPagesOf(chapters.size) { i -> chapterPageCountAt(i, hash) }
    }

    /**
     * 进度条某个位置（0..1）对应的全书页码（1 起）；页数不全返回 null（底栏退回百分比）。
     *
     * 与 [pageAtFraction] 的按页落位**同一换算**（[bookPageAtFraction]）：拖动时标签上写的页，
     * 就是松手后落到的页。同步、廉价（O(章数) 加和），拖动中每帧调用。
     */
    fun bookPageNumberAtFraction(fraction: Double): Int? {
        val total = bookTotalPages() ?: return null
        return bookPageAtFraction(total, fraction)
    }

    /** 屏幕上这一页在本章**正典分页**里的下标；给不出返回 -1。 */
    private fun shownPageIndex(unit: ChapterUnit, slice: PageSlice, hash: Long): Int {
        // 无临时会话时 `pageSlices` 就是本章正典分页的整表（磁盘表全量切片 / 整章全量版式），
        // 按页首字符定位最贴近屏幕上这张页。临时会话期间它是临时表，不能用来数正典页号。
        if (unit.inProgress == null && unit.pageSlices.isNotEmpty()) {
            val i = unit.pageSlices.indexOfFirst { it.charStart == slice.charStart }
            if (i >= 0) return i
        }
        // 临时会话期间：后台正典整章可能已经算完并发布到会话上（`canonicalSlices`）。它就本章正典
        // 分页本身，可用来回答「这段字落在正典第几页」——只认同参数的会话；这是同一张正典表的
        // 定位，不是拿临时页跟正典页对比（两表互斥，禁止对比）。
        val ip = unit.inProgress?.takeIf { it.paramHash == hash }
        if (ip != null) {
            val canon = ip.canonicalSlices
            if (canon.isNotEmpty()) {
                val i = canon.indexOfLast { it.charStart <= slice.charStart }
                if (i >= 0 && slice.charStart < canon[i].charEnd) return i
            }
        }
        val table = unit.paginationTable?.takeIf { it.paramHash == hash && it.pages.isNotEmpty() }
            ?: return -1
        // 「本页首字符落在正典第几页」：落在页中（临时页界与正典页界不同）也给该页号，
        // 不给会算成整段留白。与文档口径一致（临时会话期间的页号 = 这段字在正典分页里的位置）。
        return pageIndexForChar(table.pages, slice.charStart)
    }

    /** 第 [chapter] 章在当前参数下的页数；未知返回 null（全书页码不估）。 */
    private fun chapterPageCountAt(chapter: Int, hash: Long): Int? {
        if (zeroPageHash == hash && chapter in zeroPageChapters) return 0
        val unit = unitAt(chapter)
        if (unit != null) {
            unit.paginationTable?.takeIf {
                it.paramHash == hash && it.contentRev == chapterContentRev(chapter)
            }?.let { return it.totalPages }
            // 整章全量版式（小章前台全排、大章磁盘命中窗口）= 正典分页，可当页数（含空章 0 页）；
            // 临时会话期间 `pageSlices` 是临时表，不能数。
            if (unit.inProgress == null && unit.layout != null) return unit.pageSlices.size
            // 临时会话期间：后台正典整章算完后会把切片发布到会话上（落表被跳过时磁盘上没有表，
            // 这份切片就是本章唯一一份正典分页）。只认同参数的会话。
            val ip = unit.inProgress
            if (ip != null && ip.paramHash == hash && ip.canonicalSlices.isNotEmpty()) {
                return ip.canonicalSlices.size
            }
        }
        // 磁盘清单的结论按**章内容版本**认领：版本对不上（切了审阅 / 这一章刚改过）就是「这个
        // 空间还没算过」，当未知——绝不拿另一空间的页数凑数。
        return diskPageCounts[PageCountKey(chapter, chapterContentRev(chapter))]
    }

    /**
     * 页数快照的落盘（整份覆盖）。快照里同时带上「排完是 0 页」的章：空章永远不落表，
     * 不记进清单的话，重开之后它又变回未知，前缀照样断在它身上。
     *
     * 只写**当前空间**的结论（[PageCountKey.rev] 对得上的那些）：清单文件是「一本一份」，
     * 文件头记着 [bookContentRev]，另一空间的结论混进来就是错页码。
     */
    private fun writePageCountsNow(hash: Long, merged: Map<PageCountKey, Int>? = null) {
        val store = cacheStore() ?: return
        if (bookId < 0) return
        if (hash != diskPageCountsHash) return
        val base = merged ?: diskPageCounts
        val snapshot = pageCountsLock.withLock {
            val m = HashMap<Int, Int>(base.size)
            for ((key, pages) in base) {
                if (key.rev == chapterContentRev(key.chapter)) m[key.chapter] = pages
            }
            if (zeroPageHash == hash) for (c in zeroPageChapters) m[c] = 0
            m
        }
        if (snapshot.isEmpty()) return
        store.writePageCounts("book_$bookId", hash, snapshot, bookContentRev)
    }

    /**
     * 防抖落盘：整书 B2 一趟会连推几百次页数，逐次写盘纯属浪费；停手 700ms 后整份覆盖一次即可。
     * 进程被强杀最多丢最后一次增量——下次开书由表头扫描补齐，不会错，只是多花一点时间。
     */
    private fun schedulePageCountsWrite(hash: Long) {
        if (cacheStore() == null || bookId < 0 || diskPageCountsHash != hash) return
        // 已在队里就不重复排：那一趟落盘时取的是当时的整份快照，天然带上期间的新增量。
        // （每 700ms 最多写一次：B2 一趟几百次更新也只落几次盘。）
        if (countsWriteJob?.isActive == true) return
        countsWriteJob = bgScope.launch {
            delay(700)
            writePageCountsNow(hash)
        }
    }

    /** 记下「本章排完是 0 页」：0 是已知页数，见 [zeroPageChapters]。
     *
     *  含排版后零可绘制行的 CSS 隐藏章：Paginator 为落位给一张占位空页，但全书页码按 0 计。 */
    private fun noteZeroPageChapter(chapter: Int, hash: Long) {
        val added = pageCountsLock.withLock {
            if (zeroPageHash != hash) {
                zeroPageHash = hash
                zeroPageChapters = emptySet()
            }
            if (chapter in zeroPageChapters) {
                false
            } else {
                zeroPageChapters = zeroPageChapters + chapter
                true
            }
        }
        if (added) {
            schedulePageCountsWrite(hash)
            notifyPageCountsChanged()
        }
    }

    /**
     * 确保「各章页数」快照属于 [hash]：**换参数指纹**才重扫。先按内存里已有的表给一份初值
     * （当拍即可显示），再把磁盘上缺的章补齐——每章只读 40 字节表头，整书几十到几百个小读，放后台。
     *
     * 幂等：同一指纹只扫一次；扫描期间参数又变（读者拖字号）则结果整体作废（不写回）。
     *
     * **切审阅 / 提交修订不走这条路**：那两者只改章内容版本，不换版式参数，快照里对不上版本的
     * 那几章读的时候自然当未知（[chapterPageCountAt]），由 [repairMissingPageCounts] 按章补排，
     * 不会让读者为一次切换重扫七百多章表头。
     */
    private fun ensureDiskPageCounts(hash: Long) {
        if (diskPageCountsHash == hash) return
        diskPageCountsHash = hash
        val mem = HashMap<PageCountKey, Int>()
        for (i in chapters.indices) {
            val t = chapters[i].paginationTable
            if (t != null && t.paramHash == hash) mem[PageCountKey(i, t.contentRev)] = t.totalPages
        }
        val memKnown = mem.count { (key, _) -> key.rev == chapterContentRev(key.chapter) }
        pageCountsLock.withLock {
            if (zeroPageHash != hash) {
                zeroPageHash = hash
                zeroPageChapters = emptySet()
            }
            diskPageCounts = mem
        }
        val store = cacheStore() ?: return
        if (bookId < 0 || chapters.isEmpty()) return
        val n = chapters.size
        val bookKey = "book_$bookId"
        diskPageCountsJob?.cancel()
        diskPageCountsJob = bgScope.launch {
            val t0 = platformNowMs()
            val found = HashMap(mem)
            // 先吃「上一轮同参数下记下的页数清单」（`counts_<hash>.idx`）。为什么必须靠它：
            // 扫表要逐章开文件读表头（七百多章 = 七百多次 IO），而表文件还会因清缓存、
            // 坏文件被删掉。页数是同参数下确定不变的小事实，清单在，开书立刻就有全书页码。
            // （清单按 [bookContentRev] 校验：另一空间写的那份读不出来，就当没有。）
            val stored = runCatching { store.readPageCounts(bookKey, hash, bookContentRev) }.getOrNull()
            if (stored != null) {
                for ((chapter, pages) in stored) {
                    if (chapter in 0 until n) {
                        found[PageCountKey(chapter, chapterContentRev(chapter))] = pages
                    }
                }
            }
            if (diskPageCountsHash != hash) return@launch
            // 清单已覆盖全书 ⇒ 不必再逐章读表头（大书那一趟是秒级的小读扫描）。
            // 只跳过**当前空间**已有结论的章：另一空间的旧结论不算覆盖。
            if (found.count { (key, _) -> key.rev == chapterContentRev(key.chapter) } < n) {
                for (i in 0 until n) {
                    val rev = chapterContentRev(i)
                    val key = PageCountKey(i, rev)
                    if (found.containsKey(key)) continue
                    val pages = runCatching {
                        store.readPageCount(bookKey, i, hash, rev)
                    }.getOrNull() ?: continue
                    found[key] = pages
                }
            }
            if (diskPageCountsHash != hash) return@launch
            // 扫描期间又有章落表（[notePageCountKnown]）→ 并进去，别把新结论盖回「未知」。
            // 另一空间的结论一并留着：切回去时那些章不必重扫。
            val merged = pageCountsLock.withLock { diskPageCounts + found }
            if (diskPageCountsHash != hash) return@launch
            diskPageCounts = merged
            val known = merged.count { (key, _) -> key.rev == chapterContentRev(key.chapter) }
            Logger.w(logTag, "PAGE-COUNT hash=$hash chapters=$n known=$known stored=${stored?.size ?: 0} " +
                "facts=${merged.size} t=${platformNowMs() - t0}ms")
            // 这一趟学到的结论顺手落成清单：下次开书只读一次盘就有全书页数，不必逐章读表头。
            if (known > (stored?.size ?: 0)) writePageCountsNow(hash, merged)
            if (known > memKnown) onPageCountsChanged?.invoke()
        }
    }

    /**
     * 「本章正典页数落定」——把 [pages] 补记进页数快照，并按需推一拍给阅读面。
     *
     * 为什么不能只推信号：磁盘扫描（[ensureDiskPageCounts]）**每个参数指纹只扫一次**，之后
     * B2/B1 才落盘的表它不会再读；而 B2 落完会驱逐远章，[chapterPageCountAt] 的「内存表」
     * 快路径也随之消失。只推信号的话，全书总数会永远停在「未知」——表明明都在盘上。
     *
     * 快照还没建立（读者没开页码、或这一版还没扫过盘）时什么都不做：让扫描从盘上一次性补齐，
     * 别先造一份只有几章的基线（那会让扫描跳过其余章）。
     */
    private fun notePageCountKnown(chapter: Int, hash: Long, pages: Int) {
        if (hash != currentParamHash()) return
        val key = PageCountKey(chapter, chapterContentRev(chapter))
        val changed = pageCountsLock.withLock {
            var zeroChanged = false
            if (pages > 0 && zeroPageHash == hash && chapter in zeroPageChapters) {
                zeroPageChapters = zeroPageChapters - chapter
                zeroChanged = true
            }
            val countChanged = if (diskPageCountsHash != hash || diskPageCounts[key] == pages) {
                false
            } else {
                // 只覆盖**同章同版本**那一条：另一空间（或上一个版本）的结论留着，切回去时直接可用。
                diskPageCounts = diskPageCounts + (key to pages)
                true
            }
            countChanged || zeroChanged
        }
        if (changed) {
            schedulePageCountsWrite(hash)
            notifyPageCountsChanged()
        }
    }

    /** 章表新落 → 全书页码可能从「缺章」变成「齐了」，推一拍给宿主（见 [onPageCountsChanged]）。 */
    private fun notifyPageCountsChanged() {
        onPageCountsChanged?.invoke()
    }

    /**
     * 面板关掉、解除 canonical 抑制后补派被推迟的页数补排（见 [repairMissingPageCounts]）。
     *
     * 典型场景：在设置首页切「审阅模式」——有修订的那几章在新空间里页数未知，切换当时
     * 因为面板开着被抑制；若不在这里补派，读者关掉面板后页脚会一直停在百分比。
     * 版式参数同时变了也不怕：[repairMissingPageCounts] 看到快照指纹对不上会直接交给整书重排。
     */
    internal fun resumeDeferredPageCounts(reason: String = "panel-closed") {
        // 读者眼前这一章的正典表还没落、临时表还活着：补派它的 B1。`repairMissingPageCounts` 与
        // 整书 B2 都**跳过当前章**（"B1 owns the active chapter"），而面板/视口手势期间被推迟的
        // 恰恰是这一章的 B1——只靠补排，读者关掉面板后这一章的正典永远不来（页数/页码停住）。
        resumeDisplayedChapterCanonical(reason)
        if (!pageCountRepairWanted) return
        pageCountRepairWanted = false
        repairMissingPageCounts(reason)
    }

    /**
     * 补派「眼前这一章」被推迟的 B1（见 [resumeDeferredPageCounts]）。
     *
     * 判据只看这张表是否真的还没有：本章暂无表、会话仍在本参数周期、后台正典也还没产出。
     * 队列里正在跑就交给它（同键补派会把在跑的整趟重启一遍，纯浪费）；派出去的那趟自己还有
     * [armB1Resume] 看门狗，被前台抢占后会回来。
     */
    private fun resumeDisplayedChapterCanonical(reason: String) {
        if (canonicalDeferred) return // 还没真正解抑：留给下一次解抑钩子
        val chapter = displayedChapter
        if (chapter < 0 || chapter !in chapters.indices) return
        val unit = unitAt(chapter) ?: return
        val ip = unit.inProgress ?: return // 没有临时会话：这一章不归这里管（B2 会扫它）
        val hash = currentParamHash()
        if (ip.paramHash != hash) return
        if (unit.paginationTable?.paramHash == hash) return // 表已落：收工
        if (ip.canonicalLayout != null && ip.canonicalSlices.isNotEmpty()) return // 正典已在会话上
        if (scheduler.runningKeys.contains("b1:$chapter")) return // 正在跑：别重启它
        val bc = layouter as? BoxChapterLayouter ?: return
        val d = tempHeadDistancePages(ip)
        Logger.w(logTag, "b1 resume displayed ch=$chapter reason=$reason headDist=${d ?: "?"}")
        dispatchB1(unit, ip, layoutEpoch, bc, ip.contentW, ip.contentH, hash, d)
    }

    /**
     * The current page's visible-window drawing instructions, as [DrawLine] rows in **chapter-absolute
     * Y** (the shared-ui [orilumn.reader.ui.reader.ReaderPageCanvas] shifts them into page coordinates).
     *
     * Walks the slice's line window over the unit's drawable (the temp anchor layout when active,
     * else the canonical product) and returns its skia window rows sorted by line index. Null when the
     * page isn't text (cover), the slice carries no line window, or the drawable has no skia window
     * (temporary/incremental layouts under the legacy StaticLayout engine — Q1-b accepts that interim
     * degradation for anchor-temp pages, canonical pages are always liftable).
     */
    /**
     * 预栅格读「非当前页」的绘制源（**只读**，不改指针、不改窗口）。
     *
     * 邻页预栅格要求 [pageLines]/[pageImages]/[pageBackgrounds] 能读 ±1 页：
     *  - **临时表**：每页各有自己的 `TempPage.layout`，行号是**该页局部序**（`slice.firstLine=0`）。
     *    早先无条件读 `tempRenderLayout`（当前页）⇒ 拿邻居 slice 去读会读到**当前页的行**（栅错页）。
     *  - **磁盘表**：窗口内直用 `unit.layout`；窗口外（增量 1 页窗）用 `unit.pageCache` 里已装配的
     *    product（`prefillPageTask` 产物，行号在 product 内自洽）。
     *
     * 解析由 [peekAdjacentPage]（IO 线程）写入 [peekedReadback]；本方法在 UI 线程紧随读取——
     * 避开 `pageCache`/临时页列表的跨线程裸读（它们只在排版锁/临时锁内变更）。
     */
    private class PeekedReadback(
        val chapter: Int,
        val charStart: Int,
        val layout: BookLayout,
        val slice: PageSlice,
        /** 临时表会话身份（磁盘表路径为 null）：换会话即失效，避免旧会话页冒充当前页。 */
        val ipRef: InProgressPagination?,
        /** 磁盘表参数哈希（临时表路径不参与比较）：换版式/重排即失效。 */
        val paramHash: Long,
    )

    @Volatile
    private var peekedReadback: PeekedReadback? = null

    /** 一页的绘制回读源（版式 + 该版式内有效的行区间）。非当前页经 [peekedReadback] 命中。 */
    private fun readbackFor(unit: ChapterUnit, slice: PageSlice): Pair<PagedLayout, PageSlice>? {
        val ip = unit.inProgress
        val pk = peekedReadback
        // 临时表按会话身份判新鲜（不依赖 unit.paramHash——它由 prepare/bind 分支写，未必等于 ip）；
        // 磁盘表按参数哈希判新鲜（inProgress 均为 null，用哈希挡住重排后的旧产物）。
        val fresh = pk != null && pk.chapter == unit.chapterIndex && pk.charStart == slice.charStart &&
            if (ip != null) pk.ipRef === ip
            else pk.ipRef == null && pk.paramHash == unit.paramHash
        if (fresh) {
            val rb = pk!!.layout as? PagedLayout ?: return null
            return rb to pk.slice
        }
        val rb = (unit.tempRenderLayout ?: unit.layout) as? PagedLayout ?: run {
            // 重排期间借来的上一帧（批注开关 / 批注表刚作废本章版式）：新页绑定前继续画旧页，
            // 屏幕不空一帧。只按同一页切片认，翻页或新表落位后自然不命中。
            val held = unit.heldDrawPage(slice)
            val heldLayout = held?.first as? PagedLayout
            if (heldLayout != null) return heldLayout to held.second
            // 非 Readback 的 drawable（legacy/增量布局）静默空白：Q1-b interim 降级，记 w 可见。
            // 带上 null 归属与切片区间：整页空白的现场只有这一行可查（页面显示不出来时
            // `pageLines` 是本页唯一的绘制源，缺了它画布什么也不画，且只读不自愈）。
            Logger.w(logTag, "non-Readback layout ch=${unit.chapterIndex} kind=${slice.kind} " +
                "char=[${slice.charStart},${slice.charEnd}) lines=[${slice.firstLine},${slice.lastLineExclusive}) " +
                "unitLayout=${unit.layout != null} tempLayout=${unit.tempRenderLayout != null} " +
                "temp=${unit.inProgress != null} held=${unit.heldDrawLayout != null}, blank content")
            return null
        }
        return rb to slice
    }

    fun pageLines(chapter: Int, slice: PageSlice): List<DrawLine>? {
        val unit = unitAt(chapter) ?: return null
        if (slice.kind != PageSlice.Kind.TEXT) return null
        val (layout, s) = readbackFor(unit, slice) ?: return null
        if (s.firstLine < 0) return null
        val window = layout.skiaLineWindow() ?: return null
        val out = ArrayList<DrawLine>(s.lastLineExclusive - s.firstLine)
        for (i in s.firstLine until s.lastLineExclusive) {
            window[i]?.let { out.add(it) }
        }
        // 表格单元格行（表行不产出行窗行，展开附在行下标上；纯表页只有它们）。
        // 与行窗合并后按 yTop 稳定排序（多列表格同行多列同 yTop；map 迭代序不定，见 gutenberg-11 1629/1657 错位）。
        out += layout.tableCellLines(s.firstLine, s.lastLineExclusive)
        if (out.isEmpty()) return null
        out.sortBy { it.yTop }
        return out
    }

    /**
     * 与 [pageLines] 同一切片口径的 `<img>` 插图几何（章节绝对 Y），阅读面异步解码贴图。
     * 空窗口回 null（调用方只画文本，与旧行为一致）。
     */
    fun pageImages(chapter: Int, slice: PageSlice): List<orilumn.reader.engine.skia.PageImage>? {
        val unit = unitAt(chapter) ?: return null
        if (slice.kind != PageSlice.Kind.TEXT) return null
        val (layout, s) = readbackFor(unit, slice) ?: return null
        if (s.firstLine < 0) return null
        return layout.pageImages(s.firstLine, s.lastLineExclusive).ifEmpty { null }
    }

    /**
     * 本页**页首缺口**（[orilumn.reader.ui...] `ReaderHost.pageFrameLead` 的引擎侧实现）：
     * `getLineTop(首行) - getPageFrameTop(首行)`，px ≥ 0。
     *
     * 与分页预算（[orilumn.reader.engine.paging.Paginator.fillWholeLines]）取**同一对帧函数**，
     * 故绘制锚点抬头的那段恰好等于预算里记在页首的那段——重路径与临时页因此同值
     * （返回值是相对首行行顶的差值，与坐标系无关）。
     * 空窗口/非法行回 0（= 旧口径，绘制像素与修前一致）。
     */
    fun pageFrameLead(chapter: Int, slice: PageSlice): Int {
        val unit = unitAt(chapter) ?: return 0
        if (slice.kind != PageSlice.Kind.TEXT) return 0
        val (layout, s) = readbackFor(unit, slice) ?: return 0
        if (s.firstLine < 0 || s.firstLine >= layout.lineCount) return 0
        return (layout.getLineTop(s.firstLine) - layout.getPageFrameTop(s.firstLine)).coerceAtLeast(0)
    }

    /**
     * 与 [pageLines] 同一切片口径的盒背景/边框（章节绝对 Y，与 DrawLine 同一坐标系），
     * 阅读面画在文字之下。空窗口回 null。
     */
    fun pageBackgrounds(chapter: Int, slice: PageSlice): List<orilumn.reader.engine.skia.PageBackground>? {
        val unit = unitAt(chapter) ?: return null
        if (slice.kind != PageSlice.Kind.TEXT) return null
        val (layout, s) = readbackFor(unit, slice) ?: return null
        if (s.firstLine < 0) return null
        val backgrounds = layout.pageBackgrounds(s.firstLine, s.lastLineExclusive).ifEmpty { null }
        // 书的整页底色是否画，归阅读主题决定（颜色不进分页键，换主题不重排、只重栅格）。
        return backgrounds?.withReaderPageColor(profile.useBookPageColor)
    }

    /** 按 [PageImage] 取原字节（直解用，不经 skia 缩放/PNG 往返）；缺失回 null。 */
    fun loadPageImageRaw(img: orilumn.reader.engine.skia.PageImage): ByteArray? {
        if (img.src.isBlank() || img.chapterHref.isBlank()) return null
        val path = runCatching { reader.resolveRelative(img.chapterHref, img.src) }.getOrNull()
            ?: return null
        return runCatching { reader.readBytes(path) }.getOrNull()
    }

    /** 按 [PageImage] 解码并转 PNG 字节（Compose 桥直接可用）；失败回 null（调用方跳过该图）。 */
    fun loadPageImageBytes(img: orilumn.reader.engine.skia.PageImage): ByteArray? {
        val loader = imageLoader ?: return null
        val decoded = runCatching {
            loader.decode(img.chapterHref, img.src, img.widthPx.coerceAtLeast(1))
        }.getOrNull() ?: return null
        try {
            return orilumn.reader.engine.skia.ImageCodec.encodePng(decoded.image)
        } finally {
            runCatching { decoded.image.close() }
        }
    }

    /** P3-b: 按章节相对 url 直解背景图（1:1 原尺寸，平铺在绘制层缩放之外完成）；缺失/失败回 null。 */
    fun loadBackgroundImage(chapterHref: String, src: String): orilumn.reader.engine.skia.DecodedImage? {
        if (chapterHref.isBlank() || src.isBlank()) return null
        val path = runCatching { reader.resolveRelative(chapterHref, src) }.getOrNull() ?: return null
        val bytes = runCatching { reader.readBytes(path) }.getOrNull() ?: return null
        return runCatching { orilumn.reader.engine.skia.ImageCodec.decode(bytes) }.getOrNull()
    }

    /** Book title (empty string when unparsed), for the top bar display. */
    fun title(): String = book?.title.orEmpty()

    /**
     * 进度条落位，两种口径（与 [pageProgress] 互为逆运算）：
     *  1. **有完整页码 ⇒ 按页**：0..1 先换成全书页下标（floor），反查章与章内页号，
     *     再把该页的页首字符交给落位排版——手指停在哪一页就落在哪一页；
     *  2. **页码不完整（换参数刚清空 / 整书还在排）⇒ 按章**：原有等权映射（章首 0、章末 1），
     *     落在该章第一张有正文的页。
     * @param fraction 0..1。
     */
    suspend fun pageAtFraction(fraction: Double): Pair<Int, PageSlice>? {
        clearFlipDir("seek")
        preemptForNavigation()
        val n = chapters.size
        if (n <= 0) return null
        val hash = currentParamHash()
        // 有完整页码（每一章都已知，含 0 页空章）才走按页；缺一章都不估，直接按章。
        val totalPages = bookTotalPages()
        if (totalPages != null && totalPages > 0) {
            // 与 [bookPageNumberAtFraction]（底栏标签）同一换算：标签写第几页，松手就落第几页。
            val targetPage = (bookPageAtFraction(totalPages, fraction) ?: 1) - 1
            val hit = chapterPageAtBookPage(n, targetPage) { chapterPageCountAt(it, hash) }
            if (hit != null) {
                val (c, pageIdx) = hit
                Logger.w(logTag, "seek map fraction=$fraction page=${targetPage + 1}/$totalPages ch=$c pageInCh=$pageIdx")
                // 页首字符是落位排版的锚：有了它，磁盘命中路径只塑形这一页。
                val targetChar = pageCharStart(c, pageIdx, hash)
                val u = ensureChapterLayout(c, targetChar = targetChar ?: 0)
                val p = u?.pageSlices?.getOrNull(pageIdx)?.takeIf { it.firstLine >= 0 }
                    ?: u?.inProgress?.currentSlice
                    ?: u?.firstPage()
                if (p != null) {
                    logJumpLanding("seek", c)
                    // 落位成功后才驱逐，且按刚落的章保窗口（同下方按章路径）。
                    evictFarChapters(keep = c)
                    return c to p
                }
                Logger.w(logTag, "seek PAGE fallback to chapter: ch=$c page=$pageIdx no slice")
            }
        }
        // 按章：等权映射（页码不全时的唯一口径）。
        val target = (fraction.coerceIn(0.0, 1.0) * n).toInt().coerceIn(0, n - 1)
        // 诊断常驻：手指值→目标章，W 级防 PGAP flood 吞行（D 级 seek start 已被吞过）。
        Logger.w(logTag, "seek map fraction=$fraction target=$target")
        // R14: nearest-content in BOTH directions (|distance| interleave, ties follow the reading
        // direction) — the old forward-only sweep could skip past the intended chapter.
        //
        // sweep 只判"有没有正文"（ensureMarkup：parse 级，无塑形、无临时会话），整章塑形只
        // 发生在落位章（与目录 openTocItem 同路径）。反例：sweep 里调 ensureChapterLayout 会
        // 给扫过的每一章建临时会话 + 塑形 —— 新进程无表时远扫即 OOM（15:50 实测），且扫过的
        // 临时会话带 inProgress 护身、驱逐跳过它们，等于一路漏。
        var landed: Int? = null
        for (c in listOf(target) + orderRemainingChapters(n, target, flipDir)) {
            val m = ensureMarkup(c) ?: continue
            if (m.hasVisibleContent()) { landed = c; break }
        }
        val c = landed ?: run {
            Logger.w(logTag, "seek NULL: no landed chapter (fraction=$fraction target=$target)")
            return null
        }
        val u = ensureChapterLayout(c) ?: run {
            Logger.w(logTag, "seek NULL: ensureChapterLayout failed ch=$c")
            return null
        }
        val p = u.firstPage() ?: u.inProgress?.currentSlice ?: run {
            Logger.w(logTag, "seek NULL: ch=$c has no page (slices=${u.pageSlices.size} temp=${u.inProgress != null})")
            return null
        }
        logJumpLanding("seek", c)
        // 落位成功后才驱逐，且按刚落的章保窗口 —— active 还是旧值，按它清等于毒死刚落的章。
        evictFarChapters(keep = c)
        return c to p
    }

    /** 全书页码定位用：第 [chapter] 章第 [pageIdx] 页的章内首字符；拿不到回 null（调用方退章首）。 */
    private fun pageCharStart(chapter: Int, pageIdx: Int, hash: Long): Int? {
        val unit = unitAt(chapter)
        if (unit != null) {
            // 小章整章已排：切片本身就是正典分页。
            if (unit.inProgress == null && unit.layout != null) {
                unit.pageSlices.getOrNull(pageIdx)?.takeIf { it.firstLine >= 0 }?.let { return it.charStart }
            }
            unit.paginationTable?.takeIf { it.paramHash == hash }
                ?.pages?.getOrNull(pageIdx)?.let { return it.charStart }
        }
        // 远章内存里没有表：读盘拿这一页的页首字符（几十到几百字节，落位前只读一次）。
        val store = cacheStore() ?: return null
        val table = runCatching {
            store.read(store.file("book_$bookId", chapter, hash, chapterContentRev(chapter)), chapterContentRev(chapter))
        }.getOrNull()
            ?: return null
        if (table.paramHash != hash) return null
        return table.pages.getOrNull(pageIdx)?.charStart
    }

    /**
     * From [chapter], walks along [direction] to find the first page of the next "content-bearing"
     * chapter (previous/next chapter).
     */
    suspend fun neighborChapterStart(chapter: Int, direction: Int): Pair<Int, PageSlice>? {
        preemptForNavigation()
        var c = chapter
        while (true) {
            c += direction
            if (c !in 0 until chapters.size) return null
            val u = ensureChapterLayout(c) ?: continue
            val m = u.markup ?: continue
            if (m.hasVisibleContent() && u.hasDrawableLayout()) {
                val p = u.firstPage() ?: u.inProgress?.currentSlice ?: run {
                    Logger.w(logTag, "neighbor NULL: ch=$c no page (slices=${u.pageSlices.size} temp=${u.inProgress != null})")
                    continue
                }
                logJumpLanding("neighbor", c)
                evictFarChapters(keep = c)
                return c to p
            }
        }
    }

    /** R8 (S3/D4): jump-landing one-liner — PATH marker + current-params table hit. */
    private fun logJumpLanding(where: String, chapter: Int) {
        // 落位即记账：所有导航落位（开书/目录/进度/邻章/标注）都经由这里记下「眼前那一章」，
        // 远章清扫（[evictFarChapters]）据此绕开它。翻页落位另见 [navigateAdjacentPage]。
        displayedChapter = chapter
        val u = unitAt(chapter) ?: return
        val cw = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val chh = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val hit = u.paginationTable?.paramHash == LayoutParamKey.fromProfile(profile, cw, chh).hash()
        // R20：`where == "open"` 时带上整段 open 的墙钟（`open:` 那行到落位）。
        // 开书行另带锚点（分组用）：那是可比性要件。
        // 非 open 落位不加任何额外标记：那是用户翻页的关键路径，不该塞任何测量负载。
        val tail = if (where == "open" && openT0 > 0L) {
            " openT=${platformNowMs() - openT0}ms anchor=$openAnchor"
        } else ""
        Logger.w(logTag, "jump: $where -> ch=$chapter path=${u.pathMarker} tableHit=$hit temp=${u.inProgress != null}$tail")
        // 落位成功后把"这一页排好的结果"存盘（异步防抖）：下次开书直接拿来画，不再塑形。
        // 落位页取"当前绑定的那一页"（窗口成形记录的首个成形页）；临时表会话的页切点与磁盘表
        // 不同，`capturePageSnapshot` 会自行拒绝。
        val landed = u.inProgress?.currentSlice
            ?: u.pageSlices.getOrNull(u.shapedPageFrom)?.takeIf { it.firstLine >= 0 }
            ?: u.firstPage()
        landed?.let { schedulePageSnapshot(chapter, it.charStart) }
    }

    /** Locates the first page of (or after) [index], skipping chapters that cannot show anything
 *  (no text and no image). Used by the TOC panel to jump to an arbitrary chapter.
 *
 *  [textOnly] keeps the old "first reading page" semantics for `bookStart()`: an illustration-only
 *  chapter (volume cover, plate) is a real page for TOC/flip navigation, but the reader still opens
 *  a fresh book on the first chapter with text. If the whole book has no text (picture book), it
 *  falls back to the first illustration page instead of returning null. */
    suspend fun openChapterStart(index: Int, textOnly: Boolean = false): Pair<Int, PageSlice>? {
        clearFlipDir("chapter-start")
        preemptForNavigation()
        if (chapters.isEmpty()) return null
        var ch = index.coerceIn(0, chapters.size - 1)
        // textOnly 的回退：整本书没有正文（画册）时不能回 null（封面页内前进会变成死键），
        // 退到第一个「有插图」的章——它同样是一页能画出来的内容。
        var imageFallback: Pair<Int, PageSlice>? = null
        while (ch < chapters.size) {
            val unit = ensureChapterLayout(ch)
            val m = unit?.markup
            if (unit != null && m != null) {
                val hasText = m.hasSignificantText()
                val hasContent = unit.hasDrawableLayout() && if (textOnly) hasText else m.hasVisibleContent()
                if (hasContent) {
                    val page = unit.inProgress?.currentSlice ?: unit.firstPage()
                    if (page != null) {
                        logJumpLanding("toc", ch)
                        evictFarChapters(keep = ch)
                        return ch to page
                    }
                    Logger.w(logTag, "toc NULL: ch=$ch no page (slices=${unit.pageSlices.size} temp=${unit.inProgress != null})")
                } else if (textOnly && imageFallback == null && unit.hasDrawableLayout() && m.hasVisibleContent()) {
                    (unit.inProgress?.currentSlice ?: unit.firstPage())?.let { imageFallback = ch to it }
                }
            }
            ch++
        }
        imageFallback?.let { (c, page) ->
            logJumpLanding("toc", c)
            evictFarChapters(keep = c)
            return c to page
        }
        return null
    }

    /**
     * 标注清单跳转：落到包含章内 [anchorChar] 的那一页（不是章首）。
     *
     * 与 [openTocItem] 同构——[preemptForNavigation] 是私有钩子，只有控制器能包这一层；
     * 失败（章越界 / 重排失败）退回 [openChapterStart]。
     */
    suspend fun openAtChar(chapter: Int, anchorChar: Int): Pair<Int, PageSlice>? {
        clearFlipDir("annotation-jump")
        preemptForNavigation()
        if (chapter !in chapters.indices) return null
        return relayoutTo(chapter, anchorChar.coerceAtLeast(0)) ?: openChapterStart(chapter)
    }

    /**
     * 切换审阅视图并按「同一处内容」重新落位，一步完成（底栏「审阅」）。
     *
     * 三件事的顺序是硬性的：
     * 1. **先**在旧空间里把页首换回原书坐标——模式一翻，[originalOffset]/[renderedOffset] 的换算
     *    规则就跟着换，拿新规则去解释旧空间的偏移必然错位；
     * 2. 再翻模式，并按新空间的换算换回锚点；
     * 3. 最后**按锚点行起一张临时页**（大章）或整章重排（短章）落位。切审阅不是普通跳转：
     *    不能一上来优先磁盘表——两套文字的分页页界本来就不同，落到正典页上页首就跳了。大章先给
     *    一张页首不动的临时锚页，随后后台照常排本章正典；章内翻页一直留在临时表，只有跳转、
     *    离开本章、回到章首页才切到磁盘表（S5 口径）。
     *
     * 没修订的章两种视图逐字相同：不重排、不动位置（返回 null，调用方只重绘痕迹）。
     * 模式本来就没变也返回 null。
     */
    suspend fun switchReviewMode(
        on: Boolean,
        chapter: Int,
        renderedCharStart: Int,
    ): Pair<Int, PageSlice>? {
        if (on == reviewMode) return null
        // 往返复用同一个原文锚：当前页首仍是上次落位的那一页（读者没翻页 / 跳转）时，
        // 不再从新空间的页首重新换算——行首取整会让两套空间来回各退一行，反复开关一路往回爬。
        val cached = reviewSwitchAnchor?.takeIf { it.chapter == chapter }
        val samePage = cached != null &&
            (if (on) cached.normalStart else cached.reviewStart) == renderedCharStart
        val original = if (samePage) {
            cached!!.originalChar
        } else {
            originalOffset(chapter, renderedCharStart)
        }
        if (!setReviewMode(on)) return null
        // 本章文字两个空间逐字相同（无修订）：版面与页界都不变，重排只会白刷一次。
        val revised = (revisionMaps[chapter]?.contentRev ?: 0L) != 0L
        if (!revised) {
            reviewSwitchAnchor = null
            // 但**别的章**可能改过：换空间后它们的页数在这一版里还未知，全书页码会整体缺一段
            // （页脚掉成百分比）。补排与本章有没有修订无关，不能跟着早退一起跳过。
            repairMissingPageCounts("review-switch")
            return null
        }
        val target = renderedOffset(chapter, original)
        clearFlipDir("review-switch")
        preemptForNavigation()
        if (chapter !in chapters.indices) return null
        val relocated = relayoutTo(
            chapter,
            target.coerceAtLeast(0),
            // 临时锚页从锚点行起排，页首就是锚点所在行；nearestPageStart 只在磁盘/整章路径选页，
            // 短章整章重排时仍按「页首最接近」选，避免退到上一页。
            nearestPageStart = true,
            // 页首不动：章末倒包会把临时页的页首退到前面几百字，切个视图就像跳了页。
            tailBackfill = false,
            // 大章跳过磁盘命中/快进，先建临时锚页；短章仍整章排（磁盘表就是它的正典）。
            forceTemp = true,
        )
        val landed = relocated ?: openChapterStart(chapter)
        if (relocated != null && landed != null) {
            val landedStart = landed.second.charStart
            reviewSwitchAnchor = ReviewSwitchAnchor(
                chapter = landed.first,
                originalChar = original,
                normalStart = if (on) renderedCharStart else landedStart,
                reviewStart = if (on) landedStart else renderedCharStart,
            )
        } else {
            reviewSwitchAnchor = null
        }
        // 有修订的那几章在**新空间**里页数还未知（旧空间的结论版本对不上）：只补它们，别整书重扫。
        // 放在落位之后：眼前这一章此刻已经有当前空间的表，补排会跳过它。
        repairMissingPageCounts("review-switch")
        return landed
    }

    /**
     * TOC jump honoring the item's in-chapter anchor: lands on the page whose first line is the
     * element carrying [fragment] (a depth>0 subsection, e.g. `#sec3`), instead of the chapter head.
     * Falls back to [openChapterStart] when the fragment is absent/blank, the target heading cannot
     * be resolved, or the chapter isn't content-bearing. Re-anchors pagination at the fragment via
     * [relayoutTo], which covers both the disk-table and the live-temp paths.
     */
    suspend fun openTocItem(index: Int, fragment: String?): Pair<Int, PageSlice>? {
        clearFlipDir("toc-item")
        preemptForNavigation()
        if (fragment.isNullOrBlank() || index !in chapters.indices) return openChapterStart(index)
        val m = ensureMarkup(index) ?: return openChapterStart(index)
        val charStart = styledAnchorChar(index, m, fragment)
            ?: contentFragmentIdCharStart(m, fragment) ?: return openChapterStart(index)
        return relayoutTo(index, charStart) ?: openChapterStart(index)
    }

    /**
     * P4-c2: `<a href>` target at chapter-wide [charOffset] (tap hit-testing entry), or null when
     * the position carries no link or the href is unsupported. Ranges come from the chapter's
     * light prepare ([BoxChapterLayouter.linkRangesAt] — same styled inputs the shaper used);
     * in-book hrefs resolve via [LinkTargets] against the spine, external schemes become
     * [LinkTarget.External]. Null also when the viewport isn't set yet.
     */
    fun linkTargetAt(chapter: Int, charOffset: Int): LinkTarget? {
        val href = linkHrefAt(chapter, charOffset) ?: return null
        val spineHref = book?.spine?.getOrNull(chapter)?.href ?: return null
        val indexByHref = spineIndexByNormalizedHref() ?: return null
        return LinkTargets.resolveLinkTarget(href, chapter, spineHref, indexByHref)
    }

    private data class LinkHit(val href: String, val anchor: MarkupElement?)

    /** 章-wide [charOffset] 处的 `<a href>`（点按命中），无链接回 null。 */
    private fun linkHrefAt(chapter: Int, charOffset: Int): String? = linkAt(chapter, charOffset)?.href

    private fun linkAt(chapter: Int, charOffset: Int): LinkHit? {
        val unit = unitAt(chapter) ?: return null
        bindChapterFor(unit)
        val markup = unit.markup ?: return null
        val bc = layouter as? BoxChapterLayouter ?: return null
        if (viewW <= 0 || viewH <= 0) return null
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val prepare = bc.prepareLight(
            markup, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
            onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) },
            href = chapterHrefOf(unit),
            // 点按的 charOffset 是展示空间：块表与链接区间必须按同一份注入表算（方案 §3.4）。
            notes = notesForLayout(chapter),
            toRendered = { noteAnchorOf(chapter, it) },
        )
        if (prepare.totalBlocks <= 0) return null
        val idx = prepare.blockIndexForChar(charOffset.coerceAtLeast(0))
        // 同一 prepare 的块表自查：blockIndexForChar 给出的 idx 必在 globalCharStarts 内；
        // 为 null 即内部表不一致，记 e（链接仍返回 null，不断整链）。
        val leafStart = prepare.globalCharStarts.getOrNull(idx)?.toInt() ?: run {
            Logger.e(logTag, "linkAt inconsistent tables ch=$chapter idx=$idx blocks=${prepare.totalBlocks}")
            return null
        }
        // Link ranges depend only on params (fresh cascade); the tap only selects the block.
        // Memo per chapter + param hash so repeat taps on one block skip the styled segmentation.
        val rangeKey = currentParamHash()
        if (unit.linkRangeKey != rangeKey) {
            unit.linkRangeCache.clear()
            unit.linkRangeKey = rangeKey
        }
        return unit.linkRangeCache.getOrPut(idx) { prepare.linkAnchorRangesAt(idx) }
            .firstOrNull { charOffset - leafStart in it.start until it.endExclusive }
            ?.let { LinkHit(it.href, it.anchor) }
    }

    /**
     * 脚注弹窗（用户层浮层的数据口）：点按位置命中的书内链接若指向注文，返回注文文本；
     * 普通内链、外链、无链接或抽不出内容时回 null（调用方继续走原来的链接跳转/外链打开）。
     *
     * 目标章可跨章：这里只解析目标章 markup（不排版、不改当前页），抽完恢复当前章上下文。
     */
    suspend fun footnoteAt(chapter: Int, charOffset: Int): FootnoteContent? {
        val sourceUnit = unitAt(chapter) ?: return null
        val hit = linkAt(chapter, charOffset) ?: return null
        val spineHref = book?.spine?.getOrNull(chapter)?.href ?: return null
        val indexByHref = spineIndexByNormalizedHref() ?: return null
        val target = LinkTargets.resolveLinkTarget(hit.href, chapter, spineHref, indexByHref)
            as? LinkTarget.InBook ?: return null
        val fragment = target.fragment?.takeIf { it.isNotBlank() } ?: return null
        if (target.chapterIndex !in chapters.indices) return null
        try {
            val targetRoot = ensureMarkup(target.chapterIndex) ?: return null
            if (!Footnotes.isFootnoteReference(hit.anchor, targetRoot, fragment)) return null
            val targetSpineHref = book?.spine?.getOrNull(target.chapterIndex)?.href.orEmpty()
            return Footnotes.extractContent(targetRoot, fragment) { href ->
                val back = LinkTargets.resolveLinkTarget(href, target.chapterIndex, targetSpineHref, indexByHref)
                back is LinkTarget.InBook && back.chapterIndex == chapter &&
                    back.fragment != null && back.fragment != fragment
            }
        } finally {
            bindChapterFor(sourceUnit)
        }
    }

    /**
     * P4-c2: follows [target] (same-chapter anchor or cross-chapter jump, P2-D closure): a blank
     * fragment lands on the chapter head, otherwise pagination re-anchors at the fragment's char
     * (falling back to the head when unresolvable). Mirrors [openTocItem]'s fallback chain.
     */
    suspend fun openLinkTarget(target: LinkTarget.InBook): Pair<Int, PageSlice>? {
        clearFlipDir("link-target")
        preemptForNavigation()
        if (target.chapterIndex !in chapters.indices) return null
        val fragment = target.fragment
        if (fragment.isNullOrBlank()) return openChapterStart(target.chapterIndex)
        val m = ensureMarkup(target.chapterIndex) ?: return openChapterStart(target.chapterIndex)
        val charStart = styledAnchorChar(target.chapterIndex, m, fragment)
            ?: contentFragmentIdCharStart(m, fragment) ?: return openChapterStart(target.chapterIndex)
        return relayoutTo(target.chapterIndex, charStart) ?: openChapterStart(target.chapterIndex)
    }

    /**
     * P4-c2: [fragment] 在排版字符流中的起始偏移（轻 prepare 同塑形输入；裸文本兜底在外）。
     * 与 [linkTargetAt] 同一 prepare 口径（结构缓存复用，毫秒级），无命中回 null。
     */
    private fun styledAnchorChar(chapter: Int, markup: MarkupElement, fragment: String): Int? =
        lightPrepareForAnchor(chapter, markup)?.anchorCharStart(fragment)

    /** One light prepare per chapter, reused by TOC page-number resolution for every fragment row. */
    private fun lightPrepareForAnchor(chapter: Int, markup: MarkupElement): LightPrepare? {
        val unit = unitAt(chapter) ?: return null
        val bc = layouter as? BoxChapterLayouter ?: return null
        if (viewW <= 0 || viewH <= 0) return null
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val prepare = bc.prepareLight(
            markup, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
            onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) },
            href = chapterHrefOf(unit),
            // 目录 / 片段锚点最后要交给 relayoutTo（展示空间）：这里算出的字符偏移必须是展示空间。
            notes = notesForLayout(chapter),
            toRendered = { noteAnchorOf(chapter, it) },
        )
        return prepare.takeIf { it.totalBlocks > 0 }
    }

    /** Normalized spine-href → chapter index (the [LinkTargets] lookup table for this book).
     *  Built once: the spine is fixed after [open] (one controller per book, R13), so every
     *  link/TOC jump reuses the same map instead of rebuilding it per call. */
    private var spineIndexCache: Map<String, Int>? = null

    /** Book-level spine lookup table (see [spineIndexCache]). */
    fun spineIndexByNormalizedHref(): Map<String, Int>? {
        spineIndexCache?.let { return it }
        val spine = book?.spine ?: return null
        val map = HashMap<String, Int>(spine.size)
        for (item in spine) {
            val (path, _) = LinkTargets.splitFragment(item.href)
            map[LinkTargets.normalizePath(path)] = item.index
        }
        spineIndexCache = map
        return map
    }

    /** The book's table-of-contents tree (empty when absent/unparsed). */
    fun toc(): List<orilumn.reader.data.epub.TocItem> = book?.toc ?: emptyList()

    /**
     * The set of element `id`s (TOC `fragment` targets) whose document-positioned char offset falls
     * within [charStart, charEnd) of [chapter] — i.e. the headings actually on the current page. Used
     * by the TOC drawer to highlight only the current page's headings instead of the whole chapter.
     * Empty when the chapter isn't parsed yet or the page has no headings.
     */
    fun currentPageFragmentIds(chapter: Int, charStart: Int, charEnd: Int): Set<String> {
        val markup = unitAt(chapter)?.markup ?: return emptySet()
        return contentFragmentIdsInPage(markup, charStart, charEnd)
    }

    /** Locates within a chapter: which page a char offset falls in. */
    fun pageForChar(unit: ChapterUnit, charOffset: Int, nearestStart: Boolean = false): PageSlice? {
        val slices = unit.pageSlices
        if (slices.isEmpty()) return null
        // 换空间（正常 ↔ 审阅）落位走这条：两套分页页界各自成立、不必对齐，按「包含」会让
        // 旧页首落在新页末尾时把读者送回上一页，按「页首最接近」才是同一处内容。
        if (nearestStart) return slices.getOrNull(pageNearestStart(slices, charOffset))
        // 锚点落在表外钉到末页：锚点多为外部陈旧输入（保存位点/表漂移），钉住不断链；
        // 但钉住即掩盖，记 w 让漂移可见。
        return slices.firstOrNull { it.charStart <= charOffset && it.charEnd > charOffset }
            ?: slices.last().also {
                Logger.w(logTag, "pageForChar off-table anchor ch=${unit.chapterIndex} char=$charOffset pinned to last page")
            }
    }

    fun unitAt(index: Int): ChapterUnit? = chapters.getOrNull(index)

    /**
     * 整章纯文本（D-18）：与排版共用 [ChapterUnit.prepareResult] 的叶文本投影，同步、无毒副作用。
     *
     * null = 该章尚未 prepare（未打开/已被远章驱逐）；空串是合法的「本章无可排文字」。
     * 调用方（复制/选词/长按）不要为了拿文本去触发开章，避免把一次点按变成昂贵的排版。
     */
    fun chapterText(index: Int): String? = unitAt(index)?.chapterText()

    /** D-18 伴生：与 [chapterText] 同尺的块尾偏移；选区据此不跨块。 */
    fun chapterTextBlockEnds(index: Int): IntArray? = unitAt(index)?.chapterTextBlockEnds()

    /**
     * 本章「中西接缝上被画成零宽的空白字位」（升序，整章偏移）；未就绪返回空表。
     *
     * 文本模型里这些字**还在**（标注 / 进度 / 下标全按原文算），只是排版画成 0 宽。
     * 复制与摘录这类「带走文字」的路径按它摘掉。
     */
    fun chapterTextSeamSpaces(index: Int): IntArray = unitAt(index)?.chapterTextSeamSpaces() ?: IntArray(0)

    // ---- P4-4 Calibre 批注导入（可行性分析 §5）：宿主逐条对账，这层只供定位 ----

    /**
     * 在提示章里解析一条 Calibre 高亮 → 章内**原书空间**区间；解析不出回 null（宿主退摘录兜底）。
     *
     * 基准是**无批注标记**的轻排版：不嵌本地批注标记 → 投影即书本原文（原书空间），
     * 解析结果可直接落库（与本地标注同空间，见 [CalibrePositionResolver]）。
     * 有文本修订的章一律不解析——修订空间与原书空间不同尺，Calibre 的 CFI / 摘录
     * 都指着原书，宁可不定位也不错位（fail-closed，宿主弃掉那条）。
     */
    suspend fun resolveCalibreHighlight(chapter: Int, startCfi: String?, endCfi: String?, text: String?): IntRange? {
        val prep = calibreImportPrep(chapter) ?: return null
        return CalibrePositionResolver(prep).resolve(startCfi, endCfi, text)?.let { it.charStart until it.charEnd }
    }

    /** 提示章的整章文本投影（无批注标记口径，原书空间）；章不可用回 null。摘录兜底用（与摘录归一化同尺）。 */
    suspend fun calibreChapterProjection(chapter: Int): String? = calibreImportPrep(chapter)?.chapterTextProjection()?.text

    /** 导入定位的单条目缓存：有效性 = 章 + markup 引用 + 版式参数哈希，任一不符即重建（自校验，无需外部失效）。 */
    private class CalibrePrepEntry(val chapter: Int, val markup: MarkupElement, val paramHash: Long, val prep: LightPrepare)

    private var calibrePrepCache: CalibrePrepEntry? = null

    private suspend fun calibreImportPrep(chapter: Int): LightPrepare? {
        val unit = unitAt(chapter) ?: return null
        // 修订章一律跳过：Calibre 的 CFI / 摘录指着原书，修订空间不同尺。
        if (revisionMaps[chapter]?.isEmpty == false) return null
        val markup = ensureMarkup(chapter) ?: return null
        val bc = layouter as? BoxChapterLayouter ?: return null
        val contentWidth = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentHeight = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val paramHash = LayoutParamKey.fromProfile(profile, contentWidth, contentHeight).hash()
        calibrePrepCache?.let { cached ->
            if (cached.chapter == chapter && cached.markup === markup && cached.paramHash == paramHash) return cached.prep
        }
        val prep = runCatching {
            bc.prepareLight(
                markup, unit.cssBundle, profile, contentWidth, unit.structureCache, contentHeight,
                onStructureComputed = { h, cw, chh -> saveUnitStructure(unit, h, cw, chh) },
                href = chapterHrefOf(unit),
            )
        }.getOrNull() ?: return null
        calibrePrepCache = CalibrePrepEntry(chapter, markup, paramHash, prep)
        return prep
    }

    /** One page forward within a chapter. A line-anchored slice (not a canonical page) snaps to the
 *  canonical page after the one containing its char, avoiding content skips. */
    fun nextPageInChapter(unit: ChapterUnit, slice: PageSlice): PageSlice? {
        flipDir = 1
        val slices = unit.pageSlices
        val idx = slices.indexOf(slice)
        if (idx >= 0) return slices.getOrNull(idx + 1)
        // 切片身份丢失（relayout 后旧对象）：按 char 模糊续上，不断链；但调用方拿过期
        // slice 翻页即掩盖，记 w。
        val c = slices.indexOfFirst { it.charStart <= slice.charStart && slice.charStart < it.charEnd }
        if (c < 0) return null
        Logger.w(logTag, "nextPageInChapter stale-slice fuzzy ch=${unit.chapterIndex} char=${slice.charStart} → page $c")
        return slices.getOrNull(c + 1)
    }

    /**
     * Finds the page-flip target: first looks for an adjacent page within the chapter; when none
     * exists, crosses chapters (next -> next chapter's first page, previous -> previous chapter's
     * last page). Cross-chapter navigation automatically skips blank/opening chapters with
     * "no valid text", and ensures the target chapter is laid out.
     * @return (target chapter, target page); null when already at the end/beginning boundary.
     */
    suspend fun findAdjacentPage(chapter: Int, slice: PageSlice, direction: Int): Pair<Int, PageSlice>? {
        // P12: every real page turn reports its movement direction to the B2 scan-order tracker —
        // in-chapter (temp/canonical) and out-of-bounds cross-chapter alike, so the whole-book scan
        // follows the reading direction even when the active chapter is a live temp session.
        flipDir = direction
        // P1d: single flip hook — preempts all background shaping below flip priority through
        // the pool (was: scattered R18 cancels). Published products survive; in-flight work
        // abandons at checkpoints and resubmits naturally via skip-fresh positioning.
        notifyFlip()
        // P4: a flip that lands in [chapter] prewarms both neighbors (the chapters a next out-of-bounds
        // flip can enter) on the background P track — so the crossing's parse leaves the flip thread.
        return navigateAdjacentPage(chapter, slice, direction)?.also { (ch, landed) ->
            preflightNeighbors(ch)
            // R7: belt-and-braces B2 dispatch (epoch-deduped no-op unless nothing dispatched yet,
            // e.g. open-prewarm still in flight) — navigation never cancels in-flight work (S7).
            requestWholeBookRelayout()
            // 翻页落位后同上：把新的当前页存成快照（异步防抖，连翻只写最后一页）。
            schedulePageSnapshot(ch, landed.charStart)
        }
    }

    /**
     * **只读**地回答「相邻页是哪个」：不推进引擎指针、不`notifyFlip()`抢占。
     *
     * 供预栅格用（`ReaderHost.peekAdjacent`）。`findAdjacentPage` 有两处副作用，
     * 投机活都不能承受：
     *  - `flipDir = direction`：改全局翻页方向记录（§3.2），会把后台预排的排序带偏；
     *  - `notifyFlip()`：`cancelLowerThan(PRIO_FLIP)` **砍掉所有后台预排**——预栅格
     *    每触发一次就把预排打断一次，于是「预排→预栅格」互相打断，两边都做不成。
     *
     * 指针推进在 `navigateAdjacentPage`（tempNav），预栅格同样不能碰——真机症状
     * 「翻页完成后又跳了一页」（预栅格调 adjacent 把指针多推一格）。
     *
     * 只读路径：从当前窗口直接读相邻页，不做任何推进。读不到（窗口未成形）返回 null，
     * 调用方跳过即可——预栅格失败只影响手感（退化为实时栅格），不影响正确性。
     *
     * **章边界同样只读**（§3.3 的读者视角）：本章内没有 ±1 页（章末/章首）时，按与
     * [crossChapterLanding] 同口径跳过空章，回答**邻章边缘那一页**（前向 = 邻章首页、
     * 后向 = 邻章末页）。判据只看「已装配」：邻章分页表在、且这一页有绘制源
     * （已绑窗口或 `pageCache` 里的页产物），才回答；否则 null。绝不
     * `ensureChapterLayout`/`ensurePageRangeShaped`——那会解析、塑形、绑版式，是落位干的活。
     *
     * 邻章边缘页会被 [prefillEdgePage]（d=1 章外兜底的第二步）提前装配，故稳态下这里能命中。
     */
    suspend fun peekAdjacentPage(chapter: Int, slice: PageSlice, direction: Int): Pair<Int, PageSlice>? {
        val unit = unitAt(chapter) ?: return null
        val ip = unit.inProgress
        if (ip != null) {
            // 增量（临时表）窗口：阅读序为 `Bwd(末) … Bwd(0), Fwd(0), Fwd(1) …`（见 [tempNav] /
            // [TempNavigation.tempNavBackwardPointerStep]）。方向由最近翻页决定：direction>0 = 后一页。
            // 取页在 [tempStateLock] 内做（列表随临时预排增删）；解析出的邻页绘制源一并落入
            // [peekedReadback]，供 UI 线程 [pageLines] 读取——临时表每页各有自己的 layout。
            val neighbour = tempStateLock.withLock {
                val f = ip.forwardPages
                val b = ip.backwardPages
                if (direction > 0) {
                    if (ip.curIsForward) f.getOrNull(ip.curIndex + 1)
                    else if (ip.curIndex > 0) b.getOrNull(ip.curIndex - 1)
                    else f.getOrNull(0)
                } else {
                    if (ip.curIsForward) {
                        if (ip.curIndex > 0) f.getOrNull(ip.curIndex - 1) else b.getOrNull(0)
                    } else {
                        b.getOrNull(ip.curIndex + 1)
                    }
                }
            }
            if (neighbour == null) {
                // 章边界：临时窗口已无 ±1 页 ⇒ 问邻章（只读）。
                Logger.d(logTag, "peek: temp 章边界 ch=$chapter dir=$direction → 查邻章")
                return peekEdgeChapter(chapter, direction)
            }
            peekedReadback = PeekedReadback(
                chapter, neighbour.slice.charStart, neighbour.layout, neighbour.slice, ip, ip.paramHash,
            )
            return chapter to neighbour.slice
        }
        // 磁盘表路径：按 char 定位后读 ±1。窗口内直用 unit.layout；窗口外（增量 1 页窗）
        // 查已装配的 pageCache——它只在排版锁内变更，故读取也在锁内（本方法在 IO 线程，不卡 UI）。
        val pages = unit.pageSlices
        if (pages.isEmpty()) return null
        val idx = pages.indexOfFirst { it.charStart == slice.charStart }
        if (idx < 0) return null
        val nIdx = idx + direction
        val neighbour = pages.getOrNull(nIdx)
        if (neighbour == null) {
            // 章边界：±1 页落在本章之外 ⇒ 问邻章（只读，不推进指针）。
            return peekEdgeChapter(chapter, direction)
        }
        val resolved: Pair<BookLayout, PageSlice> = if (neighbour.firstLine >= 0) {
            (unit.layout ?: return null) to neighbour
        } else {
            layoutMutex.withLock {
                val cached = unit.pageCache[nIdx]?.takeIf { it.paramHash == unit.paramHash } ?: return@withLock null
                val cs = cached.slices.getOrNull(nIdx)?.takeIf { it.firstLine >= 0 } ?: return@withLock null
                cached.layout to cs
            } ?: return null
        }
        peekedReadback = PeekedReadback(
            chapter, neighbour.charStart, resolved.first, resolved.second, null, unit.paramHash,
        )
        return chapter to neighbour
    }

    /**
     * 跨章只读邻页：本章内没有 ±1 页时，回答**邻章边缘那一页**——前向取邻章首页、后向取邻章末页。
     *
     * 只查「已经装配好的东西」，三处都不碰：不推进任何游标/指针、不 `ensureMarkup` 解析、
     * 不塑形/绑版式、不发 `notifyFlip()`。判据逐条对齐落位链（[crossChapterLanding] 与
     * [buildLayout]），这样预栅格备好的像素与真实翻页画的是同一页：
     *  - 空章跳过与 `crossChapterLanding` 同口径（[hasVisibleContent]），但**只在解析态已在时**判
     *    ——为了判空章去解析一章，是投机活不该付的代价；解析态未知就按有内容试，落位自会跳过；
     *  - 分页表必须与**当前版式参数**新鲜（`paramHash` + `contentRev`，与 [buildLayout] 同源）；
     *  - 这一页必须有绘制源：已绑窗口覆盖它，或 `pageCache` 里有装配产物。两者皆无 ⇒ null
     *    （版式没塑出来就画不了，预栅格只能放弃）。
     *
     * 活会话章（`inProgress != null`）直接放弃：它的页来自临时表，与磁盘表页界无关，落位会
     * 走 tempNav 那条路，不在本方法的职责内。
     */
    private suspend fun peekEdgeChapter(fromChapter: Int, direction: Int): Pair<Int, PageSlice>? {
        val hash = currentParamHash()
        var index = fromChapter + direction
        var hops = 0
        while (index in 0 until chapters.size && hops < PEEK_EDGE_MAX_HOPS) {
            val u = unitAt(index) ?: return null
            if (u.inProgress != null) return null
            if (u.markup?.hasVisibleContent() == false) {
                index += direction
                hops++
                continue
            }
            val table = u.paginationTable?.takeIf {
                it.paramHash == hash && it.contentRev == chapterContentRev(index)
            }
            if (table == null || table.pages.isEmpty()) {
                Logger.d(logTag, "peek: 邻章 ch=$index 无新鲜分页表（未装配）dir=$direction")
                return null
            }
            val pageIdx = if (direction > 0) 0 else table.pages.size - 1
            val rec = table.pages.getOrNull(pageIdx) ?: return null
            val resolved = layoutMutex.withLock {
                val s = u.pageSlices.getOrNull(pageIdx)?.takeIf {
                    pageIdx >= u.shapedPageFrom && pageIdx < u.shapedPageTo &&
                        it.firstLine >= 0 && it.lastLineExclusive > it.firstLine &&
                        it.charStart == rec.charStart
                }
                val boundLayout = u.layout
                if (s != null && boundLayout != null) {
                    boundLayout to s
                } else {
                    val cached = u.pageCache[pageIdx]?.takeIf { it.paramHash == hash } ?: return@withLock null
                    val cs = cached.slices.getOrNull(pageIdx)?.takeIf {
                        it.firstLine >= 0 && it.lastLineExclusive > it.firstLine &&
                            it.charStart == rec.charStart
                    } ?: return@withLock null
                    cached.layout to cs
                }
            }
            if (resolved == null) {
                Logger.d(
                    logTag,
                    "peek: 邻章 ch=$index page=$pageIdx 表在但版式未装配（无页产物）dir=$direction",
                )
                return null
            }
            peekedReadback = PeekedReadback(
                index, rec.charStart, resolved.first, resolved.second, null, hash,
            )
            Logger.d(logTag, "peek: 跨章 ch=$fromChapter→$index page=$pageIdx char=${rec.charStart} dir=$direction")
            return index to resolved.second
        }
        return null
    }

    /**
     * 翻页落位（章内 / 跨章 / 临时表 / 磁盘表全部经此）：先落位，落成即记下「眼前那一章」，
     * 供远章清扫绕开（见 [displayedChapter]）。落位失败（返回 null，界面回滚原页）不改记账——
     * 原页仍是眼前那一页，绝不能因为一次失败的翻页把它清掉。
     */
    private suspend fun navigateAdjacentPage(chapter: Int, slice: PageSlice, direction: Int): Pair<Int, PageSlice>? =
        navigateAdjacentPageInner(chapter, slice, direction)?.also { displayedChapter = it.first }

    /** The actual adjacent-page navigation (direction already tracked by [findAdjacentPage] — see P12). */
    private suspend fun navigateAdjacentPageInner(chapter: Int, slice: PageSlice, direction: Int): Pair<Int, PageSlice>? {
        val unit = unitAt(chapter) ?: run {
            Logger.w(logTag, "flip: FAIL 源章不存在 ch=$chapter")
            return null
        }
        // 修复 R1（出生窗）：若一个锚流正在出生（inProgress 尚未绑定、tempBirth 挂起），等待出生
        // 提交（至多 ~3×800ms）后再重读状态导航，否则对半初始化窗口的 tempNav/按需成形会把
        // on-demand 页塞进即将成为 forwardPages[0] 的位置（重复块/回跳）。多次出生则逐次等待。
        var birthGuard = 0
        while (unit.inProgress == null && unit.tempBirth != null && birthGuard++ < 3) {
            unit.tempBirth?.let { withTimeoutOrNull(800L) { it.await() } }
        }
        // ─── PERMANENT FLIP DIAGNOSTIC: dump every key state before any branch ───
        // Tag = Orilumn.FLIP so `adb logcat -s Orilumn.FLIP:W` gives clean flip traces.
        val flipTag = "Orilumn.FLIP"
        val layoutLc = unit.layout?.lineCount ?: -1
        val tempLc = unit.tempRenderLayout?.lineCount ?: -1
        val pt = unit.paginationTable
        val ps = unit.pageSlices
        val ps0 = ps.firstOrNull()
        val psN = ps.lastOrNull()
        val ip = unit.inProgress
        // 页首缺口（§12.9 v4）：本片首行之上**仍画在本页**的那段（重路径=整章布局，t=临时窗口布局）。
        // 排障「侧栏/有背景的父容器里第一段被推走或被裁」时直接读这里：值应等于
        // 容器 padding-top + 首子 margin-top + 首子 padding-top（§12.9），两路必须同值。
        fun BookLayout.topLeadOf(firstLine: Int): Int =
            if (firstLine in 0 until lineCount) getPageTopLead(firstLine) else -1
        val topLeadF = unit.layout?.topLeadOf(slice.firstLine) ?: -1
        val topLeadT = unit.tempRenderLayout?.topLeadOf(slice.firstLine) ?: -1
        Logger.w(flipTag, "FLIP dir=$direction ch=$chapter title=${unit.title?.take(16) ?: "-"} " +
            "|slice[${slice.firstLine},${slice.lastLineExclusive})char[${slice.charStart},${slice.charEnd})blk[${slice.blockStart},${slice.blockEndExclusive})] " +
            "|inProgress=${ip != null}${ip?.let{"anchorBlk=${it.anchorBlockStart} anchorLineCh=${it.anchorLineCharStart} curFwd=${it.curIsForward} curIdx=${it.curIndex} head=${it.headReached} fwdPages=${it.forwardPages.size} bwdPages=${it.backwardPages.size} shapedFwdTo=${it.shapedForwardTo} fwd=[${tempWinSpans(it.forwardPages)}] bwd=[${tempWinSpans(it.backwardPages)}]"} ?: ""} " +
            "|diskTable=${pt != null}${pt?.let{"pages=${it.pages.size} tableParam=${it.paramHash}"} ?: ""} " +
            "|layoutLC=$layoutLc tempLC=$tempLc " +
            "|pageSlices=${ps.size}${ps0?.let{" f[${it.charStart},${it.charEnd})"} ?: ""}${psN?.let{" l[${it.charStart},${it.charEnd})"} ?: ""} " +
            "|topLead=f:$topLeadF t:$topLeadT " +
            "|laidOut=${unit.laidOut} paramHash=${unit.paramHash} path=${unit.pathMarker}")
        // Anchor temp streaming: navigate the whole-block temp pages instead of pageSlices indices.
        val inProgress = unit.inProgress
        val tempExhausted = inProgress != null
        inProgress?.let { ip ->
            locateTempPosition(ip, slice)
            tempNav(unit, ip, slice, direction)?.let {
                // A successful in-chapter flip moved the reading position — replenish the bidirectional
                // ahead window so the next flip stays pre-shaped (整改 E), steering the fill toward the
                // reader's direction of travel. Skip once the temp session handed off to canonical
                // (clearInProgress), where there is nothing left to prefill.
                if (unit.inProgress === ip) {
                    scheduleTempPrefill(unit, ip, direction)
                    // 原则 §3.3：d=1 邻页越出本章则加急整章排邻章（临时表侧）。
                    scheduleTempEdgePrefill(unit, ip)
                    // 原则 §3.4：**指针每移动一次**都要重算「目标页距章首 d」——这才是 BOOST 的
                    // 主触发点。锚点页出生时 d=0（在章首页，不升档），读者前翻一次落到第 2 页，
                    // 此时 d 才变成 1。此前钩子只挂在 [stepTempPrefill] 的 fillBackward 上，
                    // 而前翻时章首页**已经在窗口里**（backwardMissing 为 false），fillBackward 压根
                    // 不执行，钩子永远不跑 —— 实测平板 BOOST 一次都不触发，就是这里。
                    maybeBoostB1ForHeadProximity(unit, ip)
                }
                return it
            }
            // tempNav returned null — the temp stream reached its boundary (headReached or tail).
            // Do NOT fall through to pageSlices: prepareRelayout intentionally keeps the old disk
            // slices around to avoid a flash-of-white during the relayout, but they carry stale page
            // breaks from the previous typographic params. Skipping pageSlices here means a
            // head/tail-boundary flip during an active temp session goes straight to cross-chapter
            // (S5: 离开→废除临时表、启用磁盘分页表) instead of mis-identifying the current slice in
            // stale pageSlices and wandering onto wrong pages.
            // R2: reason + pointer + window ride along so a one-page-becomes-one-chapter flip names its branch.
            Logger.w(logTag, "tempNav null → skip pageSlices fallthrough ch=${unit.chapterIndex} dir=$direction " + tempWindowDiag(ip))
        }
        if (tempExhausted) {
            // Short-circuit straight to cross-chapter, bypassing both line-continuous and pageSlices
            // lookups — both hold stale data during an active temp relayout.
            Logger.w(logTag, "flip: 无章内页，开始跨章 dir=$direction from ch=$chapter")
            finalizeTempSession(unit)
            // Cross-chapter
            return crossChapterLanding(chapter, direction)
        }
        // Line-continuous temp pagination (blockStart<0 marks a line-anchored slice): keep tiling the
        // whole-chapter layout contiguously (next from the current end line, prev to the current start
        // line) so navigation never falls into the middle of a standard page. Stays active until the
        // chapter head/leaving (which then falls through to standard/cross-chapter).
        if (slice.blockStart < 0) {
            val layout = unit.layout
            if (layout != null) {
                val ch = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
                if (direction < 0) {
                    // Backward: the previous page ends at the current top line. If that page reaches
                    // the chapter head (starts at line 0), drop the line-continuous paging and use the
                    // STANDARD first page — it fills with following content per the pager's break rules,
                    // so the chapter's first page never ends with a big blank bottom.
                    val next = backwardPageTo(layout, slice.firstLine, ch)
                    if (next != null && next.firstLine == 0) {
                        unit.pageSlices.firstOrNull()?.let { return chapter to it }
                    }
                    if (next != null) {
                        Logger.w(logTag, "flip: temp-line dir=$direction -> ${ctx(unit)} " +
                            "char=[${next.charStart},${next.charEnd}) lines=[${next.firstLine},${next.lastLineExclusive})")
                        return chapter to next
                    }
                } else {
                    val next = forwardPageFrom(layout, slice.lastLineExclusive, ch)
                    if (next != null) {
                        Logger.w(logTag, "flip: temp-line dir=$direction -> ${ctx(unit)} " +
                            "char=[${next.charStart},${next.charEnd}) lines=[${next.firstLine},${next.lastLineExclusive})")
                        return chapter to next
                    }
                }
            }
        }
        val srcIdx = unit.pageSlices.indexOf(slice)
        Logger.w(logTag, "flip: src ${ctx(unit)} page=$srcIdx/${unit.pageSlices.size} kind=${pageKind(slice)} charStart=${slice.charStart}")
        val inChapter = if (direction > 0) nextPageInChapter(unit, slice)
        else prevPageInChapter(unit, slice)
        if (inChapter != null) {
            val i = unit.pageSlices.indexOf(inChapter)
            Logger.w(logTag, "flip: 章内 dir=$direction -> ${ctx(unit)} page=$i/${unit.pageSlices.size}")
            // Ensure the target page is shaped (disk-hit incremental path may have skipped it).
            // R5/S3: a flip-time rebuild must never head-lift (post-invalidate edge on pages 2–5).
            ensureChapterLayout(chapter, inChapter.charStart, headLift = false)
            // ensure 后重取：i 越界即锁间隙竞态（表被替换），此前静默用旧页，记 w 可见。
            val fresh = unit.pageSlices.getOrNull(i)
            if (fresh == null) Logger.w(logTag, "flip:章内重取越界 ch=$chapter i=$i/${unit.pageSlices.size} → fallback stale page")
            return chapter to (fresh ?: inChapter)
        }
        Logger.w(logTag, "flip: 无章内页，开始跨章 dir=$direction from ch=$chapter srcIdx=$srcIdx/${unit.pageSlices.size}")
        // Leaving the chapter abandons its temp pagination and enables the disk (canonical) table per S5
        // ("离开→废除临时表、启用磁盘分页表"). Binding on leave (never mid-chapter) avoids re-rendering the
        // page in place / flashing while the temp session is still the live pagination.
        finalizeTempSession(unit)

        // Cross-chapter
        return crossChapterLanding(chapter, direction)
    }

    /** One page backward within a chapter. A line-anchored slice (not a canonical page) snaps to the
 *  canonical page CONTAINING its char (showing the content above it, no skip); normal pages go -1. */
    fun prevPageInChapter(unit: ChapterUnit, slice: PageSlice): PageSlice? {
        flipDir = -1
        val slices = unit.pageSlices
        val idx = slices.indexOf(slice)
        if (idx > 0) return slices.getOrNull(idx - 1)
        if (idx == 0) return null
        // line-anchored: return the canonical page that contains the anchor char (see above content).
        val c = slices.indexOfFirst { it.charStart <= slice.charStart && slice.charStart < it.charEnd }
        return if (c >= 0) slices[c] else null
    }

    // ---- Utilities ----

    private fun readChapter(index: Int): MarkupElement? {
        val t0 = platformNowMs()
        val spine = book?.spine?.getOrNull(index) ?: return null
        // Bind this chapter's href on the BoxChapterLayouter so subsequent drawables can resolve
        // relative <img src> paths against the chapter's directory.
        (layouter as? BoxChapterLayouter)?.bindChapterContext(spine.href)
        val text = reader.readText(spine.href) ?: return null
        val parsed = converter.convertWithStyles(text)
        if (parsed != null) {
            // Collect the chapter's stylesheets (embedded <style> + linked css) for the cascade step.
            unitAt(index)?.cssBundle = buildCssBundle(spine.href, parsed)
            Logger.w(logTag, "readChapter ch=$index len=${text.length} css=${unitAt(index)?.cssBundle?.cssTexts?.size ?: 0} t=${platformNowMs() - t0}ms")
            return parsed.tree
        }
        // Malformed XML: fall back to plain text (no stylesheet sources).
        unitAt(index)?.cssBundle = null
        Logger.w(logTag, "readChapter ch=$index len=${text.length} FALLBACK t=${platformNowMs() - t0}ms")
        val plain = stripTags(text)
        return MarkupElement("body", children = listOf(MarkupElement("#text", text = plain)))
    }

    /** Assembles a chapter's CSS sources: embedded `<style>` blocks first, then linked stylesheets
     * resolved relative to the chapter and read through the epub reader (missing/malformed ones are
     * skipped, so a bad author stylesheet never breaks layout).
     * P2: 每份源记录基准 href（嵌入＝章节，链接＝样式表）并递归内联 `@import`
     * （防环＋限深＋媒体条件按当前视口；视口未知即只内联无条件导入）。 */
    private fun buildCssBundle(spineHref: String, parsed: ParsedChapter): CssBundle {
        // P2: @import 媒体条件按内容区视口求值（与排版 parse 同值）。
        val contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        val viewport = orilumn.reader.engine.css.CssViewport(contentW, contentH)
        return ImportStructures.collectChapterCssTexts(reader, spineHref, parsed, viewport)
    }

    private fun stripTags(html: String): String =
        html.replace(Regex("<[^>]*>"), "").replace(Regex("\\s+"), " ")

    /** Unified chapter context: `[ch{i} title hrefName]`, to spot which chapter a log entry
     * refers to at a glance. */
    private fun ctx(unit: ChapterUnit?): String =
        unit?.let { "[ch${it.chapterIndex} ${it.title.ifEmpty { "(无标题)" }} ${it.hrefName}]" }
            ?: "[ch- 无]"

    /** Context by chapter index (works for callers before chapters exist/are laid out). */
    private fun ctx(index: Int): String = ctx(unitAt(index))

    /** Chapter context exposed to the UI layer for logging. */
    fun ctxPublic(index: Int): String = ctx(unitAt(index))

    /** Chapter title: the first heading (`h1`–`h6`) node's own text, whitespace-normalized; empty
     *  when the chapter carries no heading (callers fall back to the href name / "第 N 章").
     *
     *  只取标题元素自身文本，**绝不**把正文并进来：早先取「全树前 20 字」，而章节树的第一段
     *  正文紧跟着标题，于是顶栏章节名后面挂着一截正文（读起来像标题没写完）。 */
    private fun chapterTitle(markup: MarkupElement): String {
        val heading = firstHeading(markup) ?: return ""
        return collectText(heading).trim().replace(Regex("\\s+"), " ").take(20)
    }

    /** First heading node in document order (depth-first pre-order), or null when the tree has none. */
    private fun firstHeading(el: MarkupElement): MarkupElement? {
        if (el.tag in HEADING_TAGS) return el
        for (c in el.children) firstHeading(c)?.let { return it }
        return null
    }

    /** Page-location description, e.g. `pages[0..1)line0-3`; "(无页)" when there is no page. */
    private fun pageKind(slice: PageSlice?): String =
        slice?.let { "page[${it.firstLine},${it.lastLineExclusive})char[${it.charStart},${it.charEnd})" }
            ?: "(无页)"

    private fun log(msg: String) {
        Logger.d(logTag, msg)
    }

    /** P12 probe/test accessors (follow the [tempWindowSnapshot] precedent): the B2 scan-order helper
     *  (the exact order the whole-book coroutine will use) and the tracked reading direction as driven
     *  by the real flip entries.
     *  C2-P2b-4: public (was `internal`; `:app` probe tests live across the module seam). */
    fun remainingScanOrder(current: Int): List<Int> =
        orderRemainingChapters(chapters.size, current, flipDir)

    fun currentFlipDir(): Int = flipDir

    /** P4 probe accessor: whether [chapter]'s markup + light structure were prepped under the current
     *  param cycle on the background P track (preflightReadiness holds a key). */
    /** C2-P2b-4: public probe hook (was `internal`; `:app` probe tests live across the module seam). */
    fun isChapterPreflightReady(chapter: Int): Boolean = preflightReadiness.containsKey(chapter)
}

/** Page anchor (stable handle for locating a relayout). */
data class PageAnchor(val chapter: Int, val char: Int)

/** Orders the non-current chapters for the whole-book B2 scan (R7): strict absolute-distance
 *  interleave from [current] (1-away both sides, then 2-away, …); ties at the same distance are
 *  broken by [direction] (the side the reader is heading toward first). A flip-out-of-bounds
 *  always lands near, so the nearest chapters complete first regardless of travel direction.
 *  Pure — correctness never depends on the visit order; a cancel still exits within ≤1 chapter
 *  granularity via the per-chapter checkpoints (P7/P13).
 *
 *  @param total     chapter count
 *  @param current   the active chapter (skipped by the caller regardless — B1 owns its pass)
 *  @param direction the reader's movement: >= 0 = forward side first on ties, < 0 = backward first
 */
/** C2-P2b-4: public probe hook (was `internal`; `:app` probe tests live across the module seam). */
/** Chapter scan order for the whole-book B2 pass: strict |chapter distance| interleave from
 *  [current], the direction side first at each distance ([direction] >= 0 = tailward, so the
 *  no-record state 0 orders exactly as +1 does — see [flipDir]). */
fun orderRemainingChapters(total: Int, current: Int, direction: Int): List<Int> {
    val out = ArrayList<Int>(maxOf(0, total - 1))
    var d = 1
    while (out.size < total - 1) {
        val fwd = current + d
        val bwd = current - d
        if (direction >= 0) {
            if (fwd < total) out.add(fwd)
            if (bwd >= 0) out.add(bwd)
        } else {
            if (bwd >= 0) out.add(bwd)
            if (fwd < total) out.add(fwd)
        }
        d++
    }
    return out
}

/** The visible-char stream of [el]'s subtree in document order, sliced to `[from, to)`. This is the
 *  exact offset space the pagination tables use — `img` occupies exactly one slot, `br` one "\n" —
 *  mirroring [orilumn.reader.engine.laying.NormalFlowLayout.visibleCharAdvance] on `HIDDEN_NONE` (the same
 *  premise the light/disk pagination paths run under), so [PageSlice.charStart]/[charEnd] slice it
 *  directly. Debug-only page-content dump. */
internal fun extractVisiblePageText(el: MarkupElement, from: Int, to: Int): String {
    if (to <= from) return ""
    val sb = StringBuilder(minOf(300, to - from))
    var pos = 0
    fun walk(node: MarkupElement) {
        if (pos >= to) return
        when {
            orilumn.reader.engine.laying.NormalFlowLayout.isReplaceable(node) -> {
                if (pos >= from) sb.append('\uFFFC')
                pos++
            }
            node.isText -> {
                val n = node.text.length
                val lo = maxOf(from, pos)
                val hi = minOf(to, pos + n)
                if (lo < hi) sb.append(node.text, lo - pos, hi - pos)
                pos += n
            }
            node.tag == "br" -> {
                if (pos >= from) sb.append('\n')
                pos++
            }
            else -> for (c in node.children) walk(c)
        }
    }
    walk(el)
    return sb.toString()
}

/**
 * Debug dump of the currently displayed page — written so the reader can cross-check what is on
 * screen against the log:
 *  1) incremental-temp (`TEMP-INCR`) vs disk-table (`DISK-INCR`/`DISK-FULL`) vs full-chapter mode;
 *  2) the disk table's pagination position of this page (page count + index + the table record);
 *  3) this page's page number relative to the chapter head (head = 1, next = 2, …;
 *     "?(无盘表)" when the disk table hasn't landed yet);
 *  4) the visible text actually on the page (head/tail window; `[img]` = one image slot) plus a
 *     preview of the NEXT page's opening chars.
 * Critically it also dumps the **draw layout's authoritative char range** — the exact char range
 * of the lines the renderer paints (`drawChar=[c,d) drawLC=N`) — so "slice label char range" vs
 * "actually drawn char range" can diverge visibly when the label is stale/snapped (the usual cause
 * of log-content ≠ screen-content). `!!CHAR-DIFF` fires when they disagree; `!!SEAM-GAP` /
 * `!!SEAM-OVERLAP` fire when consecutive flips leave content between pages un-rendered.
 * Tag = `Orilumn.DBGPAGE`, filter with `adb logcat -s Orilumn.DBGPAGE:W`.
 */
internal fun debugCurrentPage(unit: ChapterUnit?, slice: PageSlice?) {
    val tag = "Orilumn.DBGPAGE"
    val s = slice ?: run { Logger.w(tag, "slice=null"); return }
    val u = unit ?: run { Logger.w(tag, "slice=[${s.charStart},${s.charEnd}) unit=null"); return }
    val ch = u.chapterIndex
    val table = u.paginationTable
    val ip = u.inProgress
    val markup = u.markup

    // 1) 当前页实际由哪张分页表产生 —— 这是判断内容对不对的前提。
    val src = when {
        ip != null -> "TEMP(临时锚点窗口表)"
        table != null && u.shapedPageFrom >= 0 -> "DISK-WIN(盘表+窗口成形)"
        table != null -> "DISK(盘表全量)"
        u.layout != null && u.pageSlices.isNotEmpty() -> "FULL(整章布局)"
        else -> "NONE(未布局)"
    }

    // 2) 当前**实际使用**的那张表的分页位置（TEMP 下盘表只是参考，不参与绘制）。
    val tempN = ip?.let { it.forwardPages.size + it.backwardPages.size } ?: 0
    val tempIdx = ip?.let { p ->
        if (p.curIsForward) p.backwardPages.size + p.curIndex else p.backwardPages.size - 1 - p.curIndex
    } ?: -1
    val diskIdx = table?.let { pageIndexForChar(it.pages, s.charStart) } ?: -1
    val diskRec = table?.let { it.pages.getOrNull(diskIdx) }
    val diskAligned = diskRec?.let { r -> r.charStart == s.charStart && r.charEnd == s.charEnd } ?: false
    val diskRef = if (table != null) {
        "diskRef=${diskIdx + 1}/${table.totalPages}" +
            (diskRec?.let { r -> "char[${r.charStart},${r.charEnd})blk[${r.blockStart},${r.blockEndExclusive})" } ?: "(越界)") +
            (if (diskAligned) "(同页)" else "(不同页,仅参考)")
    } else "diskRef=-"

    val srcPos = when {
        ip != null -> {
            val p = ip
            "srcTable=TEMP tempPages=$tempN tempIdx=${tempIdx + 1}/$tempN" +
                " side=${if (p.curIsForward) "fwd" else "bwd"}[${p.curIndex}]" +
                " anchorBlk=${p.anchorBlockStart} anchorLineChar=${p.anchorLineCharStart}" +
                " winBlk=[${s.blockStart},${s.blockEndExclusive})" +
                " shapedFwdTo=${p.shapedForwardTo} headReached=${p.headReached} headLanded=${p.headLanded}" +
                " $diskRef"
        }
        table != null -> "srcTable=DISK diskPages=${table.totalPages} diskPageIdx=$diskIdx rec=" +
            (diskRec?.let { r -> "char[${r.charStart},${r.charEnd})blk[${r.blockStart},${r.blockEndExclusive})" } ?: "(越界)") +
            (if (!diskAligned) "!!MISMATCH-当前切片≠表页" else "")
        else -> "srcTable=FULL pageSlices=${u.pageSlices.size}"
    }

    // 页码：TEMP 下盘表只是参考，真实页号未知
    val pageNo = when {
        ip != null && table != null -> "?/?(temp第${tempIdx + 1}页; $diskRef)"
        ip != null -> "?/?(temp第${tempIdx + 1}页)"
        table != null -> "${diskIdx + 1}/${table.totalPages}"
        else -> "?(无盘表)"
    }

    // 5) 渲染器真正绘制的布局 (tempRenderLayout : unit.layout)，以及它画出的行的实际 char 范围。
    //    这是"屏幕内容"的权威来源 —— 若与 slice 标签不一致，说明标签是快照/钉死的，日志文本≠屏幕。
    val drawLayout = u.tempRenderLayout ?: u.layout
    var drawChar: Pair<Int, Int>? = null
    var drawRangeNote = ""
    if (drawLayout != null && s.firstLine >= 0 && s.lastLineExclusive > s.firstLine) {
        if (s.lastLineExclusive - 1 < drawLayout.lineCount) {
            val d0 = drawLayout.getLineStart(s.firstLine)
            val dn = drawLayout.getLineEnd(s.lastLineExclusive - 1)
            drawChar = d0 to dn
            drawRangeNote = "drawChar=[$d0,$dn)drawLC=${drawLayout.lineCount}" +
                if (d0 != s.charStart || dn != s.charEnd) "!!CHAR-DIFF" else ""
        } else {
            drawRangeNote = "!!drawOutOfRange(slice线超出draw布局 lineCount=${drawLayout.lineCount})"
        }
    } else {
        drawRangeNote = "drawChar=-"
    }
    // 用权威 draw 范围抽取内容（回退到 slice 标签），保证日志文本与屏幕像素一致。
    val drawFrom = drawChar?.first ?: s.charStart
    val drawTo = drawChar?.second ?: s.charEnd

    // 3) 当前页内容：**直接从绘制布局回读**（与 renderer 同一坐标空间，绝不可能与屏幕漂移）。
    //    仅当没有绘制布局时，才退回整树遍历（该遍历与引擎叶子空间有漂移，仅供参考）。
    val totalChars = markup?.let { orilumn.reader.engine.laying.NormalFlowLayout.visibleCharAdvance(it).toInt() } ?: -1
    val drawText = if (drawLayout != null && s.firstLine >= 0 && s.lastLineExclusive > s.firstLine &&
        s.firstLine < drawLayout.lineCount
    ) ((drawLayout as? orilumn.reader.engine.skia.PagedLayout)?.debugPageText(s.firstLine, s.lastLineExclusive) ?: "") else ""
    val contentFromDraw = drawText.isNotEmpty()
    val content = if (contentFromDraw) drawText
    else markup?.let { extractVisiblePageText(it, drawFrom.coerceAtLeast(0), drawTo.coerceAtLeast(drawFrom)) } ?: ""
    // 下一页开头：同一绘制布局里紧随其后的几行（真实绘制文本）；无绘制布局时退回遍历。
    val nextPreview = if (drawLayout != null && s.lastLineExclusive in 0 until drawLayout.lineCount) {
        (drawLayout as? orilumn.reader.engine.skia.PagedLayout)?.debugPageText(s.lastLineExclusive, minOf(s.lastLineExclusive + 8, drawLayout.lineCount)) ?: ""
    } else if (markup != null) {
        extractVisiblePageText(markup, drawTo.coerceAtLeast(0), (drawTo + 80).coerceAtMost(totalChars.coerceAtLeast(0)))
    } else ""

    fun view(str: String) = str.replace("\uFFFC", "[img]").replace("\n", "\\n")
    val headPart = view(content.take(150))
    val tailPart = view(content.takeLast(150))
    val previewPart = view(nextPreview)
    val truncated = content.length > 150

    // 6) 相邻翻页接缝：上一显示页的 charEnd 与当前页 charStart 的差 —— >0 表示中间丢了内容，
    //    <0 表示重叠。跨章/同页重绘不算。
    var seam = ""
    val prev = dbgLastPage
    if (prev.chapter == ch && prev.charEnd >= 0 && prev.charStart >= 0 && prev.charStart != s.charStart) {
        val dx = s.charStart - prev.charEnd
        seam = " seam(curPrevEnd=$prev.charEnd→${s.charStart})=$dx" +
            when {
                dx == 0 -> ""
                // 只有相邻翻页（缝隙量级 <= SEAM_ADJACENT_MAX）才判为丢/重；更大的位移是跨页跳转/定位，不是缝。
                kotlin.math.abs(dx) <= SEAM_ADJACENT_MAX ->
                    if (dx > 0) "!!SEAM-GAP" else "!!SEAM-OVERLAP"
                else -> "(jump)"
            }
    }
    dbgLastPage = DbgLastPage(ch, s.charStart, s.charEnd)

    Logger.w(tag, "PAGE|ch=$ch ${u.title?.take(8) ?: "-"} src=$src" +
        "|slice char[${s.charStart},${s.charEnd})" +
        (if (s.firstLine >= 0) " line[${s.firstLine},${s.lastLineExclusive})" else "") +
        " blk[${s.blockStart},${s.blockEndExclusive})" +
        "|$srcPos" +
        " pageNo=$pageNo totalChars=$totalChars" +
        "|$drawRangeNote$seam" +
        "|content(${if (contentFromDraw) "draw" else "markup!"}) len=${content.length} head=${headPart}" +
        (if (truncated) " ...tail=${tailPart}" else "") +
        "|nextStart=${previewPart}")
}

/** Last displayed page, for the cross-flip seam check in [debugCurrentPage]. */
private data class DbgLastPage(val chapter: Int, val charStart: Int, val charEnd: Int)

/** A seam delta at or below this many chars is treated as an adjacent flip (gap/overlap); a larger
 *  jump is a page seek/locate and is not flagged as dropped content. */
private const val SEAM_ADJACENT_MAX = 300

/** 跨章只读邻页（[BookDocumentController.peekAdjacentPage]）最多跳过几章空章：
 *  防御坏书（整本空章）时线性扫全书；读者侧只需要"下一步那一章"。 */
private const val PEEK_EDGE_MAX_HOPS = 4

private var dbgLastPage: DbgLastPage = DbgLastPage(-1, -1, -1)