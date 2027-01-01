package orilumn.reader.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinuxFontRenderingTest {
    @Test
    fun addsCffStemDarkeningWhenMissing() {
        assertEquals("cff:no-stem-darkening=0", LinuxFontRendering.withCffStemDarkening(null))
        assertEquals("cff:no-stem-darkening=0", LinuxFontRendering.withCffStemDarkening("   "))
        // 已有其它模块设置时保留，只追加 CFF 项。
        assertEquals(
            "autofitter:no-stem-darkening=0 cff:no-stem-darkening=0",
            LinuxFontRendering.withCffStemDarkening("autofitter:no-stem-darkening=0"),
        )
        assertEquals(
            "truetype:interpreter-version=35 cff:no-stem-darkening=0",
            LinuxFontRendering.withCffStemDarkening(" truetype:interpreter-version=35 "),
        )
    }

    @Test
    fun respectsExplicitCffSetting() {
        // 已显式打开：不重复追加。
        assertEquals(
            "cff:no-stem-darkening=0",
            LinuxFontRendering.withCffStemDarkening("cff:no-stem-darkening=0"),
        )
        // 用户/系统显式关闭：尊重原值，不覆盖。
        assertEquals(
            "cff:no-stem-darkening=1",
            LinuxFontRendering.withCffStemDarkening("cff:no-stem-darkening=1"),
        )
        assertEquals(
            "truetype:interpreter-version=35 cff:no-stem-darkening=1",
            LinuxFontRendering.withCffStemDarkening("truetype:interpreter-version=35 cff:no-stem-darkening=1"),
        )
    }

    @Test
    fun switchOffDoesNotWriteCffStemDarkening() {
        assertNull(LinuxFontRendering.resolveCffStemDarkening(false, null))
        assertNull(LinuxFontRendering.resolveCffStemDarkening(false, "autofitter:no-stem-darkening=0"))
        assertEquals(
            "cff:no-stem-darkening=0",
            LinuxFontRendering.resolveCffStemDarkening(true, null),
        )
        assertEquals(
            "autofitter:no-stem-darkening=0 cff:no-stem-darkening=0",
            LinuxFontRendering.resolveCffStemDarkening(true, "autofitter:no-stem-darkening=0"),
        )
        assertNull(LinuxFontRendering.resolveCffStemDarkening(true, "cff:no-stem-darkening=1"))
    }
}
