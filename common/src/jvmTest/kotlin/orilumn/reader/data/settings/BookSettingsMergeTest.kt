package orilumn.reader.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSettingsMergeTest {

    @Test
    fun `local non-null fields win and incoming fills nulls`() {
        val local = BookSettings(fontSize = 20, marginTop = 50)
        val incoming = BookSettings(
            fontSize = 99,
            marginTop = 200,
            lineSpacing = 1.7,
            layoutTheme = "modern",
        )
        val merged = mergeImportedBookSettings(local, incoming)
        assertEquals(20, merged.fontSize)
        assertEquals(50, merged.marginTop)
        assertEquals(1.7, merged.lineSpacing!!, 0.0001)
        assertEquals("modern", merged.layoutTheme)
    }

    @Test
    fun `merged result is normalized against defaults`() {
        // 附件里恰好是预设值（字号 18）→ normalized 后不落键。
        val merged = mergeImportedBookSettings(BookSettings.EMPTY, BookSettings(fontSize = 18))
        assertTrue(merged.isEmpty)
        assertNull(merged.fontSize)
    }

    @Test
    fun `empty incoming leaves local unchanged`() {
        val local = BookSettings(fontSize = 20)
        val merged = mergeImportedBookSettings(local, BookSettings.EMPTY)
        assertEquals(local, merged)
    }
}
