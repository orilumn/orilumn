@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package orilumn.reader.desktop

import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropTransferAction
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.DragAndDropTransferable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import orilumn.reader.io.Logger
import orilumn.reader.ui.filemanager.FileManagerRequest
import orilumn.reader.ui.shelf.ShelfBook
import orilumn.reader.ui.shelf.ShelfDragHost
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File
import java.util.UUID

/**
 * 桌面书架拖出（平台层·桌面壳）：把选中的书按当前导出设置备成临时副本，
 * 再交给 AWT 文件列表拖拽。多本书一次拖出，落到系统文件管理器即为导出。
 */
class DesktopShelfDragHost(
    private val fileManagerHost: DesktopFileManagerHost,
) : ShelfDragHost {
    override fun dragOutModifier(books: List<ShelfBook>, request: FileManagerRequest): Modifier =
        Modifier.dragAndDropSource {
            // Compose 的拖拽起点回调是同步的，而导出副本（尤其烘焙修订）需要挂起准备；
            // 这里阻塞到文件备好再交给系统，避免拖到一半才出现空文件列表。
            val files = runBlocking(Dispatchers.IO) { prepare(books, request) }
            if (files.isEmpty()) {
                Logger.w(TAG, "drag out skipped: no exportable books (${books.size})")
                val empty = object : Transferable {
                    override fun getTransferDataFlavors(): Array<DataFlavor> = emptyArray()
                    override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = false
                    override fun getTransferData(flavor: DataFlavor): Any = throw UnsupportedOperationException()
                }
                DragAndDropTransferData(
                    transferable = DragAndDropTransferable(empty),
                    supportedActions = listOf(DragAndDropTransferAction.Copy),
                )
            } else {
                Logger.i(TAG, "drag out ${files.size} book(s)")
                DragAndDropTransferData(
                    transferable = DragAndDropTransferable(FileListTransferable(files)),
                    supportedActions = listOf(DragAndDropTransferAction.Copy),
                )
            }
        }

    private suspend fun prepare(books: List<ShelfBook>, request: FileManagerRequest): List<File> {
        if (books.isEmpty()) return emptyList()
        val sources = fileManagerHost.sources(request).associateBy { it.id }
        val dir = File(DesktopPaths.cacheDir, "drag_out").apply { mkdirs() }
        cleanExpired(dir)
        val batchDir = File(dir, UUID.randomUUID().toString()).apply { mkdirs() }
        val out = ArrayList<File>()
        val usedNames = HashSet<String>()
        for (book in books) {
            val source = sources[book.id.toString()] ?: continue
            val path = fileManagerHost.prepareSource(request, book.id.toString()) { _, _, _ -> } ?: continue
            val sourceFile = File(path)
            if (!sourceFile.isFile) continue
            val rawName = source.fileName.substringAfterLast('/').substringAfterLast('\\')
                .ifBlank { "${book.id}.epub" }
            val target = File(batchDir, uniqueName(rawName, usedNames))
            val copied = runCatching {
                sourceFile.copyTo(target, overwrite = true)
                true
            }.getOrDefault(false)
            if (copied) out += target
        }
        if (out.isEmpty()) runCatching { batchDir.deleteRecursively() }
        return out
    }

    /** 同批拖出多本同名书时避免临时副本互相覆盖。 */
    private fun uniqueName(name: String, used: MutableSet<String>): String {
        if (used.add(name)) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 2
        while (true) {
            val candidate = "$base ($i)$ext"
            if (used.add(candidate)) return candidate
            i++
        }
    }

    private fun cleanExpired(dir: File) {
        val cutoff = System.currentTimeMillis() - DRAG_TTL_MS
        dir.listFiles()?.forEach { f ->
            if (f.lastModified() < cutoff) runCatching { f.deleteRecursively() }
        }
    }

    private class FileListTransferable(private val files: List<File>) : Transferable {
        override fun getTransferDataFlavors(): Array<DataFlavor> =
            listOfNotNull(DataFlavor.javaFileListFlavor, uriListFlavor).toTypedArray()

        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean =
            flavor == DataFlavor.javaFileListFlavor || (uriListFlavor != null && flavor == uriListFlavor)

        override fun getTransferData(flavor: DataFlavor): Any = when {
            flavor == DataFlavor.javaFileListFlavor -> files
            uriListFlavor != null && flavor == uriListFlavor ->
                files.joinToString("\r\n") { it.toURI().toString() }
            else -> throw UnsupportedOperationException()
        }

        private companion object {
            /** X11/macOS 文件管理器常按 uri-list 接收拖入文件，Linux 桌面尤其依赖它。 */
            val uriListFlavor: DataFlavor? =
                runCatching { DataFlavor("text/uri-list;class=java.lang.String") }.getOrNull()
        }
    }

    private companion object {
        const val TAG = "Orilumn.ShelfDrag"
        const val DRAG_TTL_MS = 60L * 60 * 1000
    }
}
