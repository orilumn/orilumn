package orilumn.reader.engine.skia

import orilumn.reader.engine.css.BackgroundPosition
import orilumn.reader.engine.css.BackgroundRepeat
import orilumn.reader.engine.css.BackgroundSize
import orilumn.reader.engine.css.BackgroundSizeMode
import orilumn.reader.engine.laying.BgArea
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 渲染层：CSS Backgrounds 3 的两个盒（§2.7 `background-origin` / §2.8 `background-clip`）。
 *
 * - **绘制区**（clip）：底色与背景图都只画在这里（默认 border-box）；
 * - **定位区**（origin）：`background-position` 与 `background-size` 的 `%`/`cover`/`contain`
 *   都以它为基准（默认 padding-box）。
 *
 * 这两个盒此前恒按 border-box 算，于是「边框内缩的卡片」的底色会盖到边框底下、
 * 贴图定位基准也偏出一整圈边框。
 */
class BackgroundBoxTest {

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

    /** 200×200 画布，返回 (x,y) 处的像素。 */
    private fun render(bg: PageBackground, image: Image? = null): (Int, Int) -> Int {
        val bitmap = Bitmap()
        bitmap.allocN32Pixels(200, 200, true)
        val canvas = Canvas(bitmap)
        canvas.clear(Color.WHITE)
        canvas.drawPageBackground(bg, 0f, 0f, image, pageH = 200f)
        val px = requireNotNull(bitmap.peekPixels())
        return { x, y -> px.getColor(x, y) }
    }

    @Test
    fun `background-clip 把底色裁在绘制区内`() {
        val bg = PageBackground(
            left = 0, yTop = 0, yBottom = 200, right = 200,
            argb = 0xFFFF0000.toInt(),
            bgClip = BgArea(30, 30, 170, 170),
        )
        val px = render(bg)
        assertFalse("边框区不该有底色", isRed(px(10, 10)))
        assertTrue("绘制区内应有底色", isRed(px(100, 100)))
        assertFalse("绘制区外（右）不该有底色", isRed(px(190, 100)))
    }

    @Test
    fun `background-origin 决定贴图定位与缩放基准`() {
        // 定位区 = 内容盒 60×60 @ (70,70)；contain 缩成 60×60，贴右下 ⇒ (70,70)..(130,130)。
        val bg = PageBackground(
            left = 0, yTop = 0, yBottom = 200, right = 200,
            argb = 0,
            bgSrc = "t.png",
            bgRepeat = BackgroundRepeat.NO_REPEAT,
            bgPosition = BackgroundPosition(1f, 1f),
            bgSize = BackgroundSize(mode = BackgroundSizeMode.CONTAIN),
            bgPos = BgArea(70, 70, 130, 130),
        )
        val px = render(bg, redImage())
        assertTrue("贴图应落在定位区右下角内", isRed(px(100, 100)))
        assertFalse("定位区左上角之外不该有图", isRed(px(10, 10)))
        assertFalse("定位区之外（右下）不该有图", isRed(px(180, 180)))
    }

    @Test
    fun `未设盒时按本 rect 绘制（旧行为）`() {
        val bg = PageBackground(left = 0, yTop = 0, yBottom = 200, right = 200, argb = 0xFFFF0000.toInt())
        val px = render(bg)
        assertTrue(isRed(px(5, 5)))
        assertTrue(isRed(px(195, 195)))
    }
}
