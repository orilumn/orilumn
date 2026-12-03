package orilumn.reader.ui.shelf

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.unit.dp
import orilumn.reader.ui.panel.PanelDrawer
import orilumn.reader.ui.panel.PanelHeader
import orilumn.reader.ui.panel.SetRow
import orilumn.reader.ui.panel.SetSwitch
import orilumn.reader.ui.panel.ThemeOpt
import orilumn.reader.ui.reader.PanelNav
import orilumn.reader.ui.reader.UiSliderRow
import orilumn.reader.ui.reader.clearKbHoldOnMove
import orilumn.reader.ui.reader.ensureListVisible
import orilumn.reader.ui.reader.panelKeyEvents
import orilumn.reader.ui.reader.readerPanelPalette
import orilumn.reader.ui.theme.ColorThemeMode
import orilumn.reader.ui.theme.appPalette

private val themeOptions = listOf(
    ColorThemeMode.System to "跟随系统",
    ColorThemeMode.Light to "浅色",
    ColorThemeMode.Dark to "深色",
)

/**
 * 书架设置面板（用户层·共享 UI）：直接复用阅读设置的抽屉外壳、头部与行组件，
 * 所以滑入/滑出动画、尺寸、遮罩和视觉与阅读设置面板完全一致。
 * 调用方把本面板挂在书架根层（导航骨架之外）最后绘制，并从系统状态栏下方开始布局，
 * 遮罩才会盖住顶栏和底栏，同时不压住系统状态栏。
 *
 * 这里只承载全局界面偏好：外观模式切换后面板立即跟着变；封面尺寸存 0..100 的相对档位，
 * 实际宽度由书架按宿主给出的稳定设备类别换算，不读窗口当前宽度。
 * 阅读页正文背景不归这里管。
 */
@Composable
fun ShelfSettingsPanel(
    visible: Boolean,
    colorTheme: ColorThemeMode,
    shelfCoverSize: Int,
    exportRevisedEpub: Boolean,
    onPickTheme: (ColorThemeMode) -> Unit,
    onCoverSizePreview: (Int) -> Unit,
    onCoverSizeCommit: (Int) -> Unit,
    onExportRevisedEpubChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    // 与阅读设置同一副 Palette，保证两套面板连分隔线和行高亮都逐像素一致。
    val p = readerPanelPalette(appPalette().dark)
    val currentLabel = themeOptions.first { it.first == colorTheme }.second

    var subpage by remember { mutableStateOf(false) }
    val listState = remember(subpage) { LazyListState() }
    val nav = remember(subpage) { PanelNav().apply { activeIdx = 0 } }
    val scope = rememberCoroutineScope()
    val drawerFr = remember { FocusRequester() }

    LaunchedEffect(visible) {
        if (!visible) subpage = false
    }
    LaunchedEffect(visible) {
        if (visible) drawerFr.requestFocus()
    }

    val rowCount = if (subpage) themeOptions.size else 3
    fun move(dir: Int) {
        nav.move(dir, count = rowCount, isValid = { true }) { idx ->
            scope.ensureListVisible(listState, idx, dir)
        }
    }
    fun pick(index: Int) = onPickTheme(themeOptions[index.coerceIn(themeOptions.indices)].first)
    fun toggleExport() = onExportRevisedEpubChange(!exportRevisedEpub)
    fun onEnter() {
        if (!subpage) {
            when (nav.activeIdx) {
                0 -> subpage = true
                2 -> toggleExport()
            }
        } else {
            pick(nav.activeIdx ?: 0)
        }
    }
    fun onEscape() {
        if (subpage) subpage = false else onDismiss()
    }
    fun stepTheme(dir: Int) {
        if (!subpage) return
        val next = (nav.activeIdx ?: 0) + dir
        if (next !in themeOptions.indices) return
        nav.land(next)
        scope.ensureListVisible(listState, next, dir)
        pick(next)
    }
    fun stepCover(dir: Int) {
        if (subpage || nav.activeIdx != 1) return
        val next = shelfCoverSize + dir
        if (next !in 0..100) return
        onCoverSizePreview(next)
        onCoverSizeCommit(next)
    }

    PanelDrawer(
        visible = visible,
        onDismiss = onDismiss,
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
                    if (subpage) stepTheme(-1) else if (nav.activeIdx == 2) toggleExport() else stepCover(-1)
                },
                onRight = {
                    if (subpage) stepTheme(1) else if (nav.activeIdx == 2) toggleExport() else stepCover(1)
                },
            ),
        header = {
            PanelHeader(
                title = "设置",
                p = p,
                onClose = onDismiss,
                onBack = if (subpage) {
                    { subpage = false }
                } else null,
            )
        },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().clearKbHoldOnMove { nav.releaseHold() },
        ) {
            if (!subpage) {
                item {
                    SetRow(
                        label = "外观模式",
                        value = currentLabel,
                        onTap = { subpage = true },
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
                        value = shelfCoverSize.toDouble(),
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
                    SetSwitch(
                        label = "导出修订后的 EPUB",
                        checked = exportRevisedEpub,
                        onChange = onExportRevisedEpubChange,
                        p = p,
                        nav = nav,
                        index = 2,
                    )
                }
            } else {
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
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}
