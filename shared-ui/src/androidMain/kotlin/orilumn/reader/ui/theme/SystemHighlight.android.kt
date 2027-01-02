package orilumn.reader.ui.theme

import androidx.compose.ui.graphics.Color

/** Android 暂无统一读取系统强调色的入口，由公共层回退默认高亮蓝。 */
internal actual fun platformHighlightColor(dark: Boolean): Color? = null
