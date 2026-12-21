package orilumn.reader.data.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * CFI 纯字符串解析（可行性分析 §2.3；基准照本机 viewer.js 实证）。
 *
 * 锁的事：
 *  1. 两种形态（裸串 / epubcfi(...) 壳）解出同一结果；
 *  2. 步数规则：偶数步 = 元素子节点、奇数步 = 文本节点，原样保留步值；
 *  3. 谓词括号跳过（不影响计数）；
 *  4. 偏移只在末步；缺失/空按 0；
 *  5. 坏形状一律 null（范围形、无前导斜杠、非数字步、0/负步、中间偏移、负偏移、未闭合壳、未闭合谓词）。
 */
class EpubCfiTest {

    @Test
    fun typicalDocumentBasisPath() {
        val cfi = requireNotNull(parseEpubCfi("/2/4/2/1:0"))
        assertEquals(listOf(2, 4, 2, 1), cfi.steps)
        assertEquals(0, cfi.offset)
    }

    @Test
    fun wrappedFormMatchesBareForm() {
        val bare = requireNotNull(parseEpubCfi("/4/2/1:3"))
        val wrapped = requireNotNull(parseEpubCfi("epubcfi(/4/2/1:3)"))
        assertEquals(bare, wrapped)
        assertEquals(listOf(4, 2, 1), bare.steps)
        assertEquals(3, bare.offset)
    }

    @Test
    fun docBodyBasisExampleParses() {
        // 文档 §2.3 例子的形状（body 基准）：结构上合法，基准对错由引擎试走判定。
        val cfi = requireNotNull(parseEpubCfi("/4/2/1:0"))
        assertEquals(listOf(4, 2, 1), cfi.steps)
        assertEquals(0, cfi.offset)
    }

    @Test
    fun predicatesAreSkipped() {
        val cfi = requireNotNull(parseEpubCfi("/2/4[chap01]/2/1:0"))
        assertEquals(listOf(2, 4, 2, 1), cfi.steps)
        assertEquals(0, cfi.offset)
        val lastPredicate = requireNotNull(parseEpubCfi("/2/4/2/1[x]:2"))
        assertEquals(listOf(2, 4, 2, 1), lastPredicate.steps)
        assertEquals(2, lastPredicate.offset)
    }

    @Test
    fun missingOrEmptyOffsetMeansZero() {
        assertEquals(0, requireNotNull(parseEpubCfi("/2/4/2/1")).offset)
        assertEquals(0, requireNotNull(parseEpubCfi("/2/4/2/1:")).offset)
    }

    @Test
    fun deeperPathWithInterleavedTextSteps() {
        val cfi = requireNotNull(parseEpubCfi("/2/4/2/3/2/1:5"))
        assertEquals(listOf(2, 4, 2, 3, 2, 1), cfi.steps)
        assertEquals(5, cfi.offset)
    }

    @Test
    fun surroundingWhitespaceIsTrimmed() {
        assertEquals(listOf(2, 4), requireNotNull(parseEpubCfi("  /2/4  ")).steps)
    }

    @Test
    fun brokenShapesReturnNull() {
        assertNull(parseEpubCfi(null))
        assertNull(parseEpubCfi(""))
        assertNull(parseEpubCfi("/"))
        assertNull(parseEpubCfi("//2")) // 空步
        assertNull(parseEpubCfi("2/4/1:0")) // 无前导斜杠
        assertNull(parseEpubCfi("/6/4!/4/2")) // 范围形不认
        assertNull(parseEpubCfi("/2/0/1:0")) // 0 步
        assertNull(parseEpubCfi("/-1/2")) // 负步
        assertNull(parseEpubCfi("/2/x/1:0")) // 非数字步
        assertNull(parseEpubCfi("/99999999999999")) // 溢出
        assertNull(parseEpubCfi("/2:5/4")) // 偏移出现在中间步
        assertNull(parseEpubCfi("/2/4/2/1:-1")) // 负偏移
        assertNull(parseEpubCfi("/2/4 /2/1:0")) // 步内空格（严格）
        assertNull(parseEpubCfi("epubcfi(/2/4")) // 壳未闭合
        assertNull(parseEpubCfi("epubcfi()")) // 空壳
    }

    /** 审查 §7.1-3 回归：谓词内的冒号不是偏移分隔符（旧实现把 [epub:type=note] 的冒号当分隔符整条拒收）。 */
    @Test
    fun predicateWithColonIsNotAnOffsetSeparator() {
        val mid = requireNotNull(parseEpubCfi("/2[epub:type=note]/4/2"))
        assertEquals(listOf(2, 4, 2), mid.steps)
        assertEquals(0, mid.offset)
        val last = requireNotNull(parseEpubCfi("/2[epub:type=note]/4/1:6"))
        assertEquals(listOf(2, 4, 1), last.steps)
        assertEquals(6, last.offset)
    }

    /** 审查 §7.1-3 回归：未闭合谓词与「步号带偏移又带谓词」的畸形串拒收。 */
    @Test
    fun brokenPredicateShapesReturnNull() {
        assertNull(parseEpubCfi("/2[foo")) // 谓词未闭合
        assertNull(parseEpubCfi("/2[foo/4")) // 中间步谓词未闭合
        assertNull(parseEpubCfi("/2:5[foo]")) // 步号带偏移又带谓词（畸形）
        assertNull(parseEpubCfi("/2[epub:type=note]:5/4")) // 偏移出现在中间步
    }
}