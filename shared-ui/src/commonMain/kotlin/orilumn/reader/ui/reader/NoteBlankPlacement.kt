package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.time.TimeSource
import orilumn.reader.io.Logger

/**
 * 批注布点（新管道：`docs/批注空白区与定位-重构方案.md`）。
 *
 * 按页切成空白区 → 每条批注在区上生成候选 → 同区竞争 / 跨区合并 → 按候选直接生成引线。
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
): List<NoteBubble> {
    if (noteInk.isEmpty()) return emptyList()
    val startMark = TimeSource.Monotonic.markNow()
    noteArrowRouteTries = 0
    val metrics = NoteMetrics(noteStyle, framed = noteFramed)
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
                note.annotationId to noteSlotCandidates(note, lines, regions, metrics, sizer)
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
                segments = choice.segments,
                // 合并批注：热区沿外轮廓的每一块铺（原文的点击由正文命中负责）。
                hitRects = if (choice.segments.isEmpty()) {
                    emptyList()
                } else {
                    noteOutlinePieces(choice.segments.map { it.rect })
                },
            )
        }
    }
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
        )
        if (arrow != null) drawn += arrow
        arrowById[b.annotationId] = arrow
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
