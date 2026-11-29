package orilumn.reader.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/** 目录页码按页首偏移反查章内页下标；未知段的边界行为与正典页表一致。 */
class PageIndexForCharStartTest {

    @Test
    fun `last page start at or before the char wins`() {
        val starts = intArrayOf(0, 100, 250)
        assertEquals(0, pageIndexForCharStart(starts, 0))
        assertEquals(0, pageIndexForCharStart(starts, 99))
        assertEquals(1, pageIndexForCharStart(starts, 100))
        assertEquals(1, pageIndexForCharStart(starts, 249))
        assertEquals(2, pageIndexForCharStart(starts, 250))
    }

    @Test
    fun `clamps to tail and keeps empty table harmless`() {
        val starts = intArrayOf(0, 100, 250)
        assertEquals(2, pageIndexForCharStart(starts, 9999))
        assertEquals(0, pageIndexForCharStart(intArrayOf(), 10))
    }
}
