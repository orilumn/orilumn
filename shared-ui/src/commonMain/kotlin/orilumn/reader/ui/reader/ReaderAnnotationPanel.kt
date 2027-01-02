package orilumn.reader.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import orilumn.reader.ui.LocalPanelFocusVisible
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.epub.TocItem
import orilumn.reader.engine.skia.ANNOTATION_DASH_OFF_RATIO
import orilumn.reader.engine.skia.ANNOTATION_DASH_ON_RATIO
import orilumn.reader.engine.skia.ANNOTATION_STRIKE_OFFSET_EM
import orilumn.reader.engine.skia.ANNOTATION_UNDERLINE_OFFSET_EM
import orilumn.reader.engine.skia.ANNOTATION_UNDERLINE_THICKNESS_EM
import orilumn.reader.engine.skia.DecorKind
import orilumn.reader.engine.skia.DecorStroke
import orilumn.reader.engine.skia.decorWaveGeometry
import orilumn.reader.ui.scrollbar.OverlayScrollbar
import orilumn.reader.ui.theme.appPalette

/**
 * 笔记清单的列表体（用户层，D-23）：由 [ReaderSidePanel] 的抽屉壳承载，与目录同一抽屉。
 *
 * 入参只收「读 / 删 / 跳」三个动作与章标题表，加载逻辑自己管（平台壳不写）；
 * 按书内章序分组、章内按区间起点升序（与 `annotationsForChapter` 同序）。
 * 行内容 = 两行原文摘录（可空回退「（无摘录）」）+ 行尾删除。
 *
 * 章标题分组行**可折叠**（用户定口 2026-12-30，推翻 2026-11-04「笔记里不夹章标题」）：
 * 打开面板仅展开当前章，其余章折叠；点章标题（或左侧三角）独立展开，已展开的章不互相
 * 隐藏；只有有笔记的章才出标题行。
 * 摘录按标注本来的颜色与线型直接画在字上（与正文同口径），不另加类别图标。
 *
 * 键盘沿用面板共享的 [PanelNav]（↑↓ + Enter + PgUp/PgDn，空格展开 / 折叠当前章）；侧边抽屉四页页签由 Tab / Shift+Tab
 * 循环切换，←→ 在「全部 / 高亮 / 划线 / 批注」四格筛选间循环切换。
 */
@Composable
fun ReaderAnnotationPanel(
    scheme: String,
    load: suspend () -> List<Annotation>,
    onDelete: suspend (Annotation) -> Boolean,
    onJump: (Annotation) -> Unit,
    chapterTitles: Map<Int, String>,
    currentChapter: Int,
    onDismiss: () -> Unit,
    /** 宿主缓存的整本标注快照：给了就**首帧**直接排列表，抽屉不会先滑出半屏空白。 */
    initial: List<Annotation>? = null,
) {
    // scheme 保留在签名里兼容调用方；列表体配色只跟界面外壳主题。
    val p = readerPanelPalette(appPalette().dark)
    var loaded by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    // 类型筛选（v2）：null = 全部；批注一格包含「本身就是批注」和「高亮/划线附带了批注文字」两种。
    var filter by remember { mutableStateOf(AnnotationFilter.All) }
    // 左滑展开的行键：同时只展开一行（SwipeRevealRow 的手势物理与它共用一套口径）。
    var openKey by remember { mutableStateOf<String?>(null) }
    val currentLoad by rememberUpdatedState(load)

    // 列表体随抽屉打开而组合，所以首次组合就是「打开」；只在点行进正文时卸载。
    // 已有快照时（首帧就有内容）照样对齐一次库里的最新结果，只是不再让抽屉空着等它。
    LaunchedEffect(Unit) {
        val fresh = try {
            currentLoad()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            loaded ?: emptyList()
        }
        if (fresh != loaded) loaded = fresh
    }

    val visible = remember(loaded, filter) { filterAnnotations(loaded.orEmpty(), filter) }
    val rows = remember(visible, chapterTitles) { buildAnnotationRows(visible, chapterTitles) }
    // 有内容的章（书序）：初始折叠集合的依据。
    val chapters = remember(rows) { rows.filterIsInstance<AnnotationPanelRow.Header>().map { it.chapter } }
    // 打开仅展开当前章（用户定口 2026-12-30）：其余章折叠；点章标题独立展开，已展开的章
    // 不互相隐藏。章集合或当前章变了才重算——删一条、刷新一次不打断读者的手风琴。
    var collapsedChapters by remember(chapters, currentChapter) {
        mutableStateOf(initialChapterCollapsed(chapters, currentChapter))
    }
    val shownRows = remember(rows, collapsedChapters) { collapsePanelRows(rows, collapsedChapters) }
    val itemCount = shownRows.size
    // 打开就落在当前阅读章的第一条笔记：LazyColumn 从目标位起排，不再先排一屏第 0 条再跳
    //（那一屏白排是打开清单最主要的卡顿来源）。换筛选时下标重算，与原「筛选后重新定位」同效。
    val targetVisible = remember(shownRows, currentChapter) {
        shownRows.indexOfFirst { (it as? AnnotationPanelRow.Item)?.annotation?.chapter == currentChapter }
    }
    val listState = remember(loaded != null, filter) {
        LazyListState(firstVisibleItemIndex = (targetVisible - 1).coerceAtLeast(0))
    }
    val scope = rememberCoroutineScope()
    val navFallback = remember { PanelNav() }
    val nav = LocalPanelNav.current ?: navFallback
    val pageThrottle = remember { PanelPageThrottle() }
    val bodyFr = remember { FocusRequester() }
    var pendingFocusScroll by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(shownRows) {
        val target = pendingFocusScroll ?: return@LaunchedEffect
        runCatching { listState.scrollToItem(target) }
        pendingFocusScroll = null
    }
    var positioned by remember { mutableStateOf(false) }
    var positionedFilter by remember { mutableStateOf(AnnotationFilter.All) }

    fun clampActive() {
        val a = nav.activeIdx ?: return
        nav.activeIdx = when {
            itemCount == 0 -> null
            a !in 0 until itemCount -> a.coerceIn(0, itemCount - 1)
            else -> a
        }
    }

    fun moveActive(dir: Int) = nav.move(dir, 1, itemCount, { true }) {
        scope.ensureListVisible(listState, it, dir)
    }

    /** 展开 / 折叠一章（独立，不做手风琴）；焦点跟着原行，原行被折叠时回到章标题行。 */
    fun toggleChapter(chapter: Int) {
        val before = shownRows
        val oldActive = nav.activeIdx
        val activeRow = oldActive?.let { before.getOrNull(it) }
        val nextCollapsed = toggleChapterCollapsed(collapsedChapters, chapter)
        val after = collapsePanelRows(rows, nextCollapsed)
        collapsedChapters = nextCollapsed
        val nextActive = chapterToggleFocusIndex(before, after, oldActive, chapter)
        nav.activeIdx = nextActive
        // 焦点行下标变了（当前项被折叠隐藏回到章标题，或行号移位）时，等新表重排后滚进视口。
        if (nextActive != null && (activeRow == null || after.none { it === activeRow } || nextActive != oldActive)) {
            pendingFocusScroll = nextActive
        }
    }

    fun inFilterRow(): Boolean = annotationFilterOfKey(nav.auxKey) != null

    /**
     * 切换类型筛选：清掉旧筛选下的行高亮，由定位效应落到新清单的当前章首条。
     * 键盘操作持有筛选行焦点（kbHold），鼠标点选只认领同一焦点态、不压住悬停。
     */
    fun selectFilter(next: AnnotationFilter, viaKeyboard: Boolean = true) {
        val key = annotationFilterKey(next)
        if (next != filter) {
            filter = next
            nav.activeIdx = null
        }
        if (viaKeyboard) nav.landAux(key) else nav.hoverAux(key)
        bodyFr.requestFocus()
    }

    /** 从筛选行 / 头部回到笔记列表：落记得的有效行，否则落当前章定位或首行。 */
    fun landListFromAbove(): Boolean {
        if (itemCount == 0) return false
        val target = nav.activeIdx?.takeIf { it in 0 until itemCount }
            ?: targetVisible.takeIf { it in 0 until itemCount }
            ?: 0
        nav.land(target)
        scope.ensureListVisible(listState, target, 0)
        bodyFr.requestFocus()
        return true
    }

    rememberPanelEnterBelowHeader(nav) {
        if (loaded == null) return@rememberPanelEnterBelowHeader false
        when (stepAnnotationLayer(AnnotationPanelLayer.Header, down = true, hasFilter = true)) {
            AnnotationPanelLayer.Filter -> {
                nav.landAux(annotationFilterKey(filter))
                true
            }
            AnnotationPanelLayer.List -> landListFromAbove()
            AnnotationPanelLayer.Header -> false
        }
    }

    // 首帧先抓住焦点：加载期间 Tab 切换页签与 Esc 关闭也要能接收，不能等清单回来才接键。
    LaunchedEffect(Unit) { bodyFr.requestFocus() }
    // 打开时滚到当前阅读章的第一条笔记（与目录「定位当前章」同口径）；切换筛选时重新定位一次，
    // 之后删一条引起的列表变化不再把滚动位置拽回来。
    LaunchedEffect(loaded, filter) {
        if (loaded == null) return@LaunchedEffect
        if (positioned && positionedFilter == filter) return@LaunchedEffect
        positioned = true
        positionedFilter = filter
        // 从筛选行切筛选或已进入顶栏时保留对应焦点；首次打开则清掉辅助焦点落回清单。
        if (!inFilterRow() && !isPanelHeaderKey(nav.auxKey)) nav.clearAux()
        nav.activeIdx = if (targetVisible >= 0) targetVisible else shownRows.indices.firstOrNull()
        bodyFr.requestFocus()
    }

    fun delete(annotation: Annotation) {
        error = null
        scope.launch {
            val ok = try {
                onDelete(annotation)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                false
            }
            if (ok) {
                loaded = loaded?.filterNot { it.id == annotation.id }
                clampActive()
                // 点删除按钮会把焦点从列表体抢走：还回去，↑↓/Enter 继续可用。
                bodyFr.requestFocus()
            } else {
                error = "删除失败"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(bodyFr)
            .focusTarget()
            .panelKeyEvents(
                onUp = {
                    when {
                        inFilterRow() -> {
                            // 筛选行 ↑ → 顶栏页签行。
                            nav.landAux(panelTabKeyOf(ReaderPanelPage.Annotations))
                        }
                        nav.auxKey == null -> {
                            val a = nav.activeIdx
                            if (a == null || a <= 0) {
                                // 列表首行 ↑ → 筛选行（加载中无筛选行时 → 顶栏页签行）。
                                when (stepAnnotationLayer(
                                    AnnotationPanelLayer.List,
                                    down = false,
                                    hasFilter = loaded != null,
                                )) {
                                    AnnotationPanelLayer.Filter ->
                                        nav.landAux(annotationFilterKey(filter))
                                    AnnotationPanelLayer.Header ->
                                        nav.landAux(panelTabKeyOf(ReaderPanelPage.Annotations))
                                    AnnotationPanelLayer.List -> {}
                                }
                            } else {
                                moveActive(-1)
                            }
                        }
                    }
                },
                onDown = {
                    when {
                        inFilterRow() -> landListFromAbove()
                        nav.auxKey == null -> moveActive(1)
                    }
                },
                onEnter = {
                    if (inFilterRow()) {
                        val target = annotationFilterOfKey(nav.auxKey)
                        if (target != null) {
                            if (target != filter) selectFilter(target)
                            else nav.landAux(annotationFilterKey(target))
                        }
                    } else {
                        // 标题行回车 = 展开 / 折叠该章；标注行回车 = 跳转。
                        when (val row = nav.activeIdx?.let { shownRows.getOrNull(it) }) {
                            is AnnotationPanelRow.Header -> toggleChapter(row.chapter)
                            is AnnotationPanelRow.Item -> onJump(row.annotation)
                            null -> {}
                        }
                    }
                },
                onEscape = onDismiss,
                onLeft = {
                    if (inFilterRow()) selectFilter(stepAnnotationFilter(filter, forward = false))
                },
                onRight = {
                    if (inFilterRow()) selectFilter(stepAnnotationFilter(filter, forward = true))
                },
                onPgUp = {
                    if (nav.auxKey == null) {
                        scope.pagePanelList(listState, nav, itemCount, -1, pageThrottle)
                    }
                },
                onPgDn = {
                    if (nav.auxKey == null) {
                        scope.pagePanelList(listState, nav, itemCount, 1, pageThrottle)
                    }
                },
                onSpace = {
                    if (inFilterRow()) {
                        val target = annotationFilterOfKey(nav.auxKey)
                        if (target != null) {
                            if (target != filter) selectFilter(target)
                            else nav.landAux(annotationFilterKey(target))
                        }
                    } else if (nav.auxKey == null) {
                        // 章标题上按空格折叠/展开本卷；章内条目上按空格折叠所在章，
                        // 当前条目被隐藏，焦点回到它的父项目（章标题行）。
                        // 空格属于键盘导航：持有高亮，避免静止光标下的悬停抢走焦点。
                        nav.kbHold = true
                        nav.activeIdx?.let { shownRows.getOrNull(it) }?.chapter?.let(::toggleChapter)
                    }
                },
                onKeyHandled = { nav.kbHold = true },
            )
            // 点按消费：杂散点按不穿透到遮罩关闭层。
            .pointerInput(Unit) { detectTapGestures(onTap = {}) },
    ) {
        if (loaded != null) {
            AnnotationFilterRow(
                selected = filter,
                palette = p,
                nav = nav,
                hold = nav.kbHold,
                onSelect = { entry -> selectFilter(entry, viaKeyboard = false) },
            )
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                loaded == null -> Text(
                    "加载中…", color = p.muted2, fontSize = 14.sp,
                    modifier = Modifier.padding(24.dp),
                )

                rows.isEmpty() -> Text(
                    if (filter == AnnotationFilter.All) "还没有高亮、划线或批注" else "没有这一类标注",
                    color = p.muted2, fontSize = 14.sp,
                    modifier = Modifier.padding(24.dp),
                )

                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().clearKbHoldOnMove { nav.releaseHold() },
                ) {
                    items(shownRows.size, key = { i ->
                        when (val r = shownRows[i]) {
                            is AnnotationPanelRow.Header -> "h${r.chapter}"
                            is AnnotationPanelRow.Item -> "a${r.annotation.id}"
                        }
                    }) { i ->
                        when (val row = shownRows[i]) {
                            is AnnotationPanelRow.Header -> PanelChapterHeaderRow(
                                title = row.title,
                                expanded = row.chapter !in collapsedChapters,
                                onToggle = { toggleChapter(row.chapter) },
                                palette = p,
                                nav = nav,
                                index = i,
                            )

                            is AnnotationPanelRow.Item -> AnnotationListRow(
                                annotation = row.annotation,
                                active = nav.isRowActive(i),
                                palette = p,
                                nav = nav,
                                index = i,
                                openKey = openKey,
                                onOpenChange = { openKey = it },
                                onJump = {
                                    openKey = null
                                    onJump(row.annotation)
                                },
                                onDelete = { delete(row.annotation) },
                            )
                        }
                    }
                }
            }
            // 内容超过一页才出现的滚动条（安卓常显 / 桌面滚动时显，见 [OverlayScrollbar]）。
            OverlayScrollbar(
                listState = listState,
                itemCount = shownRows.size,
                color = p.text.copy(alpha = 0.30f),
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
            )
            // 底部浮层：操作失败提示。
            error?.let {
                Text(
                    text = it,
                    color = Color(0xFFFFFFFF),
                    fontSize = 13.sp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(16.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xB3222222))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
    }
}

/** 一枚清单行：分组头（章）或一条标注（[seq] = 键盘导航用的标注序）。 */
internal sealed interface AnnotationPanelRow : PanelChapterRow {
    data class Header(override val chapter: Int, val title: String) : AnnotationPanelRow {
        override val isHeader: Boolean get() = true
    }

    data class Item(val annotation: Annotation, val seq: Int) : AnnotationPanelRow {
        override val chapter: Int get() = annotation.chapter
        override val isHeader: Boolean get() = false
    }
}

/**
 * 按书内章序把全书标注排成「分组头 + 行」的扁平表；[annotations] 已按章序、章内起点升序。
 * 章标题缺项回退「第 N 章」（章号 +1，与宿主 `unitTitle` 的回退同口径）。
 *
 * 分组头画在清单里，作为**可折叠的章标题行**（2026-12-30 用户定口）：打开面板仅展开
 * 当前章，其余折叠；只有有标注的章才产出标题行。折叠状态由面板持有（[collapsePanelRows]），
 * 本函数只负责按章分组；分组同时是将来导出笔记时的标题来源。
 */
internal fun buildAnnotationRows(
    annotations: List<Annotation>,
    chapterTitles: Map<Int, String>,
): List<AnnotationPanelRow> {
    val out = ArrayList<AnnotationPanelRow>(annotations.size + 8)
    var seq = 0
    var lastChapter = Int.MIN_VALUE
    for (a in annotations) {
        if (a.chapter != lastChapter) {
            lastChapter = a.chapter
            out.add(
                AnnotationPanelRow.Header(
                    chapter = a.chapter,
                    title = chapterTitles[a.chapter] ?: "第 ${a.chapter + 1} 章",
                ),
            )
        }
        out.add(AnnotationPanelRow.Item(a, seq++))
    }
    return out
}

/**
 * 清单的类型筛选。
 *
 * 「批注」**不是标注类型**（D-26）：批注是高亮 / 划线记录上附带的一段文字，
 * 所以这一格按「有没有批注文字」判；带文字的高亮 / 划线在读者眼里同样是「一条笔记」，
 * 不该在批注筛选里消失。
 */
internal enum class AnnotationFilter(val label: String) {
    All("全部"),
    Highlight("高亮"),
    Underline("划线"),
    Note("批注"),
}

/** 按筛选格过滤清单（纯函数，便于单测）。 */
internal fun filterAnnotations(annotations: List<Annotation>, filter: AnnotationFilter): List<Annotation> =
    when (filter) {
        AnnotationFilter.All -> annotations
        AnnotationFilter.Note -> annotations.filter { !it.note.isNullOrBlank() }
        AnnotationFilter.Highlight -> annotations.filter { it.kind == AnnotationKind.Highlight }
        AnnotationFilter.Underline -> annotations.filter { it.kind == AnnotationKind.Underline }
    }

/** 左右方向键在四格筛选间循环：→ 向后、← 向前，首尾回绕（纯逻辑）。 */
internal fun stepAnnotationFilter(current: AnnotationFilter, forward: Boolean): AnnotationFilter {
    val filters = AnnotationFilter.entries
    val index = filters.indexOf(current).let { if (it >= 0) it else 0 }
    val step = if (forward) 1 else -1
    return filters[(index + step + filters.size) % filters.size]
}

/** 笔记面板的纵向三层：顶栏页签行、筛选行、下面的笔记列表。 */
internal enum class AnnotationPanelLayer { Header, Filter, List }

/**
 * 笔记面板上下方向键的层级步进（纯逻辑）：三层按 Header ↔ Filter ↔ List 顺序移动，
 * 到头不再越界；没有筛选行时跳过 Filter。列表内部移动行仍由 PanelNav 处理，只在首行向上跨层。
 */
internal fun stepAnnotationLayer(
    current: AnnotationPanelLayer,
    down: Boolean,
    hasFilter: Boolean,
): AnnotationPanelLayer {
    val layers = if (hasFilter) {
        listOf(AnnotationPanelLayer.Header, AnnotationPanelLayer.Filter, AnnotationPanelLayer.List)
    } else {
        listOf(AnnotationPanelLayer.Header, AnnotationPanelLayer.List)
    }
    val idx = layers.indexOf(current).coerceAtLeast(0)
    val next = (idx + if (down) 1 else -1).coerceIn(0, layers.lastIndex)
    return layers[next]
}

/** 笔记筛选格在共用焦点态 [PanelNav.auxKey] 中的键名。 */
internal fun annotationFilterKey(filter: AnnotationFilter): String = "filter:${filter.name}"

internal fun annotationFilterOfKey(key: String?): AnnotationFilter? =
    if (key == null) null else AnnotationFilter.entries.firstOrNull { annotationFilterKey(it) == key }

/** 筛选行的四格，顺序固定（点按或左右方向键切换）。 */
private val ANNOTATION_FILTERS: List<AnnotationFilter> = AnnotationFilter.entries.toList()

@Composable
private fun AnnotationFilterRow(
    selected: AnnotationFilter,
    palette: Palette,
    nav: PanelNav,
    hold: Boolean,
    onSelect: (AnnotationFilter) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ANNOTATION_FILTERS.forEachIndexed { index, entry ->
            if (index > 0) Spacer(Modifier.width(6.dp))
            val on = entry == selected
            val shape = RoundedCornerShape(7.dp)
            val focused = nav.isAuxActive(annotationFilterKey(entry))
            Text(
                text = entry.label,
                color = if (on) palette.focusAccent else palette.muted2,
                fontSize = 13.sp,
                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier
                    .clip(shape)
                    .systemHover(
                        active = focused,
                        shape = shape,
                        rest = if (on) palette.selBg else Color.Transparent,
                        hold = hold,
                        onHover = { nav.hoverAux(annotationFilterKey(entry)) },
                    )
                    .focusProperties { canFocus = false }
                    .plainClickable { onSelect(entry) }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }
    }
}

/**
 * 目录树拍平成「章号 → 标题」（章标题 = 该章最先出现的目录项；子项不覆盖）。
 * 笔记清单的分组头与目录跳转共用同一份标题，缺项由面板回退「第 N 章」。
 */
fun chapterTitlesOf(toc: List<TocItem>): Map<Int, String> {
    val out = LinkedHashMap<Int, String>()
    fun walk(items: List<TocItem>) {
        for (t in items) {
            val idx = t.index
            if (idx != null && idx !in out) out[idx] = t.label
            walk(t.children)
        }
    }
    walk(toc)
    return out
}

@Composable
private fun AnnotationListRow(
    annotation: Annotation,
    active: Boolean,
    palette: Palette,
    nav: PanelNav,
    index: Int,
    /** 当前展开左滑按钮的行键（同时只展开一行，见 [SwipeRevealRow]）。 */
    openKey: String?,
    onOpenChange: (String?) -> Unit,
    onJump: () -> Unit,
    onDelete: () -> Unit,
) {
    val clickSrc = remember { MutableInteractionSource() }
    SwipeRevealRow(
        rowKey = "note:${annotation.id}",
        openKey = openKey,
        onOpenChange = onOpenChange,
        modifier = Modifier
            .background(if (active && LocalPanelFocusVisible.current) palette.rowActive else Color.Transparent)
            .panelHover(nav, index),
        action = SwipeAction("删除", SwipeActionTone.Delete, onDelete),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .focusProperties { canFocus = false }
                .clickable(interactionSource = clickSrc, indication = null, onClick = onJump)
                // 条目缩进到章标题文字那条左缘（层级可读，见 [PanelEntryIndent]）。
                .padding(start = PanelEntryIndent, end = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                QuoteText(annotation, palette)
                val note = annotation.note?.takeIf { it.isNotBlank() }
                if (note != null) {
                    // 批注正文：本身就是批注的记录、以及带批注的高亮 / 划线都显示（v2）。
                    Text(
                        text = note,
                        color = palette.muted2,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
                if (annotation.positionUnverified) {
                    // 位置待确认（可行性分析 §3.2.1）：读回核对定不住这条笔记的区间
                    // （产物被外部改过 / 不同版本），旧锚点保留。点行跳到对应章后，
                    // 拖区间重新指定（手动确认）保存即清。
                    Text(
                        text = "位置待确认",
                        color = palette.muted2,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
            }
        }
    }
}

/** 清单摘录的字号；装饰几何（线宽 / 线心偏移 / 波形）都按这个字号换算，与正文同一套口径。 */
private val QuoteFontSize = 13.sp

/** 摘录在清单里最多画两行：截到这个长度后，再长的部分本来也只是省略号。 */
private const val QuoteExcerptMaxChars = 120

/** 一条标注在清单里该怎么画：高亮垫底色，划线按自己的线型与颜色画在字下/字中，批注画虚线。 */
internal class QuoteDecor(
    val kind: DecorKind,
    val color: Color,
    val stroke: DecorStroke,
)

/**
 * 清单行的装饰**直接沿用正文那份投影**（[annotationDecorRanges]）：同一处颜色回退、
 * 同一处线型样张也一模一样。面板不再自己判一遍类型，
 * 才不会出现「清单里是虚线、正文里是波浪」这种两套口径。
 */
internal fun quoteDecorOf(annotation: Annotation): QuoteDecor? =
    annotationDecorRanges(listOf(annotation)).firstOrNull()?.let {
        QuoteDecor(kind = it.kind, color = Color(it.argb), stroke = it.stroke)
    }

/**
 * 摘录按标注**本来面貌**直接画在字上：高亮 = 同色底垫在文字后；划线 = 同色同线型画在文字后
 * （波浪用正文那一份 [decorWaveGeometry]）。不再在左侧另立类别图标——颜色和线型本身就是类别。
 */
@Composable
private fun QuoteText(annotation: Annotation, palette: Palette) {
    // 摘录只画两行，按可见长度截断后再排：整段几千字的原文也会被省略号吞掉，
    // 全量整形却要在打开清单时逐行付账（长段落下尤其明显）。
    val quote = annotation.quote?.takeIf { it.isNotBlank() }?.let {
        if (it.length > QuoteExcerptMaxChars) it.take(QuoteExcerptMaxChars) + "…" else it
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val decor = remember(annotation) { quoteDecorOf(annotation) }
    val em = with(LocalDensity.current) { QuoteFontSize.toPx() }
    Text(
        text = quote ?: "（无摘录）",
        color = if (quote == null) palette.muted2 else palette.text,
        fontSize = QuoteFontSize,
        lineHeight = 18.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { layout = it },
        modifier = Modifier.drawWithContent {
            val lr = layout
            val d = decor
            val decorated = quote != null && lr != null && d != null
            if (decorated && d.kind == DecorKind.BACKGROUND) drawQuoteHighlight(lr, d.color)
            drawContent()
            if (decorated && d.kind != DecorKind.BACKGROUND) {
                drawQuoteLines(lr, d.kind, d.stroke, d.color, em)
            }
        },
    )
}

/** 高亮：逐行铺满该行行盒（与正文一致），四角不圆、不跨行合并。 */
private fun DrawScope.drawQuoteHighlight(lr: TextLayoutResult, color: Color) {
    for (i in 0 until lr.lineCount) {
        val left = lr.getLineLeft(i)
        val right = lr.getLineRight(i)
        val top = lr.getLineTop(i)
        val bottom = lr.getLineBottom(i)
        if (right <= left || bottom <= top) continue
        drawRect(color = color, topLeft = Offset(left, top), size = Size(right - left, bottom - top))
    }
}

/** 划线：线宽与线的位置按正文字号口径换算（[ANNOTATION_UNDERLINE_THICKNESS_EM] 等）。 */
private fun DrawScope.drawQuoteLines(
    lr: TextLayoutResult,
    kind: DecorKind,
    stroke: DecorStroke,
    color: Color,
    em: Float,
) {
    val thickness = (em * ANNOTATION_UNDERLINE_THICKNESS_EM).coerceAtLeast(1f)
    for (i in 0 until lr.lineCount) {
        val left = lr.getLineLeft(i)
        val right = lr.getLineRight(i)
        if (right <= left) continue
        val baseline = lr.getLineBaseline(i)
        val centerY = if (kind == DecorKind.STRIKETHROUGH) {
            baseline - em * ANNOTATION_STRIKE_OFFSET_EM
        } else {
            baseline + em * ANNOTATION_UNDERLINE_OFFSET_EM
        }
        when (stroke) {
            DecorStroke.Wavy -> drawQuoteWave(left, right, centerY, thickness, color)
            DecorStroke.Dashed -> drawLine(
                color = color,
                start = Offset(left, centerY),
                end = Offset(right, centerY),
                strokeWidth = thickness,
                cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(
                    floatArrayOf(
                        thickness * ANNOTATION_DASH_ON_RATIO,
                        thickness * ANNOTATION_DASH_OFF_RATIO,
                    ),
                ),
            )
            else -> drawRect(
                color = color,
                topLeft = Offset(left, centerY - thickness / 2f),
                size = Size(right - left, thickness),
            )
        }
    }
}

/**
 * 波浪线：与正文落墨**同一条曲线**——几何取 [decorWaveGeometry]，每个波长一段三次贝塞尔，
 * 起点早一个波长、横向裁到片段（Chromium 的 overhang + 裁剪口径）。
 */
private fun DrawScope.drawQuoteWave(
    left: Float,
    right: Float,
    centerY: Float,
    thickness: Float,
    color: Color,
) {
    val g = decorWaveGeometry(thickness)
    val path = Path().apply {
        val startX = left - g.wavelength
        moveTo(startX, centerY)
        var x = startX
        val endX = right + g.wavelength
        while (x < endX) {
            val xe = x + g.wavelength
            val cx = x + g.wavelength * 0.5f
            cubicTo(cx, centerY + g.controlOffset, cx, centerY - g.controlOffset, xe, centerY)
            x = xe
        }
    }
    val ext = g.halfHeight
    clipRect(left, centerY - ext, right, centerY + ext) {
        drawPath(path, color, style = Stroke(width = g.thickness.coerceAtLeast(1f)))
    }
}
