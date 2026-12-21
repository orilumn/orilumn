package orilumn.reader.data.annotation

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.data.epub.CALIBRE_BOOKMARKS_ENTRY
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.db.OrilumnDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Calibre 批注导入编排单测（可行性分析 §5 P4-4）：真实 zip 书 + 真实库（内存 SQLite）跑完整链路——
 * 无附件/旧格式不动库、摘录兜底唯一命中、预过滤省定位、新者整条胜出、墓碑删本地、
 * 本地墓碑防复活、无 uuid 照插赋新身份、单条定位失败不拖累其余。
 *
 * 定位走桩源（引擎侧换算另有控制器测试）：本测锁编排与合并语义。
 */
class CalibreImportTest {

    private fun freshDb(): LibraryDb {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        OrilumnDb.Schema.create(driver)
        return LibraryDb(OrilumnDb(driver))
    }

    /** 桩源：按章给定位结果；没给的章解析不出（模拟 CFI 失败），摘录兜底靠 projection。 */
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

    private fun writeBook(tag: String, calibre: ByteArray?): File {
        val out = File.createTempFile("calibre-import-$tag-", ".epub").apply { deleteOnExit() }
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("mimetype"))
            zip.write("application/epub+zip".encodeToByteArray())
            zip.closeEntry()
            if (calibre != null) {
                zip.putNextEntry(ZipEntry(CALIBRE_BOOKMARKS_ENTRY))
                zip.write(calibre)
                zip.closeEntry()
            }
        }
        return out
    }

    /** 容器字节：magic 前缀 + base64（每 80 字符换行，与 Calibre 写出同式；读侧先去换行）。 */
    private fun calibreBytes(vararg records: String): ByteArray {
        val json = records.joinToString(",", "[", "]")
        val b64 = java.util.Base64.getEncoder().encodeToString(json.toByteArray()).chunked(80).joinToString("\n")
        return (MAGIC + b64).encodeToByteArray()
    }

    private fun highlightJson(
        uuid: String? = "u-cal",
        spine: Int = 0,
        text: String = "world",
        notes: String? = null,
        style: String? = """{"type":"builtin","kind":"color","which":"yellow"}""",
        ts: String = "2026-02-01T00:00:00Z",
    ): String {
        val parts = ArrayList<String>()
        parts += """"type":"highlight""""
        if (uuid != null) parts += """"uuid":"$uuid""""
        parts += """"spine_index":$spine"""
        parts += """"start_cfi":"/2/4/2/1:6","end_cfi":"/2/4/2/1:11""""
        parts += """"highlighted_text":"$text""""
        if (notes != null) parts += """"notes":"$notes""""
        if (style != null) parts += """"style":$style"""
        parts += """"timestamp":"$ts""""
        return "{" + parts.joinToString(",") + "}"
    }

    private fun tombstoneJson(uuid: String, ts: String = "2026-02-01T00:00:00Z"): String =
        """{"type":"highlight","removed":true,"uuid":"$uuid","timestamp":"$ts"}"""

    @Test
    fun noEntryNoop() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val file = writeBook("noentry", null)
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals(0, importCalibreAnnotations(db, id, reader, StubSource()))
        }
        assertTrue(db.annotationsForBook(id).isEmpty())
    }

    @Test
    fun oldFormatNoop() = runBlocking {
        // 旧格式（无前缀）只有书签与阅读位置：整份不读。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val raw = """[{"type":"bookmark","title":"b","data":"x"}]""".encodeToByteArray()
        val file = writeBook("oldformat", raw)
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals(0, importCalibreAnnotations(db, id, reader, StubSource()))
        }
        assertTrue(db.annotationsForBook(id).isEmpty())
    }

    @Test
    fun highlightImportedWithCalibreIdentity() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val file = writeBook("import", calibreBytes(highlightJson(notes = "看一下")))
        val source = StubSource(ranges = mapOf(0 to (6 until 11)))
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals(1, importCalibreAnnotations(db, id, reader, source))
        }
        val rows = db.annotationsForBook(id)
        assertEquals(1, rows.size)
        val r = rows[0]
        assertEquals("uuid 沿用 Calibre 身份", "u-cal", r.uuid)
        assertEquals(0, r.chapter)
        assertEquals(6, r.charStart)
        assertEquals(11, r.charEnd)
        assertEquals(AnnotationKind.Highlight, r.kind)
        assertEquals("内置黄色快照", 0xFFFFEB6B.toInt(), r.color)
        assertEquals(AnnotationLineStyle.Straight, r.lineStyle)
        assertEquals("看一下", r.note)
        assertEquals("world", r.quote)
        assertEquals(TS_FEB, r.createdAt)
        assertEquals(TS_FEB, r.updatedAt)
    }

    @Test
    fun quoteFallbackSingleHit() = runBlocking {
        // CFI 解析不出（桩源无定位）→ 摘录按同尺归一（"a\n  b" → "a b"）唯一命中才采用。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val file = writeBook("quote", calibreBytes(highlightJson(text = "a\\n  b")))
        val source = StubSource(projection = "aa bb cc")
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals(1, importCalibreAnnotations(db, id, reader, source))
        }
        val r = db.annotationsForBook(id).single()
        assertEquals(1, r.charStart)
        assertEquals(4, r.charEnd)
        assertEquals("a b", r.quote)
    }

    @Test
    fun quoteMultipleHitsSkipped() = runBlocking {
        // 多处命中、Calibre 不带前后文：没有消歧证据，不猜（宁可不定位也不错位）。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val file = writeBook("multihit", calibreBytes(highlightJson(text = "ab")))
        val source = StubSource(projection = "ab ab")
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals(0, importCalibreAnnotations(db, id, reader, source))
        }
        assertEquals("解析须成功（CFI 试过才谈得上摘录兜底）", 1, source.resolveCalls)
        assertTrue(db.annotationsForBook(id).isEmpty())
    }

    @Test
    fun alreadyImportedSkipsResolution() = runBlocking {
        // 预过滤：uuid 已在库且不比本地新 → 连定位都省（合并侧反正空转）。
        // 带一条对照记录（不同 uuid、可定位）：证明解析确实成功，0 落账是预过滤所致。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 6, charEnd = 11,
                kind = AnnotationKind.Highlight, createdAt = TS_FEB, updatedAt = TS_FEB, uuid = "u-cal",
            ),
        )
        val file = writeBook("prefilter", calibreBytes(highlightJson(), highlightJson(uuid = "u-ctl")))
        val source = StubSource(ranges = mapOf(0 to (20 until 25)))
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals("只有对照记录落账", 1, importCalibreAnnotations(db, id, reader, source))
        }
        assertEquals("已落账的记录不应再解析，对照记录解析一次", 1, source.resolveCalls)
        val r = db.annotationsForBook(id).single { it.uuid == "u-cal" }
        assertEquals("区间不被旧附件条目覆盖", 6, r.charStart)
    }

    @Test
    fun newerCalibreUpdatesWholeRow() = runBlocking {
        // 同 uuid、附件时间更新 → 整条胜出（区间/批注/颜色全换），本地身份与 id 保留。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val local = db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, note = "旧批注",
                createdAt = 10L, updatedAt = TS_FEB - 1, uuid = "u-cal",
            ),
        )
        val file = writeBook("update", calibreBytes(highlightJson(notes = "新批注")))
        val source = StubSource(ranges = mapOf(0 to (6 until 11)))
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals(1, importCalibreAnnotations(db, id, reader, source))
        }
        val r = db.annotationsForBook(id).single()
        assertEquals(local.id, r.id)
        assertEquals("u-cal", r.uuid)
        assertEquals(6, r.charStart)
        assertEquals(11, r.charEnd)
        assertEquals("新批注", r.note)
        assertEquals(TS_FEB, r.updatedAt)
    }

    @Test
    fun tombstoneNewerDeletesLocal() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, updatedAt = TS_FEB - 1000, uuid = "u-del",
            ),
        )
        val file = writeBook("tombstone", calibreBytes(tombstoneJson("u-del")))
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals(1, importCalibreAnnotations(db, id, reader, StubSource()))
        }
        assertTrue(db.annotationsForBook(id).isEmpty())
        // 删除留墓碑：继续随自有附件向外传播。
        val tomb = db.deletedAnnotationsForBook(id).single()
        assertEquals("u-del", tomb.uuid)
        assertEquals(TS_FEB, tomb.deletedAt)
    }

    @Test
    fun tombstoneOlderKeepsLocal() = runBlocking {
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 0, charEnd = 3,
                kind = AnnotationKind.Highlight, updatedAt = TS_FEB - 1000, uuid = "u-del",
            ),
        )
        // 对照记录（不同 uuid、可定位）：证明解析成功，u-del 保留是「墓碑更旧」所致。
        val file = writeBook(
            "tombold",
            calibreBytes(tombstoneJson("u-del", ts = "2026-01-01T00:00:00Z"), highlightJson(uuid = "u-ctl")),
        )
        val source = StubSource(ranges = mapOf(0 to (6 until 11)))
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals("只有对照记录落账", 1, importCalibreAnnotations(db, id, reader, source))
        }
        val r = db.annotationsForBook(id).single { it.uuid == "u-del" }
        assertEquals("墓碑更旧：保留本地", 0, r.charStart)
        assertEquals(3, r.charEnd)
    }

    @Test
    fun localTombstoneBlocksRevival() = runBlocking {
        // 用户本地删掉导入过的笔记：Calibre 文件不会带这条删除，对账不得把它插回来。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val row = db.addAnnotation(
            Annotation(
                bookId = id, chapter = 0, charStart = 6, charEnd = 11,
                kind = AnnotationKind.Highlight, createdAt = TS_2020, updatedAt = TS_2020, uuid = "u-gone",
            ),
        )
        db.deleteAnnotation(row.id)
        val file = writeBook("revival", calibreBytes(highlightJson(uuid = "u-gone", ts = "2020-01-01T00:00:00Z")))
        val source = StubSource(ranges = mapOf(0 to (6 until 11)))
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals(0, importCalibreAnnotations(db, id, reader, source))
        }
        assertEquals("解析与定位须发生（落账被防复活拦下才算数）", 1, source.resolveCalls)
        assertTrue("本地已删的不复活", db.annotationsForBook(id).isEmpty())
    }

    @Test
    fun uuidlessEntryInsertsWithFreshUuid() = runBlocking {
        // 无 uuid（第三方坏文件）：无法对账，照插不误，写库侧赋新身份。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val file = writeBook("uuidless", calibreBytes(highlightJson(uuid = null)))
        val source = StubSource(ranges = mapOf(0 to (6 until 11)))
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals(1, importCalibreAnnotations(db, id, reader, source))
        }
        val r = db.annotationsForBook(id).single()
        assertNotNull("写库侧赋新 uuid", r.uuid)
        assertEquals(6, r.charStart)
    }

    @Test
    fun unresolvableRecordDoesNotDragOthers() = runBlocking {
        // 单条定位失败（章越界 + 无摘录）只丢自己，其余照进。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val file = writeBook(
            "mixed",
            calibreBytes(highlightJson(uuid = "u-ok", spine = 0), highlightJson(uuid = "u-bad", spine = 1)),
        )
        val source = StubSource(ranges = mapOf(0 to (6 until 11)))
        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals(1, importCalibreAnnotations(db, id, reader, source))
        }
        val r = db.annotationsForBook(id).single()
        assertEquals("u-ok", r.uuid)
    }

    // ---- P4-5：离线集合文件入口（与书内附件同一套对账核心） ----

    /** 集合文件字节：裸 JSON（无 base64 容器）。 */
    private fun collectionBytes(vararg records: String): ByteArray =
        """{"version":1,"type":"calibre_annotation_collection","annotations":[${records.joinToString(",")}]}"""
            .encodeToByteArray()

    /** 集合里的一条高亮（带 book_id/format，照 Calibre 导出形状）。 */
    private fun collectionRecord(
        uuid: String = "u-cal",
        spine: Int = 0,
        text: String = "world",
        notes: String? = null,
        bookId: Int? = 7,
        format: String? = "EPUB",
        ts: String = "2026-02-01T00:00:00Z",
    ): String {
        val base = highlightJson(uuid = uuid, spine = spine, text = text, notes = notes, ts = ts)
        val inner = base.removeSurrounding("{", "}")
        val extra = ArrayList<String>()
        if (bookId != null) extra += """"book_id":$bookId"""
        if (format != null) extra += """"format":"$format""""
        return "{" + (if (extra.isEmpty()) inner else inner + "," + extra.joinToString(",")) + "}"
    }

    @Test
    fun collectionImportSameSemantics() = runBlocking {
        // 集合入口与书内附件同一套语义：身份沿用、批注/摘录/时间照收。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val bytes = collectionBytes(collectionRecord(notes = "看一下"))
        val source = StubSource(ranges = mapOf(0 to (6 until 11)))
        assertEquals(1, importCalibreCollection(db, id, bytes, source))
        val r = db.annotationsForBook(id).single()
        assertEquals("u-cal", r.uuid)
        assertEquals(6, r.charStart)
        assertEquals(11, r.charEnd)
        assertEquals("看一下", r.note)
        assertEquals("world", r.quote)
        assertEquals(TS_FEB, r.updatedAt)
    }

    @Test
    fun collectionMultiBookRejected() = runBlocking {
        // 照 Calibre 规则：两本书的集合整份拒绝（不动库）。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val bytes = collectionBytes(collectionRecord(bookId = 7), collectionRecord(uuid = "u2", bookId = 8))
        val source = StubSource(ranges = mapOf(0 to (6 until 11)))
        assertEquals(0, importCalibreCollection(db, id, bytes, source))
        assertTrue(db.annotationsForBook(id).isEmpty())
    }

    @Test
    fun collectionForeignFormatSkipped() = runBlocking {
        // 非 EPUB 格式的记录跳过（定位指着别的文件）；EPUB 与无格式的照进。
        val db = freshDb()
        val id = db.addBook("T", null, "/b.epub", addedAt = 1L)
        val bytes = collectionBytes(
            collectionRecord(uuid = "u-mobi", format = "MOBI"),
            collectionRecord(uuid = "u-epub"),
            collectionRecord(uuid = "u-nofmt", format = null),
        )
        val source = StubSource(ranges = mapOf(0 to (6 until 11)))
        assertEquals("只有 EPUB 与无格式的记录落账", 2, importCalibreCollection(db, id, bytes, source))
        assertEquals(listOf("u-epub", "u-nofmt"), db.annotationsForBook(id).mapNotNull { it.uuid }.sorted())
    }

    private companion object {
        const val MAGIC = "encoding=json+base64:\n"

        /** 2026-02-01T00:00:00Z（python 算出）。 */
        const val TS_FEB = 1769904000000L

        /** 2020-01-01T00:00:00Z。 */
        const val TS_2020 = 1577836800000L
    }
}