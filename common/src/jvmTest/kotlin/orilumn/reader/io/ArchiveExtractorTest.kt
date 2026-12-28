package orilumn.reader.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveExtractorTest {
    private fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun tempDir(): String = Files.createTempDirectory("archive_extractor_test").toFile().absolutePath

    @Test
    fun `只解出受支持的书文件并忽略其余条目`() {
        val work = tempDir()
        val archive = Files.createTempFile("books", ".zip").toFile()
        archive.writeBytes(
            zipBytes(
                "书名.epub" to byteArrayOf(7, 8, 9),
                "sub/另一本.EPUB" to byteArrayOf(4, 5),
                "readme.txt" to byteArrayOf(1),
                "__MACOSX/._书名.epub" to byteArrayOf(2),
                "._隐藏.epub" to byteArrayOf(3),
                "dir/" to ByteArray(0),
            ),
        )
        val outDir = "$work/out"
        val extracted = extractArchiveFiles(archive.absolutePath, outDir, setOf("epub"))
        assertEquals(2, extracted.size)
        assertTrue(extracted.any { java.io.File(it.path).readBytes().contentEquals(byteArrayOf(7, 8, 9)) })
        assertTrue(extracted.any { java.io.File(it.path).readBytes().contentEquals(byteArrayOf(4, 5)) })
        assertTrue(extracted.all { it.path.endsWith(".epub") })
        assertEquals(2, java.io.File(outDir).listFiles().orEmpty().size)
    }

    @Test
    fun `同名条目自动加序号且长书名保留扩展名`() {
        val work = tempDir()
        val archive = Files.createTempFile("books", ".zip").toFile()
        val longName = "很长".repeat(40) + ".epub"
        val out = "$work/out"
        java.io.File(out).mkdirs()
        java.io.File(out, "相同.epub").writeText("old")
        archive.writeBytes(
            zipBytes(
                "相同.epub" to byteArrayOf(1),
                longName to byteArrayOf(3),
            ),
        )
        val extracted = extractArchiveFiles(archive.absolutePath, out, setOf("epub"))
        assertEquals(2, extracted.size)
        assertEquals(2, extracted.map { it.name }.distinct().size)
        assertTrue(extracted.all { it.name.endsWith(".epub") })
        assertTrue(extracted.all { java.io.File(it.path).isFile })
        assertEquals("old", java.io.File(out, "相同.epub").readText())
    }

    @Test
    fun `损坏压缩包报错且不留下半成品`() {
        val work = tempDir()
        val bad = Files.createTempFile("bad", ".zip").toFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val out = "$work/out"
        val failed = runCatching { extractArchiveFiles(bad.absolutePath, out, setOf("epub")) }.isFailure
        assertTrue(failed)
        assertFalse(java.io.File(out).listFiles().orEmpty().isNotEmpty())
    }
}
