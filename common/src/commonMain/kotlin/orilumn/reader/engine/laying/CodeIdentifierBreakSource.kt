package orilumn.reader.engine.laying

/**
 * S7 第一步：**代码标识符**的断点源（纯函数、无外部数据依赖）。
 *
 * ## 为什么代码标识符**不走**音节断词（K-L），这是有意的
 *
 * K-L 是为**自然语言散文**设计的（德语前缀 `Grund-` / `ver-`）。而 `parse_config_file`
 * 是代码标识符，按音节断会产出 `parse_con-fig_file` —— 既不是英文读者认得的断法，
 * 也破坏代码可读性。**浏览器对代码同样不套 `hyphenation: auto`**，而是用
 * `overflow-wrap: break-word` 硬切（即本仓 R1 已有的兜底）。
 *
 * ⚠ 例外：**没有结构边界的独立英文单词**（`customers`）不归本 source 管，由
 * [CodePlainWordHyphenationSource] 按音节断并补连字符。本 source 只处理有分隔符 / 驼峰 /
 * 数字交界的**标识符**；四级全不中的纯字母串在这里仍然不给断点，让给那条例外。
 *
 * 故本 source 按下面的**优先级**给断点；每一级只在上一级对当前空白串没有产出时才启用：
 *
 * 1. **分隔符之后**：`.` `\` `/` `-` `_` `,` 等标点/运算符字符。
 *    - 首字符除外：串首那个分隔符后面不标（`".foo"` 不会断成 `"."` ‖ `"foo"`）；
 *    - 连续标点视作**一个整体**，只在最后一个后面断：`a///b` 标 `///` 之后，`x->y` 标 `->` 之后，
 *      `a::b` 标 `::` 之后，`a?:b`、`a??b`、`a==>b`、`a&&b` 同理。这一条用「连续非字母数字的
 *      ASCII/Latin 标点算一组」的通用规则，不必穷举编程语言的运算符。簇**中间**由代码语境的
 *      禁则单源（[isBreakOpportunityInCode] / [CodeKinsokuBreakSource]）统一否决 ——
 *      否则 `-` 在 `breakAfter` 里会放行 `x-|>`（`-` 之后）。散文侧仍走原 [isBreakOpportunity]，
 *      T2d 实测的 `/|(` `]|(` 等格子零回归。
 * 2. **驼峰交界**：小写/数字 → 大写（`parse|Config|File`、`get|User|By|Id`），
 *    不含连续大写（`HTTPServer` 不断）。
 * 3. **英文与数字的交界**：`abc|123`、`123|abc`。
 * 4. 都没有 ⇒ 不额外给断点，由断行器的 **R1 core** 在英文数字串的任意位置硬切
 *    （「允许在任意位置断行」由兜底承担，不在本 source 里造一批固定 chunk 断点）。
 *
 * ## 为什么不改禁则表，而是加一个 source
 *
 * `.` 在 [KinsokuRules.ZH_EN] 的 `noBreakBefore` 里（`.` 不能出现在行首 ⇒ `config|.file` 禁断），
 * 这对**中文散文**是对的（句号不能落行首），对**代码**则不然。两条规则语境不同，
 * 但 [BreakOpportunitySource] 只**置位不清位**（[BreakOpportunitySet.of] 顺序无关），
 * 所以本 source 可安全地在 `.` 之前置位，**不需要改禁则表**，也不影响散文行为。
 *
 * ## 生效范围（不全局开）：**代码语境**，含行内 run（Q18）
 *
 * 由 [orilumn.reader.engine.skia.InhouseParagraphBreaker] 按**同一个判据**（tag ∈ `CODE_TAGS`）
 * 在两处注入，**两处用的是同一个 source 集**（`codeSources()`）：① 叶块本身就是代码
 * （`pre`/`code`/`kbd`/`samp`/`tt`）→ 整段本 source；② 段落里的**行内** `<code>`/`<kbd>` run
 * → 由 [RegionScopedBreakSource] 把这些位置换成这一套（内区）**且不注入音节断词**。
 *
 * ⚠ 改动前的接线只判**叶块 tag**，于是「段落里的行内 `<code>`」走的是散文规则，
 * 在 `<code>` **内部**按音节断词（真机实测 `wrapping_add` → `wrap` ‖ `ping_add`）——
 * **违反的正是本类上面那段 KDoc 自己写的规则**。Q18 已修。
 *
 * 散文侧不注入 ⇒ 汉字与中文标点的断点行为**逐值不变**。
 *
 * ## Q18②：行内代码**也**注入本 source（已实测定为「要」）
 *
 * 决策依据（Rust 真源码 + 窄版心长标识符，走生产路径实测，证据表见 docs Q18）：
 * **不**注入时窄版心下 R1 会**硬切在字母中间**（`wrapping_add_w` ‖ `ith_capacity_c`），
 * 正是用户报的 `wrap(断行)ping_add` 那一类难看；注入后一律只在 `_` 处断。
 * 代价：标识符**本来就放得下整行**时，贪心取更靠右的 `_` 断点而不是空格断点，会切一个本可以不切的标识符。
 * 净收益，且让行内 `<code>` 与 `<pre>` 规则完全统一（整类 bug 从根上消失）。
 */
object CodeIdentifierBreakSource : BreakOpportunitySource {

    override fun mark(text: CharSequence, into: BreakOpportunitySet) {
        val n = text.length
        if (n < 2) return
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

    /** 给一个空白串标断点；四级规则按优先级短路。 */
    private fun markRun(text: CharSequence, from: Int, to: Int, into: BreakOpportunitySet) {
        // ① 标点/运算符之后：把连续标点（如 `->`、`::`、`??`、`==>`、`///`）整体扫成一段，
        //    只在最后一个之后标一次。簇中间的断点由禁则单源否决（isLatinPunctuation 两侧皆真）。
        var sawSeparator = false
        var k = from
        while (k < to) {
            if (!isLatinPunctuation(text[k])) {
                k++
                continue
            }
            val clusterStart = k
            while (k < to && isLatinPunctuation(text[k])) k++ // k = 簇末的下一个下标
            val pos = k
            if (pos >= text.length) continue // 段末不是「两字符之间」（BreakOpportunitySet 的约定）
            if (clusterStart == from && pos == clusterStart + 1) continue // 首字符除外：".foo" 不在 "." 后断
            into.mark(pos)
            sawSeparator = true
        }
        if (sawSeparator) return

        // ② 驼峰交界：小写或数字 → 大写（`parse|Config`）。**不含连续大写**（`HTTPServer` 不断）。
        //    判据与散文侧复合词共用（[LatinIdentifierBoundaries]），防止两套规则漂移。
        val camel = LatinIdentifierBoundaries.camel(text, from, to)
        if (camel.isNotEmpty()) {
            for (p in camel) into.mark(p)
            return
        }

        // ③ 英文 ↔ 数字交界：两种方向都算（`abc|123`、`123|abc`）。
        for (p in LatinIdentifierBoundaries.letterDigit(text, from, to)) into.mark(p)
        // ④ 都没有 ⇒ 交给 R1 core 任意位置硬切，这里不添固定 chunk 断点。
    }
}
