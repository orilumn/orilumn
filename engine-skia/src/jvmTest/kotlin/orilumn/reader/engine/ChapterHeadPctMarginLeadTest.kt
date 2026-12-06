package orilumn.reader.engine

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.text.TypographicProfile
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 章首 **`%` 外边距**回归锁：真书《许茂和他的女儿们》标题页
 * （`h1.bigtitle { font-size:250%; padding:0.7em; margin:20% -20% 6% -20% }`）。
 *
 * 历史缺陷：轻路径（大章 TEMP 锚页 / WIN 增量窗）的样式源 [LightPrepare.resolveStyle] 直接返回
 * 级联结果，`margin` / `padding` 的 `%` 分量停在级联期的「按字号折出」近似（`20%` × 字号 ≈ 9px），
 * 而重路径（`buildBoxTree`）对每个子元素按**包含块宽**解（见 `ComputedStyle.withResolvedEdges`，
 * CSS 2.1 §8.3）。于是同一章首在两种分页路径上抬头差 135px（真实复现：按字号近似 9px vs
 * 20% × 720 = 144px）——调参留在下一章再翻回来（走临时表/增量窗）时标题明显偏高，
 * 而当场调参（走磁盘表）位置正确。
 *
 * 两张表**各自**对准自己的 CSS 推导值（不与另一张表对比，见 AGENTS.md「磁盘表与临时表互斥」）：
 * 章首抬头 = 标题自身 `margin-top`（20% × 包含块宽） + 自身 `padding-top`（0.7em）。
 */
class ChapterHeadPctMarginLeadTest {

    private val layouter = BoxChapterLayouter()
    private val converter = HtmlTreeConverter()
    private val contentW = 720
    private val contentH = 960
    private val profile =
        TypographicProfile.build(TypographicProfile.withLayoutTheme(ReaderSettings.DEFAULT, "modern"))

    /** 真书标题页（`xumao.xhtml` 的正文与相关样式；背景图只影响绘制，不影响几何）。 */
    private val chapter = """
        <h1 class="bigtitle">许茂和他的<br/>女儿们</h1>
        <p class="type">·周克芹·</p>
    """.trimIndent()

    private val css = """
        body { margin: 0; padding: 0; }

        .bigtitle {
            font-family: serif;
            font-size: 250%;
            text-indent: 0em;
            text-align: center;
            padding: 0.7em;
            margin: 20% -20% 6% -20%;
            font-weight: bold;
        }

        .type {
            font-size: 110%;
            text-align: center;
            text-indent: 0em;
        }
    """.trimIndent()

    private fun markup(): MarkupElement = converter.convert("<html><body>$chapter</body></html>")!!

    private fun allElements(root: MarkupElement): List<MarkupElement> {
        val out = ArrayList<MarkupElement>()
        fun walk(el: MarkupElement) {
            out.add(el)
            for (c in el.children) walk(c)
        }
        walk(root)
        return out
    }

    @Test
    fun `chapter head lead resolves percentage margin against the containing block width`() {
        val markup = markup()
        val bundle = CssBundle(listOf(css))
        val h1 = allElements(markup).first { it.tag == "h1" }

        // CSS 推导值：20% × 版心宽 + 0.7em（em 已由级联按字号解成 px，不是百分比）。
        val heavy = layouter.prepare(markup, bundle, profile, contentW, contentH)
        val h1Style = heavy.styleMap[h1] ?: error("h1 style missing")
        val marginPct = h1Style.marginPct?.top ?: error("h1 margin-top 应为百分比")
        val expectedMarginTop = (marginPct * contentW).roundToInt()
        val expectedLead = expectedMarginTop + h1Style.padding.top.roundToInt()

        // 轻路径样式源（TEMP 锚页与 WIN 增量窗共用）同样按包含块宽解。
        val light = layouter.prepareLight(markup, bundle, profile, contentW, ChapterStructureCache(), contentH)
        assertEquals("轻路径 h1 margin-top", expectedMarginTop, light.resolveStyle(h1).margin.top.roundToInt())

        // 磁盘表（小章 bindFull）：抬头 = 首行行顶 − 页帧顶（= ReaderHost.pageFrameLead 的口径）。
        val fullLayout = layouter.fullLayout(heavy, profile, contentW, contentH).layout
        assertEquals(
            "磁盘表章首抬头",
            expectedLead,
            fullLayout.getLineTop(0) - fullLayout.getPageFrameTop(0),
        )

        // 临时表（大章锚页）：同一口径。
        val tempLayout = layouter.shapeTempPageForward(light, profile, contentW, contentH, 0, cache = null)
            ?.page?.layout ?: error("temp head page failed")
        assertEquals(
            "临时表章首抬头",
            expectedLead,
            tempLayout.getLineTop(0) - tempLayout.getPageFrameTop(0),
        )

        // 增量窗（磁盘表命中后按页塑形，翻回本章时真正画出来的那份）：同一口径。
        val product = layouter.fullLayout(heavy, profile, contentW, contentH)
        val table = ChapterPaginationTable.fromSlices(
            chapterIndex = 0,
            paramHash = 1L,
            slices = product.slices,
            totalBlocks = light.totalBlocks,
            totalChars = light.totalChars,
        )
        val window = layouter.incrementalLayoutForPage(
            light, profile, contentW, contentH, table, 0, pagesToShape = 4,
        ).layout
        assertEquals(
            "增量窗章首抬头",
            expectedLead,
            window.getLineTop(0) - window.getPageFrameTop(0),
        )
    }
}
