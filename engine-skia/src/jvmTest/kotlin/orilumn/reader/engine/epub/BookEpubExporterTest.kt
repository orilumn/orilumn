package orilumn.reader.engine.epub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle
import orilumn.reader.data.annotation.DeletedAnnotation
import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.data.bookmark.DeletedBookmark
import orilumn.reader.data.epub.ANNOTATION_ATTACHMENT_ENTRY
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.epub.readEpubFingerprint
import orilumn.reader.data.revision.DeletedRevision
import orilumn.reader.data.revision.RevisionStyle
import orilumn.reader.data.revision.RevisionStyleSpan
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.settings.BookSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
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

    private fun makeBook(dir: File, chapterXhtml: String = chapter, opfXml: String = opf): File {
        val file = File(dir, "book.epub")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip".toByteArray())
            put("META-INF/container.xml", container.toByteArray())
            put("OEBPS/content.opf", opfXml.toByteArray())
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
    ) = Annotation(
        bookId = 1,
        chapter = 0,
        charStart = start,
        charEnd = end,
        kind = AnnotationKind.Highlight,
        color = 0x80FF0000.toInt(),
        lineStyle = AnnotationLineStyle.Straight,
        quote = quote,
        createdAt = 1000L,
        updatedAt = 2000L,
        uuid = uuid,
    )

    @Test
    fun `mimetype stays the first uncompressed entry`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val source = makeBook(dir)
            val output = File(dir, "out.epub")
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath,
                    output.absolutePath,
                    annotations = listOf(annotation(0, 5)),
                ),
            )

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
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val source = makeBook(dir)
            val output = File(dir, "out.epub")
            assertFalse(BookEpubExporter.export(source.absolutePath, output.absolutePath))
            assertFalse(output.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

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
                assertFalse("新导出不写章指纹", entry.containsKey("chapterFingerprint"))
                assertFalse("新导出不写前文", entry.containsKey("prefix"))
                assertFalse("新导出不写后文", entry.containsKey("suffix"))
                assertEquals(16, entry["fileFingerprint"]!!.jsonPrimitive.content.length)
                assertEquals(1000L, entry["createdAt"]!!.jsonPrimitive.content.toLong())
                assertEquals(2000L, entry["updatedAt"]!!.jsonPrimitive.content.toLong())
                assertEquals("无批注文字", null, entry["note"]!!.jsonPrimitive.contentOrNull)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `export replaces an attachment already present in the source`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val base = makeBook(dir)
            val source = File(dir, "source-with-attachment.epub")
            assertTrue(
                BookEpubExporter.export(
                    base.absolutePath,
                    source.absolutePath,
                    annotations = listOf(annotation(0, 5, uuid = "old")),
                ),
            )
            val output = File(dir, "out.epub")
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath,
                    output.absolutePath,
                    annotations = listOf(annotation(0, 5, uuid = "new")),
                ),
            )
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                assertEquals(
                    1,
                    reader.entryNames().count { it.equals(ANNOTATION_ATTACHMENT_ENTRY, ignoreCase = true) },
                )
                val attachment = Json.parseToJsonElement(
                    reader.readText(ANNOTATION_ATTACHMENT_ENTRY)!!,
                ).jsonObject
                val annotations = attachment["annotations"]!!.jsonArray
                assertEquals(1, annotations.size)
                assertEquals("new", annotations[0].jsonObject["uuid"]!!.jsonPrimitive.content)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stream export replaces an attachment already present in the source`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val base = makeBook(dir)
            val source = File(dir, "source-with-attachment.epub")
            assertTrue(
                BookEpubExporter.export(
                    base.absolutePath,
                    source.absolutePath,
                    annotations = listOf(annotation(0, 5, uuid = "old")),
                ),
            )
            val chunks = ByteArrayOutputStream()
            assertTrue(
                BookEpubExporter.exportStreaming(
                    source.absolutePath,
                    { chunks.write(it) },
                    annotations = listOf(annotation(0, 5, uuid = "new")),
                ),
            )
            val output = File(dir, "out.epub").apply { writeBytes(chunks.toByteArray()) }
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                val attachment = Json.parseToJsonElement(
                    reader.readText(ANNOTATION_ATTACHMENT_ENTRY)!!,
                ).jsonObject
                val annotations = attachment["annotations"]!!.jsonArray
                assertEquals(1, annotations.size)
                assertEquals("new", annotations[0].jsonObject["uuid"]!!.jsonPrimitive.content)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `bake revisions into chapter text and mark derived edition`() {
        val dir = Files.createTempDirectory("bake-epub").toFile()
        try {
            val source = makeBook(dir)
            val output = File(dir, "baked.epub")
            val revision = orilumn.reader.data.revision.TextRevision(
                bookId = 1, chapter = 0, charStart = 6, charEnd = 11,
                text = "there", originalText = "world", editedText = "there",
            )
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath, output.absolutePath,
                    annotations = listOf(annotation(0, 5)),
                    revisions = listOf(revision),
                    bakeRevisions = true, derivedAtMillis = 1_700_000_000_000L,
                ),
            )
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                val baked = reader.readText("OEBPS/ch1.xhtml")!!
                assertTrue("正文已烘焙", baked.contains("<p>Hello there</p>"))
                val opf = reader.readText("OEBPS/content.opf")!!
                assertTrue("OPF 带派生标记", opf.contains("orilumn:derived-from"))
                assertTrue("OPF 带独立版本身份", opf.contains("orilumn:edition-id"))
                val attachment = Json.parseToJsonElement(
                    reader.readText(ANNOTATION_ATTACHMENT_ENTRY)!!,
                ).jsonObject
                assertEquals(1, attachment["annotations"]!!.jsonArray.size)
                assertTrue("烘焙导出附件不带修订条目", attachment["revisions"] == null ||
                    attachment["revisions"]!!.jsonArray.isEmpty())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `each baked export gets an independent edition id`() {
        val dir = Files.createTempDirectory("bake-edition-id").toFile()
        try {
            val source = makeBook(dir)
            val out1 = File(dir, "baked1.epub")
            val out2 = File(dir, "baked2.epub")
            val revision = TextRevision(
                bookId = 1, chapter = 0, charStart = 6, charEnd = 11,
                text = "there", originalText = "world", editedText = "there",
            )
            listOf(out1, out2).forEach { out ->
                assertTrue(
                    BookEpubExporter.export(
                        source.absolutePath, out.absolutePath,
                        revisions = listOf(revision),
                        bakeRevisions = true, derivedAtMillis = 1_700_000_000_000L,
                    ),
                )
            }
            val fp1 = readEpubFingerprint(out1.absolutePath)!!
            val fp2 = readEpubFingerprint(out2.absolutePath)!!
            assertTrue(fp1.isDerived && fp2.isDerived)
            assertEquals("test", fp1.uid)
            assertTrue(fp1.derivedEditionId != null)
            assertTrue(fp2.derivedEditionId != null)
            assertTrue(fp1.derivedEditionId != fp2.derivedEditionId)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `rebaking an already derived book replaces old edition marker`() {
        val dir = Files.createTempDirectory("bake-rederive").toFile()
        try {
            val source = makeBook(dir)
            val first = File(dir, "baked1.epub")
            val revision = TextRevision(
                bookId = 1, chapter = 0, charStart = 6, charEnd = 11,
                text = "there", originalText = "world", editedText = "there",
            )
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath, first.absolutePath,
                    revisions = listOf(revision),
                    bakeRevisions = true, derivedAtMillis = 1_700_000_000_000L,
                ),
            )
            val firstFp = readEpubFingerprint(first.absolutePath)!!
            val second = File(dir, "baked2.epub")
            val secondRevision = TextRevision(
                bookId = 1, chapter = 0, charStart = 0, charEnd = 5,
                text = "Hi", originalText = "Hello", editedText = "Hi",
            )
            assertTrue(
                BookEpubExporter.export(
                    first.absolutePath, second.absolutePath,
                    revisions = listOf(secondRevision),
                    bakeRevisions = true, derivedAtMillis = 1_700_000_001_000L,
                ),
            )
            ZipEpubResourceReader(second.absolutePath).use { reader ->
                val opf = reader.readText("OEBPS/content.opf")!!
                assertEquals(1, Regex("orilumn:edition-id").findAll(opf).count())
                assertEquals(1, Regex("orilumn:derived-from").findAll(opf).count())
            }
            val secondFp = readEpubFingerprint(second.absolutePath)!!
            assertTrue(secondFp.isDerived)
            assertTrue(secondFp.derivedEditionId != null)
            assertTrue(firstFp.derivedEditionId != secondFp.derivedEditionId)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `bake export fails closed when opf cannot accept derived marker`() {
        val dir = Files.createTempDirectory("bake-missing-metadata").toFile()
        try {
            val badOpf = opf.replace(
                Regex("""<metadata[^>]*>.*?</metadata>""", RegexOption.DOT_MATCHES_ALL),
                """<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"/>""",
            )
            val source = makeBook(dir, opfXml = badOpf)
            val output = File(dir, "baked.epub")
            val revision = TextRevision(
                bookId = 1, chapter = 0, charStart = 6, charEnd = 11,
                text = "there", originalText = "world", editedText = "there",
            )
            assertFalse(
                BookEpubExporter.export(
                    source.absolutePath, output.absolutePath,
                    revisions = listOf(revision),
                    bakeRevisions = true, derivedAtMillis = 1_700_000_000_000L,
                ),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 修订清单的 originalText 是裁剪前选区（可含段间换行）：烘焙按真实区间重放，不按摘要拦截。 */
    @Test
    fun `bake revision with trimmed original text across paragraphs`() {
        val xhtml = """
            <?xml version="1.0" encoding="utf-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head><title>t</title></head>
              <body>
                <p>他想到一种全新的理解思路……</p>
                <p>就好比。</p>
                <p>眼前有一根弹簧。</p>
              </body>
            </html>
        """.trimIndent()
        val dir = Files.createTempDirectory("bake-epub").toFile()
        try {
            val source = makeBook(dir, xhtml)
            val output = File(dir, "baked.epub")
            val revision = TextRevision(
                bookId = 1, chapter = 0, charStart = 14, charEnd = 19,
                text = "就好比，眼",
                originalText = "就好比。\n眼",
                editedText = "就好比，眼",
                blockKinds = listOf("p"),
            )
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath, output.absolutePath,
                    revisions = listOf(revision),
                    bakeRevisions = true, derivedAtMillis = 1_700_000_000_000L,
                ),
            )
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                val baked = reader.readText("OEBPS/ch1.xhtml")!!
                val body = Regex("<body[^>]*>(.*)</body>", RegexOption.DOT_MATCHES_ALL)
                    .find(baked)!!.groupValues[1]
                val plain = body.replace(Regex(">\\s+<"), "><").replace(Regex("<[^>]+>"), "")
                    .filterNot { it.isWhitespace() }
                assertEquals("他想到一种全新的理解思路……就好比，眼前有一根弹簧。", plain)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 只改了选区中的一部分字：originalText 比最小修订区间长，烘焙仍应生效。 */
    @Test
    fun `bake revision whose originalText is wider than minimal range`() {
        val xhtml = """
            <?xml version="1.0" encoding="utf-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head><title>t</title></head>
              <body><p>我们亲暱得很。</p></body>
            </html>
        """.trimIndent()
        val dir = Files.createTempDirectory("bake-epub").toFile()
        try {
            val source = makeBook(dir, xhtml)
            val output = File(dir, "baked.epub")
            val revision = TextRevision(
                bookId = 1, chapter = 0, charStart = 3, charEnd = 4,
                text = "昵",
                originalText = "亲暱",
                editedText = "亲昵",
                editRange = 2..3,
            )
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath, output.absolutePath,
                    revisions = listOf(revision),
                    bakeRevisions = true, derivedAtMillis = 1_700_000_000_000L,
                ),
            )
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                val baked = reader.readText("OEBPS/ch1.xhtml")!!
                assertTrue(baked, baked.contains("<p>我们亲昵得很。</p>"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 跨叶修订走合并通道，导出的仍是替换后的整段文字。 */
    @Test
    fun `bake cross leaf revision merges into the paragraph`() {
        val xhtml = """
            <?xml version="1.0" encoding="utf-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head><title>t</title></head>
              <body><p>Hello <em>brave</em> world</p></body>
            </html>
        """.trimIndent()
        val dir = Files.createTempDirectory("bake-epub").toFile()
        try {
            val source = makeBook(dir, xhtml)
            val output = File(dir, "baked.epub")
            val revision = TextRevision(bookId = 1, chapter = 0, charStart = 0, charEnd = 11, text = "Hi bold")
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath, output.absolutePath,
                    revisions = listOf(revision),
                    bakeRevisions = true, derivedAtMillis = 1_700_000_000_000L,
                ),
            )
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                val html = reader.readText("OEBPS/ch1.xhtml")!!
                val body = Regex("<body[^>]*>(.*)</body>", RegexOption.DOT_MATCHES_ALL)
                    .find(html)!!.groupValues[1]
                val plain = body.replace(Regex(">\\s+<"), "><").replace(Regex("<[^>]+>"), "")
                assertEquals("Hi bold world", plain)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 导出不读章节正文：章节 XHTML 解析失败也能导出；摘录只取库内已有值，缺失不现切。 */
    @Test
    fun `export does not read chapters or synthesize quote`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val source = makeBook(dir, chapterXhtml = "<html><body><p>broken <<< not xml")
            val output = File(dir, "out.epub")
            val bookmark = Bookmark(
                bookId = 1,
                chapter = 0,
                charStart = 6,
                charEnd = 11,
                quote = null,
                createdAt = 1100L,
                uuid = "b-1",
                updatedAt = 2100L,
            )
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath,
                    output.absolutePath,
                    annotations = listOf(annotation(0, 5, quote = null), annotation(6, 11, uuid = "u-6", quote = "   ")),
                    bookmarks = listOf(bookmark),
                ),
            )
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                val attachment = Json.parseToJsonElement(
                    reader.readText(ANNOTATION_ATTACHMENT_ENTRY)!!,
                ).jsonObject
                val annotations = attachment["annotations"]!!.jsonArray
                assertEquals(2, annotations.size)
                val first = annotations[0].jsonObject
                assertEquals("OEBPS/ch1.xhtml", first["chapterHref"]!!.jsonPrimitive.content)
                assertEquals(null, first["quote"]!!.jsonPrimitive.contentOrNull)
                assertFalse(first.containsKey("chapterFingerprint"))
                assertFalse(first.containsKey("prefix"))
                assertFalse(first.containsKey("suffix"))
                val second = annotations[1].jsonObject
                assertEquals(null, second["quote"]!!.jsonPrimitive.contentOrNull)
                val b = attachment["bookmarks"]!!.jsonArray[0].jsonObject
                assertEquals("b-1", b["uuid"]!!.jsonPrimitive.content)
                assertEquals(null, b["quote"]!!.jsonPrimitive.contentOrNull)
                assertFalse(b.containsKey("chapterFingerprint"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 四类内容都写进同一份附件：正文与 OPF 一个字节不动，仅追加附件。 */
    @Test
    fun `four-category export writes attachment and keeps body untouched`() {
        val dir = Files.createTempDirectory("notes-epub").toFile()
        try {
            val source = makeBook(dir)
            val originalChapterBytes = ZipEpubResourceReader(source.absolutePath).use { it.readBytes("OEBPS/ch1.xhtml") }
            val originalOpfBytes = ZipEpubResourceReader(source.absolutePath).use { it.readBytes("OEBPS/content.opf") }
            val output = File(dir, "out.epub")
            val bookmark = Bookmark(
                bookId = 1,
                chapter = 0,
                charStart = 6,
                charEnd = 11,
                quote = "world",
                createdAt = 1100L,
                uuid = "b-1",
                updatedAt = 2100L,
            )
            val revision = TextRevision(
                bookId = 1,
                chapter = 0,
                charStart = 0,
                charEnd = 1,
                text = "J",
                originalText = "H",
                editedText = "J",
                styles = listOf(RevisionStyleSpan(0, 1, RevisionStyle("b"))),
                delta = 0,
                groupId = 9L,
                createdAt = 1200L,
                updatedAt = 2200L,
                uuid = "r-1",
            )
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath,
                    output.absolutePath,
                    annotations = listOf(annotation(0, 5)),
                    bookmarks = listOf(bookmark),
                    bookmarkRemoved = listOf(DeletedBookmark("b-gone", 1, 3000L)),
                    settings = BookSettings(fontSize = 99, layoutTheme = "modern"),
                    revisions = listOf(revision),
                    revisionRemoved = listOf(DeletedRevision("r-gone", 1, 4000L)),
                ),
            )
            ZipEpubResourceReader(output.absolutePath).use { reader ->
                assertTrue(
                    "章节正文未被修订烘焙",
                    reader.readBytes("OEBPS/ch1.xhtml")!!.contentEquals(originalChapterBytes),
                )
                assertTrue(
                    "OPF 未被改动",
                    reader.readBytes("OEBPS/content.opf")!!.contentEquals(originalOpfBytes),
                )
                val attachment = Json.parseToJsonElement(
                    reader.readText(ANNOTATION_ATTACHMENT_ENTRY)!!,
                ).jsonObject
                assertEquals(1, attachment["annotations"]!!.jsonArray.size)
                val b = attachment["bookmarks"]!!.jsonArray[0].jsonObject
                assertEquals("b-1", b["uuid"]!!.jsonPrimitive.content)
                assertEquals(6, b["charStart"]!!.jsonPrimitive.content.toInt())
                assertEquals(11, b["charEnd"]!!.jsonPrimitive.content.toInt())
                assertEquals(2100L, b["updatedAt"]!!.jsonPrimitive.content.toLong())
                assertFalse(b.containsKey("chapterFingerprint"))
                val bt = attachment["bookmarkRemoved"]!!.jsonArray[0].jsonObject
                assertEquals("b-gone", bt["uuid"]!!.jsonPrimitive.content)
                assertEquals(3000L, bt["deletedAt"]!!.jsonPrimitive.content.toLong())
                val settings = attachment["settings"]!!.jsonObject
                assertEquals(99, settings["fontSize"]!!.jsonPrimitive.content.toInt())
                assertEquals("modern", settings["layoutTheme"]!!.jsonPrimitive.content)
                val r = attachment["revisions"]!!.jsonArray[0].jsonObject
                assertEquals("r-1", r["uuid"]!!.jsonPrimitive.content)
                assertEquals(0, r["charStart"]!!.jsonPrimitive.content.toInt())
                assertEquals(1, r["charEnd"]!!.jsonPrimitive.content.toInt())
                assertEquals("J", r["text"]!!.jsonPrimitive.content)
                assertEquals("H", r["originalText"]!!.jsonPrimitive.content)
                assertEquals("J", r["editedText"]!!.jsonPrimitive.content)
                assertTrue(r["styles"]!!.jsonPrimitive.content.contains("\"b\""))
                assertEquals(9L, r["groupId"]!!.jsonPrimitive.content.toLong())
                assertEquals(2200L, r["updatedAt"]!!.jsonPrimitive.content.toLong())
                assertFalse(r.containsKey("chapterFingerprint"))
                val rt = attachment["revisionRemoved"]!!.jsonArray[0].jsonObject
                assertEquals("r-gone", rt["uuid"]!!.jsonPrimitive.content)
                assertEquals(4000L, rt["deletedAt"]!!.jsonPrimitive.content.toLong())
            }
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
}
