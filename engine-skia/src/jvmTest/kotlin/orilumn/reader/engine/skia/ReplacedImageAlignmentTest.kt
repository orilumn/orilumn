package orilumn.reader.engine.skia

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.css.LightCssParser
import orilumn.reader.engine.css.StyleComputer
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.laying.BoxLayouter
import orilumn.reader.engine.laying.HIDDEN_NONE
import orilumn.reader.engine.laying.NormalFlowLayout
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 独图块（`<p class="centered"><img/></p>`）的**横向对齐**：`text-align` 必须真的把图摆在
 * 居中/靠右位，而不是一律贴版心左边。
 *
 * ## 现场
 *
 * 真书「扫描二维码获取本书纸质版」那页：`<p class="centered"><img style="width:10em"/></p>` +
 * `.centered{text-align:center}`。图注（`<h3 class="centered">`）居中，二维码却贴左 ——
 * 因为块被提升成独图叶后，取图几何只给 `contentLeft`，没读样式里（已正确继承）的
 * `ComputedStyle.textAlign`。见 [replacedImageInsetX]。
 *
 * ## 锁法
 *
 * 三条路径各自对 CSS 绝对值负责：
 * 1. 桌面单源投影 [DrawLineBuilder.pageImages]（`BoxLayouter` 盒流）；
 * 2. 平板/落盘同源 [WindowedBookLayout.pageImages]（`BoxChapterLayouter` 全链路）；
 * 3. 块级图的 `margin: auto`（`text-align` 对块盒无效）与 `display:block` 的反向锁。
 */
class ReplacedImageAlignmentTest {

    private val contentW = 600
    private val imgW = 100

    private fun boxed(html: String, ua: String = "", author: String = ""): DrawLineRun {
        val root = HtmlTreeConverter().convert(html)!!
        val engine = StyleComputer(16f, LightCssParser().parse(ua), listOf(LightCssParser().parse(author)))
        val styleMap = engine.compute(root)
        val classify = NormalFlowLayout.heavyClassify(styleMap, engine.hasDisplayDeclaration())
        val result = BoxLayouter(16f, bodyParagraphBreaker()).layoutBoxes(root, contentW, styleMap, classify)
        return DrawLineRun(result, styleMap, classify)
    }

    private class DrawLineRun(
        val result: orilumn.reader.engine.laying.BoxLayoutResult,
        val styleMap: Map<orilumn.reader.engine.html.MarkupElement, orilumn.reader.engine.css.ComputedStyle>,
        val classify: orilumn.reader.engine.laying.BlockClassify,
    ) {
        fun images(): List<PageImage> =
            DrawLineBuilder.pageImages(result, 0, result.lines.size, null, "Text/Ch.htm")
    }

    private fun figure(textAlign: String) =
        "<html><body><p style=\"text-align:$textAlign\">" +
            "<img src=\"a.png\" width=\"$imgW\" height=\"60\"/></p></body></html>"

    @Test
    fun `行内图在居中段落里水平居中（桌面路径）`() {
        val img = boxed(figure("center")).images().single()
        assertEquals("（600 − 100）/ 2", (contentW - imgW) / 2, img.xLeft)
        assertEquals(imgW, img.widthPx)
    }

    @Test
    fun `行内图在靠右段落里贴右缘（桌面路径）`() {
        val img = boxed(figure("right")).images().single()
        assertEquals(contentW - imgW, img.xLeft)
    }

    @Test
    fun `左对齐与两端对齐都不偏移（桌面路径）`() {
        for (align in listOf("left", "justify")) {
            assertEquals("[$align] 无剩余空间分配", 0, boxed(figure(align)).images().single().xLeft)
        }
    }

    @Test
    fun `图的边框与内边距计入居中基准（居中看边框盒）`() {
        // 内容 100 + 左右 padding 5*2 + 左右 border 2*2 = 114 的边框盒居中：
        // 剩余 (600−114)/2 = 243；图片内容左缘还要再让出自身 border+padding 7 ⇒ 250。
        val html = "<html><body><p style=\"text-align:center\">" +
            "<img src=\"a.png\" width=\"$imgW\" height=\"60\" " +
            "style=\"padding:0 5px;border-left:2px solid #000;border-right:2px solid #000\"/></p></body></html>"
        val img = boxed(html).images().single()
        assertEquals(250, img.xLeft)
        assertEquals("边框盒中心 = 版心中心", contentW / 2, img.xLeft - 7 + 114 / 2)
    }

    @Test
    fun `块级图不认 text-align，只认 auto 外边距`() {
        // CSS 2.1 §16.2：块盒不是行内内容。`display:block` 后 `text-align:center` 不得挪图。
        val centered = boxed(figure("center"), ua = "img{display:block}")
        assertEquals("块级图贴左", 0, centered.images().single().xLeft)

        val autoMargins = boxed(figure("left"), ua = "img{display:block;margin:0 auto}")
        assertEquals("margin:auto 居中（既有行为）", (contentW - imgW) / 2, autoMargins.images().single().xLeft)
    }

    @Test
    fun `真书独图块在平板全链路上与图注一起居中`() {
        val css = CssBundle(
            listOf(
                """
                body { margin: 0; }
                p { margin: 0; }
                .centered { text-align: center; text-indent: 0em; }
                """.trimIndent(),
            ),
        )
        val html = """
            <html><body>
              <p class="centered"><img src="../Images/qr.jpeg" width="$imgW" height="60"/></p>
              <h3 class="centered">扫描二维码获取本书纸质版</h3>
            </body></html>
        """.trimIndent()
        val profile = TypographicProfile.build(ReaderSettings.DEFAULT, density = 1f)
        val layouter = BoxChapterLayouter()
        val prepared = layouter.prepare(
            markup = HtmlTreeConverter().convert(html)!!,
            cssBundle = css,
            profile = profile,
            contentW = 320,
            contentH = 640,
            href = "Text/part0000.xhtml",
        )
        val layout = layouter.fullLayout(prepared, profile, 320, 640).layout as WindowedBookLayout
        val img = layout.pageImages(0, layout.lineCount).single()
        assertEquals("独图居中：(320 − 100)/2", (320 - imgW) / 2, img.xLeft)
    }
}
