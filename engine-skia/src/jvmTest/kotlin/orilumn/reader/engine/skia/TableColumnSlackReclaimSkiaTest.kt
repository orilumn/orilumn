package orilumn.reader.engine.skia

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.css.themeSheetFromProfile
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真书「基本类型」表的**折行富余回收**端到端锁（真断行器、真主题、真管线的列宽）。
 *
 * 缺陷现场：三列按「整段不换行 / 最长不可断单元」三段式分到 178 / 529 / 893，
 * 「无符号整数」在 178 里被切成三行（无符／号整／数），而第二、三列折完右侧各空 100px 上下。
 * 回收后第一列拿到足够宽度 ⇒ 每个类别词各一行，且总宽不变（份额来自别的列的空白）。
 */
class TableColumnSlackReclaimSkiaTest {

    private val html = """
        <html><body>
        <table>
          <thead><tr><th><p>类别</p></th><th><p>基本类型</p></th><th><p>示例代码</p></th></tr></thead>
          <tbody>
            <tr>
              <td><p>整数</p></td>
              <td><p><code>Byte</code>、<code>Short</code>、<code>Int</code>、<code>Long</code></p></td>
              <td><p><code>val year: Int = 2020</code><br/> <code>val amount: Long = 350_000_000</code></p></td>
            </tr>
            <tr>
              <td><p>无符号整数</p></td>
              <td><p><code>UByte</code>、<code>UShort</code>、<code>UInt</code>、<code>ULong</code></p></td>
              <td><p><code>val score: UInt = 100u</code></p></td>
            </tr>
            <tr>
              <td><p>浮点数</p></td>
              <td><p><code>Float</code>、<code>Double</code></p></td>
              <td><p><code>val currentTemp: Float = 24.5f</code><br/> <code>val price: Double = 19.99</code></p></td>
            </tr>
            <tr>
              <td><p>布尔值</p></td>
              <td><p><code>Boolean</code></p></td>
              <td><p><code>val isEnabled: Boolean = true</code></p></td>
            </tr>
            <tr>
              <td><p>字符</p></td>
              <td><p><code>Char</code></p></td>
              <td><p><code>val separator: Char = ','</code></p></td>
            </tr>
            <tr>
              <td><p>字符串</p></td>
              <td><p><code>String</code></p></td>
              <td><p><code>val message: String = "Hello, world!"</code></p></td>
            </tr>
          </tbody>
        </table>
        <p>有关基本类型及其属性的更多信息，请参阅类型概述。</p>
        </body></html>
    """.trimIndent()

    /** 书自己的表格规则（`styles/style.css` 摘录，只留影响列宽/断行的部分）。 */
    private val css = """
        html, body { font-family: sans-serif; font-weight: 400 }
        table { border-collapse: collapse; width: 100% }
        td, th { vertical-align: top; text-align: left }
        code { font-family: "SF Mono", Menlo, Consolas, monospace; padding: 2px 6px }
        p code, td code, li code { font-size: 0.9em }
        table { font-size: 0.9em; border-top: 1px solid }
        td { padding: 0.1em 0.5em }
    """.trimIndent()

    @Test
    fun `窄类别列从邻列空白里补到每个标签一整行`() {
        val profile = TypographicProfile.build(
            ReaderSettings.DEFAULT.copy(layoutTheme = "traditional"),
            50f / ReaderSettings.DEFAULT.fontSize,
        )
        val contentW = 1600
        val result = BoxChapterLayouter(themeSheet = themeSheetFromProfile(profile))
            .prepare(HtmlTreeConverter().convert(html)!!, CssBundle(listOf(css)), profile, contentW, 20000)
        val rows = result.leaves.filter { it.table != null }
        val ws = rows.first().table!!.columnWidths

        assertEquals("列宽总量不变（份额来自别列的空白）", contentW, ws.sum())
        // 三段式是 178 / 528 / 894。「无符号整数」在三段式里被切成三行（178 只容得下两个字），
        // 回收后类别列拿到 100px（来自第二列让出 38、第三列让出 62），每个标签各一行；
        // 总行高 13 → 12，且**没有任何一行比原来高**（第二列那一格多出一行，所在行本来就三行高）。
        assertEquals("类别列补到整行，份额从后两列的空白里出", listOf(278, 490, 832), ws.toList())
        assertTrue("让出方不该被挤炸：${ws.toList()}", ws[1] >= 480)

        val category = rows.flatMap { it.table!!.cells }.filter { it.col == 0 }
        for (cell in category) {
            assertEquals(
                "类别「${cell.blocks.first().text}」应在一行",
                1,
                cell.blocks.sumOf { it.ranges.size },
            )
        }
        // 第二列不该被挤炸：「UByte、UShort、UInt、ULong」最多三行。
        val basic = rows.flatMap { it.table!!.cells }.first { it.col == 1 && it.blocks.first().text.contains("UShort") }
        assertTrue("基本类型列被挤炸了", basic.blocks.sumOf { it.ranges.size } <= 3)
    }
}
