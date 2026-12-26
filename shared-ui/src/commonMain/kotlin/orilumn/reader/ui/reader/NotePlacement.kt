package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * **距离优先布点**（2026-12-07 用户定稿，即实施方案 §0.1 的九条；取代「整句 + 环 + 折行 + 就近 + 方向」的旧阶梯）。
 *
 * 口径（用户原话的落地，逐条对应）：
 *
 * 1. **距离绝对第一**：批注对应的原文与批注文字行盒之间的**任意点最短距离**（[NoteCandidate.distance]）。
 *    `第 n 圈`、`整句档 / 截断档`、`同侧`、`跨越别的批注` 这些旧阶梯全部作废。
 *    「距离绝对第一」管的是**用哪块空白**（每条批注自己的候选按距离排序），不管同一块空白里谁先占。
 * 2. 距离相同（0.5px 分桶）⇒ **上 → 右 → 下 → 左**（四个斜向归入各自的上下方向：
 *    右上算「上」、右下算「下」）。
 * 3. 同距离的短行右侧位置**从右到左**归位：本行最右那条的原文离这段空白最近，距离自然先选它；
 *    后面的批注不会去抢（它自己更远）。
 * 4. 竖直相邻（正上 / 正下）时，与原文**没错开**（原文在两侧都没有凸出 1rem）就**不许贴着放**：
 *    近侧要留够 1rem，竖直引线才画得出来；错开了（原文凸出 ≥ 1rem）或原文贴行首 / 行末
 *    （引线走页边距那一侧）才允许贴着放。L 形引线先横后竖，竖段落在框外原文凸出的那一侧。
 *    「凸出 ≥ 1rem」按**真空白**判（这块空白放得下「框宽 + 1rem」才成立，成立时框让出那 1rem），
 *    见 `NoteBubbles` 的候选生成。这条只是候选能否成立的门槛，不参与同距决胜。
 * 5. 以上都相同 ⇒ **折行数越少越优先**。
 * 6/7. 同一块空白里的多条批注**联合布放**：先看这块空白能否一起放下（[shareBlankNotes]），
 *    放下后按「各自离自己的原文最近」互相交换位置，而不是先到先得。**同一块空白里争同一处时
 *    只按内容长度决胜——长的先占，不看距离**（2026-12-08 用户定口）；距离只决定「用不用这块
 *    空白」，以及几条都放得下时区内的相对位置（各自尽量靠自己的原文）。
 * 8. 不再截断：整句折行都放不下就直接塌缩成小图标（调用方只传 `complete` 候选）。
 * 9. 引线末端尽量垂直于原文（由上 / 下 / 左 / 右四向垂直进入）——由引线布线侧落实。
 */
/** 方向名次（规则 2）：上 → 右 → 下 → 左；上下两侧的斜向归入上下。 */
internal fun noteDirectionRank(side: NoteSide): Int = when (side) {
    NoteSide.ABOVE, NoteSide.ABOVE_LEFT, NoteSide.ABOVE_RIGHT -> 0
    NoteSide.RIGHT -> 1
    NoteSide.BELOW, NoteSide.BELOW_LEFT, NoteSide.BELOW_RIGHT -> 2
    NoteSide.LEFT -> 3
    NoteSide.OTHER -> 4
}

/**
 * 同距、同方向、同折行数时，**框横向压住锚点那一带**的排在前面（2026-12-09 用户定口）。
 *
 * 「距离绝对第一」决定用哪块空白、离原文多远；这一条只在全都打平时才轮得到，用来说明
 * 「为什么框横着对准了所选的字，而不是错开一个字、或者干脆落在左侧页边距里」。
 * 段间距 / 宽行距把整条空白让出来以后，框本可以整条摆在锚点正上 / 正下方——这时候
 * 再拿错开一个字的斜角落点（甚至页边距那一列）当最近的格子，读者就看不出它指哪一句。
 *
 * 值取框与锚点横向的重叠长度（像素，0 = 完全没压住）；手搓候选没有锚点几何时按 0。
 */
private fun noteAnchorCover(c: NoteCandidate): Float {
    val a = c.anchor ?: return 0f
    return max(0f, min(c.rect.right, a.lastGlyphRight) - max(c.rect.left, a.firstGlyphLeft))
}

/** 上下族（正上 / 正下与它们两侧的斜向）：方向名次 0 = 上、2 = 下（见 [noteDirectionRank]）。 */
private fun isUpDownSide(c: NoteCandidate): Boolean {
    val rank = noteDirectionRank(c.side)
    return rank == 0 || rank == 2
}

/**
 * 上下摆法的候选之间：**压住原文的赢过完全错开的**（2026-12-13 用户定口）。
 *
 * 框落在原文正上 / 正下方、横向压住所选文字时，读者一眼看出它在说哪一段；错开到一旁的框
 * 得顺着引线找回来——真机「拉动弹簧」：左边一大片空着，框却贴在最右缘、和所选长句一个
 * 字的交叠都没有，只因为那一格挨得近。
 *
 * 只分「压住 / 没压住」这一档：两块都压着原文时仍由距离决胜（这条规则不翻越距离）——
 * 因此它只把「错开到版心右缘」那类格子排到后面，改了也最多退到最近的、看得见原文的一格。
 *
 * 只在**同一条批注**自己的候选之间用（[bestFeasibleCandidate]）：不同批注的横向重叠长度
 * 没有可比性，跨条仍按距离与规则 6 的内容长度决胜。右侧 / 左侧那一列与本行同高，
 * 不在这条规则里，短行右侧的取位不受影响。
 */
private fun noteUpDownOverlapWins(a: NoteCandidate, b: NoteCandidate): Boolean {
    if (!isUpDownSide(a) || !isUpDownSide(b)) return false
    return noteAnchorCover(a) > NOTE_GEOM_EPS && noteAnchorCover(b) <= NOTE_GEOM_EPS
}

/** 距离分桶：半像素以内的差视觉上分不出来，交给后面的判据决胜（规则 2「距离相同」）。 */
internal fun noteDistanceBucket(distancePx: Float): Int =
    (max(0f, distancePx) / 0.5f).roundToInt()

/**
 * 候选的先后（规则 1 → 5）：距离 → 方向 → 1rem 引线走廊 → 折行数 → 坐标。
 *
 * **x 是否包含原文不参与决胜**：只要近侧空档够 1rem，引线就能从中线垂直扎进原文，
 * 与「错开画 L 形」同样合法；真正画不出来的紧贴包含在候选生成时就已剔除
 * （见 `NoteCandidateScope.add`）。把它排在这里只会让「一行、正上方」输给
 * 「两行、斜上方」——正是用户 2026-12-07 指出的问题。
 *
 * 坐标只作确定性兜底：同样的输入必须给出同样的结果（同一页翻来翻去不能跳）。
 */
internal fun notePlacementOrder(): Comparator<NoteCandidate> =
    compareBy<NoteCandidate> { noteDistanceBucket(it.rankDistance) }
        .thenBy { noteDirectionRank(it.side) }
        .thenBy { if (it.corridorEnough) 0 else 1 }
        .thenBy { it.lines }
        .thenByDescending { noteAnchorCover(it) }
        .thenBy { it.rect.top }
        .thenBy { it.rect.left }
        .thenBy { it.annotationId }

/** 批注正文的有效字数（不含换行）：规则 6/7 的「内容更长」按它比。 */
private fun noteContentLength(note: NoteInk): Int = note.text.trim().count { it != '\n' }

/**
 * 两块空白是不是同一块。
 *
 * **不能用 `Rect ==`**：空白矩形是障碍外扩后切出来的浮点结果，同一块空白经不同路径算出来
 * 会差零点几像素，`==` 判不等（真机：313 与 318 的 `freeRect` 日志里完全一样，长度规则却没跑，
 * 4 字那条先占了 15 字那条脚下的空白）。
 */
internal fun sameBlank(a: Rect, b: Rect): Boolean =
    min(a.right, b.right) - max(a.left, b.left) > 1f &&
        min(a.bottom, b.bottom) - max(a.top, b.top) > 1f

/**
 * 两块空白是不是**同一块**（判「谁把这块空白当自己的近位」时用）。
 *
 * [sameBlank] 只要相交就算，用来收组——同一块空白经不同路径算出来会差零点几像素，
 * 但要放得下多条批注的两块「空白矩形」也可能**部分重叠**（样例页右侧那一列与正文上方
 * 那条横带就交叠一大块），相交就收进来会把别的空白的批注也当成这块的主人。
 * 这里要求交叠面积占较小那块九成以上，只放过「同一块空白」的浮点误差。
 */
private fun sameBlankExactly(a: Rect, b: Rect): Boolean {
    val w = min(a.right, b.right) - max(a.left, b.left)
    val h = min(a.bottom, b.bottom) - max(a.top, b.top)
    if (w <= 1f || h <= 1f) return false
    val smaller = min(a.width * a.height, b.width * b.height)
    return smaller > 0f && w * h >= smaller * 0.9f
}

/** 两个矩形有没有实质交叠（用于「这条框此刻就摆在这块空白里」）。 */
private fun overlapsRect(a: Rect, b: Rect): Boolean =
    a.left < b.right - NOTE_GEOM_EPS && b.left < a.right - NOTE_GEOM_EPS &&
        a.top < b.bottom - NOTE_GEOM_EPS && b.top < a.bottom - NOTE_GEOM_EPS

/**
 * 两块框是不是**争同一处**（规则 6「两条想的落点重叠时，长的先占」的判定）。
 *
 * 只认实打实干到一块去：交叠面积达到较小那块的**一半**。差十几像素的贴边不算争抢——
 * 那一类交给排列互相错开一点就行，谁都不必跳到隔行去（2026-11-03「只压住十几像素」
 * 的定口）。量的是 [NoteCandidate.solid]（真正落墨的那一块），不是带行距的整框。
 */
internal fun mostlyOverlapping(a: Rect, b: Rect): Boolean {
    val w = min(a.right, b.right) - max(a.left, b.left)
    val h = min(a.bottom, b.bottom) - max(a.top, b.top)
    if (w <= NOTE_GEOM_EPS || h <= NOTE_GEOM_EPS) return false
    val smaller = min(a.width * a.height, b.width * b.height)
    if (smaller <= NOTE_GEOM_EPS) return false
    return w * h >= smaller * 0.5f
}

/**
 * 两条批注「各自当前最好的位置」谁先落位（规则 6/7 与 1 的先后）。
 *
 * 1. **同一块空白里争位置：只按内容长度，长的先占**（2026-12-08 用户定口）——
 *    这块空白只放得下一条、或两条想要的落点重叠时，长的先拿，短的那条退到自己在这块空白里
 *    离原文最近的剩余格子。距离在这层**不参与**：它只决定「用不用这块空白」（各条候选按距离
 *    排序，见 [notePlacementOrder]），以及两条都放得下时区内的相对位置（[shareBlankNotes]）。
 *    真机「不足以引发质的形变。」就是这样：15 字那条与两字那条都够得着锚点脚下那块空白，
 *    长的先占，短的那条退一步；反过来短的两字批注会把它整块占掉，长的只能退到上一行。
 * 2. 不同的空白各自比：**距离桶小的先落位**（规则 1）；
 * 3. 其余按 [notePlacementOrder]：方向 → 1rem 走廊 → 折行数 → 坐标；
 * 4. 不用滑动就能放下的优先（同一格能直接放，就别用滑出来的等价格）。
 */
private fun betterPlacement(
    note: NoteInk,
    cand: NoteCandidate,
    slid: Boolean,
    thanNote: NoteInk,
    thanCand: NoteCandidate,
    thanSlid: Boolean,
    order: Comparator<NoteCandidate>,
): Boolean {
    if (sameBlank(cand.freeRect, thanCand.freeRect)) {
        val longer = noteContentLength(note) - noteContentLength(thanNote)
        if (longer != 0) return longer > 0
    }
    val bucket = noteDistanceBucket(cand.rankDistance) - noteDistanceBucket(thanCand.rankDistance)
    if (bucket != 0) return bucket < 0
    val cmp = order.compare(cand, thanCand)
    if (cmp != 0) return cmp < 0
    if (slid != thanSlid) return !slid
    return note.annotationId < thanNote.annotationId
}

/**
 * 一条批注在「候选表里最近的不冲突格子，或最近的那几格被占、沿同一块空白滑到最近的空格」
 * 里的最好位置（规则 1 / 6）。
 *
 * [placeNotesByDistance] 的 `bestFor` 与 [shareBlankNotes] 的 `bestElsewhere` 共用——
 * 此前是两份逐行相同的拷贝，口径与平距决胜（距离桶 → 方向 → 走廊 → 折行数 → 坐标，
 * 同距不用滑动优先）完全一致。候选表里的空格与沿空白滑出来的空格**一起按距离比**，
 * 最近的那个胜：滑出来的格子常常比候选表里更远的那块空白近，不能先到先得地退到远处空白
 * （真机样例页：13 号脚边那块空白滑一格 14px 就够，候选表里却先够到右边 78px 的空格，
 * 于是被推到一整个字以外）。
 *
 * @param sortedCandidates 这条批注的候选，已按 [order] 排好
 * @param blocked 已放下的框（冲突集）；滑动也受它约束
 * @return （最好的候选，是否滑出来的）；null = 一格都放不下
 */
private fun bestFeasibleCandidate(
    note: NoteInk,
    sortedCandidates: List<NoteCandidate>,
    order: Comparator<NoteCandidate>,
    blocked: List<NoteCandidate>,
    marginX: Float,
    marginY: Float,
    em: Float,
    minVerticalGap: Float,
    metrics: NoteMetrics?,
): Pair<NoteCandidate, Boolean>? {
    fun free(c: NoteCandidate): Boolean = blocked.none { c.conflicts(it, marginX, marginY) }
    var best: NoteCandidate? = null
    var bestSlid = false
    var tries = 0
    for (c in sortedCandidates) {
        var found: NoteCandidate? = null
        var slid = false
        if (free(c)) {
            found = c
        } else if (tries < NOTE_SLIDE_TRIES) {
            // 只给最近的几格试滑动：再远的位置滑出来也不会比已经拿到的更近。
            tries++
            val s = slideWithinBlank(
                c,
                note.arrowInk.ifEmpty { note.rects },
                blocked,
                marginX,
                marginY,
                em,
                minVerticalGap,
                srcRects = note.rects,
                metrics = metrics,
            )
            if (s != null && free(s)) {
                found = s
                slid = true
            }
        }
        if (found == null) continue
        val b = best
        val cmp = if (b == null) -1 else order.compare(found, b)
        val better = b == null ||
            noteUpDownOverlapWins(found, b) ||
            (!noteUpDownOverlapWins(b, found) &&
                (cmp < 0 || (cmp == 0 && !slid && bestSlid)))
        if (better) {
            best = found
            bestSlid = slid
        }
    }
    val b = best ?: return null
    return b to bestSlid
}

/**
 * 全页分配（规则 1）：**不同空白之间，谁离自己的原文最近，谁先拿那块空白**。
 *
 * 每一步在所有还没放下的批注里挑「它当前最好、且不与已放框冲突的候选」距离最小的那条落位；
 * 被挑走的空白不会留给更远的那条。与旧实现按正文行自上而下逐条取位的区别就在这里：
 * 旧实现先到先得，一条批注能把另一条更近的位置占掉。
 *
 * **同一块空白里争位置不按距离**（2026-12-08 用户定口）：只按内容长度，长的先占，短的那条
 * 退到自己在这块空白里最近的剩余格子（见 [betterPlacement]）——长批注换个地方往往整块空白
 * 都没了，短批注退一步常常只差几像素。
 *
 * @return 放下的批注（没放下的由调用方退成小图标）。
 */
internal fun placeNotesByDistance(
    notes: List<NoteInk>,
    candidatesByNote: Map<Long, List<NoteCandidate>>,
    marginX: Float,
    marginY: Float,
    /** 旁注字号（px）：规则 4 的通道空档在缺 [metrics] 时按它回落；有 [metrics] 按 [NoteMetrics.preferredMargin]（1rem）量。 */
    em: Float,
    /**
     * 正上 / 正下竖直引线要留的空档（px，= 1rem）：沿空白滑动时不许把框贴得比它更近；
     * 0 = 不量（纯几何测试）。
     */
    minVerticalGap: Float = 0f,
    /** 旁注度量：透明框按字墨迹量滑动后的框高与边界；缺省按整框。 */
    metrics: NoteMetrics? = null,
): List<NoteChoice> {
    val order = notePlacementOrder()
    val remaining = notes
        .filter { !candidatesByNote[it.annotationId].isNullOrEmpty() }
        .toMutableList()
    val sorted = HashMap<Long, List<NoteCandidate>>(remaining.size)
    for (n in remaining) {
        sorted[n.annotationId] = candidatesByNote.getValue(n.annotationId).sortedWith(order)
    }
    val placed = ArrayList<NoteChoice>(remaining.size)
    val placedCands = ArrayList<NoteCandidate>(remaining.size)

    // 一条批注当前能拿到的最好位置：见 [bestFeasibleCandidate]（与 shareBlankNotes 共用）。
    fun bestFor(note: NoteInk): Pair<NoteCandidate, Boolean>? =
        bestFeasibleCandidate(
            note, sorted.getValue(note.annotationId), order, placedCands,
            marginX, marginY, em, minVerticalGap, metrics,
        )

    while (remaining.isNotEmpty()) {
        var bestNote: NoteInk? = null
        var bestCand: NoteCandidate? = null
        var bestSlid = false
        for (n in remaining) {
            val (cand, slid) = bestFor(n) ?: continue
            val b = bestCand
            if (b == null || betterPlacement(n, cand, slid, bestNote!!, b, bestSlid, order)) {
                bestNote = n
                bestCand = cand
                bestSlid = slid
            }
        }
        val note = bestNote ?: break
        val cand = bestCand!!
        placed += NoteChoice(note, cand)
        placedCands += cand
        remaining.remove(note)
    }
    return placed
}

/**
 * 两个落墨区是否相撞（各自外扩 [marginX] / [marginY] 间距，再各让 [NOTE_GEOM_EPS]）。
 *
 * `NoteCandidate.conflicts` 与 [slideWithinBlank] 的「这一格能不能用」原来是两份一样的四次比较。
 */
internal fun noteRectsConflict(a: Rect, b: Rect, marginX: Float, marginY: Float): Boolean =
    a.left < b.right + marginX - NOTE_GEOM_EPS &&
        b.left < a.right + marginX - NOTE_GEOM_EPS &&
        a.top < b.bottom + marginY - NOTE_GEOM_EPS &&
        b.top < a.bottom + marginY - NOTE_GEOM_EPS

/**
 * 候选的名次距离（生成端 `noteCandidates` 的 `add` 与 [slideWithinBlank] 共用）。
 *
 * 口径：先按**横向折半**的可见空档（[NOTE_RANK_X_WEIGHT]）量到原文最近的一处；
 * 框在原文**上方**、本行又没有一行放得下的侧边空档时，再扣掉框底那段看不见的行距
 * （[NoteMetrics.verticalBottomLead]，2026-12-09「弹簧」）；最后按退路档加行高
 * （退路口径见 [NoteCandidate.retreatLines]）。滑出来的格子必须与候选表里的格子用同一把尺子比。
 *
 * 2026-12-12 用户定口「上方与下方空白等高时，上方应优先」：上下两侧的可见空档只差框自己
 * 那点内缩时（真机「弹簧」：上方 18.5px、下方 15.2px），名次算同距，交给方向决胜（上先）。
 * 优惠固定 [NOTE_UP_BIAS_EM]，远的照样输——只把「本来就该算一样高」的两侧拉平。
 *
 * @param sideOneLine 锚点自己那一行有没有「一行放下整条批注」的侧边空档（生成期事实）。
 * @param retreatLines 这条候选要额外计的退路行数；滑动端沿用生成时算好的值。
 * @param fallbackLineH `metrics == null` 时的行高（旧调用与纯几何测试）。
 */
internal fun noteRankDistance(
    solid: Rect,
    inks: List<Rect>,
    side: NoteSide,
    metrics: NoteMetrics?,
    sideOneLine: Boolean,
    retreatLines: Int,
    fallbackLineH: Float,
): Float {
    val nearPad = if (metrics != null) noteNearPad(side, metrics) else 0f
    val rankedGap = inks.minOf { visibleGap(solid, it, nearPad, NOTE_RANK_X_WEIGHT) }
    val lead = if (metrics != null && side.isAboveFamily && !sideOneLine) {
        metrics.verticalBottomLead
    } else {
        0f
    }
    val upBias = if (metrics != null && side.isAboveFamily) metrics.em * NOTE_UP_BIAS_EM else 0f
    return max(0f, rankedGap - lead - upBias) + retreatLines * (metrics?.lineH ?: fallbackLineH)
}

/**
 * 上方候选的名次优惠（单位 em，2026-12-12 用户定口）。
 *
 * 上下两块空档看起来一样高时选上方：原文字墨迹在行盒里偏下，正下那条的可见空档天生比
 * 正上少几像素；不补这一下，同一处空白会一会儿排上、一会儿排下（真机「弹簧」）。
 */
internal const val NOTE_UP_BIAS_EM: Float = 0.25f

/**
 * 在候选自己的那块空白里把框滑到最近的空位（规则 6）。
 *
 * 只沿空白本身允许的方向平动：横带（上下相邻）左右滑，竖列（左右相邻）上下滑；
 * 两个轴都试，取离原文最近的合法位置。滑不动 / 滑出去 / 滑成「包含原文又没有 1rem 空档」就放弃。
 */
internal fun slideWithinBlank(
    c: NoteCandidate,
    anchors: List<Rect>,
    placed: List<NoteCandidate>,
    marginX: Float,
    marginY: Float,
    em: Float,
    /** 正上 / 正下的竖直空档门槛（见 [noteVerticalGapOk]）：0 = 不量。 */
    minVerticalGap: Float = 0f,
    /** 原文选区矩形（规则 4 的横向凸出按它量）；缺省 = [anchors]。 */
    srcRects: List<Rect> = anchors,
    /**
     * 旁注度量：没有底色 / 边框时按字墨迹量框高与竖直边界；缺省按整框（旧调用与纯几何测试）。
     */
    metrics: NoteMetrics? = null,
): NoteCandidate? {
    val f = c.freeRect
    val w = c.rect.width
    val h = c.rect.height
    // 透明框的行距不占地方：竖直方向只按字墨迹（与 `add()` 的 fit 检查同一把尺子）。
    // 带底色 / 边框时框是实心的，仍按整框量——否则透明的行距会被当成空白，框被滑进正文。
    val inkOnly = metrics != null && !metrics.framed
    val topPad = if (inkOnly) metrics.inkTopInset else 0f
    val solidH = if (inkOnly) metrics.inkHeight(c.lines) else h
    if (w <= 0f || solidH <= 0f) return null
    if (w > f.width + NOTE_GEOM_EPS || solidH > f.height + NOTE_GEOM_EPS) return null
    // 横向走廊门槛量到**看得见的边**（与生成端 `noteCandidates` 的 `add` 同口径）：
    // 透明框只让出 0.65em，批注的字离正文墨迹正好 1rem；有底色 / 边框时框边就是那条边（1rem）。
    val corridorGap = metrics?.nearGapX ?: em
    val xs = LinkedHashSet<Float>(placed.size * 2 + 3)
    val ys = LinkedHashSet<Float>(placed.size * 2 + 3)
    xs += c.rect.left
    xs += f.left
    xs += f.right - w
    ys += c.rect.top
    ys += f.top - topPad
    ys += f.bottom - solidH - topPad
    for (p in placed) {
        xs += p.rect.right + marginX
        xs += p.rect.left - marginX - w
        ys += p.rect.bottom + marginY - topPad
        ys += p.rect.top - marginY - solidH - topPad
    }
    // 并集与生成端共用 [rectUnion]；空表由这里自己回答（没有原文就没有候选）。
    if (anchors.isEmpty()) return null
    val union = rectUnion(anchors)
    // 规则 4 的横向凸出按**原文选区**量（与 `add()` 对齐）：引线竖段落在原文凸出的那一侧。
    val srcUnion = if (srcRects.isEmpty()) union else rectUnion(srcRects)
    // 规则 7：几条批注共用一块空白时排成整齐的一列 / 一行，不要为了少几个像素就横着错开
    // （同一列的框左右错半格，读者会以为是两条不同位置的批注）。所以先只沿空白的长边走
    // （横带左右滑、竖列上下滑），这样一条也找不到时才允许两轴一起动。
    val alongX = f.width >= f.height
    fun search(slideX: Boolean, slideY: Boolean): NoteCandidate? {
        var best: NoteCandidate? = null
        var bestRanked = Float.MAX_VALUE
        for (x in xs) {
            if (!slideX && x != c.rect.left) continue
            if (x < f.left - NOTE_GEOM_EPS || x + w > f.right + NOTE_GEOM_EPS) continue
            // 与基准行并排的框：近侧那 1rem 是硬约束，就近滑动不许把它吃掉。
            if (x < c.nearFloorX - NOTE_GEOM_EPS) continue
            if (x + w > c.nearCeilX + NOTE_GEOM_EPS) continue
            for (y in ys) {
                if (!slideY && y != c.rect.top) continue
                if (y + topPad < f.top - NOTE_GEOM_EPS ||
                    y + topPad + solidH > f.bottom + NOTE_GEOM_EPS
                ) {
                    continue
                }
                val r = Rect(x, y, x + w, y + h)
                val solid = metrics?.solidRect(r, c.lines) ?: r
                if (placed.any { noteRectsConflict(solid, it.solid, marginX, marginY) }) continue
                if (!noteRule4Ok(solid, union, metrics?.preferredMargin ?: em, c.snugMargin, srcUnion)) continue
                if (!noteCorridorOk(solid, union, metrics?.preferredMargin ?: em, corridorGap, f, srcUnion)) continue
                if (!noteVerticalGapOk(solid, union, minVerticalGap, c.snugMargin, c.anchor, metrics?.preferredMargin ?: em, srcUnion)) continue
                // 距离与名次和生成端（`noteCandidates` 的 `add`）**同一套公式**：按字墨迹量、
                // 透明框横向把看不见的内缩补回来（[noteNearPad] / [visibleGap]）；名次再横向折半
                // （[NOTE_RANK_X_WEIGHT]，2026-12-11 用户定口）、上方位置扣掉框底那段看不见的
                // 行距（[NoteMetrics.verticalBottomLead]，2026-12-09「弹簧」）、按退路档加行高
                // （退路口径见 [NoteCandidate.retreatLines]）。滑出来的格子才和候选表里的格子
                // 用同一把尺子比。方向按**滑后的新位置**现算（与 [NoteCandidate.side] 同一原则）。
                val sideNow = c.anchor?.let { it.sideOf(r) } ?: c.side
                val nearPad = if (metrics != null) noteNearPad(sideNow, metrics) else 0f
                val d = anchors.minOf { visibleGap(solid, it, nearPad) }
                val ranked = noteRankDistance(
                    solid = solid,
                    inks = anchors,
                    side = sideNow,
                    metrics = metrics,
                    sideOneLine = c.sideOneLine,
                    retreatLines = c.retreatLines,
                    fallbackLineH = em,
                )
                if (ranked < bestRanked) {
                    bestRanked = ranked
                    best = c.copy(
                        rect = r,
                        solid = solid,
                        distance = d,
                        // 滑动之后的实际距离才是它的名次：
                        // 不跟着改，滑到远处的那一格仍自称 1rem，会把真正更近的候选挤掉。
                        rankDistance = ranked,
                    )
                }
            }
        }
        return best
    }
    fun betterOf(along: NoteCandidate?, cross: NoteCandidate?): NoteCandidate? {
        if (along == null) return cross
        if (cross == null) return along
        // 跨带滑出来的位置要**明显**更近（差 1em 以上）才用：横带里左右对齐是默认，
        // 别为了几像素就上下错开。长边那边滑不出位置时自然直接用它。
        return if (cross.rankDistance + em < along.rankDistance) cross else along
    }
    return if (alongX) {
        betterOf(search(slideX = true, slideY = false), search(slideX = true, slideY = true))
    } else {
        betterOf(search(slideX = false, slideY = true), search(slideX = true, slideY = true))
    }
}

/**
 * 规则 4 的「原文在框外凸出多少」：只有**原文伸出框外**的那一侧才算走廊。
 *
 * 框横向整个落在原文里（包含关系）时，`rect.left - src.left` / `src.right - rect.right`
 * 量到的是框离原文两端的距离，不是原文字凸出框外的长度。旧实现取两者的最大值，
 * 于是一条窄框只要离原文某一端超过 1rem，就被当成「横向错开」，贴着原文上下放进去——
 * 真机「拉动弹簧」：高亮带 654px 宽、批注 312px 宽，批注整个坐在带子里，引线也跟着没了。
 * 包含关系一律不算错开；错不开就只能走「近侧留 1rem」那条路。
 */
internal fun noteSourceProtrusion(rect: Rect, src: Rect): Float {
    val contained = rect.left >= src.left - NOTE_GEOM_EPS &&
        rect.right <= src.right + NOTE_GEOM_EPS
    if (contained) return 0f
    return max(rect.left - src.left, src.right - rect.right)
}

/**
 * 规则 4 的几何事实（生成端 `noteCandidates` 的 `add` 与滑动端三处判据共用）。
 *
 * 生成端与滑动端原来各写一遍「上下相邻 / 近侧缝 / 原文凸出 / 横向重叠 / 凸出在哪一侧」。
 * 两处的 eps 与阈值来源靠调用方自觉对齐：一处改了另一处不会编译报错，只会变成
 * 「候选是照这个几何生成的，滑过去又被另一套判据判死」。
 *
 * 这里只回答**事实**，不决定推不推框：推出 1rem 或淘汰这一格是生成端的落位动作。
 */
internal class NoteRule4Probe private constructor(
    /** 框与原文上下相邻（规则 4 的前提）。 */
    val vertical: Boolean,
    /** 近侧竖直缝：框最近那条边到原文墨迹的距离。 */
    val gap: Float,
    /** 原文在框左 / 右凸出多少（框整个落在原文里按 0，见 [noteSourceProtrusion]）。 */
    val protrusion: Float,
    /** 原文凸出够 1rem：算「横向错开」，L 的竖段有地方画。 */
    val staggered: Boolean,
    /** 框与原文**选区**横向有重叠（「贴着放」的走廊只管这一种，L 的竖段落进选区凸出的那一侧）。 */
    val xOverlap: Boolean,
    /**
     * 框与原文**字墨迹**横向有重叠（竖直缝判据只管这一种）。
     *
     * 与 [xOverlap] 分开是必要的：选区矩形（行盒）比字墨迹宽，框贴到行末空白时，
     * 两者一个相交、一个不相交。原来生成端与滑动端的竖直缝都用字墨迹量，走廊都用选区量，
     * 这里把两个事实各留一份，而不是让其中一处静默改口径。
     */
    val xOverlapInk: Boolean,
    /** 原文从框左边 / 右边伸出去。 */
    val leftOut: Boolean,
    val rightOut: Boolean,
    /** 判「贴着放」用的通道宽度（1rem；生成端传 [NoteMetrics.preferredMargin]，纯几何测试传字号）。 */
    private val em: Float,
) {
    /** 贴着放的前提：上下相邻、近侧缝不足 1rem。 */
    val covered: Boolean get() = vertical && gap + NOTE_GEOM_EPS < em

    companion object {
        /**
         * @param solid 框的落墨区（透明框已收掉看不见的行距）：竖直缝与横向凸出都按它量。
         * @param union 原文墨迹并集：竖直方向的基准。
         * @param srcUnion 原文**选区**矩形：横向凸出按它量（L 的竖段落在凸出的那一侧）。
         * @param em 通道宽度门槛（1rem；纯几何测试传旁注字号）。
         */
        fun of(solid: Rect, union: Rect, srcUnion: Rect, em: Float): NoteRule4Probe {
            val vertical = solid.bottom <= union.top + NOTE_GEOM_EPS ||
                solid.top >= union.bottom - NOTE_GEOM_EPS
            val gap = if (solid.top >= union.bottom - NOTE_GEOM_EPS) {
                solid.top - union.bottom
            } else {
                union.top - solid.bottom
            }
            val protrusion = noteSourceProtrusion(solid, srcUnion)
            return NoteRule4Probe(
                vertical = vertical,
                gap = gap,
                protrusion = protrusion,
                staggered = protrusion + NOTE_GEOM_EPS >= em,
                xOverlap = srcUnion.left < solid.right - NOTE_GEOM_EPS &&
                    solid.left < srcUnion.right - NOTE_GEOM_EPS,
                xOverlapInk = union.left < solid.right - NOTE_GEOM_EPS &&
                    solid.left < union.right - NOTE_GEOM_EPS,
                leftOut = srcUnion.left < solid.left - NOTE_GEOM_EPS,
                rightOut = srcUnion.right > solid.right + NOTE_GEOM_EPS,
                em = em,
            )
        }
    }
}

/**
 * 规则 4（2026-12-07 用户定口）：框与原文上下相邻、**横向没错开**时不许贴着放——
 * 贴近那几像素的缝里画不下箭头。
 *
 * 三条出路：
 * 1. 近侧已经有 1rem 以上 ⇒ 竖直引线本身就要这么长；
 * 2. 原文在任何一侧凸出框外 ≥ 1rem ⇒ 算错开，L 的竖段落在框外那一侧的空白里；
 * 3. 原文贴行首 / 行末、框伸进了页边距走廊（[snugMargin]）⇒ 引线走那一侧。
 */
internal fun noteRule4Ok(
    rect: Rect,
    union: Rect,
    em: Float,
    snugMargin: Boolean = false,
    /** 原文选区矩形：横向凸出按它量（缺省 = [union]，即按墨迹并集）。 */
    srcUnion: Rect = union,
): Boolean = noteRule4OkOf(NoteRule4Probe.of(rect, union, srcUnion, em), snugMargin)

/**
 * 规则 4 的本体（探针版，生成端直接调它，见 `add`）。
 *
 * 只有「贴着放」那三条例外会放行：近侧缝已够 1rem（[NoteRule4Probe.covered] 为假）、
 * 页边距例外（[snugMargin]）、原文凸出够 1rem（[NoteRule4Probe.staggered]）。
 */
internal fun noteRule4OkOf(probe: NoteRule4Probe, snugMargin: Boolean): Boolean =
    !probe.covered || snugMargin || probe.staggered

/**
 * 规则 4 的横向走廊（生成端与 [noteCorridorOk] 共用）：两侧各有多少**真空白**给 L 的竖段。
 *
 * 空白矩形是按 [NOTE_MIN_MARGIN_PX] 外扩障碍后切出来的：它的边界比**真空白**内缩了那一圈，
 * 走廊量的是能画线的真空白，所以两个边界都要把这一圈补回去。
 */
internal class NoteCorridorRuns(
    val blankLo: Float,
    val blankHi: Float,
    /** 原文没凸出的那一侧为 0。 */
    val leftRun: Float,
    val rightRun: Float,
) {
    /** 这块空白放不放得下「框宽 + 走廊」。 */
    fun fits(width: Float, corridor: Float): Boolean =
        blankHi - blankLo + NOTE_GEOM_EPS >= width + corridor

    /** 两侧里更宽的那条走廊（规则 4 要的是「能画竖段」的那一侧）。 */
    val widest: Float get() = max(leftRun, rightRun)
}

/**
 * 量规则 4 的横向走廊：按 [solid] 当前的左右边算，所以框挪过之后要重算
 * （报的是真让出去的那一段，见 `noteCandidates` 的 `add`）。
 */
internal fun noteCorridorRuns(
    probe: NoteRule4Probe,
    solid: Rect,
    srcUnion: Rect,
    freeRect: Rect,
): NoteCorridorRuns {
    val blankLo = freeRect.left - NOTE_MIN_MARGIN_PX
    val blankHi = freeRect.right + NOTE_MIN_MARGIN_PX
    return NoteCorridorRuns(
        blankLo = blankLo,
        blankHi = blankHi,
        leftRun = if (probe.leftOut) solid.left - max(blankLo, srcUnion.left) else 0f,
        rightRun = if (probe.rightOut) min(blankHi, srcUnion.right) - solid.right else 0f,
    )
}

/**
 * 规则 4 的横向走廊要量**真空白**（2026-12-08 用户定口）：判据是「这块空白放不放得下
 * 框宽 + 走廊」，成立时框要让出那一段，而不是贴到空白边再量剩下的几像素。
 *
 * 滑动出来的格子同样要过这一关：滑动把框贴回空白边上以后，L 的竖段又没地方画了。
 *
 * 走廊门槛量到**看得见的边**（[corridor]，与生成端 [NoteMetrics.nearGapX] 同口径：透明框
 * 只让出 `1rem − 0.35em`，批注的字离正文正好 1rem）；竖直缝仍按字墨迹量 1rem——两道门槛各管各的。
 */
private fun noteCorridorOk(
    rect: Rect,
    union: Rect,
    /** 通道宽度门槛（1rem；缺 [metrics] 的纯几何测试传旁注字号）。 */
    em: Float,
    /** 横向走廊门槛（可见边口径）；缺省 = [em]（老调用与纯几何测试不带度量）。 */
    corridor: Float = em,
    freeRect: Rect,
    /** 原文选区矩形：横向凸出按它量（缺省 = [union]）。 */
    srcUnion: Rect = union,
): Boolean {
    val probe = NoteRule4Probe.of(rect, union, srcUnion, em)
    if (!probe.covered) return true
    // 横向完全错开：本来就不是「贴着原文」，引线走另一道弯，不设这道门槛。
    if (!probe.xOverlap) return true
    val runs = noteCorridorRuns(probe, rect, srcUnion, freeRect)
    if (!runs.fits(rect.width, corridor)) return false
    if (!probe.leftOut && !probe.rightOut) return false
    return runs.widest + NOTE_GEOM_EPS >= corridor
}

/**
 * 竖直进线的空档不够就不让滑动把框贴回字上（2026-12-08 用户定口）。
 *
 * 框沿空白滑到最近的空格时，往往会一路贴到字边上（真机 313：框顶离字下沿只剩 7px）。
 * 那个缝里画出来的箭头只剩一个三角疙瘩，读者看不出它指向哪一段。这类格子直接淘汰，
 * 让这条批注去用候选表里那格「离字 1rem」的位置。
 *
 * 2026-12-12 用户定口：门槛就是整条 1rem（不再退到「刚好画得下箭头」的最小缝）——
 * 留不出 1rem 的格子不成立，批注换别的候选，实在没有就收成小图标。
 *
 * 框**整个落在原文一侧**（横向不重叠）时不量 1rem：它的引线横着接进原文侧边，
 * 或先横后竖走框外那条横向走廊，不需要近侧那道 1rem。只有这种才算「错开」；
 * 框横着压在原文上时（哪怕选区比框宽、从框两侧伸出去一大截），底下没有走廊，仍要 1rem。
 * 贴住原文（不足 2px）的错开框照样不成立——横段没地方走（见下面 [NoteRule4Probe]）。
 */
internal fun noteVerticalGapOk(
    rect: Rect,
    union: Rect,
    minGap: Float,
    snugMargin: Boolean,
    anchor: NoteAnchorGeometry?,
    em: Float,
    srcUnion: Rect = union,
): Boolean {
    if (minGap <= 0f || snugMargin || anchor == null) return true
    // 判「上下相邻」按几何（规则 4 的探针），不按方向名：框横着压在原文上时，方向可能被
    // 算成 ABOVE_RIGHT / BELOW_LEFT，但它底下一样没有走廊，不能因此跳过这道门槛。
    val probe = NoteRule4Probe.of(rect, union, srcUnion, em)
    if (!probe.vertical) return true
    // 错开的框（整条落在原文一侧、横向不重叠）画的是 L 形引线：先横出去、再在框外的
    // 走廊里竖着落到字边，不需要近侧那段 1rem 竖缝（2026-12-08 用户定口）。但框底压在字上时，
    // 横段也没地方走，画出来只剩一个钩子（2026-12-12 真机「拉动弹簧」）。
    // 框横着压住原文时（哪怕选区比框宽、从框两侧伸出去一大截），底下没有走廊，仍要 1rem。
    val corridorless = probe.staggered && !probe.xOverlap
    // 竖直缝按**字墨迹**量（旧实现两侧都是这么写的）：选区块在行末宽出字墨迹的那一截
    // 不是读者眼里的「字」，不能因为它而判成「横向压着原文」。
    if (!probe.xOverlapInk && !corridorless) return true
    if (corridorless) return probe.gap + NOTE_GEOM_EPS >= NOTE_MIN_MARGIN_PX
    return probe.gap + NOTE_GEOM_EPS >= minGap
}

/**
 * 规则 6 / 7：同一块空白里的多条批注**联合布放**。
 *
 * - 规则 6：新批注在对应位置放不下时，先看这块空白**一起**能不能放下（可以请已放的让一让）。
 * - 规则 7：批注彼此直接相邻时，按「各自的原文离哪个格子近」综合分配，
 *   而不是先到先得——先放的那条不能白占贴着别人原文的格子。
 *
 * 做法：把落点在同一块空白（`freeRect` 相交）里的批注收成一组，组内**穷举放置顺序**
 * （≤ [MAX_SHARE_GROUP] 条时），每种顺序各自取「离自己原文最近、且不冲突」的格子；
 * 用「最远那条的距离」优先比较（先让最委屈的那条靠近，再比次远的），取最好的那种。
 * 组员里包括**还没放下**的批注：它若能与别人共用这块空白，就不用塌缩成图标。
 *
 * 这块空白里**两条想的落点重叠**时，按**内容长的先占**（规则 6，2026-12-08 用户定口）：
 * 最长的那条在这块空白里取自己最近的格子，其余组员已在别处放好、又不挡它的保持原位，
 * 只把被挤到的那条退到它自己下一个最近位置（候选被挡就沿那块空白滑）。**不用距离否决这条规则**：
 * 长的换到这块空白是不是更近、短的让位多走多远都不参与——那只是「用不用这块空白」的事。
 * 两条**都放得下**、只是各自动的那一格挨得紧（贴边十几像素）不算争抢，仍按「全体最远那条
 * 尽量近」的排列互相错开一点，谁都不用跳到隔行去。
 * 只有被挤的那条在别处一条都落不下时，才放弃换位（宁可维持现状也不把它挤成图标）。
 *
 * 组外的批注框始终是障碍，组内移动绝不挤走别人的位置。
 *
 * @return 与 [choices] 同源的新选择表（可能多出几条原本放不下的批注）。
 */
internal fun shareBlankNotes(
    notes: List<NoteInk>,
    choices: List<NoteChoice>,
    candidatesByNote: Map<Long, List<NoteCandidate>>,
    marginX: Float,
    marginY: Float,
    /** 旁注字号（px）：共用空白时滑动守规则 4 的通道空档，缺 [metrics] 按它回落（有 [metrics] 按 1rem）。 */
    em: Float,
    /** 正上 / 正下的竖直空档门槛（px，= 1rem）：滑动同样不许把框贴回字上。 */
    minVerticalGap: Float = 0f,
    /** 旁注度量：透明框按字墨迹量滑动后的框高与边界；缺省按整框。 */
    metrics: NoteMetrics? = null,
): List<NoteChoice> {
    if (candidatesByNote.isEmpty()) return choices
    val order = notePlacementOrder()
    val byId = notes.associateBy { it.annotationId }
    val chosen = LinkedHashMap<Long, NoteChoice>(choices.size * 2)
    for (c in choices) chosen[c.note.annotationId] = c
    val placedIds = choices.mapTo(HashSet()) { it.note.annotationId }

    /** 组员按「内容长 → 自己最近候选近 → id」排：长批注先占，长度相同者先照顾更委屈的。 */
    fun byLength(ids: List<Long>): List<Long> = ids.sortedWith(
        compareByDescending<Long> { id -> byId[id]?.let { noteContentLength(it) } ?: 0 }
            .thenBy { id -> candidatesByNote[id]?.minOfOrNull { it.rankDistance } ?: Float.MAX_VALUE }
            .thenBy { it },
    )

    /**
     * 评判一组落位：先比最远那条，再比次远的……值越小越好。
     *
     * 每条批注记成（距离桶, 方向名次）两个数：距离相同的两条安排里，
     * 「上 → 右 → 下 → 左」也要照规则 2 决胜，不能因为距离打平就维持先到先得。
     */
    /**
     * 框是不是就压在**自己原文**的正上 / 正下方：横向有交叠，竖直也只隔一点行距。
     *
     * 只按横向交叠会把隔着几行的框也认成「压着原文」（真机样例页 14：框在上一行上方 70px、
     * 横向倒压着，被当成「正下方」抢了位置）；竖直距离超过 1rem 说明它已落在别的行间空白里，
     * 不算「压在原文上下」。
     */
    fun pressesOwnText(c: NoteCandidate): Boolean {
        if (!isUpDownSide(c) || noteAnchorCover(c) <= NOTE_GEOM_EPS) return false
        val a = c.anchor ?: return false
        val gap = if (noteDirectionRank(c.side) == 0) {
            a.firstInkTop - c.rect.bottom
        } else {
            c.rect.top - a.baseInkBottom
        }
        return gap <= (metrics?.preferredMargin ?: em) + NOTE_GEOM_EPS
    }

    fun score(group: List<NoteChoice>): List<Int> {
        // 上下摆法压住**自己原文**的组优先（2026-12-13 用户定口，与 [noteUpDownOverlapWins]
        // 同一条道理，只是落到共用空白里）：同一块空白里，长批注脚下的那一格不该先给「借用
        // 这块空白」的短批注占掉，把长批注挤到版心右缘、和所选长句一个字都不交叠。
        // 只在**都放得下**时决定谁用哪一格；用不用这块空白仍由距离与规则 6 决定。
        val covered = group.count { pressesOwnText(it.candidate) }
        val ranked = group.map {
            noteDistanceBucket(it.candidate.rankDistance) to noteDirectionRank(it.candidate.side)
        }
            .sortedWith(
                compareByDescending<Pair<Int, Int>> { it.first }
                    .thenByDescending { it.second },
            )
            .flatMap { listOf(it.first, it.second) }
        return listOf(-covered) + ranked
    }

    fun better(a: List<NoteChoice>, b: List<NoteChoice>): Boolean {
        val sa = score(a)
        val sb = score(b)
        for (i in 0 until min(sa.size, sb.size)) {
            if (sa[i] != sb[i]) return sa[i] < sb[i]
        }
        if (sa.size != sb.size) return sa.size < sb.size
        // 完全打平时按 id 定序：同一页翻来覆去必须给出同一个结果。
        val ia = a.map { it.note.annotationId }
        val ib = b.map { it.note.annotationId }
        for (i in 0 until min(ia.size, ib.size)) {
            if (ia[i] != ib[i]) return ia[i] < ib[i]
        }
        return false
    }

    /** 在 [blank] 里按 [ids] 的顺序逐条取最近且不冲突的格子；有一条放不下就返回 null。 */
    fun arrange(ids: List<Long>, blank: Rect, outside: List<NoteCandidate>): List<NoteChoice>? {
        val group = ArrayList<NoteChoice>(ids.size)
        val used = ArrayList<NoteCandidate>(ids.size)
        for (id in ids) {
            val note = byId[id] ?: return null
            val list = candidatesByNote[id].orEmpty()
                .filter { sameBlank(it.freeRect, blank) }
                .sortedWith(order)
            fun free(c: NoteCandidate): Boolean =
                !used.any { c.conflicts(it, marginX, marginY) } &&
                    !outside.any { c.conflicts(it, marginX, marginY) }
            var pick = list.firstOrNull { free(it) }
            // 最近的那几格都被组员占了：沿同一块空白滑到最近的空格（规则 6），不要因为
            // 「候选表里没有那一格」就把这条挪到隔行的空白或塌成小图标。
            if (pick == null) {
                val blocked = used + outside
                pick = list.firstNotNullOfOrNull { c ->
                    slideWithinBlank(
                        c,
                        note.arrowInk.ifEmpty { note.rects },
                        blocked,
                        marginX,
                        marginY,
                        em,
                        minVerticalGap,
                        srcRects = note.rects,
                        metrics = metrics,
                    )
                }
            }
            if (pick == null) return null
            group += NoteChoice(note, pick)
            used += pick
        }
        return group
    }

    /**
     * 让出这块空白的批注去哪儿：它自己按距离排好序的候选里，第一个既不撞 [blocked]
     * （组外的框 + 组员的新框）又放得下的位置；候选表里没有就沿候选自己那块空白滑一格。
     * 与 [placeNotesByDistance] 的 `bestFor` 同一口径（共用 [bestFeasibleCandidate]）。
     */
    fun bestElsewhere(id: Long, blocked: List<NoteCandidate>): NoteCandidate? {
        val note = byId[id] ?: return null
        return bestFeasibleCandidate(
            note, candidatesByNote[id].orEmpty().sortedWith(order), order, blocked,
            marginX, marginY, em, minVerticalGap, metrics,
        )?.first
    }

    /**
     * 这块空白装不下全部组员时的「长批注优先」方案（2026-12-08 用户定口）。
     *
     * 最长的那条重新在这块空白里取位；**其余组员能不动就不动**——只有当它本来就在这块
     * 空白里、和新安排撞上时才让位（规则 7：只因争抢这块空白让位，别把本来放得好好的
     * 短批注顺带挪远）。让位的去**自己下一个最近的可行位置**（候选被挡就沿它那块空白滑）。
     * 任何一条在别处都落不下就整体作废——宁可维持现状，也不把短批注挤成图标。
     * 返回 null 表示没有可行方案。
     */
    fun arrangeLongestFirst(blank: Rect, members: List<Long>, outside: List<NoteCandidate>): List<NoteChoice>? {
        val kept = ArrayList<NoteChoice>(members.size)
        val used = ArrayList<NoteCandidate>(members.size)
        val pushed = ArrayList<Long>()
        fun blocked(c: NoteCandidate) = (outside + used).any { c.conflicts(it, marginX, marginY) }
        for ((index, id) in byLength(members).withIndex()) {
            val note = byId[id] ?: return null
            // 除最长的那条外，已经在别处放好、又不挡新安排的，原样保留。
            val cur = chosen[id]
            if (index > 0 && cur != null && !blocked(cur.candidate)) {
                kept += cur
                used += cur.candidate
                continue
            }
            val inBlank = candidatesByNote[id].orEmpty()
                .filter { sameBlank(it.freeRect, blank) }
                .sortedWith(order)
            // 让位的成员在**自己全部候选**里按距离取次优（「有序竞争」，2026-12-11）：
            // 只在「与这块空白相交」的候选里挑，会把下方 / 上方另一块空白里、离原文更近的
            // 位置整个漏掉（真机「拉动弹簧…」：撞不过「修复」，下方 rk=11 被漏，退到 rk=162）。
            // 最长的那条仍只在这块空白里取位——「长的先占」占的就是这块空白。
            var pick = if (index == 0) inBlank.firstOrNull { !blocked(it) } else bestElsewhere(id, outside + used)
            if (pick == null && index == 0) {
                pick = inBlank.firstNotNullOfOrNull { c ->
                    slideWithinBlank(
                        c,
                        note.arrowInk.ifEmpty { note.rects },
                        outside + used,
                        marginX,
                        marginY,
                        em,
                        minVerticalGap,
                        srcRects = note.rects,
                        metrics = metrics,
                    )
                }
            }
            if (pick == null) {
                pushed += id
            } else {
                kept += NoteChoice(note, pick)
                used += pick
            }
        }
        if (kept.isEmpty()) return null
        val moved = ArrayList<NoteChoice>(pushed.size)
        for (id in pushed) {
            val note = byId[id] ?: return null
            val spot = bestElsewhere(id, outside + used + moved.map { it.candidate }) ?: return null
            moved += NoteChoice(note, spot)
        }
        return kept + moved
    }

    /** 组内所有放置顺序（≤ 5 条穷举；更多时只试几套确定性顺序）。 */
    fun orders(ids: List<Long>): List<List<Long>> {
        if (ids.size <= 1) return listOf(ids)
        if (ids.size > MAX_SHARE_GROUP) {
            return listOf(
                ids,
                ids.sortedBy { id -> chosen[id]?.candidate?.rankDistance ?: Float.MAX_VALUE },
                ids.sortedByDescending { id -> candidatesByNote[id]?.minOfOrNull { it.rankDistance } ?: Float.MAX_VALUE },
            ).distinct()
        }
        val out = ArrayList<List<Long>>()
        fun permute(prefix: MutableList<Long>, rest: MutableList<Long>) {
            if (rest.isEmpty()) {
                out += prefix.toList()
                return
            }
            for (k in rest.indices) {
                val v = rest.removeAt(k)
                prefix += v
                permute(prefix, rest)
                prefix.removeAt(prefix.size - 1)
                rest.add(k, v)
            }
        }
        permute(ArrayList(ids.size), ids.toMutableList())
        return out
    }

    /**
     * 处理一块空白：[members] = 候选与这块空白相交的批注 id（含还没放下的）。
     *
     * 但**只有「最近的候选就在这块空白里」的批注才是这块空白的竞争者**（2026-12-08 用户定口）：
     * 距离只决定「用不用这块空白」。别的空白的批注不该被「长的先占」从自己的近位拖过来——
     * 真机 317（45 字）最近位置 116px 在另一块空白，却被拉进 572px 外这块，把 313 挤到 219px。
     * 其余组员原地当障碍，不参与这次重排。
     *
     * 「在这块空白里」按两条认（见 [sameBlankExactly] / [overlapsRect]）：候选自己的空白矩形
     * 与这块几乎重合，或者框**此刻就压在这块空白上**。只按 [sameBlank] 的「相交」认，右侧
     * 那一列与正文上方横带大面积交叠时，同一条批注会同时当几块空白的主人（样例页 13 号）。
     */
    fun solveBlank(blank: Rect, members: List<Long>) {
        fun inBlank(c: NoteCandidate) =
            sameBlankExactly(c.freeRect, blank) || overlapsRect(c.rect, blank)
        val contenders = members.filter { id ->
            val cur = chosen[id]
            if (cur != null && inBlank(cur.candidate)) return@filter true
            val list = candidatesByNote[id].orEmpty()
            val nearest = list.minOfOrNull { noteDistanceBucket(it.rankDistance) } ?: return@filter false
            list.any { inBlank(it) && noteDistanceBucket(it.rankDistance) == nearest }
        }
        if (contenders.size < 2) return
        val outside = chosen.values
            .filter { it.note.annotationId !in contenders }
            .map { it.candidate }
        val current = contenders.mapNotNull { chosen[it] }
        // 规则 6（2026-12-08 用户定口）：**两条想的落点重叠时，内容长的先占**。
        // 「落点重叠」按两块候选框的实际重叠量判：像「不足以…／变化呢？」那样短的那条几乎
        // 整个落在长的那条框里，才算争同一格——这时长的先取自己最近的格子，短的再取自己
        // 的下一个位置。只差几像素的贴边（短批注的缝正好压住长框一点点）不算争抢，
        // 仍按「全体最远那条尽量近」的排列互相错开一点，谁都不用跳到隔行去。
        val nearestInBlank = contenders.associateWith { id ->
            candidatesByNote[id].orEmpty()
                .filter { sameBlank(it.freeRect, blank) }
                .minWithOrNull(order)
        }
        /**
         * 这条批注**最近的候选就在本空白里**（距离决定「用不用这块空白」，不是先到先得）。
         *
         * 只把这块空白当退路、当前恰好落在这里的批注（最近候选在别的空白）不算它的主人：
         * 整组排不下时先请它们出去，别让它们占住主人自己的近位（规则 1 / 7）。
         */
        fun nearestIsHere(id: Long): Boolean {
            val list = candidatesByNote[id].orEmpty()
            val nearest = list.minOfOrNull { noteDistanceBucket(it.rankDistance) } ?: return false
            return list.any { sameBlankExactly(it.freeRect, blank) && noteDistanceBucket(it.rankDistance) == nearest }
        }
        /**
         * 整组排不下、或排下来把主人挤出近位时的退路方案：**只排「最近候选在此」的批注**，
         * 把「当前落在此、最近候选在别处」的批注请到它自己下一个最近的可行位置
         * （不得因此多折一行）。
         *
         * 真机 313 / 318：318 被更长的 317 从脚下那块空白挤出来后，临时落在 313 的空白里；
         * 两条一行框上下错开十几像素，`mostlyOverlapping` 判不成争抢，穷举两种顺序又都排不下，
         * 结果 318 继续占着这块空白，313 被迫折成两行。请 318 回到它自己的最近空白后，
         * 313 就能保住一行。
         */
        fun arrangeEvictingFallbacks(anchored: List<Long>, fallbacks: List<Long>): List<NoteChoice>? {
            if (anchored.isEmpty() || fallbacks.isEmpty()) return null
            var anchorPlan: List<NoteChoice>? = null
            for (o in orders(anchored)) {
                val arrangement = arrange(o, blank, outside) ?: continue
                if (anchorPlan == null || better(arrangement, anchorPlan!!)) anchorPlan = arrangement
            }
            val kept = anchorPlan ?: return null
            val used = kept.mapTo(ArrayList()) { it.candidate }
            val moved = ArrayList<NoteChoice>(fallbacks.size)
            for (id in fallbacks) {
                val note = byId[id] ?: return null
                val cur = chosen[id]
                val spot = bestElsewhere(id, outside + used + moved.map { it.candidate }) ?: return null
                if (cur != null && spot.lines > cur.candidate.lines) return null
                moved += NoteChoice(note, spot)
                used += spot
            }
            return kept + moved
        }
        val anchored = contenders.filter(::nearestIsHere)
        val fallbacks = contenders.filterNot(::nearestIsHere)
        /** 方案有没有让「最近候选就在这块空白」的批注离开本空白、或被挤出更多折行。 */
        fun keepsAnchored(plan: List<NoteChoice>): Boolean = anchored.all { id ->
            val spot = plan.firstOrNull { it.note.annotationId == id }?.candidate ?: return false
            val nearest = nearestInBlank[id]
            sameBlank(spot.freeRect, blank) && spot.lines <= (nearest?.lines ?: Int.MAX_VALUE)
        }
        fun contested(): Boolean = contenders.any { i ->
            val a = nearestInBlank[i] ?: return@any false
            contenders.any { j ->
                j > i && nearestInBlank[j]?.let { mostlyOverlapping(a.solid, it.solid) } == true
            }
        }
        val longestFirst = if (contested()) arrangeLongestFirst(blank, contenders, outside) else null
        val normal: List<NoteChoice>? = when {
            longestFirst != null -> longestFirst
            else -> {
                var b: List<NoteChoice>? = null
                for (o in orders(contenders)) {
                    val arrangement = arrange(o, blank, outside) ?: continue
                    if (b == null || better(arrangement, b!!)) b = arrangement
                }
                b
            }
        }
        // 正常排法把主人挤出了这块空白 / 挤成更多行时，才请退路批注让位。
        //
        // 「长的先占」已生效时不再算退路方案（2026-12-14，真机「就像 / 尝试」）：退路方案
        // 穷举组内顺序后按距离均衡挑一套，会把争抢的那一格还给短批注、把长批注推到版心右缘
        // （「就像」17 字挤到右缘两行，「尝试」6 字回到自己原文脚下）。长度规则说得明白——
        // 长批注先占最近的格子，短批注退到自己下一个位置；短批注被挤出这块空白正是规则的结果，
        // 不是要请退路批注来救的毛病。
        val evicted = if (longestFirst == null && (normal == null || !keepsAnchored(normal))) {
            arrangeEvictingFallbacks(anchored, fallbacks)
        } else {
            null
        }
        val best: List<NoteChoice>? = evicted ?: normal
        if (best == null) return
        val win = best
        // 全部放得下时仍与现状比（互换了区内格子才替换）；「长的先占」与「退回最近空白」方案直接生效。
        val improves = evicted != null || longestFirst != null ||
            win.any { w -> chosen[w.note.annotationId] == null } ||
            current.isEmpty() || better(win, current)
        if (!improves) return
        for (c in win) chosen[c.note.annotationId] = c
        for (c in win) placedIds += c.note.annotationId
    }

    // 空白区按面积从大到小处理：大块空白最可能装下多条，先谈拢。
    val blanks = candidatesByNote.values.asSequence()
        .flatten()
        .map { it.freeRect }
        .distinct()
        .sortedByDescending { it.width * it.height }
        .toList()

    for (pass in 0 until 2) {
        for (blank in blanks) {
            val members = LinkedHashSet<Long>()
            for ((id, list) in candidatesByNote) {
                val cur = chosen[id]
                if (pass == 0) {
                    // 第一遍按「**在这块空白里有候选**」收组，而不是只看当前落在哪：
                    // 已经放到别处、但本来可以把这块空白当最近位置的批注也要请回来一起排
                    // （规则 6/7 的联合布放，真机「are / boxes」就是被这一条拉回同一行的）。
                    if (list.any { sameBlank(it.freeRect, blank) }) members += id
                } else if (cur != null && sameBlank(cur.candidate.freeRect, blank)) {
                    // 第二遍只做已放批注之间的互换。
                    members += id
                }
            }
            if (members.size >= 2) solveBlank(blank, members.toList())
        }
    }
    return notes.mapNotNull { chosen[it.annotationId] }
}

/** 组内穷举放置顺序的上限（5! = 120 种；再多只试几套确定性顺序）。 */
private const val MAX_SHARE_GROUP: Int = 5

/** 一条批注最多给几个「被占住的最近候选」试滑到空格（规则 6）。 */
private const val NOTE_SLIDE_TRIES: Int = 6
