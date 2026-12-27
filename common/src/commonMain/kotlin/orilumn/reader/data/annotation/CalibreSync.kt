package orilumn.reader.data.annotation

import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.opds.OpdsHttpResult
import orilumn.reader.data.opds.OpdsHttpTransport
import orilumn.reader.data.opds.createOpdsHttpTransport

/**
 * Calibre 内容服务器批注同步编排（可行性分析 §2.5、§3.7、§5 P5-2）：
 * 拉 = 服务器响应 → [parseCalibreServerAnnotations] → [importCalibreBookmarks]
 * 对账核心（与书内附件、离线集合同一套合并规则：uuid 对账、时间新者整条胜出、
 * 墓碑删本地、防复活）。**只读拉取导入，不回写 Calibre 服务器**。
 *
 * 触发形态（§3.7）：手动触发，不做后台轮询；本文件只认接口与库，
 * 不碰 UI、不碰排版——章定位经 [CalibreChapterSource]（引擎侧提供）。
 *
 * 身份口径：接口要库号 + 数字书号（绑定表 v26 起才有）；缺身份的书在入口直接
 * 拒绝（提示重新下载），不做在线反查。URL 从书库源地址（feed URL）推导服务器根，
 * 见 [calibreServerRoot]。
 *
 * 失败策略：传输失败/响应解析失败回 [CalibreSyncOutcome.Failure]（带文案，UI 直接展示）；
 * 无变化回 Success(0)。不抛异常。
 *
 * 属于数据层：只碰库与字节，不碰排版、不碰 UI。
 */

/** 一次同步的结果：applied = 拉取落库条数。 */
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

private const val MISSING_IDENTITY = "这本书缺少服务器身份信息，请从远程书库重新下载后再同步"

/** 身份齐备才同步：库号非空、书号为正；缺任一回 null（调用方回拒绝文案）。 */
private fun requireSyncIdentity(libraryId: String?, remoteBookId: Long?): Pair<String, Long>? {
    if (libraryId.isNullOrBlank() || remoteBookId == null || remoteBookId <= 0) return null
    return libraryId to remoteBookId
}

/**
 * 内容服务器批注导入的单一入口（P5-3 UI）：按绑定表解析同步目标
 * （[LibraryDb.annotationSyncTarget]），身份不齐备直接拒绝、零请求；
 * 从服务器拉取批注并合并进本地库。只拉不推，绝不回写服务器。
 */
suspend fun syncCalibreAnnotations(
    db: LibraryDb,
    bookId: Long,
    chapterSource: CalibreChapterSource,
    transport: OpdsHttpTransport = createOpdsHttpTransport(),
): CalibreSyncOutcome {
    val target = db.annotationSyncTarget(bookId) ?: return CalibreSyncOutcome.Failure(MISSING_IDENTITY)
    return pullCalibreAnnotations(
        db, bookId, target.libraryId, target.remoteBookId, target.feedUrl, target.username, target.password,
        chapterSource, transport,
    )
}