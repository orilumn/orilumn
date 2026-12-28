package orilumn.reader.ui.shelf

import kotlinx.coroutines.CancellationException

/** 一次落盘下载的结果：path = 临时文件路径（null 即失败）；message = 失败原因（给用户看）。 */
data class TempFileDownload(val path: String?, val message: String? = null)

/** 一次下载导入的结果：Imported = 已进书架（绑定已记或宿主未落库可免记）；Cancelled = 用户在重复确认处选择不覆盖；Failed = 失败（message 为原因）。 */
sealed interface RemoteDownloadOutcome {
    data object Imported : RemoteDownloadOutcome
    data object Cancelled : RemoteDownloadOutcome
    data class Failed(val message: String) : RemoteDownloadOutcome
}

/** 下载进度：written = 已写字节；total = 总字节（服务器没给 Content-Length 为 null）。 */
data class RemoteDownloadProgress(val written: Long, val total: Long?)

/**
 * 远程书下载导入编排（纯逻辑，可单测）：落盘 → 扫描元数据 → 查重（命中挂起等用户
 * [onDuplicate] 拍板）→ 导入 → 记绑定 → 清理临时文件。
 *
 * 平台绑定全部注入：[fetchToTemp] 负责 HTTP 与落盘（生产接 `OpdsDownloadStore`，
 * 失败回 path=null+原因、不抛），[discardTemp] 清理临时文件；扫描/导入走 [ShelfHost]，
 * 书目与绑定走 [ShelfRepository]。查重口径与 [ShelfImporter] 一致：书名+作者；
 * 覆盖导入沿用旧书记录、替换书文件并合并新书内附件（宿主语义）。无论成败、失败或取消，临时文件都清理。
 */
class RemoteBookDownloader(
    private val repository: ShelfRepository,
    private val host: ShelfHost,
    private val fetchToTemp: suspend (onProgress: (written: Long, total: Long?) -> Unit) -> TempFileDownload,
    private val discardTemp: () -> Unit,
) {

    /**
     * 下载并导入一本远程书。[onDuplicate] 在查重命中时调用：回 true 覆盖导入、
     * false 取消本次下载；[onProgress] 上报落盘进度。取消异常原样上抛（结构化取消），
     * 其余异常收进 [RemoteDownloadOutcome.Failed]。
     *
     * [bookIdentity] 是从下载链接解出的远端书身份（Calibre 库号/书号，见
     * [orilumn.reader.data.annotation.parseCalibreGetHref]）：随绑定一并记录，
     * 批注同步靠它找服务器上的这本书；解不出为 null（只记条目 id，同步入口不可用）。
     */
    suspend fun run(
        sourceId: Long,
        remoteId: String,
        bookIdentity: orilumn.reader.data.annotation.CalibreBookIdentity? = null,
        onDuplicate: suspend (ScannedShelfBook) -> Boolean = { false },
        onProgress: (written: Long, total: Long?) -> Unit = { _, _ -> },
    ): RemoteDownloadOutcome = try {
        val fetched = fetchToTemp(onProgress)
        val tempPath = fetched.path
        if (tempPath == null) {
            RemoteDownloadOutcome.Failed(fetched.message ?: "下载失败")
        } else {
            importTempFile(tempPath, sourceId, remoteId, bookIdentity, onDuplicate)
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        RemoteDownloadOutcome.Failed(t.message ?: "下载失败")
    } finally {
        runCatching { discardTemp() }
    }

    private suspend fun importTempFile(
        tempPath: String,
        sourceId: Long,
        remoteId: String,
        bookIdentity: orilumn.reader.data.annotation.CalibreBookIdentity?,
        onDuplicate: suspend (ScannedShelfBook) -> Boolean,
    ): RemoteDownloadOutcome {
        val file = platformFileOfPath(tempPath)
        val scanned = host.scan(file) ?: return RemoteDownloadOutcome.Failed("无法解析书文件")
        val scannedKey = scanned.toImportBookKey()
        val duplicate = repository.allBooks().any { scannedKey.isSameAs(it.toImportBookKey()) }
        if (duplicate && !onDuplicate(scanned)) return RemoteDownloadOutcome.Cancelled
        if (!host.import(file, overwrite = duplicate)) return RemoteDownloadOutcome.Failed("导入失败")
        // 导入后按同一书身份找回书目记录记绑定；找不回（宿主未落库等）不挡「已导入」，
        // 只是少了「已在本地」标记——再下一次会撞查重，不会重复进书。
        repository.allBooks().firstOrNull { scannedKey.isSameAs(it.toImportBookKey()) }
            ?.let {
                repository.recordSourceLink(
                    it.id, sourceId, remoteId, "epub",
                    libraryId = bookIdentity?.libraryId,
                    remoteBookId = bookIdentity?.bookId?.toString(),
                )
            }
        return RemoteDownloadOutcome.Imported
    }
}
