package orilumn.reader.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import orilumn.reader.ui.shelf.ShelfBook
import orilumn.reader.ui.shelf.ShelfSort
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 桌面网络服务在独立后台进程里写入书库（远程导入/删除），前台书架的 SQLDelight 查询流
 * 只监听本进程连接，收不到另一进程的提交通知；书架必须在不重启的情况下自动刷新。
 *
 * 两个 [DesktopShelfStore] 实例共用一个数据目录，模拟前台界面与后台网络服务进程。
 */
class CrossProcessShelfRefreshTest {

    @Test
    fun shelfRefreshesWhenAnotherProcessImportsABook() = runBlocking {
        val root = Files.createTempDirectory("orilumn-cross-process-refresh").toFile()
        val foreground = DesktopShelfStore(root)
        foreground.load()

        val initial = CompletableDeferred<Unit>()
        val updated = CompletableDeferred<List<ShelfBook>>()
        val job = launch(Dispatchers.Default) {
            foreground.books(ShelfSort.Added).collect { books ->
                if (books.isEmpty()) initial.complete(Unit) else updated.complete(books)
            }
        }
        try {
            withTimeout(3_000) { initial.await() }

            val background = DesktopShelfStore(root)
            background.load()
            background.addBook("远程导入", "作者", File(root, "remote.epub").absolutePath, null)

            val books = withTimeout(3_000) { updated.await() }
            assertEquals(listOf("远程导入"), books.map { it.title })
        } finally {
            job.cancel()
        }
    }
}
