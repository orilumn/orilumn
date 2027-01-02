package orilumn.reader.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import orilumn.reader.data.epub.TocItem
import orilumn.reader.ui.scrollbar.OverlayScrollbar
import orilumn.reader.ui.theme.appPalette

/**
 * S29 阅读目录抽屉的**列表体**（用户层）：由 [ReaderSidePanel] 的抽屉壳承载，
 * 与标注清单共用遮罩 + 滑入动画 + 顶部两页控件（D-23）。
 *
 * 列出书本层级（缩进/当前项系统强调字/逐节点折叠展开），选中经 [onSelect] 跳转；
 * 键盘沿用面板共享的 [PanelNav]（↑↓ + Enter + PgUp/PgDn，空格展开 / 折叠当前目录项）；
 * 返回键不在 commonMain 承载（桌面无返回键，平板由 `ReaderActivity` 接）。
 */
@Composable
fun ReaderTocBody(
    toc: List<TocItem>,
    currentChapter: Int,
    scheme: String,
    currentFragments: Set<String> = emptySet(),
    onSelect: (TocItem) -> Unit,
    onDismiss: () -> Unit,
    /**
     * 目录每个扁平行的全书页码（扁平行号 → 1 起；0/缺 = 暂不可算）。章内子项按自己的
     * 锚点/标题算页码，不再只有章首行有数字；算不出来就留白，不估。
     *
     * 默认空表 = 不显示页码（宿主未接这份数据）。
     */
    tocItemStartPages: () -> IntArray = { IntArray(0) },
    /** 页数数据代际：磁盘表逐章补齐时它会变，目录开着也能看着页码一个个填上（默认不变）。 */
    pageNumberRevision: () -> Int = { 0 },
    /**
     * 设备是否有物理键盘：无键盘时焦点行背景置透明——平板触摸落下的 active 底色会被误认成
     * 第二个「当前项」，而唯一当前项只由系统强调字标识。缺省 true（桌面恒有键盘，零改动）。
     */
    hasKeyboard: Boolean = true,
) {
    // scheme 保留在签名里兼容调用方；目录配色只跟界面外壳主题。
    val p = readerPanelPalette(appPalette().dark)
        .let { if (hasKeyboard) it else it.copy(rowActive = Color.Transparent) }
    // 按键回调可能沿用较早组合的闭包；行表与可见行用 rememberUpdatedState 包一层，
    // 回调每次读取 .value 都是当前折叠状态对应的表。
    val rows by rememberUpdatedState(remember(toc) { flattenToc(toc) })
    // 目录项1（用户层）：打开定位到当前阅读位置对应的目录项（章内优先最末命中的子标题）。
    val targetRow = remember(rows, currentChapter, currentFragments) {
        resolveTocCurrentRow(rows, currentChapter, currentFragments)
    }
    // 首帧就按「仅当前章展开」折叠：否则列表先按全展开排一遍，再为跳到靠后的当前项
    // 量一遍前面的几百行，抽屉起滑前就被测量占满。当页标题 id 后台回填后当前行可能从
    // 章首子项换成更深的小节；读者还没手动折叠过时按新当前行重算父目录链，手动折叠过就不再重置。
    var collapsed by remember(rows) { mutableStateOf(initialTocCollapsed(rows, targetRow)) }
    var userToggled by remember(rows) { mutableStateOf(false) }
    LaunchedEffect(rows, targetRow) {
        if (!userToggled) collapsed = initialTocCollapsed(rows, targetRow)
    }
    // 目录页码（用户层）：随「页数代际」重取一次。引擎只回答「算得出来的那些章」，
    // 这里不做任何估算；还没轮到的章留白。
    val pageRev = pageNumberRevision()
    val itemStarts = remember(rows, pageRev) { tocItemStartPages() }
    // 列表只装当前可见的行（其余章首帧已折叠）。初始索引必须用**可见下标**：
    // 用扁平行号会让 LazyColumn 仍去数前面几百个被隐藏的槽位，白等一场测量。
    val visibleRows by rememberUpdatedState(remember(rows, collapsed) { tocVisibleRows(rows, collapsed) })
    val targetVisible = visibleRows.indexOf(targetRow)
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = (targetVisible - 2).coerceAtLeast(0),
        initialFirstVisibleItemScrollOffset = 0,
    )
    val scope = rememberCoroutineScope()
    // 与设置共用同一套面板导航状态机（PanelNav）：activeIdx 共享高亮，kbHold 仲裁悬停。
    // 列表里都是可见行，导航直接用可见下标；移动/跟随滚动/悬停认领全部走共享实现。
    val navFallback = remember { PanelNav() }
    val nav = LocalPanelNav.current ?: navFallback
    val pageThrottle = remember { PanelPageThrottle() }
    var pendingFocusScroll by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(visibleRows) {
        val target = pendingFocusScroll ?: return@LaunchedEffect
        runCatching { listState.scrollToItem(target) }
        pendingFocusScroll = null
    }
    fun moveActive(dir: Int) = nav.move(dir, 1, visibleRows.size, { true }) {
        scope.ensureListVisible(listState, it, dir)
    }
    /** 展开 / 折叠当前可见行（仅对含子项的目录项生效）；点三角与空格共用。 */
    fun toggleVisibleRow(i: Int) {
        val rowIndex = visibleRows.getOrNull(i) ?: return
        val row = rows[rowIndex]
        if (row.item.children.isEmpty()) return
        val beforeVisible = visibleRows
        val oldActive = nav.activeIdx
        // 目录项2（用户层）：顶层展开手风琴式折叠其余章。
        userToggled = true
        val nextCollapsed = toggleTocCollapsed(collapsed, rows, row.idx)
        val nextVisible = tocVisibleRows(rows, nextCollapsed)
        val activeHidden = oldActive?.let { beforeVisible.getOrNull(it) }?.let { it !in nextVisible } == true
        collapsed = nextCollapsed
        val nextActive = tocFocusAfterToggle(rows, beforeVisible, nextVisible, oldActive)
        nav.activeIdx = nextActive
        // 焦点行下标变了（当前项被隐藏回到父项目，或手风琴折叠别的卷让行号移位）时，
        // 等新表重排后把它滚进视口；不能拿折叠前的 layoutInfo 判断。
        if (nextActive != null && (activeHidden || nextActive != oldActive)) pendingFocusScroll = nextActive
    }
    /** 空格：有子项的目录项折叠/展开自己；叶子项挂在父目录下则折叠父目录并把焦点回到父项目。 */
    fun spaceVisibleRow(i: Int) {
        val target = tocSpaceToggleIndex(rows, visibleRows, i) ?: return
        toggleVisibleRow(target)
    }

    // 焦点落列表体只做按键捕获：移动是纯状态驱动（activeIdx），不需要焦点几何。
    // 列表体随抽屉打开而组合、随退场动画结束而卸载，所以打开时的初始化就是 LaunchedEffect(Unit)。
    val bodyFr = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        // 打开落点：当前阅读位置所在项，无则首行；新开抽屉由键盘焦点态持有，
        // 静止鼠标不抢这处落点，指针真动后才由悬停认领行。
        if (nav.activeIdx == null) {
            nav.clearAux()
            nav.activeIdx = (if (targetVisible >= 0) targetVisible else null)
                ?: visibleRows.indices.firstOrNull()
        }
        bodyFr.requestFocus()
    }
    // 顶栏页签行按 ↓ 回到目录列表：落在记得的有效行，没有就首行。
    rememberPanelEnterBelowHeader(nav) {
        if (visibleRows.isEmpty()) return@rememberPanelEnterBelowHeader false
        val target = nav.activeIdx?.takeIf { it in visibleRows.indices }
            ?: targetVisible.takeIf { it in visibleRows.indices }
            ?: 0
        nav.land(target)
        scope.ensureListVisible(listState, target, 0)
        true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(bodyFr)
            .focusTarget()
            .panelKeyEvents(
                onUp = {
                    val a = nav.activeIdx
                    if (a == null || a <= 0) {
                        // 列表首行（或空列表）向上进入顶栏页签行。
                        nav.landAux(panelTabKeyOf(ReaderPanelPage.Toc))
                    } else {
                        moveActive(-1)
                    }
                },
                onDown = { moveActive(1) },
                onEnter = {
                    nav.activeIdx?.takeIf { it in visibleRows.indices }
                        ?.let { onSelect(rows[visibleRows[it]].item) }
                },
                onEscape = onDismiss,
                onPgUp = {
                    if (nav.auxKey == null) {
                        scope.pagePanelList(listState, nav, visibleRows.size, -1, pageThrottle)
                    }
                },
                onPgDn = {
                    if (nav.auxKey == null) {
                        scope.pagePanelList(listState, nav, visibleRows.size, 1, pageThrottle)
                    }
                },
                onSpace = {
                    // 空格属于键盘导航：持有高亮，避免光标静止时悬停把焦点认领到别的行。
                    nav.kbHold = true
                    nav.activeIdx?.let(::spaceVisibleRow)
                },
                onKeyHandled = { nav.kbHold = true },
            )
            // 点按消费（不抢焦点）：杂散点按不穿透到遮罩关闭层。
            .pointerInput(Unit) { detectTapGestures(onTap = {}) },
    ) {
        if (rows.isEmpty()) {
            Text("暂无目录", color = p.muted2, fontSize = 14.sp, modifier = Modifier.padding(24.dp))
        } else {
            Box(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().fillMaxSize()
                        .clearKbHoldOnMove { nav.releaseHold() },
                ) {
                    items(visibleRows.size, key = { visibleRows[it] }) { i ->
                        val rowIndex = visibleRows[i]
                        val row = rows[rowIndex]
                        // 每行按自己的扁平行号取页码：章首、章内子项各有各的落页（同章同页时
                        // 数字相同也是各自的真实页码），引擎算不出来才留白。
                        val pageNo = itemStarts.getOrNull(row.idx) ?: 0
                        TocRow(
                            // 当前项 = 打开时定位到的那一行（章内优先当页子标题，
                            // 无命中回退章首——比逐行 fragment 比对覆盖更全）。
                            row = row,
                            current = rowIndex == targetRow,
                            palette = p,
                            pageNumber = pageNo,
                            hasChildren = row.item.children.isNotEmpty(),
                            expanded = row.idx !in collapsed,
                            onToggle = { toggleVisibleRow(i) },
                            onSelect = { onSelect(row.item) },
                            nav = nav,
                            index = i,
                        )
                    }
                }
                // 内容超过一页才出现的滚动条（安卓常显 / 桌面滚动时显，见 [OverlayScrollbar]）。
                OverlayScrollbar(
                    listState = listState,
                    itemCount = visibleRows.size,
                    color = p.text.copy(alpha = 0.30f),
                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
                )
            }
        }
    }
}

/** One flattened TOC row in document order.
 *
 * Q1 收敛后公开：平板 `AndroidReaderTocPanel` 的同构私有实现已删，统一用此。
 */
data class TocRowData(
    val item: TocItem,
    val depth: Int,
    val idx: Int,
    val parentIndex: Int,
)

/** Flattens the TOC tree into document-order rows, recording each row's flattened parent index. */
fun flattenToc(toc: List<TocItem>): List<TocRowData> {
    val rows = ArrayList<TocRowData>()
    fun walk(items: List<TocItem>, depth: Int, parentIdx: Int) {
        for (it in items) {
            val idx = rows.size
            rows.add(TocRowData(it, depth, idx, parentIdx))
            if (it.children.isNotEmpty()) walk(it.children, depth + 1, idx)
        }
    }
    walk(toc, 0, -1)
    return rows
}

/**
 * 目录项1（用户层·共享）：当前阅读位置对应的扁平行。
 *
 * 同一章内可能有多行（章标题 + 章内子标题）：当页标题 id 命中时取文档序最末命中
 * （最深/最贴近阅读位置的子标题）。无命中时不能一律回退章首：NCX 常有分组父项与实际小节
 * 指向同一个文件且都不带锚点，此时取同章内文档序最末的无锚点行；带锚点的子项仍在则回退章首。
 *
 * 当前章不在目录里时（大书把一章拆成多个 xhtml，目录只指向第一份），取章节号不大于当前章
 * 的最接近目录项；当前章早于所有目录项则仍返回 -1。
 */
fun resolveTocCurrentRow(
    rows: List<TocRowData>,
    currentChapter: Int,
    currentFragments: Set<String>,
): Int {
    if (rows.isEmpty()) return -1
    val inChapter = rows.indices.filter { rows[it].item.index == currentChapter }
    if (inChapter.isNotEmpty()) {
        if (currentFragments.isNotEmpty()) {
            inChapter.lastOrNull { rows[it].item.fragment != null && rows[it].item.fragment in currentFragments }
                ?.let { return it }
        }
        // 分组父项与实际小节共用同一文件时都没有 fragment，锚点比对帮不上忙；
        // 取文档序最末的无锚点行（即最贴近该文件的实际小节），否则才回退章首行。
        return inChapter.lastOrNull { rows[it].item.fragment == null } ?: inChapter.first()
    }
    // 当前章不在目录里（常见于大书把一章拆成多个 xhtml，目录只指向第一份文件）：
    // 不能当成无当前项而全部折叠。取章节号不大于当前章的最接近目录项，沿用它所在章的
    // 当前项口径，至少展开涵盖当前阅读位置的目录父链并高亮该章。
    var nearestIndex = Int.MIN_VALUE
    for (row in rows) {
        val idx = row.item.index ?: continue
        if (idx <= currentChapter && idx > nearestIndex) nearestIndex = idx
    }
    if (nearestIndex == Int.MIN_VALUE) return -1
    val atNearest = rows.indices.filter { rows[it].item.index == nearestIndex }
    return atNearest.lastOrNull { rows[it].item.fragment == null } ?: atNearest.first()
}

/** 一行目录项在当前折叠状态下是否可见（祖先链上没有折叠节点）。 */
internal fun tocRowVisible(rows: List<TocRowData>, collapsed: Set<Int>, rowIndex: Int): Boolean {
    if (rowIndex !in rows.indices) return false
    var a = rows[rowIndex].parentIndex
    while (a >= 0) {
        if (a in collapsed) return false
        a = rows[a].parentIndex
    }
    return true
}

/** 当前折叠状态下的可见行（值为扁平行号，顺序即文档序）。 */
internal fun tocVisibleRows(rows: List<TocRowData>, collapsed: Set<Int>): List<Int> =
    rows.indices.filter { tocRowVisible(rows, collapsed, it) }

/**
 * 空格键在目录当前可见行上的折叠目标（可见下标，纯逻辑）：
 * - 当前项含子项（不论层级）→ 折叠/展开它自己（嵌套章/卷也先管自己的内容）；
 * - 当前项是叶子且挂在父目录下 → 折叠父目录（折叠后当前项隐藏，焦点回到父项目）；
 * - 顶层叶子 / 非法下标 → 无动作。
 */
internal fun tocSpaceToggleIndex(
    rows: List<TocRowData>,
    visibleRows: List<Int>,
    activeVisibleIdx: Int,
): Int? {
    val flat = visibleRows.getOrNull(activeVisibleIdx) ?: return null
    val row = rows.getOrNull(flat) ?: return null
    if (row.item.children.isNotEmpty()) return activeVisibleIdx
    if (row.parentIndex < 0) return null
    return visibleRows.indexOf(row.parentIndex).takeIf { it >= 0 }
}

/**
 * 目录折叠/展开后的焦点下标（用户层·共享纯逻辑）：
 * - 原高亮行仍可见 → 跟着原目录项到新可见表里的下标；
 * - 原高亮行被折叠隐藏 → 沿父链回到最近的仍可见祖先目录项（当前项的父项目）；
 * - 原来没有高亮 → 保持 null。
 */
internal fun tocFocusAfterToggle(
    rows: List<TocRowData>,
    beforeVisible: List<Int>,
    afterVisible: List<Int>,
    activeVisibleIdx: Int?,
): Int? {
    if (activeVisibleIdx == null) return null
    val activeRow = beforeVisible.getOrNull(activeVisibleIdx) ?: return null
    afterVisible.indexOf(activeRow).let { if (it >= 0) return it }
    val visible = afterVisible.toHashSet()
    var p = rows.getOrNull(activeRow)?.parentIndex ?: -1
    while (p >= 0) {
        if (p in visible) return afterVisible.indexOf(p)
        p = rows.getOrNull(p)?.parentIndex ?: -1
    }
    return if (afterVisible.isEmpty()) null else activeVisibleIdx.coerceIn(0, afterVisible.lastIndex)
}

/**
 * 目录项2a（用户层·共享）：打开时的初始折叠集合——除当前行的祖先链外全部折叠。
 * 只展开从顶层到当前项父目录的必经节点；同级的其他分支即使有子节点也收起，
 * 用户手动点开的状态只活在这次面板实例里，下次重开按当前行重新算。
 */
fun initialTocCollapsed(rows: List<TocRowData>, currentRow: Int): Set<Int> {
    val ancestors = HashSet<Int>()
    if (currentRow in rows.indices) {
        var a = rows[currentRow].parentIndex
        while (a >= 0) {
            ancestors += a
            a = rows[a].parentIndex
        }
    }
    return rows.indices.filter { i ->
        rows[i].item.children.isNotEmpty() && i !in ancestors
    }.toSet()
}

/**
 * 目录项2b（用户层·共享）：折叠切换——展开顶层节点时手风琴式折叠其余顶层节点；
 * 嵌套节点与折叠方向只管自己，不波及其他。
 */
fun toggleTocCollapsed(collapsed: Set<Int>, rows: List<TocRowData>, toggledIdx: Int): Set<Int> {
    if (toggledIdx !in rows.indices) return collapsed
    if (toggledIdx in collapsed) {
        if (rows[toggledIdx].depth != 0) return collapsed - toggledIdx
        val others = rows.indices.filter { i ->
            i != toggledIdx && rows[i].depth == 0 && rows[i].item.children.isNotEmpty()
        }.toSet()
        return (collapsed - toggledIdx) + others
    }
    return collapsed + toggledIdx
}

/** Draws one TOC row: indent by depth, label, expand/toggle caret, current-chapter highlight. */
@Composable
private fun TocRow(
    row: TocRowData,
    current: Boolean,
    palette: Palette,
    pageNumber: Int,
    hasChildren: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onSelect: () -> Unit,
    nav: PanelNav,
    index: Int,
) {
    // 当前项只标前景（系统强调字）：背景是焦点（悬停/键盘 activeIdx）的，两者各行其是、
    // 互不冒充——焦点行才有底色，当前行只有系统强调字。
    val active = nav.isRowActive(index)
    // 行点按禁默认 ripple：框架自带悬停灰会和 active 高亮各行其是（鼠标一套灰、
    // 键盘一套米黄），唯一高亮只走 activeIdx（悬停认领/键盘共用）。
    val clickSrc = remember { MutableInteractionSource() }
    Column(modifier = Modifier.fillMaxWidth()) {
        // 行内容顶对齐：折叠三角对准标题首行（长标题换行时三角不再被居中到行中部）。
        Row(
            verticalAlignment = Alignment.Top,
            modifier = Modifier
                // 段落式等距：内容上下 padding 恒定 14dp（单行总高 14+20+14=48dp），
                // 折行只增加 20sp 行高，段间距不随折行变化。background 必须在 padding
                // 之前——底色铺满整行带（含 padding 区），焦点背景框才和原来一样宽。
                .fillMaxWidth()
                .background(if (active) palette.rowActive else Color.Transparent)
                .padding(vertical = 14.dp)
                .clickable(
                    interactionSource = clickSrc, indication = null,
                    onClick = onSelect,
                )
                .panelHover(nav, index)
                .padding(horizontal = 12.dp),
        ) {
            Spacer(Modifier.width(8.dp + (row.depth * 14).dp))
            // 目录三角按钮（用户层）：按钮高 == 标题单行高（标题 lineHeight 20.sp 转 dp，
            // 随系统字号缩放，保证任意 fontScale 下等高）；三角行框同高 + Box Center，
            // 即三角形相对按钮几何垂直居中。Row 顶对齐保证多行标题时按钮仍对准首行。
            val titleLine = 20.sp
            val toggleH = with(LocalDensity.current) { titleLine.toDp() }
            if (hasChildren) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .width(36.dp)
                        .height(toggleH)
                        .clip(RoundedCornerShape(4.dp))
                        .plainClickable(onClick = onToggle),
                ) {
                    Text(
                        text = if (expanded) "▾" else "▸",
                        color = palette.text, fontSize = 16.sp,
                        lineHeight = titleLine,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                Spacer(Modifier.width(36.dp))
            }
            Text(
                text = row.item.label,
                color = if (current) palette.focusAccent else palette.text,
                fontSize = 14.sp,
                fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                // 长标题自动换行（不限行数）；行距定死 titleLine，不跟字体默认行高走。
                lineHeight = titleLine,
                softWrap = true,
                modifier = Modifier.padding(start = 6.dp).weight(1f),
            )
            // 页码列（用户层）：只在「这一章的第一行」出现；算不出来就整列留白（不估、不占位）。
            if (pageNumber > 0) {
                Text(
                    text = pageNumber.toString(),
                    color = palette.muted2,
                    fontSize = 12.sp,
                    // 与标题单行同高：数字和标题首行同基线，长标题换行时也不掉到中间。
                    lineHeight = titleLine,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 10.dp),
                )
            }
        }
    }
}
