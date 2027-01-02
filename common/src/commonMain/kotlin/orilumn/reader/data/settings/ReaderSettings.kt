package orilumn.reader.data.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Reading settings object: carries the **global memory** (the only cross-book layer) and, after
 * [applyOverlay], the **effective value for one book**.
 *
 * 两级归属见 [SettingsScope]（2026-10-29 定口）：
 * - **全局**（`reader.json`）：亮度族、阅读主题、笔记族、续读/页码开关、字体列表隐藏过滤、
 *   持久化元数据 —— 这些是「与某本书无关的阅读环境与读者印记」；
 * - **私有**（`books/{bookId}.json`，稀疏覆盖）：字号/行距/字距/段距/页边距/字体族与字重/
 *   排版主题/翻页开关/首行缩进 —— 每本书默认原书样式，读者没配的项一律不发声明。
 *
 * **私有项永不写全局**：本书改字号不会影响别的书，也不会被别的书改掉。
 * 阅读进度在 `BookReadingState`，不在本表。
 *
 * Dual preset mechanism:
 *  - **Default set**: [Companion.DEFAULT] (built-in constants, never persisted);
 *  - **User set**: stored by [ReaderSettingsStore] at `filesDir/settings/reader.json`（只含全局项）；
 *  - **One-tap reset**: delete the user file → fall back to [Companion.DEFAULT].
 *
 * Font replacement is gated by "element type": `fontBody` body / `fontTitle` headings are **per book**
 * (正文/标题按书私有), while `fontCode` code plus the reader-wide aliases `fontSerif` / `fontSans`
 * (generic families) and `fontKaiti` / `fontFangsong` (book-origin KaiTi/FangSong role mapping) are
 * **global**（换书沿用，与「读者偏好」同口径）. A slot stores a font alias — empty string = that
 * type is not replaced and keeps the original book. All layout themes apply uniformly.
 */
@Serializable
data class ReaderSettings(
    /** Reading background (built-in preset name: sepia / light / dark ...). */
    val theme: String = "sepia",
    /** Body font size (px). */
    val fontSize: Int = 18,
    /**
     * 行距（倍数，0.5..2.5）。**本书私有、可空**：`null` = 读者没配过 ⇒ UI 层不发行距声明，
     * 书自己的 `line-height` 生效（书没写时由引擎初值 1.5 兜底）；任何实数都照原样发（0 就是 0，
     * 不拿 0 当「没配」哨兵）。面板未配时显示原书实测行高（[probeLineSpacing]），没写显示 1.5。
     * 切到现代 / 传统排版主题时由主题预设写入显式值（1.4 / 1.5），读者拖滑块即覆盖。
     */
    val lineSpacing: Double? = null,
    /** [Style system] First-line indent (em, 0..10): `text-indent` on body paragraphs (p/li), applied by the UI layer so it overrides the book.
     *  **本书私有、可空**：`null` = 读者没设过（不发声明，书自己的缩进原样，含悬挂缩进）；
     *  `0` = 读者明确不要缩进（发 `text-indent:0em`，压掉书的缩进）；`N` = N em。
     *  打开设置面板时按当前章量一次书的缩进，只进 [probeIndent] 供面板显示，不写本字段。 */
    val firstLineIndent: Double? = null,
    /** 首行缩进的**只读面板读数**（本次会话，不落盘）：读者没设值时滑条显示它。
     *  它不参与渲染（渲染只看 [firstLineIndent]），所以量到了也不会改版式、不进分页键。 */
    @Transient
    val probeIndent: Double? = null,
    /** 行距的**只读面板读数**（本次会话，不落盘）：读者没设值时滑条显示原书实际行高。
     *  同 [probeIndent]：不参与渲染、不进分页键；打开面板时量一次（见 §3.3）。 */
    @Transient
    val probeLineSpacing: Double? = null,
    /**
     * [Style system] 段间距（**绝对值，em，0..2**，本书私有、可空）：`null` = 读者没配 ⇒ 引擎
     * 不覆盖，p/li 的纵边距原样（书 / 主题 / UA 自己的段距生效，面板显示原书实测值）；`N` =
     * p/li 的上下外边距**固定为 N em**，不随书放大或缩小（0 = 段落紧贴）。
     *
     * 2026-10-29 由百分比乘算改回绝对值：百分比是**乘书自己的 margin**，书里 0.3em 时
     * 「50%」= 0.15em、「200%」= 0.6em，与书里 1.5em 时的同样两档（0.75em / 3em）完全不是
     * 一个手感 —— 同一条滑块在不同书上代表不同的物理间距。绝对值下 N em 就是 N em。
     *
     * 旧档（百分比 0..1000）一次性迁移见 [BookSettings] / `BookSettingsStore` 的 legacy 读法
     * （100 → null，其余 ÷100 后 clamp 到 0..2）。
     */
    val paragraphSpacing: Double? = null,
    /** 段间距的**只读面板读数**（本次会话，不落盘）：读者没配时滑条显示原书实测段距
     *  （含 UA 基线 1em；书自己写了 margin 就按书）。同 [probeIndent]：不参与渲染、不进分页键。 */
    @Transient
    val probeParagraphSpacing: Double? = null,
    /** [Style system] 疏密 (% scale 0..1000, default 100): p/li 之外一切块级纵边距乘算
     *  (100 = 原书节奏，0 = 结构块边距清零；p/li 看段间距)。滑块映射同 [paragraphSpacing]。 */
    val paragraphGap: Double = 100.0,
    /**
     * [Style system] 字间距槽 -100..100，映射到 -0.2em..0.2em（每档 0.002em）；**本书私有、可空**。
     *
     * `null` = 读者没配 ⇒ 引擎**按书**：用正文段落自己的 `letter-spacing`（书没写就是 0），
     * 面板显示 [probeLetterSpacing] 实测值。`N` = 读者显式覆盖：全章按 N/500 em 排，
     * 书的字距不再生效（`0` 就是「明确不加字距」，与「没配」是两回事）。
     *
     * 旧档里 `0` 是默认值且等于「不加字距」⇒ 读档时按没配处理（[fromJson]），
     * 于是升级后书自带的字距立刻生效。
     */
    val letterSpacing: Double? = null,
    /** 字间距的**只读面板读数**（本次会话，不落盘）：读者没配时滑条显示原书正文实测字距
     *  （`letter-spacingPx / font-size`）。同 [probeIndent]：不参与渲染、不进分页键。 */
    @Transient
    val probeLetterSpacing: Double? = null,
    /**
     * [Style system] **混排字距** 0..100, mapped to 0..1.0em; 25 = 0.25em (CLREQ default).
     *
     * 用户可见名是「混排字距」（2026-10-03 由「中西字距」改名），但**内部标识符与 JSON 键
     * 仍然是 `cjkLatinSpacing`**，两者故意不同：改名会改掉持久化键、把刚写好的
     * [schemaVersion] v1 迁移作废（老存档里根本没有 `混排字距` 这个键）。
     *
     * 0 是**合法档位**，且**不是特例档**（产品口径 2026-10-03 改）：0 = 注入的间隙宽正好 0，
     * 中西之间**只**由 [letterSpacing]（字间距）分隔 —— 字面意义上的「距离 0」。
     * 边界照检、作者为了让中英分开而手打的那串空白**照吃**（画成零宽，含半角空格 / 制表 /
     * 不换行空格 / 细空格 / 全角空格，换行除外；2026-11-10 起扩到「一切空白」，
     * 见 [orilumn.reader.engine.text.preprocess.CjkLatinSpacing] 的 `isSeparatingSpace`）。
     * CLREQ 4.1「删除多余半角空格，注入固定间隙」的删除动作与间隙宽无关。
     * 于是 `Rust 的所有权` 在 0 档排成 `Rust的所有权`；档位之间只有间隙宽这一个数在变。
     * 详细口径见 [orilumn.reader.engine.text.preprocess.CjkLatinSpacing] 类 KDoc。
     */
    val cjkLatinSpacing: Double = 25.0,
    /**
     * 相邻标点空白压缩开关（本书私有，**默认打开**）：打开后才允许压缩相邻标点
     * 之间的空白（左墨左槽收右侧空隙，上限 0.5em）；关闭 ⇒ 不压缩。只在绘制侧
     * 无条件施加（只减不增），不进断行预留；进 [LayoutParamKey] 换键以重烤栅格。
     */
    val adjacentPunctSingleWidth: Boolean = true,
    /**
     * 文字覆盖率 LUT 开关（全局，**默认打开**）：对不透明字形抗锯齿覆盖率做曲线增强，
     * 让笔画略饱满清晰。只改绘制像素，不改字宽、断行与分页，因此属于非版式字段：
     * 切换后不重排、不清分页表，只作废当前渲染代次的页栅格与覆盖层缓存。
     */
    val textCoverageLut: Boolean = true,
    /**
     * OTF/CFF 字体笔画增强开关（全局，**默认开启**）：打开后在进程启动时通过
     * `FREETYPE_PROPERTIES` 开启 FreeType 的 CFF stem darkening，让 OTF/CFF 字体在
     * Linux/Android 上更饱满。只影响光栅化像素，不改字形度量与分页；FreeType 只在初始化时
     * 读取该配置，因此切换后需重启应用才生效。非 Linux/Android 平台不生效。
     */
    val cffStemDarkening: Boolean = true,
    /**
     * 宋体横画增强幅度（全局，0.0..3.0，**默认 0 = 关闭**）：仅对宋体类（Songti STSong SimSun
     * 思源宋体 Noto Serif CJK 等）实际解析到的字形生效，纵向轻微双落墨加厚横画而不加宽竖画。
     * 只改绘制像素，不改字宽、断行与分页；修改后不重排，靠渲染代次作废页栅格与覆盖层。
     * `ReaderSettingsPanel` 界面滑块值 0..100（步长 1）线性映射到 0..3.0（原 0%..300%）。
     */
    val songtiHorizontalEmboldenStrength: Float = DEFAULT_SONGTI_EMBOLDEN_STRENGTH,

    /** Page margins: four directions independent (px). */
    val marginTop: Int = 100,
    val marginBottom: Int = 60,
    val marginLeft: Int = 50,
    val marginRight: Int = 50,
    /**
     * 字体替换槽（族名，空串 = 该域不替换，跟随原书）：
     * - [fontBody] 正文 / [fontTitle] 标题：**本书私有**（同一本书挑宋体不传染到别的书）；
     * - [fontCode] 代码：**纯全局**（2026-11 起，与 [fontSerif]/[fontSans] 同口径：读者对「代码长什么样」
     *   的偏好与某本书无关，换书沿用）。
     */
    val fontBody: String = "",
    val fontTitle: String = "",
    val fontCode: String = "",
    /**
     * 通用族替换（纯全局，空串 = 平台默认候选链）：书或主题的 CSS 写 `font-family: serif` /
     * `sans-serif` 时，改用读者在这一族里挑的字族来渲染。CSS 的 `monospace` 同理走 [fontCode]
     * ——「等宽用哪一族」和「衬线/无衬线用哪一族」是同一个问题，只是槽不同。
     *
     * **只替换通用关键字**（原书设置下书的具名字体照旧生效，主题模式下主题层接管字族）；
     * 解析点在级联把 `font-family` 值展开成族栈时
     * （`StyleComputer` 的 alias 展开），仍把原关键字留在栈尾作逐字形兜底 —— 读者选的族缺字形
     * 时照旧落到平台 serif/sans-serif/monospace 候选链。这是浏览器「默认字体」设置的同款语义，
     * 不是「给正文加一条覆盖声明」。
     */
    val fontSerif: String = "",
    val fontSans: String = "",
    /**
     * 楷体 / 仿宋角色族映射（纯全局，空串 = 不接管 = 系统默认）。
     *
     * 只映射**书本来源**（作者样式 / 内联样式，含 important）的 `font-family` 栈里被识别为楷体 /
     * 仿宋的族名：命中项前插入读者选定族并保留原族名作逐字形回退；读者正文/标题/批注槽、
     * 主题层、UI 层与自定义样式胜出的族栈不二次改写。识别规则见
     * `orilumn.reader.data.font.fontFamilyRoleOf`。键名用新键 `fontKaiti`（不沿用已退役的
     * 临时槽 `fontKai`），旧档残留不会被误读。
     */
    val fontKaiti: String = "",
    val fontFangsong: String = "",
    /** L2 user-imported stylesheet switch (M2). */
    val useUserScripts: Boolean = false,
    /**
     * 翻页模式（设置 → 翻页模式）：`"none"` 无动画 / `"slide"` 滑动 / `"curl"` 卷曲。
     * 平台默认：桌面「无动画」，安卓「滑动」（见 [defaultPageAnimationMode]）。
     *
     * 旧档只有「翻页动画」开关 + 模式两个字段，开关关掉的那份迁成 `"none"`（见 [fromJson]）。
     */
    val pageAnimationMode: String = defaultPageAnimationMode(),
    /** Auto-continue reading on open (resume at last position). */
    val autoContinue: Boolean = true,
    /** Show page numbers. */
    val pageNum: Boolean = false,
    /**
     * 底栏按钮显隐（设置 → 工具栏）：true = 显示对应按钮，false = 收进设置里不占位置。
     *
     * 纯读者偏好、与某本书无关（纯全局，换书沿用）；只改工具栏怎么画，不进版式比较，
     * 面板走无重排提交。「目录」「设置」始终显示，不在这里。
     */
    val showToolbarBookmark: Boolean = true,
    val showToolbarNote: Boolean = true,
    val showToolbarRevision: Boolean = true,
    val showToolbarReview: Boolean = true,
    val showToolbarNight: Boolean = true,
    /** Body first-screen cover stretch switch: on = stretch to fill the whole screen (may distort); off = keep aspect ratio (no distortion, reading bg shown around). */
    val coverStretch: Boolean = true,
    /**
     * 审阅视图是否开着（本书私有，2026-11-22 定口）。
     *
     * 开书按这本书**上次的选择**落位：切换过一次就记住，下次开这本书照旧；
     * 没切换过 = 普通阅读视图（`false`）。审阅是查看模式，默认不打扰正常阅读；
     * 与「底栏按钮显隐」那种纯读者偏好不同，它描述的是这本书当前看的是哪套空间。
     */
    val reviewMode: Boolean = false,
    /** [Style system] Font size relative to default: 0..100 slider, 50 = default 1.0 (see COMPANION mapping). */
    val fontScale: Double = DEFAULT_FONT_SCALE_PX18_5,
    /** App chrome color theme: system | light | dark. Reading page background stays under [scheme]. */
    val colorTheme: String = "system",
    /** [Style system] Day/night full color scheme: day | night. */
    val scheme: String = "day",
    /**
     * [Style system] 具体阅读主题的页面底色（hex like "#f4f2ec"）；空串 = 白底。
     *
     * **「原书」阅读主题不消费本字段**：原书听书的整页底色，书没写就是白纸。
     * 选「原书」不清掉读者上一次明确选的颜色，切回具体主题时原样复用。
     */
    val bgOverride: String = "",
    /**
     * [Style system] 具体阅读主题的正文字色（hex like "#000000"）；空串 = 纯黑。
     *
     * 书里写了的 `color` 始终优先；原书主题下本字段不参与（书没写就是纯黑）。
     */
    val fgOverride: String = "",
    /**
     * [Style system] 阅读主题是否为「原书」：true = 整页底色与文字色都听书 —— 书里写了就用
     * 书里的，没写就白底黑字（读者色彩槽 [bgOverride] / [fgOverride] 此时不参与）。
     *
     * 与色彩槽**分开存**：选「原书」不清掉读者上一次明确选的颜色，切回具体主题时接着用。
     * 缺键的旧档按 `bgOverride` 是否为空推导，见 [fromJson]。
     */
    val readingThemeOriginal: Boolean = true,
    /** [Style system] Layout theme: original (book settings) | modern | traditional. */
    val layoutTheme: String = "original",
    /** Reader brightness level -50..100: 100 = follow system; 0..100 writes the physical system backlight; -50..0 dims to system darkest then overlays a mask to darken further. */
    val brightness: Int = 100,
    /** Follow-system brightness switch; on → disables the "brightness" level slider, adjusting via [brightnessOffset] around the system brightness instead. */
    val brightnessFollowSystem: Boolean = true,
    /** Offset around the system brightness when following it: -20..20 (0 = fully follow system with no adjustment). */
    val brightnessOffset: Int = 0,
    /** Eye protection (blue-light filter) amount 0..100 (warm mask opacity ratio); 0 = filter off. */
    val eyeProtectionLevel: Int = 40,
    /** Brightness gestures (multi-selectable, all only effective when not following system):
     *  [brightnessGestureLeft] single-finger vertical swipe on left side of screen | [brightnessGestureRight] single-finger vertical swipe on right side |
     *  [brightnessGestureTwo] two-finger vertical swipe anywhere. */
    val brightnessGestureLeft: Boolean = false,
    val brightnessGestureRight: Boolean = false,
    val brightnessGestureTwo: Boolean = false,
    /** 字体管理隐藏字体列出开关（纯全局，默认隐藏；永不进按书 overlay，见 [PerBookSettings]）。 */
    val showHiddenFonts: Boolean = false,
    /**
     * 用户在该族选的字重（族名 → CSS 字重 100..900）。**唯一消费者是 UI 层声明**：
     * `ReaderUiSheet.fontRules` 把它写成该槽规则的 `font-weight`（tier 44），在级联里赢过 UA/作者；
     * `FontPoolSync` 另用它决定池里要装哪几档面。空 = 未选 ⇒ 不发声明 ⇒ 原书 `font-weight` 原样生效。
     * **按书私有**（2026-10-29 定口）：与字族一起按书，旧全局锚点不搬运；[fontWeightAnchorsBySlot] 优先，本表仅作旧档兜底。
     */
    val fontWeightAnchors: Map<String, Int> = emptyMap(),
    /**
     * 按 (槽位,族) 的用户字重：key = `"fontTitle|族名"`。**槽位隔离**——
     * 同名字族在标题/正文两个槽各选各的字重，互不串（`FontSlots.slotNameOf` 出这个前缀）。
     *
     * 本表**按书私有**，只服务 [fontBody] / [fontTitle] 这两个按书私有的槽。
     * 五个全局槽（[fontCode] / [fontSerif] / [fontSans] / [fontKaiti] / [fontFangsong]）
     * **不提供字重选择**：它们只挑字族，字重由排版主题（原书设置下由书）按角色决定。
     */
    val fontWeightAnchorsBySlot: Map<String, Int> = emptyMap(),

    /**
     * 标注色槽（ARGB，含透明度）：高亮 / 划线各一组，全局共享（D-13）。
     *
     * 新建标注只读取 [highlightDefaultSlot] / [underlineDefaultSlot] 指向的那一格，
     * 并把当时的颜色写进记录；之后改色槽**不回溯**已有标注（墨迹已干）。
     * 色槽本身不进 CSS 级联，也不影响分页；面板改色走无重排提交。
     */
    val highlightColorSlots: List<Int> = DEFAULT_HIGHLIGHT_COLOR_SLOTS,
    val underlineColorSlots: List<Int> = DEFAULT_UNDERLINE_COLOR_SLOTS,
    /** 新建高亮 / 划线默认使用的色槽下标（0 起，越界读取时钳到有效范围）。 */
    val highlightDefaultSlot: Int = 0,
    val underlineDefaultSlot: Int = 0,
    /**
     * 上次选字后用的操作（`highlight` / `underline` / `edit`，见 `selectionActionOf()`）。
     *
     * 选区操作栏因此**一步到位**：上次用的是高亮 / 划线就停在对应色槽行，上次用的是「修订」
     * 就直接进正文修改卡。只是打开旧标注 / 旧修改去看一眼或改样式**不算**，不会把默认项带跑。
     * 纯读者偏好（纯 UI，不进版式比较、不影响分页）；未知值按高亮处理。
     */
    val annotationLastKind: String = "highlight",
    /**
     * 上次用于新建 / 改线型的划线线型（`straight` / `wavy` / `dashed`，
     * 见 `annotationLastLineStyle()`）。纯读者偏好（不影响分页）；未知值按实线处理。
     */
    val annotationLastLineStyle: String = "straight",

    /**
     * 批注（旁注）字体：空串 = **采用正文字体**（正文槽挑过的族，或排版主题给正文的
     * 通用族 / 读者的通用族替换；「原书设置」下正文由书的 CSS 决定，覆盖层退回系统默认）；
     * 否则是字族名，与正文 / 标题 / 代码槽同源（系统字体或已导入字体都能选）。
     *
     * 只作用于旁注覆盖层的文字，**不碰正文排版**，所以不进版式比较（面板走无重排提交）。
     * **纯全局**（[SettingsScope.GLOBAL]）：批注是读者自己的印记，与某本书无关，换书沿用
     * 最近一次选择；本书文件里不会出现这一项。
     */
    val noteFont: String = "",
    /**
     * 批注（旁注）字重：0 = 跟随该字族自身默认（常规），100..900 = 读者在字重页选的那一档。
     *
     * 与 [noteFont] 同口径：只作用于旁注覆盖层的字形，**不碰正文排版**，不进版式比较
     * （面板走无重排提交）；纯全局、换书沿用。
     */
    val noteFontWeight: Int = 0,
    /**
     * 批注（旁注）字号的**相对倍率**（1 = 默认：正文主字号 × 旁注比例）。
     *
     * 存倍率而不是绝对像素，正文字号一变旁注跟着等比变，不会出现「正文调大了旁注没动」。
     * 面板显示的是换算后的实际字号。同样只影响旁注覆盖层，不进版式比较；落盘口径同
     * [noteFont]（纯全局，换书沿用）。
     */
    val noteFontScale: Float = 1f,
    /**
     * **嵌入批注**（默认关）：批注文字并入正文行流、参与断行与分页，而不是画在页边。
     *
     * 与 [noteCollapseAll] 互斥语义：折叠批注打开时本开关在 UI 上灰置，实际排版按折叠态
     * （不嵌入、整页小图标）。见 `docs/批注嵌入段落-实施方案.md` §6。
     *
     * **是版式字段**：开关必然改版面；嵌入激活时 [noteFont] / [noteFontWeight] /
     * [noteFontScale] / [noteCollapseAll] 也随之成为版式字段（见 [withoutNonLayout]）。
     * 但它是**章级**版式：只有真有批注的章会变，宿主用 [withoutNoteEmbedLayout] 认出「只动了
     * 这一族」就跳过整书重排（引擎按章作废 + 定点页数补排）。
     * 纯全局、换书沿用；旧档缺键 = false（覆盖层旧路径，无需 schema 迁移）。
     */
    val noteEmbed: Boolean = false,
    /**
     * **折叠批注**（默认关）：整页的批注都退成原文右下角的小图标，不显示文字框。
     *
     * 读者想安静读正文时打开。折叠态下旁注框的描边 / 底色 / 同色字三个开关都不起作用
     * （小图标不是文字，有自己的固定画法）。落盘口径同 [noteFont]（纯全局，换书沿用）。
     */
    val noteCollapseAll: Boolean = false,
    /**
     * 旁注框的**描边**开关（默认开）。覆盖层口径与 [noteFont] 同：纯全局、不进版式比较、
     * 面板走无重排提交。
     *
     * 嵌入批注态下它与 [noteBackground] 共同决定嵌入字的横向内缩（任一开才留内缩、都无归零，
     * 见 `NoteEmbedSpecs.kt`）：跨这条边界改断行，但那是**章级**版式——引擎按章作废、阅读面
     * 重排本章，不进整书版式比较。
     */
    val noteBorder: Boolean = true,
    /**
     * 旁注框的**底色**开关（默认开 = 标注色 16% 铺底）。关掉后只有文字与引线，直接压在正文上。
     * 落盘口径同 [noteBorder]；嵌入态的内缩口径也同 [noteBorder]（都无时嵌入字不留左右内缩）。
     */
    val noteBackground: Boolean = true,
    /**
     * 旁注文字用**标注自身的颜色**（默认关 = 跟随正文墨色）。
     *
     * 标注色往往很浅（高亮默认 20% 透明度），压在白纸上是浅色字；读者要的就是「字也跟着那条
     * 高亮/划线一个颜色」时才打开。落盘口径同 [noteBorder]。
     */
    val noteTextSameColor: Boolean = false,

    /**
     * 书架网格封面尺寸（0..100，默认 50）：存的是读者选的**相对档位**，不是屏幕上的绝对像素。
     *
     * 实际封面宽度由宿主给出的稳定设备类别换算（手机 / 平板 / 桌面各有一套范围），
     * 所以同一档位在三类设备上自动放大缩小；桌面拖动窗口只改变列数，不改变封面本身。
     * 纯界面偏好，不进版式管线；旧档缺键即默认，不需要迁移。
     */
    val shelfCoverSize: Int = 50,

    /**
     * 远程书库封面尺寸（0..100，默认 0 = 最小档）：与 [shelfCoverSize] 同款相对档位，但**独立落盘**——
     * 书库首页与目录页的网格瓦片、封面解码都按它换算，改它不动本地书架。
     * 纯界面偏好，不进版式管线；旧档缺键即默认，不需要迁移。
     */
    val remoteCoverSize: Int = 0,

    /**
     * 导出/下载书籍时把全部笔记（高亮/划线及其附属批注文字）写进书内附件（默认开）。
     *
     * 只影响文件产物，与阅读排版无关：原始书库文件永远不改，导出的是一份临时副本。
     * 纯界面偏好，旧档缺键即默认（开），不需要迁移。
     */
    val exportNotes: Boolean = true,

    /** 导出/下载书籍时写入本书私有设置覆盖层（默认开）。 */
    val exportBookSettings: Boolean = true,

    /** 导出/下载书籍时写入全部书签（默认开）。 */
    val exportBookmarks: Boolean = true,

    /** 导出/下载书籍时写入全部正文修订到附件（默认开；只写附件，不改章节正文）。 */
    val exportRevisions: Boolean = true,

    /** 导出时把正文修订直接写入章节正文（派生版）；与 exportRevisions 同时开才生效，默认关。 */
    val exportRevisionsIntoText: Boolean = false,

    /**
     * 持久化结构版本（**只增不改**）：`[fromJson]` 用它识别「这份存档是哪个版本写的」，
     * 从而对**只影响本版本**的字段做一次性迁移。纯全局（[BookSettings] 无此字段，
     * 故不参与 [applyOverlay] 的分层逻辑）。
     *
     * ## 为什么不按「值」判断而要一个版本号
     *
     * 值判据（典型如「`cjkLatinSpacing == 0` 就当成旧档重置成 25」）**挡不住用户真的想设 0**：
     * 混排字距的 0 是合法档位（= 关掉间隙），用户拖到 0 之后下一次启动会被强行改回 25，
     * 且**改多少遍都会被改回去**。版本号则只对「写档那一刻还没有的语义」动手一次。
     *
     * ## 版本号怎么加
     *
     * **只加在数据类的最后一个字段**：中间插字段会改变序列化后的字段顺序，
     * 而老存档按**键名**解析（[fromJson] 走 `SettingsJson` 的 jsonObject），
     * 顺序变不影响读；写出去的顺序变了也没有读方依赖（唯一读方就是 [fromJson]）。
     * 真正的约束是**默认值必须等于当前版本**：缺该键 = 读到默认值 = 旧档。
     */
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
) {

    /** Serialize to a full [JsonObject] (all fields, including defaults). */
    fun toJsonObject(): JsonObject = SettingsJson.compact.encodeToJsonElement(serializer(), this).jsonObject

    /**
     * 全局文件序列化：**剔除私有键**（归属见 [SettingsScope]），只留全局项与元数据。
     *
     * 为什么不是「写全量再靠读时抹」：全量 `encodeDefaults=true` 会把 `fontSize`/`lineSpacing`
     * 这些私有键连默认值一起写进 `reader.json`，文件看上去像在管排版，下一处改预设的人
     * 就会以为「全局有个字号」。键根本不出现，归属才没有歧义。
     */
    @JvmOverloads
    fun toGlobalJson(indentFactor: Int = 0): String {
        val kept = toJsonObject().filterKeys { it !in SettingsScope.PRIVATE && it !in SettingsScope.SESSION_ONLY }
        val codec = if (indentFactor > 0) SettingsJson.pretty else SettingsJson.compact
        return codec.encodeToString(JsonObject.serializer(), JsonObject(kept))
    }

    /**
     * Overlay a book's private override layer → returns the effective value.
     *
     * **只叠加私有项**：全局项（亮度/主题色/笔记族/开关）只从全局记忆来，本书文件里即使
     * 残留旧键也不参与（见 [SettingsScope]）。私有项里 `null` = 本书没配 ⇒ 用预设
     * （不是「用全局」——全局已经没有私有项了）。
     *
     * Never modifies [this].
     */
    fun applyOverlay(overlay: BookSettings): ReaderSettings = copy(
        layoutTheme = overlay.layoutTheme ?: layoutTheme,
        fontSize = overlay.fontSize ?: fontSize,
        fontScale = overlay.fontScale ?: fontScale,
        lineSpacing = overlay.lineSpacing ?: lineSpacing,
        cjkLatinSpacing = overlay.cjkLatinSpacing ?: cjkLatinSpacing,
        adjacentPunctSingleWidth = overlay.adjacentPunctSingleWidth ?: adjacentPunctSingleWidth,
        // 首行缩进是**本书私有**：全局里即使有旧值也不参与（书没设过 = 不发声明，书自己生效）。
        firstLineIndent = overlay.firstLineIndent,
        paragraphSpacing = overlay.paragraphSpacing,
        paragraphGap = overlay.paragraphGap ?: paragraphGap,
        // 字间距同为本书私有：没配（null）= 引擎按书的正文段落实测值，不落回全局记忆。
        letterSpacing = overlay.letterSpacing,
        marginTop = overlay.marginTop ?: marginTop,
        marginBottom = overlay.marginBottom ?: marginBottom,
        marginLeft = overlay.marginLeft ?: marginLeft,
        marginRight = overlay.marginRight ?: marginRight,
        fontBody = overlay.fontBody ?: fontBody,
        fontTitle = overlay.fontTitle ?: fontTitle,
        // fontCode 已改全局（不再按书覆盖）：本书文件里的旧键由 BookSettings 丢弃。
        useUserScripts = overlay.useUserScripts ?: useUserScripts,
        pageAnimationMode = overlay.pageAnimationMode ?: pageAnimationMode,
        coverStretch = overlay.coverStretch ?: coverStretch,
        reviewMode = overlay.reviewMode ?: reviewMode,
        fontWeightAnchors = overlay.fontWeightAnchors ?: fontWeightAnchors,
        fontWeightAnchorsBySlot = overlay.fontWeightAnchorsBySlot ?: fontWeightAnchorsBySlot,
    )

    /**
     * 亮度族剥离（双端同规则）：纯亮度变化不进版式管线——调用方比对
     * `withoutLight()` 是否变化，决定是否向排版/宿主传播。
     * 亮度族 = brightness/brightnessFollowSystem/brightnessOffset/eyeProtectionLevel/
     * brightnessGestureLeft/Right/Two（纯全局，不出 overlay）。
     *
     * ⚠ 只含亮度族。**判断「这次设置变更要不要重排」一律用 [withoutNonLayout]**（整族），
     * 本函数保留给「只关心亮度族」的窄口径调用点。
     */
    fun withoutLight(): ReaderSettings = copy(
        brightness = 0,
        brightnessFollowSystem = false,
        brightnessOffset = 0,
        eyeProtectionLevel = 0,
        brightnessGestureLeft = false,
        brightnessGestureRight = false,
        brightnessGestureTwo = false,
    )

    /**
     * **不进版式管线**的整族（亮度族 + 纯 UI 开关）：两端壳共用的一条规则，单一真相源。
     *
     * 背景：共享面板已把设置分成两类提交——排版类走 `onCommitTypography`（触发重排），
     * 不影响排版的走 `onCommitLight`（只持久化 + 重组，见 `ReaderSettingsPanel` KDoc 语义条约）。
     * 平板壳照此分流（`ReaderActivity.commitSettings(typographyChanged=false)` 不重排）；
     * 桌面壳两条回调合流，只能自己比对判断，原先用的 [withoutLight] **只含亮度族**，
     * 于是切纯 UI 开关仍会走完「本章全量重排 + 整书重排请求 + 两次落位推送」白干一场
     * （`LayoutParamKey.fromProfile` 不含这些字段 ⇒ 磁盘表不会被误删，属浪费而非损坏）。
     *
     * 语义：把整族清成**中性值**，使相等比较只关心版式族（与 [withoutLight] 同构）。
     * 布尔清 `false`、字符串清 `""` —— 不能清成某个真值，否则基线本身就是那个值时比较失效。
     *
     * 维护纪律（`SettingsLayoutScopeTest` 锁）：
     *  1. 新增设置字段先判「是否进 [orilumn.reader.engine.text.LayoutParamKey]」——
     *     **不进就必须登记进本函数**，否则又变一次「切开关触发全量重排」；
     *  2. 登记后，面板那一行也必须走 `onCommitLight`（两处必须同改，`SettingsLayoutScopeTest`
     *     只锁字段族，改不到面板路由——面板路由由该测试的源码扫描断言兜底）。
     */
    fun withoutNonLayout(): ReaderSettings = copy(
        brightness = 0,
        brightnessFollowSystem = false,
        brightnessOffset = 0,
        eyeProtectionLevel = 0,
        brightnessGestureLeft = false,
        brightnessGestureRight = false,
        brightnessGestureTwo = false,
        // 纯 UI 开关族（f2571fa 起面板已走 onCommitLight，此处补桌面壳的判定侧）
        pageAnimationMode = "",
        autoContinue = false,
        pageNum = false,
        // 渲染层像素开关：只改字形光栅化，不进版式（面板走 onCommitLight）。
        // 注意布尔中性值一律是 false：两边清成同一值即可忽略差异（默认 true 的也用 false 清）。
        textCoverageLut = false,
        cffStemDarkening = false,
        songtiHorizontalEmboldenStrength = DEFAULT_SONGTI_EMBOLDEN_STRENGTH,
        // 底栏按钮显隐：只改工具栏画什么，不进版式（面板走 onCommitLight）。
        showToolbarBookmark = false,
        showToolbarNote = false,
        showToolbarRevision = false,
        showToolbarReview = false,
        showToolbarNight = false,
        coverStretch = false,
        // 审阅视图开关：只换坐标空间与投影，不改排版参数（面板与底栏都不走重排提交）。
        reviewMode = false,
        showHiddenFonts = false,
        // 标注色槽族：只改像素，不影响分页；清空后比较相等（面板走 onCommitLight）。
        highlightColorSlots = emptyList(),
        underlineColorSlots = emptyList(),
        highlightDefaultSlot = 0,
        underlineDefaultSlot = 0,
        annotationLastKind = "",
        annotationLastLineStyle = "",
        // 批注嵌入（方案 §6.2）：`noteEmbed` 本身**始终**是版式字段；嵌入激活时批注字体族 /
        // 字重 / 字号 / 折叠态也决定正文行流 ⇒ 一并参与比较；未激活时按纯 UI 清空（旧行为）。
        noteEmbed = noteEmbed,
        // 折叠态在**嵌入打开时**决定「还嵌不嵌」⇒ 它与 noteEmbed 同级参与比较（折叠会关掉嵌入）；
        // 字体族/字重/字号只在真的在嵌入时才进版面（折叠态下字是图标，字号无关）。
        noteCollapseAll = if (noteEmbed) noteCollapseAll else false,
        noteFont = if (noteEmbed && !noteCollapseAll) noteFont else "",
        noteFontWeight = if (noteEmbed && !noteCollapseAll) noteFontWeight else 0,
        noteFontScale = if (noteEmbed && !noteCollapseAll) noteFontScale else 1f,
        // 旁注框的描边 / 底色 / 文字用色：不进整书版式判定。描边 / 底色跨有无边界时嵌入字的
        // 横向内缩变（方案 §8.3），但那是**章级**版式：引擎按章作废（`invalidateAllNoteChapters`）、
        // 阅读面 effect 重排，整书判定必须相等才不白排七百章。文字用色纯像素。
        noteBorder = true,
        noteBackground = true,
        noteTextSameColor = false,
        // 书架/远程书库封面档位：只影响网格呈现，与阅读排版无关；-1 是非法档位，仅作中性值。
        shelfCoverSize = -1,
        remoteCoverSize = -1,
        // 导出内容开关族：只影响导出产物，与阅读排版无关。
        exportNotes = false,
        exportBookSettings = false,
        exportBookmarks = false,
        exportRevisions = false,
        exportRevisionsIntoText = false,
        // 开书探针的只读读数：只给面板显示，永不参与渲染。
        probeIndent = null,
        probeLineSpacing = null,
        probeParagraphSpacing = null,
        probeLetterSpacing = null,
    )

    /**
     * 「批注嵌入」这一族版式项归零后的视图（只用于比较）。
     *
     * 这一族是**章级**版式：嵌入让批注字进出正文行流，只影响真有批注的那几章（排版层按章作废：
     * `setNoteEmbedEnabled` / `setChapterNotes`）。宿主拿两次 [withoutNoteEmbedLayout] 相等就能认出
     * 「这次提交只动了批注嵌入」，从而**不排整书**——别的章这一版一个字都没变，整书重排只是把
     * 七百多章的表头重读一遍（真机一次几秒）。
     */
    fun withoutNoteEmbedLayout(): ReaderSettings = withoutNonLayout().copy(
        noteEmbed = false,
        noteCollapseAll = false,
        noteFont = "",
        noteFontWeight = 0,
        noteFontScale = 1f,
    )

    companion object {
        /**
         * 当前持久化结构版本。每有一处**只对新语义成立**的一次性迁移就 +1，
         * 并在 [fromJson] 里补一段 `if (stored < N) …`（按旧档缺键判定也算一次迁移）。
         */
        const val CURRENT_SCHEMA_VERSION = 5

        /** 标注色槽数量（高亮 / 划线各自一组）。 */
        const val ANNOTATION_COLOR_SLOT_COUNT = 5

        /**
         * 批注字号倍率的上下限（[noteFontScale] 与笔记页滑条共用同一区间）。
         *
         * 下限 0.5 保证再小也还能读，上限 2.0 防止旁注大过正文把页面挤满。
         */
        const val MIN_NOTE_FONT_SCALE = 0.5f
        const val MAX_NOTE_FONT_SCALE = 2.0f

        /**
         * 宋体横画增强幅度（0 = 不增强，1 = 基准约 0.012em 纵向扩边，3 = 原 300%）的上下限，
         * 面板与存档共用；面板滑块值 0..100（步长 1）线性映射到本区间。
         */
        const val DEFAULT_SONGTI_EMBOLDEN_STRENGTH = 0.0f
        const val MIN_SONGTI_EMBOLDEN_STRENGTH = 0.0f
        const val MAX_SONGTI_EMBOLDEN_STRENGTH = 3.0f

        /** 划线默认色槽：不透明红；其余四格为常用深色，保证细线清晰。 */
        val DEFAULT_UNDERLINE_COLOR_SLOTS: List<Int> = listOf(
            0xFFE53935.toInt(), // 红
            0xFF1E88E5.toInt(), // 蓝
            0xFF43A047.toInt(), // 绿
            0xFF8E24AA.toInt(), // 紫
            0xFFFB8C00.toInt(), // 橙
        )

        /**
         * 高亮默认色槽：与划线**同一组颜色、同一顺序**，只把不透明度改成 20%（`0x33`）。
         * 读者在高亮与划线之间切换时，颜色不必重新认一遍，只有墨色 / 铺底的差别。
         */
        val DEFAULT_HIGHLIGHT_COLOR_SLOTS: List<Int> =
            DEFAULT_UNDERLINE_COLOR_SLOTS.map { (it and 0x00FFFFFF) or (0x33 shl 24) }

        /** v1 出厂高亮色池（琥珀 / 绿 / 蓝 / 粉 / 橙，45% 透明度），只用于迁移识别。 */
        private val LEGACY_HIGHLIGHT_COLOR_SLOTS: List<Int> = listOf(
            0x73FFD54F, 0x7381C784, 0x7364B5F6, 0x73F48FB1, 0x73FFB74D,
        )

        /** v2/v3 出厂高亮色池（与划线同色同序，35% 透明度），只用于 v4 迁移识别。 */
        private val PREVIOUS_HIGHLIGHT_COLOR_SLOTS: List<Int> =
            DEFAULT_UNDERLINE_COLOR_SLOTS.map { (it and 0x00FFFFFF) or (0x59 shl 24) }

        /**
         * 高亮出厂色池迁移：旧 45% 色池与上一版 35% 色池逐格换成 20% 版本，
         * 读者自己调过的格子原样保留（真机上常见「只改了第一格、其余仍是出厂色」）。
         *
         * v2 曾要求五格全匹配才换，只改过一格的设备把版本号写成 2 却留下旧色，v3 补跑逐格迁移；
         * v4 是透明度从 35% 降到 20% 的同一套路子，两代出厂值都认。
         */
        private fun migrateHighlightColorSlots(stored: List<Int>, storedVersion: Int): List<Int> =
            if (storedVersion >= 4) {
                stored
            } else {
                stored.mapIndexed { i, color ->
                    when (color) {
                        LEGACY_HIGHLIGHT_COLOR_SLOTS[i], PREVIOUS_HIGHLIGHT_COLOR_SLOTS[i] ->
                            DEFAULT_HIGHLIGHT_COLOR_SLOTS[i]
                        else -> color
                    }
                }
            }

        /** Default set: factory values when no customization has been made. */
        val DEFAULT = ReaderSettings()

        /**
         * v1 迁移：**重置混排字距到默认值**（用户报「设置里看到 0、代码默认却是 25」）。
         *
         * ## 为什么重置是对的（而不是「保留 0」或「判 0 就改 25」）
         *
         * 这个字段在本次修复前是**整套死代码**：设置能存、滑块能拖、`fromJson` 照读，
         * 但渲染侧没有任何一处消费它（`bodyParagraphBreaker` 丢弃第 2 个实参、
         * `ParagraphBreaker.breakLines` 没有这个形参）。于是**在旧版里拖出来的任何值都是盲选** ——
         * 用户在「拖了没反应」的滑块上停留时随手拖到的 80，跟他认真调到 25，在落盘文件里
         * **完全同形、无法区分**。保留它 = 把一个无意义的数字当成用户的明确意图继承下来。
         *
         * ## 为什么不是「`stored == 0 → 25`」
         *
         * 0 是合法档位（= 关闭间隙）。判值会把**故意设 0 的用户**也改回 25，而且每次启动都改一次。
         * 版本号只对「写档那一刻还不存在的语义」生效一次，之后用户怎么拖都尊重。
         *
         * ## 代价（知情）
         *
         * 本次修复前拖过滑块的用户，升级后 [cjkLatinSpacing] 会**从他的旧值回到 25**。
         * 这是有意的一次性代价：那串旧值本来就没有生效过，保留它等于假装尊重一个从未存在的意图。
         */
        private fun migrateCjkLatinSpacing(stored: Double, storedVersion: Int): Double =
            if (storedVersion < 1) DEFAULT.cjkLatinSpacing else stored

        /** Default body font size (px), the anchor body for calibrating [fontScale] to 1.0 (=50). */
        const val BASE_BODY_PX = 18

        /** Factory font-size slot (default body font 18.5px): ratioToFontScale(18.5 / BASE_BODY_PX) ≈ 51.39. */
        const val DEFAULT_FONT_SCALE_PX18_5 = 51.39

        /**
         * Piecewise mapping relative to default: maps the 0..100 slot to a scale factor.
         *  - 0..50: 0.5 → 1.0 (`0.5 + v*0.01`)
         *  - 50..100: 1.0 → 2.0 (`v*0.02`)
         * Slot 50 = the element's own default (body font = [BASE_BODY_PX], headings etc. scale proportionally off its em base).
         */
        fun fontScaleToRatio(v: Double): Double {
            val x = v.coerceIn(0.0, 100.0)
            return if (x <= 50.0) 0.5 + x * 0.01 else x * 0.02
        }

        /** Inverse of [fontScaleToRatio] (takes the 0..50 half when <1.0; 50..100 when ≥1.0). Only used for old absolute-px migration. */
        fun ratioToFontScale(ratio: Double): Double {
            val r = ratio.coerceIn(0.5, 2.0)
            val v = if (r <= 1.0) (r - 0.5) / 0.01 else r / 0.02
            return v.coerceIn(0.0, 100.0)
        }

        /** Old absolute body font size (px) → relative-to-default slot. */
        fun fontSizePxToScale(px: Int): Double = ratioToFontScale(px.toDouble() / BASE_BODY_PX)

        /**
         * Parse from JSON; missing or invalid fields fall back to the corresponding default
         * (tolerates partial omissions / new-version compatibility). Old sets (only absolute `fontSize`
         * px, no `fontScale`) are auto-migrated to relative slots.
         */
        @JvmStatic
        fun fromJson(json: String?): ReaderSettings {
            if (json.isNullOrBlank()) return DEFAULT
            return try {
                val o = SettingsJson.compact.parseToJsonElement(json).jsonObject
                val d = DEFAULT
                // Old-set migration: no fontScale but with old absolute fontSize(px) → invert to a slot; otherwise use the new relative slot
                val fontScale = if (o.containsKey("fontScale")) {
                    SettingsJson.optDouble(o, "fontScale", d.fontScale)
                } else if (o.containsKey("fontSize")) {
                    fontSizePxToScale(SettingsJson.optInt(o, "fontSize", d.fontSize))
                } else {
                    d.fontScale
                }
                // Old-set migration: old theme(sepia/white/dark) has no scheme/bgOverride → map into the new color scheme
                //  dark(dark night)→night full set; white(light)/sepia(parchment)→day scheme + background override
                val hasScheme = o.containsKey("scheme")
                val hasBg = o.containsKey("bgOverride")
                val legacyTheme = SettingsJson.optString(o, "theme", "sepia")
                val colorTheme = SettingsJson.optString(o, "colorTheme", d.colorTheme).let {
                    if (it in setOf("system", "light", "dark")) it else d.colorTheme
                }
                val scheme = if (hasScheme) SettingsJson.optString(o, "scheme", d.scheme)
                else if (legacyTheme == "dark") "night" else d.scheme
                val bgOverride = when {
                    hasBg -> SettingsJson.optString(o, "bgOverride", d.bgOverride)
                    legacyTheme == "white" -> "#ffffff"
                    legacyTheme == "sepia" -> "#f4f2ec"
                    else -> d.bgOverride
                }
                // v5：阅读主题「原书」独立成键（不再用「底色为空」兼任）。旧档没有这个键——
                // 底色为空即老语义的原书；显式选过颜色（bgOverride 非空）的存档保持具体主题，
                // 升级前后外观不变。
                val readingThemeOriginal = if (o.containsKey("readingThemeOriginal")) {
                    SettingsJson.optBoolean(o, "readingThemeOriginal", d.readingThemeOriginal)
                } else {
                    bgOverride.isBlank()
                }
                // Old-set migration: old margin(compact/normal/wide) line-width presets → new per-direction independent px (compact = large margin, wide = small margin)
                val hasMargin = o.containsKey("marginTop") || o.containsKey("marginBottom") || o.containsKey("marginLeft") || o.containsKey("marginRight")
                val legacyMargin = SettingsJson.optString(o, "margin", "")
                val marginTop = if (hasMargin) SettingsJson.optInt(o, "marginTop", d.marginTop)
                else when (legacyMargin) { "compact" -> 40; "wide" -> 16; else -> d.marginTop }
                val marginBottom = if (hasMargin) SettingsJson.optInt(o, "marginBottom", d.marginBottom)
                else when (legacyMargin) { "compact" -> 40; "wide" -> 16; else -> d.marginBottom }
                val marginLeft = if (hasMargin) SettingsJson.optInt(o, "marginLeft", d.marginLeft)
                else when (legacyMargin) { "compact" -> 48; "wide" -> 16; else -> d.marginLeft }
                val marginRight = if (hasMargin) SettingsJson.optInt(o, "marginRight", d.marginRight)
                else when (legacyMargin) { "compact" -> 48; "wide" -> 16; else -> d.marginRight }
                ReaderSettings(
                    theme = SettingsJson.optString(o, "theme", d.theme),
                    fontSize = SettingsJson.optInt(o, "fontSize", d.fontSize),
                    // 行距：旧档里必有值（旧默认 1.5），新模型「没配」= null；旧 1.5 视为没配（§5-3），
                    // 否则升级瞬间会把所有书的行高压回 1.5、读不到书自己的行高。
                    lineSpacing = SettingsJson.optDoubleOrNull(o, "lineSpacing")?.takeIf { it != 1.5 },
                    // 首行缩进是本书私有：全局档里即使残留旧键也不读（书没设过 = 不发声明）。
                    // 段间距：新模型存绝对值 em（0..2）；> 2 的值只可能是旧档百分比（0..1000，
                    // 100 = 原书节奏），就地按旧口径迁移（100 → null，其余 ÷100 夹到 0..2）。
                    paragraphSpacing = SettingsJson.optDoubleOrNull(o, "paragraphSpacing")?.let {
                        if (it > 2.0) legacyParagraphSpacingPercentToEm(it) else it.coerceIn(0.0, 2.0)
                    },
                    paragraphGap = SettingsJson.optDouble(o, "paragraphGap", d.paragraphGap),
                    // 字间距：旧档的 0 就是「不加字距」（当时的默认值）⇒ 按没配处理，
                    // 让书自带的 letter-spacing 生效；非 0 的显式档位原样保留。
                    letterSpacing = SettingsJson.optDoubleOrNull(o, "letterSpacing")?.takeIf { it != 0.0 },
                    marginTop = marginTop,
                    marginBottom = marginBottom,
                    marginLeft = marginLeft,
                    marginRight = marginRight,
                    fontBody = SettingsJson.optString(o, "fontBody", d.fontBody),
                    fontTitle = SettingsJson.optString(o, "fontTitle", d.fontTitle),
                    fontCode = SettingsJson.optString(o, "fontCode", d.fontCode),
                    fontSerif = SettingsJson.optString(o, "fontSerif", d.fontSerif),
                    fontSans = SettingsJson.optString(o, "fontSans", d.fontSans),
                    fontKaiti = SettingsJson.optString(o, "fontKaiti", d.fontKaiti),
                    fontFangsong = SettingsJson.optString(o, "fontFangsong", d.fontFangsong),
                    useUserScripts = SettingsJson.optBoolean(o, "useUserScripts", d.useUserScripts),
                    // 旧档的「翻页动画」总开关只有开/关两态：关掉的那份迁成「无动画」，
                    // 开着的（或从没写过这个键的）照它存的模式读。旧面板允许「关掉动画」与
                    // 「卷曲模式」并存，那种存档按读者当时的实际观感（没有动画）迁。
                    pageAnimationMode = when {
                        o.containsKey("pageAnim") && !SettingsJson.optBoolean(o, "pageAnim", true) -> "none"
                        o.containsKey("pageAnimationMode") -> SettingsJson.optString(o, "pageAnimationMode", d.pageAnimationMode)
                        // 旧开关打开但没存模式：当年就是滑动模式，不能因平台预设改成无动画而变没。
                        o.containsKey("pageAnim") -> "slide"
                        else -> d.pageAnimationMode
                    },
                    autoContinue = SettingsJson.optBoolean(o, "autoContinue", d.autoContinue),
                    pageNum = SettingsJson.optBoolean(o, "pageNum", d.pageNum),
                    showToolbarBookmark = SettingsJson.optBoolean(o, "showToolbarBookmark", d.showToolbarBookmark),
                    showToolbarNote = SettingsJson.optBoolean(o, "showToolbarNote", d.showToolbarNote),
                    showToolbarRevision = SettingsJson.optBoolean(o, "showToolbarRevision", d.showToolbarRevision),
                    showToolbarReview = SettingsJson.optBoolean(o, "showToolbarReview", d.showToolbarReview),
                    showToolbarNight = SettingsJson.optBoolean(o, "showToolbarNight", d.showToolbarNight),
                    // Old-key migration: coverProportional(false=stretch) → coverStretch(true=stretch), inverted.
                    coverStretch = if (o.containsKey("coverStretch")) {
                        SettingsJson.optBoolean(o, "coverStretch", d.coverStretch)
                    } else if (o.containsKey("coverProportional")) {
                        !SettingsJson.optBoolean(o, "coverProportional", false)
                    } else {
                        d.coverStretch
                    },
                    fontScale = fontScale,
                    colorTheme = colorTheme,
                    shelfCoverSize = SettingsJson.optInt(o, "shelfCoverSize", d.shelfCoverSize).coerceIn(0, 100),
                    remoteCoverSize = SettingsJson.optInt(o, "remoteCoverSize", d.remoteCoverSize).coerceIn(0, 100),
                    scheme = scheme,
                    bgOverride = bgOverride,
                    fgOverride = SettingsJson.optString(o, "fgOverride", d.fgOverride),
                    readingThemeOriginal = readingThemeOriginal,
                    // `useOriginalStyle` 已退役（P2）：旧档 true 等价于「原书设置」，直接折进 layoutTheme。
                    layoutTheme = if (SettingsJson.optBoolean(o, "useOriginalStyle", false)) "original"
                    else SettingsJson.optString(o, "layoutTheme", d.layoutTheme),
                    brightness = SettingsJson.optInt(o, "brightness", d.brightness),
                    brightnessFollowSystem = SettingsJson.optBoolean(o, "brightnessFollowSystem", d.brightnessFollowSystem),
                    brightnessOffset = SettingsJson.optInt(o, "brightnessOffset", d.brightnessOffset),
                    eyeProtectionLevel = SettingsJson.optInt(o, "eyeProtectionLevel", d.eyeProtectionLevel),
                    brightnessGestureLeft = SettingsJson.optBoolean(o, "brightnessGestureLeft", d.brightnessGestureLeft),
                    brightnessGestureRight = SettingsJson.optBoolean(o, "brightnessGestureRight", d.brightnessGestureRight),
                    brightnessGestureTwo = SettingsJson.optBoolean(o, "brightnessGestureTwo", d.brightnessGestureTwo),
                    showHiddenFonts = SettingsJson.optBoolean(o, "showHiddenFonts", d.showHiddenFonts),
                    fontWeightAnchors = SettingsJson.optWeightAnchors(o, "fontWeightAnchors"),
                    fontWeightAnchorsBySlot = SettingsJson.optWeightAnchorsMap(o, "fontWeightAnchorsBySlot", d.fontWeightAnchorsBySlot),
                    highlightColorSlots = migrateHighlightColorSlots(
                        SettingsJson.optIntList(o, "highlightColorSlots", d.highlightColorSlots),
                        SettingsJson.optInt(o, "schemaVersion", 0),
                    ),
                    underlineColorSlots = SettingsJson.optIntList(o, "underlineColorSlots", d.underlineColorSlots),
                    highlightDefaultSlot = SettingsJson.optInt(o, "highlightDefaultSlot", d.highlightDefaultSlot)
                        .coerceIn(0, d.highlightColorSlots.lastIndex),
                    underlineDefaultSlot = SettingsJson.optInt(o, "underlineDefaultSlot", d.underlineDefaultSlot)
                        .coerceIn(0, d.underlineColorSlots.lastIndex),
                    annotationLastKind = SettingsJson.optString(o, "annotationLastKind", d.annotationLastKind),
                    annotationLastLineStyle = SettingsJson.optString(o, "annotationLastLineStyle", d.annotationLastLineStyle),
                    noteFont = SettingsJson.optString(o, "noteFont", d.noteFont),
                    // 0 = 跟随字族默认；未知/越界值一律按「没选」处理，不让脏档把旁注画成怪字重。
                    noteFontWeight = SettingsJson.optInt(o, "noteFontWeight", d.noteFontWeight)
                        .takeIf { it in 100..900 } ?: 0,
                    noteFontScale = SettingsJson.optDouble(o, "noteFontScale", d.noteFontScale.toDouble())
                        .toFloat().coerceIn(MIN_NOTE_FONT_SCALE, MAX_NOTE_FONT_SCALE),
                    noteEmbed = SettingsJson.optBoolean(o, "noteEmbed", d.noteEmbed),
                    noteCollapseAll = SettingsJson.optBoolean(o, "noteCollapseAll", d.noteCollapseAll),
                    noteBorder = SettingsJson.optBoolean(o, "noteBorder", d.noteBorder),
                    noteBackground = SettingsJson.optBoolean(o, "noteBackground", d.noteBackground),
                    noteTextSameColor = SettingsJson.optBoolean(o, "noteTextSameColor", d.noteTextSameColor),
                    exportNotes = SettingsJson.optBoolean(o, "exportNotes", d.exportNotes),
                    exportBookSettings = SettingsJson.optBoolean(o, "exportBookSettings", d.exportBookSettings),
                    exportBookmarks = SettingsJson.optBoolean(o, "exportBookmarks", d.exportBookmarks),
                    exportRevisions = SettingsJson.optBoolean(o, "exportRevisions", d.exportRevisions),
                    exportRevisionsIntoText = SettingsJson.optBoolean(o, "exportRevisionsIntoText", d.exportRevisionsIntoText),
                    cjkLatinSpacing = migrateCjkLatinSpacing(
                        SettingsJson.optDouble(o, "cjkLatinSpacing", d.cjkLatinSpacing),
                        SettingsJson.optInt(o, "schemaVersion", 0),
                    ),
                    adjacentPunctSingleWidth = SettingsJson.optBoolean(o, "adjacentPunctSingleWidth", d.adjacentPunctSingleWidth),
                    textCoverageLut = SettingsJson.optBoolean(o, "textCoverageLut", d.textCoverageLut),
                    cffStemDarkening = SettingsJson.optBoolean(o, "cffStemDarkening", d.cffStemDarkening),
                    // 宋体横画增强已并入单个幅度滑块（0..1，0 = 关闭）：旧实验格式带已删除的
                    // 独立开关 `songtiHorizontalEmbolden`，整组作废回到新默认 0。
                    songtiHorizontalEmboldenStrength = migrateSongtiHorizontalEmboldenStrength(o, d.songtiHorizontalEmboldenStrength),
                    schemaVersion = CURRENT_SCHEMA_VERSION,
                )
            } catch (_: Exception) {
                DEFAULT
            }
        }
    }
}
/**
 * 翻页模式的平台预设：桌面默认无动画（键盘/滚动式翻页不必承担动画开销），安卓默认滑动。
 * 真正的平台差异只放在各平台 actual；共享设置逻辑一律读 [ReaderSettings.DEFAULT]。
 */
expect fun defaultPageAnimationMode(): String

/**
 * 宋体横画增强幅度读档：新语义只有 `songtiHorizontalEmboldenStrength`（0..3，0 = 关闭）。
 * 旧实验格式还带独立开关 `songtiHorizontalEmbolden`：整组作废，回到新默认（0），避免旧档
 * 默认幅度 1.0 在开关关着时误开增强，也避免旧开关键名留在新存档里。
 * 越界夹到 [MIN_SONGTI_EMBOLDEN_STRENGTH, MAX_SONGTI_EMBOLDEN_STRENGTH]，非法值回落默认。
 */
private fun migrateSongtiHorizontalEmboldenStrength(o: JsonObject, default: Float): Float {
    if (o.containsKey("songtiHorizontalEmbolden")) return default
    val raw = SettingsJson.optDoubleOrNull(o, "songtiHorizontalEmboldenStrength")?.toFloat()
        ?: return default
    if (!raw.isFinite()) return default
    return raw.coerceIn(ReaderSettings.MIN_SONGTI_EMBOLDEN_STRENGTH, ReaderSettings.MAX_SONGTI_EMBOLDEN_STRENGTH)
}

/**
 * 段间距旧档（百分比 0..1000，100 = 原书节奏）→ 新模型绝对值 em（0..2）。
 *
 * 只在**一次性迁移**（`legacy` / `books.version` 升级那一次）调用；之后存档里的数就是 em。
 * 映射口径：100% 等于「不覆盖」⇒ `null`（书自己生效，面板显示原书实测值）；其余按 1% = 0.01em
 * 折算后夹到滑块范围 0..2（旧档 150% → 1.5em，50% → 0.5em，300% 以上一律 2em）。
 */
internal fun legacyParagraphSpacingPercentToEm(percent: Double?): Double? =
    percent?.let { if (it == 100.0) null else (it / 100.0).coerceIn(0.0, 2.0) }
