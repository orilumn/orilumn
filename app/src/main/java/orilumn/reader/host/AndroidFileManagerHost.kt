package orilumn.reader.host

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import orilumn.reader.data.book.BookImporter
import orilumn.reader.data.book.BookRepository
import orilumn.reader.data.font.FontFace
import orilumn.reader.data.font.FontRepository
import orilumn.reader.ui.filemanager.FileExportOutcome
import orilumn.reader.ui.filemanager.FileImportOutcome
import orilumn.reader.ui.filemanager.FileManagerHost
import orilumn.reader.ui.filemanager.FileManagerKind
import orilumn.reader.ui.filemanager.FileManagerMode
import orilumn.reader.ui.filemanager.FileManagerRequest
import orilumn.reader.ui.filemanager.FsEntry
import orilumn.reader.ui.filemanager.TransferSource
import orilumn.reader.ui.filemanager.sanitizeExportFileName
import orilumn.reader.ui.filemanager.uniqueExportNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Android 文件管理器宿主（平台壳）：目录枚举、导入/导出与上次目录记忆。
 *
 * 数据仍走既有书库/字体管线（[BookImporter]/[FontRepository]），不产生第二套事实来源；
 * 全盘访问未授权时只列应用私有目录，并引导去系统「所有文件访问权限」页。
 */
class AndroidFileManagerHost(
    private val context: Context,
    private val repository: BookRepository,
    private val importer: BookImporter,
    private val fontRepository: FontRepository,
    private val prefs: SharedPreferences,
    private val requestAllFilesAccess: () -> Unit,
) : FileManagerHost {

    override suspend fun roots(): List<FsEntry> = withContext(Dispatchers.IO) {
        buildList {
            // Android 11 起看 MANAGE_EXTERNAL_STORAGE；更早系统没有这项权限，
            // 只有实际可读（已授予旧版存储权限）时才把外部存储列出来，避免给出一个打不开的空根。
            if (allFilesGranted() && canBrowseExternal()) {
                Environment.getExternalStorageDirectory()?.takeIf { it.isDirectory }?.let {
                    add(FsEntry(it.name.ifBlank { "内部存储" }, it.absolutePath, true))
                }
            }
            add(FsEntry("本应用书库", File(context.filesDir, "books").apply { mkdirs() }.absolutePath, true))
            add(FsEntry("本应用字体", File(context.filesDir, "fonts").apply { mkdirs() }.absolutePath, true))
            add(FsEntry("应用缓存", context.cacheDir.absolutePath, true))
        }
    }

    override suspend fun listDirectory(path: String): List<FsEntry> = withContext(Dispatchers.IO) {
        val dir = File(path)
        if (!dir.isDirectory) return@withContext emptyList()
        dir.listFiles().orEmpty().mapNotNull { file ->
            runCatching {
                FsEntry(
                    name = file.name,
                    path = file.absolutePath,
                    isDirectory = file.isDirectory,
                    sizeBytes = if (file.isFile) file.length() else null,
                )
            }.getOrNull()
        }
    }

    override suspend fun isAccessibleDirectory(path: String): Boolean = withContext(Dispatchers.IO) {
        File(path).let { it.isDirectory && it.canRead() }
    }

    override fun loadLastDirectory(mode: FileManagerMode): String? =
        prefs.getString(keyOf(mode), null)?.takeIf { it.isNotBlank() }

    override fun saveLastDirectory(mode: FileManagerMode, path: String) {
        prefs.edit().putString(keyOf(mode), path).apply()
    }

    override fun transferTempDir(): String =
        File(context.cacheDir, "file_transfer").apply { mkdirs() }.absolutePath

    override suspend fun importPaths(
        kind: FileManagerKind,
        paths: List<String>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): FileImportOutcome = withContext(Dispatchers.IO) {
        var imported = 0
        var failed = 0
        var duplicates = 0
        when (kind) {
                FileManagerKind.Book -> {
                    val existing = repository.allBooks()
                    paths.forEachIndexed { index, path ->
                        onProgress(index + 1, paths.size)
                        val scanned = importer.scanPath(path)
                        val duplicate = scanned != null &&
                            existing.any { it.sameBookAs(scanned.title, scanned.author) }
                        when {
                            duplicate -> duplicates++
                            importer.importPath(path).isSuccess -> imported++
                            else -> failed++
                        }
                        deleteTemp(path)
                    }
                }
                FileManagerKind.Font -> {
                    paths.forEachIndexed { index, path ->
                        onProgress(index + 1, paths.size)
                        runCatching { fontRepository.importFile(File(path)) }
                            .onSuccess { faces -> if (faces.isEmpty()) failed++ else imported++ }
                            .onFailure { failed++ }
                        deleteTemp(path)
                    }
                }
        }
        FileImportOutcome(imported = imported, failed = failed, duplicates = duplicates)
    }

    override suspend fun sources(request: FileManagerRequest): List<TransferSource> =
        withContext(Dispatchers.IO) {
            when (request.kind) {
                FileManagerKind.Book -> request.sourceIds.mapNotNull { raw ->
                    val id = raw.toLongOrNull() ?: return@mapNotNull null
                    repository.getBook(id)?.let { book ->
                        TransferSource(
                            id = raw,
                            fileName = sanitizeExportFileName(book.title, FileManagerKind.Book),
                            sizeBytes = File(book.filePath).takeIf { it.isFile }?.length(),
                        )
                    }
                }
                FileManagerKind.Font -> {
                    val wanted = request.sourceIds.toSet()
                    fontRepository.list()
                        .filter { it.id.toString() in wanted && it.source == FontFace.SOURCE_IMPORTED }
                        .mapNotNull { face ->
                            val path = face.path ?: return@mapNotNull null
                            TransferSource(
                                id = face.id.toString(),
                                fileName = File(path).name,
                                sizeBytes = File(path).takeIf { it.isFile }?.length(),
                            )
                        }
                }
            }
        }

    override suspend fun sourcePath(request: FileManagerRequest, sourceId: String): String? =
        withContext(Dispatchers.IO) {
            when (request.kind) {
                FileManagerKind.Book -> {
                    val id = sourceId.toLongOrNull() ?: return@withContext null
                    repository.getBook(id)?.filePath?.takeIf { File(it).isFile }
                }
                FileManagerKind.Font -> {
                    val id = sourceId.toLongOrNull() ?: return@withContext null
                    fontRepository.list()
                        .firstOrNull { it.id == id && it.source == FontFace.SOURCE_IMPORTED }
                        ?.path
                        ?.takeIf { File(it).isFile }
                }
            }
        }

    override suspend fun exportSources(
        request: FileManagerRequest,
        destinationDirs: List<String>,
        overwrite: Boolean,
        onProgress: (done: Int, total: Int) -> Unit,
    ): FileExportOutcome = withContext(Dispatchers.IO) {
        val picked = sources(request)
        if (picked.isEmpty()) return@withContext FileExportOutcome(note = "没有找到要导出的内容")
        // 同一批里书名/文件名可能重名：先加序号，避免后写的把先写的覆盖掉。
        val sources = picked.zip(uniqueExportNames(picked.map { it.fileName }))
        val total = sources.size * destinationDirs.size
        var done = 0
        var written = 0
        var overwritten = 0
        var failed = 0
        var samePath = 0
        val conflicts = mutableListOf<String>()

        // 先统一检查同名目标：存在冲突就一个都不写，等用户确认覆盖后整体重试。
        if (!overwrite) {
            for (dir in destinationDirs) {
                for ((src, fileName) in sources) {
                    val target = File(dir, fileName)
                    if (!target.exists()) continue
                    val source = sourcePath(request, src.id)
                    val same = source != null && runCatching {
                        File(source).canonicalFile == target.canonicalFile
                    }.getOrDefault(false)
                    if (!same) conflicts += target.absolutePath
                }
            }
            if (conflicts.isNotEmpty()) {
                return@withContext FileExportOutcome(conflicts = conflicts)
            }
        }

        for (dir in destinationDirs) {
            for ((src, fileName) in sources) {
                val target = File(dir, fileName)
                val existed = target.exists()
                val source = sourcePath(request, src.id)
                // 目标目录就是库目录时，源文件与目标可能同名：写自己会把源文件截断，直接跳过。
                val same = source != null && runCatching {
                    File(source).canonicalFile == target.canonicalFile
                }.getOrDefault(false)
                if (same) samePath++
                val ok = source != null && !same && runCatching {
                    target.parentFile?.mkdirs()
                    File(source).copyTo(target, overwrite = true)
                }.isSuccess
                done++
                onProgress(done, total)
                if (!ok) {
                    if (!same) failed++
                } else if (existed) {
                    overwritten++
                } else {
                    written++
                }
            }
        }
        FileExportOutcome(
            written = written,
            failed = failed,
            overwritten = overwritten,
            note = if (samePath > 0) "有 $samePath 个目标与原文件相同，已跳过" else null,
        )
    }

    override fun needsAllFilesAccess(): Boolean = !allFilesGranted()

    override fun requestAllFilesAccess() = requestAllFilesAccess.invoke()

    private fun allFilesGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    /** Android 10 及以下没有全盘访问设置项，只能看旧版存储权限是否已经可用。 */
    private fun canBrowseExternal(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ||
            Environment.getExternalStorageDirectory()?.canRead() == true

    /** 上传落到暂存目录的文件，导入后即清理；用户自己目录里的文件不动。 */
    private fun deleteTemp(path: String) {
        if (path.startsWith(transferTempDir())) runCatching { File(path).delete() }
    }

    private fun keyOf(mode: FileManagerMode): String =
        if (mode == FileManagerMode.Import) KEY_IMPORT_DIR else KEY_EXPORT_DIR

    companion object {
        const val KEY_IMPORT_DIR = "file_manager_import_dir"
        const val KEY_EXPORT_DIR = "file_manager_export_dir"
    }
}
