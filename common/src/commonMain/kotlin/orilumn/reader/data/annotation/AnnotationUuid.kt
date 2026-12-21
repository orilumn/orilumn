package orilumn.reader.data.annotation

import kotlin.random.Random

/**
 * 批注 uuid（schema v23，迁移 22.sqm）：笔记的跨端身份，导出附件写入与读回合并对账都用它。
 *
 * 两个来源：
 * - 新建批注：[newAnnotationUuid]——随机 UUID v4（`kotlin.random` 拼装，无平台依赖）；
 * - 存量行：[deriveAnnotationUuid]——设备本地确定性派生（行字段拼接、FNV-1a 64 哈希两次，
 *   排成 UUID v4 形状）。同输入永远同输出，重复迁移稳定；派生只用本地字段，同一条老笔记
 *   在两台终端派生出不同 uuid——这是存量数据的天花板（接受，见可行性分析 §0.1 第 7 条），
 *   功能上线后新建的笔记有真 uuid，跨端匹配是准的。
 *
 * `id` 参与派生：同毫秒、同区间的两条笔记也能保证库内不同值。
 */

private const val HEX = "0123456789abcdef"
private const val FNV_OFFSET = -3750763034362895579L // 14695981039346656037
private const val FNV_PRIME = 1099511628211L

/** 随机 UUID v4：版本位固定 4、变体位固定 10xx（与 java.util.UUID 同规范，common 里手工拼装）。 */
fun newAnnotationUuid(): String {
    val bytes = Random.nextBytes(16)
    bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x40).toByte()
    bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
    val sb = StringBuilder(36)
    for (i in bytes.indices) {
        if (i == 4 || i == 6 || i == 8 || i == 10) sb.append('-')
        val v = bytes[i].toInt() and 0xFF
        sb.append(HEX[v shr 4]).append(HEX[v and 0x0F])
    }
    return sb.toString()
}

/** 存量行字段确定性派生 uuid（迁移回填用）：FNV-1a 64 哈希两次（第二次加盐），拼成 32 位十六进制再排形。 */
internal fun deriveAnnotationUuid(
    id: Long,
    bookId: Long,
    chapter: Int,
    charStart: Int,
    charEnd: Int,
    createdAt: Long,
): String {
    val seed = "$bookId/$chapter/$charStart/$charEnd/$createdAt/$id"
    return shapeUuidV4(fnv1a64(seed), fnv1a64("$seed|v1"))
}

/** 32 位十六进制排成 UUID v4 形状：版本位（第 12 位）固定 4，变体位（第 16 位）固定 8/9/a/b。 */
private fun shapeUuidV4(h1: Long, h2: Long): String {
    val hex = h1.toULong().toString(16).padStart(16, '0') +
        h2.toULong().toString(16).padStart(16, '0')
    // 变体位 = h2 的高 4 位强制 10xx（即 hex 第 16 位的值，直接从位算，不走字符解析）。
    val variant = HEX[((((h2 ushr 60) and 0x0F) and 0x03) or 0x08).toInt()]
    val sb = StringBuilder(36)
    for (i in 0 until 32) {
        if (i == 8 || i == 13 || i == 18 || i == 23) sb.append('-')
        sb.append(if (i == 12) '4' else if (i == 16) variant else hex[i])
    }
    return sb.toString()
}

/** FNV-1a 64。种子是纯 ASCII（数字与分隔符拼接），按字符哈希即按字节哈希。 */
private fun fnv1a64(s: String): Long {
    var h = FNV_OFFSET
    for (c in s) {
        h = (h xor c.code.toLong()) * FNV_PRIME
    }
    return h
}