package orilumn.reader.engine.laying

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [CodeIdentifierBreakSource] 的逐位置锁：四级优先级（分隔符 > 驼峰 > 英文数字交界 > R1 兜底）。
 *
 * 位置语义：[BreakOpportunitySet] 的位置 `i` 指 `text[i-1]` 与 `text[i]` 之间，即「在 `text[i-1]` 后断」。
 */
class CodeIdentifierBreakSourceTest {

    private fun marked(text: String): List<Int> = markedWith(text, CodeIdentifierBreakSource)

    /** 生产 codeSources() 的最小复刻：代码禁则（否决簇中间）+ 本 source（标簇末）。 */
    private fun markedInCodeContext(text: String): List<Int> =
        markedWith(text, CodeKinsokuBreakSource, CodeIdentifierBreakSource)

    private fun markedWith(text: String, vararg sources: BreakOpportunitySource): List<Int> {
        val set = BreakOpportunitySet.of(text, sources.toList())
        return (1 until text.length).filter { set.opportunityAt(it) }
    }

    @Test
    fun `breaks after separators but never after a leading one`() {
        assertEquals(listOf(2), marked("a_b"))
        assertEquals(listOf(2), marked("a.b"))
        assertEquals(listOf(2), marked("a/b"))
        assertEquals(listOf(2), marked("a\\b"))
        assertEquals(listOf(2), marked("a-b"))
        assertEquals(listOf(2), marked("a,b"))
        // 首字符除外：串首的 "." 后面不能断。
        assertEquals(emptyList<Int>(), marked(".foo"))
        assertEquals(emptyList<Int>(), marked("_foo"))
    }

    @Test
    fun `consecutive punctuation breaks only after the last one`() {
        assertEquals(listOf(4), marked("a///b"))
        assertEquals(listOf(5), marked("a./-_b"))
        assertEquals(listOf(3), marked("a--b"))
        assertEquals(listOf(3), marked("a::b"))
    }

    @Test
    fun `multi char operators are never broken in the middle`() {
        assertEquals(listOf(3), marked("x->y"))
        assertEquals(listOf(3), marked("a?:b"))
        assertEquals(listOf(3), marked("a??b"))
        assertEquals(listOf(4), marked("a==>b"))
        assertEquals(listOf(3), marked("a&&b"))
        assertEquals(listOf(3), marked("a||b"))
        assertEquals(listOf(3), marked("a?.b"))
    }

    @Test
    fun `kinsoku veto inside punctuation cluster applies in code context too`() {
        // `-` 在 breakAfter 表里，单靠本 source 不标还不够：禁则单源必须否决簇中间。
        assertEquals(listOf(3), markedInCodeContext("x->y"))
        assertEquals(listOf(3), markedInCodeContext("a?:b"))
        assertEquals(listOf(4), markedInCodeContext("a///b"))
        // 单个 `-` 后照旧可断（不是连续标点簇）。
        assertEquals(listOf(2), markedInCodeContext("a-b"))
    }

    @Test
    fun `camel case boundaries win over letter digit boundaries`() {
        assertEquals(listOf(5, 11), marked("parseConfigFile"))
        // 已有分隔符时不再启用驼峰/英文数字级。
        assertEquals(listOf(4), marked("foo_bar123"))
    }

    @Test
    fun `letter digit boundaries are marked in both directions`() {
        assertEquals(listOf(3, 6), marked("abc123def"))
        assertEquals(listOf(3), marked("123abc"))
        assertEquals(listOf(2), marked("ID2026"))
    }

    @Test
    fun `pure alphanumeric run leaves the hard break to R1 core`() {
        assertEquals(emptyList<Int>(), marked("abcdefghijklmnop"))
        assertEquals(emptyList<Int>(), marked("1234567890123456"))
    }

    @Test
    fun `rules apply per whitespace separated run`() {
        assertEquals(listOf(2, 6), marked("a_b cd123"))
        assertEquals(emptyList<Int>(), marked("plain text"))
    }
}
