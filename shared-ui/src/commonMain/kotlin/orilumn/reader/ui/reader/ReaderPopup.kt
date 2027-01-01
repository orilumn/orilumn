package orilumn.reader.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import orilumn.reader.ui.icons.AppIcons
import kotlin.math.roundToInt

/**
 * 阅读浮窗状态（用户层）：存显示正文、点击处与需要避让的正文行屏幕纵向边界。
 * 弹窗不导航、不保存选区，也不加任何关闭/返回按钮。
 *
 * [lineTop]/[lineBottom] 是点击处正文整行（折叠批注还并上小图标自身）的上下边界
 * （屏幕坐标），用于把卡片放在它上方或下方，不盖住对应正文行。
 * [noteId] 非空表示这是折叠批注的浮窗：右上角多出发编辑与删除两个按钮。
 */
internal data class ReaderPopupState(
    val text: String,
    val anchorX: Float,
    val lineTop: Float,
    val lineBottom: Float,
    val noteId: Long? = null,
)

/**
 * 阅读浮窗（用户层）：脚注注文与折叠批注共用的就近浮层，背景/文字随当前阅读外观
 * （[bgColor]/[fgColor]）。
 *
 * 交互：点击弹窗外部关闭（全屏透明层吞掉这次点按/拖动，不穿透成翻页/链接/切栏），
 * 桌面 Esc 由 [ReaderScreen] 的键盘入口优先拦截关闭。本层本身不画关闭按钮；
 * 折叠批注由 [onEditNote]/[onDeleteNote] 在右上角各放一个编辑 / 删除按钮。
 */
@Composable
internal fun ReaderPopup(
    state: ReaderPopupState,
    bgColor: Color,
    fgColor: Color,
    textStyle: TextStyle,
    maxWidth: Dp,
    maxHeight: Dp,
    onDismiss: () -> Unit,
    onEditNote: (() -> Unit)? = null,
    onDeleteNote: (() -> Unit)? = null,
) {
    val density = LocalDensity.current
    val marginPx = with(density) { 16.dp.toPx() }
    val gapPx = with(density) { 8.dp.toPx() }
    val screenW = with(density) { maxWidth.toPx() }
    val screenH = with(density) { maxHeight.toPx() }
    // 卡片宽度随注文内容收缩（短文字不铺满），最宽 520dp、窄屏两边各留 16dp。
    val cardMaxWidthDp = (maxWidth - 32.dp).coerceAtMost(520.dp).coerceAtLeast(1.dp)
    val cardMinWidthDp = 72.dp.coerceAtMost(cardMaxWidthDp)
    val cardMaxWidthPx = with(density) { cardMaxWidthDp.toPx() }
    val maxCardHeightPx = with(density) {
        (maxHeight * 0.45f).coerceAtLeast(96.dp).coerceAtMost(maxHeight - 32.dp)
            .coerceAtLeast(1.dp)
            .toPx()
    }

    val currentOnDismiss by rememberUpdatedState(onDismiss)
    var cardWidthPx by remember(state) { mutableStateOf(0) }
    var cardHeightPx by remember(state) { mutableStateOf(0) }
    val actualWidthPx = if (cardWidthPx > 0) cardWidthPx.toFloat() else cardMaxWidthPx
    val cardX = if (screenW > actualWidthPx + marginPx * 2f) {
        (state.anchorX - actualWidthPx / 2f).coerceIn(marginPx, screenW - actualWidthPx - marginPx)
    } else {
        ((screenW - actualWidthPx) / 2f).coerceAtLeast(0f)
    }
    // 卡片避开正文行：优先放在行下方，放不下翻到行上方；两侧都放不下时
    // 选空间大的一侧并压缩高度（内部滚动），绝不压住该行正文。
    val belowY = state.lineBottom + gapPx
    val aboveY = state.lineTop - gapPx - cardHeightPx
    val belowRoom = (screenH - marginPx - belowY).coerceAtLeast(0f)
    val aboveRoom = (state.lineTop - gapPx - marginPx).coerceAtLeast(0f)
    val placeBelow = when {
        cardHeightPx <= 0 -> belowRoom >= maxCardHeightPx || belowRoom >= aboveRoom
        cardHeightPx <= belowRoom -> true
        cardHeightPx <= aboveRoom -> false
        else -> belowRoom >= aboveRoom
    }
    val roomPx = (if (placeBelow) belowRoom else aboveRoom).coerceAtLeast(1f)
    val maxCardHeightDp = with(density) { minOf(maxCardHeightPx, roomPx).toDp() }
    val cardY = if (placeBelow) belowY else aboveY
    val hasActions = onEditNote != null || onDeleteNote != null

    Box(
        modifier = Modifier
            .fillMaxSize()
            // 全屏透明层：只接住**卡片外**的按下（卡片自己会消费按下，见下方 Column）。
            // 外部按下/拖动/抬起全部消费掉，不让这次点按穿透成翻页、链接或切栏；
            // 抬手时关闭弹窗（只认没被卡片吃掉的指针）。
            .pointerInput(state) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    down.consume()
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        if (!change.pressed) {
                            currentOnDismiss()
                            break
                        }
                    }
                }
            },
    ) {
        Column(
            modifier = Modifier
                .offset { IntOffset(cardX.roundToInt(), cardY.roundToInt()) }
                .widthIn(min = cardMinWidthDp, max = cardMaxWidthDp)
                .heightIn(max = maxCardHeightDp)
                .shadow(8.dp, RoundedCornerShape(10.dp))
                .clip(RoundedCornerShape(10.dp))
                .background(bgColor)
                .border(1.dp, fgColor.copy(alpha = 0.18f), RoundedCornerShape(10.dp))
                .onSizeChanged {
                    cardWidthPx = it.width
                    cardHeightPx = it.height
                }
                // 卡片空白处自己的按下/移动/抬起：不关弹窗，也不把点击穿透给正文。
                // 只接没被内部按钮或滚动消费的指针；放在 verticalScroll 外层，
                // 内部滚动先处理竖向拖动，它没消费的横向拖动与点按再由这里截住。
                .pointerInput(state) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = true)
                        down.consume()
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            change.consume()
                            if (!change.pressed) break
                        }
                    }
                },
        ) {
            if (hasActions) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 8.dp, top = 4.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onEditNote != null) {
                        PopupIconButton(BarIcons.Edit, "编辑", fgColor, onEditNote)
                    }
                    if (onDeleteNote != null) {
                        PopupIconButton(AppIcons.Delete, "删除", fgColor, onDeleteNote)
                    }
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = 16.dp,
                        end = 16.dp,
                        top = if (hasActions) 0.dp else 12.dp,
                        bottom = 12.dp,
                    ),
            ) {
                Text(
                    text = state.text,
                    color = fgColor,
                    style = textStyle,
                )
            }
        }
    }
}

/** 浮窗右上角的图标按钮：图案与项目内编辑 / 删除图标同源，颜色跟浮窗文字。 */
@Composable
private fun PopupIconButton(
    icon: ImageVector,
    description: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
    }
}
