package orilumn.reader.engine.skia

import orilumn.reader.engine.css.TextAlign
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * **批注文字一律左对齐、任何行都不拉伸**（2026-12-10 用户定口）。
 *
 * 批注以前跟着正文走两端对齐：窄框里行尾的 slack 摊进十来条 CJK 字缝，字距被明显撑开，
 * 多段批注的段末行也被拉（2026-12-07 先修过段末行，2026-12-10 干脆整体改左对齐）。
 * 断行器收 `alignment` 但不参与断点（断点纯按宽度算），所以断行结果与改对齐前完全一致，
 * 只有落墨的 x 位变回自然字距。
 *
 * 第二条锁的是全仓唯一的末行判据 [isLastLineOf]——正文的两端对齐还靠它
 * （段落末行、以强制换行结束的行不拉伸），批注虽不再拉伸，判据本身仍须成立。
 */
class NoteParagraphLastLineJustifyTest {

    private val spec = NoteTextSpec(families = emptyList())

    /** 相邻字间距是否等于该字自然 advance（= 没有被拉伸）。 */
    private fun gapIsNatural(line: DrawLine): Boolean {
        val placement = linePlacement(LineAligner(), line, line.range.first, line.range.last + 1)
        if (placement.xs.size < 2) return true
        for (k in 0 until placement.xs.size - 1) {
            if (abs(placement.xs[k + 1] - placement.xs[k] - placement.advs[k]) > 0.01f) return false
        }
        return true
    }

    @Test
    fun `批注多段文字一律左对齐，任何一行都不被拉伸`() {
        // 两段，段间 `\n`。第一段折成多行（含段中行与段末行），第二段一行。
        val text = "第一段第一行写得比较长一些让它折成两行第二行的字不多但是也不少\n第二段只有几个字"
        val draw = NoteTextLayout.drawLines(
            spec, text, fontPx = 40f, lineHeightRatio = 1.5f, widthPx = 460, maxLines = 10,
            inkArgb = 0xFF000000.toInt(),
        )
        assertTrue("第一段应折成多行，实际 ${draw.lines.size} 行", draw.lines.size >= 3)

        // 每行是否是「段落末行」：按 `\n` 划分（跳过行尾悬挂空白，但不跳过 `\n` 本身）。
        val paragraphLast = draw.lines.map { line ->
            var i = line.range.last + 1
            while (i < text.length && text[i] != '\n' && text[i].isWhitespace()) i++
            i >= text.length || text[i] == '\n'
        }
        assertEquals("两段 ⇒ 两个段落末行", 2, paragraphLast.count { it })

        draw.lines.forEachIndexed { idx, line ->
            assertTrue("批注任何一行都不得拉伸（左对齐）：第 ${idx + 1} 行 ${line.range}", gapIsNatural(line))
        }
    }

    @Test
    fun `强制换行（br 与 pre）结束的行算末行，段中行不算`() {
        val text = "第一行\n第二行较长一些"
        fun line(range: IntRange) = DrawLine(
            text = text, range = range, yTop = 0, yBottom = 20,
            alignment = TextAlign.JUSTIFY, fontSizePx = 20f, lineHeightRatio = 1.5f,
            tag = "p", families = listOf("sans-serif"), weight = 400,
            italic = false, monospace = false, letterSpacingEm = 0f, lineWidthPx = 300,
        )
        assertTrue("以 `\\n` 结束的行必须按末行处理（CSS Text：强制换行行不两端对齐）", isLastLineOf(line(0..2), 3))
        assertTrue("文本最后一行是末行", isLastLineOf(line(4..10), 11))
        // 段中行（后面还有字，且不跨 `\n`）绝不能判成末行，否则两端对齐整段失效。
        assertFalse("段中行不是末行", isLastLineOf(line(4..10), 8))
    }
}
