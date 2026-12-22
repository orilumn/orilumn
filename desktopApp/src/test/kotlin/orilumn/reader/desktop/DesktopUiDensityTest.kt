package orilumn.reader.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [DesktopUiDensity] 的纯逻辑测试：解析、钳制、平台与缺省回退。 */
class DesktopUiDensityTest {
    @Test
    fun parsesKdeXftDpiAsDensity() {
        // KDE 200% 缩放写 192 = 96 × 2。
        assertEquals(2f, requireNotNull(DesktopUiDensity.densityFromXrdb("Xft.dpi:\t192\nXft.antialias: 1\n")), 1e-6f)
    }

    @Test
    fun parsesFractionalScaleDpi() {
        // 150% 缩放写 144 = 96 × 1.5。
        assertEquals(1.5f, requireNotNull(DesktopUiDensity.densityFromXrdb("Xft.dpi: 144")), 1e-6f)
    }

    @Test
    fun missingOrGarbageReturnsNull() {
        assertNull(DesktopUiDensity.densityFromXrdb("foo: bar\n"))
        assertNull(DesktopUiDensity.densityFromXrdb("Xft.dpi: abc"))
        assertNull(DesktopUiDensity.densityFromXrdb(""))
    }

    @Test
    fun resolveLinuxUsesClampedXftDpi() {
        assertEquals(2f, DesktopUiDensity.resolve(ambient = 1f, xrdbText = "Xft.dpi: 192", linux = true), 1e-6f)
        // 畸形值钳到 1..4，防整窗放大到不可用。
        assertEquals(4f, DesktopUiDensity.resolve(ambient = 1f, xrdbText = "Xft.dpi: 800", linux = true), 1e-6f)
        assertEquals(1f, DesktopUiDensity.resolve(ambient = 1f, xrdbText = "Xft.dpi: 48", linux = true), 1e-6f)
    }

    @Test
    fun resolveFallsBackToAmbient() {
        // 解析不到（GNOME Wayland 等写不出 Xft.dpi 的环境）沿用 ambient。
        assertEquals(1f, DesktopUiDensity.resolve(ambient = 1f, xrdbText = "nope", linux = true), 1e-6f)
        // 非 Linux 一律沿用 ambient（macOS / Windows 的 AWT 已报正确 transform）。
        assertEquals(2f, DesktopUiDensity.resolve(ambient = 2f, xrdbText = "Xft.dpi: 192", linux = false), 1e-6f)
    }
}
