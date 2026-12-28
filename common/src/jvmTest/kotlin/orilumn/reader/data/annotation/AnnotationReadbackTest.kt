package orilumn.reader.data.annotation

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.epub.ANNOTATION_ATTACHMENT_ENTRY
import orilumn.reader.data.epub.AttachmentAnnotation
import orilumn.reader.data.epub.AttachmentBookInfo
import orilumn.reader.data.epub.AttachmentBookmark
import orilumn.reader.data.epub.AttachmentTombstone
import orilumn.reader.data.epub.ParsedAnnotationEntry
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
 * 首次导入合并、同附件跳过、附件变化重新合并、无附件/坏附件不动库；
 * 进章核对（指纹一致直接命中 / 不符重定位 / 位置待确认标记的设与清）。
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
            assertNotNull(importAnnotationsFromAttachment(db, id, reader))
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
            assertNotNull(importAnnotationsFromAttachment(db, id, it))
        }
        // 再开同一份附件：指纹一致，跳过合并（附件仍返回：进章核对要用条目）。
        ZipEpubResourceReader(file.absolutePath).use {
            assertNotNull(importAnnotationsFromAttachment(db, id, it))
        }
        // 用户本地删掉一条：再开书也不复活（跳过对账，本地决定优先）。
        val row = db.annotationsForBook(id).single { it.uuid == "u-theirs" }
        db.deleteAnnotation(row.id)
        ZipEpubResourceReader(file.absolutePath).use {
            assertNotNull(importAnnotationsFromAttachment(db, id, it))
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
            assertNotNull(importAnnotationsFromAttachment(db, id, it))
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
            assertNotNull(importAnnotationsFromAttachment(db, id, it))
        }
        val rows = db.annotationsForBook(id)
        assertEquals("第二版", rows.single { it.uuid == "u-a" }.note)
        assertEquals(500L, rows.single { it.uuid == "u-a" }.updatedAt)
        assertEquals("新增的一条", rows.single { it.uuid == "u-b" }.note)
    }

    @Test
    fun newAttachmentWithoutChapterFingerprintMergesNotesAndBookmarks() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val attachment = buildAnnotationAttachment(
            book(),
            annotations = listOf(entry("u-note", 0, 3).copy(chapterFingerprint = "")),
            removed = emptyList(),
            bookmarks = listOf(
                AttachmentBookmark(
                    uuid = "b-new",
                    chapter = 0,
                    chapterHref = "OEBPS/ch1.xhtml",
                    charStart = 0,
                    charEnd = 2,
                    fileFingerprint = "ffp",
                    quote = "正文",
                    createdAt = 50L,
                    updatedAt = 100L,
                ),
            ),
        )
        val file = writeBook("newfmt", attachment)
        ZipEpubResourceReader(file.absolutePath).use {
            assertNotNull(importAnnotationsFromAttachment(db, id, it))
        }
        assertEquals(listOf("u-note"), db.annotationsForBook(id).map { it.uuid })
        assertEquals(listOf("b-new"), db.bookmarksForBook(id).map { it.uuid })
    }

    @Test
    fun bookWithoutAttachmentIsNoOp() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val file = writeBook("noatt", null)
        ZipEpubResourceReader(file.absolutePath).use {
            assertNull(importAnnotationsFromAttachment(db, id, it))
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
            assertNull(importAnnotationsFromAttachment(db, id, it))
        }
        assertNull(db.importedAnnotationFingerprint(id))
        assertEquals(1, db.annotationsForBook(id).size)
    }

    // ---- 进章核对（可行性分析 §3.2.1）----

    private fun parsedEntry(
        uuid: String?,
        chapter: Int = 0,
        start: Int,
        end: Int,
        fingerprint: String,
        quote: String? = null,
        prefix: String? = null,
        suffix: String? = null,
        updatedAt: Long = 100L,
    ) = ParsedAnnotationEntry(
        uuid = uuid, chapter = chapter, chapterHref = "OEBPS/ch1.xhtml",
        charStart = start, charEnd = end,
        chapterFingerprint = fingerprint, fileFingerprint = "ffp",
        kind = AnnotationKind.Highlight, color = null, lineStyle = AnnotationLineStyle.Straight,
        quote = quote, prefix = prefix, suffix = suffix, note = "n",
        createdAt = 50L, updatedAt = updatedAt,
    )

    @Test
    fun verifyFingerprintMatchLeavesRowAlone() = runBlocking {
        // 指纹一致：偏移直接命中——哪怕条目区间与库里不同（用户本地改过区间），也不拿条目覆盖；
        // 挂着旧「位置待确认」标记的清掉（位置已确认）。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val row = db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 10L, uuid = "u1",
            ),
        )
        db.setPositionUnverified(row.id, true)
        val text = "abcdef"
        val changed = verifyChapterAnnotationPositions(
            db, id, 0, text,
            listOf(parsedEntry("u1", start = 4, end = 7, fingerprint = contentFingerprint(text), quote = "def")),
        )
        assertFalse(changed)
        val after = db.annotationsForChapter(id, 0).single()
        assertEquals(0, after.charStart)
        assertEquals(3, after.charEnd)
        assertFalse(after.positionUnverified)
    }

    @Test
    fun verifyMismatchRelocatesUniqueHit() = runBlocking {
        // 指纹不符：摘录精确查找、唯一命中 → 区间移动；不刷 updatedAt（重定位不是用户编辑），
        // 其余字段不碰；旧「位置待确认」标记清掉（位置已确认）。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val row = db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 10L,
                note = "keep", quote = "target", uuid = "u1",
            ),
        )
        db.setPositionUnverified(row.id, true)
        val text = "xx target yy" // "target" 在 3..9，唯一命中
        val changed = verifyChapterAnnotationPositions(
            db, id, 0, text,
            listOf(parsedEntry("u1", start = 0, end = 3, fingerprint = "stale", quote = "target")),
        )
        assertTrue(changed)
        val after = db.annotationsForChapter(id, 0).single()
        assertEquals(3, after.charStart)
        assertEquals(9, after.charEnd)
        assertEquals(10L, after.updatedAt)
        assertEquals("keep", after.note)
        assertEquals("target", after.quote)
        assertFalse(after.positionUnverified)
    }

    @Test
    fun verifyMismatchWithoutHitKeepsOldAnchor() = runBlocking {
        // 无命中（位置待确认）：保留旧锚点，不擅自移动、不删除；标上标记由清单提示。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 2, charEnd = 5,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 10L, uuid = "u1",
            ),
        )
        val changed = verifyChapterAnnotationPositions(
            db, id, 0, "完全不相干的文本",
            listOf(parsedEntry("u1", start = 2, end = 5, fingerprint = "stale", quote = "target")),
        )
        assertFalse(changed)
        val after = db.annotationsForChapter(id, 0).single()
        assertEquals(2, after.charStart)
        assertEquals(5, after.charEnd)
        assertTrue(after.positionUnverified)
    }

    @Test
    fun verifyQuoteMatchConfirmsWithoutMoving() = runBlocking {
        // 新附件没有章指纹：按当前区间的可见摘录核对，一致直接确认（清旧标记、不移动）。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val row = db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 3, charEnd = 9,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 10L,
                note = "keep", quote = "target", uuid = "u1",
            ),
        )
        db.setPositionUnverified(row.id, true)
        val changed = verifyChapterAnnotationPositions(
            db, id, 0, "xx target yy",
            listOf(parsedEntry("u1", start = 0, end = 3, fingerprint = "", quote = "target")),
        )
        assertFalse(changed)
        val after = db.annotationsForChapter(id, 0).single()
        assertEquals(3, after.charStart)
        assertEquals(9, after.charEnd)
        assertEquals(10L, after.updatedAt)
        assertFalse(after.positionUnverified)
    }

    @Test
    fun verifyNoQuoteLeavesRowUntouched() = runBlocking {
        // 摘录为空/全空白：没有内容证据，不移动也不标待确认，已有标记也不动。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val row = db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 10L, uuid = "u1",
            ),
        )
        db.setPositionUnverified(row.id, true)
        val changed = verifyChapterAnnotationPositions(
            db, id, 0, "xx target yy",
            listOf(
                parsedEntry("u1", start = 0, end = 3, fingerprint = "stale", quote = null),
                parsedEntry("u1", start = 0, end = 3, fingerprint = "stale", quote = "   "),
            ),
        )
        assertFalse(changed)
        val after = db.annotationsForChapter(id, 0).single()
        assertEquals(0, after.charStart)
        assertEquals(3, after.charEnd)
        assertTrue(after.positionUnverified)
    }

    @Test
    fun verifyLocalNewerThanAttachmentIsNotOverwritten() = runBlocking {
        // 本地在附件条目之后改过：跳过核对，不拿旧附件的摘录区间覆盖用户调整。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val row = db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 200L, uuid = "u1",
            ),
        )
        db.setPositionUnverified(row.id, true)
        val changed = verifyChapterAnnotationPositions(
            db, id, 0, "xx target yy",
            listOf(parsedEntry("u1", start = 0, end = 3, fingerprint = "", quote = "target", updatedAt = 100L)),
        )
        assertFalse(changed)
        val after = db.annotationsForChapter(id, 0).single()
        assertEquals(0, after.charStart)
        assertEquals(3, after.charEnd)
        assertEquals(200L, after.updatedAt)
        assertTrue(after.positionUnverified)
    }

    @Test
    fun verifyComparesAfterDroppingSeamSpacesAndMapsRelocationBack() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        // 接缝空白在原文里还在（下标 2），摘录生成时被剔除。
        val matchRow = db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 5,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 10L, uuid = "u-match",
            ),
        )
        db.setPositionUnverified(matchRow.id, true)
        val matchChanged = verifyChapterAnnotationPositions(
            db, id, 0, "ab cd",
            listOf(parsedEntry("u-match", start = 0, end = 5, fingerprint = "", quote = "abcd")),
            seamSpaceOffsets = intArrayOf(2),
        )
        assertFalse(matchChanged)
        assertFalse(db.annotationsForChapter(id, 0).single { it.uuid == "u-match" }.positionUnverified)

        // 重定位在可见文本上命中，映射回原书坐标时应包含被剔除的接缝空白位。
        db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 10L, uuid = "u-move",
            ),
        )
        val text = "xx ab 甲乙 yy" // 接缝空白在 8
        val moveChanged = verifyChapterAnnotationPositions(
            db, id, 0, text,
            listOf(parsedEntry("u-move", start = 0, end = 3, fingerprint = "", quote = "甲乙yy")),
            seamSpaceOffsets = intArrayOf(8),
        )
        assertTrue(moveChanged)
        val moved = db.annotationsForChapter(id, 0).single { it.uuid == "u-move" }
        assertEquals(6, moved.charStart)
        assertEquals(11, moved.charEnd)
        assertEquals(10L, moved.updatedAt)
        assertEquals(false, moved.positionUnverified)
    }

    @Test
    fun verifyQuoteOfMaxLengthMatchesAsRangePrefix() = runBlocking {
        // 摘录最多 200 字：长度为 200 时允许只是区间前缀。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val text = "长".repeat(250)
        val row = db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 250,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 10L, uuid = "u1",
            ),
        )
        db.setPositionUnverified(row.id, true)
        val changed = verifyChapterAnnotationPositions(
            db, id, 0, text,
            listOf(parsedEntry("u1", start = 0, end = 250, fingerprint = "", quote = "长".repeat(200))),
        )
        assertFalse(changed)
        val after = db.annotationsForChapter(id, 0).single()
        assertEquals(0, after.charStart)
        assertEquals(250, after.charEnd)
        assertFalse(after.positionUnverified)
    }

    @Test
    fun verifyMissingOrNullUuidRowsAreLeftAlone() = runBlocking {
        // uuid 不在库里（本地已删）：不复活；无 uuid 的条目：不核对（本端导出必带 uuid）。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val text = "xx target yy"
        val changed = verifyChapterAnnotationPositions(
            db, id, 0, text,
            listOf(
                parsedEntry("u-gone", start = 0, end = 3, fingerprint = "stale", quote = "target"),
                parsedEntry(null, start = 0, end = 3, fingerprint = "stale", quote = "target"),
            ),
        )
        assertFalse(changed)
        assertTrue(db.annotationsForChapter(id, 0).isEmpty())
    }

    @Test
    fun verifyOtherChapterEntriesIgnored() = runBlocking {
        // 章序号只当提示：别章的条目不在本章核对（章节归属按规格后补）。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        db.addAnnotation(
            Annotation(
                bookId = id, chapter = 1, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 10L, uuid = "u1",
            ),
        )
        val text = "xx target yy"
        val changed = verifyChapterAnnotationPositions(
            db, id, 0, text,
            listOf(parsedEntry("u1", chapter = 1, start = 0, end = 3, fingerprint = "stale", quote = "target")),
        )
        assertFalse(changed)
        assertEquals(0, db.annotationsForChapter(id, 1).single().charStart)
    }

    @Test
    fun rangeEditClearsPositionMark() = runBlocking {
        // 用户拖过区间 = 位置已手动确认（§3.2.1 的出口）：清标记；只改批注文字不算确认。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val row = db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 10L, uuid = "u1",
            ),
        )
        db.setPositionUnverified(row.id, true)
        // 只改批注文字：区间没动 → 标记留着。
        db.updateAnnotation(row.copy(note = "改过了", updatedAt = 20L))
        assertTrue(db.annotationsForChapter(id, 0).single().positionUnverified)
        // 拖过区间：标记清掉。
        db.updateAnnotation(row.copy(charStart = 1, charEnd = 4, updatedAt = 30L))
        assertFalse(db.annotationsForChapter(id, 0).single().positionUnverified)
    }

    @Test
    fun importReplacementClearsPositionMark() = runBlocking {
        // 整条替换（时间新者胜出）：新区间来自附件，位置由进章核对重新判定 → 标记清零。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val row = db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, createdAt = 10L, updatedAt = 10L, uuid = "u1",
            ),
        )
        db.setPositionUnverified(row.id, true)
        db.applyAnnotationImport(
            id,
            AnnotationMergePlan(
                emptyList(),
                listOf(row.copy(charStart = 5, charEnd = 8, updatedAt = 200L)),
                emptyList(),
            ),
            "fp-1",
        )
        val after = db.annotationsForChapter(id, 0).single()
        assertEquals(5, after.charStart)
        assertEquals(8, after.charEnd)
        assertFalse(after.positionUnverified)
    }
}