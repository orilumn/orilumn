package orilumn.reader.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * 脚注弹窗状态（用户层）：只存注文正文、点击处与上标所在行的屏幕坐标。
 * 弹窗不导航、不保存选区，也不加任何关闭/返回按钮。
 *
 * [lineTop]/[lineBottom] 是上标所在整行的上下边界（屏幕坐标），用于把卡片放在该行
 * 上方或下方，不盖住对应正文行。
 */
internal data class FootnotePopupState(
    val text: String,
    val anchorX: Float,
    val anchorY: Float,
    val lineTop: Float,
    val lineBottom: Float,
)

/**
 * 脚注弹窗（用户层）：在点击位置附近就近显示注文，背景/文字随当前阅读外观（[bgColor]/[fgColor]）。
 *
 * 交互只有两条：点击弹窗外部关闭（全屏透明层吞掉这次点按/拖动，不穿透成翻页/链接/切栏），
 * 桌面 Esc 由 [ReaderScreen] 的键盘入口优先拦截关闭。本层本身不画关闭按钮。
 */
@Composable
internal fun FootnotePopup(
    state: FootnotePopupState,
    bgColor: Color,
    fgColor: Color,
    textStyle: TextStyle,
    maxWidth: Dp,
    maxHeight: Dp,
    onDismiss: () -> Unit,
) {
    val density = LocalDensity.current
    val marginPx = with(density) { 16.dp.toPx() }
    val gapPx = with(density) { 8.dp.toPx() }
    val screenW = with(density) { maxWidth.toPx() }
    val screenH = with(density) { maxHeight.toPx() }
    // 卡片宽度随注文内容收缩（短注文不铺满），最宽 520dp、窄屏两边各留 16dp。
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
    // 卡片避开上标所在整行：优先放在行下方，放不下翻到行上方；两侧都放不下时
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
                // 卡片消费自己的按下/移动/抬起：不关弹窗，也不把点击穿透给正文。
                // 放在 verticalScroll 外层：内部滚动先处理竖向拖动，它没消费的横向
                // 拖动与点按再由这里截住。
                .pointerInput(state) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            change.consume()
                            if (!change.pressed) break
                        }
                    }
                }
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text(
                text = state.text,
                color = fgColor,
                style = textStyle,
            )
        }
    }
}
