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
 * 合并阶段不做章指纹校验（旧附件里的 `chapterFingerprint` 只留在条目里，不参与合并），
 * 避免在开书/导入时重算全书章投影；外部改书后的位置偏移沿用已知限制与导入警告。
 */
fun mergeBookmarkAttachment(
    local: List<Bookmark>,
    entries: List<ParsedBookmarkEntry>,
    bookId: Long,
    deleted: List<DeletedBookmark> = emptyList(),
    tombstones: List<ParsedAnnotationTombstone> = emptyList(),
): BookmarkMergePlan {
    val localByUuid = HashMap<String, Bookmark>(local.size)
    for (b in local) {
        val u = b.uuid ?: continue
        localByUuid.putIfAbsent(u, b)
    }
    val entriesByUuid = LinkedHashMap<String, ParsedBookmarkEntry>()
    val uuidless = ArrayList<ParsedBookmarkEntry>()
    for (e in entries) {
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
