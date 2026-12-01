package orilumn.reader.ui.filemanager

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.backhandler.BackHandler
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import orilumn.reader.net.FileTransferServer
import orilumn.reader.net.TransferFile
import orilumn.reader.ui.icons.AppIcons
import orilumn.reader.ui.theme.AppPalette
import orilumn.reader.ui.theme.appPalette
import kotlin.random.Random

private const val TAB_LOCAL = 0
private const val TAB_WIFI = 1

/**
 * 应用内文件管理器（用户层·共享 UI）。
 *
 * 一次调用只做一件事：[request] 锁定的方向与类型在页面内不可切换；本页只负责
 * 目录浏览、多选、文件夹开关、上次目录与 Wi-Fi 分页，导入/导出与持久化交给 [FileManagerHost]。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun FileManagerScreen(
    request: FileManagerRequest,
    host: FileManagerHost,
    onClose: (resultMessage: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = appPalette()
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(TAB_LOCAL) }
    var stack by remember { mutableStateOf<List<String>>(emptyList()) }
    var entries by remember { mutableStateOf<List<FsEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var folderMode by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var progressText by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var overwriteConflicts by remember { mutableStateOf<List<String>>(emptyList()) }
    var permissionEpoch by remember { mutableStateOf(0) }
    /** 已把用户送去授权页，等权限状态变化后自动重列根目录。 */
    var waitingForAccess by remember { mutableStateOf(false) }
    var initialized by remember { mutableStateOf(false) }

    // 首次进入：该方向有上次目录且还能打开就直达，否则停在平台根列表。
    LaunchedEffect(Unit) {
        val last = host.loadLastDirectory(request.mode)
        if (last != null && host.isAccessibleDirectory(last)) stack = listOf(last)
        initialized = true
    }

    LaunchedEffect(stack, tab, permissionEpoch, initialized) {
        if (!initialized || tab != TAB_LOCAL) return@LaunchedEffect
        loading = true
        entries = sortFsEntries(
            if (stack.isEmpty()) host.roots() else host.listDirectory(stack.last()),
        )
        loading = false
    }

    // 授权页在另一个 Activity/设置里，回来时权限状态没有回调；短暂轮询到变化后重列根目录。
    LaunchedEffect(waitingForAccess) {
        if (!waitingForAccess) return@LaunchedEffect
        while (host.needsAllFilesAccess()) delay(500)
        waitingForAccess = false
        permissionEpoch++
    }

    fun navigateTo(dir: String) {
        stack = stack + dir
        selected = emptySet()
        message = null
    }

    fun goUp() {
        if (stack.isEmpty()) return
        stack = stack.dropLast(1)
        selected = emptySet()
        message = null
    }

    fun toggle(path: String) {
        selected = if (path in selected) selected - path else selected + path
    }

    fun rememberDir(directory: String) {
        host.saveLastDirectory(request.mode, directory)
    }

    fun runImport() {
        if (busy || selected.isEmpty()) return
        val picked = selected.toList()
        val current = stack.lastOrNull().orEmpty()
        scope.launch {
            busy = true
            message = null
            val scan = if (folderMode) {
                progressText = "正在扫描所选文件夹…"
                scanFoldersForImport(picked, request.kind, { host.listDirectory(it) })
            } else {
                filterImportFiles(picked, request.kind)
            }
            if (scan.files.isEmpty()) {
                busy = false
                progressText = ""
                message = if (scan.truncated) {
                    "所选文件夹超过 200 个文件或 512 MiB 上限，请改选更小的文件夹"
                } else {
                    "所选内容里没有可导入的${request.kind.label}文件"
                }
                return@launch
            }
            progressText = "正在导入 0/${scan.files.size}"
            val outcome = host.importPaths(request.kind, scan.files) { done, total ->
                progressText = "正在导入 $done/$total"
            }
            busy = false
            progressText = ""
            val merged = outcome.copy(skipped = outcome.skipped + scan.skipped)
            if (merged.imported > 0) {
                rememberDir(rememberedDirectory(picked, folderMode, current))
                onClose(importSummary(merged))
            } else {
                message = importSummary(merged)
            }
        }
    }

    fun runExport(overwrite: Boolean) {
        if (busy || exportFileModeBlocked(request)) return
        if (request.mode != FileManagerMode.Export) return
        val destinations = if (folderMode) selected.toList() else listOf(stack.lastOrNull().orEmpty())
        if (destinations.isEmpty() || destinations.any { it.isBlank() }) return
        scope.launch {
            busy = true
            message = null
            overwriteConflicts = emptyList()
            progressText = "正在导出…"
            val outcome = host.exportSources(request, destinations, overwrite) { done, total ->
                progressText = "正在导出 $done/$total"
            }
            busy = false
            progressText = ""
            when {
                outcome.hasConflicts -> overwriteConflicts = outcome.conflicts
                outcome.written + outcome.overwritten > 0 -> {
                    rememberDir(destinations.first())
                    onClose(exportSummary(outcome))
                }
                else -> message = exportSummary(outcome)
            }
        }
    }

    BackHandler(enabled = true) { onClose(null) }

    Column(
        modifier = modifier.fillMaxSize().background(p.panelBg),
    ) {
        Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars).background(p.barBg))
        Row(
            modifier = Modifier.fillMaxWidth().height(52.dp).background(p.barBg).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { onClose(null) }) {
                Icon(AppIcons.ArrowBack, contentDescription = "关闭文件管理器", tint = p.barFg)
            }
            Text(
                text = request.title,
                color = p.barFg,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(12.dp))
            Row(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                TabButton("本地", tab == TAB_LOCAL) { tab = TAB_LOCAL }
                TabButton("Wi-Fi", tab == TAB_WIFI) { tab = TAB_WIFI }
            }
        }
        if (tab == TAB_LOCAL) {
            LocalPage(
                request = request,
                host = host,
                p = p,
                stack = stack,
                entries = entries,
                loading = loading,
                selected = selected,
                folderMode = folderMode,
                busy = busy,
                progressText = progressText,
                message = message,
                onFolderModeChange = {
                    folderMode = it
                    selected = emptySet()
                },
                onUp = ::goUp,
                onOpen = ::navigateTo,
                onToggle = ::toggle,
                onRequestPermission = {
                    host.requestAllFilesAccess()
                    waitingForAccess = true
                },
                onAction = {
                    if (request.mode == FileManagerMode.Import) runImport() else runExport(false)
                },
            )
        } else {
            WifiPage(request = request, host = host, p = p)
        }
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars).background(p.barBg))
    }

    if (overwriteConflicts.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { overwriteConflicts = emptyList() },
            title = { Text("目标位置存在同名文件") },
            text = {
                Text(
                    "以下 ${overwriteConflicts.size} 个文件已存在或本批内重名，继续会覆盖：\n" +
                        overwriteConflicts.take(6).joinToString("\n") +
                        if (overwriteConflicts.size > 6) "\n…" else "",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    overwriteConflicts = emptyList()
                    runExport(true)
                }) { Text("覆盖") }
            },
            dismissButton = {
                TextButton(onClick = { overwriteConflicts = emptyList() }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun TabButton(text: String, active: Boolean, onClick: () -> Unit) {
    val p = appPalette()
    Box(
        modifier = Modifier
            .padding(horizontal = 3.dp)
            .height(32.dp)
            .background(
                if (active) p.accent else Color.Transparent,
                RoundedCornerShape(8.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (active) Color(0xFF1C1C1E) else p.barFg,
            fontSize = 14.sp,
            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
        )
    }
}

@Composable
private fun LocalPage(
    request: FileManagerRequest,
    host: FileManagerHost,
    p: AppPalette,
    stack: List<String>,
    entries: List<FsEntry>,
    loading: Boolean,
    selected: Set<String>,
    folderMode: Boolean,
    busy: Boolean,
    progressText: String,
    message: String?,
    onFolderModeChange: (Boolean) -> Unit,
    onUp: () -> Unit,
    onOpen: (String) -> Unit,
    onToggle: (String) -> Unit,
    onRequestPermission: () -> Unit,
    onAction: () -> Unit,
) {
    val current = stack.lastOrNull()
    val blocked = exportFileModeBlocked(request)

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onUp, enabled = stack.isNotEmpty()) {
                Icon(
                    AppIcons.ChevronLeft,
                    contentDescription = "上一级",
                    tint = if (stack.isEmpty()) p.panelMuted else p.panelFg,
                )
            }
            Text(
                text = current?.let { leafName(it).ifBlank { it } } ?: "根目录",
                color = p.panelFg,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text("文件夹模式", color = p.panelMuted, fontSize = 13.sp)
            Spacer(Modifier.width(6.dp))
            Switch(
                checked = folderMode,
                onCheckedChange = onFolderModeChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color(0xFF1C1C1E),
                    checkedTrackColor = p.accent,
                ),
            )
        }
        if (current != null) {
            Text(
                text = current,
                color = p.panelMuted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 56.dp, vertical = 2.dp),
            )
        }
        if (request.mode == FileManagerMode.Export && request.sourceIds.isNotEmpty()) {
            Text(
                text = "将导出 ${request.sourceIds.size} 个${request.kind.label}",
                color = p.panelMuted,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 56.dp, vertical = 2.dp),
            )
        }
        if (host.needsAllFilesAccess()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "尚未授予全盘文件权限，目前只能浏览应用私有目录。",
                    color = p.panelMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRequestPermission) { Text("去授权") }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = p.accent)
                }
                entries.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("这个目录是空的", color = p.panelMuted, fontSize = 14.sp)
                }
                else -> LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(entries, key = { it.path }) { entry ->
                        val selectable = isSelectable(entry, folderMode, request.kind)
                        EntryRow(
                            entry = entry,
                            isSelected = entry.path in selected,
                            selectable = selectable,
                            p = p,
                            onToggle = { onToggle(entry.path) },
                            onOpen = { onOpen(entry.path) },
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth().background(p.barBg).padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
            if (blocked) {
                Text(
                    "一次只能导出一个${request.kind.label}；要导出多个请打开文件夹模式并选择目标文件夹。",
                    color = p.panelMuted,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(4.dp))
            }
            if (progressText.isNotEmpty()) {
                Text(progressText, color = p.panelMuted, fontSize = 12.sp)
                Spacer(Modifier.height(4.dp))
            }
            if (message != null) {
                Text(message, color = Color(0xFFC0392B), fontSize = 12.sp)
                Spacer(Modifier.height(4.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (folderMode) "已选 ${selected.size} 个文件夹" else "已选 ${selected.size} 个文件",
                    color = p.panelFg,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onAction,
                    enabled = !busy && !blocked && if (request.mode == FileManagerMode.Export && !folderMode) {
                        stack.isNotEmpty()
                    } else {
                        selected.isNotEmpty()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = p.accent,
                        contentColor = Color(0xFF1C1C1E),
                        disabledContainerColor = p.placeholderBg,
                        disabledContentColor = p.placeholderFg,
                    ),
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = Color(0xFF1C1C1E),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(actionLabel(request, folderMode, selected.size), fontSize = 14.sp)
                }
            }
        }
    }
}

@Composable
private fun EntryRow(
    entry: FsEntry,
    isSelected: Boolean,
    selectable: Boolean,
    p: AppPalette,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { if (selectable) onToggle() else if (entry.isDirectory) onOpen() }
            .background(if (isSelected) p.pressed else Color.Transparent)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectable) {
            Checkbox(
                checked = isSelected,
                onCheckedChange = { onToggle() },
                colors = CheckboxDefaults.colors(
                    checkedColor = p.accent,
                    checkmarkColor = Color(0xFF1C1C1E),
                    uncheckedColor = p.panelBorder,
                ),
            )
            Spacer(Modifier.width(2.dp))
        } else {
            Spacer(Modifier.width(12.dp))
        }
        Icon(
            imageVector = if (entry.isDirectory) AppIcons.Folder else AppIcons.File,
            contentDescription = null,
            tint = if (entry.isDirectory) p.accent else p.panelMuted,
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.width(12.dp))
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
        if (entry.isDirectory) {
            IconButton(onClick = onOpen, modifier = Modifier.size(36.dp)) {
                Icon(AppIcons.ChevronRight, contentDescription = "进入文件夹", tint = p.panelMuted)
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
 * Wi-Fi 分页：本机起服务，电脑浏览器上传/下载；方向与类型严格继承本次调用。
 * 页面离开即停服并清理暂存目录。
 */
@Composable
private fun WifiPage(request: FileManagerRequest, host: FileManagerHost, p: AppPalette) {
    val scope = rememberCoroutineScope()
    val token = remember { Random.nextLong().toULong().toString(16) }
    var address by remember { mutableStateOf<String?>(null) }
    var startFailed by remember { mutableStateOf(false) }
    var receiptCount by remember { mutableStateOf(0) }
    var note by remember { mutableStateOf<String?>(null) }
    val server = remember(request, host) {
        FileTransferServer(
            uploadDirPath = host.transferTempDir(),
            token = token,
            title = request.title,
            acceptExtensions = request.kind.extensions,
            uploadEnabled = request.mode == FileManagerMode.Import,
            onUpload = { _, path ->
                scope.launch {
                    val outcome = host.importPaths(request.kind, listOf(path))
                    if (outcome.imported > 0) {
                        receiptCount++
                    } else {
                        note = importSummary(outcome)
                    }
                }
            },
            listDownloads = {
                if (request.mode == FileManagerMode.Export) {
                    host.sources(request).map { TransferFile(it.id, it.fileName, it.sizeBytes) }
                } else {
                    emptyList()
                }
            },
            readDownload = { id -> host.sourcePath(request, id) },
        )
    }
    DisposableEffect(server) {
        val a = server.start()
        if (a == null) startFailed = true else address = a
        onDispose { server.stop() }
    }

    val p2 = p
    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(
            "电脑与当前设备连接同一个 Wi-Fi，在电脑浏览器打开下面的地址：",
            color = p2.panelFg,
            fontSize = 14.sp,
        )
        Spacer(Modifier.height(10.dp))
        when {
            startFailed -> Text(
                "启动服务失败：请确认设备已连接到 Wi-Fi，然后重新打开本页。",
                color = Color(0xFFC0392B),
                fontSize = 14.sp,
            )
            address == null -> Text("正在启动服务…", color = p2.panelMuted, fontSize = 14.sp)
            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(p2.placeholderBg, RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Text("http://$address/?t=$token", color = p2.panelFg, fontSize = 16.sp)
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    if (request.mode == FileManagerMode.Import) {
                        "只接受 ." + request.kind.extensions.joinToString(" / .") + " 文件，可多选；上传后直接进入${request.kind.label}库。"
                    } else {
                        "页面只列出本次要导出的${request.kind.label}，点击即可下载。"
                    },
                    color = p2.panelMuted,
                    fontSize = 12.sp,
                )
                if (request.mode == FileManagerMode.Import && receiptCount > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text("已导入 $receiptCount 个文件", color = p2.accent, fontSize = 12.sp)
                }
                note?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = Color(0xFFC0392B), fontSize = 12.sp)
                }
            }
        }
    }
}
