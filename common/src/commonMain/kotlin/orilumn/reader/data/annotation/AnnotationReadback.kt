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
 * 解析 → 与本地笔记合并对账 → 写库 → 记「已导入」。
 *
 * 失败策略——绝不阻塞开书：没有附件、解析拒读直接回 null；写库失败等异常由**调用方**
 * runCatching 兜住、按放弃本次对账处理，书照常打开——本函数自身不吞异常，新增调用方
 * 必须同样包裹（审查 §7.2-3）。「已导入」指纹只在写库成功后才记：失败的对账下次开书重试
 * （解析是确定性的，失败 = 内容坏，重试成本只是读一个小条目）。
 *
 * 坐标口径：附件坐标是导出产物自身文本坐标；读回时对端的书就是产物本身，
 * 产物坐标即其原书空间（§0.1 第 6 条），直接落库，不做换算。
 * 产物被外部工具改过时的重定位（§3.2.1 组合锚点）见 [verifyChapterAnnotationPositions]。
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
    /** 当前章投影文本指纹（书签合并校验用）；null/缺省 = 整章跳过，不误合并。 */
    chapterFingerprint: (Int) -> String? = { null },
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
            chapterFingerprint,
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

/**
 * 进章核对（可行性分析 §3.2.1）：核对导入笔记的区间与本章文本是否还对得上。
 *
 * 判据是条目记的章内容指纹（产物空间投影）与当前章投影指纹：
 * - 一致 → 偏移直接命中（读回端的书就是产物本身），不动；库里还挂着旧的
 *   「位置待确认」标记就清掉（位置已确认）。
 * - 不符 → 在 [chapterText] 上按组合锚点重定位（[relocateAnnotation]：摘录精确查找 +
 *   前后文消歧）；定位成功且与库里不同 → 只动区间写回（不刷 updatedAt，重定位不是
 *   用户编辑），标记清掉；置信不足（位置待确认）→ 保留旧锚点、标上标记（清单提示
 *   用户手动指定），不擅自移动、不删除。
 *
 * 只核对附件里有跨端身份（uuid）的条目：库里按 uuid 找行，本地已删的不复活；
 * 无 uuid 的条目不核对（本端导出必带 uuid，缺身份是外造附件的罕见情形）。
 * 章节归属（chapterHref + 内容相似度配对）按规格后补：[chapter] 只当提示，
 * 调用方负责把对应章的投影文本传进来。
 *
 * 返回 true = 库里有**区间**被移动（调用方须作废缓存快照、重读）；只动标记不算
 * （装饰与命中只认区间；清单每次打开都重读库，标记不会滞留）。没动或本章不核对回 false。
 *
 * 属于数据层：只碰库与字符串，不碰排版、不碰 UI。
 */
suspend fun verifyChapterAnnotationPositions(
    db: LibraryDb,
    bookId: Long,
    chapter: Int,
    chapterText: String,
    entries: List<ParsedAnnotationEntry>,
): Boolean {
    val relevant = entries.filter { it.chapter == chapter && it.uuid != null }
    if (relevant.isEmpty()) return false
    val fingerprint = contentFingerprint(chapterText)
    val rows = db.annotationsForChapter(bookId, chapter)
    var changed = false
    for (e in relevant) {
        val row = rows.firstOrNull { it.uuid == e.uuid } ?: continue
        if (e.chapterFingerprint == fingerprint) {
            // 指纹一致：库里偏移直接命中（本地改过的区间也不被条目覆盖）。
            if (row.positionUnverified) db.setPositionUnverified(row.id, false)
            continue
        }
        val located = relocateAnnotation(chapterText, e.quote, e.prefix, e.suffix, e.charStart, e.charEnd)
        if (located is AnnotationRelocation.NeedsVerification) {
            // 位置待确认：保留旧锚点与内容，标上标记由清单提示；不擅自移动、不删除。
            if (!row.positionUnverified) db.setPositionUnverified(row.id, true)
            continue
        }
        val position = located as AnnotationRelocation.Located
        if (row.charStart != position.charStart || row.charEnd != position.charEnd) {
            db.relocateAnnotationRange(row.id, position.charStart, position.charEnd)
            changed = true
        }
        if (row.positionUnverified) db.setPositionUnverified(row.id, false)
    }
    return changed
}