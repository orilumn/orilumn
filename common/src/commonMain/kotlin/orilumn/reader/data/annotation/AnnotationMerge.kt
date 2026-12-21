package orilumn.reader.data.annotation

import orilumn.reader.data.epub.ParsedAnnotationAttachment
import orilumn.reader.data.epub.ParsedAnnotationEntry

/**
 * 笔记读回的合并仲裁（可行性分析 §0.1 第 2 条、§2.4 合并规则、§3.4 读回）：
 * 书内附件与本地笔记按 uuid 对账，**纯逻辑**，不碰数据库——写库由调用方照计划执行。
 *
 * 规则（照 Calibre `merge_annotations`，§2.4）：
 * - 同 uuid 取时间新者**整条**胜出（不是字段级合并）；时间相同保留本地（「不覆盖本地更新的记录」）；
 * - 墓碑只要比本地新就删本地记录（删除传播）；
 * - 附件没有的本地笔记一律不动（目标端自己的笔记保留）；
 * - 本地没有的 uuid：附件条目插为新笔记；附件墓碑无事可做；
 * - 本地没有、但本地墓碑表里有删除记录的 uuid：**防复活**——删除时间不早于条目时间
 *   就不插（平手删胜）；条目更新才照插（新者胜）。没有这一条，用户删掉的笔记会被
 *   下一次对账原样插回（Calibre 文件不会携带本端的删除，必踩）。附件自带的墓碑
 *   不参与此判定（既定规则：本地没有的 uuid，条目照插、墓碑无事可做）；
 * - 无 uuid 的附件条目（存量老笔记导出、uuid 回填失败的残留）无法对账，照插不误——
 *   「所有笔记原样读回」优先，跨端身份缺失是存量数据的天花板（§0.1 第 7 条）。
 *
 * 坐标口径：附件坐标是导出产物自身文本坐标；读回时对端的书就是产物本身，产物坐标即其
 * 原书空间（§0.1 第 6 条），直接落库，不做换算。
 *
 * @param deleted 本地墓碑表（[LibraryDb.deletedAnnotationsForBook]）：只用于上面的防复活判定；
 * 缺省空表 = 不防复活（旧行为）。
 */

/** 合并计划：对本地库要执行的三类写动作。 */
data class AnnotationMergePlan(
    /** 新插入的笔记（bookId 已填；uuid 可能为空——写库侧按 [LibraryDb.addAnnotation] 同规则赋新值）。 */
    val inserts: List<Annotation>,
    /** 整条替换的笔记：id / bookId / uuid 是本地行的，其余字段全用附件里更新的值（含区间与 createdAt）。 */
    val updates: List<Annotation>,
    /** 要删除的笔记（墓碑比本地新）：带导入的删除时间，写库时留墓碑以便继续向外传播。 */
    val deletes: List<ImportedDelete>,
)

/** 一条导入驱动的删除：本地行 id + 其 uuid + 附件带来的删除时间。 */
data class ImportedDelete(
    val id: Long,
    val uuid: String,
    val deletedAt: Long,
)

/**
 * 对账：本地笔记 × 附件 → 写库计划。[bookId] 是目标端这本书的 id（插入的新笔记用它）。
 */
fun mergeAnnotationAttachment(
    local: List<Annotation>,
    attachment: ParsedAnnotationAttachment,
    bookId: Long,
    deleted: List<DeletedAnnotation> = emptyList(),
): AnnotationMergePlan {
    // 本地按 uuid 索引；库里 uuid 唯一（v4 / 派生都含 id），重复时保守取先见的一条。
    val localByUuid = HashMap<String, Annotation>(local.size)
    for (a in local) {
        val u = a.uuid ?: continue
        localByUuid.putIfAbsent(u, a)
    }

    // 附件条目按 uuid 去重（坏文件可能重复）：时间新者胜，平手取先见。
    val entriesByUuid = LinkedHashMap<String, ParsedAnnotationEntry>()
    val uuidless = ArrayList<ParsedAnnotationEntry>()
    for (e in attachment.entries) {
        val u = e.uuid
        if (u == null) {
            uuidless += e
            continue
        }
        val cur = entriesByUuid[u]
        if (cur == null || e.updatedAt > cur.updatedAt) entriesByUuid[u] = e
    }

    // 墓碑按 uuid 去重：时间新者胜。
    val tombstonesByUuid = LinkedHashMap<String, Long>()
    for (t in attachment.tombstones) {
        val cur = tombstonesByUuid[t.uuid]
        if (cur == null || t.deletedAt > cur) tombstonesByUuid[t.uuid] = t.deletedAt
    }

    val inserts = ArrayList<Annotation>()
    val updates = ArrayList<Annotation>()
    val deletes = ArrayList<ImportedDelete>()

    // 本地墓碑按 uuid 取最新删除时间：防复活判定用（下面 loc == null 分支）。
    val localDeletedAt = HashMap<String, Long>(deleted.size)
    for (d in deleted) {
        val cur = localDeletedAt[d.uuid]
        if (cur == null || d.deletedAt > cur) localDeletedAt[d.uuid] = d.deletedAt
    }

    for ((uuid, entry) in entriesByUuid) {
        val loc = localByUuid[uuid]
        if (loc == null) {
            // 防复活：本地墓碑表里有这条 uuid 的删除记录、且删除时间不早于条目 → 不插
            // （平手删胜，删除是更强信号）；条目更新才照插（新者胜）。附件自带的墓碑
            // 不参与判定：自有附件的既定规则是「本地没有的 uuid：条目插为新笔记、
            // 墓碑无事可做」（本端导出不会给同一 uuid 同时带条目与墓碑）。
            val localDeleted = localDeletedAt[uuid]
            if (localDeleted != null && localDeleted >= entry.updatedAt) continue
            inserts += entry.toAnnotation(bookId)
            continue
        }
        // 同 uuid 既有笔记条目又有墓碑（坏文件）：取时间更新者仲裁，平手删胜（删除是更强信号）。
        val tombstoneAt = tombstonesByUuid[uuid]
        if (tombstoneAt != null && tombstoneAt >= entry.updatedAt) {
            if (tombstoneAt > loc.updatedAt) deletes += ImportedDelete(loc.id, uuid, tombstoneAt)
            continue
        }
        if (entry.updatedAt > loc.updatedAt) {
            updates += loc.copy(
                chapter = entry.chapter,
                charStart = entry.charStart,
                charEnd = entry.charEnd,
                kind = entry.kind,
                color = entry.color,
                lineStyle = entry.lineStyle,
                note = entry.note,
                quote = entry.quote,
                createdAt = entry.createdAt,
                updatedAt = entry.updatedAt,
            )
        }
        // 更旧或平手：保留本地。
    }

    // 只有墓碑、没有笔记条目的 uuid。
    for ((uuid, deletedAt) in tombstonesByUuid) {
        if (entriesByUuid.containsKey(uuid)) continue
        val loc = localByUuid[uuid] ?: continue
        if (deletedAt > loc.updatedAt) deletes += ImportedDelete(loc.id, uuid, deletedAt)
    }

    // 无 uuid 的条目：无法对账，照插（写库侧赋新 uuid）。
    for (e in uuidless) inserts += e.toAnnotation(bookId)

    return AnnotationMergePlan(inserts, updates, deletes)
}

/** 附件条目 → 待插入的笔记（id=0 由写库侧填；uuid 原样，空则写库侧赋新值）。 */
private fun ParsedAnnotationEntry.toAnnotation(bookId: Long): Annotation = Annotation(
    bookId = bookId,
    chapter = chapter,
    charStart = charStart,
    charEnd = charEnd,
    kind = kind,
    color = color,
    lineStyle = lineStyle,
    note = note,
    quote = quote,
    createdAt = createdAt,
    updatedAt = updatedAt,
    uuid = uuid,
)