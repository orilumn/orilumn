package orilumn.reader.data.epub

import orilumn.reader.data.settings.BookSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 附件读回解析单测：与写侧构建器往返对账、拒读规则（版本 / 坏结构）、
 * 坏条目只丢自己、可空字段、身份指纹。
 */
class AnnotationAttachmentReaderTest {

    @Test
    fun `round trip preserves every field`() {
        val entry = AttachmentAnnotation(
            uuid = "u-1", chapter = 2, chapterHref = "OEBPS/ch3.xhtml",
            charStart = 10, charEnd = 20,
            chapterFingerprint = contentFingerprint("章文本"), fileFingerprint = "0123456789abcdef",
            kind = "underline", color = "#80ff0000", lineStyle = "wavy",
            quote = "摘录\"引号\"\n换行", prefix = "前文", suffix = "后文", note = "批注",
            createdAt = 111L, updatedAt = 222L,
        )
        val bytes = buildAnnotationAttachment(
            AttachmentBookInfo(uid = "uid-9", title = "书名", author = "作者", spineCount = 4),
            listOf(entry),
            listOf(AttachmentTombstone("gone", 333L)),
        )
        val parsed = parseAnnotationAttachment(bytes)
        assertNotNull(parsed)
        val p = parsed!!
        assertEquals(ANNOTATION_ATTACHMENT_VERSION, p.version)
        assertEquals("uid-9", p.bookUid)
        assertEquals("书名", p.bookTitle)
        assertEquals("作者", p.bookAuthor)
        assertEquals(4, p.spineCount)
        assertEquals(1, p.entries.size)
        val e = p.entries[0]
        assertEquals("u-1", e.uuid)
        assertEquals(2, e.chapter)
        assertEquals("OEBPS/ch3.xhtml", e.chapterHref)
        assertEquals(10, e.charStart)
        assertEquals(20, e.charEnd)
        assertEquals(contentFingerprint("章文本"), e.chapterFingerprint)
        assertEquals("0123456789abcdef", e.fileFingerprint)
        assertEquals("underline", e.kind.wire)
        assertEquals(0x80FF0000.toInt(), e.color)
        assertEquals("wavy", e.lineStyle.wire)
        assertEquals("摘录\"引号\"\n换行", e.quote)
        assertEquals("前文", e.prefix)
        assertEquals("后文", e.suffix)
        assertEquals("批注", e.note)
        assertEquals(111L, e.createdAt)
        assertEquals(222L, e.updatedAt)
        assertEquals(1, p.tombstones.size)
        assertEquals("gone", p.tombstones[0].uuid)
        assertEquals(333L, p.tombstones[0].deletedAt)
    }

    @Test
    fun `unknown version is rejected`() {
        val bytes = """{"version":2,"annotations":[],"removed":[]}""".encodeToByteArray()
        assertNull(parseAnnotationAttachment(bytes))
    }

    @Test
    fun `malformed json is rejected`() {
        assertNull(parseAnnotationAttachment("not json".encodeToByteArray()))
        assertNull(parseAnnotationAttachment("[]".encodeToByteArray()))
    }

    @Test
    fun `missing collections yield empty lists`() {
        val parsed = parseAnnotationAttachment("""{"version":1}""".encodeToByteArray())
        assertNotNull(parsed)
        assertEquals(0, parsed!!.entries.size)
        assertEquals(0, parsed.tombstones.size)
    }

    @Test
    fun `invalid entries are dropped without dragging the rest`() {
        val json = """
            {"version":1,"book":{"uid":"u","title":"t","spineCount":1},
             "annotations":[
               {"uuid":"ok","chapter":0,"chapterHref":"a","charStart":0,"charEnd":5,"kind":"highlight","lineStyle":"straight","createdAt":1,"updatedAt":2},
               {"uuid":"bad-range","chapter":0,"charStart":5,"charEnd":5},
               {"uuid":"bad-neg","chapter":0,"charStart":-1,"charEnd":5},
               {"uuid":"bad-missing","chapter":0,"charEnd":5}
             ],"removed":[{"uuid":"g","deletedAt":9}]}
        """.trimIndent()
        val parsed = parseAnnotationAttachment(json.encodeToByteArray())!!
        assertEquals(1, parsed.entries.size)
        assertEquals("ok", parsed.entries[0].uuid)
        assertEquals(1, parsed.tombstones.size)
    }

    @Test
    fun `null optional fields parse to defaults`() {
        val json = """{"version":1,"annotations":[{"uuid":null,"chapter":0,"charStart":0,"charEnd":3,"createdAt":1,"updatedAt":2}],"removed":[]}"""
        val parsed = parseAnnotationAttachment(json.encodeToByteArray())!!
        val e = parsed.entries[0]
        assertEquals(null, e.uuid)
        assertEquals(null, e.color)
        assertEquals(null, e.note)
        assertEquals(null, e.quote)
        assertEquals("", e.chapterFingerprint)
        assertEquals(null, e.prefix)
        assertEquals(null, e.suffix)
        // 缺 kind / lineStyle 走模型侧宽容默认（与库内老数据同规则）。
        assertEquals("highlight", e.kind.wire)
        assertEquals("straight", e.lineStyle.wire)
    }

    @Test
    fun `new attachment without legacy fingerprint and context parses`() {
        val note = AttachmentAnnotation(
            uuid = "u-new", chapter = 0, chapterHref = "OEBPS/ch1.xhtml",
            charStart = 0, charEnd = 3,
            fileFingerprint = "ffp",
            kind = "highlight", color = null, lineStyle = "straight",
            quote = "正文", note = null, createdAt = 1L, updatedAt = 2L,
        )
        val bookmark = AttachmentBookmark(
            uuid = "b-new", chapter = 0, chapterHref = "OEBPS/ch1.xhtml",
            charStart = 0, charEnd = 3,
            fileFingerprint = "ffp", quote = "正文", createdAt = 1L, updatedAt = 2L,
        )
        val revision = AttachmentRevision(
            uuid = "r-new", chapter = 0, chapterHref = "OEBPS/ch1.xhtml",
            charStart = 0, charEnd = 1,
            fileFingerprint = "ffp", text = "改后", originalText = "改前", editedText = "改后",
            styles = "", delta = 0, groupId = 0L, createdAt = 1L, updatedAt = 2L,
        )
        val bytes = buildAnnotationAttachment(
            AttachmentBookInfo(uid = "u", title = "t", author = null, spineCount = 1),
            annotations = listOf(note),
            removed = emptyList(),
            bookmarks = listOf(bookmark),
            revisions = listOf(revision),
        )
        val json = bytes.decodeToString()
        assertFalse(json.contains("\"chapterFingerprint\""))
        assertFalse(json.contains("\"prefix\""))
        assertFalse(json.contains("\"suffix\""))
        val parsed = parseAnnotationAttachment(bytes)!!
        assertEquals("", parsed.entries.single().chapterFingerprint)
        assertNull(parsed.entries.single().prefix)
        assertNull(parsed.entries.single().suffix)
        assertEquals("正文", parsed.entries.single().quote)
        assertEquals("", parsed.bookmarks.single().chapterFingerprint)
        assertEquals("正文", parsed.bookmarks.single().quote)
        assertEquals("", parsed.revisions.single().chapterFingerprint)
    }

    @Test
    fun `attachment identity is deterministic and content sensitive`() {
        assertEquals(
            attachmentIdentity("abc".encodeToByteArray()),
            attachmentIdentity("abc".encodeToByteArray()),
        )
        assertTrue(
            attachmentIdentity("abc".encodeToByteArray()) !=
                attachmentIdentity("abd".encodeToByteArray()),
        )
    }

    @Test
    fun `round trip preserves bookmarks settings and revisions`() {
        val bookmark = AttachmentBookmark(
            uuid = "b-1",
            chapter = 1,
            chapterHref = "OEBPS/ch2.xhtml",
            charStart = 3,
            charEnd = 9,
            chapterFingerprint = contentFingerprint("章二"),
            fileFingerprint = "fp",
            quote = "书签摘录",
            createdAt = 100L,
            updatedAt = 200L,
        )
        val revision = AttachmentRevision(
            uuid = "r-1",
            chapter = 0,
            chapterHref = "OEBPS/ch1.xhtml",
            charStart = 2,
            charEnd = 5,
            chapterFingerprint = contentFingerprint("章一"),
            fileFingerprint = "fp",
            text = "改后",
            originalText = "改前",
            editedText = "改后",
            styles = """{"v":1,"s":[]}""",
            delta = 1,
            groupId = 77L,
            createdAt = 300L,
            updatedAt = 400L,
        )
        val settings = BookSettings(fontSize = 99, layoutTheme = "modern")
        val bytes = buildAnnotationAttachment(
            AttachmentBookInfo(uid = "uid", title = "书", author = null, spineCount = 2),
            annotations = emptyList(),
            removed = emptyList(),
            bookmarks = listOf(bookmark),
            bookmarkRemoved = listOf(AttachmentTombstone("b-gone", 500L)),
            settings = settings,
            revisions = listOf(revision),
            revisionRemoved = listOf(AttachmentTombstone("r-gone", 600L)),
        )
        val parsed = parseAnnotationAttachment(bytes)!!
        assertEquals(1, parsed.bookmarks.size)
        val b = parsed.bookmarks[0]
        assertEquals("b-1", b.uuid)
        assertEquals(1, b.chapter)
        assertEquals(3, b.charStart)
        assertEquals(9, b.charEnd)
        assertEquals("书签摘录", b.quote)
        assertEquals(200L, b.updatedAt)
        assertEquals(1, parsed.bookmarkTombstones.size)
        assertEquals("b-gone", parsed.bookmarkTombstones[0].uuid)
        assertEquals(500L, parsed.bookmarkTombstones[0].deletedAt)
        assertEquals(99, parsed.settings?.fontSize)
        assertEquals("modern", parsed.settings?.layoutTheme)
        assertEquals(1, parsed.revisions.size)
        val r = parsed.revisions[0]
        assertEquals("r-1", r.uuid)
        assertEquals("改后", r.text)
        assertEquals("改前", r.originalText)
        assertEquals("""{"v":1,"s":[]}""", r.styles)
        assertEquals(1, r.delta)
        assertEquals(77L, r.groupId)
        assertEquals(1, parsed.revisionTombstones.size)
        assertEquals("r-gone", parsed.revisionTombstones[0].uuid)
        assertEquals(600L, parsed.revisionTombstones[0].deletedAt)
    }

    @Test
    fun `legacy attachment filename is still readable`() {
        val entry = AttachmentAnnotation(
            uuid = "u-old", chapter = 0, chapterHref = "a.xhtml",
            charStart = 0, charEnd = 3,
            chapterFingerprint = "fp", fileFingerprint = "ffp",
            kind = "highlight", color = null, lineStyle = "straight",
            quote = null, prefix = null, suffix = null, note = null,
            createdAt = 1L, updatedAt = 2L,
        )
        val legacyBytes = buildAnnotationAttachment(
            AttachmentBookInfo(uid = "u", title = "t", author = null, spineCount = 1),
            listOf(entry),
            emptyList(),
        )
        val reader = object : EpubResourceReader {
            override fun entries(): Sequence<String> =
                sequenceOf(LEGACY_ANNOTATION_ATTACHMENT_ENTRY.lowercase())

            override fun readText(path: String): String? = null

            override fun readBytes(path: String): ByteArray? =
                if (path.equals(LEGACY_ANNOTATION_ATTACHMENT_ENTRY, ignoreCase = true)) legacyBytes else null
        }
        val parsed = readAnnotationAttachment(reader)
        assertNotNull(parsed)
        assertEquals("u-old", parsed!!.entries.single().uuid)
    }

    @Test
    fun `new attachment filename takes precedence over legacy`() {
        val book = AttachmentBookInfo(uid = "u", title = "t", author = null, spineCount = 1)
        fun entry(uuid: String) = AttachmentAnnotation(
            uuid = uuid, chapter = 0, chapterHref = "a.xhtml",
            charStart = 0, charEnd = 3,
            chapterFingerprint = "fp", fileFingerprint = "ffp",
            kind = "highlight", color = null, lineStyle = "straight",
            quote = null, prefix = null, suffix = null, note = null,
            createdAt = 1L, updatedAt = 2L,
        )
        val newBytes = buildAnnotationAttachment(book, listOf(entry("u-new")), emptyList())
        val oldBytes = buildAnnotationAttachment(book, listOf(entry("u-old")), emptyList())
        val reader = object : EpubResourceReader {
            override fun entries(): Sequence<String> =
                sequenceOf(ANNOTATION_ATTACHMENT_ENTRY.lowercase(), LEGACY_ANNOTATION_ATTACHMENT_ENTRY.lowercase())

            override fun readText(path: String): String? = null

            override fun readBytes(path: String): ByteArray? = when {
                path.equals(ANNOTATION_ATTACHMENT_ENTRY, ignoreCase = true) -> newBytes
                path.equals(LEGACY_ANNOTATION_ATTACHMENT_ENTRY, ignoreCase = true) -> oldBytes
                else -> null
            }
        }
        assertEquals("u-new", readAnnotationAttachment(reader)?.entries?.single()?.uuid)
    }
}