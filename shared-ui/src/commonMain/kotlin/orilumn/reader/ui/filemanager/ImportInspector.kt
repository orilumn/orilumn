package orilumn.reader.ui.filemanager

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import orilumn.reader.data.epub.BookLineage
import orilumn.reader.data.epub.EpubFingerprint
import orilumn.reader.data.epub.ImportDecision
import orilumn.reader.data.epub.classifyImport
import orilumn.reader.data.epub.isDerivedEdition
import orilumn.reader.data.epub.readEpubFingerprint

/** 书库里一本书的最小快照，供导入对照匹配使用。 */
data class ImportLibraryBook(
    val id: Long,
    val title: String,
    val author: String?,
    val filePath: String,
    /** 谱系快照（判重用；非派生书 derivedFromUid/derivedEditionId 为 null）。 */
    val sourceUid: String? = null,
    val derivedFromUid: String? = null,
    val derivedEditionId: String? = null,
)

/**
 * 导入前对照书库：并发解析候选文件指纹，按书名+作者索引匹配书库副本。
 *
 * [readFingerprint] 允许宿主注入缓存（按 path|size|mtime 命中则跳过 zip 解析）。
 * [readLibraryVersion] 读取书库副本的版本时间，宿主可缓存同一 bookId 的结果。
 */
suspend fun inspectBookImports(
    paths: List<String>,
    books: List<ImportLibraryBook>,
    onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    readFingerprint: (String) -> EpubFingerprint? = { readEpubFingerprint(it) },
    readLibraryVersion: (ImportLibraryBook) -> Long? = { readEpubFingerprint(it.filePath)?.versionAtMillis },
): ImportInspection {
    if (paths.isEmpty()) return ImportInspection()
    if (books.isEmpty()) {
        val fresh = paths.mapIndexed { index, path ->
            onProgress(index + 1, paths.size)
            val fp = readFingerprint(path)
            ImportCandidate(path, fp?.title ?: leafName(path), fp?.author, fp?.versionAtMillis)
        }
        return ImportInspection(fresh = fresh)
    }

    val originalBooks = books.filterNot { isDerivedEdition(it.derivedFromUid, it.derivedEditionId) }
    val bookIndex = originalBooks.associateBy { bookKey(it.title, it.author) }
    val uidIndex = buildMap {
        originalBooks.forEach { book ->
            val uid = book.sourceUid?.takeIf { it.isNotBlank() } ?: return@forEach
            putIfAbsent(uid, book)
        }
    }
    val lineages = books.map { BookLineage(it.id, it.sourceUid, it.derivedFromUid, it.derivedEditionId) }
    val libraryVersions = HashMap<Long, Long?>()
    val libraryMutex = Mutex()
    val done = IntCounter()
    val total = paths.size
    val semaphore = Semaphore(4)

    val candidates = coroutineScope {
        paths.map { path ->
            async {
                semaphore.withPermit {
                    val candidate = inspectOne(
                        path,
                        bookIndex,
                        uidIndex,
                        lineages,
                        libraryVersions,
                        libraryMutex,
                        readFingerprint,
                        readLibraryVersion,
                    )
                    onProgress(done.incrementAndGet(), total)
                    candidate
                }
            }
        }.awaitAll()
    }

    val newer = mutableListOf<ImportCandidate>()
    val older = mutableListOf<ImportCandidate>()
    val fresh = mutableListOf<ImportCandidate>()
    val derived = mutableListOf<ImportCandidate>()
    for ((candidate, freshness) in candidates) {
        when (freshness) {
            ImportFreshness.Newer -> newer += candidate
            ImportFreshness.Older -> older += candidate
            ImportFreshness.New -> fresh += candidate
            ImportFreshness.Derived -> derived += candidate
        }
    }
    return ImportInspection(newer = newer, older = older, fresh = fresh, derived = derived)
}

private suspend fun inspectOne(
    path: String,
    bookIndex: Map<Pair<String, String>, ImportLibraryBook>,
    uidIndex: Map<String, ImportLibraryBook>,
    lineages: List<BookLineage>,
    libraryVersions: HashMap<Long, Long?>,
    libraryMutex: Mutex,
    readFingerprint: (String) -> EpubFingerprint?,
    readLibraryVersion: (ImportLibraryBook) -> Long?,
): Pair<ImportCandidate, ImportFreshness> {
    val fingerprint = readFingerprint(path)
    if (fingerprint == null) {
        return ImportCandidate(path, leafName(path)) to ImportFreshness.New
    }
    val titleAuthorMatch = bookIndex[bookKey(fingerprint.title, fingerprint.author)]
        ?.let { BookLineage(it.id, it.sourceUid, it.derivedFromUid, it.derivedEditionId) }
    val decision = classifyImport(fingerprint, lineages, titleAuthorMatch)
    if (decision == ImportDecision.NewDerived || decision == ImportDecision.UpdateDerived) {
        // 派生版永不覆盖原书：单独成组，导入时按自身谱系更新或新建记录。
        return ImportCandidate(
            path = path,
            title = fingerprint.title,
            author = fingerprint.author,
            versionAtMillis = fingerprint.versionAtMillis,
            decision = decision,
        ) to ImportFreshness.Derived
    }
    val match = when (decision) {
        ImportDecision.UidMatch -> fingerprint.uid?.let { uidIndex[it] }
        ImportDecision.TitleAuthorMatch -> bookIndex[bookKey(fingerprint.title, fingerprint.author)]
        else -> null
    }
    if (match == null) {
        return ImportCandidate(path, fingerprint.title, fingerprint.author, fingerprint.versionAtMillis) to ImportFreshness.New
    }
    val libraryVersion = libraryVersionFor(match, libraryVersions, libraryMutex, readLibraryVersion)
    val candidate = ImportCandidate(
        path = path,
        title = fingerprint.title,
        author = fingerprint.author,
        versionAtMillis = fingerprint.versionAtMillis,
        libraryVersionAtMillis = libraryVersion,
    )
    val freshness = classifyImportVersion(fingerprint.versionAtMillis, libraryVersion)
    return candidate to freshness
}

private suspend fun libraryVersionFor(
    book: ImportLibraryBook,
    cache: HashMap<Long, Long?>,
    mutex: Mutex,
    readLibraryVersion: (ImportLibraryBook) -> Long?,
): Long? {
    mutex.withLock {
        if (book.id in cache) return cache[book.id]
    }
    val version = readLibraryVersion(book)
    mutex.withLock {
        return cache.getOrPut(book.id) { version }
    }
}

private fun bookKey(title: String, author: String?): Pair<String, String> =
    title.lowercase() to (author ?: "")

private class IntCounter {
    private val mutex = Mutex()
    private var value = 0

    suspend fun incrementAndGet(): Int = mutex.withLock { ++value }
}
