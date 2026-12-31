package orilumn.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidFontRenderingTest {
    @Test
    fun addsCffStemDarkeningWhenMissing() {
        assertEquals("cff:no-stem-darkening=0", AndroidFontRendering.withCffStemDarkening(null))
        assertEquals("cff:no-stem-darkening=0", AndroidFontRendering.withCffStemDarkening("   "))
        // 已有其它模块设置时保留，只追加 CFF 项。
        assertEquals(
            "autofitter:no-stem-darkening=0 cff:no-stem-darkening=0",
            AndroidFontRendering.withCffStemDarkening("autofitter:no-stem-darkening=0"),
        )
        assertEquals(
            "truetype:interpreter-version=35 cff:no-stem-darkening=0",
            AndroidFontRendering.withCffStemDarkening(" truetype:interpreter-version=35 "),
        )
    }

    @Test
    fun respectsExplicitCffSetting() {
        // 已显式打开：不重复追加。
        assertEquals(
            "cff:no-stem-darkening=0",
            AndroidFontRendering.withCffStemDarkening("cff:no-stem-darkening=0"),
        )
        // 用户/系统显式关闭：尊重原值，不覆盖。
        assertEquals(
            "cff:no-stem-darkening=1",
            AndroidFontRendering.withCffStemDarkening("cff:no-stem-darkening=1"),
        )
        assertEquals(
            "truetype:interpreter-version=35 cff:no-stem-darkening=1",
            AndroidFontRendering.withCffStemDarkening("truetype:interpreter-version=35 cff:no-stem-darkening=1"),
        )
    }
}
