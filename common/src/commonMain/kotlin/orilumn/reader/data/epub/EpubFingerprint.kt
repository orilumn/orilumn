package orilumn.reader.data.epub

/**
 * 导入前查重用的轻量指纹：书名/作者 + 内容版本时间。
 *
 * 按路径直接读 zip（不把整本 EPUB 读进内存），供平台壳对照书库副本判断新/旧。
 */
data class EpubFingerprint(
    val title: String,
    val author: String?,
    val versionAtMillis: Long?,
    /** OPF unique-identifier（出版标识）；缺失为 null。 */
    val uid: String? = null,
    /** 派生标记（烘焙导出写入），非派生书为 null。 */
    val derivedFromUid: String? = null,
    val derivedAtMillis: Long? = null,
    /** 烘焙导出的独立版本身份（每次导出随机 UUID）；非派生书为 null。 */
    val derivedEditionId: String? = null,
) {
    val isDerived: Boolean
        get() = isDerivedEdition(derivedFromUid, derivedEditionId)
}

/**
 * 读取一份 EPUB 的导入指纹；解析失败回 null。
 *
 * 只解析 OPF 元数据，不解析目录/封面：导入前要给几十本书逐个比对，整本解析太慢。
 */
fun readEpubFingerprint(path: String): EpubFingerprint? = runCatching {
    ZipEpubResourceReader(path).use(::readEpubFingerprint)
}.getOrNull()

fun readEpubFingerprint(reader: EpubResourceReader): EpubFingerprint {
    val meta = EpubParser().parseMetadataOnly(reader)
    return EpubFingerprint(
        title = meta.title ?: "未知书名",
        author = meta.author,
        versionAtMillis = meta.versionAtMillis,
        uid = meta.uid,
        derivedFromUid = meta.derivedFromUid,
        derivedAtMillis = meta.derivedAtMillis,
        derivedEditionId = meta.derivedEditionId,
    )
}

private val ISO_8601 = Regex(
    """^\s*(\d{4})-(\d{2})-(\d{2})""" +
        """(?:[Tt ](\d{2}):(\d{2})(?::(\d{2})(?:\.(\d{1,9}))?)?)?""" +
        """(?:([Zz])|([+-])(\d{2}):?(\d{2}))?\s*$""",
)

/**
 * 解析 EPUB 常见的 ISO-8601 时间（如 `2024-05-01T12:30:00Z`、带时区偏移或缺时间部分）。
 * 只用于版本比较；无法解析回 null。commonMain 没有 java.time，按民用历法手算 epoch。
 */
internal fun parseIso8601Millis(raw: String): Long? {
    val m = ISO_8601.matchEntire(raw) ?: return null
    val year = m.groupValues[1].toIntOrNull() ?: return null
    val month = m.groupValues[2].toIntOrNull() ?: return null
    val day = m.groupValues[3].toIntOrNull() ?: return null
    if (month !in 1..12 || day !in 1..31) return null
    val hour = m.groupValues[4].ifEmpty { "0" }.toIntOrNull() ?: return null
    val minute = m.groupValues[5].ifEmpty { "0" }.toIntOrNull() ?: return null
    val second = m.groupValues[6].ifEmpty { "0" }.toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59 || second !in 0..60) return null
    val fraction = m.groupValues[7]
    val millis = if (fraction.isEmpty()) 0 else fraction.take(3).padEnd(3, '0').toIntOrNull() ?: 0

    var epochMillis = daysFromCivil(year, month, day) * 86_400_000L +
        hour * 3_600_000L + minute * 60_000L + second * 1000L + millis
    // 没有时区按 UTC 处理；有偏移则换算到 UTC。
    if (m.groupValues[9].isNotEmpty()) {
        val offsetHours = m.groupValues[10].toIntOrNull() ?: 0
        val offsetMinutes = m.groupValues[11].toIntOrNull() ?: 0
        val offset = (offsetHours * 60 + offsetMinutes) * 60_000L
        epochMillis -= if (m.groupValues[9] == "-") -offset else offset
    }
    return epochMillis
}

/** 公历日期 → 1970-01-01 起的天数（Howard Hinnant 的 civil_from_days 逆运算，KMP 可用）。 */
private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yearOfEra = y - era * 400
    val monthPrime = (month + 9) % 12
    val dayOfYear = (153 * monthPrime + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era * 146_097L + dayOfEra - 719_468L
}
