package orilumn.reader.data.epub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle

/**
 * Calibre 离线交换集合文件（可行性分析 §2.5、§5 P4-5）：`calibredb annotations
 * export/import` 与书库管理器「导出批注」共用的 JSON 格式。
 *
 * 容器文法（照 Calibre master 的 `src/calibre/db/cli/cmd_annotations.py` 核对）：
 * `{"version":1,"type":"calibre_annotation_collection","annotations":[…]}`，
 * 每条记录与书内附件同一套高亮/墓碑文法（§2.2），另带 `book_id`（正整数）与
 * `format`（非空串）——导入方按 `format` 过滤、按 `book_id` 校验单本书；
 * Calibre 自己的导入只把 `book_id` 当来源校验（目标书由命令行参数给），
 * `removed:true` 的记录会被 Calibre 导入整份拒绝（它的导出也从不带墓碑）。
 *
 * 读入原则与书内附件同规矩——宁可不读也不错读：整份坏（版本/类型不符、不是数组、
 * 多本书）回 null；单条坏只丢那一条。`format` 不是 EPUB 的记录跳过（别的格式的定位
 * 指着别的文件，落进本书必错位）；无 `format` 的记录照收（查看器导出的集合不带它）。
 * 书签/阅读位置不属于笔记，一律跳过（P5 再议）。
 *
 * 写出侧（导出给 Calibre 导入）：记录必须带 `book_id`/`format` 才过 Calibre 的校验；
 * `style` 字典的值必须全是字符串；时间戳写查看器同款 `YYYY-MM-DDTHH:MM:SS.mmmZ`。
 * 墓碑不写（Calibre 导入见 `removed:true` 整份拒绝；删除传播走自有附件与 P5 服务器）。
 *
 * 属于数据层：只解/拼字节，不碰排版、不碰数据库。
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

// ------------------------------------------------------------------ 写出侧

/** 集合文件里的一条高亮记录（导出给 Calibre 导入用；坐标由排版层换算成 CFI）。 */
data class CalibreCollectionRecord(
    val uuid: String,
    /** 所属 spine 下标（= 章号）。 */
    val chapter: Int,
    /** 起点 CFI（相对本章文档）；定位不出为 null（记录照写，只是无位置）。 */
    val startCfi: String?,
    /** 终点 CFI；定位不出为 null。 */
    val endCfi: String?,
    /** `highlighted_text`：有 CFI 时为原文空间选区文本，无 CFI 时为投影摘录。 */
    val highlightedText: String,
    /** `notes`：批注文字；空/null 不写该键。 */
    val note: String?,
    val kind: AnnotationKind,
    /** ARGB 快照；无颜色为 null。 */
    val color: Int?,
    val lineStyle: AnnotationLineStyle,
    /** `timestamp` 来源（epoch 毫秒；写出时转 ISO-8601 UTC）。 */
    val updatedAt: Long,
)

/**
 * 把记录序列化成集合文件 JSON（紧凑格式）。`bookId` 写进每条记录的 `book_id`
 * （来源书号，Calibre 导入只拿它做单本书校验）；`format` 默认 `EPUB`。
 */
fun buildCalibreCollection(
    records: List<CalibreCollectionRecord>,
    bookId: Long,
    format: String = "EPUB",
): ByteArray {
    val root = buildJsonObject {
        put("version", 1)
        put("type", CALIBRE_COLLECTION_TYPE)
        put(
            "annotations",
            buildJsonArray {
                for (r in records) {
                    add(buildJsonObject {
                        put("type", "highlight")
                        put("uuid", r.uuid)
                        put("timestamp", formatIso8601Utc(r.updatedAt))
                        put("spine_index", r.chapter)
                        if (r.startCfi != null) put("start_cfi", r.startCfi)
                        if (r.endCfi != null) put("end_cfi", r.endCfi)
                        put("highlighted_text", r.highlightedText)
                        if (!r.note.isNullOrBlank()) put("notes", r.note)
                        val style = buildJsonObject {
                            for ((k, v) in calibreStyleFor(r.kind, r.color, r.lineStyle)) put(k, v)
                        }
                        put("style", style)
                        put("book_id", bookId)
                        put("format", format)
                    })
                }
            },
        )
    }
    return Json.encodeToString(root).encodeToByteArray()
}

/**
 * 笔记样式 → Calibre `style` 字典（[mapStyle] 的正向，值全为字符串——Calibre 导入校验）。
 *
 * - 高亮：颜色恰为内置五色之一 → 内置色（查看器必渲染、读回逐位同色）；
 *   有色不匹配 → 自定义 `background-color`（读回逐位同色；查看器对自定义色的渲染未实测）；
 *   无色 → 内置 yellow（查看器默认高亮色，读回落 FFEB6B）。
 * - 划线：一律自定义装饰（`text-decoration-line/style/color`）——内置装饰只有
 *   wavy/strikeout，没有「实线下划线」一档，strikeout 是删除线语义，就近不得；
 *   自定义三件套读回逐位还原（线型 + 颜色）。
 * - 颜色 hex：alpha=FF 写 `#rrggbb`，否则 `#aarrggbb`（读回逐位还原 alpha）。
 */
internal fun calibreStyleFor(kind: AnnotationKind, color: Int?, lineStyle: AnnotationLineStyle): Map<String, String> {
    if (kind == AnnotationKind.Underline) {
        val out = LinkedHashMap<String, String>(3)
        out["type"] = "custom"
        out["kind"] = "decoration"
        out["text-decoration-line"] = "underline"
        out["text-decoration-style"] = when (lineStyle) {
            AnnotationLineStyle.Wavy -> "wavy"
            AnnotationLineStyle.Dashed -> "dashed"
            AnnotationLineStyle.Straight -> "solid"
        }
        if (color != null) out["text-decoration-color"] = hexOf(color)
        return out
    }
    val builtin = when (color) {
        0xFFFFEB6B.toInt() -> "yellow"
        0xFFC0ED72.toInt() -> "green"
        0xFFADD8FF.toInt() -> "blue"
        0xFFFFB0CA.toInt() -> "red"
        0xFFD9B2FF.toInt() -> "purple"
        null -> "yellow" // 无色 = 默认高亮，写查看器默认色
        else -> null
    }
    if (builtin != null) {
        return mapOf("type" to "builtin", "kind" to "color", "which" to builtin)
    }
    return mapOf("type" to "custom", "kind" to "color", "background-color" to hexOf(color!!))
}

/** ARGB → `#rrggbb`（alpha=FF）或 `#aarrggbb`（其余），小写。 */
private fun hexOf(argb: Int): String {
    val unsigned = argb.toLong() and 0xFFFF_FFFFL
    val alpha = (unsigned shr 24).toInt()
    return if (alpha == 0xFF) {
        "#" + (unsigned and 0xFF_FFFF).toString(16).padStart(6, '0')
    } else {
        "#" + unsigned.toString(16).padStart(8, '0')
    }
}

/**
 * epoch 毫秒 → `YYYY-MM-DDTHH:MM:SS.mmmZ`（查看器同款 UTC 形状，Calibre 导入可解）。
 * 纯算术（[parseIso8601ToEpochMs] 的逆），负值按 floor 除正确回退到 1970 前。
 */
internal fun formatIso8601Utc(epochMs: Long): String {
    val totalSec = Math.floorDiv(epochMs, 1000L)
    val ms = epochMs - totalSec * 1000
    val days = Math.floorDiv(totalSec, 86400L)
    val secsOfDay = totalSec - days * 86400
    // Hinnant civil_from_days：自 1970-01-01 的天数 → 年月日。
    val z = days + 719468
    val era = (if (z >= 0) z else z - 146096) / 146097
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val year = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val day = doy - (153 * mp + 2) / 5 + 1
    val month = if (mp < 10) mp + 3 else mp - 9
    val y = if (month <= 2) year + 1 else year
    val h = secsOfDay / 3600
    val min = (secsOfDay / 60) % 60
    val s = secsOfDay % 60
    return y.toString().padStart(4, '0') + "-" +
        month.toString().padStart(2, '0') + "-" +
        day.toString().padStart(2, '0') + "T" +
        h.toString().padStart(2, '0') + ":" +
        min.toString().padStart(2, '0') + ":" +
        s.toString().padStart(2, '0') + "." +
        ms.toString().padStart(3, '0') + "Z"
}
