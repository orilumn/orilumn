package orilumn.reader.data.opds

import okio.FileSystem
import orilumn.reader.io.AppRoot

/**
 * 书库 logo 落盘（数据层）：`<数据根>/opds-logos/logo_<sourceId>.img`。
 * 字节原样存，解码交给 UI 层统一入口（[orilumn.reader.ui.imageBitmapOf] 不在本层依赖里）；
 * 存/读都过 [unwrapIco] 归一：ICO 容器拆成内嵌 PNG/JPEG 再落盘，老安装里的裸 ICO 读盘时也现拆，
 * 各端解码同一份字节。[AppRoot] 未注入数据根时静默降级（load 回 null、save 回 false），不挡浏览主流程。
 */
object OpdsLogoStore {
    private const val DIR_NAME = "opds-logos"

    private fun fileFor(sourceId: Long) = AppRoot.root?.let { root -> root / DIR_NAME / "logo_$sourceId.img" }

    fun load(sourceId: Long): ByteArray? = runCatching {
        val file = fileFor(sourceId) ?: return@runCatching null
        val fs = FileSystem.SYSTEM
        if (!fs.exists(file)) return@runCatching null
        unwrapIco(fs.read(file) { readByteArray() })
    }.getOrNull()

    fun save(sourceId: Long, bytes: ByteArray): Boolean = runCatching {
        val file = fileFor(sourceId) ?: return@runCatching false
        val fs = FileSystem.SYSTEM
        file.parent?.let { parent -> if (!fs.exists(parent)) fs.createDirectories(parent) }
        fs.write(file) { write(unwrapIco(bytes)) }
        true
    }.getOrDefault(false)

    /** 书库链接删除时调用：连带清掉 logo 残留。 */
    fun delete(sourceId: Long) {
        runCatching {
            val file = fileFor(sourceId) ?: return@runCatching
            val fs = FileSystem.SYSTEM
            if (fs.exists(file)) fs.delete(file)
        }
    }
}

/**
 * 拆 ICO 容器：字节是 ICO（头 `00 00 01 00` + 目录 + 图像数据）时，返回 PNG/JPEG 编码、
 * 容量最大的那个条目内嵌图像字节；其余输入（本就是 PNG/JPEG，或 ICO 里只有 BMP 等拆不出
 * 通用格式者）原样返回。
 *
 * 动机：ICO 容器不是各端解码器的公约数——平板解码器认它、桌面 Skia 不一定认；不拆口径，
 * 同一个 logo 就会一端有图、一端回退占位。拆成内嵌 PNG/JPEG 后各端解码同一份字节。
 */
internal fun unwrapIco(bytes: ByteArray): ByteArray {
    // ICO 头：reserved(2)=0、type(2)=1（图标）、count(2)。
    if (bytes.size < 6 || bytes[0] != 0.toByte() || bytes[1] != 0.toByte()) return bytes
    if (bytes[2] != 1.toByte() || bytes[3] != 0.toByte()) return bytes
    val count = ((bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8))
    if (count <= 0) return bytes
    val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
    var bestOffset = -1
    var bestSize = 0
    for (i in 0 until count) {
        val entryAt = 6 + i * 16
        if (entryAt + 16 > bytes.size) break
        val size = readLe32(bytes, entryAt + 8)
        val offset = readLe32(bytes, entryAt + 12)
        if (size <= 0 || offset < 0) continue
        val end = offset.toLong() + size
        if (end > bytes.size) continue
        val isPng = startsWith(bytes, offset, pngSig)
        val isJpeg = size >= 3 &&
            bytes[offset] == 0xFF.toByte() &&
            (bytes[offset + 1].toInt() and 0xFF) == 0xD8 &&
            (bytes[offset + 2].toInt() and 0xFF) == 0xFF
        if (!isPng && !isJpeg) continue
        if (size > bestSize) {
            bestSize = size
            bestOffset = offset
        }
    }
    if (bestOffset < 0) return bytes
    return bytes.copyOfRange(bestOffset, bestOffset + bestSize)
}

private fun readLe32(b: ByteArray, at: Int): Int =
    (b[at].toInt() and 0xFF) or
        ((b[at + 1].toInt() and 0xFF) shl 8) or
        ((b[at + 2].toInt() and 0xFF) shl 16) or
        ((b[at + 3].toInt() and 0xFF) shl 24)

private fun startsWith(b: ByteArray, at: Int, sig: ByteArray): Boolean =
    b.size >= at + sig.size && sig.indices.all { b[at + it] == sig[it] }
