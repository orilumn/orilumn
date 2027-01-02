package orilumn.reader.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import orilumn.reader.ui.LocalPanelFocusVisible
import orilumn.reader.ui.hasPhysicalKeyboard

/** 界面配色偏好：跟随系统 / 固定浅色 / 固定深色。只管界面外壳，阅读页正文背景仍由阅读主题控制。 */
enum class ColorThemeMode {
    System, Light, Dark;

    companion object {
        fun fromName(name: String?): ColorThemeMode = when (name) {
            "light" -> Light
            "dark" -> Dark
            else -> System
        }
    }

    /** 是否真正走深色外壳；[System] 由平台决定（CMP 的桌面 actual 会读系统外观设置）。 */
    fun resolved(systemDark: Boolean): Boolean = when (this) {
        System -> systemDark
        Light -> false
        Dark -> true
    }

    val settingName: String get() = when (this) {
        System -> "system"
        Light -> "light"
        Dark -> "dark"
    }
}

/** 全应用统一强调色：最鲜艳的橙色，与书架 / 远程书库当前页圆点同色；浅深主题一致。 */
val AccentOrange = Color(0xFFFF9800)

/** 全应用统一的文本选区配色：橙色手柄 + 半透明橙底，与正文选区同一套配色。 */
private val OrangeTextSelectionColors = TextSelectionColors(
    handleColor = AccentOrange,
    backgroundColor = AccentOrange.copy(alpha = 0.25f),
)

/** 界面外壳统一调色板；面板与工具栏共用，避免书架 / 阅读面各自硬编码一套颜色。 */
data class AppPalette(
    val dark: Boolean,
    val barBg: Color,
    val barFg: Color,
    val panelBg: Color,
    val panelFg: Color,
    val panelMuted: Color,
    val panelBorder: Color,
    val panelCardBg: Color,
    val divider: Color,
    val accent: Color,
    val pressed: Color,
    val placeholderBg: Color,
    val placeholderFg: Color,
)

private val AppPaletteLight = AppPalette(
    dark = false,
    barBg = Color(0xFFFAF9F6),
    barFg = Color(0xFF232323),
    panelBg = Color(0xFFFBF9F5),
    panelFg = Color(0xFF2B2B2B),
    panelMuted = Color(0xFF777777),
    panelBorder = Color(0xFFE2DED5),
    panelCardBg = Color(0xFFF2EFE8),
    divider = Color(0xFFE2DED5),
    accent = AccentOrange,
    pressed = focusHighlightColor(false),
    placeholderBg = Color(0xFFEDEAE2),
    placeholderFg = Color(0xFF8A8378),
)

private val AppPaletteDark = AppPalette(
    dark = true,
    barBg = Color(0xFF1C1C1E),
    barFg = Color(0xFFE8E8E8),
    panelBg = Color(0xFF222224),
    panelFg = Color(0xFFE8E8E8),
    panelMuted = Color(0xFF9A9A9A),
    panelBorder = Color(0xFF343438),
    panelCardBg = Color(0xFF2B2B2E),
    divider = Color(0xFF323236),
    accent = AccentOrange,
    pressed = focusHighlightColor(true),
    placeholderBg = Color(0xFF303034),
    placeholderFg = Color(0xFF8A8A8A),
)

/** 取当前界面外壳调色板；必须在 [OrilumnAppTheme] 之下调用。 */
val LocalAppPalette = compositionLocalOf<AppPalette> { error("OrilumnAppTheme 未提供 AppPalette") }

@Composable
@ReadOnlyComposable
fun appPalette(): AppPalette = LocalAppPalette.current

/** 供阅读面板复用的同一套日/夜配色（阅读面板原本按阅读主题取色，现在跟随界面配色）。 */
fun paletteForAppTheme(dark: Boolean): AppPalette = if (dark) AppPaletteDark else AppPaletteLight

/**
 * 全应用统一外壳主题（用户层·跨平台共享）。
 *
 * 桌面端 `isSystemInDarkTheme()` 的 CMP actual 从 `LocalSystemTheme` 取系统外观，macOS / Windows /
 * Linux 都由 Compose Desktop 探测操作系统设置；Android actual 取系统夜间模式。因此 [ColorThemeMode.System]
 * 两端都是真跟随系统，不需要各端另写探测代码。
 *
 * [uiFontFamily] 是可选的界面字体覆盖：目前只有桌面 Linux 传入（跟随系统字体设置，解析见 desktopApp
 * 的 SystemUiFont）；Android 与 macOS / Windows 不传，保持 Material3 默认字体不变。
 */
@Composable
fun OrilumnAppTheme(
    mode: ColorThemeMode,
    uiFontFamily: FontFamily? = null,
    content: @Composable () -> Unit,
) {
    val dark = mode.resolved(isSystemInDarkTheme())
    val palette = paletteForAppTheme(dark)
    val scheme = if (dark) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = Color(0xFF1C1C1E),
            background = palette.panelBg,
            onBackground = palette.panelFg,
            surface = palette.panelCardBg,
            onSurface = palette.panelFg,
            surfaceVariant = palette.panelBg,
            onSurfaceVariant = palette.panelMuted,
            outline = palette.panelBorder,
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = Color.White,
            background = palette.panelBg,
            onBackground = palette.panelFg,
            surface = palette.panelCardBg,
            onSurface = palette.panelFg,
            surfaceVariant = palette.panelBg,
            onSurfaceVariant = palette.panelMuted,
            outline = palette.panelBorder,
        )
    }
    CompositionLocalProvider(
        LocalAppPalette provides palette,
        LocalPanelFocusVisible provides hasPhysicalKeyboard(),
        LocalTextSelectionColors provides OrangeTextSelectionColors,
    ) {
        if (uiFontFamily == null) {
            MaterialTheme(colorScheme = scheme, content = content)
        } else {
            MaterialTheme(colorScheme = scheme, typography = uiFontTypography(uiFontFamily), content = content)
        }
    }
}

/**
 * 把 Material3 全部标准文字样式的字体族替换为 [family]；字号、字重、行高、字距等其余属性逐一保留
 * （copy 只动 fontFamily）。Emphasized 一族样式是 material3 内部属性，外部取不到、无法替换，保持默认
 * （与改动前一致）。仅当调用方显式传入界面字体时走到这里（当前只有桌面 Linux）。
 */
private fun uiFontTypography(family: FontFamily): Typography {
    val base = Typography()
    return Typography(
        displayLarge = base.displayLarge.copy(fontFamily = family),
        displayMedium = base.displayMedium.copy(fontFamily = family),
        displaySmall = base.displaySmall.copy(fontFamily = family),
        headlineLarge = base.headlineLarge.copy(fontFamily = family),
        headlineMedium = base.headlineMedium.copy(fontFamily = family),
        headlineSmall = base.headlineSmall.copy(fontFamily = family),
        titleLarge = base.titleLarge.copy(fontFamily = family),
        titleMedium = base.titleMedium.copy(fontFamily = family),
        titleSmall = base.titleSmall.copy(fontFamily = family),
        bodyLarge = base.bodyLarge.copy(fontFamily = family),
        bodyMedium = base.bodyMedium.copy(fontFamily = family),
        bodySmall = base.bodySmall.copy(fontFamily = family),
        labelLarge = base.labelLarge.copy(fontFamily = family),
        labelMedium = base.labelMedium.copy(fontFamily = family),
        labelSmall = base.labelSmall.copy(fontFamily = family),
    )
}
