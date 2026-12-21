package orilumn.reader.engine.epub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle
import orilumn.reader.data.epub.EpubParser
import orilumn.reader.data.epub.parseCalibreCollection
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.ChapterStructureCache
import orilumn.reader.engine.ImportStructures
import orilumn.reader.engine.html.HtmlTreeConverter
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
 * Calibre 集合导出编排单测（可行性分析 §2.5、§5 P4-5）：
 *  1. 基本导出：两条笔记（高亮/划线）各归其章，记录字段逐项核对，
 *     **写出侧必须过自家读入校验**（build → parse 往返）；
 *  2. 往返闭环：记录里的 CFI + 摘录喂回解析器 → 还原同一区间（读回不降级）；
 *  3. 守卫不过的章：记录照写但无 CFI、摘录退投影切片（读回摘录兜底仍可定位）；
 *  4. 章级放弃（章不在目录里）与条级放弃（无 uuid、无位置且摘录空）不拖累其余；
 *  5. 空笔记 → null；记录形状（book_id/format/timestamp/style 映射）。
 */
class CalibreCollectionExporterTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val container = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
        </container>
    """.trimIndent()

    private fun opf(chapters: Int): String {
        val items = (1..chapters).joinToString("\n") {
            """    <item id="ch$it" href="ch$it.xhtml" media-type="application/xhtml+xml"/>"""
        }
        val refs = (1..chapters).joinToString("") { """<itemref idref="ch$it"/>""" }
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="id">test</dc:identifier>
                <dc:title>测试书</dc:title>
                <dc:language>zh</dc:language>
              </metadata>
              <manifest>
            $items
              </manifest>
              <spine>$refs</spine>
            </package>
        """.trimIndent()
    }

    private fun chapter(title: String, body: String): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <html xmlns="http://www.w3.org/1999/xhtml">
          <head><title>$title</title></head>
          <body>$body</body>
        </html>
    """.trimIndent()

    private val ch1 = chapter("第一章", "<p>Hello world</p><p>Second paragraph.</p>")
    private val ch2 = chapter("第二章", "<p>Chapter two text.</p>")

    private fun makeBook(dir: File, chapters: Map<String, String>): File {
        val file = File(dir, "book.epub")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip".toByteArray())
            put("META-INF/container.xml", container.toByteArray())
            put("OEBPS/content.opf", opf(chapters.size).toByteArray())
            for ((name, xhtml) in chapters) put("OEBPS/$name", xhtml.toByteArray())
        }
        return file
    }

    private fun annotation(
        chapter: Int,
        start: Int,
        end: Int,
        uuid: String? = "u-$chapter-$start",
        kind: AnnotationKind = AnnotationKind.Highlight,
        color: Int? = 0xFFFFEB6B.toInt(),
        lineStyle: AnnotationLineStyle = AnnotationLineStyle.Straight,
        note: String? = null,
        updatedAt: Long = TS_FEB,
    ) = Annotation(
        bookId = 42,
        chapter = chapter,
        charStart = start,
        charEnd = end,
        kind = kind,
        color = color,
        lineStyle = lineStyle,
        note = note,
        createdAt = 1000L,
        updatedAt = updatedAt,
        uuid = uuid,
    )

    /** 与导出编排同尺的解析器（同 bundle/profile/尺寸），往返闭环用。 */
    private fun resolverFor(reader: ZipEpubResourceReader, href: String): CalibrePositionResolver {
        val parsed = HtmlTreeConverter(preserveSource = true).convertWithStyles(reader.readText(href)!!)!!
        val bundle = ImportStructures.collectChapterCssTexts(
            reader, href, parsed, ImportStructures.IMPORT_VIEWPORT,
        )
        val light = BoxChapterLayouter().prepareLight(
            parsed.tree, bundle, ImportStructures.IMPORT_PROFILE, CONTENT_W, ChapterStructureCache(), CONTENT_H,
        )
        return CalibrePositionResolver(light)
    }

    private fun export(dir: File, annotations: List<Annotation>, bookId: Long = 42): ByteArray? {
        val file = makeBook(dir, mapOf("ch1.xhtml" to ch1, "ch2.xhtml" to ch2))
        return CalibreCollectionExporter.exportCollection(file.absolutePath, bookId, annotations)
    }

    @Test
    fun basicExportRecordFields() {
        val bytes = export(
            temp.root,
            listOf(
                annotation(0, 6, 11, uuid = "u1", note = "看一下"),
                annotation(1, 0, 7, uuid = "u2", kind = AnnotationKind.Underline, color = null, lineStyle = AnnotationLineStyle.Wavy),
            ),
        )
        assertNotNull("有笔记必须出字节", bytes)
        val parsed = parseCalibreCollection(bytes!!)
        assertNotNull("写出侧必须过自家读入校验", parsed)
        assertEquals(0, parsed!!.skippedForeignFormat)
        val entries = parsed.bookmarks.entries
        assertEquals(2, entries.size)
        val a = entries.first { it.uuid == "u1" }
        assertEquals(0, a.spineIndex)
        assertEquals("/2/4/2/1:6", a.startCfi)
        assertEquals("/2/4/2/1:11", a.endCfi)
        assertEquals("world", a.text)
        assertEquals("看一下", a.note)
        assertEquals(AnnotationKind.Highlight, a.kind)
        assertEquals(0xFFFFEB6B.toInt(), a.color)
        assertEquals(AnnotationLineStyle.Straight, a.lineStyle)
        assertEquals(TS_FEB, a.timestampMs)
        val b = entries.first { it.uuid == "u2" }
        assertEquals(1, b.spineIndex)
        assertEquals("/2/4/2/1:0", b.startCfi)
        assertEquals("/2/4/2/1:7", b.endCfi)
        assertEquals("Chapter", b.text)
        assertNull(b.note)
        assertEquals(AnnotationKind.Underline, b.kind)
        assertEquals(AnnotationLineStyle.Wavy, b.lineStyle)
        assertTrue(b.color == null)
    }

    @Test
    fun roundTripResolverRestoresRanges() {
        val dir = temp.root
        val bytes = export(
            dir,
            listOf(
                annotation(0, 6, 11, uuid = "u1"),
                annotation(1, 0, 7, uuid = "u2"),
            ),
        )
        val parsed = parseCalibreCollection(bytes!!)!!
        ZipEpubResourceReader(File(dir, "book.epub").absolutePath).use { reader ->
            // href 与导出编排同口径：从解析出的 spine 取（含 OPF 目录前缀）。
            val book = EpubParser().parse(reader)
            val r1 = resolverFor(reader, book.spine[0].href)
            val h1 = parsed.bookmarks.entries.single { it.uuid == "u1" }
            val res1 = r1.resolve(h1.startCfi, h1.endCfi, h1.text)
            assertNotNull("读回解析应成功（摘录校验同尺）", res1)
            assertEquals(6, res1!!.charStart)
            assertEquals(11, res1.charEnd)
            val r2 = resolverFor(reader, book.spine[1].href)
            val h2 = parsed.bookmarks.entries.single { it.uuid == "u2" }
            val res2 = r2.resolve(h2.startCfi, h2.endCfi, h2.text)
            assertNotNull(res2)
            assertEquals(0, res2!!.charStart)
            assertEquals(7, res2.charEnd)
        }
    }

    @Test
    fun guardOffChapterWritesExcerptWithoutCfi() {
        val dir = temp.root
        // 注释夹在文本之间 → 文本合并分歧 → 守卫不过：本章记录照写但无 CFI、摘录退投影切片。
        val divergent = chapter("分歧章", "<p>ab<!--c-->cd</p>")
        val file = makeBook(dir, mapOf("ch1.xhtml" to divergent, "ch2.xhtml" to ch2))
        val bytes = CalibreCollectionExporter.exportCollection(
            file.absolutePath, 42,
            listOf(annotation(0, 0, 2, uuid = "u-div"), annotation(1, 0, 7, uuid = "u-ok")),
        )
        val parsed = parseCalibreCollection(bytes!!)!!
        val entries = parsed.bookmarks.entries
        assertEquals(2, entries.size)
        val div = entries.single { it.uuid == "u-div" }
        assertNull("守卫不过 → 无 CFI", div.startCfi)
        assertNull(div.endCfi)
        assertEquals("摘录退投影切片", "ab", div.text)
        val ok = entries.single { it.uuid == "u-ok" }
        assertNotNull("正常章照旧有 CFI", ok.startCfi)
    }

    @Test
    fun missingChapterDropsOnlyItsRecords() {
        val bytes = export(
            temp.root,
            listOf(annotation(5, 0, 3, uuid = "u-far"), annotation(0, 0, 5, uuid = "u-here")),
        )
        val parsed = parseCalibreCollection(bytes!!)!!
        assertEquals("章越界的条只丢自己", listOf("u-here"), parsed.bookmarks.entries.map { it.uuid })
    }

    @Test
    fun recordsWithoutUuidOrEvidenceAreSkipped() {
        val bytes = export(
            temp.root,
            listOf(
                annotation(0, 0, 5, uuid = null),
                annotation(0, 6, 11, uuid = "u-ok"),
            ),
        )
        val parsed = parseCalibreCollection(bytes!!)!!
        assertEquals(listOf("u-ok"), parsed.bookmarks.entries.map { it.uuid })
    }

    @Test
    fun emptyAnnotationsReturnNull() {
        assertNull(export(temp.root, emptyList()))
    }

    @Test
    fun recordShapeMatchesCalibreContract() {
        val bytes = export(
            temp.root,
            listOf(annotation(0, 6, 11, uuid = "u1", note = "看一下")),
            bookId = 9,
        )
        val root = Json.parseToJsonElement(bytes!!.decodeToString()).jsonObject
        assertEquals(1, root["version"]?.jsonPrimitive?.content?.toInt())
        assertEquals("calibre_annotation_collection", root["type"]?.jsonPrimitive?.content)
        val rec = root["annotations"]!!.jsonArray.single().jsonObject
        assertEquals("highlight", rec["type"]?.jsonPrimitive?.content)
        assertEquals("u1", rec["uuid"]?.jsonPrimitive?.content)
        assertEquals("2026-02-01T00:00:00.000Z", rec["timestamp"]?.jsonPrimitive?.content)
        assertEquals(0, rec["spine_index"]?.jsonPrimitive?.content?.toInt())
        assertEquals(9, rec["book_id"]?.jsonPrimitive?.content?.toInt())
        assertEquals("EPUB", rec["format"]?.jsonPrimitive?.content)
        assertEquals("world", rec["highlighted_text"]?.jsonPrimitive?.content)
        assertEquals("看一下", rec["notes"]?.jsonPrimitive?.content)
        // 高亮色恰为内置黄 → 内置色（查看器必渲染、读回逐位同色）。
        val style = rec["style"]!!.jsonObject
        assertEquals("builtin", style["type"]?.jsonPrimitive?.content)
        assertEquals("yellow", style["which"]?.jsonPrimitive?.content)
    }

    private companion object {
        const val CONTENT_W = 1600
        const val CONTENT_H = 2400

        /** 2026-02-01T00:00:00Z（与 CalibreCollectionTest 同值）。 */
        const val TS_FEB = 1769904000000L
    }
}