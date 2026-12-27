package orilumn.reader.data.annotation

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.opds.OpdsBytesResult
import orilumn.reader.data.opds.OpdsDownloadResult
import orilumn.reader.data.opds.OpdsHttpResult
import orilumn.reader.data.opds.OpdsHttpResponse
import orilumn.reader.data.opds.OpdsHttpTransport
import orilumn.reader.db.OrilumnDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Calibre 内容服务器批注同步编排单测（可行性分析 §5 P5-2）：假传输 + 真内存库 + 桩章源跑闭环——
 * 拉（URL 推导与认证透传、落库、匿名空响应、缺身份拒绝、传输失败传播、响应解析失败、
 * 墓碑删本地、本地更新不被旧记录盖掉且省定位）与同步入口（只拉不推、失败传播、缺目标零请求）。
 */
class CalibreSyncTest {

    private fun freshDb(): LibraryDb {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        OrilumnDb.Schema.create(driver)
        return LibraryDb(OrilumnDb(driver))
    }

    /** 桩源：按章给定位结果；没给的章解析不出（摘录兜底靠 projection）。 */
    private class StubSource(
        private val ranges: Map<Int, IntRange> = emptyMap(),
        var projection: String? = null,
    ) : CalibreChapterSource {
        var resolveCalls = 0
            private set

        override suspend fun resolveHighlight(chapter: Int, startCfi: String?, endCfi: String?, text: String?): IntRange? {
            resolveCalls++
            return ranges[chapter]
        }

        override suspend fun projectionText(chapter: Int): String? = projection
    }

    /** 假传输：记录调用参数、回放预设结果；未预设的一律失败（用不到即炸不出）。 */
    private class FakeTransport(
        private val getResult: OpdsHttpResult = OpdsHttpResult.Failure("本用例用不到 get"),
        private val postResult: OpdsHttpResult = OpdsHttpResult.Failure("本用例用不到 post"),
    ) : OpdsHttpTransport {
        var getCalls = 0
            private set
        var postCalls = 0
            private set
        var getLastUrl: String? = null
        var lastUser: String? = null
        var lastPass: String? = null
        var postUrl: String? = null
        var postBody: String? = null
        var postContentType: String? = null

        override suspend fun get(url: String, username: String?, password: String?): OpdsHttpResult {
            getCalls++
            getLastUrl = url
            lastUser = username
            lastPass = password
            return getResult
        }

        override suspend fun post(
            url: String,
            username: String?,
            password: String?,
            body: String,
            contentType: String,
        ): OpdsHttpResult {
            postCalls++
            postUrl = url
            postBody = body
            postContentType = contentType
            return postResult
        }

        override suspend fun getBytes(url: String, username: String?, password: String?): OpdsBytesResult =
            OpdsBytesResult.Failure("本用例用不到 getBytes")

        override suspend fun download(
            url: String,
            username: String?,
            password: String?,
            sink: okio.BufferedSink,
            onProgress: (Long, Long?) -> Unit,
        ): OpdsDownloadResult = OpdsDownloadResult.Failure("本用例用不到 download")
    }

    private fun okJson(body: String, url: String = "http://h/api") =
        OpdsHttpResult.Success(OpdsHttpResponse(200, body, "application/json", url))

    private fun serverResponse(vararg records: String): String =
        """{"42:EPUB":{"last_read_positions":[],"annotations_map":{"highlight":[${records.joinToString(",")}]}}}"""

    private fun highlightJson(
        uuid: String = "u1",
        spine: Int = 0,
        text: String = "world",
        ts: String = "2026-02-01T00:00:00.000Z",
    ): String =
        """{"type":"highlight","uuid":"$uuid","spine_index":$spine,"start_cfi":"/2/4/2/1:6","end_cfi":"/2/4/2/1:11","highlighted_text":"$text","timestamp":"$ts","style":{"type":"builtin","kind":"color","which":"yellow"}}"""

    private fun tombstoneJson(uuid: String, ts: String = "2026-02-02T00:00:00.000Z"): String =
        """{"type":"highlight","removed":true,"uuid":"$uuid","timestamp":"$ts"}"""

    // ---- 拉 ----

    @Test
    fun pullWritesServerAnnotationsToLocal() = runBlocking {
        val db = freshDb()
        val book = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val transport = FakeTransport(getResult = okJson(serverResponse(highlightJson())))
        val source = StubSource(ranges = mapOf(0 to (0 until 5)), projection = "hello world")

        val outcome = pullCalibreAnnotations(db, book, "lib", 42L, "http://h:8080/opds", "alice", "pw", source, transport)

        assertEquals(CalibreSyncOutcome.Success(1), outcome)
        // URL 从 feed 地址推导到服务器根；认证透传。
        assertEquals("http://h:8080/book-get-annotations/lib/42-EPUB", transport.getLastUrl)
        assertEquals("alice", transport.lastUser)
        assertEquals("pw", transport.lastPass)
        val rows = db.annotationsForBook(book)
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals("u1", row.uuid)
        assertEquals(0, row.charStart)
        assertEquals(5, row.charEnd) // 桩源区间 0 until 5 → [0,5)
        assertEquals(1769904000000L, row.updatedAt)
    }

    @Test
    fun pullMissingIdentityRejectedWithoutRequest() = runBlocking {
        val db = freshDb()
        val book = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val transport = FakeTransport()
        // 老绑定（无库号/书号）与书号非正都拒绝，且不发起请求。
        for (identity in listOf(null to 42L, "lib" to null, "lib" to 0L, "" to 42L, " " to 42L)) {
            val outcome = pullCalibreAnnotations(db, book, identity.first, identity.second, "http://h/opds", null, null, StubSource(), transport)
            assertTrue(outcome is CalibreSyncOutcome.Failure)
            assertEquals("这本书缺少服务器身份信息，请从远程书库重新下载后再同步", (outcome as CalibreSyncOutcome.Failure).message)
        }
        assertEquals(0, transport.getCalls)
    }

    @Test
    fun pullTransportFailurePropagates() = runBlocking {
        val db = freshDb()
        val book = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val transport = FakeTransport(getResult = OpdsHttpResult.Failure("认证失败（HTTP 401）"))
        val outcome = pullCalibreAnnotations(db, book, "lib", 42L, "http://h/opds", "alice", "pw", StubSource(), transport)
        assertEquals(CalibreSyncOutcome.Failure("认证失败（HTTP 401）"), outcome)
    }

    @Test
    fun pullBadResponseRejected() = runBlocking {
        val db = freshDb()
        val book = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val transport = FakeTransport(getResult = okJson("<html/>"))
        val outcome = pullCalibreAnnotations(db, book, "lib", 42L, "http://h/opds", null, null, StubSource(), transport)
        assertEquals(CalibreSyncOutcome.Failure("无法解析服务器的批注响应"), outcome)
        assertTrue(db.annotationsForBook(book).isEmpty())
    }

    @Test
    fun pullAnonymousEmptyIsSuccessZero() = runBlocking {
        val db = freshDb()
        val book = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val transport = FakeTransport(getResult = okJson("""{"42:EPUB":{"annotations_map":{}}}"""))
        val outcome = pullCalibreAnnotations(db, book, "lib", 42L, "http://h/opds", null, null, StubSource(), transport)
        assertEquals(CalibreSyncOutcome.Success(0), outcome)
        assertTrue(db.annotationsForBook(book).isEmpty())
    }

    @Test
    fun pullTombstoneDeletesLocalNote() = runBlocking {
        val db = freshDb()
        val book = db.addBook("T", null, "/b.epub", addedAt = 1L)
        db.addAnnotation(
            Annotation(
                bookId = book, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, createdAt = 1000L, updatedAt = 1000L,
                uuid = "u-x",
            ),
        )
        val transport = FakeTransport(getResult = okJson(serverResponse(tombstoneJson("u-x"))))
        val outcome = pullCalibreAnnotations(db, book, "lib", 42L, "http://h/opds", null, null, StubSource(), transport)

        // 墓碑时间更新 → 删本地（删除传播的对端方向）；书本身不动。
        assertEquals(CalibreSyncOutcome.Success(1), outcome)
        assertTrue(db.annotationsForBook(book).isEmpty())
        assertEquals(listOf("u-x"), db.deletedAnnotationsForBook(book).map { it.uuid })
        assertEquals(1, db.allBooks().size)
    }

    @Test
    fun pullOlderServerRecordKeepsNewerLocalAndSkipsLocating() = runBlocking {
        val db = freshDb()
        val book = db.addBook("T", null, "/b.epub", addedAt = 1L)
        db.addAnnotation(
            Annotation(
                bookId = book, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, createdAt = 9_000_000_000_000L, updatedAt = 9_000_000_000_000L,
                uuid = "u-x", quote = "本地版",
            ),
        )
        // 服务器记录时间更早（2026-02-01）——不比本地新。
        val transport = FakeTransport(getResult = okJson(serverResponse(highlightJson(uuid = "u-x", text = "服务器版"))))
        val source = StubSource(ranges = mapOf(0 to (0 until 5)), projection = "hello world")
        val outcome = pullCalibreAnnotations(db, book, "lib", 42L, "http://h/opds", null, null, source, transport)

        assertEquals(CalibreSyncOutcome.Success(0), outcome)
        // 预过滤省定位：连 CFI 解析都没发生。
        assertEquals(0, source.resolveCalls)
        val row = db.annotationsForBook(book).single()
        assertEquals("本地版", row.quote) // 本地更新原样保留，不被旧记录盖掉
        assertEquals(9_000_000_000_000L, row.updatedAt)
    }

    // ---- 同步入口（UI 单一入口：只拉不推） ----

    @Test
    fun syncPullsServerAnnotationsOnly() = runBlocking {
        val db = freshDb()
        val book = db.addBook("T", "作者", "/b.epub", addedAt = 1L)
        val source = db.createBookSource("书库", "http://h:8080/opds", "alice", "pw")
        db.recordSourceLink(book, source.id, "urn:uuid:1", "epub", libraryId = "lib", remoteBookId = "42")
        val transport = FakeTransport(getResult = okJson(serverResponse(highlightJson())))
        val outcome = syncCalibreAnnotations(
            db, book,
            StubSource(ranges = mapOf(0 to (0 until 5)), projection = "hello world"),
            transport,
        )

        // 只拉取落库、绝不回写服务器。
        assertEquals(CalibreSyncOutcome.Success(1), outcome)
        assertEquals("http://h:8080/book-get-annotations/lib/42-EPUB", transport.getLastUrl)
        assertEquals("alice", transport.lastUser)
        assertEquals(0, transport.postCalls)
        assertEquals(1, db.annotationsForBook(book).size)
    }

    @Test
    fun syncPropagatesPullFailure() = runBlocking {
        val db = freshDb()
        val book = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val source = db.createBookSource("书库", "http://h/opds")
        db.recordSourceLink(book, source.id, "urn:uuid:1", "epub", libraryId = "lib", remoteBookId = "42")
        val transport = FakeTransport(getResult = OpdsHttpResult.Failure("认证失败（HTTP 401）"))
        val outcome = syncCalibreAnnotations(db, book, StubSource(), transport)
        assertEquals(CalibreSyncOutcome.Failure("认证失败（HTTP 401）"), outcome)
        assertEquals(0, transport.postCalls)
    }

    @Test
    fun syncMissingTargetZeroRequests() = runBlocking {
        val db = freshDb()
        val book = db.addBook("T", null, "/b.epub", addedAt = 1L)
        // 老绑定（无身份）：入口拒绝、零请求。
        val source = db.createBookSource("书库", "http://h/opds")
        db.recordSourceLink(book, source.id, "urn:uuid:1", "epub")
        val transport = FakeTransport()
        val outcome = syncCalibreAnnotations(db, book, StubSource(), transport)
        assertTrue(outcome is CalibreSyncOutcome.Failure)
        assertEquals(0, transport.getCalls)
        assertEquals(0, transport.postCalls)
    }
}