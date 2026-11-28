package orilumn.reader.engine.laying

/**
 * S7：**英文音节断点**源（K-L + 软连字符），只对**自然语言散文**生效。
 *
 * ## 适用范围（刻意窄）
 *
 * 只对**散文位置**注入。**代码不走这里** —— 见 [CodeIdentifierBreakSource]：K-L 是为散文设计的，
 * `parse_config_file` 按音节断会产出 `parse_con-fig_file`，既不认得又破坏可读性，
 * 浏览器对代码也是用 `overflow-wrap` 硬切（R1）。
 *
 * 「散文位置」由 [orilumn.reader.engine.skia.InhouseParagraphBreaker] 判定，两种形态：
 * ① 叶块不是代码（`tag` ∉ `CODE_TAGS`）且该位置**不在**任何行内代码 run 内；
 * ② 行内代码 run 与散文相接的**边界位置**（判据见 [RegionScopedBreakSource]）。
 * ⚠ 例外：行内代码里的**独立英文单词**由 [CodePlainWordHyphenationSource] 在同一分区里按音节断；
 * 那是有结构边界的标识符被本 source 屏蔽后，为「普通英文词也该能断」留的口子，两者判据互斥。
 * ⚠ Q18 之前只判 ①，于是行内 `<code>` 内部也拿到了本 source（真机实测 `wrapping_add`
 * 被断成 `wrap` ‖ `ping_add`）—— 与 [CodeIdentifierBreakSource] 的规则直接冲突。
 *
 * ## 断点即「连字符该出现的位置」
 *
 * [Hyphenator] 给的是词内音节边界。**行恰在某个音节边界断开时，行尾必须补一个
 * [HYPHEN_GLYPH]**（CSS Text 4 `hyphenate-character` 的默认取值）——本类用
 * [BreakOpportunitySet.markHyphen] 标这件事，断行侧据此**预留连字符宽**（否则超版心），
 * 绘制侧据此**落墨**。与软连字符（`&shy;`，[SoftHyphenBreakSource]）是同一类断点：
 * 区别仅在于 SHY 的槽位是那个字符本身，而 K-L 断词没有槽位、要在行末**外新增**一个字位。
 *
 * ## 复合词：K-L 音节点要过一遍结构性边界
 *
 * `PowerShell` 的 K-L 断点是 `[3, 5]`（`Pow|er|Shell`），但用户口径是「`Pow` 后面不能断」：
 * 复合词只能在**词素之间**断（`Power|Shell`），不能在词素内部断。故 [markWord] 对含驼峰 /
 * 字母数字交界的段只保留落在结构性边界上的音节点；判据来自 [LatinIdentifierBoundaries]，
 * 与 [CodeIdentifierBreakSource] 同一份。`_` / `-` 连接的词素本就被本类按非字母切开，不受影响。
 *
 * ## 语言来源
 *
 * 目前统一按 `en`（[Hyphenator] 只有 en 表）。接入元素 `lang` 属性是下一步 ——
 * `BreakOpportunitySource` 形状允许，但 source 拿不到 `ComputedStyle`，需在接线处按 `tag`
 * 之外的维度决定用哪个 source，见 docs 29g。
 */
object EnglishHyphenationSource {

    /** 最小词长：短于此不断（太短的词断出来两侧都不成词）。 */
    private const val MIN_WORD = 6

    /** 按语言的 source 缓存：同一叶多次排版（翻页回看）不该重建。 */
    private val byLang = HashMap<String, BreakOpportunitySource>()

    /** 取该语言的断词源（未加载语言返 [NoHyphenation]，退到 R1 硬切）。 */
    fun forLang(lang: String): BreakOpportunitySource =
        byLang.getOrPut(lang) {
            if (lang in Hyphenator.loadedLanguages()) LangHyphenationSource(lang) else NoHyphenation
        }

    /** 实际断词实现（一个固定语言）。不可变、可缓存。 */
    class LangHyphenationSource(private val lang: String) : BreakOpportunitySource {
        override fun mark(text: CharSequence, into: BreakOpportunitySet) {
            val n = text.length
            var wordStart = 0
            var i = 0
            while (i <= n) {
                if (i == n || !isWordChar(text[i])) {
                    if (i - wordStart >= MIN_WORD) {
                        markWord(text.subSequence(wordStart, i), wordStart, into)
                    }
                    wordStart = i + 1
                }
                i++
            }
        }

        private fun markWord(word: CharSequence, base: Int, into: BreakOpportunitySet) {
            // 词内可能因数字/连字符被拆开，只对纯字母段断词。
            var s = 0
            while (s < word.length) {
                if (!isLatin(word[s])) { s++; continue }
                var e = s
                while (e < word.length && isLatin(word[e])) e++
                if (e - s >= MIN_WORD) {
                    val seg = word.subSequence(s, e)
                    // 复合词（`PowerShell` / `fooBar` / `getHTTPResponse`）只在**词素边界**断：
                    // K-L 在单个词素内部给的音节点（PowerShell 的 `Pow|er`）全部屏蔽，否则会断成
                    // `Pow-` / `erShell` —— 用户明确「`Pow` 后面不能断」。`_` / `-` 连接的词素
                    // 已被 markWord 按非字母切开，这里只处理同一个字母段里的驼峰 / 数字交界。
                    // 判据与代码标识符共用 [LatinIdentifierBoundaries]，避免两处规则漂移。
                    val structural = LatinIdentifierBoundaries.camel(seg)
                    val hasStructure = structural.isNotEmpty()
                    // 音节断点 = **要补连字符**的断点（与 `&shy;` 同类），故用 markHyphen。
                    for (p in Hyphenator.hyphenate(seg.toString(), lang = lang)) {
                        if (hasStructure && p !in structural) continue
                        into.markHyphen(base + s + p)
                    }
                }
                s = e
            }
        }
    }

    /** 未加载语言：不加任何断点，由 R1 兜底硬切。**显式类型**，不是「空实现」以便区分。 */
    object NoHyphenation : BreakOpportunitySource {
        override fun mark(text: CharSequence, into: BreakOpportunitySet) = Unit
    }

    private fun isWordChar(c: Char): Boolean = isLatin(c) || c.isDigit() || c == '\'' || c == '-'

    private fun isLatin(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '\u00C0'..'\u024F'
}