package orilumn.reader.ui.reader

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
 * @return 排完的合并候选；断链、凑不满或超过 4 个行带时返回 `null`（换下一个候选）。
 */
internal fun mergeNoteDown(
    ink: NoteInk,
    regions: List<NoteBlankRegion>,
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
        if (region.rect.top > bandBottom + NOTE_GEOM_EPS) break
        val full = isFullWidthRegion(region, x1, x2)
        if (!full && !isSameSide(region, side, x1, x2)) continue
        // 横向必须与已有段重叠，否则并集断开（§3.5 第 3 条）。
        if (region.rect.left >= union.right - NOTE_GEOM_EPS ||
            region.rect.right <= union.left + NOTE_GEOM_EPS
        ) {
            continue
        }
        val left: Float
        val right: Float
        if (full) {
            // 整行的区（空行 / 段间距）两侧都到边：宽段就是 L 的那一横。
            left = region.rect.left
            right = region.rect.right
        } else if (side == NoteSide.RIGHT) {
            left = max(region.rect.left, union.left)
            right = region.rect.right
        } else {
            left = region.rect.left
            right = min(region.rect.right, union.right)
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
        val segLeft = if (side == NoteSide.RIGHT) left else right - box.width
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

/** 吃掉前 [chars] 个字（不含换行符）后剩下的文字。 */
private fun advanceNoteChars(text: String, chars: Int): String {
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
