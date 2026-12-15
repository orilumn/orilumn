package orilumn.reader.engine

import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.text.TypographicProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import org.junit.After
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
 * 页数缺口**让位后还能回来**（原则 `docs/线程调度原则.md` §3.6）。
 *
 * 真机（vivo PA2353，3880 章）日志：整书 B2 被翻页/栅格反复抢占，三轮补派用完后放手
 * （`whole-book B2 give up … missing=3652`）；同一 `layoutEpoch` 内 `requestWholeBookRelayout`
 * 又被 `lastDispatchEpoch` 挡回，没有任何补派路径——页码前缀从此停在缺的第一章，直到读者
 * 偶然开关一次设置面板才补上（`page-count repair reason=panel-closed missing=2105`）。
 *
 * 本测试钉住修法：B2 / 定点补排放手后挂真空看门狗（`submitWhenIdle`），队列真空时把缺章
 * 补完；连续无进展且无前台抢占才收手。
 */
class PageCountIdleResumeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var controller: BookDocumentController? = null

    @After
    fun tearDown() {
        controller?.close()
    }

    @Test
    fun `idle resume fills missing chapter counts when armed`() = runBlocking {
        val c = newController(chapterCount = 6, paragraphs = 6)
        assertTrue(c.open(1L, saved = null))
        c.setViewport(720, 1280)
        assertNotNull("active chapter must lay out", c.ensureChapterLayout(0, 0))
        // 建立页数快照基线：此刻只有眼前章已知，其余章都缺。
        assertNull("precondition: page counts are incomplete", c.bookTotalPages())

        c.onPageCountsIncomplete("probe")

        withTimeout(20_000) {
            while (c.bookTotalPages() == null) delay(50)
        }
        assertTrue("all chapters must end up with page counts", c.bookTotalPages()!! > 0)
    }

    @Test
    fun `whole-book scan preempted until giving up still finishes all page counts on idle`() = runBlocking {
        val c = newController(chapterCount = 20, paragraphs = 20)
        assertTrue(c.open(2L, saved = null))
        c.setViewport(720, 1280)
        assertNotNull("active chapter must lay out", c.ensureChapterLayout(0, 0))
        c.requestWholeBookRelayout()

        // 持续抢占足够久：B2 静默 1.5s + 首趟 + 三轮补派（每轮 1.5s 冷却）都会被打断并放手。
        // 修好后看门狗接手；停手后它把缺章补完，页数齐了。
        val preemptUntil = System.nanoTime() + 12_000_000_000L
        while (System.nanoTime() < preemptUntil) {
            c.onForegroundRaster()
            delay(5)
        }

        withTimeout(30_000) {
            while (c.bookTotalPages() == null) delay(50)
        }
        assertTrue("all chapters must end up with page counts", c.bookTotalPages()!! > 0)
    }

    private suspend fun newController(chapterCount: Int, paragraphs: Int): BookDocumentController {
        val book = temp.newFile("page-count-$chapterCount-$paragraphs.epub")
        writeEpub(book, chapterCount, paragraphs)
        val c = BookDocumentController(
            reader = ZipEpubResourceReader(book.absolutePath),
            layouter = BoxChapterLayouter(),
            profile = TypographicProfile.build(ReaderSettings.DEFAULT),
        )
        c.cacheRoot = temp.newFolder("cache-$chapterCount-$paragraphs").absolutePath.toPath()
        controller = c
        return c
    }

    private fun writeEpub(target: File, chapterCount: Int, paragraphs: Int) {
        val container = """<?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                <rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>"""
        val manifest = (1..chapterCount).joinToString("\n") { n ->
            """<item id="c$n" href="Text/c$n.xhtml" media-type="application/xhtml+xml"/>"""
        }
        val spine = (1..chapterCount).joinToString("") { n -> """<itemref idref="c$n"/>""" }
        val opf = """<?xml version="1.0"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Page count resume</dc:title><dc:identifier id="bookid">urn:test:page-count-resume</dc:identifier>
                </metadata>
                <manifest>$manifest</manifest>
                <spine>$spine</spine>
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
            for (n in 1..chapterCount) {
                val body = (1..paragraphs).joinToString("\n") { p ->
                    "<p>Chapter $n paragraph $p: 一二三四五六七八九十，这里是一些用来测量的正文，保证章节跨越多条版面行。</p>"
                }
                put("OEBPS/Text/c$n.xhtml", "<html><body><h1>Chapter $n</h1>$body</body></html>")
            }
        }
    }
}
