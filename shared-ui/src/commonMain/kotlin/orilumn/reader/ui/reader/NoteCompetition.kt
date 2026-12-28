package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 单区竞争与区内排列（`docs/批注空白区与定位-重构方案.md` §4.1～§4.2）。
 *
 * 同一个空白区里有多条批注要放时：
 *
 * 1. **先尝试全部放下**：枚举区内顺序逐条贪心装箱，能一起放下就一起放；全部放得下时
 *    选**各条批注引线距离之和最短**的安排（框到原文选区墨迹的几何最短距离，§4.1），
 *    不按文字长短抢位；
 * 2. 全部放不下时，先取能同时放下**最多条数**的安排；条数并列时按「批注内容长 →
 *    原文位置 → id」取舍（§4.1，不拿引线距离之和换成员）；留下的成员怎么摆仍按
 *    引线距离之和最短；
 * 3. 同一区多条一起排布时沿区的排列方向错开（§4.2）；候选位置被别的批注占去且排不进
 *    同一片空白区时，不把该候选推开到别处，而是删掉这个候选、由这条批注沿自己的候选链
 *    重新选下一个最合理的位置（§4.4）；
 * 4. 排列方向（§4.2）：行侧区竖排、空行区 / 段间距区横排，宽高比接近时按货架式
 *    先横后竖。
 * 5. 跨区扩展框（§3.5：逐个串连续空白区扩出的**一个矩形框**）与它相撞的单区候选属于
 *    同一片空白区，合并成一组按 §4.1 一起排（取各区与候选框的并集作竞争区）；
 *    单独一组时才直接占位，只跟**已落位**的框按矩形相撞 / 最小间距查冲突，
 *    冲突就删掉自己的第一格、下一格顶上；**不挤掉谁**——先挑好的位置不会被后来者抢走。
 */

/** 一条批注想在某个区里落位的请求（单区竞争的输入）。 */
internal data class NoteRegionClaim(
    val annotationId: Long,
    /** 批注文字长度（去掉首尾空白），区内放不下全部时长的先取。 */
    val textLength: Int,
    /** 这条批注在该区里的首选候选。 */
    val candidate: NoteSlotCandidate,
    /** 原文选区上缘（页坐标）：全部放不下时按原文上 → 下、左 → 右取舍。 */
    val sourceTop: Float = 0f,
    /** 原文选区左缘（页坐标）。 */
    val sourceLeft: Float = 0f,
    /** 原文选区在本页的逐行墨迹矩形（页坐标）：全部放得下时按它算引线距离之和。 */
    val sourceRects: List<Rect> = emptyList(),
)

/** 区的排列方向（方案 §4.2）。 */
private enum class NotePackAxis {
    /** 行侧区：竖排，依次往下放。 */
    VERTICAL,

    /** 空行区 / 段间距区：横排，依次往右放。 */
    HORIZONTAL,

    /** 宽高比接近：货架式，先横后竖。 */
    SHELF,
}

/**
 * 把一个区的竞争结果排出来：谁能同时放下、各自的框落在哪。
 *
 * @param region 竞争的空白区（所有候选都来自这个区）。
 * @param claims 想用这个区的批注（每条最多一个首选候选）。
 * @param blockers 已经落位的框：行带在行间空档处互相压着（§2.1），同一块空间只能放一条；
 *   候选撞上它们时直接淘汰（不推开），由调用方删掉该候选、重新选这条批注的下一个位置。
 * @return 放下的批注；没放下的不在表里（调用方推进各自的候选链）。
 */
internal fun packNoteRegion(
    region: NoteBlankRegion,
    claims: List<NoteRegionClaim>,
    metrics: NoteMetrics,
    blockers: List<NoteSlotCandidate> = emptyList(),
    pinned: Set<Long> = emptySet(),
): List<NoteSlotCandidate> {
    val area = region.rect
    if (claims.isEmpty() || area.width <= 0f || area.height <= 0f) return emptyList()
    val fitting = claims
        .filter { it.candidate.rect.width <= area.width + NOTE_GEOM_EPS }
        .filter { fitsVertically(it.candidate.rect, it.candidate.lines, area, metrics) }
    if (fitting.isEmpty()) return emptyList()
    val sourceOrdered = fitting.sortedWith(claimSourceOrder())
    val priorityOrdered = fitting.sortedWith(claimPriority())
    val orders = packOrders(fitting, sourceOrdered, priorityOrdered)
    val sourceKey = sourceOrdered.map { it.annotationId }
    var best: List<PackedClaim>? = null
    var bestKey: List<Long>? = null
    for (order in orders) {
        val packed = tryPackOrder(region, order, metrics, blockers, pinned)
        val key = order.map { it.annotationId }
        if (best == null || arrangementBetter(
                packed, best, priorityOrdered, sourceKey, key, bestKey.orEmpty(), fitting.size,
            )
        ) {
            best = packed
            bestKey = key
        }
    }
    return best.orEmpty().map { it.slot }
}

/** 区内一次装箱的结果：某条请求 + 它实际落下的候选槽位。 */
private data class PackedClaim(val claim: NoteRegionClaim, val slot: NoteSlotCandidate)

/**
 * 原文顺序（§4.1）：上 → 下、左 → 右，再按 id 保证确定性。
 * 全部放得下时，这条顺序决定谁先占自己的首选位置；放不下时只用于同长度取舍。
 */
private fun claimSourceOrder(): Comparator<NoteRegionClaim> =
    compareBy<NoteRegionClaim> { it.sourceTop }
        .thenBy { it.sourceLeft }
        .thenBy { it.annotationId }

/** 区内放不下全部时的取舍顺序（§4.1）：长批注优先 → 原文顺序 → id。 */
private fun claimPriority(): Comparator<NoteRegionClaim> =
    compareByDescending<NoteRegionClaim> { it.textLength }
        .then(claimSourceOrder())

/** 条数相同但成员不同时的优先级：按取舍顺序，谁先谁占优。 */
private fun membershipWins(
    a: List<PackedClaim>,
    b: List<PackedClaim>,
    priorityOrdered: List<NoteRegionClaim>,
): Boolean? {
    val idsA = a.mapTo(HashSet(a.size)) { it.claim.annotationId }
    val idsB = b.mapTo(HashSet(b.size)) { it.claim.annotationId }
    for (claim in priorityOrdered) {
        val inA = claim.annotationId in idsA
        val inB = claim.annotationId in idsB
        if (inA != inB) return inA
    }
    return null
}

/**
 * 比较两套区内安排：
 *
 * - 条数多 → 条数并列长优先（原文顺序、id）定留下哪些成员（放不下全部时）；
 * - 成员确定后（全部放得下，或条数与成员都相同）：选各条框到原文墨迹的引线距离之和
 *   最短 → 最大单条距离更小 → 原文顺序 → 坐标/id 确定性兜底（§4.1，2026-12-28 用户定口）；
 * - 放不下全部时只在成员打平之后比摆法，不拿引线距离之和去换掉该留下的人；
 *   仍打平沿用原文顺序 → 移动最少 → 坐标/id 兜底。
 */
private fun arrangementBetter(
    a: List<PackedClaim>,
    b: List<PackedClaim>,
    priorityOrdered: List<NoteRegionClaim>,
    sourceOrderKey: List<Long>,
    orderKeyA: List<Long>,
    orderKeyB: List<Long>,
    allFitCount: Int,
): Boolean {
    if (a.size != b.size) return a.size > b.size
    if (a.size != allFitCount) {
        membershipWins(a, b, priorityOrdered)?.let { return it }
    }
    val distancesA = leadDistances(a)
    val distancesB = leadDistances(b)
    if (distancesA != null && distancesB != null) {
        val sumA = distancesA.sum()
        val sumB = distancesB.sum()
        if (abs(sumA - sumB) > NOTE_GEOM_EPS) return sumA < sumB
        val maxA = distancesA.maxOrNull() ?: 0f
        val maxB = distancesB.maxOrNull() ?: 0f
        if (abs(maxA - maxB) > NOTE_GEOM_EPS) return maxA < maxB
    }
    val sourceA = orderKeyA == sourceOrderKey
    val sourceB = orderKeyB == sourceOrderKey
    if (sourceA != sourceB) return sourceA
    if (a.size == allFitCount) return deterministicTie(a, b, orderKeyA, orderKeyB)
    val moveA = movement(a)
    val moveB = movement(b)
    if (abs(moveA - moveB) > NOTE_GEOM_EPS) return moveA < moveB
    return deterministicTie(a, b, orderKeyA, orderKeyB)
}

/** 完全打平时按坐标与 id 定序：同一输入必须给出同一结果。 */
private fun deterministicTie(
    a: List<PackedClaim>,
    b: List<PackedClaim>,
    orderKeyA: List<Long>,
    orderKeyB: List<Long>,
): Boolean {
    val rectA = a.sortedBy { it.claim.annotationId }.map { it.slot.rect }
    val rectB = b.sortedBy { it.claim.annotationId }.map { it.slot.rect }
    for (i in 0 until min(rectA.size, rectB.size)) {
        val ra = rectA[i]
        val rb = rectB[i]
        if (ra.top != rb.top) return ra.top < rb.top
        if (ra.left != rb.left) return ra.left < rb.left
    }
    for (i in 0 until min(orderKeyA.size, orderKeyB.size)) {
        if (orderKeyA[i] != orderKeyB[i]) return orderKeyA[i] < orderKeyB[i]
    }
    return orderKeyA.size < orderKeyB.size
}

/**
 * 每套安排里各条批注的引线距离：最终框与原文墨迹矩形之间的几何最短距离（边到边）。
 * 任意一条缺少原文墨迹时返回 null，退回原规则。
 */
private fun leadDistances(packed: List<PackedClaim>): List<Float>? {
    val out = ArrayList<Float>(packed.size)
    for (p in packed) {
        val ink = p.claim.sourceRects
        if (ink.isEmpty()) return null
        val rect = p.slot.rect
        out += ink.minOf { source ->
            val dx = max(0f, max(rect.left - source.right, source.left - rect.right))
            val dy = max(0f, max(rect.top - source.bottom, source.top - rect.bottom))
            sqrt(dx * dx + dy * dy)
        }
    }
    return out
}

/** 相对各自首选候选挪了多少（横向 + 纵向绝对位移之和）。 */
private fun movement(packed: List<PackedClaim>): Float =
    packed.sumOf { p ->
        abs(p.slot.rect.left - p.claim.candidate.rect.left).toDouble() +
            abs(p.slot.rect.top - p.claim.candidate.rect.top).toDouble()
    }.toFloat()

/**
 * 候选装箱顺序列表。≤ [NOTE_PACK_MAX_PERMUTE] 条时枚举全部顺序，保证找得到
 * 「能同时放下最多条」和「全部放得下且按原文位置」的安排；更多时只试几套确定性顺序。
 */
private fun packOrders(
    claims: List<NoteRegionClaim>,
    sourceOrdered: List<NoteRegionClaim>,
    priorityOrdered: List<NoteRegionClaim>,
): List<List<NoteRegionClaim>> {
    if (claims.size <= 1) return listOf(sourceOrdered)
    if (claims.size > NOTE_PACK_MAX_PERMUTE) {
        val candidateOrdered = claims.sortedWith(
            compareBy<NoteRegionClaim> { it.candidate.rect.top }
                .thenBy { it.candidate.rect.left }
                .thenBy { it.annotationId },
        )
        return listOf(
            sourceOrdered,
            priorityOrdered,
            candidateOrdered,
            sourceOrdered.reversed(),
            priorityOrdered.reversed(),
            candidateOrdered.reversed(),
        ).distinctBy { order -> order.map { it.annotationId } }
    }
    val out = ArrayList<List<NoteRegionClaim>>()
    fun permute(prefix: MutableList<NoteRegionClaim>, rest: MutableList<NoteRegionClaim>) {
        if (rest.isEmpty()) {
            out += prefix.toList()
            return
        }
        for (i in rest.indices) {
            val v = rest.removeAt(i)
            prefix += v
            permute(prefix, rest)
            prefix.removeAt(prefix.size - 1)
            rest.add(i, v)
        }
    }
    // 从原文顺序出发，第一套就是「按原文位置」的安排；其余顺序只用来确认能否放得更多。
    permute(ArrayList(claims.size), sourceOrdered.toMutableList())
    return out
}

/** 按 [order] 依次贪心装箱；返回实际放下的成员（输家跳过，交给调用方推进候选链）。 */
private fun tryPackOrder(
    region: NoteBlankRegion,
    order: List<NoteRegionClaim>,
    metrics: NoteMetrics,
    blockers: List<NoteSlotCandidate>,
    pinned: Set<Long>,
): List<PackedClaim> {
    val area = region.rect
    val axis = packAxis(region)
    val placed = ArrayList<PackedClaim>(order.size)
    // 已落位的框钉在自己的位置上：后来者只能围着它们找位置，不能把它们挤走。
    for (claim in order) {
        if (claim.annotationId in pinned) placed += PackedClaim(claim, claim.candidate)
    }
    for (claim in order) {
        if (claim.annotationId in pinned) continue
        var rect = legalize(claim.candidate.rect, claim.candidate, area, metrics) ?: continue
        // 已落位框占着的位置不能靠平移绕开：候选被占就丢掉，调用方会沿候选链重选。
        if (blockers.any { conflicts(rect, claim.candidate, it, metrics) }) continue
        var fits = false
        var guard = 0
        while (guard++ < 64) {
            val hit = placed.firstOrNull { conflicts(rect, claim.candidate, it.slot, metrics) }?.slot
            if (hit == null) {
                fits = true
                break
            }
            val next = when (axis) {
                // 行侧区优先竖排；竖排挤不下时，再在这条行带的横向余量里找位置。
                NotePackAxis.VERTICAL ->
                    pushDown(rect, claim.candidate, hit, area, metrics)
                        ?: pushUp(rect, claim.candidate, hit, area, metrics)
                        ?: pushRight(rect, claim.candidate, hit, area, metrics)
                        ?: pushLeft(rect, claim.candidate, hit, area, metrics)
                NotePackAxis.HORIZONTAL ->
                    pushRight(rect, claim.candidate, hit, area, metrics)
                        ?: pushLeft(rect, claim.candidate, hit, area, metrics)
                        ?: pushDown(rect, claim.candidate, hit, area, metrics)
                        ?: pushUp(rect, claim.candidate, hit, area, metrics)
                NotePackAxis.SHELF -> {
                    val right = pushRight(rect, claim.candidate, hit, area, metrics)
                    if (right != null) {
                        right
                    } else {
                        // 这一行放不下了：换到下一行，从区左缘重新起排。
                        // 新行的顶要越过所有已放框的下缘，否则每轮换行都落在同一高度、原地打转。
                        val rowBottom = placed.maxOfOrNull { it.slot.rect.bottom } ?: area.top
                        val top = max(rect.top, rowBottom + noteGapY(metrics))
                        val next = Rect(area.left, top, area.left + rect.width, top + rect.height)
                        if (verticalInkFits(next, claim.candidate.lines, area, metrics)) next else null
                    }
                }
            } ?: break
            val nextRect = legalize(next, claim.candidate, area, metrics) ?: break
            if (nextRect == rect) break // 原地打转
            if (blockers.any { conflicts(nextRect, claim.candidate, it, metrics) }) {
                fits = false
                break
            }
            rect = nextRect
        }
        if (!fits) continue
        val slot = claim.candidate.at(rect)
        placed += PackedClaim(claim, slot)
    }
    return placed
}

/** 枚举区内装箱顺序的上限（5! = 120 种）；再多的批注只试几套确定性顺序。 */
private const val NOTE_PACK_MAX_PERMUTE: Int = 5

/**
 * 单区竞争接到候选链上（方案 §4.1、§4.2）。
 *
 * **一轮一轮比，每条批注每轮只拿自己候选链的第一格去竞争**（第一格 = 名次最高的那一格）：
 *
 * 1. 单区按区归组；候选框相撞的条目（相邻行带伸进同一片空白、跨区扩展框与单区候选）
 *    合并成一组，取各区与候选框的并集作竞争区，走区内装箱（§4.1：全放得下选引线距离之和
 *    最短、放不下才最多条数 → 长优先 → id；§4.2 的排列方向在这一步里）；
 * 2. 单独一组的跨区扩展框（§3.5）只跟**已落位**的框按矩形相撞 / 最小间距查冲突；
 * 3. 条目之间按落位优先级排（§4.1 第 4、5 条：长 → 原文顺序 → id），排定在先的先挑位置；
 * 4. **候选位置被占且没法在同一片空白区里一起排下的，把这一格从自己的链里删掉，后面的
 *    依次顶上来**，下一轮拿新的第一格再比——重新选择这条批注最合理的下一个位置，
 *    不把被占的候选推开到别处。
 *
 * 删掉的位置不会再回来，所以「输的那条沿候选链找次优」是单向的：不存在旧做法里
 * 「长批注拿第 3 格（单区备用）挤掉紧贴原文的短批注的第 1 格、自己转头升级到名次更高的
 * 扩展框走掉、短批注却回不到原位被顶到页边距」（真机 ch=373「这是排比句吧？」）。
 * 也没有「落位后被挤掉」这回事——先挑好的位置不会被后来者抢走。
 *
 * @param candidatesByNote 每条批注的候选链（各自已按 [noteSlotOrder] 由好到差排好）。
 * @return 放下的批注 → 最终落位；没放下的不在表里。
 */
internal fun assignNoteSlots(
    notes: List<NoteInk>,
    candidatesByNote: Map<Long, List<NoteSlotCandidate>>,
    regions: List<NoteBlankRegion>,
    metrics: NoteMetrics,
): Map<Long, NoteSlotCandidate> {
    if (notes.isEmpty() || regions.isEmpty()) return emptyMap()
    val byId = notes.associateBy { it.annotationId }
    // 每条批注一份工作候选链：竞争输掉就删掉第一格，后面的依次顶上来。
    val chain = HashMap<Long, ArrayDeque<NoteSlotCandidate>>(notes.size)
    for (note in notes) {
        chain[note.annotationId] = ArrayDeque(candidatesByNote[note.annotationId].orEmpty())
    }
    // 落位优先级（§4.1 第 4、5 条）：批注长的先挑，长度相同按原文位置（上 → 下、左 → 右），
    // 再按 id。id 互不相同，所以这个次序是全序、可复现。
    val rank = HashMap<Long, Int>(notes.size)
    notes.sortedWith(
        compareByDescending<NoteInk> { it.text.trim().length }
            .thenBy { it.rects.minOfOrNull { r -> r.top } ?: 0f }
            .thenBy { it.rects.minOfOrNull { r -> r.left } ?: 0f }
            .thenBy { it.annotationId },
    ).forEachIndexed { i, note -> rank[note.annotationId] = i }

    val placed = LinkedHashMap<Long, NoteSlotCandidate>(notes.size)
    val pending = notes.mapTo(LinkedHashSet(notes.size)) { it.annotationId }
    // 每一轮：没落位的批注要么落位、要么删掉自己链的第一格；链总长有限，循环必然结束。
    while (pending.isNotEmpty()) {
        val front = LinkedHashMap<Long, NoteSlotCandidate>(pending.size)
        for (id in pending.toList()) {
            val candidate = chain.getValue(id).firstOrNull()
            if (candidate == null) pending.remove(id) else front[id] = candidate
        }
        if (front.isEmpty()) break

        // 同一轮先按区归组，扩展框各自一条；候选框互相撞上的条目属于同一片空白区，
        // 合并成一组按 §4.1 一起排（扩展框与单区候选混排时用并集区）。
        val entries = ArrayList<MutableList<Long>>()
        val byRegion = LinkedHashMap<Int, MutableList<Long>>()
        for ((id, candidate) in front) {
            if (candidate.expanded) {
                entries += mutableListOf(id)
            } else {
                byRegion.getOrPut(candidate.regionId) { ArrayList<Long>().also { entries += it } }.add(id)
            }
        }
        var merged = true
        while (merged) {
            merged = false
            outer@ for (i in entries.indices) {
                for (j in i + 1 until entries.size) {
                    val collides = entries[i].any { a ->
                        val ca = front.getValue(a)
                        entries[j].any { b ->
                            val cb = front.getValue(b)
                            conflicts(ca.rect, ca, cb, metrics)
                        }
                    }
                    if (collides) {
                        entries[i].addAll(entries[j])
                        entries.removeAt(j)
                        merged = true
                        break@outer
                    }
                }
            }
        }
        // 条目按各自最靠前的批注的落位优先级排；一条批注只在一个条目里，这个键互不相同。
        entries.sortBy { entry -> entry.minOf { rank.getValue(it) } }

        for (group in entries) {
            val ids = group.filter { id ->
                val c = front.getValue(id)
                c.expanded || regions.getOrNull(c.regionId) != null
            }
            if (ids.size < group.size) {
                // 候选指向了不存在的区（输入不一致）：这一格作废。
                for (id in group) {
                    if (id !in ids) chain.getValue(id).removeFirst()
                }
            }
            if (ids.isEmpty()) continue
            val candidates = ids.map { front.getValue(it) }
            if (ids.size == 1 && candidates[0].expanded) {
                // 单个扩展框就是一个矩形：只跟已落位的框按矩形相撞 / 最小间距查冲突；
                // 撞上就删掉这一格、下一轮重新选，不推开也不挤掉谁。
                val id = ids[0]
                val candidate = candidates[0]
                val blocked = placed.values.any {
                    it.annotationId != id && conflicts(candidate.rect, candidate, it, metrics)
                }
                if (blocked) {
                    chain.getValue(id).removeFirst()
                } else {
                    placed[id] = candidate
                    pending.remove(id)
                }
                continue
            }
            val region = sharedRegionFor(candidates, regions)
            val claims = ids.map { id -> claimOf(byId[id], front.getValue(id)) }
            // 同一片空白区里已经落位的框：和本组一起按 §4.1 重新排，而不是当成挡路框
            // 直接淘汰候选（真机 ch=373：id=203 第 3 个候选到 region=31 时 id=204 已落位，
            // 两条能并排放下、留 1rem 通道，必须让 id=203 落回右下角位）。
            val regionIds = ids.mapNotNull { id ->
                front.getValue(id).takeIf { !it.expanded }?.regionId
            }.toSet()
            val residents = placed.entries.filter { (id, slot) ->
                id !in ids && !slot.expanded && slot.regionId in regionIds
            }
            if (residents.isNotEmpty()) {
                val residentIds = residents.mapTo(HashSet(residents.size)) { it.key }
                val residentClaims = residents.map { (id, slot) -> claimOf(byId[id], slot) }
                val otherBlockers = placed.values.filter { it.annotationId !in residentIds }
                val packedAll = packNoteRegion(
                    region,
                    claims + residentClaims,
                    metrics,
                    otherBlockers,
                    pinned = residentIds,
                )
                val wonAll = packedAll.mapTo(HashSet(packedAll.size)) { it.annotationId }
                for (winner in packedAll) {
                    placed[winner.annotationId] = winner
                    if (winner.annotationId !in residentIds) pending.remove(winner.annotationId)
                }
                for (id in ids) {
                    if (id in wonAll) continue
                    chain.getValue(id).removeFirst()
                }
                continue
            }
            val winners = packNoteRegion(region, claims, metrics, placed.values.toList())
            val won = winners.mapTo(HashSet(winners.size)) { it.annotationId }
            for (winner in winners) {
                placed[winner.annotationId] = winner
                pending.remove(winner.annotationId)
            }
            for (id in ids) {
                if (id in won) continue
                // 这一格被占了（输了或撞上已落位框）：删掉它，下一轮从候选链重新选位置。
                chain.getValue(id).removeFirst()
            }
        }
    }
    return placed
}

/**
 * 同组候选共用的竞争区：同一块空白区里的多条候选（含跨区扩展框）一起排布时的外框。
 *
 * 普通单区组仍用原区（id、类型都不变）；跨区扩展框或几个相撞的行带区合并进来时，
 * 取各区与各候选框的并集，区类型不同时按外框宽高比由 [packAxis] 决定排列方向。
 */
private fun sharedRegionFor(
    candidates: List<NoteSlotCandidate>,
    regions: List<NoteBlankRegion>,
): NoteBlankRegion {
    val bases = candidates.mapNotNull { regions.getOrNull(it.regionId) }
    if (bases.size == candidates.size &&
        candidates.none { it.expanded } &&
        bases.all { it.id == bases[0].id }
    ) {
        return bases[0]
    }
    var left = Float.POSITIVE_INFINITY
    var top = Float.POSITIVE_INFINITY
    var right = Float.NEGATIVE_INFINITY
    var bottom = Float.NEGATIVE_INFINITY
    fun include(rect: Rect) {
        left = min(left, rect.left)
        top = min(top, rect.top)
        right = max(right, rect.right)
        bottom = max(bottom, rect.bottom)
    }
    for (base in bases) include(base.rect)
    for (c in candidates) include(c.rect)
    val kinds = bases.map { it.kind }.distinct()
    val kind = when {
        kinds.size == 1 -> kinds[0]
        else -> NoteRegionKind.PARAGRAPH_GAP
    }
    return NoteBlankRegion(
        id = -1,
        kind = kind,
        rect = Rect(left, top, right, bottom),
        lineIndex = -1,
        blockId = -1,
    )
}

/** 由批注与候选构造竞争请求（§4.1 取舍的输入：文字长度、原文位置、候选本身）。 */
private fun claimOf(note: NoteInk?, candidate: NoteSlotCandidate): NoteRegionClaim {
    val inkRects = note?.rects.orEmpty()
    return NoteRegionClaim(
        annotationId = candidate.annotationId,
        textLength = note?.text?.trim()?.length ?: 0,
        candidate = candidate,
        sourceTop = inkRects.minOfOrNull { it.top } ?: 0f,
        sourceLeft = inkRects.minOfOrNull { it.left } ?: 0f,
        sourceRects = inkRects,
    )
}

/**
 * 批注与批注的**纵向**最小间距：带底色 / 边框时框本身就是边界，两个框可以边贴边
 * （框内自带内边距）；透明框仍按字墨迹留 [NoteMetrics.marginY]（两段字墨迹贴在一起会看成同一段）。
 */
private fun noteGapY(metrics: NoteMetrics): Float =
    if (metrics.framed) 0f else metrics.marginY

/** 区的排列方向（方案 §4.2）：行侧区总是竖排，其余按宽高比，接近方形时用货架式。 */
private fun packAxis(region: NoteBlankRegion): NotePackAxis {
    val w = region.rect.width
    val h = region.rect.height
    if (w <= 0f || h <= 0f) return NotePackAxis.VERTICAL
    if (region.kind == NoteRegionKind.LINE_SIDE) return NotePackAxis.VERTICAL
    val ratio = max(w, h) / min(w, h)
    if (ratio <= NOTE_PACK_SHELF_RATIO) return NotePackAxis.SHELF
    return if (w >= h) NotePackAxis.HORIZONTAL else NotePackAxis.VERTICAL
}

/** 宽高比小于这个值时算「接近方形」，改用货架式排列。 */
private const val NOTE_PACK_SHELF_RATIO: Float = 1.25f

/**
 * 框与已放框会不会撞：矩形按 [NoteMetrics.marginX] / [NoteMetrics.marginY] 避让，只看框本身。
 */
private fun conflicts(
    rect: Rect,
    candidate: NoteSlotCandidate,
    other: NoteSlotCandidate,
    metrics: NoteMetrics,
): Boolean {
    // 同一区内的两条批注之间仍按整行行盒留默认间距；跨区来挡路的框里，透明框上下那段
    // 行距什么都不画（§2.2：区高按字墨迹收），只按看得见的字墨迹判相撞——否则相邻行侧区
    // 的透明框底会把段间距区整条可行位置挡掉（真机 ch=373：324 的透明框底压住段间距区顶，
    // 段间距区只剩一个位置，313 / 322 只能落一条）。
    val sameRegion = candidate.regionId == other.regionId &&
        !candidate.expanded && !other.expanded
    val a = if (sameRegion) rect else metrics.solidRect(rect, candidate.lines)
    val b = if (sameRegion) other.rect else metrics.solidRect(other.rect, other.lines)
    return noteRectsConflict(a, b, metrics.marginX, noteGapY(metrics))
}

/** 同区排布向下错开：框顶挪到相邻框下缘 + 最小间距；出区就返回 null。 */
private fun pushDown(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    area: Rect,
    metrics: NoteMetrics,
): Rect? {
    val top = max(rect.top, hit.rect.bottom + noteGapY(metrics))
    if (top <= rect.top + NOTE_GEOM_EPS) return null
    val next = Rect(rect.left, top, rect.right, top + rect.height)
    if (!verticalInkFits(next, candidate.lines, area, metrics)) return null
    return next
}

/** 同区排布向上错开：框底挪到相邻框上缘 − 最小间距；出区就返回 null。 */
private fun pushUp(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    area: Rect,
    metrics: NoteMetrics,
): Rect? {
    val newTop = min(rect.top, hit.rect.top - noteGapY(metrics) - rect.height)
    if (newTop >= rect.top - NOTE_GEOM_EPS) return null
    val next = Rect(rect.left, newTop, rect.right, newTop + rect.height)
    if (!verticalInkFits(next, candidate.lines, area, metrics)) return null
    return next
}

/**
 * 同区多条错开到左右两侧时的间距：右 / 右上 / 右下 的引线从框左侧出去，
 * 错到相邻批注右边后，框与相邻批注之间仍须留出角位 / 侧位规定的 1rem 引线通道；
 * 左 / 左上 / 左下镜像。正上 / 正下没有横向出线侧，仍按批注间最小间距 [NoteMetrics.marginX]。
 */
private fun pushGapX(candidate: NoteSlotCandidate, metrics: NoteMetrics, exitLeft: Boolean): Float {
    val exitsSide = when (candidate.side) {
        NoteSide.RIGHT, NoteSide.ABOVE_RIGHT, NoteSide.BELOW_RIGHT -> exitLeft
        NoteSide.LEFT, NoteSide.ABOVE_LEFT, NoteSide.BELOW_LEFT -> !exitLeft
        else -> false
    }
    return if (exitsSide) max(metrics.marginX, metrics.preferredMargin) else metrics.marginX
}

/** 同区排布横向错开：框左缘挪到相邻框右缘 + 间距；出区就返回 null。 */
private fun pushRight(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    area: Rect,
    metrics: NoteMetrics,
): Rect? {
    val left = max(rect.left, hit.rect.right + pushGapX(candidate, metrics, exitLeft = true))
    if (left <= rect.left + NOTE_GEOM_EPS) return null
    val bounds = leftBounds(candidate, rect.width, area) ?: return null
    if (left > bounds.second + NOTE_GEOM_EPS) return null
    return Rect(left, rect.top, left + rect.width, rect.bottom)
}

/** 同区排布横向往左错开：框右缘挪到相邻框左缘 − 间距；出区就返回 null。 */
private fun pushLeft(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    area: Rect,
    metrics: NoteMetrics,
): Rect? {
    val newLeft = min(rect.left, hit.rect.left - pushGapX(candidate, metrics, exitLeft = false) - rect.width)
    if (newLeft >= rect.left - NOTE_GEOM_EPS) return null
    val bounds = leftBounds(candidate, rect.width, area) ?: return null
    if (newLeft < bounds.first - NOTE_GEOM_EPS) return null
    return Rect(newLeft, rect.top, newLeft + rect.width, rect.bottom)
}

/**
 * 同区排布横向可错开的范围（方案 §3.3 的 1rem 边界不许被破坏）：
 *
 * - 左 / 左上 / 左下：框右缘已经贴住 `x − 1rem` 上界，只能往左让，不能往右；
 * - 右 / 右上 / 右下：框左缘已经贴住 `x + 1rem` 下界，只能往右让，不能往左；
 * - 正上 / 正下 / 隔行：区里任意位置。
 */
private fun leftBounds(
    candidate: NoteSlotCandidate,
    width: Float,
    area: Rect,
): Pair<Float, Float>? {
    val lo: Float
    val hi: Float
    when (candidate.side) {
        NoteSide.LEFT, NoteSide.ABOVE_LEFT, NoteSide.BELOW_LEFT -> {
            lo = area.left
            hi = min(area.right, candidate.rect.left)
        }
        NoteSide.RIGHT, NoteSide.ABOVE_RIGHT, NoteSide.BELOW_RIGHT -> {
            lo = max(area.left, candidate.rect.left)
            hi = area.right - width
        }
        else -> {
            lo = area.left
            hi = area.right - width
        }
    }
    if (hi + NOTE_GEOM_EPS < lo) return null
    return lo to max(lo, hi)
}

/**
 * 批注在区内「放不放得下」按**看得见的高度**量（方案 §2：区高 = 可用矩形高）：
 * 带底色 / 边框时框本身是实心的，按整行行盒；框透明时按字墨迹（[NoteMetrics.solidRect]），
 * 框多出来的透明行距允许探出区外。否则段间距 / 空行区按字墨迹高收进来，
 * 一行框却仍是整行行盒高，候选会被这里按框高误判成放不下（真机 ch=373）。
 */
private fun fitsVertically(rect: Rect, lines: Int, area: Rect, metrics: NoteMetrics): Boolean =
    metrics.solidRect(rect, lines).height <= area.height + NOTE_GEOM_EPS

/** 框（含透明行距）挪到 [rect] 后，字墨迹是否整个落在 [area] 的纵向范围内。 */
private fun verticalInkFits(rect: Rect, lines: Int, area: Rect, metrics: NoteMetrics): Boolean {
    val solid = metrics.solidRect(rect, lines)
    return solid.height <= area.height + NOTE_GEOM_EPS &&
        solid.top >= area.top - NOTE_GEOM_EPS &&
        solid.bottom <= area.bottom + NOTE_GEOM_EPS
}

/** 把框夹回区里，并守住该方向的 1rem 边界；夹不进去返回 null。 */
private fun legalize(
    rect: Rect,
    candidate: NoteSlotCandidate,
    area: Rect,
    metrics: NoteMetrics,
): Rect? {
    val w = rect.width
    val solid = metrics.solidRect(rect, candidate.lines)
    if (w > area.width + NOTE_GEOM_EPS || solid.height > area.height + NOTE_GEOM_EPS) return null
    val (lo, hi) = leftBounds(candidate, w, area) ?: return null
    val left = rect.left.coerceIn(lo, hi)
    // 只把**字墨迹**夹回区里：透明框上下那段行距看不见，允许探出区外（框高仍保持整行行盒）。
    val inkTopOffset = solid.top - rect.top
    val minTop = area.top - inkTopOffset
    val maxTop = area.bottom - inkTopOffset - solid.height
    if (maxTop + NOTE_GEOM_EPS < minTop) return null
    val top = rect.top.coerceIn(minTop, max(minTop, maxTop))
    return Rect(left, top, left + w, top + rect.height)
}
