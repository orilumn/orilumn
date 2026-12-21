package orilumn.reader.data.annotation

import orilumn.reader.data.epub.ParsedAnnotationAttachment
import orilumn.reader.data.epub.ParsedAnnotationEntry
import orilumn.reader.data.epub.ParsedAnnotationTombstone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 读回合并矩阵单测（可行性分析 §5 P2 验收：同 uuid 新旧、墓碑对本地、本地独有保留、
 * 无 uuid 照插、坏文件仲裁）。纯逻辑，不碰库。
 */
class AnnotationMergeTest {

    private fun local(
        id: Long,
        uuid: String?,
        updatedAt: Long = 100L,
        note: String? = null,
        kind: AnnotationKind = AnnotationKind.Highlight,
        color: Int? = null,
        start: Int = 0,
        end: Int = 5,
        chapter: Int = 0,
    ) = Annotation(
        id = id,
        bookId = 7,
        chapter = chapter,
        charStart = start,
        charEnd = end,
        kind = kind,
        color = color,
        note = note,
        createdAt = 50L,
        updatedAt = updatedAt,
        uuid = uuid,
    )

    private fun entry(
        uuid: String?,
        updatedAt: Long = 200L,
        createdAt: Long = 50L,
        note: String? = null,
        kind: AnnotationKind = AnnotationKind.Highlight,
        color: Int? = null,
        start: Int = 0,
        end: Int = 5,
        chapter: Int = 0,
    ) = ParsedAnnotationEntry(
        uuid = uuid,
        chapter = chapter,
        chapterHref = "OEBPS/ch1.xhtml",
        charStart = start,
        charEnd = end,
        chapterFingerprint = "fp",
        fileFingerprint = "ffp",
        kind = kind,
        color = color,
        lineStyle = AnnotationLineStyle.Straight,
        quote = null,
        prefix = null,
        suffix = null,
        note = note,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun attachment(
        entries: List<ParsedAnnotationEntry>,
        tombstones: List<ParsedAnnotationTombstone> = emptyList(),
    ) = ParsedAnnotationAttachment(
        version = 1,
        bookUid = "",
        bookTitle = "",
        bookAuthor = null,
        spineCount = 1,
        entries = entries,
        tombstones = tombstones,
    )

    @Test
    fun `attachment newer wins the whole entry`() {
        val loc = local(id = 1, uuid = "u1", note = "旧批注")
        val plan = mergeAnnotationAttachment(
            listOf(loc),
            attachment(listOf(entry("u1", updatedAt = 300, note = "新批注", color = 0x12345678, start = 2, end = 9))),
            bookId = 7,
        )
        assertTrue(plan.inserts.isEmpty())
        assertTrue(plan.deletes.isEmpty())
        assertEquals(1, plan.updates.size)
        val u = plan.updates[0]
        assertEquals("本地身份保留", 1L, u.id)
        assertEquals(7L, u.bookId)
        assertEquals("u1", u.uuid)
        assertEquals("新批注", u.note)
        assertEquals(0x12345678, u.color)
        assertEquals(2, u.charStart)
        assertEquals(9, u.charEnd)
        assertEquals(300L, u.updatedAt)
    }

    @Test
    fun `local newer keeps local`() {
        val loc = local(id = 1, uuid = "u1", updatedAt = 300, note = "本地新")
        val plan = mergeAnnotationAttachment(
            listOf(loc),
            attachment(listOf(entry("u1", updatedAt = 200, note = "附件旧"))),
            bookId = 7,
        )
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.deletes.isEmpty())
        assertTrue(plan.inserts.isEmpty())
    }

    @Test
    fun `equal timestamps keep local`() {
        val loc = local(id = 1, uuid = "u1", updatedAt = 200)
        val plan = mergeAnnotationAttachment(
            listOf(loc),
            attachment(listOf(entry("u1", updatedAt = 200))),
            bookId = 7,
        )
        assertTrue(plan.updates.isEmpty())
    }

    @Test
    fun `attachment entry for unknown uuid inserts`() {
        val plan = mergeAnnotationAttachment(
            emptyList(),
            attachment(listOf(entry("u9", note = "新笔记", color = 0x00FF0000))),
            bookId = 7,
        )
        assertEquals(1, plan.inserts.size)
        val i = plan.inserts[0]
        assertEquals(0L, i.id)
        assertEquals(7L, i.bookId)
        assertEquals("u9", i.uuid)
        assertEquals("新笔记", i.note)
        assertEquals(0x00FF0000, i.color)
    }

    @Test
    fun `local tombstone blocks re-insert of older entry`() {
        // 本地已删过（墓碑表）：附件条目不比删除新 → 不复活（平手删胜）。
        val plan = mergeAnnotationAttachment(
            emptyList(),
            attachment(listOf(entry("u1", updatedAt = 50))),
            bookId = 7,
            deleted = listOf(DeletedAnnotation(uuid = "u1", bookId = 7, deletedAt = 100)),
        )
        assertTrue(plan.inserts.isEmpty())
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.deletes.isEmpty())
    }

    @Test
    fun `entry newer than local tombstone inserts`() {
        // 条目比本地删除新 → 照插（新者胜）。
        val plan = mergeAnnotationAttachment(
            emptyList(),
            attachment(listOf(entry("u1", updatedAt = 200))),
            bookId = 7,
            deleted = listOf(DeletedAnnotation(uuid = "u1", bookId = 7, deletedAt = 100)),
        )
        assertEquals(1, plan.inserts.size)
        assertEquals("u1", plan.inserts[0].uuid)
    }

    @Test
    fun `uuidless entry inserts with null uuid`() {
        val plan = mergeAnnotationAttachment(
            emptyList(),
            attachment(listOf(entry(null, note = "存量老笔记"))),
            bookId = 7,
        )
        assertEquals(1, plan.inserts.size)
        assertEquals(null, plan.inserts[0].uuid)
        assertEquals("存量老笔记", plan.inserts[0].note)
    }

    @Test
    fun `tombstone newer deletes local`() {
        val loc = local(id = 3, uuid = "u3", updatedAt = 100)
        val plan = mergeAnnotationAttachment(
            listOf(loc),
            attachment(emptyList(), listOf(ParsedAnnotationTombstone("u3", 200))),
            bookId = 7,
        )
        assertEquals(listOf(ImportedDelete(id = 3, uuid = "u3", deletedAt = 200)), plan.deletes)
        assertTrue(plan.updates.isEmpty())
    }

    @Test
    fun `tombstone older keeps local`() {
        val loc = local(id = 3, uuid = "u3", updatedAt = 300)
        val plan = mergeAnnotationAttachment(
            listOf(loc),
            attachment(emptyList(), listOf(ParsedAnnotationTombstone("u3", 200))),
            bookId = 7,
        )
        assertTrue(plan.deletes.isEmpty())
    }

    @Test
    fun `tombstone for unknown uuid is a no-op`() {
        val plan = mergeAnnotationAttachment(
            listOf(local(id = 1, uuid = "other")),
            attachment(emptyList(), listOf(ParsedAnnotationTombstone("ghost", 999))),
            bookId = 7,
        )
        assertTrue(plan.deletes.isEmpty())
    }

    @Test
    fun `local-only notes are untouched`() {
        val loc = local(id = 1, uuid = "mine", note = "目标端自己的笔记")
        val plan = mergeAnnotationAttachment(
            listOf(loc),
            attachment(listOf(entry("theirs"))),
            bookId = 7,
        )
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.deletes.isEmpty())
        assertEquals(1, plan.inserts.size)
        assertEquals("theirs", plan.inserts[0].uuid)
    }

    @Test
    fun `local without uuid never matches`() {
        val loc = local(id = 5, uuid = null, updatedAt = 100)
        val plan = mergeAnnotationAttachment(
            listOf(loc),
            attachment(listOf(entry("whatever", updatedAt = 999)), listOf(ParsedAnnotationTombstone("whatever", 999))),
            bookId = 7,
        )
        // 无 uuid 的本地行不参与对账：附件条目照插，墓碑落不到它头上。
        assertEquals(1, plan.inserts.size)
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.deletes.isEmpty())
    }

    @Test
    fun `duplicate uuid entries in attachment take the newer`() {
        val plan = mergeAnnotationAttachment(
            emptyList(),
            attachment(listOf(entry("u1", updatedAt = 100, note = "旧"), entry("u1", updatedAt = 300, note = "新"))),
            bookId = 7,
        )
        assertEquals(1, plan.inserts.size)
        assertEquals("新", plan.inserts[0].note)
    }

    @Test
    fun `malformed entry plus tombstone arbitrates by time`() {
        val loc = local(id = 1, uuid = "u1", updatedAt = 100)
        // 墓碑更新 → 删胜。
        val plan = mergeAnnotationAttachment(
            listOf(loc),
            attachment(listOf(entry("u1", updatedAt = 150)), listOf(ParsedAnnotationTombstone("u1", 400))),
            bookId = 7,
        )
        assertEquals(1, plan.deletes.size)
        assertTrue(plan.updates.isEmpty())
        // 平手 → 删胜（删除是更强信号）。
        val tie = mergeAnnotationAttachment(
            listOf(loc),
            attachment(listOf(entry("u1", updatedAt = 400)), listOf(ParsedAnnotationTombstone("u1", 400))),
            bookId = 7,
        )
        assertEquals(1, tie.deletes.size)
        assertTrue(tie.updates.isEmpty())
    }

    @Test
    fun `empty attachment yields empty plan`() {
        val plan = mergeAnnotationAttachment(
            listOf(local(id = 1, uuid = "u1")),
            attachment(emptyList()),
            bookId = 7,
        )
        assertTrue(plan.inserts.isEmpty())
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.deletes.isEmpty())
    }
}