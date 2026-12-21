package orilumn.reader.engine.epub

import orilumn.reader.engine.LightPrepare
import orilumn.reader.engine.html.MarkupElement

/**
 * 投影区间 → Calibre CFI（可行性分析 §3.2 导出侧、§5 P4-5）：本地笔记的章内偏移
 * （原书空间，与落库口径同尺）换算成记录要的 `start_cfi` / `end_cfi` 与 `highlighted_text`。
 *
 * 与 [CalibrePositionResolver] 互为反方向、共用同一份归属与重建尺：
 * - 落点走 [ChapterAnchorMap.textPositionAt]（投影字符 → 文本节点 + 节点内原文偏移，
 *   逐字符归属与投影同源，漂移守卫同尺）；
 * - `highlighted_text` 走 [TextNodeOrder.rawTextBetween]——与读回侧校验**逐字同尺**，
 *   导出写出的记录读回时摘录校验必过（原样往返）；
 * - 空间口径与 Calibre 自身一致：CFI 偏移是 UTF-16 码元（Kotlin String 同尺），
 *   `highlighted_text` 是原文空间选区文本（未归一化，= DOM 选区 `toString()`）。
 *
 * 前导 `/2/4`（document → html → body）定死：调用方必须保证 body 在标准步位
 * （`ParsedChapter.bodyStep == 4`）且树与 DOM 无计数分歧（`cfiDivergence == false`），
 * 否则生成的 CFI 在读回侧（文档基准）走不出——生成器自己不查这两项，由导出编排把关。
 *
 * fail-closed：区间越界/零长、落点不可定位（合成 run / 生成内容 / 占位叶）、parent 链
 * 到不了根、子节点序找不到一律 null——调用方弃那条 CFI（记录照写、只是无位置）。
 *
 * 属于排版层（上）的导出侧树操作前置：只读投影与树，不改树。
 */
internal class CalibreCfiGenerator(private val prep: LightPrepare) {

    /** 生成结果：起/止 CFI（相对本章文档，无 `epubcfi()` 外壳）+ 原文空间选区文本。 */
    internal data class Generated(
        val startCfi: String,
        val endCfi: String,
        val highlightedText: String,
    )

    private val anchor = ChapterAnchorMap(prep)
    private val order = TextNodeOrder(prep.markup)
    private val root = prep.markup

    /**
     * 投影区间 `[charStart, charEnd)`（原书空间）→ CFI 对。一切 fail-closed 回 null。
     * 起点 = 首字符原文区间起点；终点 = 末字符原文区间末尾（DOM 选区的 exclusive 终点口径）。
     */
    fun generate(charStart: Int, charEnd: Int): Generated? {
        if (charStart < 0 || charEnd <= charStart || charEnd > prep.totalChars) return null
        val s = anchor.textPositionAt(charStart, atEnd = false) ?: return null
        val e = anchor.textPositionAt(charEnd - 1, atEnd = true) ?: return null
        val text = order.rawTextBetween(s.node, s.offset, e.node, e.offset) ?: return null
        val start = cfiOf(s.node, s.offset) ?: return null
        val end = cfiOf(e.node, e.offset) ?: return null
        return Generated(start, end, text)
    }

    /**
     * (文本节点, 原文偏移) → CFI 串。步数与 DOM 同口径（与解析器一致）：偶数步数元素子节点
     * （下标 = 步/2 − 1）、奇数步数文本子节点（下标 = (步−1)/2）；前导 `/2/4` 定死。
     * parent 链到不了根、子节点序找不到 → null（fail-closed）。
     */
    private fun cfiOf(node: MarkupElement, offset: Int): String? {
        // 根 → 节点的路径（parent 链向上收集，末元素是根的 child）。
        val path = ArrayList<MarkupElement>()
        var cur = node
        while (true) {
            path.add(cur)
            val parent = cur.parent ?: break
            if (parent === root) break
            cur = parent
        }
        val top = path.last()
        if (top.parent == null || top.parent !== root) return null
        path.reverse()
        val sb = StringBuilder("/2/4")
        var parent = root
        for (child in path) {
            val idx = if (child.isText) textChildIndex(parent, child) else elementChildIndex(parent, child)
            if (idx < 0) return null
            sb.append('/')
            sb.append(if (child.isText) 2 * idx + 1 else 2 * idx + 2)
            parent = child
        }
        sb.append(':').append(offset)
        return sb.toString()
    }

    /** 元素子节点序（引用语义；与解析器 `children.filter { !it.isText }` 同口径）。 */
    private fun elementChildIndex(parent: MarkupElement, child: MarkupElement): Int {
        var i = 0
        for (c in parent.children) {
            if (!c.isText) {
                if (c === child) return i
                i++
            }
        }
        return -1
    }

    /** 文本子节点序（与解析器 `children.filter { it.isText }` 同口径）。 */
    private fun textChildIndex(parent: MarkupElement, child: MarkupElement): Int {
        var i = 0
        for (c in parent.children) {
            if (c.isText) {
                if (c === child) return i
                i++
            }
        }
        return -1
    }
}
