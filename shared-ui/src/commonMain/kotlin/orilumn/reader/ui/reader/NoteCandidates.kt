package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * 侧位的资格与优先档（2026-12-17 用户定口；2026-12-22 改软优先档）：
 *
 * - **左侧资格**：原文首字距行首超过 5 个汉字宽度时，不使用左侧（不生成左侧候选）；
 * - **侧位优先档**（2026-12-22 用户定口，两侧同适用）：档值 = min(偏离字数,
 *   [NOTE_SIDE_NO_PREF_DEV_CHARS])。偏离 0（左侧贴行首 / 右侧贴行末）= **硬优先**，
 *   不论距离排先（2026-12-17 定口不变）；偏离 1～5 = **软优先**，每偏离一字降一档，
 *   仍压过相邻 / 隔行与不获优先的侧位（不论距离）；偏离 ≥6 = **不获优先**，与相邻 /
 *   隔行同场按距离比远近。2026-12-19 定口取消的旧「偏离小于 10 字」门槛不再恢复——
 *   软优先档只到偏离 5 字为止，≥6 字一律看距离。
 * - **同时贴行首与行末**（整行选区）：两侧都硬优先，同档后由既有的「同距右优先左」取右。
 * - **右侧硬优先的前提与让位**（2026-12-17 用户定口修订）：右侧硬优先只在右侧单区放得下
 *   整句时成立；右侧放不下、只能串空白区扩框时优先作废（档值压到不获优先）、由距离接手，
 *   且扩展框候选让位到所有相邻 / 隔行之后（没有更近位置时仍兜底，见 [noteSlotOrder]）。
 *
 * 汉字一字一 em，门槛按字数计；字数未知时偏离按 0 计（与 [charDistanceToStart] /
 * [charDistanceToEnd] 的退避同口径），两侧都硬优先，由既有的「同距右优先左」接手
 * （见 [noteSlotOrder]）。左侧资格线 5 字，档值天然落在 0～5；右侧不设资格线。
 */
internal const val NOTE_SIDE_LEFT_MAX_DEV_CHARS: Int = 5

/**
 * 不获优先档的偏离下限（2026-12-22 用户定口）：侧位优先档 = min(偏离字数, 这一值)。
 * 偏离 0 = 硬优先（不论距离排先）；1～5 = 软优先，每偏离一字降一档；≥ 这一值 =
 * 不获优先，与相邻 / 隔行同场按距离比远近。非侧位候选在排序键里恒按这一档参与。
 */
internal const val NOTE_SIDE_NO_PREF_DEV_CHARS: Int = 6

/**
 * 折行惩罚系数（2026-12-22 用户定口）：名次距离里，批注框每多折一行，纵向距离加这一档
 * （k=1：「多折一行 ≈ 多隔一行」）。折进行为在勾股合成**之前**（见 [noteRankDistance]），
 * 不靠舍入后的特例。单行框（lines=1）惩罚为 0。
 *
 * 真机动机：ch=373「就像」折成 4 行、只凭距离排最前，而一行放得下的空位用不上——
 * 读者却要读一坨折了四行的字。k=1 后重框纵向被抬高，让位给行数少的紧凑位置。
 *
 * **所有框都罚**（2026-12-22 用户定口）：不分单区 / 扩展框。代价：原文顺序让位给少折行——
 * 长批注可能被挪去行数少的宽位（即使横向更远），§4.1 的「都放得下按原文顺序分配」
 * 在折行参与时不再严格成立（见 NoteBubblesTest 相应测试）。
 */
internal const val NOTE_WRAP_LINE_PENALTY: Float = 1f

/**
 * 候选的类别（`docs/批注空白区与定位-重构方案.md` §3.1）。
 *
 * 类别只作为**生成规则**的标签（各类别生成什么方向的候选），不再整体参与名次
 * （2026-12-19 用户定口）：**侧位优先档（获优先一侧不论距离排先）→ 其余一律按
 * 勾股距离 [noteRankDistance] 比远近**。「不做跨类翻盘」作废：相邻角位与不获优先的
 * 侧位同隔行一起比远近——框贴着锚行（横向 0，d=0）仍排最前，离得远（≥3 em，d≥2）
 * 就让位给隔行正上 / 正下（d=1）。
 */
internal enum class NoteSlotClass {
    /** 选区所在行带里、横向在选区左 / 右的区。距离按**字数**（横向整 em）。 */
    SIDE,

    /** 隔行数为 0 的区（区所在行 = 选区首行 ± 1，含段间距区）。纵向距离恒为 0。 */
    ADJACENT,

    /** 隔行数 ≥1 的区。纵向距离 = 隔行数；只有正上 / 正下，没有角位。 */
    SKIP_LINE,
}

/**
 * 一条批注落在一个空白区的结果（纯几何，方案 §3）。
 *
 * 只服务**排序**与**落位**：单区竞争（§4.1）只看框矩形与最小间距；引线在后面几步做。
 *
 * @property annotationId 批注 id（竞争与回填用）。
 * @property regionId 来自哪个区（[NoteBlankRegion.id]）。
 * @property regionKind 区的类型（方案 §2：行侧 / 空行 / 段间距）。同为空档、其它名次键
 *   全平时，空行区 / 段间距区优先于行侧区：相邻行带会伸进段间距与空行，若让行侧区靠
 *   区序号赢，批注会被摆到上一行字旁边而不是整段空白里。
 * @property rect 批注框（已按行数定好高、按 1rem 规则定好横向）。
 * @property side 框相对原文的方向。
 * @property charDistance 侧位的字数距离（其他类别为 0）。
 * @property lineDistance 相邻 / 隔行的行数距离（侧位为 0）。
 * @property horizontalEm 横向距离：框与原文隔开的字数换算成整 em（2026-12-17 用户定口，
 *   取整成整数、只比整数；0 = 水平字投影重叠）。侧位直接数字距。
 * @property anchorLine 基线对齐用的正文行下标；`-1` = 该区没有锚定行（空行区 / 段间距区）。
 * @property lines 批注排了几行。
 * @property expanded 跨区扩展框（§3.5：单区放不下整句时，逐个串连续空白区扩出的**一个矩形框**）。
 *   与它相撞的单区候选属于同一片空白区，竞争时合并按 §4.1 一起排。
 */
internal data class NoteSlotCandidate(
    val annotationId: Long,
    val regionId: Int,
    val regionKind: NoteRegionKind = NoteRegionKind.LINE_SIDE,
    val rect: Rect,
    val side: NoteSide,
    val slotClass: NoteSlotClass,
    val charDistance: Int = 0,
    val lineDistance: Int = 0,
    /**
     * 侧位的行优先级：0 = 选区指定的那一行（左侧首行 / 右侧末行），1 = 选区其他行（§3.2）。
     * 先比距离，同距时指定行先取。
     */
    val sideLineRank: Int = 0,
    /**
     * 侧位优先档（2026-12-17 定口；2026-12-22 改软优先档）：档值 = min(偏离字数,
     * [NOTE_SIDE_NO_PREF_DEV_CHARS])。0 = 硬优先（左侧原文贴行首 / 右侧原文贴行末），
     * 不论距离排先；1～5 = 软优先，每偏离一字降一档，仍压过相邻 / 隔行与不获优先的
     * 侧位；≥6 = 不获优先，与相邻 / 隔行同场按距离比远近。非侧位候选本字段无意义
     * （恒为缺省 0），排序键对其恒按不获优先档处理，先后仍由上 / 下、左 / 右键决定。
     * 整行选区同时贴行首 / 行末时两侧都硬优先，由「同距右优先左」取右。右侧硬优先
     * 只在右侧单区放得下整句时成立，只能扩框时作废、档值压到不获优先。
     */
    val sidePrefRank: Int = 0,
    val horizontalEm: Int = 0,
    val anchorLine: Int = -1,
    val lines: Int = 1,
    val expanded: Boolean = false,
) {
    /** 框被区内的竞争挪到 [newRect] 时的候选。 */
    fun at(newRect: Rect): NoteSlotCandidate {
        if (newRect == rect) return this
        return copy(rect = newRect)
    }
}

/** 竖直候选的中间结果：方向 + 框 + 行数；[expanded] = 跨区扩展框（§3.5）。 */
private class VerticalSlot(
    val side: NoteSide,
    val rect: Rect,
    val lines: Int,
    val expanded: Boolean = false,
)

/**
 * 方案 §3.2 的候选排序（2026-12-19 用户定口，取代旧的「类别 → 纵向 → 横向」字典序）：
 *
 * ```
 * 0. 扩展框让位：右侧只能扩框时，右侧扩展框候选压到最后      // 不变
 * 1. 侧位优先档：档值 = min(偏离, 6)——0 硬优先不论距离排先；1～5 软优先每字降一档；
 *    ≥6 不获优先，与相邻 / 隔行同场比远近；非侧位恒按不获优先档      // 2026-12-22 用户定口
 * 2. 名次距离 d = (横向整em / 2.5)² + (隔行数 + 折行惩罚)²（勾股平方和，不开根号、不取整）
 *    —— 相邻 / 侧位 / 隔行同场比远近，类别不再单独占一档；2026-12-22 用户定口（横向 /2 → /2.5、去取整）
 * 3. 其余决胜键照旧：指定行 → 同距上优先下 → 右优先左 → 区类型（空行 / 段间距优先于行侧）
 *    → 单区先于扩展框 → 区序号 → 框顶
 * ```
 *
 * **区类型先于「单区先于扩展框」**（规则，不按批注特判）：空行 / 段间距是整段空白，
 * 优先于伸进同一片空白的行侧区；整段空白单区放不下而向下串区扩框时，仍优先于同名的
 * 行侧单区，否则段间距扩展框永远轮不到。区类型相同时，才按「单区先于扩展框」。
 *
 * **侧位优先档**（2026-12-17 定口；2026-12-22 改软优先档）：只有原文贴行首时左侧、
 * 贴行末时右侧获**硬优先**（档值 0，不论距离排先）；偏离 1～5 字获**软优先**（档值 =
 * 偏离字数，每字降一档，仍压过相邻 / 隔行与不获优先的侧位，不论距离）；偏离 ≥6 字
 * **不获优先**，与相邻 / 隔行同场按 [noteRankDistance] 比远近。整行选区同时贴行首 /
 * 行末，两侧同属硬优先档，再由「同距右优先左」取右。右侧硬优先只在右侧单区放得下
 * 整句时成立，只能扩框时作废、由距离接手（2026-12-17 用户定口修订，见 [noteSlotCandidates]）。
 * **相邻也没有类别优先**（2026-12-19 用户定口，同日推翻早先的「相邻角位次优」）：
 * 相邻角位、不获优先的侧位与隔行同场按 [noteRankDistance] 比远近——角位框贴着锚行
 * 选区生成（横向 0，d=0）时仍排最前；区在选区另一侧、框离得远（横向 ≥3 em，d≥1.44）时
 * 让位给隔行正上 / 正下（横向 0、隔 1 行，d=1）。
 * **扩展框让位**（2026-12-17 用户定口修订 2）：右侧单区放不下、只能扩框时，扩展框候选
 * 排到最后；没有更近位置时扩展框仍然兜底。
 */
internal fun noteSlotOrder(demoteRightExpanded: Boolean = false): Comparator<NoteSlotCandidate> =
    compareBy(
        // 扩展框让位档：右侧只能扩框（右侧单区放不下整句）时，右侧扩展框候选压到最后。
        // 此档为真时右侧候选必然都是扩展框（单区候选存在就不会降档）。
        { if (demoteRightExpanded && it.slotClass == NoteSlotClass.SIDE && it.side == NoteSide.RIGHT) 1 else 0 },
        // 侧位优先档（2026-12-17 定口；2026-12-22 软优先档）：档值 = min(偏离, 6)——
        // 0 硬优先不论距离排先，1～5 软优先每字降一档，6 不获优先；非侧位恒按 6
        // （不获优先）参与，与不获优先的侧位同档、再由名次距离分先后。
        { if (it.slotClass == NoteSlotClass.SIDE) it.sidePrefRank else NOTE_SIDE_NO_PREF_DEV_CHARS },
        // 勾股距离（2026-12-19 用户定口）：见 [noteRankDistance]。相邻 / 侧位 / 隔行
        // 同场比远近，类别不再单独占一档（同日的「相邻角位次优」键已按用户定口去掉）。
        { noteRankDistance(it) },
        // 以下决胜键照旧。
        { it.sideLineRank },
        { if (it.side.isAboveSlot) 0 else 1 },
        { if (it.side.isRightSlot) 0 else 1 },
        // 区类型：空行 / 段间距区是整段空白，优先于伸进同一片空白的行侧区
        // （行侧区顶得更高、区序号更小；不摆在前面就永远用不上段间距）。
        // 这一规则先于「单区先于扩展框」：整段空白单区放不下、要向下串区扩框时，
        // 仍优先于同名的行侧单区；区类型相同时才比单区 / 扩展框。
        { if (it.regionKind == NoteRegionKind.LINE_SIDE) 1 else 0 },
        // 同一区类型内，单区候选排在跨区扩展框之前（§3.5：扩展是放不下时的退路）。
        { if (it.expanded) 1 else 0 },
        { it.regionId },
        { it.rect.top },
    )

/**
 * 名次距离（2026-12-22 用户定口修订）：横向整 em **除以 2.5**、纵向 = **隔行数 + 折行惩罚**，
 * 按勾股定理合成**平方和**——不开根号、不取整，直接比浮点。
 *
 * 为什么可以不开根号：√ 在非负数上严格单调，比 a²+b² 与比 √(a²+b²) 排出完全相同的先后，
 * 名次只取平方和即可；省掉开根号也省掉了取整那一步（见下）。
 *
 * 为什么不再取整（2026-12-22 用户定口，推翻 2026-12-19 的「0.5 进位」）：取整会把远近不同的
 * 候选压进同一整数档、再交给区序号这类纯编号决胜（真机 ch=373：「去总结。」右侧隔 1 行与锚点
 * 正上方隔 4 行都被进位成 d=4，最后靠区序号 3 < 8 让正上方赢，批注被推离锚点）。直接比平方和
 * 让距离自己分高下，区序号只在真正等距时兜底。
 *
 * - 横向除以 2.5（2026-12-22 用户定口，由 /2 调大横向优先级）：横向差权重更轻，同一行旁
 *   错开几个字更不容易被隔行的位置反超；隔行要多画一截引线、还要读者自己顺着找。
 * - **折行惩罚**（2026-12-22 用户定口，所有框都罚）：纵向 = 隔行数 + (折行数 − 1) ×
 *   [NOTE_WRAP_LINE_PENALTY]（k=1：多折一行 ≈ 多隔一行），折进合成之前。
 *   折行本身不进排序键——它只通过这里影响远近；单行框惩罚为 0。
 */
internal fun noteRankDistance(c: NoteSlotCandidate): Float {
    val dx = c.horizontalEm / 2.5f
    val dy = c.lineDistance + (c.lines - 1) * NOTE_WRAP_LINE_PENALTY
    return dx * dx + dy * dy
}

/**
 * 把一条批注的所有候选位置按名次排好（方案 §3.1～§3.3）。
 *
 * 候选只收**整句能在一个矩形框内折下放下的**位置：单区放不下时，逐个串连续空白区
 * 向外扩出**一个矩形框**（§3.5，2026-12-17 用户定口；顶满版心的行切断连续性、
 * 仅页边距可扩展时不扩展），扩出来仍放不下、或整页都没有放得下的位置时不生成候选
 * （折叠成小图标，§3.6）。
 * 1rem 规则在这里落地（留白从空白区的可见边界量起，透明框按可见字缘折算）：
 *
 * - 侧位：`note.right ≤ 区右缘 − 1rem` / `note.left ≥ 区左缘 + 1rem`；1rem 放不下整句时
 *   退到最小留白 `NOTE_MIN_MARGIN_PX`，仍优先用本行同侧空白。2026-12-26 用户定口：
 *   单行选区的行左 / 行右批注，原文不贴这一侧行首 / 行末时不用 1rem（那只给贴行首 /
 *   行末的原文留），直接用最小留白；串区扩出的框同样照这条；
 * - 相邻：右上 / 右下 `note.left ≥ max(区左缘, 锚行选区左缘) + 1rem`，
 *   左上 / 左下 `note.right ≤ min(区右缘, 锚行选区右缘) − 1rem`；
 * - 正上 / 正下只在原文贴行首 / 行末、错不开 1rem 时生成；
 * - 隔行只有上 / 下，横向压住**锚行**的选中部分（`note.left` = 锚行选区左缘，再夹进区里）；
 * - 锚行 = 离区最近的那一行：上方用**首行**、下方用**末行**——距离与横向对齐都按它量
 *   （2026-12-16 用户定口），同距时再按上优先比较。
 *
 * 远侧墨迹空隙（2026-12-22 用户定口）：批注有底色 / 边框时，远侧（非出线侧）与它遇到的
 * 墨迹之间留 0.5em（[NoteMetrics.farInkGap]）——侧位的远侧是区的另一条边、四角是非出线侧、
 * 正上 / 正下左右两侧都算；空间不足时这个空隙压向 0（收窄放不下就退回原宽）。透明框
 * （底色 / 边框都关）不留；区的开放边（页边距）没有墨迹，也不留。近侧（出线侧）仍 1rem。
 *
 * 侧位资格与优先档（2026-12-17 定口；2026-12-22 软优先档）：原文首字距行首不超过 5 个
 * 汉字宽度才使用左侧，超过就不用左侧；档值 = min(偏离, 6)——偏离 0（贴行首 / 贴行末）
 * 硬优先、不论距离排先，1～5 软优先每字降一档（仍压过相邻 / 隔行），≥6 不获优先、
 * 与相邻 / 隔行同场比远近；整行选区两侧同属硬优先档，由「同距右优先左」取右。
 * 不满足优先条件仍照常生成。
 * 右侧硬优先只在右侧单区放得下整句时成立（2026-12-17 用户定口修订）：右侧放不下、
 * 只能串其他空白区扩框（§3.5）时，右侧优先作废、档值压到不获优先，由横向距离接手次序；
 * 且扩展框让位——排到所有相邻 / 隔行候选之后，没有更近位置时扩展框仍兜底（修订 2）。
 *
 * 纵向按基线对齐（§3.4）：侧位与下方用**首行**基线，上方用**末行**基线；
 * 空行区 / 段间距区 / 页边距带没有锚定行，用推算行基线（区靠选区一侧的邻行按正文行距
 * 向外推一个行盒高，2026-12-25 用户定口，见 [verticalBaselineOf]），够不着时贴原文一侧区边。
 *
 * @param ink 这条批注在本页的墨迹（[NoteInk.charStart] / [charEnd] 缺省时字数距离按 0）。
 * @param lines 本页正文行（要含空行：`pageTextLines(includeBlankLines = true)`）。
 * @param metrics 旁注像素度量。
 * @param contentLeft / @param contentRight 版心左右缘：扩展框判「顶满版心的行」用
 *   （§3.5：顶满的行切断空白连续性，链停在那里）。
 * @param bounds 行带边界（[blankBounds]）：扩展框的左 / 右竖直边与它重合才是开放边
 *   （界外只有页边距、没有墨迹），才不留远侧墨迹空隙（2026-12-22 用户定口，§3.5 同口径）。
 *   不传时扩展框按开放边处理（不留空隙，与手工构造区的旧测试同行为）。
 */
internal fun noteSlotCandidates(
    ink: NoteInk,
    lines: List<NoteTextLine>,
    regions: List<NoteBlankRegion>,
    metrics: NoteMetrics,
    sizer: NoteTextSizer = EstimatedNoteTextSizer,
    contentLeft: Float = 0f,
    contentRight: Float = Float.POSITIVE_INFINITY,
    bounds: Rect? = null,
): List<NoteSlotCandidate> {
    if (ink.rects.isEmpty() || lines.isEmpty() || regions.isEmpty()) return emptyList()
    val x1 = ink.rects.minOf { it.left }
    val x2 = ink.rects.maxOf { it.right }
    val selLines = lines.indices.filter { i ->
        val l = lines[i].rect
        ink.rects.any { it.center.y >= l.top && it.center.y <= l.bottom }
    }
    if (selLines.isEmpty()) return emptyList()
    val first = selLines.first()
    val last = selLines.last()
    val gap = metrics.nearGapX
    val out = ArrayList<NoteSlotCandidate>(regions.size * 2)

    // ── 右侧硬优先只在右侧单区放得下整句时成立（2026-12-17 用户定口修订）：
    //    右侧放不下、只能串其他空白区扩框（§3.5）时，右侧优先作废（档值压到不获优先）、
    //    由距离接手次序；左侧档值不受影响。落在函数末尾（候选都生成后）按实际结果降档。

    // ── 侧位资格与优先档（2026-12-17 定口；2026-12-22 软优先档）：原文首字距行首超过
    // 5 个汉字宽度就不用左侧；档值 = min(偏离, 6)——偏离 0（贴行首 / 贴行末）硬优先、
    // 不论距离排先，1～5 软优先每字降一档（仍压过相邻 / 隔行），≥6 不获优先、与相邻 /
    // 隔行同场比远近。整行选区两侧同属硬优先档，由同距右优先左取右。
    // 字数未知时偏离按 0 计（与字数距离的退避同口径），两侧硬优先。
    val leftDeviation = charDistanceToStart(ink.charStart, lines[first])
    val rightDeviation = charDistanceToEnd(ink.charEnd, lines[last])
    val leftAllowed = leftDeviation <= NOTE_SIDE_LEFT_MAX_DEV_CHARS
    val leftPrefRank = min(leftDeviation, NOTE_SIDE_NO_PREF_DEV_CHARS)
    val rightPrefRank = min(rightDeviation, NOTE_SIDE_NO_PREF_DEV_CHARS)

    // ── 侧位：所有选区行都看；左侧首行、右侧末行作为指定的那一行（§3.2），
    // 先比字数距离，同距时指定行先取。
    val designated = mapOf(NoteSide.LEFT to first, NoteSide.RIGHT to last)
    fun addSide(lineIndex: Int, side: NoteSide) {
        val line = lines[lineIndex]
        // 区缘排除检查按**字墨迹**量——与切区的尺子同源（行盒收到首末字墨迹，
        // 见 trimTextLineInkX）。布点墨迹 rects 是 advance 盒：行首字的左侧承、
        // 行末的全角标点会让 advance 盒比墨迹宽出一截；拿它量按墨迹切出来的区缘，
        // 会误判成「区咬进选区」，把本行侧位候选整行掐掉（真机「力大出奇迹」：
        // 选区占满整行，「力」advance 盒左缘比墨迹左 1px、「！」advance 盒右缘比
        // 墨迹右 31px，本行左右区都没进候选链，批注落到上一行角位）。
        // arrowRects 是逐字墨迹；缺省时退回布点墨迹（旧口径）。
        val rects = inkOnLine(ink.arrowRects.ifEmpty { ink.rects }, line) ?: return
        val inkLeft = rects.minOf { it.left }
        val inkRight = rects.maxOf { it.right }
        // 本条划线标注在这一行的落墨带（[NoteInk.underlineRects]）铺到字的 advance 盒；
        // 末字是「。」等窄墨迹标点时，带边比字墨迹宽出半格。侧位 1rem 从读者看得见的
        // 带边量起，否则框会贴住带边，引线横段只剩几像素（真机 id=335：字墨迹 415.4、
        // 带边 446.3，按字墨迹量通道只剩 10.8px）。高亮带已作为障碍切进空白区，只有
        // 不带高亮带的划线标注要在这里补量；带只在伸进本侧空白时参与取边。
        val bandRects = inkOnLine(ink.underlineRects, line)
        val visibleLeft = if (bandRects != null) minOf(inkLeft, bandRects.minOf { it.left }) else inkLeft
        val visibleRight = if (bandRects != null) maxOf(inkRight, bandRects.maxOf { it.right }) else inkRight
        val rank = if (designated.getValue(side) == lineIndex) 0 else 1
        val prefRank = if (side == NoteSide.LEFT) leftPrefRank else rightPrefRank
        // 2026-12-26 用户定口：单行选区的行左 / 行右批注，原文不贴这一侧的行首 / 行末时，
        // 不用 1rem 留白——1rem 是给贴行首 / 行末的原文留的。这类侧位改用最小留白。
        // 字数未知仍按贴行首 / 行末处理（旧退避）。
        val deviation = if (side == NoteSide.LEFT) {
            charDistanceToStart(ink.charStart, line)
        } else {
            charDistanceToEnd(ink.charEnd, line)
        }
        val reserveGap = selLines.size != 1 || deviation == 0
        val sideGap = if (reserveGap) gap else NOTE_MIN_MARGIN_PX
        for (region in regions) {
            if (region.kind != NoteRegionKind.LINE_SIDE || region.lineIndex != lineIndex) continue
            val area = region.rect
            if (side == NoteSide.LEFT) {
                if (area.right > inkLeft + NOTE_GEOM_EPS) continue
                // 左侧：框右缘 = 区右缘 − 留白（§3.3）。留白从区的可见边界量起：
                // 区内边界就是字墨迹 / 高亮 / 其他障碍的边；不让框贴到区边，把引线留白挤没。
                // 本条的落墨带比字墨迹更靠外时，以带边为准（与右侧同口径）。
                fun tryLeft(gapPx: Float): List<NoteSlotCandidate> {
                    val edge = minOf(area.right, visibleLeft) - gapPx
                    if (edge - area.left <= 1f) return emptyList()
                    val slots = ArrayList<NoteSlotCandidate>(2)
                    addSideRegionSlots(
                        slots, region, ink, regions, lines, metrics, sizer,
                        lineIndex = lineIndex, line = line, side = NoteSide.LEFT,
                        edge = edge, maxW = edge - area.left, lineRank = rank,
                        sidePrefRank = prefRank, reserveGap = reserveGap,
                        contentLeft = contentLeft, contentRight = contentRight,
                        bounds = bounds,
                    )
                    return slots
                }
                // 首选留白放不下整句时，才退到最小留白（沿用旧口径：空间不足先压近侧），
                // 否则窄缩进旁边的同侧空白会被漏掉、批注反而跑到远处。
                // 单区候选优先于扩展框（与旧口径同：真单区格先于跨区退路）。
                val preferred = tryLeft(sideGap)
                val chosen = if (preferred.any { !it.expanded }) {
                    preferred
                } else {
                    val tight = tryLeft(NOTE_MIN_MARGIN_PX)
                    if (tight.any { !it.expanded }) tight else preferred.ifEmpty { tight }
                }
                out += chosen
            } else {
                if (area.left < inkRight - NOTE_GEOM_EPS) continue
                // 右侧：框左缘 = 区左缘 + 留白（§3.3），同理从区的可见边界量起；本条落墨带
                // 比字墨迹更靠外时，以带边为准（行末标点的 advance 空白不能把通道吃掉）。
                fun tryRight(gapPx: Float): List<NoteSlotCandidate> {
                    val edge = maxOf(area.left, visibleRight) + gapPx
                    if (area.right - edge <= 1f) return emptyList()
                    val slots = ArrayList<NoteSlotCandidate>(2)
                    addSideRegionSlots(
                        slots, region, ink, regions, lines, metrics, sizer,
                        lineIndex = lineIndex, line = line, side = NoteSide.RIGHT,
                        edge = edge, maxW = area.right - edge, lineRank = rank,
                        sidePrefRank = prefRank, reserveGap = reserveGap,
                        contentLeft = contentLeft, contentRight = contentRight,
                        bounds = bounds,
                    )
                    return slots
                }
                val preferred = tryRight(sideGap)
                val chosen = if (preferred.any { !it.expanded }) {
                    preferred
                } else {
                    val tight = tryRight(NOTE_MIN_MARGIN_PX)
                    if (tight.any { !it.expanded }) tight else preferred.ifEmpty { tight }
                }
                out += chosen
            }
        }
    }
    // 左侧资格门槛（2026-12-17 用户定口）：原文首字距行首超过 5 个汉字宽度就不用左侧；
    // 右侧不设门槛，不满足优先条件也照常生成（只是名次上不排先）。
    if (leftAllowed) {
        for (i in selLines) addSide(i, NoteSide.LEFT)
    }
    for (i in selLines) addSide(i, NoteSide.RIGHT)

    // ── 相邻 / 隔行：区在选区上方还是下方、隔几行。
    // 跨行选区的纵向距离数**隔行数**（2026-12-17 用户定口，整数）：两个方向都以**首行**
    // 为同一把尺——区的有效行与首行之间夹着几行正文，夹在中间的选区行也算；不隔行 = 0
    // （相邻）、隔一行 = 1（隔行）。取代 2026-12-16 的「上方距首行、下方距末行」（它把
    // 选区行自己也量进去，同隔一行的上、下会显得不等距）。横向对齐同样只认锚行
    // 的选中墨迹：上方压首行、下方压末行（首行锚点靠右、末行锚点靠左），不再用整段并集。
    val aboveSpan = inkSpanOn(ink, lines, first) ?: (x1 to x2)
    val belowSpan = inkSpanOn(ink, lines, last) ?: (x1 to x2)
    for (region in regions) {
        val area = region.rect
        if (region.kind == NoteRegionKind.LINE_SIDE &&
            region.lineIndex in first..last
        ) {
            continue // 与选区同一行的区已经在侧位里处理
        }
        // 段间距区坐在 lineIndex 行**下方**、lineIndex+1 行上方；有效行按 lineIndex+1 与行带同尺。
        // 页边距带同尺（2026-12-23 用户定口，与其他空白区处理方式相同）：上带 lineIndex=-1
        // 坐在首行上方（有效行 0），下带 lineIndex=末行坐在末行下方。
        val isGap = region.kind == NoteRegionKind.PARAGRAPH_GAP ||
            region.kind == NoteRegionKind.PAGE_MARGIN
        val eff = if (isGap) region.lineIndex + 1 else region.lineIndex
        // 上方：行带区坐在 eff 行上，eff 与 first 之间的行才是夹住的（first − eff − 1）；
        // 段间距区坐在 eff 行**上方**，eff 行本身就算夹在中间（first − eff；eff == first 时
        // 正好贴首行上方 = 相邻，值也是 0）。
        val aboveSkipped: Int? = when {
            isGap && eff <= first -> first - eff
            eff < first -> first - eff - 1
            else -> null
        }
        // 下方：区坐在 eff 行上方（行带）或 eff−1 行下方（段间距），夹住的行都是
        // first+1 .. eff−1，与区类型无关。
        val belowSkipped: Int? = if (eff > first) eff - first - 1 else null
        if (aboveSkipped != null) {
            addVertical(
                out, region, ink, lines, regions, metrics, sizer, aboveSpan,
                distance = aboveSkipped, isAbove = true, first = first, last = last,
                contentLeft = contentLeft, contentRight = contentRight,
                bounds = bounds,
            )
        }
        if (belowSkipped != null) {
            addVertical(
                out, region, ink, lines, regions, metrics, sizer, belowSpan,
                distance = belowSkipped, isAbove = false, first = first, last = last,
                contentLeft = contentLeft, contentRight = contentRight,
                bounds = bounds,
            )
        }
    }

    // 右侧优先降档（2026-12-17 用户定口修订）：右侧一条**单区**候选都没有（整句放不下、
    // 只剩跨区扩展框，或右侧根本没有位置）时，右侧优先作废——右侧候选档值压到
    // [NOTE_SIDE_NO_PREF_DEV_CHARS]（不获优先档）参与排序，横向距离接手；左侧档值不变。
    // 修订 2（同日）：此时右侧候选还**让位**——排到所有相邻 / 隔行候选之后
    // （noteSlotOrder 的降档键），没有更近位置时扩展框仍兜底。
    val rightSingleFits = out.any {
        it.slotClass == NoteSlotClass.SIDE && it.side == NoteSide.RIGHT && !it.expanded
    }
    val ordered = if (rightSingleFits) {
        out
    } else {
        out.map { c ->
            if (c.slotClass == NoteSlotClass.SIDE && c.side == NoteSide.RIGHT) {
                c.copy(sidePrefRank = NOTE_SIDE_NO_PREF_DEV_CHARS)
            } else {
                c
            }
        }
    }
    return ordered
        .sortedWith(noteSlotOrder(demoteRightExpanded = !rightSingleFits))
        .take(NOTE_SLOT_MAX_CANDIDATES)
}

private fun slot(
    region: NoteBlankRegion,
    annotationId: Long,
    side: NoteSide,
    slotClass: NoteSlotClass,
    rect: Rect,
    charDistance: Int = 0,
    lineDistance: Int = 0,
    anchorLine: Int = -1,
    boxLines: Int,
    sideLineRank: Int = 0,
    sidePrefRank: Int = 0,
    horizontalEm: Int,
    expanded: Boolean = false,
): NoteSlotCandidate {
    return NoteSlotCandidate(
        annotationId = annotationId,
        regionId = region.id,
        regionKind = region.kind,
        rect = rect,
        side = side,
        slotClass = slotClass,
        charDistance = charDistance,
        lineDistance = lineDistance,
        sideLineRank = sideLineRank,
        sidePrefRank = sidePrefRank,
        horizontalEm = horizontalEm,
        anchorLine = anchorLine,
        lines = boxLines,
        expanded = expanded,
    )
}

/**
 * 整句折进 [maxW] × [maxH]，保住远侧墨迹空隙（2026-12-22 用户定口）。
 *
 * [farInset] > 0（有底色 / 边框，且区的远侧边是墨迹缘）时，先按 [maxW] − [farInset] 折；
 * 收窄后仍放不下（空间不足）退回原宽——空隙缩小、直到 0。[farInset] = 0（透明框，
 * 或远侧是开放边没有墨迹）时与原宽一次拟合等价。
 */
internal fun fitWithFarGap(
    text: String,
    metrics: NoteMetrics,
    maxW: Float,
    maxH: Float,
    sizer: NoteTextSizer,
    farInset: Float,
): NoteBoxSize {
    if (farInset > 0f && maxW - farInset > 1f) {
        val clamped = noteBoxFit(text, metrics, maxW - farInset, maxH, sizer, completeOnly = true)
        if (clamped.complete) return clamped
    }
    return noteBoxFit(text, metrics, maxW, maxH, sizer, completeOnly = true)
}

/** 单条批注候选链的截断上限：按排序规则取够用的前若干格，远处的单行让位给更近的折行。 */
internal const val NOTE_SLOT_MAX_CANDIDATES: Int = 24

/** 一条批注在某个位置要生成的宽度档：首档是原宽度，之后是按自然宽 / 2、/ 3… 收窄的折行档。 */
private data class NoteWrapCap(val maxWidth: Float, val wrapped: Boolean)

/**
 * 某个位置的折行候选宽度档（2026-12-29 用户定口）：
 *
 * - 先给原宽度（单行最优；单区放不下时沿用原口径按可用宽折行）；
 * - 只有**单行在本位置放得下**的位置，才继续按自然宽 / 2、/ 3… 派生收窄的折行档——
 *   单行用过的候选位置，折行也能作为候选；
 * - 收窄到该宽度连「无限高」都放不下整句（受「行数不超过每行字数」约束）就停，
 *   不再往更窄处叠。
 */
private fun noteWrapCaps(
    text: String,
    metrics: NoteMetrics,
    sizer: NoteTextSizer,
    baseMaxW: Float,
): List<NoteWrapCap> {
    val first = NoteWrapCap(baseMaxW, wrapped = false)
    val content = text.trim()
    if (content.isEmpty() || baseMaxW <= 1f) return listOf(first)
    val natural = sizer.naturalWidth(content, metrics.em)
    val padTotal = metrics.padX + metrics.rightPadFor(text)
    if (natural <= 0f || natural + padTotal > baseMaxW + NOTE_GEOM_EPS) return listOf(first)
    val tall = metrics.lineH * (content.length + 2) + 1f
    val out = ArrayList<NoteWrapCap>(4)
    out += first
    var k = 2
    var lastWrappedLines = 0
    while (k <= content.length) {
        val inner = natural / k
        val cap = inner + padTotal
        if (cap - padTotal <= 1f) break
        val probe = noteBoxFit(content, metrics, cap, tall, sizer, completeOnly = true)
        if (!probe.complete) break
        // 折行时框宽会收到「同样行数的最小宽度」：步进到同一个行数档的中间 k 值会给出
        // 完全相同的框，只留行数第一次变化的那一档。
        if (probe.lines != lastWrappedLines) {
            out += NoteWrapCap(cap, wrapped = true)
            lastWrappedLines = probe.lines
        }
        k++
    }
    return out
}

/**
 * 扩展框（§3.5 串出来的矩形）的左 / 右远侧墨迹空隙（2026-12-22 用户定口，与单区同口径）：
 * 框边与行带边界 [bounds] 重合 ⟺ 开放边（界外只有页边距、没有墨迹），不留空隙；
 * 否则那条边是障碍墨迹（字 / 实体）的缘，有底色 / 边框时留 [NoteMetrics.farInkGap]。
 * 框的竖直边等于链上某个区的竖直边（[expandNoteRegionFrame] 横向取交集），所以与行带边界
 * 比一次就够，不必再按行逐段量。[bounds] 缺省（不传）时按开放边处理：不留空隙。
 */
internal fun expandedFarInsets(
    frame: Rect,
    bounds: Rect?,
    metrics: NoteMetrics,
): Pair<Float, Float> {
    if (bounds == null) return 0f to 0f
    val left = if (abs(frame.left - bounds.left) <= NOTE_GEOM_EPS) 0f else metrics.farInkGap
    val right = if (abs(frame.right - bounds.right) <= NOTE_GEOM_EPS) 0f else metrics.farInkGap
    return left to right
}

/**
 * 侧位的一段：整句能在单区折下放下的就出候选；放不下就逐个串连续空白区
 * 向外扩出**一个矩形框**（§3.5，2026-12-17 用户定口；顶满版心的行切断连续性、
 * 仅页边距可扩展时不扩展）。侧位向下扩；扩展也放不下就不出候选（整页都没有
 * 放得下的位置时折叠成小图标，§3.6）。
 *
 * @param edge 框贴住字的那条边：左侧是框右缘，右侧是框左缘。
 * @param maxW 这一侧框可用的最大宽度。
 * @param sidePrefRank 侧位优先档（0 = 这一侧获得优先，见 [NoteSlotCandidate.sidePrefRank]）。
 * @param reserveGap 侧位留白是否用 1rem（2026-12-26 用户定口：单行选区、原文不贴这一侧
 *   行首 / 行末时只用最小留白；单区与串出的扩展框同走这条，角位与正上 / 正下不受影响）。
 */
private fun addSideRegionSlots(
    out: MutableList<NoteSlotCandidate>,
    region: NoteBlankRegion,
    ink: NoteInk,
    regions: List<NoteBlankRegion>,
    lines: List<NoteTextLine>,
    metrics: NoteMetrics,
    sizer: NoteTextSizer,
    lineIndex: Int,
    line: NoteTextLine,
    side: NoteSide,
    edge: Float,
    maxW: Float,
    lineRank: Int = 0,
    sidePrefRank: Int = 0,
    reserveGap: Boolean = true,
    contentLeft: Float = 0f,
    contentRight: Float = Float.POSITIVE_INFINITY,
    bounds: Rect? = null,
) {
    val area = region.rect
    val charDistance = if (side == NoteSide.LEFT) {
        charDistanceToStart(ink.charStart, line)
    } else {
        charDistanceToEnd(ink.charEnd, line)
    }
    // 2026-12-22 用户定口：有底色 / 边框时，远侧（非出线侧）与遇到的墨迹留 0.5em，
    // 空间不足压向 0（[fitWithFarGap] 内兜底）。侧位的远侧是区的另一条边：左侧是区左缘、
    // 右侧是区右缘；开放边（页边距）没有墨迹，不留。近侧（出线侧）仍按 1rem，不受这条影响。
    val farInset = if (
        (side == NoteSide.LEFT && !region.openLeft) || (side == NoteSide.RIGHT && !region.openRight)
    ) {
        metrics.farInkGap
    } else {
        0f
    }
    val generated = ArrayList<NoteSlotCandidate>(4)
    for (cap in noteWrapCaps(ink.text, metrics, sizer, maxW)) {
        val fitW = if (cap.wrapped) min(maxW, cap.maxWidth) else maxW
        val widthCap = if (cap.wrapped) fitW else null
        val box = fitWithFarGap(ink.text, metrics, fitW, area.height, sizer, farInset)
        if (box.complete) {
            val top = verticalTop(area, line.baseline, box.lines, box.height, false, metrics)
            val rect = if (side == NoteSide.LEFT) {
                Rect(edge - box.width, top, edge, top + box.height)
            } else {
                Rect(edge, top, edge + box.width, top + box.height)
            }
            // 不贴行首 / 行末的单行选区不用 1rem 留白（2026-12-26 用户定口）：框只让出最小留白。
            generated += slot(
                region, ink.annotationId, side, NoteSlotClass.SIDE, rect,
                charDistance = charDistance,
                anchorLine = lineIndex,
                boxLines = box.lines,
                sideLineRank = lineRank,
                sidePrefRank = sidePrefRank,
                // 侧位的距离就在横向：隔开的字数即整 em（汉字一字一 em）。
                horizontalEm = charDistance,
            )
            continue
        }
        // 单区放不下整句：串连续空白区扩一个矩形框（侧位向下扩，§3.5）。
        val frame = expandNoteRegionFrame(
            ink = ink,
            regions = regions,
            lines = lines,
            start = region,
            down = true,
            x1 = ink.rects.minOf { it.left },
            x2 = ink.rects.maxOf { it.right },
            contentLeft = contentLeft,
            contentRight = contentRight,
            metrics = metrics,
            sizer = sizer,
            anchorBaseline = line.baseline,
            maxFitWidth = widthCap,
        ) ?: continue
        // 候选框 = 扩展框内整句折行放下的实际矩形（留白按 [reserveGap]、按锚定行基线）；
        // 竞争、引线与热区都按这个框算，不按串出来的空框。
        // 远侧墨迹空隙与单区同口径（2026-12-22 用户定口）：框边与行带边界不重合的一侧是
        // 墨迹缘，有底色 / 边框时留 0.5em，收窄折行放不下退回原宽、压向 0。
        val (frameLeftInset, frameRightInset) = expandedFarInsets(frame, bounds, metrics)
        val geo = expandedSlot(
            frame, ink, side, anchorBaseline = line.baseline,
            anchorLeft = null, metrics = metrics, sizer = sizer,
            leftInset = frameLeftInset, rightInset = frameRightInset,
            reserveGap = reserveGap,
            maxBoxWidth = widthCap,
        ) ?: continue
        generated += slot(
            region, ink.annotationId, side, NoteSlotClass.SIDE, geo.rect,
            charDistance = charDistance,
            anchorLine = lineIndex,
            boxLines = geo.lines,
            sideLineRank = lineRank,
            sidePrefRank = sidePrefRank,
            horizontalEm = charDistance,
            expanded = true,
        )
    }
    out += generated.distinctBy { Triple(it.side, it.lines to it.expanded, it.rect) }
}

/**
 * 角位方向按**框侧 1rem 留白带压不压得住原文**判，不按生成它的槽位（2026-12-17 用户定口，
 * 取代 12-16 的「突出 ≥1em」判据）：
 * 批注左侧那 1rem 留白带能够与原文在 x 轴上形成交叠 → 右上 / 右下
 * （引线从框的左边横出去）；左侧留白带交叠不了、右侧那 1rem 能与原文形成
 * x 轴交叠 → 左上 / 左下（引线从框的右边横出去）；**两侧留白带都能交叠时按右上 / 右下记**
 * （12-16「两侧都突出按左记」作废；真机「拉动弹簧、扭动弹簧、破坏弹簧」的短框两侧
 * 都错得开，旧判据永远出不了右下，新口径按 1rem 引线留白交叠定名）。
 * 原文这里指**锚行**（上方 = 首行 / 下方 = 末行）的选中墨迹，与槽位生成同一把尺子
 * （横向 1rem 用 [NoteMetrics.nearGapX]，量到看得见的那条边）。
 * **两侧留白带都交叠不了、且框横向把选区整个罩住**（左缘在选区左缘之左、右缘在选区右缘之右）：
 * 引线只能竖直出去、两侧都画不出 L——这其实就是正上 / 正下，返回 `null` 让调用方丢掉它
 * （正上 / 正下只用于隔行，相邻位置一律不用，规则第 13 条）。
 * 旧代码在这里走退化判据硬记成左上 / 右上，相邻档于是凭空多出一个正上候选——
 * 2026-12-22 真机 ch=373「真正」：框压在选区正上方、框底离原文 0.9px，引线只剩 1px 画不出箭头。
 * 框整体在选区一侧、只是离得远（留白带够不到原文）不在此列：那仍是角位，沿用旧判据定名。
 */
private fun cornerSideOf(
    rect: Rect,
    x1: Float,
    x2: Float,
    gap: Float,
    isAbove: Boolean,
): NoteSide? {
    // 框左 / 右侧那 1rem 留白带与锚行选中墨迹的 x 轴交叠宽度。
    val leftOverlaps = min(rect.left, x2) - max(rect.left - gap, x1) > NOTE_GEOM_EPS
    val rightOverlaps = min(rect.right + gap, x2) - max(rect.right, x1) > NOTE_GEOM_EPS
    val straddles = rect.left <= x1 + NOTE_GEOM_EPS && rect.right >= x2 - NOTE_GEOM_EPS
    if (!leftOverlaps && !rightOverlaps && straddles) return null
    val isLeft = if (leftOverlaps || rightOverlaps) {
        !leftOverlaps
    } else {
        rect.right <= x2 - gap + NOTE_GEOM_EPS
    }
    return if (isLeft) {
        if (isAbove) NoteSide.ABOVE_LEFT else NoteSide.BELOW_LEFT
    } else {
        if (isAbove) NoteSide.ABOVE_RIGHT else NoteSide.BELOW_RIGHT
    }
}

/**
 * 竖直方向（上 / 下）的候选：先按四个斜角生成，错不开 1rem 时才退成正上 / 正下；隔行只有正上 / 正下。
 * 整句放不进一个区时，逐个串连续空白区向外扩出**一个矩形框**（§3.5，2026-12-17 用户定口：
 * 方向远离原文——正下 / 下角位向下、正上 / 上角位向上；顶满版心的行切断连续性）。
 * 扩展也排不完就不生成这个候选（整页都没有放得下的位置时折叠成小图标，§3.6）。
 *
 * @param span **锚行**（上方 = 首行 / 下方 = 末行）的选中墨迹范围（左、右）：角位的 1rem 错开、
 *   横向对齐与重叠名次都按它量，不按整段选区的并集（2026-12-16 用户定口：批注要与
 *   锚点行最大程度重叠——首行锚点靠右、末行锚点靠左）。
 */
private fun addVertical(
    out: MutableList<NoteSlotCandidate>,
    region: NoteBlankRegion,
    ink: NoteInk,
    lines: List<NoteTextLine>,
    regions: List<NoteBlankRegion>,
    metrics: NoteMetrics,
    sizer: NoteTextSizer,
    span: Pair<Float, Float>,
    distance: Int,
    isAbove: Boolean,
    first: Int,
    last: Int,
    contentLeft: Float = 0f,
    contentRight: Float = Float.POSITIVE_INFINITY,
    bounds: Rect? = null,
) {
    val (ax1, ax2) = span
    val area = region.rect
    val gap = metrics.nearGapX
    val em = metrics.em
    // 档位按隔行数（2026-12-17 用户定口）：0 = 相邻（角位），≥1 = 隔行（只有正上 / 正下）。
    val slotClass = if (distance == 0) NoteSlotClass.ADJACENT else NoteSlotClass.SKIP_LINE
    val maxH = area.height
    val anchorBaseline = verticalBaselineOf(region, lines, first, last, isAbove)
    val estimated = anchorLineOf(region, lines) < 0
    val anchorLine = anchorLineOf(region, lines)
    val outputSlots = ArrayList<VerticalSlot>(4)

    fun expandForCap(down: Boolean, cap: NoteWrapCap?): Rect? = expandNoteRegionFrame(
        ink = ink,
        regions = regions,
        lines = lines,
        start = region,
        down = down,
        x1 = ink.rects.minOf { it.left },
        x2 = ink.rects.maxOf { it.right },
        contentLeft = contentLeft,
        contentRight = contentRight,
        metrics = metrics,
        sizer = sizer,
        anchorBaseline = anchorBaseline,
        isAbove = isAbove,
        maxFitWidth = if (cap?.wrapped == true) cap.maxWidth else null,
    )

    fun expandedSlotsFor(
        frame: Rect,
        maxBoxWidth: Float?,
        singleSlotsReady: Boolean,
    ): List<VerticalSlot> {
        // 远侧墨迹空隙与单区同口径（2026-12-22 用户定口）：见 [expandedFarInsets]。
        val (frameLeftInset, frameRightInset) = expandedFarInsets(frame, bounds, metrics)
        val result = ArrayList<VerticalSlot>(if (slotClass == NoteSlotClass.ADJACENT) 2 else 1)
        if (slotClass == NoteSlotClass.ADJACENT) {
            // 有锚定行的区（行侧区）保留 2026-12-22 的空框判据：扩出的空框横跨选区且
            // 两侧留白都够不到原文时，它其实是正上 / 正下，相邻档不生成（真机「真正」）。
            // 无锚定行的区（段间距 / 空行 / 页边距带）按**实际放下的框**判侧：空框横跨
            // 选区不等于实框罩住选区（实框按选区缘留 1rem 后落在选区一侧）。
            val frameSide = if (anchorLine >= 0) {
                cornerSideOf(frame, ax1, ax2, gap, isAbove)
            } else {
                null
            }
            val sides = if (frameSide != null) {
                listOf(frameSide)
            } else if (frameSide == null && anchorLine >= 0) {
                emptyList()
            } else if (isAbove) {
                listOf(NoteSide.ABOVE_RIGHT, NoteSide.ABOVE_LEFT)
            } else {
                listOf(NoteSide.BELOW_RIGHT, NoteSide.BELOW_LEFT)
            }
            // 单区放不下、串区框横向与锚行选中墨迹重叠：框已伸进隔行那条行带，
            // 引线竖直出去，只生成正上 / 正下（角位只在相邻空白区生成，§3.1；
            // 隔行只有上下）。正上 / 正下不留横向 1rem，框宽按整框宽折行
            // （右边距并入计算）。单区已放得下、只为基线对齐扩框时仍走角位。
            // 竖直放不下时退回角位（下面原逻辑）。
            if (!singleSlotsReady && frame.left < ax2 && frame.right > ax1 &&
                cornerSideOf(frame, ax1, ax2, gap, isAbove) != null
            ) {
                val vSide = if (isAbove) NoteSide.ABOVE else NoteSide.BELOW
                val vGeo = expandedSlot(
                    frame, ink, vSide, anchorBaseline = anchorBaseline, estimated = estimated,
                    anchorLeft = ax1,
                    metrics = metrics, sizer = sizer,
                    leftInset = frameLeftInset, rightInset = frameRightInset,
                    maxBoxWidth = maxBoxWidth,
                )
                if (vGeo != null) return listOf(
                    VerticalSlot(vSide, vGeo.rect, vGeo.lines, expanded = true),
                )
            }
            for (assumed in sides) {
                val geo = expandedSlot(
                    frame, ink, assumed, anchorBaseline = anchorBaseline, estimated = estimated,
                    anchorLeft = ax1, anchorRight = ax2,
                    metrics = metrics, sizer = sizer,
                    leftInset = frameLeftInset, rightInset = frameRightInset,
                    maxBoxWidth = maxBoxWidth,
                ) ?: continue
                // 实框仍罩住选区（两侧留白都不压原文）时是正上 / 正下，相邻档不用。
                val side = cornerSideOf(geo.rect, ax1, ax2, gap, isAbove) ?: continue
                if (side != assumed) continue
                result += VerticalSlot(side, geo.rect, geo.lines, expanded = true)
            }
        } else {
            val side = if (isAbove) NoteSide.ABOVE else NoteSide.BELOW
            val geo = expandedSlot(
                frame, ink, side, anchorBaseline = anchorBaseline, estimated = estimated,
                anchorLeft = ax1,
                metrics = metrics, sizer = sizer,
                leftInset = frameLeftInset, rightInset = frameRightInset,
                maxBoxWidth = maxBoxWidth,
            ) ?: return result
            result += VerticalSlot(side, geo.rect, geo.lines, expanded = true)
        }
        return result
    }

    fun awayBaselineClamped(v: VerticalSlot): Boolean {
        val (lo, hi) = verticalTopBounds(area, v.lines, v.rect.height, metrics)
        val raw = verticalDesiredTop(anchorBaseline, v.lines, isAbove, metrics)
        return if (isAbove) raw < lo - NOTE_GEOM_EPS else raw > hi + NOTE_GEOM_EPS
    }
    // 近边夹取：期望框顶落在原文一侧的区边外（如页边距带顶晚于推算落点）。
    // 向原文方向串连续区（段间距 / 页边距带）扩框才能对齐；行带区不跨。
    fun nearBaselineClamped(v: VerticalSlot): Boolean {
        val (lo, hi) = verticalTopBounds(area, v.lines, v.rect.height, metrics)
        val raw = verticalDesiredTop(anchorBaseline, v.lines, isAbove, metrics)
        return if (isAbove) raw > hi + NOTE_GEOM_EPS else raw < lo - NOTE_GEOM_EPS
    }
    fun alignedSlot(v: VerticalSlot): Boolean {
        val raw = verticalDesiredTop(anchorBaseline, v.lines, isAbove, metrics)
        return abs(v.rect.top - raw) <= NOTE_GEOM_EPS
    }

    fun refineBaseline(initial: List<VerticalSlot>, cap: NoteWrapCap): List<VerticalSlot> {
        if (initial.isEmpty()) return initial
        val result = ArrayList<VerticalSlot>(initial)
        val capWidth = if (cap.wrapped) cap.maxWidth else null
        if (result.any(::awayBaselineClamped)) {
            // 单区放得下整句、只是基线落点被区边夹掉：向落点方向串连续区扩框对齐；
            // 扩得出对齐的框就替换被夹的单区候选，扩不出则保留单区兜底（候选不丢）。
            val frame = expandForCap(down = !isAbove, cap = cap)
            if (frame != null) {
                val aligned = expandedSlotsFor(frame, capWidth, singleSlotsReady = true)
                    .filter { alignedSlot(it) }
                if (aligned.isNotEmpty()) {
                    result.removeAll(::awayBaselineClamped)
                    result += aligned
                }
            }
        }
        if (result.any(::nearBaselineClamped) && slotClass == NoteSlotClass.SKIP_LINE &&
            (region.kind == NoteRegionKind.PARAGRAPH_GAP || region.kind == NoteRegionKind.PAGE_MARGIN)
        ) {
            // 近边夹取向原文方向串区（下方向上、上方向下），只串段间距 / 页边距带。
            // 角位（相邻）不向原文方向串：串入源行行带会把两角候选塌成一个。
            val frame = expandForCap(down = isAbove, cap = cap)
            if (frame != null) {
                val aligned = expandedSlotsFor(frame, capWidth, singleSlotsReady = true)
                    .filter { alignedSlot(it) }
                if (aligned.isNotEmpty()) {
                    result.removeAll(::nearBaselineClamped)
                    result += aligned
                }
            }
        }
        return result
    }

    if (slotClass == NoteSlotClass.ADJACENT) {
        val baseSingle = ArrayList<VerticalSlot>(2)
        val wrapSlots = ArrayList<VerticalSlot>()
        // 右上 / 右下：框左缘在锚行选区左缘与区左界两者更靠右的基础上再留 1rem。
        // 左上 / 左下：框右缘在锚行选区右缘与区右界两者更靠左的基础上再留 1rem。
        // 两侧各自按可用宽派生折行档：单行在那一侧放得下的位置，折行也能作为候选。
        fun collectCorner(rightSide: Boolean) {
            val baseW: Float
            val fixedLeft: Float
            val fixedRight: Float
            val farInset: Float
            if (rightSide) {
                fixedLeft = max(area.left, ax1) + gap
                baseW = area.right - fixedLeft
                fixedRight = fixedLeft
                farInset = if (!region.openRight) metrics.farInkGap else 0f
            } else {
                fixedRight = min(area.right, ax2) - gap
                baseW = fixedRight - area.left
                fixedLeft = fixedRight
                farInset = if (!region.openLeft) metrics.farInkGap else 0f
            }
            if (baseW <= 1f) return
            for (cap in noteWrapCaps(ink.text, metrics, sizer, baseW)) {
                val fitW = if (cap.wrapped) min(baseW, cap.maxWidth) else baseW
                val box = fitWithFarGap(ink.text, metrics, fitW, maxH, sizer, farInset)
                if (box.complete) {
                    val top = verticalTop(area, anchorBaseline, box.lines, box.height, isAbove, metrics, estimated)
                    val rect = if (rightSide) {
                        Rect(fixedLeft, top, fixedLeft + box.width, top + box.height)
                    } else {
                        Rect(fixedRight - box.width, top, fixedRight, top + box.height)
                    }
                    // 罩住选区的框其实是正上 / 正下，相邻档不用（规则第 13 条）→ 不生成。
                    val side = cornerSideOf(rect, ax1, ax2, gap, isAbove) ?: continue
                    val v = VerticalSlot(side, rect, box.lines)
                    if (cap.wrapped) {
                        wrapSlots += refineBaseline(listOf(v), cap)
                    } else {
                        baseSingle += v
                    }
                } else if (cap.wrapped) {
                    val frame = expandForCap(down = !isAbove, cap = cap) ?: continue
                    wrapSlots += expandedSlotsFor(
                        frame,
                        maxBoxWidth = cap.maxWidth,
                        singleSlotsReady = baseSingle.isNotEmpty(),
                    )
                }
            }
        }
        collectCorner(rightSide = true)
        collectCorner(rightSide = false)
        val refinedBase = refineBaseline(baseSingle, NoteWrapCap(0f, wrapped = false))
        outputSlots += refinedBase
        outputSlots += wrapSlots
        if (baseSingle.isEmpty()) {
            // 整句放不进任何单区：串连续空白区扩一个矩形框（§3.5；方向远离原文）。
            val frame = expandForCap(down = !isAbove, cap = null)
            if (frame != null) {
                outputSlots += expandedSlotsFor(frame, maxBoxWidth = null, singleSlotsReady = false)
            }
        }
    } else {
        // 正上 / 正下：只用于隔行（§3.1）；相邻位置一律不生成，原文贴行首 / 行末也没有例外。
        // 正上 / 正下没有横向出线侧，左右两侧都是远侧：有底色 / 边框时与不是开放边的
        // 墨迹缘各留 0.5em（2026-12-22 用户定口）；空间不足压向 0（退回原宽与区左缘）。
        val leftInset = if (!region.openLeft) metrics.farInkGap else 0f
        val rightInset = if (!region.openRight) metrics.farInkGap else 0f
        for (cap in noteWrapCaps(ink.text, metrics, sizer, area.width)) {
            val availW = if (cap.wrapped) min(area.width, cap.maxWidth) else area.width
            var box = noteBoxFit(ink.text, metrics, availW, maxH, sizer, completeOnly = true)
            var lo = area.left
            var hi = area.right
            if (leftInset + rightInset > 0f && availW - leftInset - rightInset > 1f) {
                val clamped = noteBoxFit(
                    ink.text, metrics, availW - leftInset - rightInset, maxH, sizer, completeOnly = true,
                )
                if (clamped.complete) {
                    box = clamped
                    lo += leftInset
                    hi -= rightInset
                }
            }
            if (box.complete) {
                // 默认左对齐（§3.3）：框左缘对齐锚行选区左缘；整句在那儿放不下时**贴空白区左界**，
                // 不贴右界——贴右界会在框左边留出一段没用的空白，与同页其他批注的左侧 margin 不一致
                // （2026-12-22 真机 ch=373「真正」：整句 692 宽、区 152→901.5，夹到右头 219.5，
                // 离第 16 行字尾 67.5；「就像」「修复」都贴左界、距离 0）。
                val left = if (ax1 + box.width > hi) lo else max(lo, ax1)
                val top = verticalTop(area, anchorBaseline, box.lines, box.height, isAbove, metrics, estimated)
                val v = VerticalSlot(
                    if (isAbove) NoteSide.ABOVE else NoteSide.BELOW,
                    Rect(left, top, left + box.width, top + box.height),
                    box.lines,
                )
                outputSlots += refineBaseline(listOf(v), cap)
            } else {
                // 整句放不进单区：串连续空白区扩一个矩形框（§3.5；方向远离原文）。
                val frame = expandForCap(down = !isAbove, cap = cap) ?: continue
                outputSlots += expandedSlotsFor(
                    frame,
                    maxBoxWidth = if (cap.wrapped) cap.maxWidth else null,
                    singleSlotsReady = false,
                )
            }
        }
    }

    val uniqueSlots = outputSlots.distinctBy {
        Triple(it.side, it.lines to it.expanded, it.rect)
    }
    for (v in uniqueSlots) {
        // 横向距离（2026-12-17 用户定口）：框与锚行选中墨迹隔开的像素换算成整 em，取整比较；
        // 0 = 水平重叠（框压住锚行选中部分）。
        val horizontalEm = round(
            maxOf(0f, ax1 - v.rect.right, v.rect.left - ax2) / em,
        ).toInt()
        out += NoteSlotCandidate(
            annotationId = ink.annotationId,
            regionId = region.id,
            regionKind = region.kind,
            rect = v.rect,
            side = v.side,
            slotClass = slotClass,
            lineDistance = distance,
            horizontalEm = horizontalEm,
            anchorLine = anchorLine,
            lines = v.lines,
            expanded = v.expanded,
        )
    }
}

/**
 * 竖直基线对齐期望的框顶（未夹取）：上方用**末行**基线、下方用**首行**基线，
 * 由 [anchorBaseline] 与批注自己的行距反推。
 */
internal fun verticalDesiredTop(
    anchorBaseline: Float,
    boxLines: Int,
    isAbove: Boolean,
    metrics: NoteMetrics,
): Float {
    val baselineOffset = metrics.baselineInset +
        if (isAbove) (boxLines - 1) * metrics.lineH else 0f
    return anchorBaseline - baselineOffset
}

/**
 * 框顶在 [area] 里的可落位区间 `(lowest top, highest top)`：
 * 带底色 / 边框按整框行盒，透明框按字墨迹（§2.4，上下透明行距允许探出区外）。
 */
internal fun verticalTopBounds(
    area: Rect,
    boxLines: Int,
    boxHeight: Float,
    metrics: NoteMetrics,
): Pair<Float, Float> {
    val inset = if (metrics.framed) 0f else metrics.inkTopInset
    val solidHeight = if (metrics.framed) boxHeight else metrics.inkHeight(boxLines)
    val lo = area.top - inset
    val hi = area.bottom - inset - solidHeight
    return lo to max(lo, hi)
}

/** 基线对齐后的实际框是否完整落在 [area] 的可落位区间内（透明框按字墨迹，§2.4）。 */
internal fun verticalAlignmentFits(
    area: Rect,
    anchorBaseline: Float,
    boxLines: Int,
    boxHeight: Float,
    isAbove: Boolean,
    metrics: NoteMetrics,
): Boolean {
    val (lo, hi) = verticalTopBounds(area, boxLines, boxHeight, metrics)
    val raw = verticalDesiredTop(anchorBaseline, boxLines, isAbove, metrics)
    return raw >= lo - NOTE_GEOM_EPS && raw <= hi + NOTE_GEOM_EPS
}

/**
 * 竖直位置的基线对齐（§3.4，2026-12-25 用户定口扩展）：上方用**末行**基线、下方用**首行**基线。
 * [anchorBaseline] 由调用方给：有锚定行的区用它自己行的基线（[estimated] = false，越界就近夹取）；
 * 无锚定行的区（段间距 / 空行 / 页边距带 / 扩展框）用推算行——区靠选区一侧的邻行按正文
 * 行距向外推一个行盒高（[verticalBaselineOf]），批注不贴原文、也不越过空白去贴对侧。
 * 推算基线够不着且落在对侧区外（区矮于一个行距）时回退贴原文一侧的区边（旧口径）。
 * 透明框的落位边界按字墨迹（§2.4），上下透明行距允许探出区外。
 *
 * @return 框顶 y（已夹进区里）。
 */
internal fun verticalTop(
    area: Rect,
    anchorBaseline: Float,
    boxLines: Int,
    boxHeight: Float,
    isAbove: Boolean,
    metrics: NoteMetrics,
    estimated: Boolean = false,
): Float {
    val raw = verticalDesiredTop(anchorBaseline, boxLines, isAbove, metrics)
    val (lo, hi) = verticalTopBounds(area, boxLines, boxHeight, metrics)
    if (estimated && raw > hi && !isAbove) return lo
    return raw.coerceIn(lo, hi)
}

/** 区的锚定行：空行区 / 段间距区 / 页边距带没有锚定行（§3.4）。 */
internal fun anchorLineOf(region: NoteBlankRegion, lines: List<NoteTextLine>): Int {
    if (region.kind == NoteRegionKind.PARAGRAPH_GAP || region.kind == NoteRegionKind.PAGE_MARGIN) {
        return -1
    }
    val line = lines.getOrNull(region.lineIndex) ?: return -1
    return if (line.blank) -1 else region.lineIndex
}

/**
 * 竖直对齐用的基线（2026-12-25 用户定口，§3.4 扩展）：有锚定行的区用它自己行的基线；
 * 无锚定行的区改按正文节奏推算一条——**区靠选区一侧的邻行**（[neighborLineOf]：上方候选 =
 * 区下缘坐的那行、下方候选 = 区上缘坐的那行）的基线向外推一个行盒高，批注最靠近原文的
 * 那一行与它对齐。宽段间距里批注由此与原文保持约一个行距的呼吸感，不贴原文、也不越过
 * 空白去贴对侧的下一段。
 *
 * 参考行不能取选区首 / 末行：隔行候选（区与选区之间夹着正文行）时推算基线落在区外，
 * 夹取把它推回区边、基线对齐静默丢失（2026-12-25 真机日志 id=4 / id=6：推算 421.6 在区
 * [362, 397.6] 之外，落位末行基线离推算 37px）。取区邻行则推算基线留在区内。邻行越界
 * 时回退选区首 / 末行。
 */
internal fun verticalBaselineOf(
    region: NoteBlankRegion,
    lines: List<NoteTextLine>,
    first: Int,
    last: Int,
    isAbove: Boolean,
): Float {
    val anchor = anchorLineOf(region, lines)
    if (anchor >= 0) return lines[anchor].baseline
    val refIdx = neighborLineOf(region, isAbove)
    val ref = lines.getOrNull(refIdx) ?: lines[if (isAbove) first else last]
    return if (isAbove) ref.baseline - ref.rect.height else ref.baseline + ref.rect.height
}

/** 区靠选区一侧的邻行（无锚定行的区推算基线用，见 [verticalBaselineOf]）。 */
private fun neighborLineOf(region: NoteBlankRegion, isAbove: Boolean): Int = when (region.kind) {
    // 空行区就是那一空行的整条行带：上缘坐 lineIndex−1、下缘坐 lineIndex+1。
    NoteRegionKind.EMPTY_LINE -> if (isAbove) region.lineIndex + 1 else region.lineIndex - 1
    // 段间距区坐在 lineIndex 行下方、lineIndex+1 行上方：上方候选的邻行 = lineIndex+1、
    // 下方候选的邻行 = lineIndex。上边距带 lineIndex=-1 坐在首行上方（下缘邻行 = 0）、
    // 下边距带 lineIndex=末行坐在末行下方（上缘邻行 = 末行），同式。
    else -> if (isAbove) region.lineIndex + 1 else region.lineIndex
}

/** 本行上的字墨迹。 */
private fun inkOnLine(ink: List<Rect>, line: NoteTextLine): List<Rect>? {
    val l = line.rect
    val out = ink.filter { it.center.y >= l.top && it.center.y <= l.bottom }
    return out.ifEmpty { null }
}

/**
 * [lineIndex] 这一行上选中字的横向墨迹范围（左缘、右缘）。
 *
 * 竖直候选（相邻 / 隔行）的距离与横向对齐都按**锚行**量：上方 = 选区首行、下方 = 选区末行
 * （2026-12-16 用户定口），不再用整段选区的并集——折行选区的并集横跨两行，
 * 上方批注会被拉到末行行首那一侧去。
 */
internal fun inkSpanOn(ink: NoteInk, lines: List<NoteTextLine>, lineIndex: Int): Pair<Float, Float>? {
    val rects = inkOnLine(ink.rects, lines[lineIndex]) ?: return null
    return rects.minOf { it.left } to rects.maxOf { it.right }
}

/** 选区到行首隔着的字数（贴行首 = 0；字数不可知时退回 0）。 */
private fun charDistanceToStart(selStart: Int, line: NoteTextLine): Int =
    if (selStart < 0 || line.charFirst < 0) 0 else max(0, selStart - line.charFirst)

/** 选区到行末隔着的字数（贴行末 = 0）。 */
private fun charDistanceToEnd(selEnd: Int, line: NoteTextLine): Int =
    if (selEnd <= 0 || line.charLast < 0) 0 else max(0, line.charLast - selEnd + 1)

/** 原文是否贴行首 / 行末（正上 / 正下的例外条件，§3.1）。 */
internal fun atLineEdge(ink: NoteInk, lines: List<NoteTextLine>, first: Int, last: Int): Boolean {
    val firstLine = lines[first]
    val lastLine = lines[last]
    val atStart = ink.charStart >= 0 && firstLine.charFirst >= 0 && ink.charStart <= firstLine.charFirst
    val atEnd = ink.charEnd > 0 && lastLine.charLast >= 0 && ink.charEnd - 1 >= lastLine.charLast
    return atStart || atEnd
}

internal val NoteSide.isAboveSlot: Boolean
    get() = this == NoteSide.ABOVE || this == NoteSide.ABOVE_LEFT || this == NoteSide.ABOVE_RIGHT

internal val NoteSide.isRightSlot: Boolean
    get() = this == NoteSide.RIGHT || this == NoteSide.ABOVE_RIGHT || this == NoteSide.BELOW_RIGHT
