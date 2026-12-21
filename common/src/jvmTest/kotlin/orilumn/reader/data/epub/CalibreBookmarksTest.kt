package orilumn.reader.data.epub

import java.util.Base64 as JBase64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle

/**
 * Calibre 书内附件解析（可行性分析 §2.1–§2.3）。
 *
 * 锁的事：
 *  1. 容器文法：magic 前缀 + base64 每 80 字符插换行（照 Calibre 写侧逐字节对拍）；
 *     旧格式（无前缀）不读——回 null；
 *  2. 记录筛选：只收 highlight 与它的墓碑；bookmark / last-read 一律跳过；
 *  3. 样式映射：内置五色 / wavy / strikeout / 自定义色与装饰 → 本应用类型+颜色+线型；
 *  4. 时间戳：ISO-8601 各形状 → epoch 毫秒（期望值由 python datetime 算出，非手算）；
 *  5. 坏输入：整份坏回 null，单条坏只丢自己。
 */
class CalibreBookmarksTest {

    /** 照 Calibre 写侧组容器：magic + base64（每 80 字符插 \n）。 */
    private fun container(json: String): ByteArray {
        val b64 = JBase64.getEncoder().encodeToString(json.toByteArray())
        val lines = b64.chunked(80).joinToString("\n")
        return ("encoding=json+base64:\n" + lines).toByteArray()
    }

    private val highlightJson =
        """{"type":"highlight","uuid":"u-1","timestamp":"2026-01-01T00:00:00+00:00",
           |"spine_index":2,"start_cfi":"/2/4/2/1:0","end_cfi":"/2/4/2/1:3",
           |"highlighted_text":"读书","notes":"笔记","style":{"type":"builtin","kind":"color","which":"yellow"}}""".trimMargin()

    @Test
    fun containerWithLineBreaksParses() {
        val parsed = parseCalibreBookmarks(container("[$highlightJson]"))
        assertTrue("容器应可解析", parsed != null)
        val e = parsed!!.entries.single()
        assertEquals("u-1", e.uuid)
        assertEquals(2, e.spineIndex)
        assertEquals("/2/4/2/1:0", e.startCfi)
        assertEquals("/2/4/2/1:3", e.endCfi)
        assertEquals("读书", e.text)
        assertEquals("笔记", e.note)
        assertEquals(1767225600000L, e.timestampMs)
    }

    @Test
    fun legacyFormatIsNotRead() {
        // 旧格式（无 magic 前缀）只有书签/阅读位置，没有高亮——不读。
        assertNull(parseCalibreBookmarks("[{}]".toByteArray()))
        assertNull(parseCalibreBookmarks("".toByteArray()))
    }

    @Test
    fun brokenInputsReturnNull() {
        assertNull(parseCalibreBookmarks("encoding=json+base64:\n!!!!not-base64!!!!".toByteArray()))
        assertNull(parseCalibreBookmarks(container("{\"not\":\"array\"}")))
    }

    @Test
    fun emptyArrayParsesToEmpty() {
        val parsed = parseCalibreBookmarks(container("[]"))
        assertTrue(parsed != null)
        assertTrue(parsed!!.entries.isEmpty())
        assertTrue(parsed.tombstones.isEmpty())
    }

    @Test
    fun onlyHighlightsAndTheirTombstonesAreKept() {
        val json =
            "[" + highlightJson + "," +
            """{"type":"bookmark","title":"b","pos_type":"epubcfi","pos":"epubcfi(/2/4)","timestamp":"2026-01-01T00:00:00+00:00"}""" + "," +
            """{"type":"last-read","pos":"epubcfi(/2/4)","pos_type":"epubcfi","timestamp":"2026-01-01T00:00:00+00:00"}""" + "," +
            """{"removed":true,"type":"highlight","uuid":"u-1","timestamp":"2026-02-01T00:00:00+00:00"}""" + "," +
            """{"removed":true,"type":"bookmark","title":"b","timestamp":"2026-02-01T00:00:00+00:00"}""" + "]"
        val parsed = parseCalibreBookmarks(container(json))
        assertTrue(parsed != null)
        assertEquals("只留高亮条目", 1, parsed!!.entries.size)
        assertEquals("书签墓碑（无 uuid）不进", 1, parsed.tombstones.size)
        assertEquals("u-1", parsed.tombstones[0].uuid)
        assertEquals(1769904000000L, parsed.tombstones[0].deletedAtMs)
    }

    @Test
    fun badRecordsAreDroppedIndividually() {
        val noSpine = """{"type":"highlight","uuid":"u-2","start_cfi":"/2/4/2/1:0"}"""
        // 字段显式为 null 的记录（第三方文件什么都写得出来）：只丢坏字段，条目照收。
        val nullFields =
            """{"type":"highlight","uuid":"u-3","timestamp":"2026-01-01T00:00:00+00:00",
               |"spine_index":0,"start_cfi":null,"end_cfi":null,"highlighted_text":null,"notes":null,
               |"style":null}""".trimMargin()
        val parsed = parseCalibreBookmarks(container("[$noSpine,$nullFields,$highlightJson]"))
        assertTrue(parsed != null)
        assertEquals("坏条只丢自己，null 字段条照收", 2, parsed!!.entries.size)
        val nulled = parsed.entries.first { it.uuid == "u-3" }
        assertNull(nulled.startCfi)
        assertNull(nulled.endCfi)
        assertNull(nulled.note)
        assertEquals(orilumn.reader.data.annotation.AnnotationKind.Highlight, nulled.kind)
        assertNull("style 为 null → 无色", nulled.color)
        assertEquals("u-1", parsed.entries.first { it.uuid == "u-1" }.uuid)
    }

    @Test
    fun builtinColorsMapToHighlightArgb() {
        assertEquals(0xFFFFEB6B.toInt(), styleOf("""{"type":"builtin","kind":"color","which":"yellow"}""").second)
        assertEquals(0xFFC0ED72.toInt(), styleOf("""{"type":"builtin","kind":"color","which":"green"}""").second)
        assertEquals(0xFFADD8FF.toInt(), styleOf("""{"type":"builtin","kind":"color","which":"blue"}""").second)
        assertEquals(0xFFFFB0CA.toInt(), styleOf("""{"type":"builtin","kind":"color","which":"red"}""").second)
        assertEquals(0xFFD9B2FF.toInt(), styleOf("""{"type":"builtin","kind":"color","which":"purple"}""").second)
    }

    @Test
    fun builtinDecorationsMapToUnderline() {
        val wavy = styleOf("""{"type":"builtin","kind":"decoration","which":"wavy"}""")
        assertEquals(AnnotationKind.Underline, wavy.first)
        assertEquals(AnnotationLineStyle.Wavy, wavy.third)
        val strike = styleOf("""{"type":"builtin","kind":"decoration","which":"strikeout"}""")
        assertEquals(AnnotationKind.Underline, strike.first)
        assertEquals("删除线就近实线（本应用没有删除线一档）", AnnotationLineStyle.Straight, strike.third)
    }

    @Test
    fun customStylesMapColorAndDecoration() {
        val color = styleOf("""{"type":"custom","kind":"color","background-color":"#3366cc"}""")
        assertEquals(AnnotationKind.Highlight, color.first)
        assertEquals(0xFF3366CC.toInt(), color.second)
        val wavy = styleOf("""{"type":"custom","kind":"decoration","text-decoration-line":"underline","text-decoration-style":"wavy","text-decoration-color":"#112233"}""")
        assertEquals(AnnotationKind.Underline, wavy.first)
        assertEquals(AnnotationLineStyle.Wavy, wavy.third)
        assertEquals(0xFF112233.toInt(), wavy.second)
        val dashed = styleOf("""{"type":"custom","text-decoration-line":"underline","text-decoration-style":"dashed"}""")
        assertEquals(AnnotationLineStyle.Dashed, dashed.third)
        assertNull("自定义装饰缺色 → 无色（默认色渲染）", dashed.second)
    }

    @Test
    fun missingOrUnknownStyleFallsBackToPlainHighlight() {
        val none = styleOf(null)
        assertEquals(AnnotationKind.Highlight, none.first)
        assertNull(none.second)
        assertEquals(AnnotationLineStyle.Straight, none.third)
        val unknown = styleOf("""{"type":"weird"}""")
        assertEquals(AnnotationKind.Highlight, unknown.first)
    }

    @Test
    fun timestampShapesConvertToEpochMs() {
        // 期望值由 python datetime 算出。
        assertEquals(1767225600000L, parseIso8601ToEpochMs("2026-01-01T00:00:00+00:00"))
        assertEquals(1767225600000L, parseIso8601ToEpochMs("2026-01-01T00:00:00Z"))
        assertEquals(1767225600000L, parseIso8601ToEpochMs("2026-01-01T00:00:00"))
        assertEquals(1767225600000L, parseIso8601ToEpochMs("2026-01-01T08:00:00+08:00"))
        assertEquals(1593400908895L, parseIso8601ToEpochMs("2020-06-29T03:21:48.895323+00:00"))
        assertNull(parseIso8601ToEpochMs(null))
        assertNull(parseIso8601ToEpochMs("not-a-date"))
    }

    @Test
    fun base64DecoderVectors() {
        assertEquals("hi".toByteArray().toList(), base64Decode("aGk=")?.toList())
        assertEquals("hi".toByteArray().toList(), base64Decode("aGk")?.toList())
        assertEquals(ByteArray(0).toList(), base64Decode("")?.toList())
        val long = "h".repeat(300)
        assertEquals(long.toByteArray().toList(), base64Decode(JBase64.getEncoder().encodeToString(long.toByteArray()))?.toList())
        assertNull(base64Decode("a!b!"))
        assertNull(base64Decode("abcde")) // 去 padding 后 %4==1 → 坏
    }

    /** 经由整份解析走公共口取样式映射结果（mapStyle 是私有的）。 */
    private fun styleOf(json: String?): Triple<AnnotationKind, Int?, AnnotationLineStyle> {
        val record = """{"type":"highlight","uuid":"s","spine_index":0,"style":$json}"""
        val parsed = parseCalibreBookmarks(container("[$record]"))
        val e = requireNotNull(parsed).entries.single()
        return Triple(e.kind, e.color, e.lineStyle)
    }
}