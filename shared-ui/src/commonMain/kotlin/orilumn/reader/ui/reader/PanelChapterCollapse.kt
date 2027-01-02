package orilumn.reader.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import orilumn.reader.ui.LocalPanelFocusVisible

/**
 * 按章分组清单行的公共标记（用户层）：笔记与修订清单各自的行类型都实现它，
 * 折叠过滤与章标题行共用同一份实现。
 */
internal interface PanelChapterRow {
    /** 这一行所属的章号。 */
    val chapter: Int

    /** 是否章标题行：标题行永远保留——它是展开该章的入口。 */
    val isHeader: Boolean
}

/**
 * 章标题回退（用户层·共享）：目录没有这一章的标题时回退「第 N 章」
 * （章号 +1，与宿主 unitTitle 的回退同口径）。
 */
internal fun chapterTitleOrFallback(chapter: Int, titles: Map<Int, String>): String =
    titles[chapter] ?: "第 ${chapter + 1} 章"

/**
 * 面板打开时的初始折叠集合（用户层·共享）：仅展开当前章，其余有内容的章全部折叠
 * （用户定口 2026-12-30）。没有内容的章本来就不进清单，也不进集合；
 * 当前章自己没有内容时全部折叠。
 */
internal fun initialChapterCollapsed(chapters: List<Int>, currentChapter: Int): Set<Int> =
    chapters.filter { it != currentChapter }.toSet()

/**
 * 折叠切换（用户层·共享）：独立展开 / 折叠，**不做手风琴**——展开别的章不隐藏
 * 已展开的章（与目录顶层手风琴不同，这是用户明确定口）。
 */
internal fun toggleChapterCollapsed(collapsed: Set<Int>, chapter: Int): Set<Int> =
    if (chapter in collapsed) collapsed - chapter else collapsed + chapter

/** 折叠过滤（用户层·共享）：章标题行永远保留；被折叠章的行体移除。 */
internal fun <T : PanelChapterRow> collapsePanelRows(rows: List<T>, collapsed: Set<Int>): List<T> =
    if (collapsed.isEmpty()) rows else rows.filter { it.isHeader || it.chapter !in collapsed }

/**
 * 章节折叠/展开后的焦点下标（用户层·共享纯逻辑，笔记 / 修订同口径）：
 * - 原高亮行仍可见 → 跟着原行到新表里的下标；
 * - 原高亮行被折叠隐藏 → 回到它所属章的标题行（当前项的父项目）；
 * - 原来没有高亮 → 保持 null。
 *
 * [before] / [after] 是同源行的两张可见表（折叠切换前后），行对象沿用同一批实例。
 */
internal fun <T : PanelChapterRow> chapterToggleFocusIndex(
    before: List<T>,
    after: List<T>,
    activeIdx: Int?,
    collapsedChapter: Int,
): Int? {
    if (activeIdx == null) return null
    val active = before.getOrNull(activeIdx) ?: return null
    val same = after.indexOfFirst { it === active }
    if (same >= 0) return same
    after.indexOfFirst { it.isHeader && it.chapter == active.chapter }.let { if (it >= 0) return it }
    after.indexOfFirst { it.isHeader && it.chapter == collapsedChapter }.let { if (it >= 0) return it }
    return if (after.isEmpty()) null else activeIdx.coerceIn(0, after.lastIndex)
}

/** 章标题行的左右留白、三角按钮宽与标题间距：条目缩进要对齐标题文字，三个量共用。 */
private val HeaderSidePadding = 12.dp
private val HeaderCaretWidth = 36.dp
private val HeaderTitleGap = 6.dp

/**
 * 清单条目的左缩进（用户定口 2026-12-31）：有了可折叠章标题后，修订 / 笔记条目缩进到
 * 与章标题文字同一条左缘（留白 + 三角 + 间距），层级一眼可读。
 */
internal val PanelEntryIndent = HeaderSidePadding + HeaderCaretWidth + HeaderTitleGap

/**
 * 可折叠的章标题行（用户层）：笔记 / 修订清单共用。
 *
 * 左侧三角（▾/▸，与目录行同一字形）+ 章标题；点标题行本身同样展开 / 折叠。
 * 键盘导航与悬停和清单行同口径：[nav] / [index] 都是可见行号。
 */
@Composable
internal fun PanelChapterHeaderRow(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    palette: Palette,
    nav: PanelNav,
    index: Int,
) {
    val active = nav.isRowActive(index)
    // 与清单行同口径：禁默认 ripple，唯一高亮只走 activeIdx（悬停认领 / 键盘共用）。
    val clickSrc = remember { MutableInteractionSource() }
    Row(
        verticalAlignment = Alignment.Top,
        modifier = Modifier
            .fillMaxWidth()
            .background(if (active && LocalPanelFocusVisible.current) palette.rowActive else Color.Transparent)
            .clickable(interactionSource = clickSrc, indication = null, onClick = onToggle)
            .panelHover(nav, index)
            .padding(horizontal = HeaderSidePadding, vertical = 10.dp),
    ) {
        // 三角按钮与标题单行等高（标题 lineHeight 20.sp 转 dp，随系统字号缩放），
        // 与目录行的三角按钮同尺寸。
        val titleLine = 20.sp
        val toggleH = with(LocalDensity.current) { titleLine.toDp() }
        Box(contentAlignment = Alignment.Center, modifier = Modifier.width(HeaderCaretWidth).height(toggleH)) {
            Text(
                text = if (expanded) "▾" else "▸",
                color = palette.chevron,
                fontSize = 16.sp,
                lineHeight = titleLine,
                textAlign = TextAlign.Center,
            )
        }
        Text(
            text = title,
            color = palette.text,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            lineHeight = titleLine,
            softWrap = true,
            modifier = Modifier.padding(start = HeaderTitleGap).weight(1f),
        )
    }
}
