package orilumn.reader.engine

import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.text.LayoutParamKey
import orilumn.reader.engine.text.TypographicProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
 * Probe（页数/页码停住）：面板期间被推迟的**本章** B1，关面板后必须补派。
 *
 * 现场（平板 2026-12-15，ch373 改批注）：改批注 ⇒ 本章表被删、临时会话重建；面板开着 ⇒
 * `page-count repair deferred by panel reason=revision` + `canonical deferred (panel open) ch=373`。
 * 关面板时版式指纹没变（`changed=false`），于是只走 [BookDocumentController.resumeDeferredPageCounts]
 * → `repairMissingPageCounts`；而它用 [BookDocumentController] 的 `b2MissingPageCounts` 选缺章，
 * 那条判据**跳过当前章**、也跳过有临时会话的章——本章自己既是当前章又是临时会话 ⇒ 缺章集合为空，
 * 补排直接返回，谁也不再派本章 B1。此后本章既没有磁盘表，也没有会话正典副本：页数/页码一直停住。
 *
 * 本测试钉住修法：解抑（关面板 / 结束视口手势）时，若眼前这一章是「临时会话在活 + 还没有正典表」，
 * 就补派它的 B1；表一到，页码照既有正典口径立刻出数（临时表本身不需要页号）。
 */
class DisplayedChapterCanonicalResumeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var controller: BookDocumentController? = null
    private val viewW = 720
    private val viewH = 1280

    @After
    fun tearDown() {
        controller?.close()
        controller = null
    }

    @Test
    fun `closing the panel dispatches the displayed chapter canonical pass`() = runBlocking {
        val c = newController()
        // 面板先"开着"再开书：本章从出生起就只有临时表，永远不会自己去派 B1。
        c.deferCanonical = true
        assertTrue(c.open(51L, saved = null))
        c.setViewport(viewW, viewH)
        val slice = c.openChapterStart(0)?.also { assertEquals(0, it.first) }?.second
            ?: error("no start page")
        val unit = c.unitAt(0) ?: error("no ch0")
        assertNotNull("fixture must take the TEMP path", unit.inProgress)
        assertNull("panel open must suppress the canonical pass", unit.paginationTable)
        // 正典表还没有 ⇒ 章内页号判不出 ⇒ 页码留白（修前停住的就是这一段）。
        assertNull(c.bookPageNumber(0, slice))
        assertNull("whole-book total must stay unknown", c.bookTotalPages())

        val gate = PanelRelayoutGate(c, "Orilumn.Test")
        // 指纹要在视口就绪后快照（与真实「开面板」同序），否则关面板会被误判成版面变了。
        gate.onPanelOpen()
        // 关面板：版面没变 ⇒ 不跑整书重排；被推迟的本章 B1 由 resumeDeferredPageCounts 补派。
        assertNull("layout unchanged ⇒ no whole-book relayout", gate.onPanelClose(0, slice.charStart))

        withTimeout(20_000) {
            while (unit.paginationTable?.paramHash != paramHash()) delay(20)
        }
        assertTrue("B1 must land the chapter's canonical table", unit.paginationTable!!.totalPages > 0)
        assertNotNull("chapter page count must be recorded", c.bookTotalPages())
        assertNotNull(
            "page number must come back on the canonical table without temp-page bookkeeping",
            c.bookPageNumber(0, slice),
        )
    }

    private fun paramHash(): Long {
        val profile = TypographicProfile.build(ReaderSettings.DEFAULT)
        val contentW = (viewW - profile.marginLeft - profile.marginRight).coerceAtLeast(16)
        val contentH = (viewH - profile.marginTop - profile.marginBottom).coerceAtLeast(16)
        return LayoutParamKey.fromProfile(profile, contentW, contentH).hash()
    }

    private suspend fun newController(): BookDocumentController {
        val book = temp.newFile("displayed-canonical.epub")
        writeEpub(book)
        val c = BookDocumentController(
            reader = ZipEpubResourceReader(book.absolutePath),
            layouter = BoxChapterLayouter(),
            profile = TypographicProfile.build(ReaderSettings.DEFAULT),
        )
        c.cacheRoot = temp.newFolder("cache").absolutePath.toPath()
        controller = c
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
                    <dc:title>RESUME-DISPLAYED</dc:title><dc:identifier id="bookid">urn:test:resume-displayed</dc:identifier>
                </metadata>
                <manifest><item id="c1" href="Text/c1.xhtml" media-type="application/xhtml+xml"/></manifest>
                <spine><itemref idref="c1"/></spine>
            </package>"""
        // 大章（> SMALL_CHAPTER_BLOCKS = 120 块 ⇒ 前台走 TEMP 锚点流、后台才有 B1）。
        val body = (1..300).joinToString("\n") { p ->
            "<p>Paragraph $p. " +
                "some filler text for measuring line wraps and page breaks. ".repeat(3) + "</p>"
        }
        ZipOutputStream(target.outputStream()).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip")
            put("META-INF/container.xml", container)
            put("OEBPS/package.opf", opf)
            put("OEBPS/Text/c1.xhtml", "<html><body><h1>Chapter 0</h1>$body</body></html>")
        }
    }
}
