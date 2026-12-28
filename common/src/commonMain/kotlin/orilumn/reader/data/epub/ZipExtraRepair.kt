package orilumn.reader.data.epub

import okio.FileSystem
import okio.Path
import orilumn.reader.time.platformNowMs
import kotlin.random.Random

/**
 * 数据层：为 ZIP extra 字段不合规的 EPUB 生成一份只修 extra 的临时副本。
 *
 * 部分旧工具写出的扩展时间戳（0x5455）把 flags 标了多个时间，实际却只带 mtime；
 * okio 打开条目时按 flags 校验本地头 extra 会直接报 `bad zip: extended timestamp extra too short`，
 * 而其他解压器（Java ZipFile、unzip、Python zipfile）都能正常读。这里不改条目内容与偏移：
 * 把 flags 收紧到实际字节数能容纳的时间戳（0 长度的 0x5455 改成未知字段让解压库跳过），
 * 写到系统临时目录供解压库打开；原文件不动。不需要修时返回 null。
 */
internal fun repairZipExtrasToTemp(source: Path): Path? {
    val fs = FileSystem.SYSTEM
    val bytes = runCatching { fs.read(source) { readByteArray() } }.getOrNull() ?: return null
    if (!patchMalformedZipExtras(bytes)) return null
    val temp = FileSystem.SYSTEM_TEMPORARY_DIRECTORY /
        "orilumn-epub-${platformNowMs()}-${Random.nextLong().toULong().toString(16)}.zip"
    return runCatching {
        fs.write(temp) { write(bytes) }
        temp
    }.getOrNull()
}

/** 原地修本地头与中央目录里的畸形 0x5455；有改动返回 true。不增减字节，不移动任何条目偏移。 */
private fun patchMalformedZipExtras(bytes: ByteArray): Boolean {
    if (bytes.size < 22) return false
    var eocd = -1
    val minEocd = maxOf(0, bytes.size - 22 - 0xFFFF)
    for (i in bytes.size - 22 downTo minEocd) {
        if (bytes.intLe(i) == 0x06054b50) {
            eocd = i
            break
        }
    }
    if (eocd < 0) return false
    val total = bytes.shortLe(eocd + 10)
    val cdSize = bytes.intLe(eocd + 12)
    val cdOffset = bytes.intLe(eocd + 16)
    if (cdOffset < 0 || cdSize < 0 || cdOffset.toLong() + cdSize > bytes.size) return false

    var changed = false
    var pos = cdOffset
    for (i in 0 until total) {
        if (pos + 46 > bytes.size || bytes.intLe(pos) != 0x02014b50) break
        val nameLen = bytes.shortLe(pos + 28)
        val extraLen = bytes.shortLe(pos + 30)
        val commentLen = bytes.shortLe(pos + 32)
        val localOffset = bytes.intLe(pos + 42)
        val extraStart = pos + 46 + nameLen
        if (extraStart + extraLen > bytes.size) break
        if (patchExtraBlock(bytes, extraStart, extraLen)) changed = true
        if (localOffset >= 0 && localOffset + 30 <= bytes.size && bytes.intLe(localOffset) == 0x04034b50) {
            val localNameLen = bytes.shortLe(localOffset + 26)
            val localExtraLen = bytes.shortLe(localOffset + 28)
            val localExtraStart = localOffset + 30 + localNameLen
            if (localExtraStart + localExtraLen <= bytes.size &&
                patchExtraBlock(bytes, localExtraStart, localExtraLen)
            ) {
                changed = true
            }
        }
        pos += 46 + nameLen + extraLen + commentLen
    }
    return changed
}

private fun patchExtraBlock(bytes: ByteArray, start: Int, length: Int): Boolean {
    var q = start
    val end = start + length
    var changed = false
    while (q + 4 <= end) {
        val id = bytes.shortLe(q)
        val size = bytes.shortLe(q + 2)
        val dataStart = q + 4
        if (dataStart + size > end) break
        if (id == 0x5455) {
            if (size == 0) {
                // 连 flags 字节都没有：冒充未知字段，让解压库按长度跳过。
                bytes.putShortLe(q, 0xFFFF)
                changed = true
            } else {
                val flags = bytes[dataStart].toInt() and 0xFF
                var used = 1
                var kept = 0
                for (bit in intArrayOf(0x01, 0x02, 0x04)) {
                    if (flags and bit != 0 && used + 4 <= size) {
                        kept = kept or bit
                        used += 4
                    }
                }
                val rewritten = (flags and 0xF8) or kept
                if (rewritten != flags) {
                    bytes[dataStart] = rewritten.toByte()
                    changed = true
                }
            }
        }
        q = dataStart + size
    }
    return changed
}

private fun ByteArray.shortLe(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

private fun ByteArray.intLe(offset: Int): Int =
    shortLe(offset) or (shortLe(offset + 2) shl 16)

private fun ByteArray.putShortLe(offset: Int, value: Int) {
    this[offset] = (value and 0xFF).toByte()
    this[offset + 1] = ((value ushr 8) and 0xFF).toByte()
}
