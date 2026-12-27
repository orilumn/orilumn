package orilumn.reader.data.epub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull

/**
 * Calibre 离线交换集合文件（可行性分析 §2.5、§5 P4-5）：`calibredb annotations
 * export/import` 导出的 JSON 格式（只读导入，不回写 Calibre）。
 *
 * 容器文法（照 Calibre master 的 `src/calibre/db/cli/cmd_annotations.py` 核对）：
 * `{"version":1,"type":"calibre_annotation_collection","annotations":[…]}`，
 * 每条记录与书内附件同一套高亮/墓碑文法（§2.2），另带 `book_id`（正整数）与
 * `format`（非空串）——导入方按 `format` 过滤、按 `book_id` 校验单本书；
 * `removed:true` 的记录会被 Calibre 导入整份拒绝（它的导出也从不带墓碑）。
 *
 * 读入原则与书内附件同规矩——宁可不读也不错读：整份坏（版本/类型不符、不是数组、
 * 多本书）回 null；单条坏只丢那一条。`format` 不是 EPUB 的记录跳过（别的格式的定位
 * 指着别的文件，落进本书必错位）；无 `format` 的记录照收（查看器导出的集合不带它）。
 * 书签/阅读位置不属于笔记，一律跳过（P5 再议）。
 *
 * 属于数据层：只解字节，不碰排版、不碰数据库。
 */

/** 集合文件类型标识。 */
const val CALIBRE_COLLECTION_TYPE = "calibre_annotation_collection"

/** 集合解析结果：笔记 + 因格式不符跳过的记录数（日志用）。 */
data class CalibreCollectionParse(
    val bookmarks: CalibreBookmarks,
    val skippedForeignFormat: Int,
)

/**
 * 从字节解析集合文件；不是本格式（版本/类型不符、不是数组、多本书）回 null。
 * 记录级宽容与 [parseCalibreBookmarks] 同规矩：单条坏只丢自己。
 */
fun parseCalibreCollection(bytes: ByteArray): CalibreCollectionParse? = runCatching<CalibreCollectionParse?> {
    val root = Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject ?: return@runCatching null
    if (root.intOrNull("version") != 1) return@runCatching null
    if (root.strOrNull("type") != CALIBRE_COLLECTION_TYPE) return@runCatching null
    val records = (root["annotations"] as? JsonArray) ?: return@runCatching null

    // 单本书校验（照 Calibre 导入规则）：带 book_id 的记录只能指向同一本；
    // 不带 book_id（查看器导出）不参与校验。多本 → 整份拒绝。
    val bookIds = HashSet<Int>()
    for (el in records) {
        val o = el as? JsonObject ?: continue
        val id = o.intOrNull("book_id")
        if (id != null && id > 0) {
            bookIds += id
            if (bookIds.size > 1) return@runCatching null
        }
    }

    val entries = ArrayList<CalibreHighlight>()
    val tombstones = ArrayList<CalibreTombstone>()
    var skippedForeignFormat = 0
    for (el in records) {
        val o = el as? JsonObject ?: continue
        runCatching {
            // 格式过滤：别的格式的定位指着别的文件，落进本书必错位（照 Calibre 跳过语义）。
            val fmt = o.strOrNull("format")
            if (fmt != null && !fmt.equals("epub", ignoreCase = true)) {
                skippedForeignFormat++
                return@runCatching
            }
            val removed = o.boolOrNull("removed") == true
            val type = o.strOrNull("type")
            val timestampMs = parseIso8601ToEpochMs(o.strOrNull("timestamp")) ?: 0L
            when {
                removed -> parseTombstoneRecord(o, timestampMs)?.let { tombstones += it }
                type == "highlight" -> parseHighlight(o, timestampMs)?.let { entries += it }
                // bookmark / last-read：不是笔记，跳过。
                else -> {}
            }
        }
    }
    CalibreCollectionParse(CalibreBookmarks(entries, tombstones), skippedForeignFormat)
}.getOrNull()
