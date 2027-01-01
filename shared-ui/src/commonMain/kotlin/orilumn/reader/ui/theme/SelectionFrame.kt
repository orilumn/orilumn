package orilumn.reader.ui.theme

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 选中亮金：比主题强调色更亮，压在封面或书名边缘也一眼能看出。 */
val SelectionGold = Color(0xFFFFC107)

/** 选中遮罩：约 38% 黑，压暗封面/瓦片（网格连同书名），封面与选中金色接近时也能分辨。 */
val SelectedScrim = Color(0x61000000)

/**
 * 选中金框：描边整体画在组件边界之外，不压住封面和书名，只借用相邻的网格间距。
 * 调用方不要在同一个节点上再做边界裁剪，否则外扩的描边会被切掉。
 *
 * @param cornerRadius 组件内容自身的圆角；描边会顺着这个圆角往外扩一圈。
 */
fun Modifier.selectionFrame(
    cornerRadius: Dp,
    color: Color = SelectionGold,
    width: Dp = 3.dp,
): Modifier = outsetRoundFrame(cornerRadius, color, width, outset = 0.dp)

/**
 * 焦点框：描边整体画在组件边界之外，并默认再外扩一圈留白，圆角不会和书名/内容重叠。
 * 调用方不要在同一个节点上做边界裁剪，否则外扩的描边会被切掉。
 */
fun Modifier.focusFrame(
    cornerRadius: Dp,
    color: Color,
    width: Dp = 2.dp,
    outset: Dp = 4.dp,
): Modifier = outsetRoundFrame(cornerRadius, color, width, outset)

private fun Modifier.outsetRoundFrame(
    cornerRadius: Dp,
    color: Color,
    width: Dp,
    outset: Dp,
): Modifier = drawWithContent {
    drawContent()
    val stroke = width.toPx()
    val expand = outset.toPx() + stroke / 2f
    drawRoundRect(
        color = color,
        topLeft = Offset(-expand, -expand),
        size = Size(size.width + expand * 2f, size.height + expand * 2f),
        cornerRadius = CornerRadius(cornerRadius.toPx() + expand),
        style = Stroke(width = stroke),
    )
}
