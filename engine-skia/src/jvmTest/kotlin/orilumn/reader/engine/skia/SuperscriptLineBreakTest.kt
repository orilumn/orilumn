package orilumn.reader.engine.skia

import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.css.VerticalAlign
import orilumn.reader.engine.laying.BaselineShift
import orilumn.reader.engine.laying.isSuperscript
import orilumn.reader.engine.laying.shiftEm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上标断行禁则：上标不得落在下一行开头（必须跟着它前面的正文一字换行）。
 */
class SuperscriptLineBreakTest {

    private val fam = listOf("Georgia", "STSong", "serif")
    private val size = 20f
    private val lh = 1.5f

    private fun lines(text: String, w: Int, shifts: List<BaselineShift>) =
        InhouseParagraphBreaker(0f).breakLines(
            text, size, lh, w, TextAlign.LEFT, "p", fam, 400, false,
            false, 0f, emptyList(), shifts,
        )

    @Test
    fun `shift classification only treats super as superscript`() {
        assertTrue(BaselineShift(0, 1, VerticalAlign.SUPER.shiftEm()).isSuperscript())
        assertFalse(BaselineShift(0, 1, VerticalAlign.SUB.shiftEm()).isSuperscript())
        assertFalse(BaselineShift(0, 1, VerticalAlign.MIDDLE.shiftEm()).isSuperscript())
        assertFalse(BaselineShift(0, 1, VerticalAlign.TOP.shiftEm()).isSuperscript())
    }

    @Test
    fun `CJK superscript never starts a line`() {
        val text = "一二三四五六七八九十1"
        val shift = listOf(BaselineShift(10, 11, VerticalAlign.SUPER.shiftEm()))
        var wouldBreakBefore = false
        for (w in 40..240 step 5) {
            val plain = lines(text, w, emptyList())
            if (plain.drop(1).any { it.range.first == 10 }) wouldBreakBefore = true
            val shifted = lines(text, w, shift)
            assertTrue(
                "版心 $w 上标落到了行首：${shifted.map { it.range }}",
                shifted.drop(1).none { it.range.first == 10 },
            )
            // 断行区间仍首尾相接、不丢不重。
            var cursor = 0
            for (l in shifted) {
                assertEquals("版心 $w 行区间衔接", cursor, l.range.first)
                cursor = l.range.last + 1
            }
            assertEquals("版心 $w 不得丢字符", text.length, cursor)
        }
        assertTrue("探针应覆盖至少一个原本会把上标甩到行首的版心", wouldBreakBefore)
    }

    @Test
    fun `Latin R1 fallback carries preceding character with superscript`() {
        val text = "aaaaaaaaaa1"
        val shift = listOf(BaselineShift(10, 11, VerticalAlign.SUPER.shiftEm()))
        var wouldBreakBefore = false
        for (w in 40..320 step 5) {
            val plain = lines(text, w, emptyList())
            if (plain.drop(1).any { it.range.first == 10 }) wouldBreakBefore = true
            val shifted = lines(text, w, shift)
            assertTrue(
                "版心 $w 上标落到了行首：${shifted.map { it.range }}",
                shifted.drop(1).none { it.range.first == 10 },
            )
        }
        assertTrue("探针应覆盖至少一个原本会把上标甩到行首的版心", wouldBreakBefore)
    }

    @Test
    fun `consecutive superscript run sticks together and to preceding character`() {
        val text = "一二三12"
        val shift = listOf(BaselineShift(3, 5, VerticalAlign.SUPER.shiftEm()))
        for (w in 40..120 step 5) {
            val ls = lines(text, w, shift)
            assertTrue(
                "版心 $w 上标落到了行首：${ls.map { it.range }}",
                ls.drop(1).none { it.range.first in 3..4 },
            )
        }
    }

    @Test
    fun `subscript does not change line breaks`() {
        val text = "一二三四五六七八九十1"
        val sub = listOf(BaselineShift(10, 11, VerticalAlign.SUB.shiftEm()))
        var subCanStartLine = false
        for (w in 40..240 step 5) {
            val plain = lines(text, w, emptyList())
            val shifted = lines(text, w, sub)
            assertEquals("版心 $w 下标不应改变断行", plain.map { it.range }, shifted.map { it.range })
            if (shifted.drop(1).any { it.range.first == 10 }) subCanStartLine = true
        }
        assertTrue("对照探针：下标不在禁则范围内，应仍可落行首", subCanStartLine)
    }
}
