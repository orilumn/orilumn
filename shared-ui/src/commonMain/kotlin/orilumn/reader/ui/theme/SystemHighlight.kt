package orilumn.reader.ui.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 用户层 · 共享 UI：系统高亮色入口。
 *
 * 平台差异只留在各端 actual 里：桌面读当前系统强调色 / 文字高亮色，取不到返回 null；
 * 公共层再用 [readableHighlight] 调成与当前界面文字对比度足够的底色。
 */
internal expect fun platformHighlightColor(dark: Boolean): Color?

/**
 * 当前项文字用的平台强调色：桌面没有固定覆盖，仍由系统强调色经 [readableAccent] 适配；
 * 安卓明确使用应用橙色，不再把橙色往黑/白混成暗棕或米白。
 */
internal expect fun platformAccentColor(dark: Boolean): Color?

/** 取不到系统高亮色时的兜底（Windows / macOS 默认强调蓝）。 */
private val FallbackHighlight = Color(0xFF0078D4)

/** 焦点 / 按压底色与界面文字的最低对比度（WCAG AA 正文口径）。 */
private const val MinHighlightContrast = 4.5

/** 浅色模式下把底色再往浅底方向收一点，避免系统强调色直接铺满时过重。 */
private const val LightSurfaceMix = 0.25f

/**
 * 当前主题下的焦点 / 按压底色：优先用系统高亮色，再按深浅模式保证文字可读。
 * 浅色模式往浅底方向提亮（并额外向浅底收一点）、深色模式往深底方向压暗，只改明度不改色相走向。
 */
internal fun focusHighlightColor(dark: Boolean): Color {
    val base = platformHighlightColor(dark) ?: FallbackHighlight
    return readableHighlight(base, dark)
}

/**
 * 当前项 / 选中标记用的系统强调色（目录当前章、选中字体、筛选/页签当前项等）：
 * 与界面底色及焦点高亮底都保持 ≥ [MinHighlightContrast] 的对比度，
 * 保证同一套系统色相在普通行与焦点行上都读得清。
 */
internal fun focusAccentColor(dark: Boolean): Color {
    platformAccentColor(dark)?.let { return it }
    val base = platformHighlightColor(dark) ?: FallbackHighlight
    return readableAccent(base, dark)
}

/** 把任意系统强调色调到与界面底色和焦点高亮底都有足够对比度；纯函数，可单测。 */
internal fun readableAccent(base: Color, dark: Boolean): Color {
    val panel = if (dark) Color(0xFF1C1C1E) else Color(0xFFFAF9F6)
    val highlight = focusHighlightColor(dark)
    val opaque = Color(base.red, base.green, base.blue, alpha = 1f)
    fun enough(c: Color): Boolean =
        contrastRatio(c, panel) >= MinHighlightContrast &&
            contrastRatio(c, highlight) >= MinHighlightContrast
    if (enough(opaque)) return opaque
    val target = if (dark) Color.White else Color.Black
    for (step in 1..20) {
        val mixed = mixColor(base, target, step / 20f)
        if (enough(mixed)) return mixed
    }
    return target
}

/** 把任意系统高亮基色调到与当前界面文字对比度 ≥ [MinHighlightContrast]；浅色模式再适当调浅。纯函数，可单测。 */
internal fun readableHighlight(base: Color, dark: Boolean): Color {
    val fg = if (dark) Color(0xFFE8E8E8) else Color(0xFF2B2B2B)
    val surface = if (dark) Color(0xFF1C1C1E) else Color(0xFFFAF9F6)
    val readable = if (contrastRatio(base, fg) >= MinHighlightContrast) {
        Color(base.red, base.green, base.blue, alpha = 1f)
    } else {
        var adjusted = surface
        for (step in 1..20) {
            val mixed = mixColor(base, surface, step / 20f)
            if (contrastRatio(mixed, fg) >= MinHighlightContrast) {
                adjusted = mixed
                break
            }
        }
        adjusted
    }
    return if (dark) readable else mixColor(readable, surface, LightSurfaceMix)
}

/** WCAG 相对亮度对比度（两个颜色都按 sRGB 解析）。 */
internal fun contrastRatio(a: Color, b: Color): Double {
    val la = relativeLuminance(a)
    val lb = relativeLuminance(b)
    val hi = max(la, lb)
    val lo = min(la, lb)
    return (hi + 0.05) / (lo + 0.05)
}

private fun relativeLuminance(c: Color): Double =
    0.2126 * linearChannel(c.red) + 0.7152 * linearChannel(c.green) + 0.0722 * linearChannel(c.blue)

private fun linearChannel(v: Float): Double {
    val c = v.toDouble()
    return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
}

private fun mixColor(from: Color, to: Color, fraction: Float): Color = Color(
    red = from.red + (to.red - from.red) * fraction,
    green = from.green + (to.green - from.green) * fraction,
    blue = from.blue + (to.blue - from.blue) * fraction,
    alpha = 1f,
)
