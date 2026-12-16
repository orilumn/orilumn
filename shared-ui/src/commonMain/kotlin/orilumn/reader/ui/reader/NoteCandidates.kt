package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import kotlin.math.max
import kotlin.math.min

/**
 * 候选的类别（`docs/批注空白区与定位-重构方案.md` §3.1）。
 *
 * 名次只按**类别 → 距离 → 上下 → 左右 → 重叠**这个字典序排，
 * 不做跨类翻盘：侧位离得再远也压过相邻，相邻压过隔行。
 */
internal enum class NoteSlotClass {
    /** 选区所在行带里、横向在选区左 / 右的区。距离按**字数**。 */
    SIDE,

    /** 紧挨选区首行上方 / 末行下方的区（含段间距区）。距离按**行数**，恒为 1。 */
    ADJACENT,

    /** 与选区相隔 2 行及以上的区。距离按行数。 */
    SKIP_LINE,
}

/**
 * 一条批注在候选框与原文之间的 **1em 通道**（方案 §4.3），存**相对框的偏移**：
 *
 * 通道是给引线留的走廊，不是批注之间的固定间隙。框在区内被挪动（竞争、排列）时，
 * 通道跟着框一起走，所以只存相对坐标；用 [at] 取回绝对矩形。
 *
 * @property left 通道左缘 − 框左缘。
 * @property top 通道上缘 − 框上缘。
 * @property right 通道右缘 − 框左缘。
 * @property bottom 通道下缘 − 框上缘。
 */
internal data class NoteCorridor(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
) {
    /** 框落在 [rect] 时的通道（页坐标）。 */
    fun at(rect: Rect): Rect =
        Rect(rect.left + left, rect.top + top, rect.left + right, rect.top + bottom)
}

/**
 * 一条批注落在一个空白区的结果（纯几何，方案 §3）。
 *
 * 只服务**排序**与**落位**：单区竞争（§4.1）用 [corridor] 判断「这条框有没有占住别人的
 * 1em 通道」；合并 L 形与引线在后面几步做。
 *
 * @property annotationId 批注 id（竞争与回填用）。
 * @property regionId 来自哪个区（[NoteBlankRegion.id]）。
 * @property rect 批注框（已按行数定好高、按 1em 规则定好横向）。
 * @property side 框相对原文的方向。
 * @property charDistance 侧位的字数距离（其他类别为 0）。
 * @property lineDistance 相邻 / 隔行的行数距离（侧位为 0）。
 * @property overlapX 框与原文在 x 轴上的重叠长度（0 = 没有重叠）。
 * @property anchorLine 基线对齐用的正文行下标；`-1` = 该区没有锚定行（空行区 / 段间距区）。
 * @property lines 批注排了几行。
 * @property corridor 这条批注自己的 1em 通道（方案 §4.3）。
 * @property segments 跨区合并时的各段（方案 §3.5；空 = 单区候选）。[rect] 是各段的并集。
 */
internal data class NoteSlotCandidate(
    val annotationId: Long,
    val regionId: Int,
    val rect: Rect,
    val side: NoteSide,
    val slotClass: NoteSlotClass,
    val charDistance: Int = 0,
    val lineDistance: Int = 0,
    /**
     * 侧位的行优先级：0 = 选区指定的那一行（左侧首行 / 右侧末行），1 = 选区其他行（§3.2）。
     * 先比距离，同距时指定行先取。
     */
    val sideLineRank: Int = 0,
    val overlapX: Float = 0f,
    val anchorLine: Int = -1,
    val lines: Int = 1,
    val corridor: NoteCorridor = NoteCorridor(),
    val segments: List<NoteSlotSegment> = emptyList(),
) {
    /**
     * 框被区内的竞争挪到 [newRect] 时的候选：各段跟着平移，[corridor] 存的是相对偏移，不用改。
     */
    fun at(newRect: Rect): NoteSlotCandidate {
        if (newRect == rect) return this
        val dx = newRect.left - rect.left
        val dy = newRect.top - rect.top
        return copy(
            rect = newRect,
            segments = segments.map { it.copy(rect = it.rect.translate(dx, dy)) },
        )
    }
}

/** 竖直候选的中间结果：方向 + 框 + 行数。 */
private class VerticalSlot(val side: NoteSide, val rect: Rect, val lines: Int)

/**
 * 方案 §3.2 的候选排序：类别 → 距离 → 上优先下 → 右优先左 → 与原文 x 轴重叠大的优先 → 区序号。
 *
 * 侧位之间比字数、相邻 / 隔行比行数；「上 / 下」对侧位无意义（两侧都算 0），
 * 「左 / 右」对上下候选无意义，所以这两项只会真正分出先后。
 */
internal fun noteSlotOrder(): Comparator<NoteSlotCandidate> =
    compareBy(
        { it.slotClass.ordinal },
        { if (it.slotClass == NoteSlotClass.SIDE) it.charDistance else it.lineDistance },
        { it.sideLineRank },
        { if (it.side.isAboveSlot) 0 else 1 },
        { if (it.side.isRightSlot) 0 else 1 },
        { -it.overlapX },
        // 同一条链上，单区候选排在跨区合并之前（§3.6：合并是放不下时的退路）。
        { if (it.segments.isEmpty()) 0 else 1 },
        { it.regionId },
        { it.rect.top },
    )

/**
 * 把一条批注的所有候选位置按名次排好（方案 §3.1～§3.3）。
 *
 * 只收**整句放得下**的位置：合并（§3.5）是下一步的事，这一版放不下就直接不生成候选。
 * 1em 规则在这里落地：
 *
 * - 侧位：`note.right ≤ 行墨迹左缘 − 1em` / `note.left ≥ 行墨迹右缘 + 1em`；
 * - 相邻：右上 / 右下 `note.left ≥ x1 + 1em`，左上 / 左下 `note.right ≤ x2 − 1em`；
 * - 正上 / 正下只在原文贴行首 / 行末、错不开 1em 时生成；
 * - 隔行只有上 / 下，横向尽量与原文重叠（`note.left = x1`，再夹进区里）。
 *
 * 纵向按基线对齐（§3.4）：侧位与下方用**首行**基线，上方用**末行**基线；
 * 空行区 / 段间距区没有锚定行，改为贴住靠原文那一侧的区边。
 *
 * @param ink 这条批注在本页的墨迹（[NoteInk.charStart] / [charEnd] 缺省时字数距离按 0）。
 * @param lines 本页正文行（要含空行：`pageTextLines(includeBlankLines = true)`）。
 * @param metrics 旁注像素度量。
 */
internal fun noteSlotCandidates(
    ink: NoteInk,
    lines: List<NoteTextLine>,
    regions: List<NoteBlankRegion>,
    metrics: NoteMetrics,
    sizer: NoteTextSizer = EstimatedNoteTextSizer,
): List<NoteSlotCandidate> {
    if (ink.rects.isEmpty() || lines.isEmpty() || regions.isEmpty()) return emptyList()
    val x1 = ink.rects.minOf { it.left }
    val x2 = ink.rects.maxOf { it.right }
    val selLines = lines.indices.filter { i ->
        val l = lines[i].rect
        ink.rects.any { it.center.y >= l.top && it.center.y <= l.bottom }
    }
    if (selLines.isEmpty()) return emptyList()
    val first = selLines.first()
    val last = selLines.last()
    val gap = metrics.nearGapX
    val out = ArrayList<NoteSlotCandidate>(regions.size * 2)

    // ── 侧位：所有选区行都看；左侧首行、右侧末行作为指定的那一行（§3.2），
    // 先比字数距离，同距时指定行先取。
    val designated = mapOf(NoteSide.LEFT to first, NoteSide.RIGHT to last)
    fun addSide(lineIndex: Int, side: NoteSide) {
        val line = lines[lineIndex]
        val rects = inkOnLine(ink.rects, line) ?: return
        val inkLeft = rects.minOf { it.left }
        val inkRight = rects.maxOf { it.right }
        val rank = if (designated.getValue(side) == lineIndex) 0 else 1
        for (region in regions) {
            if (region.kind != NoteRegionKind.LINE_SIDE || region.lineIndex != lineIndex) continue
            val area = region.rect
            if (side == NoteSide.LEFT) {
                if (area.right > inkLeft + NOTE_GEOM_EPS) continue
                // 左侧：框右缘贴住「行墨迹左缘 − 1em」（§3.3）。区在行首外时用本行首字墨迹；
                // 区落在一行内部（表格格间 / 行内空档）时，区右缘本身就是那一刻切出空档的字缘。
                val outside = area.right <= line.inkLeft + NOTE_GEOM_EPS
                val near = if (outside) line.inkLeft else area.right
                val right = min(area.right, near - gap)
                if (right - area.left <= 1f) continue
                addSideRegionSlots(
                    out, region, ink, regions, metrics, sizer, x1, x2,
                    lineIndex = lineIndex, line = line, lines = lines, side = NoteSide.LEFT,
                    edge = right, maxW = right - area.left, inkNear = near, lineRank = rank,
                )
            } else {
                if (area.left < inkRight - NOTE_GEOM_EPS) continue
                // 右侧：框左缘贴住「行墨迹右缘 + 1em」（§3.3）。区在行末外时用本行末字墨迹
                // （批注挨着句号也留足 1em）；区落在一行内部时用区左缘。
                val outside = area.left >= line.inkRight - NOTE_GEOM_EPS
                val near = if (outside) line.inkRight else area.left
                val left = max(area.left, near + gap)
                if (area.right - left <= 1f) continue
                addSideRegionSlots(
                    out, region, ink, regions, metrics, sizer, x1, x2,
                    lineIndex = lineIndex, line = line, lines = lines, side = NoteSide.RIGHT,
                    edge = left, maxW = area.right - left, inkNear = near, lineRank = rank,
                )
            }
        }
    }
    for (i in selLines) addSide(i, NoteSide.LEFT)
    for (i in selLines) addSide(i, NoteSide.RIGHT)

    // ── 相邻 / 隔行：区在选区上方还是下方、隔几行。
    val atLineEdge = atLineEdge(ink, lines, first, last)
    for (region in regions) {
        val area = region.rect
        if (region.kind == NoteRegionKind.LINE_SIDE &&
            region.lineIndex in first..last
        ) {
            continue // 与选区同一行的区已经在侧位里处理
        }
        val above = if (region.kind == NoteRegionKind.PARAGRAPH_GAP) {
            if (region.lineIndex + 1 <= first) first - region.lineIndex else 0
        } else {
            if (region.lineIndex < first) first - region.lineIndex else 0
        }
        val below = if (region.kind == NoteRegionKind.PARAGRAPH_GAP) {
            if (region.lineIndex >= last) region.lineIndex - last + 1 else 0
        } else {
            if (region.lineIndex > last) region.lineIndex - last else 0
        }
        val aboveOk = above >= 1
        val belowOk = below >= 1
        if (!aboveOk && !belowOk) continue
        if (aboveOk) {
            addVertical(
                out, region, ink, lines, metrics, sizer, x1, x2,
                distance = above, isAbove = true, atLineEdge = atLineEdge,
            )
        }
        if (belowOk) {
            addVertical(
                out, region, ink, lines, metrics, sizer, x1, x2,
                distance = below, isAbove = false, atLineEdge = atLineEdge,
            )
        }
    }

    return out.sortedWith(noteSlotOrder())
}

private fun slot(
    region: NoteBlankRegion,
    annotationId: Long,
    x1: Float,
    x2: Float,
    side: NoteSide,
    slotClass: NoteSlotClass,
    rect: Rect,
    charDistance: Int = 0,
    lineDistance: Int = 0,
    anchorLine: Int = -1,
    boxLines: Int,
    corridor: Rect,
    sideLineRank: Int = 0,
): NoteSlotCandidate {
    val overlap = max(0f, min(rect.right, x2) - max(rect.left, x1))
    return NoteSlotCandidate(
        annotationId = annotationId,
        regionId = region.id,
        rect = rect,
        side = side,
        slotClass = slotClass,
        charDistance = charDistance,
        lineDistance = lineDistance,
        sideLineRank = sideLineRank,
        overlapX = overlap,
        anchorLine = anchorLine,
        lines = boxLines,
        corridor = corridorOf(rect, corridor),
    )
}

/**
 * 侧位的一段：整句放得下就直接出候选；放不下就向下并区排成 L（§3.5）。
 *
 * @param edge 框贴住字的那条边：左侧是框右缘，右侧是框左缘。
 * @param inkNear 那条边对应的字墨迹缘（左侧 = 墨迹左缘，右侧 = 墨迹右缘）：1em 通道从这里算起。
 */
private fun addSideRegionSlots(
    out: MutableList<NoteSlotCandidate>,
    region: NoteBlankRegion,
    ink: NoteInk,
    regions: List<NoteBlankRegion>,
    metrics: NoteMetrics,
    sizer: NoteTextSizer,
    x1: Float,
    x2: Float,
    lineIndex: Int,
    line: NoteTextLine,
    lines: List<NoteTextLine>,
    side: NoteSide,
    edge: Float,
    maxW: Float,
    inkNear: Float,
    lineRank: Int = 0,
) {
    val gap = metrics.nearGapX
    val area = region.rect
    val charDistance = if (side == NoteSide.LEFT) {
        charDistanceToStart(ink.charStart, line)
    } else {
        charDistanceToEnd(ink.charEnd, line)
    }
    val box = noteBoxFit(ink.text, metrics, maxW, area.height, sizer, completeOnly = true)
    if (box.complete) {
        val top = clampTop(line.baseline - (metrics.inkTopInset + metrics.inkH), box.height, area)
        val rect = if (side == NoteSide.LEFT) {
            Rect(edge - box.width, top, edge, top + box.height)
        } else {
            Rect(edge, top, edge + box.width, top + box.height)
        }
        val corridor = if (side == NoteSide.LEFT) {
            Rect(inkNear - gap, top, inkNear, top + box.height)
        } else {
            Rect(inkNear, top, inkNear + gap, top + box.height)
        }
        out += slot(
            region, ink.annotationId, x1, x2, side, NoteSlotClass.SIDE, rect,
            charDistance = charDistance,
            anchorLine = lineIndex,
            boxLines = box.lines,
            corridor = corridor,
            sideLineRank = lineRank,
        )
        return
    }
    // 整句排不进一个区：先量出这一段排几行，再向下并入相邻区（§3.5）。
    val partial = noteBoxFit(ink.text, metrics, maxW, area.height, sizer)
    if (partial.lines <= 0 || partial.shownChars <= 0) return
    val top = clampTop(line.baseline - (metrics.inkTopInset + metrics.inkH), partial.height, area)
    val rect = if (side == NoteSide.LEFT) {
        Rect(edge - partial.width, top, edge, top + partial.height)
    } else {
        Rect(edge, top, edge + partial.width, top + partial.height)
    }
    val corridor = if (side == NoteSide.LEFT) {
        Rect(inkNear - gap, top, inkNear, top + partial.height)
    } else {
        Rect(inkNear, top, inkNear + gap, top + partial.height)
    }
    out += mergeNoteDown(
        ink = ink,
        regions = regions,
        lines = lines,
        chainFrom = region,
        side = side,
        x1 = x1,
        x2 = x2,
        firstRect = rect,
        firstBox = partial,
        charDistance = charDistance,
        anchorLine = lineIndex,
        corridor = corridor,
        metrics = metrics,
        sizer = sizer,
        lineRank = lineRank,
    ) ?: return
}

/** 绝对通道矩形 → 相对框的偏移（竞争时框挪动，通道跟着走）。 */
internal fun corridorOf(rect: Rect, corridor: Rect): NoteCorridor =
    if (corridor.width <= 0f && corridor.height <= 0f) {
        NoteCorridor()
    } else {
        NoteCorridor(
            left = corridor.left - rect.left,
            top = corridor.top - rect.top,
            right = corridor.right - rect.left,
            bottom = corridor.bottom - rect.top,
        )
    }

/**
 * 竖直方向（上 / 下）的候选：先按四个斜角生成，错不开 1em 时才退成正上 / 正下；隔行只有正上 / 正下。
 */
private fun addVertical(
    out: MutableList<NoteSlotCandidate>,
    region: NoteBlankRegion,
    ink: NoteInk,
    lines: List<NoteTextLine>,
    metrics: NoteMetrics,
    sizer: NoteTextSizer,
    x1: Float,
    x2: Float,
    distance: Int,
    isAbove: Boolean,
    atLineEdge: Boolean,
) {
    val area = region.rect
    val gap = metrics.nearGapX
    val em = metrics.em
    val slotClass = if (distance == 1) NoteSlotClass.ADJACENT else NoteSlotClass.SKIP_LINE
    val maxH = area.height
    val anchor = anchorLineOf(region, lines)
    val cornerSlots = ArrayList<VerticalSlot>(2)

    if (slotClass == NoteSlotClass.ADJACENT) {
        // 右上 / 右下：框左缘 = max(区左, x1 + 1em)。
        val left = max(area.left, x1 + gap)
        val maxW = area.right - left
        if (maxW > 1f) {
            val box = noteBoxFit(ink.text, metrics, maxW, maxH, sizer, completeOnly = true)
            if (box.complete) {
                val top = verticalTop(area, lines, anchor, box.lines, box.height, isAbove, metrics)
                cornerSlots += VerticalSlot(
                    if (isAbove) NoteSide.ABOVE_RIGHT else NoteSide.BELOW_RIGHT,
                    Rect(left, top, left + box.width, top + box.height),
                    box.lines,
                )
            }
        }
        // 左上 / 左下：框右缘 = min(区右, x2 − 1em)。
        val right = min(area.right, x2 - gap)
        val leftMaxW = right - area.left
        if (leftMaxW > 1f) {
            val box = noteBoxFit(ink.text, metrics, leftMaxW, maxH, sizer, completeOnly = true)
            if (box.complete) {
                val top = verticalTop(area, lines, anchor, box.lines, box.height, isAbove, metrics)
                cornerSlots += VerticalSlot(
                    if (isAbove) NoteSide.ABOVE_LEFT else NoteSide.BELOW_LEFT,
                    Rect(right - box.width, top, right, top + box.height),
                    box.lines,
                )
            }
        }
    }

    if (cornerSlots.isEmpty()) {
        // 正上 / 正下：只有隔行，或原文贴行首 / 行末、错不开 1em 时才允许（§3.1 / §5.4）。
        if (slotClass == NoteSlotClass.ADJACENT && !atLineEdge) return
        val box = noteBoxFit(ink.text, metrics, area.width, maxH, sizer, completeOnly = true)
        if (!box.complete) return
        val left = x1.coerceIn(area.left, max(area.left, area.right - box.width))
        val top = verticalTop(area, lines, anchor, box.lines, box.height, isAbove, metrics)
        cornerSlots += VerticalSlot(
            if (isAbove) NoteSide.ABOVE else NoteSide.BELOW,
            Rect(left, top, left + box.width, top + box.height),
            box.lines,
        )
    }

    for (v in cornerSlots) {
        val overlap = max(0f, min(v.rect.right, x2) - max(v.rect.left, x1))
        // 1em 通道（方案 §4.3）：角位 / 侧位是横向，正上 / 正下是纵向；贴着**框自己**那条
        // 朝原文的边，别人才不会挤进框与原文之间把引线走廊堵住。
        val corridor = when (v.side) {
            NoteSide.ABOVE_RIGHT, NoteSide.BELOW_RIGHT ->
                Rect(v.rect.left - gap, v.rect.top, v.rect.left, v.rect.bottom)
            NoteSide.ABOVE_LEFT, NoteSide.BELOW_LEFT ->
                Rect(v.rect.right, v.rect.top, v.rect.right + gap, v.rect.bottom)
            NoteSide.ABOVE ->
                Rect(v.rect.left, v.rect.bottom, v.rect.right, v.rect.bottom + em)
            else ->
                Rect(v.rect.left, v.rect.top - em, v.rect.right, v.rect.top)
        }
        out += NoteSlotCandidate(
            annotationId = ink.annotationId,
            regionId = region.id,
            rect = v.rect,
            side = v.side,
            slotClass = slotClass,
            lineDistance = distance,
            overlapX = overlap,
            anchorLine = anchor,
            lines = v.lines,
            corridor = corridorOf(v.rect, corridor),
        )
    }
}

/**
 * 竖直位置的基线对齐（§3.4）：上方用**末行**基线、下方用**首行**基线；
 * 没有锚定行（空行区 / 段间距区）时贴住靠原文那一侧的区边。
 *
 * @return 框顶 y（已夹进区里）。
 */
private fun verticalTop(
    area: Rect,
    lines: List<NoteTextLine>,
    anchor: Int,
    boxLines: Int,
    boxHeight: Float,
    isAbove: Boolean,
    metrics: NoteMetrics,
): Float {
    if (anchor < 0) {
        return if (isAbove) area.bottom - boxHeight else area.top
    }
    val baseline = lines[anchor].baseline
    val inkBottomOffset = metrics.inkTopInset + metrics.inkH +
        if (isAbove) (boxLines - 1) * metrics.lineH else 0f
    return clampTop(baseline - inkBottomOffset, boxHeight, area)
}

/** 框顶夹进区里：区比框矮时按区顶放（放不下已经在 [noteBoxFit] 里淘汰）。 */
private fun clampTop(top: Float, height: Float, area: Rect): Float =
    top.coerceIn(area.top, max(area.top, area.bottom - height))

/** 区的锚定行：空行区 / 段间距区没有锚定行（§3.4）。 */
private fun anchorLineOf(region: NoteBlankRegion, lines: List<NoteTextLine>): Int {
    if (region.kind == NoteRegionKind.PARAGRAPH_GAP) return -1
    val line = lines.getOrNull(region.lineIndex) ?: return -1
    return if (line.blank) -1 else region.lineIndex
}

/** 本行上的字墨迹。 */
private fun inkOnLine(ink: List<Rect>, line: NoteTextLine): List<Rect>? {
    val l = line.rect
    val out = ink.filter { it.center.y >= l.top && it.center.y <= l.bottom }
    return out.ifEmpty { null }
}

/** 选区到行首隔着的字数（贴行首 = 0；字数不可知时退回 0）。 */
private fun charDistanceToStart(selStart: Int, line: NoteTextLine): Int =
    if (selStart < 0 || line.charFirst < 0) 0 else max(0, selStart - line.charFirst)

/** 选区到行末隔着的字数（贴行末 = 0）。 */
private fun charDistanceToEnd(selEnd: Int, line: NoteTextLine): Int =
    if (selEnd <= 0 || line.charLast < 0) 0 else max(0, line.charLast - selEnd + 1)

/** 原文是否贴行首 / 行末（正上 / 正下的例外条件，§3.1）。 */
private fun atLineEdge(ink: NoteInk, lines: List<NoteTextLine>, first: Int, last: Int): Boolean {
    val firstLine = lines[first]
    val lastLine = lines[last]
    val atStart = ink.charStart >= 0 && firstLine.charFirst >= 0 && ink.charStart <= firstLine.charFirst
    val atEnd = ink.charEnd > 0 && lastLine.charLast >= 0 && ink.charEnd - 1 >= lastLine.charLast
    return atStart || atEnd
}

internal val NoteSide.isAboveSlot: Boolean
    get() = this == NoteSide.ABOVE || this == NoteSide.ABOVE_LEFT || this == NoteSide.ABOVE_RIGHT

internal val NoteSide.isRightSlot: Boolean
    get() = this == NoteSide.RIGHT || this == NoteSide.ABOVE_RIGHT || this == NoteSide.BELOW_RIGHT
