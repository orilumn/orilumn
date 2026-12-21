package orilumn.reader.data.epub

import org.junit.Assert.assertEquals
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
        // 缺 kind / lineStyle 走模型侧宽容默认（与库内老数据同规则）。
        assertEquals("highlight", e.kind.wire)
        assertEquals("straight", e.lineStyle.wire)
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
}