package orilumn.reader.ui.theme

import androidx.compose.ui.graphics.Color
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 桌面平台适配（平台层·JVM）：读取当前系统的高亮 / 强调色。
 * 所有系统命令都只读、失败即当作取不到，由公共层回退默认蓝；不向调用方抛错。
 */
internal actual fun platformHighlightColor(dark: Boolean): Color? = when {
    osName.contains("mac") -> macHighlight(dark)
    osName.contains("win") -> windowsHighlightColor
    osName.contains("linux") -> linuxHighlightColor
    else -> null
}

/** 桌面当前项仍跟随系统强调色并做对比度适配，不设固定覆盖。 */
internal actual fun platformAccentColor(dark: Boolean): Color? = null

private val osName: String = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)

private val windowsHighlightColor: Color? by lazy {
    runCatching { readWindowsHighlight() }.getOrNull()
}

private val linuxHighlightColor: Color? by lazy {
    runCatching { readLinuxHighlight() }.getOrNull()
}

private val macAccentColor: Color? by lazy {
    runCatching {
        val raw = runCommand("defaults", "read", "-g", "AppleAccentColor")
        readMacAccentOrNil(raw)
    }.getOrNull()
}

private val macTextHighlightColor: Color? by lazy {
    runCatching {
        val raw = runCommand("defaults", "read", "-g", "AppleHighlightColor")
        parseMacHighlightRgb(raw ?: "")
    }.getOrNull()
}

private fun macHighlight(dark: Boolean): Color? =
    if (dark) macAccentColor else macTextHighlightColor ?: macAccentColor

// ---- Windows ----

private fun readWindowsHighlight(): Color? {
    // 现代 Windows 的选中/高亮跟随系统强调色（注册表里是 ABGR DWORD）。
    val accent = runCommand(
        "reg", "query", """HKCU\Software\Microsoft\Windows\DWM""", "/v", "AccentColor",
    )
    parseWindowsAccentRegistry(accent ?: "")?.let { return it }
    // 经典 / 高对比度配色：COLOR_HIGHLIGHT（Hilight 为 "R G B"）。
    val classic = runCommand(
        "reg", "query", """HKCU\Control Panel\Colors""", "/v", "Hilight",
    )
    return parseWindowsClassicRegistry(classic ?: "")
}

internal fun parseWindowsAccentRegistry(output: String): Color? {
    val match = Regex("""REG_DWORD\s+(0x[0-9a-fA-F]+|\d+)""").find(output) ?: return null
    val raw = match.groupValues[1]
    val value = raw.removePrefix("0x").removePrefix("0X").toLongOrNull(16)
        ?: raw.toLongOrNull() ?: return null
    return colorFromAbgr(value)
}

internal fun colorFromAbgr(value: Long): Color = Color(
    red = ((value shr 0) and 0xFF).toInt(),
    green = ((value shr 8) and 0xFF).toInt(),
    blue = ((value shr 16) and 0xFF).toInt(),
)

internal fun parseWindowsClassicRegistry(output: String): Color? {
    val match = Regex("""REG_SZ\s+(\d{1,3})\s+(\d{1,3})\s+(\d{1,3})""").find(output) ?: return null
    val (r, g, b) = match.destructured
    val rr = r.toIntOrNull() ?: return null
    val gg = g.toIntOrNull() ?: return null
    val bb = b.toIntOrNull() ?: return null
    if (rr !in 0..255 || gg !in 0..255 || bb !in 0..255) return null
    return Color(rr, gg, bb)
}

// ---- Linux（KDE / GNOME）----

private fun readLinuxHighlight(): Color? {
    val de = System.getenv("XDG_CURRENT_DESKTOP").orEmpty().lowercase(Locale.ROOT)
    val readers: List<() -> Color?> =
        if (de.contains("kde")) listOf(::readKdeHighlight, ::readGnomeHighlight)
        else listOf(::readGnomeHighlight, ::readKdeHighlight)
    for (read in readers) {
        val color = runCatching { read() }.getOrNull()
        if (color != null) return color
    }
    return null
}

private fun readKdeHighlight(): Color? {
    val configHome = System.getenv("XDG_CONFIG_HOME")
        ?.takeIf { it.isNotBlank() }
        ?: System.getProperty("user.home")?.let { "$it/.config" }
        ?: return null
    val file = File(configHome, "kdeglobals")
    if (!file.isFile) return null
    return parseKdeSelectionBackground(file.readText())
}

internal fun parseKdeSelectionBackground(text: String): Color? {
    var inSelection = false
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.startsWith("[")) {
            inSelection = line == "[Colors:Selection]"
            continue
        }
        if (inSelection && line.startsWith("BackgroundNormal=")) {
            return parseKdeColor(line.substringAfter('=').trim())
        }
    }
    return null
}

internal fun parseKdeColor(raw: String): Color? {
    val v = raw.trim()
    if (v.startsWith("#")) {
        val hex = v.removePrefix("#")
        if (hex.length != 6) return null
        val value = hex.toLongOrNull(16) ?: return null
        return Color(
            red = ((value shr 16) and 0xFF).toInt(),
            green = ((value shr 8) and 0xFF).toInt(),
            blue = (value and 0xFF).toInt(),
        )
    }
    val parts = v.split(',').map { it.trim() }
    if (parts.size < 3) return null
    val rgb = parts.take(3).map { it.toIntOrNull() ?: return null }
    if (rgb.any { it !in 0..255 }) return null
    return Color(rgb[0], rgb[1], rgb[2])
}

private fun readGnomeHighlight(): Color? {
    val out = runCommand("gsettings", "get", "org.gnome.desktop.interface", "accent-color")
    return parseGnomeAccentName(out ?: "")
}

internal fun parseGnomeAccentName(raw: String?): Color? {
    val name = raw?.trim()?.trim('\'')?.trim('"')?.lowercase(Locale.ROOT) ?: return null
    return when (name) {
        "blue" -> Color(0xFF3584E4)
        "teal" -> Color(0xFF2190A4)
        "green" -> Color(0xFF3A944A)
        "yellow" -> Color(0xFFC88800)
        "orange" -> Color(0xFFED5B00)
        "red" -> Color(0xFFE62D42)
        "pink" -> Color(0xFFD56199)
        "purple" -> Color(0xFF9141AC)
        "slate" -> Color(0xFF6F8396)
        else -> null
    }
}

// ---- macOS ----

internal fun parseMacHighlightRgb(raw: String): Color? {
    val parts = raw.trim().split(Regex("\\s+")).take(3).map { it.toDoubleOrNull() ?: return null }
    if (parts.any { it !in 0.0..1.0 }) return null
    return Color(parts[0].toFloat(), parts[1].toFloat(), parts[2].toFloat())
}

internal fun parseMacAccent(raw: String): Color? {
    val value = raw.trim().toIntOrNull() ?: return null
    return when (value) {
        -1 -> Color(0xFF8E8E93) // graphite
        0 -> Color(0xFFFF3B30) // red
        1 -> Color(0xFFFF9500) // orange
        2 -> Color(0xFFFFCC00) // yellow
        3 -> Color(0xFF28CD41) // green
        4 -> Color(0xFF007AFF) // blue
        5 -> Color(0xFFAF52DE) // purple
        6 -> Color(0xFFFF2D55) // pink
        else -> null
    }
}

/** 默认 / 多色强调时 macOS 取系统蓝。 */
private fun readMacAccentOrNil(raw: String?): Color? =
    if (raw.isNullOrBlank()) Color(0xFF007AFF) else parseMacAccent(raw)

private fun runCommand(vararg command: String): String? {
    val proc = ProcessBuilder(*command)
        .redirectErrorStream(true)
        .start()
    val finished = proc.waitFor(CommandTimeoutMs, TimeUnit.MILLISECONDS)
    if (!finished) {
        proc.destroyForcibly()
        return null
    }
    return proc.inputStream.bufferedReader().use { it.readText() }.trim()
}

private const val CommandTimeoutMs = 1_500L
