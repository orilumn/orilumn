package orilumn.reader.engine.laying

import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.Edges
import orilumn.reader.engine.css.TextAlign
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多行嵌入批注的段落计划（方案 §8.5）：只认含 `\n` 的合成段，
 * 段首缩进 / 纯批注行高 / 段间距离都从合成样式的已解析值换算。
 */
class NoteParagraphPlanTest {

    private fun noteStyle(indent: Float = 14f, marginTop: Float = 10f, fontPx: Float = 7f, ratio: Float = 1.4f) =
        ComputedStyle(
            fontSizePx = fontPx,
            lineHeightRatio = ratio,
            textIndentPx = indent,
            margin = Edges(top = marginTop, bottom = marginTop),
        )

    private fun seg(text: String, synthetic: Boolean = true, style: ComputedStyle? = null) =
        StyledSegment(null, text, genStyle = style, synthetic = synthetic)

    @Test
    fun `单行合成段与非合成段都不建计划`() {
        assertTrue(NoteParagraphPlan.fromSegments(listOf(seg("批注", style = noteStyle()))).isEmpty)
        assertTrue(NoteParagraphPlan.fromSegments(listOf(seg("正文\n续行", synthetic = false))).isEmpty)
    }

    @Test
    fun `内部硬换行段首缩进与段间距`() {
        // 正文 "AB" + 批注 "甲\n乙"：叶坐标批注段 = [2,5)，内部换行在 3，段首 "乙" 在 4。
        val plan = NoteParagraphPlan.fromSegments(
            listOf(seg("AB"), seg("甲\n乙", style = noteStyle())),
        )
        assertEquals(mapOf(4 to 14f), plan.indents())
        assertEquals(10, plan.gapBefore(4))
        assertEquals(0, plan.gapBefore(2))
        // 纯批注行 "乙"（4..4）按批注行高 7*1.4=10；含正文的行不降。
        assertEquals(10, plan.pureHeightFor(4..4))
        assertEquals(null, plan.pureHeightFor(0..2))
    }

    @Test
    fun `首尾换行不产生段首缩进与段间距`() {
        // 批注 "\n首\n"：段落叶首（空行 0）与 "首"（1）都是段首；尾换行不产生段首。
        val plan = NoteParagraphPlan.fromSegments(listOf(seg("\n首\n", style = noteStyle())))
        assertEquals(mapOf(0 to 14f, 1 to 14f), plan.indents())
        assertEquals(10, plan.gapBefore(1))
        assertEquals(0, plan.gapBefore(4))
        assertEquals(0, plan.gapBefore(0))
    }

    @Test
    fun `段首在叶首时首行也缩进`() {
        val plan = NoteParagraphPlan.fromSegments(listOf(seg("甲\n乙", style = noteStyle())))
        assertEquals(mapOf(0 to 14f, 2 to 14f), plan.indents())
    }

    @Test
    fun `adjust 只降纯批注行高并抬前行段间`() {
        val plan = NoteParagraphPlan.fromSegments(
            listOf(seg("AB"), seg("甲\n乙", style = noteStyle())),
        )
        // 正文行高 20，纯批注行 "乙" 应降为 10；段间 10 加到前一行（"甲" 行）。
        val lines = listOf(
            BrokenLine(0..2, 20),   // "AB甲" 含正文，不降
            BrokenLine(4..4, 20),    // "乙" 纯批注，降为 10
        )
        val adjusted = adjustNoteParagraphHeights(lines, plan)
        assertEquals(30, adjusted[0].heightPx) // 前行 20 + 段间 10
        assertEquals(10, adjusted[1].heightPx)
    }

    @Test
    fun `lineIndentsFor 首行回退叶缩进其余按计划`() {
        val plan = NoteParagraphPlan.fromSegments(
            listOf(seg("AB"), seg("甲\n乙", style = noteStyle())),
        )
        val broken = listOf(BrokenLine(0..2, 20), BrokenLine(4..4, 20))
        // 首行不在计划表（批注不落叶首）→ 用叶缩进 20 + 左内缩 5；第二行是段首 → 14。
        assertEquals(listOf(25f, 14f), lineIndentsFor(broken, plan, 20f, 5f))
    }

    private class HardBreakBreaker : ParagraphBreaker {
        var lastIndents: Map<Int, Float> = emptyMap()
        override fun breakLines(
            text: CharSequence, fontSizePx: Float, lineHeightRatio: Float, widthPx: Int,
            alignment: TextAlign, tag: String?, families: List<String>, weight: Int,
            italic: Boolean, monospace: Boolean,
        ): List<BrokenLine> = breakLines(
            text, fontSizePx, lineHeightRatio, widthPx, alignment, tag, families, weight, italic, monospace,
            0f, emptyList(), emptyList(), emptyList(), emptyMap(),
        )

        override fun breakLines(
            text: CharSequence, fontSizePx: Float, lineHeightRatio: Float, widthPx: Int,
            alignment: TextAlign, tag: String?, families: List<String>, weight: Int,
            italic: Boolean, monospace: Boolean, firstLineIndentPx: Float,
            fontRuns: List<orilumn.reader.engine.css.FontRun>, baselineShifts: List<BaselineShift>,
            inlineBoxEdges: List<InlineBoxEdge>,
            lineIndents: Map<Int, Float>,
        ): List<BrokenLine> {
            lastIndents = lineIndents
            val h = lineHeightPx(fontSizePx, lineHeightRatio)
            val out = ArrayList<BrokenLine>()
            var start = 0
            for (i in text.indices) {
                if (text[i] == '\n') {
                    out.add(BrokenLine(start until i, h))
                    start = i + 1
                }
            }
            if (start < text.length) out.add(BrokenLine(start until text.length, h))
            return out
        }
    }

    @Test
    fun `breakLeafLines 把计划缩进表交给断行器并调整行高`() {
        val breaker = HardBreakBreaker()
        val style = ComputedStyle(fontSizePx = 20f, lineHeightRatio = 1f)
        val plan = NoteParagraphPlan.fromSegments(
            listOf(seg("AB"), seg("甲\n乙", style = noteStyle())),
        )
        val broken = breakLeafLines(breaker, "AB甲\n乙", style, 100, "p", notePlan = plan)
        // 段首 "乙"（偏移 4）带换算缩进 14 交给断行器。
        assertEquals(mapOf(4 to 14f), breaker.lastIndents)
        // "甲" 行含正文：行高 = 正文 20 + 段间 10；"乙" 纯批注行降为 10。
        assertEquals(listOf(30, 10), broken.map { it.heightPx })
        assertEquals(listOf(0 until 3, 4 until 5), broken.map { it.range })
    }
}
