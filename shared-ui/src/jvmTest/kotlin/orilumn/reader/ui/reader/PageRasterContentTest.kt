package orilumn.reader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import orilumn.reader.engine.skia.LineWindowDrawer
import orilumn.reader.engine.skia.PageImage
import kotlin.math.abs
import kotlin.math.roundToInt
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface

/**
 * P0a `drawPageContent` 的像素级回归锁（用户层·渲染缝）。
 *
 * 这条路径两端共用，改它等于改屏幕像素，但它没有任何编译期保护——插图从
 * 「Compose 层直画」下沉到「进整页位图」时，最容易静默丢的东西是：
 *  1. **占位语义**：图还没解出来时必须画灰色块，不能静默空白（首帧常态）；
 *  2. **几何口径**：`dstLeft = contentLeft + xLeft`、Y 用页坐标——错一个就是图文错位；
 *  3. **绘制顺序**：插图在文字之后，盒背景在文字之前（顺序反了就是图被字压住/底被字盖）；
 *  4. **底色打底**：卷曲时页背不能透明，所以 `clear(pageBg)` 必须真执行。
 *
 * 断言方式：skia 软件 surface 画完直接读像素（RGBA_8888），不依赖任何真机。
 */
class PageRasterContentTest {

    private val w = 200
    private val h = 120
    private val pageBg = 0xFF204060.toInt()

    /** 造一个纯色小图（DecodedImage 走真实构造：Image.makeFromEncoded 一条太重，直接用 raster）。 */
    private fun solidImage(color: Int, width: Int, height: Int): orilumn.reader.engine.skia.DecodedImage {
        val s = Surface.makeRasterN32Premul(width, height)
        s.canvas.clear(color)
        val snap = s.makeImageSnapshot()
        s.close()
        return orilumn.reader.engine.skia.DecodedImage(snap)
    }

    private fun raster(
        pageBg: Int = this.pageBg,
        backgrounds: List<orilumn.reader.engine.skia.PageBackground> = emptyList(),
        bgImages: Map<String, orilumn.reader.engine.skia.DecodedImage> = emptyMap(),
        images: List<PageImageSlot> = emptyList(),
        contentLeft: Float = 0f,
        pageRectLeft: Float = 0f,
        pageRectTop: Float = 0f,
    ): Array<IntArray> {
        val s = Surface.makeRasterN32Premul(w, h)
        drawPageContent(
            canvas = s.canvas,
            contentLeft = contentLeft,
            pageRectLeft = pageRectLeft,
            pageRectTop = pageRectTop,
            lines = emptyList(),
            backgrounds = backgrounds,
            bgImages = bgImages,
            images = images,
            pageBg = pageBg,
            w = w,
            h = h,
            drawer = LineWindowDrawer(),
        )
        val snap = s.makeImageSnapshot()
        val bmp = Bitmap()
        bmp.allocN32Pixels(w, h, true)
        snap.readPixels(bmp)
        val info = ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.OPAQUE)
        val bytes = bmp.readPixels(info, w * 4, 0, 0)!!
        val px = Array(h) { y -> IntArray(w) { x -> readArgb(bytes, (y * w + x) * 4) } }
        snap.close()
        s.close()
        return px
    }

    private fun readArgb(bytes: ByteArray, off: Int): Int {
        val r = bytes[off].toInt() and 0xFF
        val g = bytes[off + 1].toInt() and 0xFF
        val b = bytes[off + 2].toInt() and 0xFF
        val a = bytes[off + 3].toInt() and 0xFF
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun argbNear(actual: Int, expect: Int, tol: Int = 8): Boolean {
        fun d(x: Int, y: Int) = abs(((x ushr 24) and 0xFF) - ((y ushr 24) and 0xFF))
        fun dr(x: Int, y: Int) = abs(((x ushr 16) and 0xFF) - ((y ushr 16) and 0xFF))
        fun dg(x: Int, y: Int) = abs(((x ushr 8) and 0xFF) - ((y ushr 8) and 0xFF))
        fun db(x: Int, y: Int) = abs((x and 0xFF) - (y and 0xFF))
        return d(actual, expect) <= tol && dr(actual, expect) <= tol && dg(actual, expect) <= tol && db(actual, expect) <= tol
    }

    private fun img(xLeft: Int, yTop: Int, width: Int, height: Int) =
        PageImage(
            src = "img$xLeft-$yTop.png",
            chapterHref = "ch.xhtml",
            xLeft = xLeft,
            yTop = yTop,
            yBottom = yTop + height,
            widthPx = width,
            heightPx = height,
        )

    @Test
    fun `打底执行——没有行也没有图时整页是 pageBg`() {
        val px = raster()
        for (y in 0 until h) for (x in 0 until w) {
            assertTrue("(${x},${y}) 未打底", argbNear(px[y][x], pageBg))
        }
    }

    @Test
    fun `缺图槽位画灰色占位而不是静默空白`() {
        val slot = PageImageSlot(img(20, 30, 60, 40), decoded = null)
        val px = raster(images = listOf(slot))
        // 占位区内：灰色
        for (y in 34 until 66) for (x in 24 until 76) {
            assertTrue("(${x},${y}) 缺图占位未画灰", argbNear(px[y][x], 0xFFDDDDDD.toInt()))
        }
        // 占位区外：仍是底色（占位不许溢出）
        assertTrue("占位溢出到区外", argbNear(px[10][10], pageBg))
    }

    @Test
    fun `已解出槽位按 contentLeft 加 xLeft 落位`() {
        val red = solidImage(0xFFFF0000.toInt(), 8, 8)
        val slot = PageImageSlot(img(20, 30, 60, 40), decoded = red)
        val px = raster(images = listOf(slot))
        // 左上角应落在 (xLeft, yTop) = (20, 30)（contentLeft=0）
        assertTrue("图未落在 (20,30)：${Integer.toHexString(px[30][20])}", argbNear(px[30][20], 0xFFFF0000.toInt()))
        assertTrue("图心不是红：${Integer.toHexString(px[50][50])}", argbNear(px[50][50], 0xFFFF0000.toInt()))
        // 右下角（xLeft+width-1, yTop+height-1）之后应恢复底色
        assertTrue("图越界溢出", argbNear(px[50][85], pageBg))
        assertTrue("图下沿溢出", argbNear(px[75][50], pageBg))
    }

    @Test
    fun `两张图的槽位互不覆盖且各自落位`() {
        val red = solidImage(0xFFFF0000.toInt(), 8, 8)
        val green = solidImage(0xFF00FF00.toInt(), 8, 8)
        val px = raster(
            images = listOf(
                PageImageSlot(img(10, 10, 30, 30), red),
                PageImageSlot(img(100, 60, 40, 40), green),
            )
        )
        assertTrue("图一位置错", argbNear(px[20][20], 0xFFFF0000.toInt()))
        assertTrue("图二位置错：${Integer.toHexString(px[80][120])}", argbNear(px[80][120], 0xFF00FF00.toInt()))
    }

    /**
     * 回归锁（P0a 真机像素 A/B 逮到的 bug）：`pageRectTop != 0` 时（离屏画布原点不是页左上角时），
     * **三类元素必须统一减去它**。初版 actual 只平移了 lines/backgrounds，
     * 插图整体下移一个页原点，肉眼可见「图压着文字/图文错位」。
     */
    @Test
    fun `pageRectTop 非零时插图与文字同样被归一`() {
        val red = solidImage(0xFFFF0000.toInt(), 8, 8)
        // 真正要锁的是「减了 yOff」：页坐标 yTop=130、height=40，页原点 100 ⇒ 归一后 y=30..70 可见。
        val slot = PageImageSlot(img(20, 130, 60, 40), red)
        val px = raster(images = listOf(slot), pageRectTop = 100f)
        assertTrue("图未随 pageRectTop 上移：${Integer.toHexString(px[30][20])}",
            argbNear(px[30][20], 0xFFFF0000.toInt()))
        assertTrue("图心不对：${Integer.toHexString(px[50][50])}", argbNear(px[50][50], 0xFFFF0000.toInt()))
        assertTrue("归一后下沿不该溢出：${Integer.toHexString(px[75][50])}", argbNear(px[75][50], pageBg))
    }

    /** 同样锁 X：`contentLeft - pageRectLeft` 才是离屏 X 原点。 */
    @Test
    fun `pageRectLeft 非零时插图 X 归一`() {
        val red = solidImage(0xFFFF0000.toInt(), 8, 8)
        val slot = PageImageSlot(img(20, 20, 40, 40), red)
        // 画布原点 = 页左边（pageRectLeft=0），版心左缘在页坐标 60 ⇒ xOff=60 ⇒ 图落 x=80
        val px = raster(images = listOf(slot), contentLeft = 60f, pageRectLeft = 0f)
        assertTrue("X 未按 contentLeft-pageRectLeft 归一：${Integer.toHexString(px[30][80])}",
            argbNear(px[30][80], 0xFFFF0000.toInt()))
        assertTrue("未归一时会落在这里（应为底色）：${Integer.toHexString(px[30][20])}",
            argbNear(px[30][20], pageBg))
    }

    /**
     * 回归锁（桌面真书《制作说明》）：圆角均匀边框的描边路径必须**内缩半个描边宽**，
     * 使整条边框落在 border-box 内。否则环带一半落在盒外，贴栅格顶/贴页边时被裁掉半条边
     * ——卡片顶边框只剩一半宽，圆角也缺一段弧（浏览器里不会出现）。
     */
    @Test
    fun `圆角均匀边框贴栅格顶也整条可见且不出盒`() {
        val ring = 0xFF00A000.toInt()
        val bg = orilumn.reader.engine.skia.PageBackground(
            left = 20, yTop = 0, yBottom = 60, right = 120,
            argb = ring, border = true,
            radii = orilumn.reader.engine.css.CornerRadius(8f, 8f, 8f, 8f),
            strokeWidthPx = 6f,
        )
        val px = raster(backgrounds = listOf(bg))
        // 顶边中心：内缩后半宽 3 ⇒ y=0..5 全是边框色（修复前只有 y=3..5）。
        for (y in 0 until 6) {
            assertTrue("顶边框 y=$y 被裁：${Integer.toHexString(px[y][70])}", argbNear(px[y][70], ring))
        }
        // 左边框同理（x=20..25）。
        for (x in 20 until 26) {
            assertTrue("左边框 x=$x 被裁：${Integer.toHexString(px[30][x])}", argbNear(px[30][x], ring))
        }
        // 边框不得越出 border-box：外沿一格仍是底色；盒内（描边环中心以外）也不该被填满。
        assertTrue("边框溢出盒外：${Integer.toHexString(px[30][19])}", argbNear(px[30][19], pageBg))
        assertTrue("盒内只该有环带：${Integer.toHexString(px[30][70])}", argbNear(px[30][70], pageBg))
    }

    @Test
    fun `混合缺口与已解出——缺口仍是灰块不被跳过`() {
        val red = solidImage(0xFFFF0000.toInt(), 8, 8)
        val px = raster(
            images = listOf(
                PageImageSlot(img(10, 10, 30, 30), red),
                PageImageSlot(img(100, 60, 40, 40), null),
            )
        )
        assertTrue("已解出那张丢了", argbNear(px[20][20], 0xFFFF0000.toInt()))
        assertTrue("未解出那张没画占位：${Integer.toHexString(px[80][120])}", argbNear(px[80][120], 0xFFDDDDDD.toInt()))
    }

    /**
     * CSS 2.1 §14.2：根元素背景传播到**画布**（= 整页，含页边距），不是 body 的盒。
     * 这里 body 的盒只有版心 [40,160]，但整页 200×120 都必须被它的底色盖住。
     */
    @Test
    fun `根元素底色铺到页边距而不是只铺版心`() {
        val bg = orilumn.reader.engine.skia.PageBackground(
            left = 40, yTop = 10, yBottom = 110, right = 160,
            argb = 0xFF336699.toInt(), pageFill = true,
        )
        val px = raster(backgrounds = listOf(bg))
        assertTrue("左侧页边距没被书的底色盖住", argbNear(px[60][5], bg.argb))
        assertTrue("右上页边距没被书的底色盖住", argbNear(px[5][195], bg.argb))
        assertTrue("版心内应是书的底色", argbNear(px[60][100], bg.argb))
    }

    /**
     * 背景图的定位区同样是**整页**（M2）：`background-size: 20px 20px; position: right bottom`
     * 落在 180..200 × 100..120（页右下角），而不是版心 40..160 的右下角。
     */
    @Test
    fun `根元素背景图按整页定位而不是按版心定位`() {
        val img = solidImage(0xFF00FF00.toInt(), 10, 10)
        val bg = orilumn.reader.engine.skia.PageBackground(
            left = 40, yTop = 10, yBottom = 110, right = 160,
            argb = 0, pageFill = true,
            bgSrc = "bg.png", bgChapterHref = "ch.xhtml",
            bgRepeat = orilumn.reader.engine.css.BackgroundRepeat.NO_REPEAT,
            bgPosition = orilumn.reader.engine.css.BackgroundPosition(xPct = 1f, yPct = 1f),
            bgSize = orilumn.reader.engine.css.BackgroundSize(widthPx = 20f, heightPx = 20f),
        )
        val px = raster(backgrounds = listOf(bg), bgImages = mapOf("ch.xhtml|bg.png" to img))
        assertTrue(
            "图未落在页右下角：${Integer.toHexString(px[105][185])}",
            argbNear(px[105][185], 0xFF00FF00.toInt()),
        )
        assertTrue(
            "图被按版心右下角定位了（定位基准错）",
            argbNear(px[109][145], pageBg),
        )
    }
}