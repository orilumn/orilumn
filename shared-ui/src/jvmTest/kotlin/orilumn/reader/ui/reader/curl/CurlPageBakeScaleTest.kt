package orilumn.reader.ui.reader.curl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/**
 * 翻页整页快照的**触发线**与采样倍率（见 [bakeScaleFor] / [usesFlipSnapshot]）。
 *
 * 判据只有三条：
 * 1. 平板与小窗**根本不烤**（不额外烤两张整页图，也不让翻页等它们）；
 * 2. 一页快照不超过 46MiB 的纹理额度：5K 全屏缩到约 0.904（一对 92MiB，实测 60fps）；
 * 3. 只有超过额度的巨屏才继续缩，下限 0.5（读者报「发虚」的正是 0.5 那种）。
 */
class CurlPageBakeScaleTest {

    /** 平板内容区（vivo 平板实测约 3.8MP）。 */
    @Test
    fun tabletDoesNotBake() {
        assertFalse(usesFlipSnapshot(1590f, 2400f))
        assertEquals(1f, bakeScaleFor(1590f, 2400f))
    }

    /** 桌面小窗（约 4.1MP）：同样是既有行为，一帧内就位，不让翻页等。 */
    @Test
    fun smallDesktopWindowDoesNotBake() {
        assertFalse(usesFlipSnapshot(1866f, 2220f))
        assertEquals(1f, bakeScaleFor(1866f, 2220f))
    }

    /** 刚过大页线（8.8MP）：一对快照本就在额度内，不缩。 */
    @Test
    fun justAboveThresholdKeepsNativeResolution() {
        assertTrue(usesFlipSnapshot(3400f, 2600f))
        assertEquals(1f, bakeScaleFor(3400f, 2600f))
    }

    /**
     * 5K 全屏（约 12.6MP）：按 46MiB/页缩到约 0.904。
     *
     * 不缩的一对是 112MiB，实测在页栅格与覆盖层驻留时会掉到约 66ms/帧；
     * 0.904 的一对 92MiB 稳定 60fps。
     */
    @Test
    fun fullscreenDownscalesToTextureBudget() {
        val w = 5120f
        val h = 2880f
        assertTrue(usesFlipSnapshot(w, h))
        val scale = bakeScaleFor(w, h)
        assertTrue("5K 应缩到约九成（$scale）", scale in 0.89f..0.92f)
        // 烤图按 roundToInt 后的实际像素算，别拿未取整的面积比（差几个字节）。
        val outBytes = (w * scale).roundToInt() * (h * scale).roundToInt() * 4f
        assertTrue("一页快照 ${outBytes / 1024 / 1024}MB 超出 46MiB 额度", outBytes <= 46f * 1024 * 1024)
        val pairMb = outBytes * 2f / 1024f / 1024f
        assertTrue("一对快照 ${pairMb}MB 超出实测缓存额度", pairMb <= 100f)
    }

    /** 巨屏（8K 级，一页 130MB+）：继续按面积缩，且不低于一半。 */
    @Test
    fun giantPageIsDownscaledToFit() {
        val w = 7680f
        val h = 4320f
        assertTrue(usesFlipSnapshot(w, h))
        val scale = bakeScaleFor(w, h)
        assertTrue("降采样倍率应当真的降低", scale < 1f)
        assertTrue("不低于一半", scale >= 0.5f)
        // 一页快照（RGBA，取整后的像素）要落回 46MiB 的纹理额度内。
        val outBytes = (w * scale).roundToInt() * (h * scale).roundToInt() * 4f
        assertTrue("一页快照 ${outBytes / 1024 / 1024}MB 超出预算", outBytes <= 46f * 1024 * 1024)
    }
}
