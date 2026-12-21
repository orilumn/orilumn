package orilumn.reader.engine.html

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CFI 生成守卫单测（可行性分析 §5 P4-5）：[ParsedChapter.cfiDivergence] 与
 * [ParsedChapter.bodyStep] 的判定。导出侧生成 CFI 前必须两关都过（bodyStep==4、无分歧），
 * 否则宁可不定位也不错位。树形语义不变——本测只锁守卫记录，不动既有树形用例。
 */
class HtmlTreeConverterCfiGuardTest {

    private fun convert(html: String): ParsedChapter {
        val parsed = HtmlTreeConverter().convertWithStyles(html)
        assertNotNull("测试 html 必须可解析", parsed)
        return parsed!!
    }

    @Test
    fun typicalHeadBodyStructure() {
        val p = convert("<html><head><title>t</title></head><body><p>x</p></body></html>")
        assertEquals("head+body → body 在步 4", 4, p.bodyStep)
        assertFalse("干净章无分歧", p.cfiDivergence)
    }

    @Test
    fun parserNormalizesNoHead() {
        // Ksoup 解析归一化：源码无 head 也补出空 head，body 仍在步 4。
        // 守卫防的是畸形结构（body 不在 html 直属子节点 → 找不到 → bodyStep=0 → fail-closed），不是常态分支。
        val p = convert("<html><body><p>x</p></body></html>")
        assertEquals("无 head 源码被归一化为 head+body", 4, p.bodyStep)
        assertFalse(p.cfiDivergence)
    }

    @Test
    fun commentBetweenTextDiverges() {
        // DOM 拆成两个文本节点、树并成一个 → 文本子节点序分叉。
        assertTrue(convert("<html><body><p>ab<!--c-->cd</p></body></html>").cfiDivergence)
    }

    @Test
    fun commentBetweenElementsClean() {
        // 注释不进树也不进 CFI 计数：元素序不分叉。
        assertFalse(convert("<html><body><p>a</p><!--c--><p>b</p></body></html>").cfiDivergence)
    }

    @Test
    fun commentAtTextEdgeClean() {
        // 注释在文本前/后（没有两截文本被它隔开）：只有一截文本，序不分叉。
        assertFalse(convert("<html><body><p><!--c-->ab</p></body></html>").cfiDivergence)
        assertFalse(convert("<html><body><p>ab<!--c--></p></body></html>").cfiDivergence)
    }

    @Test
    fun styleInBodyDiverges() {
        // body 内 <style> 被剥丢：DOM 仍计为元素子节点 → 元素序分叉。
        assertTrue(convert("<html><body><style>p{}</style><p>x</p></body></html>").cfiDivergence)
    }

    @Test
    fun headStuffDoesNotDiverge() {
        // head 不进 body 树（注释/样式都在 head）：不参与守卫。
        val p = convert(
            "<html><head><!--c--><style>p{}</style><title>t</title></head><body><p>x</p></body></html>",
        )
        assertFalse(p.cfiDivergence)
        assertEquals(4, p.bodyStep)
    }

    @Test
    fun nestedInlineMarkupClean() {
        // 干净行内嵌套（无注释/剥丢）：不分叉。
        assertFalse(convert("<html><body><p>a<b>c</b><i>d</i>e</p></body></html>").cfiDivergence)
    }
}
