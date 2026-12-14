package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import orilumn.reader.engine.skia.NoteTextLayout
import orilumn.reader.engine.skia.NoteTextSpec

/**
 * 真机回归（2026-12-11，平板 1840×2800）：**字号变大，长批注反而少折一行**。
 *
 * 同一页「相邻批注左右留引线空间。」（313）与「弹性形变」（318）上下相邻：
 * - 16（em=40）时 313 被挤到右侧折两行，318 落进 313 脚下一行候选所在的空白；
 * - 16.5（em=41.5）时 313 单行，318 在本行右侧。
 *
 * 根因不是测量误差：318 被更长的 317 从自己的空白挤出来后，临时落进 313 的空白；
 * 两条一行框只上下错开十几像素，`mostlyOverlapping` 判不成争抢，穷举两种顺序又都排不下，
 * [shareBlankNotes] 的 `solveBlank` 就直接返回了。现在整组排不下时会把「只把这块空白
 * 当退路」的批注请回它自己的最近空白，313 因此保住一行。
 *
 * 页面几何逐行取自真机日志的 GEO-LINE / GEO-NOTE（行框 + 字墨迹上下缘 + 首末字墨迹）。
 * 日志里的选区右缘是整行墨迹并集，末字真正落墨的右缘比它内收约 12px；这里按这个内收
 * 重建逐字墨迹，才能复现日志里 318 右侧候选的名次（不内收时它会错误地一直赢过上方退路）。
 */
class NoteFontSizeMonotonicTest {

    private fun rect(left: Float, top: Float, right: Float, bottom: Float) = Rect(left, top, right, bottom)

    /** 末字落墨右缘相对日志选区右缘的内收（px，见类注释）。 */
    private val arrowInset = 12f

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
    }

    private data class RawLine(
        val idx: Int,
        val l: Float,
        val t: Float,
        val r: Float,
        val b: Float,
        val it: Float,
        val ib: Float,
        val il: Float,
        val ir: Float,
    )

    private val rawLines = listOf(
        RawLine(0, 217.5f, 250f, 1715f, 319f, 263.49768f, 314.49768f, 221.502f, 1712.9999f),
        RawLine(1, 125f, 319f, 355f, 388f, 333.49768f, 378.49768f, 129f, 354f),
        RawLine(2, 217.5f, 388f, 1715f, 457f, 401.49768f, 452.49768f, 220.502f, 1713.9999f),
        RawLine(3, 125f, 457f, 1715f, 526f, 471.49768f, 521.4977f, 128f, 1714.9998f),
        RawLine(4, 125f, 526f, 1137f, 595f, 539.4977f, 590.4977f, 128f, 1110f),
        RawLine(5, 217.5f, 595f, 447.5f, 664f, 609.4977f, 654.4977f, 217.502f, 420.502f),
        RawLine(6, 217.5f, 664f, 769.5f, 733f, 677.4977f, 723.4977f, 217.502f, 738.502f),
        RawLine(7, 217.5f, 733f, 861.5f, 802f, 746.4977f, 792.4977f, 218.502f, 857.502f),
        RawLine(8, 217.5f, 802f, 401.5f, 871f, 816.4977f, 861.4977f, 217.502f, 374.502f),
        RawLine(9, 217.5f, 871f, 585.5f, 940f, 885.4977f, 930.4977f, 219.502f, 558.502f),
        RawLine(10, 217.5f, 940f, 1715f, 1009f, 953.4977f, 1004.4977f, 218.502f, 1714.9999f),
        RawLine(11, 125f, 1009f, 355f, 1078f, 1023.4977f, 1068.4977f, 126f, 328f),
        RawLine(12, 217.5f, 1078f, 1715f, 1147f, 1091.4977f, 1142.4977f, 217.502f, 1714.9999f),
        RawLine(13, 125f, 1147f, 217f, 1216f, 1161.4977f, 1205.4977f, 126f, 186f),
        RawLine(14, 217.5f, 1216f, 1183.5f, 1285f, 1229.4977f, 1280.4977f, 217.502f, 1160.502f),
        RawLine(15, 217.5f, 1285f, 585.5f, 1354f, 1299.4977f, 1344.4977f, 217.502f, 558.502f),
        RawLine(16, 217.5f, 1354f, 1715f, 1423f, 1367.4977f, 1418.4977f, 218.502f, 1714.9999f),
        RawLine(17, 125f, 1423f, 1715f, 1492f, 1436.4977f, 1487.4977f, 128f, 1714.9998f),
        RawLine(18, 125f, 1492f, 1091f, 1561f, 1505.4977f, 1551.4977f, 130f, 1064f),
        RawLine(19, 217.5f, 1561f, 1367.5f, 1630f, 1574.4977f, 1620.4977f, 240.502f, 1345.502f),
        RawLine(20, 217.5f, 1630f, 631.5f, 1699f, 1644.4977f, 1689.4977f, 217.502f, 604.502f),
        RawLine(21, 217.5f, 1699f, 493.5f, 1768f, 1713.4977f, 1758.4977f, 218.502f, 462.502f),
        RawLine(22, 217.5f, 1768f, 1715f, 1837f, 1782.4977f, 1832.4977f, 218.502f, 1714.9999f),
        RawLine(23, 125f, 1837f, 861f, 1906f, 1851.4977f, 1901.4977f, 126f, 834f),
        RawLine(24, 217.5f, 1906f, 1091.5f, 1975f, 1919.4977f, 1970.4977f, 218.502f, 1064.502f),
        RawLine(25, 217.5f, 1975f, 355.5f, 2044f, 1990.4977f, 2034.4977f, 221.502f, 328.502f),
        RawLine(26, 217.5f, 2044f, 677.5f, 2113f, 2058.4976f, 2103.4976f, 220.502f, 676.502f),
        RawLine(27, 217.5f, 2113f, 1715f, 2182f, 2126.4976f, 2177.4976f, 240.502f, 1713.9999f),
        RawLine(28, 125f, 2182f, 1715f, 2251f, 2195.4976f, 2246.4976f, 126f, 1714.9998f),
        RawLine(29, 125f, 2251f, 539f, 2320f, 2265.4978f, 2310.4978f, 125f, 517f),
        RawLine(30, 217.5f, 2320f, 677.5f, 2389f, 2334.4978f, 2379.4978f, 242.502f, 652.502f),
        RawLine(31, 217.5f, 2389f, 907.5f, 2458f, 2403.4978f, 2453.4978f, 217.502f, 880.502f),
        RawLine(32, 217.5f, 2458f, 539.5f, 2527f, 2472.4978f, 2517.4978f, 242.502f, 514.502f),
        RawLine(33, 217.5f, 2527f, 723.5f, 2596f, 2541.4978f, 2591.4978f, 217.502f, 692.502f),
        RawLine(34, 217.5f, 2596f, 1229.5f, 2665f, 2609.4978f, 2660.4978f, 242.502f, 1204.502f),
    )

    private data class RawNote(val id: Long, val text: String, val l: Float, val t: Float, val r: Float, val b: Float)

    private val rawNotes = listOf(
        RawNote(313L, "相邻批注左右留引线空间。", 873.6f, 1423f, 1340.7f, 1492f),
        RawNote(317L, "还是要改成距离优先，页面/段落上方优先，短行右侧优先，折行少优先。空间不足直接折叠成图标。", 677f, 1492f, 769f, 1561f),
        RawNote(318L, "弹性形变", 1137.5f, 1561f, 1321.5f, 1630f),
    )

    /** 把一条选区按行切成逐字墨迹（日志只给了首末字墨迹，中间按等宽铺开）。 */
    private fun glyphsOn(line: RawLine, left: Float, right: Float): List<Rect> {
        val start = maxOf(left, line.il)
        val end = minOf(right - arrowInset, line.ir)
        if (end <= start) return emptyList()
        val count = kotlin.math.ceil((end - start) / 20f).toInt().coerceAtLeast(1)
        val step = (end - start) / count
        return List(count) { i -> rect(start + i * step, line.it, start + (i + 1) * step, line.ib) }
    }

    private fun place(em: Float): Map<Long, NoteBubble> {
        val body = em / NOTE_BUBBLE_FONT_RATIO
        val rows = rawLines.sortedBy { it.idx }
        val lineInk = rows.flatMap { glyphsOn(it, it.il, it.ir) }
        val lines = rows.map {
            NoteTextLine(
                rect = rect(it.l, it.t, it.r, it.b),
                blockId = 0,
                index = it.idx,
                inkTop = it.it,
                inkBottom = it.ib,
                inkLeft = it.il,
                inkRight = it.ir,
            )
        }
        // 障碍取「行框按字墨迹收紧后的矩形」（真机传进来的就是这一份）：
        // 横向也收紧到首末字，空白才与日志逐像素一致。
        val textInk = rows.map { rect(it.il, it.it, it.ir, it.ib) }
        val notes = rawNotes.map { n ->
            NoteInk(
                n.id,
                n.text,
                0xFF3366CC.toInt(),
                listOf(rect(n.l, n.t, n.r, n.b)),
                arrowRects = rows
                    .filter { it.t >= n.t - 0.5f && it.b <= n.b + 0.5f }
                    .flatMap { glyphsOn(it, n.l, n.r) },
            )
        }
        return noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = lineInk),
            contentLeft = 125f,
            contentRight = 1715f,
            contentBottom = 2675f,
            pageRight = 1840f,
            fontPx = body,
            pageBottom = 2800f,
            noteTextSizer = RealSizer(NoteTextSpec(families = emptyList())),
            noteFramed = false,
        ).associateBy { it.annotationId }
    }

    private fun NoteBubble.box(): Rect = rect(leftPx, topPx, leftPx + widthPx, topPx + heightPx)

    @Test
    fun `long note stays on one line at every tested font size`() {
        for (em in listOf(40f, 40.75f, 41.5f)) {
            val placed = place(em)
            val long = placed.getValue(313L)
            val short = placed.getValue(318L)
            assertFalse("em=$em 313 不该塌成图标", long.compact)
            assertEquals("em=$em 313 应该一行：${long.box()}", 1, long.maxLines)
            assertEquals("em=$em 318 应该一行：${short.box()}", 1, short.maxLines)
            val a = long.box()
            val b = short.box()
            val overlapW = minOf(a.right, b.right) - maxOf(a.left, b.left)
            val overlapH = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            assertTrue("em=$em 两条批注不能重叠：$a / $b", overlapW <= 0f || overlapH <= 0f)
        }
    }

    @Test
    fun `16 keeps the long note in its own blank and the short one on the right`() {
        val placed = place(40f)
        val long = placed.getValue(313L)
        val short = placed.getValue(318L)
        assertTrue("313 应回到自己脚下一行而不是被挤到右侧：${long.box()}", long.leftPx in 1000f..1200f)
        assertTrue("318 应退到本行右侧：${short.box()}", short.leftPx > 1300f)
    }

    @Test
    fun `line count never grows when the note font grows`() {
        val sizes = listOf(40f, 40.75f, 41.5f)
        val counts = sizes.map { place(it).getValue(313L).maxLines }
        assertEquals("字号变大不该反而多折一行：$counts", counts.sorted(), counts)
    }
}
