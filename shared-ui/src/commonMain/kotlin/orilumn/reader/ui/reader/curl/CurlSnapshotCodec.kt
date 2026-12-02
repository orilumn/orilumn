package orilumn.reader.ui.reader.curl

/**
 * 翻页快照的**落库格式**：桌面压成 JPEG 字节，Android 保持原位图（见 [CurlSnapshotCache]）。
 *
 * ## 为什么要压
 *
 * 半分辨率整页快照一张约 13MB（2560×1280 RGBA），缓存留 4 张就是 50MB 级；翻页动画里
 * 真正需要同时驻留的只有当前这一对（约 26MB）。压成 JPEG 后一张落在 1MB 上下，
 * 缓存里只留字节，解码出来的纹理只在本页**这一次翻页期间**活着（见 `CurlPageBake.clear`）。
 *
 * 编码（JPEG）放在后台线程：5K 一张编码 57～103ms，与烤图同量级，压在绘制帧里就是一次
 * 明显的起手卡顿（见 [CurlSnapshotCache]）。解码一张 29～53ms，只在真正需要时发生：
 * 顺序翻页由「最近一张」的已解码捷径省掉，回翻才付一次。
 *
 * ## 为什么 Android 不压
 *
 * 平板内容区约 3.8MP，本来就低于半分辨率快照的触发线（见 [bakeScaleFor]），
 * 这条缓存路径在平板上根本走不到；不做压缩就保证平板行为与改前逐像素一致。
 *
 * 两个函数都**不许抛**：编码失败当作「这一张不进压缩缓存」（调用方退回存位图），
 * 解码失败当作「未命中」（调用方重烤）。
 */

/**
 * 把整页快照压成可长期保存的字节；`null` = 本平台不做压缩，缓存直接留位图。
 *
 * 只接受 [CurlMeshTexture] 而不是裸位图：快照的采样倍率（[CurlMeshTexture.uvScale]）
 * 必须跟着一起回传，否则解码出来的图会被当成全分辨率贴图铺满整页。
 */
internal expect fun packCurlSnapshot(sheet: CurlMeshTexture): ByteArray?

/** 把 [packCurlSnapshot] 的字节解回快照；[uvScale] 取原快照的采样倍率。 */
internal expect fun unpackCurlSnapshot(bytes: ByteArray, uvScale: Float): CurlMeshTexture?

/** 桌面 JPEG 质量：q92（高质量档），运动中看不出损失，体积约为 q100 的三分之一。 */
internal const val CURL_SNAPSHOT_JPEG_QUALITY: Int = 92
