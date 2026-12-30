package orilumn.reader.ui.reader

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * 面板滚动条（用户层）：目录 / 书签 / 笔记 / 修订四个清单共用。
 *
 * 平台口径两分（用户定口 2026-12-30）：
 * - 安卓：内容超过一页就常显（读者始终知道清单能滚）；
 * - 桌面：只在滚动时显示，停手片刻后淡出（平时隐藏，不占清单右缘）。
 *
 * 清单是懒列表，总高度不直接可得：可滚长度按「可见行平均高 × 总行数」估算，
 * 滚动量按「首个可见行号 × 平均高 + 它的行内偏移」估算。估算只影响滑块的位置与
 * 长短，对指示器足够；滚动物理本身仍归 LazyColumn。
 */
@Composable
internal fun PanelScrollbar(
    listState: LazyListState,
    itemCount: Int,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val overflow = listState.canScrollForward || listState.canScrollBackward
    // 桌面口径：只在滚动期间显示。安卓上这个 effect 直接退出（常显只看 overflow）。
    var transientShown by remember { mutableStateOf(false) }
    LaunchedEffect(listState.isScrollInProgress) {
        if (!panelScrollbarHideWhenIdle) return@LaunchedEffect
        if (listState.isScrollInProgress) {
            transientShown = true
        } else {
            delay(ScrollbarFadeOutMs)
            transientShown = false
        }
    }
    val shown = overflow && (!panelScrollbarHideWhenIdle || transientShown)
    val alpha by animateFloatAsState(
        targetValue = if (shown && itemCount > 0) 1f else 0f,
        animationSpec = tween(180),
        label = "panelScrollbar",
    )
    if (alpha <= 0f) return
    val minThumb = with(LocalDensity.current) { ScrollbarMinThumb.toPx() }
    Canvas(modifier = modifier.fillMaxHeight().width(ScrollbarBarWidth)) {
        val visible = listState.layoutInfo.visibleItemsInfo
        if (visible.isEmpty() || itemCount <= 0) return@Canvas
        val viewport = listState.layoutInfo.viewportSize.height.toFloat()
        if (viewport <= 0f) return@Canvas
        // 总高估算：可见行平均高 × 总行数（行高不齐时取可见窗口的平均，指示器口径）。
        val avg = visible.sumOf { it.size.toDouble() } / visible.size
        val total = (avg * itemCount).toFloat()
        if (total <= viewport) return@Canvas
        val maxScroll = total - viewport
        val scrolled = (listState.firstVisibleItemIndex * avg + listState.firstVisibleItemScrollOffset)
            .toFloat()
            .coerceIn(0f, maxScroll)
        val thumbH = (viewport * viewport / total).coerceAtLeast(minThumb).coerceAtMost(viewport)
        val thumbTop = (viewport - thumbH) * (scrolled / maxScroll)
        drawRoundRect(
            color = color.copy(alpha = color.alpha * alpha),
            topLeft = Offset(0f, thumbTop),
            size = Size(size.width, thumbH),
            cornerRadius = CornerRadius(size.width / 2f, size.width / 2f),
        )
    }
}

/** 滚动条滑块宽与最短长度：细但看得住，与系统细滚动条同量级。 */
private val ScrollbarBarWidth = 3.dp
private val ScrollbarMinThumb = 24.dp

/** 桌面滚动停止后等多久淡出滚动条（毫秒）。 */
private const val ScrollbarFadeOutMs = 600L

/**
 * 面板滚动条是否空闲即隐藏：桌面 true（滚动时才显示，平时隐藏），安卓 false
 * （内容超页常显）。平台口径差放平台源集，不散落在组件里判断。
 */
internal expect val panelScrollbarHideWhenIdle: Boolean
