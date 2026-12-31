package orilumn.reader.ui.reader

/**
 * 审阅空间文字里**痕迹字符**的剥离工具（用户层：只负责把排版字符还原成读者读的文字）。
 *
 * 痕迹是审阅视图专有的**普通排版字符**，有两类（见 `ChapterRevisionMap.reviewMarkOffsets`）：
 * - 段界痕迹 ¶：被删掉的段界在合并段中间、新插的段界在上一行末尾（`BREAK_MARK_CHAR`）；
 * - 格式痕迹：字一个没改、只改了标记时，被删 / 新写的标记按普通字符排在段首（`## ` / `**` …）。
 *
 * 分页、选区、标注偏移都要算它们，所以 [ReaderHost.textOf] 原样带着返回。凡是读者要**看**
 * 或**带走**的文字（摘录、复制、修改卡初值）都得按本类摘掉，并把偏移一起回缩，
 * 免得痕迹漏进剪贴板、书签与正文。
 *
 * 层的边界：这里不碰排版、不改偏移的可信度，只是一次纯文本投影；
 * 排版空间（分页表、选区、装饰）永远用 [ReaderHost.textOf] 的原样文字。
 */
internal class ReviewBreakText(private val marks: IntArray) {

    /** 审阅空间偏移 → 去掉痕迹后的偏移（落在 ¶ 上时取它在投影里的位置）。 */
    fun plain(offset: Int): Int {
        if (marks.isEmpty() || offset <= 0) return offset
        var n = 0
        for (m in marks) {
            if (m < offset) n++ else break
        }
        return offset - n
    }

    /** 整章文字去掉痕迹（偏移口径随之变成 [plain]）。 */
    fun plainChapterText(text: String): String {
        if (marks.isEmpty()) return text
        val out = StringBuilder(text.length)
        var from = 0
        for (m in marks) {
            if (m >= text.length) break
            if (m < from) continue
            out.append(text, from, m)
            from = m + 1
        }
        out.append(text, from, text.length)
        return out.toString()
    }

    /** 块尾表跟着换到投影口径（`ends.last()` 仍是章尾，因此仍是去痕迹后的元数）。 */
    fun plainBlockEnds(ends: IntArray?): IntArray? {
        if (ends == null || ends.isEmpty() || marks.isEmpty()) return ends
        return IntArray(ends.size) { plain(ends[it]) }
    }

    /** 审阅空间 [start, endExclusive) 这段文字（不含痕迹）；块间不加换行，与 `textOf` 同口径。 */
    fun slice(text: String, start: Int, endExclusive: Int): String {
        val s = start.coerceIn(0, text.length)
        val e = endExclusive.coerceIn(s, text.length)
        if (marks.isEmpty()) return text.substring(s, e)
        val out = StringBuilder(e - s)
        var from = s
        for (m in marks) {
            if (m < from) continue
            if (m >= e) break
            out.append(text, from, m)
            from = m + 1
        }
        out.append(text, from, e)
        return out.toString()
    }

    companion object {
        val NONE = ReviewBreakText(IntArray(0))
    }
}

/**
 * 本章的痕迹剥离器：审阅痕迹（¶ / 格式标记）与嵌入批注字符一起摘掉，接缝零宽空白不动。
 *
 * 正文修改卡用它（卡里放的是书里的字，嵌入批注是读者印记，不是书的内容）；复制 / 摘录走
 * 更宽的 [plainTextOf]（连接缝空白也摘）。无痕迹、无嵌入批注时等价于 [ReviewBreakText.NONE]。
 */
internal fun ReaderHost.reviewBreakText(chapter: Int): ReviewBreakText {
    val a = reviewBreakOffsets(chapter)
    val c = noteEmbedOffsets(chapter)
    if (c.isEmpty()) return if (a.isEmpty()) ReviewBreakText.NONE else ReviewBreakText(a)
    if (a.isEmpty()) return ReviewBreakText(c)
    val all = IntArray(a.size + c.size)
    a.copyInto(all, 0)
    c.copyInto(all, a.size)
    all.sort()
    var k = 0
    for (v in all) {
        if (k == 0 || all[k - 1] != v) all[k++] = v
    }
    return ReviewBreakText(if (k == all.size) all else all.copyOf(k))
}

/**
 * 本章「读者读的文字」投影：**审阅痕迹 + 中西接缝上被画成零宽的空白**一起摘掉。
 *
 * 接缝空白在文本模型里还在（下标、标注、进度照常按含空白的原文算，用户口径：原文一个字不动），
 * 只是排版把它画成 0 宽、由混排字距取代。复制、摘录是「带走文字」，必须摘掉，
 * 否则汉字和字母之间会多出一个空格。
 *
 * ⚠ **正文修改卡不用这一口**：那张卡里放的是书里的原文，空格是原文的一部分，
 * 摘掉会让确认时凭空多出一条「删了一个空格」的修改。卡里继续用 [reviewBreakText]。
 */
internal fun ReaderHost.plainTextOf(chapter: Int): ReviewBreakText {
    val a = reviewBreakOffsets(chapter)
    val b = seamSpaceOffsets(chapter)
    val c = noteEmbedOffsets(chapter)
    if (b.isEmpty() && c.isEmpty()) return if (a.isEmpty()) ReviewBreakText.NONE else ReviewBreakText(a)
    if (a.isEmpty() && c.isEmpty()) return ReviewBreakText(b)
    if (a.isEmpty() && b.isEmpty()) return ReviewBreakText(c)
    // 三表各自升序：并成一张后排序去重（同一位置既是 ¶ 又是接缝空白 / 批注时只摘一次）。
    val all = IntArray(a.size + b.size + c.size)
    a.copyInto(all, 0)
    b.copyInto(all, a.size)
    c.copyInto(all, a.size + b.size)
    all.sort()
    var k = 0
    for (v in all) {
        if (k == 0 || all[k - 1] != v) all[k++] = v
    }
    return ReviewBreakText(if (k == all.size) all else all.copyOf(k))
}
