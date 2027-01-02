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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items as listItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import orilumn.reader.ui.LocalPanelFocusVisible
import orilumn.reader.ui.icons.AppIcons
import orilumn.reader.ui.panel.BottomBarToolItem
import orilumn.reader.ui.panel.ConfirmAlertDialog
import orilumn.reader.ui.panel.DialogButton
import orilumn.reader.ui.panel.DialogTextButton
import orilumn.reader.ui.panel.PanelHLine
import orilumn.reader.ui.panel.rememberDialogKeys
import orilumn.reader.ui.reader.BackChip
import orilumn.reader.ui.reader.clearKbHoldOnMove
import orilumn.reader.ui.reader.PageTab
import orilumn.reader.ui.reader.Palette
import orilumn.reader.ui.reader.panelFocus
import orilumn.reader.ui.reader.plainClickable
import orilumn.reader.ui.reader.focusHover
import orilumn.reader.ui.reader.systemHover
import orilumn.reader.ui.reader.systemHoverTint
import orilumn.reader.ui.reader.readerPanelPalette
import orilumn.reader.ui.scrollbar.OverlayScrollbar
import orilumn.reader.ui.shelf.ShelfIcons
import orilumn.reader.ui.theme.AppDialogMaxWidth
import orilumn.reader.ui.theme.AppPalette
import orilumn.reader.ui.theme.SelectionOrange
import orilumn.reader.ui.theme.UiScrimAlpha
import orilumn.reader.ui.theme.appPalette
import orilumn.reader.ui.theme.selectionFrame
import orilumn.reader.ui.theme.uiScrimColor


/** 导入前确认对话框的状态：本轮要导入的文件 + 与书库的对照结果。 */
private data class ImportPromptState(
    val files: List<String>,
    val inspection: ImportInspection,
)

/** 导入/导出进行中与完成后的弹窗状态：步骤文字 + 进度 + 结果。 */
private data class FileOperationProgress(
    val title: String,
    val step: String,
    val done: Int,
    val total: Int,
    val result: String? = null,
    val failed: Boolean = false,
    val closeManagerOnFinish: Boolean = false,
)

/**
 * 文件管理器主页面的键盘焦点目标（用户层·共享 UI）：外围控件（返回书架、上级目录与
 * 底栏工具）与中间目录/文件条目共用同一份焦点状态，与书架的焦点选择同口径。
 */
private sealed interface FmFocusKey {
    data object Back : FmFocusKey
    data object Up : FmFocusKey
    data object ViewToggle : FmFocusKey
    data object SelectAll : FmFocusKey
    data object Invert : FmFocusKey
    data object Action : FmFocusKey
    data class Entry(val path: String) : FmFocusKey
}

/** 主页面周期夺回焦点的间隔（毫秒），与书架同一口径。 */
private const val FmFocusReclaimTickMs = 100L

/**
 * 应用内文件管理器（用户层·共享 UI）。
 *
 * 一次调用只做一件事：[request] 锁定的方向与类型在页面内不可切换；本页只负责
 * 目录浏览、导入多选与上次目录，导入/导出与持久化交给 [FileManagerHost]。
 * 导入只显示本次类型相关的文件与含相关内容的目录；导出只显示目录和可导出文件，目录直接作目标。
 * 调用方须先确认宿主权限已经取得，未取得时不得进入本页面。
 *
 * 桌面键盘焦点选择（[desktop]）：延续书架的焦点选择状态——[startInFocusSelection]
 * 为真（从书架焦点选择进入）时进页即带中间遮罩、焦点落在返回书架；焦点选择内
 * 方向键 / Tab 在外围控件间循环（上下按返回书架、上级目录、底栏三行切换），
 * Esc 切回中间目录/文件列表；列表内方向键与
 * PgUp/PgDn/Home/End 移动条目焦点，回车进目录或勾选文件，空格勾选/取消，Esc
 * 再切回外围焦点选择。返回书架用键盘操作时书架的焦点选择状态保持不变。
 */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
@Composable
fun FileManagerScreen(
    request: FileManagerRequest,
    host: FileManagerHost,
    onClose: (completed: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    desktop: Boolean = false,
    startInFocusSelection: Boolean = false,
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
    var operation by remember { mutableStateOf<FileOperationProgress?>(null) }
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

    // 桌面键盘焦点选择（用户层·共享 UI）：延续书架的焦点选择状态——从书架焦点
    // 选择进入时本页带遮罩与外围焦点高亮；Esc 在「外围焦点选择」与「中间目录/文件
    // 列表焦点」两种状态间切换，两种状态共用 fmFocusKey 这一份焦点态。
    var fmFocusMode by remember { mutableStateOf(desktop && startInFocusSelection) }
    var fmFocusKey by remember { mutableStateOf<FmFocusKey?>(null) }
    // 只有键盘移动或状态回落才递增；悬停只改高亮，不带动列表滚动。
    var fmFocusRevealTick by remember { mutableStateOf(0) }
    var kbHold by remember { mutableStateOf(desktop) }
    val fmFocusRequester = remember { FocusRequester() }
    val density = LocalDensity.current
    val gridState = remember(stack) { LazyGridState() }
    val listState = remember(stack) { LazyListState() }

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
        val shown = displayFsEntries(listed, request.kind, includeArchives = request.mode == FileManagerMode.Import)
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
    }

    fun goUp() {
        val current = stack.lastOrNull() ?: return
        if (stack.size > 1) {
            stack = stack.dropLast(1)
        } else {
            val parent = parentDirectoryPath(current)
            stack = if (parent != null && isUnderAnyRoot(parent, roots)) listOf(parent) else emptyList()
        }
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

    fun beginOperation(title: String, step: String, done: Int, total: Int) {
        busy = true
        operation = FileOperationProgress(title, step, done, total)
    }

    fun updateOperation(step: String, done: Int, total: Int) {
        operation = operation?.copy(step = step, done = done, total = total)
    }

    fun finishOperation(result: String, failed: Boolean, closeManager: Boolean) {
        operation = (operation ?: FileOperationProgress(request.title, result, 1, 1)).copy(
            step = result,
            result = result,
            failed = failed,
            closeManagerOnFinish = closeManager,
        )
    }

    fun dismissOperation() {
        val state = operation ?: return
        if (state.result == null) return
        operation = null
        if (state.closeManagerOnFinish) onClose(true) else busy = false
    }

    suspend fun importFiles(files: List<String>, replacePaths: Set<String>, current: String) {
        if (operation == null) {
            beginOperation(request.title, FileManagerCopy.importing(0, files.size), 0, files.size)
        } else {
            updateOperation(FileManagerCopy.importing(0, files.size), 0, files.size)
        }
        val outcome = host.importPaths(request.kind, files, replacePaths) { done, total ->
            updateOperation(FileManagerCopy.importing(done, total), done, total)
        }
        if (outcome.imported > 0 && current.isNotBlank()) rememberDir(current)
        finishOperation(
            result = importSummary(outcome, request.kind),
            failed = outcome.failed > 0 || (outcome.imported == 0 && outcome.duplicates == 0),
            closeManager = outcome.imported > 0,
        )
    }

    fun runImport() {
        if (busy || selected.isEmpty()) return
        val picked = selected.toList()
        val current = stack.lastOrNull().orEmpty()
        scope.launch {
            beginOperation(
                request.title,
                FileManagerCopy.collectingSelected(0, picked.size),
                0,
                picked.size,
            )
            // 目录清单在列目录时已经备好，这里通常只是把清单拼起来，不会真的再扫。
            val collected = collectImportFiles(
                picked,
                entries,
                request.kind,
                folderFiles.toMutableMap(),
                onProgress = { done, total ->
                    updateOperation(FileManagerCopy.collectingSelected(done, total), done, total)
                },
            ) { dir -> host.listDirectory(dir) }
            if (collected.isEmpty()) {
                finishOperation(FileManagerCopy.NOTHING_TO_IMPORT, failed = true, closeManager = false)
                return@launch
            }
            val files = host.expandImportArchives(request.kind, collected, onProgress = { done, total ->
                updateOperation(FileManagerCopy.expandingArchives(done, total), done, total)
            })
            if (files.isEmpty()) {
                finishOperation(FileManagerCopy.NOTHING_TO_IMPORT, failed = true, closeManager = false)
                return@launch
            }
            // 导入前先对照书库：书籍有版本可比，字体没有版本概念直接导入。
            if (request.kind == FileManagerKind.Book) {
                updateOperation(FileManagerCopy.checkingLibrary(0, files.size), 0, files.size)
                val inspection = host.inspectImport(request.kind, files) { done, total ->
                    updateOperation(FileManagerCopy.checkingLibrary(done, total), done, total)
                }
                if (inspection.hasExisting) {
                    operation = null
                    busy = false
                    importPrompt = ImportPromptState(files, inspection)
                    return@launch
                }
            }
            importFiles(files, emptySet(), current)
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
            beginOperation(request.title, FileManagerCopy.NOTHING_EXPORTED, 0, 1)
            finishOperation(FileManagerCopy.NOTHING_EXPORTED, failed = true, closeManager = false)
            return
        }
        scope.launch {
            overwriteConflicts = emptyList()
            beginOperation(
                request.title,
                FileManagerCopy.exportChecking(0, exportRequest.sourceIds.size),
                0,
                exportRequest.sourceIds.size,
            )
            val outcome = host.exportSources(
                exportRequest,
                listOf(destination),
                overwrite,
                onProgress = { done, total ->
                    updateOperation(FileManagerCopy.exporting(done, total), done, total)
                },
                onStage = { stage, done, total ->
                    val step = when (stage) {
                        FileExportStage.Check -> FileManagerCopy.exportChecking(done, total)
                        FileExportStage.Prepare -> FileManagerCopy.exportPreparing(done, total)
                        FileExportStage.Copy -> FileManagerCopy.exporting(done, total)
                    }
                    updateOperation(step, done, total)
                },
            )
            if (outcome.hasConflicts) {
                operation = null
                busy = false
                overwriteConflicts = outcome.conflicts
            } else {
                val writtenAny = outcome.written + outcome.overwritten > 0
                if (writtenAny) rememberDir(destination)
                finishOperation(
                    result = exportSummary(outcome, request.kind),
                    failed = outcome.failed > 0 || !writtenAny,
                    closeManager = writtenAny,
                )
            }
        }
    }

    BackHandler(enabled = true) { if (!busy) onClose(false) }

    // 每个条目该显示成什么：目录按子树里已选文件数推导（半选＝灰框），父子只有一份事实。
    val selectStates = remember(selected, entries, folderFiles) {
        entries.associate { entry ->
            val subtree = if (entry.isDirectory) folderFiles[entry.path].orEmpty() else emptyList()
            entry.path to selectStateOf(selected, entry, subtree)
        }
    }

    val importMode = request.mode == FileManagerMode.Import
    val selectedFileCount = countSelectedFiles(selected, entries, folderFiles)
    val canGoUp = run {
        val current = stack.lastOrNull()
        stack.size > 1 || roots.size > 1 || (current != null && parentDirectoryPath(current)?.let { isUnderAnyRoot(it, roots) } == true)
    }
    val actionEnabled = if (importMode) {
        selectedFileCount > 0
    } else {
        exportSourcesReady && stack.isNotEmpty() && exportSourceIds.size > 0
    }
    fun canToggleEntry(entry: FsEntry): Boolean =
        isSelectable(entry, request) &&
            (!entry.isDirectory || host.importFiltersDirectories || entry.path in tickableFolders)

    // 焦点目标与控件显隐、可用性同源（用户层·共享 UI）：忙碌时外围目标全部排除；
    // 导入模式多出全选/反选；导出模式底栏只有切换视图与导出。中间目录/文件与外围
    // 控件共用同一份焦点态（[fmFocusKey]），Esc 在外围焦点选择与内容焦点两态间切换。
    val fmBarTargets: List<FmFocusKey> = buildList {
        if (desktop && !busy) {
            add(FmFocusKey.Back)
            if (canGoUp) add(FmFocusKey.Up)
            add(FmFocusKey.ViewToggle)
            if (importMode) {
                add(FmFocusKey.SelectAll)
                add(FmFocusKey.Invert)
            }
            if (actionEnabled) add(FmFocusKey.Action)
        }
    }
    val fmContentTargets: List<FmFocusKey> = entries.map { FmFocusKey.Entry(it.path) }
    val fmValidTargets: List<FmFocusKey> = fmContentTargets + fmBarTargets
    val fmDefaultBarTarget = fmBarTargets.firstOrNull()
    val fmDefaultContentTarget = fmContentTargets.firstOrNull()
    val fmDialogOpen = overwriteConflicts.isNotEmpty() || importPrompt != null || operation != null

    // 当前焦点目标因切目录、加入/移出条目或可用性变化消失时，按所处状态回退：
    // 外围焦点选择回到第一个外围目标，内容焦点回到第一条目录/文件。弹窗打开期间
    // 不改焦点态（与书架被弹窗挡住时保留原焦点同口径），关闭后仍接着用。
    LaunchedEffect(desktop, loading, fmDialogOpen, fmFocusMode, fmFocusKey, fmValidTargets) {
        if (!desktop || loading || fmDialogOpen) return@LaunchedEffect
        val cur = fmFocusKey
        if (cur != null && cur in fmValidTargets) return@LaunchedEffect
        val next = if (fmFocusMode) fmDefaultBarTarget else fmDefaultContentTarget
        fmFocusKey = next
        if (next is FmFocusKey.Entry) fmFocusRevealTick++
    }
    val focusedEntryPath = (fmFocusKey as? FmFocusKey.Entry)?.path
    // 焦点落在视口外的目录/文件时滚进可见区（完整可见才不滚），与书架书目同口径。
    // 只跟键盘/状态令牌与目录、视图变化走，不跟悬停焦点（focusedEntryPath）走。
    LaunchedEffect(desktop, loading, fmFocusRevealTick, entries, iconView) {
        if (!desktop || loading) return@LaunchedEffect
        val path = focusedEntryPath ?: return@LaunchedEffect
        val index = entries.indexOfFirst { it.path == path }
        if (index < 0) return@LaunchedEffect
        if (iconView) {
            val info = gridState.layoutInfo
            val item = info.visibleItemsInfo.firstOrNull { it.index == index }
            val fullyVisible = item != null && item.offset.y >= info.viewportStartOffset &&
                item.offset.y + item.size.height <= info.viewportEndOffset
            if (!fullyVisible) gridState.scrollToItem(index)
        } else {
            val info = listState.layoutInfo
            val item = info.visibleItemsInfo.firstOrNull { it.index == index }
            val fullyVisible = item != null && item.offset >= info.viewportStartOffset &&
                item.offset + item.size <= info.viewportEndOffset
            if (!fullyVisible) listState.scrollToItem(index)
        }
    }
    // 图标网格列数：按视口宽、左右 12dp 内边距与 12dp 格距换算；布局未出时退回可见首行列数。
    fun fmGridColumnCount(): Int {
        val info = gridState.layoutInfo
        val widthPx = info.viewportSize.width
        if (widthPx > 0) {
            val horizontalPad = with(density) { 24.dp.toPx() }
            val gap = with(density) { 12.dp.toPx() }
            val cell = with(density) { 96.dp.toPx() }
            return ((widthPx - horizontalPad + gap) / (cell + gap)).toInt().coerceAtLeast(1)
        }
        val vis = info.visibleItemsInfo
        if (vis.isNotEmpty()) {
            val minY = vis.minOf { it.offset.y }
            return vis.count { it.offset.y == minY }.coerceAtLeast(1)
        }
        return 1
    }
    /** 中间目录/文件焦点方向键 / PgUp / PgDn / Home / End 移动；到边界停在当前条目。 */
    fun moveContentFocus(key: Key): Boolean {
        if (!desktop || entries.isEmpty()) return false
        fmFocusMode = false
        val cur = (fmFocusKey as? FmFocusKey.Entry)?.path
            ?.let { path -> entries.indexOfFirst { it.path == path } }
            ?.takeIf { it >= 0 }
        if (cur == null) {
            fmFocusKey = FmFocusKey.Entry(entries.first().path)
            fmFocusRevealTick++
            return true
        }
        val cols = if (iconView) fmGridColumnCount() else 1
        val pageStep = if (iconView) {
            val info = gridState.layoutInfo
            val fullRows = info.visibleItemsInfo
                .filter { it.offset.y >= info.viewportStartOffset && it.offset.y + it.size.height <= info.viewportEndOffset }
                .map { it.offset.y }
                .distinct()
                .size
            fullRows.coerceAtLeast(1) * cols
        } else {
            val info = listState.layoutInfo
            info.visibleItemsInfo
                .count { it.offset >= info.viewportStartOffset && it.offset + it.size <= info.viewportEndOffset }
                .coerceAtLeast(1)
        }
        val next = when (key) {
            Key.DirectionLeft -> if (iconView) {
                val rowStart = (cur / cols) * cols
                val rowEnd = minOf(rowStart + cols, entries.size) - 1
                if (cur == rowStart) rowEnd else cur - 1
            } else null
            Key.DirectionRight -> if (iconView) {
                val rowStart = (cur / cols) * cols
                val rowEnd = minOf(rowStart + cols, entries.size) - 1
                if (cur == rowEnd) rowStart else cur + 1
            } else null
            Key.DirectionUp -> cur - cols
            Key.DirectionDown -> cur + cols
            Key.PageUp -> cur - pageStep
            Key.PageDown -> cur + pageStep
            Key.MoveHome -> 0
            Key.MoveEnd -> entries.lastIndex
            else -> return false
        }
        if (next != null && next in entries.indices) {
            fmFocusKey = FmFocusKey.Entry(entries[next].path)
            fmFocusRevealTick++
        }
        return true
    }
    // 焦点夺回（与书架同款口径）：周期把焦点放回本页根容器，点按条目或底栏
    // 控件把焦点带走后方向键不至于静默失效；弹窗打开时停手，把按键让给弹窗。
    LaunchedEffect(desktop, fmDialogOpen) {
        if (!desktop || fmDialogOpen) return@LaunchedEffect
        while (true) {
            fmFocusRequester.requestFocus()
            delay(FmFocusReclaimTickMs)
        }
    }
    // 主界面按键处理（用户层·共享 UI，仅桌面）：弹窗自带焦点键，打开时让位。
    // 外围焦点选择内外围控件间循环（左右行内、上下两行切换，Tab 全部循环），
    // 内容焦点上方向键等移动条目、回车进目录/勾选文件、空格勾选/取消；Esc 切换两态。
    fun fmHandleKey(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        if (fmDialogOpen) return false
        val barTargets = fmBarTargets
        val keyIsEntry = fmFocusKey is FmFocusKey.Entry
        val keyOnBar = fmFocusKey?.let { it in barTargets } == true
        val onBar = keyOnBar || (!keyIsEntry && fmFocusMode)
        var handled = false
        when {
            event.key == Key.Escape -> {
                if (busy) return false
                if (onBar) {
                    fmFocusMode = false
                    fmFocusKey = fmDefaultContentTarget
                    if (fmDefaultContentTarget is FmFocusKey.Entry) fmFocusRevealTick++
                } else {
                    fmFocusMode = true
                    fmFocusKey = fmDefaultBarTarget
                }
                handled = true
            }
            onBar -> {
                val current = fmFocusKey?.takeIf { it in barTargets } ?: fmDefaultBarTarget ?: return false
                // 外围控件按实际屏幕行分行（用户层·共享 UI）：顶栏的返回书架在最上一行，
                // 上级目录单独一行，底栏工具一行；上下箭头跨行切换，左右只在当前行内循环。
                val rows = listOf(
                    barTargets.filter { it == FmFocusKey.Back },
                    barTargets.filter { it == FmFocusKey.Up },
                    barTargets.filter {
                        it == FmFocusKey.ViewToggle || it == FmFocusKey.SelectAll ||
                            it == FmFocusKey.Invert || it == FmFocusKey.Action
                    },
                ).filter { it.isNotEmpty() }
                val allTargets = rows.flatten()
                val currentRowIndex = rows.indexOfFirst { current in it }.coerceAtLeast(0)
                val currentColumnIndex = rows.getOrNull(currentRowIndex)?.indexOf(current)?.coerceAtLeast(0) ?: 0
                fun stepIn(row: List<FmFocusKey>, forward: Boolean): FmFocusKey {
                    if (row.isEmpty()) return current
                    val idx = row.indexOf(current)
                    if (idx < 0) return row.first()
                    return row[if (forward) (idx + 1) % row.size else (idx - 1 + row.size) % row.size]
                }
                fun land(key: FmFocusKey) {
                    fmFocusMode = true
                    fmFocusKey = key
                    handled = true
                }
                when (event.key) {
                    Key.DirectionLeft -> land(stepIn(rows[currentRowIndex], forward = false))
                    Key.DirectionRight -> land(stepIn(rows[currentRowIndex], forward = true))
                    Key.DirectionUp, Key.DirectionDown -> {
                        val forward = event.key == Key.DirectionDown
                        if (rows.size <= 1) {
                            land(stepIn(rows.firstOrNull().orEmpty(), forward))
                        } else {
                            val nextRow = if (forward) {
                                (currentRowIndex + 1) % rows.size
                            } else {
                                (currentRowIndex - 1 + rows.size) % rows.size
                            }
                            val target = rows[nextRow]
                            land(target[currentColumnIndex.coerceIn(0, target.lastIndex)])
                        }
                    }
                    Key.Tab -> land(stepIn(allTargets, forward = !event.isShiftPressed))
                    Key.Enter, Key.NumPadEnter, Key.Spacebar -> when (current) {
                        FmFocusKey.Back -> if (!busy) {
                            onClose(false)
                            handled = true
                        }
                        FmFocusKey.Up -> {
                            goUp()
                            land(FmFocusKey.Up)
                        }
                        FmFocusKey.ViewToggle -> {
                            iconView = !iconView
                            land(FmFocusKey.ViewToggle)
                        }
                        FmFocusKey.SelectAll -> {
                            selectAllCurrent()
                            land(FmFocusKey.SelectAll)
                        }
                        FmFocusKey.Invert -> {
                            invertCurrent()
                            land(FmFocusKey.Invert)
                        }
                        FmFocusKey.Action -> {
                            if (request.mode == FileManagerMode.Import) runImport() else runExport(false)
                            land(FmFocusKey.Action)
                        }
                        is FmFocusKey.Entry -> Unit
                    }
                    else -> Unit
                }
            }
            else -> {
                if (loading) return false
                val entry = (fmFocusKey as? FmFocusKey.Entry)?.path
                    ?.let { path -> entries.firstOrNull { it.path == path } }
                when (event.key) {
                    Key.DirectionLeft, Key.DirectionRight,
                    Key.DirectionUp, Key.DirectionDown,
                    Key.PageUp, Key.PageDown,
                    Key.MoveHome, Key.MoveEnd -> {
                        handled = moveContentFocus(event.key)
                    }
                    Key.Enter, Key.NumPadEnter -> if (entry != null) {
                        if (entry.isDirectory) {
                            fmFocusMode = false
                            navigateTo(entry.path)
                            handled = true
                        } else if (canToggleEntry(entry)) {
                            fmFocusMode = false
                            toggle(entry)
                            handled = true
                        }
                    }
                    Key.Spacebar -> if (entry != null && canToggleEntry(entry)) {
                        fmFocusMode = false
                        toggle(entry)
                        handled = true
                    }
                    else -> Unit
                }
            }
        }
        if (handled) kbHold = true
        return handled
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(p.panelBg)
            .then(
                // 桌面键盘入口（用户层·共享 UI）：根容器持焦点并接按键，与书架根盒
                // 同款口径；非桌面不挂，返回键仍由 BackHandler 负责。
                if (desktop) {
                    Modifier
                        .focusRequester(fmFocusRequester)
                        .focusTarget()
                        .clearKbHoldOnMove { kbHold = false }
                        .onPreviewKeyEvent { event -> fmHandleKey(event) }
                } else {
                    Modifier
                },
            )
            // 整屏吞掉点击：本页是覆盖层，空白处不能把点击漏给后面的书架/阅读页，
            // 否则点面包屑或路径文字会误触并打开一本书。子项的可点击区域仍先于这里响应。
            .clickable(interactionSource = blocker, indication = null) {},
    ) {
        Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars).background(p.barBg))
        Row(
            modifier = Modifier.fillMaxWidth().background(p.barBg).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BackChip(
                focused = fmFocusKey == FmFocusKey.Back,
                hold = kbHold,
                onHover = if (desktop) ({ fmFocusKey = FmFocusKey.Back }) else null,
            ) { if (!busy) onClose(false) }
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
            selectedCount = selectedFileCount,
            tickableFolders = tickableFolders,
            exportSourceCount = exportSourceIds.size,
            exportSourcesReady = exportSourcesReady,
            busy = busy,
            canGoUp = canGoUp,
            iconView = iconView,
            gridState = gridState,
            listState = listState,
            hold = kbHold,
            desktop = desktop,
            onToggleView = { iconView = !iconView },
            onUp = ::goUp,
            onOpen = { path ->
                // 焦点选择状态下点按不撤掉该状态：栏上焦点继续留在原处，与书架书目同口径。
                if (!fmFocusMode) fmFocusKey = FmFocusKey.Entry(path)
                navigateTo(path)
            },
            onToggle = { entry ->
                if (!fmFocusMode) fmFocusKey = FmFocusKey.Entry(entry.path)
                toggle(entry)
            },
            onSelectAll = ::selectAllCurrent,
            onInvert = ::invertCurrent,
            onAction = {
                if (request.mode == FileManagerMode.Import) runImport() else runExport(false)
            },
            focusScrim = fmFocusMode && LocalPanelFocusVisible.current,
            fmFocusKey = fmFocusKey,
            onFocusBar = { key -> fmFocusKey = key },
            onFocusEntry = { entry ->
                fmFocusMode = false
                fmFocusKey = FmFocusKey.Entry(entry.path)
            },
        )
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars).background(p.barBg))
    }

    if (overwriteConflicts.isNotEmpty()) {
        ConfirmAlertDialog(
            title = FileManagerCopy.OVERWRITE_TITLE,
            text = FileManagerCopy.OVERWRITE_MESSAGE + "\n" +
                overwriteConflicts.take(6).joinToString("\n") +
                if (overwriteConflicts.size > 6) "\n…" else "",
            confirmLabel = FileManagerCopy.CONFIRM_OVERWRITE,
            dismissLabel = FileManagerCopy.CANCEL,
            onConfirm = {
                overwriteConflicts = emptyList()
                runExport(true)
            },
            onDismiss = { overwriteConflicts = emptyList() },
            containerColor = panel.bg,
            contentColor = panel.text,
            shape = MaterialTheme.shapes.medium,
        )
    }

    importPrompt?.let { prompt ->
        ImportConfirmDialog(
            prompt = prompt,
            p = p,
            panel = panel,
            onCancel = {
                importPrompt?.files?.forEach { host.deleteTempUpload(it) }
                importPrompt = null
            },
            onImportAll = {
                importPrompt = null
                val current = stack.lastOrNull().orEmpty()
                val replace = (prompt.inspection.newer + prompt.inspection.older).map { it.path }.toSet()
                scope.launch {
                    beginOperation(
                        request.title,
                        FileManagerCopy.importing(0, prompt.files.size),
                        0,
                        prompt.files.size,
                    )
                    importFiles(prompt.files, replace, current)
                }
            },
        )
    }

    operation?.let { state ->
        FileOperationProgressDialog(
            state = state,
            p = p,
            panel = panel,
            onDone = ::dismissOperation,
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
    canGoUp: Boolean,
    iconView: Boolean,
    gridState: LazyGridState,
    listState: LazyListState,
    hold: Boolean,
    desktop: Boolean,
    onToggleView: () -> Unit,
    onUp: () -> Unit,
    onOpen: (String) -> Unit,
    onToggle: (FsEntry) -> Unit,
    onSelectAll: () -> Unit,
    onInvert: () -> Unit,
    onAction: () -> Unit,
    focusScrim: Boolean = false,
    fmFocusKey: FmFocusKey? = null,
    onFocusBar: (FmFocusKey) -> Unit = {},
    onFocusEntry: (FsEntry) -> Unit = {},
) {
    val current = stack.lastOrNull()
    val importMode = request.mode == FileManagerMode.Import
    // 导入模式下每条该不该画勾选标记：桌面只有「没有可见子目录、且这一层确实有可导入文件」的目录
    // 才画——勾它就是导入这一层，有子目录的目录勾了等于隐式递归整棵树，不提供这种勾选。
    fun showTick(entry: FsEntry): Boolean = importMode &&
        (!entry.isDirectory || host.importFiltersDirectories || entry.path in tickableFolders)
    val folderIcon = rememberFolderIcon()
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
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .systemHover(
                            active = fmFocusKey == FmFocusKey.Up,
                            shape = RoundedCornerShape(6.dp),
                            hold = hold,
                            onHover = if (desktop) {
                                ({ onFocusBar(FmFocusKey.Up) })
                            } else {
                                null
                            },
                        )
                        .plainClickable(onClick = onUp),
                    contentAlignment = Alignment.Center,
                ) {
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
                    FileManagerCopy.exportingSources(exportSourceCount, request.kind)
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
                    state = gridState,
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
                            focused = fmFocusKey == FmFocusKey.Entry(entry.path),
                            hold = hold,
                            onHover = if (desktop) {
                                ({ onFocusEntry(entry) })
                            } else {
                                null
                            },
                            onToggle = { onToggle(entry) },
                            onOpen = { onOpen(entry.path) },
                        )
                    }
                }
                else -> LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    listItems(entries, key = { it.path }) { entry ->
                        EntryRow(
                            entry = entry,
                            state = selectStates[entry.path] ?: SelectState.None,
                            selectable = isSelectable(entry, request),
                            showCheckbox = showTick(entry),
                            folderIcon = folderIcon,
                            host = host,
                            p = p,
                            focused = fmFocusKey == FmFocusKey.Entry(entry.path),
                            hold = hold,
                            onHover = if (desktop) {
                                ({ onFocusEntry(entry) })
                            } else {
                                null
                            },
                            onToggle = { onToggle(entry) },
                            onOpen = { onOpen(entry.path) },
                        )
                    }
                }
            }
            if (!loading && entries.isNotEmpty()) {
                if (iconView) {
                    OverlayScrollbar(
                        gridState = gridState,
                        itemCount = entries.size,
                        color = p.panelFg.copy(alpha = 0.30f),
                        modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
                    )
                } else {
                    OverlayScrollbar(
                        listState = listState,
                        itemCount = entries.size,
                        color = p.panelFg.copy(alpha = 0.30f),
                        modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
                    )
                }
            }
            // 焦点选择生效时给中间内容区加遮罩（用户层·共享 UI）：与书架、阅读页书页
            // 遮罩同一口径，按界面配色深浅取反色，只盖中间文件列表，不盖上箭头行与
            // 底栏；无指针处理，点按与滚动照常穿透。
            if (focusScrim) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(uiScrimColor(p.dark).copy(alpha = UiScrimAlpha)),
                )
            }
        }

        Column(modifier = Modifier.fillMaxWidth().background(p.barBg)) {
            Row(modifier = Modifier.fillMaxWidth().height(56.dp)) {
                BottomBarToolItem(
                    icon = if (iconView) ShelfIcons.GridView else ShelfIcons.ListView,
                    label = if (iconView) FileManagerCopy.VIEW_GRID else FileManagerCopy.VIEW_LIST,
                    enabled = !busy,
                    focused = fmFocusKey == FmFocusKey.ViewToggle,
                    hold = hold,
                    onHover = if (desktop) {
                        { onFocusBar(FmFocusKey.ViewToggle) }
                    } else {
                        null
                    },
                    onClick = onToggleView,
                )
                if (importMode) {
                    BottomBarToolItem(
                        icon = ShelfIcons.SelectAll,
                        label = FileManagerCopy.SELECT_ALL,
                        enabled = !busy,
                        focused = fmFocusKey == FmFocusKey.SelectAll,
                        hold = hold,
                        onHover = if (desktop) {
                            { onFocusBar(FmFocusKey.SelectAll) }
                        } else {
                            null
                        },
                        onClick = onSelectAll,
                    )
                    BottomBarToolItem(
                        icon = ShelfIcons.Invert,
                        label = FileManagerCopy.INVERT,
                        enabled = !busy,
                        focused = fmFocusKey == FmFocusKey.Invert,
                        hold = hold,
                        onHover = if (desktop) {
                            { onFocusBar(FmFocusKey.Invert) }
                        } else {
                            null
                        },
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
                    focused = fmFocusKey == FmFocusKey.Action,
                    hold = hold,
                    onHover = if (desktop) {
                        { onFocusBar(FmFocusKey.Action) }
                    } else {
                        null
                    },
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
    folderIcon: ImageBitmap,
    host: FileManagerHost,
    p: AppPalette,
    focused: Boolean = false,
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
) {
    val cover by produceState<ImageBitmap?>(initialValue = null, entry.path) {
        value = if (entry.isDirectory) null else host.coverForPath(entry.path)
    }
    // 目录行只负责进入下一级；文件行整行可切换选中。选中反馈是橙色描边 + 封面遮罩。
    // 点按不出 Material ripple：ripple 只会压一层慢半拍的动画（与面板各行一致，
    // 统一 indication = null）。目录仍保留一个方形勾选框作为选中入口，文件靠整行点按。
    val rowEnabled = entry.isDirectory || selectable
    val rowClick = when {
        entry.isDirectory -> Modifier.plainClickable { onOpen() }
        selectable -> Modifier.plainClickable { onToggle() }
        else -> Modifier
    }
    // 选中反馈：整行套橙色粗框，封面再压一层暗色遮罩；不再用「实心圆 + 打勾」，
    // 封面本色与选中色接近时也一眼能看出。半选目录遮罩与描边都淡一档。
    val selectedVisual = showCheckbox && state != SelectState.None
    val partial = state == SelectState.Partial
    val rowShape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .systemHover(
                active = focused,
                shape = rowShape,
                rest = if (selectedVisual) p.pressed else Color.Transparent,
                enabled = rowEnabled,
                hold = hold,
                onHover = onHover,
            )
            .then(
                if (selectedVisual) {
                    Modifier.selectionFrame(
                        cornerRadius = 10.dp,
                        color = if (partial) SelectionOrange.copy(alpha = 0.55f) else SelectionOrange,
                    )
                } else {
                    Modifier
                }
            )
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
                entry.isDirectory -> FolderArt(folderIcon, 32.dp)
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
            if (selectedVisual) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(if (partial) PartialSelectScrim else SelectScrim),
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
        if (entry.isDirectory && showCheckbox) {
            FolderSelectToggle(state = state, p = p, onClick = onToggle, hold = hold, onHover = onHover)
        }
        if (entry.isDirectory) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .systemHover(active = false, shape = RoundedCornerShape(6.dp), hold = hold, onHover = onHover)
                    .plainClickable(onClick = onOpen),
                contentAlignment = Alignment.Center,
            ) {
                Icon(AppIcons.ChevronRight, contentDescription = FileManagerCopy.ENTER_FOLDER, tint = p.panelMuted)
            }
        }
    }
}

/**
 * 图标模式：目录给大图标，文件给书籍封面（字体没有封面就回退文件图标）。
 * 交互规则与列表一致：目录点按进入下一级、左上角方形选框切换选中；文件整格切换选中。
 * 选中态统一为整格暗色遮罩 + 橙色粗框，不再依赖封面上的圆形勾选标记。
 */
@Composable
private fun EntryGridCell(
    entry: FsEntry,
    state: SelectState,
    selectable: Boolean,
    showCheckbox: Boolean,
    folderIcon: ImageBitmap,
    host: FileManagerHost,
    p: AppPalette,
    focused: Boolean = false,
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
) {
    val cover by produceState<ImageBitmap?>(initialValue = null, entry.path) {
        value = if (entry.isDirectory) null else host.coverForPath(entry.path)
    }
    val coverImage = cover
    val cellEnabled = entry.isDirectory || selectable
    val cellClick = when {
        entry.isDirectory -> Modifier.plainClickable { onOpen() }
        selectable -> Modifier.plainClickable { onToggle() }
        else -> Modifier
    }
    // 选中反馈：整格（封面 + 书名）压一层暗色遮罩，外面再套橙色粗框；
    // 不再用「实心圆 + 打勾」，封面本色与选中色接近时也能一眼看出。
    // 半选目录（子树里只有部分文件被选中）遮罩与描边都淡一档，与全选区分。
    val selectedVisual = showCheckbox && state != SelectState.None
    val partial = state == SelectState.Partial
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (selectedVisual) {
                    Modifier
                        .selectionFrame(
                            cornerRadius = 8.dp,
                            color = if (partial) SelectionOrange.copy(alpha = 0.55f) else SelectionOrange,
                        )
                        .drawWithContent {
                            drawContent()
                            drawRoundRect(
                                color = if (partial) PartialSelectScrim else SelectScrim,
                                cornerRadius = CornerRadius(8.dp.toPx()),
                            )
                        }
                } else {
                    Modifier
                }
            )
            .systemHoverTint(
                active = focused,
                shape = shape,
                enabled = cellEnabled,
                hold = hold,
                onHover = onHover,
            )
            .then(cellClick)
            .padding(2.dp),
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
                entry.isDirectory -> FolderArt(folderIcon, 52.dp)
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
            if (entry.isDirectory && showCheckbox) {
                FolderSelectToggle(
                    state = state,
                    p = p,
                    onClick = onToggle,
                    hold = hold,
                    onHover = onHover,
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


/** 打包的 Fluent Emoji 3D 文件夹图标：自带彩色，不套主题着色。 */
@Composable
private fun FolderArt(folderIcon: ImageBitmap, size: Dp) {
    Image(
        bitmap = folderIcon,
        contentDescription = null,
        modifier = Modifier.size(size),
    )
}

/** 全选遮罩：约 38% 黑，压暗封面与书名，封面本色和选中橙色接近时也能分辨。 */
private val SelectScrim = Color(0x61000000)

/** 半选遮罩：约 24% 黑；配合半透明橙色描边，与全选区分。 */
private val PartialSelectScrim = Color(0x3D000000)

/**
 * 目录专用的方形勾选框：目录点按是进入下一级，需要一个单独的选中入口。
 * 用方形（而不是原来的实心圆 + 打勾）与书籍的「遮罩 + 橙框」区分，且不盖在封面判色上。
 * 外圈保留 40dp 触控范围，视觉方块 22dp。
 */
@Composable
private fun FolderSelectToggle(
    state: SelectState,
    p: AppPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
) {
    val fill = when (state) {
        SelectState.All -> p.accent
        SelectState.Partial -> if (p.dark) Color(0xFF8E8E93) else Color(0xFFB8B2A8)
        SelectState.None -> Color.Transparent
    }
    val tickShape = RoundedCornerShape(5.dp)
    Box(
        modifier = modifier
            .size(40.dp)
            .clip(RoundedCornerShape(10.dp))
            .systemHover(active = false, shape = RoundedCornerShape(10.dp), hold = hold, onHover = onHover)
            .plainClickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(tickShape)
                .background(fill)
                .then(if (state == SelectState.None) Modifier.border(1.5.dp, p.panelBorder, tickShape) else Modifier),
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

/** 导入/导出的进度弹窗：运行中不可关闭，完成后在弹窗内展示结果与「完成」按钮。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileOperationProgressDialog(
    state: FileOperationProgress,
    p: AppPalette,
    panel: Palette,
    onDone: () -> Unit,
) {
    val fraction = when {
        state.result != null -> 1f
        state.total > 0 -> (state.done.toFloat() / state.total).coerceIn(0f, 1f)
        else -> 0f
    }
    val done = state.result != null
    val keys = rememberDialogKeys(initialIndex = 0)
    keys.keyHandler = { event ->
        if (!done) {
            false
        } else {
            when (event.key) {
                Key.Escape, Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                    onDone()
                    true
                }
                else -> false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (done) onDone() },
        modifier = keys.rootModifier(),
        containerColor = panel.bg,
        titleContentColor = panel.text,
        textContentColor = panel.text,
        shape = MaterialTheme.shapes.medium,
        title = { Text(state.title, fontSize = 16.sp, fontWeight = FontWeight.Medium) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = state.result ?: state.step,
                    color = if (state.result != null && state.failed) Color(0xFFC0392B) else p.panelFg,
                    fontSize = 14.sp,
                )
                Spacer(Modifier.height(14.dp))
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                    color = p.accent,
                    trackColor = panel.borderSoft,
                )
                if (state.result == null) {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (state.total > 0) "${state.done}/${state.total}" else "",
                            color = p.panelMuted,
                            fontSize = 12.sp,
                        )
                        Text(
                            text = "${(fraction * 100).roundToInt()}%",
                            color = p.panelMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (done) {
                DialogTextButton(
                    label = FileManagerCopy.DONE,
                    onClick = onDone,
                    active = true,
                    p = p,
                    hold = keys.kbHold,
                    onHover = { keys.hoverAt(0) },
                )
            }
        },
    )
}

private fun parentDirectoryPath(path: String): String? {
    val trimmed = path.trimEnd('/', '\\')
    val idx = trimmed.lastIndexOfAny(charArrayOf('/', '\\'))
    if (idx < 0) return null
    val parent = trimmed.substring(0, idx + 1)
    return if (parent == path) null else parent
}

/** 导入前对照书库的确认框：提示重复数量与合并/覆盖提醒，确认后全部导入。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImportConfirmDialog(
    prompt: ImportPromptState,
    p: AppPalette,
    panel: Palette,
    onCancel: () -> Unit,
    onImportAll: () -> Unit,
) {
    val inspection = prompt.inspection
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }
    val duplicates = inspection.newer + inspection.older
    val fresh = inspection.fresh
    val controls = buildList {
        if (duplicates.isNotEmpty()) add("dup")
        if (fresh.isNotEmpty()) add("fresh")
        add("import")
        add("cancel")
    }
    val keys = rememberDialogKeys(initialIndex = controls.lastIndex)
    val current = controls[keys.activeIndex.coerceIn(0, controls.lastIndex)]
    val scrollState = rememberScrollState()
    // 实际屏幕行：重复组、新增组各占一行，底部「导入 / 取消」同一行。
    val rows: List<List<String>> = buildList {
        if (duplicates.isNotEmpty()) add(listOf("dup"))
        if (fresh.isNotEmpty()) add(listOf("fresh"))
        add(listOf("import", "cancel"))
    }
    keys.keyHandler = { event ->
        when (event.key) {
            Key.Escape -> {
                onCancel()
                true
            }
            Key.Tab -> {
                keys.move(if (event.isShiftPressed) -1 else 1, controls.size)
                true
            }
            Key.DirectionLeft, Key.DirectionRight -> {
                val rowIndex = rows.indexOfFirst { current in it }.coerceAtLeast(0)
                val row = rows.getOrNull(rowIndex).orEmpty()
                if (row.size > 1) {
                    val idx = row.indexOf(current).coerceAtLeast(0)
                    val step = if (event.key == Key.DirectionLeft) -1 else 1
                    keys.activeIndex = controls.indexOf(row[(idx + step + row.size) % row.size])
                }
                true
            }
            Key.DirectionUp, Key.DirectionDown -> {
                val forward = event.key == Key.DirectionDown
                val rowIndex = rows.indexOfFirst { current in it }.coerceAtLeast(0)
                val col = rows.getOrNull(rowIndex)?.indexOf(current)?.coerceAtLeast(0) ?: 0
                val nextRowIndex = ((rowIndex + if (forward) 1 else -1) + rows.size) % rows.size
                val targetRow = rows[nextRowIndex]
                keys.activeIndex = controls.indexOf(targetRow[col.coerceIn(0, targetRow.lastIndex)])
                true
            }
            Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                when (current) {
                    "dup" -> expanded = if ("dup" in expanded) expanded - "dup" else expanded + "dup"
                    "fresh" -> expanded = if ("fresh" in expanded) expanded - "fresh" else expanded + "fresh"
                    "import" -> onImportAll()
                    "cancel" -> onCancel()
                }
                true
            }
            else -> false
        }
    }
    AlertDialog(
        onDismissRequest = onCancel,
    ) {
        Surface(
            color = panel.bg,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .widthIn(max = AppDialogMaxWidth)
                .then(keys.rootModifier()),
        ) {
            Column(modifier = Modifier.padding(vertical = 12.dp)) {
                Text(
                    text = FileManagerCopy.IMPORT_CONFIRM_TITLE,
                    color = panel.text,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                Spacer(Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .heightIn(max = 320.dp),
                ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState),
                ) {
                    val paragraphs = FileManagerCopy.importDuplicateSummary(prompt.files.size, duplicates.size)
                        .split("\n\n")
                    paragraphs.forEachIndexed { index, paragraph ->
                        if (index > 0) Spacer(Modifier.height(8.dp))
                        Text(
                            text = paragraph,
                            color = p.panelFg,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            fontWeight = if (index == paragraphs.lastIndex) FontWeight.Bold else FontWeight.Normal,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    val dupIndex = controls.indexOf("dup")
                    val freshIndex = controls.indexOf("fresh")
                    ImportGroup(
                        label = FileManagerCopy.importDuplicateGroup(duplicates.size),
                        items = duplicates,
                        expanded = "dup" in expanded,
                        focused = current == "dup",
                        p = p,
                        hold = keys.kbHold,
                        onHover = { keys.hoverAt(dupIndex) },
                        onToggle = {
                            keys.activeIndex = dupIndex
                            expanded = if ("dup" in expanded) expanded - "dup" else expanded + "dup"
                        },
                    )
                    ImportGroup(
                        label = FileManagerCopy.importFreshGroup(fresh.size),
                        items = fresh,
                        expanded = "fresh" in expanded,
                        focused = current == "fresh",
                        p = p,
                        hold = keys.kbHold,
                        onHover = { keys.hoverAt(freshIndex) },
                        onToggle = {
                            keys.activeIndex = freshIndex
                            expanded = if ("fresh" in expanded) expanded - "fresh" else expanded + "fresh"
                        },
                    )
                }
                OverlayScrollbar(
                    scrollState = scrollState,
                    color = p.panelFg.copy(alpha = 0.30f),
                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
                )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val importIndex = controls.indexOf("import")
                    val cancelIndex = controls.indexOf("cancel")
                    DialogButton(
                        onClick = {
                            keys.activeIndex = importIndex
                            onImportAll()
                        },
                        active = current == "import",
                        p = p,
                        hold = keys.kbHold,
                        onHover = { keys.hoverAt(importIndex) },
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Icon(AppIcons.CheckCircle, contentDescription = null, tint = p.panelFg, modifier = Modifier.size(20.dp))
                            Text(FileManagerCopy.IMPORT_CONFIRM, color = p.panelFg)
                        }
                    }
                    DialogButton(
                        onClick = {
                            keys.activeIndex = cancelIndex
                            onCancel()
                        },
                        active = current == "cancel",
                        p = p,
                        hold = keys.kbHold,
                        onHover = { keys.hoverAt(cancelIndex) },
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Icon(AppIcons.Cancel, contentDescription = null, tint = p.panelFg, modifier = Modifier.size(20.dp))
                            Text(FileManagerCopy.CANCEL, color = p.panelFg)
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
    focused: Boolean,
    p: AppPalette,
    hold: Boolean = false,
    onHover: () -> Unit = {},
    onToggle: () -> Unit,
) {
    if (items.isEmpty()) return
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .panelFocus(focused)
                .focusHover(hold = hold, onHover = onHover)
                .plainClickable(onClick = onToggle)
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
