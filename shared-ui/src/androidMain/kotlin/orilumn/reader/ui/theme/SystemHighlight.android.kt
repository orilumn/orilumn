package orilumn.reader.ui.theme

import androidx.compose.ui.graphics.Color

/** Android 暂无统一读取系统强调色的入口，统一使用应用橙色强调色。 */
internal actual fun platformHighlightColor(dark: Boolean): Color? = AccentOrange

/** 当前项文字直接用应用橙色，不再按对比度混色。 */
internal actual fun platformAccentColor(dark: Boolean): Color? = AccentOrange
