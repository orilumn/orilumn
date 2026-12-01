package orilumn.reader.ui.filemanager

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileManagerLogicTest {

    @Test
    fun `目录在前且名称不区分大小写`() {
        val sorted = sortFsEntries(
            listOf(
                FsEntry("b.epub", "/b.epub", false),
                FsEntry("Zdir", "/Zdir", true),
                FsEntry("A.epub", "/A.epub", false),
                FsEntry("adir", "/adir", true),
            ),
        )
        assertEquals(listOf("adir", "Zdir", "A.epub", "b.epub"), sorted.map { it.name })
    }

    @Test
    fun `扩展名按类型过滤`() {
        assertTrue(isSupportedFile("book.EPUB", FileManagerKind.Book))
        assertFalse(isSupportedFile("book.pdf", FileManagerKind.Book))
        assertTrue(isSupportedFile("font.otc", FileManagerKind.Font))
        assertFalse(isSupportedFile("font.woff", FileManagerKind.Font))
    }

    @Test
    fun `勾选规则随文件夹开关切换`() {
        val file = FsEntry("a.epub", "/a.epub", false)
        val other = FsEntry("cover.jpg", "/cover.jpg", false)
        val dir = FsEntry("d", "/d", true)
        assertTrue(isSelectable(file, folderMode = false, FileManagerKind.Book))
        assertFalse(isSelectable(other, folderMode = false, FileManagerKind.Book))
        assertFalse(isSelectable(dir, folderMode = false, FileManagerKind.Book))
        assertTrue(isSelectable(dir, folderMode = true, FileManagerKind.Book))
        assertFalse(isSelectable(file, folderMode = true, FileManagerKind.Book))
    }

    @Test
    fun `文件夹递归只收支持的文件并计数跳过`() = runBlocking {
        val tree = mapOf(
            "/d" to listOf(
                FsEntry("sub", "/d/sub", true),
                FsEntry("readme.txt", "/d/readme.txt", false, 10),
                FsEntry("a.epub", "/d/a.epub", false, 100),
            ),
            "/d/sub" to listOf(
                FsEntry("b.epub", "/d/sub/b.epub", false, 200),
                FsEntry("cover.jpg", "/d/sub/cover.jpg", false, 5),
            ),
        )
        val scan = scanFoldersForImport(listOf("/d"), FileManagerKind.Book, { tree[it].orEmpty() })
        assertEquals(listOf("/d/sub/b.epub", "/d/a.epub"), scan.files)
        assertEquals(2, scan.skipped)
        assertFalse(scan.truncated)
    }

    @Test
    fun `文件夹递归达到文件上限即截断`() = runBlocking {
        val files = (1..5).map { FsEntry("$it.epub", "/d/$it.epub", false, 1) }
        val scan = scanFoldersForImport(listOf("/d"), FileManagerKind.Book, { files }, maxFiles = 3)
        assertEquals(3, scan.files.size)
        assertTrue(scan.truncated)
    }

    @Test
    fun `文件夹递归达到体积上限即截断`() = runBlocking {
        val files = listOf(
            FsEntry("a.epub", "/d/a.epub", false, 70),
            FsEntry("b.epub", "/d/b.epub", false, 70),
        )
        val scan = scanFoldersForImport(listOf("/d"), FileManagerKind.Book, { files }, maxBytes = 100)
        assertEquals(listOf("/d/a.epub"), scan.files)
        assertTrue(scan.truncated)
    }

    @Test
    fun `文件模式只保留支持的扩展名`() {
        val scan = filterImportFiles(listOf("/a.epub", "/b.pdf", "/c.EPUB"), FileManagerKind.Book)
        assertEquals(listOf("/a.epub", "/c.EPUB"), scan.files)
        assertEquals(1, scan.skipped)
    }

    @Test
    fun `成功后备忘文件父目录或所选文件夹`() {
        assertEquals("/storage/emulated/0/Books", rememberedDirectory(listOf("/storage/emulated/0/Books/a.epub"), false, "/x"))
        assertEquals("/storage/emulated/0/Books", rememberedDirectory(listOf("/storage/emulated/0/Books"), true, "/x"))
        assertEquals("/x", rememberedDirectory(emptyList(), false, "/x"))
    }

    @Test
    fun `父路径与末段`() {
        assertEquals("/a", parentPath("/a/b"))
        assertEquals("/a", parentPath("/a/b/"))
        assertEquals("/", parentPath("/a"))
        assertEquals("C:", parentPath("C:/"))
        assertEquals("b", leafName("/a/b/"))
        assertEquals("根", leafName("根"))
    }

    @Test
    fun `导出文件名清洗与补扩展名`() {
        assertEquals("a_b.epub", sanitizeExportFileName("a/b", FileManagerKind.Book))
        assertEquals("书名.EPUB", sanitizeExportFileName("书名.EPUB", FileManagerKind.Book))
        assertEquals("font.ttf", sanitizeExportFileName("font", FileManagerKind.Font))
    }

    @Test
    fun `同一批导出重名被识别`() {
        assertEquals(
            setOf("a.epub"),
            duplicateExportNames(listOf("a.epub", "A.epub", "b.epub")),
        )
        assertEquals(
            setOf("font.ttf", "书.epub"),
            duplicateExportNames(listOf("font.ttf", "FONT.TTF", "书.epub", "书.EPUB")),
        )
        assertTrue(duplicateExportNames(listOf("a.epub", "b.epub")).isEmpty())
    }

    @Test
    fun `导出文件模式只能处理单个源`() {
        assertFalse(exportFileModeBlocked(FileManagerRequest(FileManagerMode.Export, FileManagerKind.Book, listOf("1"))))
        assertTrue(exportFileModeBlocked(FileManagerRequest(FileManagerMode.Export, FileManagerKind.Book, listOf("1", "2"))))
        assertFalse(exportFileModeBlocked(FileManagerRequest(FileManagerMode.Import, FileManagerKind.Book)))
    }

    @Test
    fun `结果文案`() {
        assertEquals("导入 2 个，跳过重复 1 个", importSummary(FileImportOutcome(imported = 2, duplicates = 1)))
        assertEquals("没有可导入的文件", importSummary(FileImportOutcome()))
        assertEquals("导出 3 个，失败 1 个", exportSummary(FileExportOutcome(written = 3, failed = 1)))
    }
}
