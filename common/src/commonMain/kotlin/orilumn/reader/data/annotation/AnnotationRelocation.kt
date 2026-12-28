package orilumn.reader.data.annotation

import orilumn.reader.data.epub.ANNOTATION_CONTEXT_LENGTH

/**
 * 读章懒校验的重定位（可行性分析 §3.2.1）：摘录与当前区间对不上时，在可见章文本上
 * 把笔记重新定位回去——**纯逻辑**，只碰字符串，不碰数据库、不碰排版。
 *
 * 步骤（§3.2.1 重定位流程）：
 * 1. `quote` 在可见章文本（已剔除接缝空白）里精确查找；
 * 2. 唯一命中 → 直接采用；
 * 3. 多处命中且前后文缺失 → 按「离原偏移最近」取（原偏移只当提示，§3.2.1）；
 * 4. 多处命中且有前后文 → 按 prefix/suffix 上下文相似度 + 邻近度综合打分，
 *    取最高者；最高分达阈值 → 采用，否则 → **位置待确认**
 *    （保留批注内容、原文摘录与旧锚点，不擅自移动、不删除）。
 *
 * quote 与旧附件里的 prefix / suffix 按摘录口径保存（见 [ANNOTATION_CONTEXT_LENGTH]），
 * 这里直接精确查找，不再归一化；命中偏移回原书坐标由调用方按接缝偏移映射。
 * 近似匹配（摘录本身被改了几个字）按规格明示后补，本步不做。
 *
 * 章节归属（chapterHref + 内容相似度配对）不在本函数：调用方把候选章的可见文本
 * 传进来（entry 的章序号只当提示），找不到对应章时调用方应直接判「待确认」。
 * 宁可不定位也不错位：阈值以下一律待确认。
 *
 * 属于数据层：P4 读 Calibre 批注的 quote 兜底也复用这里的同一把尺。
 */

/** 重定位结果。 */
sealed interface AnnotationRelocation {
    /** 定位成功：传入文本上的新区间 [charStart, charEnd)。 */
    data class Located(val charStart: Int, val charEnd: Int) : AnnotationRelocation

    /** 位置待确认：找不到或置信不足；保留旧锚点与内容，界面提示用户手动指定。 */
    data object NeedsVerification : AnnotationRelocation
}

/**
 * 在候选章文本上重定位一条笔记。
 *
 * @param chapterText 候选章的可见文本（与偏移同一把尺；entry 的章序号只是提示）。
 * @param quote 创建当时的原文摘录（精确查找目标；空 → 无法定位，待确认）。
 * @param prefix / suffix 旧附件里的摘录前后文（多处命中时消歧用）。
 * @param originalStart / originalEnd 原书偏移（只当提示：多处命中取最近者，不是定位依据）。
 */
fun relocateAnnotation(
    chapterText: String,
    quote: String?,
    prefix: String?,
    suffix: String?,
    originalStart: Int,
    originalEnd: Int,
): AnnotationRelocation {
    if (quote.isNullOrEmpty()) return AnnotationRelocation.NeedsVerification
    val hits = occurrencesOf(chapterText, quote)
    if (hits.isEmpty()) return AnnotationRelocation.NeedsVerification
    if (hits.size == 1) {
        val start = hits[0]
        return AnnotationRelocation.Located(start, start + quote.length)
    }
    val hasContext = !prefix.isNullOrEmpty() || !suffix.isNullOrEmpty()
    if (!hasContext) {
        // 无前后文证据：原偏移当提示，取最近命中（§3.2.1「多处命中时取最近」）。
        val nearest = hits.minByOrNull { kotlin.math.abs(it - originalStart) }!!
        return AnnotationRelocation.Located(nearest, nearest + quote.length)
    }
    var best = hits[0]
    var bestScore = Double.NEGATIVE_INFINITY
    for (start in hits) {
        val score = hitScore(chapterText, start, quote.length, prefix, suffix, originalStart)
        if (score > bestScore) {
            bestScore = score
            best = start
        }
    }
    return if (bestScore >= RELOCATION_MIN_SCORE) {
        AnnotationRelocation.Located(best, best + quote.length)
    } else {
        AnnotationRelocation.NeedsVerification
    }
}

/**
 * 单个命中的综合分（0..3）：前文相似 + 后文相似 + 邻近度。
 * 上下文按写侧同档窗口（[ANNOTATION_CONTEXT_LENGTH]）截取，且只与**紧邻命中点**
 * 的那一段比（前文取窗口尾部、后文取窗口头部）——保存的前后文本就是紧贴摘录的，
 * 窗口更长时整段比会把满分稀释掉。
 */
private fun hitScore(
    chapterText: String,
    start: Int,
    quoteLength: Int,
    prefix: String?,
    suffix: String?,
    originalStart: Int,
): Double {
    val end = start + quoteLength
    val beforeWindow = chapterText.substring(maxOf(0, start - ANNOTATION_CONTEXT_LENGTH), start)
    val afterWindow = chapterText.substring(end, minOf(chapterText.length, end + ANNOTATION_CONTEXT_LENGTH))
    val prefixSim = contextSimilarity(prefix, tailOf(beforeWindow, prefix))
    val suffixSim = contextSimilarity(suffix, headOf(afterWindow, suffix))
    val distance = kotlin.math.abs(start - originalStart).toDouble()
    val proximity = 1.0 / (1.0 + distance / RELOCATION_PROXIMITY_RADIUS)
    return prefixSim + suffixSim + proximity
}

/** 取 [s] 末尾与 [ref] 等长的一段（前文与命中点紧邻的部分）。 */
private fun tailOf(s: String, ref: String?): String =
    if (ref == null) s else s.substring(maxOf(0, s.length - ref.length))

/** 取 [s] 开头与 [ref] 等长的一段（后文与命中点紧邻的部分）。 */
private fun headOf(s: String, ref: String?): String =
    if (ref == null) s else s.substring(0, minOf(s.length, ref.length))

/**
 * 上下文相似度（0..1）：最长公共子序列长度 / 两者较长边。
 * 任一侧为空 → 0（没有证据；两侧都空也不送分，消歧靠邻近度）。
 */
private fun contextSimilarity(a: String?, b: String?): Double {
    if (a.isNullOrEmpty() || b.isNullOrEmpty()) return 0.0
    val lcs = longestCommonSubsequenceLength(a, b)
    return lcs.toDouble() / maxOf(a.length, b.length)
}

/** LCS 长度（滚动两行 DP；上下文最长 40 字，成本可忽略）。 */
private fun longestCommonSubsequenceLength(a: String, b: String): Int {
    var prev = IntArray(b.length + 1)
    var curr = IntArray(b.length + 1)
    for (i in 1..a.length) {
        for (j in 1..b.length) {
            curr[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else maxOf(prev[j], curr[j - 1])
        }
        val swap = prev
        prev = curr
        curr = swap
    }
    return prev[b.length]
}

/** 全部出现位置（升序；允许重叠命中——摘录自身重复时也算两处证据）。 */
private fun occurrencesOf(text: String, quote: String): List<Int> {
    val out = ArrayList<Int>()
    var from = 0
    while (true) {
        val idx = text.indexOf(quote, from)
        if (idx < 0) return out
        out += idx
        from = idx + 1
    }
}

/** 综合分阈值（0..3 分制）：低于它视为置信不足，宁可不定位也不错位。 */
private const val RELOCATION_MIN_SCORE = 1.0

/** 邻近度衰减半径（字符）：离原偏移越远，邻近分越低。 */
private const val RELOCATION_PROXIMITY_RADIUS = 100.0