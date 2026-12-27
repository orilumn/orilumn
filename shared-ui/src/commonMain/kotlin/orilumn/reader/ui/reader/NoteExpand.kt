package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import kotlin.math.max
import kotlin.math.min

/**
 * 单区放不下整句时，逐个串**连续空白区**向外扩出一个矩形框
 * （2026-12-17 用户定口，取代已作废的「跨区合并 L 形」草案，见
 * `docs/批注空白区与定位-重构方案.md` §3.5）：
 *
 * - 框永远是**一个矩形**：取已串各区并集里的最大矩形——横向取各区的**交集**
 *   （于是框永远不压任何一行正文的墨迹），纵向从首区上缘接到末区下缘；
 *   文字在框内整体折行（[noteBoxFit]），不再逐段续排、不再有 L 形外轮廓；
 * - 逐个向外扩展：侧位 / 正下向下、正上向上，直到整句放得下为止；
 *   只串**上下连续**的区（相邻行带在行间空档里重叠；中间隔着一行不连续的区就不串，
 *   也不从它身上跳过去）；
 * - **顶满版心的行切断连续性**（2026-12-17 用户定口）：某一行在链侧的墨迹顶到版心缘时，
 *   那一侧的空白只剩页边距——链停在这一行，既不并进它的行带、也不跳过它往后串
 *   （「仅页边距可扩展时不使用」）；
 * - 链资格沿用旧口径：同侧（左 / 右 / 整行）、横向与当前框有重叠。
 */

/**
 * 从 [start] 起沿 [down] 方向串连续空白区，扩出放得下整句的矩形框。
 *
 * 每一步取「延伸最远且横向交集最大」的候选区，把框扩成并集里的最大矩形，
 * 再用 [noteBoxFit]（completeOnly）复核整句放不放得下；放得下、且**基线对齐后的
 * 实际框仍落在框内**（透明框按字墨迹量，见 [verticalAlignmentFits]；否则 [verticalTop]
 * 的夹取会把基线对齐静默丢掉）才返回这个框；串无可串时退回第一个放得下的框
 * （旧口径，候选不丢）。
 * 中途任何一步没有可串的区、或交集塌成零宽，整条扩展作废（返回 `null`，
 * 调用方换下一个候选；整页都扩不出就折叠成小图标，§3.6）。
 *
 * @param start 起点区（单区候选排不下整句的那一个）。
 * @param down `true` 向下扩（侧位 / 正下 / 下角落），`false` 向上扩（上角 / 正上）。
 * @param x1 / @param x2 选区左右缘：判「同侧 / 整行」资格用。
 * @param contentLeft / @param contentRight 版心左右缘：判「顶满版心的行」用。
 * @param anchorBaseline 竖直对齐基线（锚定行或推算行）；给定时要求框能无夹取地按它落位。
 * @param isAbove 竖直方向是否在原文上方（决定 [verticalTop] 用首行还是末行基线）。
 * @return 放得下整句的矩形框（页坐标）；扩不出来返回 `null`。
 */
internal fun expandNoteRegionFrame(
    ink: NoteInk,
    regions: List<NoteBlankRegion>,
    lines: List<NoteTextLine>,
    start: NoteBlankRegion,
    down: Boolean,
    x1: Float,
    x2: Float,
    contentLeft: Float,
    contentRight: Float,
    metrics: NoteMetrics,
    sizer: NoteTextSizer,
    anchorBaseline: Float? = null,
    isAbove: Boolean = false,
): Rect? {
    val content = ink.text.trim()
    if (content.isEmpty()) return null
    val chainSide = chainSideOf(start, x1, x2)
    // 顶满版心的行（按链侧判）：链到它为止，不并它的行带、也不跳过它。
    // 段间距 / 页边距带的 lineIndex 是**邻行**（向下时在区上方），链已经越过它，
    // 它的满行不该挡住同行号的页边距带——向下从邻行的下一行起查。
    val limitFrom = if (down && (start.kind == NoteRegionKind.PARAGRAPH_GAP ||
        start.kind == NoteRegionKind.PAGE_MARGIN)) start.lineIndex + 1 else start.lineIndex
    val limit = fullLineLimit(lines, limitFrom, down, chainSide, contentLeft, contentRight)
    var frame = start.rect
    val chained = HashSet<Int>(regions.size.coerceAtLeast(1))
    chained += start.id
    // 第一个「capacity 放得下」的框（旧口径）留作退路：链串不到「框得住框」时用它，
    // 不弄丢候选（2026-12-25）。
    var fallback: Rect? = null
    while (true) {
        var best: NoteBlankRegion? = null
        var bestFrame: Rect? = null
        for (region in regions) {
            if (region.id in chained) continue
            // 顶满版心的行切断连续性：链侧顶满的行及其之后的区都不串。
            // 同行号的段间距 / 页边距带坐在满行**下方**（向下时）或**上方**的邻行之间，
            // 链已越过那一行——只挡它自己的行带区，不挡同行号的段间距 / 页边距带。
            if (down) {
                if (region.lineIndex > limit ||
                    (region.lineIndex == limit && region.kind == NoteRegionKind.LINE_SIDE)
                ) continue
            } else {
                if (region.lineIndex < limit ||
                    (region.lineIndex == limit && region.kind == NoteRegionKind.LINE_SIDE)
                ) continue
            }
            // 上下连续：新区的上缘不越过当前框的下缘（向下时），且确实往下伸出框外。
            // 中间隔着一行没有区的行带时，那一行的墨迹横在中间——不串、也不跳过。
            if (down) {
                if (region.rect.top > frame.bottom + NOTE_GEOM_EPS) continue
                if (region.rect.bottom <= frame.bottom + NOTE_GEOM_EPS) continue
            } else {
                if (region.rect.bottom < frame.top - NOTE_GEOM_EPS) continue
                if (region.rect.top >= frame.top - NOTE_GEOM_EPS) continue
            }
            // 横向与当前框有重叠（交集才有意义）。
            if (region.rect.left >= frame.right - NOTE_GEOM_EPS ||
                region.rect.right <= frame.left + NOTE_GEOM_EPS
            ) {
                continue
            }
            if (!expandChainEligible(region, chainSide, x1, x2)) continue
            // 扩完的框 = 并集里的最大矩形：横向交集、纵向接上。
            val extended = Rect(
                max(frame.left, region.rect.left),
                min(frame.top, region.rect.top),
                min(frame.right, region.rect.right),
                max(frame.bottom, region.rect.bottom),
            )
            if (extended.width <= 1f || extended.height <= 0f) continue
            // 逐个向外：优先沿链方向延伸得远、横向交集宽的区（保证可复现）。
            val cur = bestFrame
            val better = if (cur == null) {
                true
            } else if (down) {
                extended.bottom > cur.bottom + NOTE_GEOM_EPS ||
                    (
                        extended.bottom <= cur.bottom + NOTE_GEOM_EPS &&
                            extended.width > cur.width + NOTE_GEOM_EPS
                        ) ||
                    (
                        extended.bottom <= cur.bottom + NOTE_GEOM_EPS &&
                            extended.width <= cur.width + NOTE_GEOM_EPS &&
                            region.id < (best?.id ?: Int.MAX_VALUE)
                        )
            } else {
                extended.top < cur.top - NOTE_GEOM_EPS ||
                    (
                        extended.top >= cur.top - NOTE_GEOM_EPS &&
                            extended.width > cur.width + NOTE_GEOM_EPS
                        ) ||
                    (
                        extended.top >= cur.top - NOTE_GEOM_EPS &&
                            extended.width <= cur.width + NOTE_GEOM_EPS &&
                            region.id < (best?.id ?: Int.MAX_VALUE)
                        )
            }
            if (better) {
                best = region
                bestFrame = extended
            }
        }
        val next = best ?: return fallback
        frame = bestFrame ?: return fallback
        chained += next.id
        // 整句在这个框里折行放得下才算「够用」。
        val box = noteBoxFit(content, metrics, frame.width, frame.height, sizer, completeOnly = true)
        if (!box.complete) continue
        if (fallback == null) fallback = frame
        // **基线与框都装得下**才算够（2026-12-25 用户定口）：capacity 口径不计透明行距，
        // 框可能比框矮——[verticalTop] 的夹取区间于是塌成区顶，基线对齐被静默丢弃
        // （真机 ch=373「还是要改成距离优先…」：框 97.8 < 框高 99.4，首行基线浮高 ~12px）。
        // 有锚定基线时按实际落位区间判（透明框只要求字墨迹落在框内），否则仍按框高。
        // 串无可串时退回第一个 capacity 口径的框，候选不丢。
        val holds = if (anchorBaseline != null) {
            verticalAlignmentFits(frame, anchorBaseline, box.lines, box.height, isAbove, metrics)
        } else {
            frame.height + NOTE_GEOM_EPS >= box.height
        }
        if (holds) return frame
    }
}

/**
 * 链侧顶满版心的第一行（含起点行）：向下从 [from] 往行号增大方向找、向上往减小方向找；
 * 找不到返回 `Int.MAX_VALUE` / `-1`（链不设限）。候选区的 [NoteBlankRegion.lineIndex]
 * 必须越过这个界限才串得进来——顶满的行只剩页边距可扩展，链停在那里。
 */
private fun fullLineLimit(
    lines: List<NoteTextLine>,
    from: Int,
    down: Boolean,
    chainSide: ChainSide,
    contentLeft: Float,
    contentRight: Float,
): Int {
    if (down) {
        var i = from
        while (i < lines.size) {
            if (lineFullOnSide(lines[i], chainSide, contentLeft, contentRight)) return i
            i++
        }
        return Int.MAX_VALUE
    }
    var i = from
    while (i >= 0) {
        if (lineFullOnSide(lines[i], chainSide, contentLeft, contentRight)) return i
        i--
    }
    return -1
}

/** 一行在链侧是不是**顶满版心**（墨迹顶到版心缘）：空行没有墨迹，不算。 */
private fun lineFullOnSide(
    line: NoteTextLine,
    chainSide: ChainSide,
    contentLeft: Float,
    contentRight: Float,
): Boolean {
    if (line.blank) return false
    val fullRight = line.inkRight >= contentRight - NOTE_GEOM_EPS
    val fullLeft = line.inkLeft <= contentLeft + NOTE_GEOM_EPS
    return when (chainSide) {
        ChainSide.RIGHT -> fullRight
        ChainSide.LEFT -> fullLeft
        ChainSide.FULL -> fullRight && fullLeft
    }
}

/** 链的侧别（口径同旧合并）：起点区横跨选区两侧时按整行链走。 */
internal enum class ChainSide { LEFT, RIGHT, FULL }

internal fun chainSideOf(region: NoteBlankRegion, x1: Float, x2: Float): ChainSide = when {
    region.rect.left >= x2 - NOTE_GEOM_EPS -> ChainSide.RIGHT
    region.rect.right <= x1 + NOTE_GEOM_EPS -> ChainSide.LEFT
    else -> ChainSide.FULL
}

/** 区是不是横跨整个选区（空行区 / 段间距区）：两侧都超出选区才算。 */
private fun isFullWidthRegion(region: NoteBlankRegion, x1: Float, x2: Float): Boolean =
    region.rect.left < x2 - NOTE_GEOM_EPS && region.rect.right > x1 + NOTE_GEOM_EPS

/** 链上资格：整行区，或与链同侧（口径同旧合并）。 */
private fun expandChainEligible(
    region: NoteBlankRegion,
    chainSide: ChainSide,
    x1: Float,
    x2: Float,
): Boolean = isFullWidthRegion(region, x1, x2) || when (chainSide) {
    ChainSide.RIGHT -> region.rect.left >= x2 - NOTE_GEOM_EPS
    ChainSide.LEFT -> region.rect.right <= x1 + NOTE_GEOM_EPS
    ChainSide.FULL -> true
}

/** 扩展候选的实际框：[rect] = 整句在扩展框内折行放下的那**一个矩形**，[corridor] = 朝原文那一侧的 1rem 通道。 */
internal data class ExpandedSlot(
    val rect: Rect,
    val corridor: Rect,
    val lines: Int,
)

/**
 * 把扩展框（[expandNoteRegionFrame] 串出来的并集最大矩形）收成整句的**实际框**
 * （2026-12-17 用户定口：整条批注用一个矩形框放置，文字在框内折行）：
 *
 * - **留白**：侧位 / 角位在朝原文的横向侧里留 [NoteMetrics.nearGapX] 的引线通道；
 *   正上 / 正下不留横向（它们的 1rem 通道是框朝原文那一侧的竖带）。侧位原文不贴这一侧
 *   行首 / 行末时（[reserveChannel] = false）只让出 [NOTE_MIN_MARGIN_PX]，不留 1rem；
 * - **远侧墨迹空隙**（2026-12-22 用户定口，与单区同口径）：[leftInset] / [rightInset] > 0
 *   （有底色 / 边框，且框的那条竖直边是墨迹缘）时，整句按「框宽 − 留白 − 空隙」折行；
 *   收窄后仍放不下退回原宽（空隙压向 0）。开放边（页边距）传 0，不留；
 * - **放得下**：整句按「框宽 − 留白 × 框高」折行复核（[noteBoxFit] completeOnly），放不下返回 `null`；
 * - **横向**：右侧族贴框左缘（留出通道）、左侧族贴框右缘；框横跨选区时以选区缘
 *   `anchorLeft` / `anchorRight` 为界（与单区角位同一把尺，§3.3）；
 *   正上 / 正下对齐锚行选区左缘（`anchorLeft`），整句在那儿放不下时贴**框左界**；
 * - **纵向**：侧位按锚定行基线、正上 / 正下与角位按 [verticalTop]（上对齐末行、下对齐首行），
 *   都夹进框；没有锚定行（空行区 / 段间距区 / 页边距带）时 [anchorBaseline] 是推算行基线
 *   （2026-12-25 用户定口，见 [verticalBaselineOf]），一样夹进框；
 * - **通道**：框朝原文那一侧的 1rem 带（侧位 / 角位横向、正上 / 正下纵向），
 *   竞争与引线都按它判「有没有占住别人的走廊」；侧位不留通道时归零（同上）。
 */
internal fun expandedSlot(
    frame: Rect,
    ink: NoteInk,
    side: NoteSide,
    anchorBaseline: Float,
    estimated: Boolean = false,
    anchorLeft: Float?,
    anchorRight: Float? = null,
    metrics: NoteMetrics,
    sizer: NoteTextSizer,
    leftInset: Float = 0f,
    rightInset: Float = 0f,
    reserveChannel: Boolean = true,
): ExpandedSlot? {
    val rightFamily =
        side == NoteSide.RIGHT || side == NoteSide.ABOVE_RIGHT || side == NoteSide.BELOW_RIGHT
    val leftFamily =
        side == NoteSide.LEFT || side == NoteSide.ABOVE_LEFT || side == NoteSide.BELOW_LEFT
    // 2026-12-26 用户定口：侧位原文不贴这一侧行首 / 行末时不留 1rem 通道，只让出最小留白。
    // 角位与正上 / 正下不受这条影响（缺省 true）。
    val gapX = if (reserveChannel) metrics.nearGapX else NOTE_MIN_MARGIN_PX
    val reservX = if (rightFamily || leftFamily) gapX else 0f
    val left: Float
    val right: Float
    var box: NoteBoxSize
    if (rightFamily) {
        // 远侧 = 框右缘：墨迹缘时留 0.5em，收窄折行放不下退回原宽（[fitWithFarGap] 兜底）。
        // 框可能横跨选区（扩出来的并集框），角位横向从 max(框左缘, 选区左缘) 起让 1rem。
        val edge = max(frame.left, anchorLeft ?: frame.left) + reservX
        box = fitWithFarGap(ink.text, metrics, frame.right - edge, frame.height, sizer, rightInset)
        if (!box.complete) return null
        left = edge
        right = left + box.width
    } else if (leftFamily) {
        // 远侧 = 框左缘，同口径；框横跨选区时右侧从 min(框右缘, 选区右缘) 止。
        val edge = min(frame.right, anchorRight ?: frame.right) - reservX
        box = fitWithFarGap(ink.text, metrics, edge - frame.left, frame.height, sizer, leftInset)
        if (!box.complete) return null
        right = edge
        left = right - box.width
    } else {
        // 正上 / 正下没有横向出线侧，左右都是远侧（与单区同口径）。
        box = noteBoxFit(ink.text, metrics, frame.width, frame.height, sizer, completeOnly = true)
        var lo = frame.left
        var hi = frame.right
        if (leftInset + rightInset > 0f && frame.width - leftInset - rightInset > 1f) {
            val clamped = noteBoxFit(
                ink.text, metrics, frame.width - leftInset - rightInset, frame.height, sizer, completeOnly = true,
            )
            if (clamped.complete) {
                box = clamped
                lo += leftInset
                hi -= rightInset
            }
        }
        if (!box.complete) return null
        // 默认左对齐（§3.3）：对齐锚行选区左缘；整句在那儿放不下时贴**框左界**，不贴右界
        // （与单区同一口径，2026-12-22 用户定口：贴右界会在左边留一段没用的空白）。
        val anchorX = anchorLeft ?: frame.left
        left = if (anchorX + box.width > hi) lo else max(lo, anchorX)
        right = left + box.width
    }
    val top = when {
        side == NoteSide.LEFT || side == NoteSide.RIGHT -> {
            // 侧位：与单区同一把尺（锚定行基线），按透明框字墨迹夹进扩展框。
            verticalTop(frame, anchorBaseline, box.lines, box.height, false, metrics)
        }
        // 正上 / 正下与角位：与单区同一把尺（锚定行或推算行基线），夹进扩展框。
        else -> verticalTop(frame, anchorBaseline, box.lines, box.height, side.isAboveSlot, metrics, estimated)
    }
    val rect = Rect(left, top, right, top + box.height)
    val em = metrics.em
    // 侧位 / 角位的横向通道由 addSideRegionSlots 消费；**正上 / 正下的竖直通道当前没有
    // 消费方**——竖直候选的通道一律由 addVertical 按「框与锚字的横向交集带」重算
    // （§4.3，2026-12-17 用户定口，见 noteVerticalCorridor）。以后要消费这个分支，
    // 先对齐同一口径，别退回框全宽。
    val corridor = when {
        !reserveChannel && (rightFamily || leftFamily) -> Rect(0f, 0f, 0f, 0f)
        rightFamily -> Rect(rect.left - reservX, rect.top, rect.left, rect.bottom)
        leftFamily -> Rect(rect.right, rect.top, rect.right + reservX, rect.bottom)
        side == NoteSide.ABOVE -> Rect(rect.left, rect.bottom, rect.right, rect.bottom + em)
        else -> Rect(rect.left, rect.top - em, rect.right, rect.top)
    }
    return ExpandedSlot(rect, corridor, box.lines)
}
