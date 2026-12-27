package orilumn.reader.data.annotation

import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.data.bookmark.DeletedBookmark
import orilumn.reader.data.epub.ParsedAnnotationTombstone
import orilumn.reader.data.epub.ParsedBookmarkEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 书签读回合并 A 方案单测：uuid + 时间新者胜、墓碑传播/防复活、章指纹整章校验。 */
class BookmarkMergeTest {

    private fun local(
        id: Long = 1,
        uuid: String? = "b1",
        updatedAt: Long = 100,
        chapter: Int = 0,
        start: Int = 1,
        end: Int = 4,
        quote: String? = "旧",
    ) = Bookmark(
        id = id,
        bookId = 7,
        chapter = chapter,
        charStart = start,
        charEnd = end,
        quote = quote,
        createdAt = 50,
        uuid = uuid,
        updatedAt = updatedAt,
    )

    private fun entry(
        uuid: String? = "b1",
        updatedAt: Long = 300,
        chapter: Int = 0,
        start: Int = 2,
        end: Int = 5,
        quote: String? = "新",
        fingerprint: String = "fp0",
    ) = ParsedBookmarkEntry(
        uuid = uuid,
        chapter = chapter,
        chapterHref = "ch$chapter.xhtml",
        charStart = start,
        charEnd = end,
        chapterFingerprint = fingerprint,
        fileFingerprint = "ffp",
        quote = quote,
        createdAt = 60,
        updatedAt = updatedAt,
    )

    @Test
    fun `attachment newer wins the whole row`() {
        val plan = mergeBookmarkAttachment(
            listOf(local()),
            listOf(entry(updatedAt = 300)),
            bookId = 7,
            chapterFingerprint = { "fp0" },
        )
        assertTrue(plan.inserts.isEmpty())
        assertTrue(plan.deletes.isEmpty())
        val u = plan.updates.single()
        assertEquals(1L, u.id)
        assertEquals("b1", u.uuid)
        assertEquals(2, u.charStart)
        assertEquals(5, u.charEnd)
        assertEquals("新", u.quote)
        assertEquals(300L, u.updatedAt)
    }

    @Test
    fun `local newer or equal keeps local`() {
        val newerLocal = mergeBookmarkAttachment(
            listOf(local(updatedAt = 300)),
            listOf(entry(updatedAt = 200)),
            bookId = 7,
            chapterFingerprint = { "fp0" },
        )
        assertTrue(newerLocal.updates.isEmpty())
        assertTrue(newerLocal.inserts.isEmpty())

        val equal = mergeBookmarkAttachment(
            listOf(local(updatedAt = 200)),
            listOf(entry(updatedAt = 200)),
            bookId = 7,
            chapterFingerprint = { "fp0" },
        )
        assertTrue(equal.updates.isEmpty())
    }

    @Test
    fun `unknown uuid inserts and local-only is kept`() {
        val plan = mergeBookmarkAttachment(
            listOf(local(uuid = "local-only")),
            listOf(entry(uuid = "new", updatedAt = 300)),
            bookId = 7,
            chapterFingerprint = { "fp0" },
        )
        assertEquals("new", plan.inserts.single().uuid)
        assertEquals(7L, plan.inserts.single().bookId)
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.deletes.isEmpty())
    }

    @Test
    fun `attachment tombstone deletes local`() {
        val plan = mergeBookmarkAttachment(
            listOf(local(uuid = "b1", updatedAt = 100)),
            emptyList(),
            bookId = 7,
            tombstones = listOf(ParsedAnnotationTombstone("b1", 200)),
        )
        val d = plan.deletes.single()
        assertEquals(1L, d.id)
        assertEquals("b1", d.uuid)
        assertEquals(200L, d.deletedAt)
    }

    @Test
    fun `local tombstone prevents resurrection unless entry is newer`() {
        val blocked = mergeBookmarkAttachment(
            emptyList(),
            listOf(entry(uuid = "b1", updatedAt = 100)),
            bookId = 7,
            deleted = listOf(DeletedBookmark("b1", 7, 100)),
            chapterFingerprint = { "fp0" },
        )
        assertTrue(blocked.inserts.isEmpty())

        val allowed = mergeBookmarkAttachment(
            emptyList(),
            listOf(entry(uuid = "b1", updatedAt = 200)),
            bookId = 7,
            deleted = listOf(DeletedBookmark("b1", 7, 100)),
            chapterFingerprint = { "fp0" },
        )
        assertEquals("b1", allowed.inserts.single().uuid)
    }

    @Test
    fun `chapter fingerprint mismatch skips the whole chapter`() {
        val plan = mergeBookmarkAttachment(
            emptyList(),
            listOf(
                entry(uuid = "ok", chapter = 0, fingerprint = "fp0"),
                entry(uuid = "bad", chapter = 1, fingerprint = "stale"),
            ),
            bookId = 7,
            chapterFingerprint = { ch ->
                when (ch) {
                    0 -> "fp0"
                    1 -> "current-fp1"
                    else -> null
                }
            },
        )
        assertEquals(listOf("ok"), plan.inserts.map { it.uuid })
    }

    @Test
    fun `missing chapter fingerprint skips that chapter`() {
        val plan = mergeBookmarkAttachment(
            emptyList(),
            listOf(entry(uuid = "b1", chapter = 3, fingerprint = "fp3")),
            bookId = 7,
            chapterFingerprint = { null },
        )
        assertTrue(plan.inserts.isEmpty())
    }

    @Test
    fun `uuidless entries are inserted when chapter fingerprint matches`() {
        val plan = mergeBookmarkAttachment(
            emptyList(),
            listOf(entry(uuid = null, updatedAt = 300)),
            bookId = 7,
            chapterFingerprint = { "fp0" },
        )
        assertEquals(1, plan.inserts.size)
        assertEquals(null, plan.inserts.single().uuid)
    }
}
