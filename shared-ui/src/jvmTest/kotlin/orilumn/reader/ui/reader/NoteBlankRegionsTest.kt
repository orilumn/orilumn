package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 空白区模型（`docs/批注空白区与定位-重构方案.md` §2）的单元测试。
 *
 * 只测 [noteBlankRegions] 的纯几何口径：行带（含行距）、行侧区、段间距区、3 字阈值、
 * 墨迹与实体障碍对区的切分、序号稳定。排版层真实的空行 / 表格几何还没接进来（方案 §2.8），
 * 这里不覆盖。
 */
class NoteBlankRegionsTest {

    private val bodyEm = 16f

    /** 一行旁注的高度（旁注字号 0.72 × 行高 1.38 ≈ 0.99 个正文字号）。 */
    private val noteLineH = 15.9f

    private fun rect(left: Float, top: Float, right: Float, bottom: Float) =
        Rect(left, top, right, bottom)

    private fun line(top: Float, bottom: Float, blockId: Int = 0, index: Int = 0, blank: Boolean = false) =
        NoteTextLine(rect = rect(0f, top, 600f, bottom), blockId = blockId, index = index, blank = blank)

    private fun regions(
        lines: List<NoteTextLine>,
        textInk: List<Rect>,
        solids: List<Rect> = emptyList(),
        bounds: Rect = rect(0f, 0f, 600f, 800f),
        contentTop: Float = 0f,
        contentBottom: Float = lines.last().rect.bottom,
    ) = noteBlankRegions(
        lines = lines,
        textInk = textInk,
        solids = solids,
        bounds = bounds,
        contentTop = contentTop,
        contentBottom = contentBottom,
        bodyEm = bodyEm,
        minHeight = noteLineH,
    )

    @Test
    fun `行带含行距，旁注可以伸进上下行距`() {
        // 两行同行：0..40 与 60..100，中间 20px 行距。行带在行距处重叠（方案 §2.1）。
        val list = regions(
            lines = listOf(line(0f, 40f, index = 0), line(60f, 100f, index = 1)),
            textInk = listOf(rect(0f, 0f, 200f, 40f), rect(0f, 60f, 200f, 100f)),
        )
        assertEquals(2, list.size)
        assertEquals(rect(200f, 0f, 600f, 60f), list[0].rect)
        assertEquals(rect(200f, 40f, 600f, 100f), list[1].rect)
    }

    @Test
    fun `行侧区按每条行盒各切一个`() {
        val list = regions(
            lines = listOf(line(0f, 40f, index = 0), line(40f, 80f, index = 1)),
            textInk = listOf(rect(0f, 0f, 200f, 40f), rect(0f, 40f, 200f, 80f)),
        )
        assertEquals(2, list.size)
        assertTrue(list.all { it.kind == NoteRegionKind.LINE_SIDE })
        assertEquals(rect(200f, 0f, 600f, 40f), list[0].rect)
        assertEquals(rect(200f, 40f, 600f, 80f), list[1].rect)
        assertEquals(listOf(0, 1), list.map { it.id })
        assertEquals(listOf(0, 1), list.map { it.lineIndex })
    }

    @Test
    fun `窄于三个汉字的字缝不算区`() {
        // 剩 30px，三字阈值是 48px。
        val list = regions(
            lines = listOf(line(0f, 40f)),
            textInk = listOf(rect(0f, 0f, 570f, 40f)),
        )
        assertTrue(list.isEmpty())
    }

    @Test
    fun `刚够三个汉字宽的字缝算区`() {
        val list = regions(
            lines = listOf(line(0f, 40f)),
            textInk = listOf(rect(0f, 0f, 552f, 40f)),
        )
        assertEquals(1, list.size)
        assertEquals(rect(552f, 0f, 600f, 40f), list[0].rect)
    }

    @Test
    fun `相邻两块之间的空档单独成区`() {
        val list = regions(
            lines = listOf(line(0f, 40f, blockId = 0, index = 0), line(80f, 120f, blockId = 1, index = 1)),
            textInk = listOf(rect(0f, 0f, 600f, 40f), rect(0f, 80f, 600f, 120f)),
        )
        assertEquals(1, list.size)
        assertEquals(NoteRegionKind.PARAGRAPH_GAP, list[0].kind)
        assertEquals(rect(0f, 40f, 600f, 80f), list[0].rect)
        // 段间距区锚在上块末行。
        assertEquals(0, list[0].lineIndex)
        assertEquals(0, list[0].blockId)
    }

    @Test
    fun `同一块内不生成段间距区`() {
        val list = regions(
            lines = listOf(line(0f, 40f, blockId = 3, index = 0), line(80f, 120f, blockId = 3, index = 1)),
            textInk = listOf(rect(0f, 0f, 600f, 40f), rect(0f, 80f, 600f, 120f)),
        )
        assertTrue(list.isEmpty())
    }

    @Test
    fun `矮于一行旁注的段间距不算区`() {
        // 空档 30-40 只有 10px。
        val list = regions(
            lines = listOf(line(0f, 30f, blockId = 0, index = 0), line(40f, 80f, blockId = 1, index = 1)),
            textInk = listOf(rect(0f, 0f, 600f, 30f), rect(0f, 40f, 600f, 80f)),
        )
        assertTrue(list.isEmpty())
    }

    @Test
    fun `高亮带把整条行盒涂掉的横段不算区`() {
        val list = regions(
            lines = listOf(line(0f, 40f)),
            textInk = listOf(rect(0f, 0f, 200f, 40f)),
            solids = listOf(rect(200f, 0f, 350f, 40f)),
        )
        assertEquals(1, list.size)
        assertEquals(rect(350f, 0f, 600f, 40f), list[0].rect)
    }

    @Test
    fun `横跨行盒的图形把区切成上下两段，矮的那段丢掉`() {
        val list = regions(
            lines = listOf(line(0f, 40f)),
            textInk = listOf(rect(0f, 0f, 100f, 40f)),
            solids = listOf(rect(100f, 10f, 200f, 30f)),
        )
        // 上 10px、下 10px 都矮于一行旁注；只剩图形右侧 20px 高的一段。
        assertEquals(1, list.size)
        assertEquals(rect(200f, 10f, 600f, 30f), list[0].rect)
    }

    @Test
    fun `同一行带里切出的区互不重叠且序号自上而下自左而右`() {
        val figure = rect(400f, 0f, 450f, 80f)
        val list = regions(
            lines = listOf(line(0f, 40f, index = 0), line(40f, 80f, index = 1)),
            textInk = listOf(rect(0f, 0f, 300f, 40f), rect(0f, 40f, 300f, 80f)),
            solids = listOf(figure),
        )
        assertEquals(4, list.size)
        assertEquals(listOf(0, 1, 2, 3), list.map { it.id })
        for (i in list.indices) {
            for (j in i + 1 until list.size) {
                assertTrue("区 $i 与 $j 不能重叠：${list[i].rect} / ${list[j].rect}", !list[i].rect.overlaps(list[j].rect))
            }
        }
        assertEquals(rect(300f, 0f, 400f, 40f), list[0].rect)
        assertEquals(rect(450f, 0f, 600f, 40f), list[1].rect)
        assertEquals(rect(300f, 40f, 400f, 80f), list[2].rect)
        assertEquals(rect(450f, 40f, 600f, 80f), list[3].rect)
    }

    @Test
    fun `行盒之外的墨迹不占行侧区的空白`() {
        // 页眉里的字（y < 0）不属于任何正文行，不该在行侧区里挖洞。
        val list = regions(
            lines = listOf(line(0f, 40f)),
            textInk = listOf(rect(0f, -30f, 100f, -10f), rect(0f, 0f, 200f, 40f)),
        )
        assertEquals(1, list.size)
        assertEquals(rect(200f, 0f, 600f, 40f), list[0].rect)
    }

    @Test
    fun `没有空行行表时大空档按段间距出区`() {
        // 空行不在行表里（`pageTextLines` 未开口）时，两行之间的大空档按段间距出区。
        val list = regions(
            lines = listOf(line(0f, 40f, blockId = 0, index = 0), line(120f, 160f, blockId = 1, index = 1)),
            textInk = listOf(rect(0f, 0f, 600f, 40f), rect(0f, 120f, 600f, 160f)),
        )
        assertEquals(1, list.size)
        assertEquals(NoteRegionKind.PARAGRAPH_GAP, list[0].kind)
        assertTrue(list.none { it.kind == NoteRegionKind.EMPTY_LINE })
    }

    @Test
    fun `空行整行成一个区`() {
        val list = regions(
            lines = listOf(
                line(0f, 40f, blockId = 0, index = 0),
                line(40f, 80f, blockId = 1, index = 1, blank = true),
                line(80f, 120f, blockId = 2, index = 2),
            ),
            textInk = listOf(rect(0f, 0f, 600f, 40f), rect(0f, 80f, 300f, 120f)),
        )
        val empty = list.filter { it.kind == NoteRegionKind.EMPTY_LINE }
        assertEquals(1, empty.size)
        assertEquals(rect(0f, 40f, 600f, 80f), empty[0].rect)
        assertEquals(1, empty[0].lineIndex)
        // 空行两侧不再拆段间距区：只剩下一行文字自己的右侧区。
        assertEquals(2, list.size)
        assertEquals(rect(300f, 80f, 600f, 120f), list.first { it.kind == NoteRegionKind.LINE_SIDE }.rect)
    }

    @Test
    fun `区边与带边重合是开放边，墨迹缘不是`() {
        // bounds 0..600，墨迹 50..200 把行带切成两块：
        // 0..50 的左边与带边重合（页边距，开放）、右边被 50 处的墨迹切出（非开放）；
        // 200..600 反之。开放边没有墨迹，远侧不留 0.5em（2026-12-22 用户定口）。
        val list = regions(
            lines = listOf(line(0f, 40f)),
            textInk = listOf(rect(50f, 0f, 200f, 40f)),
        )
        assertEquals(2, list.size)
        val left = list.first { it.rect.right == 50f }
        assertTrue(left.openLeft)
        assertFalse(left.openRight)
        val right = list.first { it.rect.left == 200f }
        assertFalse(right.openLeft)
        assertTrue(right.openRight)
    }

    @Test
    fun `空行区也扣掉图形与高亮`() {
        val list = regions(
            lines = listOf(
                line(0f, 40f, blockId = 0, index = 0),
                line(40f, 80f, blockId = 1, index = 1, blank = true),
                line(80f, 120f, blockId = 2, index = 2),
            ),
            textInk = listOf(rect(0f, 0f, 600f, 40f), rect(0f, 80f, 600f, 120f)),
            solids = listOf(rect(200f, 40f, 300f, 80f)),
        )
        val empty = list.filter { it.kind == NoteRegionKind.EMPTY_LINE }
        assertEquals(2, empty.size)
        assertEquals(rect(0f, 40f, 200f, 80f), empty[0].rect)
        assertEquals(rect(300f, 40f, 600f, 80f), empty[1].rect)
    }
}
