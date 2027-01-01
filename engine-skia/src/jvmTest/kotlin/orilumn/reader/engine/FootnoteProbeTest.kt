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

/** 脚注弹窗引擎口：点按位置命中脚注引用 → 抽取注文；普通内链不误判。 */
class FootnoteProbeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var controller: BookDocumentController? = null

    @After
    fun tearDown() {
        controller?.close()
    }

    @Test
    fun `footnoteAt extracts note text and leaves ordinary links to navigation`() = runBlocking {
        val c = openBook()
        val len = c.unitAt(0)!!.markup!!.textLength.toInt()
        val noteChar = (0 until len).firstOrNull {
            c.linkTargetAt(0, it) == LinkTarget.InBook(1, "footnote_1")
        } ?: error("footnote link not found")
        val ordinaryChar = (0 until len).firstOrNull {
            c.linkTargetAt(0, it) == LinkTarget.InBook(1, "target")
        } ?: error("ordinary link not found")

        assertEquals(FootnoteContent("注文第一行。"), c.footnoteAt(0, noteChar))
        assertNull("普通内链不该按脚注弹窗", c.footnoteAt(0, ordinaryChar))
        assertNull("同章自链不该按脚注弹窗", c.footnoteAt(0, (0 until len).first {
            c.linkTargetAt(0, it) == LinkTarget.InBook(0, "local")
        }))

        // 抽完注文仍能在原章内正常打开普通链接与版面。
        assertNotNull(c.openLinkTarget(LinkTarget.InBook(1, "target")))
    }

    private suspend fun openBook(): BookDocumentController {
        val book = temp.newFile("footnote-probe.epub")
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
        c.ensureChapterLayout(0, 0) ?: error("no first layout")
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
                    <dc:title>FOOTNOTE-PROBE</dc:title><dc:identifier id="bookid">urn:test:footnote-probe</dc:identifier>
                </metadata>
                <manifest>
                    <item id="c1" href="Text/c1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="Text/c2.xhtml" media-type="application/xhtml+xml"/>
                </manifest>
                <spine><itemref idref="c1"/><itemref idref="c2"/></spine>
            </package>"""
        val filler = (1..10).joinToString("") { p ->
            "<p>第 $p 段：这里是一些用来测量分页的正文，内容不长也不短。</p>"
        }
        val c1 = "<html><body><h1>第一章</h1>" +
            "<h2 id=\"local\">本级小节</h2>" +
            "<p>正文里带一个脚注引用" +
            "<sup><a id=\"noteref_1\" href=\"c2.xhtml#footnote_1\">1</a></sup>，" +
            "还有<a href=\"c2.xhtml#target\">普通链接</a>和<a href=\"#local\">同章链接</a>。</p>" +
            filler + "</body></html>"
        val c2 = "<html><body><h1>第二章</h1>" +
            "<p class=\"footnote\"><a id=\"footnote_1\" href=\"c1.xhtml#noteref_1\">1</a> 注文第一行。</p>" +
            "<h2 id=\"target\">目标节</h2><p>目标正文。</p>" + filler + "</body></html>"
        ZipOutputStream(target.outputStream()).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip")
            put("META-INF/container.xml", container)
            put("OEBPS/package.opf", opf)
            put("OEBPS/Text/c1.xhtml", c1)
            put("OEBPS/Text/c2.xhtml", c2)
        }
    }
}
