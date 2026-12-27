package orilumn.reader.data.annotation

import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.data.bookmark.DeletedBookmark
import orilumn.reader.data.epub.ParsedAnnotationTombstone
import orilumn.reader.data.epub.ParsedBookmarkEntry

/** 书签合并计划（A 方案，照批注合并语义）。 */
data class BookmarkMergePlan(
    val inserts: List<Bookmark>,
    val updates: List<Bookmark>,
    val deletes: List<ImportedDelete>,
)

/**
 * 书签读回合并：uuid 对账、时间新者整条胜出、墓碑传播与防复活。
 *
 * 章内容指纹校验：只合并当前章投影指纹与条目记录一致的章；不一致的章整章跳过
 * （不重定位、不合并）。[chapterFingerprint] 由宿主提供（当前 EPUB 章投影文本指纹）。
 */
fun mergeBookmarkAttachment(
    local: List<Bookmark>,
    entries: List<ParsedBookmarkEntry>,
    bookId: Long,
    deleted: List<DeletedBookmark> = emptyList(),
    tombstones: List<ParsedAnnotationTombstone> = emptyList(),
    chapterFingerprint: (Int) -> String? = { null },
): BookmarkMergePlan {
    // 整章指纹校验：按章分组，任一指纹缺失或不符即整章跳过。
    val validatedEntries = ArrayList<ParsedBookmarkEntry>()
    for ((chapter, group) in entries.groupBy { it.chapter }) {
        val current = chapterFingerprint(chapter) ?: continue
        if (group.any { it.chapterFingerprint != current }) continue
        validatedEntries += group
    }

    val localByUuid = HashMap<String, Bookmark>(local.size)
    for (b in local) {
        val u = b.uuid ?: continue
        localByUuid.putIfAbsent(u, b)
    }
    val entriesByUuid = LinkedHashMap<String, ParsedBookmarkEntry>()
    val uuidless = ArrayList<ParsedBookmarkEntry>()
    for (e in validatedEntries) {
        val u = e.uuid
        if (u == null) {
            uuidless += e
            continue
        }
        val cur = entriesByUuid[u]
        if (cur == null || e.updatedAt > cur.updatedAt) entriesByUuid[u] = e
    }
    val tombByUuid = LinkedHashMap<String, Long>()
    for (t in tombstones) {
        val cur = tombByUuid[t.uuid]
        if (cur == null || t.deletedAt > cur) tombByUuid[t.uuid] = t.deletedAt
    }
    val localDeletedAt = HashMap<String, Long>(deleted.size)
    for (d in deleted) {
        val cur = localDeletedAt[d.uuid]
        if (cur == null || d.deletedAt > cur) localDeletedAt[d.uuid] = d.deletedAt
    }

    val inserts = ArrayList<Bookmark>()
    val updates = ArrayList<Bookmark>()
    val deletes = ArrayList<ImportedDelete>()

    // 墓碑驱动的删除（条目并存时取时间新者；平手删胜）。
    for ((uuid, at) in tombByUuid) {
        val loc = localByUuid[uuid] ?: continue
        val entry = entriesByUuid[uuid]
        val deleteWins = entry == null || at >= entry.updatedAt
        if (deleteWins && at > loc.updatedAt) deletes += ImportedDelete(loc.id, uuid, at)
    }

    for ((uuid, entry) in entriesByUuid) {
        val loc = localByUuid[uuid]
        if (loc == null) {
            val localDeleted = localDeletedAt[uuid]
            if (localDeleted != null && localDeleted >= entry.updatedAt) continue
            val at = tombByUuid[uuid]
            if (at != null && at >= entry.updatedAt) continue
            inserts += entry.toBookmark(bookId)
            continue
        }
        val at = tombByUuid[uuid]
        if (at != null && at >= entry.updatedAt) continue
        if (entry.updatedAt > loc.updatedAt) {
            updates += loc.copy(
                chapter = entry.chapter,
                charStart = entry.charStart,
                charEnd = entry.charEnd,
                quote = entry.quote,
                createdAt = entry.createdAt,
                updatedAt = entry.updatedAt,
            )
        }
    }
    for (e in uuidless) inserts += e.toBookmark(bookId)
    return BookmarkMergePlan(inserts, updates, deletes)
}

private fun ParsedBookmarkEntry.toBookmark(bookId: Long): Bookmark = Bookmark(
    bookId = bookId,
    chapter = chapter,
    charStart = charStart,
    charEnd = charEnd,
    quote = quote,
    createdAt = createdAt,
    uuid = uuid,
    updatedAt = updatedAt,
)
