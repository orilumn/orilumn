package orilumn.reader.data.annotation

import orilumn.reader.data.epub.ParsedAnnotationTombstone
import orilumn.reader.data.epub.ParsedRevisionEntry
import orilumn.reader.data.revision.DeletedRevision
import orilumn.reader.data.revision.RevisionStyles
import orilumn.reader.data.revision.TextRevision

/** 正文修订合并计划（A 方案：uuid 对账 + 时间新者胜 + 墓碑）。 */
data class RevisionMergePlan(
    val inserts: List<TextRevision>,
    val updates: List<TextRevision>,
    val deletes: List<ImportedDelete>,
)

/**
 * 修订读回合并。除 uuid/时间/墓碑规则外，还保守维护「同章修订区间互不重叠」不变量：
 * 任何会导致重叠的插入或更新直接跳过（保留本地，不破坏现有章节重放）。
 */
fun mergeRevisionAttachment(
    local: List<TextRevision>,
    entries: List<ParsedRevisionEntry>,
    bookId: Long,
    deleted: List<DeletedRevision> = emptyList(),
    tombstones: List<ParsedAnnotationTombstone> = emptyList(),
): RevisionMergePlan {
    val localByUuid = HashMap<String, TextRevision>(local.size)
    for (r in local) {
        val u = r.uuid ?: continue
        localByUuid.putIfAbsent(u, r)
    }
    val entriesByUuid = LinkedHashMap<String, ParsedRevisionEntry>()
    val uuidless = ArrayList<ParsedRevisionEntry>()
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

    val deletes = ArrayList<ImportedDelete>()
    val deletedIds = HashSet<Long>()
    for ((uuid, at) in tombByUuid) {
        val loc = localByUuid[uuid] ?: continue
        val entry = entriesByUuid[uuid]
        val deleteWins = entry == null || at >= entry.updatedAt
        if (deleteWins && at > loc.updatedAt) {
            deletes += ImportedDelete(loc.id, uuid, at)
            deletedIds += loc.id
        }
    }

    // 每章工作集（排除待删行），供重叠不变量校验；新插入的 id 视作排在已有行之后。
    val working = HashMap<Int, MutableList<TextRevision>>()
    for (r in local) {
        if (r.id in deletedIds) continue
        working.getOrPut(r.chapter) { ArrayList() } += r
    }

    val inserts = ArrayList<TextRevision>()
    val updates = ArrayList<TextRevision>()

    for ((uuid, entry) in entriesByUuid) {
        val loc = localByUuid[uuid]
        if (loc == null) {
            val localDeleted = localDeletedAt[uuid]
            if (localDeleted != null && localDeleted >= entry.updatedAt) continue
            val at = tombByUuid[uuid]
            if (at != null && at >= entry.updatedAt) continue
            val candidate = entry.toRevision(bookId) ?: continue
            val list = working.getOrPut(candidate.chapter) { ArrayList() }
            list += candidate
            if (isValidRevisionSet(list)) {
                inserts += candidate
            } else {
                list.remove(candidate)
            }
            continue
        }
        val at = tombByUuid[uuid]
        if (at != null && at >= entry.updatedAt) continue
        if (entry.updatedAt <= loc.updatedAt) continue
        val candidate = entry.toRevision(bookId)?.copy(
            id = loc.id,
            bookId = loc.bookId,
            uuid = loc.uuid,
        ) ?: continue
        val list = working.getOrPut(loc.chapter) { ArrayList() }
        val idx = list.indexOfFirst { it.id == loc.id }
        if (idx < 0) continue
        val old = list[idx]
        list[idx] = candidate
        var ok = isValidRevisionSet(list)
        if (ok && candidate.chapter != loc.chapter) {
            // 跨章移动：旧章移除后也须保持不变量。
            list[idx] = old
            list.removeAt(idx)
            working.getOrPut(candidate.chapter) { ArrayList() } += candidate
            ok = isValidRevisionSet(working[candidate.chapter]!!) && isValidRevisionSet(list)
            if (!ok) {
                working[candidate.chapter]!!.remove(candidate)
                list.add(old)
            }
        } else if (!ok) {
            list[idx] = old
        }
        if (ok) updates += candidate
    }

    for (e in uuidless) {
        val candidate = e.toRevision(bookId) ?: continue
        val list = working.getOrPut(candidate.chapter) { ArrayList() }
        list += candidate
        if (isValidRevisionSet(list)) {
            inserts += candidate
        } else {
            list.remove(candidate)
        }
    }
    return RevisionMergePlan(inserts, updates, deletes)
}

/** 同章修订排序后必须满足 `start >= prevEnd`（与 ChapterRevisionMap 同一不变量）。 */
private fun isValidRevisionSet(list: List<TextRevision>): Boolean {
    val sorted = list.sortedWith(compareBy({ it.charStart }, { if (it.id == 0L) Long.MAX_VALUE else it.id }))
    var prevEnd = -1
    for (r in sorted) {
        if (r.charStart < prevEnd) return false
        prevEnd = r.charEnd
    }
    return true
}

private fun ParsedRevisionEntry.toRevision(bookId: Long): TextRevision? = runCatching {
    TextRevision(
        bookId = bookId,
        chapter = chapter,
        charStart = charStart,
        charEnd = charEnd,
        text = text,
        originalText = originalText,
        editedText = editedText,
        editRange = RevisionStyles.decodeEditRange(styles),
        styles = RevisionStyles.decode(styles),
        editedStyles = RevisionStyles.decodeEdited(styles),
        blockKinds = RevisionStyles.decodeBlocks(styles),
        editedBlocks = RevisionStyles.decodeEditedBlocks(styles),
        rowSources = RevisionStyles.decodeRowSources(styles),
        delta = delta,
        groupId = groupId,
        createdAt = createdAt,
        updatedAt = updatedAt,
        uuid = uuid,
    )
}.getOrNull()
