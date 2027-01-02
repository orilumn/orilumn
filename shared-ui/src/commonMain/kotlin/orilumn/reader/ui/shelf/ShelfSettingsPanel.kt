package orilumn.reader.ui.shelf

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import orilumn.reader.ui.network.NetworkServiceHost
import orilumn.reader.ui.panel.PanelDrawer
import orilumn.reader.ui.panel.PanelHeader
import orilumn.reader.ui.panel.PanelHLine
import orilumn.reader.ui.panel.SetRow
import orilumn.reader.ui.panel.SetSwitch
import orilumn.reader.ui.panel.ThemeOpt
import orilumn.reader.ui.reader.Palette
import orilumn.reader.ui.reader.PanelAccent
import orilumn.reader.ui.reader.PanelNav
import orilumn.reader.ui.reader.UiSliderRow
import orilumn.reader.ui.reader.clearKbHoldOnMove
import orilumn.reader.ui.reader.ensureListVisible
import orilumn.reader.ui.reader.panelFocus
import orilumn.reader.ui.reader.panelHover
import orilumn.reader.ui.reader.panelKeyEvents
import orilumn.reader.ui.reader.plainClickable
import orilumn.reader.ui.reader.systemHover
import orilumn.reader.ui.reader.readerPanelPalette
import orilumn.reader.ui.theme.ColorThemeMode
import orilumn.reader.ui.theme.appPalette
import kotlinx.coroutines.launch

private val themeOptions = listOf(
    ColorThemeMode.System to "跟随系统",
    ColorThemeMode.Light to "浅色",
    ColorThemeMode.Dark to "深色",
)

/** 设置抽屉里的四页：主页、外观模式、网络服务、书籍导出子页。 */
private enum class SettingsPage { Main, Theme, Network, Export }

/**
 * 网络服务页焦点项：两行开关 + 端口行里左右并排的两个控件（端口输入框、随机按钮）。
 * 上下键在行间移动，左右键在端口行内切换这两个控件；运行中时访问地址与「打开应用设置」
 * 也纳入上下导航（各自是一个辅助焦点项）。
 */
private const val NetRunning = 0
private const val NetAutoStart = 1
private const val NetPort = 2
private const val NetRandom = 3
private const val NetRowCount = 3

/**
 * 书架设置面板（用户层·共享 UI）：直接复用阅读设置的抽屉外壳、头部与行组件，
 * 所以滑入/滑出动画、尺寸、遮罩和视觉与阅读设置面板完全一致。
 * 调用方把本面板挂在书架根层（导航骨架之外）最后绘制，并从系统状态栏下方开始布局，
 * 遮罩才会盖住顶栏和底栏，同时不压住系统状态栏。
 *
 * 这里只承载全局界面偏好：外观模式切换后面板立即跟着变；封面尺寸存 0..100 的相对档位，
 * 实际宽度由书架按宿主给出的稳定设备类别换算，不读窗口当前宽度。书架与远程书库各有一份
 * 档位，调用方按当前显示的页递对应那份（面板开着时切不了页，一根滑块只改一个值）。
 * 阅读页正文背景不归这里管。
 */
@Composable
fun ShelfSettingsPanel(
    visible: Boolean,
    colorTheme: ColorThemeMode,
    coverSize: Int,
    exportNotes: Boolean,
    exportBookSettings: Boolean,
    exportBookmarks: Boolean,
    exportRevisions: Boolean,
    exportRevisionsIntoText: Boolean,
    onPickTheme: (ColorThemeMode) -> Unit,
    onCoverSizePreview: (Int) -> Unit,
    onCoverSizeCommit: (Int) -> Unit,
    onExportNotesChange: (Boolean) -> Unit,
    onExportBookSettingsChange: (Boolean) -> Unit,
    onExportBookmarksChange: (Boolean) -> Unit,
    onExportRevisionsChange: (Boolean) -> Unit,
    onExportRevisionsIntoTextChange: (Boolean) -> Unit,
    /** 常驻网络服务宿主；不支持的平台传 null，不显示该入口。 */
    networkServiceHost: NetworkServiceHost? = null,
    onDismiss: () -> Unit,
) {
    // 与阅读设置同一副 Palette，保证两套面板连分隔线和行高亮都逐像素一致。
    val p = readerPanelPalette(appPalette().dark)
    val currentLabel = themeOptions.first { it.first == colorTheme }.second
    val networkState = if (networkServiceHost != null) {
        networkServiceHost.state.collectAsState().value
    } else {
        null
    }

    var page by remember { mutableStateOf(SettingsPage.Main) }
    // 从子页退回主页面时把焦点还给进入子页的那一行（默认首行）。
    var mainReturnIndex by remember { mutableStateOf(0) }
    val subpage = page != SettingsPage.Main
    val listState = remember(page) { LazyListState() }
    // 键盘持有态跨子页保留：切页重建 PanelNav 但共用 kbHold，静止悬停不能抢占新页焦点。
    val kbHoldState = remember { mutableStateOf(false) }
    val nav = remember(page) {
        PanelNav(kbHoldState).apply { activeIdx = if (page == SettingsPage.Main) mainReturnIndex else 0 }
    }
    val scope = rememberCoroutineScope()
    val drawerFr = remember { FocusRequester() }
    val portFr = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    // 端口输入先留在本地，失焦或按“完成”才提交，避免每敲一位就重启一次服务。
    var portText by remember(networkState?.port) {
        mutableStateOf(networkState?.port?.takeIf { it > 0 }?.toString() ?: "")
    }
    var portError by remember { mutableStateOf<String?>(null) }
    var portFocused by remember { mutableStateOf(false) }
    // 两个开关都关着时端口行不可编辑；任一个打开就恢复。启动失败（如端口被占用）时也放开，
    // 否则读者会卡在“开不了服务又改不了端口”。
    val portEnabled = networkState?.let {
        it.running || it.starting || it.autoStart || it.error != null
    } == true
    fun commitPort() {
        val host = networkServiceHost ?: return
        val value = portText.trim().toIntOrNull()
        portError = when {
            value == null -> "请输入 1024–65535 之间的端口号"
            value !in 1024..65535 -> "端口号需在 1024–65535 之间"
            value == networkState?.port -> null
            else -> {
                host.setPort(value)
                null
            }
        }
    }
    fun randomPort() {
        val host = networkServiceHost ?: return
        portText = host.randomPort().toString()
        portError = null
    }

    LaunchedEffect(visible) {
        if (!visible) {
            page = SettingsPage.Main
            kbHoldState.value = false
        } else {
            // 新开抽屉先由键盘焦点态持有，静止鼠标不得借挂载/重排抢走高亮，指针真动才交还。
            kbHoldState.value = true
            drawerFr.requestFocus()
        }
    }
    LaunchedEffect(page) {
        if (visible) drawerFr.requestFocus()
        if (page == SettingsPage.Main && mainReturnIndex > 0) {
            scope.ensureListVisible(listState, mainReturnIndex, 0)
        }
    }
    // 焦点从端口输入框移走（箭头/悬停切到别的控件）时把键盘焦点还给抽屉并提交端口。
    LaunchedEffect(page, nav.activeIdx, portFocused) {
        if (page == SettingsPage.Network && portFocused && nav.activeIdx != NetPort) {
            drawerFr.requestFocus()
        }
    }

    val exportEnabledCount = listOf(
        exportBookSettings, exportNotes, exportBookmarks, exportRevisions,
    ).count { it }
    // 网络页额外可导航项：访问地址（运行中才有链接）与「打开应用设置」（宿主支持时）。
    val netAddressIndex = if (networkState?.running == true && !networkState.address.isNullOrBlank()) 4 else null
    val netOpenSettingsIndex = if (networkServiceHost?.showsBackgroundSettings == true) 5 else null
    val rowCount = when (page) {
        // Main 页可导航行：外观模式、封面尺寸、书籍导出入口，有网络服务宿主再加一行入口。
        SettingsPage.Main -> if (networkServiceHost != null) 4 else 3
        SettingsPage.Theme -> themeOptions.size
        SettingsPage.Network -> NetRandom + 1
        SettingsPage.Export -> 5
    }
    fun netLogicalRows(): List<Int> = buildList {
        add(NetRunning)
        add(NetAutoStart)
        if (portEnabled) add(NetPort)
        netAddressIndex?.let(::add)
        netOpenSettingsIndex?.let(::add)
    }
    /** 网络页导航下标 → LazyColumn item 下标（端口/随机同一 item，提示行条件占一项）。 */
    fun netScrollPos(index: Int): Int = when {
        index <= 1 -> index
        index <= NetRandom -> 2
        index == netAddressIndex -> 3
        else -> if ((portError ?: networkState?.error) != null) 5 else 4
    }
    // 端口行禁用（地址链接常随运行态消失）时把焦点从已失效导航项挪回仍有效的行。
    LaunchedEffect(page, portEnabled, networkState?.running, networkState?.address, networkServiceHost?.showsBackgroundSettings) {
        if (page != SettingsPage.Network) return@LaunchedEffect
        val rows = netLogicalRows()
        if (rows.isEmpty()) return@LaunchedEffect
        val a = nav.activeIdx
        if (a == null || a !in rows) nav.activeIdx = rows.first()
    }
    fun move(dir: Int) {
        if (page == SettingsPage.Network) {
            // 端口行（端口输入框与随机按钮并排）算一行：上下键只换行；禁用时整行跳过。
            // 行内左右切换走 stepToggle。
            val rows = netLogicalRows()
            if (rows.isEmpty()) return
            val a = nav.activeIdx ?: rows.first()
            val cur = rows.indexOfFirst { it == a || (it == NetPort && a == NetRandom) }
            val pos = if (cur >= 0) cur else 0
            val nextPos = ((pos + dir) % rows.size + rows.size) % rows.size
            val next = rows[nextPos]
            nav.land(next)
            scope.ensureListVisible(listState, netScrollPos(next), dir)
            return
        }
        nav.move(dir, count = rowCount, isValid = { true }, wrap = true) { idx ->
            scope.ensureListVisible(listState, idx, dir)
        }
    }
    fun pick(index: Int) = onPickTheme(themeOptions[index.coerceIn(themeOptions.indices)].first)
    fun toggleNotes() = onExportNotesChange(!exportNotes)
    fun toggleBookSettings() = onExportBookSettingsChange(!exportBookSettings)
    fun toggleBookmarks() = onExportBookmarksChange(!exportBookmarks)
    fun toggleRevisions() = onExportRevisionsChange(!exportRevisions)
    fun toggleRevisionsIntoText() = onExportRevisionsIntoTextChange(!exportRevisionsIntoText)
    fun toggleRunning() = networkServiceHost?.setRunning(!(networkState?.running ?: false))
    fun toggleAutoStart() = networkServiceHost?.setAutoStart(!(networkState?.autoStart ?: false))
    val openAddress: (() -> Unit)? = networkState?.address
        ?.takeIf { networkState.running }
        ?.let { address -> { networkServiceHost?.openInBrowser("http://$address") } }
    fun onEnter() {
        when (nav.auxKey) {
            "back" -> { if (subpage) page = SettingsPage.Main; return }
            "close" -> { onDismiss(); return }
        }
        val idx = nav.activeIdx ?: 0
        when (page) {
            SettingsPage.Main -> when (idx) {
                0 -> { mainReturnIndex = 0; page = SettingsPage.Theme }
                2 -> { mainReturnIndex = 2; page = SettingsPage.Export }
                3 -> if (networkServiceHost != null) {
                    mainReturnIndex = 3
                    page = SettingsPage.Network
                }
            }
            SettingsPage.Theme -> pick(idx)
            SettingsPage.Network -> when (idx) {
                NetRunning -> toggleRunning()
                NetAutoStart -> toggleAutoStart()
                NetPort -> if (portEnabled) portFr.requestFocus()
                NetRandom -> if (portEnabled) randomPort()
                else -> when {
                    idx == netAddressIndex -> openAddress?.invoke()
                    idx == netOpenSettingsIndex -> networkServiceHost?.openBackgroundSettings()
                }
            }
            SettingsPage.Export -> when (idx) {
                0 -> toggleBookSettings()
                1 -> toggleNotes()
                2 -> toggleBookmarks()
                3 -> toggleRevisions()
                4 -> toggleRevisionsIntoText()
            }
        }
    }
    fun onEscape() {
        if (subpage) page = SettingsPage.Main else onDismiss()
    }
    fun stepTheme(dir: Int) {
        if (page != SettingsPage.Theme) return
        val n = themeOptions.size
        val next = ((nav.activeIdx ?: 0) + dir + n) % n
        nav.land(next)
        scope.ensureListVisible(listState, next, dir)
        pick(next)
    }
    fun stepCover(dir: Int) {
        if (page != SettingsPage.Main || nav.activeIdx != 1) return
        val next = coverSize + dir
        if (next !in 0..100) return
        onCoverSizePreview(next)
        onCoverSizeCommit(next)
    }
    fun stepToggle(dir: Int) {
        if (page == SettingsPage.Network) {
            when (nav.activeIdx) {
                NetRunning -> if (dir != 0) toggleRunning()
                NetAutoStart -> if (dir != 0) toggleAutoStart()
                NetPort -> if (dir != 0 && portEnabled) nav.land(NetRandom)
                NetRandom -> if (dir != 0 && portEnabled) nav.land(NetPort)
            }
        } else if (page == SettingsPage.Export && dir != 0) {
            when (nav.activeIdx) {
                0 -> toggleBookSettings()
                1 -> toggleNotes()
                2 -> toggleBookmarks()
                3 -> toggleRevisions()
                4 -> toggleRevisionsIntoText()
            }
        }
    }

    PanelDrawer(
        visible = visible,
        onDismiss = onDismiss,
        // 打开即取焦由这里给：焦点目标要等 visible 翻面后一帧才组合挂载，
        // 在那之前 requestFocus 会落空（见 PanelDrawer.onShown）。
        onShown = { drawerFr.requestFocus() },
        backgroundColor = p.bg,
        dividerColor = p.borderSoft,
        // 书架遮罩仍按界面配色取反色（深色界面用浅色遮罩），与阅读面各管各的。
        scrimDarkBackground = appPalette().dark,
        drawerModifier = Modifier
            .focusRequester(drawerFr)
            .focusTarget()
            .clearKbHoldOnMove { nav.releaseHold() }
            .panelKeyEvents(
                onUp = { move(-1) },
                onDown = { move(1) },
                onEnter = ::onEnter,
                onSpace = ::onEnter,
                onEscape = ::onEscape,
                onLeft = {
                    if (nav.auxKey == null) when (page) {
                        SettingsPage.Main -> stepCover(-1)
                        SettingsPage.Theme -> stepTheme(-1)
                        SettingsPage.Network -> stepToggle(-1)
                        SettingsPage.Export -> stepToggle(-1)
                    }
                },
                onRight = {
                    if (nav.auxKey == null) when (page) {
                        SettingsPage.Main -> stepCover(1)
                        SettingsPage.Theme -> stepTheme(1)
                        SettingsPage.Network -> stepToggle(1)
                        SettingsPage.Export -> stepToggle(1)
                    }
                },
                onKeyHandled = { nav.kbHold = true },
            ),
        header = {
            PanelHeader(
                title = when (page) {
                    SettingsPage.Main -> "设置"
                    SettingsPage.Theme -> "外观模式"
                    SettingsPage.Network -> "网络服务"
                    SettingsPage.Export -> "书籍导出"
                },
                p = p,
                onClose = onDismiss,
                onBack = if (subpage) {
                    { page = SettingsPage.Main }
                } else null,
                nav = nav,
            )
        },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().clearKbHoldOnMove { nav.releaseHold() },
        ) {
            when (page) {
                SettingsPage.Main -> {
                    item {
                        SetRow(
                            label = "外观模式",
                            value = currentLabel,
                            onTap = { mainReturnIndex = 0; page = SettingsPage.Theme },
                            p = p,
                            nav = nav,
                            index = 0,
                        )
                    }
                    item {
                        UiSliderRow(
                            label = "封面尺寸",
                            min = 0.0,
                            max = 100.0,
                            step = 1.0,
                            value = coverSize.toDouble(),
                            // 档位本身就是 0..100：直接显示档位，不再换算成带单位的绝对尺寸。
                            fmt = { it.toInt().toString() },
                            onPreview = { onCoverSizePreview(it.toInt()) },
                            onCommit = { onCoverSizeCommit(it.toInt()) },
                            p = p,
                            nav = nav,
                            index = 1,
                        )
                    }
                    item {
                        SetRow(
                            label = "书籍导出",
                            value = if (exportEnabledCount == 4) "全部开启" else "$exportEnabledCount/4 项",
                            onTap = { mainReturnIndex = 2; page = SettingsPage.Export },
                            p = p,
                            nav = nav,
                            index = 2,
                        )
                    }
                    if (networkServiceHost != null) {
                        item {
                            SetRow(
                                label = "网络服务",
                                value = when {
                                    networkState?.running == true -> "运行中"
                                    networkState?.starting == true -> "启动中"
                                    else -> "已停止"
                                },
                                onTap = { mainReturnIndex = 3; page = SettingsPage.Network },
                                p = p,
                                nav = nav,
                                index = 3,
                            )
                        }
                    }
                }

                SettingsPage.Theme -> {
                    themeOptions.forEachIndexed { index, (_, label) ->
                        item {
                            ThemeOpt(
                                label = label,
                                selected = themeOptions[index].first == colorTheme,
                                onClick = { pick(index) },
                                p = p,
                                nav = nav,
                                index = index,
                            )
                        }
                    }
                }

                SettingsPage.Export -> {
                    item {
                        SetSwitch(
                            label = "导出书籍设置",
                            checked = exportBookSettings,
                            onChange = onExportBookSettingsChange,
                            p = p,
                            nav = nav,
                            index = 0,
                        )
                    }
                    item {
                        SetSwitch(
                            label = "导出笔记",
                            checked = exportNotes,
                            onChange = onExportNotesChange,
                            p = p,
                            nav = nav,
                            index = 1,
                        )
                    }
                    item {
                        SetSwitch(
                            label = "导出书签",
                            checked = exportBookmarks,
                            onChange = onExportBookmarksChange,
                            p = p,
                            nav = nav,
                            index = 2,
                        )
                    }
                    item {
                        SetSwitch(
                            label = "导出修订",
                            checked = exportRevisions,
                            onChange = onExportRevisionsChange,
                            p = p,
                            nav = nav,
                            index = 3,
                        )
                    }
                    item {
                        SetSwitch(
                            label = "导出原书修订版",
                            checked = exportRevisionsIntoText,
                            onChange = onExportRevisionsIntoTextChange,
                            p = p,
                            nav = nav,
                            index = 4,
                            subtitle = "注意修订版不能与原书合并。",
                        )
                    }
                }

                SettingsPage.Network -> {
                    val running = networkState?.running == true
                    item {
                        SetSwitch(
                            label = "网络服务",
                            checked = running || networkState?.starting == true,
                            onChange = { networkServiceHost?.setRunning(it) },
                            p = p,
                            nav = nav,
                            index = 0,
                        )
                    }
                    item {
                        SetSwitch(
                            label = networkServiceHost?.autoStartLabel ?: "自动启动",
                            checked = networkState?.autoStart == true,
                            onChange = { networkServiceHost?.setAutoStart(it) },
                            p = p,
                            nav = nav,
                            index = 1,
                        )
                    }
                    item {
                        PortRow(
                            portText = portText,
                            enabled = portEnabled,
                            onPortChange = {
                                portText = it.filter { ch -> ch.isDigit() }.take(5)
                                portError = null
                            },
                            onCommit = { commitPort(); keyboard?.hide() },
                            onFocusChange = { focused ->
                                val was = portFocused
                                portFocused = focused
                                if (focused) nav.land(NetPort)
                                if (was && !focused) commitPort()
                            },
                            focusRequester = portFr,
                            onRandom = { randomPort() },
                            p = p,
                            nav = nav,
                            portIndex = NetPort,
                            randomIndex = NetRandom,
                        )
                    }
                    item {
                        AddressRow(
                            address = networkState?.address,
                            running = running,
                            onOpen = openAddress ?: {},
                            p = p,
                            nav = nav,
                            index = netAddressIndex,
                        )
                    }
                    val hint = portError ?: networkState?.error
                    if (hint != null) {
                        item {
                            Text(
                                text = hint,
                                color = Color(0xFFC0392B),
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        }
                    }
                    val hints = networkServiceHost?.hintLines().orEmpty()
                    if (hints.isNotEmpty() || networkServiceHost?.showsBackgroundSettings == true) {
                        item {
                            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                                hints.forEachIndexed { index, line ->
                                    if (index > 0) Spacer(Modifier.height(8.dp))
                                    // 行高不吃中文字体自带的大行距（行段几乎一样宽、分不出段），显式定 16sp；
                                    // 段距 8dp 宽出行距一截，三段区隔清楚又不挤。
                                    Text(line, color = p.muted2, fontSize = 12.sp, lineHeight = 16.sp)
                                }
                                val host = networkServiceHost
                                if (host != null && host.showsBackgroundSettings) {
                                    Spacer(Modifier.height(10.dp))
                                    val buttonShape = RoundedCornerShape(6.dp)
                                    val openIdx = netOpenSettingsIndex
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.CenterHorizontally)
                                            .panelFocus(openIdx != null && nav.isRowActive(openIdx), buttonShape)
                                            .then(if (openIdx != null) Modifier.panelHover(nav, openIdx) else Modifier)
                                            .border(1.dp, p.borderSoft, buttonShape)
                                            .focusProperties { canFocus = false }
                                            .plainClickable { host.openBackgroundSettings() }
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                    ) {
                                        Text("打开应用设置", color = p.text, fontSize = 13.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/** 端口行：与 SetRow 同一行高与分隔线，右侧的输入框与“随机”按钮是两个独立控件。 */
@Composable
private fun PortRow(
    portText: String,
    enabled: Boolean,
    onPortChange: (String) -> Unit,
    onCommit: () -> Unit,
    onFocusChange: (Boolean) -> Unit,
    focusRequester: FocusRequester,
    onRandom: () -> Unit,
    p: Palette,
    nav: PanelNav,
    portIndex: Int,
    randomIndex: Int,
) {
    val app = appPalette()
    val shape = RoundedCornerShape(6.dp)
    val baseBorder = if (enabled) p.borderSoft else p.borderSoft.copy(alpha = 0.4f)
    val portActive = enabled && nav.isRowActive(portIndex)
    val randomActive = enabled && nav.isRowActive(randomIndex)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("端口", color = p.text, fontSize = 15.sp)
            Spacer(Modifier.width(16.dp))
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .width(96.dp)
                    .then(
                        if (portActive) Modifier.panelFocus(true, shape)
                        else Modifier
                            .clip(shape)
                            .background(
                                if (enabled) p.cardBg else p.cardBg.copy(alpha = 0.4f),
                                shape,
                            )
                            .border(1.dp, baseBorder, shape),
                    )
                    .then(if (enabled) Modifier.panelHover(nav, portIndex) else Modifier)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicTextField(
                    value = portText,
                    onValueChange = onPortChange,
                    enabled = enabled,
                    singleLine = true,
                    textStyle = TextStyle(
                        color = if (enabled) p.text else p.muted2,
                        fontSize = 15.sp,
                    ),
                    cursorBrush = SolidColor(p.text),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { onCommit() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .onFocusChanged { onFocusChange(it.isFocused) },
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .then(
                        if (randomActive) Modifier.panelFocus(true, shape)
                        else Modifier.clip(shape).border(1.dp, baseBorder, shape),
                    )
                    .then(if (enabled) Modifier.panelHover(nav, randomIndex) else Modifier)
                    .plainClickable(enabled = enabled, onClick = onRandom)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
            ) {
                Text(
                    "随机",
                    color = if (enabled) p.text else p.muted2,
                    fontSize = 13.sp,
                )
            }
        }
        PanelHLine(p.borderSoft, modifier = Modifier.padding(start = 16.dp, end = 16.dp))
    }
}

/** 访问地址行：只展示当前访问地址，鼠标可点链接；不是可导航控件。 */
@Composable
private fun AddressRow(
    address: String?,
    running: Boolean,
    onOpen: () -> Unit,
    p: Palette,
    nav: PanelNav,
    index: Int?,
) {
    val link = address?.takeIf { running }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("访问地址", color = p.text, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Text(
                text = if (link != null) "http://$link" else "服务未启动",
                color = if (link != null) PanelAccent else p.muted2,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textDecoration = if (link != null) TextDecoration.Underline else null,
                modifier = Modifier
                    .widthIn(max = 220.dp)
                    .then(
                        if (link != null && index != null) {
                            Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .panelFocus(nav.isRowActive(index), RoundedCornerShape(4.dp))
                                .panelHover(nav, index)
                                .focusProperties { canFocus = false }
                                .plainClickable(onClick = onOpen)
                                .padding(horizontal = 6.dp, vertical = 4.dp)
                        } else {
                            Modifier
                        },
                    ),
            )
        }
        PanelHLine(p.borderSoft, modifier = Modifier.padding(start = 16.dp, end = 16.dp))
    }
}
