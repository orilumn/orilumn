package orilumn.reader.engine.skia

import org.jetbrains.skia.Font

/**
 * 宋体横画增强（渲染层·字形光栅，实验）：只对宋体类字体做纵向轻微扩边。
 *
 * 宋体（Songti STSong SimSun 思源宋体 / Noto Serif CJK 等）天然横细竖粗；把同一字形上下
 * 各偏移半个 δ 落墨再叠合，横画上下边缘被扩开、竖画因纵向连续宽度几乎不变，从而在不改
 * advance、断行与分页的前提下单独加厚横画。
 *
 * 判据按 Skia 实际解析到的 [org.jetbrains.skia.Typeface.familyName]，不看书的 CSS 声明；
 * 回退到黑体或西文面时不会误加强。开关与 [SkiaRenderConfig.generation] 联动，默认关闭。
 */
internal object SongtiHorizontalBoost {

    /**
     * 基准纵向扩边总量（em，强度 1.0）：同一字形在 y±δ/2 各画一遍，总扩边约 δ。
     * 正文约 46px 时 ≈ 0.55px；实际值再乘 [SkiaRenderConfig.songtiHorizontalEmboldenStrength]。
     */
    const val DILATION_EM: Float = 0.012f

    private val LATIN_TOKENS = listOf(
        "song", "simsun", "nsimsun",
        "source han serif", "noto serif cjk", "noto serif sc", "noto serif tc",
    )

    /** 族名是否属于宋体类（按实际解析到的 familyName 判，含中文族名与常见别名）。 */
    internal fun isSongtiFamily(family: String?): Boolean {
        val name = family?.trim().orEmpty()
        if (name.isEmpty()) return false
        val lower = name.lowercase()
        // 仿宋带「宋」/FangSong 带 song，但笔画结构不同，不属于宋体增强范围。
        if (name.contains("仿宋") || lower.contains("fangsong") || lower.contains("fang song")) return false
        if (name.contains("宋")) return true
        return LATIN_TOKENS.any { lower.contains(it) }
    }

    /** 该字体需要做的纵向扩边总像素；非宋体、开关关闭或幅度为 0 时返回 0。 */
    internal fun verticalDilationPx(font: Font?): Float {
        if (font == null || !SkiaRenderConfig.songtiHorizontalEmboldenEnabled) return 0f
        val family = runCatching { font.typeface?.familyName }.getOrNull()
        if (!isSongtiFamily(family)) return 0f
        val strength = SkiaRenderConfig.songtiHorizontalEmboldenStrength
        if (!strength.isFinite() || strength <= 0f) return 0f
        return font.size.coerceAtLeast(1f) * DILATION_EM * strength
    }
}
