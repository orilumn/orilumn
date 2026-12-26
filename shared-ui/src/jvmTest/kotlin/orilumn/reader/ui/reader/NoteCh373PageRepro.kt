package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect

/**
 * 真机 ch=373 那一页的**落位**复刻（桌面日志 2026-12-23 22:58:04）。
 *
 * 区表与四条批注的候选链都按日志原样抄下来，直接喂 [assignNoteSlots]：
 * 切区与候选生成不在这里重跑（那要整页正文与实测尺子），所以这是「给定输入、验落位」的复现，
 * 用来查「为什么这条批注被推那么远」。
 *
 * 度量按日志反推：页边 [NoteMetrics.edge] = 12 ⇒ em = 24 ⇒ fontPx = 24 / 0.72。
 * 框高 33.2 = 一行行距（em × 1.38 = 33.12），与日志逐格对得上。
 */
internal object NoteCh373PageRepro {

    private fun rect(l: Float, t: Float, r: Float, b: Float) = Rect(l, t, r, b)

    /** 日志里的整页空白区表。 */
    val regions: List<NoteBlankRegion> = listOf(
        NoteBlankRegion(0, NoteRegionKind.PAGE_MARGIN, rect(75f, 12f, 842f, 150f), -1, 188),
        NoteBlankRegion(1, NoteRegionKind.LINE_SIDE, rect(12f, 159f, 130.5f, 199.8f), 0, 188),
        NoteBlankRegion(2, NoteRegionKind.LINE_SIDE, rect(366.5f, 159f, 905f, 199.8f), 0, 188),
        NoteBlankRegion(3, NoteRegionKind.LINE_SIDE, rect(12f, 186f, 130.5f, 243f), 1, 189),
        NoteBlankRegion(4, NoteRegionKind.LINE_SIDE, rect(320.5f, 186f, 905f, 243f), 1, 189),
        NoteBlankRegion(5, NoteRegionKind.LINE_SIDE, rect(12f, 228f, 130.5f, 283.8f), 2, 190),
        NoteBlankRegion(6, NoteRegionKind.LINE_SIDE, rect(803f, 270f, 905f, 326f), 3, 190),
        NoteBlankRegion(7, NoteRegionKind.LINE_SIDE, rect(12f, 315f, 130.5f, 369f), 4, 191),
        NoteBlankRegion(8, NoteRegionKind.LINE_SIDE, rect(646.5f, 318f, 905f, 369f), 4, 191),
        NoteBlankRegion(9, NoteRegionKind.LINE_SIDE, rect(12f, 357f, 132.5f, 411f), 5, 192),
        NoteBlankRegion(10, NoteRegionKind.LINE_SIDE, rect(198.5f, 357f, 905f, 411f), 5, 192),
        NoteBlankRegion(11, NoteRegionKind.LINE_SIDE, rect(12f, 396f, 132.5f, 453f), 6, 193),
        NoteBlankRegion(12, NoteRegionKind.LINE_SIDE, rect(409.5f, 396f, 905f, 444f), 6, 193),
        NoteBlankRegion(13, NoteRegionKind.LINE_SIDE, rect(12f, 438f, 143.5f, 494f), 7, 194),
        NoteBlankRegion(14, NoteRegionKind.LINE_SIDE, rect(705f, 525f, 905f, 579f), 9, 194),
        NoteBlankRegion(15, NoteRegionKind.LINE_SIDE, rect(12f, 567f, 145.5f, 621f), 10, 195),
        NoteBlankRegion(16, NoteRegionKind.LINE_SIDE, rect(395.5f, 567f, 905f, 621f), 10, 195),
        NoteBlankRegion(17, NoteRegionKind.LINE_SIDE, rect(12f, 606f, 130.5f, 663f), 11, 196),
        NoteBlankRegion(18, NoteRegionKind.LINE_SIDE, rect(534.5f, 606f, 905f, 663f), 11, 196),
        NoteBlankRegion(19, NoteRegionKind.LINE_SIDE, rect(12f, 651f, 145.5f, 705f), 12, 197),
        NoteBlankRegion(20, NoteRegionKind.LINE_SIDE, rect(311.5f, 651f, 905f, 705f), 12, 197),
        NoteBlankRegion(21, NoteRegionKind.LINE_SIDE, rect(12f, 690f, 130.5f, 746f), 13, 198),
        NoteBlankRegion(22, NoteRegionKind.LINE_SIDE, rect(419.5f, 690f, 905f, 746f), 13, 198),
        NoteBlankRegion(23, NoteRegionKind.LINE_SIDE, rect(12f, 735f, 145.5f, 789f), 14, 199),
        NoteBlankRegion(24, NoteRegionKind.LINE_SIDE, rect(731.5f, 735f, 905f, 789f), 14, 199),
        NoteBlankRegion(25, NoteRegionKind.LINE_SIDE, rect(12f, 777f, 130.5f, 830f), 15, 200),
        NoteBlankRegion(26, NoteRegionKind.LINE_SIDE, rect(475.5f, 777f, 905f, 830f), 15, 200),
        NoteBlankRegion(27, NoteRegionKind.LINE_SIDE, rect(12f, 819f, 145.5f, 872f), 16, 201),
        NoteBlankRegion(28, NoteRegionKind.LINE_SIDE, rect(424f, 903f, 905f, 956f), 18, 201),
        NoteBlankRegion(29, NoteRegionKind.LINE_SIDE, rect(12f, 942f, 145.5f, 998f), 19, 202),
        NoteBlankRegion(30, NoteRegionKind.LINE_SIDE, rect(144f, 1113f, 905f, 1166f), 23, 202),
        NoteBlankRegion(31, NoteRegionKind.LINE_SIDE, rect(12f, 1152f, 145.5f, 1208f), 24, 203),
        NoteBlankRegion(32, NoteRegionKind.LINE_SIDE, rect(172f, 1239f, 905f, 1293f), 26, 203),
        NoteBlankRegion(33, NoteRegionKind.LINE_SIDE, rect(12f, 1278f, 145.5f, 1320f), 27, 204),
        NoteBlankRegion(34, NoteRegionKind.PARAGRAPH_GAP, rect(12f, 1320f, 905f, 1357f), 27, 204),
        NoteBlankRegion(35, NoteRegionKind.PAGE_MARGIN, rect(75f, 1357f, 842f, 1435f), 27, 204),
    )

    /** 一条候选的日志原样记录。 */
    private data class Spec(
        val regionId: Int,
        val side: NoteSide,
        val cls: NoteSlotClass,
        val charDist: Int,
        val lineDist: Int,
        val rect: Rect,
        val corridor: Rect,
        val lines: Int,
        val expanded: Boolean = false,
    )

    val notes: List<NoteInk> = listOf(
        NoteInk(8L, "测试", 0xFF000000.toInt(), listOf(rect(130.5f, 192f, 298.5f, 234f))),
        NoteInk(9L, "这是排比句吧？", 0xFF000000.toInt(), listOf(rect(427.7f, 234f, 842f, 276f))),
        NoteInk(10L, "批注位置", 0xFF000000.toInt(), listOf(rect(687f, 276f, 771f, 318f))),
        NoteInk(
            11L,
            "这是新增的一个批注，希望能在平板上看到。另外，小……",
            0xFF000000.toInt(),
            listOf(rect(586.2f, 444f, 642.6f, 486f)),
        ),
    )

    private fun chain(id: Long, specs: List<Spec>): List<NoteSlotCandidate> = specs.map { s ->
        NoteSlotCandidate(
            annotationId = id,
            regionId = s.regionId,
            regionKind = regions[s.regionId].kind,
            rect = s.rect,
            side = s.side,
            slotClass = s.cls,
            charDistance = s.charDist,
            lineDistance = s.lineDist,
            lines = s.lines,
            corridor = NoteCorridor(
                left = s.corridor.left - s.rect.left,
                top = s.corridor.top - s.rect.top,
                right = s.corridor.right - s.rect.left,
                bottom = s.corridor.bottom - s.rect.top,
            ),
            expanded = s.expanded,
        )
    }

    val chains: Map<Long, List<NoteSlotCandidate>> = mapOf(
        8L to chain(8L, listOf(
            Spec(3, NoteSide.LEFT, NoteSlotClass.SIDE, 0, 0, rect(49.1f, 201.2f, 114.9f, 234.4f), rect(114.9f, 201.2f, 130.5f, 234.4f), 1),
            Spec(4, NoteSide.RIGHT, NoteSlotClass.SIDE, 3, 0, rect(336.1f, 201.2f, 401.9f, 234.4f), rect(320.5f, 201.2f, 336.1f, 234.4f), 1),
            Spec(1, NoteSide.ABOVE_LEFT, NoteSlotClass.ADJACENT, 0, 0, rect(49.1f, 159.2f, 114.9f, 192.4f), rect(114.9f, 159.2f, 130.5f, 192.4f), 1),
            Spec(5, NoteSide.BELOW_LEFT, NoteSlotClass.ADJACENT, 0, 0, rect(49.1f, 243.2f, 114.9f, 276.4f), rect(114.9f, 243.2f, 130.5f, 276.4f), 1),
            Spec(0, NoteSide.ABOVE, NoteSlotClass.SKIP_LINE, 0, 1, rect(130.5f, 116.9f, 196.3f, 150f), rect(130.5f, 150f, 196.3f, 174f), 1),
            Spec(2, NoteSide.ABOVE_RIGHT, NoteSlotClass.ADJACENT, 0, 0, rect(382.1f, 159.2f, 447.9f, 192.4f), rect(366.5f, 159.2f, 382.1f, 192.4f), 1),
            Spec(7, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 2, rect(12f, 327.2f, 77.8f, 360.4f), rect(12f, 303.2f, 77.8f, 327.2f), 1),
            Spec(10, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 3, rect(198.5f, 369.2f, 264.3f, 402.4f), rect(198.5f, 345.2f, 264.3f, 369.2f), 1),
            Spec(9, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 3, rect(12f, 369.2f, 77.8f, 402.4f), rect(12f, 345.2f, 77.8f, 369.2f), 1),
            Spec(11, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 4, rect(12f, 411.2f, 77.8f, 444.4f), rect(12f, 387.2f, 77.8f, 411.2f), 1),
            Spec(12, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 4, rect(409.5f, 410.9f, 475.3f, 444f), rect(409.5f, 386.9f, 475.3f, 410.9f), 1),
            Spec(13, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 5, rect(12f, 453.2f, 77.8f, 486.4f), rect(12f, 429.2f, 77.8f, 453.2f), 1),
        )),
        9L to chain(9L, listOf(
            Spec(4, NoteSide.ABOVE_RIGHT, NoteSlotClass.ADJACENT, 0, 0, rect(443.3f, 201.2f, 622.7f, 234.4f), rect(427.7f, 201.2f, 443.3f, 234.4f), 1),
            Spec(4, NoteSide.ABOVE_RIGHT, NoteSlotClass.ADJACENT, 0, 0, rect(647f, 201.2f, 826.4f, 234.4f), rect(631.4f, 201.2f, 647f, 234.4f), 1),
            Spec(2, NoteSide.ABOVE, NoteSlotClass.SKIP_LINE, 0, 1, rect(427.7f, 159.2f, 607.1f, 192.4f), rect(427.7f, 192.4f, 607.1f, 216.4f), 1),
            Spec(8, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 1, rect(646.5f, 327.2f, 825.9f, 360.4f), rect(646.5f, 303.2f, 825.9f, 327.2f), 1),
            Spec(0, NoteSide.ABOVE, NoteSlotClass.SKIP_LINE, 0, 2, rect(427.7f, 116.9f, 607.1f, 150f), rect(427.7f, 150f, 607.1f, 174f), 1),
            Spec(6, NoteSide.BELOW_RIGHT, NoteSlotClass.ADJACENT, 0, 0, rect(818.6f, 270f, 905f, 369.4f), rect(803f, 270f, 818.6f, 369.4f), 3),
            Spec(10, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 2, rect(427.7f, 369.2f, 607.1f, 402.4f), rect(427.7f, 345.2f, 607.1f, 369.2f), 1),
            Spec(12, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 3, rect(427.7f, 410.9f, 607.1f, 444f), rect(427.7f, 386.9f, 607.1f, 410.9f), 1),
            Spec(7, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 1, rect(12f, 327.2f, 130.5f, 393.5f), rect(12f, 303.2f, 130.5f, 327.2f), 2),
            Spec(9, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 2, rect(12f, 369.2f, 132.5f, 435.5f), rect(12f, 345.2f, 132.5f, 369.2f), 2),
            Spec(14, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 6, rect(705f, 537.2f, 884.4f, 570.4f), rect(705f, 513.2f, 842f, 537.2f), 1),
            Spec(11, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 3, rect(12f, 396f, 132.5f, 462.2f), rect(12f, 372f, 132.5f, 396f), 2),
        )),
        10L to chain(10L, listOf(
            Spec(6, NoteSide.RIGHT, NoteSlotClass.SIDE, 4, 0, rect(818.6f, 270f, 905f, 336.2f), rect(803f, 270f, 818.6f, 336.2f), 2),
            Spec(8, NoteSide.BELOW_RIGHT, NoteSlotClass.ADJACENT, 0, 0, rect(702.6f, 327.2f, 816.4f, 360.4f), rect(687f, 327.2f, 702.6f, 360.4f), 1),
            Spec(4, NoteSide.ABOVE, NoteSlotClass.SKIP_LINE, 0, 1, rect(687f, 201.2f, 800.8f, 234.4f), rect(687f, 234.4f, 771f, 258.4f), 1),
            Spec(10, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 1, rect(687f, 369.2f, 800.8f, 402.4f), rect(687f, 345.2f, 771f, 369.2f), 1),
            Spec(2, NoteSide.ABOVE, NoteSlotClass.SKIP_LINE, 0, 2, rect(687f, 159.2f, 800.8f, 192.4f), rect(687f, 192.4f, 771f, 216.4f), 1),
            Spec(12, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 2, rect(687f, 410.9f, 800.8f, 444f), rect(687f, 386.9f, 771f, 410.9f), 1),
            Spec(0, NoteSide.ABOVE, NoteSlotClass.SKIP_LINE, 0, 3, rect(687f, 116.9f, 800.8f, 150f), rect(687f, 150f, 771f, 174f), 1),
            Spec(14, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 5, rect(705f, 537.2f, 818.8f, 570.4f), rect(705f, 513.2f, 771f, 537.2f), 1),
            Spec(16, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 6, rect(687f, 579.2f, 800.8f, 612.4f), rect(687f, 555.2f, 771f, 579.2f), 1),
            Spec(18, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 7, rect(687f, 621.2f, 800.8f, 654.4f), rect(687f, 597.2f, 771f, 621.2f), 1),
            Spec(20, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 8, rect(687f, 663.2f, 800.8f, 696.4f), rect(687f, 639.2f, 771f, 663.2f), 1),
            Spec(22, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 9, rect(687f, 705.2f, 800.8f, 738.4f), rect(687f, 681.2f, 771f, 705.2f), 1),
        )),
        11L to chain(11L, listOf(
            Spec(16, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 2, rect(534.5f, 567f, 905f, 666.4f), rect(586.2f, 543f, 642.6f, 567f), 3, expanded = true),
            Spec(18, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 3, rect(534.5f, 606f, 905f, 705.4f), rect(586.2f, 582f, 642.6f, 606f), 3, expanded = true),
            Spec(4, NoteSide.ABOVE, NoteSlotClass.SKIP_LINE, 0, 5, rect(320.5f, 186f, 905f, 252.2f), rect(586.2f, 252.2f, 642.6f, 276.2f), 2),
            Spec(20, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 4, rect(419.5f, 651f, 905f, 750.4f), rect(586.2f, 627f, 642.6f, 651f), 3, expanded = true),
            Spec(14, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 1, rect(705f, 537.2f, 905f, 736f), rect(586.2f, 513.2f, 905f, 537.2f), 6, expanded = true),
            Spec(0, NoteSide.ABOVE, NoteSlotClass.SKIP_LINE, 0, 7, rect(75f, 83.8f, 842f, 150f), rect(586.2f, 150f, 642.6f, 174f), 2),
            Spec(35, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 20, rect(75f, 1357f, 842f, 1423.2f), rect(586.2f, 1333f, 642.6f, 1357f), 2, expanded = true),
            Spec(34, NoteSide.BELOW, NoteSlotClass.SKIP_LINE, 0, 20, rect(75f, 1320f, 842f, 1386.2f), rect(586.2f, 1296f, 642.6f, 1320f), 2, expanded = true),
        )),
    )

    fun metrics() = NoteMetrics(NoteStyle(fontPx = 24f), framed = false)

    fun place(): Map<Long, NoteSlotCandidate> =
        assignNoteSlots(notes, chains, regions, metrics())
}
