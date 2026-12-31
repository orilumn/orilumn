package orilumn.reader.engine.skia

import orilumn.reader.engine.css.FontRun
import orilumn.reader.engine.laying.SoftHyphenBreakSource
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.laying.BaselineShift
import orilumn.reader.engine.laying.BreakOpportunitySet
import orilumn.reader.engine.laying.CodeKinsokuBreakSource
import orilumn.reader.engine.laying.BrokenLine
import orilumn.reader.engine.laying.BreakOpportunitySource
import orilumn.reader.engine.laying.CodeIdentifierBreakSource
import orilumn.reader.engine.laying.CodePlainWordHyphenationSource
import orilumn.reader.engine.laying.EnglishHyphenationSource
import orilumn.reader.engine.laying.InlineBoxEdge
import orilumn.reader.engine.laying.InlineBoxRun
import orilumn.reader.engine.laying.inlineBoxEdges
import orilumn.reader.engine.laying.inlineBoxLeadInsetPx
import orilumn.reader.engine.laying.KinsokuBreakSource
import orilumn.reader.engine.laying.ParagraphBreaker
import orilumn.reader.engine.laying.RegionScopedBreakSource
import orilumn.reader.engine.laying.isDocumentSpace
import orilumn.reader.engine.laying.lineHeightPx
import orilumn.reader.engine.laying.superscriptCharMask
import orilumn.reader.engine.text.preprocess.CjkLatinSpacing

/**
 * 自建断行器（排版层·上）——路线 B 的断行决策本体：量宽 → 断点集 → 贪心填充 → `List<BrokenLine>`。
 *
 * **只出「char 范围 + 行高」，不出任何几何**（S2(a) 定案）：行内几何归 [orilumn.reader.engine.laying.LineAligner]
 * 这个独立纯函数，本类零改动它、它也不依赖本类。接缝 [ParagraphBreaker] 的 3 个 `breakLines` 重载 +
 * `preferredWidth` + `minContentWidth` 一律沿用既有签名（S2 已冻结），本类是换实现不是换接口。
 *
 * 贪心的三条语义全部按 Skia 实测复刻（`docs/自建断行引擎-测试计划.md` §T1b，SkParagraph 0.144.6）：
 *
 *  1. **尾随文档空白悬挂**（UAX#14 LB SP）：换行判定看的是「扣掉行尾文档空白后的宽」，
 *     但空白仍留在行区间内（绘制侧要画它），**中间行同样如此**。
 *     实测「3 汉字 + 3 空格」@350 断在 `[0,6)`，即那 3 个空格入了行区间却只按 300 判定。
 *  2. **无空白折叠 / 无行首裁剪**：`"a  b"` 自然宽 = `"a b"` + 1 个空格宽；行首空格照算。
 *     SkParagraph 不做浏览器那套空白处理（实测锁死），故本类也不做。
 *     唯一例外是行首的 **U+3000 全角空格**：**现代 / 传统**排版风格下其 advance 在
 *     [SkiaRunMeasurer.advances] 出口置 0（缩进只由 CSS 决定；字符仍在文本里），**原书**下照常
 *     占宽（书没写 `text-indent` 时它就是缩进）。是否开启由 [bodyParagraphBreaker] 的调用方决定。
 *  3. **`\n` 硬断**：行区间不含 `\n`（归一化沿用旧 SkParagraph 断行器口径），行首若「预领」了
 *     `\n` 则跳过。**连续空行保留为真实行盒**（CSS 口径，`"a\n\nb"` 得 3 行；Q16 修复），
 *     但末尾一个未终结的换行不产幻影行。
 *
 * **R1 core**（长串/URL 断行，S2(c) 不接线 F11/F12 时的兜底语义）：无可用断点且该单元放不下时，
 * **每个位置都算断点 + 贪心填满**（不是「塞不下就溢出」）。唯一例外：溢出点在西文词内部时，
 * 词不是从行首起就退到整个词之前（复合词不在词素内部断），词从行首起只在装得下的音节点断并补 `-`。
 * 规格见 §2.2 的 R1 core 行为表。
 *
 * **量宽同源**（S2(a)）：宽度全部来自 [SkiaRunMeasurer]，与 S4 Aligner、S5 逐字绘制同一个取宽口。
 * 本类是生产**唯一**的断行实现：历史上与 SkParagraph 实现做过 T1 逐值等价对照，那套实现已随运行期开关一并删除。
 */
class InhouseParagraphBreaker(
    private val letterSpacingEm: Float,
    /**
     * CJK–Latin 自动间距（em）—— **断行侧的量宽必须把它算进版心**（[SkiaRunMeasurer.advances]
     * 的单一出口，见该方法 KDoc）。
     *
     * 由 [bodyParagraphBreaker] 传入。
     *
     * ## ⚠ 0 **不是**「关」——它是零间隙档（产品口径 2026-10-03 改）
     *
     * 本形参默认值 0，但 0 与其它档**同规则**：边界照检、作者手打的分隔空格**照吃**（画成零宽）、
     * 注入的间隙宽 = 0。见 [orilumn.reader.engine.text.preprocess.CjkLatinSpacing] 类 KDoc。
     */
    private val cjkLatinSpacingEm: Float = 0f,
    /**
     * 标点挤压上限（em，0 = 关）—— 单源常量 [PunctuationSqueeze.DEFAULT_MAX_EM]。
     *
     * 与 [cjkLatinSpacingEm] 的方向**相反**（那个是**注入**宽度、本项是**让出**宽度）：
     * 注入宽度必须两侧同进同退否则溢出裁字，让出宽度只可能让行变短 ⇒ 最坏是排得松一点，
     * **不可能超出版心**。
     */
    private val punctuationSqueezeMaxEm: Float = PunctuationSqueeze.DEFAULT_MAX_EM,
    /**
     * **行首全角空格（U+3000）不占宽**（默认关 = 照常占宽）。
     *
     * 由排版层按当前排版风格决定：[bodyParagraphBreaker] 的调用方在**现代 / 传统**传 `true`
     * （缩进只由 CSS `text-indent` 决定，手打的 `　　` 不叠加），**原书**传 `false`
     * （书没写 `text-indent` 时手打空格就是缩进）。见 [SkiaRunMeasurer.advances] 的同名形参。
     *
     * ⚠ 必须与绘制侧同一个值（绘制侧读 [DrawLine.ignoreLeadingFullWidthSpace]）：
     * 断行按零宽预留而绘制照宽落墨会右溢。
     */
    private val ignoreLeadingFullWidthSpace: Boolean = false,
    private val measurer: SkiaRunMeasurer = SkiaRunMeasurer(),
    /** 断点增强器（顺序无关，S2(b) 冻结的形状）。本轮只接禁则表一个 source；S7 只加 source。 */
    private val breakSources: List<BreakOpportunitySource> = listOf(KinsokuBreakSource),
) : ParagraphBreaker {

    /**
     * S7 + Q18：**代码语境**的 source 集 —— 整块代码（叶块 tag ∈ [CODE_TAGS]）与**行内代码 run**
     * （[codeInteriorMask] 掩码出的内区）**共用这一个**，保证「同一个引擎对同一种代码只给一套规则」。
     *
     * 组成：[CodeKinsokuBreakSource]（禁则 + 代码语境专属的「连续标点中间不断」否决，三张表与
     * 散文相同）+ 软连字符（[SoftHyphenBreakSource]，两个区都要 —— `&shy;` 是**作者显式写进正文的**
     * 断点意图，即使它出现在 `<code>` 里也是有意的）+ [CodeIdentifierBreakSource]
     * （标点簇之后 / 驼峰交界 / 英文数字交界）。**不给**音节断词：代码标识符按音节断是错的
     * （`parse_config_file` → `parse_con-fig_file`；见 [CodeIdentifierBreakSource] KDoc）。
     *
     * 行内代码**也**注入 [CodeIdentifierBreakSource]（Q18②，实测已定）：否则窄版心下 R1 会硬切在
     * 字母中间（`wrapping_add_w` ‖ `ith_capacity_c`），正是用户报的那一类难看。
     */
    private fun codeSources(): List<BreakOpportunitySource> =
        listOf(CodeKinsokuBreakSource) + SoftHyphenBreakSource + CodeIdentifierBreakSource

    /**
     * **行内** `<code>` run 内区的 source 集 = [codeSources] + [CodePlainWordHyphenationSource]。
     *
     * 多出来的那条只给「没有结构的独立英文单词」（`customers`）音节断点并补连字符；
     * 标识符（`wrapping_add` / `wrappingAdd` / `abc123`）被它自己的判据挡掉，仍走 [codeSources]。
     *
     * **只用于分区路径的内区**：整块代码（`<pre>` 等）仍走 [codeSources]，逐值零回归。
     */
    private fun inlineCodeSources(): List<BreakOpportunitySource> =
        codeSources() + CodePlainWordHyphenationSource

    /**
     * **散文语境**的 source 集：禁则 + 软连字符 + [EnglishHyphenationSource]（K-L 音节断点，R2 的落点）。
     *
     * S7：`lang` 未声明（空）时按 en —— 书库里绝大多数非中文段落是英文，
     * 且 [EnglishHyphenationSource.forLang] 对未加载语言退到 [NoHyphenation]（= R1 兜底），
     * 不会误用 en 表去断德语/法语词。真正按 `lang` 分表需要样式通道，见 docs 29g。
     */
    private fun proseSources(): List<BreakOpportunitySource> =
        breakSources + SoftHyphenBreakSource + EnglishHyphenationSource.forLang("en")

    /**
     * Q18：收集「代码 run」的下标区间，交给 [RegionScopedBreakSource.maskOf] 算位置掩码。
     *
     * ## 判据 = run 的 `tag` 落在 [CODE_TAGS]
     *
     * 与「整块代码」分支**同一个判据**（不是新的一套）：代码性在 CSS 里是元素属性，
     * 而本仓能拿到的最细粒度就是 [FontRun.tag]（[orilumn.reader.engine.laying.collectFontRuns]
     * 对文本节点取 `node.parent?.tag` ⇒ `<code>` 里的文本 run 正是 `tag = "code"`；已实测确认）。
     *
     * **刻意不用 `run.monospace` 作为判据**：那会把「非代码但等宽」的文本（作者手写
     * `font-family: monospace` 的 `<span>`）也切进代码规则，而本仓对那类文本没有断词口径的裁决。
     * 宁可漏（退回散文规则 = 现状），不可误判。
     *
     * ## 「哪些位置算内区」的判据不在本类
     *
     * 在 [RegionScopedBreakSource.maskOf]（两侧字符都在代码内 ⇒ 边界归外区）。本类只负责
     * 「哪些**字符**是代码」。分家是因为那条判据**在生产版心下观察不到**（`&&` 与 `||` 只在
     * min-content 单元内部有别，而生产恒有 `widthPx ≥ ceil(minContentWidth)`），
     * 只有断点集层能钉住它 ⇒ 判据必须落在可单测的那一侧。
     *
     * @return `null` = 整段没有任何代码 run（调用点直接走整段老路径，热路径零额外开销）。
     */
    private fun codeInteriorMask(n: Int, fontRuns: List<FontRun>): BooleanArray? {
        if (fontRuns.isEmpty()) return null
        val spans = ArrayList<IntRange>(2)
        for (r in fontRuns) {
            if (r.tag == null || r.tag !in CODE_TAGS) continue
            if (r.endExclusive <= r.start) continue
            spans.add(r.start until r.endExclusive)
        }
        return RegionScopedBreakSource.maskOf(n, spans)
    }

    /**
     * Q18 接线点（断点集的唯一入口）。三条路径：
     *
     * 1. **叶块本身就是代码**（tag ∈ [CODE_TAGS]）→ 整段 [codeSources]，**不分区**。
     *    刻意不分区：`<pre>` 里可以嵌 `<em>`/`<span>`（那些 run 的 tag 不是代码 tag），
     *    一旦分区它们就会落进散文规则、被音节断词切开 —— 而 `pre` 整块都是代码，**不能**切。
     * 2. **有行内代码 run** → [RegionScopedBreakSource] 按 [codeInteriorMask] 分区，
     *    内区用 [inlineCodeSources]（标识符断点 + 独立英文单词的音节断点）。
     * 3. **都没有** → 整段 [proseSources]（与本轮改动前**逐值相同**，普通段落零回归）。
     *
     * 已知缺口（不在本轮）：`class="highlight"` 的代码块 tag 仍是 `p`，靠 tag 判不出来 ——
     * 要读 `class`/`style`，登记在 docs 29g。
     */
    private fun breakOpportunities(
        text: CharSequence,
        tag: String?,
        fontRuns: List<FontRun>,
        forbidden: BooleanArray?,
    ): BreakOpportunitySet {
        val base = if (tag != null && tag in CODE_TAGS) {
            BreakOpportunitySet.of(text, codeSources())
        } else {
            val mask = codeInteriorMask(text.length, fontRuns)
            if (mask == null) {
                BreakOpportunitySet.of(text, proseSources())
            } else {
                BreakOpportunitySet.of(
                    text,
                    listOf(RegionScopedBreakSource(mask, inner = inlineCodeSources(), outer = proseSources())),
                )
            }
        }
        return if (forbidden != null) base.withoutForbidden(forbidden) else base
    }

    private companion object {
        /**
         * **代码/技术文本语境**的 HTML tag，命中则注入 [CodeIdentifierBreakSource] 而非音节断词。
         *
         * **判据 = 本仓 `ua.css` 实际给它 `font-family: monospace`**，逐条核对过：
         * `code, kbd, samp, tt, pre { font-family: monospace; }`（ua.css:61）。
         *
         * - `code` 代码片段 —— 语料 **26229** 处（最常见）
         * - `pre` 预格式化块 —— 语料 **2021** 处
         * - `kbd` 键盘输入 —— 语料 14 处
         * - `tt` 老式打字机文本、`samp` 程序输出 —— 本仓语料 0 处，
         *   但**书商转换器爱用老标签**，同样要进。
         *
         * ## 刻意排除的（**第一版凭「浏览器也这么定」印象加错，逐条核对 ua.css 后删掉**）
         *
         * - `var` —— ua.css:40 给的是 `dfn, cite, var { font-style: italic }`，
         *   **斜体而非等宽**。它装的是数学变量名（`width`），按音节断词才对；
         *   给它强加驼峰规则（`maxWidth` 当标识符）是误判。
         * - `data` —— ua.css 里**没有**任何规则，凭想象加的。
         * - `acronym` / `abbr` —— 语料 585 / 39 处，但是**术语缩写**而非代码
         *   （浏览器也只给 `abbr` 加虚线下划线）。误判会给 `HTTP` 这类词禁掉音节断词。
         *
         * ## `pre` 的 white-space 是 `pre-wrap` 不是 `pre`（有意偏离浏览器）
         *
         * 浏览器标准是 `pre`（长行不折、靠横向滚动），本项目要 `pre-wrap`（长行仍按版心折行）
         * ——分页阅读器没有横向滚动条，`pre` 语义是「保留格式」而非「禁止折行」，
         * 一行 200 字符的代码必须能折否则被裁掉。
         * **⇒ `pre-wrap` 满足 `WhiteSpaceNormalize.wraps() == true` ⇒ `pre` 的断行器会被调用，
         * 本 source 对 `pre` 有效**（曾因误以为「本仓没有 UA 样式表」而给出同一结论，理由是错的）。
         *
         * ⚠ **不要再拿 `ua.css:32` 的 `pre { white-space: pre-wrap; }` 当依据**：
         * UA 是最低优先级、书一声明就压过它。真书《Rust 程序设计语言》
         * （`book_1790865097552.epub` / `OEBPS/Styles/stylesheet.css:144`）写的正是
         * `pre code { white-space: nowrap; }` —— 合法值、照做、整个代码块连成一段并被裁。
         * 真正保证 `pre` 子树拿到 `pre-wrap` 的是**级联层**的
         * `StyleComputer.resolveWhiteSpace`（预格式化语境里把 `pre`/`nowrap` 降级成 `pre-wrap`）。
         *
         * ## 判据的另一面：`class` 通道不存在
         *
         * `class="language-*"` / `class="highlight"` 这类**类名**标记判不出来
         * （[ParagraphBreaker.breakLines] 签名被 S2 冻结，没有 class 形参）。
         * 实测语料里 `code`+`pre` 已覆盖 28000+ 处代码块，剩下的漏网形态已登记 docs 29g。
         */
        val CODE_TAGS = setOf("pre", "code", "kbd", "samp", "tt")

        /**
         * 断点回退历史长度（[greedy] 一次最多往回看几个断点）。
         *
         * 理论下限是 **2**：连续 K-L 断点间距 ≥2 字符，而「最近断点装不下」的 `hang` 窗口宽度
         * 只有一个连字符宽（≈1 字符），故连续失败至多 1 个。取 4 兜住字距 / 混合字体下的抖动。
         * 退到底仍装不下 → R1 core（不溢出），**安全兜底不会退化**。
         */
        const val OPP_HISTORY = 4
    }

    /**
     * max-content 宽（px）—— **Q6：表格 auto 分列的列宽量真测量**（本类曾无覆写，落回接口
     * 默认桩 `text.length * fontSizePx`，实测 Latin 2.49x / URL 2.09x，于是两侧列宽被迫钉回 Skia）。
     *
     * ## 为什么是 [SkiaRunMeasurer.naturalWidth] 而不是「再排一遍」
     *
     * max-content 的定义是「**不折行**时的整段宽」，而本类的 [breakLines] 在 [widthPx] 内必然折行，
     * 拿它量等于把「排版结果」当「内容固有宽度」，是另一个量。
     * [SkiaRunMeasurer.naturalWidth] 走的是**与断行完全相同的 `advances` 单源**（逐码本 × 逐字形回退），
     * 差别只是**不施加版心宽、不找断点** —— 即「同一批字形宽，加起来」。
     * ⇒ 因此本方法与 [breakLines] **量源同源**，不存在「量宽走一条、排版走另一条」的分叉。
     *
     * ## 标点挤压：max-content **不减**它（2026-10-03 第 2 条，逆转上一轮）
     *
     * 挤压只在「不挤就会把词切坏」时发生（见 [greedy]），而 max-content 的定义是「整段排成一行」——
     * 一行即段落末行，无断点决策 ⇒ 那一行的挤压比例恒为 0 ⇒ 这里也不该减。详见方法体内的注释。
     *
     * ## `tag` 传 `null` 而不是原样传下去
     *
     * 与旧 SkParagraph 实现同口径（那里 `paragraphStyle(..., tag = null, ...)`）。
     * 表格格子的 `mono` 已由调用方 `NormalFlowLayout.tableCellPref` 算成
     * `style.monospace || tag == "pre"` 并**显式传进 `monospace` 形参**，
     * 此处再按 `tag` 二次判定会让 `pre` 格被重复施加。
     *
     * ## 与 Skia 侧不可避免的差：整形 vs 不整形
     *
     * Skia 侧走 HarfBuzz（有 kern / liga），本方法走裸 cmap ⇒ 本方法**永不窄于** Skia 侧
     * （整形缺口全为负，见 `docs/TODO-未尽事宜.md` Q5）。差值量级由
     * `TableColumnWidthRealMeasureTest` 钉住（Latin 每万字符 25–32 处 kern，最大 −3.52px @ Times New Roman）。
     * 方向是**偏宽**，符合 [ParagraphBreaker.preferredWidth] 契约里「永不窄于实需」那一句。
     */
    override fun preferredWidth(
        text: CharSequence,
        fontSizePx: Float,
        families: List<String>,
        weight: Int,
        italic: Boolean,
        monospace: Boolean,
        fontRuns: List<FontRun>,
        inlineBoxRuns: List<InlineBoxRun>,
    ): Float {
        if (text.isEmpty()) return 0f
        val gaps = CjkLatinSpacing.gaps(text, cjkLatinSpacingEm, fontRuns)
        // 行内盒横向推进：与断行同一个 `advances` 出口（量画同源）；起始于叶首字符的左边内边距
        // 不在 edges 里，单列补回（`inlineBoxInsetTotalPx` 与「edges 之和 + lead」恒等）。
        val edges = inlineBoxEdges(text.length, inlineBoxRuns)
        val adv = measurer.advances(
            text, fontSizePx, letterSpacingEm, null, families, weight, italic, monospace, fontRuns, gaps, edges,
            ignoreLeadingFullWidthSpace = ignoreLeadingFullWidthSpace,
        )
        var sum = inlineBoxLeadInsetPx(inlineBoxRuns)
        for (a in adv) sum += a
        // ⚠ **这里刻意不减挤压额度**（产品裁决 2026-10-03 第 2 条，2026-10-03 反转了上一轮的口径）。
        //
        // 上一轮加过一次（KDoc 记着「实测版心 700 量出 706.2265」），那是在「额度全额上」的老口径下：
        // 断行侧按挤后的宽度判「放得下」、max-content 按没挤的答「放得下」，两侧两套答案 ⇒ 画比量宽。
        // 改写后这个前提**不成立**了：挤压只在「不挤就会把词切坏」时才发生（见 [greedy]），
        // 而 **max-content 的定义就是「整段排成一行」** —— 一行 = 段落末行 = 没有断点决策，
        // ⇒ 断行侧那个比例恒为 0、绘制侧也就恒不挤（画侧 ③ 要求 JUSTIFY 且非末行，见 [LineAligner]）。
        // ⇒ 两侧此刻**同为「不挤」**，这里不减才是对的。
        //
        // 反过来若哪天有人在此减了额度，而断行侧并不挤，就会重新长出「画比量宽」的分叉 ——
        // 症状与上一轮完全相同（版心 700 量出 706），所以这一条必须与 `greedy` 的口径**一起**看。
        return sum
    }

    override fun breakLines(
        text: CharSequence,
        fontSizePx: Float,
        lineHeightRatio: Float,
        widthPx: Int,
        alignment: TextAlign,
        tag: String?,
        families: List<String>,
        weight: Int,
        italic: Boolean,
        monospace: Boolean,
    ): List<BrokenLine> =
        breakLines(text, fontSizePx, lineHeightRatio, widthPx, alignment, tag, families, weight, italic, monospace, 0f, emptyList())

    override fun breakLines(
        text: CharSequence,
        fontSizePx: Float,
        lineHeightRatio: Float,
        widthPx: Int,
        alignment: TextAlign,
        tag: String?,
        families: List<String>,
        weight: Int,
        italic: Boolean,
        monospace: Boolean,
        firstLineIndentPx: Float,
    ): List<BrokenLine> =
        breakLines(text, fontSizePx, lineHeightRatio, widthPx, alignment, tag, families, weight, italic, monospace, firstLineIndentPx, emptyList())

    override fun breakLines(
        text: CharSequence,
        fontSizePx: Float,
        lineHeightRatio: Float,
        widthPx: Int,
        alignment: TextAlign,
        tag: String?,
        families: List<String>,
        weight: Int,
        italic: Boolean,
        monospace: Boolean,
        firstLineIndentPx: Float,
        fontRuns: List<FontRun>,
        baselineShifts: List<BaselineShift>,
    ): List<BrokenLine> =
        breakLines(
            text, fontSizePx, lineHeightRatio, widthPx, alignment, tag, families, weight, italic, monospace,
            firstLineIndentPx, fontRuns, baselineShifts, emptyList(),
        )

    override fun breakLines(
        text: CharSequence,
        fontSizePx: Float,
        lineHeightRatio: Float,
        widthPx: Int,
        alignment: TextAlign,
        tag: String?,
        families: List<String>,
        weight: Int,
        italic: Boolean,
        monospace: Boolean,
        firstLineIndentPx: Float,
        fontRuns: List<FontRun>,
        baselineShifts: List<BaselineShift>,
        inlineBoxEdges: List<InlineBoxEdge>,
    ): List<BrokenLine> = breakLines(
        text, fontSizePx, lineHeightRatio, widthPx, alignment, tag, families, weight, italic, monospace,
        firstLineIndentPx, fontRuns, baselineShifts, inlineBoxEdges, emptyMap(),
    )

    override fun breakLines(
        text: CharSequence,
        fontSizePx: Float,
        lineHeightRatio: Float,
        widthPx: Int,
        alignment: TextAlign,
        tag: String?,
        families: List<String>,
        weight: Int,
        italic: Boolean,
        monospace: Boolean,
        firstLineIndentPx: Float,
        fontRuns: List<FontRun>,
        baselineShifts: List<BaselineShift>,
        inlineBoxEdges: List<InlineBoxEdge>,
        lineIndents: Map<Int, Float>,
    ): List<BrokenLine> {
        val n = text.length
        if (n == 0) return emptyList()
        if (widthPx <= 0) {
            // 退化路径：与旧 SkParagraph 实现同口径 —— 整段一行（零宽/非法版心护栏）。
            return listOf(BrokenLine(0 until n, lineHeightPx(fontSizePx, lineHeightRatio)))
        }
        // 基线位移不改宽度；但上标字符不得落下一行开头（断点禁则，见 superscriptCharMask）。
        val superscript = superscriptCharMask(n, baselineShifts)

        // 混排字距的间隙与行内盒横向推进都在这里被算进 `adv`（[SkiaRunMeasurer] 的出口单点）——
        // **不在别处**：断行要预留版心、绘制要落在同一批字位上，两者必须走同一个取宽口（量画同源，教训 ⑩）。
        val gaps = CjkLatinSpacing.gaps(text, cjkLatinSpacingEm, fontRuns)
        val adv = measurer.advances(
            text, fontSizePx, letterSpacingEm, tag, families, weight, italic, monospace, fontRuns, gaps,
            inlineBoxEdges,
            ignoreLeadingFullWidthSpace = ignoreLeadingFullWidthSpace,
        )
        // 首行可用宽直接扣缩进 —— 旧 SkParagraph 实现那段「TextIndent 整段单行快捷路径」的
        // R1 补偿在新实现下自然消失（本类没有那条快捷路径，首行从一开始就按 CSS 语义排）。
        val headPx = widthPx - firstLineIndentPx
        if (headPx <= 0f) {
            // 缩进已吃满版心：整段一行（再细分只会每行都放不下一个字符）。
            return listOf(BrokenLine(0 until n, lineHeightPx(fontSizePx, lineHeightRatio)))
        }
        val opp = breakOpportunities(text, tag, fontRuns, superscript)
        val hyphenW = hyphenWidths(
            n, opp, fontSizePx, letterSpacingEm, tag, families, weight, italic, monospace, fontRuns,
        )
        // 标点挤压的**预留**（与 [LineAligner] 画侧同一个 [PunctuationSqueeze.widths]）。
        // ⚠ 必须在**整段**上算而不是按行算：S 是「位置」的属性，与行怎么切无关；
        //   按行算则两侧的分段边界可能不同（行是由本方法切的）⇒ 同一位置两个 S ⇒ 量画失配。
        val squeezeW = PunctuationSqueeze.widths(
            text, 0, n, adv, 0, measurer, fontSizePx, letterSpacingEm,
            tag, families, weight, italic, monospace, fontRuns, punctuationSqueezeMaxEm,
        )
        return greedy(
            text, adv, n,
            headPx = headPx,
            restPx = widthPx.toFloat(),
            opp = opp,
            hyphenW = hyphenW,
            squeezeW = squeezeW,
            targetLh = lineHeightPx(fontSizePx, lineHeightRatio),
            widthPx = widthPx,
            superscript = superscript,
            lineIndents = lineIndents,
        )
    }

    /**
     * **逐断点算出「若在该处断开、要补的连字符有多宽」**（数组与 `adv` 同长，非断词点为 0）。
     *
     * ## 为什么断行侧必须预留（不能只在绘制侧补画）
     *
     * 行尾那个连字符是**真实占版心的墨**。不预留的话，断行器会认为 `hyphen|ation` 放得下，
     * 画完连字符就**超出版心** —— 而分页阅读器没有横向滚动条，超出部分被页面裁掉 = 内容丢失
     * （同 `NoLineExceedsContentWidthTest` 钉的硬约束）。
     *
     * ## 为什么**不能**把连字符宽焊进 `adv[i-1]`（第一版就这么写，实测被打脸）
     *
     * `adv[i-1]` 是**行内任意位置都会累计**的量：一条行里若含有 3 个断词点，
     * 焊进去就等于**三份**连字符宽全被算进这一行，哪怕这一行只在**其中一处**断开。
     * 实测后果：`line count fairness holds on production configurations`
     * 的最差单格比值从 1.500 涨到 **2.0**（URL 格 360px 从 1 行变 2 行）、
     * 行数比值 0.9924 → 1.0102 —— 明明放得下却提前断行，正是这条的实现错误。
     *
     * ⇒ 正确形态是**独立数组，只在真正选中该断点的那一行生效**（见 [greedy]）。
     *
     * ## 软连字符（`&shy;`）与 K-L 断词共用这一个数组
     *
     * 区别只在**槽位**：SHY 的槽位是它自己那个字位（[LineAligner] 把 `adv[shySlot]`
     * 从 0 改成连字符宽），K-L 断词的槽位在行末之外。断行侧只管「宽多少」，不管画在哪。
     *
     * @return 长度 = `text.length`；下标 `j` = 「行尾是第 j 字、且此处可断词」时要补的宽，否则 0。
     */
    private fun hyphenWidths(
        n: Int,
        opp: BreakOpportunitySet,
        fontSizePx: Float,
        letterSpacingEm: Float,
        tag: String?,
        families: List<String>,
        weight: Int,
        italic: Boolean,
        monospace: Boolean,
        fontRuns: List<FontRun>,
    ): FloatArray {
        val out = FloatArray(n)
        // 缓存键必须覆盖**全部**决定 face 的参数：`<code>` 与正文字号相同但族不同，
        // 按字号单独缓存会让等宽段里的连字符按正文字体量宽（行尾对不齐）。
        val cache = HashMap<String, Float>()
        for (i in 1 until n) {
            if (!opp.isHyphenAt(i)) continue
            val at = i - 1
            val r = fontRuns.firstOrNull { it.start <= at && at < it.endExclusive }
            val size = r?.fontPxOr(fontSizePx) ?: fontSizePx
            val key = buildString {
                append(size.toRawBits()).append('\u0001')
                append(r?.tag ?: tag).append('\u0001')
                append(r?.families ?: families).append('\u0001')
                append(r?.weight ?: weight).append('\u0001')
                append(r?.italic ?: italic).append('\u0001')
                append(r?.monospace ?: monospace)
            }
            out[at] = cache.getOrPut(key) {
                measurer.hyphenWidthPx(
                    fontSizePx, letterSpacingEm, tag, families, weight, italic, monospace, fontRuns, at,
                )
            }
        }
        return out
    }

    /**
     * 贪心填充：单趟 O(n)，同时定「行尾」与「区间归一化」。
     *
     * 规则是**唯一自洽的那一条**——由 §T1b 的受控实测反推，不是照抄文档：
     *
     *  - **判定宽 = `[s, j)` 扣掉行尾文档空白后的宽**（UAX#14 LB SP 的尾随空白悬挂）：
     *    换行判定因此可以把行尾空格放进行区间又不占版心。**中间行同样成立**，不只段末。
     *  - **取「可达断点里最靠右、且装得下的那个」**：能填多宽填多宽，溢出则**从最近的断点起往回退**，
     *    退到第一个装得下的为止（**含它自己的连字符宽**），全都不装得下才落 R1 core。
     *    「往回退」不是可选项 —— 见下面「为什么必须回退」那条。
     *  - 行尾空白只扣**紧贴行尾的那一段**，行内空白照算。反例锁死这条：
     *    `填充填   填充填` @350 断在 `[0,6)`（"填充填␣␣␣" 判定宽 300），若把行内 3 个空格也免掉则断在 `[0,7)`。
     *  - **`\n` 硬断**，行区间不含它；行首「预领」的 `\n` 跳过 → `a\n\nb` 得 2 行不是 3 行。
     *  - **R1 core**：所有断点（含连字符）都装不下才在此断开（贪心填满，不是溢出）。
     *    但溢出点落在**西文词内部**时先守复合词纪律：词不是从行首起 ⇒ 退到整个词之前
     *    （`PowerShell` 不会被切成 `Pow` ‖ `erShell`）；词从行首起 ⇒ 只在装得下的 K-L 音节点断并补 `-`。
     *    见类 KDoc 的行为规格。
     *  - **断词断点的连字符宽只在「本行真断在那里」时计入**（[hyphenW]）：断点候选的判定宽
     *    是 `hang + hyphenW[brk-1]`，**不是**把连字符宽焊进 `adv`（第一版焊进 `adv` 导致
     *    一行里多个断词点被重复计宽、提前断行，实测最差单格比值 1.5→2.0，见 [hyphenWidths] KDoc）。
     *
     * ## 为什么「最近断点装不下」必须**往回退**，不能原地硬切（本轮实测抓到的真缺陷）
     *
     * 单槽 `lastOpp` 的写法是：`lastOppWidth > avail` 就直接落 R1 core（`brk = i`）。但
     * `hang <= avail` 恒成立（循环只在装得下时才 `hang = next`），故 `lastOppWidth > avail`
     * **只可能是「差一个连字符宽」**。而此时 `i` 往往**恰好等于 `lastOpp`**（`i` 就是那个
     * 装不下连字符的断点位置），于是产出一条 **「在断词点断开、却没有连字符」**的行 ——
     * 词看起来被硬切，正是用户报的「软连字符没有加，`dependen-`/`cies`、`com-`/`piled`
     * 两处都不加」。
     *
     * 实测（Rust 书 22 章、版心 1600）：`isHyphenAt(brk)=true` 却 `brkIsOpp=false` 共 **45 行**，
     * 全部形如 `gap = avail − lastOppWidth ∈ [−23, −1]`（只差 1~23px），例如
     * ```
     *   '…它就会返回 Re|'   avail=1600  hang=1596.98  hyW=24.66  gap=−21.64
     *   '…已定义 an|'       avail=1515.64  hang=1491.27  hyW=24.66  gap=−3.29
     * ```
     * ⇒ 字符本身装得下，只差一个连字符。**三个选项里只有「回退」是对的**：
     *  - 原地断、不给连字符（现状）：词被无声切坏，读者分不清是断词还是原文如此。
     *  - 原地断、给连字符：**超出版心 = 内容被裁**（分页阅读器硬错误，
     *    `NoLineExceedsContentWidthTest` 钉住）。
     *  - 往回退到上一个装得下的断点：CSS Text 3 §5.2 贪心的定义本身，浏览器亦如此。
     *
     * 回退深度 [OPP_HISTORY]：连续 K-L 断点间距 ≥2 个字符，而「装不下」的 `hang` 窗口宽度
     * 只有一个连字符宽（≈1 字符），故**连续失败最多 1 个**，2 就够。取 [OPP_HISTORY] 兜住
     * 字距/混合字体下的抖动；退到底仍装不下就是 R1 core（不溢出，安全兜底）。
     *
     * 不变量（`s` 行首 / `i` 待消费）：
     *  [hang] = `[s, i)` 扣掉**紧贴行尾的那一段**空白后的宽（UAX#14 LB SP）；**不含**连字符宽；
     *  [trail] = 紧贴行尾的那一段空白的宽（`hang` 加下一个字符时若该字符非空白，这段要并回来）；
     *  [oppIdx]/[oppW] = 本行已消费范围内**最近 [OPP_HISTORY] 个断点**及其判定宽
     *  （`hang + hyphenW[下标-1]`，断词断点的连字符**在这一行真的会出现**），按记录顺序；
     *  取断点时从**最新**往回扫，取第一个 `下标 > s 且 判定宽 <= avail` 的。
     */
    private fun greedy(
        text: CharSequence,
        adv: FloatArray,
        n: Int,
        headPx: Float,
        restPx: Float,
        opp: BreakOpportunitySet,
        hyphenW: FloatArray,
        /**
         * 标点挤压的逐位置额度（px，与 `adv` 同长同坐标；见 [PunctuationSqueeze.widths]）。
         *
         * 在 [greedy] 里**只做一件事**：`val w = adv[i] − squeezeW[i]`。
         * 不焊进 `adv` 本身，理由同 [hyphenW]：焊进去就得让断点记账、尾空白记账、
         * 以及 `preferredWidth` 三处同时改口径，漏一处就静默失配。
         */
        squeezeW: FloatArray,
        targetLh: Int,
        /** 版心宽（逐行缩进表按 `widthPx − 缩进` 算可用宽）。 */
        widthPx: Int,
        /** 上标字符掩码（非 null 时强制上标不落行首：禁断已过滤，R1 兜底回退到前一个正文一字）。 */
        superscript: BooleanArray? = null,
        /** 逐行缩进表（行首偏移 → 缩进；键 0 覆盖首行，缺省 = 首行用 headPx、余行用 restPx）。 */
        lineIndents: Map<Int, Float> = emptyMap(),
    ): List<BrokenLine> {
        val out = ArrayList<BrokenLine>(8)
        // 断点历史缓冲（整趟共用，逐行只重置计数）。定长：回退深度需求见 KDoc（2 就够，取 4 留抖动余量）。
        val oppIdx = IntArray(OPP_HISTORY)
        val oppW = FloatArray(OPP_HISTORY)
        // 本行逐位置的判定宽 `[s, p)`（[hang] 的历史快照）。R1 core 要退到「整个词之前」或
        // 「能连同连字符放下的音节点」时必须按位置量宽，不能拿溢出点那一个 `hang` 代替。
        // 整趟共用、逐行覆写；下标 `p` = 已消费 `[s, p)`，故 `prefixW[n]` 也要有槽位。
        val prefixW = FloatArray(n + 1)
        var s = 0
        var first = true
        while (s < n) {
            // 行首遇硬换行 = **空行**（连续换行之间的空段）⇒ 产出一行**零宽**行。
            //
            // ⚠ 早前的写法是 `s++; continue` —— 不产出任何行 ⇒ `pre code` 块里的空行**全部消失**
            //   （用户真机报）。根因不是渲染层：`LineAligner` 对零宽行正常返回空 `Placement`，
            //   `DrawLineBuilder` 也不丢零宽行，**零宽空行一旦被生产出来就能正常画**。
            //   而且 `WhiteSpaceBreak.breakLeafLines` 的**不折行分支**（`PRE`/`NOWRAP`）一直
            //   就是这么产的（`:44` 的 `else if (i < n)` 分支）—— 只有 `wraps()` 的这条
            //   （`pre` 被 [StyleComputer.resolveWhiteSpace] 降级成 `PRE_WRAP` ⇒ `wraps()==true`）
            //   在丢。⇒ 两个分支此前**口径不一致**，本行就是对齐点。
            //
            // 行首遇 `'\n'` = 一个**空行**，恒产一行（零宽区间，占满行高）。
            //
            // 「以 `\n` 结尾不产幻影行」由上面的正常扫描保证：非空行被末尾单个 `\n` 终止时，
            // 那个 `\n` 已在 `brk` 处被消费（`s = brk + 1`），循环结束，走不到这里。
            // 反过来，`s` 落在 `'\n'` 上就说明这个换行终止的是一行**空行**，必须保留：
            //  - `<div><br></div>`：一行（Chrome 实测 24px，此前被当末尾幻影行丢掉 ⇒ 0 行）；
            //  - `<div><br><br></div>`：两行（此前只留一行）；
            //  - `<div><p>a</p><br><p>b</p></div>`：p + 空行 + p（此前 `<br>` run 被判空整段丢弃，
            //    比 Calibre 少一行 —— 《红楼梦》整理说明落款前就是这种结构）。
            // 与 [WhiteSpaceBreak.breakLeafLines] 不折行分支（`i < n` 时产零宽行）口径一致。
            if (text[s] == '\n') {
                out.add(BrokenLine(s until s, targetLh))
                s++
                continue
            }
            // 逐行缩进表优先：段首行（硬换行后的行首）按表里的换算缩进减宽；
            // 首行用 headPx（已含行内盒左内缩），余行用 restPx。
            val avail = lineIndents[s]?.let { widthPx - it } ?: if (first) headPx else restPx
            first = false
            // ---- 挤压比例（产品裁决 2026-10-03 第 2、3 条）：0 = 完全不挤 ----
            //
            // 老口径是「额度全额上」（`w = adv[i] − squeezeW[i]`）—— 差 1px 也把每个收尾标点
            // 各压 0.5em。真书实测（25 篇）：挤压槽 114456 个里 **98.6% 吃满了额度**，而真正
            // 省下的行只有 4035 行（1.8%）⇒ 挤掉 11 万条缝只换来 4000 行，那不是优化。
            // 用户原话：「**挤压不是目的！它是不得以而为之的！**」「没必要时（不涉及单词断行）
            // 挤压什么！！！」
            //
            // ⇒ 新口径：`ratio = 0`，**只在「不挤就会把词切坏」时才抬上去**，且**只抬到刚够**。
            var sqr = 0f
            // 扫描一趟的产物（第二趟复用同一批槽位，故声明在重试循环之外）。
            //
            // [oppIdx]/[oppW] 是本行的断点历史（按下标升序，[oppN-1] 是最近的）。判定宽随滚动
            // 增量维护，供退出循环后**从最近往回**扫「装得下的那个」。不能重算（O(n)×行数×历史长）。
            var i = s
            var hang = 0f
            var trail = 0f
            /** `[s, i)` 已累计的挤压**额度**（未乘比例）：[ratioToKeepWordIntact] 要它算总容量。 */
            var capAcc = 0f
            var oppN = 0
            var brk = -1
            // 本行行尾**是不是我们主动选中的断点**（而非 R1 core 兜底 / 硬换行）。
            // 这是 `hyphenAtEnd` 的前提，见下面产出处的注释。
            var brkIsOpp = false
            while (true) {
                i = s; hang = 0f; trail = 0f; capAcc = 0f; oppN = 0; brk = -1; brkIsOpp = false
                while (i < n) {
                    val c = text[i]
                    if (c == '\n') {
                        brk = i
                        break
                    }
                    // 标点挤压：这一格**实际占的宽**比 [advances] 量出的少 `额度 × 比例`。
                    // 判定宽、尾空白记账、断点记账全部走这一个 `w` ⇒ 一处施加、三处生效。
                    val w = adv[i] - PunctuationSqueeze.slotSqueeze(squeezeW[i], sqr)
                    val sp = isDocumentSpace(c)
                    // 续上行尾空白段 → 判定宽不变；落到非空白 → 先把那段并回来再算本字符。
                    val next = if (sp) hang else hang + trail + w
                    if (i > s && next > avail) break
                    hang = next
                    // ⚠ **必须与 `hang` 同步、且在 `break` 之后**：[capAcc] 的口径是 `[s, i)`
                    //   （与 `hang` 同区间），而 [ratioToKeepWordIntact] 会自己接着加 `[i, we)`。
                    //   放前面就把 `squeezeW[i]` 算了两次 ⇒ 高估额度 ⇒ 比例偏低 ⇒ 挤不到词尾。
                    //   今天看不出症状（溢出点 `i` 必是西文字母/数字 ⇒ `squeezeW[i] == 0`），
                    //   但那是 `isSqueezableClosingPunct` 的性质在**替这条兜底** —— 一旦候选表变宽就现形。
                    capAcc += squeezeW[i]
                    trail = if (sp) trail + w else 0f
                    prefixW[i + 1] = hang
                    i++
                    // **含该断点自己的连字符宽**：断在这里 ⇒ 行尾真会多一个 `-` ⇒ 它占版心。
                    if (opp.opportunityAt(i)) {
                        if (oppN < OPP_HISTORY) { oppIdx[oppN] = i; oppW[oppN] = hang + hyphenW[i - 1]; oppN++ }
                        else {
                            // 历史满：丢最旧的一个（整体左移一位）。
                            // 只在「一行里断点多于 OPP_HISTORY」时触发（版心 1600 / 40px 字 ⇒ 一行 ~40 断点），
                            // [OPP_HISTORY] 次移位，可接受。
                            System.arraycopy(oppIdx, 1, oppIdx, 0, OPP_HISTORY - 1)
                            System.arraycopy(oppW, 1, oppW, 0, OPP_HISTORY - 1)
                            oppIdx[OPP_HISTORY - 1] = i; oppW[OPP_HISTORY - 1] = hang + hyphenW[i - 1]
                        }
                    }
                }
                if (brk < 0 && i < n) {
                    // 溢出点落在**词内** ⇒ 照原样就要把词切坏（拉丁音节断词 / `CodeIdentifierBreakSource`
                    // 的驼峰处）。这是挤压**唯一**的正当理由：先问「挤到词尾要多少」，
                    // 够就抬比例重扫一趟（下面 `while (true)` 的下一轮），不够就照旧断。
                    val up = ratioToKeepWordIntact(text, s, i, adv, squeezeW, hang, trail, avail, capAcc)
                    // ⚠ **只许重试一趟**：`sqr > 0f` 即收手。否则两次都判「还能再挤一点」会自旋。
                    if (sqr <= 0f && up > 0f) { sqr = up; continue }
                }
                if (brk < 0) {
                    brk = when {
                        i >= n -> n                       // 整段装下（含「尾随空白悬到段末」）
                        // 退到断点 —— 但**必须逐个往回退到装得下的那个**。
                        //
                        // ⚠ 最早的写法是 `lastOpp > s -> lastOpp` 无条件退回，于是「最近断点也放不下」
                        // 时会产出一行**超出版心的内容**。实测 `Donaudampfschiff…`（无空格超长单词）
                        // 在版心 80 下溢出 **32.45px**、首行缩进 88% + 版心 120 溢出 **65.07px**
                        // （`NoLineExceedsContentWidthTest` 钉住）。**分页阅读器不能容忍溢出**：
                        // 浏览器能横向滚动所以能溢出，本项目页宽固定、超出部分被页面裁掉 = 内容丢失。
                        //
                        // ⚠ 第二版改成单槽 + `lastOppWidth <= avail` 门槛，溢出是消了，但**把
                        // 「差一个连字符宽」当成了「退无可退」** → 原地硬切又不给连字符（词被无声
                        // 切坏）。真值只有第三个：**往回退**。见上面「为什么必须往回退」。
                        //
                        // 注意「记账点在 `i++` 之后」：`hang > avail` 的那一刻循环已 `break`，
                        // 故常规路径下 `oppW <= avail` 恒成立 —— 这里的判定真正生效的只有两种情形：
                        // ① **差一个连字符宽**（最常见，实测 gap ∈ [−23, −1]px）；
                        // ② 版心窄到连断点都装不下（版心 80 / 缩进吃掉版心）⇒ 退到底仍失败
                        //    才是 R1 core（逐字断开、贪心填满版心），不是溢出。
                        else -> {
                            // 从最近的断点**往回退**，取第一个装得下的（贪心的定义，见 KDoc）。
                            var k = oppN - 1
                            while (k >= 0 && (oppIdx[k] <= s || oppW[k] > avail)) k--
                            if (k >= 0) {
                                brkIsOpp = true
                                oppIdx[k]
                            } else {
                                // R1 core 之前先守「复合词不在词素内部断」（用户口径：`Pow` 后不能断）。
                                // 只有溢出点落在西文词内部时才介入；标点/汉字/CJK 边界一律维持原 R1。
                                var b = i
                                if (i > s && CjkLatinSpacing.isWestern(text[i - 1].code) &&
                                    CjkLatinSpacing.isWestern(text[i].code)
                                ) {
                                    var ws = i - 1
                                    while (ws > s && CjkLatinSpacing.isWestern(text[ws - 1].code)) ws--
                                    if (ws > s) {
                                        // 词不是从行首起：先把**整个词**挪到下一行，绝不在词素内部切。
                                        // 先找 `ws` 之前（含）最近、且连同连字符都装得下的合法断点；
                                        // 找不到就直接退到词首（词首必装得下：`prefixW[ws] ≤ prefixW[i] ≤ avail`）。
                                        var p = ws
                                        while (p > s &&
                                            (!opp.opportunityAt(p) || prefixW[p] + hyphenW[p - 1] > avail)
                                        ) p--
                                        if (p > s) { brkIsOpp = true; b = p } else if (prefixW[ws] <= avail) b = ws
                                    } else {
                                        // 词从行首起（词本身比版心宽）：只认 K-L 给的音节点，且连字符宽要预留。
                                        // 音节点一个都装不下 ⇒ 只能 R1 硬切，此时不补连字符 —— 补了就超版心。
                                        var p = i - 1
                                        while (p > s &&
                                            (!opp.isHyphenAt(p) || prefixW[p] + hyphenW[p - 1] > avail)
                                        ) p--
                                        if (p > s) { brkIsOpp = true; b = p }
                                    }
                                }
                                b
                            }
                        }
                    }
                }
                break
            }
            // 上标禁则：不允许把上标甩到下一行开头。正常断点已在 [breakOpportunities] 里过滤，
            // 这里兜住 R1 兜底与硬溢出的情况：把断点前移到上标之前的正文一字，让上标跟着它走。
            if (superscript != null && brk < n && superscript[brk]) {
                var b = brk - 1
                while (b > s && superscript[b]) b--
                if (b > s) {
                    brk = b
                    brkIsOpp = false
                }
            }
            // 反自旋护栏（正常路径不可达：`brk > s` 由上面的 `i > s` 前置条件保证）。
            // 留着是因为一旦未来某个 source 标出 0 号断点，这里就是死循环而不是一次错行。
            if (brk <= s) brk = s + 1
            // **只有真正退到断点的那条路径才可能带连字符。**
            //
            // ⚠ R1 core（`brk = i`）与硬换行（`text[brk] == '\n'`）这两条路径的行宽
            //   **从未把连字符宽算进过可用性判定** —— 它们是在「装不下」的前提下退到
            //   「贪心填满」的。此处若照抄 `opp.isHyphenAt(brk)`，就会给一条
            //   **放不下连字符**的行补上一个连字符 ⇒ **超出版心被裁**（分页阅读器硬错误）。
            //   实测：`hyphenation extraordinarily` @版心 80 的 `n ex` 行
            //   （字符宽 70.53，`isHyphenAt(14)=true` 但 [lastOppWidth]=83.73 > 80 走了 R1 core）
            //   ⇒ 补上 13.20 的连字符后行宽 **83.73 > 80**，溢出 3.73px。
            //
            // ⇒ 连字符是「**主动选了某个断点**」的产物，[brkIsOpp] 才是它的前提；
            //   而 [lastOppWidth <= avail] 这个门槛保证了「选中的断点连同连字符一起装得下」。
            //
            // [sqr] 随行携带（[orilumn.reader.engine.laying.BrokenLine.squeezeRatio]）：绘制侧
            // 必须用**同一个比例**乘**同一份额度表**，否则画比量宽（量画同源，教训 ⑩）。
            out.add(
                BrokenLine(
                    s until brk, targetLh,
                    hyphenAtEnd = brkIsOpp && opp.isHyphenAt(brk),
                    squeezeRatio = sqr,
                ),
            )
            // `brk` 落在硬换行上时 `text[brk]` 就是**刚这一行的终止符**，不是空行的开头。
            // 跨过去，行首的 `'\n'` 判据才只表示**真正的空行**（否则 `a\n\nb` 会多产一行）。
            s = if (brk < n && text[brk] == '\n') brk + 1 else brk
        }
        if (out.isEmpty()) out.add(BrokenLine(0 until n, targetLh))
        return out
    }

    /**
     * **「为了不把词切坏，要挤多少」的最小比例**（0 = 不挤 / 这条路走不通）。
     *
     * 产品裁决 2026-10-03 第 2 条：「标点挤压是在**有必要**时才做的！没必要时（不涉及单词断行）
     * 挤压什么！！！」—— 所以本方法的**第一件事就是判「有没有必要」**，判据是
     * **溢出点 `i` 落在西文词内部**（`text[i-1]` 与 `text[i]` 都是西文字母/数字）。
     * 纯汉字行、词尾溢出、标点处溢出 ⇒ 一律 0，与老口径（额度全额上）分道扬镳。
     *
     * ## 口径：`need / Σ额度`，**只取刚够的量**
     *
     * ```
     * need = (hang + trail) + Σ_{j∈[i,we)} adv[j] − avail     // 把词放到行尾还差多少
     * cap  = capAcc            + Σ_{j∈[i,we)} squeezeW[j]    // [s, we) 的挤压额度总和
     * ratio = need / cap        （且仅当 need ≤ cap 时才有解）
     * ```
     * `we` = 含 `i` 的那段西文 run 的**词尾**（[westernRunEnd]）。于是重扫一趟（`sqr = ratio`）
     * 之后，行要么正好落在 `we`（词完整），要么更靠后（`we` 之后的字符也塞进来了，更赚）。
     *
     * ## 三条返回 0 的早退（各自的道理）
     *
     *  - **不在词内** ⇒ 没有断词之虞，不挤（这是本轮的主口径，占真书绝大多数行）。
     *  - **前瞻超上界**（`w > 2 × avail`）⇒ 词本身比两倍版心还长，挤到词尾也无解；
     *    这个上界同时是**复杂度护栏**：没有它，一个 10 万字符的无空格 token 会让每行都前瞻
     *    10 万步 ⇒ O(n²)。两倍版心足够判死，且不误伤任何能靠挤压救回来的词。
     *  - **挤到全额也不够**（`need > cap`）⇒ 这条路走不通；此时按老路径断词，**并且一点都不挤**
     *    （挤了也还是断词，纯亏观感 —— 这正是「挤压不是目的」的字面含义）。
     *
     * ## 为什么用 [CjkLatinSpacing.isWestern] 判「西文」
     *
     * 「什么算词内」必须与混排字距、槽位分级**同一份定义**（教训㩼：同一规则两处实现）。
     * [CjkLatinSpacing.isWestern] 已是全仓唯一的「西文字母或数字」判据（公开理由见其 KDoc），
     * 渲染层 [JustifySlack] 也复用它，本方法在 [common] 之下复用它不越层。
     */
    private fun ratioToKeepWordIntact(
        text: CharSequence,
        s: Int,
        i: Int,
        adv: FloatArray,
        squeezeW: FloatArray,
        hang: Float,
        trail: Float,
        avail: Float,
        capAcc: Float,
    ): Float {
        val n = text.length
        if (i <= s || i >= n) return 0f
        if (!CjkLatinSpacing.isWestern(text[i - 1].code)) return 0f
        if (!CjkLatinSpacing.isWestern(text[i].code)) return 0f
        // 词尾：含 `i` 的西文 run 的右端（不含）。`i` 在 run 内部 ⇒ `we > i` 恒成立。
        var we = i + 1
        while (we < n && CjkLatinSpacing.isWestern(text[we].code)) we++
        // `[s, we)` 的判定宽与额度总量。前者 = `hang + trail + [i, we) 的自然宽`：
        // `hang`/`trail` 是**不乘比例**的自然口径（扫描时 `hang` 记的就是自然宽），
        // `[i, we)` 全是词内字符、无文档空白，故尾随空白记账在这段上是恒 0。
        var w = hang + trail
        var cap = capAcc
        var j = i
        while (j < we) {
            w += adv[j]
            cap += squeezeW[j]
            j++
        }
        if (w > avail * 2f) return 0f                    // 词太长 ⇒ 挤也没用（兼作复杂度护栏）
        val need = w - avail
        val ratio = PunctuationSqueeze.ratioNeeded(need, cap)
        return if (ratio >= 1f) 0f else ratio            // `need > cap` ⇒ 无解 ⇒ 不挤
    }
}
