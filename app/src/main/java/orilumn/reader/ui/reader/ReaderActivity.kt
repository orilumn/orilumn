package orilumn.reader.ui.reader

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import orilumn.reader.data.book.BookImportEvents
import orilumn.reader.data.book.BookImporter
import orilumn.reader.data.book.BookRepository
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.host.AndroidDb
import orilumn.reader.host.AndroidFileManagerHost
import orilumn.reader.host.FileAccessRequester
import orilumn.reader.ui.filemanager.FileManagerCopy
import orilumn.reader.ui.filemanager.FileManagerKind
import orilumn.reader.ui.filemanager.FileManagerMode
import orilumn.reader.ui.filemanager.FileManagerRequest
import orilumn.reader.ui.filemanager.FileManagerScreen
import orilumn.reader.host.AndroidFontScan
import orilumn.reader.data.font.FontRepository
import orilumn.reader.data.font.FontEntry
import orilumn.reader.data.epub.TocItem
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.settings.BookSettingsStore
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.data.settings.ReaderSettingsStore
import orilumn.reader.data.settings.withStyleProbesFrom
import orilumn.reader.host.androidShelfCoverThumbMaxSidePx
import orilumn.reader.engine.BookDocumentController
import orilumn.reader.engine.BookFileResolver
import orilumn.reader.engine.text.SystemCjkSerif
import orilumn.reader.engine.text.TypographicProfile
import orilumn.reader.engine.skia.SkiaFontPool
import orilumn.reader.engine.skia.SkiaRenderConfig
import orilumn.reader.ui.applyBarIconTone
import orilumn.reader.ui.theme.ColorThemeMode
import orilumn.reader.ui.theme.OrilumnAppTheme
import orilumn.reader.io.AppRoot
import orilumn.reader.io.Logger
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Q1-b：阅读窗口 Compose 薄壳 — 把 legacy `ReaderActivity`（BodyPageView + CurlView + FlipGestureDetector
 * 的 own 渲染/手势管线）重写为 shared-ui [ReaderScreen] 的 Android 装配层：
 *
 *  - 宿主：[TabletReaderHost] + [SnapshotReaderHost]（定位回抛）接入 [ReaderScreen]，画布/手势/亮度
 *    遮罩/上下栏全走 shared-ui（引擎三路 skia 行窗口同源，见 TabletReaderHost.doc）；
 *  - 覆盖层：设置/目录/标注抽屉共用 shared-ui（[ReaderSettingsPanel]/[ReaderSidePanel]/[ReaderTocBody]/
 *    [ReaderAnnotationPanel]，R3 收敛；
 *    返回键/文件管理器/字库同步/系统亮度读值/主题预设持久化由本壳承载，不进面板）。
 *  - 环境：保留系统栏沉浸（show/hide chrome + WindowInsetsAnimationCompat 逐帧 statusInset）、
 *    Room 设置持久化（全局项 + 每书稀疏覆盖，见 `docs/设置模型整改计划.md`）、版式重排节流
 *    （deferCanonical / prepareRelayout 循环 / 关面板后 finalizeRelayoutAll 全书重排）；
 *  - 移除：BodyPageView/curl/FlipGestureDetector/AndroidReaderBars/BrightnessOverlayView 与
 *    亮度手势指示（shared-ui [BrightnessGestureIndicator] 已含，本文件不再重复声明）。
 */
@SuppressLint("ClickableViewAccessibility")
class ReaderActivity : ComponentActivity() {

    private var bookPath: String? = null
    private var bookId: Long = -1L

    /** 覆盖导入替换了当前书文件时退出本页；回到书架后再开书会使用新文件与已合并的附件。 */
    private val onBookReplaced: (Long) -> Unit = { replacedId ->
        if (replacedId == bookId) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    Logger.w(TAG, "book replaced -> close reader bookId=$bookId")
                    finish()
                }
            }
        }
    }

    private lateinit var repository: BookRepository
    private lateinit var settingsStore: ReaderSettingsStore
    private lateinit var bookSettingsStore: BookSettingsStore
    private lateinit var fontRepository: FontRepository

    /** 当前生效设置（响应 Compose 重排；初始 = 全局 + 本书私有 overlay）。 */
    private var effective by mutableStateOf(ReaderSettings.DEFAULT)

    /** 引擎持有的版式（重排/探测共用；liveApply 时同步，构图内不直接读）。 */
    private var profile: TypographicProfile = TypographicProfile.build(ReaderSettings.DEFAULT)

    /** 引擎单实例：打开成功后设置一次；`null` = 加载中/失败。 */
    private var engine by mutableStateOf<BookDocumentController?>(null)

    /** 打开失败（展示失败文案并退出）。 */
    private var openFailed by mutableStateOf(false)

    /** Android 侧宿主（[TabletReaderHost]；TOC 深锚跳转与退出收口直连）。 */
    private var tabletHost by mutableStateOf<TabletReaderHost?>(null)

    /** 当前定位（SnapshotReaderHost 回抛；目录高亮 / 重排锚点 / 退出保存）。 */
    private var currentPos by mutableStateOf<ReaderPos?>(null)

    /** 侧边抽屉当前页（null = 关闭）：目录与标注共用同一抽屉（D-23）。 */
    private var panelPage by mutableStateOf<ReaderPanelPage?>(null)

    /** 抽屉最后显示的页：关闭时 `panelPage` 为 null，退场动画仍要显示原页而不是跳回目录。 */
    private var panelLastPage by mutableStateOf(ReaderPanelPage.Toc)

    /** 目录当页标题高亮：开面板后后台算，避免整章标记遍历卡在抽屉首帧里。 */
    private var panelFragments by mutableStateOf<Set<String>>(emptySet())

    /** 标注外部变更号：清单里删掉一条后 +1，阅读面据此重读当前章、屏幕装饰同步消失。 */
    private var annotationsEpoch by mutableIntStateOf(0)

    /** 书签外部变更号：清单里添加 / 删除后 +1，阅读面据此重读当前页图案。 */
    private var bookmarksEpoch by mutableIntStateOf(0)

    /** 外部推送落位：版式重排绑定 / 目录跳转落地后置位，[ReaderScreen] 键变化即认领。 */
    private var externalPos by mutableStateOf<ReaderPos?>(null)

    /**
     * 外部推送序号：同一个目标反复推送（例如翻走后再点同一条书签）时，
     * [ReaderScreen] 不能只靠 `externalPos` 的值变化来认领，否则值相等就静默吞掉。
     */
    private var externalEpoch by mutableIntStateOf(0)

    /**
     * 本次外部推送是否属于跳转导航（目录/书签/标注/修订清单点击）：仅这类推送点亮跳转等待
     * 动画；排版重排（调参/旋转/字体）、审阅开关、修订删除等原位刷新不点亮。
     */
    private var externalJump by mutableStateOf(false)

    /** 推送一次外部落位：位置与序号一起走，阅读面按二者认领；[jump] 标记是否跳转导航。 */
    private fun pushExternalPos(pos: ReaderPos, jump: Boolean = false) {
        externalJump = jump
        externalPos = pos
        externalEpoch++
    }

    /**
     * 宿主清单跳转（目录/书签/标注/修订）点击→推送在途：阅读面据此点亮等待画面——
     * 真等待在 [launchJump] 的 IO 解析（开章排页），发生在推送**之前**，漏斗钩子赶不上。
     * 推送后显隐交给阅读面的 externalInFlight 结算，本旗经 onJumpSettled 回调收回；
     * 解析失败由 launchJump 直接收回。
     */
    private var hostJumpResolving by mutableStateOf(false)

    /**
     * 版式版本号：每次重排绑定（整章/锚点临时）+1。字体等“只换字形不断行”的变更分页不变、
     * 新旧 pos 相等，[ReaderScreen] 的 `remember(pos)` 行缓存不会重取，必须用本号强制刷新。
     */
    private var layoutRevision by mutableStateOf(0)

    /**
     * 审阅视图是否开着（底栏「审阅」按钮高亮 + 设置首页「审阅模式」开关 + 阅读面投影改动痕迹）。
     *
     * 三个入口共用这一个状态；**按书记住**（2026-11-22 定口）：开书取这本书上次的选择
     * （本书私有设置 `reviewMode`），没切换过 = 普通阅读视图。读者切过一次就落进本书设置，
     * 下次开这本书按它直接落位（开着时省掉「先排正常视图再切」的那一次白排）。
     */
    private var reviewActive by mutableStateOf(false)

    private var settingsOpen by mutableStateOf(false)
    private var panelSettings by mutableStateOf(ReaderSettings.DEFAULT)

    /** 界面外壳配色（颜色主题偏好）；上下栏显示时状态栏压在工具栏上，图标按它取反。 */
    private var colorTheme = ColorThemeMode.System

    /** 设置面板字库列表（壳自持：开面板同步系统族 + 取全量表；增删改后重载）。 */
    private var fontEntries by mutableStateOf<List<FontEntry>>(emptyList())
    /** 系统字体扫描实时进度（方案 §2.4）：面板可见且扫描在途时非 null，喂共享面板显示「已 N / 共 M 族」。 */
    private var fontScanProgress by mutableStateOf<FontScanProgress?>(null)
    /** 自定义阅读主题预设（SharedPreferences 持久化，喂共享面板）。 */
    private var customThemes by mutableStateOf<List<ThemePreset>>(emptyList())
    /** 字体导入/导出改走应用内文件管理器（入口锁定方向 + FONT）。 */
    private var fontManagerRequest by mutableStateOf<FileManagerRequest?>(null)
    private lateinit var fileManagerHost: AndroidFileManagerHost
    private lateinit var fileAccessRequester: FileAccessRequester

    /** 面板打开时的排版指纹；关闭时变化 → 全书 canonical 重排。 */
    private var panelGate: orilumn.reader.engine.PanelRelayoutGate? = null

    /** 顶/底栏显隐（[ReaderScreen] 经 onBarsVisibleChanged 回抛，驱动系统栏 chrome）。 */
    private var barsVisible by mutableStateOf(false)

    /** 版式重排任务状态（固定周期节流）。 */
    private var relayoutPending = false
    private var relayoutScheduled = false
    private var relayoutJob: Job? = null

    /**
     * 版式交互的锚点（开面板 → 关面板；面板外一轮防抖重排）：交互内不跟着落位页走，
     * 否则拖滑块时锚点每刷一次退回一截（见 [orilumn.reader.engine.RelayoutAnchor]）。
     */
    private val relayoutAnchor = orilumn.reader.engine.RelayoutAnchor()

    /** 当前系统状态栏顶 inset（物理 px，随显隐动画逐帧更新）。 */
    private val statusInsetTopPx = mutableIntStateOf(0)

    /**
     * 当前系统导航栏底 inset（物理 px，随显隐动画逐帧更新）。
     *
     * 阅读页是 edge-to-edge（`setDecorFitsSystemWindows(false)`），工具栏一显示就同时把
     * 系统导航栏叫出来（[showSystemChrome]）—— 底栏内容不抬到它上面就会被整条盖住，
     * 点按会落到系统的返回/主页/多任务键上（三键导航机型尤其明显）。
     */
    private val navigationBarInsetBottomPx = mutableIntStateOf(0)

    /**
     * 键盘顶 inset（物理 px，随键盘进/出场动画逐帧更新，物理键盘不参与）。
     *
     * 这个窗口是 `adjustNothing`：系统**不派发静态 IME insets**（`WindowInsets.ime` 恒为 0，
     * `imePadding()` 等于没写），只有这条动画回调拿得到键盘的真实高度。API 30 以下没有逐帧回调，
     * 宿主改传 null，让共享层退回系统 insets（与旧行为一致）。
     */
    private val imeInsetBottomPx = mutableIntStateOf(0)

    /** 当前设备 dp→物理像素缩放（density）。 */
    private val dpDensity: Float get() = resources.displayMetrics.density

    // ---- onCreate ----

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 日志根改由 AppRoot 注入（幂等、只首次生效；直启阅读页时 MainActivity 可能没跑过，此处兜底）。
        AppRoot.init(filesDir.absolutePath.toPath(), FileSystem.SYSTEM)
        // 崩溃落盘（幂等；直启阅读页同样需要，否则该路径的崩溃无堆栈）。
        orilumn.reader.engine.CrashLog.install(filesDir)
        bookPath = intent?.getStringExtra(EXTRA_BOOK_PATH)
        bookId = intent?.getLongExtra(EXTRA_BOOK_ID, -1L) ?: -1L
        BookImportEvents.addOnBookReplaced(onBookReplaced)
        repository = AndroidDb.repository(this)
        // 直启阅读页时同样确保 Room 书目/进度/字体已导入（通常书架已做，此处为兜底）。
        lifecycleScope.launch(Dispatchers.IO) {
            AndroidDb.importBooksFromRoomIfNeeded(this@ReaderActivity)
            AndroidDb.importProgressFromRoomIfNeeded(this@ReaderActivity)
            AndroidDb.importFontsFromRoomIfNeeded(this@ReaderActivity)
            // 迁移 22→v23 配套：存量批注回填 uuid（幂等；直启阅读页同样需要）。
            AndroidDb.backfillAnnotationUuidsIfNeeded(this@ReaderActivity)
        }
        settingsStore = ReaderSettingsStore(File(filesDir, "settings").absolutePath)
        bookSettingsStore = BookSettingsStore(File(filesDir, "settings").absolutePath)
        fontRepository = FontRepository(this, AndroidDb.library(this))
        fileAccessRequester = FileAccessRequester(this)
        fileManagerHost = AndroidFileManagerHost(
            this,
            AndroidDb.repository(this),
            BookImporter(this, AndroidDb.repository(this)) { androidShelfCoverThumbMaxSidePx(this) },
            fontRepository,
            getSharedPreferences("reader_prefs", MODE_PRIVATE),
        ) { onResult ->
            fileAccessRequester.request(onResult)
        }
        // 开书就直读一次字库（与桌面开书 `LaunchedEffect(book)` 同式）：批注字体是**全局设置**，
        // 解析成可绘制字形要拿完整字库表；只在面板打开时读，冷启动直接开书时批注会退回系统默认字体。
        loadPanelFonts()
        // P1 字体发现·层次二（方案 §2.2）：启动一次性检测，只在**指纹变**时进共享池 45 档扫。
        // 进程级单例：书架/阅读面重复调用由 `detected` 门闩收敛为一次。
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { AndroidFontScan.scanner(this@ReaderActivity).detectOnStart() }
        }
        customThemes = loadCustomThemes()

        // 合成生效值走共享入口（全局 + 本书稀疏覆盖），与桌面开书同一条路；
        // 归属与合成规则只在保存层一处，壳不再各写一份。
        effective = settingsPersist.effectiveFor(bookId)
        // 渲染配置必须先于首次排版写入：覆盖率 LUT 随生效设置恢复，首次分页/绘制即按同一口径。
        SkiaRenderConfig.setTextCoverageLut(effective.textCoverageLut)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(effective.songtiHorizontalEmboldenStrength)
        profile = TypographicProfile.build(effective, dpDensity)
        // 审阅视图按**这本书**上次的选择落位（本书私有设置；没切换过 = 普通阅读视图）。
        // 必须在建引擎之前取：`initialReviewMode` 决定开书直接落在哪套空间（省一次白排）。
        reviewActive = effective.reviewMode
        Logger.w(TAG, "★ ReaderActivity onCreate path=${bookPath != null} bookId=$bookId")

        // 先取颜色主题再收敛系统栏：上下栏显示时状态栏压在工具栏上，图标必须按外壳配色取。
        val colorTheme = ColorThemeMode.fromName(settingsStore.load().colorTheme)
        this.colorTheme = colorTheme
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemBars()
        // 移除系统手势导航底线：禁用导航/状态栏对比度强制（否则部分 ROM 划线/铺底），配下面的 nav 隐藏，按 API 级别守卫。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        window.decorView.setBackgroundColor(Color.TRANSPARENT)

        // 系统栏显隐动画的逐帧回调：把状态栏 inset 写进状态，顶栏 translationY 与状态栏逐帧对齐。
        // 键盘同理：标注卡片要贴着键盘上沿一起升/降，所以也在这里拿逐帧值（D-30）。
        ViewCompat.setWindowInsetsAnimationCallback(
            window.decorView,
            object : WindowInsetsAnimationCompat.Callback(
                WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE,
            ) {
                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>,
                ): WindowInsetsCompat {
                    statusInsetTopPx.intValue = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
                    // 导航栏与状态栏同属 systemBars 动画：逐帧同步，底栏跟着系统栏一起升降，不先压一下再跳。
                    navigationBarInsetBottomPx.intValue =
                        insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                    // 只有键盘自己在动时才写这个值：顺带动画（如系统栏）里 getInsets(ime) 是静态值，
                    // 而这个窗口 `adjustNothing` 根本不派发静态 IME insets（恒 0），写进去会把卡片打回屏幕底。
                    if (runningAnimations.any { it.typeMask and WindowInsetsCompat.Type.ime() != 0 }) {
                        imeInsetBottomPx.intValue =
                            insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    }
                    return insets
                }
            },
        )
        // 静态兜底：系统栏显隐结束、转屏、分屏等不一定走上面的逐帧回调（API 30 以下也没有逐帧回调），
        // 这里在 insets 变化时补一次，避免底栏让位量停在旧值上。
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            statusInsetTopPx.intValue = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            navigationBarInsetBottomPx.intValue =
                insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            insets
        }

        setContent {
            OrilumnAppTheme(colorTheme) {
                ReaderShell()
            }
        }
    }

    /** 打开书籍并构建引擎单实例（复用 legacy openBook 语义：resolve → reader → layouter →
     *  controller + setViewport；open()/locateStart() 由 [TabletReaderHost.open] 在 ReaderScreen 内收口）。 */
    private suspend fun openBookEngine(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val loaded: BookDocumentController? = withContext(Dispatchers.IO) {
            runCatching {
                // C2-P2b-3: 引擎诊断总闸（was EngineLog.enabled = BuildConfig.DEBUG）。
                orilumn.reader.engine.EngineDiag.enabled = orilumn.reader.BuildConfig.DEBUG
                // 用户字库先进共用 skia 集合（整形与绘制同一实例；否则首排按系统字体断行，
                // 绘制切内嵌字体即全书错位）。IO 内同步等，不与首排抢跑。
                // P2-b: 新书清掉旧书内字体条目（池刷新只含本书）。
                bookFontEntries = emptyList()
                // F4c: 系统族落行改由启动检测/面板可见性驱动，不随开书执行，避免抢占锚页排版。
                refreshSkiaFonts()
                val file = BookFileResolver(this@ReaderActivity).resolve(bookPath ?: return@runCatching null)
                    ?: return@runCatching null
                val reader = ZipEpubResourceReader(file.absolutePath)
                val imageLoader = orilumn.reader.engine.ImageLoader(reader)
                val c = BookDocumentController(
                    reader,
                    orilumn.reader.engine.BoxChapterLayouter(imageLoader = imageLoader),
                    profile,
                    TAG,
                    lifecycleScope,
                    imageLoader = imageLoader,
                    // 调度重构：应用级共享队列（排版与系统级字体扫描同池，翻页/栅格抢占才可能）。
                    sharedScheduler = orilumn.reader.engine.AppTaskScheduler.scheduler,
                )
                c.cacheRoot = this@ReaderActivity.cacheDir.absolutePath.toPath()
                // 开书前那次池同步发生在控制器创建之前，签名在这里补上（页面快照键的一部分）。
                c.fontPoolSignature = lastPoolFaceSig
                // 磁盘分页表构建号：发版即 versionCode 递增 → 旧构建的表统一失效（见 PaginationCacheCodec）。
                c.diskCacheVersion = orilumn.reader.BuildConfig.VERSION_CODE
                c.onPaginationTableWritten = { id ->
                    val next = effective
                    lifecycleScope.launch(Dispatchers.IO) {
                        settingsPersistMutex.withLock {
                            settingsPersist.freezeLayout(id, next)
                        }
                    }
                }
                c.setViewport(w, h)
                // 章字体需求回调：整形前把本章命中的导入面追装进池（首绘即对，无跳变）。
                c.onDemandFonts = { demand -> topUpSkiaFonts(demand) }
                // P2-b: 书内字体回调：整形前把本章 @font-face 字节并入池（首绘即对）。
                c.onBookFonts = { fonts -> syncBookFonts(fonts) }
                // Q1 遗留接线补齐：宿主在此装配（此前从未构造，ReaderScreen 恒取空快照 → 白屏）。
                tabletHost = TabletReaderHost(
                    c,
                    bookId,
                    repository,
                    initialReviewMode = reviewActive,
                    attachmentReader = reader,
                    bookSettingsStore = bookSettingsStore,
                )
                c
            }.getOrNull()
        }
        if (loaded != null) {
            engine = loaded
            // 面板门控与引擎同寿命（共享收口 PanelRelayoutGate，桌面同调）。
            panelGate = orilumn.reader.engine.PanelRelayoutGate(loaded)
            Logger.w(TAG, "open ok chapters=${loaded.chapterCount}")
        } else {
            openFailed = true
            Logger.w(TAG, "打开失败")
            finish()
        }
    }

    /** 引擎构建 + [ReaderScreen] 装配的 Compose 壳。 */
    @Composable
    private fun ReaderShell() {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val density = LocalDensity.current.density
            val pxW = with(LocalDensity.current) { maxWidth.toPx().roundToInt() }
            val pxH = with(LocalDensity.current) { maxHeight.toPx().roundToInt() }
            val bgTone = remember(effective, density) { TypographicProfile.build(effective, density).bgColor }

            // 打开书籍并构建引擎（一次；视口就绪后触发）。
            // R5/S6：视口变化 ≡ 改参。setViewport 返回 true 即真变：新尺寸先进视口，
            // 再走关面板同款全套（diff 必变，无需比对；面板开着时 defer 照旧抑制 B1，关闭再补）。
            LaunchedEffect(pxW, pxH) {
                val c = engine
                if (c == null && !openFailed) openBookEngine(pxW, pxH)
                else if (c != null && c.setViewport(pxW, pxH)) {
                    Logger.w(TAG, "viewport changed -> whole-book relayout ${pxW}x${pxH}")
                    // 重建已由 configChanges 接管，不走这里；但系统栏高度可能随横竖变化，
                    // 静态 inset 在此刷新（与 create/resume 同口径），否则内容偏移沿用旧值。
                    syncSystemInsets()
                    relayoutPending = false
                    val liveLoop = relayoutJob
                    val p = currentPos
                    val ch = p?.chapter ?: 0
                    // 旋转也是「同一次阅读位置」的版式变更：沿用已有锚点（面板拖动中旋转也不许换锚）；
                    // 没有钉子就按当前页首钉住——连续旋转才不会每次退掉一截。
                    relayoutAnchor.pin(ch, p?.slice?.charStart ?: 0)
                    val a = relayoutAnchor.resolve(ch, p?.slice?.charStart ?: 0)
                    lifecycleScope.launch(Dispatchers.Default) {
                        liveLoop?.join()
                        val r = c.finalizeRelayoutAll(a.chapter, a.char)
                        withContext(Dispatchers.Main) {
                            if (r != null) applyReflowResult(c, r)
                        }
                    }
                }
            }

            if (openFailed) {
                Text(
                    text = "无法打开书籍",
                    color = ComposeColor(0xFF999999),
                    fontSize = 14.sp,
                    modifier = Modifier.align(Alignment.Center),
                )
                return@BoxWithConstraints
            }

            val snapshot = remember(tabletHost) {
                // 用户真的换了位置才松开改参锚点（翻页/跳章/进度条/开书）：重排落位与保存不算。
                tabletHost?.let {
                    SnapshotReaderHost(it, { pos -> currentPos = pos }, { relayoutAnchor.release() })
                }
            }
            // 首次开书不探测：新模型里「每本书先读原书」靠**没配就不发声明**让级联自己读，
            // 开书路径零额外工作（原书实测读数只在打开设置面板时量一次，见 openSettingsPanel）。
            if (snapshot != null) {
                ReaderScreen(
                    host = snapshot,
                    settings = effective,
                    fontEntries = fontEntries,
                    statusBarInset = with(LocalDensity.current) { (statusInsetTopPx.intValue / density).dp },
                    // 底栏让位：工具栏可见时导航栏也显示，阅读页 edge-to-edge，不抬上去就被盖住。
                    navigationBarInset = with(LocalDensity.current) {
                        (navigationBarInsetBottomPx.intValue / density).dp
                    },
                    // 键盘高度只能从动画回调里拿（本窗口 adjustNothing，静态 IME insets 恒 0）。
                    // API 30 以下系统不派发逐帧回调，交回共享层读系统 insets（与旧行为一致）。
                    imeInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        with(LocalDensity.current) { (imeInsetBottomPx.intValue / density).dp }
                    } else {
                        null
                    },
                    onBack = { finish() },
                    onNight = {
                        commitSettings(effective.copy(scheme = if (effective.scheme == "night") "day" else "night"), typographyChanged = true)
                    },
                    onSettings = { openSettingsPanel() },
                    onToc = { openPanel(ReaderPanelPage.Toc) },
                    onBookmark = { openPanel(ReaderPanelPage.Bookmarks) },
                    onNote = { openPanel(ReaderPanelPage.Annotations) },
                    onRevision = { openPanel(ReaderPanelPage.Revisions) },
                    onReview = { toggleReviewMode() },
                    reviewActive = reviewActive,
                    nightActive = effective.scheme == "night",
                    onLightChange = { applyPhysicalBrightness(it) },
                    onLightCommit = { commitBrightness(it) },
                    onSettingsCommit = { commitPrefs(it) },
                    onBarsVisibleChanged = { visible, instant ->
                        barsVisible = visible
                        applySystemBars(instant)
                    },
                    externalPos = externalPos,
                    externalEpoch = externalEpoch,
                    externalJump = externalJump,
                    hostJumpResolving = hostJumpResolving,
                    onJumpSettled = { hostJumpResolving = false },
                    fallbackPos = currentPos,
                    contentRevision = layoutRevision,
                    annotationsEpoch = annotationsEpoch,
                    bookmarksEpoch = bookmarksEpoch,
                )
            } else {
                // 加载背页（打开的背色与正文一致）。
                Box(Modifier.fillMaxSize().background(ComposeColor(bgTone)))
            }

            // R3 收敛：目录与标注共用同一个左侧抽屉（D-23）；返回键由壳承载（S31，不进面板）。
            val tocItems = engine?.toc() ?: emptyList()
            val tocTitles = remember(tocItems) { chapterTitlesOf(tocItems) }
            val fragments = panelFragments
            BackHandler(enabled = panelPage != null) { closePanel() }
            ReaderSidePanel(
                visible = panelPage != null,
                page = panelPage ?: panelLastPage,
                onPageChange = { page -> panelPage = page; panelLastPage = page },
                scheme = effective.scheme,
                onDismiss = { closePanel() },
                tocContent = {
                    ReaderTocBody(
                        toc = tocItems,
                        currentChapter = currentPos?.chapter ?: 0,
                        scheme = effective.scheme,
                        currentFragments = fragments,
                        onSelect = { item -> tocJump(item) },
                        onDismiss = { closePanel() },
                        // 目录页码：每个目录项按自己的锚点算；磁盘表逐章补齐时代际变化，目录跟着刷新。
                        tocItemStartPages = { tabletHost?.tocItemStartPages() ?: IntArray(0) },
                        pageNumberRevision = { tabletHost?.pageNumberRevision() ?: 0 },
                        hasKeyboard = resources.configuration.keyboard != Configuration.KEYBOARD_NOKEYS,
                    )
                },
                bookmarksContent = {
                    ReaderBookmarkPanel(
                        scheme = effective.scheme,
                        load = { tabletHost?.bookmarksForBook() },
                        // 书签记的是「正在读的这一页」：添加动作只看当前定位，读者不必先去目录找位置。
                        onAddCurrent = {
                            currentPos?.let { tabletHost?.addBookmarkAt(it) }?.also { bookmarksEpoch++ }
                        },
                        onDelete = { bookmark ->
                            val ok = tabletHost?.deleteBookmark(bookmark.id) ?: false
                            if (ok) bookmarksEpoch++
                            ok
                        },
                        onJump = { bookmark -> bookmarkJump(bookmark) },
                        chapterTitles = tocTitles,
                        currentChapter = currentPos?.chapter ?: 0,
                        onDismiss = { closePanel() },
                    )
                },
                annotationsContent = {
                    ReaderAnnotationPanel(
                        scheme = effective.scheme,
                        load = { tabletHost?.annotationsForBook() ?: emptyList() },
                        // 开书后台预读的快照：抽屉第一帧就有清单，不再「先空白后填充」。
                        initial = tabletHost?.cachedAnnotations(),
                        onDelete = { annotation ->
                            val ok = tabletHost?.deleteAnnotation(annotation.id) ?: false
                            // 删当前章的标注后，屏幕上的装饰也要同时消失（epoch 由阅读面单独重读）。
                            if (ok) annotationsEpoch++
                            ok
                        },
                        onJump = { annotation -> annotationJump(annotation) },
                        chapterTitles = tocTitles,
                        currentChapter = currentPos?.chapter ?: 0,
                        onDismiss = { closePanel() },
                    )
                },
                revisionsContent = {
                    ReaderRevisionPanel(
                        scheme = effective.scheme,
                        load = { tabletHost?.textRevisionsForBook() },
                        // 开书后台预读的快照：抽屉第一帧就有清单，不再「先空白后填充」。
                        initial = tabletHost?.cachedTextRevisions(),
                        onDelete = { revision ->
                            when (val outcome = tabletHost?.deleteTextRevision(revision, currentPos)) {
                                is TextRevisionDeleteOutcome.Success -> {
                                    // 正文变了：版式号 +1 强制当前页重取；删的是当前章时按宿主给的新落位走。
                                    relayoutAnchor.release()
                                    layoutRevision++
                                    outcome.pos?.let { target ->
                                        currentPos = target
                                        pushExternalPos(target)
                                    }
                                    true
                                }
                                else -> false
                            }
                        },
                        chapterTitles = tocTitles,
                        currentChapter = currentPos?.chapter ?: 0,
                        onJump = { revision -> revisionJump(revision) },
                        // 行摘要与正文审阅视图取同一份审阅空间数据（绿 `**` / 红 `## ` / ¶ 都在）。
                        excerptOf = { revision ->
                            tabletHost?.textRevisionReviewExcerpt(revision.chapter, revision.id)
                        },
                        onDismiss = { closePanel() },
                    )
                },
            )

            // 设置抽屉用共享实现（R3 同口径）；返回键由壳承载，直接关面板。
            BackHandler(enabled = settingsOpen) { closeSettingsPanel() }
            ReaderSettingsPanel(
                visible = settingsOpen,
                settings = panelSettings,
                fontEntries = fontEntries,
                fontScanProgress = fontScanProgress,
                onDismiss = { closeSettingsPanel() },
                onPreview = { previewLive(it) },
                onCommitTypography = { commitSettings(it, typographyChanged = true) },
                onSaveAsDefault = { settingsPersist.saveAsDefault(panelSettings) },
                onCommitLight = { commitSettings(it, typographyChanged = false) },
                cffStemDarkeningSupported = true,
                // 颜色滑条拖动中只应用不落盘：色槽与正文墨迹随手实时变，松手才写设置。
                onPreviewLight = { liveApply(it) },
                // 设置首页「审阅模式」：与底栏「审阅」同一状态、同一个入口。
                reviewActive = reviewActive,
                onToggleReview = { toggleReviewMode() },
                customThemes = customThemes,
                onSaveTheme = { preset ->
                    val next = ReaderThemeMath.saveTheme(customThemes, preset.bg, preset.fg)
                    if (next != customThemes) { persistCustomThemes(next); customThemes = next }
                },
                onDeleteTheme = { preset ->
                    val next = ReaderThemeMath.deleteTheme(customThemes, preset.bg, preset.fg)
                    if (next != customThemes) { persistCustomThemes(next); customThemes = next }
                },
                readSystemBrightness = { readSystemBrightnessPercent().roundToInt() },
                // 无物理键盘不画焦点行背景（蓝牙键盘接上即恢复，configuration 活查）。
                hasKeyboard = resources.configuration.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS,
                onFontHide = { ids ->
                    lifecycleScope.launch {
                        val fam = familyOfFontIds(ids)
                        ids.forEach { fontRepository.setHidden(it, true) }
                        if (fam != null) fallBackFontSlots(fam)
                        loadPanelFonts()
                        refreshFontsAndRelayout()
                    }
                },
                onFontUnhide = { ids ->
                    lifecycleScope.launch {
                        ids.forEach { fontRepository.setHidden(it, false) }
                        loadPanelFonts()
                        refreshFontsAndRelayout()
                    }
                },
                onFontDelete = { family ->
                    lifecycleScope.launch {
                        fontRepository.deleteFamily(family)
                        fallBackFontSlots(family)
                        loadPanelFonts()
                        refreshFontsAndRelayout()
                    }
                },
                canFontImport = true,
                onFontImport = {
                    openFontManager(FileManagerRequest(FileManagerMode.Import, FileManagerKind.Font))
                },
                showImportedSection = true,
            )
            fontManagerRequest?.let { request ->
                FileManagerScreen(
                    request = request,
                    host = fileManagerHost,
                    onClose = { completed ->
                        fontManagerRequest = null
                        if (completed && request.mode == FileManagerMode.Import) {
                            loadPanelFonts()
                            refreshFontsAndRelayout()
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    // ---- Settings panel ----

    /**
     * 打开设置面板：先按当前章量一次原书实测读数（首行缩进 / 行高），只填空着的那几个滑块
     * （读者没配的项显示书的真实值；书没写行高就显示 1.5）。读数**不落盘、不进版式**，
     * 所以只更新面板状态，不触发重排。
     */
    private fun openSettingsPanel() {
        panelPage = null
        panelSettings = effective
        settingsOpen = true
        loadPanelFonts()
        // 系统栏不在这里单独收：面板前置的收栏与点屏幕中间走同一段代码，宿主只认 barsVisible。
        // 面板读数（两端同调，共享 BookDocumentController.bookStyleReadings）。
        val c = engine
        val ch = currentPos?.chapter
        if (c != null && ch != null) {
            val base = panelSettings
            val px = profile.bodyPx
            val dn = profile.density
            lifecycleScope.launch {
                val measured = withContext(Dispatchers.Default) { c.bookStyleReadings(ch, px, base, dn) }
                // 四项读数一起合（段距 / 字距同样是「没配就显示书的值」，漏了就退回 0）。
                // 读者已经拖过的值不能被一次迟到的读数覆盖。
                if (settingsOpen) panelSettings = panelSettings.withStyleProbesFrom(measured)
            }
        }
        // 面板开抑制 + 关门控走共享收口（PanelRelayoutGate，桌面同调）；关闭时若排版真实
        // 变化再整书重跑（门控内指纹判定）。
        panelGate?.onPanelOpen()
        // 锚点只钉一次：拖动期间每次预览落位都会改写当前页首，拿它当下一轮锚点会一路往回退。
        currentPos?.let { relayoutAnchor.pin(it.chapter, it.slice.charStart) }
        // 需求模式（方案 §2.4/§3.4，与桌面同式）：面板要用 ⇒ 同键 `fontscan` 提档池顶，
        // 立即实扫；逐族落库回调重读 DB，列表增量长出（库热时指纹没变，什么都不做）。
        val scan = AndroidFontScan.scanner(this)
        scan.onFamilyScanned = { done, total ->
            // 逐族落库回调：主线程重读 DB 增量刷新列表 + 更新「已 N / 共 M 族」进度（扫完即隐藏）。
            lifecycleScope.launch {
                fontScanProgress = if (done < total) FontScanProgress(done, total) else null
            }
            loadPanelFonts()
        }
        lifecycleScope.launch { runCatching { scan.onPanelVisibility(true) } }
        Logger.w(TAG, "open settings panel")
    }

    private fun closeSettingsPanel() {
        settingsOpen = false
        applySystemBars()
        // 需求模式退出：同键 `fontscan` 降回 45 续跑（在途时；已扫完重提是白跑，扫描器内判）。
        val scan = AndroidFontScan.scanner(this)
        scan.onFamilyScanned = { _, _ -> }
        fontScanProgress = null
        lifecycleScope.launch { runCatching { scan.onPanelVisibility(false) } }
        val c = engine
        val gate = panelGate
        if (c != null && gate != null) {
            // 先停掉实时节流循环并等其当前迭代落位，避免两趟后台塑形并发作用于同一章；
            // 整书重跑与否由共享门控按指纹判定（含重入消费，第二次关闭不再跑）。
            relayoutPending = false
            val liveLoop = relayoutJob
            val p = currentPos
            // 关面板这次落位仍用开面板钉住的锚点（拖动已把落位页首写回定位，不能拿它当锚）。
            val a = relayoutAnchor.resolve(p?.chapter ?: 0, p?.slice?.charStart ?: 0)
            lifecycleScope.launch(Dispatchers.Default) {
                liveLoop?.join()
                val r = gate.onPanelClose(a.chapter, a.char)
                withContext(Dispatchers.Main) {
                    if (r != null) {
                        Logger.w(TAG, "close settings panel -> typography changed, whole-book relayout")
                        applyReflowResult(c, r)
                    }
                }
            }
        }
    }

    // ---- Settings panel font/theme platform seams (shell-owned) ----

    /** 打开字体文件管理器：未获得存储权限时先申请，未获授权则不打开。 */
    private fun openFontManager(request: FileManagerRequest) {
        if (!fileManagerHost.needsAllFilesAccess()) {
            fontManagerRequest = request
            return
        }
        fileManagerHost.requestAllFilesAccess { granted ->
            if (granted) {
                fontManagerRequest = request
            } else {
                android.widget.Toast.makeText(
                    this@ReaderActivity,
                    FileManagerCopy.ACCESS_DENIED,
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /**
     * 字库**只读 DB** 重载（与桌面 `refreshFonts` 同式，方案 §2.1 收口）：
     * 系统行的枚举/落库由字体扫描任务负责（启动检测 / 面板提档），本函数不再触发任何扫描，
     * **开书**、开面板与导入/隐藏/删除后重读列表都是同一个廉价的 DB 直读。
     */
    private fun loadPanelFonts() {
        lifecycleScope.launch {
            fontEntries = runCatching { fontRepository.entries() }.getOrDefault(emptyList())
        }
    }

    /** 隐藏/删除的族若正被槽位引用 → 回退跟随原书（沿旧 FontManagerPanel 口径）。 */
    private fun fallBackFontSlots(family: String) {
        val s = panelSettings
        if (family != s.fontBody && family != s.fontTitle && family != s.fontCode &&
            family != s.fontSerif && family != s.fontSans &&
            family != s.fontKaiti && family != s.fontFangsong
        ) return
        commitSettings(
            s.copy(
                fontBody = s.fontBody.takeUnless { it == family } ?: "",
                fontTitle = s.fontTitle.takeUnless { it == family } ?: "",
                fontCode = s.fontCode.takeUnless { it == family } ?: "",
                fontSerif = s.fontSerif.takeUnless { it == family } ?: "",
                fontSans = s.fontSans.takeUnless { it == family } ?: "",
                fontKaiti = s.fontKaiti.takeUnless { it == family } ?: "",
                fontFangsong = s.fontFangsong.takeUnless { it == family } ?: "",
            ),
            typographyChanged = true,
        )
    }

    private fun familyOfFontIds(ids: List<Long>): String? =
        fontEntries.firstOrNull { e ->
            val id = (e as? FontEntry.System)?.id ?: (e as? FontEntry.Imported)?.face?.id
            id != null && id in ids
        }?.family

    private fun loadCustomThemes(): List<ThemePreset> = runCatching {
        val prefs = getSharedPreferences("reader_settings_ui", MODE_PRIVATE)
        val arr = JSONArray(prefs.getString(KEY_THEMES, "[]"))
        (0 until arr.length()).map { val o = arr.getJSONObject(it); ThemePreset(o.optString("label"), o.optString("bg"), o.optString("fg")) }
    }.getOrDefault(emptyList())

    private fun persistCustomThemes(list: List<ThemePreset>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("label", it.label).put("bg", it.bg).put("fg", it.fg)) }
        getSharedPreferences("reader_settings_ui", MODE_PRIVATE).edit().putString(KEY_THEMES, arr.toString()).apply()
    }

    // ---- Side panel (TOC / annotations, D-23) ----

    private fun openPanel(page: ReaderPanelPage) {
        settingsOpen = false
        panelPage = page
        panelLastPage = page
        if (page == ReaderPanelPage.Toc) refreshPanelFragments()
        // 系统栏不在这里单独收：面板前置的收栏与点屏幕中间走同一段代码，宿主只认 barsVisible。
        Logger.w(TAG, "open side panel $page")
    }

    /** 目录当页标题高亮放后台算：整章标记遍历不再卡在抽屉首帧，弹出速度才和设置面板一致。 */
    private fun refreshPanelFragments() {
        val c = engine
        val pos = currentPos
        if (c == null || pos == null) {
            panelFragments = emptySet()
            return
        }
        val chapter = pos.chapter
        val charStart = pos.slice.charStart
        val charEnd = pos.slice.charEnd
        lifecycleScope.launch(Dispatchers.Default) {
            val ids = c.currentPageFragmentIds(chapter, charStart, charEnd)
            withContext(Dispatchers.Main) { panelFragments = ids }
        }
    }

    private fun closePanel() {
        panelPage = null
        applySystemBars()
    }

    /**
     * 切换审阅视图（底栏「审阅」）：删除的字变红并划红色删除线，新增的字变绿。
     *
     * 排版层按「原文一字不删 + 新文字插在原区间之后」重排本章，所以改动的痕迹真的在版面上。
     * 它只是排版前的一步预处理：分页表 / 页数 / 页快照照常读写（内容版本按空间分开），
     * 页码照常算；只有**有修订的章**需要重排，没修订的章两种视图逐字相同、不动。
     * 切换后按当前页同一处内容重新落位（两个方向共用一条换算），不把读者弹回章首——
     * 大章先按当前页首那一行起一张临时页（页首不动），短章整章排完再落位。
     */
    private fun toggleReviewMode() {
        val host = tabletHost ?: return
        val from = currentPos ?: return
        val fromChar = from.slice?.charStart ?: 0
        val next = !reviewActive
        lifecycleScope.launch {
            // 切换与落位一步做完：换算在翻模式之前做，落位按新空间「页首最接近」选页。
            val landed = withContext(Dispatchers.IO) {
                host.switchReviewMode(next, from.chapter, fromChar)
            }
            val nowOn = host.isReviewMode()
            // 模式没真的变（重复点按 / 没有修订可切）：不动版面，免得白刷一次。
            if (nowOn == reviewActive) return@launch
            reviewActive = nowOn
            // 记住这本书的选择（本书私有）：下次开这本书按它直接落位，不再每次都是同一个视图。
            // 只改设置不动版面：审阅空间已经切好了，这里只是落盘。
            if (effective.reviewMode != nowOn) {
                val next = effective.copy(reviewMode = nowOn)
                effective = next
                persistSettings(next)
            }
            // 标注装饰与行文本的坐标空间都换了（原书/渲染 ↔ 审阅）：重读当前章标注，
            // 版式号 +1 强制行/图/背景重取。
            annotationsEpoch++
            relayoutAnchor.release()
            layoutRevision++
            if (landed != null) {
                currentPos = landed
                pushExternalPos(landed)
            }
            Logger.w(
                TAG,
                "review mode -> $nowOn landed=${landed?.chapter}/${landed?.slice?.charStart}",
            )
        }
    }

    /**
     * 清单跳转统一入口（目录/书签/标注/修订共用）：等待画面从**点击**就点亮——解析
     * （host.jumpTo*）在 IO 上跑，这段时间阅读面按 [hostJumpResolving] 盖画面；解析成功
     * 推送给阅读面后显隐交给它的 externalInFlight 结算、本旗经结算回调收回（两段接力不留缝），
     * 解析失败直接收回。改参锚点作废的语义各跳转一致，收在这里不再各写一遍。
     */
    private fun launchJump(resolve: suspend (TabletReaderHost) -> ReaderPos?) {
        val host = tabletHost ?: return
        hostJumpResolving = true
        lifecycleScope.launch(Dispatchers.IO) {
            val target = runCatching { resolve(host) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (target != null) {
                    // 清单跳转是导航：改参锚点作废，下一次改参按新的当前页首取。
                    relayoutAnchor.release()
                    currentPos = target
                    pushExternalPos(target, jump = true)
                } else {
                    hostJumpResolving = false
                }
            }
        }
    }

    /** 标注清单跳转：落到包含该标注起点的页（与目录跳转同口径），落位后保存进度并关面板。 */
    private fun annotationJump(annotation: Annotation) {
        panelPage = null
        applySystemBars()
        launchJump { host -> host.jumpToChar(annotation.chapter, annotation.charStart) }
    }

    /** 修订清单跳转：落到包含该修订起点的页（与标注清单同一跳转口径，原书→渲染由宿主换算）。 */
    private fun revisionJump(revision: TextRevision) {
        panelPage = null
        applySystemBars()
        launchJump { host -> host.jumpToChar(revision.chapter, revision.charStart) }
    }

    /** 书签跳转：落到该书签页首（与标注 / 修订清单同一跳转口径，原书→渲染由宿主换算）。 */
    private fun bookmarkJump(bookmark: Bookmark) {
        panelPage = null
        applySystemBars()
        launchJump { host ->
            host.jumpToChar(bookmark.chapter, bookmark.charStart).also { target ->
                Logger.d(
                    TAG,
                    "bookmark jump id=${bookmark.id} ch=${bookmark.chapter} char=${bookmark.charStart} " +
                        "-> ${target?.chapter}/${target?.slice?.charStart}",
                )
            }
        }
    }

    /** 目录跳转：[item.fragment] 锚定子节自身标题页（回退章首），关抽屉后经 host 落位（finalizeOnLeave 语义）。 */
    private fun tocJump(item: TocItem) {
        closePanel()
        val idx = item.index ?: return
        launchJump { host -> host.jumpToToc(idx, item.fragment) }
    }

    // ---- Settings commit / preview ----

    /**
     * 统一入口：liveApply 后，排版变化走节流重排，亮度输入真变才重应用物理背光；随后持久化。
     *
     * 旁注字体是**例外的一条**：它不进版式（`withoutNonLayout`），所以走「无重排」，
     * 但字形仍从共用池取 —— 先装池再应用，覆盖层首画就是新字形（见下面的分支）。
     */
    private fun commitSettings(next: ReaderSettings, typographyChanged: Boolean) {
        val prev = effective
        if (!typographyChanged && (next.noteFont != prev.noteFont || next.noteFontWeight != prev.noteFontWeight)) {
            commitNoteFont(next)
            return
        }
        // 批注嵌入这一族是**章级**版式：引擎只作废真有批注的那几章（`setNoteEmbedEnabled` /
        // `setChapterNotes`），眼前这一章由阅读面的嵌入 effect 按原书锚点重排。走通用排版提交
        // 会在收尾时请求整书 B2（关面板那一拍尤其容易撞上），七百多章挨个读表头，与改动范围
        // 不成比例 ⇒ 这一族只应用设置，不排整书（其余版式项一个都没动）。
        if (typographyChanged && next.withoutNoteEmbedLayout() == prev.withoutNoteEmbedLayout()) {
            if (next.noteFont != prev.noteFont || next.noteFontWeight != prev.noteFontWeight) {
                // 嵌入激活时的批注字体同样要先把面装进池，否则首绘按回退字形断行。
                commitNoteFont(next)
            } else {
                liveApply(next)
                if (backlightChanged(prev, next)) applyPhysicalBrightness(next)
                persistSettings(next)
            }
            return
        }
        liveApply(next)
        // 排版提交先刷新字库池再重排：换选已导入字体只改槽，不断行也可能同分页，
        // 池不跟进则新族名无处解析、画出来只能回退（切字体无效的根因）。
        if (typographyChanged) {
            refreshFontsThenRelayout()
        } else if (backlightChanged(prev, next)) {
            applyPhysicalBrightness(next)
        }
        persistSettings(next)
    }

    /**
     * 旁注字体提交：**先装池、再应用**。
     *
     * 顺序不能反：覆盖层按内容键缓存整页图，先应用就会先按旧池画一版回退字形，
     * 池随后装好时那张图已经在缓存里了（只有池代次变化才会重画，见 `NoteFontPool`）。
     * 装池是读字体文件 + 装配集合，几十毫秒量级；连点换字体时后一次取消前一次，
     * 落地的永远是读者最后选的那一个。
     */
    private var noteFontCommitJob: Job? = null

    private fun commitNoteFont(next: ReaderSettings) {
        // 面板立刻显示新选择（字库页的「当前字体」标签跟着动），页面等池装好再换字形。
        panelSettings = next
        noteFontCommitJob?.cancel()
        noteFontCommitJob = lifecycleScope.launch {
            syncSkiaPool(orilumn.reader.engine.css.FontDemand.EMPTY, noteSettings = next)
            val prev = effective
            liveApply(next)
            if (backlightChanged(prev, next)) applyPhysicalBrightness(next)
            persistSettings(next)
        }
    }

    /** 拖拽实时应用（不落盘）：更新 effective/profile 与引擎持有 profile。排版由调用方节流重排。 */
    private fun liveApply(next: ReaderSettings) {
        panelSettings = next
        // 先同步渲染配置再提交 effective：后面的重排/重绘与缓存失效都按新代次生效，
        // 且状态提交后的重组能立刻读到新代次（页栅格/覆盖层随之失效）。
        SkiaRenderConfig.setTextCoverageLut(next.textCoverageLut)
        SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(next.songtiHorizontalEmboldenStrength)
        effective = next
        profile = TypographicProfile.build(next, dpDensity)
        // 字重不在此下发：它已是 UI 层（tier 44）声明，随 profile 进级联即生效。
        engine?.profile = profile
        // 批注嵌入总开关（方案 §6.2）：折叠所有批注 = 不嵌入，正文行流回到只有原书文字。
        // 这里只翻开关；按原书锚点重排由阅读面那个 effect 统一做（它拿着前后两张表）。
        engine?.setNoteEmbedEnabled(next.noteEmbed && !next.noteCollapseAll)
        // 正文底色滑条可能翻过明暗阈值，状态栏图标跟着换（只设 appearance，不碰显隐）。
        syncBarIconTone()
    }

    /** 面板实时预览（排版项）：应用 + 防抖重排，不落盘。 */
    private fun previewLive(next: ReaderSettings) {
        val prev = effective
        liveApply(next)
        // 只动批注嵌入族（批注字号滑条在嵌入激活时走这条）：章级版式，引擎按章作废、
        // 阅读面的嵌入 effect 按原书锚点重排本章。这里排整书只会把七百多章的表头白读一遍。
        if (next.withoutNoteEmbedLayout() == prev.withoutNoteEmbedLayout()) return
        scheduleRelayout()
    }

    /**
     * 亮度手势收尾提交：只有背光输入（跟随系统 / 偏移 / 自定义亮度）真变才动窗口背光。
     * 批注偏好记忆等设置类提交已分走 [commitPrefs]——若走这里，会拿系统亮度的一次性
     * 读数重写 window.screenBrightness，把自动亮度覆盖成固定值（「突然变亮」的根因）。
     */
    private fun commitBrightness(next: ReaderSettings) {
        val prev = effective
        effective = next
        if (backlightChanged(prev, next)) applyPhysicalBrightness(next)
        persistSettings(next)
        syncBarIconTone()
    }

    /**
     * 设置类提交（批注类别 / 颜色 / 线型 / 上次动作的记忆）：只更新状态并持久化。
     * 不动背光、也不重算系统栏图标：这些设置与背光无关，底色也没变。
     */
    private fun commitPrefs(next: ReaderSettings) {
        effective = next
        persistSettings(next)
    }

    /**
     * 持久化：双层语义收归共享 [orilumn.reader.data.settings.PerBookSettings]
     * （全局项只写全局、私有项只写本书，两侧零交叉；私有项永不写全局）。
     */
    private val settingsPersist by lazy {
        orilumn.reader.data.settings.PerBookSettings(
            settingsStore,
            bookSettingsStore,
            orilumn.reader.data.settings.DefaultSettingsStore(File(filesDir, "settings").absolutePath),
        )
    }

    /**
     * 设置写入串行锁：每次提交都读「全局 + 本书 overlay」再整套写回，两次并发写会互相
     * 覆盖（后落盘的旧快照把新改动顶掉，表现为「改完没存 / 设置互相串」）。
     * 锁负责互斥，提交顺序由下面的序号保证。
     */
    private val settingsPersistMutex = Mutex()

    /**
     * 提交序号：`Mutex` 只保证互斥，不保证「先提交的先拿锁」（两个协程可能被不同 IO 线程
     * 取走后反序到达锁）。序号在提交时（主线程）分配，锁内比较：晚到的旧快照直接丢弃，
     * 不让它把新改动顶掉。
     */
    private var settingsPersistSubmitted = 0L
    private var settingsPersistApplied = 0L

    private fun persistSettings(next: ReaderSettings) {
        val seq = ++settingsPersistSubmitted
        val id = if (bookId >= 0) bookId else null
        lifecycleScope.launch(Dispatchers.IO) {
            settingsPersistMutex.withLock {
                if (seq <= settingsPersistApplied) return@withLock
                settingsPersist.persist(id, next)
                settingsPersistApplied = seq
            }
        }
    }

    /**
     * 排版敏感设置变更 → 固定周期节流本章轻刷新（保位，R4/S1：只动当前章，不废他章、不 bump 代际）。
     * 拖拽期间只要仍有 pending 标记就每隔 [RELAYOUT_INTERVAL_MS] 用最新 profile 刷一次，保证滑块跟手；
     * 不做逐帧取消+重启。整书覆盖在循环结束 + 关面板全套（S2）时补。
     */
    private fun scheduleRelayout() {
        relayoutPending = true
        if (relayoutScheduled) return
        relayoutScheduled = true
        // 交互起点钉锚：面板内已由开面板钉过（这里只认第一次），面板外这一轮重排自己钉。
        // 不钉的话每轮落位把「落位页首」当下一轮锚点，锚点会一路往回退（见 RelayoutAnchor）。
        currentPos?.let { relayoutAnchor.pin(it.chapter, it.slice.charStart) }
        relayoutJob = lifecycleScope.launch(Dispatchers.Default) {
            while (relayoutPending) {
                relayoutPending = false
                val c = engine ?: break
                val p = currentPos
                val a = relayoutAnchor.resolve(p?.chapter ?: 0, p?.slice?.charStart ?: 0)
                // 后台算新版式（保留当前章旧版式不闪），主线程原子替换。
                val r = c.prepareRelayoutLight(a.chapter, a.char)
                withContext(Dispatchers.Main) {
                    if (r != null) applyReflowResult(c, r)
                }
                if (relayoutPending) delay(RELAYOUT_INTERVAL_MS)
            }
            relayoutScheduled = false
            // 版式指纹真变（面板外提交——原书设置提交/字体回退）时清全书旧指纹磁盘表；
            // 指纹未变（夜间切换等非版式提交）是空操作，不误删当前参数下的有效磁盘表。B2 随后
            // 按新指纹逐章重写。
            engine?.cleanStaleDiskTables()
            engine?.requestWholeBookRelayout()
            relayoutJob = null
        }
    }

    /** 绑定重排结果并落位（版式变更收归控制器 [BookDocumentController.bindReflow]，此处只刷版本号与定位）。 */
    private fun applyReflowResult(c: BookDocumentController, r: BookDocumentController.ReflowResult) {
        if (!c.bindReflow(r)) return
        // 先 bump 版式号：行/图/背景缓存键随之失效（pos 相等时也强制重取）。
        layoutRevision++
        currentPos = ReaderPos(r.chapter, r.page, atCover = currentPos?.atCover == true)
        pushExternalPos(ReaderPos(r.chapter, r.page, atCover = currentPos?.atCover == true))
    }

    // ---- Brightness (physical backlight; overlay drawn by ReaderScreen's ReaderLightMask) ----

    /**
     * 应用物理背光（跟随系统 = 系统% + 偏移；自定义 0..100 直写；<0 收敛到 0，剩余压暗交给遮罩）。
     * 纯绘制遮罩（压暗/护眼暖色）在 shared-ui [ReaderLightMask]，本层只动 window 背光。
     *
     * 跟随系统且偏移为 0 时不写死窗口亮度（BRIGHTNESS_OVERRIDE_NONE），交给系统自动亮度；
     * 否则会拿 Settings.System 的一次性读数覆盖自适应结果，环境变暗后屏幕仍卡在旧亮度。
     */
    private fun applyPhysicalBrightness(s: ReaderSettings) {
        val value = backlightTargetPercent(s, readSystemBrightnessPercent())
            ?.let { it / 100f }
            ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = window.attributes.apply {
            screenBrightness = value
        }
    }

    /** 读当前系统亮度（0..100%）。读 SCREEN_BRIGHTNESS（0..255），失败回退 50%。 */
    private fun readSystemBrightnessPercent(): Float {
        val v = runCatching {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        }.getOrDefault(128)
        return (v.coerceIn(0, 255) / 255f) * 100f
    }

    // ---- Environment ----

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (::fileAccessRequester.isInitialized) fileAccessRequester.onActivityResult(requestCode)
    }

    override fun onResume() {
        super.onResume()
        applySystemBars()
        // 字体管理页导入/删除后回来：字库集合变化即重排（新度量不断行不变）。
        refreshFontsAndRelayout()
    }

    /** 字库刷新 + 按需重排（onResume 与面板内增删共用）：集合不变直接跳过。 */
    private fun refreshFontsAndRelayout() {
        lifecycleScope.launch(Dispatchers.Default) {
            if (refreshSkiaFonts() && engine != null) {
                // 字体集合真变：度量不进版式指纹，旧磁盘表按指纹清理抓不到
                // （同指纹文件的几何已旧）——「字体修改必须删旧表」，全清后
                // 由 B2 逐章重写。
                engine?.cleanAllDiskTables()
                scheduleRelayout()
            }
        }
    }

    /** 排版提交统一走这里：先等字库池跟上槽位，再重排（池未变也照排，边距字号同样要走）。 */
    private fun refreshFontsThenRelayout() {
        lifecycleScope.launch {
            refreshSkiaFonts()
            if (engine != null) scheduleRelayout()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 失焦会被系统清掉沉浸标志，回来重收敛，否则栏卡在显示态。
        if (hasFocus) applySystemBars()
    }

    /**
     * 系统栏只随上下栏可见性收敛：点屏幕中间收栏、开面板前直接收栏都走共享层同一段代码，
     * 宿主只在这里统一响应；开面板那次带 instant，系统栏也不播滑出动画。
     */
    private fun applySystemBars(instant: Boolean = false) {
        if (barsVisible) showSystemChrome() else hideSystemChrome(instant)
    }

    /** 同步当前状态栏/导航栏 inset（动画回调之外的静态时刻，如 create/resume/转屏）。 */
    private fun syncSystemInsets() {
        val insets = ViewCompat.getRootWindowInsets(window.decorView) ?: return
        statusInsetTopPx.intValue = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
        navigationBarInsetBottomPx.intValue =
            insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
    }

    /** 栏显示：状态栏 + 底部手势栏可见（controller.show，edge-to-edge 下唯一可靠路径）。 */
    private fun showSystemChrome() {
        syncSystemInsets()
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        window.statusBarColor = Color.TRANSPARENT
        val c = barsController()
        c.show(WindowInsetsCompat.Type.systemBars())
        syncBarIconTone(force = true)
    }

    /**
     * 栏隐藏（阅读中）：正常收栏用 controller 播滑出；开面板那次用 legacy 标志位让状态栏
     * 立即消失，手势 pill 仍交给 controller（legacy 标志对手势导航无效）。
     */
    private fun hideSystemChrome(instant: Boolean = false) {
        syncSystemInsets()
        val c = barsController()
        if (instant) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            c.hide(WindowInsetsCompat.Type.navigationBars())
        } else {
            c.hide(WindowInsetsCompat.Type.systemBars())
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
        window.statusBarColor = Color.TRANSPARENT
        // 隐藏期间也必须同步：栏虽不可见，但 appearance 标志是持久的 —— 不更新的话，
        // 换书/切阅读主题后图标要等「栏重新显示」那一次才拿到新值（阅读中栏一直是隐藏的）。
        // 上面的 legacy 标志位赋值会清掉 appearance，所以这里必须强制重发，不能被去重吞掉。
        syncBarIconTone(force = true)
    }

    /**
     * 同步系统栏**图标明暗**（不碰显隐、不触发动画）。
     *
     * 判据只看图标下方**实际背景**：上下栏可见时顶栏背景上探到状态栏（工具栏自己让出
     * statusBarInset），所以按界面外壳配色取反；上下栏收起时状态栏压在正文上，按正文底色取反。
     * 面板打开前已先收栏，判据仍只看上下栏；两端共用 [applyBarIconTone] 做最后的 native 设置。
     * 只在判定翻转时才动（[barsLightToneApplied] 去重），拖底色滑块绝大多数帧零 native 调用；
     * 显隐切换会重设 legacy 标志位并清掉 appearance，所以 [force] 的调用点无条件重发一次。
     */
    private fun syncBarIconTone(force: Boolean = false) {
        val shellDark = colorTheme.resolved(
            resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        )
        val lightBackground = if (barsVisible) {
            !shellDark
        } else {
            TypographicProfile.wantsLightBarIcons(effective)
        }
        if (!force && lightBackground == barsLightToneApplied) return
        barsLightToneApplied = lightBackground
        barsController().applyBarIconTone(lightBackground)
    }

    /**
     * 上次已施加到系统栏的图标明暗（true = 浅底深色图标）。`null` = 尚未施加过，
     * 保证首次同步必落一次 native 设置；不能用固定 Boolean 初值，否则目标值恰好相等时
     * 会被去重吞掉（深色底要浅色图标时 `false == false` 就会漏设）。
     */
    private var barsLightToneApplied: Boolean? = null

    /** 系统栏控制器：transient 模式——边缘滑动临时 peek 后自动回藏，不与应用工具栏状态打架。 */
    private fun barsController(): WindowInsetsControllerCompat =
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

    override fun onBackPressed() {
        finish()
    }

    override fun onPause() {
        super.onPause()
        // 离开阅读页、书架重新可见之前记时间：开书/转场期间不写库，返回时顺序已排好，
        // 读者不会看到书架在自己眼前重排。被系统直接杀死则保留上一次阅读时间。
        if (bookId >= 0) {
            lifecycleScope.launch(Dispatchers.IO) { repository.touchRead(bookId) }
        }
    }

    override fun onDestroy() {
        BookImportEvents.removeOnBookReplaced(onBookReplaced)
        // 退出收口：最后定位的 finalize + 落盘（ReaderScreen 已防抖，这里兜底）。
        val host = tabletHost
        val p = currentPos
        if (host != null && p != null) host.onSaveProgress(p)
        // R13: 先落盘再杀后台（close 只停塑形，不管落盘）。
        host?.closeController()
        // 字体扫描是**应用级单例**：卸下本页装的增量刷新回调，避免它持有已销毁的 Activity。
        AndroidFontScan.scanner(this).onFamilyScanned = { _, _ -> }
        super.onDestroy()
    }

    // ---- Font pool ----

    /**
     * 用户导入字库进 skia 共用集合（IO 内同步调用；开书前必到一次保证首排不断错）。
     *
     * 装载集 = 槽位三件套 ∪ 本章实际需求（[orilumn.reader.engine.css.FontDemand]，controller
     * 在整形前回调补给）：每族只取款式必需面（Regular/Bold × 直/斜最近邻），全量共驻
     * 百余字体即 OOM（堆上限 256M，实测直接撑爆致开书失败白屏回书架），且大字库部分
     * 解析失败时池子集逐次不同、同一家族渲染字重飘忽。去重签名命中即跳过读文件
     * （翻页高频调用零 IO）。
     * @return 集合是否发生变化。
     */
    private var lastPoolFaceSig: String? = null

    private suspend fun refreshSkiaFonts(): Boolean = syncSkiaPool(orilumn.reader.engine.css.FontDemand.EMPTY)

    /** controller 按需回调：本章需求 deficient 时追装（调用方负责整形前调用）。 */
    private suspend fun topUpSkiaFonts(demand: orilumn.reader.engine.css.FontDemand): Boolean =
        if (demand == orilumn.reader.engine.css.FontDemand.EMPTY) false else syncSkiaPool(demand)

    /**
     * F4c: 装池经共享 [FontPoolSync]（两段式，语义沿旧实现：孤儿自愈→选择→签名比对→装配；
     * 系统衬线（[SystemCjkSerif]）经 `systemSerif` 参数并入）。
     *
     * @param noteSettings 旁注字体取哪份设置：默认当前生效设置；换批注字体时传**目标**设置
     *   （壳先装池再应用，覆盖层首画即新字形）。
     */
    private suspend fun syncSkiaPool(
        extra: orilumn.reader.engine.css.FontDemand,
        noteSettings: ReaderSettings = effective,
    ): Boolean {
        val changed = withContext(Dispatchers.IO) {
            // 系统宋体补装：把设备自带的中文衬线（NotoSerifCJK.ttc 的 SC 面）以引擎保留别名装进共用池，
            // 让传统模式/书内 `serif` 的中文落到宋体而非默认黑体（见 SystemCjkSerif）。进程内只读一次。
            val (changed, sig) = orilumn.reader.engine.skia.FontPoolSync.syncPool(
                profile = profile,
                demand = extra,
                bookEntries = bookFontEntries,
                lastSig = lastPoolFaceSig,
                loadFaces = {
                    // 孤儿文件先自愈（有字节无记录：选它永远落空），再按需装载。
                    runCatching { fontRepository.reconcileOrphanFiles() }.getOrNull()
                        ?: runCatching { fontRepository.list() }.getOrNull()
                },
                fileSize = { p -> java.io.File(p).takeIf { it.isFile }?.length() },
                fontBytes = { id -> fontRepository.fontBytes(id) },
                systemSerif = SystemCjkSerif.entry(),
                // 旁注字体只作用于覆盖层（不进级联），但字形同样从共用池取：不进池就是回退字体。
                extraFamilies = orilumn.reader.data.font.noteFontPoolExtra(
                    noteSettings.noteFont,
                    noteSettings.noteFontWeight,
                ),
                logTag = TAG,
            )
            lastPoolFaceSig = sig
            // 池环境签名回填引擎：页面快照的键要比它（字体文件被删/换后旧快照不认）。
            engine?.fontPoolSignature = sig
            changed
        }
        // 池换过面 → 通知覆盖层：旁注字形与量宽度量都变了（见 `NoteFontPool`）。
        if (changed) NoteFontPool.bump()
        return changed
    }

    /**
     * P2-b: 书内字体进池（与用户字库同集合共存）。controller 在整形前回调本书各章的
     * 实际引用字节；集合变化即返回 true（调用方作废版式重排，首绘即对）。
     */
    private var bookFontEntries: List<SkiaFontPool.EmbeddedFont> = emptyList()

    private suspend fun syncBookFonts(fonts: List<orilumn.reader.engine.css.BookFont>): Boolean = withContext(Dispatchers.IO) {
        bookFontEntries = orilumn.reader.engine.skia.FontPoolSync.mergeBookFonts(bookFontEntries, fonts)
            ?: return@withContext false
        // 走统一合并装载（签名含书内部分，零变化即池不动）。
        syncSkiaPool(orilumn.reader.engine.css.FontDemand.EMPTY)
    }


    companion object {
        private const val TAG = "Orilumn.Reader"

        /** 自定义阅读主题预设的 SharedPreferences 键（与旧面板同一存储，升级不断档）。 */
        private const val KEY_THEMES = "theme_presets"

        /** 重排间隔（ms）：近实时，至多每帧一次；拖拽期间只要还有 pending 就一直重排。 */
        private const val RELAYOUT_INTERVAL_MS = 16L
    }
}

/** Absolute path of the book file passed in when launching the reader from the bookshelf. */
const val EXTRA_BOOK_PATH = "book_file_path"

/** Primary key of the book passed when launching the reader from the bookshelf (progress is stored/loaded only when >=0). */
const val EXTRA_BOOK_ID = "book_id"
