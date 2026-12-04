package orilumn.reader.engine.skia

import orilumn.reader.engine.css.BackgroundPosition
import orilumn.reader.engine.css.BackgroundRepeat
import orilumn.reader.engine.css.BackgroundSize
import orilumn.reader.engine.css.BackgroundSizeMode
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 渲染层：`PageBackground` 的**章节绝对 Y → 页坐标**平移必须把背景图平铺锚盒一起带走。
 *
 * 反例（真书《茅盾文学奖》章首）：盒带 `background: url(奖章) no-repeat right bottom` +
 * `background-size: contain`，页平移量 ≈ 140px 时锚盒留在章节坐标，贴图原点比盒高出一整段，
 * 图被盒形裁掉，只剩底缘一条 —— 读者看到的就是「右上角的图没显示完整」。
 */
class BackgroundImageShiftTest {

    /** 10×10 纯红图（不依赖仓库静态资源）。 */
    private fun redImage(): Image {
        val surface = Surface.makeRasterN32Premul(10, 10)
        surface.canvas.drawRect(Rect.makeWH(10f, 10f), Paint().apply { color = Color.RED })
        return surface.makeImageSnapshot()
    }

    private fun isRed(argb: Int): Boolean {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return r >= 200 && g < 80 && b < 80
    }

    /** 与真书同形：盒 200×269，图贴右下、contain、不平铺。 */
    private fun maodunLikeBox(): PageBackground = PageBackground(
        left = 0,
        yTop = 70,
        yBottom = 339,
        right = 200,
        argb = 0,
        bgSrc = "Images/medal.png",
        bgChapterHref = "OEBPS/Text/x.xhtml",
        bgRepeat = BackgroundRepeat.NO_REPEAT,
        bgPosition = BackgroundPosition(1f, 1f),
        bgSize = BackgroundSize(mode = BackgroundSizeMode.CONTAIN),
        bgPos = orilumn.reader.engine.laying.BgArea(left = 0, top = 70, right = 200, bottom = 339),
    )

    @Test
    fun `shift moves the tiling anchor box together with the draw band`() {
        val shifted = maodunLikeBox().shiftedBy(140)
        assertEquals(210, shifted.yTop)
        assertEquals(479, shifted.yBottom)
        assertEquals("定位区上缘必须与绘制带上缘同步平移", 210, shifted.bgPos?.top)
        assertEquals("定位区下缘必须与绘制带下缘同步平移", 479, shifted.bgPos?.bottom)
    }

    @Test
    fun `background image stays inside its box after the page shift`() {
        val dy = 140
        val w = 200
        val h = 400
        val bg = maodunLikeBox().shiftedBy(dy)
        val bitmap = Bitmap()
        bitmap.allocN32Pixels(w, h, true)
        val canvas = Canvas(bitmap)
        canvas.clear(Color.WHITE)
        canvas.drawPageBackground(bg, 0f, -dy.toFloat(), redImage(), pageH = h.toFloat())
        val px = requireNotNull(bitmap.peekPixels())
        // 盒在画布 y=70..339；contain 后贴图 200×200 贴盒右下 ⇒ 图占 139..339。
        assertTrue("盒底部应见背景图", isRed(px.getColor(100, 330)))
        assertFalse("盒顶部（贴图之外）不该有图", isRed(px.getColor(100, 80)))
        assertFalse("盒外不该有图", isRed(px.getColor(100, 360)))
    }
}
