package orilumn.reader.data.epub

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class EpubParserModifiedAtTest {

    @Test
    fun `读取 EPUB3 标准 meta 写法里的修改时间`() {
        val book = parse(
            metadata = """
                <dc:title>Test</dc:title>
                <dc:identifier id="id">x</dc:identifier>
                <meta property="dcterms:modified">2024-05-01T12:30:45Z</meta>
            """.trimIndent(),
        )
        assertEquals(Instant.parse("2024-05-01T12:30:45Z").toEpochMilli(), book.modifiedAt)
    }

    @Test
    fun `兼容直接写 modified 元素`() {
        val book = parse(
            metadata = """
                <dc:title>Test</dc:title>
                <dc:identifier id="id">x</dc:identifier>
                <dcterms:modified>2023-01-02T03:04:05Z</dcterms:modified>
            """.trimIndent(),
        )
        assertEquals(Instant.parse("2023-01-02T03:04:05Z").toEpochMilli(), book.modifiedAt)
    }

    @Test
    fun `没有修改时间时回退到包内条目时间`() {
        val book = parse(
            metadata = """
                <dc:title>Test</dc:title>
                <dc:identifier id="id">x</dc:identifier>
            """.trimIndent(),
            entryTime = 1_234_567L,
        )
        assertEquals(1_234_567L, book.modifiedAt)
    }

    private fun parse(metadata: String, entryTime: Long? = null): EpubBook {
        val files = mapOf(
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
                    $metadata
                  </metadata>
                  <manifest>
                    <item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="c1"/>
                  </spine>
                </package>
            """.trimIndent(),
        )
        return MapReader(files, entryTime).use { reader -> EpubParser().parse(reader) }
    }

    private class MapReader(
        private val files: Map<String, String>,
        private val entryTime: Long?,
    ) : EpubResourceReader {
        private fun lookup(path: String): String? =
            files.entries.firstOrNull { normalizePath(it.key) == normalizePath(path) }?.value

        override fun entries(): Sequence<String> = files.keys.asSequence().map(::normalizePath)

        override fun readText(path: String): String? = lookup(path)

        override fun readBytes(path: String): ByteArray? = lookup(path)?.toByteArray()

        override fun lastModifiedAtMillis(path: String): Long? = entryTime
    }
}
