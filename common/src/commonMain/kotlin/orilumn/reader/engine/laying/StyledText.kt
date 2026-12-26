package orilumn.reader.engine.laying

import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.FontVariant
import orilumn.reader.engine.css.TextTransform
import orilumn.reader.engine.css.WhiteSpace
import orilumn.reader.engine.css.WhiteSpaceNormalize
import orilumn.reader.engine.html.MarkupElement

/**
 * P1-2: 样式化叶文本单源（pure JVM）。
 *
 * 盒流 `absorbedText` / engine-skia 塑形 `emitPlainText` / 着色·字体·基线 run
 * 收集 / 轻路径字符计数必须从同一归一化字符串取同一字符，否则 run 下标与字符错位、
 * 重轻两路 `globalCharStarts` 漂移（路线图 §6 inv.1）。
 *
 * 语义：
 *  - 每个文本节点按其继承的 `white-space` 归一（[WhiteSpaceNormalize.normalizeNode]）；
 *  - 归一后按节点 `text-transform` 变大小写（P3-c；1:1 字符数不变），`small-caps`
 *    额外 uppercase 并把原小写 run 切成小字号段（[StyledSegment.smallCaps]）；
 *  - 生成内容（P3-c [genOf]）：`::before/::after` 字符串按文档序拼进首尾
 *    （[GeneratedContent.resolveStrings] 预求值，字符流同步）；无生成 CSS 章节的裸 `q`
 *    就地按祖先深度配引号（零级联开销）；
 *  - 叶级收尾按叶块的 `white-space` 去首尾（[WhiteSpaceNormalize.finishLeaf]），
 *    首尾裁剪量同步扣减首尾文本节点的贡献长度（run 坐标系恒对齐）。
 *  - `<br>` → `\n`、`img` → U+FFFC（任何模式不断，调用方分段语义不变）；
 *    块/隐藏子树无贡献。
 *
 * @property segments 归一化后的有序段（文本节点段 `node != null`；`<br>`/`<img>` 标记段
 *   `node == null`）。段文本长度即该段在叶文本中的字符数。
 * @property text 叶文本（`segments` 拼接，已做叶级收尾）。
 */
class StyledSegments(val segments: List<StyledSegment>) {
    val text: String = segments.joinToString("") { it.text }

    /** 每个文本节点的归一化后贡献长度（run 收集的下标依据；零长度节点不产出区间）。 */
    fun lengths(): Map<MarkupElement, Int> {
        val out = HashMap<MarkupElement, Int>()
        for (s in segments) {
            val n = s.node
            if (n == null || !n.isText) continue
            out[n] = (out[n] ?: 0) + s.text.length
        }
        return out
    }
}

/**
 * 一段归一化文本（P3-c 扩展字段全默认即旧行为）。
 *
 * @property genStyle 生成/引号段的伪元素（或 `q`）计算样式：run 收集优先用它
 *   取色/字体/位移（`::before` 继承原发元素，浏览器同式）；作者文本段恒 null。
 * @property smallCaps `small-caps` 原小写 run（0.8 字号，字体收集单列成段）。
 * @property synthetic 合成段（批注嵌入）：有屏幕字、没有原文对应。`node` 恒 null（不继承
 *   叶块的装饰/链接/注音），格式只从 [genStyle] 取；run 收集按「痕迹字符」处理（见
 *   `docs/批注嵌入段落-实施方案.md` §3.5）。默认 false = 旧行为。
 */
class StyledSegment(
    val node: MarkupElement?,
    val text: String,
    val genStyle: ComputedStyle? = null,
    val smallCaps: Boolean = false,
    val synthetic: Boolean = false,
)

/**
 * 叶内一段**合成文字**（批注嵌入）：插在叶文本 [localOffset] 处、参与断行与分页。
 *
 * 与 `::before/::after` 走同一条 `genStyle` 通道（着色/字体/基线/装饰/行内盒五家收集器
 * 一次到位），差别只是位置在叶中间、且被标成「非作者」。
 *
 * @property localOffset 叶「已完成收尾」文本内的偏移（[StyledSegments.text] 坐标系）。
 *   同一偏移多条按列表顺序依次插入（调用方按稳定序排好）。
 * @property text 批注文字（普通空白已归一，硬换行保留，见方案 §8.3）。
 * @property style 批注合成样式（由锚点叶的计算样式派生，见方案 §8）。
 * @property key 批注 id（同一条批注跨段合并行内盒用；0 = 不合并）。
 */
class InlineInject(
    val localOffset: Int,
    val text: String,
    val style: ComputedStyle,
    val key: Long = 0L,
)

/**
 * 把合成段按 [InlineInject.localOffset] 拼进收尾后的段表（偏移越界钳到叶首/叶尾）。
 *
 * 偏移语义：`localOffset = n` 表示「第 n 个字**之后**」的插入点（0 = 叶首、叶长 = 叶尾）。
 * 段表是按元素切的，一个长文本节点本身就是一整段 ⇒ 插入点常落在段**内部**，必须把该段切成
 * 前后两段（`text` 切片），否则合成段会被推到这个元素的全部文字之后（位置错一整个节点）。
 * 同一偏移多条按 [injects] 的既有顺序依次插入（调用方按稳定序排好）。
 */
private fun spliceInjects(segs: StyledSegments, injects: List<InlineInject>): StyledSegments {
    if (injects.isEmpty()) return segs
    val list = segs.segments
    val textLen = segs.text.length
    val ordered = injects.sortedBy { it.localOffset }
    val out = ArrayList<StyledSegment>(list.size + ordered.size * 2)
    var k = 0
    var pos = 0
    fun synth(i: Int) {
        val inj = ordered[i]
        if (inj.text.isEmpty()) return
        out.add(StyledSegment(null, inj.text, genStyle = inj.style, synthetic = true))
    }
    for (s in list) {
        val a = pos
        val b = pos + s.text.length
        var cur = a
        // 段首及段首之前的插入点：先落合成段（与 `::before` 同位置）。
        while (k < ordered.size && ordered[k].localOffset.coerceIn(0, textLen) <= a) {
            synth(k)
            k++
        }
        // 段内插入点：切成 [cur, o) + 合成段，位置逐段前移。
        while (k < ordered.size) {
            val o = ordered[k].localOffset.coerceIn(0, textLen)
            if (o >= b) break
            if (s.text.isNotEmpty()) {
                out.add(
                    StyledSegment(
                        s.node, s.text.substring(cur - a, o - a),
                        genStyle = s.genStyle, smallCaps = s.smallCaps, synthetic = s.synthetic,
                    ),
                )
            }
            synth(k)
            cur = o
            k++
        }
        if (s.text.isNotEmpty()) {
            val from = cur - a
            out.add(
                if (from == 0) s else StyledSegment(
                    s.node, s.text.substring(from),
                    genStyle = s.genStyle, smallCaps = s.smallCaps, synthetic = s.synthetic,
                ),
            )
        }
        pos = b
    }
    // 叶尾之后的插入点（含锚在叶末的批注）。
    while (k < ordered.size) {
        synth(k)
        k++
    }
    return StyledSegments(out)
}

/**
 * `::first-letter` 伪元素计算样式查找（原发元素 → 样式；null = 无该伪元素规则 / 未命中）。
 *
 * 与 [GenOf] 同为「按叶根懒解＋缓存」的入参：章节级开关关掉时调用方整个传 null，
 * 下游（[styledSegments] 与各 run 收集器）一个字都不多算。
 */
typealias FirstLetterOf = (MarkupElement) -> ComputedStyle?

/**
 * 构建 [root] 叶内的样式化段。
 *
 * @param wsOf 任一节点（含文本节点）的有效 `white-space`；缺省回退链由调用方决定
 *   （重路径：整章样式表＋父级回退；轻路径：懒级联；匿名叶：容器样式）。
 * @param leafWs 叶块自身的 `white-space`（叶级收尾依据）。
 * @param genOf P3-c 生成内容查找（`::before/::after` 预求值；空即无，旧路径）。
 * @param styleOf P3-c 样式回退（`text-transform`/`small-caps`/`quotes`/`q` 着色依据；
 *   null 即全按旧行为：无变换、默认引号）。
 * @param firstLetterOf `::first-letter` 伪元素计算样式查找（[root] → 样式；null = 无该规则，
 *   整叶单段）。命中时首字（含其前的引号/开括号）单独成段并携带该伪元素样式，其余字符照旧 ——
 *   文本与字符数一个都不变，只多一个段边界（浏览器同式：只有首字吃 `::first-letter`）。
 *
 * 标记段（`<br>`/`<img>`）同样携带其节点：着色沿用旧语义（img 槽位带其继承色，
 * br 永空），字体/基线恒空。
 */
fun styledSegments(
    root: MarkupElement,
    wsOf: (MarkupElement) -> WhiteSpace,
    isExcluded: (MarkupElement) -> Boolean,
    isBlock: (MarkupElement) -> Boolean,
    leafWs: WhiteSpace,
    genOf: GenOf = EmptyGen,
    styleOf: ((MarkupElement) -> ComputedStyle?)? = null,
    firstLetterOf: FirstLetterOf? = null,
): StyledSegments {
    if (root.tag == "table" || root.tag == "img") return StyledSegments(emptyList())
    if (root.isText) {
        // 合成匿名 run 叶：整段按容器 white-space 一次归一 + 收尾，与轻/重两路排版、字符投影
        // （[normalizeAnonymousRun]）同一串文字。少了叶级收尾，首尾空白会让修订区间与排版错位。
        val t0 = normalizeAnonymousRun(root.text, leafWs)
        if (t0.isEmpty()) return StyledSegments(emptyList())
        val out = ArrayList<StyledSegment>()
        addTextSeg(out, root, t0, styleOf)
        return spliceInjects(StyledSegments(out), genOf(root)?.inlines.orEmpty())
    }
    // `::first-letter`：只对**原发元素**（叶根）解一次；匿名叶（`root.isText`）没有伪元素语义，
    // 上面已早退。命中与否由调用方的章节级开关决定（无该规则的书连查找都不建）。
    val firstLetter = firstLetterOf?.invoke(root)
    val segs = ArrayList<StyledSegment>()
    val rootQuotes = styleOf?.invoke(root)?.quotes ?: orilumn.reader.engine.css.DEFAULT_QUOTES
    fun walk(node: MarkupElement, qDepth: Int, quotes: List<String>) {
        // P3-c: ::before（phase-1 预求值字符串；空即无）。
        genOf(node)?.before?.let { g ->
            if (g.text.isNotEmpty()) segs.add(StyledSegment(node, g.text, genStyle = g.style))
        }
        for (c in node.children) {
            when {
                isExcluded(c) -> Unit
                // `isBlock` = 「此处截断，不吸收本节点」（§16.3 块边界）。**必须排在 `c.isText`
                // 之前**：Q15 的格内匿名块就是靠块判据排掉 run 外的**文本**兄弟
                // （`<td>前<p>中</p>后</td>` 的 `前`/`后`），排在文本之后排不掉。
                // 现有全部生产判据都是按 tag 的（`BOX_BLOCK_TAGS`/`display:block`），对文本节点
                // 恒 false ⇒ 既有调用方逐值不变。
                isBlock(c) -> Unit
                c.isText -> {
                    val t0 = WhiteSpaceNormalize.normalizeNode(c.text, wsOf(c))
                    if (t0.isNotEmpty()) addTextSeg(segs, c, t0, styleOf)
                }
                c.tag == "br" -> segs.add(StyledSegment(c, "\n"))
                c.tag == "img" -> segs.add(StyledSegment(c, "￼"))
                // P3-c: 行内裸 q（无生成 CSS 章节的零开销路径；phase 开时 gen 条目已含引号）。
                c.tag == "q" && genOf(c)?.genDeclared != true -> {
                    val qStyle = styleOf?.invoke(c)
                    val qQuotes = qStyle?.quotes ?: quotes
                    val open = GeneratedContent.openAt(qDepth, qQuotes)
                    if (open.isNotEmpty()) segs.add(StyledSegment(c, open, genStyle = qStyle))
                    walk(c, qDepth + 1, qQuotes)
                    val close = GeneratedContent.closeAt(qDepth, qQuotes)
                    if (close.isNotEmpty()) segs.add(StyledSegment(c, close, genStyle = qStyle))
                }
                else -> walk(c, qDepth, quotes)
            }
        }
        // P3-c: ::after。
        genOf(node)?.after?.let { g ->
            if (g.text.isNotEmpty()) segs.add(StyledSegment(node, g.text, genStyle = g.style))
        }
    }
    walk(root, 0, rootQuotes)
    mergeBoundarySpaces(segs, leafWs)
    val out = finishSegments(segs, leafWs)
    // 批注嵌入：合成段拼在叶级收尾之后（不参与去首尾空白/段间空格合并），再走首字切分。
    val injected = spliceInjects(out, genOf(root)?.inlines.orEmpty())
    if (firstLetter == null) return injected
    return applyFirstLetter(injected, firstLetter)
}

/**
 * `::first-letter` 分段：把**首字**（连同其前的引号/开括号）从首个文本段里切出来，单独成段并
 * 携带伪元素样式 [style]（`genStyle`，与 `::before/::after` 同一通道 ⇒ 着色/字体/装饰/行内盒
 * 五家收集器一次到位，无需各改一处）。
 *
 * 段节点沿用**原段节点**（文本节点 / 生成伪元素的原发元素）：链接区间、注音、装饰栈等按节点
 * 归属的下游消费者一字不动；字体/基线两家收 `genStyle` 优先（与「run 收集优先用它取色/字体/位移」
 * 同一契约），伪元素自己声明的字号/face 照样落到这一段。
 *
 * 只切**一个**字素簇：文本、字符数、后续段全部原样（不是重排版，只多一个段边界）。
 */
private fun applyFirstLetter(segs: StyledSegments, style: ComputedStyle): StyledSegments {
    val list = segs.segments
    // 跳过 `<br>`/`<img>` 标记段与纯空白段：它们不是「首字」。
    var k = -1
    for (i in list.indices) {
        val t = list[i].text
        if (t.isEmpty()) continue
        // 批注嵌入的合成段不是书里的字：`::first-letter` 只作用于作者文本。
        if (list[i].synthetic) continue
        val tag = list[i].node?.tag
        if (tag == "br" || tag == "img") continue
        if (t.all { it == ' ' || it == '\n' || it == '\t' }) continue
        k = i
        break
    }
    if (k < 0) return segs
    val seg = list[k]
    val cut = firstLetterUnitLength(seg.text)
    if (cut <= 0 || cut > seg.text.length) return segs
    val out = ArrayList<StyledSegment>(list.size + 1)
    out.addAll(list.subList(0, k))
    out.add(StyledSegment(seg.node, seg.text.substring(0, cut), genStyle = style))
    val rest = seg.text.substring(cut)
    // small-caps 段被切开时，余下部分保持它的小字号标记（首字自己按伪元素样式走整段字号）。
    if (rest.isNotEmpty()) out.add(StyledSegment(seg.node, rest, smallCaps = seg.smallCaps))
    out.addAll(list.subList(k + 1, list.size))
    return StyledSegments(out)
}

/** 首字前可并入的标点（引号/开括号）：CSS 2.1 §5.12.2「首字母及其前的标点」。 */
private const val FIRST_LETTER_LEAD_PUNCT = "\"'“”‘’「」『』（）()[]【】〔〕〈〉《》‹›«»"

/**
 * `::first-letter` 覆盖的字符数：前导标点（见 [FIRST_LETTER_LEAD_PUNCT]）＋一个**字素簇**
 * （CJK 一字 / 拉丁一字母＝1 码元；代理对与组合序列按整簇，避免切开半个字）。
 */
fun firstLetterUnitLength(text: String): Int {
    var i = 0
    while (i < text.length && text[i] in FIRST_LETTER_LEAD_PUNCT) i++
    if (i >= text.length) return text.length
    // 一个字素簇的近似切法：基码点 + 后续组合记号/变体选择符/ZWJ 连接串。
    i += codePointSize(text, i)
    while (i < text.length) {
        val c = text[i].code
        if (c == 0x200D && i + 1 < text.length) {
            // ZWJ 连接串：连同其后的基码点一起并入（emoji 家族/连字）。
            i += 1 + codePointSize(text, i + 1)
            continue
        }
        val isCombining = c in 0x0300..0x036F || c in 0x1AB0..0x1AFF || c in 0x20D0..0x20FF ||
            c in 0xFE00..0xFE0F
        if (!isCombining) break
        i++
    }
    return i
}

/** 起始于 [i] 的码点占几个 `Char`（代理对为 2；与 `CjkLatinSpacing` 同一纯 Int 口径）。 */
private fun codePointSize(s: String, i: Int): Int {
    val c = s[i]
    return if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) 2 else 1
}

/** 文本节点段：归一后做 `text-transform`（1:1），`small-caps` 按原大小写切小字号段。 */
private fun addTextSeg(
    segs: MutableList<StyledSegment>,
    node: MarkupElement,
    normalized: String,
    styleOf: ((MarkupElement) -> ComputedStyle?)?,
) {
    val st = styleOf?.invoke(node)
    val tt = st?.textTransform ?: TextTransform.NONE
    if ((st?.fontVariant ?: FontVariant.NORMAL) != FontVariant.SMALL_CAPS) {
        val t = if (tt == TextTransform.NONE) normalized else GeneratedContent.applyTransform(normalized, tt)
        if (t.isNotEmpty()) segs.add(StyledSegment(node, t))
        return
    }
    // small-caps 恒大写（1:1 逐字），原小写 run 标小字号。
    val (upper, mask) = GeneratedContent.applySmallCaps(normalized)
    if (upper.isEmpty()) return
    var i = 0
    while (i < upper.length) {
        var j = i + 1
        while (j < upper.length && mask[j] == mask[i]) j++
        segs.add(StyledSegment(node, upper.substring(i, j), smallCaps = mask[i]))
        i = j
    }
}

/**
 * 段间边界空格合并（CSS 空白折叠跨行内元素边界生效）：`a⬛`+`⬛b` → `a⬛b`。
 * 仅 NORMAL/NOWRAP/PRE_LINE；PRE 系原样。
 * 另按 CSS 丢弃 `<br>` 强制换行相邻空格（旧口径保留行首缩进，此处与浏览器对齐；
 * 字符流变更由 LAYOUT_VERSION 覆盖）。
 */
fun mergeBoundarySpaces(segs: ArrayList<StyledSegment>, leafWs: WhiteSpace) {
    if (leafWs != WhiteSpace.NORMAL && leafWs != WhiteSpace.NOWRAP && leafWs != WhiteSpace.PRE_LINE) return
    fun isTextSeg(s: StyledSegment) = s.node?.isText == true
    // 1) 段间双空格合并。
    var prevEndsSpace = false
    var i = 0
    while (i < segs.size) {
        val s = segs[i]
        if (isTextSeg(s) && s.text.startsWith(' ') && prevEndsSpace) {
            val stripped = s.text.drop(1)
            if (stripped.isEmpty()) {
                segs.removeAt(i)
                continue
            }
            segs[i] = StyledSegment(s.node, stripped)
        }
        prevEndsSpace = segs[i].text.endsWith(' ')
        i++
    }
    // 2) `<br>` 相邻空格剥离（NORMAL/NOWRAP 的换行只来自 br 标记段；倒序处理，
    // 使 removeAt 不影响待处理下标）。
    if (leafWs == WhiteSpace.NORMAL || leafWs == WhiteSpace.NOWRAP) {
        val markers = ArrayList<Int>()
        for (m in segs.indices) if (segs[m].node?.tag == "br") markers.add(m)
        for (m in markers.asReversed()) {
            if (m >= segs.size || segs[m].node?.tag != "br") continue
            // 前空格：marker 前一位若是文本段，剥其尾空格。
            val p = m - 1
            var markerAt = m
            if (p >= 0 && isTextSeg(segs[p]) && segs[p].text.endsWith(' ')) {
                val t = segs[p].text.dropLast(1)
                if (t.isEmpty()) {
                    segs.removeAt(p)
                    markerAt = m - 1
                } else {
                    segs[p] = StyledSegment(segs[p].node, t)
                }
            }
            // 后空格：marker 后一位若是文本段，剥其首空格。
            val q = markerAt + 1
            if (q < segs.size && isTextSeg(segs[q]) && segs[q].text.startsWith(' ')) {
                val t = segs[q].text.drop(1)
                if (t.isEmpty()) segs.removeAt(q) else segs[q] = StyledSegment(segs[q].node, t)
            }
        }
    } else {
        // PRE_LINE: 段内换行相邻空格剥离（换行只保留本身）。
        for (k in segs.indices) {
            val s = segs[k]
            if (!isTextSeg(s)) continue
            var t = s.text
            if (t.indexOf(" \n") >= 0) t = t.replace(" \n", "\n")
            if (t.indexOf("\n ") >= 0) t = t.replace("\n ", "\n")
            if (t != s.text) segs[k] = StyledSegment(s.node, t)
        }
    }
}

/**
 * 叶级收尾：NORMAL 系去首尾空格（块边界空白按 CSS 丢弃），PRE 系原样。
 * 首尾裁剪量只扣减文本节点段（`\n`/U+FFFC 不在裁剪字符集里，不会误伤标记段）。
 */
fun finishSegments(segs: List<StyledSegment>, leafWs: WhiteSpace): StyledSegments {
    val full = segs.joinToString("") { it.text }
    val trimmed = WhiteSpaceNormalize.finishLeaf(full, leafWs)
    if (trimmed.length == full.length) return StyledSegments(segs)
    var headCut = full.length - trimmed.length
    var tailCut = 0
    if (trimmed.isNotEmpty()) {
        headCut = full.indexOf(trimmed)
        if (headCut < 0) headCut = 0
        tailCut = full.length - headCut - trimmed.length
    }
    if (headCut <= 0 && tailCut <= 0) return StyledSegments(segs)
    val headEaten = IntArray(segs.size)
    val tailEaten = IntArray(segs.size)
    fun isTextSeg(k: Int) = segs[k].node?.isText == true
    var rem = headCut
    for (k in segs.indices) {
        if (rem <= 0) break
        if (isTextSeg(k)) {
            val eat = minOf(rem, segs[k].text.length)
            headEaten[k] = eat
            rem -= eat
        }
    }
    rem = tailCut
    for (k in segs.indices.reversed()) {
        if (rem <= 0) break
        if (isTextSeg(k)) {
            val eat = minOf(rem, segs[k].text.length - headEaten[k])
            tailEaten[k] = eat
            rem -= eat
        }
    }
    val out = ArrayList<StyledSegment>(segs.size)
    for (k in segs.indices) {
        val s = segs[k]
        // 标记段（br/img）不在裁剪字符集里，原样保留。
        if (!isTextSeg(k)) {
            out.add(s)
            continue
        }
        val keep = s.text.drop(headEaten[k]).dropLast(tailEaten[k])
        if (keep.isNotEmpty()) out.add(StyledSegment(s.node, keep))
    }
    return StyledSegments(out)
}

/**
 * 匿名 run 里 `<br>` 的占位符。
 *
 * 合成 `#text` 的原文是「源码文字 + 各标签的替身」拼出来的，`<br>` 和源码换行都写成 `\n`
 * 就再也分不开 —— 整段归一必然把 `<br>` 也折成空格，段内敲换行也就永远落不出真换行。
 * 所以 `<br>` 走这个**空白字符**（[Char.isWhitespace] 为真 ⇒ 「只有 br」的 run 仍旧算空、
 * 判空门不变），而归一化只按它切行、不折它（[WhiteSpaceNormalize.normalizeNode] 只折
 * `空格 / \t / \n / \r / \f`，不碰它）。
 */
const val ANON_RUN_BR: Char = '\u000B'

/**
 * 匿名 inline-run 整段归一（容器 stray 文本合成 `#text` 叶）：按容器 `white-space` 归一＋收尾。
 *
 * 与逐节点样式段（`styledSegments`）**同一串文字**是编辑能重放的前提，所以这里不只是「整段
 * 归一」：`<br>`（[ANON_RUN_BR]）两侧的空格也要照 [mergeBoundarySpaces] 第 2 条剥掉，
 * 源码换行照旧按 `white-space` 折掉。重路径塑形与轻路径计数共用，恒一致
 * （段内多节点混合 white-space 按容器近似，两路同近似）。
 */
fun normalizeAnonymousRun(raw: String, ws: WhiteSpace): String {
    if (raw.indexOf(ANON_RUN_BR) < 0) {
        return WhiteSpaceNormalize.finishLeaf(WhiteSpaceNormalize.normalizeNode(raw, ws), ws)
    }
    // 每行独立归一：源码空白（含源码换行）按容器的 white-space 处理，`<br>` 才是真换行。
    val parts = raw.split(ANON_RUN_BR)
    val sb = StringBuilder(raw.length)
    for ((i, part) in parts.withIndex()) {
        if (i > 0) sb.append('\n')
        sb.append(WhiteSpaceNormalize.normalizeNode(part, ws))
    }
    val joined = if (ws == WhiteSpace.NORMAL || ws == WhiteSpace.NOWRAP) {
        sb.toString().brTrimmed()
    } else {
        sb.toString()
    }
    return WhiteSpaceNormalize.finishLeaf(joined, ws)
}

/** 剥掉换行两侧的空格（与 [mergeBoundarySpaces] 的 br 邻位口径相同）。 */
private fun String.brTrimmed(): String {
    if (' ' !in this) return this
    val out = StringBuilder(length)
    var i = 0
    while (i < length) {
        if (this[i] == '\n') {
            while (out.isNotEmpty() && out[out.length - 1] == ' ') out.setLength(out.length - 1)
            out.append('\n')
            i++
            while (i < length && this[i] == ' ') i++
            continue
        }
        out.append(this[i])
        i++
    }
    return out.toString()
}
