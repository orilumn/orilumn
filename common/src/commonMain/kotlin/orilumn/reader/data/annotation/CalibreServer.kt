package orilumn.reader.data.annotation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import orilumn.reader.data.epub.CalibreBookmarks
import orilumn.reader.data.epub.CalibreCollectionRecord
import orilumn.reader.data.epub.CalibreHighlight
import orilumn.reader.data.epub.CalibreTombstone
import orilumn.reader.data.epub.boolOrNull
import orilumn.reader.data.epub.calibreStyleFor
import orilumn.reader.data.epub.formatIso8601Utc
import orilumn.reader.data.epub.intOrNull
import orilumn.reader.data.epub.parseHighlight
import orilumn.reader.data.epub.parseIso8601ToEpochMs
import orilumn.reader.data.epub.parseTombstoneRecord
import orilumn.reader.data.epub.strOrNull

/**
 * Calibre 内容服务器批注接口（可行性分析 §2.5、§3.7、§5 P5）：拉/推的 URL 构造、
 * 响应解析与请求体组装，全部纯函数——传输走 [orilumn.reader.data.opds.OpdsHttpTransport]，
 * 合并落库走 [CalibreImport] 的对账核心，本文件只认字节与字符串。
 *
 * 接口契约（照 Calibre master 的 `src/calibre/srv/books.py` 与 `src/calibre/db` 目录核对）：
 * - 拉：`GET /book-get-annotations/{library_id}/{book_id}-{fmt}` →
 *   `{"<book_id>:<fmt>": {"last_read_positions": [...], "annotations_map": {"highlight": […], …}}}`；
 *   `annotations_map` 按类型分组，记录与书内附件同一套文法（§2.2），**含墓碑**
 *   （删除在 Calibre 库里就是一条 `removed:true` 记录，查询不过滤）；
 *   匿名（未登录）拿到空 `annotations_map`。
 * - 推：`POST /book-update-annotations/{library_id}/{book_id}/{fmt}`，请求体是按类型分组的
 *   map（值必须是数组）；服务端把各数组拍平后**按记录自身的 `type` 字段分组**、按 uuid
 *   时间新者整条胜出合并（§2.4）——所以每条记录必须自带 `type`，推送即合并、天然幂等；
 *   无 uuid 的记录服务端直接丢（`annot_db_data` 返回 null）。
 * - `fmt` 大小写在数据库层统一转大写，响应键随请求原样回显；解析两侧都宽容。
 * - 删除只靠推墓碑（没有按条删除接口）；`removed:true` 记录参与 uuid 合并，时间新者胜。
 *
 * 身份口径：接口要**库号 + 数字书号**，OPDS 条目 `<id>` 是 `urn:uuid:<书UUID>`、不含它们；
 * 绑定表补齐的 `libraryId`/`remoteBookId` 来自下载链接 `/get/{what}/{book_id}[/{library_id}]`
 * （新版库号走 `?library_id=` 查询参数，老版走路径段，两种都认，见 [parseCalibreGetHref]）。
 *
 * 属于数据层：只解/拼字节与 URL，不碰网络、不碰排版、不碰 UI。
 */

/** 下载链接里能解出的远端书身份：数字书号必填，库号可能缺（老链接或代理改写）。 */
data class CalibreBookIdentity(
    val bookId: Long,
    val libraryId: String?,
)

/**
 * 从 EPUB 下载链接解析远端书身份（绑定补齐用）。两种形状都认：
 * - 新版：`/get/{what}/{book_id}?library_id={lid}`（库号在查询参数）；
 * - 老版：`/get/{what}/{book_id}/{library_id}`（库号在路径段）。
 * 书号非正整数回 null（调用方按「解析不出」处理，只记 remoteId）；库号缺为 null。
 * `/get/` 取最后一段出现处（书库可能挂在代理路径下）；书号带 `_…` 后缀按前段取。
 */
fun parseCalibreGetHref(href: String): CalibreBookIdentity? = runCatching {
    val noFragment = href.substringBefore('#')
    val queryStart = noFragment.indexOf('?')
    val pathPart = if (queryStart >= 0) noFragment.substring(0, queryStart) else noFragment
    val queryPart = if (queryStart >= 0) noFragment.substring(queryStart + 1) else ""
    val rest = pathPart.substringAfterLast("/get/")
    if (rest == pathPart || rest.isEmpty()) return@runCatching null
    val parts = rest.split('/')
    val bookId = parts.getOrNull(1)?.substringBefore('_')?.toLongOrNull() ?: return@runCatching null
    if (bookId <= 0) return@runCatching null
    val fromQuery = queryPart.split('&')
        .firstOrNull { it.substringBefore('=', "").equals("library_id", ignoreCase = true) }
        ?.substringAfter('=', "")
        ?.trim()
        ?.ifBlank { null }
    val libraryId = fromQuery ?: parts.getOrNull(2)?.trim()?.ifBlank { null }
    CalibreBookIdentity(bookId, libraryId)
}.getOrNull()

/** 拉取 URL：`{root}/book-get-annotations/{libraryId}/{bookId}-{fmt}`。 */
fun calibreAnnotationsGetUrl(root: String, libraryId: String, bookId: Long, format: String = "EPUB"): String =
    "${root.trimEnd('/')}/book-get-annotations/$libraryId/$bookId-$format"

/** 推送 URL：`{root}/book-update-annotations/{libraryId}/{bookId}/{fmt}`。 */
fun calibreAnnotationsUpdateUrl(root: String, libraryId: String, bookId: Long, format: String = "EPUB"): String =
    "${root.trimEnd('/')}/book-update-annotations/$libraryId/$bookId/$format"

/**
 * 从书库源地址（OPDS feed URL）推导服务器根地址：批注接口注册在服务器根
 * （照 Calibre master 的 srv 路由核对），而书库源存的是 feed 地址——取 feed 路径的
 * 挂载前缀（去掉最后一段）拼到 origin 上：
 * - `http://h/opds`、`http://h/`、`http://h` → `http://h`（直连，接口在根）；
 * - `http://h/calibre/opds` → `http://h/calibre`（保留前缀的代理：代理需把前缀
 *   转给 Calibre，接口随前缀走）。
 * 查询与锚点丢弃（接口不需要）。无 scheme 的原样去尾斜杠返回（防御；库源建时已归一化）。
 */
fun calibreServerRoot(feedUrl: String): String {
    val noQuery = feedUrl.trim().substringBefore('?').substringBefore('#')
    val schemeEnd = noQuery.indexOf("://")
    if (schemeEnd < 0) return noQuery.trimEnd('/')
    val origin = noQuery.substring(0, schemeEnd + 3)
    val rest = noQuery.substring(schemeEnd + 3)
    val slash = rest.indexOf('/')
    if (slash < 0) return noQuery
    val host = rest.substring(0, slash)
    val path = rest.substring(slash).trimEnd('/')
    if (path.isEmpty()) return origin + host
    return origin + host + path.substring(0, path.lastIndexOf('/'))
}

/**
 * 解析拉取响应为笔记 + 墓碑（书内附件同一套记录文法）。整份坏（不是对象、键对不上、
 * 没有 annotations_map 之外的结构错误）回 null；单条坏只丢自己。
 *
 * 键匹配：优先 `<bookId>:<format>`（大小写不敏感比格式段）；对不上时**只有一条**就照收
 * （服务器键形微调也不中断同步），多条又对不上回 null（不知道哪条是本书的）。
 * `bookmark` / `last-read` 不是笔记，跳过（与书内附件、集合文件同口径）。
 */
fun parseCalibreServerAnnotations(bytes: ByteArray, bookId: Long, format: String = "EPUB"): CalibreBookmarks? =
    runCatching<CalibreBookmarks?> {
        val root = Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject ?: return@runCatching null
        val wanted = "$bookId:$format"
        val key = root.keys.firstOrNull { it.equals(wanted, ignoreCase = true) }
            ?: root.keys.singleOrNull()
            ?: return@runCatching null
        val entry = root[key] as? JsonObject ?: return@runCatching null
        val amap = entry["annotations_map"] as? JsonObject ?: return@runCatching CalibreBookmarks(emptyList(), emptyList())
        val entries = ArrayList<CalibreHighlight>()
        val tombstones = ArrayList<CalibreTombstone>()
        for ((type, el) in amap) {
            val arr = el as? JsonArray ?: continue
            for (item in arr) {
                val o = item as? JsonObject ?: continue
                // 每条独立兜底：单条坏只丢自己（第三方/老版本什么都可能有）。
                runCatching {
                    val timestampMs = parseIso8601ToEpochMs(o.strOrNull("timestamp")) ?: 0L
                    when {
                        o.boolOrNull("removed") == true ->
                            if (type == "highlight") parseTombstoneRecord(o, timestampMs)?.let { tombstones += it }
                        type == "highlight" -> parseHighlight(o, timestampMs)?.let { entries += it }
                        // bookmark / last-read：不是笔记，跳过。
                        else -> {}
                    }
                }
            }
        }
        CalibreBookmarks(entries, tombstones)
    }.getOrNull()

/**
 * 组装推送请求体：`{"highlight": [记录…, 墓碑…]}`。服务端拍平各数组、按记录自身 `type`
 * 分组做 uuid 合并——笔记与墓碑同放一个数组即可（墓碑自带 `type`）。
 *
 * 记录写全套字段（CFI、摘录、批注、样式）——合并是整条替换，带半条会把别的字段冲掉
 * （§2.4）。**不写** `book_id`/`format`（那是离线集合的来源标注；服务器从 URL 知道书与
 * 格式，写进去会污染库里的 annot_data）。时间戳写查看器同款 UTC 形状。
 */
fun buildCalibreServerUpdate(records: List<CalibreCollectionRecord>, tombstones: List<CalibreTombstone>): ByteArray {
    val highlight = buildJsonArray {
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
                put("style", buildJsonObject {
                    for ((k, v) in calibreStyleFor(r.kind, r.color, r.lineStyle)) put(k, v)
                })
            })
        }
        for (t in tombstones) {
            add(buildJsonObject {
                put("type", "highlight")
                put("uuid", t.uuid)
                put("timestamp", formatIso8601Utc(t.deletedAtMs))
                put("removed", true)
            })
        }
    }
    val root = buildJsonObject { put("highlight", highlight) }
    return Json.encodeToString(root).encodeToByteArray()
}