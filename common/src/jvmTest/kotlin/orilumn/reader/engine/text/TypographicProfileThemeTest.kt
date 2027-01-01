package orilumn.reader.engine.text

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.data.settings.onlyGlobal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 排版主题 (layoutTheme) 的新语义（`docs/设置模型整改计划.md` §3.5）：
 * 切模式按目标模式**重置本书的排版参数**（字号、字体、行距、字距、段距、缩进），四向页边距
 * 属于读者几何，任何模式互切（含切到原书）都原样保留；全局项（亮度 / 笔记族 / 三个全局字体槽）
 * 不动；阅读主题只在切回原书时回到原书（读者上一次选的颜色原样保留给具体主题）。再次点击当前模式是无操作。
 * 字体与缩进等基线由主题层样式表（tier 42）或书提供，读者层只写该模式确实要覆盖的可调值。
 */
class TypographicProfileThemeTest {

    @Test
    fun `traditional preset writes zero density and serif body font without pinning indent`() {
        val d = ReaderSettings.DEFAULT
        val s = TypographicProfile.withLayoutTheme(d, "traditional")
        assertEquals("traditional", s.layoutTheme)
        // 2em 缩进由 traditional.css（tier 42）提供，读者层不再钉一个显式值。
        assertEquals(d.firstLineIndent, s.firstLineIndent)
        // 行距是滑块项 ⇒ 主题预设写成本书显式值（传统 1.5），由 UI 层发行高声明。
        assertEquals(TypographicProfile.TRADITIONAL_LINE_SPACING, s.lineSpacing!!, 1e-9)
        assertEquals(0.0, s.paragraphSpacing!!, 1e-9)
        assertEquals(100.0, s.paragraphGap, 1e-9)
        // 字族一律不写：正文字体由 traditional.css 的 body/h1..h6 提供，读者层不钉显式值。
        assertEquals("", s.fontBody)
        assertEquals("", s.fontTitle)
    }

    @Test
    fun `modern preset writes no indent full density and sans-serif body font`() {
        val d = ReaderSettings.DEFAULT
        val s = TypographicProfile.withLayoutTheme(d, "modern")
        assertEquals("modern", s.layoutTheme)
        assertEquals(d.firstLineIndent, s.firstLineIndent)
        // 现代主题默认行距 1.4、段间距 1.0（显式值，滑块即生效值，不用 null 表示「不改变」）。
        assertEquals(TypographicProfile.MODERN_LINE_SPACING, s.lineSpacing!!, 1e-9)
        assertEquals(TypographicProfile.MODERN_PARAGRAPH_SPACING, s.paragraphSpacing!!, 1e-9)
        assertEquals(100.0, s.paragraphGap, 1e-9)
        assertEquals("", s.fontBody)
        assertEquals("", s.fontTitle)
    }

    @Test
    fun `original preset falls back to reader defaults and clears the body font slot`() {
        val d = ReaderSettings.DEFAULT
        val s = TypographicProfile.withLayoutTheme(d, "original")
        assertEquals("original", s.layoutTheme)
        assertEquals(d.firstLineIndent, s.firstLineIndent)
        assertEquals(d.paragraphSpacing, s.paragraphSpacing)
        assertEquals(d.paragraphGap, s.paragraphGap, 1e-9)
        assertEquals("", s.fontBody)
    }

    @Test
    fun `theme switch resets typography but keeps page margins`() {
        val dirty = ReaderSettings.DEFAULT.copy(
            layoutTheme = "original",
            fontSize = 22, fontScale = 40.0,
            fontBody = "屏显臻宋", fontTitle = "霞鹜文楷",
            fontWeightAnchors = mapOf("屏显臻宋" to 500),
            fontWeightAnchorsBySlot = mapOf("fontTitle|霞鹜文楷" to 700),
            lineSpacing = 1.8, paragraphSpacing = 1.5, paragraphGap = 20.0,
            letterSpacing = 3.0, cjkLatinSpacing = 60.0, firstLineIndent = 3.0,
            marginTop = 180, marginBottom = 140, marginLeft = 120, marginRight = 110,
            fontSerif = "GlobalSerif", fontSans = "GlobalSans", fontCode = "GlobalMono",
            fontKaiti = "GlobalKaiti", fontFangsong = "GlobalFangsong",
        )
        val base = ReaderSettings.DEFAULT
        val modern = TypographicProfile.withLayoutTheme(dirty, "modern")
        assertEquals("modern", modern.layoutTheme)
        // 字体：正文 / 标题与它们的按槽字重全部回该模式默认。
        assertEquals("", modern.fontBody)
        assertEquals("", modern.fontTitle)
        assertEquals(base.fontWeightAnchors, modern.fontWeightAnchors)
        assertEquals(base.fontWeightAnchorsBySlot, modern.fontWeightAnchorsBySlot)
        // 字号、间距与文字页全部重置；页边距是读者几何，保持原值。
        assertEquals(base.fontSize, modern.fontSize)
        assertEquals(base.fontScale, modern.fontScale, 1e-9)
        assertEquals(TypographicProfile.MODERN_LINE_SPACING, modern.lineSpacing!!, 1e-9)
        assertEquals(TypographicProfile.MODERN_PARAGRAPH_SPACING, modern.paragraphSpacing!!, 1e-9)
        assertEquals(base.paragraphGap, modern.paragraphGap, 1e-9)
        assertEquals(base.firstLineIndent, modern.firstLineIndent)
        assertEquals(base.letterSpacing, modern.letterSpacing)
        assertEquals(base.cjkLatinSpacing, modern.cjkLatinSpacing, 1e-9)
        assertEquals(dirty.marginTop, modern.marginTop)
        assertEquals(dirty.marginBottom, modern.marginBottom)
        assertEquals(dirty.marginLeft, modern.marginLeft)
        assertEquals(dirty.marginRight, modern.marginRight)
        // 全局字体槽保持原样。
        assertEquals("GlobalSerif", modern.fontSerif)
        assertEquals("GlobalSans", modern.fontSans)
        assertEquals("GlobalMono", modern.fontCode)
        assertEquals("GlobalKaiti", modern.fontKaiti)
        assertEquals("GlobalFangsong", modern.fontFangsong)

        val traditional = TypographicProfile.withLayoutTheme(dirty, "traditional")
        assertEquals(TypographicProfile.TRADITIONAL_LINE_SPACING, traditional.lineSpacing!!, 1e-9)
        assertEquals(0.0, traditional.paragraphSpacing!!, 1e-9)
        assertEquals(base.paragraphGap, traditional.paragraphGap, 1e-9)
        assertEquals("", traditional.fontBody)
        assertEquals("", traditional.fontTitle)
    }

    @Test
    fun `original mode also keeps page margins`() {
        val dirty = ReaderSettings.DEFAULT.copy(
            layoutTheme = "modern",
            fontSize = 22, fontScale = 40.0,
            fontBody = "屏显臻宋", fontTitle = "霞鹜文楷",
            fontWeightAnchors = mapOf("屏显臻宋" to 500),
            fontWeightAnchorsBySlot = mapOf("fontTitle|霞鹜文楷" to 700),
            lineSpacing = 1.8, paragraphSpacing = 1.5, paragraphGap = 20.0,
            letterSpacing = 3.0, cjkLatinSpacing = 60.0, firstLineIndent = 3.0,
            marginTop = 180, marginBottom = 140, marginLeft = 120, marginRight = 110,
        )
        val base = ReaderSettings.DEFAULT
        val s = TypographicProfile.withLayoutTheme(dirty, "original")
        assertEquals("original", s.layoutTheme)
        assertEquals("", s.fontBody)
        assertEquals("", s.fontTitle)
        assertEquals(base.fontWeightAnchors, s.fontWeightAnchors)
        assertEquals(base.fontWeightAnchorsBySlot, s.fontWeightAnchorsBySlot)
        assertEquals(base.fontSize, s.fontSize)
        assertEquals(base.fontScale, s.fontScale, 1e-9)
        assertEquals(base.lineSpacing, s.lineSpacing)
        assertEquals(base.paragraphSpacing, s.paragraphSpacing)
        assertEquals(base.paragraphGap, s.paragraphGap, 1e-9)
        assertEquals(base.firstLineIndent, s.firstLineIndent)
        assertEquals(base.letterSpacing, s.letterSpacing)
        assertEquals(base.cjkLatinSpacing, s.cjkLatinSpacing, 1e-9)
        assertEquals(dirty.marginTop, s.marginTop)
        assertEquals(dirty.marginBottom, s.marginBottom)
        assertEquals(dirty.marginLeft, s.marginLeft)
        assertEquals(dirty.marginRight, s.marginRight)
    }

    @Test
    fun `page margins stay unchanged for every theme switch`() {
        val dirty = ReaderSettings.DEFAULT.copy(
            layoutTheme = "modern",
            marginTop = 170, marginBottom = 130, marginLeft = 115, marginRight = 105,
        )
        for (target in listOf("original", "modern", "traditional")) {
            val s = TypographicProfile.withLayoutTheme(dirty, target)
            assertEquals("[$target] 上边距不变", dirty.marginTop, s.marginTop)
            assertEquals("[$target] 下边距不变", dirty.marginBottom, s.marginBottom)
            assertEquals("[$target] 左边距不变", dirty.marginLeft, s.marginLeft)
            assertEquals("[$target] 右边距不变", dirty.marginRight, s.marginRight)
        }
        // 默认边距也一样：切主题后仍等于预设，不会被回退成别的几何。
        val defaults = TypographicProfile.withLayoutTheme(ReaderSettings.DEFAULT, "original")
        assertEquals(ReaderSettings.DEFAULT.marginTop, defaults.marginTop)
        assertEquals(ReaderSettings.DEFAULT.marginBottom, defaults.marginBottom)
        assertEquals(ReaderSettings.DEFAULT.marginLeft, defaults.marginLeft)
        assertEquals(ReaderSettings.DEFAULT.marginRight, defaults.marginRight)
    }

    @Test
    fun `clicking the current mode is a no-op`() {
        val dirty = ReaderSettings.DEFAULT.copy(
            layoutTheme = "traditional",
            fontSize = 24, fontBody = "屏显臻宋", lineSpacing = 2.0,
            paragraphSpacing = 1.2, letterSpacing = 12.0, firstLineIndent = 2.0,
            marginTop = 150,
        )
        for (theme in listOf("original", "modern", "traditional")) {
            val current = dirty.copy(layoutTheme = theme)
            val s = TypographicProfile.withLayoutTheme(current, theme)
            assertTrue("[$theme] 再次点击当前模式必须原样返回", s === current)
        }
    }

    @Test
    fun `theme defaults reach the profile as explicit line spacing`() {
        val modern = TypographicProfile.build(
            TypographicProfile.withLayoutTheme(ReaderSettings.DEFAULT, "modern"),
        )
        assertEquals(1.4f, modern.lineSpacing!!, 1e-9f)
        // 现代段间距显式 1.0（与主题层 p,li{margin:1em 0} 同值），滑块不再显示 0。
        assertEquals(1.0f, modern.paragraphSpacingEm!!, 1e-9f)
        val traditional = TypographicProfile.build(
            TypographicProfile.withLayoutTheme(ReaderSettings.DEFAULT, "traditional"),
        )
        assertEquals(1.5f, traditional.lineSpacing!!, 1e-9f)
        assertEquals(0.0f, traditional.paragraphSpacingEm!!, 1e-9f)
        // 原书设置回到「不声明」，书自己的行高生效。
        assertTrue(
            TypographicProfile.build(
                TypographicProfile.withLayoutTheme(ReaderSettings.DEFAULT, "original"),
            ).lineSpacing == null,
        )
    }

    @Test
    fun `build passes stored values through - slider is the truth in a theme`() {
        val p = TypographicProfile.build(
            ReaderSettings.DEFAULT.copy(
                layoutTheme = "traditional", firstLineIndent = 5.0, paragraphSpacing = 1.5,
            ),
        )
        assertEquals(5f, p.firstLineIndentEm)
        assertEquals(1.5f, p.paragraphSpacingEm!!, 1e-9f)
        assertTrue(p.useOriginalStyle.not())
        assertEquals("traditional", p.layoutTheme)
    }

    @Test
    fun `theme switch never touches global fields`() {
        // 切排版风格只影响本书排版：亮度/笔记族/开关一律不许被 withLayoutTheme 改动。
        // 阅读主题的唯一联动是切回「原书」时回到原书（书的整体配色要跟着回来），
        // 这是产品定口；切现代 / 传统一律不碰阅读主题，读者上一次选的颜色原样保留给具体主题。
        val dirty = ReaderSettings.DEFAULT.copy(
            layoutTheme = "modern",
            brightness = 42, scheme = "night", bgOverride = "#123456", fgOverride = "#eeeeee",
            readingThemeOriginal = false,
            noteFont = "NoteFace", noteFontScale = 1.4f, pageNum = true, autoContinue = false,
            highlightColorSlots = listOf(0xFF102030.toInt()), annotationLastKind = "underline",
            showHiddenFonts = true,
            // 代码槽 + 通用族替换（衬线/无衬线）也是全局项：切主题一律不碰。
            fontCode = "Mono", fontSerif = "ReaderSerif", fontSans = "ReaderSans",
            fontKaiti = "ReaderKaiti", fontFangsong = "ReaderFangsong",
            textCoverageLut = false, cffStemDarkening = true,
            songtiHorizontalEmbolden = true, songtiHorizontalEmboldenStrength = 1.5f,
        )
        for (theme in listOf("modern", "traditional")) {
            val s = TypographicProfile.withLayoutTheme(dirty, theme)
            assertEquals("主题 [$theme] 不得改全局项", dirty.onlyGlobal(), s.onlyGlobal())
        }
        // 切回原书：只有阅读主题开关被置真，颜色 / 亮度 / 笔记族等仍原样。
        val backToOriginal = TypographicProfile.withLayoutTheme(dirty, "original")
        assertEquals(true, backToOriginal.readingThemeOriginal)
        assertEquals(dirty.copy(readingThemeOriginal = true).onlyGlobal(), backToOriginal.onlyGlobal())
        assertEquals("#123456", backToOriginal.bgOverride)
        assertEquals("#eeeeee", backToOriginal.fgOverride)
    }

    @Test
    fun `original reading theme ignores reader color slots`() {
        // 原书只听书：读者上一次选的颜色（色彩槽）不参与 —— 书没写就白底黑字，
        // 不会因为先切过「象牙白 / 夜间」再切回原书而带着那个主题的颜色。
        val p = TypographicProfile.build(
            ReaderSettings.DEFAULT.copy(bgOverride = "#fffbf0", fgOverride = "#222222"),
        )
        assertTrue("原书默认听书的整页底色", p.useBookPageColor)
        assertEquals("书没写底色 ⇒ 白纸", 0xFFFFFFFF.toInt(), p.bgColor)
        assertEquals("书没写文字色 ⇒ 纯黑", 0xFF000000.toInt(), p.fgColor)
    }

    @Test
    fun `explicit reading theme uses the reader color slots`() {
        val p = TypographicProfile.build(
            ReaderSettings.DEFAULT.copy(
                bgOverride = "#fffbf0", fgOverride = "#222222", readingThemeOriginal = false,
            ),
        )
        assertFalse("具体阅读主题不得听书的整页底色", p.useBookPageColor)
        assertEquals(0xFFFFFBF0.toInt(), p.bgColor)
        assertEquals(0xFF222222.toInt(), p.fgColor)
        // 色彩槽为空时同样落到白底黑字。
        val bare = TypographicProfile.build(ReaderSettings.DEFAULT.copy(readingThemeOriginal = false))
        assertEquals(0xFFFFFFFF.toInt(), bare.bgColor)
        assertEquals(0xFF000000.toInt(), bare.fgColor)
    }

    @Test
    fun `original reading theme in night mode derives from white paper and black ink`() {
        val p = TypographicProfile.build(ReaderSettings.DEFAULT.copy(scheme = "night"))
        assertFalse("夜间不画书的亮色底", p.useBookPageColor)
        assertTrue("夜间原书仍须是暗底", TypographicProfile.isDarkBackground(p.bgColor))
        assertEquals("黑墨在夜间推导成纯白", 0xFFFFFFFF.toInt(), p.fgColor)
    }

    @Test
    fun `explicit reading theme stops listening to the book page color`() {
        val p = TypographicProfile.build(
            ReaderSettings.DEFAULT.copy(bgOverride = "#ffffff", readingThemeOriginal = false),
        )
        assertFalse("具体阅读主题不得听书的整页底色", p.useBookPageColor)
    }

    @Test
    fun `theme switch clears reader body and title fonts in every mode`() {
        // 切模式按目标模式重置字体：读者此前给本书挑的正文 / 标题字体也要让位。
        val dirty = ReaderSettings.DEFAULT.copy(
            layoutTheme = "original", fontBody = "屏显臻宋", fontTitle = "霞鹜文楷",
        )
        for (theme in listOf("modern", "traditional", "original")) {
            val current = if (theme == "original") dirty.copy(layoutTheme = "modern") else dirty
            val s = TypographicProfile.withLayoutTheme(current, theme)
            assertEquals("[$theme] 正文字体必须重置", "", s.fontBody)
            assertEquals("[$theme] 标题字体必须重置", "", s.fontTitle)
        }
    }

    @Test
    fun `themes differ from original by useOriginalStyle`() {
        assertTrue(TypographicProfile.build(ReaderSettings.DEFAULT).useOriginalStyle)
        assertFalse(TypographicProfile.build(ReaderSettings.DEFAULT.copy(layoutTheme = "modern")).useOriginalStyle)
        assertFalse(TypographicProfile.build(ReaderSettings.DEFAULT.copy(layoutTheme = "traditional")).useOriginalStyle)
    }

    @Test
    fun `leading full-width space is ignored only outside original`() {
        // 原书：手打的段首全角空格就是书的缩进，必须保留。
        assertFalse(TypographicProfile.build(ReaderSettings.DEFAULT).ignoreLeadingFullWidthSpace)
        // 现代 / 传统：缩进只由 CSS text-indent 决定，手打空格不叠加。
        assertTrue(
            TypographicProfile.build(ReaderSettings.DEFAULT.copy(layoutTheme = "modern"))
                .ignoreLeadingFullWidthSpace,
        )
        assertTrue(
            TypographicProfile.build(ReaderSettings.DEFAULT.copy(layoutTheme = "traditional"))
                .ignoreLeadingFullWidthSpace,
        )
    }

    @Test
    fun `book page color follows the reading theme, not the layout theme`() {
        // 阅读主题 = 原书（默认、白天）⇒ 听书的 body 底色。
        assertTrue(TypographicProfile.build(ReaderSettings.DEFAULT).useBookPageColor)
        // 与排版主题无关：现代 / 传统下阅读主题仍是原书，就仍听书。
        assertTrue(TypographicProfile.build(ReaderSettings.DEFAULT.copy(layoutTheme = "modern")).useBookPageColor)
        assertTrue(TypographicProfile.build(ReaderSettings.DEFAULT.copy(layoutTheme = "traditional")).useBookPageColor)
        // 读者选了具体阅读主题 ⇒ 页面底色归阅读主题，书底色不画。
        assertFalse(
            TypographicProfile.build(
                ReaderSettings.DEFAULT.copy(bgOverride = "#ffffff", readingThemeOriginal = false),
            ).useBookPageColor,
        )
        // 夜间是显式选择 ⇒ 即使是原书也不画书的亮色底。
        assertFalse(TypographicProfile.build(ReaderSettings.DEFAULT.copy(scheme = "night")).useBookPageColor)
    }

    @Test
    fun `original preset clears book-local typography overrides without touching margins`() {
        val dirty = ReaderSettings.DEFAULT.copy(
            layoutTheme = "modern",
            fontSize = 22, fontScale = 40.0,
            fontBody = "屏显臻宋", fontTitle = "屏显臻宋",
            lineSpacing = 1.9, paragraphSpacing = 2.0, paragraphGap = 20.0, letterSpacing = 80.0,
            cjkLatinSpacing = 60.0, firstLineIndent = 3.0,
            marginTop = 180, marginBottom = 140, marginLeft = 120, marginRight = 110,
            fontCode = "mono",
        )
        val d = ReaderSettings.DEFAULT
        val s = TypographicProfile.withLayoutTheme(dirty, "original")
        assertEquals("original", s.layoutTheme)
        assertEquals("", s.fontBody)
        assertEquals("", s.fontTitle)
        // 代码字体已是纯全局项：切「原书设置」只清本书覆盖，不碰全局偏好。
        assertEquals("mono", s.fontCode)
        assertEquals(d.fontSize, s.fontSize)
        assertEquals(d.fontScale, s.fontScale, 1e-9)
        assertEquals(d.lineSpacing, s.lineSpacing)
        assertEquals(d.paragraphSpacing, s.paragraphSpacing)
        assertEquals(d.paragraphGap, s.paragraphGap, 1e-9)
        assertEquals(d.letterSpacing, s.letterSpacing)
        assertEquals(d.cjkLatinSpacing, s.cjkLatinSpacing, 1e-9)
        // 首行缩进回到「不声明」，本书重新完全听书（含悬挂缩进）。
        assertEquals(d.firstLineIndent, s.firstLineIndent)
        // 页边距是读者几何：保留读者已调过的值。
        assertEquals(dirty.marginTop, s.marginTop)
        assertEquals(dirty.marginBottom, s.marginBottom)
        assertEquals(dirty.marginLeft, s.marginLeft)
        assertEquals(dirty.marginRight, s.marginRight)
    }

    @Test
    fun `build passes stored ui values through in every mode including original`() {
        // 用户永远最高优先级: UI 设置层始终生效, 即使 原书设置 模式下也不被引擎归零.
        val p = TypographicProfile.build(
            ReaderSettings.DEFAULT.copy(
                layoutTheme = "original", fontScale = 50.0, fontSize = 20,
                fontBody = "屏显臻宋", paragraphSpacing = 2.0, letterSpacing = 50.0,
            ),
        )
        assertTrue(p.useOriginalStyle)
        assertEquals(20f, p.bodyPx)
        assertEquals("屏显臻宋", p.fontBody)
        assertEquals(2f, p.paragraphSpacingEm!!, 1e-9f)
        assertEquals(0.1f, p.letterSpacingEm!!, 1e-9f)
    }
}