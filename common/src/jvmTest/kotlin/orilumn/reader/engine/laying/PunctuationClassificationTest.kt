package orilumn.reader.engine.laying

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1 字符分类 + P2 纯契约锁（排版层·下，纯逻辑）。
 * 期望值硬编码：若从分类表反推期望，本测试恒真。
 */
class PunctuationClassificationTest {

    @Test
    fun `middle dot code points are distinct`() {
        assertTrue("`·` U+00B7 是中点号", isMiddleDot('·'))
        assertTrue("`・` U+30FB 是中点号", isMiddleDot('・'))
        assertTrue("`·` U+00B7 与 `・` U+30FB 码点不同", '·' != '・')
        assertTrue("`·` 是固定半字宽", isFixedHalfWidthPunctuation('·'))
        assertFalse("`・` 不是固定半字宽（只有 `·` 与 `／`）", isFixedHalfWidthPunctuation('・'))
        assertTrue("`·` 在 noBreakBefore", KinsokuRules.ZH_EN.noBreakBefore.indexOf('·') >= 0)
        assertTrue("`・` 仍在 noBreakBefore", KinsokuRules.ZH_EN.noBreakBefore.indexOf('・') >= 0)
    }

    @Test
    fun `fullwidth slash has both-side bans, ascii slash does not`() {
        assertTrue("`／` U+FF0F 是固定半字宽", isFixedHalfWidthPunctuation('／'))
        assertTrue("`／` 在 noBreakBefore", KinsokuRules.ZH_EN.noBreakBefore.indexOf('／') >= 0)
        assertTrue("`／` 在 noBreakAfter", KinsokuRules.ZH_EN.noBreakAfter.indexOf('／') >= 0)
        assertFalse("`／` 不在 breakAfter", KinsokuRules.ZH_EN.breakAfter.indexOf('／') >= 0)
        assertFalse("ASCII `/` 不是固定半字宽", isFixedHalfWidthPunctuation('/'))
        assertTrue("ASCII `/` 仍在 breakAfter", KinsokuRules.ZH_EN.breakAfter.indexOf('/') >= 0)
        assertFalse("`／` 落行首禁断", isBreakOpportunity("填／", 1))
        assertFalse("`／` 落行尾禁断", isBreakOpportunity("／填", 1))
        assertFalse("`·` 落行首禁断", isBreakOpportunity("填·", 1))
    }

    @Test
    fun `tilde stays untouched`() {
        assertFalse("`～` U+FF5E 不在任何禁则表", KinsokuRules.ZH_EN.noBreakBefore.indexOf('～') >= 0 ||
            KinsokuRules.ZH_EN.noBreakAfter.indexOf('～') >= 0 || KinsokuRules.ZH_EN.breakAfter.indexOf('～') >= 0)
        assertEquals(PunctuationKind.NONE, punctuationKindOf('～'))
    }

    @Test
    fun `kind matrix`() {
        assertEquals(PunctuationKind.OPEN, punctuationKindOf('（'))
        assertEquals(PunctuationKind.CLOSE, punctuationKindOf('）'))
        assertEquals(PunctuationKind.CLOSE, punctuationKindOf('。'))
        assertEquals(PunctuationKind.TWO_EM_SPECIAL, punctuationKindOf('—'))
        assertEquals(PunctuationKind.TWO_EM_SPECIAL, punctuationKindOf('…'))
        assertEquals(PunctuationKind.FIXED_HALF_WIDTH, punctuationKindOf('／'))
        assertEquals(PunctuationKind.ASCII_OR_CODE, punctuationKindOf('/'))
        assertEquals(PunctuationKind.ASCII_OR_CODE, punctuationKindOf('!'))
        assertEquals(PunctuationKind.NONE, punctuationKindOf('中'))
        assertEquals(PunctuationKind.NONE, punctuationKindOf('a'))
        // `‘`/`’` 两侧都粘：单一类别按 OPEN 归类，但两侧谓词都为真
        assertTrue("`‘` 是开标点", isOpenPunctuation('‘'))
        assertTrue("`‘` 也是闭标点", isClosingPunctuation('‘'))
        assertTrue("`。` 是闭标点", isClosingPunctuation('。'))
        assertFalse("`。` 不是开标点", isOpenPunctuation('。'))
    }

    @Test
    fun `question exclamation run counts over the whole text`() {
        val text = "中文！！？！中文"
        assertEquals(0, questionExclamationPrecedingCount(text, 2))
        assertEquals(1, questionExclamationPrecedingCount(text, 3))
        assertEquals(2, questionExclamationPrecedingCount(text, 4))
        assertEquals(3, questionExclamationPrecedingCount(text, 5))
        assertEquals(0, questionExclamationPrecedingCount(text, 0))
        assertTrue("`？` 是叠用成员", isStackableQuestionExclamation('？'))
        assertTrue("`！` 是叠用成员", isStackableQuestionExclamation('！'))
        assertFalse("`。` 不是叠用成员", isStackableQuestionExclamation('。'))
    }

    @Test
    fun `stacked run cap factor keeps first two and zeroes the rest`() {
        assertEquals(1f, stackableQuestionExclamationCapFactor(0))
        assertEquals(1f, stackableQuestionExclamationCapFactor(1))
        assertEquals(0f, stackableQuestionExclamationCapFactor(2))
        assertEquals(0f, stackableQuestionExclamationCapFactor(3))
        assertEquals(0f, stackableQuestionExclamationCapFactor(10))
    }

    @Test
    fun `adjacent punct per-slot target is half the total squeeze`() {
        assertEquals(0.5f, adjacentPairPerSlotEm(1.0f))
        assertEquals(0.25f, adjacentPairPerSlotEm(1.5f))
        assertEquals(0f, adjacentPairPerSlotEm(0f))
        assertEquals(0f, adjacentPairPerSlotEm(2f))
        assertEquals(0f, adjacentPairPerSlotEm(-1f))
    }

    @Test
    fun `adjacent punct only counts fullwidth pairs, not fixed half width or ascii`() {
        assertTrue("全角开括号可参与", isAdjustableFullwidthPunct('（'))
        assertTrue("前引号 `“` 可参与（码点 ≥ U+2000）", isAdjustableFullwidthPunct('“'))
        assertTrue("前单引号 `‘` 可参与（码点 ≥ U+2000）", isAdjustableFullwidthPunct('‘'))
        assertTrue("全角收尾标点可参与", isAdjustableFullwidthPunct('，'))
        assertFalse("固定半字宽 `／` 不参与", isAdjustableFullwidthPunct('／'))
        assertFalse("固定半字宽 `·` 不参与", isAdjustableFullwidthPunct('·'))
        assertFalse("ASCII 开括号不参与", isAdjustableFullwidthPunct('('))
        assertFalse("ASCII 收尾不参与", isAdjustableFullwidthPunct(','))
    }

    @Test
    fun `ink bias classes match measured glyph positions`() {
        for (c in "。，、．：；！？）］｝〕〉》」』】”’") {
            assertTrue("左墨标点：$c", isLeftInkPunctuation(c))
        }
        for (c in "“‘（【『「〈《〔［｛｢") {
            assertTrue("右墨标点：$c", isRightInkPunctuation(c))
        }
        for (c in "—…‥／-‐‑–·・") {
            assertTrue("中墨标点：$c", isMiddleInkPunctuation(c))
        }
        assertFalse("文字不是左墨", isLeftInkPunctuation('中'))
        assertFalse("左墨不是中墨", isMiddleInkPunctuation('，'))
    }

    @Test
    fun `facing-empty pairs only squeeze left slot of left-ink punctuation`() {
        // 左槽左墨 + 右槽非中墨标点（只收左槽右侧空隙）
        val yes = listOf(
            Pair('，', '”'), Pair('，', '（'), Pair('。', '》'), Pair('！', '）'),
            Pair('”', '！'), Pair('”', '，'), Pair('。', '\u201C'), Pair('”', '（'),
            Pair('！', '\u2018'), Pair('，', '\u2019'), Pair('、', '】'),
        )
        for ((a, b) in yes) {
            assertTrue("应收左槽：$a$b", isFacingEmptyPunctPair("中文${a}${b}中文", 2, 0, 6))
        }
        // 左槽右墨：无右向空隙（`“，`、`（，`、`《！`）
        val noRightLeft = listOf(
            Pair('\u201C', '，'), Pair('（', '，'), Pair('《', '！'), Pair('【', '【'),
        )
        for ((a, b) in noRightLeft) {
            assertFalse("右墨左槽不得收：$a$b", isFacingEmptyPunctPair("中文${a}${b}中文", 2, 0, 6))
        }
        // 中墨两侧都不收：`，—`、`—，`、`，·`、`／，`
        val noMiddle = listOf(
            Pair('，', '—'), Pair('—', '，'), Pair('，', '·'), Pair('／', '，'),
            Pair('，', '…'), Pair('…', '，'),
        )
        for ((a, b) in noMiddle) {
            assertFalse("中墨不得收：$a$b", isFacingEmptyPunctPair("中文${a}${b}中文", 2, 0, 6))
        }
        // 右槽是文字：标点与文字之间的空白保留
        assertFalse("`，中` 不得无条件收", isFacingEmptyPunctPair("中文，中文", 2, 0, 5))
        assertFalse("`”中` 不得无条件收", isFacingEmptyPunctPair("中文”中文", 2, 0, 5))
        // 窗口切开：对的一半在窗口外 ⇒ 不算
        assertFalse("窗口切开的对不算", isFacingEmptyPunctPair("中文，（中文", 2, 3, 6))
    }
    @Test
    fun `P2 contract applies ratio per slot and preserves zero`() {
        assertEquals(0f, adjustmentApplied(20f, 0f))
        assertEquals(10f, adjustmentApplied(20f, 0.5f))
        assertEquals(20f, adjustmentApplied(20f, 1f))
        val kinds = listOf(PunctuationKind.CLOSE, PunctuationKind.CLOSE, PunctuationKind.NONE)
        val adjustments = adjustmentsForCaps(floatArrayOf(20f, 0f, 10f), kinds, 0.5f, baseIndex = 5)
        assertEquals(2, adjustments.size)
        assertEquals(PunctuationAdjustment(5, PunctuationKind.CLOSE, 20f, 10f), adjustments[0])
        assertEquals(PunctuationAdjustment(7, PunctuationKind.NONE, 10f, 5f), adjustments[1])
        assertEquals(15f, totalAppliedPx(adjustments))
        assertTrue("空调整总量为 0", totalAppliedPx(emptyList()) == 0f)
    }
}
