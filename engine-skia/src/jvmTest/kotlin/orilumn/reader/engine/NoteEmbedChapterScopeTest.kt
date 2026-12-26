package orilumn.reader.engine

import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.text.TypographicProfile
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 「嵌入批注」是**章级**版式：开关一翻，只作废真有批注的那几章（`setNoteEmbedEnabled` 按
 * `noteSpecs.keys` 逐章失效），没有批注的章一个字都没变，版式与磁盘表必须原样留着。
 *
 * 锁什么：
 *  1. 有批注的章：版式作废（`paginationTable` 清空），等着按原书锚点重排；
 *  2. 无批注的章：**同一个表实例**、同一个内容版本，连重排都不该发生。
 *
 * 宿主侧据此跳过整书 B2（见 `ReaderSettings.withoutNoteEmbedLayout` 与
 * `SettingsLayoutScopeTest`）。这条坏了，症状就是「切一下嵌入批注，七百章表头全重读一遍」，
 * 且无批注章节的页数也会被误判成未知。
 *
 * 批注「边框 / 底色」跨有无边界同理（横向内缩全书同式变，方案 §8.3）：
 * [BookDocumentController.invalidateAllNoteChapters] 作废全部已推批注的章，无批注章不动。
 */
class NoteEmbedChapterScopeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var controller: BookDocumentController? = null

    @After
    fun tearDown() {
        controller?.close()
    }

    @Test
    fun `开嵌入只作废有批注的章，无批注章的表原样保留`() = runBlocking {
        val c = openBook(chapters = 3)
        for (ch in 0..2) assertNotNull("ch$ch 应有版式", c.ensureChapterLayout(ch, 0))

        val plainUnit = c.unitAt(1) ?: error("no unit 1")
        val plainTable = plainUnit.paginationTable ?: error("ch1 应有分页表")

        assertTrue("开嵌入本身不该动任何章", c.setNoteEmbedEnabled(true))
        c.setChapterNotes(0, listOf(noteAt(0)))
        c.setChapterNotes(2, listOf(noteAt(0)))

        // 有批注的两章：版式作废，交给阅读面按原书锚点重排。
        assertNull("ch0 有批注，开嵌入后版式应作废", c.unitAt(0)?.paginationTable)
        assertNull("ch2 有批注，开嵌入后版式应作废", c.unitAt(2)?.paginationTable)

        // 没有批注的章：版式与表实例都不许动（`invalidateLayout()` 会把两者一起清掉）。
        assertSame("ch1 没有批注，分页表必须还是同一份", plainTable, plainUnit.paginationTable)
        assertNotNull("ch1 没有批注，版式不该被作废", plainUnit.layout)
    }

    /**
     * 批注「边框 / 底色」跨有无边界：横向内缩全书同式变（方案 §8.3），已推批注的章**全部**
     * 作废重排；没有批注的章一个字都没变，表照旧留着。
     */
    @Test
    fun `边框底色跨边界作废全部有批注的章，无批注章不动`() = runBlocking {
        val c = openBook(chapters = 3)
        for (ch in 0..2) assertNotNull("ch$ch 应有版式", c.ensureChapterLayout(ch, 0))

        assertTrue("开嵌入本身不该动任何章", c.setNoteEmbedEnabled(true))
        c.setChapterNotes(0, listOf(noteAt(0)))
        c.setChapterNotes(2, listOf(noteAt(0)))
        // 两章按新表重排回去（模拟阅读面重排落地），表重新就绪，才验得出作废真发生。
        assertNotNull(c.ensureChapterLayout(0, 0))
        assertNotNull(c.ensureChapterLayout(2, 0))

        val plainUnit = c.unitAt(1) ?: error("no unit 1")
        val plainTable = plainUnit.paginationTable ?: error("ch1 应有分页表")

        c.invalidateAllNoteChapters()

        assertNull("ch0 有批注，跨边界后应作废", c.unitAt(0)?.paginationTable)
        assertNull("ch2 有批注，跨边界后应作废", c.unitAt(2)?.paginationTable)
        assertSame("ch1 没有批注，分页表必须还是同一份", plainTable, plainUnit.paginationTable)
    }

    private fun noteAt(charStart: Int) = NoteSpec(
        key = 1,
        text = NOTE,
        charStart = charStart,
        charEnd = charStart + 1,
        style = NoteEmbedStyle(fontPx = 12f),
    )

    private suspend fun openBook(chapters: Int): BookDocumentController {
        val book = temp.newFile("note-scope-$chapters.epub")
        writeEpub(book, chapters)
        val c = BookDocumentController(
            reader = ZipEpubResourceReader(book.absolutePath),
            layouter = BoxChapterLayouter(),
            profile = TypographicProfile.build(ReaderSettings.DEFAULT),
        )
        c.cacheRoot = temp.newFolder("cache-$chapters").absolutePath.toPath()
        controller = c
        assertTrue(c.open(1L, saved = null))
        c.setViewport(720, 1280)
        return c
    }

    private fun writeEpub(target: File, chapters: Int) {
        val container = """<?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                <rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>"""
        val manifest = (1..chapters).joinToString("\n") { ch ->
            """<item id="c$ch" href="Text/c$ch.xhtml" media-type="application/xhtml+xml"/>"""
        }
        val spine = (1..chapters).joinToString("\n") { ch -> """<itemref idref="c$ch"/>""" }
        val opf = """<?xml version="1.0"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>SCOPE</dc:title><dc:identifier id="bookid">urn:test:note-scope</dc:identifier>
                </metadata>
                <manifest>
                    $manifest
                </manifest>
                <spine>
                    $spine
                </spine>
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
            for (ch in 1..chapters) {
                val body = (1..4).joinToString("\n") { p ->
                    "<p>第 $ch 章第 $p 段：一二三四五六七八九十，这里是一些用来测量的正文。</p>"
                }
                put("OEBPS/Text/c$ch.xhtml", "<html><body><h1>第 $ch 章</h1>$body</body></html>")
            }
        }
    }

    private companion object {
        const val NOTE = "批注探针"
    }
}
