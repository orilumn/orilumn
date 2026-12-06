package orilumn.reader.engine.skia

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.css.themeSheetFromProfile
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.laying.TableCellBlock
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 窄表格格子的**端到端**锁：真传统主题 + 真读者 UI 层 → 级联 → 盒子流 → 格内塑形。
 *
 * 缺陷本体（真书《Kotlin 官方教程》「基本类型」表）：单元格里的 `<p>` 吃了读者层
 * `p{text-indent:2em}`。平板格子内容宽约 140px、2em 约 80px ⇒ 首行只剩一个字，
 * 「整数」被拆成「整 / 数」，「无符号整数」被拆成「无 / 符号整 / 数」。
 *
 * 口径：单元格不是正文流 —— 缩进与两端对齐都听书的（书沉默就不缩进、左对齐）。
 * 判定在样式计算层（见 `StyleComputer` 的 `tableCellParagraph` / 表格对齐接管），
 * 渲染层没有事后改样式。
 */
class TableNarrowCellIndentTest {

    /** 格宽 120px：2 个汉字（约 2 字宽）放得下；再让出 2em 缩进就放不下。 */
    private val authorCss = """
        table { table-layout: fixed; width: 120px; border-collapse: collapse; border-spacing: 0 }
        td { padding: 0; border: 0; text-align: left }
    """.trimIndent()

    private val html = """
        <html><body>
        <table><tr><td><p>整数</p></td></tr></table>
        <p>表外的正文段落。</p>
        </body></html>
    """.trimIndent()

    private val contentH = 3000

    private fun profile(theme: String = "traditional") = TypographicProfile.build(
        ReaderSettings.DEFAULT.copy(layoutTheme = theme, firstLineIndent = 2.0),
        2f,
    )

    private class Latched(val block: TableCellBlock, val indentPx: Float, val bodyIndentPx: Float, val bodyAlign: TextAlign)

    private fun layout(theme: String = "traditional"): Latched {
        val p = profile(theme)
        val root = HtmlTreeConverter().convert(html)!!
        val result = BoxChapterLayouter(themeSheet = themeSheetFromProfile(p))
            .prepare(root, CssBundle(listOf(authorCss)), p, 800, contentH)
        val row = result.leaves.firstOrNull { it.table != null } ?: error("没找到表格行")
        val cell = row.table!!.cells.single()
        val block = cell.blocks.single()
        val bodyLeaf = result.leaves.first { it.el?.tag == "p" && it.table == null }
        return Latched(
            block = block,
            indentPx = result.styleMap.getValue(block.el).textIndentPx,
            bodyIndentPx = bodyLeaf.style.textIndentPx,
            bodyAlign = bodyLeaf.style.textAlign,
        )
    }

    @Test
    fun `传统风格下窄格里的两字词不被缩进挤成两行`() {
        val s = layout()
        assertEquals("单元格段落不吃正文首行缩进", 0f, s.indentPx, 0.01f)
        assertEquals("「整数」应排在一行，实际行数=${s.block.ranges.size}", 1, s.block.ranges.size)
        assertEquals("表外正文仍缩进两字", 2f * profile().bodyPx, s.bodyIndentPx, 0.5f)
    }

    @Test
    fun `单元格文字左对齐而表外正文仍两端对齐`() {
        val s = layout()
        assertEquals("体：格内段落", TextAlign.LEFT, s.block.style.textAlign)
        assertEquals("表外正文仍两端对齐", TextAlign.JUSTIFY, s.bodyAlign)
    }

    @Test
    fun `原书风格下同一格也只有一行`() {
        val s = layout(theme = "original")
        assertEquals(0f, s.indentPx, 0.01f)
        assertTrue("原书风格同样不该被读者缩进挤断", s.block.ranges.size == 1)
    }

    @Test
    fun `书在格子里写了缩进时_盒子断行与绘制塑形行数一致`() {
        // 缩进参与首行可用宽：盒流（分页/行高）与塑形（落墨）必须按同一个缩进断行，
        // 否则「量了 N 行、画了 M 行」——分页高与绘制高分叉，格线错位或末行被裁。
        val html = """
            <html><body>
            <table><tr><td><p>整数类型与无符号整数</p></td></tr></table>
            <p>表外的正文段落。</p>
            </body></html>
        """.trimIndent()
        val css = authorCss + "\ntd p { text-indent: 0.6em }"
        val p = profile()
        val root = HtmlTreeConverter().convert(html)!!
        val layouter = BoxChapterLayouter(themeSheet = themeSheetFromProfile(p))
        val result = layouter.prepare(root, CssBundle(listOf(css)), p, 800, contentH)
        // 行叶的格内塑形在 fullLayout（shapeLeaf → fillTableRowCells）里才发生。
        layouter.fullLayout(result, p, 800, contentH)
        val cell = result.leaves.first { it.table != null }.table!!.cells.single()
        val block = cell.blocks.single()
        val shape = requireNotNull(block.shape) { "行叶没塑形" }
        assertTrue("首行缩进应生效（书自己写的）", block.style.textIndentPx > 0f)
        assertEquals(
            "盒子断行 ${block.ranges.size} 行 vs 塑形 ${shape.shapeLineCount} 行",
            shape.shapeLineCount, block.ranges.size,
        )
        for (k in 0 until shape.shapeLineCount) {
            assertEquals(
                "第 $k 行断点",
                shape.shapeLineStart(k)..shape.shapeLineEnd(k) - 1,
                block.ranges[k],
            )
        }
    }
}
