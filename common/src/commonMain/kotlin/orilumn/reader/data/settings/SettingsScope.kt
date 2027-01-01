package orilumn.reader.data.settings

/**
 * 设置字段归属的**唯一来源**（用户层·纯数据，无平台代码）。
 *
 * 两级模型（2026-10-29 定口，见 `docs/设置模型整改计划.md`）：
 * - **全局**（`settings/reader.json`，唯一全局区）：与某本书无关的阅读环境与读者印记
 *   —— 亮度族、阅读主题（`scheme`/`bgOverride`/`fgOverride`/`readingThemeOriginal`）、笔记族（色槽/默认格/
 *   上次类别线型/批注字体字号）、续读开关、页码开关、字体列表隐藏过滤、
 *   字体（代码槽 + 衬线/无衬线通用族及其字重）、持久化元数据；
 * - **私有**（`settings/books/{bookId}.json`，一本书一份）：读者能针对一本书配的一切
 *   —— 字号/行距/字距/段距/页边距/正文字体/标题字体及其字重/排版主题/翻页开关/首行缩进。
 *
 * 两条铁律：
 * 1. **私有项永不写全局**。全局文件里出现私有键 = 旧档残留，`load()` 时被 [onlyGlobal] 抹回预设；
 * 2. **全局项永不写本书**。本书文件里出现全局键 = 旧档残留，`BookSettings.fromJson` 读不到（无字段）。
 *
 * 本表由 `SettingsPersistenceScopeTest` 用源码扫描锁死：`ReaderSettings` 的每个字段必须
 * **恰好**落在 [GLOBAL] / [PRIVATE] / [SESSION_ONLY] 之一，新增字段忘登记即红。
 *
 * @see PerBookSettings 读（合成生效值）与写（两侧独立落盘）
 */
object SettingsScope {

    /** 全局区字段（只写 `reader.json`）。 */
    val GLOBAL: Set<String> = setOf(
        // 旧档遗留的主题名（新语义用 scheme + bgOverride，见 ReaderSettings.fromJson）。
        "theme",
        // 界面配色主题（书架 / 工具栏 / 面板，不影响阅读页正文背景）。
        "colorTheme",
        // 书架网格封面尺寸（读者相对档位，实际宽度按设备类别换算）。
        "shelfCoverSize",
        // 远程书库封面尺寸（独立档位，与书架互不影响）。
        "remoteCoverSize",
        // 导出/下载书籍时是否把笔记/设置/书签/修订写进书内附件（只影响产物，不碰书库原件）。
        "exportNotes", "exportBookSettings", "exportBookmarks", "exportRevisions", "exportRevisionsIntoText",
        // 阅读主题：白天/夜间，背景与墨色覆盖；「原书」开关（底色听书 / 用读者色兜底）。
        "scheme", "bgOverride", "fgOverride", "readingThemeOriginal",
        // 亮度族：物理背光 / 遮罩 / 手势，与书无关。
        "brightness", "brightnessFollowSystem", "brightnessOffset", "eyeProtectionLevel",
        "brightnessGestureLeft", "brightnessGestureRight", "brightnessGestureTwo",
        // 开关：启动时继续阅读、显示页码（页码尚无渲染实现，只改归属）。
        "autoContinue", "pageNum",
        // 底栏按钮显隐（设置 → 工具栏）：读者偏好，与书无关。
        "showToolbarBookmark", "showToolbarNote", "showToolbarRevision",
        "showToolbarReview", "showToolbarNight",
        // 字体管理列表的隐藏/显示过滤（与书无关，换书不复位）。
        "showHiddenFonts",
        // 笔记族：色槽、新建默认格、浮动菜单上次类别/线型、批注字体/字重与字号。
        "highlightColorSlots", "underlineColorSlots",
        "highlightDefaultSlot", "underlineDefaultSlot",
        "annotationLastKind", "annotationLastLineStyle",
        "noteFont", "noteFontWeight", "noteFontScale",
        // 字体：代码槽 + 通用族（衬线 / 无衬线）替换 + 书内楷体/仿宋角色映射（全局）。
        // 全局槽只挑字族，字重由排版主题按角色决定；正文 / 标题两槽仍按书私有，见 [PRIVATE]。
        "fontCode", "fontSerif", "fontSans", "fontKaiti", "fontFangsong",
        // 渲染层像素开关：文字覆盖率 LUT（默认开）、OTF/CFF 笔画增强（默认开、需重启）、
        // 宋体横画增强（实验，默认关）及其幅度。全局读者偏好（换书沿用），不进版式字段（不参与分页键）。
        "textCoverageLut", "cffStemDarkening", "songtiHorizontalEmbolden", "songtiHorizontalEmboldenStrength",
        // 旁注画法（折叠 / 描边 / 底色 / 文字用色）：只改覆盖层怎么画（嵌入激活时折叠态进版式）。
        // 批注嵌入开关本身是全局读者偏好（换书沿用）；是否进版式见 `withoutNonLayout`。
        "noteEmbed", "noteCollapseAll", "noteBorder", "noteBackground", "noteTextSameColor",
        // 持久化元数据（只增不改，见 ReaderSettings.schemaVersion KDoc）。
        "schemaVersion",
    )

    /** 本书私有字段（只写 `books/{bookId}.json`）。 */
    val PRIVATE: Set<String> = setOf(
        // 排版主题：原书 / 现代 / 传统。
        "layoutTheme",
        // 字号与字号槽。
        "fontSize", "fontScale",
        // 行距（`null` = 没配 = 不声明，书自己的行高生效）。
        "lineSpacing",
        // 首行缩进（`null` = 没配 = 不声明；`0` = 明确不缩进；N = N em）。
        "firstLineIndent",
        // 段间距 / 疏密 / 字距 / 混排字距。
        "paragraphSpacing", "paragraphGap", "letterSpacing", "cjkLatinSpacing", "adjacentPunctSingleWidth",
        // 页边距四向。
        "marginTop", "marginBottom", "marginLeft", "marginRight",
        // 字体族两槽与正文 / 标题的按槽字重锚点（按书私有；全局字体槽见 GLOBAL，只挑字族）。
        "fontBody", "fontTitle",
        "fontWeightAnchors", "fontWeightAnchorsBySlot",
        // 用户自定义样式表开关（当前无消费者，保留字段）。
        "useUserScripts",
        // 翻页模式与封面拉伸。
        "pageAnimationMode", "coverStretch",
        // 审阅视图开着没有（本书私有）：审阅是查看模式，跟着这本书的修订看，换书不沿用。
        "reviewMode",
    )

    /** 只存在于本次会话的读数（不落盘、不是设置项）：面板打开时量出的原书缩进/行高/段距/字距。 */
    val SESSION_ONLY: Set<String> = setOf("probeIndent", "probeLineSpacing", "probeParagraphSpacing", "probeLetterSpacing")
}

/**
 * 把一次**原书读数**（`BookDocumentController.bookStyleReadings` 的结果）合进面板状态。
 *
 * 四个读数必须**一起**合：段间距与字间距的 `null` 语义是「听书」，面板靠读数显示书的真实值；
 * 漏掉任何一个，该滑块就退回 0（读者看到的「书里有段距、滑块却是 0」，一拖到 0 反而把段距
 * 真的压成 0）。此前两个宿主各自手写 `copy(...)` 只合了前两项，故收口到这里，别再逐项抄。
 *
 * 只覆盖 [SESSION_ONLY] 这四个字段，读者已经拖过的显式值一概不动。
 */
fun ReaderSettings.withStyleProbesFrom(measured: ReaderSettings): ReaderSettings = copy(
    probeIndent = measured.probeIndent,
    probeLineSpacing = measured.probeLineSpacing,
    probeParagraphSpacing = measured.probeParagraphSpacing,
    probeLetterSpacing = measured.probeLetterSpacing,
)

/**
 * 把一份**生效值**收敛成「全局项保留、私有项回预设」——`ReaderSettingsStore` 读写都走它，
 * 全局文件里从此不会出现私有键（旧档残留读进来即被抹掉）。
 */
fun ReaderSettings.onlyGlobal(): ReaderSettings {
    val d = ReaderSettings.DEFAULT
    return copy(
        fontSize = d.fontSize,
        fontScale = d.fontScale,
        lineSpacing = d.lineSpacing,
        firstLineIndent = d.firstLineIndent,
        probeIndent = null,
        probeLineSpacing = null,
        probeParagraphSpacing = null,
        probeLetterSpacing = null,
        paragraphSpacing = d.paragraphSpacing,
        paragraphGap = d.paragraphGap,
        letterSpacing = d.letterSpacing,
        cjkLatinSpacing = d.cjkLatinSpacing,
        adjacentPunctSingleWidth = d.adjacentPunctSingleWidth,
        marginTop = d.marginTop,
        marginBottom = d.marginBottom,
        marginLeft = d.marginLeft,
        marginRight = d.marginRight,
        fontBody = d.fontBody,
        fontTitle = d.fontTitle,
        // 代码槽、通用族（衬线/无衬线）与楷体/仿宋映射已是全局项：只抹掉按书私有的正文/标题两槽。
        useUserScripts = d.useUserScripts,
        pageAnimationMode = d.pageAnimationMode,
        coverStretch = d.coverStretch,
        layoutTheme = d.layoutTheme,
        fontWeightAnchors = d.fontWeightAnchors,
        fontWeightAnchorsBySlot = d.fontWeightAnchorsBySlot,
    )
}

/**
 * 把 [next] 里的**全局项**写回本份全局记忆，私有项一概不动。
 *
 * `PerBookSettings.persist` 用它算「全局侧要不要落盘」：私有项再多也只影响本书，
 * 不会顺带把别的书的环境改掉。
 */
fun ReaderSettings.withGlobalFrom(next: ReaderSettings): ReaderSettings = copy(
    theme = next.theme,
    colorTheme = next.colorTheme,
    scheme = next.scheme,
    bgOverride = next.bgOverride,
    fgOverride = next.fgOverride,
    readingThemeOriginal = next.readingThemeOriginal,
    brightness = next.brightness,
    brightnessFollowSystem = next.brightnessFollowSystem,
    brightnessOffset = next.brightnessOffset,
    eyeProtectionLevel = next.eyeProtectionLevel,
    brightnessGestureLeft = next.brightnessGestureLeft,
    brightnessGestureRight = next.brightnessGestureRight,
    brightnessGestureTwo = next.brightnessGestureTwo,
    autoContinue = next.autoContinue,
    pageNum = next.pageNum,
    showToolbarBookmark = next.showToolbarBookmark,
    showToolbarNote = next.showToolbarNote,
    showToolbarRevision = next.showToolbarRevision,
    showToolbarReview = next.showToolbarReview,
    showToolbarNight = next.showToolbarNight,
    showHiddenFonts = next.showHiddenFonts,
    highlightColorSlots = next.highlightColorSlots,
    underlineColorSlots = next.underlineColorSlots,
    highlightDefaultSlot = next.highlightDefaultSlot,
    underlineDefaultSlot = next.underlineDefaultSlot,
    annotationLastKind = next.annotationLastKind,
    annotationLastLineStyle = next.annotationLastLineStyle,
    noteFont = next.noteFont,
    noteFontWeight = next.noteFontWeight,
    noteFontScale = next.noteFontScale,
    // 字体：代码槽 + 通用族替换 + 楷体/仿宋角色映射（纯全局）。
    fontCode = next.fontCode,
    fontSerif = next.fontSerif,
    fontSans = next.fontSans,
    fontKaiti = next.fontKaiti,
    fontFangsong = next.fontFangsong,
    textCoverageLut = next.textCoverageLut,
    cffStemDarkening = next.cffStemDarkening,
    songtiHorizontalEmbolden = next.songtiHorizontalEmbolden,
    songtiHorizontalEmboldenStrength = next.songtiHorizontalEmboldenStrength,
    noteEmbed = next.noteEmbed,
    noteCollapseAll = next.noteCollapseAll,
    noteBorder = next.noteBorder,
    noteBackground = next.noteBackground,
    noteTextSameColor = next.noteTextSameColor,
    shelfCoverSize = next.shelfCoverSize,
    remoteCoverSize = next.remoteCoverSize,
    exportNotes = next.exportNotes,
    exportBookSettings = next.exportBookSettings,
    exportBookmarks = next.exportBookmarks,
    exportRevisions = next.exportRevisions,
    exportRevisionsIntoText = next.exportRevisionsIntoText,
    schemaVersion = next.schemaVersion,
)

/**
 * **稀疏归一**：只留「和本项目预设不同」的私有项。
 *
 * 这是「每本书默认原书设置」的落地表示：
 * - 与预设相同 ⇒ 该键不落盘（`null`）⇒ 以后改预设能到达这本书；
 * - 文件因此只剩读者真动过的项，空文件即删除（`BookSettingsStore.save` 负责）；
 * - 「原书设置」按钮 = 把本书覆盖层清空，语义唯一（文件不存在 ⇔ 完全听书）。
 */
fun BookSettings.normalized(baseline: ReaderSettings = ReaderSettings.DEFAULT): BookSettings {
    // 定死后的文件是全量快照，不是稀疏覆盖层；归一不能再把模板值当作“没配”删掉。
    if (layoutFrozen == true) return this
    val d = baseline
    return BookSettings(
        layoutTheme = layoutTheme.takeIf { it != d.layoutTheme },
        fontSize = fontSize.takeIf { it != d.fontSize },
        fontScale = fontScale.takeIf { it != d.fontScale },
        lineSpacing = lineSpacing.takeIf { it != d.lineSpacing },
        cjkLatinSpacing = cjkLatinSpacing.takeIf { it != d.cjkLatinSpacing },
        adjacentPunctSingleWidth = adjacentPunctSingleWidth.takeIf { it != d.adjacentPunctSingleWidth },
        firstLineIndent = firstLineIndent.takeIf { it != d.firstLineIndent },
        paragraphSpacing = paragraphSpacing.takeIf { it != d.paragraphSpacing },
        paragraphGap = paragraphGap.takeIf { it != d.paragraphGap },
        letterSpacing = letterSpacing.takeIf { it != d.letterSpacing },
        marginTop = marginTop.takeIf { it != d.marginTop },
        marginBottom = marginBottom.takeIf { it != d.marginBottom },
        marginLeft = marginLeft.takeIf { it != d.marginLeft },
        marginRight = marginRight.takeIf { it != d.marginRight },
        fontBody = fontBody.takeIf { it != d.fontBody },
        fontTitle = fontTitle.takeIf { it != d.fontTitle },
        useUserScripts = useUserScripts.takeIf { it != d.useUserScripts },
        pageAnimationMode = pageAnimationMode.takeIf { it != d.pageAnimationMode },
        coverStretch = coverStretch.takeIf { it != d.coverStretch },
        reviewMode = reviewMode.takeIf { it != d.reviewMode },
        fontWeightAnchors = fontWeightAnchors.takeIf { it != d.fontWeightAnchors },
        fontWeightAnchorsBySlot = fontWeightAnchorsBySlot.takeIf { it != d.fontWeightAnchorsBySlot },
    )
}
