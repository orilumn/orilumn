package orilumn.reader.ui.filemanager

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun `本地导入书籍接受ZIP压缩包但不影响导出与字体`() = runBlocking {
        assertTrue(isImportableFile("书库.ZIP", FileManagerKind.Book))
        assertTrue(isImportableFile("book.epub", FileManagerKind.Book))
        assertFalse(isImportableFile("readme.txt", FileManagerKind.Book))
        assertFalse(isImportableFile("font.zip", FileManagerKind.Font))
        val zip = FsEntry("书库.zip", "/书库.zip", false)
        val import = FileManagerRequest(FileManagerMode.Import, FileManagerKind.Book)
        val export = FileManagerRequest(FileManagerMode.Export, FileManagerKind.Book, listOf("1"))
        assertTrue(isSelectable(zip, import))
        assertFalse(isSelectable(zip, export))
        assertFalse(displayFsEntries(listOf(zip), FileManagerKind.Book).contains(zip))
        assertTrue(displayFsEntries(listOf(zip), FileManagerKind.Book, includeArchives = true).contains(zip))
        val tree = mapOf("/z" to listOf(FsEntry("书库.zip", "/z/书库.zip", false)))
        assertEquals(
            listOf("/z/书库.zip"),
            scanFoldersForImport(listOf("/z"), FileManagerKind.Book, { tree[it].orEmpty() }),
        )
        val dirs = listOf(FsEntry("z", "/z", true))
        assertEquals(
            listOf("z"),
            importableFsEntries(dirs, FileManagerKind.Book) { tree[it].orEmpty() }.map { it.name },
        )
        assertEquals(
            listOf("/z/书库.zip"),
            selectableFolderFilesOrNull("/z", FileManagerKind.Book, listDirectory = { tree[it].orEmpty() }),
        )
    }

    @Test
    fun `导入时文件和目录都能勾选`() {
        val file = FsEntry("a.epub", "/a.epub", false)
        val other = FsEntry("cover.jpg", "/cover.jpg", false)
        val dir = FsEntry("d", "/d", true)
        val hidden = FsEntry("hidden.epub", "/hidden.epub", false, isHidden = true)
        val import = FileManagerRequest(FileManagerMode.Import, FileManagerKind.Book)
        assertTrue(isSelectable(file, import))
        assertFalse(isSelectable(other, import))
        assertTrue(isSelectable(dir, import))
        assertFalse(isSelectable(hidden, import))
    }

    @Test
    fun `导出时只展示不勾选`() {
        val file = FsEntry("a.epub", "/a.epub", false)
        val dir = FsEntry("d", "/d", true)
        val export = FileManagerRequest(FileManagerMode.Export, FileManagerKind.Book, listOf("1"))
        assertFalse(isSelectable(file, export))
        assertFalse(isSelectable(dir, export))
    }

    @Test
    fun `文件夹递归只收支持的文件`() = runBlocking {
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
        val files = scanFoldersForImport(listOf("/d"), FileManagerKind.Book, { tree[it].orEmpty() })
        assertEquals(listOf("/d/sub/b.epub", "/d/a.epub"), files)
    }

    @Test
    fun `文件夹递归不设文件数量上限`() = runBlocking {
        val files = (1..250).map { FsEntry("$it.epub", "/d/$it.epub", false, 1) }
        val scanned = scanFoldersForImport(listOf("/d"), FileManagerKind.Book, { files })
        assertEquals(250, scanned.size)
    }

    @Test
    fun `同时选文件和目录时合并导入`() = runBlocking {
        val tree = mapOf(
            "/d" to listOf(
                FsEntry("sub", "/d/sub", true),
                FsEntry("b.epub", "/d/b.epub", false, 10),
            ),
            "/d/sub" to listOf(FsEntry("c.epub", "/d/sub/c.epub", false, 10)),
        )
        val entries = listOf(
            FsEntry("a.epub", "/a.epub", false, 10),
            FsEntry("d", "/d", true),
        )
        val files = collectImportFiles(
            selected = listOf("/a.epub", "/d"),
            entries = entries,
            kind = FileManagerKind.Book,
            listDirectory = { tree[it].orEmpty() },
        )
        assertEquals(listOf("/a.epub", "/d/sub/c.epub", "/d/b.epub"), files)
    }

    @Test
    fun `目录只有子树中确有相关文件才出现在导入列表`() = runBlocking {
        val tree = mapOf(
            "/has" to listOf(
                FsEntry("sub", "/has/sub", true),
                FsEntry("cover.jpg", "/has/cover.jpg", false),
            ),
            "/has/sub" to listOf(FsEntry("a.epub", "/has/sub/a.epub", false)),
            "/empty" to listOf(FsEntry("readme.txt", "/empty/readme.txt", false)),
            "/hidden" to listOf(FsEntry("b.epub", "/hidden/b.epub", false, isHidden = true)),
        )
        val entries = listOf(
            FsEntry("has", "/has", true),
            FsEntry("empty", "/empty", true),
            FsEntry("hidden", "/hidden", true),
            FsEntry("x.epub", "/x.epub", false),
            FsEntry("cover.jpg", "/cover.jpg", false),
        )
        val visible = importableFsEntries(entries, FileManagerKind.Book) { tree[it].orEmpty() }
        assertEquals(listOf("has", "x.epub"), visible.map { it.name })
    }

    @Test
    fun `状态栏按目录里实际的书籍数计数`() = runBlocking {
        val tree = mapOf(
            "/d" to listOf(
                FsEntry("sub", "/d/sub", true),
                FsEntry("a.epub", "/d/a.epub", false),
            ),
            "/d/sub" to listOf(
                FsEntry("b.epub", "/d/sub/b.epub", false),
                FsEntry("c.epub", "/d/sub/c.epub", false),
            ),
        )
        val entries = listOf(FsEntry("d", "/d", true), FsEntry("x.epub", "/x.epub", false))
        val cache = mutableMapOf<String, List<String>>()
        importableFsEntries(entries, FileManagerKind.Book, cache) { tree[it].orEmpty() }
        // 勾选一个目录时要报出里面实际的三本书，而不是把目录当成一本。
        assertEquals(3, countSelectedFiles(setOf("/d"), entries, cache))
        assertEquals(4, countSelectedFiles(setOf("/d", "/x.epub"), entries, cache))
        assertEquals(1, countSelectedFiles(setOf("/x.epub"), entries, cache))
        assertEquals(0, countSelectedFiles(emptySet(), entries, cache))
    }

    @Test
    fun `列目录时扫好的目录导入不再重复遍历`() = runBlocking {
        var listings = 0
        val tree = mapOf("/d" to listOf(FsEntry("a.epub", "/d/a.epub", false)))
        val entries = listOf(FsEntry("d", "/d", true))
        val cache = mutableMapOf<String, List<String>>()
        importableFsEntries(entries, FileManagerKind.Book, cache) {
            listings++
            tree[it].orEmpty()
        }
        assertEquals(1, listings)
        val files = collectImportFiles(listOf("/d"), entries, FileManagerKind.Book, cache) {
            listings++
            tree[it].orEmpty()
        }
        assertEquals(listOf("/d/a.epub"), files)
        assertEquals(1, listings)
    }

    @Test
    fun `桌面只让没有子目录的目录可勾选`() = runBlocking {
        val tree = mapOf(
            "/leaf" to listOf(
                FsEntry("a.epub", "/leaf/a.epub", false),
                FsEntry("cover.jpg", "/leaf/cover.jpg", false),
            ),
            "/branch" to listOf(
                FsEntry("sub", "/branch/sub", true),
                FsEntry("b.epub", "/branch/b.epub", false),
            ),
            "/empty" to listOf(FsEntry("readme.txt", "/empty/readme.txt", false)),
            "/hiddenSub" to listOf(
                FsEntry("c.epub", "/hiddenSub/c.epub", false),
                FsEntry(".cache", "/hiddenSub/.cache", true, isHidden = true),
            ),
        )
        val cache = mutableMapOf<String, List<String>>()
        // 只有这一层没有可见子目录的目录才能勾选，返回的是它这一层的文件，不涉及子树。
        assertEquals(
            listOf("/leaf/a.epub"),
            selectableFolderFilesOrNull("/leaf", FileManagerKind.Book, listDirectory = { tree[it].orEmpty() }, cache = cache),
        )
        assertNull(selectableFolderFilesOrNull("/branch", FileManagerKind.Book, listDirectory = { tree[it].orEmpty() }, cache = cache))
        // 叶子目录哪怕没有可导入文件也要有结果（空清单），由调用方决定画不画勾选。
        assertEquals(
            emptyList<String>(),
            selectableFolderFilesOrNull("/empty", FileManagerKind.Book, listDirectory = { tree[it].orEmpty() }, cache = cache),
        )
        // 隐藏子目录既不显示也不导入，因此不算「有子目录」，这一层仍可勾选。
        assertEquals(
            listOf("/hiddenSub/c.epub"),
            selectableFolderFilesOrNull("/hiddenSub", FileManagerKind.Book, listDirectory = { tree[it].orEmpty() }, cache = cache),
        )
    }

    @Test
    fun `勾选叶子目录后计数与导入都取这一层的文件`() = runBlocking {
        val tree = mapOf(
            "/leaf" to listOf(
                FsEntry("a.epub", "/leaf/a.epub", false),
                FsEntry("b.epub", "/leaf/b.epub", false),
                FsEntry("cover.jpg", "/leaf/cover.jpg", false),
            ),
            "/branch" to listOf(FsEntry("sub", "/branch/sub", true)),
        )
        val entries = listOf(FsEntry("leaf", "/leaf", true), FsEntry("branch", "/branch", true))
        val cache = mutableMapOf<String, List<String>>()
        for (entry in entries) {
            selectableFolderFilesOrNull(entry.path, FileManagerKind.Book, listDirectory = { tree[it].orEmpty() }, cache = cache)
        }
        assertEquals(2, countSelectedFiles(setOf("/leaf"), entries, cache))
        assertEquals(emptyList<String>(), collectImportFiles(listOf("/branch"), entries, FileManagerKind.Book, cache) { emptyList() })
        assertEquals(
            listOf("/leaf/a.epub", "/leaf/b.epub"),
            collectImportFiles(listOf("/leaf"), entries, FileManagerKind.Book, cache) { tree[it].orEmpty() },
        )
    }

    @Test
    fun `路径末段`() {        assertEquals("b", leafName("/a/b/"))
        assertEquals("根", leafName("根"))
    }

    @Test
    fun `上次目录必须位于系统根之下`() {
        val roots = listOf(FsEntry("内部存储", "/storage/emulated/0", true))
        assertTrue(isUnderAnyRoot("/storage/emulated/0", roots))
        assertTrue(isUnderAnyRoot("/storage/emulated/0/Books", roots))
        assertFalse(isUnderAnyRoot("/storage/emulated/0-other", roots))
        assertFalse(isUnderAnyRoot("/data/user/0/orilumn.reader/files/books", roots))

        val windows = listOf(FsEntry("C:", "C:\\", true))
        assertTrue(isUnderAnyRoot("C:\\Users\\reader", windows))
    }

    @Test
    fun `隐藏文件始终不显示且不支持的文件不占一行`() {
        val entries = listOf(
            FsEntry("Books", "/Books", true),
            FsEntry(".hidden", "/.hidden", true, isHidden = true),
            FsEntry("a.epub", "/a.epub", false),
            FsEntry(".cache", "/.cache", false, isHidden = true),
            FsEntry("cover.jpg", "/cover.jpg", false),
        )
        assertEquals(listOf("Books", "a.epub", "cover.jpg"), visibleFsEntries(entries).map { it.name })
        assertEquals(
            listOf("Books", "a.epub"),
            displayFsEntries(entries, FileManagerKind.Book).map { it.name },
        )
    }

    @Test
    fun `导出文件名清洗与补扩展名`() {
        assertEquals("a_b.epub", sanitizeExportFileName("a/b", FileManagerKind.Book))
        assertEquals("书名.EPUB", sanitizeExportFileName("书名.EPUB", FileManagerKind.Book))
        assertEquals("书名.epub", sanitizeExportFileName("书名", FileManagerKind.Book))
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
    fun `动作按钮文案`() {
        val import = FileManagerRequest(FileManagerMode.Import, FileManagerKind.Book)
        assertEquals("导入", actionLabel(import))
        val export = FileManagerRequest(FileManagerMode.Export, FileManagerKind.Book, listOf("1", "2"))
        assertEquals("导出", actionLabel(export))
        assertEquals("导入书籍", import.title)
        assertEquals("导出书籍", export.title)
    }

    @Test
    fun `右上角选中数按编辑栏说法`() {
        assertEquals("已选 3", FileManagerCopy.selectedCount(3))
        assertEquals("已选 0", FileManagerCopy.selectedCount(0))
    }

    @Test
    fun `版本相同或缺版本时按不比书库新处理`() {
        assertEquals(
            ImportFreshness.Newer,
            classifyImportVersion(2_000L, 1_000L),
        )
        assertEquals(
            ImportFreshness.Older,
            classifyImportVersion(1_000L, 2_000L),
        )
        assertEquals(
            ImportFreshness.Older,
            classifyImportVersion(1_000L, 1_000L),
        )
        assertEquals(
            ImportFreshness.Older,
            classifyImportVersion(null, 1_000L),
        )
        assertEquals(
            ImportFreshness.Older,
            classifyImportVersion(2_000L, null),
        )
    }

    @Test
    fun `导入前分组只在与书库有重合时需要确认`() {
        val empty = ImportInspection(fresh = listOf(ImportCandidate("/a.epub", "A")))
        assertFalse(empty.hasExisting)
        assertEquals(listOf("/a.epub"), empty.fresh.map { it.path })

        val mixed = ImportInspection(
            newer = listOf(ImportCandidate("/b.epub", "B")),
            older = listOf(ImportCandidate("/c.epub", "C")),
            fresh = listOf(ImportCandidate("/a.epub", "A")),
        )
        assertTrue(mixed.hasExisting)
        assertEquals(listOf("/a.epub"), mixed.fresh.map { it.path })
        assertEquals("重复书籍清单", FileManagerCopy.importDuplicateGroup(3))
        assertEquals("新书清单", FileManagerCopy.importFreshGroup(4))
        assertEquals(
            "部分书籍与书架中现有书籍重复。\n\n导入书架中已有书籍会自动合并用户设置、笔记、书签和修订。\n\n注意，如果导入的书籍用第三方编辑器修改过，会导致现有笔记、书签和修订位置出错。",
            FileManagerCopy.importDuplicateSummary(5, 3),
        )
        assertEquals(
            "所选书籍与书架中现有书籍重复。\n\n导入书架中已有书籍会自动合并用户设置、笔记、书签和修订。\n\n注意，如果导入的书籍用第三方编辑器修改过，会导致现有笔记、书签和修订位置出错。",
            FileManagerCopy.importDuplicateSummary(3, 3),
        )
    }

    @Test
    fun `结果文案`() {
        assertEquals("2 本书导入成功", importSummary(FileImportOutcome(imported = 2, duplicates = 1)))
        assertEquals("没有可导入的文件", importSummary(FileImportOutcome()))
        assertEquals("3 本书导出成功，1 本书导出失败", exportSummary(FileExportOutcome(written = 3, failed = 1)))
        assertEquals(
            "1 本书导入成功，3 本书导入失败",
            importSummary(FileImportOutcome(imported = 1, skipped = 2, failed = 3)),
        )
        assertEquals(
            "2 个字体文件导入成功",
            importSummary(FileImportOutcome(imported = 2), FileManagerKind.Font),
        )
        assertEquals(
            "2 个字体文件导出成功，1 个字体文件导出失败",
            exportSummary(FileExportOutcome(written = 2, failed = 1), FileManagerKind.Font),
        )
        assertEquals("将导出 3 本书", FileManagerCopy.exportingSources(3))
        assertEquals("将导出 3 个字体文件", FileManagerCopy.exportingSources(3, FileManagerKind.Font))
    }

    @Test
    fun `勾选目录展开子树全部文件并可整目录取消`() {
        val dir = FsEntry("d", "/d", true)
        val files = listOf("/d/a.epub", "/d/sub/b.epub")
        val all = toggleSelection(emptySet(), dir, files)
        assertEquals(files.toSet(), all)
        assertEquals(SelectState.All, selectStateOf(all, dir, files))

        val partial = all - "/d/sub/b.epub"
        assertEquals(SelectState.Partial, selectStateOf(partial, dir, files))
        assertEquals(all, toggleSelection(partial, dir, files))
        assertEquals(emptySet<String>(), toggleSelection(all, dir, files))
    }

    @Test
    fun `文件只切自己目录按子树显示半选`() {
        val file = FsEntry("a.epub", "/d/a.epub", false)
        val sub = FsEntry("sub", "/d/sub", true)
        val selected = toggleSelection(emptySet(), file, emptyList())
        assertEquals(setOf("/d/a.epub"), selected)
        assertEquals(SelectState.All, selectStateOf(selected, file, emptyList()))
        assertEquals(SelectState.Partial, selectStateOf(selected, sub, listOf("/d/a.epub", "/d/sub/b.epub")))
        assertEquals(emptySet<String>(), toggleSelection(selected, file, emptyList()))
    }

    @Test
    fun `列目录时各级子目录清单都进缓存`() = runBlocking {
        val tree = mapOf(
            "/d" to listOf(
                FsEntry("sub", "/d/sub", true),
                FsEntry("a.epub", "/d/a.epub", false),
            ),
            "/d/sub" to listOf(
                FsEntry("deep", "/d/sub/deep", true),
                FsEntry("b.epub", "/d/sub/b.epub", false),
            ),
            "/d/sub/deep" to listOf(FsEntry("c.epub", "/d/sub/deep/c.epub", false)),
        )
        val entries = listOf(FsEntry("d", "/d", true))
        val cache = mutableMapOf<String, List<String>>()
        importableFsEntries(entries, FileManagerKind.Book, cache) { tree[it].orEmpty() }

        assertEquals(listOf("/d/sub/deep/c.epub", "/d/sub/b.epub"), cache["/d/sub"])
        assertEquals(listOf("/d/sub/deep/c.epub"), cache["/d/sub/deep"])
        val selected = setOf("/d/sub/deep/c.epub")
        assertEquals(SelectState.Partial, selectStateOf(selected, FsEntry("sub", "/d/sub", true), cache["/d/sub"].orEmpty()))
        assertEquals(SelectState.All, selectStateOf(selected, FsEntry("deep", "/d/sub/deep", true), cache["/d/sub/deep"].orEmpty()))
    }

    @Test
    fun `全选当前目录会把目录清单展开成文件并保留别处已选`() {
        val entries = listOf(
            FsEntry("sub", "/d/sub", true),
            FsEntry("a.epub", "/d/a.epub", false),
        )
        val cache = mapOf("/d/sub" to listOf("/d/sub/b.epub", "/d/sub/c.epub"))
        assertEquals(
            setOf("/d/a.epub", "/d/sub/b.epub", "/d/sub/c.epub"),
            selectAllVisible(emptySet(), entries, cache),
        )
        assertEquals(
            setOf("/d/a.epub", "/d/sub/b.epub", "/d/sub/c.epub", "/other/x.epub"),
            selectAllVisible(setOf("/other/x.epub"), entries, cache),
        )
    }

    @Test
    fun `反选只切换当前目录并保留别处已选文件`() {
        val entries = listOf(
            FsEntry("sub", "/d/sub", true),
            FsEntry("a.epub", "/d/a.epub", false),
        )
        val cache = mapOf("/d/sub" to listOf("/d/sub/b.epub"))
        val selected = setOf("/d/a.epub", "/other/x.epub")
        assertEquals(
            setOf("/d/sub/b.epub", "/other/x.epub"),
            invertVisibleSelection(selected, entries, cache),
        )
        assertEquals(emptySet<String>(), invertVisibleSelection(setOf("/d/a.epub", "/d/sub/b.epub"), entries, cache))
    }
}
