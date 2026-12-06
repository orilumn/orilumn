package orilumn.reader.engine.css

import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 列表的「项目行 + 附属段落」层次：项目行（列表项自己打头的那一段）齐左，同一项里排在
 * 它后面的段落是附属正文，照常首行缩进两字（传统风格）。
 *
 * 判据是**结构**，不是选择器：只有直接挂在 `li` 下、且前面没有可见内容的第一段算项目行。
 * 这样 `<li><p>目录项</p></li>` 这类「一项一段」的书（目录最常见）行为不变，
 * `<li><p>项目</p><p>说明</p></li>` 的多段项才分出层次。
 *
 * 早先的做法是主题层 / UI 层各写一条 `li p{text-indent:0}`，把同一项里的所有段落一起
 * 抹平，多段项因此糊成一片。
 */
class ListItemParagraphIndentTest {

    /** 传统主题的最小替身：正文段落缩进两字（与 `traditional.css` 的 `p{text-indent:2em}` 同义）。 */
    private val theme = LightCssParser().parse("p { text-indent: 2em; }")

    private val ua = LightCssParser().parse("p { margin: 1em 0; }\nli { margin: 1em 0; }")

    private fun node(tag: String, attrs: Map<String, String> = emptyMap(), children: List<MarkupElement> = emptyList()) =
        MarkupElement(tag, attrs, children)

    private fun text(value: String) = MarkupElement("#text", text = value)

    private fun link(el: MarkupElement) {
        for (c in el.children) {
            c.parent = el
            link(c)
        }
    }

    /** 一个列表项里的各段（`paras[0]` 是项目行候选），返回它们的首行缩进。 */
    private fun indents(
        paras: List<MarkupElement>,
        itemLead: MarkupElement? = null,
        author: String = "",
        theme: StyleSheet? = this.theme,
        ui: String? = null,
    ): List<Float> {
        val li = node("li", children = listOfNotNull(itemLead, *paras.toTypedArray()))
        val ul = node("ul", children = listOf(li))
        val body = node("body", children = listOf(ul))
        link(body)
        val styles = StyleComputer(
            16f,
            ua,
            listOf(LightCssParser().parse(author)),
            theme = theme,
            ui = ui?.let { LightCssParser().parse(it) },
        ).compute(body)
        return paras.map { styles[it]!!.textIndentPx }
    }

    private fun para(text: String) = node("p", children = listOf(this.text(text)))

    @Test
    fun `一项只有一段时这段就是项目行_齐左`() {
        assertEquals(listOf(0f), indents(listOf(para("目录第一项"))))
    }

    @Test
    fun `一项两段时第一段齐左_第二段缩进两字`() {
        assertEquals(listOf(0f, 2f * 16f), indents(listOf(para("项目行"), para("附属正文"))))
    }

    @Test
    fun `一项三段时只有第一段齐左`() {
        assertEquals(
            listOf(0f, 2f * 16f, 2f * 16f),
            indents(listOf(para("项目行"), para("第二段"), para("第三段"))),
        )
    }

    @Test
    fun `列表项自己的文字占着项目行_后面的段落都缩进`() {
        // `<li>项目名<p>说明</p></li>`：项目行是列表项自己的文字，p 是附属段落。
        val p = para("说明文字")
        assertEquals(listOf(2f * 16f), indents(listOf(p), itemLead = text("项目名")))
    }

    @Test
    fun `列表项里的图片也算项目行内容`() {
        val p = para("图注")
        assertEquals(listOf(2f * 16f), indents(listOf(p), itemLead = node("img")))
    }

    @Test
    fun `读者把首行缩进调大时项目行仍齐左_附属段落跟着变大`() {
        assertEquals(
            listOf(0f, 3f * 16f),
            indents(listOf(para("项目行"), para("附属正文")), ui = "p { text-indent: 3em; }"),
        )
    }

    @Test
    fun `原书风格下项目行也齐左_附属段落听书的缩进`() {
        // 没有主题层时书的 `p{text-indent:2em}` 原样生效：项目行仍齐左（结构规则），
        // 附属段落听书的两字。
        assertEquals(
            listOf(0f, 2f * 16f),
            indents(listOf(para("项目行"), para("附属正文")), author = "p { text-indent: 2em; }", theme = null),
        )
    }

    @Test
    fun `项目行里用 br 分行也只是换行_整块齐左`() {
        // `<br>` 是软回车：列表项里靠它分行时不开新段、不重新缩进，整块与项目行一起齐左。
        val p = node("p", children = listOf(text("第一行"), node("br"), text("第二行")))
        assertEquals(listOf(0f), indents(listOf(p)))
    }

    @Test
    fun `原书风格下书写的缩进也压不过项目行齐左`() {
        // 项目行齐左是版面结构（列表符号已表达这一层），书对段落统一写的缩进不接管它；
        // 同一项里的附属段落照书的缩进。
        assertEquals(
            listOf(0f, 1f * 16f),
            indents(
                listOf(para("项目行"), para("附属正文")),
                author = "p { text-indent: 1em; }",
                theme = null,
            ),
        )
    }
}
