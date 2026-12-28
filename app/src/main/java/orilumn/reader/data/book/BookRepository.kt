package orilumn.reader.data.book

import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.CalibreChapterSource
import orilumn.reader.data.annotation.DeletedAnnotation
import orilumn.reader.data.annotation.importAnnotationsFromAttachment
import orilumn.reader.data.annotation.importCalibreAnnotations
import orilumn.reader.data.annotation.verifyChapterAnnotationPositions
import orilumn.reader.data.book.BookTag
import orilumn.reader.data.book.BookTagLink
import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.data.db.BookSort
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.epub.EpubResourceReader
import orilumn.reader.data.epub.ParsedAnnotationAttachment
import orilumn.reader.data.epub.ParsedAnnotationEntry
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.revision.TextRevisionStore
import orilumn.reader.data.source.BookSource
import kotlinx.coroutines.flow.Flow

/**
 * Library repository: wraps shelf CRUD and reading-progress access.
 *
 * S34a：进度随 `reading_states` 表迁入 SQLDelight；S34b 起字体池亦迁入，
 * 本类只持 [LibraryDb]（Room 已整体移除）；调用方（阅读面/书架）API 不变。
 *
 * M0 only does data persistence; "open and parse the EPUB by sourceUri" is invoked by the rendering layer at read time (see the M0 closed loop).
 */
class BookRepository(
    private val db: LibraryDb,
) : TextRevisionStore {

    /** Shelf sort enum: added time / read time / title. */
    enum class Sort {
        Added,
        Read,
        Name,
    }

    /** The shelf (per the given sort). */
    fun books(sort: Sort = Sort.Added): Flow<List<Book>> =
        db.observeBooks(
            when (sort) {
                Sort.Added -> BookSort.Added
                Sort.Read -> BookSort.Read
                Sort.Name -> BookSort.Name
            },
        )

    suspend fun getBook(id: Long): Book? = db.getBook(id)

    /** Return the whole library in one shot (used in non-streaming scenarios like import duplicate detection). */
    suspend fun allBooks(): List<Book> = db.allBooks()

    /** Add to the shelf; returns the new record's primary key. */
    suspend fun addBook(title: String, author: String?, filePath: String, coverPath: String? = null): Long =
        db.addBook(title, author, filePath, coverPath, System.currentTimeMillis())

    /** Update a book's cover local path. */
    suspend fun updateBook(book: Book) = db.updateBook(book)

    suspend fun updateLineage(
        id: Long,
        sourceUid: String?,
        derivedFromUid: String?,
        derivedEditionId: String?,
        derivedFromBookId: Long?,
    ) = db.updateLineage(id, sourceUid, derivedFromUid, derivedEditionId, derivedFromBookId)

    suspend fun touchRead(id: Long) = db.touchRead(id, System.currentTimeMillis())

    suspend fun removeBook(book: Book) {
        db.removeBookAndData(book.id)
    }

    // ---- 书架分类（标签；一本书可挂多个） ----

    fun bookTags(): Flow<List<BookTag>> = db.observeBookTags()

    fun bookTagLinks(): Flow<List<BookTagLink>> = db.observeBookTagLinks()

    suspend fun createBookTag(name: String): BookTag = db.createBookTag(name)

    suspend fun renameBookTag(id: Long, name: String) {
        db.renameBookTag(id, name)
    }

    suspend fun deleteBookTag(id: Long) = db.deleteBookTag(id)

    suspend fun replaceBookTags(bookId: Long, tagIds: Collection<Long>) = db.replaceBookTags(bookId, tagIds)

    // ---- 书库源（远程 OPDS 链接；schema v20） ----

    fun bookSources(): Flow<List<BookSource>> = db.observeBookSources()

    suspend fun createBookSource(name: String, url: String, username: String? = null, password: String? = null): BookSource =
        db.createBookSource(name, url, username, password)

    suspend fun updateBookSource(id: Long, name: String, url: String, username: String? = null, password: String? = null) =
        db.updateBookSource(id, name, url, username, password)

    suspend fun deleteBookSource(id: Long) = db.deleteBookSource(id)

    suspend fun updateSourceLastFeed(sourceId: Long, url: String) =
        db.updateSourceLastFeed(sourceId, url)

    // ---- 远程书绑定（schema v21；库号/书号列见 25.sqm） ----

    fun observeSourceRemoteIds(sourceId: Long): Flow<Set<String>> = db.observeSourceRemoteIds(sourceId)

    suspend fun recordSourceLink(
        bookId: Long,
        sourceId: Long,
        remoteId: String,
        format: String?,
        libraryId: String? = null,
        remoteBookId: String? = null,
    ) = db.recordSourceLink(bookId, sourceId, remoteId, format, libraryId, remoteBookId)

    // ---- Reading progress (SQLDelight；S34a) ----

    suspend fun saveReadingState(state: BookReadingState) = db.saveReadingState(state)

    suspend fun readingState(bookId: Long): BookReadingState? = db.readingState(bookId)

    // ---- 文本标注（schema v9） ----

    suspend fun annotationsForChapter(bookId: Long, chapter: Int): List<Annotation> =
        db.annotationsForChapter(bookId, chapter)

    suspend fun annotationsForBook(bookId: Long): List<Annotation> =
        db.annotationsForBook(bookId)

    suspend fun addAnnotation(annotation: Annotation): Annotation = db.addAnnotation(annotation)

    suspend fun updateAnnotation(annotation: Annotation) = db.updateAnnotation(annotation)

    suspend fun deleteAnnotation(id: Long) = db.deleteAnnotation(id)

    suspend fun backfillAnnotationQuote(id: Long, quote: String) = db.backfillAnnotationQuote(id, quote)

    suspend fun deletedAnnotationsForBook(bookId: Long): List<DeletedAnnotation> =
        db.deletedAnnotationsForBook(bookId)

    /** 书内附件读回（P2）：开书查附件、合并笔记/书签/修订/设置写库；无附件或失败回 null，不阻塞开书。返回解析出的附件（宿主缓存条目供进章核对）。合并阶段不做章投影。 */
    suspend fun importAnnotationsFromAttachment(
        bookId: Long,
        reader: EpubResourceReader,
        bookSettingsStore: orilumn.reader.data.settings.BookSettingsStore? = null,
    ): ParsedAnnotationAttachment? =
        importAnnotationsFromAttachment(db, bookId, reader, bookSettingsStore)

    /** 导入成功后立即合并书内附件；失败抛给调用方（导入照常保留，开书读回兜底重试）。 */
    suspend fun importAnnotationsFromAttachmentAfterImport(
        bookId: Long,
        filePath: String,
        settingsDir: String,
    ): ParsedAnnotationAttachment? =
        orilumn.reader.engine.epub.BookAttachmentImporter.importIntoBook(db, bookId, filePath, settingsDir)

    /** Calibre 批注导入（P4-4）：只读互通、绝不回写；source 供引擎侧定位（原书空间）。回落库条数，失败/无附件回 0。 */
    suspend fun importCalibreAnnotations(bookId: Long, reader: EpubResourceReader, source: CalibreChapterSource): Int =
        importCalibreAnnotations(db, bookId, reader, source)

    /** 批注同步目标（P5-3）：身份齐备的绑定 + 书库源配置；null = 同步入口不可用。 */
    suspend fun annotationSyncTarget(bookId: Long): orilumn.reader.data.db.AnnotationSyncTarget? =
        db.annotationSyncTarget(bookId)

    /**
     * 批注同步（P5-3）：从内容服务器拉取批注并并入本地库（只读导入，不回写服务器）。
     * 章定位由调用方（宿主 + 引擎侧章源）提供；结果文案直接给 UI。
     */
    suspend fun syncCalibreAnnotations(
        bookId: Long,
        chapterSource: CalibreChapterSource,
    ): orilumn.reader.data.annotation.CalibreSyncOutcome =
        orilumn.reader.data.annotation.syncCalibreAnnotations(db, bookId, chapterSource)

    /** 进章核对（P2，可行性分析 §3.2.1）：导入笔记区间与本章文本对不上时重定位写回；回 true = 区间有动。 */
    suspend fun verifyChapterAnnotationPositions(
        bookId: Long,
        chapter: Int,
        chapterText: String,
        entries: List<ParsedAnnotationEntry>,
        seamSpaceOffsets: IntArray = IntArray(0),
    ): Boolean = verifyChapterAnnotationPositions(
        db, bookId, chapter, chapterText, entries, seamSpaceOffsets,
    )

    // ---- 正文修订（schema v11；锚点为原书章内字符区间） ----

    override suspend fun textRevisionsForChapter(bookId: Long, chapter: Int): List<TextRevision> =
        db.textRevisionsForChapter(bookId, chapter)

    override suspend fun textRevisionsForBook(bookId: Long): List<TextRevision> = db.textRevisionsForBook(bookId)

    /** 同一次提交：删被吸收的旧修订 + 插新修订（同一事务）。 */
    override suspend fun replaceTextRevisions(
        deletedIds: List<Long>,
        inserted: List<TextRevision>,
    ): List<TextRevision> = db.replaceTextRevisions(deletedIds, inserted)

    override suspend fun fillLegacyRevisionSnapshot(id: Long, originalText: String, editedText: String) =
        db.fillLegacyRevisionSnapshot(id, originalText, editedText)

    override suspend fun deleteTextRevision(id: Long) = db.deleteTextRevision(id)

    override suspend fun deleteTextRevisionsForBook(bookId: Long) = db.deleteTextRevisionsForBook(bookId)

    // ---- 书签（schema v15；锚点为原书章内页首字符） ----

    suspend fun bookmarksForBook(bookId: Long): List<Bookmark> = db.bookmarksForBook(bookId)

    suspend fun addBookmark(bookmark: Bookmark): Bookmark = db.addBookmark(bookmark)

    suspend fun deleteBookmark(id: Long) = db.deleteBookmark(id)

    // ---- 书签 / 修订读回（schema v27） ----

    suspend fun deletedBookmarksForBook(bookId: Long) = db.deletedBookmarksForBook(bookId)

    suspend fun deletedRevisionsForBook(bookId: Long) = db.deletedRevisionsForBook(bookId)

    suspend fun recordImportedAttachment(bookId: Long, fingerprint: String) =
        db.recordImportedAttachment(bookId, fingerprint)

    suspend fun applyBookmarkImport(
        bookId: Long,
        plan: orilumn.reader.data.annotation.BookmarkMergePlan,
    ) = db.applyBookmarkImport(bookId, plan)

    suspend fun applyRevisionImport(
        bookId: Long,
        plan: orilumn.reader.data.annotation.RevisionMergePlan,
    ) = db.applyRevisionImport(bookId, plan)
}
