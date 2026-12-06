package orilumn.reader.engine.layout

import orilumn.reader.engine.css.ReaderStylesheets
import orilumn.reader.engine.css.LightCssParser
import orilumn.reader.engine.css.StyleComputer
import orilumn.reader.engine.css.StyleSheet
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.text.TypographicProfile
import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.data.settings.ReaderSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 排版主题样式表加载 (Z2): 传统 (衬线 + 2em 首行缩进) 与现代 (无衬线 + 无缩进) 由 common 单源
 * (`ReaderStylesheets.theme`) 载入并进入级联; 原书设置返回 null (不起用主题层). 平板 assets 与
 * 桌面内联常量为旧副本, 已删除/改读单源.
 */
class ThemeCssTest {

    private fun node(tag: String, attrs: Map<String, String> = emptyMap(), children: List<MarkupElement> = emptyList()) =
        MarkupElement(tag, attrs, children)

    private fun profile(theme: String) =
        TypographicProfile.build(ReaderSettings.DEFAULT.copy(layoutTheme = theme), density = 1f)

    /** Computed style of the first `<p>` under a `<body><p>text</p></body>` tree using the theme layer. */
    private fun bodyParagraphStyle(theme: String): ComputedStyle = bodyStyleOf(theme, "p")

    /** Computed style of `<tag>` under `<body>` using the theme layer alone (no author/UA sheet). */
    private fun bodyStyleOf(theme: String, tag: String, attrs: Map<String, String> = emptyMap()): ComputedStyle {
        val el = node(tag, attrs, listOf(MarkupElement("#text", text = "正文")))
        val root = node("body", children = listOf(el))
        val prof = profile(theme)
        val engine = StyleComputer(
            prof.bodyPx, StyleSheet(emptyList()), emptyList(),
            CssLayouter(prof).themeSheetFromProfile(prof),
        )
        return engine.compute(root)[el]!!
    }

    @Test
    fun `original has no theme sheet`() {
        assertNull(CssLayouter(profile("original")).themeSheetFromProfile(profile("original")))
    }

    @Test
    fun `traditional theme from common single source is serif with 2em indent and 1em rhythm`() {
        val style = bodyParagraphStyle("traditional")
        assertEquals("serif", style.fontFamily)
        assertEquals(2f, style.textIndentPx / style.fontSizePx, 1e-3f)
        // 纵节奏 1em 基准边距（主题层写死，UI 层零声明）：预设疏密 0 在版式侧清零
        // （见 TypographicProfileThemeTest），此处只测主题层给 1em。
        assertEquals(style.fontSizePx, style.margin.top, 1e-3f)
        assertEquals(style.fontSizePx, style.margin.bottom, 1e-3f)
    }

    @Test
    fun `modern theme from common single source is sans-serif with no indent`() {
        val style = bodyParagraphStyle("modern")
        assertEquals("sans-serif", style.fontFamily)
        assertEquals(0f, style.textIndentPx, 1e-3f)
    }

    @Test
    fun `theme texts are nonblank and distinct`() {
        val traditional = ReaderStylesheets.theme("traditional")!!
        val modern = ReaderStylesheets.theme("modern")!!
        assertTrue(traditional.isNotBlank())
        assertTrue(modern.isNotBlank())
        assertNotEquals(traditional, modern)
    }

    /**
     * 现代/传统两个主题给正文容器兜底两端对齐。
     *
     * 选择器是量出来的：真书离屏全管线 71 本书 3344 行按标签归属 = `p` 66% / **`div` 21%** /
     * `li` 5% / `blockquote` 1%。`div` 必带 —— 大量中文 epub 段落直接放 div 不套 p。
     * `p` 是主选择器（类型选择器不看祖先，已覆盖 `li p`/`blockquote p`）。
     * **表格单元格（`td`/`th`）刻意不在清单里**（2026-12-06 移除）：窄栏里两端对齐会把字距
     * 撑开，格子的对齐听书的 —— 见 [tableCellsFollowTheBookForAlignment]。
     */
    @Test
    fun `both themes justify body text containers`() {
        for (theme in listOf("traditional", "modern")) {
            for (tag in listOf("p", "div", "li", "blockquote", "dd")) {
                assertEquals(
                    "$theme/$tag should be justified",
                    TextAlign.JUSTIFY, bodyStyleOf(theme, tag).textAlign,
                )
            }
        }
    }

    /**
     * 表格单元格不听主题的两端对齐：真书《Kotlin 官方教程》「基本类型」表里
     * `Byte、Short、` 被拉出大空隙（书自己写的是 `td{text-align:left}`）。
     * 书对格子写了对齐就照书，沉默则左对齐（浏览器默认）；表外正文照旧两端对齐。
     */
    @Test
    fun tableCellsFollowTheBookForAlignment() {
        for (theme in listOf("traditional", "modern")) {
            val prof = profile(theme)
            val tdP = node("p", children = listOf(MarkupElement("#text", text = "整数")))
            val tr = node("tr", children = listOf(node("td", children = listOf(tdP))))
            val table = node("table", children = listOf(tr))
            val bodyP = node("p", children = listOf(MarkupElement("#text", text = "表外正文")))
            val root = node("body", children = listOf(table, bodyP))
            val engine = StyleComputer(
                prof.bodyPx, StyleSheet(emptyList()), emptyList(),
                CssLayouter(prof).themeSheetFromProfile(prof),
            )
            val styles = engine.compute(root)
            assertEquals("$theme: 格内段落（书沉默即左对齐）", TextAlign.LEFT, styles[tdP]!!.textAlign)
            assertEquals("$theme: 表外正文仍两端对齐", TextAlign.JUSTIFY, styles[bodyP]!!.textAlign)
        }
    }

    /** 标题与等宽代码刻意不兜底两端对齐：短标题拉平反而难看，代码不该被拉伸间隙。 */
    @Test
    fun `themes leave headings and pre untouched`() {
        for (theme in listOf("traditional", "modern")) {
            for (tag in listOf("h1", "h2", "h3", "pre", "code")) {
                assertEquals(
                    "$theme/$tag should stay default", TextAlign.LEFT, bodyStyleOf(theme, tag).textAlign,
                )
            }
        }
    }

    /**
     * 主题 justify 不得漏进嵌套的 pre（text-align 是继承属性）：真书《Kotlin in Action》8.1.4
     * 「从字符串转换」侧边栏（div.fm-sidebar-block）下三个代码块曾被拉成两端对齐 —— 主题层
     * `div{text-align:justify}`（tier 42）经继承传进书侧声明缺失的 pre。主题表在 pre/code 上
     * 直接声明 left（同 tier 42）掐掉该路径；量过：46 本语料里书作者对 pre 的 text-align 声明
     * 仅 1 条（left 值，覆盖后视觉零变化）、对 code 为 0 条。
     */
    @Test
    fun `theme justify must not leak into pre nested under a justified div`() {
        for (theme in listOf("traditional", "modern")) {
            val pre = node("pre", children = listOf(MarkupElement("#text", text = "fun main() {}")))
            val div = node("div", children = listOf(pre))
            val root = node("body", children = listOf(div))
            val prof = profile(theme)
            val engine = StyleComputer(
                prof.bodyPx, StyleSheet(emptyList()), emptyList(),
                CssLayouter(prof).themeSheetFromProfile(prof),
            )
            assertEquals(
                "$theme: pre inherits div justify", TextAlign.LEFT, engine.compute(root)[pre]!!.textAlign,
            )
        }
    }

    /**
     * 原书设置 = 书作者说了算：主题表整张不加载，所以正文对齐完全不参与层叠，
     * `<p>` 落回 UA 默认 left。书上写了 `text-align` 才由书的说了算。
     */
    @Test
    fun `original mode leaves body alignment to the book`() {
        assertNull(CssLayouter(profile("original")).themeSheetFromProfile(profile("original")))
        val engine = StyleComputer(18f, StyleSheet(emptyList()), emptyList(), null)
        val p = node("p", children = listOf(MarkupElement("#text", text = "正文")))
        val style = engine.compute(node("body", children = listOf(p)))[p]!!
        assertEquals("原书设置不该有兜底对齐", TextAlign.LEFT, style.textAlign)
    }

    /**
     * 装饰性对齐保留：theme=42 在层叠上仍高于作者层全部声明（`Winner.beats` 先比 tier 再比特异度），
     * 但「正文两端对齐」只接管正文流；书显式写的 center / right（书名页、作者署名、落款、图注）
     * 由 `StyleComputer` 的「装饰性对齐合并」保留 —— 真书《茅盾文学奖全集》标题页的 `.type` 即此例。
     * 作者写 left 仍由主题接管（正文排版偏好），详见 `ThemeAlignmentTest`。
     */
    @Test
    fun `theme justify keeps book decorative center`() {
        val el = node("p", mapOf("class" to "copyrightbody"), listOf(MarkupElement("#text", text = "正文")))
        val root = node("body", children = listOf(el))
        val prof = profile("modern")
        val author = LightCssParser().parse(".copyrightbody { text-align: center; }")
        val engine = StyleComputer(
            prof.bodyPx, StyleSheet(emptyList()), listOf(author),
            CssLayouter(prof).themeSheetFromProfile(prof),
        )
        assertEquals(TextAlign.CENTER, engine.compute(root)[el]!!.textAlign)
    }
}