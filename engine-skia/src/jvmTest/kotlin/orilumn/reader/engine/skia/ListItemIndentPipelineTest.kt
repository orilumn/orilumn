package orilumn.reader.engine.skia

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.css.LightCssParser
import orilumn.reader.engine.css.ReaderUiSheet
import orilumn.reader.engine.css.StyleComputer
import orilumn.reader.engine.css.themeSheetFromProfile
import orilumn.reader.engine.css.uaSheetFromProfile
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.laying.BoxLayouter
import orilumn.reader.engine.laying.HIDDEN_NONE
import orilumn.reader.engine.laying.NormalFlowLayout
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 列表「项目行 + 附属段落」的**端到端**锁：真主题（传统）+ 真 UI 层 → 级联 → 布局 → 绘制投影。
 *
 * 规则（见 `StyleComputer.isListItemOpening`）：
 *  - 列表项自己打头的第一段是**项目行**，与列表符号齐左，不吃正文首行缩进；
 *  - 同一项里第二、第三段是附属正文，照常按读者 / 主题的首行缩进两字；
 *  - `<br>` 是软回车（Word 的 Shift+Enter）：只换行、不另起段，所以整块与项目行一起齐左。
 *
 * 这里只验「计算出的缩进有没有真的落到绘制行上」——判定规则本身在 `common` 的
 * `ListItemParagraphIndentTest` 里逐条锁住；本类防的是「级联对了、投影丢了」。
 */
class ListItemIndentPipelineTest {

    private val itemLead = "项目行：这一项的第一段文字应当与列表符号齐左。"
    private val itemBody = "附属正文：这一项的后续段落就是正文，应当照常缩进两个字。"

    private fun profile(readerIndentEm: Float? = 2f) = TypographicProfile.build(
        ReaderSettings.DEFAULT.copy(layoutTheme = "traditional", firstLineIndent = readerIndentEm?.toDouble()),
        2f,
    )

    private fun engine(p: TypographicProfile, authorCss: String = "") = StyleComputer(
        p.bodyPx,
        uaSheetFromProfile(p),
        listOf(LightCssParser().parse(authorCss)),
        themeSheetFromProfile(p),
        null,
        ReaderUiSheet.build(p),
        paragraphEm = p.paragraphSpacingEm, gapScale = p.paragraphGapScale, pxScale = p.density,
    )

    private fun paragraphs(root: MarkupElement): List<MarkupElement> {
        val out = ArrayList<MarkupElement>()
        fun walk(el: MarkupElement) {
            if (el.tag == "p") out.add(el)
            el.children.forEach(::walk)
        }
        walk(root)
        return out
    }

    /** 重路径布局 + 绘制投影，返回「行首文本 → 首行缩进」的取样函数。 */
    private fun drawLines(html: String, p: TypographicProfile, authorCss: String = ""): Map<String, DrawLine> {
        val root = HtmlTreeConverter().convert(html)!!
        val eng = engine(p, authorCss)
        val styles = eng.compute(root)
        val classify = NormalFlowLayout.heavyClassify(styles, eng.hasDisplayDeclaration())
        val result = BoxLayouter(p.bodyPx, variantBreaker()).layoutBoxes(root, 600, styles, classify)
        val lines = DrawLineBuilder.build(result, styles, classify, HIDDEN_NONE, p.letterSpacingEm ?: 0f)
        // 按「行首若干字」取样：段落首行是缩进唯一可能落墨的地方。
        return lines.toSortedMap().values.associateBy { it.text.substring(it.range).take(6) }
    }

    @Test
    fun `传统风格端到端：项目行齐左_附属段落缩进两字`() {
        val html = """
            <html><body><ul>
              <li><p>$itemLead</p><p>$itemBody</p></li>
            </ul></body></html>
        """.trimIndent()
        val p = profile()
        val lines = drawLines(html, p)
        val fsPx = p.bodyPx
        val lead = lines.getValue(itemLead.take(6))
        assertEquals("项目行不得有首行缩进", 0f, lead.firstLineIndentPx, 0.01f)
        val body = lines.getValue(itemBody.take(6))
        assertEquals("附属段落按正文缩进两字", 2f * fsPx, body.firstLineIndentPx, 0.01f)
    }

    @Test
    fun `一项只有一段时这段齐左_目录类列表不回归`() {
        val html = """
            <html><body><ul>
              <li><p>$itemLead</p></li>
              <li><p>另一个目录项</p></li>
            </ul></body></html>
        """.trimIndent()
        val lines = drawLines(html, profile())
        assertEquals(0f, lines.getValue(itemLead.take(6)).firstLineIndentPx, 0.01f)
        assertEquals(0f, lines.getValue("另一个目录项").firstLineIndentPx, 0.01f)
    }

    @Test
    fun `列表项里用 br 分行时整块齐左_软回车不另起缩进`() {
        val html = """
            <html><body><ul>
              <li><p>第一行$itemLead<br/>第二行要点</p></li>
            </ul></body></html>
        """.trimIndent()
        val lines = drawLines(html, profile())
        for ((head, line) in lines) {
            assertEquals("「$head」不得有首行缩进", 0f, line.firstLineIndentPx, 0.01f)
        }
        assertTrue("至少要有两行（软回车确实换行了）", lines.size >= 2)
    }

    @Test
    fun `读者没配缩进时项目行仍齐左_附属段落按主题两字`() {
        val html = """
            <html><body><ul>
              <li><p>$itemLead</p><p>$itemBody</p></li>
            </ul></body></html>
        """.trimIndent()
        val p = profile(readerIndentEm = null)
        val lines = drawLines(html, p, authorCss = "p { text-indent: 3em }")
        val fsPx = p.bodyPx
        assertEquals(0f, lines.getValue(itemLead.take(6)).firstLineIndentPx, 0.01f)
        assertEquals(
            "读者没配 ⇒ 传统主题的两字缩进落在附属段落（主题 tier 压过书的 3em）",
            2f * fsPx, lines.getValue(itemBody.take(6)).firstLineIndentPx, 0.01f,
        )
    }
}
