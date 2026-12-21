package orilumn.reader.data.annotation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle
import orilumn.reader.data.epub.CalibreCollectionRecord
import orilumn.reader.data.epub.CalibreTombstone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Calibre 服务器批注接口纯函数单测（可行性分析 §2.5、§5 P5-1）：下载链接身份解析
 * （新旧两种 href 形状、代理路径、书号后缀）、拉/推 URL 构造、拉取响应解析
 * （键匹配宽容、匿名空响应、单条坏只丢自己、书签跳过）、推送体形状
 * （全字段、无来源标注、墓碑自带 type）与推送→解析往返。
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
        assertEquals(
            "http://h/opds/book-update-annotations/lib/42/epub",
            calibreAnnotationsUpdateUrl("http://h/opds", "lib", 42L, "epub"),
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

    // ---- buildCalibreServerUpdate ----

    private fun record(
        uuid: String,
        spine: Int = 2,
        startCfi: String? = "/2/4/2/1:6",
        endCfi: String? = "/2/4/2/1:11",
        kind: AnnotationKind = AnnotationKind.Underline,
        color: Int? = 0xFFFF0000.toInt(),
        lineStyle: AnnotationLineStyle = AnnotationLineStyle.Wavy,
        note: String? = null,
        updatedAt: Long = 1769904000000L,
    ): CalibreCollectionRecord = CalibreCollectionRecord(
        uuid = uuid,
        chapter = spine,
        startCfi = startCfi,
        endCfi = endCfi,
        highlightedText = "hello",
        note = note,
        kind = kind,
        color = color,
        lineStyle = lineStyle,
        updatedAt = updatedAt,
    )

    private fun parseRoot(bytes: ByteArray) = Json.parseToJsonElement(bytes.decodeToString()).jsonObject

    @Test
    fun updateBodyCarriesFullRecordsAndTombstones() {
        val body = buildCalibreServerUpdate(
            listOf(record("u1", note = "批注"), record("u2", startCfi = null, endCfi = null, kind = AnnotationKind.Highlight, color = null)),
            listOf(CalibreTombstone("u-del", 1769990400000L)),
        )
        val arr = parseRoot(body)["highlight"]!!.jsonArray
        assertEquals(3, arr.size)
        val r1 = arr[0].jsonObject
        assertEquals("highlight", r1["type"]!!.jsonPrimitive.content)
        assertEquals("u1", r1["uuid"]!!.jsonPrimitive.content)
        assertEquals("批注", r1["notes"]!!.jsonPrimitive.content)
        assertEquals("/2/4/2/1:6", r1["start_cfi"]!!.jsonPrimitive.content)
        assertTrue(r1["style"] != null)
        // 来源标注不进推送体（服务器从 URL 知道书与格式）。
        assertNull(r1["book_id"])
        assertNull(r1["format"])
        // 无 CFI 的记录照推、不写空键（摘录兜底定位）。
        val r2 = arr[1].jsonObject
        assertNull(r2["start_cfi"])
        assertNull(r2["notes"])
        // 墓碑：removed + uuid + type，无位置。
        val t = arr[2].jsonObject
        assertEquals(true, t["removed"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("u-del", t["uuid"]!!.jsonPrimitive.content)
        assertNull(t["start_cfi"])
    }

    @Test
    fun updateRoundTripsThroughParse() {
        // 推送体包进拉取响应形状再解：字段逐位还原（时间戳纯算术往返、划线三件套逐位还原）。
        val ts = 1769904000123L
        val body = buildCalibreServerUpdate(
            listOf(record("u1", note = "批注", updatedAt = ts), record("u2", startCfi = null, kind = AnnotationKind.Highlight, color = 0xFFC0ED72.toInt(), lineStyle = AnnotationLineStyle.Straight)),
            listOf(CalibreTombstone("u-del", ts + 5000)),
        )
        val wrapped = """{"42:EPUB":{"annotations_map":${body.decodeToString()}}}""".encodeToByteArray()
        val parsed = parseCalibreServerAnnotations(wrapped, 42L)
        assertTrue(parsed != null)
        val p = parsed!!
        assertEquals(2, p.entries.size)
        val e1 = p.entries.first { it.uuid == "u1" }
        assertEquals("/2/4/2/1:6", e1.startCfi)
        assertEquals("/2/4/2/1:11", e1.endCfi)
        assertEquals("批注", e1.note)
        assertEquals(AnnotationKind.Underline, e1.kind)
        assertEquals(0xFFFF0000.toInt(), e1.color)
        assertEquals(AnnotationLineStyle.Wavy, e1.lineStyle)
        assertEquals(ts, e1.timestampMs)
        val e2 = p.entries.first { it.uuid == "u2" }
        assertNull(e2.startCfi)
        assertEquals(AnnotationKind.Highlight, e2.kind)
        assertEquals(0xFFC0ED72.toInt(), e2.color)
        assertEquals(listOf(CalibreTombstone("u-del", ts + 5000)), p.tombstones)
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