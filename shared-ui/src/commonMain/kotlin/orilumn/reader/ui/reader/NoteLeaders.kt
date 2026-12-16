package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 给一条**落好位**的候选生成引线（`docs/批注空白区与定位-重构方案.md` §5）。
 *
 * 新路径不再像旧 `routeNoteArrow` 那样在整页障碍里搜索线型：候选生成时已经把 1em 通道与
 * 空白区留出来了，引线只在通道里走，所以线型由框与原文的几何直接决定：
 *
 * - **侧位**（左 / 右）：一条横线；
 * - **正上 / 正下**：一条竖线；原文贴行首 / 行末、框又伸进页边距时，改走页边距里的一条 1/4 弧；
 * - **相邻角位**：框边正好在 1em 边界上 → 1/4 椭圆弧；超过 1em → 先横后竖；
 *   横向与原文重叠（错开不足 1em）→ 直接竖线；
 * - **隔行**：横向错开时同样先横后竖，不画弧（§5.2）。
 *
 * 起点在框**朝原文那一侧**：单行批注取框中线，多行批注取离原文最近那一行的竖中线
 * （2026-12-11 定口）；合并 L 形从**离原文最近的那一段**起笔（§3.5 第 6 条）。
 * 落点守 0.5em 收角带：竖着进的取离选区角半个字的位置，横着进的取目标行墨迹的竖中线。
 *
 * @param candidate 落好位的候选（[NoteSlotCandidate.rect] 与 `segments` 都是最终位置）。
 * @param ink 这条批注在本页的墨迹。
 * @param lines 本页正文行（与生成候选时同一份，要含空行）。
 * @param metrics 旁注像素度量。
 * @param bounds 可放批注的横向范围（已扣屏幕边）：页边距绕行沿它的边跑，没传时不做绕行。
 */
internal fun noteLeaderFor(
    candidate: NoteSlotCandidate,
    ink: NoteInk,
    lines: List<NoteTextLine>,
    metrics: NoteMetrics,
    bounds: Rect? = null,
): NoteArrow? {
    if (ink.rects.isEmpty() || lines.isEmpty()) return null
    val selection = unionOfRects(ink.rects) ?: return null
    val selLines = lines.indices.filter { i ->
        val l = lines[i].rect
        ink.rects.any { it.center.y >= l.top && it.center.y <= l.bottom }
    }
    if (selLines.isEmpty()) return null
    val first = selLines.first()
    val last = selLines.last()
    val targetIndex = when (candidate.side) {
        NoteSide.ABOVE, NoteSide.ABOVE_LEFT, NoteSide.ABOVE_RIGHT -> first
        NoteSide.BELOW, NoteSide.BELOW_LEFT, NoteSide.BELOW_RIGHT -> last
        // 多行选区的侧位：位置可能由首行 / 末行任一圈定下来，引线按旧规则第 6 条
        // 指离框更近的那一头（那一头线更短）；单行选区仍指自己锚定那一行。
        NoteSide.LEFT, NoteSide.RIGHT ->
            if (last > first) {
                noteArrowRow(candidate.rect, ink.rects, lines, candidate.anchorLine)
                    .takeIf { it in lines.indices } ?: first
            } else {
                candidate.anchorLine.takeIf { it in lines.indices } ?: first
            }
        else -> candidate.anchorLine.takeIf { it in lines.indices } ?: first
    }
    val target = inkOnRow(ink.rects, lines[targetIndex])?.let(::unionOfRects) ?: selection
    val piece = nearestLeaderPiece(candidate, target) ?: return null
    val pieceLines = nearestPieceLines(candidate, piece)
    return when (candidate.side) {
        NoteSide.LEFT -> sideLeader(piece, target, pieceLines, metrics, rightSide = false)
        NoteSide.RIGHT -> sideLeader(piece, target, pieceLines, metrics, rightSide = true)
        NoteSide.ABOVE, NoteSide.BELOW -> {
            val above = candidate.side == NoteSide.ABOVE
            marginLeader(candidate, ink, lines, first, last, selection, piece, target, metrics, bounds)
                ?: verticalLeader(piece, target, above)
        }
        NoteSide.ABOVE_LEFT, NoteSide.ABOVE_RIGHT,
        NoteSide.BELOW_LEFT, NoteSide.BELOW_RIGHT ->
            cornerLeader(candidate, piece, target, selection, pieceLines, metrics)
        NoteSide.OTHER -> null
    }
}

/**
 * 合并 L 形从离原文最近的那一段起笔（§3.5 第 6 条）。
 *
 * 各段按纵向离目标行的距离取最近；单区候选就是自己的框。段数 / 行数取那一段自己的
 * （多行批注的左右出线高度按段内行数算，不按整个并集）。
 */
private fun nearestLeaderPiece(candidate: NoteSlotCandidate, target: Rect): Rect? {
    if (candidate.segments.isEmpty()) return candidate.rect
    return candidate.segments.minByOrNull { verticalGap(it.rect, target) }?.rect
}

private fun nearestPieceLines(candidate: NoteSlotCandidate, piece: Rect): Int {
    if (candidate.segments.isEmpty()) return candidate.lines
    return candidate.segments.firstOrNull { it.rect == piece }?.lines ?: candidate.lines
}

private fun verticalGap(r: Rect, target: Rect): Float = when {
    r.bottom <= target.top -> target.top - r.bottom
    r.top >= target.bottom -> r.top - target.bottom
    else -> 0f
}

/**
 * 侧位：一条横线。从框朝原文那条竖边出去，落到目标行墨迹的近侧边缘。
 *
 * @param boxLines 这一段框里排了几行：多行时从离原文最近那一行的竖中线出线。
 */
private fun sideLeader(
    piece: Rect,
    target: Rect,
    boxLines: Int,
    metrics: NoteMetrics,
    rightSide: Boolean,
): NoteArrow? {
    val startX = if (rightSide) piece.left else piece.right
    val endX = if (rightSide) target.right else target.left
    // 框没落在原文那一侧（输入不一致）：不画一条反着穿的线。
    if (if (rightSide) endX > startX + NOTE_GEOM_EPS else endX < startX - NOTE_GEOM_EPS) return null
    val y = sideExitY(piece, target, boxLines, metrics)
    return NoteArrow.Straight(Offset(startX, y), Offset(endX, y))
}

/**
 * 左右出线的高度：单行取框中线；多行取离原文最近那一行的竖中线（2026-12-11 定口）。
 * 再夹进「框与目标行墨迹的纵向交集」，保证这条横线同时落在框边与字上。
 */
private fun sideExitY(piece: Rect, target: Rect, boxLines: Int, metrics: NoteMetrics): Float {
    val aim = nearestRowCenter(piece, target, boxLines, metrics)
    val inset = min(metrics.em * 0.5f, target.height * 0.5f)
    val lo = max(piece.top + 0.5f, target.top + inset)
    val hi = min(piece.bottom - 0.5f, target.bottom - inset)
    return if (lo <= hi) aim.coerceIn(lo, hi) else target.center.y.coerceIn(piece.top, piece.bottom)
}

/**
 * 角位从**框的侧边**横着出去时的出口高度：单行取框中线、多行取离原文最近那一行的
 * 竖中线（2026-12-11 定口，四角与收成的弧都算）；只夹在框内，不需要落在目标行的纵向范围内
 * ——弧 / 折线的竖段本来就负责从出口落到字上。
 */
private fun cornerExitY(piece: Rect, target: Rect, boxLines: Int, metrics: NoteMetrics): Float {
    val aim = nearestRowCenter(piece, target, boxLines, metrics)
    val lo = piece.top + 0.5f
    val hi = max(lo, piece.bottom - 0.5f)
    return aim.coerceIn(lo, hi)
}

/** 单行取框中线；多行取离原文最近那一行的竖中线。 */
private fun nearestRowCenter(piece: Rect, target: Rect, boxLines: Int, metrics: NoteMetrics): Float {
    if (boxLines <= 1) return piece.center.y
    val row = (0 until boxLines).minByOrNull { i ->
        abs(piece.top + metrics.lineH * (i + 0.5f) - target.center.y)
    } ?: 0
    return piece.top + metrics.lineH * (row + 0.5f)
}

/** 正上 / 正下：一条竖线，横向落在框与目标行墨迹的重叠段里。 */
private fun verticalLeader(piece: Rect, target: Rect, above: Boolean): NoteArrow {
    val x = verticalExitX(piece, target)
    val startY = if (above) piece.bottom else piece.top
    val endY = if (above) target.top else target.bottom
    return NoteArrow.Straight(Offset(x, startY), Offset(x, endY))
}

/** 竖线的横向落点：框与目标行墨迹的横向重叠中点；没有重叠时取框心在墨迹上的最近点。 */
private fun verticalExitX(piece: Rect, target: Rect): Float {
    val lo = max(piece.left, target.left)
    val hi = min(piece.right, target.right)
    return if (hi >= lo) (lo + hi) / 2f else piece.center.x.coerceIn(target.left, target.right)
}

/**
 * 相邻 / 隔行的角位（§5.2）：
 *
 * - 横向与原文重叠（错开不足 1em）→ 直接一条竖线；
 * - 框朝原文那条边正好在 1em 边界上 → 1/4 椭圆弧（横半径 = 横段、竖半径 = 竖段）；
 * - 超过 1em → 先横后竖的两段折线；
 * - 隔行（[NoteSlotClass.SKIP_LINE]）横向错开时同样先横后竖，不画弧。
 */
private fun cornerLeader(
    candidate: NoteSlotCandidate,
    piece: Rect,
    target: Rect,
    selection: Rect,
    boxLines: Int,
    metrics: NoteMetrics,
): NoteArrow? {
    val em = metrics.em
    val above = candidate.side.isAboveSlot
    val rightSide = candidate.side.isRightSlot
    val inkEdge = if (above) target.top else target.bottom
    val boxEdgeY = if (above) piece.bottom else piece.top
    // 框朝原文那条边离选区边多远：正好 1em 走弧；超过 1em 折线；不足 1em（叠进选区）直接竖线。
    val offset = if (rightSide) piece.left - selection.left else selection.right - piece.right
    if (offset < em - NOTE_GEOM_EPS) {
        val x = verticalExitX(piece, target)
        return NoteArrow.Straight(Offset(x, boxEdgeY), Offset(x, inkEdge))
    }
    val startX = if (rightSide) piece.left else piece.right
    val startY = cornerExitY(piece, target, boxLines, metrics)
    val landX = cornerLandingX(target, selection, rightSide, em)
    val atOneEm = abs(offset - em) <= NOTE_GEOM_EPS
    val arc = atOneEm && candidate.slotClass == NoteSlotClass.ADJACENT
    if (arc) {
        val start = Offset(startX, startY)
        val end = Offset(landX, inkEdge)
        if (abs(end.y - start.y) > NOTE_GEOM_EPS && abs(end.x - start.x) > NOTE_GEOM_EPS) {
            return NoteArrow.Arc(start, end, startHorizontal = true)
        }
    }
    return elbow(
        listOf(
            Offset(startX, startY),
            Offset(landX, startY),
            Offset(landX, inkEdge),
        ),
    )
}

/**
 * 角位的横向着陆点：先取选区靠这一侧的那个角、往里半个字（规则第 4 条的收角带），
 * 再夹进目标行墨迹的同一区间；目标行比 1em 还窄时取它的中点。
 */
private fun cornerLandingX(target: Rect, selection: Rect, rightSide: Boolean, em: Float): Float {
    val inset = min(em * 0.5f, target.width * 0.5f)
    val lo = target.left + inset
    val hi = target.right - inset
    val want = if (rightSide) selection.left + em * 0.5f else selection.right - em * 0.5f
    return if (lo <= hi) want.coerceIn(lo, hi) else target.center.x
}

/**
 * 原文贴行首 / 行末、框伸进了页边距时的绕行（§5.4）：沿页边距竖着走一段，再横着扎进
 * 首字 / 末字的侧面；整个直角收成一截 1/4 椭圆弧（起点切线竖直、终点切线水平）。
 *
 * 条件都满足才启用，否则返回 `null` 让调用方退回正上 / 正下：
 * - 候选是正上 / 正下，原文贴行首或行末（整行选区取离框更近的一侧）；
 * - 框靠页边距那一头真的伸到了可用范围的边上（一个走廊宽）；
 * - 页边距走廊够宽（离字缘至少 1/4 字）。
 */
private fun marginLeader(
    candidate: NoteSlotCandidate,
    ink: NoteInk,
    lines: List<NoteTextLine>,
    first: Int,
    last: Int,
    selection: Rect,
    piece: Rect,
    target: Rect,
    metrics: NoteMetrics,
    bounds: Rect?,
): NoteArrow? {
    if (bounds == null) return null
    if (candidate.side != NoteSide.ABOVE && candidate.side != NoteSide.BELOW) return null
    val em = metrics.em
    val side = marginSide(ink, lines, first, last, selection, piece)
    if (side == 0) return null
    val marginX = if (side < 0) bounds.left else bounds.right
    val room = if (side < 0) {
        if (piece.left > marginX + NOTE_GEOM_EPS) return null
        target.left - marginX
    } else {
        if (piece.right < marginX - NOTE_GEOM_EPS) return null
        marginX - target.right
    }
    if (room < em * 0.25f) return null
    val yLo = target.top + em * 0.25f
    val yHi = target.bottom - em * 0.25f
    val y = if (yLo <= yHi) target.center.y.coerceIn(yLo, yHi) else target.center.y
    val above = candidate.side == NoteSide.ABOVE
    val start = Offset(marginX, if (above) piece.bottom else piece.top)
    val end = Offset(if (side < 0) target.left else target.right, y)
    if (abs(end.x - start.x) <= NOTE_GEOM_EPS || abs(end.y - start.y) <= NOTE_GEOM_EPS) {
        return NoteArrow.Straight(start, end)
    }
    return NoteArrow.Arc(start, end, startHorizontal = false)
}

/**
 * 走哪一侧的页边距：贴行首走左、贴行末走右；整行都贴时取离框更近的那一侧。
 * 都不贴时返回 0（不用这条例外）。
 */
private fun marginSide(
    ink: NoteInk,
    lines: List<NoteTextLine>,
    first: Int,
    last: Int,
    selection: Rect,
    piece: Rect,
): Int {
    val firstLine = lines[first]
    val lastLine = lines[last]
    val atStart = ink.charStart >= 0 && firstLine.charFirst >= 0 &&
        ink.charStart <= firstLine.charFirst
    val atEnd = ink.charEnd > 0 && lastLine.charLast >= 0 &&
        ink.charEnd - 1 >= lastLine.charLast
    return when {
        atStart && atEnd -> if (piece.center.x < selection.center.x) -1 else 1
        atStart -> -1
        atEnd -> 1
        else -> 0
    }
}

/** 去掉零长段与共线拐点；只剩一段时退回直线。 */
private fun elbow(points: List<Offset>): NoteArrow? {
    val kept = ArrayList<Offset>(points.size)
    for (p in points) {
        val last = kept.lastOrNull()
        if (last != null && abs(last.x - p.x) <= NOTE_GEOM_EPS && abs(last.y - p.y) <= NOTE_GEOM_EPS) {
            continue
        }
        kept += p
    }
    var i = 1
    while (i < kept.size - 1) {
        val a = kept[i - 1]
        val b = kept[i]
        val c = kept[i + 1]
        val vertical = abs(a.x - b.x) <= NOTE_GEOM_EPS && abs(b.x - c.x) <= NOTE_GEOM_EPS
        val horizontal = abs(a.y - b.y) <= NOTE_GEOM_EPS && abs(b.y - c.y) <= NOTE_GEOM_EPS
        if (vertical || horizontal) kept.removeAt(i) else i++
    }
    return when {
        kept.size >= 3 -> NoteArrow.Elbow(kept)
        kept.size == 2 -> NoteArrow.Straight(kept[0], kept[1])
        else -> null
    }
}

/** 这一行上有墨迹的那几个矩形（按中心点判行）。 */
private fun inkOnRow(ink: List<Rect>, line: NoteTextLine): List<Rect>? {
    val l = line.rect
    val out = ink.filter { it.center.y >= l.top && it.center.y <= l.bottom }
    return out.ifEmpty { null }
}

/** 一组矩形的最小外接矩形。 */
private fun unionOfRects(rects: List<Rect>): Rect? {
    if (rects.isEmpty()) return null
    var left = rects[0].left
    var top = rects[0].top
    var right = rects[0].right
    var bottom = rects[0].bottom
    for (r in rects) {
        left = min(left, r.left)
        top = min(top, r.top)
        right = max(right, r.right)
        bottom = max(bottom, r.bottom)
    }
    return Rect(left, top, right, bottom)
}
