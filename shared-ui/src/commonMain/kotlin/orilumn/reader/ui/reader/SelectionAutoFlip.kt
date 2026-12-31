package orilumn.reader.ui.reader

import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.engine.skia.LineDecorRect
import orilumn.reader.engine.text.preprocess.CjkLatinSpacing
import kotlin.math.abs
import kotlin.math.exp

/**
 * 贴本页首字 / 末字的竖向容差（dp）：手指在首字上沿之上、末字下沿之下都算贴角；
 * 往行内只给到该字的上半 / 下半中线，避免顺着首行下半或末行上半拖到页边也翻页。
 */
internal const val SELECTION_AUTO_FLIP_CORNER_DP: Float = 24f

/** 「手指朝这一角走」的累计位移门限（dp）：趋势只攒一次，停在角上也不撤销。 */
internal const val SELECTION_AUTO_FLIP_MOVE_DP: Float = 1f

/**
 * **回翻**用的宽松触发带：手指越过正文缘这么多 dp 就算到达页边（原来那条条件）。
 * 边距窄到放不下时退回屏幕最外 [SELECTION_AUTO_FLIP_EDGE_DP]。
 */
internal const val SELECTION_AUTO_FLIP_PAST_TEXT_DP: Float = 8f
internal const val SELECTION_AUTO_FLIP_EDGE_DP: Float = 12f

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
 * 选区手势是否真的拖起来了：相对选区起手点（长按生效时刻 / 手柄按下点）位移越过点击松弛。
 *
 * 长按生效前手指允许在点击松弛内漂移，而 [SelectionFlipApproach] 的朝外门限只有 1dp；
 * 若把这段漂移/抖动当成拖动，在页角长按不动就会上膛并自动翻页，把选区一路接到下一页。
 * 必须先越过点击松弛，才允许开始累计朝页边走的趋势。
 */
internal fun selectionDragStarted(
    originX: Float,
    originY: Float,
    x: Float,
    y: Float,
    slopPx: Float,
): Boolean = abs(x - originX) > slopPx || abs(y - originY) > slopPx

/**
 * 翻到新页后，同一角带算不算「新的一次进入」。
 *
 * 继续朝同方向翻时算（但要重新攒朝外趋势，停着不动不会连翻）；回翻用的宽松页边带不算，
 * 仍要退回两个字位之间才重新上膛，免得刚翻回来就沿整条竖带反复横跳。
 */
internal fun selectionFlipRearmsOnNewPage(
    pageChanged: Boolean,
    relaxedBackBand: Boolean,
    hasFlippedInGesture: Boolean,
): Boolean = pageChanged && hasFlippedInGesture && !relaxedBackBand

/**
 * 跨页选区触发区：贴着**本页第一 / 最后一个可见字**，不是页边距、更不是屏幕边。
 *
 * 首行可能缩进、末行可能只有几个字，按页边算就得先拖过一整块空白页边距才翻，很不自然。
 * 现在只有两处成立：首字的左侧（含一个字宽容差、且手指在首字上半）→ 上一页；
 * 末字的右侧（同样一个字宽容差、且手指在末字下半）→ 下一页。
 * 选区停在中间行时，这两处仍在页首 / 页末，不会跟着选区末端跑到手指底下。
 */
internal data class SelectionFlipZone(
    val left: Float,
    val right: Float,
    /** 左上角带的最大 y（页坐标）：手指 y 小于等于它才算贴着首字上半。 */
    val top: Float,
    /** 右下角带的最小 y（页坐标）：手指 y 大于等于它才算贴着末字下半。 */
    val bottom: Float,
    /** 朝外位移的门限（px），滤掉静止与抖动。 */
    val moveEpsPx: Float,
) {

    /** 手指几何上落在哪个角：-1 首字左上 / 1 末字右下 / 0 不在角上。 */
    fun cornerOf(xPx: Float, yPx: Float): Int = when {
        xPx <= left && yPx <= top -> -1
        xPx >= right && yPx >= bottom -> 1
        else -> 0
    }

    /**
     * 回差仍**只看 x**（带内边界退开 [insetPx] 才算退回正文区）：
     * 翻页后新页的内容首末 y 会变，用 y 判回差会让停在角上的手指被误判成「已退出角」。
     */
    fun hasLeftBand(xPx: Float, insetPx: Float): Boolean =
        xPx > left + insetPx && xPx < right - insetPx
}

/**
 * 手指朝角点走的趋势（跨事件累计，跟随当前手势）。
 *
 * 只看最后一帧会翻不过去：手指拖到角上后必然停住 / 微调，最后一帧位移是 0 或反向，
 * 刚攒够的趋势就被抹掉。这里把朝外位移累计下来，停住也保留；离开角点即清零。
 */
internal data class SelectionFlipApproach(
    val corner: Int = 0,
    val outwardX: Float = 0f,
    val outwardY: Float = 0f,
) {

    /** 用这一帧的位移更新趋势；反方向的微小回正只会扣减，不会立刻撤销。 */
    fun update(zone: SelectionFlipZone, xPx: Float, yPx: Float, dxPx: Float, dyPx: Float): SelectionFlipApproach {
        val next = zone.cornerOf(xPx, yPx)
        if (next == 0) return SelectionFlipApproach()
        val same = next == corner
        val ox = (if (same) outwardX else 0f) + if (next < 0) -dxPx else dxPx
        val oy = (if (same) outwardY else 0f) + if (next < 0) -dyPx else dyPx
        return SelectionFlipApproach(next, ox.coerceAtLeast(0f), oy.coerceAtLeast(0f))
    }

    /** 累计朝外位移够门限才算「有这个方向的倾向」。 */
    fun direction(epsPx: Float): Int =
        if (corner != 0 && maxOf(outwardX, outwardY) >= epsPx) corner else 0
}

/**
 * 用本页首字 / 末字的实走字位矩形算出触发区（坐标均为**页坐标**：x 含内容区左缘，y 已减页位移）。
 *
 * 左右各给一个字宽的容差：首字「左侧再加一个字宽」、末字「右侧再退一个字宽」，
 * 手指不用精确压在字形边缘上。竖向只认两个角：首字的**上半**（左上方）、末字的**下半**
 * （右下方），各自再往外让 [cornerPx]；往行内最多到该字的半高，不会顺着首行下半或
 * 倒数第二行拖到页边也翻页。整页只有一行时上下带夹到同一条中线，左右两处不会同时成立。
 */
internal fun selectionFlipZone(
    firstGlyphLeft: Float,
    firstGlyphRight: Float,
    firstGlyphTop: Float,
    firstGlyphBottom: Float,
    lastGlyphLeft: Float,
    lastGlyphRight: Float,
    lastGlyphTop: Float,
    lastGlyphBottom: Float,
    cornerPx: Float,
    moveEpsPx: Float,
    /** 第二行的行顶（页坐标）；首行容差不会越过它。 */
    firstNextTopPx: Float? = null,
    /** 倒数第二行的行底（页坐标）；末行容差不会越过它。 */
    lastPrevBottomPx: Float? = null,
): SelectionFlipZone {
    val firstWidth = (firstGlyphRight - firstGlyphLeft).coerceAtLeast(1f)
    val lastWidth = (lastGlyphRight - lastGlyphLeft).coerceAtLeast(1f)
    val left = firstGlyphLeft + firstWidth
    val right = maxOf(lastGlyphRight - lastWidth, left + 1f)
    val mid = (firstGlyphBottom + lastGlyphTop) / 2f
    // 左上角只吃首字上半：可以比首字更靠上，但不能顺着首行下半 / 第二行往右拖。
    val firstMid = (firstGlyphTop + firstGlyphBottom) / 2f
    val firstNextLimit = if (firstNextTopPx != null && firstNextTopPx > firstGlyphBottom) {
        (firstGlyphBottom + firstNextTopPx) / 2f
    } else {
        firstGlyphBottom
    }
    val top = minOf(firstMid, firstGlyphTop + cornerPx)
        .coerceAtMost(firstNextLimit)
        .coerceAtMost(mid)
    // 右下角只吃末字下半：可以比末字更靠下，但不能在末行上半 / 倒数第二行往右拖。
    val lastMid = (lastGlyphTop + lastGlyphBottom) / 2f
    val lastPrevLimit = if (lastPrevBottomPx != null && lastGlyphTop > lastPrevBottomPx) {
        (lastPrevBottomPx + lastGlyphTop) / 2f
    } else {
        lastGlyphTop
    }
    val bottom = maxOf(lastMid, lastGlyphBottom - cornerPx)
        .coerceAtLeast(lastPrevLimit)
        .coerceAtLeast(mid)
    return SelectionFlipZone(left, right, top, bottom, moveEpsPx)
}

/**
 * 本页用来定位跨页触发区的首 / 末行：取整页**有字的第一 / 最后一行**，与选区末端无关。
 *
 * 选区停在中间行时，右边界仍在本页末行；手指沿中间行拖到右侧边不会被当成跨页。
 * 末行很短时也用它的实走字位，而不是版心右缘，不必拖过空白页边距。
 */
internal fun selectionFlipPageLines(lines: List<DrawLine>): Pair<DrawLine, DrawLine>? {
    val withChars = lines.filter { !it.range.isEmpty() }
    val first = withChars.minByOrNull { it.yTop } ?: return null
    val last = withChars.maxByOrNull { it.yBottom } ?: return null
    return first to last
}

/**
 * 从本页首 / 末字的逐字矩形算触发区。
 *
 * [first] / [last] 是本页第一 / 最后一个可见字的矩形（由
 * [orilumn.reader.engine.skia.LineWindowDrawer.decorLineRects] 量出），一个字宽才是容差单位；
 * [lines] 是本页所有行，只为找相邻行、收窄上下容差。
 */
internal fun selectionFlipZoneFromDecor(
    first: LineDecorRect,
    last: LineDecorRect,
    lines: List<DrawLine>,
    contentLeft: Float,
    shift: Int,
    cornerPx: Float,
    moveEpsPx: Float,
): SelectionFlipZone {
    val withChars = lines.filter { !it.range.isEmpty() }
    val second = withChars.filter { it.yTop > first.line.yTop }.minByOrNull { it.yTop }
    val previous = withChars.filter { it.yBottom < last.line.yBottom }.maxByOrNull { it.yBottom }
    return selectionFlipZone(
        firstGlyphLeft = contentLeft + first.rect.left,
        firstGlyphRight = contentLeft + first.rect.right,
        firstGlyphTop = first.rect.top - shift,
        firstGlyphBottom = first.rect.bottom - shift,
        lastGlyphLeft = contentLeft + last.rect.left,
        lastGlyphRight = contentLeft + last.rect.right,
        lastGlyphTop = last.rect.top - shift,
        lastGlyphBottom = last.rect.bottom - shift,
        cornerPx = cornerPx,
        moveEpsPx = moveEpsPx,
        firstNextTopPx = second?.let { (it.yTop - shift).toFloat() },
        lastPrevBottomPx = previous?.let { (it.yBottom - shift).toFloat() },
    )
}

/**
 * 翻过来之后**翻回原页**用的宽松触发区：整条竖带都算，只看 x 到没到页边。
 *
 * 往前翻贴首 / 末字是为了防误触；已经翻过去了再回来，读者只想「拖回原来那侧的页边」，
 * 不该再逼他找新页的首 / 末字。所以这里恢复成早先的条件：
 * 从下一页回上一页拖到**左**页边，从上一页回下一页拖到**右**页边；y 不限，也不用朝外趋势。
 *
 * [top] / [bottom] 取无穷，让角判定退化成纯横向；[moveEpsPx] 取 0，只要进带就算有方向。
 * 回差（[SelectionFlipZone.hasLeftBand]）仍由调用方按贴字位区判，避免刚翻完就重新上膛连翻。
 */
internal fun selectionFlipBackZone(
    widthPx: Float,
    contentLeftPx: Float,
    contentRightPx: Float,
    pastTextPx: Float,
    edgePx: Float,
): SelectionFlipZone {
    val left = if (contentLeftPx - pastTextPx >= edgePx) contentLeftPx - pastTextPx else edgePx
    val right = if (contentRightPx + pastTextPx <= widthPx - edgePx) {
        contentRightPx + pastTextPx
    } else {
        widthPx - edgePx
    }
    return SelectionFlipZone(left, right, Float.MAX_VALUE, -Float.MAX_VALUE, moveEpsPx = 0f)
}

/**
 * 选本次用哪张触发区：只有「翻回原页」那一侧用宽松页边带，往前翻仍用贴字位的窄角区。
 * [lastSide] = 0（本次手势还没翻过）时两张都不放宽。
 */
internal fun selectionFlipZoneFor(
    strict: SelectionFlipZone?,
    back: SelectionFlipZone,
    lastSide: Int,
    xPx: Float,
    yPx: Float,
): SelectionFlipZone? {
    val backSide = -lastSide
    return if (backSide != 0 && back.cornerOf(xPx, yPx) == backSide) back else strict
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
