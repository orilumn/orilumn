package orilumn.reader.ui.reader.curl

import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import orilumn.reader.ui.reader.RasterTexture
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image

/**
 * 桌面 actual：整页快照 ↔ JPEG 字节（见 [packCurlSnapshot]）。
 *
 * 用 Skia 自带的编码器：快照本来就是 Skia 位图，编码只多一次像素拷贝 + 一次 JPEG 压缩，
 * 不引入第二条图像管线。解码走 `Image.makeFromEncoded`，出来的是一张不可变图像，
 * Compose 侧照常按需上传纹理。
 */
internal actual fun packCurlSnapshot(sheet: CurlMeshTexture): ByteArray? = runCatching {
    Image.makeFromBitmap(sheet.texture.image.asSkiaBitmap())
        .encodeToData(EncodedImageFormat.JPEG, CURL_SNAPSHOT_JPEG_QUALITY)
        ?.bytes
}.getOrNull()

internal actual fun unpackCurlSnapshot(bytes: ByteArray, uvScale: Float): CurlMeshTexture? = runCatching {
    val image = Image.makeFromEncoded(bytes)
    CurlMeshTexture(
        texture = RasterTexture(image.toComposeImageBitmap()),
        texLeft = 0f,
        texTop = 0f,
        uvScale = uvScale,
    )
}.getOrNull()
