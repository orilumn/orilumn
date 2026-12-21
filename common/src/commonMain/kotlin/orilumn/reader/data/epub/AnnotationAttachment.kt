package orilumn.reader.data.epub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer

/**
 * 自有正典附件 `META-INF/orilumn-annotations.json`（可行性分析 §3.4）：笔记的跨端载体。
 *
 * 导出时把全部笔记原样写进书内附件（不进 OPF manifest——`META-INF/` 不属于发布资源清单，
 * Calibre 自己也把文件放在 `META-INF/` 下）；读回是后续期（P2，合并语义），本文件只管写。
 *
 * 坐标口径（§3.3 硬约束）：`charStart / charEnd` 是**导出产物自身文本坐标**
 * （未重放修订 = 原书偏移；重放修订 = 经 `ChapterRevisionMap.toRenderedRange` 换算后的渲染空间偏移）。
 * 审阅空间绝不出现在产物里。`quote / prefix / suffix` 是原书空间的摘录与上下文，
 * 仅供产物被外部工具改过后的重定位兜底（§3.2.1），不是定位主路径。
 *
 * 属于数据层：纯序列化，不解析正文、不碰排版。
 */

/** 附件条目名（ZIP 内路径，大小写敏感）。 */
const val ANNOTATION_ATTACHMENT_ENTRY = "META-INF/orilumn-annotations.json"

/** 附件格式版本：只增不改；读回合并按它识别格式。 */
const val ANNOTATION_ATTACHMENT_VERSION = 1

/** 上下文摘录的长度（§3.2.1：摘录前后各 20～40 字，这里取上限 40）。 */
const val ANNOTATION_CONTEXT_LENGTH = 40

/** 附件里的书目信息：`uid` + `spineCount` 用于判同版本（§3.4）。 */
data class AttachmentBookInfo(
    val uid: String,
    val title: String,
    val author: String?,
    val spineCount: Int,
)

/**
 * 附件里的一条笔记。区间是产物自身文本坐标（见文件头）；两个指纹是原书空间的身份记录
 * （[contentFingerprint] / [fileFingerprint]），读回侧判「文件没变就直接按偏移命中」。
 */
data class AttachmentAnnotation(
    val uuid: String?,
    val chapter: Int,
    val chapterHref: String,
    val charStart: Int,
    val charEnd: Int,
    val chapterFingerprint: String,
    val fileFingerprint: String,
    val kind: String,
    /** ARGB 快照，`#aarrggbb` 十六进制；无颜色为 null。 */
    val color: String?,
    val lineStyle: String,
    val quote: String?,
    val prefix: String?,
    val suffix: String?,
    val note: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

/** 已删笔记的墓碑条目（§0.1 第 8 条）：读回按时间戳合并删本地记录，删除才能传播。 */
data class AttachmentTombstone(
    val uuid: String,
    val deletedAt: Long,
)

/** 把附件内容序列化成 UTF-8 JSON（紧凑格式）。 */
fun buildAnnotationAttachment(
    book: AttachmentBookInfo,
    annotations: List<AttachmentAnnotation>,
    removed: List<AttachmentTombstone>,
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
                        put("chapterFingerprint", a.chapterFingerprint)
                        put("fileFingerprint", a.fileFingerprint)
                        put("kind", a.kind)
                        put("color", a.color)
                        put("lineStyle", a.lineStyle)
                        put("quote", a.quote)
                        put("prefix", a.prefix)
                        put("suffix", a.suffix)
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
                for (r in removed) {
                    add(buildJsonObject {
                        put("uuid", r.uuid)
                        put("deletedAt", r.deletedAt)
                    })
                }
            },
        )
    }
    return Json.encodeToString(root).encodeToByteArray()
}

/**
 * 章投影文本的内容指纹：FNV-1a 64（与 [orilumn.reader.data.annotation.AnnotationUuid]、
 * `ChapterRevisionMap.contentRev` 同一族哈希）按 UTF-8 字节，16 位小写十六进制。
 *
 * 读回侧的主判据：产物没被改过时章投影与指纹一致 → 直接按附件偏移命中（§3.2.1 第 1 步）。
 */
fun contentFingerprint(text: String): String = bytesFingerprint(text.encodeToByteArray())

/** 任意字节的 FNV-1a 64 指纹（16 位小写十六进制）：附件身份等「内容变没变」判定用。 */
fun bytesFingerprint(bytes: ByteArray): String {
    var h = FNV_OFFSET
    for (b in bytes) h = (h xor (b.toInt() and 0xFF).toLong()) * FNV_PRIME
    return h.toULong().toString(16).padStart(16, '0')
}

/**
 * 源文件内容的指纹（流式读，整文件不驻留内存）：记录「这份笔记是从哪份文件导出的」。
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