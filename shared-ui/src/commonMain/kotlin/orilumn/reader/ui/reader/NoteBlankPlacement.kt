package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.time.TimeSource
import orilumn.reader.io.Logger

/**
 * 批注布点（新管道：`docs/批注空白区与定位-重构方案.md`）。
 *
 * 按页切成空白区 → 每条批注在区上生成候选（单区放不下整句时，逐个串连续空白区
 * 向外扩成**一个矩形框**，顶满版心的行切断连续性，§3.5）→ 同区竞争 / 扩展框裁决
 * → 按候选直接生成引线。
 * 旧实现保留在 [noteBubblePlacementsLegacy] 作为回退通道。
 */
internal fun noteBubblePlacements(
    noteInk: List<NoteInk>,
    obstacles: NoteObstacles,
    contentLeft: Float,
    contentRight: Float,
    contentBottom: Float,
    pageRight: Float,
    fontPx: Float,
    pageBottom: Float = contentBottom,
    noteStyle: NoteStyle = NoteStyle.forBody(fontPx),
    noteTextSizer: NoteTextSizer = EstimatedNoteTextSizer,
    collapseAll: Boolean = false,
    iconEmPx: Float = NOTE_ICON_FONT_DP,
    noteFramed: Boolean = true,
    highlightBands: List<Rect> = emptyList(),
    contentTop: Float = 0f,
    /** 页眉 / 页脚占位（页坐标，含实测页码障碍）：与实体障碍同路扣除。 */
    headerFooter: List<Rect> = emptyList(),
): List<NoteBubble> {
    if (noteInk.isEmpty()) return emptyList()
    val startMark = TimeSource.Monotonic.markNow()
    noteArrowRouteTries = 0
    val metrics = NoteMetrics(
        noteStyle,
        framed = noteFramed,
        // 墨迹带按真实字体度量算（半行距居中），量画同源；尺子量不到才回落常量。
        fontBoxPx = noteTextSizer.fontBoxPx(noteStyle.fontPx),
        ascentPx = noteTextSizer.fontAscentPx(noteStyle.fontPx),
        bodyPx = fontPx.coerceAtLeast(1f),
    )
    val body = fontPx.coerceAtLeast(1f)
    val small = metrics.em
    val lineH = metrics.lineH
    val marginX = metrics.marginX
    val marginY = metrics.marginY
    val gap = body * 0.25f

    val pageBounds = Rect(
        0f,
        0f,
        max(contentRight, pageRight),
        max(contentBottom, pageBottom),
    )
    val blankBounds = Rect(
        pageBounds.left + metrics.edge,
        pageBounds.top + metrics.edge,
        pageBounds.right - metrics.edge,
        pageBounds.bottom - metrics.edge,
    )

    val ordered = noteInk
        .filter { it.text.isNotBlank() && it.rects.isNotEmpty() }
        .sortedWith(compareBy({ it.rects.minOf { r -> r.top } }, { it.annotationId }))
    if (ordered.isEmpty()) return emptyList()

    val iconW = max(iconEmPx, 4f)
    val iconH = max(iconEmPx * NOTE_ICON_ASPECT, 3f)
    val icons = ArrayList<Rect>()
    fun iconBubble(note: NoteInk): NoteBubble {
        var icon = noteIconRect(note, gap * 0.4f, iconW, iconH, pageBounds)
        var guard = 0
        while (icons.any { it.overlaps(icon) } && guard < 16) {
            val step = iconH + marginY
            icon = Rect(icon.left, icon.top + step, icon.right, icon.bottom + step)
            guard++
        }
        icons += icon
        return NoteBubble(
            annotationId = note.annotationId,
            text = note.text.trim(),
            leftPx = icon.left,
            topPx = icon.top,
            widthPx = iconW,
            heightPx = iconH,
            maxLines = 1,
            argb = note.argb,
            fontPx = small,
            compact = true,
        )
    }
    if (collapseAll) return ordered.map { iconBubble(it) }

    val rawLines = obstacles.textLines.ifEmpty {
        val merged = mergeTextLineRects(obstacles.textInk, body)
            .sortedWith(compareBy({ it.top }, { it.left }))
        var block = 0
        var prev: Rect? = null
        merged.mapIndexed { index, r ->
            if (prev != null && r.top - prev!!.bottom > prev!!.height * 1.5f) block++
            prev = r
            NoteTextLine(rect = r, blockId = block, index = index)
        }
    }
    val lines = rawLines.map { line ->
        if (line.blank) {
            line.copy(inkTop = line.rect.top, inkBottom = line.rect.bottom)
        } else {
            val ink = tightLineInk(line.rect, obstacles.arrowInk)
            line.copy(inkTop = ink.top, inkBottom = ink.bottom)
        }
    }
    val textObstacles = tightTextInk(obstacles.textInk, obstacles.arrowInk)
    val solids = obstacles.figures + obstacles.tables + obstacles.strokes + highlightBands
    val regionMinH = if (metrics.framed) lineH else metrics.inkHeight(1)
    val regions = noteBlankRegions(
        lines = lines,
        textInk = textObstacles,
        solids = solids,
        bounds = blankBounds,
        contentTop = contentTop,
        contentBottom = contentBottom,
        bodyEm = body,
        minHeight = regionMinH,
        // 页面上下边距带（2026-12-27 用户定口）：横向取满可放批注页宽（含左右页边距）。
        contentLeft = contentLeft,
        contentRight = contentRight,
        headerFooter = headerFooter,
    )
    val regionsMs = startMark.elapsedNow().inWholeMilliseconds

    val generated = runBlocking {
        ordered.map { note ->
            async(Dispatchers.Default) {
                val sizer = if (noteTextSizer is CachingNoteTextSizer) {
                    CachingNoteTextSizer(noteTextSizer.delegate)
                } else {
                    noteTextSizer
                }
                note.annotationId to noteSlotCandidates(
                    note, lines, regions, metrics, sizer,
                    contentLeft = contentLeft, contentRight = contentRight,
                    bounds = blankBounds,
                )
            }
        }.awaitAll().toMap()
    }
    val candidatesByNote = HashMap<Long, List<NoteSlotCandidate>>(ordered.size)
    for (note in ordered) {
        val list = generated.getValue(note.annotationId)
        if (list.isNotEmpty()) candidatesByNote[note.annotationId] = list
    }
    val candMs = startMark.elapsedNow().inWholeMilliseconds - regionsMs

    val placed = assignNoteSlots(ordered, candidatesByNote, regions, metrics)
    val assignMs = startMark.elapsedNow().inWholeMilliseconds - regionsMs - candMs

    val routeMark = TimeSource.Monotonic.markNow()
    val baseOut = ordered.map { note ->
        val choice = placed[note.annotationId]
        if (choice == null) {
            iconBubble(note)
        } else {
            NoteBubble(
                annotationId = note.annotationId,
                text = note.text.trim(),
                leftPx = choice.rect.left,
                topPx = choice.rect.top,
                widthPx = choice.rect.width,
                heightPx = choice.lines * lineH,
                maxLines = choice.lines,
                argb = note.argb,
                fontPx = small,
                padRightPx = metrics.rightPadFor(note.text),
            )
        }
    }
    logNotePlacementDebug(
        notes = ordered,
        candidatesByNote = candidatesByNote,
        placed = placed,
        regions = regions,
        lines = lines,
        metrics = metrics,
        compactById = baseOut.associate { it.annotationId to it.compact },
    )

    // 引线沿用《新版批注与引线规则》的 12 条：直线 / 折线 / 弧线与避障、行间中线、
    // 0.5em 收角带、页边距绕行都交给完整路由，不按框与原文的几何直连（会穿字、指错角）。
    val inkById = ordered.associateBy { it.annotationId }
    val bubbleRects = HashMap<Long, Rect>(ordered.size)
    val bubbleInks = HashMap<Long, Rect>(ordered.size)
    for (b in baseOut) {
        if (b.compact) continue
        val choice = placed[b.annotationId] ?: continue
        bubbleRects[b.annotationId] = choice.rect
        bubbleInks[b.annotationId] = metrics.solidRect(choice.rect, b.maxLines)
    }
    val arrowGlyphs = obstacles.arrowInk.ifEmpty { obstacles.textInk }
    val lineBoxes = lines.map { it.rect }
    val arrowSolids = obstacles.figures + obstacles.tables + obstacles.strokes
    val routeOrder = baseOut.sortedBy { b ->
        if (placed[b.annotationId]?.side.isAboveFamily) 0 else 1
    }
    val drawn = ArrayList<NoteArrow>(baseOut.size)
    val arrowById = HashMap<Long, NoteArrow?>(baseOut.size)
    for (b in routeOrder) {
        if (b.compact) continue
        val choice = placed[b.annotationId] ?: continue
        val noteInk = inkById[b.annotationId] ?: continue
        val ink = noteInk.arrowInk
        val self = bubbleRects.getValue(b.annotationId)
        val anchorRow = noteArrowRow(
            bubble = self,
            ink = ink,
            lines = lines,
            fallbackRow = choice.anchorLine,
        )
        val targetInk = if (anchorRow in lines.indices) {
            ink.filter { nearestLineIndex(it, lines) == anchorRow }
        } else {
            emptyList()
        }
        val inkRects = noteInk.rects
        val cornerInk = if (anchorRow in lines.indices) {
            inkRects.filter { nearestLineIndex(it, lines) == anchorRow }
        } else {
            emptyList()
        }
        val marginSide = if (anchorRow in lines.indices) {
            noteRowMarginSide(inkRects, lines, anchorRow, body)
        } else {
            0
        }
        val others = baseOut.asSequence()
            .filter { it.annotationId != b.annotationId && !it.compact }
            .mapNotNull { bubbleRects[it.annotationId] }
            .toList()
        val otherInks = baseOut.asSequence()
            .filter { it.annotationId != b.annotationId && !it.compact }
            .mapNotNull { bubbleInks[it.annotationId] }
            .toList()
        val arrowTrace = mutableListOf<String>()
        val arrow = routeNoteArrow(
            bubble = self,
            inkRects = ink,
            glyphs = arrowGlyphs,
            solids = arrowSolids,
            otherBubbles = others,
            otherInk = otherInks,
            drawnArrows = drawn,
            lineH = lineH,
            noteLines = b.maxLines,
            side = choice.side,
            lineBoxes = lineBoxes,
            targetInk = targetInk,
            rowBoxEntry = noteInk.rowBoxEntry,
            underlineBands = noteInk.underlineRects,
            pageLines = obstacles.arrowLines,
            cornerInk = cornerInk,
            marginSide = marginSide,
            bubbleSolid = noteFramed,
            halfGap = interlineHalfGap(lines),
            trace = arrowTrace,
        )
        if (arrow != null) drawn += arrow
        arrowById[b.annotationId] = arrow
        Logger.d(
            "Orilumn.NOTE",
            "NOTE-DBG-ARROW id=${b.annotationId} anchorRow=$anchorRow marginSide=$marginSide" +
                " arrow=${if (arrow == null) "none" else noteArrowSummary(arrow)}" +
                " trace=[${arrowTrace.joinToString("; ")}]",
        )
    }
    val out = baseOut.map { b ->
        if (b.compact) b else b.copy(arrow = arrowById[b.annotationId])
    }
    val routeMs = routeMark.elapsedNow().inWholeMilliseconds

    Logger.d(
        "Orilumn.NOTE",
        "NOTE-PLACE notes=${ordered.size}" +
            " free=$regionsMs cand=$candMs assign=$assignMs" +
            " route=$routeMs tries=$noteArrowRouteTries" +
            " routeMax=$routeMs" +
            " total=${startMark.elapsedNow().inWholeMilliseconds}",
    )
    return out
}

/**
 * 批注定位调试日志（用户层，只观察不改结果）。
 *
 * 每条批注输出：选区、最终框、命中候选的名次与类别、空白区来源、竞争是否让位，
 * 以及**为什么是这个位置**的显式比较：距离基准（上=首行−区行 / 下=区行−末行）、
 * 胜者与次位候选逐键比较的第一个分歧键、最近的上 / 下候选、锚行压框跨度与重叠、
 * 锚行贴边判定；另输出整页空白区表与选区带的行盒 / 墨迹缘，方便反查
 * 「为什么舍近求远」「为什么没走页边距」。
 */
private fun logNotePlacementDebug(
    notes: List<NoteInk>,
    candidatesByNote: Map<Long, List<NoteSlotCandidate>>,
    placed: Map<Long, NoteSlotCandidate>,
    regions: List<NoteBlankRegion>,
    lines: List<NoteTextLine>,
    metrics: NoteMetrics,
    compactById: Map<Long, Boolean>,
) {
    fun f(v: Float): String = ((v * 10f).roundToInt() / 10f).toString()
    fun r(rect: Rect): String = "(${f(rect.left)},${f(rect.top)},${f(rect.right)},${f(rect.bottom)})"
    fun text(v: String): String {
        val one = v.trim().replace('\n', ' ')
        return if (one.length <= 24) one else one.take(24) + "…"
    }
    fun regionText(region: NoteBlankRegion?): String =
        if (region == null) "none" else
            "${region.id}:${region.kind}/line=${region.lineIndex} rect=${r(region.rect)}"

    for (region in regions) {
        Logger.d(
            "Orilumn.NOTE",
            "NOTE-DBG-REGION id=${region.id} kind=${region.kind} line=${region.lineIndex}" +
                " block=${region.blockId} rect=${r(region.rect)}" +
                " w=${f(region.rect.width)} h=${f(region.rect.height)}",
        )
    }

    // 正文行带：选区落到的行上下各多印一行，给「贴不贴行首 / 行末」与行数距离当依据。
    var bandLo = Int.MAX_VALUE
    var bandHi = Int.MIN_VALUE
    for (note in notes) {
        for (i in lines.indices) {
            val l = lines[i].rect
            if (note.rects.any { it.center.y >= l.top && it.center.y <= l.bottom }) {
                bandLo = minOf(bandLo, i)
                bandHi = maxOf(bandHi, i)
            }
        }
    }
    if (bandLo <= bandHi) {
        for (i in (bandLo - 1)..(bandHi + 1)) {
            val l = lines.getOrNull(i) ?: continue
            Logger.d(
                "Orilumn.NOTE",
                "NOTE-DBG-LINE i=$i blank=${l.blank} rect=${r(l.rect)}" +
                    " inkL=${f(l.inkLeft)} inkR=${f(l.inkRight)} baseline=${f(l.baseline)}",
            )
        }
    }

    for (note in notes) {
        val id = note.annotationId
        val chain = candidatesByNote[id].orEmpty()
        val choice = placed[id]
        val compact = compactById[id] == true
        val inks = note.rects.joinToString(",") { r(it) }
        if (choice == null || compact) {
            val rule = if (chain.isEmpty()) {
                "整页没有整句放得下的合法候选（空白区不足 / 分类不匹配）→ 退小图标"
            } else {
                "候选链 ${chain.size} 个都在单区竞争中没放下 → 退小图标"
            }
            Logger.d(
                "Orilumn.NOTE",
                "NOTE-DBG-NOTE id=$id text=\"${text(note.text)}\" inks=[$inks]" +
                    " chosen=COMPACT reason=\"$rule\"" +
                    (if (chain.isEmpty()) "" else " candidates=${chain.take(12).joinToString(" | ") { dbgCandidate(it, regions) }}"),
            )
            continue
        }

        // 在候选链里找回实际命中的那一个候选：字段相同，同区排布后只有 rect 可能错开过。
        val index = chain.indexOfFirst { sameCandidateSlot(it, choice) }.let { if (it < 0) -1 else it }
        val baseCandidate = if (index >= 0) chain[index] else choice
        val movedByPack = baseCandidate.rect != choice.rect
        val chosenRegion = regions.getOrNull(choice.regionId)

        // 为什么是这个位置：距离基准（上=首行−区行 / 下=区行−末行）、与次位候选的
        // 逐键比较、最近的上 / 下候选、锚行压框跨度与重叠、锚行贴边判定。
        val selLines = lines.indices.filter { i ->
            val l = lines[i].rect
            note.rects.any { it.center.y >= l.top && it.center.y <= l.bottom }
        }
        val first = selLines.firstOrNull() ?: -1
        val last = selLines.lastOrNull() ?: -1
        val aboveSpan = if (first in lines.indices) inkSpanOn(note, lines, first) else null
        val belowSpan = if (last in lines.indices) inkSpanOn(note, lines, last) else null
        fun spanText(s: Pair<Float, Float>?) =
            if (s == null) "none" else "(${f(s.first)},${f(s.second)})"
        fun vertKey(c: NoteSlotCandidate): Int =
            if (c.slotClass == NoteSlotClass.SIDE) 0 else c.lineDistance
        // 右侧让位判定（与 noteSlotOrder 的降档键一致）：右侧没有单区候选时，
        // 右侧扩展框全部让位到相邻 / 隔行之后。
        val demoteRight = chain.none {
            it.slotClass == NoteSlotClass.SIDE && it.side == NoteSide.RIGHT && !it.expanded
        }
        fun isDemotedRight(c: NoteSlotCandidate) =
            demoteRight && c.slotClass == NoteSlotClass.SIDE && c.side == NoteSide.RIGHT
        fun distBasis(c: NoteSlotCandidate): String = when {
            c.slotClass == NoteSlotClass.SIDE -> "字数距"
            c.side.isAboveSlot ->
                "上隔行数=首行$first−区行${regions.getOrNull(c.regionId)?.lineIndex}−1"
            else ->
                "下隔行数=区行${regions.getOrNull(c.regionId)?.lineIndex}−首行$first−1"
        }
        fun orderDiff(a: NoteSlotCandidate, b: NoteSlotCandidate): String = when {
            isDemotedRight(a) != isDemotedRight(b) ->
                "扩展框让位（右侧只能扩框 → 排在相邻/隔行之后）"
            a.slotClass != b.slotClass -> "类别 ${a.slotClass} vs ${b.slotClass}"
            vertKey(a) != vertKey(b) -> "纵向隔行数 ${vertKey(a)} vs ${vertKey(b)}"
            a.sidePrefRank != b.sidePrefRank -> "侧位优先档 ${a.sidePrefRank} vs ${b.sidePrefRank}"
            a.horizontalEm != b.horizontalEm -> "横向整em ${a.horizontalEm} vs ${b.horizontalEm}"
            a.sideLineRank != b.sideLineRank -> "指定行名次"
            a.side.isAboveSlot != b.side.isAboveSlot -> "上优先"
            a.side.isRightSlot != b.side.isRightSlot -> "右优先"
            a.regionId != b.regionId -> "区序"
            else -> "全平"
        }
        fun nearestOf(isAbove: Boolean): String {
            val c = chain.firstOrNull {
                if (isAbove) {
                    it.side.isAboveSlot
                } else {
                    it.side == NoteSide.BELOW || it.side == NoteSide.BELOW_LEFT ||
                        it.side == NoteSide.BELOW_RIGHT
                }
            } ?: return "无"
            return "区${c.regionId}(行=${regions.getOrNull(c.regionId)?.lineIndex})" +
                " ${c.side}/${c.slotClass} 隔行=${c.lineDistance}" +
                " 横向em=${c.horizontalEm}"
        }
        val belowFam = baseCandidate.side == NoteSide.BELOW ||
            baseCandidate.side == NoteSide.BELOW_LEFT ||
            baseCandidate.side == NoteSide.BELOW_RIGHT
        val press = if (baseCandidate.side.isAboveSlot) {
            aboveSpan
        } else if (belowFam) {
            belowSpan
        } else {
            note.rects.minOf { it.left } to note.rects.maxOf { it.right }
        }
        val runnerUp = chain.getOrNull((if (index >= 0) index else -1) + 1)
        val why = buildString {
            append(
                "胜者 ${baseCandidate.side}/${baseCandidate.slotClass} " +
                    "${distBasis(baseCandidate)}=${vertKey(baseCandidate)}",
            )
            if (runnerUp != null) {
                append(
                    "；次位 ${runnerUp.side}/${runnerUp.slotClass} " +
                        "${distBasis(runnerUp)}=${vertKey(runnerUp)}；" +
                        "首个分歧键=${orderDiff(baseCandidate, runnerUp)}",
                )
            } else {
                append("；无次位")
            }
            append("；最近上=${nearestOf(true)}；最近下=${nearestOf(false)}")
            append("；锚行压框跨度=${spanText(press)} 横向em隔=${baseCandidate.horizontalEm}")
        }
        val basis = buildString {
            append("首行=$first 末行=$last")
            append(" 上跨度=${spanText(aboveSpan)} 下跨度=${spanText(belowSpan)}")
            append(
                " atLineEdge=" +
                    (if (first in lines.indices && last in lines.indices) {
                        atLineEdge(note, lines, first, last)
                    } else {
                        false
                    }),
            )
            append(" 贴边:首行=${noteRowMarginSide(note.rects, lines, first, metrics.em)}")
            append(" 贴边:末行=${noteRowMarginSide(note.rects, lines, last, metrics.em)}")
        }

        val reason = buildString {
            append("按排序规则命中第 ${if (index >= 0) index + 1 else 1} 个候选")
            if (index > 0) append("（前 $index 个候选在竞争中没放下，已删掉、后面的依次顶上来）")
            if (movedByPack) {
                append("；同片空白区一起排：全放得下选引线距离之和最短的安排，" +
                    "放不下才按最多条数→长优先→原文顺序→id；排布后位置为 ${r(choice.rect)}")
            }
            if (choice.expanded) append("；单区放不下，改用连续空白区扩出的矩形框")
        }
        val rule = when {
            choice.expanded ->
                "单区候选放完/放不下 → 扩展框（逐个串连续空白区，最多串到整句放得下；" +
                    "顶满版心的行切断连续性、仅页边距可扩展时不串，§3.5）；" +
                    "与相撞的单区候选属于同一片空白区，合并按 §4.1 一起排（全放得下选引线距离" +
                    "之和最短，放不下按最多条数→长优先→原文顺序→id）；单独一组且与已落位框" +
                    "冲突时不推开、不挤掉已落位，删掉这一格、沿自己的候选链重新选下一个最合理的位置"
            choice.slotClass == NoteSlotClass.SIDE ->
                (if (isDemotedRight(choice))
                    "右侧单区放不下整句、只剩扩展框 → 扩展框让位：排到相邻/隔行之后，" +
                        "没有更近位置才兜底；"
                 else if (choice.sidePrefRank < NOTE_SIDE_NO_PREF_DEV_CHARS)
                    "${if (choice.side == NoteSide.LEFT) "左" else "右"}侧位优先档 ${choice.sidePrefRank} 压过相邻/隔行，不论距离；"
                 else
                    "${if (choice.side == NoteSide.LEFT) "左" else "右"}侧位不获优先（偏离 ≥$NOTE_SIDE_NO_PREF_DEV_CHARS），与相邻/隔行同场比远近；") +
                    "距离按字数=${choice.charDistance}；整行选区两侧同贴边同档取右；" +
                    "右侧硬优先只在右侧单区放得下整句时成立，只能扩框时作废、由距离接手；" +
                    "同距右优先左；" +
                    "框从空白区可见边界留 1rem（透明框折算到可见字缘；" +
                    "单行选区不贴行首 / 行末或 1rem 放不下整句时退最小留白）"
            choice.slotClass == NoteSlotClass.ADJACENT ->
                "${if (choice.side.isAboveSlot) "上" else "下"}方相邻（首行基准行距=${choice.lineDistance}）压过隔行；" +
                    "同距上优先下、右优先左、与原文 x 轴重叠大优先；" +
                    "角位横向近侧从空白区可见边界留 1rem"
            else ->
                "${if (choice.side.isAboveSlot) "上" else "下"}方隔行按首行基准行距=${choice.lineDistance}；" +
                    "同距上优先下；横向与原文重叠大优先；留白从空白区可见边界量"
        }
        Logger.d(
            "Orilumn.NOTE",
            "NOTE-DBG-NOTE id=$id text=\"${text(note.text)}\" inks=[$inks]" +
                " chosen=${choice.side}/${choice.slotClass}" +
                " rect=${r(choice.rect)}" +
                " region=${regionText(chosenRegion)}" +
                " charDist=${choice.charDistance} lineDist=${choice.lineDistance}" +
                " horizontalEm=${choice.horizontalEm} lines=${choice.lines} anchorLine=${choice.anchorLine}" +
                " expanded=${choice.expanded}" +
                " reason=\"$reason\" rule=\"$rule\"" +
                " basis=\"$basis\" why=\"$why\"" +
                " sameRegionRule=\"同一片空白区（含重叠行带与跨区扩展框）的候选合并一起排：" +
                "先尝试全部放下；放得下选多条批注引线距离之和最短的安排，" +
                "放不下才按最多条数→长优先→原文顺序→id；排不下或被别处已落位框挡住才删掉该候选、" +
                "沿候选链重新选下一个最合理的位置\"" +
                " candidates=${chain.take(12).joinToString(" | ") { dbgCandidate(it, regions) }}",
        )
    }
}

/** 引线形状摘要（调试日志）：变体 + 起终点 / 折线顶点。 */
private fun noteArrowSummary(a: NoteArrow): String = when (a) {
    is NoteArrow.Straight -> "Straight ${pt(a.start)}→${pt(a.end)}"
    is NoteArrow.Arc -> "Arc ${pt(a.start)}→${pt(a.end)} 横起=${a.startHorizontal}"
    is NoteArrow.Elbow -> "Elbow ${a.points.joinToString(",") { pt(it) }}"
    is NoteArrow.Curve -> "Curve ${pt(a.start)}→${pt(a.end)}"
    is NoteArrow.Rounded -> "Rounded ${a.points.joinToString(",") { pt(it) }}"
}

private fun pt(o: Offset): String = "(${o.x.toInt()},${o.y.toInt()})"

/** 判断两个候选是不是同一个候选槽位（忽略同区排布错开后的 rect）：用于在候选链里找回名次。 */
private fun sameCandidateSlot(a: NoteSlotCandidate, b: NoteSlotCandidate): Boolean =
    a.annotationId == b.annotationId &&
        a.regionId == b.regionId &&
        a.side == b.side &&
        a.slotClass == b.slotClass &&
        a.charDistance == b.charDistance &&
        a.lineDistance == b.lineDistance &&
        a.sideLineRank == b.sideLineRank &&
        a.lines == b.lines &&
        a.rect.width == b.rect.width &&
        a.rect.height == b.rect.height

private fun dbgCandidate(c: NoteSlotCandidate, regions: List<NoteBlankRegion>): String {
    fun f(v: Float): String = ((v * 10f).roundToInt() / 10f).toString()
    fun r(rect: Rect): String = "(${f(rect.left)},${f(rect.top)},${f(rect.right)},${f(rect.bottom)})"
    val region = regions.getOrNull(c.regionId)
    val kind = region?.let { "${it.kind}/line=${it.lineIndex}" } ?: "?"
    return "${c.side}/${c.slotClass} d=${c.charDistance}/${c.lineDistance}" +
        " region=${c.regionId}:$kind${if (region != null) "(${r(region.rect)})" else ""}" +
        " rect=${r(c.rect)}"
}
