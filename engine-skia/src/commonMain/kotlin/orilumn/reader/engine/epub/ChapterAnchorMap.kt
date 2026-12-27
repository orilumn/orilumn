package orilumn.reader.engine.epub

import orilumn.reader.engine.LightPrepare
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.laying.NormalFlowLayout
import orilumn.reader.engine.laying.wsOfNode
import orilumn.reader.engine.revision.LeafTextEditor
import orilumn.reader.io.Logger

/**
 * 投影偏移 → DOM 插入点反查（可行性分析 §3.2 导出侧；Calibre CFI 生成等按章反查共用）。
 *
 * 与整章投影**同源同尺**：叶集、叶起点、样式、块判定、隐藏判定、生成内容全部取自同一份
 * [LightPrepare]（`ChapterText.kt` 的投影循环用的就是它们）；每个叶的归属走
 * [LeafTextEditor.ownersOf]（修订重放已验证的逐字符反查），不另写一套遍历。
 *
 * 失败一律 **fail-closed**（返回 null，调用方跳过该条的标记；附件照写，宁可不定位也不错位）：
 * - 合成匿名 run 叶（stray 文本与块级子节点混排时合成，不在原树里、无节点引用）；
 * - 生成内容 / 引号字符（无原文字符可挂）；
 * - 叶文本与归属段对不上（漂移守卫，同 `ChapterText.kt` 的 StreamDrift 口径）。
 *
 * 属于排版层（上）的导出侧树操作前置：只读投影与树，不改树。
 */
internal class ChapterAnchorMap(private val prep: LightPrepare) {

    /** 插入点：标记在树里的落点（§3.5：在最近的文本节点内、不拆坏行内标签）。 */
    internal sealed interface InsertionPoint {
        /** 在文本节点 [node] 的原文偏移 [rawOffset] 处切开：前半 + 标记 + 后半。 */
        data class SplitText(val node: MarkupElement, val rawOffset: Int) : InsertionPoint

        /** 在节点 [node] 之前插入（同级兄弟位）。 */
        data class BeforeNode(val node: MarkupElement) : InsertionPoint

        /** 在节点 [node] 之后插入（同级兄弟位）。 */
        data class AfterNode(val node: MarkupElement) : InsertionPoint
    }

    /** 整章投影字符数（= `chapterTextProjection().text` 长度；与 [LightPrepare.globalCharStarts] 同源）。 */
    val totalChars: Int get() = prep.totalChars

    /**
     * 投影偏移 [offset]（注释区间的终点，§3.5「在批注区间终点插入」）→ 插入点。
     *
     * 语义：标记插在偏移 [offset] **之前**——注释覆盖 `[s, offset)`，标记紧跟其后。
     * 取偏移处字符（注释后的第一个字）的归属：文本字符 → 在节点原文 [rawStart] 处切开；
     * `<br>`/`<img>` 占位 → 插在该节点前。偏移恰在叶边界时优先落**前一叶的末尾**
     * （标记留在注释所属的块里），前一叶不可定位才退到后一叶开头。
     * 越界 / 不可定位（合成 run、生成内容、漂移）一律 null。
     */
    fun insertionAt(offset: Int): InsertionPoint? {
        val total = prep.totalChars
        val blocks = prep.totalBlocks
        if (blocks == 0 || offset < 0 || offset > total) return null
        if (offset == total) return endOfLeaf(blocks - 1)
        val starts = prep.globalCharStarts
        val i = leafIndexOf(offset)
        if (offset > 0 && starts[i] == offset.toLong()) {
            // 叶起点 == 前一叶终点：优先前一叶末尾（标记留在注释所属的块里）。
            endOfLeaf(i - 1)?.let { return it }
        }
        return pointOfChar(offset)
    }

    // ---- 叶定位与归属 ----

    /** 字符 [idx]（∈ [0, totalChars)）所在叶：起点表里最后一个 ≤ idx 的叶。 */
    private fun leafIndexOf(idx: Int): Int {
        val starts = prep.globalCharStarts
        var lo = 0
        var hi = prep.totalBlocks - 1
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (starts[mid] <= idx.toLong()) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    /** 叶 [i] 在字符流里占的格数（起点表相邻差；末叶到章尾）。 */
    private fun leafLength(i: Int): Int {
        val starts = prep.globalCharStarts
        return if (i < prep.totalBlocks - 1) {
            (starts[i + 1] - starts[i]).toInt()
        } else {
            prep.totalChars - starts[i].toInt()
        }
    }

    /** 偏移处字符（注释后第一个字）的插入点；合成 run / 生成内容 / 漂移 → null。 */
    private fun pointOfChar(offset: Int): InsertionPoint? {
        var j = leafIndexOf(offset)
        // 零长叶（隐藏块等）：起点与后一叶相同，字符属于后面的非空叶。
        while (j < prep.totalBlocks - 1 && leafLength(j) == 0) j++
        if (leafLength(j) == 0) return null
        val owners = ownersOfLeaf(j) ?: return null
        if (owners.size != leafLength(j)) {
            Logger.w(LOG_TAG, "anchor drift leaf=$j owners=${owners.size} len=${leafLength(j)}")
            return null
        }
        val local = (offset - prep.globalCharStarts[j]).toInt()
        if (local < 0 || local >= owners.size) return null
        return pointOfOwner(owners[local])
    }

    /** 叶 [i] 末尾（或它之前最近的非空可定位叶）的插入点；不可定位 → null（调用方决定回退）。 */
    private fun endOfLeaf(i: Int): InsertionPoint? {
        var j = i
        while (j >= 0 && leafLength(j) == 0) j--
        if (j < 0) return null
        val owners = ownersOfLeaf(j) ?: return null
        val last = owners.lastOrNull() ?: return null
        return when (last) {
            is LeafTextEditor.Owner.Text -> InsertionPoint.SplitText(last.node, last.rawEnd)
            is LeafTextEditor.Owner.Marker -> InsertionPoint.AfterNode(last.node)
            is LeafTextEditor.Owner.Generated -> null
        }
    }

    private fun pointOfOwner(owner: LeafTextEditor.Owner): InsertionPoint? = when (owner) {
        is LeafTextEditor.Owner.Text -> InsertionPoint.SplitText(owner.node, owner.rawStart)
        is LeafTextEditor.Owner.Marker -> InsertionPoint.BeforeNode(owner.node)
        is LeafTextEditor.Owner.Generated -> null
    }

    /** 树位置：文本节点 + 节点内原文偏移（CFI 生成的落点）。 */
    internal class TextPos(val node: MarkupElement, val offset: Int)

    /**
     * 投影字符 [charIdx] 的树位置（P4-5 生成 CFI 用，与 [insertionAt] 同一份归属）：
     * atEnd=false → 该字符原文区间的**起点**；atEnd=true → **末尾**（字符刚结束处）。
     * 叶定位与 [pointOfChar] 同规矩（零长叶向后落、漂移守卫）；合成 run / 生成内容 /
     * 占位（`<img>` 等无原文字符可挂）一律 null（fail-closed，调用方弃那条）。
     */
    internal fun textPositionAt(charIdx: Int, atEnd: Boolean): TextPos? {
        val total = prep.totalChars
        if (total == 0 || charIdx < 0 || charIdx >= total) return null
        var j = leafIndexOf(charIdx)
        // 零长叶（隐藏块等）：起点与后一叶相同，字符属于后面的非空叶。
        while (j < prep.totalBlocks - 1 && leafLength(j) == 0) j++
        if (leafLength(j) == 0) return null
        val owners = ownersOfLeaf(j) ?: return null
        if (owners.size != leafLength(j)) {
            Logger.w(LOG_TAG, "anchor drift leaf=$j owners=${owners.size} len=${leafLength(j)}")
            return null
        }
        val local = (charIdx - prep.globalCharStarts[j]).toInt()
        if (local < 0 || local >= owners.size) return null
        return when (val o = owners[local]) {
            is LeafTextEditor.Owner.Text -> TextPos(o.node, if (atEnd) o.rawEnd else o.rawStart)
            else -> null
        }
    }

    /**
     * 叶 [i] 的逐字符归属；与投影同一份叶文本（对不上即漂移，null + 告警）。
     * 合成匿名 run 叶没有原树节点引用，恒 null（fail-closed）。
     * internal：P4 的 [CalibrePositionResolver] 正查（原文偏移 → 投影偏移）复用同一份归属，不另写遍历。
     */
    internal fun ownersOfLeaf(i: Int): List<LeafTextEditor.Owner>? {
        val el = prep.leafElement(i)
        if (el.isText) return null
        val classify = prep.lightClassify()
        val hidden = prep.hidden
        val genOf = prep.genOf
        if (el.tag == "img") return listOf(LeafTextEditor.Owner.Marker(el))
        if (el.tag == "tr") {
            // 表格行叶：段表与 leafStreamText 的 tr 分支同口径（NormalFlowLayout 注释保证），
            // 归属按 resolveStyle 级联（与重放路径 LeafStyling 同式）。
            val segs = NormalFlowLayout.tableRowSegments(el, classify, hidden, genOf, resolveStyle = prep::resolveStyle)
            val text = NormalFlowLayout.leafStreamText(el, prep.inlineStyles(i), classify, hidden, genOf, resolveStyle = prep::resolveStyle)
            if (segs.text != text) {
                Logger.w(LOG_TAG, "anchor drift leaf=$i tr segments!=stream")
                return null
            }
            return LeafTextEditor.ownersOf(
                segs, el,
                wsOf = { prep.resolveStyle(it).whiteSpace },
                styleOf = prep::resolveStyle,
            )
        }
        // 元素叶：absorbStyled 就是 leafText 的正文分支（同参），段文即叶文本。
        val styles = prep.inlineStyles(i)
        val segs = NormalFlowLayout.absorbStyled(el, styles, classify, hidden, genOf)
        val text = NormalFlowLayout.leafStreamText(el, styles, classify, hidden, genOf)
        if (segs.text != text) {
            Logger.w(LOG_TAG, "anchor drift leaf=$i segments!=stream")
            return null
        }
        return LeafTextEditor.ownersOf(
            segs, el,
            wsOf = { wsOfNode(it, styles, el) },
            styleOf = { styles[it] },
        )
    }

    private companion object {
        const val LOG_TAG = "Orilumn.Anchor"
    }
}

/** 一条插入：落点 + 要插进去的标记节点（文法由调用方定，见 §3.5）。 */
internal data class MarkerInsertion(val point: ChapterAnchorMap.InsertionPoint, val marker: MarkupElement)

/**
 * 把全部插入点一次性套到树上（§3.5：多条批注可能落在同一节点 / 同一父节点，
 * 逐条插会让先插的切分作废后面的落点，必须一次重建）。
 *
 * **深拷贝契约**：[MarkupElement] 建树后不可变（只有 parent 可重链），套用返回一棵
 * **全新的树**——除标记节点本身外全部是复制（沿用重放路径 `copyNode` 的 sourceTag/sourceAttrs
 * 保留规则），parent 链一次链齐；**输入树原样不动**，同一棵树可反复套用（每次给新副本）。
 * 无插入返回原根；预校验失败（切点越界、目标无父）返回 null，绝不半套。
 * 每条插入的标记必须是**独立节点**（同一对象复用两次会把树挂坏）。
 *
 * 属于排版层（上）的树操作：纯内存，不碰磁盘、不碰渲染。
 */
internal object MarkupInsertions {

    fun apply(root: MarkupElement, insertions: List<MarkerInsertion>): MarkupElement? {
        if (insertions.isEmpty()) return root
        // 预校验 + 按目标分组（键都是输入树里的原节点身份）。
        val splits = HashMap<MarkupElement, ArrayList<Pair<Int, MarkupElement>>>()
        val before = HashMap<MarkupElement, ArrayList<MarkupElement>>()
        val after = HashMap<MarkupElement, ArrayList<MarkupElement>>()
        for (ins in insertions) {
            when (val p = ins.point) {
                is ChapterAnchorMap.InsertionPoint.SplitText -> {
                    if (!p.node.isText || p.rawOffset < 0 || p.rawOffset > p.node.text.length) return null
                    splits.getOrPut(p.node) { ArrayList(2) }.add(p.rawOffset to ins.marker)
                }
                is ChapterAnchorMap.InsertionPoint.BeforeNode -> {
                    if (p.node.parent == null) return null
                    before.getOrPut(p.node) { ArrayList(2) }.add(ins.marker)
                }
                is ChapterAnchorMap.InsertionPoint.AfterNode -> {
                    if (p.node.parent == null) return null
                    after.getOrPut(p.node) { ArrayList(2) }.add(ins.marker)
                }
            }
        }

        // 标记子树内部链接（标记自己的 parent 由下面的复制循环统一设）。
        fun linkSubtree(marker: MarkupElement) {
            fun walk(n: MarkupElement) {
                for (c in n.children) {
                    c.parent = n
                    walk(c)
                }
            }
            walk(marker)
        }

        // 深拷贝重建：每个节点都出新副本；切分目标被切成多段、标记穿插其间。
        fun rebuild(orig: MarkupElement): MarkupElement {
            val out = ArrayList<MarkupElement>(orig.children.size + 2)
            for (child in orig.children) {
                for (m in before[child].orEmpty()) {
                    out.add(m)
                    linkSubtree(m)
                }
                val sp = splits[child]
                if (sp != null) {
                    // 同一文本节点上的多条切分按原文偏移排序，一次切成多段、标记穿插。
                    sp.sortBy { it.first }
                    var from = 0
                    for ((raw, marker) in sp) {
                        if (raw > from) out.add(MarkupElement("#text", text = child.text.substring(from, raw)))
                        out.add(marker)
                        linkSubtree(marker)
                        from = raw
                    }
                    if (from < child.text.length) out.add(MarkupElement("#text", text = child.text.substring(from)))
                } else {
                    out.add(rebuild(child))
                }
                for (m in after[child].orEmpty()) {
                    out.add(m)
                    linkSubtree(m)
                }
            }
            val copy = orig.copyNode(children = out)
            for (c in out) c.parent = copy
            return copy
        }

        return rebuild(root)
    }
}