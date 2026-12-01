package orilumn.reader.desktop

import orilumn.reader.data.font.FontFace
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
import okio.Path.Companion.toPath
import java.io.File

/**
 * 桌面文件管理器宿主（平台壳）：Windows 盘符 / macOS、Linux 根与用户主目录。
 *
 * 数据走既有 `DesktopShelfStore` + `FontLibrary`；上次目录存在 `~/.orilumn/prefs.properties`，
 * 不污染阅读设置与分页参数。
 */
class DesktopFileManagerHost(
    private val store: DesktopShelfStore,
    private val shelfHost: DesktopShelfHost,
) : FileManagerHost {

    override suspend fun roots(): List<FsEntry> = withContext(Dispatchers.IO) {
        val roots = buildList {
            val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
            if (isWindows) {
                File.listRoots().orEmpty().forEach { add(FsEntry(it.path, it.absolutePath, true)) }
            } else {
                add(FsEntry("/", "/", true))
            }
            File(System.getProperty("user.home")).takeIf { it.isDirectory }?.let {
                add(FsEntry(it.name.ifBlank { "用户目录" }, it.absolutePath, true))
            }
            DesktopPaths.root.takeIf { it.isDirectory }?.let {
                add(FsEntry("Orilumn 数据", it.absolutePath, true))
            }
        }
        roots.distinctBy { it.path }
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
        store.loadPref(keyOf(mode), "").takeIf { it.isNotBlank() }

    override fun saveLastDirectory(mode: FileManagerMode, path: String) {
        store.savePref(keyOf(mode), path)
    }

    override fun transferTempDir(): String =
        File(DesktopPaths.cacheDir, "file_transfer").apply { mkdirs() }.absolutePath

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
                val existing = store.allBooks()
                paths.forEachIndexed { index, path ->
                    onProgress(index + 1, paths.size)
                    val scanned = shelfHost.scanPath(path)
                    val duplicate = scanned != null &&
                        existing.any { it.sameBookAs(scanned.title, scanned.author) }
                    when {
                        duplicate -> duplicates++
                        shelfHost.importPath(path) -> imported++
                        else -> failed++
                    }
                    deleteTemp(path)
                }
            }
            FileManagerKind.Font -> {
                paths.forEachIndexed { index, path ->
                    onProgress(index + 1, paths.size)
                    runCatching { store.fontLibrary().importFile(path.toPath()) }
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
                    store.allBooks().firstOrNull { it.id == id }?.let { book ->
                        TransferSource(
                            id = raw,
                            fileName = sanitizeExportFileName(book.title, FileManagerKind.Book),
                            sizeBytes = File(book.filePath).takeIf { it.isFile }?.length(),
                        )
                    }
                }
                FileManagerKind.Font -> {
                    val wanted = request.sourceIds.toSet()
                    store.fontLibrary().list()
                        .filter { face ->
                            face.source == FontFace.SOURCE_IMPORTED &&
                                face.id.toString() in wanted &&
                                face.path != null
                        }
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
                    store.allBooks().firstOrNull { it.id == id }?.filePath?.takeIf { File(it).isFile }
                }
                FileManagerKind.Font -> {
                    val id = sourceId.toLongOrNull() ?: return@withContext null
                    store.fontLibrary().list()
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
        // 同一批里文件名可能重名：先加序号，避免后写的把先写的覆盖掉。
        val items = picked.zip(uniqueExportNames(picked.map { it.fileName }))
        val total = items.size * destinationDirs.size
        var done = 0
        var written = 0
        var overwritten = 0
        var failed = 0
        var samePath = 0
        val conflicts = mutableListOf<String>()

        if (!overwrite) {
            for (dir in destinationDirs) {
                for ((src, fileName) in items) {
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
            for ((src, fileName) in items) {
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

    private fun deleteTemp(path: String) {
        if (path.startsWith(transferTempDir())) runCatching { File(path).delete() }
    }

    private fun keyOf(mode: FileManagerMode): String =
        if (mode == FileManagerMode.Import) "file_manager_import_dir" else "file_manager_export_dir"
}
