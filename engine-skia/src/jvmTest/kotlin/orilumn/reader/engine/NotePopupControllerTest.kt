package orilumn.reader.engine

import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.text.TypographicProfile
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 自家弹注的控制器口径（P3-3）：aside 判隐藏后进章文本排除（读回指纹快路径），
 * 点按 noteref 出弹窗内容、普通链接不受影响。
 */
class NotePopupControllerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var controller: BookDocumentController? = null

    @After
    fun tearDown() {
        controller?.close()
    }

    private val chapter =
        "<html><body>" +
        "<p>Hello<a class=\"orilumn-note-ref\" id=\"orilumn-ref-u1\" epub:type=\"noteref\" role=\"doc-noteref\" href=\"#orilumn-note-u1\"><sup>[1]</sup></a> world</p>" +
        "<p>see<a href=\"#n1\">[2]</a>note</p>" +
        "<aside class=\"orilumn-note\" id=\"orilumn-note-u1\" epub:type=\"footnote\" role=\"doc-footnote\">" +
        "<p><a class=\"orilumn-note-back\" href=\"#orilumn-ref-u1\" role=\"doc-backlink\">↩</a> <q>Hello</q> 批注文字</p>" +
        "</aside>" +
        "</body></html>"

    @Test
    fun `own aside leaves the chapter text and noteref taps pop`() = runBlocking {
        val c = openBook()
        assertNotNull(c.ensureChapterLayout(0, 0))
        // 自家 aside 不进正文流：进章文本只有正文 + 标记文字。
        assertEquals("Hello[1] worldsee[2]note", c.chapterText(0))

        // 点按自家 noteref（"[1]" 的 "1"，偏移 6）→ 弹窗内容（摘录 + 批注）。
        val popup = c.notePopupAt(0, 6)
        assertNotNull("noteref 点按应出弹窗", popup)
        assertEquals("Hello", popup!!.excerpt)
        assertEquals("批注文字", popup.note)

        // 普通文字（无链接）→ null。
        assertNull(c.notePopupAt(0, 1))

        // 书自带脚注链接（href="#n1"，章里没有对应自家 aside）→ 不弹窗，仍走普通链接。
        assertNull("书自带脚注不弹自家弹窗", c.notePopupAt(0, 18))
        assertNotNull("书自带脚注仍可按普通链接解析", c.linkTargetAt(0, 18))
    }

    private suspend fun openBook(): BookDocumentController {
        val book = temp.newFile("note-popup.epub")
        writeEpub(book)
        val c = BookDocumentController(
            reader = ZipEpubResourceReader(book.absolutePath),
            layouter = BoxChapterLayouter(),
            profile = TypographicProfile.build(ReaderSettings.DEFAULT),
        )
        c.cacheRoot = temp.newFolder("cache").absolutePath.toPath()
        controller = c
        assertTrue(c.open(1L, saved = null))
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
                    <dc:title>POPUP</dc:title><dc:identifier id="bookid">urn:test:note-popup</dc:identifier>
                </metadata>
                <manifest><item id="c0" href="Text/c0.xhtml" media-type="application/xhtml+xml"/></manifest>
                <spine><itemref idref="c0"/></spine>
            </package>"""
        ZipOutputStream(target.outputStream()).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip")
            put("META-INF/container.xml", container)
            put("OEBPS/package.opf", opf)
            put("OEBPS/Text/c0.xhtml", chapter)
        }
    }
}