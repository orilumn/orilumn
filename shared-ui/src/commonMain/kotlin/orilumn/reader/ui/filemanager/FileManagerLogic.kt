package orilumn.reader.ui.filemanager

/** 目录项排序：目录在前，名称不区分大小写（统一三端顺序）。 */
fun sortFsEntries(entries: List<FsEntry>): List<FsEntry> =
    entries.sortedWith(
        compareByDescending<FsEntry> { it.isDirectory }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
    )

/** 默认隐藏项始终不参与浏览与递归扫描。 */
fun visibleFsEntries(entries: List<FsEntry>): List<FsEntry> = entries.filterNot { it.isHidden }

/** 目录浏览只显示目录与本次调用支持的文件，不支持的文件不占一行。 */
fun displayFsEntries(
    entries: List<FsEntry>,
    kind: FileManagerKind,
    includeArchives: Boolean = false,
): List<FsEntry> =
    visibleFsEntries(entries).filter {
        it.isDirectory || if (includeArchives) isImportableFile(it.name, kind) else isSupportedFile(it.name, kind)
    }

/**
 * 目录子树里全部受支持的文件清单（同一目录只遍历一次）。
 *
 * 列目录时就把每个可见目录（含其子目录）的清单算好并记进 [cache]：读者勾选目录时左下角能
 * 立刻报出里面有几本书，进入子目录后各级目录的半选/全选也能直接推导，不用再等一次扫描；
 * 导入也直接取这份清单，整棵树只走一遍。
 */
suspend fun folderFilesOf(
    directory: String,
    kind: FileManagerKind,
    listDirectory: suspend (String) -> List<FsEntry>,
    cache: MutableMap<String, List<String>> = mutableMapOf(),
): List<String> {
    cache[directory]?.let { return it }
    val files = scanFoldersForImport(listOf(directory), kind, listDirectory, cache)
    cache[directory] = files
    return files
}

/** 导入模式：只留下受支持的文件，以及子树中确有受支持文件的目录。 */
suspend fun importableFsEntries(
    entries: List<FsEntry>,
    kind: FileManagerKind,
    cache: MutableMap<String, List<String>> = mutableMapOf(),
    listDirectory: suspend (String) -> List<FsEntry>,
): List<FsEntry> {
    val out = mutableListOf<FsEntry>()
    for (entry in displayFsEntries(entries, kind, includeArchives = true)) {
        if (!entry.isDirectory || folderFilesOf(entry.path, kind, listDirectory, cache).isNotEmpty()) out += entry
    }
    return out
}

/**
 * 桌面导入：目录能不能直接勾选，只列一层就能定。
 *
 * 可见子目录一个都没有的目录，勾选它就是导入它自己这一层的文件，不涉及子树，返回这批文件；
 * 有子目录的目录返回 null —— 勾它等于隐式递归整棵子树，桌面上不提供这种勾选，改为进入下一级。
 * 判定结果记进 [cache]，勾选、计数与导入共用这一份，不再重复列目录。隐藏项不显示也不导入，
 * 因此隐藏子目录不算「有子目录」。
 */
suspend fun selectableFolderFilesOrNull(
    directory: String,
    kind: FileManagerKind,
    listDirectory: suspend (String) -> List<FsEntry>,
    cache: MutableMap<String, List<String>> = mutableMapOf(),
): List<String>? {
    cache[directory]?.let { return it }
    val children = visibleFsEntries(listDirectory(directory))
    if (children.any { it.isDirectory }) return null
    val files = children.filter { !it.isDirectory && isImportableFile(it.name, kind) }.map { it.path }
    cache[directory] = files
    return files
}

/**
 * 选中项展开后的书籍/字体数量：每个文件算一个，目录按 [cache] 里子树中的文件数计。
 * 只选了文件时不碰文件系统，直接就是选中项个数。
 */
fun countSelectedFiles(
    selected: Set<String>,
    entries: List<FsEntry>,
    cache: Map<String, List<String>>,
): Int {
    if (selected.isEmpty()) return 0
    // 先建一次「本页哪些路径是目录」的集合：原先对每个选中项都 `entries.firstOrNull`，
    // 全选时是 O(选中数 × 条目数)，大目录里点一下要扫几十万次。
    val directories = entries.asSequence()
        .filter { it.isDirectory }
        .mapTo(HashSet()) { it.path }
    return selected.sumOf { path ->
        if (path in directories) cache[path]?.size ?: 0 else 1
    }
}

/**
 * 一项的勾选状态：目录子树里只选了一部分文件时是 [Partial]，选框画成灰色。
 *
 * 目录不单独记「选中」，一律按它子树里的文件算：这样进入选中目录的子目录、返回上一级看到
 * 父目录半选，都是同一份事实推导出来的，不会出现父子各记一套状态互相打架。
 */
enum class SelectState { None, Partial, All }

/**
 * 切换一项的勾选：文件只动自己；目录一次带上（或去掉）它子树里的全部文件。
 * [subtreeFiles] 是列目录时已经算好的清单，这里不再遍历文件系统。
 */
fun toggleSelection(selected: Set<String>, entry: FsEntry, subtreeFiles: List<String>): Set<String> {
    if (!entry.isDirectory) {
        return if (entry.path in selected) selected - entry.path else selected + entry.path
    }
    if (subtreeFiles.isEmpty()) return selected
    val files = subtreeFiles.toSet()
    return if (files.all { it in selected }) selected - files else selected + files
}

/** 一项该显示成什么状态：文件看自己，目录看子树里已选文件数（全选/半选/未选）。 */
fun selectStateOf(selected: Set<String>, entry: FsEntry, subtreeFiles: List<String>): SelectState {
    if (!entry.isDirectory) return if (entry.path in selected) SelectState.All else SelectState.None
    if (subtreeFiles.isEmpty()) return SelectState.None
    val picked = subtreeFiles.count { it in selected }
    return when (picked) {
        0 -> SelectState.None
        subtreeFiles.size -> SelectState.All
        else -> SelectState.Partial
    }
}

/** 当前列出的全部可导入文件：文件用自己的路径，目录按列目录时缓存的子树清单展开。 */
fun visibleFilePaths(entries: List<FsEntry>, folderFiles: Map<String, List<String>>): Set<String> =
    entries.flatMap { entry ->
        if (entry.isDirectory) folderFiles[entry.path].orEmpty() else listOf(entry.path)
    }.toSet()

/** 全选当前目录：补上本页列出的内容，其它目录里已选的文件不动。 */
fun selectAllVisible(
    selected: Set<String>,
    entries: List<FsEntry>,
    folderFiles: Map<String, List<String>>,
): Set<String> = selected + visibleFilePaths(entries, folderFiles)

/**
 * 反选当前目录：逐个切换本页列出的文件，目录里的清单也一起切；其它目录里已选的文件保留。
 */
fun invertVisibleSelection(
    selected: Set<String>,
    entries: List<FsEntry>,
    folderFiles: Map<String, List<String>>,
): Set<String> {
    val next = selected.toMutableSet()
    for (path in visibleFilePaths(entries, folderFiles)) {
        if (!next.add(path)) next.remove(path)
    }
    return next
}

/** 扩展名是否属于本次调用锁定的类型。 */
fun isSupportedFile(name: String, kind: FileManagerKind): Boolean {
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext.isNotEmpty() && ext in kind.extensions
}

/** 导入时可接受的文件：本类型扩展名，或可解包的压缩包扩展名（如书库 ZIP）。 */
fun isImportableFile(name: String, kind: FileManagerKind): Boolean {
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext.isNotEmpty() && (ext in kind.extensions || ext in kind.archiveExtensions)
}

/**
 * 导入模式下所有显示出来的条目都能勾选；导出模式下没有勾选框。
 * 书/字体文件在导出模式只是展示，既不勾选也不可点击。
 */
fun isSelectable(entry: FsEntry, request: FileManagerRequest): Boolean =
    request.mode == FileManagerMode.Import && !entry.isHidden &&
        (entry.isDirectory || isImportableFile(entry.name, request.kind))

/**
 * 导入：选中的文件直接用，选中的目录取 [cache] 里已扫好的清单（没有才递归收集），
 * 不设数量或体积上限。
 */
suspend fun collectImportFiles(
    selected: List<String>,
    entries: List<FsEntry>,
    kind: FileManagerKind,
    cache: MutableMap<String, List<String>> = mutableMapOf(),
    listDirectory: suspend (String) -> List<FsEntry>,
): List<String> = collectImportFiles(selected, entries, kind, cache, { _, _ -> }, listDirectory)

/** 带进度的导入清单整理：逐个处理已选条目，再逐个取目录清单。 */
suspend fun collectImportFiles(
    selected: List<String>,
    entries: List<FsEntry>,
    kind: FileManagerKind,
    cache: MutableMap<String, List<String>> = mutableMapOf(),
    onProgress: (done: Int, total: Int) -> Unit,
    listDirectory: suspend (String) -> List<FsEntry>,
): List<String> {
    val out = mutableListOf<String>()
    val directories = mutableListOf<String>()
    val totalSteps = selected.size + selected.count { path ->
        entries.firstOrNull { it.path == path }?.isDirectory == true
    }
    var done = 0
    onProgress(0, totalSteps)
    for (path in selected) {
        val entry = entries.firstOrNull { it.path == path }
        when {
            entry == null || !entry.isDirectory -> out += path
            else -> directories += path
        }
        done++
        onProgress(done, totalSteps)
    }
    for (dir in directories) {
        out += folderFilesOf(dir, kind, listDirectory, cache)
        done++
        onProgress(done, totalSteps)
    }
    // 同一路径被文件和目录同时选到时只导入一次。
    return out.distinct()
}

/**
 * 递归收集目录里全部受支持的文件，其他文件静默忽略；传了 [cache] 时顺手记下每层子目录的清单，
 * 让进入子目录后的目录标记也能按同一份事实推导。
 */
suspend fun scanFoldersForImport(
    directories: List<String>,
    kind: FileManagerKind,
    listDirectory: suspend (String) -> List<FsEntry>,
    cache: MutableMap<String, List<String>>? = null,
): List<String> {
    val out = mutableListOf<String>()
    val visited = mutableSetOf<String>()

    suspend fun walk(dir: String): List<String> {
        if (!visited.add(dir)) return cache?.get(dir).orEmpty()
        cache?.get(dir)?.let { return it }
        val files = mutableListOf<String>()
        for (entry in sortFsEntries(visibleFsEntries(listDirectory(dir)))) {
            if (entry.isDirectory) {
                files += walk(entry.path)
            } else if (isImportableFile(entry.name, kind)) {
                files += entry.path
            }
        }
        cache?.put(dir, files)
        return files
    }

    directories.forEach { out += walk(it) }
    return out
}

/** 路径末段（面包屑末项 / 根目录名）。 */
fun leafName(path: String): String {
    val trimmed = path.trimEnd('/', '\\')
    val cut = trimmed.lastIndexOfAny(charArrayOf('/', '\\'))
    return if (cut < 0) trimmed else trimmed.substring(cut + 1).ifEmpty { trimmed }
}

/** 路径是否位于给定平台根之下（用于忽略已不在根列表里的旧「上次目录」）。 */
fun isUnderAnyRoot(path: String, roots: List<FsEntry>): Boolean = roots.any { root ->
    val base = root.path.trimEnd('/', '\\')
    path == root.path || path.startsWith("$base/") || path.startsWith("$base\\")
}

/** 文件名清洗：去掉路径分隔符与 Windows 非法字符（导出/集合共用）。 */
private fun cleanFileNamePart(raw: String): String =
    raw.map { ch ->
        if (ch in "\\/:*?\"<>|" || ch.code < 0x20) '_' else ch
    }.joinToString("").trim().trimEnd('.')

/** 导出文件名清洗：保留原扩展名（不在该类型允许集内就补默认扩展）。 */
fun sanitizeExportFileName(raw: String, kind: FileManagerKind): String {
    val cleaned = cleanFileNamePart(raw).ifBlank { kind.label }
    val ext = cleaned.substringAfterLast('.', "").lowercase()
    return if (ext in kind.extensions) cleaned else "$cleaned.${kind.extensions.first()}"
}

/**
 * 同一批导出里重复的目标文件名（统一小写返回，便于不区分大小写判重）。
 * 这类重名也要先走覆盖确认，由读者决定是否让后一个源覆盖前一个，不自动改名。
 */
fun duplicateExportNames(names: List<String>): Set<String> =
    names.groupingBy { it.lowercase() }.eachCount().filterValues { it > 1 }.keys

/** 导入结果一句话（Snackbar 用）。 */
fun importSummary(outcome: FileImportOutcome, kind: FileManagerKind = FileManagerKind.Book): String {
    val parts = mutableListOf<String>()
    if (outcome.imported > 0) parts += FileManagerCopy.imported(outcome.imported, kind)
    if (outcome.imported == 0 && outcome.duplicates > 0) parts += FileManagerCopy.duplicates(outcome.duplicates)
    if (outcome.failed > 0) parts += FileManagerCopy.importFailed(outcome.failed)
    val base = parts.joinToString("，").ifEmpty { FileManagerCopy.NOTHING_IMPORTED }
    return outcome.note?.takeIf { it.isNotBlank() }?.let { "$base（$it）" } ?: base
}

/** 导出结果一句话（Snackbar 用）。 */
fun exportSummary(outcome: FileExportOutcome, kind: FileManagerKind = FileManagerKind.Book): String {
    val parts = mutableListOf<String>()
    if (outcome.written + outcome.overwritten > 0) {
        parts += FileManagerCopy.exported(outcome.written + outcome.overwritten, kind)
    }
    if (outcome.failed > 0) parts += FileManagerCopy.exportFailed(outcome.failed, kind)
    val base = parts.joinToString("，").ifEmpty { FileManagerCopy.NOTHING_EXPORTED }
    return outcome.note?.takeIf { it.isNotBlank() }?.let { "$base（$it）" } ?: base
}

/** 界面里给动作按钮的文案。 */
fun actionLabel(request: FileManagerRequest): String = when (request.mode) {
    FileManagerMode.Import -> FileManagerCopy.IMPORT
    FileManagerMode.Export -> FileManagerCopy.EXPORT
}

/**
 * 所选文件相对书库副本的版本结论。
 * 任一方没有版本时间、或两者相同，都按「不比书库新」处理：宁可少覆盖，也不静默拿旧内容换掉书库版本。
 */
fun classifyImportVersion(selectedVersionAtMillis: Long?, libraryVersionAtMillis: Long?): ImportFreshness =
    if (selectedVersionAtMillis != null && libraryVersionAtMillis != null &&
        selectedVersionAtMillis > libraryVersionAtMillis
    ) {
        ImportFreshness.Newer
    } else {
        ImportFreshness.Older
    }
