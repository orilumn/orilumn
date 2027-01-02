package orilumn.reader.ui.reader

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import orilumn.reader.ui.theme.AccentOrange
import orilumn.reader.ui.theme.focusAccentColor
import orilumn.reader.ui.theme.focusHighlightColor

/**
 * 阅读面板共用调色板（复刻旧 `--ui-*` 日/夜配色），设置抽屉与 TOC 抽屉共用同一 Palette。
 * 面板属于界面外壳，深浅由**颜色主题**决定，不再跟阅读页正文的主题走；
 * 阅读主题（day/night）仍由 ReaderSettings 管，只在面板里作为设置项出现。内部使用——不在公共签名暴露。
 */
data class Palette(
    val bg: Color, val text: Color, val border: Color, val borderSoft: Color,
    val rowActive: Color, val focusAccent: Color, val cardBg: Color, val cardBorder: Color,
    val muted: Color, val muted2: Color, val chevron: Color,
    val switchTrack: Color, val sliderTrack: Color, val sliderBtn: Color,
    val selBg: Color, val selText: Color, val selBorder: Color,
)

internal val PanelAccent = AccentOrange
internal val PanelMut = Color(0xFF999999)

/** 批注输入框与分类管理面板共用的浅灰底。 */
internal val LightFieldBg = Color(0xFFE8E8E8)

internal fun paletteFor(scheme: String): Palette = when (scheme) {
    "night" -> Palette(Color(0xFF1C1C1E), Color(0xFFE8E8E8), Color(0xFF2C2C2E), Color(0xFF2A2A2C),
        focusHighlightColor(true), focusAccentColor(true), Color(0xFF232326), Color(0xFF343438), Color(0xFF8A8A8A), Color(0xFF909090), Color(0xFF666666),
        Color(0xFF4A4A4E), Color(0xFF3A3A3E), Color(0xFF2C2C2E), Color(0x33FF9800), AccentOrange, AccentOrange)
    else -> Palette(Color(0xFFFAF8F4), Color(0xFF2B2B2B), Color(0xFFECE9E2), Color(0xFFF0EDE6),
        focusHighlightColor(false), focusAccentColor(false), Color(0xFFFFFFFF), Color(0xFFE3DFD5), Color(0xFF999999), Color(0xFF888888), Color(0xFFBBBBBB),
        Color(0xFFC9C4BA), Color(0xFFE7E3D9), Color(0xFFF0EDE6), Color(0x1FFF9800), AccentOrange, AccentOrange)
}

/** 面板调色只认界面外壳深浅；[scheme] 参数仍保留在面板签名里给阅读主题设置项用。 */
internal fun readerPanelPalette(dark: Boolean): Palette = paletteFor(if (dark) "night" else "day")

/** Self-drawn slider thumb diameter and radius (solid circle). */
internal val SliderThumbSize = 18.dp
internal val SliderThumbR = 9.dp
