package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * 一条批注**跨几个区**排成 L 形（`docs/批注空白区与定位-重构方案.md` §3.5）。
 *
 * 侧位（[mergeNoteDown]）与竖直位（[mergeVerticalNote]，2026-12-17 用户定口：
 * 「放不下 → 先试合并」对所有位置都有效）都做跨区合并：同一个区放不下整句时，
 * 并入**同侧**或**整行**、上下连续、且与已有段横向有重叠的区；文字始终从上往下排，
 * 每进一段按那一段的宽度重排，所以窄的行侧区接上宽的段间距区就是一个 L（§3.5 第 8、9 条）。
 *
 * 段的框只服务几何（外轮廓、点击区、避让），框线本身在下一步画。
 */

/**
 * 合并框的一段：落在哪个区、这段的框、这段排了几行、吃掉几个字。
 *
 * @property regionId 来自哪个区（[NoteBlankRegion.id]）。
 * @property rect 这段的框（页坐标，已按段内宽高排好）。
 * @property lines 这段排了几行。
 * @property chars 这段吃掉几个字（不含换行符，接下一段时从这里往后数）。
 */
internal data class NoteSlotSegment(
    val regionId: Int,
    val rect: Rect,
    val lines: Int,
    val chars: Int,
)

/** 合并最多跨几个行带（方案 §3.5 第 7 条；这一版按「最多几个区」落地）。 */
internal const val NOTE_MAX_MERGE_BANDS: Int = 4

/**
 * 从已经定位好的第一段往下并区，把剩下的文字排完。
 *
 * @param chainFrom 第一段所在的区。
 * @param side 侧位方向（只接受 [NoteSide.LEFT] / [NoteSide.RIGHT]）。
 * @param x1 / @param x2 选区左右缘（判「同侧 / 整行」用）。
 * @param firstRect 第一段的框（已定位、已夹进区）。
 * @param firstBox 第一段的尺寸（**不完整**：整句没排下）。
 * @param corridor 第一段那条 1em 通道（绝对页坐标）。
 * @param lines 本页正文行：两段之间隔着没有可用区的行带时，用它判断那一带在这一列有没有字。
 * @return 排完的合并候选；断链、凑不满或超过 4 个行带时返回 `null`（换下一个候选）。
 */
internal fun mergeNoteDown(
    ink: NoteInk,
    regions: List<NoteBlankRegion>,
    lines: List<NoteTextLine>,
    chainFrom: NoteBlankRegion,
    side: NoteSide,
    x1: Float,
    x2: Float,
    firstRect: Rect,
    firstBox: NoteBoxSize,
    charDistance: Int,
    anchorLine: Int,
    corridor: Rect,
    metrics: NoteMetrics,
    sizer: NoteTextSizer,
    /** 侧位的行优先级（0 = 选区指定的那一行，见 [NoteSlotCandidate.sideLineRank]）。 */
    lineRank: Int = 0,
    /** 侧位优先档（0 = 这一侧获得优先，见 [NoteSlotCandidate.sidePrefRank]）；合并候选与单区候选同档。 */
    sidePrefRank: Int = 0,
): NoteSlotCandidate? {
    if (side != NoteSide.LEFT && side != NoteSide.RIGHT) return null
    if (firstBox.lines <= 0 || firstBox.shownChars <= 0) return null
    val content = ink.text.trim()
    var rest = advanceNoteChars(content, firstBox.shownChars)
    if (rest.isEmpty()) return null // 第一段就排完了：交给单区候选
    val segments = ArrayList<NoteSlotSegment>(NOTE_MAX_MERGE_BANDS)
    segments += NoteSlotSegment(chainFrom.id, firstRect, firstBox.lines, firstBox.shownChars)
    var union = firstRect
    var y = firstRect.bottom
    // 上一个区（含被跳过的区）的下缘：下一段的上缘越过它就算「上下不连续」。
    var bandBottom = chainFrom.rect.bottom
    val ordered = regions
        .filter { it.id != chainFrom.id }
        .sortedWith(compareBy({ it.rect.top }, { it.rect.left }))
    for (region in ordered) {
        if (segments.size >= NOTE_MAX_MERGE_BANDS) break
        if (region.rect.top < chainFrom.rect.top - NOTE_GEOM_EPS) continue
        // 上一段的框：并区的横向范围、空档里的字都按它判（段与段的连接带只在那一截里）。
        val prev = segments.last().rect
        // 两段之间隔着一条在这一列里没有可用区的行带时，看那一带有没有字：
        // 没有字就照样算「上下连续」；有字就把下一段让过那点字，否则轮廓会把字涂掉。
        val clear = if (region.rect.top > bandBottom + NOTE_GEOM_EPS) {
            gapClearEdge(lines, bandBottom, region.rect.top, prev, side)
        } else {
            null
        }
        val full = isFullWidthRegion(region, x1, x2)
        if (!full && !isSameSide(region, side, x1, x2)) continue
        // 横向必须与**上一段**重叠，否则外轮廓在段与段之间断开（§3.5 第 3 条）。
        if (region.rect.left >= prev.right - NOTE_GEOM_EPS ||
            region.rect.right <= prev.left + NOTE_GEOM_EPS
        ) {
            continue
        }
        var left: Float
        var right: Float
        if (full) {
            // 整行的区（空行 / 段间距）两侧都到边：宽段就是 L 的那一横。
            left = region.rect.left
            right = region.rect.right
        } else if (side == NoteSide.RIGHT) {
            left = max(region.rect.left, prev.left)
            right = region.rect.right
        } else {
            left = region.rect.left
            right = min(region.rect.right, prev.right)
        }
        if (clear != null) {
            if (side == NoteSide.RIGHT) left = max(left, clear) else right = min(right, clear)
        }
        val maxW = right - left
        // 接着上一段往下排；这一段的区比上一段下缘还低时，从区顶开始（两段之间留空档）。
        val segTop = max(y, region.rect.top)
        val maxH = region.rect.bottom - segTop
        if (maxW <= 1f || maxH < metrics.lineH - NOTE_GEOM_EPS) {
            // 这一段放不下一行：文字带到下一个区（§3.5 第 2 条）。
            bandBottom = max(bandBottom, region.rect.bottom)
            continue
        }
        rest = rest.trimStart()
        if (rest.isEmpty()) break
        val box = noteBoxFit(rest, metrics, maxW, maxH, sizer)
        if (box.lines <= 0 || box.shownChars <= 0) {
            bandBottom = max(bandBottom, region.rect.bottom)
            continue
        }
        var segLeft = if (side == NoteSide.RIGHT) left else right - box.width
        // 整行区的宽段按区边起算，剩下的字很少时这一小段可能整段落在上一段旁边，
        // 轮廓就断了：把它挪进上一段的横向范围（§3.5 第 3 条）。
        if (segLeft + box.width <= prev.left + NOTE_GEOM_EPS) {
            segLeft = min(prev.left, right - box.width)
        } else if (segLeft >= prev.right - NOTE_GEOM_EPS) {
            segLeft = max(prev.right - box.width, left)
        }
        val seg = Rect(segLeft, segTop, segLeft + box.width, segTop + box.height)
        segments += NoteSlotSegment(region.id, seg, box.lines, box.shownChars)
        union = Rect(min(union.left, seg.left), union.top, max(union.right, seg.right), seg.bottom)
        y = seg.bottom
        bandBottom = max(bandBottom, region.rect.bottom)
        if (box.complete) {
            return NoteSlotCandidate(
                annotationId = ink.annotationId,
                regionId = chainFrom.id,
                rect = union,
                side = side,
                slotClass = NoteSlotClass.SIDE,
                charDistance = charDistance,
                // 侧位（含合并）的横向距离 = 字距（整 em，汉字一字一 em）。
                horizontalEm = charDistance,
                sideLineRank = lineRank,
                sidePrefRank = sidePrefRank,
                anchorLine = anchorLine,
                lines = segments.sumOf { it.lines },
                segments = segments,
                corridor = corridorOf(union, corridor),
            )
        }
        rest = advanceNoteChars(rest, box.shownChars)
    }
    return null
}

/**
 * 竖直（正上 / 正下、角位）跨区合并（`docs/批注空白区与定位-重构方案.md` §3.5；
 * 2026-12-17 用户定口：「放不下 → 先试合并」对所有位置都有效，不只侧位）。
 *
 * 链向**远离原文**的方向接：正下 / 下角位向下，正上 / 上角位向上。链资格与 [mergeNoteDown]
 * 相同——同侧（左 / 右 / 整行）、上下连续、与已有段横向有重叠、最多 4 段；文字始终
 * 从上往下排（§3.5 第 2 条），每进一段按那一段的宽度重排：
 *
 * - 下行链：源段即最上段（[firstRect] / [firstBox] 是它的定位与尺寸），逐段从上一段
 *   下缘续排；段间空档按 [gapClearEdgeOf] 让字（机制同 [mergeNoteDown]）。
 * - 上行链：源段 carries 整句的**尾巴**（最接近原文、最晚读），上面的段按容量从上往下
 *   分走头部；源段先按剩余文字重排并基线对齐（§3.4），横向保住自己那一侧的走廊边
 *   （角位合并时走廊才留在框外），上面的段自源段框顶**向上堆叠**，逐段夹进自己的行带。
 *   只收与堆叠上下连续的行带；没有可并的上面行带、或某一段排不下任何字，整条作废
 *   （宁可不出候选，不把连接带画到字上，也不产出只有一段、走廊被框吃掉的假合并）。
 *
 * @param firstRect 源段的框（已按单槽规则定位、已夹进区；上行链只用作堆叠起点）
 * @param firstBox 源段的尺寸（**不完整**：整句没排下）
 * @param span 锚行选中墨迹的左右缘：合并候选的横向距离按它量（口径同单区竖直候选）
 * @param corridor 源段那条引线通道（绝对页坐标）：角位合并沿用源段的横向通道，
 *   正上 / 正下合并按并集朝原文那条边重留纵向 1em
 * @return 排完的合并候选；断链、凑不满整句或超过 4 段时返回 `null`（调用方换下一个候选）
 */
internal fun mergeVerticalNote(
    ink: NoteInk,
    regions: List<NoteBlankRegion>,
    lines: List<NoteTextLine>,
    chainFrom: NoteBlankRegion,
    isAbove: Boolean,
    x1: Float,
    x2: Float,
    firstRect: Rect,
    firstBox: NoteBoxSize,
    side: NoteSide,
    slotClass: NoteSlotClass,
    lineDistance: Int,
    span: Pair<Float, Float>,
    corridor: Rect,
    metrics: NoteMetrics,
    sizer: NoteTextSizer,
): NoteSlotCandidate? {
    if (firstBox.lines <= 0 || firstBox.shownChars <= 0) return null
    val content = ink.text.trim()
    val chainSide = chainSideOf(chainFrom, x1, x2)
    val anchor = anchorLineOf(chainFrom, lines)
    val (ax1, ax2) = span
    val em = metrics.em

    fun candidate(segments: List<NoteSlotSegment>, union: Rect): NoteSlotCandidate {
        // 横向距离与单区竖直候选同一把尺：并集与锚行选中墨迹隔开的整 em（0 = 水平重叠）。
        val horizontalEm = round(maxOf(0f, ax1 - union.right, union.left - ax2) / em).toInt()
        // 引线通道：角位合并沿用源段那条横向通道；正上 / 正下按并集朝原文的边留纵向 1em。
        val mergedCorridor = if (side.isCornerSlot()) {
            corridor
        } else if (isAbove) {
            Rect(union.left, union.bottom, union.right, union.bottom + em)
        } else {
            Rect(union.left, union.top - em, union.right, union.top)
        }
        return NoteSlotCandidate(
            annotationId = ink.annotationId,
            regionId = chainFrom.id,
            rect = union,
            side = side,
            slotClass = slotClass,
            lineDistance = lineDistance,
            horizontalEm = horizontalEm,
            anchorLine = anchor,
            lines = segments.sumOf { it.lines },
            corridor = corridorOf(union, mergedCorridor),
            segments = segments,
        )
    }

    if (!isAbove) {
        // ── 下行链：机制同 [mergeNoteDown]（源段最上，从上往下续排）。
        val segments = ArrayList<NoteSlotSegment>(NOTE_MAX_MERGE_BANDS)
        segments += NoteSlotSegment(chainFrom.id, firstRect, firstBox.lines, firstBox.shownChars)
        var union = firstRect
        var y = firstRect.bottom
        var bandBottom = chainFrom.rect.bottom
        val ordered = regions
            .filter { it.id != chainFrom.id && it.rect.top >= chainFrom.rect.top - NOTE_GEOM_EPS }
            .sortedWith(compareBy({ it.rect.top }, { it.rect.left }))
        for (region in ordered) {
            if (segments.size >= NOTE_MAX_MERGE_BANDS) break
            val prev = segments.last().rect
            if (!mergeChainEligible(region, chainSide, x1, x2)) continue
            // 横向必须与上一段重叠，否则外轮廓在段与段之间断开（§3.5 第 3 条）。
            if (region.rect.left >= prev.right - NOTE_GEOM_EPS ||
                region.rect.right <= prev.left + NOTE_GEOM_EPS
            ) {
                continue
            }
            val clear = if (region.rect.top > bandBottom + NOTE_GEOM_EPS) {
                gapClearEdgeOf(lines, bandBottom, region.rect.top, prev, chainSide)
            } else {
                null
            }
            var left: Float
            var right: Float
            when (chainSide) {
                ChainSide.FULL -> {
                    left = region.rect.left
                    right = region.rect.right
                }
                ChainSide.RIGHT -> {
                    left = max(region.rect.left, prev.left)
                    right = region.rect.right
                }
                ChainSide.LEFT -> {
                    left = region.rect.left
                    right = min(region.rect.right, prev.right)
                }
            }
            if (clear != null) {
                if (chainSide == ChainSide.LEFT) right = min(right, clear) else left = max(left, clear)
            }
            val maxW = right - left
            // 接着上一段往下排；这一段的区比上一段下缘还低时，从区顶开始（两段之间留空档）。
            val segTop = max(y, region.rect.top)
            val maxH = region.rect.bottom - segTop
            if (maxW <= 1f || maxH < metrics.lineH - NOTE_GEOM_EPS) {
                // 这一段放不下一行：文字带到下一个区（§3.5 第 2 条）。
                bandBottom = max(bandBottom, region.rect.bottom)
                continue
            }
            val rest = advanceNoteChars(content, segments.sumOf { it.chars }).trimStart()
            if (rest.isEmpty()) break
            val box = noteBoxFit(rest, metrics, maxW, maxH, sizer)
            if (box.lines <= 0 || box.shownChars <= 0) {
                bandBottom = max(bandBottom, region.rect.bottom)
                continue
            }
            var segLeft = if (chainSide == ChainSide.LEFT) right - box.width else left
            // 整行区的宽段按区边起算，剩下的字很少时这一小段可能整段落在上一段旁边，
            // 轮廓就断了：把它挪进上一段的横向范围（§3.5 第 3 条，口径同 [mergeNoteDown]）。
            if (segLeft + box.width <= prev.left + NOTE_GEOM_EPS) {
                segLeft = min(prev.left, right - box.width)
            } else if (segLeft >= prev.right - NOTE_GEOM_EPS) {
                segLeft = max(prev.right - box.width, left)
            }
            val seg = Rect(segLeft, segTop, segLeft + box.width, segTop + box.height)
            segments += NoteSlotSegment(region.id, seg, box.lines, box.shownChars)
            union = Rect(min(union.left, seg.left), union.top, max(union.right, seg.right), seg.bottom)
            y = seg.bottom
            bandBottom = max(bandBottom, region.rect.bottom)
            if (box.complete) return candidate(segments, union)
        }
        return null
    }

    // ── 上行链：源段在最下（离原文最近）、carries 整句的尾巴。
    // ① 源段按「尾巴 = 整句 − 上面各段的容量」重排。上面各段（若存在）的容量按
    //    行带全宽全高估；估少了尾巴偏大、源段放不下 → 作废，宁可不出候选。
    val above = regions
        .filter { it.id != chainFrom.id && it.rect.bottom <= chainFrom.rect.top + NOTE_GEOM_EPS }
        .sortedWith(
            compareByDescending<NoteBlankRegion>({ it.rect.bottom }).thenBy { it.rect.left },
        )
    val upper = ArrayList<NoteBlankRegion>(NOTE_MAX_MERGE_BANDS)
    var stackTop = chainFrom.rect.top
    var proxyLeft = chainFrom.rect.left
    var proxyRight = chainFrom.rect.right
    for (region in above) {
        if (upper.size >= NOTE_MAX_MERGE_BANDS - 1) break
        if (!mergeChainEligible(region, chainSide, x1, x2)) continue
        if (region.rect.left >= proxyRight - NOTE_GEOM_EPS ||
            region.rect.right <= proxyLeft + NOTE_GEOM_EPS
        ) {
            continue
        }
        // 只收与堆叠上下连续的行带；中间隔着没有可用区的行带时不跨（让字暂不做）。
        if (region.rect.bottom < stackTop - NOTE_GEOM_EPS) continue
        upper += region
        stackTop = min(stackTop, region.rect.top)
        proxyLeft = min(proxyLeft, region.rect.left)
        proxyRight = max(proxyRight, region.rect.right)
    }
    // 没有可并的上面行带就不是合并：单区放得下的情形单槽规则早收下了（角位还按 1em
    // 走廊留过位），这里再按整区宽重排只会把走廊吃进框里。
    if (upper.isEmpty()) return null

    // ② 头部从上往下分给上面的段（§3.5 第 2 条：先排上面的区，排满再排下面的区）。
    //    上面的段把整句吃完时源段就没字了，链不成立（那种宽度本行的单区候选更早收下它）。
    val topToBottom = upper.sortedWith(compareBy({ it.rect.top }, { it.rect.left }))
    var headRest = content
    val placedUpper = ArrayList<Pair<NoteBlankRegion, NoteBoxSize>>(topToBottom.size)
    for (region in topToBottom) {
        if (headRest.isEmpty()) break
        val box = noteBoxFit(headRest, metrics, region.rect.width, region.rect.height, sizer)
        if (box.lines <= 0 || box.shownChars <= 0) return null // 这一段排不下任何字：整条作废
        placedUpper += region to box
        headRest = advanceNoteChars(headRest, box.shownChars)
    }
    // ③ 源段拿尾巴：按源段自己的横向预算重排（角位合并时就是留过走廊的那个宽，
    //    不完整的源段框宽恒等于试排宽），排不完（上面容量估少了）就作废。
    if (headRest.isEmpty()) return null
    val tailBox = noteBoxFit(headRest, metrics, firstRect.width, firstRect.height, sizer)
    if (!tailBox.complete) return null
    val tailTop = verticalTop(
        chainFrom.rect, lines, anchor, tailBox.lines, tailBox.height, true, metrics,
    )
    // 横向摆放与源段同一把尺：角位保住走廊那一侧的边（右角位左缘不动、左角位右缘不动，
    // 尾巴比源段窄也不挪），正上 / 正下按锚行选区左缘取位（口径同单区竖直候选）。
    val tailLeft = when {
        side == NoteSide.ABOVE_RIGHT || side == NoteSide.BELOW_RIGHT -> firstRect.left
        side == NoteSide.ABOVE_LEFT || side == NoteSide.BELOW_LEFT -> firstRect.right - tailBox.width
        else -> ax1.coerceIn(
            chainFrom.rect.left,
            max(chainFrom.rect.left, chainFrom.rect.right - tailBox.width),
        )
    }
    val tailSeg = Rect(tailLeft, tailTop, tailLeft + tailBox.width, tailTop + tailBox.height)

    // ④ 上面的段自下而上堆叠，逐段夹进自己的行带：下缘最高到堆叠位置、但不能越过
    //    自己区的下缘（越过的话贴着区底放，与下面那段之间的空档由外轮廓连接带补上）；
    //    上缘越不过区顶就整条作废。
    val segments = ArrayList<NoteSlotSegment>(placedUpper.size + 1)
    var bottom = tailTop
    for ((region, box) in placedUpper.asReversed()) {
        val segBottom = min(bottom, region.rect.bottom)
        val top = segBottom - box.height
        if (top < region.rect.top - NOTE_GEOM_EPS) return null
        val left = region.rect.left.coerceIn(
            region.rect.left,
            max(region.rect.left, region.rect.right - box.width),
        )
        segments += NoteSlotSegment(region.id, Rect(left, top, left + box.width, segBottom), box.lines, box.shownChars)
        bottom = top
    }
    segments += NoteSlotSegment(chainFrom.id, tailSeg, tailBox.lines, tailBox.shownChars)

    // ⑤ 相邻两段必须横向重叠，否则外轮廓断开（§3.5 第 3 条）。
    val orderedSegs = segments.sortedWith(compareBy({ it.rect.top }, { it.rect.left }))
    for (i in 1 until orderedSegs.size) {
        val prev = orderedSegs[i - 1].rect
        val cur = orderedSegs[i].rect
        if (cur.left >= prev.right - NOTE_GEOM_EPS || cur.right <= prev.left + NOTE_GEOM_EPS) {
            return null
        }
    }
    var union = orderedSegs.first().rect
    for (s in orderedSegs.drop(1)) {
        union = Rect(
            min(union.left, s.rect.left),
            min(union.top, s.rect.top),
            max(union.right, s.rect.right),
            max(union.bottom, s.rect.bottom),
        )
    }
    return candidate(orderedSegs, union)
}

/** [NoteSide] 是不是四个角位（角位合并沿用源段的横向通道，正上 / 正下重留纵向通道）。 */
private fun NoteSide.isCornerSlot(): Boolean =
    this == NoteSide.ABOVE_RIGHT || this == NoteSide.BELOW_RIGHT ||
        this == NoteSide.ABOVE_LEFT || this == NoteSide.BELOW_LEFT

/**
 * 隔着一条**没有可用区**的行带并区时，下一段要让过多少。
 *
 * 那一带在上一段的横向范围里没有字 → `null`（照常接上）；有字 → 右侧位返回字墨迹的最右缘，
 * 左侧位返回最左缘。下一段从字下面起排，让过这一点，轮廓的连接带就不会涂到字上。
 */
private fun gapClearEdge(
    lines: List<NoteTextLine>,
    gapTop: Float,
    gapBottom: Float,
    prev: Rect,
    side: NoteSide,
): Float? {
    val intruding = lines.filter { l ->
        l.inkBottom > gapTop + NOTE_GEOM_EPS &&
            l.inkTop < gapBottom - NOTE_GEOM_EPS &&
            l.inkRight > prev.left + NOTE_GEOM_EPS &&
            l.inkLeft < prev.right - NOTE_GEOM_EPS
    }
    if (intruding.isEmpty()) return null
    return if (side == NoteSide.RIGHT) intruding.maxOf { it.inkRight } else intruding.minOf { it.inkLeft }
}

/** 区是不是横跨整个选区（空行区 / 段间距区）：两侧都超出选区才算。 */
private fun isFullWidthRegion(region: NoteBlankRegion, x1: Float, x2: Float): Boolean =
    region.rect.left < x2 - NOTE_GEOM_EPS && region.rect.right > x1 + NOTE_GEOM_EPS

/** 区在选区的同一侧（右侧：区左缘在选区右缘之外；左侧：区右缘在选区左缘之外）。 */
private fun isSameSide(region: NoteBlankRegion, side: NoteSide, x1: Float, x2: Float): Boolean =
    when (side) {
        NoteSide.RIGHT -> region.rect.left >= x2 - NOTE_GEOM_EPS
        NoteSide.LEFT -> region.rect.right <= x1 + NOTE_GEOM_EPS
        else -> false
    }

/**
 * 合并链的侧别（§3.5 第 1 条「同侧（左 / 右 / 整行）」）：竖直合并的链从起点区推出侧别，
 * 后续区必须与链同侧或整行；起点区横跨选区两侧时按整行链走。
 */
private enum class ChainSide { LEFT, RIGHT, FULL }

private fun chainSideOf(region: NoteBlankRegion, x1: Float, x2: Float): ChainSide = when {
    region.rect.left >= x2 - NOTE_GEOM_EPS -> ChainSide.RIGHT
    region.rect.right <= x1 + NOTE_GEOM_EPS -> ChainSide.LEFT
    else -> ChainSide.FULL
}

/** 链上资格：整行区，或与链同侧（口径同 [isSameSide] / [isFullWidthRegion]）。 */
private fun mergeChainEligible(
    region: NoteBlankRegion,
    chainSide: ChainSide,
    x1: Float,
    x2: Float,
): Boolean = isFullWidthRegion(region, x1, x2) || when (chainSide) {
    ChainSide.RIGHT -> region.rect.left >= x2 - NOTE_GEOM_EPS
    ChainSide.LEFT -> region.rect.right <= x1 + NOTE_GEOM_EPS
    ChainSide.FULL -> true
}

/** [gapClearEdge] 的链侧别口径：整行链不做横向让字（段本来就铺满区宽）。 */
private fun gapClearEdgeOf(
    lines: List<NoteTextLine>,
    gapTop: Float,
    gapBottom: Float,
    prev: Rect,
    chainSide: ChainSide,
): Float? = when (chainSide) {
    ChainSide.RIGHT -> gapClearEdge(lines, gapTop, gapBottom, prev, NoteSide.RIGHT)
    ChainSide.LEFT -> gapClearEdge(lines, gapTop, gapBottom, prev, NoteSide.LEFT)
    ChainSide.FULL -> null
}

/** 掐掉前 [chars] 个**非换行**字符（合并各段时按「这一段排了几个字」续排）。 */
internal fun advanceNoteChars(text: String, chars: Int): String {
    if (chars <= 0) return text
    var seen = 0
    var i = 0
    while (i < text.length) {
        if (text[i] != '\n') {
            seen++
            i++
            if (seen >= chars) break
        } else {
            i++
        }
    }
    return text.substring(min(i, text.length))
}

/**
 * 外轮廓由哪些矩形拼成（方案 §3.5 第 3～5 条）：各段的框，加上两段之间**横向重叠范围内**
 * 的连接带。连接带只补在重叠的那一截上，所以相邻两段横向不重叠时轮廓自然断开（那种情况
 * 本来就不许合并）。
 */
internal fun noteOutlinePieces(segments: List<Rect>): List<Rect> {
    if (segments.isEmpty()) return emptyList()
    val ordered = segments.sortedWith(compareBy({ it.top }, { it.left }))
    val out = ArrayList<Rect>(ordered.size * 2)
    out += ordered.first()
    for (i in 1 until ordered.size) {
        val prev = ordered[i - 1]
        val cur = ordered[i]
        if (cur.top > prev.bottom + NOTE_GEOM_EPS) {
            val left = max(prev.left, cur.left)
            val right = min(prev.right, cur.right)
            if (right > left + NOTE_GEOM_EPS) {
                out += Rect(left, prev.bottom, right, cur.top)
            }
        }
        out += cur
    }
    return out
}

/**
 * 外轮廓的正交多边形（页坐标，顺时针，首尾不重复）。
 *
 * 段与段之间横移时在连接带的高度上走一步，所以 L 形会在变宽 / 变窄处多出几个角点；
 * 共线的点会删掉，同一段宽度不变时就是四个角。
 */
internal fun noteOutlinePolygon(segments: List<Rect>): List<Offset> {
    val pieces = noteOutlinePieces(segments)
    if (pieces.isEmpty()) return emptyList()
    val first = pieces.first()
    val points = ArrayList<Offset>(pieces.size * 2 + 4)
    points += Offset(first.left, first.top)
    points += Offset(first.right, first.top)
    for (i in 1 until pieces.size) {
        val prev = pieces[i - 1]
        val cur = pieces[i]
        points += Offset(prev.right, cur.top)
        points += Offset(cur.right, cur.top)
    }
    val last = pieces.last()
    points += Offset(last.right, last.bottom)
    points += Offset(last.left, last.bottom)
    for (i in pieces.size - 1 downTo 1) {
        val cur = pieces[i]
        val prev = pieces[i - 1]
        points += Offset(cur.left, cur.top)
        points += Offset(prev.left, cur.top)
    }
    return simplifyOrthogonal(points)
}

/** 去掉重复点与共线点（正交多边形只有横竖两向，同 x 或同 y 连着三点就是多余的中间点）。 */
private fun simplifyOrthogonal(points: List<Offset>): List<Offset> {
    val out = ArrayList<Offset>(points.size)
    for (p in points) {
        if (out.isNotEmpty() && near(out.last(), p)) continue
        out += p
    }
    while (out.size > 1 && near(out.first(), out.last())) out.removeAt(out.size - 1)
    var changed = true
    while (changed && out.size > 2) {
        changed = false
        for (i in out.indices) {
            val a = out[(i - 1 + out.size) % out.size]
            val b = out[i]
            val c = out[(i + 1) % out.size]
            val vertical = near(a.x, b.x) && near(b.x, c.x)
            val horizontal = near(a.y, b.y) && near(b.y, c.y)
            if (vertical || horizontal) {
                out.removeAt(i)
                changed = true
                break
            }
        }
    }
    return out
}

private fun near(a: Offset, b: Offset): Boolean = near(a.x, b.x) && near(a.y, b.y)

private fun near(a: Float, b: Float): Boolean = kotlin.math.abs(a - b) <= NOTE_GEOM_EPS

/**
 * 点击区 = 原文墨迹 + 外轮廓以内（方案 §3.5 第 5 条）：外轮廓就是 [noteOutlinePieces] 那些矩形
 * 的并集，所以落在任何一块里都算点中。
 */
internal fun noteClickRects(candidate: NoteSlotCandidate, inkRects: List<Rect>): List<Rect> {
    val shape = if (candidate.segments.isEmpty()) {
        listOf(candidate.rect)
    } else {
        noteOutlinePieces(candidate.segments.map { it.rect })
    }
    return inkRects + shape
}

/** 点是不是落在「原文墨迹 + 外轮廓以内」。 */
internal fun noteClickContains(
    candidate: NoteSlotCandidate,
    inkRects: List<Rect>,
    point: Offset,
): Boolean = noteClickRects(candidate, inkRects).any { it.contains(point) }

