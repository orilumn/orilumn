package orilumn.reader.desktop

import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.PaginationCacheStore
import orilumn.reader.engine.skia.DrawLine
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * S32 桌面管线冒烟：真书（仓库自带 EPUB）走完整阅读管线
 * （解析→级联→盒子→Skia 断行→分页→DrawLine→翻页→进度存档），JVM 直跑。
 */
class DesktopReaderHostTest {

    /** 语料目录扫描：换书不再炸测试（P5-c 真书语料）。 */
    private fun sampleBooks(): List<File> {
        val dir = File("../books")
        val all = dir.listFiles { f -> f.isFile && f.name.endsWith(".epub", ignoreCase = true) }
            ?.sortedBy { it.name } ?: emptyList()
        org.junit.Assume.assumeTrue("无语料跳过真书测试：${dir.absolutePath}", all.isNotEmpty())
        return all
    }

    private fun sampleBook(): File = sampleBooks().first()

    private fun tmpRoot(): File = Files.createTempDirectory("orilumn-desktop-test").toFile()

    @Test
    fun openPaginateFlipAndProgressRoundTrip() = kotlinx.coroutines.runBlocking {
        val root = tmpRoot()
        val store = DesktopShelfStore(root)
        store.load()
        val entry = store.addBook("Kotlin in Action", null, sampleBook().absolutePath, null)

        val host = DesktopReaderHost(
            bookFile = entry.filePath,
            bookId = entry.id,
            store = store,
            settings = ReaderSettings.DEFAULT,
            density = 1f,
            viewportW = 760,
            viewportH = 1000,
            fontLibrary = store.fontLibrary(),
        )
        try {
            val start = withContext(Dispatchers.Default) { host.open() }
            assertNotNull("首开应落位", start)
            assertTrue("书名非空", host.title().isNotBlank())
            val pos = start!!
            assertTrue("首章应有页", host.pageCount(pos.chapter) > 0)

            val lines = host.pageLines(pos)
            assertNotNull("首屏行窗口非空", lines)
            // P1-2: 首章可能是纯空白封面（svg cover 归一化后零行）→ 空页零绘制行；
            // 有行时不断言行带几何。
            for (l in lines!!) {
                assertTrue("行高为正：$l", l.yBottom > l.yTop)
                assertTrue("行带不越界：$l", l.yTop >= 0 && l.yBottom <= 1100)
            }
            assertEquals(
                "行带应严格递增",
                lines.map { it.yTop },
                lines.map { it.yTop }.sorted(),
            )

            val fwd = requireNotNull(withContext(Dispatchers.Default) { host.adjacent(pos, 1) }) { "应能下翻" }
            val back = requireNotNull(withContext(Dispatchers.Default) { host.adjacent(fwd, -1) }) { "应能回翻" }
            assertEquals("回翻应回到首屏", pos.slice.firstLine, back.slice.firstLine)

            val frac = host.pageProgress(fwd)
            assertTrue("进度在 0..1：$frac", frac in 0.0..1.0)

            host.onSaveProgress(fwd)
            // onSaveProgress 是 fire-and-forget，轮询等落盘。
            var locator: ReadingLocator? = null
            repeat(50) {
                locator = store.loadProgress(entry.id)
                if (locator != null) return@repeat
                kotlinx.coroutines.delay(100)
            }
            assertNotNull("进度应落盘", locator)
            assertEquals(fwd.chapter, locator!!.chapter)
            assertEquals(fwd.slice.charStart, locator!!.char)
        } finally {
            host.close()
        }
    }

    @Test
    fun listMarkersAndXLeftReachDrawLines() = kotlinx.coroutines.runBlocking {
        // P3/P5-c：语料内列表叶要有水平偏移 xLeft>0（≈ul 2em 缩进）、列表首行要携带 marker、
        // 代码行要落到等宽栈（monospace）——与平板绘制语义同一标的。信号在语料并集上找，
        // 单本书缺某信号不算失败（换书自由）。
        var seenXLeft = false
        var markerLine: DrawLine? = null
        var seenMono = false
        for (book in sampleBooks()) {
            if (seenXLeft && markerLine != null && seenMono) break
            val root = tmpRoot()
            val store = DesktopShelfStore(root)
            store.load()
            val entry = store.addBook(book.nameWithoutExtension, null, book.absolutePath, null)
            val host = DesktopReaderHost(
                bookFile = entry.filePath,
                bookId = entry.id,
                store = store,
                settings = ReaderSettings.DEFAULT,
                density = 1f,
                viewportW = 760,
                viewportH = 1000,
            fontLibrary = store.fontLibrary(),
            )
            try {
                var pos = requireNotNull(host.open())
                var hops = 0
                while (hops < 40 && !(seenXLeft && markerLine != null && seenMono)) {
                    host.pageLines(pos)?.forEach { l ->
                        if (l.xLeft > 0) seenXLeft = true
                        if (markerLine == null && l.listMarker != null) markerLine = l
                        if (l.monospace) seenMono = true
                    }
                    pos = host.adjacent(pos, 1) ?: break
                    hops++
                }
            } finally {
                host.close()
            }
        }
        assertTrue("语料应含 xLeft>0 的列表缩进行", seenXLeft)
        assertNotNull("语料应含携带 marker 的列表首行", markerLine)
        // 等宽信号在语料并集上找；语料被精简（如只剩验收样书）后可能无代码书 ⇒ 跳过而非失败。
        org.junit.Assume.assumeTrue("语料无等宽代码行，跳过等宽栈断言", seenMono)
        assertTrue("marker 行应带水平偏移（列表缩进内）", markerLine!!.xLeft > 0)
    }

    @Test
    fun paginationCacheWriteThroughAndHit() = kotlinx.coroutines.runBlocking {
        // C1-3：桌面与平板同一共享 Store/参数键——首开写穿 .bin，次开同目录命中同页数。
        val root = tmpRoot()
        val cacheRoot = File(root, "cache")
        val store = DesktopShelfStore(root)
        store.load()
        val entry = store.addBook("Kotlin in Action", null, sampleBook().absolutePath, null)

        fun openHost() = DesktopReaderHost(
            bookFile = entry.filePath,
            bookId = entry.id,
            store = store,
            settings = ReaderSettings.DEFAULT,
            density = 1f,
            viewportW = 760,
            viewportH = 1000,
            fontLibrary = store.fontLibrary(),
            cacheRoot = cacheRoot,
        )
        val host1 = openHost()
        try {
            val start = withContext(Dispatchers.Default) { host1.open() }
            assertNotNull("首开应落位", start)
            val firstCount = host1.pageCount(start!!.chapter)
            assertTrue("首章应有页", firstCount > 0)

            // appVersion 必须与宿主落盘时用的一致（DesktopReaderHost.DISK_CACHE_VERSION），
            // 否则 decode 的「构建号」关卡会把刚写的表判成别的构建写的 ⇒ 读回必 null。
            // （这条锁在 2026-10-01 之前一直是红的：宿主按 DISK_CACHE_VERSION=1 写，
            //  这里用 PaginationCacheStore 的默认值 0 读，`jvmTest` 不覆盖 desktopApp:test 才没被发现。）
            val disk = PaginationCacheStore(
                FileSystem.SYSTEM,
                cacheRoot.absolutePath.toPath(),
                DesktopReaderHost.DISK_CACHE_VERSION,
            )
            fun binsUnder(dir: okio.Path): List<okio.Path> =
                runCatching { FileSystem.SYSTEM.list(dir) }.getOrDefault(emptyList())
                    .flatMap { p ->
                        if (p.name.endsWith(".bin")) listOf(p) else binsUnder(p)
                    }
            // C2-P3：写穿走后台 canonical，轮询等落盘（与进度轮询同式）。
            var bins: List<okio.Path> = emptyList()
            repeat(100) {
                bins = binsUnder(cacheRoot.absolutePath.toPath())
                if (bins.isNotEmpty()) return@repeat
                kotlinx.coroutines.delay(100)
            }
            assertTrue("写穿后应有分页表文件", bins.isNotEmpty())
            val table = disk.read(disk.file("book_${entry.id}", start.chapter, paramHashOf()))
                ?: bins.firstNotNullOfOrNull { runCatching { disk.read(it) }.getOrNull() }
            assertNotNull("磁盘表应可读（同一编解码）", table)
            assertEquals("磁盘表页数应与宿主页数一致", firstCount, table!!.totalPages)
        } finally {
            host1.close()
        }

        // 次开：同目录命中，未塑形章亦可报页数（C1-3 pageCount 口径）。
        val host2 = openHost()
        try {
            val start2 = withContext(Dispatchers.Default) { host2.open() }
            assertNotNull("次开应落位", start2)
            assertEquals("命中后页数一致", host1.pageCount(start2!!.chapter), host2.pageCount(start2.chapter))
        } finally {
            host2.close()
        }
    }

    // 与控制器同式：参数键按版心（视口 - profile 边距）哈希，视口语义见 DesktopReaderHost。
    @Test
    fun legacyUnversionedDbRepairsFontTable() = kotlinx.coroutines.runBlocking {
        // F 系列回归：遗留库 user_version=0（旧版 create 未盖章）+ v4 字体表（无 hidden），
        // load() 须查漏补缺并盖章，否则字体查询全挂、面板空白。
        val root = tmpRoot()
        val dbFile = File(root, "orilumn.db")
        val setup = app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}")
        setup.execute(
            null,
            "CREATE TABLE font_faces(id INTEGER PRIMARY KEY AUTOINCREMENT, familyName TEXT NOT NULL, " +
                "displayName TEXT NOT NULL, subfamily TEXT NOT NULL DEFAULT '', source TEXT NOT NULL, " +
                "path TEXT, lang TEXT NOT NULL);",
            0,
        )
        setup.execute(null, "PRAGMA user_version = 0;", 0)
        setup.close()

        val store = DesktopShelfStore(root)
        store.load()
        val lib = store.fontLibrary()
        val faces = lib.syncSystemFaces(listOf(orilumn.reader.data.font.SystemFontFace("TestFam")))
        assertEquals(listOf("TestFam"), faces.map { it.familyName })
        lib.setHidden(faces.single().id, true)
        assertEquals(true, lib.list().single().hidden)
    }

    /**
     * 回归：`JdbcSqliteDriver` 不自动维护 `user_version`，迁移后必须自己盖章；否则库版本永远停在
     * 旧值，**每次启动重跑迁移**，第二次即撞 `table font_scan_state already exists` 直接崩（真实故障）。
     */
    @Test
    fun desktopDbUpgradeStampsUserVersion() = kotlinx.coroutines.runBlocking {
        val root = tmpRoot()
        val dbFile = File(root, "orilumn.db")
        val setup = app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}")
        orilumn.reader.db.OrilumnDb.Schema.create(setup)
        // 伪装成真正的 v5 库：v5 之后建的表都退回不存在，字体表也退回 v5 形态（只有 hidden）。
        // 只删其中一张都会让对应迁移撞 "already exists" / "duplicate column name"——
        // v11 加 text_revisions、v16 加纠错词典时这里都这么红过（测试在报自己过期）。
        listOf(
            "font_scan_state",
            "annotations",
            "text_revisions",
            "bookmarks",
            "correction_dictionary",
            "book_tag_links",
            "book_tags",
            "book_sources",
            "book_source_links",
            "deleted_annotations",
            "imported_annotations",
            "deleted_bookmarks",
            "deleted_revisions",
            "font_faces",
        ).forEach { table -> setup.execute(null, "DROP TABLE IF EXISTS $table;", 0) }
        // books 是 v5 就有的表：把 v28 加的派生谱系列退掉，否则 27.sqm 撞重复列。
        val bookCols = setup.executeQuery(
            null,
            "PRAGMA table_info(books);",
            { cursor ->
                app.cash.sqldelight.db.QueryResult.Value(
                    buildSet { while (cursor.next().value) add(cursor.getString(1) ?: "") },
                )
            },
            0,
        ) { }.value
        for (col in listOf("sourceUid", "derivedFromUid", "revisionSetHash", "derivedFromBookId")) {
            if (col in bookCols) {
                setup.execute(null, "ALTER TABLE books DROP COLUMN $col;", 0)
            }
        }
        setup.execute(
            null,
            "CREATE TABLE font_faces(id INTEGER PRIMARY KEY AUTOINCREMENT, familyName TEXT NOT NULL, " +
                "displayName TEXT NOT NULL, subfamily TEXT NOT NULL DEFAULT '', source TEXT NOT NULL, " +
                "path TEXT, lang TEXT NOT NULL, hidden INTEGER NOT NULL DEFAULT 0);",
            0,
        )
        setup.execute(
            null,
            "CREATE UNIQUE INDEX index_font_faces_familyName_subfamily_source " +
                "ON font_faces(familyName, subfamily, source);",
            0,
        )
        setup.execute(null, "PRAGMA user_version = 5;", 0)
        setup.close()

        DesktopShelfStore(root).load()
        val current = orilumn.reader.db.OrilumnDb.Schema.version
        assertEquals("迁移后必须盖章到 current", current, readUserVersion(dbFile))

        // 二次打开：版本已对齐，不得再迁移（旧实现在此抛 already exists）。
        DesktopShelfStore(root).load()
        assertEquals(current, readUserVersion(dbFile))
    }

    /**
     * 漂移自愈：上一次迁移已建表但漏盖章（表齐、版本落后）。此时不得重跑迁移，
     * 直接盖章复位即可。
     */
    @Test
    fun desktopDbDriftWithAllTablesPresentIsHealed() = kotlinx.coroutines.runBlocking {
        val root = tmpRoot()
        val dbFile = File(root, "orilumn.db")
        val setup = app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}")
        orilumn.reader.db.OrilumnDb.Schema.create(setup)
        setup.execute(null, "PRAGMA user_version = 5;", 0) // 表齐但版本落后
        setup.close()

        DesktopShelfStore(root).load()
        // 守卫只看口径，不写死数字：本用例的前提是「当前版本确实比伪装的 5 新」。
        // 写死具体版本号的话，schema 每升一级这里都会红一次——那是测试在报自己过期，
        // 不是产品坏了（10 升上来时就这么红过一次）。
        assertTrue(
            "当前 schema 版本必须比伪装的 5 新",
            orilumn.reader.db.OrilumnDb.Schema.version > 5,
        )
        assertEquals(
            "表齐 + 版本落后 ⇒ 直接盖章，不重跑迁移",
            orilumn.reader.db.OrilumnDb.Schema.version,
            readUserVersion(dbFile),
        )
    }

    /**
     * 回归：版本号盖过头 + 迁移里加过的**列**没补上（真实故障：桌面批注「保存失败」）。
     *
     * 历史自愈只看「表齐」就盖章，于是停在 v6 形态的 annotations（没有 v7 的 lineStyle、
     * v8 的 quote）被盖成当前版本，之后任何插入 / 更新都撞 `no column named lineStyle`。
     * 开库必须按列核对补齐。
     */
    @Test
    fun desktopDbDriftWithMissingColumnsIsHealed() = kotlinx.coroutines.runBlocking {
        val root = tmpRoot()
        val dbFile = File(root, "orilumn.db")
        val setup = app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}")
        orilumn.reader.db.OrilumnDb.Schema.create(setup)
        // 退回 v6 形态：annotations 还没有 lineStyle / quote，版本号却已经盖到当前。
        setup.execute(null, "DROP TABLE annotations;", 0)
        setup.execute(
            null,
            "CREATE TABLE annotations(id INTEGER PRIMARY KEY AUTOINCREMENT, bookId INTEGER NOT NULL, " +
                "chapter INTEGER NOT NULL, charStart INTEGER NOT NULL, charEnd INTEGER NOT NULL, " +
                "kind TEXT NOT NULL, color INTEGER, note TEXT, createdAt INTEGER NOT NULL, " +
                "updatedAt INTEGER NOT NULL, CHECK (charStart >= 0), CHECK (charEnd > charStart));",
            0,
        )
        setup.execute(null, "PRAGMA user_version = ${orilumn.reader.db.OrilumnDb.Schema.version};", 0)
        setup.close()

        val store = DesktopShelfStore(root)
        store.load()
        // 能写进去 = 缺的列已补齐（旧实现在此抛 no column named lineStyle）。
        val saved = store.addAnnotation(
            Annotation(
                bookId = 1,
                chapter = 0,
                charStart = 0,
                charEnd = 2,
                kind = AnnotationKind.Highlight,
                note = "x",
                quote = "ab",
            ),
        )
        val back = store.annotationsForBook(1).single()
        assertEquals(saved.id, back.id)
        assertEquals("x", back.note)
        assertEquals("ab", back.quote)
    }

    private fun readUserVersion(dbFile: File): Long {
        val driver =
            app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}")
        return try {
            driver.executeQuery(
                null,
                "PRAGMA user_version;",
                { cursor -> app.cash.sqldelight.db.QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
                0,
            ) { }.value
        } finally {
            driver.close()
        }
    }

    private fun paramHashOf(): Long {
        val profile = orilumn.reader.engine.text.TypographicProfile.build(ReaderSettings.DEFAULT, 1f)
        return orilumn.reader.engine.text.LayoutParamKey.fromProfile(
            profile,
            760 - profile.marginLeft - profile.marginRight,
            1000 - profile.marginTop - profile.marginBottom,
        ).hash()
    }

    @Test
    fun shelfStoreRoundTrip() = kotlinx.coroutines.runBlocking {
        val root = tmpRoot()
        val store = DesktopShelfStore(root)
        store.load()
        assertTrue(store.allBooks().isEmpty())

        val e = store.addBook("T", "A", "/tmp/x.epub", null)
        assertEquals(1, store.allBooks().size)
        store.touchRead(e.id)
        assertNotNull(store.getEntry(e.id)?.readTime)

        store.savePref("k", "v")
        assertEquals("v", store.loadPref("k", ""))

        store.saveProgress(e.id, ReadingLocator(3, 42))
        assertEquals(ReadingLocator(3, 42), store.loadProgress(e.id))

        // 跨实例持久化。
        val store2 = DesktopShelfStore(root)
        store2.load()
        assertEquals(1, store2.allBooks().size)
        assertEquals("T", store2.allBooks().single().title)
        assertEquals(ReadingLocator(3, 42), store2.loadProgress(e.id))

        store2.delete(e.id)
        assertTrue(store2.allBooks().isEmpty())
    }
}
