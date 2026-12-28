package orilumn.reader.data.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import orilumn.reader.data.revision.TextRevision

class DerivedMarkerTest {

    private fun rev(
        uuid: String,
        chapter: Int = 0,
        start: Int = 0,
        end: Int = 1,
        text: String = "X",
        original: String = "H",
    ) = TextRevision(
        bookId = 1, chapter = chapter, charStart = start, charEnd = end,
        text = text, originalText = original, editedText = text, uuid = uuid,
    )

    @Test
    fun revisionSetHashIsOrderIndependent() {
        val a = listOf(rev("u1"), rev("u2", start = 2, end = 3, text = "Y"))
        val b = listOf(rev("u2", start = 2, end = 3, text = "Y"), rev("u1"))
        assertEquals(revisionSetHash(a), revisionSetHash(b))
        assertEquals(revisionSetHash(a), revisionSetHash(a))
    }

    @Test
    fun changingOneRevisionChangesHash() {
        val base = listOf(rev("u1"))
        assertNotEquals(revisionSetHash(base), revisionSetHash(listOf(rev("u1", text = "Z"))))
        val two = listOf(rev("u1"), rev("u2"))
        assertNotEquals(revisionSetHash(base), revisionSetHash(two))
    }

    @Test
    fun chapterFingerprintDistinguishesTextChange() {
        val bytes = "<p>Hello world</p>".toByteArray()
        val fp1 = chapterFingerprint(bytes, "Hello world")
        val fp2 = chapterFingerprint(bytes, "Hello   world\n")
        assertEquals(fp1.textHash, fp2.textHash)
        assertNotEquals(fp1.textHash, chapterFingerprint(bytes, "Hello brave world").textHash)
        assertEquals(fp1.crc32Hex, crc32Hex(bytes))
    }

    @Test
    fun derivedFingerprintSameSetUpdatesChangedSetIsNew() {
        val existing = listOf(BookLineage(id = 1, sourceUid = "book-1", derivedFromUid = "book-1", revisionSetHash = "abc"))
        val same = EpubFingerprint("T", null, null, derivedFromUid = "book-1", revisionSetHash = "abc")
        val changed = EpubFingerprint("T", null, null, derivedFromUid = "book-1", revisionSetHash = "def")
        assertEquals(ImportDecision.UpdateDerived, classifyImport(same, existing))
        assertEquals(ImportDecision.NewDerived, classifyImport(changed, existing))
    }

    @Test
    fun plainFingerprintFallsBackToTitleAuthorMatch() {
        val fp = EpubFingerprint("T", "A", null)
        val hit = BookLineage(id = 2, sourceUid = null, derivedFromUid = null, revisionSetHash = null)
        assertEquals(ImportDecision.TitleAuthorMatch, classifyImport(fp, emptyList(), titleAuthorMatch = hit))
        assertEquals(ImportDecision.New, classifyImport(fp, emptyList()))
    }
}
