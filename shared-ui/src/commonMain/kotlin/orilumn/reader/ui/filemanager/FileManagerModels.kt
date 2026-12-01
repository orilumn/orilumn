package orilumn.reader.ui.filemanager

/** 本次调用的方向：由入口锁定，文件管理器内不可切换。 */
enum class FileManagerMode {
    Import,
    Export,
}

/** 本次调用的文件类型：由入口锁定。 */
enum class FileManagerKind(val label: String, val extensions: Set<String>) {
    Book("书籍", setOf("epub")),
    Font("字体", setOf("ttf", "otf", "ttc", "otc")),
}

/**
 * 调用契约：调用方必须一次给全三元组。
 * [sourceIds] 只在导出时使用，来自书架/字体面板里已经选好的条目。
 */
data class FileManagerRequest(
    val mode: FileManagerMode,
    val kind: FileManagerKind,
    val sourceIds: List<String> = emptyList(),
) {
    /** 顶栏标题，例如「导入书籍」「导出字体」。 */
    val title: String get() = (if (mode == FileManagerMode.Import) "导入" else "导出") + kind.label
}

/** 文件系统条目：路径是平台宿主给的字符串，UI 不感知 File/Uri/盘符。 */
data class FsEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long? = null,
)

/** 可导出/可下载的源条目（书或已导入字体）。 */
data class TransferSource(
    val id: String,
    val fileName: String,
    val sizeBytes: Long? = null,
)

/** 本地导入汇总；重复项默认跳过，不自动覆盖。 */
data class FileImportOutcome(
    val imported: Int = 0,
    val failed: Int = 0,
    val duplicates: Int = 0,
    val skipped: Int = 0,
    /** 宿主补充的失败原因（可选，只用于一句话提示）。 */
    val note: String? = null,
)

/** 本地导出汇总；[conflicts] 非空表示存在同名目标、未写盘，等用户确认覆盖后重试。 */
data class FileExportOutcome(
    val written: Int = 0,
    val failed: Int = 0,
    val overwritten: Int = 0,
    val conflicts: List<String> = emptyList(),
    val note: String? = null,
) {
    val hasConflicts: Boolean get() = conflicts.isNotEmpty()
}

/**
 * 宿主能力：目录枚举、导入/导出落库、上次目录记忆与 Wi-Fi 暂存目录。
 *
 * 实现放在平台壳（Android/桌面）；shared-ui 只认路径字符串与目录项，
 * 不引用 File/Uri/SharedPreferences 等平台类型。
 */
interface FileManagerHost {
    /** 平台根列表；Android 未授权全盘访问时只返回应用私有目录。 */
    suspend fun roots(): List<FsEntry>

    /** 列目录；不可访问返回空表（UI 显示空目录，不崩溃）。 */
    suspend fun listDirectory(path: String): List<FsEntry>

    /** 该路径是否为可访问目录（用于恢复上次目录，空目录也算可用）。 */
    suspend fun isAccessibleDirectory(path: String): Boolean

    /** 上次目录（按方向分别记忆）；没有记录返回 null。 */
    fun loadLastDirectory(mode: FileManagerMode): String?

    /** 一次操作成功后记录该方向的新目录。 */
    fun saveLastDirectory(mode: FileManagerMode, path: String)

    /** Wi-Fi 上传暂存目录，由壳保证存在。 */
    fun transferTempDir(): String

    /** 按路径导入一批文件（文件夹模式由调用方递归展开后再传进来）。 */
    suspend fun importPaths(
        kind: FileManagerKind,
        paths: List<String>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): FileImportOutcome

    /**
     * 把本次调用的源条目写入每个目标目录。
     * [overwrite] = false 时遇到同名目标不写盘，只在 [FileExportOutcome.conflicts] 里返回。
     */
    suspend fun exportSources(
        request: FileManagerRequest,
        destinationDirs: List<String>,
        overwrite: Boolean,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): FileExportOutcome

    /** 导出/Wi-Fi 下载用的源条目清单。 */
    suspend fun sources(request: FileManagerRequest): List<TransferSource>

    /**
     * 源条目的真实文件路径（Wi-Fi 下载与本地导出共用，便于流式读写）。
     * 返回 null 表示条目已不存在或不属于本次导出范围。
     */
    suspend fun sourcePath(request: FileManagerRequest, sourceId: String): String?

    /** Android 全盘访问是否尚未授权；桌面恒为 false。 */
    fun needsAllFilesAccess(): Boolean = false

    /** 引导用户去系统设置授权；桌面空实现。 */
    fun requestAllFilesAccess() = Unit
}
