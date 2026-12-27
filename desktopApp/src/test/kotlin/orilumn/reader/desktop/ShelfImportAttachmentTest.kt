package orilumn.reader.desktop

import io.github.vinceglb.filekit.PlatformFile
import kotlinx.coroutines.runBlocking
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.annotation.AnnotationLineStyle
import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.data.epub.ANNOTATION_ATTACHMENT_ENTRY
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.settings.BookSettings
import orilumn.reader.data.settings.BookSettingsStore
import orilumn.reader.engine.epub.BookEpubExporter
import orilumn.reader.engine.epub.chapterFingerprintProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 导入成功后立即合并书内附件（桌面导入入口）；坏附件不影响导入。 */
class ShelfImportAttachmentTest {

    private val container = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
        </container>
    """.trimIndent()

    private val opf = """
        <?xml version="1.0" encoding="UTF-8"?>
        <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
            <dc:identifier id="id">test</dc:identifier>
            <dc:title>测试书</dc:title>
            <dc:language>zh</dc:language>
          </metadata>
          <manifest>
            <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
          </manifest>
          <spine><itemref idref="ch1"/></spine>
        </package>
    """.trimIndent()

    private val chapter = """
        <?xml version="1.0" encoding="utf-8"?>
        <html xmlns="http://www.w3.org/1999/xhtml">
          <head><title>第一章</title></head>
          <body><p>Hello world</p><p>Second paragraph.</p></body>
        </html>
    """.trimIndent()

    private fun makeBook(file: File, extra: Map<String, ByteArray> = emptyMap()) {
        ZipOutputStream(file.outputStream()).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip".toByteArray())
            put("META-INF/container.xml", container.toByteArray())
            put("OEBPS/content.opf", opf.toByteArray())
            put("OEBPS/ch1.xhtml", chapter.toByteArray())
            for ((name, bytes) in extra) put(name, bytes)
        }
    }

    private fun tempRoot(): File = Files.createTempDirectory("orilumn-import-attachment").toFile()

    @Test
    fun importMergesAttachmentImmediatelyAndReadbackStillAvailable() = runBlocking {
        val root = tempRoot()
        try {
            val store = DesktopShelfStore(root)
            store.load()
            val settingsDir = File(root, "settings")
            val host = DesktopShelfHost(
                store,
                booksDir = File(root, "books"),
                coversDir = File(root, "covers"),
                cacheDir = File(root, "cache"),
                settingsDir = settingsDir,
            )
            val source = File(root, "source.epub").also { makeBook(it) }
            val exported = File(root, "exported.epub")
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath,
                    exported.absolutePath,
                    annotations = listOf(
                        Annotation(
                            bookId = 1, chapter = 0, charStart = 0, charEnd = 5,
                            kind = AnnotationKind.Highlight,
                            color = 0x80FF0000.toInt(),
                            lineStyle = AnnotationLineStyle.Straight,
                            note = "导入即合并",
                            createdAt = 1000L, updatedAt = 2000L, uuid = "u-note",
                        ),
                    ),
                    bookmarks = listOf(
                        Bookmark(
                            bookId = 1, chapter = 0, charStart = 0, charEnd = 5,
                            quote = "Hello", createdAt = 1000L, updatedAt = 1000L, uuid = "u-bookmark",
                        ),
                    ),
                    settings = BookSettings(fontSize = 22, marginTop = 40),
                ),
            )

            assertTrue(host.importPath(exported.absolutePath))

            val book = store.allBooks().single()
            val annotations = store.annotationsForBook(book.id)
            assertEquals(listOf("u-note"), annotations.map { it.uuid })
            assertEquals("导入即合并", annotations.single().note)
            assertEquals(listOf("u-bookmark"), store.bookmarksForBook(book.id).map { it.uuid })
            val settingsStore = BookSettingsStore(settingsDir.absolutePath)
            val settings = settingsStore.load(book.id)
            assertEquals(22, settings.fontSize)
            assertEquals(40, settings.marginTop)

            // 开书读回仍保留：同一份附件已记指纹，不再重复合并，但仍返回条目供进章核对。
            ZipEpubResourceReader(exported.absolutePath).use { reader ->
                val attachment = store.importAnnotationsFromAttachment(
                    book.id,
                    reader,
                    chapterFingerprintProvider(reader),
                    settingsStore,
                )
                assertNotNull(attachment)
                assertEquals(1, attachment!!.entries.size)
            }
            assertEquals(1, store.annotationsForBook(book.id).size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun malformedAttachmentDoesNotFailImport() = runBlocking {
        val root = tempRoot()
        try {
            val store = DesktopShelfStore(root)
            store.load()
            val host = DesktopShelfHost(
                store,
                booksDir = File(root, "books"),
                coversDir = File(root, "covers"),
                cacheDir = File(root, "cache"),
                settingsDir = File(root, "settings"),
            )
            val file = File(root, "bad-attachment.epub").also {
                makeBook(it, mapOf(ANNOTATION_ATTACHMENT_ENTRY to "not-json".toByteArray()))
            }

            assertTrue(host.importPath(file.absolutePath))
            val book = store.allBooks().single()
            assertTrue(store.annotationsForBook(book.id).isEmpty())
            assertTrue(store.bookmarksForBook(book.id).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun overwriteSameBookKeepsRecordsAndMergesNewAttachment() = runBlocking {
        val root = tempRoot()
        try {
            val store = DesktopShelfStore(root)
            store.load()
            val settingsDir = File(root, "settings")
            val cacheDir = File(root, "cache")
            val host = DesktopShelfHost(
                store,
                booksDir = File(root, "books"),
                coversDir = File(root, "covers"),
                cacheDir = cacheDir,
                settingsDir = settingsDir,
            )
            val source = File(root, "source.epub").also { makeBook(it) }
            assertTrue(host.importPath(source.absolutePath))
            val before = store.allBooks().single()
            val oldFile = File(before.filePath)

            val settingsStore = BookSettingsStore(settingsDir.absolutePath)
            settingsStore.save(before.id, BookSettings(fontSize = 26))
            store.addAnnotation(
                Annotation(
                    bookId = before.id, chapter = 0, charStart = 0, charEnd = 5,
                    kind = AnnotationKind.Highlight, color = 0x80FF0000.toInt(),
                    note = "本地笔记", createdAt = 1000L, updatedAt = 1000L, uuid = "local-note",
                ),
            )
            store.addBookmark(
                Bookmark(
                    bookId = before.id, chapter = 0, charStart = 0, charEnd = 5,
                    quote = "Hello", createdAt = 1000L, updatedAt = 1000L, uuid = "local-bm",
                ),
            )
            store.saveProgress(before.id, ReadingLocator(chapter = 0, char = 3, atCover = false))
            val staleCaches = listOf(
                File(cacheDir, "structure/book_${before.id}/stale.txt"),
                File(cacheDir, "pagination/book_${before.id}/stale.bin"),
                File(cacheDir, "page/book_${before.id}/stale.json"),
            ).onEach { it.parentFile.mkdirs(); it.writeText("old") }

            val incoming = File(root, "incoming.epub")
            assertTrue(
                BookEpubExporter.export(
                    source.absolutePath,
                    incoming.absolutePath,
                    annotations = listOf(
                        Annotation(
                            bookId = 1, chapter = 0, charStart = 0, charEnd = 5,
                            kind = AnnotationKind.Highlight, color = 0x8000FF00.toInt(),
                            note = "附件笔记", createdAt = 1000L, updatedAt = 2000L, uuid = "incoming-note",
                        ),
                    ),
                    bookmarks = listOf(
                        Bookmark(
                            bookId = 1, chapter = 0, charStart = 0, charEnd = 5,
                            quote = "Hello", createdAt = 1000L, updatedAt = 1000L, uuid = "incoming-bm",
                        ),
                    ),
                    settings = BookSettings(fontSize = 22, marginTop = 40),
                ),
            )

            assertTrue(host.import(PlatformFile(incoming), overwrite = true))

            val after = store.allBooks().single()
            assertEquals(before.id, after.id)
            assertFalse(oldFile.exists())
            assertTrue(File(after.filePath).exists())
            assertFalse(File(after.filePath).absolutePath == oldFile.absolutePath)
            staleCaches.forEach { assertFalse(it.exists()) }

            val annotations = store.annotationsForBook(before.id)
            assertEquals(setOf("local-note", "incoming-note"), annotations.map { it.uuid }.toSet())
            val bookmarks = store.bookmarksForBook(before.id)
            assertEquals(setOf("local-bm", "incoming-bm"), bookmarks.map { it.uuid }.toSet())
            val progress = store.loadProgress(before.id)
            assertNotNull(progress)
            assertEquals(0, progress!!.chapter)
            assertEquals(3, progress.char)
            val settings = settingsStore.load(before.id)
            assertEquals(26, settings.fontSize)
            assertEquals(40, settings.marginTop)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun overwriteWithUnreadableFileLeavesOldBookIntact() = runBlocking {
        val root = tempRoot()
        try {
            val store = DesktopShelfStore(root)
            store.load()
            val host = DesktopShelfHost(
                store,
                booksDir = File(root, "books"),
                coversDir = File(root, "covers"),
                cacheDir = File(root, "cache"),
                settingsDir = File(root, "settings"),
            )
            val source = File(root, "source.epub").also { makeBook(it) }
            assertTrue(host.importPath(source.absolutePath))
            val before = store.allBooks().single()
            store.addAnnotation(
                Annotation(
                    bookId = before.id, chapter = 0, charStart = 0, charEnd = 5,
                    kind = AnnotationKind.Highlight, note = "保留", createdAt = 1000L, updatedAt = 1000L,
                    uuid = "keep-note",
                ),
            )

            val broken = File(root, "broken.epub").also { it.writeText("not an epub") }
            assertFalse(host.import(PlatformFile(broken), overwrite = true))

            val after = store.allBooks().single()
            assertEquals(before.id, after.id)
            assertEquals(before.filePath, after.filePath)
            assertTrue(File(after.filePath).exists())
            assertEquals(listOf("keep-note"), store.annotationsForBook(before.id).map { it.uuid })
        } finally {
            root.deleteRecursively()
        }
    }
}
