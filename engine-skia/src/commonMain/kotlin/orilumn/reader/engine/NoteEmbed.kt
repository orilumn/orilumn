package orilumn.reader.engine

import orilumn.reader.collections.identityMap
import orilumn.reader.engine.css.BorderColorEdges
import orilumn.reader.engine.css.BorderStyle
import orilumn.reader.engine.css.BorderStyleEdges
import orilumn.reader.engine.css.BreakRule
import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.CornerRadius
import orilumn.reader.engine.css.Edges
import orilumn.reader.engine.css.EmphasisStyle
import orilumn.reader.engine.css.FontVariant
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.css.TextDecoration
import orilumn.reader.engine.css.TextTransform
import orilumn.reader.engine.css.VerticalAlign
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.laying.InlineInject
import orilumn.reader.engine.text.TypographicProfile

/**
 * 批注嵌入（`noteEmbed`）的**派生样式输入**：由用户层按既有批注口径算好后推进引擎。
 *
 * 为什么颜色/字号都由宿主给而不是引擎现推：
 *  - 文字色/底色/描边色是「标注色 × 纸色」的混色（`noteInkArgb` 的 backdrop 口径），纸色是主题
 *    设置，只有用户层知道；
 *  - 字号/内缩/圆角是旁注气泡那套既有比例（`NOTE_BUBBLE_FONT_RATIO` 等），同样在 `shared-ui`。
 * 引擎不重复一套派生，只负责把它落成 [ComputedStyle] 交给字符流与行内盒（方案 §8.1）。
 *
 * 这些字段**都进版式**：嵌入态改批注字体/字号必然改断行（`withoutNonLayout` 已把它们当版式
 * 字段，见方案 §6.2）；开关底色/描边只改颜色时几何不变，但跨「有无底色与描边」边界时横向
 * 内缩随之有无（方案 §8.3，2026-12-26 修订）⇒ 断行变 ⇒ 版式指纹变 ⇒ 重排。
 */
data class NoteEmbedStyle(
    /** 批注字号（px，宿主算好：正文主字号 × 比例 × 读者倍率）。 */
    val fontPx: Float,
    /** 字族栈；空 = 沿用正文（锚点叶）的字族。 */
    val families: List<String> = emptyList(),
    /** 字重；0 = 沿用锚点叶的字重。 */
    val weight: Int = 0,
    /** 文字色 `#rrggbb`；null = 沿用锚点叶的墨色。 */
    val colorHex: String? = null,
    /** 底色 `#rrggbb`；null = 不铺底色。 */
    val backgroundHex: String? = null,
    /** 描边色 `#rrggbb`；null = 不描边。 */
    val borderHex: String? = null,
    /** 描边宽度（px；只在 [borderHex] 非空时生效）。 */
    val borderWidthPx: Float = 0f,
    /** 圆角（px）。 */
    val radiusPx: Float = 0f,
    /** 每侧横向内缩（px）：有底色或描边时为正值，两者都无时为 0（方案 §8.3，2026-12-26 修订）。 */
    val padPx: Float = 0f,
) {
    /** 版式指纹分量：只混**会改变断行**的字段（颜色类不进页面表，见方案 §5.1）。 */
    internal fun layoutKey(): Long {
        var h = 1469598103934665603L
        fun mix(x: Long) { h = (h xor x) * 1099511628211L }
        mix(fontPx.toRawBits().toLong())
        mix(weight.toLong())
        mix(padPx.toRawBits().toLong())
        for (f in families) mix(f.hashCode().toLong())
        return h
    }

    companion object {
        /** 最小可用样式（测试/兜底：按正文派生的 0.72 倍、无底色无描边）。 */
        fun plain(fontPx: Float): NoteEmbedStyle = NoteEmbedStyle(fontPx = fontPx)
    }
}

/**
 * 一条待嵌入的**批注文字**（方案 §5.2 的 `noteInlines` 一项）。
 *
 * 坐标是**原书空间**的锚点：嵌入点落在 `charEnd`（被标注原文的末端）之后；整段原书区间被修订
 * 删空时退回 `charStart` 的渲染位置（方案 §2.3）。`charEnd` 处正好有一条修订的纯插入（读者补的
 * 换行 / 新字）时**停在插入之前**——那些字排在原文之后，批注跟着原文走；锚点正好等于下一叶
 * 叶首时落在前一叶叶尾，不跑到下一段开头。`key` 用于同一条批注跨行片段合并（行内盒
 * `slice` 语义）与稳定排序，通常就是标注 id。
 */
data class NoteSpec(
    val key: Long,
    val text: String,
    val charStart: Int,
    val charEnd: Int,
    val style: NoteEmbedStyle,
)

/**
 * 推送一章批注表的后果（[BookDocumentController.setChapterNotes] 的返回值）。
 *
 * 之所以要分三级：文字 / 锚点 / 字号 / **横向内缩**变了（[noteEmbedFingerprint] 变）才动分页表
 * （[RELAYOUT]）；字色、以及同侧的底色 / 描边开关只换像素（[REPAINT]：页界不变，只需重新塑形
 * 本章内存版式）；内容没变则什么也不做（[NONE]）。底色 / 描边跨有无边界时内缩变（方案 §8.3），
 * 走 [RELAYOUT]。
 */
enum class NotePush {
    NONE,
    REPAINT,
    RELAYOUT,
}

/** 一条批注在**叶内**的落点（已按结构缓存解析；`localOffset` 是叶渲染空间内的插入点）。 */
class ResolvedNote(
    val leaf: MarkupElement,
    val localOffset: Int,
    val text: String,
    val style: NoteEmbedStyle,
    val key: Long,
)

/**
 * 一章的注入表解析结果：叶 → 叶内合成段（并入既有 `GenOf` 通道，见方案 §3.1），
 * 外加**每叶注入字符数**（渲染起点表 → 展示起点表的唯一依据）。
 */
class NoteInjections(
    val byLeaf: Map<MarkupElement, List<InlineInject>>,
    /** 与 `leaves` 同长：该叶注入的字符数（0 = 无）。 */
    val injectedPerLeaf: IntArray,
) {
    val isEmpty: Boolean get() = byLeaf.isEmpty()

    /**
     * 渲染空间叶起点表 → **展示**空间叶起点表：第 i 叶之前的所有注入都要算进去。
     *
     * 起点只在叶边界变化（注入永远落在叶内），所以这就是「叶级前缀和」，不需要逐字符映射。
     */
    fun displayStarts(renderedStarts: LongArray): LongArray {
        if (isEmpty || renderedStarts.isEmpty()) return renderedStarts
        val out = LongArray(renderedStarts.size)
        var add = 0L
        for (i in renderedStarts.indices) {
            out[i] = renderedStarts[i] + add
            add += injectedPerLeaf.getOrElse(i) { 0 }
        }
        return out
    }

    companion object {
        val EMPTY = NoteInjections(emptyMap(), IntArray(0))
    }
}

/**
 * 只做锚点落位（原书空间 → 叶 + 叶内渲染偏移），**不**派生样式。
 *
 * 锚点是**被标注原文的渲染末端**（[toRendered] 由调用方传入，见控制器 `noteAnchorOf`：不越过
 * 正好压在该处的纯插入）；压在叶首时挂到前一叶叶尾，见下方注释（方案 §2.3）。
 *
 * 拆成两步是因为样式必须由「当前这次 prepare 的级联」现场解（重路径整表、轻路径懒解），
 * 而锚点落位只认结构缓存的叶集与起点（排版无关，可跨字号/主题复用）。
 */
fun resolveNoteAnchors(
    specs: List<NoteSpec>,
    leaves: List<MarkupElement>,
    renderedStarts: LongArray,
    toRendered: (Int) -> Int,
): List<ResolvedNote> {
    if (specs.isEmpty() || leaves.isEmpty() || renderedStarts.size != leaves.size) return emptyList()
    // 顺序必须与展示映射（[NoteDisplayMap.build]）**同一把尺子**：按渲染锚点，再看原书起点与 id。
    // 只按原书起点排会把「同起点、不同终点」的两条批注排成锚点倒退（区间 [0,100] 与 [0,5]），
    // 后面所有线性扫描都会把后一条的字符算错位置。
    val ordered = specs
        .filter { it.text.isNotEmpty() }
        .map { it to toRendered(it.charEnd).coerceAtLeast(0) }
        .sortedWith(compareBy({ it.second }, { it.first.charStart }, { it.first.key }))
    val out = ArrayList<ResolvedNote>(ordered.size)
    for ((spec, anchor) in ordered) {
        val idx = noteAnchorLeafIndex(leaves, renderedStarts, anchor)
        if (idx < 0) continue
        val local = (anchor - renderedStarts[idx]).toInt().coerceAtLeast(0)
        // 表格行叶首版不支持（方案 §10）：行字符流由格内块拼出，注入点不同。
        if (isTableRowLeaf(leaves[idx])) continue
        out.add(ResolvedNote(leaves[idx], local, spec.text, spec.style, spec.key))
    }
    return out
}

/**
 * 批注锚点落在哪张叶（[renderedStarts] 为渲染空间叶起点）。
 *
 * 锚点正好压在叶首时挂到前一叶叶尾：被标注的原文在**前一叶**的末尾（修订在这一处拆了段 /
 * 补了换行时最常见）。批注挂在原文后面，落在前一叶尾才和原文同一行；留在后一叶就是下一行 /
 * 下一段的开头（读者报「批注跑到下一行」）。前一叶没有字（图片 / 空叶）或两张叶里有表格行时
 * 仍留在后一叶：前者无处可挂，后者首版不嵌入（方案 §10）。越界回 -1。
 */
internal fun noteAnchorLeafIndex(
    leaves: List<MarkupElement>,
    renderedStarts: LongArray,
    anchor: Int,
): Int {
    if (leaves.isEmpty() || renderedStarts.size != leaves.size) return -1
    var idx = leafIndexAt(renderedStarts, anchor)
    if (idx < 0) return -1
    if (anchor.toLong() == renderedStarts[idx] && idx > 0 && !isTableRowLeaf(leaves[idx])) {
        val prevLen = (renderedStarts[idx] - renderedStarts[idx - 1]).toInt()
        if (prevLen > 0 && !isTableRowLeaf(leaves[idx - 1])) idx -= 1
    }
    return idx
}

/** 叶是否落在表格行内（`tr` 自身或其祖先）：这类叶的文本是格内块拼接，首版不注入。 */
fun isTableRowLeaf(leaf: MarkupElement): Boolean {
    var e: MarkupElement? = leaf
    while (e != null) {
        if (e.tag == "tr") return true
        e = e.parent
    }
    return false
}

/** 叶内落点 → `styledSegments` 注入表（派生样式在这里一次解好，五家收集器共享同一份）。 */
fun buildNoteInjections(
    notes: List<ResolvedNote>,
    leaves: List<MarkupElement>,
    styleOf: (MarkupElement) -> ComputedStyle?,
    profile: TypographicProfile,
): NoteInjections {
    if (notes.isEmpty() || leaves.isEmpty()) return NoteInjections.EMPTY
    val leafIndex = identityMap<MarkupElement, Int>()
    for (i in leaves.indices) leafIndex[leaves[i]] = i
    val grouped = LinkedHashMap<Int, MutableList<ResolvedNote>>()
    for (n in notes) {
        val idx = leafIndex[n.leaf] ?: continue
        grouped.getOrPut(idx) { ArrayList(2) }.add(n)
    }
    if (grouped.isEmpty()) return NoteInjections.EMPTY
    val injectedPerLeaf = IntArray(leaves.size)
    val injectMap = LinkedHashMap<MarkupElement, List<InlineInject>>(grouped.size)
    for ((idx, list) in grouped) {
        val leaf = leaves[idx]
        val base = styleOf(leaf)
        injectMap[leaf] = list.map { rn ->
            InlineInject(
                localOffset = rn.localOffset,
                text = rn.text,
                style = noteComputedStyle(base, rn.style, profile, multiLine = '\n' in rn.text),
                key = rn.key,
            )
        }
        injectedPerLeaf[idx] = list.sumOf { it.text.length }
    }
    return NoteInjections(injectMap, injectedPerLeaf)
}

/** 叶下标：最后一个「叶首 <= offset」的叶；越界给 -1。 */
private fun leafIndexAt(starts: LongArray, offset: Int): Int {
    if (starts.isEmpty()) return -1
    var lo = 0
    var hi = starts.size - 1
    while (lo < hi) {
        val mid = (lo + hi + 1) / 2
        if (starts[mid] <= offset) lo = mid else hi = mid - 1
    }
    return if (starts[lo] <= offset) lo else -1
}

/**
 * 批注锚点叶的**已解析排版度量**（折叠批注浮窗与嵌入多行批注的段落口径共用，方案 §8.5）。
 *
 * 取的是当前这次排版级联下锚点叶的生效值（`noteComputedStyle` 的 `base` 同源）：
 * 字号 / 首行缩进 / 段前距为 px，[lineHeightRatio] 为相对倍率。浮窗按批注字号比例换算：
 * 缩进与段距乘 `批注字号 ÷ fontSizePx`，纯批注行高 = `round(批注字号 × lineHeightRatio)`。
 */
data class NoteAnchorMetrics(
    val fontSizePx: Float,
    val lineHeightRatio: Float,
    val textIndentPx: Float,
    val marginTopPx: Float,
)

/**
 * 把批注样式落成一个**独立的**计算样式（方案 §8）。
 *
 * 做法是「以锚点叶的样式为底、逐项重置 + 覆盖」而不是从零构造：纸上的行内文字要跟正文共享
 * 语言/书写方向/行高这些上下文，但**绝不能**继承宿主的痕迹（下划线、删除线、缩进、外边距、
 * 链接色、`visibility:hidden`）——批注是读者的字，不是书的字。所有与「宿主」有关的槽在这里
 * 一次性清掉，行内盒/装饰/注音四家收集器再靠 `synthetic` 绕开节点层，双保险。
 */
fun noteComputedStyle(
    base: ComputedStyle?,
    style: NoteEmbedStyle,
    profile: TypographicProfile,
    /** 批注文字含换行（方案 §8.5）：段首缩进与段间距按锚点叶已解析值换算；单行批注仍归零。 */
    multiLine: Boolean = false,
): ComputedStyle {
    val fontPx = style.fontPx.coerceAtLeast(1f)
    val pad = style.padPx.coerceAtLeast(0f)
    val bw = style.borderWidthPx.coerceAtLeast(0f)
    val hasBorder = style.borderHex != null && bw > 0f
    val radius = style.radiusPx.coerceAtLeast(0f)
    val src = base ?: ComputedStyle(fontSizePx = profile.bodyPx, lineHeightRatio = 1f)
    // 多行批注的段落距离：锚点叶的已解析值 ×（批注字号 ÷ 叶字号）。
    // `paragraphSpacing` 为 null 只表示“不覆盖”，叶的 `margin` 仍已解析为生效值（§8.5），
    // 故一律取 `base.margin.top`，不把 null 当 0。`lineHeightRatio` 继承 `src`（相对值），
    // 纯批注行高由断行出口按 `fontPx × lineHeightRatio` 算（见 `NoteParagraphPlan`）。
    val ratio = if (multiLine && base != null && base.fontSizePx > 0f) fontPx / base.fontSizePx else 0f
    return src.copy(
        fontSizePx = fontPx,
        colorHex = style.colorHex ?: src.colorHex,
        bold = if (style.weight > 0) style.weight >= 600 else src.bold,
        italic = false,
        decoration = TextDecoration.NONE,
        textIndentPx = if (ratio > 0f) (base?.textIndentPx ?: 0f) * ratio else 0f,
        margin = if (ratio > 0f) Edges(top = (base?.margin?.top ?: 0f) * ratio, bottom = (base?.margin?.top ?: 0f) * ratio) else Edges(),
        marginLeftAuto = false,
        marginRightAuto = false,
        marginPct = null,
        padding = Edges(left = pad, right = pad),
        paddingPct = null,
        border = if (hasBorder) Edges(bw, bw, bw, bw) else Edges(),
        backgroundColorHex = style.backgroundHex,
        backgroundImageUrl = null,
        borderColors = if (hasBorder) BorderColorEdges(style.borderHex) else null,
        borderStyles = if (hasBorder) BorderStyleEdges.uniform(BorderStyle.SOLID) else null,
        borderRadius = CornerRadius(radius, radius, radius, radius),
        borderRadiusPct = CornerRadius(),
        boxShadow = null,
        textShadow = null,
        emphasisStyle = EmphasisStyle.NONE,
        textAlign = TextAlign.LEFT,
        breakInside = BreakRule.AUTO,
        breakAfter = BreakRule.AUTO,
        breakBefore = BreakRule.AUTO,
        displayBlock = false,
        displayNone = false,
        fontFamily = if (style.families.isEmpty()) src.fontFamily else style.families.first(),
        fontFamilies = if (style.families.isEmpty()) src.fontFamilies else style.families,
        fontWeight = if (style.weight > 0) style.weight else src.fontWeight,
        monospace = if (style.families.isEmpty()) src.monospace else false,
        letterSpacingPx = 0f,
        wordSpacingPx = 0f,
        textTransform = TextTransform.NONE,
        verticalAlign = VerticalAlign.BASELINE,
        opacity = 1f,
        visibilityHidden = false,
        positionRelative = false,
        fontVariant = FontVariant.NORMAL,
        fontStretch = 1f,
    )
}

/**
 * 一章的「渲染 → 展示」插入表（方案 §2.2）：批注字符是**分段平移**，O(log n) 二分。
 *
 * 语义（与修订空间的 `¶`/接缝零宽空白同构）：
 *  - 第 i 条批注占展示区间 `[spanStart, spanEnd)`，插在渲染锚点 `anchor` 之后；
 *  - 同一锚点多条按入表顺序首尾相接；
 *  - 点在批注**内部** → 钳回它的 `anchor`（批注有屏幕字、没有原文对应）。
 */
class NoteDisplayMap private constructor(private val entries: List<Entry>) {
    /** @property anchor 渲染空间插入点（被标注原文的末端，之后才是批注）。 */
    class Entry(val key: Long, val anchor: Int, val length: Int, val spanStart: Int) {
        val spanEnd: Int get() = spanStart + length
    }

    val isEmpty: Boolean get() = entries.isEmpty()

    /** 渲染偏移 → 展示偏移（**严格**：等于锚点的批注算在这个点之后）。区间**末端**用它。 */
    fun toDisplay(rendered: Int): Int {
        if (entries.isEmpty() || rendered <= 0) return rendered
        var add = 0
        for (e in entries) {
            if (e.anchor >= rendered) break
            add += e.length
        }
        return rendered + add
    }

    /** 同上，但等于锚点的批注算在这个点**之前**。区间**起点**用它（不吞掉相邻的批注）。 */
    fun toDisplayStart(rendered: Int): Int {
        if (entries.isEmpty()) return rendered
        var add = 0
        for (e in entries) {
            if (e.anchor > rendered) break
            add += e.length
        }
        return rendered + add
    }

    /** 展示偏移 → 渲染偏移：落在某条批注内 → 钳到它的锚点；否则减去它前面的批注总长。 */
    fun toRender(display: Int): Int {
        if (entries.isEmpty()) return display
        var add = 0
        for (e in entries) {
            if (display < e.spanStart) break
            if (display < e.spanEnd) return e.anchor
            add += e.length
        }
        return (display - add).coerceAtLeast(0)
    }

    /**
     * 展示偏移落在哪条批注的**嵌入文字**里（`spanStart <= display < spanEnd`）；不是批注字回 null。
     *
     * 批注字排在原标注区间**之后**（锚点是原文末端），按字符区间命中原标注是打不到它的；
     * 点按开卡先问这里，再回落到普通区间命中（见 `AnnotationState.annotationAtOrNote`）。
     */
    fun keyAt(display: Int): Long? {
        for (e in entries) {
            if (display < e.spanStart) break
            if (display < e.spanEnd) return e.key
        }
        return null
    }

    /**
     * 全部批注文字在展示空间占的区间（升序，`[start0, end0, start1, end1, …]`）。
     *
     * 审阅痕迹的红 / 绿区间换算到展示空间后要按它把批注字挖掉：修订标记只标书里的字，
     * 读者自己嵌进来的批注不该跟着变红 / 变绿（见控制器 `reviewMarks`）。
     */
    fun spans(): IntArray {
        if (entries.isEmpty()) return IntArray(0)
        val out = IntArray(entries.size * 2)
        var k = 0
        for (e in entries) {
            out[k++] = e.spanStart
            out[k++] = e.spanEnd
        }
        return out
    }

    /** 全部批注字符在展示空间的偏移（升序，供复制 / 摘录摘字）。 */
    fun displayOffsets(): IntArray {
        var n = 0
        for (e in entries) n += e.length
        val out = IntArray(n)
        var k = 0
        for (e in entries) {
            var i = e.spanStart
            while (i < e.spanEnd) { out[k++] = i; i++ }
        }
        return out
    }

    companion object {
        /**
         * @param toRendered 原书偏移 → 渲染偏移（修订空间；无修订时恒等）。
         */
        fun build(specs: List<NoteSpec>, toRendered: (Int) -> Int): NoteDisplayMap? {
            if (specs.isEmpty()) return null
            // 插入表必须按**渲染锚点**升序：前缀和（`spanStart = anchor + at`）与后续线性扫描都以
            // 单调为前提；只按原书起点排时，「同起点、终点不同」的嵌套批注会让锚点倒退。
            val ordered = specs
                .filter { it.text.isNotEmpty() }
                .map { it to toRendered(it.charEnd).coerceAtLeast(0) }
                .sortedWith(compareBy({ it.second }, { it.first.charStart }, { it.first.key }))
            val out = ArrayList<Entry>(ordered.size)
            var at = 0
            for ((spec, anchor) in ordered) {
                val len = spec.text.length
                val start = anchor + at
                out.add(Entry(spec.key, anchor, len, start))
                at += len
            }
            return if (out.isEmpty()) null else NoteDisplayMap(out)
        }
    }
}

/**
 * 本章批注嵌入的**版式指纹**（方案 §5.1）：混进 `chapterContentRev`，让分页表 / 页数 / 快照
 * 在批注文字或决定性样式变化时作废。
 *
 * 中性（关闭嵌入 / 无批注）返回 0 ⇒ 版本号与今天逐字相同，不产生额外失效。
 */
fun noteEmbedFingerprint(embedOn: Boolean, specs: List<NoteSpec>): Long {
    if (!embedOn || specs.isEmpty()) return 0L
    var h = 0xcbf29ce484222325UL.toLong()
    fun mix(x: Long) { h = (h xor x) * 1099511628211L }
    for (spec in specs.sortedWith(compareBy({ it.charStart }, { it.key }))) {
        mix(spec.charEnd.toLong())
        mix(spec.text.length.toLong())
        // 逐字也进指纹：页快照存的是**字形**，同长不同字换掉批注也必须重排/重存，
        // 否则会拿旧字画新批注（见 PageSnapshot 的 contentRev 口径）。
        for (c in spec.text) mix(c.code.toLong())
        mix(spec.style.layoutKey())
    }
    return if (h == 0L) 1L else h
}
