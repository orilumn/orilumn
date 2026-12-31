package orilumn.reader.engine.laying

import kotlinx.serialization.Serializable
import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.VerticalAlign
import orilumn.reader.engine.css.WhiteSpace
import orilumn.reader.engine.html.MarkupElement

/**
 * P1-2: 行内基线偏移单源（pure JVM）。
 *
 * 把已级联 `vertical-align` 投影成叶文本坐标系的 [BaselineShift]，与叶文本同一
 * 归一化段构建（下标恒对齐）。只发非 BASELINE 段；纯基线叶回空表（绘制零开销）。
 *
 * 偏移语义（em，相对叶基底字号；正 = 上移）：
 *  - SUB −0.20em / SUPER +0.33em（浏览器上下标经验值）；
 *  - MIDDLE +0.15em（x-height 一半近似）；
 *  - TOP +0.30em / BOTTOM −0.30em（行盒顶/底近似；完整行内布局是后续工作）。
 * 嵌套时内层覆盖外层（CSS 基线上下文组成在此简化为覆盖，EPUB 实测罕见嵌套）。
 */
@Serializable
data class BaselineShift(
    val start: Int,
    val endExclusive: Int,
    /** 基线偏移（em，相对叶基底字号；正 = 上移）。 */
    val shiftEm: Float,
)

fun VerticalAlign.shiftEm(): Float = when (this) {
    VerticalAlign.BASELINE -> 0f
    VerticalAlign.SUB -> -0.20f
    VerticalAlign.SUPER -> 0.33f
    VerticalAlign.MIDDLE -> 0.15f
    VerticalAlign.TOP -> 0.30f
    VerticalAlign.BOTTOM -> -0.30f
    // `text-top`/`text-bottom` 是盒对齐（相对父级内容区），不是基线位移；由行内盒/图片
    // 落位消费，文本段不产生位移。
    VerticalAlign.TEXT_TOP, VerticalAlign.TEXT_BOTTOM -> 0f
}

/** 本段是否是上标位移（`vertical-align: super`，含 UA `<sup>` 与 ruby `rt`）。 */
fun BaselineShift.isSuperscript(): Boolean = shiftEm == VerticalAlign.SUPER.shiftEm()

/**
 * 上标字符掩码（长度 = `n`）：逐字符标出落在上标位移区间内的位置；无上标返回 `null`
 * （普通段落热路径零分配）。
 *
 * 断行侧据此禁止「上标落下一行开头」—— 位置 `i` 的前一字符与 `text[i]` 之间不许断。
 */
fun superscriptCharMask(n: Int, shifts: List<BaselineShift>): BooleanArray? {
    if (n <= 0 || shifts.isEmpty()) return null
    var mask: BooleanArray? = null
    for (shift in shifts) {
        if (!shift.isSuperscript()) continue
        val start = shift.start.coerceAtLeast(0)
        val end = shift.endExclusive.coerceAtMost(n)
        if (end <= start) continue
        val m = mask ?: BooleanArray(n).also { mask = it }
        for (i in start until end) m[i] = true
    }
    return mask
}

/**
 * 收集 [root] 叶内的基线偏移区间。
 *
 * @param rootWs 根块回退 `white-space`（匿名叶等表外节点的归一化依据；默认 NORMAL）。
 */
fun collectBaselineShifts(
    root: MarkupElement,
    styles: Map<MarkupElement, ComputedStyle>,
    isExcluded: (MarkupElement) -> Boolean,
    isBlock: (MarkupElement) -> Boolean,
    rootWs: WhiteSpace = WhiteSpace.NORMAL,
    /** P3-c 生成内容查找（空即无，旧路径）。 */
    genOf: GenOf = EmptyGen,
    /** 预计算段表（同参复用，`shapeGeometry` 一次分段五家共享；null 即现算）。 */
    precomputed: List<StyledSegment>? = null,
    /** P3-c 样式回退（变换/引号依据；默认读 [styles] 表）。 */
    styleOf: ((MarkupElement) -> ComputedStyle?)? = null,
    /** `::first-letter` 伪元素查找（null = 无该规则；`precomputed` 非空时直接吃它，现算才用）。 */
    firstLetterOf: FirstLetterOf? = null,
): List<BaselineShift> {
    if (root.tag == "table" || root.tag == "img") return emptyList()
    fun shiftOf(node: MarkupElement): Float? =
        styles[node]?.verticalAlign?.let { if (it == VerticalAlign.BASELINE) null else it.shiftEm() }
    val wsOf: (MarkupElement) -> WhiteSpace = { wsOfNode(it, styles, root, rootWs) }
    val leafWs = styles[root]?.whiteSpace ?: root.parent?.let { styles[it]?.whiteSpace } ?: rootWs
    if (root.isText) return emptyList() // 合成匿名叶无子树、无偏移
    val segs = precomputed ?: styledSegments(root, wsOf, isExcluded, isBlock, leafWs, genOf, styleOf ?: { styles[it] }, firstLetterOf = firstLetterOf).segments
    // 逐节点偏移一次算好（内层覆盖外层），段折叠时直接取用。
    val shiftByNode = HashMap<MarkupElement, Float?>()
    fun fill(node: MarkupElement, inherited: Float?) {
        for (c in node.children) {
            when {
                isExcluded(c) -> Unit
                // 同 `styledSegments`：`isBlock` 排在 `c.isText` 之前（Q15 匿名块排 run 外兄弟）。
                isBlock(c) -> Unit
                c.isText -> shiftByNode[c] = shiftOf(c) ?: inherited
                c.tag == "br" -> Unit
                c.tag == "img" -> Unit
                else -> {
                    val s = shiftOf(c) ?: inherited
                    shiftByNode[c] = s
                    fill(c, s)
                }
            }
        }
    }
    val rootShift = shiftOf(root)
    shiftByNode[root] = rootShift
    fill(root, rootShift)
    val out = ArrayList<BaselineShift>()
    var pos = 0
    fun emit(seg: StyledSegment, shift: Float?) {
        val n = seg.text.length
        if (n <= 0) return
        if (shift != null && shift != 0f) {
            val last = out.lastOrNull()
            if (last != null && last.shiftEm == shift && last.endExclusive == pos) {
                out[out.lastIndex] = last.copy(endExclusive = pos + n)
            } else {
                out.add(BaselineShift(pos, pos + n, shift))
            }
        }
        pos += n
    }
    for (seg in segs) {
        val node = seg.node
        // 标记段（br/img）永不偏移。P3-c: 生成/引号段与 `::first-letter` 段都走伪元素位移
        // （段节点是文本节点时也必须以 `genStyle` 为准，与字体收集器同一契约）。
        val shift = when {
            seg.genStyle != null ->
                seg.genStyle.verticalAlign.let { if (it == VerticalAlign.BASELINE) null else it.shiftEm() }
            node == null || !node.isText -> null
            else -> shiftByNode[node]
        }
        emit(seg, shift)
    }
    return out
}
