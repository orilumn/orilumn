package orilumn.reader.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import orilumn.reader.ui.LocalPanelFocusVisible
import orilumn.reader.ui.reader.clearKbHoldOnMove
import orilumn.reader.ui.theme.AppPalette
import orilumn.reader.ui.theme.appPalette

/**
 * 对话框键盘焦点（用户层·共享 UI）：所有对话框共用同一套焦点底座。
 *
 * 焦点不落在具体按钮上，而是由对话框根节点持焦并按 [activeIndex] 画系统高亮底色
 * （[appPalette] 的 pressed），与设置面板/书架焦点同一口径：
 * - 方向键 / Tab 在当前对话框的控件间循环移动；
 * - Enter / 空格触发当前控件；
 * - Esc 等同关闭对话框；
 * - 禁用项不参与循环（调用方在移动校验里排除）。
 * 文本输入框仍用自身焦点收字；根节点在预览阶段先接键，只截走导航键，不挡输入。
 */
@Stable
internal class DialogKeyState {
    internal val focusRequester = FocusRequester()

    var activeIndex: Int by mutableStateOf(0)

    /** 键盘导航期间屏蔽静止悬停的抢占，鼠标真实移动即交还；新弹窗初始即持有，避免静止光标抢默认项。 */
    var kbHold: Boolean by mutableStateOf(true)

    internal var keyHandler: (KeyEvent) -> Boolean = { false }

    /** 悬停认领：只挪高亮，不持有。 */
    fun hoverAt(index: Int) {
        activeIndex = index
    }

    fun requestFocus() {
        runCatching { focusRequester.requestFocus() }
    }

    /** 按 [delta] 在 [count] 个控件里循环找下一个满足 [isValid] 的下标；找不到保持原位。 */
    fun move(delta: Int, count: Int, isValid: (Int) -> Boolean = { true }) {
        if (count <= 0) return
        var i = activeIndex.coerceIn(0, count - 1)
        repeat(count) {
            i = ((i + delta) % count + count) % count
            if (isValid(i)) {
                activeIndex = i
                kbHold = true
                return
            }
        }
    }

    fun rootModifier(): Modifier = Modifier
        .focusRequester(focusRequester)
        .focusTarget()
        .clearKbHoldOnMove { kbHold = false }
        .onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown) {
                val handled = keyHandler(event)
                if (handled) kbHold = true
                handled
            } else false
        }
}

/**
 * 对话框根节点的键盘捕获状态。控件挂载到对话框窗口可能比组合晚一帧，
 * 取焦失败时逐帧重试几次，避免打开对话框后按方向键无人接。
 */
@Composable
internal fun rememberDialogKeys(
    initialIndex: Int = 0,
    autoFocus: Boolean = true,
): DialogKeyState {
    val state = remember {
        DialogKeyState().apply { activeIndex = initialIndex }
    }
    LaunchedEffect(autoFocus) {
        if (!autoFocus) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { state.focusRequester.requestFocus() }.isSuccess) {
                return@LaunchedEffect
            }
        }
    }
    return state
}

/**
 * 对话框动作按钮（用户层·共享 UI）：替代 Material TextButton，统一焦点/按压背景为系统高亮色，
 * 背景随按钮自身圆角裁剪；不使用 Material 默认焦点描边。
 */
@Composable
internal fun DialogButton(
    onClick: () -> Unit,
    active: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(8.dp),
    p: AppPalette = appPalette(),
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
    content: @Composable BoxScope.(Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hoverSrc = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val hovered by hoverSrc.collectIsHoveredAsState()
    val claim by rememberUpdatedState(onHover)
    LaunchedEffect(hovered, hold, enabled) {
        if (enabled && hovered && !hold) claim?.invoke()
    }
    val focusVisible = LocalPanelFocusVisible.current
    val showFocus = active && focusVisible
    // 传入 onHover 即统一焦点模式，底色只由 active 决定；未传的独立按钮仍可自己回应悬停。
    val activeVisual = enabled && ((showFocus && (onHover == null || active)) || pressed ||
        (hovered && onHover == null && focusVisible))
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 58.dp, minHeight = 40.dp)
            .background(if (activeVisual) p.pressed else Color.Transparent, shape)
            .then(if (enabled) Modifier.hoverable(hoverSrc) else Modifier)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        // 用系统高亮底包住内容；内容可按 activeVisual 调整前景色。
        content(activeVisual)
    }
}

/** 纯文字对话框按钮：沿用原 TextButton 的强调色文字与尺寸。 */
@Composable
internal fun DialogTextButton(
    label: String,
    onClick: () -> Unit,
    active: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(8.dp),
    p: AppPalette = appPalette(),
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
) {
    DialogButton(
        onClick = onClick,
        active = active,
        modifier = modifier,
        enabled = enabled,
        shape = shape,
        p = p,
        hold = hold,
        onHover = onHover,
    ) { highlighted ->
        Text(
            text = label,
            color = when {
                !enabled -> p.placeholderFg
                highlighted -> p.panelFg
                else -> p.accent
            },
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

/**
 * 确认类对话框（覆盖 / 删除等共用）：左侧取消（若有）与右侧确认两个动作按视觉顺序循环，
 * 初始高亮落在左侧取消，避免回车误触危险操作。
 */
@Composable
internal fun ConfirmAlertDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    containerColor: Color,
    contentColor: Color,
    shape: Shape? = null,
    dismissLabel: String = "取消",
    showDismiss: Boolean = true,
) {
    val p = appPalette()
    val count = if (showDismiss) 2 else 1
    val confirmIndex = if (showDismiss) 1 else 0
    val keys = rememberDialogKeys(initialIndex = 0)
    keys.keyHandler = { event ->
        when (event.key) {
            Key.Escape -> {
                onDismiss()
                true
            }
            Key.DirectionLeft, Key.DirectionUp -> {
                if (count > 1) keys.move(-1, count)
                true
            }
            Key.DirectionRight, Key.DirectionDown -> {
                if (count > 1) keys.move(1, count)
                true
            }
            Key.Tab -> {
                if (count > 1) keys.move(if (event.isShiftPressed) -1 else 1, count)
                true
            }
            Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                if (keys.activeIndex == confirmIndex) onConfirm() else onDismiss()
                true
            }
            else -> false
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = keys.rootModifier(),
        containerColor = containerColor,
        titleContentColor = contentColor,
        textContentColor = contentColor,
        shape = shape ?: AlertDialogDefaults.shape,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            DialogTextButton(
                label = confirmLabel,
                onClick = onConfirm,
                active = keys.activeIndex == confirmIndex,
                p = p,
                hold = keys.kbHold,
                onHover = { keys.hoverAt(confirmIndex) },
            )
        },
        dismissButton = if (showDismiss) {
            {
                DialogTextButton(
                    label = dismissLabel,
                    onClick = onDismiss,
                    active = keys.activeIndex == 0,
                    p = p,
                    hold = keys.kbHold,
                    onHover = { keys.hoverAt(0) },
                )
            }
        } else {
            null
        },
    )
}
