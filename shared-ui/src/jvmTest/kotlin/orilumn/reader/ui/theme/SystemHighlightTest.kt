package orilumn.reader.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemHighlightTest {
    @Test
    fun `readable highlight keeps enough contrast in both modes`() {
        val probes = listOf(
            Color(0xFF0078D4), // Windows default accent
            Color(0xFF007AFF), // macOS default accent
            Color(0xFFB2D7FF), // macOS default text highlight
            Color(0xFFB299EC), // light system selection color
            Color(0xFFFF9800), // Android app orange accent
        )
        val darkFg = Color(0xFFE8E8E8)
        val lightFg = Color(0xFF2B2B2B)
        for (base in probes) {
            val light = readableHighlight(base, dark = false)
            val dark = readableHighlight(base, dark = true)
            assertTrue("light contrast for $base", contrastRatio(light, lightFg) >= 4.5)
            assertTrue("dark contrast for $base", contrastRatio(dark, darkFg) >= 4.5)
            assertEquals(1f, light.alpha)
            assertEquals(1f, dark.alpha)
        }
    }

    @Test
    fun `focus accent stays readable on panel and focus highlight backgrounds`() {
        val probes = listOf(
            Color(0xFF0078D4),
            Color(0xFF007AFF),
            Color(0xFFB2D7FF),
            Color(0xFFB299EC),
            Color(0xFFFF9800),
        )
        val lightPanel = Color(0xFFFAF9F6)
        val darkPanel = Color(0xFF1C1C1E)
        for (base in probes) {
            for (dark in listOf(false, true)) {
                val accent = readableAccent(base, dark)
                val panel = if (dark) darkPanel else lightPanel
                assertTrue("accent on panel $base dark=$dark", contrastRatio(accent, panel) >= 4.5)
                assertTrue(
                    "accent on focus $base dark=$dark",
                    contrastRatio(accent, focusHighlightColor(dark)) >= 4.5,
                )
                assertEquals(1f, accent.alpha)
            }
        }
    }

    @Test
    fun `light mode softens the highlight toward the light surface`() {
        val base = Color(0xFFB299EC)
        val light = readableHighlight(base, dark = false)
        assertTrue("light highlight should be lighter than the raw selection color", light.luminance() > base.luminance())
        assertTrue(contrastRatio(light, Color(0xFF2B2B2B)) >= 4.5)
    }

    @Test
    fun `parses KDE selection background`() {
        val text = """
            [Colors:View]
            BackgroundNormal=255,255,255

            [Colors:Selection]
            BackgroundNormal=178,153,236
            ForegroundNormal=0,0,0
        """.trimIndent()
        assertEquals(0xFFB299EC.toInt(), parseKdeSelectionBackground(text)?.toArgb())
        assertEquals(0xFF3DAEE9.toInt(), parseKdeSelectionBackground("[Colors:Selection]\nBackgroundNormal=#3daee9\n")?.toArgb())
        assertNull(parseKdeSelectionBackground("[Colors:View]\nBackgroundNormal=255,255,255\n"))
    }

    @Test
    fun `parses Windows accent and classic highlight registry output`() {
        val accent = """
            HKEY_CURRENT_USER\Software\Microsoft\Windows\DWM
                AccentColor    REG_DWORD    0xffd47800
        """.trimIndent()
        assertEquals(0xFF0078D4.toInt(), parseWindowsAccentRegistry(accent)?.toArgb())

        val classic = """
            HKEY_CURRENT_USER\Control Panel\Colors
                Hilight    REG_SZ    0 120 215
        """.trimIndent()
        assertEquals(0xFF0078D7.toInt(), parseWindowsClassicRegistry(classic)?.toArgb())
    }

    @Test
    fun `parses macOS accent and text highlight`() {
        assertEquals(0xFF007AFF.toInt(), parseMacAccent("4")?.toArgb())
        assertEquals(0xFF8E8E93.toInt(), parseMacAccent("-1")?.toArgb())
        assertNull(parseMacAccent(""))
        assertEquals(0xFFB2D7FF.toInt(), parseMacHighlightRgb("0.698039 0.843137 1.000000 Blue")?.toArgb())
        assertNull(parseMacHighlightRgb("not a color"))
    }

    @Test
    fun `parses GNOME accent names`() {
        assertEquals(0xFF3584E4.toInt(), parseGnomeAccentName("'blue'")?.toArgb())
        assertEquals(0xFF9141AC.toInt(), parseGnomeAccentName("purple")?.toArgb())
        assertNotNull(parseGnomeAccentName("'orange'"))
        assertNull(parseGnomeAccentName("'unknown'"))
    }
}
