package orilumn.reader.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class DesktopOpenPathsTest {

    @Test
    fun normalizeOpenPathAcceptsPathsAndFileUrisButRejectsOptionsAndMissingFiles() {
        val dir = Files.createTempDirectory("orilumn-open-path").toFile()
        val book = File(dir, "book.epub").apply { writeText("epub") }

        assertEquals(book.absolutePath, normalizeOpenPath(book.absolutePath))
        assertEquals(book.absolutePath, normalizeOpenPath(book.toURI().toString()))
        assertEquals(book.absolutePath, normalizeOpenPath("\"${book.absolutePath}\""))
        assertNull(normalizeOpenPath("--network-service"))
        assertNull(normalizeOpenPath(File(dir, "missing.epub").absolutePath))
    }

    @Test
    fun startupOpenPathsKeepsExistingFilesInOrderAndDeduplicates() {
        val dir = Files.createTempDirectory("orilumn-open-args").toFile()
        val first = File(dir, "first.epub").apply { writeText("1") }
        val second = File(dir, "second.epub").apply { writeText("2") }

        val paths = startupOpenPaths(
            arrayOf(
                "--headless-network-service",
                first.absolutePath,
                File(dir, "missing.epub").absolutePath,
                first.absolutePath,
                second.toURI().toString(),
            ),
        )

        assertEquals(listOf(first.absolutePath, second.absolutePath), paths)
    }

    @Test
    fun secondInstanceForwardsOpenPathsToPrimary() {
        val dir = Files.createTempDirectory("orilumn-single-instance").toFile()
        val lockFile = File(dir, "instance.lock")
        val primary = DesktopSingleInstance(lockFile)
        val received = CompletableFuture<List<String>>()
        assertTrue(primary.tryAcquire { paths -> received.complete(paths) })
        try {
            val secondary = DesktopSingleInstance(lockFile)
            assertFalse(secondary.tryAcquire { error("secondary 不该成为主实例") })
            val paths = listOf(File(dir, "a.epub").absolutePath, File(dir, "b.epub").absolutePath)
            assertTrue(secondary.forward(paths))
            assertEquals(paths, received.get(3, TimeUnit.SECONDS))
        } finally {
            primary.close()
        }

        val next = DesktopSingleInstance(lockFile)
        assertTrue(next.tryAcquire {})
        next.close()
    }
}
