package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import orilumn.reader.engine.skia.NoteTextLayout
import orilumn.reader.engine.skia.NoteTextSpec

/**
 * 初始候选链就带折行候选（2026-12-29 用户定口：不再失败后重生成）。
 *
 * 复现桌面上 ch=373 的 id=198 / id=199（2026-12-29 00:58 日志）：
 * 两条都锚在 line 17，上方隔一行区 21（338.5–990 × 777–830）只有 53 高，单行能放下
 * id=198（长句先落位）却没给 id=199 留下单行宽度；初始链必须已经含「区 21 向上串区 19、
 * 收窄后折两行」的扩展候选，竞争时与同区已落位的 id=198 一起由 pushRight 排到右侧，
 * 仍落隔一行，而不是落到更远的隔行区（日志里是隔 3 行的区 17）。
 */
class NoteWrapCandidatesTest {

    private class RealSizer(private val spec: NoteTextSpec) : NoteTextSizer {
        override fun naturalWidth(text: String, fontPx: Float): Float =
            NoteTextLayout.naturalWidth(spec, text, fontPx)

        override fun fit(text: String, fontPx: Float, widthPx: Float, maxLines: Int): NoteTextFit {
            val total = text.count { it != '\n' }
            if (total == 0) return NoteTextFit(0, 0, 0)
            val broken = NoteTextLayout.breakText(
                spec, text, fontPx, 1.38f, widthPx.toInt(), maxLines,
            )
            return NoteTextFit(broken.naturalLineCount, broken.shownChars, total)
        }

        override fun fontBoxPx(fontPx: Float): Float? = NoteTextLayout.fontBoxPx(spec, fontPx)
        override fun fontAscentPx(fontPx: Float): Float? = NoteTextLayout.fontAscentPx(spec, fontPx)
    }

    private fun rect(l: Float, t: Float, r: Float, b: Float) = Rect(l, t, r, b)

    private fun line(
        index: Int,
        l: Float, t: Float, r: Float, b: Float,
        baseline: Float,
        inkL: Float, inkR: Float,
        block: Int,
    ) = NoteTextLine(
        rect = rect(l, t, r, b),
        blockId = block,
        index = index,
        baseline = baseline,
        inkLeft = inkL,
        inkRight = inkR,
    )

    private fun region(
        id: Int,
        lineIndex: Int,
        l: Float, t: Float, r: Float, b: Float,
        block: Int,
    ) = NoteBlankRegion(
        id = id,
        kind = NoteRegionKind.LINE_SIDE,
        rect = rect(l, t, r, b),
        lineIndex = lineIndex,
        blockId = block,
        openLeft = false,
        openRight = true,
    )

    @Test
    fun `初始候选链含隔一行收窄折行候选并让 id199 与 id198 并排`() {
        // 行 13–20 几何取自 2026-12-29 00:58 日志；索引前的行用占位（没有对应区）。
        val lines = MutableList(21) { i ->
            NoteTextLine(rect = rect(0f, -10000f - i * 10f, 10f, -9990f - i * 10f), index = i)
        }
        lines[13] = line(13, 75f, 696f, 243f, 738f, 729f, 75f, 224f, 182)
        lines[14] = line(14, 130.5f, 738f, 718.5f, 780f, 771f, 130.5f, 704.5f, 183)
        lines[15] = line(15, 130.5f, 780f, 354.5f, 822f, 813f, 130.5f, 338.5f, 184)
        lines[16] = line(16, 130.5f, 822f, 927f, 864f, 855f, 130.5f, 909f, 185)
        lines[17] = line(17, 75f, 864f, 927f, 906f, 897f, 75f, 911f, 185)
        lines[18] = line(18, 75f, 906f, 887f, 948f, 939f, 77f, 871f, 185)
        lines[19] = line(19, 130.5f, 948f, 830.5f, 990f, 981f, 143.5f, 816.5f, 186)
        lines[20] = line(20, 130.5f, 990f, 382.5f, 1032f, 1023f, 130.5f, 366.5f, 187)

        // 真实输入里区表按 id 顺序下标对齐；手工构造时也保持 regions[id] == region(id)。
        val realRegions = listOf(
            region(17, 13, 224f, 696f, 990f, 746f, 182),
            region(19, 14, 704.5f, 732f, 990f, 789f, 183),
            region(21, 15, 338.5f, 777f, 990f, 830f, 184),
            region(27, 20, 366.5f, 984f, 990f, 1041f, 187),
            region(29, 21, 298.5f, 1032f, 990f, 1074f, 188),
        )
        val regions = MutableList(32) { i ->
            NoteBlankRegion(
                id = i,
                kind = NoteRegionKind.LINE_SIDE,
                rect = rect(-10000f, -10000f, -9990f, -9990f),
                lineIndex = -1,
                blockId = -1,
                openLeft = false,
                openRight = false,
            )
        }
        for (r in realRegions) regions[r.id] = r

        val body = 33.33f
        val sizer = RealSizer(NoteTextSpec(families = emptyList()))
        val metrics = NoteMetrics(
            NoteStyle.forBody(body),
            framed = false,
            fontBoxPx = sizer.fontBoxPx(NoteStyle.forBody(body).fontPx),
            ascentPx = sizer.fontAscentPx(NoteStyle.forBody(body).fontPx),
            bodyPx = body,
        )
        val n198 = NoteInk(
            198L, "x轴要加权重，否则太容易隔行了。", 0,
            listOf(rect(330.7f, 864f, 387.1f, 906f)),
        )
        val n199 = NoteInk(
            199L, "相邻批注左右留引线空间。", 0,
            listOf(rect(643.3f, 864f, 927f, 906f)),
        )
        val notes = listOf(n198, n199)
        val bounds = rect(12f, 12f, 990f, 1428f)
        val initial = notes.associate { n ->
            n.annotationId to noteSlotCandidates(
                n, lines, regions, metrics, sizer,
                contentLeft = 75f, contentRight = 990f, bounds = bounds,
            )
        }
        // 初始候选链就含区 21 隔一行的单行与收窄折行候选。
        val initial199 = initial.getValue(199L)
        assertTrue(
            "初始链应含区 21 隔一行单行候选：$initial199",
            initial199.any { it.regionId == 21 && it.lineDistance == 1 && it.lines == 1 && !it.expanded },
        )
        assertTrue(
            "初始链应含区 21 隔一行收窄折行候选：$initial199",
            initial199.any { it.regionId == 21 && it.lineDistance == 1 && it.lines == 2 && it.expanded },
        )

        val placed = assignNoteSlots(notes, initial, regions, metrics)
        val p198 = placed.getValue(198L)
        val p199 = placed.getValue(199L)

        assertEquals("id198 仍在区 21 隔一行首格", 21, p198.regionId)
        assertEquals("id198 隔行数应为 1", 1, p198.lineDistance)
        assertEquals("id198 保持单行", 1, p198.lines)
        assertTrue("id198 仍为单区候选：$p198", !p198.expanded)
        assertEquals("id199 应落在隔一行的区 21（扩框收窄折行）", 21, p199.regionId)
        assertEquals("id199 隔行数应为 1", 1, p199.lineDistance)
        assertEquals("id199 应折 2 行", 2, p199.lines)
        assertTrue("id199 框不应压住 id198：${p199.rect} vs ${p198.rect}", p199.rect.left >= p198.rect.right - NOTE_GEOM_EPS)
    }
}
