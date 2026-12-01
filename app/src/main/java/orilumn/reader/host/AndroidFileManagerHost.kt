package orilumn.reader.host

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import androidx.compose.ui.graphics.ImageBitmap
import orilumn.reader.data.book.BookImporter
import orilumn.reader.data.book.BookRepository
import orilumn.reader.data.epub.readEpubFingerprint
import orilumn.reader.data.font.FontFace
import orilumn.reader.data.font.FontRepository
import orilumn.reader.io.Logger
import orilumn.reader.ui.filemanager.CoverLoader
import orilumn.reader.ui.filemanager.FileExportOutcome
import orilumn.reader.ui.filemanager.FileImportOutcome
import orilumn.reader.ui.filemanager.FileManagerCopy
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
import java.io.File

/**
 * Android 文件管理器宿主（平台壳）：目录枚举、导入/导出与上次目录记忆。
 *
 * 数据仍走既有书库/字体管线（[BookImporter]/[FontRepository]），不产生第二套事实来源；
 * 调用方须先在入口处取得存储访问权限，未取得时不得打开文件管理器。
 */
class AndroidFileManagerHost(
    private val context: Context,
    private val repository: BookRepository,
    private val importer: BookImporter,
    private val fontRepository: FontRepository,
    private val prefs: SharedPreferences,
    private val requestAccess: (onResult: (Boolean) -> Unit) -> Unit,
) : FileManagerHost {

    /** 图标模式封面缓存：一次目录浏览里同一文件只解析一次，避免反复读整本 EPUB。 */
    /** 图标模式的封面：缩略图 + 限流 + 失败也记账，见 [CoverLoader]。 */
    private val coverLoader = CoverLoader()

    override suspend fun roots(): List<FsEntry> = withContext(Dispatchers.IO) {
        // 只列系统存储根：应用私有书库/字库/缓存不是读者要浏览的文件系统，
        // 它们既不能作为导入来源，也没有必要占一排入口。
        if (!context.hasAllFilesAccess()) return@withContext emptyList()
        Environment.getExternalStorageDirectory()?.takeIf { it.isDirectory }?.let {
            listOf(FsEntry(FileManagerCopy.INTERNAL_STORAGE, it.absolutePath, true))
        }.orEmpty()
    }

    override fun displayName(path: String): String {
        val storage = Environment.getExternalStorageDirectory()?.absolutePath
        return if (storage != null && path == storage) FileManagerCopy.INTERNAL_STORAGE else leafName(path)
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
        prefs.getString(keyOf(mode), null)?.takeIf { it.isNotBlank() }

    override fun saveLastDirectory(mode: FileManagerMode, path: String) {
        prefs.edit().putString(keyOf(mode), path).apply()
    }

    override fun transferTempDir(): String =
        File(context.cacheDir, "file_transfer").apply { mkdirs() }.absolutePath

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
                // 可变清单：替换掉一本旧书或新导入一本后立即同步，避免同批里同书名的两份文件
                // 各自重复/覆盖一次；这也是「默认查重、明确要求更新才覆盖」的落点。
                val existing = repository.allBooks().toMutableList()
                paths.forEachIndexed { index, path ->
                    onProgress(index + 1, paths.size)
                    val scanned = importer.scanPath(path)
                    val matches = scanned?.let { book ->
                        existing.filter { it.sameBookAs(book.title, book.author) }
                    }.orEmpty()
                    val replace = path in replacePaths && matches.isNotEmpty()
                    if (matches.isNotEmpty() && !replace) {
                        duplicates++
                    } else {
                        // 先导入新副本，成功后再删旧记录 + 书文件 + 封面：新文件损坏时书库版本还在。
                        val result = importer.importPath(path)
                        if (result.isSuccess) {
                            if (replace) {
                                matches.forEach { old ->
                                    runCatching { File(old.filePath).delete() }
                                    old.coverPath?.let { runCatching { File(it).delete() } }
                                    repository.removeBook(old)
                                    existing.remove(old)
                                }
                            }
                            imported++
                            result.getOrNull()?.let { id ->
                                repository.getBook(id)?.let(existing::add)
                            }
                        } else {
                            failed++
                        }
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

    override suspend fun inspectImport(
        kind: FileManagerKind,
        paths: List<String>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): ImportInspection = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        if (kind != FileManagerKind.Book) {
            return@withContext ImportInspection(fresh = paths.map { ImportCandidate(it, leafName(it)) })
        }
        val books = repository.allBooks()
        val libraryVersions = HashMap<Long, Long?>()
        val newer = mutableListOf<ImportCandidate>()
        val older = mutableListOf<ImportCandidate>()
        val fresh = mutableListOf<ImportCandidate>()
        paths.forEachIndexed { index, path ->
            onProgress(index + 1, paths.size)
            val fingerprint = runCatching { readEpubFingerprint(path) }.getOrNull()
            if (fingerprint == null) {
                // 解不开的文件后面导入会失败，这里不伪装成书库里的某一本。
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
        val sources = sources(request)
        if (sources.isEmpty()) return@withContext FileExportOutcome(note = "没有找到要导出的内容")
        // 同一批里书名/文件名可能重名：这些目标也要先问一次，读者确认后才让后一个覆盖前一个。
        val duplicateNames = duplicateExportNames(sources.map { it.fileName })
        val total = sources.size * destinationDirs.size
        var done = 0
        var written = 0
        var overwritten = 0
        var failed = 0
        val conflicts = linkedSetOf<String>()

        // 先统一检查同名目标（含源文件本身）：有冲突就一个都不写，等用户确认覆盖后整体重试。
        if (!overwrite) {
            for (dir in destinationDirs) {
                for (src in sources) {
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
            for (src in sources) {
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

    override fun needsAllFilesAccess(): Boolean = !context.hasAllFilesAccess()

    override fun requestAllFilesAccess(onResult: (Boolean) -> Unit) = requestAccess(onResult)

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
