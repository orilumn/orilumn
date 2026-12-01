package orilumn.reader.desktop

import androidx.compose.ui.graphics.ImageBitmap
import orilumn.reader.data.epub.readEpubFingerprint
import orilumn.reader.data.font.FontFace
import orilumn.reader.io.Logger
import orilumn.reader.ui.filemanager.CoverLoader
import orilumn.reader.ui.filemanager.FileExportOutcome
import orilumn.reader.ui.filemanager.FileImportOutcome
import orilumn.reader.ui.filemanager.FileManagerHost
import orilumn.reader.ui.filemanager.FileManagerKind
import orilumn.reader.ui.filemanager.FileManagerMode
import orilumn.reader.ui.filemanager.FileManagerRequest
import orilumn.reader.ui.filemanager.FsEntry
import orilumn.reader.ui.filemanager.ImportCandidate
import orilumn.reader.ui.filemanager.ImportFreshness
import orilumn.reader.ui.filemanager.ImportInspection
import orilumn.reader.ui.filemanager.TransferSource
import orilumn.reader.ui.filemanager.classifyImportVersion
import orilumn.reader.ui.filemanager.duplicateExportNames
import orilumn.reader.ui.filemanager.leafName
import orilumn.reader.ui.filemanager.sanitizeExportFileName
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

    /** 图标模式的封面：缩略图 + 限流 + 失败也记账，见 [CoverLoader]。 */
    private val coverLoader = CoverLoader()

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
                    isHidden = file.isHidden || file.name.startsWith("."),
                )
            }.getOrNull()
        }
    }

    override suspend fun coverForPath(path: String): ImageBitmap? =
        withContext(Dispatchers.IO) { coverLoader.load(path) }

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
        replacePaths: Set<String>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): FileImportOutcome = withContext(Dispatchers.IO) {
        var imported = 0
        var failed = 0
        var duplicates = 0
        when (kind) {
            FileManagerKind.Book -> {
                val existing = store.allBooks().toMutableList()
                paths.forEachIndexed { index, path ->
                    onProgress(index + 1, paths.size)
                    val scanned = shelfHost.scanPath(path)
                    val matches = scanned?.let { book ->
                        existing.filter { it.sameBookAs(book.title, book.author) }
                    }.orEmpty()
                    val replace = path in replacePaths && matches.isNotEmpty()
                    if (matches.isNotEmpty() && !replace) {
                        duplicates++
                    } else if (shelfHost.importPath(path)) {
                        val oldIds = if (replace) matches.map { it.id }.toSet() else emptySet()
                        if (replace) {
                            // 桌面删书同时清掉书文件、封面和按书缓存目录，不需要再手动删文件。
                            // 先导入后删：新文件打不开时书库旧版本仍在。
                            matches.forEach { old ->
                                store.delete(old.id)
                                existing.remove(old)
                            }
                        }
                        imported++
                        // 同批里再出现同一本时按重复处理：把刚导入的记录也加入清单。
                        scanned?.let { book ->
                            store.allBooks()
                                .filter { it.id !in oldIds && it.sameBookAs(book.title, book.author) }
                                .maxByOrNull { it.id }
                                ?.let(existing::add)
                        }
                    } else {
                        failed++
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

    override suspend fun inspectImport(
        kind: FileManagerKind,
        paths: List<String>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): ImportInspection = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        if (kind != FileManagerKind.Book) {
            return@withContext ImportInspection(fresh = paths.map { ImportCandidate(it, leafName(it)) })
        }
        val books = store.allBooks()
        val libraryVersions = HashMap<Long, Long?>()
        val newer = mutableListOf<ImportCandidate>()
        val older = mutableListOf<ImportCandidate>()
        val fresh = mutableListOf<ImportCandidate>()
        paths.forEachIndexed { index, path ->
            onProgress(index + 1, paths.size)
            val fingerprint = runCatching { readEpubFingerprint(path) }.getOrNull()
            if (fingerprint == null) {
                fresh += ImportCandidate(path, leafName(path))
                return@forEachIndexed
            }
            val match = books.firstOrNull { it.sameBookAs(fingerprint.title, fingerprint.author) }
            if (match == null) {
                fresh += ImportCandidate(path, fingerprint.title, fingerprint.author, fingerprint.versionAtMillis)
            } else {
                if (!libraryVersions.containsKey(match.id)) {
                    libraryVersions[match.id] = runCatching {
                        readEpubFingerprint(match.filePath)?.versionAtMillis
                    }.getOrNull()
                }
                val libraryVersion = libraryVersions[match.id]
                val candidate = ImportCandidate(
                    path = path,
                    title = fingerprint.title,
                    author = fingerprint.author,
                    versionAtMillis = fingerprint.versionAtMillis,
                    libraryVersionAtMillis = libraryVersion,
                )
                if (classifyImportVersion(fingerprint.versionAtMillis, libraryVersion) == ImportFreshness.Newer) {
                    newer += candidate
                } else {
                    older += candidate
                }
            }
        }
        ImportInspection(newer = newer, older = older, fresh = fresh).also {
            Logger.i(
                "Orilumn.Import",
                "对照书库 ${paths.size} 本耗时 ${System.currentTimeMillis() - startedAt}ms",
            )
        }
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
        val items = sources(request)
        if (items.isEmpty()) return@withContext FileExportOutcome(note = "没有找到要导出的内容")
        // 同一批里文件名可能重名：这些目标也要先问一次，读者确认后才让后一个覆盖前一个。
        val duplicateNames = duplicateExportNames(items.map { it.fileName })
        val total = items.size * destinationDirs.size
        var done = 0
        var written = 0
        var overwritten = 0
        var failed = 0
        val conflicts = linkedSetOf<String>()

        if (!overwrite) {
            for (dir in destinationDirs) {
                for (src in items) {
                    val target = File(dir, src.fileName)
                    val duplicated = src.fileName.lowercase() in duplicateNames
                    if (!duplicated && !target.exists()) continue
                    conflicts += target.absolutePath
                }
            }
            if (conflicts.isNotEmpty()) {
                return@withContext FileExportOutcome(conflicts = conflicts.toList())
            }
        }

        for (dir in destinationDirs) {
            for (src in items) {
                val target = File(dir, src.fileName)
                val existed = target.exists()
                val source = sourcePath(request, src.id)
                // 目标目录就是库目录时，源文件与目标可能是同一个文件：copyTo 会先删目标，
                // 等于删掉源文件本身。确认覆盖后按「已在目标位置」处理，不重复写盘。
                val same = source != null && runCatching {
                    File(source).canonicalFile == target.canonicalFile
                }.getOrDefault(false)
                val ok = source != null && (same || runCatching {
                    target.parentFile?.mkdirs()
                    File(source).copyTo(target, overwrite = true)
                }.isSuccess)
                done++
                onProgress(done, total)
                if (!ok) failed++ else if (existed) overwritten++ else written++
            }
        }
        FileExportOutcome(written = written, failed = failed, overwritten = overwritten)
    }

    private fun deleteTemp(path: String) {
        if (path.startsWith(transferTempDir())) runCatching { File(path).delete() }
    }

    private fun keyOf(mode: FileManagerMode): String =
        if (mode == FileManagerMode.Import) "file_manager_import_dir" else "file_manager_export_dir"
}
