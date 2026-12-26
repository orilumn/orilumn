package orilumn.reader.desktop

import java.io.File
import org.jetbrains.skia.FontStyle
import orilumn.reader.engine.skia.systemFonts

/**
 * 桌面（Linux）系统界面字体解析：让 Compose 界面字体跟随系统字体设置。
 * （用户层·桌面平台适配；平台差异只在本文件，非 Linux 恒 null。）
 *
 * ## 为什么没有"统一 API"，以及本文件的取法
 *
 * Linux 上**没有统一的系统字体 API**：字体偏好强依赖桌面环境与窗口系统
 * （GNOME 开发者与 GTK 源码均确认——Wayland 走 GSettings / settings portal，X11 走 XSETTINGS，
 * 兜底 GTK 配置目录下的 settings.ini；fontconfig 只管"族名→字体文件"的匹配，不知道用户偏好，
 * 它的默认是 fontconfig 自己的 default，并非 DE 所选）。
 *
 * 因此本文件按 Java 生态的标准解法（与 Swing 库 FlatLaf 的 `LinuxFontPolicy` 同源）分层读取：
 *
 *  1. **XSETTINGS（主源）**——AWT 标准 API `Toolkit.getDesktopProperty("gnome.Gtk/FontName")`。
 *     XSETTINGS 是 X11 协议，而本应用的窗口层（AWT/Swing）**只认 X11**（原生 X，或 Wayland 会话下
 *     经 XWayland），所以对应用而言底层永远是 X11，XSETTINGS 天然够得着；GNOME / KDE / XFCE 都有
 *     各自的守护进程（gnome-settings-daemon / xsettingsd+kde-gtk-config / xfsettingsd）把 DE 字体
 *     桥接进 XSETTINGS。一行 API 跨 DE 通用，是与运行层最一致的读法。
 *  2. **DE 配置文件（兜底）**——没有 XSETTINGS 守护进程在跑时：KDE 读 `~/.config/kdeglobals` 的
 *     `[General] font=`，GNOME 读 `gsettings get org.gnome.desktop.interface font-name`。按
 *     `XDG_CURRENT_DESKTOP` 决定先后，避免在 KDE 上误读 gsettings 的 GNOME 默认值。
 *
 * 读到的族名一律经 fontconfig（与 Compose 解析同源：skiko `FontMgr`）校验可解析才采用；
 * 读不到 / 解析不了 / 解析不出 → 返回 null，调用方保持 Compose 默认，任何平台 / DE / WM 都不会比现状更差。
 *
 * macOS / Windows 不走这里（[isLinux] 门控恒 null）：Compose 在这两个平台本就用真系统字体
 * （macOS `.AppleSystemUIFont` / Windows `Segoe UI`），无需覆盖。
 */
object SystemUiFont {

    /** 系统界面字体族名；读不到或不可解析时 null（调用方保持 Compose 默认）。 */
    fun resolve(): String? {
        if (!isLinux) return null
        // 主源：XSETTINGS（跨 DE、与应用的 X11 运行层一致）。
        val xsettings = runCatching { xsettingsFamily() }.getOrNull()
        if (xsettings != null && resolves(xsettings)) return xsettings
        // 兜底：DE 配置文件（无 XSETTINGS 守护进程时）。按桌面环境排序。
        val de = System.getenv("XDG_CURRENT_DESKTOP").orEmpty().lowercase()
        val readers: List<() -> String?> =
            if (de.contains("kde")) listOf(::kdeglobalsFamily, ::gnomeFamily)
            else listOf(::gnomeFamily, ::kdeglobalsFamily)
        for (read in readers) {
            val family = runCatching { read() }.getOrNull() ?: continue
            if (resolves(family)) return family
        }
        return null
    }

    private val isLinux: Boolean =
        System.getProperty("os.name")?.contains("Linux", ignoreCase = true) == true

    // ---- 各设置源 ----

    /** XSETTINGS：AWT 标准 API。值是 Pango 字体描述（如 `.萍方-简,  11`）。 */
    private fun xsettingsFamily(): String? {
        val raw = java.awt.Toolkit.getDefaultToolkit()
            .getDesktopProperty("gnome.Gtk/FontName") as? String
        return parsePangoFamily(raw)
    }

    /** KDE：`~/.config/kdeglobals` 的 `[General] font=`（Qt 字体串，族名在首个逗号前）。 */
    private fun kdeglobalsFamily(): String? {
        val home = System.getProperty("user.home") ?: return null
        val f = File(home, ".config/kdeglobals")
        if (!f.isFile) return null
        return parseKdeglobals(f.readText())
    }

    /** GNOME：`gsettings get org.gnome.desktop.interface font-name`（值是单引号包裹的 Pango 描述）。 */
    private fun gnomeFamily(): String? {
        val proc = ProcessBuilder("gsettings", "get", "org.gnome.desktop.interface", "font-name")
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().use { it.readText() }.trim()
        proc.waitFor()
        if (out.length >= 2 && out.startsWith("'") && out.endsWith("'")) {
            return parsePangoFamily(out.substring(1, out.length - 1))
        }
        return null
    }

    // ---- 解析（纯函数，可单测）----

    /**
     * Pango 字体描述 → 族名。`[族名][,][样式][字号]`，只需族名（字号/样式由 Compose Typography 自管）。
     * 例：`.萍方-简,  11` → `.萍方-简`；`Noto Sans CJK SC 11` → `Noto Sans CJK SC`；`Sans Bold 10` → `Sans`。
     */
    internal fun parsePangoFamily(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val family = StringBuilder()
        for (tok in raw.split(Regex("\\s+"))) {
            if (tok.isBlank()) continue
            val t = tok.replace(",", "").trim()
            if (t.isEmpty()) continue
            if (t.toDoubleOrNull() != null) continue // 字号
            if (t.equals("bold", true) || t.equals("italic", true) || t.equals("oblique", true)) continue // 样式
            if (family.isNotEmpty()) family.append(' ')
            family.append(t)
        }
        return family.toString().trim().ifBlank { null }
    }

    /** kdeglobals 全文 → `[General]` 段的 `font=` 族名（首个逗号前）。 */
    internal fun parseKdeglobals(text: String): String? {
        var inGeneral = false
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("[")) {
                inGeneral = line == "[General]"
                continue
            }
            if (inGeneral && line.startsWith("font=")) {
                return line.removePrefix("font=").trim().substringBefore(",").trim().ifBlank { null }
            }
        }
        return null
    }

    /** fontconfig 可解析（与 Compose 解析同源：skiko `FontMgr`）。未知族返回 null ⇒ false。 */
    private fun resolves(family: String): Boolean = runCatching {
        systemFonts().matchFamilyStyle(family, FontStyle.NORMAL) != null
    }.getOrDefault(false)
}