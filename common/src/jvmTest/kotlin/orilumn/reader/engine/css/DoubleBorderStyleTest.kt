package orilumn.reader.engine.css

import orilumn.reader.engine.html.HtmlTreeConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * `border-style: double` 参与四槽解析与 `.booktitle` 的真实槽位。
 *
 * 曾经 `BORDER_STYLE_WORDS` 漏了 `double`，`parseBorderStyles` 把槽位里的 double
 * **过滤掉**导致后面的值左移：`none double solid solid` 变成三槽
 * `none / solid / solid` ⇒ 顶 none、右 solid（5px 画成实线）、底 solid、左 solid。
 */
class DoubleBorderStyleTest {

    private val converter = HtmlTreeConverter()

    private fun style(css: String, tag: String = "p", attrs: String = ""): ComputedStyle {
        val root = converter.convert("<html><body><$tag $attrs>正文</$tag></body></html>")!!
        val styles = StyleComputer(16f, StyleSheet(emptyList()), listOf(LightCssParser().parse(css))).compute(root)
        return styles.entries.first { it.key.tag == tag }.value
    }

    @Test
    fun `double 不被过滤 四槽不左移`() {
        val s = style(
            "body { font-size: 97% } " +
                "p { text-align: justify; text-indent: 0em!important; margin-top: 0; margin-bottom: 0; } " +
                ".booktitle { color: red; border-style: none double solid solid; " +
                "border-width: 0px 5px 1px 40px; border-color: mediumvioletred; " +
                "border-left-color: mediumvioletred; font-size: xx-large }",
            attrs = "class=\"booktitle\"",
        )
        val bs = s.borderStyles
        assertNotNull(bs)
        assertEquals(BorderStyle.NONE, bs!!.top)
        assertEquals(BorderStyle.DOUBLE, bs.right)
        assertEquals(BorderStyle.SOLID, bs.bottom)
        assertEquals(BorderStyle.SOLID, bs.left)
        assertEquals(0f, s.border.top, 1e-3f)
        assertEquals(5f, s.border.right, 1e-3f)
        assertEquals(1f, s.border.bottom, 1e-3f)
        assertEquals(40f, s.border.left, 1e-3f)
        assertEquals(32f, s.fontSizePx, 1e-3f)
        assertEquals("#ffc71585", s.borderColors!!.right)
        assertEquals("#ffc71585", s.borderColors!!.left)
    }

    @Test
    fun `标题页百分比内外边距保留给排版层按包含块宽度解析`() {
        val root = converter.convert(
            "<html><body><div class=\"titlepages\"><p class=\"booktitle\">汉武帝评传</p></div></body></html>",
        )!!
        val css = ".titlepages { padding: 23.6% 5px 5px 38.2% } .booktitle { margin-top: 23.6% }"
        val styles = StyleComputer(16f, StyleSheet(emptyList()), listOf(LightCssParser().parse(css))).compute(root)
        val div = styles.entries.first { it.key.tag == "div" }.value
        val p = styles.entries.first { it.key.tag == "p" }.value
        assertEquals(0.236f, div.paddingPct!!.top, 1e-4f)
        assertEquals(0f, div.paddingPct!!.bottom, 1e-4f)
        assertEquals(0.382f, div.paddingPct!!.left, 1e-4f)
        assertEquals(5f, div.padding.right, 1e-3f)
        assertEquals(5f, div.padding.bottom, 1e-3f)
        assertEquals(0.236f, p.marginPct!!.top, 1e-4f)
    }

    @Test
    fun `border 简写里的 double 也识别`() {
        val s = style("p { border: 5px double red }")
        assertEquals(BorderStyle.DOUBLE, s.borderStyles!!.top)
        assertEquals(BorderStyle.DOUBLE, s.borderStyles!!.right)
        assertEquals(BorderStyle.DOUBLE, s.borderStyles!!.bottom)
        assertEquals(BorderStyle.DOUBLE, s.borderStyles!!.left)
    }

    @Test
    fun `单边 border-right-style double`() {
        val s = style("p { border-right-style: double; border-right-width: 5px }")
        assertEquals(BorderStyle.DOUBLE, s.borderStyles!!.right)
        assertEquals(BorderStyle.NONE, s.borderStyles!!.top)
    }
}
