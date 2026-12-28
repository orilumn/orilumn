package orilumn.reader.data.annotation

import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.epub.EpubResourceReader
import orilumn.reader.data.epub.ParsedAnnotationAttachment
import orilumn.reader.data.epub.ParsedAnnotationEntry
import orilumn.reader.data.epub.attachmentIdentity
import orilumn.reader.data.epub.contentFingerprint
import orilumn.reader.data.epub.parseAnnotationAttachment
import orilumn.reader.data.epub.readAnnotationAttachmentBytes
import orilumn.reader.data.settings.BookSettingsStore
import orilumn.reader.data.settings.mergeImportedBookSettings

/**
 * 笔记读回编排（可行性分析 §5 P2）：开书时查书内附件 → 指纹校验（没变就跳过）→
 * 解析 → 与本地笔记、书签、修订、设置合并对账 → 写库 → 记「已导入」。
 *
 * 合并阶段不做章投影、不计算章指纹：笔记/书签/修订按 uuid 与时间合并，书签也不再按
 * 章指纹整章跳过；位置核对推迟到读到该章时（见 [verifyChapterAnnotationPositions]）。
 *
 * 失败策略——绝不阻塞开书：没有附件、解析拒读直接回 null；写库失败等异常由**调用方**
 * runCatching 兜住、按放弃本次对账处理，书照常打开——本函数自身不吞异常，新增调用方
 * 必须同样包裹（审查 §7.2-3）。「已导入」指纹只在写库成功后才记：失败的对账下次开书重试
 * （解析是确定性的，失败 = 内容坏，重试成本只是读一个小条目）。
 *
 * 坐标口径：附件坐标是导出产物自身文本坐标；读回时对端的书就是产物本身，
 * 产物坐标即其原书空间（§0.1 第 6 条），直接落库，不做换算。
 * 产物被外部工具改过时的定位按摘录在进章时核对（[verifyChapterAnnotationPositions]）。
 *
 * 返回解析出的附件（宿主缓存其条目，进章时逐章核对）；null = 没有附件或解析拒读。
 * 指纹一致时跳过合并，但仍返回附件——书文本可能被外部改过，核对仍要用条目。
 *
 * 属于数据层：只碰库与字节，不碰排版、不碰 UI。
 */
suspend fun importAnnotationsFromAttachment(
    db: LibraryDb,
    bookId: Long,
    reader: EpubResourceReader,
    /** 本书私有设置存储；null = 不导入设置。 */
    bookSettingsStore: BookSettingsStore? = null,
): ParsedAnnotationAttachment? {
    val bytes = readAnnotationAttachmentBytes(reader) ?: return null
    val attachment = parseAnnotationAttachment(bytes) ?: return null
    val identity = attachmentIdentity(bytes)
    // 同一份附件不重复比对（§3.4：首次导入后在书里记一笔）。
    if (db.importedAnnotationFingerprint(bookId) != identity) {
        val annotationPlan = mergeAnnotationAttachment(
            db.annotationsForBook(bookId),
            attachment,
            bookId,
            // 本地墓碑防复活：附件条目更新才插回（用户删过的不被旧条目原样插回）。
            db.deletedAnnotationsForBook(bookId),
        )
        db.applyAnnotationImport(bookId, annotationPlan, attachmentFingerprint = null)

        val bookmarkPlan = mergeBookmarkAttachment(
            db.bookmarksForBook(bookId),
            attachment.bookmarks,
            bookId,
            db.deletedBookmarksForBook(bookId),
            attachment.bookmarkTombstones,
        )
        db.applyBookmarkImport(bookId, bookmarkPlan)

        val revisionPlan = mergeRevisionAttachment(
            db.textRevisionsForBook(bookId),
            attachment.revisions,
            bookId,
            db.deletedRevisionsForBook(bookId),
            attachment.revisionTombstones,
        )
        db.applyRevisionImport(bookId, revisionPlan)

        val incomingSettings = attachment.settings
        if (incomingSettings != null && !incomingSettings.isEmpty && bookSettingsStore != null) {
            val local = bookSettingsStore.load(bookId)
            bookSettingsStore.save(bookId, mergeImportedBookSettings(local, incomingSettings))
        }

        // 四类全部应用成功后才记指纹：中途失败不记，下次开书重试（合并按时间幂等）。
        db.recordImportedAttachment(bookId, identity)
    }
    return attachment
}

/** 摘录最多保存的可见字符数（创建/回填加载时 `take(200)`）。 */
private const val QUOTE_MAX_CHARS = 200

/**
 * 进章核对（可行性分析 §3.2.1）：读到该章、章文本已就绪时，核对导入笔记的区间与本章文本是否还对得上。
 *
 * 判据顺序：
 * 1. 本地行 `updatedAt` 晚于附件条目 → 本地更新过，整条跳过核对。
 * 2. 旧附件带章指纹且与当前章文本指纹一致 → 偏移直接命中，不动；清掉旧的「位置待确认」。
 * 3. 摘录为空/全空白 → 没有内容证据，不做任何修改（不移动也不标待确认）。
 * 4. 按摘录的存储口径（去掉接缝空白后比较；摘录 200 字时允许是区间前缀）核对当前区间：
 *    一致 → 直接确认；不一致 → 在可见章文本上按 [relocateAnnotation] 重定位
 *    （旧附件的前后文仍作消歧，新附件多处命中取离原偏移最近），命中映射回原书坐标；
 *    定位成功且与库里不同 → 只动区间写回（不刷 updatedAt，重定位不是用户编辑）；
 *    找不到/置信不足 → 保留旧锚点、标上「位置待确认」，不擅自移动、不删除。
 *
 * [seamSpaceOffsets] 是宿主从引擎读取的本章接缝空白字位（与 [chapterText] 同尺，升序），
 * 摘录生成时这些位被剔除，所以核对与查找都在剔除后的可见文本上做，再映射回原书坐标。
 *
 * 只核对附件里有跨端身份（uuid）的条目：库里按 uuid 找行，本地已删的不复活；
 * 无 uuid 的条目不核对（本端导出必带 uuid，缺身份是外造附件的罕见情形）。
 *
 * 返回 true = 库里有**区间**被移动（调用方须作废缓存快照、重读）；只动标记不算
 * （装饰与命中只认区间；清单每次打开都重读库，标记不会滞留）。没动或本章不核对回 false。
 *
 * 属于数据层：只碰库与字符串/偏移表，不碰排版、不碰 UI。
 */
suspend fun verifyChapterAnnotationPositions(
    db: LibraryDb,
    bookId: Long,
    chapter: Int,
    chapterText: String,
    entries: List<ParsedAnnotationEntry>,
    seamSpaceOffsets: IntArray = IntArray(0),
): Boolean {
    val relevant = entries.filter { it.chapter == chapter && it.uuid != null }
    if (relevant.isEmpty()) return false
    val fingerprint = contentFingerprint(chapterText)
    val rows = db.annotationsForChapter(bookId, chapter)
    val plain = PlainChapterText.build(chapterText, seamSpaceOffsets)
    var changed = false
    for (e in relevant) {
        val row = rows.firstOrNull { it.uuid == e.uuid } ?: continue
        // 本地在附件条目之后改过这条记录：以本地为准，避免旧附件把用户手动调整的区间搬回去。
        if (row.updatedAt > e.updatedAt) continue
        // 旧附件指纹快路径：章文本没变时直接命中，不额外算投影。
        if (e.chapterFingerprint.isNotEmpty() && e.chapterFingerprint == fingerprint) {
            if (row.positionUnverified) db.setPositionUnverified(row.id, false)
            continue
        }
        val quote = e.quote
        if (quote.isNullOrBlank()) continue
        if (plain.rangeMatchesQuote(row.charStart, row.charEnd, quote)) {
            if (row.positionUnverified) db.setPositionUnverified(row.id, false)
            continue
        }
        val located = relocateAnnotation(
            plain.text,
            quote,
            e.prefix,
            e.suffix,
            plain.plainOffsetOf(row.charStart),
            plain.plainOffsetOf(row.charEnd),
        )
        if (located is AnnotationRelocation.NeedsVerification) {
            // 位置待确认：保留旧锚点与内容，标上标记由清单提示；不擅自移动、不删除。
            if (!row.positionUnverified) db.setPositionUnverified(row.id, true)
            continue
        }
        val hit = located as AnnotationRelocation.Located
        val range = plain.originalRange(hit.charStart, hit.charEnd - hit.charStart)
        if (row.charStart != range.first || row.charEnd != range.last + 1) {
            db.relocateAnnotationRange(row.id, range.first, range.last + 1)
            changed = true
        }
        if (row.positionUnverified) db.setPositionUnverified(row.id, false)
    }
    return changed
}

/**
 * 章文本去掉接缝空白后的可见文本 + 可见偏移 ↔ 原书偏移映射。
 * 摘录是按 `plainTextOf` 口径（剔除接缝空白）生成的，核对与查找必须用这一把尺。
 */
private class PlainChapterText(
    val text: String,
    /** 可见下标 → 原书下标（长度 = text.length）。 */
    private val plainToOriginal: IntArray,
    /** 被剔除的原书字位（升序）。 */
    private val removed: IntArray,
    val rawLength: Int,
) {
    /** 原书偏移 → 可见偏移（落在被剔除位上时取其后一个可见位）。 */
    fun plainOffsetOf(originalOffset: Int): Int {
        val offset = originalOffset.coerceIn(0, rawLength)
        var lo = 0
        var hi = removed.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (removed[mid] < offset) lo = mid + 1 else hi = mid
        }
        return offset - lo
    }

    /** 原书区间 [charStart, charEnd) 按可见口径切出的文字。 */
    fun visibleInRange(charStart: Int, charEnd: Int): String {
        val s = charStart.coerceIn(0, rawLength)
        val e = charEnd.coerceIn(s, rawLength)
        val ps = plainOffsetOf(s)
        val pe = plainOffsetOf(e)
        return if (pe <= ps) "" else text.substring(ps, pe)
    }

    /** 当前区间按摘录存储口径是否与摘录一致（200 字摘录允许只是区间前缀）。 */
    fun rangeMatchesQuote(charStart: Int, charEnd: Int, quote: String): Boolean {
        val visible = visibleInRange(charStart, charEnd)
        return if (quote.length == QUOTE_MAX_CHARS) {
            visible.length >= quote.length && visible.startsWith(quote)
        } else {
            visible == quote
        }
    }

    /** 可见区间 [plainStart, plainStart+length) → 原书区间（闭区间）。 */
    fun originalRange(plainStart: Int, length: Int): IntRange {
        val end = plainStart + length - 1
        return plainToOriginal[plainStart]..plainToOriginal[end]
    }

    companion object {
        fun build(rawText: String, seamSpaceOffsets: IntArray): PlainChapterText {
            val rawLength = rawText.length
            val removed = seamSpaceOffsets
                .filter { it in 0 until rawLength }
                .distinct()
                .sorted()
                .toIntArray()
            if (removed.isEmpty()) {
                return PlainChapterText(rawText, IntArray(rawLength) { it }, removed, rawLength)
            }
            val out = StringBuilder(rawLength - removed.size)
            val map = IntArray(rawLength - removed.size)
            var raw = 0
            var rem = 0
            while (raw < rawLength) {
                if (rem < removed.size && removed[rem] == raw) {
                    rem++
                    raw++
                    continue
                }
                map[out.length] = raw
                out.append(rawText[raw])
                raw++
            }
            return PlainChapterText(out.toString(), map, removed, rawLength)
        }
    }
}