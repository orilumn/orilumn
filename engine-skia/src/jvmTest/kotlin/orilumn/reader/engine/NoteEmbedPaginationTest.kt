package orilumn.reader.engine

import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.text.TypographicProfile
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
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
 * 批注嵌入落进**分页表与页面行**（`docs/批注嵌入段落-实施方案.md` §3.4/§5.1）。
 *
 * ## 锁什么
 *
 * 推来批注后，本章要重新分页，并且**屏幕上的行**必须真的带上批注字。只让整章文本投影
 * （`scheduleChapterTextProjection` 那条轻路径）带上批注是不够的：分页表与行窗由整章全量排版
 * 产出，那条路若还走旧的一次性 `layouter.layout()`（内部按无批注 prepare 排），页表字符数会
 * 比投影少掉批注长度，页首字符整体对不上，屏幕上既没有批注字、旁注气泡又已按「已嵌入」让位，
 * 读者看到的就是「批注全没了」。短章（前台整章全量）与大章（锚点临时表）两条路都锁。
 */
class NoteEmbedPaginationTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var controller: BookDocumentController? = null

    @After
    fun tearDown() {
        controller?.close()
    }

    @Test
    fun `短章推批注后页表与页面行都带上批注字`() = runBlocking {
        val c = openBook(paragraphs = 8)
        val unit = c.ensureChapterLayout(0, 0) ?: error("no layout")
        val before = unit.paginationTable ?: error("no table")
        val baseChars = before.totalChars
        val baseText = c.chapterText(0) ?: error("no chapter text")
        assertTrue("探针字不该在推批注之前出现", !baseText.contains(NOTE))

        val anchor = (baseChars / 3).coerceAtLeast(1)
        c.setNoteEmbedEnabled(true)
        val push = c.setChapterNotes(
            0,
            listOf(
                NoteSpec(
                    key = 1, text = NOTE, charStart = (anchor - 1).coerceAtLeast(0), charEnd = anchor,
                    style = NoteEmbedStyle(fontPx = 12f),
                ),
            ),
        )
        assertEquals(NotePush.RELAYOUT, push)

        val landed = c.relayoutAfterNoteChange(0, 0) ?: error("no landing")
        val after = c.unitAt(0)?.paginationTable ?: error("no table after push")
        assertEquals("页表字符数必须含批注长度（否则页首字符与投影错位）", baseChars + NOTE.length, after.totalChars)
        // 覆盖层按这张表让位：它非空 ⇒ 气泡不再画。版式落地后它才该非空。
        assertEquals(setOf(1L), c.embeddedNoteIds(0))
        val lines = c.pageLines(0, landed.second).orEmpty()
        assertTrue("屏幕上的行必须含批注字，实际=[${lines.joinToString("") { it.text }}]",
            lines.joinToString("") { it.text }.contains(NOTE))
        assertTrue(c.chapterText(0)!!.contains(NOTE))
    }

    @Test
    fun `大章锚点临时页也带上批注字`() = runBlocking {
        // 超过短章阈值（120 块）：走锚点临时表，而不是前台整章全量。
        val c = openBook(paragraphs = 140)
        val unit = c.ensureChapterLayout(0, 0) ?: error("no layout")
        assertTrue("大章应走锚点临时表（没有整章表）", unit.paginationTable == null)
        val baseText = c.chapterText(0).orEmpty()
        assertTrue("探针字不该在推批注之前出现", !baseText.contains(NOTE))

        c.setNoteEmbedEnabled(true)
        val push = c.setChapterNotes(
            0,
            listOf(
                NoteSpec(
                    key = 1, text = NOTE, charStart = 0, charEnd = 5,
                    style = NoteEmbedStyle(fontPx = 12f),
                ),
            ),
        )
        assertEquals(NotePush.RELAYOUT, push)

        val landed = c.relayoutAfterNoteChange(0, 0) ?: error("no landing")
        assertTrue(c.chapterText(0)!!.contains(NOTE))
        val drawn = c.pageLines(0, landed.second).orEmpty().joinToString("") { it.text }
        assertTrue("锚点临时页的行必须含批注字，实际=[$drawn]", drawn.contains(NOTE))
    }

    private suspend fun openBook(paragraphs: Int): BookDocumentController {
        val book = temp.newFile("note-embed-$paragraphs.epub")
        writeEpub(book, paragraphs)
        val c = BookDocumentController(
            reader = ZipEpubResourceReader(book.absolutePath),
            layouter = BoxChapterLayouter(),
            profile = TypographicProfile.build(ReaderSettings.DEFAULT),
        )
        c.cacheRoot = temp.newFolder("cache-$paragraphs").absolutePath.toPath()
        controller = c
        assertTrue(c.open(1L, saved = null))
        c.setViewport(720, 1280)
        return c
    }

    private fun writeEpub(target: File, paragraphs: Int) {
        val container = """<?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                <rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>"""
        val opf = """<?xml version="1.0"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>NOTE</dc:title><dc:identifier id="bookid">urn:test:note-embed</dc:identifier>
                </metadata>
                <manifest>
                    <item id="c1" href="Text/c1.xhtml" media-type="application/xhtml+xml"/>
                </manifest>
                <spine><itemref idref="c1"/></spine>
            </package>"""
        val body = (1..paragraphs).joinToString("\n") { p ->
            "<p>第 $p 段：一二三四五六七八九十，这里是一些用来测量的正文。</p>"
        }
        val html = "<html><body><h1>批注嵌入</h1>$body</body></html>"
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

    private companion object {
        const val NOTE = "批注探针"
    }
}
