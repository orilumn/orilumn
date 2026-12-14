package orilumn.reader.engine

import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.revision.TextRevisionStore
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.revision.RevisionBlocks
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
 * 批注锚点压着**修订的插入点**时仍然挂在原文后面（`docs/批注嵌入段落-实施方案.md` §2.3）。
 *
 * 读者报：某一处本来有修订（在「了」后面补了一个换行），那条批注就被排到下一行 / 下一段去了。
 * 批注是挂**原书那一段字**的：修订在那里插的是「原文之后的东西」，批注必须停在插入之前——
 * 显示顺序是「…了 + 批注 + 换行」，不是「…了 + 换行 + 批注」。
 *
 * 两种插入形态都锁：段界（拆段，锚点正好等于下一段叶首）与叶内 `<br>`（锚点正好等于换行那
 * 一格）。前者靠「锚点压在叶首就挂到前一叶尾」，后者靠「锚点不越过纯插入」。
 */
class NoteEmbedAnchorTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var controller: BookDocumentController? = null

    @After
    fun tearDown() {
        controller?.close()
    }

    @Test
    fun `修订在锚点处拆段时批注仍挂在原文后面`() = runBlocking {
        val c = openBook()
        val text = c.chapterText(0) ?: error("no text")
        val at = text.indexOf(SENTENCE)
        assertTrue("fixture sentence missing", at >= 0)
        val noting = text.indexOf("了", at)
        val end = noting + 1
        // 读者在「了」后面按下回车：这一段拆成「…了」与「。<下一句>」两段。
        val sentenceEnd = at + SENTENCE.length
        store.revisions = listOf(
            TextRevision(
                id = 1L, bookId = 1L, chapter = 0,
                charStart = at, charEnd = sentenceEnd,
                text = SENTENCE.substring(0, end - at) +
                    RevisionBlocks.SEPARATOR + SENTENCE.substring(end - at),
                originalText = SENTENCE,
                editedText = SENTENCE.substring(0, end - at) + "\n" + SENTENCE.substring(end - at),
            ),
        )
        reload()
        val splitEnds = c.chapterTextBlockEnds(0)!!.toList()
        assertTrue(
            "修订应把这一段拆成两块（块尾=[$splitEnds]）",
            splitEnds.count { it == end } == 1,
        )

        pushNoteAndLayout(c, charStart = end - 1, charEnd = end)
        // 展示空间里「了」与批注必须落在同一块内：chapterText 不显示段界，光看字符串分不出
        // 「挂在原文后面」与「跑到下一段开头」。
        val ends = c.chapterTextBlockEnds(0)!!
        val noteStart = c.noteEmbedOffsets(0).first()
        fun blockOf(offset: Int) = ends.indexOfFirst { offset < it }
        assertEquals(
            "批注必须留在被标注原文所在的块里（块尾=[${ends.toList()}] 批注起点=$noteStart 原文末字=${end - 1}）",
            blockOf(end - 1),
            blockOf(noteStart),
        )
    }

    @Test
    fun `修订在锚点处补叶内换行时批注不越过换行`() = runBlocking {
        val c = openBook()
        val text = c.chapterText(0) ?: error("no text")
        val at = text.indexOf(SENTENCE)
        assertTrue("fixture sentence missing", at >= 0)
        val noting = text.indexOf("了", at)
        val end = noting + 1
        // 叶内换行（`<br>`）：原文一格都不换，只在「了」后面插一个换行符。
        store.revisions = listOf(
            TextRevision(
                id = 1L, bookId = 1L, chapter = 0,
                charStart = end, charEnd = end,
                text = "\n",
                originalText = "",
                editedText = "\n",
                delta = 1,
            ),
        )
        reload()

        val display = pushNoteAndLayout(c, charStart = end - 1, charEnd = end)
        assertTrue(
            "批注必须停在换行之前：实际=[${display.substring(at, at + SENTENCE.length + NOTE.length + 1)}]",
            display.contains("了$NOTE\n"),
        )
    }

    /** 推一条批注、重排，返回展示空间正文（含批注字）。 */
    private suspend fun pushNoteAndLayout(
        c: BookDocumentController,
        charStart: Int,
        charEnd: Int,
    ): String {
        c.setNoteEmbedEnabled(true)
        assertEquals(
            NotePush.RELAYOUT,
            c.setChapterNotes(
                0,
                listOf(
                    NoteSpec(
                        key = 1L, text = NOTE, charStart = charStart, charEnd = charEnd,
                        style = NoteEmbedStyle(fontPx = 12f),
                    ),
                ),
            ),
        )
        val landed = c.relayoutAfterNoteChange(0, 0) ?: error("no landing")
        val display = c.chapterText(0) ?: error("no display text")
        val lines = c.pageLines(0, landed.second).orEmpty()
        lines.firstOrNull { it.text.contains(NOTE) }
            ?: error("批注没有排进任何一行：${lines.map { it.text }}")
        return display
    }

    private val store = FakeRevisionStore()

    private suspend fun reload() {
        val c = controller ?: error("no controller")
        c.reloadTextRevisions()
        c.invalidateChapterContent(0)
        c.ensureChapterLayout(0, 0) ?: error("no layout after revisions")
    }

    private suspend fun openBook(): BookDocumentController {
        val book = temp.newFile("note-anchor.epub")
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

    private fun writeEpub(target: File) {
        val container = """<?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                <rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>"""
        val opf = """<?xml version="1.0"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>NOTE-ANCHOR</dc:title><dc:identifier id="bookid">urn:test:note-anchor</dc:identifier>
                </metadata>
                <manifest>
                    <item id="c1" href="Text/c1.xhtml" media-type="application/xhtml+xml"/>
                </manifest>
                <spine><itemref idref="c1"/></spine>
            </package>"""
        val body = buildString {
            append("<p>$SENTENCE</p>")
            for (p in 2..12) append("<p>第 $p 段：一二三四五六七八九十，这里是一些用来测量的正文。</p>")
        }
        val html = "<html><body><h1>批注锚点</h1>$body</body></html>"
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

    private companion object {
        const val NOTE = "批注探针"
        const val SENTENCE = "清早出门，他走了。随后天就大亮。"
    }
}
