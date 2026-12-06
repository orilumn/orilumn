package orilumn.reader.engine.css

import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Z4 —— UI 层规则单源（[ReaderUiSheet]）：平板 `uiSheetFromProfile` 与桌面 `uiSheet` 共用同一
 * 生成器，输出契约在此一次断言。链接颜色单源（TypographicProfile.linkColorHex）同一文件覆盖。
 */
class ReaderUiSheetTest {

    private val textBlocks =
        "body,p,div,li,dd,dt,td,th,address,blockquote,pre,section,article,aside,header,footer,nav,figure,figcaption,h1,h2,h3,h4,h5,h6"

    private fun profile(
        lineSpacing: Float? = 1.3f,
        firstLineIndentEm: Float? = 2f,
        bodyPx: Float = 18f,
        bgColor: Int = 0xFFF4F2EC.toInt(),
    ) = TypographicProfile(
        bodyPx = bodyPx,
        headingScale = 1.4f,
        quoteScale = 1f,
        codeScale = 0.92f,
        lineSpacing = lineSpacing,
        firstLineIndentEm = firstLineIndentEm,
        fgColor = 0xFF2B2B2B.toInt(),
        bgColor = bgColor,
        quoteColor = 0xFF2B2B2B.toInt(),
        marginLeft = 0, marginRight = 0, marginTop = 0, marginBottom = 0,
        fontBody = "", fontTitle = "", fontCode = "",
        useOriginalStyle = false,
        layoutTheme = "modern",
        coverStretch = false,
        paragraphSpacingEm = null, paragraphGapScale = 1f,
        letterSpacingEm = 0f,
    )

    private fun declarations(profile: TypographicProfile, selector: String): Map<String, String> =
        ReaderUiSheet.build(profile).rules
            .single { it.selectors == listOf(selector) }
            .declarations.associate { it.property to it.value }

    @Test
    fun `line-height rule covers every text block with the profile value`() {
        val p = profile(lineSpacing = 1.35f)
        val sheet = ReaderUiSheet.build(p)
        val line = sheet.rules.single { it.selectors == textBlocks.split(",") }
        assertEquals(mapOf("line-height" to "1.35"), line.declarations.associate { it.property to it.value })
    }

    @Test
    fun `unset line spacing emits no line-height anywhere so the book keeps its own`() {
        // null = 读者没配 ⇒ UI 层一条行高声明都不发：书在 body/容器上声明的行高（段落靠继承）
        // 也能原样读到；书没写时由引擎初值 1.5 兜底，不需要任何 CSS 声明。
        val sheet = ReaderUiSheet.build(profile(lineSpacing = null))
        assertFalse(
            "未配行距时 UI 层不得发 line-height",
            sheet.rules.any { r -> r.declarations.any { it.property == "line-height" } },
        )
    }

    @Test
    fun `zero line spacing is a real value and still emits a rule`() {
        // 0 不是「没配」的哨兵，就是 0 倍行高（照原样发）。
        val line = ReaderUiSheet.build(profile(lineSpacing = 0f))
            .rules.single { it.selectors == textBlocks.split(",") }
        assertEquals("0.0", line.declarations.single { it.property == "line-height" }.value)
    }

    @Test
    fun `p rule carries only first-line indent and no margins`() {
        // 新口径：UI 层纵边距零声明（段间距即疏密，版式侧乘算；书的 margin 原样折叠）。
        val p = profile(firstLineIndentEm = 2f, bodyPx = 18f)
        val d = declarations(p, "p")
        assertEquals(mapOf("text-indent" to "2em"), d)
    }

    @Test
    fun `no li-only rule and no margin declarations anywhere in UI tier`() {
        // 列表项的项目行齐左是版面结构，由样式计算按「是否列表项第一段」判定，
        // UI 层不发任何缩进规则给列表（发了会把附属段落的读者缩进一起抹平）。
        val p = profile(firstLineIndentEm = 2f)
        val sheet = ReaderUiSheet.build(p)
        val indentRules = sheet.rules
            .filter { r -> r.declarations.any { it.property == "text-indent" } }
            .map { it.selectors }
        assertEquals("读者缩进只发一条裸 p 规则", listOf(listOf("p")), indentRules)
        assertFalse(
            "UI 层纵边距零声明",
            sheet.rules.any { r -> r.declarations.any { it.property.startsWith("margin") } },
        )
    }

    @Test
    fun `unset indent emits no text-indent rule so the book keeps its own`() {
        // null = 读者没设过 ⇒ 一条 text-indent 都不发：书的 `p{text-indent}`（含悬挂缩进的
        // 负缩进）原样生效。
        val sheet = ReaderUiSheet.build(profile(firstLineIndentEm = null))
        assertFalse(
            "未设缩进时 UI 层不得发 text-indent",
            sheet.rules.any { r -> r.declarations.any { it.property == "text-indent" } },
        )
    }

    @Test
    fun `explicit zero indent clears the book indent`() {
        // 0 是读者的明确选择：必须发 `text-indent:0em`，压掉书的 2em（旧实现把 0 当「没配」，
        // 读者拖到 0 也抹不掉书的缩进，已废弃）。
        val sheet = ReaderUiSheet.build(profile(firstLineIndentEm = 0f))
        val p = declarations(profile(firstLineIndentEm = 0f), "p")
        assertEquals(mapOf("text-indent" to "0em"), p)
        assertEquals(
            "读者缩进只发一条裸 p 规则，列表的项目行由样式计算判定",
            listOf(listOf("p")),
            sheet.rules.filter { r -> r.declarations.any { it.property == "text-indent" } }.map { it.selectors },
        )
    }

    @Test
    fun `non zero indent still overrides the book`() {
        val sheet = ReaderUiSheet.build(profile(firstLineIndentEm = 2f))
        assertTrue(
            "读者配了 2em 就该压过书",
            sheet.rules.any { r -> r.selectors == listOf("p") && r.declarations.any { it.property == "text-indent" && it.value == "2em" } },
        )
    }

    @Test
    fun `hanging indent from the book survives when the reader has not configured one`() {
        // 端到端：读者没设过缩进（null）时，书里 `.hang{text-indent:-2em;margin-left:2em}` 的负缩进
        // 必须原样到达计算样式（首行左移 2em）。这是 tier 口径的判据：UI 层不发声明 ⇒ 书 author 层赢。
        val author = LightCssParser().parse("p.hang{text-indent:-2em;margin-left:2em}")
        val sheet = ReaderUiSheet.build(profile(firstLineIndentEm = null))
        val root = orilumn.reader.engine.html.HtmlTreeConverter().convert(
            "<html><body><p class=\"hang\">悬挂缩进</p></body></html>",
        )!!
        val engine = StyleComputer(18f, LightCssParser().parse(""), listOf(author), null, null, sheet)
        val map = engine.compute(root)
        val p = root.children.first()
        assertEquals("首行缩进应保留书的 -2em", -2f * 18f, map[p]?.textIndentPx ?: 0f, 0.5f)
    }

    @Test
    fun `author p margins flow through the UI tier untouched`() {
        // 书的 margin 不再被基线清零：h1+p 的 1.8em 原样到达计算样式，再由疏密乘算。
        val p = profile(firstLineIndentEm = null, bodyPx = 18f)
        val author = LightCssParser().parse("h1.tochead{margin:0.3em 0 0}p.co-summary-head{margin:1.8em 0 0.6em}")
        val sheet = ReaderUiSheet.build(p)
        val root = orilumn.reader.engine.html.HtmlTreeConverter().convert(
            "<html><body><h1 class=\"tochead\">t</h1><p class=\"co-summary-head\">s</p></body></html>",
        )!!
        val engine = StyleComputer(18f, LightCssParser().parse(""), listOf(author), null, null, sheet)
        val map = engine.compute(root)
        fun nth(tag: String, n: Int): orilumn.reader.engine.html.MarkupElement {
            val acc = ArrayList<orilumn.reader.engine.html.MarkupElement>()
            fun walk(node: orilumn.reader.engine.html.MarkupElement) {
                if (node.tag == tag) acc.add(node)
                node.children.forEach(::walk)
            }
            walk(root)
            return acc[n]
        }
        assertEquals(0f, map[nth("h1", 0)]?.margin?.bottom)
        assertEquals(1.8f * (map[nth("p", 0)]?.fontSizePx ?: 0f), map[nth("p", 0)]?.margin?.top ?: -1f, 0.5f)
    }

    @Test
    fun `fmtEm strips trailing zeros and rounds to two decimals`() {
        assertEquals("2", ReaderUiSheet.fmtEm(2f))
        assertEquals("0.9", ReaderUiSheet.fmtEm(0.9f))
        assertEquals("1.35", ReaderUiSheet.fmtEm(1.35f))
        assertEquals("0.72", ReaderUiSheet.fmtEm(0.722f))
    }

    @Test
    fun `link color is theme aware by background luminance`() {
        assertEquals("#71B8FF", profile(bgColor = 0xFF121212.toInt()).linkColorHex)
        assertEquals("#1A66CC", profile(bgColor = 0xFFF4F2EC.toInt()).linkColorHex)
    }

    @Test
    fun `empty font slots emit no font rules and follow the book`() {
        val sheet = ReaderUiSheet.build(profile())
        assertFalse(
            "空槽 = 跟随原书，UI 层不得写 font-family",
            sheet.rules.any { r -> r.declarations.any { it.property == "font-family" } },
        )
    }

    @Test
    fun `font slots route body title and code to their own domains`() {
        // 回归"无法修改字体"：三槽各自进对应域（与 fontSlotFor 同一路由）。
        val p = profile().copy(fontBody = "霞鹜文楷", fontTitle = "serif", fontCode = "Menlo")
        val sheet = ReaderUiSheet.build(p)
        // 正文槽选择器带 `:not(:has(h1..h6))` 守卫（见 ReaderUiSheet KDoc），按基名匹配。
        fun decl(selector: String): Map<String, String> =
            sheet.rules.filter {
                it.selectors.any { s -> s == selector || s.startsWith("$selector:") } &&
                    it.declarations.any { d -> d.property == "font-family" }
            }.last().declarations.associate { it.property to it.value }
        assertEquals("\"霞鹜文楷\"", decl("body")["font-family"])
        assertEquals("\"霞鹜文楷\"", decl("p")["font-family"])
        assertEquals("\"霞鹜文楷\"", decl("blockquote")["font-family"])
        assertEquals("\"serif\"", decl("h1")["font-family"])
        assertEquals("\"serif\"", decl("h6")["font-family"])
        assertEquals("\"Menlo\"", decl("pre")["font-family"])
        assertEquals("\"Menlo\"", decl("code")["font-family"])
    }

    @Test
    fun `body slot never touches heading or code when their slots are empty`() {
        // 回归"改正文连带改标题"：fontTitle/fontCode 空 → 书自己的 h1/pre 字体存活；
        // 正文 p 仍被正文槽覆盖。
        val p = profile().copy(fontBody = "霞鹜文楷")
        val ui = ReaderUiSheet.build(p)
        val author = LightCssParser().parse(
            "h1{font-family:\"标题楷\"}pre{font-family:\"Courier New\"}",
        )
        val root = orilumn.reader.engine.html.HtmlTreeConverter()
            .convert("<html><body><h1>标题</h1><p>正文</p><pre>code</pre></body></html>")!!
        val engine = StyleComputer(16f, LightCssParser().parse(""), listOf(author), null, null, ui)
        val styleMap = engine.compute(root)
        fun find(node: orilumn.reader.engine.html.MarkupElement, tag: String): orilumn.reader.engine.html.MarkupElement? {
            if (node.tag == tag) return node
            return node.children.firstNotNullOfOrNull { find(it, tag) }
        }
        assertEquals(listOf("标题楷"), styleMap[find(root, "h1")]?.fontFamilies)
        assertEquals(listOf("霞鹜文楷"), styleMap[find(root, "p")]?.fontFamilies)
        assertEquals(listOf("Courier New"), styleMap[find(root, "pre")]?.fontFamilies)
    }

    @Test
    fun `heading without its own font does not inherit the body slot`() {
        // 用户报「改正文连带改标题」：`font-family` 是继承属性，正文槽若落在 body 上会漏进
        // 没有自己字体声明的标题。正文槽的容器选择器带 `:not(:has(h1..h6))` 守卫 ⇒ 标题继续
        // 跟书的 `body` 字体（原书设置）或主题层的 h1..h6 声明，正文叶子照常走正文槽。
        val p = profile().copy(fontBody = "霞鹜文楷")
        val ui = ReaderUiSheet.build(p)
        val author = LightCssParser().parse("body{font-family:\"书正文\"}")
        val root = orilumn.reader.engine.html.HtmlTreeConverter()
            .convert("<html><body><h1>标题</h1><p>正文</p></body></html>")!!
        val engine = StyleComputer(16f, LightCssParser().parse(""), listOf(author), null, null, ui)
        val styleMap = engine.compute(root)
        fun find(tag: String): orilumn.reader.engine.html.MarkupElement {
            fun walk(node: orilumn.reader.engine.html.MarkupElement): orilumn.reader.engine.html.MarkupElement? {
                if (node.tag == tag) return node
                return node.children.firstNotNullOfOrNull(::walk)
            }
            return walk(root) ?: error("no $tag")
        }
        assertEquals("标题继续跟书的字体", listOf("书正文"), styleMap[find("h1")]?.fontFamilies)
        assertEquals("正文叶子仍走读者选的正文槽", listOf("霞鹜文楷"), styleMap[find("p")]?.fontFamilies)
    }

    @Test
    fun `non-empty slot stomps direct book rules like the pre-migration pairing`() {
        // 旧语义：槽非空即覆盖全书（resolveBodyOrSlot 有槽不看书的栈）；UI tier 高于一切作者声明。
        val p = profile().copy(fontBody = "霞鹜文楷")
        val ui = ReaderUiSheet.build(p)
        val author = LightCssParser().parse("p{font-family:\"Times New Roman\"}")
        val root = orilumn.reader.engine.html.HtmlTreeConverter()
            .convert("<html><body><p>hi</p></body></html>")!!
        val engine = StyleComputer(16f, LightCssParser().parse(""), listOf(author), null, null, ui)
        val styleMap = engine.compute(root)
        fun find(node: orilumn.reader.engine.html.MarkupElement): orilumn.reader.engine.html.MarkupElement? {
            if (node.tag == "p") return node
            return node.children.firstNotNullOfOrNull(::find)
        }
        val leaf = find(root) ?: error("no p leaf")
        assertEquals(listOf("霞鹜文楷"), styleMap[leaf]?.fontFamilies)
    }

    @Test
    fun `font slot flows through the cascade to leaf families`() {
        // 端到端：槽位 → UI 样式表 → 级联，叶子 fontFamilies 即用户所选。
        val p = profile().copy(fontBody = "霞鹜文楷")
        val ui = ReaderUiSheet.build(p)
        val root = orilumn.reader.engine.html.HtmlTreeConverter()
            .convert("<html><body><p>hi</p></body></html>")!!
        val engine = StyleComputer(16f, LightCssParser().parse(""), emptyList(), null, null, ui)
        val styleMap = engine.compute(root)
        fun find(node: orilumn.reader.engine.html.MarkupElement): orilumn.reader.engine.html.MarkupElement? {
            if (node.tag == "p") return node
            return node.children.firstNotNullOfOrNull(::find)
        }
        val leaf = find(root) ?: error("no p leaf")
        assertEquals(listOf("霞鹜文楷"), styleMap[leaf]?.fontFamilies)
    }
}