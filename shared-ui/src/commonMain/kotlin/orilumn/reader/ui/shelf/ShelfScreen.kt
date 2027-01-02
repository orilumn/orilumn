package orilumn.reader.ui.shelf

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.name
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import orilumn.reader.ui.LocalPanelFocusVisible
import orilumn.reader.ui.filemanager.FileManagerCopy
import orilumn.reader.data.opds.OpdsCoverStore
import orilumn.reader.data.opds.OpdsLogoStore
import orilumn.reader.data.source.BookSource
import orilumn.reader.ui.filemanager.FileManagerHost
import orilumn.reader.ui.filemanager.FileManagerKind
import orilumn.reader.ui.filemanager.FileManagerMode
import orilumn.reader.ui.filemanager.FileManagerRequest
import orilumn.reader.ui.filemanager.FileManagerScreen
import orilumn.reader.ui.scrollbar.OverlayScrollbar
import orilumn.reader.ui.icons.AppIcons
import orilumn.reader.ui.network.NetworkServiceHost
import orilumn.reader.ui.reader.BackChip
import orilumn.reader.ui.reader.clearKbHoldOnMove
import orilumn.reader.ui.reader.ensureListVisible
import orilumn.reader.ui.reader.focusHover
import orilumn.reader.ui.panel.BottomBarToolItem
import orilumn.reader.ui.panel.ConfirmAlertDialog
import orilumn.reader.ui.panel.DialogButton
import orilumn.reader.ui.panel.rememberDialogKeys
import orilumn.reader.ui.reader.SELECTION_FILL_ARGB
import orilumn.reader.ui.reader.SELECTION_HANDLE_ARGB
import orilumn.reader.ui.reader.SELECTION_HANDLE_RADIUS_DP
import orilumn.reader.ui.reader.familyNameComparator
import orilumn.reader.ui.reader.BarIcons
import orilumn.reader.ui.reader.LightFieldBg
import orilumn.reader.ui.reader.readerPanelPalette
import orilumn.reader.ui.reader.plainClickable
import orilumn.reader.ui.reader.plainCombinedClickable
import orilumn.reader.ui.reader.systemHover
import orilumn.reader.ui.reader.systemHoverTint
import orilumn.reader.ui.reader.SwipeAction
import orilumn.reader.ui.reader.SwipeActionTone
import orilumn.reader.ui.reader.SwipeRevealRow
import orilumn.reader.ui.theme.AccentOrange
import orilumn.reader.ui.theme.AppDialogMaxWidth
import orilumn.reader.ui.theme.ColorThemeMode
import orilumn.reader.ui.theme.SelectionOrange
import orilumn.reader.ui.theme.SelectedScrim
import orilumn.reader.ui.theme.UiScrimAlpha
import orilumn.reader.ui.theme.appPalette
import orilumn.reader.ui.theme.selectionFrame
import orilumn.reader.ui.theme.uiScrimColor

/** 桌面书架焦点夺回间隔：点中节点卸载后方向键失效的死窗要短于人的反应时间；根盒已持焦点时 requestFocus 是空操作，空转开销可忽略。 */
private val ShelfFocusReclaimTickMs = 100L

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
    initialTagFilterIds: Set<Long>? = null,
    onPersistTagFilterIds: (Set<Long>) -> Unit = {},
    colorTheme: ColorThemeMode = ColorThemeMode.System,
    onColorThemeChange: (ColorThemeMode) -> Unit = {},
    screenClass: ShelfScreenClass = ShelfScreenClass.Desktop,
    shelfCoverSize: Int = 50,
    onShelfCoverSizeChange: (Int) -> Unit = {},
    /** 远程书库封面尺寸（独立档位，与书架互不影响；设置面板按当前页改对应档位）。 */
    remoteCoverSize: Int = 0,
    onRemoteCoverSizeChange: (Int) -> Unit = {},
    /** 导出/下载书籍时是否把全部笔记写进书内附件（书架设置里的开关）。 */
    exportNotes: Boolean = true,
    onExportNotesChange: (Boolean) -> Unit = {},
    /** 导出/下载书籍时是否把本书私有设置写进附件。 */
    exportBookSettings: Boolean = true,
    onExportBookSettingsChange: (Boolean) -> Unit = {},
    /** 导出/下载书籍时是否把全部书签写进附件。 */
    exportBookmarks: Boolean = true,
    onExportBookmarksChange: (Boolean) -> Unit = {},
    /** 导出/下载书籍时是否把全部正文修订写进附件。 */
    exportRevisions: Boolean = true,
    onExportRevisionsChange: (Boolean) -> Unit = {},
    exportRevisionsIntoText: Boolean = false,
    onExportRevisionsIntoTextChange: (Boolean) -> Unit = {},
    /** 应用内文件管理器宿主；为空时导入仍退回系统文件选择器。 */
    fileManagerHost: FileManagerHost? = null,
    /** 常驻网络服务宿主；不支持的平台传 null 时不显示设置入口。 */
    networkServiceHost: NetworkServiceHost? = null,
    /** 系统拖拽桥（桌面壳）；null 时不提供拖出。 */
    shelfDragHost: ShelfDragHost? = null,
    /** 平台壳转交的拖入文件；共享书架走与文件选择器同一套导入流程。 */
    externalDroppedFiles: List<PlatformFile> = emptyList(),
    onExternalDroppedFilesConsumed: () -> Unit = {},
    /** 文件正拖过窗口，用于在书架页显示松手导入提示。 */
    externalDropActive: Boolean = false,
) {
    val p = appPalette()
    val density = LocalDensity.current
    // 分类列表框和弹窗跟「外观模式」面板配色；只有分类管理里的输入框用统一浅灰底。
    val shelfPanelPalette = readerPanelPalette(p.dark)
    val tagInputBg = LightFieldBg
    val shelfPanelBg = shelfPanelPalette.bg
    // 书架（本地）↔ 远程书库（书库链接与 OPDS 目录）左右滑动分页。
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 2 })
    // 书架网格/列表滚动状态提到顶层：桌面焦点导航落到视口外的书时要把对应条目滚进可见区。
    val shelfGridState = rememberLazyGridState()
    val shelfListState = rememberLazyListState()
    val currentPage = pagerState.currentPage
    val onShelfPage = currentPage == 0
    var remoteAddToken by remember { mutableStateOf(0) }
    // 远程书库页：当前目录视图（切换按钮与书架同款）与是否正在浏览目录——宿主底栏据此排布：
    // 目录页最左是视图切换，「添加书库」只在书库首页显示。
    var remoteView by remember { mutableStateOf(ShelfView.Grid) }
    var remoteAtFeed by remember { mutableStateOf(false) }
    // 搜索：页面回传当前目录带不带搜索模板，底栏按钮据此显示；令牌触发页面的搜索弹窗。
    var remoteSearchAvailable by remember { mutableStateOf(false) }
    var remoteSearchToken by remember { mutableStateOf(0) }
    // 上一页/下一页：页面回传「能不能沿历史后退一步」与「能不能前进一步」（feed 带下一页，
    // 或前进栈非空）；两个按钮恒显、不可用时置灰（不删除）；加载中页面冻结上报，底栏不重排；
    // 点击用令牌触发页面执行后退/翻页/前进。
    var remoteCanGoBack by remember { mutableStateOf(false) }
    var remoteCanGoForward by remember { mutableStateOf(false) }
    var remotePrevPageToken by remember { mutableStateOf(0) }
    var remoteNextPageToken by remember { mutableStateOf(0) }
    // 目录浏览顶栏（与书架编辑态同一行）：页面回传顶栏标题（恒显服务器名）与选中分类名
    // （分类下拉触发器显它）；返回/刷新由令牌触发。
    var remoteFeedTitle by remember { mutableStateOf("") }
    // 当前目录内容是不是非图书分类（导航条目）：是则仅列表模式，视图切换禁用。
    var remoteFeedIsDirectories by remember { mutableStateOf(false) }
    val remoteEffectiveView = if (remoteFeedIsDirectories) ShelfView.CoverList else remoteView
    var remoteBackToken by remember { mutableStateOf(0) }
    var remoteRefreshToken by remember { mutableStateOf(0) }
    // 远程书库首页的选中态：与书架编辑态同一套交互（长按进选中、底栏全选/反选/删除、确认弹窗）。
    // 选中态由宿主持有：底栏按钮、顶栏退出、禁翻页都在宿主这边，页面只渲染橙框与回传点按。
    var remoteSelectedIds by remember { mutableStateOf(emptySet<Long>()) }
    var remoteSources by remember { mutableStateOf(emptyList<BookSource>()) }
    var remoteDeleteConfirm by remember { mutableStateOf(false) }
    val remoteSelecting = remoteSelectedIds.isNotEmpty()
    var settingsOpen by remember { mutableStateOf(false) }
    var fileManagerRequest by remember { mutableStateOf<FileManagerRequest?>(null) }
    // 抽屉打开时底层书架整体不可交互：遮罩挡住指针，这里同时关掉按钮/书目的点击与键盘焦点。
    val shelfInteractive = !settingsOpen
    var viewName by rememberSaveable { mutableStateOf(initialView.name) }
    var sortName by rememberSaveable { mutableStateOf(initialSort.name) }
    // 拖动时先改本地预览，松手/步进才落盘；宿主改了档位（例如外部恢复设置）时同步过来。
    // 书架与远程书库各自一份档位：面板那根滑块管当前显示页对应的值。
    var coverSize by remember(shelfCoverSize) { mutableStateOf(shelfCoverSize) }
    var remoteCover by remember(remoteCoverSize) { mutableStateOf(remoteCoverSize) }
    var exportNotes by remember(exportNotes) { mutableStateOf(exportNotes) }
    var exportBookSettings by remember(exportBookSettings) { mutableStateOf(exportBookSettings) }
    var exportBookmarks by remember(exportBookmarks) { mutableStateOf(exportBookmarks) }
    var exportRevisions by remember(exportRevisions) { mutableStateOf(exportRevisions) }
    var exportRevisionsIntoText by remember(exportRevisionsIntoText) { mutableStateOf(exportRevisionsIntoText) }
    val coverWidth = shelfCoverWidth(screenClass, coverSize)
    val remoteCoverWidth = shelfCoverWidth(screenClass, remoteCover)
    // 离屏条目会被 Lazy 列表丢弃；位图留在书架层，滚回来不再先闪占位符。
    val coverCache = remember { ShelfCoverCache() }
    var selected by rememberSaveable { mutableStateOf(emptySet<Long>()) }
    // 编辑态与远程书库的 remoteSelecting 同款：由选中集派生，没有独立开关——
    // 长按进选中，取消选中到零自动退回书架常态，不存在「已选 0」的停留态。
    val editMode = selected.isNotEmpty()
    // 分类筛选：多选，空集 = 未选中（显示空列表）；首次按有没有分类决定默认全选还是只选未分类。
    var tagFilterIds by remember { mutableStateOf(initialTagFilterIds ?: setOf(ShelfTagFilter.Untagged)) }
    var filterInitialized by remember { mutableStateOf(initialTagFilterIds != null) }
    // 分类列表第一次真正落盘到 Flow 之前是空列表，不能拿这个空值去定默认筛选。
    var tagsLoaded by remember { mutableStateOf(false) }
    var tagMenuExpanded by remember { mutableStateOf(false) }
    // 桌面键鼠切页（书架 ↔ 远程书库）：桌面档才有——手机/平板靠滑动，不挂按键也不挂切页按钮。
    // 可用条件与滑动（userScrollEnabled）同一套禁用口径（设置抽屉 / 编辑态 / 远程选中态），
    // 再排掉文件管理器整屏覆盖与分类菜单展开：这两种状态页面正被别的事占着，不许在底下切页。
    val isDesktop = screenClass == ShelfScreenClass.Desktop
    val focusVisible = LocalPanelFocusVisible.current
    val canSwitchPages = shelfInteractive && !editMode && !remoteSelecting &&
        fileManagerRequest == null && !tagMenuExpanded
    // 导入中（逐本导入时驱动顶部进度提示；多选导入不再“首本无响应”）
    var importing by remember { mutableStateOf(false) }
    var importProgress by remember { mutableStateOf("") }
    // 导入重复聚合弹窗
    var dupPrompt by remember { mutableStateOf<DupPromptState?>(null) }
    // 删除确认弹窗：编辑模式点删除先确认，确认后才真正落库。
    var deleteConfirm by remember { mutableStateOf(false) }
    // 分类弹窗只保留分类管理：所有增删改先留在本地，确定才落库，取消/点外部全丢。
    var tagAssignOpen by remember { mutableStateOf(false) }
    var tagAssignRows by remember { mutableStateOf<List<TagAssignment>>(emptyList()) }
    var renamingTagId by remember { mutableStateOf<Long?>(null) }
    var renameInput by remember { mutableStateOf("") }
    // 新增分类和左滑改名都在列表行里就地输入，共用一份选区与焦点请求。
    var tagInputSelection by remember { mutableStateOf(TextRange.Zero) }
    val renameFocusRequester = remember { FocusRequester() }
    // 选区底色用批注输入框的半透明橙；系统水滴手柄隐形，圆点按同一份文本布局自绘。
    var tagInputLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var tagInputFocused by remember { mutableStateOf(false) }
    val tagListScrollState = rememberLazyListState()
    var scrollTagListToEnd by remember { mutableStateOf(false) }
    // 分类管理行左滑展开的那一行；与字体/清单面板共用同一套手势。
    var tagRowOpenKey by remember { mutableStateOf<String?>(null) }
    // 打开时的原始关联用于恢复灰勾；工作快照只代表弹窗里当前的勾选结果。
    var tagIdsOriginalSnapshot by remember { mutableStateOf<Map<Long, Set<Long>>>(emptyMap()) }
    var tagIdsSnapshot by remember { mutableStateOf<Map<Long, Set<Long>>>(emptyMap()) }
    var pendingDeletedTagIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    // 新分类用负数临时 id，确定落库后再换成数据库返回的真实 id。
    var nextNewTagId by remember { mutableStateOf(1) }
    var savingTagChanges by remember { mutableStateOf(false) }
    // 新增分类在列表末尾插入行后滚到底，让刚出现的输入框直接可见。
    LaunchedEffect(scrollTagListToEnd, tagAssignRows.size) {
        if (scrollTagListToEnd && tagAssignRows.isNotEmpty()) {
            tagListScrollState.animateScrollToItem(tagAssignRows.lastIndex)
            scrollTagListToEnd = false
        }
    }
    LaunchedEffect(tagAssignOpen) {
        if (!tagAssignOpen && tagAssignRows.isNotEmpty()) tagListScrollState.scrollToItem(0)
    }

    val scope = rememberCoroutineScope()
    val importer = remember(repository, host) { ShelfImporter(repository, host) }

    /** 打开文件管理器前先取得存储权限；未取得时不进入页面，只给一句提示。 */
    fun openFileManager(request: FileManagerRequest) {
        val managerHost = fileManagerHost ?: return
        if (!managerHost.needsAllFilesAccess()) {
            fileManagerRequest = request
            return
        }
        managerHost.requestAllFilesAccess { granted ->
            if (granted) {
                fileManagerRequest = request
            } else {
                scope.launch {
                    snackbarHostState.showSnackbar(FileManagerCopy.ACCESS_DENIED)
                }
            }
        }
    }

    val view = ShelfView.valueOf(viewName)
    val sort = ShelfSort.valueOf(sortName)
    val allBooks by remember(sort) { repository.books(sort) }
        .collectAsState(initial = emptyList())
    // 存量书没有书架缩略图时由宿主在后台静默补，列表照常先显示原图/占位。
    LaunchedEffect(allBooks, host) { host.ensureCoverThumbnails(allBooks) }
    val tags by remember(repository) { repository.tags() }
        .collectAsState(initial = emptyList())
    val tagLinks by remember(repository) { repository.bookTagLinks() }
        .collectAsState(initial = emptyList())
    val tagIdsByBook = remember(tagLinks) {
        tagLinks.groupBy({ it.bookId }, { it.tagId }).mapValues { it.value.toSet() }
    }
    // 筛选只动看到的书目，不改书本身；命中任一勾选分类即显示。
    val books = remember(allBooks, tagIdsByBook, tagFilterIds) {
        filterBooksByTag(allBooks, tagIdsByBook, tagFilterIds)
    }

    LaunchedEffect(repository) {
        repository.tags().collect { tagsLoaded = true }
    }
    // 首次没有持久化值时：等分类真正读到后再定默认，没有分类只勾「未分类」，有分类则全选，并立即落盘。
    LaunchedEffect(tags, tagsLoaded, filterInitialized) {
        if (!filterInitialized && tagsLoaded) {
            val defaults = if (tags.isEmpty()) {
                setOf(ShelfTagFilter.Untagged)
            } else {
                allTagFilterIds(tags)
            }
            tagFilterIds = defaults
            onPersistTagFilterIds(defaults)
            filterInitialized = true
        }
    }
    // 被删掉的分类从勾选里移除；没有分类后回到只勾「未分类」，不让空勾状态悄悄留着。
    LaunchedEffect(tags, tagsLoaded, tagFilterIds) {
        if (!filterInitialized || !tagsLoaded) return@LaunchedEffect
        val available = allTagFilterIds(tags)
        val valid = tagFilterIds.intersect(available)
        if (valid != tagFilterIds) {
            tagFilterIds = valid
            onPersistTagFilterIds(valid)
        }
    }
    // 切筛选时清空选择，避免「选中的书」和当前看到的书不是同一批。
    LaunchedEffect(tagFilterIds) { selected = emptySet() }

    fun setTagFilterIds(ids: Set<Long>) {
        tagFilterIds = ids
        onPersistTagFilterIds(ids)
    }

    fun toggleTagFilter(id: Long) {
        val next = if (id in tagFilterIds) tagFilterIds - id else tagFilterIds + id
        setTagFilterIds(next)
    }

    fun selectAllTagFilters() = setTagFilterIds(allTagFilterIds(tags))

    fun invertTagFilters() {
        val next = allTagFilterIds(tags) - tagFilterIds
        setTagFilterIds(next)
    }

    fun cancelInlineEdit() {
        renamingTagId = null
        renameInput = ""
        tagInputSelection = TextRange.Zero
        tagInputFocused = false
        tagInputLayout = null
    }

    /** 当前行正在输入时先落成本地名字；空的新行直接撤回，空的已有行留在编辑态。 */
    fun commitCurrentInlineEdit() {
        val id = renamingTagId ?: return
        val row = tagAssignRows.firstOrNull { it.tagId == id } ?: return
        val name = renameInput.trim()
        if (name.isEmpty()) {
            if (row.isNew) {
                tagAssignRows = tagAssignRows.filterNot { it.tagId == row.tagId }
                tagIdsSnapshot = tagIdsSnapshot.mapValues { it.value - row.tagId }
                cancelInlineEdit()
            } else {
                scope.launch { snackbarHostState.showSnackbar("分类名不能为空") }
            }
            return
        }
        if (tagAssignRows.any { it.tagId != row.tagId && it.name.equals(name, ignoreCase = true) }) {
            scope.launch { snackbarHostState.showSnackbar("分类「$name」已存在") }
            return
        }
        tagAssignRows = sortedTagRows(
            tagAssignRows.map { if (it.tagId == row.tagId) it.copy(name = name) else it },
        )
        cancelInlineEdit()
    }

    /** 左滑编辑按钮：把这一行的文字换成输入框，直接改名；切走前先收掉上一行。 */
    fun startInlineEdit(row: TagAssignment) {
        commitCurrentInlineEdit()
        if (renamingTagId != null) return
        renamingTagId = row.tagId
        renameInput = row.name
        // 已有分类整段选中，直接打字替换；新分类本来就空着。
        tagInputSelection = if (row.isNew) TextRange.Zero else TextRange(0, row.name.length)
        tagInputFocused = false
        tagInputLayout = null
        tagRowOpenKey = null
    }

    /** 删除只先移出本地列表：真实分类记进待删集合，新分类直接丢掉，确定时才落库。 */
    fun deleteTagRow(row: TagAssignment) {
        tagAssignRows = tagAssignRows.filterNot { it.tagId == row.tagId }
        if (!row.isNew) pendingDeletedTagIds = pendingDeletedTagIds + row.tagId
        if (renamingTagId == row.tagId) cancelInlineEdit()
        tagRowOpenKey = null
        tagIdsSnapshot = tagIdsSnapshot.mapValues { it.value - row.tagId }
    }

    fun deleteSelected() {
        val toDelete = books.filter { it.id in selected }
        scope.launch { toDelete.forEach { repository.delete(it.id) } }
        selected = emptySet()
    }

    /** 远程书库首页的删除，与书架同款流程：先清空选中退选中态，后台落库，成功/失败都回提示。 */
    fun deleteRemoteSelected() {
        val toDelete = remoteSources.filter { it.id in remoteSelectedIds }
        if (toDelete.isEmpty()) return
        remoteSelectedIds = emptySet()
        scope.launch {
            runCatching {
                toDelete.forEach {
                    repository.deleteBookSource(it.id)
                    OpdsLogoStore.delete(it.id)
                    OpdsCoverStore.delete(it.id)
                }
            }
                .onSuccess {
                    snackbarHostState.showSnackbar(
                        if (toDelete.size == 1) "已删除书库「${toDelete[0].name}」"
                        else "已删除 ${toDelete.size} 个书库",
                    )
                }
                .onFailure { snackbarHostState.showSnackbar("删除失败：${it.message ?: "未知错误"}") }
        }
    }

    // 分类设置和管理用同一副勾选状态：全带黑勾、全不带空框、部分带灰勾；没选书就纯管理，不显示勾选。
    fun tagSelectStateFor(tag: ShelfTag): TagSelectState {
        if (selected.isEmpty()) return TagSelectState.Unchecked
        val count = selected.count { id -> tag.id in tagIdsByBook[id].orEmpty() }
        return when {
            count == selected.size -> TagSelectState.Checked
            count == 0 -> TagSelectState.Unchecked
            else -> TagSelectState.Partial
        }
    }

    fun openTagManageDialog() {
        tagAssignRows = sortedShelfTags(tags).map { tag ->
            val state = tagSelectStateFor(tag)
            TagAssignment(
                tagId = tag.id,
                name = tag.name,
                state = state,
                initialState = state,
                originalName = tag.name,
            )
        }
        tagIdsOriginalSnapshot = selected.associateWith { tagIdsByBook[it].orEmpty() }
        tagIdsSnapshot = tagIdsOriginalSnapshot
        pendingDeletedTagIds = emptySet()
        nextNewTagId = 1
        savingTagChanges = false
        renamingTagId = null
        renameInput = ""
        tagInputSelection = TextRange.Zero
        tagInputLayout = null
        tagInputFocused = false
        tagRowOpenKey = null
        scrollTagListToEnd = false
        tagAssignOpen = true
    }

    /** 取消和点对话框外都走这里：本地改动全部丢弃，数据库一个字都不写。 */
    fun cancelTagChanges() {
        tagAssignOpen = false
        tagAssignRows = emptyList()
        tagIdsOriginalSnapshot = emptyMap()
        tagIdsSnapshot = emptyMap()
        pendingDeletedTagIds = emptySet()
        nextNewTagId = 1
        savingTagChanges = false
        renamingTagId = null
        renameInput = ""
        tagInputSelection = TextRange.Zero
        tagInputLayout = null
        tagInputFocused = false
        tagRowOpenKey = null
        scrollTagListToEnd = false
    }

    /** 只改弹窗里的行状态和工作快照；灰勾按打开时的原始关联恢复，不落库。 */
    fun applyTagState(row: TagAssignment, next: TagSelectState) {
        val afterSnapshot = tagIdsSnapshot.mapValues { (bookId, before) ->
            when (next) {
                TagSelectState.Checked -> before + row.tagId
                TagSelectState.Unchecked -> before - row.tagId
                TagSelectState.Partial -> {
                    val original = tagIdsOriginalSnapshot[bookId].orEmpty()
                    (before - row.tagId) + if (row.tagId in original) setOf(row.tagId) else emptySet<Long>()
                }
            }
        }
        tagAssignRows = tagAssignRows.map { if (it.tagId == row.tagId) it.copy(state = next) else it }
        tagIdsSnapshot = afterSnapshot
    }

    fun cycleTagRow(tagId: Long) {
        val wasEditing = renamingTagId == tagId
        commitCurrentInlineEdit()
        if (renamingTagId != null || wasEditing) return
        val row = tagAssignRows.firstOrNull { it.tagId == tagId } ?: return
        applyTagState(row, row.state.next(row.initialState))
    }

    /** 左下角「添加」：在列表末尾加一行空名输入，滚到底部让它直接可见。 */
    fun addNewTagRow() {
        commitCurrentInlineEdit()
        if (renamingTagId != null) return
        val state = TagSelectState.Unchecked
        val row = TagAssignment(
            tagId = -nextNewTagId.toLong(),
            name = "",
            state = state,
            initialState = state,
            originalName = "",
            isNew = true,
        )
        nextNewTagId++
        tagAssignRows = tagAssignRows + row
        renamingTagId = row.tagId
        renameInput = ""
        tagInputSelection = TextRange.Zero
        tagInputFocused = false
        tagInputLayout = null
        tagRowOpenKey = null
        scrollTagListToEnd = true
    }

    /** 确定：按删除→新建→改名→打标签提交；成功后关窗，失败保留本地改动方便重试。 */
    fun confirmTagChanges() {
        if (savingTagChanges) return
        commitCurrentInlineEdit()
        if (renamingTagId != null) return
        val rows = tagAssignRows
        if (rows.map { it.name.lowercase() }.distinct().size != rows.size) {
            scope.launch { snackbarHostState.showSnackbar("有重名分类，请先改名") }
            return
        }
        savingTagChanges = true
        scope.launch {
            runCatching {
                val deleted = pendingDeletedTagIds
                deleted.forEach { repository.deleteTag(it) }
                val newIds = mutableMapOf<Long, Long>()
                rows.filter { it.isNew }.forEach { row ->
                    newIds[row.tagId] = repository.createTag(row.name).id
                }
                rows.filter { !it.isNew && it.name != it.originalName }.forEach { row ->
                    repository.renameTag(row.tagId, row.name)
                }
                val original = tagIdsOriginalSnapshot
                tagIdsSnapshot.forEach { (bookId, after) ->
                    val finalIds = (after - deleted).map { newIds[it] ?: it }.toSet()
                    val baseline = original[bookId].orEmpty() - deleted
                    if (finalIds != baseline) repository.replaceBookTags(bookId, finalIds)
                }
            }.onSuccess {
                val deleted = pendingDeletedTagIds
                if ((tagFilterIds intersect deleted).isNotEmpty()) {
                    setTagFilterIds(tagFilterIds - deleted)
                }
                // 打标签是一次完整的操作，保存后不再保留这批书的选中：
                // 否则刚打上分类的书会被当前筛选挡住、却仍留在选中集合里，
                // 下次选别的书时这批「看不见的选中」会让分类冒出灰勾。
                selected = emptySet()
                cancelTagChanges()
            }.onFailure { error ->
                savingTagChanges = false
                snackbarHostState.showSnackbar("保存分类失败：${error.message ?: "未知错误"}")
            }
        }
    }

    /** 文件选择器与外部拖入共用的批量导入入口。 */
    fun importFiles(picked: List<PlatformFile>) {
        if (picked.isEmpty()) return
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

    // FileKit 0.15：title 是 JVM-only（dialogSettings 各平台 actual 不同），commonMain 只用
    // createDefault()；Android SAF 本来就没有标题，桌面标题缺失可接受。
    val picker = rememberFilePickerLauncher(
        type = FileKitType.File(extensions = listOf("epub")),
        mode = FileKitMode.Multiple(),
        dialogSettings = FileKitDialogSettings.createDefault(),
    ) { files: List<PlatformFile>? ->
        importFiles(files.orEmpty())
    }

    // 系统拖入：只接收 EPUB，与文件选择器口径一致；多本一次走同一导入/查重流程。
    LaunchedEffect(externalDroppedFiles) {
        if (externalDroppedFiles.isEmpty()) return@LaunchedEffect
        val picked = externalDroppedFiles.filter { file ->
            file.name.substringAfterLast('.', "").equals("epub", ignoreCase = true)
        }
        onExternalDroppedFilesConsumed()
        if (!onShelfPage || !shelfInteractive || fileManagerRequest != null) return@LaunchedEffect
        if (picked.isEmpty()) {
            scope.launch { snackbarHostState.showSnackbar("仅支持拖入 EPUB 文件") }
        } else {
            importFiles(picked)
        }
    }

    /** 按当前「书籍导出」设置组装导出请求，书签导出与拖出共用。 */
    fun exportRequest(ids: List<Long>): FileManagerRequest = FileManagerRequest(
        FileManagerMode.Export,
        FileManagerKind.Book,
        ids.map { it.toString() },
        includeNotes = exportNotes,
        includeBookSettings = exportBookSettings,
        includeBookmarks = exportBookmarks,
        includeRevisions = exportRevisions,
        bakeRevisions = exportRevisionsIntoText && exportRevisions,
    )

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

    // 桌面书架统一焦点：focusedKey 是唯一焦点态（书目 / 顶底栏控件 / 远程内容项共用同一份），
    // 悬停只认领它；kbHold 在键盘操作期间屏蔽静止悬停，鼠标坐标真动才交还。
    // focusMode 只表示键盘进入了顶/底栏导航（内容遮罩与上下栏切换语义），高亮只看 focusedKey。
    val shelfFocusRequester = remember { FocusRequester() }
    var focusedKey by remember { mutableStateOf<ShelfFocusKey?>(null) }
    var focusMode by remember { mutableStateOf(false) }
    var kbHold by remember { mutableStateOf(false) }
    var remoteFocusRows by remember { mutableStateOf<List<List<ShelfFocusKey>>>(emptyList()) }
    var remoteOverlayOpen by remember { mutableStateOf(false) }
    var activationSeq by remember { mutableStateOf(0) }
    var remoteActivation by remember { mutableStateOf<ShelfFocusActivation?>(null) }
    val focusBlocked = !shelfInteractive || fileManagerRequest != null || tagMenuExpanded ||
        dupPrompt != null || deleteConfirm || remoteDeleteConfirm || tagAssignOpen || remoteOverlayOpen
    LaunchedEffect(isDesktop, focusBlocked) {
        if (!isDesktop) {
            focusMode = false
            focusedKey = null
            kbHold = false
            remoteActivation = null
        } else if (focusBlocked) {
            // 弹窗/抽屉打开时只清掉还没消费的远程激活令牌；焦点态本身保留，
            // 关掉覆盖层后回来继续同一焦点（与阅读面栏焦点在面板关闭后可继续使用同口径）。
            remoteActivation = null
        }
    }
    // 焦点夺回（与阅读面同款口径）：点按底栏/顶栏按钮、书目条目或开关抽屉、文件管理器会把焦点带走，
    // 被点节点卸载后焦点落空、方向键就静默失效。只在「可切页状态变化」时夺回不够——远程书库浏览目录，
    // 点中目录瓦片随列表换底被卸载，可切页状态却始终没变；换底又发生在页面内部，宿主的回报回调
    // 常写回同值、书架屏根本不重组，任何状态键都兜不住。故改为周期夺回：只要允许切页或处于焦点模式，
    // 就每隔 [ShelfFocusReclaimTickMs] 把焦点放回根盒；根盒已持焦点时 requestFocus 是空操作，
    // 启动首圈立即执行（启动首帧同样走这里）。抽屉/分类菜单/文件管理器/弹窗都经 focusBlocked 排掉，
    // 不抢焦点；不可切页且未进焦点模式时循环停下，按键留给抽屉与弹窗。
    LaunchedEffect(isDesktop, canSwitchPages, focusMode, focusBlocked) {
        if (isDesktop && !focusBlocked && (canSwitchPages || focusMode)) {
            while (true) {
                shelfFocusRequester.requestFocus()
                delay(ShelfFocusReclaimTickMs)
            }
        }
    }

    // 切页：目标页与当前页相同、或当下不可切（与顶栏按钮同一判据）都直接忽略。
    fun switchToPage(target: Int) {
        if (!canSwitchPages || target == pagerState.currentPage) return
        scope.launch { pagerState.animateScrollToPage(target) }
    }

    // 顶栏/底栏焦点目标与对应动作同表生成：顶栏按实际空间位置从左到右排列——左侧控件、
    // 居中的切页按钮、右侧控件（分类/排序/刷新），与布局顺序一致；激活即走原点击回调。
    val topFocusActions: List<Pair<ShelfFocusKey, () -> Unit>> = buildList {
        // 左侧控件
        if (!onShelfPage) {
            if (remoteSelecting) {
                add(ShelfFocusKey.TopBack to { remoteSelectedIds = emptySet() })
            } else if (remoteAtFeed) {
                add(ShelfFocusKey.TopBack to { remoteBackToken++ })
            }
        } else if (editMode) {
            if (shelfInteractive) {
                add(ShelfFocusKey.TopBack to { selected = emptySet() })
            }
        }
        // 居中切页按钮（压在顶栏同一行正中，空间上位于左右控件之间）
        if (isDesktop) {
            if (canSwitchPages && !onShelfPage) add(ShelfFocusKey.PageSwitchLeft to { switchToPage(0) })
            if (canSwitchPages && onShelfPage) add(ShelfFocusKey.PageSwitchRight to { switchToPage(1) })
        }
        // 右侧控件
        if (!onShelfPage) {
            if (!remoteSelecting && remoteAtFeed && shelfInteractive) {
                add(ShelfFocusKey.TopRefresh to { remoteRefreshToken++ })
            }
        } else if (editMode) {
            if (shelfInteractive) {
                add(ShelfFocusKey.TopTagFilter to { tagMenuExpanded = true })
            }
        } else if (shelfInteractive) {
            add(ShelfFocusKey.TopTagFilter to { tagMenuExpanded = true })
            add(ShelfFocusKey.TopSort to {
                val next = sort.next()
                sortName = next.name
                onPersistSort(next)
            })
        }
    }
    val bottomFocusActions: List<Pair<ShelfFocusKey, () -> Unit>> = buildList {
        if (!onShelfPage) {
            if (remoteSelecting) {
                if (shelfInteractive) {
                    add(ShelfFocusKey.BottomSelectAll to {
                        if (remoteSelectedIds.size != remoteSources.size) {
                            remoteSelectedIds = remoteSources.mapTo(mutableSetOf()) { it.id }
                        }
                    })
                    add(ShelfFocusKey.BottomInvert to {
                        remoteSources.forEach { s ->
                            remoteSelectedIds =
                                if (s.id in remoteSelectedIds) remoteSelectedIds - s.id
                                else remoteSelectedIds + s.id
                        }
                    })
                }
                if (shelfInteractive && remoteSelectedIds.isNotEmpty()) {
                    add(ShelfFocusKey.BottomDelete to { remoteDeleteConfirm = true })
                }
            } else {
                if (shelfInteractive && !remoteFeedIsDirectories) {
                    add(ShelfFocusKey.BottomView to {
                        remoteView = if (remoteView == ShelfView.Grid) ShelfView.CoverList else ShelfView.Grid
                    })
                }
                if (remoteAtFeed) {
                    if (shelfInteractive && remoteCanGoBack) add(ShelfFocusKey.BottomPrevPage to { remotePrevPageToken++ })
                    if (shelfInteractive && remoteSearchAvailable) add(ShelfFocusKey.BottomSearch to { remoteSearchToken++ })
                    if (shelfInteractive && remoteCanGoForward) add(ShelfFocusKey.BottomNextPage to { remoteNextPageToken++ })
                } else if (shelfInteractive) {
                    add(ShelfFocusKey.BottomAddSource to { remoteAddToken++ })
                }
            }
            if (shelfInteractive) add(ShelfFocusKey.BottomSettings to { settingsOpen = true })
        } else if (editMode) {
            if (shelfInteractive) {
                add(ShelfFocusKey.BottomSelectAll to {
                    if (selected.size != books.size) selected = books.mapTo(mutableSetOf()) { it.id }
                })
                add(ShelfFocusKey.BottomInvert to {
                    books.forEach { b -> selected = if (b.id in selected) selected - b.id else selected + b.id }
                })
                add(ShelfFocusKey.BottomTagManage to { openTagManageDialog() })
                add(ShelfFocusKey.BottomDelete to { deleteConfirm = true })
                if (fileManagerHost != null) {
                    add(ShelfFocusKey.BottomExport to {
                        val ids = selected.toList()
                        if (ids.isNotEmpty()) openFileManager(exportRequest(ids))
                    })
                }
            }
        } else if (shelfInteractive) {
            add(ShelfFocusKey.BottomView to {
                val next = if (view == ShelfView.Grid) ShelfView.CoverList else ShelfView.Grid
                viewName = next.name
                onPersistView(next)
            })
            add(ShelfFocusKey.BottomImport to {
                if (fileManagerHost != null) {
                    openFileManager(FileManagerRequest(FileManagerMode.Import, FileManagerKind.Book))
                } else {
                    picker.launch()
                }
            })
            add(ShelfFocusKey.BottomSettings to { settingsOpen = true })
        }
    }
    val topFocusKeys = topFocusActions.map { it.first }
    val bottomFocusKeys = bottomFocusActions.map { it.first }
    val focusKeys = topFocusKeys + bottomFocusKeys
    // 默认焦点落在顶栏最左侧的活动控件；顶栏无可聚焦控件时才退到底栏。
    val defaultFocusKey = topFocusKeys.firstOrNull() ?: bottomFocusKeys.firstOrNull()
    val remoteFocusKeys = remoteFocusRows.flatten()
    val contentFocusKeys: List<ShelfFocusKey> =
        if (onShelfPage) books.map { ShelfFocusKey.Book(it.id) } else remoteFocusKeys
    val validFocusKeys = contentFocusKeys + focusKeys
    val focusedBookId = (focusedKey as? ShelfFocusKey.Book)?.id
    // 键盘导航或状态回落要把焦点目标滚进视口时递增令牌；悬停只改高亮、不改令牌，不带动列表滚动。
    var shelfFocusRevealTick by remember { mutableStateOf(0) }
    var remoteFocusRevealTick by remember { mutableStateOf(0) }

    fun defaultContentKey(): ShelfFocusKey? = contentFocusKeys.firstOrNull()
    fun requestFocusReveal(key: ShelfFocusKey?) {
        when {
            key is ShelfFocusKey.Book -> shelfFocusRevealTick++
            key != null && !onShelfPage && key in remoteFocusKeys -> remoteFocusRevealTick++
        }
    }

    // 当前焦点目标被移除/隐藏时落到有效默认目标；非桌面端清空。
    LaunchedEffect(isDesktop, onShelfPage, focusedKey, validFocusKeys, defaultFocusKey, focusBlocked) {
        if (!isDesktop) return@LaunchedEffect
        if (focusBlocked) return@LaunchedEffect
        val cur = focusedKey
        if (cur != null && cur in validFocusKeys) return@LaunchedEffect
        val next = if (focusMode) defaultFocusKey else defaultContentKey()
        focusedKey = next
        requestFocusReveal(next)
    }
    // 焦点落在视口外的书目时把对应条目滚进可见区（完整可见才不滚）。
    // 只跟键盘/状态令牌与列表变化走，不跟悬停焦点（focusedBookId）走，避免鼠标扫到半露条目就滚列表。
    LaunchedEffect(isDesktop, onShelfPage, shelfFocusRevealTick, books, view) {
        if (!isDesktop || !onShelfPage) return@LaunchedEffect
        val id = focusedBookId ?: return@LaunchedEffect
        val index = books.indexOfFirst { it.id == id }
        if (index < 0) return@LaunchedEffect
        when (view) {
            ShelfView.Grid -> {
                val info = shelfGridState.layoutInfo
                val item = info.visibleItemsInfo.firstOrNull { it.index == index }
                val fullyVisible = item != null && item.offset.y >= info.viewportStartOffset &&
                    item.offset.y + item.size.height <= info.viewportEndOffset
                if (!fullyVisible) shelfGridState.scrollToItem(index)
            }
            ShelfView.CoverList -> {
                val info = shelfListState.layoutInfo
                val item = info.visibleItemsInfo.firstOrNull { it.index == index }
                val fullyVisible = item != null && item.offset >= info.viewportStartOffset &&
                    item.offset + item.size <= info.viewportEndOffset
                if (!fullyVisible) shelfListState.scrollToItem(index)
            }
        }
    }

    /** 网格列数：按视口宽、左右 16dp 内边距与 16dp 列距换算；布局未出时退回可见首行列数。 */
    fun gridColumnCount(): Int {
        val info = shelfGridState.layoutInfo
        val widthPx = info.viewportSize.width
        if (widthPx > 0) {
            val horizontalPad = with(density) { 32.dp.toPx() }
            val gap = with(density) { 16.dp.toPx() }
            val cell = with(density) { coverWidth.toPx() }
            return ((widthPx - horizontalPad + gap) / (cell + gap)).toInt().coerceAtLeast(1)
        }
        val vis = info.visibleItemsInfo
        if (vis.isNotEmpty()) {
            val minY = vis.minOf { it.offset.y }
            return vis.count { it.offset.y == minY }.coerceAtLeast(1)
        }
        return 1
    }

    /** 书目焦点方向键 / PgUp / PgDn 切换当前书；到边界停在当前书。 */
    fun moveBrowseBookFocus(key: Key): Boolean {
        if (!isDesktop || !onShelfPage || books.isEmpty()) return false
        focusMode = false
        val count = books.size
        val found = books.indexOfFirst { it.id == focusedBookId }
        if (found < 0) {
            focusedKey = ShelfFocusKey.Book(books.first().id).also(::requestFocusReveal)
            return true
        }
        // 翻页只按整屏内完整可见的书目行算，露出一半的行不算（否则会一次跳过超过一屏）。
        val cols = if (view == ShelfView.Grid) gridColumnCount() else 1
        val pageStep = when (view) {
            ShelfView.Grid -> {
                val info = shelfGridState.layoutInfo
                val fullRows = info.visibleItemsInfo
                    .filter { it.offset.y >= info.viewportStartOffset && it.offset.y + it.size.height <= info.viewportEndOffset }
                    .map { it.offset.y }
                    .distinct()
                    .size
                fullRows.coerceAtLeast(1) * cols
            }
            ShelfView.CoverList -> {
                val info = shelfListState.layoutInfo
                info.visibleItemsInfo
                    .count { it.offset >= info.viewportStartOffset && it.offset + it.size <= info.viewportEndOffset }
                    .coerceAtLeast(1)
            }
        }
        val next = when (key) {
            Key.DirectionLeft -> if (view == ShelfView.Grid) {
                val rowStart = (found / cols) * cols
                val rowEnd = minOf(rowStart + cols, count) - 1
                if (found == rowStart) rowEnd else found - 1
            } else null
            Key.DirectionRight -> if (view == ShelfView.Grid) {
                val rowStart = (found / cols) * cols
                val rowEnd = minOf(rowStart + cols, count) - 1
                if (found == rowEnd) rowStart else found + 1
            } else null
            Key.DirectionUp -> found - cols
            Key.DirectionDown -> found + cols
            Key.PageUp -> found - pageStep
            Key.PageDown -> found + pageStep
            Key.MoveHome -> 0
            Key.MoveEnd -> count - 1
            else -> return false
        }
        if (next != null && next in 0 until count) {
            val key = ShelfFocusKey.Book(books[next].id)
            focusedKey = key
            requestFocusReveal(key)
        }
        return true
    }

    /** 远程内容区方向键按实际行布局移动：左右只在当前行内循环，上下跨行。 */
    fun moveRemoteContentFocus(key: Key): Boolean {
        if (!isDesktop || onShelfPage) return false
        val rows = remoteFocusRows.filter { it.isNotEmpty() }
        if (rows.isEmpty()) return false
        focusMode = false
        val curKey = focusedKey
        val rowIndex = rows.indexOfFirst { curKey in it }
        val colIndex = if (rowIndex >= 0) rows[rowIndex].indexOf(curKey) else -1
        fun firstKey() = rows.first().firstOrNull()
        fun lastKey() = rows.last().lastOrNull()
        val target = when (key) {
            Key.DirectionLeft, Key.DirectionRight -> {
                if (rowIndex < 0) {
                    if (key == Key.DirectionRight) firstKey() else null
                } else {
                    val row = rows[rowIndex]
                    val step = if (key == Key.DirectionRight) 1 else -1
                    row[((colIndex + step) % row.size + row.size) % row.size]
                }
            }
            Key.DirectionUp, Key.DirectionDown -> {
                val forward = key == Key.DirectionDown
                if (rowIndex < 0) {
                    if (forward) firstKey() else null
                } else {
                    val nextRow = if (forward) rowIndex + 1 else rowIndex - 1
                    if (nextRow !in rows.indices) {
                        null
                    } else {
                        val row = rows[nextRow]
                        row[colIndex.coerceIn(0, row.lastIndex)]
                    }
                }
            }
            Key.PageUp, Key.PageDown -> {
                val flat = rows.flatten()
                val cur = curKey?.let { flat.indexOf(it) } ?: -1
                if (cur < 0 && key == Key.PageUp) null
                else flat.getOrNull(if (cur < 0) 0 else cur + if (key == Key.PageUp) -1 else 1)
            }
            Key.MoveHome -> firstKey()
            Key.MoveEnd -> lastKey()
            else -> return false
        }
        if (target != null) {
            focusedKey = target
            requestFocusReveal(target)
        }
        return true
    }

    /** 浏览态回车打开当前焦点书；编辑态不开书。 */
    fun openBrowseFocusedBook(): Boolean {
        if (editMode) return false
        val book = books.firstOrNull { it.id == focusedBookId } ?: return false
        focusMode = false
        host.openBook(book)
        return true
    }

    /** 浏览/编辑态空格选中或取消当前焦点书；取消掉最后一本自动退回浏览态。 */
    fun toggleBrowseFocusedBookSelection(): Boolean {
        val book = books.firstOrNull { it.id == focusedBookId } ?: return false
        focusMode = false
        selected = if (book.id in selected) selected - book.id else selected + book.id
        return true
    }

    /** 上下在顶栏与底栏之间切换，落到另一栏对应位置（越界钳到末项）。 */
    fun switchFocusBar() {
        val fromTop = focusedKey != null && focusedKey in topFocusKeys
        val fromBar = if (fromTop) topFocusKeys else bottomFocusKeys
        val targetBar = if (fromTop) bottomFocusKeys else topFocusKeys
        if (targetBar.isEmpty()) return
        val currentIndex = focusedKey?.let { fromBar.indexOf(it) }?.coerceAtLeast(0) ?: 0
        focusedKey = targetBar[currentIndex.coerceIn(0, targetBar.lastIndex)]
    }

    /** 左右方向键只在当前栏（顶栏或底栏）这一行内循环，不跨栏。 */
    fun stepFocusInBar(forward: Boolean) {
        val row = when {
            focusedKey != null && focusedKey in topFocusKeys -> topFocusKeys
            focusedKey != null && focusedKey in bottomFocusKeys -> bottomFocusKeys
            else -> return
        }
        if (row.isEmpty()) return
        val current = focusedKey?.let { row.indexOf(it).takeIf { i -> i >= 0 } }
        val next = stepShelfFocusIndex(current, row.size, forward)
        focusedKey = next?.let { row[it] }
    }

    /** Tab / Shift+Tab 在顶栏与底栏全部控件间循环。 */
    fun stepFocusAcrossBars(forward: Boolean) {
        if (focusKeys.isEmpty()) return
        val current = focusedKey?.let { key -> focusKeys.indexOf(key).takeIf { it >= 0 } }
        val next = stepShelfFocusIndex(current, focusKeys.size, forward)
        focusedKey = next?.let { focusKeys[it] }
    }

    fun activateFocusedKey(): Boolean {
        val key = focusedKey ?: return false
        when (key) {
            is ShelfFocusKey.Book -> {
                val book = books.firstOrNull { it.id == key.id } ?: return false
                if (editMode) {
                    selected = if (book.id in selected) selected - book.id else selected + book.id
                } else {
                    host.openBook(book)
                }
                return true
            }
            ShelfFocusKey.RemoteAdd, ShelfFocusKey.RemoteRetry,
            is ShelfFocusKey.RemoteSource, is ShelfFocusKey.RemoteSourceEdit,
            is ShelfFocusKey.RemoteEntry -> {
                activationSeq++
                remoteActivation = ShelfFocusActivation(activationSeq, key)
                return true
            }
            else -> {
                val action = topFocusActions.firstOrNull { it.first == key }?.second
                    ?: bottomFocusActions.firstOrNull { it.first == key }?.second
                if (action != null) {
                    action()
                    return true
                }
                return false
            }
        }
    }

    // 设置抽屉要盖住状态栏以下的应用顶栏和底栏，与阅读页的抽屉同一层级；
    // 因此 Scaffold 只画书架本体，遮罩与面板作为同级覆盖层最后绘制。
    Box(
        modifier = modifier
            .fillMaxSize()
            .then(
                if (isDesktop) {
                    Modifier
                        .focusRequester(shelfFocusRequester)
                        .focusTarget()
                        .clearKbHoldOnMove { kbHold = false }
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            if (focusBlocked) return@onPreviewKeyEvent false
                            val keyOnBar = focusedKey?.let { it in focusKeys } == true
                            val handled = if (event.key == Key.Escape) {
                                if (keyOnBar) {
                                    focusMode = false
                                    val next = defaultContentKey()
                                    focusedKey = next
                                    requestFocusReveal(next)
                                    remoteActivation = null
                                } else {
                                    focusMode = true
                                    focusedKey = defaultFocusKey
                                    remoteActivation = null
                                }
                                true
                            } else if (keyOnBar) {
                                if (focusKeys.isEmpty()) {
                                    false
                                } else when (event.key) {
                                    Key.DirectionLeft -> {
                                        focusMode = true
                                        stepFocusInBar(forward = false)
                                        true
                                    }
                                    Key.DirectionRight -> {
                                        focusMode = true
                                        stepFocusInBar(forward = true)
                                        true
                                    }
                                    Key.DirectionUp, Key.DirectionDown -> {
                                        focusMode = true
                                        switchFocusBar()
                                        true
                                    }
                                    Key.Tab -> {
                                        focusMode = true
                                        stepFocusAcrossBars(forward = !event.isShiftPressed)
                                        true
                                    }
                                    Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                                        val key = focusedKey
                                        if (activateFocusedKey()) {
                                            // 确认栏上控件后保持焦点切换状态：切换界面（导入、导出、
                                            // 远程书库、编辑等）或调整展示都不撤掉遮罩与栏焦点。
                                            focusMode = true
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                    else -> false
                                }
                            } else {
                                val isBook = focusedKey is ShelfFocusKey.Book
                                val isRemote = !onShelfPage && focusedKey?.let { it in remoteFocusKeys } == true
                                when (event.key) {
                                    Key.DirectionLeft, Key.DirectionRight,
                                    Key.DirectionUp, Key.DirectionDown,
                                    Key.PageUp, Key.PageDown,
                                    Key.MoveHome, Key.MoveEnd -> when {
                                        isBook -> moveBrowseBookFocus(event.key)
                                        isRemote -> moveRemoteContentFocus(event.key)
                                        else -> false
                                    }
                                    Key.Enter, Key.NumPadEnter -> when {
                                        isBook && !editMode -> openBrowseFocusedBook()
                                        isBook || isRemote -> activateFocusedKey()
                                        else -> false
                                    }
                                    Key.Spacebar -> when {
                                        isBook -> toggleBrowseFocusedBookSelection()
                                        isRemote -> activateFocusedKey()
                                        else -> false
                                    }
                                    else -> false
                                }
                            }
                            if (handled) kbHold = true
                            handled
                        }
                } else {
                    Modifier
                },
            ),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = p.barBg,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                Column(modifier = Modifier.fillMaxWidth().background(p.barBg)) {
                    Spacer(modifier = Modifier.windowInsetsTopHeight(WindowInsets.statusBars).background(p.barBg))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .padding(horizontal = 16.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Start,
                        ) {
                            if (!onShelfPage) {
                                if (remoteSelecting) {
                                    // 选中态顶栏与书架编辑态同款：返回帽退出选中（去向后仍是远程书库，文案随之一改），标题改「编辑书库」。
                                    BackChip(
                                        label = "远程书库",
                                        focused = focusedKey == ShelfFocusKey.TopBack,
                                        hold = kbHold,
                                        onHover = { focusedKey = ShelfFocusKey.TopBack },
                                    ) { remoteSelectedIds = emptySet() }
                                    Text(
                                        text = "编辑书库",
                                        color = p.barFg,
                                        fontSize = 15.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                                    )
                                } else if (remoteAtFeed) {
                                    // 目录浏览顶栏与书架编辑态同款：返回帽恒显「远程书库」
                                    // （回书库列表），标题恒显服务器名，刷新在右。目录浏览
                                    // 没有额外的分类层——服务器给什么目录就呈现什么。
                                    BackChip(
                                        label = "远程书库",
                                        focused = focusedKey == ShelfFocusKey.TopBack,
                                        hold = kbHold,
                                        onHover = { focusedKey = ShelfFocusKey.TopBack },
                                    ) { remoteBackToken++ }
                                    Text(
                                        text = remoteFeedTitle,
                                        color = p.barFg,
                                        fontSize = 15.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                                    )
                                    val refreshFocused = focusedKey == ShelfFocusKey.TopRefresh
                                    val refreshShape = RoundedCornerShape(6.dp)
                                    Text(
                                        text = "刷新",
                                        color = if (shelfInteractive) p.accent else p.panelMuted,
                                        fontSize = 13.sp,
                                        modifier = Modifier
                                            .systemHover(active = refreshFocused, shape = refreshShape, enabled = shelfInteractive, hold = kbHold, onHover = { focusedKey = ShelfFocusKey.TopRefresh })
                                            .plainClickable(enabled = shelfInteractive) { remoteRefreshToken++ }
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                    )
                                } else {
                                    Text(
                                        text = "远程书库",
                                        fontSize = 19.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = p.barFg,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            } else if (editMode) {
                                BackChip(
                                    focused = focusedKey == ShelfFocusKey.TopBack,
                                    hold = kbHold,
                                    onHover = { focusedKey = ShelfFocusKey.TopBack },
                                ) {
                                    if (shelfInteractive) selected = emptySet()
                                }
                                Text(
                                    text = "编辑书架",
                                    color = p.barFg,
                                    fontSize = 15.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                                )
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
                                    selectedIds = tagFilterIds,
                                    expanded = tagMenuExpanded,
                                    enabled = shelfInteractive,
                                    focused = focusedKey == ShelfFocusKey.TopTagFilter,
                                    hold = kbHold,
                                    onHover = { focusedKey = ShelfFocusKey.TopTagFilter },
                                    onOpen = {
                                        tagMenuExpanded = true
                                    },
                                    onDismiss = { tagMenuExpanded = false },
                                    onToggle = { id -> toggleTagFilter(id) },
                                    onSelectAll = { selectAllTagFilters() },
                                    onInvert = { invertTagFilters() },
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                val sortFocused = focusedKey == ShelfFocusKey.TopSort
                                val sortShape = RoundedCornerShape(8.dp)
                                Text(
                                    text = sort.label() + " ▼",
                                    fontSize = 14.sp,
                                    color = p.barFg,
                                    modifier = Modifier
                                        .systemHover(active = sortFocused, shape = sortShape, enabled = shelfInteractive, hold = kbHold, onHover = { focusedKey = ShelfFocusKey.TopSort })
                                        .plainClickable(enabled = shelfInteractive) {
                                            val next = sort.next()
                                            sortName = next.name
                                            onPersistSort(next)
                                        }
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                            if (onShelfPage && editMode) {
                                Spacer(modifier = Modifier.weight(1f))
                                // 编辑态也要能切分类，否则只能退出编辑再筛，选中状态会白选。
                                ShelfTagFilterControl(
                                    tags = tags,
                                    selectedIds = tagFilterIds,
                                    expanded = tagMenuExpanded,
                                    enabled = shelfInteractive,
                                    focused = focusedKey == ShelfFocusKey.TopTagFilter,
                                    hold = kbHold,
                                    onHover = { focusedKey = ShelfFocusKey.TopTagFilter },
                                    onOpen = {
                                        tagMenuExpanded = true
                                    },
                                    onDismiss = { tagMenuExpanded = false },
                                    onToggle = { id -> toggleTagFilter(id) },
                                    onSelectAll = { selectAllTagFilters() },
                                    onInvert = { invertTagFilters() },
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
                        // 页码圆点：左右滑动在书架/远程书库间切换，圆点示意「还有别的页」，当前页橙色；
                        // 叠在顶栏同一行正中。桌面无滑动：圆点两侧钉住切页按钮（位置固定，不随
                        // 标题长短移动）；手机端圆点仍纯展示、不接指针。
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (isDesktop) {
                                PageSwitchButton(
                                    icon = AppIcons.ChevronLeft,
                                    label = "书架",
                                    enabled = canSwitchPages && !onShelfPage,
                                    focused = focusedKey == ShelfFocusKey.PageSwitchLeft,
                                    hold = kbHold,
                                    onHover = { focusedKey = ShelfFocusKey.PageSwitchLeft },
                                    onClick = { switchToPage(0) },
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            repeat(pagerState.pageCount) { page ->
                                val current = pagerState.currentPage == page
                                Box(
                                    modifier = Modifier
                                        .padding(horizontal = 3.dp)
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(if (current) AccentOrange else p.panelMuted),
                                )
                            }
                            if (isDesktop) {
                                Spacer(modifier = Modifier.width(6.dp))
                                PageSwitchButton(
                                    icon = AppIcons.ChevronRight,
                                    label = "远程书库",
                                    enabled = canSwitchPages && onShelfPage,
                                    focused = focusedKey == ShelfFocusKey.PageSwitchRight,
                                    hold = kbHold,
                                    onHover = { focusedKey = ShelfFocusKey.PageSwitchRight },
                                    onClick = { switchToPage(1) },
                                )
                            }
                        }
                    }
                }
            },
            bottomBar = {
                Column(modifier = Modifier.fillMaxWidth().background(p.barBg)) {
                    Row(modifier = Modifier.fillMaxWidth().height(56.dp)) {
                        if (!onShelfPage) {
                            if (remoteSelecting) {
                                // 选中态底栏与书架编辑态同款：全选/反选/删除，删除先过确认弹窗。
                                BottomBarToolItem(
                                    icon = ShelfIcons.SelectAll,
                                    label = "全选",
                                    enabled = shelfInteractive,
                                    focused = focusedKey == ShelfFocusKey.BottomSelectAll,
                                    hold = kbHold,
                                    onHover = { focusedKey = ShelfFocusKey.BottomSelectAll },
                                    onClick = {
                                        if (remoteSelectedIds.size != remoteSources.size) {
                                            remoteSelectedIds = remoteSources.mapTo(mutableSetOf()) { it.id }
                                        }
                                    },
                                )
                                BottomBarToolItem(
                                    icon = ShelfIcons.Invert,
                                    label = "反选",
                                    enabled = shelfInteractive,
                                    focused = focusedKey == ShelfFocusKey.BottomInvert,
                                    hold = kbHold,
                                    onHover = { focusedKey = ShelfFocusKey.BottomInvert },
                                    onClick = {
                                        remoteSources.forEach { s ->
                                            remoteSelectedIds =
                                                if (s.id in remoteSelectedIds) remoteSelectedIds - s.id
                                                else remoteSelectedIds + s.id
                                        }
                                    },
                                )
                                BottomBarToolItem(
                                    icon = ShelfIcons.Delete, label = "删除",
                                    enabled = shelfInteractive && remoteSelectedIds.isNotEmpty(),
                                    focused = focusedKey == ShelfFocusKey.BottomDelete,
                                    hold = kbHold,
                                    onHover = { focusedKey = ShelfFocusKey.BottomDelete },
                                    onClick = { remoteDeleteConfirm = true },
                                )
                            } else {
                                // 与书架同款排布：视图切换在最左（书库首页与目录共用同一视图）；
                                // 「添加书库」只在书库首页；目录页在视图切换后排「上一页」（后退）、
                                // 「搜索」、「下一页」（翻页/前进）：搜索只在当前目录带搜索模板时显示；
                                // 上一页与下一页恒显，不可用时置灰（不删除）。
                                BottomBarToolItem(
                                    icon = if (remoteEffectiveView == ShelfView.Grid) ShelfIcons.GridView else ShelfIcons.ListView,
                                    label = if (remoteEffectiveView == ShelfView.Grid) "网格" else "列表",
                                    // 非图书分类仅列表模式：切换禁用。
                                    enabled = shelfInteractive && !remoteFeedIsDirectories,
                                    focused = focusedKey == ShelfFocusKey.BottomView,
                                    hold = kbHold,
                                    onHover = { focusedKey = ShelfFocusKey.BottomView },
                                    onClick = {
                                        remoteView = if (remoteView == ShelfView.Grid) ShelfView.CoverList else ShelfView.Grid
                                    },
                                )
                                if (remoteAtFeed) {
                                    BottomBarToolItem(
                                        icon = ShelfIcons.ArrowBackIos, label = "上一页",
                                        enabled = shelfInteractive && remoteCanGoBack,
                                        focused = focusedKey == ShelfFocusKey.BottomPrevPage,
                                        hold = kbHold,
                                        onHover = { focusedKey = ShelfFocusKey.BottomPrevPage },
                                        onClick = { remotePrevPageToken++ },
                                    )
                                    if (remoteSearchAvailable) {
                                        BottomBarToolItem(
                                            icon = ShelfIcons.Search, label = "搜索", enabled = shelfInteractive,
                                            focused = focusedKey == ShelfFocusKey.BottomSearch,
                                            hold = kbHold,
                                            onHover = { focusedKey = ShelfFocusKey.BottomSearch },
                                            onClick = { remoteSearchToken++ },
                                        )
                                    }
                                    BottomBarToolItem(
                                        icon = ShelfIcons.ArrowForwardIos, label = "下一页",
                                        enabled = shelfInteractive && remoteCanGoForward,
                                        focused = focusedKey == ShelfFocusKey.BottomNextPage,
                                        hold = kbHold,
                                        onHover = { focusedKey = ShelfFocusKey.BottomNextPage },
                                        onClick = { remoteNextPageToken++ },
                                    )
                                } else {
                                    BottomBarToolItem(
                                        icon = ShelfIcons.Import, label = "添加书库", enabled = shelfInteractive,
                                        focused = focusedKey == ShelfFocusKey.BottomAddSource,
                                        hold = kbHold,
                                        onHover = { focusedKey = ShelfFocusKey.BottomAddSource },
                                        onClick = { remoteAddToken++ },
                                    )
                                }
                            }
                            BottomBarToolItem(
                                icon = BarIcons.Gear, label = "设置", enabled = shelfInteractive,
                                focused = focusedKey == ShelfFocusKey.BottomSettings,
                                hold = kbHold,
                                onHover = { focusedKey = ShelfFocusKey.BottomSettings },
                                onClick = { settingsOpen = true },
                            )
                        } else if (editMode) {
                            BottomBarToolItem(
                                icon = ShelfIcons.SelectAll,
                                label = "全选",
                                enabled = shelfInteractive,
                                focused = focusedKey == ShelfFocusKey.BottomSelectAll,
                                hold = kbHold,
                                onHover = { focusedKey = ShelfFocusKey.BottomSelectAll },
                                onClick = {
                                    if (selected.size != books.size) {
                                        selected = books.mapTo(mutableSetOf()) { it.id }
                                    }
                                },
                            )
                            BottomBarToolItem(
                                icon = ShelfIcons.Invert,
                                label = "反选",
                                enabled = shelfInteractive,
                                focused = focusedKey == ShelfFocusKey.BottomInvert,
                                hold = kbHold,
                                onHover = { focusedKey = ShelfFocusKey.BottomInvert },
                                onClick = { books.forEach { b -> selected = if (b.id in selected) selected - b.id else selected + b.id } },
                            )
                            BottomBarToolItem(
                                icon = ShelfIcons.Group, label = "分类", enabled = shelfInteractive,
                                focused = focusedKey == ShelfFocusKey.BottomTagManage,
                                hold = kbHold,
                                onHover = { focusedKey = ShelfFocusKey.BottomTagManage },
                                onClick = { openTagManageDialog() },
                            )
                            BottomBarToolItem(
                                icon = ShelfIcons.Delete, label = "删除",
                                enabled = shelfInteractive && selected.isNotEmpty(),
                                focused = focusedKey == ShelfFocusKey.BottomDelete,
                                hold = kbHold,
                                onHover = { focusedKey = ShelfFocusKey.BottomDelete },
                                onClick = { deleteConfirm = true },
                            )
                            if (fileManagerHost != null) {
                                BottomBarToolItem(
                                    icon = ShelfIcons.Export, label = "导出",
                                    enabled = shelfInteractive && selected.isNotEmpty(),
                                    focused = focusedKey == ShelfFocusKey.BottomExport,
                                    hold = kbHold,
                                    onHover = { focusedKey = ShelfFocusKey.BottomExport },
                                    onClick = {
                                        val ids = selected.toList()
                                        if (ids.isNotEmpty()) openFileManager(exportRequest(ids))
                                    },
                                )
                            }
                        } else {
                            BottomBarToolItem(
                                icon = if (view == ShelfView.Grid) ShelfIcons.GridView else ShelfIcons.ListView,
                                label = if (view == ShelfView.Grid) "网格" else "列表",
                                enabled = shelfInteractive,
                                focused = focusedKey == ShelfFocusKey.BottomView,
                                hold = kbHold,
                                onHover = { focusedKey = ShelfFocusKey.BottomView },
                                onClick = {
                                    val next = if (view == ShelfView.Grid) ShelfView.CoverList else ShelfView.Grid
                                    viewName = next.name
                                    onPersistView(next)
                                },
                            )
                            BottomBarToolItem(
                                icon = ShelfIcons.Import, label = "导入", enabled = shelfInteractive,
                                focused = focusedKey == ShelfFocusKey.BottomImport,
                                hold = kbHold,
                                onHover = { focusedKey = ShelfFocusKey.BottomImport },
                                onClick = {
                                    if (fileManagerHost != null) {
                                        openFileManager(
                                            FileManagerRequest(FileManagerMode.Import, FileManagerKind.Book),
                                        )
                                    } else {
                                        picker.launch()
                                    }
                                },
                            )
                            BottomBarToolItem(
                                icon = BarIcons.Gear, label = "设置", enabled = shelfInteractive,
                                focused = focusedKey == ShelfFocusKey.BottomSettings,
                                hold = kbHold,
                                onHover = { focusedKey = ShelfFocusKey.BottomSettings },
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
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    userScrollEnabled = shelfInteractive && !editMode && !remoteSelecting,
                    beyondViewportPageCount = 1,
                ) { page ->
                    if (page == 0) {
                if (books.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = when {
                                allBooks.isEmpty() -> "书架上还没有书"
                                tagFilterIds == setOf(ShelfTagFilter.Untagged) -> "还没有未分类的书"
                                else -> "没有符合这些分类的书"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                } else {
                    when (view) {
                        ShelfView.Grid -> {
                            Box(modifier = Modifier.fillMaxSize()) {
                                LazyVerticalGrid(
                                    // 列数跟着可用宽度增减；封面本身固定为档位换算出的宽度，窗口缩放不会改它。
                                    // 最小列宽就是封面宽，封面之间的间距下限由 horizontalArrangement 决定，
                                    // 沿用旧平板 4 列时的 16dp，不再把间距重复算进 minSize 撑出大空隙。
                                    state = shelfGridState,
                                    columns = GridCells.Adaptive(minSize = coverWidth),
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    items(books, key = { it.id }) { book ->
                                        val sel = book.id in selected
                                        val dragBooks = if (editMode && sel) books.filter { it.id in selected } else listOf(book)
                                        val dragModifier = if (shelfInteractive && fileManagerRequest == null && shelfDragHost != null) {
                                            shelfDragHost.dragOutModifier(dragBooks, exportRequest(dragBooks.map { it.id }))
                                        } else {
                                            Modifier
                                        }
                                        BookCoverGridItem(
                                            book = book,
                                            selected = sel,
                                            editMode = editMode,
                                            enabled = shelfInteractive,
                                            focused = focusedKey == ShelfFocusKey.Book(book.id),
                                            hold = kbHold,
                                            onHover = {
                                                focusMode = false
                                                focusedKey = ShelfFocusKey.Book(book.id)
                                            },
                                            coverWidth = coverWidth,
                                            coverCache = coverCache,
                                            loadCover = host::loadCover,
                                            dragModifier = dragModifier,
                                            onClick = {
                                                // 焦点选择状态下点按不撤掉该状态：栏上焦点继续留在原处，
                                                // 进编辑、开书或回到书架后都还能接着用。
                                                if (!focusMode) focusedKey = ShelfFocusKey.Book(book.id)
                                                if (editMode) {
                                                    selected = if (sel) selected - book.id else selected + book.id
                                                } else {
                                                    // 先开书、后记时间：阅读排序不能在书页打开前挪动书架行。
                                                    host.openBook(book)
                                                }
                                            },
                                            onLongClick = {
                                                if (!focusMode) focusedKey = ShelfFocusKey.Book(book.id)
                                                selected = selected + book.id
                                            },
                                        )
                                    }
                                }
                                OverlayScrollbar(
                                    gridState = shelfGridState,
                                    itemCount = books.size,
                                    color = p.panelFg.copy(alpha = 0.30f),
                                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
                                )
                            }
                        }
                        ShelfView.CoverList -> {
                            Box(modifier = Modifier.fillMaxSize()) {
                                LazyColumn(
                                    state = shelfListState,
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    items(books, key = { it.id }) { book ->
                                        val sel = book.id in selected
                                        val dragBooks = if (editMode && sel) books.filter { it.id in selected } else listOf(book)
                                        val dragModifier = if (shelfInteractive && fileManagerRequest == null && shelfDragHost != null) {
                                            shelfDragHost.dragOutModifier(dragBooks, exportRequest(dragBooks.map { it.id }))
                                        } else {
                                            Modifier
                                        }
                                        CoverListRow(
                                            book = book,
                                            selected = sel,
                                            editMode = editMode,
                                            enabled = shelfInteractive,
                                            focused = focusedKey == ShelfFocusKey.Book(book.id),
                                            hold = kbHold,
                                            onHover = {
                                                focusMode = false
                                                focusedKey = ShelfFocusKey.Book(book.id)
                                            },
                                            coverCache = coverCache,
                                            loadCover = host::loadCover,
                                            dragModifier = dragModifier,
                                            onClick = {
                                                // 焦点选择状态下点按不撤掉该状态：栏上焦点继续留在原处，
                                                // 进编辑、开书或回到书架后都还能接着用。
                                                if (!focusMode) focusedKey = ShelfFocusKey.Book(book.id)
                                                if (editMode) {
                                                    selected = if (sel) selected - book.id else selected + book.id
                                                } else {
                                                    // 先开书、后记时间：阅读排序不能在书页打开前挪动书架行。
                                                    host.openBook(book)
                                                }
                                            },
                                            onLongClick = {
                                                if (!focusMode) focusedKey = ShelfFocusKey.Book(book.id)
                                                selected = selected + book.id
                                            },
                                        )
                                    }
                                }
                                OverlayScrollbar(
                                    listState = shelfListState,
                                    itemCount = books.size,
                                    color = p.panelFg.copy(alpha = 0.30f),
                                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
                                )
                            }
                        }
                    }
                }
                    } else {
                        RemoteLibraryPage(
                            repository = repository,
                            host = host,
                            snackbarHostState = snackbarHostState,
                            addRequestToken = remoteAddToken,
                            searchRequestToken = remoteSearchToken,
                            prevPageRequestToken = remotePrevPageToken,
                            nextPageRequestToken = remoteNextPageToken,
                            backRequestToken = remoteBackToken,
                            refreshRequestToken = remoteRefreshToken,
                            pageActive = !onShelfPage,
                            enabled = shelfInteractive && !onShelfPage,
                            coverWidth = remoteCoverWidth,
                            // 传用户视图、不传强制视图：目录的仅列表由页面渲染侧按条目
                            // 有无导航链接首帧同步判（见 RemoteLibraryPage 的 isDirectoryFeed）。
                            // 若传宿主强制视图，回书库首页时强制标记要等页面下一拍上报才
                            // 复位，首页会按列表视图闪一帧再弹回用户视图。
                            view = remoteView,
                            onFeedBrowsingChange = { remoteAtFeed = it },
                            onFeedHeaderChange = { title -> remoteFeedTitle = title },
                            onFeedDirectoriesChange = { remoteFeedIsDirectories = it },
                            onSearchAvailableChange = { remoteSearchAvailable = it },
                            onFeedPagingChange = { canGoBack, canGoForward ->
                                remoteCanGoBack = canGoBack
                                remoteCanGoForward = canGoForward
                            },
                            selectedSourceIds = remoteSelectedIds,
                            onSourceListChange = { remoteSources = it },
                            onToggleSourceSelect = { id ->
                                remoteSelectedIds =
                                    if (id in remoteSelectedIds) remoteSelectedIds - id else remoteSelectedIds + id
                            },
                            onLongPressSourceSelect = { id -> remoteSelectedIds = remoteSelectedIds + id },
                            focusedKey = focusedKey,
                            focusRevealToken = remoteFocusRevealTick,
                            onFocusRowsChange = { remoteFocusRows = it },
                            onHoverFocus = { key ->
                                focusMode = false
                                focusedKey = key
                            },
                            hold = kbHold,
                            activation = remoteActivation,
                            onOverlayChange = { remoteOverlayOpen = it },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                // 焦点选择状态才给中间内容区加遮罩（用户层·共享 UI）：与阅读页上下栏露出时的
                // 书页遮罩同一口径，按界面配色深浅取反色（浅色界面压深、深色界面提亮），只盖
                // 中间书架/远程书库，不盖顶栏与底栏；无指针处理，点按、拖动与滚动条照常穿透。
                if (focusMode && focusVisible) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(uiScrimColor(p.dark).copy(alpha = UiScrimAlpha)),
                    )
                }

                // 外部文件拖入书架页时的松手提示；覆盖整页但不拦截指针。
                if (externalDropActive && onShelfPage && shelfInteractive && fileManagerRequest == null && !editMode) {
                    Box(
                        modifier = Modifier.fillMaxSize().background(Color(0x662B2B2B)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(shelfPanelBg)
                                .padding(horizontal = 28.dp, vertical = 22.dp),
                        ) {
                            Text("松开导入 EPUB 书籍", color = shelfPanelPalette.text, fontSize = 16.sp)
                        }
                    }
                }

                // 顶部导入进度提示：纯透明覆盖层，不拦截触摸
                if (importing && onShelfPage) {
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
                    ConfirmAlertDialog(
                        title = "重复图书",
                        text = "${prompt.items.joinToString("、") { it.second }}已存在，覆盖吗？",
                        confirmLabel = "覆盖",
                        onConfirm = { confirmOverwrite() },
                        onDismiss = { skipOverwrite() },
                        containerColor = shelfPanelBg,
                        contentColor = shelfPanelPalette.text,
                        dismissLabel = "跳过",
                    )
                }

                // 删除确认弹窗：删除书籍会连带清掉阅读进度与标注，先让读者确认一次。
                if (deleteConfirm) {
                    ConfirmAlertDialog(
                        title = "删除书籍",
                        text = "确定删除选中的 ${selected.size} 本吗？书籍及其阅读记录会一并删除，且无法恢复。",
                        confirmLabel = "删除",
                        onConfirm = {
                            deleteConfirm = false
                            deleteSelected()
                        },
                        onDismiss = { deleteConfirm = false },
                        containerColor = shelfPanelBg,
                        contentColor = shelfPanelPalette.text,
                    )
                }

                // 远程书库首页的删除确认弹窗：与书架删除弹窗同款排布，只删链接配置。
                if (remoteDeleteConfirm) {
                    val one = remoteSources.firstOrNull { it.id in remoteSelectedIds }
                    ConfirmAlertDialog(
                        title = "删除书库链接",
                        text = if (remoteSelectedIds.size == 1 && one != null)
                            "确定删除「${one.name}」吗？只删除链接配置，不影响已下载到本地的书。"
                        else
                            "确定删除选中的 ${remoteSelectedIds.size} 个书库链接吗？只删除链接配置，不影响已下载到本地的书，且无法恢复。",
                        confirmLabel = "删除",
                        onConfirm = {
                            remoteDeleteConfirm = false
                            deleteRemoteSelected()
                        },
                        onDismiss = { remoteDeleteConfirm = false },
                        containerColor = shelfPanelBg,
                        contentColor = shelfPanelPalette.text,
                    )
                }

                // 分类弹窗：同一入口切「勾选」和「管理」两个模式，互不干扰。
                if (tagAssignOpen) {
                    val tagKeys = rememberDialogKeys()
                    var tagFocusRow by remember {
                        mutableStateOf(if (tagAssignRows.isNotEmpty()) 0 else -1)
                    }
                    var tagBottomFocus by remember { mutableStateOf(0) }

                    fun revealTagRow(index: Int, dir: Int = 0) {
                        if (index in tagAssignRows.indices) {
                            scope.ensureListVisible(tagListScrollState, index, dir)
                        }
                    }

                    fun clampTagFocus() {
                        tagFocusRow = when {
                            tagAssignRows.isEmpty() -> -1
                            tagFocusRow < 0 -> -1
                            tagFocusRow >= tagAssignRows.size -> tagAssignRows.lastIndex
                            else -> tagFocusRow
                        }
                    }

                    fun commitTagEdit(): Boolean {
                        val id = renamingTagId ?: return true
                        commitCurrentInlineEdit()
                        if (renamingTagId != null) return false
                        val idx = tagAssignRows.indexOfFirst { it.tagId == id }
                        if (idx >= 0) {
                            tagFocusRow = idx
                            revealTagRow(idx)
                        } else {
                            clampTagFocus()
                        }
                        tagKeys.requestFocus()
                        return true
                    }

                    fun addTagRow() {
                        if (savingTagChanges) return
                        val newIndex = tagAssignRows.size
                        addNewTagRow()
                        if (tagAssignRows.size > newIndex) tagFocusRow = newIndex
                    }

                    fun activateTagControl() {
                        if (savingTagChanges) return
                        if (tagFocusRow >= 0) {
                            tagAssignRows.getOrNull(tagFocusRow)?.let { cycleTagRow(it.tagId) }
                            return
                        }
                        when (tagBottomFocus) {
                            0 -> addTagRow()
                            1 -> cancelTagChanges()
                            2 -> confirmTagChanges()
                        }
                    }

                    fun moveTagLinear(dir: Int) {
                        val total = tagAssignRows.size + 3
                        if (total <= 0 || savingTagChanges) return
                        var index = if (tagFocusRow >= 0) {
                            tagFocusRow.coerceIn(0, tagAssignRows.lastIndex.coerceAtLeast(0))
                        } else {
                            tagAssignRows.size + tagBottomFocus
                        }
                        repeat(total) {
                            index = ((index + dir) % total + total) % total
                            if (index < tagAssignRows.size) {
                                tagFocusRow = index
                                revealTagRow(index, dir)
                                return
                            }
                            tagFocusRow = -1
                            tagBottomFocus = index - tagAssignRows.size
                            return
                        }
                    }

                    fun moveTagVertical(dir: Int) {
                        val n = tagAssignRows.size
                        if (n == 0) {
                            tagFocusRow = -1
                            return
                        }
                        if (tagFocusRow < 0) {
                            val next = if (dir < 0) n - 1 else 0
                            tagFocusRow = next
                            revealTagRow(next, dir)
                        } else {
                            val next = tagFocusRow + dir
                            if (next in 0 until n) {
                                tagFocusRow = next
                                revealTagRow(next, dir)
                            } else {
                                tagFocusRow = -1
                            }
                        }
                    }

                    fun moveTagHorizontal(dir: Int) {
                        if (tagFocusRow < 0) {
                            tagBottomFocus = ((tagBottomFocus + dir) % 3 + 3) % 3
                        }
                    }

                    fun removeTagRow(index: Int, row: TagAssignment) {
                        deleteTagRow(row)
                        tagFocusRow = when {
                            tagAssignRows.isEmpty() -> -1
                            index >= tagAssignRows.size -> tagAssignRows.lastIndex
                            else -> index
                        }
                        revealTagRow(tagFocusRow)
                        tagKeys.requestFocus()
                    }

                    fun editTagRow(index: Int, row: TagAssignment) {
                        tagFocusRow = index
                        tagBottomFocus = 0
                        tagRowOpenKey = null
                        startInlineEdit(row)
                        revealTagRow(index)
                    }

                    LaunchedEffect(renamingTagId) {
                        if (renamingTagId == null) {
                            withFrameNanos { }
                            tagKeys.requestFocus()
                        }
                    }
                    LaunchedEffect(tagAssignRows.size) {
                        if (tagAssignRows.isEmpty()) {
                            tagFocusRow = -1
                        } else if (tagFocusRow >= tagAssignRows.size) {
                            tagFocusRow = tagAssignRows.lastIndex
                        }
                    }

                    tagKeys.keyHandler = { event ->
                        if (savingTagChanges) {
                            false
                        } else if (renamingTagId != null) {
                            when (event.key) {
                                Key.Escape -> {
                                    val editingIndex = tagAssignRows.indexOfFirst { it.tagId == renamingTagId }
                                    val editingRow = tagAssignRows.getOrNull(editingIndex)
                                    if (editingRow?.isNew == true) {
                                        deleteTagRow(editingRow)
                                        tagFocusRow = when {
                                            tagAssignRows.isEmpty() -> -1
                                            editingIndex >= tagAssignRows.size -> tagAssignRows.lastIndex
                                            else -> editingIndex
                                        }
                                    } else {
                                        cancelInlineEdit()
                                    }
                                    tagKeys.requestFocus()
                                    true
                                }
                                Key.Tab -> {
                                    if (commitTagEdit()) {
                                        moveTagLinear(if (event.isShiftPressed) -1 else 1)
                                        tagKeys.requestFocus()
                                    }
                                    true
                                }
                                Key.Enter, Key.NumPadEnter -> {
                                    commitTagEdit()
                                    true
                                }
                                Key.DirectionUp, Key.DirectionDown -> {
                                    if (commitTagEdit()) {
                                        moveTagVertical(if (event.key == Key.DirectionUp) -1 else 1)
                                        tagKeys.requestFocus()
                                    }
                                    true
                                }
                                else -> false
                            }
                        } else {
                            when (event.key) {
                                Key.Escape -> {
                                    cancelTagChanges()
                                    true
                                }
                                Key.DirectionUp -> {
                                    moveTagVertical(-1)
                                    true
                                }
                                Key.DirectionDown -> {
                                    moveTagVertical(1)
                                    true
                                }
                                Key.DirectionLeft -> {
                                    moveTagHorizontal(-1)
                                    true
                                }
                                Key.DirectionRight -> {
                                    moveTagHorizontal(1)
                                    true
                                }
                                Key.Tab -> {
                                    moveTagLinear(if (event.isShiftPressed) -1 else 1)
                                    true
                                }
                                Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                                    activateTagControl()
                                    true
                                }
                                Key.Delete -> {
                                    val index = tagFocusRow
                                    if (index >= 0) {
                                        tagAssignRows.getOrNull(index)?.let { row ->
                                            removeTagRow(index, row)
                                        }
                                        true
                                    } else {
                                        false
                                    }
                                }
                                Key.F2 -> {
                                    val index = tagFocusRow
                                    if (index >= 0) {
                                        tagAssignRows.getOrNull(index)?.let { row ->
                                            editTagRow(index, row)
                                        }
                                        true
                                    } else {
                                        false
                                    }
                                }
                                else -> false
                            }
                        }
                    }

                    AlertDialog(
                        onDismissRequest = { if (!savingTagChanges) cancelTagChanges() },
                    ) {
                        Surface(
                            color = shelfPanelBg,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .widthIn(max = AppDialogMaxWidth)
                                .then(tagKeys.rootModifier()),
                        ) {
                            Column(modifier = Modifier.padding(vertical = 12.dp)) {
                                // 就地编辑的那一行：新增和左滑改名都会把输入框放进这一行。
                                val editingRow = tagAssignRows.firstOrNull { it.tagId == renamingTagId }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp)
                                        .heightIn(max = 360.dp),
                                ) {
                                    // 标题固定，列表单独滚动；输入框直接落在列表行里。
                                    Text(
                                        "分类设置和管理",
                                        color = p.panelFg,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(max = 240.dp),
                                    ) {
                                    LazyColumn(
                                        modifier = Modifier.fillMaxWidth(),
                                        state = tagListScrollState,
                                    ) {
                                        if (tagAssignRows.isEmpty()) {
                                            item {
                                                Text(
                                                    text = "还没有分类",
                                                    color = p.panelMuted,
                                                    fontSize = 14.sp,
                                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                                )
                                            }
                                        }
                                        itemsIndexed(tagAssignRows, key = { _, row -> row.tagId }) { index, row ->
                                            val isEditing = editingRow?.tagId == row.tagId
                                            val rowFocused = tagFocusRow == index && !isEditing
                                            SwipeRevealRow(
                                                rowKey = "tag:${row.tagId}",
                                                openKey = tagRowOpenKey,
                                                onOpenChange = { tagRowOpenKey = it },
                                                modifier = Modifier.background(
                                                    if (isEditing || (rowFocused && LocalPanelFocusVisible.current)) p.pressed else Color.Transparent,
                                                ),
                                                action = SwipeAction(
                                                    label = "删除",
                                                    tone = SwipeActionTone.Delete,
                                                    onClick = { deleteTagRow(row) },
                                                ),
                                                secondaryAction = SwipeAction(
                                                    label = "改名",
                                                    tone = SwipeActionTone.Edit,
                                                    icon = ShelfIcons.Edit,
                                                    onClick = { startInlineEdit(row) },
                                                ),
                                            ) {
                                                val rowClickable = tagRowOpenKey != "tag:${row.tagId}" && !isEditing
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .focusHover(
                                                            enabled = rowClickable,
                                                            hold = tagKeys.kbHold,
                                                            hoverKey = index,
                                                            onHover = {
                                                                tagFocusRow = index
                                                                tagBottomFocus = 0
                                                            },
                                                        )
                                                        .plainClickable(enabled = rowClickable) {
                                                            tagFocusRow = index
                                                            tagBottomFocus = 0
                                                            cycleTagRow(row.tagId)
                                                        }
                                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    // 有选中书时整行点按算设分类；左滑露出按钮时禁用，改名改由左滑按钮就地编辑。
                                                    if (selected.isNotEmpty()) {
                                                        TagStateMark(row.state)
                                                        Spacer(modifier = Modifier.width(12.dp))
                                                    }
                                                    Box(
                                                        modifier = Modifier.weight(1f),
                                                        contentAlignment = Alignment.CenterStart,
                                                    ) {
                                                        if (isEditing) {
                                                            // 输入框真正组合出来后再聚焦：新增行还没进视口时，父层抢焦点会失败。
                                                            LaunchedEffect(Unit) { renameFocusRequester.requestFocus() }
                                                            CompositionLocalProvider(
                                                                LocalTextSelectionColors provides TextSelectionColors(
                                                                    handleColor = Color.Transparent,
                                                                    backgroundColor = Color(SELECTION_FILL_ARGB),
                                                                ),
                                                            ) {
                                                                BasicTextField(
                                                                    value = TextFieldValue(
                                                                        text = renameInput,
                                                                        selection = tagInputSelection,
                                                                    ),
                                                                    onValueChange = { field ->
                                                                        tagInputSelection = field.selection
                                                                        renameInput = field.text
                                                                    },
                                                                    modifier = Modifier
                                                                        .fillMaxWidth()
                                                                        .focusRequester(renameFocusRequester)
                                                                        .onFocusChanged { tagInputFocused = it.isFocused },
                                                                    singleLine = true,
                                                                    textStyle = TextStyle(color = p.panelFg, fontSize = 16.sp),
                                                                    cursorBrush = SolidColor(p.panelFg),
                                                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                                                    keyboardActions = KeyboardActions(
                                                                        onDone = { commitCurrentInlineEdit() },
                                                                    ),
                                                                    onTextLayout = { tagInputLayout = it },
                                                                    decorationBox = { innerTextField ->
                                                                        Box(
                                                                            modifier = Modifier.fillMaxWidth(),
                                                                            contentAlignment = Alignment.CenterStart,
                                                                        ) {
                                                                            if (renameInput.isEmpty()) {
                                                                                Text(
                                                                                    if (row.isNew) "新分类名" else "分类名",
                                                                                    color = p.placeholderFg,
                                                                                    fontSize = 16.sp,
                                                                                )
                                                                            }
                                                                            innerTextField()
                                                                            if (tagInputFocused && !tagInputSelection.collapsed) {
                                                                                Canvas(Modifier.matchParentSize()) {
                                                                                    val layout = tagInputLayout ?: return@Canvas
                                                                                    val len = layout.layoutInput.text.length
                                                                                    val radius = SELECTION_HANDLE_RADIUS_DP.dp.toPx()
                                                                                    val white = Color.White
                                                                                    val ink = Color(SELECTION_HANDLE_ARGB)
                                                                                    for (rect in listOf(
                                                                                        layout.getCursorRect(
                                                                                            tagInputSelection.start.coerceIn(0, len),
                                                                                        ),
                                                                                        layout.getCursorRect(
                                                                                            tagInputSelection.end.coerceIn(0, len),
                                                                                        ),
                                                                                    )) {
                                                                                        val center = Offset(
                                                                                            x = rect.left.coerceIn(
                                                                                                radius,
                                                                                                (size.width - radius).coerceAtLeast(radius),
                                                                                            ),
                                                                                            y = rect.bottom.coerceIn(
                                                                                                radius,
                                                                                                (size.height - radius).coerceAtLeast(radius),
                                                                                            ),
                                                                                        )
                                                                                        drawCircle(color = white, radius = radius + 2f, center = center)
                                                                                        drawCircle(color = ink, radius = radius, center = center)
                                                                                    }
                                                                                }
                                                                            }
                                                                        }
                                                                    },
                                                                )
                                                            }
                                                        } else {
                                                            Text(
                                                                row.name,
                                                                color = p.panelFg,
                                                                modifier = Modifier.fillMaxWidth(),
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    OverlayScrollbar(
                                        listState = tagListScrollState,
                                        color = p.panelFg.copy(alpha = 0.30f),
                                        modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
                                    )
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val bottomActive = tagFocusRow < 0
                                    DialogButton(
                                        onClick = {
                                            tagFocusRow = -1
                                            tagBottomFocus = 0
                                            addNewTagRow()
                                        },
                                        active = bottomActive && tagBottomFocus == 0,
                                        enabled = !savingTagChanges,
                                        p = p,
                                        hold = tagKeys.kbHold,
                                        onHover = { tagFocusRow = -1; tagBottomFocus = 0 },
                                    ) {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Icon(
                                                AppIcons.AddCircle,
                                                contentDescription = null,
                                                tint = p.panelFg,
                                                modifier = Modifier.size(20.dp),
                                            )
                                            Text("添加", color = p.panelFg)
                                        }
                                    }
                                    Row {
                                        DialogButton(
                                            onClick = {
                                                tagFocusRow = -1
                                                tagBottomFocus = 1
                                                cancelTagChanges()
                                            },
                                            active = bottomActive && tagBottomFocus == 1,
                                            enabled = !savingTagChanges,
                                            p = p,
                                            hold = tagKeys.kbHold,
                                            onHover = { tagFocusRow = -1; tagBottomFocus = 1 },
                                        ) {
                                            Column(
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                Icon(
                                                    AppIcons.Cancel,
                                                    contentDescription = null,
                                                    tint = p.panelFg,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                                Text("取消", color = p.panelFg)
                                            }
                                        }
                                        DialogButton(
                                            onClick = {
                                                tagFocusRow = -1
                                                tagBottomFocus = 2
                                                confirmTagChanges()
                                            },
                                            active = bottomActive && tagBottomFocus == 2,
                                            enabled = !savingTagChanges,
                                            p = p,
                                            hold = tagKeys.kbHold,
                                            onHover = { tagFocusRow = -1; tagBottomFocus = 2 },
                                        ) {
                                            Column(
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                Icon(
                                                    AppIcons.CheckCircle,
                                                    contentDescription = null,
                                                    tint = p.panelFg,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                                Text("确定", color = p.panelFg)
                                            }
                                        }
                                    }
                                }
                        }
                    }
                }
                }

            }
        }
        // 应用内文件管理器：整屏覆盖书架，关闭后回到原状态；导入/导出进度与结果都在文件管理器的弹窗里。
        val fmHost = fileManagerHost
        val fmRequest = fileManagerRequest
        if (fmHost != null && fmRequest != null) {
            FileManagerScreen(
                request = fmRequest,
                host = fmHost,
                onClose = { _ -> fileManagerRequest = null },
                modifier = Modifier.fillMaxSize(),
                // 焦点选择状态延续（用户层·共享 UI）：离开书架时键盘正处于焦点选择，
                // 本页就带中间遮罩开页、焦点落在返回书架；书架的 focusedKey/focusMode
                // 被覆盖层挂起而不清除，用键盘或鼠标关掉本页回来仍是同一焦点。
                desktop = isDesktop,
                startInFocusSelection = focusMode,
            )
        }
        // 抽屉与遮罩从系统状态栏下方起算：状态栏继续显示书架顶栏配色，面板不与之重叠。
        Column(modifier = Modifier.fillMaxSize()) {
            Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
            Box(modifier = Modifier.weight(1f)) {
                ShelfSettingsPanel(
                    visible = settingsOpen,
                    colorTheme = colorTheme,
                    // 一根滑块管两个值：显/改当前显示页对应的封面档位。面板带全屏遮罩，
                    // 开着时切不了页；值在重组时取，打开必然落在当前页的档位上。
                    coverSize = if (onShelfPage) coverSize else remoteCover,
                    exportNotes = exportNotes,
                    exportBookSettings = exportBookSettings,
                    exportBookmarks = exportBookmarks,
                    exportRevisions = exportRevisions,
                    exportRevisionsIntoText = exportRevisionsIntoText,
                    onPickTheme = { mode -> onColorThemeChange(mode) },
                    onCoverSizePreview = { if (onShelfPage) coverSize = it else remoteCover = it },
                    onCoverSizeCommit = { if (onShelfPage) onShelfCoverSizeChange(it) else onRemoteCoverSizeChange(it) },
                    onExportNotesChange = { exportNotes = it; onExportNotesChange(it) },
                    onExportBookSettingsChange = {
                        exportBookSettings = it; onExportBookSettingsChange(it)
                    },
                    onExportBookmarksChange = { exportBookmarks = it; onExportBookmarksChange(it) },
                    onExportRevisionsChange = { exportRevisions = it; onExportRevisionsChange(it) },
                    onExportRevisionsIntoTextChange = { exportRevisionsIntoText = it; onExportRevisionsIntoTextChange(it) },
                    networkServiceHost = networkServiceHost,
                    onDismiss = { settingsOpen = false },
                )
            }
        }
    }
}

/**
 * 桌面切页按钮（用户层）：竖长方形圆角 + 箭头，钉在顶栏页码圆点两侧。
 * 不可用时置灰且点不动；箭头取顶栏前景色（与底栏按钮同口径），按下时淡高亮（与返回帽同款）。
 */
@Composable
private fun PageSwitchButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focused: Boolean = false,
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
) {
    val p = appPalette()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = modifier
            .size(width = 24.dp, height = 32.dp)
            .systemHover(active = focused, pressed = pressed && enabled, shape = shape, enabled = enabled, hold = hold, onHover = onHover)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (enabled) p.barFg else p.placeholderFg,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** 封面缩略图：宿主解码失败或无封面时，回退到「灰底 + 书名首字」占位。 */
@Composable
private fun CoverThumb(
    book: ShelfBook,
    contentScale: ContentScale,
    targetWidth: Dp,
    coverCache: ShelfCoverCache,
    loadCover: suspend (coverRef: String?, targetWidthPx: Int) -> ImageBitmap?,
    modifier: Modifier = Modifier,
) {
    val p = appPalette()
    val targetWidthPx = with(LocalDensity.current) {
        targetWidth.roundToPx().coerceAtLeast(1)
    }
    // 按 64px 一档采样：拖动封面尺寸滑块时不会每变 1px 就重新解码一张。
    val decodeWidthPx = ((targetWidthPx + 63) / 64) * 64
    val key = book.coverRef
    val bmp by produceState<ImageBitmap?>(
        initialValue = key?.let(coverCache::peek),
        key,
        decodeWidthPx,
        loadCover,
    ) {
        if (key == null) {
            value = null
            return@produceState
        }
        val cached = coverCache.get(key)
        value = if (cached != null && cached.width >= decodeWidthPx) {
            cached
        } else {
            val loaded = loadCover(key, decodeWidthPx)
            if (loaded != null) coverCache.put(key, loaded)
            loaded ?: cached
        }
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

/** 网格条目：2:3 封面 + 下方书名；编辑态整格压暗并套橙色粗框，不再用封面角落的圆圈。 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun BookCoverGridItem(
    book: ShelfBook,
    selected: Boolean,
    editMode: Boolean,
    enabled: Boolean = true,
    focused: Boolean = false,
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
    coverWidth: Dp,
    coverCache: ShelfCoverCache,
    loadCover: suspend (coverRef: String?, targetWidthPx: Int) -> ImageBitmap?,
    dragModifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val p = appPalette()
    val showSelected = editMode && selected
    val shape = RoundedCornerShape(8.dp)
    // 列宽由可用空间决定，封面宽固定；在格子里居中，窗口变宽时不会一路往左贴。
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .width(coverWidth)
                .then(dragModifier)
                .then(
                    if (showSelected) {
                        Modifier.selectionFrame(cornerRadius = 8.dp, color = SelectionOrange)
                    } else {
                        Modifier
                    }
                )
                .systemHoverTint(active = focused, shape = shape, enabled = enabled, hold = hold, onHover = onHover)
                .plainCombinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick),
        ) {
            Column(
                modifier = Modifier.width(coverWidth),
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
                        targetWidth = coverWidth,
                        coverCache = coverCache,
                        loadCover = loadCover,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(2f / 3f)
                            .clip(RoundedCornerShape(6.dp)),
                    )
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
            if (showSelected) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .clip(shape)
                        .background(SelectedScrim),
                )
            }
        }
    }
}

/** 图片列表行：左侧 2:3 封面缩略 + 右侧书名/作者；编辑态整行套橙色粗框、封面压暗。 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun CoverListRow(
    book: ShelfBook,
    selected: Boolean,
    editMode: Boolean,
    enabled: Boolean = true,
    focused: Boolean = false,
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
    coverCache: ShelfCoverCache,
    loadCover: suspend (coverRef: String?, targetWidthPx: Int) -> ImageBitmap?,
    dragModifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val p = appPalette()
    val focusVisible = LocalPanelFocusVisible.current
    val showSelected = editMode && selected
    val rowShape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(dragModifier)
            .systemHover(
                active = focused,
                shape = rowShape,
                rest = if (showSelected) p.pressed else Color.Transparent,
                enabled = enabled,
                hold = hold,
                onHover = onHover,
            )
            .then(
                if (showSelected) {
                    Modifier.selectionFrame(cornerRadius = 10.dp, color = SelectionOrange)
                } else {
                    Modifier
                }
            )
            .plainCombinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick)
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(52.dp, 78.dp)
                .clip(RoundedCornerShape(4.dp)),
        ) {
            CoverThumb(
                book = book,
                contentScale = ContentScale.Crop,
                targetWidth = 52.dp,
                coverCache = coverCache,
                loadCover = loadCover,
                modifier = Modifier.fillMaxSize(),
            )
            if (showSelected || (focused && focusVisible)) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(SelectedScrim),
                )
            }
        }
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
    }
}

/** 分类筛选按钮 + 下拉；普通态和编辑态共用，保证两态位置与手感一致。 */
@Composable
private fun ShelfTagFilterControl(
    tags: List<ShelfTag>,
    selectedIds: Set<Long>,
    expanded: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    onToggle: (Long) -> Unit,
    onSelectAll: () -> Unit,
    onInvert: () -> Unit,
    focused: Boolean = false,
    hold: Boolean = false,
    onHover: (() -> Unit)? = null,
) {
    val p = appPalette()
    val shape = RoundedCornerShape(8.dp)
    Box {
        Text(
            text = "分类显示 ▼",
            fontSize = 14.sp,
            color = p.barFg,
            modifier = Modifier
                .systemHover(active = focused, shape = shape, enabled = enabled, hold = hold, onHover = onHover)
                .plainClickable(enabled = enabled) { onOpen() }
                .padding(horizontal = 10.dp, vertical = 6.dp),
        )
        ShelfTagDropdown(
            expanded = expanded && enabled,
            onDismiss = onDismiss,
            tags = sortedShelfTags(tags),
            selectedIds = selectedIds,
            onToggle = onToggle,
            onSelectAll = onSelectAll,
            onInvert = onInvert,
        )
    }
}

/** 分类按名字排序：中文拼音序，和字体族列表同一套比较器，两端顺序一致。 */
private fun sortedShelfTags(tags: List<ShelfTag>): List<ShelfTag> =
    tags.sortedWith(compareBy(familyNameComparator()) { it.name })

private fun sortedTagRows(rows: List<TagAssignment>): List<TagAssignment> =
    rows.sortedWith(compareBy(familyNameComparator()) { it.name })

/** 三态勾选框：黑勾=全选，空框=清空，灰勾=部分/保持原样；图标走项目根目录的 Material SVG。 */
@Composable
private fun TagStateMark(state: TagSelectState, size: Dp = 28.dp) {
    val p = appPalette()
    // 灰勾要一眼区别于黑勾：浅色主题用更浅的灰，深色主题也不能亮到跟白勾混。
    val gray = if (p.dark) Color(0xFF8E8E93) else Color(0xFFB8B2A8)
    val (icon, tint) = when (state) {
        TagSelectState.Checked -> ShelfIcons.CheckBox to p.barFg
        TagSelectState.Partial -> ShelfIcons.CheckBox to gray
        TagSelectState.Unchecked -> ShelfIcons.CheckBoxOutlineBlank to p.panelBorder
    }
    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(size))
}


/**
 * 分类筛选下拉（用户层·共享）：「全选 / 反选」两个按钮，下面是可以多选打勾的分类列表。
 * 只负责筛选；新增、改名、删除都在分类对话框里做，删分类只清关联、书不动。
 */
@Composable
private fun ShelfTagDropdown(
    expanded: Boolean,
    onDismiss: () -> Unit,
    tags: List<ShelfTag>,
    selectedIds: Set<Long>,
    onToggle: (Long) -> Unit,
    onSelectAll: () -> Unit,
    onInvert: () -> Unit,
) {
    val p = appPalette()
    val shelfPanelPalette = readerPanelPalette(p.dark)
    val rows = remember(tags) { sortedShelfTags(tags) }
    // 键盘焦点行：0 = 「全选 / 反选」同一行，1 = 未分类，2.. = 各分类。
    // 左右只在第 0 行的两个控件间移动；上下按行移动，两个顶部控件算同一行。
    var rowIndex by remember { mutableStateOf(0) }
    var actionIndex by remember { mutableStateOf(0) }
    var kbHold by remember { mutableStateOf(false) }
    // 只有键盘移动焦点行才递增；悬停只改高亮，不带动列表滚动。
    var revealTick by remember { mutableStateOf(0) }
    val contentFr = remember { FocusRequester() }
    val bringFr = remember { BringIntoViewRequester() }

    fun activateRow() {
        when (rowIndex) {
            0 -> if (actionIndex == 0) onSelectAll() else onInvert()
            1 -> onToggle(ShelfTagFilter.Untagged)
            else -> rows.getOrNull(rowIndex - 2)?.let { onToggle(it.id) }
        }
    }

    LaunchedEffect(expanded) {
        if (expanded) {
            rowIndex = 0
            actionIndex = 0
            revealTick = 0
            // 打开先由键盘焦点态持有，静止鼠标不得抢走默认高亮，指针真动才交还。
            kbHold = true
            // 等下拉弹层挂上焦点树后再接管按键，确保方向键落到菜单内部。
            withFrameNanos { }
            runCatching { contentFr.requestFocus() }
        }
    }
    LaunchedEffect(revealTick, expanded) {
        if (expanded && revealTick > 0 && rowIndex >= 1) {
            withFrameNanos { }
            runCatching { bringFr.bringIntoView() }
        }
    }

    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.width(220.dp),
        containerColor = shelfPanelPalette.bg,
    ) {
        Column(
            modifier = Modifier
                .heightIn(max = 360.dp)
                .focusRequester(contentFr)
                .focusTarget()
                .clearKbHoldOnMove { kbHold = false }
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val lastRow = 1 + rows.size
                    val prevRow = rowIndex
                    val handled = when (event.key) {
                        Key.DirectionLeft -> {
                            if (rowIndex != 0) false else {
                                actionIndex = if (actionIndex == 0) 1 else 0
                                true
                            }
                        }
                        Key.DirectionRight -> {
                            if (rowIndex != 0) false else {
                                actionIndex = if (actionIndex == 0) 1 else 0
                                true
                            }
                        }
                        Key.DirectionUp -> {
                            rowIndex = if (rowIndex == 0) lastRow else rowIndex - 1
                            true
                        }
                        Key.DirectionDown -> {
                            rowIndex = if (rowIndex == lastRow) 0 else rowIndex + 1
                            true
                        }
                        Key.Tab -> {
                            // Tab / Shift+Tab 走同一套高亮：按「全选 → 反选 → 未分类 → 各分类」
                            // 的视觉顺序线性循环，不让系统焦点再另起一套。
                            if (event.isShiftPressed) {
                                when {
                                    rowIndex == 0 && actionIndex > 0 -> actionIndex -= 1
                                    rowIndex == 0 -> rowIndex = lastRow
                                    else -> rowIndex -= 1
                                }
                            } else {
                                when {
                                    rowIndex == 0 && actionIndex == 0 -> actionIndex = 1
                                    rowIndex == 0 -> rowIndex = 1
                                    rowIndex < lastRow -> rowIndex += 1
                                    else -> {
                                        rowIndex = 0
                                        actionIndex = 0
                                    }
                                }
                            }
                            true
                        }
                        Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                            activateRow()
                            true
                        }
                        Key.Escape -> {
                            onDismiss()
                            true
                        }
                        else -> false
                    }
                    if (handled) {
                        if (rowIndex != prevRow) revealTick++
                        kbHold = true
                    }
                    handled
                },
        ) {
            // 全选 / 反选固定在顶部，不跟分类列表一起滚。
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                val selectAllFocused = rowIndex == 0 && actionIndex == 0
                TagMenuAction(
                    focused = selectAllFocused,
                    hold = kbHold,
                    onHover = { rowIndex = 0; actionIndex = 0 },
                    onClick = {
                        rowIndex = 0
                        actionIndex = 0
                        onSelectAll()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        ShelfIcons.SelectAll,
                        contentDescription = null,
                        tint = p.panelFg,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("全选", color = p.panelFg)
                }
                Spacer(Modifier.width(4.dp))
                val invertFocused = rowIndex == 0 && actionIndex == 1
                TagMenuAction(
                    focused = invertFocused,
                    hold = kbHold,
                    onHover = { rowIndex = 0; actionIndex = 1 },
                    onClick = {
                        rowIndex = 0
                        actionIndex = 1
                        onInvert()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        ShelfIcons.Invert,
                        contentDescription = null,
                        tint = p.panelFg,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("反选", color = p.panelFg)
                }
            }
            val scrollState = rememberScrollState()
            Box(modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(vertical = 2.dp),
                ) {
                    val untaggedFocused = rowIndex == 1
                    TagMenuAction(
                        focused = untaggedFocused,
                        hold = kbHold,
                        onHover = { rowIndex = 1 },
                        onClick = {
                            rowIndex = 1
                            onToggle(ShelfTagFilter.Untagged)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (untaggedFocused) Modifier.bringIntoViewRequester(bringFr) else Modifier)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("未分类", color = p.panelFg, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        TagStateMark(
                            if (ShelfTagFilter.Untagged in selectedIds) TagSelectState.Checked
                            else TagSelectState.Unchecked,
                            size = 22.dp,
                        )
                    }
                    if (rows.isEmpty()) {
                        Text(
                            text = "还没有分类",
                            color = p.panelMuted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    } else {
                        rows.forEachIndexed { index, tag ->
                            val row = index + 2
                            val rowFocused = rowIndex == row
                            TagMenuAction(
                                focused = rowFocused,
                                hold = kbHold,
                                onHover = { rowIndex = row },
                                onClick = {
                                    rowIndex = row
                                    onToggle(tag.id)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(if (rowFocused) Modifier.bringIntoViewRequester(bringFr) else Modifier)
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    tag.name,
                                    color = p.panelFg,
                                    fontSize = 15.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TagStateMark(
                                    if (tag.id in selectedIds) TagSelectState.Checked
                                    else TagSelectState.Unchecked,
                                    size = 22.dp,
                                )
                            }
                        }
                    }
                }
                OverlayScrollbar(
                    scrollState = scrollState,
                    color = p.panelFg.copy(alpha = 0.30f),
                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
                )
            }
    }
}
}

/** 分类下拉的菜单行/顶端按钮：悬停与键盘焦点统一走系统高亮底色，不使用 Material 默认橙色悬停/涟漪。 */
@Composable
private fun TagMenuAction(
    focused: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    hold: Boolean = false,
    onHover: () -> Unit = {},
    content: @Composable RowScope.() -> Unit,
) {
    val p = appPalette()
    val shape = RoundedCornerShape(8.dp)
    val clickSrc = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .clip(shape)
            .systemHover(active = focused, shape = shape, hold = hold, onHover = onHover)
            .clickable(interactionSource = clickSrc, indication = null, onClick = onClick)
            .heightIn(min = 44.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        content = content,
    )
}
