package orilumn.reader.engine

import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 脚注弹窗的判定与注文抽取（纯函数）。 */
class FootnotesTest {

    private fun text(s: String) = MarkupElement("#text", text = s)

    private fun el(tag: String, attrs: Map<String, String> = emptyMap(), vararg kids: MarkupElement) =
        MarkupElement(tag, attrs = attrs, children = kids.toList())

    private fun wired(root: MarkupElement): MarkupElement {
        fun link(n: MarkupElement, parent: MarkupElement?) {
            n.parent = parent
            for (c in n.children) link(c, n)
        }
        link(root, null)
        return root
    }

    private fun find(root: MarkupElement, predicate: (MarkupElement) -> Boolean): MarkupElement? {
        if (predicate(root)) return root
        for (c in root.children) find(c, predicate)?.let { return it }
        return null
    }

    private fun anchorOf(root: MarkupElement, href: String): MarkupElement =
        find(root) { it.tag == "a" && it.attrs["href"] == href }
            ?: error("anchor not found: $href")

    @Test
    fun `red chamber lnkback footnote is detected and marker stripped`() {
        val source = wired(
            el(
                "body",
                attrs = emptyMap(),
                el(
                    "p",
                    attrs = emptyMap(),
                    el(
                        "a",
                        attrs = mapOf("id" to "navto_1_a", "href" to "part0004.xhtml#lnkback_1_a"),
                        el("sup", attrs = emptyMap(), text("①")),
                    ),
                ),
            ),
        )
        val target = wired(
            el(
                "body",
                attrs = emptyMap(),
                el(
                    "p",
                    attrs = emptyMap(),
                    el(
                        "span",
                        attrs = mapOf("class" to "small"),
                        el(
                            "a",
                            attrs = mapOf("id" to "lnkback_1_a", "href" to "part0001.xhtml#navto_1_a"),
                            text("①"),
                        ),
                        text("此凡例五条，乃作者自序。"),
                    ),
                ),
            ),
        )
        val sourceAnchor = anchorOf(source, "part0004.xhtml#lnkback_1_a")
        assertTrue(Footnotes.isFootnoteReference(sourceAnchor, target, "lnkback_1_a"))

        val content = Footnotes.extractContent(target, "lnkback_1_a") { href ->
            href == "part0001.xhtml#navto_1_a"
        }
        assertEquals(FootnoteContent("此凡例五条，乃作者自序。"), content)
    }

    @Test
    fun `footnote class paragraph is detected and leading anchor number stripped`() {
        val source = wired(
            el(
                "body",
                attrs = emptyMap(),
                el(
                    "p",
                    attrs = emptyMap(),
                    el(
                        "sup",
                        attrs = emptyMap(),
                        el("a", attrs = mapOf("id" to "noteref_1", "href" to "text00126.html#footnote_1"), text("1")),
                    ),
                ),
            ),
        )
        val target = wired(
            el(
                "body",
                attrs = emptyMap(),
                el(
                    "p",
                    attrs = mapOf("class" to "footnote"),
                    el(
                        "a",
                        attrs = mapOf("id" to "footnote_1", "href" to "text00001.html#noteref_1"),
                        text("1"),
                    ),
                    text(" 到N进K学堂：先去报名。"),
                ),
            ),
        )
        val sourceAnchor = anchorOf(source, "text00126.html#footnote_1")
        assertTrue(Footnotes.isFootnoteReference(sourceAnchor, target, "footnote_1"))

        val content = Footnotes.extractContent(target, "footnote_1") { href ->
            href == "text00001.html#noteref_1"
        }
        assertEquals(FootnoteContent("到N进K学堂：先去报名。"), content)
    }

    @Test
    fun `empty target anchor and backlink marker are stripped`() {
        val source = wired(
            el(
                "body",
                attrs = emptyMap(),
                el(
                    "p",
                    attrs = emptyMap(),
                    el("a", attrs = mapOf("href" to "part0076.html#m1"), el("sup", attrs = emptyMap(), text("[1]"))),
                ),
            ),
        )
        val target = wired(
            el(
                "body",
                attrs = emptyMap(),
                el(
                    "p",
                    attrs = mapOf("class" to "note"),
                    el("a", attrs = mapOf("id" to "m1")),
                    el("a", attrs = mapOf("href" to "part0076.html#w1"), text("[1]")),
                    text(" 英文，记住。"),
                ),
            ),
        )
        val sourceAnchor = anchorOf(source, "part0076.html#m1")
        assertTrue(Footnotes.isFootnoteReference(sourceAnchor, target, "m1"))

        val content = Footnotes.extractContent(target, "m1") { href ->
            href == "part0076.html#w1"
        }
        assertEquals(FootnoteContent("英文，记住。"), content)
    }

    @Test
    fun `note-d source class is enough for cross chapter endnote`() {
        val source = wired(
            el(
                "body",
                attrs = emptyMap(),
                el(
                    "p",
                    attrs = emptyMap(),
                    el(
                        "a",
                        attrs = mapOf("class" to "note-d", "href" to "xnotes.xhtml#n.0001.1.r"),
                        el("sup", attrs = emptyMap(), text("[1]")),
                    ),
                ),
            ),
        )
        val target = wired(
            el(
                "body",
                attrs = emptyMap(),
                el("p", attrs = mapOf("class" to "endnote"), el("a", attrs = mapOf("id" to "n.0001.1.r")), text("尾注正文")),
            ),
        )
        val sourceAnchor = anchorOf(source, "xnotes.xhtml#n.0001.1.r")
        assertTrue(Footnotes.isFootnoteReference(sourceAnchor, target, "n.0001.1.r"))
        assertEquals(FootnoteContent("尾注正文"), Footnotes.extractContent(target, "n.0001.1.r"))
    }

    @Test
    fun `ordinary in-book link is not a footnote`() {
        val source = wired(
            el(
                "body",
                attrs = emptyMap(),
                el(
                    "p",
                    attrs = emptyMap(),
                    el("a", attrs = mapOf("href" to "ch2.xhtml#sec1"), text("下一节")),
                ),
            ),
        )
        val target = wired(
            el(
                "body",
                attrs = emptyMap(),
                el("p", attrs = mapOf("id" to "sec1"), text("普通正文。")),
            ),
        )
        val sourceAnchor = anchorOf(source, "ch2.xhtml#sec1")
        assertFalse(Footnotes.isFootnoteReference(sourceAnchor, target, "sec1"))
        assertFalse(Footnotes.isFootnoteReference(sourceAnchor, target, null))
        assertNull(Footnotes.extractContent(target, "missing"))
    }

    @Test
    fun `hidden nodes and ruby annotations are skipped and br breaks lines`() {
        val target = wired(
            el(
                "body",
                attrs = emptyMap(),
                el(
                    "p",
                    attrs = mapOf("class" to "note"),
                    el("a", attrs = mapOf("id" to "fn1")),
                    el("span", attrs = mapOf("style" to "display:none"), text("隐藏")),
                    el("span", attrs = mapOf("aria-hidden" to "true"), text("也隐藏")),
                    text("正文"),
                    el("br"),
                    text("第二行"),
                    el("ruby", attrs = emptyMap(), text("汉"), el("rt", attrs = emptyMap(), text("han"))),
                    el("script", attrs = emptyMap(), text("bad()")),
                ),
            ),
        )
        assertEquals(FootnoteContent("正文\n第二行汉"), Footnotes.extractContent(target, "fn1"))
    }

    @Test
    fun `ordinary heading id n1 is not mistaken for a note anchor`() {
        val source = wired(
            el(
                "body",
                attrs = emptyMap(),
                el("p", attrs = emptyMap(), el("a", attrs = mapOf("href" to "ch2.xhtml#n1"), text("下一节"))),
            ),
        )
        val target = wired(
            el(
                "body",
                attrs = emptyMap(),
                el("h2", attrs = mapOf("id" to "n1"), text("下一节")),
            ),
        )
        val sourceAnchor = anchorOf(source, "ch2.xhtml#n1")
        assertFalse(Footnotes.isFootnoteReference(sourceAnchor, target, "n1"))
    }

    @Test
    fun `superscript reference to plain paragraph falls back to footnote`() {
        val source = wired(
            el(
                "body",
                attrs = emptyMap(),
                el(
                    "p",
                    attrs = emptyMap(),
                    el(
                        "a",
                        attrs = mapOf("href" to "ch1.xhtml#fn2"),
                        el("sup", attrs = emptyMap(), text("[2]")),
                    ),
                ),
            ),
        )
        val target = wired(
            el(
                "body",
                attrs = emptyMap(),
                el("p", attrs = mapOf("id" to "fn2"), text("一条没有注记 class 的注文。")),
            ),
        )
        val sourceAnchor = anchorOf(source, "ch1.xhtml#fn2")
        assertTrue(Footnotes.isFootnoteReference(sourceAnchor, target, "fn2"))
        assertNotNull(Footnotes.extractContent(target, "fn2"))
    }
}
