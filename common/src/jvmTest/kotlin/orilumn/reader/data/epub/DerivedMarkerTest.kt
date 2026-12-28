package orilumn.reader.data.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DerivedMarkerTest {

    @Test
    fun derivedEditionIdIsFreshUuidEachTime() {
        val a = newDerivedEditionId()
        val b = newDerivedEditionId()
        assertEquals(36, a.length)
        assertEquals('4', a[14])
        assertTrue(a[19] == '8' || a[19] == '9' || a[19] == 'a' || a[19] == 'b')
        assertNotEquals(a, b)
    }

    @Test
    fun derivedFingerprintSameEditionIdUpdatesDifferentIdIsNew() {
        val existing = listOf(
            BookLineage(id = 1, sourceUid = "book-1", derivedFromUid = "book-1", derivedEditionId = "ed-1"),
        )
        val same = EpubFingerprint(
            "T", null, null, uid = "book-1", derivedFromUid = "book-1", derivedEditionId = "ed-1",
        )
        val changed = EpubFingerprint(
            "T", null, null, uid = "book-1", derivedFromUid = "book-1", derivedEditionId = "ed-2",
        )
        assertEquals(ImportDecision.UpdateDerived, classifyImport(same, existing))
        assertEquals(ImportDecision.NewDerived, classifyImport(changed, existing))
    }

    @Test
    fun importedBookTitleAddsNextRevisionNumberForOtherEditions() {
        val original = ImportBookKey("T", "A", uid = "book-1")
        val derived = EpubFingerprint(
            "T", "A", null, uid = "book-1", derivedFromUid = "book-1", derivedEditionId = "ed-1",
        )
        assertEquals("T", importedBookTitle(derived, emptyList()))
        assertEquals("T R1", importedBookTitle(derived, listOf(original)))
        val firstDerived = ImportBookKey(
            "T R1", "A", uid = "book-1", derivedFromUid = "book-1", derivedEditionId = "ed-0",
        )
        assertEquals("T R2", importedBookTitle(derived, listOf(original, firstDerived)))
        assertEquals(
            "T R3",
            importedBookTitle(
                derived,
                listOf(
                    original,
                    firstDerived,
                    ImportBookKey("T R2", "A", uid = "book-1", derivedFromUid = "book-1", derivedEditionId = "ed-x"),
                ),
            ),
        )
    }

    @Test
    fun importedBookTitleNumbersSecondRevisionWhenOnlyRevisionExistsAndKeepsOriginal() {
        val derivedExisting = ImportBookKey(
            "T", "A", uid = "book-1", derivedFromUid = "book-1", derivedEditionId = "ed-1",
        )
        val secondDerived = EpubFingerprint(
            "T", "A", null, uid = "book-1", derivedFromUid = "book-1", derivedEditionId = "ed-2",
        )
        val original = EpubFingerprint("T", "A", null, uid = "book-1")
        assertEquals("T R1", importedBookTitle(secondDerived, listOf(derivedExisting)))
        assertEquals("T", importedBookTitle(original, listOf(derivedExisting)))
    }

    @Test
    fun importedBookTitleIgnoresSameEditionAndDifferentBook() {
        val original = ImportBookKey("T", "A", uid = "book-1")
        val derived = EpubFingerprint(
            "T", "A", null, uid = "book-1", derivedFromUid = "book-1", derivedEditionId = "ed-1",
        )
        assertEquals(
            "T",
            importedBookTitle(
                derived,
                listOf(ImportBookKey("T", "A", uid = "book-1", derivedFromUid = "book-1", derivedEditionId = "ed-1")),
            ),
        )
        assertEquals("T", importedBookTitle(derived, listOf(ImportBookKey("T", "A", uid = "book-2"))))
        assertEquals("T", importedBookTitle(derived, listOf(ImportBookKey("T", "B", uid = "book-2"))))
    }

    @Test
    fun plainFingerprintFallsBackToTitleAuthorMatch() {
        val fp = EpubFingerprint("T", "A", null)
        val hit = BookLineage(id = 2, sourceUid = null, derivedFromUid = null, derivedEditionId = null)
        assertEquals(ImportDecision.TitleAuthorMatch, classifyImport(fp, emptyList(), titleAuthorMatch = hit))
        assertEquals(ImportDecision.New, classifyImport(fp, emptyList()))
    }

    @Test
    fun plainFingerprintWithDifferentUidsDoesNotFallBackToTitleAuthor() {
        val existing = listOf(
            BookLineage(id = 1, sourceUid = "book-1", derivedFromUid = null, derivedEditionId = null),
        )
        val fp = EpubFingerprint("T", "A", null, uid = "book-2")
        val titleMatch = BookLineage(id = 1, sourceUid = "book-1", derivedFromUid = null, derivedEditionId = null)
        assertEquals(ImportDecision.New, classifyImport(fp, existing, titleAuthorMatch = titleMatch))
        assertFalse(fp.importKey.isSameAs(existing.single().let {
            ImportBookKey("T", "A", it.sourceUid, it.derivedFromUid, it.derivedEditionId)
        }))
    }

    @Test
    fun plainFingerprintWithSameUidMatchesEvenWhenTitleDiffers() {
        val existing = listOf(
            BookLineage(id = 1, sourceUid = "book-1", derivedFromUid = null, derivedEditionId = null),
        )
        val fp = EpubFingerprint("另一书名", "另一作者", null, uid = "book-1")
        assertEquals(ImportDecision.UidMatch, classifyImport(fp, existing))
        assertTrue(fp.importKey.isSameAs(ImportBookKey("T", "A", "book-1", null, null)))
    }

    @Test
    fun plainFingerprintWithUidMayBackfillLegacyRecordWithoutUidByTitleAuthor() {
        val legacy = BookLineage(id = 1, sourceUid = null, derivedFromUid = null, derivedEditionId = null)
        val fp = EpubFingerprint("T", "A", null, uid = "book-1")
        assertEquals(ImportDecision.TitleAuthorMatch, classifyImport(fp, listOf(legacy), titleAuthorMatch = legacy))
    }

    @Test
    fun derivedFromBookIdPointsToSameUidOriginalOnly() {
        val original = BookLineage(id = 7, sourceUid = "book-1", derivedFromUid = null, derivedEditionId = null)
        val derived = EpubFingerprint(
            "T", "A", null, uid = "book-1", derivedFromUid = "book-1", derivedEditionId = "ed-1",
        )
        val plain = EpubFingerprint("T", "A", null, uid = "book-1")
        assertEquals(7L, derivedFromBookIdFor(derived, selfId = 9, books = listOf(original)))
        assertEquals(null, derivedFromBookIdFor(derived, selfId = 7, books = listOf(original)))
        assertEquals(null, derivedFromBookIdFor(plain, selfId = 9, books = listOf(original)))
        val otherDerived = original.copy(id = 8, derivedFromUid = "book-1", derivedEditionId = "ed-0")
        assertEquals(7L, derivedFromBookIdFor(derived, selfId = 9, books = listOf(otherDerived, original)))
    }

    @Test
    fun plainFingerprintNeverMatchesDerivedLineage() {
        val fp = EpubFingerprint("T", "A", null, uid = "book-1")
        val derived = BookLineage(
            id = 1, sourceUid = "book-1", derivedFromUid = "book-1", derivedEditionId = "abc",
        )
        assertEquals(ImportDecision.New, classifyImport(fp, listOf(derived), titleAuthorMatch = derived))
    }
}
