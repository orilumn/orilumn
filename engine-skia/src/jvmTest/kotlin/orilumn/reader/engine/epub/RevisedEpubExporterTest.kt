package orilumn.reader.engine.epub

import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.revision.TextRevision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RevisedEpubExporterTest {

    private val container = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
        </container>
    """.trimIndent()

    private val opf = """
        <?xml version="1.0" encoding="UTF-8"?>
        <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
            <dc:identifier id="id">test</dc:identifier>
            <dc:title>测试书</dc:title>
            <dc:language>zh</dc:language>
          </metadata>
          <manifest>
            <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
            <item id="img" href="pic.bin" media-type="application/octet-stream"/>
          </manifest>
          <spine><itemref idref="ch1"/></spine>
        </package>
    """.trimIndent()

    private val chapter = """
        <?xml version="1.0" encoding="utf-8"?>
        <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
          <head><title>第一章</title><style>p{color:#333}</style></head>
          <body class="body-class" epub:type="bodymatter">
            <section id="s1" data-custom="keep-me">
              <p>Hello world</p>
              <p>Second paragraph.</p>
            </section>
          </body>
        </html>
    """.trimIndent()

    private val image = byteArrayOf(1, 2, 3, 4, 5, 6, 7)

    private fun makeBook(dir: File, chapterXhtml: String = chapter): File {
        val file = File(dir, "book.epub")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip".toByteArray())
            put("META-INF/container.xml", container.toByteArray())
            put("OEBPS/content.opf", opf.toByteArray())
            put("OEBPS/ch1.xhtml", chapterXhtml.toByteArray())
            put("OEBPS/pic.bin", image)
        }
        return file
    }

    private fun exportOnce(chapterXhtml: String, revision: TextRevision): String {
        val dir = Files.createTempDirectory("revised-epub").toFile()
        try {
            val source = makeBook(dir, chapterXhtml)
            val output = File(dir, "out.epub")
            assertTrue(RevisedEpubExporter.export(source.absolutePath, output.absolutePath, listOf(revision)))
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                return reader.readText("OEBPS/ch1.xhtml")!!
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 解析层会脱掉不认识的标签壳；导出必须靠原始标签 / 属性把它们写回去。 */
    @Test
    fun `unknown markup keeps its original tags and attributes`() {
        val xhtml = """
            <?xml version="1.0" encoding="utf-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head><title>t</title></head>
              <body>
                <p>Hello world</p>
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10">
                  <path d="M0 0 L10 10" stroke="black" />
                </svg>
              </body>
            </html>
        """.trimIndent()
        val html = exportOnce(
            xhtml,
            TextRevision(bookId = 1, chapter = 0, charStart = 0, charEnd = 5, text = "Hi"),
        )
        assertTrue(html, html.contains("<p>Hi world</p>"))
        assertTrue(html, html.contains("viewBox=\"0 0 10 10\""))
        assertTrue(html, html.contains("d=\"M0 0 L10 10\""))
        assertTrue(html, html.contains("stroke=\"black\""))
    }

    /** 跨叶修订走合并通道，导出的仍是替换后的整段文字。 */
    @Test
    fun `cross leaf revision merges into the paragraph`() {
        val xhtml = """
            <?xml version="1.0" encoding="utf-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head><title>t</title></head>
              <body><p>Hello <em>brave</em> world</p></body>
            </html>
        """.trimIndent()
        val html = exportOnce(
            xhtml,
            TextRevision(bookId = 1, chapter = 0, charStart = 0, charEnd = 11, text = "Hi bold"),
        )
        val plain = html.replace(Regex("<[^>]+>"), "")
        assertTrue(html, plain.contains("Hi bold world"))
        assertFalse(html, plain.contains("Hello brave"))
    }

    /** 真实样书：改写一章后仍能被 EPUB 解析器读回，包里其余条目与原文逐字节一致。 */
    @Test
    fun `real sample book exports a readable package`() {
        val source = generateSequence(File(".").absoluteFile) { it.parentFile }
            .map { File(it, "books/acceptance-v1v8.epub") }
            .firstOrNull { it.isFile }
            ?: return
        val dir = Files.createTempDirectory("revised-epub-real").toFile()
        try {
            val originalBytes = source.readBytes()
            val output = File(dir, "out.epub")
            val revision = TextRevision(bookId = 1, chapter = 0, charStart = 0, charEnd = 0, text = "★")
            assertTrue(RevisedEpubExporter.export(source.absolutePath, output.absolutePath, listOf(revision)))
            assertTrue("原书不得被改写", source.readBytes().contentEquals(originalBytes))

            ZipEpubResourceReader(source.absolutePath).use { original ->
                ZipEpubResourceReader(output.absolutePath).use { revised ->
                    val originalBook = orilumn.reader.data.epub.EpubParser().parse(original)
                    val revisedBook = orilumn.reader.data.epub.EpubParser().parse(revised)
                    assertEquals(originalBook.spine.size, revisedBook.spine.size)
                    assertEquals(original.entryNames().toList().size, revised.entryNames().toList().size)
                    val chapter = originalBook.spine[0].href
                    assertFalse(original.readText(chapter)!!.contentEquals(revised.readText(chapter)!!))
                    assertTrue(revised.readText(chapter)!!.contains("★"))
                    // 未修订的章节与样式表逐字节一致。
                    val other = originalBook.spine[1].href
                    assertTrue(original.readBytes(other)!!.contentEquals(revised.readBytes(other)!!))
                    assertTrue(
                        original.readBytes("OEBPS/styles.css")!!
                            .contentEquals(revised.readBytes("OEBPS/styles.css")!!),
                    )
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `revised text replaces only the changed leaf and keeps the package intact`() {
        val dir = Files.createTempDirectory("revised-epub").toFile()
        try {
            val source = makeBook(dir)
            val originalBytes = source.readBytes()
            val output = File(dir, "out.epub")
            val revision = TextRevision(
                id = 1,
                bookId = 1,
                chapter = 0,
                charStart = 0,
                charEnd = 5,
                text = "Hi",
            )

            assertTrue(RevisedEpubExporter.export(source.absolutePath, output.absolutePath, listOf(revision)))

            assertTrue("原书不得被改写", source.readBytes().contentEquals(originalBytes))
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                val html = reader.readText("OEBPS/ch1.xhtml")!!
                assertTrue("修订后的正文", html.contains("<p>Hi world</p>"))
                assertTrue("未改动的段落", html.contains("<p>Second paragraph.</p>"))
                assertTrue("head 原样保留", html.contains("<style>p{color:#333}</style>"))
                assertTrue("body 属性保留", html.contains("class=\"body-class\""))
                assertTrue("epub:type 保留", html.contains("epub:type=\"bodymatter\""))
                assertTrue("自定义属性保留", html.contains("data-custom=\"keep-me\""))
                assertTrue("其余资源原样", reader.readBytes("OEBPS/pic.bin")!!.contentEquals(image))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `mimetype stays the first uncompressed entry`() {
        val dir = Files.createTempDirectory("revised-epub").toFile()
        try {
            val source = makeBook(dir)
            val output = File(dir, "out.epub")
            val revision = TextRevision(bookId = 1, chapter = 0, charStart = 0, charEnd = 5, text = "Hi")
            assertTrue(RevisedEpubExporter.export(source.absolutePath, output.absolutePath, listOf(revision)))

            val bytes = output.readBytes()
            assertEquals(0x50, bytes[0].toInt() and 0xFF)
            assertEquals(0x4b, bytes[1].toInt() and 0xFF)
            val nameLen = (bytes[26].toInt() and 0xFF) or ((bytes[27].toInt() and 0xFF) shl 8)
            assertEquals("mimetype", String(bytes, 30, nameLen, Charsets.UTF_8))
            val method = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
            assertEquals("mimetype 必须不压缩", 0, method)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `no revisions means no revised file`() {
        val dir = Files.createTempDirectory("revised-epub").toFile()
        try {
            val source = makeBook(dir)
            val output = File(dir, "out.epub")
            assertFalse(RevisedEpubExporter.export(source.absolutePath, output.absolutePath, emptyList()))
            assertFalse(output.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
