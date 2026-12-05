package orilumn.reader.engine.laying

import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 渲染层：[BoxDrawer.drawOnPage] 页带裁剪按箱子起止分别处理 —— 在本页内结束/开始的箱子
 * 保留完整 border-box（padding 在内、margin 永不进底），只有撕裂延续才按行带裁剪。
 * 章末块底 padding 明明有页空间却被裁掉即此回归。
 */
class BoxDrawerPageBandTest {

    private fun box(
        top: Int, bottom: Int, first: Int, lastExclusive: Int, bg: String = "#4debffff",
    ): LayoutBox {
        val b = LayoutBox(
            el = null,
            style = ComputedStyle(fontSizePx = 16f, lineHeightRatio = 1.5f, backgroundColorHex = bg),
            contentLeft = 0, contentWidth = 600,
        )
        b.contentTop = top
        b.contentBottom = bottom
        b.firstLineIndex = first
        b.lastLineExclusive = lastExclusive
        return b
    }

    @Test
    fun `ended box keeps bottom padding past the line band`() {
        // 章末块：行止于 187，盒底（含 padding）196；页行带只到 187。
        val b = box(top = 134, bottom = 196, first = 3, lastExclusive = 5)
        val rs = BoxDrawer.drawOnPage(listOf(b), 0, 5, 0, 187)
            .filter { it.kind == DrawKind.BACKGROUND }
        assertEquals(1, rs.size)
        assertEquals(134, rs[0].top)
        assertEquals(196, rs[0].bottom)
    }

    @Test
    fun `torn continuation is still cut at the band`() {
        // 撕裂块（止于页后）：底仍裁到行带，不向邻页漏底。
        val b = box(top = 100, bottom = 400, first = 2, lastExclusive = 9)
        val rs = BoxDrawer.drawOnPage(listOf(b), 0, 5, 0, 187)
            .filter { it.kind == DrawKind.BACKGROUND }
        assertEquals(1, rs.size)
        assertEquals(187, rs[0].bottom)
    }

    @Test
    fun `started box keeps top padding above the line band`() {
        // 页首起块：顶 padding 不裁（行带从首行顶算起，盒顶在其上）。
        val b = box(top = 9, bottom = 152, first = 0, lastExclusive = 3)
        val rs = BoxDrawer.drawOnPage(listOf(b), 0, 5, 54, 300)
            .filter { it.kind == DrawKind.BACKGROUND }
        assertEquals(1, rs.size)
        assertEquals(9, rs[0].top)
    }

    @Test
    fun `torn start from previous page is still cut at the band`() {
        // 上页延续下来的块（首行在页前）：顶仍裁到行带。
        val b = box(top = 9, bottom = 152, first = 2, lastExclusive = 7)
        val rs = BoxDrawer.drawOnPage(listOf(b), 5, 9, 54, 300)
            .filter { it.kind == DrawKind.BACKGROUND }
        assertEquals(1, rs.size)
        assertEquals(54, rs[0].top)
    }

    @Test
    fun `margins are never painted`() {
        // 扩展上限就是 border-box（contentTop/Bottom），外边距不可能进底。
        val b = box(top = 134, bottom = 196, first = 3, lastExclusive = 5)
        val rs = BoxDrawer.drawOnPage(listOf(b), 0, 5, 0, 187)
            .filter { it.kind == DrawKind.BACKGROUND }
        assertTrue(rs.all { it.top >= 134 && it.bottom <= 196 })
    }

    @Test
    fun `body background image is marked pageFill but its color is dropped`() {
        // CSS 2.1 §14.2：body 背景图传播到画布 —— 渲染层据此铺满整页，而不是 body 那点内容高。
        // 底色不传播：页面底色永远归阅读主题（否则透明底的书页插图会把书写的灰底透出来）。
        val body = LayoutBox(
            el = MarkupElement("body", emptyMap()),
            style = ComputedStyle(
                fontSizePx = 16f, lineHeightRatio = 1.5f,
                backgroundColorHex = "#4debffff",
                backgroundImageUrl = "ink.png",
            ),
            contentLeft = 0, contentWidth = 600,
        ).apply {
            contentTop = 0
            contentBottom = 40
            firstLineIndex = 0
            lastLineExclusive = 5
        }
        val rs = BoxDrawer.drawOnPage(listOf(body), 0, 5, 0, 900).filter { it.kind == DrawKind.BACKGROUND }
        val fill = rs.single()
        assertTrue("body 背景图必须铺满整页", fill.pageFill)
        assertEquals("body 的 background-color 不得画到页面上", BoxDrawer.TRANSPARENT_HEX, fill.colorHex)
        assertEquals("body 背景图必须保留", "ink.png", fill.bgImage?.url)

        // 非根盒（同几何、只是标签不同）不得带标记，底色与背景图仍按盒几何画。
        val inner = LayoutBox(
            el = MarkupElement("div", emptyMap()),
            style = ComputedStyle(fontSizePx = 16f, lineHeightRatio = 1.5f, backgroundColorHex = "#4debffff"),
            contentLeft = 0, contentWidth = 600,
        ).apply {
            contentTop = 0
            contentBottom = 40
            firstLineIndex = 0
            lastLineExclusive = 5
        }
        val innerRects = BoxDrawer.drawOnPage(listOf(inner), 0, 5, 0, 900).filter { it.kind == DrawKind.BACKGROUND }
        val innerRect = innerRects.single()
        assertTrue(innerRect.pageFill.not())
        assertEquals("其他元素的背景色照画", "#4debffff", innerRect.colorHex)
    }

    @Test
    fun `body color alone is never painted`() {
        // 书里 body 只写了 background-color：页面整块留给阅读器背景，不铺透明/灰色块。
        val body = LayoutBox(
            el = MarkupElement("body", emptyMap()),
            style = ComputedStyle(fontSizePx = 16f, lineHeightRatio = 1.5f, backgroundColorHex = "#ffe6e6e6"),
            contentLeft = 0, contentWidth = 600,
        ).apply {
            contentTop = 0
            contentBottom = 40
            firstLineIndex = 0
            lastLineExclusive = 5
        }
        assertTrue(
            "body 的 background-color 不得出任何绘制指令",
            BoxDrawer.drawOnPage(listOf(body), 0, 5, 0, 900).none { it.kind == DrawKind.BACKGROUND },
        )
    }
}
