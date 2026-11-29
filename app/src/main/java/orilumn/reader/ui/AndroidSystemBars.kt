package orilumn.reader.ui

import androidx.core.view.WindowInsetsControllerCompat

/**
 * 系统栏图标明暗只由**图标下方实际背景**决定：浅底用深色图标，深底用浅色图标。
 *
 * [lightBackground] 对齐 Android 的 `isAppearanceLightStatusBars` 语义：true = 背景是浅色，
 * 系统据此画深色图标。书架的状态栏压在界面外壳上；阅读页上下栏显示时压在工具栏上、
 * 收起时压在正文页面上，各端算出实际背景后统一走这里。属于 Android 平台壳，桌面端没有系统栏。
 */
fun WindowInsetsControllerCompat.applyBarIconTone(lightBackground: Boolean) {
    if (isAppearanceLightStatusBars != lightBackground) isAppearanceLightStatusBars = lightBackground
    if (isAppearanceLightNavigationBars != lightBackground) isAppearanceLightNavigationBars = lightBackground
}
