package orilumn.reader.data.annotation

import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.epub.CalibreCollectionRecord
import orilumn.reader.data.epub.CalibreTombstone
import orilumn.reader.data.opds.OpdsHttpResult
import orilumn.reader.data.opds.OpdsHttpTransport
import orilumn.reader.data.opds.createOpdsHttpTransport

/**
 * Calibre 内容服务器批注同步编排（可行性分析 §2.5、§3.7、§5 P5-2）：
 * 拉 = 服务器响应 → [parseCalibreServerAnnotations] → [importCalibreBookmarks]
 * 对账核心（与书内附件、离线集合同一套合并规则：uuid 对账、时间新者整条胜出、
 * 墓碑删本地、防复活）；推 = 引擎侧产出的全量记录 + 本地墓碑 →
 * [buildCalibreServerUpdate] → POST（服务端按 uuid 合并，推送即合并、天然幂等）。
 *
 * 触发形态（§3.7）：手动或开/关书触发，不做后台轮询；本文件只认接口与库，
 * 不碰 UI、不碰排版——章定位经 [CalibreChapterSource]（引擎侧提供），
 * 记录生成由调用方（引擎侧导出器）产出后传入。
 *
 * 身份口径：接口要库号 + 数字书号（绑定表 v26 起才有）；缺身份的书在入口直接
 * 拒绝（提示重新下载），不做在线反查。URL 从书库源地址（feed URL）推导服务器根，
 * 见 [calibreServerRoot]。
 *
 * 失败策略：传输失败/响应解析失败回 [CalibreSyncOutcome.Failure]（带文案，UI 直接展示）；
 * 无变化回 Success(0)（拉：对完账没东西可写；推：没笔记没墓碑）。不抛异常。
 *
 * 属于数据层：只碰库与字节，不碰排版、不碰 UI。
 */

/** 一次同步的结果：applied = 拉取落库条数 / 推送记录条数（笔记 + 墓碑）。 */
sealed interface CalibreSyncOutcome {
    data class Success(val applied: Int) : CalibreSyncOutcome
    data class Failure(val message: String) : CalibreSyncOutcome
}

/**
 * 拉取：服务器上的批注 → 本地库。[feedUrl] 是该书所属书库源的地址（OPDS feed URL）；
 * [libraryId]/[remoteBookId] 来自绑定表（缺任一即拒绝）。返回落库条数（插入 + 更新 + 删除）；
 * 匿名/无批注/全部已落过账都是 Success(0)。
 */
suspend fun pullCalibreAnnotations(
    db: LibraryDb,
    bookId: Long,
    libraryId: String?,
    remoteBookId: Long?,
    feedUrl: String,
    username: String?,
    password: String?,
    source: CalibreChapterSource,
    transport: OpdsHttpTransport = createOpdsHttpTransport(),
): CalibreSyncOutcome {
    val identity = requireSyncIdentity(libraryId, remoteBookId) ?: return CalibreSyncOutcome.Failure(MISSING_IDENTITY)
    val url = calibreAnnotationsGetUrl(calibreServerRoot(feedUrl), identity.first, identity.second)
    return when (val result = transport.get(url, username, password)) {
        is OpdsHttpResult.Failure -> CalibreSyncOutcome.Failure(result.message)
        is OpdsHttpResult.Success -> {
            val bookmarks = parseCalibreServerAnnotations(result.response.body.encodeToByteArray(), identity.second)
                ?: return CalibreSyncOutcome.Failure("无法解析服务器的批注响应")
            CalibreSyncOutcome.Success(importCalibreBookmarks(db, bookId, bookmarks, source))
        }
    }
}

/**
 * 推送：本地笔记全量 + 本地墓碑 → 服务器。[records] 由调用方用引擎侧导出器生成
 * （与离线集合导出同一把尺：CFI 生成、摘录兜底、跳过规则全同）；墓碑从本地库取
 * （该书全部删除记录——服务器按 uuid 时间合并，多推无害、幂等自愈）。
 * 没笔记没墓碑回 Success(0) 且不发起请求。无 uuid 的笔记在记录生成侧已被弃
 * （对不了账，推了服务端也丢）。
 */
suspend fun pushCalibreAnnotations(
    db: LibraryDb,
    bookId: Long,
    libraryId: String?,
    remoteBookId: Long?,
    feedUrl: String,
    username: String?,
    password: String?,
    records: List<CalibreCollectionRecord>,
    transport: OpdsHttpTransport = createOpdsHttpTransport(),
): CalibreSyncOutcome {
    val identity = requireSyncIdentity(libraryId, remoteBookId) ?: return CalibreSyncOutcome.Failure(MISSING_IDENTITY)
    val tombstones = db.deletedAnnotationsForBook(bookId).map { CalibreTombstone(uuid = it.uuid, deletedAtMs = it.deletedAt) }
    if (records.isEmpty() && tombstones.isEmpty()) return CalibreSyncOutcome.Success(0)
    val body = buildCalibreServerUpdate(records, tombstones).decodeToString()
    val url = calibreAnnotationsUpdateUrl(calibreServerRoot(feedUrl), identity.first, identity.second)
    return when (val result = transport.post(url, username, password, body, "application/json")) {
        is OpdsHttpResult.Failure -> CalibreSyncOutcome.Failure(result.message)
        is OpdsHttpResult.Success -> CalibreSyncOutcome.Success(records.size + tombstones.size)
    }
}

private const val MISSING_IDENTITY = "这本书缺少服务器身份信息，请从远程书库重新下载后再同步"

/** 身份齐备才同步：库号非空、书号为正；缺任一回 null（调用方回拒绝文案）。 */
private fun requireSyncIdentity(libraryId: String?, remoteBookId: Long?): Pair<String, Long>? {
    if (libraryId.isNullOrBlank() || remoteBookId == null || remoteBookId <= 0) return null
    return libraryId to remoteBookId
}

/**
 * 双向同步（P5-3 UI 的单一入口）：**先拉后推**——拉把服务器上的新变化并进本地库，
 * 推把本地现状（含刚并进来的记录与本地墓碑）发回服务器。合并按 uuid 时间仲裁、幂等，
 * 先拉后推不会冲掉任何一端的新变化（拉进来的记录时间就是服务器时间，推回去是无操作合并）。
 *
 * 身份从绑定表解析（[LibraryDb.annotationSyncTarget]）：不齐备直接拒绝、零请求。
 * 书文件路径从库取（推的记录生成要读原书）；记录生成委托调用方（引擎侧导出器，
 * 与离线集合导出同一把尺）——本层不碰排版。
 *
 * 失败即止：拉失败不推（网络/认证问题大概率同样挡住推）；返回的 Success 条数 =
 * 拉落库 + 推发出（推是全量，条数是「发出」不是「有变」）。
 */
suspend fun syncCalibreAnnotations(
    db: LibraryDb,
    bookId: Long,
    chapterSource: CalibreChapterSource,
    buildRecords: suspend (sourcePath: String, annotations: List<Annotation>) -> List<CalibreCollectionRecord>?,
    transport: OpdsHttpTransport = createOpdsHttpTransport(),
): CalibreSyncOutcome {
    val target = db.annotationSyncTarget(bookId) ?: return CalibreSyncOutcome.Failure(MISSING_IDENTITY)
    val pulled = pullCalibreAnnotations(
        db, bookId, target.libraryId, target.remoteBookId, target.feedUrl, target.username, target.password,
        chapterSource, transport,
    )
    if (pulled is CalibreSyncOutcome.Failure) return pulled
    val sourcePath = db.getBook(bookId)?.filePath ?: return CalibreSyncOutcome.Failure("读不到书文件，无法推送")
    val records = buildRecords(sourcePath, db.annotationsForBook(bookId))
        ?: return CalibreSyncOutcome.Failure("读不到书文件，无法推送")
    val pushed = pushCalibreAnnotations(
        db, bookId, target.libraryId, target.remoteBookId, target.feedUrl, target.username, target.password,
        records, transport,
    )
    return when {
        pushed is CalibreSyncOutcome.Failure -> pushed
        else -> CalibreSyncOutcome.Success((pulled as CalibreSyncOutcome.Success).applied + (pushed as CalibreSyncOutcome.Success).applied)
    }
}