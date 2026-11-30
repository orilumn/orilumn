package orilumn.reader.ui.shelf

import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import kotlinx.coroutines.launch
import orilumn.reader.ui.icons.AppIcons
import orilumn.reader.ui.reader.BarIcons
import orilumn.reader.ui.reader.SwipeAction
import orilumn.reader.ui.reader.SwipeActionTone
import orilumn.reader.ui.reader.SwipeRevealRow
import orilumn.reader.ui.theme.ColorThemeMode
import orilumn.reader.ui.theme.appPalette

/** 「重复图书」弹窗数据：聚合的重复项 + 此前已完成的成功/失败计数。 */
private data class DupPromptState(
    val items: List<Pair<PlatformFile, String>>,
    val priorOk: Int,
    val priorFail: Int,
)

/**
 * 书架主界面（自含状态）：书目列表/封面/删除/排序 + 导入入口（FileKit 跨平台文件选择）。
 *
 * 数据与宿主绑定能力经 [ShelfRepository]/[ShelfHost] 注入，本组件全部代码位于 commonMain，
 * Android/桌面宿主均可直接挂载。
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
fun ShelfScreen(
    repository: ShelfRepository,
    host: ShelfHost,
    snackbarHostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    initialSort: ShelfSort = ShelfSort.Added,
    initialView: ShelfView = ShelfView.Grid,
    onPersistSort: (ShelfSort) -> Unit = {},
    onPersistView: (ShelfView) -> Unit = {},
    colorTheme: ColorThemeMode = ColorThemeMode.System,
    onColorThemeChange: (ColorThemeMode) -> Unit = {},
    screenClass: ShelfScreenClass = ShelfScreenClass.Desktop,
    shelfCoverSize: Int = 50,
    onShelfCoverSizeChange: (Int) -> Unit = {},
) {
    val p = appPalette()
    var settingsOpen by remember { mutableStateOf(false) }
    // 抽屉打开时底层书架整体不可交互：遮罩挡住指针，这里同时关掉按钮/书目的点击与键盘焦点。
    val shelfInteractive = !settingsOpen
    var viewName by rememberSaveable { mutableStateOf(initialView.name) }
    var sortName by rememberSaveable { mutableStateOf(initialSort.name) }
    // 拖动时先改本地预览，松手/步进才落盘；宿主改了档位（例如外部恢复设置）时同步过来。
    var coverSize by remember(shelfCoverSize) { mutableStateOf(shelfCoverSize) }
    val coverWidth = shelfCoverWidth(screenClass, coverSize)
    var editMode by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(emptySet<Long>()) }
    // 分组筛选：-1 全部，0 未分组，正数 = 用户标签 id。
    var tagFilterId by rememberSaveable { mutableStateOf(ShelfTagFilter.All) }
    var tagMenuExpanded by remember { mutableStateOf(false) }
    var openTagKey by remember { mutableStateOf<String?>(null) }
    // 导入中（逐本导入时驱动顶部进度提示；多选导入不再“首本无响应”）
    var importing by remember { mutableStateOf(false) }
    var importProgress by remember { mutableStateOf("") }
    // 导入重复聚合弹窗
    var dupPrompt by remember { mutableStateOf<DupPromptState?>(null) }
    // 删除确认弹窗：编辑模式点删除先确认，确认后才真正落库。
    var deleteConfirm by remember { mutableStateOf(false) }
    // 分组弹窗：一本书可挂多个标签，勾选已有标签或输入新名字后批量更新选中书。
    var tagAssignOpen by remember { mutableStateOf(false) }
    var tagAssignRows by remember { mutableStateOf<List<TagAssignment>>(emptyList()) }
    var newTagInput by remember { mutableStateOf("") }

    val scope = rememberCoroutineScope()
    val importer = remember(repository, host) { ShelfImporter(repository, host) }

    val view = ShelfView.valueOf(viewName)
    val sort = ShelfSort.valueOf(sortName)
    val allBooks by remember(sort) { repository.books(sort) }
        .collectAsState(initial = emptyList())
    val tags by remember(repository) { repository.tags() }
        .collectAsState(initial = emptyList())
    val tagLinks by remember(repository) { repository.bookTagLinks() }
        .collectAsState(initial = emptyList())
    val tagIdsByBook = remember(tagLinks) {
        tagLinks.groupBy({ it.bookId }, { it.tagId }).mapValues { it.value.toSet() }
    }
    // 筛选只动看到的书目，不改书本身；未分组 = 一本标签都没有。
    val books = remember(allBooks, tagIdsByBook, tagFilterId) {
        filterBooksByTag(allBooks, tagIdsByBook, tagFilterId)
    }

    // 切筛选时清空选择，避免「选中的书」和当前看到的书不是同一批。
    LaunchedEffect(tagFilterId) { selected = emptySet() }
    // 当前筛选的标签被删掉时回到「全部」，不让下拉停在一个已不存在的名字上。
    LaunchedEffect(tags, tagFilterId) {
        if (tagFilterId > ShelfTagFilter.Untagged && tags.none { it.id == tagFilterId }) {
            tagFilterId = ShelfTagFilter.All
        }
    }

    fun pickTagFilter(id: Long) {
        tagFilterId = id
        tagMenuExpanded = false
        openTagKey = null
    }

    fun deleteTag(tag: ShelfTag) {
        scope.launch {
            runCatching { repository.deleteTag(tag.id) }
                .onSuccess { snackbarHostState.showSnackbar("已删除分组「${tag.name}」，书籍已保留") }
                .onFailure { snackbarHostState.showSnackbar("删除分组失败") }
            if (tagFilterId == tag.id) tagFilterId = ShelfTagFilter.All
        }
    }

    fun deleteSelected() {
        val toDelete = books.filter { it.id in selected }
        scope.launch { toDelete.forEach { repository.delete(it.id) } }
        selected = emptySet()
        editMode = false
    }

    fun openTagAssignDialog() {
        if (selected.isEmpty()) {
            scope.launch { snackbarHostState.showSnackbar("请先选中要分组的书") }
            return
        }
        // 全带 → 黑勾；全不带 → 不打勾；部分带 → 灰勾（保持每本书原样）。
        tagAssignRows = tags.map { tag ->
            val count = selected.count { id -> tag.id in tagIdsByBook[id].orEmpty() }
            val state = when {
                count == selected.size -> TagSelectState.Checked
                count == 0 -> TagSelectState.Unchecked
                else -> TagSelectState.Partial
            }
            TagAssignment(tagId = tag.id, name = tag.name, initial = state, state = state)
        }
        newTagInput = ""
        tagAssignOpen = true
    }

    fun cycleTagRow(tagId: Long) {
        tagAssignRows = tagAssignRows.map { row ->
            if (row.tagId == tagId) row.copy(state = row.state.next()) else row
        }
    }

    fun addNewTagRow() {
        val name = newTagInput.trim()
        if (name.isEmpty()) {
            scope.launch { snackbarHostState.showSnackbar("请输入分组名") }
            return
        }
        // 「+」是显式的建组动作：点了就落库，确定只负责勾选，不再顺手建组。
        scope.launch {
            runCatching { repository.createTag(name) }
                .onSuccess { tag ->
                    if (tagAssignRows.any { it.tagId == tag.id }) {
                        snackbarHostState.showSnackbar("分组「${tag.name}」已存在")
                    } else {
                        tagAssignRows = tagAssignRows + TagAssignment(
                            tagId = tag.id,
                            name = tag.name,
                            initial = TagSelectState.Unchecked,
                            state = TagSelectState.Unchecked,
                        )
                    }
                    newTagInput = ""
                }
                .onFailure { error ->
                    snackbarHostState.showSnackbar("新建分组失败：${error.message ?: "未知错误"}")
                }
        }
    }

    fun confirmTagAssign() {
        val rows = tagAssignRows
        val bookIds = selected.toList()
        tagAssignOpen = false
        newTagInput = ""
        if (bookIds.isEmpty()) return
        scope.launch {
            runCatching {
                var changed = 0
                bookIds.forEach { bookId ->
                    val before = tagIdsByBook[bookId].orEmpty()
                    val after = tagsAfterAssignment(before, rows)
                    if (after != before) {
                        repository.replaceBookTags(bookId, after)
                        changed++
                    }
                }
                changed
            }.onSuccess { changed ->
                snackbarHostState.showSnackbar(
                    if (changed == 0) "分组没有变化" else "已更新 $changed 本书的分组",
                )
            }.onFailure { error ->
                snackbarHostState.showSnackbar("分组失败：${error.message ?: "未知错误"}")
            }
        }
    }

    // FileKit 0.15：title 是 JVM-only（dialogSettings 各平台 actual 不同），commonMain 只用
    // createDefault()；Android SAF 本来就没有标题，桌面标题缺失可接受。
    val picker = rememberFilePickerLauncher(
        type = FileKitType.File(extensions = listOf("epub")),
        mode = FileKitMode.Multiple(),
        dialogSettings = FileKitDialogSettings.createDefault(),
    ) { files: List<PlatformFile>? ->
        val picked = files.orEmpty()
        if (picked.isNotEmpty()) {
            scope.launch {
                importing = true
                val outcome = importer.run(picked) { i, n -> importProgress = "正在导入 $i/$n" }
                val ok = outcome.imported
                val fail = outcome.failed
                importing = false
                if (outcome.duplicates.isNotEmpty()) {
                    dupPrompt = DupPromptState(outcome.duplicates, priorOk = ok, priorFail = fail)
                } else {
                    snackbarHostState.showSnackbar(importSummary(ok, fail))
                }
            }
        }
    }

    // 「覆盖」确认：逐个删除同名旧书后重新导入
    fun confirmOverwrite() {
        val prompt = dupPrompt ?: return
        dupPrompt = null
        scope.launch {
            importing = true
            val (ok, fail) = importer.overwrite(prompt.items) { i, n ->
                importProgress = "正在覆盖 $i/$n"
            }
            importing = false
            snackbarHostState.showSnackbar(importSummary(prompt.priorOk + ok, prompt.priorFail + fail))
        }
    }

    // 「跳过」确认：跳过本次重复，仅汇总此前已完成部分
    fun skipOverwrite() {
        val prompt = dupPrompt ?: return
        dupPrompt = null
        scope.launch {
            snackbarHostState.showSnackbar(skipDuplicatesSummary(prompt.priorOk, prompt.priorFail, prompt.items.size))
        }
    }

    // 设置抽屉要盖住状态栏以下的应用顶栏和底栏，与阅读页的抽屉同一层级；
    // 因此 Scaffold 只画书架本体，遮罩与面板作为同级覆盖层最后绘制。
    Box(modifier = modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = p.barBg,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                Column(modifier = Modifier.fillMaxWidth().background(p.barBg)) {
                    Spacer(modifier = Modifier.windowInsetsTopHeight(WindowInsets.statusBars).background(p.barBg))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Start,
                    ) {
                        if (editMode) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = AppIcons.ArrowBack,
                                    contentDescription = "返回",
                                    tint = p.barFg,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = shelfInteractive) {
                                            editMode = false
                                            selected = emptySet()
                                        }
                                        .padding(8.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "返回书架",
                                    fontSize = 16.sp,
                                    color = p.barFg,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = shelfInteractive) {
                                            editMode = false
                                            selected = emptySet()
                                        }
                                        .padding(vertical = 6.dp),
                                )
                            }
                        } else {
                            Text(
                                text = "书架",
                                fontSize = 19.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = p.barFg,
                                modifier = Modifier.weight(1f),
                            )
                            ShelfTagFilterControl(
                                tags = tags,
                                filterId = tagFilterId,
                                expanded = tagMenuExpanded,
                                enabled = shelfInteractive,
                                onOpen = {
                                    openTagKey = null
                                    tagMenuExpanded = true
                                },
                                onDismiss = { tagMenuExpanded = false },
                                openKey = openTagKey,
                                onOpenChange = { openTagKey = it },
                                onPick = { id -> pickTagFilter(id) },
                                onDelete = { tag -> deleteTag(tag) },
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = sort.label() + " ▼",
                                fontSize = 14.sp,
                                color = p.barFg,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = shelfInteractive) {
                                        val next = sort.next()
                                        sortName = next.name
                                        onPersistSort(next)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                        if (editMode) {
                            Spacer(modifier = Modifier.weight(1f))
                            // 编辑态也要能切分组，否则只能退出编辑再筛，选中状态会白选。
                            ShelfTagFilterControl(
                                tags = tags,
                                filterId = tagFilterId,
                                expanded = tagMenuExpanded,
                                enabled = shelfInteractive,
                                onOpen = {
                                    openTagKey = null
                                    tagMenuExpanded = true
                                },
                                onDismiss = { tagMenuExpanded = false },
                                openKey = openTagKey,
                                onOpenChange = { openTagKey = it },
                                onPick = { id -> pickTagFilter(id) },
                                onDelete = { tag -> deleteTag(tag) },
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "已选 ${selected.size}",
                                fontSize = 13.sp,
                                color = p.barFg,
                                textAlign = TextAlign.End,
                                modifier = Modifier.padding(horizontal = 12.dp),
                            )
                        }
                    }
                }
            },
            bottomBar = {
                Column(modifier = Modifier.fillMaxWidth().background(p.barBg)) {
                    Row(modifier = Modifier.fillMaxWidth().height(56.dp)) {
                        if (editMode) {
                            ToolItem(
                                icon = ShelfIcons.SelectAll,
                                label = "全选",
                                enabled = shelfInteractive,
                                onClick = {
                                    if (selected.size != books.size) {
                                        selected = books.mapTo(mutableSetOf()) { it.id }
                                    }
                                },
                            )
                            ToolItem(
                                icon = ShelfIcons.Invert,
                                label = "反选",
                                enabled = shelfInteractive,
                                onClick = { books.forEach { b -> selected = if (b.id in selected) selected - b.id else selected + b.id } },
                            )
                            ToolItem(
                                icon = ShelfIcons.Group, label = "分组", enabled = shelfInteractive,
                                onClick = { openTagAssignDialog() },
                            )
                            ToolItem(
                                icon = ShelfIcons.Delete, label = "删除", enabled = shelfInteractive,
                                onClick = { deleteConfirm = true },
                            )
                        } else {
                            ToolItem(
                                icon = if (view == ShelfView.Grid) ShelfIcons.GridView else ShelfIcons.ListView,
                                label = if (view == ShelfView.Grid) "网格" else "列表",
                                enabled = shelfInteractive,
                                onClick = {
                                    val next = if (view == ShelfView.Grid) ShelfView.CoverList else ShelfView.Grid
                                    viewName = next.name
                                    onPersistView(next)
                                },
                            )
                            ToolItem(
                                icon = ShelfIcons.Import, label = "导入", enabled = shelfInteractive,
                                onClick = { picker.launch() },
                            )
                            ToolItem(
                                icon = ShelfIcons.EditMode, label = "编辑", enabled = shelfInteractive, onClick = {
                                    editMode = !editMode
                                    if (!editMode) selected = emptySet()
                                },
                            )
                            ToolItem(
                                icon = BarIcons.Gear, label = "设置", enabled = shelfInteractive,
                                onClick = { settingsOpen = true },
                            )
                        }
                    }
                    val navBottom = WindowInsets.navigationBars.getBottom(LocalDensity.current)
                    Spacer(modifier = Modifier.height((navBottom / 2).dp))
                }
            },
        ) { padding ->
            Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                if (books.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = when (tagFilterId) {
                                ShelfTagFilter.Untagged -> "还没有未分组的书"
                                ShelfTagFilter.All -> "书架上还没有书"
                                else -> "这个分组里还没有书"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                } else {
                    when (view) {
                        ShelfView.Grid -> LazyVerticalGrid(
                            // 列数跟着可用宽度增减；封面本身固定为档位换算出的宽度，窗口缩放不会改它。
                            // 最小列宽就是封面宽，封面之间的间距下限由 horizontalArrangement 决定，
                            // 沿用旧平板 4 列时的 16dp，不再把间距重复算进 minSize 撑出大空隙。
                            columns = GridCells.Adaptive(minSize = coverWidth),
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            items(books, key = { it.id }) { book ->
                                val sel = book.id in selected
                                BookCoverGridItem(
                                    book = book,
                                    selected = sel,
                                    editMode = editMode,
                                    enabled = shelfInteractive,
                                    coverWidth = coverWidth,
                                    loadCover = host::loadCover,
                                    onClick = {
                                        if (editMode) {
                                            selected = if (sel) selected - book.id else selected + book.id
                                        } else {
                                            // 先开书、后记时间：阅读排序不能在书页打开前挪动书架行。
                                            host.openBook(book)
                                        }
                                    },
                                    onLongClick = {
                                        if (!editMode) editMode = true
                                        selected = selected + book.id
                                    },
                                )
                            }
                        }
                        ShelfView.CoverList -> LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(books, key = { it.id }) { book ->
                                val sel = book.id in selected
                                CoverListRow(
                                    book = book,
                                    selected = sel,
                                    enabled = shelfInteractive,
                                    loadCover = host::loadCover,
                                    onClick = {
                                        if (editMode) {
                                            selected = if (sel) selected - book.id else selected + book.id
                                        } else {
                                            // 先开书、后记时间：阅读排序不能在书页打开前挪动书架行。
                                            host.openBook(book)
                                        }
                                    },
                                    onLongClick = {
                                        if (!editMode) editMode = true
                                        selected = selected + book.id
                                    },
                                )
                            }
                        }
                    }
                }

                // 顶部导入进度提示：纯透明覆盖层，不拦截触摸
                if (importing) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 16.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(Color(0xCC000000))
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Text(importProgress, color = Color.White)
                        }
                    }
                }

                // 重复图书弹窗
                dupPrompt?.let { prompt ->
                    AlertDialog(
                        onDismissRequest = { skipOverwrite() },
                        title = { Text("重复图书") },
                        text = { Text("${prompt.items.joinToString("、") { it.second }}已存在，覆盖吗？") },
                        confirmButton = { TextButton(onClick = { confirmOverwrite() }) { Text("覆盖") } },
                        dismissButton = { TextButton(onClick = { skipOverwrite() }) { Text("跳过") } },
                    )
                }

                // 删除确认弹窗：删除书籍会连带清掉阅读进度与标注，先让读者确认一次。
                if (deleteConfirm) {
                    AlertDialog(
                        onDismissRequest = { deleteConfirm = false },
                        title = { Text("删除书籍") },
                        text = { Text("确定删除选中的 ${selected.size} 本吗？书籍及其阅读记录会一并删除，且无法恢复。") },
                        confirmButton = {
                            TextButton(onClick = {
                                deleteConfirm = false
                                deleteSelected()
                            }) { Text("删除") }
                        },
                        dismissButton = { TextButton(onClick = { deleteConfirm = false }) { Text("取消") } },
                    )
                }

                // 分组弹窗：勾选已有标签，或输入新名字；一本书可以同时挂在多个标签下。
                if (tagAssignOpen) {
                    AlertDialog(
                        onDismissRequest = { tagAssignOpen = false },
                        title = { Text("给选中的 ${selected.size} 本书分组") },
                        text = {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 360.dp)
                                    .verticalScroll(rememberScrollState()),
                            ) {
                                // 用官方 decorationBox 把输入框和「+」放进同一个装饰容器：
                                // 两者都 fillMaxHeight()，高度由同一个 56.dp 决定，天然等高。
                                BasicTextField(
                                    value = newTagInput,
                                    onValueChange = { newTagInput = it },
                                    singleLine = true,
                                    textStyle = TextStyle(color = p.panelFg, fontSize = 16.sp),
                                    decorationBox = { innerTextField ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(56.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(p.placeholderBg)
                                                .border(1.dp, p.panelBorder, RoundedCornerShape(8.dp)),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .fillMaxHeight()
                                                    .padding(horizontal = 12.dp),
                                                contentAlignment = Alignment.CenterStart,
                                            ) {
                                                if (newTagInput.isEmpty()) {
                                                    Text("新分组名", color = p.placeholderFg, fontSize = 16.sp)
                                                }
                                                innerTextField()
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxHeight()
                                                    .aspectRatio(1f)
                                                    .background(p.panelCardBg)
                                                    .clickable { addNewTagRow() },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text("+", color = p.barFg, fontSize = 24.sp)
                                            }
                                        }
                                    },
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                tagAssignRows.forEach { row ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { cycleTagRow(row.tagId) }
                                            .padding(vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        TagStateMark(row.state)
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Text(
                                            row.name,
                                            color = p.panelFg,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        },
                        confirmButton = { TextButton(onClick = { confirmTagAssign() }) { Text("确定") } },
                        dismissButton = { TextButton(onClick = { tagAssignOpen = false }) { Text("取消") } },
                    )
                }

            }
        }
        // 抽屉与遮罩从系统状态栏下方起算：状态栏继续显示书架顶栏配色，面板不与之重叠。
        Column(modifier = Modifier.fillMaxSize()) {
            Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
            Box(modifier = Modifier.weight(1f)) {
                ShelfSettingsPanel(
                    visible = settingsOpen,
                    colorTheme = colorTheme,
                    shelfCoverSize = coverSize,
                    onPickTheme = { mode -> onColorThemeChange(mode) },
                    onCoverSizePreview = { coverSize = it },
                    onCoverSizeCommit = { onShelfCoverSizeChange(it) },
                    onDismiss = { settingsOpen = false },
                )
            }
        }
    }
}

/**
 * 底部工具栏按钮：上图标下文字，各占一行等分；「图标+文字」作为一个圆角按钮，按压整体高亮。
 * 对齐阅读面 .tool（上图标下文字、:active 高亮）的外观与交互。
 */
@Composable
private fun RowScope.ToolItem(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val p = appPalette()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(if (pressed) p.pressed else Color.Transparent)
                .clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = p.barFg,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(text = label, fontSize = 12.sp, color = p.barFg, fontWeight = FontWeight.Medium)
            }
        }
    }
}

/** 封面缩略图：宿主解码失败或无封面时，回退到「灰底 + 书名首字」占位。 */
@Composable
private fun CoverThumb(
    book: ShelfBook,
    contentScale: ContentScale,
    loadCover: suspend (coverRef: String?) -> ImageBitmap?,
    modifier: Modifier = Modifier,
) {
    val p = appPalette()
    val key = book.coverRef
    val bmp by produceState<ImageBitmap?>(null, book, loadCover) {
        value = if (key == null) null else loadCover(key)
    }
    val b = bmp
    if (b != null) {
        Image(
            bitmap = b,
            contentDescription = book.title,
            modifier = modifier,
            contentScale = contentScale,
        )
    } else {
        // 占位：灰底 + 书名的第一个字
        Box(
            modifier = modifier.background(p.placeholderBg),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = book.title.take(1),
                fontSize = 28.sp,
                color = p.placeholderFg,
            )
        }
    }
}

/** 网格条目：2:3 封面 + 下方书名；编辑态用封面左上角的圆圈表示选中，不再给封面加金框。 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun BookCoverGridItem(
    book: ShelfBook,
    selected: Boolean,
    editMode: Boolean,
    enabled: Boolean = true,
    coverWidth: Dp,
    loadCover: suspend (coverRef: String?) -> ImageBitmap?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val p = appPalette()
    // 列宽由可用空间决定，封面宽固定；在格子里居中，窗口变宽时不会一路往左贴。
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .width(coverWidth)
                .combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f),
                contentAlignment = Alignment.TopStart,
            ) {
                CoverThumb(
                    book = book,
                    contentScale = ContentScale.Crop,
                    loadCover = loadCover,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(6.dp)),
                )
                // 编辑态选择标记放在封面上，金色封面也能一眼看清；白底=未选，橙红底白勾=选中。
                if (editMode) {
                    Box(
                        modifier = Modifier
                            .padding(6.dp)
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(if (selected) Color(0xFFFF7043) else Color.White),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            Text(
                                text = "✓",
                                // 勾的字形视觉重心偏低，缩小并上移一点才真正落在圆圈中心。
                                modifier = Modifier.offset(y = (-1).dp),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = book.title,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = p.barFg,
            )
        }
    }
}

/** 图片列表行：左侧 2:3 封面缩略 + 右侧书名/作者；编辑模式右侧显示选中/未选中标记。 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun CoverListRow(
    book: ShelfBook,
    selected: Boolean,
    enabled: Boolean = true,
    loadCover: suspend (coverRef: String?) -> ImageBitmap?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val p = appPalette()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .then(if (selected) Modifier.background(p.pressed) else Modifier)
            .combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick)
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverThumb(
            book = book,
            contentScale = ContentScale.Crop,
            loadCover = loadCover,
            modifier = Modifier
                .size(52.dp, 78.dp)
                .clip(RoundedCornerShape(4.dp)),
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = book.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = p.barFg,
            )
            book.author?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = p.panelMuted,
                )
            }
        }
        if (selected) {
            Text(
                text = "✓",
                fontSize = 22.sp,
                color = p.accent,
            )
        }
    }
}

/** 顶栏筛选按钮文案：全部 / 未分组 / 当前标签名（标签被删时回退「全部」）。 */
private fun shelfTagFilterLabel(tags: List<ShelfTag>, filterId: Long): String = when (filterId) {
    ShelfTagFilter.All -> "全部"
    ShelfTagFilter.Untagged -> "未分组"
    else -> tags.firstOrNull { it.id == filterId }?.name ?: "全部"
}

/** 分组筛选按钮 + 下拉；普通态和编辑态共用，保证两态位置与手感一致。 */
@Composable
private fun ShelfTagFilterControl(
    tags: List<ShelfTag>,
    filterId: Long,
    expanded: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    openKey: String?,
    onOpenChange: (String?) -> Unit,
    onPick: (Long) -> Unit,
    onDelete: (ShelfTag) -> Unit,
) {
    val p = appPalette()
    Box {
        Text(
            text = shelfTagFilterLabel(tags, filterId) + " ▼",
            fontSize = 14.sp,
            color = p.barFg,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = enabled) { onOpen() }
                .padding(horizontal = 10.dp, vertical = 6.dp),
        )
        ShelfTagDropdown(
            expanded = expanded && enabled,
            onDismiss = onDismiss,
            tags = tags,
            filterId = filterId,
            openKey = openKey,
            onOpenChange = onOpenChange,
            onPick = onPick,
            onDelete = onDelete,
        )
    }
}

/** 三态勾选框：黑勾=全选，空框=清空，灰勾=部分/保持原样。 */
@Composable
private fun TagStateMark(state: TagSelectState) {
    val p = appPalette()
    // 灰勾要一眼区别于黑勾：浅色主题用更浅的灰，深色主题也不能亮到跟白勾混。
    val gray = if (p.dark) Color(0xFF8E8E93) else Color(0xFFB8B2A8)
    val borderColor = when (state) {
        TagSelectState.Checked -> p.barFg
        TagSelectState.Partial -> gray
        TagSelectState.Unchecked -> p.panelBorder
    }
    Box(
        modifier = Modifier
            .size(20.dp)
            .clip(RoundedCornerShape(4.dp))
            .border(2.dp, borderColor),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            TagSelectState.Checked -> Text("✓", color = p.barFg, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            TagSelectState.Partial -> Text("✓", color = gray, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            TagSelectState.Unchecked -> Unit
        }
    }
}


/**
 * 分组筛选下拉（用户层·共享）：前两项是固定视图，后面是用户标签。
 * 标签行沿用字体/清单那套左滑手势露「删除」；删标签只清关联，书不动。
 */
@Composable
private fun ShelfTagDropdown(
    expanded: Boolean,
    onDismiss: () -> Unit,
    tags: List<ShelfTag>,
    filterId: Long,
    openKey: String?,
    onOpenChange: (String?) -> Unit,
    onPick: (Long) -> Unit,
    onDelete: (ShelfTag) -> Unit,
) {
    val p = appPalette()
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.width(200.dp),
    ) {
        Column(
            modifier = Modifier
                .heightIn(max = 360.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            DropdownMenuItem(
                text = { Text("全部", color = p.panelFg) },
                trailingIcon = if (filterId == ShelfTagFilter.All) {
                    { Text("✓", color = p.accent) }
                } else null,
                onClick = { onPick(ShelfTagFilter.All) },
            )
            DropdownMenuItem(
                text = { Text("未分组", color = p.panelFg) },
                trailingIcon = if (filterId == ShelfTagFilter.Untagged) {
                    { Text("✓", color = p.accent) }
                } else null,
                onClick = { onPick(ShelfTagFilter.Untagged) },
            )
            if (tags.isEmpty()) {
                Text(
                    text = "还没有分组",
                    color = p.panelMuted,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
            } else {
                tags.forEach { tag ->
                    SwipeRevealRow(
                        rowKey = "shelf-tag:${tag.id}",
                        openKey = openKey,
                        onOpenChange = onOpenChange,
                        action = SwipeAction("删除", SwipeActionTone.Delete) { onDelete(tag) },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(if (filterId == tag.id) p.pressed else Color.Transparent)
                                .clickable { onPick(tag.id) }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = tag.name,
                                color = p.panelFg,
                                fontSize = 15.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (filterId == tag.id) {
                                Text("✓", color = p.accent, fontSize = 15.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
