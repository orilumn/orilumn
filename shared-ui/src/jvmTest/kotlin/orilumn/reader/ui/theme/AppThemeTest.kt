package orilumn.reader.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppThemeTest {
    @Test
    fun `mode resolves dark for explicit choice and follows system only in system mode`() {
        assertFalse(ColorThemeMode.Light.resolved(systemDark = true))
        assertTrue(ColorThemeMode.Dark.resolved(systemDark = false))
        assertTrue(ColorThemeMode.System.resolved(systemDark = true))
        assertFalse(ColorThemeMode.System.resolved(systemDark = false))
    }

    @Test
    fun `unknown setting name falls back to system`() {
        assertEquals(ColorThemeMode.System, ColorThemeMode.fromName(null))
        assertEquals(ColorThemeMode.Light, ColorThemeMode.fromName("light"))
        assertEquals(ColorThemeMode.Dark, ColorThemeMode.fromName("dark"))
        assertEquals(ColorThemeMode.System, ColorThemeMode.fromName("pink"))
    }

    @Test
    fun `palette follows dark flag not reading scheme`() {
        assertTrue(paletteForAppTheme(true).dark)
        assertFalse(paletteForAppTheme(false).dark)
    }
}
