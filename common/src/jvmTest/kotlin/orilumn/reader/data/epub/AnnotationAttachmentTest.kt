package orilumn.reader.data.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 附件构建与指纹单测（可行性分析 §3.4 / §3.2.1）：JSON 形状、转义、可空字段、
 * 颜色格式、指纹确定性与「文件指纹 = 文本指纹」的同口径。
 */
class AnnotationAttachmentTest {

    private val book = AttachmentBookInfo(uid = "uid-1", title = "测试书", author = "作者", spineCount = 3)

    private fun sample() = AttachmentAnnotation(
        uuid = "u-1",
        chapter = 2,
        chapterHref = "OEBPS/ch3.xhtml",
        charStart = 10,
        charEnd = 20,
        chapterFingerprint = contentFingerprint("章文本"),
        fileFingerprint = fileFingerprintOf("fileA"),
        kind = "highlight",
        color = "#aarrggbb-placeholder",
        lineStyle = "straight",
        quote = "引号\"与\n换行",
        prefix = "前文",
        suffix = "后文",
        note = "批注\"文字\"",
        createdAt = 1000L,
        updatedAt = 2000L,
    )

    /** 临时文件内容（fileFingerprint 用）。 */
    private fun fileFingerprintOf(tag: String): String {
        val f = File.createTempFile("attach-$tag-", ".txt").apply {
            writeText("源文件内容")
            deleteOnExit()
        }
        return fileFingerprint(f.absolutePath)
    }

    @Test
    fun `json shape follows the spec`() {
        val json = buildAnnotationAttachment(book, listOf(sample()), listOf(AttachmentTombstone("gone", 3000L)))
            .decodeToString()
        assertTrue(json, json.contains("\"version\":$ANNOTATION_ATTACHMENT_VERSION"))
        assertTrue(json, json.contains("\"uid\":\"uid-1\""))
        assertTrue(json, json.contains("\"title\":\"测试书\""))
        assertTrue(json, json.contains("\"author\":\"作者\""))
        assertTrue(json, json.contains("\"spineCount\":3"))
        assertTrue(json, json.contains("\"uuid\":\"u-1\""))
        assertTrue(json, json.contains("\"chapter\":2"))
        assertTrue(json, json.contains("\"chapterHref\":\"OEBPS/ch3.xhtml\""))
        assertTrue(json, json.contains("\"charStart\":10"))
        assertTrue(json, json.contains("\"charEnd\":20"))
        assertTrue(json, json.contains("\"kind\":\"highlight\""))
        assertTrue(json, json.contains("\"lineStyle\":\"straight\""))
        assertTrue(json, json.contains("\"createdAt\":1000"))
        assertTrue(json, json.contains("\"updatedAt\":2000"))
        assertTrue(json, json.contains("\"uuid\":\"gone\""))
        assertTrue(json, json.contains("\"deletedAt\":3000"))
    }

    @Test
    fun `quotes and newlines in text are escaped not corrupted`() {
        val json = buildAnnotationAttachment(book, listOf(sample()), emptyList()).decodeToString()
        // 转义后的形状（\" 与 \n），读回解码必须还原原值。
        assertTrue(json, json.contains("引号\\\"与\\n换行"))
        assertTrue(json, json.contains("批注\\\"文字\\\""))
    }

    @Test
    fun `nullable fields emit json null`() {
        val bare = sample().copy(
            uuid = null,
            color = null,
            quote = null,
            prefix = null,
            suffix = null,
            note = null,
        )
        val json = buildAnnotationAttachment(book, listOf(bare), emptyList()).decodeToString()
        assertTrue(json, json.contains("\"uuid\":null"))
        assertTrue(json, json.contains("\"color\":null"))
        assertTrue(json, json.contains("\"quote\":null"))
        assertTrue(json, json.contains("\"note\":null"))
        // 作者可空同理。
        val noAuthor = buildAnnotationAttachment(book.copy(author = null), emptyList(), emptyList()).decodeToString()
        assertTrue(noAuthor, noAuthor.contains("\"author\":null"))
    }

    @Test
    fun `legacy fingerprint and context keys are omitted when not provided`() {
        val bareNote = sample().copy(chapterFingerprint = "", prefix = null, suffix = null)
        val bareBookmark = AttachmentBookmark(
            uuid = "b-1",
            chapter = 0,
            chapterHref = "OEBPS/ch1.xhtml",
            charStart = 1,
            charEnd = 3,
            fileFingerprint = "ffp",
            quote = "摘录",
            createdAt = 10L,
            updatedAt = 20L,
        )
        val bareRevision = AttachmentRevision(
            uuid = "r-1",
            chapter = 0,
            chapterHref = "OEBPS/ch1.xhtml",
            charStart = 0,
            charEnd = 1,
            fileFingerprint = "ffp",
            text = "改后",
            originalText = "改前",
            editedText = "改后",
            styles = "",
            delta = 0,
            groupId = 1L,
            createdAt = 10L,
            updatedAt = 20L,
        )
        val json = buildAnnotationAttachment(
            book,
            listOf(bareNote),
            emptyList(),
            bookmarks = listOf(bareBookmark),
            revisions = listOf(bareRevision),
        ).decodeToString()
        assertFalse(json, json.contains("\"chapterFingerprint\""))
        assertFalse(json, json.contains("\"prefix\""))
        assertFalse(json, json.contains("\"suffix\""))
        assertTrue(json, json.contains("\"quote\":\"摘录\""))
    }

    @Test
    fun `empty collections still emit arrays`() {
        val json = buildAnnotationAttachment(book, emptyList(), emptyList()).decodeToString()
        assertTrue(json, json.contains("\"annotations\":[]"))
        assertTrue(json, json.contains("\"removed\":[]"))
    }

    @Test
    fun `fingerprint is deterministic and content sensitive`() {
        assertEquals(contentFingerprint("同一文本"), contentFingerprint("同一文本"))
        assertNotEquals(contentFingerprint("文本A"), contentFingerprint("文本B"))
        // 空串也有稳定指纹（16 位十六进制）。
        assertEquals(16, contentFingerprint("").length)
    }

    @Test
    fun `file fingerprint matches text fingerprint for the same bytes`() {
        // 流式按字节哈希：同一份内容，文件指纹与文本指纹必须同值（同一把尺）。
        val text = "源文件内容"
        val f = File.createTempFile("attach-same-", ".txt").apply {
            writeText(text)
            deleteOnExit()
        }
        assertEquals(contentFingerprint(text), fileFingerprint(f.absolutePath))
    }
}