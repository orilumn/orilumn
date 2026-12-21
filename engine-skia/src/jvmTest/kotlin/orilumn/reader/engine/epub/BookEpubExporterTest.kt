package orilumn.reader.engine.epub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle
import orilumn.reader.data.annotation.DeletedAnnotation
import orilumn.reader.data.epub.ANNOTATION_ATTACHMENT_ENTRY
import orilumn.reader.data.epub.contentFingerprint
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

class BookEpubExporterTest {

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

    /**
     * 本章投影文本：排版叶按文档序连续拼接、无分隔（`ChapterText` 口径），
     * 两个 `<p>` 各为一个叶 ⇒ "Hello world" + "Second paragraph."。
     */
    private val projection = "Hello worldSecond paragraph."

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

    private fun annotation(
        start: Int,
        end: Int,
        uuid: String = "u-${start}",
        quote: String? = null,
        note: String? = null,
    ) = Annotation(
        bookId = 1,
        chapter = 0,
        charStart = start,
        charEnd = end,
        kind = AnnotationKind.Highlight,
        color = 0x80FF0000.toInt(),
        lineStyle = AnnotationLineStyle.Straight,
        quote = quote,
        note = note,
        createdAt = 1000L,
        updatedAt = 2000L,
        uuid = uuid,
    )

    /** 导出并回读产物；返回 (章 XHTML, 附件 JSON 对象)。 */
    private fun exportAndRead(
        dir: File,
        revisions: List<TextRevision>,
        annotations: List<Annotation>,
        removed: List<DeletedAnnotation> = emptyList(),
        chapterXhtml: String = chapter,
    ): Pair<String, JsonObject> {
        val source = makeBook(dir, chapterXhtml)
        val output = File(dir, "out.epub")
        assertTrue(BookEpubExporter.export(source.absolutePath, output.absolutePath, revisions, annotations, removed))
        ZipEpubResourceReader(output.absolutePath).use { reader ->
            val html = reader.readText("OEBPS/ch1.xhtml")!!
            val attachment = reader.readText(ANNOTATION_ATTACHMENT_ENTRY)!!
            return html to Json.parseToJsonElement(attachment).jsonObject
        }
    }

    // ---------------------------------------------------------------- 修订重放（原有场景）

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
        val dir = Files.createTempDirectory("revised-epub").toFile()
        try {
            val source = makeBook(dir, xhtml)
            val output = File(dir, "out.epub")
            assertTrue(BookEpubExporter.export(source.absolutePath, output.absolutePath, listOf(TextRevision(bookId = 1, chapter = 0, charStart = 0, charEnd = 5, text = "Hi"))))
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                val html = reader.readText("OEBPS/ch1.xhtml")!!
                assertTrue(html, html.contains("<p>Hi world</p>"))
                assertTrue(html, html.contains("viewBox=\"0 0 10 10\""))
                assertTrue(html, html.contains("d=\"M0 0 L10 10\""))
                assertTrue(html, html.contains("stroke=\"black\""))
            }
        } finally {
            dir.deleteRecursively()
        }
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
        val dir = Files.createTempDirectory("revised-epub").toFile()
        try {
            val source = makeBook(dir, xhtml)
            val output = File(dir, "out.epub")
            assertTrue(BookEpubExporter.export(source.absolutePath, output.absolutePath, listOf(TextRevision(bookId = 1, chapter = 0, charStart = 0, charEnd = 11, text = "Hi bold"))))
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                val html = reader.readText("OEBPS/ch1.xhtml")!!
                val plain = html.replace(Regex("<[^>]+>"), "")
                assertTrue(html, plain.contains("Hi bold world"))
                assertFalse(html, plain.contains("Hello brave"))
            }
        } finally {
            dir.deleteRecursively()
        }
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
            assertTrue(BookEpubExporter.export(source.absolutePath, output.absolutePath, listOf(revision)))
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

            assertTrue(BookEpubExporter.export(source.absolutePath, output.absolutePath, listOf(revision)))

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
            assertTrue(BookEpubExporter.export(source.absolutePath, output.absolutePath, listOf(revision)))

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
    fun `nothing to export means no file`() {
        val dir = Files.createTempDirectory("revised-epub").toFile()
        try {
            val source = makeBook(dir)
            val output = File(dir, "out.epub")
            assertFalse(BookEpubExporter.export(source.absolutePath, output.absolutePath))
            assertFalse(output.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- 笔记附件（本期新增）

    /** 只导笔记：附件写进包里，章与其余条目一个字节不动，附件不进 OPF manifest。 */
    @Test
    fun `notes-only export writes attachment without touching chapters`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val source = makeBook(dir)
            val originalChapterBytes = ZipEpubResourceReader(source.absolutePath).use { it.readBytes("OEBPS/ch1.xhtml") }
            val originalOpfBytes = ZipEpubResourceReader(source.absolutePath).use { it.readBytes("OEBPS/content.opf") }
            val output = File(dir, "out.epub")
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath,
                    output.absolutePath,
                    annotations = listOf(annotation(0, 5, quote = "Hello")),
                ),
            )
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                val names = reader.entryNames().toList()
                // 条目集合完整（mimetype 钉第一、附件追加在后的顺序由 EpubZipWriterTest 用
                // java.util.zip 按写盘序锁住；ZipEpubResourceReader 的 entryNames 是归一化
                // HashMap 序，不保证包内顺序）。
                assertEquals(
                    setOf(
                        "mimetype",
                        "META-INF/container.xml",
                        "OEBPS/content.opf",
                        "OEBPS/ch1.xhtml",
                        "OEBPS/pic.bin",
                        ANNOTATION_ATTACHMENT_ENTRY,
                    ),
                    names.toSet(),
                )
                assertTrue("章未被改动", reader.readBytes("OEBPS/ch1.xhtml")!!.contentEquals(originalChapterBytes))
                assertTrue("OPF 未被改动（附件不进 manifest）", reader.readBytes("OEBPS/content.opf")!!.contentEquals(originalOpfBytes))
                assertFalse(reader.readText("OEBPS/content.opf")!!.contains("orilumn-annotations"))

                val attachment = Json.parseToJsonElement(reader.readText(ANNOTATION_ATTACHMENT_ENTRY)!!).jsonObject
                assertEquals(1, attachment["version"]!!.jsonPrimitive.content.toInt())
                val book = attachment["book"]!!.jsonObject
                assertEquals("test", book["uid"]!!.jsonPrimitive.content)
                assertEquals("测试书", book["title"]!!.jsonPrimitive.content)
                assertEquals(1, book["spineCount"]!!.jsonPrimitive.content.toInt())
                val entry = attachment["annotations"]!!.jsonArray[0].jsonObject
                assertEquals("u-0", entry["uuid"]!!.jsonPrimitive.content)
                assertEquals(0, entry["chapter"]!!.jsonPrimitive.content.toInt())
                assertEquals("OEBPS/ch1.xhtml", entry["chapterHref"]!!.jsonPrimitive.content)
                assertEquals(0, entry["charStart"]!!.jsonPrimitive.content.toInt())
                assertEquals(5, entry["charEnd"]!!.jsonPrimitive.content.toInt())
                assertEquals("highlight", entry["kind"]!!.jsonPrimitive.content)
                assertEquals("#80ff0000", entry["color"]!!.jsonPrimitive.content)
                assertEquals("straight", entry["lineStyle"]!!.jsonPrimitive.content)
                assertEquals("Hello", entry["quote"]!!.jsonPrimitive.content)
                // 未重放修订 = 原书空间：偏移落在投影文本上，指纹按产物章文本算。
                assertEquals(contentFingerprint(projection), entry["chapterFingerprint"]!!.jsonPrimitive.content)
                assertEquals(16, entry["fileFingerprint"]!!.jsonPrimitive.content.length)
                assertEquals(1000L, entry["createdAt"]!!.jsonPrimitive.content.toLong())
                assertEquals(2000L, entry["updatedAt"]!!.jsonPrimitive.content.toLong())
                assertEquals("无批注文字", null, entry["note"]!!.jsonPrimitive.contentOrNull)
                // 起点为 0 → 无前文；后文取到章尾。
                assertEquals("无前文", null, entry["prefix"]!!.jsonPrimitive.contentOrNull)
                assertEquals(" worldSecond paragraph.", entry["suffix"]!!.jsonPrimitive.content)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 重放修订的章：附件偏移经 toRenderedRange 确定性换算，落在产物（渲染空间）文本上。 */
    @Test
    fun `replayed chapter converts annotation offsets deterministically`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val (html, attachment) = exportAndRead(
                dir,
                // delta 是提交时算好的换算缓存（库里的行都带着）；测试直构必须显式给，
                // 默认 0 不是提交值。
                revisions = listOf(
                    TextRevision(bookId = 1, chapter = 0, charStart = 0, charEnd = 5, text = "Hi", delta = 2 - 5),
                ),
                annotations = listOf(annotation(0, 5, quote = "Hello")),
            )
            assertTrue(html, html.contains("<p>Hi world</p>"))
            val entry = attachment["annotations"]!!.jsonArray[0].jsonObject
            // 原书 [0,5)「Hello」被换成「Hi」：渲染区间 [0,2)。
            assertEquals(0, entry["charStart"]!!.jsonPrimitive.content.toInt())
            assertEquals(2, entry["charEnd"]!!.jsonPrimitive.content.toInt())
            val productProjection = "Hi worldSecond paragraph."
            assertEquals(contentFingerprint(productProjection), entry["chapterFingerprint"]!!.jsonPrimitive.content)
            assertEquals("Hi", productProjection.substring(entry["charStart"]!!.jsonPrimitive.content.toInt(), entry["charEnd"]!!.jsonPrimitive.content.toInt()))
            // quote 是原书空间的记录（重定位兜底用），不随换算改写。
            assertEquals("Hello", entry["quote"]!!.jsonPrimitive.content)
            assertEquals(" worldSecond paragraph.", entry["suffix"]!!.jsonPrimitive.content)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 批注整体落在被删区间（换算退化为空）：跳过不写；同章其他笔记照常。 */
    @Test
    fun `annotation inside fully deleted region is skipped`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            // 删掉第二段 "Second paragraph."（投影 [11,28)）；delta = 0 - 17。
            val deletion = TextRevision(bookId = 1, chapter = 0, charStart = 11, charEnd = 28, text = "", delta = -17)
            val (html, attachment) = exportAndRead(
                dir,
                revisions = listOf(deletion),
                annotations = listOf(
                    annotation(11, 28, uuid = "u-deleted", quote = "Second paragraph."),
                    annotation(0, 5, uuid = "u-hello", quote = "Hello"),
                ),
            )
            val plain = html.replace(Regex("<[^>]+>"), "")
            assertTrue(html, !plain.contains("Second paragraph"))
            val entries = attachment["annotations"]!!.jsonArray
            assertEquals("被整段删除的笔记跳过", 1, entries.size)
            val kept = entries[0].jsonObject
            assertEquals("u-hello", kept["uuid"]!!.jsonPrimitive.content)
            assertEquals(0, kept["charStart"]!!.jsonPrimitive.content.toInt())
            assertEquals(5, kept["charEnd"]!!.jsonPrimitive.content.toInt())
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 墓碑写进附件：删除传播的凭据（读回是后续期）。 */
    @Test
    fun `tombstones are written to the attachment`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val source = makeBook(dir)
            val output = File(dir, "out.epub")
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath,
                    output.absolutePath,
                    removed = listOf(DeletedAnnotation(uuid = "gone", bookId = 1, deletedAt = 3000L)),
                ),
            )
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                val attachment = Json.parseToJsonElement(reader.readText(ANNOTATION_ATTACHMENT_ENTRY)!!).jsonObject
                assertEquals(0, attachment["annotations"]!!.jsonArray.size)
                val tomb = attachment["removed"]!!.jsonArray[0].jsonObject
                assertEquals("gone", tomb["uuid"]!!.jsonPrimitive.content)
                assertEquals(3000L, tomb["deletedAt"]!!.jsonPrimitive.content.toLong())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- 弹注标记（§3.5）

    private fun entryByUuid(entries: JsonArray, uuid: String): JsonObject =
        entries.first { it.jsonObject["uuid"]!!.jsonPrimitive.content == uuid }.jsonObject

    @Test
    fun `note annotation inserts noteref marker and chapter-end aside`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val (html, attachment) = exportAndRead(
                dir,
                revisions = emptyList(),
                annotations = listOf(annotation(0, 5, quote = "Hello", note = "批注文字")),
            )
            // 引用锚点：§3.5 文法逐字（属性序 = 声明序），插在段内 "Hello" 之后。
            assertTrue(
                html,
                html.contains(
                    "<p>Hello<a class=\"orilumn-note-ref\" id=\"orilumn-ref-u-0\" epub:type=\"noteref\"" +
                        " role=\"doc-noteref\" href=\"#orilumn-note-u-0\"><sup>[1]</sup></a> world</p>",
                ),
            )
            // 注释容器：章末（`</section>` 之后），回链 + 摘录 + 批注文字原样。
            assertTrue(
                html,
                html.contains(
                    "<aside class=\"orilumn-note\" id=\"orilumn-note-u-0\" epub:type=\"footnote\"" +
                        " role=\"doc-footnote\"><p><a class=\"orilumn-note-back\" href=\"#orilumn-ref-u-0\"" +
                        " role=\"doc-backlink\">↩</a> <q>Hello</q> 批注文字</p></aside>",
                ),
            )
            assertTrue(html, html.indexOf("<aside") > html.indexOf("</section>"))
            // 生成样式追加在 `<head>` 末尾（书本层装饰，不进 OPF）。
            assertTrue(html, html.contains("<style id=\"orilumn-note-style\">"))
            assertTrue(html, html.indexOf("orilumn-note-style") < html.indexOf("</head>"))
            // 附件：偏移恒等（此前无标记）；指纹 = 插完标记、不含章末 aside 的投影（Option 2）。
            val entry = attachment["annotations"]!!.jsonArray[0].jsonObject
            assertEquals(0, entry["charStart"]!!.jsonPrimitive.content.toInt())
            assertEquals(5, entry["charEnd"]!!.jsonPrimitive.content.toInt())
            val marked = "Hello[1] worldSecond paragraph."
            assertEquals(contentFingerprint(marked), entry["chapterFingerprint"]!!.jsonPrimitive.content)
            assertEquals("Hello", marked.substring(0, 5))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `highlight without note text gets no marker`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val (html, attachment) = exportAndRead(
                dir,
                revisions = emptyList(),
                annotations = listOf(
                    annotation(0, 5, quote = "Hello"),
                    annotation(11, 28, quote = "Second paragraph.", note = "有批注"),
                ),
            )
            assertEquals(
                "纯高亮不插标记，只有带批注文字的插",
                1,
                Regex("class=\"orilumn-note-ref\"").findAll(html).count(),
            )
            assertTrue(html, html.contains("<sup>[1]</sup>"))
            val entries = attachment["annotations"]!!.jsonArray
            val plain = entryByUuid(entries, "u-0")
            assertEquals(0, plain["charStart"]!!.jsonPrimitive.content.toInt())
            assertEquals(5, plain["charEnd"]!!.jsonPrimitive.content.toInt())
            val noted = entryByUuid(entries, "u-11")
            // [11,28) 终点 = 章尾：标记落在终点之后，偏移不变。
            assertEquals(11, noted["charStart"]!!.jsonPrimitive.content.toInt())
            assertEquals(28, noted["charEnd"]!!.jsonPrimitive.content.toInt())
            val marked = "Hello worldSecond paragraph.[1]"
            assertEquals(contentFingerprint(marked), noted["chapterFingerprint"]!!.jsonPrimitive.content)
            assertEquals("Second paragraph.", marked.substring(11, 28))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `two notes in one chapter number by document order and offsets remap`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val (html, attachment) = exportAndRead(
                dir,
                revisions = emptyList(),
                // 输入序故意颠倒：编号与 aside 序按章内文档序，不按输入序。
                annotations = listOf(
                    annotation(6, 11, uuid = "u-world", quote = "world", note = "二"),
                    annotation(0, 5, uuid = "u-hello", quote = "Hello", note = "一"),
                ),
            )
            assertTrue(html, html.indexOf("orilumn-ref-u-hello") < html.indexOf("orilumn-ref-u-world"))
            assertTrue(html, html.contains("<sup>[1]</sup>"))
            assertTrue(html, html.contains("<sup>[2]</sup>"))
            assertTrue(html, html.indexOf("orilumn-note-u-hello") < html.indexOf("orilumn-note-u-world"))
            val marked = "Hello[1] world[2]Second paragraph."
            val entries = attachment["annotations"]!!.jsonArray
            val hello = entryByUuid(entries, "u-hello")
            // [0,5)：起点前无标记 → 恒等。
            assertEquals(0, hello["charStart"]!!.jsonPrimitive.content.toInt())
            assertEquals(5, hello["charEnd"]!!.jsonPrimitive.content.toInt())
            val world = entryByUuid(entries, "u-world")
            // [6,11)：标记 [1]（e=5）在起点前 → +3；标记 [2]（e=11）不在终点前 → [9,14)。
            assertEquals(9, world["charStart"]!!.jsonPrimitive.content.toInt())
            assertEquals(14, world["charEnd"]!!.jsonPrimitive.content.toInt())
            assertEquals("world", marked.substring(9, 14))
            assertEquals(contentFingerprint(marked), world["chapterFingerprint"]!!.jsonPrimitive.content)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `unresolvable note leaves the chapter untouched`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            // "stray" 与块级 <p> 混排：合成匿名 run，终点 3 落在其中 → 定位不出。
            val custom = """
                <?xml version="1.0" encoding="utf-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml">
                  <head><title>t</title></head>
                  <body><div>stray<p>block</p></div></body>
                </html>
            """.trimIndent()
            val (html, attachment) = exportAndRead(
                dir,
                revisions = emptyList(),
                annotations = listOf(annotation(0, 3, quote = "str", note = "x")),
                chapterXhtml = custom,
            )
            assertEquals("无标记可插 → 章一字节不动", custom, html)
            val entry = attachment["annotations"]!!.jsonArray[0].jsonObject
            assertEquals("附件照写", "x", entry["note"]!!.jsonPrimitive.content)
            assertEquals(0, entry["charStart"]!!.jsonPrimitive.content.toInt())
            assertEquals(3, entry["charEnd"]!!.jsonPrimitive.content.toInt())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `marked chapter is not marked again but attachment is rewritten`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        val dir2 = Files.createTempDirectory("notes-epub").toFile()
        try {
            // 第一次导出产出带标记的章；拿它当源书再导出一次。
            val (markedHtml, _) = exportAndRead(
                dir,
                revisions = emptyList(),
                annotations = listOf(annotation(0, 5, quote = "Hello", note = "批注文字")),
            )
            assertTrue(markedHtml, markedHtml.contains("orilumn-note-ref"))
            val (html, attachment) = exportAndRead(
                dir2,
                revisions = emptyList(),
                annotations = listOf(annotation(0, 5, quote = "Hello", note = "批注文字")),
                chapterXhtml = markedHtml,
            )
            assertEquals("幂等守卫：章原样，不重复插标记", markedHtml, html)
            assertEquals(1, Regex("class=\"orilumn-note-ref\"").findAll(html).count())
            val entry = attachment["annotations"]!!.jsonArray[0].jsonObject
            // 守卫场景不重映射：偏移就是该笔记在这本书投影里的原坐标。
            assertEquals(0, entry["charStart"]!!.jsonPrimitive.content.toInt())
            assertEquals(5, entry["charEnd"]!!.jsonPrimitive.content.toInt())
        } finally {
            dir.deleteRecursively()
            dir2.deleteRecursively()
        }
    }

    @Test
    fun `note marker lands on the replayed tree`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val (html, attachment) = exportAndRead(
                dir,
                revisions = listOf(
                    TextRevision(bookId = 1, chapter = 0, charStart = 0, charEnd = 5, text = "Hi", delta = 2 - 5),
                ),
                annotations = listOf(annotation(0, 5, quote = "Hello", note = "批注")),
            )
            assertTrue(html, html.contains("<p>Hi<a class=\"orilumn-note-ref\" id=\"orilumn-ref-u-0\""))
            val entry = attachment["annotations"]!!.jsonArray[0].jsonObject
            // 产物空间 [0,2)「Hi」；标记终点 2 → 标记文本 "Hi[1] world…"，[0,2) 恒等。
            assertEquals(0, entry["charStart"]!!.jsonPrimitive.content.toInt())
            assertEquals(2, entry["charEnd"]!!.jsonPrimitive.content.toInt())
            val marked = "Hi[1] worldSecond paragraph."
            assertEquals(contentFingerprint(marked), entry["chapterFingerprint"]!!.jsonPrimitive.content)
            assertEquals("Hi", marked.substring(0, 2))
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * 审查 §7.1-1 回归：原 XHTML 找不到 body 边界（片段式章）时修订重放的替换写不进盘，
     * 产物章节仍是原文——笔记必须整体退回原书空间（偏移恒等、指纹按原投影），
     * 绝不能「产物是原文、坐标是重放空间」。
     */
    @Test
    fun `bodyless chapter falls annotations back to original space when body replacement fails`() {
        val xhtml = """
            <?xml version="1.0" encoding="utf-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
              <head><title>第一章</title><style>p{color:#333}</style></head>
              <section id="s1">
                <p>Hello world</p>
                <p>Second paragraph.</p>
              </section>
            </html>
        """.trimIndent()
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val (html, attachment) = exportAndRead(
                dir,
                revisions = listOf(
                    TextRevision(bookId = 1, chapter = 0, charStart = 0, charEnd = 5, text = "Hi", delta = 2 - 5),
                ),
                annotations = listOf(annotation(0, 5, quote = "Hello")),
                chapterXhtml = xhtml,
            )
            // 章没被替换：产物仍是原文（body 边界找不到，替换写不进盘）。
            assertTrue(html, html.contains("Hello world"))
            assertTrue(html, !html.contains("Hi world"))
            val entries = attachment["annotations"]!!.jsonArray
            assertEquals("笔记不能因替换失败而丢失", 1, entries.size)
            val entry = entries[0].jsonObject
            // 退回原书空间：偏移恒等、指纹按原投影。
            assertEquals(0, entry["charStart"]!!.jsonPrimitive.content.toInt())
            assertEquals(5, entry["charEnd"]!!.jsonPrimitive.content.toInt())
            assertEquals(contentFingerprint(projection), entry["chapterFingerprint"]!!.jsonPrimitive.content)
            assertEquals("Hello", entry["quote"]!!.jsonPrimitive.content)
        } finally {
            dir.deleteRecursively()
        }
    }
}