package orilumn.reader.data.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class EpubFingerprintTest {

    @Test
    fun `解析 EPUB 常见时间格式`() {
        assertEquals(
            Instant.parse("2024-05-01T12:30:45Z").toEpochMilli(),
            parseIso8601Millis("2024-05-01T12:30:45Z"),
        )
        assertEquals(
            Instant.parse("2024-05-01T12:30:45.123Z").toEpochMilli(),
            parseIso8601Millis("2024-05-01T12:30:45.123Z"),
        )
        assertEquals(
            Instant.parse("2024-05-01T12:30:45+08:00").toEpochMilli(),
            parseIso8601Millis("2024-05-01T12:30:45+08:00"),
        )
        assertEquals(
            Instant.parse("2024-05-01T12:30:45-05:30").toEpochMilli(),
            parseIso8601Millis("2024-05-01T12:30:45-05:30"),
        )
        // 只有日期、没有时间也接受。
        assertEquals(
            Instant.parse("2024-05-01T00:00:00Z").toEpochMilli(),
            parseIso8601Millis("2024-05-01"),
        )
    }

    @Test
    fun `无法解析的版本时间回 null`() {
        assertNull(parseIso8601Millis(""))
        assertNull(parseIso8601Millis("unknown"))
        assertNull(parseIso8601Millis("2024-13-01T00:00:00Z"))
    }
}
