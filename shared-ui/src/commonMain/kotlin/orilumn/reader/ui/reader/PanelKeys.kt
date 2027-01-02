package orilumn.reader.ui.reader

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type

/**
 * 面板按键路由（目录/设置共享的按键语言：Esc 关闭·回退，↑↓ 移动，Enter 选中，空格折叠/展开，←→ 调值/网格内移动）。
 *
 * 只收敛**路由**；移动状态机是另一处共享——[PanelNav]（PanelNav.kt，目录/设置共用同一套：
 * activeIdx 共享高亮 + kbHold 悬停仲裁 + 按方向找有效行 + 跟随滚动 + 悬停认领）。
 * 两面板的差异只在条目模型（目录：折叠可见性；设置：disabled + 网格跨步 + 滑块调值），
 * 以 lambda 传入共享原语，不各写一套。
 * 用 [onPreviewKeyEvent] 而非冒泡阶段：鼠标点过面板内的可点击行/三角后，Compose 会把焦点
 * 落到那个 clickable 上，冒泡阶段空格会先触发它（例如把刚点过的旧卷再折叠/展开一次），
 * 面板自己的按键路由收不到；预览阶段由面板容器先截获，保证空格/方向键始终作用于高亮行。
 */
fun Modifier.panelKeyEvents(
    onUp: () -> Unit,
    onDown: () -> Unit,
    onEnter: () -> Unit,
    onEscape: () -> Unit,
    onLeft: () -> Unit = {},
    onRight: () -> Unit = {},
    onTab: () -> Unit = {},
    onPgUp: () -> Unit = {},
    onPgDn: () -> Unit = {},
    onHome: () -> Unit = {},
    onEnd: () -> Unit = {},
    onSpace: (() -> Unit)? = null,
    /** 任一按键被面板接管时回调（面板借此置 kbHold，屏蔽静止悬停抢占）。 */
    onKeyHandled: () -> Unit = {},
): Modifier = this.onPreviewKeyEvent { event ->
    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
    val handled = when (event.key) {
        Key.Escape -> { onEscape(); true }
        Key.DirectionUp -> { onUp(); true }
        Key.DirectionDown -> { onDown(); true }
        Key.DirectionLeft -> { onLeft(); true }
        Key.DirectionRight -> { onRight(); true }
        Key.Enter, Key.NumPadEnter -> { onEnter(); true }
        Key.Spacebar -> if (onSpace != null) { onSpace(); true } else false
        Key.Tab -> { onTab(); true }
        Key.PageUp -> { onPgUp(); true }
        Key.PageDown -> { onPgDn(); true }
        Key.MoveHome -> { onHome(); true }
        Key.MoveEnd -> { onEnd(); true }
        else -> false
    }
    if (handled) onKeyHandled()
    handled
}
