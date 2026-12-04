package orilumn.reader.engine.laying

import orilumn.reader.engine.css.BackgroundBox
import orilumn.reader.engine.css.BackgroundPosition
import orilumn.reader.engine.css.BackgroundRepeat
import orilumn.reader.engine.css.BackgroundSize
import orilumn.reader.engine.css.BackgroundSizeMode
import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.Edges
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3-b 平铺几何 guard：repeat 四模式贴图位置、定位锚点、越界/退化守卫，
 * 以及 [BoxDrawer] 背景图携带（透明承载＋未裁剪锚盒）。
 */
class P3bTilesTest {

    @Test
    fun `no-repeat 左上锚定`() {
        val ts = BackgroundTiles.tiles(0, 0, 100, 40, 10, 10, BackgroundRepeat.NO_REPEAT)
        assertEquals(listOf(BackgroundTiles.Tile(0, 0, 10, 10)), ts)
    }

    @Test
    fun `no-repeat 居中定位`() {
        val ts = BackgroundTiles.tiles(
            0, 0, 100, 40, 10, 10, BackgroundRepeat.NO_REPEAT,
            BackgroundPosition(0.5f, 0.5f),
        )
        assertEquals(listOf(BackgroundTiles.Tile(45, 15, 55, 25)), ts)
    }

    @Test
    fun `repeat 覆盖整盒`() {
        val ts = BackgroundTiles.tiles(0, 0, 20, 20, 10, 10, BackgroundRepeat.REPEAT)
        // 原点 -10 起步：3x3（含负区，调用方裁剪）。
        assertEquals(9, ts.size)
        assertEquals(BackgroundTiles.Tile(-10, -10, 0, 0), ts.first())
        assertEquals(BackgroundTiles.Tile(0, 0, 10, 10), ts[4])
    }

    @Test
    fun `repeat-x 单行定位`() {
        val ts = BackgroundTiles.tiles(
            0, 0, 25, 30, 10, 10, BackgroundRepeat.REPEAT_X,
            BackgroundPosition(0f, 1f),
        )
        assertTrue(ts.isNotEmpty())
        assertTrue("同行", ts.all { it.top == 20 && it.bottom == 30 })
        assertEquals(-10, ts.first().left)
    }

    @Test
    fun `repeat-y 单列定位`() {
        val ts = BackgroundTiles.tiles(
            0, 0, 30, 25, 10, 10, BackgroundRepeat.REPEAT_Y,
            BackgroundPosition(1f, 0f),
        )
        assertTrue(ts.isNotEmpty())
        assertTrue("同列", ts.all { it.left == 20 && it.right == 30 })
    }

    @Test
    fun `退化守卫空表`() {
        assertTrue(BackgroundTiles.tiles(0, 0, 0, 40, 10, 10, BackgroundRepeat.REPEAT).isEmpty())
        assertTrue(BackgroundTiles.tiles(0, 0, 100, 40, 0, 10, BackgroundRepeat.REPEAT).isEmpty())
    }

    @Test
    fun `background-size cover 等比盖满盒`() {
        // 100x40 盒、10x10 图：cover 取 max(100/10, 40/10) = 10 → 100x100。
        val ts = BackgroundTiles.tiles(
            0, 0, 100, 40, 10, 10, BackgroundRepeat.NO_REPEAT,
            BackgroundPosition(), BackgroundSize(mode = BackgroundSizeMode.COVER),
        )
        assertEquals(BackgroundTiles.Tile(0, 0, 100, 100), ts.single())
    }

    @Test
    fun `background-size contain 等比装下盒`() {
        // 100x40 盒、10x20 图：contain 取 min(10, 2) = 2 → 20x40。
        val ts = BackgroundTiles.tiles(
            0, 0, 100, 40, 10, 20, BackgroundRepeat.NO_REPEAT,
            BackgroundPosition(), BackgroundSize(mode = BackgroundSizeMode.CONTAIN),
        )
        assertEquals(BackgroundTiles.Tile(0, 0, 20, 40), ts.single())
    }

    @Test
    fun `background-size 百分比宽按盒宽`() {
        // `100% auto`：宽吃满 100，高按固有比 10x20 → 200。
        val ts = BackgroundTiles.tiles(
            0, 0, 100, 300, 10, 20, BackgroundRepeat.NO_REPEAT,
            BackgroundPosition(), BackgroundSize(widthPct = 1f),
        )
        assertEquals(BackgroundTiles.Tile(0, 0, 100, 200), ts.single())
    }

    @Test
    fun `background-size 单值长度高按比例`() {
        // `50px auto`：宽 50，高 50 * 20/10 = 100。
        val ts = BackgroundTiles.tiles(
            0, 0, 400, 300, 10, 20, BackgroundRepeat.NO_REPEAT,
            BackgroundPosition(), BackgroundSize(widthPx = 50f),
        )
        assertEquals(BackgroundTiles.Tile(0, 0, 50, 100), ts.single())
    }

    @Test
    fun `background-size 两轴显式`() {
        val ts = BackgroundTiles.tiles(
            0, 0, 400, 300, 10, 20, BackgroundRepeat.NO_REPEAT,
            BackgroundPosition(), BackgroundSize(widthPx = 30f, heightPx = 40f),
        )
        assertEquals(BackgroundTiles.Tile(0, 0, 30, 40), ts.single())
    }

    @Test
    fun `BoxDrawer 无图旧路径`() {
        val style = ComputedStyle(fontSizePx = 16f, lineHeightRatio = 1.5f, backgroundColorHex = "#ffffffff")
        val box = LayoutBox(null, style, contentLeft = 0, contentWidth = 100).also {
            it.contentTop = 0
            it.contentBottom = 40
        }
        val rs = BoxDrawer.draw(listOf(box)).filter { it.kind == DrawKind.BACKGROUND }
        assertEquals(1, rs.size)
        assertNull(rs[0].bgImage)
    }

    @Test
    fun `三值定位的边偏移与百分比偏移`() {
        // 盒 100×100，图 10×10：`right 10px bottom 20px` ⇒ (80,70)。
        val px = BackgroundTiles.tiles(
            0, 0, 100, 100, 10, 10, BackgroundRepeat.NO_REPEAT,
            BackgroundPosition(xPct = 1f, yPct = 1f, xPx = -10f, yPx = -20f),
        )
        assertEquals(listOf(BackgroundTiles.Tile(80, 70, 90, 80)), px)
        // `right 10% bottom 10%`：百分比按盒宽/盒高 ⇒ x = 100-10-10 = 80，y 同。
        val pct = BackgroundTiles.tiles(
            0, 0, 100, 100, 10, 10, BackgroundRepeat.NO_REPEAT,
            BackgroundPosition(xPct = 1f, yPct = 1f, xOffsetPct = -0.1f, yOffsetPct = -0.1f),
        )
        assertEquals(listOf(BackgroundTiles.Tile(80, 80, 90, 90)), pct)
    }

    @Test
    fun `BoxDrawer 有图透明承载与锚盒`() {
        val style = ComputedStyle(
            fontSizePx = 16f, lineHeightRatio = 1.5f,
            backgroundImageUrl = "t.png",
            backgroundRepeat = BackgroundRepeat.NO_REPEAT,
            backgroundPosition = BackgroundPosition(0.5f, 0.5f),
        )
        val box = LayoutBox(null, style, contentLeft = 5, contentWidth = 100).also {
            it.contentTop = 10
            it.contentBottom = 50
        }
        val rs = BoxDrawer.draw(listOf(box)).filter { it.kind == DrawKind.BACKGROUND }
        assertEquals(1, rs.size)
        assertEquals("#00000000", rs[0].colorHex)
        assertEquals(BackgroundImage("t.png", BackgroundRepeat.NO_REPEAT, BackgroundPosition(0.5f, 0.5f)), rs[0].bgImage)
        assertEquals(10, rs[0].bgPos?.top)
        assertEquals(50, rs[0].bgPos?.bottom)
        // 无边框/内边距时三个盒重合：定位区等于 border-box；绘制区默认就是本 rect（null）。
        assertEquals(5, rs[0].bgPos?.left)
        assertEquals(105, rs[0].bgPos?.right)
        assertEquals(null, rs[0].bgClip)
        assertTrue(style.hasPaintedSlab())
    }

    @Test
    fun `BoxDrawer 按 origin-clip 解出定位区与绘制区`() {
        fun style(origin: BackgroundBox = BackgroundBox.PADDING, clip: BackgroundBox = BackgroundBox.BORDER) =
            ComputedStyle(
                fontSizePx = 16f, lineHeightRatio = 1.5f,
                backgroundImageUrl = "t.png",
                border = Edges(top = 10f, right = 10f, bottom = 10f, left = 10f),
                padding = Edges(top = 5f, right = 5f, bottom = 5f, left = 5f),
                backgroundOrigin = origin,
                backgroundClip = clip,
            )

        fun rect(origin: BackgroundBox = BackgroundBox.PADDING, clip: BackgroundBox = BackgroundBox.BORDER): DrawRect {
            val box = LayoutBox(null, style(origin, clip), contentLeft = 0, contentWidth = 200).also {
                it.contentTop = 10
                it.contentBottom = 110
            }
            return BoxDrawer.draw(listOf(box)).first { it.kind == DrawKind.BACKGROUND }
        }

        // border-box = (0,10)-(200,110)；padding-box 内缩边框 10；content-box 再内缩内边距 5。
        val def = rect()
        assertEquals(BgArea(10, 20, 190, 100), def.bgPos)
        assertEquals("clip 初值 border-box ⇒ 就是本 rect", null, def.bgClip)

        val contentClip = rect(clip = BackgroundBox.CONTENT)
        assertEquals(BgArea(15, 25, 185, 95), contentClip.bgClip)
        // origin 仍是 padding-box，不受 clip 影响。
        assertEquals(BgArea(10, 20, 190, 100), contentClip.bgPos)

        val contentOrigin = rect(origin = BackgroundBox.CONTENT)
        assertEquals(BgArea(15, 25, 185, 95), contentOrigin.bgPos)

        // 无图时不解定位区（热路径零分配），但 clip 仍生效（底色也要裁）。
        val colorOnly = LayoutBox(
            null,
            ComputedStyle(
                fontSizePx = 16f, lineHeightRatio = 1.5f,
                backgroundColorHex = "#ff000000",
                backgroundClip = BackgroundBox.CONTENT,
            ),
            contentLeft = 0, contentWidth = 200,
        ).also { it.contentTop = 10; it.contentBottom = 110 }
        val colorRect = BoxDrawer.draw(listOf(colorOnly)).first { it.kind == DrawKind.BACKGROUND }
        assertEquals(null, colorRect.bgPos)
        assertEquals(BgArea(0, 10, 200, 110), colorRect.bgClip)
    }
}
