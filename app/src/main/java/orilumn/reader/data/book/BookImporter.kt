package orilumn.reader.data.book

import android.content.Context
import android.net.Uri
import okio.FileSystem
import okio.Path.Companion.toPath
import orilumn.reader.data.epub.EpubBookStore
import orilumn.reader.data.epub.BookLineage
import orilumn.reader.data.epub.EpubFormatException
import orilumn.reader.data.epub.derivedFromBookIdFor
import orilumn.reader.data.epub.importedBookTitle
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.epub.parseEpubBytes
import orilumn.reader.data.epub.readEpubEntry
import orilumn.reader.data.epub.readEpubFingerprintBytes
import orilumn.reader.engine.ChapterStructureStore
import orilumn.reader.engine.ImportStructures
import orilumn.reader.engine.skia.ImageCodec
import orilumn.reader.io.Logger
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Imports e-books the user selects via SAF into the shelf:
 * copy into the private library directory → parse metadata with the self-built [EpubParser] → write into [BookRepository].
 *
 * **Book files kept private, metadata kept private**:
 *  - After SAF selection, **copy** the book file into the private `filesDir/books/`; `Book.filePath` stores the private absolute path.
 *  - The private directory needs no permission, is stably readable, and is cleared on uninstall; copying avoids relying
 *    on SAF temporary grants (a one-session uri dies on restart).
 *  - Metadata such as book info / reading progress / settings lives in the private SQLDelight database, managed by [BookRepository].
 *  - Parsing goes "write a temp copy first → read the zip" ([ZipEpubResourceReader] is file-path based), then deletes the temp file.
 */
class BookImporter(
    private val context: Context,
    private val repository: BookRepository,
    /** 书架缩略图长边上限（px）；由平台壳按设备形态与显示密度提供。 */
    private val coverThumbMaxSidePx: () -> Int,
) {

    /** 导入后结构预建 scope（fire-and-forget：导入返回不等待，全书级联在后台一次算完）。 */
    private val buildScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 存量书缩略图补齐 scope（静默后台，逐本顺序做，不跟导入/阅读抢线程）。 */
    private val coverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 正在生成缩略图的原图引用，避免书架反复组合时重复解码同一张。 */
    private val thumbInFlight = ConcurrentHashMap.newKeySet<String>()

    /** 一次只做一张：书架首屏多张封面同时缺缩略图时，不把 CPU/内存一起打满。 */
    private val thumbMutex = Mutex()

    /**
     * Import pre-check: only parses the selected book's metadata (title/author), **copies no files, stores nothing**.
     * Used to detect duplicates against books already in the library. Returns null on parse failure.
     */
    suspend fun scan(uri: Uri): ScannedBook? = withContext(Dispatchers.IO) {
        val bytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull() ?: return@withContext null
        scanBytes(bytes)
    }

    /**
     * Import the selected e-book, returning the new record's primary key; throws on failure.
     *
     * @param uri the content:// uri returned by SAF selection (valid only for this session, used for one-shot read + copy).
     */
    suspend fun import(uri: Uri): Result<Long> = withContext(Dispatchers.IO) {
        val bytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull() ?: return@withContext Result.failure(IllegalStateException("无法打开所选文件"))
        importBytes(bytes)
    }

    /** 应用内文件管理器的按路径预检（与 [scan] 同一解析门控，不落库、不拷贝）。 */
    suspend fun scanPath(path: String): ScannedBook? = withContext(Dispatchers.IO) {
        val bytes = runCatching { File(path).readBytes() }.getOrNull() ?: return@withContext null
        scanBytes(bytes)
    }

    /** 应用内文件管理器的按路径导入（与 [importBytes] 同一落库/封面/结构预建流程）。 */
    suspend fun importPath(path: String, replaceBookId: Long? = null): Result<Long> = withContext(Dispatchers.IO) {
        val bytes = runCatching { File(path).readBytes() }.getOrNull()
            ?: return@withContext Result.failure(IllegalStateException("无法读取所选文件"))
        importBytes(bytes, replaceBookId)
    }

    /**
     * Import pre-check (byte version for shared-ui [ShelfHost]): only parses metadata,
     * copies no files, stores nothing. Used for duplicate detection. Returns null on failure.
     *
     * S31: mpfilepicker (FileKit) gives `PlatformFile.readBytes()` instead of a SAF uri;
     * the byte path shares the same parse gate as [scan].
     */
    suspend fun scanBytes(bytes: ByteArray): ScannedBook? = withContext(Dispatchers.IO) {
        runCatching {
            val fp = readEpubFingerprintBytes(bytes, context.cacheDir.absolutePath)
                ?: throw EpubFormatException("无法读取书元数据")
            ScannedBook(
                title = fp.title,
                author = fp.author,
                uid = fp.uid,
                derivedFromUid = fp.derivedFromUid,
                derivedEditionId = fp.derivedEditionId,
            )
        }.getOrNull()
    }

    /**
     * Import from raw bytes (byte version for shared-ui [ShelfHost]).
     * Semantics identical to [import]: temp copy → parse gate → private copy → Room row → cover.
     *
     * [replaceBookId] 非空且书仍存在时按「同一本书」处理：沿用原记录 id，替换图书文件与封面、
     * 清理旧缓存，保留原有笔记 / 书签 / 修订 / 设置 / 进度等记录，再把新文件的书内附件并入。
     */
    suspend fun importBytes(bytes: ByteArray, replaceBookId: Long? = null): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val parsed = parseEpubBytes(bytes, context.cacheDir.absolutePath)
                ?: throw EpubFormatException("书中没有可读正文章节")
            val fingerprint = runCatching {
                readEpubFingerprintBytes(bytes, context.cacheDir.absolutePath)
            }.getOrNull()
            val name = "book_${System.currentTimeMillis()}.epub"
            val target = copyToPrivate(name, bytes)
                ?: throw IllegalStateException("无法写入书库目录")
            val replacing = replaceBookId?.let { repository.getBook(it) }
            val existingBooks = repository.allBooks()
            val title = if (replacing != null) {
                // 派生记录的书名是导入时分配的本地编号，更新同一导出文件时保持不动。
                if (replacing.isDerived) replacing.title else parsed.title
            } else {
                fingerprint?.let { fp ->
                    importedBookTitle(fp, existingBooks.map { it.toImportBookKey() })
                } ?: parsed.title
            }
            val id = if (replacing != null) {
                repository.updateBook(
                    replacing.copy(
                        title = title,
                        author = parsed.author,
                        filePath = target,
                        coverPath = null,
                    ),
                )
                clearBookCaches(replacing.id)
                // 旧文件不立即删除：开着的阅读页可能仍在从旧路径读章节；无主文件由下次启动清理。
                deleteCover(replacing.coverPath)
                replacing.id
            } else {
                repository.addBook(title, parsed.author, target)
            }
            runCatching {
                fingerprint?.let { fp ->
                    val lineages = repository.allBooks().map {
                        BookLineage(it.id, it.sourceUid, it.derivedFromUid, it.derivedEditionId)
                    }
                    repository.updateLineage(
                        id,
                        fp.uid,
                        fp.derivedFromUid,
                        fp.derivedEditionId,
                        derivedFromBookIdFor(fp, id, lineages),
                    )
                }
            }
            // 导入成功即合并书内附件；失败只记日志，不回收已导入的书，开书读回仍会重试兜底。
            runCatching {
                repository.importAnnotationsFromAttachmentAfterImport(
                    id,
                    target,
                    File(context.filesDir, "settings").absolutePath,
                )
            }.onSuccess { attachment ->
                if (attachment != null) {
                    Logger.w(
                        "Orilumn.Import",
                        "attachment merged book=$id entries=${attachment.entries.size} " +
                            "bookmarks=${attachment.bookmarks.size} revisions=${attachment.revisions.size} " +
                            "settings=${attachment.settings != null}",
                    )
                }
            }.onFailure { Logger.w("Orilumn.Import", "attachment merge FAIL book=$id ${it.message}") }
            val coverPath = parsed.cover?.let { href ->
                val coverBytes = readEpubEntry(bytes, context.cacheDir.absolutePath, href)
                    ?: return@let null
                saveCover(coverBytes, id, href.substringAfterLast('.', "jpg"))
            }
            if (coverPath != null) {
                repository.getBook(id)?.let { repository.updateBook(it.copy(coverPath = coverPath)) }
            }
            if (replacing != null) BookImportEvents.notifyBookReplaced(replacing.id)
            // 导入即建结构：全书 media-free 章节的块级联一次算出持久化（open/翻页/重排不再逐章级联）。
            // 后台 fire-and-forget；老书缺失由 open 首次触达补算补存（ensureMarkup→prepareLight 回调）。
            buildScope.launch {
                runCatching {
                    ZipEpubResourceReader(target).use { reader ->
                        val store = ChapterStructureStore(FileSystem.SYSTEM, context.cacheDir.absolutePath.toPath())
                        val stats = ImportStructures.buildAllChapterStructures(
                            reader, parsed.spine.map { it.href }, store, "book_$id",
                        )
                        Logger.w("Orilumn.Import", "structure prebuilt book=$id $stats")
                        // 开书骨架（书脊 + 目录）导入时就写：第一次开书也不必再解析一遍 OPF/目录。
                        EpubBookStore(FileSystem.SYSTEM, context.cacheDir.absolutePath.toPath())
                            .write(id, reader.identity(), orilumn.reader.BuildConfig.VERSION_CODE, parsed)
                    }
                }.onFailure { Logger.w("Orilumn.Import", "structure prebuild FAIL book=$id ${it.message}") }
            }
            id
        }
    }
    /**
     * 启动时清理不再被书库引用的旧书文件（覆盖导入换下来的旧文件等）。
     * 刚写入的文件留出一分钟窗口，避开导入进行中的新目标。
     */
    fun removeOrphanBookFiles(referencedPaths: Collection<String>, minAgeMillis: Long = 60_000L) {
        val keep = referencedPaths.mapNotNull { path ->
            runCatching { File(path).canonicalPath }.getOrNull()
        }.toSet()
        val cutoff = System.currentTimeMillis() - minAgeMillis
        val dir = File(context.filesDir, "books")
        dir.listFiles()?.forEach { file ->
            if (!file.isFile || !file.name.endsWith(".epub") || file.lastModified() > cutoff) return@forEach
            val path = runCatching { file.canonicalPath }.getOrNull() ?: return@forEach
            if (path !in keep) {
                runCatching { file.delete() }.onSuccess {
                    Logger.w("Orilumn.Import", "orphan book removed ${file.name}")
                }
            }
        }
    }

    /** 替换同一本书后旧正文对应的结构 / 分页 / 单页快照缓存全部作废（按书 id 存储）。 */
    private fun clearBookCaches(bookId: Long) {
        for (relative in listOf("structure/book_$bookId", "pagination/book_$bookId", "page/book_$bookId")) {
            runCatching { File(context.cacheDir, relative).deleteRecursively() }
        }
    }

    /** Write the book bytes into the private `filesDir/books/`, returning the absolute path; null when the write fails. */
    private fun copyToPrivate(name: String, bytes: ByteArray): String? {
        return runCatching {
            val dir = File(context.filesDir, "books").apply { mkdirs() }
            val f = File(dir, name)
            f.writeBytes(bytes)
            f.absolutePath
        }.getOrNull()
    }

    /**
     * 原图原字节存 `filesDir/covers/cover_{bookId}.{ext}`（阅读封面继续用原图），
     * 另按当前设备最大书架尺寸生成 `covers/thumbs/cover_{bookId}.jpg` 供书架显示；null 表示原图写入失败。
     */
    private fun saveCover(bytes: ByteArray, bookId: Long, ext: String): String? {
        return runCatching {
            // 与旧管线一致：确认字节确实能当图片解码，坏封面仍按“无封面”处理。
            ImageCodec.probeBounds(bytes) ?: return@runCatching null
            val dir = File(context.filesDir, "covers").apply { mkdirs() }
            val safeExt = ext.lowercase().filter { it.isLetterOrDigit() }.take(8).ifEmpty { "jpg" }
            val original = File(dir, "cover_$bookId.$safeExt")
            original.writeBytes(bytes)
            // 缩略图失败不影响导入，书架会回退到原图并在之后静默补。
            runCatching { writeCoverThumb(bytes, original.absolutePath) }
            original.absolutePath
        }.getOrNull()
    }

    /** 书架每拿到一批书目就调用：只补缺失的缩略图，逐本顺序做，失败静默跳过。 */
    fun backfillCoverThumbnails(books: List<String?>) {
        if (books.isEmpty()) return
        coverScope.launch {
            for (coverRef in books) {
                if (coverRef.isNullOrBlank()) continue
                runCatching { ensureCoverThumbnail(coverRef) }
            }
        }
    }

    /** 书架读取封面时发现缩略图缺失，顺手排一张后台补，不阻塞当前这一帧。 */
    fun scheduleCoverThumbnail(coverRef: String?) {
        val ref = coverRef ?: return
        coverScope.launch { runCatching { ensureCoverThumbnail(ref) } }
    }

    private suspend fun ensureCoverThumbnail(coverRef: String) {
        val thumbPath = thumbPathFor(coverRef) ?: return
        if (File(thumbPath).isFile) return
        if (!thumbInFlight.add(coverRef)) return
        try {
            thumbMutex.withLock {
                if (File(thumbPath).isFile) return@withLock
                val bytes = File(coverRef).takeIf { it.isFile }?.readBytes() ?: return@withLock
                writeCoverThumb(bytes, coverRef)
            }
        } finally {
            thumbInFlight.remove(coverRef)
        }
    }

    /** 按当前设备滑块最大档的像素尺寸缩到长边上限，再用高质量 JPEG 落盘；原图不动。 */
    private fun writeCoverThumb(bytes: ByteArray, coverRef: String): String? {
        val thumbPath = thumbPathFor(coverRef) ?: return null
        val thumb = File(thumbPath)
        if (thumb.isFile) return thumbPath
        val bounds = ImageCodec.probeBounds(bytes) ?: return null
        val maxSide = coverThumbMaxSidePx().coerceAtLeast(1)
        val targetWidth = if (bounds.first >= bounds.second) {
            maxSide
        } else {
            (maxSide.toFloat() * bounds.first / bounds.second).roundToInt().coerceAtLeast(1)
        }
        val decoded = ImageCodec.decodeScaled(bytes, targetWidth) ?: return null
        val jpeg = ImageCodec.encodeJpeg(decoded.image) ?: return null
        writeAtomic(thumb, jpeg)
        return thumbPath
    }

    /** 先写同目录临时文件再改名，后台任务被中断时不会留下半张缩略图。 */
    private fun writeAtomic(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        /** 原图 → 同目录 `thumbs/<同名>.jpg`；路径为空或无上级目录时返回 null。 */
        fun thumbPathFor(coverRef: String?): String? {
            if (coverRef.isNullOrBlank()) return null
            val original = File(coverRef)
            val name = original.nameWithoutExtension
            val parent = original.parentFile ?: return null
            if (name.isBlank()) return null
            return File(File(parent, "thumbs"), "$name.jpg").absolutePath
        }

        /** 删封面时把原图与缩略图一起删（缩略图缺失不影响原图清理）。 */
        fun deleteCover(coverRef: String?) {
            if (coverRef.isNullOrBlank()) return
            runCatching { File(coverRef).delete() }
            thumbPathFor(coverRef)?.let { runCatching { File(it).delete() } }
        }
    }
}

/** Book metadata obtained by the pre-check scan (used for duplicate detection before import). */
data class ScannedBook(
    val title: String,
    val author: String?,
    val uid: String? = null,
    val derivedFromUid: String? = null,
    val derivedEditionId: String? = null,
) {
    fun toImportBookKey(): orilumn.reader.data.epub.ImportBookKey =
        orilumn.reader.data.epub.ImportBookKey(
            title = title,
            author = author,
            uid = uid,
            derivedFromUid = derivedFromUid,
            derivedEditionId = derivedEditionId,
        )
}

/** 同进程内书文件被覆盖导入替换后的通知；阅读页据此退出，避免继续使用被替换的旧文件。 */
object BookImportEvents {
    private val listeners = CopyOnWriteArrayList<(Long) -> Unit>()

    fun addOnBookReplaced(listener: (Long) -> Unit) {
        listeners.add(listener)
    }

    fun removeOnBookReplaced(listener: (Long) -> Unit) {
        listeners.remove(listener)
    }

    fun notifyBookReplaced(bookId: Long) {
        listeners.forEach { runCatching { it(bookId) } }
    }
}
