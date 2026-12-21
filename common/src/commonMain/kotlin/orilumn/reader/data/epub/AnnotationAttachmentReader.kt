package orilumn.reader.data.epub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle

/**
 * 书内附件的读回解析（可行性分析 §3.4 读回侧）：把 [ANNOTATION_ATTACHMENT_ENTRY] 的字节
 * 解成类型化模型，供合并逻辑（[orilumn.reader.data.annotation.mergeAnnotationAttachment]）对账。
 *
 * 解析原则——宁可不读也不错读：
 * - 版本不符（不是 [ANNOTATION_ATTACHMENT_VERSION]）整体拒读（未来格式不猜）；
 * - 单条笔记缺关键字段或区间非法（`charEnd <= charStart`）只丢那一条，不拖累整份附件；
 * - kind / lineStyle 走模型侧的宽容解析（未知值落默认，与库内老数据同规则）。
 *
 * 坐标口径：`charStart / charEnd` 是导出产物自身文本坐标。读回时对端的书就是产物本身，
 * 产物坐标即其「原书空间」（§0.1 第 6 条），直接命中，不做换算。
 *
 * 属于数据层：只解字节，不碰排版、不碰数据库。
 */

/** 附件里的一条笔记（wire 格式 → 类型化）。 */
data class ParsedAnnotationEntry(
    val uuid: String?,
    val chapter: Int,
    val chapterHref: String,
    val charStart: Int,
    val charEnd: Int,
    val chapterFingerprint: String,
    val fileFingerprint: String,
    val kind: AnnotationKind,
    val color: Int?,
    val lineStyle: AnnotationLineStyle,
    val quote: String?,
    val prefix: String?,
    val suffix: String?,
    val note: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

/** 附件里的一条已删笔记记录（墓碑）。 */
data class ParsedAnnotationTombstone(
    val uuid: String,
    val deletedAt: Long,
)

/** 整份附件的解析结果。书目信息用于判同版本（P5 同步用；本期只读回笔记）。 */
data class ParsedAnnotationAttachment(
    val version: Int,
    val bookUid: String,
    val bookTitle: String,
    val bookAuthor: String?,
    val spineCount: Int,
    val entries: List<ParsedAnnotationEntry>,
    val tombstones: List<ParsedAnnotationTombstone>,
)

/** 从字节解析附件；不是本格式（版本不符 / 结构坏）回 null。 */
fun parseAnnotationAttachment(bytes: ByteArray): ParsedAnnotationAttachment? = runCatching<ParsedAnnotationAttachment?> {
    val root = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    val version = root["version"]?.jsonPrimitive?.intOrNull ?: return@runCatching null
    if (version != ANNOTATION_ATTACHMENT_VERSION) return@runCatching null
    val book = root["book"]?.jsonObject
    val entries = parseEntryList(root["annotations"])
    val tombstones = parseTombstoneList(root["removed"])
    ParsedAnnotationAttachment(
        version = version,
        bookUid = book?.get("uid")?.jsonPrimitive?.contentOrNull ?: "",
        bookTitle = book?.get("title")?.jsonPrimitive?.contentOrNull ?: "",
        bookAuthor = book?.get("author")?.jsonPrimitive?.contentOrNull,
        spineCount = book?.get("spineCount")?.jsonPrimitive?.intOrNull ?: 0,
        entries = entries,
        tombstones = tombstones,
    )
}.getOrNull()

/** 从书内读附件条目并解析；书里没有附件（或解析失败）回 null。 */
fun readAnnotationAttachment(reader: EpubResourceReader): ParsedAnnotationAttachment? {
    val bytes = reader.readBytes(ANNOTATION_ATTACHMENT_ENTRY) ?: return null
    return parseAnnotationAttachment(bytes)
}

/**
 * 附件字节的身份指纹：「已导入」标记拿它判断附件变没变——同一份附件不重复比对
 * （§3.4：首次导入后在书里记一笔）。内容不同则指纹不同，重新比对。
 */
fun attachmentIdentity(bytes: ByteArray): String = bytesFingerprint(bytes)

/** 条目数组 → 类型化列表；字段缺失回空列表，坏条目只丢自己（[parseEntry]）。 */
private fun parseEntryList(element: JsonElement?): List<ParsedAnnotationEntry> {
    if (element == null) return emptyList()
    val out = ArrayList<ParsedAnnotationEntry>()
    for (el in element.jsonArray) {
        parseEntry(el.jsonObject)?.let { out += it }
    }
    return out
}

/** 墓碑数组 → 类型化列表；字段缺失回空列表，坏记录只丢自己。 */
private fun parseTombstoneList(element: JsonElement?): List<ParsedAnnotationTombstone> {
    if (element == null) return emptyList()
    val out = ArrayList<ParsedAnnotationTombstone>()
    for (el in element.jsonArray) {
        val o = el.jsonObject
        val uuid = o["uuid"]?.jsonPrimitive?.contentOrNull ?: continue
        val deletedAt = o["deletedAt"]?.jsonPrimitive?.longOrNull ?: continue
        out += ParsedAnnotationTombstone(uuid = uuid, deletedAt = deletedAt)
    }
    return out
}

private fun parseEntry(o: JsonObject): ParsedAnnotationEntry? {
    val chapter = o["chapter"]?.jsonPrimitive?.intOrNull ?: return null
    val start = o["charStart"]?.jsonPrimitive?.intOrNull ?: return null
    val end = o["charEnd"]?.jsonPrimitive?.intOrNull ?: return null
    // 区间非法的条目丢弃：库里 Annotation 要求 charEnd > charStart，写进去会直接抛。
    if (start < 0 || end <= start) return null
    return ParsedAnnotationEntry(
        uuid = o["uuid"]?.jsonPrimitive?.contentOrNull,
        chapter = chapter,
        chapterHref = o["chapterHref"]?.jsonPrimitive?.contentOrNull ?: "",
        charStart = start,
        charEnd = end,
        chapterFingerprint = o["chapterFingerprint"]?.jsonPrimitive?.contentOrNull ?: "",
        fileFingerprint = o["fileFingerprint"]?.jsonPrimitive?.contentOrNull ?: "",
        kind = AnnotationKind.fromWire(o["kind"]?.jsonPrimitive?.contentOrNull ?: ""),
        color = parseArgb(o["color"]?.jsonPrimitive?.contentOrNull),
        lineStyle = AnnotationLineStyle.fromWire(o["lineStyle"]?.jsonPrimitive?.contentOrNull),
        quote = o["quote"]?.jsonPrimitive?.contentOrNull,
        prefix = o["prefix"]?.jsonPrimitive?.contentOrNull,
        suffix = o["suffix"]?.jsonPrimitive?.contentOrNull,
        note = o["note"]?.jsonPrimitive?.contentOrNull,
        createdAt = o["createdAt"]?.jsonPrimitive?.longOrNull ?: 0L,
        updatedAt = o["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
    )
}

/** `#aarrggbb` → ARGB Int；形状不对（缺 `#`、长度不是 8）回 null（当无颜色处理）。 */
private fun parseArgb(text: String?): Int? {
    if (text == null || !text.startsWith("#") || text.length != 9) return null
    val value = text.substring(1).toLongOrNull(16) ?: return null
    return value.toInt()
}