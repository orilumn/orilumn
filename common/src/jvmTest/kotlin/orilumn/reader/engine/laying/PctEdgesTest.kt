package orilumn.reader.engine.laying

import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.LightCssParser
import orilumn.reader.engine.css.StyleComputer
import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * CSS 2.1 §8.3 / §8.4：百分比外边距与内边距的**四个方向全部按包含块宽度**解析。
 *
 * 曾经的实现把 `%` 当字号百分比（`40% × 13.9px ≈ 5.6px`），于是 `.shadow{margin-right:40%}`
 * 这种「卡片只占六成宽」的写法会被排成满宽，内层盒的边框顶到版心边缘（真书 `制作说明` 页）。
 * 现在级联只留 [ComputedStyle.marginPct]/[ComputedStyle.paddingPct] 的百分比分量，由排版层
 * 在知道包含块宽的层次解析——本用例同时锁住「解析值」与「重/轻两路几何一致」。
 */
class PctEdgesTest {

    private fun text(t: String) = MarkupElement("#text", text = t)
    private fun node(tag: String, attrs: Map<String, String> = emptyMap(), children: List<MarkupElement> = emptyList()) =
        MarkupElement(tag, attrs, children)

    private fun linkParents(n: MarkupElement, p: MarkupElement?) {
        n.parent = p
        for (c in n.children) linkParents(c, n)
    }

    private fun styles(root: MarkupElement, css: String): Map<MarkupElement, ComputedStyle> =
        StyleComputer(16f, LightCssParser().parse(""), listOf(LightCssParser().parse(css))).compute(root)

    /** 级联结果：百分比分量单独保留，`margin` 里仍是旧的按字号近似（兼容未接线路径）。 */
    @Test
    fun `百分比外边距在级联后以分量形式保留`() {
        val shadow = node("div", mapOf("class" to "shadow"), listOf(text("x")))
        val root = node("body", children = listOf(shadow))
        linkParents(root, null)
        val s = styles(root, ".shadow { margin: 0px 40% -10px 0px; padding: 10%; }").getValue(shadow)
        // 百分比分量：0.4 / 0.1（0 表示该边不是百分比）
        val mpct = s.marginPct!!
        val ppct = s.paddingPct!!
        assertEquals(0.4f, mpct.right, 0.0001f)
        assertEquals(0f, mpct.left, 0.0001f)
        assertEquals(0.1f, ppct.left, 0.0001f)
        // 旧近似值仍留在 px 字段里（16px 字号的 40%），供未接线路径使用
        assertEquals(6.4f, s.margin.right, 0.0001f)
        // 非百分比边照常解析
        assertEquals(-10f, s.margin.bottom, 0.0001f)
    }

    /** 排版：`.shadow` 的右外边距 = 包含块宽（500）× 40% = 200，卡片刻意只占六成宽。 */
    @Test
    fun `百分比外边距按包含块宽度解析`() {
        val shadow = node("div", mapOf("class" to "shadow"), listOf(text("x")))
        val root = node("body", children = listOf(shadow))
        linkParents(root, null)
        val css = ".shadow { margin: 0px 40% -10px 0px; padding: 10%; }"
        val sm = styles(root, css)
        val laid = NormalFlowLayout.layout(root, sm, object : ParagraphBreaker {
            override fun breakLines(
                text: CharSequence, fontSizePx: Float, lineHeightRatio: Float, widthPx: Int,
                alignment: orilumn.reader.engine.css.TextAlign, tag: String?,
                families: List<String>, weight: Int, italic: Boolean, monospace: Boolean,
            ) = listOf(BrokenLine(text.indices, (fontSizePx * lineHeightRatio).toInt()))
        }, 500, NormalFlowLayout.heavyClassify(sm, true))
        val box = laid.boxes.first().childBoxes.first() // body > .shadow
        // 包含块 500：右外边距 = 40% × 500 = 200 ⇒ 可用 border-box 宽 300（`LayoutBox.contentWidth`
        // 是 border-box 口径）。旧实现只扣 40% × 字号 ≈ 6px，盒宽会是 494。
        assertEquals(300, box.contentWidth)
        // padding: 10% 同样按包含块**宽度**解 = 50 每边（不是 10% × 字号 = 1.6px）。
        assertEquals(50f, box.style.padding.left, 0.001f)
        assertEquals(50f, box.style.padding.right, 0.001f)
        // 轻路径同值（重/轻两路逐字节一致）
        assertEquals(300, NormalFlowLayout.descendContentBox(shadow, 500, 0) { sm[it] }.contentWidth)
    }
}
