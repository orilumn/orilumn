package orilumn.reader.engine

import orilumn.reader.data.epub.FakeEpubResourceReader
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.text.TypographicProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 目录页码：**每一行都要有页码**，包括还没打开过的章里的小节（真机缺陷：GIMP 手册只有正在读的
 * 那一章在目录里显示页码）。
 *
 * 病根：目录页码过去要在「打开目录」时现算——本章正典页首 + 本章标记（fragment/标题定位）两样
 * 都得在内存里，而磁盘表就绪的章 B2 直接跳过（只记页数、不绑表、不解析）。于是除当前章外一个
 * 数都给不出；真要现算就得把每章正文重新解析一遍（GIMP 29 章实测 1.8 秒）。
 *
 * 锁：页码在**本章排完那一刻**就算好（正文标记与页表都在内存），随参数指纹 + 内容版本落盘；
 * 打开目录只读这份小文件 + 各章页数，不解析正文。算不出来的行（本章认不出锚点）留白，不猜。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TocPagesForUnopenedChaptersProbeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val viewW = 720
    private val viewH = 1280
    private val bookId = 7L
    private lateinit var cacheRoot: okio.Path

    @Before
    fun setUp() {
        cacheRoot = temp.newFolder("cache").absolutePath.toPath()
    }

    private fun controller(): BookDocumentController = BookDocumentController(
        reader = FakeEpubResourceReader(epubFiles()),
        layouter = BoxChapterLayouter(),
        profile = TypographicProfile.build(ReaderSettings.DEFAULT),
    ).also { it.cacheRoot = cacheRoot }

    @Test
    fun `unopened chapters keep exact sub-item pages across reopen`() = runBlocking {
        // 第一趟：把三章都排一遍（真实场景：上一轮已经排完整本书），页码随本章排完算好落盘。
        val first = controller()
        try {
            assertTrue(first.open(bookId, saved = null))
            first.setViewport(viewW, viewH)
            for (ch in 0..2) first.ensureChapterLayout(ch, 0)
            first.chapterStartPages() // 建立页数快照（同步部分：内存表 → diskPageCounts）
        } finally {
            first.close() // close() 补写 counts / toc 快照
        }

        // 第二趟：同参数重开，只排当前章（落位章）。远章只有盘上的表与目录页码，内存里没有标记。
        val c = controller()
        try {
            assertTrue(c.open(bookId, saved = null))
            c.setViewport(viewW, viewH)
            c.ensureChapterLayout(0, 0)

            withTimeout(10_000) {
                while (c.bookTotalPages() == null) delay(20)
            }
            val starts = c.chapterStartPages()
            assertTrue("chapter 1 must have a page count", starts[1] > 0)
            assertTrue("chapter 2 must have a page count", starts[2] > 0)

            // 目录页码快照在后台读进来：等它把远章的行走廊填上。
            var rows = c.tocItemStartPages()
            withTimeout(10_000) {
                while (rows[3] <= 0) {
                    delay(20)
                    rows = c.tocItemStartPages()
                }
            }

            assertEquals("row count must match the NCX", 5, rows.size)
            // 当前章：章首行与子项都按真实落页给。
            assertEquals(1, rows[0])
            assertTrue("current chapter sub-item must be resolved", rows[1] > 1)
            // 远章：章首行 = 章首页；子项 = 章首页 + 它在章内的落页（这里锚点就在章首）。
            assertEquals("chapter 2 row must show its start page", starts[1], rows[2])
            assertTrue("chapter 2 sub-item must have a page", rows[3] > 0)
            assertEquals("chapter 3 row must show its start page", starts[2], rows[4])

            // 远章没有被解析：页码来自落盘的快照，不是重新读正文现算的。
            assertNull("unopened chapter must not be parsed for the TOC", c.unitAt(1)?.markup)
            assertNull("unopened chapter must not be parsed for the TOC", c.unitAt(2)?.markup)
        } finally {
            c.close()
        }
    }

    private fun epubFiles(): Map<String, ByteArray> {
        val container = """<?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                <rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>"""
        val opf = """<?xml version="1.0"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>TOC PAGES</dc:title><dc:identifier id="bookid">urn:test:toc-pages</dc:identifier>
                </metadata>
                <manifest>
                    <item id="c1" href="Text/c1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="Text/c2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c3" href="Text/c3.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                </manifest>
                <spine toc="ncx"><itemref idref="c1"/><itemref idref="c2"/><itemref idref="c3"/></spine>
            </package>"""
        val ncx = """<?xml version="1.0" encoding="UTF-8"?>
            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                <navMap>
                    <navPoint id="n1">
                        <navLabel><text>第一章</text></navLabel>
                        <content src="Text/c1.xhtml"/>
                        <navPoint id="n1a">
                            <navLabel><text>第一节</text></navLabel>
                            <content src="Text/c1.xhtml#sec1"/>
                        </navPoint>
                    </navPoint>
                    <navPoint id="n2">
                        <navLabel><text>第二章</text></navLabel>
                        <content src="Text/c2.xhtml"/>
                        <navPoint id="n2a">
                            <navLabel><text>第二节</text></navLabel>
                            <content src="Text/c2.xhtml#sec1"/>
                        </navPoint>
                    </navPoint>
                    <navPoint id="n3">
                        <navLabel><text>第三章</text></navLabel>
                        <content src="Text/c3.xhtml"/>
                    </navPoint>
                </navMap>
            </ncx>"""
        fun filler(from: Int, to: Int): String = (from..to).joinToString("\n") { p ->
            "<p>Paragraph $p. " + "some filler text for measuring line wraps and page breaks. ".repeat(2) + "</p>"
        }
        // 第一章要够长（多页），子项锚点落在中段，页码才不是 1。
        val c1 = "<html><body><h1>第一章</h1>" + filler(1, 40) +
            "<h2 id=\"sec1\">第一节</h2>" + filler(41, 80) + "</body></html>"
        val c2 = "<html><body><h1>第二章</h1><h2 id=\"sec1\">第二节</h2>" + filler(1, 10) + "</body></html>"
        val c3 = "<html><body><h1>第三章</h1>" + filler(1, 10) + "</body></html>"
        return mapOf(
            "META-INF/container.xml" to container.toByteArray(),
            "OEBPS/package.opf" to opf.toByteArray(),
            "OEBPS/toc.ncx" to ncx.toByteArray(),
            "OEBPS/Text/c1.xhtml" to c1.toByteArray(),
            "OEBPS/Text/c2.xhtml" to c2.toByteArray(),
            "OEBPS/Text/c3.xhtml" to c3.toByteArray(),
        )
    }
}
