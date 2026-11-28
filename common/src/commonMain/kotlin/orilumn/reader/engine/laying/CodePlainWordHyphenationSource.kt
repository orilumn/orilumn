package orilumn.reader.engine.laying

/**
 * 代码语境里**独立英文单词**的音节断词源（排版层·下，纯函数）。
 *
 * ## 为什么要有这一条
 *
 * [CodeIdentifierBreakSource] 把代码里的**标识符**按分隔符 / 驼峰 / 数字交界断，刻意不给音节
 * 断点（`parse_config_file` 按音节断会变成 `parse_con-fig_file`）。但 `<code>` 里也会装**普通英文
 * 单词**：Kotlin 教程原文 `<code>customers</code>` 就是个变量名，同时也是正常英文词；书的语言
 * 标的是 `zh`，[EnglishHyphenationSource.forLang] 退到 [NoHyphenation]，单词内部一个断点都没有 ⇒
 * 排版只能把整个词挪到下一行，无论怎么调版心都不在词内断。
 *
 * 区分标准就是用户口径：**有结构（驼峰 / 蛇形 / 数字交界）的是标识符，交给
 * [CodeIdentifierBreakSource]；没有结构的独立单词才允许按音节断、并补连字符。**
 *
 * ## 候选判据（按空白串切，与 [CodeIdentifierBreakSource] 同一个口径）
 *
 * 一个空白串要拿音节断点，必须**同时**满足：
 *
 * 1. 长度 ≥ [MIN_WORD]；
 * 2. 全是字母（出现 `_`、`.`、数字等任一非字母字符 ⇒ 是标识符，本源不碰）；
 * 3. 无驼峰交界（`parseConfig`）也无连续大写（`HTTPServer`）——两者都是标识符形态。
 *
 * `customers` / `Customers` 通过；`wrapping_add` / `wrappingAdd` / `abc123` / `HTTPServer`
 * 全部被 ②③ 挡掉，仍走原有标识符规则（断点不带连字符）。
 *
 * ## 连字符与语言
 *
 * 断出的位置用 [BreakOpportunitySet.markHyphen]：行尾补 `-`，与 [EnglishHyphenationSource] 同口径
 * （[CodeIdentifierBreakSource] 的标识符断点才用 [BreakOpportunitySet.mark]，不补连字符）。
 *
 * 语言固定 `en`：本源接线在代码语境，拿不到 `lang` 样式通道；而代码 run 里能按音节断的自然语言
 * 词几乎都是英文，中文书里的英文词按英文音节断也是对的。需要真正按 `lang` 分表时见 docs 29g。
 *
 * ## 接线范围（只行内 `<code>`）
 *
 * 由 [orilumn.reader.engine.skia.InhouseParagraphBreaker] 只加到**行内代码 run 的内区**；
 * 整块代码（`<pre>` 等）仍走原 [codeSources]，行为逐值不变。
 */
object CodePlainWordHyphenationSource : BreakOpportunitySource {

    private const val MIN_WORD = 6

    override fun mark(text: CharSequence, into: BreakOpportunitySet) {
        val n = text.length
        var from = 0
        while (from < n) {
            while (from < n && text[from].isWhitespace()) from++
            if (from >= n) break
            var to = from
            while (to < n && !text[to].isWhitespace()) to++
            markRun(text, from, to, into)
            from = to
        }
    }

    private fun markRun(text: CharSequence, from: Int, to: Int, into: BreakOpportunitySet) {
        if (to - from < MIN_WORD) return
        // ② 非字母即标识符（下划线 / 点 / 数字 / 运算符……），本源一律不碰。
        for (i in from until to) if (!isLatin(text[i])) return
        // ③ 驼峰或连续大写是标识符形态，不是自然英文单词。
        if (LatinIdentifierBoundaries.camel(text, from, to).isNotEmpty()) return
        for (i in (from + 1) until to) {
            if (text[i - 1] in 'A'..'Z' && text[i] in 'A'..'Z') return
        }
        val word = text.subSequence(from, to).toString()
        for (p in Hyphenator.hyphenate(word, lang = "en")) {
            into.markHyphen(from + p)
        }
    }

    private fun isLatin(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '\u00C0'..'\u024F'
}
