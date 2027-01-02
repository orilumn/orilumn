package orilumn.reader.ui.reader

import orilumn.reader.engine.skia.DrawLine
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * S28 阅读面纯逻辑（H 阶段"画布/手势/进度/亮度遮罩/字体切换"中可单测的部分）。
 *
 * 全部为无副作用纯函数，取自 Android 旧管线的现场语义（ReaderActivity / FlipGestureDetector /
 * BrightnessOverlayView / ReaderBars），迁移时保持行为一致：
 *  - [tapZone] / [gestureAxis] / [flipDirection] / [verticalBrightnessAllowed] / [brightnessFrac]：
 *    来自 `FlipGestureDetector` 的三区点按、横竖滑判定与亮度手势换算；
 *  - [brightnessFromDelta]：`ReaderActivity.applyBrightnessGesture` 的 `起始值 + 累计比例×100` 落位；
 *  - [dimAlphaOf] / [warmAlphaOf] / [ReaderWarmColor]：`ReaderActivity.applyLightOverlay` 与
 *    `BrightnessOverlayView` 的遮罩 alpha 换算（纯绘制，不碰系统背光）；
 *  - [progressPercent]：底栏进度百分比（`ReaderBars`）。
 *  - [shiftToPageFrame]：[ReaderPageCanvas] 把宿主给出的章节内**绝对 Y** 行窗口平移进页面坐标系。
 *  （字体三槽路由已归位 `orilumn.reader.engine.text.FontSlots`，UI 层不再持有。）
 */
object ReaderMath {

    /** 点按/滑动的触摸松弛（px），对应旧 `scaledTouchSlop` 的近似值（宿主可按密度覆盖）。 */
    const val TAP_SLOP = 24f

    /**
     * 横向手势的**最小即时判定位移**（px）：首个 MOVE 事件超过它就接管手势，不再等 slop。
     *
     * 取 2px：只排掉「完全没动」的数值噪声（触摸抖动通常 < 1px），任何有意的
     * 手指移动都立刻越过。理由见 [gestureAxis] 的 KDoc（真机 FLIPLAT 实测）。
     */
    const val FLING_AXIS_MIN_PX = 2f

    /** 无位移即举起判为点按的最长间隔（ms），对应旧 `FlipGestureDetector` 的 400ms。 */
    const val TAP_MAX_MS = 400L

    /** 亮度取值范围底部（-50：系统最暗 + 遮罩继续压暗到 0.8 alpha）。 */
    const val MIN_BRIGHTNESS = -50

    /** 亮度取值范围顶部（100 = 跟随系统）。 */
    const val MAX_BRIGHTNESS = 100

    /** 护眼暖色（对应旧 `BrightnessOverlayView` 的 `Color.rgb(255, 178, 125)`）。 */
    const val ReaderWarmColor = 0xFFFFB27DL

    enum class Axis { NONE, HORIZONTAL, VERTICAL }

    /** 三区点按：左侧占用 w/3 → -1（上一页），右侧占用 w/3 → +1（下一页），中部 → 0（呼出上下栏）。 */
    fun tapZone(x: Float, width: Float): Int = when {
        x < width / 3f -> -1
        x > width * 2f / 3f -> 1
        else -> 0
    }

    /**
     * 手势主轴判定。
     *
     * ## 两条路径：快速通道（手指一动就响应）+ slop 通道（防抖）
     *
     * 早先只有 slop 一条（`abs(dx) > slop && abs(dx) > abs(dy) * 1.2`，slop≈20px）。
     * 真机实测（`Orilumn.FLIPLAT axis` 日志，density 400 / 1840×2800）：
     *
     * ```
     * axis dir=1 dx=-35 dy=0 slop=20 lat=184ms
     * axis dir=1 dx=-34 dy=-1 slop=20 lat=77ms
     * axis dir=1 dx=-22 dy=0 slop=20 lat=91ms
     * ```
     *
     * `dx` 只有 22~47px（slop 刚过），`dy≈0`（1.2 倍轻松满足），可按下→定轴仍要
     * 67~184ms。而定轴之后 `axis2move` 是**1ms**——代码零延迟。
     *
     * 也就是说：这几十毫秒不是我们算得慢，而是**手指真的只移动了 22~47px**，
     * 而人在「刚要划」到「划出 30px」之间的物理起动就要几十毫秒。moon+ 之所以
     * 「手指一动立刻响应」，是因为它**没有 slop**：第一个 MOVE 事件就接管。
     *
     * 故加一条快速通道：横向有 [FLING_AXIS_MIN_PX]（2px，纯排抖动）以上位移、
     * 且纵向不超过横向的 1.2 倍时**立刻**判水平——不等 slop。
     *
     * 代价与取舍：轻微手抖可能被当成翻页。但按当前阈值（位移 55px 才 commit、
     * 末段回拉还可否决），抖一下不会真的翻页，最多是画面轻微动一下然后弹回。
     * 这与用户诉求「开始滑动大概率就是要翻页」一致。
     *
     * 纵向亮度手势仍走 slop 通道：它要的是「整根手指在左/右 1/3 竖划」这种
     * 明确动作，早判定会让横滑时的轻微纵向抖动抢走手势。
     */
    fun gestureAxis(dx: Float, dy: Float, slop: Float = TAP_SLOP): Axis = when {
        // 快速通道：横向一动就接管（不等 slop），纵向必须明显更小。
        abs(dx) >= FLING_AXIS_MIN_PX && abs(dx) > abs(dy) * 1.2f -> Axis.HORIZONTAL
        // slop 通道：纵向手势仍需越过 slop（防抖，见上）。
        abs(dy) > slop && abs(dy) > abs(dx) * 1.2f -> Axis.VERTICAL
        else -> Axis.NONE
    }

    /** 水平滑方向：左滑（dx<0）→ +1（下一页），右滑 → -1（上一页）。 */
    fun flipDirection(dx: Float): Int = if (dx < 0f) 1 else -1

    /**
     * 抬手时判定「这次到底算不算点按」：**任一轴越过 slop 就不算**。
     *
     * 与 [gestureAxis] 用同一个 slop，但**不要求定轴**：定轴还额外要求「明显大于
     * 另一轴 1.2 倍」，那是为区分横向翻页与纵向亮度；判定「有没有动过」不需要
     * 这个区分——挪了就是挪了。
     *
     * 为什么要单列：手势层早先以 `dragDir == 0` 代理「没动过」，而 `dragDir` 只在
     * 定轴为 HORIZONTAL 后才赋值，于是少量滑动（未过 slop、或纵向占优被判成
     * VERTICAL）会带着 `dragDir == 0` 落进点按分支——正文被点掉、栏弹出、
     * 翻页没发生。症状是「轻轻一划变成了点击」，不崩不报错，最难自查。
     */
    fun movedBeyondTapSlop(dx: Float, dy: Float, slop: Float = TAP_SLOP): Boolean =
        abs(dx) > slop || abs(dy) > slop

    /**
     * 定轴后是否真的按「拖动翻页」处理：轴本身可以早定（[gestureAxis] 的快速通道只要 2px），
     * 但**起手落位与抬手翻页都必须等位移越过 tap slop**。
     *
     * 真机（平板，中间区域轻点）：`axis dir=-1 dx=6 dy=1 slop=20` 之后立刻 `tap-flip start`，
     * 随后 `slide-end rollback ⇒ undo data`、BUSY-DROP、反向回滚一连串动作——读者只挪了
     * 几个像素，却看见页面翻过去又弹回来。早先「轻微抖动不会真翻页」的前提是滑动会话
     * 自己在 endDrag 里否决，但起手那次落位已经改了数据，否决路径反而制造了可见闪动。
     * 故把「算不算拖动」统一到 [movedBeyondTapSlop]：没过 slop 就归一到点按（中区切栏）。
     */
    fun committedDragDirection(
        dx: Float,
        dy: Float,
        axisDirection: Int,
        slop: Float = TAP_SLOP,
    ): Int = if (axisDirection != 0 && movedBeyondTapSlop(dx, dy, slop)) axisDirection else 0

    /**
     * 中区的滑动阈值比两侧高得多（3 倍）：两侧点按区本身就是翻页区，挪过普通 slop 即可当滑动；
     * 中区点按是切栏，平板手指落下常带 20~42px 漂移，按普通 slop 会被当成滑动翻页。
     * 真机：中区 `tap zone=0` 后 28px、42px 漂移都起手落位再回滚，页面闪一下甚至翻过去。
     */
    fun swipeThreshold(downZone: Int, slop: Float = TAP_SLOP): Float =
        if (downZone == 0) slop * 3f else slop

    /** 阅读面键盘动作（桌面三端统一）：左右/上下箭头、PgUp/PgDn、空格、退格翻页，Esc 等效中部点按。
     *  面板打开时按键留给面板（不消费）；面板内上下另走焦点遍历，不经此表。 */
    enum class ReaderKeyAction { Prev, Next, MiddleTap }

    /** 键盘映射纯函数：命中的返回动作，其余回 null（调用方不消费）。 */
    fun keyAction(key: androidx.compose.ui.input.key.Key): ReaderKeyAction? = when (key) {
        androidx.compose.ui.input.key.Key.DirectionLeft,
        androidx.compose.ui.input.key.Key.DirectionUp,
        androidx.compose.ui.input.key.Key.PageUp,
        androidx.compose.ui.input.key.Key.Backspace -> ReaderKeyAction.Prev
        androidx.compose.ui.input.key.Key.DirectionRight,
        androidx.compose.ui.input.key.Key.DirectionDown,
        androidx.compose.ui.input.key.Key.PageDown,
        androidx.compose.ui.input.key.Key.Spacebar -> ReaderKeyAction.Next
        androidx.compose.ui.input.key.Key.Escape -> ReaderKeyAction.MiddleTap
        else -> null
    }

    /**
     * 上下栏打开时可用键盘循环聚焦的控件（顺序即标题栏→进度行→工具栏的阅读顺序）。
     * 进度行（上一章 / 进度条 / 下一章）整体算一个控件 [Progress]，选中即高亮整行，
     * 左右键在该控件上分别触发上一章 / 下一章。
     * 控件显隐必须与 [ReaderBars] 和键盘激活表同源，避免焦点落到不存在的控件上。
     */
    enum class BarControl {
        Back, Progress, Toc, Bookmark, Note, Revision, Review, Night, Settings
    }

    /** 上下栏的三行：顶栏返回、底栏进度行、底栏工具行。 */
    enum class BarRow { Title, Progress, Tools }

    /** 控件所属行：上下箭头的行切换、左右箭头的行内循环都按这份归属算。 */
    fun barRowOf(control: BarControl): BarRow = when (control) {
        BarControl.Back -> BarRow.Title
        BarControl.Progress -> BarRow.Progress
        else -> BarRow.Tools
    }

    /** 按当前工具栏配置与宿主能力列出实际渲染的栏控件。 */
    fun barControls(
        showBookmark: Boolean,
        showNote: Boolean,
        showRevision: Boolean,
        showReview: Boolean,
        showNight: Boolean,
        hasRevision: Boolean = true,
        hasReview: Boolean = true,
    ): List<BarControl> = buildList {
        add(BarControl.Back)
        add(BarControl.Progress)
        add(BarControl.Toc)
        if (showBookmark) add(BarControl.Bookmark)
        if (showNote) add(BarControl.Note)
        if (showRevision && hasRevision) add(BarControl.Revision)
        if (showReview && hasReview) add(BarControl.Review)
        if (showNight) add(BarControl.Night)
        add(BarControl.Settings)
    }

    /** 栏控件焦点步进（Tab / Shift+Tab 跨三行）：未聚焦时从首/尾进入，已聚焦时循环回绕。 */
    fun stepBarFocus(current: Int?, count: Int, forward: Boolean): Int? {
        if (count <= 0) return null
        if (current == null) return if (forward) 0 else count - 1
        val start = current.coerceIn(0, count - 1)
        return if (forward) (start + 1) % count else (start - 1 + count) % count
    }

    /** 左右箭头：只在当前控件所属行内循环；未聚焦时从全栏首/尾进入。 */
    fun stepBarFocusInRow(current: Int?, controls: List<BarControl>, forward: Boolean): Int? {
        if (controls.isEmpty()) return null
        if (current == null || current !in controls.indices) {
            return if (forward) 0 else controls.lastIndex
        }
        val row = barRowOf(controls[current])
        val rowIndices = controls.indices.filter { barRowOf(controls[it]) == row }
        val pos = rowIndices.indexOf(current).coerceAtLeast(0)
        val next = if (forward) (pos + 1) % rowIndices.size else (pos - 1 + rowIndices.size) % rowIndices.size
        return rowIndices[next]
    }

    /** 上下箭头：在三行之间循环，落到目标行与当前控件同列的位置（越界钳到该行末项）。 */
    fun stepBarFocusAcrossRows(current: Int?, controls: List<BarControl>, down: Boolean): Int? {
        if (controls.isEmpty()) return null
        val rows = BarRow.entries.mapNotNull { row ->
            controls.indices.filter { barRowOf(controls[it]) == row }.takeIf { it.isNotEmpty() }
        }
        if (rows.isEmpty()) return null
        val curIdx = current?.takeIf { it in controls.indices } ?: 0
        val rowPos = rows.indexOfFirst { curIdx in it }.coerceAtLeast(0)
        val col = rows[rowPos].indexOf(curIdx).coerceAtLeast(0)
        val targetRow = rows[if (down) (rowPos + 1) % rows.size else (rowPos - 1 + rows.size) % rows.size]
        return targetRow[col.coerceIn(0, targetRow.lastIndex)]
    }

    /**
     * 落点是否在已显露的上下栏内：是则该手势归栏（栏按钮/进度滑条自己处理），
     * 翻页层不得翻页/调亮度/三区点按——否则点栏按钮时手指稍一漂移就会误翻页。
     * 栏高为实测 px（`ReaderBars` 经 `onSizeChanged` 回抛）；为 0（未测到）即不门控该侧。
     */
    fun downInBars(
        barsVisible: Boolean,
        downY: Float,
        viewH: Float,
        topBarH: Float,
        botBarH: Float,
    ): Boolean {
        if (!barsVisible) return false
        if (topBarH > 0f && downY < topBarH) return true
        if (botBarH > 0f && downY > viewH - botBarH) return true
        return false
    }

    /**
     * 单指垂直亮度手势的左右边缘宽度（dp）：从屏幕侧边往内固定这么宽一条，
     * 不再是「左右各 1/3」。三区点按（[tapZone]）仍是 1/3，两件事互不影响。
     */
    const val BRIGHTNESS_EDGE_DP = 150f

    /**
     * 亮度手势落点分区（-1 左边缘 / 0 中部 / 1 右边缘），[edgePx] 为边缘宽度（px，由 dp 换算）。
     *
     * 边缘最宽只到 1/3 屏宽：窄窗口 / 分屏下 150dp×2 可能超过屏宽，
     * 那样全屏都成了亮度区、中部点按呼不出上下栏，故夹到 `width/3` 保住中区。
     */
    fun brightnessEdgeZone(x: Float, width: Float, edgePx: Float): Int {
        if (width <= 0f) return 0
        val edge = edgePx.coerceIn(0f, width / 3f)
        return when {
            x < edge -> -1
            x > width - edge -> 1
            else -> 0
        }
    }

    /** 垂直亮度手势是否允许：仅屏幕左/右边缘且对应开关打开（单指）。 */
    fun verticalBrightnessAllowed(zone: Int, leftEnabled: Boolean, rightEnabled: Boolean): Boolean =
        (zone == -1 && leftEnabled) || (zone == 1 && rightEnabled)

    /**
     * 双指上下滑调亮度是否可用：**任意位置**，只要「双指」开关开着且没有跟随系统
     * （跟随系统时整组亮度手势全禁，单指左右两侧也一样）。
     */
    fun twoFingerBrightnessAllowed(twoEnabled: Boolean, followSystem: Boolean): Boolean =
        twoEnabled && !followSystem

    /**
     * 双指手势的起手基准：按下指针（≥2 根）的平均纵向位置。
     *
     * 取平均而不是盯某一根手指：两指各自动一点也算「一起滑」，某根手指抖一下也不会让亮度跳。
     * 没有按下指针时返回 0（调用方本来就不该在这时用）。
     */
    fun averagePressedY(pressedYs: List<Float>): Float =
        if (pressedYs.isEmpty()) 0f else pressedYs.average().toFloat()

    /** 累计纵向位移 → 亮度比例（相对屏高，向上为正，约 -1..1）。 */
    fun brightnessFrac(dy: Float, viewportHeight: Float): Float =
        if (viewportHeight > 0f) -dy / viewportHeight else 0f

    /** 亮度手势落位：起始值 + 比例×100，收敛到 [min]..[max]（默认 -50..100）。 */
    fun brightnessFromDelta(
        start: Int,
        fraction: Float,
        min: Int = MIN_BRIGHTNESS,
        max: Int = MAX_BRIGHTNESS,
    ): Int = (start + fraction * 100f).roundToInt().coerceIn(min, max)

    /** 压暗遮罩 alpha（0..0.8）：亮度 < 0 时用黑遮罩把系统最暗继续压暗。 */
    fun dimAlphaOf(brightness: Int): Float =
        if (brightness < 0) (-brightness / 50f).coerceIn(0f, 0.8f) else 0f

    /** 护眼暖色遮罩 alpha：0..100 → 0..0.22（不随日/夜变化）。 */
    fun warmAlphaOf(eyeProtectionLevel: Int): Float =
        if (eyeProtectionLevel > 0) (eyeProtectionLevel / 100f) * 0.22f else 0f

    /** 底栏百分比显示（0..100 整数），复刻 `ReaderBars` 的 `(fraction*100).toInt()`。 */
    fun progressPercent(fraction: Float): Int = (fraction.coerceIn(0f, 1f) * 100).toInt()

    /**
     * 把章节内**绝对 Y** 的行窗口平移进页面坐标系：每行 yTop/yBottom 减去 [shift]。
     *
     * [ReaderHost.pageLines] 返回的行是章节全局绝对坐标（LineWindowDrawer 的"分页/滚动共用同一组绝对
     * Y"设计）；当前 [ReaderPageCanvas] 只画一页的可视窗口，故按窗口首行高度平移到本页顶端。
     */
    fun shiftToPageFrame(lines: List<DrawLine>, shift: Int): List<DrawLine> {
        if (lines.isEmpty() || shift == 0) return lines
        // E11：裁剪区随行同步平移（`shiftedBy` 单源，漏了就裁剪区错位）。
        return lines.map { it.shiftedBy(-shift) }
    }

    /**
     * 页内绘制/点按的对齐锚点 Y —— **行内容（文本行、插图）最小者**再上抬**页首缺口** [frameLead]。
     *
     * **为什么上抬**：分页预算（`Paginator.fillWholeLines`）按**绘制帧**
     * （`getPageFrameTop/Bottom`）算，帧顶 = 页首行行顶 − 页首缺口（= 上一行**帧底**，即页首元素的
     * margin-top 与页首块的 border/padding 所占的那段）。栅格尺寸恰为 `contentW × contentH`，故绘制
     * 必须与预算同一起点（帧顶）对齐：缺口画在页顶（页首装饰真画出来、不越过栅格被裁），页底留下的
     * 余量恰好是本页没装下的内容。
     *
     * **为什么盒背景/边框仍不进锚点**：[orilumn.reader.engine.laying.BoxDrawer]
     * 对本页内起始的箱子**有意**放宽到 border-box（见 `BoxDrawerPageBandTest`「页首起块顶 padding 不裁」），
     * 盒背景的 yTop 可比页首行更靠上（真机：`.fm-sidebar-block` 的 padding-top 10 + 首子块
     * `.fm-sidebar-title` 的 margin-top 65.5 + padding-top 15 ≈ 91px）。那段间距已由 [frameLead] 承担，
     * 再让盒 yTop 参与取最小就会**重复下推**整页、末行落到栅格外被裁（「最后一行只显示半行」）。
     *
     * 行/图仍取最小：纯图页（无文本行）以首图为基准，插图单独占行时它可能比其后首个文本行更靠上。
     * 背景只在**行与图都缺**（如只有盒背景的页）时兜底，避免整页空白。任一为 null 即忽略；
     * 全空回 null（调用方退回三区行为）。
     *
     * @param frameLead [ReaderHost.pageFrameLead]（宿主按 `getLineTop(首行) - getPageFrameTop(首行)`
     *   给出；默认 0 = 旧口径，此时行为与修前逐像素相同）
     */
    fun pageAnchorY(lineMin: Int?, imgMin: Int?, bgMin: Int?, frameLead: Int = 0): Int? {
        val top = listOfNotNull(lineMin, imgMin).minOrNull() ?: return bgMin
        return top - frameLead.coerceAtLeast(0)
    }

    /**
     * P4-c2u: 点按行命中（纯几何）：点按 (tapX, tapY) → (行, 段落内 x, 行内 y)，供字形反查。
     * 坐标约定（与 [ReaderPageCanvas] 绘制侧同式，错一次即整页偏，见 LinkTap 定点记录）：
     * x 为内容区相对坐标（调用方已减 contentLeft；**段落原点 = xLeft**，首行缩进留在 x 里）；
     * y 为屏坐标（行窗 `yTop - shift` 已含 contentTop，调用方不得再减）。
     * 行区间为页坐标系 [yTop-shift, yBottom-shift)；miss 回 null。
     *
     * ⚠ **首行缩进不再在这里减掉**：它参与 JUSTIFY 的拉伸基数（`slack = 版心 − 缩进 − Σadv`），
     * 落墨侧 `xs[0] == firstLineIndentPx`。命中侧若减掉缩进又按 0 起算，两端对齐的首行会整行
     * 拉伸量偏大，行末附近的点按偏向左侧的字（实测缩进 2em 时最大偏差 ≈ 一个缩进量）。
     * 现在命中与落墨吃同一个 [DrawLine.firstLineIndentPx]，缩进原样交给 `LineHitTest`。
     */
    fun tapLineAt(lines: List<DrawLine>, shift: Int, tapX: Float, tapY: Float): Triple<DrawLine, Float, Float>? {
        // 同一个 y 上可能并排着多个盒（表格一行的各格：每格都是独立 DrawLine，yTop/yBottom 相同）。
        // 只按 y 取第一条会永远命中第一格 —— 读者点 / 拖到第二格以后都落在第一格上，
        // 整表选不到最后一格（真机复报）。这里先按 y 筛，再按 x 落在谁的盒里挑谁；
        // x 落在所有盒之外（格间缝隙 / 页边）时取横向最近的一条。
        var nearest: DrawLine? = null
        var nearestDistance = Float.MAX_VALUE
        for (line in lines) {
            val top = (line.yTop - shift).toFloat()
            val bottom = (line.yBottom - shift).toFloat()
            if (tapY < top || tapY >= bottom) continue
            val left = line.xLeft.toFloat()
            val right = left + line.lineWidthPx.coerceAtLeast(1)
            if (tapX >= left && tapX < right) {
                return Triple(line, tapX - line.xLeft, tapY - top)
            }
            val distance = if (tapX < left) left - tapX else tapX - right
            if (distance < nearestDistance) {
                nearestDistance = distance
                nearest = line
            }
        }
        val line = nearest ?: return null
        val top = (line.yTop - shift).toFloat()
        return Triple(line, tapX - line.xLeft, tapY - top)
    }
}

/** 亮度手势进行中的底栏滑块状态（只持当前亮度值驱动 UI），对应 `ReaderActivity.BrightnessGestureUi`。 */
data class BrightnessGestureUi(val brightness: Int)