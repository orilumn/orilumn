package orilumn.reader.desktop

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.CalibreChapterSource
import orilumn.reader.data.annotation.DeletedAnnotation
import orilumn.reader.data.book.Book
import orilumn.reader.data.book.BookReadingState
import orilumn.reader.data.book.BookTag
import orilumn.reader.data.book.BookTagLink
import orilumn.reader.data.db.BookSort
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.epub.EpubResourceReader
import orilumn.reader.data.epub.ParsedAnnotationAttachment
import orilumn.reader.data.epub.ParsedAnnotationEntry
import orilumn.reader.data.font.FontLibrary
import orilumn.reader.db.OrilumnDb
import orilumn.reader.io.Logger
import orilumn.reader.ui.reader.ThemePreset
import orilumn.reader.ui.shelf.ShelfBook
import orilumn.reader.ui.shelf.ShelfBookTagLink
import orilumn.reader.ui.shelf.ShelfRepository
import orilumn.reader.ui.shelf.ShelfTag
import orilumn.reader.ui.shelf.ShelfSort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.Path.Companion.toPath
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties

/** S33 前的书目索引行（JSON）：仅导入期读取，导入后删除文件（见 [DesktopShelfStore.load]）。 */
@Serializable
data class DesktopBookEntry(
    val id: Long,
    val title: String,
    val author: String? = null,
    val filePath: String,
    val coverPath: String? = null,
    val addedAt: Long = 0L,
    val readTime: Long? = null,
)

@Serializable
private data class ShelfIndex(val nextId: Long = 1L, val books: List<DesktopBookEntry> = emptyList())

/** 阅读定位：章节下标 + 章内字符偏移（内存形态；落库形态见 locator 串）。 */
@Serializable
data class ReadingLocator(val chapter: Int = 0, val char: Int = 0, val atCover: Boolean = false)

/** 自定义阅读主题预设的桌面持久形态（与 shared-ui `ThemePreset` 同构）。 */
@Serializable
data class ThemePresetEntry(val label: String, val bg: String, val fg: String) {
    fun toPreset(): ThemePreset = ThemePreset(label, bg, fg)
}

private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

/** 跨进程书库变更轮询间隔：查一次 `PRAGMA data_version` 极轻，短间隔让远程导入尽快出现在书架。 */
private const val EXTERNAL_DB_POLL_MS = 500L

/**
 * 迁移脚本里 `ALTER TABLE ... ADD COLUMN` 加过的列（表 / 列名 / 补齐用的 DDL）。
 *
 * 只用于历史漂移自愈：版本号盖过头、迁移没跑过的库，插入时才会撞「no column named …」。
 * 以后新增「加列」的迁移，这里要同步补一条（DDL 必须与对应 `.sqm` 等价）。
 */
private val AddedColumns = listOf(
    AddedColumn("books", "coverPath", "ALTER TABLE books ADD COLUMN coverPath TEXT;"),
    AddedColumn("books", "readTime", "ALTER TABLE books ADD COLUMN readTime INTEGER;"),
    AddedColumn(
        "font_faces",
        "hidden",
        "ALTER TABLE font_faces ADD COLUMN hidden INTEGER NOT NULL DEFAULT 0;",
    ),
    AddedColumn("annotations", "lineStyle", "ALTER TABLE annotations ADD COLUMN lineStyle TEXT;"),
    AddedColumn("annotations", "quote", "ALTER TABLE annotations ADD COLUMN quote TEXT;"),
    AddedColumn("annotations", "uuid", "ALTER TABLE annotations ADD COLUMN uuid TEXT;"),
    AddedColumn(
        "annotations",
        "positionUnverified",
        "ALTER TABLE annotations ADD COLUMN positionUnverified INTEGER NOT NULL DEFAULT 0;",
    ),
    AddedColumn("bookmarks", "uuid", "ALTER TABLE bookmarks ADD COLUMN uuid TEXT;"),
    AddedColumn(
        "bookmarks",
        "updatedAt",
        "ALTER TABLE bookmarks ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0;",
    ),
    AddedColumn("text_revisions", "uuid", "ALTER TABLE text_revisions ADD COLUMN uuid TEXT;"),
    // v26 的绑定补齐列（批注同步用）：漏登记时旧库盖章过头会撞「no column named libraryId」。
    AddedColumn("book_source_links", "libraryId", "ALTER TABLE book_source_links ADD COLUMN libraryId TEXT;"),
    AddedColumn("book_source_links", "remoteBookId", "ALTER TABLE book_source_links ADD COLUMN remoteBookId TEXT;"),
    // v17 / v18 的字体宽度与字重列：历史上漏登记，旧库盖章过头时会撞「no column named weightClass」。
    AddedColumn(
        "font_faces",
        "weightClass",
        "ALTER TABLE font_faces ADD COLUMN weightClass INTEGER NOT NULL DEFAULT 0;",
    ),
    AddedColumn(
        "font_faces",
        "widthClass",
        "ALTER TABLE font_faces ADD COLUMN widthClass INTEGER NOT NULL DEFAULT 0;",
    ),
    // v28 派生谱系列（27.sqm）：漏登记时旧库盖章过头会撞「no such column: books.sourceUid」。
    AddedColumn("books", "sourceUid", "ALTER TABLE books ADD COLUMN sourceUid TEXT;"),
    AddedColumn("books", "derivedFromUid", "ALTER TABLE books ADD COLUMN derivedFromUid TEXT;"),
    AddedColumn("books", "revisionSetHash", "ALTER TABLE books ADD COLUMN revisionSetHash TEXT;"),
    AddedColumn("books", "derivedFromBookId", "ALTER TABLE books ADD COLUMN derivedFromBookId INTEGER;"),
)

private data class AddedColumn(val table: String, val column: String, val ddl: String)

/**
 * S33 桌面书架仓储：SQLDelight 实现 shared-ui [ShelfRepository]。
 *
 * 书目索引由 S32 的 `shelf.json` 迁入 `orilumn.db`（[load] 时一次性导入并删文件，
 * id 延续以保进度关联）；轻量偏好与主题预设仍走文件（非关系数据）。
 */
class DesktopShelfStore(root: File) : ShelfRepository, orilumn.reader.data.revision.TextRevisionStore {
    private val dbFile = File(root, "orilumn.db")
    private val legacyIndex = File(root, "shelf.json")
    private val progressDir = File(root, "progress")
    private val prefsFile = File(root, "prefs.properties")

    private val mutex = Mutex()
    private var db: LibraryDb? = null
    private var fontLibrary: FontLibrary? = null

    /**
     * 跨进程书库变更信号：桌面网络服务在独立后台进程里写入同一份 `orilumn.db`，
     * SQLDelight 的查询流只监听本进程连接，收不到那边的提交。这里单开一条连接轮询
     * `PRAGMA data_version`（别的连接每次提交都会让它递增），有新提交就重订阅查询流。
     * 只在书架等界面收集书目流时存活。
     */
    private val watchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val externalDbChanges: SharedFlow<Unit> by lazy {
        flow {
            var conn: Connection? = null
            try {
                var last: Long? = null
                while (true) {
                    try {
                        if (conn == null) {
                            conn = DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}")
                        }
                        val version = readDataVersion(conn!!)
                        if (last == null) {
                            last = version
                            emit(Unit)
                        } else if (version != last) {
                            last = version
                            emit(Unit)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        runCatching { conn?.close() }
                        conn = null
                    }
                    delay(EXTERNAL_DB_POLL_MS)
                }
            } finally {
                runCatching { conn?.close() }
            }
        }.shareIn(watchScope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 0), replay = 1)
    }

    private fun readDataVersion(conn: Connection): Long =
        conn.createStatement().use { st ->
            st.executeQuery("PRAGMA data_version;").use { rs ->
                if (rs.next()) rs.getLong(1) else 0L
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> refreshOnExternalDbChange(observe: () -> Flow<T>): Flow<T> =
        externalDbChanges
            .flatMapLatest { observe() }
            .distinctUntilChanged()

    private fun requireDb(): LibraryDb = checkNotNull(db) { "DesktopShelfStore.load() 尚未调用" }

    /** F4b 共享字体库（`~/.orilumn/fonts`，首版只读：系统枚举 + 隐藏可用，导入后续加法）。 */
    fun fontLibrary(): FontLibrary = checkNotNull(fontLibrary) { "DesktopShelfStore.load() 尚未调用" }

    suspend fun load() {
        var openedNow = false
        val library = mutex.withLock {
            db ?: openDb().also { db = it; openedNow = true }
        }
        if (openedNow) {
            // 迁移 22→v23 配套动作：存量批注回填 uuid（幂等；新库无缺行即返）。
            library.backfillMissingAnnotationUuids()
        }
        if (fontLibrary == null) {
            fontLibrary = FontLibrary(
                db = library,
                fs = okio.FileSystem.SYSTEM,
                fontsDir = DesktopPaths.fontsDir.absolutePath.toPath(),
            )
        }
        importLegacyIndexIfNeeded(library)
        importLegacyProgressIfNeeded(library)
    }

    private fun openDb(): LibraryDb {
        dbFile.parentFile.mkdirs()
        val fresh = !dbFile.exists()
        // 文件库不能用默认驱动参数（「导入图书报 database is locked」的真因）：
        // SQLDelight 2.4 的 JdbcSqliteDriver 对**文件**库选 ThreadedConnectionManager ——
        // **每条线程一条 JDBC 连接**（不是共有一条）。于是字体扫描批量写 font_faces 与
        // 导入回填封面（updateBook）各在自己线程/连接上写同一个文件。默认参数下只能干等
        // xerial 自带的 3s：等不到就抛 SQLITE_BUSY，界面报「数据库被锁定」（字体扫描那边
        // 持锁稍久、或查表时正撞上提交，3s 就不够）。
        // 对策两条都必须在**建连接时**下发（busy_timeout 是每条连接自己的设置，
        // 开库后 execute 一次只作用于当前那条）：
        // - journal_mode=WAL：读写互不阻塞，写只跟写抢；
        // - busy_timeout=5s：写写相撞时排队等待，而不是干等到 3s 就失败。
        // 实测 Properties 会被 ThreadedConnectionManager 的每条新连接继承（PRAGMA 回读一致）。
        val driverProps = Properties().apply {
            setProperty("journal_mode", "WAL")
            setProperty("busy_timeout", "5000")
            setProperty("synchronous", "NORMAL")
        }
        val driver = JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}", driverProps)
        val current = OrilumnDb.Schema.version
        if (fresh) {
            OrilumnDb.Schema.create(driver)
            // 建库即盖章：JdbcSqliteDriver 不像 Android helper 自动维护 user_version，
            // 不盖则库永为 0，后续迁移的 `old in 1 until current` 永远跳过（F 系列真实故障）。
            runCatching { driver.execute(null, "PRAGMA user_version = $current;", 0) }
        } else {
            val old = runCatching {
                driver.executeQuery(
                    null,
                    "PRAGMA user_version;",
                    { cursor ->
                        QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L)
                    },
                    0,
                ) { }.value
            }.getOrDefault(0L)
            if (old == 0L) {
                // 遗留无版本库（旧版 create 未盖章）：字体表查漏补缺后盖章。
                repairUnversionedFontTable(driver)
                runCatching { driver.execute(null, "PRAGMA user_version = $current;", 0) }
            } else if (old in 1 until current) {
                if (allTablesPresent(driver)) {
                    // 表齐但版本落后：上一次 `migrate` 其实已把表建出来，只是没盖章（旧 openDb 只在
                    // 建库分支盖章）。此时再跑迁移必撞 "table ... already exists"，直接盖章即自愈。
                    Logger.w(TAG, "db drift healed: tables complete but user_version=$old, stamp -> $current")
                } else {
                    OrilumnDb.Schema.migrate(driver, old, current)
                }
                // **迁移后必须自己盖章**：JdbcSqliteDriver 不像 Android helper 自动维护
                // `user_version`，漏盖则库版本永远停在 old，**每次启动都重跑迁移**，
                // 第一次之后必然撞 "table ... already exists" 并炸掉整个启动（G 系列故障）。
                runCatching { driver.execute(null, "PRAGMA user_version = $current;", 0) }
            }
        }
        // 版本号对得上不代表列对得上：历史上「表齐就盖章」的自愈会把版本号盖过头，
        // 迁移里 ADD COLUMN 的那几列就此漏掉，直到插入 / 更新时才炸（批注「保存失败」即此）。
        // 每次开库按表核对一遍列，缺哪列补哪列；列齐时只是几条 PRAGMA 空查。
        repairMissingColumns(driver)
        return LibraryDb(OrilumnDb(driver))
    }

    /**
     * 迁移里加过的列：表在、列缺就补（见 [openDb] 注释）。表本身没有时不动——
     * 那是建库 / 迁移分支的活，往不存在的表上加列只会报错。
     */
    private fun repairMissingColumns(driver: JdbcSqliteDriver) {
        fun columnsOf(table: String): Set<String> = runCatching {
            driver.executeQuery(
                null,
                "PRAGMA table_info($table);",
                { cursor ->
                    QueryResult.Value(buildSet { while (cursor.next().value) add(cursor.getString(1) ?: "") })
                },
                0,
            ) { }.value
        }.getOrDefault(emptySet())

        val present = HashMap<String, Set<String>>()
        for (added in AddedColumns) {
            val columns = present.getOrPut(added.table) { columnsOf(added.table) }
            if (columns.isEmpty() || added.column in columns) continue
            Logger.w(TAG, "db drift healed: ${added.table}.${added.column} missing, add it")
            runCatching { driver.execute(null, added.ddl, 0) }
        }
    }

    /**
     * 库里是否已具备**全部**已知表（按 `sqlite_master` 查名）。
     *
     * 只用于识别「表已建齐、user_version 却没跟上」的历史漂移（见 [openDb] 注释）。
     * 列完整性不在这里判：列是另一档漂移，统一由 [repairMissingColumns] 每次开库核对。
     */
    private fun allTablesPresent(driver: JdbcSqliteDriver): Boolean {
        val present = runCatching {
            driver.executeQuery(
                null,
                "SELECT name FROM sqlite_master WHERE type = 'table';",
                { cursor ->
                    QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getString(0) ?: "") })
                },
                0,
            ) { }.value
        }.getOrDefault(emptyList())
        return present.containsAll(OrilumnDb.allTableNames())
    }

    /**
     * 无版本库的字体表修复（F 系列）：v3 时代无 font_faces 即建（含唯一索引，对齐 3.sqm），
     * v4 时代缺 hidden 列即加（对齐 4.sqm）。其他表不动（书目/进度口径未变）。
     */
    private fun repairUnversionedFontTable(driver: JdbcSqliteDriver) {
        fun columnsOf(table: String): List<String> = runCatching {
            driver.executeQuery(
                null,
                "PRAGMA table_info($table);",
                { cursor ->
                    QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getString(1) ?: "") })
                },
                0,
            ) { }.value
        }.getOrDefault(emptyList())
        if (columnsOf("font_faces").isEmpty()) {
            runCatching {
                driver.execute(
                    null,
                    "CREATE TABLE font_faces(id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "familyName TEXT NOT NULL, displayName TEXT NOT NULL, subfamily TEXT NOT NULL DEFAULT '', " +
                        "source TEXT NOT NULL, path TEXT, lang TEXT NOT NULL, " +
                        "hidden INTEGER NOT NULL DEFAULT 0);",
                    0,
                )
                driver.execute(
                    null,
                    "CREATE UNIQUE INDEX index_font_faces_familyName_subfamily_source " +
                        "ON font_faces(familyName, subfamily, source);",
                    0,
                )
            }
        } else if ("hidden" !in columnsOf("font_faces")) {
            runCatching {
                driver.execute(null, "ALTER TABLE font_faces ADD COLUMN hidden INTEGER NOT NULL DEFAULT 0;", 0)
            }
        }
    }

    /** S32 JSON 索引一次性导入（id 延续），随后删除旧文件。 */
    private suspend fun importLegacyIndexIfNeeded(library: LibraryDb) {
        if (!legacyIndex.isFile) return
        val entries = runCatching {
            json.decodeFromString(ShelfIndex.serializer(), legacyIndex.readText()).books
        }.getOrDefault(emptyList())
        for (e in entries) {
            library.importBook(
                Book(
                    id = e.id,
                    title = e.title,
                    author = e.author,
                    filePath = e.filePath,
                    addedAt = e.addedAt,
                    coverPath = e.coverPath,
                    readTime = e.readTime,
                ),
            )
        }
        runCatching { legacyIndex.delete() }
    }

    override fun books(sort: ShelfSort): Flow<List<ShelfBook>> =
        refreshOnExternalDbChange {
            requireDb().observeBooks(
                when (sort) {
                    ShelfSort.Added -> BookSort.Added
                    ShelfSort.Read -> BookSort.Read
                    ShelfSort.Name -> BookSort.Name
                },
            ).map { list -> list.map { it.toShelf() } }
        }

    override fun tags(): Flow<List<ShelfTag>> =
        refreshOnExternalDbChange {
            requireDb().observeBookTags().map { list -> list.map { it.toShelf() } }
        }

    override fun bookTagLinks(): Flow<List<ShelfBookTagLink>> =
        refreshOnExternalDbChange {
            requireDb().observeBookTagLinks().map { list -> list.map { it.toShelf() } }
        }

    override suspend fun createTag(name: String): ShelfTag = requireDb().createBookTag(name).toShelf()

    override suspend fun renameTag(id: Long, name: String) {
        requireDb().renameBookTag(id, name)
    }

    override suspend fun deleteTag(id: Long) = requireDb().deleteBookTag(id)

    override suspend fun replaceBookTags(bookId: Long, tagIds: Set<Long>) =
        requireDb().replaceBookTags(bookId, tagIds)

    override fun bookSources(): Flow<List<orilumn.reader.data.source.BookSource>> =
        requireDb().observeBookSources()

    override suspend fun createBookSource(
        name: String,
        url: String,
        username: String?,
        password: String?,
    ): orilumn.reader.data.source.BookSource =
        requireDb().createBookSource(name, url, username, password)

    override suspend fun updateBookSource(
        id: Long,
        name: String,
        url: String,
        username: String?,
        password: String?,
    ) = requireDb().updateBookSource(id, name, url, username, password)

    override suspend fun deleteBookSource(id: Long) = requireDb().deleteBookSource(id)

    override suspend fun updateSourceLastFeed(sourceId: Long, url: String) =
        requireDb().updateSourceLastFeed(sourceId, url)

    override fun observeSourceRemoteIds(sourceId: Long): Flow<Set<String>> =
        requireDb().observeSourceRemoteIds(sourceId)

    override suspend fun recordSourceLink(
        bookId: Long,
        sourceId: Long,
        remoteId: String,
        format: String?,
        libraryId: String?,
        remoteBookId: String?,
    ) = requireDb().recordSourceLink(bookId, sourceId, remoteId, format, libraryId, remoteBookId)

    override suspend fun allBooks(): List<ShelfBook> = requireDb().allBooks().map { it.toShelf() }

    suspend fun getEntry(id: Long): Book? = requireDb().getBook(id)

    /** 新增书目并返回条目（调用方先把文件拷入书库目录）。 */
    suspend fun addBook(title: String, author: String?, filePath: String, coverPath: String?): Book =
        requireDb().let { library ->
            val id = library.addBook(title, author, filePath, coverPath, System.currentTimeMillis())
            checkNotNull(library.getBook(id))
        }

    /** 整行更新书目（同一本书替换文件时沿用原记录 id 与进度/标签等关联）。 */
    suspend fun updateBook(book: Book) = requireDb().updateBook(book)

    suspend fun updateLineage(
        id: Long,
        sourceUid: String?,
        derivedFromUid: String?,
        derivedEditionId: String?,
        derivedFromBookId: Long?,
    ) = requireDb().updateLineage(id, sourceUid, derivedFromUid, derivedEditionId, derivedFromBookId)

    suspend fun updateCover(id: Long, coverPath: String) {
        val library = requireDb()
        library.getBook(id)?.let { library.updateBook(it.copy(coverPath = coverPath)) }
    }

    override suspend fun delete(id: Long) {
        val entry = requireDb().getBook(id) ?: return
        requireDb().removeBookAndData(id)
        withContext(Dispatchers.IO) {
            runCatching { File(entry.filePath).delete() }
            entry.coverPath?.let { cover ->
                runCatching { File(cover).delete() }
                DesktopPaths.coverThumb(cover)?.let { runCatching { it.delete() } }
            }
            runCatching { File(progressDir, "$id.json").delete() }
            // 书条目已删，只按书 id 存的结构/分页磁盘缓存再无用处：一并清，不留孤儿目录。
            runCatching { File(DesktopPaths.cacheDir, "structure/book_$id").deleteRecursively() }
            runCatching { File(DesktopPaths.cacheDir, "pagination/book_$id").deleteRecursively() }
        }
    }

    override suspend fun touchRead(id: Long) {
        requireDb().touchRead(id, System.currentTimeMillis())
    }

    suspend fun saveProgress(id: Long, locator: ReadingLocator) {
        // S34a：定位落 `reading_states` 表；locator 串格式见共享编解码
        // [orilumn.reader.data.read.ReadingLocatorCodec]（写 `chapter:char`）。
        requireDb().saveReadingState(
            BookReadingState(
                bookId = id,
                chapter = locator.chapter,
                progress = 0.0,
                locator = orilumn.reader.data.read.ReadingLocatorCodec.encode(
                    locator.chapter,
                    locator.char,
                    locator.atCover,
                ),
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun loadProgress(id: Long): ReadingLocator? {
        val state = requireDb().readingState(id) ?: return null
        val (chapter, char) = orilumn.reader.data.read.ReadingLocatorCodec.decode(state.locator)
            ?: return ReadingLocator(state.chapter, 0, atCover = orilumn.reader.data.read.ReadingLocatorCodec.decodeAtCover(state.locator))
        return ReadingLocator(
            chapter,
            char,
            atCover = orilumn.reader.data.read.ReadingLocatorCodec.decodeAtCover(state.locator),
        )
    }

    // ---- 文本标注（schema v9；桌面宿主只做转发，CRUD 语义在 LibraryDb） ----

    suspend fun annotationsForChapter(bookId: Long, chapter: Int): List<Annotation> =
        requireDb().annotationsForChapter(bookId, chapter)

    suspend fun annotationsForBook(bookId: Long): List<Annotation> =
        requireDb().annotationsForBook(bookId)

    suspend fun addAnnotation(annotation: Annotation): Annotation = requireDb().addAnnotation(annotation)

    suspend fun updateAnnotation(annotation: Annotation) = requireDb().updateAnnotation(annotation)

    suspend fun deleteAnnotation(id: Long) = requireDb().deleteAnnotation(id)

    suspend fun backfillAnnotationQuote(id: Long, quote: String) = requireDb().backfillAnnotationQuote(id, quote)

    suspend fun deletedAnnotationsForBook(bookId: Long): List<DeletedAnnotation> =
        requireDb().deletedAnnotationsForBook(bookId)

    /** 书内附件读回（P2）：开书查附件、合并笔记/书签/修订/设置写库；无附件或失败回 null，不阻塞开书。返回解析出的附件（宿主缓存条目供进章核对）。合并阶段不做章投影。 */
    suspend fun importAnnotationsFromAttachment(
        bookId: Long,
        reader: EpubResourceReader,
        bookSettingsStore: orilumn.reader.data.settings.BookSettingsStore? = null,
    ): ParsedAnnotationAttachment? =
        orilumn.reader.data.annotation.importAnnotationsFromAttachment(
            requireDb(), bookId, reader, bookSettingsStore,
        )

    /** 导入成功后立即合并书内附件；失败抛给调用方（导入照常保留，开书读回兜底重试）。 */
    suspend fun importAnnotationsFromAttachmentAfterImport(
        bookId: Long,
        filePath: String,
        settingsDir: String,
    ): ParsedAnnotationAttachment? =
        orilumn.reader.engine.epub.BookAttachmentImporter.importIntoBook(requireDb(), bookId, filePath, settingsDir)

    /** Calibre 批注导入（P4-4）：只读互通、绝不回写；source 供引擎侧定位（原书空间）。回落库条数，失败/无附件回 0。 */
    suspend fun importCalibreAnnotations(bookId: Long, reader: EpubResourceReader, source: CalibreChapterSource): Int =
        orilumn.reader.data.annotation.importCalibreAnnotations(requireDb(), bookId, reader, source)

    /** 批注同步目标（P5-3）：身份齐备的绑定 + 书库源配置；null = 同步入口不可用。 */
    suspend fun annotationSyncTarget(bookId: Long): orilumn.reader.data.db.AnnotationSyncTarget? =
        requireDb().annotationSyncTarget(bookId)

    /**
     * 批注同步（P5-3）：从内容服务器拉取批注并并入本地库（只读导入，不回写服务器）。
     * 章定位由调用方（宿主 + 引擎侧章源）提供；结果文案直接给 UI。
     */
    suspend fun syncCalibreAnnotations(
        bookId: Long,
        chapterSource: CalibreChapterSource,
    ): orilumn.reader.data.annotation.CalibreSyncOutcome =
        orilumn.reader.data.annotation.syncCalibreAnnotations(requireDb(), bookId, chapterSource)

    /** 进章核对（P2，可行性分析 §3.2.1）：导入笔记区间与本章文本对不上时重定位写回；回 true = 区间有动。 */
    suspend fun verifyChapterAnnotationPositions(
        bookId: Long,
        chapter: Int,
        chapterText: String,
        entries: List<ParsedAnnotationEntry>,
        seamSpaceOffsets: IntArray = IntArray(0),
    ): Boolean = orilumn.reader.data.annotation.verifyChapterAnnotationPositions(
        requireDb(), bookId, chapter, chapterText, entries, seamSpaceOffsets,
    )

    // ---- 正文修订（与平板同一共享表；方案 §8.9 第 1 步） ----

    override suspend fun textRevisionsForChapter(bookId: Long, chapter: Int) =
        requireDb().textRevisionsForChapter(bookId, chapter)

    override suspend fun textRevisionsForBook(bookId: Long) =
        requireDb().textRevisionsForBook(bookId)

    override suspend fun replaceTextRevisions(
        deletedIds: List<Long>,
        inserted: List<orilumn.reader.data.revision.TextRevision>,
    ) = requireDb().replaceTextRevisions(deletedIds, inserted)

    override suspend fun fillLegacyRevisionSnapshot(id: Long, originalText: String, editedText: String) =
        requireDb().fillLegacyRevisionSnapshot(id, originalText, editedText)

    override suspend fun deleteTextRevision(id: Long) = requireDb().deleteTextRevision(id)

    override suspend fun deleteTextRevisionsForBook(bookId: Long) =
        requireDb().deleteTextRevisionsForBook(bookId)

    // ---- 书签（schema v15；桌面宿主只做转发，CRUD 语义在 LibraryDb） ----

    suspend fun bookmarksForBook(bookId: Long): List<orilumn.reader.data.bookmark.Bookmark> =
        requireDb().bookmarksForBook(bookId)

    suspend fun addBookmark(bookmark: orilumn.reader.data.bookmark.Bookmark) =
        requireDb().addBookmark(bookmark)

    suspend fun deleteBookmark(id: Long) = requireDb().deleteBookmark(id)

    // ---- 书签 / 修订读回（schema v27） ----

    suspend fun deletedBookmarksForBook(bookId: Long) = requireDb().deletedBookmarksForBook(bookId)

    suspend fun deletedRevisionsForBook(bookId: Long) = requireDb().deletedRevisionsForBook(bookId)

    suspend fun recordImportedAttachment(bookId: Long, fingerprint: String) =
        requireDb().recordImportedAttachment(bookId, fingerprint)

    suspend fun applyBookmarkImport(
        bookId: Long,
        plan: orilumn.reader.data.annotation.BookmarkMergePlan,
    ) = requireDb().applyBookmarkImport(bookId, plan)

    suspend fun applyRevisionImport(
        bookId: Long,
        plan: orilumn.reader.data.annotation.RevisionMergePlan,
    ) = requireDb().applyRevisionImport(bookId, plan)

    /** S32 `progress/{id}.json` 一次性导入，随后逐个删除旧文件。 */
    private suspend fun importLegacyProgressIfNeeded(library: LibraryDb) {
        if (!progressDir.isDirectory) return
        val files = progressDir.listFiles { f -> f.isFile && f.extension == "json" } ?: return
        for (f in files) {
            val id = f.nameWithoutExtension.toLongOrNull() ?: continue
            val locator = runCatching {
                json.decodeFromString(ReadingLocator.serializer(), f.readText())
            }.getOrNull() ?: continue
            // 只有库中仍有该书才导入（删书残留的进度不复活）。
            if (library.getBook(id) == null) continue
            library.saveReadingState(
                BookReadingState(
                    bookId = id,
                    chapter = locator.chapter,
                    progress = 0.0,
                    locator = orilumn.reader.data.read.ReadingLocatorCodec.encode(
                        locator.chapter,
                        locator.char,
                        locator.atCover,
                    ),
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            runCatching { f.delete() }
        }
    }

    // ---- 轻量偏好（书架排序/视图；对齐 Android SharedPreferences 语义） ----

    fun loadPref(key: String, default: String): String = runCatching {
        if (!prefsFile.isFile) return default
        // 与 savePref 共用同一把锁：读到写了一半的文件会整份偏好丢失（Properties.load 直接抛）。
        synchronized(prefsFile) {
            val props = java.util.Properties().also { p ->
                prefsFile.inputStream().use { p.load(it) }
            }
            props.getProperty(key)?.takeIf { it.isNotEmpty() } ?: default
        }
    }.getOrDefault(default)

    fun savePref(key: String, value: String) {
        // 多个入口会写同一个 properties 文件（设置/主题在 IO 线程，窗口几何在防抖协程与关窗时），
        // 读-改-写必须互斥，否则并发写会截断彼此的内容。
        runCatching {
            synchronized(prefsFile) {
                val props = java.util.Properties()
                if (prefsFile.isFile) prefsFile.inputStream().use { props.load(it) }
                props.setProperty(key, value)
                prefsFile.parentFile.mkdirs()
                prefsFile.outputStream().use { props.store(it, null) }
            }
        }
    }

    // ---- 自定义主题预设（设置面板 S29 的保存/删除，桌面持久化） ----
    //
    // 与平板同形：键值存储、key `theme_presets`、值 [{label,bg,fg}] JSON 数组
    // （去重/合并逻辑在共享 `ReaderThemeMath`，此处只做读写）；旧
    // `settings/custom_themes.json` 一次性迁入后删除。

    suspend fun loadThemes(): List<ThemePreset> = withContext(Dispatchers.IO) {
        migrateThemesIfNeeded()
        decodeThemes(loadPref(KEY_THEMES, "[]"))
    }

    suspend fun saveTheme(preset: ThemePreset) {
        withContext(Dispatchers.IO) {
            val cur = decodeThemes(loadPref(KEY_THEMES, "[]"))
                .filterNot { it.bg == preset.bg && it.fg == preset.fg } + preset
            savePref(KEY_THEMES, encodeThemes(cur))
        }
    }

    suspend fun deleteTheme(preset: ThemePreset) {
        withContext(Dispatchers.IO) {
            savePref(
                KEY_THEMES,
                encodeThemes(decodeThemes(loadPref(KEY_THEMES, "[]"))
                    .filterNot { it.bg == preset.bg && it.fg == preset.fg }),
            )
        }
    }

    private fun decodeThemes(text: String): List<ThemePreset> = runCatching {
        json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(ThemePresetEntry.serializer()),
            text.ifBlank { "[]" },
        ).map { it.toPreset() }
    }.getOrDefault(emptyList())

    private fun encodeThemes(list: List<ThemePreset>): String = json.encodeToString(
        kotlinx.serialization.builtins.ListSerializer(ThemePresetEntry.serializer()),
        list.map { ThemePresetEntry(it.label, it.bg, it.fg) },
    )

    private fun migrateThemesIfNeeded() {
        if (loadPref(KEY_THEMES, "").isNotEmpty()) return
        val f = File(progressDir.parentFile, "settings/custom_themes.json")
        if (!f.isFile) return
        val migrated = decodeThemes(runCatching { f.readText() }.getOrDefault("[]"))
        if (migrated.isNotEmpty()) savePref(KEY_THEMES, encodeThemes(migrated))
        runCatching { f.delete() }
    }

    private companion object {
        const val TAG = "Orilumn.Shelf"
        /** 自定义主题预设的键值键（与平板 SharedPreferences 同 key、同 schema）。 */
        const val KEY_THEMES = "theme_presets"
    }

    // ---- 内部 ----

    private fun atomicWrite(f: File, text: String) {
        f.parentFile.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    private fun Book.toShelf(): ShelfBook = ShelfBook(
        id = id,
        title = title,
        author = author,
        filePath = filePath,
        addedAt = addedAt,
        coverRef = coverPath,
        readTime = readTime,
        sourceUid = sourceUid,
        derivedFromUid = derivedFromUid,
        derivedEditionId = derivedEditionId,
    )

    private fun BookTag.toShelf(): ShelfTag = ShelfTag(id = id, name = name)

    private fun BookTagLink.toShelf(): ShelfBookTagLink = ShelfBookTagLink(bookId = bookId, tagId = tagId)
}
