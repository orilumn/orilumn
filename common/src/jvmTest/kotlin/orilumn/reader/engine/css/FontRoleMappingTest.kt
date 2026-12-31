package orilumn.reader.engine.css

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书内楷体 / 仿宋角色映射（全局 `fontKaiti` / `fontFangsong`）：
 * - 只改书本来源（作者样式 / 内联，含 important）的族栈；
 * - 命中项前插入读者选定族，原族名留后作逐字形回退；目标族去重；
 * - 读者槽 / 主题 / UI / 自定义样式胜出的族栈不改；继承不重复展开；
 * - 通用族替换与角色映射共用同一次族栈展开。
 */
class FontRoleMappingTest {

    private fun profile(
        kaiti: String = "",
        fangsong: String = "",
        serif: String = "",
        sans: String = "",
        code: String = "",
    ) = TypographicProfile.build(
        ReaderSettings.DEFAULT.copy(
            fontKaiti = kaiti,
            fontFangsong = fangsong,
            fontSerif = serif,
            fontSans = sans,
            fontCode = code,
        ),
    )

    private fun compute(
        p: TypographicProfile,
        html: String,
        css: String,
        themeCss: String? = null,
        customCss: String? = null,
        uiCss: String? = null,
    ): Map<MarkupElement, ComputedStyle> {
        val root = HtmlTreeConverter().convert(html)!!
        val engine = StyleComputer(
            rootFontPx = 16f,
            ua = LightCssParser().parse(ReaderStylesheets.ua()),
            authorSheets = listOf(LightCssParser().parse(css)),
            theme = themeCss?.let { LightCssParser().parse(it) },
            custom = customCss?.let { LightCssParser().parse(it) },
            ui = uiCss?.let { LightCssParser().parse(it) },
            fontFamilyAliases = p.genericFontAliases,
            fontRoleAliases = p.fontRoleAliases,
        )
        return engine.compute(root)
    }

    private fun Map<MarkupElement, ComputedStyle>.byTag(tag: String): ComputedStyle =
        entries.firstOrNull { it.key.tag == tag }?.value ?: error("no <$tag>")

    @Test
    fun `empty role slots leave book stacks untouched`() {
        val st = compute(
            profile(),
            "<html><body><p>x</p></body></html>",
            "p{font-family:KaiTi,FangSong,serif}",
        ).byTag("p")
        assertEquals(listOf("KaiTi", "FangSong", "serif"), st.fontFamilies)
    }

    @Test
    fun `book kaiti is taken over with target before original fallback`() {
        val st = compute(
            profile(kaiti = "霞鹜文楷"),
            "<html><body><p>x</p></body></html>",
            "p{font-family:\"KaiTi\",\"楷体\",serif}",
        ).byTag("p")
        assertEquals(listOf("霞鹜文楷", "KaiTi", "楷体", "serif"), st.fontFamilies)
        assertEquals("霞鹜文楷", st.fontFamily)
    }

    @Test
    fun `book fangsong is taken over with target before original fallback`() {
        val st = compute(
            profile(fangsong = "方正仿宋"),
            "<html><body><p>x</p></body></html>",
            "p{font-family:\"仿宋_GB2312\",\"FangSong\",serif}",
        ).byTag("p")
        assertEquals(listOf("方正仿宋", "仿宋_GB2312", "FangSong", "serif"), st.fontFamilies)
        assertEquals("方正仿宋", st.fontFamily)
    }

    @Test
    fun `kaiti and fangsong map independently`() {
        val st = compute(
            profile(kaiti = "霞鹜文楷", fangsong = "方正仿宋"),
            "<html><body><p>x</p></body></html>",
            "p{font-family:KaiTi,FangSong,STSong,serif}",
        ).byTag("p")
        assertEquals(
            listOf("霞鹜文楷", "KaiTi", "方正仿宋", "FangSong", "STSong", "serif"),
            st.fontFamilies,
        )
    }

    @Test
    fun `target is deduped when book already lists it later`() {
        val st = compute(
            profile(kaiti = "霞鹜文楷"),
            "<html><body><p>x</p></body></html>",
            "p{font-family:KaiTi,\"霞鹜文楷\",serif}",
        ).byTag("p")
        assertEquals(listOf("霞鹜文楷", "KaiTi", "serif"), st.fontFamilies)
    }

    @Test
    fun `non role families and weight style are preserved`() {
        val st = compute(
            profile(kaiti = "霞鹜文楷"),
            "<html><body><p>x</p></body></html>",
            "p{font-family:STSong,KaiTi,serif;font-weight:700;font-style:italic}",
        ).byTag("p")
        assertEquals(listOf("STSong", "霞鹜文楷", "KaiTi", "serif"), st.fontFamilies)
        assertTrue(st.bold)
        assertTrue(st.italic)
    }

    @Test
    fun `generic aliases and role mapping compose`() {
        val st = compute(
            profile(kaiti = "霞鹜文楷", serif = "思源宋体"),
            "<html><body><p>x</p></body></html>",
            "p{font-family:KaiTi,serif}",
        ).byTag("p")
        assertEquals(listOf("霞鹜文楷", "KaiTi", "思源宋体", "serif"), st.fontFamilies)
    }

    @Test
    fun `shared target between generic alias and role mapping is inserted once`() {
        val st = compute(
            profile(kaiti = "同族", serif = "同族"),
            "<html><body><p>x</p></body></html>",
            "p{font-family:KaiTi,serif}",
        ).byTag("p")
        assertEquals(listOf("同族", "KaiTi", "serif"), st.fontFamilies)
    }

    @Test
    fun `inline style and important author declarations are book origin`() {
        val st = compute(
            profile(kaiti = "霞鹜文楷"),
            "<html><body><p style=\"font-family:KaiTi\">x</p><div>y</div></body></html>",
            "div{font-family:仿宋!important}",
        )
        assertEquals(listOf("霞鹜文楷", "KaiTi"), st.byTag("p").fontFamilies)
        // 仿宋未配槽，书内 important 也不该被改成楷体目标。
        assertEquals(listOf("仿宋"), st.byTag("div").fontFamilies)
    }

    @Test
    fun `reader ui font stack is not remapped`() {
        // 读者正文字体槽胜出（tier 44）时即使族名本身叫 KaiTi 也不做角色映射。
        val st = compute(
            profile(kaiti = "霞鹜文楷"),
            "<html><body><p>x</p></body></html>",
            "p{font-family:KaiTi}",
            uiCss = "p{font-family:\"ReaderBody\"}",
        ).byTag("p")
        assertEquals(listOf("ReaderBody"), st.fontFamilies)

        val kaiBody = compute(
            profile(kaiti = "霞鹜文楷"),
            "<html><body><p>x</p></body></html>",
            "p{font-family:KaiTi}",
            uiCss = "p{font-family:KaiTi}",
        ).byTag("p")
        assertEquals(listOf("KaiTi"), kaiBody.fontFamilies)
    }

    @Test
    fun `theme and custom stylesheet winners are not remapped`() {
        val theme = compute(
            profile(kaiti = "霞鹜文楷"),
            "<html><body><p>x</p></body></html>",
            "p{font-family:KaiTi}",
            themeCss = "p{font-family:KaiTi}",
        ).byTag("p")
        assertEquals(listOf("KaiTi"), theme.fontFamilies)

        val custom = compute(
            profile(kaiti = "霞鹜文楷"),
            "<html><body><p>x</p></body></html>",
            "p{font-family:KaiTi}",
            customCss = "p{font-family:KaiTi}",
        ).byTag("p")
        assertEquals(listOf("KaiTi"), custom.fontFamilies)
    }

    @Test
    fun `mapping is not repeated along inheritance`() {
        val m = compute(
            profile(kaiti = "霞鹜文楷"),
            "<html><body><div><p><span>x</span></p></div></body></html>",
            "body{font-family:KaiTi}",
        )
        assertEquals(listOf("霞鹜文楷", "KaiTi"), m.byTag("div").fontFamilies)
        assertEquals(listOf("霞鹜文楷", "KaiTi"), m.byTag("p").fontFamilies)
        assertEquals(listOf("霞鹜文楷", "KaiTi"), m.byTag("span").fontFamilies)
    }
}
