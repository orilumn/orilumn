package orilumn.reader.data.annotation

import orilumn.reader.data.epub.CalibreTombstone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Calibre 服务器批注接口纯函数单测（可行性分析 §2.5、§5 P5-1）：下载链接身份解析
 * （新旧两种 href 形状、代理路径、书号后缀）、拉取 URL 构造、拉取响应解析
 * （键匹配宽容、匿名空响应、单条坏只丢自己、书签跳过）。
 */
class CalibreServerTest {

    // ---- parseCalibreGetHref ----

    @Test
    fun getHrefNewShapeLibraryIdInQuery() {
        val id = parseCalibreGetHref("http://h:8080/get/epub/42?library_id=abc")
        assertEquals(CalibreBookIdentity(42L, "abc"), id)
    }

    @Test
    fun getHrefOldShapeLibraryIdInPath() {
        val id = parseCalibreGetHref("http://h:8080/get/epub/42/abc")
        assertEquals(CalibreBookIdentity(42L, "abc"), id)
    }

    @Test
    fun getHrefUnderProxyPath() {
        // 书库挂在代理路径下：取最后一个 /get/ 段。
        val id = parseCalibreGetHref("http://h/books/library/get/epub/42?library_id=x")
        assertEquals(CalibreBookIdentity(42L, "x"), id)
    }

    @Test
    fun getHrefBookIdWithSuffixAndExtraParams() {
        // 书号带 _ 后缀（同书多格式链接）按前段取；其余查询参数不影响。
        val id = parseCalibreGetHref("http://h/get/epub/42_1?foo=1&library_id=x")
        assertEquals(CalibreBookIdentity(42L, "x"), id)
    }

    @Test
    fun getHrefIgnoresFragmentAndCase() {
        val id = parseCalibreGetHref("http://h/get/epub/42?Library_ID=x#frag")
        assertEquals(CalibreBookIdentity(42L, "x"), id)
    }

    @Test
    fun getHrefRejectsGarbage() {
        assertNull(parseCalibreGetHref("http://h/other/epub/42")) // 没有 /get/
        assertNull(parseCalibreGetHref("http://h/get/epub/notanumber")) // 书号非数字
        assertNull(parseCalibreGetHref("http://h/get/epub/0?library_id=x")) // 书号非正
        assertNull(parseCalibreGetHref("http://h/get/")) // 段数为空
    }

    @Test
    fun getHrefLibraryIdMissingIsNotNull() {
        // 老链接或代理改写丢了库号：书号照收、库号 null（同步入口对这本书不可用）。
        val id = parseCalibreGetHref("http://h/get/epub/42")
        assertEquals(CalibreBookIdentity(42L, null), id)
        // 查询参数值为空同样落 null。
        assertNull(parseCalibreGetHref("http://h/get/epub/42?library_id=").let { it?.libraryId })
    }

    // ---- URL 构造 ----

    @Test
    fun urlShapesAndTrailingSlash() {
        assertEquals(
            "http://h/opds/book-get-annotations/lib/42-EPUB",
            calibreAnnotationsGetUrl("http://h/opds/", "lib", 42L),
        )
    }

    @Test
    fun serverRootFromFeedUrl() {
        // 直连：feed 在 /opds、根、或裸主机——接口都在服务器根。
        assertEquals("http://h:8080", calibreServerRoot("http://h:8080/opds"))
        assertEquals("http://h:8080", calibreServerRoot("http://h:8080/opds/"))
        assertEquals("http://h:8080", calibreServerRoot("http://h:8080/"))
        assertEquals("http://h:8080", calibreServerRoot("http://h:8080"))
        // 保留前缀的代理：挂载前缀保留，接口随前缀走。
        assertEquals("http://h/calibre", calibreServerRoot("http://h/calibre/opds"))
        // 查询与锚点丢弃。
        assertEquals("http://h:8080", calibreServerRoot("http://h:8080/opds?with_books=0#x"))
    }

    // ---- parseCalibreServerAnnotations ----

    private fun response(vararg records: String): ByteArray =
        """{"42:EPUB":{"last_read_positions":[],"annotations_map":{"highlight":[${records.joinToString(",")}]}}}"""
            .encodeToByteArray()

    @Test
    fun parseResponseHighlightsAndTombstones() {
        val parsed = parseCalibreServerAnnotations(
            response(
                """{"type":"highlight","uuid":"u1","spine_index":2,"start_cfi":"/2/4/2/1:6","end_cfi":"/2/4/2/1:11","highlighted_text":"hello","notes":"看一下","timestamp":"2026-02-01T00:00:00.000Z","style":{"type":"builtin","kind":"color","which":"yellow"}}""",
                """{"type":"highlight","removed":true,"uuid":"u-del","timestamp":"2026-02-02T00:00:00.000Z"}""",
            ),
            42L,
        )
        assertTrue(parsed != null)
        val p = parsed!!
        assertEquals(1, p.entries.size)
        val e = p.entries.single()
        assertEquals("u1", e.uuid)
        assertEquals(2, e.spineIndex)
        assertEquals("/2/4/2/1:6", e.startCfi)
        assertEquals("hello", e.text)
        assertEquals("看一下", e.note)
        assertEquals(AnnotationKind.Highlight, e.kind)
        assertEquals(0xFFFFEB6B.toInt(), e.color)
        // 时间戳往返：写出形状（毫秒精度）解回同一毫秒（2026-02-01T00:00:00Z）。
        assertEquals(1769904000000L, e.timestampMs)
        assertEquals(1, p.tombstones.size)
        // 2026-02-02T00:00:00Z = 2026-02-01 + 86400s。
        assertEquals(CalibreTombstone("u-del", 1769904000000L + 86400000L), p.tombstones.single())
    }

    @Test
    fun parseAnonymousEmptyMap() {
        val parsed = parseCalibreServerAnnotations("""{"42:EPUB":{"annotations_map":{}}}""".encodeToByteArray(), 42L)
        assertTrue(parsed != null)
        assertTrue(parsed!!.entries.isEmpty())
        assertTrue(parsed.tombstones.isEmpty())
    }

    @Test
    fun parseMissingAnnotationsMapIsEmpty() {
        // 老版本服务器只回 last_read_positions：当无笔记，不是错。
        val parsed = parseCalibreServerAnnotations("""{"42:EPUB":{"last_read_positions":[]}}""".encodeToByteArray(), 42L)
        assertTrue(parsed != null)
        assertTrue(parsed!!.entries.isEmpty())
    }

    @Test
    fun parseKeyFormatCaseInsensitive() {
        // 响应键格式段大小写与请求不同（数据库层统一大写、回显随请求）也认。
        val parsed = parseCalibreServerAnnotations(
            """{"42:epub":{"annotations_map":{"highlight":[{"type":"highlight","uuid":"u","spine_index":0,"timestamp":"2026-02-01T00:00:00.000Z"}]}}}"""
                .encodeToByteArray(),
            42L,
        )
        assertEquals(1, parsed?.entries?.size)
    }

    @Test
    fun parseSingleUnmatchedKeyAccepted() {
        // 键形对不上但只有一条：照收（服务器键形微调不中断同步）。
        val parsed = parseCalibreServerAnnotations(
            """{"99:EPUB":{"annotations_map":{"highlight":[{"type":"highlight","uuid":"u","spine_index":0,"timestamp":"2026-02-01T00:00:00.000Z"}]}}}"""
                .encodeToByteArray(),
            42L,
        )
        assertEquals(1, parsed?.entries?.size)
    }

    @Test
    fun parseMultipleUnmatchedKeysRejected() {
        // 多条又对不上：不知道哪条是本书的，整份拒。
        val parsed = parseCalibreServerAnnotations(
            """{"1:EPUB":{"annotations_map":{}},"2:EPUB":{"annotations_map":{}}}""".encodeToByteArray(),
            42L,
        )
        assertNull(parsed)
    }

    @Test
    fun parseBrokenRecordDroppedOnlyItself() {
        val parsed = parseCalibreServerAnnotations(
            response(
                """{"type":"highlight","uuid":"ok","spine_index":1,"timestamp":"2026-02-01T00:00:00.000Z"}""",
                """{"type":"highlight","uuid":"no-spine","timestamp":"2026-02-01T00:00:00.000Z"}""", // 缺 spine_index
                """{"type":"bookmark","title":"书签","timestamp":"2026-02-01T00:00:00.000Z"}""", // 不是笔记
                """not-an-object""", // 不是对象
            ),
            42L,
        )
        assertTrue(parsed != null)
        val p = parsed!!
        assertEquals(listOf("ok"), p.entries.map { it.uuid })
        assertTrue(p.tombstones.isEmpty())
    }

    @Test
    fun parseNonObjectRejected() {
        assertNull(parseCalibreServerAnnotations("""[1,2]""".encodeToByteArray(), 42L))
        assertNull(parseCalibreServerAnnotations("not json".encodeToByteArray(), 42L))
    }

    @Test
    fun realServerResponseIsParsed() {
        // 真机契约回归（2026-12-21，Calibre 9.21 内容服务器 --enable-local-write 实测拉取原样应答）：
        // 键 `1:EPUB`、活跃高亮带中文 notes、极简墓碑（removed 整条替换后只剩 type/uuid/timestamp）、
        // 带余字段墓碑（removed 但残留旧字段）三种一并照收——解析器逐字段还原、墓碑只取 uuid+时间。
        val realResponse = """{"1:EPUB": {"last_read_positions": [], "annotations_map": {"highlight": [{"type": "highlight", "uuid": "fx-live", "timestamp": "2026-02-05T00:00:00.000Z", "spine_index": 1, "start_cfi": "/2/4/2/1:6", "end_cfi": "/2/4/2/1:11", "highlighted_text": "Chapter", "notes": "批注文字", "style": {"type": "builtin", "kind": "color", "which": "yellow"}}, {"type": "highlight", "uuid": "srv-new", "timestamp": "2026-02-04T00:00:00.000Z", "removed": true}, {"type": "highlight", "uuid": "srv-test-1", "timestamp": "2026-02-03T00:00:00.000Z", "spine_index": 0, "start_cfi": "/2/4/2/1:6", "end_cfi": "/2/4/2/1:11", "highlighted_text": "WORLD-NEW", "style": {"type": "builtin", "kind": "color", "which": "yellow"}, "notes": "更新", "removed": true}]}}}"""
            .encodeToByteArray()
        val parsed = parseCalibreServerAnnotations(realResponse, 1L)
        assertTrue(parsed != null)
        val p = parsed!!
        // 活跃高亮逐字段还原（中文 notes、内置黄色、spine_index 1）。
        assertEquals(1, p.entries.size)
        val e = p.entries.single()
        assertEquals("fx-live", e.uuid)
        assertEquals(1, e.spineIndex)
        assertEquals("/2/4/2/1:6", e.startCfi)
        assertEquals("/2/4/2/1:11", e.endCfi)
        assertEquals("Chapter", e.text)
        assertEquals("批注文字", e.note)
        assertEquals(AnnotationKind.Highlight, e.kind)
        assertEquals(0xFFFFEB6B.toInt(), e.color)
        assertEquals(1770249600000L, e.timestampMs)
        // 两条墓碑：极简（srv-new）与带余字段（srv-test-1）都只取 uuid+时间，余字段忽略。
        assertEquals(2, p.tombstones.size)
        assertEquals(1770163200000L, p.tombstones.first { it.uuid == "srv-new" }.deletedAtMs)
        assertEquals(1770076800000L, p.tombstones.first { it.uuid == "srv-test-1" }.deletedAtMs)
    }
}