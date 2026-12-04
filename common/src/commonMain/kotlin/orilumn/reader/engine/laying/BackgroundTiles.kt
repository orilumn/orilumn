package orilumn.reader.engine.laying

import orilumn.reader.engine.css.BackgroundPosition
import orilumn.reader.engine.css.BackgroundRepeat
import orilumn.reader.engine.css.BackgroundSize
import orilumn.reader.engine.css.BackgroundSizeMode
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * P3-b: 背景图平铺几何（纯数据处理，无字符流/分页影响）。
 *
 * CSS `background-repeat/position/size` 的盒内贴图位置：`background-size` 先定单幅贴图
 * 尺寸（`auto`/长度/百分比/`cover`/`contain`），`position` 再按规范相对 `box - image`
 * 解算（`x = l + xPct * (bw - imgW) + xPx`，`%` 在图大于盒时为负偏移，即按规范裁掉上/左），
 * `repeat` 轴整幅平铺（定位决定平铺原点：`off = (anchor - edge) mod tile`，正余数）。
 *
 * 不在范围（文档近似）：`background-attachment`、`background-origin/clip`（恒 border-box，
 * 即本盒几何）、多重背景（只取首层）。
 */
object BackgroundTiles {

    /** 一幅贴图在盒内的目标矩形（含盒左上原点的绝对坐标；调用方裁到盒内/圆角）。 */
    data class Tile(val left: Int, val top: Int, val right: Int, val bottom: Int)

    fun tiles(
        boxLeft: Int,
        boxTop: Int,
        boxRight: Int,
        boxBottom: Int,
        imgW: Int,
        imgH: Int,
        repeat: BackgroundRepeat,
        position: BackgroundPosition = BackgroundPosition(),
        size: BackgroundSize = BackgroundSize(),
    ): List<Tile> {
        val bw = boxRight - boxLeft
        val bh = boxBottom - boxTop
        if (bw <= 0 || bh <= 0 || imgW <= 0 || imgH <= 0) return emptyList()
        val (tileW, tileH) = resolveSize(imgW, imgH, bw, bh, size)
        if (tileW <= 0 || tileH <= 0) return emptyList()
        // 定位锚点（规范式；图大于盒时 pct 项为负，即裁上/左）。
        val ax = boxLeft + (position.xPct * (bw - tileW) + position.xPx).toInt()
        val ay = boxTop + (position.yPct * (bh - tileH) + position.yPx).toInt()
        return when (repeat) {
            BackgroundRepeat.NO_REPEAT -> listOf(Tile(ax, ay, ax + tileW, ay + tileH))
            BackgroundRepeat.REPEAT_X -> {
                val startX = boxLeft + posMod(ax - boxLeft, tileW) - tileW
                val out = ArrayList<Tile>()
                var x = startX
                while (x < boxRight) {
                    out.add(Tile(x, ay, x + tileW, ay + tileH))
                    x += tileW
                }
                out
            }
            BackgroundRepeat.REPEAT_Y -> {
                val startY = boxTop + posMod(ay - boxTop, tileH) - tileH
                val out = ArrayList<Tile>()
                var y = startY
                while (y < boxBottom) {
                    out.add(Tile(ax, y, ax + tileW, y + tileH))
                    y += tileH
                }
                out
            }
            BackgroundRepeat.REPEAT -> {
                val startX = boxLeft + posMod(ax - boxLeft, tileW) - tileW
                val startY = boxTop + posMod(ay - boxTop, tileH) - tileH
                val out = ArrayList<Tile>()
                var y = startY
                while (y < boxBottom) {
                    var x = startX
                    while (x < boxRight) {
                        out.add(Tile(x, y, x + tileW, y + tileH))
                        x += tileW
                    }
                    y += tileH
                }
                out
            }
        }
    }

    /**
     * `background-size` → 单幅贴图的画布像素尺寸。
     *
     * - `cover` / `contain`：按整图等比缩放到「盖满」/「装下」盒；
     * - `auto auto`：固有尺寸；
     * - 单轴显式、另一轴 `auto`：按固有宽高比推（规范 §3.9）；
     * - 两轴都显式：各自生效（可能变形，浏览器同）。
     */
    private fun resolveSize(
        imgW: Int,
        imgH: Int,
        boxW: Int,
        boxH: Int,
        size: BackgroundSize,
    ): Pair<Int, Int> {
        when (size.mode) {
            BackgroundSizeMode.COVER -> {
                val s = max(boxW.toFloat() / imgW, boxH.toFloat() / imgH)
                return (imgW * s).roundToInt().coerceAtLeast(1) to (imgH * s).roundToInt().coerceAtLeast(1)
            }
            BackgroundSizeMode.CONTAIN -> {
                val s = min(boxW.toFloat() / imgW, boxH.toFloat() / imgH)
                return (imgW * s).roundToInt().coerceAtLeast(1) to (imgH * s).roundToInt().coerceAtLeast(1)
            }
            BackgroundSizeMode.AUTO -> Unit
        }
        var w: Float = when {
            size.widthPct >= 0f -> size.widthPct * boxW
            size.widthPx >= 0f -> size.widthPx
            else -> -1f
        }
        var h: Float = when {
            size.heightPct >= 0f -> size.heightPct * boxH
            size.heightPx >= 0f -> size.heightPx
            else -> -1f
        }
        if (w < 0f && h < 0f) return imgW to imgH
        if (w < 0f) w = imgW * (h / imgH)
        if (h < 0f) h = imgH * (w / imgW)
        return w.roundToInt().coerceAtLeast(0) to h.roundToInt().coerceAtLeast(0)
    }

    /** 正余数（定位偏移为负时仍给出 0..m 的原点偏移）。 */
    private fun posMod(a: Int, m: Int): Int = ((a % m) + m) % m
}
