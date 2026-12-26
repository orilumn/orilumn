package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import kotlin.math.roundToInt
import orilumn.reader.engine.skia.LineWindowDrawer
import orilumn.reader.engine.skia.NoteTextLayout
import orilumn.reader.engine.skia.NoteTextSpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 透明批注（读者关掉底色与边框）的墨迹落位回归（真机桌面 ch=373 id=6，2026-12-24）。
 *
 * 缺陷：批注「还是要改成距离优先，页面/段落上方优先，短行右侧优先，折行少优先。空间不足直接折叠成图标。」
 * 是两行、em≈24、透明框，落进行 9 右侧行带空白（区高 57px）。旧墨迹模型用与字体无关的常量
 * （顶 0.04em、高 0.95em ⇒ 墨迹带 [0.04em, 0.99em]），判预测墨迹底 578.85 ≤ 579「放得下」；
 * 但真实字形盒按半行距居中后更低更厚（霞鹜文楷 A+D≈1.18em ⇒ 墨迹底距行盒顶 ≈1.28em），
 * 实际墨迹底 ~582.5，压进行 10 的墨迹（inkTop=579）约 3.5px——读者看到的就是「下方与正文墨迹重叠」。
 *
 * 修复：墨迹带按真实字体度量算（半行距居中的字形盒，与落墨基线同源），见 [NoteMetrics.fontBoxPx]。
 */
class NoteTransparentInkRegressionTest {

    private val text = "还是要改成距离优先，页面/段落上方优先，短行右侧优先，折行少优先。空间不足直接折叠成图标。"

    private fun rect(left: Float, top: Float, right: Float, bottom: Float) = Rect(left, top, right, bottom)

    /** 与覆盖层绘制同源的实测尺子（默认字族，任何宿主都解得出面）。 */
    private class EngineSizer(private val spec: NoteTextSpec) : NoteTextSizer {
        override fun naturalWidth(text: String, fontPx: Float): Float =
            NoteTextLayout.naturalWidth(spec, text, fontPx)

        override fun fit(text: String, fontPx: Float, widthPx: Float, maxLines: Int): NoteTextFit {
            val total = text.count { it != '\n' }
            if (total == 0) return NoteTextFit(0, 0, 0)
            if (fontPx <= 0f || widthPx <= 0f || maxLines < 1) {
                return NoteTextFit(Int.MAX_VALUE, 0, total)
            }
            val broken = NoteTextLayout.breakText(
                spec = spec, text = text, fontPx = fontPx,
                lineHeightRatio = NOTE_BUBBLE_LINE_RATIO,
                widthPx = widthPx.roundToInt(), maxLines = maxLines,
            )
            return NoteTextFit(broken.naturalLineCount, broken.shownChars, total)
        }

        override fun fontBoxPx(fontPx: Float): Float? = NoteTextLayout.fontBoxPx(spec, fontPx)

        override fun fontAscentPx(fontPx: Float): Float? = NoteTextLayout.fontAscentPx(spec, fontPx)
    }

    /** 按 [PageOverlay.drawNoteBubbles] 同一口径重建这条批注实际落墨的逐字矩形（页坐标）。 */
    private fun bubbleInkRects(bubble: NoteBubble, spec: NoteTextSpec): List<Rect> {
        if (bubble.compact) {
            val h = if (bubble.heightPx > 0f) bubble.heightPx else bubble.widthPx * 0.64f
            return listOf(rect(bubble.leftPx, bubble.topPx, bubble.leftPx + bubble.widthPx, bubble.topPx + h))
        }
        val padLeft = bubble.fontPx * NOTE_BUBBLE_PAD_RATIO
        val textWidth = (bubble.widthPx - padLeft - bubble.padRightPx).roundToInt().coerceAtLeast(1)
        val draw = NoteTextLayout.drawLines(
            spec = spec, text = bubble.text, fontPx = bubble.fontPx,
            lineHeightRatio = NOTE_BUBBLE_LINE_RATIO, widthPx = textWidth,
            maxLines = bubble.maxLines, inkArgb = 0xFF000000.toInt(),
        )
        val rects = LineWindowDrawer().inkRects(draw.lines, 0, 0 until draw.breakResult.text.length)
        // inkRects 的 x 相对行左（DrawLine.xLeft=0）、y 相对行序堆叠（0 起）；批注画在 leftPx+padLeft、topPx。
        return rects.map {
            rect(bubble.leftPx + padLeft + it.left, bubble.topPx + it.top, bubble.leftPx + padLeft + it.right, bubble.topPx + it.bottom)
        }
    }

    @Test
    fun `透明批注墨迹模型必须罩住引擎实测的字形墨迹`() {
        val em = 24f
        val spec = NoteTextSpec(families = emptyList())
        // 区 10 的可用宽：792 − 两侧内缩 2×0.35em。
        val width = 792f - 2 * (em * NOTE_BUBBLE_PAD_RATIO)
        val draw = NoteTextLayout.drawLines(
            spec = spec, text = text, fontPx = em,
            lineHeightRatio = NOTE_BUBBLE_LINE_RATIO, widthPx = width.roundToInt(),
            maxLines = 2, inkArgb = 0xFF000000.toInt(),
        )
        assertTrue("整句应在该宽度下折成 2 行，实际 ${draw.lines.size}", draw.lines.size == 2)
        val rects = LineWindowDrawer().inkRects(draw.lines, 0, 0 until draw.breakResult.text.length)
        assertFalse("应量到字形墨迹", rects.isEmpty())
        val inkTop = rects.minOf { it.top }
        val inkBottom = rects.maxOf { it.bottom }

        // 修复后的模型：字形盒高 + 半行距居中。
        val box = requireNotNull(NoteTextLayout.fontBoxPx(spec, em)) { "字体盒高应可测" }
        val model = NoteMetrics(NoteStyle(fontPx = em), framed = false, fontBoxPx = box)
        val solid = model.solidRect(rect(0f, 0f, 900f, model.lineH * 2), 2)
        assertTrue(
            "模型墨迹顶 ${solid.top} 不得高于实际墨迹顶 $inkTop",
            solid.top <= inkTop + NOTE_GEOM_EPS,
        )
        assertTrue(
            "模型墨迹底 ${solid.bottom} 不得高于实际墨迹底 $inkBottom",
            solid.bottom >= inkBottom - NOTE_GEOM_EPS,
        )

        // 旧常量模型低估真实墨迹——这正是缺陷根因（预测「放得下」、画出来压正文）。
        val constModel = NoteMetrics(NoteStyle(fontPx = em), framed = false)
        val constSolid = constModel.solidRect(rect(0f, 0f, 900f, constModel.lineH * 2), 2)
        assertTrue(
            "常量模型墨迹底 ${constSolid.bottom} 应低于实际墨迹底 $inkBottom（复现根因）",
            constSolid.bottom < inkBottom,
        )
    }

    @Test
    fun `id6两行透明批注的墨迹不得压进下一行正文墨迹`() {
        // 复现真机 ch=373 id=6 的落位条件：批注锚在顶行，下方只有一处行带空白（行 2 右侧，高 57）
        // 能装下两行字；旧常量模型判「放得下」把框顶贴到区顶 88，两行实际墨迹底 ~150.5 压进行 3
        // 的墨迹（inkTop=145）。其余行带（高 52）与两侧窄区都装不下两行，没有别的选择。
        val lines = listOf(
            NoteTextLine(
                rect = rect(75f, 6f, 446.8f, 48f), blockId = 0, index = 0,
                baseline = 40f, inkTop = 12f, inkBottom = 48f, inkLeft = 75f, inkRight = 430.8f,
            ),
            NoteTextLine(
                rect = rect(130.5f, 54f, 842f, 96f), blockId = 0, index = 1,
                baseline = 82f, inkTop = 54f, inkBottom = 88f, inkLeft = 143.5f, inkRight = 828f,
            ),
            NoteTextLine(
                rect = rect(75f, 96f, 127f, 138f), blockId = 0, index = 2,
                baseline = 122f, inkTop = 100f, inkBottom = 128f, inkLeft = 76f, inkRight = 113f,
            ),
            NoteTextLine(
                rect = rect(130.5f, 138f, 382.5f, 180f), blockId = 0, index = 3,
                baseline = 171f, inkTop = 145f, inkBottom = 177f, inkLeft = 130.5f, inkRight = 366.5f,
            ),
        )
        val textInk = listOf(
            rect(75f, 12f, 430.8f, 48f),
            rect(143.5f, 54f, 828f, 88f),
            rect(76f, 100f, 113f, 128f),
            rect(130.5f, 145f, 366.5f, 177f),
        )
        val notes = listOf(
            NoteInk(
                annotationId = 6L,
                text = text,
                argb = 0xff8800.toInt(),
                rects = listOf(rect(159f, 12f, 221.9f, 48f)),
            ),
        )
        val spec = NoteTextSpec(families = emptyList())
        val bubble = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = textInk, textLines = lines, arrowInk = textInk),
            contentLeft = 12f,
            contentRight = 905f,
            contentBottom = 180f,
            pageRight = 905f,
            fontPx = 24f / NOTE_BUBBLE_FONT_RATIO,
            pageBottom = 180f,
            noteStyle = NoteStyle(fontPx = 24f),
            noteTextSizer = EngineSizer(spec),
            noteFramed = false,
            contentTop = 6f,
        ).single()

        println("PLACED compact=${bubble.compact} rect=(${bubble.leftPx},${bubble.topPx},${bubble.leftPx + bubble.widthPx},${bubble.topPx + bubble.heightPx}) maxLines=${bubble.maxLines}")

        // 折叠成小图标或截成一行都是合规出路（都不压别行正文）；只要不是「两行字压进行 3」即可。
        if (bubble.compact) return
        val ink = bubbleInkRects(bubble, spec)
        for (r in ink) {
            for (t in textInk) {
                assertFalse(
                    "批注墨迹 $r 压进正文墨迹 $t",
                    r.left < t.right - NOTE_GEOM_EPS && r.right > t.left + NOTE_GEOM_EPS &&
                        r.top < t.bottom - NOTE_GEOM_EPS && r.bottom > t.top + NOTE_GEOM_EPS,
                )
            }
        }
    }
}