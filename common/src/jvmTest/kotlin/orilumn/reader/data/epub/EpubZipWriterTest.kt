package orilumn.reader.data.epub

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * EpubZipWriter 重打包单测：原条目原样写回、替换通道换内容、[additions] 追加新条目。
 * 回读用 java.util.zip（JVM 测试）验证条目名/内容，以及 mimetype 钉第一且不压缩。
 */
class EpubZipWriterTest {

    /** 最小内存读取器：normalizePath 用接口默认（小写、反斜杠转斜杠）。 */
    private class FakeReader(private val files: Map<String, ByteArray>) : EpubResourceReader {
        override fun entries(): Sequence<String> = files.keys.asSequence().map { it.lowercase() }
        override fun entryNames(): Sequence<String> = files.keys.asSequence()
        override fun readText(path: String): String? = readBytes(path)?.decodeToString()
        override fun readBytes(path: String): ByteArray? {
            val normalized = normalizePath(path)
            return files.entries.firstOrNull { normalizePath(it.key) == normalized }?.value
        }
        override fun close() {}
    }

    private fun tmpOut(tag: String): File =
        File.createTempFile("epub-zipwriter-$tag-", ".epub").apply { deleteOnExit() }

    @Test
    fun additionsAppendedAfterOriginals() {
        val out = tmpOut("add")
        val reader = FakeReader(
            mapOf(
                "mimetype" to "application/epub+zip".encodeToByteArray(),
                "OEBPS/Text.xhtml" to "<p>正文</p>".encodeToByteArray(),
            ),
        )
        val attachment = """{"version":1}""".encodeToByteArray()
        reader.use {
            EpubZipWriter.write(
                it,
                out.absolutePath,
                additions = mapOf("META-INF/orilumn-annotations.json" to attachment),
            )
        }
        ZipFile(out).use { zip ->
            val names = zip.entries().toList().map { it.name }
            // 新增条目在原条目之后；mimetype 仍钉第一且不压缩；原条目大小写原样保留。
            assertEquals(listOf("mimetype", "OEBPS/Text.xhtml", "META-INF/orilumn-annotations.json"), names)
            assertEquals(ZipEntry.STORED, zip.getEntry("mimetype")!!.method)
            assertArrayEquals(
                attachment,
                zip.getInputStream(zip.getEntry("META-INF/orilumn-annotations.json")).readBytes(),
            )
            assertArrayEquals("<p>正文</p>".encodeToByteArray(), zip.getInputStream(zip.getEntry("OEBPS/Text.xhtml")).readBytes())
        }
    }

    @Test
    fun streamingEmitsOriginalsBeforeLazyAdditions() {
        val reader = FakeReader(
            mapOf(
                "mimetype" to "application/epub+zip".encodeToByteArray(),
                "OEBPS/Text.xhtml" to "<p>正文</p>".encodeToByteArray(),
            ),
        )
        val chunks = ByteArrayOutputStream()
        var additionsBuilt = false
        var emittedBeforeAdd = false
        reader.use {
            EpubZipWriter.writeStreaming(
                it,
                emit = { bytes ->
                    if (!additionsBuilt) emittedBeforeAdd = true
                    chunks.write(bytes)
                },
                additions = {
                    assertTrue("原条目必须先流出", emittedBeforeAdd)
                    additionsBuilt = true
                    mapOf("META-INF/extra.json" to "{}".encodeToByteArray())
                },
            )
        }
        assertTrue(additionsBuilt)
        ZipInputStream(ByteArrayInputStream(chunks.toByteArray())).use { zip ->
            val names = generateSequence { zip.nextEntry }.map { it.name }.toList()
            assertEquals(listOf("mimetype", "OEBPS/Text.xhtml", "META-INF/extra.json"), names)
        }
    }

    @Test
    fun duplicateAdditionIsSkipped() {
        val out = tmpOut("dup")
        val original = "<p>原文</p>".encodeToByteArray()
        val reader = FakeReader(
            mapOf(
                "mimetype" to "application/epub+zip".encodeToByteArray(),
                "OEBPS/a.xhtml" to original,
            ),
        )
        // 新增条目与原包条目归一化同名：丢弃新增，原包字节保留（同名替换是 replacement 的职责）。
        reader.use {
            EpubZipWriter.write(
                it,
                out.absolutePath,
                additions = mapOf("oebps/A.xhtml" to "改写".encodeToByteArray()),
            )
        }
        ZipFile(out).use { zip ->
            assertEquals(2, zip.entries().toList().size)
            assertArrayEquals(original, zip.getInputStream(zip.getEntry("OEBPS/a.xhtml")).readBytes())
        }
    }

    @Test
    fun duplicateAdditionsInternallyAreDeduplicated() {
        val out = tmpOut("dup-internal")
        val reader = FakeReader(
            mapOf(
                "mimetype" to "application/epub+zip".encodeToByteArray(),
                "OEBPS/a.xhtml" to "<p>原文</p>".encodeToByteArray(),
            ),
        )
        // 审查 §7.2-2：两个归一化后同名的新增条目（大小写差异）只写排序第一条，不落重复条目。
        reader.use {
            EpubZipWriter.write(
                it,
                out.absolutePath,
                additions = mapOf(
                    "META-INF/orilumn-annotations.json" to "第一".encodeToByteArray(),
                    "meta-inf/orilumn-annotations.json" to "第二".encodeToByteArray(),
                ),
            )
        }
        ZipFile(out).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertEquals(3, names.size)
            // 排序序 "META-INF/…" 在 "meta-inf/…" 前（'M' < 'm'），保留第一条。
            assertArrayEquals("第一".encodeToByteArray(), zip.getInputStream(zip.getEntry("META-INF/orilumn-annotations.json")).readBytes())
        }
    }

    @Test
    fun replacementChannelUnchanged() {
        val out = tmpOut("repl")
        val reader = FakeReader(
            mapOf(
                "mimetype" to "application/epub+zip".encodeToByteArray(),
                "OEBPS/a.xhtml" to "旧".encodeToByteArray(),
            ),
        )
        reader.use {
            EpubZipWriter.write(
                it,
                out.absolutePath,
                replacement = { normalized, _ ->
                    if (normalized == "oebps/a.xhtml") "新".encodeToByteArray() else null
                },
            )
        }
        ZipFile(out).use { zip ->
            assertEquals(2, zip.entries().toList().size)
            assertArrayEquals("新".encodeToByteArray(), zip.getInputStream(zip.getEntry("OEBPS/a.xhtml")).readBytes())
        }
    }
}