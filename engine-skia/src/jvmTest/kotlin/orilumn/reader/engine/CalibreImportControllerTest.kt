package orilumn.reader.engine

import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.revision.TextRevisionStore
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.text.TypographicProfile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Calibre 导入的引擎侧定位（可行性分析 §5 P4-4）：控制器公共入口在真实书上跑通——
 * 文档基准 CFI 落位、body 基准回退、坏输入/章越界回 null、无批注标记投影（原书空间）、
 * 修订章 fail-closed、缓存随版式参数与 markup 引用自校验。
 *
 * 定位算法本身由 `CalibrePositionResolverTest` 锁定；这里锁控制器接线（基准构建、守卫、缓存）。
 */
class CalibreImportControllerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var controller: BookDocumentController? = null

    private val store = FakeRevisionStore()

    @After
    fun tearDown() {
        controller?.close()
    }

    private suspend fun openBook(): BookDocumentController {
        val book = temp.newFile("calibre-import.epub")
        writeEpub(book)
        val c = BookDocumentController(
            reader = ZipEpubResourceReader(book.absolutePath),
            layouter = BoxChapterLayouter(),
            profile = TypographicProfile.build(ReaderSettings.DEFAULT),
        )
        c.cacheRoot = temp.newFolder("cache").absolutePath.toPath()
        controller = c
        c.textRevisionStore = store
        assertTrue(c.open(1L, saved = null))
        c.setViewport(720, 1280)
        c.ensureChapterLayout(0, 0) ?: error("no first layout")
        return c
    }

    @Test
    fun documentBasisResolves() = runBlocking {
        val c = openBook()
        // 前导 /2/4（document→html→body）：/2 = body 首元素（p），/1 = 首文本节点，偏移 6..11 = "world"。
        val range = c.resolveCalibreHighlight(0, "/2/4/2/1:6", "/2/4/2/1:11", "world")
        assertEquals("文档基准应落位", 6 until 11, range)
    }

    @Test
    fun bodyBasisFallsBack() = runBlocking {
        val c = openBook()
        // body 基准（无 document 前导）：解析器双基准回退兜住。
        val range = c.resolveCalibreHighlight(0, "/2/1:6", "/2/1:11", "world")
        assertEquals("body 基准应回退成功", 6 until 11, range)
    }

    @Test
    fun badInputsReturnNull() = runBlocking {
        val c = openBook()
        assertNull("章越界", c.resolveCalibreHighlight(5, "/2/4/2/1:6", "/2/4/2/1:11", "world"))
        assertNull("走不出树", c.resolveCalibreHighlight(0, "/2/4/9/1:0", "/2/4/9/1:3", "lo"))
        assertNull("摘录校验不符", c.resolveCalibreHighlight(0, "/2/4/2/1:6", "/2/4/2/1:11", "wrong"))
    }

    @Test
    fun projectionIsNoteFreeOriginalSpace() = runBlocking {
        val c = openBook()
        assertEquals("Hello world, beautiful world.", c.calibreChapterProjection(0))
        assertNull("章越界", c.calibreChapterProjection(5))
    }

    @Test
    fun revisionChapterFailsClosed() = runBlocking {
        val c = openBook()
        // 有文本修订的章：修订空间 ≠ 原书空间，CFI / 摘录都指着原书 → 一律不定位。
        store.revisions = listOf(
            TextRevision(
                id = 1L, bookId = 1L, chapter = 0,
                charStart = 6, charEnd = 11,
                text = "earth", originalText = "world", editedText = "earth", delta = 0,
            ),
        )
        c.reloadTextRevisions()
        assertNull("修订章不解析", c.resolveCalibreHighlight(0, "/2/4/2/1:6", "/2/4/2/1:11", "world"))
        assertNull("修订章不出投影", c.calibreChapterProjection(0))
    }

    @Test
    fun prepCacheStaysValidAcrossParamChange() = runBlocking {
        val c = openBook()
        assertEquals(6 until 11, c.resolveCalibreHighlight(0, "/2/4/2/1:6", "/2/4/2/1:11", "world"))
        // 同参重复调用：命中缓存，结果一致。
        assertEquals(6 until 11, c.resolveCalibreHighlight(0, "/2/4/2/1:6", "/2/4/2/1:11", "world"))
        // 版式参数变化：缓存自校验失效重建，落位不变（文本与宽度无关）。
        assertTrue(c.setViewport(800, 1280))
        assertEquals(6 until 11, c.resolveCalibreHighlight(0, "/2/4/2/1:6", "/2/4/2/1:11", "world"))
    }

    private fun writeEpub(target: File) {
        val container = """<?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                <rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>"""
        val opf = """<?xml version="1.0"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>CALIBRE-IMPORT</dc:title><dc:identifier id="bookid">urn:test:calibre-import</dc:identifier>
                </metadata>
                <manifest>
                    <item id="c1" href="Text/c1.xhtml" media-type="application/xhtml+xml"/>
                </manifest>
                <spine><itemref idref="c1"/></spine>
            </package>"""
        val html = "<html><body><p>Hello world, beautiful world.</p></body></html>"
        ZipOutputStream(target.outputStream()).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip")
            put("META-INF/container.xml", container)
            put("OEBPS/package.opf", opf)
            put("OEBPS/Text/c1.xhtml", html)
        }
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