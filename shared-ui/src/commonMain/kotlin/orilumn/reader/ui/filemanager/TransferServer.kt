package orilumn.reader.ui.filemanager

import orilumn.reader.net.FileTransferServer
import orilumn.reader.net.TransferFile
import orilumn.reader.net.TransferImportResult
import orilumn.reader.net.TransferInspectItem
import orilumn.reader.net.TransferItem
import orilumn.reader.net.TransferKind
import orilumn.reader.net.TransferScope
import orilumn.reader.net.TransferTag

/**
 * 用文件管理器宿主组装局域网传输服务。
 *
 * 应用内的“远程管理”页与常驻的网络服务共用这一份回调装配：书库列表、封面、暂存上传、
 * 导入前对照都走同一套宿主能力，不在两处各写一遍。
 *
 * @param onImported 浏览器确认导入后回调本次成功导入的数量。
 * @param onNote 导入结果的文字说明（失败/跳过的原因），由调用方决定显示位置。
 */
fun FileManagerHost.createTransferServer(
    kind: FileManagerKind,
    includeNotes: Boolean = false,
    includeBookSettings: Boolean = false,
    includeBookmarks: Boolean = false,
    includeRevisions: Boolean = false,
    bakeRevisions: Boolean = false,
    onImported: (Int) -> Unit = {},
    onNote: (String) -> Unit = {},
): FileTransferServer = createTransferServer(
    kinds = listOf(kind),
    includeNotes = includeNotes,
    includeBookSettings = includeBookSettings,
    includeBookmarks = includeBookmarks,
    includeRevisions = includeRevisions,
    bakeRevisions = bakeRevisions,
    onImported = { _, count -> onImported(count) },
    onNote = { _, note -> onNote(note) },
)

/**
 * 同一服务挂多类内容（网络服务：书库 + 字体），页面顶部提供切换。
 * 每一类仍各自走该类型的宿主能力，不产生第二套事实来源。
 */
fun FileManagerHost.createTransferServer(
    kinds: List<FileManagerKind>,
    includeNotes: Boolean = false,
    includeBookSettings: Boolean = false,
    includeBookmarks: Boolean = false,
    includeRevisions: Boolean = false,
    bakeRevisions: Boolean = false,
    requestFor: ((FileManagerKind) -> FileManagerRequest)? = null,
    onImported: (FileManagerKind, Int) -> Unit = { _, _ -> },
    onNote: (FileManagerKind, String) -> Unit = { _, _ -> },
): FileTransferServer {
    val scopes = kinds.distinct().map { kind ->
        fun currentRequest(): FileManagerRequest =
            requestFor?.invoke(kind) ?: FileManagerRequest(
                FileManagerMode.Export,
                kind,
                includeNotes = includeNotes,
                includeBookSettings = includeBookSettings,
                includeBookmarks = includeBookmarks,
                includeRevisions = includeRevisions,
                bakeRevisions = bakeRevisions,
            )
        TransferScope(
            kind = TransferKind(
                id = kind.name.lowercase(),
                // 书库页标题沿用读者熟悉的“书库”，字体页直接叫“字体”。
                label = if (kind == FileManagerKind.Book) "书库" else kind.label,
                extensions = kind.extensions,
                archiveExtensions = if (kind == FileManagerKind.Book) setOf("zip") else emptySet(),
                uploadEnabled = true,
                categories = kind == FileManagerKind.Book,
                itemUnit = if (kind == FileManagerKind.Book) "本" else "个",
                // 字体没有封面图，固定单列：字体名后面跟字重。
                listOnly = kind == FileManagerKind.Font,
                // 书库按选中项批量下载；字体页不提供下载。
                batchDownload = kind == FileManagerKind.Book,
                // 书库和字体页都支持按选中项批量删除。
                deletable = true,
            ),
            listDownloads = {
                libraryItems(kind)
                    .filter { it.downloadable }
                    .map { TransferFile(it.id, it.fileName, it.sizeBytes) }
            },
            readDownload = { id -> sourcePath(currentRequest(), id) },
            prepareDownload = { id, onProgress -> prepareSource(currentRequest(), id, onProgress) },
            streamDownload = { id, emit, onProgress -> streamSource(currentRequest(), id, emit, onProgress) },
            listLibrary = {
                libraryItems(kind).map {
                    TransferItem(
                        id = it.id,
                        name = it.fileName,
                        sizeBytes = it.sizeBytes,
                        detail = it.detail,
                        hasCover = it.hasCover,
                        tagIds = it.tagIds,
                        addedAt = it.addedAt,
                        readTime = it.readTime,
                        downloadable = it.downloadable,
                    )
                }
            },
            listTags = {
                libraryTags(kind).map { (id, name) -> TransferTag(id, name) }
            },
            readCover = { id -> coverForSource(currentRequest(), id) },
            inspectUploads = { paths, onProgress ->
                val inspection = inspectImport(kind, paths, onProgress)
                // 派生版不单独进确认清单（与本地确认框一致），随全部上传文件导入且不进 replacePaths。
                (inspection.newer.map { it to "newer" } + inspection.older.map { it to "older" } + inspection.fresh.map { it to "fresh" })
                    .map { (c, freshness) ->
                        TransferInspectItem(c.path, c.title, c.author, freshness, c.versionAtMillis, c.libraryVersionAtMillis)
                    }
            },
            importUploads = { paths, replacePaths, onProgress ->
                val outcome = importPaths(kind, paths, replacePaths.toSet(), onProgress)
                if (outcome.imported > 0) onImported(kind, outcome.imported)
                onNote(kind, importSummary(outcome, kind))
                TransferImportResult(outcome.imported, outcome.failed, outcome.duplicates, outcome.skipped, outcome.note)
            },
            discardUploads = { paths -> paths.forEach { runCatching { deleteTempUpload(it) } } },
            deleteItem = { id -> deleteLibraryItem(kind, id) },
        )
    }
    return FileTransferServer(
        uploadDirPath = transferTempDir(),
        title = FileManagerCopy.REMOTE_MANAGE,
        scopes = scopes,
    )
}
