package orilumn.reader.ui.reader

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import orilumn.reader.ui.panel.PanelDrawer
import orilumn.reader.ui.theme.appPalette

/**
 * 左停靠抽屉的四页（D-23）：目录、书签、笔记与修订清单共用一个壳，`☰` 落目录页、`✎` 落笔记页，
 * 页内切换不关面板；当前页由平台壳记忆（会话内）。
 */
enum class ReaderPanelPage { Toc, Bookmarks, Annotations, Revisions }

/** 侧边抽屉四页页签循环：Tab 向后、Shift+Tab 向前，首尾回绕。 */
fun cyclePanelPage(current: ReaderPanelPage, forward: Boolean): ReaderPanelPage {
    val pages = ReaderPanelPage.entries
    val index = pages.indexOf(current).let { if (it >= 0) it else 0 }
    val step = if (forward) 1 else -1
    return pages[(index + step + pages.size) % pages.size]
}

/** 顶栏页签在共用焦点态 [PanelNav.auxKey] 中的键名。 */
internal fun panelTabKeyOf(page: ReaderPanelPage): String = "tab:${page.name}"

/** 顶栏一行（四页页签 + 关闭）的焦点顺序：左右方向键只在本行首尾循环。 */
internal val PanelHeaderKeys: List<String> =
    ReaderPanelPage.entries.map(::panelTabKeyOf) + "close"

/** 头部行左右步进：在当前行内循环，不跨到内容区。 */
internal fun stepPanelHeaderFocus(current: String?, forward: Boolean): String {
    val keys = PanelHeaderKeys
    val idx = keys.indexOf(current)
    if (idx < 0) return if (forward) keys.first() else keys.last()
    val step = if (forward) 1 else -1
    return keys[(idx + step + keys.size) % keys.size]
}

internal fun isPanelHeaderKey(key: String?): Boolean = key != null && key in PanelHeaderKeys

/**
 * 阅读侧边抽屉（用户层·共享 UI）：目录、书签、笔记与修订清单共用右侧设置面板的抽屉外壳，
 * 遮罩、滑入滑出和停靠逻辑不再另起一套；顶部四页控件与 ✕ 由调用方塞进壳的头部。
 * 打开时系统状态栏、标题栏和底部工具栏随上下栏一起整体退场，与设置面板及点屏幕中间收栏一致。
 */
@Composable
fun ReaderSidePanel(
    visible: Boolean,
    page: ReaderPanelPage,
    onPageChange: (ReaderPanelPage) -> Unit,
    scheme: String,
    onDismiss: () -> Unit,
    tocContent: @Composable () -> Unit,
    annotationsContent: @Composable () -> Unit,
    revisionsContent: @Composable () -> Unit = {},
    bookmarksContent: @Composable () -> Unit = {},
) {
    // 抽屉本体配色跟界面外壳；遮罩跟阅读夜间模式（夜间浅、日间深），两者各管各的。
    val p = readerPanelPalette(appPalette().dark)
    // 头部页签 / 关闭与列表体共用同一份 PanelNav：悬停与键盘争的是唯一高亮，
    // 页签或关闭被认领时列表行高亮自动让位，反之亦然。
    val nav = remember { PanelNav() }
    fun switchPage(target: ReaderPanelPage) {
        if (target != page) {
            nav.activeIdx = null
            nav.auxKey = null
            nav.kbHold = true
        }
        onPageChange(target)
    }
    fun activateHeader(key: String): Boolean = when {
        key == "close" -> {
            onDismiss()
            true
        }
        key.startsWith("tab:") -> {
            val target = ReaderPanelPage.entries.firstOrNull { panelTabKeyOf(it) == key }
            if (target == null) false else {
                switchPage(target)
                true
            }
        }
        else -> false
    }
    // 每次打开都给内容换一代：即使上一次收起尚在退场动画、内容还没卸载时立刻重开，
    // 列表也会像真正重挂一样重新落初始焦点，而不是留着旧的空下标。
    var session by remember { mutableStateOf(0) }
    LaunchedEffect(visible) {
        if (!visible) {
            nav.activeIdx = null
            nav.auxKey = null
            nav.kbHold = false
        } else {
            session++
            nav.activeIdx = null
            nav.auxKey = null
            // 新开抽屉先由键盘焦点态持有，静止鼠标不得借挂载/重排抢走高亮，指针真动才交还。
            nav.kbHold = true
        }
    }
    PanelDrawer(
        visible = visible,
        onDismiss = onDismiss,
        backgroundColor = p.bg,
        dividerColor = p.borderSoft,
        scrimDarkBackground = scheme == "night",
        drawerFromStart = true,
        drawerModifier = Modifier
            .clearKbHoldOnMove { nav.releaseHold() }
            .onPreviewKeyEvent { event ->
                if (!visible || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                if (event.key == Key.Tab) {
                    switchPage(cyclePanelPage(page, forward = !event.isShiftPressed))
                    return@onPreviewKeyEvent true
                }
                val aux = nav.auxKey
                if (!isPanelHeaderKey(aux) || aux == null) {
                    return@onPreviewKeyEvent false
                }
                when (event.key) {
                    Key.DirectionLeft -> {
                        nav.landAux(stepPanelHeaderFocus(aux, forward = false))
                        true
                    }
                    Key.DirectionRight -> {
                        nav.landAux(stepPanelHeaderFocus(aux, forward = true))
                        true
                    }
                    Key.DirectionUp -> {
                        nav.kbHold = true
                        true
                    }
                    Key.DirectionDown -> {
                        nav.kbHold = true
                        nav.enterBelowHeader?.invoke() ?: false
                        // 不论内容层是否有落点，头部都消费这次下键，不穿透成列表动作。
                        true
                    }
                    Key.Enter, Key.NumPadEnter, Key.Spacebar -> activateHeader(aux)
                    Key.PageUp, Key.PageDown, Key.MoveHome, Key.MoveEnd -> true
                    else -> false
                }
            },
        header = {
            Row(
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val sep: @Composable () -> Unit = {
                        Text("|", color = p.muted2, fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 6.dp))
                    }
                    PageTab(
                        label = "目录",
                        selected = page == ReaderPanelPage.Toc,
                        p = p,
                        focused = nav.isAuxActive(panelTabKeyOf(ReaderPanelPage.Toc)),
                        hold = nav.kbHold,
                        onHover = { nav.hoverAux(panelTabKeyOf(ReaderPanelPage.Toc)) },
                    ) { switchPage(ReaderPanelPage.Toc) }
                    sep()
                    PageTab(
                        label = "书签",
                        selected = page == ReaderPanelPage.Bookmarks,
                        p = p,
                        focused = nav.isAuxActive(panelTabKeyOf(ReaderPanelPage.Bookmarks)),
                        hold = nav.kbHold,
                        onHover = { nav.hoverAux(panelTabKeyOf(ReaderPanelPage.Bookmarks)) },
                    ) { switchPage(ReaderPanelPage.Bookmarks) }
                    sep()
                    PageTab(
                        label = "笔记",
                        selected = page == ReaderPanelPage.Annotations,
                        p = p,
                        focused = nav.isAuxActive(panelTabKeyOf(ReaderPanelPage.Annotations)),
                        hold = nav.kbHold,
                        onHover = { nav.hoverAux(panelTabKeyOf(ReaderPanelPage.Annotations)) },
                    ) { switchPage(ReaderPanelPage.Annotations) }
                    sep()
                    PageTab(
                        label = "修订",
                        selected = page == ReaderPanelPage.Revisions,
                        p = p,
                        focused = nav.isAuxActive(panelTabKeyOf(ReaderPanelPage.Revisions)),
                        hold = nav.kbHold,
                        onHover = { nav.hoverAux(panelTabKeyOf(ReaderPanelPage.Revisions)) },
                    ) { switchPage(ReaderPanelPage.Revisions) }
                }
                Text("✕", color = p.text, fontSize = 18.sp, modifier = Modifier
                    .padding(10.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .systemHover(
                        active = nav.isAuxActive("close"),
                        shape = RoundedCornerShape(6.dp),
                        hold = nav.kbHold,
                        onHover = { nav.hoverAux("close") },
                    )
                    .focusProperties { canFocus = false }
                    .plainClickable(onClick = onDismiss))
            }
        },
        content = {
            key(session) {
                CompositionLocalProvider(LocalPanelNav provides nav) {
                    when (page) {
                        ReaderPanelPage.Toc -> tocContent()
                        ReaderPanelPage.Bookmarks -> bookmarksContent()
                        ReaderPanelPage.Annotations -> annotationsContent()
                        ReaderPanelPage.Revisions -> revisionsContent()
                    }
                }
            }
        },
    )
}

/** 顶条分段控件的一页：选中系统强调字加粗，未选中灰字；文件管理器等用户层页面复用同一视觉。 */
@Composable
internal fun PageTab(
    label: String,
    selected: Boolean,
    p: Palette,
    focused: Boolean = false,
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        color = if (selected) p.focusAccent else p.muted2,
        fontSize = 15.sp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .systemHover(
                active = focused,
                shape = RoundedCornerShape(6.dp),
                hold = hold,
                onHover = onHover,
            )
            .focusProperties { canFocus = false }
            .plainClickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
    )
}
