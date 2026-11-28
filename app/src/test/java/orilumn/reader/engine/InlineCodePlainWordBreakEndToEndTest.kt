package orilumn.reader.engine

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.laying.NormalFlowLayout
import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.engine.skia.PagedLayout
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * **行内 `<code>` 里的独立英文单词端到端锁**（Kotlin 书 `customers` 那一页）。
 *
 * 缺陷本体：原文 `<code class="code">customers</code>`，书声明 `dc:language=zh` ⇒
 * 散文侧 K-L 不加载；代码侧又只给标识符断点，`customers` 没有结构边界 ⇒ 词内零断点 ⇒
 * 任何版心下都整词挪行（实测 250..700 共 451 档：词内断 0 次、词前断 110 次）。
 *
 * 用户口径：**有驼峰 / 蛇形 / 数字结构的是标识符，不走音节断词；独立的英文单词允许按音节断并补 `-`。**
 * 本锁验整条链路：HTML → 叶文本 → `fontRuns` → 断行区间 → 行窗投影，并对照标识符不受影响。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InlineCodePlainWordBreakEndToEndTest {

    private val layouter = BoxChapterLayouter()
    private val converter = HtmlTreeConverter()
    private val contentH = 640

    /** Kotlin 书 `OEBPS/chap_0004.xhtml` 的那一句（保留 `<code>` 包裹）。 */
    private val kotlinSentence = """
        <html><body><p>在上一章中，Kotlin 在前面的示例中能够判断出 <code class="code">customers</code> 的类型为 Int。</p></body></html>
    """.trimIndent()

    /** 对照样本：同一句换成有下划线的标识符。 */
    private val identifierSentence = kotlinSentence.replace("customers", "wrapping_add")

    private data class Laid(val leafText: String, val words: List<Pair<IntRange, String?>>, val window: Map<Int, DrawLine>)

    private fun lay(html: String, widthPx: Int): Laid {
        val prof = TypographicProfile.build(ReaderSettings.DEFAULT)
        val p = layouter.prepare(
            converter.convert(html) ?: error("chapter parse failed"),
            CssBundle(listOf("")), prof, widthPx, contentH,
        )
        val leaf = p.leaves.firstOrNull { it.ranges.isNotEmpty() } ?: error("no leaf with lines")
        val el = leaf.el!!
        val text = NormalFlowLayout.leafText(el, p.styleMap, p.classify, p.hidden)
        val runs = NormalFlowLayout.leafFontRuns(el, p.styleMap, p.classify, p.hidden)
            .map { (it.start until it.endExclusive) to it.tag }
        val layout = layouter.fullLayout(p, prof, widthPx, contentH).layout as PagedLayout
        val win = layout.skiaLineWindow()
        assertNotNull("canonical must carry the skia window", win)
        return Laid(text, runs, win!!)
    }

    private fun DrawLine.visible(): String =
        if (range.isEmpty()) "" else text.substring(range.first, minOf(range.last + 1, text.length))

    /** 扫版心，收集「切点落在 word 内部」的行（区间 + 是否补连字符）。 */
    private fun interiorCuts(html: String, word: String): List<Pair<Int, Boolean>> {
        val out = ArrayList<Pair<Int, Boolean>>()
        for (w in 250..700) {
            val l = lay(html, w)
            val a = l.leafText.indexOf(word)
            assertTrue("版心 $w：样本里必须找得到 $word", a >= 0)
            val b = a + word.length
            for (dl in l.window.toSortedMap().values) {
                val cut = dl.range.last + 1
                if (cut > a && cut < b) out += cut to dl.hyphenAtEnd
            }
        }
        return out
    }

    @Test
    fun codeRunIsDetectedOnTheRealBookSentence() {
        val l = lay(kotlinSentence, 640)
        assertEquals(
            "叶文本（归一化后）",
            "在上一章中，Kotlin 在前面的示例中能够判断出 customers 的类型为 Int。",
            l.leafText,
        )
        val a = l.leafText.indexOf("customers")
        assertTrue("`<code>` 必须产出 tag=code 的 run（整套机制的地基）", l.words.any { (r, tag) -> tag == "code" && r.first == a && r.last + 1 == a + 9 })
    }

    @Test
    fun plainEnglishWordInCodeBreaksAtSyllablesWithHyphen() {
        val cuts = interiorCuts(kotlinSentence, "customers")
        assertTrue("独立单词必须在词内断开（旧行为整词挪行，实得 $cuts）", cuts.isNotEmpty())
        assertEquals("词内断点必须补连字符", setOf<Boolean>(true), cuts.map { it.second }.toSet())
    }

    @Test
    fun identifierInCodeStillBreaksWithoutHyphen() {
        val cuts = interiorCuts(identifierSentence, "wrapping_add")
        assertTrue("标识符仍可在 `_` 处断（活性）", cuts.isNotEmpty())
        assertTrue("标识符断点不得补连字符，实得 $cuts", cuts.none { it.second })
    }
}
