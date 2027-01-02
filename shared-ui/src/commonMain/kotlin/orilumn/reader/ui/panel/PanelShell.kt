package orilumn.reader.ui.panel

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import orilumn.reader.io.Logger
import orilumn.reader.ui.icons.AppIcons
import orilumn.reader.ui.reader.PanelAccent
import orilumn.reader.ui.reader.PanelMut
import orilumn.reader.ui.reader.PanelNav
import orilumn.reader.ui.reader.Palette
import orilumn.reader.ui.reader.panelFocus
import orilumn.reader.ui.reader.panelHover
import orilumn.reader.ui.reader.plainClickable
import orilumn.reader.ui.reader.systemHover
import orilumn.reader.ui.theme.UiScrimAlpha
import orilumn.reader.ui.theme.uiScrimColor

/** Panel slide and mask dim/lighten share this duration so they stay synchronized. */
private const val PanelAnimMs = 280

/**
 * 抽屉外壳（用户层·共享 UI）：阅读设置、书架设置与阅读左侧清单共用同一套形态与动画。
 *
 * 责任边界：本壳只管遮罩、滑入滑出、宽度、承载区与统一的头部/分隔线；遮罩深浅由调用方给
 * （阅读面板传夜间模式，书架设置传界面配色），壳自己不判断该用哪种规则。停靠边由
 * [drawerFromStart] 决定（默认右侧设置面板，左侧清单传 true），内部行的业务（导航、提交、
 * 子页栈）由调用方通过 [header] / [content] 提供。
 */
@Composable
fun PanelDrawer(
    visible: Boolean,
    onDismiss: () -> Unit,
    /** 抽屉已挂载且可见时调用（打开生效的那一帧）。打开面板取键盘焦点放这里：
     *  承载焦点目标的抽屉列（[drawerModifier] 挂的那根）要等挂载后才组合，
     *  早于挂载的 requestFocus 是静默空操作——焦点落空，面板按键全部无人接收。 */
    onShown: () -> Unit = {},
    backgroundColor: Color,
    dividerColor: Color,
    /** 被遮背景是不是暗的：true 得浅色遮罩，false 得深色遮罩。 */
    scrimDarkBackground: Boolean,
    /** true = 左侧清单抽屉，false = 右侧设置抽屉（默认）。 */
    drawerFromStart: Boolean = false,
    drawerModifier: Modifier = Modifier,
    header: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val scrimColor = uiScrimColor(scrimDarkBackground)
    val slide = remember { Animatable(1f) }            // 1 = off-screen, 0 = docked
    var mounted by remember { mutableStateOf(false) } // content composed only while shown
    var maskOn by remember { mutableStateOf(false) }
    val maskAlpha by animateFloatAsState(if (maskOn) 1f else 0f,
        tween(PanelAnimMs, easing = FastOutSlowInEasing), label = "panelMask")

    LaunchedEffect(visible) {
        if (visible) {
            // 先钉在屏幕外再挂载：目录这类首帧较重的列表合成时，抽屉还在屏外。
            slide.snapTo(1f)
            mounted = true
        } else {
            maskOn = false
            slide.animateTo(1f, tween(PanelAnimMs, easing = FastOutSlowInEasing))
            delay((PanelAnimMs + 20).toLong())
            mounted = false
        }
    }
    // 滑入必须等内容挂载、且在屏幕外排完一帧后再起：目录这类首帧较重的列表若和动画同帧合成，
    // 会吃掉大半时长，弹出速度就和设置面板不一样。两者统一等这一帧过去再同拍起滑入和遮罩。
    // 取焦点（onShown）在这一帧同步先给：焦点目标此时已随挂载组合完毕，不必等滑入动画。
    LaunchedEffect(mounted, visible) {
        if (mounted && visible) {
            onShown()
            withFrameNanos { }
            maskOn = true
            slide.animateTo(0f, tween(PanelAnimMs, easing = FastOutSlowInEasing))
        }
    }

    if (!mounted) return
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val drawerWidth = if (maxWidth < 600.dp) maxWidth * 0.85f else 360.dp
        val drawerPx = remember(drawerWidth, density) { with(density) { drawerWidth.toPx() } }
        val drawerEdge = if (drawerFromStart) Alignment.TopStart else Alignment.TopEnd
        val drawerOffsetX = (if (drawerFromStart) -slide.value else slide.value) * drawerPx
        Box(modifier = Modifier.fillMaxSize()) {
            // 退场动画中（mounted 但 !visible）遮罩立即停止拦截：否则关闭后 300ms 内的点按
            // 被退场中的遮罩吃掉（"关面板后点左侧没反应"），还顺带触发第二次全书重排。
            //
            // 透明度直接画进矩形，不用 `Modifier.alpha`：后者会为整块遮罩开一层离屏合成层，
            // 全屏 5K 下每帧都要重分配并合成一整屏（≈5000×2800 像素），滑入 280ms 里掉帧明显。
            // `drawBehind` 只重画填充色，且透明度在绘制阶段读取，连重组都省了。
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawBehind { drawRect(scrimColor.copy(alpha = UiScrimAlpha * maskAlpha)) }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() }, indication = null,
                        enabled = visible,
                        onClick = {
                            Logger.d("Orilumn.TAP", "panel-mask tap → dismiss")
                            onDismiss()
                        },
                    ),
            )
            Column(
                modifier = Modifier
                    .align(drawerEdge)
                    .offset { IntOffset(drawerOffsetX.roundToInt(), 0) }
                    .width(drawerWidth)
                    .fillMaxHeight()
                    .background(backgroundColor)
                    .then(drawerModifier)
                    // 仅面板可见时消费点按：退场中已滑出屏幕，抽屉外侧触摸不再被它占住。
                    .pointerInput(visible) { if (visible) detectTapGestures(onTap = {}) },
            ) {
                header()
                PanelHLine(dividerColor, modifier = Modifier.fillMaxWidth())
                Box(modifier = Modifier.weight(1f)) { content() }
            }
        }
    }
}

/** 面板统一 1dp 分隔线（阅读设置与书架设置共用）。 */
@Composable
fun PanelHLine(color: Color, modifier: Modifier = Modifier) {
    Box(modifier = modifier.height(1.dp).background(color))
}

/**
 * 面板统一头部（52dp、居中标题、左侧返回、右侧 ✕）——两套设置面板同一副骨架。
 *
 * [backActive] / [closeActive] 只用于字体页键盘按钮环的焦点高亮；普通面板保持 false。
 */
@Composable
fun PanelHeader(
    title: String,
    p: Palette,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    backActive: Boolean = false,
    closeActive: Boolean = false,
    hold: Boolean = false,
    onBackHover: (() -> Unit)? = null,
    onCloseHover: (() -> Unit)? = null,
    /** 传入后头部返回/关闭与行共用同一焦点态（auxKey）：悬停认领、键盘落位同源。 */
    nav: PanelNav? = null,
) {
    val showBack = backActive || nav?.isAuxActive("back") == true
    val showClose = closeActive || nav?.isAuxActive("close") == true
    val held = hold || nav?.kbHold == true
    val claimBack = onBackHover ?: nav?.let { { it.hoverAux("back") } }
    val claimClose = onCloseHover ?: nav?.let { { it.hoverAux("close") } }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .padding(horizontal = 8.dp)
            .background(p.bg),
    ) {
        if (onBack != null) {
            // Larger tap target so the back tap is never missed and doesn't fall through to the close layer.
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .size(46.dp)
                    .systemHover(showBack, RoundedCornerShape(6.dp), hold = held, onHover = claimBack)
                    .focusProperties { canFocus = false }
                    .plainClickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Text("‹", color = p.text, fontSize = 20.sp)
            }
        }
        Text(
            title,
            color = p.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.align(Alignment.Center),
        )
        Text(
            "✕", color = p.text, fontSize = 18.sp,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(10.dp)
                .systemHover(showClose, RoundedCornerShape(6.dp), hold = held, onHover = claimClose)
                .focusProperties { canFocus = false }
                .plainClickable(onClick = onClose),
        )
    }
}

/** 面板通用下钻行（阅读设置与书架设置共用同一行视觉与导航反馈）。 */
@Composable
fun SetRow(
    label: String,
    value: String? = null,
    onTap: () -> Unit,
    p: Palette,
    enabled: Boolean = true,
    nav: PanelNav,
    index: Int,
) {
    val clickSrc = remember { MutableInteractionSource() }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .panelFocus(enabled && nav.isRowActive(index))
                .alpha(if (enabled) 1f else 0.45f)
                .clickable(enabled = enabled, interactionSource = clickSrc, indication = null, onClick = onTap)
                .then(if (enabled) Modifier.panelHover(nav, index) else Modifier)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = p.text, fontSize = 15.sp, modifier = Modifier.weight(1f))
            if (value != null) {
                Text(value, color = p.muted2, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 150.dp).padding(end = 4.dp))
            }
            Icon(
                AppIcons.ChevronRight,
                contentDescription = null,
                tint = p.chevron,
                modifier = Modifier.size(18.dp),
            )
        }
        PanelHLine(p.borderSoft, modifier = Modifier.padding(start = 16.dp, end = 16.dp))
    }
}

/** 面板通用单选行（阅读设置的翻页模式页与书架的颜色主题页共用）。 */
@Composable
fun ThemeOpt(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    p: Palette,
    nav: PanelNav,
    index: Int,
) {
    val clickSrc = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .panelFocus(nav.isRowActive(index))
            .clickable(onClick = onClick, interactionSource = clickSrc, indication = null)
            .panelHover(nav, index).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 15.sp, color = if (selected) PanelAccent else PanelMut,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
    }
}

/** 面板通用开关行（书架设置等复用阅读设置那套视觉，不另画一套）。 */
@Composable
fun SetSwitch(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    p: Palette,
    enabled: Boolean = true,
    nav: PanelNav,
    index: Int,
    subtitle: String? = null,
) {
    val clickSrc = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .panelFocus(enabled && nav.isRowActive(index))
            .alpha(if (enabled) 1f else 0.45f)
            .clickable(enabled = enabled, interactionSource = clickSrc, indication = null) { onChange(!checked) }
            .then(if (enabled) Modifier.panelHover(nav, index) else Modifier)
            .padding(start = 16.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = p.text, fontSize = 15.sp)
            if (subtitle != null) {
                Text(subtitle, color = p.muted2, fontSize = 12.sp)
            }
        }
        orilumn.reader.ui.reader.UiSwitch(checked = checked && enabled, p = p)
    }
}
