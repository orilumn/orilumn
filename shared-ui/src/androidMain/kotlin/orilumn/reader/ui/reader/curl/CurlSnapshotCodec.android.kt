package orilumn.reader.ui.reader.curl

/**
 * Android actual：**不做压缩**，缓存继续持有位图（见 [packCurlSnapshot]）。
 *
 * 平板内容区约 3.8MP，低于半分辨率快照的触发线（见 [bakeScaleFor]），这条缓存路径
 * 在平板上走不到；这里返回 null 是让缓存退回原来的「留一张位图」语义，保证平板行为
 * 与改前逐像素一致。即使将来某台高分辨率设备走到半分辨率快照，也只是多占内存，
 * 不会多一次解码。
 */
internal actual fun packCurlSnapshot(sheet: CurlMeshTexture): ByteArray? = null

internal actual fun unpackCurlSnapshot(bytes: ByteArray, uvScale: Float): CurlMeshTexture? = null
