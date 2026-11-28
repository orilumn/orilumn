package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 放大镜几何锁：圆心优先在手指上方、贴边内移、贴顶翻到下方。
 *
 * 这些不是像素细节，而是「手指把字挡住」与「圆被屏幕裁掉一半」两类只能靠真机发现的问题；
 * 抽成纯函数后在本机即可锁死。
 */
class SelectionMagnifierTest {

    private val bounds = Rect(0f, 0f, 1000f, 800f)
    private val radius = 48f
    private val offset = 56f
    private val inset = 8f

    @Test
    fun `center sits above the finger when there is room`() {
        val c = magnifierCenter(Offset(500f, 400f), bounds, radius, offset, inset)
        assertEquals(500f, c.x, 0.001f)
        assertEquals(344f, c.y, 0.001f)
    }

    @Test
    fun `left and right edges pull the circle inside`() {
        val left = magnifierCenter(Offset(2f, 400f), bounds, radius, offset, inset)
        val right = magnifierCenter(Offset(998f, 400f), bounds, radius, offset, inset)
        assertEquals(56f, left.x, 0.001f)
        assertEquals(944f, right.x, 0.001f)
    }

    @Test
    fun `near the top the circle flips below the finger`() {
        val c = magnifierCenter(Offset(500f, 20f), bounds, radius, offset, inset)
        assertEquals(76f, c.y, 0.001f)
    }

    @Test
    fun `near the bottom the circle stays inside`() {
        val c = magnifierCenter(Offset(500f, 850f), bounds, radius, offset, inset)
        assertEquals(744f, c.y, 0.001f)
    }

    @Test
    fun `bounds smaller than the circle center the circle`() {
        val small = Rect(0f, 0f, 50f, 40f)
        val c = magnifierCenter(Offset(10f, 10f), small, radius, offset, inset)
        assertEquals(25f, c.x, 0.001f)
        assertEquals(20f, c.y, 0.001f)
    }

    /**
     * 卡片让位（D-28）把整层上推了整整 H，而指针给的是屏幕坐标。
     *
     * 少换算这一下，镜面就会离手指差一整段顶推量 —— 手指在上、镜子留在下面，等于废掉。
     * 判据：同一个手指、不同的顶推量，镜面在**屏幕上**的位置必须一模一样。
     */
    @Test
    fun `card lift keeps the lens on the same screen spot`() {
        val finger = Offset(500f, 700f)
        val plain = magnifierCenter(finger, bounds, radius, offset, inset)
        for (shift in listOf(0f, 120f, 620f)) {
            val lifted = magnifierCenter(
                magnifierLayerFinger(finger, shift),
                magnifierLayerBounds(1000f, 800f, shift, sheetTopPx = 800f),
                radius, offset, inset,
            )
            assertEquals("顶推 $shift px 后 x 走了：$lifted", plain.x, lifted.x, 0.001f)
            assertEquals("顶推 $shift px 后镜面离手指远了：$lifted", plain.y, lifted.y - shift, 0.001f)
        }
    }

    /**
     * 上推之后的可见区跟着一起下移：贴屏幕顶时翻到手指下方的镜面，仍要整个留在屏幕里
     * （按没上推的 0 去夹，圆会被顶出屏幕半截）。
     */
    @Test
    fun `lifted viewport still keeps the lens on screen`() {
        val shift = 620f
        val b = magnifierLayerBounds(1000f, 800f, shift, sheetTopPx = 800f)
        val c = magnifierCenter(magnifierLayerFinger(Offset(500f, 0f), shift), b, radius, offset, inset)
        assertTrue("镜面上沿出屏了：$c（层坐标，屏幕顶在 $shift）", c.y - radius >= shift - 0.001f)
    }

    /** 卡片开着时可用范围让到卡片上沿：贴底翻不出去，镜面不会钻到卡片底下。 */
    @Test
    fun `lens never sinks under the note card`() {
        val shift = 300f
        val sheetTop = 500f
        val b = magnifierLayerBounds(1000f, 800f, shift, sheetTopPx = sheetTop)
        val c = magnifierCenter(magnifierLayerFinger(Offset(500f, sheetTop), shift), b, radius, offset, inset)
        assertTrue("镜面下沿越过卡片上沿了：$c", c.y + radius <= shift + sheetTop + 0.001f)
    }

    @Test
    fun `translation maps the finger point to the circle center`() {
        val center = Offset(500f, 300f)
        val finger = Offset(420f, 610f)
        val t = magnifierTranslation(center, finger, MAGNIFIER_ZOOM)
        assertEquals(center.x, MAGNIFIER_ZOOM * finger.x + t.x, 0.001f)
        assertEquals(center.y, MAGNIFIER_ZOOM * finger.y + t.y, 0.001f)
    }

    /**
     * 默认抬升量必须让**整个镜面离开指尖**。
     *
     * 指腹接触面直径约 44dp（半径 ≈ 22dp）。抬得太低时圆的下沿会落在指腹底下，
     * 恰好挡住放大镜里最该看清的那行字 —— 这是只能靠真机才发现的「手感」缺陷，
     * 故用常量之间的关系把它锁住（改小就红）。
     */
    @Test
    fun `default lift keeps the whole lens clear of the fingertip`() {
        val radiusDp = MAGNIFIER_DIAMETER_DP / 2f
        val clearance = MAGNIFIER_OFFSET_DP - radiusDp
        assertTrue(
            "圆心距手指 $MAGNIFIER_OFFSET_DP dp、半径 $radiusDp dp ⇒ 镜面下沿离指尖仅 $clearance dp",
            clearance >= 24f,
        )
    }

    /**
     * 下拉书签松手后弹簧会上冲到负值，把整页抬高；绘制、命中、放大镜必须减掉同一个位移。
     * 漏掉它时平板上长按选字与镜面会一起偏到手指上方一两行。
     */
    @Test
    fun `bookmark spring overshoot keeps hit and lens on the finger`() {
        val shift = 0f
        val pull = -120f // 回弹上冲：整页被抬高 120px
        val screenFinger = Offset(500f, 400f)
        val layerY = pageLayerTranslateY(shift, pull)
        val compensation = -layerY

        // 命中侧：屏幕 y 减掉整层位移，落在手指真正压着的那一行。
        assertEquals(screenFinger.y + compensation, pageYFromScreenY(screenFinger.y, shift, pull), 0.001f)

        // 放大镜：镜心换回屏幕坐标后仍与没下拉时重合。
        val plainCenter = magnifierCenter(screenFinger, bounds, radius, offset, inset)
        val pulledCenter = magnifierCenter(
            magnifierLayerFinger(screenFinger, compensation),
            magnifierLayerBounds(1000f, 800f, compensation, sheetTopPx = 800f),
            radius, offset, inset,
        )
        assertEquals(plainCenter.x, pulledCenter.x, 0.001f)
        assertEquals("镜面跟着整页跑了：${pulledCenter.y + layerY}", plainCenter.y, pulledCenter.y + layerY, 0.001f)
    }

    /** 绘制位移与命中换算互为反函数：任一为正、为负都不能各自记一套口径。 */
    @Test
    fun `page layer translation and hit conversion are inverses`() {
        for (shift in listOf(0f, 80f, 620f)) {
            for (pull in listOf(-120f, 0f, 340f)) {
                val screenY = 500f
                assertEquals(
                    "shift=$shift pull=$pull",
                    screenY - pageLayerTranslateY(shift, pull),
                    pageYFromScreenY(screenY, shift, pull),
                    0.001f,
                )
            }
        }
    }
}
