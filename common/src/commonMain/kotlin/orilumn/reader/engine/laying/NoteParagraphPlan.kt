package orilumn.reader.engine.laying

import kotlin.math.roundToInt

/**
 * 多行嵌入批注的**段落距离计划**（`docs/批注嵌入段落-实施方案.md` §8.5）。
 *
 * ## 只认多行批注
 *
 * 仅当合成段（`synthetic`，即嵌入批注）文字含 `\n` 时才建计划；单行批注恒空计划，
 * 断行与绘制逐字节不变。
 *
 * ## 三处距离的来源
 *
 * 换算值已在 `noteComputedStyle` 落进合成样式（`textIndentPx` / `margin.top` 按锚点叶
 * 已解析值 ×（批注字号 ÷ 叶字号）），本计划只从**同一份段表**把它们翻译成叶坐标：
 * - **段首缩进**：每个 `\n` 后的段首偏移（落在段内）→ 该合成样式的 `textIndentPx`；
 *   段落在叶首（偏移 0）时首行也按换算值（断行侧另加行内盒左内缩）。
 * - **纯批注行高**：行区间整个落在多行合成段内时，行高 = `fontPx × lineHeightRatio`
 *   （相对倍率；书写绝对 px 行高已在级联归一成倍率，同式即按比例换算）。
 *   含正文的行不降（strut 仍按正文）。
 * - **段间距**：行首前一字是段内 `\n` 时，前一行高加该合成样式的 `margin.top` 换算值
 *   （段间距离；尾 `\n` 不算——下一行是正文，不加）。
 *
 * 断行出口（`breakLeafLines` / `breakWrappedLines`）与绘制侧共用本计划 ⇒ 量画同源。
 */
class NoteParagraphSegment(
    val start: Int,
    val endExclusive: Int,
    val fontPx: Float,
    val lineHeightRatio: Float,
    val indentPx: Float,
    val gapPx: Int,
    /** 段内换行偏移（叶坐标，`\n` 本身的位置）；只含“下一段仍在段内”的换行。 */
    val newlineOffsets: List<Int>,
    /** 段首本身就是行首（叶首，或前一段以 `\n` 结尾）——首行也按换算缩进。 */
    val startsAtLineStart: Boolean = false,
)

class NoteParagraphPlan(
    val segments: List<NoteParagraphSegment>,
) {
    val isEmpty: Boolean get() = segments.isEmpty()

    /** 段首偏移 → 缩进（叶坐标；含叶首偏移 0 的多行段）。 */
    fun indents(): Map<Int, Float> {
        val out = LinkedHashMap<Int, Float>()
        for (seg in segments) {
            if (seg.startsAtLineStart) out[seg.start] = seg.indentPx
            for (nl in seg.newlineOffsets) {
                val next = nl + 1
                if (next < seg.endExclusive) out[next] = seg.indentPx
            }
        }
        return out
    }

    /** 行区间整个落在某多行合成段内时的行高；否则 null（按正文行高）。 */
    fun pureHeightFor(range: IntRange): Int? {
        for (seg in segments) {
            if (seg.start <= range.first && range.last < seg.endExclusive) {
                return lineHeightPx(seg.fontPx, seg.lineHeightRatio)
            }
        }
        return null
    }

    /** 行首偏移前一字是段内换行时的段间距离（加到前一行高）；否则 0。 */
    fun gapBefore(first: Int): Int {
        if (first <= 0) return 0
        for (seg in segments) {
            if (seg.newlineOffsets.contains(first - 1)) return seg.gapPx
        }
        return 0
    }

    companion object {
        fun fromSegments(segments: List<StyledSegment>): NoteParagraphPlan {
            val out = ArrayList<NoteParagraphSegment>()
            var pos = 0
            var prevEndsWithNewline = false
            for (seg in segments) {
                val start = pos
                val end = pos + seg.text.length
                pos = end
                val gs = seg.genStyle
                val prevNewline = prevEndsWithNewline
                prevEndsWithNewline = seg.text.endsWith('\n')
                if (!seg.synthetic || gs == null || '\n' !in seg.text) continue
                val newlines = ArrayList<Int>()
                for (i in seg.text.indices) {
                    if (seg.text[i] == '\n' && start + i + 1 < end) newlines.add(start + i)
                }
                out.add(
                    NoteParagraphSegment(
                        start = start,
                        endExclusive = end,
                        fontPx = gs.fontSizePx,
                        lineHeightRatio = gs.lineHeightRatio,
                        indentPx = gs.textIndentPx,
                        gapPx = gs.margin.top.roundToInt().coerceAtLeast(0),
                        newlineOffsets = newlines,
                        startsAtLineStart = start == 0 || prevNewline,
                    ),
                )
            }
            return NoteParagraphPlan(out)
        }
    }
}

/**
 * 逐行缩进表（与断行结果同长同序，供绘制侧右移；断行侧已按同一计划减宽）。
 * 首行：计划有换算缩进时用它、否则用叶缩进，均加行内盒左内缩折入值；
 * 其余行：行首偏移在计划表里才有缩进，否则 0。
 */
fun lineIndentsFor(broken: List<BrokenLine>, plan: NoteParagraphPlan, firstLineIndentPx: Float, leadInset: Float): List<Float> {
    val indents = plan.indents()
    return broken.mapIndexed { i, line ->
        if (i == 0) (indents[0] ?: firstLineIndentPx) + leadInset
        else indents[line.range.first] ?: 0f
    }
}

/** 按 [plan] 调整断行结果：纯批注行降高、段间加距（只抬前行，不改区间）。 */
fun adjustNoteParagraphHeights(lines: List<BrokenLine>, plan: NoteParagraphPlan): List<BrokenLine> {
    if (plan.isEmpty || lines.isEmpty()) return lines
    val out = ArrayList<BrokenLine>(lines.size)
    for (line in lines) {
        val pure = plan.pureHeightFor(line.range)
        out.add(
            if (pure != null) BrokenLine(line.range, pure, line.hyphenAtEnd, line.squeezeRatio)
            else line,
        )
    }
    for (i in 1 until out.size) {
        val gap = plan.gapBefore(out[i].range.first)
        if (gap > 0) {
            val prev = out[i - 1]
            out[i - 1] = BrokenLine(prev.range, (prev.heightPx + gap).coerceAtLeast(1), prev.hyphenAtEnd, prev.squeezeRatio)
        }
    }
    return out
}
