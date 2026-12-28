package orilumn.reader.ui.filemanager

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import orilumn.reader.data.epub.EpubFingerprint
import orilumn.reader.data.epub.ImportDecision

class ImportInspectorDerivedTest {

    @Test
    fun `书库只有同名派生版时原书按新书处理`() = runBlocking {
        val books = listOf(
            ImportLibraryBook(
                id = 1,
                title = "天才俱乐部",
                author = "作者",
                filePath = "/lib/rev.epub",
                sourceUid = "uid-1",
                derivedFromUid = "uid-1",
                derivedEditionId = "ed-1",
            ),
        )
        val fingerprints = mapOf(
            "/orig.epub" to EpubFingerprint("天才俱乐部", "作者", 2_000L, uid = "uid-1"),
            "/rev.epub" to EpubFingerprint(
                "天才俱乐部", "作者", 3_000L, uid = "uid-1",
                derivedFromUid = "uid-1", derivedEditionId = "ed-1",
            ),
        )
        val inspection = inspectBookImports(
            paths = listOf("/rev.epub", "/orig.epub"),
            books = books,
            readFingerprint = { fingerprints[it] },
            readLibraryVersion = { 1_000L },
        )
        assertTrue(inspection.newer.isEmpty())
        assertTrue(inspection.older.isEmpty())
        assertEquals(listOf("/orig.epub"), inspection.fresh.map { it.path })
        assertEquals(listOf("/rev.epub"), inspection.derived.map { it.path })
        assertEquals(ImportDecision.UpdateDerived, inspection.derived.single().decision)
    }

    @Test
    fun `同书名同作者但 uid 不同的原书按新书处理`() = runBlocking {
        val books = listOf(
            ImportLibraryBook(
                id = 1,
                title = "天才俱乐部",
                author = "作者",
                filePath = "/lib/orig-1.epub",
                sourceUid = "uid-1",
            ),
        )
        val fingerprints = mapOf(
            "/lib/orig-1.epub" to EpubFingerprint("天才俱乐部", "作者", 1_000L, uid = "uid-1"),
            "/lib/orig-2.epub" to EpubFingerprint("天才俱乐部", "作者", 5_000L, uid = "uid-2"),
        )
        val inspection = inspectBookImports(
            paths = listOf("/lib/orig-2.epub"),
            books = books,
            readFingerprint = { fingerprints[it] },
            readLibraryVersion = { book -> fingerprints[book.filePath]?.versionAtMillis },
        )
        assertEquals(listOf("/lib/orig-2.epub"), inspection.fresh.map { it.path })
        assertTrue(inspection.newer.isEmpty())
        assertTrue(inspection.older.isEmpty())
        assertTrue(inspection.derived.isEmpty())
    }

    @Test
    fun `原书与原书谱系比较而不与同名派生版混用`() = runBlocking {
        val books = listOf(
            ImportLibraryBook(
                id = 2,
                title = "天才俱乐部",
                author = "作者",
                filePath = "/lib/rev.epub",
                sourceUid = "uid-1",
                derivedFromUid = "uid-1",
                derivedEditionId = "ed-1",
            ),
            ImportLibraryBook(
                id = 1,
                title = "天才俱乐部",
                author = "作者",
                filePath = "/lib/orig.epub",
                sourceUid = "uid-1",
            ),
        )
        val fingerprints = mapOf(
            "/lib/orig.epub" to EpubFingerprint("天才俱乐部", "作者", 1_000L, uid = "uid-1"),
            "/new-orig.epub" to EpubFingerprint("天才俱乐部", "作者", 5_000L, uid = "uid-1"),
            "/rev.epub" to EpubFingerprint(
                "天才俱乐部", "作者", 3_000L, uid = "uid-1",
                derivedFromUid = "uid-1", derivedEditionId = "ed-1",
            ),
        )
        val inspection = inspectBookImports(
            paths = listOf("/new-orig.epub", "/rev.epub"),
            books = books,
            readFingerprint = { fingerprints[it] },
            readLibraryVersion = { book -> fingerprints[book.filePath]?.versionAtMillis },
        )
        assertEquals(listOf("/new-orig.epub"), inspection.newer.map { it.path })
        assertTrue(inspection.older.isEmpty())
        assertTrue(inspection.fresh.isEmpty())
        assertEquals(listOf("/rev.epub"), inspection.derived.map { it.path })
        assertEquals(ImportDecision.UpdateDerived, inspection.derived.single().decision)
    }
}
