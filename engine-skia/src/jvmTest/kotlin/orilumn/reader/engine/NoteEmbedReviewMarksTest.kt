package orilumn.reader.engine

import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.revision.TextRevisionStore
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
 * 审阅视图 + 嵌入批注（`docs/批注嵌入段落-实施方案.md` §10）：
 * 修订痕迹的红 / 绿区间与 ¶ 位置必须交给宿主**展示空间**坐标。
 *
 * 读者报（真机 2026-12-15）：在「了」后面补了一个句号（修订），再给「了」加一条嵌入批注，
 * 绿的句号没上色，反倒是批注的**头一个字**被涂成了绿色 —— 修订痕迹给的是审阅空间偏移，
 * 而屏幕与装饰用的是展示空间（审阅空间 + 批注字符），从第一条嵌入批注之后整体差一截。
 */
class NoteEmbedReviewMarksTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var controller: BookDocumentController? = null

    @After
    fun tearDown() {
        controller?.close()
    }

    @Test
    fun `修订痕迹的绿字区间换算到展示空间`() = runBlocking {
        val c = openBook()
        val text = c.chapterText(0) ?: error("no text")
        val noting = text.indexOf("了", text.indexOf(SENTENCE))
        assertTrue("fixture sentence missing", noting >= 0)
        val end = noting + 1
        // 读者把「了」改成「了。」：原文保留，句号是新增的绿字。
        store.revisions = listOf(
            TextRevision(
                id = 1L, bookId = 1L, chapter = 0,
                charStart = noting, charEnd = end,
                text = "了。",
                originalText = "了",
                editedText = "了。",
                delta = 1,
            ),
        )
        reload()
        c.setReviewMode(true)
        c.ensureChapterLayout(0, 0) ?: error("no review layout")

        c.setNoteEmbedEnabled(true)
        assertEquals(
            NotePush.RELAYOUT,
            c.setChapterNotes(
                0,
                listOf(
                    NoteSpec(
                        key = 1L, text = NOTE, charStart = noting, charEnd = end,
                        style = NoteEmbedStyle(fontPx = 12f),
                    ),
                ),
            ),
        )
        c.relayoutAfterNoteChange(0, 0) ?: error("no landing")

        val display = c.chapterText(0) ?: error("no display text")
        // 批注跟着原文走：停在修订插入的句号之前。
        val keep = "了$NOTE。"
        assertEquals("展示顺序应为「了 + 批注 + 。」", noting, display.indexOf(keep))
        val dotStart = noting + 1 + NOTE.length

        val marks = c.reviewMarks(0)
        assertEquals(
            "绿字必须落在句号那一格（展示空间），实际=$marks",
            listOf((dotStart until dotStart + 1) to false),
            marks,
        )
        val noteStart = dotStart - NOTE.length
        assertTrue(
            "批注字不许被修订痕迹上色，实际=$marks",
            marks.none { (r, _) -> r.first < dotStart && r.last >= noteStart },
        )
    }

    /**
     * 批注锚点可以正好落在被删掉的一段字**里面**（标注末端在删除区间中段）：批注字是读者的
     * 印记、不是书里的字，红字 / 删除线不许把它一起涂上，区间要绕着它断开。
     */
    @Test
    fun `删除区间跨过批注时批注字不被上色`() = runBlocking {
        val c = openBook()
        val text = c.chapterText(0) ?: error("no text")
        val noting = text.indexOf("了", text.indexOf(SENTENCE))
        assertTrue("fixture sentence missing", noting >= 0)
        val end = noting + 1
        // 删掉「了」后面的「。随」：标注「了。」的末端正好落在删除区间中间。
        store.revisions = listOf(
            TextRevision(
                id = 1L, bookId = 1L, chapter = 0,
                charStart = end, charEnd = end + 2,
                text = "",
                originalText = "。随",
                editedText = "",
                delta = -2,
            ),
        )
        reload()
        c.setReviewMode(true)
        c.ensureChapterLayout(0, 0) ?: error("no review layout")

        c.setNoteEmbedEnabled(true)
        assertEquals(
            NotePush.RELAYOUT,
            c.setChapterNotes(
                0,
                listOf(
                    NoteSpec(
                        key = 1L, text = NOTE, charStart = noting, charEnd = end + 1,
                        style = NoteEmbedStyle(fontPx = 12f),
                    ),
                ),
            ),
        )
        c.relayoutAfterNoteChange(0, 0) ?: error("no landing")

        val display = c.chapterText(0) ?: error("no display text")
        assertEquals("批注排在删除区间中段的锚点之后", end + 1, display.indexOf(NOTE))
        val noteStart = end + 1
        val noteEnd = noteStart + NOTE.length
        val marks = c.reviewMarks(0)
        assertEquals(
            "红字要绕过批注断开（展示空间），实际=$marks",
            listOf((end until noteStart) to true, (noteEnd until noteEnd + 1) to true),
            marks,
        )
        assertTrue(
            "批注字不许被删除线 / 红字覆盖，实际=$marks",
            marks.none { (r, _) -> r.first < noteEnd && r.last >= noteStart },
        )
    }

    /**
     * ¶ 是审阅空间里的普通字符：新插段界时它排在上一行末尾，后面的批注字符会把它整体右移。
     * 给宿主的跳过表（复制 / 摘录 / 修改卡初值）是展示空间口径，必须跟着换算。
     */
    @Test
    fun `段界痕迹的跳过位置换算到展示空间`() = runBlocking {
        val c = openBook()
        val text = c.chapterText(0) ?: error("no text")
        val noting = text.indexOf("了", text.indexOf(SENTENCE))
        assertTrue("fixture sentence missing", noting >= 0)
        val end = noting + 1
        // 读者在「了」后面按回车：新插段界落成一个绿 ¶。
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
        c.setReviewMode(true)
        c.ensureChapterLayout(0, 0) ?: error("no review layout")

        c.setNoteEmbedEnabled(true)
        assertEquals(
            NotePush.RELAYOUT,
            c.setChapterNotes(
                0,
                listOf(
                    NoteSpec(
                        key = 1L, text = NOTE, charStart = noting, charEnd = end,
                        style = NoteEmbedStyle(fontPx = 12f),
                    ),
                ),
            ),
        )
        c.relayoutAfterNoteChange(0, 0) ?: error("no landing")

        val display = c.chapterText(0) ?: error("no display text")
        val noteStart = display.indexOf(NOTE)
        assertTrue("批注应已进正文", noteStart >= 0)
        val marks = c.reviewBreakMarkers(0)
        assertEquals("应只有一处段界痕迹", 1, marks.size)
        val m = marks[0]
        assertEquals(
            "痕迹必须落在批注之后的 ¶ 上（展示空间），实际=$m，批注起点=$noteStart",
            '\u00B6',
            display[m],
        )
        assertTrue("痕迹不许落进批注字里", m >= noteStart + NOTE.length)
    }

    private val store = FakeRevisionStore()

    private suspend fun reload() {
        val c = controller ?: error("no controller")
        c.reloadTextRevisions()
        c.invalidateChapterContent(0)
        c.ensureChapterLayout(0, 0) ?: error("no layout after revisions")
    }

    private suspend fun openBook(): BookDocumentController {
        val book = temp.newFile("note-review-marks.epub")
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
                    <dc:title>NOTE-REVIEW-MARKS</dc:title><dc:identifier id="bookid">urn:test:note-review-marks</dc:identifier>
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
        val html = "<html><body><h1>批注审阅</h1>$body</body></html>"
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
