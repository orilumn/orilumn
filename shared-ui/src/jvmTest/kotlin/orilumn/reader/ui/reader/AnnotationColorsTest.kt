package orilumn.reader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle
import orilumn.reader.data.settings.ReaderSettings

/**
 * 标注色槽辅助函数的锁：默认槽、越界回退、只换 RGB / alpha 时另一通道不被破坏。
 *
 * 颜色是创建当时的快照，所以这里尤其要锁「改槽不回溯」所依赖的纯函数语义；
 * 面板与浮动菜单都只调这些函数，不各自再写一套位运算。
 */
class AnnotationColorsTest {

    @Test
    fun `default color follows configured slot`() {
        val s = ReaderSettings.DEFAULT.copy(highlightDefaultSlot = 2, underlineDefaultSlot = 4)
        assertEquals(
            ReaderSettings.DEFAULT_HIGHLIGHT_COLOR_SLOTS[2],
            annotationDefaultColor(s, AnnotationKind.Highlight),
        )
        assertEquals(
            ReaderSettings.DEFAULT_UNDERLINE_COLOR_SLOTS[4],
            annotationDefaultColor(s, AnnotationKind.Underline),
        )
    }

    @Test
    fun `last used line style falls back to straight`() {
        assertEquals(AnnotationLineStyle.Straight, annotationLastLineStyleOf(ReaderSettings.DEFAULT))
        listOf(
            AnnotationLineStyle.Wavy,
            AnnotationLineStyle.Dashed,
        ).forEach { style ->
            assertEquals(
                style,
                annotationLastLineStyleOf(ReaderSettings.DEFAULT.copy(annotationLastLineStyle = style.wire)),
            )
        }
        // 未知值（老存档缺键 / 手改配置）按实线。
        assertEquals(
            AnnotationLineStyle.Straight,
            annotationLastLineStyleOf(ReaderSettings.DEFAULT.copy(annotationLastLineStyle = "dotted")),
        )
        // 已移除的删除线（老存档里可能还留着 "strike"）同样落回实线。
        assertEquals(
            AnnotationLineStyle.Straight,
            annotationLastLineStyleOf(ReaderSettings.DEFAULT.copy(annotationLastLineStyle = "strike")),
        )
    }

    @Test
    fun `last used kind falls back to highlight`() {
        assertEquals(AnnotationKind.Highlight, annotationLastKindOf(ReaderSettings.DEFAULT))
        assertEquals(
            AnnotationKind.Underline,
            annotationLastKindOf(ReaderSettings.DEFAULT.copy(annotationLastKind = "underline")),
        )
        // 未知值（老存档缺键 / 手改配置 / 批注类）一律按高亮，菜单不会停在没有色槽的类别上。
        assertEquals(
            AnnotationKind.Highlight,
            annotationLastKindOf(ReaderSettings.DEFAULT.copy(annotationLastKind = "note")),
        )
    }

    @Test
    fun `remembering a kind changes only the last kind`() {
        val s = ReaderSettings.DEFAULT.copy(annotationLastKind = "underline", highlightDefaultSlot = 2)
        val next = withAnnotationLastKind(s, AnnotationKind.Highlight)
        assertEquals(AnnotationKind.Highlight, annotationLastKindOf(next))
        // 只记类别：两套色槽与默认格、线型偏好一概不动。
        assertEquals(s.highlightColorSlots, next.highlightColorSlots)
        assertEquals(s.underlineColorSlots, next.underlineColorSlots)
        assertEquals(s.highlightDefaultSlot, next.highlightDefaultSlot)
        assertEquals(s.underlineDefaultSlot, next.underlineDefaultSlot)
        assertEquals(s.annotationLastLineStyle, next.annotationLastLineStyle)
    }

    @Test
    fun `selection action remembers edit as a third choice`() {
        // 默认高亮；划线 / 修订各自解析回来；未知值按高亮。
        assertEquals(SelectionAction.Highlight, selectionActionOf(ReaderSettings.DEFAULT))
        assertEquals(
            SelectionAction.Underline,
            selectionActionOf(ReaderSettings.DEFAULT.copy(annotationLastKind = "underline")),
        )
        assertEquals(
            SelectionAction.Edit,
            selectionActionOf(ReaderSettings.DEFAULT.copy(annotationLastKind = "edit")),
        )
        assertEquals(
            SelectionAction.Highlight,
            selectionActionOf(ReaderSettings.DEFAULT.copy(annotationLastKind = "note")),
        )
    }

    @Test
    fun `remembering edit writes the third action and nothing else`() {
        val s = ReaderSettings.DEFAULT.copy(annotationLastKind = "underline", underlineDefaultSlot = 3)
        val next = withSelectionAction(s, SelectionAction.Edit)
        assertEquals("edit", next.annotationLastKind)
        assertEquals(SelectionAction.Edit, selectionActionOf(next))
        // 修订不是标注类别：批注卡仍按高亮兜底，不会停在没有色槽的类别上。
        assertEquals(AnnotationKind.Highlight, annotationLastKindOf(next))
        // 只记操作：色槽 / 线型一概不动。
        assertEquals(s.highlightColorSlots, next.highlightColorSlots)
        assertEquals(s.underlineColorSlots, next.underlineColorSlots)
        assertEquals(s.highlightDefaultSlot, next.highlightDefaultSlot)
        assertEquals(s.underlineDefaultSlot, next.underlineDefaultSlot)
        assertEquals(s.annotationLastLineStyle, next.annotationLastLineStyle)
    }

    @Test
    fun `commit color never borrows the other kind's pick`() {
        val s = ReaderSettings.DEFAULT
        val highlightPick = mapOf(AnnotationKind.Highlight to ReaderSettings.DEFAULT_HIGHLIGHT_COLOR_SLOTS[2])
        // 高亮那一行点过色、随后切到划线落笔：只能取划线默认色，
        // 不能把半透明的高亮底色当成墨线（反方向则会把不透明墨色糊成底色）。
        assertEquals(
            annotationDefaultColor(s, AnnotationKind.Underline),
            annotationCommitColor(s, AnnotationKind.Underline, highlightPick),
        )
        // 本类别点过的颜色优先。
        assertEquals(
            ReaderSettings.DEFAULT_HIGHLIGHT_COLOR_SLOTS[2],
            annotationCommitColor(s, AnnotationKind.Highlight, highlightPick),
        )
        val underlinePick = mapOf(AnnotationKind.Underline to 0xFF112233.toInt())
        assertEquals(
            annotationDefaultColor(s, AnnotationKind.Highlight),
            annotationCommitColor(s, AnnotationKind.Highlight, underlinePick),
        )
    }

    @Test
    fun `swatch of each kind ignores the other kind`() {
        val highlight = ReaderSettings.DEFAULT_HIGHLIGHT_COLOR_SLOTS
        val underline = ReaderSettings.DEFAULT_UNDERLINE_COLOR_SLOTS
        // 换另一类的色槽与默认格，本类样张纹丝不动。
        assertEquals(
            highlight[0],
            annotationSwatchColor(highlight, 0, underline, 3, AnnotationKind.Highlight, null),
        )
        assertEquals(
            underline[3],
            annotationSwatchColor(highlight, 4, underline, 3, AnnotationKind.Underline, null),
        )
    }

    @Test
    fun `swatch follows only a record of the same kind`() {
        val highlight = ReaderSettings.DEFAULT_HIGHLIGHT_COLOR_SLOTS
        val underline = ReaderSettings.DEFAULT_UNDERLINE_COLOR_SLOTS
        val mark = Annotation(
            bookId = 1,
            chapter = 0,
            charStart = 0,
            charEnd = 3,
            kind = AnnotationKind.Highlight,
            color = 0x66FF0000,
        )
        // 编辑高亮：高亮样张跟着它；划线样张仍是划线默认色（不能借用高亮的底色）。
        assertEquals(0x66FF0000, annotationSwatchColor(highlight, 0, underline, 1, AnnotationKind.Highlight, mark))
        assertEquals(underline[1], annotationSwatchColor(highlight, 0, underline, 1, AnnotationKind.Underline, mark))
    }

    @Test
    fun `sample color follows the effective color only for the kind in use`() {
        // 编辑一条颜色不在默认格里的老划线：样张跟记录色（与色槽环同源），
        // 高亮样张不被带跑；新建（无有效色）各回各自默认格。忽略任一条，
        // 就会出现「环在一格、样张按默认格画」的不一致。
        val recordColor = 0xFF1E88E5.toInt()
        val highlightDefault = ReaderSettings.DEFAULT_HIGHLIGHT_COLOR_SLOTS[0]
        val underlineDefault = ReaderSettings.DEFAULT_UNDERLINE_COLOR_SLOTS[2]
        assertEquals(
            recordColor,
            annotationSampleColor(recordColor, AnnotationKind.Underline, AnnotationKind.Underline, underlineDefault),
        )
        assertEquals(
            highlightDefault,
            annotationSampleColor(recordColor, AnnotationKind.Underline, AnnotationKind.Highlight, highlightDefault),
        )
        assertEquals(
            underlineDefault,
            annotationSampleColor(null, AnnotationKind.Underline, AnnotationKind.Underline, underlineDefault),
        )
    }

    @Test
    fun `highlight to underline conversion never carries the highlight color`() {
        val s = ReaderSettings.DEFAULT.copy(underlineDefaultSlot = 2)
        val highlight = Annotation(
            bookId = 1,
            chapter = 0,
            charStart = 0,
            charEnd = 3,
            kind = AnnotationKind.Highlight,
            color = 0x73FFD54F,
        )
        val underline = highlight.copy(kind = AnnotationKind.Underline, color = 0xFF1E88E5.toInt())
        assertEquals(annotationDefaultColor(s, AnnotationKind.Underline), annotationUnderlineInkColor(highlight, s))
        assertEquals(0xFF1E88E5.toInt(), annotationUnderlineInkColor(underline, s))
        assertEquals(annotationDefaultColor(s, AnnotationKind.Underline), annotationUnderlineInkColor(null, s))
    }

    @Test
    fun `underline to highlight conversion never carries the ink color`() {
        val s = ReaderSettings.DEFAULT.copy(highlightDefaultSlot = 1)
        val underline = Annotation(
            bookId = 1,
            chapter = 0,
            charStart = 0,
            charEnd = 3,
            kind = AnnotationKind.Underline,
            color = 0xFF1E88E5.toInt(),
        )
        val highlight = underline.copy(kind = AnnotationKind.Highlight, color = 0x73FFD54F)
        assertEquals(annotationDefaultColor(s, AnnotationKind.Highlight), annotationHighlightFillColor(underline, s))
        assertEquals(0x73FFD54F, annotationHighlightFillColor(highlight, s))
        assertEquals(annotationDefaultColor(s, AnnotationKind.Highlight), annotationHighlightFillColor(null, s))
    }

    @Test
    fun `switching an underline to highlight really changes the kind`() {
        val s = ReaderSettings.DEFAULT.copy(highlightDefaultSlot = 1)
        val underline = Annotation(
            bookId = 1,
            chapter = 0,
            charStart = 0,
            charEnd = 3,
            kind = AnnotationKind.Underline,
            color = 0xFF1E88E5.toInt(),
            lineStyle = AnnotationLineStyle.Wavy,
            note = "嗯",
        )
        val next = annotationAfterEdit(
            current = underline,
            kind = AnnotationKind.Highlight,
            lineStyle = AnnotationLineStyle.Wavy,
            pickedColor = null,
            note = "嗯",
            settings = s,
        )!!
        // 记录必须真的换成高亮：只换颜色的话，高亮那半透明的底色会被当成墨线画出一条线。
        assertEquals(AnnotationKind.Highlight, next.kind)
        assertEquals(annotationDefaultColor(s, AnnotationKind.Highlight), next.color)
        assertEquals(AnnotationLineStyle.Straight, next.lineStyle)
        assertEquals("嗯", next.note)
    }

    @Test
    fun `switching kind uses the colour slot the reader just tapped`() {
        val s = ReaderSettings.DEFAULT
        val underline = Annotation(
            bookId = 1,
            chapter = 0,
            charStart = 0,
            charEnd = 3,
            kind = AnnotationKind.Underline,
            color = 0xFF1E88E5.toInt(),
        )
        val next = annotationAfterEdit(
            current = underline,
            kind = AnnotationKind.Highlight,
            lineStyle = AnnotationLineStyle.Straight,
            pickedColor = 0x73FFEB3B,
            note = null,
            settings = s,
        )!!
        assertEquals(0x73FFEB3B, next.color)
    }

    @Test
    fun `editing a record without changes writes nothing`() {
        val s = ReaderSettings.DEFAULT
        val current = Annotation(
            bookId = 1,
            chapter = 0,
            charStart = 0,
            charEnd = 3,
            kind = AnnotationKind.Highlight,
            color = 0x73FFD54F,
            note = "嗯",
        )
        assertEquals(
            null,
            annotationAfterEdit(
                current = current,
                kind = current.kind,
                lineStyle = current.lineStyle,
                pickedColor = null,
                note = current.note,
                settings = s,
            ),
        )
        // 只改文字也是改动。
        assertEquals(
            "嗯嗯",
            annotationAfterEdit(
                current = current,
                kind = current.kind,
                lineStyle = current.lineStyle,
                pickedColor = null,
                note = "嗯嗯",
                settings = s,
            )?.note,
        )
    }

    @Test
    fun `editing only the range writes the new range and quote`() {
        val s = ReaderSettings.DEFAULT
        val current = Annotation(
            bookId = 1,
            chapter = 0,
            charStart = 0,
            charEnd = 3,
            kind = AnnotationKind.Highlight,
            color = 0x73FFD54F,
            note = "嗯",
            quote = "旧摘录",
        )
        val next = annotationAfterEdit(
            current = current,
            kind = current.kind,
            lineStyle = current.lineStyle,
            pickedColor = null,
            note = current.note,
            settings = s,
            charStart = 2,
            charEnd = 7,
            quote = "新摘录",
        )!!
        assertEquals(2, next.charStart)
        assertEquals(7, next.charEnd)
        assertEquals("新摘录", next.quote)
        // 样式与批注文字没动。
        assertEquals(current.kind, next.kind)
        assertEquals(current.color, next.color)
        assertEquals(current.note, next.note)
    }

    @Test
    fun `changing the line style keeps the underline ink`() {
        val s = ReaderSettings.DEFAULT.copy(underlineDefaultSlot = 3)
        val underline = Annotation(
            bookId = 1,
            chapter = 0,
            charStart = 0,
            charEnd = 3,
            kind = AnnotationKind.Underline,
            color = 0xFF1E88E5.toInt(),
        )
        val next = annotationAfterEdit(
            current = underline,
            kind = AnnotationKind.Underline,
            lineStyle = AnnotationLineStyle.Wavy,
            pickedColor = null,
            note = null,
            settings = s,
        )!!
        assertEquals(AnnotationLineStyle.Wavy, next.lineStyle)
        assertEquals(0xFF1E88E5.toInt(), next.color)
    }

    @Test
    fun `line style is only stored on underlines`() {
        assertEquals(AnnotationLineStyle.Wavy, annotationLineStyleFor(AnnotationKind.Underline, AnnotationLineStyle.Wavy))
        // 高亮不画线：存进去也没意义，还会污染划线菜单的初始值。
        assertEquals(AnnotationLineStyle.Straight, annotationLineStyleFor(AnnotationKind.Highlight, AnnotationLineStyle.Wavy))
    }

    @Test
    fun `picking a line style also remembers underline as last kind`() {
        val s = ReaderSettings.DEFAULT.copy(annotationLastKind = "highlight")
        val next = withAnnotationLastLineStyle(s, AnnotationLineStyle.Dashed)
        assertEquals(AnnotationKind.Underline, annotationLastKindOf(next))
        assertEquals(AnnotationLineStyle.Dashed, annotationLastLineStyleOf(next))
        // 点线型不该动颜色槽与默认格。
        assertEquals(s.highlightDefaultSlot, next.highlightDefaultSlot)
        assertEquals(s.underlineDefaultSlot, next.underlineDefaultSlot)
    }

    @Test
    fun `invalid default slot is clamped`() {
        val s = ReaderSettings.DEFAULT.copy(highlightDefaultSlot = 99, underlineDefaultSlot = -7)
        assertEquals(
            ReaderSettings.DEFAULT_HIGHLIGHT_COLOR_SLOTS.last(),
            annotationDefaultColor(s, AnnotationKind.Highlight),
        )
        assertEquals(
            ReaderSettings.DEFAULT_UNDERLINE_COLOR_SLOTS.first(),
            annotationDefaultColor(s, AnnotationKind.Underline),
        )
    }

    @Test
    fun `empty slots fall back to factory colors`() {
        val s = ReaderSettings.DEFAULT.copy(
            highlightColorSlots = emptyList(),
            underlineColorSlots = emptyList(),
        )
        assertEquals(DEFAULT_HIGHLIGHT_ARGB, annotationDefaultColor(s, AnnotationKind.Highlight))
        assertEquals(DEFAULT_UNDERLINE_ARGB, annotationDefaultColor(s, AnnotationKind.Underline))
    }

    @Test
    fun `with slot changes only the target slot`() {
        val before = ReaderSettings.DEFAULT
        val after = withAnnotationColorSlot(before, AnnotationKind.Highlight, 3, 0x80112233.toInt())
        assertEquals(0x80112233.toInt(), after.highlightColorSlots[3])
        assertEquals(before.highlightColorSlots[0], after.highlightColorSlots[0])
        assertEquals(before.underlineColorSlots, after.underlineColorSlots)
        assertEquals(before.highlightDefaultSlot, after.highlightDefaultSlot)
    }

    @Test
    fun `with default slot clamps and leaves colors untouched`() {
        val before = ReaderSettings.DEFAULT
        val after = withAnnotationDefaultSlot(before, AnnotationKind.Underline, 99)
        assertEquals(before.underlineColorSlots.lastIndex, after.underlineDefaultSlot)
        assertEquals(before.underlineColorSlots, after.underlineColorSlots)
    }

    @Test
    fun `restoring panel colors resets both kinds and keeps the default slot`() {
        val before = ReaderSettings.DEFAULT.copy(
            highlightColorSlots = List(5) { 0xFF112233.toInt() },
            underlineColorSlots = List(5) { 0xFF445566.toInt() },
            highlightDefaultSlot = 3,
            underlineDefaultSlot = 2,
        )
        val after = withDefaultAnnotationColorSlots(before)
        assertEquals(ReaderSettings.DEFAULT_HIGHLIGHT_COLOR_SLOTS, after.highlightColorSlots)
        assertEquals(ReaderSettings.DEFAULT_UNDERLINE_COLOR_SLOTS, after.underlineColorSlots)
        // 新建标注用哪一格不归笔记页管：恢复颜色不动默认格。
        assertEquals(3, after.highlightDefaultSlot)
        assertEquals(2, after.underlineDefaultSlot)
    }

    @Test
    fun `rgb edit preserves alpha and alpha edit preserves rgb`() {
        val original = 0x73FFD54F
        val rgb = 0xFF1E88E5.toInt()
        val rgbChanged = annotationWithRgb(original, rgb)
        assertEquals(0x73, annotationAlpha(rgbChanged))
        assertEquals(0x1E88E5, rgbChanged and 0x00FFFFFF)

        val alphaChanged = annotationWithAlpha(original, 0xFF)
        assertEquals(0xFF, annotationAlpha(alphaChanged))
        assertEquals(original and 0x00FFFFFF, alphaChanged and 0x00FFFFFF)
    }

    @Test
    fun `single channel edit keeps the other channels and alpha`() {
        val original = 0x73112233
        val red = annotationWithChannel(original, 16, 0xAA)
        assertEquals(0xAA, annotationRed(red))
        assertEquals(0x22, annotationGreen(red))
        assertEquals(0x33, annotationBlue(red))
        assertEquals(0x73, annotationAlpha(red))
        val green = annotationWithChannel(original, 8, 0xBB)
        assertEquals(0x11, annotationRed(green))
        assertEquals(0xBB, annotationGreen(green))
        assertEquals(0x33, annotationBlue(green))
        val blue = annotationWithChannel(original, 0, 0xCC)
        assertEquals(0x11, annotationRed(blue))
        assertEquals(0x22, annotationGreen(blue))
        assertEquals(0xCC, annotationBlue(blue))
    }

    @Test
    fun `alpha percent conversion clamps and round-trips common values`() {
        assertEquals(0, annotationAlphaFromPercent(-10f))
        assertEquals(255, annotationAlphaFromPercent(120f))
        for (percent in listOf(0f, 25f, 50f, 75f, 100f)) {
            val alpha = annotationAlphaFromPercent(percent)
            assertTrue(alpha in 0..255)
            assertEquals(percent, annotationAlphaPercent(annotationWithAlpha(0x00000000, alpha)), 0.51f)
        }
    }

    @Test
    fun `menu swatch keeps highlight and underline slots independent`() {
        val highlight = listOf(0x33FF0000.toInt(), 0x3300FF00, 0x330000FF, 0x33FFFF00, 0x33FF00FF.toInt())
        val underline = listOf(0xFF112233.toInt(), 0xFF445566.toInt(), 0xFF778899.toInt())
        // 刚在高亮行点了第 5 格（高亮默认槽 = 4），划线默认槽仍是第 2 格。
        assertEquals(
            underline[1],
            annotationSwatchColor(highlight, 4, underline, 1, AnnotationKind.Underline, null),
        )
        assertEquals(
            highlight[4],
            annotationSwatchColor(highlight, 4, underline, 1, AnnotationKind.Highlight, null),
        )
    }

    @Test
    fun `editing one kind never paints the other kind's swatch`() {
        val highlight = listOf(0x33FF0000.toInt(), 0x3300FF00)
        val underline = listOf(0xFF112233.toInt(), 0xFF445566.toInt())
        val editingHighlight = Annotation(
            bookId = 1,
            chapter = 0,
            charStart = 0,
            charEnd = 4,
            kind = AnnotationKind.Highlight,
            color = 0x3300FF00,
        )
        // 正在编辑高亮：划线样张仍取划线默认槽，不跟着高亮的半透明底色走。
        assertEquals(
            underline[0],
            annotationSwatchColor(highlight, 1, underline, 0, AnnotationKind.Underline, editingHighlight),
        )
        // 编辑本类别时跟着记录自己的颜色。
        assertEquals(
            0x3300FF00,
            annotationSwatchColor(highlight, 1, underline, 0, AnnotationKind.Highlight, editingHighlight),
        )
        // 编辑划线时同理，且越界槽位钳到有效范围。
        val editingUnderline = editingHighlight.copy(kind = AnnotationKind.Underline, color = underline[1])
        assertEquals(
            underline[1],
            annotationSwatchColor(highlight, 9, underline, 9, AnnotationKind.Underline, editingUnderline),
        )
        assertEquals(
            highlight[1],
            annotationSwatchColor(highlight, 9, underline, 9, AnnotationKind.Highlight, editingUnderline),
        )
    }

    @Test
    fun `complement ring rotates hue and stays opaque`() {
        // 正红 → 青：红通道压到最低，绿蓝抬起；圈不跟色槽的透明度走。
        val cyan = annotationComplementRingColor(0x80FF0000.toInt())
        assertEquals(0xFF, annotationAlpha(cyan))
        assertTrue(annotationRed(cyan) < 40)
        assertTrue(annotationGreen(cyan) > 180)
        assertTrue(annotationBlue(cyan) > 180)

        // 深藏青（划线墨色）→ 亮橙：暗色槽的圈要提亮，不能跟着一起暗下去。
        val orange = annotationComplementRingColor(0xFF112233.toInt())
        assertEquals(0xFF, annotationAlpha(orange))
        assertTrue(annotationRed(orange) > 200)
        assertTrue(annotationBlue(orange) < 80)

        // 色槽的 alpha 不参与：同一 RGB、不同透明度给出同一圈色。
        assertEquals(cyan, annotationComplementRingColor(0xFFFF0000.toInt()))
    }
}
