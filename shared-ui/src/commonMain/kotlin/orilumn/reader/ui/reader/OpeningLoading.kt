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
 * 开书等待画面（用户层）：屏幕中央的月光翻页动画。
 *
 * 只在 [ReaderScreen] 的 `openPos == null` 且未失败时出现；落位后分支切换、动画随之停。
 * 纯 Compose 画布 + 无限循环相位，不读宿主、不进排版/渲染层：
 * 柔光月牙与光束中的浮尘、一束光沿光束滑向书页、书页带透视与卷曲阴影地翻动。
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
    val top = h * 0.42f
    val bottom = h * 0.86f
    val halfW = w * 0.38f
    val pad = w * 0.05f

    // 月亮：多层实心柔光晕，月牙以底色圆遮去右上。
    val moonCx = w * 0.82f
    val moonCy = h * 0.16f
    val moonR = w * 0.085f
    drawCircle(center = Offset(moonCx, moonCy), radius = moonR * 3.4f, color = gold.copy(alpha = 0.03f))
    drawCircle(center = Offset(moonCx, moonCy), radius = moonR * 2.5f, color = gold.copy(alpha = 0.05f))
    drawCircle(center = Offset(moonCx, moonCy), radius = moonR * 1.7f, color = gold.copy(alpha = 0.08f))
    drawCircle(center = Offset(moonCx, moonCy), radius = moonR, color = moonPale)
    drawCircle(
        center = Offset(moonCx + moonR * 0.62f, moonCy - moonR * 0.45f),
        radius = moonR * 0.92f,
        color = bgColor,
    )
    drawCircle(
        center = Offset(moonCx - moonR * 0.28f, moonCy + moonR * 0.18f),
        radius = moonR * 0.13f,
        color = gold.copy(alpha = 0.35f),
    )

    // 光束：宽束淡、窄束亮，束中浮尘随相位缓漂。
    val beamAlpha = 0.06f + 0.02f * sin(phase * 2f * PI.toFloat())
    val beam = Path().apply {
        moveTo(moonCx - moonR * 0.45f, moonCy + moonR * 0.6f)
        lineTo(cx - halfW * 0.9f, top)
        lineTo(cx + halfW * 0.9f, top)
        lineTo(moonCx + moonR * 0.45f, moonCy + moonR * 0.6f)
        close()
    }
    drawPath(beam, gold.copy(alpha = beamAlpha))
    val narrowBeam = Path().apply {
        moveTo(moonCx - moonR * 0.18f, moonCy + moonR * 0.55f)
        lineTo(cx - halfW * 0.42f, top)
        lineTo(cx + halfW * 0.42f, top)
        lineTo(moonCx + moonR * 0.18f, moonCy + moonR * 0.55f)
        close()
    }
    drawPath(narrowBeam, gold.copy(alpha = beamAlpha * 1.6f))
    for (i in 0 until 6) {
        val frac = 0.18f + i * 0.14f
        val drift = sin(phase * 2f * PI.toFloat() + i * 1.3f)
        val x = moonCx + (cx - moonCx) * frac + cos(phase * 2f * PI.toFloat() + i * 0.9f) * w * 0.008f
        val y = moonCy + (top - moonCy) * frac + drift * h * 0.012f
        drawCircle(
            center = Offset(x, y),
            radius = w * 0.006f,
            color = gold.copy(alpha = 0.25f + 0.25f * (0.5f + 0.5f * drift)),
        )
    }
    // 星：细四角星，随相位明暗交替。
    val stars = listOf(
        Offset(w * 0.13f, h * 0.11f),
        Offset(w * 0.34f, h * 0.06f),
        Offset(w * 0.57f, h * 0.12f),
        Offset(w * 0.94f, h * 0.36f),
        Offset(w * 0.22f, h * 0.23f),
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

    // 书的落影：弧形柔影，不用硬矩形。
    val shadow = Path().apply {
        moveTo(cx - halfW * 1.25f, bottom + h * 0.03f)
        quadraticTo(cx, bottom + h * 0.065f, cx + halfW * 1.25f, bottom + h * 0.03f)
        quadraticTo(cx, bottom + h * 0.015f, cx - halfW * 1.25f, bottom + h * 0.03f)
        close()
    }
    drawPath(shadow, inkColor.copy(alpha = 0.10f))

    // 书封：比纸页略大、略低，纸页压在上面。
    val coverPath = Path().apply {
        moveTo(cx - halfW - w * 0.018f, top + h * 0.018f)
        quadraticTo(cx, top - h * 0.008f, cx + halfW + w * 0.018f, top + h * 0.018f)
        lineTo(cx + halfW + w * 0.018f, bottom + h * 0.018f)
        quadraticTo(cx, bottom + h * 0.028f, cx - halfW - w * 0.018f, bottom + h * 0.018f)
        close()
    }
    drawPath(coverPath, cover)
    drawPath(coverPath, inkColor.copy(alpha = 0.35f), style = Stroke(width = w * 0.005f))

    // 纸页厚度：先画下层纸页，再画主纸页。
    drawStaticPage(left = true, cx, top + h * 0.012f, bottom + h * 0.012f, halfW, paperBack, outline.copy(alpha = 0.5f))
    drawStaticPage(left = false, cx, top + h * 0.012f, bottom + h * 0.012f, halfW, paperBack, outline.copy(alpha = 0.5f))
    drawStaticPage(left = true, cx, top, bottom, halfW, paper, outline)
    drawStaticPage(left = false, cx, top, bottom, halfW, paper, outline)
    drawTextBlock(left = true, cx, top, halfW, pad, lineColor)
    drawTextBlock(left = false, cx, top, halfW, pad, lineColor)
    // 书脊：中部略弯的一条线。
    val spine = Path().apply {
        moveTo(cx, top)
        quadraticTo(cx - w * 0.008f, (top + bottom) / 2f, cx, bottom)
    }
    drawPath(spine, inkColor.copy(alpha = 0.45f), style = Stroke(width = w * 0.006f))

    // 翻动页：前 62% 翻到左页、停顿、末尾淡出，下个循环淡入下一页。
    val flipRaw = if (phase < 0.62f) phase / 0.62f else 1f
    val turn = easeInOutCubic(flipRaw)
    val freeX = cx + halfW * (1f - 2f * turn)
    val lift = sin(turn * PI.toFloat()) * h * 0.085f
    val pageAlpha = when {
        phase < 0.08f -> phase / 0.08f
        phase >= 0.78f -> (1f - (phase - 0.78f) / 0.14f).coerceIn(0f, 1f)
        else -> 1f
    }
    if (pageAlpha > 0f) {
        // 翻动页在下层纸页上投的影：随翻动加深。
        val shadowPath = Path().apply {
            moveTo(cx, top)
            lineTo(freeX, top - lift * 0.35f)
            lineTo(freeX, bottom + lift * 0.1f)
            lineTo(cx, bottom)
            close()
        }
        drawPath(
            shadowPath,
            inkColor.copy(alpha = (0.04f + 0.10f * sin(turn * PI.toFloat())) * pageAlpha),
        )
        val page = Path().apply {
            moveTo(cx, top)
            quadraticTo((cx + freeX) / 2f, top - lift * 1.7f, freeX, top - lift * 0.35f)
            lineTo(freeX, bottom + lift * 0.10f)
            quadraticTo((cx + freeX) / 2f, bottom + lift * 0.65f, cx, bottom)
            close()
        }
        drawPath(page, paper.copy(alpha = pageAlpha))
        // 卷曲面阴影：从书脊向自由边渐深的三角面（实心叠加，越中翻越深）。
        drawPath(
            shadowPath,
            inkColor.copy(alpha = (0.05f + 0.13f * sin(turn * PI.toFloat())) * pageAlpha),
        )
        drawPath(page, outline.copy(alpha = pageAlpha), style = Stroke(width = w * 0.006f))
        // 折痕：书脊到自由边中点的斜线，翻动中段最明显。
        val fold = Path().apply {
            moveTo(cx, (top + bottom) / 2f)
            lineTo(freeX, (top + bottom) / 2f - lift * 0.3f)
        }
        drawPath(
            fold,
            inkColor.copy(alpha = (0.10f + 0.22f * sin(turn * PI.toFloat())) * pageAlpha),
            style = Stroke(width = w * 0.004f),
        )
        // 翻动页上的文字行：长度随自由边变化，弯度跟随卷曲。
        if (abs(freeX - cx) > pad) {
            val sign = if (freeX > cx) 1f else -1f
            val avail = abs(freeX - cx) - pad * 2f
            for (i in 0 until 4) {
                val y = top + h * (0.09f + i * 0.09f) - lift * 0.35f
                val len = avail * (0.88f - i * 0.07f)
                drawCurvedLine(
                    start = Offset(cx + sign * pad, y),
                    end = Offset(cx + sign * (pad + len), y),
                    bend = w * 0.004f,
                    color = lineColor.copy(alpha = pageAlpha * 0.38f),
                    width = w * 0.008f,
                )
            }
        }
    }

    // 光点沿光束滑向书页：主光点 + 三点淡尾，随相位滑行并在两端淡入淡出。
    val sparkAlpha = sin(phase * PI.toFloat())
    if (sparkAlpha > 0.02f) {
        val headPos = Offset(
            moonCx + (cx - moonCx) * phase,
            moonCy + (top + h * 0.01f - moonCy) * phase,
        )
        for (k in 3 downTo 1) {
            val t = phase - k * 0.05f
            if (t <= 0f) continue
            val trailPos = Offset(
                moonCx + (cx - moonCx) * t,
                moonCy + (top + h * 0.01f - moonCy) * t,
            )
            drawCircle(
                center = trailPos,
                radius = w * 0.006f * (1f - k * 0.18f),
                color = gold.copy(alpha = sparkAlpha * (0.45f - k * 0.10f)),
            )
        }
        drawCircle(center = headPos, radius = w * 0.009f, color = gold.copy(alpha = sparkAlpha))
        val spark = Path().apply {
            val r = w * 0.014f
            moveTo(headPos.x, headPos.y - r)
            lineTo(headPos.x + r * 0.32f, headPos.y - r * 0.32f)
            lineTo(headPos.x + r, headPos.y)
            lineTo(headPos.x + r * 0.32f, headPos.y + r * 0.32f)
            lineTo(headPos.x, headPos.y + r)
            lineTo(headPos.x - r * 0.32f, headPos.y + r * 0.32f)
            lineTo(headPos.x - r, headPos.y)
            lineTo(headPos.x - r * 0.32f, headPos.y - r * 0.32f)
            close()
        }
        drawPath(spark, gold.copy(alpha = sparkAlpha))
    }
}

/** 一张静止纸页：外边略低、上下边带弯曲，描边墨色。 */
private fun DrawScope.drawStaticPage(
    left: Boolean,
    cx: Float,
    top: Float,
    bottom: Float,
    halfW: Float,
    paper: Color,
    outline: Color,
) {
    val outerX = if (left) cx - halfW else cx + halfW
    val pageH = size.height
    val path = Path().apply {
        moveTo(cx, top)
        quadraticTo((cx + outerX) / 2f, top - pageH * 0.008f, outerX, top + pageH * 0.012f)
        lineTo(outerX, bottom - pageH * 0.012f)
        quadraticTo((cx + outerX) / 2f, bottom + pageH * 0.008f, cx, bottom)
        close()
    }
    drawPath(path, paper)
    drawPath(path, outline, style = Stroke(width = size.width * 0.006f))
}

/** 静止纸页上的文字块：四行不等长、轻微弯曲，跟随纸页弯曲。 */
private fun DrawScope.drawTextBlock(
    left: Boolean,
    cx: Float,
    top: Float,
    halfW: Float,
    pad: Float,
    lineColor: Color,
) {
    val sign = if (left) -1f else 1f
    val avail = halfW - pad * 2f
    for (i in 0 until 4) {
        val y = top + size.height * (0.09f + i * 0.09f)
        val len = avail * (0.88f - i * 0.07f)
        drawCurvedLine(
            start = Offset(cx + sign * pad, y),
            end = Offset(cx + sign * (pad + len), y),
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
