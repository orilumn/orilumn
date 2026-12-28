package orilumn.reader.net

import kotlinx.serialization.Serializable

/** 浏览器端显示的一条书库/导出条目。 */
@Serializable
data class TransferItem(
    val id: String,
    val name: String,
    val sizeBytes: Long? = null,
    val detail: String? = null,
    val hasCover: Boolean = false,
    val tagIds: List<Long> = emptyList(),
    val addedAt: Long = 0L,
    val readTime: Long? = null,
    /** false = 只展示不可下载（如系统字体）。 */
    val downloadable: Boolean = true,
)

/**
 * 远程管理页支持的一类内容（书库 / 字体）。
 *
 * [id] 是查询参数里的稳定标识；[label] 是页面上的切换标签；
 * [categories] 决定是否显示分类筛选菜单；[listOnly] 表示页面固定为列表视图（如字体没有封面图）。
 */
data class TransferKind(
    val id: String,
    val label: String,
    val extensions: Set<String>,
    /** 可上传的压缩包扩展名：上传后自动解开，把其中符合 [extensions] 的条目逐本暂存。 */
    val archiveExtensions: Set<String> = emptySet(),
    val uploadEnabled: Boolean = true,
    val categories: Boolean = false,
    /** 数量单位（书用「本」，字体用「个」）。 */
    val itemUnit: String = "个",
    /** true = 只有列表视图，不显示网格/列表切换（字体）。 */
    val listOnly: Boolean = false,
    /** true = 支持批量下载选中条目（书库）。 */
    val batchDownload: Boolean = true,
    /** true = 支持批量删除选中条目（书库/字体）。 */
    val deletable: Boolean = false,
)

/** 浏览器端看到的类别元数据（不含服务端回调）。 */
@Serializable
data class TransferKindMeta(
    val id: String,
    val label: String,
    val extensions: List<String>,
    /** 可上传的压缩包扩展名（如书库的 zip）；页面据此放宽文件选择框。 */
    val archives: List<String> = emptyList(),
    val upload: Boolean,
    val categories: Boolean,
    val itemUnit: String,
    /** 固定列表视图；由页面隐藏网格/列表切换。 */
    val listOnly: Boolean = false,
    /** 支持批量下载选中条目；页面据此显示下载按钮。 */
    val batchDownload: Boolean = true,
    /** 支持批量删除选中条目；页面据此显示删除按钮。 */
    val deletable: Boolean = false,
)

/** 流式导出进度阶段：准备、烘焙修订、重打包、直接读取原文件。 */
enum class TransferDownloadStage {
    Prepare,
    Bake,
    Package,
    Copy,
}

/** 一类内容的列表、下载、导入回调；由平台壳按类型装配。 */
class TransferScope(
    val kind: TransferKind,
    /** 页面列表（含不可下载条目）。 */
    val listLibrary: suspend () -> List<TransferItem> = { emptyList() },
    val listTags: suspend () -> List<TransferTag> = { emptyList() },
    val readCover: suspend (String) -> ByteArray? = { null },
    /** 可下载条目；用于 `/download` 校验 id 与取文件名。 */
    val listDownloads: suspend () -> List<TransferFile> = { emptyList() },
    val readDownload: suspend (String) -> String? = { null },
    /** 按源 id 准备可读取的文件路径并上报准备阶段进度（如烘焙修订、重打包）；null 时退回 [readDownload]。 */
    val prepareDownload: (
        suspend (
            id: String,
            onProgress: (stage: TransferDownloadStage, done: Long, total: Long) -> Unit,
        ) -> String?
    )? = null,
    /** 流式下载：按块发出内容，返回 false 表示条目不存在或失败；null 时退回 [readDownload]。 */
    val streamDownload: (
        suspend (
            id: String,
            emit: (ByteArray) -> Unit,
            onProgress: (stage: TransferDownloadStage, done: Long, total: Long) -> Unit,
        ) -> Boolean
    )? = null,
    val inspectUploads: suspend (List<String>, (Int, Int) -> Unit) -> List<TransferInspectItem> =
        { _, _ -> emptyList() },
    val importUploads: suspend (List<String>, List<String>, (Int, Int) -> Unit) -> TransferImportResult =
        { _, _, _ -> TransferImportResult() },
    val discardUploads: suspend (List<String>) -> Unit = {},
    /** 删除一条可删除的列表项（导入字体按字族整族删除）；返回是否真的删掉。 */
    val deleteItem: suspend (String) -> Boolean = { false },
)

/** 浏览器端书架分类。 */
@Serializable
data class TransferTag(
    val id: Long,
    val name: String,
)

/** 导入前检查：一本暂存文件与书库的对照结果。 */
@Serializable
data class TransferInspectItem(
    val path: String,
    val name: String,
    val author: String? = null,
    /** newer | older | fresh */
    val freshness: String,
    val versionAtMillis: Long? = null,
    val libraryVersionAtMillis: Long? = null,
)

@Serializable
data class TransferInspectResult(
    val items: List<TransferInspectItem> = emptyList(),
)

/** 浏览器轮询服务端长任务（检查/导入）当前进度的快照。 */
@Serializable
data class TransferProgress(
    val done: Int = 0,
    val total: Int = 0,
)

/** 浏览器轮询下载准备状态：preparing = 正在处理，ready = 可交给浏览器下载，failed = 失败，canceled = 用户取消。 */
@Serializable
data class TransferDownloadStatus(
    val state: String = "preparing",
    val step: String = "",
    val message: String? = null,
    /** 当前一本书的处理进度 0..100（与 [total] 配合给上方进度条用）。 */
    val done: Int = 0,
    val total: Int = 100,
    /** 当前处理到第几本（从 1 开始）；与 [itemCount] 配合给下方总进度条用。 */
    val itemIndex: Int = 0,
    val itemCount: Int = 0,
)

/** 浏览器发起服务端下载准备：单本或打包 ZIP；完成后从下载地址取成品。 */
@Serializable
data class TransferPrepareRequest(
    val token: String = "",
    val ids: List<String> = emptyList(),
    val zip: Boolean = false,
)

@Serializable
data class TransferImportRequest(
    /** 要导入的暂存文件路径。 */
    val paths: List<String> = emptyList(),
    /** 明确要求覆盖的暂存文件路径。 */
    val replacePaths: List<String> = emptyList(),
)

@Serializable
data class TransferImportResult(
    val imported: Int = 0,
    val failed: Int = 0,
    val duplicates: Int = 0,
    val skipped: Int = 0,
    val note: String? = null,
)

/** 删除列表项（目前用于字体列表的整族批量删除）。 */
@Serializable
data class TransferDeleteRequest(
    val ids: List<String> = emptyList(),
)

@Serializable
data class TransferDeleteResult(
    val deleted: Int = 0,
)

@Serializable
data class TransferStagedItem(
    val path: String,
    val name: String,
    val sizeBytes: Long? = null,
)

/** 上传压缩包时一次解出多个暂存文件；单文件上传仍直接返回 [TransferStagedItem]。 */
@Serializable
data class TransferStagedBatch(
    val items: List<TransferStagedItem> = emptyList(),
)
