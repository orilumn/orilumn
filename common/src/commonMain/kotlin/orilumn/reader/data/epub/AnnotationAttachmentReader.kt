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
import orilumn.reader.data.settings.BookSettings

/**
 * 书内附件的读回解析（可行性分析 §3.4 读回侧）：把 `META-INF/orilumn.json`
 * （兼容旧 `META-INF/orilumn-annotations.json`）的字节解成类型化模型。
 *
 * 解析原则——宁可不读也不错读：
 * - 版本不符整体拒读；新类别缺失按空处理；
 * - 单条坏条目只丢那一条，不拖累整份附件；
 * - settings 用 [BookSettings.fromJson] 解析（缺键/坏字段回 null）。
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

/** 附件里的书签条目。 */
data class ParsedBookmarkEntry(
    val uuid: String?,
    val chapter: Int,
    val chapterHref: String,
    val charStart: Int,
    val charEnd: Int,
    val chapterFingerprint: String,
    val fileFingerprint: String,
    val quote: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

/** 附件里的正文修订条目（styles 保持原始列串，写库时按 [RevisionStyles] 同口径解码）。 */
data class ParsedRevisionEntry(
    val uuid: String?,
    val chapter: Int,
    val chapterHref: String,
    val charStart: Int,
    val charEnd: Int,
    val chapterFingerprint: String,
    val fileFingerprint: String,
    val text: String,
    val originalText: String,
    val editedText: String,
    val styles: String,
    val delta: Int,
    val groupId: Long,
    val createdAt: Long,
    val updatedAt: Long,
)

/** 附件里的一条墓碑记录（笔记 / 书签 / 修订共用）。 */
data class ParsedAnnotationTombstone(
    val uuid: String,
    val deletedAt: Long,
)

/** 整份附件的解析结果。 */
data class ParsedAnnotationAttachment(
    val version: Int,
    val bookUid: String,
    val bookTitle: String,
    val bookAuthor: String?,
    val spineCount: Int,
    val entries: List<ParsedAnnotationEntry>,
    val tombstones: List<ParsedAnnotationTombstone>,
    val bookmarks: List<ParsedBookmarkEntry> = emptyList(),
    val bookmarkTombstones: List<ParsedAnnotationTombstone> = emptyList(),
    val settings: BookSettings? = null,
    val revisions: List<ParsedRevisionEntry> = emptyList(),
    val revisionTombstones: List<ParsedAnnotationTombstone> = emptyList(),
)

/** 从字节解析附件；不是本格式（版本不符 / 结构坏）回 null。 */
fun parseAnnotationAttachment(bytes: ByteArray): ParsedAnnotationAttachment? = runCatching<ParsedAnnotationAttachment?> {
    val root = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    val version = root["version"]?.jsonPrimitive?.intOrNull ?: return@runCatching null
    if (version != ANNOTATION_ATTACHMENT_VERSION) return@runCatching null
    val book = runCatching { root["book"]?.jsonObject }.getOrNull()
    ParsedAnnotationAttachment(
        version = version,
        bookUid = book?.get("uid")?.jsonPrimitive?.contentOrNull ?: "",
        bookTitle = book?.get("title")?.jsonPrimitive?.contentOrNull ?: "",
        bookAuthor = book?.get("author")?.jsonPrimitive?.contentOrNull,
        spineCount = book?.get("spineCount")?.jsonPrimitive?.intOrNull ?: 0,
        entries = parseEntryList(root["annotations"]),
        tombstones = parseTombstoneList(root["removed"]),
        bookmarks = parseBookmarkList(root["bookmarks"]),
        bookmarkTombstones = parseTombstoneList(root["bookmarkRemoved"]),
        settings = runCatching { root["settings"]?.jsonObject?.let { BookSettings.fromJson(it.toString()) } }.getOrNull(),
        revisions = parseRevisionList(root["revisions"]),
        revisionTombstones = parseTombstoneList(root["revisionRemoved"]),
    )
}.getOrNull()

/** 读附件原始字节：优先新路径 `META-INF/orilumn.json`，找不到回退旧文件名。 */
fun readAnnotationAttachmentBytes(reader: EpubResourceReader): ByteArray? =
    reader.readBytes(ANNOTATION_ATTACHMENT_ENTRY)
        ?: reader.readBytes(LEGACY_ANNOTATION_ATTACHMENT_ENTRY)

/** 从书内读附件条目并解析；书里没有附件（或解析失败）回 null。 */
fun readAnnotationAttachment(reader: EpubResourceReader): ParsedAnnotationAttachment? {
    val bytes = readAnnotationAttachmentBytes(reader) ?: return null
    return parseAnnotationAttachment(bytes)
}

/**
 * 附件字节的身份指纹：「已导入」标记拿它判断附件变没变——同一份附件不重复比对。
 */
fun attachmentIdentity(bytes: ByteArray): String = bytesFingerprint(bytes)

private fun parseEntryList(element: JsonElement?): List<ParsedAnnotationEntry> {
    val arr = runCatching { element?.jsonArray }.getOrNull() ?: return emptyList()
    val out = ArrayList<ParsedAnnotationEntry>()
    for (el in arr) {
        runCatching { el.jsonObject }.getOrNull()?.let(::parseEntry)?.let { out += it }
    }
    return out
}

private fun parseBookmarkList(element: JsonElement?): List<ParsedBookmarkEntry> {
    val arr = runCatching { element?.jsonArray }.getOrNull() ?: return emptyList()
    val out = ArrayList<ParsedBookmarkEntry>()
    for (el in arr) {
        runCatching { el.jsonObject }.getOrNull()?.let(::parseBookmark)?.let { out += it }
    }
    return out
}

private fun parseRevisionList(element: JsonElement?): List<ParsedRevisionEntry> {
    val arr = runCatching { element?.jsonArray }.getOrNull() ?: return emptyList()
    val out = ArrayList<ParsedRevisionEntry>()
    for (el in arr) {
        runCatching { el.jsonObject }.getOrNull()?.let(::parseRevision)?.let { out += it }
    }
    return out
}

private fun parseTombstoneList(element: JsonElement?): List<ParsedAnnotationTombstone> {
    val arr = runCatching { element?.jsonArray }.getOrNull() ?: return emptyList()
    val out = ArrayList<ParsedAnnotationTombstone>()
    for (el in arr) {
        val o = runCatching { el.jsonObject }.getOrNull() ?: continue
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
    if (chapter < 0 || start < 0 || end <= start) return null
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

private fun parseBookmark(o: JsonObject): ParsedBookmarkEntry? {
    val chapter = o["chapter"]?.jsonPrimitive?.intOrNull ?: return null
    val start = o["charStart"]?.jsonPrimitive?.intOrNull ?: return null
    val end = o["charEnd"]?.jsonPrimitive?.intOrNull ?: return null
    // 书签允许空区间（页首落在图片上），但不能为负或倒置。
    if (chapter < 0 || start < 0 || end < start) return null
    return ParsedBookmarkEntry(
        uuid = o["uuid"]?.jsonPrimitive?.contentOrNull,
        chapter = chapter,
        chapterHref = o["chapterHref"]?.jsonPrimitive?.contentOrNull ?: "",
        charStart = start,
        charEnd = end,
        chapterFingerprint = o["chapterFingerprint"]?.jsonPrimitive?.contentOrNull ?: "",
        fileFingerprint = o["fileFingerprint"]?.jsonPrimitive?.contentOrNull ?: "",
        quote = o["quote"]?.jsonPrimitive?.contentOrNull,
        createdAt = o["createdAt"]?.jsonPrimitive?.longOrNull ?: 0L,
        updatedAt = o["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
    )
}

private fun parseRevision(o: JsonObject): ParsedRevisionEntry? {
    val chapter = o["chapter"]?.jsonPrimitive?.intOrNull ?: return null
    val start = o["charStart"]?.jsonPrimitive?.intOrNull ?: return null
    val end = o["charEnd"]?.jsonPrimitive?.intOrNull ?: return null
    if (chapter < 0 || start < 0 || end < start) return null
    val text = o["text"]?.jsonPrimitive?.contentOrNull ?: return null
    return ParsedRevisionEntry(
        uuid = o["uuid"]?.jsonPrimitive?.contentOrNull,
        chapter = chapter,
        chapterHref = o["chapterHref"]?.jsonPrimitive?.contentOrNull ?: "",
        charStart = start,
        charEnd = end,
        chapterFingerprint = o["chapterFingerprint"]?.jsonPrimitive?.contentOrNull ?: "",
        fileFingerprint = o["fileFingerprint"]?.jsonPrimitive?.contentOrNull ?: "",
        text = text,
        originalText = o["originalText"]?.jsonPrimitive?.contentOrNull ?: "",
        editedText = o["editedText"]?.jsonPrimitive?.contentOrNull ?: "",
        styles = o["styles"]?.jsonPrimitive?.contentOrNull ?: "",
        delta = o["delta"]?.jsonPrimitive?.intOrNull ?: 0,
        groupId = o["groupId"]?.jsonPrimitive?.longOrNull ?: 0L,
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
