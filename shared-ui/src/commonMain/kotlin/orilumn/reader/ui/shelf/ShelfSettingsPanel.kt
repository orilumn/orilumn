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
import orilumn.reader.ui.reader.PanelGold
import orilumn.reader.ui.reader.PanelNav
import orilumn.reader.ui.reader.UiSliderRow
import orilumn.reader.ui.reader.clearKbHoldOnMove
import orilumn.reader.ui.reader.ensureListVisible
import orilumn.reader.ui.reader.panelKeyEvents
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
    val subpage = page != SettingsPage.Main
    val listState = remember(page) { LazyListState() }
    val nav = remember(page) { PanelNav().apply { activeIdx = 0 } }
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

    LaunchedEffect(visible) {
        if (!visible) {
            page = SettingsPage.Main
        } else {
            drawerFr.requestFocus()
        }
    }

    val exportEnabledCount = listOf(
        exportBookSettings, exportNotes, exportBookmarks, exportRevisions,
    ).count { it }
    val rowCount = when (page) {
        // Main 页可导航行：外观模式、封面尺寸、书籍导出入口，有网络服务宿主再加一行入口。
        SettingsPage.Main -> if (networkServiceHost != null) 4 else 3
        SettingsPage.Theme -> themeOptions.size
        SettingsPage.Network -> 4
        SettingsPage.Export -> 4
    }
    fun move(dir: Int) {
        nav.move(dir, count = rowCount, isValid = { true }) { idx ->
            scope.ensureListVisible(listState, idx, dir)
        }
    }
    fun pick(index: Int) = onPickTheme(themeOptions[index.coerceIn(themeOptions.indices)].first)
    fun toggleNotes() = onExportNotesChange(!exportNotes)
    fun toggleBookSettings() = onExportBookSettingsChange(!exportBookSettings)
    fun toggleBookmarks() = onExportBookmarksChange(!exportBookmarks)
    fun toggleRevisions() = onExportRevisionsChange(!exportRevisions)
    fun toggleRunning() = networkServiceHost?.setRunning(!(networkState?.running ?: false))
    fun toggleAutoStart() = networkServiceHost?.setAutoStart(!(networkState?.autoStart ?: false))
    fun onEnter() {
        val idx = nav.activeIdx ?: 0
        when (page) {
            SettingsPage.Main -> when (idx) {
                0 -> page = SettingsPage.Theme
                2 -> page = SettingsPage.Export
                3 -> if (networkServiceHost != null) page = SettingsPage.Network
            }
            SettingsPage.Theme -> pick(idx)
            SettingsPage.Network -> when (idx) {
                0 -> toggleRunning()
                1 -> toggleAutoStart()
                2 -> if (portEnabled) portFr.requestFocus()
            }
            SettingsPage.Export -> when (idx) {
                0 -> toggleBookSettings()
                1 -> toggleNotes()
                2 -> toggleBookmarks()
                3 -> toggleRevisions()
            }
        }
    }
    fun onEscape() {
        if (subpage) page = SettingsPage.Main else onDismiss()
    }
    fun stepTheme(dir: Int) {
        if (page != SettingsPage.Theme) return
        val next = (nav.activeIdx ?: 0) + dir
        if (next !in themeOptions.indices) return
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
                0 -> if (dir != 0) toggleRunning()
                1 -> if (dir != 0) toggleAutoStart()
            }
        } else if (page == SettingsPage.Export && dir != 0) {
            when (nav.activeIdx) {
                0 -> toggleBookSettings()
                1 -> toggleNotes()
                2 -> toggleBookmarks()
                3 -> toggleRevisions()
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
            .panelKeyEvents(
                onUp = { move(-1) },
                onDown = { move(1) },
                onEnter = ::onEnter,
                onEscape = ::onEscape,
                onLeft = {
                    when (page) {
                        SettingsPage.Main -> stepCover(-1)
                        SettingsPage.Theme -> stepTheme(-1)
                        SettingsPage.Network -> stepToggle(-1)
                        SettingsPage.Export -> stepToggle(-1)
                    }
                },
                onRight = {
                    when (page) {
                        SettingsPage.Main -> stepCover(1)
                        SettingsPage.Theme -> stepTheme(1)
                        SettingsPage.Network -> stepToggle(1)
                        SettingsPage.Export -> stepToggle(1)
                    }
                },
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
                            onTap = { page = SettingsPage.Theme },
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
                            onTap = { page = SettingsPage.Export },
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
                                onTap = { page = SettingsPage.Network },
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
                            label = "把修订写入正文",
                            checked = exportRevisionsIntoText,
                            onChange = onExportRevisionsIntoTextChange,
                            p = p,
                            nav = nav,
                            index = 4,
                            subtitle = "写入正文后，书籍本质不能再合并导入。",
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
                                if (was && !focused) commitPort()
                            },
                            focusRequester = portFr,
                            onRandom = {
                                val host = networkServiceHost ?: return@PortRow
                                portText = host.randomPort().toString()
                                portError = null
                            },
                            p = p,
                            nav = nav,
                            index = 2,
                        )
                    }
                    item {
                        AddressRow(
                            address = networkState?.address,
                            running = running,
                            onOpen = {
                                val address = networkState?.address ?: return@AddressRow
                                networkServiceHost?.openInBrowser("http://$address")
                            },
                            p = p,
                            nav = nav,
                            index = 3,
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
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.CenterHorizontally)
                                            .border(1.dp, p.borderSoft, RoundedCornerShape(6.dp))
                                            .clickable { host.openBackgroundSettings() }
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

/** 端口行：与 SetRow 同一行高与分隔线，右侧是输入框和“随机”。 */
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
    index: Int,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .background(if (nav.activeIdx == index) p.rowActive else Color.Transparent)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("端口", color = p.text, fontSize = 15.sp)
            Spacer(Modifier.width(16.dp))
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .width(96.dp)
                    .background(
                        if (enabled) p.cardBg else p.cardBg.copy(alpha = 0.4f),
                        RoundedCornerShape(6.dp),
                    )
                    .border(
                        1.dp,
                        if (enabled) p.borderSoft else p.borderSoft.copy(alpha = 0.4f),
                        RoundedCornerShape(6.dp),
                    )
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
                    .border(
                        1.dp,
                        if (enabled) p.borderSoft else p.borderSoft.copy(alpha = 0.4f),
                        RoundedCornerShape(6.dp),
                    )
                    .clickable(enabled = enabled, onClick = onRandom)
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

/** 访问地址行：运行中显示可点击的链接，点击用系统浏览器打开。 */
@Composable
private fun AddressRow(
    address: String?,
    running: Boolean,
    onOpen: () -> Unit,
    p: Palette,
    nav: PanelNav,
    index: Int,
) {
    val link = address?.takeIf { running }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .background(if (nav.activeIdx == index) p.rowActive else Color.Transparent)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("访问地址", color = p.text, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Text(
                text = if (link != null) "http://$link" else "服务未启动",
                color = if (link != null) PanelGold else p.muted2,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textDecoration = if (link != null) TextDecoration.Underline else null,
                modifier = Modifier
                    .widthIn(max = 220.dp)
                    .then(
                        if (link != null) {
                            Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable(onClick = onOpen)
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
