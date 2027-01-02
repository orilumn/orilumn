package orilumn.reader.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf

/**
 * 当前设备是否接有物理键盘（用户层·平台入口）：
 * - Android 读系统 Configuration.keyboard：无物理键盘的平板、手机返回 false；
 * - 桌面/键盘设备恒为 true。
 */
@Composable
expect fun hasPhysicalKeyboard(): Boolean

/**
 * 焦点/悬停高亮是否可见：由 [orilumn.reader.ui.theme.OrilumnAppTheme] 按 [hasPhysicalKeyboard] 统一提供。
 * 无物理键盘的设备不画焦点高亮（触摸设备上会被误认成选中项）；缺省 true（桌面与未包主题的单测保持原样）。
 */
val LocalPanelFocusVisible = compositionLocalOf { true }
