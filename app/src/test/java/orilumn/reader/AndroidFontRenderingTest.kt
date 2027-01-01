package orilumn.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun switchOffDoesNotWriteCffStemDarkening() {
        // 设置默认关闭：不写环境变量（即使已有其它 FreeType 属性也原样保留）。
        assertNull(AndroidFontRendering.resolveCffStemDarkening(false, null))
        assertNull(AndroidFontRendering.resolveCffStemDarkening(false, "autofitter:no-stem-darkening=0"))
        // 打开时按原逻辑合并；已有显式 cff 配置则不重复写。
        assertEquals(
            "cff:no-stem-darkening=0",
            AndroidFontRendering.resolveCffStemDarkening(true, null),
        )
        assertEquals(
            "autofitter:no-stem-darkening=0 cff:no-stem-darkening=0",
            AndroidFontRendering.resolveCffStemDarkening(true, "autofitter:no-stem-darkening=0"),
        )
        assertNull(
            AndroidFontRendering.resolveCffStemDarkening(true, "cff:no-stem-darkening=1"),
        )
    }
}
