package orilumn.reader.data.annotation

import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.epub.CALIBRE_BOOKMARKS_ENTRY
import orilumn.reader.data.epub.CalibreBookmarks
import orilumn.reader.data.epub.CalibreHighlight
import orilumn.reader.data.epub.EpubResourceReader
import orilumn.reader.data.epub.ParsedAnnotationAttachment
import orilumn.reader.data.epub.ParsedAnnotationEntry
import orilumn.reader.data.epub.ParsedAnnotationTombstone
import orilumn.reader.data.epub.parseCalibreBookmarks
import orilumn.reader.data.epub.parseCalibreCollection
import orilumn.reader.engine.css.WhiteSpace
import orilumn.reader.engine.css.WhiteSpaceNormalize
import orilumn.reader.io.Logger

private const val LOG_TAG = "Orilumn.Calibre"

/**
 * Calibre 批注导入编排（可行性分析 §5 P4-4 / P4-5）：两条文件入口——开书读书内
 * `META-INF/calibre_bookmarks.txt`（[importCalibreAnnotations]），或用户选一个
 * 离线集合文件（[importCalibreCollection]，§2.5）——外加内容服务器拉取
 * （[CalibreSync] 的 pull，§2.5 接口），都汇到同一条对账核心：
 * 逐条定位 → 与自有附件同一套合并规则对账本地笔记 → 写库。**只读互通**：
 * 绝不回写 Calibre 文件；导入的笔记就是普通本地笔记（可看、可改、可删），
 * 删除留墓碑、随自有附件继续向外传播。
 *
 * 定位委托 [CalibreChapterSource]（宿主/引擎侧提供）：CFI 换算是排版层的事
 * （双基准走树 + 摘录校验，见引擎的解析器），本层只做摘录兜底——摘录按投影同一把
 * 空白归一化尺归一后**唯一精确命中**才采用；多处命中没有上下文证据，不猜
 * （宁可不定位也不错位，弃掉那条）。定位不出的记录整条放弃，不拖累其余记录。
 *
 * 幂等（不记「已导入」指纹）：uuid 已在本地库且不比本地新的记录直接跳过定位
 * （省引擎功）；写不写库全由 [mergeAnnotationAttachment] 仲裁（新者整条胜出、
 * 墓碑删本地、本地墓碑防复活）。每次开书都重跑对账，但没变化的记录全是空转。
 * 指纹槽留给自有附件：两种附件并存的书里互不顶掉（否则每次开书两边都重新对账）。
 *
 * 失败策略与 [importAnnotationsFromAttachment] 相同——绝不阻塞开书：没有附件、
 * 解析失败、定位失败都只放弃本次对账或那条记录（返回 0），书照常打开。
 *
 * 属于数据层：只碰库与字节，不碰排版、不碰 UI。
 */

/** Calibre 导入的章内容来源：定位是引擎的事，本层只出接口。 */
interface CalibreChapterSource {
    /**
     * 在提示章（Calibre `spine_index`）里解析一条高亮 → 章内**原书空间**区间 `[first, last]`；
     * 解析不出回 null（调用方退摘录兜底）。
     */
    suspend fun resolveHighlight(chapter: Int, startCfi: String?, endCfi: String?, text: String?): IntRange?

    /** 提示章的整章文本投影（无批注标记口径 = 原书空间，与摘录归一化同尺）；章不可用回 null。 */
    suspend fun projectionText(chapter: Int): String?
}

/**
 * 导入书内 Calibre 批注到本地库。返回落库条数（插入 + 更新 + 删除）；
 * 0 = 没有附件、解析失败或无事务可做。
 */
suspend fun importCalibreAnnotations(
    db: LibraryDb,
    bookId: Long,
    reader: EpubResourceReader,
    source: CalibreChapterSource,
): Int {
    val bytes = reader.readBytes(CALIBRE_BOOKMARKS_ENTRY) ?: return 0
    val bookmarks = parseCalibreBookmarks(bytes) ?: return 0
    return importCalibreBookmarks(db, bookId, bookmarks, source)
}

/**
 * 导入 Calibre 离线集合文件（可行性分析 §2.5、§5 P4-5）到本地库。返回落库条数；
 * 0 = 解析失败（不是本格式 / 多本书）或无事务可做。与书内附件同一套合并规则；
 * 集合里的 `book_id`/`format` 只用于读入侧校验（单本书、格式过滤），与本地库无关。
 */
suspend fun importCalibreCollection(
    db: LibraryDb,
    bookId: Long,
    bytes: ByteArray,
    source: CalibreChapterSource,
): Int {
    val parsed = parseCalibreCollection(bytes) ?: return 0
    if (parsed.skippedForeignFormat > 0) {
        Logger.w(LOG_TAG, "collection: skipped ${parsed.skippedForeignFormat} record(s) of other formats")
    }
    return importCalibreBookmarks(db, bookId, parsed.bookmarks, source)
}

/**
 * 对账核心：已解析的 Calibre 笔记 → 逐条定位 → 与自有附件同一套合并规则 → 写库。
 * 书内附件、集合文件与内容服务器（[CalibreSync] 的拉取）几条入口共用；幂等与失败策略见文件头。
 */
internal suspend fun importCalibreBookmarks(
    db: LibraryDb,
    bookId: Long,
    bookmarks: CalibreBookmarks,
    source: CalibreChapterSource,
): Int {
    if (bookmarks.entries.isEmpty() && bookmarks.tombstones.isEmpty()) return 0

    val local = db.annotationsForBook(bookId)
    val localByUuid = HashMap<String, Annotation>(local.size)
    for (a in local) {
        val u = a.uuid ?: continue
        localByUuid.putIfAbsent(u, a)
    }

    val entries = ArrayList<ParsedAnnotationEntry>()
    for (h in bookmarks.entries) {
        // 预过滤：uuid 已在库且不比本地新 → 已落过账，连定位都省（合并侧反正也是空转）。
        val loc = h.uuid?.let { localByUuid[it] }
        if (loc != null && loc.updatedAt >= h.timestampMs) continue
        val range = source.resolveHighlight(h.spineIndex, h.startCfi, h.endCfi, h.text)
            ?: locateByQuote(source, h)
            ?: continue // 定位不出：弃掉那条（宁可不定位也不错位）
        entries += ParsedAnnotationEntry(
            uuid = h.uuid,
            chapter = h.spineIndex,
            // Calibre 记录不带 href；进章核对的章节配对只用自有附件条目，空串无碍。
            chapterHref = "",
            charStart = range.first,
            charEnd = range.last + 1,
            // 指纹留空：进章核对只认自有附件条目，导入行是普通本地笔记。
            chapterFingerprint = "",
            fileFingerprint = "",
            kind = h.kind,
            color = h.color,
            lineStyle = h.lineStyle,
            quote = normalizedQuote(h.text),
            prefix = null,
            suffix = null,
            note = h.note,
            createdAt = h.timestampMs,
            updatedAt = h.timestampMs,
        )
    }

    val tombstones = bookmarks.tombstones.map { ParsedAnnotationTombstone(uuid = it.uuid, deletedAt = it.deletedAtMs) }
    val attachment = ParsedAnnotationAttachment(
        // 这不是自有附件格式；version 只在自有附件解析侧做版本校验，合并不看它。
        version = 0,
        bookUid = "",
        bookTitle = "",
        bookAuthor = null,
        spineCount = 0,
        entries = entries,
        tombstones = tombstones,
    )
    val plan = mergeAnnotationAttachment(local, attachment, bookId, db.deletedAnnotationsForBook(bookId))
    if (plan.inserts.isEmpty() && plan.updates.isEmpty() && plan.deletes.isEmpty()) return 0
    // 不记「已导入」指纹：幂等由逐条 uuid+时间对账承担（见预过滤与合并规则）。
    db.applyAnnotationImport(bookId, plan, attachmentFingerprint = null)
    return plan.inserts.size + plan.updates.size + plan.deletes.size
}

/**
 * 摘录兜底（可行性分析 §3.2）：CFI 解析失败 → 摘录按投影同一把空白归一化尺归一
 * （[WhiteSpaceNormalize]，与导出侧摘录同尺），**唯一精确命中**才采用。
 * 零命中 / 多命中都放弃：Calibre 不带前后文，多处命中没有消歧证据，不猜。
 */
private suspend fun locateByQuote(source: CalibreChapterSource, h: CalibreHighlight): IntRange? {
    val quote = normalizedQuote(h.text) ?: return null
    val projection = source.projectionText(h.spineIndex) ?: return null
    val first = projection.indexOf(quote)
    if (first < 0) return null
    if (projection.indexOf(quote, first + 1) >= 0) return null
    return first until first + quote.length
}

/** 摘录入库口径：与投影同一把空白归一化尺（后续重定位 / 清单显示与自有附件摘录同尺）；空回 null。 */
private fun normalizedQuote(text: String?): String? {
    if (text.isNullOrBlank()) return null
    return WhiteSpaceNormalize.normalizeNode(text, WhiteSpace.NORMAL).trim().ifBlank { null }
}