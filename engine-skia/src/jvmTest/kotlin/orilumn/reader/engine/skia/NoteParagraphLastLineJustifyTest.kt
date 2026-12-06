package orilumn.reader.engine.skia

import orilumn.reader.engine.css.TextAlign
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * **段落末行与强制换行行都不拉伸**（真机：批注正文第一段第二行明明是段落末行，只因为
 * 下面又写了一段，就被两端对齐莫名拉开字距）。
 *
 * 根因：末行判据只看 `range.last` 是否到**整个叶文本末尾**。批注多段正文用 `\n` 拼接在一份
 * 文本里 ⇒ 除最后一段外，每段末行都被当作「段中行」；正文里 `<br>` / `white-space: pre`
 * 分行的段落（版权页那种一行一条）同理。
 *
 * 判据现在是全仓唯一实现 [isLastLineOf]，落墨、点按命中、簇位轨补右缘三处同源。
 * 这条锁同时管住两半：段落末行**不**拉伸，段中行**仍**拉伸（别把两端对齐整体关掉）。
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
    fun `批注多段文字里，前面各段的末行不拉伸，段中行仍两端对齐`() {
        // 两段，段间 `\n`。第一段折成三行（第二、三行是段中行与段末行），第二段一行。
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

        var sawStretchedInnerLine = false
        draw.lines.forEachIndexed { idx, line ->
            if (paragraphLast[idx]) {
                assertTrue("段落末行不得拉伸：${line.range}", gapIsNatural(line))
            } else if (!gapIsNatural(line)) {
                sawStretchedInnerLine = true
            }
        }
        assertTrue("段中行必须仍被两端对齐拉开（锁住修复没有把对齐关掉）", sawStretchedInnerLine)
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
