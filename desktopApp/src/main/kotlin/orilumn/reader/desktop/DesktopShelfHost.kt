package orilumn.reader.desktop

import androidx.compose.ui.graphics.ImageBitmap
import orilumn.reader.data.epub.BookLineage
import orilumn.reader.data.epub.EpubFingerprint
import orilumn.reader.data.epub.derivedFromBookIdFor
import orilumn.reader.data.epub.importedBookTitle
import orilumn.reader.data.epub.ImportBookKey
import orilumn.reader.data.epub.importKey
import orilumn.reader.data.epub.parseEpubBytes
import orilumn.reader.data.epub.readEpubEntry
import orilumn.reader.data.epub.readEpubFingerprintBytes
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.engine.ChapterStructureStore
import orilumn.reader.engine.ImportStructures
import orilumn.reader.engine.skia.ImageCodec
import orilumn.reader.ui.shelf.ScannedShelfBook
import orilumn.reader.ui.shelf.ShelfBook
import orilumn.reader.ui.shelf.ShelfHost
import orilumn.reader.ui.shelf.ShelfScreenClass
import orilumn.reader.ui.shelf.shelfCoverThumbMaxSidePx
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.readBytes
import okio.Path.Companion.toPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * S32 桌面书架宿主：shared-ui [ShelfHost] 的 JVM 实现。
 *
 * - 导入：FileKit 原生对话框给 `PlatformFile.readBytes()` → 共享 `parseEpubBytes`
 *   解析门控 → 拷贝进 `books/` 私有库；
 * - 封面：`parsed.cover` 原字节存 `covers/`（阅读封面用），另生成
 *   `covers/thumbs/` 供书架显示（Skia 解码/缩放/JPEG，与正文绘制同栈）；
 * - 打开：空实现，窗口导航由 `Main` 经 `App.onOpenBook` 负责（与 S31 Android 壳同口径）。
 */
class DesktopShelfHost(
    private val store: DesktopShelfStore,
    private val booksDir: File = DesktopPaths.booksDir,
    private val coversDir: File = DesktopPaths.coversDir,
    private val cacheDir: File = DesktopPaths.cacheDir,
    private val settingsDir: File = DesktopPaths.settingsDir,
) : ShelfHost {

    /** 导入后结构预建 scope（fire-and-forget，与平板 BookImporter 同式）。 */
    private val buildScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 正在生成缩略图的原图引用，避免书架反复组合时重复解码同一张。 */
    private val thumbInFlight = ConcurrentHashMap.newKeySet<String>()

    /** 一次只做一张：书架首屏多张封面同时缺缩略图时，不把 CPU/内存一起打满。 */
    private val thumbMutex = Mutex()

    override suspend fun scan(file: PlatformFile): ScannedShelfBook? = withContext(Dispatchers.IO) {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@withContext null
        readEpubFingerprintBytes(bytes, cacheDir.absolutePath)?.toScanned()
    }

    override suspend fun import(file: PlatformFile, overwrite: Boolean): Boolean = withContext(Dispatchers.IO) {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@withContext false
        val scanned = parseInTmp(bytes) ?: return@withContext false
        val fingerprint = readEpubFingerprintBytes(bytes, cacheDir.absolutePath)
        val replaceBookId = if (overwrite) {
            val key = fingerprint?.importKey
            if (key != null) {
                store.allBooks().firstOrNull { key.isSameAs(it.toImportBookKey()) }?.id
            } else {
                null
            }
        } else {
            null
        }
        importParsed(bytes, scanned, replaceBookId, fingerprint) != null
    }

    /** 应用内文件管理器：按路径预检（与 [scan] 同一解析门控，不落库）。 */
    suspend fun scanPath(path: String): ScannedShelfBook? = withContext(Dispatchers.IO) {
        val bytes = runCatching { File(path).readBytes() }.getOrNull() ?: return@withContext null
        readEpubFingerprintBytes(bytes, cacheDir.absolutePath)?.toScanned()
    }

    private fun EpubFingerprint.toScanned(): ScannedShelfBook = ScannedShelfBook(
        title = title,
        author = author,
        uid = uid,
        derivedFromUid = derivedFromUid,
        derivedEditionId = derivedEditionId,
    )

    /** 应用内文件管理器：按路径导入（查重由调用方先做，这里只负责落库）。 */
    suspend fun importPath(path: String, replaceBookId: Long? = null): Boolean =
        importPathId(path, replaceBookId) != null

    /** 同 [importPath]，返回落库记录 id（失败为 null）。 */
    suspend fun importPathId(path: String, replaceBookId: Long? = null): Long? = withContext(Dispatchers.IO) {
        val bytes = runCatching { File(path).readBytes() }.getOrNull() ?: return@withContext null
        val scanned = parseInTmp(bytes) ?: return@withContext null
        val fingerprint = runCatching { readEpubFingerprintBytes(bytes, cacheDir.absolutePath) }.getOrNull()
        importParsed(bytes, scanned, replaceBookId, fingerprint)
    }

    /**
     * 启动参数开书（平台层·桌面壳）：路径解析出书名/作者后与书架比对决定开哪份——
     * - 已在架且书架副本与源文件**内容一致**（[epubContentMatches]）⇒ 直接回该条目
     *   （不重复导入，保住阅读进度）；
     * - 已在架但内容不同 ⇒ 覆盖导入：沿用旧书记录与进度，替换文件并清掉旧缓存，
     *   再把新文件的书内附件按合并规则并入；
     * - 不在架 ⇒ 普通导入。
     *
     * 路径无效 / 解析失败 / 导入失败回 null（调用方留在书架），不抛。
     */
    suspend fun openFromPath(path: String): ShelfBook? = withContext(Dispatchers.IO) {
        val file = File(path).takeIf { it.isFile } ?: return@withContext null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@withContext null
        val scanned = parseInTmp(bytes) ?: return@withContext null
        val fingerprint = readEpubFingerprintBytes(bytes, cacheDir.absolutePath)
        val key = fingerprint?.importKey ?: ImportBookKey(scanned.title, scanned.author)
        val existing = store.allBooks().firstOrNull { key.isSameAs(it.toImportBookKey()) }
        if (existing != null && epubContentMatches(File(existing.filePath), file)) return@withContext existing
        if (importParsed(bytes, scanned, existing?.id, fingerprint) == null) return@withContext null
        store.allBooks().firstOrNull { key.isSameAs(it.toImportBookKey()) }
    }

    /** [import] 与 [openFromPath] 的共同导入体（解析已在调用方完成，两者均处于 IO 上下文）。 */
    private suspend fun importParsed(
        bytes: ByteArray,
        scanned: Scanned,
        replaceBookId: Long?,
        fingerprint: EpubFingerprint?,
    ): Long? {
        val replacing = replaceBookId?.let { store.getEntry(it) }
        val target = File(booksDir, "book_${System.currentTimeMillis()}.epub")
            .also { it.parentFile.mkdirs() }
        runCatching { target.writeBytes(bytes) }.getOrNull() ?: return null
        val existingBooks = store.allBooks()
        val title = if (replacing != null) {
            // 派生记录的书名是导入时分配的本地编号，更新同一导出文件时保持不动。
            if (replacing.isDerived) replacing.title else scanned.title
        } else {
            fingerprint?.let { fp ->
                importedBookTitle(fp, existingBooks.map { it.toImportBookKey() })
            } ?: scanned.title
        }
        val entry = if (replacing != null) {
            val updated = replacing.copy(
                title = title,
                author = scanned.author,
                filePath = target.absolutePath,
                coverPath = null,
            )
            store.updateBook(updated)
            clearBookCaches(replacing.id)
            if (replacing.filePath != target.absolutePath) runCatching { File(replacing.filePath).delete() }
            replacing.coverPath?.let { cover ->
                runCatching { File(cover).delete() }
                DesktopPaths.coverThumb(cover)?.let { runCatching { it.delete() } }
            }
            updated
        } else {
            store.addBook(title, scanned.author, target.absolutePath, coverPath = null)
        }
        fingerprint?.let { fp ->
            runCatching {
                val lineages = store.allBooks().map {
                    BookLineage(it.id, it.sourceUid, it.derivedFromUid, it.derivedEditionId)
                }
                store.updateLineage(
                    entry.id,
                    fp.uid,
                    fp.derivedFromUid,
                    fp.derivedEditionId,
                    derivedFromBookIdFor(fp, entry.id, lineages),
                )
            }
        }
        // 导入成功即合并书内附件；失败只记日志，不回收已导入的书，开书读回仍会重试兜底。
        runCatching {
            store.importAnnotationsFromAttachmentAfterImport(
                entry.id,
                target.absolutePath,
                settingsDir.absolutePath,
            )
        }.onSuccess { attachment ->
            if (attachment != null) {
                orilumn.reader.io.Logger.w(
                    "Orilumn.Import",
                    "attachment merged book=${entry.id} entries=${attachment.entries.size} " +
                        "bookmarks=${attachment.bookmarks.size} revisions=${attachment.revisions.size} " +
                        "settings=${attachment.settings != null}",
                )
            }
        }.onFailure {
            orilumn.reader.io.Logger.w("Orilumn.Import", "attachment merge FAIL book=${entry.id} ${it.message}")
        }
        // 导入即建结构（与平板同式）：media-free 章节块级联一次算出持久化，open/翻页不再逐章级联。
        buildScope.launch {
            runCatching {
                ZipEpubResourceReader(target.absolutePath).use { reader ->
                    val s = ChapterStructureStore(
                        okio.FileSystem.SYSTEM, cacheDir.absolutePath.toPath(),
                    )
                    val stats = ImportStructures.buildAllChapterStructures(
                        reader, scanned.spineHrefs, s, "book_${entry.id}",
                    )
                    orilumn.reader.io.Logger.w("Orilumn.Import", "structure prebuilt book=${entry.id} $stats")
                }
            }.onFailure {
                orilumn.reader.io.Logger.w("Orilumn.Import", "structure prebuild FAIL book=${entry.id} ${it.message}")
            }
        }
        // 封面：解码门控（确认字节可解）后原图原样缓存（阅读封面用），再补一张书架缩略图。
        scanned.coverHref?.let { href ->
            val coverBytes = readInTmp(bytes, href)
            if (coverBytes != null && canDecode(coverBytes)) {
                val ext = href.substringAfterLast('.', "png").take(8).lowercase()
                    .filter { it.isLetterOrDigit() }.ifEmpty { "png" }
                val coverFile = File(coversDir, "cover_${entry.id}.$ext")
                    .also { it.parentFile.mkdirs() }
                if (runCatching { coverFile.writeBytes(coverBytes) }.isSuccess) {
                    store.updateCover(entry.id, coverFile.absolutePath)
                    runCatching { writeCoverThumb(coverBytes, coverFile.absolutePath) }
                }
            }
        }
        return entry.id
    }

    override suspend fun loadCover(coverRef: String?, targetWidthPx: Int): ImageBitmap? {
        if (coverRef == null) return null
        return withContext(Dispatchers.IO) {
            // 书架优先读缩略图；存量书还没有缩略图时先显示原图，并在后台静默补一张。
            val thumb = DesktopPaths.coverThumb(coverRef)?.takeIf { it.isFile }
            if (thumb == null) scheduleCoverThumbnail(coverRef)
            runCatching {
                val file = thumb ?: File(coverRef)
                val bytes = file.takeIf { it.isFile }?.readBytes() ?: return@runCatching null
                orilumn.reader.ui.sampledImageBitmapOf(bytes, targetWidthPx)
            }.getOrNull()
        }
    }

    override fun ensureCoverThumbnails(books: List<ShelfBook>) {
        val covers = books.mapNotNull { it.coverRef }
        if (covers.isEmpty()) return
        buildScope.launch {
            for (coverRef in covers) runCatching { ensureCoverThumbnail(coverRef) }
        }
    }

    override fun openBook(book: ShelfBook) = Unit

    /** 书架读取封面时发现缩略图缺失，顺手排一张后台补，不阻塞当前这一帧。 */
    private fun scheduleCoverThumbnail(coverRef: String?) {
        val ref = coverRef ?: return
        if (DesktopPaths.coverThumb(ref)?.isFile == true) return
        buildScope.launch { runCatching { ensureCoverThumbnail(ref) } }
    }

    private suspend fun ensureCoverThumbnail(coverRef: String) {
        val thumb = DesktopPaths.coverThumb(coverRef) ?: return
        if (thumb.isFile) return
        if (!thumbInFlight.add(coverRef)) return
        try {
            thumbMutex.withLock {
                if (thumb.isFile) return@withLock
                val bytes = File(coverRef).takeIf { it.isFile }?.readBytes() ?: return@withLock
                writeCoverThumb(bytes, coverRef)
            }
        } finally {
            thumbInFlight.remove(coverRef)
        }
    }

    /** 按桌面滑块最大档的像素尺寸缩到长边上限，再用高质量 JPEG 落盘；原图不动。 */
    private fun writeCoverThumb(bytes: ByteArray, coverRef: String): String? {
        val thumb = DesktopPaths.coverThumb(coverRef) ?: return null
        if (thumb.isFile) return thumb.absolutePath
        val bounds = ImageCodec.probeBounds(bytes) ?: return null
        val maxSide = shelfCoverThumbMaxSidePx(ShelfScreenClass.Desktop, density = 2f)
        val targetWidth = if (bounds.first >= bounds.second) {
            maxSide
        } else {
            (maxSide.toFloat() * bounds.first / bounds.second).roundToInt().coerceAtLeast(1)
        }
        val decoded = ImageCodec.decodeScaled(bytes, targetWidth) ?: return null
        val jpeg = ImageCodec.encodeJpeg(decoded.image) ?: return null
        thumb.parentFile?.mkdirs()
        val tmp = File(thumb.parentFile, "${thumb.name}.${System.nanoTime()}.tmp")
        tmp.writeBytes(jpeg)
        if (!tmp.renameTo(thumb)) {
            tmp.copyTo(thumb, overwrite = true)
            tmp.delete()
        }
        return thumb.absolutePath
    }

    /** 替换同一本书后旧正文对应的结构 / 分页 / 单页快照缓存全部作废（按书 id 存储）。 */
    private fun clearBookCaches(bookId: Long) {
        for (relative in listOf("structure/book_$bookId", "pagination/book_$bookId", "page/book_$bookId")) {
            runCatching { File(cacheDir, relative).deleteRecursively() }
        }
    }

    private data class Scanned(val title: String, val author: String?, val coverHref: String?, val spineHrefs: List<String>)

    private fun parseInTmp(bytes: ByteArray): Scanned? {
        val parsed = parseEpubBytes(bytes, cacheDir.absolutePath) ?: return null
        return Scanned(parsed.title, parsed.author, parsed.cover, parsed.spine.map { it.href })
    }

    private fun readInTmp(epubBytes: ByteArray, href: String): ByteArray? =
        readEpubEntry(epubBytes, cacheDir.absolutePath, href)

    private fun canDecode(bytes: ByteArray): Boolean =
        runCatching { Image.makeFromEncoded(bytes).close(); true }.getOrDefault(false)
}

/** 比对时忽略的成员：阅读器/Calibre 打开书时会回写书签文件，它不承载书籍内容。 */
private const val EPUB_VOLATILE_MEMBER = "META-INF/calibre_bookmarks.txt"

/**
 * 两份 EPUB 的**内容**比对（平台层·桌面壳）：逐成员解压后比字节，成员顺序与压缩方式无关，
 * 并忽略 [EPUB_VOLATILE_MEMBER]。
 *
 * 逐字节比对会被「只回写了书签 / 只是重新打包（时间戳、压缩级别变化）」误判成内容不同，
 * 进而覆盖重导换掉书 id、把阅读进度冲掉。任一应比成员不同、任一文件读不出 ⇒ 不同
 * （触发覆盖导入自愈）。
 */
internal fun epubContentMatches(a: File, b: File): Boolean {
    if (!a.isFile || !b.isFile) return false
    return runCatching { zipContentEquals(epubMembers(a), epubMembers(b)) }
        .getOrDefault(false)
}

/**
 * 解出 EPUB 成员（名 → 解压后字节），跳过目录项与 [EPUB_VOLATILE_MEMBER]。
 * 复用共享 [ZipEpubResourceReader]（okio），与解析共用同一套容错，不另起解压实现。
 */
private fun epubMembers(f: File): Map<String, ByteArray> {
    val out = HashMap<String, ByteArray>()
    ZipEpubResourceReader(f.absolutePath).use { reader ->
        for (name in reader.entryNames()) {
            if (name == EPUB_VOLATILE_MEMBER) continue
            out[name] = reader.readBytes(name) ?: error("EPUB member unreadable: $name")
        }
    }
    return out
}

private fun zipContentEquals(x: Map<String, ByteArray>, y: Map<String, ByteArray>): Boolean =
    x.keys == y.keys && x.all { (k, v) -> y.getValue(k).contentEquals(v) }
