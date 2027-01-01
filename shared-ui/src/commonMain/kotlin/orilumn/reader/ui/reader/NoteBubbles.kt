package orilumn.reader.ui.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import orilumn.reader.engine.skia.NoteTextLayout
import orilumn.reader.engine.skia.NoteTextSpec
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.time.TimeSource
import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.io.Logger
import orilumn.reader.engine.skia.PageBackground
import orilumn.reader.engine.skia.PageImage

/**
 * 正文旁的批注文字（用户层覆盖层，D-26 / D-28）。
 *
 * 批注是高亮 / 划线记录上附带的一句话，所以它显示在**那条墨迹旁边**：读者不必打开清单
 * 才知道这条标注写了什么。文字块由 [noteBubblePlacements] 按「整句可读优先」在整页空白里
 * 统一布点，**不改排版、不进栅格**——它只是盖在页面之上的一层，翻页时**跟着页一起滑**
 * （[ReaderScreen] 把它放进滑动层同一槽，与页画布共用平移量；早先动画期间隐藏它，已废）。
 *
 * **两种形态（§2.1）**，由 [compact] 区分：
 * - **文字框**（`compact = false`，常态）：按 [maxLines] 行显示批注正文，配 [arrow] 指向原文；
 * - **小图标**（`compact = true`）：贴着划线右端画一个现成图标（对话气泡，与线垂直居中；
 *   高亮没有线，就挂在被标注文字的右下沿，§1.6）。两种来源——整页没有能读的空白时的**兜底**，
 *   以及读者打开「折叠所有批注」后的**常态**（[noteBubblePlacements] 的 `collapseAll`）。
 *   [leftPx]/[topPx] 是椭圆左上角、[widthPx] 是直径、[maxLines] 恒为 1。
 *   这个形态**不画箭头**，也不参与其他旁注的避让；**不是文字**，颜色与图形是固定画法，
 *   不跟批注框的描边 / 底色 / 同色字三个开关走。
 *
 * @property annotationId 这条批注属于哪条标注（点它 = 回去改这句话）。
 * @property text 批注正文；文字框只由完整候选生成，放不下时退小图标，不加省略号截断。
 * @property leftPx/topPx 页面坐标（屏幕像素）；小图标形态下是图标左上角。
 * @property widthPx 文字框宽度（像素；整句放得下时是整句宽 + 两侧内缩，否则是可用宽）；小图标形态下是椭圆直径。
 * @property maxLines 文字框实际要用几行（1 起，已按「整句优先」与空白高度取小）；小图标形态恒为 1。
 * @property argb 所属标注的墨色：文字框用它做淡底与左侧色条，读者一眼看出是哪一条。
 * @property fontPx 批注字号（像素）：比正文小一号，读起来不抢正文。
 * @property arrow 指向原文的箭头：小图标形态恒为 `null`；文字框恒有箭头
 *   （贴住墨迹也照样画，见 [routeNoteArrow]）。只有几何退化（空墨迹 / 零尺寸）时才为 `null`。
 * @property compact 小图标形态（见上）：一条都排不下时由布点兜底置位，或读者折叠所有批注。
 */
internal data class NoteBubble(
    val annotationId: Long,
    val text: String,
    val leftPx: Float,
    val topPx: Float,
    val widthPx: Float,
    val maxLines: Int,
    val argb: Int,
    val fontPx: Float,
    /** 右侧内缩（像素）；句末标点时小于左侧，见 [NoteMetrics.rightPadFor]。 */
    val padRightPx: Float = fontPx * NOTE_BUBBLE_PAD_RATIO,
    val arrow: NoteArrow? = null,
    val compact: Boolean = false,
    /**
     * 框高（像素）：正常形态 = 行数 × 行高；小椭圆形态 = 椭圆高。
     * 默认 0 = 由调用方按 [maxLines] × 行高推算（旧调用不变）。
     */
    val heightPx: Float = 0f,
)

/** 旁注字号相对正文的比例：小一号看得清又不抢正文。 */
internal const val NOTE_BUBBLE_FONT_RATIO: Float = 0.72f

/** 旁注行高相对自身字号的比例（与正文行高无关：旁注自己排自己的）。 */
internal const val NOTE_BUBBLE_LINE_RATIO: Float = 1.38f

/**
 * 旁注一行**字墨迹**的高度（相对自身字号）。
 *
 * 行盒 [NOTE_BUBBLE_LINE_RATIO] 上下各带一段行距，那一段不落墨：读者关掉底色与边框后，
 * 框是透明的，只剩字本身。判「这块空白放不放得下」时按它量，行距不该把空白占掉
 * （真机 313 / 318 之间 77px 的字间空白里，一行框要 60px、字其实只有 40px）。
 *
 * 0.95 而不是 0.89：字墨迹并不从行盒顶起笔，基线之上那截（见 [NOTE_BUBBLE_INK_TOP_RATIO]）
 * 也算进墨迹块，墨迹块才不会探出框底。多行按 `(行数−1) × 行高 + 这一行` 累加。
 *
 * **只管「放不放得下」，不管间距**：框仍按整行行盒画、按整行行盒让位（2026-12-08 用户定口）。
 */
internal const val NOTE_BUBBLE_INK_RATIO: Float = 0.95f

/**
 * 行盒顶到首行**可见字墨迹**顶的那一小截（相对字号）。
 *
 * 与 [NOTE_BUBBLE_INK_RATIO] 合起来才是字墨迹在行盒里的位置：`顶 + 0.04em` 起笔、
 * 高 `0.95em`，剩下 `0.39em` 是字下方的行距。框探出空白时，允许探出的就是这一圈透明行距。
 */
internal const val NOTE_BUBBLE_INK_TOP_RATIO: Float = 0.04f

/** 旁注文字单侧内缩相对自身字号的比例（两侧合计 [NOTE_BUBBLE_PAD_RATIO] × 2）：落位估宽与绘制同源。 */
internal const val NOTE_BUBBLE_PAD_RATIO: Float = 0.35f

/** 旁注框「显示批注背景色」时标底色的不透明度：铺底与同色字的实际底色都按这一个值算。 */
internal const val NOTE_BUBBLE_BG_ALPHA: Float = 0.16f

/**
 * 判断两个矩形 / 线段是否相碰时的容差（像素）：避免「刚好贴着」被判成压住。
 *
 * 布点几何的**唯一** eps，生成端、滑动端、候选相撞判据共用。旧实现另有 `NOTE_PLACE_EPS`，
 * 数值一样，靠「碰巧相同」维持两处一致；已并入这一份。
 */
internal const val NOTE_GEOM_EPS: Float = 0.5f

/**
 * 折行权重：同一块空白里每多折一行，名次距离按几个行高计入。
 *
 * 距离与折行不能靠「谁先比」决出胜负（2026-12-11 用户定口：一条规则解决不了，改用权重）：
 * 只差两三像素的窄缝折两行，会赢过远一行就能一行放下的位置——读者看到的是明明有地方
 * 却不放。多折一行按半个行高计入名次距离：恰好贴着原文的窄缝（差两三像素）会输给一行位，
 * 但真正远出一大截的位置仍然输——权重不能大到把「最近」整条规则顶掉。
 */
private const val NOTE_FOLD_WEIGHT: Float = 0.5f

/**
 * 名次距离里**横向差先折半**（2026-12-11 用户定口：让距离更倾向右侧，不轻易隔行）。
 *
 * 距离不是各向同性的：同一行右边的空白只要错开几十像素，读者一眼就看得出批注说的是哪句；
 * 隔一行就得多画一截引线、还要读者自己顺着找。所以比远近时横向差按半个算、纵向差按整算——
 * 右上方 100px 与正上方 50px 视为同样远（100 / 2 = 50），右侧不再被隔行的位置反超。
 * 只改**名次**：框的落位、让位、引线与「距离」字段仍按真实的两点距离量。
 */
internal const val NOTE_RANK_X_WEIGHT: Float = 0.5f

/**
 * 最少可读的字数（规则第 11 / 12 条）：折叠最多折到**一个字 + 省略号**，
 * 所以只要能显示一个字就还画框；一个字都放不下才退成小图标。
 */
private const val MIN_SHOWN_CHARS: Int = 1

/**
 * 小图标的**固定**字号（dp）：它是「这里有一条批注」的记号，宽 1em、高 0.64em。
 *
 * 这个尺寸不跟批注字号滑块走，也不跟正文字号走——读者怎么调这两处，这颗记号都是约 16.5 号
 * 那么大（2026-11-02 用户定口）。px 换算在调用方按当前密度做一次（[noteBubblePlacements] 收物理像素）。
 */
internal const val NOTE_ICON_FONT_DP: Float = 16.5f

/** 小图标高 / 宽（em）：扁椭圆，里面一个「…」。 */
internal const val NOTE_ICON_ASPECT: Float = 0.64f

/**
 * 小图标左缘比线尾再往左压进多少（以图标自身 em 计）：贴着线尾不等于「紧挨着线头」，
 * 再咬进去一点才像从线上长出来的（2026-11-02 用户定口 0.3em）。
 */
private const val NOTE_ICON_OVERLAP_EM: Float = 0.3f

/** 小图标的点击热区边长（以旁注字号为单位）：视觉小，手指仍够得着。 */
internal const val NOTE_ICON_HIT_RATIO: Float = 1.2f

/**
 * 小图标的**底色**：标注色按自身透明度在纸面上合成一次，返回**不透明**结果。
 *
 * 高亮色默认带 20% 透明度（那是给正文铺底用的），照原样铺在记号上，底下的划线 / 正文就会
 * 透上来 —— 看上去像「高亮压在了图标上面」。合成后的颜色与纸面上看到的一模一样，
 * 但实心：记号真正压在正文之上，不透字（2026-11-02 用户报）。
 */
internal fun noteIconFillArgb(pageBgArgb: Int, tintArgb: Int): Int =
    blendOver(pageBgArgb, tintArgb, ((tintArgb ushr 24) and 0xFF) / 255f)

/**
 * 小图标三点颜色：实底色偏亮配正文墨色，偏暗配纸面底色。
 *
 * 明暗按**合成后**的底色判（[noteIconFillArgb]），不是标注色原值：高亮色原值是深色，
 * 合成到纸上却是浅底，照原值判会挑出纸色三点，落在浅底上几乎看不见。
 */
internal fun noteIconDotArgb(fillArgb: Int, fgArgb: Int, pageBgArgb: Int): Int =
    if (relativeLuminance(fillArgb) < 0.5) pageBgArgb else fgArgb

/**
 * 标注与障碍、与另一条标注之间的**最小**距离（以旁注字号为单位）。
 *
 * 横向 [NOTE_MARGIN_X_EM] 只用于标注与标注的冲突；障碍横向外扩改用
 * [NOTE_MIN_MARGIN_PX]（2px），所以非出线横向侧最小可落到 2px。
 * 纵向仍用 0.1em。
 */
private const val NOTE_MARGIN_X_EM: Float = 0.1f
private const val NOTE_MARGIN_Y_EM: Float = 0.1f

/**
 * 引线横着出去那一侧（正右 / 正左、正上 / 正下的近侧）与纵向的首选留白（1rem）。
 *
 * 2026-12-25 用户定口：按**正文主字号**（[NoteMetrics.bodyPx]）算，不再按旁注字号——
 * 旁注字号只有正文的 [NOTE_BUBBLE_FONT_RATIO]，按它算的「1em」通道实际窄了三分之一。
 *
 * 2026-10-24 用户定口：不再只给右侧留通道，而是上下左右都优先留；
 * 2026-11-02 用户定口：通道只留给**引线横着出去**的那一侧，非出线横向侧改用
 * [NOTE_FAR_GAP_EM]（0.5em，仍按旁注字号），不足再压到 [NOTE_MIN_MARGIN_PX]。
 *
 * 2026-10-27 用户定口：**靠近正文那一侧的留白一律不压到贴字**——
 * 正上 / 正下保住 1rem（竖直引线要从这段空档出去，推不出就宁可不用这个方向）；
 * 四个斜向的**纵向**近侧只留 [NOTE_MIN_MARGIN_PX]（2px），横向特意错开一个字，
 * 让引线从框的侧边出去、沿那道空隙折成 L 形（见 [routeNoteArrow] 的收尾）；
 * 斜向的**横向**近侧先留 1rem，压缩档收 2px（2026-10-31 用户定口：上一行右边还空着，
 * 框不该贴着它的字根摆），只有 1rem 放不下、且压紧确实换来更少的折行时才收。
 * 正右 / 正左固定 `sideGap`（1rem，也是横线引线的空档），不压。
 */
private const val NOTE_PREFERRED_MARGIN_REM: Float = 1f

/**
 * 背离正文那一侧的首选留白（以旁注字号为单位）：0.5em。
 *
 * 2026-11-02 用户定口：1rem 只留给**引线横着出去**的那一侧（框朝正文的一侧）；
 * 其余横向侧（远侧、正上 / 正下的左右、四个斜向的非出线侧）先要 0.5em，
 * 空间不足再压到 [NOTE_MIN_MARGIN_PX]（2px）。远侧不再和近侧一样留 1rem——
 * 那是纯留白，不画线，收紧后同一块空白能放下更长的整句。
 */
private const val NOTE_FAR_GAP_EM: Float = 0.5f

/**
 * 句末标点：这些字符的右侧本来就有字面空白，右内缩可以收紧（2026-11-02 用户定口）。
 *
 * 只收全角：半角 `!` `?` `;` `:` 字形窄、右侧没有全角标点自带的那半格空白，
 * 收到 2px 视觉上会贴边（真机以半角问号收尾的「这是排比句吧?」即实例；
 * 2026-12-17 用户定口：半角标点不参与收紧，右内缩与正常文字同宽）。
 */
private val NOTE_SENTENCE_END = setOf('。', '！', '？', '…', '；', '：')

/** 句末标点后面可能跟的收尾符号：判断时一并跳过。 */
private val NOTE_CLOSING_MARKS = setOf('”', '’', '」', '』', '）', ')', '》', '】', '〕', '｝', '}')

/**
 * 正右 / 正左摆法下，框与所选文字之间的首选距离（以正文主字号为单位，1rem）。
 *
 * 2026-12-25 用户定口：与 [NOTE_PREFERRED_MARGIN_REM] 同按正文主字号算（原来是旁注字号，
 * 实际只有 0.72rem）。默认与 [NOTE_PREFERRED_MARGIN_REM] 相同；保留 [NoteStyle.sideGapRem]
 * 是为了让「批注样式」将来可以单独调这一段，候选生成统一走这个值。
 */
private const val NOTE_SIDE_GAP_REM: Float = 1f

/**
 * 候选留白的两个档（2026-11-02 用户定口）：先非出线侧 0.5em，再压到 2px。
 *
 * 正上 / 正下压到行距 / 2px 会让引线短到看不见（真机「用 var 声明」那条），所以它们不收近侧；
 * 四个斜向的**纵向**近侧固定 2px（那 2px 不是留白，而是 L 形引线的横向走廊），
 * **横向**近侧跟着档位走：首选档 1rem，压缩档 2px，只在那 1rem 确实换来更少的折行时才用。
 * 纵向远侧仍按旧口径 1rem → 0.1em。
 */
private const val NOTE_MARGIN_TIER_PREFERRED: Int = 0
private const val NOTE_MARGIN_TIER_FAR_MIN: Int = 1

/** 留白压缩的下限（压到 2px 才算这个方向不可用）。 */
internal const val NOTE_MIN_MARGIN_PX: Float = 2f

/**
 * 「会遮住右侧文字」的那条批注请人让位时，挡路框**最多挪多少**（em）。
 *
 * 2026-11-03 用户定口：本行上方那一格被同排右侧的框压住十几像素时，不必让那条整体搬走，
 * 往下挪一点点就够。超过这个量仍按原口径——这类批注自己是来让位的，继续往远处找。
 */
private const val NOTE_NUDGE_MAX_EM: Float = 1f

/** 标注离屏幕边的距离：贴边会让框看起来像被裁掉一条。 */
private const val NOTE_PAGE_EDGE_EM: Float = 0.5f

/** 每条批注最多保留多少个候选（按排序取前 N，避免极端页面候选爆炸）。 */
private const val MAX_CANDIDATES_PER_NOTE: Int = 300

/**
 * 末段短到**箭头都画不下**的门槛（以旁注行高为单位）：这一档才走规则第 11 条
 * 「省掉末折、箭头画在横线上」。5dp 的箭头臂在正常字号下≈0.25 行高。
 */
private const val NOTE_ARROW_UNDRAWABLE_LINES: Float = 0.25f

/**
 * 引线与字墨迹贴得太近的判定距离（以旁注行高为单位）。
 *
 * 第 8 条管的是**穿越**；平行贴边不算穿越，只是「同样长、同样折数时挑个看着舒服的」，
 * 所以它在判据里排在长度之后（2026-10-28 定口：先绕字、再比长短）。
 */
private const val ARROW_HUG_LINES: Float = 0.3f

/**
 * 沿一条边取几个候选点（几何来源：内缩端、对齐点、障碍边、边中点）。
 *
 * 取代原来的固定比例（1/4、3/4、0.75）：比例点跟障碍没关系，框一动就落到字上，
 * 而真正该试的是「贴着障碍边穿出去」「与另一端对齐」这几种位置。
 */
private const val ARROW_EDGE_POINT_LIMIT: Int = 6

/** 「空间不足、允许突破 0.5em」时端点离边两端留的护栏（像素）：不许真的落在角上。 */
private const val ARROW_EDGE_GUARD_PX: Float = 2f

/** 把障碍边当候选点时离障碍留的缝（像素）：逐字墨迹 0.5 / 图形 1 的容差都要让开。 */
private const val ARROW_EDGE_BREAK_PX: Float = 2f

/** 只把「离首选区间这么近」的障碍边当候选点（再远的边跟这条边没关系，只会稀释候选）。 */
private const val ARROW_EDGE_BREAK_RANGE_PX: Float = 48f

/** 箭头避让逐字墨迹的容差：不到半个像素的贴边不算压字。 */
private const val ARROW_GLYPH_TOL_PX: Float = 0.5f

/** 箭头避让图形 / 表格 / 线条 / 其他旁注框的容差：这几类边界是硬线，多让一点。 */
private const val ARROW_SOLID_TOL_PX: Float = 1f

/** 箭头不许拐回自己的旁注框：只差一根线的量就算「进去」。 */
private const val ARROW_OWN_BUBBLE_TOL_PX: Float = 0.01f

/**
 * 划线标注的箭头进到行盒里以后，离「墨迹 + 下划线」这条禁触带留的缝（像素）。
 *
 * 规则只要求「不得触及」，但 0 距离在屏幕上看着就是压住了：箭头尖 5dp 长，
 * 留 2px 才能一眼看出是「停在旁边」（2026-10-28 用户定口）。
 */
private const val ARROW_NO_TOUCH_GAP_PX: Float = 2f

/** 折线折点贴着障碍边取坐标时留的缝（像素）。 */
private const val ARROW_BEND_CLEARANCE_PX: Float = 1f

/**
 * 引线沿别人的框（批注框 / 图形 / 表格）走时，离框边留的余量（em 的倍数）。
 *
 * 字墨迹要贴边 2px 才穿得过字缝，框不一样：贴着别人框边 2px 抹过去，看着像挂在人家框上，
 * 200 多像素的一条长边更明显（2026-10-30 用户：「可以距离其他批注框稍远一点」）。
 * 四分之一字在平板上是十几像素，既不蹭框，也不至于把引线推到另一行去。
 */
private const val ARROW_SOLID_CLEAR_EM: Float = 0.25f

/**
 * 两条引线之间至少留的缝（以旁注行高为单位）。
 *
 * 两条引线平行挤在同一段行间空白里，相距两三像素，看着就是一条双线（2026-11-01 真机
 * 「函数体」/「内 {}」）。它们并不相交，原来的「交叉数」判据看不见，所以平行且投影重叠、
 * 距离小于这个值的，也按一次「交叉」记——先画的占住走廊，后画的要么让开、要么换一侧。
 */
private const val ARROW_LEADER_CLEAR_LINES: Float = 0.2f

/**
 * 短于此的横段不算「横穿」：它是接字 / 接框的那一小截，不是行间那条水平线
 * （见 [arrowForm] 的 `insideLine`）。
 */
private const val ARROW_INLINE_MIN_PX: Float = 8f

/**
 * 无布点方向的斜向引线把 L 收成弧线时，控制点沿两段折线外伸的比例。
 *
 * 0.55 ≈ 圆角：「起点垂直离开框、终点垂直扎向正文」（规则第 5 条）不变，中间不再走直角，
 * 朝 L 的拐点那一侧（也就是布线挑出来的那条空走廊）鼓出去。走廊里有字 / 框挡住时按
 * [ARROW_ARC_FALLOFFS] 一级级收小，最后收不住就照旧画 L。
 */
private const val ARROW_ARC_ELBOW: Float = 0.55f

/** 弧线鼓不出来时依次试的控制点比例（越小越贴近原来那条斜向的弦）。 */
private val ARROW_ARC_FALLOFFS = floatArrayOf(0.55f, 0.4f, 0.25f)

/** 弧线采样成几段短弦（交叉判定、已画引线索引只认线段）。 */
private const val ARROW_CURVE_SAMPLES: Int = 12

/**
 * 角位「竖—横—竖」收弧的**末腿**最短长度（px）：低于它不收成弧（2026-12-18 用户定口）。
 *
 * 两三像素的末腿收出的弧根本看不见，箭头中轴却被小钩拉斜一截，跟横线错开——
 * 读者看到的就是「箭头与横线对不齐」（真机「就像」的钩子只有 2px）。这种末腿直接走
 * 「省掉末折」：箭头沿横段、停选区框外，与横线共线。12-08 定口的斜指圆弧
 * （真机 7px 腿、行间空档 12px）不受影响。正右 / 正左同行的竖横竖不适用（12-12 定口）。
 */
private const val ARROW_TAIL_LEG_MIN_PX: Float = 5f

/** 折线最多四个拐点（5 段，§6.2）：首末段必须各自垂直于框边，绕过整条图形带时要多一个折。 */
private const val ARROW_MAX_BENDS: Int = 4

/** 箭头最多考虑几个最近的锚点字：最近那个被围死时换下一个字。 */
private const val ARROW_TARGET_LIMIT: Int = 4

/**
 * 四角 L 的两头都画不成干净路径时，在收角带里再扫几个落点（不含两头）。
 *
 * 规则第 2 条把 L 定成硬规定，而「一头被自己的框盖住、另一头那一竖又扎进下一行的字里」
 * 是常见组合；扫字缝比退成一条直线强（2026-10-28 真机）。
 */
private const val ARROW_CORNER_SWEEP: Int = 5

/** 两折 / 三折每个方向最多试几个折点坐标（再多的只是白算）。 */
private const val ARROW_MAX_BEND_COORDS: Int = 8

/**
 * 行间中线最多排几个在折点候选的最前面（引线规则第 10 条：两行字之间横穿要走正中间）。
 *
 * 只给「最靠近目标行的那几条缝」留位置：全页十几条缝都排进来的话，折点候选会被稀释，
 * 反而挑不到真正要穿的那一条。
 */
private const val ARROW_GAP_MID_LIMIT: Int = 4

/**
 * 引线形状名次（规则第 1 / 2 / 3 / 6 条）：先定形状，再比折数。
 *
 * 交叉数仍然排在最前面（规则第 7 条）；形状只在「都不交叉」的候选之间决胜，
 * 所以这里的名次是「这个摆法最想要哪种线型」，不参与跨摆法的比较。
 */
private const val ARROW_FORM_STRAIGHT: Int = 0
private const val ARROW_FORM_FIRST: Int = 1
private const val ARROW_FORM_SECOND: Int = 2
private const val ARROW_FORM_OTHER: Int = 3

/** 折线找障碍时看两端连线附近多远（以旁注行高为单位，至少 8px）。 */
private const val ARROW_BEND_WINDOW_LINES: Float = 2f

/** 一条候选折线最多几个顶点（4 折 = 6 个）：暂存数组按它开，热路径上不再分配。 */
private const val ARROW_ROUTE_MAX_POINTS: Int = 6

/** 一条批注最多记多少条「已经量过的直线」（去重用，见 [ArrowTarget.markStraight]）。 */
private const val ARROW_STRAIGHT_LINES: Int = 32

/** 一行批注折行模拟的结果：比「宽 / 字宽」粗估准，用于完整性判定。 */
internal data class NoteTextFit(
    /** 整句需要几行（不限行数时的折行结果）。 */
    val lines: Int,
    /** 在给定行数容量下最多能显示几个字（不含换行符）。 */
    val shownChars: Int,
    /** 整句共几个字（不含换行符）。 */
    val totalChars: Int,
) {
    val complete: Boolean get() = shownChars >= totalChars
}

/**
 * 旁注文字的尺寸来源：整句要多宽、给定宽高下能读几个字，都问它。
 *
 * 默认实现是粗估（[EstimatedNoteTextSizer]，纯函数，单测直接用）；UI 层换成
 * **与绘制同一个自研断行引擎**（[rememberNoteTextSizer]）。粗估哪怕只比真实排版
 * 窄一点点，摆位时也会判成「整句放得下」、画出来却被省略号截掉——真机上就是
 * 「整页都是空白，批注却折成两个字」这种不该出现的折叠。
 */
internal interface NoteTextSizer {
    /**
     * 整句排成一行需要的宽（像素，不含两侧内缩）。
     *
     * 实现要把**绘制侧的取整损耗**算进去：绘制时框宽与内缩各自按整数像素落地，
     * 卡满整句宽的框会被少算掉半个像素，于是刚好放得下的整句反而被省略号截掉。
     */
    fun naturalWidth(text: String, fontPx: Float): Float

    /**
     * 在 [widthPx] 宽、最多 [maxLines] 行时，整句需要几行、能显示几个字。
     *
     * @param maxLines [Int.MAX_VALUE] = 不限行数（量整句要几行）。
     */
    fun fit(text: String, fontPx: Float, widthPx: Float, maxLines: Int): NoteTextFit

    /**
     * 折行时在**行数不变**的前提下能排下整句的最小行宽（不含两侧内缩）。
     *
     * 2026-12-31 用户定口：折行候选不要一律铺满整片空白宽度；只要行数不变，就尽量缩短宽度，
     * 给旁边的正文 / 其他批注留出空间。返回值不会超过 [maxWidth]；找不到更窄的整像素宽度时
     * 原样返回 [maxWidth]。默认实现按整像素宽度搜索，从自然宽估算值起探、近处一两步就命中。
     */
    fun minWidthForLines(text: String, fontPx: Float, maxWidth: Float, maxLines: Int): Float {
        val min = noteMinWidthForLinesOrNull(this, text, fontPx, maxWidth, maxLines)
        return if (min != null) minOf(min, maxWidth) else maxWidth
    }

    /**
     * 旁注字体栈在 [fontPx] 下的**字形盒高**（ascent + descent，px）；null = 量不到，调用方回落
     * 常量近似（[NOTE_BUBBLE_INK_RATIO] / [NOTE_BUBBLE_INK_TOP_RATIO]）。
     *
     * 透明框「放不放得下」按字墨迹量，墨迹在行盒里的位置由字体度量定（半行距居中，见
     * [NoteMetrics]）——常量与字体无关，霞鹜文楷这类字体的真实墨迹比常量低也更厚，按常量落位
     * 末行字会压进下一行正文的墨迹。引擎实现与落墨基线同一张面、同一份度量
     * （[NoteTextLayout.fontBoxPx]）；粗估尺子不碰字体，返 null。
     */
    fun fontBoxPx(fontPx: Float): Float? = null

    /**
     * 旁注字体栈在 [fontPx] 下的**升部**（px，正数）；null = 量不到，调用方回落常量近似。
     *
     * 基线对齐的锚（方案 §3.4）：批注首 / 末行基线落在锚定行基线上，框顶到首行基线
     * = 半行距 + 升部（见 [NoteMetrics.baselineInset]）。引擎实现与 [fontBoxPx]、落墨基线
     * 同一张面、同一份度量（[NoteTextLayout.fontAscentPx]）；粗估尺子不碰字体，返 null。
     */
    fun fontAscentPx(fontPx: Float): Float? = null
}

/**
 * 在 `1..floor(maxWidth)` 的整像素宽度里找能完整排进 [maxLines] 行的最小宽度。
 * 找不到（连最宽的整像素都放不下，通常是 [maxWidth] 的小数部分才刚好够）返回 `null`，
 * 调用方保留原宽不缩。
 *
 * 起点按自然宽 / 行数估算（等宽汉字再按每行字数取整），多数内容落点在估算值附近几像素内，
 * 指数试探后小范围二分即可确认最小整像素宽；断点不匀的西文词也只会多走几步。
 * 每次试探都问 `maxLines = Int.MAX_VALUE` 的完整排版，缓存层可跨不同行数复用同一宽度。
 */
internal fun noteMinWidthForLinesOrNull(
    sizer: NoteTextSizer,
    text: String,
    fontPx: Float,
    maxWidth: Float,
    maxLines: Int,
): Float? {
    if (maxWidth <= 1f || maxLines < 1) return null
    val limit = floor(maxWidth).toInt()
    if (limit < 1) return null

    fun fits(width: Int): Boolean =
        sizer.fit(text, fontPx, width.toFloat(), Int.MAX_VALUE).lines <= maxLines

    // 自然宽能让每段硬换行都各占一行；调用方已在 maxWidth 处判过整句放得下，硬行数不会超。
    // 先用它压低上界，再在失败时退回 maxWidth 整像素上限（小数部分才够时由调用方保留原宽）。
    val hasHardBreak = text.contains('\n')
    val natural = sizer.naturalWidth(text, fontPx)
    var hi = limit
    if (natural > 0f && !hasHardBreak) {
        val cap = ceil(natural).toInt().coerceAtLeast(1)
        if (cap < hi && fits(cap)) hi = cap
    }
    if (!fits(hi)) return null

    val visible = text.count { it != '\n' }.coerceAtLeast(1)
    val guess = (
        if (hasHardBreak) {
            ceil(natural)
        } else {
            // 按「每行至少 ceil(字数/行数) 个字」估一次宽度：等宽字一估就准，混排也贴近。
            val perLine = (visible + maxLines - 1) / maxLines
            ceil(natural * perLine / visible)
        }
        ).toInt().coerceIn(1, hi)

    fun binary(lo: Int, high: Int): Int {
        var a = lo
        var b = high
        while (a < b) {
            val mid = (a + b) ushr 1
            if (fits(mid)) b = mid else a = mid + 1
        }
        return a
    }

    val step0 = max(1, (fontPx / 4f).roundToInt())
    if (fits(guess)) {
        var pass = guess
        var step = step0
        while (pass > 1) {
            val next = max(1, pass - step)
            if (fits(next)) {
                pass = next
                step *= 2
            } else {
                return binary(next + 1, pass).toFloat()
            }
        }
        return 1f
    } else {
        var fail = guess
        var step = step0
        while (fail < hi) {
            val next = min(hi, fail + step)
            if (fits(next)) return binary(fail + 1, next).toFloat()
            fail = next
            step *= 2
        }
        return null
    }
}

/** 粗估尺子：中文 / 全角按一个字宽、西文 0.55、空白 0.3（不依赖文字测量，单测的默认口径）。 */
internal object EstimatedNoteTextSizer : NoteTextSizer {
    override fun naturalWidth(text: String, fontPx: Float): Float = estimatedNoteTextWidth(text, fontPx)

    override fun fit(text: String, fontPx: Float, widthPx: Float, maxLines: Int): NoteTextFit =
        noteTextFit(text, widthPx, fontPx, maxLines)
}

/**
 * 文字测量缓存：同一句话、同一字号、同一宽度反复问，只真量第一次。
 *
 * 为什么必须有：布点会给一条批注枚举几十个候选位置，每个候选都问一遍「整句多宽」
 * 「这么宽能放几个字」。实测一页 10 条批注会问 3886 次，而 Compose 的文字测量默认只缓存
 * 少数几条，等于每次都真排版，一页就要 2～4 秒。
 *
 * 缓存键只放**测量真正依赖的东西**：文字、字号位模式、宽度位模式、行数上限。
 * 键按浮点原样取，不按整数取整，避免两个相邻宽度被并成一个而改变折行结果；
 * `EngineNoteTextSizer.fit` 本来就把宽度取整后再量，所以同一整数宽度的重复询问照样命中。
 * 条目超上限就整体清空，不做 LRU——清空是 O(1)，
 * 而且纯函数重算一遍也还是同一个值。
 */
internal class CachingNoteTextSizer(
    /** 真排版尺子：并行布点时每条批注各包一层自己的缓存，共用的只有这把纯函数尺子。 */
    val delegate: NoteTextSizer,
    private val maxEntries: Int = 4096,
) : NoteTextSizer {

    private data class NaturalKey(val text: String, val fontBits: Int)

    private data class FitKey(val text: String, val fontBits: Int, val widthBits: Int, val maxLines: Int)

    private data class WidthKey(val text: String, val fontBits: Int, val widthBits: Int)

    private data class MinWidthKey(val text: String, val fontBits: Int, val lines: Int)

    private val natural = HashMap<NaturalKey, Float>(64)
    private val fits = HashMap<FitKey, NoteTextFit>(128)
    private val minWidths = HashMap<MinWidthKey, Float>(16)

    /** 同一宽度下「整句放得下」的结果：与 maxLines 无关（只要不比它小），可跨容量复用。 */
    private val completeFits = HashMap<WidthKey, NoteTextFit>(128)

    /** 真排版次数与耗时（真机计时用：这是布点里最贵的一笔，量清楚才知道该优化哪）。 */
    var realFits: Int = 0
        private set
    var realFitNanos: Long = 0L
        private set

    fun resetStats() {
        realFits = 0
        realFitNanos = 0L
    }

    override fun naturalWidth(text: String, fontPx: Float): Float {
        val key = NaturalKey(text, fontPx.toRawBits())
        natural[key]?.let { return it }
        val value = delegate.naturalWidth(text, fontPx)
        if (natural.size >= maxEntries) natural.clear()
        natural[key] = value
        return value
    }

    override fun fit(text: String, fontPx: Float, widthPx: Float, maxLines: Int): NoteTextFit {
        val key = FitKey(text, fontPx.toRawBits(), widthPx.toRawBits(), maxLines)
        fits[key]?.let { return it }
        val wide = WidthKey(text, fontPx.toRawBits(), widthPx.toRawBits())
        completeFits[wide]?.let { if (it.lines <= maxLines) return it }
        val mark = TimeSource.Monotonic.markNow()
        val value = delegate.fit(text, fontPx, widthPx, maxLines)
        realFits++
        realFitNanos += mark.elapsedNow().inWholeNanoseconds
        if (value.shownChars >= value.totalChars) {
            if (completeFits.size >= maxEntries) completeFits.clear()
            completeFits[wide] = value
        }
        if (fits.size >= maxEntries) fits.clear()
        fits[key] = value
        return value
    }

    override fun minWidthForLines(text: String, fontPx: Float, maxWidth: Float, maxLines: Int): Float {
        if (maxWidth <= 1f || maxLines < 1) return maxWidth
        val key = MinWidthKey(text, fontPx.toRawBits(), maxLines)
        minWidths[key]?.let { return minOf(it, maxWidth) }
        val found = noteMinWidthForLinesOrNull(this, text, fontPx, maxWidth, maxLines) ?: return maxWidth
        if (minWidths.size >= maxEntries) minWidths.clear()
        minWidths[key] = found
        return minOf(found, maxWidth)
    }

    // 字体盒高与升部与文字无关、每页只问一次（布点建 [NoteMetrics] 时），直接透传不缓存。
    override fun fontBoxPx(fontPx: Float): Float? = delegate.fontBoxPx(fontPx)
    override fun fontAscentPx(fontPx: Float): Float? = delegate.fontAscentPx(fontPx)
}

/**
 * 候选框相对锚点的方向（2026-12-08 用户定口：**方向是结果，不是标签**）。
 *
 * 只有上、右、下、左四个方向参与排序；枚举里的四个斜向只是「框落在原文斜上方 / 斜下方」
 * 的**几何描述**，不再是候选方向，也不带任何名次（2026-12-07 定稿后它们只用于分类）。
 */
internal enum class NoteSide {
    /** 框落在锚点末行右侧（横向完全在原文右边）。 */
    RIGHT,

    /** 框落在末行首字右移一个汉字之后的右下方（几何描述）。 */
    BELOW_RIGHT,

    /** 框落在同一个横向基准的右上方（几何描述）。 */
    ABOVE_RIGHT,

    /** 框落在末行末字左移一个汉字之后的左下方（几何描述）。 */
    BELOW_LEFT,

    /** 框落在同一个横向基准的左上方（几何描述）。 */
    ABOVE_LEFT,

    /** 正下方（横向压住锚点）。 */
    BELOW,

    /** 正上方（横向压住锚点）。 */
    ABOVE,

    /** 框落在锚点末行左侧（横向完全在原文左边）。 */
    LEFT,

    /** 归不进以上方向（兜底）。 */
    OTHER,
}

/**
 * 家族判定：「这个 side 属不属于右 / 左 / 角 / 上家族」的问题在候选生成、名次、引线布线
 * 十几处都在问，过去每处各自手写一串 `side == A || side == B || …`，改一处口径容易漏掉
 * 其他处。收拢成一份定义，接收者允许 null（布线侧的退化调用）。
 */
private val NoteSide?.isCornerFamily: Boolean
    get() = this == NoteSide.ABOVE_RIGHT || this == NoteSide.BELOW_RIGHT ||
        this == NoteSide.ABOVE_LEFT || this == NoteSide.BELOW_LEFT

/** 右家族：正右、右下、右上。 */
private val NoteSide?.isRightFamily: Boolean
    get() = this == NoteSide.RIGHT || this == NoteSide.BELOW_RIGHT || this == NoteSide.ABOVE_RIGHT

/** 左家族：正左、左下、左上。 */
private val NoteSide?.isLeftFamily: Boolean
    get() = this == NoteSide.LEFT || this == NoteSide.BELOW_LEFT || this == NoteSide.ABOVE_LEFT

/**
 * 上家族：正上、左上、右上（布线顺序里「上方的框先画」按它）。
 * 滑动端的名次重算（[slideWithinBlank]）也共用：只有落在原文上方的框才扣框底那段看不见的行距。
 */
internal val NoteSide?.isAboveFamily: Boolean
    get() = this == NoteSide.ABOVE || this == NoteSide.ABOVE_LEFT || this == NoteSide.ABOVE_RIGHT

/**
 * 透明框「框边贴正文」那一侧的不可见内缩：只有四个斜角 + 正右 + 正左有；
 * 正上 / 正下的近侧是竖直引线空档，不是内缩。
 *
 * 候选生成（[noteCandidates] 的 `add`）与滑动端的名次重算（[slideWithinBlank]）
 * 共用这一个口径：透明框里那层看不见的内缩不算距离（见 [visibleGap]）。
 */
internal fun noteNearPad(side: NoteSide?, metrics: NoteMetrics): Float =
    if (side.isCornerFamily || side.isRightFamily || side.isLeftFamily) metrics.nearInset else 0f

/**
 * 布点用的**锚点几何**：判断「框落在原文的哪一侧」只需要这几个数。
 *
 * 方向的定义（2026-12-08 用户定口）：
 *
 * - **每次尝试摆放时现算**，不由「生成它的是哪一族」指定；
 * - 框滑动到新位置之后，**按新位置重新算**——
 *   名字、坐标、引线三者同源，不会再出现「画在右上、却按正右取值」。
 *
 * [glyphs] 是选区的逐字墨迹：上下摆法要把框的横向中心对准**离框最近的那个字**。
 */
internal data class NoteAnchorGeometry(
    /**
     * 选区首行的**字墨迹**上边：框底在它上面 ⇒ 正上方。
     *
     * 2026-12-09 用户定口：判方向一律按字墨迹，不按行盒。行盒上下各带半段行距，
     * 框落在行距里时按行盒会判成「压住这一行」，方向、引线出口整条跟着翻身
     * （真机「面对面」：明明在字下面 7px，却被判成正右）。
     */
    val firstInkTop: Float,
    /** 选区末行（基准行）的**字墨迹**下边：框顶在它下面 ⇒ 正下方。 */
    val baseInkBottom: Float,
    /** 基准行的竖直中线：上下都沾一点时按框心在它的哪边判上 / 下。 */
    val baseRowCenterY: Float,
    /** 「右上 / 右下」的横向基准：首字墨迹左缘右移一个汉字。 */
    val cornerRightX: Float,
    /** 「左上 / 左下」的横向基准：末字墨迹右缘左移一个汉字。 */
    val cornerLeftX: Float,
    val firstGlyphLeft: Float,
    val lastGlyphRight: Float,
    /** 选区逐字墨迹（页坐标）：只用来给上下摆法找「最近的那个字」。 */
    val glyphs: List<Rect> = emptyList(),
) {
    /** 框 [rect] 相对原文的方向（每次摆放 / 每次挪动都重算）。 */
    fun sideOf(rect: Rect): NoteSide {
        if (rect.bottom <= firstInkTop + NOTE_GEOM_EPS) {
            return when {
                // 2026-12-16 用户定口：两侧都能与原文横向错开 1rem 时按右侧突出记左上。
                rect.right <= cornerLeftX + NOTE_GEOM_EPS -> NoteSide.ABOVE_LEFT
                rect.left >= cornerRightX - NOTE_GEOM_EPS -> NoteSide.ABOVE_RIGHT
                else -> NoteSide.ABOVE
            }
        }
        if (rect.top >= baseInkBottom - NOTE_GEOM_EPS) {
            return when {
                rect.right <= cornerLeftX + NOTE_GEOM_EPS -> NoteSide.BELOW_LEFT
                rect.left >= cornerRightX - NOTE_GEOM_EPS -> NoteSide.BELOW_RIGHT
                else -> NoteSide.BELOW
            }
        }
        if (rect.right <= firstGlyphLeft + NOTE_GEOM_EPS) return NoteSide.LEFT
        if (rect.left >= lastGlyphRight - NOTE_GEOM_EPS) return NoteSide.RIGHT
        return if (rect.center.y <= baseRowCenterY) NoteSide.ABOVE else NoteSide.BELOW
    }

    /**
     * 离 [x] 最近的锚点字的**字心**（上下摆法的横向基准）；没有逐字几何时返回 `null`。
     *
     * 取字心而不是「选区左缘」：框的横向中心对准它要指的那个字，读者才看得出这条旁注
     * 说的是哪一个字（2026-12-08 用户定口：x 坐标必须有规律，不许由空白边界拍出来）。
     */
    fun nearestGlyphCenterX(x: Float): Float? =
        glyphs.minByOrNull { abs(it.center.x - x) }?.center?.x
}

/**
 * 引线末段短于这个长度时画不下箭头（px）：只决定**引线形状**（按规则第 11 条省掉末折）。
 *
 * 2026-12-12 起它不再是布点门槛：正上 / 正下必须留满 1rem，留不出就淘汰这一格，
 * 不会再有「贴着字硬塞」的位置。
 */
internal fun noteShortTailPx(lineH: Float): Float =
    max(lineH * NOTE_ARROW_UNDRAWABLE_LINES, 10f)

/**
 * 一条批注的一个候选框（纯几何）。
 *
 * 字段只服务两件事：**排序**（名次距离 → 方向 → 引线走廊 → 折行 → 覆盖原文）
 * 与**落位**（[rect] 是最终框）。排序口径见 [notePlacementOrder]。
 */
internal data class NoteCandidate(
    val annotationId: Long,
    /** 候选框本身（已按行数定好高）。 */
    val rect: Rect,
    /**
     * 框里**真正落墨**的那一块（见 [NoteMetrics.solidRect]）：带底色 / 边框时等于 [rect]，
     * 透明框上下各收掉自己的行距。批注之间让位、按距离比较都用它——行距里什么都不画，
     * 不该替一条不存在的框白占地方（2026-12-08 用户定口）。
     */
    val solid: Rect = rect,
    /** 这个候选来自哪块空白：宽度 / 高度都是从它里面扣出来的。 */
    val freeRect: Rect,
    /** 候选框占几行（1 起）。 */
    val lines: Int,
    /** 整句在这一框里放得下。 */
    val complete: Boolean,
    /** 折行后实际能显示的字数（不含换行符）。 */
    val shownChars: Int,
    /**
     * 生成这个候选时框相对原文的方向：**只在没有 [anchor] 的手搓候选里**直接使用。
     *
     * 实际方向由 [side] 按框当前的位置现算（见 [NoteAnchorGeometry]）。
     */
    private val fixedSide: NoteSide = NoteSide.OTHER,
    /** 第几环：0 = 直接相邻，1 = 隔 1 行，依此类推。 */
    val ring: Int,
    /** 框到锚点墨迹的边到边最短距离。 */
    val distance: Float,
    /**
     * 排序用的距离（缺省 = [distance]）。
     *
     * 竖直相邻、近侧不足 1rem 的「贴着字放」在空白里其实推得出 1rem 时按 1rem 计
     * （2026-12-09 用户定口）：段间距 / 宽行距让出来的空白，不该永远输给离字 3px 的斜角。
     * 框本身不动，只有名次按这个值比。
     */
    val rankDistance: Float = distance,
    /**
     * 名次里**按行计的退路**（贴着字、只能画最小箭头，或上方被挤多折一行；见 `noteCandidates`
     * 的 `rankDistance`）。生成与沿空白滑动两处都要带上它——否则被挪远的「退路」会凭
     * 原始距离重新抢先（真机「变化呢？」：滑到左上角后自称 33px，把本行右侧 77px 的一行位挤掉）。
     */
    val retreatLines: Int = 0,
    /**
     * 锚点自己那一行有没有**一行放下这条批注**的侧边空档（生成期事实，见 `noteCandidates`
     * 的 `sideOneLine`）：上方位置有它就算「退路」（按多一行计），没有它则扣掉框底那段
     * 看不见的行距（[NoteMetrics.verticalBottomLead]）。滑动端的名次重算（[slideWithinBlank]）
     * 同一口径，所以要随候选带上。
     */
    val sideOneLine: Boolean = false,
    /**
     * 这个候选用哪一档留白（2026-10-24 用户定口）：
     * [NOTE_MARGIN_TIER_PREFERRED] = 四周 1rem（正上 / 正下与正侧）；[NOTE_MARGIN_TIER_FAR_MIN] = 远侧收 0.1em。
     * 四个斜向的上下近侧固定 2px，不随档位变化。
     *
     * 排序时它排在方向名次之后：同一个方向上，空间够就先要 1rem，不够才要细缝。
     */
    val marginTier: Int = NOTE_MARGIN_TIER_PREFERRED,
    /**
     * 滑进空白时的横向**硬下限 / 上限**（`-∞ / +∞` = 不限）。
     *
     * 框与基准行并排（纵向相交）、整个人在行的右 / 左侧时，近侧那 1rem 是硬约束：落进空白后
     * 还会为「离锚点更近」横向滑动，滑动不许把这 1rem 吃掉（2026-12-09 真机「尝试」：
     * 框本来在行末 1rem 处，滑动把它贴到句号旁只剩 2px，看着像没有空隙）。
     */
    val nearFloorX: Float = Float.NEGATIVE_INFINITY,
    val nearCeilX: Float = Float.POSITIVE_INFINITY,
    /**
     * 这个候选是从**哪一行**生成的（`lines` 的行下标）。
     *
     * 引线落点**不再**跟着它走（2026-10-25 用户改口）：布线时按「框离选区开头近还是离末尾近」
     * 另挑一头，见 [noteArrowRow]。它只剩逐字几何量不出来时的兜底。
     */
    val anchorRow: Int = -1,
    /**
     * 规则 4 的横向走廊够不够画 L 形引线（这一侧要留 1rem）。
     *
     * 不够时仍可用（引线退成更短的横段或直连），只是排在同一档里 `true` 的后面。
     * 只有竖直相邻（正上 / 正下及其斜向）的候选会判，其余恒 `true`。
     * 近侧空档够 1rem 的「包含」候选同样算够（竖直引线从中线扎进去）。
     */
    val corridorEnough: Boolean = true,
    /**
     * 这个框是**贴着原文**放的（近侧不足 1rem），靠「页边距里的 L」画引线（规则 4 的唯一例外）：
     * 原文贴行首 / 行末，框靠页边距那一头伸出了一个走廊宽，引线在那一侧竖下去、再横着停在
     * 端字行盒朝页边那一侧的边框上（横段不侵进行盒，2026-12-22 用户定口）。
     *
     * 不做例外时，贴着放的竖直相邻候选一律不要——那几像素的缝里画不下箭头。
     */
    val snugMargin: Boolean = false,
    /** 锚点几何：方向按框当前的位置现算的输入；手搓候选没有它时退回 [fixedSide]。 */
    val anchor: NoteAnchorGeometry? = null,
) {
    /**
     * 框相对原文的方向：**每次摆放时**按框当时的位置定（2026-12-08 用户定口）。
     *
     * 框因为竞争失败被让位、沿空白滑动、同一行的框被挪到竖直中线之后，这里都跟着变——
     * 不会拿「生成它时那一族」的名字去给新位置取值。
     */
    val side: NoteSide get() = anchor?.sideOf(rect) ?: fixedSide

    /**
     * 四个斜向（右上 / 右下 / 左上 / 左下）。
     *
     * 斜向的横向近侧先留 1rem（2026-10-31 用户定口，见 `cornerNearPadX`），压缩档只在
     * 换来更少折行 / 更完整的句子时才生成，所以「最近的那个就是 1rem 那个」；
     * 纵向固定 2px（那一个字是给 L 形引线留的横向走廊），留白档在这一侧不参与先后。
     * 正上 / 正下 / 正左 / 正右 那一侧的 1rem 是给引线与箭头的空档，仍然优先保住。
     */
    val corner: Boolean
        get() = side.isCornerFamily

    /**
     * 两个候选框是否冲突：**落墨区**相交，或间距（横向 [marginX]、纵向 [marginY]）不足。
     *
     * 用 [solid] 而不是 [rect]：透明框的行距是空的，两条批注的墨迹隔着最小间距就不算冲突
     * （2026-12-08 用户定口「不能为不存在的框白占空间」）。
     */
    fun conflicts(other: NoteCandidate, marginX: Float = 0f, marginY: Float = marginX): Boolean =
        noteRectsConflict(solid, other.solid, marginX, marginY)
}

/**
 * 折行模拟：按 [noteCharWidth] 逐字累加，超过可用宽就换行，`\n` 强制换行。
 *
 * @param maxLines 这块空白最多能放几行（由空白高度算出）。
 */
internal fun noteTextFit(
    text: String,
    widthPx: Float,
    fontPx: Float,
    maxLines: Int,
): NoteTextFit {
    val total = text.count { it != '\n' }
    if (total == 0) return NoteTextFit(lines = 0, shownChars = 0, totalChars = 0)
    if (widthPx <= 0f || fontPx <= 0f || maxLines < 1) {
        return NoteTextFit(lines = Int.MAX_VALUE, shownChars = 0, totalChars = total)
    }
    if (text.isEmpty()) return NoteTextFit(lines = 1, shownChars = 0, totalChars = 0)
    val (needed, _) = wrapNoteText(text, widthPx, fontPx, Int.MAX_VALUE)
    val (_, shown) = wrapNoteText(text, widthPx, fontPx, maxLines)
    return NoteTextFit(
        lines = needed,
        shownChars = min(shown, total),
        totalChars = total,
    )
}

/** @return (用到第几行, 放得下的字数)；超过 [maxLines] 后停止累计。 */
private fun wrapNoteText(
    text: String,
    widthPx: Float,
    fontPx: Float,
    maxLines: Int,
): Pair<Int, Int> {
    var lines = 1
    var px = 0f
    var shown = 0
    for (ch in text) {
        if (lines > maxLines) break
        if (ch == '\n') {
            lines++
            px = 0f
            continue
        }
        val w = noteCharWidth(ch.code, fontPx)
        if (px + w > widthPx + 0.01f && px > 0f) {
            lines++
            px = 0f
            if (lines > maxLines) break
        }
        px += w
        shown++
    }
    return lines to shown
}

/**
 * 旁注样式：字号、字体、行距、内缩与横向 / 纵向留白（将来由「批注样式」设置页提供，D-29）。
 *
 * 比例全部以**旁注字号**为基准；字号与字体可以脱离正文单独设置，默认值只是推荐值，
 * 不是写死的常量。样式变化只影响旁注自己，不碰正文排版。
 *
 * @property fontPx 旁注字号（像素）。默认 = 正文主字号 × [NOTE_BUBBLE_FONT_RATIO]。
 * @property fontFamily 旁注字体（`null` = 不覆盖，沿用基础样式）；批注样式落地后从这里进来。
 * @property lineHeightRatio 行高 / 字号。
 * @property padEm 左侧内缩 / 字号（右侧默认相同，句末标点见 [NoteMetrics.rightPadFor]）。
 * @property marginXEm 与另一条旁注的横向最小距离 / 字号（障碍横向外扩固定 [NOTE_MIN_MARGIN_PX]）。
 * @property marginYEm 与障碍、与另一条旁注的纵向最小距离 / 字号。
 * @property sideGapRem 引线只能从框左 / 右侧横着出去时，与文字的距离 / 正文主字号（留给箭头）。
 * @property edgeEm 离屏幕边的距离 / 字号。
 */
internal data class NoteStyle(
    val fontPx: Float,
    val fontFamily: String? = null,
    val lineHeightRatio: Float = NOTE_BUBBLE_LINE_RATIO,
    val padEm: Float = NOTE_BUBBLE_PAD_RATIO,
    val marginXEm: Float = NOTE_MARGIN_X_EM,
    val marginYEm: Float = NOTE_MARGIN_Y_EM,
    val sideGapRem: Float = NOTE_SIDE_GAP_REM,
    val edgeEm: Float = NOTE_PAGE_EDGE_EM,
) {
    companion object {
        /** 默认样式：字号比正文小一号，其余按推荐比例；字体不覆盖（由调用方给跟随正文的那一族）。 */
        fun forBody(bodyPx: Float): NoteStyle =
            NoteStyle(fontPx = bodyPx.coerceAtLeast(1f) * NOTE_BUBBLE_FONT_RATIO)
    }
}

/**
 * 由 [NoteStyle] 算出的像素度量：一页只算一次，落位、绘制与「整句宽」估算共用。
 *
 * 这里是唯一把「字号 / 行距 / 内缩 / 留白」变成像素的地方，避免三处各写一套比例
 * （旧实现曾出现「文字框内缩按 0.35 算、落位按 0.7 算」这种对不上、Text 多折一行被截掉）。
 */
internal data class NoteMetrics(
    val style: NoteStyle,
    /**
     * 框有没有**看得见的底 / 边框**：有就整行行盒都是「实体」，没有时行距那一段是透明的。
     *
     * 只影响**放不放得下**（[lineCapacity]）与框能探出空白多少（[inkTopInset] / [inkHeight]）：
     * 框本身的高度、绘制与框与框之间的让位一律按整行行盒（那是批注自己的行距 = 默认间距）。
     * 读者关掉底色与边框后，行距里什么都不画，空白矮半行时不该判成「放不下」。
     */
    val framed: Boolean = true,
    /**
     * 旁注字体栈的**字形盒高**（ascent + descent，px）；null = 量不到，按常量近似。
     *
     * 有值时墨迹带按**半行距居中**算（CSS 2.2 §10.8.1，与落墨侧 [LineAligner.boxBaselineOffset]
     * 同式）：行盒顶到墨迹顶 = `(lineH − 盒高) / 2`，墨迹高 = 盒高。常量（顶 0.04em、高 0.95em）
     * 与字体无关，真实字形盒更低也更厚（霞鹜文楷盒高 ≈ 1.18em ⇒ 墨迹底距行盒顶 ≈ 1.28em，
     * 常量只给 0.99em），透明框按常量落位末行字会压进下一行正文的墨迹（真机 ch=373 id=6）。
     */
    val fontBoxPx: Float? = null,
    /**
     * 旁注字体的**升部**（px，正数）；null = 量不到（基线对齐回落旧口径，见 [baselineInset]）。
     */
    val ascentPx: Float? = null,
    /**
     * **正文主字号**（px）：引线通道 / 首选留白按它算（1rem，2026-12-25 用户定口）。
     *
     * 缺省按标准比例从旁注字号反推（[NOTE_BUBBLE_FONT_RATIO]）；调用方知道正文字号时要显式传入
     * （旁注字号可被读者单独调大 / 调小，反推会失真）。
     */
    val bodyPx: Float = style.fontPx / NOTE_BUBBLE_FONT_RATIO,
) {
    /** 旁注字号。 */
    val em: Float get() = style.fontPx

    /** 旁注行高：旁注自己排自己的，与正文行高无关。 */
    val lineH: Float get() = em * style.lineHeightRatio

    /** 一行**字墨迹**的高度（见 [NOTE_BUBBLE_INK_RATIO]；有 [fontBoxPx] 时即字形盒高）。 */
    val inkH: Float get() = fontBoxPx ?: em * NOTE_BUBBLE_INK_RATIO

    /** 框顶到首行字墨迹顶的那一小截（行盒顶上不落墨的部分，见 [NOTE_BUBBLE_INK_TOP_RATIO]）。 */
    val inkTopInset: Float
        get() = fontBoxPx?.let { (lineH - it) / 2f } ?: em * NOTE_BUBBLE_INK_TOP_RATIO

    /**
     * 框顶到首行**基线**的距离——基线对齐的锚（方案 §3.4：批注首 / 末行基线 = 锚定行基线）。
     * 可测面 = 半行距 + 升部（与落墨基线同式）；常量模式回落 `inkTopInset + inkH`
     * （旧口径 ≈ 基线位置，行为不变）。与 [inkH]（字形盒高）差一个降部：对齐拿 [inkH]
     * 当锚，批注文字会整体浮高一个降部（2026-12-24 真机缺陷）。
     */
    val baselineInset: Float
        get() = inkTopInset + (ascentPx ?: inkH)

    /** 一条批注占 [lines] 行时**字墨迹**的高度：首行整字，之后每多一行只多一段行距。 */
    fun inkHeight(lines: Int): Float = max(0, lines - 1) * lineH + inkH

    /**
     * 框 [rect] 里**真正落墨**的那一块：没有底色 / 边框时上下各收掉自己的行距，有则就是框本身。
     *
     * 竖直方向的一切判断（放不放得下、与原文的缝、方向、滑动）都用它——行距里什么都不画，
     * 不该白占地方；横向仍用框本身（左右内缩就是字与框边的距离，不是透明的）。
     */
    fun solidRect(rect: Rect, lines: Int): Rect =
        if (framed) {
            rect
        } else {
            Rect(rect.left, rect.top + inkTopInset, rect.right, rect.top + inkTopInset + inkHeight(lines))
        }

    /**
     * 透明框**底边**到末行字墨迹底边的那段看不见的行距（有底色 / 边框时为 0）。
     *
     * 框贴在空白下沿、又落在原文上方时，读者看到的字比框边多让出这一段；下方候选是框顶贴边，
     * 只让出 [inkTopInset]。只用于**名次**把这段看不见的空白扣掉，不改框高与落位。
     */
    val verticalBottomLead: Float
        get() = if (framed) 0f else max(0f, lineH - inkTopInset - inkH)

    /**
     * 可用高 [maxHeight] 最多能放几行（0 = 一行都放不下）。
     *
     * 带底色 / 边框：可见的框铺满整行行盒，一行要占 [lineH]；不带：框是透明的，
     * 行距那一段不占地方，一行只要 [inkH]（多行仍按 `(行数−1) × 行高 + 字墨迹`）。
     */
    fun lineCapacity(maxHeight: Float): Int =
        if (framed) {
            (maxHeight / lineH).toInt()
        } else if (maxHeight + NOTE_GEOM_EPS < inkH) {
            0
        } else {
            ((maxHeight - inkH) / lineH).toInt() + 1
        }

    /** 左侧内缩（绘制时文本块的左 padding）；右侧默认相同，句末标点见 [rightPadFor]。 */
    val padX: Float get() = em * style.padEm

    /** 默认两侧内缩合计；非对称内缩用 `padX + rightPadFor(text)`。 */
    val padTotal: Float get() = padX * 2f

    /** 标注与标注的横向最小距离（障碍横向外扩固定 [NOTE_MIN_MARGIN_PX]）。 */
    val marginX: Float get() = em * style.marginXEm

    /** 标注与障碍、与另一条标注之间的纵向最小距离。 */
    val marginY: Float get() = em * style.marginYEm

    /**
     * 引线横着出去那一侧 / 纵向的首选留白（1rem，按正文主字号）：候选先按它取位，不够才退到
     * [NOTE_MIN_MARGIN_PX]（横向）或 [marginY]（纵向）。非出线横向侧用 [farGap]（0.5em，旁注字号）。
     */
    val preferredMargin: Float get() = bodyPx * NOTE_PREFERRED_MARGIN_REM

    /** 背离正文那一侧的首选留白（横向）：0.5em。 */
    val farGap: Float get() = em * NOTE_FAR_GAP_EM

    /**
     * 有底色 / 边框时，远侧（非出线侧）与遇到的墨迹之间的最小横向空隙：0.5em。
     *
     * 2026-12-22 用户定口：批注有底色或边框时，批注与左右两侧各自遇到的墨迹
     * （正文 / 别条批注 / 图形）之间留 0.5em；空间不足时这个空隙可以缩小，直到 0。
     * 近侧（引线横着出去那一侧）仍按 [nearGapX]（1rem），不受这条影响；底色与边框都关掉
     * 时返回 0（维持现状）。区的开放边（页边距）没有墨迹，调用方也不对这个空隙。
     */
    val farInkGap: Float get() = if (framed) farGap else 0f

    /** 引线只能从框左 / 右侧横着出去时与文字的距离（1rem，按正文主字号；留给箭头）。 */
    val sideGap: Float get() = bodyPx * style.sideGapRem

    /**
     * 右侧内缩：句末标点时借标点自带的右侧空白收窄，其余情况与左侧相同。
     *
     * 只动**内缩**，不动文字测量：单行放得下时框宽 = 整句宽 + 左内缩 + 右内缩，
     * 右内缩变小只会让框变窄，文字内容宽仍是整句宽，不会因此多折一行；
     * 需要折行的长句则因此多出几个像素的可用宽。
     */
    fun rightPadFor(text: String): Float =
        if (noteEndsWithSentencePunctuation(text)) NOTE_MIN_MARGIN_PX else padX

    /**
     * 框边到框内文字、且**读者看不见**的那一层内缩：只有框透明（既没底色也没边框）时才存在。
     *
     * 有底色 / 边框时，框边本身就是眼下看得见的边界，[padX] 是框内的排版内边距，不是空白。
     */
    val nearInset: Float get() = if (framed) 0f else padX

    /**
     * 靠近正文那一侧的**可见空档**：正文墨迹到批注**看得见的那条边**的距离（2026-12-09 定口）。
     *
     * [sideGap] 量的是「正文墨迹 → 框边」：有底色 / 边框时框边就是读者看到的边，照旧 1rem；
     * 框透明时框边不可见，框里那层 [padX] 内缩是纯空白，读者看到的是 `sideGap + padX`
     * （1rem 再加 0.35em 旁注内缩）。后一种情况把内缩扣掉（[nearInset]），让批注的**字**离正文墨迹
     * 正好 [sideGap]，引线的横段也随之收短同样的 0.35em。
     *
     * 正右 / 正左与四角横向共用这一个值（[rightPadFor] 只决定框自身的右内缩与宽度，
     * 不再参与「离正文多远」）。
     */
    val nearGapX: Float get() = max(NOTE_MIN_MARGIN_PX, sideGap - nearInset)

    /** 标注离屏幕边的距离。 */
    val edge: Float get() = em * style.edgeEm

    companion object {
        /** 按正文主字号取默认样式。 */
        fun forBody(bodyPx: Float): NoteMetrics =
            NoteMetrics(NoteStyle.forBody(bodyPx), bodyPx = bodyPx.coerceAtLeast(1f))
    }
}

/**
 * 批注文字是否以句末标点收尾（跳过句末标点后的收尾引号 / 括号与空白）。
 *
 * 句号、感叹号这类全角标点的字形靠左，右侧本来就留了半格空白；框的右内缩
 * 再按普通字留 0.35em，视觉上右边会比左边空一截（2026-11-02 用户定口）。
 */
internal fun noteEndsWithSentencePunctuation(text: String): Boolean {
    var i = text.length - 1
    while (i >= 0 && text[i].isWhitespace()) i--
    if (i < 0) return false
    if (text[i] in NOTE_CLOSING_MARKS) {
        i--
        while (i >= 0 && text[i].isWhitespace()) i--
    }
    if (i < 0) return false
    return text[i] in NOTE_SENTENCE_END
}

/**
 * 一条批注在一块空白里最终的尺寸（字体 / 字号 / 行距 / margin 一起算出来的结果）。
 *
 * @property width 框宽（像素，含两侧内缩）。
 * @property lines 实际显示几行（受空白高度限制，可能少于整句所需行数）。
 * @property height 框高 = [lines] × [lineH][NoteMetrics.lineH]（批注自己的行距就是间距，不缩）。
 * @property shownChars 放得下几个字（整体带省略号时小于 [totalChars]）。
 * @property totalChars 整句字数（不计换行符）。
 */
internal data class NoteBoxSize(
    val width: Float,
    val lines: Int,
    val height: Float,
    val shownChars: Int,
    val totalChars: Int,
) {
    /** 整句都放得下。 */
    val complete: Boolean get() = totalChars > 0 && shownChars >= totalChars

    /** 至少能读 4 个字（整句不足 4 字时按整句）：再少就交给小图标。 */
    val readable: Boolean get() = lines > 0 && shownChars >= min(MIN_SHOWN_CHARS, totalChars)
}

/**
 * 算一条批注在给定空白里的最终尺寸（见 `docs/旁注布点与引线-实施方案.md` §3）。
 *
 * 顺序：整句所需宽度 → 可用宽够不够 → 够就单行并按文字宽收窄，不够才按可用宽折行
 * → 行数再受可用高限制。
 *
 * @param maxWidth 框可用的最大宽度（**已经扣掉** margin / 侧向间距 / 页面留白）。
 * @param maxHeight 框可用的最大高度（**已经扣掉**上下 margin）。
 * @param sizer 文字尺寸来源：默认粗估；UI 层传与绘制同源的实测（[rememberNoteTextSizer]）。
 */
internal fun noteBoxFit(
    text: String,
    metrics: NoteMetrics,
    maxWidth: Float,
    maxHeight: Float,
    sizer: NoteTextSizer = EstimatedNoteTextSizer,
    /**
     * 只保留「有可能整句放下」的候选（§5.1 的候选表只收整句折行放得下的位置）。
     *
     * 便宜的必要条件：整句字宽总和超过「每行可用宽 × 行数」时，怎么断行都装不下
     * （断行只会浪费，不会省宽）。这种候选连排版都不必做。真机上一页十条批注就是
     * 被这些候选的实测拖慢的。
     */
    completeOnly: Boolean = false,
    /** 右侧内缩；默认按句末标点自动收紧（见 [NoteMetrics.rightPadFor]）。 */
    padRight: Float = metrics.rightPadFor(text),
): NoteBoxSize {
    val content = text.trim()
    val total = content.count { it != '\n' }
    if (total == 0 || maxWidth <= 0f || maxHeight <= 0f) {
        return NoteBoxSize(0f, 0, 0f, 0, total)
    }
    val padTotal = metrics.padX + padRight
    val innerW = maxWidth - padTotal
    // 2026-10-26 用户定口：**一行放不下几个字时，不许再往竖里叠**——折出来的行数
    // 不得超过这一行能放下的字数（否则就成了又窄又高的竖条，读者要歪头看）。
    // 调用方只传整句候选，这种窄缝因此直接被放弃，改去更宽的空白。
    val charsPerLine = max(1, (innerW / metrics.em).toInt())
    val capacity = min(metrics.lineCapacity(maxHeight), charsPerLine)
    if (innerW <= 0f || capacity < 1) return NoteBoxSize(0f, 0, 0f, 0, total)

    val desired = sizer.naturalWidth(content, metrics.em)
    if (completeOnly && desired > 0f && desired > innerW * capacity + NOTE_GEOM_EPS) {
        return NoteBoxSize(0f, 0, 0f, 0, total)
    }
    // 整句一行放得下就不再让折行模拟复核：真实排版比「宽/字宽」更怕差一像素，
    // 实测尺子（[rememberNoteTextSizer]）已在整句宽里含了绘制侧的取整余量。
    // 硬换行不能走“整句一行”的快捷路径：naturalWidth 取各段最宽行，
    // 若只看宽度就会把多行批注压成 maxLines=1，造成完整文本被裁掉。
    // 非嵌入模式的 content 已先 trim()，首尾换行被忽略；内部换行仍须保留。
    val oneLine = desired > 0f && desired <= innerW + NOTE_GEOM_EPS && !content.contains('\n')
    // 整句放得下时框宽按**整句宽**落地，不再夹到 innerW：两者可能只差零点几像素
    // （[NOTE_GEOM_EPS] 内），夹到 innerW 会让绘制侧的实测尺子少算一个字。
    val width = (if (oneLine) desired else min(desired, innerW)) + padTotal
    val inner = width - padTotal
    // **只量一次**：maxLines 直接给容量。整句放得下时返回真实行数（不截断），放不下时返回
    // 容量行 + 可见字数——与「先量自然行数、再按 min(自然, 容量) 重量」完全等价。
    // 同一宽度下「整句放得下」的结果与容量无关，由 [CachingNoteTextSizer] 跨容量复用，
    // 所以一个宽度一辈子只排一次版（真机上这是布点里最大的一笔开销）。
    val fit = if (oneLine) {
        NoteTextFit(lines = 1, shownChars = total, totalChars = total)
    } else {
        sizer.fit(content, metrics.em, inner, capacity)
    }
    val lines = if (oneLine) 1 else fit.lines.coerceIn(1, capacity)
    // 2026-12-31 用户定口：折行时在行数不变的前提下尽量缩短宽度，不占满整片空白。
    // 只在确实发生软折行（整句宽放不下）且整句放得下时收窄；仍守住「行数不超过每行字数」。
    val softWrap = !oneLine && desired > innerW + NOTE_GEOM_EPS
    val fitInner = if (softWrap && fit.complete) {
        sizer.minWidthForLines(content, metrics.em, inner, lines).coerceAtMost(inner)
    } else {
        inner
    }
    return NoteBoxSize(
        width = fitInner + padTotal,
        lines = lines,
        height = lines * metrics.lineH,
        shownChars = min(fit.shownChars, total),
        totalChars = total,
    )
}

/**
 * 候选生成的范围：分批发给调用方，放不下才继续往外要。
 *
 * 一页十条批注时，旧实现会把整页每一行都枚举一遍（一条批注 ~380 个候选）。
 * 改成按批取：先 [NEAR]（本行相邻空间），再一圈一圈 [RINGS]。排序键不变，
 * 所以「取到一批就够」的结论与一次全量生成完全相同；每一圈先整句、放不下再补截断。
 */
internal enum class NoteCandidateScope {
    /** 全量（默认，测试与直接调用用这个）。 */
    ALL,

    /** 只算本行相邻空间：基准行 + 上下相邻行的正右 / 正左 / 正下 / 正上 / 斜向。 */
    NEAR,

    /** 跨行：只算 `ringFrom..ringTo` 这几圈（0 圈归 [NEAR]）。 */
    RINGS,
}

/**
 * 候选去重键（方向 + 留白档 + 取整坐标，各 13 位；页坐标 < 8192）。
 *
 * [noteCandidates] 的 `add` 用它把「同一块空白被不同极大矩形重复切出」产生的同落位候选
 * 只留一个。键只依赖候选自身存下的 fixedSide / marginTier / rect。
 */
internal fun noteCandidateDedupeKey(side: NoteSide, tier: Int, rect: Rect): Long {
    fun axis(v: Float): Long = v.roundToInt().toLong() and 0x1FFF
    return (side.ordinal.toLong() shl 55) or (tier.toLong() shl 52) or
        (axis(rect.left) shl 39) or (axis(rect.top) shl 26) or
        (axis(rect.right) shl 13) or axis(rect.bottom)
}

/**
 * 一条批注的候选框，按空白逐格生成（方案 §1.1）。
 *
 * **名次不在生成顺序里**：生成的候选一律交给 [notePlacementOrder]，按「名次距离 → 方向 →
 * 引线走廊 → 折行数 → 覆盖原文」比（2026-12-07 用户定稿的「距离优先」九条，见
 * `docs/旁注布点与引线-实施方案.md`）。`ring` 只服务「先取近处几圈、够了就停」的分批生成
 * （[NoteCandidateScope.NEAR] / [NoteCandidateScope.RINGS]），不再是名次阶梯的一档；
 * 范围只由「空白是否连成一片」决定。所有位置都**贴住锚点**：
 *
 * - **正右看留白**（2026-10-24 用户定口）：锚点末行右侧离版心右缘还有 **1rem 以上空白**
 *   就先试正右——代码行 / 标题行这类左对齐的短行右边本来就是空白区，段落中间的行也一样；
 *   整行顶到版心右缘的行也生成右页边距那一列，只是名次排在四个角之后（2026-10-27）。
 * - **右下 / 右上** 的横向基准是**末行第一个字向右一个汉字**；**左下 / 左上** 是
 *   **末行末字符向左一个汉字**。它们都不再贴整个选区的左右缘（§0.2）。
 *   这个「一个字」从**逐字墨迹**的首 / 末字量起（2026-11-29 用户定口，撤销 2026-10-28
 *   「按选区矩形量」的旧口径）：句末「。」的整字盒右缘比墨迹宽半格，按整字盒量会把框白推远。
 *   引线的 0.5em 收角仍按选区矩形量（引线规则第 4 条，见 [routeNoteArrow] 的 `cornerInk`），
 *   两把尺子分开；墨迹口径只会让横向走廊更宽，不会把引线挤没。
 * - 留白分两档（[NOTE_MARGIN_TIER_PREFERRED] / [NOTE_MARGIN_TIER_FAR_MIN]）：空间够时四周 1rem；
 *   不够只把**远离正文那一侧**收到 0.1em。**正上 / 正下**近侧的 1rem 是竖线引线空档，
 *   一律保留，推不出就不给这个方向；**四个斜向**近侧固定 2px——横向错开的那一个字才是
 *   L 形引线的走廊（2026-10-27 用户定口）。那块空白放得下 1rem 竖直引线时，贴着字的斜角
 *   只是「行距太窄画不出箭头」的退路：它照原位生成，但**名次按 1rem 计**（2026-12-09 用户定口），
 *   不再凭离字那几像素抢在正上 / 正下前面。
 *
 * 可用宽高从「包含该点的极大空闲矩形」里扣：空白已按**最小**留白（0.1em）切好，
 * 候选再按档位把首选留白补回去。
 *
 * @param otherRowLeft 同一页上**其他批注**在每一行的最左墨迹（行序 → x）。同一行有多条批注时，
 *   落在该行上方 / 下方的框要给左侧那条留出引线空档（见下方 `leftReserve`）。
 * @param contentRight **版心右缘**（页坐标）：锚点末行在这条线左边还留着 1rem 以上空白时，
 *   正右提到最前（规则第 3 条）。默认无上限 = 不做这个提前（单测与直接调用）。
 * @param contentLeft **版心左缘**（页坐标）：右侧没余地、但这一行左侧有明显缩进时，
 *   正左提到最前（规则第 4 条）。默认 `null` = 不做这个提前。
 * @param scope 生成范围：默认全量；布点时按 NEAR → RINGS（一圈一批）分批发。
 * @param ringFrom / @param ringTo 只在 [NoteCandidateScope.RINGS] 下生效：要生成第几圈到第几圈。
 */
internal fun noteCandidates(
    note: NoteInk,
    lines: List<NoteTextLine>,
    freeRects: List<Rect>,
    metrics: NoteMetrics,
    maxCandidates: Int = MAX_CANDIDATES_PER_NOTE,
    sizer: NoteTextSizer = EstimatedNoteTextSizer,
    charWidthPx: Float = metrics.em / NOTE_BUBBLE_FONT_RATIO,
    /** 同一行上其他批注在这一行的最左墨迹（按行号）：本行不是最左那条时，左上 / 左下要让过首字。 */
    otherRowLeft: Map<Int, Float> = emptyMap(),
    contentRight: Float = Float.MAX_VALUE,
    contentLeft: Float? = null,
    scope: NoteCandidateScope = NoteCandidateScope.ALL,
    ringFrom: Int = 1,
    ringTo: Int = Int.MAX_VALUE,
    /** 只生成「有可能整句放下」的候选：整句放不下的位置不进候选表。 */
    completeOnly: Boolean = false,
    /**
     * 每页共享的格子索引（见 [FreeRectIndex]）：布点时一页建一次、各批注的生成调用
     * 共享只读，省掉逐次建格的 ~25ms/次（真机实测）。`null` = 当场自建（单测与直接调用）。
     */
    rectIndex: FreeRectIndex? = null,
): List<NoteCandidate> {
    val text = note.text.trim()
    if (text.isEmpty() || note.rects.isEmpty() || lines.isEmpty() || freeRects.isEmpty()) return emptyList()
    // 空白表切格：columnRects / bandRects 每次调用不再整表过滤（见 [FreeRectGrid]）。
    val freeGrid = if (rectIndex != null) {
        FreeRectGrid(rectIndex)
    } else {
        FreeRectGrid(FreeRectIndex(freeRects))
    }
    val total = text.count { it != '\n' }
    if (total == 0) return emptyList()
    val anchor = rectUnion(note.rects)
    // 正上 / 正下的 1rem 从**这一行里这条批注自己的字墨迹**量起（2026-12-09 用户定口）：
    // 整行的 [NoteTextLine.inkTop] / [NoteTextLine.inkBottom] 取的是全行最高 / 最低的那个字，
    // 批注压着矮一些的字时，「1rem」会变成 1rem + 二十像素，恰好只比「贴着字的斜角按 1rem
    // 计名次」多 1px——两个主题各赢一次，同一个词一会儿正上方、一会儿左上方
    // （真机「小幅度」）。摆放与距离、推缝本来都按选区墨迹，这里统一同一把尺子。
    val noteRowInk = note.arrowInk.ifEmpty { note.rects }
    fun selectionInkTopOf(r: NoteTextLine): Float = noteRowInk
        .filter { it.bottom > r.rect.top + NOTE_GEOM_EPS && it.top < r.rect.bottom - NOTE_GEOM_EPS }
        .minOfOrNull { it.top } ?: r.inkTop
    fun selectionInkBottomOf(r: NoteTextLine): Float = noteRowInk
        .filter { it.bottom > r.rect.top + NOTE_GEOM_EPS && it.top < r.rect.bottom - NOTE_GEOM_EPS }
        .maxOfOrNull { it.bottom } ?: r.inkBottom
    val noteRows = noteRowsBottomUp(note.rects, lines)
    if (noteRows.isEmpty()) return emptyList()
    val base = noteRows.first()
    val first = noteRows.last()
    val baseRow = lines[base]
    val firstRow = lines[first]

    val marginY = metrics.marginY
    val preferred = metrics.preferredMargin

    /**
     * 锚点自己那一行的右侧（或左侧）空档能不能**一行**放下这条批注（规则 3「短行的右侧空白」）。
     *
     * 2026-12-09 用户定口（真机「变化呢？」）：短行右边明明就空着一整行，四字批注却被塞进
     * 上一行与本行之间的行距里折成两行，既读着别扭，又占掉了相邻那条长批注的引线走廊。
     * 以后短行有能一行放下的侧边空档时，行距里贴着字的上下位置就算「退路」，名次按多一行计。
     *
     * 只认版心内的空档（不把页边距那一列算进来）：页边距是另一档候选，靠距离自己决定。
     */
    val sideOneLine: Boolean by lazy {
        // 多行选区不套这条：框落在整个选区上方 / 下方才是它的「本行」，末行右侧那块空档
        // 与选区开头并不相邻（真机多行注释「想法」仍要落在选区上面）。
        if (first != base) {
            false
        } else {
            fun fits(width: Float): Boolean {
                if (width <= 1f) return false
                val size = noteBoxFit(
                    text,
                    metrics,
                    width,
                    metrics.lineH * 1.5f,
                    sizer,
                    completeOnly,
                    metrics.rightPadFor(text),
                )
                return size.complete && size.lines <= 1
            }
            // 只认**这一行旁边真有空白**（空白矩形与这一行的墨迹纵向相交），并按版心右缘封顶：
            // 页边距那一列虽然也能放下，但那是另一档候选，不能拿来把行距里的位置算成退路。
            // 也不可从 contentRight 硬推「右边应该有空」——中间可能隔着图 / 表格 / 另一条批注。
            val leftEdge = contentLeft ?: lines.minOf { it.rect.left }
            freeRects.any { f ->
                val meetsRow = f.top <= baseRow.inkBottom - NOTE_GEOM_EPS &&
                    f.bottom >= baseRow.inkTop + NOTE_GEOM_EPS
                if (!meetsRow) {
                    false
                } else {
                    val rightBlank = f.left >= baseRow.inkRight - NOTE_GEOM_EPS &&
                        fits(minOf(f.right, contentRight) - maxOf(f.left, baseRow.inkRight + metrics.nearGapX))
                    val leftBlank = f.right <= baseRow.inkLeft + NOTE_GEOM_EPS &&
                        fits(minOf(f.right, baseRow.inkLeft - metrics.nearGapX) - maxOf(f.left, leftEdge))
                    rightBlank || leftBlank
                }
            }
        }
    }

    /**
     * 规则第 6 条的「分割行」：左右都顶满版心的行把上下空白切断，范围到此为止。
     *
     * 2026-10-27 用户定口：**不再按 p 段落截断**（段的规则已删）。范围只由空白是否连成
     * 一片决定——相邻行没顶满版心就能继续往外走，跨过段落边界也可以。
     */
    fun spansContent(row: NoteTextLine): Boolean {
        val leftEdge = contentLeft ?: lines.minOf { it.rect.left }
        val rightEdge = if (contentRight < Float.MAX_VALUE / 2f) {
            contentRight
        } else {
            lines.maxOf { it.rect.right }
        }
        return row.rect.left - leftEdge < preferred && rightEdge - row.rect.right < preferred
    }

    // 基准行不挡扩展：它自己就是锚点所在行。向上下扩展时，只看**要纳入的那一行**
    // 是否顶满版心——顶满就是分割行，范围到此为止。
    var runStart = first
    while (runStart > 0 && !spansContent(lines[runStart - 1])) {
        runStart--
    }
    var runEnd = base
    while (runEnd + 1 < lines.size && !spansContent(lines[runEnd + 1])) {
        runEnd++
    }
    // 满行只切断**正文区内的**空白：它右边 / 左边的页边距那一列仍然是连通的，
    // 正文区里放不下整句时，允许沿这条侧边空白再往外看一行——那里常常是上一行 / 下一行
    // 行尾留下的一大块空白（2026-11-22 用户指出真机「函数」：隔一条满行的上方明明有一整行长空白，
    // 批注却在窄页边距列里折成「函数…」）。**只跨一条满行，且跨过去那一行本身不能又是满行**，
    // 再多就是真的隔开了，仍按规则第 6 条处理。
    //
    // 只给「行侧真有一块空白」的行开口（空白要伸进正文区，不是只剩远处那条页边距窄列）；
    // 否则满行照旧把范围切死——这也是 [a full width line cuts the usable range] 的旧口径。
    fun hasSideBlank(row: NoteTextLine): Boolean {
        val rightEdge = if (contentRight < Float.MAX_VALUE / 2f) {
            contentRight
        } else {
            lines.maxOf { it.rect.right }
        }
        val leftEdge = contentLeft ?: lines.minOf { it.rect.left }
        return freeRects.any { f ->
            f.top < row.rect.bottom - NOTE_GEOM_EPS &&
                f.bottom > row.rect.top + NOTE_GEOM_EPS &&
                f.height >= metrics.lineH * 0.9f &&
                (
                    (f.left < rightEdge - preferred && f.right > row.rect.right + preferred) ||
                        (f.right > leftEdge + preferred && f.left < row.rect.left - preferred)
                    )
        }
    }
    if (runStart > 0 && spansContent(lines[runStart - 1]) &&
        runStart - 2 >= 0 && !spansContent(lines[runStart - 2]) &&
        hasSideBlank(lines[runStart - 2])
    ) {
        runStart -= 2
    }
    if (runEnd + 1 < lines.size && spansContent(lines[runEnd + 1]) &&
        runEnd + 2 < lines.size && !spansContent(lines[runEnd + 2]) &&
        hasSideBlank(lines[runEnd + 2])
    ) {
        runEnd += 2
    }
    val charW = max(charWidthPx, 1f)
    val baseGlyphs = note.rects
        .filter { nearestLineIndex(it, lines) == base }
        .sortedBy { it.left }
    val firstGlyph = baseGlyphs.firstOrNull() ?: note.rects.minByOrNull { it.left } ?: return emptyList()
    val lastGlyph = baseGlyphs.lastOrNull() ?: note.rects.maxByOrNull { it.right } ?: return emptyList()
    // 「首字符右移一个汉字」/「末字符左移一个汉字」：斜向摆法的横向基准（§0.2）。
    // 2026-10-25 用户定口：**左上 / 左下看末行末字再往左一个字**，不是末字的左缘——
    // 框的右缘只有落在它左边，才叫「左上 / 左下」；越过它就是「正上方 / 正下方」。
    //
    // 2026-11-29 用户定口（撤销 2026-10-28「按选区矩形量」）：这一个字从**逐字墨迹**的首 / 末字
    // 量起。「。」的整字盒右缘比墨迹宽半格，按整字盒量会把框白推远一截（斜体末尾更明显）。
    // 引线 0.5em 收角仍按选区矩形量（引线规则第 4 条，见 [routeNoteArrow] 的 cornerInk），
    // 两把尺子分开；按墨迹摆框只会把横向走廊放宽，不会把引线挤没。
    val baseInk = note.arrowInk
        .filter { nearestLineIndex(it, lines) == base }
        .sortedBy { it.left }
    val firstInk = baseInk.firstOrNull() ?: firstGlyph
    val lastInk = baseInk.lastOrNull() ?: lastGlyph
    val cornerRightX = firstInk.left + charW
    val cornerLeftX = lastInk.right - charW

    val out = ArrayList<NoteCandidate>()
    val seen = HashSet<Long>()

    /**
     * 这一行左侧那条批注的**引线空档**（2026-10-24 用户定口）：
     *
     * 同一行有多条批注时，框落在这一行**上方 / 下方**（右下 / 右上 / 正下 / 正上）时，
     * 左缘不得越过**左侧那条批注第二个字的左缘**——也就是它第一个字的下方（或上方）必须空着，
     * 好让左侧那条的引线从那一格里接进首字。左侧那条不在这一行时不设限。
     *
     * @return 框左缘的下界；`null` = 这一行没有更靠左的批注，照常取位。
     */
    fun leftReserve(rowIndex: Int): Float? {
        val otherLeft = otherRowLeft[rowIndex] ?: return null
        // 第二个字的左缘 = 首字左缘 + 一个汉字；只有它仍在本条起点左边时才需要留空。
        val second = otherLeft + charW
        return if (second <= firstGlyph.left + NOTE_GEOM_EPS) second else null
    }

    /**
     * 这条批注在 [rowIndex] 这一行是否贴行首 / 行末（2026-11-23 用户定口：行首 / 行末的上下例外）。
     *
     * 只有**选区自己覆盖的行**才认：别的行是「隔行」的空白，框本来就不贴正文，
     * 那里也不需要这条例外。逐行缓存，一份候选里同一条批注会问好几次。
     */
    val marginSideCache = HashMap<Int, Int>(4)
    fun marginSideOf(rowIndex: Int): Int =
        marginSideCache.getOrPut(rowIndex) {
            if (rowIndex in noteRows) noteRowMarginSide(note.rects, lines, rowIndex, charW) else 0
        }

    /** 这一行选区贴边那一侧的走廊（[noteMarginLegPx]），量的是这一行的选区墨迹。 */
    fun marginGlyphs(rowIndex: Int): List<Rect> =
        note.rects.filter { nearestLineIndex(it, lines) == rowIndex }

    /**
     * 这块空白伸得到页边距那条走廊吗（2026-11-23 用户定口：行首 / 行末的上下例外）。
     *
     * 伸不到就不认这条例外：近侧仍旧外推 1rem，这个方向宁可不用，也不留一条画不出箭头的
     * 两像素竖缝。**只管「空白够不够深」，不管框多宽**——框宽要等量完字才知道，
     * 那一步由 [corridorLeft] 接手。
     *
     * @param farX 远侧留白（[farExtraX]）：框的右 / 左缘离空白边还差这一截。
     */
    fun marginCorridor(f: Rect, rowIndex: Int, marginSide: Int, farX: Float): Boolean {
        if (marginSide == 0) return false
        val glyphs = marginGlyphs(rowIndex)
        if (glyphs.isEmpty()) return false
        val leg = noteMarginLegPx(metrics.lineH)
        return if (marginSide > 0) {
            glyphs.maxOf { it.right } + leg <= f.right - farX + NOTE_GEOM_EPS
        } else {
            glyphs.minOf { it.left } - leg >= f.left + farX - NOTE_GEOM_EPS
        }
    }

    /**
     * 例外档的落点：把框靠页边距那一头**伸进页边空白**（伸出一个 [noteMarginLegPx]），
     * 好让 L 形引线在框边与字侧之间竖着走（2026-11-23 用户定口）。
     *
     * 只在框本来够不着页边空白的走廊时才挪：宽框本来就伸到那外面，仍按选区左缘对齐，
     * 不必为了「凑够走廊」把整条框往一边挪。
     *
     * 挪完仍要**横向压住这一行选区的边**（框左缘在选区右缘左边 / 框右缘在选区左缘右边）：
     * 整块落到选区外侧就是「正右 / 正左」，不该借这条例外。
     *
     * @param lo / @param hi 框左缘的可用区间（与 [emitUpDown] 同一把尺子）。
     * @return 框左缘；`null` = 这块空白里挪不过去（这条例外用不了，调用方放弃这个候选）。
     */
    fun corridorLeft(
        marginSide: Int,
        width: Float,
        lo: Float,
        hi: Float,
        rowIndex: Int,
        aligned: Float,
    ): Float? {
        if (marginSide == 0) return null
        val glyphs = marginGlyphs(rowIndex)
        if (glyphs.isEmpty()) return null
        // 布线那一侧的走廊：竖段离字缘 (offset)，再加框边的 0.5 字收角余量 (pad)。
        val leg = noteMarginLegPx(metrics.lineH)
        val desired = if (marginSide > 0) {
            // 行末：框右缘伸出选区右缘；够不着才往右挪。
            val reach = glyphs.maxOf { it.right } + leg
            if (aligned + width >= reach - NOTE_GEOM_EPS) return aligned
            val left = reach - width
            if (left >= glyphs.maxOf { it.right } - NOTE_GEOM_EPS) return null
            left
        } else {
            // 行首：框左缘伸出选区左缘；够不着才往左挪。
            val reach = glyphs.minOf { it.left } - leg
            if (aligned <= reach + NOTE_GEOM_EPS) return aligned
            if (reach + width <= glyphs.minOf { it.left } + NOTE_GEOM_EPS) return null
            reach
        }
        if (desired < lo - NOTE_GEOM_EPS || desired > hi + NOTE_GEOM_EPS) return null
        return desired
    }

    /**
     * 横向远侧留白：首选档补到 0.5em，压缩档直接用空白已有的 2px。
     *
     * 空白按 [NOTE_MIN_MARGIN_PX] 外扩，所以首选档只需补 `farGap - 2px`。
     */
    fun farExtraX(tier: Int): Float =
        if (tier == NOTE_MARGIN_TIER_PREFERRED) max(0f, metrics.farGap - NOTE_MIN_MARGIN_PX) else 0f

    /** 纵向远侧留白：仍按原口径，首选 1rem、压缩 0.1em（用户只调了横向）。 */
    fun farExtraY(axisMin: Float, tier: Int): Float =
        if (tier == NOTE_MARGIN_TIER_PREFERRED) max(0f, preferred - axisMin) else 0f

    /**
     * 这块空白里这条批注**最少折几行**（按空白的最宽处量，不留额外边距）。
     *
     * 用来判「贴着字的那一格是不是被挤多折了一行」：同一块空白里明明一行放得下，
     * 折成两行的斜角就不该凭离字近十几像素排在前面（2026-12-09 用户定口）。
     * 一条批注在同一块空白里会生成十几个候选，按空白矩形缓存，量一次就够。
     */
    val blankBestLines = HashMap<Rect, Int>(8)
    fun bestLinesIn(f: Rect): Int = blankBestLines.getOrPut(f) {
        if (f.width <= 1f) {
            0
        } else {
            noteBoxFit(text, metrics, f.width, f.height, sizer, completeOnly, metrics.rightPadFor(text)).lines
        }
    }

    /**
     * 左右**只剩页边距**那一列时最多折两行——那一列本来就窄，再多折会折成竖条。
     *
     * 判据看框自己落在哪儿（不是看空白矩形）：框整个在版心右缘之外（或左缘之外）才算页边距列。
     * 短行尾部的空白、缩进让出的空白都不算页边距，那里可以放心折行。
     */
    fun marginColumnMaxHeight(f: Rect, boxLeft: Float, boxRight: Float): Float {
        val inRightMargin = contentRight < Float.MAX_VALUE / 2f &&
            boxLeft >= contentRight - NOTE_GEOM_EPS
        val inLeftMargin = contentLeft != null && boxRight <= contentLeft + NOTE_GEOM_EPS
        // 2.5 行高的上限：容量按整除算，正好 2 行高会因为浮点取整掉成 1 行。
        return if (inRightMargin || inLeftMargin) min(f.height, metrics.lineH * 2.5f) else f.height
    }

    /**
     * 右 / 左：返回可用的空白列（最多两个：最宽的、最高的）。
     *
     * 只取一个矩形会漏掉「窄但高」的空白：最宽的那块常常只有一行高，框被高度逼成单行后
     * 明明旁边还有能折行的竖条，却只能打省略号。两个都生成，由分配阶段按「整句优先」挑。
     */
    fun columnRects(x: Float, row: Rect, toRight: Boolean): List<Rect> {
        val value = run {
            val yHint = row.center.y
            // 纵向相交的池与 x 无关：页级缓存（见 [FreeRectGrid.rowPool]）；横向含不含 x 这里再过滤。
            val cols = ArrayList<Rect>()
            for (f in freeGrid.rowPool(row.top, row.bottom)) {
                if (x >= f.left - NOTE_GEOM_EPS && x <= f.right + NOTE_GEOM_EPS &&
                    (if (toRight) f.right - x else x - f.left) > 1f
                ) {
                    cols.add(f)
                }
            }
            if (cols.isEmpty()) emptyList()
            else {
                val atY = cols.filter { yHint >= it.top - NOTE_GEOM_EPS && yHint <= it.bottom + NOTE_GEOM_EPS }
                if (atY.isEmpty()) {
                    val nearest = cols.minWithOrNull(compareBy({ abs(it.center.y - yHint) }, { -it.height }))
                    listOfNotNull(nearest)
                } else {
                    fun room(f: Rect) = if (toRight) f.right - x else x - f.left
                    val widest = atY.maxWithOrNull(compareBy({ room(it) }, { it.height }))
                    val tallest = atY.maxWithOrNull(compareBy({ it.height }, { room(it) }))
                    listOfNotNull(widest, tallest).distinct()
                }
            }
        }
        return value
    }

    /**
     * 下 / 上：返回可用的空白带（最多两个：最贴 xHint 的、进深最大的）。
     *
     * 同样不能只取一个：贴边的一线薄空白进深不够折行，旁边稍远但更深的空白能放下整句时
     * 应该让后者参与竞争（整句优先），而不是先被薄空白截断。
     */
    fun bandRects(y: Float, xHint: Float, below: Boolean): List<Rect> {
        val value = run {
            // 障碍按 `marginY` 外扩，空白带的上 / 下缘会比「行盒边 + 2px」晚 / 早几像素：
            // 斜向的 y 恰好落在带外 1~2px 时，整块宽空白就被漏掉，只剩页边距那条窄缝
            // （真机「用 var 声明」：本行下方整带宽 1808px，却只找到左侧 198px 的窄列，
            // 框被挤到页左、框右缘离选区右缘差了四个字）。这里按一个 marginY 容差认带，
            // 落位时仍由 `top = max(row.rect.bottom + 2, f.top)` 把框顶推到真正的空白里。
            // 查询条件与 xHint 无关：页级缓存里同一条带只问一次（见 [FreeRectGrid.bandPool]）。
            val band = freeGrid.bandPool(y, below, marginY)
            if (band.isEmpty()) emptyList()
            else {
                fun depth(f: Rect) = if (below) f.bottom - y else y - f.top
                fun dx(f: Rect) = when {
                    xHint > f.right -> xHint - f.right
                    xHint < f.left -> f.left - xHint
                    else -> 0f
                }
                // 先排除「连一行都放不下」的薄缝（贴边的切口），再按横向距离、可用进深取。
                val need = if (metrics.framed) metrics.lineH else metrics.inkHeight(1)
                val usable = band.filter { depth(it) >= need - marginY - NOTE_GEOM_EPS }
                val pool = usable.ifEmpty { band }
                // **不能只留「最近 / 最深」两块**（2026-10-24 用户定口）：锚在行首时斜向基准点落在左边，
                // 页面左侧页边距那条窄缝既更近又更深，于是正文右侧的大块空白被整块挤掉——
                // 真机上就是「上一行右侧明明空着，却直接跳到隔两行」。这里按面积先取前几块，
                // 再补上横向最近、进深最大的各一块，让宽而矮的空白和窄而高的空白都能参与竞争。
                val picked = ArrayList<Rect>(5)
                pool.sortedByDescending { it.width * it.height }.take(3).forEach { picked += it }
                pool.minWithOrNull(compareBy({ dx(it) }, { -depth(it) }, { -it.width }))?.let { picked += it }
                pool.maxWithOrNull(compareBy({ depth(it) }, { -dx(it) }, { it.width }))?.let { picked += it }
                picked.distinct()
            }
        }
        return value
    }

    /**
     * 方向按**框最终落在哪儿**判，不按「从哪个口子生成」判（2026-10-25 用户定口）。
     *
     * 生成端有几处会把「上一行右侧那一列」标成右上 / 右下（上一行、下一行的左右两侧
     * 属于本行相邻空间）——那一列对锚点来说其实落在**左边**，标成右下就会凭「离得更近」抢走
     * 真正右下角的位置（真机上就是「用几章来」明明有右下角，却摆到了左下）。
     *
     * 2026-12-08：同一套判法抽到 [NoteAnchorGeometry] 里，候选框被让位 / 滑动之后按新位置重算，
     * 方向不再停在生成那一刻。
     */
    val anchorGeometry = NoteAnchorGeometry(
        firstInkTop = firstRow.inkTop,
        baseInkBottom = baseRow.inkBottom,
        baseRowCenterY = baseRow.rect.center.y,
        cornerRightX = cornerRightX,
        cornerLeftX = cornerLeftX,
        firstGlyphLeft = firstGlyph.left,
        lastGlyphRight = lastGlyph.right,
        glyphs = note.arrowInk.ifEmpty { note.rects },
    )

    fun classify(rect: Rect): NoteSide = anchorGeometry.sideOf(rect)

    /**
     * 本条批注在 [rowIndex] 这一行的**落墨带**右 / 左缘（页坐标，没有带时 = NaN）。
     *
     * 高亮底色、划线带都铺到字的 advance 盒，而「。」这类标点的墨迹只占字格一角：
     * 行尾的带子比末字墨迹宽出半格。只取**本条批注自己**在这一行的带，
     * 隔行的左右空白仍按那一行的字墨迹量。
     */
    fun ownBandEdge(rowIndex: Int, right: Boolean): Float {
        val row = lines.getOrNull(rowIndex) ?: return Float.NaN
        var edge = Float.NaN
        for (r in note.rects) {
            if (r.bottom <= row.rect.top + NOTE_GEOM_EPS || r.top >= row.rect.bottom - NOTE_GEOM_EPS) {
                continue
            }
            val e = if (right) r.right else r.left
            edge = when {
                edge.isNaN() -> e
                right -> max(edge, e)
                else -> min(edge, e)
            }
        }
        return edge
    }

    /**
     * 正右从**看得见的右缘**量 1rem：字墨迹与自己的落墨带取更靠右的那条。
     *
     * 带子按 2px 外扩成障碍，带边比末字墨迹宽出半格时，只按墨迹量的探针会落进那圈外扩里：
     * `columnRects` 要求探针**在空白矩形内**，于是整块空白被过滤掉，四字批注明明右侧还有
     * 十几字宽却没有正右候选（2026-12-13 真机「原样。」：探针 860，空白左缘 863，差 1px）。
     */
    fun visibleRight(row: NoteTextLine, rowIndex: Int): Float {
        val band = ownBandEdge(rowIndex, true)
        return if (band.isNaN()) row.inkRight else max(row.inkRight, band)
    }

    /** 正左对称：取更靠左的那条（行首的「“」「（」同理宽出半格）。 */
    fun visibleLeft(row: NoteTextLine, rowIndex: Int): Float {
        val band = ownBandEdge(rowIndex, false)
        return if (band.isNaN()) row.inkLeft else min(row.inkLeft, band)
    }

    fun add(
        rowIndex: Int,
        ring: Int,
        tier: Int,
        f: Rect,
        left: Float,
        top: Float,
        size: NoteBoxSize,
    ) {
        if (size.width <= 0f || size.height <= 0f) return
        // 「放不放得下」按**字墨迹 + 最小间距**量（2026-12-08 用户定口）：框是透明的，行距里那一段
        // 不占地方；空白矩形已按 0.1em 外扩障碍，字墨迹落在里面就等于「墨迹 + 最小间距」放得下。
        // 带底色 / 边框时框是实心的，整行行盒都得在空白里（旧口径）。
        var rect = Rect(left, top, left + size.width, top + size.height)
        var solid = metrics.solidRect(rect, size.lines)
        if (left < f.left - NOTE_GEOM_EPS || left + size.width > f.right + NOTE_GEOM_EPS ||
            solid.top < f.top - NOTE_GEOM_EPS || solid.bottom > f.bottom + NOTE_GEOM_EPS
        ) {
            return
        }
        // 规则 4（2026-12-07 用户定口）：与原文上下相邻、横向**没有错开**的框不许贴着放——
        // 贴近的那几像素缝里画不下箭头，引线只能横着从字上方抹过去（真机「变化」）。
        //   1) 原文在任何一侧凸出框外 ≥ 1rem ⇒ 算错开：L 的竖段落在框外、原文凸出的那一侧；
        //   2) 原文贴行首 / 行末 ⇒ 允许贴着放：那一侧是页边距走廊，引线从旁边竖下去再横着停在
        //      端字行盒朝页边那一侧的边框上（行首 / 行末例外，横段不侵进行盒）；
        //   3) 其余（包含关系、凸出不足 1rem）⇒ 贴着放不要，改由外推 1rem 的那格参选。
        // 规则 4 量的是**字墨迹**，不是行盒（2026-12-08 真机）：行盒上下各带半段行距，
        // 框落在行距里时 `rect.bottom` 已经越过行盒上边，会被当成「压住行盒」而整条规则被绕过。
        // 结果框贴着上一行、与原文横向完全包含，竖直引线只剩负数长度——画出来什么也没有。
        // （横向的凸出与走廊仍按行盒量，与「近侧留白」同一把尺子。）
        val srcUnion = rectUnion(note.rects)
        val inkUnion = rectUnion(note.arrowInk.ifEmpty { note.rects })
        // 竖直方向按**字墨迹**（[solid]）量：框是透明的，它探进邻行行距的那一截不是实体，
        // 不能因为「框底越过了行盒上边」就绕过规则 4（2026-12-08 真机 318）。
        //
        // 规则 4 的几何事实（上下相邻 / 近侧缝 / 原文凸出 / 横向重叠 / 凸出在哪一侧）由
        // [NoteRule4Probe] 统一回答：生成端与滑动端原来各写一遍，eps 与阈值只能靠两块代码
        // 「记得一样」，改一处不报错，只会在真机上变成「候选照这个几何生成，滑过去又被判死」。
        val rule4 = NoteRule4Probe.of(solid, inkUnion, srcUnion, metrics.preferredMargin)
        // 框挪过之后竖直缝那边的几何要按新位置重建（走廊自身的 leftOut / rightOut 不算，
        // 它报的是原文凸出，不随框移动）；没挪过就直接共用上面这一份。
        var verticalProbe = rule4
        var snugMargin = false
        // 规则 4 的「贴着放」例外：原文贴行首 / 行末，引线改走页边距那条走廊。
        // 先判它，下面「把框推出 1rem」就不该抢这种候选的落点（规则 13，2026-11-23 用户定口）。
        if (rule4.covered && !rule4.staggered) {
            val mSide = marginSideOf(rowIndex)
            val glyphs = if (mSide == 0) emptyList() else marginGlyphs(rowIndex)
            val leg = if (glyphs.isEmpty()) 0f else noteMarginLegPx(metrics.lineH)
            snugMargin = when {
                glyphs.isEmpty() -> false
                mSide > 0 -> rect.right + NOTE_GEOM_EPS >= glyphs.maxOf { it.right } + leg
                else -> rect.left <= glyphs.minOf { it.left } - leg + NOTE_GEOM_EPS
            } && marginCorridor(f, rowIndex, mSide, farExtraX(tier))
        }
        // 段间距 / 宽行距（2026-12-09 用户定口）：这块空白**放得下 1rem 的竖直引线**时，
        // 贴着字放就不再是「最近」——四个斜角贴着字只是行距那条窄缝里画不出箭头时的退路。
        // 斜角框停在原地，但**排名按 1rem 算**（见 [rankDistance]）：不这样的话，离字 3px 的
        // 斜角永远比空白里的 1rem 候选「更近」，段间距调多大都轮不到那条空白。
        // 正上 / 正下另有更硬的要求：真把框推到 1rem（见下），斜角才只改排名。
        // 规则 4 的横向走廊（2026-12-08 用户定口）：判的是**这块空白放不放得下「框宽 + 1rem」**；
        // 放得下就算错开得成，并把框朝远离原文凸出侧平移，**真让出 1rem** —— 不是先贴到空白边、
        // 再量剩下的那几像素（真机「不足以引发质的形变。」：原文左边凸出 149px，可这块空白
        // 从 x≈1016 才开始，框贴边后走廊只剩 20px，明明放得下「框 + 1rem」却被判死）。
        //
        // 只对**横向有重叠**的框设这道门槛：横向完全错开（框整个在原文一侧、如页边距那一列）
        // 本来就不属于「横向没错开」，引线由布线另走一道弯，不在这里卡死——否则整列页边距
        // 只剩锚点自己那一行能用，长批注全被逼成小图标（真机整页排满时的老问题）。
        // 规则 4 的横向走廊够不够（页边距例外与横向完全错开的框不设这道门槛）。
        var corridorEnough = true
        if (rule4.covered && !snugMargin && rule4.xOverlap) {
            // 横向互相包含：没有「原文凸出的那一侧」，L 的竖段落不进任何一块空白。
            if (!rule4.leftOut && !rule4.rightOut) return
            // 空白矩形是按 [NOTE_MIN_MARGIN_PX] 外扩障碍后切出来的：它的边界比**真空白**
            // 内缩了那一圈，走廊量的是能画线的真空白，所以要把这 2px 补回去（见 [noteCorridorRuns]）。
            // 走廊也按**看得见的边**算 1rem（[NoteMetrics.nearGapX]）：透明框的框边只让出
            // `1rem − 0.35em`，批注的字离原文墨迹才是 1rem；有底色 / 边框时框边本身就是那条边。
            val corridorGap = metrics.nearGapX
            val corridor = noteCorridorRuns(rule4, solid, srcUnion, f)
            if (!corridor.fits(rect.width, corridorGap)) return
            // 两侧都凸出时选**让位最少**的那侧；只认平移后仍压着原文的那侧
            // （整个落到原文外侧就成了正右 / 正左，那一类候选自有它的落点）。
            val leftPlan = if (rule4.leftOut) max(rect.left, corridor.blankLo + corridorGap) else Float.NaN
            val rightPlan = if (rule4.rightOut) {
                min(rect.left, corridor.blankHi - corridorGap - rect.width)
            } else {
                Float.NaN
            }
            val okLeft = !leftPlan.isNaN() &&
                leftPlan + rect.width <= f.right + NOTE_GEOM_EPS &&
                leftPlan < srcUnion.right - NOTE_GEOM_EPS
            val okRight = !rightPlan.isNaN() &&
                rightPlan >= f.left - NOTE_GEOM_EPS &&
                rightPlan + rect.width > srcUnion.left + NOTE_GEOM_EPS
            val newLeft = when {
                okLeft && okRight ->
                    if (abs(leftPlan - rect.left) <= abs(rightPlan - rect.left)) leftPlan else rightPlan
                okLeft -> leftPlan
                okRight -> rightPlan
                else -> return
            }
            if (newLeft != rect.left) {
                rect = Rect(newLeft, rect.top, newLeft + rect.width, rect.bottom)
                solid = metrics.solidRect(rect, size.lines)
                verticalProbe = NoteRule4Probe.of(solid, inkUnion, srcUnion, metrics.preferredMargin)
            }
            // 够不够：按挪后的框边量**真让出去**的那一段（这一档只报够 / 不够）。
            corridorEnough =
                noteCorridorRuns(rule4, solid, srcUnion, f).widest + NOTE_GEOM_EPS >= metrics.nearGapX
        }
        var side = classify(rect)
        // 推缝是否真的挪了框：挪过就要按最终位置重建规则 4 探针（见下面的 [huggingNow]）。
        var pushed = false
        // 竖直引线走廊（2026-12-09 用户定口）：框横着压住所选字时，引线是一根竖线，
        // 近侧必须真让出 1rem —— 只「横向错开」不能换掉纵向这条缝。真机「不足以引发质的形变。」
        // 的框被摆到字下沿 7px 处，竖段只有几像素，画出来是一个悬空的钩子，读者看不出指哪儿。
        // 空白里放得下就**把框推出去**（不是只改名次：名次按 1rem 算、框还贴在字上，一样画不出线）。
        // 2026-12-12 用户定口：删掉「最小缝」兜底——推不到 1rem 的格子直接淘汰，错开的斜角不受
        // 这道门槛约束（它画 L，竖段落在横向走廊里）。
        //
        // 判「上下相邻」「横向错开」都按**几何**（[NoteRule4Probe]），不按方向名：
        // 方向枚举只是「框落在原文哪个方位」的描述，不参与排序，也不能拿它决定要不要留缝。
        // 长选区里一条整个被选区罩住的窄框没有 L 的走廊，必须和正上 / 正下一样让出 1rem
        // （真机 2026-12-13「拉动弹簧」：框停在字下沿 1.7px，引线穿过下一行字顶）。
        //
        // 「错开」要有真走廊：原文在某一侧凸出框外 ≥1rem——L 的竖段才能落进框外那段空白里。
        // 包含关系（框罩住原文 / 原文罩住框）两侧都不凸出，一律按未错开处理。
        //
        // 门槛不要求「框整个在字上 / 下」：框边压进字里几像素时竖直缝是负的，同样画不出线，
        // 也要往外推（只按「上下相邻」判会漏掉这一档，正是真机那条框压住下一行字顶的情形）。
        if (!snugMargin && !verticalProbe.staggered &&
            verticalProbe.gap + NOTE_GEOM_EPS < metrics.preferredMargin &&
            verticalProbe.xOverlapInk
        ) {
            // 往下推还是往上推，按框心在原文墨迹中线的哪一侧（压住边线的框也各归自己那侧）；
            // 推的距离按「框要离那条边满 1rem」直接算，框边已经压进字里时也是这个式子。
            val below = solid.center.y >= inkUnion.center.y
            val pushPx = if (below) {
                inkUnion.bottom + metrics.preferredMargin - solid.top
            } else {
                solid.bottom - (inkUnion.top - metrics.preferredMargin)
            }
            if (pushPx > NOTE_GEOM_EPS) {
                val moved = if (below) {
                    Rect(rect.left, rect.top + pushPx, rect.right, rect.bottom + pushPx)
                } else {
                    Rect(rect.left, rect.top - pushPx, rect.right, rect.bottom - pushPx)
                }
                val movedSolid = metrics.solidRect(moved, size.lines)
                // 必须让出整条 1rem；推不到位就淘汰这一格，让这条批注去用别的候选。
                if (movedSolid.top < f.top - NOTE_GEOM_EPS ||
                    movedSolid.bottom > f.bottom + NOTE_GEOM_EPS
                ) {
                    return
                }
                rect = moved
                solid = movedSolid
                side = classify(rect)
                pushed = true
            }
        }
        // 走廊平移只改了 x；竖直位置在推缝之后才算定，落墨区到这里再取一次。
        solid = metrics.solidRect(rect, size.lines)
        // 贴着字放的斜角不再另算名次（见下面的 [rankDistance]）。
        // 推过缝时竖直位置变了，探针要按最终位置重建；没推过就沿用走廊之后那份。
        val rule4Now = if (pushed) {
            NoteRule4Probe.of(solid, inkUnion, srcUnion, metrics.preferredMargin)
        } else {
            verticalProbe
        }
        val huggingNow = !snugMargin && rule4Now.covered

        // 同一块空白被不同极大矩形重复切出时，落位可能完全一样：只留一个。
        // 键打成整数（方向 + 留白档 + 四个坐标各 13 位）：页坐标 < 8192，拼字符串纯属浪费。
        // 键的算法抽到 [noteCandidateDedupeKey]。
        val key = noteCandidateDedupeKey(side, tier, rect)
        if (!seen.add(key)) return
        // 距离也按**字墨迹**量（与落位、引线同一把尺子）：选区矩形就是行盒，上下各带半段行距，
        // 上边多出十来像素；按它量时框贴到字上反而算「已经压住选区」（距离 0），
        // 在距离排序里白占便宜，同距的「长批注优先」根本轮不到比。
        // 横向还要按**可见空档**量（见 [visibleGap] / [noteNearPad]）：透明框里那层看不见的内缩不算距离，
        // 否则「框边 0.65em」会被当成比「正下 1rem」更近，正下方那段空档反被页边距抢走。
        val nearPad = noteNearPad(side, metrics)
        val inks = note.arrowInk.ifEmpty { note.rects }
        val distance = inks.minOf { visibleGap(solid, it, nearPad) }
        // 名次用**横向折半**的距离（见 [NOTE_RANK_X_WEIGHT]）：同一行右侧的空白比隔行的上方更近。
        // 名次先按**真距离**（2026-12-09 用户定口）：贴着字的斜角离原文那几像素是真的，
        // 不能因为「正上 / 正下要外推 1rem」就把它按 1rem 计——那样更远的正上方反而赢，
        // 同一个词在两个主题里一会儿斜前方、一会儿正上方（真机「小幅度」）。
        // 贴着字放却**比同一块空白能给的折得更多行**时，多出来的每一行按一个行高计入名次
        // （2026-12-09 用户定口）：斜角只是退路，被挤进窄缝才会多折一行；同一块空白里有一行
        // 放得下的格子时，读者不该为那十几像素去读一个折行。只算落在锚点**上方**的斜角——
        // 真机「变化呢？」的四字批注为了贴到锚点上方，被上一行的末字卡成「弹性形／变」两行；
        // 而正下 / 右下角贴着字（2026-11-24 用户定口）要保留：那一行右边往往已排到版心右缘，
        // [sideOneLine] 为 false，不会走到这里。
        val above = side.isAboveFamily
        val bestLines = bestLinesIn(f)
        val extraLines = if (huggingNow && above && bestLines > 0) {
            max(0, size.lines - bestLines)
        } else {
            0
        }
        // 本行有能一行放下的侧边空档时，上方的位置再近也只是退路：加一行按「多读一行」计。
        // 没有这行空档时（本行排到接近版心右缘）照旧按距离，2026-11-24「右下角贴着一行」
        // 那种情况不会被打扰——那一行右边只剩几十像素，一行放不下，[sideOneLine] 为 false。
        val retreat = if (above && sideOneLine) 1 else 0
        val retreatLines = extraLines + retreat
        // 框在原文**上方**、且本行没有「一行放得下」的侧边空档时，框底那段看不见的行距
        // 会替读者把字推远：框底贴着空白下沿，可见字墨迹还要再上移一整段
        // （[NoteMetrics.verticalBottomLead]）；下方候选是框顶贴边，只让出一小截起笔内缩。
        // 同一段空白因此总被判给下方（真机「弹簧」）。名次把这段看不见的空白扣掉——
        // 框本身不动，只让上下按同一段**真实留白**比距离。
        // 名次与滑动端共用 [noteRankDistance]：折半、扣底边空隙、退路加行高只有一处定义。
        val rankDistance = noteRankDistance(
            solid = solid,
            inks = inks,
            side = side,
            metrics = metrics,
            sideOneLine = sideOneLine,
            retreatLines = retreatLines,
            fallbackLineH = metrics.lineH,
        )
        // 与这一行并排（纵向相交）、整个人在行的右 / 左侧：近侧那 1rem 是硬约束，
        // 后面滑进空白时不许再往这一行贴（见 [NoteCandidate.nearFloorX]）。
        var nearFloorX = Float.NEGATIVE_INFINITY
        var nearCeilX = Float.POSITIVE_INFINITY
        val row = lines.getOrNull(rowIndex)
        if (row != null &&
            rect.top < row.inkBottom - NOTE_GEOM_EPS && rect.bottom > row.inkTop + NOTE_GEOM_EPS
        ) {
            if (rect.left >= row.inkRight - NOTE_GEOM_EPS) {
                nearFloorX = visibleRight(row, rowIndex) + metrics.nearGapX
            }
            if (rect.right <= row.inkLeft + NOTE_GEOM_EPS) {
                nearCeilX = visibleLeft(row, rowIndex) - metrics.nearGapX
            }
        }
        out += NoteCandidate(
            annotationId = note.annotationId,
            rect = rect,
            solid = solid,
            freeRect = f,
            lines = size.lines,
            complete = size.complete,
            shownChars = size.shownChars,
            fixedSide = side,
            ring = ring,
            distance = distance,
            rankDistance = rankDistance,
            retreatLines = retreatLines,
            sideOneLine = sideOneLine,
            marginTier = tier,
            corridorEnough = corridorEnough,
            snugMargin = snugMargin,
            anchorRow = rowIndex,
            anchor = anchorGeometry,
            nearFloorX = nearFloorX,
            nearCeilX = nearCeilX,
        )
    }

    /**
     * 正右 / 正左这一列的**竖坐标**。
     *
     * 本行就是垂直居中于本行。「上一行 / 下一行的左右两侧」不是那一行自己的位置，
     * 而是本行相邻空间里的**同一块空白**——这一列要从**靠近锚点的那一端**用起，不能居中于那一行：
     * 行距一大，框就被摆到离锚点一整行远（真机「使用 val」：上一行行尾短、右边整块空白，
     * 批注却贴到了上一行文字旁边）。竖直近侧与四个斜向同口径，留 [NOTE_MIN_MARGIN_PX]。
     *
     * @return `NaN` = 这块空白连框高都放不下。
     */
    fun sideColumnTop(rowIndex: Int, row: NoteTextLine, f: Rect, size: NoteBoxSize): Float {
        val lo = f.top
        val hi = f.bottom - size.height
        if (hi < lo - NOTE_GEOM_EPS) return Float.NaN
        val y = when {
            rowIndex == base -> row.rect.center.y - size.height / 2f
            rowIndex < base -> firstRow.inkTop - marginY - size.height
            else -> baseRow.inkBottom + marginY
        }
        return y.coerceIn(lo, max(lo, hi))
    }

    /**
     * 正右：近侧固定 1rem（水平引线要从这段空档出去），远侧 0.5em / 2px。
     *
     * 这 1rem 量到**读者看得见的边**（[NoteMetrics.nearGapX]）：透明框的框边只让出
     * `1rem − 左内缩`，批注的字才对得上这 1rem；有底色 / 边框时框边本身就是那条边。
     * 从**末字墨迹右缘**量起（缺省回退行盒右缘），正文以「。」
     * 结尾时末字的 advance 盒右缘比墨迹右缘宽出半格，按行盒量会把框白推远一截。
     *
     * 上下两条边不是「与正文的间距」，沿用空白自带的纵向 0.1em 最小缝即可——
     * 留白档只管**摆放方向横向**那两侧。
     *
     * 左右两侧**只剩页边距**时最多折两行——那一列窄，再多折会折出竖条。
     *
     * 落点由 [add] 按最终几何判方向：别的行右侧那一列对本行来说可能是右上 / 右下，
     * 也可能整个落在锚点左边（那就不是「右」）。
     */
    fun emitRight(
        f: Rect,
        rowIndex: Int,
        row: NoteTextLine,
        ring: Int,
        tier: Int,
    ) {
        val x = visibleRight(row, rowIndex) + metrics.nearGapX
        val far = farExtraX(tier)
        val left = max(x, f.left)
        val maxW = f.right - far - left
        val maxH = marginColumnMaxHeight(f, left, left + maxW)
        if (maxW <= 1f || maxH <= 1f) return
        val size = noteBoxFit(text, metrics, maxW, maxH, sizer, completeOnly, metrics.rightPadFor(text))
        if (!size.readable) return
        val top = sideColumnTop(rowIndex, row, f, size)
        if (top.isNaN()) return
        add(rowIndex, ring, tier, f, left, top, size)
        // 上一行 / 下一行的右侧往往是一整块空白：框不必永远贴在那一行文字旁边。
        // 对锚点来说，这块空白里离它最近的地方可能靠右（真机「函数」：上一行只有「出」一个字，
        // 若仍从「出」后面起排，框被拉到左边，离锚点反而比下方那块空白更远）。再补一个横向对准锚点的候选，
        // 让「就近」真的量到最近的落点。
        if (rowIndex != base) {
            val hi = f.right - far - size.width
            if (hi > left + NOTE_GEOM_EPS) {
                val center = (anchor.left + anchor.right) / 2f
                val nearLeft = (center - size.width / 2f).coerceIn(left, hi)
                if (nearLeft > left + NOTE_GEOM_EPS) {
                    add(rowIndex, ring, tier, f, nearLeft, top, size)
                }
            }
        }
    }

    /** 正左：与正右对称（1rem 从首字墨迹左缘量起、透明框扣掉看不见的内缩，含页边距那一列最多折两行）。 */
    fun emitLeft(f: Rect, rowIndex: Int, row: NoteTextLine, ring: Int, tier: Int) {
        val x = visibleLeft(row, rowIndex) - metrics.nearGapX
        val far = farExtraX(tier)
        val right = min(x, f.right)
        val maxW = right - f.left - far
        val maxH = marginColumnMaxHeight(f, f.left + far, right)
        if (maxW <= 1f || maxH <= 1f) return
        val size = noteBoxFit(text, metrics, maxW, maxH, sizer, completeOnly, metrics.rightPadFor(text))
        if (!size.readable) return
        val top = sideColumnTop(rowIndex, row, f, size)
        if (top.isNaN()) return
        add(rowIndex, ring, tier, f, right - size.width, top, size)
        // 与正右同理：上一行 / 下一行的左侧是一整块空白时，补一个横向对准锚点的落点。
        if (rowIndex != base) {
            val lo = f.left + far + size.width
            if (lo < right - NOTE_GEOM_EPS) {
                val center = (anchor.left + anchor.right) / 2f
                val nearRight = (center + size.width / 2f).coerceIn(lo, right)
                if (nearRight < right - NOTE_GEOM_EPS) {
                    add(rowIndex, ring, tier, f, nearRight - size.width, top, size)
                }
            }
        }
    }

    /**
     * 上 / 下摆法的横向位置（2026-12-08 用户定口）：框的**横向中心**对准离它最近的锚点字的字心。
     *
     * 旧口径是「框左缘对齐选区左缘、再被空白边界夹住」——空白边界算到哪儿，框就摆到哪儿，
     * 读者看到的 x 就是空白拍出来的。现在先把框放进空白允许的区间，再把中心挪到最近的那个字；
     * 字心被区间夹住时才停在区间边上（夹住的是「离那个字最近的可放位置」，不是随手一个边）。
     */
    fun alignedLeft(lo: Float, hi: Float, width: Float): Float {
        if (hi < lo - NOTE_GEOM_EPS) return lo
        var left = ((anchor.left + anchor.right) / 2f - width / 2f).coerceIn(lo, max(lo, hi))
        repeat(2) {
            val center = anchorGeometry.nearestGlyphCenterX(left + width / 2f) ?: return left
            left = (center - width / 2f).coerceIn(lo, max(lo, hi))
        }
        return left
    }

    /**
     * 正下 / 正上（原 emitBelow / emitAbove 逐行镜像，2026-12-12 合并，只有「近侧那条边」随上下翻转）：
     * 近侧从**锚点那一侧的字墨迹缘**量起 1rem（行盒的半段行距也算空白，§2.1），远侧按档位。
     * 只认**横向压住锚点**的空白带：右边那一列是「右」，不是「下」
     * （否则右侧列空白一高，就会冒出「横向在页边距、却叫正下」的候选，把让位挤掉）。
     *
     * 选区贴在这行的**行首 / 行末**、且这块空白伸得到那一侧的页边距走廊时，补一个「近侧贴到 2px、
     * 把框伸进页边空白」的候选：引线改走页边空白画 L（2026-11-23 用户定口）。
     * 常规候选仍然保留：规则 4 要求错不开 x 时往外推 1rem，两条都参与比距离。
     */
    fun emitUpDown(
        f: Rect,
        rowIndex: Int,
        row: NoteTextLine,
        ring: Int,
        tier: Int,
        reserveX: Float?,
        above: Boolean,
    ) {
        if (f.right <= anchor.left + NOTE_GEOM_EPS || f.left >= anchor.right - NOTE_GEOM_EPS) return
        val farX = farExtraX(tier)
        val marginSide = marginSideOf(rowIndex)
        val exception = marginCorridor(f, rowIndex, marginSide, farX)
        val near = if (exception) NOTE_MIN_MARGIN_PX else preferred
        // 近侧贴的锚点字墨迹缘：正下看下缘（+near），正上看上缘（−near）。
        val inkEdge = if (above) selectionInkTopOf(row) else selectionInkBottomOf(row)
        val y = if (above) inkEdge - near else inkEdge + near
        val farY = farExtraY(marginY, tier)
        // 正上 / 正下的左右两侧不画横线，按非出线侧取 0.5em（不足压到 2px）。
        // 框的近侧边：正下是顶边贴 y，正上是底边贴 y（行盒那一头夹回空白里）。
        val nearEdge = if (above) min(y, f.bottom) else max(y, f.top)
        val maxH = if (above) nearEdge - f.top - farY else f.bottom - farY - nearEdge
        val lo = max(f.left + farX, reserveX ?: f.left)
        val hiLimit = f.right - farX
        val maxW = hiLimit - lo
        if (maxW <= 1f || maxH <= 1f) return
        val size = noteBoxFit(text, metrics, maxW, maxH, sizer, completeOnly, metrics.rightPadFor(text))
        if (!size.readable) return
        val hi = hiLimit - size.width
        if (hi < lo - NOTE_GEOM_EPS) return
        val aligned = alignedLeft(lo, hi, size.width)
        val left = if (exception) {
            corridorLeft(marginSide, size.width, lo, hi, rowIndex, aligned) ?: aligned
        } else {
            aligned
        }
        add(rowIndex, ring, tier, f, left, if (above) nearEdge - size.height else nearEdge, size)
        if (exception) {
            // 常规的 1rem 候选也发一份：被规则 4 判成「包含且贴太近」时还有它兜底。
            val normalEdge = if (above) inkEdge - preferred else inkEdge + preferred
            val clamped = if (above) min(normalEdge, f.bottom) else max(normalEdge, f.top)
            val fitsFar = if (above) {
                normalEdge - size.height >= f.top + farY - NOTE_GEOM_EPS
            } else {
                normalEdge + size.height <= f.bottom - farY + NOTE_GEOM_EPS
            }
            if (fitsFar) {
                add(rowIndex, ring, tier, f, aligned, if (above) clamped - size.height else clamped, size)
            }
        }
    }

    /**
     * 四角的**横向近侧**留白：首选档 1rem，压缩档 2px。
     *
     * 四角画的是 L 形引线，不是「单行横线 + 箭头」；1rem 处放不下时允许压到 2px，
     * 换取更少的折行 / 更完整的句子（沿用 2026-10-27 的口径，只把下限从 0.1em 收到 2px）。
     * 空白已按 [NOTE_MIN_MARGIN_PX] 外扩，所以首选档只补 `1rem - 2px`，再扣掉框自己那一侧
     * **读者看不见**的内缩（[nearPadX]，透明框才有）：四角横向与正右 / 正左同口径。
     *
     * 纵向近侧仍是 [NOTE_MIN_MARGIN_PX]：那 2px 是贴着行盒放，横向错开的这一个字
     * 才是 L 形引线的走廊，不是摆放留白。
     */
    fun cornerNearPadX(tier: Int, nearPadX: Float): Float =
        if (tier == NOTE_MARGIN_TIER_PREFERRED) {
            max(0f, preferred - NOTE_MIN_MARGIN_PX - nearPadX)
        } else {
            0f
        }

    /**
     * 四角候选的共用落位：把框压进 [f] 这块空白，返回框与尺寸。
     *
     * @param rightSide true = 框在基准行右侧（右上 / 右下），false = 左上 / 左下。
     * @param above true = 框底贴着这一行上方（右上 / 左上）。
     * @param tier 留白档：首选档按 [cornerNearPadX] 留横向近侧，压缩档贴到空白边。
     */
    fun cornerBox(
        f: Rect,
        row: NoteTextLine,
        reserveX: Float?,
        rightSide: Boolean,
        above: Boolean,
        tier: Int,
        farX: Float,
        farY: Float,
    ): Pair<Rect, NoteBoxSize>? {
        // 近侧内缩：框压在正文旁边那一侧、读者看不见的那层空白（透明框才扣，[NoteMetrics.nearInset]）。
        val nearPad = metrics.nearInset
        val nearPadX = cornerNearPadX(tier, nearPad)
        val nearClear = max(0f, preferred - nearPad)
        // 纵向近侧统一从**字墨迹**留 [marginY]（行盒上下各有半段行距，上面还多出十来像素）：
        // 空白区里贴着正文的那一边只有这一把尺子，不再一条按行盒、一条按空白带。
        val top = if (above) f.top else max(row.inkBottom + marginY, f.top)
        val bottom = if (above) min(row.inkTop - marginY, f.bottom) else f.bottom
        val lo: Float
        val hi: Float
        if (rightSide) {
            lo = max(max(cornerRightX, f.left + nearPadX), reserveX ?: f.left)
            hi = f.right - farX
        } else {
            lo = f.left + farX
            hi = min(cornerLeftX, f.right - nearPadX)
        }
        val maxW = hi - lo
        val maxH = bottom - top - farY
        if (maxW <= 1f || maxH <= 1f) return null
        val size = noteBoxFit(text, metrics, maxW, maxH, sizer, completeOnly, metrics.rightPadFor(text))
        if (!size.readable) return null
        // 规则 4（2026-12-07 用户定口）：与原文上下相邻的框要和原文在 x 上错开，不能一个把另一个
        // 横向完全盖住；原文凸出那一侧要给引线留出 1rem。这里让框在角落一侧伸出 1rem，
        // 同时保证它不会反过来把原文整个罩住（框够宽时向另一侧也让出去）。
        // 这 1rem 同样扣掉看不见的内缩（[nearClear]），与 [NoteMetrics.nearGapX] 一个口径。
        val left = if (rightSide) {
            val want = max(
                max(lo, anchor.right + nearClear - size.width),
                anchor.left + nearClear,
            )
            min(want, hi - size.width)
        } else {
            val want = min(
                min(hi - size.width, anchor.left - nearClear),
                anchor.right - nearClear - size.width,
            )
            val leftMost = max(want, lo)
            // 同一行左侧还有批注时，左上 / 左下同样要让过它首字那一格（见 `leftReserve`）：
            // 框再宽也不能铺到那一格上，否则左侧那条的引线没处接进首字。
            if (reserveX != null && leftMost < reserveX - NOTE_GEOM_EPS) return null
            leftMost
        }
        val boxTop = if (above) bottom - size.height else top
        return Rect(left, boxTop, left + size.width, boxTop + size.height) to size
    }

    /**
     * 四个斜向（右上 / 右下 / 左上 / 左下）：先按首选档（横向 1rem）摆，首选档摆不下才要压缩档。
     *
     * 「空间不足才允许压缩」在这里落地：压缩档只在首选档的框放不进同一块空白时才生成，
     * 于是不会再出现「右侧还很空、框却贴着左边」的候选去和 1rem 那位同场竞争。
     */
    fun emitCorner(
        f: Rect,
        rowIndex: Int,
        row: NoteTextLine,
        ring: Int,
        tier: Int,
        rightSide: Boolean,
        above: Boolean,
        reserveX: Float?,
    ) {
        val tight = cornerBox(
            f, row, reserveX, rightSide, above,
            tier = tier,
            farX = farExtraX(tier),
            farY = farExtraY(marginY, tier),
        ) ?: return
        if (tier == NOTE_MARGIN_TIER_FAR_MIN) {
            val roomy = cornerBox(
                f, row, reserveX, rightSide, above,
                tier = NOTE_MARGIN_TIER_PREFERRED,
                farX = farExtraX(NOTE_MARGIN_TIER_PREFERRED),
                farY = farExtraY(marginY, NOTE_MARGIN_TIER_PREFERRED),
            )
            // 压紧留白只在**换来更好的框**时才要（更少的折行 / 更完整的句子 / 更多的字）。
            // 寸土不让的 1rem 那位同样放得下时，压缩版就是「右边还空着却贴着字」的那种框。
            if (roomy != null &&
                roomy.second.lines <= tight.second.lines &&
                (roomy.second.complete || !tight.second.complete) &&
                roomy.second.shownChars >= tight.second.shownChars
            ) {
                return
            }
        }
        add(rowIndex, ring, tier, f, tight.first.left, tight.first.top, tight.second)
    }

    /**
     * 正上 / 正下整族（原 emitBelowFamily / emitAboveFamily 逐行镜像，2026-12-12 合并）：
     * 正上 / 正下的空白带 + 上下相邻、横向错开的四个斜向。
     *
     * 同一行左侧还有批注时，框左缘要让过它首字那一格（给它留引线空档）。
     * 正下（2026-10-27 用户定口）：近侧固定 1rem、只压远侧——那 1rem 是竖线引线的空档，
     * 收掉它箭头就只剩几像素。真推不出这段空档时这个方向宁可不用，改由下一环 / 页边距承接。
     * **例外**（2026-11-23 用户定口）：选区贴在这行的行首 / 行末时，
     * 引线改走那一侧的页边空白（L 形），这段竖直空档不再需要，近侧只留 [NOTE_MIN_MARGIN_PX]。
     * 正上同理。四个斜向（规则 4）：纵向近侧只留 2px、不推远——横向让出的那一段
     * 就是 L 形引线的走廊（先横后竖），推远反而看不出这条批注在说哪段字。
     */
    fun emitUpDownFamily(rowIndex: Int, ring: Int, above: Boolean) {
        val row = lines.getOrNull(rowIndex) ?: return
        val reserveX = leftReserve(rowIndex)
        val near = if (marginSideOf(rowIndex) == 0) preferred else NOTE_MIN_MARGIN_PX
        // 空白带探针：正下贴本行字墨迹下缘、正上贴上缘（行盒的半段行距也算空白）。
        val bandHint = if (above) row.inkTop - near else row.inkBottom + near
        val below = !above
        for (tier in NOTE_MARGIN_TIER_PREFERRED..NOTE_MARGIN_TIER_FAR_MIN) {
            for (f in bandRects(bandHint, anchor.left, below = below)) {
                emitUpDown(f, rowIndex, row, ring, tier, reserveX, above)
            }
        }
        val nearCorner = NOTE_MIN_MARGIN_PX
        val cornerY = if (above) row.rect.top - nearCorner else row.rect.bottom + nearCorner
        for (tier in NOTE_MARGIN_TIER_PREFERRED..NOTE_MARGIN_TIER_FAR_MIN) {
            for (f in bandRects(cornerY, cornerRightX, below = below)) {
                emitCorner(f, rowIndex, row, ring, tier, rightSide = true, above = above, reserveX)
            }
            for (f in bandRects(cornerY, cornerLeftX, below = below)) {
                emitCorner(f, rowIndex, row, ring, tier, rightSide = false, above = above, reserveX)
            }
        }
    }

    fun emitLeftFamily(rowIndex: Int, ring: Int) {
        val row = lines.getOrNull(rowIndex) ?: return
        // 探针用**字的左缘**、且与 [emitLeft] 自己取位一样量到**看得见的边**（2026-12-09 定口的
        // [NoteMetrics.nearGapX]：透明框只让出 0.65em，批注的字才离正文正好 1rem）；不用行盒左缘：
        // 行盒是满版心的，短行的行盒左缘落在页边距那一列，把这一行左侧真正的大块空白漏掉。
        val probe = visibleLeft(row, rowIndex) - metrics.nearGapX
        for (tier in NOTE_MARGIN_TIER_PREFERRED..NOTE_MARGIN_TIER_FAR_MIN) {
            for (f in columnRects(probe, row.rect, toRight = false)) {
                emitLeft(f, rowIndex, row, ring, tier)
            }
        }
    }

    /**
     * 某一行右侧的空白列。
     *
     * 2026-10-27 用户定口：**满行的右页边距也可以用**，只是名次排在四个角之后
     * （[NoteSide.RIGHT] 的名次本来就是 10）。所以这里不再要求「段末行」或「右侧还有 1rem」；
     * 真有页边距空白，[columnRects] 会找出来；没有就自然为空。
     */
    fun emitRightFamily(rowIndex: Int, ring: Int) {
        val row = lines.getOrNull(rowIndex) ?: return
        // 探针用**字的右缘**（与 [emitRight] 自己取位同一把尺子），不用行盒右缘：行盒是满版心的，
        // 短行的行盒右缘落在页边距那一列，那一列和右侧大块空白同高，`columnRects` 会挑更高的
        // 页边距列，于是「这一行右边明明空着」永远生成不出正右候选（2026-12-09 真机「变化呢？」：
        // 四字批注被挤成两行摆在上一行右侧，而它自己那一行右边一行就放得下）。
        val probe = visibleRight(row, rowIndex) + metrics.nearGapX
        for (tier in NOTE_MARGIN_TIER_PREFERRED..NOTE_MARGIN_TIER_FAR_MIN) {
            for (f in columnRects(probe, row.rect, toRight = true)) {
                emitRight(f, rowIndex, row, ring, tier)
            }
        }
    }

    if (scope == NoteCandidateScope.ALL || scope == NoteCandidateScope.NEAR) {
        // 第 0 环：锚点末行的右侧。2026-10-24 用户定口：**不再看是不是段末行**——只要这一行
        // 右侧离版心右缘还有 1rem 以上空白，正右就是第一优先级（代码行 / 标题行这类左对齐的短行
        // 右边本来就是空白区，段中行也一样）。满行只剩页边距时也生成，名次排在四个角之后。
        emitRightFamily(base, 0)
        // 规则第 4 条（2026-10-25 用户定口）：左侧就是首选时，它和正右一样进**本行这一批**。
        // 2026-10-27 用户定口：左侧不再只在收尾档生成——它按**环**参与排序，本行左侧是环 0。
        emitLeftFamily(base, 0)
        emitUpDownFamily(base, 0, above = false)
        emitUpDownFamily(first, 0, above = true)
        // **上一行和下一行的左右两侧属于本行相邻空间，不算隔行**。
        if (first != base) {
            emitRightFamily(first, 0)
            emitLeftFamily(first, 0)
        }
        if (base + 1 <= runEnd) {
            emitRightFamily(base + 1, 0)
            emitLeftFamily(base + 1, 0)
        }
        if (first - 1 >= runStart) {
            emitRightFamily(first - 1, 0)
            emitLeftFamily(first - 1, 0)
        }
    }

    if (scope == NoteCandidateScope.ALL || scope == NoteCandidateScope.RINGS) {
        // 跨行：范围内由近到远（往下一条、上一条地数），每一圈都带上那一行自己的
        // 左右两侧（上一行右侧对下一行就是右上角，2026-10-24 用户定口）。
        // 分批时只算 `ringFrom..ringTo` 这几圈，调用方拿到够用的位置就不再往下要。
        // 第 k 圈 = 距基准行 **k + 1** 行：相邻行已经算在第 0 圈。
        val lastRing = min(ringTo, lines.size)
        var k = max(1, ringFrom)
        while (k <= lastRing) {
            var any = false
            val down = base + k + 1
            val up = first - k - 1
            if (down <= runEnd) {
                emitUpDownFamily(down, k, above = false)
                emitRightFamily(down, k)
                emitLeftFamily(down, k)
                any = true
            }
            if (up >= runStart) {
                emitUpDownFamily(up, k, above = true)
                emitRightFamily(up, k)
                emitLeftFamily(up, k)
                any = true
            }
            if (!any) break
            k++
        }
    }

    return finishNoteCandidates(out, metrics, maxCandidates)
}

/**
 * 候选收尾：折行加权 + 排序 + 截断（[noteCandidates] 的最后一段）。
 *
 * 折行加权（2026-12-11 用户定口：距离与折行靠权重合成，不再让距离一票否决）：同一条批注
 * 在整页范围内**最少能折几行**就是它的基准，每多一行按 [NOTE_FOLD_WEIGHT] 个行高计入名次
 * 距离。窄缝里贴着原文 2px 的两行位，因此不再赢过远一行的一行位。权重只在**本条的候选
 * 之间**生效，不改 `distance`（引线、让位仍按真实距离量）。
 */
internal fun finishNoteCandidates(
    candidates: List<NoteCandidate>,
    metrics: NoteMetrics,
    maxCandidates: Int,
): List<NoteCandidate> {
    val minLines = HashMap<Long, Int>()
    for (c in candidates) {
        val base = minLines[c.annotationId]
        if (base == null || c.lines < base) minLines[c.annotationId] = c.lines
    }
    val adjusted = candidates.map { c ->
        val base = minLines[c.annotationId] ?: return@map c
        if (c.lines <= base) {
            c
        } else {
            c.copy(
                rankDistance = c.rankDistance +
                    (c.lines - base) * metrics.lineH * NOTE_FOLD_WEIGHT,
            )
        }
    }
    return adjusted.sortedWith(notePlacementOrder()).take(maxCandidates)
}

/** 本页上的批注行，自下而上（右侧那一步「末行放不下再逐行向上」）。 */
private fun noteRowsBottomUp(rects: List<Rect>, lines: List<NoteTextLine>): List<Int> =
    rects.mapNotNull { ink -> nearestLineIndex(ink, lines) }
        .distinct()
        .sortedDescending()

internal fun nearestLineIndex(ink: Rect, lines: List<NoteTextLine>): Int? {
    var best: Int? = null
    var bestDy = Float.MAX_VALUE
    for (i in lines.indices) {
        val r = lines[i].rect
        val overlap = min(ink.bottom, r.bottom) - max(ink.top, r.top)
        val dy = if (overlap > 0f) 0f else abs(ink.center.y - r.center.y)
        if (dy < bestDy) {
            bestDy = dy
            best = i
        }
    }
    return best
}

/**
 * 选区在 [rowIndex] 这一行是否紧贴**行首 / 行末**（2026-11-23 用户定口）。
 *
 * 贴行首 / 行末时，那一侧就是页边距空白：正上 / 正下不必再为「竖线引线」外推 1rem，
 * 引线可以从那片页边空白里竖着绕上去（下来），再横着停在端字行盒朝页边那一侧的
 * 边框上（横段不侵进行盒），画成 L 形（见 [noteMarginLegPx] 与 [routeNoteArrow] 的 `marginSide`）。
 *
 * 度量与布点同源：选区和行框都由渲染层按同一条落墨轨给出（一行一个框），
 * 两者首 / 末字的边只差字自身的侧边空隙，所以容差按零点几个像素量。
 *
 * @param inRects 这条批注在本页的选区矩形（[NoteInk.rects]：一行一个框）。
 * @return `-1` = 贴行首（左边是空白），`+1` = 贴行末（整数行都是选区时默认走行末一侧），
 *   `0` = 都不贴，这一行没有选区，或这一行夹在中间。
 */
internal fun noteRowMarginSide(
    inRects: List<Rect>,
    lines: List<NoteTextLine>,
    rowIndex: Int,
    charWidthPx: Float,
): Int {
    val row = lines.getOrNull(rowIndex) ?: return 0
    val onRow = inRects.filter { nearestLineIndex(it, lines) == rowIndex }
    if (onRow.isEmpty()) return 0
    val tol = max(1f, charWidthPx * 0.08f)
    // 贴行首 / 行末的尺子 = 该行**自己的字墨迹缘**，不是行盒（2026-12-17）：原书断行的
    // 字停不到版心宽，按行盒量会把实际贴行末的选区判成「不贴」，页边距 L 永远没机会试。
    // inkLeft / inkRight 缺省 = 行盒时退化回旧口径。
    val flushLeft = onRow.minOf { it.left } <= row.inkLeft + tol
    val flushRight = onRow.maxOf { it.right } >= row.inkRight - tol
    return when {
        flushRight -> 1
        flushLeft -> -1
        else -> 0
    }
}

/**
 * 上下摆法改画「页边距里的 L」时，框靠页边距那一头要伸出选区边缘多少（像素）。
 *
 * 与布线同口径（见 [arrowBelowEntries] / [arrowBelowExits]）：竖段离字缘
 * `max(shortGap, 半个旁注行高)`，再加框边 0.5 字的收角余量（引线规则第 4 条）。
 * 布点与布线共用这一个数——框伸出去的那一截正好够画这条 L；不伸出去，
 * 竖段只能挤在字上方 / 下方那两三像素的缝里，箭头又看不见了。
 */
internal fun noteMarginLegPx(lineH: Float): Float {
    val shortTail = noteShortTailPx(lineH)
    val corridor = max(shortTail, lineH * 0.5f)
    return corridor + max(lineH * 0.5f, NOTE_GEOM_EPS) + 1f
}

/** 障碍按横向 / 纵向 margin 外扩：框落在空白里即满足四周 0.1em 的间距（右侧箭头空档另算）。 */
private fun inflateRect(r: Rect, marginX: Float, marginY: Float): Rect =
    Rect(r.left - marginX, r.top - marginY, r.right + marginX, r.bottom + marginY)

/**
 * 本页的一条**正文行**：文字墨迹矩形 + 所属块序号 + 页内行序。
 *
 * 分批生成要按「隔几行」划圈（§1.1 / §1.5），所以行身份必须跟着几何一起传进来；
 * [index] 是页内自上而下的序号（0 起），[blockId] 来自渲染层（同一叶 / 同一块同号）。
 */
internal data class NoteTextLine(
    val rect: Rect,
    val blockId: Int = 0,
    val index: Int = 0,
    /**
     * 这一行覆盖的**章内字符区间**（含首末）；`-1` = 未知。
     * 侧位的字数距离按它算（`docs/批注空白区与定位-重构方案.md` §3.2）。
     */
    val charFirst: Int = -1,
    val charLast: Int = -1,
    /**
     * 本行**基线**（页坐标）：批注首 / 末行的**基线**对齐到它（方案 §3.4）。
     * 缺省 = 行盒底（拿不到渲染层基线时的退化口径）。
     */
    val baseline: Float = rect.bottom,
    /**
     * 这一行**一个字也没有**（`<p><br></p>` 这类空行）。
     *
     * 空行没有墨迹可躲，整条行带都是空白，按 [NoteRegionKind.EMPTY_LINE] 出区；
     * 段落间距也不跨它另算一段（那一整块已经由空行区覆盖）。
     */
    val blank: Boolean = false,
    /**
     * 这一行**字墨迹**的上下缘（缺省 = 行盒）：
     * 行盒上下各有半段行距，那一段是空白，批注可以贴进来（2026-10-24 用户定口，见 §2.1）。
     */
    val inkTop: Float = rect.top,
    val inkBottom: Float = rect.bottom,
    /**
     * 这一行首字 / 末字墨迹的左右缘（缺省 = 行盒）：
     * 行盒端点是字的 advance 盒，正文以「。」结尾时末半格是空的；旧管道按墨迹缘量留白，
     * 新空白区管道从区可见边界量（见 `NoteCandidates.kt`），这里保留给区域生成与行窗使用。
     */
    val inkLeft: Float = rect.left,
    val inkRight: Float = rect.right,
)

/**
 * 一条批注在**本页**的画布事实（用户层 → 旁注层的输入）。
 *
 * [rects] 是这条标注在本页的墨迹矩形（页坐标，由测度引擎逐字算出，与画出来的字同源）：
 * 空 = 本页没有它的墨迹（在别的页上），也就没有「旁边」可言。
 *
 * [arrowRects] 是**箭头专用**的逐字墨迹（一个字一个矩形）：布点用行框（[rects]），
 * 箭头要能穿两字之间与标点前后的空白（`docs/旁注布点与引线-实施方案.md` §6.3）。空 = 回退到 [rects]。
 */
internal data class NoteInk(
    val annotationId: Long,
    val text: String,
    val argb: Int,
    val rects: List<Rect>,
    val arrowRects: List<Rect> = emptyList(),
    /**
     * 这条标注是**划线类**（各种线型的划线）：箭头可以进目标行的行盒，
     * 但不得触及 [underlineRects] 或文字墨迹（`docs/新版批注与引线规则.md` 第 9 条，2026-10-28 定口）。
     *
     * 高亮标注恒为 false：箭头停在行盒边框上，不侵入行盒。
     */
    val rowBoxEntry: Boolean = false,
    /** 划线本身在本页的落墨矩形（页坐标）：箭头进得行盒，但停在这条线外侧。空 = 只有墨迹要避。 */
    val underlineRects: List<Rect> = emptyList(),
    /**
     * 这条标注的**章内字符区间**（[charEnd] 开区间）；`-1` = 未知。
     * 侧位的字数距离按它算（`docs/批注空白区与定位-重构方案.md` §3.2）。
     */
    val charStart: Int = -1,
    val charEnd: Int = -1,
) {
    /** 箭头避让 / 指向用的墨迹：优先逐字，缺省回退布点墨迹。 */
    val arrowInk: List<Rect> get() = arrowRects.ifEmpty { rects }
}

/**
 * 页面上挡旁注 / 箭头的「非空白」（D-28 第 3 部分）。
 *
 * 只认四类：文字逐字墨迹、图形（插图与背景图）、表格整体、线条（边框带 / 描边）。
 * 块底色（`blockquote` / `div` / `pre` 的非文字区）、`margin` / `padding`、四个页边距
 * **都不在这里**——那里本来就是空白，旁注与箭头都可以压。
 *
 * 表格整体目前还没有只读几何入口（登记在 D-29 前置里），[tables] 先留空。
 */
internal data class NoteObstacles(
    val textInk: List<Rect> = emptyList(),
    val figures: List<Rect> = emptyList(),
    val tables: List<Rect> = emptyList(),
    val strokes: List<Rect> = emptyList(),
    /**
     * 箭头避让专用的**逐字**墨迹（一个字一个矩形）。
     *
     * 布点用行框（[textInk]）：词间空隙不能放下一句批注；箭头要能穿两字之间与标点前后的
     * 空白，故另收一份逐字几何（`docs/旁注布点与引线-实施方案.md` §2.1 / §6.3）。空 = 回退到 [textInk]。
     */
    val arrowInk: List<Rect> = emptyList(),
    /**
     * 本页正文行（框 + 块序号），分批生成按它数「隔几行」（§1.1 / §1.5）。
     * 空 = 从 [textInk] 合并出行、块序号一律 0（旧调用与纯几何测试的退化路径）。
     */
    val textLines: List<NoteTextLine> = emptyList(),
    /**
     * 本页**所有读者标注划线**的落墨带（下划线 / 波浪线 / 虚线，页坐标）。
     *
     * 引线可以穿过这些线（2026-12-23 用户定口）；但要紧的是它们比字墨迹
     * 低一截，行间中线必须按它们的下缘量，否则中线正好落在波浪的波峰上
     * （2026-10-31 真机「函数体」：引线在两行之间横穿，压着波浪线走）。
     * 空 = 页上没有划线标注（旧调用与纯几何测试）。
     */
    val arrowLines: List<Rect> = emptyList(),
) {
    val all: List<Rect> get() = textInk + figures + tables + strokes
}

/**
 * 把渲染层给的图形/线条几何换成页坐标的障碍物（用户层纯转换，不碰排版）。
 *
 * @param shift [readerPageShift] 的结果：章内绝对 Y → 页坐标。
 * @param contentLeft 内容区左缘（插图/背景的 X 是内容区相对坐标）。
 * @param arrowInk 箭头专用的逐字墨迹（页坐标）；空 = 箭头退回行框避让。
 * @param arrowLines 本页读者标注划线的落墨带（页坐标）：引线可以穿，不挡路；行间中线按它量。
 */
internal fun noteObstacles(
    textInk: List<Rect>,
    pageImages: List<PageImage>?,
    pageBackgrounds: List<PageBackground>?,
    shift: Int,
    contentLeft: Float,
    arrowInk: List<Rect> = emptyList(),
    textLines: List<NoteTextLine> = emptyList(),
    arrowLines: List<Rect> = emptyList(),
): NoteObstacles {
    val figures = mutableListOf<Rect>()
    val strokes = mutableListOf<Rect>()
    pageImages?.forEach { img ->
        // 裁剪（E11）只会让可见区域更小；整盒当障碍是保守口径（宁可少放一条旁注，不压图）。
        val rect = Rect(
            contentLeft + img.xLeft,
            (img.yTop - shift).toFloat(),
            contentLeft + img.xLeft + img.widthPx,
            (img.yBottom - shift).toFloat(),
        )
        if (rect.width > 0f && rect.height > 0f) figures += rect
    }
    pageBackgrounds?.forEach { bg ->
        val box = Rect(
            contentLeft + bg.left,
            (bg.yTop - shift).toFloat(),
            contentLeft + bg.right,
            (bg.yBottom - shift).toFloat(),
        )
        if (box.width <= 0f || box.height <= 0f) return@forEach
        when {
            // 背景图：整盒算图形。
            bg.bgSrc != null -> figures += box
            // 边框带：出图画时已展开成细带，直接当线条。
            bg.border -> strokes += box
            // 圆角描边环：只取盒的四条窄边，盒内仍算空白（块底色 / 内边距）。
            bg.strokeWidthPx > 0f -> {
                val t = bg.strokeWidthPx.coerceAtLeast(1f)
                strokes += Rect(box.left, box.top, box.right, min(box.top + t, box.bottom))
                strokes += Rect(box.left, max(box.bottom - t, box.top), box.right, box.bottom)
                strokes += Rect(box.left, box.top, min(box.left + t, box.right), box.bottom)
                strokes += Rect(max(box.right - t, box.left), box.top, box.right, box.bottom)
            }
            // 纯块底色：空白，不挡。
        }
    }
    return NoteObstacles(
        textInk = textInk,
        figures = figures,
        strokes = strokes,
        arrowInk = arrowInk,
        textLines = textLines,
        arrowLines = arrowLines,
    )
}

/**
 * 旁注箭头（D-28 第 3 部分）：从旁注框指向原文一个字的一条细线。
 *
 * 形态按 `docs/旁注布点与引线-实施方案.md` §6：直线、一折 / 两折 / 三折（最多三个拐点）。
 * 以折线（含直线）为主：折线与文字行 / 框边同向，小屏上更清楚，也不会在字缝里画出一段
 * 看不出指向的曲线（真机反馈第 2 条）。只有两种情形收成弧线，且两端的切线仍与框边 / 正文
 * 垂直：没有布点方向的斜向引线（[Curve]）、以及两截竖线都太短的「竖—横—竖」（[Rounded]）。
 * 除框退成小图标外一律画出来：宁可线贴一点字边，也不让读者不知道旁注指向哪里。
 */
internal sealed interface NoteArrow {
    val start: Offset
    val end: Offset

    data class Straight(override val start: Offset, override val end: Offset) : NoteArrow

    /**
     * **1/4 椭圆弧**（`docs/批注空白区与定位-重构方案.md` §5.3）：从框边横着 / 竖着出去，
     * 一路弯到落点，末端切线垂直于文字边。
     *
     * 形状由两点 + 起点切线方向唯一确定：起点切线水平（[startHorizontal]）时，椭圆心在
     * `(start.x, end.y)`，横向半径 = 两点的横向距离、竖向半径 = 纵向距离；起点切线竖直时相反。
     * 等于把「横段 + 竖段」的整个直角换成**一截**椭圆弧（横半径 = 横段长度，竖半径 = 竖段长度），
     * 不再有折点，也不引入三次曲线形状。
     */
    data class Arc(
        override val start: Offset,
        override val end: Offset,
        /** 起点切线是否水平（否则竖直）；终点切线取另一向。 */
        val startHorizontal: Boolean,
    ) : NoteArrow

    /** 正交折线：起点 → 拐点 → … → 终点（3～5 个点，相邻两点共享 x 或 y，最多三个拐点）。 */
    data class Elbow(val points: List<Offset>) : NoteArrow {
        override val start: Offset get() = points.first()
        override val end: Offset get() = points.last()
    }

    /**
     * 一段三次曲线（只给**没有布点方向**的斜向引线用）。
     *
     * 两端切线仍是垂直的（规则第 5 条）：[c1] 沿「框边法线」外伸、[c2] 沿「行盒边法线」
     * 回缩，所以起点垂直离开框、终点垂直扎向正文，和原来的 L 同一个口径，只是中间那段
     * 不再走直角、改成朝空白那一侧鼓出去（见 `arrowArcFromElbow`）。
     */
    data class Curve(
        override val start: Offset,
        val c1: Offset,
        val c2: Offset,
        override val end: Offset,
    ) : NoteArrow

    /**
     * 两头的直角换成圆弧的折线：「圆弧—直线—圆弧」（2026-12-08 用户定口）。
     *
     * 本行右侧的批注被正文挡着，只能「竖出框 → 沿行间横穿 → 竖着扎进字」，两截竖线都只剩
     * 一个行距上下：画成直角就是「一根横线两头各长了一个钩子」。两头各换成一截 **1/4 椭圆弧**，
     * 整条线斜着离开框、斜着扎向字；起点切线仍垂直于框边（规则第 5 / 9 条），落点那一折的弧
     * 一直吃到落点时，末端切线转到斜向上、箭头顺着它（2026-12-08 用户定口：箭头不能与弧拧着，
     * 「圆弧要指向箭头中心」）。椭圆竖向半径取那一截短竖线，横向拉到它的两倍——正圆的转角
     * 像小方块的内切圆，太急。
     *
     * [points] 是折线骨架，与 [Elbow] 同形；[radii] 与它等长，第 i 个拐点的**竖向**半径，
     * 首尾两点不是拐角、恒为 0（横向半径由 [ARROW_ARC_STRETCH] 推出）。
     */
    data class Rounded(
        val points: List<Offset>,
        val radii: List<Float>,
    ) : NoteArrow {
        override val start: Offset get() = points.first()
        override val end: Offset get() = points.last()
    }
}

/**
 * 给本页每条批注在**整页范围内统一布点**（纯函数，无 Compose 依赖）。
 *
 * 流水线（`docs/旁注布点与引线-实施方案.md` §5）：
 * 1. 正文按行合并成行框，连同图形 / 表格 / 线条一起当障碍；
 * 2. [maximalFreeRects] 一次算出整页的极大空闲矩形（含四个页边距）；
 * 3. [noteCandidates] 为每条批注在整页每块空白上生成候选框，只要**整句放得下**的；
 * 4. [placeNotesByDistance] 按「离原文最近」逐条落位，[shareBlankNotes] 再把同一块空白里的
 *    几条联合布放一次（更能让靠近的那条占近格子、放得下的共用同一块）；
 * 5. 每条框再路由一条指向原文的箭头（小椭圆形态没有箭头）。
 *
 * 不重叠是硬约束；折行都放不下的批注退成原文右下角的小图标（[NoteBubble.compact]，规则 8），
 * 不再整条消失，也不再截断文字。空白的判据仍然只认四类障碍（D-28 第 3 部分）：文字、图形、
 * 表格、线条；块底色 / `margin` / `padding` / 页边距都算空白。**读者高亮标注的底色带例外**
 * （[highlightBands]）：它铺满整行行盒，按实体障碍布点。
 *
 * @param noteInk 本页上有墨迹的批注（`note` 非空；[NoteInk.rects] 为本页墨迹矩形）。
 * @param obstacles 本页四类障碍（文字 / 图形 / 表格 / 线条）。
 * @param contentBottom 内容区下缘（页坐标）。
 * @param pageRight 页面右边界（页宽）：左边距从 0 起算，右边距到 [pageRight]。
 * @param fontPx 正文主字号（像素）：旁注按 [NOTE_BUBBLE_FONT_RATIO] 缩一号。
 * @param pageBottom 页面下边界（页高）：上下页边距也算空白（D-28），默认到内容区下缘。
 */
internal fun noteBubblePlacementsLegacy(
    noteInk: List<NoteInk>,
    obstacles: NoteObstacles,
    contentLeft: Float,
    contentRight: Float,
    contentBottom: Float,
    pageRight: Float,
    fontPx: Float,
    pageBottom: Float = contentBottom,
    noteStyle: NoteStyle = NoteStyle.forBody(fontPx),
    noteTextSizer: NoteTextSizer = EstimatedNoteTextSizer,
    /**
     * 读者打开了「折叠所有批注」：每条批注都直接退成小图标（贴着划线右端、垂直居中，§1.6），
     * 不量空白、不排文字框、不画引线（`false` = 照常布点）。
     */
    collapseAll: Boolean = false,
    /**
     * 小图标的 em 尺寸（**物理像素**，调用方按 [NOTE_ICON_FONT_DP] × 当前密度算好）。
     * 图标是固定大小的记号，与批注字号、正文字号都无关；缺省用 [NOTE_ICON_FONT_DP]（纯几何单测口径）。
     */
    iconEmPx: Float = NOTE_ICON_FONT_DP,
    /**
     * 框有没有看得见的底 / 边框（`ReaderSettings.noteBackground || noteBorder`）。
     *
     * 两者都关掉时框是透明的：**放不放得下**按字墨迹量（[NoteMetrics.lineCapacity]），
     * 行距那一段不占空白；框本身仍按整行行盒画、按整行行盒让位——那是批注自己的行距，
     * 也就是读者看到的默认间距，不缩。
     */
    noteFramed: Boolean = true,
    /**
     * 本页**高亮标注的底色带**（页坐标，一行一个矩形）。
     *
     * 高亮把整行行盒都铺上颜色，那一截不再是「行距空白」：批注压上去就会坐在读者的
     * 高亮色里（2026-12-11 真机「拉动弹簧」）。布点把它们当障碍，且不限于「有批注的高亮」。
     * 划线标注不传：它只画一条线，行盒其余部分仍是空白。
     */
    highlightBands: List<Rect> = emptyList(),
): List<NoteBubble> {
    if (noteInk.isEmpty()) return emptyList()
    // 分阶段计时：真机上「一页十条批注」慢的时候，要知道是切空白、量候选、还是排位置慢。
    val placeMark = TimeSource.Monotonic.markNow()
    noteArrowRouteTries = 0
    val metrics = NoteMetrics(
        noteStyle,
        framed = noteFramed,
        fontBoxPx = noteTextSizer.fontBoxPx(noteStyle.fontPx),
        ascentPx = noteTextSizer.fontAscentPx(noteStyle.fontPx),
        bodyPx = fontPx.coerceAtLeast(1f),
    )
    val body = fontPx.coerceAtLeast(1f)
    val small = metrics.em
    val lineH = metrics.lineH
    val marginX = metrics.marginX
    val marginY = metrics.marginY
    // 批注与批注的**纵向**最小间距：带底色 / 边框时框本身就是边界，两个框可以边贴边——
    // 框内自带内边距，再留 0.1em 会让两行批注之间白空一截，逼得后一条去压正文
    // （2026-12-08 真机「变化」：上方只剩 65px，框高 60.3px，按 0.1em 差 4px 放不下）。
    // 透明框仍按字墨迹留 0.1em（两段字墨迹贴在一起会看成同一段）。
    val noteGapY = if (noteFramed) 0f else marginY
    // 旁注框与墨迹之间留一线：贴在字上会让人觉得把正文框进去了。
    val gap = body * 0.25f

    // 整页（含四个页边距）都是可放旁注的空白：障碍之外哪里空就放哪里。
    val pageBounds = Rect(
        0f,
        0f,
        max(contentRight, pageRight),
        max(contentBottom, pageBottom),
    )
    // 框离屏幕边留一点，避免看起来像被裁掉一条（§2.2）。
    val blankBounds = Rect(
        pageBounds.left + metrics.edge,
        pageBounds.top + metrics.edge,
        pageBounds.right - metrics.edge,
        pageBounds.bottom - metrics.edge,
    )

    // 固定顺序：锚点自上而下，同高按 id —— 布点结果只跟输入几何有关，可复现。
    val ordered = noteInk
        .filter { it.text.isNotBlank() && it.rects.isNotEmpty() }
        .sortedWith(compareBy({ it.rects.minOf { r -> r.top } }, { it.annotationId }))
    if (ordered.isEmpty()) return emptyList()

    // 一条都分不到位置的批注不再消失：贴着划线右端退成小椭圆（§1.6）。
    // 图标尺寸是固定的一号（[NOTE_ICON_FONT_DP]）：批注字号、正文字号怎么调，这颗记号都不变。
    val iconW = max(iconEmPx, 4f)
    val iconH = max(iconEmPx * NOTE_ICON_ASPECT, 3f)
    // 同一个锚点掉出多个小椭圆时，向下错开一个图标高（§1.6），不叠成一摞。
    val icons = ArrayList<Rect>()
    fun iconBubble(note: NoteInk): NoteBubble {
        var icon = noteIconRect(note, gap * 0.4f, iconW, iconH, pageBounds)
        var guard = 0
        while (icons.any { it.overlaps(icon) } && guard < 16) {
            // 整个图标一起下移：上下边必须同加，只抬下边会把矩形压成零高度，
            // 后面那条就再也判不出重叠（三条批注压在同一句上时会叠成一摞）。
            val step = iconH + marginY
            icon = Rect(icon.left, icon.top + step, icon.right, icon.bottom + step)
            guard++
        }
        icons += icon
        return NoteBubble(
            annotationId = note.annotationId,
            text = note.text.trim(),
            leftPx = icon.left,
            topPx = icon.top,
            widthPx = iconW,
            heightPx = iconH,
            maxLines = 1,
            argb = note.argb,
            fontPx = small,
            compact = true,
        )
    }
    // 读者打开「折叠所有批注」：整页只留小图标，不量空白也不排文字框
    //（省掉切空白 / 量候选两步，翻页时这一页的旁注几乎不花时间）。
    if (collapseAll) return ordered.map { iconBubble(it) }
    // 正文行：优先用渲染层给的「行框 + 块序号」（§1.5）；缺失时退回按 y 合并行框、块号一律 0。
    val rawLines = obstacles.textLines.ifEmpty {        // 没有块序号时按「行距 > 行高 × 1.5」断段（§1.5 的退化路径）。
        val merged = mergeTextLineRects(obstacles.textInk, body)
            .sortedWith(compareBy({ it.top }, { it.left }))
        var block = 0
        var prev: Rect? = null
        merged.mapIndexed { index, r ->
            if (prev != null && r.top - prev!!.bottom > prev!!.height * 1.5f) block++
            prev = r
            NoteTextLine(rect = r, blockId = block, index = index)
        }
    }
    // 每行的「字墨迹上下缘」：行盒上下那半段行距是空白，正上 / 正下 按字的位置量 1rem（§2.1）。
    val lines = rawLines.map { line ->
        val ink = tightLineInk(line.rect, obstacles.arrowInk)
        line.copy(inkTop = ink.top, inkBottom = ink.bottom)
    }
    // 障碍仍是「文字墨迹（含列表圆点）+ 图形 + 表格 + 线条」：块底色 / padding / 页边距算空白。
    // **文字取字墨迹、不取行盒**（2026-10-24 用户定口）：行盒上下各有一段行距（≈10px），
    // 那一段本来就是空白，批注贴着字墨迹留 0.1em 就能放进去；行盒只有**带边框时**才算实心
    // （边框在 strokes 里，仍是硬障碍）。
    val textObstacles = tightTextInk(obstacles.textInk, obstacles.arrowInk)
    // 高亮底色带也是实体：文字障碍被收紧到字墨迹后，行盒上下那半段行距本来算空白，
    // 可高亮把整条行盒都涂上了颜色，批注压上去就是坐在底色里（2026-12-11 真机「拉动弹簧」）。
    val baseObstacles = textObstacles + obstacles.figures + obstacles.tables +
        obstacles.strokes + highlightBands
    // 障碍按横向 / 纵向最小留白外扩后再切空白：横向只留 2px（2026-11-02 用户定口：
    // 非出线侧空间不足时可压到 2px），纵向仍按 0.1em。近侧 1rem / 0.5em 由候选生成再补。
    val inflatedObstacles = baseObstacles.map { inflateRect(it, NOTE_MIN_MARGIN_PX, marginY) }
    // 箭头避让另用逐字墨迹（能穿两字之间与标点前后）；没有逐字几何时才退回行框。
    val arrowGlyphs = obstacles.arrowInk.ifEmpty { obstacles.textInk }
    // 行盒（正文每一行的框）：竖着进时箭头停在它的边框上（引线规则第 9 条）。
    val lineBoxes = lines.map { it.rect }
    val arrowSolids = obstacles.figures + obstacles.tables + obstacles.strokes
    // 空白表跨排版缓存：只改批注文字 / 回翻重排时障碍不变，切分结果直接复用（见 [FreeRectCache]）。
    val freeMinW = max(small * 1.2f, 1f)
    // 框是透明的（读者关掉底色与边框）时行距那一段不占地方：整行宽、只放得下字墨迹的
    // 段间空白也是一块能用的空白，不能在这里就按整行行盒丢掉（2026-12-08 用户定口）。
    val freeMinH = if (metrics.framed) lineH else metrics.inkHeight(1)
    val freeRects = FreeRectCache.getOrCompute(blankBounds, inflatedObstacles, freeMinW, freeMinH) {
        maximalFreeRects(blankBounds, inflatedObstacles, freeMinW, freeMinH)
    }
    val freeMs = placeMark.elapsedNow().inWholeMilliseconds
    // 格子索引每页建一次、各条批注共享只读：建格真机实测 ~25ms/次（62 块空白，解释执行 +
    // 装箱 HashMap），一页 9 条批注就是 9 次；索引只建这一次，每次调用的查询壳
    // （查询缓存 / 去重戳）仍逐次自建（见 [FreeRectIndex]）。
    val rectIndex = FreeRectIndex(freeRects)

    // 同一行有多条批注时，落在这一行上方 / 下方的框要让过**左侧那条**首字那一格
    // （2026-10-24 用户定口：第一个字的下方 / 上方要空着，好让它的引线接进去）。
    // 这里先按行算出「每条批注在这一行的最左墨迹」，再给每条批注汇总「其他批注」的那张表。
    val rowLefts = ordered.associate { n ->
        val perRow = HashMap<Int, Float>()
        for (r in n.rects) {
            val row = nearestLineIndex(r, lines) ?: continue
            perRow[row] = min(perRow[row] ?: Float.MAX_VALUE, r.left)
        }
        n.annotationId to perRow
    }
    val otherRowLefts = ordered.associate { n ->
        val merged = HashMap<Int, Float>()
        for ((id, perRow) in rowLefts) {
            if (id == n.annotationId) continue
            for ((row, left) in perRow) merged[row] = min(merged[row] ?: Float.MAX_VALUE, left)
        }
        n.annotationId to merged
    }
    // 候选：整页每块空白都算（规则 1 只比距离，不再按圈分批要空白），
    // 而且只要**整句放得下**的候选项——规则 8 取消了截断：折行都放不下就直接塌成小图标。
    fun generate(note: NoteInk, sizer: NoteTextSizer): List<NoteCandidate> = noteCandidates(
        note = note,
        lines = lines,
        freeRects = freeRects,
        rectIndex = rectIndex,
        metrics = metrics,
        sizer = sizer,
        // 「一个汉字」按正文字号算：斜向摆法要据此把框挪开首 / 末字符。
        charWidthPx = body,
        otherRowLeft = otherRowLefts.getValue(note.annotationId),
        contentRight = contentRight,
        contentLeft = contentLeft,
        scope = NoteCandidateScope.ALL,
        completeOnly = true,
    )

    // 候选生成逐条独立：并行跑、按固定顺序合并，输出与串行逐字相同。共用的可变状态只有
    // 尺子缓存，各条改用独立实例（引擎尺子是纯函数 + 进程级缓存，线程口径见
    // [orilumn.reader.engine.skia.NoteTextLayout]）；空白表的格子索引（[rectIndex]）
    // 只读共享。runBlocking 只阻塞布点车道自己，工作线程在默认池上。
    val generated = runBlocking {
        ordered.map { note ->
            async(Dispatchers.Default) {
                val sizer = if (noteTextSizer is CachingNoteTextSizer) {
                    CachingNoteTextSizer(noteTextSizer.delegate)
                } else {
                    noteTextSizer
                }
                note.annotationId to generate(note, sizer)
            }
        }.awaitAll().toMap()
    }
    val candidatesByNote = HashMap<Long, List<NoteCandidate>>(ordered.size)
    for (note in ordered) {
        val list = generated.getValue(note.annotationId)
        if (list.isNotEmpty()) candidatesByNote[note.annotationId] = list
    }

    val candMs = placeMark.elapsedNow().inWholeMilliseconds - freeMs
    // 规则 1：谁离自己的原文最近，谁先拿位置；规则 6 / 7：同一块空白里的几条再联合布放，
    // 让离得近的那条占近格子，放得下的就共用一块空白（不许先到先得把别人的近位占掉）。
    val greedy = placeNotesByDistance(
        ordered,
        candidatesByNote,
        marginX,
        noteGapY,
        small,
        // 正上 / 正下必须留满 1rem；滑动端同样按这条门槛守（删掉了「最小缝」兜底）。
        metrics.preferredMargin,
        metrics = metrics,
    )
    val choices = shareBlankNotes(
        notes = ordered,
        choices = greedy,
        candidatesByNote = candidatesByNote,
        marginX = marginX,
        marginY = noteGapY,
        em = small,
        minVerticalGap = metrics.preferredMargin,
        metrics = metrics,
    )
    val assignMs = placeMark.elapsedNow().inWholeMilliseconds - freeMs - candMs
    val assigned = choices.associateBy { it.note.annotationId }
    // 框的位置就是候选算出来的位置：不再做「落在某一行左右的框按这一行的行盒竖直居中」
    // 的收尾微调（2026-12-09 用户定口：有段间距时，按行盒居中会把框拉到离原文很远的地方）。
    //
    // 只剩一件必要的事：相邻两块空白带拼在一起时，两条框可能贴得比最小纵向间距还近，
    // 这里沿竖直方向把它们**顶开**到 [noteGapY]（各自不越出自己的空白带，推不动就留原位）。
    val chosen = assigned
    // 一条都分不到的批注退成小椭圆（[iconBubble]）。
    val out = ordered.map { note ->
        val choice = chosen[note.annotationId]
        if (choice == null) {
            iconBubble(note)
        } else {
            NoteBubble(
                annotationId = note.annotationId,
                text = note.text.trim(),
                leftPx = choice.candidate.rect.left,
                topPx = choice.candidate.rect.top,
                widthPx = choice.candidate.rect.width,
                heightPx = choice.candidate.lines * lineH,
                maxLines = choice.candidate.lines,
                argb = note.argb,
                fontPx = small,
                padRightPx = metrics.rightPadFor(note.text),
            )
        }
    }

    val inkById = noteInk.associateBy { it.annotationId }
    val bubbleRects = out.filterNot { it.compact }.associate { b ->
        val h = if (b.heightPx > 0f) b.heightPx else b.maxLines * lineH
        b.annotationId to Rect(b.leftPx, b.topPx, b.leftPx + b.widthPx, b.topPx + h)
    }
    // 框里**看得见的那块**：透明框上下各有半截行距不落墨，邻批注的引线要按字墨迹量
    // 两行之间的中线（见 [routeNoteArrow] 的 `otherInk`）。
    val bubbleInks = out.filterNot { it.compact }.associate { b ->
        b.annotationId to metrics.solidRect(bubbleRects.getValue(b.annotationId), b.maxLines)
    }
    // 逐条路由：先画的先占位置，后画的把已画引线当软障碍（尽量不交叉）。
    //
    // 谁先画：**框在上方的那几条先画**（2026-11-01 用户定口，真机「函数体」/「内 {}」）。
    // 同一行的两条批注都要穿过同一段行间空白时，上方的框只有上方那条走廊可走，
    // 下方的框上下都能绕；先画下方的，就会把上面的那条挤到与它叠在一起。
    // 先把上方的路线留给上方的框，后画的看得见它，自然会往另一侧让。
    val routeOrder = out.sortedBy { b ->
        if (chosen[b.annotationId]?.candidate?.side.isAboveFamily) 0 else 1
    }
    val drawn = ArrayList<NoteArrow>(out.size)
    val arrowById = HashMap<Long, NoteArrow?>(out.size)
    var routeMaxMs = 0L
    for (b in routeOrder) {
        // 小图标形态没有可指向的框，本来就不画箭头（§2.1）。
        if (b.compact) continue
        // 箭头用逐字墨迹（能穿两字之间）；布点仍用行框。
        val ink = inkById[b.annotationId]?.arrowInk.orEmpty()
        val self = bubbleRects.getValue(b.annotationId)
        // 引线规则第 6 条（2026-10-25 用户定口）：位置定下来后，比一比框离**选区开头**近
        // 还是离**选区末尾**近——近哪头就指哪一头，不再固定指「决定落位的那一行」。
        val anchorRow = noteArrowRow(
            bubble = self,
            ink = ink,
            lines = lines,
            fallbackRow = chosen[b.annotationId]?.candidate?.anchorRow ?: -1,
        )
        val targetInk = if (anchorRow in lines.indices) {
            ink.filter { nearestLineIndex(it, lines) == anchorRow }
        } else {
            emptyList()
        }
        // 引线的 0.5em 收角按**选区矩形**量（引线规则第 4 条，取同一个目标行）：
        // 布点的一个字已改按逐字墨迹量（2026-11-29），两把尺子分开；墨迹口径只会把横向走廊放宽，
        // 这里的收角不必跟着改。
        val inkRects = inkById[b.annotationId]?.rects.orEmpty()
        val cornerInk = if (anchorRow in lines.indices) {
            inkRects.filter { nearestLineIndex(it, lines) == anchorRow }
        } else {
            emptyList()
        }
        // 选区贴在目标行的行首 / 行末时，正上 / 正下的引线改走那一侧的页边空白（L 形）：
        // 布点已经按同一口径把框伸出去（见 noteCandidates 的 corridorLeft）。
        val marginSide = if (anchorRow in lines.indices) {
            noteRowMarginSide(inkRects, lines, anchorRow, body)
        } else {
            0
        }
        val others = out.asSequence()
            .filter { it.annotationId != b.annotationId && !it.compact }
            .mapNotNull { bubbleRects[it.annotationId] }
            .toList()
        val otherInks = out.asSequence()
            .filter { it.annotationId != b.annotationId && !it.compact }
            .mapNotNull { bubbleInks[it.annotationId] }
            .toList()
        val routeMark = TimeSource.Monotonic.markNow()
        val arrow = routeNoteArrow(
            bubble = self,
            inkRects = ink,
            glyphs = arrowGlyphs,
            solids = arrowSolids,
            otherBubbles = others,
            otherInk = otherInks,
            drawnArrows = drawn,
            lineH = lineH,
            noteLines = b.maxLines,
            side = chosen[b.annotationId]?.candidate?.side,
            // 行盒：高亮标注停在行盒边框上；划线标注进得行盒，但停在墨迹 / 划线外侧（引线规则第 9 条）。
            lineBoxes = lineBoxes,
            targetInk = targetInk,
            rowBoxEntry = inkById[b.annotationId]?.rowBoxEntry == true,
            underlineBands = inkById[b.annotationId]?.underlineRects.orEmpty(),
            pageLines = obstacles.arrowLines,
            cornerInk = cornerInk,
            marginSide = marginSide,
            bubbleSolid = noteFramed,
        )
        val routeMs = routeMark.elapsedNow().inWholeMilliseconds
        if (routeMs > routeMaxMs) routeMaxMs = routeMs
        if (arrow != null) drawn += arrow
        arrowById[b.annotationId] = arrow
    }
    val routed = out.map { b ->
        if (b.compact) b else b.copy(arrow = arrowById[b.annotationId])
    }
    Logger.d(
        "Orilumn.NOTE",
        "NOTE-PLACE notes=${ordered.size}" +
            " free=$freeMs cand=$candMs assign=$assignMs" +
            " route=${placeMark.elapsedNow().inWholeMilliseconds - freeMs - candMs - assignMs}" +
            " tries=$noteArrowRouteTries" +
            " routeMax=$routeMaxMs" +
            " total=${placeMark.elapsedNow().inWholeMilliseconds}",
    )
    return routed
}

/** 全页分配的结果：这条批注最终用哪个候选框。 */
internal data class NoteChoice(
    val note: NoteInk,
    val candidate: NoteCandidate,
)

/**
 * 一条批注的**基准行**：所选文字在本页的**最后一行**（多行选区以末行为基准行）。
 *
 * 同一行分组、行自上而下都按它排序；同行的先后由分配阶段按「先最右那条、其余从左到右」决定。
 * 旧实现拿整段墨迹并集的最近行，
 * 多行选区会被算成**首行**，于是同一条末行上的几条批注被拆进不同组、位置互相打架。
 */
private fun noteBaseRow(rects: List<Rect>, lines: List<NoteTextLine>): Int? =
    rects.mapNotNull { nearestLineIndex(it, lines) }.maxOrNull()

/**
 * 「与原文横向完全错开」的**隔行**批注：引线的横段该贴着**框边**走，再折成竖线落到原文上。
 *
 * 引线规则第 6 条（2026-12-09 用户定口，真机「就像」）：框与原文在 x 轴上没有重叠时，
 * 横段若留在原文那一侧，剩下的那截竖段只有十几像素，圆角一吃就成了 45° 的斜箭头——
 * 读者看到的是「箭头没有垂着指向原文」。把横段抬到框边那一行（整条线仍在框外），
 * 竖段就有一整行高，末端才真的垂直。
 *
 * 返回框朝原文那条边的 y（框在上方给下边，在下方给上边）；不是隔行或横向有重叠时给 null。
 */
private fun interlineLeaderY(
    bubble: Rect,
    box: Rect,
    lineBoxes: List<Rect>,
    anchor: Rect,
): Float? {
    if (lineBoxes.size < 3) return null
    val above = bubble.bottom <= anchor.top + NOTE_GEOM_EPS
    val below = bubble.top >= anchor.bottom - NOTE_GEOM_EPS
    if (!above && !below) return null
    // 横向必须完全错开：有重叠时「正上 / 正下」竖着进本来就成立。
    val disjoint = bubble.right <= anchor.left + NOTE_GEOM_EPS ||
        bubble.left >= anchor.right - NOTE_GEOM_EPS
    if (!disjoint) return null
    fun rowOf(y: Float): Int = lineBoxes.indexOfFirst { it.top <= y && it.bottom >= y }
    val bubbleRow = rowOf(bubble.center.y)
    val targetRow = rowOf(box.center.y)
    if (bubbleRow < 0 || targetRow < 0 || abs(bubbleRow - targetRow) < 2) return null
    return if (above) bubble.bottom else bubble.top
}

/**
 * 引线该指哪一行（引线规则第 6 条，2026-10-25 用户定口）。
 *
 * 框的位置定下来以后，比一比框离**选区开头**（首字左上角）近、还是离**选区末尾**
 * （末字右下角）近：近开头就指首行，近末尾就指末行。差一个行高以内算同样近，
 * 同样近仍贴基准行（末行，2026-12-24 用户定口）。单行选区不用挑，仍是它自己那一行；
 * 逐字几何量不出来时退回 [fallbackRow]（哪一行决定落位就指哪一行，旧口径）。
 */
internal fun noteArrowRow(
    bubble: Rect,
    ink: List<Rect>,
    lines: List<NoteTextLine>,
    fallbackRow: Int = -1,
): Int {
    if (ink.isEmpty() || lines.isEmpty()) return fallbackRow
    val rows = ink.mapNotNull { nearestLineIndex(it, lines) }.distinct()
    if (rows.size <= 1) return rows.firstOrNull() ?: fallbackRow
    val start = ink.minWithOrNull(compareBy({ it.top }, { it.left })) ?: return fallbackRow
    val end = ink.maxWithOrNull(compareBy({ it.bottom }, { it.right })) ?: return fallbackRow
    val startRow = nearestLineIndex(start, lines) ?: return fallbackRow
    val endRow = nearestLineIndex(end, lines) ?: return fallbackRow
    if (startRow == endRow) return startRow
    // 量到**点**（开头 = 首字左上角、末尾 = 末字右下角），不量整行矩形：
    // 首行那一段很长时，拿整行去量会把它算成「很近」，框明明在末尾旁边也会指回开头。
    fun toPoint(px: Float, py: Float): Float {
        val dx = when {
            px < bubble.left -> bubble.left - px
            px > bubble.right -> px - bubble.right
            else -> 0f
        }
        val dy = when {
            py < bubble.top -> bubble.top - py
            py > bubble.bottom -> py - bubble.bottom
            else -> 0f
        }
        return sqrt(dx * dx + dy * dy)
    }
    // 差一个行高以内算同样近（同档），同样近仍贴基准行：指末行（2026-12-24 用户定口）。
    // 真机 ch=373 id=5：首行角点 113.3px、末行末字（窄字形，墨迹右缘比行盒窄一截）角点
    // 117.1px——浮点零头判给首行，框上移 7px 锚行就翻向；新版规则 §14「那一头引线更短」
    // 也站在末行（末行是通畅横线，首行要绕上去 274px）。
    val lineH = lines.maxOf { it.rect.height }
    return if (toPoint(start.left, start.top) + lineH < toPoint(end.right, end.bottom)) startRow else endRow
}

/**
 * 批注墨迹落在 [rowIndex] 这一行上的**最右缘**：同一行取位顺序的键。
 *
 * 多行选区只看末行那一段，不看整段并集——首行很长、末行很短时，并集右缘会把它排到
 * 实际更靠右的批注前面，先挑顺序就乱了。
 */
private fun noteRightOnRow(rects: List<Rect>, lines: List<NoteTextLine>, rowIndex: Int): Float {
    val onRow = rects.filter { nearestLineIndex(it, lines) == rowIndex }
    return (onRow.ifEmpty { rects }).maxOf { it.right }
}



/**
 * 文字障碍按**字墨迹**收紧（2026-10-24 用户定口）：只收纵向，横向仍是整行范围。
 *
 * 行框（`textInk`）是高 = 行高的盒子，上下各有约半段行距（正文 48 / 行高 69 时约 10px）不是字。
 * 那一段本来就该算空白——批注贴字墨迹留 0.1em 就不会压字，所以行距能用来放批注。
 * 横向故意**不**收到字墨迹：收窄了就会把「词与词之间的小缝」当成能放批注的地方（§2.1 禁止）。
 *
 * 逐字墨迹 [glyphInk] 缺失（或某行没有对应字，例如列表圆点、占位框）时原样返回该行。
 */
internal fun tightTextInk(textInk: List<Rect>, glyphInk: List<Rect>): List<Rect> {
    if (textInk.isEmpty() || glyphInk.isEmpty()) return textInk
    return textInk.map { tightLineInk(it, glyphInk) }
}

/** 单个行盒按字墨迹收紧纵向范围（横向仍是整行；无字时原样返回）。 */
internal fun tightLineInk(line: Rect, glyphInk: List<Rect>): Rect {
    var top = Float.MAX_VALUE
    var bottom = -Float.MAX_VALUE
    for (g in glyphInk) {
        val cy = g.center.y
        if (cy < line.top || cy > line.bottom) continue
        if (g.right <= line.left || g.left >= line.right) continue
        top = min(top, g.top)
        bottom = max(bottom, g.bottom)
    }
    return if (bottom <= top) line else Rect(line.left, top, line.right, bottom)
}

/**
 * 空白表的跨排版缓存（性能优化，方案见 docs/旁注布点-性能优化方案.md §2.1）。
 *
 * 空白表只依赖（版面边界 + 障碍集 + 最小宽高），**不依赖批注文字**：只改批注文字、
 * 回翻重排时障碍逐字节相同，却每次重切（真机 free 段 0.35~0.46s）。这里按键缓存切分结果。
 *
 * 键存**完整输入**做结构相等比较，不是只存哈希——哈希碰撞串页不可接受，而障碍表
 * 单页只有几百个矩形，比较与存储都可忽略。LRU 保 8 页：翻页回看的邻页数量级就够，
 * 内存单页几 KB。布点车道与并行候选块可能并发进来，锁住。
 */
internal object FreeRectCache {
    private const val MAX_ENTRIES = 8

    private data class Key(
        val bounds: Rect,
        val obstacles: List<Rect>,
        val minW: Float,
        val minH: Float,
    )

    private val cache = object : LinkedHashMap<Key, List<Rect>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, List<Rect>>): Boolean =
            size > MAX_ENTRIES
    }

    /** 命中返回同一列表实例（[maximalFreeRects] 的结果只读共享）；未命中现算并存入。 */
    fun getOrCompute(
        bounds: Rect,
        obstacles: List<Rect>,
        minW: Float,
        minH: Float,
        compute: () -> List<Rect>,
    ): List<Rect> = kotlin.synchronized(cache) {
        val key = Key(bounds, obstacles, minW, minH)
        cache[key] ?: compute().also { cache[key] = it }
    }

    /** 测试用：清空缓存，回到冷启动状态。 */
    fun clear() = kotlin.synchronized(cache) { cache.clear() }
}

/**
 * 整页的**极大空闲矩形**（MaxRects，Jylänki《A Thousand Ways to Pack the Bin》§2.2）。
 *
 * 与已经移除的「四块互斥切分」不同：每个障碍把相交的空闲矩形切成上 / 下 / 左 / 右后，
 * **只剪掉被其他空闲矩形包含的那些**，不做「切完就再也看不到」的互斥划分。
 * 于是障碍之间的错位切口不会把跨过切口的大块空白切碎，后面仍能找到它。
 *
 * @param bounds 页面边界（含四个页边距）。
 * @param obstacles 四类障碍（已按行合并的文字行框 / 图形 / 表格 / 线条）。
 * @param minW/minH 低于这个尺寸的碎片直接丢弃（候选阶段还会做更严的淘汰）。
 * @param maxRects 空闲矩形上限：极端页面上按面积保留前 N 个（只影响观感，不影响正确性）。
 */
internal fun maximalFreeRects(
    bounds: Rect,
    obstacles: List<Rect>,
    minW: Float,
    minH: Float,
    maxRects: Int = 3000,
): List<Rect> {
    if (bounds.width < minW || bounds.height < minH) return emptyList()
    var free = listOf(bounds)
    for (o in dedupeRects(obstacles)) {
        if (o.right <= bounds.left || o.left >= bounds.right ||
            o.bottom <= bounds.top || o.top >= bounds.bottom ||
            o.width <= 0f || o.height <= 0f
        ) {
            continue
        }
        val next = ArrayList<Rect>(free.size + 4)
        for (f in free) {
            if (!f.overlaps(o)) {
                next += f
                continue
            }
            // 标准 MaxRects 四切：左 / 右两道**整高**，上 / 下两道**整宽**（会互相重叠，
            // 由 pruneFreeRects 剪掉被包含的那些）。这正是它比「四块互斥切分」强的地方：
            // 跨过障碍切口的大块空白仍然作为一整条保留下来。
            if (o.left > f.left + NOTE_GEOM_EPS) {
                next += Rect(f.left, f.top, min(o.left, f.right), f.bottom)
            }
            if (o.right < f.right - NOTE_GEOM_EPS) {
                next += Rect(max(o.right, f.left), f.top, f.right, f.bottom)
            }
            if (o.top > f.top + NOTE_GEOM_EPS) {
                next += Rect(f.left, f.top, f.right, min(o.top, f.bottom))
            }
            if (o.bottom < f.bottom - NOTE_GEOM_EPS) {
                next += Rect(f.left, max(o.bottom, f.top), f.right, f.bottom)
            }
        }
        free = pruneFreeRects(next, minW, minH)
        if (free.isEmpty()) break
    }
    val capped = if (free.size > maxRects) {
        free.sortedByDescending { it.width * it.height }.take(maxRects)
    } else {
        free
    }
    return capped.sortedWith(compareBy({ it.top }, { it.left }, { it.right }, { it.bottom }))
}

/** 去掉被其他空闲矩形包含的碎片（MaxRects 的 prune），并按最小尺寸过滤。 */
private fun pruneFreeRects(rects: List<Rect>, minW: Float, minH: Float): List<Rect> {
    val kept = ArrayList<Rect>(rects.size)
    outer@ for (i in rects.indices) {
        val r = rects[i]
        if (r.width < minW || r.height < minH) continue
        for (j in rects.indices) {
            if (j == i) continue
            val other = rects[j]
            if (!containsRect(other, r)) continue
            // 完全相同的两块只留输入顺序靠前的那块。
            if (!containsRect(r, other) || j < i) continue@outer
        }
        kept += r
    }
    return kept
}

/** [outer] 是否包含 [inner]（四边都不比它紧，留 [NOTE_GEOM_EPS] 容差）。 */
private fun containsRect(outer: Rect, inner: Rect): Boolean =
    outer.left <= inner.left + NOTE_GEOM_EPS &&
        outer.top <= inner.top + NOTE_GEOM_EPS &&
        outer.right >= inner.right - NOTE_GEOM_EPS &&
        outer.bottom >= inner.bottom - NOTE_GEOM_EPS

/** 四边取整去重：重复的障碍不必反复切同一块空白。 */
private fun dedupeRects(rects: List<Rect>): List<Rect> {
    if (rects.size < 2) return rects
    val seen = HashSet<Long>()
    val out = ArrayList<Rect>(rects.size)
    for (r in rects) {
        val l = r.left.roundToInt()
        val t = r.top.roundToInt()
        val rr = r.right.roundToInt()
        val b = r.bottom.roundToInt()
        val key = (l.toLong() shl 48) xor (t.toLong() shl 32) xor (rr.toLong() shl 16) xor b.toLong()
        if (seen.add(key)) out += Rect(l.toFloat(), t.toFloat(), rr.toFloat(), b.toFloat())
    }
    return out
}

/**
 * 把逐字墨迹合并成**正文行框**（障碍物用）。
 *
 * 同一行的字按横向区间合并，词间空隙一并盖住（不让旁注钻进词与词之间），
 * 但左右两栏之间的大空隙不合并。行高取这一带墨迹的上下缘。
 */
internal fun mergeTextLineRects(rects: List<Rect>, fontPx: Float): List<Rect> {
    if (rects.isEmpty()) return emptyList()
    val mergeGap = fontPx * 0.45f
    val sorted = rects.sortedWith(compareBy({ it.top }, { it.left }))
    val out = mutableListOf<Rect>()
    var i = 0
    while (i < sorted.size) {
        val band = mutableListOf<Rect>()
        var top = sorted[i].top
        var bottom = sorted[i].bottom
        var j = i
        while (j < sorted.size && sorted[j].top < bottom - NOTE_GEOM_EPS) {
            band += sorted[j]
            if (sorted[j].top < top) top = sorted[j].top
            if (sorted[j].bottom > bottom) bottom = sorted[j].bottom
            j++
        }
        band.sortBy { it.left }
        var left = band.first().left
        var right = band.first().right
        for (r in band.drop(1)) {
            if (r.left <= right + mergeGap) {
                if (r.right > right) right = r.right
            } else {
                out += Rect(left, top, right, bottom)
                left = r.left
                right = r.right
            }
        }
        out += Rect(left, top, right, bottom)
        i = j.coerceAtLeast(i + 1)
    }
    return out
}

/**
 * 一组矩形的并集（包围盒）。
 *
 * 调用方保证 [rects] 非空：空表要报「没有这一组」由调用方自己处理（滑动端需要 null）。
 * 以前 `NotePlacement` 用 `reduceOrNull` 另写一遍同样的并集，边界上一处改了另一处不会发现。
 */
internal fun rectUnion(rects: List<Rect>): Rect {
    var left = rects.first().left
    var top = rects.first().top
    var right = rects.first().right
    var bottom = rects.first().bottom
    for (r in rects.drop(1)) {
        if (r.left < left) left = r.left
        if (r.top < top) top = r.top
        if (r.right > right) right = r.right
        if (r.bottom > bottom) bottom = r.bottom
    }
    return Rect(left, top, right, bottom)
}

/** 两个矩形之间的最短距离（相交为 0）。 */
private fun rectDistance(a: Rect, b: Rect): Float {
    val dx = max(0f, max(a.left - b.right, b.left - a.right))
    val dy = max(0f, max(a.top - b.bottom, b.top - a.bottom))
    return sqrt(dx * dx + dy * dy)
}

/**
 * 框到锚点墨迹的**可见空档**：透明框横向把读者看不见的那层内缩补回去
 * （[NoteMetrics.nearInset]，有底色 / 边框时为 0）。
 *
 * 只补横向那一段：正上 / 正下没有那一层；四角补横向、纵向仍是 2px；
 * 框横向压着墨迹（`dx = 0`）时只有竖直缝，那一层内缩不参与。
 *
 * 距离排序必须用它：不补的话透明框的「框边 0.65em」会被算得比「正下 1rem」更近，
 * 正下方那段空档就会输给页边距（2026-12-09）。候选生成与滑动端的名次重算
 * （[slideWithinBlank]）共用它。
 */
internal fun visibleGap(
    rect: Rect,
    ink: Rect,
    padX: Float,
    /** 横向差的权重：1 = 真实距离，[NOTE_RANK_X_WEIGHT] = 名次距离（见该常量）。 */
    xWeight: Float = 1f,
): Float {
    val dx = max(0f, max(rect.left - ink.right, ink.left - rect.right))
    val dy = max(0f, max(rect.top - ink.bottom, ink.top - rect.bottom))
    val gx = if (dx > 0f) (dx + padX) * xWeight else 0f
    return sqrt(gx * gx + dy * dy)
}

/**
 * 小图标落位（§1.6）：**接在划线的右端、与划线垂直居中**，且保证不压原文墨迹。
 *
 * - 划线类（下划线 / 波浪 / 虚线）：用这条标注自己的落墨带 [NoteInk.underlineRects]，
 *   跨行时跟**最后一行**那条线走；
 * - 背景高亮：没有线，就按「线会长在哪里」算 —— 被标注文字的下缘（最后一行行盒底），
 *   图标与那个高度垂直居中，看起来就像挂在整段高亮的右下沿。
 *
 * 椭圆左缘与线尾**不留缝**（[gap] 只用于下方 / 左侧的退路）：椭圆最左一点正好落在线高的
 * 那一行上，看上去就是从线尾长出来的。右端已经贴住页面右缘时依次退：线下方 → 原文右端内侧
 * 的下缘之下 → 线上方 → 线左端外侧；都不在页内才把候选夹回页面（此时只求有记号，不求不压）。
 */
internal fun noteIconRect(note: NoteInk, gap: Float, width: Float, height: Float, page: Rect): Rect {
    val ink = rectUnion(note.rects)
    // 跨行标注的有好几段线：图标跟着最后一行那条走（同高时取最靠右的一段）。
    val line = note.underlineRects.maxWithOrNull(compareBy<Rect>({ it.top }, { it.right }))
    val lineRight = line?.right ?: ink.right
    // 高亮没有线：它的「线」就是这段高亮的下沿（文字墨迹的底边）。
    val lineMid = line?.let { (it.top + it.bottom) / 2f } ?: ink.bottom
    // 咬住线尾：左缘压在线的右端上（再往左 [NOTE_ICON_OVERLAP_EM]），gap 只留给退路。
    val overlap = width * NOTE_ICON_OVERLAP_EM
    val xRight = lineRight - overlap
    val yBelow = ink.bottom + gap
    val yAbove = ink.top - gap - height
    // 顺序：线右端同高 → 线下方 → 原文下缘内侧 → 线上方 → 线左端同高。
    val candidates = listOf(
        Rect(xRight, lineMid - height / 2f, xRight + width, lineMid + height / 2f),
        Rect(xRight, yBelow, xRight + width, yBelow + height),
        Rect(ink.right - width, yBelow, ink.right, yBelow + height),
        Rect(xRight, yAbove, xRight + width, yAbove + height),
        Rect(ink.left - gap - width, lineMid - height / 2f, ink.left - gap, lineMid + height / 2f),
    )
    fun inside(r: Rect) = r.left >= page.left - NOTE_GEOM_EPS && r.top >= page.top - NOTE_GEOM_EPS &&
        r.right <= page.right + NOTE_GEOM_EPS && r.bottom <= page.bottom + NOTE_GEOM_EPS
    // 压不压原文只看**逐行墨迹**：跨行标注的并集是个大包围盒，拿它当障碍，
    // 挂在末行线尾的图标会被自己第一行的字判成「压住了」。
    // 左端那 [NOTE_ICON_OVERLAP_EM] 的压入是**有意的**（咬住线尾），判覆盖时把这一段排除；
    // 不排除的话主选位置永远被自己判成「压住原文」，整页图标都会掉到线下方去。
    fun coversInk(r: Rect) = note.rects.any { it.overlaps(Rect(r.left + overlap, r.top, r.right, r.bottom)) }
    fun clamp(r: Rect): Rect {
        val cx = r.left.coerceIn(page.left, max(page.left, page.right - width))
        val cy = r.top.coerceIn(page.top, max(page.top, page.bottom - height))
        return Rect(cx, cy, cx + width, cy + height)
    }
    candidates.firstOrNull { inside(it) && !coversInk(it) }?.let { return it }
    // 没有完全在页内的：夹回页面内，仍要不压原文，按顺序取第一个；都压才认输。
    candidates.forEach { c ->
        val r = clamp(c)
        if (!coversInk(r)) return r
    }
    return clamp(candidates.first())
}

/** 估一句批注排成一行需要多宽（按字宽粗估，中文/全角按一个字宽，西文按 0.55）。 */
internal fun estimatedNoteTextWidth(text: String, fontPx: Float): Float {
    if (fontPx <= 0f) return 0f
    var widest = 0f
    for (paragraph in text.split('\n')) {
        var px = 0f
        for (ch in paragraph) px += noteCharWidth(ch.code, fontPx)
        if (px > widest) widest = px
    }
    return widest
}

/**
 * 估一句批注要占几行（纯函数，无文字测量依赖）。
 *
 * 中文/日文/韩文/全角与 emoji 按一个字宽，西文按 0.55 个字宽，空白按 0.3 个字宽；
 * 只要不是「本可以整句显示却被省略号截掉」这种一眼能看出的委屈，这个粗估就够了。
 */
internal fun estimatedNoteLines(text: String, widthPx: Float, fontPx: Float): Int {
    if (widthPx <= 0f || fontPx <= 0f) return Int.MAX_VALUE
    var lines = 0
    for (paragraph in text.split('\n')) {
        var px = 0f
        for (ch in paragraph) px += noteCharWidth(ch.code, fontPx)
        lines += max(1, ceil(px / widthPx).toInt())
    }
    return max(lines, 1)
}

private fun noteCharWidth(code: Int, fontPx: Float): Float = when {
    code == 0x20 || code == 0x09 -> fontPx * 0.3f
    code < 0x80 -> fontPx * 0.55f
    isWideCodePoint(code) -> fontPx
    else -> fontPx * 0.55f
}

private fun isWideCodePoint(code: Int): Boolean =
    code in 0x1100..0x115F || // Hangul Jamo
        code in 0x2E80..0xA4CF || // CJK / 假名 / 注音 / 韩文
        code in 0xAC00..0xD7A3 || // Hangul 音节
        code in 0xF900..0xFAFF || // CJK 兼容
        code in 0xFE30..0xFE4F || // CJK 兼容标点
        code in 0xFF00..0xFF60 || // 全角
        code in 0xFFE0..0xFFE6 ||
        code in 0x1F300..0x1FAFF || // emoji
        code in 0x20000..0x3FFFD

/**
 * 箭头避让的一块障碍：矩形 + 它自己的容差（逐字墨迹小，图形 / 旁注框大）。
 *
 * [box] 标记「别人的框」——图形、表格、别的批注框。引线沿这种框的边抹过去不好看
 * （[ARROW_SOLID_CLEAR_EM]），量路径时要单独记一笔（见 [ArrowPath.grip]）；
 * [band] 标记**读者标注划线**的落墨带：引线可以穿过去（2026-12-23 用户定口），所以不判撞线，
 * 只参与行间中线量算与「贴着它抹过去」的扣分（并进 [ArrowPath.hug]）。
 */
private data class ArrowObstacle(
    val rect: Rect,
    val tol: Float,
    val text: Boolean = false,
    val box: Boolean = false,
    val band: Boolean = false,
)

/** 一条候选路径的度量：[clear] 是能否直接采用，[hits] 是全撞时比「穿得少」用的穿透长度。 */
private data class ArrowPath(
    val points: List<Offset>,
    val bends: Int,
    val length: Float,
    val crosses: Int,
    val hits: Float,
    /** 平行段离字墨迹太近的累计量（越小越好）：见 [measureArrowRoute]。 */
    val hug: Float,
    /**
     * 平行段贴着别人的框（图形 / 表格 / 别的批注框）走的累计量（越小越好）。
     *
     * 比 [hug] 靠前、比长度更靠前：少走几十像素不值得贴着人家的框边抹过去
     * （2026-10-30 用户：「可以距离其他批注框稍远一点」）。
     */
    val grip: Float = 0f,
    val entersBubble: Boolean,
    val order: Int,
    /** 横穿**自己锚点那一行的墨迹**（不是停在边上）：这种走法看着就像绕到字外面再扎回去。 */
    val entersInk: Boolean = false,
    /** 形状名次（[ARROW_FORM_STRAIGHT] …）：规则第 1 / 2 / 3 条先定线型。 */
    val form: Int = ARROW_FORM_OTHER,
    /**
     * 这次量的是「横着贴字头」的走法（跨线那截落在目标行盒里，见 [measureArrowRoute] 的
     * `insideLine`）：形状排后备档，而且**不能因为少一折就早停**——更折一次、竖着落到
     * 原文上的走法才有意义。
     */
    val flatOverHead: Boolean = false,
    /**
     * 画出来的末段够不够画箭头（[noteArrowHead] 把箭头长夹在末段的 [ARROW_HEAD_TAIL_RATIO] 以内）。
     *
     * 末段短于 `max(lineH × 0.25, 10px)` 时，箭头只剩零点几像素，读者看到的是一根没有箭头的线
     * ——比多折一次、换一条看得见箭头的路更糟。所以「画得出来」排在形状名次与折数之前
     * （规则第 11 条 / 第 6 条：引线要能指出方向）。
     */
    val drawable: Boolean = true,
    /** 端点为了绕开障碍**突破了 0.5em 内缩**（规则第 4 条）：只在前面的项全打平时才让位。 */
    val breakout: Boolean = false,
    /** 这个突破点直接怼在边的两头（见 [ArrowEdgePoint.corner]）：不进择优顺序，只做兜底判据。 */
    val corner: Boolean = false,
    /**
     * 画出来的折数（= 顶点数 - 2）：末段短到画不下箭头时按第 11 条省掉，那一折**不算**。
     *
     * 择优比的是**读者看到的形状**，不是模板里的点数。真机「讨论」（2026-10-30）：出口贴到
     * 邻框右边（1545）再回来的那条，模板是「竖 → 横 → 竖」，末折只有 6px 会被删掉，
     * 画出来和「竖 → 横」一模一样、却短了一半；按模板点数比，它多一折，只能让位给绕到框右端
     * （1756）的那条，引线白白多走两百多像素。
     */
    val rawBends: Int = bends,
    /**
     * 这条 L 是「页边距里的 L」（行首 / 行末例外）：框在页边空白那一侧、整体在目标字
     * 上方 / 下方，引线从框边竖下去（上来）再从页边空白横着停在端字行盒朝页边那一侧
     * 的边框上（横段不侵进行盒）。
     *
     * 收尾时四角一律换成 [routeNoteArrow] 里的 `cornerRoute()`（规则第 2 条）。这一条不能换：
     * cornerRoute 的横段从框的**侧边**横出去，落点仍在选区收角带里——框贴着页边距时，
     * 那一竖会正好落在两个字的缝里（真机「在几章中」：x≈134.3 夹在「在」「几」之间）。
     */
    val marginLeg: Boolean = false,
    /**
     * 短空档横线（[routeNoteArrow] 里的 `shortGapSideHorizontal`）横线与框脱开时补的那一折：
     * 收尾时**保留成圆角**，不整条扫成一根长弧（2026-12-24 用户：弧线太长了——横段要留在
     * 缝里，读者才看得出它走在两行中间）。
     */
    val shortGapCorner: Boolean = false,
) {
    val clear: Boolean get() = hits <= 1e-4f && !entersBubble && !entersInk

    /**
     * 通畅路径的择优顺序（引线规则第 7 / 1 / 3 / 2 / 6 / 8 条），逐项与 [arrowClearBeats] 一致：
     * **交叉数（0 条优先）→ 可画（末段画得下箭头）→ 形状名次 → 折数少 → 穿字少（0.5px）→
     * 贴框（精确）→ 更短（0.5px）→ 贴字（0.5px）→ 是否突破 0.5em → 候选顺序**。
     *
     * 交叉仍然排第一（2026-10-25 用户定口）：两个批注的引线不得交叉，宁可多折一次
     * 也要绕开已经画好的那条。形状名次排在折数之前，是因为「正下一条竖线」「四角 L 形」
     * 「左右被字挡住走 下横上」这几种线型是规则直接点名的，不能因为多一折就丢掉。
     *
     * 2026-10-28 用户定口：**避开文字压过更短**（第 8 条在前），所以穿字量排在长度之前；
     * 「不往反方向起步」与「末段够长」两条**没有规则依据**，整条删掉——前者会杀掉第 3 条
     * 要的「上横下」，后者第 11 条已经给了出口。
     */
    fun betterThan(other: ArrowPath?): Boolean = arrowClearBeats(
        crosses = crosses,
        drawable = drawable,
        form = form,
        bends = bends,
        hits = hits,
        grip = grip,
        length = length,
        hug = hug,
        breakout = breakout,
        order = order,
        other = other,
    )

    /**
     * 全撞时的兜底顺序，逐项与 [arrowFallbackBeats] 一致：不穿自己的框 → 不横穿自己那一行 →
     * 可画 → **交叉最少** → 形状 → 穿得少 → 更短 → 候选顺序。照样画，不留空
     * （规则第 8 条：实在没路时宁愿穿越，但要穿得少）。
     */
    fun betterFallbackThan(other: ArrowPath?): Boolean = arrowFallbackBeats(
        entersBubble = entersBubble,
        entersInk = entersInk,
        drawable = drawable,
        crosses = crosses,
        form = form,
        hits = hits,
        length = length,
        order = order,
        other = other,
    )
}

/**
 * 通畅路径择优顺序的**唯一定义**（[ArrowPath.betterThan] 与 [measureArrowRoute] 的提前放弃共用）。
 *
 * 参数是原始字段而不是 [ArrowPath]：量化到一半的候选还没建对象（一页几千条，见 [measureArrowRoute]
 * 的注释），必须能拿「当前累计值」直接跟已选出的那条比。
 *
 * 顺序（引线规则第 7 / 1 / 3 / 2 / 6 / 8 条）：交叉 → 可画 → 形状 → 折数 → 穿字 → 贴框 →
 * 长度 → 贴字 → 突破 0.5em → 候选顺序。每项的方向、eps 只在这里写一次：
 * 早停与最终择优一旦各写一份，eps 或次序的细微差别就会让最好的那条被静默掐掉。
 */
private fun arrowClearBeats(
    crosses: Int,
    drawable: Boolean,
    form: Int,
    bends: Int,
    hits: Float,
    grip: Float,
    length: Float,
    hug: Float,
    breakout: Boolean,
    order: Int,
    other: ArrowPath?,
): Boolean {
    if (other == null) return true
    if (crosses != other.crosses) return crosses < other.crosses
    if (drawable != other.drawable) return drawable
    if (form != other.form) return form < other.form
    if (bends != other.bends) return bends < other.bends
    if (abs(hits - other.hits) > 0.5f) return hits < other.hits
    if (grip != other.grip) return grip < other.grip
    if (abs(length - other.length) > 0.5f) return length < other.length
    if (abs(hug - other.hug) > 0.5f) return hug < other.hug
    if (breakout != other.breakout) return !breakout
    return order < other.order
}

/**
 * 兜底路径择优顺序的唯一定义（[ArrowPath.betterFallbackThan] 与 [measureArrowRoute] 的
 * `limitFallback` 共用）。顺序：不进自己的框 → 不横穿本行 → 可画 → 交叉 → 形状 → 穿字 → 长度 → 候选序。
 */
private fun arrowFallbackBeats(
    entersBubble: Boolean,
    entersInk: Boolean,
    drawable: Boolean,
    crosses: Int,
    form: Int,
    hits: Float,
    length: Float,
    order: Int,
    other: ArrowPath?,
): Boolean {
    if (other == null) return true
    if (entersBubble != other.entersBubble) return !entersBubble
    if (entersInk != other.entersInk) return !entersInk
    if (drawable != other.drawable) return drawable
    if (crosses != other.crosses) return crosses < other.crosses
    if (form != other.form) return form < other.form
    if (abs(hits - other.hits) > 0.5f) return hits < other.hits
    if (abs(length - other.length) > 0.5f) return length < other.length
    return order < other.order
}

/**
 * 兜底顺序的**前两项**是否已经输了（[arrowFallbackBeats] 的开头，见 `consider` 的预筛）。
 *
 * 这两项只看「进了自己的框」「横穿自己锚点那一行」两个矩形，量任何一段线之前就能算出；
 * 已经输了就不必再去扫这条候选的字墨迹。
 */
private fun arrowFallbackPrefixWorse(entersBubble: Boolean, entersInk: Boolean, other: ArrowPath): Boolean =
    if (entersBubble != other.entersBubble) entersBubble else (entersInk && !other.entersInk)

/**
 * 一条折线的**形状事实**：末折会不会被省掉、画出来几折、画不画得出箭头、形状名次、
 * 横段是不是贴着字头走。
 *
 * [measureArrowRoute] 与 [canStillWin] 共用这一份。早停判据必须与实测逐项同口径：
 * 两处各算一遍时，任何一处漏了 `lineBand` 或把末折口径写反，都会让「该量的候选」被提前丢掉。
 */
private class ArrowShape(
    /** 实际折数：末折被省掉时**不算**（见 [ArrowPath.rawBends]）。 */
    val bends: Int,
    /** 画出来的末段够不够画箭头（见 [ArrowPath.drawable]）。 */
    val drawable: Boolean,
    /** 形状名次（[ARROW_FORM_STRAIGHT] …）。 */
    val form: Int,
    /** 接箭头的那条横段落在目标行盒里（横着贴字头，见 [ArrowPath.flatOverHead]）。 */
    val flatOverHead: Boolean,
)

/**
 * 算一条折线的形状事实（纯几何，不碰障碍）。
 *
 * @param side 布点方向，定形状名次。
 * @param shortTail 末段短于这个长度时按规则第 11 条删掉末折（0 = 一律保留）。
 * @param lineBand 要指那一行的行盒：横段落在这条带子里就算「贴着字走」；null = 不判这一项。
 */
private fun arrowShapeOf(
    xs: FloatArray,
    ys: FloatArray,
    count: Int,
    side: NoteSide?,
    shortTail: Float,
    lineBand: Rect?,
): ArrowShape {
    if (count < 2) return ArrowShape(0, true, ARROW_FORM_OTHER, false)
    val firstVertical = abs(xs[0] - xs[1]) < 0.01f
    val lastVertical = abs(xs[count - 2] - xs[count - 1]) < 0.01f
    val tailDx = xs[count - 1] - xs[count - 2]
    val tailDy = ys[count - 1] - ys[count - 2]
    val tailLen = sqrt(tailDx * tailDx + tailDy * tailDy)
    // 末折会被删掉：按删掉以后的段数与首末段方向判形状。
    val hideTail = shortTail > 0f && count >= 3 && lastVertical && tailLen < shortTail
    // 画出来的末段：末折被删掉时，箭头落到倒数第二段的末端，那一段才是「看得见的末段」。
    val shownTail = if (hideTail && count >= 3) {
        val dx = xs[count - 2] - xs[count - 3]
        val dy = ys[count - 2] - ys[count - 3]
        sqrt(dx * dx + dy * dy)
    } else {
        tailLen
    }
    // 画不下箭头 = 读者看到一根没有箭头的线（见 [ArrowPath.drawable]）。
    val drawable = shortTail <= 0f || shownTail >= shortTail
    val shownLastVertical = if (hideTail) {
        abs(xs[count - 3] - xs[count - 2]) < 0.01f
    } else {
        lastVertical
    }
    // 横段几乎与正文同一高度（落在行盒里）时，上下两截竖线只剩一两个像素，箭头立不住
    // （2026-12-07 用户，真机「变化」：落在左右侧、与原文几乎同一水平线的批注必须「竖横竖」，
    // 横线走在两行中间）。只量**接箭头的那条横段**——跨线的是它；从框边出来的那一小截
    // 本来就跟正文同高，拿它判会把「竖出去 → 行间横穿 → 竖下来」也一起毙掉。
    var insideLine = false
    if (lineBand != null) {
        var k = count - 1
        while (k >= 1 &&
            (abs(ys[k] - ys[k - 1]) > 0.01f || abs(xs[k] - xs[k - 1]) < ARROW_INLINE_MIN_PX)
        ) {
            k--
        }
        if (k >= 1) {
            val y = ys[k]
            insideLine = y > lineBand.top + 1f && y < lineBand.bottom - 1f
        }
    }
    val shownCount = count - (if (hideTail) 1 else 0)
    return ArrowShape(
        bends = max(0, shownCount - 2),
        drawable = drawable,
        form = arrowForm(side, shownCount, firstVertical, shownLastVertical, insideLine, lostTail = hideTail),
        flatOverHead = insideLine,
    )
}

/**
 * 折点坐标的**基池**（不含端点）：x 取障碍边的外扩坐标、y 取折点矩形边的外扩坐标，
 * 各自**只排序、不去重**。路由热路径对每对端点只把两个端点按序并入基池，再照旧
 * [uniqueFloats]（真机上 route 的一半时间花在 ~6600 次重复重排上；
 * 见 docs/旁注布点-性能优化方案.md §2.2）。
 *
 * 等价性：基池不去重是刻意的——0.5px 预去重会丢信息（端点插入后，被预去掉的坐标
 * 可能反而成为新的去重锚点，改变后续坐标的取舍），只排序则合并结果与
 * 「端点+障碍边全量排序」**逐值同序**（相等 float 的先后下游不辨），
 * [uniqueFloats] 同序输入同果，候选序不变。
 */
private class ArrowBendPool(val xs: FloatArray, val xn: Int, val ys: FloatArray, val yn: Int)

/** 按 [emitElbowRoutes] 的旧口径建基池：障碍边外扩 [ARROW_BEND_CLEARANCE_PX]、排序（不去重）。 */
private fun bendCoordPool(xRects: List<Rect>, yRects: List<Rect>): ArrowBendPool {
    val xs = FloatArray(xRects.size * 2)
    var xn = 0
    for (r in xRects) {
        xs[xn++] = r.left - ARROW_BEND_CLEARANCE_PX
        xs[xn++] = r.right + ARROW_BEND_CLEARANCE_PX
    }
    xs.sort()
    val ys = FloatArray(yRects.size * 2)
    var yn = 0
    for (r in yRects) {
        ys[yn++] = r.top - ARROW_BEND_CLEARANCE_PX
        ys[yn++] = r.bottom + ARROW_BEND_CLEARANCE_PX
    }
    ys.sort()
    return ArrowBendPool(xs, xn, ys, yn)
}

/** 把 [v] 插进升序数组的 [count] 个有效位里（lower_bound 定位 + 后移），返回新个数。 */
private fun insertSortedFloat(values: FloatArray, count: Int, v: Float): Int {
    var lo = 0
    var hi = count
    while (lo < hi) {
        val m = (lo + hi) ushr 1
        if (values[m] < v) lo = m + 1 else hi = m
    }
    // 手写后移：不赌 copyInto 在重叠区间上的行为（commonMain 多平台）。
    var i = count
    while (i > lo) {
        values[i] = values[i - 1]
        i--
    }
    values[lo] = v
    return count + 1
}

/**
 * 一个目标字（锚点在本页的一个字）对应的搜索材料：它的图形、附近障碍、以及
 * **相邻两行墨迹之间的垂直中线**（横穿两行之间时从正中间过，2026-10-24 用户定口）。
 */
private class ArrowTarget(
    val glyph: Rect,
    val obstacles: List<ArrowObstacle>,
    val gapYs: List<Float> = emptyList(),
    /**
     * 框与原文在**同一行**、横向错开时，框朝正文那条竖边上额外可用的出线高度：
     * 上一行墨迹下缘与本行墨迹上缘的中点（下方同理），即读者眼里的「行间墨迹中线」。
     *
     * 正右 / 正左的直线被中间的字挡住时，从这里横出去、再竖着落进原文上 / 下边，
     * 就是规则第 3 条的「上横下 / 下横上」（2026-12-11 真机「变化」）。
     */
    val sideYs: List<Float> = emptyList(),
    /** 竖着进时箭头停在哪条边上：字所在的行盒（缺省退回字本身）。 */
    val box: Rect = glyph,
    /**
     * 「横着贴字头」的判定带：行盒**下半截行距 + 字身**（缺省就是整条行盒）。
     *
     * 横段落在这一带里，读者看到的是压在字头上的一根横线；落在它上方的行间空白里
     * （两行墨迹中间）则不算——前者排后备档，后者是规则第 3 条要的「上横下 / 下横上」。
     */
    val headBand: Rect = box,
    /** 这条批注**目标那一行**自己的墨迹：箭头只能停在它边上，不许横穿过去再扎回来。 */
    val own: Rect = glyph,
    /**
     * 划线标注的禁触带（这一行的墨迹 + 这条线）：箭头可以进 [box]，但停在它外侧。
     * null = 高亮标注，停在 [box] 的边框上。
     */
    val noTouch: Rect? = null,
) {
    /**
     * 折点坐标的来源（[obstacles] 里真正挡路的那批矩形，不含可穿的划线带）：
     * **一条目标只建一次**。真机上一条批注要问十来组「出口 × 入口」，每组都重新 map 一遍
     * 就是白扔几十个列表。
     */
    val obstacleRects: List<Rect> = obstacles.filter { !it.band }.map { it.rect }

    /**
     * 横段（折点的 y）能取的障碍边：**只算图形 / 表格 / 旁注框，不算文字墨迹、不算划线**。
     *
     * 第 10 条要的是「在行间穿行时布置在两行中间」；文字行的上 / 下缘外 1px 那条线
     * 既不是行间中间，也是贴着这一行抹过去（真机上就是「从字顶上 1px 蹭过去」）。
     * 划线带可以穿，但它的边外 1px 仍是贴着波浪线抹，走廊只能取行间中线
     * （[gapYs]，按划线下缘量的那条）与框外那条空白，所以两者都只当障碍量、不当折点来源；
     * 图形 / 表格绕不开，它们的边仍然是合法折点。
     */
    val bendRects: List<Rect> = obstacles.filter { !it.text && !it.band }.map { it.rect }

    /** 折点坐标基池（不含端点）：一条目标建一次，热路径按对并入端点（见 [ArrowBendPool]）。 */
    val bendPool: ArrowBendPool = bendCoordPool(obstacleRects, bendRects)

    /** 障碍的空间索引：量线段时只扫「纵向可能碰到」的那几行（见 [ArrowObstacleIndex]）。 */
    val index: ArrowObstacleIndex = ArrowObstacleIndex(obstacles)

    /**
     * 本目标已经量过的直线：每 4 个 float 一条（两端点坐标），见 [markStraight]。
     *
     * 直线只由「两条可动区间的交集坐标 + 两端各自固定的那条边」定下来，跟沿边挑了哪个候选点
     * 无关：同一条线量一次就够。旧实现只在**相邻两组**之间去重（一个 lastKey），
     * 正下批注一页会把同一条竖线量上千遍。
     */
    private val straightLines: FloatArray = FloatArray(ARROW_STRAIGHT_LINES * 4)
    private var straightCount: Int = 0

    /**
     * 记下这条直线，返回 true = 之前没量过。
     *
     * 比的是**坐标本身**而不是「出口边 × 入口边」：同一组边也可能量出不同的线（入口区间
     * 来源不同、突破点把坐标钉死），按边去重会把没量过的线也跳掉。存满时按「没量过」处理，
     * 宁可多量一条也不漏量。
     */
    fun markStraight(x0: Float, y0: Float, x1: Float, y1: Float): Boolean {
        for (i in 0 until straightCount) {
            val j = i * 4
            if (abs(straightLines[j] - x0) <= 0.01f &&
                abs(straightLines[j + 1] - y0) <= 0.01f &&
                abs(straightLines[j + 2] - x1) <= 0.01f &&
                abs(straightLines[j + 3] - y1) <= 0.01f
            ) {
                return false
            }
        }
        if (straightCount < ARROW_STRAIGHT_LINES) {
            val j = straightCount * 4
            straightLines[j] = x0
            straightLines[j + 1] = y0
            straightLines[j + 2] = x1
            straightLines[j + 3] = y1
            straightCount++
        }
        return true
    }
}

/**
 * 一批障碍的空间索引：**按上缘排好序**，量线段时二分定位纵向可能相交的第一行。
 *
 * 为什么要它：一条候选折线四五段，每段都要扫一遍近处五十来个逐字墨迹，而一段通常只穿一两行。
 * 从「线段上缘再高一个最高障碍」处起步、扫到「比线段下缘还低」就停，结论与全量扫**完全一致**
 * （再靠上的障碍，上缘加上最大高度也够不到这段），只是不再白扫那些隔着几十行的字。
 */
private class ArrowObstacleIndex(obstacles: List<ArrowObstacle>) {
    val sorted: List<ArrowObstacle> = obstacles.sortedBy { it.rect.top }
    private val tops: FloatArray = FloatArray(sorted.size) { sorted[it].rect.top }

    /** 最高的那个障碍：二分起点要往上放宽这么多，才不会漏掉「起点更高、但下缘压住线段」的字。 */
    val slack: Float = sorted.maxOfOrNull { it.rect.height } ?: 0f

    /** 第一个上缘 ≥ [top] 的下标。 */
    fun firstFrom(top: Float): Int {
        var lo = 0
        var hi = tops.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (tops[mid] < top) lo = mid + 1 else hi = mid
        }
        return lo
    }
}

/**
 * 已画引线的索引：引线只有横竖段，按方向拆成两组、各按那条恒定坐标排好序。
 *
 * 量候选段时，横段只可能被「x 落在这一段范围内」的竖段穿过（共线的横段再单独按 y 找），
 * 竖段对称。于是每条候选段只查十来条，不再把整页已画引线逐条算一遍包围盒
 * （一页九条批注时已画引线有四十来段，乘上每条候选的四五段，这一笔在真机上是引线耗时的大头）。
 *
 * 斜段理论上不会出现（引线只有横平竖直）；万一出现，放一份到 [odd] 里逐条查，
 * 保证「宁可多查，也不漏判」。
 */
private class DrawnSegmentIndex(
    segments: List<Pair<Offset, Offset>>,
    /** 同向平行段的最小间距：小于它且投影重叠，按一次交叉记（见 [ARROW_LEADER_CLEAR_LINES]）。 */
    private val clear: Float = 0f,
) {
    private val all: Array<Pair<Offset, Offset>> = segments.toTypedArray()
    private val hSegs: Array<Pair<Offset, Offset>>
    private val hAt: FloatArray
    private val vSegs: Array<Pair<Offset, Offset>>
    private val vAt: FloatArray
    private val odd: Array<Pair<Offset, Offset>>

    init {
        val h = ArrayList<Pair<Offset, Offset>>()
        val v = ArrayList<Pair<Offset, Offset>>()
        val o = ArrayList<Pair<Offset, Offset>>()
        for (s in segments) {
            val horizontal = abs(s.first.y - s.second.y) < 0.01f
            val vertical = abs(s.first.x - s.second.x) < 0.01f
            when {
                horizontal -> h += s
                vertical -> v += s
                else -> o += s
            }
        }
        hSegs = h.sortedBy { it.first.y }.toTypedArray()
        vSegs = v.sortedBy { it.first.x }.toTypedArray()
        hAt = FloatArray(hSegs.size) { hSegs[it].first.y }
        vAt = FloatArray(vSegs.size) { vSegs[it].first.x }
        odd = o.toTypedArray()
    }

    /**
     * 候选段与已画引线相交几次。[horizontal] 说明候选段是横段（[fixed] 是它的 y，
     * [lo] / [hi] 是它沿 x 的范围）；竖段同理换成 x 与 y 范围。
     */
    fun crossings(horizontal: Boolean, ax: Float, ay: Float, bx: Float, by: Float, lo: Float, hi: Float): Int {
        var n = 0
        if (horizontal) {
            var i = firstAtLeast(vAt, lo)
            while (i < vSegs.size && vAt[i] <= hi) {
                val s = vSegs[i]
                if (segmentsIntersect(ax, ay, bx, by, s.first.x, s.first.y, s.second.x, s.second.y)) n++
                i++
            }
            // 同向横段：真重叠算交叉，平行且贴得太近也算一次（见 [clear]）。
            i = firstAtLeast(hAt, ay - clear - 0.01f)
            while (i < hSegs.size && hAt[i] <= ay + clear + 0.01f) {
                val s = hSegs[i]
                if (abs(hAt[i] - ay) <= 0.01f) {
                    if (segmentsIntersect(ax, ay, bx, by, s.first.x, s.first.y, s.second.x, s.second.y)) n++
                } else if (min(hi, max(s.first.x, s.second.x)) - max(lo, min(s.first.x, s.second.x)) >= 1f) {
                    n++
                }
                i++
            }
        } else {
            var i = firstAtLeast(hAt, lo)
            while (i < hSegs.size && hAt[i] <= hi) {
                val s = hSegs[i]
                if (segmentsIntersect(ax, ay, bx, by, s.first.x, s.first.y, s.second.x, s.second.y)) n++
                i++
            }
            i = firstAtLeast(vAt, ax - clear - 0.01f)
            while (i < vSegs.size && vAt[i] <= ax + clear + 0.01f) {
                val s = vSegs[i]
                if (abs(vAt[i] - ax) <= 0.01f) {
                    if (segmentsIntersect(ax, ay, bx, by, s.first.x, s.first.y, s.second.x, s.second.y)) n++
                } else if (min(hi, max(s.first.y, s.second.y)) - max(lo, min(s.first.y, s.second.y)) >= 1f) {
                    n++
                }
                i++
            }
        }
        for (s in odd) {
            if (segmentsIntersect(ax, ay, bx, by, s.first.x, s.first.y, s.second.x, s.second.y)) n++
        }
        return n
    }

    /** 斜段 / 非横平竖直的退路：逐条比一遍。 */
    fun crossingsAll(ax: Float, ay: Float, bx: Float, by: Float): Int {
        var n = 0
        for (s in all) {
            if (segmentsIntersect(ax, ay, bx, by, s.first.x, s.first.y, s.second.x, s.second.y)) n++
        }
        return n
    }

    private fun firstAtLeast(values: FloatArray, v: Float): Int {
        var lo = 0
        var hi = values.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (values[mid] < v) lo = mid + 1 else hi = mid
        }
        return lo
    }
}

/**
 * 一段线的障碍扫描（[measureArrowRoute] 与 [arcClear] 共用**同一段内核**）。
 *
 * 旧实现里「弧线压没压到东西」另走一套线性全表扫：容差、贴字 / 贴框的归属、交叉计费各写一份，
 * 给障碍加一类新东西时只能想起改一处。现在两处都调 [run]，只是要的量不同：
 * 折线读 [hits] / [hug] / [grip] / [crosses]，弧线只读 [blocked]。
 *
 * 实例由调用方持有并复用（[measureArrowRoute] 每页每批注只建一个，候选之间共用）：
 * 一页几千条候选，逐条 new 一个对象正是这层躲不掉的那笔 GC。
 */
private class ArrowSegmentScan {
    /** 穿字量：各段落在障碍内部的比例 × 段长，累加。 */
    var hits = 0f

    /** 平行段离字墨迹太近的累计量（见 [ArrowPath.hug]）。 */
    var hug = 0f

    /** 平行段贴着别人的框走的累计量（见 [ArrowPath.grip]）。 */
    var grip = 0f

    /** 与已画引线交叉的次数。 */
    var crosses = 0

    /** 进了自己的框 / 横穿了自己锚点那一行（兜底判据的前两项）。 */
    var entersBubble = false
    var entersInk = false

    /** 这一段**压到东西**（穿字或交叉）：[arcClear] 只看这一项。 */
    var blocked = false

    /** 清空上一次的结果（[measureArrowRoute] 与 [arcClear] 各自在开头调一次）。 */
    fun reset() {
        hits = 0f
        hug = 0f
        grip = 0f
        crosses = 0
        entersBubble = false
        entersInk = false
        blocked = false
    }

    /**
     * 扫一段。调用方负责跳过零长段（折线按 [len] 判，弧线按逐轴位移判，见各自调用点）。
     *
     * @param obstacles 障碍的空间索引：只扫「纵向可能碰到这段」的那几行。
     * @param drawn 已画引线索引：横段只查可能穿它的竖段，斜段退回逐条比。
     * @param hugDistance / gripDistance 大于 0 才量「贴着走」（弧线验算传 0）。
     * @param nearParallelCrossings 同向平行且贴得太近（`DrawnSegmentIndex` 的 `clear`）也算一次交叉：
     *   折线量测要这个次级判据（贴着别人的引线走难看）；弧线验算只需精确相交，与旧口径一致。
     */
    fun run(
        ax: Float,
        ay: Float,
        bx: Float,
        by: Float,
        len: Float,
        obstacles: ArrowObstacleIndex,
        drawn: DrawnSegmentIndex,
        /** 自己的框：null = 不判「进了自己的框」（弧线验算只问压没压到）。 */
        bubble: Rect?,
        /** 自己锚点那一行：null = 不判「横穿本行」。 */
        own: Rect?,
        hugDistance: Float,
        gripDistance: Float,
        nearParallelCrossings: Boolean,
    ) {
        if (bubble != null &&
            insideSpan(ax, ay, bx - ax, by - ay, bubble, ARROW_OWN_BUBBLE_TOL_PX) > 1e-6f
        ) {
            entersBubble = true
        }
        if (own != null && insideSpan(ax, ay, bx - ax, by - ay, own, 0f) > 1e-6f) entersInk = true
        // 先用线段的包围盒粗筛：绝大多数字形连边都碰不到，省掉逐块的裁剪计算。
        val segLeft = min(ax, bx)
        val segRight = max(ax, bx)
        val segTop = min(ay, by)
        val segBottom = max(ay, by)
        val horizontal = abs(ay - by) < 0.01f
        val vertical = abs(ax - bx) < 0.01f
        // 只扫「纵向可能碰到这段」的那几行：按上缘排好序，起点上移一个最高障碍、
        // 扫到下缘超过线段就收手。结果与全量扫一致，但不白看上下的几十个字。
        val nearby = obstacles.sorted
        var oi = obstacles.firstFrom(segTop - hugDistance - obstacles.slack)
        while (oi < nearby.size) {
            val o = nearby[oi]
            oi++
            if (o.rect.top > segBottom + hugDistance) break
            // 粗筛要把「贴字」的门槛算进去：刚好在门槛以内的字形不能因为包围盒不相交被跳过。
            if (o.rect.right < segLeft - hugDistance || o.rect.left > segRight + hugDistance ||
                o.rect.bottom < segTop - hugDistance || o.rect.top > segBottom + hugDistance
            ) {
                continue
            }
            val span = insideSpan(ax, ay, bx - ax, by - ay, o.rect, o.tol)
            // 读者标注划线可以穿（2026-12-23 用户定口）：不记穿字、也不挡路，只留下面贴线的扣分。
            if (!o.band && span > 1e-6f) {
                hits += span * len
                blocked = true
            }
            // 「贴字」只量平行段：横线看它离上下字墨迹的垂直距离，竖线看左右距离。
            // 斜着接近字边（入口那一段）不算——箭头本来就要接住字。
            val crossesInterior = when {
                horizontal -> o.rect.left < segRight - 1f && o.rect.right > segLeft + 1f
                vertical -> o.rect.top < segBottom - 1f && o.rect.bottom > segTop + 1f
                else -> false
            }
            if ((hugDistance > 0f || gripDistance > 0f) && crossesInterior && span <= 1e-6f) {
                val d = when {
                    horizontal -> when {
                        ay <= o.rect.top -> o.rect.top - ay
                        ay >= o.rect.bottom -> ay - o.rect.bottom
                        else -> 0f
                    }
                    vertical -> when {
                        ax <= o.rect.left -> o.rect.left - ax
                        ax >= o.rect.right -> ax - o.rect.right
                        else -> 0f
                    }
                    else -> Float.MAX_VALUE
                }
                if (hugDistance > 0f && d < hugDistance &&
                    (o.tol <= ARROW_GLYPH_TOL_PX + 1e-4f || o.band)
                ) {
                    // 划线带与字墨迹同一档：横着贴波浪线抹过去，和贴着字边一样难看
                    // （2026-10-31 真机「函数体」）。
                    hug += hugDistance - d
                }
                // 贴别人的框：不分文字 / 图形，只看它是不是「一块框」（见 [ArrowObstacle.box]）。
                if (gripDistance > 0f && d < gripDistance && o.box) {
                    grip += gripDistance - d
                }
            }
        }
        // 已画引线走索引：横段只比「x 落在这段里」的竖段与同 y 的横段，竖段对称。
        val n = when {
            !nearParallelCrossings -> drawn.crossingsAll(ax, ay, bx, by)
            horizontal -> drawn.crossings(true, ax, ay, bx, by, segLeft, segRight)
            vertical -> drawn.crossings(false, ax, ay, bx, by, segTop, segBottom)
            // 斜段（正常不会出现）：退回逐条比，宁可多查也不漏判。
            else -> drawn.crossingsAll(ax, ay, bx, by)
        }
        if (n > 0) {
            crosses += n
            blocked = true
        }
    }
}

/** 没有障碍（`target == null` 的四角 L）时共用一份空索引：查询永远返回空，建一次就够。 */
private val EMPTY_ARROW_OBSTACLE_INDEX: ArrowObstacleIndex = ArrowObstacleIndex(emptyList())

/** 标注框与锚点墨迹的关系（§6.1）：四类互斥，判定顺序固定。 */
internal enum class NoteArrowRelation { RIGHT, LEFT, ABOVE, BELOW, SIDE }

/**
 * 关系判定（§6.1）：先看水平投影是否重叠 ≥ 1px，再看完全在右 / 左，余下归斜向。
 *
 * 投影用长度而不是中心点，避免「斜靠」被误判成上下。
 */
internal fun noteArrowRelation(bubble: Rect, anchor: Rect): NoteArrowRelation {
    val overlapX = min(bubble.right, anchor.right) - max(bubble.left, anchor.left)
    if (overlapX >= 1f) {
        return if (bubble.center.y < anchor.center.y) {
            NoteArrowRelation.ABOVE
        } else {
            NoteArrowRelation.BELOW
        }
    }
    return when {
        bubble.left >= anchor.right -> NoteArrowRelation.RIGHT
        bubble.right <= anchor.left -> NoteArrowRelation.LEFT
        else -> NoteArrowRelation.SIDE
    }
}

/**
 * 给一条旁注找箭头路由（纯函数，§6）。
 *
 * **线型只有正交线**（2026-10-24 用户定稿）：横线、竖线、折线，**不画斜线、也不画弧线**。
 * 两端必须垂直：
 * - 第一段 ⊥ 标注框边：从左边 / 右边出去是横线，从上边 / 下边出去是竖线；
 * - 最后一段 ⊥ 文字框边：从文字下面进来是竖线，从文字右边进来是横线。
 *
 * 正右 / 正左是水平直线（出口沿框的竖边、入口沿字的竖边各滑到一个共同坐标，
 * 两段可用区间取交集）；正下 / 正上从朝文字那条边竖着出去，横向落在「框与选区重叠段」里；
 * 右下 / 右上优先从**左边**横着出去、再竖回文字，也可以直接从框的上 / 下边竖着出去。
 *
 * 左右两侧被字挡住时走规则第 3 条的「下横上 / 上横下」：竖着从框的上 / 下边出去，
 * 沿两行之间的空隙横穿，再竖着进目标字。行间横穿尽量走路中间（规则第 10 条）。
 *
 * 直线被字挡住时**只用正交折线**（一折 → 两折 → 三折，最多 4 折 / 5 段）。
 * **必画**：所有形态全撞障碍时，取「穿得最少、再最短」的一条照样画出来——宁可线贴一点字边，
 * 也不能让读者不知道这条旁注指向哪里。只有框退成小图标、或几何退化（空墨迹 / 零尺寸）时才没有箭头。
 *
 * 择优顺序（规则第 7 / 1 / 2 / 3 / 6 / 8 条）：**不交叉 → 形状（直线 / L / 下横上优先）→
 * 折数 → 穿字 → 长度 → 贴字 → 是否突破 0.5em**。
 *
 * 避让对象（§6.3）：文字**逐字**墨迹（容差 0.5px，自己的锚点字除外——箭头就是要指到它）、
 * 图形 / 表格 / 线条（1px）、其他旁注框（1px）。已画引线只做交叉惩罚，不硬堵死。
 * 贴边不算穿过；不得拐回自己的框。块底色 / `padding` / `margin` / 页边距都算空白。
 *
 * @param inkRects 这条批注**自己**在本页的逐字墨迹：箭头指向它，故它不是障碍。
 * @param glyphs 本页所有逐字墨迹（含自己的，内部剔除）：换成逐字几何后，线能从两字之间、
 *   标点前后穿过，不再把整行当一个黑块。
 * @param solids 图形 / 表格 / 线条。
 * @param otherBubbles 其他旁注框（整行行盒）。有底 / 边框时引线不得进入；透明框改由
 *   [otherInk] 挡（见 [bubbleSolid]）。
 * @param otherInk 其他旁注框里**看得见的那块**（透明框上下各收掉行距；带底 / 边框就是框本身）。
 *   行间中线按它量：读者看到的上一行到哪儿为止，是邻批注的字，不是它那圈看不见的行距。
 *   透明框时它同时是引线的障碍：行距空着，可以借道（2026-12-13 真机「变化呢？」）。
 * @param drawnArrows 已经画好的引线：尽量不穿越（软惩罚）。
 * @param lineH 旁注行高：折线找障碍的范围以它为单位。
 * @param side 这条批注的布点方向（§1.1）：决定引线从框的哪条边出去（正对时走法线，
 *   `BELOW_RIGHT` / `ABOVE_RIGHT` 从**左边**横着出去再竖回文字）。
 * @param lineBoxes 本页正文的行盒：竖着进的时候箭头**停在行盒边框上**、不侵入行盒内部
 *   （引线规则第 9 条）。缺省时退回逐字墨迹的边（单测与无行盒信息的调用）。
 * @param targetInk 这条批注**要指的那一行**的逐字墨迹（2026-10-25 用户定口：位置定下来后，
 *   比一比框离选区开头近还是离末尾近，近哪头指哪头）。右侧摆法取它最右那个字、左侧摆法取
 *   最左那个字；缺省空 = 退回旧口径「与框纵向最近的那一行」。
 * @param rowBoxEntry 划线标注：箭头可以进目标行的行盒（2026-10-28 用户定口），只须避开墨迹与划线。
 *   高亮标注为 false，仍停在行盒边框上。
 * @param underlineBands 这条标注自己的划线在本页的落墨矩形：进得行盒时，箭头停在它们与墨迹
 *   并集的外侧 [ARROW_NO_TOUCH_GAP_PX]，不得触及。
 * @param pageLines 本页**所有**读者标注划线的落墨带（含本条自己的）：引线可以穿过去
 *   （2026-12-23 用户定口），但不该贴着它们平行抹，行间中线还得按它们的下缘量
 *   （2026-10-31 真机「函数体」：波浪线比字墨迹低一截，按墨迹量的中线正好落在波峰上）。
 */
internal fun routeNoteArrow(
    bubble: Rect,
    inkRects: List<Rect>,
    glyphs: List<Rect> = emptyList(),
    solids: List<Rect> = emptyList(),
    otherBubbles: List<Rect> = emptyList(),
    otherInk: List<Rect> = emptyList(),
    drawnArrows: List<NoteArrow> = emptyList(),
    lineH: Float = 0f,
    side: NoteSide? = null,
    lineBoxes: List<Rect> = emptyList(),
    targetInk: List<Rect> = emptyList(),
    rowBoxEntry: Boolean = false,
    underlineBands: List<Rect> = emptyList(),
    /**
     * 斜向（四个角）引线收角用的**选区矩形**（一行一个框，来自 `NoteInk.rects`）。
     *
     * 引线规则第 4 条的 0.5em 从这里量；布点的一个字自 2026-11-29 起改按逐字墨迹量，
     * 两把尺子分开，走廊只会更宽。空 = 退回逐字墨迹的并集。
     */
    cornerInk: List<Rect> = emptyList(),
    /** 本页所有读者标注划线的落墨带（含本条自己的，见 [underlineBands]），空 = 只有自己的要避。 */
    pageLines: List<Rect> = emptyList(),
    /**
     * 选区文字在目标行是否贴行首 / 行末（[noteRowMarginSide] 的结果），以及走哪一侧：
     * `-1` = 贴行首（左边是页边空白），`+1` = 贴行末，`0` = 都不贴。
     *
     * 非 `0` 时，正上 / 正下的竖缝按「L 形」走：从框边竖着下去（上来）、在**页边空白**里
     * 竖过字的高度，再横着停在端字所在行盒朝页边那一侧的边框上（2026-11-23 用户定口；
     * 2026-12-22 修订：横段与箭头不再侵进行盒）。这一侧不再受框本身的横向
     * 跨度限制——布点会把框靠页边距那一头伸出去一个 [noteMarginLegPx]。
     */
    marginSide: Int = 0,
    /**
     * 批注框有没有看得见的底 / 边框（[noteBubblePlacements] 的 `noteFramed`）。
     *
     * 有底 / 边框时引线不许进框：进框的那一截会被框盖住（引线画在框下面）。
     * 都没有时框只是「文字的排版盒」，上下两截行距是空的，横段可以借它走——隔行、
     * 与原文横向错开的引线因此能真正落在两行正中间（规则第 10 条），而不是被框底顶上去。
     * **别的透明框同规则**（2026-12-13 真机「变化呢？」）：整行行盒不挡引线，只挡看得见的
     * 字墨迹；不然邻框的行距会把一条本来就在可见缝里的横段判成「进框」。
     */
    bubbleSolid: Boolean = true,
    /**
     * 全页统一的「横段离字墨迹的留白」（[interlineHalfGap]）：横段量不到行间缝时按它从
     * 字墨迹让开（2026-12-24 用户定口，见 [keepOffInk]）。
     *
     * `0` = 调用方没给（单测 / 纯几何场景）：不启用这一条，横段照旧贴框边。
     */
    halfGap: Float = 0f,
    /**
     * 批注文字排了几行（[noteBubblePlacements] 的 `NoteBubble.maxLines`）。
     *
     * 多行批注从左右两侧出线时，起点默认取**离原文最近的那一行**的竖直中线（2026-12-11 用户定口）：
     * 框有好几行高，按整个框的中点起笔会让引线从离原文最远的那一行横出去，再贴着框边爬回来。
     * `0` = 调用方没给（单测 / 纯几何场景）：退回旧口径，不启用多行规则。
     */
    noteLines: Int = 0,
    /**
     * 调试跟踪（只观察不改结果）：调用方给一个列表时，逐条记录选路依据——
     * 输入关系、页边距 L 为什么没走、最终命中哪条路。单测 / 生产默认 null。
     */
    trace: MutableList<String>? = null,
): NoteArrow? {
    if (inkRects.isEmpty() || bubble.width <= 0f || bubble.height <= 0f) return null
    val anchor = rectUnion(inkRects)
    // 单行标注（所选文字只落在同一行里）：左右两侧出线**默认从框的竖直中点起笔**
    // （2026-12-11 用户定口）。批注框可能比一行高得多，按「离入口最近」挑出口会让引线从
    // 框的上半 / 下半偏出去；单行没有「对准哪一行」的问题，从框中点横出去最自然。
    // **上下出线不动**：正上 / 正下仍沿框的上 / 下边取「对准目标字」的横向落点。
    // 中点这一遍走不通（被邻框 / 正文挡住）时再退回原来的沿边取点。
    val singleRowSelection = if (lineBoxes.isNotEmpty()) {
        val rows = inkRects.mapNotNull { ink ->
            lineBoxes.indexOfFirst { box ->
                box.top <= ink.center.y && box.bottom >= ink.center.y &&
                    box.left <= ink.center.x && box.right >= ink.center.x
            }.takeIf { it >= 0 }
        }.toSet()
        if (rows.isNotEmpty()) {
            rows.size == 1
        } else {
            inkRects.maxOf { it.top } < inkRects.minOf { it.bottom }
        }
    } else {
        // 没有行盒（纯几何调用）：所有墨迹纵向互相重叠 ⇒ 同一行。
        inkRects.maxOf { it.top } < inkRects.minOf { it.bottom }
    }
    // 引线的 0.5em 收角用选区矩形量（引线规则第 4 条）；布点的一个字已改按逐字墨迹量。
    val cornerAnchor = if (cornerInk.isEmpty()) anchor else rectUnion(cornerInk)
    // 要指的那一行墨迹：多行选区首行比末行长时，贴在末行右侧的框会落进整段包围盒里，
    // 但它离末行还有一段空档，引线照样画得出（2026-10-25）。
    val hugInk = if (targetInk.isEmpty()) anchor else rectUnion(targetInk)
    // **要指的那一行**的选区范围（目标行逐字墨迹 + 该行选区框的并集）。
    // 多行选区折行时整段并集横跨整行；「与原文横向完全错开」「竖段落在选区上」都必须按
    // 目标行这一行量，否则框落在目标行一侧的空处也会被判成有重叠，行间中线那条永远走不到
    // （真机 id=331：选区跨末两行，框在上一行右侧，目标行只在行首两个字）。
    val rowRect = if (cornerInk.isEmpty() && targetInk.isEmpty()) {
        anchor
    } else {
        rectUnion(cornerInk + targetInk)
    }
    // 2026-12-12 用户定口：删掉「贴住原文就不画线」的兜底——引线一律要画。
    // 布点已保证正上 / 正下留满 1rem，框不会再贴住墨迹，这里不再提前返回 null。
    val relation = noteArrowRelation(bubble, hugInk)
    // 布点的 `side` 说的是「框落在**生成它的那一行**的哪一侧」；箭头要指的却可能是另一行。
    // 真机「弹簧」：框落在上一行的右侧空白 ⇒ side=RIGHT，但原文在下面两行、横向还重叠，
    // 按 side 走右侧入口，线就会横着扎进字边（读者要的是竖着从上面扎下来）。
    // 非角位的引线方向以**框相对要指那一行**的几何关系为准（§6.1 的关系判定）；
    // 四个角仍按原 side 走角部 L（见下）。
    val relationSide = when (relation) {
        NoteArrowRelation.ABOVE -> NoteSide.ABOVE
        NoteArrowRelation.BELOW -> NoteSide.BELOW
        NoteArrowRelation.RIGHT -> NoteSide.RIGHT
        NoteArrowRelation.LEFT -> NoteSide.LEFT
        NoteArrowRelation.SIDE -> null
    }
    val cornerSide = side.isCornerFamily
    // 四个角按布点记录的方向走角部 L，**不重判**（实施方案「四个角的角部 L 仍按布点方向走，
    // 不受这一条影响」，2026-12-07 定口）。角位只在相邻档生成、纵向近侧只留 2px，
    // 新规则口径「斜向近侧只留 2px 的那种情形仍旧走 L」——竖直直线只给被推远又横向重叠
    // 的正上 / 正下，角位不适用。真机 313（框被推到字下沿）是正下（side=BELOW），
    // 走下面的重判，不受这条影响。
    // 非角位按**框与要指那一行**的真实关系重判（2026-12-08）：布点的 side 说的是生成它
    // 那一行的哪一侧，箭头要指的却可能是另一行（真机「弹簧」）。
    val arrowSide = when {
        cornerSide -> side
        relationSide != null -> relationSide
        else -> side
    }
    // 这一轮枚举「左右两侧只从指定高度出线」的偏好：第一遍先按它，走不通再退回沿边取点。
    //
    // - 单行标注 + 四个斜角：从框中点起笔（2026-12-11 用户定口）。正右 / 正左不在这里改，
    //   它们本来就从侧边直着出去，按目标那一行对齐才是最短的横线；中点这一遍真被挡住时，
    //   下面的校验会整遍丢掉、退回沿边取点。
    // - **多行批注从左右出线**（四个斜角与正右 / 正左都算）：取离原文最近的那一行文字的
    //   竖直中线（2026-12-11 用户定口）。框比一行高得多时，按整个框的中点起笔会让引线从
    //   离原文最远的那一行横出去，再贴着框边爬回来；最近那一行的中线才是读者眼里的「框的侧面」。
    //
    // 上下出线不动：正上 / 正下仍沿框的上 / 下边取「对准目标字」的横向落点。
    var preferSideY: Float? = when {
        noteLines > 1 && lineH > 0f && (cornerSide || arrowSide == NoteSide.RIGHT || arrowSide == NoteSide.LEFT) -> {
            val aimY = hugInk.center.y
            val nearestRow = (0 until noteLines).minByOrNull { row ->
                abs(bubble.top + lineH * (row + 0.5f) - aimY)
            } ?: 0
            bubble.top + lineH * (nearestRow + 0.5f)
        }
        noteLines > 0 -> if (noteLines == 1 && cornerSide) bubble.center.y else null
        singleRowSelection && cornerSide -> bubble.center.y
        else -> null
    }
    // 正上 / 正下的引线**必须竖着收尾**（规则第 9 条；2026-12-07 用户两次指出「末端要垂直」）。
    // 末折短到画不下箭头时不再省掉（那一省就把线变成横着戳在字边上），改为照画、箭头按末段缩。
    val verticalArrow = arrowSide == NoteSide.ABOVE || arrowSide == NoteSide.BELOW
    // 沿边取点至少内缩 0.5em（引线规则第 4 条：端点不许落在四角）。旁注框的 em 取它的行高。
    val bubbleEm = if (lineH > 0f) lineH else bubble.height
    // 竖着进的时候箭头停在行盒边框上（规则第 9 条：不得侵入行盒内部）。
    // 2026-10-28 真机 A/B：按「选区墨迹」量（箭头贴到字边）会让引线的终点正好压在字的边上，
    // 被 0.5px 容差判成穿字，整条路变成「不通畅」，四角的走廊 L 反而退化成一条直线。
    // 所以竖进端点退回**整行行框**；「行盒」= 选区墨迹的口径只管第 4 / 5 条的量尺。
    fun boxOf(glyph: Rect): Rect = lineBoxes.firstOrNull {
        it.top <= glyph.center.y && it.bottom >= glyph.center.y &&
            it.left <= glyph.center.x && it.right >= glyph.center.x
    } ?: glyph

    /**
     * 划线标注在这一行上的那条线。
     *
     * 不按「线心是否落在行盒里」认：行高很紧时划线会画到行盒下边之外，那样反而把线漏掉、
     * 箭头压到线上。改按「与目标字纵向同一行」认，门槛取行盒高（多行选区里相邻一行至少
     * 隔一个行高，自己那条线只差半个字高）。
     */
    fun underlineOf(glyph: Rect, box: Rect): Rect? {
        if (!rowBoxEntry || underlineBands.isEmpty()) return null
        val rowTol = max(glyph.height, box.height) * 0.7f
        // 「这一行的线」既要纵向同一行、也要与目标字横向相交：多行选区的行距很紧时，
        // 上一行的波浪线中心离字心也在容差内，只按 y 过滤会把别人的线并进禁触带，
        // 箭头被迫停在上一行的波浪线上方（2027-01-01 真机 id=331：目标字在末行，
        // 禁触带并进了上一行选区末端的波浪线，箭头停在 1823 而不是字墨迹外侧）。
        val onRow = underlineBands.filter {
            abs(it.center.y - glyph.center.y) <= rowTol &&
                it.left < glyph.right + NOTE_GEOM_EPS &&
                it.right > glyph.left - NOTE_GEOM_EPS
        }
        return if (onRow.isEmpty()) null else rectUnion(onRow)
    }

    // 自己的锚点字不是障碍：箭头本来就要指到它；同一条批注的其他字也不挡自己。
    val obstacles = buildList {
        for (g in glyphs) {
            if (inkRects.any { it.overlaps(g) }) continue
            add(ArrowObstacle(g, ARROW_GLYPH_TOL_PX, text = true))
        }
        for (s in solids) add(ArrowObstacle(s, ARROW_SOLID_TOL_PX, box = true))
        // 透明的旁注框只挡**看得见的那块**字墨迹：上下行距是空的，别的引线可以借它走。
        // 这与 [bubbleSolid] 对**自己**的框是同一把尺子；整行行盒只适用于有底 / 边框的框。
        // 真机「变化呢？」（2026-12-13）：313 的框底一直盖到本行字顶，可见字却只到 1549，
        // 横段明明在可见字下方，按整行行盒却判成「进框」，只能从 313 上方绕一整行。
        val otherBoxes = if (!bubbleSolid && otherInk.isNotEmpty()) otherInk else otherBubbles
        for (b in otherBoxes) add(ArrowObstacle(b, ARROW_SOLID_TOL_PX, box = true))
        // 划线本身也是硬障碍：箭头可以进它所在的行盒，但横着从线上压过去照样算「触及」。
        // 高亮标注不看这份几何（调用方本就不会传，这里再挡一道，免得旧数据影响旧行为）。
        if (rowBoxEntry) {
            for (band in underlineBands) add(ArrowObstacle(band, ARROW_SOLID_TOL_PX, band = true))
        }
        // 本页**所有**划线（别人的波浪线也在内）都不得压：一条引线从别人的波浪线上抹过去，
        // 读者分不清哪条是线、哪条是引线（2026-10-31 真机「函数体」）。
        // 自己那条已经算过（[underlineBands] 与 [pageLines] 同源），跳过免得算两遍。
        for (line in pageLines) {
            if (underlineBands.any { it == line }) continue
            add(ArrowObstacle(line, ARROW_SOLID_TOL_PX, band = true))
        }
    }
    val drawnSegments = drawnArrows.flatMap { arrowSegments(it) }
    // 本页还一条引线都没画时不可能交叉：这时候「通畅就停」的老早停仍然成立，
    // 免得为了一个不可能出现的交叉数把折数一路试到上限。
    val anyDrawn = drawnSegments.isNotEmpty()
    // 已画引线按横 / 竖分好桶：量候选段时只比「坐标落在这一段范围内」的那几条，
    // 不再对每条候选段逐条算包围盒（真机上一页九条批注要乘上四十来段已画引线）。
    val drawnIndex = DrawnSegmentIndex(drawnSegments, lineH * ARROW_LEADER_CLEAR_LINES)
    val window = max(lineH, 8f) * ARROW_BEND_WINDOW_LINES
    // 引线贴字门槛：旁注行高的 0.3 倍（lineH 缺省时放宽到 0：单测不量贴字）。
    val hugDistance = if (lineH > 0f) lineH * ARROW_HUG_LINES else 0f
    // 「贴着别人的框走」的门槛：与出口取点的余量同一把尺子（见 [ARROW_SOLID_CLEAR_EM]）。
    val gripDistance = max(bubbleEm * ARROW_SOLID_CLEAR_EM, ARROW_EDGE_BREAK_PX * 2f)
    // 末折短到画不下箭头时按第 11 条省掉（四个角也一样，2026-10-31 用户定口：末折不得省略
    // 那条硬规定撤销——竖段只剩一两像素时箭头被按比例缩到零点几像素，等于没画）；
    // 择优时也要按「画出来」的段数算（见 [ArrowPath.rawBends]）。
    val cornerFamily = side.isCornerFamily
    val shortTail = noteShortTailPx(lineH)
    // 目标：右侧摆法指向**要指那一行**的终点（最右那个字），左侧摆法指向起点；
    // 正下 / 正上 / 退化调用才回到「最近的几个字」。
    val targetPool = arrowTargetGlyphs(arrowSide, inkRects, bubble, targetInk)
        .sortedBy { rectDistance(bubble, it) }
        .take(ARROW_TARGET_LIMIT)
    // 行首 / 行末例外（2026-12-16 折行选区补充）：页边距 L 要横着停在**端字**行盒朝页边
    // 那一侧的边框上（2026-12-22 起横段不侵进行盒）——右边距走行末字、左边距走行首字；
    // 「最近的几个字」未必含端字（框压在第一行中段时，行末字离框远）。只补给
    // [marginLegRoute] 用，不进共享 targets——快路径与全量枚举照旧按原口径跑。
    val marginEndGlyph = if (marginSide == 0) null else {
        val row = targetInk.ifEmpty { inkRects }
        val end = if (marginSide > 0) row.maxByOrNull { it.right } else row.minByOrNull { it.left }
        end?.takeIf { e -> targetPool.none { it == e } }
    }

    /** 给一批字建量测目标：近旁障碍、行间折点、入口盒、本行墨迹等都按它量。 */
    fun buildTargets(glyphs: List<Rect>): List<ArrowTarget> =
        glyphs.map { glyph ->
            val near = Rect(
                min(bubble.left, glyph.left) - window,
                min(bubble.top, glyph.top) - window,
                max(bubble.right, glyph.right) + window,
                max(bubble.bottom, glyph.bottom) + window,
            )
            val nearObstacles = obstacles.filter { it.rect.overlaps(near) }
            // 行间中线按「离框与目标字的纵向中点由近到远」排：折点候选只取最前面的几条，
            // 取错那几条就会从别的行缝横穿（规则第 10 条要的是这一段真正跨过的那条缝）。
            val midY = (bubble.center.y + glyph.center.y) * 0.5f
            // 框和正文在同一行时（正右 / 正左摆法），「上横下」的横线只能走框外那条空白：
            // 相邻两行墨迹的中线不一定有（段首上方是段间距，`arrowGapMidYs` 按一个字高截掉了），
            // 于是折点池里根本没有框外的 y，V-H-V 生成不出来，只能退成贴框线的之字形
            // （真机「使用 var」，2026-10-26）。框的上 / 下沿各让出一个折点，横线才算有地方放。
            // 让出的量取三分之一行高：比箭头本身（≈0.25 行高）长一截，末折才立得住、画得下。
            val liftPad = max(ARROW_BEND_CLEARANCE_PX * 2f, lineH * 0.35f)
            // 目标那一行的墨迹（箭头只能停在它边上）：多行选区时不能拿整段包围盒当它，
            // 否则「穿过行间空白」也会被当成压字。
            val rowInk = rowOfGlyph(glyph, inkRects)
            val box = boxOf(glyph)
            // 框与原文在**同一行**（上下沿互相重叠）时，竖着进出只能走行上方 / 下方那条空白，
            // 横穿那一段必须走在**两行中间**（2026-12-07 用户，真机「变化」）。贴着行盒顶边
            // 横着抹过去时，上下两截竖线只剩一两像素，读者看到的是一根横线压在字头上。
            // 有相邻行可量时就取「上一行墨迹下缘 ↔ 行盒上边」的中点（下方同理）；
            // 那一侧量不到才退回「框边外让出 liftPad」。
            val besideRow = bubble.top < box.bottom - NOTE_GEOM_EPS &&
                bubble.bottom > box.top + NOTE_GEOM_EPS
            // 横段实际经过的横向范围：从要指的字到框朝向它的那条边。
            // 行间中线只按这一段正上方 / 正下方**看得见的东西**量：整行别处更靠下的墨迹不该把
            // 横段拉低。真机「变化呢？」（2026-12-13）：引线正上方是邻批注的小字，左端正文
            // 「么。」比它低 9px，按整行量横段沉到字头前一截，读者眼里就是「没在两行中间」。
            val runLeft: Float
            val runRight: Float
            if (bubble.center.x >= glyph.center.x) {
                runLeft = glyph.left
                runRight = max(bubble.left, glyph.right)
            } else {
                runLeft = min(bubble.right, glyph.left)
                runRight = glyph.right
            }
            fun overRun(r: Rect): Boolean = r.right > runLeft && r.left < runRight
            // 划线标注：箭头进得行盒，但停在「这一行墨迹 + 这条线」的外侧（规则第 9 条）。
            val noTouch = if (rowBoxEntry) {
                rectUnion(rowInk + listOfNotNull(underlineOf(glyph, box)))
            } else {
                null
            }
            // 正上方 / 正下方那一小段里量得到看得见的东西（含邻批注的字）就用它；
            // 那一段是空白时退回整行最靠下的墨迹——整行都没有墨迹时，横段才回到框边让位。
            val upBottom = if (besideRow) {
                (nearObstacles.map { it.rect } + otherInk)
                    .filter { it.bottom <= box.top + 0.5f && overRun(it) }
                    .maxOfOrNull { it.bottom }
                    ?: nearObstacles.map { it.rect }
                        .filter { it.bottom <= box.top + 0.5f }
                        .maxOfOrNull { it.bottom }
            } else {
                null
            }
            val downTop = if (besideRow) {
                (nearObstacles.map { it.rect } + otherInk)
                    .filter { it.top >= box.bottom - 0.5f && overRun(it) }
                    .minOfOrNull { it.top }
                    ?: nearObstacles.map { it.rect }
                        .filter { it.top >= box.bottom - 0.5f }
                        .minOfOrNull { it.top }
            } else {
                null
            }
            // 行间中线取**墨迹**之间：上一行墨迹（含划线）下缘 ↔ 本行墨迹上缘的中点（下方同理）。
            // 按行盒边量会让横线贴着行盒顶边抹过去，读者看到一根压着字头的横线
            // （2026-12-11 用户：横段要「走墨迹的中间」）。
            val rowInkTop = rowInk.minOfOrNull { it.top } ?: box.top
            // 同一行的墨迹包围盒一个目标字只算一次（下面两处都要它的下缘）。
            val rowInkUnion = rectUnion(rowInk)
            val rowInkGlyphBottom = rowInkUnion.bottom
            val rowInkBottom = (noTouch ?: rowInkUnion).bottom
            // 相邻行的行盒：用来判断量到的墨迹是不是真的属于**紧挨着**的那一行。
            // 上一行那一截被批注框盖住时，最靠上的障碍会隔着一整行（真机 318：313 的批注框底
            // 探进目标行 2px，上一行右边的墨迹就量不到，只剩两行外的字），照着它取中线会把
            // 横段抬到半空（算到 1531）。
            fun adjacentBox(above: Boolean): Rect? = if (above) {
                lineBoxes.filter { it.bottom <= box.top + 0.5f }.maxByOrNull { it.bottom }
            } else {
                lineBoxes.filter { it.top >= box.bottom - 0.5f }.minByOrNull { it.top }
            }
            val rowAbove = adjacentBox(above = true)
            val rowBelow = adjacentBox(above = false)
            // 墨迹属于相邻行就直接用它；量不到（那一截是空白 / 被批注框占着）时按**行距对称**估：
            // 本行墨迹下方 / 上方的行距，就是相邻行对应一侧的行距。
            val leadBelow = (box.bottom - rowInkGlyphBottom).coerceAtLeast(0f)
            val leadAbove = (rowInkTop - box.top).coerceAtLeast(0f)
            // 墨迹的下缘（上缘）必须还在相邻行盒里才认它；高出相邻行盒 2px 以上（真机 318 高
            // 4.5px）就说明量到的是再上一行 —— 那一行的墨迹量不到，改用行距对称估。
            val rowInkSlack = 2f
            val prevInk = when {
                upBottom != null && (rowAbove == null || upBottom >= rowAbove.top - rowInkSlack) -> upBottom
                rowAbove != null -> rowAbove.bottom - leadBelow
                else -> box.top - leadBelow
            }
            val nextInk = when {
                downTop != null && (rowBelow == null || downTop <= rowBelow.bottom + rowInkSlack) -> downTop
                rowBelow != null -> rowBelow.top + leadAbove
                else -> box.bottom + leadAbove
            }
            val sideMidYs = if (besideRow) {
                listOfNotNull(
                    (prevInk + rowInkTop) * 0.5f,
                    (rowInkBottom + nextInk) * 0.5f,
                )
            } else {
                emptyList()
            }
            // 自己框外那条**可见缝**的中线：邻批注的可见字下缘 ↔ 自己框的顶边（下方镜像）。
            // 透明框的上半 / 下半行距是空的，引线从框顶 / 框底竖着出去，横段可以走整条缝；
            // 只按本行字顶量会把横段压低半行，末段竖线只剩十几像素、箭头只有半个
            // （2026-12-13 真机「变化呢？」：313 的框底盖到本行字顶，可见字只到 1549，
            // 横段该在 1558；按字顶量成 1562，末段 11px，退回绕到 313 上方一行）。
            val ownEdgeMidYs = if (besideRow) {
                listOfNotNull(
                    ((prevInk + bubble.top) * 0.5f)
                        .takeIf { prevInk + NOTE_GEOM_EPS < bubble.top },
                    ((bubble.bottom + nextInk) * 0.5f)
                        .takeIf { bubble.bottom + NOTE_GEOM_EPS < nextInk },
                )
            } else {
                emptyList()
            }
            // 「横着贴字头」的量尺：行盒上半截行距（框顶到字头之间靠近字的那一半）不算行间，
            // 横段落进去就与字头齐平。上移到**墨迹中线**以后它自然落在这一带之外，
            // 不能再按整个行盒判（否则 318 的「上横下」永远排后备档，输给绕到行下方的走法）。
            val headBand = Rect(
                box.left,
                box.top + (rowInkTop - box.top) * 0.5f,
                box.right,
                box.bottom,
            )
            val liftYs = if (besideRow) {
                listOfNotNull(
                    if (upBottom == null) bubble.top - liftPad else null,
                    if (downTop == null) bubble.bottom + liftPad else null,
                )
            } else {
                listOf(bubble.top - liftPad, bubble.bottom + liftPad)
            }
            // 框与原文在**同一行**时，把上面那几条「行间墨迹中线」也开成侧边的出线高度。
            // 正右 / 正左的直线被中间的字（真机「变化」的「】」）挡住时，从这里横出去、再竖着
            // 落到原文上 / 下边，才是规则第 3 条要的「上横下 / 下横上」；只在框边中点的 0.5em
            // 区间里取点，候选里永远只有「贴字头的一条横线 + 一个钩」。
            //
            // 横向「错开」按整条行盒量太严：多行批注落在行首左侧时，框本来就和整行行盒相交
            // （行盒从版心左缘起算），可它离锚点字明明在左边。多行批注的左右出线也要能走
            // 这条行间走廊（2026-12-11 真机「尝试」：框从左列出线，先横一小段再向下折 12px
            // 才绕进走廊，读者看到的是「先平着走、忽然掉下去」）。
            val sideDisjoint = bubble.right <= box.left + NOTE_GEOM_EPS ||
                bubble.left >= box.right - NOTE_GEOM_EPS
            val multiLineSide = noteLines > 1 &&
                (arrowSide == NoteSide.RIGHT || arrowSide == NoteSide.LEFT || cornerFamily)
            val besideSideYs = if (besideRow && (sideDisjoint || multiLineSide)) {
                sideMidYs
            } else {
                emptyList()
            }
            // 行间墨迹中线（规则第 10 条）：折点候选与侧边出线高度共用同一份结果。
            // 框与目标行不在同一行时（真机 id=331：框落在上方隔行的行侧空白里，
            // 引线从框左边横出去、穿到目标行），这条中线也必须能作为侧边出口高度；
            // 否则侧边只能在障碍边 ±2px 处取点（贴着一行字脚抹过去）。
            val gapMidYs = arrowGapMidYs(
                nearObstacles,
                // 挨着本行的框：行间空隙也只在这一段（横段的横向范围）里量，
                // 邻批注的字同样算「上一行的下缘」。
                bandLeft = if (besideRow) runLeft else Float.NEGATIVE_INFINITY,
                bandRight = if (besideRow) runRight else Float.POSITIVE_INFINITY,
                extraInk = if (besideRow) otherInk else emptyList(),
            ).sortedBy { abs(it - midY) }
            // 只取落在框高内的中线：框外的中线不能夹回框边当出口高度（那会造出一条
            // 框边上的伪走廊）；落在框里的才是真正的行间走廊，可以直接从侧边横出去。
            val crossSideYs = if (besideRow) {
                emptyList()
            } else {
                gapMidYs
                    .filter { it > bubble.top + NOTE_GEOM_EPS && it < bubble.bottom - NOTE_GEOM_EPS }
                    .distinct()
            }
            // 高亮标注的箭头**一律停在行盒边框上**（规则第 9 条，2026-11-01 用户定口「没有例外」）：
            // 框与行盒搭在一起时也不许退回字墨迹，箭头尖宁可被框盖住，也不能扎进高亮底色。
            // 高亮底色与行框并不逐像素对齐（真机 313：底色下边 1202、行框下边 1199.2），
            // 所以端点取两者的**并集**——谁更靠外就停在谁的外侧，两根尺子都不进。
            // 竖缝因此可能只剩两三像素：这种情形不靠改入口来救，而是走「先横后竖」的 L
            // （见 [shortGapL]：从框边横出去、在**框的横向范围之外**竖直落到这条边上）。
            val entryBox = if (rowBoxEntry) box else rectUnion(listOf(box) + rowInk)
            // 正上 / 正下再补一个「刚好画得下箭头」的折点：竖缝够长、但行间中线正好卡在
            // 箭头画不下的位置时（真机「弹簧」：中线距字顶只有十来像素），末段就会被省掉，
            // 读者看到的是一根横线戳在字边上。把折点挪到入口前 `shortTail` 处，竖段就立得住。
            val entryY = verticalEntryEdge(entryBox, above = arrowSide != NoteSide.BELOW, noTouch)
            val tailYs = when (arrowSide) {
                // 折点得真的落在框与入口之间，否则横段会折回框里。
                NoteSide.ABOVE -> if (entryY - shortTail > bubble.bottom + NOTE_GEOM_EPS) {
                    listOf(entryY - shortTail)
                } else {
                    emptyList()
                }
                NoteSide.BELOW -> if (entryY + shortTail < bubble.top - NOTE_GEOM_EPS) {
                    listOf(entryY + shortTail)
                } else {
                    emptyList()
                }
                else -> emptyList()
            }
            ArrowTarget(
                glyph = glyph,
                obstacles = nearObstacles,
                // 有真中线时不再留「框边让出 liftPad」那一条：它离行盒太近，横线会贴着字头走。
                gapYs = listOfNotNull(
                    // 隔行、且与原文横向完全错开的批注：横段贴着框边走，竖段才够长（见函数说明）。
                    interlineLeaderY(bubble, box, lineBoxes, rowRect),
                ) + liftYs + sideMidYs + ownEdgeMidYs + gapMidYs + tailYs,
                sideYs = besideSideYs + crossSideYs,
                box = entryBox,
                headBand = headBand,
                // 指到哪个字，就从那个字的边上进：它自己不算「穿字」。整行字高不齐时
                // （'r' 比汉字矮）旧口径会把「落在字顶边」当成扎进行内，干净的竖进全被毙掉。
                own = rectUnion(rowInk.filter { it != glyph }.ifEmpty { listOf(glyph) }),
                noTouch = noTouch,
            )
        }

    val targets = buildTargets(targetPool)
    // 端字（行末 / 行首字）目标只给 [marginLegRoute]：页边距 L 横着停在它行盒朝页边那一侧的边框上。
    val marginEndTarget = marginEndGlyph?.let { buildTargets(listOf(it)).first() }

    var order = 0
    var fallback: ArrowPath? = null
    var best: ArrowPath? = null
    // [best] 是从哪个目标字量出来的：收弧线时要拿它的障碍表验「这条弧鼓出来压不压东西」。
    var bestTarget: ArrowTarget? = null
    // [shortGapSideHorizontal] 命中时的目标字：[finish] 收弧要拿它的障碍表验那条弧。
    var shortGapTarget: ArrowTarget? = null

    // 热路径的暂存区：候选折线先写进这两对数组，量完就丢。
    // 真机上「一条候选 0.12ms」的大头就是每条候选一组短命对象（点列表 / 装箱的坐标），
    // 一页几千条候选光 GC 就够呛；改成数组后逐条候选不再分配任何对象。
    val rawX = FloatArray(ARROW_ROUTE_MAX_POINTS)
    val rawY = FloatArray(ARROW_ROUTE_MAX_POINTS)
    val ptsX = FloatArray(ARROW_ROUTE_MAX_POINTS)
    val ptsY = FloatArray(ARROW_ROUTE_MAX_POINTS)
    // 折点坐标池：一条批注只建一次（旧实现每生成一次就新开两个数组，见 [ArrowElbowScratch]）。
    val elbowScratch = ArrowElbowScratch(obstacles.size)
    // 段扫描累加器：同样一条批注只建一次，几千条候选共用（见 [ArrowSegmentScan]）。
    val scan = ArrowSegmentScan()

    fun consider(
        xs: FloatArray,
        ys: FloatArray,
        count: Int,
        target: ArrowTarget,
        breakout: Boolean,
        corner: Boolean = false,
        marginLeg: Boolean = false,
        /** 省略末折的横箭头（①'）：收尾只把框角那一折收成圆角，横段保持水平。 */
        keepCorner: Boolean = false,
    ) {
        val seq = order++
        // 兜底顺序里「进了自己的框」「横穿自己那一行」排在最前面，而这两项只看两个矩形
        // （见 [arrowEnterFlags]）。比现有兜底还差的候选：既赢不了兜底，也不可能是通畅路径
        // ——通畅要求这两项都干净——直接跳过，省掉整条候选的字墨迹扫描。
        val fb = fallback
        if (fb != null) {
            val enters = arrowEnterFlags(xs, ys, count, bubble, target.own)
            val bubbleIn = (enters and 1) != 0
            val inkIn = (enters and 2) != 0
            if (arrowFallbackPrefixWorse(bubbleIn, inkIn, fb)) return
        }
        // 先廉价判一句「这条候选就算量完也赢不了」：形状名次、折数、两端直线距离都由顶点直接
        // 算出，不必碰障碍。已经有一条不交叉的通畅引线时，比它更远的「同形状同折数 / 更差形状」
        // 候选在长度这一关必输（判据里交叉、形状、折数、穿字量都打平或更差才会轮到长度）。
        // 真机上一条批注要量一千多条候选，绝大多数是这么白量的——每条都要扫几十个字墨迹。
        val mark = best
        if (mark != null && mark.clear && mark.crosses == 0 &&
            !canStillWin(xs, ys, count, mark, arrowSide, if (verticalArrow) 0f else shortTail)
        ) {
            return
        }
        val measured = measureArrowRoute(
            xs, ys, count, seq, target.index, bubble, drawnIndex, scan, hugDistance,
            gripDistance = gripDistance,
            limitClear = best, limitFallback = fallback, side = arrowSide, own = target.own,
            breakout = breakout, corner = corner,
            // 正上 / 正下不省末折（见 [verticalArrow]）：量出来就该是画出来的样子。
            shortTail = if (verticalArrow) 0f else shortTail, lineBand = target.headBand,
        )
        if (measured == null) return
        val path = when {
            marginLeg -> measured.copy(marginLeg = true)
            keepCorner -> measured.copy(shortGapCorner = true)
            else -> measured
        }
        if (path.clear) {
            // 「怼在边的两头」的突破点（见 [ArrowEdgePoint.corner]）只是**最后手段**：
            // 已经有一条不怼角的通畅引线时，哪怕它更长也不换——端点贴着行的角，比多绕几十像素
            // 难看（2026-10-28 用户定口）。这条要压过「更短」，所以不能只做择优顺序里的一项。
            // 而且必须逐条判、不能整遍否决（2026-10-30 真机「讨论」）：第二遍里怼着划线右端
            // 的那条确实最短，整遍否决会连带把「不怼角、起点已经贴到邻框边」的那条一起扔掉。
            val cur = best
            if (path.corner && cur != null && !cur.corner) return
            if (path.betterThan(cur)) {
                best = path
                bestTarget = target
            }
        } else {
            if (path.betterFallbackThan(fallback)) fallback = path
        }
    }

    // 正左 / 正右、且框与原文同一行（2026-12-12 用户定口）：标准画法是**竖横竖**
    // （从框的上 / 下边竖着出、行间走廊横穿、再竖着落进目标字上 / 下边，两直角改弧线），
    // 由 [sideDirect] 的快路径直接构造；画得干净就按它收尾。
    // **2026-12-25 用户定口：左右侧批注（行首 / 行末除外）只允许竖横竖**——2026-12-23 的
    // 「横竖横 / 横线是标准画法」（旧⑤）作废，横线直送只留给行首 / 行末（③）。
    // 末折因高亮、行距小画不下时按统一规则省略末折：横线末端画水平箭头、直接指向选区
    // 近侧竖边框或其延长线（见 [sideDirect] 的①'）；适用于所有行间横穿后转末折的情形，
    // 上下两侧同一把尺子。快路径画不干净时枚举照旧放开横出 / 横进兜底（箭头必画）。
    var vhvOnly = arrowSide == NoteSide.RIGHT || arrowSide == NoteSide.LEFT
    // 重测时要恢复的侧边出线高度（[select] 里可能把它清掉，见那段注释）。
    val sideY0 = preferSideY

    // ---- 快路径（2026-12-12 用户定口，方案见 docs/旁注布点-引线快路径方案.md）----
    // 确定画法直接构造、走现有打分链量一次：拿到通畅结果就当场收尾；拿不到就把
    // 痕迹清空（[select] 遍间重置同一把尺子），落回全量枚举——输出要么是确定形状的
    // 通畅路径，要么与「没跑过快路径」逐字相同。

    /**
     * ② 解锁预检：[t] 画不画得出竖横竖。走廊（[ArrowTarget.gapYs] 里的任一 y）必须落在
     * 框纵向跨度**之外**：竖着出（框上 / 下边）够不到跨度里的 y，一条竖横竖都排不出来
     * （多行框正落在行间走廊里、框的上下都没有可用走廊的几何）。
     */
    fun vhvGeometryPossible(t: ArrowTarget): Boolean {
        val sameRow = bubble.top < t.box.bottom - NOTE_GEOM_EPS &&
            bubble.bottom > t.box.top + NOTE_GEOM_EPS
        if (!sameRow) return false
        if (t.gapYs.any {
                it < bubble.top - NOTE_GEOM_EPS || it > bubble.bottom + NOTE_GEOM_EPS
            }
        ) {
            return true
        }
        // 折点池的横段 y 还可能来自图形 / 表格 / 框的边：它们只要有一条整体落在框跨度外，
        // 走廊就仍可能存在——不下断言（宁可多跑一遍锁定，不可漏跑）。
        return t.bendRects.any {
            it.bottom < bubble.top - NOTE_GEOM_EPS || it.top > bubble.bottom + NOTE_GEOM_EPS
        }
    }

    /** 框边与 [other] 的行盒之间夹着几行正文（与 [finish] 的 `rowsBetween` 数同一把尺子）。 */
    fun rowsBetweenLineBoxes(other: Rect): Int {
        val lo: Float
        val hi: Float
        if (other.center.y >= bubble.center.y) {
            lo = bubble.bottom
            hi = other.top
        } else {
            lo = other.bottom
            hi = bubble.top
        }
        if (hi <= lo) return 0
        return lineBoxes.count {
            it.center.y > lo + NOTE_GEOM_EPS && it.center.y < hi - NOTE_GEOM_EPS
        }
    }

    /**
     * ③ 的门槛（2026-12-12 用户定口）：选区 reaches 这一行的**行末 / 行首字**、且框整体在
     * 那一侧——短行右侧的批注（原文含最右字）直接画横线，左侧镜像；折行选区（一半在上一行
     * 行末、一半在下一行行首）批注在侧同样直接走两侧。「到行末字」按整页逐字墨迹量：
     * 目标字就是这一行最靠边的那团墨，横线与行末之间没有正文。
     */
    fun reachesLineEdge(t: ArrowTarget): Boolean {
        // 「到行末字」必须有**整页字形**作证：没有字形列表（纯几何调用）就无从证明目标字
        // 外面没有正文，③ 一律不发、落回竖横竖——生产调用方恒传页面墨迹，不受影响。
        if (glyphs.isEmpty()) return false
        val right = arrowSide == NoteSide.RIGHT
        val row = rowOfGlyph(t.glyph, glyphs)
        return if (right) {
            val rowRight = row.maxOfOrNull { it.right } ?: return false
            t.glyph.right >= rowRight - NOTE_GEOM_EPS &&
                bubble.left >= t.glyph.right + NOTE_GEOM_EPS
        } else {
            val rowLeft = row.minOfOrNull { it.left } ?: return false
            t.glyph.left <= rowLeft + NOTE_GEOM_EPS &&
                bubble.right <= t.glyph.left - NOTE_GEOM_EPS
        }
    }

    /**
     * ①③④ 快路径：纯左 / 纯右 + 同一行，确定画法——
     * 选区到行末 / 行首字且框整体在那一侧时画**横线**（③，新定口优先于旧锁；护栏：
     * 落点在目标字墨迹竖带内，12-12「变化呢？」的「横线停在字顶上方」几何不会由此产生）；
     * 折行框走④；否则唯一合法形状是**竖横竖**（①，12-12 上午的锁）：框上 / 下边竖着出、
     * 行间走廊横穿、目标字上 / 下边竖着进；末折画不下时省略末折、横线末端画水平箭头
     * 指向近侧竖边框（①'，2026-12-25 统一规则，上下同一把尺子）。
     * 都直接构造、走现有 [consider] 链量一次。
     *
     * @return true = [best] 已是通畅、画得下、不交叉的确定形状，调用方可当场收尾。
     */
    fun sideDirect(): Boolean {
        val right = arrowSide == NoteSide.RIGHT
        val exitEdge = if (right) ARROW_EDGE_LEFT else ARROW_EDGE_RIGHT
        val entryEdge = if (right) ARROW_EDGE_RIGHT else ARROW_EDGE_LEFT
        val pad = max(bubbleEm * 0.5f, NOTE_GEOM_EPS)
        for (t in targets) {
            val sameRow = bubble.top < t.box.bottom - NOTE_GEOM_EPS &&
                bubble.bottom > t.box.top + NOTE_GEOM_EPS
            if (!sameRow) continue
            // ③ 横线：落点 y = 与框中心对齐、离选区上下角 0.5em 的点（与入口生成同源），
            // 必在字墨迹竖带内；横线得真的横得出去（首段出框边、末段从字边外进）。
            // x 停在**看得见的那条边**上（选区落墨带，见 [arrowSideEntries] 的横进口径）。
            if (reachesLineEdge(t)) {
                val h = t.glyph.height
                val bandA = max(t.glyph.top, anchor.top + h * 0.5f)
                val bandB = min(t.glyph.bottom, anchor.bottom - h * 0.5f)
                if (bandA <= bandB + 0.01f) {
                    val y = clampInset(bandA, bandB, bubble.center.y)
                    if (y >= bubble.top - 0.01f && y <= bubble.bottom + 0.01f) {
                        rawX[0] = if (right) bubble.left else bubble.right
                        rawY[0] = y
                        rawX[1] = if (right) {
                            max(t.glyph.right, cornerAnchor.right)
                        } else {
                            min(t.glyph.left, cornerAnchor.left)
                        }
                        rawY[1] = y
                        if (endpointsOutward(rawX, rawY, 2, exitEdge, entryEdge)) {
                            consider(rawX, rawY, 2, t, breakout = false)
                        }
                    }
                }
            }
            val b = best
            if (b != null && b.clear && b.drawable && b.crosses == 0 && !b.corner && b.bends == 0) {
                return true // ③ 已拿到通畅直线，不必再试①④
            }
            // ④ 折行侧批注的横线（2026-12-22 用户定口）：框折成多行落在侧边、与原文同一行时，
            //    从框朝原文那一侧的边**直接横着出**，横线走在**行间墨迹中点**上
            //    （[ArrowTarget.sideYs]：上一行墨迹下缘 ↔ 本行墨迹上缘的中点，下方同理），
            //    箭头停在原文朝框那一侧的竖直边线上；横线的高度落在原文上下范围之外时，
            //    停在那条竖边线的**延长线**上。
            //    出线点跟着横线走、不钉在 0.5em 处（用户定口）：缝在哪，就从框边的那个高度出去。
            //    取哪条缝：离框纵向跨度最近的那条（框跨在缝里就是它本身）。
            //    ③ 已经画出干净横线时不走这里（选区顶到行首 / 行末字，横线本就在字墨迹竖带里）。
            //    真机 2026-12-22「加个批注看看」：两行框沉在被标注行下方，竖横竖只能绕到下一行
            //    下面兜一圈（框底 → 行间 → 扎回原文底边）；而被标注行与下一行之间那条缝正好横在
            //    框的跨度里，横着出去一步就到位。
            if (noteLines > 1) {
                val gap = t.sideYs.minByOrNull {
                    when {
                        it < bubble.top -> bubble.top - it
                        it > bubble.bottom -> it - bubble.bottom
                        else -> 0f
                    }
                }
                if (gap != null &&
                    gap >= bubble.top - NOTE_GEOM_EPS && gap <= bubble.bottom + NOTE_GEOM_EPS
                ) {
                    rawX[0] = if (right) bubble.left else bubble.right
                    rawY[0] = gap
                    rawX[1] = if (right) {
                        max(t.glyph.right, cornerAnchor.right)
                    } else {
                        min(t.glyph.left, cornerAnchor.left)
                    }
                    rawY[1] = gap
                    if (endpointsOutward(rawX, rawY, 2, exitEdge, entryEdge)) {
                        consider(rawX, rawY, 2, t, breakout = false)
                    }
                }
            }
            val b4 = best
            if (b4 != null && b4.clear && b4.drawable && b4.crosses == 0 && !b4.corner &&
                b4.bends == 0
            ) {
                return true // ④ 已拿到通畅直线，不必再试①
            }
            // 2026-12-25 用户定口：左右侧批注（行首 / 行末除外）只画竖横竖——旧⑤的
            // 「横竖横 / 横线是标准画法」（2026-12-23）作废；横线直送只留给行首 / 行末的③。
            // ① 竖横竖：走廊取现行折点池（[ArrowTarget.gapYs]，按现行口径排好序）里落在
            // 框纵向跨度外的那些 y；出 / 入的 x 取现行沿边取点的第一候选（对齐另一端、离角
            // 0.5em）。逐条构造、逐条量，择优交给 [consider]。
            //
            // 2026-12-25 用户定口：上下两侧同一把尺子。末折画不下时按统一规则省略末折——
            // 横线末端画水平箭头、直接指向选区近侧竖边框（或它的延长线），横段停在边框外
            // 2px（与 [stopOutsideInk] 同尺）；走廊不再要求落在入口边外侧。旧口径只认入口边
            // 外侧的走廊：高亮铺满整行盒时上方那条缝永远被拒、下方缝永远放行，上下两样
            // （真机 id=324：上方缝在行盒里被「末段必须从入口边外侧进」一票否决）。
            val alongLo = max(t.glyph.left, anchor.left + t.glyph.height * 0.5f)
            val alongHi = min(t.glyph.right, anchor.right - t.glyph.height * 0.5f)
            // 0.5em 取点区间反向（这条边放不下 1em 内缩）时，枚举把整条边按突破候选处理
            // （护栏夹到边端，见 [edgePoints] 的 hasBand）；这里若拿区间中点救出来，构造出
            // 的是与枚举不同族的一条竖横竖，「零语义损失」就破了（真机旁注窄于一个字宽时
            // 会撞上）。区间反向就放弃①、落回枚举，输出与没跑过快路径逐字相同。
            val exitLo = bubble.left + pad
            val exitHi = bubble.right - pad
            if (exitHi < exitLo - 0.01f || alongHi < alongLo - 0.01f) continue
            val entryX = clampInset(alongLo, alongHi, bubble.center.x)
            val exitX = clampInset(exitLo, exitHi, entryX)
            val endX = if (right) {
                max(t.glyph.right, cornerAnchor.right) + ARROW_NO_TOUCH_GAP_PX
            } else {
                min(t.glyph.left, cornerAnchor.left) - ARROW_NO_TOUCH_GAP_PX
            }
            for (y in t.gapYs) {
                val above = y < bubble.top - NOTE_GEOM_EPS
                val down = y > bubble.bottom + NOTE_GEOM_EPS
                if (above == down) continue // 走廊落在框的纵向跨度里：竖着出够不到
                val entryY = verticalEntryEdge(t.box, above = above, noTouch = t.noTouch)
                val edge = if (above) ARROW_EDGE_TOP else ARROW_EDGE_BOTTOM
                if (abs(y - entryY) >= shortTail - NOTE_GEOM_EPS) {
                    // 末折画得下：走廊须落在入口边外侧、竖着进（规则第 9 条，旧口径）。
                    val ok = if (above) y < entryY - NOTE_GEOM_EPS else y > entryY + NOTE_GEOM_EPS
                    if (!ok) continue
                    rawX[0] = exitX
                    rawY[0] = if (above) bubble.top else bubble.bottom
                    rawX[1] = exitX
                    rawY[1] = y
                    rawX[2] = entryX
                    rawY[2] = y
                    rawX[3] = entryX
                    rawY[3] = entryY
                    val m = simplifyInto(rawX, rawY, 4, ptsX, ptsY)
                    if (m < 2) continue
                    if (!orthogonalShaped(ptsX, ptsY, m, false, false)) continue
                    if (!endpointsOutward(ptsX, ptsY, m, edge, edge)) continue
                    consider(ptsX, ptsY, m, t, breakout = false)
                } else {
                    // 走廊贴着出框的那条边（≤2px）就是「平行影子」（10-31 / 12-18 定口：
                    // 横段沿框底 / 框顶平行抹过去像框下多一条影子）——①' 不走它，交回枚举
                    // 另找出路（finish 的 legOffBubble 对完整竖横竖仍管用，这里只挡①'）。
                    // 走廊必须离目标字的墨迹带至少 1px（进的那一侧）：退化走廊（估计中线
                    // 正好落在字顶 / 字底上）会让横段贴着字头 / 字脚抹过去——量测只认「穿进去」，
                    // 贴边算干净，这里自己挡一道。真缝里的走廊（id=324：离字头 7.5px）不受影响。
                    val exitEdge = if (above) bubble.top else bubble.bottom
                    if (abs(y - exitEdge) <= 2f) continue
                    val clearOfGlyph = if (above) y <= t.glyph.top - 1f else y >= t.glyph.bottom + 1f
                    if (!clearOfGlyph) continue
                    // 末折画不下：省略末折，横线末端画水平箭头指向近侧竖边框。框角那一折
                    // 收尾时保留成圆角（[ArrowPath.shortGapCorner]），横段保持水平。
                    rawX[0] = exitX
                    rawY[0] = if (above) bubble.top else bubble.bottom
                    rawX[1] = exitX
                    rawY[1] = y
                    rawX[2] = endX
                    rawY[2] = y
                    val m = simplifyInto(rawX, rawY, 3, ptsX, ptsY)
                    if (m < 2) continue
                    if (!orthogonalShaped(ptsX, ptsY, m, false, true)) continue
                    val entryEdge = if (right) ARROW_EDGE_RIGHT else ARROW_EDGE_LEFT
                    if (!endpointsOutward(ptsX, ptsY, m, edge, entryEdge)) continue
                    consider(ptsX, ptsY, m, t, breakout = false, keepCorner = true)
                }
            }
        }
        val b = best
        // 收尾认的形状：直线（③④）、完整竖横竖（①，rawBends=2）、省略末折的竖横
        // （①'，rawBends=1 且横着收尾——2026-12-25 用户定口的统一末折规则）。
        return b != null && b.clear && b.drawable && b.crosses == 0 && !b.corner &&
            (b.bends == 0 || b.rawBends == 2 ||
                (b.rawBends == 1 && abs(b.points.last().y - b.points[b.points.size - 2].y) < 0.01f))
    }

    /** 一组「出口 × 入口」：直线能走就直线，走不通再按折数由少到多试正交折线。 */
    fun tryRoute(exit: ArrowEnd, entry: ArrowEnd, target: ArrowTarget) {
        // 这一组端点开始时的候选序号：判断「best 是不是这一组刚找到的」，
        // 免得把上一组端点找到的折线当成「本组已达标」而过早收手。
        val orderBefore = order
        val breakout = exit.breakout || entry.breakout
        // 「怼在边的两头」的突破：0.5em 可以突破到缝上，但不该突破到角上（见 [ArrowEdgePoint.corner]）。
        val corner = (exit.breakout && exit.corner) || (entry.breakout && entry.corner)
        // 突破点把自己的坐标钉死（[bandLow]），这一遍不做「同一条线只量一次」的去重。
        val dedupeStraight = !breakout
        // 0) 两端同向 ⇒ 一条直线。两端的落点都在边上的可动区间里，
        //    取两段区间的交集：交点就是「两端各自滑到同一个坐标」的那条直线。
        //    （旧口径要求两端坐标严丝合缝地相等，框边按 0.5em 内缩后差一两像素就永远凑不齐，
        //    本来一条直线能解决的「正右批注」被迫走成两折 Z 形。）
        if (exit.horizontal == entry.horizontal) {
            val lo = max(exit.lo, entry.lo)
            val hi = min(exit.hi, entry.hi)
            val shared = when {
                lo <= hi + 0.01f -> {
                    // 优先用入口 / 出口本身的坐标：它们是按字缝 / 带中点生成的，
                    // 按框心夹取会偏到带边（常落在字里），缝点反而被丢掉。
                    val entryCoord = if (exit.horizontal) entry.point.y else entry.point.x
                    val exitCoord = if (exit.horizontal) exit.point.y else exit.point.x
                    when {
                        entryCoord >= lo - 0.01f && entryCoord <= hi + 0.01f -> entryCoord
                        exitCoord >= lo - 0.01f && exitCoord <= hi + 0.01f -> exitCoord
                        else -> clampInset(
                            min(lo, hi),
                            max(lo, hi),
                            if (exit.horizontal) bubble.center.y else bubble.center.x,
                        )
                    }
                }
                // 两段「离角 0.5em」的可用区间对不上（一行高的框只剩中点，字墨迹中心又差几像素）：
                // 差得不多就按规则第 4 条后半句**取消内缩**，取两段之间正中的坐标。
                // 放宽也有底线：坐标得同时落在两条边的**整段**范围内（[ArrowEnd.edgeLo] /
                // [ArrowEnd.edgeLo]），否则起点就滑出框边、漂到框外去了。
                // 不这么做，正右批注明明没阻挡也会被折成三段（2026-10-25 用户第 7 条）。
                lo - hi <= max(bubbleEm * 0.5f, 2f) -> {
                    val edgeLo = max(exit.edgeLo, entry.edgeLo)
                    val edgeHi = min(exit.edgeHi, entry.edgeHi)
                    val at = (lo + hi) * 0.5f
                    if (edgeLo <= edgeHi && at >= edgeLo - 0.01f && at <= edgeHi + 0.01f) at else null
                }
                else -> null
            }
            if (shared != null) {
                if (exit.horizontal) {
                    // 横线：y 取两段 y 区间的共同坐标，x 各走各的边界（框边 → 文字边）。
                    if (abs(exit.point.x - entry.point.x) > 0.01f) {
                        rawX[0] = exit.point.x
                        rawY[0] = shared
                        rawX[1] = entry.point.x
                        rawY[1] = shared
                        if (endpointsOutward(rawX, rawY, 2, exit.edge, entry.edge) &&
                            (!dedupeStraight ||
                                target.markStraight(rawX[0], rawY[0], rawX[1], rawY[1]))
                        ) {
                            consider(rawX, rawY, 2, target, breakout, corner)
                        }
                    }
                } else {
                    // 竖线：x 取两段 x 区间的共同坐标，y 各走各的边界（框边 → 行盒边）。
                    if (abs(exit.point.y - entry.point.y) > 0.01f) {
                        rawX[0] = shared
                        rawY[0] = exit.point.y
                        rawX[1] = shared
                        rawY[1] = entry.point.y
                        if (endpointsOutward(rawX, rawY, 2, exit.edge, entry.edge) &&
                            (!dedupeStraight ||
                                target.markStraight(rawX[0], rawY[0], rawX[1], rawY[1]))
                        ) {
                            consider(rawX, rawY, 2, target, breakout, corner)
                        }
                    }
                }
            }
        }
        // 1) 折线：只用横 / 竖段，且第一段 ⊥ 框边、最后一段 ⊥ 文字框边。
        // 折数由少到多，一旦这个折数有通畅路径就不再试更多折（少折永远优先）。
        //
        // 已经有一条「不交叉、形状已是首选」的通畅引线时，**比它还远的端点组合只剩直线可能**：
        // 折线长度 ≥ 两端直线距离 > 现有引线长度，交叉数 = 0 打平、形状名次不占优、
        // 穿字量都是 0，这几条判据全打平或更差，长度这一关必输。直线有 form=0 的可能，
        // 上面已经量过，这里跳过的只是白量的折线。
        // （正下批注一页九条要问一千六百组端点、量一千四百多条候选，剪掉的正是这一批。）
        //
        // 折数这一关要留神：判据里折数排在长度**前面**，所以只有「折数比现有引线还多」
        // 的档才一定输；折数更少的那几档哪怕更长，也可能靠少折翻盘，照样要生成。
        val limit = best
        val skipElbows = limit != null && limit.clear && limit.crosses == 0 &&
            limit.drawable && limit.form <= ARROW_FORM_FIRST &&
            (exit.point.x - entry.point.x) * (exit.point.x - entry.point.x) +
            (exit.point.y - entry.point.y) * (exit.point.y - entry.point.y) >
            (limit.length + 0.5f) * (limit.length + 0.5f)
        // 折数这一关按**模板**折数比：末折删不删要到收尾才知道，早停不能因此少试一档。
        val skipAboveBends = if (limit != null && skipElbows) limit.rawBends else ARROW_MAX_BENDS
        val exitSign = arrowOutwardSign(exit.edge)
        val entrySign = arrowOutwardSign(entry.edge)
        // 首 / 末段方向：出口边在左右 ⇒ 横着出，在上下 ⇒ 竖着出；未知时不预筛。
        val firstNeed = when (exit.edge) {
            ARROW_EDGE_LEFT, ARROW_EDGE_RIGHT -> ARROW_NEED_HORIZONTAL
            ARROW_EDGE_TOP, ARROW_EDGE_BOTTOM -> ARROW_NEED_VERTICAL
            else -> ARROW_NEED_ANY
        }
        val lastNeed = when (entry.edge) {
            ARROW_EDGE_LEFT, ARROW_EDGE_RIGHT -> ARROW_NEED_HORIZONTAL
            ARROW_EDGE_TOP, ARROW_EDGE_BOTTOM -> ARROW_NEED_VERTICAL
            else -> ARROW_NEED_ANY
        }
        for (bends in 1..ARROW_MAX_BENDS) {
            if (bends > skipAboveBends) break
            emitElbowRoutes(
                start = exit.point,
                end = entry.point,
                obstacleRects = target.obstacleRects,
                bends = bends,
                extraYs = target.gapYs,
                bendRects = target.bendRects,
                pool = target.bendPool,
                px = rawX,
                py = rawY,
                firstNeed = firstNeed,
                lastNeed = lastNeed,
                exitSign = exitSign,
                entrySign = entrySign,
                scratch = elbowScratch,
                emit = { xs, ys, n ->
                    // 先验形状再量：不合规矩的候选连障碍都不用看。
                    val m = simplifyInto(xs, ys, n, ptsX, ptsY)
                    if (m >= 2 &&
                        orthogonalShaped(ptsX, ptsY, m, exit.horizontal, entry.horizontal) &&
                        endpointsOutward(ptsX, ptsY, m, exit.edge, entry.edge)
                    ) {
                        consider(ptsX, ptsY, m, target, breakout, corner)
                    }
                },
            )
            // 只有「通畅且一条已画引线都不交叉」才值得停：判据里交叉数排第一，
            // 早停在这里会把「多折一次但绕开别人引线」的路子直接掐掉。
            // 而且要**本组端点**自己找到了不差于当前折数的路：早停看的是全局最优的话，
            // 上一组端点找到的一折折线会让这一组连两折都不试，竖着进 / 竖着出的
            // 「下横上」就永远轮不到（2026-10-25 用户第 8 条）。
            val b = best
            if (b != null && b.order >= orderBefore && b.clear && b.rawBends <= bends &&
                // 形状已经首选、也不是「贴着字头横着走」才值得早停：否则少一折的
                // 后备形状压不住首选的多折（2026-12-07「变化」：一折的横线贴字头，
                // 三折的「行间横穿再竖着落下」才是读者要的）。
                (b.form <= ARROW_FORM_FIRST || !b.flatOverHead) &&
                (b.crosses == 0 || !anyDrawn)
            ) {
                break
            }
        }
    }

    /**
     * 「页边距里的 L」的四角版（行首 / 行末例外，2026-11-23 用户定口；2026-12-16 折行选区补充）。
     *
     * 布点把框摆进页边空白那一列（[NoteSide.ABOVE_LEFT] / `BELOW_LEFT` / 右上 / 右下），
     * 且框整体在目标字的上方 / 下方时，引线就该顺着那条空白走：从框朝字那条边竖下来
     * （上去），贴着页边空白走到字的中线高度，再横着停在目标字所在**行盒朝页边那一侧
     * 的边框上**（2026-12-22 用户定口，真机「不足以引发质的形变。」）：横段与箭头整体
     * 在行盒外，整条 L 比旧画法右移末字后面那半格——高亮底色铺满整行，「。」的末半格
     * 也算行盒内，横段扎进字侧就是侵入了原文行盒。
     *
     * 框允许**横跨字列**：折行选区的批注压着锚行的选中部分（2026-12-16 用户定口），
     * 不再要求整块在页边列里；但竖段必须落在字缘**朝页边距的一侧之外**、横段画得下箭头，
     * 否则竖段切字、横段侵进行盒，一律不认。于是右侧的框右缘伸进页边空白就走右边距；
     * 左侧的框只有本身就在最左时走左边距，其余退回枚举直着走字缝。
     *
     * 这条不能交给 [cornerRoute]：四角的横段从框的**侧边**横出去、落点在选区的收角带里
     * （离角 0.5em），框贴着页边距时那一竖正好落在两个字中间——真机「在几章中」的引线
     * 就是 x≈134.3 夹在「在」(右缘 133) 与「几」(左缘 134.8) 之间切下去的。
     *
     * 找不到干净的两段（横段短到画不下箭头、竖段被邻框堵住、或与已画引线交叉）时返回
     * `null`，调用方照旧按四角走廊枚举。
     */
    fun marginLegRoute(): ArrowPath? {
        if (marginSide == 0) {
            trace?.add("marginLeg: 没试（marginSide=0：锚行选区不贴行首 / 行末）")
            return null
        }
        val pad = max(bubbleEm * 0.5f, NOTE_GEOM_EPS)
        val bandLo = bubble.left + pad
        val bandHi = bubble.right - pad
        if (bandHi <= bandLo) {
            trace?.add("marginLeg: 没试（框宽放不下竖段带）")
            return null
        }
        fun measureLeg(count: Int, t: ArrowTarget, label: String): ArrowPath? {
            val g = t.glyph
            val m = simplifyInto(rawX, rawY, count, ptsX, ptsY)
            if (m < 3) {
                trace?.add("$label: 目标(${g.left},${g.top},${g.right},${g.bottom}) 三点收成直线，拒")
                return null
            }
            val route = measureArrowRoute(
                ptsX, ptsY, m, order++, t.index, bubble, drawnIndex, scan, hugDistance,
                side = arrowSide, own = t.own, shortTail = shortTail, lineBand = t.headBand,
            )
            if (route == null) {
                trace?.add("$label: 目标(${g.left},${g.top},${g.right},${g.bottom}) 量路失败（被挡 / 画不下箭头），拒")
                return null
            }
            if (!route.clear || route.crosses > 0) {
                trace?.add(
                    "$label: 目标(${g.left},${g.top},${g.right},${g.bottom}) 不通" +
                        "(clear=${route.clear} crosses=${route.crosses})，拒",
                )
                return null
            }
            return route.copy(marginLeg = true)
        }
        var out: ArrowPath? = null
        // 至少有一个目标几何上够得着页边距 L（在框正上 / 正下、竖段外向画得下箭头），
        // 只是直竖段被障碍挡住；或者原文折行、框横向跨过正文但页边那一头没伸进空白。
        // 只有这两种情况才走下面的侧出绕行，不能把普通单行、框也不贴页边的目标硬用页边距兜走。
        var blockedLeg = false
        var wrappedNeedsMarginDetour = false
        // 端字（行末 / 行首字）不在共享 targets 里，这里补上：页边距 L 从它的行盒边框横着停进去。
        val allTargets = targets + listOfNotNull(marginEndTarget)
        for (t in allTargets) {
            val g = t.glyph
            val above = bubble.bottom <= g.top + NOTE_GEOM_EPS
            val below = bubble.top >= g.bottom - NOTE_GEOM_EPS
            if (!above && !below) {
                trace?.add("marginLeg: 目标(${g.left},${g.top},${g.right},${g.bottom}) 不在框正上 / 正下，跳过")
                continue
            }
            // 入口缘取目标字所在**行盒**朝页边那一侧的边框，不取字的墨迹缘（2026-12-22 用户定口）：
            // 墨迹缘比行盒边窄（「。」的墨迹后面还挂着半格），按墨迹缘取入口会让横段加箭头
            // 整截侵进行盒——高亮底色铺满整行，读者看到的就是横段戳在原文上。行盒边即读者
            // 看得见的那条行 / 底色缘：横段全走在盒外，箭头停在盒边上指着行末。
            val xEntry = if (marginSide < 0) t.box.left else t.box.right
            val yEntry = clampInset(g.top, g.bottom, g.center.y)
            // 竖段的 x：从行盒缘往页边那一侧退「画得下箭头」的长度，再夹进框边的 0.5em 内缩带。
            val reach = max(shortTail, bubbleEm * 0.5f)
            val xExit = clampInset(bandLo, bandHi, xEntry + marginSide * reach)
            // 竖段要落在行盒边**朝页边距的一侧之外**，横段才画得下箭头（第 11 条的另一半：
            // 末折要看得见）。竖段落进字列里就是切字。框只有页边那一头真的伸进页边空白时才
            // 放行（2026-12-16 用户定口，折行选区）。
            val outward = (xExit - xEntry) * marginSide
            if (outward < shortTail - NOTE_GEOM_EPS) {
                // 2027-01-01 用户定口：原文折行时优先从左右页边距走线，再横向指向原文。
                // 折行选区的框常常横跨整行、页边那一头没伸进空白；此时仍可从框朝页边
                // 的那条竖边横出去，沿页边空白竖下，再横着停在端字行盒边框上。
                if (!singleRowSelection && verticalArrow) wrappedNeedsMarginDetour = true
                trace?.add(
                    "marginLeg: 目标(${g.left},${g.top},${g.right},${g.bottom}) 竖段外向=$outward" +
                        " < 画箭头长=$shortTail（框的页边距那头没伸进空白），拒",
                )
                continue
            }
            rawX[0] = xExit
            rawY[0] = if (above) bubble.bottom else bubble.top
            rawX[1] = xExit
            rawY[1] = yEntry
            rawX[2] = xEntry
            rawY[2] = yEntry
            val leg = measureLeg(3, t, "marginLeg")
            if (leg == null) {
                blockedLeg = true
                continue
            }
            if (leg.betterThan(out)) out = leg
        }
        if (out != null) {
            trace?.add("marginLeg: 命中页边距 L")
            return out
        }
        if (!blockedLeg && !wrappedNeedsMarginDetour) {
            trace?.add("marginLeg: 没有可用路径")
            return null
        }
        // 直竖段被别的旁注框堵住（或折行选区的框没伸进页边空白）时，改从框朝页边那一侧的
        // 竖边横着出去、沿页边空白里绕到障碍外侧竖直下行，再横着停在端字行盒朝页边那一侧的
        // 边框上（2026-12-27 用户定口：走页边距通道的引线必须从侧面横向指向行首 / 行末原文，
        // 不能先绕到原文上方再竖下来；2027-01-01 折行选区同样走这条）。
        val sideRight = marginSide > 0
        val sideEdge = if (sideRight) bubble.right else bubble.left
        val bandYA = bubble.top + pad
        val bandYB = bubble.bottom - pad
        val yLo = min(bandYA, bandYB)
        val yHi = max(bandYA, bandYB)
        val yMid = clampInset(yLo, yHi, bubble.center.y)
        val sideYs = floatArrayOf(
            yMid,
            clampInset(yLo, yHi, bubble.top + (bubble.bottom - bubble.top) * 0.25f),
            clampInset(yLo, yHi, bubble.top + (bubble.bottom - bubble.top) * 0.75f),
        )
        val clearSolid = gripDistance
        for (t in allTargets) {
            val g = t.glyph
            val above = bubble.bottom <= g.top + NOTE_GEOM_EPS
            val below = bubble.top >= g.bottom - NOTE_GEOM_EPS
            if (!above && !below) continue
            val xEntry = if (marginSide < 0) t.box.left else t.box.right
            val yEntry = clampInset(g.top, g.bottom, g.center.y)
            // 竖段既要在行盒朝页边距的一侧之外（横段画得下箭头），也要在框的横向范围之外
            // （首段才真是从框的侧边横着出去）。
            val minChannel = if (sideRight) {
                max(sideEdge + NOTE_GEOM_EPS, xEntry + shortTail)
            } else {
                min(sideEdge - NOTE_GEOM_EPS, xEntry - shortTail)
            }
            val loY = min(yEntry, yMid)
            val hiY = max(yEntry, yMid)
            val xs = ArrayList<Float>()
            xs += minChannel
            for (o in obstacles) {
                if (o.band) continue
                val r = o.rect
                if (r.bottom <= loY - NOTE_GEOM_EPS || r.top >= hiY + NOTE_GEOM_EPS) continue
                if (sideRight) {
                    if (r.right + clearSolid > minChannel) xs += r.right + clearSolid
                } else {
                    if (r.left - clearSolid < minChannel) xs += r.left - clearSolid
                }
            }
            xs.sort()
            if (!sideRight) xs.reverse()
            var prev = Float.NaN
            for (channel in xs) {
                if (!prev.isNaN() && abs(channel - prev) < 0.5f) continue
                prev = channel
                // 通道必须仍在页边距那一侧：右侧只增、左侧只减。
                if (sideRight && channel < minChannel - 0.01f) continue
                if (!sideRight && channel > minChannel + 0.01f) continue
                for (y0 in sideYs) {
                    val spanLo = min(yEntry, y0)
                    val spanHi = max(yEntry, y0)
                    // 竖段换一个无障碍的 x：从当前 x 起逐次推到挡住它的那个障碍外侧。
                    var channelX = channel
                    var guard = 0
                    while (guard++ < 8) {
                        var pushed = false
                        for (o in obstacles) {
                            if (o.band) continue
                            val r = o.rect
                            if (r.bottom <= spanLo - NOTE_GEOM_EPS || r.top >= spanHi + NOTE_GEOM_EPS) continue
                            val inside = if (sideRight) {
                                channelX > r.left - clearSolid && channelX < r.right + clearSolid
                            } else {
                                channelX > r.left - clearSolid && channelX < r.right + clearSolid
                            }
                            if (!inside) continue
                            val next = if (sideRight) r.right + clearSolid else r.left - clearSolid
                            if ((next - channelX) * marginSide > 0f) {
                                channelX = next
                                pushed = true
                            }
                        }
                        if (!pushed) break
                    }
                    rawX[0] = sideEdge
                    rawY[0] = y0
                    rawX[1] = channelX
                    rawY[1] = y0
                    rawX[2] = channelX
                    rawY[2] = yEntry
                    rawX[3] = xEntry
                    rawY[3] = yEntry
                    val leg = measureLeg(4, t, "marginLeg侧出") ?: continue
                    if (leg.betterThan(out)) out = leg
                }
            }
        }
        trace?.add(
            if (out == null) "marginLeg: 没有可用路径" else "marginLeg: 命中页边距侧出 L",
        )
        return out
    }

    /**
     * 侧位批注的「角上横线」（2026-12-23 用户定口，真机「不足以引发质的形变。」）。
     *
     * 批注框整体落在目标行选区的正上 / 正下（不同行）、且框与选区之间的竖向空档短到画不下
     * 一个箭头（< [shortTail]）时，竖横竖的两条竖腿（出框首段、进选区末段）都立不住，收角后
     * 整条成了弧+线+弧，读者看不出它指这一行。这时把两条竖腿都省掉，只画**从框朝原文那一侧
     * 的角横着出去的一条横线**，箭头停在原文朝框那一侧行盒缘的**延长线**上——横段不侵进选区，
     * 口径与 [marginLegRoute]、sideDirect 的横线一致（字墨迹缘与选区并集缘取外缘）。
     *
     * 只在竖横竖被锁死（无同行目标）且空档确实短时试；画不干净返回 `null`，调用方照旧交给
     * [select] 的解锁重测 / 枚举。
     */
    fun shortGapSideHorizontal(): ArrowPath? {
        val right = arrowSide == NoteSide.RIGHT
        val exitEdge = if (right) ARROW_EDGE_LEFT else ARROW_EDGE_RIGHT
        val entryEdge = if (right) ARROW_EDGE_RIGHT else ARROW_EDGE_LEFT
        var out: ArrowPath? = null
        for (t in targets) {
            // 框整体在选区正上 / 正下：竖横竖的两条竖腿才成了「首段 / 末段」、才谈得上省掉。
            // 纵向范围取选区片段并集（[cornerAnchor]），不取行盒（可能整行宽）——现行竖横竖
            // 的落点 y 用的就是选区底这条尺子。
            val below = bubble.top >= cornerAnchor.bottom - NOTE_GEOM_EPS
            val above = bubble.bottom <= cornerAnchor.top + NOTE_GEOM_EPS
            if (!below && !above) {
                trace?.add("shortGap: 目标不在框正上 / 正下（选区纵向=${cornerAnchor.top}..${cornerAnchor.bottom}）")
                continue
            }
            // 竖向空档短到画不下带箭头的竖段：首段、末段都省掉。
            val gap = if (below) bubble.top - cornerAnchor.bottom else cornerAnchor.top - bubble.bottom
            if (gap >= shortTail - NOTE_GEOM_EPS) {
                trace?.add("shortGap: 空档=$gap 画得下竖腿（门槛=$shortTail），不走这条")
                continue
            }
            // 横线：从框朝原文那一侧的角，横到原文朝框那一侧行盒缘的延长线上。
            val endX = if (right) {
                max(t.glyph.right, cornerAnchor.right)
            } else {
                min(t.glyph.left, cornerAnchor.left)
            }
            // 横线的高度走**可见缝的正中**（规则第 10 条「引线在行间穿行时尽量布置在两行中间」）：
            // 原文朝框那一侧的**字墨迹**缘 ↔ 框朝原文那一侧的边。
            // 旧口径直接贴框边（2026-12-23），横段就压在框的上 / 下边那条线上、与墨迹之间整截
            // 空着（真机「相邻批注左右留引线空间。」：墨迹下缘 444、框顶 453.2，横线落在 453.2）。
            // 中线落进框的纵向跨度里就是一条横线直接从框边出去；落在框外时横线与框脱开，
            // 补一截竖腿走上去、由 [finish] 把那一折收成弧（2026-12-24 用户定口：脱开部分用弧线连接）。
            val edgeX = if (right) bubble.left else bubble.right
            val bubbleEdge = if (below) bubble.top else bubble.bottom
            // 原文那一侧的缘按**字墨迹**量，不按 [cornerAnchor]：它是高亮底色（[NoteInk.rects]，
            // 整行行盒高），比字底低一截行距，中线被它往下拽（2026-12-24 用户：横段要走行间空白
            // 的正中）。而且横段与高亮在 x 上根本不重合（真机「相邻批注左右留引线空间。」：
            // 高亮 75..330、横段 330..430.8），量到的本就不是横段头上那一截——横段头上是这一行
            // 没被选中的正文，字底实测 441、底色下缘 444，旧横线落在 448.6、新落在 447.1。
            // 只量横段那一段正上方 / 正下方看得见的东西，口径同 [arrowGapMidYs]。
            val runLo = min(endX, edgeX)
            val runHi = max(endX, edgeX)
            fun overRun(r: Rect): Boolean = r.right > runLo && r.left < runHi
            val visibleInk = obstacles.asSequence()
                .filter { it.tol <= ARROW_GLYPH_TOL_PX + 1e-4f }
                .map { it.rect } + otherInk.asSequence() + inkRects.asSequence()
            val facingEdge = if (below) {
                visibleInk.filter { overRun(it) && it.bottom <= bubbleEdge + NOTE_GEOM_EPS }
                    .maxOfOrNull { it.bottom }
            } else {
                visibleInk.filter { overRun(it) && it.top >= bubbleEdge - NOTE_GEOM_EPS }
                    .minOfOrNull { it.top }
            }
            val facingInk = facingEdge ?: (if (below) cornerAnchor.bottom else cornerAnchor.top)
            val y = if (below) (facingInk + bubble.top) * 0.5f
            else (bubble.bottom + facingInk) * 0.5f
            val attached = y >= bubble.top - NOTE_GEOM_EPS && y <= bubble.bottom + NOTE_GEOM_EPS
            val n = if (attached) 2 else 3
            rawX[0] = edgeX
            rawY[0] = if (attached) y else bubbleEdge
            if (!attached) {
                rawX[1] = edgeX
                rawY[1] = y
            }
            rawX[n - 1] = endX
            rawY[n - 1] = y
            // 脱开那一截是竖腿（从框边走到中线），出口不按横边验、只验它真的朝框外走；
            // 入口仍按横边验（横段朝原文进）。attached 时整条就是横线，照旧走 [endpointsOutward]。
            val outward = if (attached) {
                endpointsOutward(rawX, rawY, n, exitEdge, entryEdge)
            } else {
                val stubOut = if (below) rawY[1] < rawY[0] - 0.01f else rawY[1] > rawY[0] + 0.01f
                val enters = when (entryEdge) {
                    ARROW_EDGE_LEFT -> rawX[n - 2] < rawX[n - 1] - 0.01f
                    ARROW_EDGE_RIGHT -> rawX[n - 2] > rawX[n - 1] + 0.01f
                    ARROW_EDGE_TOP -> rawY[n - 2] < rawY[n - 1] - 0.01f
                    ARROW_EDGE_BOTTOM -> rawY[n - 2] > rawY[n - 1] + 0.01f
                    else -> true
                }
                stubOut && enters
            }
            if (!outward) {
                trace?.add("shortGap: 端点不外向（n=$n y=$y），拒")
                continue
            }
            val route = measureArrowRoute(
                rawX, rawY, n, order++, t.index, bubble, drawnIndex, scan, hugDistance,
                side = arrowSide, own = t.own, shortTail = shortTail, lineBand = t.headBand,
            )
            if (route == null) {
                trace?.add("shortGap: 量路失败（n=$n y=$y），拒")
                continue
            }
            if (!route.clear || route.crosses > 0) {
                trace?.add("shortGap: 不通（clear=${route.clear} crosses=${route.crosses}），拒")
                continue
            }
            trace?.add("shortGap: 横线 y=$y attached=$attached endX=$endX 框边=$bubbleEdge")
            if (out == null || route.betterThan(out)) {
                out = if (attached) route else route.copy(shortGapCorner = true)
                shortGapTarget = t
            }
        }
        return out
    }

    /**
     * 「隔行 + 与原文横向完全错开」的批注：**横段贴着框边走，再竖着落到原文上**。
     *
     * 2026-12-09 用户定口（真机「就像」：批注在原文右上方隔了一行，「×轴要加权重…」）。
     * 这种几何下从框的侧边横出去要横穿大半行（侧边外侧就是相邻正文，根本出不去），
     * 从框底竖着下去又只能落在原文旁边那条字缝上——剩下的竖段只有十几像素，圆角一吃，
     * 箭头就成了 45° 的斜头，读者看到的是「没有垂着指向原文」。
     *
     * 改法：横段抬到**框与原文之间的那条行间空隙**里，按第 10 条走两行正中间，再走到本文一条
     * **字缝**的正上方竖着落下去（字缝要落在收角带里、且从框边到原文一路不碰字），末段有一整行高，
     * 箭头才是垂直的。出口仍守 §0.4 第 1 条（第一段垂直于它离开的那条框边）：横段落在框外时从
     * 框底 / 框顶竖直出去一小截再横；横段落在框的行距里（透明框）时只能从侧边横着出去。
     *
     * 只在这条路通畅、且不与已画引线交叉时才认（判据同 [ArrowPath.betterThan]）；
     * 画不出来返回 `null`，调用方照旧走四角走廊 / 竖着进。
     */
    fun interlineL(): ArrowPath? {
        if (lineBoxes.size < 3) return null
        var bestInBand: ArrowPath? = null
        var bestOutside: ArrowPath? = null
        val pad = max(bubbleEm * 0.5f, NOTE_GEOM_EPS)
        // 看得见的墨迹（口径同 [arrowGapMidYs]：逐字墨迹 + 划线带；划线带算这一行看得见的下缘，
        // 见 [visualRows]）。邻批注的字与选区本身也算——量不到行间缝时按它让开半个行距。
        val visibleInk = buildList {
            for (o in obstacles) {
                if (o.tol <= ARROW_GLYPH_TOL_PX + 1e-4f || o.band) add(o.rect)
            }
            addAll(otherInk)
            addAll(inkRects)
        }
        for (t in targets) {
            val edgeY = interlineLeaderY(bubble, t.box, lineBoxes, rowRect) ?: continue
            val above = bubble.bottom <= rowRect.top + NOTE_GEOM_EPS
            // 横段的横向范围：竖段只能落在目标行选区上（下面 [verticalGapCentres] 就在
            // 目标行选区跨度里找字缝），横段于是从选区那一头走到框朝原文那条边。
            // 只量这一段正上方 / 正下方看得见的东西——别处更靠下的字不该把横段拽过去
            // （口径同 [buildTargets] 的 upBottom / downTop）。
            // [interlineLeaderY] 已经保证框与目标行选区横向完全错开，两侧只会出现一边。
            val bubbleRightOf = bubble.left >= rowRect.right - NOTE_GEOM_EPS
            val runLo = if (bubbleRightOf) rowRect.left else bubble.right
            val runHi = if (bubbleRightOf) bubble.left else rowRect.right
            fun overRun(r: Rect): Boolean = r.right > runLo && r.left < runHi
            // 规则第 10 条：在行间穿行的横段走**两行正中间**（见 [arrowGapMidYs]）。
            // 框有底 / 边框时中线进不了框（那一截会被框盖住），贴框边是唯一放得下的位置；
            // 框是透明的，中线就算落在框底那一截行距里也看得见，按中线走。
            val gapMid = arrowGapMidYs(t.obstacles)
                .filter { abs(it - edgeY) <= lineH }
                .minByOrNull { abs(it - edgeY) }
            val nearY = when {
                // 量不到缝（横段那一截的上下不是紧挨着的两行）：横段不许贴着框边走——框边
                // 常常正压在上一行的字底上（真机 ch=373 id=6：框顶 522 正是上一行字底，
                // 横段与字之间一点空白都不留）。按看得见的墨迹让出半个行距，
                // 与「走行间中线」时离字的距离同一个数。
                gapMid == null ->
                    keepOffInk(edgeY, visibleInk.filter(::overRun), halfGap)
                !bubbleSolid -> gapMid
                above -> max(gapMid, edgeY)
                else -> min(gapMid, edgeY)
            }
            val yEntry = verticalEntryEdge(t.box, above = above, noTouch = t.noTouch)
            // 出口：§0.4 第 1 条——第一段必须垂直于它离开的那条框边。
            // 横段落在框外（框底以下 / 框顶以上）时从底边 / 顶边**竖着**出去一小截再横；落在框的
            // 行距里（透明框借的那一截）时从**侧边横着**出去。
            val toLeft = rowRect.center.x < bubble.center.x
            val sideX = if (toLeft) bubble.left else bubble.right
            // 沿底边 / 顶边量 0.5em 内缩（另一边是页边距 / 更远的字）。
            val exitX = if (toLeft) bubble.left + pad else bubble.right - pad
            val borderY = if (above) bubble.bottom else bubble.top
            // 透明框里中线就算落在框底（甚至只差不到半个像素）也看得见，按中线从侧边横出去；
            // 否则会被当成框外，走「框底边 + 零长度竖 stub」，起止 y 差不到 1px 反而破坏正交。
            val inPadding = if (above) {
                nearY < borderY - NOTE_GEOM_EPS ||
                    (!bubbleSolid && nearY <= borderY && nearY >= bubble.top - NOTE_GEOM_EPS)
            } else {
                nearY > borderY + NOTE_GEOM_EPS ||
                    (!bubbleSolid && nearY >= borderY && nearY <= bubble.bottom + NOTE_GEOM_EPS)
            }
            if (!inPadding && (exitX < bubble.left - NOTE_GEOM_EPS || exitX > bubble.right + NOTE_GEOM_EPS)) {
                continue
            }
            // 竖段只能落在选区上，且优先落在「离选区角 0.5em」那条带里（规则第 4 条）：
            // 带里找不到干净的字缝时才退到带外（选区里其它字缝——箭头指着选区边框的观感
            // 是用户在「尝试」那条里指出的问题）。
            val em = cornerRowEm(rowRect, t.glyph)
            val bandLo = rowRect.left + em * 0.5f
            val bandHi = rowRect.right - em * 0.5f
            val gaps = verticalGapCentres(rowRect.left, rowRect.right, nearY, yEntry, t.obstacleRects)
            val inBand = LinkedHashSet<Float>()
            inBand += clampInset(bandLo, bandHi, rowRect.center.x)
            inBand += gaps.filter { it >= bandLo && it <= bandHi }
            val outside = gaps.filter { (it < bandLo || it > bandHi) && it in rowRect.left..rowRect.right }
            // 规则第 4 条：收角带里有干净的字缝就用它，带外只当兜底——带外那一条虽然近一点，
            // 箭头就指到选区边上了（读者看到的是「引线在指边框」）。
            // 需要「先竖出去一小截」时才补那个折点：横段就在框边上时省掉它。
            val stub = !inPadding && abs(nearY - borderY) > NOTE_GEOM_EPS
            val startX = if (inPadding) sideX else exitX
            val startY = if (inPadding) nearY else borderY
            for ((i, x) in (inBand + outside).withIndex()) {
                val raw = if (!stub) {
                    rawX[0] = startX
                    rawY[0] = startY
                    rawX[1] = x
                    // stub 不到半个像素时省略竖段，横段必须和起点同高，不能留一丝斜线。
                    rawY[1] = startY
                    rawX[2] = x
                    rawY[2] = yEntry
                    3
                } else {
                    rawX[0] = startX
                    rawY[0] = startY
                    rawX[1] = startX
                    rawY[1] = nearY
                    rawX[2] = x
                    rawY[2] = nearY
                    rawX[3] = x
                    rawY[3] = yEntry
                    4
                }
                val m = simplifyInto(rawX, rawY, raw, ptsX, ptsY)
                if (m < 3) continue
                // 首段垂直于框边（横段在行距里是横着出、在框外是竖着出），末段竖着落进原文。
                if (!orthogonalShaped(ptsX, ptsY, m, exitHorizontal = inPadding || !stub, false)) continue
                val route = measureArrowRoute(
                    ptsX, ptsY, m, order++, t.index, bubble, drawnIndex, scan, hugDistance,
                    side = arrowSide, own = t.own, shortTail = shortTail, lineBand = t.headBand,
                ) ?: continue
                if (!route.clear || route.crosses > 0) continue
                if (i < inBand.size) {
                    if (route.betterThan(bestInBand)) bestInBand = route
                } else if (route.betterThan(bestOutside)) {
                    bestOutside = route
                }
            }
        }
        return bestInBand ?: bestOutside
    }

    /**
     * 四角走廊（规则第 2 条：**四角一律 L 形两段折线**）：从**框的侧边**横着出去，
     * 沿「错开的那一个字」让出来的空隙走到选区那一角的外侧，再竖着进字下 / 字上，
     * 箭头落在竖段末端。斜向的框本来就挨着那一行（近侧只留 2px），竖着直出只剩几像素；
     * 错开一个字就是为了腾出这条走廊。
     *
     * 落点先取**贴框边的改道点**（2026-12-17 口径：从框边往走廊里取、择优最短的干净点；
     * 整条选区都是文字，落点只要还在这一行的选区字上，不必横穿到选区角上，2026-11-01 用户定口），
     * 再退回收角带边缘「近哪头 → 另一头」（近端常常落在**框底下**——长批注的框伸到正文下面，
     * 近侧那一头就被自己盖住），最后才在收角带里扫字缝（那一竖扎进下一行的字里时）。
     * 只有整条带都被框盖住、一个字也扫不出干净 L 时才返回 null，让调用方退回通畅路径
     * （2026-10-28 真机：四角「很多个不是 L」）。
     */
    fun cornerRoute(preferSideY: Float? = null): ArrowPath? {
        var nearBest: ArrowPath? = null
        // 横段是「错开的那一个字」那段空隙：短到看不出来就不改道。
        val minCorridor = max(4f, bubbleEm * 0.2f)

        for (t in targets) {
            val below = bubble.top >= t.glyph.bottom - NOTE_GEOM_EPS
            // 框底沉进所注字的墨迹行（角位 2px 竖缝从行盒量、行盒顶与墨迹顶差那一点）不再跳过目标：
            // 横 stub 取框中点、竖段仍停得在线墨迹顶外，角位 L 照旧画得出来（规则第 2 条硬规定）；
            // 画不干净时下面的量测照旧拒，交兜底。
            val yEntry = verticalEntryEdge(t.box, above = !below, noTouch = t.noTouch)
            // 走廊离选区角 0.5em = 半个字。**取整行的高**（[cornerRowEm]）：一行里「l」和「使」
            // 高矮差一截，取目标字自己的高会让同样缩进的批注画出不同长度的横段（引线规则第 4 条）。
            // 区间与端点算法和 [cornerEntryX] 完全一致，两条路径画出的落点才会是同一个。
            val em = cornerRowEm(anchor, t.glyph)
            val insetLo = cornerAnchor.left + em * 0.5f
            val insetHi = cornerAnchor.right - em * 0.5f
            // 先指**离框更近的那一头**（§6.1）：目标字在选区右半就取末端，否则取开头。
            val nearEnd = t.glyph.center.x > cornerAnchor.center.x
            val near = clampInset(insetLo, insetHi, if (nearEnd) insetHi else insetLo)
            val far = clampInset(insetLo, insetHi, if (nearEnd) insetLo else insetHi)
            val gap = if (below) bubble.top - yEntry else yEntry - bubble.bottom

            // 竖段要够长：出口取**离正文最远**的位置（框底 / 框顶往里半个 em），
            // 再从那儿横出去、竖回来，竖段≈框高。这里是框内偏移，按**框**的 em 算
            // （[bubbleEm]），与选区的字高无关。
            val edgeInset = min(bubbleEm * 0.5f, bubble.height * 0.5f)
            val loY = bubble.top + edgeInset
            val hiY = bubble.bottom - edgeInset
            // 框顶 / 框底几乎贴着行盒时，半个 em 的内缩根本放不进去：出口会被推到框的另一头，
            // 正好落在下面那条批注的框 / 引线上（真机「不足以引发质的形变。」：近端三个出口全撞
            // 橙色「弹性形变」的框，于是横穿 505px 去指选区开头）。这时补一个**朝正文那一侧**
            // 的出口：竖段只留够画箭头的一小截，横段就能走在框与邻框之间的空档里。
            val nearEdgeY = if (below) {
                bubble.top + min(shortTail + 1f, bubble.height * 0.5f)
            } else {
                bubble.bottom - min(shortTail + 1f, bubble.height * 0.5f)
            }
            val tight = if (below) {
                bubble.top - yEntry < edgeInset && nearEdgeY > yEntry + NOTE_GEOM_EPS
            } else {
                yEntry - bubble.bottom < edgeInset && nearEdgeY < yEntry - NOTE_GEOM_EPS
            }
            val ys = if (preferSideY != null) {
                // 左右两侧出线一律先试指定的高度：单行标注取框中点，多行批注取离原文最近
                // 那一行文字的竖直中线（2026-12-11 用户定口）。
                floatArrayOf(preferSideY)
            } else {
                when {
                    below && tight -> floatArrayOf(nearEdgeY, hiY, bubble.center.y, loY)
                    below -> floatArrayOf(hiY, bubble.center.y, loY)
                    tight -> floatArrayOf(nearEdgeY, loY, bubble.center.y, hiY)
                    else -> floatArrayOf(loY, bubble.center.y, hiY)
                }
            }

            /**
             * 这根入口 x 上的全部竖段候选：出口取上面那几条 y，横出去、竖回来。
             * 这条 x 被框盖住（横段得穿自己的框）或走廊太窄时返回 null——那是**这根 x** 的问题，
             * 换一头 / 换个字缝还能画。
             */
            fun attemptsAt(xEntry: Float): ArrowPath? {
                // 出边按 §6.1：左下 / 左上从**右边**横出去，右下 / 右上从**左边**横出去——
                // 一律从朝正文那一侧离开框。入口落在框的另一侧（框横跨选区、选区的开头 /
                // 末尾缩在框背后）时，不从背面绕（真机「使用 val」：框明明摆在左上角，引线却
                // 从最左边拉过来，多横穿整个框），改由框外侧那个拐点进去（见下面的 turnGap）。
                val exitRight = side == NoteSide.BELOW_LEFT || side == NoteSide.ABOVE_LEFT
                if (exitRight) {
                    if (xEntry < bubble.right - NOTE_GEOM_EPS) return null
                } else {
                    if (xEntry > bubble.left + NOTE_GEOM_EPS) return null
                }
                val edgeX = if (exitRight) bubble.right else bubble.left
                if (abs(xEntry - edgeX) < minCorridor) return null
                var out: ArrowPath? = null
                val yMin = if (tight) min(min(loY, hiY), nearEdgeY) else min(loY, hiY)
                val yMax = if (tight) max(max(loY, hiY), nearEdgeY) else max(loY, hiY)
                for (y in ys) {
                    val y0 = clampInset(yMin, yMax, y)
                    rawX[0] = edgeX
                    rawY[0] = y0
                    rawX[1] = xEntry
                    rawY[1] = y0
                    rawX[2] = xEntry
                    rawY[2] = yEntry
                    val m = simplifyInto(rawX, rawY, 3, ptsX, ptsY)
                    if (m < 2 || !orthogonalShaped(ptsX, ptsY, m, true, false)) continue
                    val route = measureArrowRoute(
                        ptsX, ptsY, m, order++, t.index, bubble, drawnIndex, scan, hugDistance,
                        side = arrowSide, own = t.own, shortTail = shortTail, lineBand = t.headBand,
                    ) ?: continue
                    if (route.clear && route.betterThan(out)) out = route
                }
                return out
            }

            var bestOfTarget: ArrowPath? = null

            fun tryAt(x: Float) {
                val route = attemptsAt(x)
                if (route != null && route.betterThan(bestOfTarget)) bestOfTarget = route
            }

            // 改道点贴框边先取（2026-12-17 口径）：落点贴框边、落在这一行选区的字上，
            // 同缩进给同落点（2026-11-01 用户定口，真机「把握基本面」：横段横穿五个字，
            // 其实第一个字上方就有选区文字，落点只要还在这一行的选区字上，不必横穿到选区角）。
            // 透明框的 1rem 走廊只到框边前 0.65em（扣掉内边距），固定半个字会越过走廊边界、
            // 撞上前一行末字（2026-12-16 真机「晨曦」：引线被迫改从背面绕），所以从框边
            // 往走廊里依次取几个点、择优最干净的短点；收角带边缘（near / far）随后兜底再试。
            val turnGap = max(bubbleEm * 0.5f, minCorridor)
            // 改道落点要落在这一行的字上：按**整行墨迹**量（含目标字自己）。[ArrowTarget.own]
            // 剔除了目标字（它供「穿字」量测用），缘正好落在目标字前一步（末字墨迹 280~300、
            // own.right 只有 280），会把该落在目标字身上的改道点整个夹掉。
            val rowInk = rectUnion(listOf(t.own, t.glyph))
            val rowLo = max(insetLo, rowInk.left + minCorridor)
            val rowHi = min(insetHi, rowInk.right - minCorridor)
            if (rowLo <= rowHi) {
                val exitRight = side == NoteSide.BELOW_LEFT || side == NoteSide.ABOVE_LEFT
                val edgeX = if (exitRight) bubble.right else bubble.left
                val dir = if (exitRight) 1f else -1f
                val offsets = floatArrayOf(
                    minCorridor + 1f,
                    turnGap * 0.5f,
                    turnGap,
                )
                for (gap in offsets) {
                    val x = edgeX + dir * gap
                    if (x < rowLo - 0.01f || x > rowHi + 0.01f) continue
                    // 和近端 / 另一头本来就在同一个位置时，交给那两个标准落点，
                    // 免得同样的缩进因为框宽不同多偏出几像素。
                    if (abs(x - near) < minCorridor || abs(x - far) < minCorridor) continue
                    tryAt(x)
                }
            }
            tryAt(near)
            // 近端**画不成 L**（那一头落在框底下 / 走廊太窄）时，改指另一头——与缝宽无关：
            // 真机上常见的正是「长批注的框伸到正文底下，近端被自己盖住」，而框离正文并不近，
            // 旧判据（缝 < 8px 才换头）于是根本不试另一头，四角就没了 L（2026-10-28 真机）。
            // 缝很窄时两头都试，挑更好的那条；缝宽够、近端又走得通时不动：横穿整个选区指另一头只会更长。
            if (bestOfTarget == null || gap < 8f) tryAt(far)
            // 两头都画不出**干净**的 L 时（那一竖扎进下一行的字里），在收角带里再扫几个点：
            // 规则第 2 条是硬规定，宁可把落点挪到选区中段的字缝上，也不把四角退成一条直线。
            if (bestOfTarget == null) {
                for (i in 1..ARROW_CORNER_SWEEP) {
                    val f = i.toFloat() / (ARROW_CORNER_SWEEP + 1)
                    tryAt(insetLo + (insetHi - insetLo) * f)
                }
            }
            if (bestOfTarget != null && bestOfTarget.betterThan(nearBest)) nearBest = bestOfTarget
        }
        return nearBest
    }

    /**
     * 末折被省掉后，剩下的横段离框边远一点（2026-10-31 用户定口）。
     *
     * 横段是从「本来要往下扎的那一点」拐出来的，往往只差 1px 贴着框底走：从框底出线、
     * 立刻与框底平行地横过去，看上去像框底下多了一条影子（真机「函数体」）。改成
     * **先往下（上）走一小段再转**——从框底的左下角下来一点再横过去，两段都是清楚的。
     *
     * 出线口一并挪到横段要去的那个角上：它本来落在离角半个字的位置（规则第 4 条），横段就得
     * 先在框底下平行着抹这半个字，白留一截「影子」。挪到角上以后横段一出来就出了框的范围。
     *
     * 走多远：这段空白的一半，最多 0.4em；离**字墨迹** 2px 打住（这段横线不再竖着扎进行框，
     * 走在行框上方的字距留白里，见规则第 9 条口径）。这一段横线要是会碰到字 / 别的框 /
     * 图形 / 划线，就保持原样——宁可贴边，也不能为了好看压住别的墨。
     */
    fun legOffBubble(path: ArrowPath): ArrowPath {
        if (path.points.size < 2) return path
        val end = path.points[path.points.size - 1]
        val prev = path.points[path.points.size - 2]
        // 只处理「先竖后横」：横段已经和起点同高，说明本来就从框的侧边横出去，没问题。
        if (abs(end.y - prev.y) >= 0.01f) return path
        val exit = path.points.first()
        val down = end.y > exit.y
        if (abs(end.y - exit.y) < 0.01f) return path
        // 往这边还有多少空地（以**行进方向那一侧最近的可见墨迹**为界，留 2px）。约束墨迹
        // 不能只认目标墨迹：同行侧出线（目标墨迹与框同一水平线、横段贴在框底 / 框顶边外）
        // 时按目标墨迹量会把界算到错误一侧、room 成负数，整条角+stub 规则被跳过
        // （真机「尝试」：横段贴着框底下边框往左抹）。
        val spanLo = min(exit.x, end.x)
        val spanHi = max(exit.x, end.x)
        fun inSpan(r: Rect): Boolean = r.right > spanLo && r.left < spanHi
        val floor = if (down) {
            val hugTop = if (hugInk.top > exit.y) hugInk.top else Float.MAX_VALUE
            val below = glyphs.filter { inSpan(it) && it.top > exit.y }.minOfOrNull { it.top }
            min(hugTop, below ?: Float.MAX_VALUE) - ARROW_NO_TOUCH_GAP_PX
        } else {
            val hugBottom = if (hugInk.bottom < exit.y) hugInk.bottom else -Float.MAX_VALUE
            val above = glyphs.filter { inSpan(it) && it.bottom < exit.y }.maxOfOrNull { it.bottom }
            max(hugBottom, above ?: -Float.MAX_VALUE) + ARROW_NO_TOUCH_GAP_PX
        }
        val room = if (down) floor - exit.y else exit.y - floor
        val stub = min(room * 0.5f, bubbleEm * 0.4f)
        if (room < 8f || stub < 4f) return path
        // 已经离框边够远了就不要再挪。
        if (abs(end.y - exit.y) >= room * 0.5f) return path
        val y = if (down) exit.y + stub else exit.y - stub
        val out = path.points.toMutableList()
        for (i in 1 until out.size) {
            if (abs(out[i].y - end.y) < 0.01f) out[i] = Offset(out[i].x, y)
        }
        // 出线口本来落在框那条边**从角往里半个字**的位置（规则第 4 条），于是横段要先在框底下
        // 平行着抹这半个字才走得干净——正是用户说的「从下面出线，又是平行出线」。
        // 横段往哪头走，就把出线口挪到那一头的角上：从角上下（上）来一点再横过去。
        // 框角是 3dp 圆角，留在离角 [keep] 处，不真的落在弧上。
        val onEdge = if (down) abs(exit.y - bubble.bottom) <= 1f else abs(exit.y - bubble.top) <= 1f
        val leftward = end.x < exit.x
        if (onEdge) {
            val corner = if (leftward) bubble.left else bubble.right
            val keep = min(bubbleEm * 0.2f, bubble.height * 0.4f)
            val nx = corner + if (leftward) keep else -keep
            if (if (leftward) nx < exit.x - 0.5f else nx > exit.x + 0.5f) {
                out[0] = Offset(nx, exit.y)
                for (i in 1 until out.size) {
                    if (abs(out[i].x - exit.x) < 0.5f && abs(out[i].y - y) < 0.01f) {
                        out[i] = Offset(nx, out[i].y)
                    }
                }
            }
        }
        // 挪完以后这一段横线还得是干净的：碰字 / 别的框 / 图形就整体保持原样
        // （宁可贴边，也不能为了好看压住别的墨；划线可以穿，不在此列）。
        val x0 = min(end.x, out[out.size - 2].x)
        val x1 = max(end.x, out[out.size - 2].x)
        fun blocked(r: Rect): Boolean =
            r.right > x0 && r.left < x1 && r.top <= y + 1f && r.bottom >= y - 1f
        if (glyphs.any(::blocked) || solids.any(::blocked) || otherBubbles.any(::blocked)) return path
        return path.copy(points = out)
    }

    /**
     * 收尾：四角先按走廊构造 L 形（规则第 2 条），再按第 11 条处理画不下箭头的末折。
     *
     * **末折圆弧沿用已有的「竖—横—竖」画法**（[roundedFromElbow]，2026-12-08 用户定口）：
     * 两截竖线都短时本来就会收成「圆弧—直线—圆弧」，末折的弧一直吃到落点、末端切线转斜，
     * 箭头顺着它斜指原文；不再另造一种只圆末折的弧。圆弧碰到字 / 框 / 别的引线时，才退回
     * 「省掉末折」的兜底（箭头落在倒数第二段末端，横段收窄到选区边框外）。
     *
     * 顺序仍然是先定线型再处理末折：`cornerRoute()` 先按走廊挑出 L，再把末折换成圆弧。
     */
    fun finish(path: ArrowPath, target: ArrowTarget?): NoteArrow {
        trace?.add(
            "finish form=${path.form} bends=${path.bends} clear=${path.clear}" +
                " crosses=${path.crosses} drawable=${path.drawable}" +
                " marginLeg=${path.marginLeg} target=${target?.index}",
        )
        // 四角 L 不再无条件强制：框被推远（与选区之间隔了一行）且横向罩住选区时，
        // 一条竖直直线本来就更短、也照样指到字上（2026-11-01 用户定口，真机「函数」）。
        // 斜向近侧只留 2px 的那种竖段画不下箭头，仍旧走 L。
        val straightDown = path.points.size == 2 &&
            abs(path.points[0].x - path.points[1].x) < 0.5f &&
            abs(path.points[0].y - path.points[1].y) >= bubbleEm
        // 「页边距里的 L」（行首 / 行末例外）不能被四角走廊换掉：它就是为了避开
        // cornerRoute 那条「从字缝里竖下去」的落点才生成的（见 [marginLegRoute]）。
        val chosen = if (path.clear && cornerFamily && !straightDown && !path.marginLeg) {
            cornerRoute(preferSideY) ?: path
        } else {
            path
        }
        val isSideArrow = arrowSide == NoteSide.RIGHT || arrowSide == NoteSide.LEFT
        val pureSingleLineSide = isSideArrow && singleRowSelection && noteLines == 1
        // 其他短腿折线（竖—横—竖等）把短腿那一折换成顺滑圆弧，连接直线段并弯向目标。
        // 末腿太短（<5px）不收弧的门槛只给**角位与左右纯侧的单行批注**（2026-12-18 用户
        // 定口，真机「就像」「变化呢？」）：弧看不见、箭头中轴被小钩拉斜或落回横段，
        // 「箭头与横线对不齐」；这种末腿交给下面的省末折。其余摆法保持 12-12 同行竖横竖
        // 的标准画法（hairline 腿照旧收弧、竖着落进收角带）。
        if (target != null && chosen.clear) {
            val minTail = if (cornerFamily || pureSingleLineSide) ARROW_TAIL_LEG_MIN_PX else 1f
            roundedFromElbow(chosen.points, bubbleEm, target, bubble, drawnIndex, scan, order, minTail)
                ?.let { return it }
        }
        // 正上 / 正下保留竖着收尾的末折：省掉它，线就横着戳在字边上了（2026-12-07 用户定口）。
        // 左右两侧**单行**批注不再一律保末折（2026-12-18 用户定口，推翻 12-07 的后半句）：
        // 行距紧时末折只剩两三个像素，箭头被夹到 1px 等于没有、还跟横线垂直——「箭头与横线
        // 对不齐」（真机「尝试」：noteLines=1、singleRow、RIGHT，末折 2px）。这种末折画不下
        // 箭头、弧又因首腿太短画不了（roundedFromElbow 要 legA≥1px）时，省掉末折，横箭头停
        // 选区框外 2px、与横段同向。
        // **多行批注或跨行选区不适用**：那些引线靠末折竖着落进目标行 / 走廊，省掉末折后横段
        // 会被 stopOutsideInk 拉回选区并集边框，指错行（违反规则第 6 条「指选区末尾」；单测
        // 「multi line note falls back to the first line」就是这么回归的）。末折够长时
        // withoutUndrawableTail 本来就不动，照旧竖着进。
        // 角位与正上 / 正下之外，只有「单行选区 + 单行批注」的左右侧才省末折；多行 / 跨行
        // 与角位照旧保末折（角位本来就保不住，这里 false 与 12-07 之前一致）。
        // 末折短到画不下箭头时先试一折 L 收成弧（规则第 11 条）：弧画得干净就保留竖段；
        // 弧压到字 / 框时才退回下面的省末折（省完剩横段）。先试再省，否则 13px 左右的
        // 竖段会被无条件省掉、竖段本可收成弧的机会丢失。
        run {
            val aim0 = rectUnion(if (targetInk.isEmpty()) inkRects else targetInk)
            val row0 = target?.box ?: lineBoxes.firstOrNull {
                it.top <= aim0.center.y && it.bottom >= aim0.center.y
            } ?: aim0
            val between0 = if (row0.center.y >= bubble.center.y) {
                val lo = bubble.bottom
                val hi = row0.top
                if (hi <= lo) 0 else lineBoxes.count {
                    it.center.y > lo + NOTE_GEOM_EPS && it.center.y < hi - NOTE_GEOM_EPS
                }
            } else {
                val lo = row0.bottom
                val hi = bubble.top
                if (hi <= lo) 0 else lineBoxes.count {
                    it.center.y > lo + NOTE_GEOM_EPS && it.center.y < hi - NOTE_GEOM_EPS
                }
            }
            val tailLen0 = if (chosen.points.size == 3) {
                val p = chosen.points[chosen.points.size - 2]
                val q = chosen.points[chosen.points.size - 1]
                sqrt((q.x - p.x) * (q.x - p.x) + (q.y - p.y) * (q.y - p.y))
            } else {
                0f
            }
            if (cornerFamily && chosen.clear && chosen.points.size == 3 && between0 == 0 &&
                tailLen0 >= ARROW_TAIL_LEG_MIN_PX && bubble.height >= shortTail
            ) {
                arrowArcFromElbow(
                    chosen.points,
                    bubbleEm,
                    target?.index ?: EMPTY_ARROW_OBSTACLE_INDEX,
                    drawnIndex,
                    allowShort = true,
                )?.let { return it }
            }
        }
        val keepTail = verticalArrow || (isSideArrow && !pureSingleLineSide)
        val trimmed = if (keepTail) chosen else chosen.withoutUndrawableTail(lineH)
        val tailTrimmed = trimmed.points.size < chosen.points.size
        // 影子形状（真机「尝试」）：竖 stub 离框边只有一两像素、横段贴着同一条边框平行抹
        // 过去——末折没被省、但「框底下多一条影子」同样成立，也走角+stub（2026-12-18
        // 用户定口：出线口挪到横段去向那一头的角上、先下（上）走一段再横走）。
        val shadowStub = trimmed.points.size >= 3 &&
            abs(trimmed.points[0].x - trimmed.points[1].x) < 0.01f &&
            abs(trimmed.points[0].y - trimmed.points[1].y) <= 2f &&
            abs(trimmed.points[2].y - trimmed.points[1].y) < 0.01f &&
            abs(trimmed.points[2].y - trimmed.points[0].y) <= 2f &&
            (abs(trimmed.points[0].y - bubble.bottom) <= 1f || abs(trimmed.points[0].y - bubble.top) <= 1f)
        // 横段先离框边远一点（不然就是贴着框底 / 框顶边框的一条平行影子），再只走到最近
        // 那条选区边框外（箭头叠在选区底色上就看不见了）。
        val clipped = if (tailTrimmed || shadowStub) {
            legOffBubble(trimmed).stopOutsideInk(anchor, ARROW_NO_TOUCH_GAP_PX)
        } else {
            trimmed
        }
        // 一折的 L 型引线**一律**收成起点到终点的单段弧线（2026-12-09 用户定口：所有 L 型
        // 引线都直接画弧，不分长短、不分哪一侧）：两端点不动，两端的切线分别顺着原来的两条腿，
        // 中间不再有直角。弧压到字 / 框 / 别的引线时，才退回原来的直角折线。
        //
        // **隔行的 L 不画弧**（2026-12-09 用户补充）：框与要指的那一行之间还隔着别的正文行
        // （批注得从别的行中间穿过去）时，单根弧从那些行上扫过去，读者看不出它要穿到哪儿；
        // 这时保留直角折线——先沿着行间空白横着让开，再竖直落到目标行。相邻（框就贴在那一行
        // 的上 / 下 / 左 / 右，中间没有别的行）才按上面的口径把 L 收成弧。
        // 角部 L 走的是 `finish(corner, null)`，没有 [ArrowTarget]：这时按「要指那一行的墨迹」
        // 反找它的行盒，判定同样成立。
        val aim = rectUnion(if (targetInk.isEmpty()) inkRects else targetInk)
        val targetRow = target?.box ?: lineBoxes.firstOrNull {
            it.top <= aim.center.y && it.bottom >= aim.center.y
        } ?: aim
        // 按「框与目标行之间还夹着几行」数：框边本身可能压在那一行的行盒上
        // （真机「就像」：框底 1363 落在第二行 1354..1423 里，按框边直接数会漏掉这一行，
        //  于是隔行的 L 被当成相邻的 L、收成一根从半空斜扫过去的弧）。
        val rowsBetween = if (targetRow.center.y >= bubble.center.y) {
            val lo = bubble.bottom
            val hi = targetRow.top
            if (hi <= lo) 0 else lineBoxes.count {
                it.center.y > lo + NOTE_GEOM_EPS && it.center.y < hi - NOTE_GEOM_EPS
            }
        } else {
            val lo = targetRow.bottom
            val hi = bubble.top
            if (hi <= lo) 0 else lineBoxes.count {
                it.center.y > lo + NOTE_GEOM_EPS && it.center.y < hi - NOTE_GEOM_EPS
            }
        }
        // 短空档横线脱开框的那一折保留成圆角（2026-12-24 用户：弧线太长了）：整条扫成一根
        // 长弧会从半空斜掠过，读者看不出横段走在缝里；只把框角那一折收圆，横段保持水平。
        if (chosen.shortGapCorner && clipped.points.size == 3) {
            val stub = abs(clipped.points[1].y - clipped.points[0].y)
            val r = min(stub, bubbleEm * 0.25f) * 0.5f
            if (r > NOTE_GEOM_EPS) return NoteArrow.Rounded(clipped.points, listOf(0f, r, 0f))
        }
        if (chosen.clear && clipped.points.size == 3 && rowsBetween == 0) {
            arrowArcFromElbow(
                clipped.points,
                bubbleEm,
                target?.index ?: EMPTY_ARROW_OBSTACLE_INDEX,
                drawnIndex,
                allowShort = true,
            )?.let { return it }
        }
        return clipped.toNoteArrow()
    }

    // 已经拿到**无条件最优**的引线（一条直线、且不交叉）就不必再试别的端点组合了。
    // 折线形状（哪怕只是一折的 L）不能停：后面的「入口」还可能凑出更短的一条直线。
    // 早停正是「正右批注明明没阻挡却被折成三段」「左右两侧永远走不成下横上」的直接原因
    // （2026-10-25 用户第 7 / 8 条）：入口是先横后竖地枚举的，横着进的那一组先找到能通的
    // 折线就返回，竖着进的那一组根本轮不到。
    fun optimal(): Boolean = best?.let {
        // 末折短到按第 11 条被省掉时 `bends` 也是 0，但模板里仍有一折（箭头落在倒数第二段
        // 末端、够不到目标行）。这时不能当成「一条直线的首选」提前收手：同入口后面更短的
        // 「先横后竖」还该参与择优（真机：框底贴目标行顶时，先枚举的远端落点一路横穿全行）。
        it.clear && it.bends == 0 && it.rawBends == 0 && it.drawable && (it.crosses == 0 || !anyDrawn)
    } == true

    // 按布点方向摆放的批注：两端都不再固定在中心点，出口可以沿框边挪、入口可以沿字边挪，
    // 先找「一条直线走得通」的那一对（2026-10-24 用户定口：最短优先）。
    val belowFamily = verticalArrow
    val sideAware = arrowSide != null && arrowSide != NoteSide.OTHER && !belowFamily

    trace?.add(
        "in relation=$relation arrowSide=$arrowSide belowFamily=$belowFamily" +
            " sideAware=$sideAware corner=$cornerFamily marginSide=$marginSide" +
            " targets=${targets.size} noteLines=$noteLines singleRow=$singleRowSelection",
    )

    /**
     * 正上 / 正下竖缝短到画不下箭头时的折线（规则第 11 条，2026-11-23 用户定口「of」）。
     *
     * 框沿与行盒之间只剩两三个像素时，竖着进的末段短到画不出箭头；这时只画**先横后竖**：
     * 从框的**侧边**横出去，再竖着落到行盒边 / 字墨迹边，**箭头朝下（朝上）**。整条线都在
     * 框外，框边一点不碰——框横向错开在一边时走这条。
     *
     * 竖段必须落在框的横向范围**之外**：落在框的正上方 / 正下方时横段就要从框身上横穿过去，
     * 画出来是一条压在框里的红线（2026-12-08 真机「不足以引发质的形变。」）。
     * 框横跨选区、两侧都没有走廊时这里返回 `null`，调用方按竖着进枚举（竖段短就按末段缩箭头）。
     *
     * 页边距那一侧例外（2026-11-23 用户定口，第 13 条）：选区贴行首 / 行末、框贴在页边那一列时，
     * 从框底（顶）顺着页边空白竖下去、竖起一段再横着停在端字行盒朝页边那一侧的边框上
     * （2026-12-22 起横段不侵进行盒）——那一侧是一整条长空白，竖段才立得住；
     * 正文里同样形状的「先竖后横」一律不画（会横着戳在字侧面上）。
     *
     * 两端都量一遍，按「通畅 → 更短」择优（规则第 1 / 6 / 8 条）。
     * 都画不成就返回 `null`，调用方照旧按「竖着进」枚举。
     */
    fun shortGapL(): ArrowPath? {
        if (shortTail <= 0f) return null
        val first = targets.firstOrNull() ?: return null
        val below = arrowSide == NoteSide.BELOW
        val above = !below
        val boxEdge = verticalEntryEdge(first.box, above = above, noTouch = first.noTouch)
        val gap = if (below) bubble.top - boxEdge else boxEdge - bubble.bottom
        if (gap >= shortTail) return null
        val reach = max(shortTail, bubbleEm * 0.5f)
        val pad = max(bubbleEm * 0.5f, NOTE_GEOM_EPS)
        val bandLo = bubble.left + pad
        val bandHi = bubble.right - pad
        // 横段离开框的那条边上的纵向落点：离框角至少 0.5em（规则第 4 条）。
        val sideY = clampInset(bubble.top + pad, bubble.bottom - pad, bubble.center.y)
        val midY = clampInset(anchor.top, anchor.bottom, anchor.center.y)
        val facingY = if (below) bubble.top else bubble.bottom
        var out: ArrowPath? = null
        fun attempt(g: Rect) {
            val m = simplifyInto(rawX, rawY, 3, ptsX, ptsY)
            if (m < 3) return
            // 指到哪个字，就从它的边上进：它自己不算「穿字」（整行字高不齐时同理）。
            val own = rectUnion(inkRects.filter { it != g }.ifEmpty { listOf(g) })
            val route = measureArrowRoute(
                ptsX, ptsY, m, order++, first.index, bubble, drawnIndex, scan, hugDistance,
                side = arrowSide, own = own, shortTail = shortTail, lineBand = first.headBand,
            ) ?: return
            // 高亮标注的引线不得画进选区内部（规则第 9 条）：不通畅的候选一概不用。
            if (!route.clear || route.crosses > 0) return
            if (route.betterThan(out)) out = route
        }
        /**
         * 页边那条空白是否真的空着（见下）：竖段纵向范围内，横向 1/4 字以内不许有别的墨。
         * 项目符号、图标、邻框都算——竖段贴着它们走，读者看到的就是「挤在字边上」。
         */
        fun marginCorridorClear(x: Float, y0: Float, y1: Float): Boolean {
            val lo = min(y0, y1)
            val hi = max(y0, y1)
            val clear = max(bubbleEm * ARROW_SOLID_CLEAR_EM, NOTE_GEOM_EPS)
            return obstacles.none { o ->
                if (o.band) return@none false
                val r = o.rect
                r.bottom > lo - NOTE_GEOM_EPS && r.top < hi + NOTE_GEOM_EPS &&
                    x > r.left - clear && x < r.right + clear
            }
        }
        // ① 优先档（2026-11-24 用户两次定口，真机「使用 val」）：框的**右边**压在选区右端的
        //    近旁（一个字以内）时，从框的右边横出去、在选区右端外侧竖着下来——先横后竖，
        //    箭头朝下。框的右边越过选区右端（真机「内 {}」，框伸进右侧页边）或离得太远时
        //    （横段会长得像横穿整行）这一档不成立，交给下面的页边距 L。
        /**
         * 选区这一端后面是不是**紧接着还有正文**（同一行、贴着这一端）。
         *
         * 是的话，竖段落在端字外侧就正好是正文里的一条缝：箭头指在选区的边框上，
         * 读者看不到它指向哪个字（真机「多小？」：箭头贴在小幅度右边界上，像指着高亮框）。
         * 不是（选区就在行末 / 行首）时外侧本来就是行外空白，落在那里反而干净。
         */
        fun textContinuesPast(g: Rect, sign: Int): Boolean = glyphs.any { o ->
            o.top < g.bottom - NOTE_GEOM_EPS && o.bottom > g.top + NOTE_GEOM_EPS &&
                if (sign > 0) {
                    o.left >= g.right - NOTE_GEOM_EPS && o.left < g.right + max(g.height, o.height)
                } else {
                    o.right <= g.left + NOTE_GEOM_EPS && o.right > g.left - max(g.height, o.height)
                }
        }
        /**
         * 端字的**横向字心**：箭头落在这个字身上。
         *
         * 不按「离角半个 em」内缩——[bubbleEm] 是行高，半个行高比一个汉字的字身还宽，
         * 收进来的点会越过这个字、贴在它的左沿上（真机「多小？」：「度」字宽 40px，
         * 半个行高 56px，落点又回到了字的边上）。字心既落在字身上，离选区边框也够远。
         */
        fun tipInside(g: Rect): Float = clampInset(
            g.left + NOTE_GEOM_EPS, g.right - NOTE_GEOM_EPS, g.center.x,
        )
        val rightGap = anchor.right - bubble.right
        val lastG = inkRects.maxByOrNull { it.right }
        if (rightGap >= shortTail && rightGap <= max(reach, bubbleEm) &&
            abs(boxEdge - sideY) >= shortTail && lastG != null
        ) {
            val tipX = if (textContinuesPast(lastG, 1)) tipInside(lastG) else anchor.right
            // 竖段要在框的右侧之外，否则横段从框身上横穿过去。
            if (tipX > bubble.right + NOTE_GEOM_EPS) {
                rawX[0] = bubble.right
                rawY[0] = sideY
                rawX[1] = tipX
                rawY[1] = sideY
                rawX[2] = tipX
                rawY[2] = boxEdge
                attempt(lastG)
            }
        }
        out?.let { return it }
        // ② 其余：两端各试一次。不贴页边距时两侧都试「先横后竖」；「先竖后横」只是后备，
        // 且只走页边那一侧（行首 / 行末例外）：那一侧是一条长空白，竖段放在那里才整段落在
        // 选区之外。另一侧是正文里的字缝，从那儿竖下去竖段就夹在两个字中间（真机「内 {}」：
        // 选区在行末，竖段却画进「内」与「{}」中间），这一档一律不试。
        val marginOnly = marginSide != 0
        for (sign in if (marginOnly) intArrayOf(marginSide) else intArrayOf(1, -1)) {
            val g = if (sign > 0) inkRects.maxByOrNull { it.right } else inkRects.minByOrNull { it.left }
            g ?: continue
            // 页边那一侧（先竖后横的页边距 L）落点取端字所在**行盒**朝页边那一侧的边框
            // （2026-12-22 用户定口，真机「不足以引发质的形变。」）：取选区墨迹缘的话，横段加
            // 箭头整截侵入了原文行盒——高亮底色铺满整行，「。」后面挂的半格也在行盒里；取行盒
            // 边则横段整截在盒外、整条 L 右移那半格，箭头停在盒边上指着行末。非页边侧的
            // 「先横后竖」仍指选区缘，不变。
            val face = if (marginOnly) {
                if (sign > 0) boxOf(g).right else boxOf(g).left
            } else {
                if (sign > 0) anchor.right else anchor.left
            }
            // 先横后竖：从框的侧边横出去，竖着落到行盒边（框横向错开在一边时的首选）。
            if (!marginOnly) {
                val exitX = if (sign > 0) bubble.right else bubble.left
                // 端字后面还有正文时，竖段落到这个字的字心上，
                // 不去指选区的边框（见 [textContinuesPast]）。
                val tipX = if (textContinuesPast(g, sign)) tipInside(g) else face
                val outside = if (sign > 0) {
                    tipX > bubble.right + NOTE_GEOM_EPS
                } else {
                    tipX < bubble.left - NOTE_GEOM_EPS
                }
                // 横段不超过一个 em：更远的「端点」属于别的字，从框那头横过去就是横穿半行正文。
                val near = abs(tipX - exitX) <= max(reach, bubbleEm)
                if (outside && near && abs(exitX - face) >= shortTail && abs(boxEdge - sideY) >= shortTail) {
                    rawX[0] = exitX
                    rawY[0] = sideY
                    rawX[1] = tipX
                    rawY[1] = sideY
                    rawX[2] = tipX
                    rawY[2] = boxEdge
                    attempt(g)
                }
            }
            // 正文里不画「先竖后横」（横段会扎进字侧面）；只有「页边距里的 L」这道例外继续往下走。
            if (!marginOnly) continue
            // 先竖后横：竖段在选区外侧的空白里竖过字高，再横着停在端字的行盒朝页边那一侧
            // 的边框上（横段与箭头整截在行盒外，见上面 face 的口径）。
            // 竖段要落在框边 0.5em 内缩带里，否则「从框底下竖下去」这一笔画不出来。
            // 贴页边距时按布点伸出去的那一截夹进来（伸出的宽度就是这个走廊宽），
            // 并且横段得画得下箭头——第 11 条的另一半：末折要看得见。
            val legX = if (marginOnly) clampInset(bandLo, bandHi, face + sign * reach) else face + sign * reach
            if (legX < bandLo - NOTE_GEOM_EPS || legX > bandHi + NOTE_GEOM_EPS) continue
            if (marginOnly && abs(face - legX) < shortTail) continue
            // 页边那条空白得真是**一条走廊**：竖段两侧 1/4 字内不许有别的东西（项目符号、
            // 图标、邻框）——挤在项目符号与首字之间那条十几像素的缝里，读者看到的就是
            // 「引线画进了正文」（真机「使用 val」：列表项的行首，左边页边是项目符号不是空白）。
            if (marginOnly && !marginCorridorClear(legX, facingY, midY)) continue
            rawX[0] = legX
            rawY[0] = facingY
            rawX[1] = legX
            rawY[1] = midY
            rawX[2] = face
            rawY[2] = midY
            attempt(g)
        }
        // ③ 框与选区横向错开、端字却够不着时，竖段指向**紧挨框边的那一个字**
        //    （2026-12-08 用户定口，真机「不足以引发质的形变。」）：框脚边的缝只有两三个像素，
        //    选区两端的字可能在两百像素外，①② 都因「横段超过一个 em」不成立；可框边内侧
        //    就有自己的字。从框边横出去、在**框的横向范围之外**竖直落到行盒边，
        //    横段 ≤ 一个 em，箭头既落在字身上，又仍停在行盒边框（规则第 9 条）。
        if (!marginOnly && abs(boxEdge - sideY) >= shortTail) {
            val own = inkRects.flatMap { sel -> glyphs.filter { it.overlaps(sel) } }
            for (sign in intArrayOf(1, -1)) {
                val exitX = if (sign > 0) bubble.right else bubble.left
                val g = own
                    .filter {
                        if (sign > 0) it.left >= bubble.right - NOTE_GEOM_EPS
                        else it.right <= bubble.left + NOTE_GEOM_EPS
                    }
                    .minByOrNull { abs(tipInside(it) - exitX) }
                    ?: continue
                val tipX = tipInside(g)
                val outside = if (sign > 0) tipX > bubble.right + NOTE_GEOM_EPS
                else tipX < bubble.left - NOTE_GEOM_EPS
                // 横段不超过一个 em（same 尺子 as ①②），否则就是横穿半行正文。
                if (!outside || abs(tipX - exitX) > max(reach, bubbleEm)) continue
                rawX[0] = exitX
                rawY[0] = sideY
                rawX[1] = tipX
                rawY[1] = sideY
                rawX[2] = tipX
                rawY[2] = boxEdge
                attempt(g)
            }
        }
        return out
    }

    /** 按「允不允许突破 0.5em」把端点组合枚举一遍；拿到无条件最优的直线就当场收尾。 */
    fun enumerate(breakoutAllowed: Boolean): NoteArrow? {
        if (belowFamily) {
            // 竖起 / 竖下**一律竖着收尾**（2026-12-07 用户两次定口）：竖缝短到画不下箭头时
            // 也照画、箭头按末段缩；竖缝短、但框与原文横向错开时只画「先横后竖」的 L
            // （横段走框外那条走廊，末段竖着扎进字）。**正文里的「先竖后横」一概不画**——
            // 真机「不足以引发质的形变。」那条就是这样绕过原文、横着戳在字的右边，读者看不出
            // 它在指这一段（2026-12-08 用户指出）。
            shortGapL()?.let { return finish(it, null) }
            // 正下 / 正上：竖着进出，横向优先落在「框与选区的重叠段」里（规则第 1 条）。
            val below = arrowSide == NoteSide.BELOW
            // ④ 快路径（2026-12-12 用户定口）：框与目标行之间**没有别的行**时，在
            // 「框 ∩ 原文横向重叠段」里取一个点（与框中心对齐、离角 0.5em——与下面入口
            // 生成的第一候选同源）直接构造一条竖直直线，量一次；通畅就当场收尾，
            // 被挡就清空痕迹落回下面的枚举（跨行 / 被挡的情形本来就要算）。
            for (t in targets) {
                if (rowsBetweenLineBoxes(t.box) > 0) continue
                val overlap = overlapBand(
                    bubble.left, bubble.right, hugInk.left, hugInk.right,
                    max(t.glyph.height * 0.5f, 0.5f),
                ) ?: continue
                val x = clampInset(overlap.first, overlap.second, bubble.center.x)
                val y0 = if (below) bubble.top else bubble.bottom
                val y1 = verticalEntryEdge(t.box, above = !below, noTouch = t.noTouch)
                rawX[0] = x
                rawY[0] = y0
                rawX[1] = x
                rawY[1] = y1
                // 出口在框朝目标那条边、入口在目标行盒朝框那条边（与下面枚举同一对常量）。
                val exitEdge = if (below) ARROW_EDGE_TOP else ARROW_EDGE_BOTTOM
                val entryEdge = if (below) ARROW_EDGE_BOTTOM else ARROW_EDGE_TOP
                if (endpointsOutward(rawX, rawY, 2, exitEdge, entryEdge)) {
                    consider(rawX, rawY, 2, t, breakout = false)
                }
                if (optimal()) return finish(best!!, bestTarget)
            }
            // 没拿到通畅直线：清空快路径痕迹（含兜底），下面的枚举与「没跑过④」逐字相同。
            best = null
            bestTarget = null
            fallback = null
            // 行首 / 行末（含折行选区，2026-12-16 用户定口）：框与目标行之间隔着别的行、
            // 直上直下走不通时，先试「页边距里的 L」——右侧的框走右边距（框与行末原文同在
            // 一侧，页边距是一整条长空白，竖段隔多少行都不切字）；左侧的框只有本身就在
            // 最左时才走左边距，其余落回枚举（直着走字缝 / 行间绕行）。
            marginLegRoute()?.let { return finish(it, null) }
            for (t in targets) {
                for (entry in arrowBelowEntries(
                    bubble, t.glyph, anchor, t.box, below,
                    t.obstacleRects, breakoutAllowed, t.noTouch,
                    rowInk = hugInk,
                )) {
                    for (exit in arrowBelowExits(
                        bubble, below, entry, bubbleEm, t.obstacleRects, breakoutAllowed,
                        t.bendRects,
                    )) {
                        tryRoute(exit, entry, t)
                    }
                    if (optimal()) return finish(best!!, bestTarget)
                }
            }
        } else if (sideAware) {
            // 隔行、且与原文横向完全错开：横段贴着框边走，再竖着落到原文上（2026-12-09 用户定口）。
            interlineL()?.let { line ->
                if (line.clear && line.crosses == 0) return finish(line, null)
            }
            // 四角**先按 §6.1 的出边画 L**：左下 / 左上从框的**右边**横出去，再拐 90° 竖着
            // 扎进字里（2026-11-24 用户定口，真机「使用 val」：左上角的框要先向右画横线，
            // 再向下画箭头）。「页边距里的 L」（先竖后横、箭头停在端字行盒朝页边那一侧的
            // 边框上）形状是反的，只在四角走廊画不出来时接手。
            if (cornerFamily) {
                cornerRoute(preferSideY)?.let { corner ->
                    if (corner.clear && corner.crosses == 0) return finish(corner, null)
                }
            }
            // 行首 / 行末例外的四角版：框整体在字上方 / 下方、四角走廊又画不出干净的两段时，
            // 改走「页边距里的 L」——竖段必须落在字缘朝页边距的一侧之外：右侧的框右缘伸进
            // 页边空白就走右边距，左侧的框只有本身就在最左才走左边距，其余落回枚举。
            marginLegRoute()?.let { return finish(it, null) }
            // ①③ 快路径（2026-12-12 用户定口）：纯左 / 纯右 + 同一行的确定画法
            // （行末 / 行首字 → 横线；其余 → 竖横竖）直接构造量一次；画不出就清空
            // 痕迹落回下面的全量枚举。
            if (vhvOnly && (arrowSide == NoteSide.RIGHT || arrowSide == NoteSide.LEFT)) {
                // ② 解锁预检（2026-12-12 用户定口）：所有目标都画不出竖横竖（走廊全落在
                // 框纵向跨度里，例如多行框正落在行间走廊）时，锁定枚举这遍注定白跑——
                // 直接返回空，交给 [select] 的解锁重测接手（箭头必画，语义不变）。
                if (targets.none { vhvGeometryPossible(it) }) {
                    // 竖横竖锁死时先试「角上横线」（2026-12-23 用户定口，真机「不足以引发
                    // 质的形变。」）：框整体在选区正上 / 正下、竖向空档短到竖腿立不住时，
                    // 省掉两条竖腿、只画框角到选区行盒缘延长线的一条横线。画不干净仍交给
                    // [select] 的解锁重测（箭头必画）。
                    shortGapSideHorizontal()?.let { return finish(it, shortGapTarget) }
                    return null
                }
                if (sideDirect()) return finish(best!!, bestTarget)
                best = null
                bestTarget = null
                fallback = null
            }
            for (t in targets) {
                for (entry in arrowSideEntries(
                    arrowSide!!, bubble, t.glyph, anchor, t.box, cornerAnchor,
                    t.obstacleRects, breakoutAllowed, t.noTouch,
                )) {
                    for (exit in arrowSideExits(
                        entry, arrowSide, bubble, t.glyph, bubbleEm, t.obstacleRects, breakoutAllowed,
                        t.bendRects, sideMidY = preferSideY, extraSideYs = t.sideYs,
                    )) {
                        tryRoute(exit, entry, t)
                    }
                    if (optimal()) return finish(best!!, bestTarget)
                }
            }
        } else {
            // 退化路径（没有布点方向）：沿用「朝文字那条边的中点」。
            val exit = arrowExit(arrowSide, relation, bubble, anchor)
            for (t in targets) {
                val entryHorizontal = arrowEntryHorizontal(arrowSide, bubble, t.glyph)
                for (entry in arrowEntries(
                    bubble, t.glyph, t.box, exit, entryHorizontal,
                    t.obstacleRects, breakoutAllowed, t.noTouch,
                )) {
                    tryRoute(exit, entry, t)
                }
                if (optimal()) return finish(best!!, bestTarget)
            }
        }
        return null
    }

    // 规则第 4 条的顺序：**先只在 0.5em 区间里取点**；这一遍没拿到一条干净直线时，再允许
    // 突破到整条边（两端留护栏）枚举一遍。
    //
    // 这里的「没拿到」不能只算「一条通畅的路都没有」：0.5em 是**尽量**保持（第 4 条后半句
    // 「空间不足时允许突破」），而第 1 / 6 条要的是直线、段越少越好。只为凑那半个字就把
    // 一条直线掰成三段（真机「讨论」：竖线在另一条批注框边上错 7px，来回折了两下），
    // 明显是本末倒置。择优顺序里「突破」本来就排在折数、穿字、长度之后，所以放开这一遍
    // 只会把「为凑 0.5em 多折出来的 Z」换回直线，不会把已经够好的一条折线换成突破的。
    fun select(): NoteArrow? {
        var done = enumerate(breakoutAllowed = false)
        // 左右两侧先按指定高度试一遍：只有真的**从框的左边 / 右边那个高度出线**才算数。
        // 这一遍被邻框或正文挡住、结果改从框的上 / 下边出去时，丢掉这一遍，退回原来的沿边
        // 取点——上下出线的落点保持原样（2026-12-11 用户定口：这个高度是默认，不是硬性唯一解）。
        val sideY = preferSideY
        if (sideY != null) {
            // 侧边出线的合法高度：指定高度本身，以及这条目标那一行的**行间墨迹中线**。
            // 后者是真正的走廊：指定高度若正好落在高亮带 / 字墨迹里，横段走不过去，
            // 从走廊平着出去再竖着落到字边，只折一次（2026-12-11 真机「尝试」）。
            val extraSideYs = targets.flatMap { it.sideYs }
            fun isSideAt(p: Offset): Boolean =
                (abs(p.x - bubble.left) <= 0.5f || abs(p.x - bubble.right) <= 0.5f) &&
                    (abs(p.y - sideY) <= 0.5f || extraSideYs.any { abs(p.y - it) <= 0.5f })
            val centerBest = best
            val midOk = when {
                done != null -> isSideAt(done.start)
                centerBest != null && centerBest.clear -> isSideAt(centerBest.points.first())
                else -> false
            }
            if (!midOk) {
                best = null
                bestTarget = null
                fallback = null
                preferSideY = null
                done = enumerate(breakoutAllowed = false)
            } else if (done == null && centerBest != null) {
                return finish(centerBest, bestTarget)
            }
        }
        if (done == null) {
            val before = best
            val beforeTarget = bestTarget
            if (before == null || !before.clear || before.bends > 0) {
                done = enumerate(breakoutAllowed = true)
                val after = best
                // 第二遍的结论只在真的更好时才认：
                // 1. 通畅（第 8 条：突破 0.5em 换一条穿字的直线，不算改善）；
                // 2. 确实比第一遍的好（形状 / 折数 / 长度逐项比，见 [ArrowPath.betterThan]）。
                // 「怼到边的两头」的突破点不在这里判：它在 [consider] 里就已经只能当最后手段，
                // 好让同一遍里不怼角的其它候选照样顶上来（整遍否决会连它们一起扔掉）。
                val worse = after != null && before != null && after !== before &&
                    (!after.clear || !after.betterThan(before))
                if (worse) {
                    best = before
                    bestTarget = beforeTarget
                    done = null
                }
            }
        }
        if (done != null) return done
        val chosen = best ?: fallback ?: return null
        if (best == null) {
            // 兜底：一条通畅的路都没找到，只能画穿字 / 穿引线的那条（规则第 8 条：
            // 实在找不到合适位置时宁愿穿越文字，但穿越的文字越少越好）。留给真机排查。
            Logger.d(
                "Orilumn.NOTE",
                "NOTE-ARROW fallback side=$side crosses=${chosen.crosses} " +
                    "hits=${chosen.hits.toInt()} pts=${chosen.points.size}",
            )
        }
        return finish(chosen, bestTarget)
    }

    var arrow = select()
    if (arrow == null && vhvOnly) {
        // 竖横竖的锁把候选全锁死了：这个几何里一条竖横竖都排不出来（例如多行框正落在
        // 行间走廊里、框的上下没有可用走廊）。箭头必画，放开锁按旧候选池重测一遍。
        vhvOnly = false
        best = null
        bestTarget = null
        fallback = null
        preferSideY = sideY0
        arrow = select()
    }
    return arrow
}

/**
 * 引线的目标字（§6.1，2026-10-24 用户定口 + 2026-10-25 / 2026-10-27 补充）：
 *
 * - 先按「近哪头指哪头」定**一头**：框中心落在这一行左半就指开头，右半就指末尾。
 *   这一条对**单行选区同样生效**——右上角的横基准是「首字右偏一个字」，
 *   框本来就贴着选区开头，再去指行尾只会横着拉一条长引线（真机上「以这种方式声明的变量」）。
 * - 头一侧取该行**最靠左**的那个字，末尾一侧取该行**最靠右**的那个字；左右两侧的摆法
 *   在各自那一侧自然也是这样一头（正右贴着行尾、正左贴着行首）。
 * - 「该行」= [targetInk]（要指的那一行：框离选区开头近就取首行、离末尾近就取末行，
 *   见 [noteArrowRow]）；缺省空时退回旧口径「与框纵向最近的那一行」。
 * - 正下 / 正上 / 没有布点方向 → 仍旧取最近的几个字（最近那个被围死时还能换下一个）。
 */
/** 行分组阈值：纵向中心差在两者较高者的这个倍数以内算同一行（见 [rowOfGlyph]）。 */
private const val ARROW_ROW_GROUP_RATIO: Float = 0.6f

/**
 * 「这个字属于哪一行」的判定：纵向中心差不超过两者较高者的 [ARROW_ROW_GROUP_RATIO] 倍。
 *
 * 两处在问同一个问题——挑目标字时先找框纵向最近的那一行（[arrowTargetGlyphs]），
 * 量引线时又要把目标那一行的墨迹圈出来当「只能停在它边上」的边界（[routeNoteArrow]）。
 * 阈值过去各写一遍 `* 0.6f`，改一处漏一处会让「挑出来的行」和「量出来的边界」不是同一行。
 *
 * 另两处看似相同但目的不同、**不合并**：`visualRows`（版面分行，按 0.5 × 较矮行高）与
 * `nearestLineIndex`（找最近行，按纵向重叠优先）回答的不是这个问题。
 */
private fun rowOfGlyph(glyph: Rect, glyphs: List<Rect>): List<Rect> = glyphs.filter {
    abs(it.center.y - glyph.center.y) <= max(it.height, glyph.height) * ARROW_ROW_GROUP_RATIO
}

private fun arrowTargetGlyphs(
    side: NoteSide?,
    inkRects: List<Rect>,
    bubble: Rect,
    targetInk: List<Rect> = emptyList(),
): List<Rect> {
    val pool = targetInk.ifEmpty { inkRects }
    val rightFamily = side.isRightFamily
    val leftFamily = side.isLeftFamily
    if (!rightFamily && !leftFamily) {
        return pool.sortedBy { rectDistance(bubble, it) }.take(ARROW_TARGET_LIMIT)
    }
    // 与框纵向最近的那一行（同一行里框贴着哪儿都是它自己；退化成多行时才需要再挑一次）。
    fun gapY(r: Rect): Float = when {
        r.bottom <= bubble.top -> bubble.top - r.bottom
        r.top >= bubble.bottom -> r.top - bubble.bottom
        else -> 0f
    }
    val rowAnchor = pool.minByOrNull { gapY(it) } ?: return emptyList()
    val rowGlyphs = rowOfGlyph(rowAnchor, pool)
    // 「近哪头指哪头」：框中心落在这一行的左半就指行首那个字，右半就指行尾那个字。
    // 单行选区同样要比——右上角的横基准是「首字右偏一个字」，框本来就贴着头一个字，
    // 再去指行尾只会横着拉一条长引线（真机「以这种方式声明的变量」277px）。
    // 正右贴着行尾、正左贴着行首，按这条规则自然还是原来那一头。
    val rowLeft = rowGlyphs.minOfOrNull { it.left } ?: rowAnchor.left
    val rowRight = rowGlyphs.maxOfOrNull { it.right } ?: rowAnchor.right
    val mid = (rowLeft + rowRight) * 0.5f
    val nearStart = when {
        bubble.center.x < mid -> true
        bubble.center.x > mid -> false
        else -> leftFamily
    }
    val glyph = if (nearStart) {
        rowGlyphs.minByOrNull { it.left } ?: rowAnchor
    } else {
        rowGlyphs.maxByOrNull { it.right } ?: rowAnchor
    }
    return listOf(glyph)
}

/**
 * 相邻两行墨迹之间的**垂直中线**（§6.4，2026-10-24 用户定口）：
 * 引线要从上下两行文字之间横穿时，尽可能从正中间过，不贴着任何一边。
 *
 * 只看逐字墨迹与**划线带**（图形 / 表格 / 旁注框的边界是硬线，中线没有意义）；
 * 两行在横向上要有重叠，中间的空档不超过一个字的墨迹高度
 * （隔得很远时「中间」只是普通空地，不需要专门作为折点）。
 *
 * 划线带算「这一行的下缘」（[visualRows]）：波浪线比字墨迹低一截，
 * 只按墨迹量出来的中线正好落在波峰上——真机「函数体」的引线就是这样压着波浪线走的
 * （2026-10-31 用户定口）。按**整行**算、不按单个字算：引线横穿时是一个 y 走到底，
 * 只要这一行任何一处有划线，这条缝的中线就得让开它。
 *
 * @param bandLeft 只量这段横向范围（左）里看得见的东西：挨着本行的框横穿时，引线的横段只经过
 *   这一小段，别处更靠下的字不该把中线拉过去（2026-12-13 真机「变化呢？」）。缺省 −∞ = 整行都算。
 * @param bandRight 同 [bandLeft]（右），缺省 +∞。
 * @param extraInk 除逐字墨迹外还要算进去的**看得见的墨迹**（邻批注的字，见 [routeNoteArrow] 的
 *   `otherInk`）：它落在上一行与下一行之间时，读者看到的那条缝的下缘就是它。
 */
private fun arrowGapMidYs(
    obstacles: List<ArrowObstacle>,
    bandLeft: Float = Float.NEGATIVE_INFINITY,
    bandRight: Float = Float.POSITIVE_INFINITY,
    extraInk: List<Rect> = emptyList(),
): List<Float> {
    fun inBand(r: Rect): Boolean = r.right > bandLeft && r.left < bandRight
    val glyphs = obstacles.filter { it.tol <= ARROW_GLYPH_TOL_PX + 1e-4f }
        .map { it.rect }
        .filter(::inBand)
    val ink = glyphs + extraInk.filter(::inBand)
    if (ink.size < 2) return emptyList()
    val bands = obstacles.filter { it.band }.map { it.rect }.filter(::inBand)
    val rows = visualRows(ink, bands)
    if (rows.size < 2) return emptyList()
    // 行间空隙以一个字的墨迹高度为上限：正常行距（两三成行高）都在内，段落之间的大空档
    // 不算「两行之间」，那里横穿不需要专门挑中线。旧口径卡在一半字高，正常中文行距
    // （墨迹高 20、行距 12）反而判不出来，规则第 10 条等于没落地（2026-10-25 用户第 6 条）。
    val maxGap = rows.maxOf { it.height }
    val out = LinkedHashSet<Float>()
    for (i in rows.indices) {
        val up = rows[i]
        for (j in i + 1 until rows.size) {
            val down = rows[j]
            // 后面的行只会更靠下，间隔超过上限就可以收手。
            if (down.top - up.bottom > maxGap) break
            if (up.bottom > down.top) continue
            val overlapX = min(up.right, down.right) - max(up.left, down.left)
            if (overlapX < 1f) continue
            val gap = down.top - up.bottom
            if (gap <= 0.5f || gap > max(up.height, down.height)) continue
            out += (up.bottom + down.top) * 0.5f
        }
    }
    return out.toList()
}

/**
 * 全页统一的「横段离字墨迹的留白」：正常段落里**相邻两行字墨迹**的空档取中位数、除以 2
 * （2026-12-24 用户定口）。
 *
 * 为什么取它：引线在行间穿行时走两行正中间（规则第 10 条），离上下字各半个空档；
 * 量不到那条缝时横段只能贴着框边走，而框边常常正压在上一行的字底上，读者看到的就是
 * 「横线紧贴正文、中间一点空白都没有」。让出的量用同一个数，两种摆法离字的距离才一致。
 *
 * 只数**同一块里**的相邻行：段与段之间是段间距，混进来会把中位数抬上去。
 * 空行没有墨迹，跳过。数不出来时给 `0`，调用方按「没有这把尺子」处理（横段照旧贴框边）。
 */
internal fun interlineHalfGap(lines: List<NoteTextLine>): Float {
    val gaps = ArrayList<Float>(lines.size)
    for (i in 0 until lines.size - 1) {
        val up = lines[i]
        val down = lines[i + 1]
        if (up.blank || down.blank || up.blockId != down.blockId) continue
        val gap = down.inkTop - up.inkBottom
        if (gap > NOTE_GEOM_EPS) gaps += gap
    }
    if (gaps.isEmpty()) return 0f
    gaps.sort()
    return gaps[gaps.size / 2] * 0.5f
}

/**
 * 横段不在两行之间时，把它从字墨迹让开 [gap]。
 *
 * [ink] 是**看得见的墨迹**：逐字墨迹、划线带、邻批注的字都算（2026-12-24 用户：有底色 /
 * 边框 / 下划线时按可见缘量，不按行盒）。上下各量一次，哪一侧不够 [gap] 就往反方向让；
 * 两侧都不够时让向空档更大的那一侧。两侧本来就够远就原样返回。
 */
private fun keepOffInk(y: Float, ink: List<Rect>, gap: Float): Float {
    if (gap <= 0f || ink.isEmpty()) return y
    var above = Float.NEGATIVE_INFINITY
    var below = Float.POSITIVE_INFINITY
    for (r in ink) {
        if (r.bottom <= y + NOTE_GEOM_EPS) above = max(above, r.bottom)
        if (r.top >= y - NOTE_GEOM_EPS) below = min(below, r.top)
    }
    val roomAbove = if (above.isFinite()) y - above else Float.POSITIVE_INFINITY
    val roomBelow = if (below.isFinite()) below - y else Float.POSITIVE_INFINITY
    return when {
        roomAbove >= gap && roomBelow >= gap -> y
        roomBelow >= roomAbove -> above + gap
        else -> below - gap
    }
}

/**
 * 把逐字墨迹并成**视觉上的行**（上缘排序）：纵向重叠过半的字算同一行，行框取整行的并集。
 *
 * 若这一行挂着**划线带**，行底下移到线带的下缘：波浪线画在字墨迹下面一截，读者看到的
 * 「这一行到哪儿为止」是波浪线，不是字底。只认「挂在本行下方」的线带——
 * 下一行的划线隔着一整行，不算这一行的。
 */
private fun visualRows(glyphs: List<Rect>, bands: List<Rect>): List<Rect> {
    val sorted = glyphs.sortedWith(compareBy({ it.top }, { it.left }))
    val rows = ArrayList<Rect>(sorted.size)
    for (g in sorted) {
        val last = rows.lastOrNull()
        val sameRow = last != null &&
            min(last.bottom, g.bottom) - max(last.top, g.top) > min(last.height, g.height) * 0.5f
        if (sameRow) {
            rows[rows.size - 1] = Rect(
                min(last!!.left, g.left),
                min(last.top, g.top),
                max(last.right, g.right),
                max(last.bottom, g.bottom),
            )
        } else {
            rows += g
        }
    }
    if (bands.isEmpty()) return rows
    return rows.map { row ->
        var bottom = row.bottom
        // 挂到本行下方多远以内的线带算这一行的：大约半个字高（行距再紧也不会把下一行的线带算进来）。
        val reach = row.bottom + row.height * 0.6f
        for (b in bands) {
            if (b.top < row.center.y) continue
            if (b.top > reach) continue
            if (min(row.right, b.right) - max(row.left, b.left) < 1f) continue
            if (b.bottom > bottom) bottom = b.bottom
        }
        if (bottom == row.bottom) row else Rect(row.left, row.top, row.right, bottom)
    }
}

/**
 * 引线的一端：出口落在框的哪条边、入口落在目标字的哪条边。
 *
 * 两端字段完全相同（位置 + 沿边可用区间 + 整段范围 + 边 + 突破 / 怼角），
 * 过去分成 `ArrowEnd` / `ArrowEnd` 两份、各写一套构造模板：一侧加约束另一侧忘加也不会报错。
 * 语义只由调用位置区分——`tryRoute` 的第一个参数是出口、第二个是入口。
 *
 * [lo] / [hi] 是**这条边上还能落点的区间**（横边是 y 区间、竖边是 x 区间）：
 * 端点离框（或选区）的四角至少 0.5em，所以直线只能在这段区间里找共同坐标。
 * 没有区间信息（退化调用）时放开成全边。
 *
 * [horizontal] 是**首 / 末段的方向**：横边（左 / 右）上的端点头一段横着走，竖边（上 / 下）则竖着走。
 */
private data class ArrowEnd(
    val point: Offset,
    val horizontal: Boolean,
    val lo: Float = Float.NEGATIVE_INFINITY,
    val hi: Float = Float.POSITIVE_INFINITY,
    /** 这条边的**整段**范围（不带 0.5em 内缩）：放宽直线时端点也不许滑出边外。 */
    val edgeLo: Float = Float.NEGATIVE_INFINITY,
    val edgeHi: Float = Float.POSITIVE_INFINITY,
    /** 端点在这条边的哪一侧（[ARROW_EDGE_LEFT] …，-1 = 未知）：首 / 末段只能朝边外走。 */
    val edge: Int = -1,
    /** 为了绕开障碍突破了边 0.5em 内缩（规则第 4 条）。 */
    val breakout: Boolean = false,
    /** 这个突破点直接怼在边的两头（见 [ArrowEdgePoint.corner]）。 */
    val corner: Boolean = false,
)

/**
 * 端点构造模板：按「哪条边 + 沿边坐标 + 边线坐标」推出端点位置与首 / 末段方向。
 *
 * 原来各 `arrowXxx` 每处都手写 `Offset(...)`、`horizontal = ...`、区间与边号：
 * 同一套字段在 16 处重复，方向 → 位置的映射写错一处只会让引线悄悄绕远。
 *
 * @param edge 端点所在的边（[ARROW_EDGE_LEFT] …）
 * @param edgeAt 那条边的坐标：左 / 右边是 x，上 / 下边是 y
 * @param at 沿边的坐标：左 / 右边是 y，上 / 下边是 x
 */
private fun arrowEnd(
    edge: Int,
    edgeAt: Float,
    at: Float,
    bandLo: Float,
    bandHi: Float,
    edgeLo: Float,
    edgeHi: Float,
    breakout: Boolean = false,
    corner: Boolean = false,
): ArrowEnd = when (edge) {
    ARROW_EDGE_LEFT, ARROW_EDGE_RIGHT -> ArrowEnd(
        point = Offset(edgeAt, at),
        horizontal = true,
        lo = bandLo,
        hi = bandHi,
        edgeLo = edgeLo,
        edgeHi = edgeHi,
        edge = edge,
        breakout = breakout,
        corner = corner,
    )
    else -> ArrowEnd(
        point = Offset(at, edgeAt),
        horizontal = false,
        lo = bandLo,
        hi = bandHi,
        edgeLo = edgeLo,
        edgeHi = edgeHi,
        edge = edge,
        breakout = breakout,
        corner = corner,
    )
}

/** 端点落在哪条边：0 左 / 1 右 / 2 上 / 3 下（-1 = 未知，不判方向）。 */
private const val ARROW_EDGE_LEFT: Int = 0
private const val ARROW_EDGE_RIGHT: Int = 1
private const val ARROW_EDGE_TOP: Int = 2
private const val ARROW_EDGE_BOTTOM: Int = 3

/** 首 / 末段的方向要求：[ARROW_NEED_HORIZONTAL] 横段、[ARROW_NEED_VERTICAL] 竖段、[ARROW_NEED_ANY] 未知。 */
private const val ARROW_NEED_HORIZONTAL: Int = 1
private const val ARROW_NEED_VERTICAL: Int = 0
private const val ARROW_NEED_ANY: Int = -1

/**
 * 折点 [bend] 是不是落在端点 [point] 的**外侧**（与 [endpointsOutward] 逐字同一条判据：
 * 出口看「折点在起点外侧」、入口看「折点在终点外侧」，两边同一个式子）。
 *
 * [sign] 见 [arrowOutwardSign]；0 = 不判方向。
 */
private fun arrowBeyond(bend: Float, point: Float, sign: Int): Boolean =
    sign == 0 || (bend - point) * sign > 0.01f

/** 这条边对应的「朝外」方向：-1 = 坐标变小，+1 = 坐标变大，0 = 未知。 */
private fun arrowOutwardSign(edge: Int): Int = when (edge) {
    ARROW_EDGE_LEFT, ARROW_EDGE_TOP -> -1
    ARROW_EDGE_RIGHT, ARROW_EDGE_BOTTOM -> 1
    else -> 0
}

/**
 * 这一端（首段 / 末段）**生成阶段**的预筛：模板这一段是横还是竖（[templateHorizontal]），
 * 与边要求的 [need] 对不上时，这一段必须**退化成零长**（坐标落在端点上，下一段顶上），
 * 否则这条候选一定过不了 [orthogonalShaped]，根本不必生成。
 *
 * 为什么值得单独判：一对端点能吐几百条候选，其中只有一两成首末段方向对得上；
 * 真机上「正下批注」一对端点就白吐十几万条死候选（1.16M 条里只有 1.2% 活到量测），
 * 生成阶段按方向跳过，是这一页引线从 2.2s 掉下来的关键。
 *
 * 退化分支不能一并跳过：六点模板在 `x1 == 起点` / `x2 == 终点` 时会化简成一条更少折的
 * 合规折线（真机上最常赢的正是这种），所以这里放行，最终仍由形状判据裁决。
 */
private fun arrowEndAllowed(
    bend: Float,
    point: Float,
    sign: Int,
    templateHorizontal: Boolean,
    need: Int,
): Boolean = when (need) {
    ARROW_NEED_ANY -> true
    ARROW_NEED_HORIZONTAL -> if (templateHorizontal) {
        arrowBeyond(bend, point, sign)
    } else {
        abs(bend - point) <= 0.01f
    }
    else -> if (templateHorizontal) {
        abs(bend - point) <= 0.01f
    } else {
        arrowBeyond(bend, point, sign)
    }
}

/**
 * 折点坐标池的暂存区：一条批注只建一次。
 *
 * 旧实现**每次生成**（每对端点 × 每个折数档）都新开两个坐标数组再排序去重，一页九条批注
 * 就是一万六千次分配（真机日志里这一页光折点池的垃圾就有十几兆）。数组尺寸取全页障碍数，
 * 换目标字时不用重建。
 */
private class ArrowElbowScratch(maxObstacles: Int) {
    val xs: FloatArray = FloatArray(maxObstacles * 2 + 2)
    val ys: FloatArray = FloatArray(maxObstacles * 2 + 2)
    val bendXs: FloatArray = FloatArray(ARROW_MAX_BEND_COORDS + 1)
    val bendYs: FloatArray = FloatArray(ARROW_GAP_MID_LIMIT + ARROW_MAX_BEND_COORDS + 1)
    val pickedYs: FloatArray = FloatArray(ARROW_MAX_BEND_COORDS)
    val xsFromStart: FloatArray = FloatArray(4)
    val xsFromEnd: FloatArray = FloatArray(4)
    val ysFromStart: FloatArray = FloatArray(4)
    val ysFromEnd: FloatArray = FloatArray(4)
}

/** 带宽区间统一成「下界 ≤ 上界」，供直线取交集。 */
private fun bandOf(a: Float, b: Float): Pair<Float, Float> = min(a, b) to max(a, b)

/**
 * 斜向摆法的 em：单行选区取整行的高度（一行里 'l' 和「使」高矮差一截，取谁的高引线就跟着变），
 * 多行选区取目标那一行那个字的高。
 */
private fun cornerRowEm(anchor: Rect, glyph: Rect): Float {
    val singleRow = abs(anchor.center.y - glyph.center.y) <= max(anchor.height, glyph.height) * 0.25f
    return if (singleRow) max(anchor.height, glyph.height) else glyph.height
}

/**
 * 沿边的一个候选点：[at] 是坐标，[breakout] 表示它**突破了 0.5em 内缩**
 * （规则第 4 条后半句「空间不足时允许突破」）。
 */
private data class ArrowEdgePoint(
    val at: Float,
    val breakout: Boolean,
    /** 直接怼在边的两头（2px 护栏上）的突破点：规则第 4 条的「突破」不该落到这个位置。 */
    val corner: Boolean = false,
)

/**
 * 沿一条边取候选坐标（**几何来源**，取代原来的 1/4、3/4、0.75 固定比例）。
 *
 * 比例点与障碍无关：框一挪、字一换，它就落到字上或跑进别人框里，只能靠路由器碰运气。
 * 真正该试的是这几种位置：
 *
 * 1. **内缩端**：0.5em 区间两头（规则第 4 条的首选位置）；
 * 2. **对齐点**：与另一端 / 框中心同坐标（能直接拉成一条直线）；
 * 3. **障碍边**：贴着障碍的边 ± 一条缝 —— 字缝、框缝里穿出去的位置；
 * 4. **整条边的两端**：0.5em 区间里一条路都走不通时，才轮到「突破」到边端（两端留护栏）。
 *
 * 前两类（以及落在区间里的障碍边）是**第一遍**的候选；第 4 类只在这一遍一条通畅的路
 * 都没找到时（[breakoutAllowed]）才加进来——规则第 4 条要的是「空间不足才突破」，
 * 平时就把边端塞进候选只会让候选池变浑、让 `tries` 白涨。
 *
 * @param edgeLo / edgeHi 这条边的**整段**范围：端点不许滑出边外。
 * @param bandA / bandB 0.5em 内缩后的首选区间（**按原序传**）：反向（这条边放不下 1em 内缩）
 *   就是「空间不足」，整条边按突破算；恰好收成一个点（一个字的竖边只剩中点）仍是合法区间。
 * @param wants 想对齐的坐标（可给几个：入口、框中心）。
 * @param vertical true = 竖边（候选是 x 坐标，取障碍的左右边）；false = 横边（取上下边）。
 * @param breakoutAllowed 是否允许取 0.5em 区间外的点（规则第 4 条的「空间不足时突破」）。
 */
private fun edgePoints(
    edgeLo: Float,
    edgeHi: Float,
    bandA: Float,
    bandB: Float,
    wants: FloatArray,
    obstacles: List<Rect>,
    vertical: Boolean,
    breakoutAllowed: Boolean = false,
    limit: Int = ARROW_EDGE_POINT_LIMIT,
    /** 「别贴着走」的那批障碍：图形 / 表格 / 别的批注框（不含文字墨迹，见 [ARROW_SOLID_CLEAR_EM]）。 */
    solids: List<Rect> = emptyList(),
    /** 在 [solids] 的边上落脚时退开的距离（0 = 与字墨迹一样贴边）。 */
    clearPx: Float = 0f,
    /**
     * 这条边的固定坐标（竖边是 x、横边是 y）。给了它才补「两块实心障碍之间的走廊中点」：
     * 框底被另一个批注框挡住时，唯一能直上直下的缝就是那两个框之间的一条，按「离目标近」
     * 截前 6 条会被一堆字边挤掉（真机「boxes」：引线只好从框的最左端绕，横着抹过整行）。
     */
    edgeAt: Float = Float.NaN,
    /** 出线方向：+1 = 坐标增大的一侧（框底 / 框右），-1 = 减小的一侧（框顶 / 框左）。 */
    outward: Int = 0,
): List<ArrowEdgePoint> {
    if (edgeHi - edgeLo < 1f) return emptyList()
    val guardLo = edgeLo + ARROW_EDGE_GUARD_PX
    val guardHi = edgeHi - ARROW_EDGE_GUARD_PX
    val out = ArrayList<ArrowEdgePoint>(limit + 2)
    // 区间反向（这条边短得放不下 1em）：没有 0.5em 的落脚点，整条边都按突破算。
    val hasBand = bandA <= bandB + 0.01f
    val bandLo = min(bandA, bandB)
    val bandHi = max(bandA, bandB)
    val mayBreak = breakoutAllowed || !hasBand
    fun add(v: Float, breakout: Boolean, corner: Boolean = false): Boolean {
        if (breakout && !mayBreak) return false
        // 2px 角部护栏只管「突破」到边端的点：它们本来就在边的两头。0.5em 区间的端点是
        // 规则第 4 条的首选位置，离的是**选区**的四角，不该被这条护栏再削掉一截
        // （多行选区里目标那一行比整段窄时，区间端点正落在这一行的边上，削掉就只剩中点了）。
        val lo = if (breakout) guardLo else edgeLo
        val hi = if (breakout) guardHi else edgeHi
        if (v < lo - 0.01f || v > hi + 0.01f) return false
        for (i in out.indices) if (abs(out[i].at - v) < 0.5f) return true
        out += ArrowEdgePoint(v, breakout, corner)
        return true
    }
    // 1) 首选区间：两头 + 对齐点 + 中点。
    if (hasBand) {
        add(bandLo, false)
        add(bandHi, false)
        add((bandLo + bandHi) * 0.5f, false)
        for (w in wants) add(w.coerceIn(bandLo, bandHi), false)
    }
    // 2) 障碍边：贴着字缝 / 框缝穿出去的位置（只收离首选区间近的几条，免得稀释候选）。
    //
    // 字墨迹照旧贴边 2px（要穿的就是字缝、行缝）；图形 / 表格 / 别的批注框退开 [clearPx]
    // 再落脚：贴着别人的框抹过去，看着像挂在人家框上（见 [ARROW_SOLID_CLEAR_EM]）。
    // 同一条边只摆一档——两档都摆，择优时「更短」会把贴边那条又挑回来；
    // 退开的那条落不下（跑出这条边、或被 0.5em 区间拦住）时，才退回贴边当最后手段。
    val hasClear = clearPx > ARROW_EDGE_BREAK_PX + 0.01f
    val center = if (hasBand) (bandLo + bandHi) * 0.5f else (edgeLo + edgeHi) * 0.5f
    val reach = ARROW_EDGE_BREAK_RANGE_PX + (if (hasBand) (bandHi - bandLo) * 0.5f else 0f)
    fun put(v: Float): Boolean = add(v, !(hasBand && v >= bandLo && v <= bandHi))
    fun putSolid(wide: Float, tight: Float) {
        if (!put(wide) && wide != tight) put(tight)
    }
    for (r in obstacles) {
        val solid = hasClear && solids.any { it === r }
        val near = if (solid) clearPx else ARROW_EDGE_BREAK_PX
        val lead = if (vertical) r.left else r.top
        val tail = if (vertical) r.right else r.bottom
        if (abs(lead - near - center) <= reach) {
            if (solid) putSolid(lead - near, lead - ARROW_EDGE_BREAK_PX) else put(lead - near)
        }
        if (abs(tail + near - center) <= reach) {
            if (solid) putSolid(tail + near, tail + ARROW_EDGE_BREAK_PX) else put(tail + near)
        }
    }
    // 2b) 两块实心障碍之间的走廊中点：框底被另一个批注框挡住时，唯一能直上直下的缝就在这里。
    // 它常常离「对齐点」很远，按「离目标近」截前 6 条会被一排字边挤掉，所以单独保护（见下方 kept）。
    val gapPoint = if (solids.size >= 2 && !edgeAt.isNaN() && outward != 0) {
        solidGapMidpoint(solids, vertical, edgeAt, outward, edgeLo, edgeHi, wants)?.let { v ->
            ArrowEdgePoint(v, !(hasBand && v >= bandLo && v <= bandHi))
        }
    } else {
        null
    }
    if (gapPoint != null) add(gapPoint.at, gapPoint.breakout)
    // 3) 整条边的两端与对齐点：内缩区间全被堵死时才用得上（规则第 4 条的「突破」）。
    if (guardLo <= guardHi) {
        add(guardLo, true, corner = true)
        add(guardHi, true, corner = true)
        for (w in wants) {
            val v = w.coerceIn(guardLo, guardHi)
            add(v, true, corner = abs(v - guardLo) < 0.5f || abs(v - guardHi) < 0.5f)
        }
    }
    // 就近取前 limit 个：离 wanted 越近，越可能直接连成一条直线。
    //
    // 突破这一遍（[breakoutAllowed]）要放宽一倍：真正能救场的那条缝，常常是**两边里最靠外**的
    // 那一条（另一头的出口被别的东西顶到边上，只有它俩能对齐），按「离框心远近」排序它偏偏
    // 排最后，被 6 个一截就直接消失。真机「讨论」就是这样：出口只能走邻框右边的 1398，
    // 入口候选里 1398 排第 7，被截掉 → 永远折那 7px。
    val cap = if (breakoutAllowed) limit * 2 else limit
    val ranked = out.sortedBy { p -> wants.minOf { abs(p.at - it) } }
    if (ranked.size <= cap) return ranked
    // 0.5em 区间的两头是规则第 4 条的首选位置，也是「离目标最近」的那一头所在：
    // 被「就近取前几个」截掉就等于把最短的起点 / 终点扔掉（真机「函数体」）。
    // 先把这两头挑出来，再用离目标近的候选把名额填满。
    val kept = LinkedHashSet<ArrowEdgePoint>(cap + 2)
    if (hasBand) {
        for (p in ranked) {
            if (!p.breakout && (abs(p.at - bandLo) < 0.5f || abs(p.at - bandHi) < 0.5f)) kept += p
        }
    }
    // 走廊中点同样受保护：它是「框被别的批注框挡住时」唯一能直上直下的缝。
    if (gapPoint != null) {
        ranked.firstOrNull { abs(it.at - gapPoint.at) < 0.5f }?.let { kept += it }
    }
    val target = max(cap, kept.size)
    for (p in ranked) {
        if (kept.size >= target) break
        kept += p
    }
    return kept.toList()
}

/**
 * 两块**实心障碍**并排时中间那条缝的中点（竖边取 x、横边取 y）。
 *
 * 只看出线方向那一侧的障碍：它们才是这条走廊的两壁；两块要在另一轴上重叠（并排），
 * 缝宽至少 [ARROW_EDGE_BREAK_PX] × 4，才放得下一条线加两侧余量。取离目标最近的缝。
 */
private fun solidGapMidpoint(
    solids: List<Rect>,
    vertical: Boolean,
    edgeAt: Float,
    outward: Int,
    edgeLo: Float,
    edgeHi: Float,
    wants: FloatArray,
): Float? {
    val side = solids.filter {
        val c = if (vertical) it.center.y else it.center.x
        (c - edgeAt) * outward > 0f
    }
    if (side.size < 2) return null
    var best: Float? = null
    var bestD = Float.MAX_VALUE
    for (i in side.indices) {
        val a = side[i]
        for (j in i + 1 until side.size) {
            val b = side[j]
            val gapLo: Float
            val gapHi: Float
            if (vertical) {
                if (min(a.bottom, b.bottom) - max(a.top, b.top) < 1f) continue
                val left = if (a.left <= b.left) a else b
                val right = if (a.left <= b.left) b else a
                if (right.left <= left.right + 0.5f) continue
                gapLo = left.right
                gapHi = right.left
            } else {
                if (min(a.right, b.right) - max(a.left, b.left) < 1f) continue
                val top = if (a.top <= b.top) a else b
                val bottom = if (a.top <= b.top) b else a
                if (bottom.top <= top.bottom + 0.5f) continue
                gapLo = top.bottom
                gapHi = bottom.top
            }
            if (gapHi - gapLo < ARROW_EDGE_BREAK_PX * 4f) continue
            val mid = (gapLo + gapHi) * 0.5f
            if (mid < edgeLo - 0.01f || mid > edgeHi + 0.01f) continue
            val d = wants.minOf { abs(mid - it) }
            if (d < bestD) {
                bestD = d
                best = mid
            }
        }
    }
    return best
}

/** 候选点在直线取交集时用的区间：突破点钉死在自己身上，内缩点才允许两端滑动对齐。 */
private fun bandLow(p: ArrowEdgePoint, bandA: Float, bandB: Float): Float =
    if (p.breakout) p.at else min(bandA, bandB)

private fun bandHigh(p: ArrowEdgePoint, bandA: Float, bandB: Float): Float =
    if (p.breakout) p.at else max(bandA, bandB)

/**
 * 斜向（右上 / 右下 / 左上 / 左下）的落点：**固定**在近那一端、离选区角 0.5em 的地方。
 *
 * 2026-10-27 用户定口：批注相对文字的缩进一样，引线就该画出同一个样子。旧实现把这个点当成
 * 「0.5em 区间里的一个候选」，交给路由器按长短从 {1, 0.75, 0.5} 里挑，于是同样的缩进能算出
 * 2px / 8px / 14px / 24px 好几种横向——不是随机，是没有唯一解。
 *
 * 唯一的改道：[bubble] 自己盖住了这个落点，而且框离行盒只有一条细缝（< 8px）：
 * 竖直那一段画不下箭头，只能从框的侧边出去再竖落，落点必须换到另一头。
 * 多行选区不做这个改道（另一头在别的行，落点就对不上那一行的边了）。
 */
private fun cornerEntryX(
    bubble: Rect,
    anchor: Rect,
    glyph: Rect,
    gap: Float,
    xAnchor: Rect = anchor,
): Float {
    val singleRow = abs(anchor.center.y - glyph.center.y) <= max(anchor.height, glyph.height) * 0.25f
    val h = cornerRowEm(anchor, glyph)
    // 横向区间量**选区矩形**（[xAnchor]）：引线规则第 4 条的 0.5em；
    // 布点的一个字已改按逐字墨迹量（2026-11-29），两把尺子分开，走廊只会更宽。
    val lo = xAnchor.left + h * 0.5f
    val hi = xAnchor.right - h * 0.5f
    val nearEnd = glyph.center.x > xAnchor.center.x
    val near = clampInset(lo, hi, if (nearEnd) hi else lo)
    val covered = near > bubble.left - NOTE_GEOM_EPS && near < bubble.right + NOTE_GEOM_EPS
    return if (singleRow && covered && gap < 8f) {
        clampInset(lo, hi, if (nearEnd) lo else hi)
    } else {
        near
    }
}

/**
 * 入边候选（§6.1）：**右侧摆法进终点所在的边**——
 *
 * - 框与文字纵向重叠 ⇒ 进右侧面（横着进）；
 * - 框在文字上方 ⇒ 进上边、取靠末端（右侧摆法）/ 靠起点（左侧摆法）的那几个点；
 * - 框在文字下方 ⇒ 进下边，同样取靠末端 / 靠起点。
 *
 * 入口不再固定在字的中点：靠末端的那几个点才能「指到终点」，也更容易和出口对齐成一条直线。
 */
private fun arrowSideEntries(
    side: NoteSide,
    bubble: Rect,
    glyph: Rect,
    anchor: Rect,
    box: Rect = glyph,
    /** 斜向引线收角的尺子（选区矩形）；其余方向仍按字墨迹的 [anchor]。 */
    xAnchor: Rect = anchor,
    /** 附近障碍：沿边取点时拿它们的边当候选（贴着字缝穿出去）。 */
    obstacles: List<Rect> = emptyList(),
    /** 是否允许突破 0.5em 内缩（第一遍走不通时才开，见 [edgePoints]）。 */
    breakoutAllowed: Boolean = false,
    /** 划线标注的禁触带（这一行的墨迹 + 这条线）：竖着进时停在它外侧。 */
    noTouch: Rect? = null,
): List<ArrowEnd> {
    val out = LinkedHashSet<ArrowEnd>()
    val h = glyph.height
    val rightFamily = side.isRightFamily
    val overlapY = bubble.top < glyph.bottom - NOTE_GEOM_EPS && bubble.bottom > glyph.top + NOTE_GEOM_EPS
    // 端点离**选区的四个角**至少 0.5em（引线规则第 4 条）：沿边取点的可用区间。
    val alongLo = max(glyph.left, anchor.left + h * 0.5f)
    val alongHi = min(glyph.right, anchor.right - h * 0.5f)
    when {
        overlapY -> {
            // 进竖边：横着进，x 停在**看得见的那条边**上，不扎进文字里。
            // 高亮底色 / 划线铺到整字格，末字是「。」这类窄墨迹时带边比墨迹宽出半格：
            // 只按字墨迹量，箭头会扎进高亮底色二十多像素（规则第 9 条，2026-12-13 真机「原样。」）。
            // [xAnchor] 就是这一行选区的落墨带（默认回退到墨迹），与布点的 [visibleRight] 同一把尺子。
            val x = if (rightFamily) max(glyph.right, xAnchor.right) else min(glyph.left, xAnchor.left)
            // 纵向也要离选区上下两个角 0.5em。
            val bandA = max(glyph.top, anchor.top + h * 0.5f)
            val bandB = min(glyph.bottom, anchor.bottom - h * 0.5f)
            for (p in edgePoints(
                glyph.top, glyph.bottom, bandA, bandB,
                floatArrayOf(bubble.center.y), obstacles, vertical = false,
                breakoutAllowed = breakoutAllowed,
            )) {
                out += arrowEnd(
                    edge = if (rightFamily) ARROW_EDGE_RIGHT else ARROW_EDGE_LEFT,
                    edgeAt = x,
                    at = p.at,
                    bandLo = bandLow(p, bandA, bandB),
                    bandHi = bandHigh(p, bandA, bandB),
                    edgeLo = glyph.top,
                    edgeHi = glyph.bottom,
                    breakout = p.breakout,
                    corner = p.corner,
                )
            }
        }
        else -> {
            val above = bubble.bottom <= glyph.top + NOTE_GEOM_EPS
            val y = verticalEntryEdge(box, above = above, noTouch = noTouch)
            val gap = if (above) y - bubble.bottom else bubble.top - y
            // 落点唯一确定（近端、离选区角 0.5em），不再交给路由器挑比例——
            // 同样缩进要画出同样的引线（2026-10-27）。斜向的「选区角」按选区矩形量（[xAnchor]），
            // 与布点改按逐字墨迹的一个字分开。
            val h = cornerRowEm(anchor, glyph)
            val (ilo, ihi) = bandOf(xAnchor.left + h * 0.5f, xAnchor.right - h * 0.5f)
            // 正上 / 正下落在**要指的那个字的字心**（2026-12-08 用户定口）：旧口径按「选区矩形
            // 内缩半个字」取近端，框与选区横向错开时会落在末尾那条边框上、或两字之间的缝里，
            // 读者看不出指的是哪个字。字心落在框的横向范围内才改（竖线能直接下来）；
            // 框整个在字的一侧时仍走角落取点，避免多出一段横线。
            val centerX = clampInset(ilo, ihi, glyph.center.x)
            val verticalCenter = (side == NoteSide.ABOVE || side == NoteSide.BELOW) &&
                centerX > bubble.left + NOTE_GEOM_EPS && centerX < bubble.right - NOTE_GEOM_EPS
            val entryX = if (verticalCenter) {
                centerX
            } else {
                cornerEntryX(bubble, anchor, glyph, gap, xAnchor)
            }
            out += arrowEnd(
                edge = if (above) ARROW_EDGE_TOP else ARROW_EDGE_BOTTOM,
                edgeAt = y,
                at = entryX,
                bandLo = ilo,
                bandHi = ihi,
                edgeLo = xAnchor.left,
                edgeHi = xAnchor.right,
            )
        }
    }
    // 左右两侧被正文挡住时，规则第 3 条要「下横上 / 上横下」：竖着从框的上 / 下边出去，
    // 沿两行之间的空隙横穿，再竖着进目标字的上 / 下边。这里把上 / 下两条边也补成入口。
    // 四个角同样算「在字的左右」：框与原文在同一行时，只有竖着进才画得出竖直的箭头。
    if (side == NoteSide.RIGHT || side == NoteSide.LEFT || overlapY) {
        for (above in booleanArrayOf(true, false)) {
            val y = verticalEntryEdge(box, above = above, noTouch = noTouch)
            for (p in edgePoints(
                glyph.left, glyph.right, alongLo, alongHi,
                floatArrayOf(bubble.center.x), obstacles, vertical = true,
                breakoutAllowed = breakoutAllowed,
            )) {
                out += arrowEnd(
                    edge = if (above) ARROW_EDGE_TOP else ARROW_EDGE_BOTTOM,
                    edgeAt = y,
                    at = p.at,
                    bandLo = bandLow(p, alongLo, alongHi),
                    bandHi = bandHigh(p, alongLo, alongHi),
                    edgeLo = glyph.left,
                    edgeHi = glyph.right,
                    breakout = p.breakout,
                    corner = p.corner,
                )
            }
        }
    }
    return out.toList()
}

/**
 * [xLo]..[xHi] 之间、在 [y0]..[y1] 这段竖路上**完全空着**的字缝中点。
 *
 * 只服务「贴边候选够不着」的窄缝：字距小于 2×[ARROW_EDGE_BREAK_PX] 时，左右各退 2px
 * 都会跨进隔壁字，那条缝就永远没有候选（真机「弹簧」：蝴蝶之间 1.5px，引线只好从 140px
 * 外的宽缝绕下来再横着回来）。
 *
 * 相接的缝也取缝坐标：中线恰在两字墨迹边界上，引擎按容差判为贴边不穿字
 * （[insideSpan] 的内缩），±2px 退开反而落进字里。
 */
private fun verticalGapCentres(
    xLo: Float,
    xHi: Float,
    y0: Float,
    y1: Float,
    obstacles: List<Rect>,
): List<Float> {
    val lo = min(y0, y1)
    val hi = max(y0, y1)
    val blocked = obstacles
        .filter { it.bottom > lo + 0.5f && it.top < hi - 0.5f }
        .sortedBy { it.left }
    val out = ArrayList<Float>(4)
    var cursor = xLo
    for (r in blocked) {
        if (r.right <= cursor) continue
        // 相接 / 窄缝也取缝坐标：中线恰在两字墨迹的边界上，量线时按容差
        // 判为贴边不穿字（见 [insideSpan] 的内缩），±2px 退开反而落进字里。
        // 只有已有障碍收尾于 cursor 时，相接才算两字之间的缝；cursor == xLo
        // 的首字左缘不是缝。
        if (r.left > cursor || (r.left >= cursor && cursor > xLo)) {
            val mid = (cursor + r.left) * 0.5f
            if (mid in xLo..xHi) out += mid
        }
        cursor = max(cursor, r.right)
    }
    if (xHi > cursor) out += (cursor + xHi) * 0.5f
    return out
}

/**
 * 正下 / 正上的入口：竖着进**朝框的那条行盒边**，横向优先落在
 * 「批注框与选区（要指的那一行）的横向重叠段」里（引线规则第 1 / 6 条）。
 *
 * 重叠段就是「一条竖线够得着」的范围：框在正下方时它通常把框的中心整个包住，
 * 于是直线一条竖线就解决；斜着靠过去时才退到「靠起点 / 靠末端」的那个字。
 */
private fun arrowBelowEntries(
    bubble: Rect,
    glyph: Rect,
    anchor: Rect,
    box: Rect,
    below: Boolean,
    /** 附近障碍：沿边取点时拿它们的边当候选（贴着字缝、框缝穿出去）。 */
    obstacles: List<Rect> = emptyList(),
    /** 是否允许突破 0.5em 内缩（第一遍走不通时才开，见 [edgePoints]）。 */
    breakoutAllowed: Boolean = false,
    /** 划线标注的禁触带（这一行的墨迹 + 这条线）：可以进得行盒，但停在它外侧。 */
    noTouch: Rect? = null,
    /**
     * 落点允许的横向范围 = **要指的那一行**的选区墨迹（`targetInk` 的并集）。
     *
     * 不许用整条选区的并集（[anchor]）：跨行选区的并集铺满整行，落点会被放行到目标行以外，
     * 真机「霎时里」的引线就是这么落到上一行字缝里的。缺省 = [anchor]（单行选区两者相同）。
     */
    rowInk: Rect = anchor,
): List<ArrowEnd> {
    val y = verticalEntryEdge(box, above = !below, noTouch = noTouch)
    val h = glyph.height
    val inset = max(h * 0.5f, 0.5f)
    val overlap = overlapBand(bubble.left, bubble.right, rowInk.left, rowInk.right, inset)
    val bandA = overlap?.first ?: max(glyph.left, rowInk.left + h * 0.5f)
    val bandB = overlap?.second ?: min(glyph.right, rowInk.right - h * 0.5f)
    // 行盒 = 所选文字的盒子（2026-10-28 定口）：整条边就是选区墨迹的左右两端；
    // 首选区间（框 ∩ 选区各收 0.5em）走不通时，允许突破到这两端（规则第 4 条）。
    val edge = if (below) ARROW_EDGE_BOTTOM else ARROW_EDGE_TOP
    // 竖缝短到画不下箭头时这里不生成入口：那一族整族交给 [routeNoteArrow] 的 `shortGapL`
    // （两段 L，竖段一定落在选区外，见那里的注释）。
    //
    // 入口的 x 先按「能不能从这里竖着一路穿到框」筛一遍（[preferFreeRun]）：夹在字里的
    // 候选再多也穿不过去，真正有用的往往只是某一两个字缝（真机「弹簧」：整行正文挡在中间，
    // 只有「的」「蝴」之间那条缝能竖着下来）。多取一些候选再筛，免得那条缝在按远近截断时
    // 先被挤掉。
    //
    // 候选一律**限制在选区墨迹的横向范围里**（[edgePoints] 的 edgeLo / edgeHi）：引线的入口
    // 就是「指向哪个字」，落到选区外面就变成指着别人的正文了（2026-12-07 真机：一条竖线
    // 落到隔壁批注的高亮上，读者当场指出）。
    val cap = edgePointCap(breakoutAllowed)
    val nearBubble = if (below) bubble.bottom else bubble.top
    val picked = preferFreeRun(
        edgePoints(
            rowInk.left, rowInk.right, bandA, bandB,
            floatArrayOf(bubble.center.x), obstacles, vertical = true,
            breakoutAllowed = breakoutAllowed,
            limit = cap * 3,
        ),
        from = y,
        to = nearBubble,
        obstacles = obstacles,
        vertical = true,
        cap = cap,
    )
    // 窄字缝直接取中点（2026-12-07 真机「弹簧」）：[edgePoints] 的沿边候选是「字边 ± 2px」，
    // 字距只有一两个像素时两边各退 2px 都**跨进隔壁字里**，这条缝就一个候选也没有——缝明明
    // 空着，引线却只能从几十像素外那条宽缝绕过去。缝本身是干净的（两侧各留半个像素，引擎
    // 就判「不穿字」，见 [ARROW_GLYPH_TOL_PX]），所以直接把中点当正常入口，不占突破名额。
    // 0.5em 收角同样管字缝的中点（规则第 4 条）：缝得落在「框 ∩ 选区各收 0.5em」那条带里。
    // 不然选区边上那道标点缝（中点离选区左缘只有四五像素）会被当成入口，箭头看着就是
    // 指着高亮框的边框（2026-12-09 真机「尝试」：竖线落在高亮框的左边框上，而不是
    // 「尝」字中间）。区间外的缝按「突破」处理：第一遍不用，第一遍一条路都没走通时
    // （[breakoutAllowed]）再放进来，跟 [edgePoints] 的 `put` 一个口径。
    val bandLo = min(bandA, bandB) - NOTE_GEOM_EPS
    val bandHi = max(bandA, bandB) + NOTE_GEOM_EPS
    val gaps = verticalGapCentres(rowInk.left, rowInk.right, y, nearBubble, obstacles)
        .filter { g -> breakoutAllowed || (g >= bandLo && g <= bandHi) }
        .filter { g -> picked.none { abs(it.at - g) < 0.5f } }
        .map { g -> ArrowEdgePoint(g, breakout = g < bandLo || g > bandHi) }
    // 「正上 / 正下落在要指的那个字的字心」（2026-12-08 用户定口）：字心排在贴边点前面，
    // 但排在**穿过上一行的字缝**后面——缝本身是空着的，竖线从那儿下来最干净。
    val lo = min(bandA, bandB)
    val hi = max(bandA, bandB)
    val centerX = clampInset(lo, hi, glyph.center.x)
    val rest = picked.filter { abs(it.at - centerX) >= 0.5f }
    val ordered = if (centerX in rowInk.left..rowInk.right && gaps.none { abs(it.at - centerX) < 0.5f }) {
        gaps + ArrowEdgePoint(centerX, breakout = false) + rest
    } else {
        gaps + rest
    }
    return ordered.map { p ->
        arrowEnd(
            edge = edge,
            edgeAt = y,
            at = p.at,
            bandLo = bandLow(p, bandA, bandB),
            bandHi = bandHigh(p, bandA, bandB),
            edgeLo = rowInk.left,
            edgeHi = rowInk.right,
            breakout = p.breakout,
            corner = p.corner,
        )
    }
}

/**
 * 正下 / 正上的出口：从**朝文字那条边**竖着出去（第一段 ⊥ 框边），
 * 沿边落点同样离框角至少 0.5em；再补一条侧边出口——文字横向错开时，
 * 「侧边出去 + 一折竖回文字」比绕回正上方少一段（引线规则第 6 条）。
 */
private fun arrowBelowExits(
    bubble: Rect,
    below: Boolean,
    entry: ArrowEnd,
    em: Float,
    /** 附近障碍：沿边取点时拿它们的边当候选（贴着框缝穿出去）。 */
    obstacles: List<Rect> = emptyList(),
    /** 是否允许突破 0.5em 内缩（第一遍走不通时才开，见 [edgePoints]）。 */
    breakoutAllowed: Boolean = false,
    /** 图形 / 表格 / 别的批注框：沿它们的边取点时退开一点（见 [ARROW_SOLID_CLEAR_EM]）。 */
    solids: List<Rect> = emptyList(),
): List<ArrowEnd> {
    val out = LinkedHashSet<ArrowEnd>()
    val clearPx = arrowSolidClearPx(em, solids)
    val pad = max(if (em > 0f) em * 0.5f else 0f, NOTE_GEOM_EPS)
    val bandXA = bubble.left + pad
    val bandXB = bubble.right - pad
    val bandYA = bubble.top + pad
    val bandYB = bubble.bottom - pad
    val facingY = if (below) bubble.top else bubble.bottom
    // 竖出口：x 候选取几何点（对齐入口 / 框中心 / 障碍边 / 边端），不再按 1/4、3/4 乱试。
    // 出口沿框的上边取点时，只要对齐**入口**（引线规则第 6 条：方向定了就取最短）。
    // 把框中心也当成对齐目标，会让「框心」白占一个候选名额：真机「讨论」（2026-10-30）上边
    // 一长条候选里，离目标最近的那一侧（邻框右边 1545）就这样被 6 个名额挤掉，
    // 引线只好从框的右端（1756）出去，再多走两百多像素才回头。
    for (p in preferFreeRun(
        edgePoints(
            bubble.left, bubble.right, bandXA, bandXB,
            floatArrayOf(entry.point.x), obstacles, vertical = true,
            breakoutAllowed = breakoutAllowed,
            // 先多收一些：见 [preferFreeRun]——名额要留给「真能竖着走上去」的那条缝。
            limit = edgePointCap(breakoutAllowed) * 3,
            solids = solids,
            clearPx = clearPx,
            edgeAt = facingY,
            outward = if (below) -1 else 1,
        ),
        from = facingY,
        to = entry.point.y,
        obstacles = obstacles,
        vertical = true,
        cap = edgePointCap(breakoutAllowed),
    )) {
        out += arrowEnd(
            edge = if (below) ARROW_EDGE_TOP else ARROW_EDGE_BOTTOM,
            edgeAt = facingY,
            at = p.at,
            bandLo = bandLow(p, bandXA, bandXB),
            bandHi = bandHigh(p, bandXA, bandXB),
            edgeLo = bubble.left,
            edgeHi = bubble.right,
            breakout = p.breakout,
            corner = p.corner,
        )
    }
    val sideX = if (bubble.center.x >= entry.point.x) bubble.left else bubble.right
    // 侧边出口（文字横向错开时比绕回正上方少一段）：y 候选同理，同样先让「横着走得过去」的。
    for (p in preferFreeRun(
        edgePoints(
            bubble.top, bubble.bottom, bandYA, bandYB,
            floatArrayOf(entry.point.y, bubble.center.y), obstacles, vertical = false,
            breakoutAllowed = breakoutAllowed,
            limit = edgePointCap(breakoutAllowed) * 3,
            solids = solids,
            clearPx = clearPx,
            edgeAt = sideX,
            outward = if (sideX <= bubble.center.x) -1 else 1,
        ),
        from = sideX,
        to = entry.point.x,
        obstacles = obstacles,
        vertical = false,
        cap = edgePointCap(breakoutAllowed),
    )) {
        out += arrowEnd(
            edge = if (bubble.center.x >= entry.point.x) ARROW_EDGE_LEFT else ARROW_EDGE_RIGHT,
            edgeAt = sideX,
            at = p.at,
            bandLo = bandLow(p, bandYA, bandYB),
            bandHi = bandHigh(p, bandYA, bandYB),
            edgeLo = bubble.top,
            edgeHi = bubble.bottom,
            breakout = p.breakout,
            corner = p.corner,
        )
    }
    return out.toList()
}

/**
 * 一个出口方向上有多少条候选：首次枚举取 6 条，允许突破 0.5em 那一遍放宽一倍
 * （见 [edgePoints] 的说明）。
 */
private fun edgePointCap(breakoutAllowed: Boolean): Int =
    if (breakoutAllowed) ARROW_EDGE_POINT_LIMIT * 2 else ARROW_EDGE_POINT_LIMIT

/**
 * 沿别人的框（图形 / 表格 / 别的批注框）走时退开多少像素：四分之一字（见 [ARROW_SOLID_CLEAR_EM]），
 * 一个字都量不出来时（单测里不给 lineH）退到 4px——总比贴着 2px 强。
 */
private fun arrowSolidClearPx(em: Float, solids: List<Rect>): Float {
    if (solids.isEmpty()) return 0f
    return max(if (em > 0f) em * ARROW_SOLID_CLEAR_EM else 0f, ARROW_EDGE_BREAK_PX * 2f)
}

/**
 * 出口候选按「**这一头竖得上去吗**」（横出口则是横得过去吗）分两档：先排一路不撞东西的，
 * 再排会撞的；同档里保持 [edgePoints] 原有的「离入口近的在前」，最后截到 [cap] 条。
 *
 * 为什么必须这么分（2026-10-30 真机「讨论」）：候选名额只有 6 / 12 条，而页面上的逐字墨迹
 * 能贡献几十条「贴着某个字边」的坐标。按离入口近排序时，紧挨着入口的那一串字边（入口那一行
 * 自己的字）全排前面，可它们**竖不上去**——正下方那条批注框横在中间，从这些 x 出去立刻撞框，
 * 只剩「先横一小步再绕」的 Z 形；真正能用的是框左边那条缝（1545），它离入口远，
 * 却是一路空到目标行的最短起点（引线规则第 6 条：方向定了就取最短的那一头）。
 *
 * 判定取严：贴着障碍边（2px 以内）也算撞，宁可把一条其实能走的位置排到后面，
 * 也不让「看着近、实际堵死」的位置占掉名额。
 */
private fun preferFreeRun(
    points: List<ArrowEdgePoint>,
    /** 这条线的另一端坐标：竖出口传入口的 y，横出口传入口的 x。 */
    from: Float,
    /** 出口所在边的坐标（框的上 / 下边 y，左 / 右边 x）。 */
    to: Float,
    obstacles: List<Rect>,
    vertical: Boolean,
    cap: Int,
): List<ArrowEdgePoint> {
    if (points.size <= cap) return points
    val lo = min(from, to)
    val hi = max(from, to)
    val free = ArrayList<ArrowEdgePoint>(points.size)
    val blocked = ArrayList<ArrowEdgePoint>(points.size)
    for (p in points) {
        val hit = obstacles.any { r ->
            val across = if (vertical) {
                p.at > r.left - ARROW_EDGE_BREAK_PX && p.at < r.right + ARROW_EDGE_BREAK_PX
            } else {
                p.at > r.top - ARROW_EDGE_BREAK_PX && p.at < r.bottom + ARROW_EDGE_BREAK_PX
            }
            val along = if (vertical) {
                r.bottom > lo + 0.5f && r.top < hi - 0.5f
            } else {
                r.right > lo + 0.5f && r.left < hi - 0.5f
            }
            across && along
        }
        if (hit) blocked += p else free += p
    }
    if (free.size >= cap) return free.take(cap)
    return free + blocked.subList(0, min(cap - free.size, blocked.size))
}

/**
 * 两段区间（批注框与选区在某个方向上的投影）的交集，两端各留 [inset]。
 *
 * 交集窄到放不下两个端点（斜靠时只重叠一两个像素）就退回交集的中点；
 * 完全没有交集时返回 null，调用方改用自己的区间。
 */
private fun overlapBand(
    aLo: Float,
    aHi: Float,
    bLo: Float,
    bHi: Float,
    inset: Float,
): Pair<Float, Float>? {
    val lo = max(aLo, bLo)
    val hi = min(aHi, bHi)
    if (hi < lo) return null
    val pad = min(inset, (hi - lo) * 0.45f)
    return (lo + pad) to (hi - pad)
}

/** 把沿边坐标夹进「离两角至少 0.5em」的区间；区间反了就取中点。 */
private fun clampInset(lo: Float, hi: Float, v: Float): Float =
    if (lo >= hi) (lo + hi) * 0.5f else v.coerceIn(lo, hi)

/**
 * 竖着进时箭头停在哪条边上（引线规则第 9 条，2026-10-28 用户定口）：
 *
 * - **高亮标注**（[noTouch] 为 null）：停在**行盒边框**，不得侵入行盒内部。高亮底色画的就是
 *   整行行盒（`decorLineRects` 取 `line.yTop..yBottom`），所以无论批注框在哪一行，竖进端点
 *   都取行盒边；框与行盒叠在一起时宁可让箭头尖被框盖住，也不能让箭头扎进高亮里。
 * - **划线标注**：可以进到行盒内部，但停在「墨迹 + 划线」这条禁触带外侧
 *   [ARROW_NO_TOUCH_GAP_PX]，不得触及下划线或墨迹。落点由禁触带决定、不再夹回行盒：
 *   线画得比行盒还靠下时（行高很紧），箭头就停在行盒外的那条线下方，否则会压到线上。
 */
private fun verticalEntryEdge(
    box: Rect,
    above: Boolean,
    noTouch: Rect? = null,
): Float {
    if (noTouch != null) {
        return if (above) {
            noTouch.top - ARROW_NO_TOUCH_GAP_PX
        } else {
            noTouch.bottom + ARROW_NO_TOUCH_GAP_PX
        }
    }
    return if (above) box.top else box.bottom
}

/**
 * 出边候选（§6.1 / 2026-10-24 用户定口「起点也不一定在中心点」）：
 *
 * 沿**朝目标字的那些边**取点：文字在左就从左边出去、在右就从右边出去、在上 / 下就从上 / 下边出去。
 * 第一个点总与入口对齐（能直接画直线），其余几个让折线有绕行余地。
 */
private fun arrowSideExits(
    entry: ArrowEnd,
    side: NoteSide,
    bubble: Rect,
    glyph: Rect,
    em: Float = 0f,
    /** 附近障碍：沿边取点时拿它们的边当候选（贴着框缝穿出去）。 */
    obstacles: List<Rect> = emptyList(),
    /** 是否允许突破 0.5em 内缩（第一遍走不通时才开，见 [edgePoints]）。 */
    breakoutAllowed: Boolean = false,
    /** 图形 / 表格 / 别的批注框：沿它们的边取点时退开一点（见 [ARROW_SOLID_CLEAR_EM]）。 */
    solids: List<Rect> = emptyList(),
    /**
     * 左右两侧的出口**只取这条高度**：单行标注取框中点、多行批注取离原文最近那一行的中线
     * （2026-12-11 用户定口）。`null` = 沿边取点。上下两条边不受影响。
     */
    sideMidY: Float? = null,
    /**
     * 左右两侧额外补的出线高度：框与原文在同一行、横向错开时，这里是「行间墨迹中线」。
     * 它是一条真正的行间走廊（规则第 3 / 10 条），不是随便贴着框角的位置，第一遍就参与候选。
     */
    extraSideYs: List<Float> = emptyList(),
): List<ArrowEnd> {
    val out = LinkedHashSet<ArrowEnd>()
    val clearPx = arrowSolidClearPx(em, solids)
    val eps = NOTE_GEOM_EPS
    // 起点离框的四个角也至少 0.5em（引线规则第 4 条）：框边的可用区间。
    val pad = if (em > 0f) em * 0.5f else 0f
    val loY = bubble.top + max(pad, eps)
    val hiY = bubble.bottom - max(pad, eps)
    val loX = bubble.left + max(pad, eps)
    val hiX = bubble.right - max(pad, eps)
    // 方向定下来以后「越短越好」（引线规则第 6 条）：出口沿边取点时，唯一的对齐目标是
    // **另一端**（入口）。把框中心也算进对齐目标会把它挤下去——真机「函数体」就是这样：
    // 框中心附近的几条字边占满了候选，离入口最近的那一头（0.5em 区间端头）反而被截掉，
    // 引线只好从框中间出去，白白多走三百多像素。
    val wantY = floatArrayOf(entry.point.y)
    val wantX = floatArrayOf(entry.point.x)
    fun edgeY(x: Float) {
        if (sideMidY != null) {
            // 单行 / 多行批注：左右两侧默认只从指定高度横着出去，不再沿边找「离入口近」的落点。
            val y = sideMidY
            out += arrowEnd(
                edge = if (x <= bubble.center.x) ARROW_EDGE_LEFT else ARROW_EDGE_RIGHT,
                edgeAt = x,
                at = y,
                bandLo = y,
                bandHi = y,
                edgeLo = bubble.top,
                edgeHi = bubble.bottom,
            )
        } else {
            for (p in edgePoints(
                bubble.top, bubble.bottom, loY, hiY, wantY, obstacles, vertical = false,
                breakoutAllowed = breakoutAllowed,
                solids = solids,
                clearPx = clearPx,
                edgeAt = x,
                outward = if (x <= bubble.center.x) -1 else 1,
            )) {
                out += arrowEnd(
                    edge = if (x <= bubble.center.x) ARROW_EDGE_LEFT else ARROW_EDGE_RIGHT,
                    edgeAt = x,
                    at = p.at,
                    bandLo = bandLow(p, loY, hiY),
                    bandHi = bandHigh(p, loY, hiY),
                    edgeLo = bubble.top,
                    edgeHi = bubble.bottom,
                    breakout = p.breakout,
                    corner = p.corner,
                )
            }
        }
        // 行间墨迹中线：框边中点那一小段被中间的字挡住时，从这里横出去才画得出「上横下」。
        // 单行框的整条竖边只有中点落在 0.5em 区间里（框高就是一行），要满足规则第 3 条
        // 就只能取这条走廊——它是**行间空白**，不是随便挑一个贴角的位置，所以按正常候选
        // 参与第一遍，不与「怼在边两头」的突破同档。
        //
        // 指定高度（`sideMidY`）也在时同样要发：多行批注的「最近一行中线」可能正好落在
        // 高亮带里（横段走不过去），真正的走廊在旁边那条行间墨迹中线上。选哪条交给
        // [ArrowPath.betterThan]（都是侧边出线，一折的 L 赢过先横后竖再横的之字形）。
        for (y in extraSideYs) {
            if (y < bubble.top + eps || y > bubble.bottom - eps) continue
            out += arrowEnd(
                edge = if (x <= bubble.center.x) ARROW_EDGE_LEFT else ARROW_EDGE_RIGHT,
                edgeAt = x,
                at = y,
                bandLo = y,
                bandHi = y,
                edgeLo = bubble.top,
                edgeHi = bubble.bottom,
            )
        }
    }
    fun edgeX(y: Float) {
        for (p in edgePoints(
            bubble.left, bubble.right, loX, hiX, wantX, obstacles, vertical = true,
            breakoutAllowed = breakoutAllowed,
            solids = solids,
            clearPx = clearPx,
            edgeAt = y,
            outward = if (y <= bubble.center.y) -1 else 1,
        )) {
            out += arrowEnd(
                edge = if (y <= bubble.center.y) ARROW_EDGE_TOP else ARROW_EDGE_BOTTOM,
                edgeAt = y,
                at = p.at,
                bandLo = bandLow(p, loX, hiX),
                bandHi = bandHigh(p, loX, hiX),
                edgeLo = bubble.left,
                edgeHi = bubble.right,
                breakout = p.breakout,
                corner = p.corner,
            )
        }
    }
    val rightFamily = side.isRightFamily
    // 朝正文的那条竖边：右侧摆法从左边出去，左侧摆法从右边出去。
    if (rightFamily) edgeY(bubble.left) else edgeY(bubble.right)
    // 文字在框上方 / 下方时，也可以直接从框的上边 / 下边竖着出去（对齐就是一条直线）。
    if (glyph.center.y < bubble.top - eps) edgeX(bubble.top)
    if (glyph.center.y > bubble.bottom + eps) edgeX(bubble.bottom)
    // 规则第 3 条「下横上 / 上横下」：左右两侧**同一行**被文字阻隔时，竖着从框的上 / 下边
    // 出去、沿行间横穿、再竖着进目标字。没有这一对出口，候选里只剩「横出 → 竖走 → 横进」
    // 的之字形，画出来就是绕到字外面再折回来（2026-10-25 用户第 2 / 8 条）。
    // 四个角同理：框与原文在同一行（上下沿互相重叠）时，它也算「在字的左右」。
    val sameRow = bubble.top < glyph.bottom - NOTE_GEOM_EPS &&
        bubble.bottom > glyph.top + NOTE_GEOM_EPS
    if (side == NoteSide.RIGHT || side == NoteSide.LEFT || sameRow) {
        edgeX(bubble.top)
        edgeX(bubble.bottom)
    }
    return out.toList()
}

/**
 * 引线的出口（§6.2）——**第一段必须垂直于框边**：
 *
 * - 正右（RIGHT）→ 从**左边**横着出去；
 * - 正左（LEFT）→ 从**右边**横着出去；
 * - 正下（BELOW）→ 从**上边**竖着出去；正上（ABOVE）→ 从**下边**竖着出去。
 *
 * 右下 / 右上以及所有「按布点方向」的批注改由 [arrowSideExits] 沿边取点（起点不再固定在中心），
 * 这里的分支只作兜底；没有布点方向（退化调用）时按几何关系兜底。
 */
private fun arrowExit(
    side: NoteSide?,
    relation: NoteArrowRelation,
    bubble: Rect,
    anchor: Rect,
): ArrowEnd {
    val (loY, hiY) = bandOf(bubble.top + NOTE_GEOM_EPS, bubble.bottom - NOTE_GEOM_EPS)
    val (loX, hiX) = bandOf(bubble.left + NOTE_GEOM_EPS, bubble.right - NOTE_GEOM_EPS)
    val yAt = clampInset(loY, hiY, bubble.center.y)
    val xAt = clampInset(loX, hiX, bubble.center.x)
    return when (side) {
        // 右下 / 右上 / 左下 / 左上：从**朝正文那条竖边**横着出去，再 90° 竖回文字。
        NoteSide.BELOW_RIGHT, NoteSide.ABOVE_RIGHT, NoteSide.RIGHT ->
            ArrowEnd(
                Offset(bubble.left, yAt), horizontal = true, lo = loY, hi = hiY,
                edgeLo = bubble.top, edgeHi = bubble.bottom,
            )
        NoteSide.BELOW_LEFT, NoteSide.ABOVE_LEFT, NoteSide.LEFT ->
            ArrowEnd(
                Offset(bubble.right, yAt), horizontal = true, lo = loY, hi = hiY,
                edgeLo = bubble.top, edgeHi = bubble.bottom,
            )
        NoteSide.BELOW -> ArrowEnd(
            Offset(xAt, bubble.top), horizontal = false, lo = loX, hi = hiX,
            edgeLo = bubble.left, edgeHi = bubble.right,
        )
        NoteSide.ABOVE -> ArrowEnd(
            Offset(xAt, bubble.bottom), horizontal = false, lo = loX, hi = hiX,
            edgeLo = bubble.left, edgeHi = bubble.right,
        )
        null, NoteSide.OTHER -> when (relation) {
            NoteArrowRelation.RIGHT -> ArrowEnd(
                Offset(bubble.left, yAt), true, loY, hiY, bubble.top, bubble.bottom,
            )
            NoteArrowRelation.LEFT -> ArrowEnd(
                Offset(bubble.right, yAt), true, loY, hiY, bubble.top, bubble.bottom,
            )
            NoteArrowRelation.ABOVE -> ArrowEnd(
                Offset(xAt, bubble.bottom), false, loX, hiX, bubble.left, bubble.right,
            )
            NoteArrowRelation.BELOW -> ArrowEnd(
                Offset(xAt, bubble.top), false, loX, hiX, bubble.left, bubble.right,
            )
            // 斜靠：竖直方向先分开就先竖着出去，否则横着出去。
            NoteArrowRelation.SIDE -> if (anchor.bottom <= bubble.top || anchor.top >= bubble.bottom) {
                val up = anchor.bottom <= bubble.top
                ArrowEnd(
                    Offset(xAt, if (up) bubble.top else bubble.bottom), false, loX, hiX,
                    bubble.left, bubble.right,
                )
            } else {
                val leftward = anchor.right <= bubble.left
                ArrowEnd(
                    Offset(if (leftward) bubble.left else bubble.right, yAt), true, loY, hiY,
                    bubble.top, bubble.bottom,
                )
            }
        }
    }
}

/**
 * 引线末端落在文字框的哪条边上（§6.2 第 3 条：**最后一段必须垂直于文字框边**）：
 * 正右 / 正左 → 横着进（末段横线）；正下 / 正上 / 右下 / 右上 → 竖着进（末段竖线）。
 */
private fun arrowEntryHorizontal(side: NoteSide?, bubble: Rect, glyph: Rect): Boolean =
    when (side) {
        NoteSide.RIGHT, NoteSide.LEFT -> true
        NoteSide.BELOW, NoteSide.ABOVE,
        NoteSide.BELOW_RIGHT, NoteSide.ABOVE_RIGHT,
        NoteSide.BELOW_LEFT, NoteSide.ABOVE_LEFT -> false
        // 退化调用按几何：上下分开就竖着进，否则横着进。
        null, NoteSide.OTHER -> !(glyph.bottom <= bubble.top || glyph.top >= bubble.bottom)
    }

/**
 * 末端点的候选：都要落在文字框朝框的那条边上（竖进取底 / 顶边，横进取右 / 左边）。
 *
 * 第一个候选是「与出口对齐」的那个点——两端正好对齐时就是一条直线；后面几个让折线有左右挪动的余地。
 * 右下 / 右上已由 [arrowSideEntries] 接管（指向终点，不再固定最左字），这里只服务正下 / 正上 / 退化调用。
 */
private fun arrowEntries(
    bubble: Rect,
    glyph: Rect,
    box: Rect,
    exit: ArrowEnd,
    horizontal: Boolean,
    /** 附近障碍：沿边取点时拿它们的边当候选（贴着字缝穿出去）。 */
    obstacles: List<Rect> = emptyList(),
    /** 是否允许突破 0.5em 内缩（第一遍走不通时才开，见 [edgePoints]）。 */
    breakoutAllowed: Boolean = false,
    /** 划线标注的禁触带（这一行的墨迹 + 这条线）：竖着进时停在它外侧。 */
    noTouch: Rect? = null,
): List<ArrowEnd> {
    val h = glyph.height
    if (horizontal) {
        // 横进的 y 夹在字身中部，碰不到字下方的划线，x 仍停在字墨迹的边上。
        val x = if (glyph.center.x <= bubble.center.x) glyph.right else glyph.left
        val bandA = glyph.top + h * 0.5f
        val bandB = glyph.bottom - h * 0.5f
        // 端点落在哪条边：落在右边就是「从右边进」，别按 x 跟中心比（那样正好反了）。
        val edge = if (x >= glyph.center.x) ARROW_EDGE_RIGHT else ARROW_EDGE_LEFT
        return edgePoints(
            glyph.top, glyph.bottom, bandA, bandB,
            floatArrayOf(exit.point.y), obstacles, vertical = false,
            breakoutAllowed = breakoutAllowed,
        ).map { p ->
            arrowEnd(
                edge = edge,
                edgeAt = x,
                at = p.at,
                bandLo = bandLow(p, bandA, bandB),
                bandHi = bandHigh(p, bandA, bandB),
                edgeLo = glyph.top,
                edgeHi = glyph.bottom,
                breakout = p.breakout,
                corner = p.corner,
            )
        }
    }
    val above = glyph.center.y > bubble.center.y
    val y = verticalEntryEdge(box, above = above, noTouch = noTouch)
    val edge = if (above) ARROW_EDGE_TOP else ARROW_EDGE_BOTTOM
    val bandA = glyph.left + h * 0.5f
    val bandB = glyph.right - h * 0.5f
    return edgePoints(
        glyph.left, glyph.right, bandA, bandB,
        floatArrayOf(exit.point.x), obstacles, vertical = true,
        breakoutAllowed = breakoutAllowed,
    ).map { p ->
        arrowEnd(
            edge = edge,
            edgeAt = y,
            at = p.at,
            bandLo = bandLow(p, bandA, bandB),
            bandHi = bandHigh(p, bandA, bandB),
            edgeLo = glyph.left,
            edgeHi = glyph.right,
            breakout = p.breakout,
            corner = p.corner,
        )
    }
}

/**
 * 折线是否守规矩：**只有横竖段**，第一段垂直于框边（[exitHorizontal]）、
 * 最后一段垂直于文字框边（[entryHorizontal]）。
 *
 * 传进来的顶点必须已经去过零长段与共线拐点（[simplifyInto]）：这里不再化简一遍，
 * 免得每条候选多扫一次数组。
 */
private fun orthogonalShaped(
    xs: FloatArray,
    ys: FloatArray,
    n: Int,
    exitHorizontal: Boolean,
    entryHorizontal: Boolean,
): Boolean {
    if (n < 2) return false
    val firstAlong = if (exitHorizontal) {
        abs(ys[0] - ys[1]) < 0.01f && abs(xs[0] - xs[1]) > 0.01f
    } else {
        abs(xs[0] - xs[1]) < 0.01f && abs(ys[0] - ys[1]) > 0.01f
    }
    if (!firstAlong) return false
    val lastAlong = if (entryHorizontal) {
        abs(ys[n - 2] - ys[n - 1]) < 0.01f && abs(xs[n - 2] - xs[n - 1]) > 0.01f
    } else {
        abs(xs[n - 2] - xs[n - 1]) < 0.01f && abs(ys[n - 2] - ys[n - 1]) > 0.01f
    }
    if (!lastAlong) return false
    for (i in 1 until n) {
        if (abs(xs[i] - xs[i - 1]) >= 0.01f && abs(ys[i] - ys[i - 1]) >= 0.01f) return false
    }
    return true
}

/**
 * 端点方向：第一段必须从框边**朝外**走，最后一段必须从边**外侧**进。
 *
 * 只验「垂直框边」还不够：从行盒内部往上折也能满足垂直，画出来就是箭头倒着指回行间
 * （真机「使用 val」引线，2026-10-26）。方向不对的候选直接不采用。
 */
private fun endpointsOutward(
    xs: FloatArray,
    ys: FloatArray,
    n: Int,
    exitEdge: Int,
    entryEdge: Int,
): Boolean {
    if (n < 2) return false
    val leaves = when (exitEdge) {
        ARROW_EDGE_LEFT -> xs[1] < xs[0] - 0.01f
        ARROW_EDGE_RIGHT -> xs[1] > xs[0] + 0.01f
        ARROW_EDGE_TOP -> ys[1] < ys[0] - 0.01f
        ARROW_EDGE_BOTTOM -> ys[1] > ys[0] + 0.01f
        else -> true
    }
    if (!leaves) return false
    return when (entryEdge) {
        ARROW_EDGE_LEFT -> xs[n - 2] < xs[n - 1] - 0.01f
        ARROW_EDGE_RIGHT -> xs[n - 2] > xs[n - 1] + 0.01f
        ARROW_EDGE_TOP -> ys[n - 2] < ys[n - 1] - 0.01f
        ARROW_EDGE_BOTTOM -> ys[n - 2] > ys[n - 1] + 0.01f
        else -> true
    }
}

/**
 * 正交折线的候选（§6.2）：[bends] = 1 试两个拐点，2 试横 / 纵各一条折点坐标，
 * 3 试两条折点坐标的四种组合，4 只试「绕开一整条竖带 / 横带」的两族（坐标只取前三个）。
 *
 * 折点坐标取自两端与附近障碍的四边（外扩 [ARROW_BEND_CLEARANCE_PX]），按离中点由近到远取前几个，
 * 近的更容易凑出短路径；两端中点补在最后。返回顺序固定，同一输入结果恒定。
 *
 * 一次取全部候选（测试与排查用）；路由热路径走 [emitElbowRoutes] 逐条吐。
 */
internal fun noteElbowRoutes(
    start: Offset,
    end: Offset,
    obstacles: List<Rect> = emptyList(),
    bends: Int = 1,
    /** 额外的候选 y 坐标（通常是相邻两行墨迹的中线）：排在前面，优先被取到。 */
    extraYs: List<Float> = emptyList(),
): List<List<Offset>> {
    val out = ArrayList<List<Offset>>()
    emitElbowRoutes(
        start = start,
        end = end,
        obstacleRects = obstacles,
        bends = bends,
        extraYs = extraYs,
        px = FloatArray(ARROW_ROUTE_MAX_POINTS),
        py = FloatArray(ARROW_ROUTE_MAX_POINTS),
    ) { xs, ys, n ->
        out += List(n) { Offset(xs[it], ys[it]) }
    }
    return out
}

/**
 * 折线候选的**生成器内核**：一条一条写进 [px] / [py]（[emit] 拿到点数 [n]），不等整批建成
 * 点列表再量。
 *
 * 为什么这么做：一页九条批注最贵的一步就是引线，一对端点在 4 折档上就有三百来条候选。
 * 先建成「几百个点列表」再逐条量，等于给每一对端点白扔一大堆马上作废的对象；
 * 真机（ART）上没有 JVM 那种逃逸分析兜底，这些短命对象最后都落在 GC 上。
 *
 * 顺序与 [noteElbowRoutes] 完全一致（同一输入逐条同序），所以选择结果不变。
 */
private inline fun emitElbowRoutes(
    start: Offset,
    end: Offset,
    obstacleRects: List<Rect>,
    bends: Int,
    extraYs: List<Float>,
    px: FloatArray,
    py: FloatArray,
    /** 横段折点（ys）能用的障碍边：缺省与 [obstacleRects] 相同，热路径传「不含文字墨迹」的那份。 */
    bendRects: List<Rect> = obstacleRects,
    /**
     * 首段 / 末段必须是横段还是竖段（[ARROW_NEED_HORIZONTAL] / [ARROW_NEED_VERTICAL] /
     * [ARROW_NEED_ANY] = 未知，不做预筛）。见 [arrowEndAllowed]。
     */
    firstNeed: Int = ARROW_NEED_ANY,
    lastNeed: Int = ARROW_NEED_ANY,
    /** 首 / 末段必须朝哪边（[arrowOutwardSign]）：与 [endpointsOutward] 同一条判据，提前剔掉反方向的折点。 */
    exitSign: Int = 0,
    entrySign: Int = 0,
    /**
     * 折点坐标基池（不含端点、只预排序）：给了就只把两个端点按序并入再线性去重，
     * 不再全量重排（见 [ArrowBendPool]）；null = 按旧口径现场建池。
     */
    pool: ArrowBendPool? = null,
    /** 折点坐标池的暂存区：一条批注只建一次，热路径不再每次生成都新开两个数组。 */
    scratch: ArrowElbowScratch = ArrowElbowScratch(obstacleRects.size),
    emit: (FloatArray, FloatArray, Int) -> Unit,
) {
    if (bends !in 1..ARROW_MAX_BENDS) return
    val needX = if (pool != null) pool.xn + 2 else obstacleRects.size * 2 + 2
    val needY = if (pool != null) pool.yn + 2 else bendRects.size * 2 + 2
    val xs = if (scratch.xs.size >= needX) {
        scratch.xs
    } else {
        FloatArray(needX)
    }
    val ys = if (scratch.ys.size >= needY) {
        scratch.ys
    } else {
        FloatArray(needY)
    }
    var xn = 0
    var yn = 0
    if (pool != null) {
        // 端点按序并入基池再线性去重：合并结果与旧口径「端点+障碍边全量排序」逐值同序
        // （见 [ArrowBendPool] 的等价性），候选序不变。
        for (i in 0 until pool.xn) xs[i] = pool.xs[i]
        xn = pool.xn
        xn = insertSortedFloat(xs, xn, start.x)
        xn = insertSortedFloat(xs, xn, end.x)
        for (i in 0 until pool.yn) ys[i] = pool.ys[i]
        yn = pool.yn
        yn = insertSortedFloat(ys, yn, start.y)
        yn = insertSortedFloat(ys, yn, end.y)
        xn = uniqueFloats(xs, xn)
        yn = uniqueFloats(ys, yn)
    } else {
        xs[xn++] = start.x
        xs[xn++] = end.x
        ys[yn++] = start.y
        ys[yn++] = end.y
        for (r in obstacleRects) {
            xs[xn++] = r.left - ARROW_BEND_CLEARANCE_PX
            xs[xn++] = r.right + ARROW_BEND_CLEARANCE_PX
        }
        for (r in bendRects) {
            ys[yn++] = r.top - ARROW_BEND_CLEARANCE_PX
            ys[yn++] = r.bottom + ARROW_BEND_CLEARANCE_PX
        }
        // 折点坐标的候选池：横向（竖带用）与纵向（横带用）各一层。
        // 先就地把坐标排好序、去掉 0.5px 以内的重号，之后每次「取离中点最近的几个」
        // 只要二分定位 + 两头往外扩 —— 否则一页要在这几个小数组上比上千万次（真机上真能吃掉几十毫秒）。
        xs.sort(0, xn)
        ys.sort(0, yn)
        xn = uniqueFloats(xs, xn)
        yn = uniqueFloats(ys, yn)
    }
    val bendXs = scratch.bendXs
    var bendXn = pickCoords(xs, xn, (start.x + end.x) * 0.5f, bendXs, ARROW_MAX_BEND_COORDS)
    // 纵向候选：行间中线排在前面（优先被取到），再补「离中点最近的坐标」，最后是两端中点。
    val bendYs = scratch.bendYs
    var bendYn = 0
    for (y in extraYs) {
        if (bendYn >= ARROW_GAP_MID_LIMIT) break
        bendYs[bendYn++] = y
    }
    val pickedYs = scratch.pickedYs
    val pickedYn = pickCoords(ys, yn, (start.y + end.y) * 0.5f, pickedYs)
    for (i in 0 until pickedYn) {
        val v = pickedYs[i]
        var dup = false
        for (j in 0 until bendYn) {
            if (bendYs[j] == v) {
                dup = true
                break
            }
        }
        if (!dup) bendYs[bendYn++] = v
    }
    // 两端都不在障碍边上时（比如空地上折一次），中线坐标是唯一能同时满足「首末段垂直」的落点，
    // 所以补在最后：不抢前面候选的先后，只在它们都不通时才用上。
    val midX = (start.x + end.x) * 0.5f
    val midY = (start.y + end.y) * 0.5f
    if (abs(start.x - end.x) > 0.01f) {
        var hasMidX = false
        for (i in 0 until bendXn) {
            if (abs(bendXs[i] - midX) <= 0.5f) {
                hasMidX = true
                break
            }
        }
        if (!hasMidX) bendXs[bendXn++] = midX
    }
    if (abs(start.y - end.y) > 0.01f) {
        var hasMidY = false
        for (i in 0 until bendYn) {
            if (abs(bendYs[i] - midY) <= 0.5f) {
                hasMidY = true
                break
            }
        }
        if (!hasMidY) bendYs[bendYn++] = midY
    }
    // 每一档折数都试「横先手（x 池）/ 竖先手（y 池）」两种模板；每一端能否用这一档的
    // 模板，由 [arrowEndAllowed] 按「这段是横是竖」提前判掉（详见那边的注释）。
    when (bends) {
        1 -> {
            // H,V：首段 x 从起点走到终点，末段 y 从起点走到终点。
            if (arrowEndAllowed(end.x, start.x, exitSign, true, firstNeed) &&
                arrowEndAllowed(start.y, end.y, entrySign, false, lastNeed)
            ) {
                emitPoints(
                    px, py, 3,
                    start.x, start.y, end.x, start.y, end.x, end.y,
                    0f, 0f, 0f, 0f, 0f, 0f, emit,
                )
            }
            // V,H：判据刚好换轴。
            if (arrowEndAllowed(end.y, start.y, exitSign, false, firstNeed) &&
                arrowEndAllowed(start.x, end.x, entrySign, true, lastNeed)
            ) {
                emitPoints(
                    px, py, 3,
                    start.x, start.y, start.x, end.y, end.x, end.y,
                    0f, 0f, 0f, 0f, 0f, 0f, emit,
                )
            }
        }
        2 -> {
            for (i in 0 until bendXn) {
                val x = bendXs[i]
                // 两个端点都在 x 上：首段朝框外、末段朝字外，同一个折点必须同时满足。
                if (!arrowEndAllowed(x, start.x, exitSign, true, firstNeed)) continue
                if (!arrowEndAllowed(x, end.x, entrySign, true, lastNeed)) continue
                emitPoints(
                    px, py, 4,
                    start.x, start.y, x, start.y, x, end.y, end.x, end.y,
                    0f, 0f, 0f, 0f, emit,
                )
            }
            for (i in 0 until bendYn) {
                val y = bendYs[i]
                if (!arrowEndAllowed(y, start.y, exitSign, false, firstNeed)) continue
                if (!arrowEndAllowed(y, end.y, entrySign, false, lastNeed)) continue
                emitPoints(
                    px, py, 4,
                    start.x, start.y, start.x, y, end.x, y, end.x, end.y,
                    0f, 0f, 0f, 0f, emit,
                )
            }
        }
        3 -> for (i in 0 until bendXn) {
            val x = bendXs[i]
            val firstX = arrowEndAllowed(x, start.x, exitSign, true, firstNeed)
            val lastX = arrowEndAllowed(x, end.x, entrySign, true, lastNeed)
            for (j in 0 until bendYn) {
                val y = bendYs[j]
                // H,V,H,V / V,H,V,H：首段与末段不在同一根轴上，两个判据各管一头。
                if (firstX && arrowEndAllowed(y, end.y, entrySign, false, lastNeed)) {
                    emitPoints(
                        px, py, 5,
                        start.x, start.y, x, start.y, x, y, end.x, y, end.x, end.y,
                        0f, 0f, emit,
                    )
                }
                if (arrowEndAllowed(y, start.y, exitSign, false, firstNeed) && lastX) {
                    emitPoints(
                        px, py, 5,
                        start.x, start.y, start.x, y, x, y, x, end.y, end.x, end.y,
                        0f, 0f, emit,
                    )
                }
            }
        }
        // 四折只做「绕开一整条竖带 / 横带」两种模板：两臂各一个自由坐标，够绕过图形与表格。
        // 竖 / 横那个「跨过去」的坐标取全部候选（绕过整块图形靠的就是它）；两臂的坐标则分别
        // **贴着起点 / 终点那一侧取**——只取离中点最近的几个会漏掉「先横到障碍之外、再竖过去」
        // 的那一对（真机第 5/6 条：从两行字之间横穿的绕行正是这种形状）。
        else -> {
            val xsFromStart = scratch.xsFromStart
            val xsFromEnd = scratch.xsFromEnd
            val ysFromStart = scratch.ysFromStart
            val ysFromEnd = scratch.ysFromEnd
            val xsn = pickCoords(xs, xn, start.x, xsFromStart)
            val xen = pickCoords(xs, xn, end.x, xsFromEnd)
            val ysn = pickCoords(ys, yn, start.y, ysFromStart)
            val yen = pickCoords(ys, yn, end.y, ysFromEnd)
            for (i in 0 until xsn) {
                val x1 = xsFromStart[i]
                // 两臂分别贴着起点 / 终点那一侧：反方向的那一整排循环直接跳过。
                if (!arrowEndAllowed(x1, start.x, exitSign, true, firstNeed)) continue
                for (j in 0 until xen) {
                    val x2 = xsFromEnd[j]
                    if (!arrowEndAllowed(x2, end.x, entrySign, true, lastNeed)) continue
                    for (k in 0 until bendYn) {
                        val y = bendYs[k]
                        emitPoints(
                            px, py, 6,
                            start.x, start.y, x1, start.y, x1, y, x2, y, x2, end.y, end.x, end.y,
                            emit,
                        )
                    }
                }
            }
            for (i in 0 until ysn) {
                val y1 = ysFromStart[i]
                if (!arrowEndAllowed(y1, start.y, exitSign, false, firstNeed)) continue
                for (j in 0 until yen) {
                    val y2 = ysFromEnd[j]
                    if (!arrowEndAllowed(y2, end.y, entrySign, false, lastNeed)) continue
                    for (k in 0 until bendXn) {
                        val x = bendXs[k]
                        emitPoints(
                            px, py, 6,
                            start.x, start.y, start.x, y1, x, y1, x, y2, end.x, y2, end.x, end.y,
                            emit,
                        )
                    }
                }
            }
        }
    }
}

/** 把一条折线写进暂存数组并交给 [emit]：顶点数最多 6（4 折），没用的坐标填 0。 */
private inline fun emitPoints(
    px: FloatArray,
    py: FloatArray,
    n: Int,
    x0: Float, y0: Float,
    x1: Float, y1: Float,
    x2: Float, y2: Float,
    x3: Float, y3: Float,
    x4: Float, y4: Float,
    x5: Float, y5: Float,
    emit: (FloatArray, FloatArray, Int) -> Unit,
) {
    px[0] = x0
    py[0] = y0
    px[1] = x1
    py[1] = y1
    px[2] = x2
    py[2] = y2
    if (n > 3) {
        px[3] = x3
        py[3] = y3
    }
    if (n > 4) {
        px[4] = x4
        py[4] = y4
    }
    if (n > 5) {
        px[5] = x5
        py[5] = y5
    }
    emit(px, py, n)
}

/**
 * 按离 [mid] 由近到远取至多 [limit] 个坐标，写进 [out]。
 *
 * [values] 的前 [count] 个必须**已升序、且两两相差超过 0.5px**（[emitElbowRoutes] 入口就排好去重了）：
 * 于是「取最近的几个」只要二分找到 mid 落点，再像归并那样从两头往外扩。全程不分配、也不装箱。
 */
private fun pickCoords(
    values: FloatArray,
    count: Int,
    mid: Float,
    out: FloatArray,
    limit: Int = out.size,
): Int {
    if (count <= 0) return 0
    var lo = 0
    var hi = count
    while (lo < hi) {
        val m = (lo + hi) ushr 1
        if (values[m] < mid) lo = m + 1 else hi = m
    }
    var left = lo - 1
    var right = lo
    var picked = 0
    val cap = min(limit, out.size)
    while (picked < cap && (left >= 0 || right < count)) {
        val takeLeft = if (left < 0) {
            false
        } else if (right >= count) {
            true
        } else {
            abs(values[left] - mid) <= abs(values[right] - mid)
        }
        out[picked++] = if (takeLeft) values[left--] else values[right++]
    }
    return picked
}

/** 就地去掉 0.5px 以内的重号（输入已升序），返回剩下的个数。 */
private fun uniqueFloats(values: FloatArray, count: Int): Int {
    var n = 0
    for (i in 0 until count) {
        if (n > 0 && abs(values[i] - values[n - 1]) <= 0.5f) continue
        values[n++] = values[i]
    }
    return n
}


/**
 * 引线形状名次（规则第 1 / 2 / 3 / 6 条）：0 单段直线 → 1 首选折法 → 2 次选折法 → 3 其它。
 *
 * - **单段直线**（规则第 1 条）永远第一；
 * - **一折的 L 形**（规则第 2 条）是「首选折法」：斜向摆法本来就要它，正右 / 正左
 *   被挤得对不齐时也是它最短；
 * - **左右两侧**被字挡住时的「下横上 / 上横下」（竖出 → 行间横穿 → 竖进，规则第 3 条）
 *   也归首选：它跨过的是行间空白，而不是贴着字边抹过去；
 * - 其余两折归次选。首选与次选之间还按折数决胜（[ArrowPath.betterThan]），
 *   所以没有文字阻隔时，一折的 L 形压过两折的「下横上」。
 */
private fun arrowForm(
    side: NoteSide?,
    count: Int,
    firstVertical: Boolean,
    lastVertical: Boolean,
    /** 横穿那一段落在行盒里（不是走在两行中间，见 [measureArrowRoute]）。 */
    insideLine: Boolean = false,
    /** 末折短到画不下箭头、画出来会被省掉（见 [measureArrowRoute] 的 `hideTail`）。 */
    lostTail: Boolean = false,
): Int {
    // 左右两侧；四个角也算「在字的左右」——只有判断「横线是不是贴着字头走」时用得上。
    val beside = side == NoteSide.RIGHT || side == NoteSide.LEFT
    val besideOrCorner = beside || side.isCornerFamily
    // 一条**横着贴字头**的直线不算首选：它停在字的上边，指不出上下关系
    // （真机「变化」：框在行末右边，直线正好压在「呢？】」字头上）。
    if (count <= 2) {
        return if (besideOrCorner && insideLine) ARROW_FORM_OTHER else ARROW_FORM_STRAIGHT
    }
    val bends = count - 2
    return when {
        // 左右侧、与原文几乎同一水平线的批注：横段贴着行盒走时，上下两截竖线只剩一两像素，
        // 读者看到的是「一条横线抹过字头」（2026-12-07 用户，真机「变化」）。这种形状排到
        // 后备档，让「竖出 → 行间横穿 → 竖进」的两折（首选折法）赢它。
        besideOrCorner && insideLine -> ARROW_FORM_OTHER
        // 左右侧、末折画不下被省掉：箭头落在两行之间的空白里，既不贴字也不指字
        // （真机「变化」：横线走在行盒下方，末折只剩 11px 被省掉，箭头悬在空白中）。
        // 这种形状同样排后备档——宁可多一折，也要让末段竖着落到行盒边上。
        beside && lostTail -> ARROW_FORM_OTHER
        // 正上 / 正下：以横线收尾只可能是「末折短到画不下箭头被省掉」留下的横截
        // （真机「弹簧」：框在上面、竖段只剩十来像素，最后画成一根横线戳在字边）。
        // 那一截指不出上下关系，排到后备档，让「横段挪高、竖段画得下」的正常 L 赢它。
        bends == 1 && (side == NoteSide.ABOVE || side == NoteSide.BELOW) && !lastVertical ->
            ARROW_FORM_OTHER
        bends == 1 -> ARROW_FORM_FIRST
        beside && bends == 2 && firstVertical && lastVertical -> ARROW_FORM_FIRST
        bends == 2 -> ARROW_FORM_SECOND
        else -> ARROW_FORM_OTHER
    }
}

/**
 * 这条候选还有没有可能赢过 [best]（只看顶点就能判的那几项）。
 *
 * 判据顺序是「交叉 → 形状名次 → 折数 → 穿字量 → 更短 → 贴字 → 是否突破 → 候选顺序」，
 * 交叉数要靠障碍才知道，所以这里只在**形状名次已经更差、或形状相同而折数不少**时
 * 用「两端直线距离」当长度下界判死它：路径长度永远不小于两端直线距离。
 *
 * 结果严格保守（返回 false 就一定赢不了），所以跳过量测不改变选择结果。
 */
private fun canStillWin(
    xs: FloatArray,
    ys: FloatArray,
    count: Int,
    best: ArrowPath,
    side: NoteSide?,
    /** 末段短于这个长度时会被删掉（规则第 11 条）：形状按删掉以后算，与实测口径一致。 */
    shortTail: Float = 0f,
): Boolean {
    if (count < 2) return false
    // 「贴别人的框」（[ArrowPath.grip]）排在长度前面：只要现有最优还贴着谁，一条更长但离得开的
    // 候选就有可能赢，此时不能拿长度把它判死。
    if (best.grip > 0f) return true
    // 现有最优还是「横着贴字头」的那条时同理：任何竖着落到原文上的走法都能翻盘，
    // 不能拿长度把它判死（2026-12-07「变化」）。
    if (best.flatOverHead) return true
    // 形状事实与实测共用 [arrowShapeOf]：口径不一致时这里会把该量的候选提前判死。
    // 不传 `lineBand`：这一关卡只用到「形状 / 折数 / 可画」，横着贴字头那项在 [best.flatOverHead]
    // 那里已经整体放行过（它排在形状之前）。
    val shape = arrowShapeOf(xs, ys, count, side, shortTail, lineBand = null)
    // 看得见箭头比形状 / 折数更靠前：现有最优看不见箭头时，任何画得出来的候选都能翻盘。
    if (shape.drawable != best.drawable) return shape.drawable
    val form = shape.form
    val bends = shape.bends
    if (form < best.form) return true
    if (form == best.form && bends < best.bends) return true
    val dx = xs[count - 1] - xs[0]
    val dy = ys[count - 1] - ys[0]
    val limit = best.length + 0.5f
    return dx * dx + dy * dy <= limit * limit
}

/** 候选路径的实测次数（真机排查用：一页引线慢的时候先看这个数）。 */
internal var noteArrowRouteTries: Int = 0

/**
 * 空白表的空间网格：列 / 带空白查询（[noteCandidates] 的 columnRects / bandRects）原先每次调用
 * 都整表过滤（真机一页 1576 次调用、579ms），切格后查询只扫与查询带相交的格子。
 *
 * 建格时每个矩形进它碰到的**所有**格子；查询返回「与给定纵向带相交（且可选含给定横坐标）」的
 * 全部矩形下标——是精确判据答案的**超集**，调用方仍原样跑原判据，输出与整表扫描逐字相同。
 * 返回下标按原表序排好，让下游的稳定排序 / 取最值与旧顺序逐字一致。
 *
 * **索引与查询壳分离**（2026-12-12 真机实测）：62 块空白建格一次 ~25ms（解释执行 + 装箱
 * HashMap），而布点逐条批注各调一次 [noteCandidates]——逐次建格会堆成墙钟里不可忽略
 * 的一块（一页 9 条批注就是 9 次）。空白表一页内不变：本索引**每页建一次**、所有调用
 * 共享只读；每次调用另建轻量的 [FreeRectGrid] 查询壳（只带查询缓存与去重戳）。
 */
internal class FreeRectIndex(val rects: List<Rect>, val cellPx: Float = 256f) {
    /** 纵行带 → 落进该带的矩形下标。 */
    val rowBands = HashMap<Int, ArrayList<Int>>()

    /** （行带, 列）→ 落进该格的矩形下标。 */
    val bandCols = HashMap<Long, ArrayList<Int>>()

    init {
        for ((idx, f) in rects.withIndex()) {
            val r0 = kotlin.math.floor(f.top / cellPx).toInt()
            val r1 = kotlin.math.floor(f.bottom / cellPx).toInt()
            val c0 = kotlin.math.floor(f.left / cellPx).toInt()
            val c1 = kotlin.math.floor(f.right / cellPx).toInt()
            for (r in r0..r1) {
                (rowBands.getOrPut(r) { ArrayList(4) }).add(idx)
                for (c in c0..c1) {
                    (bandCols.getOrPut((r.toLong() shl 32) or (c.toLong() and 0xFFFFFFFFL)) {
                        ArrayList(4)
                    }).add(idx)
                }
            }
        }
    }
}

/**
 * 逐次调用的查询壳：格子索引（[FreeRectIndex]）共享只读，查询缓存与去重戳每实例独立——
 * 逐条并行生成时可变状态不跨条共享。构造成本只有一个 [IntArray]。
 */
internal class FreeRectGrid(index: FreeRectIndex) {
    private val cellIndex = index
    private val all: List<Rect> = index.rects
    private val cellPx: Float = index.cellPx
    private val stamp = IntArray(all.size)
    private var querySeq = 0

    /**
     * 带空白查询的缓存：键 = (below, y 位模式)。查询条件里没有 xHint（它只是取位提示），
     * 同一条带被三个 xHint 变体与同行不同环反复问 —— 只问第一次。
     * [marginY] 在一页内恒定（度量随版面），不进键。查询壳逐次调用自建（一条批注 = 一次调用），
     * 缓存只在一次调用内共享。
     */
    private val bandPools = HashMap<Boolean, HashMap<Int, List<Rect>>>()

    /** 列空白的纵向池缓存：键 = (行上缘位模式, 行下缘位模式)。x 过滤与取位留给调用方。 */
    private val rowPools = HashMap<Long, List<Rect>>()

    /** 与纵向带 [y - marginY]..[y + marginY] 相交的空白（[below] 只影响后续取位，不影响池）。 */
    fun bandPool(y: Float, below: Boolean, marginY: Float): List<Rect> {
        val byY = bandPools.getOrPut(below) { HashMap() }
        byY[y.toRawBits()]?.let { return it }
        val out = ArrayList<Rect>()
        for (idx in query(y - marginY - NOTE_GEOM_EPS, y + marginY + NOTE_GEOM_EPS)) {
            val f = all[idx]
            if (y >= f.top - marginY - NOTE_GEOM_EPS && y <= f.bottom + marginY + NOTE_GEOM_EPS) {
                out.add(f)
            }
        }
        byY[y.toRawBits()] = out
        return out
    }

    /** 与行盒 [rowTop]..[rowBottom] 纵向相交的空白；横向含不含 [x] 由调用方再过滤。 */
    fun rowPool(rowTop: Float, rowBottom: Float): List<Rect> {
        val key = (rowTop.toRawBits().toLong() shl 32) or
            (rowBottom.toRawBits().toLong() and 0xFFFFFFFFL)
        rowPools[key]?.let { return it }
        val out = ArrayList<Rect>()
        for (idx in query(rowTop, rowBottom)) {
            val f = all[idx]
            if (f.top < rowBottom - NOTE_GEOM_EPS && f.bottom > rowTop + NOTE_GEOM_EPS) out.add(f)
        }
        rowPools[key] = out
        return out
    }

    /** 与纵向带 [top]..[bottom] 相交的矩形下标（[x] 非空时还要求含该横坐标）。 */
    fun query(top: Float, bottom: Float, x: Float? = null): List<Int> {
        val seq = ++querySeq
        val out = ArrayList<Int>(8)
        val r0 = kotlin.math.floor((top - NOTE_GEOM_EPS) / cellPx).toInt()
        val r1 = kotlin.math.floor((bottom + NOTE_GEOM_EPS) / cellPx).toInt()
        val c0 = if (x == null) null else kotlin.math.floor((x - NOTE_GEOM_EPS) / cellPx).toInt()
        val c1 = if (x == null) null else kotlin.math.floor((x + NOTE_GEOM_EPS) / cellPx).toInt()
        for (r in r0..r1) {
            if (c0 == null || c1 == null) {
                for (idx in cellIndex.rowBands[r] ?: continue) {
                    if (stamp[idx] != seq) {
                        stamp[idx] = seq
                        out.add(idx)
                    }
                }
            } else {
                for (c in c0..c1) {
                    for (idx in cellIndex.bandCols[(r.toLong() shl 32) or (c.toLong() and 0xFFFFFFFFL)] ?: continue) {
                        if (stamp[idx] != seq) {
                            stamp[idx] = seq
                            out.add(idx)
                        }
                    }
                }
            }
        }
        out.sort()
        return out
    }
}


/**
 * 候选是否「进了自己的框」或「横穿自己锚点那一行」——兜底判据里排在最前面的两项，
 * 只看两个矩形就能算出来（[measureArrowRoute] 里是同一套 `insideSpan` 与零长段口径）。
 *
 * 返回位图：1 = 进了框，2 = 横穿自己那一行。
 */
private fun arrowEnterFlags(
    xs: FloatArray,
    ys: FloatArray,
    count: Int,
    bubble: Rect,
    own: Rect?,
): Int {
    var flags = 0
    for (i in 1 until count) {
        val dx = xs[i] - xs[i - 1]
        val dy = ys[i] - ys[i - 1]
        if (sqrt(dx * dx + dy * dy) < 0.01f) continue
        if (flags and 1 == 0 &&
            insideSpan(xs[i - 1], ys[i - 1], dx, dy, bubble, ARROW_OWN_BUBBLE_TOL_PX) > 1e-6f
        ) {
            flags = flags or 1
        }
        if (flags and 2 == 0 && own != null &&
            insideSpan(xs[i - 1], ys[i - 1], dx, dy, own, 0f) > 1e-6f
        ) {
            flags = flags or 2
        }
        if (flags == 3) return flags
    }
    return flags
}

/**
 * 量一条候选折线（顶点已经去过零长段与共线拐点）。
 *
 * 入口用数组而不是点列表：真机上一页九条批注要量两千多条候选，每条都先建一份点列表的话，
 * 光这些马上作废的对象就够 GC 忙一阵（JVM 有逃逸分析兜底，真机没有）。
 * 只有**量完没被掐掉**的候选才建点列表（[ArrowPath]）。
 */
private fun measureArrowRoute(
    xs: FloatArray,
    ys: FloatArray,
    count: Int,
    order: Int,
    obstacles: ArrowObstacleIndex,
    bubble: Rect,
    drawn: DrawnSegmentIndex,
    /** 段扫描的累加器：由调用方建一份、候选之间复用（见 [ArrowSegmentScan]）。 */
    scan: ArrowSegmentScan,
    hugDistance: Float = 0f,
    /** 离别人的框（图形 / 表格 / 别的批注框）多远以内算「贴着走」（见 [ArrowPath.grip]）。 */
    gripDistance: Float = 0f,
    /**
     * 现有的通畅路径 / 兜底路径：量到一半就已经**赢不了**它们时立刻放弃。
     *
     * 判据里交叉数排第一、长度排最后，各项都只会随段数增加而变差（交叉、穿字、贴字、长度
     * 全是累加量，折数开局就定了），所以「已经更差」是**严格**结论，不是近似。
     * 真机上一页九条批注要量两千多条候选路径，绝大多数第一条线段就撞上已画引线——
     * 不在这里掐掉，引线就是全页最慢的一步。
     */
    limitClear: ArrowPath? = null,
    limitFallback: ArrowPath? = null,
    /** 这条批注的布点方向：定形状名次。 */
    side: NoteSide? = null,
    /** 自己锚点那一行的墨迹：只能停在边上，不许横穿。 */
    own: Rect? = null,
    /** 端点突破了 0.5em 内缩（规则第 4 条）：判据里排在前面的项全打平时才让位。 */
    breakout: Boolean = false,
    /** 突破点是不是怼在边的两头（见 [ArrowEdgePoint.corner]）。 */
    corner: Boolean = false,
    /**
     * 末段短于这个长度时按第 11 条不画（0 = 这一族一律保留末折，见四角 L）。
     * 判形状时要把这一折扣掉：比的是画出来的形状（见 [ArrowPath.rawBends]）。
     */
    shortTail: Float = 0f,
    /** 要指那一行的行盒：横段落在这条带子里就算「贴着字走」（见 [arrowForm] 的 `insideLine`）。 */
    lineBand: Rect? = null,
): ArrowPath? {
    noteArrowRouteTries++
    if (count < 2) return null
    val rawBends = max(0, count - 2)
    // 形状名次 / 末折删不删 / 可画不可画都是「开局就定死」的（见 [arrowShapeOf]）：
    // 量到一半就能拿它们跟现有最优比。
    val shape = arrowShapeOf(xs, ys, count, side, shortTail, lineBand)
    val drawable = shape.drawable
    val bends = shape.bends
    val form = shape.form
    val insideLine = shape.flatOverHead
    var length = 0f
    scan.reset()
    for (i in 1 until count) {
        val ax = xs[i - 1]
        val ay = ys[i - 1]
        val bx = xs[i]
        val by = ys[i]
        val dx = bx - ax
        val dy = by - ay
        val len = sqrt(dx * dx + dy * dy)
        if (len < 0.01f) continue
        length += len
        // 障碍 / 已画引线 / 自己的框 / 本行墨迹全在 [ArrowSegmentScan] 里量（弧线验算同一段内核）。
        scan.run(
            ax, ay, bx, by, len, obstacles, drawn, bubble, own, hugDistance, gripDistance,
            nearParallelCrossings = true,
        )
        // 已量到的部分就赢不了了：后面的段只会让交叉 / 穿字 / 长度继续变大。
        // 判据与最终择优是**同一个函数**（[arrowClearBeats]）：两处各写一份时，eps 或次序的
        // 一点差别就会让最好的那条被静默掐掉（见 docs/批注定位与引线-重复实现收敛方案.md 第 1 步）。
        if (limitClear != null &&
            !arrowClearBeats(
                scan.crosses, drawable, form, bends, scan.hits, scan.grip, length, scan.hug,
                breakout, order, limitClear,
            )
        ) {
            return null
        }
        if (limitFallback != null) {
            val worse = !arrowFallbackBeats(
                scan.entersBubble, scan.entersInk, drawable, scan.crosses, form, scan.hits,
                length, order, limitFallback,
            )
            // 只有**已经确定要穿东西**的候选才归兜底那一档；通畅的候选走 best 那一档，
            // 拿兜底的形状名次去掐它会误杀（4 折但通畅的路，名次不如一条穿字的直线）。
            if (worse && (scan.entersBubble || scan.hits > 1e-4f)) return null
        }
    }
    if (length < 0.01f) return null
    return ArrowPath(
        points = List(count) { Offset(xs[it], ys[it]) },
        bends = bends,
        length = length,
        crosses = scan.crosses,
        hits = scan.hits,
        hug = scan.hug,
        grip = scan.grip,
        entersBubble = scan.entersBubble,
        entersInk = scan.entersInk,
        order = order,
        form = form,
        flatOverHead = insideLine,
        drawable = drawable,
        breakout = breakout,
        corner = corner,
        rawBends = rawBends,
    )
}

/**
 * 线段落在矩形**内部**的参数长度（0 = 没穿过）。
 *
 * 矩形先按 [tol] 内缩：[tol] 是该层容差（逐字墨迹 0.5px、图形 / 旁注框 1px），
 * 贴边与平行贴边都不算穿过。返回的是 t 区间长度，乘上段长才是穿透长度。
 */
private fun insideSpan(ax: Float, ay: Float, dx: Float, dy: Float, r: Rect, tol: Float): Float {
    val left = r.left + tol
    val right = r.right - tol
    val top = r.top + tol
    val bottom = r.bottom - tol
    if (left >= right || top >= bottom) return 0f
    var t0 = 0f
    var t1 = 1f
    // Liang–Barsky 四条边逐条裁剪。这里刻意**不建数组**：一条引线要量成百上千条候选 ×
    // 每段十几个障碍，数组（哪怕只有四个元素）在这里就是热路径上最大的垃圾来源。
    // 左：p = -dx, q = a.x - left
    val pLeft = -dx
    val qLeft = ax - left
    if (abs(pLeft) < 1e-6f) {
        // 平行且贴在这条边上：不算穿过。
        if (qLeft <= 0f) return 0f
    } else {
        val t = qLeft / pLeft
        if (pLeft < 0f) {
            if (t > t1) return 0f
            if (t > t0) t0 = t
        } else {
            if (t < t0) return 0f
            if (t < t1) t1 = t
        }
    }
    // 右：p = dx, q = right - a.x
    val pRight = dx
    val qRight = right - ax
    if (abs(pRight) < 1e-6f) {
        if (qRight <= 0f) return 0f
    } else {
        val t = qRight / pRight
        if (pRight < 0f) {
            if (t > t1) return 0f
            if (t > t0) t0 = t
        } else {
            if (t < t0) return 0f
            if (t < t1) t1 = t
        }
    }
    // 上：p = -dy, q = a.y - top
    val pTop = -dy
    val qTop = ay - top
    if (abs(pTop) < 1e-6f) {
        if (qTop <= 0f) return 0f
    } else {
        val t = qTop / pTop
        if (pTop < 0f) {
            if (t > t1) return 0f
            if (t > t0) t0 = t
        } else {
            if (t < t0) return 0f
            if (t < t1) t1 = t
        }
    }
    // 下：p = dy, q = bottom - a.y
    val pBottom = dy
    val qBottom = bottom - ay
    if (abs(pBottom) < 1e-6f) {
        if (qBottom <= 0f) return 0f
    } else {
        val t = qBottom / pBottom
        if (pBottom < 0f) {
            if (t > t1) return 0f
            if (t > t0) t0 = t
        } else {
            if (t < t0) return 0f
            if (t < t1) t1 = t
        }
    }
    return if (t1 > t0) t1 - t0 else 0f
}

/**
 * 去掉零长段与共线拐点（画出来还是同一条折线），结果写进 [outX] / [outY]，返回顶点数。
 *
 * 用数组就地化简：每条候选都要过一次，不能在这里建列表。
 */
private fun simplifyInto(
    srcX: FloatArray,
    srcY: FloatArray,
    count: Int,
    outX: FloatArray,
    outY: FloatArray,
): Int {
    var n = 0
    for (i in 0 until count) {
        val x = srcX[i]
        val y = srcY[i]
        if (n > 0 && abs(x - outX[n - 1]) < 0.01f && abs(y - outY[n - 1]) < 0.01f) continue
        outX[n] = x
        outY[n] = y
        n++
    }
    var i = 1
    while (i < n - 1) {
        val ax = outX[i - 1]
        val ay = outY[i - 1]
        val bx = outX[i]
        val by = outY[i]
        val cx = outX[i + 1]
        val cy = outY[i + 1]
        val collinear = (abs(ax - bx) < 0.01f && abs(bx - cx) < 0.01f) ||
            (abs(ay - by) < 0.01f && abs(by - cy) < 0.01f)
        if (collinear) {
            for (k in i until n - 1) {
                outX[k] = outX[k + 1]
                outY[k] = outY[k + 1]
            }
            n--
        } else {
            i++
        }
    }
    return n
}

private fun ArrowPath.toNoteArrow(): NoteArrow =
    if (points.size <= 2) {
        NoteArrow.Straight(points.first(), points.last())
    } else {
        NoteArrow.Elbow(points)
    }

/**
 * **兜底**：末段竖线短到画不下箭头（5dp 臂长）时，这一折不画——箭头落在**倒数第二段的
 * 末端**，方向随那一段（第 12 条）。只缩短、不越界：拐点本来就在原来那条折线上，
 * 不再把末段拉到选区边线（2026-10-28 定口）。
 *
 * 2026-12-08 起**先试末折圆弧**（[roundedFromElbow] 的 1/4 横向椭圆弧、箭头斜指原文）；
 * 只有圆弧会压到字 / 框 / 别的引线时才退到这里。
 */
private fun ArrowPath.withoutUndrawableTail(lineH: Float): ArrowPath {
    if (!clear || points.size < 3) return this
    val end = points[points.size - 1]
    val bend = points[points.size - 2]
    if (abs(end.x - bend.x) >= 0.01f) return this
    // 末段长度现算（与 [measureArrowRoute] 量形状时同一个表达式）：这个值只在这里用一次，
    // 不必再随 [ArrowPath] 一路带着。
    val tailDx = end.x - bend.x
    val tailDy = end.y - bend.y
    if (sqrt(tailDx * tailDx + tailDy * tailDy) >= noteShortTailPx(lineH)) return this
    return copy(points = points.subList(0, points.size - 1).toList())
}

/**
 * 横着收尾的引线停在**最近那条选区边框**的外侧（2026-10-31 用户定口）。
 *
 * 末折被第 11 条省掉之后，剩下的横段是从「本来要往下扎的那一点」直接横过去的，落点常在选区
 * 中段——箭头压在选区底色（高亮）的正上方，读者既看不清箭头，也看不出它指的是哪条边
 * （真机「函数体」：一根横线一路伸到「数」和「体」中间，叠在高亮背景上）。
 * 横着进来的箭头只要走到最近的那条边框就够了：从右往左停在右边框外 [gap]，从左往右停在左边框外，
 * 不伸进选区的横向范围（那个范围在规则里是「行盒」，见第 9 条）。
 */
private fun ArrowPath.stopOutsideInk(ink: Rect, gap: Float): ArrowPath {
    if (points.size < 2) return this
    val end = points[points.size - 1]
    val prev = points[points.size - 2]
    // 只管横着收尾的那一段：竖着收尾的箭头本来就落在选区边上。
    if (abs(end.y - prev.y) >= 0.01f) return this
    val leftward = end.x < prev.x
    val stop = if (leftward) ink.right + gap else ink.left - gap
    if (if (leftward) end.x >= stop else end.x <= stop) return this
    // 收窄会把这最后一段压成零长甚至掉头（本来就已经贴在边框外），那就保持原样。
    if (if (leftward) stop >= prev.x - 1f else stop <= prev.x + 1f) return this
    val out = points.toMutableList()
    out[out.size - 1] = Offset(stop, end.y)
    return copy(points = out)
}

private fun arrowSegments(arrow: NoteArrow): List<Pair<Offset, Offset>> = when (arrow) {
    is NoteArrow.Straight -> listOf(arrow.start to arrow.end)
    is NoteArrow.Elbow -> arrow.points.zipWithNext()
    // 曲线没有折点，按弧长拉直成几条短弦：交叉判定 / 已画引线索引只认线段。
    is NoteArrow.Curve -> curvePoints(arrow).zipWithNext()
    is NoteArrow.Arc -> arcPoints(arrow).zipWithNext()
    is NoteArrow.Rounded -> roundedPolyline(arrow).zipWithNext()
}

/**
 * 圆弧折线拆成「直线 / 三次曲线」两段式：画线、采样量障碍、交叉判定都走这一份，
 * 免得三处各算一遍圆角。
 */
internal sealed interface ArcPiece {
    data class Line(val to: Offset) : ArcPiece
    data class Cubic(val c1: Offset, val c2: Offset, val to: Offset) : ArcPiece
}

/** 四分之一圆的三次贝塞尔系数：4/3·(√2 − 1)。 */
private const val ARC_K: Float = 0.5522847f

/**
 * 1/4 椭圆弧的三次控制点：起点切线顺 [NoteArrow.Arc.startHorizontal] 指定的轴离开，
 * 终点切线沿另一轴进入，控制点按 [ARC_K] 从两端各拉出一截，形状就是标准椭圆弧。
 */
private fun arcControlPoints(arc: NoteArrow.Arc): Pair<Offset, Offset> {
    val dx = arc.end.x - arc.start.x
    val dy = arc.end.y - arc.start.y
    return if (arc.startHorizontal) {
        Offset(arc.start.x + dx * ARC_K, arc.start.y) to Offset(arc.end.x, arc.end.y - dy * ARC_K)
    } else {
        Offset(arc.start.x, arc.start.y + dy * ARC_K) to Offset(arc.end.x - dx * ARC_K, arc.end.y)
    }
}

/** 1/4 椭圆弧按 [samples] 等分取点（首尾都取，共 N+1 个）：量障碍 / 交叉判定只认线段。 */
private fun arcPoints(arc: NoteArrow.Arc, samples: Int = ARROW_CURVE_SAMPLES): List<Offset> {
    val (c1, c2) = arcControlPoints(arc)
    return (0..samples).map { i -> cubicPoint(arc.start, c1, c2, arc.end, i / samples.toFloat()) }
}

/**
 * 圆弧拐角：两侧按各自半径切入/切出，弧顺着直线段弯向目标；不强求椭圆。
 * 弧吃到落点时末端切线转成两段方向的折中方向，箭头顺着它斜指原文。
 */

internal fun roundedPieces(arrow: NoteArrow.Rounded): List<ArcPiece> {
    val pts = arrow.points
    if (pts.size < 2) return emptyList()
    val out = ArrayList<ArcPiece>(pts.size + 1)
    var from = pts.first()
    for (i in 1 until pts.size - 1) {
        val corner = pts[i]
        val next = pts[i + 1]
        val inLen = abs(corner.x - from.x) + abs(corner.y - from.y)
        val outLen = abs(next.x - corner.x) + abs(next.y - corner.y)
        val ry = arrow.radii.getOrElse(i) { 0f }
        if (ry <= 0.01f || inLen <= 0.01f || outLen <= 0.01f) {
            out += ArcPiece.Line(corner)
            from = corner
            continue
        }
        val inUx = (corner.x - from.x) / inLen
        val inUy = (corner.y - from.y) / inLen
        val outUx = (next.x - corner.x) / outLen
        val outUy = (next.y - corner.y) / outLen
        // 两侧按半径切入/切出：半径不得超过段长，避免越过端点掉头。
        val rIn = min(ry, inLen)
        val rOut = min(ry, outLen)
        val tailIn = Offset(corner.x - inUx * rIn, corner.y - inUy * rIn)
        val tailOut = Offset(corner.x + outUx * rOut, corner.y + outUy * rOut)
        // 落点处（最后一折、且弧一直吃到落点）的末端切线转向进/出两段的折中方向，
        // 让箭头顺着切线斜指原文、且弧的末端从箭头中间穿过；后面还留直线尾巴时保持原方向相切。
        var endUx = outUx
        var endUy = outUy
        if (i == pts.size - 2 && rOut >= outLen - 0.01f) {
            val nx = inUx + outUx
            val ny = inUy + outUy
            val n = sqrt(nx * nx + ny * ny)
            if (n > 0.01f) {
                endUx = nx / n
                endUy = ny / n
            }
        }
        out += ArcPiece.Line(tailIn)
        out += ArcPiece.Cubic(
            Offset(tailIn.x + inUx * ARC_K * rIn, tailIn.y + inUy * ARC_K * rIn),
            Offset(tailOut.x - endUx * ARC_K * rOut, tailOut.y - endUy * ARC_K * rOut),
            tailOut,
        )
        from = tailOut
    }
    if (abs(from.x - pts.last().x) > 0.01f || abs(from.y - pts.last().y) > 0.01f) {
        out += ArcPiece.Line(pts.last())
    }
    return out
}

/** 圆弧折线采样成短弦（首尾都取）：给「穿字 / 交叉」这类只认线段的判据用。 */
internal fun roundedPolyline(
    arrow: NoteArrow.Rounded,
    samples: Int = ARROW_CURVE_SAMPLES,
): List<Offset> {
    val out = ArrayList<Offset>(roundedPieces(arrow).size * samples + 2)
    fun add(p: Offset) {
        // 相邻重复点（圆弧恰好吃满整段时首尾会重合）不留下：量障碍时零长线段没有方向。
        val last = out.lastOrNull()
        if (last == null || abs(last.x - p.x) > 0.01f || abs(last.y - p.y) > 0.01f) out += p
    }
    add(arrow.start)
    for (piece in roundedPieces(arrow)) {
        when (piece) {
            is ArcPiece.Line -> add(piece.to)
            is ArcPiece.Cubic -> {
                val p = out.last()
                for (i in 1..samples) {
                    val t = i / samples.toFloat()
                    add(cubicPoint(p, piece.c1, piece.c2, piece.to, t))
                }
            }
        }
    }
    return out
}

private fun cubicPoint(a: Offset, c1: Offset, c2: Offset, b: Offset, t: Float): Offset {
    val u = 1f - t
    val w0 = u * u * u
    val w1 = 3f * u * u * t
    val w2 = 3f * u * t * t
    val w3 = t * t * t
    return Offset(
        w0 * a.x + w1 * c1.x + w2 * c2.x + w3 * b.x,
        w0 * a.y + w1 * c1.y + w2 * c2.y + w3 * b.y,
    )
}

/** 曲线按 [ARROW_CURVE_SAMPLES] 等分取点（首尾都取，共 N+1 个）。 */
private fun curvePoints(curve: NoteArrow.Curve, samples: Int = ARROW_CURVE_SAMPLES): List<Offset> =
    (0..samples).map { i -> curvePointAt(curve, i / samples.toFloat()) }

/** 曲线的伯恩斯坦求值：与圆角折线的三次段共用 [cubicPoint]，采样密度只有 [samples] 一处。 */
private fun curvePointAt(curve: NoteArrow.Curve, t: Float): Offset =
    cubicPoint(curve.start, curve.c1, curve.c2, curve.end, t)

/**
 * 2026-12-08（用户定口）：首段或末段太短时，把短腿那一折换成一段顺滑圆弧，连接直线段并
 * 弯向目标；不强求椭圆。弧吃到落点时末端切线转斜，箭头顺着切线，弧的末端从箭头中间穿过。
 */
private fun roundedFromElbow(
    points: List<Offset>,
    em: Float,
    target: ArrowTarget,
    bubble: Rect,
    drawn: DrawnSegmentIndex,
    /** 段扫描累加器（与折线量测共用一份，见 [ArrowSegmentScan]）。 */
    scan: ArrowSegmentScan,
    order: Int,
    /** 末腿低于这个长度就不收成弧（1 = 不设门槛）；角位与左右纯侧单行批注传 [ARROW_TAIL_LEG_MIN_PX]。 */
    minTailLeg: Float = 1f,
): NoteArrow.Rounded? {
    val short = if (em > 0f) em else 0f
    if (short <= 0f) return null
    if (points.size != 4) return null
    val a = points[0]
    val b = points[1]
    val c = points[2]
    val d = points[3]
    // 只认「竖—横—竖」：两头竖、中间横。
    if (abs(a.x - b.x) > 0.5f || abs(c.x - d.x) > 0.5f) return null
    if (abs(b.y - c.y) > 0.5f) return null
    val legA = abs(b.y - a.y)
    val legB = abs(d.y - c.y)
    val run = abs(c.x - b.x)
    if (legA < 1f || legB < 1f || run < 8f) return null
    // 末腿太短不收成弧（2026-12-18 用户定口；门槛只给角位与左右纯侧的单行批注，调用方
    // 传 [minTailLeg]）：两三像素的弧看不见，箭头中轴却被小钩拉斜、跟横线错开一截
    // （真机「就像」的钩子只有 2px；真机「变化呢？」侧位末腿 4px，收弧后中轴采样落回
    // 横段，箭头水平、弧钩 dangling）。这种末腿交给「省掉末折」，箭头沿横段走、停选区
    // 框外，与横线对齐。12-08 定口的斜指圆弧（真机 7px 腿）与 12-12 同行竖横竖（腿 ≥5px）
    // 不受影响：照旧收弧、竖着落进目标字收角带。
    if (minTailLeg > 1f && legB < minTailLeg) return null
    val firstShort = legA <= short
    val tailShort = legB <= short || legB < noteShortTailPx(em)
    if (!firstShort && !tailShort) return null
    var rA = if (firstShort) legA else 0f
    var rB = if (tailShort) legB else 0f
    // 两段弧共用中间横段时等比缩小，避免越过中点。
    val spread = rA + rB
    if (spread > run) {
        val f = run / spread
        rA *= f
        rB *= f
    }
    val rounded = NoteArrow.Rounded(points, listOf(0f, rA, rB, 0f))
    val pts = roundedPolyline(rounded)
    val xs = FloatArray(pts.size) { pts[it].x }
    val ys = FloatArray(pts.size) { pts[it].y }
    val route = measureArrowRoute(
        xs, ys, pts.size, order, target.index, bubble, drawn, scan,
        own = target.own, lineBand = target.headBand,
    ) ?: return null
    return if (route.clear) rounded else null
}

/**
 * 把一折的 L 收成一段三次曲线（只给**没有布点方向**的斜向引线用，2026-10-30 用户定口）。
 *
 * 形状：两端切线不动（规则第 5 条：起点垂直离开框、终点垂直扎向正文），中间朝 L 的
 * **拐点那一侧**鼓出去。那个拐点是布线绕障碍时挑出来的空走廊，所以「鼓向没有障碍的那一侧」
 * 与「鼓向拐点」是同一件事——另一侧就是框或者正文自己。
 *
 * 鼓出来压到字 / 框、或者压到已画的引线，就按 [ARROW_ARC_FALLOFFS] 一级级收小
 * （越收越贴近原来那条斜弦）；收不住返回 null，调用方照旧画 L。
 */
private fun arrowArcFromElbow(
    points: List<Offset>,
    em: Float,
    obstacles: ArrowObstacleIndex,
    drawn: DrawnSegmentIndex,
    allowShort: Boolean = false,
): NoteArrow.Curve? {
    if (points.size != 3) return null
    val a = points[0]
    val b = points[1]
    val c = points[2]
    val len1 = abs(b.x - a.x) + abs(b.y - a.y)
    val len2 = abs(c.x - b.x) + abs(c.y - b.y)
    if (len1 < 1f || len2 < 1f) return null
    // 短 L（~1rem，交错位）允许直接画弧；无方向斜向 L 仍要求两腿够长才换形状。
    if (!allowShort) {
        val floorPx = if (em > 0f) em * 0.5f else 0f
        if (min(len1, len2) < floorPx) return null
    }
    for (k in ARROW_ARC_FALLOFFS) {
        val curve = NoteArrow.Curve(
            start = a,
            c1 = Offset(a.x + (b.x - a.x) * k, a.y + (b.y - a.y) * k),
            c2 = Offset(c.x + (b.x - c.x) * k, c.y + (b.y - c.y) * k),
            end = c,
        )
        if (arcClear(curve, obstacles, drawn)) return curve
    }
    return null
}

/**
 * 弧线采样成短弦后逐段验：既不穿字 / 框，也不和已画的引线交叉。
 *
 * 与折线量测共用 [ArrowSegmentScan] 这一份扫描内核（旧实现另走一套全表线性扫）：
 * 容差、障碍查询、交叉计费都只有一处定义，给障碍加一类新东西不会再漏掉弧线这一边。
 * 「贴字 / 贴框」不量（门槛传 0）：这里只问压没压到。
 */
private fun arcClear(
    curve: NoteArrow.Curve,
    obstacles: ArrowObstacleIndex,
    drawn: DrawnSegmentIndex,
): Boolean {
    val pts = curvePoints(curve)
    val scan = ArrowSegmentScan()
    for (i in 1 until pts.size) {
        val p = pts[i - 1]
        val q = pts[i]
        val dx = q.x - p.x
        val dy = q.y - p.y
        // 与旧实现同一个「零长段」口径（这里是逐轴判，折线量测那边按段长判）。
        if (abs(dx) < 0.01f && abs(dy) < 0.01f) continue
        val len = sqrt(dx * dx + dy * dy)
        scan.run(
            p.x, p.y, q.x, q.y, len, obstacles, drawn, bubble = null, own = null,
            hugDistance = 0f, gripDistance = 0f, nearParallelCrossings = false,
        )
        if (scan.blocked) return false
    }
    return true
}

/** 两条线段是否相交（含端点接触；用于引线交叉计费）。 */
private fun segmentsIntersect(
    ax: Float,
    ay: Float,
    bx: Float,
    by: Float,
    cx: Float,
    cy: Float,
    dx: Float,
    dy: Float,
): Boolean {
    val o1 = orientation(ax, ay, bx, by, cx, cy)
    val o2 = orientation(ax, ay, bx, by, dx, dy)
    val o3 = orientation(cx, cy, dx, dy, ax, ay)
    val o4 = orientation(cx, cy, dx, dy, bx, by)
    if (o1 * o2 < -1e-6f && o3 * o4 < -1e-6f) return true
    return (abs(o1) < 1e-6f && onSegment(ax, ay, bx, by, cx, cy)) ||
        (abs(o2) < 1e-6f && onSegment(ax, ay, bx, by, dx, dy)) ||
        (abs(o3) < 1e-6f && onSegment(cx, cy, dx, dy, ax, ay)) ||
        (abs(o4) < 1e-6f && onSegment(cx, cy, dx, dy, bx, by))
}

private fun orientation(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float): Float =
    (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)

private fun onSegment(ax: Float, ay: Float, bx: Float, by: Float, px: Float, py: Float): Boolean =
    px >= min(ax, bx) - 0.01f && px <= max(ax, bx) + 0.01f &&
        py >= min(ay, by) - 0.01f && py <= max(ay, by) + 0.01f

/**
 * 旁注的实测尺子：**与绘制同一个自研断行引擎**（[NoteTextLayout]）。
 *
 * 为什么要实测：粗估（[EstimatedNoteTextSizer]）按「中文一个字宽、西文 0.55」累加，
 * 而真实排版还有字距、混排间距、字形进位的取整。差个一两像素时，摆位按粗估判成
 * 「整句放得下」，画出来却正好差半个字、被省略号截掉——读者看到的是「整页空白，
 * 批注却折成两个字」。
 *
 * 量画的同源在这里是**同一个函数**而不只是「同一种算法」：布点问 [NoteTextLayout.breakText]，
 * 覆盖层画 [NoteTextLayout.drawLines]，两者共用 [NoteTextSpec] 里的同一个断行器。
 */
private class EngineNoteTextSizer(private val spec: NoteTextSpec) : NoteTextSizer {
    override fun naturalWidth(text: String, fontPx: Float): Float =
        NoteTextLayout.naturalWidth(spec, text, fontPx)

    override fun fit(text: String, fontPx: Float, widthPx: Float, maxLines: Int): NoteTextFit {
        val total = text.count { it != '\n' }
        if (total == 0) return NoteTextFit(lines = 0, shownChars = 0, totalChars = 0)
        if (fontPx <= 0f || widthPx <= 0f || maxLines < 1) {
            return NoteTextFit(lines = Int.MAX_VALUE, shownChars = 0, totalChars = total)
        }
        // 绘制侧拿到的行宽是整数像素，这里同样按整数宽排，抹掉「差半像素」的假放得下。
        val broken = NoteTextLayout.breakText(
            spec = spec,
            text = text,
            fontPx = fontPx,
            lineHeightRatio = NOTE_BUBBLE_LINE_RATIO,
            widthPx = widthPx.roundToInt(),
            maxLines = maxLines,
        )
        // `lines` 给**不限行数**的自然行数（不是被 maxLines 截过的）：调用方要拿它判
        // 「整句放得下吗」，缓存也能跨行数上限复用同一结果。
        return NoteTextFit(
            lines = broken.naturalLineCount,
            shownChars = broken.shownChars,
            totalChars = total,
        )
    }

    // 字形盒高与落墨基线同一张面、同一份度量（量画同源）：布点据此算墨迹在行盒里的位置。
    override fun fontBoxPx(fontPx: Float): Float? = NoteTextLayout.fontBoxPx(spec, fontPx)

    // 基线对齐的锚（方案 §3.4）：与落墨基线同一张面、同一份度量。
    override fun fontAscentPx(fontPx: Float): Float? = NoteTextLayout.fontAscentPx(spec, fontPx)
}

/**
 * 一页取一次实测尺子：同一套字号 / 字体规则下测量结果稳定，不必每条批注重建。
 *
 * @param spec 批注的字族 / 字重 / 字间距 / 混排间距（**必须**与覆盖层绘制用同一个实例：
 *   量宽和画字一旦不是同一套字形与字距，摆位判「整句放得下」而画出来多折一行）。
 * @param poolEpoch 共用字体池代次（[NoteFontPool]）：池换代即重建，否则尺子还在用
 *   回退字形的度量——族名没变，但设备上能解析到的字形面变了。
 */
@Composable
internal fun rememberNoteTextSizer(spec: NoteTextSpec, poolEpoch: Long = 0L): NoteTextSizer =
    remember(spec, poolEpoch) { CachingNoteTextSizer(EngineNoteTextSizer(spec)) }

/**
 * 旁注的**命中层**（不含像素）：批注的视觉已经画进页覆盖层栅格（见 `PageOverlay.kt`），
 * 这里只留「点得着」。
 *
 * 为什么还要这一层：点旁注要打开批注编辑（选区恢复成那条标注的范围），热区必须与视觉
 * 严丝合缝。让栅格出像素、让 Compose 出热区，两边共用同一份 [NoteBubble] 几何 ⇒
 * 不可能「看得见点不着」。
 *
 * 小图标的视觉很小，热区照样放大（与旧覆盖层同一口径，见 [NOTE_ICON_HIT_RATIO]）。
 */
@Composable
internal fun NoteBubbleHitAreas(
    bubbles: List<NoteBubble>,
    onOpen: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (bubbles.isEmpty()) return
    val d = LocalDensity.current
    Box(modifier = modifier) {
        bubbles.forEach { b ->
            if (b.compact) {
                val h = if (b.heightPx > 0f) b.heightPx else b.widthPx * 0.64f
                // 热区至少按图标自身放大 1.6 倍，读者把批注字号调到最小时手指也够得着。
                val hit = max(b.fontPx * NOTE_ICON_HIT_RATIO, max(b.widthPx, h) * 1.6f)
                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                (b.leftPx - (hit - b.widthPx) / 2f).roundToInt(),
                                (b.topPx - (hit - h) / 2f).roundToInt(),
                            )
                        }
                        .size(with(d) { hit.toDp() })
                        .clickable { onOpen(b.annotationId) },
                )
            } else {
                val h = if (b.heightPx > 0f) b.heightPx else b.maxLines * b.fontPx * NOTE_BUBBLE_LINE_RATIO
                Box(
                    modifier = Modifier
                        .offset { IntOffset(b.leftPx.roundToInt(), b.topPx.roundToInt()) }
                        .width(with(d) { b.widthPx.toDp() })
                        .height(with(d) { h.toDp() })
                        .clickable { onOpen(b.annotationId) },
                )
            }
        }
    }
}

/**
 * 箭头两臂的几何：臂根中心 + 法向半宽。
 *
 * **两臂必须整段落在末段以内**：末段只剩几个像素时还按死 5dp 画，两臂的根部就退到
 * 上一段上，看上去像「横线末端长了个竖箭头」（箭头和末端引线垂直，2026-10-25 用户第 3 条）。
 * 所以臂长夹在末段长度的 **60%** 以内（留出可见的一小截线身，否则整个箭头就是一个三角疙瘩，
 * 2026-12-08 真机「不足以引发质的形变。」：框贴在字下沿、竖段只有 7px），半宽随之等比缩小。
 */
/** 折线箭头长度最多吃到末段的这个比例：再长就只剩一个三角，看不出「线」的走向。 */
private const val ARROW_HEAD_TAIL_RATIO: Float = 0.6f

/**
 * 箭头半宽 = 箭头长的这个比例（折线 / 弧线共用）。
 *
 * 折线与弧线只在**箭头长度**上不同：折线的末段就是线本身，箭头不能吃满；弧线的中轴取落点往回的弦，
 * 弧身从夹角中间穿出，整段弦都可以给箭头用（见 [arcArrowHead]）。半宽比例两边一样。
 */
private const val ARROW_HEAD_HALF_RATIO: Float = 0.6f

internal fun noteArrowHead(end: Offset, tail: Offset, headPx: Float, halfPx: Float): Pair<Offset, Float> {
    val dx = end.x - tail.x
    val dy = end.y - tail.y
    val len = sqrt(dx * dx + dy * dy)
    if (len < 0.01f) return end to 0f
    val ux = dx / len
    val uy = dy / len
    val head = min(headPx, len * ARROW_HEAD_TAIL_RATIO)
    val half = min(halfPx, head * ARROW_HEAD_HALF_RATIO)
    return Offset(end.x - ux * head, end.y - uy * head) to half
}

/** 量箭头中轴的采样密度：弧线按折线细采样后再从落点往回量，误差远小于 1px。 */
private const val ARROW_HEAD_SAMPLES: Int = 48

/** 折线上距终点 [back] 弧长的那一点（沿折线量，不按坐标轴）。 */
internal fun pointBeforeEnd(points: List<Offset>, back: Float): Offset {
    if (points.size < 2) return points.last()
    if (back <= 0f) return points.last()
    var acc = 0f
    var cur = points.last()
    for (i in points.size - 2 downTo 0) {
        val p = points[i]
        val seg = (cur - p).getDistance()
        if (seg > 0.0001f && acc + seg >= back) {
            val f = (back - acc) / seg
            return cur + (p - cur) * f
        }
        acc += seg
        cur = p
    }
    return points.first()
}

/**
 * 圆角折线箭头的尾锚点：只在**末段**（最后一段直线或圆弧）上往回量 [headPx]，
 * 不越过末段退进前面的直线段。
 *
 * 末段短于一个箭头长时（真机「不足以引发质的形变。」：末折圆弧只剩 2px、箭头长 5px），
 * 沿整条折线往回量会落到前面的横段上，箭头中轴被拉成横斜一截、与末段弧的切线错开；
 * 只量末段时锚点最多停在末段起点，箭头顺着末段自己的方向收尾。
 */
internal fun roundedArrowAnchor(arrow: NoteArrow.Rounded, headPx: Float): Offset {
    val pieces = roundedPieces(arrow)
    if (pieces.isEmpty()) return arrow.end
    var from = arrow.start
    for (i in 0 until pieces.size - 1) {
        from = when (val piece = pieces[i]) {
            is ArcPiece.Line -> piece.to
            is ArcPiece.Cubic -> piece.to
        }
    }
    val points = when (val last = pieces.last()) {
        is ArcPiece.Line -> listOf(from, last.to)
        is ArcPiece.Cubic -> (0..ARROW_HEAD_SAMPLES).map { i ->
            cubicPoint(from, last.c1, last.c2, last.to, i / ARROW_HEAD_SAMPLES.toFloat())
        }
    }
    return pointBeforeEnd(points, headPx)
}

/**
 * 弧线箭头的基线：中轴取弧线上**最后 [headPx] 那段弦**，让弧线正好从箭头夹角的
 * 正中间穿过去（2026-12-09 用户定口：不管弧线朝哪边弯，都要在箭头夹角中间）。
 *
 * 只取落点的切线不够：切线只保证在落点处相切，弧身仍会贴着某一支箭臂；
 * 取「落点往回一个箭头长」的弦，弧的末段整段落在两支箭臂之间。
 */
internal fun arcArrowHead(
    end: Offset,
    anchor: Offset,
    headPx: Float,
    halfPx: Float,
): Pair<Offset, Float> {
    val d = end - anchor
    val len = d.getDistance()
    if (len < 0.01f) return end to 0f
    val head = min(headPx, len)
    val base = end - d / len * head
    val half = min(halfPx, head * ARROW_HEAD_HALF_RATIO)
    return base to half
}

/** 箭头绘制：细线 + 小箭头，颜色取所属标注的墨色。 */
internal fun DrawScope.drawNoteArrow(arrow: NoteArrow, color: Color) {
    val stroke = 1.dp.toPx()
    val headPx = 5.dp.toPx()
    val halfPx = 2.4.dp.toPx()
    val path = Path()
    // 箭头尖的方向：折线 / 直线取最后一段；弧线取末端那段弦（[arcArrowHead]）。
    val tail: Offset
    val arcAnchor: Offset?
    when (arrow) {
        is NoteArrow.Straight -> {
            path.moveTo(arrow.start.x, arrow.start.y)
            path.lineTo(arrow.end.x, arrow.end.y)
            tail = arrow.start
            arcAnchor = null
        }
        is NoteArrow.Elbow -> {
            path.moveTo(arrow.points.first().x, arrow.points.first().y)
            for (p in arrow.points.drop(1)) path.lineTo(p.x, p.y)
            tail = arrow.points[arrow.points.size - 2]
            arcAnchor = null
        }
        is NoteArrow.Curve -> {
            path.moveTo(arrow.start.x, arrow.start.y)
            path.cubicTo(arrow.c1.x, arrow.c1.y, arrow.c2.x, arrow.c2.y, arrow.end.x, arrow.end.y)
            // 中轴取弧线末端那段弦，弧身从箭头夹角中间穿过，而不是只跟落点相切。
            arcAnchor = pointBeforeEnd(curvePoints(arrow, ARROW_HEAD_SAMPLES), headPx)
            tail = arcAnchor
        }
        is NoteArrow.Arc -> {
            val (c1, c2) = arcControlPoints(arrow)
            path.moveTo(arrow.start.x, arrow.start.y)
            path.cubicTo(c1.x, c1.y, c2.x, c2.y, arrow.end.x, arrow.end.y)
            arcAnchor = pointBeforeEnd(arcPoints(arrow, ARROW_HEAD_SAMPLES), headPx)
            tail = arcAnchor
        }
        is NoteArrow.Rounded -> {
            path.moveTo(arrow.start.x, arrow.start.y)
            for (piece in roundedPieces(arrow)) {
                when (piece) {
                    is ArcPiece.Line -> path.lineTo(piece.to.x, piece.to.y)
                    is ArcPiece.Cubic -> path.cubicTo(
                        piece.c1.x, piece.c1.y, piece.c2.x, piece.c2.y, piece.to.x, piece.to.y,
                    )
                }
            }
            // 同上：贴着落点的那段弧（含末折圆角）决定箭头朝向。
            arcAnchor = roundedArrowAnchor(arrow, headPx)
            tail = arcAnchor
        }
    }
    drawPath(path, color = color, style = Stroke(width = stroke))

    // 箭头尖用两小段线，方向取末段。
    val (base, half) = if (arcAnchor != null) {
        arcArrowHead(arrow.end, arcAnchor, headPx, halfPx)
    } else {
        noteArrowHead(arrow.end, tail, headPx, halfPx)
    }
    if (half <= 0f) return
    val dx = arrow.end.x - tail.x
    val dy = arrow.end.y - tail.y
    val len = sqrt(dx * dx + dy * dy)
    val normal = Offset(-dy / len, dx / len)
    drawLine(color, base + normal * half, arrow.end, strokeWidth = stroke)
    drawLine(color, base - normal * half, arrow.end, strokeWidth = stroke)
}
