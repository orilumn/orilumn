package orilumn.reader.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「设置字段 → 是否进版式管线」的分类锁（用户层·跨端同规则的护栏）。
 *
 * 背景：共享面板把设置分成两类提交（排版类 `onCommitTypography` / 纯 UI `onCommitLight`，
 * 见 `ReaderSettingsPanel` KDoc 语义条约），平板按回调分流、桌面两条合流只能自己比对
 * ——比对规则即 [ReaderSettings.withoutNonLayout]。这族字段漏登记一个，症状就是
 * 「切一个纯 UI 开关触发一次本章全量重排 + 整书重排请求 + 两次落位推送」：
 * 无害但浪费（`LayoutParamKey.fromProfile` 不含这些字段 ⇒ 磁盘表不会被误删），
 * 且落位推送会撞锚页漏斗的 BUSY-DROP，看起来像「切了没生效」。
 *
 * 本锁三件事：
 *  1. 非版式族逐字段断言：单独改它，[withoutNonLayout] 必须**相等**（不触发重排）；
 *  2. 版式族逐字段断言：单独改它，[withoutNonLayout] 必须**不等**（要触发重排）；
 *  3. 完备性：从 `ReaderSettings.kt` 源码抽全部 `val` 字段名，断言它恰好被上述两族
 *     划分覆盖且无交集 —— **新增字段忘了分类即红**，这是本锁存在的唯一理由。
 *
 * ⚠ 完备性靠源码扫描（模块工作目录相对路径），字段改名时本测试与源码同改即可。
 */
class SettingsLayoutScopeTest {

    private val base = ReaderSettings()

    /** 不进版式管线（清中性值后比较相等）。 */
    private val nonLayoutFields = listOf(
        "brightness", "brightnessFollowSystem", "brightnessOffset", "eyeProtectionLevel",
        "brightnessGestureLeft", "brightnessGestureRight", "brightnessGestureTwo",
        "pageAnimationMode", "autoContinue", "pageNum", "coverStretch",
        // 审阅视图开关：只换坐标空间与投影，不改任何排版参数。
        "reviewMode",
        "showHiddenFonts",
        // 底栏按钮显隐：只改工具栏画什么，不进版式。
        "showToolbarBookmark", "showToolbarNote", "showToolbarRevision",
        "showToolbarReview", "showToolbarNight",
        // 书架/远程书库封面档位：只改网格呈现，不进阅读排版。
        "shelfCoverSize",
        "remoteCoverSize",
        // 导出内容开关族：只影响导出产物，不进阅读排版。
        "exportNotes", "exportBookSettings", "exportBookmarks", "exportRevisions", "exportRevisionsIntoText",
        // 标注色槽只改像素，不影响分页。
        "highlightColorSlots", "underlineColorSlots",
        "highlightDefaultSlot", "underlineDefaultSlot",
        // 浮动菜单记住的上次类别 / 划线线型：纯菜单偏好，不影响版面。
        "annotationLastKind", "annotationLastLineStyle",
        // 旁注框的描边 / 底色 / 文字用色：不进整书版式判定。描边 / 底色跨有无边界时嵌入字的
        // 横向内缩变（方案 §8.3），但那是章级版式（引擎按章作废，见方案 §8.4），整书判定仍须相等。
        "noteBorder", "noteBackground", "noteTextSameColor",
        // 光栅化像素开关：只改字形渲染，不改版面/分页（面板走无重排提交，靠渲染代次刷页栅格）。
        "textCoverageLut", "cffStemDarkening", "songtiHorizontalEmbolden",
        "songtiHorizontalEmboldenStrength",
        // 开书探针的只读读数：只给面板显示，不参与渲染。
        "probeIndent", "probeLineSpacing", "probeParagraphSpacing", "probeLetterSpacing",
    )

    /** 进版式管线（进 [orilumn.reader.engine.text.LayoutParamKey] 或经 profile 影响版面）。 */
    private val layoutFields = listOf(
        "lineSpacing", "firstLineIndent", "paragraphSpacing", "paragraphGap",
        "letterSpacing", "cjkLatinSpacing", "adjacentPunctSingleWidth",
        "marginTop", "marginBottom", "marginLeft", "marginRight",
        "fontBody", "fontTitle", "fontCode", "fontSerif", "fontSans", "fontKaiti", "fontFangsong", "useUserScripts",
        "fontScale", "layoutTheme", "fontSize",
        "fontWeightAnchors", "fontWeightAnchorsBySlot",
    )

    /**
     * **条件性版式字段**（批注嵌入，方案 §6.2）：嵌入关 = 纯 UI（不重排）；嵌入开 = 版式字段
     * （批注字进正文行流，字号/字族/折叠态都会改断行）。两种基线都要成立。
     */
    private val conditionalFields = listOf(
        "noteFont", "noteFontWeight", "noteFontScale", "noteCollapseAll",
    )

    /**
     * 不影响分页、但**本次不登记**进 [ReaderSettings.withoutNonLayout] 的一族：主题配色与持久化元数据。
     *
     * 它们确实只改像素不改版面（夜间/配色切换在两端都仍走排版提交 → 白跑一次本章重排，
     * 指纹不变故磁盘表不误删）。**这是刻意留下的现状**，不在本次修复范围内：
     * 摘出去要先确认阅读面配色链路（`ReaderLightMask` 盖章 + 主题探针）对无重排的假设成立。
     * 本测试锁住「它们当前仍在排版路径上」，将来要改必须连本族一起搬。
     *
     * 注意与**标注色槽**区分：后者是新建标注的墨色快照，不参与页面配色，已登记为无重排字段。
     */
    private val inertFields = listOf(
        "theme", "colorTheme", "scheme", "bgOverride", "fgOverride",
        "readingThemeOriginal", "schemaVersion",
    )

    /** 造一个「只把该字段改成明显不同的值」的实例。 */
    private fun mutate(field: String, s: ReaderSettings = base): ReaderSettings = when (field) {
        "brightness" -> s.copy(brightness = if (s.brightness == 100) 42 else 100)
        "brightnessFollowSystem" -> s.copy(brightnessFollowSystem = !s.brightnessFollowSystem)
        "brightnessOffset" -> s.copy(brightnessOffset = s.brightnessOffset + 13)
        "eyeProtectionLevel" -> s.copy(eyeProtectionLevel = if (s.eyeProtectionLevel == 0) 2 else 0)
        "brightnessGestureLeft" -> s.copy(brightnessGestureLeft = !s.brightnessGestureLeft)
        "brightnessGestureRight" -> s.copy(brightnessGestureRight = !s.brightnessGestureRight)
        "brightnessGestureTwo" -> s.copy(brightnessGestureTwo = !s.brightnessGestureTwo)
        "pageAnimationMode" -> s.copy(pageAnimationMode = if (s.pageAnimationMode == "slide") "curl" else "slide")
        "autoContinue" -> s.copy(autoContinue = !s.autoContinue)
        "pageNum" -> s.copy(pageNum = !s.pageNum)
        "coverStretch" -> s.copy(coverStretch = !s.coverStretch)
        "reviewMode" -> s.copy(reviewMode = !s.reviewMode)
        "showHiddenFonts" -> s.copy(showHiddenFonts = !s.showHiddenFonts)
        "showToolbarBookmark" -> s.copy(showToolbarBookmark = !s.showToolbarBookmark)
        "showToolbarNote" -> s.copy(showToolbarNote = !s.showToolbarNote)
        "showToolbarRevision" -> s.copy(showToolbarRevision = !s.showToolbarRevision)
        "showToolbarReview" -> s.copy(showToolbarReview = !s.showToolbarReview)
        "showToolbarNight" -> s.copy(showToolbarNight = !s.showToolbarNight)
        "highlightColorSlots" -> s.copy(highlightColorSlots = s.highlightColorSlots + 0x01020304)
        "underlineColorSlots" -> s.copy(underlineColorSlots = s.underlineColorSlots + 0x01020304)
        "highlightDefaultSlot" -> s.copy(highlightDefaultSlot = if (s.highlightDefaultSlot == 0) 1 else 0)
        "underlineDefaultSlot" -> s.copy(underlineDefaultSlot = if (s.underlineDefaultSlot == 0) 1 else 0)
        "annotationLastKind" -> s.copy(annotationLastKind = if (s.annotationLastKind == "underline") "highlight" else "underline")
        "annotationLastLineStyle" -> s.copy(annotationLastLineStyle = if (s.annotationLastLineStyle == "wavy") "straight" else "wavy")
        "noteFont" -> s.copy(noteFont = if (s.noteFont == "TestFamily") "OtherFamily" else "TestFamily")
        "noteFontWeight" -> s.copy(noteFontWeight = if (s.noteFontWeight == 700) 400 else 700)
        "noteFontScale" -> s.copy(noteFontScale = if (s.noteFontScale == 1.4f) 1.1f else 1.4f)
        "noteEmbed" -> s.copy(noteEmbed = !s.noteEmbed)
        "noteCollapseAll" -> s.copy(noteCollapseAll = !s.noteCollapseAll)
        "noteBorder" -> s.copy(noteBorder = !s.noteBorder)
        "noteBackground" -> s.copy(noteBackground = !s.noteBackground)
        "noteTextSameColor" -> s.copy(noteTextSameColor = !s.noteTextSameColor)
        "shelfCoverSize" -> s.copy(shelfCoverSize = if (s.shelfCoverSize == 50) 80 else 50)
        "remoteCoverSize" -> s.copy(remoteCoverSize = if (s.remoteCoverSize == 0) 80 else 0)
        "exportNotes" -> s.copy(exportNotes = !s.exportNotes)
        "exportBookSettings" -> s.copy(exportBookSettings = !s.exportBookSettings)
        "exportBookmarks" -> s.copy(exportBookmarks = !s.exportBookmarks)
        "exportRevisions" -> s.copy(exportRevisions = !s.exportRevisions)
        "exportRevisionsIntoText" -> s.copy(exportRevisionsIntoText = !s.exportRevisionsIntoText)
        "probeIndent" -> s.copy(probeIndent = if (s.probeIndent == null) 2.0 else null)
        "probeLineSpacing" -> s.copy(probeLineSpacing = if (s.probeLineSpacing == null) 1.7 else null)
        "probeParagraphSpacing" -> s.copy(probeParagraphSpacing = if (s.probeParagraphSpacing == null) 0.9 else null)
        "probeLetterSpacing" -> s.copy(probeLetterSpacing = if (s.probeLetterSpacing == null) 0.05 else null)
        "textCoverageLut" -> s.copy(textCoverageLut = !s.textCoverageLut)
        "cffStemDarkening" -> s.copy(cffStemDarkening = !s.cffStemDarkening)
        "songtiHorizontalEmbolden" -> s.copy(songtiHorizontalEmbolden = !s.songtiHorizontalEmbolden)
        "songtiHorizontalEmboldenStrength" -> s.copy(
            songtiHorizontalEmboldenStrength = if (s.songtiHorizontalEmboldenStrength == 1f) 1.7f else 1f,
        )

        "lineSpacing" -> s.copy(lineSpacing = (s.lineSpacing ?: 1.5) + 0.13)
        "firstLineIndent" -> s.copy(firstLineIndent = (s.firstLineIndent ?: 0.0) + 0.11)
        "paragraphSpacing" -> s.copy(paragraphSpacing = (s.paragraphSpacing ?: 0.0) + 0.17)
        "paragraphGap" -> s.copy(paragraphGap = s.paragraphGap + 0.19)
        "letterSpacing" -> s.copy(letterSpacing = (s.letterSpacing ?: 0.0) + 0.23)
        "cjkLatinSpacing" -> s.copy(cjkLatinSpacing = s.cjkLatinSpacing + 1.0)
        "adjacentPunctSingleWidth" -> s.copy(adjacentPunctSingleWidth = !s.adjacentPunctSingleWidth)
        "marginTop" -> s.copy(marginTop = s.marginTop + 7)
        "marginBottom" -> s.copy(marginBottom = s.marginBottom + 7)
        "marginLeft" -> s.copy(marginLeft = s.marginLeft + 7)
        "marginRight" -> s.copy(marginRight = s.marginRight + 7)
        "fontBody" -> s.copy(fontBody = if (s.fontBody.isEmpty()) "ZZProbe" else "")
        "fontTitle" -> s.copy(fontTitle = if (s.fontTitle.isEmpty()) "ZZProbe" else "")
        "fontCode" -> s.copy(fontCode = if (s.fontCode.isEmpty()) "ZZProbe" else "")
        "fontSerif" -> s.copy(fontSerif = if (s.fontSerif.isEmpty()) "ZZProbe" else "")
        "fontSans" -> s.copy(fontSans = if (s.fontSans.isEmpty()) "ZZProbe" else "")
        "fontKaiti" -> s.copy(fontKaiti = if (s.fontKaiti.isEmpty()) "ZZProbe" else "")
        "fontFangsong" -> s.copy(fontFangsong = if (s.fontFangsong.isEmpty()) "ZZProbe" else "")
        "useUserScripts" -> s.copy(useUserScripts = !s.useUserScripts)
        "fontScale" -> s.copy(fontScale = s.fontScale + 3.0)
        "fontSize" -> s.copy(fontSize = s.fontSize + 3)
        "layoutTheme" -> s.copy(layoutTheme = if (s.layoutTheme == "original") "modern" else "original")
        "fontWeightAnchors" -> s.copy(fontWeightAnchors = s.fontWeightAnchors + ("p" to 700))
        "fontWeightAnchorsBySlot" -> s.copy(fontWeightAnchorsBySlot = s.fontWeightAnchorsBySlot + ("body" to 700))

        "theme" -> s.copy(theme = if (s.theme == "sepia") "light" else "sepia")
        "colorTheme" -> s.copy(colorTheme = if (s.colorTheme == "system") "dark" else "system")
        "scheme" -> s.copy(scheme = if (s.scheme == "day") "night" else "day")
        "bgOverride" -> s.copy(bgOverride = if (s.bgOverride.isEmpty()) "#123456" else "")
        "fgOverride" -> s.copy(fgOverride = if (s.fgOverride == "#000000") "#fefefe" else "#000000")
        "readingThemeOriginal" -> s.copy(readingThemeOriginal = !s.readingThemeOriginal)
        "schemaVersion" -> s.copy(schemaVersion = s.schemaVersion + 1)
        else -> error("未分类字段：$field")
    }

    @Test
    fun `非版式族逐字段不触发重排`() {
        for (f in nonLayoutFields) {
            val changed = mutate(f)
            assertTrue("探针无效：$f 改成后与基线相等", changed != base)
            assertEquals(
                "纯 UI/亮度字段 [$f] 变更不得被判定为版式变化（桌面据此跳过整书重排）",
                base.withoutNonLayout(), changed.withoutNonLayout(),
            )
        }
    }

    @Test
    fun `版式族逐字段必触发重排`() {
        for (f in layoutFields) {
            val changed = mutate(f)
            assertTrue("探针无效：$f 改成后与基线相等", changed != base)
            assertFalse(
                "版式字段 [$f] 变更必须被判定为版式变化",
                base.withoutNonLayout() == changed.withoutNonLayout(),
            )
        }
    }

    @Test
    fun `批注嵌入的条件版式字段按两种基线各自成立`() {
        val embedOff = base
        val embedOn = base.copy(noteEmbed = true, noteCollapseAll = false)
        for (f in conditionalFields) {
            val offChanged = mutate(f, embedOff)
            assertTrue("探针无效：$f 改成后与基线相等", offChanged != embedOff)
            assertEquals(
                "嵌入关时 [$f] 仍是纯 UI 字段（只改覆盖层，不得触发重排）",
                embedOff.withoutNonLayout(), offChanged.withoutNonLayout(),
            )
            val onChanged = mutate(f, embedOn)
            assertTrue("探针无效（嵌入开）：$f 改成后与基线相等", onChanged != embedOn)
            assertFalse(
                "嵌入开时 [$f] 决定正文行流，变更必须被判定为版式变化",
                embedOn.withoutNonLayout() == onChanged.withoutNonLayout(),
            )
        }
        // 嵌入开关本身**始终**是版式字段（两种基线下都要重排）。
        assertFalse(
            "noteEmbed 打开必然改版面",
            base.withoutNonLayout() == base.copy(noteEmbed = true).withoutNonLayout(),
        )
        assertFalse(
            "noteEmbed 关闭必然改版面",
            embedOn.withoutNonLayout() == embedOn.copy(noteEmbed = false).withoutNonLayout(),
        )
    }

    /**
     * 批注嵌入是**章级**版式：宿主拿 [ReaderSettings.withoutNoteEmbedLayout] 相等就跳过整书重排
     * （平板 `commitSettings` / 桌面 `ReaderView` 的设置 effect）。判据必须只认这一族、且不漏别的
     * 版式项——把别的版式项也吞掉，就变成「改字号不重排」。
     */
    @Test
    fun `批注嵌入族归零后只剩其余版式项参与整书判定`() {
        val embedOn = base.copy(noteEmbed = true, noteCollapseAll = false)
        // 只动嵌入族：开/关、折叠、字体族 / 字重 / 字号 —— 整书判定必须相等（不排整书）。
        for (f in conditionalFields + "noteEmbed") {
            val changed = mutate(f, embedOn)
            assertTrue("探针无效：$f 改成后与基线相等", changed != embedOn)
            assertEquals(
                "只动 [$f] 时整书判定必须相等（章级版式，引擎按章作废）",
                embedOn.withoutNoteEmbedLayout(), changed.withoutNoteEmbedLayout(),
            )
        }
        // 其余版式字段照旧进整书判定：吞掉它们就等于「改字号/页边距不重排」。
        for (f in layoutFields) {
            val changed = mutate(f)
            assertFalse(
                "版式字段 [$f] 变更必须让整书判定不等",
                base.withoutNoteEmbedLayout() == changed.withoutNoteEmbedLayout(),
            )
        }
    }

    @Test
    fun `亮度族仍被 withoutLight 覆盖`() {
        for (f in nonLayoutFields.filter { it.startsWith("brightness") || it.startsWith("eyeProtection") }) {
            assertEquals(
                "withoutLight 窄口径仍应覆盖 [$f]",
                base.withoutLight(), mutate(f).withoutLight(),
            )
        }
    }

    @Test
    fun `主题配色族当前仍在排版路径上`() {
        for (f in inertFields) {
            assertFalse(
                "[$f] 本次刻意不登记进 withoutNonLayout（要摘出去得连同阅读面配色链路一起改）",
                base.withoutNonLayout() == mutate(f).withoutNonLayout(),
            )
        }
    }

    @Test
    fun `完备性——新增字段必须分类`() {
        val declared = declaredValFields()
        val nonLayout = nonLayoutFields.toSet()
        val layout = layoutFields.toSet()
        val inert = inertFields.toSet()
        val conditional = conditionalFields.toSet() + "noteEmbed"
        assertEquals("非版式族与版式族有交集", emptySet<String>(), nonLayout.intersect(layout))
        assertEquals("非版式族与惰性族有交集", emptySet<String>(), nonLayout.intersect(inert))
        assertEquals("版式族与惰性族有交集", emptySet<String>(), layout.intersect(inert))
        assertEquals("条件族与非版式族有交集", emptySet<String>(), conditional.intersect(nonLayout))
        assertEquals("条件族与版式族有交集", emptySet<String>(), conditional.intersect(layout))
        assertEquals("条件族与惰性族有交集", emptySet<String>(), conditional.intersect(inert))
        val unclassified = declared - nonLayout - layout - inert - conditional
        assertTrue(
            "ReaderSettings 新增字段未分类（忘记登记进 withoutNonLayout？）：$unclassified",
            unclassified.isEmpty(),
        )
        val stale = (nonLayout + layout + inert + conditional) - declared
        assertTrue("分类表里有已不存在的字段：$stale", stale.isEmpty())
    }

    /** 从 `ReaderSettings.kt` 源码抽 `val xxx:` 字段名（跳过 companion/局部声明）。 */
    private fun declaredValFields(): Set<String> {
        val file = File("src/commonMain/kotlin/orilumn/reader/data/settings/ReaderSettings.kt")
        assertTrue("找不到 ${file.absolutePath}（测试工作目录应为 :common 模块目录）", file.exists())
        val head = file.readText().substringBefore("companion object")
        return Regex("""^\s{4}val\s+([A-Za-z][A-Za-z0-9_]*)\s*:""", RegexOption.MULTILINE)
            .findAll(head).map { it.groupValues[1] }.toSet()
    }
}