package orilumn.reader.engine.skia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阅读主题对整页底色的取舍（`withReaderPageColor`）：
 *  - 原书设置 ⇒ 保留书里 `body` 的整页底色；
 *  - 具体阅读主题 ⇒ 只把 `pageFill` 的填充色清零，背景图保留；
 *  - 非整页填充（普通盒背景）一律不动。
 */
class PageBackgroundReaderColorTest {

    private fun fill(argb: Int = 0xFFE6E6E6.toInt(), bg: String? = "bg.png") =
        PageBackground(
            left = 0, yTop = 0, yBottom = 100, right = 600,
            argb = argb, bgSrc = bg, pageFill = true,
        )

    private fun card() = PageBackground(
        left = 10, yTop = 20, yBottom = 40, right = 300,
        argb = 0xFF123456.toInt(),
    )

    @Test
    fun `original reading theme keeps the book page color`() {
        val input = listOf(fill())
        val out = input.withReaderPageColor(useBookPageColor = true)
        assertEquals(input, out)
    }

    @Test
    fun `explicit reading theme drops only the page fill color and keeps the image`() {
        val dropped = listOf(fill()).withReaderPageColor(useBookPageColor = false).single()
        assertEquals("整页底色清零", 0, dropped.argb)
        assertEquals("背景图保留", "bg.png", dropped.bgSrc)
        assertTrue(dropped.pageFill)
    }

    @Test
    fun `non page fill backgrounds are untouched`() {
        val out = listOf(card()).withReaderPageColor(useBookPageColor = false).single()
        assertEquals("普通盒背景不受阅读主题影响", 0xFF123456.toInt(), out.argb)
    }
}
