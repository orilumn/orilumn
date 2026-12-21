package orilumn.reader.data.opds

import okio.FileSystem.Companion.SYSTEM
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import orilumn.reader.io.AppRoot
import java.nio.file.Files

/** [OpdsCoverStore] 落盘回环：save → load → 按源删除；[AppRoot] 未注入时静默降级。 */
class OpdsCoverStoreTest {

    @Before
    fun setUp() {
        AppRoot.cleanForTest()
        AppRoot.init(Files.createTempDirectory("opds-cover-test").toString().toPath(), SYSTEM)
    }

    @After
    fun tearDown() {
        AppRoot.cleanForTest()
    }

    @Test
    fun saveLoadRoundTripPerHref() {
        assertNull(OpdsCoverStore.load(1L, "http://x/cover/1"))
        assertTrue(OpdsCoverStore.save(1L, "http://x/cover/1", byteArrayOf(1, 2, 3)))
        assertArrayEquals(byteArrayOf(1, 2, 3), OpdsCoverStore.load(1L, "http://x/cover/1"))
        // 不同 href 各存各的，互不覆盖。
        assertTrue(OpdsCoverStore.save(1L, "http://x/cover/2", byteArrayOf(9)))
        assertArrayEquals(byteArrayOf(9), OpdsCoverStore.load(1L, "http://x/cover/2"))
        assertArrayEquals(byteArrayOf(1, 2, 3), OpdsCoverStore.load(1L, "http://x/cover/1"))
    }

    @Test
    fun deleteRemovesOnlyThatSource() {
        assertTrue(OpdsCoverStore.save(1L, "http://x/cover/1", byteArrayOf(1)))
        assertTrue(OpdsCoverStore.save(1L, "http://other/1", byteArrayOf(2)))
        assertTrue(OpdsCoverStore.save(2L, "http://x/cover/1", byteArrayOf(3)))
        OpdsCoverStore.delete(1L)
        assertNull(OpdsCoverStore.load(1L, "http://x/cover/1"))
        assertNull(OpdsCoverStore.load(1L, "http://other/1"))
        // 源 2 的同 href 文件不受影响（文件名带 sourceId 前缀，前缀匹配不越界）。
        assertArrayEquals(byteArrayOf(3), OpdsCoverStore.load(2L, "http://x/cover/1"))
        // 删不存在的源不崩。
        OpdsCoverStore.delete(99L)
    }

    @Test
    fun coverKeyIsStableDistinctAndKnownVector() {
        assertEquals(coverKeyOf("http://x/cover/1"), coverKeyOf("http://x/cover/1"))
        assertNotEquals(coverKeyOf("http://x/cover/1"), coverKeyOf("http://x/cover/2"))
        // 已知向量："/opds/cover/3337" 的 FNV-1a 64（Python 独立算出，防常量抄错）。
        assertEquals(7556202233716646217L.toString(16), coverKeyOf("/opds/cover/3337"))
    }

    @Test
    fun degradesWhenAppRootMissing() {
        AppRoot.cleanForTest()
        assertNull(OpdsCoverStore.load(1L, "http://x/cover/1"))
        assertFalse(OpdsCoverStore.save(1L, "http://x/cover/1", byteArrayOf(1)))
        OpdsCoverStore.delete(1L)
    }
}