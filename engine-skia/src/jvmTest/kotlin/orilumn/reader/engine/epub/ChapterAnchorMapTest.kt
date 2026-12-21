package orilumn.reader.engine.epub

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.ChapterStructureCache
import orilumn.reader.engine.LightPrepare
import orilumn.reader.engine.chapterTextProjection
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.html.MarkupXhtmlWriter
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 投影偏移 → DOM 插入点反查（可行性分析 §3.2 / §3.5）与插入套用的单测。
 *
 * 两组：
 * 1. **纯树手术**（[MarkupInsertions.apply]）：手搭树，验证切分/兄弟位/多条同节点/预校验失败；
 * 2. **锚点反查**（[ChapterAnchorMap]）：真排版（prepareLight 轻路径，与导出器同法），
 *    验证各类叶的落点，并做「插标记 → 序列化 → 重解析 → 重投影」往返，
 *    新投影必须恰是旧投影插入标记文字——偏移对了才可能成立（错一位就红）。
 */
class ChapterAnchorMapTest {

    private fun profile() = TypographicProfile.build(ReaderSettings.DEFAULT, density = 1f)

    /** html → (tree, light, projection text)：与 BookEpubExporter 同法（preserveSource + prepareLight）。 */
    private fun lightFor(html: String): Triple<MarkupElement, LightPrepare, String> {
        val parsed = HtmlTreeConverter(preserveSource = true).convertWithStyles(html)
        assertNotNull("测试 html 必须可解析", parsed)
        val tree = parsed!!.tree
        val light = BoxChapterLayouter().prepareLight(
            tree, null, profile(), CONTENT_W, ChapterStructureCache(), CONTENT_H,
        )
        return Triple(tree, light, light.chapterTextProjection().text)
    }

    private fun marker(label: String): MarkupElement =
        MarkupElement("b", children = listOf(MarkupElement("#text", text = label)))

    /** 插入 → 套树 → 序列化 → 重解析 → 轻排版 → 新投影文本。树必须与插入点同源（同一批节点对象）。 */
    private fun roundTrip(tree: MarkupElement, insertions: List<MarkerInsertion>): String {
        val newRoot = MarkupInsertions.apply(tree, insertions)
        assertNotNull("插入套用必须成功", newRoot)
        assertParentLinks(newRoot!!)
        val inner = MarkupXhtmlWriter.writeChildren(newRoot)
        val reparsed = HtmlTreeConverter(preserveSource = true)
            .convertWithStyles("<html><body>$inner</body></html>")
        assertNotNull("插入后的序列化必须可重解析", reparsed)
        val light = BoxChapterLayouter().prepareLight(
            reparsed!!.tree, null, profile(), CONTENT_W, ChapterStructureCache(), CONTENT_H,
        )
        return light.chapterTextProjection().text
    }

    private fun assertParentLinks(root: MarkupElement) {
        fun desc(n: MarkupElement?) =
            if (n == null) "null" else "${n.tag}@${System.identityHashCode(n)}(kids=${n.children.joinToString(",") { it.tag }})"
        fun walk(n: MarkupElement) {
            for (c in n.children) {
                assertSame("重建后 parent 必须重链到 ${desc(n)}，但 ${desc(c)} 的 parent 是 ${desc(c.parent)}", n, c.parent)
                walk(c)
            }
        }
        walk(root)
    }

    private fun splitAt(map: ChapterAnchorMap, offset: Int): ChapterAnchorMap.InsertionPoint.SplitText {
        val p = map.insertionAt(offset)
        assertTrue("offset=$offset 落点必须是文本切分，实际：$p", p is ChapterAnchorMap.InsertionPoint.SplitText)
        return p as ChapterAnchorMap.InsertionPoint.SplitText
    }

    // ---- 纯树手术 ----

    private fun bodyOf(vararg kids: MarkupElement): MarkupElement {
        val body = MarkupElement("body", children = kids.toList())
        fun fix(n: MarkupElement) {
            for (c in n.children) {
                c.parent = n
                fix(c)
            }
        }
        fix(body)
        return body
    }

    @Test
    fun applySplitsSameTextNodeInOrder() {
        // 同一条批注区间终点落同一文本节点两次（两条笔记）：按原文偏移排序、一次切成多段。
        val p = MarkupElement("p", children = listOf(MarkupElement("#text", text = "abcdef")))
        val body = bodyOf(p)
        val node = p.children[0]
        val newRoot = MarkupInsertions.apply(
            body,
            listOf(
                MarkerInsertion(ChapterAnchorMap.InsertionPoint.SplitText(node, 4), marker("[2]")),
                MarkerInsertion(ChapterAnchorMap.InsertionPoint.SplitText(node, 2), marker("[1]")),
            ),
        )
        assertNotNull(newRoot)
        assertEquals("<p>ab<b>[1]</b>cd<b>[2]</b>ef</p>", MarkupXhtmlWriter.writeChildren(newRoot!!))
        assertParentLinks(newRoot)
    }

    @Test
    fun applySplitAtEdgesAndSiblingPositions() {
        val em = MarkupElement("em", children = listOf(MarkupElement("#text", text = "b")))
        val p = MarkupElement("p", children = listOf(MarkupElement("#text", text = "a"), em))
        val body = bodyOf(p)
        val text = p.children[0]
        val newRoot = MarkupInsertions.apply(
            body,
            listOf(
                // 切在原文 0：无前半段，标记在最前。
                MarkerInsertion(ChapterAnchorMap.InsertionPoint.SplitText(text, 0), marker("[1]")),
                // em 之前 / 之后各插一个。
                MarkerInsertion(ChapterAnchorMap.InsertionPoint.BeforeNode(em), marker("[2]")),
                MarkerInsertion(ChapterAnchorMap.InsertionPoint.AfterNode(em), marker("[3]")),
            ),
        )
        assertNotNull(newRoot)
        assertEquals("<p><b>[1]</b>a<b>[2]</b><em>b</em><b>[3]</b></p>", MarkupXhtmlWriter.writeChildren(newRoot!!))
        assertParentLinks(newRoot)
    }

    @Test
    fun applyRejectsBadTargets() {
        val p = MarkupElement("p", children = listOf(MarkupElement("#text", text = "ab")))
        val body = bodyOf(p)
        val node = p.children[0]
        // 切点越界 → null（绝不半套）。
        assertNull(
            MarkupInsertions.apply(
                body, listOf(MarkerInsertion(ChapterAnchorMap.InsertionPoint.SplitText(node, 5), marker("[1]"))),
            ),
        )
        // 无父节点（章根）不能做兄弟位插入。
        assertNull(
            MarkupInsertions.apply(
                body, listOf(MarkerInsertion(ChapterAnchorMap.InsertionPoint.BeforeNode(body), marker("[1]"))),
            ),
        )
        // 空插入表：原根原样返回（同一对象）。
        assertSame(body, MarkupInsertions.apply(body, emptyList()))
    }

    // ---- 锚点反查 ----

    @Test
    fun splitMidTextNodeAndRoundTrip() {
        val html = "<html><body><p>Hello world</p></body></html>"
        val (tree, light, proj) = lightFor(html)
        assertEquals("Hello world", proj)
        val map = ChapterAnchorMap(light)
        val point = splitAt(map, 5)
        assertEquals("Hello world", point.node.text)
        assertEquals(5, point.rawOffset)
        assertEquals(
            "Hello[1] world",
            roundTrip(tree, listOf(MarkerInsertion(point, marker("[1]")))),
        )
    }

    @Test
    fun collapsedWhitespaceKeepsRawOffsets() {
        // 「a   b」投影成「a b」：切点必须回到**原文**下标（折叠空白段的首/尾），不是投影下标。
        val html = "<html><body><p>a   b</p></body></html>"
        val (tree, light, proj) = lightFor(html)
        assertEquals("a b", proj)
        val map = ChapterAnchorMap(light)
        val atSpace = splitAt(map, 1)
        assertEquals(1, atSpace.rawOffset)
        assertEquals("a[1] b", roundTrip(tree, listOf(MarkerInsertion(atSpace, marker("[1]")))))
        val atB = splitAt(map, 2)
        assertEquals(4, atB.rawOffset)
        assertEquals("a [1]b", roundTrip(tree, listOf(MarkerInsertion(atB, marker("[1]")))))
    }

    @Test
    fun inlineElementBoundariesResolveToTheirOwnNodes() {
        val html = "<html><body><p>a<em>b</em>c</p></body></html>"
        val (tree, light, proj) = lightFor(html)
        assertEquals("abc", proj)
        val map = ChapterAnchorMap(light)
        // 偏移 1 = 'b'：归属 em 内的文本节点（不是 p 的）。
        val at1 = splitAt(map, 1)
        assertEquals("b", at1.node.text)
        assertEquals(0, at1.rawOffset)
        assertEquals("a[1]bc", roundTrip(tree, listOf(MarkerInsertion(at1, marker("[1]")))))
        // 偏移 2 = 'c'：p 的第二个文本节点。
        val at2 = splitAt(map, 2)
        assertEquals("c", at2.node.text)
        assertEquals(0, at2.rawOffset)
        assertEquals("ab[1]c", roundTrip(tree, listOf(MarkerInsertion(at2, marker("[1]")))))
    }

    @Test
    fun brSlotResolvesToBeforeBr() {
        val html = "<html><body><p>a<br/>b</p></body></html>"
        val (tree, light, proj) = lightFor(html)
        assertEquals("a\nb", proj)
        val map = ChapterAnchorMap(light)
        val point = map.insertionAt(1)
        assertTrue("br 占位上的落点必须在 br 之前，实际：$point", point is ChapterAnchorMap.InsertionPoint.BeforeNode)
        assertEquals("br", (point as ChapterAnchorMap.InsertionPoint.BeforeNode).node.tag)
        assertEquals("a[1]\nb", roundTrip(tree, listOf(MarkerInsertion(point, marker("[1]")))))
    }

    @Test
    fun imageLeafBoundaryPrefersPreviousLeafEnd() {
        val html = "<html><body><p>x</p><img src=\"a.png\"/></body></html>"
        val (tree, light, proj) = lightFor(html)
        assertEquals("x\uFFFC", proj)
        val map = ChapterAnchorMap(light)
        // 偏移 1 = 叶边界（img 叶起点）：优先前一叶末尾（标记留在 x 所在块里）。
        val at1 = splitAt(map, 1)
        assertEquals("x", at1.node.text)
        assertEquals(1, at1.rawOffset)
        assertEquals("x[1]\uFFFC", roundTrip(tree, listOf(MarkerInsertion(at1, marker("[1]")))))
        // 偏移 0：x 之前切分。
        val at0 = splitAt(map, 0)
        assertEquals(0, at0.rawOffset)
    }

    @Test
    fun tableRowCellsResolveToCellTextNodes() {
        val html = "<html><body><table><tr><td>abc</td><td>de</td></tr></table></body></html>"
        val (tree, light, proj) = lightFor(html)
        assertEquals("abcde", proj)
        val map = ChapterAnchorMap(light)
        // 偏移 3 = 'd'：第二格文本节点（格内匿名 run 从容器真节点吸收，节点在树里）。
        val at3 = splitAt(map, 3)
        assertEquals("de", at3.node.text)
        assertEquals(0, at3.rawOffset)
        assertEquals("abc[1]de", roundTrip(tree, listOf(MarkerInsertion(at3, marker("[1]")))))
    }

    @Test
    fun syntheticRunFailsClosedButBlockAfterItStillResolves() {
        // 「stray」与块级 <p> 混排：stray 合成匿名 run（不在原树里）→ 落点 fail-closed。
        val html = "<html><body><div>stray<p>block</p></div></body></html>"
        val (tree, light, proj) = lightFor(html)
        assertEquals("strayblock", proj)
        val map = ChapterAnchorMap(light)
        assertNull("合成 run 内不可定位", map.insertionAt(3))
        assertNull("章首（合成 run 内）不可定位", map.insertionAt(0))
        // 偏移 5 = 叶边界：前一叶（合成 run）末尾不可定位 → 退到后一叶开头（block 之前）。
        val at5 = splitAt(map, 5)
        assertEquals("block", at5.node.text)
        assertEquals(0, at5.rawOffset)
        assertEquals("stray[1]block", roundTrip(tree, listOf(MarkerInsertion(at5, marker("[1]")))))
    }

    @Test
    fun outOfRangeIsNull() {
        val (_, light, proj) = lightFor("<html><body><p>ab</p></body></html>")
        val map = ChapterAnchorMap(light)
        assertNull(map.insertionAt(-1))
        assertNull(map.insertionAt(proj.length + 1))
        // 章尾 = 最后一叶末尾切分。
        val end = splitAt(map, proj.length)
        assertEquals(2, end.rawOffset)
    }

    private companion object {
        const val CONTENT_W = 1600
        const val CONTENT_H = 2400
    }
}