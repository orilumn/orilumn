package orilumn.reader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 页码右沿 = 右边距，但不少于 1em（em = 正文字号）。
 *
 * 边距是每本书可调的（允许 0 = 全幅正文）；下限保证边距 0 时页码不贴到屏幕边上。
 */
class PageNumberEndInsetTest {
    @Test
    fun `zero margin is lifted to one em`() {
        // 正文 45px ⇒ 1em = 45px。
        assertEquals(45f, pageNumberEndInsetOf(marginRightPx = 0f, bodyFontPx = 45f), 0.001f)
    }

    @Test
    fun `margin above one em wins`() {
        // 默认 50dp @2.5 = 125px > 45px：位置与旧版一致。
        assertEquals(125f, pageNumberEndInsetOf(marginRightPx = 125f, bodyFontPx = 45f), 0.001f)
    }

    @Test
    fun `one em follows the reader font size`() {
        assertEquals(60f, pageNumberEndInsetOf(marginRightPx = 10f, bodyFontPx = 60f), 0.001f)
    }
}
