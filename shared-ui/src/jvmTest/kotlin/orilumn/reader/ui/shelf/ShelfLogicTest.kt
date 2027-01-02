package orilumn.reader.ui.shelf

import androidx.compose.ui.graphics.ImageBitmap
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.name
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** S27 书架纯逻辑单测：摘要文案 / 排序 / 同名判定 / 导入编排（重复聚合·覆盖语义）/ 远程下载导入编排。 */
class ShelfLogicTest {

    private fun pf(name: String) = PlatformFile(File("/tmp/$name"))

    @Test
    fun shelfBookSameBookAs_treatsNullAuthorAsEmpty() {
        val a = ShelfBook(1, "书名", null, "/a.epub")
        assertTrue(a.sameBookAs("书名", null))
        assertTrue(a.sameBookAs("书名", ""))
        assertFalse(a.sameBookAs("书名", "作者"))
        assertFalse(a.sameBookAs("其他", null))
        val b = ShelfBook(2, "Title", "Author", "/b.epub")
        assertTrue(b.sameBookAs("title", "author"))
    }

    @Test
    fun shelfCoverWidth_adaptsToDeviceClassWithoutReadingWindowSize() {
        assertEquals(96f, shelfCoverWidth(ShelfScreenClass.Phone, 0).value)
        assertEquals(132f, shelfCoverWidth(ShelfScreenClass.Phone, 50).value)
        assertEquals(168f, shelfCoverWidth(ShelfScreenClass.Phone, 100).value)
        assertEquals(96f, shelfCoverWidth(ShelfScreenClass.Phone, -20).value)
        assertEquals(168f, shelfCoverWidth(ShelfScreenClass.Phone, 120).value)
        // 同一档位按设备类别放大；换算只吃档位与类别，与窗口宽度无关。
        assertEquals(168f, shelfCoverWidth(ShelfScreenClass.Tablet, 50).value)
        assertEquals(204f, shelfCoverWidth(ShelfScreenClass.Desktop, 50).value)
    }

    @Test
    fun shelfCoverCache_keepsRecentCoversAndEvictsLeastRecentlyUsed() {
        // 两张 4×4 ARGB 位图的预算：塞第三张时淘汰最久未用的那张。
        val cache = ShelfCoverCache(maxBytes = 4L * 4 * 4 * 2, maxEntries = 2)
        val a = ImageBitmap(4, 4)
        val b = ImageBitmap(4, 4)
        val c = ImageBitmap(4, 4)
        cache.put("a", a)
        cache.put("b", b)
        assertSame(a, cache.get("a"))
        cache.put("c", c)
        assertSame(a, cache.get("a"))
        assertNull(cache.get("b"))
        assertSame(c, cache.peek("c"))
    }

    @Test
    fun shelfCoverThumbMaxSidePx_fitsEachDevicesLargestCover() {
        // 滑块最大档的封面宽 × 2:3 高 × 该设备常见最高密度。
        assertEquals(756, shelfCoverThumbMaxSidePx(ShelfScreenClass.Phone, 3f))
        assertEquals(810, shelfCoverThumbMaxSidePx(ShelfScreenClass.Tablet, 2.5f))
        assertEquals(792, shelfCoverThumbMaxSidePx(ShelfScreenClass.Desktop, 2f))
        // 密度取不到时夹紧到最小 0.5，保证不会算出 0 或负数。
        assertEquals(126, shelfCoverThumbMaxSidePx(ShelfScreenClass.Phone, 0f))
    }

    @Test
    fun shelfFocus_stepCyclesAndWraps() {
        assertEquals(0, stepShelfFocusIndex(null, count = 4, forward = true))
        assertEquals(3, stepShelfFocusIndex(null, count = 4, forward = false))
        assertEquals(1, stepShelfFocusIndex(0, count = 4, forward = true))
        assertEquals(0, stepShelfFocusIndex(3, count = 4, forward = true))
        assertEquals(3, stepShelfFocusIndex(0, count = 4, forward = false))
        assertEquals(2, stepShelfFocusIndex(3, count = 4, forward = false))
        assertNull(stepShelfFocusIndex(0, count = 0, forward = true))
    }

    @Test
    fun shelfSort_labelAndCycle() {
        assertEquals("导入时间", ShelfSort.Added.label())
        assertEquals("阅读时间", ShelfSort.Read.label())
        assertEquals("书籍名称", ShelfSort.Name.label())
        assertEquals(ShelfSort.Read, ShelfSort.Added.next())
        assertEquals(ShelfSort.Name, ShelfSort.Read.next())
        assertEquals(ShelfSort.Added, ShelfSort.Name.next())
    }

    @Test
    fun filterBooksByTag_multiSelectUnionAndEmpty() {
        val books = listOf(
            ShelfBook(1, "A", null, "/a"),
            ShelfBook(2, "B", null, "/b"),
            ShelfBook(3, "C", null, "/c"),
        )
        val links = mapOf(1L to setOf(10L), 2L to setOf(10L, 11L))
        assertEquals(
            listOf(1L, 2L, 3L),
            filterBooksByTag(books, links, setOf(ShelfTagFilter.Untagged, 10L, 11L)).map { it.id },
        )
        assertEquals(listOf(3L), filterBooksByTag(books, links, setOf(ShelfTagFilter.Untagged)).map { it.id })
        assertEquals(listOf(1L, 2L), filterBooksByTag(books, links, setOf(10L)).map { it.id })
        assertEquals(listOf(2L), filterBooksByTag(books, links, setOf(11L)).map { it.id })
        assertTrue(filterBooksByTag(books, links, emptySet()).isEmpty())
        assertEquals("none", encodeTagFilter(emptySet()))
        assertEquals(emptySet<Long>(), decodeTagFilter("none"))
        assertEquals(setOf(0L, 10L), decodeTagFilter("0,10"))
        assertEquals(null, decodeTagFilter(""))
    }

    @Test
    fun tagSelectState_partialCyclesBack() {
        assertEquals(TagSelectState.Checked, TagSelectState.Partial.next(TagSelectState.Partial))
        assertEquals(TagSelectState.Unchecked, TagSelectState.Checked.next(TagSelectState.Partial))
        assertEquals(TagSelectState.Partial, TagSelectState.Unchecked.next(TagSelectState.Partial))
        assertEquals(TagSelectState.Unchecked, TagSelectState.Checked.next(TagSelectState.Checked))
        assertEquals(TagSelectState.Checked, TagSelectState.Unchecked.next(TagSelectState.Unchecked))
    }

    @Test
    fun importSummary_variants() {
        assertEquals("未选择可导入的书籍", importSummary(0, 0))
        assertEquals("导入失败：3 本未导入", importSummary(0, 3))
        assertEquals("已加入书架 2 本", importSummary(2, 0))
        assertEquals("导入成功 2 本，失败 1 本", importSummary(2, 1))
    }

    @Test
    fun skipDuplicatesSummary_listsCounts() {
        assertEquals("导入成功 1 本，跳过重复 4 本", skipDuplicatesSummary(1, 0, 4))
        assertEquals("导入成功 1 本，失败 1 本，跳过重复 2 本", skipDuplicatesSummary(1, 1, 2))
    }

    @Test
    fun importer_run_aggregatesDuplicates_andImportsRest() = runBlocking {
        val existing = listOf(ShelfBook(1, "已有书", "作者A", "/x.epub"))
        val repo = FakeRepo(existing)
        val host = FakeHost(
            scanMap = mapOf("dup.epub" to ScannedShelfBook("已有书", "作者A")),
            importOk = setOf("new1.epub", "new2.epub"),
        )
        val outcome = ShelfImporter(repo, host)
            .run(listOf("new1.epub", "dup.epub", "bad.epub").map(::pf))

        // new1 导入成功；dup 聚合到重复；bad 无元数据 → 走导入路径且失败
        assertEquals(1, outcome.imported)
        assertEquals(1, outcome.failed)
        assertEquals(listOf("dup.epub"), outcome.duplicates.map { it.first.name })
        assertEquals(listOf("已有书"), outcome.duplicates.map { it.second })
        assertEquals(setOf("new1.epub"), host.imported)
    }

    @Test
    fun importer_run_reportsProgress() = runBlocking {
        val host = FakeHost(scanMap = emptyMap(), importOk = setOf("a.epub", "b.epub"))
        val repo = FakeRepo(emptyList())
        val progress = mutableListOf<Pair<Int, Int>>()
        ShelfImporter(repo, host).run(listOf("a.epub", "b.epub").map(::pf)) { i, n ->
            progress += i to n
        }
        assertEquals(listOf(1 to 2, 2 to 2), progress)
    }

    @Test
    fun importer_overwrite_delegatesOverwriteFlag() = runBlocking {
        val repo = FakeRepo(emptyList())
        val host = FakeHost(scanMap = emptyMap(), importOk = setOf("a.epub"))
        val (ok, fail) = ShelfImporter(repo, host)
            .overwrite(listOf("a.epub" to "t1", "b.epub" to "t2").map { (n, t) -> pf(n) to t })
        assertEquals(1, ok)
        assertEquals(1, fail)
        assertEquals(listOf("a.epub" to true, "b.epub" to true), host.importCalls)
    }

    @Test
    fun remoteDownload_importsRecordsLinkAndDiscardsTemp() = runBlocking {
        val repo = FakeRepo(emptyList())
        val host = FakeHost(
            scanMap = mapOf("book.epub" to ScannedShelfBook("书一", "作者")),
            importOk = setOf("book.epub"),
            onImported = { repo.bookList += ShelfBook(42, "书一", "作者", "/lib/book.epub") },
        )
        val progress = mutableListOf<Pair<Long, Long?>>()
        var discarded = 0
        val outcome = RemoteBookDownloader(
            repository = repo,
            host = host,
            fetchToTemp = { onProgress ->
                onProgress(50, 100)
                TempFileDownload("/tmp/book.epub")
            },
            discardTemp = { discarded++ },
        ).run(sourceId = 7, remoteId = "urn:uuid:1", onProgress = { w, t -> progress += w to t })

        assertEquals(RemoteDownloadOutcome.Imported, outcome)
        // 无重复 → overwrite=false 导入；进度透传；临时文件清理。
        assertEquals(listOf("book.epub" to false), host.importCalls)
        assertEquals(listOf(50L to 100L), progress)
        assertEquals(listOf(SourceLinkRecord(42, 7, "urn:uuid:1", "epub")), repo.linkRecords)
        assertEquals(1, discarded)
    }

    @Test
    fun remoteDownload_identityFlowsIntoLink() = runBlocking {
        // 下载链接解出的库号/书号随绑定落库（批注同步的入口条件）。
        val repo = FakeRepo(emptyList())
        val host = FakeHost(
            scanMap = mapOf("book.epub" to ScannedShelfBook("书一", "作者")),
            importOk = setOf("book.epub"),
            onImported = { repo.bookList += ShelfBook(42, "书一", "作者", "/lib/book.epub") },
        )
        val outcome = RemoteBookDownloader(
            repository = repo,
            host = host,
            fetchToTemp = { TempFileDownload("/tmp/book.epub") },
            discardTemp = {},
        ).run(
            sourceId = 7,
            remoteId = "urn:uuid:1",
            bookIdentity = orilumn.reader.data.annotation.CalibreBookIdentity(42L, "lib-1"),
        )

        assertEquals(RemoteDownloadOutcome.Imported, outcome)
        assertEquals(
            listOf(SourceLinkRecord(42, 7, "urn:uuid:1", "epub", "lib-1", "42")),
            repo.linkRecords,
        )
    }

    @Test
    fun remoteDownload_duplicateOverwriteImportsWithFlag() = runBlocking {
        val repo = FakeRepo(listOf(ShelfBook(1, "已有书", "作者A", "/x.epub")))
        val host = FakeHost(
            scanMap = mapOf("dup.epub" to ScannedShelfBook("已有书", "作者A")),
            importOk = setOf("dup.epub"),
            // 覆盖语义：宿主先删旧书再进新书，库里始终只有一本同名。
            onImported = {
                repo.bookList.removeAll { it.sameBookAs("已有书", "作者A") }
                repo.bookList += ShelfBook(2, "已有书", "作者A", "/lib/dup.epub")
            },
        )
        val asked = mutableListOf<String>()
        val outcome = RemoteBookDownloader(repo, host, { TempFileDownload("/tmp/dup.epub") }, {})
            .run(sourceId = 3, remoteId = "urn:uuid:2", onDuplicate = { asked += it.title; true })

        assertEquals(RemoteDownloadOutcome.Imported, outcome)
        assertEquals(listOf("已有书"), asked)
        assertEquals(listOf("dup.epub" to true), host.importCalls)
        assertEquals(listOf(SourceLinkRecord(2, 3, "urn:uuid:2", "epub")), repo.linkRecords)
    }

    @Test
    fun remoteDownload_duplicateSkippedCancelsWithoutImport() = runBlocking {
        val repo = FakeRepo(listOf(ShelfBook(1, "已有书", null, "/x.epub")))
        val host = FakeHost(scanMap = mapOf("dup.epub" to ScannedShelfBook("已有书", null)), importOk = setOf("dup.epub"))
        var discarded = 0
        val outcome = RemoteBookDownloader(repo, host, { TempFileDownload("/tmp/dup.epub") }, { discarded++ })
            .run(sourceId = 3, remoteId = "urn:uuid:3", onDuplicate = { false })

        // 用户选「跳过」：不导入、记取消，临时文件照样清理。
        assertEquals(RemoteDownloadOutcome.Cancelled, outcome)
        assertTrue(host.importCalls.isEmpty())
        assertEquals(1, discarded)
    }

    @Test
    fun remoteDownload_fetchFailureReportsMessageAndTouchesNothing() = runBlocking {
        val repo = FakeRepo(emptyList())
        val host = FakeHost(emptyMap(), emptySet())
        var discarded = 0
        val outcome = RemoteBookDownloader(repo, host, { TempFileDownload(null, "404") }, { discarded++ })
            .run(sourceId = 1, remoteId = "urn:uuid:4")

        assertEquals(RemoteDownloadOutcome.Failed("404"), outcome)
        assertTrue(host.importCalls.isEmpty())
        assertEquals(1, discarded)
    }

    @Test
    fun remoteDownload_scanFailureReportsAndDiscards() = runBlocking {
        val repo = FakeRepo(emptyList())
        val host = FakeHost(emptyMap(), emptySet())
        var discarded = 0
        val outcome = RemoteBookDownloader(repo, host, { TempFileDownload("/tmp/x.epub") }, { discarded++ })
            .run(sourceId = 1, remoteId = "urn:uuid:5")

        assertEquals(RemoteDownloadOutcome.Failed("无法解析书文件"), outcome)
        assertTrue(host.importCalls.isEmpty())
        assertEquals(1, discarded)
    }

    @Test
    fun remoteDownload_importFailureReportsAndDiscards() = runBlocking {
        val repo = FakeRepo(emptyList())
        val host = FakeHost(mapOf("x.epub" to ScannedShelfBook("书", null)), importOk = emptySet())
        var discarded = 0
        val outcome = RemoteBookDownloader(repo, host, { TempFileDownload("/tmp/x.epub") }, { discarded++ })
            .run(sourceId = 1, remoteId = "urn:uuid:6")

        assertEquals(RemoteDownloadOutcome.Failed("导入失败"), outcome)
        assertTrue(repo.linkRecords.isEmpty())
        assertEquals(1, discarded)
    }

    @Test
    fun remoteDownload_bookMissingAfterImportSkipsLink() = runBlocking {
        val repo = FakeRepo(emptyList())
        // onImported 不落库：导入成功但找回不了书目 → 不记绑定、也不挡「已导入」。
        val host = FakeHost(mapOf("x.epub" to ScannedShelfBook("书", null)), importOk = setOf("x.epub"))
        val outcome = RemoteBookDownloader(repo, host, { TempFileDownload("/tmp/x.epub") }, {})
            .run(sourceId = 1, remoteId = "urn:uuid:7")

        assertEquals(RemoteDownloadOutcome.Imported, outcome)
        assertTrue(repo.linkRecords.isEmpty())
    }

    @Test
    fun remoteDownload_cancellationPropagatesAndDiscards() = runBlocking {
        val repo = FakeRepo(emptyList())
        val host = FakeHost(emptyMap(), emptySet())
        var discarded = 0
        val thrown = runCatching {
            RemoteBookDownloader(repo, host, { throw CancellationException("测试取消") }, { discarded++ })
                .run(sourceId = 1, remoteId = "urn:uuid:8")
        }.exceptionOrNull()

        // 取消异常原样上抛（结构化取消语义），临时文件照样清理。
        assertTrue(thrown is CancellationException)
        assertEquals(1, discarded)
    }
}

// ---- 测试替身 ----

/** FakeRepo 记下的 recordSourceLink 调用（供断言）。 */
private data class SourceLinkRecord(
    val bookId: Long,
    val sourceId: Long,
    val remoteId: String,
    val format: String?,
    val libraryId: String? = null,
    val remoteBookId: String? = null,
)

private class FakeRepo(existing: List<ShelfBook>) : ShelfRepository {
    /** 可变书目：下载编排测试的 onImported 钩子往里加书，模拟宿主落库。 */
    val bookList = existing.toMutableList()
    val linkRecords = mutableListOf<SourceLinkRecord>()
    private val tags = mutableListOf<ShelfTag>()
    private val links = mutableListOf<ShelfBookTagLink>()

    override fun books(sort: ShelfSort): Flow<List<ShelfBook>> = flowOf(bookList.toList())
    override fun tags(): Flow<List<ShelfTag>> = flowOf(tags.toList())
    override fun bookTagLinks(): Flow<List<ShelfBookTagLink>> = flowOf(links.toList())

    override suspend fun createTag(name: String): ShelfTag {
        val trimmed = name.trim()
        tags.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }?.let { return it }
        val tag = ShelfTag((tags.maxOfOrNull { it.id } ?: 0L) + 1L, trimmed)
        tags += tag
        return tag
    }

    override suspend fun renameTag(id: Long, name: String) {
        val index = tags.indexOfFirst { it.id == id }
        if (index >= 0) tags[index] = tags[index].copy(name = name.trim())
    }

    override suspend fun deleteTag(id: Long) {
        tags.removeAll { it.id == id }
        links.removeAll { it.tagId == id }
    }

    override suspend fun replaceBookTags(bookId: Long, tagIds: Set<Long>) {
        links.removeAll { it.bookId == bookId }
        tagIds.forEach { links += ShelfBookTagLink(bookId, it) }
    }

    override suspend fun allBooks(): List<ShelfBook> = bookList.toList()
    override suspend fun delete(id: Long) {}
    override suspend fun touchRead(id: Long) {}

    private val sources = mutableListOf<orilumn.reader.data.source.BookSource>()

    override fun bookSources(): Flow<List<orilumn.reader.data.source.BookSource>> = flowOf(sources.toList())

    override suspend fun createBookSource(
        name: String,
        url: String,
        username: String?,
        password: String?,
    ): orilumn.reader.data.source.BookSource {
        val source = orilumn.reader.data.source.BookSource(
            id = (sources.maxOfOrNull { it.id } ?: 0L) + 1L,
            name = name.trim(),
            baseUrl = orilumn.reader.data.source.normalizeBookSourceUrl(url),
            username = username,
            password = password,
            createdAt = 1L,
        )
        sources += source
        return source
    }

    override suspend fun updateBookSource(
        id: Long,
        name: String,
        url: String,
        username: String?,
        password: String?,
    ) {
        val index = sources.indexOfFirst { it.id == id }
        if (index >= 0) {
            sources[index] = sources[index].copy(
                name = name.trim(),
                baseUrl = orilumn.reader.data.source.normalizeBookSourceUrl(url),
                username = username,
                password = password,
            )
        }
    }

    override suspend fun deleteBookSource(id: Long) {
        sources.removeAll { it.id == id }
    }

    override suspend fun updateSourceLastFeed(sourceId: Long, url: String) {
        val index = sources.indexOfFirst { it.id == sourceId }
        if (index >= 0) {
            sources[index] = sources[index].copy(lastFeedUrl = url)
        }
    }

    override fun observeSourceRemoteIds(sourceId: Long): Flow<Set<String>> = flowOf(emptySet())

    override suspend fun recordSourceLink(
        bookId: Long,
        sourceId: Long,
        remoteId: String,
        format: String?,
        libraryId: String?,
        remoteBookId: String?,
    ) {
        linkRecords += SourceLinkRecord(bookId, sourceId, remoteId, format, libraryId, remoteBookId)
    }
}

private class FakeHost(
    private val scanMap: Map<String, ScannedShelfBook>,
    private val importOk: Set<String>,
    /** 导入成功后的钩子：下载编排测试用它把新书加进 FakeRepo，模拟宿主落库。 */
    private val onImported: (PlatformFile) -> Unit = {},
) : ShelfHost {
    val imported = mutableSetOf<String>()
    val importCalls = mutableListOf<Pair<String, Boolean>>()

    override suspend fun scan(file: PlatformFile): ScannedShelfBook? = scanMap[file.name]
    override suspend fun import(file: PlatformFile, overwrite: Boolean): Boolean {
        importCalls += file.name to overwrite
        val ok = file.name in importOk
        if (ok) {
            imported += file.name
            onImported(file)
        }
        return ok
    }

    override suspend fun loadCover(coverRef: String?, targetWidthPx: Int): ImageBitmap? = null
    override fun openBook(book: ShelfBook) {}
}