package orilumn.reader.ui.reader

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.sin

/**
 * 开书等待画面（用户层）：屏幕中央一排平排的美术字「阅读是美的」——阅/读大、是收小、美最大，
 * 每个字逐个起跳连成一道波（跳幅随字放大，「美」跳得最高）；「美」字用彩虹色渐变填充点睛；
 * 字下面一行小字「正在打开书籍」。
 *
 * 只在 [ReaderScreen] 的 `openPos == null` 且未失败时出现；落位后分支切换、动画随之停。
 * 不读宿主、不进排版/渲染层；颜色只取传入的底色/墨色，日夜底色自动适配。
 */
@Composable
fun OpeningLoading(
    bgColor: Color,
    inkColor: Color,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "dance")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        label = "phase",
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
    )
    val density = LocalDensity.current
    // 字面规格：字号与跳幅（跳幅随字放大，「美」跳得最高）；字面平排不倾斜。
    val chars = listOf(
        CharSpec('阅', 30f, 12f, inkColor, false),
        CharSpec('读', 30f, 16f, inkColor, false),
        CharSpec('是', 17f, 8f, inkColor, false),
        CharSpec('美', 54f, 24f, Color.Unspecified, true),
        CharSpec('的', 17f, 8f, inkColor, false),
    )
    Box(
        modifier = modifier.fillMaxSize().background(bgColor),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                chars.forEachIndexed { i, c ->
                    // 每个字在循环里错开 0.11 起跳：跳半程、歇半程，连起来是一道波。
                    val t = (phase + i * 0.11f) % 1f
                    val hop = if (t < 0.45f) sin(PI.toFloat() * (t / 0.45f)) else 0f
                    val hopPx = with(density) { hop * c.hopDp.dp.toPx() }
                    val mod = Modifier.graphicsLayer { translationY = -hopPx }
                    if (!c.rainbow) {
                        Text(
                            text = c.char.toString(),
                            fontSize = c.sizeSp.sp,
                            fontWeight = FontWeight.Bold,
                            color = c.color,
                            modifier = mod,
                        )
                    } else {
                        RainbowChar(c.char, c.sizeSp, density, mod)
                    }
                }
            }
            Text(
                text = "正在打开书籍",
                color = inkColor,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 18.dp),
            )
        }
    }
}

/** 一个美术字的规格：字号、跳幅与是否彩虹填充。 */
private data class CharSpec(
    val char: Char,
    val sizeSp: Float,
    val hopDp: Float,
    val color: Color,
    val rainbow: Boolean,
)

/** 「美」字彩虹锚色：红橙黄绿蓝紫。 */
private val rainbowAnchors = listOf(
    Color(0xFFE4573D),
    Color(0xFFEF9A3C),
    Color(0xFFE8D44D),
    Color(0xFF6FBF58),
    Color(0xFF4D9DE0),
    Color(0xFF9B5DE5),
)

/** 彩虹色带：锚色之间线性插值出 24 带，带够密才看不出阶梯。 */
private val rainbowColors: List<Color> = rainbow(24)

private fun rainbow(bands: Int): List<Color> {
    val segs = rainbowAnchors.size - 1
    return List(bands) { i ->
        val t = i.toFloat() / (bands - 1) * segs
        val s = t.toInt().coerceAtMost(segs - 1)
        val f = t - s
        val a = rainbowAnchors[s]
        val b = rainbowAnchors[s + 1]
        Color(
            red = a.red + (b.red - a.red) * f,
            green = a.green + (b.green - a.green) * f,
            blue = a.blue + (b.blue - a.blue) * f,
            alpha = 1f,
        )
    }
}

/** 彩虹字：整字副本按横带裁切、逐带着色，六带叠出整字渐变。 */
@Composable
private fun RainbowChar(
    char: Char,
    sizeSp: Float,
    density: Density,
    modifier: Modifier,
) {
    val sizePx = with(density) { sizeSp.sp.toPx() }
    val nodeH = sizePx * 1.16f
    val bandH = nodeH / rainbowColors.size
    val bandHPx = bandH.toInt()
    Column(modifier) {
        rainbowColors.forEachIndexed { i, color ->
            Box(
                Modifier
                    .size(with(density) { sizePx.toDp() }, with(density) { bandH.toDp() })
                    .clipToBounds(),
            ) {
                Text(
                    text = char.toString(),
                    fontSize = sizeSp.sp,
                    fontWeight = FontWeight.Bold,
                    color = color,
                    // 整字副本在带槽里负 y 放置：第 i 带露出字的第 i 行，父级裁切成带。
                    modifier = Modifier.layout { measurable, constraints ->
                        val placed = measurable.measure(
                            constraints.copy(minHeight = 0, maxHeight = Int.MAX_VALUE),
                        )
                        layout(placed.width, bandHPx) {
                            placed.place(0, (-i * bandH).toInt())
                        }
                    },
                )
            }
        }
    }
}