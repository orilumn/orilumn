package orilumn.reader.ui.filemanager

import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image as SkiaImage
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.filechooser.FileSystemView

private val lookAndFeelLock = Any()
private var lookAndFeelReady = false

/**
 * 桌面端第一次取图标前切到系统 LookAndFeel：FileSystemView 的文件夹图标来自
 * 当前 L&F，Metal 默认图标不会跟随 macOS/Windows/Linux 的系统主题。
 * 应用本身不用 Swing 组件，这里只借它取原生图标，不改 Compose 外观。
 */
private fun ensureSystemLookAndFeel() {
    if (lookAndFeelReady) return
    synchronized(lookAndFeelLock) {
        if (lookAndFeelReady) return
        runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
        lookAndFeelReady = true
    }
}

/** Swing 图标要在 AWT 事件线程上取；调用方已在事件线程时直接执行。 */
private fun <T> onAwt(block: () -> T): T {
    if (SwingUtilities.isEventDispatchThread()) return block()
    var result: Result<T>? = null
    SwingUtilities.invokeAndWait { result = runCatching(block) }
    return result!!.getOrThrow()
}

/**
 * macOS 的 FileSystemView 只会给出 16×16 的文件夹图标，图标模式放大会糊。
 * 系统自带的 GenericFolderIcon.icns 里嵌了多档 PNG（128/256/512/1024），
 * 直接取最大的一档，仍是系统原生图标，不需要额外依赖。
 */
private fun macFolderPng(): ByteArray? = runCatching {
    val icns = File(
        "/System/Library/CoreServices/CoreTypes.bundle/Contents/Resources/GenericFolderIcon.icns",
    )
    if (!icns.isFile) return null
    val data = icns.readBytes()
    if (data.size < 8 || String(data, 0, 4, Charsets.US_ASCII) != "icns") return null
    val pngs = mutableMapOf<String, ByteArray>()
    var offset = 8
    while (offset + 8 <= data.size) {
        val type = String(data, offset, 4, Charsets.US_ASCII)
        val length = ((data[offset + 4].toInt() and 0xFF) shl 24) or
            ((data[offset + 5].toInt() and 0xFF) shl 16) or
            ((data[offset + 6].toInt() and 0xFF) shl 8) or
            (data[offset + 7].toInt() and 0xFF)
        if (length < 8 || offset + length > data.size) break
        val pngStart = offset + 8
        if (pngStart + 4 <= data.size && data[pngStart] == 0x89.toByte() &&
            data[pngStart + 1] == 'P'.code.toByte()
        ) {
            pngs[type] = data.copyOfRange(pngStart, offset + length)
        }
        offset += length
    }
    // ic10=1024、ic09=512、ic08=256；其余尺寸太糊，不如退回 Swing 图标。
    listOf("ic10", "ic09", "ic08").firstNotNullOfOrNull { pngs[it] }
}.getOrNull()

/** 先要指定尺寸的原生图标，平台不支持该重载时退回默认尺寸（小图会等比放大）。 */
private fun systemIcon(view: FileSystemView, sample: File, size: Int): Icon? =
    runCatching { view.getSystemIcon(sample, size, size) }.getOrNull()
        ?: runCatching { view.getSystemIcon(sample) }.getOrNull()

/** 用户层·平台适配：桌面运行时取当前系统主题下的文件夹图标。 */
internal actual fun loadSystemFolderIcon(dark: Boolean, sizePx: Int): SystemFolderIcon? = runCatching {
    onAwt {
        macFolderPng()?.let { png ->
            return@onAwt SystemFolderIcon(SkiaImage.makeFromEncoded(png).toComposeImageBitmap())
        }
        ensureSystemLookAndFeel()
        val sample = File(System.getProperty("java.io.tmpdir")).takeIf { it.isDirectory }
            ?: File(System.getProperty("user.home"))
        val icon = systemIcon(FileSystemView.getFileSystemView(), sample, sizePx.coerceAtLeast(16))
            ?: return@onAwt null
        val width = icon.iconWidth.coerceAtLeast(16)
        val height = icon.iconHeight.coerceAtLeast(16)
        val buffered = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = buffered.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        icon.paintIcon(JPanel(), g, 0, 0)
        g.dispose()
        val bytes = ByteArrayOutputStream().also { ImageIO.write(buffered, "png", it) }.toByteArray()
        // 原生图标自带系统主题色，不做 tint。
        SystemFolderIcon(SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap(), tint = null)
    }
}.getOrNull()
