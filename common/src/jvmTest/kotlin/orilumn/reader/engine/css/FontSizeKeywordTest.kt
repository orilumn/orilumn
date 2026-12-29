package orilumn.reader.engine.css

import orilumn.reader.engine.html.HtmlTreeConverter
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * CSS `font-size` 关键字（绝对关键字 + `larger`/`smaller`）按浏览器口径解算。
 *
 * 绝对值以 `medium` 为基准（本引擎 `rootFontPx` 即读者设定的基准字号），
 * 比例取自 Chromium：xx-small 9/16、x-small 10/16、small 13/16、medium 1、
 * large 18/16、x-large 24/16、xx-large 2、xxx-large 3。
 * 曾经 `parseLength` 只认长度，`xx-large` 落 null 直接继承父字号 ——
 * 真书《汉武帝评传》标题 `.booktitle{font-size:xx-large}` 因此只有正文大小。
 */
class FontSizeKeywordTest {

    private val converter = HtmlTreeConverter()

    private fun fontSizes(css: String, html: String = "<p>正文</p>", rootPx: Float = 16f): Map<String, Float> {
        val root = converter.convert("<html><body>$html</body></html>")!!
        val styles = StyleComputer(rootPx, StyleSheet(emptyList()), listOf(LightCssParser().parse(css))).compute(root)
        return styles.entries.associate { (el, st) ->
            (el.attrs["id"] ?: el.attrs["class"] ?: el.tag) to st.fontSizePx
        }
    }

    @Test
    fun `绝对关键字按 medium 基准的 Chromium 表换算`() {
        val expected = mapOf(
            "k0" to 9f, "k1" to 10f, "k2" to 13f, "k3" to 16f,
            "k4" to 18f, "k5" to 24f, "k6" to 32f, "k7" to 48f,
        )
        val css = expected.keys.sorted().mapIndexed { i, id ->
            val kw = listOf("xx-small", "x-small", "small", "medium", "large", "x-large", "xx-large", "xxx-large")[i]
            "#$id { font-size: $kw }"
        }.joinToString("\n")
        val html = expected.keys.sorted().joinToString("") { "<span id=\"$it\">字</span>" }
        val out = fontSizes(css, html)
        for ((id, px) in expected) assertEquals("关键字 $id", px, out[id]!!, 1e-3f)
    }

    @Test
    fun `绝对关键字不随父字号缩放且按根基准放大`() {
        // body 97% = 15.52，xx-large 仍是 32（不是 15.52）
        val title = fontSizes(
            "body { font-size: 97% } .booktitle { font-size: xx-large }",
            "<p class=\"booktitle\" id=\"t\">汉武帝评传</p>",
        )
        assertEquals(32f, title["t"]!!, 1e-3f)
        // 读者把基准设为 18（dp）时 medium = 18，xx-large = 2 × medium = 36
        val scaled = fontSizes(".booktitle { font-size: xx-large }", "<p class=\"booktitle\" id=\"t\">汉武帝评传</p>", rootPx = 18f)
        assertEquals(36f, scaled["t"]!!, 1e-3f)
    }

    @Test
    fun `larger 与 smaller 相对父字号按 1_2 倍缩放`() {
        val out = fontSizes(
            ".big { font-size: larger } .small { font-size: smaller }",
            "<p id=\"p\"><span id=\"big\" class=\"big\">大</span><span id=\"small\" class=\"small\">小</span></p>",
        )
        assertEquals(19.2f, out["big"]!!, 1e-3f)
        assertEquals(16f / 1.2f, out["small"]!!, 1e-3f)
    }
}
