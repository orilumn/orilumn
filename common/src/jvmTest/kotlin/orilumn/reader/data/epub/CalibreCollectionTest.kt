package orilumn.reader.data.epub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Calibre 离线集合文件单测（可行性分析 §2.5、§5 P4-5）：容器校验（版本/类型/数组/单本书）、
 * 记录级宽容（坏条只丢自己、书签跳过、墓碑照收）、格式过滤（非 EPUB 跳过、无格式照收）、
 * 写出侧往返（build → parse 逐字段还原）、时间戳形状（查看器同款、纯算术往返）、
 * 样式正向映射（内置五色精确、自定义装饰三件套、alpha 非 FF 写八位）。
 */
class CalibreCollectionTest {

    private fun record(
        uuid: String = "u1",
        spine: Int = 0,
        text: String = "world",
        notes: String? = null,
        style: String = """{"type":"builtin","kind":"color","which":"yellow"}""",
        ts: String = "2026-02-01T00:00:00Z",
        bookId: Int? = 7,
        format: String? = "EPUB",
    ): String {
        val parts = ArrayList<String>()
        parts += """"type":"highlight""""
        parts += """"uuid":"$uuid""""
        parts += """"spine_index":$spine"""
        parts += """"start_cfi":"/2/4/2/1:6","end_cfi":"/2/4/2/1:11""""
        parts += """"highlighted_text":"$text""""
        if (notes != null) parts += """"notes":"$notes""""
        parts += """"style":$style"""
        parts += """"timestamp":"$ts""""
        if (bookId != null) parts += """"book_id":$bookId"""
        if (format != null) parts += """"format":"$format""""
        return "{" + parts.joinToString(",") + "}"
    }

    private fun collection(vararg records: String): ByteArray =
        ("""{"version":1,"type":"calibre_annotation_collection","annotations":[${records.joinToString(",")}]}""")
            .encodeToByteArray()

    @Test
    fun parseValidCollection() {
        val parsed = parseCalibreCollection(
            collection(
                record(notes = "看一下"),
                """{"type":"highlight","removed":true,"uuid":"u-del","timestamp":"2026-02-01T00:00:00Z","book_id":7,"format":"EPUB"}""",
            ),
        )
        assertTrue(parsed != null)
        val p = parsed!!
        assertEquals(0, p.skippedForeignFormat)
        val h = p.bookmarks.entries.single()
        assertEquals("u1", h.uuid)
        assertEquals(0, h.spineIndex)
        assertEquals("/2/4/2/1:6", h.startCfi)
        assertEquals("/2/4/2/1:11", h.endCfi)
        assertEquals("world", h.text)
        assertEquals("看一下", h.note)
        assertEquals(AnnotationKind.Highlight, h.kind)
        assertEquals(0xFFFFEB6B.toInt(), h.color)
        assertEquals(TS_FEB, h.timestampMs)
        val t = p.bookmarks.tombstones.single()
        assertEquals("u-del", t.uuid)
        assertEquals(TS_FEB, t.deletedAtMs)
    }

    @Test
    fun rejectBadContainer() {
        assertNull(parseCalibreCollection("""{"version":2,"type":"calibre_annotation_collection","annotations":[]}""".encodeToByteArray()))
        assertNull(parseCalibreCollection("""{"version":1,"type":"something_else","annotations":[]}""".encodeToByteArray()))
        assertNull(parseCalibreCollection("""{"version":1,"type":"calibre_annotation_collection","annotations":{}}""".encodeToByteArray()))
        assertNull(parseCalibreCollection("not json".encodeToByteArray()))
        assertNull(parseCalibreCollection("[]".encodeToByteArray()))
    }

    @Test
    fun rejectMultipleBooks() {
        // 照 Calibre 导入规则：带 book_id 的记录指向两本书 → 整份拒绝。
        assertNull(parseCalibreCollection(collection(record(bookId = 7), record(uuid = "u2", bookId = 8))))
    }

    @Test
    fun viewerFormatWithoutBookIdAccepted() {
        // 查看器导出的集合不带 book_id/format：照收（无法做单本书校验，也不校验格式）。
        val parsed = parseCalibreCollection(collection(record(bookId = null, format = null)))
        assertTrue(parsed != null)
        assertEquals(1, parsed!!.bookmarks.entries.size)
    }

    @Test
    fun foreignFormatSkipped() {
        val parsed = parseCalibreCollection(
            collection(record(format = "MOBI"), record(uuid = "u2", format = "epub"), record(uuid = "u3", format = null)),
        )
        assertTrue(parsed != null)
        val p = parsed!!
        assertEquals(1, p.skippedForeignFormat)
        assertEquals(listOf("u2", "u3"), p.bookmarks.entries.map { it.uuid })
    }

    @Test
    fun brokenRecordDroppedOnlyItself() {
        // 缺 spine_index 的坏条只丢自己；书签/阅读位置跳过；其余照收。
        val parsed = parseCalibreCollection(
            collection(
                """{"type":"highlight","uuid":"u-bad","timestamp":"2026-02-01T00:00:00Z","book_id":7,"format":"EPUB"}""",
                """{"type":"bookmark","title":"b","pos_type":"epubcfi","pos":"epubcfi(/2/4/2/1:0)","timestamp":"2026-02-01T00:00:00Z","book_id":7,"format":"EPUB"}""",
                record(uuid = "u-ok"),
            ),
        )
        assertTrue(parsed != null)
        val p = parsed!!
        assertEquals(listOf("u-ok"), p.bookmarks.entries.map { it.uuid })
        assertTrue(p.bookmarks.tombstones.isEmpty())
    }

    @Test
    fun bookmarkTombstoneSkipped() {
        // 书签墓碑用 title 不用 uuid：跳过（只对笔记有意义）。
        val parsed = parseCalibreCollection(
            collection(
                """{"type":"bookmark","removed":true,"title":"b","timestamp":"2026-02-01T00:00:00Z","book_id":7,"format":"EPUB"}""",
                record(),
            ),
        )
        assertTrue(parsed != null)
        val p = parsed!!
        assertTrue(p.bookmarks.tombstones.isEmpty())
        assertEquals(1, p.bookmarks.entries.size)
    }

    @Test
    fun serializeRoundTrip() {
        val records = listOf(
            CalibreCollectionRecord(
                uuid = "u1", chapter = 3, startCfi = "/2/4/2/1:6", endCfi = "/2/4/2/1:11",
                highlightedText = "hello world", note = "批注", kind = AnnotationKind.Highlight,
                color = 0xFFFFEB6B.toInt(), lineStyle = AnnotationLineStyle.Straight, updatedAt = TS_FEB,
            ),
            CalibreCollectionRecord(
                uuid = "u2", chapter = 0, startCfi = null, endCfi = null,
                highlightedText = "no cfi", note = null, kind = AnnotationKind.Underline,
                color = null, lineStyle = AnnotationLineStyle.Wavy, updatedAt = TS_FEB + 123,
            ),
        )
        val bytes = buildCalibreCollection(records, bookId = 42)
        val parsed = parseCalibreCollection(bytes)
        assertTrue("写出侧必须过自家读入校验", parsed != null)
        val entries = parsed!!.bookmarks.entries
        assertEquals(2, entries.size)
        val a = entries.first { it.uuid == "u1" }
        assertEquals(3, a.spineIndex)
        assertEquals("/2/4/2/1:6", a.startCfi)
        assertEquals("/2/4/2/1:11", a.endCfi)
        assertEquals("hello world", a.text)
        assertEquals("批注", a.note)
        assertEquals(AnnotationKind.Highlight, a.kind)
        assertEquals(0xFFFFEB6B.toInt(), a.color)
        assertEquals(TS_FEB, a.timestampMs)
        val b = entries.first { it.uuid == "u2" }
        assertNull("无 CFI 记录照写，只是无位置", b.startCfi)
        assertNull(b.endCfi)
        assertEquals(AnnotationKind.Underline, b.kind)
        assertEquals("自定义装饰读回逐位还原", AnnotationLineStyle.Wavy, b.lineStyle)
        assertEquals(TS_FEB + 123, b.timestampMs)
    }

    @Test
    fun serializedRecordShapeMatchesCalibreValidation() {
        // 照 cmd_annotations.py 的导入校验逐条核对：book_id 正整数、format 非空、
        // uuid/timestamp 非空串、style 值全字符串、无 CFI/notes 键可缺席。
        val bytes = buildCalibreCollection(
            listOf(
                CalibreCollectionRecord(
                    uuid = "u1", chapter = 0, startCfi = "/2/4/2/1:0", endCfi = "/2/4/2/1:3",
                    highlightedText = "ab", note = null, kind = AnnotationKind.Highlight,
                    color = 0x80FF0000.toInt(), lineStyle = AnnotationLineStyle.Straight, updatedAt = 1769904000123,
                ),
            ),
            bookId = 9,
        )
        val root = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        assertEquals(1, root["version"]?.jsonPrimitive?.content?.toInt())
        assertEquals("calibre_annotation_collection", root["type"]?.jsonPrimitive?.content)
        val rec = root["annotations"]!!.jsonArray.single().jsonObject
        assertEquals("highlight", rec["type"]?.jsonPrimitive?.content)
        assertEquals("u1", rec["uuid"]?.jsonPrimitive?.content)
        assertEquals("2026-02-01T00:00:00.123Z", rec["timestamp"]?.jsonPrimitive?.content)
        assertEquals(0, rec["spine_index"]?.jsonPrimitive?.content?.toInt())
        assertEquals(9, rec["book_id"]?.jsonPrimitive?.content?.toInt())
        assertEquals("EPUB", rec["format"]?.jsonPrimitive?.content)
        assertTrue("notes 空则不写键", rec["notes"] == null)
        val style = rec["style"]!!.jsonObject
        for (v in style.values) {
            val prim = v as? kotlinx.serialization.json.JsonPrimitive
            assertTrue("style 值必须全为字符串（Calibre 导入校验）", prim != null && prim.isString)
        }
        // alpha 非 FF → 八位 hex，读回逐位还原。
        assertEquals("#80ff0000", style["background-color"]?.jsonPrimitive?.content)
    }

    @Test
    fun timestampFormatAndRoundTrip() {
        assertEquals("2026-02-01T00:00:00.000Z", formatIso8601Utc(TS_FEB))
        assertEquals("2020-01-01T00:00:00.000Z", formatIso8601Utc(TS_2020))
        assertEquals("2026-01-01T00:00:00.000Z", formatIso8601Utc(TS_2026))
        assertEquals("2026-02-01T00:00:00.123Z", formatIso8601Utc(TS_FEB + 123))
        assertEquals("1970-01-01T00:00:00.000Z", formatIso8601Utc(0))
        // 往返：写出的形状必须被自家 ISO 解析逐毫秒还原。
        for (ms in listOf(0L, 1L, 999L, TS_2020, TS_FEB, TS_FEB + 123, TS_FEB + 999, 1767225599999L)) {
            assertEquals(ms, parseIso8601ToEpochMs(formatIso8601Utc(ms)))
        }
    }

    @Test
    fun styleMappingHighlight() {
        assertEquals(mapOf("type" to "builtin", "kind" to "color", "which" to "yellow"), calibreStyleFor(AnnotationKind.Highlight, 0xFFFFEB6B.toInt(), AnnotationLineStyle.Straight))
        assertEquals("green", calibreStyleFor(AnnotationKind.Highlight, 0xFFC0ED72.toInt(), AnnotationLineStyle.Straight)["which"])
        assertEquals("blue", calibreStyleFor(AnnotationKind.Highlight, 0xFFADD8FF.toInt(), AnnotationLineStyle.Straight)["which"])
        assertEquals("red", calibreStyleFor(AnnotationKind.Highlight, 0xFFFFB0CA.toInt(), AnnotationLineStyle.Straight)["which"])
        assertEquals("purple", calibreStyleFor(AnnotationKind.Highlight, 0xFFD9B2FF.toInt(), AnnotationLineStyle.Straight)["which"])
        assertEquals("无色 = 默认黄", "yellow", calibreStyleFor(AnnotationKind.Highlight, null, AnnotationLineStyle.Straight)["which"])
        val custom = calibreStyleFor(AnnotationKind.Highlight, 0xFF123456.toInt(), AnnotationLineStyle.Straight)
        assertEquals(mapOf("type" to "custom", "kind" to "color", "background-color" to "#123456"), custom)
    }

    @Test
    fun styleMappingUnderline() {
        val wavy = calibreStyleFor(AnnotationKind.Underline, null, AnnotationLineStyle.Wavy)
        assertEquals(mapOf("type" to "custom", "kind" to "decoration", "text-decoration-line" to "underline", "text-decoration-style" to "wavy"), wavy)
        assertEquals("dashed", calibreStyleFor(AnnotationKind.Underline, null, AnnotationLineStyle.Dashed)["text-decoration-style"])
        assertEquals("solid", calibreStyleFor(AnnotationKind.Underline, null, AnnotationLineStyle.Straight)["text-decoration-style"])
        val withColor = calibreStyleFor(AnnotationKind.Underline, 0xFFFF0000.toInt(), AnnotationLineStyle.Wavy)
        assertEquals("#ff0000", withColor["text-decoration-color"])
    }

    /**
     * 真机契约回归（2026-12-21，Calibre 9.21 实测 `calibredb annotations export` 原样导出）：
     * 导出带我们从不写的 `user`/`user_type` 键、字段按字母序、`notes` 可缺失、自定义装饰可不带
     * `text-decoration-color`。解析器须照收且逐字段还原——这是「合同照源码核对」之外的真机防线。
     */
    @Test
    fun realCalibreExportIsReadBack() {
        val realExport = """
            {
              "annotations": [
                {
                  "book_id": 1,
                  "end_cfi": "/2/4/2/1:7",
                  "format": "EPUB",
                  "highlighted_text": "Chapter",
                  "spine_index": 1,
                  "start_cfi": "/2/4/2/1:0",
                  "style": {
                    "kind": "decoration",
                    "text-decoration-line": "underline",
                    "text-decoration-style": "wavy",
                    "type": "custom"
                  },
                  "timestamp": "2026-02-02T00:00:00.000Z",
                  "type": "highlight",
                  "user": "viewer",
                  "user_type": "local",
                  "uuid": "u2"
                },
                {
                  "book_id": 1,
                  "end_cfi": "/2/4/2/1:11",
                  "format": "EPUB",
                  "highlighted_text": "world",
                  "notes": "看一下",
                  "spine_index": 0,
                  "start_cfi": "/2/4/2/1:6",
                  "style": {
                    "kind": "color",
                    "type": "builtin",
                    "which": "yellow"
                  },
                  "timestamp": "2026-02-01T00:00:00.000Z",
                  "type": "highlight",
                  "user": "viewer",
                  "user_type": "local",
                  "uuid": "u1"
                }
              ],
              "type": "calibre_annotation_collection",
              "version": 1
            }
        """.trimIndent().encodeToByteArray()
        val parsed = requireNotNull(parseCalibreCollection(realExport))
        assertEquals(0, parsed.skippedForeignFormat)
        val entries = parsed.bookmarks.entries
        assertEquals(2, entries.size)
        val u1 = entries.single { it.uuid == "u1" }
        assertEquals("world", u1.text)
        assertEquals("看一下", u1.note)
        assertEquals(AnnotationKind.Highlight, u1.kind)
        assertEquals(0xFFFFEB6B.toInt(), u1.color)
        assertEquals(0, u1.spineIndex)
        assertEquals("/2/4/2/1:6", u1.startCfi)
        assertEquals(TS_FEB, u1.timestampMs)
        val u2 = entries.single { it.uuid == "u2" }
        assertEquals("Chapter", u2.text)
        assertNull("无 notes 键 → null", u2.note)
        assertEquals(AnnotationKind.Underline, u2.kind)
        assertNull("自定义装饰无 text-decoration-color → 无色", u2.color)
        assertEquals(AnnotationLineStyle.Wavy, u2.lineStyle)
        assertEquals(1, u2.spineIndex)
    }

    private companion object {
        /** 2026-02-01T00:00:00Z（python 算出）。 */
        const val TS_FEB = 1769904000000L

        /** 2020-01-01T00:00:00Z。 */
        const val TS_2020 = 1577836800000L

        /** 2026-01-01T00:00:00Z。 */
        const val TS_2026 = 1767225600000L
    }
}
