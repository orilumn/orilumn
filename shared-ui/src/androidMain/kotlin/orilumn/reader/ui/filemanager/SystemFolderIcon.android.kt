package orilumn.reader.ui.filemanager

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import androidx.compose.ui.graphics.asImageBitmap

/**
 * 用户层·平台适配：Android 框架只给了灰色的 `ic_doc_folder`（文档夹），和桌面端
 * （macOS/Windows）那套彩色系统文件夹不是一套视觉。这里按 macOS 系统文件夹的样子
 * 直接画一个蓝色文件夹：左侧凸起的标签、浅蓝背板、带高光与折边的前面板。
 *
 * 矢量绘制，任意像素边长都清晰；位图自带系统蓝，不参与主题着色（深色主题下也是蓝色）。
 */

// 归一化坐标（0..1，画布按 sizePx 等比缩放），比例取自 macOS 系统文件夹图标。
private const val LEFT = 0.02f
private const val RIGHT = 0.98f
private const val TAB_TOP = 0.137f
private const val BODY_TOP = 0.207f
private const val BOTTOM = 0.90f
private const val BODY_RADIUS = 0.09f
private const val TAB_RIGHT = 0.30f
private const val TAB_SLOPE_END = 0.40f
private const val FLAP_TOP = 0.25f
private const val FLAP_BOTTOM = 0.885f
private const val FLAP_RADIUS = 0.07f

internal actual fun loadSystemFolderIcon(dark: Boolean, sizePx: Int): SystemFolderIcon? = runCatching {
    val size = sizePx.coerceAtLeast(24)
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.scale(size.toFloat(), size.toFloat())
    drawFolder(canvas)
    SystemFolderIcon(bitmap = bitmap.asImageBitmap(), tint = null)
}.getOrNull()

private fun drawFolder(canvas: Canvas) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isDither = true }

    // 背板：左侧标签沿斜边接到底板，标签与底板同一条轮廓。
    val back = Path().apply {
        moveTo(LEFT, TAB_TOP + BODY_RADIUS * 0.55f)
        quadTo(LEFT, TAB_TOP, LEFT + BODY_RADIUS * 0.55f, TAB_TOP)
        lineTo(TAB_RIGHT, TAB_TOP)
        cubicTo(
            TAB_RIGHT + 0.05f, TAB_TOP,
            TAB_SLOPE_END, BODY_TOP - 0.02f,
            TAB_SLOPE_END, BODY_TOP,
        )
        lineTo(RIGHT - BODY_RADIUS, BODY_TOP)
        quadTo(RIGHT, BODY_TOP, RIGHT, BODY_TOP + BODY_RADIUS)
        lineTo(RIGHT, BOTTOM - BODY_RADIUS)
        quadTo(RIGHT, BOTTOM, RIGHT - BODY_RADIUS, BOTTOM)
        lineTo(LEFT + BODY_RADIUS, BOTTOM)
        quadTo(LEFT, BOTTOM, LEFT, BOTTOM - BODY_RADIUS)
        close()
    }
    paint.shader = LinearGradient(
        0f, TAB_TOP, 0f, BOTTOM,
        intArrayOf(0xFFA2E1FF.toInt(), 0xFF8ED9FD.toInt(), 0xFF7BCDF8.toInt()),
        floatArrayOf(0f, 0.5f, 1f),
        Shader.TileMode.CLAMP,
    )
    canvas.drawPath(back, paint)

    // 前面板：顶部亮、中部渐亮、接近底部压暗，最下面两道折边让文件夹有厚度。
    val flap = Path().apply {
        addRoundRect(
            RectF(LEFT, FLAP_TOP, RIGHT, FLAP_BOTTOM),
            FLAP_RADIUS,
            FLAP_RADIUS,
            Path.Direction.CW,
        )
    }
    paint.shader = LinearGradient(
        0f, FLAP_TOP, 0f, FLAP_BOTTOM,
        intArrayOf(
            0xFF69CAF8.toInt(),
            0xFF75D1FA.toInt(),
            0xFF7DD5FB.toInt(),
            0xFF74CCF4.toInt(),
            0xFF87D4F4.toInt(),
            0xFF6CC6ED.toInt(),
            0xFF78CCF1.toInt(),
            0xFF5EB4DD.toInt(),
        ),
        floatArrayOf(0f, 0.30f, 0.55f, 0.82f, 0.86f, 0.90f, 0.96f, 1f),
        Shader.TileMode.CLAMP,
    )
    canvas.drawPath(flap, paint)
}
