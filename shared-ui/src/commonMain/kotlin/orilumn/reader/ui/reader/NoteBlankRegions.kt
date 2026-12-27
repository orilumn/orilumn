package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import kotlin.math.max
import kotlin.math.min

/**
 * 一个空白区是**怎么来的**。
 *
 * 四种粒度对着 `docs/批注空白区与定位-重构方案.md` §2：
 * 行侧（一条行带里的空档）、空行（整行空着一个区）、段间距（两块之间合并后的那一段）、
 * 页边距带（首行之上 / 末行之下的页边距，2026-12-23 用户定口启用）。
 */
internal enum class NoteRegionKind {
    /** 一条正文行的**行带**里、被字与图形切出来的空档。 */
    LINE_SIDE,

    /** 空行整行一个区（行表由 `pageTextLines(includeBlankLines = true)` 提供）。 */
    EMPTY_LINE,

    /** 相邻两块之间合并后的段间距，可以放多行批注。 */
    PARAGRAPH_GAP,

    /**
     * 页边距带：页面顶到首行墨迹上缘（上）/ 末行墨迹下缘到页面底（下）的一条横带，
     * **横向取满可放批注的页宽**（含左右页边距）；页首 / 页尾不是段间距（2026-12-27 用户定口）。
     * 页码等页眉页脚占位按障碍从此带扣除。
     */
    PAGE_MARGIN,
}

/**
 * 一个空白区（用户层，页坐标）：布点只认这张表，不再从「整页减障碍」的极大矩形里挑。
 *
 * [rect] 就是**可用矩形**：字墨迹、高亮带、划线带、图形都已经从里面扣掉，
 * 所以「放不放得下」直接拿它的高去比旁注行高，不必再扣一遍。
 *
 * 横向范围含左右页边距（从页面边内收 [NoteMetrics.edge] 起算）；纵向按 §2.1 的**行带**，
 * 给出版心左右缘时，页面顶到首行墨迹上缘 / 末行墨迹下缘到页面底各切一条
 * [NoteRegionKind.PAGE_MARGIN] 带，横向取满 [bounds]（含左右页边距）——页面首尾的空白
 * 不是段间距（2026-12-27 用户定口）。行带在行间空档处与上下相邻行**有重叠**
 * （本行上缘 = 上一行墨迹下缘），这是方案允许的：每条候选只认自己锚定的行带，落位时按已占矩形避让。
 *
 * @property id 页内稳定序号（自上而下、自左而右），保证同一输入同一结果。
 * @property lineIndex 锚定的正文行；段间距区取**上块末行**；页边距带上带取 -1（首行之上）、下带取末行。
 * @property blockId 锚定行的块序号。
 * @property openLeft / openRight 左 / 右竖直边是不是**开放边**（与行带边界重合，界外只有页边距、没有墨迹）。
 *   行带从 [bounds] 两端切起：区的边与带边重合就是开放边，否则那条边是障碍墨迹（字 / 实体）的缘。
 *   2026-12-22 用户定口：批注有底色 / 边框时，远侧（非出线侧）与遇到的墨迹之间留 0.5em
 *   （见 [NoteMetrics.farInkGap]）；开放边没有墨迹，不留这个空隙。缺省 `true`（按开放处理，
 *   手工构造的区与旧调用方行为不变）。
 */
internal data class NoteBlankRegion(
    val id: Int,
    val kind: NoteRegionKind,
    val rect: Rect,
    val lineIndex: Int,
    val blockId: Int,
    val openLeft: Boolean = true,
    val openRight: Boolean = true,
)

/** 区宽的下限：少于 3 个汉字宽的字缝不算区（英文文档用同一绝对距离，§2.6）。 */
internal const val NOTE_REGION_MIN_CHARS: Float = 3f

/**
 * 把一页正文切成**空白区**（`docs/批注空白区与定位-重构方案.md` §2）。
 *
 * 行侧区：按 §2.1 给每条正文行算一条**行带**（上缘 = 上一行墨迹下缘，下缘 = 下一行墨迹上缘，
 * 首末行取版心上下缘），横向从 [bounds] 两端算起，减去落在带内的**字墨迹**与**实体**
 * （图形 / 表格 / 线条 / 高亮带 / 划线带）。行带把行距算进来了，所以批注可以贴着字旁边、
 * 纵向伸进上下行距，只要不碰上下行的墨迹。
 *
 * 空行区：`<p><br></p>` 这类一个字也没有的行按 [NoteTextLine.blank] 认（行表要由调用方开口，
 * 见 `pageTextLines(includeBlankLines = true)`），整条行带就是一个区，只扣实体障碍。
 *
 * 段间距区：相邻两行 `blockId` 不同时，两块之间那一段（上块末行墨迹下缘 → 下块首行墨迹上缘）
 * 单独成区。两块的 margin 已在排版层合并过，这里只认实际空档，不再拆；空行旁边不再另算，
 * 那一整块由空行区覆盖。
 *
 * 表格：单元格文本与表线已经随行窗和背景下发——单元格是行、表线在 [solids] 里，
 * 不再需要单独的表格几何入口（方案 §2.8 的「表格整体」这一条不成立）。
 *
 * 区按「最上、同高取最左」递归切分：取一块还没切完的矩形，找出与它相交的那块墨迹，
 * 按它把矩形切成上 / 下（整宽）与中段左 / 右四块继续切，因此结果是**互不重叠**的矩形分区
 * （同一条行带内），不会出现「两块区共用一段空白」。
 *
 * @param lines 本页正文行（自上而下；块序号与墨迹边界来自渲染层）。
 * @param textInk 本页**字墨迹**（一行一个矩形，已收紧到首末字）：层的归属按中心点判行。
 * @param solids 本页实体障碍（图形 / 表格 / 线条 / 高亮带 / 划线带，页坐标）。
 * @param bounds 可放批注的整页横向范围（已扣屏幕边 [NoteMetrics.edge]，含左右页边距）。
 * @param contentTop 版心上缘（首行行带的上界）。
 * @param contentBottom 版心下缘（末行行带的下界）。
 * @param bodyEm 正文字号（像素）：3 字阈值按它算。
 * @param minHeight 一行旁注的高度（透明框按字墨迹高）：矮于此的区直接丢掉。
 * @param contentLeft / @param contentRight 版心左右缘：两者都非 null 时启用页面上下
 *   [NoteRegionKind.PAGE_MARGIN] 带（横向取满 [bounds]，含左右页边距）；**缺省 null = 不切**
 *   （旧口径，纯行带测试与旧调用方行为不变）。
 * @param headerFooter 页眉 / 页脚占位（页坐标）：与 [solids] 同路作为障碍扣除，页码从这里传入。
 *   被障碍切出的薄片也保留（只要求有正高度且过宽度门槛）：扩框链可能只借它接一截高度，
 *   不能因为矮于一行旁注就在空白区表里消失。
 */
internal fun noteBlankRegions(
    lines: List<NoteTextLine>,
    textInk: List<Rect>,
    solids: List<Rect>,
    bounds: Rect,
    contentTop: Float,
    contentBottom: Float,
    bodyEm: Float,
    minHeight: Float,
    contentLeft: Float? = null,
    contentRight: Float? = null,
    headerFooter: List<Rect> = emptyList(),
): List<NoteBlankRegion> {
    if (lines.isEmpty() || bounds.width <= 0f || bounds.height <= 0f) return emptyList()
    val minW = max(bodyEm * NOTE_REGION_MIN_CHARS, 1f)
    val minH = max(minHeight, 1f)
    val inkByLine = textInkByLine(lines, textInk)
    val out = ArrayList<NoteBlankRegion>()
    val pageMargins = contentLeft != null && contentRight != null
    // 页眉 / 页脚占位（含页码）与实体障碍同路扣除：行带与边距带都按它切。
    val allSolids = if (headerFooter.isEmpty()) solids else solids + headerFooter

    fun push(kind: NoteRegionKind, piece: Rect, lineIndex: Int, blockId: Int) {
        if (piece.width + NOTE_GEOM_EPS < minW || piece.height + NOTE_GEOM_EPS < minH) return
        out += NoteBlankRegion(
            id = 0,
            kind = kind,
            rect = piece,
            lineIndex = lineIndex,
            blockId = blockId,
            // 行带横向从 bounds 两端切起：区的边与带边重合 = 界外只有页边距（开放边）；
            // 否则那条边是切它的洞（障碍墨迹）的缘。
            openLeft = piece.left <= bounds.left + NOTE_GEOM_EPS,
            openRight = piece.right >= bounds.right - NOTE_GEOM_EPS,
        )
    }

    for (i in lines.indices) {
        val line = lines[i]
        // §2.1：上缘取上一行的墨迹下缘（空行不参与取边界），首行用版心上缘。
        val bandTop = if (i == 0) {
            contentTop
        } else {
            max(lines[i - 1].inkBottom, contentTop)
        }
        val bandBottom = if (i == lines.size - 1) {
            contentBottom
        } else {
            min(lines[i + 1].inkTop, contentBottom)
        }
        // 行带必须罩住本行墨迹：几何异常（墨迹越过邻行边界）时按本行墨迹兜底。
        val top = max(min(bandTop, line.inkTop), bounds.top)
        val bottom = min(max(bandBottom, line.inkBottom), bounds.bottom)
        if (bottom <= top) continue
        if (line.blank) {
            // 空行一个字也没有：整条行带都是空白，只扣实体障碍。
            val band = Rect(bounds.left, top, bounds.right, bottom)
            for (piece in splitBlank(band, allSolids)) {
                push(NoteRegionKind.EMPTY_LINE, piece, i, line.blockId)
            }
            continue
        }
        // 字墨迹按**整条行带**高算洞（§2.2）：行带上下那两段行距是给旁注伸进来的，
        // 不是「本行墨迹之上的一块独立空白」——否则每行都会多出一条与段间距区重叠的横条。
        //
        // 两个例外（§2.1「首行上缘 / 末行下缘取版心」）：首行墨迹之上的版心空白、
        // 末行墨迹之下的版心空白不是行距，是页内真实的空白，必须能在那里落位。
        // 所以首行洞顶取墨迹上缘、末行洞底取墨迹下缘；只有一行的页面两头都取墨迹。
        val holeTop = if (i == 0) line.inkTop else top
        val holeBottom = if (i == lines.size - 1) line.inkBottom else bottom
        val holes = ArrayList<Rect>(inkByLine[i].size + allSolids.size)
        for (ink in inkByLine[i]) holes += Rect(ink.left, holeTop, ink.right, holeBottom)
        holes += allSolids
        val band = Rect(bounds.left, top, bounds.right, bottom)
        for (piece in splitBlank(band, holes)) {
            val aboveText = piece.bottom <= line.inkTop + NOTE_GEOM_EPS
            val belowText = piece.top >= line.inkBottom - NOTE_GEOM_EPS
            when {
                // 首行上方 / 末行下方不是段间距：启用页面边距时并入下方统一生成的
                // [NoteRegionKind.PAGE_MARGIN] 横带；未启用时保留旧口径。
                // 中间行的上下那两条是行间距，不单独建区（§1「单行区」）。
                aboveText && i == 0 -> {
                    if (!pageMargins) push(NoteRegionKind.PARAGRAPH_GAP, piece, -1, line.blockId)
                }
                belowText && i == lines.size - 1 -> {
                    if (!pageMargins) push(NoteRegionKind.PARAGRAPH_GAP, piece, i, line.blockId)
                }
                aboveText || belowText -> Unit
                else -> push(NoteRegionKind.LINE_SIDE, piece, i, line.blockId)
            }
        }
    }

    for (i in 0 until lines.size - 1) {
        val upper = lines[i]
        val lower = lines[i + 1]
        if (upper.blockId == lower.blockId) continue
        // 空行那一整块已经由空行区覆盖（它自己的行带跨到相邻正文墨迹），不再拆出段间距区。
        if (upper.blank || lower.blank) continue
        // 两块之间真正空出来的那一段（§2.4）：上块末行墨迹下缘 → 下块首行墨迹上缘。
        val top = max(upper.inkBottom, bounds.top)
        val bottom = min(lower.inkTop, bounds.bottom)
        if (bottom - top < minH) continue
        val band = Rect(bounds.left, top, bounds.right, bottom)
        for (piece in splitBlank(band, allSolids)) {
            push(NoteRegionKind.PARAGRAPH_GAP, piece, i, upper.blockId)
        }
    }

    // 页面上下边距带（2026-12-27 用户定口）：页面顶到首行墨迹上缘 / 末行墨迹下缘到页面底，
    // 横向取满 bounds（含左右页边距）；页面首尾不是段间距。给出版心左右缘才启用
    // （contentLeft / contentRight 缺省 null = 旧口径不切）；页眉页脚占位随障碍扣除。
    if (pageMargins) {
        val spanLeft = bounds.left
        val spanRight = bounds.right
        if (spanRight - spanLeft > NOTE_GEOM_EPS) {
            fun pushMargin(piece: Rect, lineIndex: Int, blockId: Int) {
                // 边距带整体高度仍要求够一行旁注（由调用处判）；被页眉 / 页码切出的薄片
                // 不按 minH 丢掉：扩框链可能只借它接到下一段，单区放不放得下由候选再判。
                if (piece.width + NOTE_GEOM_EPS < minW || piece.height <= NOTE_GEOM_EPS) return
                out += NoteBlankRegion(
                    id = 0,
                    kind = NoteRegionKind.PAGE_MARGIN,
                    rect = piece,
                    lineIndex = lineIndex,
                    blockId = blockId,
                    // 区的边与带边重合 = 界外只有页面边（没有墨迹），按开放边算；
                    // 被页眉页脚切出的内缘才是障碍缘。
                    openLeft = piece.left <= spanLeft + NOTE_GEOM_EPS,
                    openRight = piece.right >= spanRight - NOTE_GEOM_EPS,
                )
            }
            val first = lines.first()
            val topEnd = if (first.blank) {
                min(max(min(contentTop, first.inkTop), bounds.top), bounds.bottom)
            } else {
                min(max(first.inkTop, bounds.top), bounds.bottom)
            }
            if (topEnd - bounds.top + NOTE_GEOM_EPS >= minH) {
                val band = Rect(spanLeft, bounds.top, spanRight, topEnd)
                for (piece in splitBlank(band, allSolids)) {
                    // 上带锚在首行之上：lineIndex = -1（与旧「首行上方」区同一把尺）。
                    pushMargin(piece, -1, first.blockId)
                }
            }
            val last = lines.last()
            val bottomStart = if (last.blank) {
                max(min(max(contentBottom, last.inkBottom), bounds.bottom), bounds.top)
            } else {
                max(min(last.inkBottom, bounds.bottom), bounds.top)
            }
            if (bounds.bottom - bottomStart + NOTE_GEOM_EPS >= minH) {
                val band = Rect(spanLeft, bottomStart, spanRight, bounds.bottom)
                for (piece in splitBlank(band, allSolids)) {
                    // 下带锚在末行：lineIndex = 末行（与旧「末行下方」区同一把尺）。
                    pushMargin(piece, lines.size - 1, last.blockId)
                }
            }
        }
    }

    // 稳定序号：自上而下、自左而右。切分顺序与障碍顺序都不参与，结果只跟几何有关。
    return out
        .sortedWith(compareBy({ it.rect.top }, { it.rect.left }, { it.rect.bottom }, { it.rect.right }))
        .mapIndexed { index, region -> region.copy(id = index) }
}

/**
 * 把字墨迹按**中心点**归到正文行：行带都互相压着，用行盒归属会含糊。
 *
 * 落在所有行盒之外（页眉图形、行间插图里的字）的墨迹直接丢掉——它不属于任何一条正文行，
 * 由 [solids] 那条路去挡。
 */
private fun textInkByLine(lines: List<NoteTextLine>, textInk: List<Rect>): Array<ArrayList<Rect>> {
    val byLine = Array(lines.size) { ArrayList<Rect>(2) }
    for (ink in textInk) {
        val cy = ink.center.y
        var hit = -1
        for (i in lines.indices) {
            val r = lines[i].rect
            if (cy >= r.top && cy <= r.bottom) {
                hit = i
                break
            }
        }
        if (hit >= 0) byLine[hit].add(ink)
    }
    return byLine
}

/**
 * 把 [band] 按 [holes] 切成互不重叠的空白矩形。
 *
 * 每次挑**最上、同高最左**的那块洞，按它把矩形切成上 / 下（整宽）与中段左 / 右四块，
 * 再递归。切出来的每一块都不含洞，合起来刚好是原矩形减洞。
 */
private fun splitBlank(band: Rect, holes: List<Rect>): List<Rect> {
    val out = ArrayList<Rect>(4)
    val candidates = ArrayList<Rect>(holes.size)
    for (h in holes) {
        if (!h.overlaps(band)) continue
        val clipped = Rect(
            max(h.left, band.left),
            max(h.top, band.top),
            min(h.right, band.right),
            min(h.bottom, band.bottom),
        )
        if (clipped.width > 0f && clipped.height > 0f) candidates += clipped
    }
    splitInto(out, band, candidates)
    return out
}

private fun splitInto(out: MutableList<Rect>, r: Rect, holes: List<Rect>) {
    if (r.width <= 0f || r.height <= 0f) return
    var pick: Rect? = null
    for (h in holes) {
        if (!h.overlaps(r)) continue
        val cur = pick
        if (cur == null ||
            h.top < cur.top - NOTE_GEOM_EPS ||
            (h.top <= cur.top + NOTE_GEOM_EPS && h.left < cur.left)
        ) {
            pick = h
        }
    }
    val h = pick ?: run {
        out += r
        return
    }
    val top = max(h.top, r.top)
    val bottom = min(h.bottom, r.bottom)
    val left = max(h.left, r.left)
    val right = min(h.right, r.right)
    // 上、下整宽；中段左右各一。四块互不重叠，合起来就是 r 减 h。
    if (top > r.top) splitInto(out, Rect(r.left, r.top, r.right, top), holes)
    if (bottom < r.bottom) splitInto(out, Rect(r.left, bottom, r.right, r.bottom), holes)
    if (top < bottom) {
        if (left > r.left) splitInto(out, Rect(r.left, top, left, bottom), holes)
        if (right < r.right) splitInto(out, Rect(right, top, r.right, bottom), holes)
    }
}
