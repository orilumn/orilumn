package orilumn.reader.engine.epub

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.ChapterStructureCache
import orilumn.reader.engine.chapterTextProjection
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 弹注标记的识别 / 内容抽取 / 隐藏规则（P3-3，可行性分析 §3.5）。
 *
 * 锁三件事：
 *  1. [NoteMarkup.isOwnNoteAside] 只认自家类名——书自带脚注（普通 aside）不受影响；
 *  2. [NoteMarkup.extractNoteContent] 从注释容器抽摘录与批注文字（回链不进弹窗）；
 *  3. 自家 aside 判隐藏 → 叶表 / 投影排除（读回指纹快路径的读侧一半），
 *     且与导出侧写下的指纹文本逐字一致（同章跨端契约）。
 */
class NoteMarkupTest {

    private fun profile() = TypographicProfile.build(ReaderSettings.DEFAULT, density = 1f)

    private fun projectionOf(html: String): String {
        val parsed = HtmlTreeConverter(preserveSource = true).convertWithStyles(html)
        assertNotNull("测试 html 必须可解析", parsed)
        val light = BoxChapterLayouter().prepareLight(
            parsed!!.tree, null, profile(), CONTENT_W, ChapterStructureCache(), CONTENT_H,
        )
        return light.chapterTextProjection().text
    }

    private fun aside(classAttr: String?, id: String, inner: String): MarkupElement {
        val attrs = linkedMapOf<String, String>("id" to id)
        if (classAttr != null) attrs["class"] = classAttr
        return MarkupElement(
            "aside",
            attrs = attrs,
            children = listOf(MarkupElement("p", children = listOf(MarkupElement("#text", text = inner)))),
        )
    }

    // ---- 识别 ----

    @Test
    fun ownAsideRecognitionIsClassGated() {
        assertTrue(NoteMarkup.isOwnNoteAside(aside("orilumn-note", "orilumn-note-u1", "x")))
        assertTrue("类名是空白分词，混在其它类里也认", NoteMarkup.isOwnNoteAside(aside("foo orilumn-note bar", "i", "x")))
        assertFalse("书自带脚注（普通 aside）不认", NoteMarkup.isOwnNoteAside(aside(null, "n1", "x")))
        assertFalse("别的类名不认", NoteMarkup.isOwnNoteAside(aside("note", "n2", "x")))
        assertFalse("非 aside 标签不认", NoteMarkup.isOwnNoteAside(MarkupElement("div", attrs = mapOf("class" to "orilumn-note"))))
    }

    // ---- 复制惯例（审查 §7.2-1） ----

    /** withAsides 按复制惯例出新高根时，全部孩子（含旧的）重链到新根——祖先链不断。 */
    @Test
    fun withAsidesRelinksEveryChildToNewRoot() {
        val oldChild = MarkupElement("p", children = listOf(MarkupElement("#text", text = "x")))
        val root = MarkupElement("body", children = listOf(oldChild))
        val note = aside("orilumn-note", "orilumn-note-u1", "批注")
        val copy = NoteMarkup.withAsides(root, listOf(note))
        assertSame(copy, note.parent)
        assertSame("旧孩子的 parent 也指向新根", copy, oldChild.parent)
        assertEquals(listOf(oldChild, note), copy.children)
    }

    // ---- 内容抽取 ----

    @Test
    fun extractTakesExcerptAndNoteWithoutBacklink() {
        val aside = NoteMarkup.asideNode("u1", "Hello", "批注文字")
        val popup = NoteMarkup.extractNoteContent(aside)
        assertNotNull(popup)
        assertEquals("Hello", popup!!.excerpt)
        assertEquals("批注文字", popup.note)
        assertFalse("回链字符不进弹窗", popup.note.contains("↩"))
    }

    @Test
    fun extractWithoutExcerptAndEmptyCases() {
        val noQuote = NoteMarkup.asideNode("u1", null, "只有批注")
        val popup = NoteMarkup.extractNoteContent(noQuote)
        assertNotNull(popup)
        assertNull(popup!!.excerpt)
        assertEquals("只有批注", popup.note)
        // 回链之外什么都没有 → null（没有可弹的东西）。
        val empty = MarkupElement(
            "aside",
            children = listOf(
                MarkupElement(
                    "p",
                    children = listOf(
                        MarkupElement("a", attrs = mapOf("href" to "#x"), children = listOf(MarkupElement("#text", text = "↩"))),
                    ),
                ),
            ),
        )
        assertNull(NoteMarkup.extractNoteContent(empty))
    }

    // ---- 隐藏规则与投影 ----

    @Test
    fun ownAsideIsExcludedFromProjectionButOwnFootnoteIsNot() {
        val html =
            "<html><body><p>Hello world</p>" +
            "<aside class=\"orilumn-note\" id=\"orilumn-note-u1\"><p>↩ Hello 批注文字</p></aside>" +
            "<aside><p>书自带注文</p></aside>" +
            "</body></html>"
        // 自家 aside 不进正文流；书自带脚注照常进投影（只认自家类名）。
        assertEquals("Hello world书自带注文", projectionOf(html))
    }

    @Test
    fun projectionMatchesExporterFingerprintSpace() {
        // 导出侧写下的标记章（BookEpubExporterTest 同形章末 aside）：读侧投影必须恰是
        // 「插完标记、不含章末注释文字」——附件指纹快路径的跨端契约，逐字锁定。
        val html =
            "<html><body><section>" +
            "<p>Hello<a class=\"orilumn-note-ref\" id=\"orilumn-ref-u-0\" epub:type=\"noteref\" role=\"doc-noteref\" href=\"#orilumn-note-u-0\"><sup>[1]</sup></a> world</p>" +
            "<p>Second paragraph.</p>" +
            "</section>" +
            "<aside class=\"orilumn-note\" id=\"orilumn-note-u-0\" epub:type=\"footnote\" role=\"doc-footnote\"><p><a class=\"orilumn-note-back\" href=\"#orilumn-ref-u-0\" role=\"doc-backlink\">↩</a> <q>Hello</q> 批注文字</p></aside>" +
            "</body></html>"
        assertEquals("Hello[1] worldSecond paragraph.", projectionOf(html))
    }

    @Test
    fun heavyPathAlsoExcludesOwnAside() {
        // 重路径（整章塑形/分页）的隐藏门与轻路径同一规则：自家 aside 不进叶集，
        // 页面上不会把注释文字排进正文。书自带脚注（无自家类名）照常进叶集。
        val html =
            "<html><body>" +
            "<p>Hello<a class=\"orilumn-note-ref\" href=\"#orilumn-note-u1\" epub:type=\"noteref\"><sup>[1]</sup></a> world</p>" +
            "<aside class=\"orilumn-note\" id=\"orilumn-note-u1\"><p><a href=\"#orilumn-ref-u1\">↩</a> <q>Hello</q> 批注文字</p></aside>" +
            "<aside><p>书自带注文</p></aside>" +
            "</body></html>"
        val parsed = HtmlTreeConverter(preserveSource = true).convertWithStyles(html)
        assertNotNull(parsed)
        val prepare = BoxChapterLayouter().prepare(parsed!!.tree, null, profile(), CONTENT_W, CONTENT_H)
        val stream = prepare.leaves.joinToString("") {
            orilumn.reader.engine.laying.NormalFlowLayout.leafStreamText(
                it.el, prepare.styleMap, prepare.classify, prepare.hidden, prepare.genOf,
            )
        }
        assertEquals("Hello[1] world书自带注文", stream)
    }

    private companion object {
        const val CONTENT_W = 1600
        const val CONTENT_H = 2400
    }
}