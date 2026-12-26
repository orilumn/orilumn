package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * 真机复现（2026-12-09，桌面样例页 1840×2800）：
 * 「不足以引发质的形变。」的长批注与「变化呢？」的四字批注上下相邻。
 *
 * 旧结果：四字批注被挤进上一行与本行之间的行距里、折成「弹性形／变」两行，压在长批注
 * 左侧；长批注的引线只剩高亮下沿的一个三角疙瘩。用户在这两处写了批注：
 * 「相邻批注左右留引线空间。」
 *
 * 现口径：短行右边有一行放得下的空档时，上方行距里的位置算退路（[noteCandidates] 的
 * `sideOneLine`）；四字批注落到本行右侧一行放得下，长批注的左右引线走廊也不再被占。
 */
class NoteShortLineLeaderSpaceTest {

    private fun rect(left: Float, top: Float, right: Float, bottom: Float) = Rect(left, top, right, bottom)

    private fun glyphRow(y0: Float, y1: Float, left: Float, right: Float) = buildList {
        var x = left
        while (x < right) {
            add(rect(x, y0, minOf(x + 44f, right), y1))
            x += 44f
        }
    }

    private data class Row(val y0: Float, val y1: Float, val left: Float, val right: Float)

    private fun rows() = listOf(
        Row(993f, 1033f, 128f, 1067f),
        Row(1104f, 1143f, 128f, 464f),
        Row(1214f, 1255f, 128f, 1711f),
        Row(1279f, 1320f, 128f, 1711f),
        Row(1344f, 1385f, 128f, 970f),
        Row(1455f, 1496f, 156f, 1244f),
        Row(1566f, 1606f, 128f, 510f),
        Row(1788f, 1829f, 129f, 1711f),
        // 这一页下方紧贴着一条蓝字长批注，等价于「下方放不下」。
        Row(1513f, 1551f, 600f, 1711f),
    )

    private fun placeBothNotes(): List<NoteBubble> {
        val rows = rows()
        val text = rows.sortedBy { it.y0 }.flatMap { glyphRow(it.y0, it.y1, it.left, it.right) }
        fun rowInk(y0: Float, y1: Float, left: Float, right: Float) = text.filter {
            it.top >= y0 && it.bottom <= y1 && it.right > left && it.left < right
        }
        val lines = rows.sortedBy { it.y0 }.mapIndexed { i, r ->
            NoteTextLine(
                rect = rect(r.left, r.y0 - 14f, 1715f, r.y1 + 15f),
                blockId = 0,
                index = i,
                inkTop = r.y0,
                inkBottom = r.y1,
                inkLeft = r.left,
                inkRight = r.right,
            )
        }
        val notes = listOf(
            NoteInk(
                313, "相邻批注左右留引线空间。", 0xff0000,
                listOf(rect(780f, 1279f, 1246f, 1320f)),
                arrowRects = rowInk(1279f, 1320f, 780f, 1246f),
            ),
            NoteInk(
                318, "弹性形变", 0xff8800,
                listOf(rect(1035f, 1455f, 1210f, 1496f)),
                arrowRects = rowInk(1455f, 1496f, 1035f, 1210f),
            ),
        )
        return noteBubblePlacements(
            noteInk = notes,
            obstacles = NoteObstacles(textInk = text, textLines = lines, arrowInk = text),
            contentLeft = 128f,
            contentRight = 1711f,
            contentBottom = 2800f,
            pageRight = 1840f,
            fontPx = 62.5f,
            pageBottom = 2800f,
            noteFramed = false,
        )
    }

    private fun points(arrow: NoteArrow): List<Offset> = when (arrow) {
        is NoteArrow.Straight -> listOf(arrow.start, arrow.end)
        is NoteArrow.Elbow -> arrow.points
        is NoteArrow.Curve -> listOf(arrow.start, arrow.c1, arrow.c2, arrow.end)
        is NoteArrow.Arc -> listOf(arrow.start, arrow.end)
        is NoteArrow.Rounded -> arrow.points
    }

    private fun length(arrow: NoteArrow): Float =
        points(arrow).zipWithNext().sumOf { (a, b) -> hypot(b.x - a.x, b.y - a.y).toDouble() }.toFloat()

    /** 把引线按实际形状取样：弧按三次贝塞尔等分，折线逐点即可。 */
    private fun sampleArrow(arrow: NoteArrow, samples: Int = 24): List<Offset> = when (arrow) {
        is NoteArrow.Curve -> (0..samples).map { t ->
            val u = 1f - t.toFloat() / samples
            val b0 = u * u * u
            val b1 = 3f * u * u * (t.toFloat() / samples)
            val b2 = 3f * u * (t.toFloat() / samples) * (t.toFloat() / samples)
            val b3 = (t.toFloat() / samples).let { it * it * it }
            Offset(
                b0 * arrow.start.x + b1 * arrow.c1.x + b2 * arrow.c2.x + b3 * arrow.end.x,
                b0 * arrow.start.y + b1 * arrow.c1.y + b2 * arrow.c2.y + b3 * arrow.end.y,
            )
        }
        else -> points(arrow)
    }

    @Test
    fun `short line takes its own right side one line and keeps the long note leader clear`() {
        val placed = placeBothNotes()
        val short = placed.single { it.annotationId == 318L }
        val long = placed.single { it.annotationId == 313L }

        assertEquals("四字批注该一行放下，不再折成「弹性形／变」", 1, short.maxLines)
        assertTrue(
            "该落在自己这一行的右侧（锚点墨迹右缘 1210 之外），实际 left=${short.leftPx}",
            short.leftPx > 1210f,
        )
        assertTrue(
            "纵向应与锚点同一行（行盒 1441–1511），实际 top=${short.topPx}",
            short.topPx >= 1441f && short.topPx < 1511f,
        )
        assertTrue("四字批注仍要画得出引线：$short", short.arrow != null)

        assertEquals("长批注也是整句一行", 1, long.maxLines)
        assertTrue("长批注仍要画得出引线：$long", long.arrow != null)
        // 2026-12-09 用户定口（真机「不足以引发质的形变。」）：这一行下面是**普通行距**
        // （24px 的窄缝），不是段间距。把框推到 1rem 会让它落到下一行旁边，引线反倒
        // 接到下一行的字上（「能」），读者看到的是批注离原文整整一行远。窄缝里仍贴着
        // 本行放（L 形引线），只有段间距 / 宽行距那条宽缝才让位给 1rem 那格。
        val corridor = if (long.topPx >= 1320f) {
            long.topPx - 1320f
        } else {
            1279f - (long.topPx + long.heightPx)
        }
        assertTrue(
            "长批注该贴着本行下沿（行距窄缝），不该被推到 1rem 外（实际 ${corridor}px，top=${long.topPx}）",
            corridor >= 0f && corridor < long.fontPx,
        )
        // 2026-12-10 用户定口：**引线默认画最短**；「离正文最远半个字」只是默认出口，
        // 近端被邻框占住时改走朝正文那一侧的短出口。批注没有底色 / 边框（noteFramed=false）
        // 时只要求不穿越墨迹，不再要求「横向走廊 ≥150px」——短弧不是贴字的三角疙瘩。
        val longArrow = long.arrow!!
        val arrowPts = sampleArrow(longArrow)
        val textRects = rows().sortedBy { it.y0 }.flatMap { glyphRow(it.y0, it.y1, it.left, it.right) }
        val crossed = textRects.filter { g ->
            arrowPts.any { it.x > g.left && it.x < g.right && it.y > g.top && it.y < g.bottom }
        }
        assertTrue("长批注的引线不得穿越任何正文墨迹（$longArrow）", crossed.isEmpty())
        // 箭头仍要指在自己那段原文上：落点在选区行盒（1265–1335）与选区横向范围（780–1246）内。
        val tip = arrowPts.last()
        assertTrue(
            "长批注的箭头要指回自己那段原文（落点 $tip）",
            tip.x in 780f..1246f && tip.y in 1265f..1335f,
        )
        val overlapX = minOf(short.leftPx + short.widthPx, long.leftPx + long.widthPx) -
            maxOf(short.leftPx, long.leftPx)
        val overlapY = minOf(short.topPx + short.heightPx, long.topPx + long.heightPx) -
            maxOf(short.topPx, long.topPx)
        assertTrue("两条相邻批注不该叠在一起（重叠 ${overlapX}×${overlapY}）", overlapX <= 0f || overlapY <= 0f)
    }
}
