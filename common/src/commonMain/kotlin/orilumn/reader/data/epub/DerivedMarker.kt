package orilumn.reader.data.epub

import kotlin.random.Random

/**
 * 派生版（烘焙修订后导出）的标记与独立身份（方案 §3）。
 *
 * 每次烘焙导出生成一个随机 UUID 作为派生版身份；导入只认这个身份：
 * 同一份导出文件重导 → 合并更新同一条记录；不同次导出 → 各自独立成书。
 */

/** 每次烘焙导出生成一个新的随机 UUID v4（commonMain 无 java.util.UUID，手工拼装）。 */
fun newDerivedEditionId(): String {
    val bytes = Random.nextBytes(16)
    bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x40).toByte()
    bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
    val hex = "0123456789abcdef"
    return buildString(36) {
        for (i in bytes.indices) {
            if (i == 4 || i == 6 || i == 8 || i == 10) append('-')
            val v = bytes[i].toInt() and 0xFF
            append(hex[v shr 4]).append(hex[v and 0x0F])
        }
    }
}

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

/** 是否带派生标记的书（烘焙修订后导出）；非派生书两项都为空。 */
fun isDerivedEdition(
    derivedFromUid: String?,
    derivedEditionId: String?,
): Boolean = !derivedFromUid.isNullOrBlank() || !derivedEditionId.isNullOrBlank()

/** 库内一本书的谱系快照（判重用；派生身份存数据库历史列 revisionSetHash，值为 edition-id UUID）。 */
data class BookLineage(
    val id: Long,
    val sourceUid: String?,
    val derivedFromUid: String?,
    val derivedEditionId: String?,
) {
    val isDerived: Boolean get() = isDerivedEdition(derivedFromUid, derivedEditionId)
}

/** 导入查重用的书身份快照：派生版只比独立身份，原书才比 uid / 书名作者。 */
data class ImportBookKey(
    val title: String,
    val author: String?,
    val uid: String? = null,
    val derivedFromUid: String? = null,
    val derivedEditionId: String? = null,
) {
    val isDerived: Boolean get() = isDerivedEdition(derivedFromUid, derivedEditionId)

    /** 是否与另一份身份指向同一本：派生版只比导出 UUID；原书有 uid 比 uid，无 uid 才回退书名+作者。 */
    fun isSameAs(existing: ImportBookKey): Boolean {
        if (isDerived || existing.isDerived) {
            if (!isDerived || !existing.isDerived) return false
            val id = derivedEditionId?.takeIf { it.isNotBlank() } ?: return false
            return id == existing.derivedEditionId
        }
        val mine = uid?.takeIf { it.isNotBlank() }
        val theirs = existing.uid?.takeIf { it.isNotBlank() }
        if (mine != null && theirs != null) return mine == theirs
        return title.equals(existing.title, ignoreCase = true) &&
            (author ?: "").equals(existing.author ?: "", ignoreCase = true)
    }
}

val EpubFingerprint.importKey: ImportBookKey
    get() = ImportBookKey(
        title = title,
        author = author,
        uid = uid,
        derivedFromUid = derivedFromUid,
        derivedEditionId = derivedEditionId,
    )

/** 新建/更新派生记录时，找同 uid 的原书记录 id（若存在）；非派生书恒为 null。 */
fun derivedFromBookIdFor(
    fingerprint: EpubFingerprint,
    selfId: Long,
    books: List<BookLineage>,
): Long? {
    if (!fingerprint.isDerived) return null
    val uid = fingerprint.derivedFromUid?.takeIf { it.isNotBlank() }
        ?: fingerprint.uid?.takeIf { it.isNotBlank() }
        ?: return null
    return books.firstOrNull { it.id != selfId && !it.isDerived && it.sourceUid == uid }?.id
}

/**
 * 新导入修订版（派生版）在书架上的书名（方案 §5.2）：
 * 书架已有同一本书的其他版本（原书或别的修订版）时，新书采用“原书名 Rn”；
 * n 取书架同名书（原书名或原书名 Rk）中的最大编号 +1，没有则从 R1 开始。
 * 原书始终用原书名；同一 edition-id 的记录不算其他版本，更新已有记录时调用方保留其原书名。
 */
fun importedBookTitle(fingerprint: EpubFingerprint, existing: List<ImportBookKey>): String {
    val base = fingerprint.title
    if (!fingerprint.isDerived) return base
    val sameEditionId = fingerprint.derivedEditionId?.takeIf { it.isNotBlank() }
    val others = existing.filterNot { key ->
        key.isDerived && sameEditionId != null && key.derivedEditionId == sameEditionId
    }
    if (others.none { isSameBookEdition(fingerprint, it) }) return base
    val maxN = others.mapNotNull { revisionIndex(base, it.title) }.maxOrNull() ?: 0
    return "$base R${maxN + 1}"
}

private fun isSameBookEdition(fingerprint: EpubFingerprint, existing: ImportBookKey): Boolean {
    val incomingRoot = nonBlankOrNull(fingerprint.derivedFromUid) ?: nonBlankOrNull(fingerprint.uid)
    val existingRoot = nonBlankOrNull(existing.derivedFromUid) ?: nonBlankOrNull(existing.uid)
    if (incomingRoot != null && existingRoot != null) return incomingRoot == existingRoot
    if (!(fingerprint.author ?: "").equals(existing.author ?: "", ignoreCase = true)) return false
    return revisionIndex(fingerprint.title, existing.title) != null
}

private fun nonBlankOrNull(value: String?): String? = value?.takeIf { it.isNotBlank() }

/** 与 [base] 同书名且带 R 编号时返回 n；正好是原书名返回 0；不是同名系列返回 null。 */
private fun revisionIndex(base: String, title: String): Int? {
    if (title.equals(base, ignoreCase = true)) return 0
    val prefix = "$base R"
    if (!title.startsWith(prefix, ignoreCase = true)) return null
    val number = title.substring(prefix.length)
    if (number.isEmpty() || !number.all { it in '0'..'9' }) return null
    return number.toIntOrNull()?.takeIf { it >= 1 }
}

enum class ImportDecision {
    /** 全新导入。 */
    New,
    /** 派生版：独立身份命中，更新同一派生记录。 */
    UpdateDerived,
    /** 派生版：独立身份未命中，新建派生记录。 */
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
    if (fingerprint.isDerived) {
        val id = fingerprint.derivedEditionId?.takeIf { it.isNotBlank() }
        val hit = id != null && existing.any { it.isDerived && it.derivedEditionId == id }
        return if (hit) ImportDecision.UpdateDerived else ImportDecision.NewDerived
    }
    val uid = fingerprint.uid?.takeIf { it.isNotBlank() }
    if (uid != null && existing.any { !it.isDerived && it.sourceUid == uid }) {
        return ImportDecision.UidMatch
    }
    val fallback = titleAuthorMatch?.takeIf { !it.isDerived }
    if (uid != null) {
        // 有 uid 时不再按书名+作者匹配另一份有 uid 的书；只有老库记录尚未回填 uid（空）才过渡回退。
        val existingUid = fallback?.sourceUid?.takeIf { it.isNotBlank() }
        return if (fallback != null && existingUid == null) ImportDecision.TitleAuthorMatch else ImportDecision.New
    }
    return if (fallback != null) ImportDecision.TitleAuthorMatch else ImportDecision.New
}
