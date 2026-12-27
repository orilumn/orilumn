package orilumn.reader.data.annotation

import orilumn.reader.data.epub.ParsedAnnotationTombstone
import orilumn.reader.data.epub.ParsedRevisionEntry
import orilumn.reader.data.revision.DeletedRevision
import orilumn.reader.data.revision.TextRevision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 正文修订读回合并单测：时间和墓碑规则 + 同章区间不重叠不变量。 */
class RevisionMergeTest {

    private fun local(
        id: Long = 1,
        uuid: String? = "r1",
        chapter: Int = 0,
        start: Int = 0,
        end: Int = 5,
        text: String = "旧",
        updatedAt: Long = 100,
    ) = TextRevision(
        id = id,
        bookId = 7,
        chapter = chapter,
        charStart = start,
        charEnd = end,
        text = text,
        createdAt = 50,
        updatedAt = updatedAt,
        uuid = uuid,
    )

    private fun entry(
        uuid: String? = "r1",
        chapter: Int = 0,
        start: Int = 2,
        end: Int = 4,
        text: String = "新",
        updatedAt: Long = 300,
    ) = ParsedRevisionEntry(
        uuid = uuid,
        chapter = chapter,
        chapterHref = "ch$chapter.xhtml",
        charStart = start,
        charEnd = end,
        chapterFingerprint = "fp",
        fileFingerprint = "ffp",
        text = text,
        originalText = "原",
        editedText = text,
        styles = "",
        delta = 0,
        groupId = 1,
        createdAt = 60,
        updatedAt = updatedAt,
    )

    @Test
    fun `newer entry updates existing row`() {
        val plan = mergeRevisionAttachment(
            listOf(local()),
            listOf(entry(updatedAt = 300)),
            bookId = 7,
        )
        assertTrue(plan.inserts.isEmpty())
        assertTrue(plan.deletes.isEmpty())
        val u = plan.updates.single()
        assertEquals(1L, u.id)
        assertEquals("r1", u.uuid)
        assertEquals("新", u.text)
        assertEquals(300L, u.updatedAt)
    }

    @Test
    fun `overlapping insert is skipped`() {
        val plan = mergeRevisionAttachment(
            listOf(local(uuid = "r1", start = 0, end = 5)),
            listOf(entry(uuid = "r2", start = 3, end = 8)),
            bookId = 7,
        )
        assertTrue(plan.inserts.isEmpty())
    }

    @Test
    fun `adjacent and disjoint inserts are accepted`() {
        val plan = mergeRevisionAttachment(
            listOf(local(uuid = "r1", start = 0, end = 5)),
            listOf(
                entry(uuid = "adj", start = 5, end = 8),
                entry(uuid = "far", start = 10, end = 12),
            ),
            bookId = 7,
        )
        assertEquals(listOf("adj", "far"), plan.inserts.map { it.uuid })
    }

    @Test
    fun `overlapping update is skipped and keeps local row`() {
        val plan = mergeRevisionAttachment(
            listOf(
                local(id = 1, uuid = "r1", start = 0, end = 5, updatedAt = 100),
                local(id = 2, uuid = "r2", start = 6, end = 10, updatedAt = 100),
            ),
            listOf(entry(uuid = "r1", start = 3, end = 8, updatedAt = 300)),
            bookId = 7,
        )
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.inserts.isEmpty())
    }

    @Test
    fun `attachment tombstone deletes local and local tombstone prevents resurrection`() {
        val del = mergeRevisionAttachment(
            listOf(local(uuid = "r1", updatedAt = 100)),
            emptyList(),
            bookId = 7,
            tombstones = listOf(ParsedAnnotationTombstone("r1", 200)),
        )
        assertEquals("r1", del.deletes.single().uuid)
        assertEquals(200L, del.deletes.single().deletedAt)

        val blocked = mergeRevisionAttachment(
            emptyList(),
            listOf(entry(uuid = "r1", updatedAt = 100)),
            bookId = 7,
            deleted = listOf(DeletedRevision("r1", 7, 100)),
        )
        assertTrue(blocked.inserts.isEmpty())

        val allowed = mergeRevisionAttachment(
            emptyList(),
            listOf(entry(uuid = "r1", updatedAt = 200)),
            bookId = 7,
            deleted = listOf(DeletedRevision("r1", 7, 100)),
        )
        assertEquals("r1", allowed.inserts.single().uuid)
    }
}
