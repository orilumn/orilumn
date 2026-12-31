package orilumn.reader.engine.css

import orilumn.reader.engine.html.MarkupElement

/**
 * The cascade engine: merges declarations from the UA layer, author stylesheets (plus inline
 * styles, passed per element) and the **reader upper layers** (theme → UI → custom styles) to
 * pick the **winning** raw value for each property (pure JVM, unit-testable).
 *
 * Priority follows CSS2.1: importance first, then origin, then selector specificity, then source
 * order (later wins). `!important` reverses the origin order so UA `!important` beats everything.
 * Only the winning *raw* string per property is produced here; inheritance, unit resolution and enum
 * parsing are [StyleComputer]'s job.
 *
 * **Reader intent (决策 6):** the three upper layers sit *above* the book: theme → UI → custom
 * styles, each with a fixed tier that beats any author/inline declaration (important included), so
 * the reader is never blocked by the book. Custom styles are reader-authored rules (selector +
 * declarations); they are the most specific reader intent, so they sit above the global UI layer.
 * Standard CSS origins cannot express this ordering, so our engine assigns numeric tiers. A layer
 * absent/empty simply contributes no rules. In one pass the cascade yields a single winner per
 * property — the upper layers are composed and applied over the book result without any post-hoc
 * mutation.
 *
 * @param ua the user-agent style sheet (defaults, heading scale...).
 * @param authorSheets the parsed author stylesheets for a chapter (from a [CssBundle]).
 * @param theme the modern/traditional/user theme stylesheet (may be empty/null).
 * @param custom the reader's custom-style rulesheet (selector + declarations; may be empty/null).
 * @param ui the reader-app stylesheet (line-height, paragraph spacing...); may be empty/null.
 */
class Cascade(
    ua: StyleSheet?,
    authorSheets: List<StyleSheet>,
    theme: StyleSheet? = null,
    custom: StyleSheet? = null,
    ui: StyleSheet? = null,
) {
    /** One pre-parsed, selector-bearing rule group with a fixed origin and source order. */
    private data class Matcher(
        val matchers: List<Selector>,
        val declarations: List<Declaration>,
        val tierNormal: Int,
        val tierImportant: Int,
        val order: Int,
        /** Rightmost-compound tag names across this rule's selectors; matching nodes are prefiltered by tag. */
        val rightTags: Set<String>,
        /** True when at least one selector's rightmost compound has no tag (applies to any element). */
        val anyTag: Boolean,
    )

    /** Ordinal tiers: normal / important for each origin. Higher tier wins regardless of specificity.
     *  Book authorities: author normal 20, inline 30, author important 40, inline important 41,
     *  UA important 50. Reader layers are placed strictly above inline important (41) and below UA
     *  important (50), in the order theme < UI < custom styles. */
    private val themeTier = 42 to 46
    private val uiTier = 44 to 48
    private val customTier = 45 to 49

    private val matchers: List<Matcher>

    /**
     * Per-rightmost-tag candidate lists, in **the same relative order** as [matchers].
     *
     * Motivation (measured 2026-11 on the GIMP book, 367-block chapter): the flat scan below cost
     * ~0.5–1 ms **per element** because it walked every rule in the book's (large) stylesheet even
     * with the tag prefilter. The whole-chapter structures did that thousands of times per open —
     * seconds of the open time. Bucketing by rightmost tag keeps the exact same subsequence (so
     * `order`/specificity tie-breaks are untouched), it just skips rules that could never match.
     *
     * A tag absent from the index still has candidates: every rule with an untagged rightmost
     * compound ([anyTagMatchers]) — identical to what the flat scan would keep for it.
     */
    private val anyTagMatchers: List<Matcher> by lazy { matchers.filter { it.anyTag } }

    /** Built lazily on first cascade: `distinct rightTags × matchers`, a one-off per engine. */
    private val byRightTag: Map<String, List<Matcher>> by lazy {
        val tags = HashSet<String>()
        for (m in matchers) tags.addAll(m.rightTags)
        val out = HashMap<String, List<Matcher>>(tags.size * 2)
        for (t in tags) out[t] = matchers.filter { it.anyTag || t in it.rightTags }
        out
    }

    /**
     * 作者侧（tier < [READER_TIER_MIN]）属性 → 声明了该属性的规则。
     *
     * 给 [authorValue] 的「语义合并」按需取用：等宽意图、装饰性对齐、标题式段落的书边距。
     * 构造后惰性建一次；只收作者/UA 规则，读者三层不参与。
     */
    private val authorMatchersByProp: Map<String, List<Matcher>> by lazy {
        val map = HashMap<String, MutableList<Matcher>>()
        for (m in matchers) {
            if (m.tierNormal >= READER_TIER_MIN) continue
            val props = HashSet<String>()
            for (d in m.declarations) props.add(d.property)
            for (p in props) map.getOrPut(p) { ArrayList(2) }.add(m)
        }
        map
    }

    /** [winningTier] 用：属性 → 声明了它的全部规则（含读者上层）。 */
    private val matchersByProp: Map<String, List<Matcher>> by lazy {
        val map = HashMap<String, MutableList<Matcher>>()
        for (m in matchers) {
            val props = HashSet<String>()
            for (d in m.declarations) props.add(d.property)
            for (p in props) map.getOrPut(p) { ArrayList(2) }.add(m)
        }
        map
    }

    init {
        val list = ArrayList<Matcher>()
        var order = 0

        /** Adds every rule of [sheet] as [Matcher]s with [tierNormal]/[tierImportant]; skipped when null/empty. */
        fun addSheet(sheet: StyleSheet?, tierNormal: Int, tierImportant: Int) {
            if (sheet == null) return
            for (rule in sheet.rules) {
                val selectors = rule.selectors.mapNotNull { Selector.parse(it) }
                if (selectors.isEmpty() || rule.declarations.isEmpty()) continue
                val decls = expandLogical(rule.declarations)
                if (decls.isEmpty()) continue
                val rightTags = HashSet<String>()
                var anyTag = false
                for (sel in selectors) {
                    sel.rightmostTag?.let { rightTags.add(it) } ?: run { anyTag = true }
                }
                list.add(Matcher(selectors, decls, tierNormal, tierImportant, order++, rightTags, anyTag))
            }
        }

        addSheet(ua, 10, 50)
        for (sheet in authorSheets) addSheet(sheet, 20, 40)
        addSheet(theme, themeTier.first, themeTier.second)
        addSheet(ui, uiTier.first, uiTier.second)
        addSheet(custom, customTier.first, customTier.second)
        matchers = list
    }

    /**
     * Computes the winning declaration per property for [el] (whose [ancestors], nearest last, are
     * needed for descendant combinators), given its inline `style` [inlineDecls].
     *
     * HTML 表示型属性（presentation attrs）按 [PRESENTATION_ATTRS] 映射成对应 CSS 属性并以
     * low-tier（15，介于 UA=10 与 author=20 之间）进入级联 —— 正是浏览器把 HTML 表示属性抬高
     * 进级联层的方式（HTML4 §14 样式表）。内联样式（30）与任何作者样式表恒胜。
     *
     * P3-c [pseudo] 按生成伪元素分流：null = 元素自身（`::before/::after` 规则不再泄漏进来，
     * 旧行为里它们曾按忽略伪名匹配到元素上）；`"before"`/`"after"` = 对应伪元素
     * （只看同名伪规则；内联样式与表示属性不进伪元素，浏览器同式）。
     */
    fun winningDeclarations(el: MarkupElement, ancestors: List<MarkupElement>, inlineDecls: List<Declaration>, pseudo: String? = null): Map<String, String> {
        // R26 诊断：见 CascadeProbe。关闭时只多一次静态读。
        val probe = CascadeProbe.sink
        val t0 = if (probe != null) orilumn.reader.time.platformNowMs() else 0L
        val winners = HashMap<String, Winner>()
        val candidates = byRightTag[el.tag] ?: anyTagMatchers
        for (m in candidates) {
            var matched: Selector? = null
            for (sel in m.matchers) {
                if (sel.pseudoElement == pseudo && sel.matches(el, ancestors)) { matched = sel; break }
            }
            if (matched == null) continue
            for (d in m.declarations) {
                val tier = if (d.important) m.tierImportant else m.tierNormal
                consider(winners, d.property, d.value, Winner(d.value, d.important, tier, matched, m.order))
            }
        }
        // HTML presentation attrs → low-tier cascade origin (15); same order key, ties go to the
        // later mapping (no same-property multi-mapping exists, so behavior is deterministic).
        // P3-c: 表示属性与内联样式只进元素自身，伪元素只吃样式表规则（浏览器同式）。
        if (pseudo == null) {
            val htmlOrder = 0
            for (p in PRESENTATION_ATTRS) {
                htmlAttrOrigin(el, p)?.let { v ->
                    // Box shorthands (cellpadding → `padding`) expand like sheet rules so per-side
                    // winners stay tier-true; other properties pass through untouched.
                    expandBoxShorthand(p.property, v)?.forEach { (prop, vv) ->
                        consider(winners, prop, vv, Winner(vv, false, 15, null, htmlOrder))
                    } ?: consider(winners, p.property, v, Winner(v, false, 15, null, htmlOrder))
                }
            }
            // Inline styles act as a high-tier author origin (importance honored last).
            var inlineOrder = 10
            for (d in inlineDecls) {
                val tier = if (d.important) 41 else 30
                consider(winners, d.property, d.value, Winner(d.value, d.important, tier, null, inlineOrder))
                inlineOrder++
            }
        }
        val out = winners.mapValues { it.value.value }
        if (probe != null) CascadeProbe.hit(orilumn.reader.time.platformNowMs() - t0, 0L, 0L, 0L)
        return out
    }

    /** Maps an HTML presentation attribute on [el] to a CSS value per [PRESENTATION_ATTRS]; returns
     *  null when the tag or attribute isn't present or the value is unusable (skipped entirely). */
    private fun htmlAttrOrigin(el: MarkupElement, p: PresentationAttr): String? {
        if (p.tags.isNotEmpty() && el.tag !in p.tags) return null
        val raw = el.attrs[p.attr]?.trim() ?: return null
        return p.convert(raw)
    }

    companion object {
        /** 读者层起始 tier（theme 42 / UI 44 / 自定义样式 45；作者侧最高 inline important 41）。 */
        const val READER_TIER_MIN = 42

        /** Tags whose HTML width/height attrs participate in the cascade as a low-tier origin. */
        private val HTML_SIZE_TAGS = setOf("img", "table", "td", "th", "col", "iframe", "embed", "object")

        /** 一个 HTML 表示型属性 → CSS 属性映射。空 [tags] 表示不限元素（是否生效由解析层的
         *  属性保留清单决定）；[convert] 返回 null 时该属性不入级联。值语义遵循 HTML4 §14.2.2：
         *  数值属性（width/height/cellpadding/cellspacing/border）即 px；bgcolor 直透；align/valign
         *  取合法关键字。 */
        private data class PresentationAttr(
            val attr: String,
            val property: String,
            val tags: Set<String> = EMPTY_TAGS,
            val convert: (String) -> String?,
        )

        private val EMPTY_TAGS = emptySet<String>()

        private fun numericPxAttr(raw: String): String? {
            // HTML4 数值属性本为纯数字/百分比，但实务常带杂质（本书 `width="100px"` 的 px 后缀、
            // `width="100px;"` 的引号内分号），浏览器取前导数字照收；百分比另行处理，此处略过。
            val t = raw.trim()
            if (t.endsWith("%")) return null
            val n = t.takeWhile { it.isDigit() || it == '.' || it == '-' || it == '+' }.toFloatOrNull()
                ?: return null
            val s = if (n == n.toInt().toFloat()) n.toInt().toString() else n.toString()
            return "${s}px"
        }

        private fun sizePctAwareAttr(raw: String): String? {
            // `width`/`height` 表示属性支持百分比（浏览器照收，如本书 `width="50%"`）；
            // `border` 等数值属性仍走纯 px 口径（百分比无意义）。
            val t = raw.trim()
            if (t.endsWith("%")) {
                val n = t.dropLast(1).trim().takeWhile { it.isDigit() || it == '.' || it == '-' || it == '+' }.toFloatOrNull()
                    ?: return null
                val s = if (n == n.toInt().toFloat()) n.toInt().toString() else n.toString()
                return "${s}%"
            }
            return numericPxAttr(raw)
        }

        private val PRESENTATION_ATTRS = listOf(
            PresentationAttr("width", "width", HTML_SIZE_TAGS, ::sizePctAwareAttr),
            PresentationAttr("height", "height", HTML_SIZE_TAGS, ::sizePctAwareAttr),
            PresentationAttr("border", "border", HTML_SIZE_TAGS, ::numericPxAttr),
            PresentationAttr("cellpadding", "padding", setOf("table"), ::numericPxAttr),
            PresentationAttr("cellspacing", "border-spacing", setOf("table"), ::numericPxAttr),
            PresentationAttr("align", "text-align") { v ->
                when (v.lowercase()) {
                    "left" -> "left"; "center" -> "center"; "right" -> "right"; "justify" -> "justify"
                    else -> null
                }
            },
            PresentationAttr("bgcolor", "background-color") { v -> v.trim().takeIf { it.isNotEmpty() } },
            // HTML4 遗留 `<body text="…">`（EPUB2 老书常见）：直透为 `color`。
            PresentationAttr("text", "color", setOf("body", "html")) { v -> v.trim().takeIf { it.isNotEmpty() } },
            // P3-b: HTML `background` 下沉为低层级 `background-image`（同路径复用 img url 解码；
            // 已是 url() 形态的原样透传，避免双重包裹）。
            PresentationAttr("background", "background-image") { v ->
                val t = v.trim().takeIf { it.isNotEmpty() } ?: return@PresentationAttr null
                if (t.startsWith("url(", ignoreCase = true)) t else "url($t)"
            },
            PresentationAttr("valign", "vertical-align", setOf("tr", "td", "th")) { v ->
                when (v.lowercase()) {
                    "top" -> "top"; "middle" -> "middle"; "bottom" -> "bottom"; "baseline" -> "baseline"
                    else -> null
                }
            },
            PresentationAttr("nowrap", "white-space", setOf("td", "th")) { "nowrap" },
            // P4-a1: `br clear`（HTML4: left/right/all/none）→ CSS `clear`（all→both，
            // 与浮动同进 P4-a2 消费；P0 只保留属性）。
            PresentationAttr("clear", "clear", setOf("br")) { v ->
                when (v.lowercase()) {
                    "left" -> "left"; "right" -> "right"; "all", "both" -> "both"; "none" -> "none"
                    else -> null
                }
            },
            // P4-a1: `img align`（HTML4 遗留围排）→ CSS `float`（left/right；center/middle
            // 无浮动等价，回 none；与通用 align→text-align 映射共存，互不干扰）。
            PresentationAttr("align", "float", setOf("img")) { v ->
                when (v.lowercase()) {
                    "left" -> "left"; "right" -> "right"
                    else -> null
                }
            },
        )

        /** Direct (single-to-single) logical → physical property alias for LTR horizontal mode. */
        private data class PhysicalAlias(val physical: String)

        /** Logical shorthand that expands into a top/bottom (block) or left/right (inline) pair. */
        private data class PhysicalTwoWay(val topOrLeft: String, val bottomOrRight: String)

        /** `border` 系列简写可识别的线型词（与 [StyleComputer] 的 `BORDER_STYLE_WORDS` 同表）。 */
        private val BORDER_STYLE_WORDS = setOf("none", "hidden", "solid", "dashed", "dotted", "double")

        /** 物理四边顺序（与 [StyleComputer] 的槽位口径一致：top / right / bottom / left）。 */
        private val BORDER_SIDES = listOf("top", "right", "bottom", "left")

        /** `list-style` 简写能识别的 `list-style-type` 关键字（与 StyleComputer 同一张表）。 */
        private val LIST_STYLE_TYPE_KEYWORDS = setOf(
            "disc", "circle", "square",
            "decimal", "decimal-leading-zero", "lower-alpha", "upper-alpha", "lower-roman", "upper-roman",
        )

        /** CSS Logical → Physical property alias map (LTR horizontal). Covers margin/padding
         *  block/inline single-edge names and 1–2-token shorthands, border (shorthand + width/color/
         *  style single-edge), and border-radius corner names. Used by [expandLogical] which runs
         *  on both author-sheet declarations and inline `style` strings. */
        private val LOGICAL_MAP: Map<String, Any> = mapOf(
            "margin-block-start" to PhysicalAlias("margin-top"),
            "margin-block-end"   to PhysicalAlias("margin-bottom"),
            "margin-inline-start" to PhysicalAlias("margin-left"),
            "margin-inline-end"  to PhysicalAlias("margin-right"),
            "margin-block"  to PhysicalTwoWay("margin-top", "margin-bottom"),
            "margin-inline" to PhysicalTwoWay("margin-left", "margin-right"),

            "padding-block-start" to PhysicalAlias("padding-top"),
            "padding-block-end"   to PhysicalAlias("padding-bottom"),
            "padding-inline-start" to PhysicalAlias("padding-left"),
            "padding-inline-end"  to PhysicalAlias("padding-right"),
            "padding-block"  to PhysicalTwoWay("padding-top", "padding-bottom"),
            "padding-inline" to PhysicalTwoWay("padding-left", "padding-right"),

            "border-block-start" to PhysicalAlias("border-top"),
            "border-block-end"   to PhysicalAlias("border-bottom"),
            "border-inline-start" to PhysicalAlias("border-left"),
            "border-inline-end"  to PhysicalAlias("border-right"),

            "border-block-start-width"  to PhysicalAlias("border-top-width"),
            "border-block-end-width"    to PhysicalAlias("border-bottom-width"),
            "border-inline-start-width" to PhysicalAlias("border-left-width"),
            "border-inline-end-width"   to PhysicalAlias("border-right-width"),

            "border-block-start-color"  to PhysicalAlias("border-top-color"),
            "border-block-end-color"    to PhysicalAlias("border-bottom-color"),
            "border-inline-start-color" to PhysicalAlias("border-left-color"),
            "border-inline-end-color"   to PhysicalAlias("border-right-color"),

            "border-block-start-style"  to PhysicalAlias("border-top-style"),
            "border-block-end-style"    to PhysicalAlias("border-bottom-style"),
            "border-inline-start-style" to PhysicalAlias("border-left-style"),
            "border-inline-end-style"   to PhysicalAlias("border-right-style"),

            "border-start-start-radius" to PhysicalAlias("border-top-left-radius"),
            "border-start-end-radius"   to PhysicalAlias("border-top-right-radius"),
            "border-end-start-radius"   to PhysicalAlias("border-bottom-left-radius"),
            "border-end-end-radius"     to PhysicalAlias("border-bottom-right-radius"),
        )
    }

    private data class Winner(
        val value: String,
        val important: Boolean,
        val tier: Int,
        val selector: Selector?,
        val order: Int,
    ) {
        /** True when this candidate beats the current winner (higher tier → higher specificity → later order;
         *  exact ties go to the later declaration, i.e. CSS source order, including shorthand-vs-longhand
         *  inside one rule after [expandLogical] expansion). */
        fun beats(cur: Winner?): Boolean {
            if (cur == null) return true
            if (tier != cur.tier) return tier > cur.tier
            val spec = selector?.specificity
            val curSpec = cur.selector?.specificity
            if (spec != null && curSpec != null && spec != curSpec) return spec > curSpec
            return order >= cur.order
        }
    }

    private inline fun consider(out: MutableMap<String, Winner>, prop: String, value: String, w: Winner) {
        val cur = out[prop]
        if (w.beats(cur)) out[prop] = w
    }

    /**
     * 作者层（样式表 + 表示型属性 + 内联，tiers 在 [READER_TIER_MIN] 以下）对 [property] 的最终
     * 原始值。读者三层（主题 / UI / 自定义样式）不参与 —— 读者显式设置始终优先。
     *
     * 给「语义合并」用（等宽意图、装饰性对齐）：主题层接管某个属性的默认值后，书如果对同一元素
     * 表达了**另一根轴**的明确意图，仍应保留。只走含该属性声明的作者规则（构造时预过滤）。
     */
    private fun authorValue(
        property: String,
        el: MarkupElement,
        ancestors: List<MarkupElement>,
        inlineDecls: List<Declaration>,
    ): String? {
        var best: Winner? = null
        for (m in authorMatchersByProp[property].orEmpty()) {
            if (!m.anyTag && el.tag !in m.rightTags) continue
            var matched: Selector? = null
            for (sel in m.matchers) {
                if (sel.matches(el, ancestors)) { matched = sel; break }
            }
            if (matched == null) continue
            for (d in m.declarations) {
                if (d.property != property) continue
                val tier = if (d.important) m.tierImportant else m.tierNormal
                val cand = Winner(d.value, d.important, tier, matched, m.order)
                if (cand.beats(best)) best = cand
            }
        }
        // HTML 表示型属性（`align="center"` 等，tier 15）同样是书作者的意图。
        for (p in PRESENTATION_ATTRS) {
            if (p.property != property) continue
            val v = htmlAttrOrigin(el, p) ?: continue
            val cand = Winner(v, false, 15, null, 0)
            if (cand.beats(best)) best = cand
        }
        var inlineOrder = 10
        for (d in inlineDecls) {
            if (d.property == property) {
                val tier = if (d.important) 41 else 30
                val cand = Winner(d.value, d.important, tier, null, inlineOrder)
                if (cand.beats(best)) best = cand
            }
            inlineOrder++
        }
        return best?.value
    }

    /**
     * 作者层胜出的 `font-family` 原始值（「等宽意图合并」用）。
     *
     * 主题层写 `serif`/`sans-serif` 时，只有书把同一元素声明成 `monospace`（这段是代码）才需要
     * 把它并回栈首；书的**具名字族不再前置**——主题（读者的全局字体）接管字族，否则「现代模式
     * 除等宽外全无衬线」做不到。
     */
    fun authorFontFamily(el: MarkupElement, ancestors: List<MarkupElement>, inlineDecls: List<Declaration>): String? =
        authorValue("font-family", el, ancestors, inlineDecls)

    /**
     * 作者层胜出的 `text-align` 原始值（含 `align` 表示属性；「装饰性对齐保留」用）。
     *
     * 主题层的两端对齐只接管正文流（left / justify）；书显式写 center / right（书名页、作者署名、
     * 落款、图注）是在表达版面位置，不是正文排版偏好。同一判据也用来识别「标题式段落」，
     * 让它们保留书的上下边距与首行缩进，见 [StyleComputer.computeOne]。
     */
    fun authorTextAlign(el: MarkupElement, ancestors: List<MarkupElement>, inlineDecls: List<Declaration>): String? =
        authorValue("text-align", el, ancestors, inlineDecls)

    /**
     * 作者层胜出的 [property] 原始值（样式表 + 表示型属性 + 内联；读者层不参与）。
     *
     * 供 [StyleComputer] 的「标题式段落听书」合并按需取边距 / 缩进等书值。
     */
    fun authorDeclaration(
        el: MarkupElement,
        ancestors: List<MarkupElement>,
        inlineDecls: List<Declaration>,
        property: String,
    ): String? = authorValue(property, el, ancestors, inlineDecls)

    /**
     * [property] 在完整级联里的胜者 tier；没有任何声明时返回 null。
     *
     * [StyleComputer] 用它区分「这条值来自主题基线」还是「读者在 UI / 自定义样式里显式覆盖」：
     * 只有主题基线才允许被书的语义意图替换。只扫描声明了该属性的规则，元素级开销可忽略。
     */
    fun winningTier(
        el: MarkupElement,
        ancestors: List<MarkupElement>,
        inlineDecls: List<Declaration>,
        property: String,
    ): Int? {
        var best: Winner? = null
        for (m in matchersByProp[property].orEmpty()) {
            if (!m.anyTag && el.tag !in m.rightTags) continue
            var matched: Selector? = null
            for (sel in m.matchers) {
                if (sel.matches(el, ancestors)) { matched = sel; break }
            }
            if (matched == null) continue
            for (d in m.declarations) {
                if (d.property != property) continue
                val tier = if (d.important) m.tierImportant else m.tierNormal
                val cand = Winner(d.value, d.important, tier, matched, m.order)
                if (cand.beats(best)) best = cand
            }
        }
        for (p in PRESENTATION_ATTRS) {
            if (p.property != property) continue
            val v = htmlAttrOrigin(el, p) ?: continue
            val cand = Winner(v, false, 15, null, 0)
            if (cand.beats(best)) best = cand
        }
        var inlineOrder = 10
        for (d in inlineDecls) {
            if (d.property == property) {
                val tier = if (d.important) 41 else 30
                val cand = Winner(d.value, d.important, tier, null, inlineOrder)
                if (cand.beats(best)) best = cand
            }
            inlineOrder++
        }
        return best?.tier
    }

    /** 该 tier 是否属于排版主题层（theme 42/46；UI 44/48 与自定义样式 45/49 不算）。 */
    fun isThemeTier(tier: Int): Boolean = tier == themeTier.first || tier == themeTier.second

    /** 该 tier 是否属于书本来源（作者样式 20/40、内联 30/41，及同属书本的表示属性 15）。
     *  UA 10/50 与读者层 42+ 不算。 */
    fun isBookTier(tier: Int): Boolean = tier in 15..41

    /** Parses a bare inline `style` string into [Declaration]s (property/value + !important) and
     *  immediately expands any CSS logical-property aliases to physical names (LTR horizontal). */
    fun parseInline(style: String?): List<Declaration> {
        val raw = style ?: return emptyList()
        val out = ArrayList<Declaration>()
        for (part in raw.split(';')) {
            val pair = part.trim().split(':', limit = 2)
            if (pair.size < 2) continue
            val prop = pair[0].trim().lowercase()
            var value = pair[1].trim()
            var important = false
            val bang = value.lastIndexOf('!')
            if (bang >= 0) {
                val after = value.substring(bang + 1).trim()
                if (after.equals("important", ignoreCase = true)) {
                    important = true
                    value = value.substring(0, bang).trim()
                }
            }
            if (prop.isNotEmpty() && value.isNotEmpty()) out.add(Declaration(prop, value, important))
        }
        return expandLogical(out)
    }

    /** True if any sheet/layer rule declares the `display` property. Gates whether block (line)break
     *  classification consults CSS `display` on the lazy hot path, keeping that path zero-cost for
     *  books that never declare it. */
    fun hasDisplayDeclaration(): Boolean = matchers.any { m -> m.declarations.any { it.property == "display" } }

    /** True if any sheet/layer rule targets the `::first-letter` pseudo-element. Gates the whole
     *  first-letter path (首字放大/首字着色)：无规则的书零开销，连伪元素查找都不建。 */
    fun hasFirstLetterRules(): Boolean = matchers.any { m -> m.matchers.any { it.pseudoElement == "first-letter" } }

    /**
     * True if any sheet/layer rule declares a `height` / `min-height` that can produce a **px** value
     * （`logical` 的 `block-size` 已在解析期展开成 `height`）。`auto` / 百分比 / 关键字一律不算 ——
     * `StyleComputer` 对它们给 `heightPx` / `minHeightPx = null`（`parseBoxSize`），消费方无从下手。
     *
     * 用途：E23-b/E23-e 容器竖向下限的轻路径差额表要沿祖先链取 `heightPx` / `minHeightPx`，
     * 那是一次全元素级联；绝大多数书里这类声明只出现在 `img` 这类替换叶上（或压根没有），
     * 据此整章跳过扫描。判定取**超集**（宁可多扫，不可漏判），`calc()` 之类解析不了的写法也算“有声明”。
     */
    fun hasBoxHeightDeclaration(): Boolean = matchers.any { m ->
        m.declarations.any { d ->
            (d.property == "height" || d.property == "min-height") && run {
                val t = d.value.trim().lowercase()
                t != "auto" && t != "none" && t != "inherit" && t != "initial" && t != "unset" && !t.endsWith("%")
            }
        }
    }

    /** ------------------------------------------------------------------------------------------
     *  CSS Logical Properties → Physical Properties expansion (LTR horizontal writing mode).
     *
     *  EPUB3 author stylesheets and sites generated by mdBook/Tailwind/Pico routinely emit logical
     *  aliases (`border-block-start`, `margin-inline`, ...). Downstream (StyleComputer, box layout,
     *  draw) only understand the historical physical names (`border-top`, `margin-left`, ...), so
     *  we translate them here at the very top of the cascade — once, in one place, before any
     *  specificity or origin-tier logic runs.
     *
     *  The mapping is correct for LTR, horizontal writing (the only mode this reader supports).
     *  Supporting RTL / vertical would require re-running expansion per element, which is future
     *  work; today we simply don't translate direction-neutral names so no harm is done.
     *
     *  Single-token logical shorthands (e.g. `margin-block`, `padding-inline`) that take 1–2 value
     *  tokens are exploded into two physical declarations so their values can be consumed
     *  individually by the existing edge parser.
     *  ------------------------------------------------------------------------------------------ */

    /** Expands every logical declaration in [in] into physical declarations (LTR). Properties
     *  already physical (or unknown) are kept verbatim; shorthands that map to two edges are
     *  split into two declarations with the same [Declaration.important] flag.
     *
     *  `margin`/`padding` 4-value shorthands expand into their four physical longhands here as
     *  well (same flag, in place) — CSS 2.1 §8.3: a shorthand IS its longhands at the same
     *  origin/priority. Without this, `margin` and `margin-top` enter the cascade as two
     *  independent properties and the downstream merge (`parseEdges`: per-side beats shorthand
     *  base, tier-blind) lets a LOWER-tier per-side declaration defeat a HIGHER-tier shorthand
     *  (e.g. theme `p,li{margin:1em 0}` losing to author `p{margin-top:0}` — Rust 现代模式段间距
     *  不足 1em 即此). After expansion every edge carries its own tier/specificity/order and the
     *  per-side-over-base merge is harmless (no shorthand key survives).
     *
     *  同规则内声明顺序同样精确：平局（同 tier/特异度/规则序）以后胜者为准（`Winner.beats`
     *  `>=`），故 `padding:0.5rem;padding-bottom:0.2rem` 的 bottom 取 0.2rem（见
     *  PaddingOverrideTest）。表示属性同 order=0 但无同属性多重映射，行为不变。
     */
    private fun expandLogical(src: List<Declaration>): List<Declaration> {
        if (src.isEmpty()) return src
        var touched = false
        val out = ArrayList<Declaration>(src.size + 2)
        fun add(d: Declaration) {
            // padding 的非法值必须整条丢弃：`padding: 0 auto` 是书里常见的笔误（`ol` 规则），
            // 浏览器丢掉整条声明后 UA 的 `padding-left: 2em` 继续生效；若把 `auto` 当 0 展开，
            // 作者层会压掉 UA，列表就整体左移、首字被裁。
            if (isPaddingLonghand(d.property) && !isValidPaddingValue(d.value)) {
                touched = true
                return
            }
            out += d
        }
        for (d in src) {
            if (d.property == "list-style") {
                val expanded = expandListStyle(d.value)
                if (expanded != null) {
                    for ((prop, vv) in expanded) out += Declaration(prop, vv, d.important)
                }
                // 非法/纯 image 值：整条丢弃（与浏览器一致；本引擎不消费 list-style-image）。
                touched = true
                continue
            }
            if (d.property == "margin" || d.property == "padding") {
                val expanded = expandBoxShorthand(d.property, d.value) ?: emptyList()
                if (expanded.isNotEmpty()) {
                    for ((prop, vv) in expanded) add(Declaration(prop, vv, d.important))
                    touched = true
                } else {
                    // Invalid shorthand (>4 tokens / blank / illegal padding value): dropped.
                    // Downstream would have zeroed it anyway (missing keys read as 0), so the
                    // outcome is identical.
                    touched = true
                }
                continue
            }
            val borderExpanded = expandBorderShorthand(d.property, d.value, d.important)
            if (borderExpanded != null) {
                for (nd in borderExpanded) out += nd
                touched = true
                continue
            }
            when (val action = LOGICAL_MAP[d.property]) {
                is PhysicalAlias -> {
                    val mapped = expandBorderShorthand(action.physical, d.value, d.important)
                    if (mapped != null) {
                        for (nd in mapped) out += nd
                    } else {
                        add(Declaration(action.physical, d.value, d.important))
                    }
                    touched = true
                }
                is PhysicalTwoWay -> {
                    val split = splitTwoValue(d.value)
                    add(Declaration(action.topOrLeft, split.first, d.important))
                    add(Declaration(action.bottomOrRight, split.second, d.important))
                    touched = true
                }
                null -> add(d)
            }
        }
        return if (touched) out else src
    }

    /** Physical `padding-*` longhands (logical aliases are already mapped to these). */
    private fun isPaddingLonghand(property: String): Boolean =
        property == "padding-top" || property == "padding-right" ||
            property == "padding-bottom" || property == "padding-left"

    /**
     * CSS 2.1 §8.4: `padding` only accepts non-negative `<length-percentage>`; `auto` is invalid.
     * CSS-wide keywords are valid (their downstream resolution is unchanged). Values this engine
     * cannot parse (`calc(...)` etc.) keep the historical lenient path — only explicit `auto` and
     * negative lengths are rejected here.
     */
    private fun isValidPaddingValue(value: String): Boolean {
        val t = value.trim().lowercase()
        if (t.isEmpty() || t == "auto") return false
        if (t == "inherit" || t == "initial" || t == "unset") return true
        val len = parseLength(t) ?: return true
        val v = when (len) {
            is Length.Px -> len.value
            is Length.Em -> len.value
            is Length.Rem -> len.value
            is Length.Percent -> len.value
        }
        return v >= 0f
    }

    /**
     * `list-style` 简写 → `list-style-type` / `list-style-position` 长属性（同 origin、同特异度）。
     *
     * 简写在 CSS 里**就是它的长属性**：`.toc3{list-style:circle outside}` 与
     * `ol{list-style-type:decimal}` 争的是同一个 `list-style-type`，前者特异度更高必须赢。
     * 若不拆开，两条声明作为不同属性并存，下游「先读长属性、再读简写」会让低特异度的
     * 长属性压掉高特异度的简写（本书的列表因此画成数字而不是圆圈）。
     *
     * 返回 null = 值非法（未知关键字、空值、CSS-wide 关键字），整条声明丢弃。
     */
    private fun expandListStyle(value: String): List<Pair<String, String>>? {
        val toks = value.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (toks.isEmpty()) return null
        var type: String? = null
        var position: String? = null
        for (t in toks) {
            when {
                t == "inside" || t == "outside" -> position = t
                t == "none" -> type = "none"
                t in LIST_STYLE_TYPE_KEYWORDS -> type = t
                // 图片类 token 合法但本引擎不消费（list-style-image 无绘制），忽略即可。
                t.startsWith("url(") || t.startsWith("image(") || t.startsWith("image-set(") -> Unit
                // CSS-wide 关键字不展开（本引擎对这两个属性本来就不支持 inherit/initial），
                // 未知关键字 = 整条非法 —— 两者都按丢弃处理。
                else -> return null
            }
        }
        if (type == null && position == null) return null
        val out = ArrayList<Pair<String, String>>(2)
        type?.let { out += "list-style-type" to it }
        position?.let { out += "list-style-position" to it }
        return out
    }

    /** Splits a single logical shorthand value (1 or 2 whitespace-separated tokens) into an
     *  (edgeA, edgeB) pair. 1 token → (v, v); 2 tokens → (v1, v2); 0 tokens → ("0", "0") safety. */
    private fun splitTwoValue(raw: String): Pair<String, String> {
        val toks = raw.trim().split(Regex("\\s+"))
        return when (toks.size) {
            0 -> "0" to "0"
            1 -> toks[0] to toks[0]
            else -> toks[0] to toks[1]  // CSS allows more tokens than we need; take first two
        }
    }

    /** 空白切分但保留括号内的空格（`rgb(0, 0, 0)` 不被拆碎），供 border 简写取词。 */
    private fun splitCssTokens(value: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var depth = 0
        for (c in value) {
            when {
                c == '(' -> { depth++; cur.append(c) }
                c == ')' -> { if (depth > 0) depth--; cur.append(c) }
                c.isWhitespace() && depth == 0 -> if (cur.isNotEmpty()) { out.add(cur.toString()); cur.clear() }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    /**
     * 1–4 token 槽位展开成四边（1→四边同值，2→上下/左右，3→上/左右/下，4→各边）。
     * 超过 4 个 token 时沿用下游旧口径取前四个；空返回 null。
     */
    private fun boxSlots(tokens: List<String>): List<String>? {
        if (tokens.isEmpty()) return null
        val t = if (tokens.size > 4) tokens.subList(0, 4) else tokens
        return when (t.size) {
            1 -> listOf(t[0], t[0], t[0], t[0])
            2 -> listOf(t[0], t[1], t[0], t[1])
            3 -> listOf(t[0], t[1], t[2], t[1])
            else -> listOf(t[0], t[1], t[2], t[3])
        }
    }

    /**
     * `border-color` / `border-style` / `border-width` 四槽简写、`border` 简写与 `border-{side}`
     * 简写 → 逐边长属性（同 origin / 同特异度 / 同声明序）。
     *
     * 和 `margin`/`padding` 同一原因：简写不拆开就会与长属性各自留在 `w` 里，而
     * `StyleComputer.parseBorderColors/Styles/Edges` 是「逐边长属性优先于简写」的 tier-blind
     * 合并——UA 的 `hr { border-bottom-color: #eeeeee }` 于是压过书的 `hr { border-color: blue yellow }`
     * （真书《汉武帝评传》扉页 `<hr class="titlepage">` 的虚线被画成浅灰）。
     *
     * 返回 null = 不是 border 简写（调用方原样保留声明）；空列表 = 非法简写（丢弃）。
     * `border`/`border-{side}` 只展开值里写了的宽/线型/色；颜色缺省补 `currentcolor` 以按 CSS
     * 复位低层逐边颜色，宽/线型缺省不补（保持本引擎既有行为：未写线型仍按实线兜底画）。
     */
    private fun expandBorderShorthand(prop: String, value: String, important: Boolean): List<Declaration>? {
        when (prop) {
            "border-color", "border-style", "border-width" -> {
                var toks = splitCssTokens(value)
                if (toks.isEmpty()) return null
                if (prop == "border-style") {
                    toks = toks.filter { it.lowercase() in BORDER_STYLE_WORDS }
                    if (toks.isEmpty()) return emptyList()
                }
                val slots = boxSlots(toks) ?: return emptyList()
                val suffix = when (prop) {
                    "border-color" -> "color"
                    "border-style" -> "style"
                    else -> "width"
                }
                return BORDER_SIDES.mapIndexed { i, side ->
                    Declaration("border-$side-$suffix", slots[i], important)
                }
            }
        }
        val side: String? = when (prop) {
            "border" -> null
            "border-top", "border-right", "border-bottom", "border-left" -> prop.removePrefix("border-")
            else -> return null
        }
        val toks = splitCssTokens(value)
        if (toks.isEmpty()) return null
        var width: String? = null
        var style: String? = null
        var color: String? = null
        for (tok in toks) {
            val lc = tok.lowercase()
            when {
                lc == "inherit" || lc == "initial" || lc == "unset" || lc == "revert" -> return null
                lc in BORDER_STYLE_WORDS -> if (style == null) style = tok
                parseCssColor(tok) != null -> if (color == null) color = tok
                lc == "thin" || lc == "medium" || lc == "thick" || parseLength(lc) != null ->
                    if (width == null) width = tok
                // 未知 token 宽容忽略（与下游简写解析一致）。
            }
        }
        if (width == null && style == null && color == null) return null
        val sides = if (side == null) BORDER_SIDES else listOf(side)
        val out = ArrayList<Declaration>(sides.size * 3)
        for (s in sides) {
            width?.let { out += Declaration("border-$s-width", it, important) }
            style?.let { out += Declaration("border-$s-style", it, important) }
            out += Declaration("border-$s-color", color ?: "currentcolor", important)
        }
        return out
    }

    /**
     * CSS 2.1 §8.3 box shorthand (`margin`/`padding`, 1–4 tokens) → four physical longhands.
     * Null unless [prop] is a box shorthand (caller keeps the original declaration); empty list
     * when the value is malformed (>4 tokens per CSS, blank) — the declaration is dropped, which
     * reads as zero downstream, identical to the old merge path.
     */
    private fun expandBoxShorthand(prop: String, value: String): List<Pair<String, String>>? {
        val (t, r, b, l) = when (prop) {
            "margin" -> listOf("margin-top", "margin-right", "margin-bottom", "margin-left")
            "padding" -> listOf("padding-top", "padding-right", "padding-bottom", "padding-left")
            else -> return null
        }
        val toks = value.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (toks.isEmpty() || toks.size > 4) return emptyList()
        // padding 不允许 auto / 负数：一个 token 非法 ⇒ 整条简写作废（其余槽位也不能留下）。
        if (prop == "padding" && toks.any { !isValidPaddingValue(it) }) return emptyList()
        val (top, right, bottom, left) = when (toks.size) {
            1 -> listOf(toks[0], toks[0], toks[0], toks[0])
            2 -> listOf(toks[0], toks[1], toks[0], toks[1])
            3 -> listOf(toks[0], toks[1], toks[2], toks[1])
            else -> listOf(toks[0], toks[1], toks[2], toks[3])
        }
        return listOf(t to top, r to right, b to bottom, l to left)
    }
}