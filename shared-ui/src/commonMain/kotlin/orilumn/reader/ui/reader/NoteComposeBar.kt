package orilumn.reader.ui.reader

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle
import orilumn.reader.data.correction.CorrectionCandidate
import orilumn.reader.data.correction.CorrectionRules
import orilumn.reader.engine.revision.InlineMarkup
import kotlin.math.roundToInt

/**
 * 标注卡片当前写的是哪一条（用户层，D-27）。
 *
 * 批注**不是标注类型**，而是高亮 / 划线记录上附带的一段文字（`note` 非空即「带批注」）。
 * 所以这里只带记录 id 与它的墨色：回写时按 id 找当前记录，颜色 / 类型 / 线型一概不动。
 *
 * [annotationId] 为 null = **还没落笔**：读者刚选好文字、卡片弹出来，
 * 点色槽或 `确定` 才按当前类别 / 线型 / 默认色新建一条（有字就一起写进去）。
 */
internal data class NoteBarTarget(
    val annotationId: Long?,
    val accentArgb: Int,
)

/**
 * 底部输入卡当前是哪种模式（方案 §8.8）：批注 / 正文修改。
 *
 * 两种模式共用同一张卡、同一根操作栏、同一套键盘逐帧高度与升起度、同一个返回键取消机制；
 * 正文修改只是把输入区换成多行、把 `确定` 的含义换成提交修订（D-36）。
 */
internal enum class NoteSheetMode { Annotation, TextEdit }

/**
 * 标注卡片（用户层，D-28 第 1 部分）：**贴着键盘上沿的一张卡片**，桌面没有键盘就贴窗口下边框。
 *
 * 自上而下两段：
 * 1. [AnnotationActionBar]：`高亮` `划线` `修订`(占位) + 色槽 + 线型 + `复制` `删除` `确定`；
 *    装不下自己换两行 / 三行（实测宽度决定）。
 * 2. 输入行：只有输入框，**原来的「完成」按钮已经去掉**，提交统一走操作栏最右的 `确定`。
 *
 * 取代了原来贴着选区浮动的菜单：卡片不跟锚点走，所以选区在页面任何位置都不会「菜单跑出屏幕」，
 * 也不需要估算菜单高度。
 *
 * 落笔**只有**操作栏的 `确定` 一条路（D-28）。点卡片外的正文、返回键、Esc 都是**取消**
 * （[onCancel]）：写了一半的字与刚选的颜色一并不算数，原记录不动。
 *
 * 打字时正文仍看得见：卡片只占屏幕底部一条，不压暗（批注要一边看原文一边写）。
 *
 * **进出跟着键盘走**（D-30）：卡片自己不吃 `imePadding` 的系统 insets——那套 insets 只在键盘动画
 * **结束**时才跳到终值，卡片会先弹在屏幕底下、等键盘升完再跳上去（读者看到的「先菜单、再键盘」）。
 * 竖向位置由两个逐帧值合成：`−[imePx]（键盘高度）+ 卡片高 ×（1 − [reveal]）`。
 * [reveal] 为 0 时整张卡片都在屏幕下沿之外，随键盘升起一点点冒头（下半截始终压在键盘下面），
 * 看上去是「卡片 + 键盘」一整块从底下推上来；键盘落回去时 likewise 被键盘一口吞掉。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun AnnotationSheet(
    /** 卡片是否该在场：收起动画期间仍是 false，但内容要继续留着（不能中途换内容）。 */
    visible: Boolean,
    /** 键盘高度（像素，逐帧动画值）：卡片就贴它的上沿。0 = 没有软键盘（贴窗口下边）。 */
    imePx: Float,
    /** 卡片自己的升起度（0..1，见 [rememberSheetReveal]）：0 = 整卡在屏幕下沿之外。 */
    reveal: Float,
    target: NoteBarTarget,
    text: String,
    palette: Palette,
    kind: AnnotationKind,
    lineStyle: AnnotationLineStyle,
    highlightColors: List<Int>,
    highlightDefaultSlot: Int,
    underlineColors: List<Int>,
    underlineDefaultSlot: Int,
    /** 正在编辑的那条记录的颜色（与当前类别同类时才描圈）。 */
    currentColor: Int?,
    canDelete: Boolean,
    onTextChange: (String) -> Unit,
    onKindChange: (AnnotationKind) -> Unit,
    onPickColor: (AnnotationKind, Int) -> Unit,
    onPickLineStyle: (AnnotationLineStyle) -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    /** 操作栏的 `确定`：显式落笔（新建时即便没写字也按当前类别 / 线型 / 默认色落一条）。 */
    onDone: () -> Unit,
    /** 选区菜单的「修订」：有选区时可点（正文修改 v3）。 */
    onEdit: (() -> Unit)? = null,
    editEnabled: Boolean = false,
    /**
     * 纠错候选（修订模式，见 [CorrectionRules]）：词典命中**当前选区整段**时非空。
     *
     * 摆在操作栏 `修订` 右边那片空白里，绿色文字；点一下就提交修订（见 [onPickCorrection]）。
     * 长内容只显示首尾引号（`“…”`），提交的仍是完整文字（见 [CorrectionCandidate]）。
     */
    corrections: List<CorrectionCandidate> = emptyList(),
    onPickCorrection: (String) -> Unit = {},
    /** 点卡片外 / 返回键 / Esc：**取消**（什么都不写，原记录不动；落笔只认 `确定`）。 */
    onCancel: () -> Unit,
    /** 汇报卡片自身高度（像素）：页面让位要用实测值，不能靠估。 */
    onHeightChange: (Int) -> Unit = {},
    /** 放卡片的位置（外层 Box 的底边对齐）；默认铺满宽度、按 Box 的默认对齐。 */
    modifier: Modifier = Modifier,
    /**
     * 批注 / 正文修改（方案 §8.8 / D-36）：两者**共用同一根操作栏**，只有输入区与落笔含义不同。
     * 正文修改时输入框换成多行、`确定` 提交修订；取消仍是点卡片外 / 返回键。
     */
    mode: NoteSheetMode = NoteSheetMode.Annotation,
    /**
     * 正文修改：把输入区里的标记字符（`*`、`` ` ``、`<em>`、链接括号）**淡化显示**。
     *
     * 只改显示、不改内容：变换后文字长度不变（`OffsetMapping.Identity`），光标 / 选区 / 手柄
     * 都还是原来那套位置，控件持有的仍是纯文本。
     */
    dimMarkup: Boolean = false,
    /**
     * 输入区里的标记错在哪（规格 §5）：非空就**写在卡片里**、输入框上方，卡片不关、正文不动。
     * 底部提示离输入框太远，而且只显示得下第一条，读者不知道该改哪儿。
     */
    errorText: String? = null,
    /**
     * 卡片最多能有多高（像素，= 窗口高 − 键盘高）。正文修改的输入框据此长高：
     * 一直长到卡片上沿贴近屏幕顶，**上方留 [SHEET_CANCEL_RESERVE_LINES] 行**给读者点卡外取消
     * （这张卡没有「取消」按钮）。0 = 不知道可用高度，按 [TEXT_EDIT_MAX_LINES] 行封顶。
     */
    maxCardHeightPx: Float = 0f,
) {
    val p = palette
    // 输入框内部要光标与选区，所以持 TextFieldValue；外面只认纯文本（点色槽时要读它）。
    var value by remember { mutableStateOf(defaultInput(text, mode)) }
    // 修订 ⇄ 批注切换时，两种模式各自的输入状态（文字 + 选区）暂存在这里，切回来原样恢复：
    // 读者写了一半正文修改、点「高亮」看一眼，再点回「修订」，字与选中那一段都还在。
    // 卡片收起即作废：暂存只在这一次卡片会话里有效。
    var annotationInput by remember { mutableStateOf<TextFieldValue?>(null) }
    var textEditInput by remember { mutableStateOf<TextFieldValue?>(null) }
    var shownMode by remember { mutableStateOf(mode) }
    var shownText by remember { mutableStateOf(text) }
    var wasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(visible, mode, text) {
        if (!visible) {
            wasVisible = false
            annotationInput = null
            textEditInput = null
            shownMode = mode
            shownText = text
            return@LaunchedEffect
        }
        // 新开一张卡：不沿用上一次会话的选区（卡片可能在收起动画里还没卸载）。
        if (!wasVisible) {
            wasVisible = true
            annotationInput = null
            textEditInput = null
            value = defaultInput(text, mode)
            shownMode = mode
            shownText = text
            return@LaunchedEffect
        }
        // 修订 ⇄ 批注：从新模式的暂存里恢复，离开的那一边不能拿失焦后的 `value` 覆盖。
        if (mode != shownMode) {
            val leaving = if (shownMode == NoteSheetMode.TextEdit) textEditInput else annotationInput
            // 点操作栏会让输入框失焦；BasicTextField 失焦时会把选区收成光标（deselect）。
            // 操作栏按下那一刻已把失焦前的文字与选区暂存好，这里若再用收拢后的 value 覆盖，
            // 选区就白存了。只有暂存不在、或文字已经换了，才按当前 value 记。
            if (!(value.selection.collapsed && leaving != null && leaving.text == value.text)) {
                if (shownMode == NoteSheetMode.TextEdit) {
                    textEditInput = value.withoutComposition()
                } else {
                    annotationInput = value.withoutComposition()
                }
            }
            val restored = if (mode == NoteSheetMode.TextEdit) textEditInput else annotationInput
            value = when {
                restored != null && restored.text == text -> restored
                // 暂存里的文字与这次来的目标不是同一段（期间换过选区）：只把选区夹进新文字，
                // 不能把旧文字带进来。
                restored != null -> TextFieldValue(text, selectionForChangedText(restored, text))
                else -> defaultInput(text, mode)
            }
            shownMode = mode
            shownText = text
            return@LaunchedEffect
        }
        if (text == shownText) return@LaunchedEffect
        // 这一版文字就是输入框自己刚打出来的（onValueChange 已连选区一起更新）：
        // 只需记下，不能再按「外部换文字」重算选区，否则每敲一个字都会整段全选。
        if (value.text == text) {
            shownText = text
            return@LaunchedEffect
        }
        // 同一模式内换文字不等于丢选区（用户定口）：调正文选区时输入区里已经选好的那一段要留着，
        // 否则读者刚全选（开卡默认）或手选了一段，一拖正文手柄就退回一个光标。
        value = TextFieldValue(text, selectionForChangedText(value, text))
        shownText = text
    }
    val focus = remember { FocusRequester() }

    // 标记字符淡化：只是给它们换一种墨色，文字长度不变（所以光标 / 选区不用换算）。
    // 两档颜色**必须分得开**（规格 §3.6）：成对的标记（真的会生效）淡化；
    // 没配上对的标记（解析时按字面落进正文）用强调色——读者一眼看出「这个写了不生效」。
    val markupDim = p.muted2
    val markupWarn = PanelGold
    val visual = remember(dimMarkup, markupDim, markupWarn) {
        if (!dimMarkup) {
            VisualTransformation.None
        } else {
            VisualTransformation { text ->
                val paired = InlineMarkup.markerRanges(text.text)
                val unpaired = InlineMarkup.unpairedMarkerRanges(text.text)
                if (paired.isEmpty() && unpaired.isEmpty()) {
                    TransformedText(text, OffsetMapping.Identity)
                } else {
                    val dimmed = buildAnnotatedString {
                        append(text)
                        for (r in paired) addStyle(SpanStyle(color = markupDim), r.first, r.last + 1)
                        for (r in unpaired) addStyle(SpanStyle(color = markupWarn), r.first, r.last + 1)
                    }
                    TransformedText(dimmed, OffsetMapping.Identity)
                }
            }
        }
    }

    // 光标自己画（桌面复报：系统光标太浅，像没有光标）：
    //  - 系统光标在桌面只有 1dp（`DefaultCursorThickness` 的 desktop actual），细线抗锯齿后发虚；
    //  - 系统光标闪烁是 500ms 的透明度渐变，一半时间停在半透明上，看着更浅。
    // 这里把系统光标设成透明，按文本布局算出的光标位置画一条 2dp 竖线，只做硬开关闪烁。
    // 内容超过 4 行时字段内部会滚动，滚动位移拿不到，这时退回系统光标（位置一定对，只是细）。
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var fieldHeightPx by remember { mutableStateOf(0) }
    var focused by remember { mutableStateOf(false) }
    var caretOn by remember { mutableStateOf(true) }
    val layout = textLayout
    val selfCaret = layout == null || layout.size.height <= fieldHeightPx
    LaunchedEffect(visible, value.text, value.selection) {
        caretOn = true
        while (true) {
            delay(CARET_BLINK_MS)
            caretOn = !caretOn
        }
    }

    // 打开即聚焦：移动端顺带把键盘顶起来，卡片自己贴到键盘上沿（imePx 逐帧跟随）。
    // 用 visible 当键：收起动画还在跑时卡片没卸载，光靠 annotationId 不会重新请求焦点。
    // mode 也是键：点操作栏切换修订 / 批注会把焦点交给按钮，切回输入区时要重新聚焦，
    // 恢复出来的选区才会显示、也才能接着编辑（失焦状态下选区底色在，但手柄与光标不出现）。
    LaunchedEffect(visible, target.annotationId, mode) { if (visible) focus.requestFocus() }
    // Android 返回键 / 桌面 Esc = 取消（不是「保存后退出」，落笔只认确定与点卡片外）。
    BackHandler(enabled = visible) { onCancel() }

    // 卡片位置 = 屏幕底 − 键盘高 + 卡片高 × (1 − 升起度)：升起度 0 时整张卡片在屏幕下沿之外，
    // 跟着键盘一帧一帧冒出来。位移在 layout 阶段算（这两个值每帧都变），不触发重组。
    var cardHeightPx by remember { mutableStateOf(0) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged {
                cardHeightPx = it.height
                onHeightChange(it.height)
            }
            .offset {
                IntOffset(0, (-imePx + cardHeightPx * (1f - reveal)).roundToInt())
            }
            // 收起时先淡掉（卡面内容在这一刻已经清了，别让读者看见一张空卡往下滑）；
            // 还没量到高度的那一帧卡片会暂时落在屏幕底边（位移要用实测高度算），也先藏起来。
            .graphicsLayer {
                alpha = when {
                    cardHeightPx == 0 -> 0f
                    visible -> 1f
                    else -> reveal.coerceIn(0f, 1f)
                }
            }
            .background(p.cardBg)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onCancel()
                    true
                } else {
                    false
                }
            },
    ) {
        // 正文修改**不另起一套**：与高亮、划线共用同一根操作栏（D-36）。
        // 修改模式下批注专属项虚掉、`修订` 标为当前项，`复制` / `删除` / `确定` 照旧；
        // 取消仍是点卡片外 / 返回键 / Esc（落笔只认 `确定`）。
        // 操作栏实测高度是给输入框算「还能长几行」用的（换行排布时它自己会变高）。
        var barHeightPx by remember { mutableStateOf(0) }
        Box(
            Modifier
                .fillMaxWidth()
                .onSizeChanged { barHeightPx = it.height }
                // 操作栏上的点按会让输入框失焦，BasicTextField 失焦时会把手里的选区收成光标。
                // 在 Initial 阶段（子项处理之前）先把这一刻的状态按当前模式暂存，切换模式时才有
                // 「失焦前选中的那一段」可恢复；不消费事件，点按照旧交给按钮。
                .pointerInput(mode) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        if (mode == NoteSheetMode.TextEdit) {
                            textEditInput = value.withoutComposition()
                        } else {
                            annotationInput = value.withoutComposition()
                        }
                    }
                },
        ) {
            AnnotationActionBar(
                palette = p,
                kind = kind,
                lineStyle = lineStyle,
                highlightColors = highlightColors,
                highlightDefaultSlot = highlightDefaultSlot,
                underlineColors = underlineColors,
                underlineDefaultSlot = underlineDefaultSlot,
                currentColor = currentColor,
                canDelete = canDelete,
                onKindChange = onKindChange,
                onPickColor = onPickColor,
                onPickLineStyle = onPickLineStyle,
                onCopy = onCopy,
                onDelete = onDelete,
                onDone = onDone,
                onEdit = onEdit,
                editEnabled = editEnabled,
                corrections = corrections,
                onPickCorrection = onPickCorrection,
                editMode = mode == NoteSheetMode.TextEdit,
            )
        }
        // 与输入行之间的分隔：两段同属一张卡片，但操作与打字是两件事。
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 1.dp)
                .background(p.cardBorder),
        )
        // 输入框能长到几行：卡片可用高 − 操作栏 − 内边距 − 上方留给「点卡外取消」的三行。
        val density = LocalDensity.current
        val lineHeightPx = with(density) { NoteTextLineHeight.toPx() }
        val chromePx = with(density) { NoteFieldChrome.toPx() }
        val fieldMaxLines = remember(mode, maxCardHeightPx, barHeightPx, lineHeightPx, chromePx, errorText) {
            if (mode != NoteSheetMode.TextEdit) {
                NOTE_MAX_LINES
            } else if (maxCardHeightPx <= 0f || barHeightPx <= 0) {
                TEXT_EDIT_MAX_LINES
            } else {
                // 提示行也占高（有错时输入框让出一行，卡片上沿才不会顶出屏幕）。
                val errorPx = if (errorText != null) lineHeightPx + with(density) { 4.dp.toPx() } else 0f
                val room = maxCardHeightPx - barHeightPx - chromePx - errorPx -
                    lineHeightPx * SHEET_CANCEL_RESERVE_LINES
                (room / lineHeightPx).toInt().coerceIn(NOTE_MAX_LINES, TEXT_EDIT_MAX_LINES)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                // 就地提示（规格 §5）：解析错误 / 提交被拒写成一行红字，贴在输入框正上方。
                errorText?.let {
                    Text(
                        text = it,
                        style = NoteTextStyle,
                        color = Color(REVIEW_DELETED_ARGB),
                        modifier = Modifier.padding(start = 2.dp, bottom = 4.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        // 与批注输入框同高：默认**一行**；正文修改有多行内容时才跟着长高
                        // （最多 TEXT_EDIT_MAX_LINES 行，超出字段内部滚动）。
                        .heightIn(min = NOTE_FIELD_MIN_HEIGHT)
                        .background(LightFieldBg, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    if (value.text.isEmpty()) {
                        // 提示字必须和输入框用同一套行高：外面套着 MaterialTheme，
                        // 只写 fontSize 会继承 bodyLarge 的 24sp 行高，空框比有字时高 4dp
                        // （用户复报：一输入框子就变矮），卡片高度跟着跳、页面也跟着让位一次。
                        Text(
                            text = if (mode == NoteSheetMode.TextEdit) {
                                "修改正文（跨段用换行分隔）"
                            } else {
                                "写点批注（可不填）"
                            },
                            style = NoteTextStyle,
                            color = p.muted2,
                        )
                    }
                    // 选区手柄也自绘（与正文同一套圆点）：系统那对水滴形手柄由字段自己的弹出层画，
                    // 没有公开 API 换样式，只能把它的墨色设成透明，再按同一份文本布局画我们的圆点。
                    // 命中仍由那个隐形手柄接管，拖动照旧改选区，只是看不见系统外观。
                    // 字段内部滚动时拿不到行位置（与自绘光标同一限制），手柄退回系统那套。
                    val baseSelection = LocalTextSelectionColors.current
                    CompositionLocalProvider(
                        LocalTextSelectionColors provides TextSelectionColors(
                            handleColor = if (selfCaret) Color.Transparent else baseSelection.handleColor,
                            // 选中底色与正文同一块蓝（同常量，不做第二套配色）。
                            backgroundColor = Color(SELECTION_FILL_ARGB),
                        ),
                    ) {
                        BasicTextField(
                            value = value,
                            onValueChange = {
                                value = it
                                // 记住这一模式最近一次真实选区：点操作栏失焦时 BasicTextField 会先把
                                // 手里的选区收成光标（deselect），暂存早于失焦的选区，切模式才恢复得回来。
                                // 收拢成光标的变更不写暂存，否则失焦那一下就把选区盖掉了。
                                if (!it.selection.collapsed) {
                                    if (mode == NoteSheetMode.TextEdit) {
                                        textEditInput = it.withoutComposition()
                                    } else {
                                        annotationInput = it.withoutComposition()
                                    }
                                }
                                onTextChange(it.text)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focus)
                                .onFocusChanged { focused = it.isFocused }
                                .onSizeChanged { fieldHeightPx = it.height },
                            textStyle = NoteTextStyle.copy(color = p.text),
                            visualTransformation = visual,
                            // 光标用正文墨色，不用批注色：高亮色槽默认是 20% 透明度的荧光笔底色（`0x33…`），
                            // 拿它画光标压在卡片的浅底上几乎看不见。
                            cursorBrush = if (selfCaret) SolidColor(Color.Transparent) else SolidColor(p.text),
                            onTextLayout = { textLayout = it },
                            maxLines = if (mode == NoteSheetMode.TextEdit) fieldMaxLines else NOTE_MAX_LINES,
                        )
                    }
                    // 自绘光标 / 选区手柄：只有「位置处在这一版里」时才画。
                    // 光标（选区收拢）走正文墨色；选中一段时改画两端圆点，位置与正文里的手柄同口径
                    // （贴着行下缘、白边蓝芯），读者在输入区与正文看到的是同一套东西。
                    if (selfCaret && focused) {
                        Canvas(Modifier.matchParentSize()) {
                            val l = textLayout ?: return@Canvas
                            val sel = value.selection
                            val len = l.layoutInput.text.length
                            if (sel.collapsed) {
                                if (!caretOn) return@Canvas
                                val rect = l.getCursorRect(sel.start.coerceIn(0, len))
                                // 光标已经落到底边之外（滚动态检测晚一帧）：这一帧宁可不画，
                                // 也不要画在框外的错误位置。
                                if (rect.top >= size.height) return@Canvas
                                val w = CaretWidth.toPx()
                                val h = rect.height.takeIf { it > 0f } ?: l.size.height.toFloat()
                                drawRoundRect(
                                    color = p.text,
                                    topLeft = Offset(rect.left - w / 2f, rect.top),
                                    size = Size(w, h),
                                    cornerRadius = CornerRadius(w / 2f),
                                )
                            } else {
                                val r = SELECTION_HANDLE_RADIUS_DP.dp.toPx()
                                val white = Color.White
                                val ink = Color(SELECTION_HANDLE_ARGB)
                                for (rect in listOf(
                                    l.getCursorRect(sel.start.coerceIn(0, len)),
                                    l.getCursorRect(sel.end.coerceIn(0, len)),
                                )) {
                                    val c = Offset(
                                        x = rect.left.coerceIn(r, (size.width - r).coerceAtLeast(r)),
                                        y = rect.bottom.coerceIn(r, (size.height - r).coerceAtLeast(r)),
                                    )
                                    drawCircle(color = white, radius = r + 2f, center = c)
                                    drawCircle(color = ink, radius = r, center = c)
                                }
                            }
                        }
                    }
                }
            }
            // 这里不再有第二个「完成」：提交统一走操作栏右侧那一个（D-28）。
            Spacer(Modifier.width(2.dp))
        }
        // 键盘之外的最后一段留白：贴边太紧时手指不好点。
        Spacer(Modifier.height(4.dp))
    }
}

/**
 * 卡片进 / 出场的位移时长（毫秒）：卡片从「整卡在屏幕下沿之外」走到「贴住键盘上沿」那一段。
 * 贴着键盘的那一段由 [AnnotationSheet] 的 `imePx` 逐帧带着走（键盘升多快它就多快）。
 */
internal const val SHEET_SLIDE_MS = 200

/** 输入框的最小高度（一行）：批注与正文修改同高，内容多行时才一起长高。 */
private val NOTE_FIELD_MIN_HEIGHT = 34.dp

/** 批注输入框最多显示几行（超出后字段内部滚动）。 */
private const val NOTE_MAX_LINES = 4

/** 正文修改输入框最多显示几行：**只是兜底上界**，实际按可用高度算（见 [AnnotationSheet]）。 */
private const val TEXT_EDIT_MAX_LINES = 60

/** 卡片上方留给「点卡外取消」的行数：这张卡没有取消按钮，那一块必须点得到正文。 */
private const val SHEET_CANCEL_RESERVE_LINES = 3

/** 输入行与输入框自身的固定占高（上下内边距 + 分隔线 + 卡片底部留白）。 */
private val NoteFieldChrome = 16.dp + 14.dp + 1.dp + 4.dp

/** 输入框正文与提示字共用的字面（两者行高必须一致，否则空框和有字时高度不同）。 */
private val NoteTextLineHeight = 23.sp
private val NoteTextStyle = TextStyle(fontSize = 16.sp, lineHeight = NoteTextLineHeight)

/**
 * 新开一张卡 / 第一次进某一模式时输入框的初始选区。
 *
 * 正文修改整段全选：读者直接打字就是整段替换，不用先手动全选（用户定口）。
 * 批注从末尾起笔（空框时就是 0）。
 */
private fun defaultInput(text: String, mode: NoteSheetMode): TextFieldValue =
    if (mode == NoteSheetMode.TextEdit) {
        TextFieldValue(text, TextRange(0, text.length))
    } else {
        TextFieldValue(text, TextRange(text.length))
    }

/**
 * 暂存只留文字与选区：输入法还没上屏的拼写（composition）属于**当前这次**输入会话，
 * 切模式会先失焦、结束会话，恢复时把旧 composition 带回来只会让输入法停在半截状态。
 */
private fun TextFieldValue.withoutComposition(): TextFieldValue = TextFieldValue(text, selection)

/**
 * 外部文字换了以后，输入框里原来的选区该落到哪。
 *
 * 这条规则服务「调整正文选区时输入框跟着换文字」：开卡默认整段全选、读者手选的一段都保留；
 * 读者把选区收成光标（取消全选）后，下次换文字要重新整段全选（与没取消过一样）。
 * 只有「手选了中间某一段」才保留偏移。
 */
private fun selectionForChangedText(old: TextFieldValue, text: String): TextRange = when {
    // 新开卡时原来还是空的：光标落在末尾（随后由正文修改规则整段全选）。
    old.text.isEmpty() -> TextRange(text.length)
    // 之前是整段全选（开卡默认，或上一次跟着正文选区换过来的）⇒ 新文字照样整段全选。
    old.selection.start == 0 && old.selection.end == old.text.length -> TextRange(0, text.length)
    // 读者在输入区里点了一下、把选区收成一个光标（取消全选）：下次正文选区换文字时
    // **重新整段全选**，跟没取消过一样（用户定口）。只有「手选了中间某一段」才保留偏移。
    old.selection.collapsed -> TextRange(0, text.length)
    // 手选的某一段：偏移照旧，只把越界的那头收进新文字里。
    else -> TextRange(
        old.selection.start.coerceIn(0, text.length),
        old.selection.end.coerceIn(0, text.length),
    )
}

/** 自绘光标的宽度与闪烁周期（毫秒）：硬开关，不做系统光标那种透明度渐变。 */
private val CaretWidth = 2.dp
private const val CARET_BLINK_MS = 500L

/**
 * 等键盘起步的上限（毫秒）：光标落进输入框后宿主才去叫键盘，键盘窗口要过几十毫秒才开始升。
 * 超过这个时限还没等到（外接实体键盘 / 系统压根不给逐帧值），卡片就自己走，不会卡在屏幕外。
 */
internal const val SHEET_IME_WAIT_MS = 200

/**
 * 卡片升起度（D-30）：0 = 整张卡片在屏幕下沿之外，1 = 卡片贴在键盘上沿。
 *
 * 关键在**起步时刻**：光标一落进输入框，宿主就去叫键盘，但键盘窗口要再过几十毫秒才开始升。
 * 卡片如果这时已经自己往上滑，读者看到的就是「先弹卡片、再顶键盘」——两段（2026-11-03 用户复报）。
 * 所以这里等 [imePx] 离开 0（= 键盘真的开始升）才放开闸门，两者同一时刻起步：键盘压在卡片下沿上，
 * 卡片看着就是从键盘后面长出来的；键盘落回去时同理被它一口吞掉。
 *
 * [gateOnIme] 为 false 时（宿主压根没有逐帧 IME 值：桌面、Android 10 及以下）不等，立刻走。
 * 等待也有上限（[SHEET_IME_WAIT_MS]），等不到就自己走——键盘真的不来时卡片不能永远藏在屏幕外。
 */
@Composable
internal fun rememberSheetReveal(visible: Boolean, imePx: Float, gateOnIme: Boolean): Float {
    var armed by remember { mutableStateOf(!gateOnIme) }
    // 先声明「开闸前的复位 + 看门狗」，再声明「键盘一开始升就开闸」：同一帧里后者覆盖前者。
    LaunchedEffect(visible, gateOnIme) {
        if (!gateOnIme) {
            armed = true
            return@LaunchedEffect
        }
        if (!visible) {
            armed = false
            return@LaunchedEffect
        }
        delay(SHEET_IME_WAIT_MS.toLong())
        armed = true
    }
    LaunchedEffect(visible, imePx > 0f) {
        if (visible && imePx > 0f) armed = true
    }
    return animateFloatAsState(
        targetValue = if (visible && armed) 1f else 0f,
        animationSpec = tween(SHEET_SLIDE_MS),
        label = "annotationSheetReveal",
    ).value
}



