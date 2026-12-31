package orilumn.reader.engine

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归：表格单元格里嵌套 `<table>`（直接子节点或经中间容器）时，轻路径的懒级联样式表必须登记
 * 嵌套表自身。曾漏登记 ⇒ `NormalFlowLayout.walkCellBlocks` 查 `styles.getValue(table)` 抛
 * `NoSuchElementException: Key <table>N is missing in the map`，后台窗口预填崩溃退回书架。
 */
class NestedTableInCellLightPathTest {

    private val html = """
        <html><body>
        <table><tbody>
          <tr>
            <td><div><p>外层文字</p><table><tbody><tr><td>嵌套表</td></tr></tbody></table></div></td>
            <td><table><tbody><tr><td>直嵌嵌套表</td></tr></tbody></table></td>
          </tr>
        </tbody></table>
        <p>后文。</p>
        </body></html>
    """.trimIndent()

    @Test
    fun `nested table inside cell does not crash light path`() {
        val profile = TypographicProfile.build(ReaderSettings.DEFAULT.copy(layoutTheme = "original"))
        val layouter = BoxChapterLayouter()
        val root = HtmlTreeConverter().convert(html)!!
        val prepare = layouter.prepareLight(
            root, CssBundle(listOf("")), profile, 720, ChapterStructureCache(), 1280,
        )
        // 物化全部叶（含 tr）触发 tableRowLayoutFor → cellBlockPlan。
        val leaves = prepare.blocks(0, prepare.totalBlocks)
        assertTrue("表行叶应存在", leaves.any { it.el?.tag == "tr" })
    }
}
