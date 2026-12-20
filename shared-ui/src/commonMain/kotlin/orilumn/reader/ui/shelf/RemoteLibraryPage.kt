package orilumn.reader.ui.shelf

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import orilumn.reader.data.opds.OpdsClient
import orilumn.reader.data.opds.OpdsCoverStore
import orilumn.reader.data.opds.OpdsDownloadResult
import orilumn.reader.data.opds.OpdsDownloadStore
import orilumn.reader.data.opds.OpdsEntry
import orilumn.reader.data.opds.OpdsFeed
import orilumn.reader.data.opds.OpdsFetchResult
import orilumn.reader.data.opds.OpdsLogoStore
import orilumn.reader.data.opds.acquisitionLinks
import orilumn.reader.data.opds.authorText
import orilumn.reader.data.opds.buildSearchUrl
import orilumn.reader.data.opds.coverHref
import orilumn.reader.data.opds.epubAcquisition
import orilumn.reader.data.opds.formatLabel
import orilumn.reader.data.opds.nextHref
import orilumn.reader.data.opds.searchHref
import orilumn.reader.data.opds.navigationHref
import orilumn.reader.data.opds.recentlyAddedHint
import orilumn.reader.data.opds.isSingleCharIndex
import orilumn.reader.data.opds.previousHref
import orilumn.reader.data.opds.firstHref
import orilumn.reader.data.opds.upHref
import orilumn.reader.data.source.BookSource
import orilumn.reader.data.source.normalizeBookSourceUrl
import orilumn.reader.ui.icons.AppIcons
import orilumn.reader.ui.imageBitmapOf
import orilumn.reader.ui.sampledImageBitmapOf
import orilumn.reader.ui.theme.AppDialogMaxWidth
import orilumn.reader.ui.theme.AppPalette
import orilumn.reader.ui.theme.SelectedScrim
import orilumn.reader.ui.theme.SelectionGold
import orilumn.reader.ui.theme.appPalette
import orilumn.reader.ui.theme.selectionFrame

/** 添加/编辑书库弹窗的草稿；id 为 null 表示新建。 */
private data class SourceEditorState(
    val id: Long? = null,
    val name: String = "",
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val error: String? = null,
)

/** 一次待确认的重复书：title 供弹窗显示，deferred 回用户选择（true=覆盖导入）。 */
private data class DupConfirm(val title: String, val deferred: CompletableDeferred<Boolean>)

private sealed interface OpdsUiState {
    data object Idle : OpdsUiState
    data object Loading : OpdsUiState
    data class Loaded(val feed: OpdsFeed, val finalUrl: String) : OpdsUiState
    data class Failed(val message: String) : OpdsUiState
}

/** 目录里的一个分类条目（导航链接）：宿主顶栏的分类下拉用；title 显名字，href 是进入地址。 */
internal data class RemoteFeedCategory(val title: String, val href: String)

/** 目录内历史的一步：跳转前的地址与当时的选中顶级分类名；底栏「上一页」弹一步即回到这里。 */
internal data class RemoteFeedNavStep(val url: String, val topCategory: String)

/**
 * 回退目标地址是否允许：选中了顶级分类（floorUrl 非空）时，后退的地板是该分类的第一页——
 * 与它同路径（忽略查询参数，翻页参数不算）或位于其子路径下才允许；高于它的（根目录、
 * 分类索引等）不允许——一级分类页面已由顶栏分类下拉取代，不再作为回退站点。
 * 未选中分类（floorUrl 为空）时一律允许。路径比较忽略末尾斜杠（服务器给法不定）。
 */
internal fun isBackTargetAllowed(floorUrl: String?, targetUrl: String?): Boolean {
    if (targetUrl == null) return false
    if (floorUrl == null) return true
    val floorPath = floorUrl.substringBefore('?').trimEnd('/')
    val targetPath = targetUrl.substringBefore('?').trimEnd('/')
    return targetPath == floorPath || targetPath.startsWith("$floorPath/")
}

/**
 * 远程书库页（用户层·共享 UI）：书库链接列表（增删改）→ 点链接进入该服务器的 OPDS 主页，
 * 逐级浏览导航 feed；数据读写走 [ShelfRepository]，HTTP 与解析走数据层 OpdsClient。
 *
 * 本页自己管理「书库列表 / 某书库目录」两级状态，注册在书架的左右滑动分页里；
 * 书库首页与目录浏览共用网格/列表两种视图：切换按钮与书架同款、放底栏最左（按钮由宿主渲染，
 * 本页提供视图状态，并用 [onFeedBrowsingChange] 上报是否在浏览目录——宿主的「添加书库」
 * 只在书库首页显示）；「搜索」也收在底栏：本页用 [onSearchAvailableChange] 上报当前
 * 目录带不带搜索模板，弹窗由 [searchRequestToken] 触发；搜索左右是「上一页/下一页」，两枚
 * 恒显（不可用置灰、不删除）：上一页沿目录历史栈逐级后退（进子目录、翻页、搜索、切分类
 * 各记一步），直接落在深层目录没有历史可退时改走 feed 自带的上一页/首页/上一级；选中了
 * 顶级分类时回退最多到该分类的第一页——一级分类页面已由顶栏分类下拉取代、不再作回退站点；
 * 下一页进当前目录的下一页、没有下一页时充当「前进」（沿前进栈走回去）；
 * 都由 [prevPageRequestToken] / [nextPageRequestToken] 触发，本页用 [onFeedPagingChange]
 * 上报两者可用性，加载中冻结上报（底栏不重排、内容也不空白——继续渲染上一页）；目录顶栏（返回帽/标题/刷新）由宿主
 * 画在与书架编辑态同一行上——本页用 [onFeedHeaderChange] 上报返回帽状态与标题，返回与刷新
 * 由 [backRequestToken] / [refreshRequestToken] 触发（返回帽恒显「远程书库」直接回书库列表，
 * 逐级后退归底栏「上一页」）；顶栏标题恒显服务器名；分类下拉恒显第一级分类、画在刷新左侧，
 * 触发器仅显选中的顶级分类名；本页用 [onFeedCategoriesChange] 上报分类、[onFeedDirectoriesChange]
 * 上报当前内容是否非图书分类（宿主据此强制列表模式），选中由
 * [categoryRequestToken] + [categoryRequest] 触发；单字条目占绝大多数的字母索引目录
 * （书籍/作者/分类按字母排，混着「全部」这类个别条目也算）改画成围绕单个字的小网格、
 * 不出右箭头；网格瓦片宽度沿用书架封面宽。
 * 书库链接的删除与书架同款：长按卡片进选中态（选中态由宿主持有并镜像书架编辑态的
 * 底栏与确认弹窗），本页只渲染选中金框并把点按/长按交回宿主。
 * 不修改本地书架的筛选/排序/多选状态，也不触碰排版或渲染层。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun RemoteLibraryPage(
    repository: ShelfRepository,
    host: ShelfHost,
    snackbarHostState: SnackbarHostState,
    addRequestToken: Int,
    searchRequestToken: Int,
    prevPageRequestToken: Int,
    nextPageRequestToken: Int,
    backRequestToken: Int,
    refreshRequestToken: Int,
    categoryRequestToken: Int,
    categoryRequest: RemoteFeedCategory?,
    pageActive: Boolean,
    enabled: Boolean,
    coverWidth: Dp,
    view: ShelfView,
    onFeedBrowsingChange: (Boolean) -> Unit,
    onFeedHeaderChange: (title: String, selectedCategory: String) -> Unit,
    onFeedCategoriesChange: (categories: List<RemoteFeedCategory>) -> Unit,
    onFeedDirectoriesChange: (isDirectories: Boolean) -> Unit,
    onSearchAvailableChange: (Boolean) -> Unit,
    onFeedPagingChange: (canGoBack: Boolean, canGoForward: Boolean) -> Unit,
    selectedSourceIds: Set<Long>,
    onSourceListChange: (List<BookSource>) -> Unit,
    onToggleSourceSelect: (Long) -> Unit,
    onLongPressSourceSelect: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = appPalette()
    val client = remember { OpdsClient() }
    val scope = rememberCoroutineScope()
    val sources by remember(repository) { repository.bookSources() }.collectAsState(initial = emptyList())

    var editor by remember { mutableStateOf<SourceEditorState?>(null) }
    var savingSource by remember { mutableStateOf(false) }
    // 搜索弹窗：null 为关闭，字符串为打开（值即已输入的关键词）。
    var searchQuery by remember { mutableStateOf<String?>(null) }

    var activeSource by remember { mutableStateOf<BookSource?>(null) }
    var currentUrl by remember { mutableStateOf<String?>(null) }
    // 选中的顶级分类名（分类下拉触发器显它、并随最后使用目录持久化）：钻取子目录不改它。
    var selectedTopCategory by remember(activeSource?.id) { mutableStateOf("") }
    // 选中顶级分类的第一页地址：「上一页」回退的地板——最多回到本分类第一页，不再往上
    // （一级分类页面已由顶栏分类下拉取代，不作回退站点）。没选分类时为空；下拉选中/从
    // 根目录进一级目录/自动落点时设定；重开源直接落深层页时，等根目录分类抓到后按名字认回。
    var categoryFloorUrl by remember(activeSource?.id) { mutableStateOf<String?>(null) }
    var reloadToken by remember { mutableStateOf(0) }
    var feedState by remember { mutableStateOf<OpdsUiState>(OpdsUiState.Idle) }
    // 最近一次成功加载的页面：切换目录（Loading）期间继续渲染它，页面只变一次
    // （旧内容 → 新内容，中间不插「正在加载目录…」占位）；换源/回书库列表/离开添加
    // 弹窗时清空，首次加载才出占位。
    var lastLoaded by remember { mutableStateOf<OpdsUiState.Loaded?>(null) }
    // 首次进入的自动落点只试一次：source.lastFeedUrl 是进源时的快照，退回根目录后根目录
    // 重新加载时它仍为空，不设闸会自动落点再次触发、把用户弹回分类（上一级回不去）。
    // 键控源 id：回书库列表（activeSource=null）再进同一源时重新放行。
    var autoLandAttempted by remember(activeSource?.id) { mutableStateOf(false) }

    // 逐级后退/前进栈（浏览器历史同款）：目录内每次导航（进子目录/翻页/搜索/切分类/
    // 首次自动落点）前，把跳转前的地址与顶级分类名压后退栈、同时清空前进栈；「上一页」
    // 弹后退栈一步回退（feed 本身没有上一页链接，后退靠历史实现），并把来路压前进栈；
    // 「下一页」在 feed 没有下一页时弹前进栈前进一步。没有历史可退时（如进源直接落在
    // 「最后使用的目录」深层），「上一页」改走 feed 自带的上一页/首页/上一级链接（见
    // [feedBackHref]）。回退的地板是当前顶级分类的第一页（[categoryFloorUrl]）：不退回
    // 一级分类页面（已由顶栏分类下拉取代）。换源或回书库列表时随源 id 键控重置为空。
    val navSteps = remember(activeSource?.id) { mutableStateListOf<RemoteFeedNavStep>() }
    val fwdSteps = remember(activeSource?.id) { mutableStateListOf<RemoteFeedNavStep>() }

    /** 跳转前把当前这一步记进后退栈并清空前进栈（新导航作废前进，浏览器惯例）；没有当前地址就不记。 */
    fun pushNavStep() {
        val url = currentUrl ?: return
        navSteps.add(RemoteFeedNavStep(url, selectedTopCategory))
        fwdSteps.clear()
    }

    /**
     * feed 自带的「往回走」地址：上一页（rel=previous）→ 首页（rel=first）→ 上一级（rel=up），
     * 只认与当前地址不同的；feed 没加载或三样都没有（如根目录）返回 null。
     */
    fun feedBackHref(): String? {
        val feed = (feedState as? OpdsUiState.Loaded)?.feed ?: return null
        val cur = currentUrl
        return listOf(feed.previousHref, feed.firstHref, feed.upHref)
            .firstOrNull { it != null && it != cur }
    }

    /**
     * 「上一页」实际会去地址：优先后退栈顶；栈顶高于当前分类第一页（被地板挡住）或
     * 没有历史时，用 [feedBackHref] 的上一页/首页/上一级。都不允许返回 null（此时按钮置灰）。
     */
    fun backTargetHref(): String? {
        val prev = navSteps.lastOrNull()
        if (prev != null && isBackTargetAllowed(categoryFloorUrl, prev.url)) return prev.url
        val feedBack = feedBackHref()
        return if (isBackTargetAllowed(categoryFloorUrl, feedBack)) feedBack else null
    }

    /**
     * 「上一页」：回退一步到 [backTargetHref]；地板是当前顶级分类的第一页——不退回一级
     * 分类页面（已由顶栏分类下拉取代）。后退栈顶就是目标时弹出并还原分类名；目标来自
     * feed 自带链接（栈顶被地板挡住或没有历史）时不弹栈。来路压前进栈供「下一页」前进
     * 回来；没有目标什么都不做（此时按钮已置灰）。
     */
    fun goBackOneStep() {
        val backUrl = backTargetHref() ?: return
        val prev = navSteps.lastOrNull()
        if (prev != null && prev.url == backUrl) {
            // 用 removeLastOrNull（标准库扩展，编译成 removeAt）：removeLast 会在部分
            // 编译环境下解析成 SnapshotStateList 不存在的成员方法，真机上一按就崩。
            navSteps.removeLastOrNull()
            selectedTopCategory = prev.topCategory
        }
        val cur = currentUrl
        if (cur != null) fwdSteps.add(RemoteFeedNavStep(cur, selectedTopCategory))
        currentUrl = backUrl
    }

    /** 「下一页」（feed 没有下一页时）：弹一步前进栈前进，来路压回后退栈；栈空什么都不做。 */
    fun goForwardOneStep() {
        val next = fwdSteps.removeLastOrNull() ?: return
        val cur = currentUrl
        if (cur != null) navSteps.add(RemoteFeedNavStep(cur, selectedTopCategory))
        selectedTopCategory = next.topCategory
        currentUrl = next.url
    }

    // ---- 远程书下载（键 = 源id:条目id，跨源同 id 互不干扰） ----
    // 下载状态：有键即下载中（芯片显进度、点按取消），完成/失败/取消即移除。
    val downloads = remember { mutableStateMapOf<String, RemoteDownloadProgress>() }
    // 下载任务表：离页（enabled=false）时整体取消；任务自己的 finally 清条目。
    val jobs = remember { mutableMapOf<String, Job>() }
    // 重复确认队列：多个下载同时撞重复时弹窗只显第一个，其余排队。
    val dupQueue = remember { mutableStateListOf<DupConfirm>() }
    // 当前书库已导入本地的 remoteId 集合（随库变化推送）：「已在本地」勾判的依据。
    val localRemoteIds by remember(activeSource?.id) {
        activeSource?.let { repository.observeSourceRemoteIds(it.id) } ?: flowOf(emptySet<String>())
    }.collectAsState(initial = emptySet())

    // logo 缓存：状态映射，后台抓完即时重组；值为 null 表示「抓过但没有可用图」，不再重试。
    val logoCache = remember { mutableStateMapOf<Long, ImageBitmap?>() }
    // 抓取去重与基线：流首次 emission 里的 id 记为基线（不回补抓），之后新出现的 id 是本次新增 → 立即抓。
    val logoAttempted = remember { mutableSetOf<Long>() }
    val knownSourceIds = remember { mutableSetOf<Long>() }
    var knownIdsInitialized by remember { mutableStateOf(false) }

    /** 先读落盘 logo；缺失且 [allowFetch] 时走根 feed → logo/icon → 图片字节并落盘。解码失败只缓存 null，不重试。 */
    fun ensureLogo(source: BookSource, allowFetch: Boolean) {
        if (!logoAttempted.add(source.id)) return
        scope.launch {
            val bytes = OpdsLogoStore.load(source.id)
                ?: if (allowFetch) {
                    runCatching { client.fetchLogoBytes(source.baseUrl, source.username, source.password) }
                        .getOrNull()
                        ?.also { OpdsLogoStore.save(source.id, it) }
                } else {
                    null
                }
            logoCache[source.id] = bytes?.let { imageBitmapOf(it) }
        }
    }

    // 向宿主上报是否在浏览目录：宿主底栏据此排按钮（最左视图切换 vs「添加书库」）。
    LaunchedEffect(activeSource) { onFeedBrowsingChange(activeSource != null) }

    // 向宿主上报目录顶栏内容：标题恒显服务器名（根目录 feed 的标题；没进过根目录时补抓一次填上）；
    // 服务器没给标题回退「远程书库」，用户自定义的书库名不上顶栏。selectedCategory 是分类下拉
    // 触发器显的选中顶级分类名（没选回空，触发器显「分类」）。
    var serverName by remember(activeSource?.id) { mutableStateOf("") }
    var rootProbeDone by remember(activeSource?.id) { mutableStateOf(false) }
    LaunchedEffect(feedState, serverName, selectedTopCategory) {
        val feedTitle = (feedState as? OpdsUiState.Loaded)?.feed?.title
            ?.takeIf { it.isNotBlank() && it != "未命名书库" }
        onFeedHeaderChange(serverName.ifEmpty { feedTitle ?: "远程书库" }, selectedTopCategory)
    }

    // 向宿主上报当前目录的分类列表（导航条目）与当前地址：宿主顶栏在刷新左侧画分类下拉。
    // 下拉恒显第一级分类（根目录的导航条目）：在根目录就取当前目录的，不在就用补抓填的根目录
    // 分类——选中哪个分类列表都不变；全链路都没有分类的 OPDS 始终不显示。
    // currentHref 用于给当前所在分类打勾。
    var rootCategories by remember(activeSource?.id) { mutableStateOf(emptyList<RemoteFeedCategory>()) }
    LaunchedEffect(feedState, currentUrl, activeSource, rootCategories) {
        val source = activeSource ?: return@LaunchedEffect
        val url = currentUrl ?: return@LaunchedEffect
        // 加载中不动下拉：维持跳转前的上报值，「正在加载目录…」期间顶栏不闪。
        if (feedState is OpdsUiState.Loading) return@LaunchedEffect
        val feed = (feedState as? OpdsUiState.Loaded)?.feed
        val current = feed?.entries?.mapNotNull { entry ->
            entry.navigationHref?.let { RemoteFeedCategory(entry.title, it) }
        } ?: emptyList()
        val rootUrl = runCatching { normalizeBookSourceUrl(source.baseUrl) }.getOrElse { source.baseUrl }
        val isRoot = url == rootUrl
        if (isRoot) rootCategories = current
        onFeedCategoriesChange(if (isRoot) current else rootCategories)
        // 落在顶级分类 feed 上但没记住名字（老存档/首抓失败）：按地址前缀认回顶级分类名。
        if (selectedTopCategory.isEmpty() && rootCategories.isNotEmpty()) {
            rootCategories.firstOrNull { it.href.substringBefore('?') == url.substringBefore('?') }
                ?.let { selectedTopCategory = it.title }
        }
        // 分类名记住了但没有第一页地址（重开源直接落深层页）：按名字认回回退地板——
        // 「上一页」最多退回该分类的第一页，不再往上。
        if (categoryFloorUrl == null && selectedTopCategory.isNotEmpty() && rootCategories.isNotEmpty()) {
            categoryFloorUrl = rootCategories.firstOrNull { it.title == selectedTopCategory }?.href
        }
        // 当前目录内容是非图书分类（导航条目）→ 宿主强制列表模式。
        onFeedDirectoriesChange(current.isNotEmpty())
        // 还没拿到根目录（没落在根目录）：补抓一次填下拉的第一级分类与顶栏服务器名；
        // 一次进源只补抓一次。
        if (feedState is OpdsUiState.Loaded && !isRoot && rootCategories.isEmpty() && !rootProbeDone) {
            rootProbeDone = true
            scope.launch {
                val result = client.fetch(rootUrl, source.username, source.password)
                if (result is OpdsFetchResult.Success) {
                    result.feed.title.takeIf { it.isNotBlank() && it != "未命名书库" }?.let { serverName = it }
                    if (rootCategories.isEmpty()) {
                        rootCategories = result.feed.entries.mapNotNull { entry ->
                            entry.navigationHref?.let { RemoteFeedCategory(entry.title, it) }
                        }
                    }
                }
            }
        }
    }

    // 向宿主上报当前目录带不带搜索模板：底栏「搜索」按钮只在带的时候显示（与旧顶栏入口同口径）；
    // 搜索结果 feed 同样带模板，结果页里按钮照常在。加载中不上报：维持跳转前的值，
    // 底栏按钮不在「正在加载目录…」期间消失重排。
    LaunchedEffect(feedState) {
        if (feedState is OpdsUiState.Loading) return@LaunchedEffect
        onSearchAvailableChange((feedState as? OpdsUiState.Loaded)?.feed?.searchHref != null)
    }

    // 向宿主上报「上一页/下一页」可用性：两枚按钮恒显、不可用置灰（不删除）。上一页要
    // 存在允许的回退目标（[backTargetHref] 非空：后退栈顶或 feed 自带的上一页/首页/
    // 上一级，且不高于当前分类第一页）；下一页要 feed 带下一页、或前进栈非空（没有
    // 下一页时它充当「前进」）。加载中不上报：维持跳转前的值，底栏不重排；离开目录
    // 浏览（activeSource=null）两者都回 false。
    LaunchedEffect(feedState, navSteps.size, fwdSteps.size, currentUrl, activeSource, categoryFloorUrl) {
        if (feedState is OpdsUiState.Loading) return@LaunchedEffect
        val hasNext = (feedState as? OpdsUiState.Loaded)?.feed?.nextHref != null
        onFeedPagingChange(
            activeSource != null && backTargetHref() != null,
            activeSource != null && (hasNext || fwdSteps.isNotEmpty()),
        )
    }

    // 向宿主上报书库链接列表（宿主的全选/反选/删除确认需要这份清单）；
    // 同时维护 logo 基线：基线之后新出现的 id 即本次新增的书库，立即抓 logo。
    LaunchedEffect(sources) {
        onSourceListChange(sources)
        if (!knownIdsInitialized) {
            knownIdsInitialized = true
            sources.forEach { knownSourceIds += it.id }
            return@LaunchedEffect
        }
        sources.forEach { source ->
            if (knownSourceIds.add(source.id)) ensureLogo(source, allowFetch = true)
        }
    }

    // 底栏「添加书库」按钮在书架根组件里，用递增令牌触发这里的弹窗；
    // 正在浏览某书库目录时先回到书库列表，避免弹窗盖在目录上、保存后不知去向。
    LaunchedEffect(addRequestToken) {
        if (addRequestToken > 0) {
            savingSource = false
            activeSource = null
            currentUrl = null
            selectedTopCategory = ""
            categoryFloorUrl = null
            feedState = OpdsUiState.Idle
            lastLoaded = null
            editor = SourceEditorState()
        }
    }

    // 底栏「搜索」按钮在书架根组件里，用递增令牌触发这里的搜索弹窗（与「添加书库」同机制）。
    LaunchedEffect(searchRequestToken) {
        if (searchRequestToken > 0) searchQuery = ""
    }

    LaunchedEffect(activeSource, currentUrl, reloadToken) {
        val source = activeSource ?: return@LaunchedEffect
        val url = currentUrl ?: return@LaunchedEffect
        feedState = OpdsUiState.Loading
        feedState = when (val result = client.fetch(url, source.username, source.password)) {
            is OpdsFetchResult.Success -> {
                // 顶栏恒显服务器名：落在根目录时直接取根 feed 的标题。
                val rootUrl = runCatching { normalizeBookSourceUrl(source.baseUrl) }.getOrElse { source.baseUrl }
                if (url == rootUrl) {
                    result.feed.title.takeIf { it.isNotBlank() && it != "未命名书库" }?.let { serverName = it }
                }
                // 记「最后使用的目录」（地址 + 选中的顶级分类名），下次进源直接到这里并认回名字。
                repository.updateSourceLastFeed(source.id, url, selectedTopCategory.ifEmpty { null })
                // 首次进入（没有上次使用的目录）且根目录带「最近添加」类分类 → 自动进入该分类
                // （与点分类同款导航：推进导航栈、可退回根目录）；没有分类或没有该分类，
                // 留在根目录（服务器自己的默认呈现）。只试一次，退回根目录不再触发。
                if (!autoLandAttempted && source.lastFeedUrl == null) {
                    autoLandAttempted = true
                    val recent = result.feed.entries.firstOrNull { it.recentlyAddedHint }
                    val href = recent?.navigationHref
                    if (recent != null && href != null) {
                        pushNavStep()
                        currentUrl = href
                        selectedTopCategory = recent.title
                        categoryFloorUrl = href
                    }
                }
                val loaded = OpdsUiState.Loaded(result.feed, result.finalUrl)
                // 记下这次加载成功的页面：下一次切换目录期间继续渲染它，内容不空白。
                lastLoaded = loaded
                loaded
            }
            is OpdsFetchResult.Failure -> OpdsUiState.Failed(result.message)
        }
    }

    // 离页即停：滑回书架页或进编辑态（enabled=false）时取消全部在途下载
    // （临时文件由任务 finally 清理），并清掉未决的重复确认，避免弹窗滞留。
    LaunchedEffect(enabled) {
        if (!enabled) {
            jobs.values.toList().forEach { it.cancel() }
            dupQueue.clear()
        }
    }

    fun openSource(source: BookSource) {
        activeSource = source
        // 记住的顶级分类名恢复成触发器显示；根目录/没记住为空。回退地板（第一页地址）
        // 这里还不知道，等根目录分类抓到后按名字认回（见分类上报 effect）。
        selectedTopCategory = source.lastFeedTitle ?: ""
        categoryFloorUrl = null
        // 有上次使用的目录（分类或搜索结果）就直接到那里；首次进入走根目录。
        val saved = source.lastFeedUrl?.let { runCatching { normalizeBookSourceUrl(it) }.getOrNull() }
        currentUrl = saved ?: runCatching { normalizeBookSourceUrl(source.baseUrl) }.getOrElse { source.baseUrl }
        feedState = OpdsUiState.Idle
        lastLoaded = null
        reloadToken++
        // 打开目录补缺：老书库（功能上线前添加）或上次抓取失败时，这里再抓一次 logo。
        ensureLogo(source, allowFetch = true)
    }

    fun goBackToSources() {
        activeSource = null
        currentUrl = null
        selectedTopCategory = ""
        categoryFloorUrl = null
        feedState = OpdsUiState.Idle
        lastLoaded = null
    }

    /** 进条目指向的目录：内容直接换到下方网格里；跳转前记进后退栈，「上一页」可回到这里。 */
    fun openEntry(entry: OpdsEntry) {
        val href = entry.navigationHref ?: return
        pushNavStep()
        // 只有从根目录点进去的才算选中顶级分类；子目录里的钻取不改触发器名字。
        // 回退地板跟着定：最多退回本目录第一页，不再回到一级分类页面。
        val rootUrl = runCatching { normalizeBookSourceUrl(activeSource?.baseUrl ?: "") }.getOrNull()
        if (rootUrl != null && currentUrl == rootUrl) {
            selectedTopCategory = entry.title
            categoryFloorUrl = href
        }
        currentUrl = href
    }

    /** 翻页：进同一目录的下一页；回上一页靠底栏「上一页」（历史栈后退）。 */
    fun openPage(href: String) {
        pushNavStep()
        currentUrl = href
    }

    /** 搜索：用当前 feed 的搜索模板拼查询地址换内容；回搜索前的目录靠底栏「上一页」。 */
    fun openSearch(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        val feed = (feedState as? OpdsUiState.Loaded)?.feed ?: return
        val url = feed.buildSearchUrl(q) ?: return
        pushNavStep()
        currentUrl = url
        searchQuery = null
    }

    // 宿主顶栏的返回帽 / 刷新按钮：递增令牌触发回书库列表与重新抓取（与「添加书库」同机制）。
    // 返回帽恒显「远程书库」直接回书库列表；逐级后退归底栏「上一页」（后退栈）。
    LaunchedEffect(backRequestToken) {
        if (backRequestToken > 0) goBackToSources()
    }

    LaunchedEffect(refreshRequestToken) {
        if (refreshRequestToken > 0) reloadToken++
    }

    // 底栏「上一页/下一页」按钮在书架根组件里，用递增令牌触发这里的后退/翻页（与「搜索」同机制）。
    LaunchedEffect(prevPageRequestToken) {
        if (prevPageRequestToken > 0) goBackOneStep()
    }

    // 「下一页」：feed 带下一页就翻页；没有下一页时充当「前进」（沿前进栈走回去）；
    // 两样都没有什么都不做（此时按钮已置灰）。
    LaunchedEffect(nextPageRequestToken) {
        if (nextPageRequestToken > 0) {
            val href = (feedState as? OpdsUiState.Loaded)?.feed?.nextHref
            if (href != null) openPage(href) else goForwardOneStep()
        }
    }

    // 宿主顶栏分类下拉的选中：直接换内容到下方网格；跳转前记进后退栈。
    LaunchedEffect(categoryRequestToken) {
        if (categoryRequestToken <= 0) return@LaunchedEffect
        val category = categoryRequest ?: return@LaunchedEffect
        pushNavStep()
        selectedTopCategory = category.title
        categoryFloorUrl = category.href
        currentUrl = category.href
    }

    /**
     * 下载一本远程书进本地书架：点下载芯片启动，下载中再点即取消。
     * 只有带条目 id 且有 EPUB 下载链接的条目可下（首期只收 EPUB）；进度写
     * [downloads]（芯片显百分比），结果经 snackbar 反馈；临时文件由编排器负责清理。
     */
    fun startDownload(source: BookSource, entry: OpdsEntry) {
        val remoteId = entry.id ?: return
        val epub = entry.epubAcquisition ?: return
        val key = downloadKey(source.id, remoteId)
        val running = jobs[key]
        if (running != null && running.isActive) {
            running.cancel()
            return
        }
        // 进度回调在 IO 线程：转回主线程写状态，且每变化 1% 最多写一次（块级回调太密）。
        var lastPct = -1
        val job = scope.launch {
            try {
                downloads[key] = RemoteDownloadProgress(0, null)
                val downloader = RemoteBookDownloader(
                    repository = repository,
                    host = host,
                    fetchToTemp = { onProgress ->
                        when (val result = OpdsDownloadStore.download(
                            client, epub.href, source.username, source.password, source.id, onProgress,
                        )) {
                            is OpdsDownloadResult.Success ->
                                TempFileDownload(OpdsDownloadStore.tempFileFor(source.id, epub.href)?.toString())
                            is OpdsDownloadResult.Failure -> TempFileDownload(null, result.message)
                        }
                    },
                    discardTemp = { OpdsDownloadStore.discard(source.id, epub.href) },
                )
                val outcome = downloader.run(
                    sourceId = source.id,
                    remoteId = remoteId,
                    onDuplicate = { scanned ->
                        val deferred = CompletableDeferred<Boolean>()
                        dupQueue += DupConfirm(scanned.title, deferred)
                        deferred.await()
                    },
                    onProgress = { written, total ->
                        val pct = total?.takeIf { it > 0 }?.let { ((written * 100) / it).toInt() } ?: -1
                        if (pct != lastPct) {
                            lastPct = pct
                            scope.launch {
                                // 任务还活着才写：取消后迟到的进度写入会把已收尾的芯片复活。
                                if (jobs[key]?.isActive == true) {
                                    downloads[key] = RemoteDownloadProgress(written, total)
                                }
                            }
                        }
                    },
                )
                when (outcome) {
                    RemoteDownloadOutcome.Imported ->
                        snackbarHostState.showSnackbar("已加入书架《${entry.title}》")
                    is RemoteDownloadOutcome.Failed ->
                        snackbarHostState.showSnackbar("下载失败：${outcome.message}")
                    RemoteDownloadOutcome.Cancelled -> Unit
                }
            } finally {
                downloads.remove(key)
                jobs.remove(key)
            }
        }
        jobs[key] = job
    }

    BackHandler(enabled = pageActive && enabled && activeSource != null) { goBackToSources() }

    fun saveEditor() {
        val state = editor ?: return
        if (savingSource) return
        val name = state.name.trim()
        val url = state.url.trim()
        val missing = when {
            name.isEmpty() -> "请输入书库名称"
            url.isEmpty() -> "请输入书库地址"
            else -> null
        }
        if (missing != null) {
            editor = state.copy(error = missing)
            return
        }
        savingSource = true
        scope.launch {
            runCatching {
                if (state.id == null) {
                    repository.createBookSource(name, url, state.username, state.password)
                } else {
                    repository.updateBookSource(state.id, name, url, state.username, state.password)
                }
            }.onSuccess {
                savingSource = false
                editor = null
                snackbarHostState.showSnackbar(if (state.id == null) "已添加书库" else "已保存修改")
            }.onFailure { error ->
                savingSource = false
                editor = state.copy(error = error.message ?: "保存失败")
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        val source = activeSource
        if (source == null) {
            SourceList(
                sources = sources,
                enabled = enabled,
                view = view,
                coverWidth = coverWidth,
                selectedSourceIds = selectedSourceIds,
                logoOf = { logoCache[it.id] },
                onOpen = { openSource(it) },
                onEdit = { savingSource = false; editor = it.toEditorState() },
                onToggleSelect = onToggleSourceSelect,
                onLongPressSelect = onLongPressSourceSelect,
                onAdd = { savingSource = false; editor = SourceEditorState() },
                p = p,
            )
        } else {
            FeedBrowser(
                source = source,
                client = client,
                // 切换目录期间继续渲染最近一次成功的页面：页面只变一次（旧内容 → 新内容），
                // 中间不闪「正在加载目录…」占位；还没有上一页内容时（首次进源等）才出占位。
                state = if (feedState is OpdsUiState.Loading) lastLoaded ?: feedState else feedState,
                enabled = enabled,
                view = view,
                coverWidth = coverWidth,
                localRemoteIds = localRemoteIds,
                downloads = downloads,
                onRefresh = { reloadToken++ },
                onOpenEntry = { openEntry(it) },
                onDownloadClick = { entry -> startDownload(source, entry) },
                p = p,
            )
        }

        editor?.let { state ->
            SourceEditorDialog(
                state = state,
                saving = savingSource,
                onChange = { editor = it.copy(error = null) },
                onDismiss = { if (!savingSource) editor = null },
                onConfirm = { saveEditor() },
            )
        }

        searchQuery?.let { query ->
            SearchDialog(
                query = query,
                onChange = { searchQuery = it },
                onDismiss = { searchQuery = null },
                onConfirm = { openSearch(query) },
            )
        }

        // 重复书确认：队列头一个上屏，其余排队（文案与书架本地导入的重复弹窗同款）。
        dupQueue.firstOrNull()?.let { prompt ->
            AlertDialog(
                onDismissRequest = { dupQueue.remove(prompt); prompt.deferred.complete(false) },
                containerColor = p.panelBg,
                titleContentColor = p.panelFg,
                textContentColor = p.panelFg,
                title = { Text("重复图书") },
                text = { Text("《${prompt.title}》已存在，覆盖吗？") },
                confirmButton = {
                    TextButton(onClick = { dupQueue.remove(prompt); prompt.deferred.complete(true) }) {
                        Text("覆盖")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { dupQueue.remove(prompt); prompt.deferred.complete(false) }) {
                        Text("跳过")
                    }
                },
            )
        }
    }
}

private fun BookSource.toEditorState(): SourceEditorState = SourceEditorState(
    id = id,
    name = name,
    url = baseUrl,
    username = username.orEmpty(),
    password = password.orEmpty(),
)

@Composable
private fun SourceList(
    sources: List<BookSource>,
    enabled: Boolean,
    view: ShelfView,
    coverWidth: Dp,
    selectedSourceIds: Set<Long>,
    onOpen: (BookSource) -> Unit,
    onEdit: (BookSource) -> Unit,
    logoOf: (BookSource) -> ImageBitmap?,
    onToggleSelect: (Long) -> Unit,
    onLongPressSelect: (Long) -> Unit,
    onAdd: () -> Unit,
    p: AppPalette,
) {
    if (sources.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("还没有书库链接", color = p.barFg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Text(
                    "点下方「添加书库」或下面的按钮，填入 OPDS 地址即可添加。",
                    color = p.panelMuted,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .border(1.dp, p.panelBorder, RoundedCornerShape(8.dp))
                        .clickable(enabled = enabled, onClick = onAdd)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text("添加书库", color = p.barFg, fontSize = 14.sp)
                }
            }
        }
        return
    }
    if (view == ShelfView.Grid) {
        // 与书架网格、目录网格同款结构：列数随可用宽度增减，瓦片宽固定为书架封面宽。
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = coverWidth),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(sources, key = { it.id }) { source ->
                SourceGridItem(
                    source = source,
                    selected = source.id in selectedSourceIds,
                    enabled = enabled,
                    logo = logoOf(source),
                    tileWidth = coverWidth,
                    onClick = {
                        if (selectedSourceIds.isNotEmpty()) onToggleSelect(source.id) else onOpen(source)
                    },
                    onLongClick = { onLongPressSelect(source.id) },
                    onEdit = { onEdit(source) },
                    p = p,
                )
            }
        }
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(sources, key = { it.id }) { source ->
                val sel = source.id in selectedSourceIds
                val selecting = selectedSourceIds.isNotEmpty()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (sel) p.pressed else p.panelCardBg,
                            RoundedCornerShape(10.dp),
                        )
                        .border(1.dp, p.panelBorder, RoundedCornerShape(10.dp))
                        // 选中金框画在卡片边界外（与书架列表行同款），卡片自身不做 clip，避免切掉描边。
                        .then(if (sel) Modifier.selectionFrame(cornerRadius = 10.dp) else Modifier)
                        .combinedClickable(
                            enabled = enabled,
                            onClick = {
                                if (selecting) onToggleSelect(source.id) else onOpen(source)
                            },
                            onLongClick = { onLongPressSelect(source.id) },
                        )
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // 有 logo 时行首加小图标；没有就保持原样（书库名本身就是行首文字）。
                        val logo = logoOf(source)
                        if (logo != null) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(p.panelCardBg)
                                    .border(1.dp, p.panelBorder, RoundedCornerShape(6.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    bitmap = logo,
                                    contentDescription = null,
                                    contentScale = ContentScale.Inside,
                                    modifier = Modifier.fillMaxSize().padding(4.dp),
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = source.name,
                                color = p.barFg,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                text = source.baseUrl,
                                color = p.panelMuted,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!source.username.isNullOrBlank()) {
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = "已设置登录账号",
                                    color = p.panelMuted,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                        Spacer(Modifier.width(6.dp))
                        // 选中态下整行点按是勾选，编辑入口先收起；删除改走宿主底栏（与书架同款）。
                        if (!selecting) {
                            Text(
                                text = "编辑",
                                color = p.accent,
                                fontSize = 13.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable(enabled = enabled) { onEdit(source) }
                                    .padding(horizontal = 7.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 网格条目：2:3 占位瓦片——有 logo 显示 logo，缺失时书库名居中当图标；
 * 瓦片下方书库名与地址；瓦片右下角编辑按钮（独立点击点，与整瓦片勾选/进入不冲突）。
 * 选中样式与书架网格条目完全一致：金色粗框套整格（8dp）+ 约 38% 黑遮罩盖整格，无底色变化。
 */
@Composable
private fun SourceGridItem(
    source: BookSource,
    selected: Boolean,
    enabled: Boolean,
    logo: ImageBitmap?,
    tileWidth: Dp,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onEdit: () -> Unit,
    p: AppPalette,
) {
    // 列宽由可用空间决定，瓦片宽固定；在格子里居中，窗口变宽时不会一路往左贴。
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .width(tileWidth)
                // 金框套整格（瓦片+书库名+地址），与书架网格条目同款位置、颜色与圆角。
                .then(
                    if (selected) {
                        Modifier.selectionFrame(cornerRadius = 8.dp, color = SelectionGold)
                    } else {
                        Modifier
                    }
                )
                .combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick),
        ) {
            Column(modifier = Modifier.width(tileWidth)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(6.dp))
                        .background(p.panelCardBg)
                        .border(1.dp, p.panelBorder, RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                if (logo != null) {
                    Image(
                        bitmap = logo,
                        contentDescription = null,
                        contentScale = ContentScale.Inside,
                        modifier = Modifier.fillMaxSize().padding(8.dp),
                    )
                } else {
                    // logo 缺失时书库名当图标：居中、最多三行、超出省略。
                    Text(
                        text = source.name,
                        color = p.panelMuted,
                        fontSize = 12.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }
                // 右下角编辑按钮：独立点击点，与整瓦片的勾选/进入互不干扰。
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(p.barBg)
                        .border(1.dp, p.panelBorder, RoundedCornerShape(6.dp))
                        .clickable(enabled = enabled, onClick = onEdit)
                        .padding(4.dp),
                ) {
                    Icon(
                        imageVector = ShelfIcons.Edit,
                        contentDescription = "编辑",
                        tint = p.barFg,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = source.name,
                color = p.barFg,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = source.baseUrl,
                color = p.panelMuted,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            }
            // 选中遮罩：整格压暗（瓦片+书库名+地址），与书架网格条目同款；金框已由 selectionFrame 画在格子边界外。
            if (selected) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .clip(RoundedCornerShape(8.dp))
                        .background(SelectedScrim),
                )
            }
        }
    }
}

@Composable
private fun FeedBrowser(
    source: BookSource,
    client: OpdsClient,
    state: OpdsUiState,
    enabled: Boolean,
    view: ShelfView,
    coverWidth: Dp,
    localRemoteIds: Set<String>,
    downloads: Map<String, RemoteDownloadProgress>,
    onRefresh: () -> Unit,
    onOpenEntry: (OpdsEntry) -> Unit,
    onDownloadClick: (OpdsEntry) -> Unit,
    p: AppPalette,
) {
    val scope = rememberCoroutineScope()
    // 条目封面缓存：内存按书架同款 LRU 上限（ShelfCoverCache）；抓取失败的 href 记永久负表不重试；
    // LRU 逐出后再见从磁盘重读、不走网络。解码按网格瓦片宽采样，与书架封面同口径。
    val coverCache = remember(source.id) { ShelfCoverCache() }
    val coverFailed = remember(source.id) { mutableSetOf<String>() }
    val coverInFlight = remember(source.id) { mutableSetOf<String>() }
    val coverTargetPx = with(LocalDensity.current) { coverWidth.roundToPx() }

    /** 先读磁盘；缺失走网络并落盘；解码成功入缓存，失败记负表；协程被取消原样抛出、不记失败。 */
    fun ensureCover(href: String) {
        if (coverCache.peek(href) != null || href in coverFailed || !coverInFlight.add(href)) return
        scope.launch {
            try {
                val disk = OpdsCoverStore.load(source.id, href)
                val fetched = runCatching {
                    if (disk != null) null else client.fetchCoverBytes(href, source.username, source.password)
                }
                (fetched.exceptionOrNull() as? CancellationException)?.let { throw it }
                val bytes = disk ?: fetched.getOrNull()?.also { OpdsCoverStore.save(source.id, href, it) }
                val bitmap = bytes?.let { sampledImageBitmapOf(it, coverTargetPx) }
                if (bitmap != null) coverCache.put(href, bitmap) else coverFailed += href
            } finally {
                coverInFlight.remove(href)
            }
        }
    }

    // 顶栏（返回帽/标题/刷新）由宿主 ShelfScreen 画在与书架编辑态同一行上；本页只管内容。
    Column(modifier = Modifier.fillMaxSize()) {
        when (state) {
            OpdsUiState.Idle, OpdsUiState.Loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = p.accent)
                        Spacer(Modifier.height(10.dp))
                        Text("正在加载目录…", color = p.panelMuted, fontSize = 13.sp)
                    }
                }
            }
            is OpdsUiState.Failed -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("无法打开书库", color = p.barFg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = state.message,
                            color = p.panelMuted,
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(16.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .border(1.dp, p.panelBorder, RoundedCornerShape(8.dp))
                                .clickable(enabled = enabled, onClick = onRefresh)
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text("重试", color = p.barFg, fontSize = 14.sp)
                        }
                    }
                }
            }
            is OpdsUiState.Loaded -> {
                val entries = state.feed.entries
                // 翻页入口在宿主底栏「下一页」（「搜索」右侧），本页只渲染内容；
                // 加载期间宿主递上一页过来（内容不空白、页面只变一次）；滚动状态按
                // finalUrl 键控（网格/列表各一份）：新页到手即重建、自然回到顶部，
                // 不用另控滚动位置；切换视图也各回顶部，与既往行为一致。
                val gridState = remember(state.finalUrl) { LazyGridState() }
                val listState = remember(state.finalUrl) { LazyListState() }
                Box(modifier = Modifier.fillMaxSize()) {
                    if (entries.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("这个目录里没有条目", color = p.panelMuted, fontSize = 14.sp)
                        }
                    } else if (state.feed.isSingleCharIndex) {
                        // 字母索引类目录（书籍/作者/分类按字母排、单字条目占绝大多数，
                        // 「全部」这类个别混排条目照画）：围绕单个字的小网格排列，不出右箭头、
                        // 不抓封面；格子可点进对应子目录。
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Adaptive(minSize = 80.dp),
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            items(entries) { entry ->
                                OpdsCharCell(
                                    entry = entry,
                                    enabled = enabled,
                                    onClick = { onOpenEntry(entry) },
                                    p = p,
                                )
                            }
                        }
                    } else if (view == ShelfView.Grid) {
                        // 与书架网格同款结构：列数随可用宽度增减，瓦片宽固定为书架封面宽，格内居中。
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Adaptive(minSize = coverWidth),
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            items(entries) { entry ->
                                val coverHref = entry.coverHref
                                if (coverHref != null) {
                                    // 可见条目组合即触发抓取（内存→磁盘→网络）；Lazy 只组合可见屏，天然限流。
                                    LaunchedEffect(coverHref) { ensureCover(coverHref) }
                                }
                                OpdsEntryGridItem(
                                    entry = entry,
                                    enabled = enabled,
                                    tileWidth = coverWidth,
                                    cover = coverHref?.let { coverCache.peek(it) },
                                    downloadState = entry.downloadState(source.id, localRemoteIds, downloads),
                                    onClick = { onOpenEntry(entry) },
                                    onDownloadClick = { onDownloadClick(entry) },
                                    p = p,
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            itemsIndexed(entries) { _, entry ->
                                val coverHref = entry.coverHref
                                if (coverHref != null) {
                                    LaunchedEffect(coverHref) { ensureCover(coverHref) }
                                }
                                OpdsEntryRow(
                                    entry = entry,
                                    enabled = enabled,
                                    cover = coverHref?.let { coverCache.peek(it) },
                                    downloadState = entry.downloadState(source.id, localRemoteIds, downloads),
                                    onClick = { onOpenEntry(entry) },
                                    onDownloadClick = { onDownloadClick(entry) },
                                    p = p,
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
private fun OpdsEntryRow(
    entry: OpdsEntry,
    enabled: Boolean,
    cover: ImageBitmap?,
    downloadState: EntryDownloadState,
    onClick: () -> Unit,
    onDownloadClick: () -> Unit,
    p: AppPalette,
) {
    val hasNavigation = entry.navigationHref != null
    val format = entry.formatLabel
    val canClick = enabled && hasNavigation
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(p.panelCardBg)
            .border(1.dp, p.panelBorder, RoundedCornerShape(10.dp))
            .clickable(enabled = canClick, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 有封面时行首加 2:3 小缩略；没有就保持纯文字（与书库首页列表行 logo 同口径）。
            if (cover != null) {
                Box(
                    modifier = Modifier
                        .width(44.dp)
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(6.dp))
                        .background(p.panelCardBg)
                        .border(1.dp, p.panelBorder, RoundedCornerShape(6.dp)),
                ) {
                    Image(
                        bitmap = cover,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Spacer(Modifier.width(10.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.title,
                    color = p.barFg,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (entry.authors.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = entry.authorText,
                        color = p.panelMuted,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (format != null) {
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .border(1.dp, p.panelBorder, RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(format, color = p.panelMuted, fontSize = 11.sp)
                }
            }
            if (downloadState !is EntryDownloadState.NotDownloadable) {
                Spacer(Modifier.width(8.dp))
                DownloadChip(downloadState, enabled, onDownloadClick, p)
            }
            if (hasNavigation) {
                Spacer(Modifier.width(4.dp))
                Icon(
                    AppIcons.ChevronRight,
                    contentDescription = null,
                    tint = p.panelMuted,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        val summary = entry.summary
        if (!summary.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = summary,
                color = p.panelMuted,
                fontSize = 13.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (entry.categories.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = entry.categories.joinToString(" · "),
                color = p.accent,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!hasNavigation && entry.acquisitionLinks.isNotEmpty()) {
            // 已识别为可下载书目，但本版本远端页只负责浏览目录，不在列表里提供无效按钮。
            Spacer(Modifier.height(4.dp))
            Text("目录条目", color = p.panelMuted, fontSize = 11.sp)
        }
    }
}

/**
 * 网格条目：2:3 封面瓦片 + 下方书名，与书架网格条目同款结构。
 * 封面来自条目 image 链接（懒抓 + 磁盘缓存，见 [orilumn.reader.data.opds.OpdsCoverStore]），
 * 缺失时回退书名首字占位；没有目录入口的条目不可点，与列表行同一口径。
 */
@Composable
private fun OpdsEntryGridItem(
    entry: OpdsEntry,
    enabled: Boolean,
    tileWidth: Dp,
    cover: ImageBitmap?,
    downloadState: EntryDownloadState,
    onClick: () -> Unit,
    onDownloadClick: () -> Unit,
    p: AppPalette,
) {
    val canClick = enabled && entry.navigationHref != null
    val monogram = entry.title.firstOrNull { !it.isWhitespace() }?.toString().orEmpty()
    // 列宽由可用空间决定，瓦片宽固定；在格子里居中，窗口变宽时不会一路往左贴。
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .width(tileWidth)
                .clickable(enabled = canClick, onClick = onClick),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(6.dp))
                    .background(p.panelCardBg)
                    .border(1.dp, p.panelBorder, RoundedCornerShape(6.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (cover != null) {
                    // 与书架网格封面同口径：Crop 铺满 2:3，圆角由外层 clip 收住。
                    Image(
                        bitmap = cover,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        text = monogram,
                        color = p.panelMuted,
                        fontSize = (tileWidth.value * 0.22f).coerceIn(20f, 44f).sp,
                        maxLines = 1,
                    )
                }
                // 下载按钮在瓦片右下角：与书库卡片的编辑按钮同位置、同款小方块。
                if (downloadState !is EntryDownloadState.NotDownloadable) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp),
                    ) {
                        DownloadChip(downloadState, enabled, onDownloadClick, p)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = entry.title,
                color = p.barFg,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 单字索引格：字母索引类目录（单字条目占绝大多数）里一个字一格、小网格排列；
 * 没有右箭头也没有封面/下载件——格子只在带目录入口时可点，与列表行同一口径。
 */
@Composable
private fun OpdsCharCell(
    entry: OpdsEntry,
    enabled: Boolean,
    onClick: () -> Unit,
    p: AppPalette,
) {
    val canClick = enabled && entry.navigationHref != null
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(8.dp))
            .background(p.panelCardBg)
            .border(1.dp, p.panelBorder, RoundedCornerShape(8.dp))
            .clickable(enabled = canClick, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = entry.title.trim(),
            color = p.barFg,
            fontSize = 24.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

/** 条目下载按钮状态：NotDownloadable = 不显示按钮；Idle = 未下载（点按下载，失败后也是它、即重试）；Downloading = 下载中（点按取消）；Local = 已在本地。 */
private sealed interface EntryDownloadState {
    data object NotDownloadable : EntryDownloadState
    data object Idle : EntryDownloadState
    data class Downloading(val progress: RemoteDownloadProgress) : EntryDownloadState
    data object Local : EntryDownloadState
}

/** 下载任务/状态表的键：源+条目 id（不同服务器的同 id 条目互不干扰）。 */
private fun downloadKey(sourceId: Long, remoteId: String): String = "$sourceId:$remoteId"

/** 由条目与当前下载/本地状态派生按钮状态：只有带 id 且有 EPUB 下载链接的条目可下载。 */
private fun OpdsEntry.downloadState(
    sourceId: Long,
    localIds: Set<String>,
    downloads: Map<String, RemoteDownloadProgress>,
): EntryDownloadState {
    val id = id ?: return EntryDownloadState.NotDownloadable
    if (epubAcquisition == null) return EntryDownloadState.NotDownloadable
    downloads[downloadKey(sourceId, id)]?.let { return EntryDownloadState.Downloading(it) }
    return if (id in localIds) EntryDownloadState.Local else EntryDownloadState.Idle
}

/**
 * 下载按钮芯片：与书库卡片编辑按钮同款小圆角方块。未下载显下载图标（点按下载）；
 * 下载中显百分比（服务器没给总量则显转圈）且点按取消；已在本地显勾、不可点。
 */
@Composable
private fun DownloadChip(
    state: EntryDownloadState,
    enabled: Boolean,
    onClick: () -> Unit,
    p: AppPalette,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(p.barBg)
            .border(1.dp, p.panelBorder, RoundedCornerShape(6.dp))
            .clickable(enabled = enabled && state !is EntryDownloadState.Local, onClick = onClick)
            .padding(4.dp),
    ) {
        when (state) {
            is EntryDownloadState.Downloading -> {
                val total = state.progress.total
                if (total != null && total > 0) {
                    Text(
                        text = "${(state.progress.written * 100) / total}%",
                        color = p.barFg,
                        fontSize = 10.sp,
                    )
                } else {
                    CircularProgressIndicator(
                        color = p.accent,
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }
            EntryDownloadState.Local -> Icon(
                AppIcons.Check,
                contentDescription = "已在本地",
                tint = p.accent,
                modifier = Modifier.size(14.dp),
            )
            else -> Icon(
                AppIcons.Download,
                contentDescription = "下载",
                tint = p.barFg,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

@Composable
private fun SourceEditorDialog(
    state: SourceEditorState,
    saving: Boolean,
    onChange: (SourceEditorState) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val p = appPalette()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.panelBg,
        titleContentColor = p.panelFg,
        textContentColor = p.panelFg,
        title = { Text(if (state.id == null) "添加书库" else "编辑书库") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().widthIn(max = AppDialogMaxWidth),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SourceField(
                    label = "名称",
                    value = state.name,
                    placeholder = "例如：我的书库",
                    enabled = !saving,
                    p = p,
                    onValueChange = { onChange(state.copy(name = it)) },
                )
                SourceField(
                    label = "地址",
                    value = state.url,
                    placeholder = "http://192.168.1.2:8080/opds",
                    enabled = !saving,
                    p = p,
                    keyboardType = KeyboardType.Uri,
                    onValueChange = { onChange(state.copy(url = it)) },
                )
                SourceField(
                    label = "用户名（可选）",
                    value = state.username,
                    placeholder = "匿名访问可留空",
                    enabled = !saving,
                    p = p,
                    onValueChange = { onChange(state.copy(username = it)) },
                )
                SourceField(
                    label = "密码（可选）",
                    value = state.password,
                    placeholder = "仅保存在本机",
                    enabled = !saving,
                    p = p,
                    password = true,
                    imeAction = ImeAction.Done,
                    onValueChange = { onChange(state.copy(password = it)) },
                    onDone = { if (!saving) onConfirm() },
                )
                state.error?.let { error ->
                    Text(error, color = Color(0xFFC0392B), fontSize = 13.sp)
                }
                Text(
                    "地址以 http:// 或 https:// 开头；未写协议时自动补 http://。",
                    color = p.panelMuted,
                    fontSize = 11.sp,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !saving) {
                Text(if (state.id == null) "添加" else "保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") }
        },
    )
}

/** 搜索弹窗：在当前书库内按关键词检索；输入框与书库添加/编辑弹窗同款。 */
@Composable
private fun SearchDialog(
    query: String,
    onChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val p = appPalette()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.panelBg,
        titleContentColor = p.panelFg,
        textContentColor = p.panelFg,
        title = { Text("搜索书库") },
        text = {
            Column(modifier = Modifier.fillMaxWidth().widthIn(max = AppDialogMaxWidth)) {
                SourceField(
                    label = "关键词",
                    value = query,
                    placeholder = "书名、作者等",
                    enabled = true,
                    p = p,
                    imeAction = ImeAction.Done,
                    onValueChange = onChange,
                    onDone = { if (query.isNotBlank()) onConfirm() },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = query.isNotBlank()) { Text("搜索") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun SourceField(
    label: String,
    value: String,
    placeholder: String,
    enabled: Boolean,
    p: AppPalette,
    onValueChange: (String) -> Unit,
    keyboardType: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
    imeAction: ImeAction = ImeAction.Next,
    onDone: () -> Unit = {},
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(label, color = p.panelMuted, fontSize = 12.sp)
        Spacer(Modifier.height(4.dp))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            textStyle = TextStyle(
                color = if (enabled) p.panelFg else p.panelMuted,
                fontSize = 15.sp,
            ),
            cursorBrush = SolidColor(p.panelFg),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            modifier = Modifier
                .fillMaxWidth()
                .background(p.panelCardBg, RoundedCornerShape(6.dp))
                .border(1.dp, p.panelBorder, RoundedCornerShape(6.dp))
                .padding(horizontal = 10.dp, vertical = 9.dp),
            decorationBox = { innerTextField ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        Text(placeholder, color = p.placeholderFg, fontSize = 15.sp)
                    }
                    innerTextField()
                }
            },
        )
    }
}
