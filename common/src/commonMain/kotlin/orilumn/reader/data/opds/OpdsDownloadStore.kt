package orilumn.reader.data.opds

import okio.FileSystem
import okio.Path
import okio.buffer
import orilumn.reader.io.AppRoot

/**
 * 远程书下载临时文件落盘（数据层）：`<数据根>/opds-downloads/dl_<sourceId>_<key>.epub`。
 * 与 [OpdsCoverStore] 同款式：落盘属数据层，UI 层只管编排（下载→导入→清理）。
 * [key] 是下载地址的 FNV-1a 十六进制（[coverKeyOf]，与封面同一套键法）。
 * 下载成功保留临时文件（供 UI 层扫描导入），导入完成或失败/取消后由 [discard] 清理；
 * [AppRoot] 未注入数据根时静默降级（回 Failure），不挡浏览主流程。
 */
object OpdsDownloadStore {
    private const val DIR_NAME = "opds-downloads"

    private fun dir(): Path? = AppRoot.root?.let { it / DIR_NAME }

    /** 条目下载的临时文件路径；数据根未注入为 null。 */
    fun tempFileFor(sourceId: Long, href: String): Path? =
        dir()?.let { d -> d / "dl_${sourceId}_${coverKeyOf(href)}.epub" }

    /**
     * 流式下载到临时文件：成功保留临时文件并回 Success；失败删残文件回 Failure；
     * 协程被取消时删残文件后把取消异常原样抛出（不改结构化取消语义）。
     */
    suspend fun download(
        client: OpdsClient,
        href: String,
        username: String?,
        password: String?,
        sourceId: Long,
        onProgress: (written: Long, total: Long?) -> Unit = { _, _ -> },
    ): OpdsDownloadResult {
        val dir = dir() ?: return OpdsDownloadResult.Failure("数据根未注入，无法下载")
        val file = tempFileFor(sourceId, href) ?: return OpdsDownloadResult.Failure("数据根未注入，无法下载")
        val fs = FileSystem.SYSTEM
        if (!fs.exists(dir)) fs.createDirectories(dir)
        val sink = fs.sink(file).buffer()
        val result = try {
            client.download(href, username, password, sink, onProgress)
        } catch (t: Throwable) {
            runCatching { sink.close() }
            runCatching { if (fs.exists(file)) fs.delete(file) }
            throw t
        }
        runCatching { sink.close() }
        if (result is OpdsDownloadResult.Failure) {
            runCatching { if (fs.exists(file)) fs.delete(file) }
        }
        return result
    }

    /** 删除临时文件（导入完成后无论成败都调；取消路径由 [download] 兜底，这里幂等）。 */
    fun discard(sourceId: Long, href: String) {
        runCatching {
            val file = tempFileFor(sourceId, href) ?: return
            val fs = FileSystem.SYSTEM
            if (fs.exists(file)) fs.delete(file)
        }
    }
}
