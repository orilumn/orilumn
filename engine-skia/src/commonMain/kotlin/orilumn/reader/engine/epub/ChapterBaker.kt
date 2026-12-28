package orilumn.reader.engine.epub

import orilumn.reader.data.revision.TextRevision

/**
 * 把一章的正文修订直接烘焙进 XHTML 文本节点（导出派生版用）。
 *
 * 偏移空间与阅读器渲染空间一致：按文档顺序拼接所有含非空白字符的文本节点
 * （纯空白文本节点不计入，与排版忽略段间空白的口径一致），修订按
 * `charStart` 降序逐条替换，替换前用 `originalText` 校验原书文字，
 * 对不上就跳过（宁可不烘焙，绝不写错字）。跨文本节点的修订把新文字
 * 放在首节点、尾节点保留后缀、中间节点清空，拼接结果与单节点替换等价。
 *
 * 只动文本节点，`<head>`、属性、标签一律原样；新文字按 XML 文本规则转义。
 */
object ChapterBaker {

    data class Result(val xhtml: String, val applied: Int, val skipped: Int)

    fun bake(xhtml: String, revisions: List<TextRevision>): Result {
        if (revisions.isEmpty()) return Result(xhtml, 0, 0)

        // 切出文本节点：(起始下标, 结束下标, 解码后文字)
        val segments = ArrayList<Triple<Int, Int, String>>()
        var i = 0
        var inHead = false
        while (i < xhtml.length) {
            val lt = xhtml.indexOf('<', i)
            if (lt < 0) break
            if (lt > i && !inHead) segments += Triple(i, lt, decodeEntities(xhtml.substring(i, lt)))
            val gt = xhtml.indexOf('>', lt)
            if (gt < 0) break
            val tag = xhtml.substring(lt + 1, gt).trimStart()
            when {
                tag.startsWith("head", ignoreCase = true) && !tag.startsWith("/", ignoreCase = true) -> inHead = true
                tag.startsWith("/head", ignoreCase = true) -> inHead = false
            }
            i = gt + 1
        }
        if (segments.isEmpty()) return Result(xhtml, 0, revisions.size)

        // 纯空白节点不计入偏移空间；其余节点按文档序拼成原书正文。
        val plain = StringBuilder()
        val plainStart = IntArray(segments.size) { -1 }
        val plainEnd = IntArray(segments.size) { -1 }
        for ((idx, seg) in segments.withIndex()) {
            if (seg.third.isBlank()) continue
            plainStart[idx] = plain.length
            plain.append(seg.third)
            plainEnd[idx] = plain.length
        }
        val plainText = plain.toString()

        var applied = 0
        var skipped = 0
        val mutable = segments.toMutableList()
        for (rev in revisions.sortedByDescending { it.charStart }) {
            if (rev.charStart < 0 || rev.charEnd > plainText.length || rev.charEnd < rev.charStart) {
                skipped++; continue
            }
            if (rev.originalText.isNotEmpty() &&
                plainText.substring(rev.charStart, rev.charEnd) != rev.originalText
            ) {
                skipped++; continue
            }
            // 定位覆盖到的节点（纯空白节点不在偏移空间里，跳过）。
            val touched = (0 until segments.size).filter {
                plainStart[it] >= 0 && plainEnd[it] > rev.charStart && plainStart[it] < rev.charEnd
            }
            if (touched.isEmpty() && rev.charStart < rev.charEnd) { skipped++; continue }
            if (touched.isEmpty()) {
                // 纯插入：插到包含该偏移的节点末尾（偏移在文末时插到最后一个节点）。
                val host = (0 until segments.size).lastOrNull { plainStart[it] >= 0 && plainEnd[it] >= rev.charStart }
                    ?: (0 until segments.size).lastOrNull { plainStart[it] >= 0 }
                if (host == null) { skipped++; continue }
                val seg = mutable[host]
                mutable[host] = Triple(seg.first, seg.second, seg.third + rev.text)
                applied++
                continue
            }
            val first = touched.first()
            val last = touched.last()
            val fSeg = mutable[first]
            val prefix = fSeg.third.substring(0, (rev.charStart - plainStart[first]).coerceIn(0, fSeg.third.length))
            val lSeg = mutable[last]
            val suffix = lSeg.third.substring((rev.charEnd - plainStart[last]).coerceIn(0, lSeg.third.length))
            if (last == first) {
                mutable[first] = Triple(fSeg.first, fSeg.second, prefix + rev.text + suffix)
            } else {
                mutable[first] = Triple(fSeg.first, fSeg.second, prefix + rev.text)
                for (mid in touched.drop(1).dropLast(1)) {
                    val mSeg = mutable[mid]
                    mutable[mid] = Triple(mSeg.first, mSeg.second, "")
                }
                mutable[last] = Triple(lSeg.first, lSeg.second, suffix)
            }
            applied++
        }

        val out = StringBuilder(xhtml.length + 16)
        var cursor = 0
        for (seg in mutable) {
            out.append(xhtml, cursor, seg.first)
            out.append(encodeEntities(seg.third))
            cursor = seg.second
        }
        out.append(xhtml, cursor, xhtml.length)
        return Result(out.toString(), applied, skipped)
    }

    private fun decodeEntities(s: String): String {
        if (!s.contains('&')) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] != '&') { out.append(s[i]); i++; continue }
            val semi = s.indexOf(';', i)
            if (semi < 0 || semi - i > 10) { out.append(s[i]); i++; continue }
            val ent = s.substring(i + 1, semi)
            val decoded = when (ent) {
                "amp" -> "&"; "lt" -> "<"; "gt" -> ">"
                "quot" -> "\""; "apos" -> "'"
                else -> if (ent.startsWith("#x") || ent.startsWith("#X")) {
                    ent.substring(2).toIntOrNull(16)?.toChar()
                } else if (ent.startsWith("#")) {
                    ent.substring(1).toIntOrNull()?.toChar()
                } else null
            }
            if (decoded == null) { out.append(s[i]); i++ } else { out.append(decoded); i = semi + 1 }
        }
        return out.toString()
    }

    private fun encodeEntities(s: String): String {
        if (!s.any { it == '&' || it == '<' || it == '>' }) return s
        val out = StringBuilder(s.length)
        for (c in s) when (c) {
            '&' -> out.append("&amp;")
            '<' -> out.append("&lt;")
            '>' -> out.append("&gt;")
            else -> out.append(c)
        }
        return out.toString()
    }
}
