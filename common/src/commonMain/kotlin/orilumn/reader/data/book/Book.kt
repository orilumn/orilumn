package orilumn.reader.data.book

/**
 * A book on the shelf.
 *
 * S33 从 `app` 迁入 common（去 Room 注解；SQLDelight 生成代码与本模型同字段映射，
 * 见 [orilumn.reader.data.db.LibraryDb]）。
 *
 * Metadata + local book file location — `filePath` 是 EPUB 私有库副本的绝对路径
 * （SAF 选择后拷贝入私有目录；桌面为 `~/.orilumn/books/` 副本）。
 */
data class Book(
    val id: Long = 0,
    val title: String,
    val author: String? = null,
    val filePath: String,
    val addedAt: Long = 0L,
    /** Local private path of the cover image (extracted and cached from the EPUB on import); null when there is no cover. */
    val coverPath: String? = null,
    /** 谱系（判重/展示用）：原书出版标识。 */
    val sourceUid: String? = null,
    /** 谱系：派生自的原书 uid（非派生书为 null）。 */
    val derivedFromUid: String? = null,
    /** 谱系：派生书的独立导出身份 UUID（非派生书为 null）。 */
    val derivedEditionId: String? = null,
    /** 谱系：派生自的库内记录 id（可空，仅展示/回溯）。 */
    val derivedFromBookId: Long? = null,
    /** Timestamp of the most recent open-to-read (ms); used for sorting "most recently read first". */
    val readTime: Long? = null,
) {
    /** 派生版（烘焙修订后导出）：独立成书，不与同名原书互相覆盖。 */
    val isDerived: Boolean get() = orilumn.reader.data.epub.isDerivedEdition(derivedFromUid, derivedEditionId)

    fun toImportBookKey(): orilumn.reader.data.epub.ImportBookKey =
        orilumn.reader.data.epub.ImportBookKey(
            title = title,
            author = author,
            uid = sourceUid,
            derivedFromUid = derivedFromUid,
            derivedEditionId = derivedEditionId,
        )

    /**
     * Whether another book counts as "the same book": both title (case-insensitive) and author match.
     * A null author is treated as an empty string for comparison, avoiding misjudging "same title different
     * author" or "missing author".
     */
    fun sameBookAs(otherTitle: String, otherAuthor: String?): Boolean =
        title.equals(otherTitle, ignoreCase = true) &&
            (author ?: "").equals(otherAuthor ?: "", ignoreCase = true)
}
