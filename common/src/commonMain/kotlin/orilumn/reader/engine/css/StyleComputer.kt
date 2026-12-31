package orilumn.reader.engine.css

import orilumn.reader.data.font.FontFamilyRole
import orilumn.reader.data.font.fontFamilyRoleOf
import orilumn.reader.data.font.isGenericFontFamily
import orilumn.reader.engine.html.MarkupElement

/**
 * Computes a [ComputedStyle] for every node of a [MarkupElement] tree by resolving the cascade,
 * inheritance and unit contexts (pure JVM, unit-testable).
 *
 * Contract & ordering (important for correctness):
 *  1. font-size resolves **first** (em/% against the parent font-size, rem against root); it is
 *     inherited, so descendants fall back to the parent value.
 *  2. line-height, color, font-weight, font-style inherit from the parent's **computed** value.
 *  3. text-decoration and text-indent do **not** inherit (initial none/0), because a span must not
 *     bleed underline or indent into following inline runs.
 *  em/% for non-font-size properties and line-height resolve against the element's own font-size;
 *  rem against [rootFontPx].
 *
 * @param rootFontPx the base/UA body font size (from the reading profile) — the initial root value
 *   and the `rem` reference.
 * @param ua the UA style sheet (e.g. built from the profiling; see caller side).
 * @param authorSheets the chapter's parsed author stylesheets.
 * @param theme the modern/traditional/user theme stylesheet (reader layer, above the book; empty/null = off).
 * @param custom the reader's custom-style rulesheet (above UI; empty/null = off).
 * @param ui the reader-app stylesheet (above theme, below custom styles; carries line-height / paragraph spacing).
 * @param paragraphEm 段间距（**绝对值 em，0..2**）：非 null 时 `p`/`li` 的上下外边距**直接设为**
 *   N em（书 / UA / 主题的段距被覆盖，绝对值不随书放大缩小，0 = 段落紧贴）；`null` = 不覆盖，
 *   书的 margin 原样参与折叠（2026-10-29 由百分比乘算改回绝对值）。
 * @param gapScale 疏密 (paragraphGapScale): scales the computed top/bottom margin of every OTHER
 *   block (author css / UA defaults kept; 1.0 = original rhythm).
 * @param pxScale **CSS px → 画布物理 px** 的倍率（= 设备密度，见 `TypographicProfile.density`）。
 *   书里的 `px` 长度是参考像素（浏览器 1 CSS px = 1 dp），引擎坐标是物理像素；不乘密度，
 *   2x/3x 屏上所有 `px` 盒子/边框/外边距都只有 1/2、1/3 大小（正文却按 dp 放大），
 *   观感与浏览器差异明显。只缩放 `px`（含无单位数值），`em/rem/%` 不动。
 * @param fontFamilyAliases **通用族替换**（`serif`→读者选的衬线族、`sans-serif`→无衬线族、
 *   `monospace`→全局代码字体）：在级联与「等宽意图合并」都算完之后，对最终族栈展开
 *   （见 [applyFontFamilyAliases]）。空表 = 完全维持原行为。全局字体槽只换族不换字重：
 *   字重由排版主题 / 书按角色决定。
 * @param fontRoleAliases **楷体 / 仿宋角色族映射**（角色 → 读者选定族）：只在胜出的
 *   `font-family` 来源是书本作者/内联层（含 important）时，把族栈中被 [fontFamilyRoleOf]
 *   识别的族前插入读者选定族并保留原族名作回退。空表 = 不接管。
 */
class StyleComputer(
    private val rootFontPx: Float,
    ua: StyleSheet,
    authorSheets: List<StyleSheet>,
    theme: StyleSheet? = null,
    custom: StyleSheet? = null,
    ui: StyleSheet? = null,
    private val paragraphEm: Float? = null,
    private val gapScale: Float = 1f,
    private val pxScale: Float = 1f,
    private val fontFamilyAliases: Map<String, String> = emptyMap(),
    private val fontRoleAliases: Map<FontFamilyRole, String> = emptyMap(),
) {
    private val cascade = Cascade(ua, authorSheets, theme, custom, ui)

    /** [Length] 在本引擎坐标系里的最终物理 px（`px` 乘设备密度，其余同 [Length.resolve]）。 */
    private fun Length.devPx(elementFontPx: Float, parentFontPx: Float): Float =
        resolve(elementFontPx, parentFontPx, rootFontPx, pxScale)

    private companion object {
        /** Matches a CSS length token (or `auto`) anywhere inside a mixed shorthand value. */
        val LENGTH_TOKEN = Regex("(-?\\d+(?:\\.\\d+)?(?:px|em|rem|%))|auto")

        /**
         * `splitWs` 的**预编译**空白切分正则。
         *
         * 原实现是 13 处 `split(Regex("\\s+"))`——每次调用**现场 new 一个 Regex**，
         * 走 `Pattern.compile`。R29 曾想用它当性能靶子，但手工扫描替代版实测更慢
         * （见 `docs/待分析-GIMP开书慢-结论清单.md` §3b.7），故只保留预编译这一件事。
         */
        private val WS_SPLIT = Regex("\\s+")

        /** `border-radius` 的 `/` 或空白切分。 */
        private val RADIUS_SPLIT = Regex("\\s*\\/\\s*|\\s+")

        /** CSS 空白切分（预编译模式，`split` 语义与现场构造完全相同）。 */
        fun splitWs(v: String): List<String> = v.split(WS_SPLIT)

        /** `splitWs` 的 `limit = 4` 变体（[parseEdges] 只需前 4 槽）。 */
        fun splitWsLimit4(v: String): List<String> = v.split(WS_SPLIT, limit = 4)

        /** `border-radius` 专用切分（模式是并集 `\s*\/\s*|\s+`，不能与空白切分共用）。 */
        fun splitRadius(v: String): List<String> = v.split(RADIUS_SPLIT)

        /**
         * R29：`parseBorderColors` / `parseBorderStyles` 里的 4 侧 key 提为常量。
         *
         * 原实现每个元素都 `listOf("top","right","bottom","left")` 新建一个列表，
         * 再 `"border-$side-color"` 拼 4 个**新字符串**去查表（哈希要现算、4 槽 8 次）。
         * 锚页实测 `eCol+eSty=17ms / cEdge=28ms`（61%），这两个函数是边家族里唯二
         * 无条件分配列表的——而绝大多数元素只声明了 `border-left` 之类一两个边。
         *
         * 改为显式四槽 + 常量 key：零分配，查表哈希由 JVM/ART 缓存。
         * **语义完全不变**（同 key 同顺序同回退链）。
         *
         * R39 实测：eCol 5→1ms、eSty 8→5ms、cEdge 37.5→28ms（−25%）。
         */
        /** `border-{side}-color` 的 4 个 key（**预建**字符串，非拼接）。 */
        val BORDER_SIDE_COLOR_KEYS = arrayOf(
            "border-top-color", "border-right-color", "border-bottom-color", "border-left-color",
        )

        /** `border-{side}-style` 的 4 个 key。 */
        val BORDER_SIDE_STYLE_KEYS = arrayOf(
            "border-top-style", "border-right-style", "border-bottom-style", "border-left-style",
        )

        /** `border-{side}` 的 4 个 key（无后缀简写）。 */
        val BORDER_SIDE_KEYS = arrayOf("border-top", "border-right", "border-bottom", "border-left")

        /** `display` values treated as block-level for box classification (matches the roadmap). */
        val DISPLAY_BLOCK_VALUES = setOf("block", "list-item", "flex", "grid", "inline-table")

        /** 段间距只乘算 p/li；其余块走疏密。两滑块分工，互不越界。 */
        val PARAGRAPH_TAGS = setOf("p", "li")

        /**
         * 块级容器标签：判断「本元素自己的行内内容」时遇到它们就跳过。
         *
         * 一个块的行式排版（硬换行分行）只由它自己的行内内容决定；嵌套块里的 `<br>` 属于
         * 那个块，不属于外面的容器。表里刻意收得宽（含表行 / 列表 / 标题），宁可少判
         * 「一行一条」，也不把整章容器的子段落误算进来。
         */
        val BLOCK_CONTAINER_TAGS = setOf(
            "address", "article", "aside", "blockquote", "body", "dd", "div", "dl", "dt", "fieldset",
            "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "header",
            "hr", "li", "main", "nav", "ol", "p", "pre", "section", "table", "tbody", "td", "tfoot",
            "th", "thead", "tr", "ul",
        )

        /** `text-decoration` 简写里的线型关键字（与样式关键字集不相交）。 */
        val DECORATION_LINE_TOKENS = setOf("underline", "line-through", "overline")

        /** `text-decoration-style` 关键字 → 枚举（`blink` 不在表内：无视觉，解析即丢）。 */
        val DECORATION_STYLE_TOKENS = mapOf(
            "solid" to DecorationStyle.SOLID,
            "double" to DecorationStyle.DOUBLE,
            "dotted" to DecorationStyle.DOTTED,
            "dashed" to DecorationStyle.DASHED,
            "wavy" to DecorationStyle.WAVY,
        )

        /**
         * `text-decoration-thickness: auto`（也是**初始值**）的字号比：Chromium 取 `font_size / 10`
         * （实测 18.5/20/40px 字号分别画 1/2/4 像素，与字体度量无关）。绘制侧再按下限 1px 与整像素对齐。
         */
        const val DECORATION_AUTO_THICKNESS_EM = 0.1f
    }

    /** Whether a raw `display` value lays the element out as a block (block/list-item/flex/grid/table*). */
    private fun isDisplayBlock(value: String): Boolean =
        value in DISPLAY_BLOCK_VALUES || value.startsWith("table")

    /**
     * S7：`lang` 属性 → 主语言子标签（小写）。**空/非法一律返 null**（调用方继承父级）。
     *
     * 只保留 `[A-Za-z]{2,3}` 的主标签：`de-DE`/`de_AT` → `de`；`zh-Hans-CN` → `zh`。
     * 刻意**不**做 locale 继承链（`zh-Hant-TW` → …→ `zh`）：断词表按语言组织，
     * 繁体与简体的断点需求不同，但那是**词表**层面的事，不该在这里猜。
     */
    private fun normalizeLang(raw: String?): String? {
        val v = raw?.trim()?.lowercase() ?: return null
        if (v.isEmpty()) return null
        val primary = v.substringBefore('-').substringBefore('_')
        return primary.takeIf { it.length in 2..3 && it.all { c -> c in 'a'..'z' } }
    }

    /** Computes styles for the whole tree; the root node's own style starts from the root defaults. */
    fun compute(root: MarkupElement): Map<MarkupElement, ComputedStyle> {
        val out = HashMap<MarkupElement, ComputedStyle>()
        val base = ComputedStyle(fontSizePx = rootFontPx, lineHeightRatio = CssDefaults.DEFAULT_LINE_HEIGHT)
        // A single reusable ancestor stack: avoids copying the ancestor list at every child (that would
        // be O(depth) per node — measurable on multi-thousand-node chapters). Descended depth-first,
        // each node sees exactly its ancestors (nearest last) in `stack`.
        val stack = ArrayList<MarkupElement>(16)
        computeFull(root, stack, base, out)
        return out
    }

    private fun computeFull(el: MarkupElement, stack: ArrayList<MarkupElement>, parent: ComputedStyle, out: MutableMap<MarkupElement, ComputedStyle>) {
        val style = computeOne(el, stack, parent)
        out[el] = style
        for (child in el.children) {
            stack.add(el)
            computeFull(child, stack, style, out)
            stack.removeAt(stack.size - 1)
        }
    }

    /**
     * Lazily resolves [el]'s computed style by walking **only its ancestor path** (root → el, via
     * `MarkupElement.parent`) and caching each resolved node in [cache]. Costs O(depth) per distinct
     * node and never touches unrelated subtrees, so a rendering that touches only a few blocks avoids
     * cascading the whole chapter. Results are identical to [compute] (same cascade + inheritance).
     */
    fun resolve(el: MarkupElement, cache: MutableMap<MarkupElement, ComputedStyle>): ComputedStyle {
        val base = ComputedStyle(fontSizePx = rootFontPx, lineHeightRatio = CssDefaults.DEFAULT_LINE_HEIGHT)
        // Path root → el (via MarkupElement.parent), then walk it downward carrying inheritance.
        val fwd = ArrayList<MarkupElement>()
        var n: MarkupElement? = el
        while (n != null) { fwd.add(n); n = n.parent }
        fwd.reverse() // root..el
        var parentStyle = base
        val ancestors = ArrayList<MarkupElement>(fwd.size) // root..prev (the parent chain of the current node)
        for (node in fwd) {
            val cached = cache[node]
            parentStyle = cached ?: computeOne(node, ancestors, parentStyle).also { cache[node] = it }
            ancestors.add(node)
        }
        return cache[el] ?: parentStyle
    }

    /**
     * P3-c: 解析 [el] 的生成伪元素（`"before"`/`"after"`）计算样式。
     *
     * 伪元素没有内联样式与表示属性（只吃样式表规则，[ancestors] 照传供后代选择器用），
     * 未声明的属性从原发元素计算样式 [base] 继承（浏览器同式）。
     */
    fun pseudoStyle(el: MarkupElement, ancestors: List<MarkupElement>, base: ComputedStyle, pseudo: String): ComputedStyle {
        val winners = cascade.winningDeclarations(el, ancestors, emptyList(), pseudo)
        if (winners.isEmpty()) return base
        return computeStyle(winners, base, el.tag, normalizeLang(el.attrs["lang"]), isPreformatted(el, ancestors))
    }

    /**
     * `::first-letter` 伪元素计算样式：**只有确有规则命中才返回非 null**（未命中回 null，调用方
     * 直接跳过首字分段，零开销）。与 [pseudoStyle] 同式：无内联样式/表示属性，`em` 按**
     * 原发元素**的字号解（伪元素的父即原发元素，浏览器同式）。
     *
     * 章节级先行门控 [hasFirstLetterRules]：整章没有 `::first-letter` 规则时连级联都不跑。
     */
    fun firstLetterStyle(el: MarkupElement, ancestors: List<MarkupElement>, base: ComputedStyle): ComputedStyle? {
        if (!hasFirstLetterRules()) return null
        val winners = cascade.winningDeclarations(el, ancestors, emptyList(), "first-letter")
        if (winners.isEmpty()) return null
        return computeStyle(winners, base, el.tag, normalizeLang(el.attrs["lang"]), isPreformatted(el, ancestors))
    }

    /**
     * 是否处于**预格式化语境** = 本元素是 `pre`，或有 `pre` 祖先。
     *
     * 判据用标签本身（`pre` 是 HTML 里唯一语义上就是「格式敏感区」的标签），
     * 不看 `white-space` 计算值 —— 计算值正是本函数下游要改的东西，拿它当判据会自证。
     */
    private fun isPreformatted(el: MarkupElement, ancestors: List<MarkupElement>): Boolean =
        el.tag.equals("pre", ignoreCase = true) || ancestors.any { it.tag.equals("pre", ignoreCase = true) }

    /**
     * 本元素**自己的行内内容**里是否有硬换行（`<br>`）。
     *
     * 只走行内子节点：嵌套的块级子元素（段落 / 列表 / 表格…）各自算各自的块，子段落里的
     * 硬换行不能算到父块头上（否则一个装着图的 `div` 里只要有一处 `<br>`，整个容器都会被
     * 当成「一行一条」的段落）。
     */
    private fun containsHardBreak(el: MarkupElement): Boolean {
        for (c in el.children) {
            if (c.tag == "br") return true
            if (c.tag.lowercase() in BLOCK_CONTAINER_TAGS) continue
            if (containsHardBreak(c)) return true
        }
        return false
    }

    /**
     * 本段落是否是列表项的**项目行**（列表项自己打头的那一段）。
     *
     * 列表的一项在版面上是「项目行 + 附属段落」：项目行紧挨列表符号、齐左，同一项里排在
     * 它后面的段落才是附属正文，照常首行缩进。所以只有直接挂在 `li` 下、且前面没有任何
     * 可见内容的 `p` 算项目行；`<li><p>…</p><p>…</p></li>` 的第二段，以及
     * `<li>项目名<p>说明</p></li>` 里的 `p`，都是附属段落。
     *
     * 只看直接父节点：中间夹着 `div` 之类包装层时怎么分块属于书的版面安排，不在这里猜。
     */
    private fun isListItemOpening(el: MarkupElement): Boolean {
        val item = el.parent ?: return false
        if (!item.tag.equals("li", ignoreCase = true)) return false
        for (c in item.children) {
            if (c === el) return true
            // 前面已经排了可见内容（文字 / 图片 / 硬换行）⇒ 项目行在上方，本段是附属段落。
            if (c.tag == "br" || c.tag.equals("img", ignoreCase = true) || c.hasSignificantText()) return false
        }
        return false
    }

    /**
     * 预格式化语境下把「不可折行」的 `white-space`（[WhiteSpace.PRE] / [WhiteSpace.NOWRAP]）
     * 降级成 [WhiteSpace.PRE_WRAP]。
     *
     * ## 为什么要在级联层改，而不是让书自己写对
     *
     * 浏览器里 `nowrap`/`pre` 的兜底是**横向滚动条**；本项目是**页宽固定的分页阅读器**，
     * 没有横向滚动 ⇒ 不折行 = 超出页宽被页面裁掉 = **内容丢失**（分页阅读器的硬错误）。
     * `nowrap` 还会按 CSS 规范把源码换行**折叠成空格**，代码的换行结构被彻底抹掉。
     *
     * 实测真书《Rust 程序设计语言》（`book_1790865097552.epub`，2026-10-01 导入）
     * `OEBPS/Styles/stylesheet.css:144` 写的是：
     *
     * ```css
     * pre code { font-size: 0.8em; white-space: nowrap; }
     * ```
     *
     * 作者/转换器想表达的是「别把我的代码折得乱七八糟」，写出来的却是 CSS 里
     * **唯一会直接吃掉内容**的值（合法的 `nowrap`，不是拼错的 `nowarp`，所以继承兜底救不了）。
     * 真机表现：整个代码块连成一段、溢出页宽被裁。
     *
     * ## 为什么改在级联层而不是 ua.css
     *
     * UA 层是**最低优先级**，书的声明一定压过它 —— `ua.css:32` 早就写了
     * `pre { white-space: pre-wrap; }`（[orilumn.reader.engine.skia.InhouseParagraphBreaker]
     * 的 KDoc 记着这次有意偏离浏览器），但对本书完全无效。**要压过书，只能在级联结果上改。**
     *
     * ## 为什么只限 `pre` 子树
     *
     * `pre` 是作者显式声明的「格式敏感区」，在这里禁止折行与「保留格式」自相矛盾，
     * 降级没有语义代价。子树之外（正文里的 `<span style="white-space:nowrap">` 之类短标签）
     * 不折行是作者的正当意图、且照样装得下，**一律按浏览器语义放行**，行为逐值不变。
     */
    private fun resolveWhiteSpace(declared: WhiteSpace, inPreformatted: Boolean): WhiteSpace =
        if (inPreformatted && !WhiteSpaceNormalize.wraps(declared)) WhiteSpace.PRE_WRAP else declared

    /**
     * 通用族替换：把**已算好的族栈**里的 `serif` / `sans-serif` / `monospace` 展开成
     * 「读者选的族 + 原关键字」。
     *
     * 语义 = 浏览器的「默认字体」设置：只改通用关键字的含义，不动族栈里已有的具名字体。
     * 例（原书设置）：`p{font-family:"Times New Roman",serif}` →
     * `Times New Roman,读者衬线族,serif` ——具名字体仍排第一，原关键字留栈尾供缺字形时
     * 逐字形兜底。主题模式下书栈已被主题层接管（见 [computeOne] 的等宽意图合并），
     * 这里通常只有「读者的族 + 原关键字」两项。`monospace` 走同一个通道，只是读者那一侧读的是全局代码字体
     * （`pre/code` 标签另有 UI 层的按槽声明，两条路互不依赖；见 `ReaderUiSheet`）。
     *
     * **必须在 [computeOne] 的等宽意图合并之后做**：那条合并靠「族栈只有一个通用名」来判断
     * 「这条声明是主题/读者的裸预设」。若先展开成两项，合并就不再触发，书在 div/span 上
     * 写的 `monospace`（这段是代码）会被主题的字族一起抹掉。
     * 继承来的族栈不重复展开：父级裸 `serif` 已在父级换成读者的族，子级直接继承那份
     * 已展开的栈（再展开一次会逐层重复缀同一个族名，见 [computeOne] 的引用判断）。
     */
    private fun applyFontFamilyAliases(style: ComputedStyle, bookOrigin: Boolean): ComputedStyle {
        val fams = style.fontFamilies
        val genericApplicable = fontFamilyAliases.isNotEmpty() && fams.any { isGenericFontFamily(it) }
        val roleApplicable = bookOrigin && fontRoleAliases.isNotEmpty() && fams.any { fam ->
            fontFamilyRoleOf(fam)?.let { it in fontRoleAliases } == true
        }
        if (!genericApplicable && !roleApplicable) return style
        var changed = false
        val out = ArrayList<String>(fams.size + 2)
        val insertedTargets = HashSet<String>(4)
        for (fam in fams) {
            val famKey = fam.lowercase()
            if (genericApplicable && isGenericFontFamily(fam)) {
                val target = fontFamilyAliases[famKey]
                if (target != null && !target.equals(fam, ignoreCase = true)) {
                    if (insertedTargets.add(target.lowercase())) {
                        changed = true
                        out.add(target)
                    }
                }
            }
            if (roleApplicable) {
                val role = fontFamilyRoleOf(fam)
                val target = role?.let { fontRoleAliases[it] }
                if (target != null && !target.equals(fam, ignoreCase = true)) {
                    val key = target.lowercase()
                    val alreadyBefore = out.any { it.equals(target, ignoreCase = true) }
                    if (!alreadyBefore && insertedTargets.add(key)) {
                        changed = true
                        out.add(target)
                    }
                }
                // 目标族原本就排在后面时前面已插入一次：后面的原项去重，避免同族重复堆叠。
                if (famKey in insertedTargets && out.any { it.equals(fam, ignoreCase = true) }) {
                    changed = true
                    continue
                }
            }
            out.add(fam)
        }
        if (!changed) return style
        val raw = out.joinToString(",")
        return style.copy(
            fontFamily = parseFontFamily(raw),
            fontFamilies = out,
            monospace = isMonospaceFamily(raw),
        )
    }

    private fun computeOne(el: MarkupElement, ancestors: List<MarkupElement>, parent: ComputedStyle): ComputedStyle {
        // R26 诊断：见 CascadeProbe。probe 非 null 时把本函数拆成
        // 「内联属性解析 / 首次级联+建样式 / 通用字体兜底的第二次级联」三笔。
        // 关闭时只多一次静态读。
        val probe = CascadeProbe.sink
        var parseMs = 0L
        var buildMs = 0L
        var secondPassMs = 0L
        val tP = if (probe != null) orilumn.reader.time.platformNowMs() else 0L
        val inline = cascade.parseInline(el.attrs["style"])
        if (probe != null) parseMs = orilumn.reader.time.platformNowMs() - tP
        val winners = cascade.winningDeclarations(el, ancestors, inline)
        // 书把 <p> 当标题用（显式居中 / 靠右，或处在书的居中容器里）时，段间距 / 主题段距 /
        // 首行缩进不应接管 —— 这些是版面结构，不是正文流。真书《茅盾文学奖全集》的
        // `<p class="intitle">第 N 届…</p>`（1.7em / 1.2em 上下边距 + 居中）即此例；
        // 传统主题的段间距 0 此前把它的边距清零，现代主题的 1em 也盖掉了书值，首行缩进
        // 还把居中标题推向右半行。只对书显式 center / right（含 `align` 表示属性）生效；
        // 书显式 left / justify 的段落仍按正文流走。
        val ownAuthorAlign = cascade.authorTextAlign(el, ancestors, inline)?.let { parseTextAlign(it) }
        val headingParagraph = el.tag.lowercase() in PARAGRAPH_TAGS && when (ownAuthorAlign) {
            null -> parent.textAlign == TextAlign.CENTER || parent.textAlign == TextAlign.RIGHT
            else -> ownAuthorAlign == TextAlign.CENTER || ownAuthorAlign == TextAlign.RIGHT
        }
        val authorVerticalMargins: Map<String, String> = if (headingParagraph) {
            val m = HashMap<String, String>(3)
            // 简写 + 单边一起带上：`parseEdges` 先按简写铺四边、再用单边盖对应槽位，
            // 与 CSS 的「单边胜过简写」同序。只有简写、没有单边的书（如 `.bigtitle`）也听书。
            cascade.authorDeclaration(el, ancestors, inline, "margin")?.let { m["margin"] = it }
            cascade.authorDeclaration(el, ancestors, inline, "margin-top")?.let { m["margin-top"] = it }
            cascade.authorDeclaration(el, ancestors, inline, "margin-bottom")?.let { m["margin-bottom"] = it }
            m
        } else {
            emptyMap()
        }
        // 书用硬换行（`<br>`）把 `<p>` 排成「一行一条」的清单 / 版权信息时，主题 / UI 的
        // 正文首行缩进只推第一条、后续硬换行行顶格，整块反而错位。书若已为这个段落声明了
        // `text-indent`（版权页 `.normalp{text-indent:0}` 即此例），说明书对这块的行式排版
        // 有明确判断 —— 听书的，读者主题不接管。
        //
        // 只在书**自己声明了缩进**时生效：书沉默的段落（含列表项里的正文段）照旧吃读者缩进，
        // 列表里靠 `<br>` 分行时段落之间的层次不会被这条规则抹掉。
        val ownAuthorTextIndent = if (headingParagraph || el.tag.lowercase() == "p") {
            cascade.authorDeclaration(el, ancestors, inline, "text-indent")
        } else {
            null
        }
        val lineOrientedParagraph = el.tag.lowercase() == "p" &&
            ownAuthorTextIndent != null &&
            containsHardBreak(el)
        // 列表项的项目行：列表符号已经表达了缩进层次，项目行再缩两字会和下面的附属段落
        // 错位（书自己为带硬换行的段落声明了缩进时，仍由上一条听书）。
        val listItemOpeningParagraph = el.tag.equals("p", ignoreCase = true) && isListItemOpening(el)
        // 表格单元格里的段落：格子是窄栏，正文首行缩进两字会吃掉半格（真书《Kotlin 官方教程》
        // 「基本类型」表内容宽约 140px，2em 缩进 80px ⇒ 「整数」被拆成「整 / 数」）。单元格
        // 不是正文流：缩进听书的，书没写就不缩。书自己声明了 `text-indent` 的仍照书。
        val insideTableCell = ancestors.any {
            it.tag.equals("td", ignoreCase = true) || it.tag.equals("th", ignoreCase = true)
        }
        val tableCellParagraph = el.tag.equals("p", ignoreCase = true) && insideTableCell
        val tableCellAuthorTextIndent = if (tableCellParagraph) ownAuthorTextIndent else null
        val authorTextIndent = if (headingParagraph || lineOrientedParagraph) ownAuthorTextIndent else null
        val tB = if (probe != null) orilumn.reader.time.platformNowMs() else 0L
        val style = computeStyle(
            winners, parent, el.tag, normalizeLang(el.attrs["lang"]),
            isPreformatted(el, ancestors),
            headingParagraph = headingParagraph,
            authorVerticalMargins = authorVerticalMargins,
            authorTextIndent = authorTextIndent,
            lineOrientedParagraph = lineOrientedParagraph,
            listItemOpeningParagraph = listItemOpeningParagraph,
            tableCellParagraph = tableCellParagraph,
            tableCellAuthorTextIndent = tableCellAuthorTextIndent,
        )
        if (probe != null) buildMs = orilumn.reader.time.platformNowMs() - tB
        // 主题的裸通用名（serif / sans-serif）胜出时的**等宽意图**合并：主题字族说了算，只有
        // 书把同一元素声明成 `monospace`（代码）时才把那一段并到栈首。书未声明时作者值为空，
        // 无事发生。合并只改 fontFamily/fontFamilies/monospace 三连（token 无逗号，join 再解析无损）。
        var result = style
        val fams = style.fontFamilies
        if (fams.size == 1 && isGenericFontFamily(fams[0])) {
            val authorRaw = cascade.authorFontFamily(el, ancestors, inline)
            val authorList = authorRaw
                ?.let { parseFontFamilyList(it) }.orEmpty()
                .filter { it.isNotBlank() && !it.equals(fams[0], ignoreCase = true) }
            // 主题（读者全局字体）**接管字族**：现代主题除等宽之外一律无衬线、传统主题正文衬线 /
            // 标题无衬线，书的具名字体不再前置（`p{font-family:STSong,serif}` 这类声明也让位，
            // 否则现代模式下正文仍是书的宋体，「所有字体无衬线」根本做不到）。
            // 唯一保留的是 `monospace` 的**等宽意图**：等宽与衬线/无衬线是两根轴，主题决定
            // 「默认正文长什么样」，而书把某个 p/div/span 声明成等宽是在说「这段是代码」。
            // 若一并丢掉，主题模式下 `div.code{font-family:monospace}` 会被排成正文体，读者挑的
            // 代码字体也就永远轮不到它（书里的等宽声明并不只出现在 pre/code 标签上）。
            // 作者写 serif/sans-serif 时同样不前置：那是与主题同一根轴上的偏好，主题说了算。
            if (authorList.any { it.equals("monospace", ignoreCase = true) }) {
                val tS = if (probe != null) orilumn.reader.time.platformNowMs() else 0L
                // **只换字族三连，不重算整条样式**：合并只影响字形回退，不影响任何别的属性。
                // （读者字重不再由通用族注入，重算只会白跑级联。）
                val mergedRaw = (authorList + fams[0]).joinToString(",")
                result = style.copy(
                    fontFamily = parseFontFamily(mergedRaw),
                    fontFamilies = parseFontFamilyList(mergedRaw),
                    monospace = isMonospaceFamily(mergedRaw),
                )
                if (probe != null) secondPassMs = orilumn.reader.time.platformNowMs() - tS
            }
        }
        // 主题的「正文两端对齐」只接管正文流，不接管**装饰性对齐**：书显式写 center / right
        //（书名页、作者署名、落款、图注）是在表达版面位置，与「正文用什么对齐」是两根轴。
        // 与等宽意图合并同型：主题决定默认长什么样，书对同一元素表达了另一根轴的明确意图时保留。
        // 只在胜者是主题层时触发 —— 将来 UI / 自定义样式提供对齐设置时，读者显式值仍优先。
        // 容器上的 center/right 经 parent 继承下来：中间层即使被主题的 justify 命中，也被父值
        // 拦住（见 computeOne 的递归口径），因此 `<div class="center"><p>` 也能保持居中。
        if (result.textAlign == TextAlign.JUSTIFY) {
            val tier = cascade.winningTier(el, ancestors, inline, "text-align")
            if (tier != null && cascade.isThemeTier(tier)) {
                // 书对**本元素**的显式对齐优先于容器的装饰性对齐（center/right 才保留；
                // 书显式 left / justify 仍按正文流交给主题）。
                val decorative = when (ownAuthorAlign) {
                    TextAlign.CENTER, TextAlign.RIGHT -> ownAuthorAlign
                    null -> parent.textAlign.takeIf { it == TextAlign.CENTER || it == TextAlign.RIGHT }
                    else -> null
                }
                if (decorative != null) result = result.copy(textAlign = decorative)
            }
        }
        // 表格单元格同理不听主题的「正文两端对齐」：格子里常是短词、英文代码与顿号混排，
        // 拉满一行会把字距撑得很开（真书《Kotlin 官方教程》「基本类型」表里
        // 「Byte、Short、」被拉出大空隙）；书对格子显式写了对齐就照书，沉默就随容器
        // （通常是左对齐，与浏览器默认一致）。只在胜者是主题层时触发 —— UI / 自定义样式
        // 是读者显式意志，仍然优先（与上一条同口径）。
        if (result.textAlign == TextAlign.JUSTIFY && insideTableCell) {
            val tier = cascade.winningTier(el, ancestors, inline, "text-align")
            if (tier != null && cascade.isThemeTier(tier)) {
                result = result.copy(textAlign = ownAuthorAlign ?: parent.textAlign)
            }
        }
        if (probe != null) CascadeProbe.hit(0L, parseMs, buildMs, secondPassMs)
        // CSS 2.1 §14.2：根元素（书里是 `html`）的背景传播到画布。树以 `body` 为根，
        // html 不建盒；这里在 body 自己没写任何背景时，用 html 的声明补整页底色/背景图。
        if (el.parent == null) {
            result = result.withHtmlCanvasBackground(
                el.htmlAttrs,
                declaredBackground = winners.containsKey("background-color") ||
                    winners.containsKey("background-image") ||
                    winners.containsKey("background"),
                declaredColor = winners.containsKey("color"),
            )
        }
        // 通用族替换放在等宽意图合并**之后**：合并靠「族栈只有一项通用名」识别裸预设，
        // 先展开会让它失效（书的等宽声明被主题字族抹掉）。
        // 继承来的族栈不再展开一次：父级已经展开过（`serif` 前面已缀上读者族），
        // 每层再展开会逐层重复缀同一个族名。
        if (result.fontFamilies === parent.fontFamilies) return result
        // 楷体 / 仿宋角色映射只认书本来源（作者样式 / 内联，含 important）；读者槽、主题、
        // UI 与自定义样式胜出的族栈不改写（来源判定只在槽非空且栈里真有角色候选时查询）。
        val roleCandidate = fontRoleAliases.isNotEmpty() && result.fontFamilies.any { fam ->
            fontFamilyRoleOf(fam)?.let { it in fontRoleAliases } == true
        }
        val bookOrigin = roleCandidate &&
            cascade.winningTier(el, ancestors, inline, "font-family")?.let { cascade.isBookTier(it) } == true
        return applyFontFamilyAliases(result, bookOrigin)
    }

    /**
     * CSS 2.1 §14.2 根元素传播：树以 `body` 为根，`html` 不建盒，于是根上声明的东西在这里补回。
     *
     * - **背景**：`body` 自己没声明任何背景时，用 `<html>` 的级联结果铺画布（根背景传播）。
     * - **文字色**：`color` 在浏览器里继承自 `html`，继承链在 body 断掉，故 body 没声明时补上。
     *
     * 两件事都只在 body **没写**时接管。这里用 html 的属性造一个虚拟元素参与同一套级联 ——
     * `html { … }`、`:root { … }`、`html.class` 与内联 `style` / `bgcolor` / `text` /
     * `background` 都能命中；`body` 的选择器不会误中。
     */
    private fun ComputedStyle.withHtmlCanvasBackground(
        htmlAttrs: Map<String, String>,
        declaredBackground: Boolean,
        declaredColor: Boolean,
    ): ComputedStyle {
        // 即使没有 html 属性也要跑一次 html 选择器：`html { … }` / `:root { … }` 不依赖属性。
        val html = MarkupElement("html", htmlAttrs)
        val inline = cascade.parseInline(htmlAttrs["style"])
        val winners = cascade.winningDeclarations(html, emptyList(), inline)
        if (winners.isEmpty()) return this
        val htmlStyle = computeStyle(
            winners,
            ComputedStyle(fontSizePx = rootFontPx, lineHeightRatio = CssDefaults.DEFAULT_LINE_HEIGHT),
            "html", null, false,
        )
        var out = this
        if (!declaredBackground &&
            (htmlStyle.backgroundColorHex != null || htmlStyle.backgroundImageUrl != null)
        ) {
            out = out.copy(
                backgroundColorHex = htmlStyle.backgroundColorHex,
                backgroundImageUrl = htmlStyle.backgroundImageUrl,
                backgroundRepeat = htmlStyle.backgroundRepeat,
                backgroundPosition = htmlStyle.backgroundPosition,
                backgroundSize = htmlStyle.backgroundSize,
                backgroundOrigin = htmlStyle.backgroundOrigin,
                backgroundClip = htmlStyle.backgroundClip,
            )
        }
        // `color` 在浏览器里是继承属性：html 上写的文字色本来就该落到 body。
        // 树以 body 为根，继承断在这里，故 body 自己没声明时补上。
        if (!declaredColor && htmlStyle.colorHex != null) out = out.copy(colorHex = htmlStyle.colorHex)
        return out
    }

    /**
     * @param lang 已规范化的主语言子标签（S7）。**单独传参而不让本函数自己读 `el`**：
     *   本函数是**纯函数**（只吃标量与 `w`/`parent`，无节点访问），给它加 `el` 会破坏这个性质，
     *   而 `lang` 是 HTML **属性**（不是 CSS 声明）本来就不在 `w` 里。三个调用点各自解析一次。
     * @param inPreformatted 本元素是否处于预格式化语境（`pre` 自身或其子树），由调用点从
     *   [el]/[ancestors] 判定好传进来，同样是为了不把节点访问塞进本函数。见 [resolveWhiteSpace]。
     */
    private fun computeStyle(
        w: Map<String, String>,
        parent: ComputedStyle,
        tag: String,
        lang: String?,
        inPreformatted: Boolean,
        /** 书当作标题用的段落：保留书的上下边距，段间距 / 主题段距不接管。 */
        headingParagraph: Boolean = false,
        /** 标题式段落的作者层上下边距原始值（含 `margin` 简写与单边；书没声明的边不填）。 */
        authorVerticalMargins: Map<String, String> = emptyMap(),
        /** 标题式段落的作者层 `text-indent` 原始值（书没写时缩进归零）。 */
        authorTextIndent: String? = null,
        /** 书用硬换行排成「一行一条」的段落：主题 / UI 的正文首行缩进不接管，听书的。 */
        lineOrientedParagraph: Boolean = false,
        /** 列表项自己打头的那一段（项目行）：齐左，不参与正文首行缩进。 */
        listItemOpeningParagraph: Boolean = false,
        /** 表格单元格（`td`/`th` 内）的段落：窄栏，正文首行缩进不接管，听书的（书没写就不缩）。 */
        tableCellParagraph: Boolean = false,
        /**
         * 表格单元格段落的作者层 `text-indent` 原始值（书没写为 null）：书自己给格子写了缩进
         * 说明它对窄栏有判断，照书的；沉默才归零。
         */
        tableCellAuthorTextIndent: String? = null,
    ): ComputedStyle {
        // 1) font-size first (em/% boxes resolve against this final value)
        val fontSize = resolveFontSize(w["font-size"], parent.fontSizePx)

        // Box sizes: split absolute (px/em/rem/unitless → px now) from `%` (kept for layout time,
        // resolved against the containing-block width). Keywords: `auto` → auto, `none` → no
        // constraint, `min-*` initial 0 (`auto` on min-* computes to 0).
        fun parseBoxSize(raw: String?): Pair<Float?, Float?> {
            if (raw == null) return null to null
            val t = raw.trim().lowercase()
            if (t == "auto" || t == "none" || t == "inherit" || t == "initial") return null to null
            val len = parseLength(t) ?: return null to null
            return when (len) {
                is Length.Percent -> null to len.value
                else -> len.devPx(fontSize, parent.fontSizePx) to null
            }
        }

        // R29 诊断：把 buildMs 拆成「边家族 / font-family 三连 / 其余」。
        // 见 CascadeProbe 的 KDoc——"153 行逐字段解析"不足以指导改动，得先量。
        val split = CascadeProbe.splitSink
        val tE = if (split != null) orilumn.reader.time.platformNowMs() else 0L
        val rawMargin = parseEdges(
            if (authorVerticalMargins.isEmpty()) w else w + authorVerticalMargins,
            "margin", "margin-top", "margin-right", "margin-bottom", "margin-left", fontSize, parent.fontSizePx,
        )
        // 段间距 (spacingScale): 调节语义 —— 在 cascade 结果之上按比例缩放 (作者 css / UA 默认值保留, 不替换).
        // 只动垂直 (top/bottom)；p/li 吃段间距，其余吃疏密。
        val isParagraph = tag.lowercase() in PARAGRAPH_TAGS
        val margin = when {
            // 段间距：绝对值（em × 本元素字号）直接定正文 p/li 的上下外边距，不看书原来写多少。
            // **书当作标题用的段落例外**：用作者层的上下边距（见 computeOne），段间距不接管。
            isParagraph && paragraphEm != null && !headingParagraph -> rawMargin.px.copy(
                top = paragraphEm * fontSize,
                bottom = paragraphEm * fontSize,
            )
            isParagraph -> rawMargin.px
            // 疏密：p/li 之外的块仍按比例缩放（书 / UA 的节奏保留，只调倍率）。
            gapScale != 1f -> rawMargin.px.copy(top = rawMargin.px.top * gapScale, bottom = rawMargin.px.bottom * gapScale)
            else -> rawMargin.px
        }
        // 段间距/疏密只改 px 分量；`%` 分量原样进入排版层（CSS 2.1 §8.3 按包含块宽解）。
        val marginPct = rawMargin.pct

        val width = parseBoxSize(w["width"])
        val maxWidth = parseBoxSize(w["max-width"])
        val minWidth = parseBoxSize(w["min-width"])
        // P3-b: background 简写一次解析（单属性优先，缺失才回落简写层）。
        val bgShort = w["background"]?.let { parseBackgroundShorthand(it, fontSize, parent.fontSizePx) }
        // P3-b: background-size 单属性优先，缺失才回落简写里的 `position / size`。
        val bgSize = w["background-size"]?.let { parseBackgroundSize(it, fontSize, parent.fontSizePx) }
            ?: bgShort?.size
            ?: BackgroundSize()
        // R29：边家族六兄弟在这里一次性算完（原本散在构造参数里逐个现算），
        // 这样"边"这一笔才量得全，也顺带去掉了构造参数里的求值。
        // R29 第三层：family 探针把六个家族**各计一笔**——前两层已否证
        // 「重复查表 / Pattern.compile / 切分开销」三个假设，剩下的必须定位到家族。
        val fam = CascadeProbe.familySink
        val t0b = if (fam != null) orilumn.reader.time.platformNowMs() else 0L
        val padding = parseEdges(w, "padding", "padding-top", "padding-right", "padding-bottom", "padding-left", fontSize, parent.fontSizePx)
        val eBox = if (fam != null) orilumn.reader.time.platformNowMs() - t0b else 0L
        val t1b = if (fam != null) orilumn.reader.time.platformNowMs() else 0L
        val borderEdges = parseBorderEdges(w, fontSize, parent.fontSizePx)
        val eWidth = if (fam != null) orilumn.reader.time.platformNowMs() - t1b else 0L
        val t2b = if (fam != null) orilumn.reader.time.platformNowMs() else 0L
        val borderColors = parseBorderColors(w)
        val eColor = if (fam != null) orilumn.reader.time.platformNowMs() - t2b else 0L
        val t3b = if (fam != null) orilumn.reader.time.platformNowMs() else 0L
        val borderStyles = parseBorderStyles(w)
        val eStyle = if (fam != null) orilumn.reader.time.platformNowMs() - t3b else 0L
        // eBox 起点不含 margin（它在 tE 之前就调了），把 margin 归到 eBox 里：
        // 拆两笔太碎，用「margin 单独一笔」不如把六个家族的**相对大小**定下来。
        val t4b = if (fam != null) orilumn.reader.time.platformNowMs() else 0L
        val radiusProbe = parseBorderRadius(w, fontSize, parent.fontSizePx)
        val eRadius = if (fam != null) orilumn.reader.time.platformNowMs() - t4b else 0L
        val (radiusPx, radiusPct) = radiusProbe
        // 该元素是否**真**声明了任何 border 相关属性。若绝大多数元素一个都没声明，
        // 那 34ms 花在"空跑六个家族"上（每个家族都要 listOf(4) + 4 次字符串拼接查表）。
        val anyBorder = if (w.keys.any { it.startsWith("border") }) 1L else 0L
        if (fam != null) CascadeProbe.hitFamily(eBox, eWidth, eColor, eStyle, eRadius, anyBorder)
        var edgeMs = 0L
        var fontMs = 0L
        if (split != null) edgeMs = orilumn.reader.time.platformNowMs() - tE
        val tF = if (split != null) orilumn.reader.time.platformNowMs() else 0L
        // font-family 三连：同一字符串被 parseFontFamily / parseFontFamilyList /
        // isMonospaceFamily 各解析一次。先取出来，供下面三处共用。
        // 通用族替换**不在这里做**：要先让 computeOne 的等宽意图合并
        // 看到原始族栈（只有一项通用名），再在返回前展开（见 [applyFontFamilyAliases]）。
        val famRaw = w["font-family"]
        val famList = famRaw?.let { parseFontFamilyList(it) }
        // 通用族的字重**不再由读者全局字体槽注入**：全局字体槽只挑字族，字重属于角色，
        // 由排版主题（原书设置下由书）决定。这里只读级联结果，不做任何事后改写。
        if (split != null) fontMs = orilumn.reader.time.platformNowMs() - tF
        if (split != null) CascadeProbe.hitSplit(edgeMs, fontMs)

        return ComputedStyle(
            fontSizePx = fontSize,
            lineHeightRatio = w["line-height"]?.let { parseLineHeight(it, fontSize, pxScale) } ?: parent.lineHeightRatio,
            colorHex = w["color"]?.let { parseCssColor(it) } ?: parent.colorHex,
            // 与 [fontWeight] 同源（此处只是级联值本身，无读者基线字重注入）。
            bold = w["font-weight"]?.let { parseFontWeightBold(it) } ?: parent.bold,
            italic = w["font-style"]?.let { parseFontStyleItalic(it) } ?: parent.italic,
            decoration = parseTextDecoration(w, fontSize, parent.fontSizePx),
            textIndentPx = when {
                // 标题式段落：缩进听书（书没写就归零），主题 / UI 的正文首行缩进不接管。
                headingParagraph && authorTextIndent != null ->
                    parseLength(authorTextIndent)?.devPx(fontSize, parent.fontSizePx) ?: 0f
                headingParagraph -> 0f
                // 硬换行排成的「一行一条」段落：同理听书的缩进，主题 / UI 不往里塞正文缩进。
                lineOrientedParagraph && authorTextIndent != null ->
                    parseLength(authorTextIndent)?.devPx(fontSize, parent.fontSizePx) ?: 0f
                // 列表项的项目行齐左：列表符号已经表达了这一层的缩进，项目行再缩两字会与
                // 下面的附属段落错位。同一项里后续段落不走这条，仍吃正文首行缩进。
                listItemOpeningParagraph -> 0f
                // 表格单元格：窄栏里正文缩进会吃掉半格，且文字贴格左缘更接近表格语义。
                // 书自己声明了缩进就听书的（它对这块行式排版有判断）。
                tableCellParagraph && tableCellAuthorTextIndent != null ->
                    parseLength(tableCellAuthorTextIndent)?.devPx(fontSize, parent.fontSizePx) ?: 0f
                tableCellParagraph -> 0f
                else -> w["text-indent"]?.let { v -> parseLength(v)?.devPx(fontSize, parent.fontSizePx) } ?: 0f
            },
            margin = margin,
            marginPct = marginPct,
            marginLeftAuto = isMarginAuto(w, left = true),
            marginRightAuto = isMarginAuto(w, left = false),
            padding = padding.px,
            paddingPct = padding.pct,
            border = borderEdges,
            backgroundColorHex = w["background-color"]?.let { parseCssColor(it) }
                ?: w["background"]?.let { extractColorToken(it) },
            // ---- P3-b: background-image / repeat / position (non-inherited; null = none) ----
            backgroundImageUrl = w["background-image"]?.let { extractUrlOrNone(it) }
                ?: bgShort?.url,
            backgroundRepeat = w["background-repeat"]?.let { parseBackgroundRepeat(it) }
                ?: bgShort?.repeat
                ?: BackgroundRepeat.REPEAT,
            backgroundPosition = w["background-position"]?.let { parseBackgroundPosition(it, fontSize, parent.fontSizePx) }
                ?: bgShort?.position
                ?: BackgroundPosition(),
            backgroundSize = bgSize,
            backgroundOrigin = w["background-origin"]?.let(::parseBackgroundBox)
                ?: bgShort?.origin
                ?: BackgroundBox.PADDING,
            backgroundClip = w["background-clip"]?.let(::parseBackgroundBox)
                ?: bgShort?.clip
                ?: BackgroundBox.BORDER,
            borderColors = borderColors,
            borderStyles = borderStyles,
            borderRadius = radiusPx,
            borderRadiusPct = radiusPct,
            textAlign = w["text-align"]?.let { parseTextAlign(it) } ?: parent.textAlign,
            // S7：HTML 属性（不在 `w` 里），继承；已由调用点规范化为主子标签。
            lang = lang ?: parent.lang,
            breakInside = parseBreakAny(w, "break-inside", "page-break-inside"),
            breakAfter = parseBreakAny(w, "break-after", "page-break-after"),
            breakBefore = parseBreakAny(w, "break-before", "page-break-before"),
            displayBlock = w["display"]?.let { isDisplayBlock(it.trim().lowercase()) } ?: false,
            displayNone = w["display"]?.trim()?.lowercase() == "none",
            // R29：改用上面已取出的 famRaw/famList，不再各自 w["font-family"] 查一次表。
            // 语义等价：原先三处都是 `w["font-family"]?.let { … } ?: parent.…`，
            // 同一个 key、同一个字符串，parseFontFamilyList 提前算一次供 fontFamilies 用。
            fontFamily = famRaw?.let { parseFontFamily(it) } ?: parent.fontFamily,
            fontFamilies = famList ?: parent.fontFamilies,
            // 字重只读级联结果：读者全局字体槽不再注入基线字重。
            fontWeight = w["font-weight"]?.let { parseFontWeight(it) } ?: parent.fontWeight,
            monospace = famRaw?.let { isMonospaceFamily(it) } ?: parent.monospace,
            // List markers: non-inherited, read directly off the `ul/ol` element's own declaration;
            // the `list-style` shorthand splits into type/position when single props are absent.
            listStyleType = w["list-style-type"]?.trim()?.lowercase()
                ?: extractListStyleType(w["list-style"]),
            listStylePosition = w["list-style-position"]?.trim()?.lowercase()
                ?: extractListStylePosition(w["list-style"]),
            // ---- P1 T3: text/box computed layer (defaults = old behavior, §6 inv.3) ----
            // `pre` 子树内的「不可折行」在此降级为 pre-wrap（理由见 [resolveWhiteSpace] 的 KDoc）。
            whiteSpace = resolveWhiteSpace(w["white-space"]?.let { parseWhiteSpace(it) } ?: parent.whiteSpace, inPreformatted),
            letterSpacingPx = w["letter-spacing"]?.let { parseSpacing(it, fontSize, parent.fontSizePx) }
                ?: parent.letterSpacingPx,
            wordSpacingPx = w["word-spacing"]?.let { parseSpacing(it, fontSize, parent.fontSizePx) }
                ?: parent.wordSpacingPx,
            textTransform = w["text-transform"]?.let { parseTextTransform(it) } ?: parent.textTransform,
            verticalAlign = w["vertical-align"]?.let { parseVerticalAlign(it) } ?: VerticalAlign.BASELINE,
            boxSizing = w["box-sizing"]?.let { parseBoxSizing(it) } ?: BoxSizing.CONTENT_BOX,
            // opacity is NOT inherited — nesting multiplies at compositing (P3); computed stays 1.
            opacity = w["opacity"]?.let { parseOpacity(it) } ?: 1f,
            // ---- P3-a: shadows / emphasis (defaults = none = old rendering) ----
            boxShadow = w["box-shadow"]?.let { parseShadow(it, fontSize, parent.fontSizePx, allowInset = true) }
                ?.let { BoxShadow(it.dx, it.dy, it.blur, it.colorHex) },
            textShadow = (w["text-shadow"] ?: w["-epub-text-shadow"])?.let { parseShadow(it, fontSize, parent.fontSizePx, allowInset = false) }
                ?.let { TextShadow(it.dx, it.dy, it.blur, it.colorHex) } ?: parent.textShadow,
            emphasisStyle = if ((w["text-emphasis-style"] ?: w["-epub-text-emphasis-style"] ?: w["text-emphasis"] ?: w["-epub-text-emphasis"]) != null) {
                parseEmphasisStyle(w)
            } else parent.emphasisStyle,
            emphasisUnder = if ((w["text-emphasis-position"] ?: w["-epub-text-emphasis-position"]) != null) {
                parseEmphasisUnder(w)
            } else parent.emphasisUnder,
            visibilityHidden = w["visibility"]?.trim()?.lowercase()?.let { it == "hidden" || it == "collapse" }
                ?: parent.visibilityHidden,
            overflow = parseOverflow(w) ?: OverflowValue.VISIBLE,
            positionRelative = w["position"]?.trim()?.lowercase() == "relative",
            relativeInset = parseRelativeInset(w, fontSize, parent.fontSizePx),
            overflowWrap = w["overflow-wrap"]?.trim()?.lowercase()?.let {
                when (it) { "break-word", "anywhere" -> OverflowWrap.BREAK_WORD; else -> OverflowWrap.NORMAL }
            } ?: parent.overflowWrap,
            wordBreak = w["word-break"]?.trim()?.lowercase()?.let {
                when (it) { "break-all" -> WordBreak.BREAK_ALL; else -> WordBreak.NORMAL }
            } ?: parent.wordBreak,
            directionRtl = w["direction"]?.trim()?.lowercase()?.let { it == "rtl" } ?: parent.directionRtl,
            // ---- P2: font-variant / font-stretch (inherited; computed only) ----
            fontVariant = w["font-variant"]?.let { parseFontVariant(it) } ?: parent.fontVariant,
            fontStretch = w["font-stretch"]?.let { parseFontStretch(it) } ?: parent.fontStretch,
            // ---- P1-2: table family (non-inherited; defaults = old geometry) ----
            borderSpacingH = w["border-spacing"]?.let { parseBorderSpacing(it, fontSize).first } ?: 0f,
            borderSpacingV = w["border-spacing"]?.let { parseBorderSpacing(it, fontSize).second } ?: 0f,
            borderCollapse = w["border-collapse"]?.trim()?.lowercase()?.let { it == "collapse" } ?: false,
            captionSideBottom = w["caption-side"]?.trim()?.lowercase()?.let { it == "bottom" } ?: false,
            emptyCellsHide = w["empty-cells"]?.trim()?.lowercase()?.let { it == "hide" } ?: false,
            tableLayoutFixed = w["table-layout"]?.trim()?.lowercase()?.let { it == "fixed" } ?: false,
            // ---- P4-a1: float / clear (non-inherited; NONE = old block behavior) ----
            floatSide = w["float"]?.trim()?.lowercase()?.let {
                when (it) { "left" -> FloatSide.LEFT; "right" -> FloatSide.RIGHT; else -> FloatSide.NONE }
            } ?: FloatSide.NONE,
            clearSide = w["clear"]?.trim()?.lowercase()?.let {
                when (it) {
                    "left", "inline-start" -> ClearSide.LEFT
                    "right", "inline-end" -> ClearSide.RIGHT
                    "both" -> ClearSide.BOTH
                    else -> ClearSide.NONE
                }
            } ?: ClearSide.NONE,
            // ---- P3-c: content/quotes/counters (computed only; consumption is char-stream level) ----
            content = w["content"]?.let { parseContent(it) },
            quotes = w["quotes"]?.let { parseQuotes(it) } ?: parent.quotes,
            counterReset = w["counter-reset"]?.let { parseCounterMap(it, 0) },
            counterIncrement = w["counter-increment"]?.let { parseCounterMap(it, 1) },
            // width/height/max-*/min-*: non-inherited; px-triple null = auto/none/0.
            // `%` on width/min/max-width is containing-block-relative (kept in *Pct for layout
            // time); `%` on height/max/min-height with an auto-height containing block is
            // indefinite per CSS 2.1 §10.6/§10.7 → treated as auto/none/0 (dropped here).
            widthPx = width.first,
            widthPct = width.second,
            heightPx = parseBoxSize(w["height"]).first,
            // heightPct: indefinite (auto-height CB) → always dropped, no field.
            maxWidthPx = maxWidth.first,
            maxWidthPct = maxWidth.second,
            minWidthPx = minWidth.first,
            minWidthPct = minWidth.second,
            maxHeightPx = parseBoxSize(w["max-height"]).first,
            minHeightPx = parseBoxSize(w["min-height"]).first,
        )
    }

    /** Whether a `font-family` value resolves to a monospace face (generic `monospace` or a common
     *  mono family). Inherited via [ComputedStyle.monospace]. */
    private fun isMonospaceFamily(value: String): Boolean {
        val v = value.lowercase()
        return listOf("monospace", "courier", "consolas", "monaco", "menlo", "mono").any { v.contains(it) }
    }

    /**
     * Resolves only whether [el] (and each ancestor on its path) is laid out as a block via CSS
     * `display`, without computing any other property — the expensive cascade+inheritance on the lazy
     * hot path is confined to this single check. [cache] memoizes each node's block-ness to avoid
     * re-resolving shared ancestors. Mirrors the heavy path's `styleMap[el].displayBlock` exactly.
     */
    fun resolveDisplayOnly(el: MarkupElement, cache: MutableMap<MarkupElement, Boolean>): Boolean {
        // `display` is non-inherited, but cascade selector matching still needs the ancestor chain, so
        // walk root→el to build it (# selector specificity) while resolving only the `display` winner.
        val fwd = ArrayList<MarkupElement>()
        var n: MarkupElement? = el
        while (n != null) { fwd.add(n); n = n.parent }
        fwd.reverse()
        val ancestors = ArrayList<MarkupElement>(fwd.size)
        var result = false
        for (node in fwd) {
            result = cache.getOrPut(node) {
                val winners = cascade.winningDeclarations(node, ancestors, cascade.parseInline(node.attrs["style"]))
                winners["display"]?.let { isDisplayBlock(it.trim().lowercase()) } ?: false
            }
            ancestors.add(node)
        }
        return result
    }

    /** True when any chapter/reader sheet declares `display`; cached after the first query. The box
     *  layouter uses this to decide whether the lazy hot path must consult CSS `display` at all. */
    fun hasDisplayDeclaration(): Boolean {
        var v = _hasDisplay
        if (v == null) { v = cascade.hasDisplayDeclaration(); _hasDisplay = v }
        return v
    }

    /**
     * Resolves whether [el] (and each ancestor on its path) is `display:none` — hidden entirely. Mirrors
     * [resolveDisplayOnly]'s ancestor walk on the same cascade, so the light path and the heavy path
     * (which reads `styleMap[el].displayNone`) agree byte-for-byte on hidden-ness.
     */
    fun resolveHidden(el: MarkupElement, cache: MutableMap<MarkupElement, Boolean>): Boolean {
        val fwd = ArrayList<MarkupElement>()
        var n: MarkupElement? = el
        while (n != null) { fwd.add(n); n = n.parent }
        fwd.reverse()
        val ancestors = ArrayList<MarkupElement>(fwd.size)
        for (node in fwd) {
            if (cache.getOrPut(node) {
                    val winners = cascade.winningDeclarations(node, ancestors, cascade.parseInline(node.attrs["style"]))
                    (winners["display"]?.trim()?.lowercase() ?: "") == "none"
                }) return true
            ancestors.add(node)
        }
        return false
    }

    private var _hasDisplay: Boolean? = null

    /** `::first-letter` 规则的章节级开关（懒缓存，与 [hasDisplayDeclaration] 同式）。 */
    fun hasFirstLetterRules(): Boolean {
        var v = _hasFirstLetter
        if (v == null) { v = cascade.hasFirstLetterRules(); _hasFirstLetter = v }
        return v
    }

    private var _hasFirstLetter: Boolean? = null

    /**
     * E23-b：本章样式表是否有**能出 px 的 `height` 声明**（`auto`/百分比不算）。轻路径据此决定
     * 要不要为「容器指定高差额」沿祖先链做一遍级联（见 `Cascade.hasBoxHeightDeclaration`）。
     */
    fun hasBoxHeightDeclaration(): Boolean {
        var v = _hasBoxHeight
        if (v == null) { v = cascade.hasBoxHeightDeclaration(); _hasBoxHeight = v }
        return v
    }

    private var _hasBoxHeight: Boolean? = null

    /**
     * Break values not declared default to [BreakRule.AUTO]. `avoid` (any variant, incl. `avoid-page`)
     * → [BreakRule.AVOID]; the forced values `always` / `page` / `left` / `right` / `recto` / `verso`
     * → [BreakRule.ALWAYS].
     *
     * Before 2026-10-11 anything without "avoid" became AUTO, so **forced breaks were
     * indistinguishable from AUTO** and every `break-before: always` / `page-break-before: always`
     * (and the `left`/`right`/`recto`/`verso` variants) was dropped. Valid `break-inside` only ever
     * takes auto/avoid, so mapping the forced values to ALWAYS cannot regress it (`breakInsideAvoid`
     * still tests `== AVOID`).
     */
    private fun parseBreakRule(value: String?): BreakRule {
        val v = value?.trim()?.lowercase() ?: return BreakRule.AUTO
        if (v.isEmpty()) return BreakRule.AUTO
        if (v.contains("avoid")) return BreakRule.AVOID
        return when (v) {
            "always", "page", "left", "right", "recto", "verso" -> BreakRule.ALWAYS
            else -> BreakRule.AUTO
        }
    }

    /** `break-*` with the legacy `page-break-*` alias (declared main wins, else alias). */
    private fun parseBreakAny(w: Map<String, String>, main: String, alias: String): BreakRule =
        parseBreakRule(w[main] ?: w[alias])

    /** Border width keywords (thin/medium/thick) → px per the CSS 2.1 suggested scale. */
    private fun borderWidthKeyword(token: String): Float? = when (token.trim().lowercase()) {
        "thin" -> 1f
        "medium" -> 3f
        "thick" -> 5f
        else -> null
    }

    /**
     * Resolves the four border widths. Per CSS, per-edge longhands win in the order:
     * `border-{side}-width` > `border-{side}` shorthand > `border-width` > `border` shorthand.
     * Lengths resolve against the element's own font-size; `thin/medium/thick` map to 1/3/5px.
     */
    private fun parseBorderEdges(w: Map<String, String>, fontSize: Float, parentFontPx: Float): Edges {
        fun lenOf(v: String?): Float? {
            if (v == null) return null
            val t = v.trim().lowercase()
            return borderWidthKeyword(t)?.times(pxScale) ?: parseLength(t)?.devPx(fontSize, parentFontPx)
        }
        // `border-width`: 1–4 slots like margin (thin/medium/thick allowed per slot).
        val widthSlots: Edges? = w["border-width"]?.let { v ->
            val toks = splitWs(v.trim()).map { lenOf(it) ?: 0f }
            when (toks.size) {
                1 -> Edges(toks[0], toks[0], toks[0], toks[0])
                2 -> Edges(toks[0], toks[1], toks[0], toks[1])
                3 -> Edges(toks[0], toks[1], toks[2], toks[1])
                else -> Edges(toks[0], toks[1], toks[2], toks[3])
            }
        }
        val borderUniform = w["border"]?.let { extractFirstLength(it, fontSize, parentFontPx) } ?: 0f
        fun side(sideName: String): Float =
            lenOf(w["border-$sideName-width"])
                ?: w["border-$sideName"]?.let { extractFirstLength(it, fontSize, parentFontPx) }
                ?: when (sideName) {
                    "top" -> widthSlots?.top; "right" -> widthSlots?.right
                    "bottom" -> widthSlots?.bottom; else -> widthSlots?.left
                }
                ?: borderUniform
        return Edges(side("top"), side("right"), side("bottom"), side("left"))
    }

    /** First numeric-length token of a mixed shorthand (e.g. `2px solid #ff0000` → 2); 0 when none. */
    private fun extractFirstLength(value: String, fontSize: Float, parentFontPx: Float): Float {
        val m = LENGTH_TOKEN.find(value) ?: return 0f
        if (m.value.lowercase() == "auto") return 0f
        return parseLength(m.value)?.devPx(fontSize, parentFontPx) ?: 0f
    }

    /** Finds the first parseable CSS color value inside any shorthand. Unlike a naive whitespace
     *  split, this correctly groups parenthesised functions — `hsl(234, 21%, 23%)`,
     *  `rgba(0,0,0,0.5)`, `calc(...)` etc. — so CSS values with commas inside parens are not torn
     *  apart into unparseable fragments. Plain words (`red`, `transparent`) and hex (`#ccc`) still
     *  work as single tokens. */
    private fun extractColorToken(value: String): String? {
        val v = value.trim()
        var i = 0
        val n = v.length
        while (i < n) {
            // skip whitespace
            while (i < n && v[i].isWhitespace()) i++
            if (i >= n) break
            val start = i
            var depth = 0
            while (i < n) {
                val c = v[i]
                when {
                    c == '(' -> depth++
                    c == ')' -> { if (depth > 0) depth-- }
                    depth == 0 && c.isWhitespace() -> break
                }
                i++
            }
            val tok = v.substring(start, i)
            parseCssColor(tok)?.let { return it }
        }
        return null
    }

    /**
     * P3-b `background-image: url(...)` 取链（引号/裸链均可；`none`/无 url 即 null）。
     * 首个 `url()` 生效（多重背景不在范围，只取第一层；`background-size` 后的 `/` 也不解析）。
     */
    private fun extractUrlOrNone(value: String): String? {
        if (value.trim().equals("none", ignoreCase = true)) return null
        return extractUrl(value)
    }

    /** 首个 `url(...)` 内链（去引号/去空白；无即 null）。`data:` 链原样保留，绘制层解不到即跳过。 */
    private fun extractUrl(value: String): String? {
        val idx = value.indexOf("url(", ignoreCase = true)
        if (idx < 0) return null
        val end = value.indexOf(')', idx + 4)
        if (end < 0) return null
        return value.substring(idx + 4, end).trim().trim('\'').trim('"').trim().takeIf { it.isNotEmpty() }
    }

    /** 按空白切分但不撕开括号函数（`url(a b.png)` 内的空白保留；`rgb(...)` 同理）。 */
    private fun splitValueTokens(value: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var quote = '\u0000'
        val cur = StringBuilder()
        for (c in value) {
            when {
                quote != '\u0000' -> {
                    cur.append(c)
                    if (c == quote) quote = '\u0000'
                }
                c == '\'' || c == '"' -> { quote = c; cur.append(c) }
                c == '(' -> { depth++; cur.append(c) }
                c == ')' -> { if (depth > 0) depth--; cur.append(c) }
                c.isWhitespace() && depth == 0 -> {
                    if (cur.isNotEmpty()) { out.add(cur.toString()); cur.clear() }
                }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    /**
     * P3-b `background-repeat` 解析（单关键字全覆盖；双值 `repeat no-repeat` 等常用组合映射；
     * 其余非法回初值 `repeat`）。`repeat-x/y` 只在单值时合法，双值混用即回初值。
     */
    private fun parseBackgroundRepeat(value: String): BackgroundRepeat {
        val toks = splitWs(value.trim().lowercase()).filter { it.isNotBlank() }
        if (toks.size == 1) return when (toks[0]) {
            "repeat-x" -> BackgroundRepeat.REPEAT_X
            "repeat-y" -> BackgroundRepeat.REPEAT_Y
            "no-repeat" -> BackgroundRepeat.NO_REPEAT
            else -> BackgroundRepeat.REPEAT // "repeat" + 非法值
        }
        if (toks.size == 2) {
            val (h, v) = toks[0] to toks[1]
            val hRep = h == "repeat"
            val hNo = h == "no-repeat"
            val vRep = v == "repeat"
            val vNo = v == "no-repeat"
            if (hRep && vRep) return BackgroundRepeat.REPEAT
            if (hRep && vNo) return BackgroundRepeat.REPEAT_X
            if (hNo && vRep) return BackgroundRepeat.REPEAT_Y
            if (hNo && vNo) return BackgroundRepeat.NO_REPEAT
        }
        return BackgroundRepeat.REPEAT
    }

    /**
     * P3-b `background-position` 解析（关键字 left/center/right/top/bottom、`%`、长度 px/em/rem；
     * 单值另一轴按规范回 `center`；`top left` 类双关键字自动归轴；三/四值「边 + 偏移」写法见
     * [parseEdgeOffsetPosition]）。
     */
    private fun parseBackgroundPosition(value: String, fontSize: Float, parentFontPx: Float): BackgroundPosition {
        val toks = splitValueTokens(value).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        // 三/四值写法（CSS Backgrounds 3 §3.6）：`<edge> <offset>` 对，缺的轴回 center。
        if (toks.size >= 3) parseEdgeOffsetPosition(toks, fontSize, parentFontPx)?.let { return it }
        val take = toks.take(3)
        var xPct: Float? = null
        var yPct: Float? = null
        var xPx = 0f
        var yPx = 0f
        var xSet = false
        var ySet = false
        var count = 0
        for (tok in take) {
            val t = tok.trim().lowercase()
            if (t.isEmpty() || count >= 2) continue
            when {
                t == "left" -> { xPct = 0f; xSet = true; count++ }
                t == "right" -> { xPct = 1f; xSet = true; count++ }
                t == "top" -> { yPct = 0f; ySet = true; count++ }
                t == "bottom" -> { yPct = 1f; ySet = true; count++ }
                t == "center" -> {
                    if (!xSet) { xPct = 0.5f; xSet = true } else if (!ySet) { yPct = 0.5f; ySet = true }
                    count++
                }
                else -> {
                    val len = parseLength(t) ?: continue // 颜色/attachment 等非位置 token 跳过
                    if (len is Length.Percent) {
                        val f = (len.value / 100f).coerceIn(-2f, 2f)
                        if (!xSet) { xPct = f; xSet = true } else if (!ySet) { yPct = f; ySet = true }
                    } else {
                        val px = len.devPx(fontSize, parentFontPx)
                        if (!xSet) { xPx = px; xPct = 0f; xSet = true } else if (!ySet) { yPx = px; yPct = 0f; ySet = true }
                    }
                    count++
                }
            }
        }
        // 单值另一轴回 center（规范）；零值回初值 0% 0%。
        if (count == 1) {
            if (!xSet) { xPct = 0.5f }
            if (!ySet) { yPct = 0.5f }
        }
        return BackgroundPosition(xPct ?: 0f, yPct ?: 0f, xPx, yPx)
    }

    /**
     * CSS Backgrounds 3 §3.6 的三/四值 `background-position`：`right 10px bottom 20%`。
     *
     * 每个偏移都必须紧跟在**边关键字**之后（`left`/`right` 定 X，`top`/`bottom` 定 Y）；
     * 省略偏移即 0，缺的轴回 `center`。百分比偏移相对**盒宽/盒高**（不是 box−image），
     * 所以单独存进 [BackgroundPosition.xOffsetPct]/[BackgroundPosition.yOffsetPct]。
     * 语法不成立（长度开头、同轴重复、center 带偏移、超过四值）返回 null，交回旧的两值解析。
     */
    private fun parseEdgeOffsetPosition(
        toks: List<String>,
        fontSize: Float,
        parentFontPx: Float,
    ): BackgroundPosition? {
        if (toks.size > 4) return null
        var xPct: Float? = null
        var yPct: Float? = null
        var xPx = 0f
        var yPx = 0f
        var xOffPct = 0f
        var yOffPct = 0f
        var i = 0
        while (i < toks.size) {
            val t = toks[i]
            val isX = t == "left" || t == "right"
            val isY = t == "top" || t == "bottom"
            if (!isX && !isY && t != "center") return null
            var offPct: Float? = null
            var offPx: Float? = null
            if (i + 1 < toks.size) {
                val len = parseLength(toks[i + 1])
                if (len != null) {
                    if (len is Length.Percent) offPct = len.value / 100f
                    else offPx = len.devPx(fontSize, parentFontPx)
                    i++
                }
            }
            when {
                isX -> {
                    if (xPct != null) return null
                    val fromRight = t == "right"
                    xPct = if (fromRight) 1f else 0f
                    val sign = if (fromRight) -1f else 1f
                    if (offPct != null) xOffPct = sign * offPct
                    if (offPx != null) xPx = sign * offPx
                }
                isY -> {
                    if (yPct != null) return null
                    val fromBottom = t == "bottom"
                    yPct = if (fromBottom) 1f else 0f
                    val sign = if (fromBottom) -1f else 1f
                    if (offPct != null) yOffPct = sign * offPct
                    if (offPx != null) yPx = sign * offPx
                }
                else -> {
                    // `center` 不带偏移，占尚未指定的那个轴。
                    if (offPct != null || offPx != null) return null
                    if (xPct == null) xPct = 0.5f else if (yPct == null) yPct = 0.5f else return null
                }
            }
            i++
        }
        return BackgroundPosition(xPct ?: 0.5f, yPct ?: 0.5f, xPx, yPx, xOffPct, yOffPct)
    }

    /**
     * P3-b `background-size` 解析（`auto` / `cover` / `contain` / 长度 / `%`，单值或两值）。
     *
     * 单独声明与 `background` 简写里的 `position / size` 共用本函数（简写侧先把 `/` 之后的
     * 1–2 个 token 切出来）。三值以上 / 任一非法 token 整条丢弃（浏览器 fail-closed）。
     */
    private fun parseBackgroundSize(value: String, fontSize: Float, parentFontPx: Float): BackgroundSize {
        val toks = splitValueTokens(value.trim().lowercase())
        if (toks.isEmpty()) return BackgroundSize()
        if (toks.size == 1) {
            when (toks[0]) {
                "cover" -> return BackgroundSize(mode = BackgroundSizeMode.COVER)
                "contain" -> return BackgroundSize(mode = BackgroundSizeMode.CONTAIN)
                "auto" -> return BackgroundSize()
            }
        }
        if (toks.size > 2) return BackgroundSize()

        fun axis(tok: String): Pair<Float, Float>? {
            if (tok == "auto") return -1f to -1f
            val len = parseLength(tok) ?: return null
            return if (len is Length.Percent) -1f to len.value / 100f
            else len.devPx(fontSize, parentFontPx) to -1f
        }

        val w = axis(toks[0]) ?: return BackgroundSize()
        val h = if (toks.size == 2) axis(toks[1]) ?: return BackgroundSize() else -1f to -1f
        return BackgroundSize(
            widthPx = w.first,
            widthPct = w.second,
            heightPx = h.first,
            heightPct = h.second,
        )
    }

    /**
     * P3-b `background` 简写扫描（CSS Backgrounds 3 §2.10 `<bg-layer>`）：
     * 首个 `url()` 为图层；repeat 关键字（1–2 个）为平铺；颜色 token 跳过
     * （`background-color` 侧已提）；`/` 之后的 1–2 个 token 为 `background-size`；
     * `<box>` 关键字按规范顺序**首个 origin、次个 clip**（只给一个时两者同值）；
     * `scroll`/`fixed`/`local`（`background-attachment`）不在范围，忽略。
     */
    private fun parseBackgroundShorthand(value: String, fontSize: Float, parentFontPx: Float): BgShorthand {
        if (value.trim().equals("none", ignoreCase = true)) return BgShorthand()
        val url = extractUrl(value)
        val slash = topLevelSlash(value)
        val head = if (slash >= 0) value.substring(0, slash) else value
        val tail = if (slash >= 0) value.substring(slash + 1) else ""
        val toks = splitValueTokens(head)
        val repeats = ArrayList<String>()
        val poss = ArrayList<String>()
        val boxes = ArrayList<BackgroundBox>()
        for (tok in toks) {
            val t = tok.trim().lowercase()
            if (t.isEmpty() || t.contains("url(", ignoreCase = true)) continue
            if (t in setOf("repeat", "no-repeat", "repeat-x", "repeat-y")) {
                repeats.add(t)
                continue
            }
            val box = boxKeyword(t)
            if (box != null) {
                boxes.add(box)
                continue
            }
            if (t in setOf("left", "center", "right", "top", "bottom")) {
                poss.add(tok)
                continue
            }
            if (parseCssColor(tok) != null) continue // 颜色归 background-color 侧
            if (parseLength(t) != null) poss.add(tok)
            // 其余（scroll/fixed/local 等）忽略
        }
        val rep = repeats.takeIf { it.isNotEmpty() }?.let { parseBackgroundRepeat(it.joinToString(" ")) }
        val pos = poss.takeIf { it.isNotEmpty() }?.let { parseBackgroundPosition(it.joinToString(" "), fontSize, parentFontPx) }
        // 斜杠后的 1–2 个 token 是 `background-size`；`url(...)` 是图层、不是尺寸（`center/cover url(x)`）。
        val sizeToks = splitValueTokens(tail)
            .filter { it.isNotBlank() && !it.contains("url(", ignoreCase = true) }
            .take(2)
        val size = sizeToks.takeIf { it.isNotEmpty() }?.let { parseBackgroundSize(it.joinToString(" "), fontSize, parentFontPx) }
        // `<box>`：首个 = origin，次个 = clip；只给一个时两者同值（规范 §2.10）。
        val origin = boxes.getOrNull(0)
        val clip = boxes.getOrNull(1) ?: origin
        return BgShorthand(url, rep, pos, size, origin, clip)
    }

    /** 简写里的 `<box>` 关键字（`border-box` / `padding-box` / `content-box`）。 */
    private fun boxKeyword(t: String): BackgroundBox? = when (t) {
        "border-box" -> BackgroundBox.BORDER
        "padding-box" -> BackgroundBox.PADDING
        "content-box" -> BackgroundBox.CONTENT
        else -> null
    }

    /** `background-origin` / `background-clip` 长属性：只认三个盒关键字（`text` 不在范围）。 */
    private fun parseBackgroundBox(value: String): BackgroundBox? =
        boxKeyword(value.trim().lowercase())

    /** 顶层（括号/引号之外）第一个 `/` 的下标（`background` 简写的 `position / size` 分隔）。 */
    private fun topLevelSlash(value: String): Int {
        var depth = 0
        var quote = '\u0000'
        for (i in value.indices) {
            val c = value[i]
            when {
                quote != '\u0000' -> if (c == quote) quote = '\u0000'
                c == '\'' || c == '"' -> quote = c
                c == '(' -> depth++
                c == ')' -> if (depth > 0) depth--
                c == '/' && depth == 0 -> return i
            }
        }
        return -1
    }

    /** `background` 简写的解析结果（单属性优先、缺失才回落到这里）。 */
    private class BgShorthand(
        val url: String? = null,
        val repeat: BackgroundRepeat? = null,
        val position: BackgroundPosition? = null,
        val size: BackgroundSize? = null,
        val origin: BackgroundBox? = null,
        val clip: BackgroundBox? = null,
    )

    /**
     * P3-c `content` 解析（`none`/`normal` 即 null；字符串/attr()/counter()/counters()/
     * 引号关键字逐 token；任一 token 非法即整声明丢弃，浏览器同式 fail-closed）。
     */
    private fun parseContent(value: String): List<ContentItem>? {
        val t = value.trim()
        if (t.equals("none", ignoreCase = true) || t.equals("normal", ignoreCase = true)) return null
        val out = ArrayList<ContentItem>()
        for (tok in splitValueTokens(t)) {
            val item = parseContentToken(tok) ?: return null
            out.add(item)
        }
        return out.takeIf { it.isNotEmpty() }
    }

    private fun parseContentToken(tok: String): ContentItem? {
        val t = tok.trim()
        if (t.length >= 2 && ((t.startsWith('"') && t.endsWith('"')) || (t.startsWith('\'') && t.endsWith('\'')))) {
            return ContentItem.Str(unescapeCssString(t.substring(1, t.length - 1)))
        }
        val low = t.lowercase()
        when (low) {
            "open-quote" -> return ContentItem.OpenQuote
            "close-quote" -> return ContentItem.CloseQuote
            "no-open-quote" -> return ContentItem.NoOpenQuote
            "no-close-quote" -> return ContentItem.NoCloseQuote
        }
        if (low.startsWith("attr(") && t.endsWith(")")) {
            val name = t.substring(5, t.length - 1).trim().lowercase().takeIf { it.isNotEmpty() } ?: return null
            return ContentItem.Attr(name)
        }
        if (low.startsWith("counter(") && t.endsWith(")")) {
            val args = splitFnArgs(t.substring(8, t.length - 1))
            val name = args.getOrNull(0)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            val style = args.getOrNull(1)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "decimal"
            return ContentItem.Counter(name, style)
        }
        if (low.startsWith("counters(") && t.endsWith(")")) {
            val args = splitFnArgs(t.substring(9, t.length - 1))
            val name = args.getOrNull(0)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            val sepRaw = args.getOrNull(1)?.trim() ?: return null
            val sep = unquoteToken(sepRaw) ?: return null
            val style = args.getOrNull(2)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "decimal"
            return ContentItem.Counters(name, sep, style)
        }
        // url()/linear-gradient() 等绘制型 content 在重排阅读器无字符口径，整声明丢弃。
        return null
    }

    /** CSS 字符串转义最小集（`\\`、引号、行继续；`\XX ` 十六进制取首字符近似）。 */
    private fun unescapeCssString(s: String): String {
        if (s.indexOf('\\') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\' || i + 1 >= s.length) {
                sb.append(c)
                i++
                continue
            }
            val n = s[i + 1]
            when {
                n == '\n' -> i += 2 // 行继续：吞掉
                n == '\\' || n == '"' || n == '\'' -> { sb.append(n); i += 2 }
                else -> { sb.append(n); i += 2 } // \XX 十六进制等：近似取字面
            }
        }
        return sb.toString()
    }

    /** 函数参数按顶层逗号切分（引号内逗号保留，`counters(x, ", ")` 同式）。 */
    private fun splitFnArgs(inner: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var quote = '\u0000'
        val cur = StringBuilder()
        for (c in inner) {
            when {
                quote != '\u0000' -> {
                    cur.append(c)
                    if (c == quote) quote = '\u0000'
                }
                c == '\'' || c == '"' -> { quote = c; cur.append(c) }
                c == '(' -> { depth++; cur.append(c) }
                c == ')' -> { if (depth > 0) depth--; cur.append(c) }
                c == ',' && depth == 0 -> { out.add(cur.toString()); cur.clear() }
                else -> cur.append(c)
            }
        }
        out.add(cur.toString())
        return out
    }

    /** 去一层引号（非引号 token 即 null；调用方判定合法性）。 */
    private fun unquoteToken(tok: String): String? {
        val t = tok.trim()
        if (t.length >= 2 && ((t.startsWith('"') && t.endsWith('"')) || (t.startsWith('\'') && t.endsWith('\'')))) {
            return unescapeCssString(t.substring(1, t.length - 1))
        }
        return null
    }

    /**
     * P3-c `quotes` 解析（字符串成对；奇数尾项丢弃 fail-open；空即 null）。
     */
    private fun parseQuotes(value: String): List<String>? {
        val out = ArrayList<String>()
        for (tok in splitValueTokens(value)) {
            out.add(unquoteToken(tok) ?: return null)
        }
        if (out.isEmpty()) return null
        if (out.size % 2 == 1) out.removeAt(out.lastIndex)
        return out.takeIf { it.isNotEmpty() }
    }

    /**
     * P3-c `counter-reset`/`counter-increment` 解析（`none` 即 null；`name [int]` 连写，
     * 缺省整数 reset=0/increment=1；孤立整数跳过）。
     */
    private fun parseCounterMap(value: String, defaultInt: Int): Map<String, Int>? {
        val t = value.trim()
        if (t.equals("none", ignoreCase = true)) return null
        val out = LinkedHashMap<String, Int>()
        var pending: String? = null
        fun flush() {
            pending?.let { out[it] = defaultInt }
            pending = null
        }
        for (tok in splitValueTokens(t)) {
            val w = tok.trim().lowercase()
            if (w.isEmpty()) continue
            val num = w.toIntOrNull()
            if (num != null) {
                if (pending != null) {
                    out[pending!!] = num
                    pending = null
                }
                // 孤立整数：跳过
            } else {
                flush()
                pending = w
            }
        }
        flush()
        return out.takeIf { it.isNotEmpty() }
    }
    /**
     * Per-edge border colors: `border-{side}-color` > `border-{side}` shorthand color >
     * `border-color` slots (1–4) > `border` shorthand color. Null object = no color declared
     * anywhere (each edge then falls back to currentColor/text color at draw). Null edges inside
     * a non-null object also fall back to currentColor. A lone per-edge declaration (e.g. only
     * `border-left: 1px solid rgba(...)`) covers the common `blockquote` left-rule pattern.
     */
    private fun parseBorderColors(w: Map<String, String>): BorderColorEdges? {
        // `border-color` shorthand → 1–4 slots (top, right, bottom, left, margin-style).
        val globalSlots: List<String?>? = w["border-color"]?.let { v ->
            val raw = splitWs(v).map { it.ifBlank { null } }
            when (raw.size) {
                1 -> listOf(raw[0], raw[0], raw[0], raw[0])
                2 -> listOf(raw[0], raw[1], raw[0], raw[1])
                3 -> listOf(raw[0], raw[1], raw[2], raw[1])
                else -> listOf(raw[0], raw[1], raw[2], raw[3])
            }
        }
        val globalColor = w["border"]?.let { extractColorToken(it) }
        fun colorOf(raw: String?): String? = raw?.let { parseCssColor(it.trim()) }
        // R29：显式四槽替代 `listOf(4) + mapIndexed`，key 走 companion 常量（原为每次拼接）。
        // `borderSides` 关闭时走原样臂，供 A/B 量这一刀的真实收益。
        val out: Array<String?> = arrayOfNulls<String>(4).also { a ->
            for (i in 0 until 4) {
                a[i] = colorOf(w[BORDER_SIDE_COLOR_KEYS[i]])
                    ?: w[BORDER_SIDE_KEYS[i]]?.let { extractColorToken(it) }
                    ?: colorOf(globalSlots?.get(i))
                    ?: globalColor
            }
        }
        if (out[0] == null && out[1] == null && out[2] == null && out[3] == null && globalSlots == null) return null
        return BorderColorEdges(out[0], out[1], out[2], out[3])
    }

    /** Border style keyword words (unsupported 3D ones degrade to solid at draw; CSS-wide ignored). */
    private val BORDER_STYLE_WORDS = setOf("none", "hidden", "solid", "dashed", "dotted", "double")

    /** First border-style keyword inside a mixed shorthand (`2px solid red` → "solid"). */
    private fun borderStyleWordIn(value: String): String? {
        for (tok in splitWs(value)) {
            val t = tok.trim().lowercase()
            if (t in BORDER_STYLE_WORDS) return t
        }
        return null
    }

    private fun borderStyleOf(word: String): BorderStyle = when (word) {
        "solid" -> BorderStyle.SOLID
        "dashed" -> BorderStyle.DASHED
        "dotted" -> BorderStyle.DOTTED
        "double" -> BorderStyle.DOUBLE
        else -> BorderStyle.NONE // "none" | "hidden" (hidden draws like none outside collapse)
    }

    /**
     * Per-edge `border-style`: `border-{side}-style` > `border-{side}` shorthand keyword >
     * `border-style` slots (1–4) > `border` shorthand keyword. Null object = nothing declared —
     * the drawer then falls back to solid (old behavior). Explicit `none`/`hidden` edges never draw.
     */
    private fun parseBorderStyles(w: Map<String, String>): BorderStyleEdges? {
        val slotWords: List<String?>? = w["border-style"]?.let { v ->
            val kws = splitWs(v).map { it.trim().lowercase() }
                .filter { it in BORDER_STYLE_WORDS }
            if (kws.isEmpty()) return@let null
            when (kws.size) {
                1 -> listOf(kws[0], kws[0], kws[0], kws[0])
                2 -> listOf(kws[0], kws[1], kws[0], kws[1])
                3 -> listOf(kws[0], kws[1], kws[2], kws[1])
                else -> listOf(kws[0], kws[1], kws[2], kws[3])
            }
        }
        val borderWord = w["border"]?.let { borderStyleWordIn(it) }
        var declared = false
        // R29：同上，显式四槽 + 常量 key。
        val out: Array<BorderStyle?> = arrayOfNulls(4)
        for (i in 0 until 4) {
            val word = w[BORDER_SIDE_STYLE_KEYS[i]]?.trim()?.lowercase()?.takeIf { it in BORDER_STYLE_WORDS }
                ?: w[BORDER_SIDE_KEYS[i]]?.let { borderStyleWordIn(it) }
                ?: slotWords?.get(i)
                ?: borderWord
            if (word == null) continue
            declared = true
            out[i] = borderStyleOf(word)
        }
        if (!declared) return null
        return BorderStyleEdges(out[0] ?: BorderStyle.NONE, out[1] ?: BorderStyle.NONE,
            out[2] ?: BorderStyle.NONE, out[3] ?: BorderStyle.NONE)
    }

    /**
     * P3-a `box-shadow`/`text-shadow` 解析：`[inset?] dx dy [blur] [spread?] [color]`。
     * `inset`/spread 不支持（内阴影无简单绘制口径）→ 整个声明丢弃；
     * 颜色认 `#hex`（三位/六位/八位，落盘前归一成 `#aarrggbb`）；没写颜色 ⇒ `null`＝
     * `currentColor`，由绘制点按文本色解；写了但解不出 ⇒ 整条声明丢弃（CSS 口径）。
     */
    private fun parseShadow(value: String, fontSize: Float, parentFontPx: Float, allowInset: Boolean): BoxShadowParts? {
        val toks = splitWs(value.trim()).filter { it.isNotBlank() }
        if (toks.isEmpty()) return null
        if (toks.any { it.equals("inset", ignoreCase = true) }) return null
        if (toks.firstOrNull()?.equals("none", ignoreCase = true) == true) return null
        val lens = ArrayList<Float>()
        var color: String? = null
        for (t in toks) {
            if (t.startsWith("#") && color == null) {
                // 颜色**立即归一**成 `#aarrggbb`（`parseCssColor` 认 #rgb/#rrggbb/#rrggbbaa 与命名色）。
                // 曾经原样存 `#eff` 这类三位简写，落墨侧的解码器只认 6/8 位 ⇒ 解不出就回落成黑色，
                // 于是「几乎看不见的浅色阴影」被画成黑色重影，标题凭空变粗。
                // 解不出 ⇒ 整条声明无效（CSS 口径），丢弃而不是带着坏颜色落墨。
                color = parseCssColor(t) ?: return null
                continue
            }
            val len = parseLength(t.lowercase()) ?: return null // 未知 token 即整声明丢弃
            if (len is Length.Percent) return null
            lens.add(len.devPx(fontSize, parentFontPx))
        }
        if (lens.size < 2) return null
        if (lens.size > 4) return null // 含 spread（第 4 长度）→ 不支持
        return BoxShadowParts(lens[0], lens[1], lens.getOrElse(2) { 0f }.coerceAtLeast(0f), color)
    }

    private class BoxShadowParts(val dx: Float, val dy: Float, val blur: Float, val colorHex: String?)

    /** P3-a `text-emphasis` 系解析（style＋position；颜色恒走文本色）。 */
    private fun parseEmphasisStyle(w: Map<String, String>): EmphasisStyle {
        val raw = (w["text-emphasis-style"] ?: w["-epub-text-emphasis-style"]
            ?: w["text-emphasis"] ?: w["-epub-text-emphasis"] ?: "").trim().lowercase()
        if (raw.isEmpty() || raw == "none") return EmphasisStyle.NONE
        return when {
            raw.contains("circle") -> EmphasisStyle.CIRCLE
            raw.contains("dot") || raw.contains("sesame") -> EmphasisStyle.DOT
            raw.contains("filled") -> EmphasisStyle.DOT // filled 无形状即点
            else -> EmphasisStyle.NONE // triangle/double-circle 等暂不支持
        }
    }

    private fun parseEmphasisUnder(w: Map<String, String>): Boolean {
        val raw = (w["text-emphasis-position"] ?: w["-epub-text-emphasis-position"] ?: "").trim().lowercase()
        return raw.contains("under")
    }
    /**
     * `border-radius` geometry: shorthand 1–4 lengths (TL TR BR BL) overridden per corner by
     * `border-*-radius`. px/em/rem resolve now; `%` is box-size-relative and returns in the
     * second [CornerRadius] as 0..1 fractions (resolved+clamped at the P3-a draw point).
     */
    private fun parseBorderRadius(w: Map<String, String>, fontSize: Float, parentFontPx: Float): Pair<CornerRadius, CornerRadius> {
        fun pxAndPct(v: String?): Pair<Float, Float> {
            if (v == null) return 0f to 0f
            val first = splitRadius(v.trim()).firstOrNull()?.lowercase() ?: return 0f to 0f
            val len = parseLength(first) ?: return 0f to 0f
            // `%` kept as a 0..1 fraction (resolved+clamped against box dims at draw).
            if (len is Length.Percent) return 0f to (len.value / 100f).coerceIn(0f, 10f)
            return len.devPx(fontSize, parentFontPx).coerceAtLeast(0f) to 0f
        }
        val slots: List<String>? = w["border-radius"]?.let { splitWs(it) }?.filter { it.isNotBlank() }
        val quad = when {
            slots == null || slots.isEmpty() -> listOf(null, null, null, null)
            slots.size == 1 -> listOf(slots[0], slots[0], slots[0], slots[0])
            slots.size == 2 -> listOf(slots[0], slots[1], slots[0], slots[1])
            slots.size == 3 -> listOf(slots[0], slots[1], slots[2], slots[1])
            else -> listOf(slots[0], slots[1], slots[2], slots[3])
        }
        fun corner(prop: String, q: String?): Pair<Float, Float> = pxAndPct(w[prop] ?: q)
        val tl = corner("border-top-left-radius", quad[0])
        val tr = corner("border-top-right-radius", quad[1])
        val br = corner("border-bottom-right-radius", quad[2])
        val bl = corner("border-bottom-left-radius", quad[3])
        return CornerRadius(tl.first, tr.first, br.first, bl.first) to
            CornerRadius(tl.second, tr.second, br.second, bl.second)
    }

    /**
     * Resolves a box edge group from its shorthand + per-side properties. Individual `-top/-right/
     * -bottom/-left` win over the shorthand, and per-side values that are absent fall back to the
     * shorthand's matching slot. `margin: auto` is treated as 0 (block horizontal auto-centering is
     * a later refinement). Does not inherit (initial values are 0).
     */
    /**
     * 横向 margin auto 判定（表/块居中）：显式 `margin-left/right: auto` 优先；
     * 否则看 `margin` 简写的对应槽（top right bottom left；2 值取左右槽，3 值取中槽）。
     */
    private fun isMarginAuto(w: Map<String, String>, left: Boolean): Boolean {
        val side = if (left) "margin-left" else "margin-right"
        w[side]?.trim()?.lowercase()?.let { return it == "auto" }
        val sh = w["margin"]?.trim()?.let { splitWs(it) }?.filter { it.isNotEmpty() } ?: return false
        if (sh.isEmpty()) return false
        // TRBL 槽位：left 取 1（2/3 值）或 3（4 值）；right 取 1（2/3 值）或 1（4 值→[1]）。
        val slot = when (sh.size) {
            1 -> 0
            2, 3 -> 1
            else -> if (left) 3 else 1
        }
        return sh.getOrNull(slot)?.lowercase() == "auto"
    }

    /** [parseEdges] 的产物：像素分量 + 可选百分比分量（见 [ComputedStyle.marginPct]。 */
    private class ParsedEdges(val px: Edges, val pct: Edges?)

    private fun parseEdges(
        w: Map<String, String>,
        shorthand: String,
        topProp: String, rightProp: String, bottomProp: String, leftProp: String,
        fontSize: Float, parentFontPx: Float,
    ): ParsedEdges {
        val split = w[shorthand]
            ?.let { value ->
                val slots = splitWsLimit4(value).map { normalizeEdgePair(it, fontSize, parentFontPx) }
                when (slots.size) {
                    1 -> listOf(slots[0], slots[0], slots[0], slots[0])
                    2 -> listOf(slots[0], slots[1], slots[0], slots[1])
                    3 -> listOf(slots[0], slots[1], slots[2], slots[1])
                    4 -> slots
                    else -> null
                }
            }
        val base = split ?: List(4) { 0f to 0f }
        fun slot(prop: String, from: Pair<Float, Float>): Pair<Float, Float> =
            w[prop]?.let { v -> normalizeEdgePair(v, fontSize, parentFontPx) } ?: from
        val t = slot(topProp, base[0])
        val r = slot(rightProp, base[1])
        val b = slot(bottomProp, base[2])
        val l = slot(leftProp, base[3])
        val px = Edges(t.first, r.first, b.first, l.first)
        val pct = if (t.second != 0f || r.second != 0f || b.second != 0f || l.second != 0f) {
            Edges(t.second, r.second, b.second, l.second)
        } else {
            null
        }
        return ParsedEdges(px, pct)
    }

    /**
     * 一条边值的两个分量：`(px, pct)`。
     *
     * `%` 的 px 分量是**旧的按字号近似**（`pct × 本元素字号`，与改动前逐值一致），只为兼容
     * 尚未接 [`ComputedStyle.withResolvedEdges`] 的路径保留；pct 分量（0..1）才是标准口径，
     * 由排版层按包含块宽度解。
     */
    private fun normalizeEdgePair(value: String, fontSize: Float, parentFontPx: Float): Pair<Float, Float> {
        val v = value.trim().lowercase()
        if (v == "auto" || v == "inherit" || v == "initial") return 0f to 0f
        if (v.endsWith("%")) {
            val pct = v.removeSuffix("%").trim().toFloatOrNull()?.div(100f) ?: 0f
            return (pct * fontSize) to pct
        }
        return (parseLength(v)?.devPx(fontSize, parentFontPx) ?: 0f) to 0f
    }

    private fun parseTextAlign(value: String): TextAlign = when (value.trim().lowercase()) {
        "center" -> TextAlign.CENTER
        "right" -> TextAlign.RIGHT
        "justify" -> TextAlign.JUSTIFY
        else -> TextAlign.LEFT
    }

    /** `list-style-type` keywords we resolve (image values are ignored by design). */
    private val LIST_STYLE_TYPES = setOf(
        "none", "disc", "circle", "square",
        "decimal", "decimal-leading-zero", "lower-alpha", "upper-alpha", "lower-roman", "upper-roman",
    )

    /** Splits the `list-style` shorthand: first known type keyword, "" when none. */
    private fun extractListStyleType(shorthand: String?): String {
        if (shorthand == null) return ""
        for (tok in splitWs(shorthand)) {
            val t = tok.trim().lowercase()
            if (t in LIST_STYLE_TYPES) return t
        }
        return ""
    }

    /** Splits the `list-style` shorthand: inside/outside, "" when neither. */
    private fun extractListStylePosition(shorthand: String?): String {
        if (shorthand == null) return ""
        for (tok in splitWs(shorthand)) {
            val t = tok.trim().lowercase()
            if (t == "inside" || t == "outside") return t
        }
        return ""
    }

    /** 非法值回 null（声明丢弃、走继承；如书里拼错的 `white-space: nowarp`）。 */
    private fun parseWhiteSpace(value: String): WhiteSpace? = when (value.trim().lowercase()) {
        "normal" -> WhiteSpace.NORMAL
        "pre" -> WhiteSpace.PRE
        "nowrap" -> WhiteSpace.NOWRAP
        "pre-wrap" -> WhiteSpace.PRE_WRAP
        "pre-line" -> WhiteSpace.PRE_LINE
        else -> null
    }

    /** `letter-spacing`/`word-spacing`: normal → 0; lengths resolve against own font-size. */
    private fun parseSpacing(value: String, fontSize: Float, parentFontPx: Float): Float {
        val t = value.trim().lowercase()
        if (t == "normal") return 0f
        val len = parseLength(t) ?: return 0f
        if (len is Length.Percent) return 0f // invalid for these props
        return len.devPx(fontSize, parentFontPx)
    }

    /**
     * E12：`position: relative` 的四向偏移（`top/right/bottom/left`）。
     *
     * `auto`/未声明/非法/`%` ⇒ 该方向 `null`（`%` 需包含块尺寸，见 [RelativeInset]）。
     * 与 [positionRelative] 分开存：`static`/`absolute` 上写了偏移也一律不生效（消费点判 `positionRelative`）。
     */
    private fun parseRelativeInset(w: Map<String, String>, fontSize: Float, parentFontPx: Float): RelativeInset {
        fun dir(name: String): Float? {
            val raw = w[name]?.trim()?.lowercase() ?: return null
            if (raw.isEmpty() || raw == "auto") return null
            val len = parseLength(raw) ?: return null
            if (len is Length.Percent) return null
            return len.devPx(fontSize, parentFontPx)
        }
        val inset = RelativeInset(dir("top"), dir("right"), dir("bottom"), dir("left"))
        return if (inset.isEmpty) RelativeInset() else inset
    }

    private fun parseTextTransform(value: String): TextTransform = when (value.trim().lowercase()) {
        "uppercase" -> TextTransform.UPPERCASE
        "lowercase" -> TextTransform.LOWERCASE
        "capitalize" -> TextTransform.CAPITALIZE
        else -> TextTransform.NONE
    }

    /** `vertical-align`: keywords only; lengths/percentages stay baseline until the shift is consumed. */
    private fun parseVerticalAlign(value: String): VerticalAlign = when (value.trim().lowercase()) {
        "sub" -> VerticalAlign.SUB
        "super" -> VerticalAlign.SUPER
        "middle" -> VerticalAlign.MIDDLE
        "top" -> VerticalAlign.TOP
        "bottom" -> VerticalAlign.BOTTOM
        "text-top" -> VerticalAlign.TEXT_TOP
        "text-bottom" -> VerticalAlign.TEXT_BOTTOM
        else -> VerticalAlign.BASELINE
    }

    /** P2 `font-variant`: small-caps 系（含 all/petite 近似）→ SMALL_CAPS，其余 NORMAL。 */
    private fun parseFontVariant(value: String): FontVariant {
        val t = value.trim().lowercase()
        return if (t.contains("small-caps") || t.contains("petite-caps")) FontVariant.SMALL_CAPS
        else FontVariant.NORMAL
    }

    /** P2 `font-stretch`: 关键字/百分比 → 宽度比（1＝normal；非法回 1）。 */
    private fun parseFontStretch(value: String): Float {
        val t = value.trim().lowercase()
        if (t.endsWith("%")) return (t.removeSuffix("%").toFloatOrNull()?.div(100f))?.coerceIn(0.5f, 2f) ?: 1f
        return when (t) {
            "ultra-condensed" -> 0.5f
            "extra-condensed" -> 0.625f
            "condensed" -> 0.75f
            "semi-condensed" -> 0.875f
            "normal" -> 1f
            "semi-expanded" -> 1.125f
            "expanded" -> 1.25f
            "extra-expanded" -> 1.5f
            "ultra-expanded" -> 2f
            else -> 1f
        }
    }

    private fun parseBoxSizing(value: String): BoxSizing =
        if (value.trim().lowercase() == "border-box") BoxSizing.BORDER_BOX else BoxSizing.CONTENT_BOX

    private fun parseOpacity(value: String): Float =
        value.trim().toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f

    /**
     * `overflow-x/y` combined into one enum: both same → that; one visible → the other;
     * mixed non-visible pairs degrade to hidden (the consumption point is clipping only).
     */
    private fun parseOverflow(w: Map<String, String>): OverflowValue {
        fun one(v: String?): OverflowValue = when (v?.trim()?.lowercase()) {
            "hidden", "clip" -> OverflowValue.HIDDEN
            "scroll" -> OverflowValue.SCROLL
            "auto" -> OverflowValue.AUTO
            else -> OverflowValue.VISIBLE
        }
        val x = one(w["overflow-x"])
        val y = one(w["overflow-y"])
        w["overflow"]?.let { return one(it) }
        return when {
            x == y -> x
            x == OverflowValue.VISIBLE -> y
            y == OverflowValue.VISIBLE -> x
            else -> OverflowValue.HIDDEN
        }
    }

    /** `border-spacing`: 1–2 lengths (h [v]); px/em/rem resolve against own font-size.
     *  `%` is invalid for this property → 0. Non-inherited; collapse forces 0 at use site. */
    private fun parseBorderSpacing(raw: String, fontSize: Float): Pair<Float, Float> {
        fun pxOf(tok: String): Float {
            val len = parseLength(tok.trim().lowercase()) ?: return 0f
            if (len is Length.Percent) return 0f
            return len.devPx(fontSize, fontSize).coerceAtLeast(0f)
        }
        val toks = splitWs(raw.trim()).filter { it.isNotBlank() }
        return when (toks.size) {
            0 -> 0f to 0f
            1 -> { val v = pxOf(toks[0]); v to v }
            else -> pxOf(toks[0]) to pxOf(toks[1])
        }
    }

    /**
     * Resolves the computed font-size: CSS absolute/relative keywords, then em/% → parent,
     * rem → root, px absolute; unknown values inherit parent.
     *
     * Absolute keywords use Chromium's table relative to `medium` (= [rootFontPx], the
     * reader's base font size): xx-small 9/16 … xx-large 2× … xxx-large 3×.
     * `larger` / `smaller` scale the parent by 1.2 (Chromium's factor).
     */
    private fun resolveFontSize(raw: String?, parentPx: Float): Float {
        val v = raw?.trim()?.lowercase()
        if (!v.isNullOrEmpty()) {
            when (v) {
                "xx-small" -> return rootFontPx * (9f / 16f)
                "x-small" -> return rootFontPx * (10f / 16f)
                "small" -> return rootFontPx * (13f / 16f)
                "medium" -> return rootFontPx
                "large" -> return rootFontPx * (18f / 16f)
                "x-large" -> return rootFontPx * (24f / 16f)
                "xx-large" -> return rootFontPx * 2f
                "xxx-large" -> return rootFontPx * 3f
                "larger" -> return parentPx * 1.2f
                "smaller" -> return parentPx / 1.2f
            }
        }
        val len = v?.let { parseLength(it) } ?: return parentPx
        return when (len) {
            is Length.Px -> len.value * pxScale
            is Length.Em -> parentPx * len.value
            is Length.Percent -> parentPx * len.value / 100f
            is Length.Rem -> rootFontPx * len.value
        }
    }

    /**
     * `text-decoration` 简写族（第三刀）：
     * `text-decoration-line` / `-color` / `-style` / `-thickness` + `text-decoration-skip-ink`。
     *
     * **单属性优先、缺失才回落简写**（与 `background` / `border` 各家族同一口径）。CSS 真正按声明
     * **先后顺序**决定（后写的简写会重置先写的长属性），本仓级联表不带顺序 ⇒ 这里取「长属性优先」。
     * 书里同时写简写与长属性且**顺序相反**的极少，且两值同义时无差异。
     *
     * `text-decoration: blink` 无视觉，解析即丢（不报错）。
     * `auto`（也是**初始值**）按字号/10 在解析期**就地定值**（Chromium 行为，字号此处已知）；
     * `from-font` 留 null 交绘制侧取字体度量。**两者不可混为一谈**：只写
     * `text-decoration: underline`（没写粗细）＝ `auto` ＝字号/10，此前这里落成 null 被当成
     * `from-font`，于是绘制侧取拉丁探针面的度量（≈1px、不随字号放大），线偏细、波浪线波长只有
     * 浏览器的一半（实测 18.5px 字号：波长 5px vs 浏览器 9px）。
     */
    private fun parseTextDecoration(w: Map<String, String>, fontSize: Float, parentFontSize: Float): TextDecoration {
        val short = w["text-decoration"]?.let { parseDecorationShorthand(it, fontSize, parentFontSize) }
        val lines = w["text-decoration-line"]?.let { parseDecorationLines(it) } ?: short?.lines ?: emptySet()
        val color = w["text-decoration-color"]?.let { parseCssColor(it) } ?: short?.colorHex
        val style = w["text-decoration-style"]?.let { parseDecorationStyle(it) } ?: short?.style ?: DecorationStyle.SOLID
        // 长属性优先、缺失才回落简写；**两侧都没写**才是初始值 auto。用 `containsKey` 判断声明存在，
        // 不能用 `?.let`（显式 `from-font` 也解析成 null，会被误判成「没写」）。
        val thickness = when {
            w.containsKey("text-decoration-thickness") ->
                parseDecorationThickness(w.getValue("text-decoration-thickness"), fontSize, parentFontSize)
            short != null -> short.thicknessPx
            else -> fontSize * DECORATION_AUTO_THICKNESS_EM
        }
        val skipInk = w["text-decoration-skip-ink"]?.let { parseSkipInk(it) } ?: true
        return TextDecoration(lines, color, style, thickness, skipInk)
    }

    /** `text-decoration` 简写：空白分词后逐词归类（关键字集互不相交，无序亦可）。 */
    private fun parseDecorationShorthand(value: String, fontSize: Float, parentFontSize: Float): TextDecoration {
        val v = value.trim().lowercase()
        if (v.isEmpty() || v == "none") return TextDecoration.NONE
        var lines = emptySet<DecorationLine>()
        var color: String? = null
        var style = DecorationStyle.SOLID
        // 简写没写粗细 ＝ `auto`（不是 from-font）：默认就填字号/10，null 只留给显式 `from-font`。
        var thickness: Float? = fontSize * DECORATION_AUTO_THICKNESS_EM
        for (tok in v.split(' ', '\t', '\n').filter { it.isNotBlank() }) {
            when {
                tok in DECORATION_LINE_TOKENS -> lines = lines + parseDecorationLines(tok)
                tok in DECORATION_STYLE_TOKENS -> style = DECORATION_STYLE_TOKENS.getValue(tok)
                tok == "from-font" -> thickness = null
                tok == "auto" -> thickness = fontSize * DECORATION_AUTO_THICKNESS_EM
                parseCssColor(tok) != null -> color = parseCssColor(tok)
                parseLength(tok) != null -> thickness = parseLength(tok)?.devPx(fontSize, parentFontSize)
            }
        }
        return TextDecoration(lines, color, style, thickness)
    }

    /** `text-decoration-line`：空格分隔的线型列表；含 `none` 即空集合。 */
    private fun parseDecorationLines(value: String): Set<DecorationLine> {
        val out = HashSet<DecorationLine>(3)
        for (tok in value.trim().lowercase().split(' ', '\t', '\n')) {
            when (tok) {
                "underline" -> out.add(DecorationLine.UNDERLINE)
                "line-through" -> out.add(DecorationLine.LINE_THROUGH)
                "overline" -> out.add(DecorationLine.OVERLINE)
            }
        }
        return out
    }

    private fun parseDecorationStyle(value: String): DecorationStyle? =
        DECORATION_STYLE_TOKENS[value.trim().lowercase()]

    /** `text-decoration-thickness`：`auto` → fontSize/10；`from-font` → null（绘制侧取字体度量）。 */
    private fun parseDecorationThickness(value: String, fontSize: Float, parentFontSize: Float): Float? {
        val v = value.trim().lowercase()
        if (v == "from-font") return null
        if (v == "auto") return fontSize * 0.1f
        return parseLength(v)?.devPx(fontSize, parentFontSize)
    }

    private fun parseSkipInk(value: String): Boolean? = when (value.trim().lowercase()) {
        "auto" -> true
        "none" -> false
        else -> null
    }
}