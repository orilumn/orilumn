package orilumn.reader.ui

import androidx.core.view.WindowInsetsControllerCompat

/**
 * 系统栏图标明暗只由**图标下方实际背景**决定：浅底用深色图标，深底用浅色图标。
 *
 * 书架的状态栏压在界面外壳上，阅读页的状态栏压在正文页面上；两端各自算出「浅图标还是深图标」
 * 后统一走这里，避免深浅主题下出现图标和底色同色看不见。属于 Android 平台壳，桌面端没有系统栏。
 */
fun WindowInsetsControllerCompat.applyBarIconTone(lightIcons: Boolean) {
    if (isAppearanceLightStatusBars != lightIcons) isAppearanceLightStatusBars = lightIcons
    if (isAppearanceLightNavigationBars != lightIcons) isAppearanceLightNavigationBars = lightIcons
}
