package orilumn.reader.ui.scrollbar

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 竖向懒清单/懒网格的浮层滚动条（用户层）：目录 / 书签 / 笔记 / 修订面板与书架的网格、列表共用。
 *
 * 安卓与桌面统一口径（用户定口 2027-01-02）：只在滚动时显示，停手片刻后淡出，平时隐藏；
 * 鼠标悬停到滚动条列上露出并加宽滑块——不然空闲隐藏态根本抓不住它；拖动期间保持可见。
 *
 * 滑块可以抓住拖动（用户定口 2026-12-31）：方向跟手（指针往下 = 内容往下），
 * 且滑块与指针 1:1 同行——滚动量按「可滚长度 / 滑块行程」换算，否则滑块行程短、
 * 永远慢鼠标半拍；拖动期间滚动条保持可见。
 *
 * 清单是懒列表/懒网格，总高度不直接可得：可滚长度按「可见行平均高 × 总行数」估算，
 * 滚动量按「首个可见行号 × 平均高 + 它的行内偏移」估算。估算只影响滑块的位置与长短，
 * 对指示器足够；滚动物理本身仍归 LazyColumn / LazyVerticalGrid。
 */
@Composable
internal fun OverlayScrollbar(
    listState: LazyListState,
    itemCount: Int,
    color: Color,
    modifier: Modifier = Modifier,
) {
    OverlayScrollbar(
        isScrollInProgress = listState.isScrollInProgress,
        canScrollForward = listState.canScrollForward,
        canScrollBackward = listState.canScrollBackward,
        itemCount = itemCount,
        color = color,
        modifier = modifier,
        geometry = { minThumb -> listScrollbarGeometry(listState, itemCount, minThumb) },
        onScroll = { delta -> listState.scroll { scrollBy(delta) } },
    )
}

/** 条目数由懒列表自身（`layoutInfo.totalItemsCount`）提供：设置等条目随状态增减的清单用。 */
@Composable
internal fun OverlayScrollbar(
    listState: LazyListState,
    color: Color,
    modifier: Modifier = Modifier,
) {
    OverlayScrollbar(
        isScrollInProgress = listState.isScrollInProgress,
        canScrollForward = listState.canScrollForward,
        canScrollBackward = listState.canScrollBackward,
        itemCount = 1,
        color = color,
        modifier = modifier,
        geometry = { minThumb ->
            listScrollbarGeometry(listState, listState.layoutInfo.totalItemsCount, minThumb)
        },
        onScroll = { delta -> listState.scroll { scrollBy(delta) } },
    )
}

@Composable
internal fun OverlayScrollbar(
    gridState: LazyGridState,
    itemCount: Int,
    color: Color,
    modifier: Modifier = Modifier,
) {
    OverlayScrollbar(
        isScrollInProgress = gridState.isScrollInProgress,
        canScrollForward = gridState.canScrollForward,
        canScrollBackward = gridState.canScrollBackward,
        itemCount = itemCount,
        color = color,
        modifier = modifier,
        geometry = { minThumb -> gridScrollbarGeometry(gridState, itemCount, minThumb) },
        onScroll = { delta -> gridState.scroll { scrollBy(delta) } },
    )
}

/**
 * 普通滚动容器（`verticalScroll`）的浮层滚动条：用于弹层菜单等不能用懒列表的场景
 * （例如 Material DropdownMenu 会向内容请求固有尺寸，LazyColumn 不支持）。
 * ScrollState 自带视口与可滚总长，几何是精确值，不靠行高估算。
 */
@Composable
internal fun OverlayScrollbar(
    scrollState: ScrollState,
    color: Color,
    modifier: Modifier = Modifier,
) {
    OverlayScrollbar(
        isScrollInProgress = scrollState.isScrollInProgress,
        canScrollForward = scrollState.canScrollForward,
        canScrollBackward = scrollState.canScrollBackward,
        itemCount = 1,
        color = color,
        modifier = modifier,
        geometry = { minThumb -> scrollStateScrollbarGeometry(scrollState, minThumb) },
        onScroll = { delta -> scrollState.scrollBy(delta) },
    )
}

@Composable
private fun OverlayScrollbar(
    isScrollInProgress: Boolean,
    canScrollForward: Boolean,
    canScrollBackward: Boolean,
    itemCount: Int,
    color: Color,
    modifier: Modifier,
    geometry: (Float) -> ScrollbarGeom?,
    onScroll: suspend (Float) -> Unit,
) {
    val overflow = canScrollForward || canScrollBackward
    // 只在滚动期间显示：停手片刻后淡出；悬停或拖动期间保持可见。
    var transientShown by remember { mutableStateOf(false) }
    LaunchedEffect(isScrollInProgress) {
        if (isScrollInProgress) {
            transientShown = true
        } else {
            delay(ScrollbarFadeOutMs)
            transientShown = false
        }
    }
    // 悬停认领：空闲隐藏的滚动条靠鼠标移到右缘露出，才抓得住。
    val hoverSrc = remember { MutableInteractionSource() }
    val hovered by hoverSrc.collectIsHoveredAsState()
    var dragging by remember { mutableStateOf(false) }
    val shown = overflow && (transientShown || hovered || dragging)
    val alpha by animateFloatAsState(
        targetValue = if (shown && itemCount > 0) 1f else 0f,
        animationSpec = tween(180),
        label = "overlayScrollbar",
    )
    val scope = rememberCoroutineScope()
    val minThumb = with(LocalDensity.current) { ScrollbarMinThumb.toPx() }
    // 手势协程不随重组重启，几何/滚动回调要用最新的一份（书目数量、滚动状态都会变）。
    val currentGeometry by rememberUpdatedState(geometry)
    val currentOnScroll by rememberUpdatedState(onScroll)
    val currentMinThumb by rememberUpdatedState(minThumb)
    // 悬停或拖动时滑块加宽（用户定口 2026-12-31）：移上去变宽才抓得住、看得住；
    // 安卓拖动同理。常显态不悬停时保持细条。
    val thumbW by animateDpAsState(
        targetValue = if (hovered || dragging) ScrollbarThumbHoverWidth else ScrollbarThumbWidth,
        animationSpec = tween(120),
        label = "overlayScrollbarThumb",
    )
    // 命中列比视觉滑块宽：细条看得清、也抓得住。列常驻（哪怕 alpha 为 0），
    // 悬停与拖动才进得来；空闲态只不画，不拦列表以外的手势。
    Canvas(
        modifier = modifier
            .fillMaxHeight()
            .width(ScrollbarHitWidth)
            .hoverable(hoverSrc)
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                ) { change, dragAmount ->
                    change.consume()
                    // 跟手且 1:1：滑块行程（视口 − 滑块高）比可滚长度短，滚动量 =
                    // 指针位移 × (可滚长度 / 滑块行程)，否则滑块永远慢鼠标半拍；
                    // 方向与指针位移同向（真机定口 2026-12-31：反号会感觉方向反了）。
                    val g = currentGeometry(currentMinThumb)
                    if (g != null && g.travel > 0f) {
                        scope.launch {
                            currentOnScroll(dragAmount.y * (g.maxScroll / g.travel))
                        }
                    }
                }
            },
    ) {
        val g = currentGeometry(minThumb) ?: return@Canvas
        if (alpha <= 0f) return@Canvas
        val thumbTop = (g.viewport - g.thumbH) * (g.scrolled / g.maxScroll)
        val thumbWpx = thumbW.toPx()
        drawRoundRect(
            color = color.copy(alpha = color.alpha * alpha),
            topLeft = Offset(size.width - thumbWpx, thumbTop),
            size = Size(thumbWpx, g.thumbH),
            cornerRadius = CornerRadius(thumbWpx / 2f, thumbWpx / 2f),
        )
    }
}

/** 懒列表滚动条几何一帧（px）：视口高、可滚长度、滑块高、当前滚动量。 */
private fun listScrollbarGeometry(
    listState: LazyListState,
    itemCount: Int,
    minThumb: Float,
): ScrollbarGeom? {
    val visible = listState.layoutInfo.visibleItemsInfo
    if (visible.isEmpty() || itemCount <= 0) return null
    val viewport = listState.layoutInfo.viewportSize.height.toFloat()
    if (viewport <= 0f) return null
    val avg = visible.sumOf { it.size.toDouble() } / visible.size
    val total = (avg * itemCount).toFloat()
    if (total <= viewport) return null
    val maxScroll = total - viewport
    val thumbH = (viewport * viewport / total).coerceAtLeast(minThumb).coerceAtMost(viewport)
    val scrolled = (listState.firstVisibleItemIndex * avg + listState.firstVisibleItemScrollOffset)
        .toFloat()
        .coerceIn(0f, maxScroll)
    return ScrollbarGeom(viewport, maxScroll, thumbH, scrolled)
}

/**
 * 懒网格滚动条几何一帧（px）：按可见条目分行推出列数、行高与行距，再以
 * 「行数 × 行高 + 行间距」估总可滚高度；当前滚动量按首个可见行 + 行内偏移换算。
 */
private fun gridScrollbarGeometry(
    gridState: LazyGridState,
    itemCount: Int,
    minThumb: Float,
): ScrollbarGeom? {
    val info = gridState.layoutInfo
    val visible = info.visibleItemsInfo
    if (visible.isEmpty() || itemCount <= 0) return null
    val viewport = info.viewportSize.height.toFloat()
    if (viewport <= 0f) return null
    val rowsByTop = visible.groupBy { it.offset.y }
    val columns = rowsByTop.values.maxOfOrNull { it.size }?.coerceAtLeast(1) ?: 1
    val rowCount = (itemCount + columns - 1) / columns
    val avgRowH = rowsByTop.values.sumOf { row ->
        row.maxOf { it.size.height }.toDouble()
    } / rowsByTop.size
    val rowTops = rowsByTop.keys.sorted()
    val rowPitch = if (rowTops.size >= 2) {
        (rowTops.last() - rowTops.first()).toDouble() / (rowTops.size - 1)
    } else {
        avgRowH
    }
    val spacing = (rowPitch - avgRowH).coerceAtLeast(0.0)
    val total = (avgRowH * rowCount + spacing * (rowCount - 1)).toFloat()
    if (total <= viewport) return null
    val maxScroll = total - viewport
    val thumbH = (viewport * viewport / total).coerceAtLeast(minThumb).coerceAtMost(viewport)
    val scrolled = (gridState.firstVisibleItemIndex / columns * rowPitch +
        gridState.firstVisibleItemScrollOffset.toDouble())
        .toFloat()
        .coerceIn(0f, maxScroll)
    return ScrollbarGeom(viewport, maxScroll, thumbH, scrolled)
}

/** 普通滚动容器滚动条几何一帧（px）：视口高、可滚长度、滑块高、当前滚动量。 */
private fun scrollStateScrollbarGeometry(
    scrollState: ScrollState,
    minThumb: Float,
): ScrollbarGeom? {
    val viewport = scrollState.viewportSize.toFloat()
    if (viewport <= 0f) return null
    val maxScroll = scrollState.maxValue.toFloat()
    if (maxScroll <= 0f) return null
    val total = viewport + maxScroll
    val thumbH = (viewport * viewport / total).coerceAtLeast(minThumb).coerceAtMost(viewport)
    val scrolled = scrollState.value.toFloat().coerceIn(0f, maxScroll)
    return ScrollbarGeom(viewport, maxScroll, thumbH, scrolled)
}

/** 滚动条几何一帧（px）：视口高、可滚长度、滑块高、当前滚动量。 */
private class ScrollbarGeom(
    val viewport: Float,
    val maxScroll: Float,
    val thumbH: Float,
    val scrolled: Float,
) {
    /** 滑块行程：指针与滑块 1:1 跟手时，滚动量要除以这个比例换算。 */
    val travel: Float get() = viewport - thumbH
}

/** 滚动条命中列宽（抓取用）与视觉滑块宽：细条看得清、宽列抓得住；悬停/拖动加宽。 */
private val ScrollbarHitWidth = 12.dp
private val ScrollbarThumbWidth = 3.dp
private val ScrollbarThumbHoverWidth = 6.dp
private val ScrollbarMinThumb = 24.dp

/** 滚动停止后等多久淡出滚动条（毫秒）。 */
private const val ScrollbarFadeOutMs = 600L
