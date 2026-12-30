package orilumn.reader.engine

import orilumn.reader.data.book.BookReadingState
import orilumn.reader.data.epub.EpubResourceReader
import orilumn.reader.data.read.ReadingLocatorCodec
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.revision.TextRevisionStore
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.text.TypographicProfile
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReviewReopenOriginalInsideRevisionTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val store = FakeRevisionStore()
    private val viewW = 720
    private val viewH = 1280

    private fun newController(): BookDocumentController {
        val c = BookDocumentController(
            reader = FakeReader(epubFiles()),
            layouter = BoxChapterLayouter(),
            profile = TypographicProfile.build(ReaderSettings.DEFAULT),
        )
        c.cacheRoot = temp.newFolder().absolutePath.toPath()
        c.textRevisionStore = store
        return c
    }

    @Test
    fun `review reopen converts an original char inside a revision with the replayed alignment`() = runBlocking {
        val probe = newController()
        assertTrue(probe.open(7L, saved = null))
        probe.setViewport(viewW, viewH)
        probe.ensureChapterLayout(0, 0) ?: error("no layout")
        val originalText = probe.chapterText(0) ?: error("no chapter text")
        assertTrue("fixture needs 100 chars", originalText.length >= 100)

        // 修订区间 [0,100)：新文字在原文前插入 7 字，原文其余保留。
        val inserted = "插入的新文字。".repeat(120)
        val revisionText = inserted + originalText.substring(0, 100)
        store.revisions = listOf(
            TextRevision(
                id = 1L,
                bookId = 7L,
                chapter = 0,
                charStart = 0,
                charEnd = 100,
                text = revisionText,
                originalText = originalText.substring(0, 100),
                editedText = revisionText,
                delta = inserted.length,
            ),
        )

        // 页首是区间内原文字（原书偏移 10）：审阅偏移应为 10 + 插入长度。
        val reopened = newController()
        val saved = BookReadingState(
            bookId = 7L,
            chapter = 0,
            locator = ReadingLocatorCodec.encode(0, 10),
        )
        assertTrue(reopened.open(7L, saved = saved, reviewMode = true))
        reopened.setViewport(viewW, viewH)
        val hit = reopened.locateStart() ?: error("no landing")
        val expected = 10 + inserted.length
        assertTrue(
            "landing must contain the review-space char $expected (was [${hit.second.charStart},${hit.second.charEnd}))",
            hit.second.charStart <= expected && expected < hit.second.charEnd,
        )
        assertTrue("landing must not be the first page", hit.second.charStart > 0)
        probe.close()
        reopened.close()
    }

    private fun epubFiles(): Map<String, ByteArray> {
        val container = """<?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                <rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>"""
        val opf = """<?xml version="1.0"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>REOPEN-ORIGINAL</dc:title><dc:identifier id="bookid">urn:test:reopen-original</dc:identifier>
                </metadata>
                <manifest><item id="c1" href="Text/c1.xhtml" media-type="application/xhtml+xml"/></manifest>
                <spine><itemref idref="c1"/></spine>
            </package>"""
        val body = (1..40).joinToString("\n") { p ->
            "<p>第 $p 段的普通正文，用来撑出足够多的页与块。" +
                "一些填充文字，让每一页都有足够内容可以断行。".repeat(2) + "</p>"
        }
        return mapOf(
            "META-INF/container.xml" to container.toByteArray(),
            "OEBPS/package.opf" to opf.toByteArray(),
            "OEBPS/Text/c1.xhtml" to ("<html><body><h1>Chapter 1</h1>" + body + "</body></html>").toByteArray(),
        )
    }

    private class FakeReader(files: Map<String, ByteArray>) : EpubResourceReader {
        private val normalized: Map<String, ByteArray> =
            files.entries.associate { normalizePath(it.key) to it.value }

        override fun entries(): Sequence<String> = normalized.keys.asSequence()
        override fun readText(path: String): String? = readBytes(path)?.toString(Charsets.UTF_8)
        override fun readBytes(path: String): ByteArray? = normalized[normalizePath(path)]
    }

    private class FakeRevisionStore : TextRevisionStore {
        var revisions: List<TextRevision> = emptyList()

        override suspend fun textRevisionsForChapter(bookId: Long, chapter: Int): List<TextRevision> =
            revisions.filter { it.bookId == bookId && it.chapter == chapter }

        override suspend fun textRevisionsForBook(bookId: Long): List<TextRevision> =
            revisions.filter { it.bookId == bookId }

        override suspend fun replaceTextRevisions(
            deletedIds: List<Long>,
            inserted: List<TextRevision>,
        ): List<TextRevision> = inserted

        override suspend fun fillLegacyRevisionSnapshot(
            id: Long,
            originalText: String,
            editedText: String,
        ) = Unit

        override suspend fun deleteTextRevision(id: Long) = Unit

        override suspend fun deleteTextRevisionsForBook(bookId: Long) = Unit
    }
}
