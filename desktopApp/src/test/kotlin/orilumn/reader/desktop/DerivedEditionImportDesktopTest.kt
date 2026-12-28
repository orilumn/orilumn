package orilumn.reader.desktop

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import orilumn.reader.ui.filemanager.FileManagerKind

/** 原书与烘焙修订版（派生版）同书名同 uid，也必须各自独立留在书架上。 */
class DerivedEditionImportDesktopTest {

    private val container = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
        </container>
    """.trimIndent()

    private fun makeEpub(
        file: File,
        uid: String,
        title: String,
        modified: String,
        derivedFrom: String? = null,
        editionId: String? = null,
        body: String,
    ) {
        val marker = buildString {
            if (editionId != null) {
                append("<meta property=\"orilumn:edition-id\">")
                    .append(editionId)
                    .append("</meta>")
            }
            if (derivedFrom != null) {
                append("<meta property=\"orilumn:derived-from\" refines=\"#id\">")
                    .append(derivedFrom)
                    .append("</meta>")
            }
        }
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="id">$uid</dc:identifier>
                <dc:title>$title</dc:title>
                <dc:creator>测试作者</dc:creator>
                <dc:language>zh</dc:language>
                <meta property="dcterms:modified">$modified</meta>
                $marker
              </metadata>
              <manifest>
                <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine><itemref idref="ch1"/></spine>
            </package>
        """.trimIndent()
        val chapter = """
            <?xml version="1.0" encoding="utf-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head><title>第一章</title></head>
              <body><p>$body</p></body>
            </html>
        """.trimIndent()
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
        }
    }

    private fun setup(root: File): Pair<DesktopShelfStore, DesktopFileManagerHost> {
        val store = DesktopShelfStore(root)
        runBlocking { store.load() }
        val shelfHost = DesktopShelfHost(
            store,
            booksDir = File(root, "books"),
            coversDir = File(root, "covers"),
            cacheDir = File(root, "cache"),
            settingsDir = File(root, "settings"),
        )
        return store to DesktopFileManagerHost(store, shelfHost)
    }

    @Test
    fun `先导入修订版再导入原版与修订版两本都在`() = runBlocking {
        val root = Files.createTempDirectory("orilumn-derived-import").toFile()
        val (store, host) = setup(root)
        val original = File(root, "天才俱乐部.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-01-01T00:00:00Z",
                body = "原版正文",
            )
        }
        val revised = File(root, "天才俱乐部（修订版）.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-06-01T00:00:00Z",
                derivedFrom = "book-1", editionId = "ed-1", body = "修订正文",
            )
        }

        val first = host.importPaths(FileManagerKind.Book, listOf(revised.path), emptySet())
        assertEquals(1, first.imported)
        val revisedId = store.allBooks().single().id
        assertEquals("ed-1", store.allBooks().single().derivedEditionId)

        val inspection = host.inspectImport(FileManagerKind.Book, listOf(revised.path, original.path)) { _, _ -> }
        assertEquals(emptyList<String>(), inspection.newer.map { it.path })
        assertEquals(emptyList<String>(), inspection.older.map { it.path })
        assertEquals(listOf(original.path), inspection.fresh.map { it.path })
        assertEquals(listOf(revised.path), inspection.derived.map { it.path })

        val second = host.importPaths(FileManagerKind.Book, listOf(revised.path, original.path), emptySet())
        assertEquals(2, second.imported)
        assertEquals(0, second.duplicates)
        val books = store.allBooks()
        assertEquals(2, books.size)
        assertEquals(1, books.count { it.isDerived })
        assertEquals(1, books.count { !it.isDerived })
        assertEquals(revisedId, books.single { it.isDerived }.id)
        assertEquals("ed-1", books.single { it.isDerived }.derivedEditionId)
        assertEquals(null, books.single { !it.isDerived }.derivedFromUid)
    }

    @Test
    fun `原书更新请求同批出现也不会覆盖或删除派生版`() = runBlocking {
        val root = Files.createTempDirectory("orilumn-derived-replace").toFile()
        val (store, host) = setup(root)
        val original = File(root, "天才俱乐部.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-01-01T00:00:00Z",
                body = "原版正文",
            )
        }
        val revised = File(root, "天才俱乐部（修订版）.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-06-01T00:00:00Z",
                derivedFrom = "book-1", editionId = "ed-1", body = "修订正文",
            )
        }
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(revised.path), emptySet()).imported)

        // 即使调用方仍把原书标成覆盖项，也不能拿它顶掉同名的派生版记录。
        val outcome = host.importPaths(
            FileManagerKind.Book,
            listOf(revised.path, original.path),
            setOf(original.path),
        )
        assertEquals(2, outcome.imported)
        val books = store.allBooks()
        assertEquals(2, books.size)
        assertEquals(1, books.count { it.isDerived })
        assertEquals(1, books.count { !it.isDerived })
    }

    @Test
    fun `先有原书再导入修订版时谱系指向原书记录`() = runBlocking {
        val root = Files.createTempDirectory("orilumn-derived-lineage").toFile()
        val (store, host) = setup(root)
        val original = File(root, "orig.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-01-01T00:00:00Z",
                body = "原版正文",
            )
        }
        val revised = File(root, "rev.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-06-01T00:00:00Z",
                derivedFrom = "book-1", editionId = "ed-1", body = "修订正文",
            )
        }
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(original.path), emptySet()).imported)
        val originalId = store.allBooks().single().id
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(revised.path), emptySet()).imported)
        val derived = store.allBooks().single { it.isDerived }
        assertEquals(originalId, store.getEntry(derived.id)!!.derivedFromBookId)
        // 同一份导出文件重导只更新自身记录，不产生第二条派生记录。
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(revised.path), emptySet()).imported)
        val all = store.allBooks()
        assertEquals(2, all.size)
        assertEquals(1, all.count { it.isDerived })
        assertEquals(originalId, store.getEntry(all.single { it.isDerived }.id)!!.derivedFromBookId)
    }

    @Test
    fun `同一批里重复出现同一份修订导出只保留一条派生记录`() = runBlocking {
        val root = Files.createTempDirectory("orilumn-derived-batch").toFile()
        val (store, host) = setup(root)
        val original = File(root, "orig.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-01-01T00:00:00Z",
                body = "原版正文",
            )
        }
        val revised = File(root, "rev.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-06-01T00:00:00Z",
                derivedFrom = "book-1", editionId = "ed-1", body = "修订正文",
            )
        }
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(original.path), emptySet()).imported)
        val originalId = store.allBooks().single().id
        assertEquals(
            2,
            host.importPaths(FileManagerKind.Book, listOf(revised.path, revised.path), emptySet()).imported,
        )
        val all = store.allBooks()
        assertEquals(2, all.size)
        assertEquals(1, all.count { it.isDerived })
        assertEquals(originalId, store.getEntry(all.single { it.isDerived }.id)!!.derivedFromBookId)
    }

    @Test
    fun `两次不同修订导出各自独立成书`() = runBlocking {
        val root = Files.createTempDirectory("orilumn-derived-two-exports").toFile()
        val (store, host) = setup(root)
        val first = File(root, "rev1.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-06-01T00:00:00Z",
                derivedFrom = "book-1", editionId = "ed-1", body = "修订正文一",
            )
        }
        val second = File(root, "rev2.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-07-01T00:00:00Z",
                derivedFrom = "book-1", editionId = "ed-2", body = "修订正文二",
            )
        }
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(first.path), emptySet()).imported)
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(second.path), emptySet()).imported)
        val derived = store.allBooks().filter { it.isDerived }
        assertEquals(2, derived.size)
        assertEquals(setOf("ed-1", "ed-2"), derived.map { it.derivedEditionId }.toSet())
    }
    @Test
    fun `同一本书的新版本按 R 编号递增且重导同一导出文件保持原名`() = runBlocking {
        val root = Files.createTempDirectory("orilumn-derived-titles").toFile()
        val (store, host) = setup(root)
        val original = File(root, "orig.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-01-01T00:00:00Z",
                body = "原版正文",
            )
        }
        val revised1 = File(root, "rev1.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-06-01T00:00:00Z",
                derivedFrom = "book-1", editionId = "ed-1", body = "修订正文一",
            )
        }
        val revised2 = File(root, "rev2.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-07-01T00:00:00Z",
                derivedFrom = "book-1", editionId = "ed-2", body = "修订正文二",
            )
        }
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(original.path), emptySet()).imported)
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(revised1.path), emptySet()).imported)
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(revised2.path), emptySet()).imported)
        assertEquals(
            mapOf("ed-1" to "天才俱乐部 R1", "ed-2" to "天才俱乐部 R2"),
            store.allBooks().filter { it.isDerived }.associate { it.derivedEditionId to it.title },
        )
        assertEquals("天才俱乐部", store.allBooks().single { !it.isDerived }.title)

        // 同一份导出文件重导只更新自身记录，保留原编号。
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(revised1.path), emptySet()).imported)
        assertEquals(
            mapOf("ed-1" to "天才俱乐部 R1", "ed-2" to "天才俱乐部 R2"),
            store.allBooks().filter { it.isDerived }.associate { it.derivedEditionId to it.title },
        )
        assertEquals(3, store.allBooks().size)
    }

    @Test
    fun `先导入修订版再导入另一修订版时接续 R 编号且原书不改名`() = runBlocking {
        val root = Files.createTempDirectory("orilumn-derived-title-order").toFile()
        val (store, host) = setup(root)
        val original = File(root, "orig.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-01-01T00:00:00Z",
                body = "原版正文",
            )
        }
        val revised1 = File(root, "rev1.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-06-01T00:00:00Z",
                derivedFrom = "book-1", editionId = "ed-1", body = "修订正文一",
            )
        }
        val revised2 = File(root, "rev2.epub").also {
            makeEpub(
                it, uid = "book-1", title = "天才俱乐部", modified = "2024-07-01T00:00:00Z",
                derivedFrom = "book-1", editionId = "ed-2", body = "修订正文二",
            )
        }
        assertEquals(1, host.importPaths(FileManagerKind.Book, listOf(revised1.path), emptySet()).imported)
        assertEquals(2, host.importPaths(FileManagerKind.Book, listOf(revised2.path, original.path), emptySet()).imported)
        val books = store.allBooks()
        assertEquals(
            mapOf("ed-1" to "天才俱乐部", "ed-2" to "天才俱乐部 R1"),
            books.filter { it.isDerived }.associate { it.derivedEditionId to it.title },
        )
        assertEquals("天才俱乐部", books.single { !it.isDerived }.title)
    }
}
