package orilumn.reader.engine.epub

import orilumn.reader.engine.html.MarkupElement

/**
 * 文档序文本节点表与原文摘录重建（可行性分析 §3.2）：P4-3 解析器（CFI → 偏移，校验用）
 * 与 P4-5 生成器（偏移 → CFI，`highlighted_text` 用）共用同一把尺——两边重建必须逐字一致，
 * 否则导出写出的摘录在读回侧校验不过（白丢一次定位）。
 *
 * 口径：注释不进树（converter 跳过），表只收文本节点、按文档序；跨节点摘录 = 起点节点
 * 余下 + 中间文本节点全部 + 终点节点前段（与 DOM 选区 `toString()` 同空间：元素边界不贡献文字）。
 *
 * 属于排版层（上）的导出侧只读工具：不建树、不改树。
 */
internal class TextNodeOrder(root: MarkupElement) {

    private val nodes: List<MarkupElement> = collect(root)

    /** 文本节点 → 文档序下标。[MarkupElement] 不覆写 equals，HashMap 即引用语义。 */
    private val index: HashMap<MarkupElement, Int> = HashMap<MarkupElement, Int>(nodes.size).also { m ->
        for ((i, n) in nodes.withIndex()) m[n] = i
    }

    private fun collect(n: MarkupElement): List<MarkupElement> {
        val out = ArrayList<MarkupElement>()
        fun walk(node: MarkupElement) {
            for (c in node.children) {
                if (c.isText) out.add(c) else walk(c)
            }
        }
        walk(n)
        return out
    }

    /**
     * 从 (sNode, sOffset) 到 (eNode, eOffset) 按文档序重建原文。同节点 → 直接子串；
     * 跨节点 → 中间文本节点全部拼接；终点在文档序里早于起点 → null；节点不在表里 → null。
     */
    fun rawTextBetween(sNode: MarkupElement, sOffset: Int, eNode: MarkupElement, eOffset: Int): String? {
        if (sNode === eNode) {
            if (sOffset > eOffset) return null
            return sNode.text.substring(sOffset, eOffset)
        }
        val si = index[sNode] ?: return null
        val ei = index[eNode] ?: return null
        if (ei < si) return null
        val sb = StringBuilder()
        sb.append(sNode.text.substring(sOffset))
        for (k in si + 1 until ei) sb.append(nodes[k].text)
        sb.append(eNode.text.substring(0, eOffset))
        return sb.toString()
    }
}
