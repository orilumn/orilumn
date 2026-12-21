package orilumn.reader.data.annotation

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.epub.ANNOTATION_ATTACHMENT_ENTRY
import orilumn.reader.data.epub.AttachmentAnnotation
import orilumn.reader.data.epub.AttachmentBookInfo
import orilumn.reader.data.epub.AttachmentTombstone
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.epub.buildAnnotationAttachment
import orilumn.reader.data.epub.contentFingerprint
import orilumn.reader.db.OrilumnDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 读回编排单测（可行性分析 §5 P2）：真实 zip 书 + 真实库（内存 SQLite）跑完整链路——
 * 首次导入合并、同附件跳过、附件变化重新合并、无附件/坏附件不动库。
 */
class AnnotationReadbackTest {

    private fun freshDb(): LibraryDb {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        OrilumnDb.Schema.create(driver)
        return LibraryDb(OrilumnDb(driver))
    }

    /** 造一本带（或不带）附件的书包：mimetype + 正文 + 附件条目。 */
    private fun writeBook(tag: String, attachment: ByteArray?): File {
        val out = File.createTempFile("annotation-readback-$tag-", ".epub").apply { deleteOnExit() }
        writeZipTo(out, attachment)
        return out
    }

    /** 写到指定路径（已存在则覆盖：模拟书文件被替换）。 */
    private fun writeZipTo(out: File, attachment: ByteArray?) {
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("mimetype"))
            zip.write("application/epub+zip".encodeToByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("OEBPS/ch1.xhtml"))
            zip.write("<p>正文</p>".encodeToByteArray())
            zip.closeEntry()
            if (attachment != null) {
                zip.putNextEntry(ZipEntry(ANNOTATION_ATTACHMENT_ENTRY))
                zip.write(attachment)
                zip.closeEntry()
            }
        }
    }

    private fun book() = AttachmentBookInfo(uid = "uid", title = "T", author = null, spineCount = 1)

    private fun entry(uuid: String, start: Int, end: Int, note: String? = null, updatedAt: Long = 100L) =
        AttachmentAnnotation(
            uuid = uuid, chapter = 0, chapterHref = "OEBPS/ch1.xhtml",
            charStart = start, charEnd = end,
            chapterFingerprint = contentFingerprint("正文"), fileFingerprint = "ffp",
            kind = "highlight", color = null, lineStyle = "straight",
            quote = null, prefix = null, suffix = null, note = note,
            createdAt = 50L, updatedAt = updatedAt,
        )

    @Test
    fun firstImportMergesAndRecordsFingerprint() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight,
                createdAt = 10L, updatedAt = 10L, uuid = "u-mine",
            ),
        )
        db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 5, charEnd = 8,
                kind = AnnotationKind.Highlight,
                createdAt = 10L, updatedAt = 10L, uuid = "u-update",
            ),
        )
        db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 9, charEnd = 12,
                kind = AnnotationKind.Highlight,
                createdAt = 10L, updatedAt = 10L, uuid = "u-delete",
            ),
        )
        val attachment = buildAnnotationAttachment(
            book(),
            listOf(
                entry("u-theirs", 20, 25, note = "别人的笔记", updatedAt = 200L),
                entry("u-update", 6, 9, note = "别处改过", updatedAt = 300L),
            ),
            listOf(AttachmentTombstone("u-delete", 250L)),
        )
        val file = writeBook("merge", attachment)
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertTrue(importAnnotationsFromAttachment(db, id, reader))
        }
        val rows = db.annotationsForBook(id)
        // 附件独有的进来、同 uuid 的新者整条胜出、本地独有的不动、墓碑删本地。
        assertEquals(setOf("u-mine", "u-theirs", "u-update"), rows.map { it.uuid }.toSet())
        assertEquals("别人的笔记", rows.single { it.uuid == "u-theirs" }.note)
        assertEquals("别处改过", rows.single { it.uuid == "u-update" }.note)
        assertEquals(300L, rows.single { it.uuid == "u-update" }.updatedAt)
        assertEquals(6, rows.single { it.uuid == "u-update" }.charStart)
        assertEquals(9, rows.single { it.uuid == "u-update" }.charEnd)
        assertEquals(listOf("u-delete"), db.deletedAnnotationsForBook(id).map { it.uuid })
        assertNotNull(db.importedAnnotationFingerprint(id))
    }

    @Test
    fun sameAttachmentIsNotReimported() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val attachment = buildAnnotationAttachment(
            book(), listOf(entry("u-theirs", 20, 25, note = "别人的笔记")), emptyList(),
        )
        val file = writeBook("skip", attachment)
        ZipEpubResourceReader(file.absolutePath).use {
            assertTrue(importAnnotationsFromAttachment(db, id, it))
        }
        // 再开同一份附件：指纹一致，跳过对账。
        ZipEpubResourceReader(file.absolutePath).use {
            assertFalse(importAnnotationsFromAttachment(db, id, it))
        }
        // 用户本地删掉一条：再开书也不复活（跳过对账，本地决定优先）。
        val row = db.annotationsForBook(id).single { it.uuid == "u-theirs" }
        db.deleteAnnotation(row.id)
        ZipEpubResourceReader(file.absolutePath).use {
            assertFalse(importAnnotationsFromAttachment(db, id, it))
        }
        assertTrue(db.annotationsForBook(id).none { it.uuid == "u-theirs" })
    }

    @Test
    fun changedAttachmentIsReimported() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val first = buildAnnotationAttachment(
            book(), listOf(entry("u-a", 20, 25, note = "第一版")), emptyList(),
        )
        val file = writeBook("reimport", first)
        ZipEpubResourceReader(file.absolutePath).use {
            assertTrue(importAnnotationsFromAttachment(db, id, it))
        }
        // 文件被替换（重新导出）：附件变了 → 指纹不同 → 重新对账。
        val second = buildAnnotationAttachment(
            book(),
            listOf(
                entry("u-a", 20, 25, note = "第二版", updatedAt = 500L),
                entry("u-b", 30, 35, note = "新增的一条", updatedAt = 500L),
            ),
            emptyList(),
        )
        writeZipTo(file, second) // 同路径覆盖：书文件被换掉。
        ZipEpubResourceReader(file.absolutePath).use {
            assertTrue(importAnnotationsFromAttachment(db, id, it))
        }
        val rows = db.annotationsForBook(id)
        assertEquals("第二版", rows.single { it.uuid == "u-a" }.note)
        assertEquals(500L, rows.single { it.uuid == "u-a" }.updatedAt)
        assertEquals("新增的一条", rows.single { it.uuid == "u-b" }.note)
    }

    @Test
    fun bookWithoutAttachmentIsNoOp() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val file = writeBook("noatt", null)
        ZipEpubResourceReader(file.absolutePath).use {
            assertFalse(importAnnotationsFromAttachment(db, id, it))
        }
        assertNull(db.importedAnnotationFingerprint(id))
    }

    @Test
    fun malformedAttachmentIsNoOpAndNotRecorded() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight,
                createdAt = 1L, updatedAt = 1L, uuid = "u-mine",
            ),
        )
        // 版本不符：拒读，库不动，指纹不记（下次开书重试）。
        val file = writeBook("bad", """{"version":999,"annotations":[],"removed":[]}""".encodeToByteArray())
        ZipEpubResourceReader(file.absolutePath).use {
            assertFalse(importAnnotationsFromAttachment(db, id, it))
        }
        assertNull(db.importedAnnotationFingerprint(id))
        assertEquals(1, db.annotationsForBook(id).size)
    }
}