package orilumn.reader.ui.filemanager

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items as listItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.backhandler.BackHandler
import kotlinx.coroutines.launch
import orilumn.reader.net.FileTransferServer
import orilumn.reader.net.TransferFile
import orilumn.reader.net.TransferInspectItem
import orilumn.reader.net.TransferImportResult
import orilumn.reader.net.TransferItem
import orilumn.reader.net.TransferTag
import orilumn.reader.ui.icons.AppIcons
import orilumn.reader.ui.panel.BottomBarToolItem
import orilumn.reader.ui.panel.PanelHLine
import orilumn.reader.ui.reader.BackChip
import orilumn.reader.ui.reader.PageTab
import orilumn.reader.ui.reader.Palette
import orilumn.reader.ui.reader.readerPanelPalette
import orilumn.reader.ui.shelf.ShelfIcons
import orilumn.reader.ui.theme.AppDialogMaxWidth
import orilumn.reader.ui.theme.AppPalette
import orilumn.reader.ui.theme.appPalette


/** 导入前确认对话框的状态：本轮要导入的文件 + 与书库的对照结果。 */
private data class ImportPromptState(
    val files: List<String>,
    val inspection: ImportInspection,
)

/**
 * 应用内文件管理器（用户层·共享 UI）。
 *
 * 一次调用只做一件事：[request] 锁定的方向与类型在页面内不可切换；本页只负责
 * 目录浏览、导入多选与上次目录，导入/导出与持久化交给 [FileManagerHost]。
 * 导入只显示本次类型相关的文件与含相关内容的目录；导出只显示目录和可导出文件，目录直接作目标。
 * 调用方须先确认宿主权限已经取得，未取得时不得进入本页面。
 */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
@Composable
fun FileManagerScreen(
    request: FileManagerRequest,
    host: FileManagerHost,
    onClose: (resultMessage: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = appPalette()
    // 开关与页签直接复用阅读设置面板的外观，避免文件管理器自成一套样式。
    val panel = readerPanelPalette(p.dark)
    val scope = rememberCoroutineScope()
    val blocker = remember { MutableInteractionSource() }
    var stack by remember { mutableStateOf<List<String>>(emptyList()) }
    var entries by remember { mutableStateOf<List<FsEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busy by remember { mutableStateOf(false) }
    var progressText by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var overwriteConflicts by remember { mutableStateOf<List<String>>(emptyList()) }
    var importPrompt by remember { mutableStateOf<ImportPromptState?>(null) }
    // 目录的文件清单：勾选目录后左下角立刻能报出里面有多少本书，导入也直接取这份清单，不重复遍历。
    // 手机/平板是整棵子树；桌面只有「没有子目录」的目录会有清单（就是它这一层），见下面列目录处的说明。
    var folderFiles by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    // 桌面导入：当前页里能勾选的目录（没有可见子目录、且这一层确有可导入文件）。
    var tickableFolders by remember { mutableStateOf<Set<String>>(emptySet()) }
    // 桌面导入：已经确认含子目录的目录，返回上一级时不再重复列一遍。
    var branchFolders by remember { mutableStateOf<Set<String>>(emptySet()) }
    var initialized by remember { mutableStateOf(false) }
    var roots by remember { mutableStateOf<List<FsEntry>>(emptyList()) }
    var iconView by remember { mutableStateOf(true) }

    // 首次进入：该方向有上次目录且仍在系统根下就直达；只有一个系统根时直接进入它的内容，
    // 否则停在平台根列表。应用私有目录不再作为根，也不会从旧「上次目录」恢复进来。
    LaunchedEffect(Unit) {
        val loadedRoots = host.roots()
        roots = loadedRoots
        val last = host.loadLastDirectory(request.mode)
        stack = when {
            last != null && isUnderAnyRoot(last, loadedRoots) && host.isAccessibleDirectory(last) ->
                listOf(last)
            loadedRoots.size == 1 -> listOf(loadedRoots.single().path)
            else -> emptyList()
        }
        initialized = true
    }

    LaunchedEffect(request, stack, initialized) {
        if (!initialized) return@LaunchedEffect
        loading = true
        val listed = sortFsEntries(
            if (stack.isEmpty()) host.roots() else host.listDirectory(stack.last()),
        )
        val shown = displayFsEntries(listed, request.kind)
        entries = when {
            // 导出时所有目录都保留，文件只留本次类型，作为可导出内容展示。
            request.mode == FileManagerMode.Export -> shown
            // 导入（手机/平板）：目录只有子树里确有本次类型的文件才出现，能显示的就一定能导入；
            // 顺带把每个目录里的文件清单算好，左下角计数与导入都用这份结果。
            host.importFiltersDirectories -> {
                val cache = folderFiles.toMutableMap()
                val visible = importableFsEntries(listed, request.kind, cache) {
                    host.listDirectory(it)
                }
                folderFiles = cache
                visible
            }
            // 导入（桌面）：目录不过滤，但只有「没有可见子目录」的目录能勾选——勾它只导入这一层，
            // 不涉及递归，判定也只列一层；有子目录的目录不画勾选标记，只负责进入下一级。
            else -> {
                val cache = folderFiles.toMutableMap()
                val tickable = mutableSetOf<String>()
                val branch = branchFolders.toMutableSet()
                for (entry in shown) {
                    if (!entry.isDirectory) continue
                    val known = cache[entry.path]
                    when {
                        known != null -> if (known.isNotEmpty()) tickable += entry.path
                        entry.path in branch -> Unit
                        else -> {
                            val files = selectableFolderFilesOrNull(
                                entry.path,
                                request.kind,
                                listDirectory = { host.listDirectory(it) },
                                cache = cache,
                            )
                            if (files == null) branch += entry.path else if (files.isNotEmpty()) tickable += entry.path
                        }
                    }
                }
                folderFiles = cache
                tickableFolders = tickable
                branchFolders = branch
                shown
            }
        }
        loading = false
    }

    fun navigateTo(dir: String) {
        stack = stack + dir
        message = null
    }

    fun goUp() {
        val current = stack.lastOrNull() ?: return
        if (stack.size > 1) {
            stack = stack.dropLast(1)
        } else {
            val parent = parentDirectoryPath(current)
            stack = if (parent != null && isUnderAnyRoot(parent, roots)) listOf(parent) else emptyList()
        }
        message = null
    }

    fun toggle(entry: FsEntry) {
        val subtree = if (entry.isDirectory) folderFiles[entry.path].orEmpty() else emptyList()
        selected = toggleSelection(selected, entry, subtree)
    }

    fun selectAllCurrent() {
        if (request.mode == FileManagerMode.Import) {
            selected = selectAllVisible(selected, entries, folderFiles)
        }
    }

    fun invertCurrent() {
        if (request.mode == FileManagerMode.Import) {
            selected = invertVisibleSelection(selected, entries, folderFiles)
        }
    }

    fun rememberDir(directory: String) {
        host.saveLastDirectory(request.mode, directory)
    }

    suspend fun importNow(files: List<String>, replacePaths: Set<String>, current: String) {
        progressText = FileManagerCopy.importing(0, files.size)
        val outcome = host.importPaths(request.kind, files, replacePaths) { done, total ->
            progressText = FileManagerCopy.importing(done, total)
        }
        busy = false
        progressText = ""
        if (outcome.imported > 0) {
            if (current.isNotBlank()) rememberDir(current)
            onClose(importSummary(outcome, request.kind))
        } else {
            message = importSummary(outcome, request.kind)
        }
    }

    fun runImport() {
        if (busy || selected.isEmpty()) return
        val picked = selected.toList()
        val current = stack.lastOrNull().orEmpty()
        scope.launch {
            busy = true
            message = null
            // 目录清单在列目录时已经备好，这里通常只是把清单拼起来，不会真的再扫。
            val files = collectImportFiles(picked, entries, request.kind, folderFiles.toMutableMap()) { dir ->
                host.listDirectory(dir)
            }
            if (files.isEmpty()) {
                busy = false
                progressText = ""
                message = FileManagerCopy.NOTHING_TO_IMPORT
                return@launch
            }
            // 导入前先对照书库：书籍有版本可比，字体没有版本概念直接导入。
            if (request.kind == FileManagerKind.Book) {
                progressText = FileManagerCopy.CHECKING_LIBRARY
                val inspection = host.inspectImport(request.kind, files) { done, total ->
                    progressText = FileManagerCopy.checkingLibrary(done, total)
                }
                if (inspection.hasExisting) {
                    busy = false
                    progressText = ""
                    importPrompt = ImportPromptState(files, inspection)
                    return@launch
                }
            }
            importNow(files, emptySet(), current)
        }
    }

    var exportSourceIds by remember(request) { mutableStateOf(request.sourceIds) }
    var exportSourcesReady by remember(request) { mutableStateOf(request.mode != FileManagerMode.Export || request.sourceIds.isNotEmpty()) }
    LaunchedEffect(request, host) {
        if (request.mode == FileManagerMode.Export && request.sourceIds.isEmpty()) {
            exportSourceIds = host.libraryItems(request.kind).map { it.id }
            exportSourcesReady = true
        }
    }
    val exportRequest = remember(request, exportSourceIds) { request.copy(sourceIds = exportSourceIds) }

    fun runExport(overwrite: Boolean) {
        if (busy || request.mode != FileManagerMode.Export) return
        val destination = stack.lastOrNull().orEmpty()
        if (destination.isBlank()) return
        if (exportSourceIds.isEmpty()) {
            message = FileManagerCopy.NOTHING_EXPORTED
            return
        }
        scope.launch {
            busy = true
            message = null
            overwriteConflicts = emptyList()
            progressText = FileManagerCopy.EXPORTING
            val outcome = host.exportSources(exportRequest, listOf(destination), overwrite) { done, total ->
                progressText = FileManagerCopy.exporting(done, total)
            }
            busy = false
            progressText = ""
            when {
                outcome.hasConflicts -> overwriteConflicts = outcome.conflicts
                outcome.written + outcome.overwritten > 0 -> {
                    rememberDir(destination)
                    onClose(exportSummary(outcome))
                }
                else -> message = exportSummary(outcome)
            }
        }
    }

    BackHandler(enabled = true) { onClose(null) }

    // 每个条目该显示成什么：目录按子树里已选文件数推导（半选＝灰框），父子只有一份事实。
    val selectStates = remember(selected, entries, folderFiles) {
        entries.associate { entry ->
            val subtree = if (entry.isDirectory) folderFiles[entry.path].orEmpty() else emptyList()
            entry.path to selectStateOf(selected, entry, subtree)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(p.panelBg)
            // 整屏吞掉点击：本页是覆盖层，空白处不能把点击漏给后面的书架/阅读页，
            // 否则点面包屑或路径文字会误触并打开一本书。子项的可点击区域仍先于这里响应。
            .clickable(interactionSource = blocker, indication = null) {},
    ) {
        Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars).background(p.barBg))
        Row(
            modifier = Modifier.fillMaxWidth().background(p.barBg).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BackChip { onClose(null) }
            Text(
                text = request.title,
                color = p.barFg,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
        }
        LocalPage(
            request = request,
            host = host,
            p = p,
            panel = panel,
            stack = stack,
            entries = entries,
            loading = loading,
            selectStates = selectStates,
            selectedCount = countSelectedFiles(selected, entries, folderFiles),
            tickableFolders = tickableFolders,
            exportSourceCount = exportSourceIds.size,
            exportSourcesReady = exportSourcesReady,
            busy = busy,
            progressText = progressText,
            message = message,
            canGoUp = run {
                val current = stack.lastOrNull()
                stack.size > 1 || roots.size > 1 || (current != null && parentDirectoryPath(current)?.let { isUnderAnyRoot(it, roots) } == true)
            },
            iconView = iconView,
            onToggleView = { iconView = !iconView },
            onUp = ::goUp,
            onOpen = ::navigateTo,
            onToggle = ::toggle,
            onSelectAll = ::selectAllCurrent,
            onInvert = ::invertCurrent,
            onAction = {
                if (request.mode == FileManagerMode.Import) runImport() else runExport(false)
            },
        )
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars).background(p.barBg))
    }

    if (overwriteConflicts.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { overwriteConflicts = emptyList() },
            // 与分类设置弹窗同一副样子：面板底色 + 中等圆角（Material 默认的 28dp 太圆）。
            containerColor = panel.bg,
            titleContentColor = panel.text,
            textContentColor = panel.text,
            shape = MaterialTheme.shapes.medium,
            title = { Text(FileManagerCopy.OVERWRITE_TITLE) },
            text = {
                Text(
                    FileManagerCopy.OVERWRITE_MESSAGE + "\n" +
                        overwriteConflicts.take(6).joinToString("\n") +
                        if (overwriteConflicts.size > 6) "\n…" else "",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    overwriteConflicts = emptyList()
                    runExport(true)
                }) { Text(FileManagerCopy.CONFIRM_OVERWRITE) }
            },
            dismissButton = {
                TextButton(onClick = { overwriteConflicts = emptyList() }) { Text(FileManagerCopy.CANCEL) }
            },
        )
    }

    importPrompt?.let { prompt ->
        ImportConfirmDialog(
            prompt = prompt,
            p = p,
            panel = panel,
            onCancel = { importPrompt = null },
            onImportNewBooks = {
                importPrompt = null
                val current = stack.lastOrNull().orEmpty()
                scope.launch {
                    busy = true
                    message = null
                    importNow(prompt.inspection.fresh.map { it.path }, emptySet(), current)
                }
            },
            onImportAll = {
                importPrompt = null
                val current = stack.lastOrNull().orEmpty()
                val replace = (prompt.inspection.newer + prompt.inspection.older).map { it.path }.toSet()
                scope.launch {
                    busy = true
                    message = null
                    importNow(prompt.files, replace, current)
                }
            },
        )
    }
}

@Composable
private fun LocalPage(
    request: FileManagerRequest,
    host: FileManagerHost,
    p: AppPalette,
    panel: Palette,
    stack: List<String>,
    entries: List<FsEntry>,
    loading: Boolean,
    selectStates: Map<String, SelectState>,
    selectedCount: Int,
    tickableFolders: Set<String>,
    exportSourceCount: Int,
    exportSourcesReady: Boolean,
    busy: Boolean,
    progressText: String,
    message: String?,
    canGoUp: Boolean,
    iconView: Boolean,
    onToggleView: () -> Unit,
    onUp: () -> Unit,
    onOpen: (String) -> Unit,
    onToggle: (FsEntry) -> Unit,
    onSelectAll: () -> Unit,
    onInvert: () -> Unit,
    onAction: () -> Unit,
) {
    val current = stack.lastOrNull()
    val importMode = request.mode == FileManagerMode.Import
    // 导入模式下每条该不该画勾选标记：桌面只有「没有可见子目录、且这一层确实有可导入文件」的目录
    // 才画——勾它就是导入这一层，有子目录的目录勾了等于隐式递归整棵树，不提供这种勾选。
    fun showTick(entry: FsEntry): Boolean = importMode &&
        (!entry.isDirectory || host.importFiltersDirectories || entry.path in tickableFolders)
    val folderIconSize = with(LocalDensity.current) { 56.dp.roundToPx() }
    val folderIcon = rememberSystemFolderIcon(p.dark, folderIconSize)
    // 目录名与完整路径连成一段文字：路径紧跟名称右侧，超长时整体末尾省略，不再单独靠右。
    val location = remember(current, host, p.panelMuted) {
        buildAnnotatedString {
            append(current?.let { host.displayName(it).ifBlank { it } } ?: FileManagerCopy.LOCATIONS)
            if (current != null) {
                append("  ")
                withStyle(SpanStyle(color = p.panelMuted, fontSize = 12.sp)) { append(current) }
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (canGoUp) {
                IconButton(onClick = onUp) {
                    Icon(
                        AppIcons.ArrowUpward,
                        contentDescription = FileManagerCopy.UP,
                        tint = p.panelFg,
                    )
                }
            } else {
                // 单根直达内部存储时没有可上的一级：不显示箭头，避免“看起来能点却没反应”。
                Spacer(Modifier.width(48.dp))
            }
            Text(
                text = location,
                color = p.panelFg,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            // 与书架编辑栏同一位置、同一说法：右上角只报数量，不再带「本书」。
            Text(
                text = if (importMode) {
                    FileManagerCopy.selectedCount(selectedCount)
                } else {
                    FileManagerCopy.exportingSources(exportSourceCount)
                },
                color = p.barFg,
                fontSize = 13.sp,
                textAlign = TextAlign.End,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
        PanelHLine(
            panel.borderSoft,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = p.accent)
                }
                entries.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (importMode) FileManagerCopy.EMPTY_IMPORT_FOLDER else FileManagerCopy.EMPTY_FOLDER,
                        color = p.panelMuted,
                        fontSize = 14.sp,
                    )
                }
                iconView -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 96.dp),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    gridItems(entries, key = { it.path }) { entry ->
                        EntryGridCell(
                            entry = entry,
                            state = selectStates[entry.path] ?: SelectState.None,
                            selectable = isSelectable(entry, request),
                            showCheckbox = showTick(entry),
                            folderIcon = folderIcon,
                            host = host,
                            p = p,
                            onToggle = { onToggle(entry) },
                            onOpen = { onOpen(entry.path) },
                        )
                    }
                }
                else -> LazyColumn(modifier = Modifier.fillMaxSize()) {
                    listItems(entries, key = { it.path }) { entry ->
                        EntryRow(
                            entry = entry,
                            state = selectStates[entry.path] ?: SelectState.None,
                            selectable = isSelectable(entry, request),
                            showCheckbox = showTick(entry),
                            folderIcon = folderIcon,
                            host = host,
                            p = p,
                            onToggle = { onToggle(entry) },
                            onOpen = { onOpen(entry.path) },
                        )
                    }
                }
            }
        }

        Column(modifier = Modifier.fillMaxWidth().background(p.barBg)) {
            if (progressText.isNotEmpty()) {
                Text(
                    text = progressText,
                    color = p.panelMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp),
                )
                Spacer(Modifier.height(2.dp))
            }
            if (message != null) {
                Text(
                    text = message,
                    color = Color(0xFFC0392B),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp),
                )
                Spacer(Modifier.height(2.dp))
            }
            Row(modifier = Modifier.fillMaxWidth().height(56.dp)) {
                BottomBarToolItem(
                    icon = if (iconView) ShelfIcons.GridView else ShelfIcons.ListView,
                    label = if (iconView) FileManagerCopy.VIEW_GRID else FileManagerCopy.VIEW_LIST,
                    enabled = !busy,
                    onClick = onToggleView,
                )
                if (importMode) {
                    BottomBarToolItem(
                        icon = ShelfIcons.SelectAll,
                        label = FileManagerCopy.SELECT_ALL,
                        enabled = !busy,
                        onClick = onSelectAll,
                    )
                    BottomBarToolItem(
                        icon = ShelfIcons.Invert,
                        label = FileManagerCopy.INVERT,
                        enabled = !busy,
                        onClick = onInvert,
                    )
                }
                BottomBarToolItem(
                    icon = if (importMode) AppIcons.Add else AppIcons.Download,
                    label = actionLabel(request),
                    enabled = !busy && if (importMode) {
                        // 统计出来的书数为 0 时不该看起来能点。
                        selectedCount > 0
                    } else {
                        exportSourcesReady && stack.isNotEmpty() && exportSourceCount > 0
                    },
                    busy = busy,
                    onClick = onAction,
                )
            }
        }
    }
}

@Composable
private fun EntryRow(
    entry: FsEntry,
    state: SelectState,
    selectable: Boolean,
    showCheckbox: Boolean,
    folderIcon: SystemFolderIcon?,
    host: FileManagerHost,
    p: AppPalette,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
) {
    val cover by produceState<ImageBitmap?>(initialValue = null, entry.path) {
        value = if (entry.isDirectory) null else host.coverForPath(entry.path)
    }
    // 目录行只负责进入下一级；文件行整行可切换选中。选中标记放右侧，与书架编辑列表一致。
    // 点按不出 Material ripple：本页选中反馈就是底色与勾选框的变化，ripple 只会压一层
    // 慢半拍的动画（与面板各行一致，统一 indication = null）。
    val rowSrc = remember { MutableInteractionSource() }
    val rowClick = when {
        entry.isDirectory -> Modifier.clickable(interactionSource = rowSrc, indication = null) { onOpen() }
        selectable -> Modifier.clickable(interactionSource = rowSrc, indication = null) { onToggle() }
        else -> Modifier
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (state == SelectState.All || state == SelectState.Partial) p.pressed else Color.Transparent)
            .then(rowClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(52.dp, 78.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(p.placeholderBg),
            contentAlignment = Alignment.Center,
        ) {
            val coverImage = cover
            when {
                entry.isDirectory -> FolderArt(folderIcon, 32.dp, p)
                coverImage != null -> Image(
                    bitmap = coverImage,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                else -> Icon(
                    AppIcons.File,
                    contentDescription = null,
                    tint = p.panelMuted,
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.name,
                color = p.panelFg,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!entry.isDirectory && entry.sizeBytes != null) {
                Text(formatSize(entry.sizeBytes), color = p.panelMuted, fontSize = 11.sp)
            }
        }
        if (showCheckbox) {
            SelectionMark(state = state, p = p, onClick = onToggle)
        }
        if (entry.isDirectory) {
            IconButton(onClick = onOpen, modifier = Modifier.size(36.dp)) {
                Icon(AppIcons.ChevronRight, contentDescription = FileManagerCopy.ENTER_FOLDER, tint = p.panelMuted)
            }
        }
    }
}

/**
 * 图标模式：目录给大图标，文件给书籍封面（字体没有封面就回退文件图标）。
 * 交互规则与列表一致：目录点按进入下一级、只有左上角选框切换选中；文件整格可切换选中。
 */
@Composable
private fun EntryGridCell(
    entry: FsEntry,
    state: SelectState,
    selectable: Boolean,
    showCheckbox: Boolean,
    folderIcon: SystemFolderIcon?,
    host: FileManagerHost,
    p: AppPalette,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
) {
    val cover by produceState<ImageBitmap?>(initialValue = null, entry.path) {
        value = if (entry.isDirectory) null else host.coverForPath(entry.path)
    }
    val coverImage = cover
    val cellSrc = remember { MutableInteractionSource() }
    val cellClick = when {
        entry.isDirectory -> Modifier.clickable(interactionSource = cellSrc, indication = null) { onOpen() }
        selectable -> Modifier.clickable(interactionSource = cellSrc, indication = null) { onToggle() }
        else -> Modifier
    }
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier = Modifier.fillMaxWidth().then(cellClick).padding(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 目录保留占位底色：文件夹图标只占格子中间一块，不铺底色时图标与下方名字
        // 之间空出一大片，看着像两件事；色块把两者连成一格。书籍封面自己铺满格子，
        // 无封面文件也不铺，免得页面上一堆色块。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(3f / 4f)
                .clip(shape)
                .then(if (entry.isDirectory) Modifier.background(p.placeholderBg) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            when {
                entry.isDirectory -> FolderArt(folderIcon, 52.dp, p)
                coverImage != null -> Image(
                    bitmap = coverImage,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                else -> Icon(
                    AppIcons.File,
                    contentDescription = null,
                    tint = p.panelMuted,
                    modifier = Modifier.size(40.dp),
                )
            }
            if (showCheckbox) {
                // 与书架编辑态同一套选中标记：白底未选、橙红底白勾；不套 Material 默认触控框。
                SelectionMark(
                    state = state,
                    p = p,
                    onClick = onToggle,
                    modifier = Modifier.align(Alignment.TopStart).padding(2.dp),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = entry.name,
            color = p.panelFg,
            fontSize = 12.sp,
            // 不写 lineHeight 会吃到正文样式的 24sp，两行名字之间空出半个字号；
            // 这里 18sp 正好把行间距砍掉一半（24 → 18），名字折行时更紧凑。
            lineHeight = 18.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}


/** 系统文件夹图标（取不到时回退到内置单色图标，用中性灰而不是主题金色）。 */
@Composable
private fun FolderArt(folderIcon: SystemFolderIcon?, size: Dp, p: AppPalette) {
    if (folderIcon != null) {
        Image(
            bitmap = folderIcon.bitmap,
            contentDescription = null,
            colorFilter = folderIcon.tint?.let { ColorFilter.tint(it) },
            modifier = Modifier.size(size),
        )
    } else {
        Icon(AppIcons.Folder, contentDescription = null, tint = p.panelMuted, modifier = Modifier.size(size))
    }
}

/**
 * 选中标记：与书架编辑模式一致——未选白底圆形、选中橙红底白勾。
 * 目录只选了一部分（子树里只有部分文件被选中）时灰底白勾。
 * 外圈保留 40dp 触控范围，比视觉圆点大，目录行只有这里切换选中。
 */
@Composable
private fun SelectionMark(
    state: SelectState,
    p: AppPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = Color(0xFFFF7043)
    val fill = when (state) {
        SelectState.All -> accent
        SelectState.Partial -> indeterminateGray(p)
        SelectState.None -> Color.White
    }
    Box(
        modifier = modifier
            .size(40.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(fill),
            contentAlignment = Alignment.Center,
        ) {
            if (state != SelectState.None) {
                Icon(
                    AppIcons.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

/** 半选灰：与书架分类弹窗的灰勾同源（深色主题稍暗，浅色主题更浅，避免跟黑勾混）。 */
private fun indeterminateGray(p: AppPalette): Color =
    if (p.dark) Color(0xFF8E8E93) else Color(0xFFB8B2A8)

private fun parentDirectoryPath(path: String): String? {
    val trimmed = path.trimEnd('/', '\\')
    val idx = trimmed.lastIndexOfAny(charArrayOf('/', '\\'))
    if (idx < 0) return null
    val parent = trimmed.substring(0, idx + 1)
    return if (parent == path) null else parent
}

/** 导入前对照书库的确认框：提示重复数量与覆盖风险，重复书可全部导入或增量导入。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImportConfirmDialog(
    prompt: ImportPromptState,
    p: AppPalette,
    panel: Palette,
    onCancel: () -> Unit,
    onImportNewBooks: () -> Unit,
    onImportAll: () -> Unit,
) {
    val inspection = prompt.inspection
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }
    val duplicates = inspection.newer + inspection.older
    val freshCount = inspection.fresh.size
    AlertDialog(
        onDismissRequest = onCancel,
    ) {
        Surface(
            color = panel.bg,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.widthIn(max = AppDialogMaxWidth),
        ) {
            Column(modifier = Modifier.padding(vertical = 12.dp)) {
                Text(
                    text = FileManagerCopy.IMPORT_CONFIRM_TITLE,
                    color = panel.text,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    val summary = FileManagerCopy.importDuplicateSummary(prompt.files.size, duplicates.size)
                    val semi = summary.indexOf('；')
                    Text(
                        text = if (semi >= 0) buildAnnotatedString {
                            append(summary.substring(0, semi + 1))
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append(summary.substring(semi + 1))
                            }
                        } else buildAnnotatedString { append(summary) },
                        color = p.panelFg,
                        fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    ImportGroup(
                        label = FileManagerCopy.importDuplicateGroup(duplicates.size),
                        items = duplicates,
                        expanded = "dup" in expanded,
                        p = p,
                        onToggle = {
                            expanded = if ("dup" in expanded) expanded - "dup" else expanded + "dup"
                        },
                    )
                    ImportGroup(
                        label = FileManagerCopy.importFreshGroup(inspection.fresh.size),
                        items = inspection.fresh,
                        expanded = "fresh" in expanded,
                        p = p,
                        onToggle = {
                            expanded = if ("fresh" in expanded) expanded - "fresh" else expanded + "fresh"
                        },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onCancel) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Icon(AppIcons.Cancel, contentDescription = null, tint = p.panelFg, modifier = Modifier.size(20.dp))
                            Text(FileManagerCopy.CANCEL, color = p.panelFg)
                        }
                    }
                    Row {
                        TextButton(onClick = onImportAll) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Icon(AppIcons.LibraryBooks, contentDescription = null, tint = p.panelFg, modifier = Modifier.size(20.dp))
                                Text(FileManagerCopy.IMPORT_ALL, color = p.panelFg)
                            }
                        }
                        TextButton(onClick = onImportNewBooks, enabled = freshCount > 0) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Icon(
                                    AppIcons.LibraryAdd,
                                    contentDescription = null,
                                    tint = if (freshCount > 0) p.panelFg else p.panelMuted,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    FileManagerCopy.IMPORT_NEW_BOOKS,
                                    color = if (freshCount > 0) p.panelFg else p.panelMuted,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ImportGroup(
    label: String,
    items: List<ImportCandidate>,
    expanded: Boolean,
    p: AppPalette,
    onToggle: () -> Unit,
) {
    if (items.isEmpty()) return
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = label, color = p.panelFg, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Icon(
                AppIcons.ChevronRight,
                contentDescription = null,
                tint = p.panelMuted,
                modifier = Modifier.size(20.dp).rotate(if (expanded) 90f else 0f),
            )
        }
        if (expanded) {
            items.forEach { book ->
                Column(modifier = Modifier.fillMaxWidth().padding(start = 12.dp, bottom = 6.dp)) {
                    Text(
                        text = book.author?.takeIf { it.isNotBlank() }
                            ?.let { "${book.title}（$it）" }
                            ?: book.title,
                        color = p.panelFg,
                        fontSize = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = leafName(book.path),
                        color = p.panelMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes >= 1024L * 1024 * 1024) return tenfold(bytes, 1024L * 1024 * 1024) + " GB"
    if (bytes >= 1024L * 1024) return tenfold(bytes, 1024L * 1024) + " MB"
    if (bytes >= 1024) return "${bytes / 1024} KB"
    return "$bytes B"
}

/** 一位小数（commonMain 不能调 JVM 的 String.format）。 */
private fun tenfold(bytes: Long, unit: Long): String {
    val tenths = (bytes * 10 + unit / 2) / unit
    return "${tenths / 10}.${tenths % 10}"
}

/**
 * 独立局域网传输页：本机起服务，浏览器导入/导出书库。
 * 页面离开即停服并清理暂存目录。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun LanTransferScreen(
    kind: FileManagerKind,
    host: FileManagerHost,
    applyTextRevisions: Boolean = false,
    onClose: (resultMessage: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = appPalette()
    val blocker = remember { MutableInteractionSource() }
    var address by remember { mutableStateOf<String?>(null) }
    var startFailed by remember { mutableStateOf(false) }
    var receiptCount by remember { mutableStateOf(0) }
    var note by remember { mutableStateOf<String?>(null) }
    val server = remember(kind, host, applyTextRevisions) {
        FileTransferServer(
            uploadDirPath = host.transferTempDir(),
            title = FileManagerCopy.REMOTE_MANAGE,
            acceptExtensions = kind.extensions,
            uploadEnabled = true,
            listDownloads = {
                host.libraryItems(kind).map { TransferFile(it.id, it.fileName, it.sizeBytes) }
            },
            readDownload = { id ->
                host.sourcePath(
                    FileManagerRequest(
                        FileManagerMode.Export,
                        kind,
                        applyTextRevisions = applyTextRevisions,
                    ),
                    id,
                )
            },
            listLibrary = {
                val items = host.libraryItems(kind)
                items.map { TransferItem(it.id, it.fileName, it.sizeBytes, it.detail, it.hasCover, it.tagIds, it.addedAt, it.readTime) }
            },
            listTags = {
                host.libraryTags(kind).map { (id, name) -> TransferTag(id, name) }
            },
            readCover = { id ->
                host.coverForSource(
                    FileManagerRequest(
                        FileManagerMode.Export,
                        kind,
                        applyTextRevisions = applyTextRevisions,
                    ),
                    id,
                )
            },
            inspectUploads = { paths ->
                val inspection = host.inspectImport(kind, paths)
                (inspection.newer.map { it to "newer" } + inspection.older.map { it to "older" } + inspection.fresh.map { it to "fresh" })
                    .map { (c, freshness) ->
                        TransferInspectItem(c.path, c.title, c.author, freshness, c.versionAtMillis, c.libraryVersionAtMillis)
                    }
            },
            importUploads = { paths, replacePaths ->
                val outcome = host.importPaths(kind, paths, replacePaths.toSet())
                if (outcome.imported > 0) receiptCount += outcome.imported
                note = importSummary(outcome, kind)
                TransferImportResult(outcome.imported, outcome.failed, outcome.duplicates, outcome.skipped, outcome.note)
            },
            discardUploads = { paths -> paths.forEach { runCatching { host.deleteTempUpload(it) } } },
        )
    }
    DisposableEffect(server) {
        val a = server.start()
        if (a == null) startFailed = true else address = a
        onDispose { server.stop() }
    }
    BackHandler(enabled = true) { onClose(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(p.panelBg)
            .clickable(interactionSource = blocker, indication = null) {},
    ) {
        Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars).background(p.barBg))
        Row(
            modifier = Modifier.fillMaxWidth().background(p.barBg).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BackChip { onClose(null) }
            Text(
                text = FileManagerCopy.REMOTE_MANAGE,
                color = p.barFg,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
        }
        Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                FileManagerCopy.WIFI_REMOTE_HINT,
                color = p.panelFg,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                FileManagerCopy.WIFI_HINT,
                color = p.panelFg,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                FileManagerCopy.WIFI_ADDRESS_HINT,
                color = p.panelFg,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(10.dp))
            when {
                startFailed -> Text(
                    FileManagerCopy.WIFI_START_FAILED,
                    color = Color(0xFFC0392B),
                    fontSize = 14.sp,
                )
                address == null -> Text(FileManagerCopy.WIFI_STARTING, color = p.panelMuted, fontSize = 14.sp)
                else -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(p.placeholderBg, RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text("http://$address", color = p.panelFg, fontSize = 16.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        FileManagerCopy.WIFI_LAN_HINT,
                        color = p.panelMuted,
                        fontSize = 12.sp,
                    )
                    if (receiptCount > 0) {
                        Spacer(Modifier.height(6.dp))
                        Text(FileManagerCopy.wifiImported(receiptCount), color = p.accent, fontSize = 12.sp)
                    }
                    note?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, color = Color(0xFFC0392B), fontSize = 12.sp)
                    }
                }
            }
        }
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars).background(p.barBg))
    }
}
