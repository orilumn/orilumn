package orilumn.reader.ui.filemanager

import androidx.compose.ui.graphics.ImageBitmap
import orilumn.reader.data.epub.ImportDecision
import orilumn.reader.net.TransferDownloadStage
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer

/** 本次调用的方向：由入口锁定，文件管理器内不可切换。 */
enum class FileManagerMode {
    Import,
    Export,
}

/** 本次调用的文件类型：由入口锁定。 */
enum class FileManagerKind(
    val label: String,
    val extensions: Set<String>,
    /** 本地导入时可选的压缩包扩展名：解开后按 [extensions] 逐本导入。 */
    val archiveExtensions: Set<String> = emptySet(),
) {
    Book("书籍", setOf("epub"), setOf("zip")),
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
    /** 导出书籍时把全部笔记写进产物的书内附件（只影响导出的临时副本，不改书库原件）。 */
    val includeNotes: Boolean = false,
    /** 导出书籍时把本书私有设置写进附件。 */
    val includeBookSettings: Boolean = false,
    /** 导出书籍时把全部书签写进附件。 */
    val includeBookmarks: Boolean = false,
    /** 导出书籍时把全部正文修订写进附件（只写附件，不改章节正文）。 */
    val includeRevisions: Boolean = false,
    /** 与 includeRevisions 同时开时把修订烘焙进章节正文（派生版）。 */
    val bakeRevisions: Boolean = false,
) {
    /** 顶栏标题，例如「导入书籍」「导出字体」。 */
    val title: String get() = when {
        mode == FileManagerMode.Import -> "导入" + kind.label
        else -> "导出" + kind.label
    }

    /** 浏览器局域网页标题：导入/导出合并为同一远程管理页。 */
    val browserTitle: String get() = "远程管理"
}

/** 文件系统条目：路径是平台宿主给的字符串，UI 不感知 File/Uri/盘符。 */
data class FsEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long? = null,
    /** 隐藏属性由平台宿主判定；界面与递归扫描一律跳过隐藏项。 */
    val isHidden: Boolean = false,
)

/** 可导出/可下载的源条目（书或字体；系统字体只展示不可下载）。 */
data class TransferSource(
    val id: String,
    val fileName: String,
    val sizeBytes: Long? = null,
    val detail: String? = null,
    val hasCover: Boolean = false,
    val tagIds: List<Long> = emptyList(),
    val addedAt: Long = 0L,
    val readTime: Long? = null,
    /** false = 仅展示（系统字体没有可导出的私有文件）。 */
    val downloadable: Boolean = true,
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

/** 导入前对照书库的单本结论。 */
enum class ImportFreshness {
    /** 书库里有同一本，且所选文件的内容版本更新。 */
    Newer,

    /** 书库里有同一本，但所选文件不比书库新（含版本相同/无法判断）。 */
    Older,

    /** 书库里还没有这一本。 */
    New,

    /** 派生版（烘焙修订后导出）：永不覆盖原书，导入时作为新记录。 */
    Derived,
}

/** 导入前对照书库的一本书：标题/作者用于展示与匹配，版本时间用于判断新/旧。 */
data class ImportCandidate(
    val path: String,
    val title: String,
    val author: String? = null,
    /** 所选文件的内容版本时间；null 表示 EPUB 没有可用的版本信息。 */
    val versionAtMillis: Long? = null,
    /** 书库里同一本的内容版本时间；null 表示书库副本没有可用的版本信息。 */
    val libraryVersionAtMillis: Long? = null,
    /** 派生版判重结论（NewDerived/UpdateDerived）；普通书为 null。 */
    val decision: ImportDecision? = null,
)

/**
 * 导入前检查结果：按「比书库新 / 比书库旧 / 未收录」分组。
 * 只有 [newer] 和 [older] 非空时才算与书库有重合，才需要先向读者确认。
 */
data class ImportInspection(
    val newer: List<ImportCandidate> = emptyList(),
    val older: List<ImportCandidate> = emptyList(),
    val fresh: List<ImportCandidate> = emptyList(),
    /** 派生版：单独成组，导入时作为新记录，永不进入覆盖集合。 */
    val derived: List<ImportCandidate> = emptyList(),
) {
    val hasExisting: Boolean get() = newer.isNotEmpty() || older.isNotEmpty()
}

/** 本地导出阶段：先检查目标文件，再生成导出副本，最后逐个写入。 */
enum class FileExportStage {
    Check,
    Prepare,
    Copy,
}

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
    /** 平台根列表；调用方须先取得平台权限再打开文件管理器。 */
    suspend fun roots(): List<FsEntry>

    /** 目录在面包屑里的显示名；默认取路径末段，平台可覆盖（如 Android 内部存储根）。 */
    fun displayName(path: String): String = leafName(path)

    /** 列目录；不可访问返回空表（UI 显示空目录，不崩溃）。 */
    suspend fun listDirectory(path: String): List<FsEntry>

    /**
     * 导入模式是否只显示「子树里确有本次类型文件」的目录。
     *
     * 手机/平板目录浅、文件少，列目录时顺手把子树扫完最划算；桌面根目录就是整个磁盘，
     * 预扫会让首屏卡死，所以桌面关掉过滤：目录一概显示，改用「只给没有子目录的目录勾选框」
     * 这条规则，勾选只覆盖一层，永远不需要递归整棵子树。
     */
    val importFiltersDirectories: Boolean get() = true

    /** 图标模式下文件的封面；null 表示没有封面或解码失败，UI 回退到文件图标。 */
    suspend fun coverForPath(path: String): ImageBitmap? = null

    /** 书库/导出条目的封面字节（浏览器端使用）；默认无封面。 */
    suspend fun coverForSource(request: FileManagerRequest, sourceId: String): ByteArray? = null

    /** 该路径是否为可访问目录（用于恢复上次目录，空目录也算可用）。 */
    suspend fun isAccessibleDirectory(path: String): Boolean

    /** 上次目录（按方向分别记忆）；没有记录返回 null。 */
    fun loadLastDirectory(mode: FileManagerMode): String?

    /** 一次操作成功后记录该方向的新目录。 */
    fun saveLastDirectory(mode: FileManagerMode, path: String)

    /** Wi-Fi 上传暂存目录，由壳保证存在。 */
    fun transferTempDir(): String

    /** 删除浏览器上传后取消导入的暂存文件；只应删除暂存目录内文件。 */
    fun deleteTempUpload(path: String) {}

    /** 按路径导入一批文件（所选目录由调用方递归展开后再传进来）。
     *
     * [replacePaths] 中的文件明确要求更新书库：书库里同一本沿用旧记录、替换书文件，并把新文件的书内附件并入。
     * 不在其中的重复书仍然只计 [FileImportOutcome.duplicates]，不自动覆盖。
     */
    suspend fun importPaths(
        kind: FileManagerKind,
        paths: List<String>,
        replacePaths: Set<String> = emptySet(),
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): FileImportOutcome

    /**
     * 导入前把所选压缩包解开成暂存文件，返回展开后的可导入清单。
     * 非压缩包的路径原样保留；宿主不实现时也原样返回。
     */
    suspend fun expandImportArchives(
        kind: FileManagerKind,
        paths: List<String>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<String> = paths

    /**
     * 导入前对照书库：把所选书籍分成「比书库新 / 比书库旧 / 未收录」三组。
     * 字体没有版本概念，默认全部属于「未收录」；宿主不实现时也按全新建处理。
     */
    suspend fun inspectImport(
        kind: FileManagerKind,
        paths: List<String>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportInspection = ImportInspection(
        fresh = paths.map { ImportCandidate(path = it, title = leafName(it)) },
    )

    /**
     * 把本次调用的源条目写入每个目标目录。
     * [overwrite] = false 时遇到同名目标不写盘，只在 [FileExportOutcome.conflicts] 里返回。
     */
    suspend fun exportSources(
        request: FileManagerRequest,
        destinationDirs: List<String>,
        overwrite: Boolean,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        onStage: (stage: FileExportStage, done: Int, total: Int) -> Unit = { _, _, _ -> },
    ): FileExportOutcome

    /** 导出/Wi-Fi 下载用的源条目清单。 */
    suspend fun sources(request: FileManagerRequest): List<TransferSource>

    /**
     * 浏览器局域网页显示的列表（导入页看书库、导出页可复用 sources）。
     * 字体页只列已导入字体，系统字体不在远程页面展示。
     */
    suspend fun libraryItems(kind: FileManagerKind): List<TransferSource> = sources(
        FileManagerRequest(FileManagerMode.Export, kind, sourceIds = emptyList())
    )

    /** 浏览器局域网页显示的分类。 */
    suspend fun libraryTags(kind: FileManagerKind): List<Pair<Long, String>> = emptyList()

    /**
     * 删除浏览器列表里的一条内容（目前只有导入字体支持，按字族整族删除）。
     * 宿主未实现时返回 false，页面不会显示删除入口。
     */
    suspend fun deleteLibraryItem(kind: FileManagerKind, id: String): Boolean = false

    /**
     * 源条目的真实文件路径（Wi-Fi 下载与本地导出共用，便于流式读写）。
     * 返回 null 表示条目已不存在或不属于本次导出范围。
     */
    suspend fun sourcePath(request: FileManagerRequest, sourceId: String): String?

    /**
     * 准备下载/打包用的源文件路径，并上报准备阶段进度（如烘焙修订、重打包）。
     * 宿主未实现时退回 [sourcePath]。
     */
    suspend fun prepareSource(
        request: FileManagerRequest,
        sourceId: String,
        onProgress: (stage: TransferDownloadStage, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): String? = sourcePath(request, sourceId)

    /**
     * 流式写出下载内容：按块交给 [emit]，不必先落一份完整文件。
     * 默认把 [sourcePath] 指向的产品按块读出；需要边打包边发的宿主（如书籍导出）可覆写。
     */
    suspend fun streamSource(
        request: FileManagerRequest,
        sourceId: String,
        emit: (ByteArray) -> Unit,
        onProgress: (stage: TransferDownloadStage, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): Boolean {
        val path = sourcePath(request, sourceId) ?: return false
        val source = runCatching { FileSystem.SYSTEM.source(path.toPath()).buffer() }.getOrNull() ?: return false
        val total = runCatching { FileSystem.SYSTEM.metadataOrNull(path.toPath())?.size ?: 0L }.getOrDefault(0L)
        var done = 0L
        onProgress(TransferDownloadStage.Copy, 0, total)
        try {
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = source.read(buf)
                if (n < 0) break
                if (n > 0) {
                    emit(buf.copyOf(n))
                    done += n
                    onProgress(TransferDownloadStage.Copy, done, total)
                }
            }
        } catch (e: Exception) {
            return false
        } finally {
            runCatching { source.close() }
        }
        return true
    }

    /**
     * 浏览真实文件系统所需的权限是否尚未获得；桌面恒为 false。
     * 调用方必须在打开文件管理器之前检查，未获授权时不得进入本页面。
     */
    fun needsAllFilesAccess(): Boolean = false

    /** 申请所需权限；完成后回调是否已经获得。桌面直接回调 true。 */
    fun requestAllFilesAccess(onResult: (Boolean) -> Unit) {
        onResult(true)
    }
}
