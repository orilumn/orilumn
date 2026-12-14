package orilumn.reader.engine.skia

import orilumn.reader.engine.css.Edges
import orilumn.reader.engine.css.TextAlign
import orilumn.reader.engine.laying.InlineBoxRun
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color
import org.jetbrains.skia.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 原文高亮 / 划线在**紧接其后开始的行内盒**处收边。
 *
 * 行内盒的左侧横向内缩（`margin/padding/border`）记在 `start - 1` 那个字的 advance 上，于是
 * 「到盒前一个字为止」的装饰会把盒的左内边距一起圈进去。批注就是这样一个带底色的行内盒：
 * 读者报「原文高亮压进批注底色一截，两片底色叠出一条竖带」。
 *
 * 锁两件事：装饰画出来的右缘与**没有这个盒时**一致（盒的 padding 不算进前一个字）；像素上
 * 高亮不得盖住盒左内边距区域。
 */
class DecorEndAtPaddedBoxTest {

    private val pad = 8f
    private val highlight = 0x800000FF.toInt()

    private fun line(withBox: Boolean, withDecor: Boolean): DrawLine {
        val boxes = if (withBox) {
            listOf(
                InlineBoxRun(
                    start = 2,
                    endExclusive = 3,
                    bgHex = "#00FF00",
                    padding = Edges(left = pad, right = pad),
                    fontSizePx = 16f,
                ),
            )
        } else {
            emptyList()
        }
        // 高亮覆盖前两个字（`[0, 2)`），批注盒从第三个字（= 高亮末尾）开始。
        val decor = if (withDecor) {
            listOf(DecorRange(0, 2, DecorKind.BACKGROUND, highlight))
        } else {
            emptyList()
        }
        return DrawLine(
            text = "甲乙丙",
            range = 0..2,
            yTop = 0,
            yBottom = 40,
            alignment = TextAlign.LEFT,
            fontSizePx = 16f,
            lineHeightRatio = 2f,
            tag = "p",
            families = emptyList(),
            weight = 400,
            italic = false,
            monospace = false,
            letterSpacingEm = 0f,
            lineWidthPx = 400,
            inlineBoxRuns = boxes,
            decorRuns = decor,
        )
    }

    private fun render(withBox: Boolean, withDecor: Boolean): Bitmap {
        val bmp = Bitmap()
        bmp.allocN32Pixels(400, 60, true)
        val canvas = Canvas(bmp)
        canvas.clear(Color.WHITE)
        LineWindowDrawer().drawLines(
            canvas,
            20f,
            listOf(line(withBox, withDecor)),
            Rect.makeXYWH(0f, 0f, 400f, 60f),
        )
        return bmp
    }

    /** 最左的**纯**绿列（-1 = 没有）。高亮半透明压在绿色上会变成别的颜色。 */
    private fun leftmostGreen(bmp: Bitmap): Int {
        val px = requireNotNull(bmp.peekPixels())
        for (x in 0 until bmp.width) {
            for (y in 0 until bmp.height) {
                if (px.getColor(x, y) == Color.GREEN) return x
            }
        }
        return -1
    }

    @Test
    fun `高亮不盖住紧接其后开始的批注盒左内边距`() {
        val plain = leftmostGreen(render(withBox = true, withDecor = false))
        val tinted = leftmostGreen(render(withBox = true, withDecor = true))
        assertTrue("批注盒必须画出来：plain=$plain", plain >= 0)
        assertTrue(
            "高亮压进了批注盒左内边距：无高亮时绿色起点=$plain，有高亮时=$tinted",
            abs(tinted - plain) <= 1,
        )
    }

    @Test
    fun `选区矩形在批注盒前收边，不把盒的左内边距算进原文`() {
        val plain = LineWindowDrawer()
            .decorRects(listOf(line(withBox = false, withDecor = false)), 0, 0..1)
            .single()
        val withBox = LineWindowDrawer()
            .decorRects(listOf(line(withBox = true, withDecor = false)), 0, 0..1)
            .single()
        assertEquals(
            "盒的左内边距算进了原文选区矩形：plain=${plain.right} withBox=${withBox.right}",
            plain.right,
            withBox.right,
            0.01f,
        )
    }
}
