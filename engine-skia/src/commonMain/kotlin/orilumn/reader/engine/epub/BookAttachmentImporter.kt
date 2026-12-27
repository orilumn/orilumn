package orilumn.reader.engine.epub

import orilumn.reader.data.annotation.importAnnotationsFromAttachment
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.epub.ParsedAnnotationAttachment
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.settings.BookSettingsStore

/**
 * 导入成功后立即读回书内附件（笔记 / 书签 / 本书设置 / 修订）。
 *
 * 与开书读回走同一个 [importAnnotationsFromAttachment] 与同一套章指纹口径：成功即记指纹，
 * 开书时同一份附件跳过重复合并；这里失败不记指纹，开书读回仍会重试兜底。
 * 本函数不吞异常，由导入调用方 runCatching 兜住，不回收已成功的导入。
 */
object BookAttachmentImporter {
    suspend fun importIntoBook(
        db: LibraryDb,
        bookId: Long,
        epubPath: String,
        settingsDir: String,
    ): ParsedAnnotationAttachment? =
        ZipEpubResourceReader(epubPath).use { reader ->
            importAnnotationsFromAttachment(
                db,
                bookId,
                reader,
                chapterFingerprintProvider(reader),
                BookSettingsStore(settingsDir),
            )
        }
}
