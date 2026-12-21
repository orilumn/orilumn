package orilumn.reader.data.epub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle

/**
 * Calibre 书内附件的读入解析（可行性分析 §2.1–§2.3、§5 P4）：把
 * `META-INF/calibre_bookmarks.txt` 的字节解成类型化记录，供 CFI→偏移换算与合并落库。
 *
 * 容器文法（照 Calibre v9.21.0 核对，`save_annots_to_epub` / `get_stored_annotations`）：
 * `encoding=json+base64:\n` 前缀 + base64(UTF-8 JSON 数组)，base64 每 80 字符插一个换行
 * （读侧先去全部换行再解）。**旧格式（无前缀）只有书签与阅读位置、没有高亮**
 * （`parse_bookmarks` 只产 bookmark/last-read），本应用不读旧格式——回 null。
 *
 * 解析原则与自有附件同规矩——宁可不读也不错读：整份坏（前缀不符 / base64 坏 / 不是数组）
 * 回 null；单条坏（缺关键字段、字段是 null、解出异常）只丢那一条，不拖垮整份
 * ——第三方写出的文件什么都可能有（显式 null 也见过）。书签（bookmark）与阅读位置
 * （last-read）不属于笔记，一律跳过（P5 再议）。
 *
 * 坐标口径：记录里的 `start_cfi` / `end_cfi` 是相对本章文档的 EPUB CFI（查看器口径，
 * 从文档节点起算、含 html 步；`spine_index` 单独给章号）。CFI→偏移的换算是排版层的事
 * （引擎），本层只解字节。
 *
 * 属于数据层：只解字节，不碰排版、不碰数据库。
 */

/** 书内附件条目名。 */
const val CALIBRE_BOOKMARKS_ENTRY = "META-INF/calibre_bookmarks.txt"

/** 容器前缀（照 Calibre `EPUB_FILE_TYPE_MAGIC`）。 */
private const val CALIBRE_BOOKMARKS_MAGIC = "encoding=json+base64:\n"

/** Calibre 附件里的一条高亮/划线（已映射成本应用的标注类型与颜色）。 */
data class CalibreHighlight(
    /** Calibre 记录身份；缺失为 null（合并侧按无身份条目照插、写库赋新 uuid）。 */
    val uuid: String?,
    /** 所属 spine 下标（= 本应用的章号；同一文件内有效）。 */
    val spineIndex: Int,
    /** 起点 CFI（相对本章文档）；缺失为 null（只能走摘录兜底定位）。 */
    val startCfi: String?,
    /** 终点 CFI；缺失为 null。 */
    val endCfi: String?,
    /** `highlighted_text`：摘录原文（兜底定位与清单显示用）。 */
    val text: String?,
    /** `notes`：批注文字（原样）。 */
    val note: String?,
    val kind: AnnotationKind,
    val color: Int?,
    val lineStyle: AnnotationLineStyle,
    /** `timestamp`（ISO-8601）→ epoch 毫秒；缺失/解不出为 0（最旧，合并时让位本地）。 */
    val timestampMs: Long,
)

/** Calibre 附件里的一条删除墓碑（`removed:true`，只带 uuid 与时间）。 */
data class CalibreTombstone(val uuid: String, val deletedAtMs: Long)

/** 整份附件的解析结果（只含笔记；书签/阅读位置不进）。 */
data class CalibreBookmarks(
    val entries: List<CalibreHighlight>,
    val tombstones: List<CalibreTombstone>,
)

/** 从书内读 Calibre 附件并解析；书里没有（或旧格式/解析失败）回 null。 */
fun readCalibreBookmarks(reader: EpubResourceReader): CalibreBookmarks? {
    val bytes = reader.readBytes(CALIBRE_BOOKMARKS_ENTRY) ?: return null
    return parseCalibreBookmarks(bytes)
}

/** 从字节解析；不是本格式（旧格式 / base64 坏 / 不是数组）回 null。 */
fun parseCalibreBookmarks(bytes: ByteArray): CalibreBookmarks? = runCatching<CalibreBookmarks?> {
    val magic = CALIBRE_BOOKMARKS_MAGIC.encodeToByteArray()
    if (bytes.size < magic.size || !bytes.copyOfRange(0, magic.size).contentEquals(magic)) return@runCatching null
    val payload = bytes.copyOfRange(magic.size, bytes.size)
        .decodeToString()
        .filterNot { it == '\n' || it == '\r' }
    val decoded = base64Decode(payload) ?: return@runCatching null
    val root = Json.parseToJsonElement(decoded.decodeToString())
    val entries = ArrayList<CalibreHighlight>()
    val tombstones = ArrayList<CalibreTombstone>()
    for (el in root.jsonArray) {
        val o = el as? JsonObject ?: continue
        // 每条独立兜底：单条解出异常只丢自己，不拖垮整份。
        runCatching {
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
    CalibreBookmarks(entries, tombstones)
}.getOrNull()

/** 一条删除墓碑记录（`removed:true`）；缺 uuid 或不是笔记墓碑（书签墓碑用 title）回 null。 */
internal fun parseTombstoneRecord(o: JsonObject, timestampMs: Long): CalibreTombstone? {
    val uuid = o.strOrNull("uuid") ?: return null
    val type = o.strOrNull("type")
    if (type != null && type != "highlight") return null
    return CalibreTombstone(uuid, timestampMs)
}

/** 一条高亮记录；缺关键字段（spine_index）回 null，只丢自己。 */
internal fun parseHighlight(o: JsonObject, timestampMs: Long): CalibreHighlight? {
    val spineIndex = o.intOrNull("spine_index") ?: return null
    val style = o["style"] as? JsonObject
    val (kind, color, lineStyle) = mapStyle(style)
    return CalibreHighlight(
        uuid = o.strOrNull("uuid"),
        spineIndex = spineIndex,
        startCfi = o.strOrNull("start_cfi"),
        endCfi = o.strOrNull("end_cfi"),
        text = o.strOrNull("highlighted_text"),
        note = o.strOrNull("notes"),
        kind = kind,
        color = color,
        lineStyle = lineStyle,
        timestampMs = timestampMs,
    )
}

/**
 * 样式字典 → （类型，颜色，线型）。文法照 Calibre v9.21.0（`builtin_colors_light` /
 * `builtin_decorations` / 自定义样式键，§2.2）：
 * - 内置色 yellow/green/blue/red/purple → 高亮 + 对应色（亮色主题值，色是创建时快照）；
 * - 内置装饰 wavy → 划线波浪；strikeout → 划线实线（本应用没有删除线一档，就近实线）；
 * - 自定义 color 型 → 高亮 + `background-color`（#rrggbb → ARGB，alpha=FF）；
 * - 自定义装饰型 → 划线，线型看 `text-decoration-style`（wavy/dashed，其余实线；
 *   line-through 就近实线），颜色看 `text-decoration-color`；
 * - 样式缺失或未知 → 高亮、无色、实线（宽容落默认，与库内老数据同规则）。
 */
private fun mapStyle(style: JsonObject?): Triple<AnnotationKind, Int?, AnnotationLineStyle> {
    if (style == null) return Triple(AnnotationKind.Highlight, null, AnnotationLineStyle.Straight)
    return when (val type = style.strOrNull("type")) {
        "builtin" -> when (style.strOrNull("kind")) {
            "color" -> when (val which = style.strOrNull("which")) {
                "yellow" -> Triple(AnnotationKind.Highlight, 0xFFFFEB6B.toInt(), AnnotationLineStyle.Straight)
                "green" -> Triple(AnnotationKind.Highlight, 0xFFC0ED72.toInt(), AnnotationLineStyle.Straight)
                "blue" -> Triple(AnnotationKind.Highlight, 0xFFADD8FF.toInt(), AnnotationLineStyle.Straight)
                "red" -> Triple(AnnotationKind.Highlight, 0xFFFFB0CA.toInt(), AnnotationLineStyle.Straight)
                "purple" -> Triple(AnnotationKind.Highlight, 0xFFD9B2FF.toInt(), AnnotationLineStyle.Straight)
                else -> Triple(AnnotationKind.Highlight, null, AnnotationLineStyle.Straight)
            }
            "decoration" -> when (val which = style.strOrNull("which")) {
                // 内置装饰线色：查看器用 red（builtin_decorations 核对）。
                "wavy" -> Triple(AnnotationKind.Underline, 0xFFFF0000.toInt(), AnnotationLineStyle.Wavy)
                "strikeout" -> Triple(AnnotationKind.Underline, 0xFFFF0000.toInt(), AnnotationLineStyle.Straight)
                else -> Triple(AnnotationKind.Underline, null, AnnotationLineStyle.Straight)
            }
            else -> Triple(AnnotationKind.Highlight, null, AnnotationLineStyle.Straight)
        }
        "custom" -> {
            val line = style.strOrNull("text-decoration-line")
            val isDecoration = style.strOrNull("kind") == "decoration" || line != null
            if (isDecoration) {
                val styleName = style.strOrNull("text-decoration-style")
                val lineStyle = when (styleName) {
                    "wavy" -> AnnotationLineStyle.Wavy
                    "dashed" -> AnnotationLineStyle.Dashed
                    else -> AnnotationLineStyle.Straight
                }
                val color = parseRgbHex(style.strOrNull("text-decoration-color"))
                Triple(AnnotationKind.Underline, color, lineStyle)
            } else {
                val color = parseRgbHex(style.strOrNull("background-color"))
                Triple(AnnotationKind.Highlight, color, AnnotationLineStyle.Straight)
            }
        }
        else -> Triple(AnnotationKind.Highlight, null, AnnotationLineStyle.Straight)
    }
}

/** 取字符串字段：缺失、为 null 或不是字符串原语都回 null（第三方文件什么都可能有）。 */
internal fun JsonObject.strOrNull(key: String): String? {
    val el = this[key] as? JsonPrimitive ?: return null
    return if (el.isString) el.content else null
}

/** 取布尔字段：缺失、为 null 或不是布尔都回 null。 */
internal fun JsonObject.boolOrNull(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

/** 取整数字段：缺失、为 null 或不是整数都回 null。 */
internal fun JsonObject.intOrNull(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

/** `#rrggbb` / `#aarrggbb` → ARGB Int；形状不对回 null（当无颜色处理）。 */
private fun parseRgbHex(text: String?): Int? {
    if (text == null) return null
    val hex = text.removePrefix("#")
    return when (hex.length) {
        6 -> hex.toLongOrNull(16)?.toInt()?.let { 0xFF000000.toInt() or it }
        8 -> hex.toLongOrNull(16)?.toInt()
        else -> null
    }
}

/**
 * ISO-8601 → epoch 毫秒（只支持 Calibre 会写出的形状：`YYYY-MM-DDTHH:MM:SS[.frac][Z|±HH:MM]`，
 * 无时区后缀按 UTC）。解不出回 null（调用方按 0 处理）。纯算术，不依赖平台日期库。
 */
internal fun parseIso8601ToEpochMs(text: String?): Long? {
    if (text == null) return null
    // 日期部分
    val dateMatch = Regex("^(\\d{4})-(\\d{2})-(\\d{2})[Tt ]").find(text) ?: return null
    val y = dateMatch.groupValues[1].toInt()
    val m = dateMatch.groupValues[2].toInt()
    val d = dateMatch.groupValues[3].toInt()
    // 时间部分
    val rest = text.substring(dateMatch.value.length)
    val timeMatch = Regex("^(\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{1,9}))?").find(rest) ?: return null
    val h = timeMatch.groupValues[1].toInt()
    val min = timeMatch.groupValues[2].toInt()
    val s = timeMatch.groupValues[3].toInt()
    val frac = timeMatch.groupValues[4]
    val fracMs = if (frac.isEmpty()) 0 else frac.padEnd(3, '0').substring(0, 3).toInt()
    // 时区后缀
    var offsetMs = 0L
    val tail = rest.substring(timeMatch.value.length)
    when {
        tail.isEmpty() || tail == "Z" || tail == "z" -> {} // UTC
        else -> {
            val offMatch = Regex("^([+-])(\\d{2}):?(\\d{2})$").find(tail) ?: return null
            val sign = if (offMatch.groupValues[1] == "-") -1 else 1
            offsetMs = sign * (offMatch.groupValues[2].toInt() * 3600L + offMatch.groupValues[3].toInt() * 60L) * 1000L
        }
    }
    val days = daysFromCivil(y.toLong(), m.toLong(), d.toLong())
    return ((days * 24 + h) * 60 + min) * 60 * 1000 + s * 1000 + fracMs - offsetMs
}

/**  civil 日期 → 自 1970-01-01 的天数（Hinnant 算法，纯整数）。 */
private fun daysFromCivil(y: Long, m: Long, d: Long): Long {
    val yy = y - if (m <= 2) 1 else 0
    val era = (if (yy >= 0) yy else yy - 399) / 400
    val yoe = yy - era * 400
    val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146097 + doe - 719468
}

/**
 * 严格 base64 解码（标准 alphabet，padding 可有可无但长度必须合规）；坏输入回 null。
 * 自己写而不用平台库：语义确定、各端一致、可单测（约 30 行，零依赖风险）。
 */
internal fun base64Decode(text: String): ByteArray? {
    if (text.isEmpty()) return ByteArray(0)
    val clean = text.removeSuffix("=").removeSuffix("=")
    // 去掉 padding 后长度 % 4 不能为 1（那是坏 padding 的形状）；其余情况按余数补理解。
    val bits = ArrayList<Int>(clean.length)
    for (c in clean) {
        val v = when (c) {
            in 'A'..'Z' -> c.code - 'A'.code
            in 'a'..'z' -> c.code - 'a'.code + 26
            in '0'..'9' -> c.code - '0'.code + 52
            '+' -> 62
            '/' -> 63
            else -> return null
        }
        bits += v
    }
    if (bits.size % 4 == 1) return null
    val out = ArrayList<Byte>((bits.size / 4) * 3 + 2)
    var acc = 0
    var nBits = 0
    for (v in bits) {
        acc = (acc shl 6) or v
        nBits += 6
        if (nBits >= 8) {
            nBits -= 8
            out.add(((acc shr nBits) and 0xFF).toByte())
        }
    }
    return out.toByteArray()
}