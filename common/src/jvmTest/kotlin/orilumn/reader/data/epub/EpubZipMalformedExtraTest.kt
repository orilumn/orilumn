package orilumn.reader.data.epub

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32

/**
 * 扩展时间戳（0x5455）声明了 mtime/atime/ctime 三个时间却只带 mtime 一个的脏 ZIP：
 * 解压库按规范长度校验会直接报 bad zip，导入必须仍能读出这本书。
 */
class EpubZipMalformedExtraTest {

    @Test
    fun `reads epub whose extended timestamp extra is shorter than flags claim`() {
        val file = File.createTempFile("epub-bad-extra-", ".epub").apply { deleteOnExit() }
        // id=0x5455, size=5, flags=0x07（三个时间都标了），实际只有 4 字节 mtime。
        val malformedExtra = byteArrayOf(0x55, 0x54, 0x05, 0x00, 0x07, 0x36, 0xe0.toByte(), 0xb9.toByte(), 0x55)
        val entries = listOf(
            "mimetype" to "application/epub+zip",
            "META-INF/container.xml" to """
                <?xml version="1.0"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
            """.trimIndent(),
            "OEBPS/content.opf" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>测试书</dc:title>
                  </metadata>
                  <manifest>
                    <item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="c1"/>
                  </spine>
                </package>
            """.trimIndent(),
            "OEBPS/c1.xhtml" to "<html><body><p>正文</p></body></html>",
        ).map { (name, content) -> name to content.encodeToByteArray() }
        file.writeBytes(storeZip(entries, malformedExtra))

        val book = parseEpubBytes(file.readBytes(), file.parentFile.absolutePath)
        assertEquals("测试书", book?.title)

        ZipEpubResourceReader(file.absolutePath).use { reader ->
            assertEquals("<html><body><p>正文</p></body></html>", reader.readText("OEBPS/c1.xhtml"))
        }
    }

    /** 手写 STORE ZIP（本地头 / 中央目录都带同一段 extra），避开 JDK ZipOutputStream 对 extra 的改写。 */
    private fun storeZip(entries: List<Pair<String, ByteArray>>, extra: ByteArray): ByteArray {
        val local = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        var offset = 0
        for ((name, bytes) in entries) {
            val nameBytes = name.encodeToByteArray()
            val crc = CRC32().apply { update(bytes) }.value.toInt()
            val localStart = offset
            local.intLe(0x04034b50)
            local.shortLe(20)
            local.shortLe(0)
            local.shortLe(0) // STORE
            local.shortLe(0)
            local.shortLe(0x21)
            local.intLe(crc)
            local.intLe(bytes.size)
            local.intLe(bytes.size)
            local.shortLe(nameBytes.size)
            local.shortLe(extra.size)
            local.write(nameBytes)
            local.write(extra)
            local.write(bytes)
            offset = local.size()

            central.intLe(0x02014b50)
            central.shortLe(20)
            central.shortLe(20)
            central.shortLe(0)
            central.shortLe(0)
            central.shortLe(0)
            central.shortLe(0x21)
            central.intLe(crc)
            central.intLe(bytes.size)
            central.intLe(bytes.size)
            central.shortLe(nameBytes.size)
            central.shortLe(extra.size)
            central.shortLe(0)
            central.shortLe(0)
            central.shortLe(0)
            central.intLe(0)
            central.intLe(localStart)
            central.write(nameBytes)
            central.write(extra)
        }
        val cdOffset = local.size()
        val out = ByteArrayOutputStream()
        out.write(local.toByteArray())
        out.write(central.toByteArray())
        out.intLe(0x06054b50)
        out.shortLe(0)
        out.shortLe(0)
        out.shortLe(entries.size)
        out.shortLe(entries.size)
        out.intLe(central.size())
        out.intLe(cdOffset)
        out.shortLe(0)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.shortLe(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.intLe(v: Int) {
        shortLe(v and 0xFFFF)
        shortLe((v ushr 16) and 0xFFFF)
    }
}
