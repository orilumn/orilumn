package orilumn.reader.engine.laying

import orilumn.reader.engine.css.FontRun
import orilumn.reader.engine.css.LightCssParser
import orilumn.reader.engine.css.StyleComputer
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.html.MarkupElement
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * auto 分列的**折行富余回收**（[NormalFlowLayout.tableColumnLayout] 第二段）：三段式之后再按
 * 实际折行结果做一次交换，把右缘空得多的列的富余让给「再多一点就能少一行」的列。
 *
 * 用确定性假断行器（每字符 10px、只在空格处断行）：词宽 = 词长 × 10 ⇒ 每列几行、每行多宽
 * 都能手算，断言精确到 px。
 */
class TableColumnSlackReclaimTest {

    private class WordBreaker : ParagraphBreaker {
        override fun breakLines(
            text: CharSequence, fontSizePx: Float, lineHeightRatio: Float, widthPx: Int,
            alignment: TextAlign, tag: String?, families: List<String>,
            weight: Int, italic: Boolean, monospace: Boolean,
        ): List<BrokenLine> {
            if (text.isEmpty()) return emptyList()
            val h = (fontSizePx * lineHeightRatio).roundToInt().coerceAtLeast(1)
            val out = ArrayList<BrokenLine>()
            var lineStart = 0
            var lineEnd = 0
            var i = 0
            while (i < text.length) {
                var j = i
                while (j < text.length && text[j] != ' ') j++
                if (lineEnd > lineStart && (j - lineStart) * CHAR_W > widthPx) {
                    out.add(BrokenLine(lineStart until lineEnd, h))
                    lineStart = i
                }
                lineEnd = j
                i = j + 1
            }
            if (lineStart < text.length) out.add(BrokenLine(lineStart until text.length, h))
            return out
        }

        override fun preferredWidth(
            text: CharSequence, fontSizePx: Float, families: List<String>,
            weight: Int, italic: Boolean, monospace: Boolean,
            fontRuns: List<FontRun>, inlineBoxRuns: List<InlineBoxRun>,
        ): Float = text.length * CHAR_W.toFloat()

        override fun minContentWidth(
            text: CharSequence, fontSizePx: Float, families: List<String>,
            weight: Int, italic: Boolean, monospace: Boolean,
            fontRuns: List<FontRun>, inlineBoxRuns: List<InlineBoxRun>,
        ): Float = ((text.split(' ').maxOfOrNull { it.length } ?: 0) * CHAR_W).toFloat()
    }

    private fun text(t: String) = MarkupElement("#text", text = t)
    private fun node(tag: String, attrs: Map<String, String> = emptyMap(), children: List<MarkupElement> = emptyList()): MarkupElement {
        val el = MarkupElement(tag, attrs, children)
        for (c in children) c.parent = el
        return el
    }

    private fun cell(t: String, attrs: Map<String, String> = emptyMap()) =
        node("td", attrs, listOf(text(t)))

    private fun row(vararg cells: MarkupElement) = node("tr", children = cells.toList())

    private fun table(vararg rows: MarkupElement) =
        node("body", children = listOf(node("table", children = rows.toList())))

    private val baseCss = "table { width: 220px; border-collapse: collapse } td { padding: 0; border: 0 }"

    /** 布局一次，返回（列宽，全表行高总和）。 */
    private fun lay(table: MarkupElement, css: String = baseCss): Pair<List<Int>, Int> {
        val styleMap = StyleComputer(
            rootFontPx = 10f,
            ua = LightCssParser().parse(""),
            authorSheets = listOf(LightCssParser().parse(css)),
        ).compute(table)
        val cl = BlockClassify { el -> NormalFlowLayout.defaultBlock(el) || styleMap[el]?.displayBlock == true }
        val result = BoxLayouter(10f, WordBreaker()).layoutBoxes(table, 400, styleMap, cl)
        val leaves = ArrayList<LayoutBox>()
        fun walk(bs: List<LayoutBox>) { for (b in bs) if (b.isContainer) walk(b.childBoxes) else leaves.add(b) }
        walk(result.boxes)
        val trs = leaves.filter { it.table != null }
        val ws = trs.first().table!!.columnWidths.toList()
        val total = trs.sumOf { r -> r.table!!.cells.maxOf { c -> c.blocks.sumOf { b -> b.ranges.size } } }
        return ws to total
    }

    private companion object { const val CHAR_W = 10 }

    /**
     * 三段式给第一列 79、第二列 141。
     * 第一列「AAAA BBBB CCCC」每行只能放一个词（40）⇒ 三行，右边空 39。
     * 第二列词宽 60/70，141 里正好两行（130 + 130），右边空 11。
     * 把 11 让给第一列 ⇒ 首行容下「AAAA BBBB」（90），第一列降为两行，行高总和 4 → 3。
     */
    private fun narrowLabelTable() = table(
        row(cell("AA"), cell("BBB")),
        row(cell("AAAA BBBB CCCC"), cell("XXXXXX YYYYYY XXXXXX YYYYYY")),
    )

    @Test
    fun `窄列只差一点而邻列有空档时把富余让过去`() {
        val (ws, total) = lay(narrowLabelTable())
        assertEquals("总宽不变", 220, ws.sum())
        assertEquals("第一列拿到 11px 富余，第二列同步让出", listOf(90, 130), ws)
        assertEquals("行高一并降下来", 3, total)
    }

    @Test
    fun `行高不变时也让，只要窄列自己少断行且没有一行变高`() {
        // 第二列在这一行本来就是两行 ⇒ 第一列从两行变一行，整行高度不变；
        // 但「AAAA」/「BBBB」被劈开本身就是缺陷，只要没有一行变高就挪。
        val t = table(
            row(cell("AA"), cell("BBB")),
            row(cell("AAAA BBBB"), cell("XXXXXXXXXX YYYYYYYYYY XXXXXXXX YYYYYYYYYY")),
        )
        val (ws, _) = lay(t, "table { width: 400px; border-collapse: collapse } td { padding: 0; border: 0 }")
        assertEquals("总宽不变", 400, ws.sum())
        assertEquals("窄列拿到整行宽，整行高度不变", listOf(90, 310), ws)
    }

    @Test
    fun `邻列的富余加起来也不够时列宽原样`() {
        // 第一列要一整行得 90，但另外两列压到「最宽行刚好放得下」只能各让 10px，
        // 再要就得把它们顶出多一行 ⇒ 一分不动（仍走三段式）。
        val t = table(
            row(cell("AA"), cell("BBB"), cell("CCC")),
            row(cell("AAAA BBBB"), cell("CCCCCC DDDDDD EEEEEE"), cell("GG")),
            row(cell("HH"), cell("II"), cell("JJ")),
        )
        val (ws, _) = lay(t, "table { width: 200px; border-collapse: collapse } td { padding: 0; border: 0 }")
        assertEquals("总宽不变", 200, ws.sum())
        assertEquals("额度不够就不动", listOf(40, 130, 30), ws)
    }

    @Test
    fun `有跨列格时整表不参与回收`() {
        // 跨列格的可用宽是多列之和，单列加减会连带改变它 ⇒ 这一版整表不动（仍走三段式）。
        val t = table(
            row(cell("AA"), cell("BBB")),
            row(node("td", mapOf("colspan" to "2"), listOf(text("AAAA BBBB CCCC")))),
        )
        val (ws, _) = lay(t)
        assertEquals("总宽不变", 220, ws.sum())
        assertEquals("整表仍按三段式", listOf(102, 118), ws)
    }

    @Test
    fun `总行高打平时优先让接收列少断行`() {
        // 三段式给 79/181：第一列两格分别是 3 行 / 2 行，第二列 3 行。
        // 把第一列补到 90（+11）总行高 6 → 5；补到 140（+61）总行高仍是 5，但第一列
        // 两格各少断一行 —— 行高打平时取后者（短标签不被劈开才是目的）。
        val t = table(
            row(cell("AA"), cell("BBB")),
            row(cell("AAAA BBBB CCCC"), cell("XXXXXXXXXX YYYYYYYYYY ZZZZZZZZZZ")),
            row(cell("DDDD EEEE"), cell("GG")),
        )
        val (ws, total) = lay(t, "table { width: 260px; border-collapse: collapse } td { padding: 0; border: 0 }")
        assertEquals("总宽不变", 260, ws.sum())
        assertEquals("行高打平时选断行更少的那个宽度", listOf(140, 120), ws)
        assertEquals("总行高只降一档：6 → 5", 5, total)
    }

    @Test
    fun `书指定了列宽时该列不让出也不接收`() {
        // 同一张表，书给第一列写了宽：窄列是接收方，被钉住就不许再被回收推动。
        val t = table(
            row(cell("AA", mapOf("style" to "width:79px")), cell("BBB")),
            row(cell("AAAA BBBB CCCC", mapOf("style" to "width:79px")), cell("XXXXXX YYYYYY XXXXXX YYYYYY")),
        )
        val (ws, _) = lay(t)
        assertEquals("总宽不变", 220, ws.sum())
        assertEquals("第一列保持三段式给它的宽，不被回收推动", listOf(97, 123), ws)
    }
}
