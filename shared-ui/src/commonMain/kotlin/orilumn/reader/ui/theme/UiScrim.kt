package orilumn.reader.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * 用户层 · 共享 UI：遮罩深浅的唯一换算。
 *
 * 遮罩取被压住内容的**反色**：暗背景（夜间阅读页 / 深色界面）用浅色遮罩，
 * 亮背景用深色遮罩。透明度由 [UiScrimAlpha] 或调用方的动画统一控制。
 * 阅读面把「夜间模式开关」传进来，书架把「界面配色深浅」传进来，
 * 两处因此各按各的规则取色，不再共用同一个判断源。
 */
internal const val UiScrimAlpha = 0.4f

/** 按被遮背景深浅取遮罩基色；透明度由 [UiScrimAlpha] 或调用方的动画统一控制。 */
internal fun uiScrimColor(darkBackground: Boolean): Color = if (darkBackground) Color.White else Color.Black
