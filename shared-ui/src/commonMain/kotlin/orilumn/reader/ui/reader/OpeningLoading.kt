package orilumn.reader.ui.reader

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 开书等待画面（用户层）：屏幕中央一本摊开的立体书，两侧纸页都有厚度，
 * 中间一页带卷曲阴影地翻动。
 *
 * 只在 [ReaderScreen] 的 `openPos == null` 且未失败时出现；落位后分支切换、动画随之停。
 * 纯 Compose 画布 + 无限循环相位，不读宿主、不进排版/渲染层：
 * 书脊居中、两侧纸页叠层露厚度、书封压在最下，月光柔光与浮尘衬在上方。
 * 颜色只取传入的底色/墨色，日夜底色自动适配。
 */
@Composable
fun OpeningLoading(
    bgColor: Color,
    inkColor: Color,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "opening")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        label = "phase",
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
    )
    Box(
        modifier = modifier.fillMaxSize().background(bgColor),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(modifier = Modifier.size(300.dp, 230.dp)) {
                drawOpeningScene(phase, bgColor, inkColor)
            }
            Text(
                text = "正在打开书籍",
                color = inkColor,
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}

/** 底色亮度（与 [TypographicProfile.linkColorHex] 同式）：只决定纸色与书封的深浅。 */
private fun luminance(color: Color): Double =
    (0.299 * color.red + 0.587 * color.green + 0.114 * color.blue)

private fun easeInOutCubic(t: Float): Float =
    if (t < 0.5f) {
        4f * t * t * t
    } else {
        val u = 2f - 2f * t
        1f - u * u * u / 2f
    }

private fun DrawScope.drawOpeningScene(phase: Float, bgColor: Color, inkColor: Color) {
    val w = size.width
    val h = size.height
    val dark = luminance(bgColor) < 0.45
    val gold = Color(0xFFC8A15A)
    val moonPale = Color(0xFFE9D29B)
    val paper = if (dark) Color(0xFFF3EAD6) else Color(0xFFFAF6EC)
    val paperBack = if (dark) Color(0xFFDCCCB2) else Color(0xFFEDE3CC)
    // 书封独立于墨色：夜间深蓝、日间深棕，纸页压在封面上才有书的体量。
    val cover = if (dark) Color(0xFF233043) else Color(0xFF6B4A2F)
    val outline = inkColor.copy(alpha = 0.85f)
    val lineColor = inkColor.copy(alpha = 0.38f)

    val cx = w / 2f
    val topSpine = h * 0.36f
    val bottomSpine = h * 0.86f
    val halfW = w * 0.40f
    // 摊开的透视：外边比书脊低一点，上下边都略向外收。
    val outerTop = topSpine + h * 0.06f
    val outerBottom = bottomSpine - h * 0.04f
    val pad = w * 0.05f

    // 月亮：多层实心柔光晕，月牙以底色圆遮去右上。
    val moonCx = w * 0.84f
    val moonCy = h * 0.14f
    val moonR = w * 0.07f
    drawCircle(center = Offset(moonCx, moonCy), radius = moonR * 3.2f, color = gold.copy(alpha = 0.03f))
    drawCircle(center = Offset(moonCx, moonCy), radius = moonR * 2.4f, color = gold.copy(alpha = 0.05f))
    drawCircle(center = Offset(moonCx, moonCy), radius = moonR * 1.6f, color = gold.copy(alpha = 0.08f))
    drawCircle(center = Offset(moonCx, moonCy), radius = moonR, color = moonPale)
    drawCircle(
        center = Offset(moonCx + moonR * 0.62f, moonCy - moonR * 0.45f),
        radius = moonR * 0.92f,
        color = bgColor,
    )
    // 光束：宽束淡，落向书顶，束中浮尘缓漂。
    val beamAlpha = 0.05f + 0.02f * sin(phase * 2f * PI.toFloat())
    val beam = Path().apply {
        moveTo(moonCx - moonR * 0.45f, moonCy + moonR * 0.6f)
        lineTo(cx - halfW * 0.9f, topSpine)
        lineTo(cx + halfW * 0.9f, topSpine)
        lineTo(moonCx + moonR * 0.45f, moonCy + moonR * 0.6f)
        close()
    }
    drawPath(beam, gold.copy(alpha = beamAlpha))
    for (i in 0 until 5) {
        val frac = 0.2f + i * 0.15f
        val drift = sin(phase * 2f * PI.toFloat() + i * 1.3f)
        val x = moonCx + (cx - moonCx) * frac + cos(phase * 2f * PI.toFloat() + i * 0.9f) * w * 0.008f
        val y = moonCy + (topSpine - moonCy) * frac + drift * h * 0.012f
        drawCircle(
            center = Offset(x, y),
            radius = w * 0.006f,
            color = gold.copy(alpha = 0.25f + 0.25f * (0.5f + 0.5f * drift)),
        )
    }
    // 星：细四角星，随相位明暗交替。
    val stars = listOf(
        Offset(w * 0.12f, h * 0.10f),
        Offset(w * 0.32f, h * 0.05f),
        Offset(w * 0.55f, h * 0.10f),
        Offset(w * 0.95f, h * 0.30f),
        Offset(w * 0.20f, h * 0.22f),
    )
    stars.forEachIndexed { i, center ->
        val twinkle = 0.30f + 0.55f * (0.5f + 0.5f * sin(phase * 2f * PI.toFloat() + i * 1.7f))
        val r = w * 0.011f
        val star = Path().apply {
            moveTo(center.x, center.y - r)
            lineTo(center.x + r * 0.32f, center.y - r * 0.32f)
            lineTo(center.x + r, center.y)
            lineTo(center.x + r * 0.32f, center.y + r * 0.32f)
            lineTo(center.x, center.y + r)
            lineTo(center.x - r * 0.32f, center.y + r * 0.32f)
            lineTo(center.x - r, center.y)
            lineTo(center.x - r * 0.32f, center.y - r * 0.32f)
            close()
        }
        drawPath(star, gold.copy(alpha = twinkle))
    }

    // 书的落影：弧形柔影。
    val shadow = Path().apply {
        moveTo(cx - halfW * 1.25f, bottomSpine + h * 0.03f)
        quadraticTo(cx, bottomSpine + h * 0.065f, cx + halfW * 1.25f, bottomSpine + h * 0.03f)
        quadraticTo(cx, bottomSpine + h * 0.015f, cx - halfW * 1.25f, bottomSpine + h * 0.03f)
        close()
    }
    drawPath(shadow, inkColor.copy(alpha = 0.10f))

    // 书封：比纸页略大、略低，压在最下。
    val coverPath = Path().apply {
        moveTo(cx - halfW - w * 0.02f, topSpine + h * 0.015f)
        quadraticTo(cx, topSpine - h * 0.01f, cx + halfW + w * 0.02f, topSpine + h * 0.015f)
        lineTo(cx + halfW + w * 0.02f, bottomSpine + h * 0.015f)
        quadraticTo(cx, bottomSpine + h * 0.03f, cx - halfW - w * 0.02f, bottomSpine + h * 0.015f)
        close()
    }
    drawPath(coverPath, cover)
    drawPath(coverPath, inkColor.copy(alpha = 0.35f), style = Stroke(width = w * 0.005f))

    // 两侧纸页的厚度：先画两层错位纸页（外边与下边露层），再画主纸页。
    for (left in listOf(true, false)) {
        val sign = if (left) -1f else 1f
        for (layer in 2 downTo 1) {
            val path = pagePath(
                left = left, cx = cx, topSpine = topSpine, bottomSpine = bottomSpine,
                outerTop = outerTop, outerBottom = outerBottom, halfW = halfW,
                dx = sign * layer * w * 0.008f, dy = layer * h * 0.012f, h = h,
            )
            drawPath(path, paperBack)
            drawPath(path, outline.copy(alpha = 0.4f), style = Stroke(width = w * 0.005f))
        }
        val main = pagePath(
            left = left, cx = cx, topSpine = topSpine, bottomSpine = bottomSpine,
            outerTop = outerTop, outerBottom = outerBottom, halfW = halfW, dx = 0f, dy = 0f, h = h,
        )
        drawPath(main, paper)
        drawPath(main, outline, style = Stroke(width = w * 0.006f))
    }
    drawTextBlock(left = true, cx, topSpine, bottomSpine, outerTop, outerBottom, halfW, pad, lineColor)
    drawTextBlock(left = false, cx, topSpine, bottomSpine, outerTop, outerBottom, halfW, pad, lineColor)
    // 书脊：中部略弯的一条线。
    val spine = Path().apply {
        moveTo(cx, topSpine)
        quadraticTo(cx - w * 0.008f, (topSpine + bottomSpine) / 2f, cx, bottomSpine)
    }
    drawPath(spine, inkColor.copy(alpha = 0.45f), style = Stroke(width = w * 0.006f))

    // 中间翻动页：前 62% 从右页翻到左页、停顿、末尾淡出，下个循环淡入下一页。
    val flipRaw = if (phase < 0.62f) phase / 0.62f else 1f
    val turn = easeInOutCubic(flipRaw)
    val freeX = cx + halfW * (1f - 2f * turn)
    val lift = sin(turn * PI.toFloat()) * h * 0.085f
    val freeTop = outerTop - lift
    val freeBottom = outerBottom - lift * 0.3f
    val sign = if (freeX > cx) 1f else -1f
    val pageAlpha = when {
        phase < 0.08f -> phase / 0.08f
        phase >= 0.78f -> (1f - (phase - 0.78f) / 0.14f).coerceIn(0f, 1f)
        else -> 1f
    }
    if (pageAlpha > 0f) {
        // 翻动页在下层纸页上投的影：随翻动加深。
        val shadowPath = Path().apply {
            moveTo(cx, topSpine)
            lineTo(freeX, freeTop)
            lineTo(freeX, freeBottom)
            lineTo(cx, bottomSpine)
            close()
        }
        drawPath(
            shadowPath,
            inkColor.copy(alpha = (0.04f + 0.10f * sin(turn * PI.toFloat())) * pageAlpha),
        )
        val page = Path().apply {
            moveTo(cx, topSpine)
            quadraticTo((cx + freeX) / 2f, (topSpine + freeTop) / 2f - lift * 0.6f, freeX, freeTop)
            lineTo(freeX, freeBottom)
            quadraticTo((cx + freeX) / 2f, (bottomSpine + freeBottom) / 2f + lift * 0.3f, cx, bottomSpine)
            close()
        }
        drawPath(page, paper.copy(alpha = pageAlpha))
        // 卷曲面阴影：从书脊向自由边渐深的三角面，越中翻越深。
        drawPath(
            shadowPath,
            inkColor.copy(alpha = (0.05f + 0.13f * sin(turn * PI.toFloat())) * pageAlpha),
        )
        drawPath(page, outline.copy(alpha = pageAlpha), style = Stroke(width = w * 0.006f))
        // 自由边的纸页厚度：一道外凸的窄边，翻动时跟着走。
        val edge = Path().apply {
            moveTo(freeX, freeTop)
            lineTo(freeX, freeBottom)
            lineTo(freeX + sign * w * 0.008f, freeBottom + h * 0.008f)
            lineTo(freeX + sign * w * 0.008f, freeTop + h * 0.008f)
            close()
        }
        drawPath(edge, paperBack.copy(alpha = pageAlpha))
        drawPath(edge, outline.copy(alpha = pageAlpha * 0.6f), style = Stroke(width = w * 0.004f))
        // 折痕：书脊到自由边中点的斜线，翻动中段最明显。
        val fold = Path().apply {
            moveTo(cx, (topSpine + bottomSpine) / 2f)
            lineTo(freeX, (freeTop + freeBottom) / 2f - lift * 0.2f)
        }
        drawPath(
            fold,
            inkColor.copy(alpha = (0.10f + 0.22f * sin(turn * PI.toFloat())) * pageAlpha),
            style = Stroke(width = w * 0.004f),
        )
        // 翻动页上的文字行：长度随自由边变化，弯度跟随卷曲。
        if (abs(freeX - cx) > pad) {
            val avail = abs(freeX - cx) - pad * 2f
            for (i in 0 until 4) {
                val frac = 0.18f + i * 0.14f
                val ySpine = topSpine + (bottomSpine - topSpine) * frac - lift * 0.35f
                val yFree = freeTop + (freeBottom - freeTop) * frac - lift * 0.35f
                val len = avail * (0.88f - i * 0.07f)
                drawCurvedLine(
                    start = Offset(cx + sign * pad, ySpine),
                    end = Offset(cx + sign * (pad + len), yFree),
                    bend = w * 0.004f,
                    color = lineColor.copy(alpha = pageAlpha * 0.38f),
                    width = w * 0.008f,
                )
            }
        }
        // 自由边顶端的光点，随翻页走。
        val sparkR = w * 0.012f
        val sparkAlpha = 0.45f + 0.45f * sin(phase * 2f * PI.toFloat())
        val spark = Path().apply {
            moveTo(freeX, freeTop - sparkR)
            lineTo(freeX + sparkR * 0.32f, freeTop - sparkR * 0.32f)
            lineTo(freeX + sparkR, freeTop)
            lineTo(freeX + sparkR * 0.32f, freeTop + sparkR * 0.32f)
            lineTo(freeX, freeTop + sparkR)
            lineTo(freeX - sparkR * 0.32f, freeTop + sparkR * 0.32f)
            lineTo(freeX - sparkR, freeTop)
            lineTo(freeX - sparkR * 0.32f, freeTop - sparkR * 0.32f)
            close()
        }
        drawPath(spark, gold.copy(alpha = sparkAlpha * pageAlpha))
    }
}

/** 一张纸页的轮廓：书脊到外边，上下边带透视弯曲；[dx]/[dy] 给厚度层错位。 */
private fun pagePath(
    left: Boolean,
    cx: Float,
    topSpine: Float,
    bottomSpine: Float,
    outerTop: Float,
    outerBottom: Float,
    halfW: Float,
    dx: Float,
    dy: Float,
    h: Float,
): Path {
    val outerX = if (left) cx - halfW else cx + halfW
    return Path().apply {
        moveTo(cx + dx, topSpine + dy)
        quadraticTo(
            (cx + outerX) / 2f + dx,
            (topSpine + outerTop) / 2f - h * 0.008f + dy,
            outerX + dx, outerTop + dy,
        )
        lineTo(outerX + dx, outerBottom + dy)
        quadraticTo(
            (cx + outerX) / 2f + dx,
            (bottomSpine + outerBottom) / 2f + h * 0.008f + dy,
            cx + dx, bottomSpine + dy,
        )
        close()
    }
}

/** 静止纸页上的文字块：四行不等长，起点在书脊、终点随外边透视下降。 */
private fun DrawScope.drawTextBlock(
    left: Boolean,
    cx: Float,
    topSpine: Float,
    bottomSpine: Float,
    outerTop: Float,
    outerBottom: Float,
    halfW: Float,
    pad: Float,
    lineColor: Color,
) {
    val sign = if (left) -1f else 1f
    val avail = halfW - pad * 2f
    for (i in 0 until 4) {
        val frac = 0.18f + i * 0.14f
        val ySpine = topSpine + (bottomSpine - topSpine) * frac
        val yOuter = outerTop + (outerBottom - outerTop) * frac
        val len = avail * (0.88f - i * 0.07f)
        drawCurvedLine(
            start = Offset(cx + sign * pad, ySpine),
            end = Offset(cx + sign * (pad + len), yOuter),
            bend = size.width * 0.004f,
            color = lineColor.copy(alpha = 0.38f),
            width = size.width * 0.008f,
        )
    }
}

/** 一条微弯的文字行（中点下压 [bend]），圆头描边。 */
private fun DrawScope.drawCurvedLine(
    start: Offset,
    end: Offset,
    bend: Float,
    color: Color,
    width: Float,
) {
    val path = Path().apply {
        moveTo(start.x, start.y)
        quadraticTo((start.x + end.x) / 2f, (start.y + end.y) / 2f + bend, end.x, end.y)
    }
    drawPath(path, color, style = Stroke(width = width, cap = StrokeCap.Round))
}
