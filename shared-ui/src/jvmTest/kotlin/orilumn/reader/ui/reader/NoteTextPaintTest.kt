package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import orilumn.reader.engine.skia.NoteTextLayout
import orilumn.reader.engine.skia.NoteTextSpec
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖层旁注文字的落墨接缝：引擎出的行必须真的画到 Compose 画布上。
 *
 * 这条测的是**平台缝**（桌面 `nativeCanvas` 直画 skia），断行 / 截断 / 字距由
 * `NoteTextLayoutTest` 覆盖。像素判据只问「有没有墨」，不问字形细节——字形随机器字库变。
 */
class NoteTextPaintTest {

    @Test
    fun drawsEngineLinesIntoComposeCanvas() {
        val w = 240
        val h = 80
        val spec = NoteTextSpec(families = emptyList())
        val draw = NoteTextLayout.drawLines(
            spec = spec,
            text = "批注文字",
            fontPx = 20f,
            lineHeightRatio = 1.38f,
            widthPx = w - 20,
            maxLines = 2,
            inkArgb = 0xFF000000.toInt(),
        )
        val image = ImageBitmap(w, h, ImageBitmapConfig.Argb8888, hasAlpha = true)
        CanvasDrawScope().draw(
            density = Density(1f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = Canvas(image),
            size = Size(w.toFloat(), h.toFloat()),
        ) {
            drawNoteTextLines(
                lines = draw.lines,
                leftPx = 10f,
                topPx = 10f,
                widthPx = w - 20,
                heightPx = draw.heightPx,
            )
        }
        val pixels = IntArray(w * h)
        image.readPixels(pixels)
        assertTrue("旁注文字应当画出了墨迹", pixels.any { (it ushr 24) != 0 })
    }

    /**
     * 合并批注（方案 §3.5）：框是两段拼成的 L 形，文字按段续排——两段各自的框里都要有墨，
     * 不能只画第一段、也不能把整句都挤在第一段的宽度里。
     */
    @Test
    fun drawsBothSegmentsOfAMergedNote() {
        val w = 240
        val h = 120
        val segments = listOf(
            NoteSlotSegment(0, androidx.compose.ui.geometry.Rect(40f, 10f, 140f, 40f), lines = 1, chars = 3),
            NoteSlotSegment(1, androidx.compose.ui.geometry.Rect(40f, 40f, 200f, 70f), lines = 1, chars = 3),
        )
        val bubble = NoteBubble(
            annotationId = 1L,
            text = "批注文字六个",
            leftPx = 40f,
            topPx = 10f,
            widthPx = 160f,
            maxLines = 2,
            argb = 0xFF3366CC.toInt(),
            fontPx = 20f,
            heightPx = 60f,
            segments = segments,
        )
        val style = PageOverlayStyle(
            fgArgb = 0xFF000000.toInt(),
            pageBgArgb = 0xFFFFFFFF.toInt(),
            showBorder = false,
            showBackground = false,
            textSameColor = false,
        )
        val image = ImageBitmap(w, h, ImageBitmapConfig.Argb8888, hasAlpha = true)
        CanvasDrawScope().draw(
            density = Density(1f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = Canvas(image),
            size = Size(w.toFloat(), h.toFloat()),
        ) {
            drawNoteBubbles(listOf(bubble), style)
        }
        val pixels = IntArray(w * h)
        image.readPixels(pixels)
        fun inkIn(y0: Int, y1: Int): Int = (y0 until y1).sumOf { y ->
            (40 until 200).count { x -> (pixels[y * w + x] ushr 24) != 0 }
        }
        assertTrue("第一段要落墨", inkIn(10, 40) > 0)
        assertTrue("第二段也要落墨（文字续排下去）", inkIn(40, 70) > 0)
        assertTrue("框外不该有墨", inkIn(70, h) == 0 && inkIn(0, 10) == 0)
    }
}
