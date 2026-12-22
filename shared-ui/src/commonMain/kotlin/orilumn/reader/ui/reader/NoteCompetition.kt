package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 单区竞争与区内排列（`docs/批注空白区与定位-重构方案.md` §4.1～§4.3）。
 *
 * 同一个空白区里有多条批注要放时：
 *
 * 1. **先尝试全部放下**：枚举区内顺序逐条贪心装箱，能一起放下就一起放；全部放得下时
 *    优先按**原文位置关系**（原文上 → 下、左 → 右）分配空间，不按文字长短抢位（§4.1）；
 * 2. 全部放不下时，取能同时放下**最多条数**的安排；条数并列时按「批注内容长 →
 *    原文位置 → id」取舍（§4.1）；
 * 3. 框先落在自己的首选位置，撞上已放的框（按 `marginX` / `marginY`）或 1em 通道时，
 *    沿区的排列方向推开；推不出区就淘汰，由调用方推进到自己的下一个候选（§4.3）；
 * 4. 排列方向（§4.2）：行侧区竖排、空行区 / 段间距区横排，宽高比接近时按货架式
 *    先横后竖；所有落位都按实际矩形避让，不按区的整块占位。
 * 5. 跨区扩展框（§3.5：逐个串连续空白区扩出的**一个矩形框**）与已放批注的冲突同按
 *    此规则裁决（§4.4，2026-12-17 用户定口：竞争条件按 §4.1 / §4.3，没有「扩展框不挤
 *    单区」的特例）：框撞或占住别人的 1em 通道、不算同时放下时，按「长 → 原文顺序 → id」
 *    取舍；赢家占位，**输家若已放好就被挤回自己的候选链找次优**（§4.1 第 6 条）。
 *    驱逐按静态属性的严格全序走，不会往返；「最多条数」只在区装箱里做安排比较。
 */

/** 一条批注想在某个区里落位的请求（单区竞争的输入）。 */
internal data class NoteRegionClaim(
    val annotationId: Long,
    /** 批注文字长度（去掉首尾空白），区内放不下全部时长的先取。 */
    val textLength: Int,
    /** 这条批注在该区里的首选候选（含自己的 1em 通道）。 */
    val candidate: NoteSlotCandidate,
    /** 原文选区上缘（页坐标）：全部放得下时按原文上 → 下、左 → 右分配。 */
    val sourceTop: Float = 0f,
    /** 原文选区左缘（页坐标）。 */
    val sourceLeft: Float = 0f,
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
 * @param blockers 已经落在**其他区**的框：行带在行间空档处互相压着（§2.1），
 *   同一块空间只能放一条，所以别的区放下的框也要避让。
 * @return 放下的批注；没放下的不在表里（调用方推进各自的候选链）。
 */
internal fun packNoteRegion(
    region: NoteBlankRegion,
    claims: List<NoteRegionClaim>,
    metrics: NoteMetrics,
    blockers: List<NoteSlotCandidate> = emptyList(),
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
        val packed = tryPackOrder(region, order, metrics, blockers)
        val key = order.map { it.annotationId }
        if (best == null || arrangementBetter(
                packed, best, priorityOrdered, sourceKey, key, bestKey.orEmpty(),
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
 * 比较两套区内安排：条数多 → 条数并列长优先（原文顺序、id） →
 * 全部放得下 / 成员相同时优先按原文顺序排的那套 → 移动最少 → 坐标/id 确定性兜底。
 */
private fun arrangementBetter(
    a: List<PackedClaim>,
    b: List<PackedClaim>,
    priorityOrdered: List<NoteRegionClaim>,
    sourceOrderKey: List<Long>,
    orderKeyA: List<Long>,
    orderKeyB: List<Long>,
): Boolean {
    if (a.size != b.size) return a.size > b.size
    membershipWins(a, b, priorityOrdered)?.let { return it }
    val sourceA = orderKeyA == sourceOrderKey
    val sourceB = orderKeyB == sourceOrderKey
    if (sourceA != sourceB) return sourceA
    val moveA = movement(a)
    val moveB = movement(b)
    if (abs(moveA - moveB) > NOTE_GEOM_EPS) return moveA < moveB
    // 完全打平时按坐标与 id 定序：同一输入必须给出同一结果。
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
): List<PackedClaim> {
    val area = region.rect
    val axis = packAxis(region)
    val placed = ArrayList<PackedClaim>(order.size)
    // 别的区已经放下的框同样算「已占」，但不算这个区的战果。
    val occupied = ArrayList<NoteSlotCandidate>(order.size + blockers.size)
    occupied += blockers
    for (claim in order) {
        var rect = legalize(claim.candidate.rect, claim.candidate, area, metrics) ?: continue
        var fits = false
        var guard = 0
        while (guard++ < 64) {
            val hit = occupied.firstOrNull { conflicts(rect, claim.candidate, it, metrics) }
            if (hit == null) {
                fits = true
                break
            }
            val next = when (axis) {
                // 行侧区优先竖排；竖排挤不下时，再在这条行带的横向余量里找位置
                // （真机「让位后贴到挡路框右侧」就是这种情况，§4.2「所有落位按实际矩形避让」）。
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
                        // 上一行的 1em 通道可能探到本行来，所以新行的顶要越过所有已放框与通道的下缘，
                        // 否则每轮换行都落在同一高度、原地打转（通道横在行间时）。
                        val rowBottom = occupied.maxOfOrNull {
                            max(it.rect.bottom, it.corridor.at(it.rect).bottom)
                        } ?: area.top
                        val top = max(rect.top, rowBottom + noteGapY(metrics))
                        val next = Rect(area.left, top, area.left + rect.width, top + rect.height)
                        if (verticalInkFits(next, claim.candidate.lines, area, metrics)) next else null
                    }
                }
            } ?: break
            val nextRect = legalize(next, claim.candidate, area, metrics) ?: break
            if (nextRect == rect) break // 推不动：避免原地打转
            rect = nextRect
        }
        if (!fits) continue
        val slot = claim.candidate.at(rect)
        placed += PackedClaim(claim, slot)
        occupied += slot
    }
    return placed
}

/** 枚举区内装箱顺序的上限（5! = 120 种）；再多的批注只试几套确定性顺序。 */
private const val NOTE_PACK_MAX_PERMUTE: Int = 5

/**
 * 单区竞争接到候选链上：反复「每条的下一候选 → 按区竞争 → 赢的落位、输的推进候选」，
 * 直到每条的候选用完（方案 §4.1「输的那条按自己的候选链找次优位置」）。
 *
 * 分两个阶段（§4.4）：先把**单区候选**放完，再放**跨区扩展框**（§3.5：逐个串连续
 * 空白区扩出的一个矩形框）。扩展框不参与单区装箱（它跨好几个区），但与已放批注
 * 冲突时按 §4.1 竞争裁决（长 → 原文顺序 → id；§4.3：框相撞或占住别人的 1em 通道
 * 都算「不算同时放下」），赢家占位，输家的已放批注被挤回自己的候选链找次优；
 * 有驱逐就回到第一阶段重竞，循环到不再有驱逐为止。
 *
 * @param candidatesByNote 每条批注的候选链（各自已按 [noteSlotOrder] 由好到差排好）。
 * @param evictedBy 可选输出：被挤掉的批注 → 挤掉它的批注（§4.1 竞争），供调试日志用。
 * @return 放下的批注 → 最终落位；没放下的不在表里。
 */
internal fun assignNoteSlots(
    notes: List<NoteInk>,
    candidatesByNote: Map<Long, List<NoteSlotCandidate>>,
    regions: List<NoteBlankRegion>,
    metrics: NoteMetrics,
    evictedBy: MutableMap<Long, Long>? = null,
): Map<Long, NoteSlotCandidate> {
    if (notes.isEmpty() || regions.isEmpty()) return emptyMap()
    val byId = notes.associateBy { it.annotationId }
    val cursor = HashMap<Long, Int>(notes.size)
    val placed = LinkedHashMap<Long, NoteSlotCandidate>(notes.size)
    // 每条已落位批注在候选链里的下标。装箱让位时 [NoteSlotCandidate.at] 对新 rect 产生副本，
    // 落位槽位不再是链里的那个对象，按身份（`===`）找回名次会失败——§4.4.3「名次更高的
    // 扩展框仍要回头争取」与 §4.1 第 6 条「输的沿候选链找次优」都靠这个名次（真机 ch=373
    // 「就像」：单区落位被推开后，链上名次更高的扩展框再也没被试）。落位时显式记下，
    // 与 `placed` 同步增删。
    val placedIdx = HashMap<Long, Int>(notes.size)
    val pending = notes.mapTo(LinkedHashSet(notes.size)) { it.annotationId }
    // 驱逐按静态属性的严格全序裁决（长 → 原文顺序 → id），不会往返；预算是防御性上限：
    // 全部批注的候选总数（每次驱逐至少消耗输家候选链的一步）。
    var budget = notes.sumOf { candidatesByNote[it.annotationId].orEmpty().size }
    var evicted = true
    while (evicted && budget > 0) {
        evicted = false

        // ── 第一阶段：单区候选之间按区竞争（扩展框先跳过）。
        while (pending.isNotEmpty()) {
            val groups = LinkedHashMap<Int, MutableList<Long>>()
            for (id in pending.sorted()) {
                val list = candidatesByNote[id].orEmpty()
                var next = cursor[id] ?: 0
                // 扩展框（跨区矩形）留给第二阶段：先在单区候选里竞争（§4.4）。
                while (next < list.size && list[next].expanded) next++
                cursor[id] = next
                val candidate = list.getOrNull(next)
                if (candidate == null) {
                    // 单区候选走完：等第二阶段的扩展框。
                    pending.remove(id)
                    continue
                }
                groups.getOrPut(candidate.regionId) { ArrayList() }.add(id)
            }
            if (groups.isEmpty()) break
            var progressed = false
            for ((regionId, ids) in groups) {
                val region = regions.getOrNull(regionId)
                if (region == null) {
                    // 候选指向了不存在的区（输入不一致）：这一格作废，继续往后走。
                    for (id in ids) cursor[id] = (cursor[id] ?: 0) + 1
                    progressed = true
                    continue
                }
                val claims = ids.map { id ->
                    claimOf(byId[id], candidatesByNote.getValue(id)[cursor[id] ?: 0])
                }
                val winners = packNoteRegion(region, claims, metrics, placed.values.toList())
                val won = winners.mapTo(HashSet(winners.size)) { it.annotationId }
                for (winner in winners) {
                    placed[winner.annotationId] = winner
                    // 这条被认领时的名次就是它当前的 cursor（扩展框在建组时已跳过）。
                    placedIdx[winner.annotationId] = cursor[winner.annotationId] ?: 0
                    pending.remove(winner.annotationId)
                }
                for (id in ids) {
                    if (id in won) continue
                    // 这一格输了：推进到自己的下一个候选（§4.1 第 5 条）。
                    cursor[id] = (cursor[id] ?: 0) + 1
                    progressed = true
                }
            }
            if (!progressed) break
        }

        // ── 第二阶段：扩展框按剩余空间落位；与已放批注冲突时按 §4.1 竞争裁决
        //    （长 → 原文顺序 → id；§4.3：框相撞或占住别人的 1em 通道都算「不算同时放下」）。
        //    赢家占位；输家若已放好，被挤回自己的候选链找次优（§4.1 第 6 条）。
        val evictedThisPass = HashSet<Long>()
        for (note in notes) {
            val id = note.annotationId
            // 本轮被挤掉的不再本轮抢位：先回第一阶段按单区候选重竞。
            if (id in evictedThisPass) continue
            val list = candidatesByNote[id].orEmpty()
            val current = placed[id]
            // 扩展框是候选链里名次更高的位置时（例如段间距区第一候选是扩展框、单区候选排在它后面），
            // 第一阶段先把这条批注放到了较差的单区候选；第二阶段仍要回头试它更好的扩展框，
            // 否则「扩展框」退成了「单区全失败才试」，名次更高的段间距会在第一阶段被跳过。
            // 名次用记下的 [placedIdx]：单区落位被竞争推开时槽位是副本，按身份在链里找不到。
            val currentIdx = placedIdx[id] ?: list.size
            for ((idx, candidate) in list.withIndex()) {
                if (!candidate.expanded) continue
                // 已放批注只试名次比当前落位更靠前的扩展框；同一条链后面的扩展框不改已落好的位置。
                if (current != null && idx >= currentIdx) break
                // 扩展框就是一个矩形：按它自己避让（§3.5：框 = 各区并集里的最大矩形，
                // 不压任何一行的墨迹）。
                val clashes = placed.values.filter { other ->
                    other.annotationId != id && conflicts(candidate.rect, candidate, other, metrics)
                }
                // §4.1：冲突的已放批注**全部**输给它才落位；有更强的挡着就跳过这个候选。
                val losers = clashes.filter { other ->
                    claimPriority().compare(
                        claimOf(note, candidate),
                        claimOf(byId[other.annotationId], other),
                    ) < 0
                }
                if (losers.size != clashes.size) continue
                // 自我退位：放掉原单区落位、占住名次更高的扩展框。记下让出的区，
                // 占位落定后把被这个占位推离自然位的批注送回重竞（占位释放 → 推挤成孤儿）。
                val releasedRegionId = if (current != null) {
                    placed.remove(id)
                    placedIdx.remove(id)
                    current.regionId
                } else null
                for (other in losers) {
                    val loserId = other.annotationId
                    // 让出的位置的名次用记下的下标：让出的槽位可能已被竞争推开（副本），
                    // 按身份在链里找不到时 cursor 也必须越过该名次（§4.1 第 6 条）。
                    val loserIdx = placedIdx[loserId] ?: -1
                    placed.remove(loserId)
                    placedIdx.remove(loserId)
                    // 输家回自己的候选链：从让出的位置往后起算（§4.1 第 6 条），回第一阶段重竞。
                    if (loserIdx >= 0) cursor[loserId] = max(cursor[loserId] ?: 0, loserIdx + 1)
                    pending.add(loserId)
                    evictedThisPass += loserId
                    evictedBy?.put(loserId, id)
                    budget--
                }
                placed[id] = candidate
                placedIdx[id] = idx
                evicted = true
                // 占位释放后的孤儿推挤（§4.4「循环直到稳定」；④a 的镜像）：让出的区里，落位被竞争
                // 推离自然位的批注（槽位是 [NoteSlotCandidate.at] 产生的副本、≠ 链里那个对象），其推挤
                // 已失去依据，送回第一阶段按自然候选重竞、落回自然位。真机 ch=373「就像」：短批注升级
                // 走掉、释放单区占位后，长批注不再被这个幽灵占位顶到页边、引线绕半页。每次自我退位
                // 严格降低该批注的落位名次（[placedIdx] 递减），重竞轮数有界、不会震荡。
                if (releasedRegionId != null) {
                    val orphaned = ArrayList<Long>()
                    for ((otherId, slot) in placed) {
                        if (otherId == id || slot.regionId != releasedRegionId) continue
                        val otherIdx = placedIdx[otherId] ?: continue
                        val natural = candidatesByNote[otherId]?.getOrNull(otherIdx) ?: continue
                        if (slot !== natural) orphaned += otherId
                    }
                    for (otherId in orphaned) {
                        val otherIdx = placedIdx.getValue(otherId)
                        placed.remove(otherId)
                        placedIdx.remove(otherId)
                        cursor[otherId] = otherIdx // 回到自然候选重竞（名次不变）。
                        pending.add(otherId)
                        evicted = true
                    }
                }
                break
            }
        }
    }
    return placed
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
 * 框与已放框会不会撞：矩形按 [NoteMetrics.marginX] / [NoteMetrics.marginY] 避让，
 * 另加两条 1em 通道——占住别人的通道、或自己的通道被别人压住，都不算「同时放下」（§4.3）。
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
    if (noteRectsConflict(a, b, metrics.marginX, noteGapY(metrics))) return true
    if (overlapsWithEps(a, other.corridor.at(other.rect))) return true
    if (overlapsWithEps(candidate.corridor.at(rect), b)) return true
    return false
}

/** 两个矩形是否真的交叠（只碰边不算）。 */
private fun overlapsWithEps(a: Rect, b: Rect): Boolean =
    a.left < b.right - NOTE_GEOM_EPS &&
        b.left < a.right - NOTE_GEOM_EPS &&
        a.top < b.bottom - NOTE_GEOM_EPS &&
        b.top < a.bottom - NOTE_GEOM_EPS

/** 竖向推开：框顶挪到冲突块下缘 + 最小间距；出区就返回 null。 */
private fun pushDown(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    area: Rect,
    metrics: NoteMetrics,
): Rect? {
    val bottom = conflictBottom(rect, candidate, hit, metrics)
    val top = max(rect.top, bottom + noteGapY(metrics))
    if (top <= rect.top + NOTE_GEOM_EPS) return null
    val next = Rect(rect.left, top, rect.right, top + rect.height)
    if (!verticalInkFits(next, candidate.lines, area, metrics)) return null
    return next
}

/** 竖向往上让：框底挪到冲突块上缘 − 最小间距；出区就返回 null。 */
private fun pushUp(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    area: Rect,
    metrics: NoteMetrics,
): Rect? {
    val top = conflictTop(rect, candidate, hit, metrics)
    val newTop = min(rect.top, top - noteGapY(metrics) - rect.height)
    if (newTop >= rect.top - NOTE_GEOM_EPS) return null
    val next = Rect(rect.left, newTop, rect.right, newTop + rect.height)
    if (!verticalInkFits(next, candidate.lines, area, metrics)) return null
    return next
}

/** 横向推开：框左缘挪到冲突块右缘 + 最小间距；出区就返回 null。 */
private fun pushRight(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    area: Rect,
    metrics: NoteMetrics,
): Rect? {
    val right = conflictRight(rect, candidate, hit, metrics)
    val left = max(rect.left, right + metrics.marginX)
    if (left <= rect.left + NOTE_GEOM_EPS) return null
    val bounds = leftBounds(candidate, rect.width, area) ?: return null
    if (left > bounds.second + NOTE_GEOM_EPS) return null
    return Rect(left, rect.top, left + rect.width, rect.bottom)
}

/** 横向往左让：框右缘挪到冲突块左缘 − 最小间距；出区就返回 null。 */
private fun pushLeft(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    area: Rect,
    metrics: NoteMetrics,
): Rect? {
    val left = conflictLeft(rect, candidate, hit, metrics)
    val newLeft = min(rect.left, left - metrics.marginX - rect.width)
    if (newLeft >= rect.left - NOTE_GEOM_EPS) return null
    val bounds = leftBounds(candidate, rect.width, area) ?: return null
    if (newLeft < bounds.first - NOTE_GEOM_EPS) return null
    return Rect(newLeft, rect.top, newLeft + rect.width, rect.bottom)
}

/**
 * 冲突块的下缘（矩形冲突 / 对方通道 / 自己的通道，推开时至少要越过它）。
 *
 * 自己的通道存的是相对框的偏移；它跟着框一起挪，所以即使此刻还没压到对方框，
 * 推开后也可能压上。这里把框和通道一起当成移动的整体，按两者最靠外的边算需要让到哪
 * （真机「写动态仅需两三字」：框右移后左侧 1em 通道仍压着左边的批注，原地打转）。
 */
private fun conflictBottom(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    metrics: NoteMetrics,
): Float {
    var bottom = Float.NEGATIVE_INFINITY
    val ownCorridor = candidate.corridor.at(rect)
    if (noteRectsConflict(rect, hit.rect, metrics.marginX, noteGapY(metrics)) ||
        overlapsWithEps(ownCorridor, hit.rect)
    ) {
        val ownTopOffset = min(0f, ownCorridor.top - rect.top)
        bottom = max(bottom, hit.rect.bottom - ownTopOffset)
    }
    val otherCorridor = hit.corridor.at(hit.rect)
    if (overlapsWithEps(rect, otherCorridor)) bottom = max(bottom, otherCorridor.bottom)
    return bottom
}

/** 冲突块的右缘（同上；自己的通道若在框左侧，推开时要把它一起让出去）。 */
private fun conflictRight(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    metrics: NoteMetrics,
): Float {
    var right = Float.NEGATIVE_INFINITY
    val ownCorridor = candidate.corridor.at(rect)
    if (noteRectsConflict(rect, hit.rect, metrics.marginX, noteGapY(metrics)) ||
        overlapsWithEps(ownCorridor, hit.rect)
    ) {
        val ownLeftOffset = min(0f, ownCorridor.left - rect.left)
        right = max(right, hit.rect.right - ownLeftOffset)
    }
    val otherCorridor = hit.corridor.at(hit.rect)
    if (overlapsWithEps(rect, otherCorridor)) right = max(right, otherCorridor.right)
    return right
}

/** 冲突块的上缘（同上；`pushUp` 用 `top − 框高` 当新框底，这里先折算成它的口径）。 */
private fun conflictTop(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    metrics: NoteMetrics,
): Float {
    var top = Float.POSITIVE_INFINITY
    val ownCorridor = candidate.corridor.at(rect)
    if (noteRectsConflict(rect, hit.rect, metrics.marginX, noteGapY(metrics)) ||
        overlapsWithEps(ownCorridor, hit.rect)
    ) {
        val h = rect.height
        // 框与通道作为一个整体往上让：最靠下的边决定新框顶能到哪。
        val ownBottomExtent = max(h, ownCorridor.bottom - rect.top)
        top = min(top, hit.rect.top + h - ownBottomExtent)
    }
    val otherCorridor = hit.corridor.at(hit.rect)
    if (overlapsWithEps(rect, otherCorridor)) top = min(top, otherCorridor.top)
    return top
}

/** 冲突块的左缘（同上；自己的通道若在框右侧，推开时要把它一起让出去）。 */
private fun conflictLeft(
    rect: Rect,
    candidate: NoteSlotCandidate,
    hit: NoteSlotCandidate,
    metrics: NoteMetrics,
): Float {
    var left = Float.POSITIVE_INFINITY
    val ownCorridor = candidate.corridor.at(rect)
    if (noteRectsConflict(rect, hit.rect, metrics.marginX, noteGapY(metrics)) ||
        overlapsWithEps(ownCorridor, hit.rect)
    ) {
        val w = rect.width
        val ownRightExtent = max(w, ownCorridor.right - rect.left)
        left = min(left, hit.rect.left - ownRightExtent + w)
    }
    val otherCorridor = hit.corridor.at(hit.rect)
    if (overlapsWithEps(rect, otherCorridor)) left = min(left, otherCorridor.left)
    return left
}

/**
 * 横向可移动范围（方案 §3.3 的 1em 边界不许被推开破坏）：
 *
 * - 左 / 左上 / 左下：框右缘已经贴住 `x − 1em` 上界，只能往左让，不能往右；
 * - 右 / 右上 / 右下：框左缘已经贴住 `x + 1em` 下界，只能往右让，不能往左；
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

/** 把框夹回区里，并守住该方向的 1em 边界；夹不进去返回 null。 */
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
