package orilumn.reader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 侧边清单面板键盘导航的纯逻辑（整页翻页落点 / 书签焦点环 / 笔记筛选环）。 */
class PanelNavTest {

    @Test
    fun pagePanelTarget_forwardStartsNextPageAtTop() {
        assertEquals(PanelPageTarget(3, 3), panelPageTarget(listOf(0, 1, 2), 10, 1))
        // 已到末页：焦点与视口都钳到末行，不越界。
        assertEquals(PanelPageTarget(9, 9), panelPageTarget(listOf(7, 8, 9), 10, 1))
    }

    @Test
    fun pagePanelTarget_backwardEndsPreviousPageAtBottom() {
        assertEquals(PanelPageTarget(2, 0), panelPageTarget(listOf(3, 4, 5), 10, -1))
        assertEquals(PanelPageTarget(5, 3), panelPageTarget(listOf(6, 7, 8), 10, -1))
        // 已在页首：焦点与视口都钳到首行。
        assertEquals(PanelPageTarget(0, 0), panelPageTarget(listOf(0, 1, 2), 10, -1))
    }

    @Test
    fun pagePanelTarget_ignoresInvalidInputAndOutOfRangeIndices() {
        assertNull(panelPageTarget(emptyList(), 10, 1))
        assertNull(panelPageTarget(listOf(0, 1), 0, 1))
        assertNull(panelPageTarget(listOf(0, 1), 10, 0))
        assertNull(panelPageTarget(listOf(-1, 99), 10, 1))
        assertEquals(PanelPageTarget(1, 1), panelPageTarget(listOf(-1, 0), 10, 1))
    }

    @Test
    fun resolveFrom_wrapCyclesThroughRangeAndSkipsDisabled() {
        assertEquals(0, PanelNav.resolveFrom(5, 1, 5, { true }, wrap = true))
        assertEquals(4, PanelNav.resolveFrom(-1, -1, 5, { true }, wrap = true))
        assertEquals(2, PanelNav.resolveFrom(5, 1, 5, { it >= 2 }, wrap = true))
        assertEquals(3, PanelNav.resolveFrom(-1, -1, 5, { it != 4 }, wrap = true))
        // lo：只在 [lo, count) 内循环。
        assertEquals(4, PanelNav.resolveFrom(1, -1, 5, { true }, lo = 2, wrap = true))
        assertEquals(2, PanelNav.resolveFrom(5, 1, 5, { true }, lo = 2, wrap = true))
        assertNull(PanelNav.resolveFrom(4, 1, 5, { false }, wrap = true))
    }

    @Test
    fun stepBookmarkFocus_cyclesThroughAddButtonAndRows() {
        // 环序：添加书签按钮（-1）在列表首行之前，列表行依次排在后面，首尾回绕。
        assertEquals(BookmarkAddFocus, stepBookmarkFocus(0, 3, forward = false))
        assertEquals(2, stepBookmarkFocus(BookmarkAddFocus, 3, forward = false))
        assertEquals(0, stepBookmarkFocus(BookmarkAddFocus, 3, forward = true))
        assertEquals(BookmarkAddFocus, stepBookmarkFocus(2, 3, forward = true))
        assertEquals(1, stepBookmarkFocus(0, 3, forward = true))
        assertEquals(1, stepBookmarkFocus(2, 3, forward = false))
        // 只有一条书签时，按钮与那条书签来回切。
        assertEquals(0, stepBookmarkFocus(BookmarkAddFocus, 1, forward = true))
        assertEquals(BookmarkAddFocus, stepBookmarkFocus(0, 1, forward = true))
        // 列表为空时只剩添加书签按钮。
        assertEquals(BookmarkAddFocus, stepBookmarkFocus(BookmarkAddFocus, 0, forward = true))
        assertEquals(BookmarkAddFocus, stepBookmarkFocus(0, 0, forward = false))
    }

    @Test
    fun stepAnnotationFilter_cyclesAllFiltersBothWays() {
        assertEquals(AnnotationFilter.Highlight, stepAnnotationFilter(AnnotationFilter.All, true))
        assertEquals(AnnotationFilter.Underline, stepAnnotationFilter(AnnotationFilter.Highlight, true))
        assertEquals(AnnotationFilter.Note, stepAnnotationFilter(AnnotationFilter.Underline, true))
        assertEquals(AnnotationFilter.All, stepAnnotationFilter(AnnotationFilter.Note, true))
        assertEquals(AnnotationFilter.Note, stepAnnotationFilter(AnnotationFilter.All, false))
        assertEquals(AnnotationFilter.All, stepAnnotationFilter(AnnotationFilter.Highlight, false))
        assertEquals(AnnotationFilter.Highlight, stepAnnotationFilter(AnnotationFilter.Underline, false))
        assertEquals(AnnotationFilter.Underline, stepAnnotationFilter(AnnotationFilter.Note, false))
    }

    @Test
    fun stepAnnotationLayer_movesAcrossHeaderFilterListAndClampsEnds() {
        // 三层：页签行 ↔ 筛选行 ↔ 笔记列表；上下到头停在边界，不跨出面板。
        assertEquals(
            AnnotationPanelLayer.Filter,
            stepAnnotationLayer(AnnotationPanelLayer.Header, down = true, hasFilter = true),
        )
        assertEquals(
            AnnotationPanelLayer.List,
            stepAnnotationLayer(AnnotationPanelLayer.Filter, down = true, hasFilter = true),
        )
        assertEquals(
            AnnotationPanelLayer.List,
            stepAnnotationLayer(AnnotationPanelLayer.List, down = true, hasFilter = true),
        )
        assertEquals(
            AnnotationPanelLayer.Filter,
            stepAnnotationLayer(AnnotationPanelLayer.List, down = false, hasFilter = true),
        )
        assertEquals(
            AnnotationPanelLayer.Header,
            stepAnnotationLayer(AnnotationPanelLayer.Filter, down = false, hasFilter = true),
        )
        assertEquals(
            AnnotationPanelLayer.Header,
            stepAnnotationLayer(AnnotationPanelLayer.Header, down = false, hasFilter = true),
        )
        // 没有筛选行（加载中）时页签行直接与列表相邻。
        assertEquals(
            AnnotationPanelLayer.List,
            stepAnnotationLayer(AnnotationPanelLayer.Header, down = true, hasFilter = false),
        )
        assertEquals(
            AnnotationPanelLayer.Header,
            stepAnnotationLayer(AnnotationPanelLayer.List, down = false, hasFilter = false),
        )
    }

    @Test
    fun annotationFilterKey_mapsEachFilterRoundTrip() {
        for (f in AnnotationFilter.entries) {
            assertEquals(f, annotationFilterOfKey(annotationFilterKey(f)))
        }
        assertNull(annotationFilterOfKey("filter:Unknown"))
        assertNull(annotationFilterOfKey("tab:Annotations"))
        assertNull(annotationFilterOfKey(null))
    }
}
