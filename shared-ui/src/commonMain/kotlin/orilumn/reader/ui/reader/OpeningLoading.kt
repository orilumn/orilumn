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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 开书等待画面（用户层）：屏幕中央一本摊开的立体书，书脊两侧谷部压暗、底边露出纸页叠层，
 * 一页绕书脊翻向另一侧——翻动页是**绕脊旋转的曲面**（竖切片逐片着色），不是平面四边形：
 * 页平贴右页时与右页同形（同纸色、同谷影、同文字行），抬起来才显形；竖起来时是
 * 一片贴脊窄带加一道月光刃光；落页时自由边带纸面余振，影随页走。
 *
 * 只在 [ReaderScreen] 的 `openPos == null` 且未失败时出现；落位后分支切换、动画随之停。
 * 纯 Compose 画布 + 无限循环相位，不读宿主、不进排版/渲染层。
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
            animation = tween(durationMillis = 3400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
    )
    Box(
        modifier = modifier.fillMaxSize().background(bgColor),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(modifier = Modifier.size(320.dp, 240.dp)) {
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

/** 场景配色：日夜两套纸色，书封独立于墨色。 */
private data class SceneColors(
    val paper: Color,
    val paperBack: Color,
    val cover: Color,
    val gold: Color,
    val moonPale: Color,
    val glint: Color,
    val outline: Color,
    val lineColor: Color,
    val ink: Color,
)

/** 翻动页一帧的时序量。 */
private data class SheetTiming(
    /** 扫页进度（已缓动，0..1）。 */
    val sweep: Float,
    /** 落页后自由边的余振（px，带符号）。 */
    val flutter: Float,
    /** 整页浓度 0..1。 */
    val alpha: Float,
)

/** 一页纸的版面参数：书脊、外边、文字行的公共几何，静止页与翻动页共用。 */
private data class PageLayout(
    val cx: Float,
    val topSpine: Float,
    val bottomSpine: Float,
    val outerTop: Float,
    val outerBottom: Float,
    val halfW: Float,
    val pad: Float,
) {
    /** 第 [i] 行文字（0..3）在 u 处的行坐标：上下边之间按 frac 插值，沿 u 线性。 */
    fun rowY(u: Float, i: Int): Float {
        val frac = 0.18f + 0.14f * i
        val topY = topSpine + (outerTop - topSpine) * u
        val botY = bottomSpine + (outerBottom - bottomSpine) * u
        return topY + (botY - topY) * frac
    }

    /** 第 [i] 行文字的起止 u：起点离书脊 [pad]，长度随行为递减。 */
    fun textU(i: Int): Pair<Float, Float> {
        val u0 = pad / halfW
        val len = (halfW - pad * 2f) * (0.88f - 0.07f * i)
        return u0 to (pad + len) / halfW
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

/** 一个色调按系数提亮/压暗（系数 <1 压暗），用于翻动页逐片着色。 */
private fun shade(color: Color, k: Float): Color =
    color.copy(
        red = (color.red * k).coerceIn(0f, 1f),
        green = (color.green * k).coerceIn(0f, 1f),
        blue = (color.blue * k).coerceIn(0f, 1f),
    )

private fun DrawScope.drawOpeningScene(phase: Float, bgColor: Color, inkColor: Color) {
    val w = size.width
    val h = size.height
    val dark = luminance(bgColor) < 0.45
    val colors = SceneColors(
        paper = if (dark) Color(0xFFF3EAD6) else Color(0xFFFAF6EC),
        paperBack = if (dark) Color(0xFFE0D2B6) else Color(0xFFEDE3CC),
        // 书封：夜间深蓝、日间深棕，纸页压在封面上才有书的体量。
        cover = if (dark) Color(0xFF233043) else Color(0xFF6B4A2F),
        gold = Color(0xFFC8A15A),
        moonPale = Color(0xFFE9D29B),
        glint = Color(0xFFFFF3D6),
        outline = inkColor.copy(alpha = 0.40f),
        lineColor = inkColor.copy(alpha = 0.30f),
        ink = inkColor,
    )

    val layout = PageLayout(
        cx = w / 2f,
        topSpine = h * 0.36f,
        bottomSpine = h * 0.86f,
        outerTop = h * 0.42f,
        outerBottom = h * 0.82f,
        halfW = w * 0.40f,
        pad = w * 0.05f,
    )
    with(layout) {
        // 月亮：多层实心柔光晕，月牙以底色圆遮去右上。
        val moonCx = w * 0.84f
        val moonCy = h * 0.14f
        val moonR = w * 0.07f
        drawCircle(center = Offset(moonCx, moonCy), radius = moonR * 3.2f, color = colors.gold.copy(alpha = 0.03f))
        drawCircle(center = Offset(moonCx, moonCy), radius = moonR * 2.4f, color = colors.gold.copy(alpha = 0.05f))
        drawCircle(center = Offset(moonCx, moonCy), radius = moonR * 1.6f, color = colors.gold.copy(alpha = 0.08f))
        drawCircle(center = Offset(moonCx, moonCy), radius = moonR, color = colors.moonPale)
        drawCircle(
            center = Offset(moonCx + moonR * 0.62f, moonCy - moonR * 0.45f),
            radius = moonR * 0.92f,
            color = bgColor,
        )
        // 星：细四角星，随相位明暗交替。
        val stars = listOf(
            Offset(w * 0.12f, h * 0.10f),
            Offset(w * 0.34f, h * 0.05f),
            Offset(w * 0.60f, h * 0.12f),
            Offset(w * 0.20f, h * 0.24f),
        )
        stars.forEachIndexed { i, center ->
            val twinkle = 0.25f + 0.45f * (0.5f + 0.5f * sin(phase * 2f * PI.toFloat() + i * 1.7f))
            drawPath(starPath(center, w * 0.010f), colors.gold.copy(alpha = twinkle))
        }
        // 月光在书顶汇成一团柔光（取代早先的宽光束：束的直边太硬，像贴了张梯形纸）。
        val glowCy = topSpine - h * 0.02f
        val breathe = 0.5f + 0.5f * sin(phase * 2f * PI.toFloat())
        drawCircle(center = Offset(cx, glowCy), radius = halfW * 1.5f, color = colors.gold.copy(alpha = 0.025f + 0.01f * breathe))
        drawCircle(center = Offset(cx, glowCy), radius = halfW * 1.05f, color = colors.gold.copy(alpha = 0.035f + 0.015f * breathe))
        drawCircle(center = Offset(cx, glowCy), radius = halfW * 0.62f, color = colors.gold.copy(alpha = 0.05f + 0.02f * breathe))
        // 浮尘：柔光里缓漂的三粒。
        for (i in 0 until 3) {
            val drift = sin(phase * 2f * PI.toFloat() + i * 2.1f)
            val x = cx + (i - 1f) * halfW * 0.55f + cos(phase * 2f * PI.toFloat() + i * 1.4f) * w * 0.012f
            val y = glowCy - h * 0.06f + drift * h * 0.03f
            drawCircle(
                center = Offset(x, y),
                radius = w * 0.005f,
                color = colors.gold.copy(alpha = 0.18f + 0.18f * (0.5f + 0.5f * drift)),
            )
        }

        // 书的落影：弧形柔影。
        val dropShadow = Path().apply {
            moveTo(cx - halfW * 1.25f, bottomSpine + h * 0.03f)
            quadraticTo(cx, bottomSpine + h * 0.065f, cx + halfW * 1.25f, bottomSpine + h * 0.03f)
            quadraticTo(cx, bottomSpine + h * 0.015f, cx - halfW * 1.25f, bottomSpine + h * 0.03f)
            close()
        }
        drawPath(dropShadow, inkColor.copy(alpha = 0.10f))

        // 书封：比纸页略大、略低，压在最下。
        val coverPath = Path().apply {
            moveTo(cx - halfW - w * 0.02f, topSpine + h * 0.015f)
            quadraticTo(cx, topSpine - h * 0.01f, cx + halfW + w * 0.02f, topSpine + h * 0.015f)
            lineTo(cx + halfW + w * 0.02f, bottomSpine + h * 0.015f)
            quadraticTo(cx, bottomSpine + h * 0.03f, cx - halfW - w * 0.02f, bottomSpine + h * 0.015f)
            close()
        }
        drawPath(coverPath, colors.cover)
        drawPath(coverPath, inkColor.copy(alpha = 0.30f), style = Stroke(width = w * 0.005f))

        // 两侧纸页：外边一层错位薄页露侧厚，底边两层错位页露叠层，再画主纸页。
        for (left in listOf(true, false)) {
            val sign = if (left) -1f else 1f
            // 底边叠层：先深后浅两层，压在主页底下只露出下缘。
            for (layer in 2 downTo 1) {
                val path = pagePath(
                    left = left, layout = this@with,
                    dx = 0f, dy = layer * h * 0.011f, h = h,
                )
                drawPath(path, shade(colors.paperBack, 0.97f - layer * 0.02f))
                drawPath(path, colors.outline.copy(alpha = 0.25f), style = Stroke(width = w * 0.004f))
            }
            // 外边错位薄页：只向外挪一点，露一道侧厚。
            val side = pagePath(
                left = left, layout = this@with,
                dx = sign * w * 0.007f, dy = h * 0.004f, h = h,
            )
            drawPath(side, colors.paperBack)
            drawPath(side, colors.outline.copy(alpha = 0.30f), style = Stroke(width = w * 0.004f))
            val main = pagePath(left = left, layout = this@with, dx = 0f, dy = 0f, h = h)
            drawPath(main, colors.paper)
            // 谷部阴影：书脊一侧压暗、向外渐隐，摊开的 V 形立体感全靠它。
            clipPath(main) {
                drawRect(
                    brush = gutterShader(cx, sign, halfW, colors.ink),
                    topLeft = Offset(if (left) cx - halfW else cx, 0f),
                    size = Size(halfW, size.height),
                )
            }
            drawPath(main, colors.outline, style = Stroke(width = w * 0.005f))
        }
        // 静止页文字：与翻动页同一套行坐标（[PageLayout.rowY]/[textU]），平贴时两者同形。
        drawTextBlock(left = true, colors, layout)
        drawTextBlock(left = false, colors, layout)
        // 书脊：中部略弯的一条线。
        val spine = Path().apply {
            moveTo(cx, topSpine)
            quadraticTo(cx - w * 0.008f, (topSpine + bottomSpine) / 2f, cx, bottomSpine)
        }
        drawPath(spine, inkColor.copy(alpha = 0.35f), style = Stroke(width = w * 0.005f))

        // 翻动页：影先画（落在纸面上），页再压上去。
        val timing = sheetTiming(phase, h)
        if (timing.alpha > 0f) {
            drawSheetShadow(timing, colors, layout)
            drawTurningSheet(timing, colors, layout, w, h)
        }
    }
}

/** 谷部渐变：书脊处最暗、42% 页宽处化无。书页与翻动页共用，平贴时两者才同形。 */
private fun gutterShader(cx: Float, sign: Float, halfW: Float, ink: Color): Brush =
    Brush.linearGradient(
        colorStops = arrayOf(
            0f to ink.copy(alpha = 0.14f),
            0.42f to Color.Transparent,
        ),
        start = Offset(cx, 0f),
        end = Offset(cx + sign * halfW, 0f),
    )

/**
 * 翻动页时序：一个循环里「扫过 → 落定余振 → 淡进书页 → 静置」。
 *
 * 页起手就平贴在右页上（与右页同形，见 [drawTurningSheet]），抬起来才显形；
 * 落页后淡进书页，下一循环再从右页起手。余振是落定后自由边上下颤两下、迅速衰减——
 * 纸落进书里的样子。
 */
private fun sheetTiming(phase: Float, h: Float): SheetTiming {
    val sweep = easeInOutCubic(((phase - 0.04f) / 0.56f).coerceIn(0f, 1f))
    val alpha = when {
        phase < 0.02f -> 0f
        phase < 0.10f -> (phase - 0.02f) / 0.08f
        phase < 0.80f -> 1f
        phase < 0.93f -> 1f - (phase - 0.80f) / 0.13f
        else -> 0f
    }
    val t = ((phase - 0.60f) / 0.20f).coerceIn(0f, 1f)
    val flutter = if (phase in 0.60f..0.80f) {
        0.014f * h * sin(t * 6f * PI.toFloat()) * exp(-3.2f * t)
    } else {
        0f
    }
    return SheetTiming(sweep, flutter, alpha)
}

/** 翻动页影：页抬起来时投影落在书页上，随页走、随抬升浓；夹在两页轮廓内，不外溢。 */
private fun DrawScope.drawSheetShadow(
    timing: SheetTiming,
    colors: SceneColors,
    layout: PageLayout,
) {
    with(layout) {
        val theta = PI.toFloat() * timing.sweep
        val lift = sin(theta).coerceAtLeast(0f)
        if (lift <= 0.02f) return
        val extent = abs(cos(theta)) * halfW
        if (extent < size.width * 0.01f) return
        val side = if (cos(theta) >= 0f) 1f else -1f
        val shadow = Path().apply {
            moveTo(cx, topSpine + size.height * 0.010f)
            lineTo(cx + side * extent, outerTop + size.height * 0.010f)
            lineTo(cx + side * extent, outerBottom - size.height * 0.004f)
            lineTo(cx, bottomSpine - size.height * 0.006f)
            close()
        }
        // 夹在两页轮廓内：影只落在纸面上，不糊到书封外的底色上。
        val pages = Path().apply {
            addPath(pagePath(left = true, layout = this@with, dx = 0f, dy = 0f, h = size.height))
            addPath(pagePath(left = false, layout = this@with, dx = 0f, dy = 0f, h = size.height))
        }
        clipPath(pages) {
            drawPath(shadow, colors.ink.copy(alpha = 0.11f * lift * timing.alpha))
        }
    }
}

/**
 * 翻动页：绕书脊旋转的一张曲面纸，按竖切片逐片着色。
 *
 * u 从书脊(0)到自由边(1)：x 随 cosθ 从右缘扫到左缘；抬升随 sinθ 起落，自由边抬得最多
 * （纸不是刚性平板，中段向上弯）。θ=0 时整页与右页同形——同纸色、同谷部渐变、
 * 同文字行（[PageLayout] 共用），所以起手淡入看不出来，抬起来才显形。
 * cosθ 过零后画纸背色；接近垂直时补一道刃光（纸的侧边接住月光）。
 */
private fun DrawScope.drawTurningSheet(
    timing: SheetTiming,
    colors: SceneColors,
    layout: PageLayout,
    w: Float,
    h: Float,
) {
    with(layout) {
        val theta = PI.toFloat() * timing.sweep
        val sinT = sin(theta)
        val cosT = cos(theta)
        val alpha = timing.alpha

        // 曲面参数化：抬升随 sinθ 起落，自由边抬得最多（0.30 + 0.70·u^1.5）。
        val liftMax = h * 0.10f
        fun liftAt(u: Float): Float =
            sinT.coerceAtLeast(0f) * liftMax * (0.30f + 0.70f * u * sqrt(u)) + timing.flutter * u * u
        fun xAt(u: Float): Float = cx + u * halfW * cosT
        fun topEdgeAt(u: Float): Float =
            topSpine + (outerTop - topSpine) * u - liftAt(u)
        fun botEdgeAt(u: Float): Float =
            bottomSpine + (outerBottom - bottomSpine) * u - liftAt(u) * 0.45f

        // 竖切片逐片着色：正面纸色（近垂直压暗），背面纸背色。谷部交给渐变，不在片上压。
        val n = 26
        val frontBase = 1f - 0.10f * sinT.coerceIn(0f, 1f)
        for (i in 0 until n) {
            val u0 = i / n.toFloat()
            val u1 = (i + 1) / n.toFloat()
            val path = Path().apply {
                moveTo(xAt(u0), topEdgeAt(u0))
                lineTo(xAt(u1), topEdgeAt(u1))
                lineTo(xAt(u1), botEdgeAt(u1))
                lineTo(xAt(u0), botEdgeAt(u0))
                close()
            }
            val color = if (cosT >= 0f) shade(colors.paper, frontBase) else colors.paperBack
            drawPath(path, color.copy(alpha = alpha))
        }

        // 谷部渐变：正面背面都压一条（与书页同一条 shader），翻过去谷影还在。
        val sheet = Path().apply {
            moveTo(xAt(0f), topEdgeAt(0f))
            for (i in 1..n) {
                val u = i / n.toFloat()
                lineTo(xAt(u), topEdgeAt(u))
            }
            for (i in n downTo 0) {
                val u = i / n.toFloat()
                lineTo(xAt(u), botEdgeAt(u))
            }
            close()
        }
        clipPath(sheet) {
            val sign = if (cosT >= 0f) 1f else -1f
            drawRect(
                brush = gutterShader(cx, sign, halfW, colors.ink),
                topLeft = Offset(if (cosT >= 0f) cx else cx - halfW, 0f),
                size = Size(halfW, size.height),
            )
        }

        // 正面文字行：与静止页同一套行坐标，端点跟着曲面走；翻过脊就是背面，不画。
        if (cosT > 0.05f) {
            for (i in 0 until 4) {
                val (u0, u1) = textU(i)
                val x0 = xAt(u0)
                val x1 = xAt(u1)
                val y0 = rowY(u0, i) - liftAt(u0)
                val y1 = rowY(u1, i) - liftAt(u1)
                val path = Path().apply {
                    moveTo(x0, y0)
                    quadraticTo((x0 + x1) / 2f, (y0 + y1) / 2f + w * 0.004f, x1, y1)
                }
                drawPath(
                    path,
                    colors.lineColor.copy(alpha = colors.lineColor.alpha * alpha),
                    style = Stroke(width = w * 0.008f, cap = StrokeCap.Round),
                )
            }
        }

        // 刃光：页竖起来那一下（|cosθ| 最小），纸的侧边接住月光，是一条贴脊的细亮线。
        val edgeOn = 1f - (abs(cosT) / 0.22f).coerceIn(0f, 1f)
        if (edgeOn > 0f) {
            val topY = minOf(topEdgeAt(0.98f), topEdgeAt(0f))
            val botY = maxOf(botEdgeAt(0.98f), botEdgeAt(0f))
            drawLine(
                start = Offset(cx, topY),
                end = Offset(cx, botY),
                color = colors.glint.copy(alpha = 0.75f * edgeOn * alpha),
                strokeWidth = w * 0.006f,
                cap = StrokeCap.Round,
            )
        }

        // 自由边：一条细纸边光，随页走（不画星形光点，太热闹）。
        val freeX = xAt(1f)
        if (abs(freeX - cx) > w * 0.015f) {
            drawLine(
                start = Offset(freeX, topEdgeAt(1f)),
                end = Offset(freeX, botEdgeAt(1f)),
                color = colors.glint.copy(alpha = 0.35f * alpha * sinT.coerceAtLeast(0f)),
                strokeWidth = w * 0.004f,
                cap = StrokeCap.Round,
            )
        }
    }
}

/** 细四角星。 */
private fun starPath(center: Offset, r: Float): Path = Path().apply {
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

/** 一张纸页的轮廓：书脊到外边，上下边带透视弯曲；[dx]/[dy] 给厚度层错位。 */
private fun pagePath(
    left: Boolean,
    layout: PageLayout,
    dx: Float,
    dy: Float,
    h: Float,
): Path = with(layout) {
    val outerX = if (left) cx - halfW else cx + halfW
    Path().apply {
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

/** 静止纸页上的文字块：四行不等长，沿行坐标走（与翻动页共用 [PageLayout]）。 */
private fun DrawScope.drawTextBlock(
    left: Boolean,
    colors: SceneColors,
    layout: PageLayout,
) = with(layout) {
    val sign = if (left) -1f else 1f
    for (i in 0 until 4) {
        val (u0, u1) = textU(i)
        val x0 = cx + sign * u0 * halfW
        val x1 = cx + sign * u1 * halfW
        val y0 = rowY(u0, i)
        val y1 = rowY(u1, i)
        val path = Path().apply {
            moveTo(x0, y0)
            quadraticTo((x0 + x1) / 2f, (y0 + y1) / 2f + size.width * 0.004f, x1, y1)
        }
        drawPath(path, colors.lineColor, style = Stroke(width = size.width * 0.008f, cap = StrokeCap.Round))
    }
}