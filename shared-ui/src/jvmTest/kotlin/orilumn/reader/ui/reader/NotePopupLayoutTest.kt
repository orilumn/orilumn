package orilumn.reader.ui.reader

import orilumn.reader.engine.NoteAnchorMetrics
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.roundToInt

/** 折叠批注浮窗的段落排版换算：与嵌入多行批注同一套锚点叶口径（方案 §8.5）。 */
class NotePopupLayoutTest {

    private val metrics = NoteAnchorMetrics(
        fontSizePx = 20f,
        lineHeightRatio = 1.6f,
        textIndentPx = 40f,
        marginTopPx = 20f,
    )

    @Test
    fun `单段批注不产生段距，给出候选首行缩进与锚点叶行高`() {
        val layout = notePopupLayoutOf("一句单行批注", notePx = 10f, metrics = metrics)
        // 缩进值由渲染侧按实际折行决定用不用：一行排完的短段不缩进。
        assertEquals(20f, layout.firstLineIndentPx, 0.001f)
        assertEquals(0, layout.paragraphGapPx)
        // 单段多行（软换行）与嵌入多行批注同口径：10 × 1.6。
        assertEquals(16, layout.lineHeightPx)
    }

    @Test
    fun `多行批注按批注字号与锚点叶字号之比换算缩进与段距`() {
        val layout = notePopupLayoutOf("第一段\n第二段", notePx = 10f, metrics = metrics)
        assertEquals(20f, layout.firstLineIndentPx, 0.001f)
        assertEquals(10, layout.paragraphGapPx)
        assertEquals(16, layout.lineHeightPx)
    }

    @Test
    fun `缺锚点度量时退回默认行高且不缩进不加段距`() {
        val layout = notePopupLayoutOf("第一段\n第二段", notePx = 10f, metrics = null)
        assertEquals(0f, layout.firstLineIndentPx, 0.001f)
        assertEquals(0, layout.paragraphGapPx)
        assertEquals((10f * NOTE_BUBBLE_LINE_RATIO).roundToInt(), layout.lineHeightPx)
    }
}
