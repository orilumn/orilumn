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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
 * 月亮光晕与跑马灯点环（金色圆点沿椭圆依次亮起）、光束落到书上、书页从右向左翻动，
 * 翻完短暂停顿再淡入下一页。颜色只取传入的底色/墨色，日夜底色自动适配。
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
            animation = tween(durationMillis = 2600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
    )
    Box(
        modifier = modifier.fillMaxSize().background(bgColor),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(modifier = Modifier.size(260.dp, 200.dp)) {
                drawOpeningScene(phase, bgColor, inkColor)
            }
            Text(
                text = "正在打开书籍",
                color = inkColor,
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
    }
}

/** 底色亮度（与 [TypographicProfile.linkColorHex] 同式）：只决定纸色与光晕的深浅。 */
private fun luminance(color: Color): Double =
    (0.299 * color.red + 0.587 * color.green + 0.114 * color.blue)

private fun DrawScope.drawOpeningScene(phase: Float, bgColor: Color, inkColor: Color) {
    val w = size.width
    val h = size.height
    val dark = luminance(bgColor) < 0.45
    val gold = Color(0xFFC8A15A)
    val paper = if (dark) Color(0xFFF3EAD6) else Color(0xFFFAF6EC)
    val outline = inkColor.copy(alpha = 0.85f)
    val lineColor = inkColor.copy(alpha = 0.35f)

    val cx = w / 2f
    val top = h * 0.40f
    val bottom = h * 0.86f
    val halfW = w * 0.38f
    val pad = w * 0.05f

    // 月亮：光晕、光束先画，书盖住光束下端。
    val moonCx = w * 0.82f
    val moonCy = h * 0.17f
    val moonR = w * 0.085f
    drawCircle(
        center = Offset(moonCx, moonCy),
        radius = moonR * 2.3f,
        color = gold.copy(alpha = 0.05f),
        style = Stroke(width = w * 0.004f),
    )
    drawCircle(
        center = Offset(moonCx, moonCy),
        radius = moonR * 1.65f,
        color = gold.copy(alpha = 0.10f),
        style = Stroke(width = w * 0.004f),
    )
    val beamAlpha = 0.07f + 0.03f * sin(phase * 2f * PI.toFloat())
    val beam = Path().apply {
        moveTo(moonCx - moonR * 0.35f, moonCy + moonR * 0.55f)
        lineTo(cx - halfW, top)
        lineTo(cx + halfW, top)
        lineTo(moonCx + moonR * 0.35f, moonCy + moonR * 0.55f)
        close()
    }
    drawPath(beam, gold.copy(alpha = beamAlpha))

    // 星：四角小星，随相位明暗交替。
    val stars = listOf(
        Offset(w * 0.14f, h * 0.12f),
        Offset(w * 0.34f, h * 0.07f),
        Offset(w * 0.58f, h * 0.13f),
        Offset(w * 0.95f, h * 0.34f),
        Offset(w * 0.24f, h * 0.24f),
    )
    stars.forEachIndexed { i, center ->
        val twinkle = 0.35f + 0.55f * (0.5f + 0.5f * sin(phase * 2f * PI.toFloat() + i * 1.7f))
        val r = w * 0.012f
        val star = Path().apply {
            moveTo(center.x, center.y - r)
            lineTo(center.x + r * 0.35f, center.y - r * 0.35f)
            lineTo(center.x + r, center.y)
            lineTo(center.x + r * 0.35f, center.y + r * 0.35f)
            lineTo(center.x, center.y + r)
            lineTo(center.x - r * 0.35f, center.y + r * 0.35f)
            lineTo(center.x - r, center.y)
            lineTo(center.x - r * 0.35f, center.y - r * 0.35f)
            close()
        }
        drawPath(star, gold.copy(alpha = twinkle))
    }
    // 月牙：整圆画金色，再用底色圆遮去右上，剩左侧月牙。
    drawCircle(center = Offset(moonCx, moonCy), radius = moonR, color = gold)
    drawCircle(
        center = Offset(moonCx + moonR * 0.55f, moonCy - moonR * 0.38f),
        radius = moonR * 0.88f,
        color = bgColor,
    )

    // 书的落影。
    drawRoundRect(
        color = inkColor.copy(alpha = 0.12f),
        topLeft = Offset(cx - halfW * 1.15f, bottom + h * 0.02f),
        size = Size(halfW * 2.3f, h * 0.035f),
        cornerRadius = CornerRadius(4.dp.toPx()),
    )

    // 左右两张静止页：顶部与底部带轻微弯曲，描边墨色。
    drawStaticPage(left = true, cx, top, bottom, halfW, paper, outline)
    drawStaticPage(left = false, cx, top, bottom, halfW, paper, outline)
    // 静止页上的文字行。
    for (i in 0 until 3) {
        val y = top + h * (0.10f + i * 0.11f)
        drawLine(
            color = lineColor,
            start = Offset(cx - halfW + pad, y),
            end = Offset(cx - pad, y),
            strokeWidth = w * 0.008f,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = lineColor,
            start = Offset(cx + pad, y),
            end = Offset(cx + halfW - pad, y),
            strokeWidth = w * 0.008f,
            cap = StrokeCap.Round,
        )
    }
    drawLine(
        color = inkColor.copy(alpha = 0.45f),
        start = Offset(cx, top),
        end = Offset(cx, bottom),
        strokeWidth = w * 0.006f,
    )

    // 翻动页：前 55% 从右翻到左，之后停顿，末尾淡出，下个循环淡入下一页。
    val turnRaw = if (phase < 0.55f) phase / 0.55f else 1f
    val turn = turnRaw * turnRaw * (3f - 2f * turnRaw) // smoothstep
    val freeX = cx + halfW * (1f - 2f * turn)
    val lift = sin(turn * PI.toFloat()) * h * 0.07f
    val pageAlpha = when {
        phase < 0.10f -> phase / 0.10f
        phase >= 0.70f -> (1f - (phase - 0.70f) / 0.20f).coerceIn(0f, 1f)
        else -> 1f
    }
    if (pageAlpha > 0f) {
        val page = Path().apply {
            moveTo(cx, top)
            quadraticTo((cx + freeX) / 2f, top - lift * 1.6f, freeX, top - lift * 0.35f)
            lineTo(freeX, bottom + lift * 0.10f)
            quadraticTo((cx + freeX) / 2f, bottom + lift * 0.6f, cx, bottom)
            close()
        }
        drawPath(page, paper.copy(alpha = pageAlpha))
        drawPath(
            page,
            inkColor.copy(alpha = 0.08f + 0.10f * sin(turn * PI.toFloat())),
            style = Stroke(width = w * 0.004f),
        )
        drawPath(page, outline.copy(alpha = pageAlpha), style = Stroke(width = w * 0.006f))
        // 翻动页上的文字行跟着页走。
        if (abs(freeX - cx) > pad) {
            val x2 = if (freeX > cx) freeX - pad else freeX + pad
            for (i in 0 until 3) {
                val y = top + h * (0.10f + i * 0.11f) - lift * 0.4f
                drawLine(
                    color = lineColor.copy(alpha = pageAlpha * 0.35f),
                    start = Offset(cx + pad, y),
                    end = Offset(x2, y),
                    strokeWidth = w * 0.008f,
                    cap = StrokeCap.Round,
                )
            }
        }
    }

    // 跑马灯点环：12 个金点绕书椭圆，亮点随相位依次推进。
    val centerY = h * 0.63f
    val rx = w * 0.47f
    val ry = h * 0.32f
    val head = phase * 2f * PI.toFloat()
    for (i in 0 until 12) {
        val angle = i * PI.toFloat() / 6f
        val diff = abs(((angle - head + PI.toFloat()) % (2f * PI.toFloat())) - PI.toFloat())
        val alpha = 0.25f + 0.75f * (0.5f + 0.5f * cos(diff))
        drawCircle(
            center = Offset(cx + rx * cos(angle), centerY + ry * sin(angle)),
            radius = w * 0.009f,
            color = gold.copy(alpha = alpha),
        )
    }
}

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
    val path = Path().apply {
        moveTo(cx, top)
        quadraticTo((cx + outerX) / 2f, top - 6f, outerX, top + 6f)
        lineTo(outerX, bottom - 6f)
        quadraticTo((cx + outerX) / 2f, bottom + 6f, cx, bottom)
        close()
    }
    drawPath(path, paper)
    drawPath(path, outline, style = Stroke(width = size.width * 0.006f))
}
