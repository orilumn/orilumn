package orilumn.reader.engine.laying

/**
 * 标点分类与行级调整契约（排版层·下：分层引擎基础设施，纯逻辑，不含量）。
 *
 * ## 所属层级与边界
 *
 * 本文件只做**分类与纯函数**：不查字体、不量 advance、不进断行/绘制。
 * 既有的两张单源判据仍是它们自己的入口，本文件不复制、不替换：
 * - 禁则：[KinsokuRules] 三张表（`noBreakBefore` / `noBreakAfter` / `breakAfter`）；
 * - 可挤压收尾类：[isSqueezableClosingPunct]（[SQUEEZABLE_CLOSING_PUNCT]）。
 *
 * 分类只是把「这个字符属于哪一类」先定下来，供 P3 相邻连排、P4 行首/行尾、P5 对齐
 * 挤压逐项复用。**未定案的体例（§5.1.10 行尾无条件半角、相邻标点取 1.5em 还是 1em、
 * 行首开括号半字挤压）一律不在本文件里做决定**，见
 * `docs/中文标点空间压缩-实施计划.md` §0/§2。
 *
 * ## P2 行级调整契约（纯函数，尚未接生产）
 *
 * [PunctuationAdjustment] 逐槽记录「位置 / 类别 / 额度 capPx / 实施 appliedPx」，
 * 与现有的单一 [BrokenLine.squeezeRatio] **分开**：`squeezeRatio` 仍只管收尾类候选的
 * 比例化施加，新的调整结果不偷偷复用或覆盖它的语义。P3 接线时才把调整结果随
 * `BrokenLine` → 塑形/盒流 → `LineAligner` 传递；在此之前本契约只做纯函数，
 * 不动任何生产版面（计划 §4：若不想扩数据契约，先停在纯函数，不得直接接生产）。
 */

/** 标点类别。`‘`/`’` 两侧都粘（既在 `noBreakBefore` 又在 `noBreakAfter`），
 * 单一类别无法表达，故 [punctuationKindOf] 按优先级归类，**两侧判据仍用
 * [isOpenPunctuation] / [isClosingPunctuation] 两个独立谓词**。 */
enum class PunctuationKind {
    OPEN,          // 开标点：开括号、开引号等（不得落行尾）
    CLOSE,         // 闭标点：句读点、闭括号、闭引号等（不得落行首）
    MIDDLE_DOT,   // 中点号：`·`（U+00B7）与 `・`（U+30FB）—— 码点不同，见下
    FIXED_HALF_WIDTH, // 固定半字宽：`·` 与 `／`（字形设计给半宽 advance，不再挤）
    TWO_EM_SPECIAL, // 两字宽特殊符号：`—`、`…`、`‥`（专门字宽，不进通用连排）
    ASCII_OR_CODE, // ASCII / 代码符号：不套用中文全角规则
    NONE,
}

/** 开标点判据：与 [KinsokuRules.ZH_EN.noBreakAfter] 同源（不另写一份表）。 */
fun isOpenPunctuation(c: Char): Boolean = KinsokuRules.ZH_EN.noBreakAfter.indexOf(c) >= 0

/** 闭标点判据：可挤压收尾类（单源 [isSqueezableClosingPunct]）加 ASCII 收尾类。
 * 不含 `/` 之外的单位符号 `%`/`℃`、连字符与省略号——它们各有专门口径。 */
fun isClosingPunctuation(c: Char): Boolean =
    SQUEEZABLE_CLOSING_PUNCT.indexOf(c) >= 0 || c in ")]}!?,.:;/‘〞"

/** 中点号：国标形式 `·`（U+00B7）与现有表里的 `・`（U+30FB）是**两个码点**，
 * 不可混写。半字宽与上下居中属字形设计，分类只认码点。 */
fun isMiddleDot(c: Char): Boolean = c == '\u00B7' || c == '\u30FB'

/** 固定半字宽符号：`·`（U+00B7）与全角分隔号 `／`（U+FF0F）。
 * ASCII `/` **不在此列**（§5.1.9 已定：行尾禁则放弃，保留 `breakAfter` 与 Skia 对齐）。 */
fun isFixedHalfWidthPunctuation(c: Char): Boolean = c == '\u00B7' || c == '\uFF0F'

/** 两字宽特殊符号：破折号 `—`、省略号 `…`/`‥`。`–`（en dash）不在此列，
 * 它与 `-`/`‐`/`‑` 同属连字符家族（§5.1.6 现状可接受，不做改动）。 */
fun isTwoEmSpecial(c: Char): Boolean = c == '\u2014' || c == '\u2026' || c == '\u2025'

/** 连字符家族（§5.1.6）：`-`、`‐`、`‑`、`–`、`—`。行首禁则已在 `noBreakBefore` 落实。 */
fun isDash(c: Char): Boolean = c in "-‐‑–—"

/** 问号／叹号叠用成员（GB/T §5.1.2）：全角 `？`（U+FF1F）与 `！`（U+FF01）。
 * 按 run 处理：两个占一个字位置、三个占两个字位置、问+叹连用占一个字位置。 */
fun isStackableQuestionExclamation(c: Char): Boolean = c == '\uFF1F' || c == '\uFF01'

/** [text] 在 [i] 前紧邻的 `？`/`！` 个数（run 的前序长度）。
 * 用**整段文本**扫描，不限于调用方传入的行窗口——行被切开时断行侧（整段）与
 * 绘制侧（行内）必须得到同一个计数，否则同一 run 两侧封顶不一致。 */
fun questionExclamationPrecedingCount(text: CharSequence, i: Int): Int {
    var count = 0
    var j = i - 1
    while (j >= 0 && isStackableQuestionExclamation(text[j])) {
        count++
        j--
    }
    return count
}

/**
 * `？`/`！` run 的**单槽额度系数**（已定案 §5.1.2）：首、次各至多 0.5em，
 * 故 run 前两槽合计额度 ≤ 1em（两个占一个字位置）；**第三及以后一律 0**，
 * 使任意长度 run 的合计额度 ≤ 1em（三个占两个字位置：自然 3em → 目标 2em，
 * 总挤压量 1em）。单字（前序 0）仍走原有收尾类额度，§5.1.10 未定案故不改。
 *
 * 系数只**收窄**额度（只减不增），墨迹 headroom 安全网仍由 `PunctuationSqueeze.widths`
 * 的 `min` 保证。
 */
fun stackableQuestionExclamationCapFactor(precedingCount: Int): Float =
    if (precedingCount >= 2) 0f else 1f

/**
 * 可参与相邻连排压缩的全角标点：全角开标点（`noBreakAfter` 且码点 ≥ U+2000，
 * ASCII 开括号不算）或可挤压收尾类。固定半字宽、两字宽特殊符号、ASCII/代码
 * 符号一律不算——W3C 的标点压缩针对 CJK 全角标点，不是英文标点。
 * 注意：本谓词只是**广义可调**，无条件紧排的判据另见 [isAlwaysTightAdjacentPair]。
 */
fun isAdjustableFullwidthPunct(c: Char): Boolean =
    !isFixedHalfWidthPunctuation(c) &&
        ((isOpenPunctuation(c) && c.code >= 0x2000) || SQUEEZABLE_CLOSING_PUNCT.indexOf(c) >= 0)

/** 点号（句读标点）：`。、，．：；？！`。只有点号能作无条件紧排的**前一槽**。 */
fun isPointPunctuation(c: Char): Boolean = c in "。，、．：；！？"

/** 全角开标点（显式名单）：前引号、前括号、前方头括号、前书名号等。
 * 排除 `’`（右单引号，属闭标点）与固定半字宽 `／`；ASCII 开括号不算。 */
fun isOpeningFullwidthPunctuation(c: Char): Boolean = c in "“‘（【『「〈《〔［｛｢"

/**
 * 闭括号/闭引号（显式名单）：`）］｝〕〉》」』】”’`，不含点号。
 */
fun isClosingBracketOrQuote(c: Char): Boolean = c in "）］｝〕〉》」』】”’"

/**
 * **常态紧排**的相邻对（括号/引号的**内侧**点号），默认就贴紧，不等齐行/空间不足：
 * - 开标点紧接点号（`“，`、`（，`、`《！`…）：点号在括号/引号**内侧**；
 * - 点号紧接闭括号/闭引号（`。”`、`。》`、`！）`…）：点号在括号/引号**内侧**。
 *
 * **外侧**（点号在括号/引号之外：`， “`、`。 （`、`” 。`、`”！`、`”？`…）
 * 不无条件紧排——外侧与文字之间的空隙保留，只在齐行/空间不足时走既有
 * 比例化收尾类应急挤压（`PunctuationSqueeze.widths`）。点号＋点号亦只应急。
 * 开标点＋开标点（`（（`、`【【`、`《〈`）、闭括号＋开标点（`”（`、`）《`）、
 * 开标点＋闭标点（`（）`）永远不挤压。
 * [i] 须在窗口 `[from, to)` 内且 `i+1` 也在窗口内——跨行切开的对不算，
 * 两侧必须用同一个窗口判据。 */
fun isAlwaysTightAdjacentPair(text: CharSequence, i: Int, from: Int, to: Int): Boolean =
    i >= from && i + 1 < to && i + 1 < text.length &&
        ((isOpeningFullwidthPunctuation(text[i]) && isPointPunctuation(text[i + 1])) ||
            (isPointPunctuation(text[i]) && isClosingBracketOrQuote(text[i + 1])))

/**
 * 相邻标点对的**单槽目标挤压**（em）：合计目标 `targetEm` 时，两槽各收
 * `(2 − targetEm) / 2` em——默认 `1.0` ⇒ 每槽 0.5em、合计收到单字宽度；
 * `1.5` ⇒ 每槽 0.25em、合计 1.5em（CLREQ 原则）。`targetEm` 不在 `(0, 2)` 时为 0（关）。
 * 实际施加量仍受墨迹 headroom 封顶（只减不增）。
 */
fun adjacentPairPerSlotEm(targetEm: Float): Float =
    if (targetEm > 0f && targetEm < 2f) (2f - targetEm) / 2f else 0f

/** 字符类别：优先级为固定半宽 → 两字宽特殊 → ASCII/代码 → 开 → 闭 → 中点号 → 无。
 * ASCII/代码先于全角开/闭判据：`/`、`!` 虽在闭标点判据里，但类别是 ASCII，
 * 不套用中文全角规则。`·` 同时是中点号与固定半宽，按 FIXED_HALF_WIDTH 归类
 * （半宽 advance 已由字体给）。`‘`/`’` 两侧都粘，按 OPEN 归类；两侧禁则请用独立谓词。 */
fun punctuationKindOf(c: Char): PunctuationKind = when {
    isFixedHalfWidthPunctuation(c) -> PunctuationKind.FIXED_HALF_WIDTH
    isTwoEmSpecial(c) -> PunctuationKind.TWO_EM_SPECIAL
    c.code < 0x3000 && !c.isLetterOrDigit() && !c.isWhitespace() && !c.isISOControl() && c != '\u00AD' ->
        PunctuationKind.ASCII_OR_CODE
    isOpenPunctuation(c) -> PunctuationKind.OPEN
    isClosingPunctuation(c) -> PunctuationKind.CLOSE
    isMiddleDot(c) -> PunctuationKind.MIDDLE_DOT
    else -> PunctuationKind.NONE
}

/**
 * P2 行级调整结果的一槽（纯数据）：[index] 是段级绝对下标，[kind] 是分类，
 * [capPx] 是额度，[appliedPx] 是按比例施加的实量。
 * 与 [BrokenLine.squeezeRatio] 分开：那是收尾类候选的单一比例，本结构按槽
 * 独立表达不同目标宽度（1.5em / 1em / 0.5em），不复用其语义。
 */
data class PunctuationAdjustment(
    val index: Int,
    val kind: PunctuationKind,
    val capPx: Float,
    val appliedPx: Float,
)

/** 按比例落一槽：`ratio <= 0` 短路为 0（绝大多数行不挤）；`ratio > 1` 不 clamp，
 * 与 [orilumn.reader.engine.skia.PunctuationSqueeze.slotSqueeze] 同口径——溢出要可判。 */
fun adjustmentApplied(capPx: Float, ratio: Float): Float =
    if (ratio <= 0f) 0f else capPx * ratio

/** 把额度表（与文本同长同坐标）按 [kinds] 与 [ratio] 转成逐槽调整结果，
 * 只保留 `capPx > 0` 的槽；[index] 是段级绝对下标。纯函数，尚未接生产。 */
fun adjustmentsForCaps(
    caps: FloatArray,
    kinds: List<PunctuationKind>,
    ratio: Float,
    baseIndex: Int = 0,
): List<PunctuationAdjustment> {
    val out = ArrayList<PunctuationAdjustment>()
    for (k in caps.indices) {
        if (caps[k] <= 0f) continue
        val kind = kinds.getOrNull(k) ?: PunctuationKind.NONE
        out.add(PunctuationAdjustment(baseIndex + k, kind, caps[k], adjustmentApplied(caps[k], ratio)))
    }
    return out
}

/** 调整结果的实施总量（纯函数，供 P3 接线后对账）。 */
fun totalAppliedPx(adjustments: List<PunctuationAdjustment>): Float =
    adjustments.fold(0f) { acc, a -> acc + a.appliedPx }
