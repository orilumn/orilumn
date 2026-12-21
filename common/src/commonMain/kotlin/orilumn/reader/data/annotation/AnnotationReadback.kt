package orilumn.reader.data.annotation

import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.epub.ANNOTATION_ATTACHMENT_ENTRY
import orilumn.reader.data.epub.EpubResourceReader
import orilumn.reader.data.epub.attachmentIdentity
import orilumn.reader.data.epub.parseAnnotationAttachment

/**
 * 笔记读回编排（可行性分析 §5 P2）：开书时查书内附件 → 指纹校验（没变就跳过）→
 * 解析 → 与本地笔记合并对账 → 写库 → 记「已导入」。
 *
 * 失败策略——绝不阻塞开书：没有附件、解析拒读、写库失败都只放弃本次对账（回 false），
 * 书照常打开。「已导入」指纹只在写库成功后才记：失败的对账下次开书重试
 * （解析是确定性的，失败 = 内容坏，重试成本只是读一个小条目）。
 *
 * 坐标口径：附件坐标是导出产物自身文本坐标；读回时对端的书就是产物本身，
 * 产物坐标即其原书空间（§0.1 第 6 条），直接落库，不做换算。
 * 产物被外部工具改过时的重定位（§3.2.1 组合锚点）是后续步，本函数只走直接命中路径。
 *
 * 属于数据层：只碰库与字节，不碰排版、不碰 UI。
 */
suspend fun importAnnotationsFromAttachment(
    db: LibraryDb,
    bookId: Long,
    reader: EpubResourceReader,
): Boolean {
    val bytes = reader.readBytes(ANNOTATION_ATTACHMENT_ENTRY) ?: return false
    val identity = attachmentIdentity(bytes)
    // 同一份附件不重复比对（§3.4：首次导入后在书里记一笔）。
    if (db.importedAnnotationFingerprint(bookId) == identity) return false
    val attachment = parseAnnotationAttachment(bytes) ?: return false
    val plan = mergeAnnotationAttachment(db.annotationsForBook(bookId), attachment, bookId)
    db.applyAnnotationImport(bookId, plan, identity)
    return true
}