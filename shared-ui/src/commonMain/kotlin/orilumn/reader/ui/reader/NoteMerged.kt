package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.max
import kotlin.math.min

/**
 * 一条批注**跨几个区**排成 L 形（`docs/批注空白区与定位-重构方案.md` §3.5）。
 *
 * 这一版只做**侧位**（左 / 右）向下并区：同一个区放不下整句时，并入它下面**同侧**
 * 或**整行**、上下连续、且与已有段横向有重叠的区；文字始终从上往下排，每进一段按
 * 那一段的宽度重排，所以窄的行侧区接上宽的段间距区就是一个 L（§3.5 第 8、9 条）。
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

