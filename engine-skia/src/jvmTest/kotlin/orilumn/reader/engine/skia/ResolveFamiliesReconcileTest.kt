package orilumn.reader.engine.skia

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * D1 行为对账（过渡断言，退役后删除）：平板旧解析器（FontPairing.SYSTEM 的 matchClass 令牌分类）
 * 与 engine-skia [SkParagraphFactory.resolveFamilies] 在代码字体栈上的分叉点。
 *
 * 旧解析器对 code-like 标签恒取 MONO；engine-skia honor 作者的非空栈（浏览器语义），
 * 这一点故意分叉；空栈仍回 monospace（与 legacy 一致）。FontPairing 退役后本测试删除。
 */
class ResolveFamiliesReconcileTest {

    @Test
    fun codeStackHonorsAuthorStackOverLegacyMono() {
        // 曾经是逐族对账矩阵的一部分：code-like 恒取 monospace。用户代码槽与书内 code 字体
        // 要求 honor 非空栈（浏览器语义：`code{font-family:Georgia}` 即按 Georgia 排），
        // 与 legacy 故意分叉；空栈仍回 monospace（与 legacy 一致）。
        val mgr = systemFonts()
        fun cls(tag: String?, families: List<String>, mono: Boolean): FontClass? =
            SkParagraphFactory.resolveFamilies(tag, families, mono, mgr)
                .firstNotNullOfOrNull { LegacySystemPairing.matchClass(it) }
        assertEquals(FontClass.SERIF, cls("code", listOf("serif"), false))
        assertEquals(FontClass.SANS, cls("pre", listOf("sans-serif"), false))
        assertEquals(FontClass.MONO, cls("code", emptyList(), false))
    }
}

/** 平板旧解析器 FontPairing.SYSTEM 的回溯快照（D1 过渡对账期使用，退役后删除）。 */
private object LegacySystemPairing {
    private val MONO_TOKENS = listOf("mono", "courier", "consolas", "menlo", "code")
    private val SERIF_TOKENS = listOf(
        "serif", "宋体", "宋", "simsun", "nsimsun", "stsong", "stzhongsong", "zhongsong", "songti",
        "source han serif", "noto serif", "han serif", "dk-songti", "dk songti",
        "times", "georgia", "tinos",
        "楷体", "kaiti", "stkaiti", "仿宋", "fangsong", "stfangsong",
        "mingliu", "mincho", "明",
    )
    private val SANS_TOKENS = listOf(
        "sans", "黑体", "黑", "hei", "yahei", "pingfang", "hiragino", "冬青",
        "source han sans", "noto sans", "han sans", "stheiti",
        "microsoft", "droidsans", "roboto",
    )

    fun matchClass(raw: String): FontClass? {
        val n = raw.lowercase()
        when (n.trim()) {
            "serif" -> return FontClass.SERIF
            "sans-serif" -> return FontClass.SANS
            "monospace" -> return FontClass.MONO
        }
        if (MONO_TOKENS.any { n.contains(it) }) return FontClass.MONO
        if (SERIF_TOKENS.any { n.contains(it) }) return FontClass.SERIF
        if (SANS_TOKENS.any { n.contains(it) }) return FontClass.SANS
        return null
    }
}

/** 旧解析器命中码类（过渡对账用）。 */
private enum class FontClass { SERIF, SANS, MONO }