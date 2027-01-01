package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真机 ch=373「真正」的回归（2026-12-22 用户报，桌面 15:10 那次日志的几何）。
 *
 * 选区「真正」在第 18 行，整句 40 字。旧行为：相邻档（第 17 行行尾那块，585px 宽）放不下
 * 整句 → 向上串区扩框；扩出来的框把选区整个罩在横向里面（326→911.5 罩住 466.5→512.7），
 * 两侧 1rem 引线通道都够不到原文——**这其实就是正上 / 正下**，可代码走了退化判据硬记成
 * 「右上」，相邻档于是凭空多出一个正上候选。落位后框底离原文只剩 0.9px，引线画不出来
 * （`Straight (501,729)→(501,730)`，1px）。
 *
 * 现在：那个候选不生成（规则第 13 条「相邻位置一律不用正上 / 正下」），批注落到隔一行
 * 那块更长空白（第 16 行行尾，759px 宽），整句一行放得下、不折行。整句在选区左缘
 * 放不下时按最大重叠只向左挪到刚好放进区右界（框右缘贴区右界 911.5），不再整块
 * 弹到区左界（2027-01-01 定口，取代 2026-12-22 的贴左界特例）。
 */
class NoteZhengzhenTest {

    private val metrics = NoteMetrics(NoteStyle(fontPx = 17.1f))

    private fun line(
        index: Int,
        left: Float,
        right: Float,
        top: Float,
        bottom: Float,
        baseline: Float,
        inkLeft: Float = left,
        inkRight: Float = right,
        charFirst: Int = 0,
        charLast: Int = 32,
    ) = NoteTextLine(
        rect = Rect(left, top, right, bottom),
        blockId = 190 + index,
        index = index,
        charFirst = charFirst,
        charLast = charLast,
        baseline = baseline,
        inkLeft = inkLeft,
        inkRight = inkRight,
    )

    @Test
    fun `相邻档扩出的正上形态不生成，落到隔一行更长空白`() {
        // 0..14：占位行（不顶满版心，串区链不设限）。
        val lines = ArrayList<NoteTextLine>()
        for (i in 0..14) {
            lines += line(
                i, 50f, 870f, 107.4f + i * 35f, 142.4f + i * 35f, 134.4f + i * 35f,
                inkLeft = 50f, inkRight = 100f,
            )
        }
        lines += line(15, 96f, 533f, 625f, 660f, 652.4f, inkLeft = 96f, inkRight = 520f)
        lines += line(16, 96f, 165f, 660f, 695f, 687.4f, inkLeft = 98f, inkRight = 152f)
        lines += line(17, 96f, 326f, 695f, 730f, 722.4f, inkLeft = 97f, inkRight = 326f)
        lines += line(
            18, 96f, 870f, 730f, 765f, 757.4f,
            inkLeft = 107f, inkRight = 870f, charFirst = 4780, charLast = 4812,
        )
        lines += line(19, 50f, 870f, 765f, 800f, 792.4f)
        lines += line(20, 50f, 200f, 800f, 835f, 827.4f, inkRight = 200f)
        lines += line(21, 108f, 314f, 835f, 870f, 862.4f)

        fun region(id: Int, lineIndex: Int, r: Rect) = NoteBlankRegion(
            id = id,
            kind = NoteRegionKind.LINE_SIDE,
            rect = r,
            lineIndex = lineIndex,
            blockId = 190 + lineIndex,
        )

        val regions = listOf(
            region(20, 15, Rect(8.5f, 622.4f, 96f, 667.4f)),
            region(21, 15, Rect(520f, 622.4f, 911.5f, 667.4f)),
            region(22, 16, Rect(8.5f, 657.4f, 98f, 702.4f)),
            region(23, 16, Rect(152f, 657.4f, 911.5f, 702.4f)),
            region(24, 17, Rect(8.5f, 690.4f, 97f, 737.4f)),
            region(25, 17, Rect(326f, 690.4f, 911.5f, 730f)),
            region(26, 18, Rect(8.5f, 725.4f, 107f, 772.4f)),
            region(27, 20, Rect(200f, 797.4f, 911.5f, 842.4f)),
            region(28, 21, Rect(8.5f, 830.4f, 108f, 877.4f)),
            region(29, 21, Rect(314f, 830.4f, 911.5f, 877.4f)),
        )

        val note = NoteInk(
            annotationId = 11L,
            text = "这是新增的一个批注，希望能在平板上看到。另外，小幅度的批注删掉了，也记录在这里。",
            argb = 0,
            rects = listOf(Rect(471.5f, 730f, 518f, 765f)),
            charStart = 4796,
            charEnd = 4798,
        )

        val chain = noteSlotCandidates(
            ink = note,
            lines = lines,
            regions = regions,
            metrics = metrics,
            sizer = EstimatedNoteTextSizer,
            contentLeft = 50f,
            contentRight = 870f,
        )
        assertFalse(
            "相邻档不该再生成正上形态的候选：$chain",
            chain.any { it.slotClass == NoteSlotClass.ADJACENT },
        )

        // assignNoteSlots 按区 id 索引 regions，这里区 id 是 20..29，补空位对齐下标。
        val padded = ArrayList<NoteBlankRegion>(30)
        for (i in 0 until 30) {
            padded += regions.getOrNull(i - 20) ?: region(-1, 0, Rect(0f, 0f, 0f, 0f))
        }
        val placed = assignNoteSlots(listOf(note), mapOf(11L to chain), padded, metrics)[11L]

        assertTrue("批注要落得下，不该退成小图标", placed != null)
        val choice = placed!!
        assertEquals("应落隔一行的正上", NoteSlotClass.SKIP_LINE, choice.slotClass)
        assertEquals(NoteSide.ABOVE, choice.side)
        assertEquals("应落第 16 行行尾那块更长空白", 23, choice.regionId)
        assertEquals("整句一行放得下，不该折行", 1, choice.lines)
        // 整句在选区左缘放不下 → 只向左挪到刚好放进区右界（911.5），仍罩住锚行选区。
        assertEquals("框右缘贴空白区右界", 911.5f, choice.rect.right, 0.01f)
        assertTrue("框仍罩住锚行选区：${choice.rect}", choice.rect.left <= 471.5f && choice.rect.right >= 518f)
        // 框底离原文留出引线空档（旧行为只剩 0.9px）。
        assertTrue(
            "框底要离原文留出引线空档：bottom=${choice.rect.bottom}",
            730f - choice.rect.bottom >= metrics.em,
        )
    }
}
