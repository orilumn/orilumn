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
}
