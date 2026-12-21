package orilumn.reader.data.epub

/**
 * EPUB CFI 的纯字符串解析（可行性分析 §2.3、§5 P4-2）。
 *
 * 基准与步数规则照本机查看器源码实证（`/opt/calibre/resources/viewer.js` 的
 * `encode` / `decode` / `node_at_index`）：
 * - **基准是文档节点**：路径从 document 起算、含 html 步（典型 `/2/4/2/1:0` =
 *   document → html → body → 首元素 → 首文本节点）。文档 §2.3「以 body 为起点」的说法
 *   来自合成测试数据，与查看器实际行为不符——两种基准都由引擎层试走 + 摘录校验兜住；
 * - **步数规则**：偶数步 = 元素子节点（0 基下标 = 步/2 − 1）；奇数步 = 文本节点
 *   （0 基下标 = (步−1)/2）。空白文本节点也计数，查看器不跳过；
 * - 末步带 `:offset`（文本节点内偏移）；
 * - 步值可带谓词括号 `[...]`（查看器不写、第三方可能写）；谓词不影响计数，整体跳过——
 *   括号必须闭合，偏移冒号只在谓词闭合之后才认（谓词内的冒号不是偏移分隔符，审查 §7.1-3）。
 *
 * 本层只解字符串、给步列与偏移；落在盒树哪个节点属排版层（引擎）的事，
 * 定不住由调用方退摘录兜底（宁可不定位也不错位）。
 *
 * 属于数据层：纯字符串逻辑，不碰树、不碰排版。
 */

/** 一条解析后的 CFI：步列（原样步值）+ 末尾偏移。 */
data class ParsedCfi(
    /** 原样步值：偶数 = 元素子节点（下标 = 步/2 − 1），奇数 = 文本节点（下标 = (步−1)/2）。 */
    val steps: List<Int>,
    /** 末尾偏移；未写偏移按 0。 */
    val offset: Int,
)

/**
 * 解析一条 CFI 串；形状不对回 null（宁可不定位也不错位）。
 * 接受两种形态：裸 `/2/4/2/1:0` 与带壳 `epubcfi(/2/4/2/1:0)`。
 * 范围形（`start!end`）不认：高亮的起止各存一条，范围只出现在书签里。
 */
fun parseEpubCfi(text: String?): ParsedCfi? {
    if (text == null) return null
    var s = text.trim()
    if (s.startsWith("epubcfi(")) {
        if (!s.endsWith(")")) return null
        s = s.substring("epubcfi(".length, s.length - 1).trim()
    }
    if (!s.startsWith("/")) return null
    if (s.contains('!')) return null // 范围形不认
    val parts = s.split('/').drop(1) // 首段必为空（以 / 起）
    if (parts.isEmpty()) return null
    val steps = ArrayList<Int>(parts.size)
    var offset = 0
    for ((index, part) in parts.withIndex()) {
        val isLast = index == parts.lastIndex
        // 谓词括号先处理：出现 '[' 必须闭合（未闭合的畸形串拒收）；偏移冒号只在谓词
        // 闭合之后才认——谓词内的冒号（如 [epub:type=note]）不是偏移分隔符（审查 §7.1-3）。
        val bracket = part.indexOf('[')
        val close = if (bracket >= 0) part.indexOf(']', bracket) else -1
        if (bracket >= 0 && close < 0) return null
        val numPart = if (bracket >= 0) part.substring(0, bracket) else part
        // 带谓词时步号区必须是纯数字（"4:6[foo]" 这类畸形拒收）。
        if (bracket >= 0 && numPart.indexOf(':') >= 0) return null
        val colonRegion = if (close >= 0) part.substring(close + 1) else numPart
        val colon = colonRegion.indexOf(':')
        val head = if (close >= 0 || colon < 0) numPart else numPart.substring(0, colon)
        if (colon >= 0) {
            if (!isLast) return null // 偏移只能在末步
            val tail = colonRegion.substring(colon + 1)
            offset = if (tail.isEmpty()) 0 else tail.toIntOrNull() ?: return null
            if (offset < 0) return null
        }
        val step = head.toIntOrNull() ?: return null
        if (step < 1) return null
        steps += step
    }
    if (steps.isEmpty()) return null
    return ParsedCfi(steps, offset)
}