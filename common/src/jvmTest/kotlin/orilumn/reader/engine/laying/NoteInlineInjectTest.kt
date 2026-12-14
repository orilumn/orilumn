package orilumn.reader.engine.laying

import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.LightCssParser
import orilumn.reader.engine.css.StyleComputer
import orilumn.reader.engine.css.DecorationLine
import orilumn.reader.engine.css.TextDecoration
import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批注嵌入的**叶内注入契约**（`docs/批注嵌入段落-实施方案.md` §3.1/§3.5）。
 *
 * ## 锁什么
 *
 * 1. **插入点**：`localOffset = n` 是「第 n 个字之后」（0 = 叶首、叶长 = 叶尾）；落在段**内部**
 *    时必须把该段切开而不是推到整段之后（长文本节点就是一个整段，这是最容易错的位置）；
 * 2. **合成段形态**：`node = null` + `synthetic = true` + `genStyle` 携带批注样式 —— 装饰/链接/
 *    注音/可见性四家靠它绕开宿主（叶块的下划线不能传染给批注）；
 * 3. **叶文本只多不少**：作者文本逐字不变，注入段按顺序拼在其后，总长 = 原长 + 批注总长；
 * 4. **首字不吃批注**：`::first-letter` 只作用于作者文本，锚在叶首的批注不会变成首字；
 * 5. **同一偏移多条**：按调用方给的顺序首尾相接（调用方负责稳定序）。
 */
class NoteInlineInjectTest {

    private fun text(t: String) = MarkupElement("#text", text = t)

    private fun node(tag: String, children: List<MarkupElement> = emptyList()): MarkupElement {
        val el = MarkupElement(tag, children = children)
        for (c in children) c.parent = el
        return el
    }

    private fun styles(root: MarkupElement): Map<MarkupElement, ComputedStyle> =
        StyleComputer(
            rootFontPx = 10f,
            ua = LightCssParser().parse("body { font-family: serif } p { font-size: 10px }"),
            authorSheets = listOf(LightCssParser().parse("")),
        ).compute(root)

    private fun noteStyle() = ComputedStyle(
        fontSizePx = 7f,
        lineHeightRatio = 1f,
        colorHex = "#ff0000",
        decoration = TextDecoration(lines = setOf(DecorationLine.UNDERLINE)),
    )

    private fun injects(vararg items: InlineInject): Map<MarkupElement, List<InlineInject>> {
        val root = node("body", listOf(node("p", listOf(text("abcdef")))))
        val p = root.children.single()
        return mapOf(p to items.toList())
    }

    private fun segmentsOf(root: MarkupElement, map: Map<MarkupElement, List<InlineInject>>): StyledSegments {
        val sm = styles(root)
        val p = root.children.single()
        val gen = notesGenOf(EmptyGen, map)
        return styledSegments(
            root = p,
            wsOf = { sm[it]?.whiteSpace ?: orilumn.reader.engine.css.WhiteSpace.NORMAL },
            isExcluded = { sm[it]?.displayNone == true },
            isBlock = { NormalFlowLayout.defaultBlock(it) },
            leafWs = orilumn.reader.engine.css.WhiteSpace.NORMAL,
            genOf = gen,
            styleOf = { sm[it] },
        )
    }

    @Test
    fun `段内插入点把整段切开而不是推到段尾`() {
        val root = node("body", listOf(node("p", listOf(text("abcdef")))))
        val p = root.children.single()
        val map = mapOf(p to listOf(InlineInject(3, "注", noteStyle())))
        val segs = segmentsOf(root, map)
        assertEquals("abc注def", segs.text)
        val synth = segs.segments.single { it.synthetic }
        assertEquals("注", synth.text)
        assertEquals(null, synth.node)
        assertTrue(synth.genStyle != null)
        // 作者文本一个字符都没变（只被切成两段）。
        assertEquals("abcdef", segs.segments.filterNot { it.synthetic }.joinToString("") { it.text })
    }

    @Test
    fun `叶首与叶尾两个边界`() {
        val root = node("body", listOf(node("p", listOf(text("abc")))))
        val p = root.children.single()
        val segs = segmentsOf(
            root,
            mapOf(
                p to listOf(
                    InlineInject(0, "头", noteStyle()),
                    InlineInject(3, "尾", noteStyle()),
                ),
            ),
        )
        assertEquals("头abc尾", segs.text)
    }

    @Test
    fun `同一偏移多条按给定顺序首尾相接`() {
        val root = node("body", listOf(node("p", listOf(text("abc")))))
        val p = root.children.single()
        val segs = segmentsOf(
            root,
            mapOf(p to listOf(InlineInject(2, "一", noteStyle()), InlineInject(2, "二", noteStyle()))),
        )
        assertEquals("ab一二c", segs.text)
    }

    @Test
    fun `越界偏移钳到叶首叶尾`() {
        val root = node("body", listOf(node("p", listOf(text("ab")))))
        val p = root.children.single()
        val segs = segmentsOf(
            root,
            mapOf(p to listOf(InlineInject(-5, "前", noteStyle()), InlineInject(99, "后", noteStyle()))),
        )
        assertEquals("前ab后", segs.text)
    }

    @Test
    fun `首字伪元素不把批注当首字`() {
        val root = node("body", listOf(node("p", listOf(text("abc")))))
        val p = root.children.single()
        val sm = styles(root)
        val map = mapOf(p to listOf(InlineInject(0, "注", noteStyle())))
        val gen = notesGenOf(EmptyGen, map)
        var asked = 0
        val firstLetter: FirstLetterOf = {
            asked++
            ComputedStyle(fontSizePx = 20f, lineHeightRatio = 1f)
        }
        val segs = styledSegments(
            root = p,
            wsOf = { sm[it]?.whiteSpace ?: orilumn.reader.engine.css.WhiteSpace.NORMAL },
            isExcluded = { sm[it]?.displayNone == true },
            isBlock = { NormalFlowLayout.defaultBlock(it) },
            leafWs = orilumn.reader.engine.css.WhiteSpace.NORMAL,
            genOf = gen,
            styleOf = { sm[it] },
            firstLetterOf = firstLetter,
        )
        assertEquals(1, asked)
        assertEquals("注abc", segs.text)
        val big = segs.segments.filter { it.genStyle?.fontSizePx == 20f }
        assertEquals("首字仍只有作者文本的第一个字", "a", big.joinToString("") { it.text })
        val synth = segs.segments.single { it.synthetic }
        assertFalse("批注段不吃首字样式", synth.genStyle?.fontSizePx == 20f)
    }

    @Test
    fun `带批注的裸 q 仍走就地配引号`() {
        val root = node("body", listOf(node("p", listOf(node("q", listOf(text("hi")))))))
        val p = root.children.single()
        val sm = styles(root)
        // 叶根是块元素 `p`（结构枚举按块成叶），锚点是叶文本「“hi”」里的第 3 个字之后。
        val gen = notesGenOf(EmptyGen, mapOf(p to listOf(InlineInject(3, "注", noteStyle()))))
        val segs = styledSegments(
            root = p,
            wsOf = { sm[it]?.whiteSpace ?: orilumn.reader.engine.css.WhiteSpace.NORMAL },
            isExcluded = { sm[it]?.displayNone == true },
            isBlock = { NormalFlowLayout.defaultBlock(it) },
            leafWs = orilumn.reader.engine.css.WhiteSpace.NORMAL,
            genOf = gen,
            styleOf = { sm[it] },
        )
        assertEquals("“hi注”", segs.text)
    }
}
