package orilumn.reader.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import orilumn.reader.engine.skia.ImageCodec

/**
 * Q1-6 JVM actual：Skia 解码栈（与正文绘制同栈；桌面封面/正文同一口径）。
 * 采样版走 [ImageCodec.decodeScaled]，与阅读面插图同一条「按目标宽缩放、只缩不放」纪律：
 * 文件管理器图标模式一屏几十张封面，若直解原图再交给绘制期缩放，桌面会整帧上传大纹理并
 * 反复搬运几十 MB 位图，滚动明显掉帧。
 */
actual fun imageBitmapOf(bytes: ByteArray): ImageBitmap? = runCatching {
    ImageCodec.decode(bytes)?.image?.toComposeImageBitmap()
}.getOrNull()

actual fun sampledImageBitmapOf(bytes: ByteArray, targetWidth: Int): ImageBitmap? = runCatching {
    ImageCodec.decodeScaled(bytes, targetWidth)?.image?.toComposeImageBitmap()
}.getOrNull()
