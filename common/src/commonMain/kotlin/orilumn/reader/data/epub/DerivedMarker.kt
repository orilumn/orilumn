package orilumn.reader.data.epub

import orilumn.reader.data.revision.TextRevision

/**
 * 派生版（烘焙修订后导出）的标记与修订集哈希（方案 §3）。
 *
 * 修订集哈希只取修订内容本身（按 uuid 排序），不含 zip 时间戳/打包参数，
 * 同一修订集重复导出得到同一哈希，派生身份幂等。
 */

/** FNV-1a 64，输出 16 位小写十六进制。 */
fun fnv1a64Hex(bytes: ByteArray): String {
    var h = 0xcbf29ce484222325uL
    for (b in bytes) {
        h = (h xor (b.toULong() and 0xFFuL)) * 0x100000001b3uL
    }
    return h.toString(16).padStart(16, '0')
}

fun fnv1a64Hex(text: String): String = fnv1a64Hex(text.encodeToByteArray())

/** 修订集哈希：按 uuid（缺失时按 id）排序后逐条混入关键字段。 */
fun revisionSetHash(revisions: List<TextRevision>): String {
    val sorted = revisions.sortedWith(
        compareBy<TextRevision> { it.uuid ?: "" }.thenBy { it.id }
            .thenBy { it.chapter }.thenBy { it.charStart }.thenBy { it.charEnd },
    )
    var h = 0xcbf29ce484222325uL
    fun mixByte(b: Int) {
        h = (h xor (b.toULong() and 0xFFuL)) * 0x100000001b3uL
    }
    fun mixLong(v: Long) {
        var x = v
        repeat(8) { mixByte((x and 0xFF).toInt()); x = x ushr 8 }
    }
    fun mixText(s: String) {
        for (c in s) { mixByte(c.code and 0xFF); mixByte((c.code ushr 8) and 0xFF) }
        mixByte(0xFF) // 分隔，避免 ["ab","c"] 与 ["a","bc"] 撞哈希
    }
    mixLong(sorted.size.toLong())
    for (r in sorted) {
        mixLong(r.chapter.toLong()); mixLong(r.charStart.toLong()); mixLong(r.charEnd.toLong())
        mixText(r.originalText); mixText(r.text); mixText(r.editedText)
        mixText(r.styles.toString()); mixText(r.editedStyles.toString())
        mixLong(r.delta.toLong()); mixLong(r.groupId); mixLong(r.updatedAt)
        mixText(r.uuid ?: "")
    }
    return h.toString(16).padStart(16, '0')
}

/** 逐章指纹：CRC32（zip 中央目录层）+ 归一化正文哈希（文本层）。 */
data class ChapterFingerprint(val crc32Hex: String, val textHash: String)

fun crc32Hex(bytes: ByteArray): String {
    var crc = -1
    for (b in bytes) {
        crc = crc xor (b.toInt() and 0xFF)
        repeat(8) { crc = if (crc and 1 != 0) 0xEDB88320.toInt() xor (crc ushr 1) else crc ushr 1 }
    }
    return (crc.toLong() and 0xFFFF_FFFFL).toString(16).padStart(8, '0')
}

/** 归一化正文哈希：折叠空白后 FNV-1a（格式重排不影响，文字改动即变）。 */
fun normalizedTextHash(plainText: String): String {
    val normalized = plainText.trim().replace(Regex("\\s+"), " ")
    return fnv1a64Hex(normalized)
}

fun chapterFingerprint(bytes: ByteArray, plainText: String): ChapterFingerprint =
    ChapterFingerprint(crc32Hex(bytes), normalizedTextHash(plainText))

/** epoch 毫秒 → ISO 8601（UTC，`YYYY-MM-DDTHH:MM:SSZ`）。commonMain 无 java.time，手算。 */
fun iso8601Utc(millis: Long): String {
    val days = Math.floorDiv(millis, 86_400_000L)
    val rem = Math.floorMod(millis, 86_400_000L)
    val (y, m, d) = civilFromDays(days)
    val hh = rem / 3_600_000L
    val mm = (rem % 3_600_000L) / 60_000L
    val ss = (rem % 60_000L) / 1000L
    return "%04d-%02d-%02dT%02d:%02d:%02dZ".format(y, m, d, hh, mm, ss)
}

private fun civilFromDays(z0: Long): Triple<Long, Long, Long> {
    val z = z0 + 719_468L
    val era = Math.floorDiv(z, 146_097L)
    val doe = z - era * 146_097L
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val y = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = doy - (153 * mp + 2) / 5 + 1
    val m = if (mp < 10) mp + 3 else mp - 9
    return Triple(if (m <= 2) y + 1 else y, m, d)
}

/** 库内一本书的谱系快照（判重用；uid 口径见方案 §3.3：原书看 sourceUid，派生看 derivedFromUid）。 */
data class BookLineage(
    val id: Long,
    val sourceUid: String?,
    val derivedFromUid: String?,
    val revisionSetHash: String?,
)

enum class ImportDecision {
    /** 全新导入。 */
    New,
    /** 派生版：同 uid + 同父哈希 + 同修订集哈希，更新同一派生记录。 */
    UpdateDerived,
    /** 派生版：同 uid 但修订集变化，新建派生记录。 */
    NewDerived,
    /** 原书 uid 命中：走新旧版比较（正文一致性比对在调用方做）。 */
    UidMatch,
    /** 无 uid：书名+作者命中，走新旧版比较。 */
    TitleAuthorMatch,
}

/**
 * 判重优先级（方案 §5.2）：派生标记 > uid > 书名+作者。
 * 纯逻辑，不读文件；正文一致性比对由调用方在 UidMatch/TitleAuthorMatch 后另行执行。
 */
fun classifyImport(
    fingerprint: EpubFingerprint,
    existing: List<BookLineage>,
    titleAuthorMatch: BookLineage? = null,
): ImportDecision {
    if (!fingerprint.derivedFromUid.isNullOrBlank() || !fingerprint.revisionSetHash.isNullOrBlank()) {
        val uid = fingerprint.derivedFromUid
        val sameUid = existing.filter { it.derivedFromUid == uid || it.sourceUid == uid }
        val sameSet = sameUid.firstOrNull { it.revisionSetHash == fingerprint.revisionSetHash }
        return if (sameSet != null) ImportDecision.UpdateDerived else ImportDecision.NewDerived
    }
    if (!fingerprint.uid.isNullOrBlank() &&
        existing.any { it.sourceUid == fingerprint.uid }
    ) {
        return ImportDecision.UidMatch
    }
    return if (titleAuthorMatch != null) ImportDecision.TitleAuthorMatch else ImportDecision.New
}
