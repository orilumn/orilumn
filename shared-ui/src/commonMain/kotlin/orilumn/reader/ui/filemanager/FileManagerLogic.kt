package orilumn.reader.ui.filemanager

/** 文件夹批量导入的硬上限（方案 §12）：最多 200 个文件、合计 512 MiB。 */
const val MAX_FOLDER_IMPORT_FILES = 200
const val MAX_FOLDER_IMPORT_BYTES = 512L * 1024 * 1024

/** 一次文件夹展开的结果：受支持的文件 + 被跳过的数量。 */
data class FolderScan(
    val files: List<String>,
    val skipped: Int,
    val truncated: Boolean = false,
)

/** 目录项排序：目录在前，名称不区分大小写（统一三端顺序）。 */
fun sortFsEntries(entries: List<FsEntry>): List<FsEntry> =
    entries.sortedWith(
        compareByDescending<FsEntry> { it.isDirectory }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
    )

/** 扩展名是否属于本次调用锁定的类型。 */
fun isSupportedFile(name: String, kind: FileManagerKind): Boolean {
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext.isNotEmpty() && ext in kind.extensions
}

/**
 * 当前模式下这一行能不能被勾选：文件模式只勾本次类型支持的文件，文件夹模式只勾目录。
 * 其他文件仍然显示（目录浏览需要上下文），只是不可勾选。
 */
fun isSelectable(entry: FsEntry, folderMode: Boolean, kind: FileManagerKind): Boolean =
    if (folderMode) entry.isDirectory else !entry.isDirectory && isSupportedFile(entry.name, kind)

/**
 * 文件夹模式导入：递归收集目录里受支持的文件（静默跳过其他文件）。
 * 超过 [maxFiles] 或 [maxBytes] 即停止并标记 [FolderScan.truncated]。
 */
suspend fun scanFoldersForImport(
    directories: List<String>,
    kind: FileManagerKind,
    listDirectory: suspend (String) -> List<FsEntry>,
    maxFiles: Int = MAX_FOLDER_IMPORT_FILES,
    maxBytes: Long = MAX_FOLDER_IMPORT_BYTES,
): FolderScan {
    val out = mutableListOf<String>()
    var skipped = 0
    var bytes = 0L
    var truncated = false

    suspend fun walk(dir: String) {
        if (truncated) return
        for (entry in sortFsEntries(listDirectory(dir))) {
            if (truncated) return
            if (entry.isDirectory) {
                walk(entry.path)
                continue
            }
            if (!isSupportedFile(entry.name, kind)) {
                skipped++
                continue
            }
            val size = entry.sizeBytes ?: 0L
            if (out.size >= maxFiles || bytes + size > maxBytes) {
                truncated = true
                return
            }
            out += entry.path
            bytes += size
        }
    }

    directories.forEach { walk(it) }
    return FolderScan(out, skipped, truncated)
}

/** 文件模式导入：只保留受支持扩展名，其余静默跳过。 */
fun filterImportFiles(paths: List<String>, kind: FileManagerKind): FolderScan {
    val files = paths.filter { isSupportedFile(it, kind) }
    return FolderScan(files, paths.size - files.size)
}

/** 最近一次选中的目录：文件模式取父目录，文件夹模式取选中的目录本身。 */
fun rememberedDirectory(selected: List<String>, folderMode: Boolean, current: String): String {
    val first = selected.firstOrNull() ?: return current
    return if (folderMode) first else parentPath(first)
}

/** 跨平台父路径（只用于「成功后备忘目录」，界面导航另有路径栈）。 */
fun parentPath(path: String): String {
    val trimmed = path.trimEnd('/', '\\')
    val cut = trimmed.lastIndexOfAny(charArrayOf('/', '\\'))
    if (cut < 0) return trimmed
    val parent = trimmed.take(cut)
    return when {
        parent.isEmpty() -> "/"
        parent.length == 2 && parent[1] == ':' -> "$parent/"
        else -> parent
    }
}

/** 路径末段（面包屑末项 / 根目录名）。 */
fun leafName(path: String): String {
    val trimmed = path.trimEnd('/', '\\')
    val cut = trimmed.lastIndexOfAny(charArrayOf('/', '\\'))
    return if (cut < 0) trimmed else trimmed.substring(cut + 1).ifEmpty { trimmed }
}

/** 导出文件名清洗：去掉路径分隔符与 Windows 非法字符，保留原扩展名。 */
fun sanitizeExportFileName(raw: String, kind: FileManagerKind): String {
    val cleaned = raw.map { ch ->
        if (ch in "\\/:*?\"<>|" || ch.code < 0x20) '_' else ch
    }.joinToString("").trim().trimEnd('.').ifBlank { kind.label }
    val ext = cleaned.substringAfterLast('.', "").lowercase()
    return if (ext in kind.extensions) cleaned else "$cleaned.${kind.extensions.first()}"
}

/**
 * 同一批导出里的重名文件自动加序号（`书名 (2).epub`），避免后写的覆盖先写的。
 * 按不区分大小写判重，兼容 Windows/macOS 的文件系统。
 */
fun uniqueExportNames(names: List<String>): List<String> {
    val used = hashSetOf<String>()
    return names.map { raw ->
        if (used.add(raw.lowercase())) return@map raw
        val dot = raw.lastIndexOf('.')
        val stem = if (dot > 0) raw.substring(0, dot) else raw
        val ext = if (dot > 0) raw.substring(dot) else ""
        var n = 2
        var candidate: String
        do {
            candidate = "$stem ($n)$ext"
            n++
        } while (!used.add(candidate.lowercase()))
        candidate
    }
}

/** 导入结果一句话（Snackbar 用）。 */
fun importSummary(outcome: FileImportOutcome): String {
    val parts = mutableListOf<String>()
    if (outcome.imported > 0) parts += "导入 ${outcome.imported} 个"
    if (outcome.duplicates > 0) parts += "跳过重复 ${outcome.duplicates} 个"
    if (outcome.skipped > 0) parts += "忽略不支持 ${outcome.skipped} 个"
    if (outcome.failed > 0) parts += "失败 ${outcome.failed} 个"
    val base = parts.joinToString("，").ifEmpty { "没有可导入的文件" }
    return outcome.note?.takeIf { it.isNotBlank() }?.let { "$base（$it）" } ?: base
}

/** 导出结果一句话（Snackbar 用）。 */
fun exportSummary(outcome: FileExportOutcome): String {
    val parts = mutableListOf<String>()
    if (outcome.written + outcome.overwritten > 0) parts += "导出 ${outcome.written + outcome.overwritten} 个"
    if (outcome.failed > 0) parts += "失败 ${outcome.failed} 个"
    val base = parts.joinToString("，").ifEmpty { "没有写入文件" }
    return outcome.note?.takeIf { it.isNotBlank() }?.let { "$base（$it）" } ?: base
}

/** 界面里给动作按钮的文案。 */
fun actionLabel(request: FileManagerRequest, folderMode: Boolean, count: Int): String = when {
    request.mode == FileManagerMode.Import && folderMode -> "导入所选文件夹（$count）"
    request.mode == FileManagerMode.Import -> "导入所选（$count）"
    folderMode -> "导出到所选目录（$count）"
    else -> "导出到此处"
}

/** 导出文件模式只能处理单个源；多选书籍/字体时提示改用文件夹模式。 */
fun exportFileModeBlocked(request: FileManagerRequest): Boolean =
    request.mode == FileManagerMode.Export && request.sourceIds.size > 1
