package orilumn.reader.engine.skia

import orilumn.reader.engine.css.FontRun
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.laying.BreakOpportunitySet
import orilumn.reader.engine.laying.EnglishHyphenationSource
import orilumn.reader.engine.laying.KinsokuBreakSource
import orilumn.reader.engine.laying.SoftHyphenBreakSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复合词断行锁（`PowerShell` / 驼峰 / `_`、`-` 连接词）。
 *
 * 用户口径：「`Pow` 后面不能断；单词内部断的要补 `-`」。拆成两层锁：
 *
 * ① 断点层：散文里的 K-L 音节点要过结构边界 —— `PowerShell` 只留 `Power|Shell`（下标 18），
 *    `Pow|er`（下标 16）必须消失；普通单词 `hyphenation` 的音节点逐值不变。
 * ② 断行层：窄版心下遍历一整段宽度，任何一行都不许断在 `Power` 内部；只能整体挪行，
 *    或在 `Power|Shell` 处断并补连字符。
 */
class CompoundWordBreakTest {

    private val fam = listOf("STSong", "serif")
    private val fs = 42.18f
    private val text = "以及 Windows 的 PowerShell 上"
    /** `PowerShell` 的下标区间（含首不含尾）与两个候选断点。 */
    private val wordStart = 13
    private val powBreak = 16     // Pow|er —— 禁止
    private val shellBreak = 18   // Power|Shell —— 允许

    private fun broken(w: Int, tag: String = "p") =
        InhouseParagraphBreaker(0f).breakLines(text, fs, 1.6f, w, TextAlign.LEFT, tag, fam, 400, false, false)

    @Test
    fun `K-L keeps only the structural boundary inside a compound word`() {
        val opp = BreakOpportunitySet.of(
            text, listOf(KinsokuBreakSource, SoftHyphenBreakSource, EnglishHyphenationSource.forLang("en")),
        )
        assertFalse("Pow|er 是词素内部音节点，必须屏蔽", opp.isHyphenAt(powBreak))
        assertTrue("Power|Shell 是词素边界，必须保留", opp.isHyphenAt(shellBreak))

        val simple = "hyphenation"
        val simpleOpp = BreakOpportunitySet.of(
            simple, listOf(KinsokuBreakSource, SoftHyphenBreakSource, EnglishHyphenationSource.forLang("en")),
        )
        assertEquals(
            "单个英文单词的 K-L 断点逐值不变",
            listOf(2, 6),
            (1 until simple.length).filter { simpleOpp.isHyphenAt(it) },
        )
    }

    @Test
    fun `no width may cut PowerShell inside the Power constituent`() {
        var moved = false
        var splitAtBoundary = false
        for (w in 110..400 step 7) {
            val lines = broken(w)
            for (line in lines) {
                if (line.range.isEmpty()) continue
                val end = line.range.last + 1  // BrokenLine.range 是闭区间
                if (end > wordStart && end < shellBreak) {
                    throw AssertionError(
                        "版心 $w 断在 Power 内部（end=$end, hyphen=${line.hyphenAtEnd}）：" +
                            lines.map { "${it.range}→${text.substring(it.range)}" },
                    )
                }
                if (end == shellBreak) splitAtBoundary = true
            }
            // 整词被挪到下一行：下一行从 P 起且一直包含到 Shell（或更远）。
            if (lines.any { it.range.first == wordStart && it.range.last >= wordStart + 9 }) moved = true
            // 不变量：行区间首尾相接，不丢不重（这一条守住「挪词」不是「删词」）。
            var cursor = 0
            for (line in lines) {
                if (line.range.isEmpty()) {
                    cursor++
                    continue
                }
                assertEquals("版心 $w 行区间必须首尾相接", cursor, line.range.first)
                cursor = line.range.first + line.range.count()
            }
            assertEquals("版心 $w 不得丢字符", text.length, cursor)
        }
        assertTrue("窄版心样本里应出现「整个词挪行」", moved)
        assertTrue("窄版心样本里应出现 Power|Shell 边界断词", splitAtBoundary)
    }

    @Test
    fun `a boundary split carries a hyphen and never exceeds the measure`() {
        val measurer = SkiaRunMeasurer()
        for (w in 110..400 step 7) {
            for (line in broken(w)) {
                if (line.range.isEmpty() || !line.hyphenAtEnd) continue
                // 必须与断行侧同源：CJK–Latin 间隙会把分隔空格的宽度吃掉，另起一段量会宽 6~10px，
                // 拿到的是假溢出（本锁第一版就踩过）。
                val adv = measurer.advances(
                    text, fs, 0f, "p", fam, 400, false, false,
                    cjkGaps = orilumn.reader.engine.text.preprocess.CjkLatinSpacing.gaps(
                        text, 0f, emptyList<FontRun>(),
                    ),
                )
                val glyphW = (line.range.first..line.range.last).fold(0f) { acc, k -> acc + adv[k] }
                val hyphenW = measurer.hyphenWidthPx(fs, 0f, "p", fam, 400, false, false, emptyList(), line.range.last)
                assertTrue(
                    "版心 $w 带连字符的行不得溢出（实测 ${glyphW + hyphenW}）",
                    glyphW + hyphenW <= w + 0.01f,
                )
            }
        }
    }
}
