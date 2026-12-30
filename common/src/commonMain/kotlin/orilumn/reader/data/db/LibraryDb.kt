package orilumn.reader.data.db

import app.cash.sqldelight.TransactionWithoutReturn
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle
import orilumn.reader.data.annotation.AnnotationMergePlan
import orilumn.reader.data.annotation.AnnotationStore
import orilumn.reader.data.annotation.DeletedAnnotation
import orilumn.reader.data.annotation.deriveAnnotationUuid
import orilumn.reader.data.annotation.newAnnotationUuid
import orilumn.reader.data.book.Book
import orilumn.reader.data.book.BookReadingState
import orilumn.reader.data.book.BookTag
import orilumn.reader.data.book.BookTagLink
import orilumn.reader.data.annotation.BookmarkMergePlan
import orilumn.reader.data.annotation.RevisionMergePlan
import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.data.bookmark.BookmarkStore
import orilumn.reader.data.bookmark.DeletedBookmark
import orilumn.reader.data.revision.DeletedRevision
import orilumn.reader.data.correction.CorrectionDictionaryEntry
import orilumn.reader.data.correction.CorrectionDictionarySeed
import orilumn.reader.data.correction.CorrectionRules
import orilumn.reader.data.font.FontFace
import orilumn.reader.data.font.SystemFontFace
import orilumn.reader.data.revision.RevisionStyles
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.revision.TextRevisionStore
import orilumn.reader.data.source.BookSource
import orilumn.reader.data.source.normalizeBookSourceUrl
import orilumn.reader.db.OrilumnDb
import orilumn.reader.io.Logger
import orilumn.reader.time.platformNowMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** 书架排序（对齐旧 Room `BookRepository.Sort` 的三种书目流语义）。 */
enum class BookSort { Added, Read, Name }

/**
 * 一条远程书绑定（`book_source_links` 行）：本地书 ↔ 远端条目的对应关系。
 * `libraryId`/`remoteBookId` 是 Calibre 批注同步要用的库号与书号（迁移 25.sqm 起才有）；
 * 老绑定或下载时解析不出为 null——书还在、标记还在，只是同步入口对它不可用。
 */
data class RemoteBookLink(
    val bookId: Long,
    val sourceId: Long,
    val remoteId: String,
    val format: String?,
    val linkedAt: Long,
    val libraryId: String?,
    val remoteBookId: String?,
)

/**
 * 批注同步目标（[LibraryDb.annotationSyncTarget] 的产物）：服务器身份（库号 + 数字书号）
 * 加该书所属书库源的地址与认证。UI 入口以它是否存在为开关；编排拿它构造拉/推请求。
 */
data class AnnotationSyncTarget(
    val libraryId: String,
    val remoteBookId: Long,
    val feedUrl: String,
    val username: String?,
    val password: String?,
)

/**
 * S33 跨平台数据层门面：`OrilumnDb`（SQLDelight 生成）的类型安全封装。
 * S34a 接管阅读进度，S34b 接管字体池；Room 已整体移除。
 *
 * - 模型统一用 common 纯模型（[Book]…），屏蔽生成类（`Books`…）；
 * - 查询走 IO 线程；书目流经 `asFlow().mapToList()` 随库变化推送（替代 Room `observe*`）；
 * - 驱动由各壳提供（Android `AndroidSqliteDriver` / 桌面 `JdbcSqliteDriver`），本类无平台绑定。
 */
class LibraryDb(private val db: OrilumnDb) : AnnotationStore, TextRevisionStore, BookmarkStore {
    private val books = db.booksQueries
    private val progress = db.readingStatesQueries
    private val fonts = db.fontFacesQueries
    private val fontScan = db.fontScanStateQueries
    private val annotations = db.annotationsQueries
    private val revisions = db.textRevisionsQueries
    private val bookmarks = db.bookmarksQueries
    private val corrections = db.correctionDictionaryQueries
    private val bookTags = db.bookTagsQueries
    private val bookSources = db.bookSourcesQueries
    private val sourceLinks = db.bookSourceLinksQueries
    private val deletedAnnotations = db.deletedAnnotationsQueries
    private val deletedBookmarks = db.deletedBookmarksQueries
    private val deletedRevisions = db.deletedRevisionsQueries
    private val importedAnnotations = db.importedAnnotationsQueries

    init {
        // 修订候选词典每次开库按当前随包词表刷新；之后修订卡片一律读这张表（见 CorrectionRules）。
        // 迁移测试会停在旧版本上（表还没建），此时退回随包词表，不让词典拖垮开库。
        runCatching {
            CorrectionDictionarySeed.ensureSeeded(this)
            CorrectionRules.install(CorrectionDictionarySeed.rules(this))
        }.onFailure {
            Logger.w("Orilumn.LibraryDb", "修订候选词典未就绪，使用随包词表：${it.message}")
        }
    }

    fun observeBooks(sort: BookSort = BookSort.Added): Flow<List<Book>> {
        val flow = when (sort) {
            BookSort.Added -> books.observeBooks().asFlow()
            BookSort.Read -> books.observeBooksByReadTime().asFlow()
            BookSort.Name -> books.observeBooksByName().asFlow()
        }
        return flow.mapToList(Dispatchers.IO).map { list -> list.map { it.toBook() } }
    }

    suspend fun allBooks(): List<Book> = withContext(Dispatchers.IO) {
        books.allBooks().executeAsList().map { it.toBook() }
    }

    suspend fun getBook(id: Long): Book? = withContext(Dispatchers.IO) {
        books.bookById(id).executeAsOneOrNull()?.toBook()
    }

    /** 新增书目，返回新行 id。 */
    suspend fun addBook(title: String, author: String?, filePath: String, coverPath: String? = null, addedAt: Long): Long =
        withContext(Dispatchers.IO) {
            books.insertBook(title, author, filePath, addedAt)
            books.lastInsertId().executeAsOneOrNull()?.max ?: error("insertBook 未返回新行 id")
        }

    /** Room/SQLDelight 导入用：显式 id（进度按 bookId 关联，id 必须延续）。 */
    suspend fun importBook(book: Book) = withContext(Dispatchers.IO) {
        books.importBook(
            id = book.id,
            title = book.title,
            author = book.author,
            filePath = book.filePath,
            addedAt = book.addedAt,
            coverPath = book.coverPath,
            readTime = book.readTime,
        )
    }

    /** 整行 upsert（封面回填等场景；语义对齐 Room `@Upsert`）。 */
    suspend fun updateBook(book: Book) = withContext(Dispatchers.IO) {
        books.upsertBook(
            id = book.id,
            title = book.title,
            author = book.author,
            filePath = book.filePath,
            addedAt = book.addedAt,
            coverPath = book.coverPath,
            readTime = book.readTime,
        )
    }

    suspend fun touchRead(id: Long, time: Long) = withContext(Dispatchers.IO) {
        books.updateReadTime(time, id)
    }

    suspend fun removeBook(id: Long) = withContext(Dispatchers.IO) {
        bookTags.deleteBookTagLinksForBook(id)
        books.deleteBook(id)
    }

    /**
     * 删书并在**同一事务**里清掉阅读进度、标注、正文修订、书签、分组关联与远程书绑定（没有外键级联，必须一起删）。
     * 两个平台都走这一条，避免「删了书、留了孤儿」。
     */
    suspend fun removeBookAndData(id: Long) = withContext(Dispatchers.IO) {
        db.transaction {
            revisions.deleteTextRevisionsForBook(id)
            annotations.deleteAnnotationsForBook(id)
            // 删书不留墓碑（书本身不跨端流转），只清理残留，防表膨胀。
            deletedAnnotations.deleteDeletedAnnotationsForBook(id)
            deletedBookmarks.deleteDeletedBookmarksForBook(id)
            deletedRevisions.deleteDeletedRevisionsForBook(id)
            // 附件读回标记同理：书没了，对账记录无意义。
            importedAnnotations.deleteImportedAnnotation(id)
            bookmarks.deleteBookmarksForBook(id)
            progress.clearReadingState(id)
            bookTags.deleteBookTagLinksForBook(id)
            sourceLinks.deleteSourceLinksForBook(id)
            books.deleteBook(id)
        }
    }

    // ---- 书架分组（标签，schema v19；一本书可挂多个，删标签不动书） ----

    fun observeBookTags(): Flow<List<BookTag>> =
        bookTags.observeBookTags().asFlow().mapToList(Dispatchers.IO).map { list ->
            list.map { BookTag(id = it.id, name = it.name) }
        }

    fun observeBookTagLinks(): Flow<List<BookTagLink>> =
        bookTags.observeBookTagLinks().asFlow().mapToList(Dispatchers.IO).map { list ->
            list.map { BookTagLink(bookId = it.bookId, tagId = it.tagId) }
        }

    /** 新建标签；同名（忽略大小写）已存在时直接返回原标签，不重复建。 */
    suspend fun createBookTag(rawName: String): BookTag = withContext(Dispatchers.IO) {
        val name = rawName.trim()
        require(name.isNotEmpty()) { "分组名不能为空" }
        bookTagByName(name)?.let { return@withContext it }
        bookTags.insertBookTag(name)
        val id = bookTags.lastInsertBookTagId().executeAsOneOrNull()?.max
            ?: error("insertBookTag 未返回新行 id")
        BookTag(id, name)
    }

    /** 改名只改标签名，不动任何书与标签关联；同名（忽略大小写）不允许，空名拒绝。 */
    suspend fun renameBookTag(id: Long, rawName: String) = withContext(Dispatchers.IO) {
        val name = rawName.trim()
        require(name.isNotEmpty()) { "分组名不能为空" }
        val existing = bookTagByName(name)
        require(existing == null || existing.id == id) { "分组名已存在" }
        bookTags.updateBookTag(name, id)
    }

    /**
     * 删除标签：只清这个标签在所有书上的关联，书、阅读记录和其他标签都保留。
     */
    suspend fun deleteBookTag(id: Long) = withContext(Dispatchers.IO) {
        db.transaction {
            bookTags.deleteBookTagLinksForTag(id)
            bookTags.deleteBookTag(id)
        }
    }

    /** 覆盖一本书的标签集合（下一步的「勾选分组」弹窗逐本调用）。 */
    suspend fun replaceBookTags(bookId: Long, tagIds: Collection<Long>) = withContext(Dispatchers.IO) {
        db.transaction {
            bookTags.deleteBookTagLinksForBook(bookId)
            tagIds.toSet().forEach { tagId -> bookTags.insertBookTagLink(bookId, tagId) }
        }
    }

    private suspend fun bookTagByName(name: String): BookTag? = withContext(Dispatchers.IO) {
        bookTags.bookTagByName(name).executeAsOneOrNull()?.let { BookTag(id = it.id, name = it.name) }
    }

    // ---- 书库源（schema v20，v22 追加最后使用目录；远程 OPDS 链接，只存配置） ----

    fun observeBookSources(): Flow<List<BookSource>> =
        bookSources.observeBookSources().asFlow().mapToList(Dispatchers.IO).map { list ->
            list.map { row ->
                BookSource(
                    id = row.id,
                    name = row.name,
                    baseUrl = row.baseUrl,
                    username = row.username,
                    password = row.password,
                    createdAt = row.createdAt,
                    lastFeedUrl = row.lastFeedUrl,
                )
            }
        }

    suspend fun allBookSources(): List<BookSource> = withContext(Dispatchers.IO) {
        bookSources.allBookSources().executeAsList().map { row ->
            BookSource(
                id = row.id,
                name = row.name,
                baseUrl = row.baseUrl,
                username = row.username,
                password = row.password,
                createdAt = row.createdAt,
                lastFeedUrl = row.lastFeedUrl,
            )
        }
    }

    /** 新建书库源：名称为空、地址不合法一律拒绝；地址缺协议头时补 http://。 */
    suspend fun createBookSource(
        rawName: String,
        rawUrl: String,
        username: String? = null,
        password: String? = null,
    ): BookSource = withContext(Dispatchers.IO) {
        val name = rawName.trim()
        require(name.isNotEmpty()) { "书库名称不能为空" }
        val url = normalizeBookSourceUrl(rawUrl)
        val user = username?.trim()?.ifEmpty { null }
        val pass = password?.takeIf { it.isNotEmpty() }
        val createdAt = platformNowMs()
        bookSources.insertBookSource(name, url, user, pass, createdAt)
        val id = bookSources.lastInsertBookSourceId().executeAsOneOrNull()?.max
            ?: error("insertBookSource 未返回新行 id")
        BookSource(id = id, name = name, baseUrl = url, username = user, password = pass, createdAt = createdAt)
    }

    suspend fun updateBookSource(
        id: Long,
        rawName: String,
        rawUrl: String,
        username: String? = null,
        password: String? = null,
    ) {
        withContext(Dispatchers.IO) {
            val name = rawName.trim()
            require(name.isNotEmpty()) { "书库名称不能为空" }
            val url = normalizeBookSourceUrl(rawUrl)
            require(bookSources.bookSourceById(id).executeAsOneOrNull() != null) { "书库不存在" }
            bookSources.updateBookSource(
                name = name,
                baseUrl = url,
                username = username?.trim()?.ifEmpty { null },
                password = password?.takeIf { it.isNotEmpty() },
                id = id,
            )
        }
    }

    suspend fun deleteBookSource(id: Long) {
        withContext(Dispatchers.IO) {
            // 删源连带清掉它的书绑定（书本身保留，方案 §66）。
            sourceLinks.deleteSourceLinksForSource(id)
            bookSources.deleteBookSource(id)
        }
    }

    /** 记录该源最后使用的目录；再次进入该源时直接到那里。 */
    suspend fun updateSourceLastFeed(sourceId: Long, url: String) {
        withContext(Dispatchers.IO) {
            // lastFeedTitle 列留在 schema 里（不动迁移）；分类下拉退役后不再写它，恒为 null。
            bookSources.updateSourceLastFeed(url, null, sourceId)
        }
    }

    // ---- 远程书绑定（schema v21；迁移见 20.sqm；库号/书号列见 25.sqm；「已在本地」标记与删源/删书清理） ----

    /** 该源下已导入本地的书的 remoteId 集合（随库变化推送）。 */
    fun observeSourceRemoteIds(sourceId: Long): Flow<Set<String>> =
        sourceLinks.observeRemoteIdsForSource(sourceId).asFlow().mapToList(Dispatchers.IO).map { it.toSet() }

    /** 远程书下载导入成功后记绑定；同一本书重复导入会替换旧绑定（主键 book+source）。 */
    suspend fun recordSourceLink(
        bookId: Long,
        sourceId: Long,
        remoteId: String,
        format: String?,
        libraryId: String? = null,
        remoteBookId: String? = null,
    ) {
        withContext(Dispatchers.IO) {
            sourceLinks.insertSourceLink(bookId, sourceId, remoteId, format, platformNowMs(), libraryId, remoteBookId)
        }
    }

    /** 单条绑定（批注同步要用 libraryId/remoteBookId）；无绑定回 null。 */
    suspend fun sourceLink(bookId: Long, sourceId: Long): RemoteBookLink? = withContext(Dispatchers.IO) {
        sourceLinks.selectSourceLink(bookId, sourceId).executeAsOneOrNull()?.let { row ->
            RemoteBookLink(
                bookId = row.bookId,
                sourceId = row.sourceId,
                remoteId = row.remoteId,
                format = row.format,
                linkedAt = row.linkedAt,
                libraryId = row.libraryId,
                remoteBookId = row.remoteBookId,
            )
        }
    }

    /**
     * 批注同步目标（P5-3）：这本书与内容服务器对话所需的身份 + 书库源配置。
     * 取**身份齐备**（库号非空、书号为正整数）的第一条绑定——多源绑定各记各的，
     * 同步入口只认齐备的那条；一条都没有回 null（入口不显示，提示重新下载）。
     * 书源被删而绑定残留时同样回 null（绑定随删源清理，正常不会发生）。
     */
    suspend fun annotationSyncTarget(bookId: Long): AnnotationSyncTarget? = withContext(Dispatchers.IO) {
        val link = sourceLinks.selectSourceLinksForBook(bookId).executeAsList()
            .firstOrNull { !it.libraryId.isNullOrBlank() && (it.remoteBookId?.toLongOrNull() ?: 0L) > 0 }
            ?: return@withContext null
        val source = bookSources.bookSourceById(link.sourceId).executeAsOneOrNull() ?: return@withContext null
        AnnotationSyncTarget(
            libraryId = requireNotNull(link.libraryId),
            remoteBookId = requireNotNull(link.remoteBookId).toLong(),
            feedUrl = source.baseUrl,
            username = source.username,
            password = source.password,
        )
    }

    // ---- 阅读进度（S34a；schema v3） ----

    suspend fun saveReadingState(state: BookReadingState) = withContext(Dispatchers.IO) {
        progress.saveReadingState(
            bookId = state.bookId,
            chapter = state.chapter.toLong(),
            target = state.target,
            progress = state.progress,
            locator = state.locator,
            updatedAt = state.updatedAt,
        )
    }

    suspend fun readingState(bookId: Long): BookReadingState? = withContext(Dispatchers.IO) {
        progress.readingState(bookId).executeAsOneOrNull()?.toState()
    }

    suspend fun clearReadingState(bookId: Long) = withContext(Dispatchers.IO) {
        progress.clearReadingState(bookId)
    }

    // ---- 文本标注（schema v9 起；v8 加划线线型列，v9 加原文摘录列。锚点为原书章内字符区间） ----

    override suspend fun annotationsForChapter(bookId: Long, chapter: Int): List<Annotation> =
        withContext(Dispatchers.IO) {
            annotations.annotationsForChapter(bookId, chapter.toLong())
                .executeAsList()
                .map { it.toAnnotation() }
        }

    override suspend fun annotationsForBook(bookId: Long): List<Annotation> =
        withContext(Dispatchers.IO) {
            annotations.annotationsForBook(bookId)
                .executeAsList()
                .map { it.toAnnotation() }
        }

    override suspend fun annotationAt(bookId: Long, chapter: Int, charOffset: Int): Annotation? =
        withContext(Dispatchers.IO) {
            annotations.annotationAt(bookId, chapter.toLong(), charOffset.toLong(), charOffset.toLong())
                .executeAsOneOrNull()
                ?.toAnnotation()
        }

    override suspend fun addAnnotation(annotation: Annotation): Annotation = withContext(Dispatchers.IO) {
        // 跨端身份：调用方没给就赋随机 v4（存量行的回填走 [backfillMissingAnnotationUuids]）。
        val uuid = annotation.uuid ?: newAnnotationUuid()
        annotations.insertAnnotation(
            bookId = annotation.bookId,
            chapter = annotation.chapter.toLong(),
            charStart = annotation.charStart.toLong(),
            charEnd = annotation.charEnd.toLong(),
            kind = annotation.kind.wire,
            color = annotation.color?.toLong(),
            lineStyle = annotation.lineStyle.wire,
            note = annotation.note,
            createdAt = annotation.createdAt,
            updatedAt = annotation.updatedAt,
            quote = annotation.quote,
            uuid = uuid,
        )
        val id = annotations.lastInsertAnnotationId().executeAsOneOrNull()?.max
            ?: error("insertAnnotation 未返回新行 id")
        annotation.copy(id = id, uuid = uuid)
    }

    override suspend fun updateAnnotation(annotation: Annotation) = withContext(Dispatchers.IO) {
        val old = annotations.annotationById(annotation.id).executeAsOneOrNull()
        annotations.updateAnnotation(
            charStart = annotation.charStart.toLong(),
            charEnd = annotation.charEnd.toLong(),
            kind = annotation.kind.wire,
            color = annotation.color?.toLong(),
            lineStyle = annotation.lineStyle.wire,
            note = annotation.note,
            quote = annotation.quote,
            updatedAt = annotation.updatedAt,
            id = annotation.id,
        )
        // 区间被拖过 = 位置已手动确认：清「位置待确认」（可行性分析 §3.2.1 的出口——
        // 用户手动指定位置正是这个标记的解决路径）。只改文字 / 颜色不算确认。
        if (old != null && old.positionUnverified == 1L &&
            (old.charStart != annotation.charStart.toLong() || old.charEnd != annotation.charEnd.toLong())
        ) {
            annotations.setPositionUnverified(0L, annotation.id)
        }
        Unit
    }

    override suspend fun deleteAnnotation(id: Long) = withContext(Dispatchers.IO) {
        db.transaction {
            val row = annotations.annotationById(id).executeAsOneOrNull()
            if (row != null) {
                // 墓碑：uuid（缺失时按行派生——与回填同值）+ 删除时间（设备墙钟，与 createdAt/updatedAt 同口径）。
                val uuid = row.uuid
                    ?: deriveAnnotationUuid(
                        row.id, row.bookId, row.chapter.toInt(),
                        row.charStart.toInt(), row.charEnd.toInt(), row.createdAt,
                    )
                deletedAnnotations.insertDeletedAnnotation(uuid, row.bookId, platformNowMs())
            }
            annotations.deleteAnnotation(id)
        }
        Unit
    }

    override suspend fun deleteAnnotationsForBook(bookId: Long) = withContext(Dispatchers.IO) {
        db.transaction {
            annotations.deleteAnnotationsForBook(bookId)
            // 删书标注不留墓碑（书本身不跨端流转），只清理残留。
            deletedAnnotations.deleteDeletedAnnotationsForBook(bookId)
        }
        Unit
    }

    override suspend fun deletedAnnotationsForBook(bookId: Long): List<DeletedAnnotation> =
        withContext(Dispatchers.IO) {
            deletedAnnotations.deletedAnnotationsForBook(bookId)
                .executeAsList()
                .map { DeletedAnnotation(uuid = it.uuid, bookId = it.bookId, deletedAt = it.deletedAt) }
        }

    // ---- 书内附件读回（P2；编排见 importAnnotationsFromAttachment） ----

    /** 本书上次成功导入的附件指纹；null = 从未导入。 */
    suspend fun importedAnnotationFingerprint(bookId: Long): String? =
        withContext(Dispatchers.IO) {
            importedAnnotations.importedAnnotationFingerprint(bookId)
                .executeAsOneOrNull()
        }

    /**
     * 应用读回合并计划（单事务，可行性分析 §3.4 读回）：
     * - 插入：附件 uuid 原样保留，缺失赋新 v4（与 [addAnnotation] 同规则）；
     * - 更新：整条替换（含章与创建时间，时间新者整条胜出）；
     * - 删除：本地行删掉 + 留墓碑（删除时间取附件带来的值，删除继续向外传播）；
     * - 记下附件指纹：同一附件下次开书不再对账。
     *
     * [attachmentFingerprint] 为 null = 不记指纹：导入方自带幂等（如 Calibre 导入按
     * uuid+时间逐条对账），不占自有附件的指纹槽——两种附件并存的书里互相顶掉指纹，
     * 会让两边每次开书都重新对账。
     */
    suspend fun applyAnnotationImport(
        bookId: Long,
        plan: AnnotationMergePlan,
        attachmentFingerprint: String?,
    ) =
        withContext(Dispatchers.IO) {
            db.transaction {
                for (a in plan.inserts) {
                    val uuid = a.uuid ?: newAnnotationUuid()
                    annotations.insertAnnotation(
                        bookId = bookId,
                        chapter = a.chapter.toLong(),
                        charStart = a.charStart.toLong(),
                        charEnd = a.charEnd.toLong(),
                        kind = a.kind.wire,
                        color = a.color?.toLong(),
                        lineStyle = a.lineStyle.wire,
                        note = a.note,
                        createdAt = a.createdAt,
                        updatedAt = a.updatedAt,
                        quote = a.quote,
                        uuid = uuid,
                    )
                }
                for (a in plan.updates) {
                    annotations.applyImportedAnnotation(
                        chapter = a.chapter.toLong(),
                        charStart = a.charStart.toLong(),
                        charEnd = a.charEnd.toLong(),
                        kind = a.kind.wire,
                        color = a.color?.toLong(),
                        lineStyle = a.lineStyle.wire,
                        note = a.note,
                        quote = a.quote,
                        createdAt = a.createdAt,
                        updatedAt = a.updatedAt,
                        uuid = a.uuid,
                        id = a.id,
                    )
                }
                for (d in plan.deletes) {
                    annotations.deleteAnnotation(d.id)
                    deletedAnnotations.insertDeletedAnnotation(d.uuid, bookId, d.deletedAt)
                }
                if (attachmentFingerprint != null) {
                    val now = platformNowMs()
                    if (importedAnnotations.importedAnnotationFingerprint(bookId).executeAsOneOrNull() == null) {
                        importedAnnotations.insertImportedAnnotation(bookId, attachmentFingerprint, now)
                    } else {
                        importedAnnotations.updateImportedAnnotation(attachmentFingerprint, now, bookId)
                    }
                }
            }
            Unit
        }

    override suspend fun backfillAnnotationQuote(id: Long, quote: String) =
        withContext(Dispatchers.IO) {
            // 只碰 quote、不碰 updatedAt：回填不是用户编辑（可行性分析 §1.1 缺口）。
            annotations.backfillAnnotationQuote(quote, id)
            Unit
        }

    /**
     * 重定位一条标注的区间（读回核对，可行性分析 §3.2.1）：只动区间、不碰其余字段、
     * 不刷 updatedAt——重定位不是用户编辑（与 [backfillAnnotationQuote] 同口径）。
     */
    suspend fun relocateAnnotationRange(id: Long, charStart: Int, charEnd: Int) =
        withContext(Dispatchers.IO) {
            annotations.relocateAnnotationRange(charStart.toLong(), charEnd.toLong(), id)
            Unit
        }

    /**
     * 位置待确认标记（读回核对，可行性分析 §3.2.1）：核对定不住区间时标上（清单提示），
     * 核对通过或用户拖过区间即清。只碰这一列、不刷 updatedAt。
     */
    suspend fun setPositionUnverified(id: Long, unverified: Boolean) =
        withContext(Dispatchers.IO) {
            annotations.setPositionUnverified(if (unverified) 1L else 0L, id)
            Unit
        }

    /**
     * 存量批注回填 uuid（迁移 22→v23 的配套动作）：逐行确定性派生（[deriveAnnotationUuid]），
     * 幂等——无缺行即返。两壳开库路径各调一次（桌面 ShelfStore.load / Android 启动）。
     *
     * **尽力而为、绝不阻塞开库**：遗留无版本库（桌面 old==0 路径直接盖版本号、不跑迁移）
     * 可能根本没有本表；失败时 uuid 留空，下次启动再试（事务原子，要么全成要么全不动）。
     */
    suspend fun backfillMissingAnnotationUuids() = withContext(Dispatchers.IO) {
        runCatching {
            val missing = annotations.annotationsMissingUuid().executeAsList()
            if (missing.isEmpty()) return@runCatching
            db.transaction {
                for (row in missing) {
                    annotations.updateAnnotationUuid(
                        deriveAnnotationUuid(
                            row.id, row.bookId, row.chapter.toInt(),
                            row.charStart.toInt(), row.charEnd.toInt(), row.createdAt,
                        ),
                        row.id,
                    )
                }
            }
        }
        backfillMissingBookmarkUuids()
        backfillMissingRevisionUuids()
        Unit
    }

    /** 存量书签回填 uuid（与批注同规则：逐行确定性派生，幂等、尽力而为）。 */
    suspend fun backfillMissingBookmarkUuids() = withContext(Dispatchers.IO) {
        runCatching {
            val missing = bookmarks.bookmarksMissingUuid().executeAsList()
            if (missing.isEmpty()) return@runCatching
            db.transaction {
                for (row in missing) {
                    bookmarks.updateBookmarkUuid(
                        deriveAnnotationUuid(
                            row.id, row.bookId, row.chapter.toInt(),
                            row.charStart.toInt(), row.charEnd.toInt(), row.createdAt,
                        ),
                        row.id,
                    )
                }
            }
        }
        Unit
    }

    /** 存量正文修订回填 uuid（与批注同规则：逐行确定性派生，幂等、尽力而为）。 */
    suspend fun backfillMissingRevisionUuids() = withContext(Dispatchers.IO) {
        runCatching {
            val missing = revisions.textRevisionsMissingUuid().executeAsList()
            if (missing.isEmpty()) return@runCatching
            db.transaction {
                for (row in missing) {
                    revisions.updateTextRevisionUuid(
                        deriveAnnotationUuid(
                            row.id, row.bookId, row.chapter.toInt(),
                            row.charStart.toInt(), row.charEnd.toInt(), row.createdAt,
                        ),
                        row.id,
                    )
                }
            }
        }
        Unit
    }

    // ---- 正文修订（schema v11 起，v12/v13 补审阅清单两行；锚点为原书章内字符区间，见方案 D-31～D-33） ----

    override suspend fun textRevisionsForChapter(bookId: Long, chapter: Int): List<TextRevision> =
        withContext(Dispatchers.IO) {
            revisions.textRevisionsForChapter(bookId, chapter.toLong())
                .executeAsList()
                .map { it.toTextRevision() }
        }

    override suspend fun textRevisionsForBook(bookId: Long): List<TextRevision> =
        withContext(Dispatchers.IO) {
            revisions.textRevisionsForBook(bookId)
                .executeAsList()
                .map { it.toTextRevision() }
        }

    override suspend fun replaceTextRevisions(
        deletedIds: List<Long>,
        inserted: List<TextRevision>,
    ): List<TextRevision> = withContext(Dispatchers.IO) {
        db.transactionWithResult {
            deletedIds.forEach { id ->
                val row = revisions.textRevisionById(id).executeAsOneOrNull()
                if (row != null) {
                    val uuid = row.uuid
                        ?: deriveAnnotationUuid(
                            row.id, row.bookId, row.chapter.toInt(),
                            row.charStart.toInt(), row.charEnd.toInt(), row.createdAt,
                        )
                    deletedRevisions.insertDeletedRevision(uuid, row.bookId, platformNowMs())
                }
                revisions.deleteTextRevision(id)
            }
            inserted.map { revision ->
                val uuid = revision.uuid ?: newAnnotationUuid()
                revisions.insertTextRevision(
                    bookId = revision.bookId,
                    chapter = revision.chapter.toLong(),
                    charStart = revision.charStart.toLong(),
                    charEnd = revision.charEnd.toLong(),
                    text = revision.text,
                    originalText = revision.originalText,
                    editedText = revision.editedText,
                    styles = RevisionStyles.encode(
                        revision.styles,
                        revision.editedStyles,
                        revision.blockKinds,
                        revision.editedBlocks,
                        revision.rowSources,
                        revision.editRange,
                    ),
                    delta = revision.delta.toLong(),
                    groupId = revision.groupId,
                    createdAt = revision.createdAt,
                    updatedAt = revision.updatedAt,
                    uuid = uuid,
                )
                val id = revisions.lastInsertTextRevisionId().executeAsOneOrNull()?.max
                    ?: error("insertTextRevision 未返回新行 id")
                revision.copy(id = id, uuid = uuid)
            }
        }
    }

    override suspend fun fillLegacyRevisionSnapshot(id: Long, originalText: String, editedText: String) =
        withContext(Dispatchers.IO) {
            revisions.fillLegacyRevisionSnapshot(originalText, editedText, id)
            Unit
        }

    override suspend fun deleteTextRevision(id: Long) = withContext(Dispatchers.IO) {
        db.transaction {
            val row = revisions.textRevisionById(id).executeAsOneOrNull()
            if (row != null) {
                val uuid = row.uuid
                    ?: deriveAnnotationUuid(
                        row.id, row.bookId, row.chapter.toInt(),
                        row.charStart.toInt(), row.charEnd.toInt(), row.createdAt,
                    )
                deletedRevisions.insertDeletedRevision(uuid, row.bookId, platformNowMs())
            }
            revisions.deleteTextRevision(id)
        }
        Unit
    }

    override suspend fun deleteTextRevisionsForBook(bookId: Long) = withContext(Dispatchers.IO) {
        db.transaction {
            revisions.deleteTextRevisionsForBook(bookId)
            deletedRevisions.deleteDeletedRevisionsForBook(bookId)
        }
        Unit
    }

    // ---- 书签（schema v15 起；锚点为原书章内页首字符，见 Bookmarks.sq） ----

    override suspend fun bookmarksForBook(bookId: Long): List<Bookmark> = withContext(Dispatchers.IO) {
        bookmarks.bookmarksForBook(bookId).executeAsList().map { it.toBookmark() }
    }

    override suspend fun bookmarkAtPage(bookId: Long, chapter: Int, charStart: Int): Bookmark? =
        withContext(Dispatchers.IO) {
            bookmarks.bookmarkAtPage(bookId, chapter.toLong(), charStart.toLong())
                .executeAsOneOrNull()
                ?.toBookmark()
        }

    override suspend fun addBookmark(bookmark: Bookmark): Bookmark = withContext(Dispatchers.IO) {
        // 同一页已有书签就返回那条：连点「添加当前页」不长出重复行。
        bookmarks.bookmarkAtPage(
            bookmark.bookId,
            bookmark.chapter.toLong(),
            bookmark.charStart.toLong(),
        ).executeAsOneOrNull()?.let { return@withContext it.toBookmark() }
        // 换过版面后页首会挪位：旧书签落在新页覆盖的原书区间里也算「这一页已加过」。
        if (bookmark.charEnd > bookmark.charStart) {
            bookmarks.bookmarkWithinPage(
                bookmark.bookId,
                bookmark.chapter.toLong(),
                bookmark.charStart.toLong(),
                bookmark.charEnd.toLong(),
            ).executeAsOneOrNull()?.let { return@withContext it.toBookmark() }
        }
        val uuid = bookmark.uuid ?: newAnnotationUuid()
        val updatedAt = bookmark.updatedAt.takeIf { it > 0 } ?: bookmark.createdAt
        bookmarks.insertBookmark(
            bookId = bookmark.bookId,
            chapter = bookmark.chapter.toLong(),
            charStart = bookmark.charStart.toLong(),
            charEnd = bookmark.charEnd.toLong(),
            quote = bookmark.quote,
            createdAt = bookmark.createdAt,
            uuid = uuid,
            updatedAt = updatedAt,
        )
        val id = bookmarks.lastInsertBookmarkId().executeAsOneOrNull()?.max
            ?: error("insertBookmark 未返回新行 id")
        bookmark.copy(id = id, uuid = uuid, updatedAt = updatedAt)
    }

    override suspend fun deleteBookmark(id: Long) = withContext(Dispatchers.IO) {
        db.transaction {
            val row = bookmarks.bookmarkById(id).executeAsOneOrNull()
            if (row != null) {
                val uuid = row.uuid
                    ?: deriveAnnotationUuid(
                        row.id, row.bookId, row.chapter.toInt(),
                        row.charStart.toInt(), row.charEnd.toInt(), row.createdAt,
                    )
                deletedBookmarks.insertDeletedBookmark(uuid, row.bookId, platformNowMs())
            }
            bookmarks.deleteBookmark(id)
        }
        Unit
    }

    override suspend fun deleteBookmarksForBook(bookId: Long) = withContext(Dispatchers.IO) {
        db.transaction {
            bookmarks.deleteBookmarksForBook(bookId)
            deletedBookmarks.deleteDeletedBookmarksForBook(bookId)
        }
        Unit
    }

    suspend fun deletedBookmarksForBook(bookId: Long): List<DeletedBookmark> =
        withContext(Dispatchers.IO) {
            deletedBookmarks.deletedBookmarksForBook(bookId)
                .executeAsList()
                .map { DeletedBookmark(uuid = it.uuid, bookId = it.bookId, deletedAt = it.deletedAt) }
        }

    suspend fun deletedRevisionsForBook(bookId: Long): List<DeletedRevision> =
        withContext(Dispatchers.IO) {
            deletedRevisions.deletedRevisionsForBook(bookId)
                .executeAsList()
                .map { DeletedRevision(uuid = it.uuid, bookId = it.bookId, deletedAt = it.deletedAt) }
        }

    suspend fun recordImportedAttachment(bookId: Long, fingerprint: String) =
        withContext(Dispatchers.IO) {
            val now = platformNowMs()
            if (importedAnnotations.importedAnnotationFingerprint(bookId).executeAsOneOrNull() == null) {
                importedAnnotations.insertImportedAnnotation(bookId, fingerprint, now)
            } else {
                importedAnnotations.updateImportedAnnotation(fingerprint, now, bookId)
            }
        }

    suspend fun applyBookmarkImport(bookId: Long, plan: BookmarkMergePlan) =
        withContext(Dispatchers.IO) {
            db.transaction {
                for (b in plan.inserts) {
                    val uuid = b.uuid ?: newAnnotationUuid()
                    val updatedAt = b.updatedAt.takeIf { it > 0 } ?: b.createdAt
                    bookmarks.insertBookmark(
                        bookId = bookId,
                        chapter = b.chapter.toLong(),
                        charStart = b.charStart.toLong(),
                        charEnd = b.charEnd.toLong(),
                        quote = b.quote,
                        createdAt = b.createdAt,
                        uuid = uuid,
                        updatedAt = updatedAt,
                    )
                }
                for (b in plan.updates) {
                    bookmarks.applyImportedBookmark(
                        chapter = b.chapter.toLong(),
                        charStart = b.charStart.toLong(),
                        charEnd = b.charEnd.toLong(),
                        quote = b.quote,
                        createdAt = b.createdAt,
                        updatedAt = b.updatedAt,
                        uuid = b.uuid,
                        id = b.id,
                    )
                }
                for (d in plan.deletes) {
                    bookmarks.deleteBookmark(d.id)
                    deletedBookmarks.insertDeletedBookmark(d.uuid, bookId, d.deletedAt)
                }
            }
            Unit
        }

    suspend fun applyRevisionImport(bookId: Long, plan: RevisionMergePlan) =
        withContext(Dispatchers.IO) {
            db.transaction {
                for (r in plan.inserts) {
                    val uuid = r.uuid ?: newAnnotationUuid()
                    revisions.insertTextRevision(
                        bookId = bookId,
                        chapter = r.chapter.toLong(),
                        charStart = r.charStart.toLong(),
                        charEnd = r.charEnd.toLong(),
                        text = r.text,
                        originalText = r.originalText,
                        editedText = r.editedText,
                        styles = RevisionStyles.encode(
                            r.styles, r.editedStyles, r.blockKinds, r.editedBlocks, r.rowSources, r.editRange,
                        ),
                        delta = r.delta.toLong(),
                        groupId = r.groupId,
                        createdAt = r.createdAt,
                        updatedAt = r.updatedAt,
                        uuid = uuid,
                    )
                }
                for (r in plan.updates) {
                    val styles = RevisionStyles.encode(
                        r.styles, r.editedStyles, r.blockKinds, r.editedBlocks, r.rowSources, r.editRange,
                    )
                    revisions.applyImportedRevision(
                        chapter = r.chapter.toLong(),
                        charStart = r.charStart.toLong(),
                        charEnd = r.charEnd.toLong(),
                        text = r.text,
                        originalText = r.originalText,
                        editedText = r.editedText,
                        styles = styles,
                        delta = r.delta.toLong(),
                        groupId = r.groupId,
                        createdAt = r.createdAt,
                        updatedAt = r.updatedAt,
                        uuid = r.uuid,
                        id = r.id,
                    )
                }
                for (d in plan.deletes) {
                    revisions.deleteTextRevision(d.id)
                    deletedRevisions.insertDeletedRevision(d.uuid, bookId, d.deletedAt)
                }
            }
            Unit
        }

    // ---- 修订候选词典（schema v16；随包易混字词表） ----

    fun correctionDictionaryCount(): Long = corrections.countRules().executeAsOne()

    /** 种子一次写入一事务，避免老库升级时逐条提交拖慢开库。 */
    internal fun withDbTransaction(block: TransactionWithoutReturn.() -> Unit) = db.transaction(body = block)

    fun correctionDictionaryEntries(): List<CorrectionDictionaryEntry> =
        corrections.allRules().executeAsList().map {
            CorrectionDictionaryEntry(it.kind, it.wrong, it.correct, it.source, it.sort_order)
        }

    fun insertCorrectionDictionaryEntry(
        kind: String,
        wrong: String,
        correct: String,
        source: String,
        sortOrder: Long,
    ) = corrections.insertRule(kind, wrong, correct, source, sortOrder)

    internal fun deleteCorrectionDictionaryBySource(source: String) = corrections.deleteRulesBySource(source)

    // ---- 字体池（S34b；schema v5，F 系列加 hidden） ----

    suspend fun allFonts(): List<FontFace> = withContext(Dispatchers.IO) {
        fonts.allFonts().executeAsList().map { it.toFace() }
    }

    suspend fun fontById(id: Long): FontFace? = withContext(Dispatchers.IO) {
        fontByIdBlocking(id)
    }

    /** 同步版：供 WebView 同步字体加载线程直调（对齐旧 Room `byIdBlocking`）。 */
    fun fontByIdBlocking(id: Long): FontFace? =
        fonts.fontById(id).executeAsOneOrNull()?.toFace()

    /**
     * 批量 upsert（导入去重靠 (familyName, subfamily, source) 唯一索引：
     * 同风格重导即整行替换，对齐旧 Room `@Insert(REPLACE)`）。
     */
    suspend fun upsertFonts(faces: List<FontFace>) = withContext(Dispatchers.IO) {
        faces.forEach {
            fonts.upsertFont(
                familyName = it.familyName,
                displayName = it.displayName,
                subfamily = it.subfamily,
                weightClass = it.weightClass.toLong(),
                widthClass = it.widthClass.toLong(),
                source = it.source,
                path = it.path,
                lang = it.lang,
                hidden = if (it.hidden) 1L else 0L,
            )
        }
    }

    /** Room/SQLDelight 导入用：显式 id（`/fonts/{id}` 虚域引用，id 尽量延续）。 */
    suspend fun importFont(face: FontFace) = withContext(Dispatchers.IO) {
        fonts.importFont(
            id = face.id,
            familyName = face.familyName,
            displayName = face.displayName,
            subfamily = face.subfamily,
            weightClass = face.weightClass.toLong(),
            widthClass = face.widthClass.toLong(),
            source = face.source,
            path = face.path,
            lang = face.lang,
            hidden = if (face.hidden) 1L else 0L,
        )
    }

    suspend fun deleteFont(id: Long) = withContext(Dispatchers.IO) {
        deleteFontBlocking(id)
    }

    /** 同步版：字体文件丢失时清理残行（对齐旧 Room `delete` blocking）。 */
    fun deleteFontBlocking(id: Long) {
        fonts.deleteFont(id)
    }

    suspend fun deleteFontsByFamily(familyName: String) = withContext(Dispatchers.IO) {
        fonts.deleteByFamily(familyName)
    }

    /** F 系列：用户隐藏/取消隐藏（系统/导入通用；隐藏后不进选择器候选）。 */
    suspend fun setFontHidden(id: Long, hidden: Boolean) = withContext(Dispatchers.IO) {
        fonts.setHidden(if (hidden) 1L else 0L, id)
    }

    /** 老行补 OS/2 字重/宽度（原地改，不动 id——`/fonts/{id}` 已被书籍设置引用）。 */
    suspend fun setFontOs2Metrics(id: Long, weightClass: Int, widthClass: Int) = withContext(Dispatchers.IO) {
        fonts.setOs2Metrics(weightClass.toLong(), widthClass.toLong(), id)
    }

    /**
     * F 系列：系统字形落行（INSERT OR IGNORE 保 hidden + UPDATE 刷新 displayName，
     * 既有行本地化名也升级；
     * 调用方喂平台枚举（engine-skia `systemFontFaces`，族 + 字重名）；
     * [localizedNames] 为 macOS CoreText 本地化族名（F5 方案A，仅含 CJK 结果，
     * 键 = 原英文族名），非 mac 平台留空即写回族名，展示层回退族名本身）。
     */
    suspend fun syncSystemFonts(
        faces: List<SystemFontFace>,
        localizedNames: Map<String, String> = emptyMap(),
    ) = withContext(Dispatchers.IO) {
        syncSystemFamilyBlocking(faces, localizedNames)
        pruneMissingSystemFamiliesBlocking(faces.map { it.family.trim() }.filter { it.isNotEmpty() }.toSet())
    }

    /**
     * **逐族**落行（[syncSystemFonts] 的单族形式）：只对本族做 upsert + 改名残留清理，
     * **不做**「族不再存在」的全局删除（那需要全量枚举作参照，交给 [pruneMissingSystemFamilies]）。
     *
     * 逐族是字体扫描「抗抢占续跑 + 面板增量刷新」的前提（方案 §3.3）：每完成一族即进库，
     * 被抢占时已完成族保留；面板随每族完成重读列表。
     */
    suspend fun syncSystemFamily(
        faces: List<SystemFontFace>,
        localizedNames: Map<String, String> = emptyMap(),
    ) = withContext(Dispatchers.IO) { syncSystemFamilyBlocking(faces, localizedNames) }

    /** 全局陈旧清理：本次枚举里不存在的系统族（卸载/fontconfig 过滤掉的）删残行。**只删 source='system'**。 */
    suspend fun pruneMissingSystemFamilies(liveFamilies: Collection<String>) = withContext(Dispatchers.IO) {
        pruneMissingSystemFamiliesBlocking(liveFamilies.toSet())
    }

    private fun syncSystemFamilyBlocking(
        faces: List<SystemFontFace>,
        localizedNames: Map<String, String>,
    ) {
        val rows = faces.map { it.family.trim() to it.subfamily.trim() }
            .filter { (f, _) -> f.isNotEmpty() }
            .distinct()
        rows.forEach { (f, s) ->
            // 族级隐藏继承：族已有隐藏系统行时新字重行同 hidden（隐藏族不复活）。
            val familyHidden = fonts.anyHiddenSystemRow(f).executeAsOne() != 0L
            val display = localizedNames[f] ?: f
            fonts.syncSystemFont(
                familyName = f,
                displayName = display,
                subfamily = s,
                hidden = if (familyHidden) 1L else 0L,
            )
            // 既有行（INSERT OR IGNORE 未命中）也要刷新本地化名，不动 hidden/id。
            fonts.updateSystemDisplayName(
                displayName = display,
                familyName = f,
                subfamily = s,
            )
        }
        // 旧世代 subfamily='' 残留行：该族已枚举出字重行即过期，清掉——否则面板
        // 合并行首成员仍是残留行（displayName=族名），本地化名显示不出来。
        val familiesWithWeights = rows.filter { (_, s) -> s.isNotEmpty() }.map { (f, _) -> f }.toSet()
        if (familiesWithWeights.isNotEmpty()) {
            fonts.deleteStaleSystemRows(familiesWithWeights.toList())
        }
        // 字重改名残留：按族全量对账，不在本次枚举集合里的系统行删除
        // （英文→中文改名后旧英文行不再被命中，不清即一行双语）。
        // 空枚举（平台失败）不清库；只碰本次枚举到的族。
        // 注意顺序：新行 hidden 已在上面按族继承（旧行还在），先插后删。
        if (rows.isNotEmpty()) {
            rows.groupBy({ it.first }, { it.second }).forEach { (f, subs) ->
                fonts.deleteRenamedSystemRows(f, subs.distinct().ifEmpty { listOf("") })
            }
        }
    }

    /**
     * 整族级陈旧清理：本次全量枚举里**不存在**的族（卸载 / fontconfig 过滤掉的），
     * 其残留行必须删，否则面板列全表会把「早就不存在的字体」继续列给用户
     * （Linux 实测 2697 行 / 1322 族 vs 系统实际 178 族）。
     * 只删 `source='system'`（导入字体无枚举来源，绝不牵连）；空枚举短路（平台失败不清库）。
     */
    private fun pruneMissingSystemFamiliesBlocking(liveFamilies: Set<String>) {
        if (liveFamilies.isEmpty()) return
        val before = fonts.countSystemRows().executeAsOne()
        fonts.deleteSystemFontsNotIn(liveFamilies.toList())
        val pruned = before - fonts.countSystemRows().executeAsOne()
        if (pruned > 0) {
            Logger.i("Orilumn.Font", "pruned $pruned stale system font row(s) (families gone from platform enumeration)")
        }
    }


    // ---- 字体扫描指纹（P1） ----

    suspend fun fontScanState(): Pair<Long, Long>? = withContext(Dispatchers.IO) {
        fontScan.getState().executeAsOneOrNull()?.let { it.cacheSchemaVersion to it.familyHash }
    }

    suspend fun saveFontScanState(cacheSchemaVersion: Long, familyHash: Long, updatedAt: Long = System.currentTimeMillis()) =
        withContext(Dispatchers.IO) {
            fontScan.upsertState(cacheSchemaVersion, familyHash, updatedAt)
        }
    private fun orilumn.reader.db.Books.toBook(): Book = Book(
        id = id,
        title = title,
        author = author,
        filePath = filePath,
        addedAt = addedAt,
        coverPath = coverPath,
        readTime = readTime,
        sourceUid = sourceUid,
        derivedFromUid = derivedFromUid,
        // 数据库列沿用历史名 revisionSetHash，存独立导出的 edition-id。
        derivedEditionId = revisionSetHash,
        derivedFromBookId = derivedFromBookId,
    )

    /** 导入检查发现指纹后懒回填谱系（不做全库扫描）。 */
    suspend fun updateLineage(
        id: Long,
        sourceUid: String?,
        derivedFromUid: String?,
        derivedEditionId: String?,
        derivedFromBookId: Long?,
    ) = withContext(Dispatchers.IO) {
        books.updateLineage(sourceUid, derivedFromUid, derivedEditionId, derivedFromBookId, id)
    }

    private fun orilumn.reader.db.Reading_states.toState(): BookReadingState = BookReadingState(
        bookId = bookId,
        chapter = chapter.toInt(),
        target = target,
        progress = progress,
        locator = locator,
        updatedAt = updatedAt,
    )

    private fun orilumn.reader.db.Annotations.toAnnotation(): Annotation = Annotation(
        id = id,
        bookId = bookId,
        chapter = chapter.toInt(),
        charStart = charStart.toInt(),
        charEnd = charEnd.toInt(),
        kind = AnnotationKind.fromWire(kind),
        color = color?.toInt(),
        lineStyle = AnnotationLineStyle.fromWire(lineStyle),
        note = note,
        quote = quote,
        createdAt = createdAt,
        updatedAt = updatedAt,
        uuid = uuid,
        positionUnverified = positionUnverified != 0L,
    )

    private fun orilumn.reader.db.Text_revisions.toTextRevision(): TextRevision = TextRevision(
        id = id,
        bookId = bookId,
        chapter = chapter.toInt(),
        charStart = charStart.toInt(),
        charEnd = charEnd.toInt(),
        text = text,
        originalText = originalText,
        editedText = editedText,
        editRange = RevisionStyles.decodeEditRange(styles),
        styles = RevisionStyles.decode(styles),
        editedStyles = RevisionStyles.decodeEdited(styles),
        blockKinds = RevisionStyles.decodeBlocks(styles),
        editedBlocks = RevisionStyles.decodeEditedBlocks(styles),
        rowSources = RevisionStyles.decodeRowSources(styles),
        delta = delta.toInt(),
        groupId = groupId,
        createdAt = createdAt,
        updatedAt = updatedAt,
        uuid = uuid,
    )

    private fun orilumn.reader.db.Bookmarks.toBookmark(): Bookmark = Bookmark(
        id = id,
        bookId = bookId,
        chapter = chapter.toInt(),
        charStart = charStart.toInt(),
        charEnd = charEnd.toInt(),
        quote = quote,
        createdAt = createdAt,
        uuid = uuid,
        updatedAt = updatedAt,
    )

    private fun orilumn.reader.db.Font_faces.toFace(): FontFace = FontFace(
        id = id,
        familyName = familyName,
        displayName = displayName,
        subfamily = subfamily,
        weightClass = weightClass.toInt(),
        widthClass = widthClass.toInt(),
        source = source,
        path = path,
        lang = lang,
        hidden = hidden != 0L,
    )
}
