package orilumn.reader.ui.reader

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import orilumn.reader.ui.LocalPanelFocusVisible
import orilumn.reader.ui.theme.appPalette
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * 面板键盘导航共享状态机：目录与设置共用**同一套**（不是各搞一套）。
 *
 * 模型（与原生菜单同语义）：
 * - [activeIdx]：悬停与键盘共用的唯一高亮行；
 * - [kbHold]：键盘导航期间忽略悬停认领（滚动带过静止光标不抢高亮），鼠标坐标真变即交还；
 * - 移动 = 按方向找下一个有效行（目录的有效 = 未折叠可见，设置的有效 = 非 disabled），
 *   与焦点几何/Tab 序无关（`moveFocus` 在异构 LazyColumn 行间不可靠，已退役）。
 *
 * 条目模型差异由调用方以 lambda 传入（[move]/[resolve] 的 `isValid`、`count`、`stride`，
 * 跟随滚动的 `listPosOf` 映射），本文件只收敛状态 + 扫描 + 滚动 + 悬停四件套。
 */
class PanelNav(
    private val hold: MutableState<Boolean> = mutableStateOf(false),
) {
    var activeIdx: Int? by mutableStateOf(null)

    /**
     * 与行共用同一焦点态的辅助控件键（如设置面板头部返回/关闭、字体页按钮区）：
     * 非 null 时高亮归它，行高亮让位；落行/悬停行即清空。空串表示无辅助焦点。
     */
    var auxKey: String? by mutableStateOf(null)

    /**
     * 侧边抽屉当前页内容登记的入口：头部页签行按 ↓ 进入本页下一层（笔记页是筛选行，
     * 其余页是内容列表）。返回 true 表示焦点已落位；false 时保持头部焦点。
     */
    var enterBelowHeader: (() -> Boolean)? = null

    var kbHold: Boolean
        get() = hold.value
        set(value) { hold.value = value }

    /** 该行当前是否持有唯一高亮。 */
    fun isRowActive(i: Int): Boolean = auxKey == null && activeIdx == i

    /** 辅助控件是否持有唯一高亮。 */
    fun isAuxActive(key: String): Boolean = auxKey == key

    /** 键盘落位：认领高亮并持有（屏蔽悬停）。 */
    fun land(i: Int) {
        activeIdx = i
        auxKey = null
        kbHold = true
    }

    /** 键盘落位到辅助控件（头部按钮/字体页按钮环）。 */
    fun landAux(key: String) {
        auxKey = key
        kbHold = true
    }

    /** 悬停认领：只挪高亮，不持有。 */
    fun hoverAt(i: Int) {
        activeIdx = i
        auxKey = null
    }

    /** 悬停认领辅助控件。 */
    fun hoverAux(key: String) {
        auxKey = key
    }

    /** 回到行焦点（清掉辅助控件抢占，保留 activeIdx 记忆）。 */
    fun clearAux() {
        auxKey = null
    }

    /** 鼠标真动：交还悬停。 */
    fun releaseHold() {
        kbHold = false
    }

    /**
     * 从当前高亮按 [dir]（±1）走 [stride] 步找下一个有效行，落位并回调（调用方做跟随滚动）。
     * 无高亮（null）时不动作，由调用方决定初始落点（目录落当前章，设置落首行）。
     */
    fun move(
        dir: Int,
        stride: Int = 1,
        count: Int,
        isValid: (Int) -> Boolean,
        lo: Int = 0,
        wrap: Boolean = false,
        onLand: (Int) -> Unit = {},
    ) {
        val a = activeIdx ?: return
        resolve(a, dir, stride, count, isValid, lo, wrap)?.let { land(it); onLand(it) }
    }

    companion object {
        /**
         * 从 [start]（已含步进的目标位）按 [dir] 扫描到 [lo, count) 内第一个有效行。
         * [wrap] 为 true 时越界回到另一端继续找；否则越界/无有效行回 null（调用方保持原高亮）。
         */
        fun resolveFrom(
            start: Int,
            dir: Int,
            count: Int,
            isValid: (Int) -> Boolean,
            lo: Int = 0,
            wrap: Boolean = false,
        ): Int? {
            if (count <= lo) return null
            if (!wrap) {
                var i = start.coerceIn(lo, count - 1)
                while (i in lo until count) {
                    if (isValid(i)) return i
                    i += dir
                }
                return null
            }
            val span = count - lo
            var i = ((start - lo) % span + span) % span + lo
            var steps = 0
            while (steps < span) {
                if (isValid(i)) return i
                i += dir
                if (i >= count) i = lo else if (i < lo) i = count - 1
                steps++
            }
            return null
        }

        /** 从 [from] 出发先走 [stride] 步，再按 [dir] 扫描（[move] 的步进版）。 */
        fun resolve(
            from: Int,
            dir: Int,
            stride: Int,
            count: Int,
            isValid: (Int) -> Boolean,
            lo: Int = 0,
            wrap: Boolean = false,
        ): Int? = resolveFrom(from + dir * stride, dir, count, isValid, lo, wrap)
    }
}

/**
 * 行悬停认领（目录/设置共用）：悬停即把 [PanelNav.activeIdx] 挪过来；
 * 键盘持有期间忽略（滚动带过静止光标不算鼠标移动）。
 */
@Composable
fun Modifier.panelHover(nav: PanelNav, index: Int): Modifier {
    val src = remember { MutableInteractionSource() }
    val hovered by src.collectIsHoveredAsState()
    // index 也必须进 key：折叠/展开让列表行号整体移位时，静止光标下的同一行要按新下标认领，
    // 否则 activeIdx 还停在旧下标，空格会去折叠/展开现在占着那个下标的那一行。
    LaunchedEffect(hovered, index, nav.kbHold) { if (hovered && !nav.kbHold) nav.hoverAt(index) }
    return this.hoverable(src)
}

/**
 * 原生菜单滚动策略（目录/设置共用）：目标在窗内只走高亮不动列表，越界才滚——
 * 向下越界落视口底部，向上越界落顶部。只用 `scrollToItem(i)`，不用 `scrollOffset`
 *（实测它不是"距视口顶偏移"，见目录面板记录）。
 */
fun CoroutineScope.ensureListVisible(listState: LazyListState, pos: Int, dir: Int) {
    // 用户层对称性修正：向下必须保证目标行在底部完整可见（与向上落顶部完整行对称）。
    // 旧实现按"含半可见即不滚 + 落点=pos-size+1"，均匀行下目标恒为底部半行，
    // 按住下箭头高亮逐渐滑出可视区。现按完整可见判定，向下多留一行缓冲。
    val info = listState.layoutInfo
    val vis = info.visibleItemsInfo
    if (vis.isEmpty()) {
        launch { runCatching { listState.scrollToItem(pos) } }
        return
    }
    val item = vis.firstOrNull { it.index == pos }
    if (item != null) {
        val fullyVisible = item.offset >= info.viewportStartOffset &&
            item.offset + item.size <= info.viewportEndOffset
        if (fullyVisible) return
        if (dir > 0) {
            val first = vis.first().index + 1
            launch { runCatching { listState.scrollToItem(first) } }
        } else {
            launch { runCatching { listState.scrollToItem(pos) } }
        }
        return
    }
    val first = if (dir > 0) (pos - vis.size + 2).coerceIn(0, pos) else pos
    launch { runCatching { listState.scrollToItem(first) } }
}

/**
 * 面板整页翻页落点：下翻焦点落到下一页首行并从它起排；上翻焦点落到上一页末行，
 * 视口再往前退一页（与下翻对称）。[visibleIndices] 是当前可见行下标（乱序/越界容忍）。
 */
internal data class PanelPageTarget(val focus: Int, val top: Int)

/** 按可见行算整页翻页落点（纯逻辑，便于单测）。 */
internal fun panelPageTarget(visibleIndices: List<Int>, count: Int, dir: Int): PanelPageTarget? {
    if (count <= 0 || dir == 0) return null
    val vis = visibleIndices.filter { it in 0 until count }
    if (vis.isEmpty()) return null
    val first = vis.minOrNull() ?: return null
    val last = vis.maxOrNull() ?: return null
    return if (dir > 0) {
        val focus = (last + 1).coerceAtMost(count - 1)
        PanelPageTarget(focus, focus)
    } else {
        val focus = (first - 1).coerceAtLeast(0)
        val page = vis.size.coerceAtLeast(1)
        val top = (focus - page + 1).coerceAtLeast(0)
        PanelPageTarget(focus, top)
    }
}

/** 面板整页翻页连发节流（桌面按住 PgUp/PgDn 会连发，一次按压只认一次）。 */
internal class PanelPageThrottle(
    private val interval: Duration = 300.milliseconds,
) {
    private var last: TimeMark? = null

    fun take(): Boolean {
        val prev = last
        if (prev != null && prev.elapsedNow() < interval) return false
        last = TimeSource.Monotonic.markNow()
        return true
    }
}

/**
 * 跳到翻页落点（目录 / 书签 / 笔记 / 修订清单共用，与设置字体页同一套口径）：
 * 先滚到视口首行，焦点行不在顶时再保证它完整可见（上翻取末行、行高不等时不被裁掉）。
 */
internal fun CoroutineScope.jumpPanelTo(
    listState: LazyListState,
    nav: PanelNav,
    focus: Int,
    top: Int,
) {
    nav.land(focus)
    launch {
        runCatching {
            listState.scrollToItem(top)
            if (focus != top) {
                val info = listState.layoutInfo
                val item = info.visibleItemsInfo.firstOrNull { it.index == focus }
                if (item != null) {
                    val overflow = item.offset + item.size - info.viewportEndOffset
                    if (overflow > 0) listState.scrollBy(overflow.toFloat())
                } else {
                    listState.scrollToItem(focus)
                }
            }
        }
    }
}

/** 清单整页翻页：读当前可见行，算落点并节流，供四个清单面板共用。 */
internal fun CoroutineScope.pagePanelList(
    listState: LazyListState,
    nav: PanelNav,
    count: Int,
    dir: Int,
    throttle: PanelPageThrottle,
) {
    if (count <= 0) return
    val visible = listState.layoutInfo.visibleItemsInfo.map { it.index }
    val target = panelPageTarget(visible, count, dir) ?: return
    if (!throttle.take()) return
    jumpPanelTo(listState, nav, target.focus, target.top)
}

/**
 * 鼠标坐标真变即交还悬停（目录/设置共用；过滤 relayout 合成事件——官方明示 relayout
 * 会发同坐标 synthetic Move，滚动带过静止光标不抢高亮）。
 */
internal fun Modifier.clearKbHoldOnMove(onMove: () -> Unit): Modifier = this.pointerInput(Unit) {
    var last: androidx.compose.ui.geometry.Offset? = null
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent()
            if (e.type == PointerEventType.Move) {
                val pos = e.changes.firstOrNull()?.position
                if (pos != null && pos != last) onMove()
                last = pos
            }
        }
    }
}

/**
 * 无 Material 涟漪/悬停层的点按（用户层·共享）：鼠标悬停统一走 [systemHover] 或 [PanelNav]，
 * 不再让框架默认浅灰悬停叠出第二套焦点。
 */
@Composable
fun Modifier.plainClickable(
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier {
    val src = remember { MutableInteractionSource() }
    return this.clickable(
        interactionSource = src,
        indication = null,
        enabled = enabled,
        onClick = onClick,
    )
}

/** [plainClickable] 的长按版（书架书目、远程书库与条目共用）。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.plainCombinedClickable(
    enabled: Boolean = true,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
): Modifier {
    val src = remember { MutableInteractionSource() }
    return this.combinedClickable(
        interactionSource = src,
        indication = null,
        enabled = enabled,
        onLongClick = onLongClick,
        onClick = onClick,
    )
}

/**
 * 鼠标悬停与键盘焦点共用的系统高亮底：激活（[active] 或悬停）时铺 [appPalette] 的 pressed，
 * 否则回到 [rest] 底色；[enabled] 为 false 时不接悬停、只保留 [active] 的既有底色。
 */
@Composable
fun Modifier.systemHover(
    active: Boolean,
    shape: Shape = RectangleShape,
    rest: Color = Color.Transparent,
    enabled: Boolean = true,
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
    hoverKey: Any? = null,
    onHoverChange: ((Boolean) -> Unit)? = null,
    pressed: Boolean = false,
): Modifier {
    val app = appPalette()
    val src = remember { MutableInteractionSource() }
    val hovered by src.collectIsHoveredAsState()
    val claim by rememberUpdatedState(onHover)
    val hoverChange by rememberUpdatedState(onHoverChange)
    // 传入 onHover 即统一焦点模式：悬停只认领外部焦点，底色只由 active 决定；
    // 未传的纯鼠标控件（无键盘焦点系统）才自己吃这一层悬停底色。
    val unified = onHover != null
    val focusVisible = LocalPanelFocusVisible.current
    val highlighted = (active && focusVisible) ||
        (enabled && hovered && !unified && focusVisible) ||
        (pressed && enabled)
    LaunchedEffect(hovered) { hoverChange?.invoke(enabled && hovered) }
    LaunchedEffect(hovered, hold, hoverKey, enabled, unified) {
        if (enabled && hovered && !hold && unified) claim?.invoke()
    }
    return this
        .then(if (enabled) Modifier.hoverable(src) else Modifier)
        .background(if (highlighted) app.pressed else rest, shape)
}

/**
 * 覆盖在内容之上的系统高亮蒙层：用于封面/瓦片这类底色会被内容盖住的卡片，
 * 鼠标悬停与键盘焦点同样显示一层系统高亮色（按 [shape] 裁剪），[active] 为键盘焦点/选中态。
 */
@Composable
fun Modifier.systemHoverTint(
    active: Boolean,
    shape: Shape = RectangleShape,
    enabled: Boolean = true,
    alpha: Float = 0.45f,
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
    hoverKey: Any? = null,
    onHoverChange: ((Boolean) -> Unit)? = null,
): Modifier {
    val app = appPalette()
    val src = remember { MutableInteractionSource() }
    val hovered by src.collectIsHoveredAsState()
    val claim by rememberUpdatedState(onHover)
    val hoverChange by rememberUpdatedState(onHoverChange)
    val unified = onHover != null
    val focusVisible = LocalPanelFocusVisible.current
    val highlighted = (active && focusVisible) ||
        (enabled && hovered && !unified && focusVisible)
    LaunchedEffect(hovered) { hoverChange?.invoke(enabled && hovered) }
    LaunchedEffect(hovered, hold, hoverKey, enabled, unified) {
        if (enabled && hovered && !hold && unified) claim?.invoke()
    }
    return this
        .then(if (enabled) Modifier.hoverable(src) else Modifier)
        .drawWithContent {
            drawContent()
            if (highlighted) {
                drawOutline(
                    shape.createOutline(size, layoutDirection, this),
                    app.pressed.copy(alpha = alpha),
                )
            }
        }
}

/** 只做悬停认领、不画底色的统一焦点修饰：底色常由外层统一画（如整行/圆角卡片）。 */
@Composable
fun Modifier.focusHover(
    enabled: Boolean = true,
    hold: Boolean = false,
    hoverKey: Any? = null,
    onHover: () -> Unit,
): Modifier {
    val src = remember { MutableInteractionSource() }
    val hovered by src.collectIsHoveredAsState()
    val claim by rememberUpdatedState(onHover)
    LaunchedEffect(hovered, hold, hoverKey, enabled) {
        if (enabled && hovered && !hold) claim()
    }
    return this.then(if (enabled) Modifier.hoverable(src) else Modifier)
}

/**
 * 侧边抽屉头部（页签 / 关闭）与列表体共用的焦点状态：由 ReaderSidePanel 提供，
 * 列表体取它而不是各自新建 PanelNav，于是悬停页签与键盘落行争的是同一个唯一高亮。
 */
internal val LocalPanelNav = compositionLocalOf<PanelNav?> { null }

/** 内容面板向共用 [PanelNav] 登记「头部按 ↓ 进入本页下一层」的入口，随组合更新/释放。 */
@Composable
internal fun rememberPanelEnterBelowHeader(nav: PanelNav, handler: () -> Boolean) {
    val latest by rememberUpdatedState(handler)
    DisposableEffect(nav) {
        val registered: () -> Boolean = { latest() }
        nav.enterBelowHeader = registered
        onDispose {
            if (nav.enterBelowHeader === registered) nav.enterBelowHeader = null
        }
    }
}

/**
 * 设置面板焦点画法（用户层·共享 UI）：只铺主题色底（[appPalette] 的 pressed），
 * 不套描边；整行默认直角，本身带圆角的按钮传自己的 [shape]。
 * [active] 为小键盘/悬停共用的焦点态；未激活或设备无键盘时不画任何东西。
 */
@Composable
internal fun Modifier.panelFocus(
    active: Boolean,
    shape: Shape = RectangleShape,
): Modifier {
    val app = appPalette()
    val show = active && LocalPanelFocusVisible.current
    return this.background(if (show) app.pressed else Color.Transparent, shape)
}
