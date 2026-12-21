package orilumn.reader.data.annotation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 组合锚点重定位单测（可行性分析 §3.2.1）：唯一命中、无命中、多处命中
 * （无上下文取最近 / 上下文消歧 / 置信不足待确认）、空摘录、重叠命中。纯逻辑。
 */
class AnnotationRelocationTest {

    private fun located(r: AnnotationRelocation): Pair<Int, Int> {
        assertTrue("期望定位成功，实际 $r", r is AnnotationRelocation.Located)
        val l = r as AnnotationRelocation.Located
        return l.charStart to l.charEnd
    }

    @Test
    fun singleHitIsAccepted() {
        val text = "前文 目标摘录 后文"
        val r = relocateAnnotation(text, "目标摘录", "前文 ", " 后文", 3, 7)
        assertEquals(3 to 7, located(r))
    }

    @Test
    fun emptyQuoteNeedsVerification() {
        assertEquals(AnnotationRelocation.NeedsVerification, relocateAnnotation("任意文本", null, null, null, 0, 3))
        assertEquals(AnnotationRelocation.NeedsVerification, relocateAnnotation("任意文本", "", null, null, 0, 3))
    }

    @Test
    fun noHitNeedsVerification() {
        val r = relocateAnnotation("完全不相干的文本", "目标摘录", "前文", "后文", 0, 4)
        assertEquals(AnnotationRelocation.NeedsVerification, r)
    }

    @Test
    fun emptyChapterTextNeedsVerification() {
        assertEquals(AnnotationRelocation.NeedsVerification, relocateAnnotation("", "摘录", null, null, 0, 2))
    }

    @Test
    fun multipleHitsWithoutContextTakeNearest() {
        // "AA 摘录 BB 中间 CC 摘录 DD"：命中在 3 与 15。
        val text = "AA 摘录 BB 中间 CC 摘录 DD"
        // 原偏移 15 → 取近者 15。
        assertEquals(15 to 17, located(relocateAnnotation(text, "摘录", null, null, 15, 17)))
        // 原偏移 0 → 取近者 3。
        assertEquals(3 to 5, located(relocateAnnotation(text, "摘录", null, null, 0, 2)))
    }

    @Test
    fun overlappingOccurrencesCountAsEvidence() {
        // "aa" 在 "aaa" 里出现两次（重叠）：无上下文、原偏移 2 → 取近者 1。
        assertEquals(1 to 3, located(relocateAnnotation("aaa", "aa", null, null, 2, 4)))
    }

    @Test
    fun unchangedTextRepeatedQuotePicksOriginalPosition() {
        // 文本没变、摘录重复两处：原偏移处上下文全对（3 分），另一处对不上。
        val text = "AAA Q BBB CCC Q DDD"
        val first = text.indexOf("Q") // 4
        val r = relocateAnnotation(text, "Q", text.substring(0, first), text.substring(first + 1, first + 5), first, first + 1)
        assertEquals(first to first + 1, located(r))
    }

    @Test
    fun movedNotePickedByContext() {
        // 摘录出现两处；保存的前后文对应第二处（第一处是后加的干扰项）。
        // 第二处上下文全对（2 分）+ 一段邻近度，压过第一处的「原偏移邻近」+ 错上下文。
        val filler = "m".repeat(120)
        val text = "AAA Q BBB" + filler + "CCC Q DDD"
        val first = text.indexOf("Q") // 4
        val second = text.indexOf("Q", first + 1)
        val r = relocateAnnotation(
            text, "Q",
            prefix = text.substring(second - 4, second), // "CCC "
            suffix = text.substring(second + 1, second + 5), // " DDD"
            originalStart = first, // 旧位置
            originalEnd = first + 1,
        )
        assertEquals(second to second + 1, located(r))
    }

    @Test
    fun lowConfidenceMultipleHitsNeedVerification() {
        // 两处命中、前后文都对不上、离原偏移都远 → 综合分不足 → 待确认（宁可不定位也不错位）。
        val text = "Q" + "f".repeat(292) + "Q" + "g".repeat(100)
        val r = relocateAnnotation(
            text, "Q",
            prefix = "9Z8Y7X", // 哪处附近都没有
            suffix = "1A2B3C",
            originalStart = 150, // 两处之间
            originalEnd = 152,
        )
        assertEquals(AnnotationRelocation.NeedsVerification, r)
    }

    @Test
    fun singleHitFarFromOriginalIsAccepted() {
        // 唯一命中：原偏移只是提示，无歧义时直接采用（哪怕离原位置很远、前后文对不上）。
        val text = "x".repeat(500) + "target" + "x".repeat(10)
        val r = relocateAnnotation(text, "target", "stale-prefix", "stale-suffix", 0, 6)
        assertEquals(500 to 506, located(r))
    }

    @Test
    fun partialContextStillDisambiguates() {
        // 前文只对上的一半（相似度按比例给分，不是一刀切）+ 后文全对 + 原偏移邻近，
        // 压过另一处的「无上下文」。
        val text = "ABCD Q EFGH" + "x".repeat(120) + "IJKL Q MNOP"
        val first = text.indexOf("Q")
        val r = relocateAnnotation(text, "Q", "ABZZ", " EFGH", first, first + 1)
        assertEquals(first to first + 1, located(r))
    }
}