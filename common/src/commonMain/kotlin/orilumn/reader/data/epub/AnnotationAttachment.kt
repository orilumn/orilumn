package orilumn.reader.data.epub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import orilumn.reader.data.settings.BookSettings

/**
 * 自有正典附件 `META-INF/orilumn.json`（可行性分析 §3.4）：笔记、书签、本书私有设置、
 * 正文修订的统一跨端载体。同时兼容读取旧文件名 `META-INF/orilumn-annotations.json`。
 *
 * 导出时把各选定类别写进书内附件（不进 OPF manifest）；章节正文与包内其余资源一个字节不动。
 * 坐标口径：所有区间都是原书（导出产物正文）文本坐标；修订只外挂，不写进产物正文。
 * `chapterFingerprint` 与 `prefix` / `suffix` 是可选旧字段：新导出不再写入，解析器仍兼容读取。
 *
 * 属于数据层：纯序列化，不解析正文、不碰排版。
 */

/** 附件条目名（ZIP 内路径，大小写敏感）。 */
const val ANNOTATION_ATTACHMENT_ENTRY = "META-INF/orilumn.json"

/** 旧版只含笔记的附件条目名：读回时找不到新文件就回退到这里。 */
const val LEGACY_ANNOTATION_ATTACHMENT_ENTRY = "META-INF/orilumn-annotations.json"

/** 附件格式版本：只增不改；读回合并按它识别格式。 */
const val ANNOTATION_ATTACHMENT_VERSION = 1

/** 旧附件里上下文摘录的长度（§3.2.1：摘录前后各 20～40 字，这里取上限 40）；新导出不再写上下文。 */
const val ANNOTATION_CONTEXT_LENGTH = 40

/** 附件里的书目信息：`uid` + `spineCount` 用于判同版本（§3.4）。 */
data class AttachmentBookInfo(
    val uid: String,
    val title: String,
    val author: String?,
    val spineCount: Int,
)

/** 附件里的一条笔记。区间是原书文本坐标（见文件头）。 */
data class AttachmentAnnotation(
    val uuid: String?,
    val chapter: Int,
    val chapterHref: String,
    val charStart: Int,
    val charEnd: Int,
    /** 可选旧字段：新导出不写（空串 = 未提供）。 */
    val chapterFingerprint: String = "",
    val fileFingerprint: String,
    val kind: String,
    /** ARGB 快照，`#aarrggbb` 十六进制；无颜色为 null。 */
    val color: String?,
    val lineStyle: String,
    val quote: String?,
    /** 可选旧字段：新导出不写（null = 未提供）。 */
    val prefix: String? = null,
    /** 可选旧字段：新导出不写（null = 未提供）。 */
    val suffix: String? = null,
    val note: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

/** 附件里的一条书签（锚点 = 章 + 原书字符区间）。 */
data class AttachmentBookmark(
    val uuid: String?,
    val chapter: Int,
    val chapterHref: String,
    val charStart: Int,
    val charEnd: Int,
    /** 可选旧字段：新导出不写（空串 = 未提供）。 */
    val chapterFingerprint: String = "",
    val fileFingerprint: String,
    val quote: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

/** 附件里的一条正文修订（原书空间区间 + 完整重放信息）。 */
data class AttachmentRevision(
    val uuid: String?,
    val chapter: Int,
    val chapterHref: String,
    val charStart: Int,
    val charEnd: Int,
    /** 可选旧字段：新导出不写（空串 = 未提供）。 */
    val chapterFingerprint: String = "",
    val fileFingerprint: String,
    val text: String,
    val originalText: String,
    val editedText: String,
    /** [RevisionStyles.encode] 产出的原始列串（空串 = 老修订无样式信息）。 */
    val styles: String,
    val delta: Int,
    val groupId: Long,
    val createdAt: Long,
    val updatedAt: Long,
)

/** 已删条目墓碑（笔记 / 书签 / 修订共用形状）：读回按时间戳合并删除。 */
data class AttachmentTombstone(
    val uuid: String,
    val deletedAt: Long,
)

/** 把附件内容序列化成 UTF-8 JSON（紧凑格式）。新类别仅在非空时输出，保持旧附件兼容。 */
fun buildAnnotationAttachment(
    book: AttachmentBookInfo,
    annotations: List<AttachmentAnnotation>,
    removed: List<AttachmentTombstone>,
    bookmarks: List<AttachmentBookmark> = emptyList(),
    bookmarkRemoved: List<AttachmentTombstone> = emptyList(),
    settings: BookSettings? = null,
    revisions: List<AttachmentRevision> = emptyList(),
    revisionRemoved: List<AttachmentTombstone> = emptyList(),
): ByteArray {
    val root = buildJsonObject {
        put("version", ANNOTATION_ATTACHMENT_VERSION)
        put(
            "book",
            buildJsonObject {
                put("uid", book.uid)
                put("title", book.title)
                put("author", book.author)
                put("spineCount", book.spineCount)
            },
        )
        put(
            "annotations",
            buildJsonArray {
                for (a in annotations) {
                    add(buildJsonObject {
                        put("uuid", a.uuid)
                        put("chapter", a.chapter)
                        put("chapterHref", a.chapterHref)
                        put("charStart", a.charStart)
                        put("charEnd", a.charEnd)
                        if (a.chapterFingerprint.isNotEmpty()) put("chapterFingerprint", a.chapterFingerprint)
                        put("fileFingerprint", a.fileFingerprint)
                        put("kind", a.kind)
                        put("color", a.color)
                        put("lineStyle", a.lineStyle)
                        put("quote", a.quote)
                        if (a.prefix != null) put("prefix", a.prefix)
                        if (a.suffix != null) put("suffix", a.suffix)
                        put("note", a.note)
                        put("createdAt", a.createdAt)
                        put("updatedAt", a.updatedAt)
                    })
                }
            },
        )
        put(
            "removed",
            buildJsonArray {
                for (r in removed) add(tombstoneJson(r))
            },
        )
        if (bookmarks.isNotEmpty()) {
            put("bookmarks", buildJsonArray {
                for (b in bookmarks) {
                    add(buildJsonObject {
                        put("uuid", b.uuid)
                        put("chapter", b.chapter)
                        put("chapterHref", b.chapterHref)
                        put("charStart", b.charStart)
                        put("charEnd", b.charEnd)
                        if (b.chapterFingerprint.isNotEmpty()) put("chapterFingerprint", b.chapterFingerprint)
                        put("fileFingerprint", b.fileFingerprint)
                        put("quote", b.quote)
                        put("createdAt", b.createdAt)
                        put("updatedAt", b.updatedAt)
                    })
                }
            })
        }
        if (bookmarkRemoved.isNotEmpty()) {
            put("bookmarkRemoved", buildJsonArray { for (r in bookmarkRemoved) add(tombstoneJson(r)) })
        }
        if (settings != null && !settings.isEmpty) {
            put("settings", settings.toJsonObject())
        }
        if (revisions.isNotEmpty()) {
            put("revisions", buildJsonArray {
                for (r in revisions) {
                    add(buildJsonObject {
                        put("uuid", r.uuid)
                        put("chapter", r.chapter)
                        put("chapterHref", r.chapterHref)
                        put("charStart", r.charStart)
                        put("charEnd", r.charEnd)
                        if (r.chapterFingerprint.isNotEmpty()) put("chapterFingerprint", r.chapterFingerprint)
                        put("fileFingerprint", r.fileFingerprint)
                        put("text", r.text)
                        put("originalText", r.originalText)
                        put("editedText", r.editedText)
                        put("styles", r.styles)
                        put("delta", r.delta)
                        put("groupId", r.groupId)
                        put("createdAt", r.createdAt)
                        put("updatedAt", r.updatedAt)
                    })
                }
            })
        }
        if (revisionRemoved.isNotEmpty()) {
            put("revisionRemoved", buildJsonArray { for (r in revisionRemoved) add(tombstoneJson(r)) })
        }
    }
    return Json.encodeToString(root).encodeToByteArray()
}

private fun tombstoneJson(r: AttachmentTombstone) = buildJsonObject {
    put("uuid", r.uuid)
    put("deletedAt", r.deletedAt)
}

/**
 * 章文本的内容指纹：FNV-1a 64（与 [orilumn.reader.data.annotation.AnnotationUuid]、
 * `ChapterRevisionMap.contentRev` 同一族哈希）按 UTF-8 字节，16 位小写十六进制。
 *
 * 新附件不再写入章指纹；旧附件自带章指纹时仍用它判断产物是否被改过（一致即直接命中）。
 */
fun contentFingerprint(text: String): String = bytesFingerprint(text.encodeToByteArray())

/** 任意字节的 FNV-1a 64 指纹（16 位小写十六进制）：附件身份等「内容变没变」判定用。 */
fun bytesFingerprint(bytes: ByteArray): String {
    var h = FNV_OFFSET
    for (b in bytes) h = (h xor (b.toInt() and 0xFF).toLong()) * FNV_PRIME
    return h.toULong().toString(16).padStart(16, '0')
}

/**
 * 源文件内容的指纹（流式读，整文件不驻留内存）：记录「这份书签/笔记是从哪份文件导出的」。
 * 粗粒度同源判定用；偏移命中与否由章指纹决定。
 */
fun fileFingerprint(path: String): String {
    var h = FNV_OFFSET
    val chunk = Buffer()
    FileSystem.SYSTEM.source(path.toPath()).buffer().use { source ->
        while (true) {
            // 有界读：最多 CHUNK 字节，EOF 返回 0（定长 readByteArray 不足会抛 EOF）。
            val read = source.read(chunk, CHUNK)
            if (read <= 0L) break
            while (!chunk.exhausted()) {
                h = (h xor (chunk.readByte().toInt() and 0xFF).toLong()) * FNV_PRIME
            }
        }
    }
    return h.toULong().toString(16).padStart(16, '0')
}

private const val CHUNK = 65536L
private const val FNV_OFFSET = -3750763034362895579L // 14695981039346656037
private const val FNV_PRIME = 1099511628211L
