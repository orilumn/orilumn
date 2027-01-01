@file:OptIn(ExperimentalComposeUiApi::class, ExperimentalTextApi::class)

package orilumn.reader.desktop

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.data.settings.readCffStemDarkeningSetting
import orilumn.reader.data.settings.ReaderSettingsStore
import orilumn.reader.data.settings.BookSettingsStore
import orilumn.reader.data.settings.DefaultSettingsStore
import orilumn.reader.data.settings.PerBookSettings
import orilumn.reader.ui.App
import orilumn.reader.ui.reader.ThemePreset
import orilumn.reader.ui.shelf.ShelfBook
import orilumn.reader.ui.shelf.decodeTagFilter
import orilumn.reader.ui.shelf.encodeTagFilter
import orilumn.reader.ui.shelf.ShelfScreenClass
import orilumn.reader.ui.shelf.ShelfSort
import orilumn.reader.ui.shelf.ShelfView
import orilumn.reader.ui.theme.ColorThemeMode
import orilumn.reader.ui.theme.OrilumnAppTheme
import orilumn.reader.ui.theme.appPalette
import androidx.compose.foundation.background
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import io.github.vinceglb.filekit.PlatformFile
import java.awt.Dimension
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import javax.swing.Timer
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowDecoration
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val PREF_SORT = "shelf_sort_name"
private const val PREF_VIEW = "shelf_view"
private const val PREF_SHELF_TAG_FILTER = "shelf_tag_filter"
private const val PREF_WIN_W = "window_width_dp"
private const val PREF_WIN_H = "window_height_dp"
private const val PREF_WIN_X = "window_x_dp"
private const val PREF_WIN_Y = "window_y_dp"

/** 窗口放置态存档：只分「最大化 / 浮动」两档（全屏是一次性阅读动作，不跨启动恢复）。 */
private const val PREF_WIN_PLACEMENT = "window_placement"
private const val PLACEMENT_MAXIMIZED = "maximized"
private const val PLACEMENT_FLOATING = "floating"

/**
 * 设置提交序号（平台层·桌面壳）：`Mutex` 只保证互斥，不保证「先提交的先拿锁」——
 * 两个协程被不同 IO 线程取走后可能反序到达锁，后落盘的旧快照会把新改动顶掉。
 * 序号在提交时（UI 线程）分配，锁内比较；晚到的旧快照直接丢弃。
 */
private class SettingsPersistOrder {
    private var lastSubmitted = 0L
    private var lastApplied = 0L

    /** 提交时分配（仅 UI 线程调用）。 */
    fun next(): Long = ++lastSubmitted

    /** 锁内判定：该序号是否仍然是最新提交。 */
    fun shouldApply(seq: Long): Boolean = seq > lastApplied

    /** 锁内登记已落盘。 */
    fun markApplied(seq: Long) {
        lastApplied = seq
    }
}

/**
 * 最小窗口**内容**尺寸（dp）。同时用作：`minimumSize` 下限 + 读存档时的钳制下限。
 *
 * 下限的由来不是拍脑袋，是版心：页边距默认上 100 / 下 60 / 左右各 50dp，正文 18dp，
 * 故内容高 −160dp、内容宽 −100dp 就是版心。240×300 ⇒ 版心 140×140dp（约每行 7 字、4 行），
 * 再小就一行字都放不下（版心高 ≤ 0 时分页直接空页）。
 */
private const val MinContentW = 240
private const val MinContentH = 300

/**
 * 所有屏幕的包围盒（窗口系统坐标，单位与 AWT 组件一致；取不到屏幕信息时返回空表）。
 *
 * **不要再乘缩放系数**：`WindowState` 的「dp」数值与 AWT 窗口坐标是同一套（窗口点），
 * 而 AWT 的 `GraphicsConfiguration.bounds` 也是同一套坐标。`LocalDensity`（Retina 上 = 2）
 * 只用于内容渲染，拿 `roundToPx()` 去算窗口尺寸 / `minimumSize` 会翻倍。
 */
private fun screenBounds(): List<Rectangle> = runCatching {
    GraphicsEnvironment.getLocalGraphicsEnvironment()
        .screenDevices.map { it.defaultConfiguration.bounds }
}.getOrDefault(emptyList())

/**
 * 存档的窗口矩形是否还落在任一屏幕里（至少露出 80×40 一块，约等于一小截标题栏）。
 *
 * 判据是**整窗矩形与屏幕求交**，不是只看左上角：只看角点会放过「角在屏内、整窗在屏外」的存档。
 * 显示器增减 / 换分辨率后越界的存档回默认位（居中），不把窗口还原到看不见的地方。
 */
private fun visibleOnAnyScreen(x: Int, y: Int, w: Int, h: Int): Boolean = runCatching {
    val screens = screenBounds()
    if (screens.isEmpty()) return@runCatching true
    val rect = Rectangle(x, y, w.coerceAtLeast(1), h.coerceAtLeast(1))
    screens.any { screen ->
        val hit = screen.intersection(rect)
        hit.width >= 80 && hit.height >= 40
    }
}.getOrDefault(true)

/**
 * 可恢复窗口尺寸的上限：当前所有屏幕拼成的虚拟桌面。
 *
 * 旧口径写死 2560×1600，在 4K / 5K 屏上会把窗口越开越小（每次启动都缩一截、版心变了再整章重排）。
 * 取「当前」屏幕是安全的：换了小屏后超大存档仍会被钳到新屏范围内。
 */
private fun maxWindowSize(): Pair<Int, Int> = runCatching {
    val screens = screenBounds()
    if (screens.isEmpty()) return@runCatching 8192 to 8192
    val union = screens.reduce { a, b -> a.union(b) }
    union.width to union.height
}.getOrDefault(8192 to 8192)

/**
 * 上次运行的窗口几何与放置态（平台层·桌面壳）。
 *
 * 尺寸/位置存的就是**窗口点**：`WindowState` 的 dp 数值被 CMP 直接当窗口坐标
 * `setSize` / `setLocation`（不乘屏幕缩放），所以原样读写即可逐像素复原。这一点很要紧 ——
 * 分页缓存键带版心宽高（像素），窗口差 1 像素就是另一套键，命中不了磁盘表就得整章重排。
 */
internal data class RestoredWindowGeometry(
    val widthPx: Int,
    val heightPx: Int,
    val position: WindowPosition,
    val placement: WindowPlacement,
)

/** 读回上次的窗口几何与放置态（越界 / 脏值一律回默认）。 */
internal fun restoreWindowGeometry(store: DesktopShelfStore): RestoredWindowGeometry {
    val (screenMaxW, screenMaxH) = maxWindowSize()
    // 默认/钳制下限同「最小窗口」口径（下方 `minimumSize` 一处定，两处引用同一常量）：
    // 550×400 是桌面阅读的舒服尺寸（小屏/高分屏上不至于占满），240×300 是能读的版心下限
    // （版心 = 内容尺寸 − 上100/下60/左右50dp 的页边距；再小就一行字都放不下）。
    fun savedPx(key: String, default: Int, min: Int, max: Int): Int =
        (store.loadPref(key, default.toString()).toIntOrNull() ?: default)
            .coerceIn(min, max.coerceAtLeast(min))
    val width = savedPx(PREF_WIN_W, 550, MinContentW, screenMaxW)
    val height = savedPx(PREF_WIN_H, 400, MinContentH, screenMaxH)
    val x = store.loadPref(PREF_WIN_X, "").toIntOrNull()
    val y = store.loadPref(PREF_WIN_Y, "").toIntOrNull()
    val position = if (x != null && y != null && visibleOnAnyScreen(x, y, width, height)) {
        WindowPosition.Absolute(x.dp, y.dp)
    } else {
        WindowPosition.PlatformDefault
    }
    val placement =
        if (store.loadPref(PREF_WIN_PLACEMENT, "") == PLACEMENT_MAXIMIZED) {
            WindowPlacement.Maximized
        } else {
            WindowPlacement.Floating
        }
    return RestoredWindowGeometry(width, height, position, placement)
}

/**
 * 把窗口几何与放置态落盘（平台层·桌面壳）。
 *
 * - 全屏期间什么都不记：那时尺寸是整屏，不是读者调出来的窗口；
 * - 最大化期间**只记「最大化」这一档**，不记尺寸/位置（那是工作区，会把浮动几何冲掉）；
 * - 浮动时记精确像素：下次启动的版心与上次逐像素一致，才能命中磁盘分页表，不整章重排。
 */
internal fun persistWindowGeometry(
    store: DesktopShelfStore,
    fullscreen: Boolean,
    placement: WindowPlacement,
    size: DpSize,
    position: WindowPosition,
) {
    if (fullscreen || placement == WindowPlacement.Fullscreen) return
    if (placement == WindowPlacement.Floating) {
        store.savePref(PREF_WIN_W, size.width.value.toInt().toString())
        store.savePref(PREF_WIN_H, size.height.value.toInt().toString())
        (position as? WindowPosition.Absolute)?.let {
            store.savePref(PREF_WIN_X, it.x.value.toInt().toString())
            store.savePref(PREF_WIN_Y, it.y.value.toInt().toString())
        }
    }
    store.savePref(
        PREF_WIN_PLACEMENT,
        if (placement == WindowPlacement.Maximized) PLACEMENT_MAXIMIZED else PLACEMENT_FLOATING,
    )
}

/**
 * 落盘前的防污染判定（平台层·桌面壳）。
 *
 * 正常情况下恢复尺寸亲眼落到了窗口上（入参 `restoreVerified` 为 true），量到什么记什么。
 * 走到 2 秒兜底时它是 false：此时量到的尺寸若正好是钳制下限、而存档里还有更大的尺寸，
 * 多半是「恢复还没生效，窗口还停在最小尺寸」而不是读者真把窗口拖到了下限。
 * 这一笔一旦落盘就是永久的——下限同时是默认值与读取下限，下次启动分不清是脏值还是
 * 读者要的小窗，只能一直小下去。故宁可不记，保住读者上次的窗口大小。
 */
internal fun mayPersistGeometry(
    size: DpSize,
    stored: RestoredWindowGeometry,
    restoreVerified: Boolean,
): Boolean {
    if (restoreVerified) return true
    val atFloor = size.width.value <= MinContentW && size.height.value <= MinContentH
    val storedLarger = stored.widthPx > MinContentW || stored.heightPx > MinContentH
    return !(atFloor && storedLarger)
}

/** 启动宽限期内重发存档尺寸的次数上限：到顶仍对不上说明 WM 在钳尺寸，放弃。 */
internal const val MAX_REASSERT = 3

/** 尺寸在存档上停多久才算「恢复证实」（WM 装饰协商实测发生在映射后几十毫秒内）。 */
private const val SETTLE_MS = 400

/**
 * 是否重发存档尺寸（平台层·桌面壳）。
 *
 * 由来：CMP 应用初始 WindowState 时窗口可能尚未 displayable，走 `setPreferredSize + pack()
 * + setSize` 一路（CMP `setSizeImpl` 的 `!isDisplayable` 分支）；映射时 WM 的装饰协商改变
 * insets，而 pack 过的窗口在 insets 变化时**保客户区**，外框尺寸被 inset 差值顶掉。实测
 * （KDE XWayland、Xft.dpi=144）：insets 从 (top25,left5,right5,bottom5) 变到
 * (top54,left0,right0,bottom0)，990×1428 被顶成 980×1452（宽 −10、高 +24）。落盘又记实际
 * 尺寸 ⇒ 每次启动漂一截、窗口越开越窄越长，runaway 循环；批注落位按页行现算，版面每次启动
 * 都不同，无从对比。这里把存档尺寸重发钉回（稳定后重发实测钉得住；不 pack 的裸 setSize
 * 不漂，漂的根源就是 pack 这条路）。
 *
 * 三道闸防止误伤：
 * - 窗口已映射（[visible]）才动：setup 期那次同步调用与映射前的中间态不碰——那时的「对上」
 *   不算数，映射后还有一场 inset 协商；
 * - 至多 [MAX_REASSERT] 次：WM 钳尺寸（存档超屏）时重发无效，放弃后照旧走 2 秒兜底落实际值；
 * - 最大化 / 全屏不碰：那种尺寸归 WM 管，本来也不落盘。
 *
 * 调用方只在「恢复尚未证实」期间问这个函数：证实（尺寸稳定落在存档上）之后，窗口当前尺寸
 * 就是读者自己调的，再重发等于跟读者抢窗口。
 */
internal fun shouldReassertRestoredSize(
    actualW: Int,
    actualH: Int,
    restored: RestoredWindowGeometry,
    visible: Boolean,
    reasserts: Int,
    fullscreen: Boolean,
): Boolean {
    if (actualW == restored.widthPx && actualH == restored.heightPx) return false
    if (!visible) return false
    if (reasserts >= MAX_REASSERT) return false
    if (fullscreen) return false
    if (restored.placement != WindowPlacement.Floating) return false
    return true
}

/**
 * 「启动时继续阅读」要打开的那一本（平台层·桌面壳）：读过、且文件还在的书里，
 * 取最近一次打开的那本；一本都没有（全没读过 / 文件都被删了）返回 null，调用方留在书架。
 *
 * 判据只看**书架记录**，不另存「上次那本」：删书即从书架消失，不会留下指不到任何书的存档。
 *
 * @param fileExists 书文件是否还在（默认查真实文件系统；测试注入以便构造场景）
 */
internal fun lastReadBook(
    books: List<ShelfBook>,
    fileExists: (String) -> Boolean = { File(it).isFile },
): ShelfBook? = books
    .filter { it.readTime != null && fileExists(it.filePath) }
    .maxByOrNull { it.readTime ?: 0L }

/**
 * S32 桌面最小壳：JVM `main` 起窗口挂 shared-ui。
 *
 * 薄壳契约（与 S31 Android 壳同口径）：
 * - 只做真系统级：数据根初始化、窗口管理、导航状态；
 * - 书架（列表/导入/mpfilepicker/Snackbar）走 [App]；
 * - 阅读（画布/手势/进度/遮罩）走 [ReaderView] + [DesktopReaderHost]（首个真实 Skia 管线）；
 * - 启动参数给路径即开书（与书架比对后打开/覆盖导入，见 [DesktopShelfHost.openFromPath]）；
 * - 设置（全局 `reader.json` + 自定义主题预设持久化）走 [ReaderView] 内的设置面板。
 */
fun main(args: Array<String>) {
    val headlessNetwork = args.any { it == "--network-service" || it == "--headless-network-service" }
    if (headlessNetwork) {
        DesktopPaths.ensure()
        DesktopNetworkService.runHeadless()
        return
    }
    DesktopPaths.ensure()
    // 平台层·桌面壳（仅 Linux）：必须在任何 Skia / FontMgr 初始化之前读取设置并设置，详见 [LinuxFontRendering]。
    // 默认开启；开关只影响启动时 FreeType 配置，运行期切换需重启生效。
    LinuxFontRendering.enableCffStemDarkening(
        readCffStemDarkeningSetting(DesktopPaths.settingsDir.absolutePath),
    )
    // 启动参数开书（平台层·桌面壳）：取出所有真实存在的文件参数
    //（Gradle `run --args="<epub路径>"`、文件管理器双击 / 「打开方式」给参同口径）；没给就进书架。
    val initialOpenPaths = startupOpenPaths(args)
    // 文件打开请求总线：启动参数、macOS 的 open-file 事件、以及转发到本实例的其他启动请求
    // 都从这里进来，由桌面根统一按书库流程打开。
    val openRequests = Channel<List<String>>(Channel.UNLIMITED)
    val singleInstance = DesktopSingleInstance(File(DesktopPaths.root, "instance.lock"))
    if (!singleInstance.tryAcquire { paths -> openRequests.trySend(paths).isSuccess }) {
        // 已有实例在跑：把本次要打开的文件转过去，当前进程直接退出。
        if (singleInstance.forward(initialOpenPaths)) {
            orilumn.reader.io.Logger.i(
                "Orilumn.Desktop",
                "forwarded open request to running instance files=${initialOpenPaths.size}",
            )
            return
        }
        // 主实例没响应（可能正在退出 / 尚未就绪）：再抢一次锁；仍抢不到就按无单实例兜底启动，
        // 宁可短暂多一个窗口，也不能把用户双击的书丢掉。
        if (!singleInstance.tryAcquire { paths -> openRequests.trySend(paths).isSuccess }) {
            orilumn.reader.io.Logger.w(
                "Orilumn.Desktop",
                "single-instance unavailable; running standalone",
            )
        }
    }
    Runtime.getRuntime().addShutdownHook(
        Thread({ singleInstance.close() }, "orilumn-single-instance-close"),
    )
    // macOS 双击 / 拖到 Dock 图标时系统发 open-file 事件（不走命令行参数）；
    // Windows/Linux 不走这个事件，路径由启动参数或单实例转发进来。
    installDesktopOpenHandler(openRequests)
    // 系统界面字体（平台层·桌面壳，仅 Linux）：跟随桌面环境的字体设置，取法与兜底见 [SystemUiFont]。
    // 启动解析一次；null → 沿用 Compose 默认字体（mac / Windows 恒 null，本就用真系统字体）。
    val uiFontName = SystemUiFont.resolve()
    val uiFontFamily = uiFontName?.let { FontFamily(it) }
    application {
        // 运行时口径先落一行日志：读者报渲染 / 字体差异时，先看清跑的是什么 JDK 发行版
        // （不同发行版带的字体与渲染补丁不同）。
        orilumn.reader.io.Logger.i(
            "Orilumn.Desktop",
            "jvm vendor=${System.getProperty("java.vendor")} version=${System.getProperty("java.runtime.version")}",
        )
        // 界面字体解析结果落一行：读者反馈字体差异时，先看清系统设置读到了什么（default = 沿用 Compose 默认）。
        orilumn.reader.io.Logger.i("Orilumn.Desktop", "system ui font=${uiFontName ?: "default"}")
        // 三端同一 JVM 壳：窗口尺寸 + 位置 + 放置态（浮动/最大化）经 prefs 持久化，
        // 下次启动原地恢复（Win/macOS/Linux 同口径；显示器变更致越界时回居中，不开到屏外）。
        //
        // 为什么连放置态也要记：最大化用户占多数。只记浮动几何的话，每次启动都得先按浮动尺寸
        // 排一遍、再拉满重排一遍 —— 记住最大化，启动即按工作区尺寸一次排好、命中磁盘表。
        val store = remember { DesktopShelfStore(DesktopPaths.root) }
        // 界面配色主题（全局设置，与阅读主题分开）：桌面端 "跟随系统" 由 CMP foundation 的
        // LocalSystemTheme 探测操作系统外观，不需要在这里写平台分支。
        val globalSettingsStore = remember { ReaderSettingsStore(DesktopPaths.settingsDir.absolutePath) }
        var colorTheme by remember { mutableStateOf(ColorThemeMode.fromName(globalSettingsStore.load().colorTheme)) }
        // 窗口装饰一律用系统默认的（标题栏、圆角、阴影、缩放热区、光标、贴边全归窗口管理器 /
        // AppKit）。自绘窗口壳（无边框 + 自绘标题栏 + 透明圆角投影）已撤：那条路要把缩放热区、
        // 缩放光标、拖动、全屏、透明底子一样样自己补，每一样都要跟平台惯例对齐，代价远大于收益。
        // prefs 存的就是窗口尺寸与左上角。
        val restoredGeometry = remember { restoreWindowGeometry(store) }
        // 启动摘要（平台层·桌面壳）：读者反馈「窗口大小没记住」时，先看这一行读回的是什么。
        orilumn.reader.io.Logger.d(
            "Orilumn.WIN",
            "restore w=${restoredGeometry.widthPx} h=${restoredGeometry.heightPx}" +
                " pos=${restoredGeometry.position} placement=${restoredGeometry.placement}",
        )
        val windowState = rememberWindowState(
            placement = restoredGeometry.placement,
            width = restoredGeometry.widthPx.dp,
            height = restoredGeometry.heightPx.dp,
            position = restoredGeometry.position,
        )
        // 窗口级状态 + 全屏命令（平台层·桌面壳）：快捷键挂在 Window 参数上、拿不到窗口对象，
        // 故用这个 holder 把内容里的窗口挂上来（见 DesktopWindowChrome 的 KDoc）。
        val chrome = remember { DesktopWindowChrome() }
        // Linux 桌面 UI 密度（平台层·桌面壳）：XWayland 上 AWT 的 defaultTransform 恒为单位矩阵，
        // LocalDensity 永远 1，桌面缩放倍率只改窗口像素、不改字形（详见 [DesktopUiDensity]）。
        // 启动读一次环境密度注入内容（见下方 Box 外的 CompositionLocalProvider）；窗口尺寸与
        // 几何记忆留在注入之外——WindowState 的 dp 与 AWT 窗口坐标同口径，不乘 density。
        // 倍率改了重开应用才生效。macOS / Windows 沿用 ambient（AWT 已报正确 transform）。
        val ambientDensity = LocalDensity.current.density
        val uiDensity = remember {
            val resolved = DesktopUiDensity.resolve(
                ambient = ambientDensity,
                xrdbText = DesktopUiDensity.xrdbQuery(),
                linux = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true),
            )
            orilumn.reader.io.Logger.i(
                "Orilumn.Desktop",
                "ui density=$resolved (ambient=$ambientDensity)",
            )
            resolved
        }
        // 恢复是否允许落盘（平台层·桌面壳）。
        // 窗口刚创建时还没拿到存档尺寸（CMP 要等内容首帧之后才按 WindowState 设窗口），
        // 防抖若抢在这之前跑一次，就会把当时的尺寸当成读者调的窗口大小存回去 ——
        // 下次启动还是那个尺寸，再也回不到读者原来的窗口。
        // 故：浮动窗口要先看到真实尺寸等于存档尺寸才允许落盘；最大化 / 全屏本身不记尺寸，
        // 直接放行。另设 2 秒兜底，防止系统把存档尺寸钳掉（换小屏）后一直不落盘。
        val persistAllowed = remember {
            mutableStateOf(restoredGeometry.placement != WindowPlacement.Floating)
        }
        // 存档尺寸是否**亲眼看到**落到了窗口上。2 秒兜底放行时它仍是 false —— 这时落盘要
        // 另做防污染判定，否则「恢复没生效 + 量到最小尺寸」会把存档永久写死（见 [mayPersistGeometry]）。
        val restoreVerified = remember {
            mutableStateOf(restoredGeometry.placement != WindowPlacement.Floating)
        }
        LaunchedEffect(Unit) {
            delay(2000)
            if (!persistAllowed.value) {
                orilumn.reader.io.Logger.w(
                    "Orilumn.WIN",
                    "restore fallback：2s 到窗口仍不是存档尺寸（多半被窗口管理器钳制），放行落盘",
                )
            }
            persistAllowed.value = true
        }
        // 移动/调整/最大/还原后 500ms 落盘（IO 线程，不挡 UI；下次启动即原地恢复）。
        // 全屏期间不落盘：那时 windowState.size 已是整屏尺寸，落盘会把用户原来的窗口大小冲掉。
        LaunchedEffect(windowState, chrome) {
            snapshotFlow {
                listOf<Any>(chrome.fullscreen, windowState.placement, windowState.size, windowState.position)
            }
                .debounce(500)
                .collect {
                    // 恢复还没落到真实窗口上时先不记：见上方 [persistAllowed]。
                    if (!persistAllowed.value) return@collect
                    // 状态在 UI 线程上取快照，再交给 IO 落盘（不要在 IO 线程读 Compose 状态）。
                    val fullscreen = chrome.fullscreen
                    val placement = windowState.placement
                    val size = windowState.size
                    val pos = windowState.position
                    // 兜底放行时再拦一道：不拿「最小尺寸」覆盖更大的存档（见 [mayPersistGeometry]）。
                    if (!mayPersistGeometry(size, restoredGeometry, restoreVerified.value)) {
                        return@collect
                    }
                    withContext(Dispatchers.IO) {
                        persistWindowGeometry(store, fullscreen, placement, size, pos)
                    }
                }
        }
        // icon.png 走 JVM classpath（src/main/resources）：旧 painterResource(String)
        // 在 CMP 1.7 虽 deprecated 但仍是 classpath 加载的可用口径，故显式 Suppress。
        @Suppress("DEPRECATION")
        val appIcon = painterResource("icon.png")
        Window(
            onCloseRequest = {
                // 关窗前同步落盘一次：刚拖过窗口、还没等满 500ms 防抖就关掉，几何也不丢。
                // 走与防抖同一套判据：恢复没落定时不拿最小尺寸覆盖存档。
                if (mayPersistGeometry(windowState.size, restoredGeometry, restoreVerified.value)) {
                    persistWindowGeometry(
                        store,
                        chrome.fullscreen,
                        windowState.placement,
                        windowState.size,
                        windowState.position,
                    )
                }
                exitApplication()
            },
            state = windowState,
            title = "Orilumn",
            icon = appIcon,
            // 窗口装饰走系统默认：标题栏、圆角、阴影、缩放热区（含缩放光标）、贴边吸附、全屏
            // 都由窗口管理器 / AppKit 给。曾经为了「阅读模式下隐藏标题栏、跟阅读顶栏一起滑出」
            // 自绘过一整套无边框壳，代价是缩放热区、缩放光标、拖动、透明底子都得自己补
            // （见 git 历史与 docs：那条路走不通，已整体退役）。
            decoration = WindowDecoration.SystemDefault,
            // 平台惯例全屏快捷键：F11 三平台通吃，macOS 另加 ⌃⌘F（见 WindowChrome.isFullscreenShortcut）。
            onPreviewKeyEvent = { event ->
                if (isFullscreenShortcut(event)) {
                    chrome.toggleFullscreen()
                    true
                } else {
                    false
                }
            },
        ) {
            SideEffect { chrome.attach(window, windowState) }
            val awtWin = window as? java.awt.Window
            // 最小窗口尺寸兜底：防止拖到比版心下限还小导致 contentH ≤ 0。
            // 取值见 [MinContentW]/[MinContentH]（与上方读存档的钳制下限同源）。
            //
            // **等窗口打开之后再设**，不要在这一帧就设：JDK 的 `Window.setMinimumSize` 在当前
            // 尺寸小于下限时会顺手 `setSize` 把窗口撑到下限。窗口刚创建时是 0×0，若首帧就设下限，
            // 等于先把窗口设成 240×300，CMP 随后再按存档设一遍 —— 同一次启动设两遍尺寸。
            // 第二遍若被 AWT 的尺寸读回事件抢掉（CMP 会把 `componentResized` 原样写回 WindowState，
            // 连它的「已应用尺寸」一起改），窗口就永久停在下限；而下限同时是默认值与读取下限，
            // 存档被写成 240×300 之后分不清是脏值还是读者真要的小窗，再也回不来。
            // 窗口打开时 CMP 已把存档尺寸设好，这时加下限只是加约束，不会再改尺寸。
            DisposableEffect(awtWin) {
                val w = awtWin ?: return@DisposableEffect onDispose {}
                fun applyMinimumSize() {
                    // 不乘 density：`WindowState` 的 dp 数值与 AWT 窗口坐标是同一套（dp 即窗口点），
                    // 屏幕缩放系数只影响内容渲染（Retina 上 LocalDensity = 2）。乘了 roundToPx 会让
                    // 最小窗口在 Retina 上翻倍成 480×600，读者拖小到下限后这个值又被当成「上次的尺寸」
                    // 存回去 —— 此后每次启动都是那个翻倍的小窗口。
                    if (w.minimumSize.width != MinContentW || w.minimumSize.height != MinContentH) {
                        w.minimumSize = Dimension(MinContentW, MinContentH)
                    }
                }
                if (w.isShowing) applyMinimumSize()
                val listener = object : WindowAdapter() {
                    override fun windowOpened(e: WindowEvent) {
                        // 启动摘要：窗口第一次露出来时多大。读者反馈「窗口变小了」时，
                        // 这一行直接说明「露脸那一刻就已经是存档尺寸」还是「先小后大」。
                        orilumn.reader.io.Logger.d(
                            "Orilumn.WIN",
                            "opened ${w.width}x${w.height}" +
                                "（存档 ${restoredGeometry.widthPx}x${restoredGeometry.heightPx}）",
                        )
                        applyMinimumSize()
                    }
                }
                w.addWindowListener(listener)
                onDispose { w.removeWindowListener(listener) }
            }
            // 恢复是否已落到真实窗口上：窗口真实尺寸**稳定**落在存档上一段时间才允许落盘
            //（见 [persistAllowed]）。用窗口监听而不是 `windowState.size` 做 key —— 尺寸对上时
            // 状态值可能本来就是这个数，不产生重组，靠 key 变化会漏判。
            DisposableEffect(awtWin) {
                val w = awtWin ?: return@DisposableEffect onDispose {}
                var reasserts = 0
                var settle: Timer? = null
                fun atArchive() =
                    w.width == restoredGeometry.widthPx && w.height == restoredGeometry.heightPx
                fun verifyRestored() {
                    if (atArchive()) {
                        // 映射前的「对上」不算数：那只是 CMP 把存档值写进了还没实现的窗口，
                        // 映射后还有一场 WM inset 协商可能把外框顶偏（见 [shouldReassertRestoredSize]）。
                        // 尺寸在存档上停稳 [SETTLE_MS] 才算恢复证实。
                        if (!w.isVisible || settle != null) return
                        settle = Timer(SETTLE_MS) {
                            settle = null
                            if (atArchive() && w.isVisible) {
                                restoreVerified.value = true
                                persistAllowed.value = true
                            }
                        }.apply { start() }
                        return
                    }
                    settle?.stop()
                    settle = null
                    // 还没证实、尺寸又被顶偏：重发存档尺寸钉回去（次数封顶，见 [shouldReassertRestoredSize]）。
                    if (!restoreVerified.value &&
                        shouldReassertRestoredSize(
                            w.width, w.height, restoredGeometry,
                            visible = w.isVisible,
                            reasserts = reasserts,
                            fullscreen = chrome.fullscreen,
                        )
                    ) {
                        reasserts++
                        orilumn.reader.io.Logger.d(
                            "Orilumn.WIN",
                            "re-assert ${w.width}x${w.height} -> " +
                                "${restoredGeometry.widthPx}x${restoredGeometry.heightPx}",
                        )
                        w.setSize(restoredGeometry.widthPx, restoredGeometry.heightPx)
                    }
                }
                val listener = object : ComponentAdapter() {
                    override fun componentResized(e: ComponentEvent?) = verifyRestored()
                }
                w.addComponentListener(listener)
                verifyRestored()
                onDispose {
                    settle?.stop()
                    w.removeComponentListener(listener)
                }
            }
            OrilumnAppTheme(colorTheme, uiFontFamily) {
                // 新露出来的那条区域交给 X11 立刻填成窗口底色（而不是默认的黑）：窗口被拉大
                // 的那一瞬间，这一条还没被任何一帧画到，读者看到的就是「先拉出一条黑线」。
                // 给窗口和它的绘制面都设上同一个不透明底色，X11 在 expose 时按它填充 —— 于是
                // 就算这一帧还没画完，露出来的也是与当前主题一致的底色，不是黑色。
                val pageBg = appPalette().barBg
                SideEffect {
                    val w = awtWin ?: return@SideEffect
                    val fill = java.awt.Color(pageBg.toArgb(), true)
                    if (w.background != fill) w.background = fill
                    for (c in w.components) {
                        if (c.background != fill) c.background = fill
                    }
                }
                // 密度注入点（平台层·桌面壳）：整窗 UI（书架 / 阅读 / 面板）的 dp→px 一律走
                // 环境密度；窗口几何、AWT 尺寸逻辑都在注入之外，不受影响。
                CompositionLocalProvider(LocalDensity provides Density(uiDensity)) {
                    Box(modifier = Modifier.fillMaxSize().background(pageBg)) {
                        DesktopRoot(
                            store = store,
                            startupPaths = initialOpenPaths,
                            openRequests = openRequests,
                            settingsStore = globalSettingsStore,
                            colorTheme = colorTheme,
                            onColorThemeChange = { colorTheme = it },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DesktopRoot(
    store: DesktopShelfStore,
    startupPaths: List<String>,
    openRequests: ReceiveChannel<List<String>>,
    settingsStore: ReaderSettingsStore,
    colorTheme: ColorThemeMode,
    onColorThemeChange: (ColorThemeMode) -> Unit,
) {
    // 双层设置（与平板同规则，共享实现）：全局 + 每书 overlay。
    val settingsPersist = remember {
        PerBookSettings(
            settingsStore,
            BookSettingsStore(DesktopPaths.settingsDir.absolutePath),
            DefaultSettingsStore(DesktopPaths.settingsDir.absolutePath),
        )
    }
    // 设置写入串行锁（与平板同口径）：并发写会互相覆盖，后落盘的旧快照把新改动顶掉。
    val settingsPersistMutex = remember { Mutex() }
    // 提交序号：Mutex 只保证互斥，不保证「先提交的先拿锁」；晚到的旧快照必须在锁内丢弃。
    val settingsPersistOrder = remember { SettingsPersistOrder() }
    val scope = rememberCoroutineScope()
    // 书架宿主单实例：启动开书（下方 LaunchedEffect）与书架界面走同一个（导入进度一致）。
    val shelfHost = remember(store) { DesktopShelfHost(store) }
    val fileManagerHost = remember(store, shelfHost) { DesktopFileManagerHost(store, shelfHost) }
    val shelfDragHost = remember(fileManagerHost) { DesktopShelfDragHost(fileManagerHost) }
    val networkServiceHost = remember(store, shelfHost) { DesktopNetworkServiceHost(store, shelfHost) }
    // 外部文件拖入：从系统拖拽事件收集真实文件，再交给共享书架走同一导入流程。
    val droppedFiles = remember { mutableStateOf<List<PlatformFile>>(emptyList()) }
    val dropActive = remember { mutableStateOf(false) }
    val shelfDropTarget = remember {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { dropActive.value = true }
            override fun onExited(event: DragAndDropEvent) { dropActive.value = false }
            override fun onEnded(event: DragAndDropEvent) { dropActive.value = false }
            override fun onDrop(event: DragAndDropEvent): Boolean {
                dropActive.value = false
                val files = runCatching { event.awtTransferable.readDroppedFiles() }.getOrDefault(emptyList())
                if (files.isEmpty()) return false
                droppedFiles.value = files.map { PlatformFile(it) }
                return true
            }
        }
    }
    DisposableEffect(networkServiceHost) {
        onDispose { networkServiceHost.close() }
    }

    var settings by remember {
        mutableStateOf(
            settingsStore.load().also {
                orilumn.reader.engine.skia.SkiaRenderConfig.setTextCoverageLut(it.textCoverageLut)
                orilumn.reader.engine.skia.SkiaRenderConfig.setSongtiHorizontalEmbolden(it.songtiHorizontalEmbolden)
                orilumn.reader.engine.skia.SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(it.songtiHorizontalEmboldenStrength)
            },
        )
    }
    var customs by remember { mutableStateOf(emptyList<ThemePreset>()) }
    var openBook by remember { mutableStateOf<ShelfBook?>(null) }
    // DB 打开是挂起调用：首帧组合先于 LaunchedEffect 执行，直接挂 App 会让
    // ShelfScreen 首帧即调 books() 撞上 requireDb()（DesktopShelfStore 未 load）。
    // 以 ready 门控首帧，未就绪只画加载占位。
    var ready by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        store.load()
        // 存量书缩略图后台补齐：自动续读/启动参数开书都会跳过书架，不能只靠书架触发。
        runCatching { shelfHost.ensureCoverThumbnails(store.allBooks()) }
        // 启动一次性系统字体检测（方案 §2.2）：只比族名指纹，变才进共享池 45 档扫；
        // 面板打开时同键提档到 5（见 ReaderView 的可见性驱动）。开书路径零字体任务。
        runCatching { DesktopFontScan.scanner(store.fontLibrary()).detectOnStart() }
        customs = store.loadThemes()
        // 启动参数开书（平台层·桌面壳）：放在就绪前，导入期间维持加载占位，就绪即直达
        // 阅读面（不闪书架）；失败留书架，日志留痕。启动瞬间到达的 open-file 事件可能已排队，
        // 一并取出，避免它被「继续阅读」顶掉或晚一帧才生效。
        suspend fun openFirstBook(paths: List<String>): ShelfBook? {
            for (raw in paths) {
                val path = normalizeOpenPath(raw) ?: continue
                val entry = runCatching { shelfHost.openFromPath(path) }.getOrNull()
                if (entry != null) return entry
                orilumn.reader.io.Logger.w("Orilumn.Shelf", "open FAIL $path")
            }
            return null
        }
        val pendingPaths = ArrayList<String>()
        pendingPaths += startupPaths
        while (true) {
            val request = openRequests.tryReceive().getOrNull() ?: break
            pendingPaths += request
        }
        val fromArgs = openFirstBook(pendingPaths)
        // 「启动时继续阅读」（平台层·桌面壳）：与平板同口径——开关打开且书库里有读过记录，
        // 启动即直达上次读的那本（定位/续读位由阅读面自己按存档恢复），不先闪一下书架。
        // 启动参数 / 打开请求给了书就以它为准（双击文件打开不该被上次那本顶掉）；
        // 没有读过记录、或开关关着，照旧停在书架。文件被删掉的那本不算（读不了，别开进去）。
        val lastRead = if (fromArgs == null && pendingPaths.isEmpty() && settings.autoContinue) {
            runCatching { lastReadBook(store.allBooks()) }.getOrNull()
        } else {
            null
        }
        openBook = fromArgs ?: lastRead
        if (lastRead != null) {
            orilumn.reader.io.Logger.i(
                "Orilumn.Shelf",
                "auto-continue last book id=${lastRead.id} title=${lastRead.title}",
            )
        }
        ready = true
        // 运行期间持续接收文件打开请求（macOS open-file 事件 / 另一进程转发的双击打开）。
        launch {
            for (paths in openRequests) {
                if (paths.isEmpty()) continue
                val entry = openFirstBook(paths) ?: continue
                orilumn.reader.io.Logger.i(
                    "Orilumn.Shelf",
                    "open request book id=${entry.id} title=${entry.title}",
                )
                openBook = entry
            }
        }
    }

    if (!ready) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("正在加载书库…", style = MaterialTheme.typography.bodyLarge)
        }
        return
    }

    fun persistSettings(next: ReaderSettings) {
        // 渲染配置先于状态提交：重组立即读到新代次，页栅格/覆盖层随之重画（不重排版）。
        orilumn.reader.engine.skia.SkiaRenderConfig.setTextCoverageLut(next.textCoverageLut)
        orilumn.reader.engine.skia.SkiaRenderConfig.setSongtiHorizontalEmbolden(next.songtiHorizontalEmbolden)
        orilumn.reader.engine.skia.SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(next.songtiHorizontalEmboldenStrength)
        settings = next
        val seq = settingsPersistOrder.next()
        val bookId = openBook?.id
        scope.launch(Dispatchers.IO) {
            settingsPersistMutex.withLock {
                if (!settingsPersistOrder.shouldApply(seq)) return@withLock
                settingsPersist.persist(bookId, next)
                settingsPersistOrder.markApplied(seq)
            }
        }
    }

    /**
     * 当前 `openBook` 的生效设置是否已落定（值为书 id）。
     *
     * **必须先等它再建阅读宿主**：宿主按 `settings` 算 `paramHash`（分页缓存键）。若先用全局设置
     * 建一遍、再把本书 overlay 换进来，就会按全局键查表（查不到）→ 整章重排一次 → overlay 到齐
     * 后再整章重排一次，且磁盘表是按 overlay 的键写的，下次开书照样查不到（永久双排）。
     * 这里只多等一次本地设置读取（毫秒级），换开书直接命中磁盘表。
     */
    var readerSettingsBook by remember { mutableStateOf<Long?>(null) }

    // 开书即套本书 overlay（无私设即纯全局）；回书架回到全局。
    LaunchedEffect(openBook) {
        val b = openBook
        val effective = withContext(Dispatchers.IO) { settingsPersist.effectiveFor(b?.id) }
        orilumn.reader.engine.skia.SkiaRenderConfig.setTextCoverageLut(effective.textCoverageLut)
        orilumn.reader.engine.skia.SkiaRenderConfig.setSongtiHorizontalEmbolden(effective.songtiHorizontalEmbolden)
        orilumn.reader.engine.skia.SkiaRenderConfig.setSongtiHorizontalEmboldenStrength(effective.songtiHorizontalEmboldenStrength)
        settings = effective
        readerSettingsBook = b?.id
    }

    // ---- 阅读 / 书架编排 ----
    // 窗口装饰（标题栏、圆角、阴影、缩放热区与光标）全归系统，这里只管内容：书架整块铺满，
    // 阅读面顶到窗口顶（不再给自绘标题栏留 inset）。
    Box(Modifier.fillMaxSize()) {
        if (openBook == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .dragAndDropTarget(
                        shouldStartDragAndDrop = { event ->
                            runCatching { event.awtTransferable.hasFileSupport() }.getOrDefault(false)
                        },
                        target = shelfDropTarget,
                    ),
            ) {
                App(
                    shelfRepository = store,
                    shelfHost = shelfHost,
                    initialSort = runCatching {
                        ShelfSort.valueOf(store.loadPref(PREF_SORT, ShelfSort.Added.name))
                    }.getOrDefault(ShelfSort.Added),
                    initialView = runCatching {
                        ShelfView.valueOf(store.loadPref(PREF_VIEW, ShelfView.Grid.name))
                    }.getOrDefault(ShelfView.Grid),
                    onPersistSort = { store.savePref(PREF_SORT, it.name) },
                    onPersistView = { store.savePref(PREF_VIEW, it.name) },
                    initialTagFilterIds = decodeTagFilter(store.loadPref(PREF_SHELF_TAG_FILTER, "")),
                    onPersistTagFilterIds = { ids ->
                        store.savePref(PREF_SHELF_TAG_FILTER, encodeTagFilter(ids))
                    },
                    onOpenBook = { openBook = it },
                    colorTheme = colorTheme,
                    onColorThemeChange = { mode ->
                        persistSettings(settings.copy(colorTheme = mode.settingName))
                        onColorThemeChange(mode)
                    },
                    // 桌面固定按桌面档换算：窗口拖大拖小只改变列数，不改变封面本身。
                    screenClass = ShelfScreenClass.Desktop,
                    shelfCoverSize = settings.shelfCoverSize,
                    onShelfCoverSizeChange = { size ->
                        persistSettings(settings.copy(shelfCoverSize = size))
                    },
                    remoteCoverSize = settings.remoteCoverSize,
                    onRemoteCoverSizeChange = { size ->
                        persistSettings(settings.copy(remoteCoverSize = size))
                    },
                    exportNotes = settings.exportNotes,
                    onExportNotesChange = { enabled ->
                        persistSettings(settings.copy(exportNotes = enabled))
                    },
                    exportBookSettings = settings.exportBookSettings,
                    onExportBookSettingsChange = { enabled ->
                        persistSettings(settings.copy(exportBookSettings = enabled))
                    },
                    exportBookmarks = settings.exportBookmarks,
                    onExportBookmarksChange = { enabled ->
                        persistSettings(settings.copy(exportBookmarks = enabled))
                    },
                    exportRevisions = settings.exportRevisions,
                    onExportRevisionsChange = { enabled ->
                        persistSettings(settings.copy(exportRevisions = enabled))
                    },
                    exportRevisionsIntoText = settings.exportRevisionsIntoText,
                    onExportRevisionsIntoTextChange = { enabled ->
                        persistSettings(settings.copy(exportRevisionsIntoText = enabled))
                    },
                    fileManagerHost = fileManagerHost,
                    networkServiceHost = networkServiceHost,
                    shelfDragHost = shelfDragHost,
                    externalDroppedFiles = droppedFiles.value,
                    onExternalDroppedFilesConsumed = { droppedFiles.value = emptyList() },
                    externalDropActive = dropActive.value,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else if (readerSettingsBook != openBook!!.id) {
            // 生效设置还没到齐（见 readerSettingsBook 注释）：先占位，别用全局设置建宿主。
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("正在加载…", style = MaterialTheme.typography.bodyLarge)
            }
        } else {
            val book = openBook!!
            Box(modifier = Modifier.fillMaxSize()) {
                ReaderView(
                    book = book,
                    store = store,
                    settings = settings,
                    customs = customs,
                    onBack = {
                        // 先记时间再回书架，返回时新顺序已经排好，读者看不到书架跳动。
                        scope.launch {
                            store.touchRead(book.id)
                            openBook = null
                        }
                    },
                    onSettingsChange = { persistSettings(it) },
                    onPaginationTableWritten = { id ->
                        val next = settings
                        scope.launch(Dispatchers.IO) {
                            settingsPersistMutex.withLock {
                                settingsPersist.freezeLayout(id, next)
                            }
                        }
                    },
                    onSaveAsDefault = { settingsPersist.saveAsDefault(it) },
                    fileManagerHost = fileManagerHost,
                    onSaveTheme = { preset ->
                        scope.launch {
                            store.saveTheme(preset)
                            customs = store.loadThemes()
                        }
                    },
                    onDeleteTheme = { preset ->
                        scope.launch {
                            store.deleteTheme(preset)
                            customs = store.loadThemes()
                        }
                    },
                )
            }
        }
    }
}

/** 注册系统 open-file 事件（macOS 走这里；不支持的平台静默跳过）。 */
private fun installDesktopOpenHandler(openRequests: Channel<List<String>>) {
    runCatching {
        if (!java.awt.Desktop.isDesktopSupported()) return
        val desktop = java.awt.Desktop.getDesktop()
        if (!desktop.isSupported(java.awt.Desktop.Action.APP_OPEN_FILE)) return
        desktop.setOpenFileHandler { event ->
            val paths = event.files.mapNotNull { runCatching { it.absolutePath }.getOrNull() }
            if (paths.isNotEmpty()) {
                val result = openRequests.trySend(paths)
                if (result.isFailure) {
                    orilumn.reader.io.Logger.w("Orilumn.Desktop", "open-file event dropped")
                }
            }
        }
    }.onFailure {
        orilumn.reader.io.Logger.w("Orilumn.Desktop", "open-file handler unavailable: ${it.message}")
    }
}

/** 系统拖入是否带文件：Windows/macOS 常见 javaFileListFlavor，X11 常见 text/uri-list。 */
private fun Transferable.hasFileSupport(): Boolean =
    isDataFlavorSupported(DataFlavor.javaFileListFlavor) ||
        transferDataFlavors.any { it.mimeType.equals("text/uri-list", ignoreCase = true) }

private fun Transferable.readDroppedFiles(): List<File> {
    val direct = runCatching { getTransferData(DataFlavor.javaFileListFlavor) }.getOrNull() as? List<*>
    val listed = direct?.filterIsInstance<File>().orEmpty().filter { it.isFile }
    if (listed.isNotEmpty()) return listed
    val flavor = transferDataFlavors.firstOrNull { it.mimeType.equals("text/uri-list", ignoreCase = true) }
        ?: return emptyList()
    val text = runCatching { getTransferData(flavor) }.getOrNull()?.let { value ->
        when (value) {
            is String -> value
            is java.io.Reader -> value.use { it.readText() }
            is java.io.InputStream -> value.use { it.bufferedReader().readText() }
            else -> null
        }
    } ?: return emptyList()
    return text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .mapNotNull { line ->
            runCatching { File(java.net.URI(line)) }.getOrNull() ?: File(line).takeIf { line.startsWith("/") }
        }
        .filter { it.isFile }
        .toList()
}
