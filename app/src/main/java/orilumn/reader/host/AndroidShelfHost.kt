package orilumn.reader.host

import android.content.Context
import androidx.compose.ui.graphics.ImageBitmap
import orilumn.reader.data.book.BookImporter
import orilumn.reader.data.book.BookRepository
import orilumn.reader.data.epub.importKey
import orilumn.reader.data.epub.readEpubFingerprintBytes
import orilumn.reader.ui.shelf.ScannedShelfBook
import orilumn.reader.ui.shelf.ShelfBook
import orilumn.reader.ui.shelf.ShelfBookTagLink
import orilumn.reader.ui.shelf.ShelfHost
import orilumn.reader.ui.shelf.ShelfTag
import orilumn.reader.ui.shelf.ShelfRepository
import orilumn.reader.ui.shelf.ShelfSort
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.readBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File

/**
 * S31 壳适配层：把 app 现有 Room/BookImporter 能力收敛到 shared-ui 的书架协议上。
 *
 * 收敛口径（对齐目标结构「通用方案优先」）：
 * - 文件选择走 shared-ui 内 mpfilepicker（FileKit）：本宿主只收 `PlatformFile.readBytes()`，
 *   不再持有 SAF `OpenMultipleDocuments` launcher（旧 MainActivity 的 picker 逻辑随瘦身删除）；
 * - 查重/覆盖语义与旧 `MainActivity.onBooksPicked/onOverwriteConfirm` 一致（逐本 scan、
 *   重复聚合；覆盖导入沿用旧书记录并合并新书内附件）；
 * - 封面解码走 skia（`ImageCodec`），壳只做 skia → Compose `ImageBitmap` 桥（E1 后）；
 * - 打开书籍是壳导航（`openBook` 默认空实现，`MainActivity` 经 `App.onOpenBook` 起
 *   `ReaderActivity`——阅读面 engine/卷曲仍是 Android 专属实现，留壳）。
 */
class AndroidShelfRepository(private val delegate: BookRepository) : ShelfRepository {

    override fun books(sort: ShelfSort): Flow<List<ShelfBook>> =
        delegate.books(sort.toApp()).map { list -> list.map { it.toShelf() } }

    override suspend fun allBooks(): List<ShelfBook> =
        delegate.allBooks().map { it.toShelf() }

    override suspend fun delete(id: Long) {
        delegate.getBook(id)?.let { book ->
            delegate.removeBook(book)
            runCatching { File(book.filePath).delete() }
            BookImporter.deleteCover(book.coverPath)
        }
    }

    override suspend fun touchRead(id: Long) {
        delegate.touchRead(id)
    }

    override fun tags(): Flow<List<ShelfTag>> =
        delegate.bookTags().map { list -> list.map { it.toShelf() } }

    override fun bookTagLinks(): Flow<List<ShelfBookTagLink>> =
        delegate.bookTagLinks().map { list -> list.map { it.toShelf() } }

    override suspend fun createTag(name: String): ShelfTag = delegate.createBookTag(name).toShelf()

    override suspend fun renameTag(id: Long, name: String) {
        delegate.renameBookTag(id, name)
    }

    override suspend fun deleteTag(id: Long) = delegate.deleteBookTag(id)

    override suspend fun replaceBookTags(bookId: Long, tagIds: Set<Long>) =
        delegate.replaceBookTags(bookId, tagIds)

    override fun bookSources(): Flow<List<orilumn.reader.data.source.BookSource>> = delegate.bookSources()

    override suspend fun createBookSource(
        name: String,
        url: String,
        username: String?,
        password: String?,
    ): orilumn.reader.data.source.BookSource = delegate.createBookSource(name, url, username, password)

    override suspend fun updateBookSource(
        id: Long,
        name: String,
        url: String,
        username: String?,
        password: String?,
    ) = delegate.updateBookSource(id, name, url, username, password)

    override suspend fun deleteBookSource(id: Long) = delegate.deleteBookSource(id)

    override suspend fun updateSourceLastFeed(sourceId: Long, url: String) =
        delegate.updateSourceLastFeed(sourceId, url)

    override fun observeSourceRemoteIds(sourceId: Long): Flow<Set<String>> =
        delegate.observeSourceRemoteIds(sourceId)

    override suspend fun recordSourceLink(
        bookId: Long,
        sourceId: Long,
        remoteId: String,
        format: String?,
        libraryId: String?,
        remoteBookId: String?,
    ) = delegate.recordSourceLink(bookId, sourceId, remoteId, format, libraryId, remoteBookId)

    private fun orilumn.reader.data.book.BookTag.toShelf(): ShelfTag = ShelfTag(id = id, name = name)

    private fun orilumn.reader.data.book.BookTagLink.toShelf(): ShelfBookTagLink =
        ShelfBookTagLink(bookId = bookId, tagId = tagId)

    private fun ShelfSort.toApp(): BookRepository.Sort = when (this) {
        ShelfSort.Added -> BookRepository.Sort.Added
        ShelfSort.Read -> BookRepository.Sort.Read
        ShelfSort.Name -> BookRepository.Sort.Name
    }

    private fun orilumn.reader.data.book.Book.toShelf(): ShelfBook = ShelfBook(
        id = id,
        title = title,
        author = author,
        filePath = filePath,
        addedAt = addedAt,
        coverRef = coverPath,
        readTime = readTime,
        sourceUid = sourceUid,
        derivedFromUid = derivedFromUid,
        derivedEditionId = derivedEditionId,
    )
}

class AndroidShelfHost(
    private val context: Context,
    private val repository: BookRepository,
    private val importer: BookImporter,
) : ShelfHost {

    override suspend fun scan(file: PlatformFile): ScannedShelfBook? {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        val s = importer.scanBytes(bytes) ?: return null
        return ScannedShelfBook(
            title = s.title,
            author = s.author,
            uid = s.uid,
            derivedFromUid = s.derivedFromUid,
            derivedEditionId = s.derivedEditionId,
        )
    }

    override suspend fun import(file: PlatformFile, overwrite: Boolean): Boolean {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return false
        val replaceBookId = if (overwrite) {
            // 同一本书覆盖导入：沿用旧书记录，替换文件并合并新书内附件。
            val key = runCatching {
                readEpubFingerprintBytes(bytes, context.cacheDir.absolutePath)?.importKey
            }.getOrNull()
            if (key != null) {
                repository.allBooks()
                    .firstOrNull { key.isSameAs(it.toImportBookKey()) }
                    ?.id
            } else {
                null
            }
        } else {
            null
        }
        return importer.importBytes(bytes, replaceBookId).isSuccess
    }

    override suspend fun loadCover(coverRef: String?, targetWidthPx: Int): ImageBitmap? {
        if (coverRef == null) return null
        return withContext(Dispatchers.IO) {
            // 书架优先读缩略图；存量书还没有缩略图时先显示原图，并在后台静默补一张。
            val thumb = BookImporter.thumbPathFor(coverRef)?.let { path ->
                File(path).takeIf { it.isFile }
            }
            if (thumb == null) importer.scheduleCoverThumbnail(coverRef)
            runCatching {
                val file = thumb ?: File(coverRef)
                val bytes = file.takeIf { it.isFile }?.readBytes() ?: return@runCatching null
                orilumn.reader.ui.sampledImageBitmapOf(bytes, targetWidthPx)
            }.getOrNull()
        }
    }

    override fun ensureCoverThumbnails(books: List<ShelfBook>) {
        importer.backfillCoverThumbnails(books.map { it.coverRef })
    }

    /** 打开书籍：默认空实现，实际导航由 `MainActivity` 经 `App.onOpenBook` 注入。 */
    override fun openBook(book: ShelfBook) = Unit
}
