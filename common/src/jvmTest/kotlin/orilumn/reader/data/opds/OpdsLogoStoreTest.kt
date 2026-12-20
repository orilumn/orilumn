package orilumn.reader.data.opds

import okio.FileSystem
import okio.FileSystem.Companion.SYSTEM
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import orilumn.reader.io.AppRoot
import java.nio.file.Files

/** [OpdsLogoStore] 落盘回环：save → load → delete；[AppRoot] 未注入时静默降级。 */
class OpdsLogoStoreTest {

    @Before
    fun setUp() {
        AppRoot.cleanForTest()
        AppRoot.init(Files.createTempDirectory("opds-logo-test").toString().toPath(), SYSTEM)
    }

    @After
    fun tearDown() {
        AppRoot.cleanForTest()
    }

    @Test
    fun saveLoadDeleteRoundTrip() {
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        assertNull(OpdsLogoStore.load(7L))
        assertTrue(OpdsLogoStore.save(7L, bytes))
        assertArrayEquals(bytes, OpdsLogoStore.load(7L))
        OpdsLogoStore.delete(7L)
        assertNull(OpdsLogoStore.load(7L))
    }

    /** 合成 ICO：头 + 目录 + 图像数据；条目按给定顺序排列。 */
    private fun icoWith(entries: List<ByteArray>): ByteArray {
        val dirSize = entries.size * 16
        val out = ByteArray(6 + dirSize + entries.sumOf { it.size })
        out[2] = 1
        out[3] = 0
        out[4] = (entries.size and 0xFF).toByte()
        var offset = 6 + dirSize
        entries.forEachIndexed { i, img ->
            val entryAt = 6 + i * 16
            val size = img.size
            for (byteIndex in 0 until 4) {
                out[entryAt + 8 + byteIndex] = ((size shr (8 * byteIndex)) and 0xFF).toByte()
                out[entryAt + 12 + byteIndex] = ((offset shr (8 * byteIndex)) and 0xFF).toByte()
            }
            img.copyInto(out, offset)
            offset += img.size
        }
        return out
    }

    @Test
    fun unwrapIcoPicksLargestPngOrJpegEntry() {
        val smallPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2)
        val bigJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 3, 4, 5, 6)
        val bmpOnly = ByteArray(20)
        assertArrayEquals(bigJpeg, unwrapIco(icoWith(listOf(smallPng, bigJpeg, bmpOnly))))
        // 只有 PNG 条目时选它。
        assertArrayEquals(smallPng, unwrapIco(icoWith(listOf(bmpOnly, smallPng))))
    }

    @Test
    fun unwrapIcoLeavesNonIcoAndBmpOnlyAlone() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 9, 9)
        assertArrayEquals(png, unwrapIco(png))
        val bmpOnly = icoWith(listOf(ByteArray(12)))
        assertArrayEquals(bmpOnly, unwrapIco(bmpOnly))
        // 截断/畸形 ICO：不崩、原样返回。
        val truncated = byteArrayOf(0, 0, 1, 0, 5)
        assertArrayEquals(truncated, unwrapIco(truncated))
    }

    @Test
    fun storeNormalizesIcoAtRestAndOnLoad() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 7, 7, 7)
        val ico = icoWith(listOf(png))
        assertTrue(OpdsLogoStore.save(9L, ico))
        // 存盘即归一：读出来是内嵌 PNG。
        assertArrayEquals(png, OpdsLogoStore.load(9L))
        // 老安装里直接落盘的裸 ICO：读盘也现拆。
        val fs = FileSystem.SYSTEM
        val legacy = AppRoot.root!! / "opds-logos" / "logo_10.img"
        fs.write(legacy) { write(ico) }
        assertArrayEquals(png, OpdsLogoStore.load(10L))
    }
}
