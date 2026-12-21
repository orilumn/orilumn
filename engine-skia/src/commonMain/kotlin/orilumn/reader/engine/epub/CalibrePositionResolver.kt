package orilumn.reader.engine.epub

import orilumn.reader.data.epub.ParsedCfi
import orilumn.reader.data.epub.parseEpubCfi
import orilumn.reader.engine.LightPrepare
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.revision.LeafTextEditor

/**
 * Calibre 批注记录 → 本章投影区间（可行性分析 §2.3 / §3.2，§5 P4-3）。
 *
 * 三步：CFI 串解析（数据层 [parseEpubCfi]）→ 走树落文本节点 + 原文偏移 → 原文偏移
 * 正查投影偏移。
 *
 * 基准与校验：
 * - 存的 CFI 以文档节点为基准（本机 viewer.js 实证）：前导 [2, 4] = document → html →
 *   body，消费后从树根（body）走。先试文档基准；走不出或摘录校验不符再试 body
 *   基准（文档 §2.3 旧说法）；仍不符回 null——调用方退摘录兜底，宁可不定位也不错位。
 * - 校验：从起点到终点按文档序重建原文（与 `highlighted_text` 同空间：Calibre 存的是
 *   `sel.toString()` 原始选区文本，含隐藏源字符、未归一化），逐字比对。
 *   摘录缺失时直接信结构走位——没有摘录也没有摘录兜底可用，走位结果严格优于无结果。
 * - 步数计数与 DOM 同口径：偶数步只数元素子节点（下标 = 步/2 − 1），奇数步只数文本
 *   子节点（下标 = (步−1)/2）。注释节点不进我们的树（converter 跳过），DOM 计数也不
 *   数注释，两边一致；converter 把注释两侧文本并成一个节点、剥掉的壳以占位元素留存等
 *   与 DOM 的偏差，由摘录校验兜住。
 * - 原文偏移 → 投影偏移走 [ChapterAnchorMap.ownersOfLeaf] 的逐字符归属（修订重放已
 *   验证），不另写遍历；空白折叠、叶级 trim、隐藏块全同尺。起点向前落到下一个可见
 *   字符、终点向后落到前一个可见字符末尾——两端的（被折叠/裁掉的）空白不进批注区间。
 *
 * fail-closed：CFI 解不出、走出界、落在非文本节点、校验不符、合成 run / 漂移（归属
 * 不可用）一律回 null。
 *
 * 属于排版层（上）的导出侧树操作前置：只读投影与树，不改树。
 */
internal class CalibrePositionResolver(private val prep: LightPrepare) {

    /** 解析结果：投影空间批注区间 `[charStart, charEnd)`。 */
    internal data class Resolved(val charStart: Int, val charEnd: Int)

    private val anchor = ChapterAnchorMap(prep)
    private val root = prep.markup

    /** 文档序文本节点表（摘录校验用）；每章建一次。 */
    private val textNodesInOrder: List<MarkupElement> by lazy {
        val out = ArrayList<MarkupElement>()
        fun collect(n: MarkupElement) {
            for (c in n.children) {
                if (c.isText) out.add(c) else collect(c)
            }
        }
        collect(root)
        out
    }

    /** 文本节点 → 文档序下标。[MarkupElement] 不覆写 equals，HashMap 即引用语义。 */
    private val textNodeIndex: HashMap<MarkupElement, Int> by lazy {
        val m = HashMap<MarkupElement, Int>(textNodesInOrder.size)
        for ((i, n) in textNodesInOrder.withIndex()) m[n] = i
        m
    }

    /** 叶元素 → 叶序号；合成文本叶（无原树节点）不进表，其下文本 fail-closed。 */
    private val leafByElement: HashMap<MarkupElement, Int> by lazy {
        val m = HashMap<MarkupElement, Int>(prep.totalBlocks)
        for (i in 0 until prep.totalBlocks) {
            val el = prep.leafElement(i)
            if (!el.isText) m[el] = i
        }
        m
    }

    /** 叶归属缓存：ownersOfLeaf 不便宜，同章多条批注会落同一叶。 */
    private val ownerCache = HashMap<Int, List<LeafTextEditor.Owner>?>()

    /**
     * 解析一条 Calibre 高亮：起/止 CFI + 摘录原文。一切 fail-closed 回 null。
     * [highlightedText] 缺失 → 信结构走位（见类注释）。
     */
    fun resolve(startCfi: String?, endCfi: String?, highlightedText: String?): Resolved? {
        val start = startCfi?.let { parseEpubCfi(it) } ?: return null
        val end = endCfi?.let { parseEpubCfi(it) } ?: return null
        // 先文档基准（查看器实际基准），再 body 基准（文档旧说法）；起止同基准。
        for (documentBasis in listOf(true, false)) {
            val s = walkToText(start, documentBasis) ?: continue
            val e = walkToText(end, documentBasis) ?: continue
            if (highlightedText != null) {
                val raw = rawTextBetween(s, e) ?: continue
                if (raw != highlightedText) continue
            }
            val from = projectionOffsetOf(s.node, s.offset, atEnd = false) ?: continue
            val to = projectionOffsetOf(e.node, e.offset, atEnd = true) ?: continue
            if (from < to) return Resolved(from, to)
        }
        return null
    }

    /** 走位落点：文本节点 + 节点内原文偏移。 */
    private class TextPos(val node: MarkupElement, val offset: Int)

    /**
     * CFI 步列走到文本节点。文档基准：前两步定死 [2, 4]（document → html → body），
     * 消费后从树根走；body 基准：全部步从树根走。出界、落在非文本节点、偏移越界 → null。
     */
    private fun walkToText(cfi: ParsedCfi, documentBasis: Boolean): TextPos? {
        var steps = cfi.steps
        if (documentBasis) {
            if (steps.size < 2 || steps[0] != 2 || steps[1] != 4) return null
            steps = steps.subList(2, steps.size)
        }
        var node = root
        for (step in steps) {
            node = if (step % 2 == 0) {
                // 偶数步：元素子节点（注释不进树，DOM 也不数注释）。
                node.children.filter { !it.isText }.getOrNull(step / 2 - 1) ?: return null
            } else {
                // 奇数步：文本子节点。
                node.children.filter { it.isText }.getOrNull((step - 1) / 2) ?: return null
            }
        }
        if (!node.isText) return null
        if (cfi.offset < 0 || cfi.offset > node.text.length) return null
        return TextPos(node, cfi.offset)
    }

    /**
     * 从起点到终点按文档序重建原文（与 `highlighted_text` 同空间）。同节点 → 直接子串；
     * 跨节点 → 中间文本节点全部拼接；终点在文档序里早于起点 → null。
     */
    private fun rawTextBetween(s: TextPos, e: TextPos): String? {
        if (s.node === e.node) {
            if (s.offset > e.offset) return null
            return s.node.text.substring(s.offset, e.offset)
        }
        val si = textNodeIndex[s.node] ?: return null
        val ei = textNodeIndex[e.node] ?: return null
        if (ei < si) return null
        val sb = StringBuilder()
        sb.append(s.node.text.substring(s.offset))
        for (k in si + 1 until ei) sb.append(textNodesInOrder[k].text)
        sb.append(e.node.text.substring(0, e.offset))
        return sb.toString()
    }

    /**
     * 原文偏移 → 投影偏移。
     * 起点（atEnd=false）：第一个原文区间延伸到 [rawOffset] 之后的投影字符——精确命中；
     * 空白折叠 / 隐藏 / 叶级裁掉的一律向前落到下一个可见字符；越过节点末尾 → 节点投影末尾。
     * 终点（atEnd=true）：最后一个原文起点早于 [rawOffset] 的投影字符加一——尾端空白 /
     * 隐藏向后落到前一个可见字符末尾。节点投影字符全不可用（合成 run / 全被裁）→ null。
     */
    private fun projectionOffsetOf(node: MarkupElement, rawOffset: Int, atEnd: Boolean): Int? {
        var leaf: MarkupElement? = node
        var leafIdx = -1
        while (leaf != null) {
            leafIdx = leafByElement[leaf] ?: -1
            if (leafIdx >= 0) break
            leaf = leaf.parent
        }
        if (leafIdx < 0) return null
        val owners = ownerCache.getOrPut(leafIdx) { anchor.ownersOfLeaf(leafIdx) } ?: return null
        val leafStart = prep.globalCharStarts[leafIdx].toInt()
        if (atEnd) {
            var last = -1
            for (j in owners.indices) {
                val o = owners[j]
                if (o is LeafTextEditor.Owner.Text && o.node === node && o.rawStart < rawOffset) last = j
            }
            return if (last < 0) null else leafStart + last + 1
        }
        var lastText = -1
        for (j in owners.indices) {
            val o = owners[j]
            if (o is LeafTextEditor.Owner.Text && o.node === node) {
                lastText = j
                if (o.rawEnd > rawOffset) return leafStart + j
            }
        }
        return if (lastText < 0) null else leafStart + lastText + 1
    }
}