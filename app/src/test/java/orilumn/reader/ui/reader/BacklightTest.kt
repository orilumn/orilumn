package orilumn.reader.ui.reader

import orilumn.reader.data.settings.ReaderSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「自动亮度下修改/设置批注时屏幕突然变亮」的回归：批注偏好（上次类别 / 线型 / 默认色槽）
 * 与亮度设置走同一条提交回调，但不是背光输入，绝不能动窗口背光；跟随系统且偏移为 0 时
 * 必须交回系统自动亮度，不能拿 Settings.System 的一次性读数钉死窗口。
 * 任一条被忽略，window.screenBrightness 都会被固定值覆盖，自适应亮度当场失效。
 */
class BacklightTest {

    private val base = ReaderSettings.DEFAULT // 跟随系统 + 偏移 0

    // ---- backlightChanged：哪些变更该动窗口背光 ----

    @Test
    fun `annotation preferences are not backlight inputs`() {
        // 改批注类别 / 线型 / 默认色槽：背光三个输入纹丝不动，不得重写窗口。
        // 忽略这条 = 旧行为：每次设置批注都拿系统读数覆盖自适应亮度。
        val next = base.copy(
            annotationLastKind = "edit",
            annotationLastLineStyle = "dashed",
            highlightDefaultSlot = 2,
            underlineDefaultSlot = 1,
        )
        assertFalse("annotation prefs must not re-apply the backlight", backlightChanged(base, next))
    }

    @Test
    fun `toggling follow-system is a backlight change`() {
        assertTrue(backlightChanged(base, base.copy(brightnessFollowSystem = false)))
        assertTrue(backlightChanged(base.copy(brightnessFollowSystem = false), base))
    }

    @Test
    fun `changing the offset is a backlight change`() {
        val following = base.copy(brightnessFollowSystem = true)
        assertTrue(backlightChanged(following, following.copy(brightnessOffset = 5)))
        assertTrue(backlightChanged(following, following.copy(brightnessOffset = -3)))
    }

    @Test
    fun `changing custom brightness only counts when not following`() {
        val manual = base.copy(brightnessFollowSystem = false, brightness = 33)
        assertTrue(backlightChanged(manual, manual.copy(brightness = 34)))
        // 跟随系统时自定义滑条失效，它的值变化不该动窗口。
        val following = base.copy(brightnessFollowSystem = true)
        assertFalse(backlightChanged(following, following.copy(brightness = 33)))
    }

    @Test
    fun `identical settings never re-apply`() {
        assertFalse(backlightChanged(base, base.copy()))
    }

    // ---- backlightTargetPercent：窗口该写多少 ----

    @Test
    fun `follow system with zero offset hands back to the system`() {
        // 忽略这条 = 旧行为：把一次性系统读数写死进窗口，环境变暗后屏幕卡在旧亮度。
        assertNull(backlightTargetPercent(base, systemPercent = 60f))
    }

    @Test
    fun `follow system with offset is system plus offset`() {
        val s = base.copy(brightnessOffset = 5)
        assertEquals(55f, backlightTargetPercent(s, systemPercent = 50f)!!, 0.001f)
    }

    @Test
    fun `offset clamps to the 0 to 100 range`() {
        assertEquals(0f, backlightTargetPercent(base.copy(brightnessOffset = -20), systemPercent = 10f)!!, 0.001f)
        assertEquals(100f, backlightTargetPercent(base.copy(brightnessOffset = 20), systemPercent = 90f)!!, 0.001f)
    }

    @Test
    fun `manual brightness is written as-is within range`() {
        val s = base.copy(brightnessFollowSystem = false, brightness = 33)
        assertEquals(33f, backlightTargetPercent(s, systemPercent = 50f)!!, 0.001f)
    }

    @Test
    fun `negative manual brightness clamps to zero and dims via the mask`() {
        // -50..0 是「压到系统最暗 + 遮罩再压」档，窗口只能写 0。
        val s = base.copy(brightnessFollowSystem = false, brightness = -50)
        assertEquals(0f, backlightTargetPercent(s, systemPercent = 50f)!!, 0.001f)
    }
}