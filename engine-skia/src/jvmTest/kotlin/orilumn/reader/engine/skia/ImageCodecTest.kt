package orilumn.reader.engine.skia

import org.jetbrains.skia.Color
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageCodecTest {

    /** 生成一张纯色 PNG 作测试样本（不依赖仓库静态资源）。 */
    private fun pngBytes(w: Int, h: Int): ByteArray {
        val surface = Surface.makeRasterN32Premul(w, h)
        surface.canvas.drawRect(
            Rect.makeWH(w.toFloat(), h.toFloat()),
            Paint().apply { color = Color.makeRGB(200, 30, 30) },
        )
        val data = surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG, 100)!!
        return data.bytes
    }

    @Test
    fun probeBoundsReadsHeaderOnly() {
        assertEquals(64 to 48, ImageCodec.probeBounds(pngBytes(64, 48)))
    }

    @Test
    fun decodeMatchesEncodedSize() {
        val d = ImageCodec.decode(pngBytes(32, 24)) ?: error("decode failed")
        assertEquals(32, d.width)
        assertEquals(24, d.height)
        assertEquals(24, d.image.height)
    }

    @Test
    fun decodeScaledDownsamplesToExactWidth() {
        val d = ImageCodec.decodeScaled(pngBytes(128, 64), 32) ?: error("decode failed")
        assertEquals(32, d.width)
        assertEquals(16, d.height)
    }

    /**
     * 只缩不放：`targetWidth` 大于源宽时返回全量解码结果。
     *
     * 旧契约是「放大到 targetWidth 精确宽」（见 [decodeScaled] KDoc）。改判理由：源图没有的
     * 细节放大只是伪造像素，而 8.6× 放大一张 569×245 小图 = 41 MB / 409 ms 纯浪费；绘制侧
     * `drawImageRect(源尺寸 → used 尺寸)` 不要求两者相等，放大没有视觉回报。
     */
    @Test
    fun decodeScaledNeverUpscales() {
        val d = ImageCodec.decodeScaled(pngBytes(8, 8), 24) ?: error("decode failed")
        assertEquals(8, d.width)
        assertEquals(8, d.height)
    }

    @Test
    fun decodeScaledZeroTargetIsFullDecode() {
        val d = ImageCodec.decodeScaled(pngBytes(16, 8), 0) ?: error("decode failed")
        assertEquals(16, d.width)
        assertEquals(8, d.height)
    }

    @Test
    fun decodeScaledExactWidthIsPassthrough() {
        val d = ImageCodec.decodeScaled(pngBytes(16, 8), 16) ?: error("decode failed")
        assertEquals(16, d.width)
        assertEquals(8, d.height)
    }

    @Test
    fun garbageBytesReturnNull() {
        assertNull(ImageCodec.probeBounds(ByteArray(8)))
        assertNull(ImageCodec.decode(byteArrayOf(0, 1, 2, 3, 4)))
        assertNull(ImageCodec.decodeScaled(ByteArray(4), 32))
    }

    @Test
    fun encodePngRoundTrips() {
        val bytes = pngBytes(48, 32)
        val decoded = ImageCodec.decode(bytes) ?: error("decode failed")
        val encoded = ImageCodec.encodePng(decoded.image) ?: error("encode failed")
        assertTrue(encoded.isNotEmpty())
        val reprobed = ImageCodec.probeBounds(encoded) ?: error("reprobe failed")
        assertEquals(48 to 32, reprobed)
    }

    @Test
    fun encodeJpegRoundTrips() {
        val decoded = ImageCodec.decode(pngBytes(48, 32)) ?: error("decode failed")
        val encoded = ImageCodec.encodeJpeg(decoded.image) ?: error("encode failed")
        assertTrue(encoded.isNotEmpty())
        assertEquals(48 to 32, ImageCodec.probeBounds(encoded))
    }
}