package orilumn.reader.engine.epub

import orilumn.reader.data.annotation.CalibreChapterSource
import orilumn.reader.data.annotation.importAnnotationsFromAttachment
import orilumn.reader.data.annotation.importCalibreAnnotations
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.epub.CALIBRE_BOOKMARKS_ENTRY
import orilumn.reader.data.epub.EpubResourceReader
import orilumn.reader.data.epub.ParsedAnnotationAttachment
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.epub.parseCalibreBookmarks
import orilumn.reader.data.settings.BookSettingsStore
import orilumn.reader.data.settings.ReaderSettingsStore
import orilumn.reader.engine.BookDocumentController
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.text.TypographicProfile
import orilumn.reader.io.Logger

/**
 * 导入成功后立即读回书内附件（笔记 / 书签 / 本书设置 / 修订），并转换合并 Calibre 书内批注。
 *
 * 自有附件与开书读回走同一个 [importAnnotationsFromAttachment]（不做章投影，合并后记附件指纹）：
 * 成功即记指纹，开书时同一份附件跳过重复合并；这里失败不记指纹，开书读回仍会重试兜底。
 *
 * Calibre 书内批注（`META-INF/calibre_bookmarks.txt`）不依赖图书来源，凡导入入口都经本函数检测：
 * 有附件才临时开控制器做 CFI→章内偏移换算（复用开书同一条定位/合并核心，只读不回写）；没有附件
 * 零开销。导入时的排版上下文取书库设置 + 固定导入视口（只要不涉及 `@media` 投影与开书一致）；
 * 失败只记日志，开书时仍会按原规则重试兜底。
 * 本函数不吞异常，由导入调用方 runCatching 兜住，不回收已成功的导入。
 */
object BookAttachmentImporter {
    private const val LOG_TAG = "Orilumn.Calibre"

    /** 导入时轻排版投影用的视口（与引擎单测同一基准；Calibre 记录定位不依赖实际屏幕尺寸）。 */
    private const val IMPORT_VIEW_WIDTH = 720
    private const val IMPORT_VIEW_HEIGHT = 1280

    suspend fun importIntoBook(
        db: LibraryDb,
        bookId: Long,
        epubPath: String,
        settingsDir: String,
    ): ParsedAnnotationAttachment? =
        ZipEpubResourceReader(epubPath).use { reader ->
            val bookSettingsStore = BookSettingsStore(settingsDir)
            val attachment = importAnnotationsFromAttachment(
                db,
                bookId,
                reader,
                bookSettingsStore,
            )
            runCatching {
                importCalibreIntoBook(db, bookId, reader, bookSettingsStore, settingsDir)
            }.onFailure {
                Logger.w(LOG_TAG, "import-time merge FAIL book=$bookId ${it.message}")
            }
            attachment
        }

    /** 有 Calibre 书内批注才建引擎上下文并转换；与开书导入共用 [importCalibreAnnotations]。 */
    private suspend fun importCalibreIntoBook(
        db: LibraryDb,
        bookId: Long,
        reader: EpubResourceReader,
        bookSettingsStore: BookSettingsStore,
        settingsDir: String,
    ) {
        val bytes = reader.readBytes(CALIBRE_BOOKMARKS_ENTRY) ?: return
        val bookmarks = parseCalibreBookmarks(bytes) ?: return
        if (bookmarks.entries.isEmpty() && bookmarks.tombstones.isEmpty()) return

        val settings = ReaderSettingsStore(settingsDir).load()
            .applyOverlay(bookSettingsStore.load(bookId))
        val controller = BookDocumentController(
            reader = reader,
            layouter = BoxChapterLayouter(),
            profile = TypographicProfile.build(settings),
        )
        try {
            controller.textRevisionStore = db
            if (!controller.open(bookId, saved = null)) return
            controller.setViewport(IMPORT_VIEW_WIDTH, IMPORT_VIEW_HEIGHT)
            val source = object : CalibreChapterSource {
                override suspend fun resolveHighlight(
                    chapter: Int,
                    startCfi: String?,
                    endCfi: String?,
                    text: String?,
                ): IntRange? = controller.resolveCalibreHighlight(chapter, startCfi, endCfi, text)

                override suspend fun projectionText(chapter: Int): String? =
                    controller.calibreChapterProjection(chapter)
            }
            val applied = importCalibreAnnotations(db, bookId, reader, source)
            if (applied > 0) Logger.w(LOG_TAG, "import-time merged book=$bookId applied=$applied")
        } finally {
            controller.close()
        }
    }
}
