package orilumn.reader.engine.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import orilumn.reader.data.revision.TextRevision

class ChapterBakerTest {

    private fun rev(start: Int, end: Int, text: String, original: String) = TextRevision(
        bookId = 1, chapter = 0, charStart = start, charEnd = end,
        text = text, originalText = original, editedText = text,
    )

    @Test
    fun bakesSingleParagraphReplacement() {
        val xhtml = "<html><head><title>T</title></head><body><p>Hello world</p></body></html>"
        val result = ChapterBaker.bake(xhtml, listOf(rev(6, 11, "there", "world")))
        assertEquals(1, result.applied)
        assertEquals(0, result.skipped)
        assertTrue(result.xhtml.contains("<p>Hello there</p>"))
        assertTrue(result.xhtml.contains("<title>T</title>"))
    }

    @Test
    fun skipsRevisionWhenOriginalTextDoesNotMatch() {
        val xhtml = "<html><body><p>Hello world</p></body></html>"
        val result = ChapterBaker.bake(xhtml, listOf(rev(6, 11, "there", "planet")))
        assertEquals(0, result.applied)
        assertEquals(1, result.skipped)
        assertEquals(xhtml, result.xhtml)
    }

    @Test
    fun bakesAcrossTextNodes() {
        val xhtml = "<html><body><p>Hello <b>brave</b> world</p></body></html>"
        // plain text: "Hello brave world" (single spaces inside nodes preserved)
        val result = ChapterBaker.bake(xhtml, listOf(rev(6, 11, "bold", "brave")))
        assertEquals(1, result.applied)
        assertTrue(result.xhtml.contains("<b>bold</b>"))
    }

    @Test
    fun escapesReplacementText() {
        val xhtml = "<html><body><p>a &amp; b</p></body></html>"
        val result = ChapterBaker.bake(xhtml, listOf(rev(0, 1, "x < y", "a")))
        assertEquals(1, result.applied)
        assertTrue(result.xhtml.contains("x &lt; y"))
    }

    @Test
    fun whitespaceOnlyNodesDoNotCountTowardOffsets() {
        // 段间纯空白节点不计入偏移空间：plain = "onetwo"（无空格）。
        val xhtml = "<html><body><p>one</p>\n  <p>two</p></body></html>"
        val result = ChapterBaker.bake(xhtml, listOf(rev(3, 6, "2", "two")))
        assertEquals(1, result.applied)
        assertTrue(result.xhtml.contains("<p>2</p>"))
        // 按渲染口径带空格的 originalText 对不上，应跳过而非写错字。
        val spaced = ChapterBaker.bake(xhtml, listOf(rev(3, 7, "2", " two")))
        assertEquals(0, spaced.applied)
        assertEquals(1, spaced.skipped)
        assertEquals(xhtml, spaced.xhtml)
    }

    @Test
    fun bakesAcrossWhitespaceOnlyNode() {
        val xhtml = "<html><body><p>ab</p> <p>cd</p></body></html>"
        val result = ChapterBaker.bake(xhtml, listOf(rev(1, 3, "X", "bc")))
        assertEquals(1, result.applied)
        assertTrue(result.xhtml.contains("<p>aX</p>"))
        assertTrue(result.xhtml.contains("<p>d</p>"))
    }

    @Test
    fun matchesOriginalTextThroughEntities() {
        val xhtml = "<html><body><p>Fish &amp; Chips</p></body></html>"
        val result = ChapterBaker.bake(xhtml, listOf(rev(5, 6, "and", "&")))
        assertEquals(1, result.applied)
        assertTrue(result.xhtml.contains("Fish and Chips"))
    }

    @Test
    fun insertsAtEndOfChapter() {
        val xhtml = "<html><body><p>end</p></body></html>"
        val result = ChapterBaker.bake(xhtml, listOf(rev(3, 3, "!", "")))
        assertEquals(1, result.applied)
        assertTrue(result.xhtml.contains("<p>end!</p>"))
    }
}
