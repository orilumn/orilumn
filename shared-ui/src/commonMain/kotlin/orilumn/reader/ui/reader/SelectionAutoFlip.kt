package orilumn.reader.ui.reader

import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.engine.skia.PageBackground
import orilumn.reader.engine.skia.PageImage
import orilumn.reader.engine.text.preprocess.CjkLatinSpacing
import kotlin.math.exp

/**
 * 选区跨页的左右触发带（dp）。
 *
 * 带按**正文**算，不按屏幕边算：手指要越过正文左/右缘再往外 [SELECTION_AUTO_FLIP_PAST_TEXT_DP]
 * 才算进带。按屏幕边算时，边距小的书（边距滑块最小 0）整条行末都落在带里，拖到行末就误翻页。
 *
 * 页边距窄到放不下 [SELECTION_AUTO_FLIP_PAST_TEXT_DP] 时，退回屏幕最外
 * [SELECTION_AUTO_FLIP_EDGE_DP] 的保底带 —— 零边距的书仍然能跨页，代价是带子会压住最后几个字。
 *
 * 竖向不再是一整条带：只有**内容首的左上角**能往回翻、**内容末的右下角**能往前翻。
 */
internal const val SELECTION_AUTO_FLIP_PAST_TEXT_DP: Float = 8f
internal const val SELECTION_AUTO_FLIP_EDGE_DP: Float = 12f

/**
 * 贴内容首 / 末的竖向范围（dp）：角点按本页**实际内容边界**算，不按屏幕四角
 * （首行缩进、末行很短、角上只有插图甚至全空时，屏幕角上根本没有字）。
 * 手指 y 落在内容首往下 / 内容末往上这个范围里才算贴角。
 */
internal const val SELECTION_AUTO_FLIP_CORNER_DP: Float = 24f

/** 「手指正朝这一角走」的最小单帧位移（dp）：停住或反向抖动都不算，滤掉误触。 */
internal const val SELECTION_AUTO_FLIP_MOVE_DP: Float = 1f

/** 翻过一页后要退回正文区多远才重新上膛（dp）：回差，避免手指停在边界上来回抖着连翻。 */
internal const val SELECTION_AUTO_FLIP_REARM_DP: Float = 6f

/**
 * 卡片让位时给选区留的呼吸距离（dp）：页面只会推到「选区下沿 + 这个距离」刚好高过卡片上沿，
 * 推得刚刚好，不多推（多推会把上半页无谓地推出屏幕）。
 */
internal const val INPUT_SHIFT_GAP_DP: Float = 8f

/**
 * 首次进入页边后等待多久再翻（ms）。
 *
 * **一次进入只翻一页**：翻完必须退回正文区（[SELECTION_AUTO_FLIP_REARM_DP] 回差）再进带才会翻下一页。
 * 早先是「按住不放每 400ms 再翻」，读者停在页边等选区跟过来时会被连翻两三页。
 */
internal const val SELECTION_AUTO_FLIP_FIRST_MS: Long = 350L

/** 翻页没成（邻页未就绪 / 导航被丢弃）时的重试间隔（ms）；成功即停，不再连翻。 */
internal const val SELECTION_AUTO_FLIP_RETRY_MS: Long = 200L

/** 手柄拖到视口上下边界时整页自动滚动的目标速度（dp/s）与起速爬坡时间（ms）。
 *
 * 早先是「每 40ms 挪 12dp」的定步长（≈300dp/s），两步之间看得见一顿一顿；
 * 现在按帧连续推进，并在 [PAGE_SCROLL_RAMP_MS] 内从 0 线性加速到目标速度，
 * 进带那一刻不会整块跳出去。
 */
internal const val PAGE_SCROLL_SPEED_DP_S: Float = 600f
internal const val PAGE_SCROLL_RAMP_MS: Float = 200f

/** 卡片让位时「拖到视口上下边界」的判定带（dp，距视口上沿 / 卡片上沿）。 */
internal const val PAGE_SCROLL_EDGE_DP: Float = 24f

/**
 * 桌面版：卡片开着时用滚轮 / 触控板双指滚页的灵敏度（dp / 每个滚动单位）。
 *
 * 桌面没有「手指压在页面上拖」这条通道（2026-11-04 用户定口：不用鼠标拖拽滚页），
 * 页面的上下滚改由滚轮与触控板负责：鼠标滚轮一格约报 1 个单位 ⇒ 40dp；
 * 触控板两指滑动每次只报零点几个单位，系统自带惯性事件，不需要我们再补动画。
 */
internal const val PAGE_WHEEL_DP_PER_UNIT: Float = 40f

// 翻页那套滚动判据（只有横滑算数、一次连续滚动最多翻一页）见 ScrollFlip.kt。

/**
 * 页面上下滚动抬手后的惯性（D-28 键盘视口）：
 * 按抬手那一刻的速度继续走，速度按 [PAGE_FLING_FRICTION_PER_S]（每秒的指数衰减率）逐帧衰减，
 * 撞到视口两端就停。读者把页面往上甩一把，它会自己滑到页底，而不是抬手指就钉在原地。
 */

/** 抬手速度低于这个值（dp/s）就直接停：轻碰一下不算甩。 */
internal const val PAGE_FLING_MIN_DP_S: Float = 120f

/** 衰减到这个速度（dp/s）即认为滑完。 */
internal const val PAGE_FLING_STOP_DP_S: Float = 20f

/** 指数摩擦：每秒把速度乘上 e^-4.2（≈ 0.015），即甩出去约 0.25s 后基本停住。 */
internal const val PAGE_FLING_FRICTION_PER_S: Float = 4.2f

/** 惯性采样回看窗口（ms）：只取抬手前这一小段的位移，早先的移动不算「甩」的那一下。 */
internal const val PAGE_FLING_SAMPLE_MS: Long = 100L

/**
 * 抬手速度（px/s，正 = 手指上移、页面往上滚）：按回看窗口内首末两点的位移算。
 * 样本不足或时差为零返回 0（当作没甩）。
 */
internal fun pageFlingVelocityPxPerSec(samples: List<Pair<Long, Float>>): Float {
    if (samples.size < 2) return 0f
    val (t0, y0) = samples.first()
    val (t1, y1) = samples.last()
    val dtMs = (t1 - t0).toFloat()
    if (dtMs <= 0f) return 0f
    return (y0 - y1) / dtMs * 1000f
}

/** 惯性一帧的速度衰减（[dtSec] 秒后的速度）。 */
internal fun pageFlingDecay(vPxPerSec: Float, dtSec: Float): Float =
    vPxPerSec * exp(-PAGE_FLING_FRICTION_PER_S * dtSec)

/**
 * 跨页选区触发区：左右仍按正文缘算带，上下贴着**本页内容首 / 末**。
 *
 * 原来整条左右竖带都能翻，读者沿任意一行拖到页边就会误翻（真机反馈）。现在只有两个角成立：
 * 内容首的左上角 → 上一页，内容末的右下角 → 下一页，且手指必须正朝那一角走。
 */
internal data class SelectionFlipZone(
    val left: Float,
    val right: Float,
    /** 左上角带的下沿（页 y）：手指 y 小于等于它才算贴着内容首。 */
    val top: Float,
    /** 右下角带的上沿（页 y）：手指 y 大于等于它才算贴着内容末。 */
    val bottom: Float,
    /** 单帧朝外位移的门限（px），滤掉静止与抖动。 */
    val moveEpsPx: Float,
) {

    /** -1 = 左上角翻上一页，1 = 右下角翻下一页，0 = 不该翻（含所有非角落位置）。 */
    fun directionOf(xPx: Float, yPx: Float, dxPx: Float, dyPx: Float): Int = when {
        xPx <= left && yPx <= top && selectionFlipMoves(-1, dxPx, dyPx, moveEpsPx) -> -1
        xPx >= right && yPx >= bottom && selectionFlipMoves(1, dxPx, dyPx, moveEpsPx) -> 1
        else -> 0
    }

    /**
     * 回差仍**只看 x**（带内边界退开 [insetPx] 才算退回正文区）：
     * 翻页后新页的内容首末 y 会变，用 y 判回差会让停在角上的手指被误判成「已退出角」。
     */
    fun hasLeftBand(xPx: Float, insetPx: Float): Boolean =
        xPx > left + insetPx && xPx < right - insetPx
}

/** 手指是否朝这一角走：上一页看左上（dx / dy 为负），下一页看右下（为正）。 */
internal fun selectionFlipMoves(
    direction: Int,
    dxPx: Float,
    dyPx: Float,
    epsPx: Float,
): Boolean {
    val dxOut = if (direction < 0) -dxPx else dxPx
    val dyOut = if (direction < 0) -dyPx else dyPx
    return dxOut >= epsPx || dyOut >= epsPx
}

/**
 * 本页内容的首 / 末页 y，与 [readerPageShift] 同口径：行、插图、盒背景都算。
 * 首行缩进、末行很短、角上只有插图时仍贴得到真实内容边缘，不会误判成屏幕角。
 */
internal fun selectionContentEdgeY(
    lines: List<DrawLine>,
    images: List<PageImage>?,
    backgrounds: List<PageBackground>?,
    shift: Int,
): Pair<Float, Float>? {
    val first = listOfNotNull(
        lines.minOfOrNull { it.yTop },
        images?.minOfOrNull { it.yTop },
        backgrounds?.minOfOrNull { it.yTop },
    ).minOrNull() ?: return null
    val last = listOfNotNull(
        lines.maxOfOrNull { it.yBottom },
        images?.maxOfOrNull { it.yBottom },
        backgrounds?.maxOfOrNull { it.yBottom },
    ).maxOrNull() ?: return null
    return (first - shift).toFloat() to (last - shift).toFloat()
}

/**
 * 按正文左右缘与内容首末算出触发区。
 *
 * 左右带：正文缘再往外 [pastTextPx]；页边距窄到放不下时退回屏幕最外 [edgePx] 的保底带
 * （零边距的书仍可跨页；此时带子不可避免地压住最后几个字，这是「还能翻」的代价）。
 * 上下带：内容首往下 [cornerPx] 与内容末往上 [cornerPx]，内容太短互相压住时夹到中线，
 * 两个角各管半页，不会同一处左右都能翻。
 */
internal fun selectionFlipZone(
    widthPx: Float,
    contentLeftPx: Float,
    contentRightPx: Float,
    pastTextPx: Float,
    edgePx: Float,
    contentStartYPx: Float,
    contentEndYPx: Float,
    cornerPx: Float,
    moveEpsPx: Float,
): SelectionFlipZone {
    val left = (contentLeftPx - pastTextPx).takeIf { it >= edgePx } ?: edgePx
    val right = (contentRightPx + pastTextPx).takeIf { it <= widthPx - edgePx }
        ?: (widthPx - edgePx)
    val mid = (contentStartYPx + contentEndYPx) / 2f
    val top = (contentStartYPx + cornerPx).coerceAtMost(mid)
    val bottom = (contentEndYPx - cornerPx).coerceAtLeast(mid)
    return SelectionFlipZone(left, right, top, bottom, moveEpsPx)
}

/** 当前页是否已顶到本章首/末页（自动翻页到此停住，不跨章）。 */
internal fun selectionAtChapterBoundary(
    charStart: Int,
    charEnd: Int,
    textLength: Int,
    direction: Int,
): Boolean = if (direction > 0) charEnd >= textLength else charStart <= 0

/**
 * 新页上「最靠近手指 y 的那一行」的靠边字符（章内全局偏移）。
 *
 * 翻页后手指通常还在页边距里，x 已超出可见字形范围，[readerCharOffsetAt] 会 miss；
 * 这里只按 y 找最近行，再按翻页方向取该行首/末可见字：
 *  - direction < 0（上一页）：行首字，选区向左接上；
 *  - direction > 0（下一页）：行末字，选区向右接上。
 *
 * 行 y 为章节绝对 Y，[shift] 与 [readerPageShift] 同口径；返回 null = 本页没有可接续的字。
 */
internal fun selectionSideOffset(
    lines: List<DrawLine>,
    shift: Int,
    yPx: Float,
    direction: Int,
): Int? {
    val candidates = lines.filter { !it.range.isEmpty() }
    val minDistance = candidates.minOfOrNull { line ->
        val top = (line.yTop - shift).toFloat()
        val bottom = (line.yBottom - shift).toFloat()
        when {
            yPx < top -> top - yPx
            yPx >= bottom -> yPx - bottom
            else -> 0f
        }
    } ?: return null
    // 同一 y 上可能并排多行（表格一行的各格）：向右接续取最右一格，向左接续取最左一格。
    // 只按 y 取第一条会永远落在第一格上 —— 跨页后选区反而退回每行的第一格。
    val line = candidates
        .filter { line ->
            val top = (line.yTop - shift).toFloat()
            val bottom = (line.yBottom - shift).toFloat()
            val distance = when {
                yPx < top -> top - yPx
                yPx >= bottom -> yPx - bottom
                else -> 0f
            }
            distance <= minDistance + 0.01f
        }
        .let { tied ->
            if (direction < 0) tied.minByOrNull { it.xLeft } else tied.maxByOrNull { it.xLeft }
        } ?: return null
    // 靠边字可能正好是接缝上被画成零宽的分隔空白（`Int。 Kotlin` 那个空格挂在行首/行尾时）：
    // 落上去等于给选区接一段纯空白，往内挪到第一个有墨的字（与 `LineHitTest` / 长按入口同判据）。
    var index = if (direction < 0) line.range.first else line.range.last
    if (direction < 0) {
        while (index <= line.range.last && CjkLatinSpacing.isEatenSpaceSlot(line.text, index)) index++
    } else {
        while (index >= line.range.first && CjkLatinSpacing.isEatenSpaceSlot(line.text, index)) index--
    }
    if (index !in line.range) return null
    return line.charBase + index
}
