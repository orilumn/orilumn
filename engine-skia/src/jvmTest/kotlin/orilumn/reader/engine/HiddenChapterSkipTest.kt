package orilumn.reader.engine

import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.text.TypographicProfile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 书里用 CSS `display:none` 隐藏的导航/标记章（解析树仍有文字，排版后 lineCount == 0）
 * 不能被翻页/邻章/章首跳转当作内容章落位，否则会停在一张既无内容又无纹理的空白页上。
 *
 * 现场：《克苏鲁神话》ch2 `Landmarks` 的 4 条链接被 `.calibre5 { display: none }` 隐藏，
 * 从目录下一页翻入时落在这一张空页上。
 */
class HiddenChapterSkipTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var controller: BookDocumentController? = null

    @After
    fun tearDown() {
        controller?.close()
        controller = null
    }

    @Test
    fun `flips and chapter jumps skip CSS-hidden empty chapters`() = runBlocking {
        val c = openBook()
        val hidden = c.ensureChapterLayout(1, 0) ?: error("no hidden chapter layout")
        assertTrue(
            "precondition: hidden nav still carries text in the parsed tree",
            hidden.markup!!.hasVisibleContent(),
        )
        assertEquals("precondition: hidden nav lays out zero drawable lines", 0, hidden.layout!!.lineCount)

        val ch0 = c.openChapterStart(0)?.second ?: error("no ch0 page")
        val forward = c.findAdjacentPage(0, ch0, 1) ?: error("no forward flip target")
        assertEquals("forward flip must skip the hidden chapter", 2, forward.first)
        assertEquals("flip lands on a drawable page", true, forward.second.firstLine >= 0)

        val ch2 = c.openChapterStart(2)?.second ?: error("no ch2 page")
        val backward = c.findAdjacentPage(2, ch2, -1) ?: error("no backward flip target")
        assertEquals("backward flip must skip the hidden chapter", 0, backward.first)

        assertEquals("neighbor jump must skip the hidden chapter", 2, c.neighborChapterStart(0, 1)?.first)
        assertEquals("chapter-start jump must skip the hidden chapter", 2, c.openChapterStart(1)?.first)
    }

    @Test
    fun `hidden chapter counts as zero pages in book page numbers`() = runBlocking {
        val c = openBook()
        val ch0 = c.ensureChapterLayout(0, 0) ?: error("no ch0 layout")
        val hidden = c.ensureChapterLayout(1, 0) ?: error("no hidden layout")
        val ch2 = c.ensureChapterLayout(2, 0) ?: error("no ch2 layout")
        assertEquals("precondition: hidden chapter still has one placeholder slice", 1, hidden.pageSlices.size)
        assertEquals(1, ch0.pageSlices.size)
        assertEquals(1, ch2.pageSlices.size)

        assertEquals("total pages must exclude the hidden chapter", 2, c.bookTotalPages())
        val ch2Page = c.bookPageNumber(2, ch2.pageSlices.first()) ?: error("no page number for ch2")
        assertEquals("pages after a hidden chapter must not be offset by it", 2, ch2Page.index)
        assertEquals(2, ch2Page.total)

        val paginationDir = File(temp.root, "cache/pagination/book_7")
        val hiddenTables = paginationDir.listFiles()?.filter { it.name.startsWith("1_") }.orEmpty()
        assertTrue("hidden zero-line chapter must not persist a pagination table", hiddenTables.isEmpty())
    }

    private suspend fun openBook(): BookDocumentController {
        val book = temp.newFile("hidden-chapter.epub")
        writeEpub(book)
        val c = BookDocumentController(
            reader = ZipEpubResourceReader(book.absolutePath),
            layouter = BoxChapterLayouter(),
            profile = TypographicProfile.build(ReaderSettings.DEFAULT),
        )
        c.cacheRoot = temp.newFolder("cache").absolutePath.toPath()
        controller = c
        assertTrue(c.open(7L, saved = null))
        c.setViewport(720, 1280)
        return c
    }

    private fun writeEpub(target: File) {
        val container = """<?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                <rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>"""
        val opf = """<?xml version="1.0"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>HIDDEN-CHAPTER</dc:title><dc:identifier id="bookid">urn:test:hidden-chapter</dc:identifier>
                </metadata>
                <manifest>
                    <item id="c0" href="Text/c0.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c1" href="Text/c1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="Text/c2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="css" href="style.css" media-type="text/css"/>
                </manifest>
                <spine><itemref idref="c0"/><itemref idref="c1"/><itemref idref="c2"/></spine>
            </package>"""
        fun chapter(body: String) = """<?xml version="1.0" encoding="utf-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml"><head>
            <link rel="stylesheet" type="text/css" href="../style.css"/>
            </head><body>$body</body></html>"""
        ZipOutputStream(target.outputStream()).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip")
            put("META-INF/container.xml", container)
            put("OEBPS/package.opf", opf)
            put("OEBPS/style.css", ".calibre5 { display: none; }")
            put("OEBPS/Text/c0.xhtml", chapter("<p>Chapter zero text.</p>"))
            put(
                "OEBPS/Text/c1.xhtml",
                chapter(
                    "<nav class=\"calibre5\" hidden=\"\">" +
                        "<a href=\"c0.xhtml\">Contents</a><a href=\"c2.xhtml\">Start</a></nav>",
                ),
            )
            put("OEBPS/Text/c2.xhtml", chapter("<p>Chapter two text.</p>"))
        }
    }
}
