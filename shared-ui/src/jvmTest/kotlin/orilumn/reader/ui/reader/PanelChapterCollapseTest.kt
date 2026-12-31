package orilumn.reader.ui.reader

import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.revision.TextRevision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 面板章折叠与分组的纯逻辑（笔记 / 修订清单共用）：不依赖 Compose 与数据库。 */
class PanelChapterCollapseTest {

    private fun ann(chapter: Int, start: Int, id: Long = start.toLong()) = Annotation(
        id = id,
        bookId = 1,
        chapter = chapter,
        charStart = start,
        charEnd = start + 2,
        kind = AnnotationKind.Highlight,
    )

    private fun rev(chapter: Int, start: Int, id: Long = start.toLong()) = TextRevision(
        id = id,
        bookId = 1,
        chapter = chapter,
        charStart = start,
        charEnd = start + 1,
        text = "x",
    )

    @Test
    fun initialCollapseExpandsOnlyCurrentChapter() {
        assertEquals(setOf(0, 2), initialChapterCollapsed(listOf(0, 1, 2), 1))
        // 当前章自己没有内容：全部折叠。
        assertEquals(setOf(0, 1), initialChapterCollapsed(listOf(0, 1), 5))
        assertEquals(emptySet<Int>(), initialChapterCollapsed(emptyList(), 0))
    }

    @Test
    fun toggleIsIndependentWithoutAccordion() {
        var collapsed = initialChapterCollapsed(listOf(0, 1, 2), 0) // {1, 2}
        collapsed = toggleChapterCollapsed(collapsed, 1) // 展开第 1 章
        assertEquals(setOf(2), collapsed)
        // 再展开第 2 章：已展开的章不隐藏（与目录顶层手风琴不同）。
        collapsed = toggleChapterCollapsed(collapsed, 2)
        assertEquals(emptySet<Int>(), collapsed)
        collapsed = toggleChapterCollapsed(collapsed, 0) // 折回第 0 章
        assertEquals(setOf(0), collapsed)
        collapsed = toggleChapterCollapsed(collapsed, 0) // 再展开
        assertEquals(emptySet<Int>(), collapsed)
    }

    @Test
    fun collapseFilterKeepsHeadersAndDropsCollapsedChapterItems() {
        val rows = buildAnnotationRows(
            listOf(ann(0, 1), ann(0, 3, id = 2), ann(1, 5, id = 3)),
            emptyMap(),
        )
        val shown = collapsePanelRows(rows, setOf(0))
        // 第 0 章标题行保留（展开入口），它的两条行体移除；第 1 章标题 + 行体保留。
        assertEquals(3, shown.size)
        assertEquals(0, (shown[0] as AnnotationPanelRow.Header).chapter)
        assertEquals(1, (shown[1] as AnnotationPanelRow.Header).chapter)
        assertEquals(3L, (shown[2] as AnnotationPanelRow.Item).annotation.id)
        // 折叠集合为空 = 原样。
        assertEquals(rows, collapsePanelRows(rows, emptySet()))
    }

    @Test
    fun chapterToggleFocusFollowsRowAndFallsBackToParentHeader() {
        val rows = buildAnnotationRows(
            listOf(ann(0, 1), ann(0, 3, id = 2), ann(1, 5, id = 3)),
            emptyMap(),
        )
        val before = collapsePanelRows(rows, setOf(1))
        // 折叠第 0 章：焦点在它的章节条目上 → 回到第 0 章标题行（父项目）。
        val afterCollapse0 = collapsePanelRows(rows, setOf(0, 1))
        assertEquals(0, chapterToggleFocusIndex(before, afterCollapse0, activeIdx = 1, collapsedChapter = 0))
        // 折叠上方章时，下面另一章的条目仍可见 → 跟着原行到新下标（不只是原下标）。
        val beforeTwo = collapsePanelRows(rows, emptySet())
        val afterCollapse0Only = collapsePanelRows(rows, setOf(0))
        // beforeTwo: h0(0), i0a(1), i0b(2), h1(3), i1(4)；i1=4 -> after: h0(0), h1(1), i1(2)
        assertEquals(2, chapterToggleFocusIndex(beforeTwo, afterCollapse0Only, activeIdx = 4, collapsedChapter = 0))
        // 展开上方章：下面的当前行下标往后顺延。
        assertEquals(4, chapterToggleFocusIndex(afterCollapse0Only, beforeTwo, activeIdx = 2, collapsedChapter = 0))
        // 没有高亮 → 仍为 null。
        assertEquals(null, chapterToggleFocusIndex(before, afterCollapse0, activeIdx = null, collapsedChapter = 0))
    }

    @Test
    fun revisionRowsGroupByChapterWithContentOnly() {
        val revisions = listOf(rev(1, 5), rev(1, 9, id = 2), rev(3, 1, id = 3))
        val rows = buildRevisionRows(revisions, mapOf(1 to "第二章"))

        assertEquals(5, rows.size)
        assertEquals("第二章", (rows[0] as RevisionPanelRow.Header).title)
        assertEquals(1, (rows[0] as RevisionPanelRow.Header).chapter)
        // 没有修订的章（0）不产出标题行；缺项目录回退「第 N 章」。
        assertEquals("第 4 章", (rows[3] as RevisionPanelRow.Header).title)
        assertEquals(3, (rows[3] as RevisionPanelRow.Header).chapter)
        assertEquals(
            revisions,
            rows.filterIsInstance<RevisionPanelRow.Item>().map { it.revision },
        )
        assertTrue(rows.filterIsInstance<RevisionPanelRow.Header>().none { it.chapter == 0 })
    }

    @Test
    fun chapterTitleFallsBackToChapterNumber() {
        assertEquals("第一章", chapterTitleOrFallback(0, mapOf(0 to "第一章")))
        assertEquals("第 3 章", chapterTitleOrFallback(2, emptyMap()))
    }
}
