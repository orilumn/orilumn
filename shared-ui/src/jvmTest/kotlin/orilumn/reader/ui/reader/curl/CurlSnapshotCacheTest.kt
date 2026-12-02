package orilumn.reader.ui.reader.curl

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import orilumn.reader.ui.reader.RasterTexture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 翻页快照的跨翻页复用（见 [CurlSnapshotCache]）。
 *
 * 判据只有两条：
 * 1. **同一页、同一版覆盖层**必须跨翻页复用（不解码也认得出来：`bakedCount` 不涨）；
 * 2. 别的任何变化都必须重烤 —— 复用错的对象就是「动画里贴着上一页的字」。
 */
class CurlSnapshotCacheTest {

    private fun sheet(size: Int = 2) = CurlMeshTexture(
        texture = RasterTexture(ImageBitmap(size, size, ImageBitmapConfig.Argb8888, hasAlpha = false)),
        texLeft = 0f,
        texTop = 0f,
        uvScale = 0.5f,
    )

    /** 造一页纯色快照：用来验证 JPEG 往返后像素还在（不要求逐位相等）。 */
    private fun solidSheet(color: Color, size: Int = 64): CurlMeshTexture {
        val bmp = ImageBitmap(size, size, ImageBitmapConfig.Argb8888, hasAlpha = false)
        CanvasDrawScope().draw(
            density = Density(1f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = Canvas(bmp),
            size = Size(size.toFloat(), size.toFloat()),
        ) {
            drawRect(color)
        }
        return CurlMeshTexture(RasterTexture(bmp), 0f, 0f, uvScale = 0.5f)
    }

    private fun CurlPageImages.withPage(chapterStart: String = "ch:1-2") = apply {
        page = RasterTexture(ImageBitmap(120, 160, ImageBitmapConfig.Argb8888, hasAlpha = false))
        overlay = RasterTexture(ImageBitmap(120, 160, ImageBitmapConfig.Argb8888, hasAlpha = true), 1)
        contentKey = chapterStart
        overlayKey = "notes=0;page=3"
    }

    @Test
    fun `同一页取到同一版快照`() {
        val cache = CurlSnapshotCache()
        cache.put("k", solidSheet(Color.Red))
        val got = cache.get("k")
        assertNotNull(got)
        assertEquals(64, got!!.texture.image.width)
        assertEquals("采样倍率必须跟着快照回传", 0.5f, got.uvScale)
        assertEquals(1, cache.hits)
        assertEquals(0, cache.misses)
    }

    @Test
    fun `JPEG 往返后像素仍在`() {
        val cache = CurlSnapshotCache()
        cache.put("k", solidSheet(Color.Red))
        val decoded = cache.get("k")!!.texture.image
        val pixel = decoded.toPixelMap()[decoded.width / 2, decoded.height / 2]
        // q92 的有损在原色上只有个位数偏差；这里放宽到 30，只证明「不是一张空/黑图」。
        assertTrue("红通道应保持", abs(pixel.red * 255f - 255f) < 30f)
        assertTrue("绿通道应接近 0", pixel.green * 255f < 30f)
        assertTrue("蓝通道应接近 0", pixel.blue * 255f < 30f)
    }

    @Test
    fun `未命中返回 null`() {
        val cache = CurlSnapshotCache()
        assertNull(cache.get("k"))
        assertEquals(1, cache.misses)
    }

    @Test
    fun `超出容量按最近最少使用淘汰`() {
        val cache = CurlSnapshotCache(capacity = 2)
        cache.put("a", sheet(2))
        cache.put("b", sheet(3))
        // 碰一下 a：它变成最近使用，被淘汰的应该是 b。
        assertEquals(2, cache.get("a")!!.texture.image.width)
        cache.put("c", sheet(4))
        assertEquals(2, cache.size)
        assertEquals(2, cache.get("a")!!.texture.image.width)
        assertEquals(4, cache.get("c")!!.texture.image.width)
        assertNull(cache.get("b"))
    }

    @Test
    fun `同键再放替换旧值`() {
        val cache = CurlSnapshotCache()
        cache.put("k", sheet(2))
        cache.put("k", sheet(3))
        assertEquals(1, cache.size)
        assertEquals(3, cache.get("k")!!.texture.image.width)
    }

    @Test
    fun `页身份与覆盖层签名都进键 任一变都重烤`() {
        val cache = CurlSnapshotCache()
        val bake = CurlPageBake(cache)
        val images = CurlPageImages(cache).withPage()
        // 页 120×160 → 面积 19200 < 8MP：默认全分辨率快照，不进共享缓存。
        assertNotNull(bake.textureOf(images, 120f, 160f, 0xFFFFFFFF.toInt(), 0f, 0f))
        assertEquals(0, cache.size)

        // 显式给降采样（巨屏口径）才进共享缓存：整页原样的快照不走缓存。
        val first = bake.textureOf(images, 120f, 160f, 0xFFFFFFFF.toInt(), 0f, 0f, scale = 0.5f)
        assertEquals(1, cache.size)
        val again = bake.textureOf(images, 120f, 160f, 0xFFFFFFFF.toInt(), 0f, 0f, scale = 0.5f)
        assertSame("同一页同一版覆盖层、同一次翻页必须复用同一张", first, again)

        // 覆盖层签名一变（改了旁注 / 页码），同一页也必须重烤。
        images.overlayKey = "notes=1;page=3"
        val rebaked = bake.textureOf(images, 120f, 160f, 0xFFFFFFFF.toInt(), 0f, 0f, scale = 0.5f)
        assertNotSame(rebaked, first)
    }

    @Test
    fun `下一次翻页命中缓存 不再重烤`() {
        val cache = CurlSnapshotCache()
        val images = CurlPageImages(cache).withPage()
        val firstFlip = CurlPageBake(cache)
        firstFlip.textureOf(images, 120f, 160f, 0xFFFFFFFF.toInt(), 0f, 0f, scale = 0.5f)
        assertEquals("第一次要烤", 1, firstFlip.bakedCount)
        firstFlip.clear()

        // 第二次翻页是新实例（两个页槽各自一份 bake），拿到的必须是缓存里那张。
        val nextFlip = CurlPageBake(cache)
        val reused = nextFlip.textureOf(images, 120f, 160f, 0xFFFFFFFF.toInt(), 0f, 0f, scale = 0.5f)
        assertNotNull(reused)
        assertEquals("跨翻页命中，不该再烤", 0, nextFlip.bakedCount)
        assertEquals(1, cache.hits)
    }

    @Test
    fun `没有页身份时不进共享缓存`() {
        val cache = CurlSnapshotCache()
        val bake = CurlPageBake(cache)
        val images = CurlPageImages(cache).apply {
            page = RasterTexture(ImageBitmap(120, 160, ImageBitmapConfig.Argb8888, hasAlpha = false))
        }
        bake.textureOf(images, 120f, 160f, 0xFFFFFFFF.toInt(), 0f, 0f, scale = 0.5f)
        assertEquals("封面这类没有页身份的槽不该占缓存", 0, cache.size)
    }
}
