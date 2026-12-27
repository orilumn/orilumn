package orilumn.reader.desktop

import orilumn.reader.data.annotation.CalibreSyncOutcome
import orilumn.reader.data.font.FontEntry
import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.data.settings.withStyleProbesFrom
import orilumn.reader.ui.reader.FontScanProgress
import orilumn.reader.ui.reader.ReaderAnnotationPanel
import orilumn.reader.ui.reader.ReaderBookmarkPanel
import orilumn.reader.ui.reader.ReaderHost
import orilumn.reader.ui.reader.ReaderPanelPage
import orilumn.reader.ui.reader.ReaderPos
import orilumn.reader.ui.reader.ReaderRevisionPanel
import orilumn.reader.ui.reader.ReaderScreen
import orilumn.reader.ui.reader.ReaderSettingsPanel
import orilumn.reader.ui.reader.ReaderSidePanel
import orilumn.reader.ui.reader.ReaderTocBody
import orilumn.reader.ui.reader.SnapshotReaderHost
import orilumn.reader.ui.reader.TextRevisionDeleteOutcome
import orilumn.reader.ui.reader.ThemePreset
import orilumn.reader.ui.reader.chapterTitlesOf
import orilumn.reader.ui.reader.addBookmarkAt
import orilumn.reader.ui.filemanager.FileManagerHost
import orilumn.reader.ui.filemanager.FileManagerKind
import orilumn.reader.ui.filemanager.FileManagerMode
import orilumn.reader.ui.filemanager.FileManagerRequest
import orilumn.reader.ui.filemanager.FileManagerScreen
import orilumn.reader.ui.shelf.ShelfBook
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import okio.Path.Companion.toPath

/**
 * S32 桌面阅读视图：窗口级组装（`ReaderScreen` + 设置抽屉 + 目录/标注侧边抽屉）。
 *
 * 状态机（最小壳口径）：
 * - 换书/session 变化 → 重建 [DesktopReaderHost]（`remember` 键），`ReaderScreen` 经
 *   `LaunchedEffect(host)` 重新 `open()` 并落到锚点（存档定位 / 目录跳转目标）；
 * - 视口变化（拉窗口 / 拖分栏）→ **不重建宿主**：按帧换视口 + 本章轻刷新，松手后才清旧分页表
 *   并整书重排（视图内「视口两段式」，与调参同构）；
 * - 排版设置变化 → 宿主两段式原位重排（R15：150ms 防抖轻刷新 + 800ms 静默全套），经 `externalPos` +
 *   `contentRevision` 推送阅读面（对齐平板 tick 轻刷新 + 关面板全套口径）；
 * - 设置面板拖拽是高频 `onPreview`：150ms 防抖后才进原位重排，避免逐帧重排
 *   （对齐 Android `scheduleRelayout` 节流语义）；纯亮度变化不进版式管线；
 * - 目录跳转：先经现 host `chapterStart` 塑形校验，再以锚点重建 host 落位；
 * - 当前定位经 [SnapshotReaderHost] 回抛，供目录高亮与重排锚点。
 */
@Composable
fun ReaderView(
    book: ShelfBook,
    store: DesktopShelfStore,
    settings: ReaderSettings,
    customs: List<ThemePreset>,
    onBack: () -> Unit,
    onSettingsChange: (ReaderSettings) -> Unit,
    onSaveTheme: (ThemePreset) -> Unit,
    onDeleteTheme: (ThemePreset) -> Unit,
    fileManagerHost: FileManagerHost,
    modifier: Modifier = Modifier,
) {
    var anchorOverride by remember(book) { mutableStateOf<Pair<Int, Int>?>(null) }
    var session by remember(book) { mutableStateOf(0) }
    // 锚点一次性消费：落位重建提交后即清除，后续重建回退到存档定位
    // （open() 每次落位都持久化，故存档定位恒新）。
    LaunchedEffect(session) { anchorOverride = null }
    var currentPos by remember(book) { mutableStateOf<ReaderPos?>(null) }
    var settingsOpen by remember(book) { mutableStateOf(false) }
    var fontManagerRequest by remember(book) { mutableStateOf<FileManagerRequest?>(null) }
    /**
     * 面板内设置（与平板 `panelSettings` 同口径）：打开面板时以当前生效值为底，叠加**只读读数**
     * （原书实测缩进/行高，见 `DesktopReaderHost.bookStyleReadings`），让读者没配的滑块显示书的
     * 真实值。读数只活在本状态里：**不落盘、不进 `settings`**（否则会白跑一次重排）。
     */
    var panelSettings by remember(book) { mutableStateOf<ReaderSettings?>(null) }
    /**
     * 面板内调参的锚点（与平板同调，共享 [orilumn.reader.engine.RelayoutAnchor]）：
     * 开面板钉一次，拖动期间每次预览落位不换锚，关面板那次落位后松开。
     */
    val relayoutAnchor = remember(book) { orilumn.reader.engine.RelayoutAnchor() }
    /** 侧边抽屉当前页（null = 关闭）：目录与标注共用同一个抽屉（D-23）。 */
    var panelPage by remember(book) { mutableStateOf<ReaderPanelPage?>(null) }
    /** 抽屉最后显示的页：关闭后退场动画仍显示原页，不跳回目录。 */
    var panelLastPage by remember(book) { mutableStateOf(ReaderPanelPage.Toc) }
    /** 目录当页标题高亮：开面板后后台算，避免整章标记遍历卡在抽屉首帧。 */
    var panelFragments by remember(book) { mutableStateOf<Set<String>>(emptySet()) }
    /** 标注外部变更号：清单删除后 +1，阅读面重读当前章、屏幕装饰同步消失。 */
    var annotationsEpoch by remember(book) { mutableStateOf(0) }
    /** 书签外部变更号：清单里添加 / 删除后 +1，阅读面据此重读当前页图案。 */
    var bookmarksEpoch by remember(book) { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    fun commit(next: ReaderSettings) = onSettingsChange(next)

    // 桌面字库（用户层·壳自持，内容与平板同口径）：
    // - 发现链在 `DesktopFontScan`（应用级共享池 45/5 档）：skia 系统枚举 + 中文名链
    //   （方案B name 表 → 方案A CoreText），逐族落库 displayName；与平板 systemFontFaces 同源，
    //   只是本地化名来源不同；启动检测一次、面板打开提档实扫（方案 §2.2/§2.4）；
    // - 列表不再只留系统行：导入/导出/隐藏/删除与平板同一 `buildFontRows`（导入区 + 已导入区全开，
    //   本地导入走应用内文件管理器、无线导入经面板内下钻页，两端共享同一套界面与文件服务）。
    val fontLibrary = remember(store) { store.fontLibrary() }
    var fontEntries by remember(book) { mutableStateOf<List<FontEntry>>(emptyList()) }
    /** 系统字体扫描实时进度（方案 §2.4）：面板可见且扫描在途时非 null。 */
    var fontScanProgress by remember(book) { mutableStateOf<FontScanProgress?>(null) }
    fun refreshFonts() = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
        fontEntries = fontLibrary.allEntries(fontLibrary.list())
    }
    /** 隐藏/删除的族若正被槽位引用 → 回退跟随原书（系统/导入同查，与平板同口径）。 */
    fun fallBackFontSlots(family: String, s: ReaderSettings) {
        if (family != s.fontBody && family != s.fontTitle && family != s.fontCode &&
            family != s.fontSerif && family != s.fontSans
        ) return
        commit(s.copy(
            fontBody = s.fontBody.takeUnless { it == family } ?: "",
            fontTitle = s.fontTitle.takeUnless { it == family } ?: "",
            fontCode = s.fontCode.takeUnless { it == family } ?: "",
            fontSerif = s.fontSerif.takeUnless { it == family } ?: "",
            fontSans = s.fontSans.takeUnless { it == family } ?: "",
        ))
    }
    fun familyOfFontIds(ids: List<Long>): String? =
        fontEntries.firstOrNull { e ->
            val id = (e as? FontEntry.System)?.id ?: (e as? FontEntry.Imported)?.face?.id
            id != null && id in ids
        }?.family

    // 版式防抖 + 原位重排（R5/R15，与平板 tick 轻刷新 + 关面板全套同序）：
    // 亮度/纯 UI 分叉（与平板同规则，共享 `withoutNonLayout`）：不进版式管线的那一族；
    // 排版变化走宿主两段式（previewToSettings 行锚合位 + commitRelayout 全套），经 externalPos 推送阅读面，
    // 不再重建宿主（旧 `remember(layoutSettings)` 整宿主重建丢内存位是跳章首页根因）。
    // 视口/换书/session 仍走下方的宿主重建（存档定位）。
    var appliedLayout by remember(book) { mutableStateOf(settings) }
    // 版式快照（只用于「这次设置变更是否要重排」的比较基准）：纯 UI 开关变更也要跟随，
    // 否则它会被反复判成「版式变化」而每次都重排。语义与 `appliedLayout` 分开是刻意的：
    // 前者喂宿主构造，后者是重排判定基线。
    var layoutSnapshot by remember(book) { mutableStateOf(settings) }
    var externalPos by remember(book) { mutableStateOf<ReaderPos?>(null) }
    var contentRevision by remember(book) { mutableStateOf(0) }
    /**
     * 审阅视图开关（与平板同规则：**按书记住**，没切换过 = 普通阅读视图）。
     *
     * 它是本书私有设置 `ReaderSettings.reviewMode` 的壳内镜像：底栏「审阅」、设置首页的
     * 「审阅模式」共用这一个状态；真正的排版空间由宿主（共享控制器）持有，这里只记
     * UI 侧的期望值，切换后以 `host.isReviewMode()` 回灌为准（重复点按 / 本章没修订可切时不动）。
     * 初值取本书生效设置（`Main.kt` 已保证建阅读面之前 overlay 到齐），开着时宿主直接落审阅空间。
     */
    var reviewActive by remember(book) { mutableStateOf(settings.reviewMode) }
    /** 最新设置（切换审阅是挂起调用，回来落盘时用当前值，别用点按那一刻的快照）。 */
    val latestSettings = rememberUpdatedState(settings)

    BoxWithConstraints(modifier = modifier) {
        val density = LocalDensity.current.density
        // 整窗视口（边距由控制器内部按 profile 扣除，与平板 `setViewport` 同语义；
        // 此处勿预减，否则排版比绘制区窄一圈右边距、矮一圈下边距）。
        val densityScope = LocalDensity.current
        val viewportW = with(densityScope) { maxWidth.toPx() }.toInt().coerceAtLeast(16)
        val viewportH = with(densityScope) { maxHeight.toPx() }.toInt().coerceAtLeast(16)
        // 视口变化 → **按帧节流**提交给排版（分页调度总则第 1 条：改变版面的情况立即同步排版
        // 渲染，锚页所在章转临时表；下方 `applyViewportSize` + 两段式重排就是那个「立即」）。
        //
        // 为什么是「按帧」而不是「逐事件」也不是「静置 400ms」（旧口径）：
        //  - 逐事件：鼠标移动事件可达 100+Hz，每个像素都排版会把手工闸门打满，酿成
        //    BUSY-DROP 风暴（旧宿主落位 + 新画布 = 白屏，这条教训仍在）；
        //  - 静置 400ms：那 400ms 里**内容区与窗口不符** —— 页位图要么被非等比拉变形、
        //    要么整块留底色（用户实测：右边界反复重画、字被压扁）。那是拿观感换性能，
        //    与总则「哪个有利用哪个」相悖：单页栅格已从 1674ms 降到 5ms，排版侧负担得起。
        //
        // 实现：视口先落进一个状态（[SideEffect]，每次组合应用后跑 ⇒ 天然按帧合并，同帧多次
        // 变化只留最后一次），订阅它的调度循环再串行、取最新地重排。
        //
        // **不要改回** `LaunchedEffect(viewportW, viewportH) { withFrameNanos { }; settled = … }`：
        // 那个写法在「每帧都变尺寸」时会把自己取消在半路——effect 每次重启都要等**下一帧**，
        // 而下一帧来之前尺寸又变了，于是永远等不到那次赋值。实测拖窗一整秒里一次都没提交，
        // 重排全堆到松手之后（正文在整段拖动里都用旧行宽画，正是「拉了半天字不跟」）。
        var settledViewport by remember(book) { mutableStateOf(viewportW to viewportH) }
        SideEffect {
            val vp = viewportW to viewportH
            if (settledViewport != vp) settledViewport = vp
        }

        val snapshot = remember(book, session) {
            val delegate = DesktopReaderHost(
                bookFile = book.filePath,
                bookId = book.id,
                store = store,
                settings = appliedLayout,
                density = density,
                viewportW = settledViewport.first,
                viewportH = settledViewport.second,
                initialAnchor = anchorOverride,
                initialReviewMode = reviewActive,
                // C1-3：桌面分页表写穿 `cache/`（与平板同一共享 Store/参数键/失效语义）。
                cacheRoot = DesktopPaths.cacheDir,
                fontLibrary = fontLibrary,
                bookSettingsStore = orilumn.reader.data.settings.BookSettingsStore(
                    DesktopPaths.settingsDir.absolutePath,
                ),
            )
            // 用户真的换了位置才松开改参锚点（翻页/跳章/进度条/开书）：重排落位与保存不算。
            SnapshotReaderHost(delegate, { currentPos = it }, { relayoutAnchor.release() })
        }
        DisposableEffect(snapshot) {
            onDispose { (snapshot.delegate as? DesktopReaderHost)?.close() }
        }
        val desktopHost = snapshot.delegate as? DesktopReaderHost
        // 批注同步入口开关（P5-3）：这本书有身份齐备的绑定（库号 + 书号）才显示；换书/重开随宿主重判。
        var annotationSyncAvailable by remember(desktopHost) { mutableStateOf(false) }
        LaunchedEffect(desktopHost) {
            annotationSyncAvailable = desktopHost?.annotationSyncAvailable() == true
        }
        LaunchedEffect(panelPage, currentPos) {
            val pos = currentPos
            if (panelPage != ReaderPanelPage.Toc || pos == null || desktopHost == null) return@LaunchedEffect
            val ids = withContext(Dispatchers.Default) {
                desktopHost.currentPageFragmentIds(pos.chapter, pos.slice.charStart, pos.slice.charEnd)
            }
            panelFragments = ids
        }
        // 重排锚点必须在**真实落位**之后取（用户层·桌面壳）。
        //
        // 桌面的「本书设置」是开书后才异步读出来的（书架点开 → 先挂阅读面 → 再套本书 overlay，
        // 见壳里 `LaunchedEffect(openBook)`），这次设置变更正好和 `open()` 撞在一起。此时
        // `currentPos` 还是 null，若按旧口径回退成 0/0 当锚点，两段式重排就会把落位钉在**首章
        // 那张空页**上：整页空白（切片 charStart == charEnd），而且这个位置马上被存档成 0:0，
        // 重开这本书依旧空白——用户看到的就是「打开书卡死」。锚点没有第二个合法来源，只能等。
        //
        // 等待不会漏排：本 effect 的键含 book/settings，换书或读者再改设置都会重启它；
        // 开书真失败时阅读面自己显示失败态，这里挂着的那一个协程随宿主销毁一并取消。
        suspend fun awaitLandingPos(): ReaderPos =
            currentPos ?: snapshotFlow { currentPos }.filterNotNull().first()
        // 引擎重排落位推送（设置两段式与视口重排共用）：刷版本号 + 定位到含锚字符的新页，
        // NonCancellable 保证已完成的重排不被 effect 重启吞掉。
        suspend fun pushLanding(landing: ReaderPos) {
            withContext(NonCancellable) {
                currentPos = landing
                externalPos = landing
                contentRevision++
                orilumn.reader.io.Logger.w("Orilumn.Desktop",
                    "push ch=${landing.chapter} slice=${landing.slice} rev=$contentRevision")
            }
        }
        // 视口变化不断连重排：宿主只在换书/会话时重建，拉伸窗口只换视口，
        // 与调参完全同序（轻刷新即时落位 + 停手后全套沉淀），锚点取当页首字符
        //（slice.charStart 即页内首字符；封面/纯图页同样是字符定位，无字符页不存在）。
        // 旧页保持可画到新页落定（重建宿主的青黄不接即闪屏根因）。首帧跳过（构造已用该视口）。
        //
        // **第一段（每次尺寸变化）**：换视口 + 本章轻刷新 —— 拉窗口期间只跑这一件。
        //
        // 串行 + 合并（conflate），**不取消**上一趟：轻刷新实测一章 6–63 ms（162 块），而拖窗时
        // 尺寸每帧都在变。旧口径（effect 重启）等于每帧起一趟、前一趟被取消在半路——形状器是
        // 纯 CPU 循环，取消检查不到就白跑完，一秒钟能白烧十趟。现在只保证「跑的时候永远用最新
        // 尺寸」：跑的过程中来的尺寸只在跑完后取最后那个（中间尺寸本来也没人看得见，与上面
        // 视口按帧合并同一口径）。
        var appliedViewport by remember(book, session) { mutableStateOf<Pair<Int, Int>?>(null) }
        LaunchedEffect(book, session) {
            snapshotFlow { settledViewport }
                .conflate()
                .collect { vp ->
                    val prev = appliedViewport
                    appliedViewport = vp
                    if (prev == null || prev == vp) return@collect
                    val host = desktopHost ?: return@collect
                    // 视口先落地（不重排）：尺寸跟手是「拉窗口」的第一观感，重排慢一步只慢内容。
                    if (!host.applyViewportSize(vp.first, vp.second)) return@collect
                    // 手势闸门：整个拉伸过程里后台 canonical（B1/B2/邻页预排）一律让路，
                    // 否则每帧的锚页重排都要跟整书 B2 抢同一把排版锁（实测饿到 1.9 s）。
                    // 放在 `applyViewportSize` 之后：真正的尺寸变化才开闸，开闸必然有对应的收口
                    // （第二段按 `committedViewport` 收，见下）。
                    host.beginViewportGesture()
                    // 锚点：连续拉伸同一口径——有钉子沿用，没钉子按当前页首钉住（松手后也不换锚，
                    // 换锚只发生在用户真的导航时）。
                    // 视口已先行生效（上面 `applyViewportSize`），等落位只推迟重排，不推迟尺寸。
                    val anchor = awaitLandingPos()
                    val fromChapter = anchor.chapter
                    val fromChar = anchor.slice.charStart
                    relayoutAnchor.pin(fromChapter, fromChar)
                    val a = relayoutAnchor.resolve(fromChapter, fromChar)
                    host.previewViewport(a.chapter, a.char)?.let { pushLanding(it) }
                }
        }
        // **第二段（松手后一次）**：废他章 + 清全书旧指纹磁盘表 + 整书 B2 沉淀。
        //
        // 为什么必须等松手：拖一次窗口几百帧，每帧尺寸都是一张新指纹。旧口径两段都每帧跑，
        // 于是每帧把本书分页表整个删一遍、再按这一帧的中间尺寸把整书重排一遍，下一帧又全部作废。
        // 拖动期间旧指纹表按 `paramHash` 永远命中不到，是纯孤儿，晚删不产生错误页；
        // 总则上这也正是「第三优先级让位给第一优先级」。
        //
        // 「松手」按系统鼠标键态判定（[MouseButtonProbe]）：窗口边框缩放不是我们的手势，
        // AWT/Compose 收不到抬起事件；读得到键态的平台等同松手那一刻收口（≤25ms），
        // 读不到的平台（Linux）退回「尺寸静默 [ViewportQuietFallbackMs]」。
        suspend fun awaitResizeRelease() {
            // 起步滞后：全屏动画 / 贴边吸附这类程序化连续尺寸先合流，别在动画中间收口。
            delay(ViewportSettleMinMs)
            val readable = MouseButtonProbe.isLeftDown()
            orilumn.reader.io.Logger.w("Orilumn.Desktop", "viewport settle wait: probe=$readable")
            if (readable == null) {
                delay(ViewportQuietFallbackMs)
                return
            }
            // 按着就继续等；上限兜底（真按住拖了几十秒也不会把收口弄丢）。
            var waited = 0L
            while (MouseButtonProbe.isLeftDown() == true && waited < ViewportHoldCapMs) {
                delay(MouseButtonProbe.PollMs)
                waited += MouseButtonProbe.PollMs
            }
        }
        var committedViewport by remember(book, session) { mutableStateOf(settledViewport) }
        LaunchedEffect(book, session) {
            // collectLatest：每来一个新尺寸就丢弃上一次等待 ⇒ 连续拖动期间一次都不收口。
            snapshotFlow { settledViewport }.collectLatest { vp ->
                // 尺寸回到已收口的那一档（或还没真正变过）：没东西可沉淀，解开闸门就走。
                if (vp == committedViewport) {
                    desktopHost?.endViewportGesture()
                    return@collectLatest
                }
                awaitResizeRelease()
                val host = desktopHost
                val pos = currentPos
                // 闸门必须解：开闸在第一段每帧都调，收口只有这里。缺了锚点（开书在途）就跳过
                // 重排，但不能把闸门关死——否则后台 canonical 永久停摆，整书再也不沉淀。
                if (host == null || pos == null) {
                    host?.endViewportGesture()
                    return@collectLatest
                }
                val a = relayoutAnchor.resolve(pos.chapter, pos.slice.charStart)
                // 收口前解闸：这一次重排要的就是 canonical（B1 派发 + 落盘），后台让路到此为止。
                host.endViewportGesture()
                // 收口整段不可取消：半截的重排只剩浪费（他章已作废、当章还没绑新表）。
                withContext(NonCancellable) {
                    host.commitRelayout(a.chapter, a.char)?.let { pushLanding(it) }
                }
                committedViewport = vp
            }
        }
        // 面板字库读 DB（R4 的枚举+中文名链已迁到 `DesktopFontScan` 的扫描任务，视图只收表）；
        // 键只跟书，视口 resize 重建宿主不重枚举。开书路径不触发扫描，改由面板可见性/启动检测驱动。
        LaunchedEffect(book) {
            // 开书只直读 DB（廉价）：扫描由启动检测/面板可见性驱动（方案 §2.2/§2.4），
            // 库冷时不是占位——面板打开即提档到池顶实扫，逐族增量长出列表。
            fontEntries = fontLibrary.allEntries(fontLibrary.list())
        }
        // 面板开抑制 + 关门控（共享收口 PanelRelayoutGate，平板同调）：打开即抑制后台
        // canonical 并快照版式指纹；关闭经门控判定，版式真变才整书 finalize 并落位。
        //
        // 同处驱动**系统字体扫描需求模式**（方案 §2.4/§3.4，与平板同式）：面板可见 ⇒ 同键
        // `fontscan` 提档到池顶（立即实扫，逐族增量刷新列表）；不可见 ⇒ 降回 45 续跑。
        LaunchedEffect(book, session, settingsOpen) {
            val scan = DesktopFontScan.scanner(fontLibrary)
            if (settingsOpen) {
                // 面板要用：装增量刷新回调（每族落库后重读 DB + 更新进度），再提档。
                scan.onFamilyScanned = { done, total ->
                    scope.launch {
                        fontScanProgress = if (done < total) FontScanProgress(done, total) else null
                    }
                    refreshFonts()
                }
                desktopHost?.setSettingsPanelOpen(true)
                scan.onPanelVisibility(true)
            } else {
                scan.onPanelVisibility(false)
                scan.onFamilyScanned = { _, _ -> }
                fontScanProgress = null
            }
        }
        // 面板读数（与平板同调，共享 `controller.bookStyleReadings`）：打开面板时按当前章量一次
        // 原书正文段落的缩进/行高，填进面板只读读数（读者没配的滑块显示书的真实值）。
        // 不落盘、不进 `settings`，所以不触发重排；只合并读数两项，关面板即丢弃。
        LaunchedEffect(book, settingsOpen, currentPos?.chapter) {
            if (!settingsOpen) {
                panelSettings = null
                return@LaunchedEffect
            }
            val pos = currentPos ?: return@LaunchedEffect
            val host = desktopHost ?: return@LaunchedEffect
            val measured = host.bookStyleReadings(panelSettings ?: settings, pos.chapter)
            panelSettings = (panelSettings ?: settings).withStyleProbesFrom(measured)
        }
        // 扫描器是**进程级单例**：离开本视图（回书架/换书重建）时卸下回调，别让它持有已销毁的组合作用域。
        DisposableEffect(book) {
            onDispose { DesktopFontScan.scanner(fontLibrary).onFamilyScanned = { _, _ -> } }
        }
        // 设置驱动的原位重排（R15 两段式，与平板“tick 轻刷新 + 关面板全套”同序）：
        // 第一段 150ms 防抖落位即调（本章轻刷新）；第二段只在面板关闭时跑全套——面板打开
        // 期间的拖动只有轻刷，整书沉淀等 onDismiss 经共享门控（PanelRelayoutGate）判定；
        // 面板外提交（如夜间/字体回退）沿旧 800ms 静默全套。修复：推送必须在 NonCancellable
        // 中执行，避免 LaunchedEffect 重启取消导致已完成的引擎重排被丢弃。
        LaunchedEffect(book, settings) {
            // 版式快照无条件跟随（宿主重建要用最新值，见 `remember(book, session)` 的 appliedLayout）；
            // 是否重排则问共享规则 [ReaderSettings.withoutNonLayout]（亮度族 + 纯 UI 开关整族）——
            // 与平板同源：平板按面板两类提交分流（`commitSettings(typographyChanged)`），
            // 桌面两条回调合流，只能在此比对。原先用 withoutLight()（只含亮度族）⇒ 切纯 UI
            // 开关会白跑一次本章全量重排 + 整书重排请求 + 两次落位推送。
            if (settings.withoutNonLayout() == layoutSnapshot.withoutNonLayout()) {
                // 旁注字体（纯 UI 项）同样要从共用池取面：池不跟进就画成回退字形。
                // 它不重排，所以只能在这里补一次装池（池真变时覆盖层按代次自己重画）。
                if (settings.noteFont != appliedLayout.noteFont ||
                    settings.noteFontWeight != appliedLayout.noteFontWeight
                ) {
                    desktopHost?.syncNoteFontPool(settings)
                }
                appliedLayout = settings
                return@LaunchedEffect
            }
            // 批注嵌入这一族是**章级**版式：只影响真有批注的那几章（引擎按章作废，阅读面的嵌入
            // effect 按原书锚点重排本章）。走下面的通用管线会再请求一趟整书 B2，与改动范围
            // 不成比例（与平板 `commitSettings` 同一口径）。
            if (settings.withoutNoteEmbedLayout() == layoutSnapshot.withoutNoteEmbedLayout()) {
                if (settings.noteFont != appliedLayout.noteFont ||
                    settings.noteFontWeight != appliedLayout.noteFontWeight
                ) {
                    desktopHost?.syncNoteFontPool(settings)
                }
                layoutSnapshot = settings
                appliedLayout = settings
                return@LaunchedEffect
            }
            layoutSnapshot = settings
            val panelWasOpen = settingsOpen
            val host = desktopHost ?: return@LaunchedEffect
            // 锚点等真实落位（开书在途时 `currentPos` 还是 null，见 awaitLandingPos 注释）。
            val anchor = awaitLandingPos()
            val fromChapter = anchor.chapter
            val fromChar = anchor.slice.charStart
            // 交互内只钉一次：拖动期间每次预览落位都会改写当前页首，拿它当下一轮锚点会一路退回。
            // 面板外的静默提交同用这次交互的锚点（预览 + 800ms 全套两段不各取一次）。
            relayoutAnchor.pin(fromChapter, fromChar)
            val a = relayoutAnchor.resolve(fromChapter, fromChar)
            val landing = host.previewToSettings(settings, a.chapter, a.char)
            appliedLayout = settings
            if (landing != null) pushLanding(landing)
            // 第二段：面板外提交静默 800ms 后全套；面板内拖动跳过（关面板门控接管）。
            if (panelWasOpen) return@LaunchedEffect
            delay(800)
            val landed2 = host.commitRelayout(a.chapter, a.char)
            if (landed2 != null) pushLanding(landed2)
        }

        // 审阅视图切换（与平板 `toggleReviewMode` 同序）：先按旧空间页首换算 → 翻模式 → 落位。
        // 切不过去（本章无修订 / 重复点按）就不动版面，只让按钮状态回灌。
        fun toggleReview() {
            val host = desktopHost ?: return
            val from = currentPos ?: return
            val next = !reviewActive
            // 切换是挂起调用：落盘要基于**回来时**的最新设置，不能用点按那一刻的快照
            // （否则期间读者改了别的项会被这份旧快照顶掉）。
            scope.launch {
                val landed = host.switchReviewMode(next, from.chapter, from.slice.charStart)
                val nowOn = host.isReviewMode()
                if (nowOn == reviewActive) return@launch
                reviewActive = nowOn
                // 记住这本书的选择（本书私有，与平板同一字段）：只落盘，不重排——审阅空间
                // 已经切好了；`withoutNonLayout()` 把 reviewMode 归零，这次设置变更不会触发版式管线。
                val s = latestSettings.value
                if (s.reviewMode != nowOn) commit(s.copy(reviewMode = nowOn))
                // 标注装饰与行文本的坐标空间都换了（原书/渲染 ↔ 审阅）：重读当前章标注，
                // 版式号 +1 强制行 / 图 / 背景重取。
                annotationsEpoch++
                relayoutAnchor.release()
                if (landed != null) pushLanding(landed) else contentRevision++
            }
        }

        ReaderScreen(
            host = snapshot,
            settings = settings,
            nightActive = settings.scheme == "night",
            onBack = onBack,
            onNight = {
                commit(settings.copy(scheme = if (settings.scheme == "night") "day" else "night"))
            },
            onSettings = { settingsOpen = true },
            onToc = { panelPage = ReaderPanelPage.Toc; panelLastPage = ReaderPanelPage.Toc },
            onBookmark = { panelPage = ReaderPanelPage.Bookmarks; panelLastPage = ReaderPanelPage.Bookmarks },
            onNote = { panelPage = ReaderPanelPage.Annotations; panelLastPage = ReaderPanelPage.Annotations },
            // 工具栏「修订」按钮：修订清单与平板同一抽屉页（此前桌面只能从目录/标注抽屉切过去）。
            onRevision = { panelPage = ReaderPanelPage.Revisions; panelLastPage = ReaderPanelPage.Revisions },
            // 工具栏「审阅」按钮：与设置首页「审阅模式」共用同一个壳状态与切换入口。
            onReview = { toggleReview() },
            reviewActive = reviewActive,
            onLightChange = { onSettingsChange(it) },
            onLightCommit = { commit(it) },
            // 批注偏好记忆：桌面无背光通路，与亮度通道同落通用提交。
            onSettingsCommit = { commit(it) },
            // 桌面不提供亮度调节（没有背光控制通路）：手势整组禁用，设置面板也不出现亮度页。
            brightnessAdjustable = false,
            externalPos = externalPos,
            contentRevision = contentRevision,
            // 面板打开时按键留给面板，阅读面不翻页；面板关闭回阅读面即重夺焦点。
            keysEnabled = !settingsOpen && panelPage == null,
            flipSettleScale = FlipSettleScale,
            annotationsEpoch = annotationsEpoch,
            bookmarksEpoch = bookmarksEpoch,
        )

        // 面板常驻组合、经 visible 驱动：关闭走面板内部退场动画（滑出+遮罩淡出后卸载）；
        // 若用 if 条件组合会整棵拔掉，退场动画永远跑不到。
        ReaderSettingsPanel(
            visible = settingsOpen,
            // 面板读的是「生效值 + 只读读数」（见上）；读数为空时就是生效值。
            settings = panelSettings ?: settings,
            // 内容与平板同口径：导入区 + 已导入区全开；
            // 导入走应用内文件管理器，两端共享同一套界面与文件服务。
            fontEntries = fontEntries,
            fontScanProgress = fontScanProgress,
            showImportedSection = true,
            canFontImport = true,
            onFontImport = {
                fontManagerRequest = FileManagerRequest(FileManagerMode.Import, FileManagerKind.Font)
            },
            onFontHide = { ids ->
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val family = familyOfFontIds(ids)
                    ids.forEach { fontLibrary.setHidden(it, true) }
                    refreshFonts().join()
                    // 隐藏正被槽位引用 → 回退跟随原书（沿删除口径），回退经设置提交走原位重排追装。
                    if (family != null) {
                        val s = settings
                        if (family in setOf(s.fontBody, s.fontTitle, s.fontCode, s.fontSerif, s.fontSans)) {
                            fallBackFontSlots(family, s)
                        }
                    }
                }
            },
            onFontUnhide = { ids ->
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    ids.forEach { fontLibrary.setHidden(it, false) }
                    refreshFonts().join()
                }
            },
            onFontDelete = { family ->
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    fontLibrary.deleteFamily(family)
                    refreshFonts().join()
                    fallBackFontSlots(family, settings)
                }
            },
            onDismiss = {
                settingsOpen = false
                // 关面板门控全套（共享收口，平板同调）：版式真变才 finalize 并落位，不变只关面板。
                val pos = currentPos
                val a = relayoutAnchor.resolve(pos?.chapter ?: 0, pos?.slice?.charStart ?: 0)
                scope.launch {
                    val landed = desktopHost?.finalizePanelSettings(a.chapter, a.char)
                    if (landed != null) pushLanding(landed)
                }
            },
            brightnessSupported = false,
            // 面板本地状态先跟上（滑块/读数同源），再走壳的提交；两者合流到 Main.persistSettings。
            onPreview = { panelSettings = it; onSettingsChange(it) },
            onCommitTypography = { panelSettings = it; commit(it) },
            onCommitLight = { panelSettings = it; commit(it) },
            // 设置首页「审阅模式」：与底栏「审阅」同一状态、同一切换入口（平板同调）。
            reviewActive = reviewActive,
            onToggleReview = { toggleReview() },
            customThemes = customs,
            onSaveTheme = onSaveTheme,
            onDeleteTheme = onDeleteTheme,
        )
        fontManagerRequest?.let { request ->
            FileManagerScreen(
                request = request,
                host = fileManagerHost,
                onClose = { message ->
                    fontManagerRequest = null
                    if (message != null && request.mode == FileManagerMode.Import) {
                        refreshFonts()
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        val panelToc = desktopHost?.toc ?: emptyList()
        val panelChapterTitles = remember(panelToc) { chapterTitlesOf(panelToc) }
        ReaderSidePanel(
            visible = panelPage != null,
            page = panelPage ?: panelLastPage,
            onPageChange = { page -> panelPage = page; panelLastPage = page },
            scheme = settings.scheme,
            onDismiss = { panelPage = null },
            tocContent = {
                ReaderTocBody(
                    toc = panelToc,
                    currentChapter = currentPos?.chapter ?: 0,
                    scheme = settings.scheme,
                    // 目录项1（用户层）：与平板同口径；当页标题 id 开面板后后台算，不占抽屉首帧。
                    currentFragments = panelFragments,
                    onSelect = { item ->
                        val idx = item.index ?: return@ReaderTocBody
                        panelPage = null
                        scope.launch {
                            val target = desktopHost?.tocItem(idx, item.fragment)
                                ?: snapshot.chapterStart(idx) ?: return@launch
                            anchorOverride = target.chapter to target.slice.charStart
                            session++
                        }
                    },
                    onDismiss = { panelPage = null },
                    // 目录页码（用户层）：与平板同一份数据，每项按自己的锚点算，能算的才显示。
                    tocItemStartPages = { desktopHost?.tocItemStartPages() ?: IntArray(0) },
                    pageNumberRevision = { desktopHost?.pageNumberRevision() ?: 0 },
                )
            },
            bookmarksContent = {
                ReaderBookmarkPanel(
                    scheme = settings.scheme,
                    load = { desktopHost?.bookmarksForBook() },
                    // 书签记的是「正在读的这一页」：添加动作只看当前定位。
                    onAddCurrent = {
                        currentPos?.let { desktopHost?.addBookmarkAt(it) }?.also { bookmarksEpoch++ }
                    },
                    onDelete = { bookmark ->
                        val ok = desktopHost?.deleteBookmark(bookmark.id) ?: false
                        if (ok) bookmarksEpoch++
                        ok
                    },
                    onJump = { bookmark ->
                        panelPage = null
                        relayoutAnchor.release()
                        scope.launch {
                            val target = desktopHost?.jumpToChar(bookmark.chapter, bookmark.charStart)
                                ?: return@launch
                            pushLanding(target)
                        }
                    },
                    chapterTitles = panelChapterTitles,
                    currentChapter = currentPos?.chapter ?: 0,
                    onDismiss = { panelPage = null },
                )
            },
            annotationsContent = {
                ReaderAnnotationPanel(
                    scheme = settings.scheme,
                    load = { desktopHost?.annotationsForBook() ?: emptyList() },
                    onDelete = { annotation ->
                        val ok = desktopHost?.deleteAnnotation(annotation.id) ?: false
                        // 删当前章的标注后，屏幕上的装饰也要同时消失（epoch 由阅读面单独重读）。
                        if (ok) annotationsEpoch++
                        ok
                    },
                    onJump = { annotation ->
                        panelPage = null
                        relayoutAnchor.release()
                        scope.launch {
                            val target = desktopHost?.jumpToChar(annotation.chapter, annotation.charStart)
                                ?: return@launch
                            pushLanding(target)
                        }
                    },
                    chapterTitles = panelChapterTitles,
                    currentChapter = currentPos?.chapter ?: 0,
                    onDismiss = { panelPage = null },
                    onSync = if (annotationSyncAvailable) {
                        {
                            val outcome = desktopHost?.syncCalibreAnnotations()
                                ?: CalibreSyncOutcome.Failure("阅读器未就绪")
                            // 同步后新/变的标注要在阅读面上有装饰（epoch 重读，与删除同口径）。
                            if (outcome is CalibreSyncOutcome.Success) annotationsEpoch++
                            outcome
                        }
                    } else {
                        null
                    },
                )
            },
            revisionsContent = {
                ReaderRevisionPanel(
                    scheme = settings.scheme,
                    load = { desktopHost?.textRevisionsForBook() },
                    onDelete = { revision ->
                        when (val outcome = desktopHost?.deleteTextRevision(revision, currentPos)) {
                            is TextRevisionDeleteOutcome.Success -> {
                                // 删的是当前章：落到宿主给的新页（pushLanding 已 +1 版式号）；
                                // 别的章只让当前页重取（页码/目录跟着刷新）。
                                outcome.pos?.let { pushLanding(it) } ?: run { contentRevision++ }
                                true
                            }
                            else -> false
                        }
                    },
                    currentChapter = currentPos?.chapter ?: 0,
                    onJump = { revision ->
                        panelPage = null
                        relayoutAnchor.release()
                        scope.launch {
                            val target = desktopHost?.jumpToChar(revision.chapter, revision.charStart)
                                ?: return@launch
                            pushLanding(target)
                        }
                    },
                    // 行摘要与正文审阅视图取同一份审阅空间数据（绿 `**` / 红 `## ` / ¶ 都在）。
                    excerptOf = { revision ->
                        desktopHost?.textRevisionReviewExcerpt(revision.chapter, revision.id)
                    },
                    onDismiss = { panelPage = null },
                )
            },
        )
    }
}

/** 视口收口的起步滞后（见 `ReaderView` 视口第二段）：全屏动画/贴边吸附这类连续尺寸先合流。 */
private const val ViewportSettleMinMs = 120L

/** 读不到鼠标键态的平台（Linux）的回落判据：尺寸静默这么久即视为松手。 */
private const val ViewportQuietFallbackMs = 500L

/** 按着不放的兜底上限：超过这么久仍是「按下」就按中途停顿收口一次，别把收口弄丢。 */
private const val ViewportHoldCapMs = 3_000L

/**
 * 结算动画时长倍率（见 `ReaderScreen.flipSettleScale` / `FlipSession.settleDurationMs`）。
 *
 * 平板是手指拖拽：松手前页面已经跟手走了半页，剩下的半页 300ms 足够；桌面是滚轮 /
 * 方向键 / 触控板，一按就从 0 走满整页，没有跟手段垫底，同样的 300ms 在宽屏上就是
 * 「瞬切」（读者实测反馈「太快」）。乘 2 = commit 600ms / rollback 500ms，回到旧版
 * CurlView 的基准。
 *
 * 再按**窗口宽度**放大：同一段时长铺满 5K（5120px）比铺满 2K（2560px）观感快一倍，
 * 所以以 2560px 为基准、宽度每翻一倍时长也翻一倍，夹在 1～3 倍（5K 全屏 = 1200ms）。
 * 只改时长，帧率与几何不动。
 */
private val FlipSettleScale: (pageWidthPx: Float) -> Float = { pageWidthPx ->
    2f * (pageWidthPx / 2560f).coerceIn(1f, 3f)
}
