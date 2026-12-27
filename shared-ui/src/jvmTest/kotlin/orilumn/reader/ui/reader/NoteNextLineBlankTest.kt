package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertTrue
import org.junit.Test
import orilumn.reader.engine.skia.NoteTextLayout
import orilumn.reader.engine.skia.NoteTextSpec

/**
 * 复现（桌面日志 2026-12-27 00:26，ch=373）：id=5「相邻批注左右留引线空间。」
 * 锚行 line 16（墨迹 75–988），下一行 line 17 只排到墨迹右缘 878.8，
 * 右侧空白区 23（878.8–1052 × 49.8）串到 line 18 右侧区 25（840.5–1052 × 54）
 * 组成一条竖直空白，整句折 2 行放得下。
 * 串区框横向与锚行墨迹重叠，引线竖直出去，是隔行正下（角位只在相邻空白区生成）；
 * 正下不留横向 1rem，框宽按整框宽折行（右边距并入计算）。
 * 几何整体上移 822px：首行贴页顶，避免虚假的页边距大空白抢先。
 */
class NoteNextLineBlankTest {

    private fun rect(left: Float, top: Float, right: Float, bottom: Float) = Rect(left, top, right, bottom)

    private class RealSizer(private val spec: NoteTextSpec) : NoteTextSizer {
        override fun naturalWidth(text: String, fontPx: Float): Float =
            NoteTextLayout.naturalWidth(spec, text, fontPx)

        override fun fit(text: String, fontPx: Float, widthPx: Float, maxLines: Int): NoteTextFit {
            val total = text.count { it != '\n' }
            if (total == 0) return NoteTextFit(0, 0, 0)
            val broken = NoteTextLayout.breakText(
                spec, text, fontPx, 1.38f, widthPx.toInt(), maxLines,
            )
            return NoteTextFit(broken.naturalLineCount, broken.shownChars, total)
        }

        override fun fontBoxPx(fontPx: Float): Float? = NoteTextLayout.fontBoxPx(spec, fontPx)
        override fun fontAscentPx(fontPx: Float): Float? = NoteTextLayout.fontAscentPx(spec, fontPx)
    }

    private data class RawLine(
        val l: Float, val t: Float, val r: Float, val b: Float,
        val it: Float, val ib: Float, val il: Float, val ir: Float,
    )

    private val rawLines = listOf(
        // log line 16（锚行）
        RawLine(75f, 0f, 989f, 42f, 0f, 42f, 75f, 988f),
        // log line 17（下一行，右缘 878.8）
        RawLine(75f, 42f, 894.8f, 84f, 42f, 84f, 77f, 878.8f),
        // log line 18
        RawLine(130.5f, 84f, 854.5f, 126f, 84f, 126f, 143.5f, 840.5f),
        // log line 19
        RawLine(130.5f, 126f, 382.5f, 168f, 126f, 168f, 130.5f, 366.5f),
    )

    private fun glyphsOn(line: RawLine, left: Float, right: Float): List<Rect> {
        val start = maxOf(left, line.il)
        val end = minOf(right, line.ir)
        if (end <= start) return emptyList()
        val count = kotlin.math.ceil((end - start) / 24f).toInt().coerceAtLeast(1)
        val step = (end - start) / count
        return List(count) { i -> rect(start + i * step, line.it, start + (i + 1) * step, line.ib) }
    }

    @Test
    fun `id5 lands in the chained blank right below its line`() {
        val body = 33.33f // em=24（33.33 × 0.72）
        val lines = rawLines.mapIndexed { i, it ->
            NoteTextLine(
                rect = rect(it.l, it.t, it.r, it.b),
                blockId = 0,
                index = i,
                inkTop = it.it,
                inkBottom = it.ib,
                inkLeft = it.il,
                inkRight = it.ir,
            )
        }
        val lineInk = rawLines.flatMap { glyphsOn(it, it.il, it.ir) }
        val notes = listOf(
            NoteInk(
                5L, "相邻批注左右留引线空间。", 0xFF3366CC.toInt(),
                listOf(rect(651.6f, 0f, 932f, 42f)),
                arrowRects = glyphsOn(rawLines[0], 651.6f, 932f),
            ),
            NoteInk(
                7L, "弹性形变", 0xFF3366CC.toInt(),
                listOf(rect(690.5f, 84f, 802.5f, 126f)),
                arrowRects = glyphsOn(rawLines[2], 690.5f, 802.5f),
            ),
        )
        val placed = noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(
                textInk = rawLines.map { rect(it.il, it.it, it.ir, it.ib) },
                textLines = lines,
                arrowInk = lineInk,
            ),
            contentLeft = 75f,
            contentRight = 1052f,
            contentBottom = 168f,
            pageRight = 1052f,
            fontPx = body,
            pageBottom = 168f,
            noteTextSizer = RealSizer(NoteTextSpec(families = emptyList())),
            noteFramed = false,
        ).associateBy { it.annotationId }
        val long = placed.getValue(5L)
        val short = placed.getValue(7L)
        println("id5=$long id7=$short")
        assertTrue("id5 不该折叠成小图标：$long", !long.compact)
        assertTrue(
            "id5 应落在下一行右侧空白（框顶在 line 17 带 42–84 内），实际 top=${long.topPx} left=${long.leftPx}",
            long.topPx >= 42f - 0.5f && long.topPx < 84f && long.leftPx >= 878.8f,
        )
        assertTrue("id5 应折 2 行：$long", long.maxLines == 2)
        // id5 的串区框占了 line 18 右侧，id7 按竞争让位找次优位置（§4.4 长优先），
        // 只断言它不折叠成小图标，不锁次优位置。
        assertTrue("id7 不该折叠成小图标：$short", !short.compact)
    }
}
