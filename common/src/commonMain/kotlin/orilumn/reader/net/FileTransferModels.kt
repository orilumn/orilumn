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

@Serializable
data class TransferStagedItem(
    val path: String,
    val name: String,
    val sizeBytes: Long? = null,
)
