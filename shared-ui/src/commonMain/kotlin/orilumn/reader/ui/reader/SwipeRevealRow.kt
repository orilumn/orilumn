package orilumn.reader.ui.reader

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlin.math.exp
import kotlin.math.roundToInt
import orilumn.reader.ui.icons.AppIcons

/**
 * 左滑露出的操作按钮配色（删除 / 隐藏 / 恢复 / 编辑 四种语义）。
 *
 * 与字体管理面板同一套色：红=删除、橙=隐藏、紫=恢复/编辑；将来别处要别语义就加一格，
 * 不要在调用点自造颜色——同一手势在不同面板里颜色不一样，读者会以为是两种操作。
 */
internal enum class SwipeActionTone(val color: Color) {
    Delete(Color(255, 55, 55)),
    Hide(Color(0xFFE67E22)),
    Restore(Color(0xFF9C27B0)),
    Edit(Color(100, 79, 214)),
}

/**
 * 一行左滑能露出的那种操作（[SwipeRevealRow] 的按钮配置）。
 *
 * [label] 是无图标时的文字；配了 [icon] 就只显示图标，内容描述仍用 [label]。
 */
internal data class SwipeAction(
    val label: String,
    val tone: SwipeActionTone,
    val onClick: () -> Unit,
    val icon: ImageVector? = null,
)

/** 删除语义统一出图标；其他语义按调用点显式给的图标走。 */
private fun SwipeAction.resolvedIcon(): ImageVector? =
    icon ?: if (tone == SwipeActionTone.Delete) AppIcons.Delete else null

/** 左滑行程 = 按钮宽（沿用旧字体管理面板的 88dp 口径）。 */
internal val SwipeRevealActionWidth = 88.dp

/** 图标固定左边距：24dp 图标在 88dp 满宽按钮里仍落在视觉中心。 */
private val SwipeActionIconStart = 32.dp

/** 左滑 / 右滑超出量收敛用的「橡皮筋」特征长度（dp）：超得越多、再拉越拉不动。 */
private val SwipeRightRubberDp = 72.dp
private val SwipeLeftRubberDp = 56.dp

/**
 * 通用「左滑露出操作按钮」行（用户层组件）：iOS 式物理，行体与按钮一起滑。
 *
 * 交互口径（从字体管理面板抽出来，两个面板共用同一份行为）：
 *  - 左滑至多露出按钮宽，继续拉按指数收敛（橡皮筋）；右滑同样有橡皮筋，不会真的把行推走；
 *  - 松手按最后一段的滑动方向吸附开 / 合（右滑到底即收回）；
 *  - **同时只展开一行**：谁展开谁通过 [onOpenChange] 登记到调用方的 [openKey]，
 *    [openKey] 一变，其余行弹簧收回。展开只由手指驱动，切换行时两行不会在同一偏移上叠动画。
 *
 * 竖向滚动不受影响：水平拖拽识别器只认领水平位移，LazyColumn 的纵向手势照常。
 *
 * @param rowKey 本行在列表里的唯一键（同一列表内不重复）
 * @param openKey 当前展开行的键；null = 全部收起
 * @param onOpenChange 换行展开 / 收回时调用（传 null 即收起全部）
 * @param action 这行左滑露出的主操作（最右）；null = 这行没有左滑（点选与纵向滚动照旧）
 * @param secondaryAction 主操作左边再露一个次操作；给了就把行程加宽一倍，两个按钮随手势等分露出宽度
 * @param modifier 作用在最外层（行背景、悬停、键盘焦点底色都挂这里）
 * @param content 行体：自己负责内边距与点按，宽度撑满、高度按内容
 */
@Composable
internal fun SwipeRevealRow(
    rowKey: String,
    openKey: String?,
    onOpenChange: (String?) -> Unit,
    modifier: Modifier = Modifier,
    action: SwipeAction? = null,
    secondaryAction: SwipeAction? = null,
    content: @Composable () -> Unit,
) {
    val yDp: Dp = if (secondaryAction == null) SwipeRevealActionWidth else SwipeRevealActionWidth * 2
    val density = LocalDensity.current
    val yPx = with(density) { yDp.toPx() }
    val rightPx = with(density) { SwipeRightRubberDp.toPx() }
    val leftPx = with(density) { SwipeLeftRubberDp.toPx() }
    val scope = rememberCoroutineScope()
    val offsetX = remember { Animatable(0f) }
    val overBest = remember { Animatable(0f) }
    val dragDir = remember { mutableFloatStateOf(0f) }
    val dragAccum = remember { mutableFloatStateOf(0f) }
    // latch 到共享 openKey：本行不再是展开行即弹簧收回（展开只由手指驱动）。
    // 本来就收着（偏移为 0）时直接跳过：清单打开时每行都会跑一次这个 effect，
    // 无谓的 0→0 弹簧会把整张清单多排几帧（实测每行约 8–10ms）。
    LaunchedEffect(openKey) {
        if (openKey != rowKey && (offsetX.value != 0f || overBest.value != 0f)) {
            offsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium, dampingRatio = 0.7f))
            overBest.animateTo(0f, spring())
        }
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clipToBounds(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (action == null) Modifier else Modifier
                        .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                        .pointerInput(yPx, rightPx, leftPx) {
                            detectHorizontalDragGestures(
                                onDragStart = {
                                    dragDir.value = 0f
                                    dragAccum.value = offsetX.value
                                    // 触碰即认领：其他展开行立刻开始收（不 lingering 第二个按钮）。
                                    onOpenChange(rowKey)
                                },
                                onDragEnd = {
                                    scope.launch {
                                        val target = if (offsetX.value < 0f) {
                                            if (dragDir.value < 0f) -yPx else 0f
                                        } else 0f
                                        // 松手就更新展开态，不等弹簧动画结束：滑入后第一次点按就该生效。
                                        if (target < 0f) onOpenChange(rowKey) else onOpenChange(null)
                                        offsetX.animateTo(
                                            target,
                                            spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = 0.5f),
                                        )
                                        overBest.animateTo(0f, spring())
                                    }
                                },
                                onDragCancel = {
                                    scope.launch { offsetX.snapTo(0f); overBest.snapTo(0f) }
                                    onOpenChange(null)
                                },
                            ) { change, dragAmount ->
                                change.consume()
                                if (dragAmount != 0f) dragDir.value = if (dragAmount > 0f) 1f else -1f
                                dragAccum.value += dragAmount
                                val d = dragAccum.value
                                if (d < -yPx) {
                                    val over = -d - yPx
                                    val best = leftPx * (1f - exp(-over / leftPx))
                                    scope.launch {
                                        overBest.snapTo(best)
                                        offsetX.snapTo(-yPx - overBest.value)
                                    }
                                } else {
                                    val shown = if (d <= 0f) d else rightPx * (1f - exp(-d / rightPx))
                                    scope.launch { offsetX.snapTo(shown); overBest.snapTo(0f) }
                                }
                            }
                        },
                ),
        ) {
            content()
        }
        if (action != null) {
            if (secondaryAction == null && action.resolvedIcon() == null) {
                // 纯文字维持原来的整块滑入口径：按钮宽固定，文字从左往右露出来。
                val overDp = with(density) { overBest.value.toDp() }
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .offset { IntOffset((offsetX.value + yPx + overBest.value).roundToInt(), 0) },
                ) {
                    SwipeActionButton(
                        action = action,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .width(yDp + overDp),
                        onClick = {
                            action.onClick()
                            onOpenChange(null)
                        },
                    )
                }
            } else {
                // 图标按钮不等整块滑完：露出多宽按钮就是多宽，图标始终待在露出区的中间。
                // 双操作时两个按钮各占一半同步变宽，单操作时一个按钮独占整段。
                val revealDp = with(density) {
                    (-offsetX.value).coerceIn(0f, yPx + overBest.value).toDp()
                }
                Box(modifier = Modifier.matchParentSize()) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .width(revealDp)
                            .fillMaxHeight(),
                    ) {
                        if (secondaryAction != null) {
                            SwipeActionButton(
                                action = secondaryAction,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    secondaryAction.onClick()
                                    onOpenChange(null)
                                },
                            )
                        }
                        SwipeActionButton(
                            action = action,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                action.onClick()
                                onOpenChange(null)
                            },
                        )
                    }
                }
            }
        }
    }
}

/** 左滑按钮：有图标就只画图标（白描边风格），没有就维持原来的文字口径。 */
@Composable
private fun SwipeActionButton(
    action: SwipeAction,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val icon = action.resolvedIcon()
    Box(
        modifier = modifier
            .fillMaxHeight()
            .background(action.tone.color)
            .systemHover(active = false)
            .plainClickable(onClick = onClick),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = action.label,
                tint = Color.White,
                modifier = Modifier
                    .padding(start = SwipeActionIconStart)
                    .size(24.dp),
            )
        } else {
            Text(
                action.label,
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(start = 28.dp),
            )
        }
    }
}
