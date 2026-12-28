package orilumn.reader.data.epub

import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.openZip
import okio.use
import orilumn.reader.io.Logger

/**
 * Abstract EPUB resource reader, hiding the underlying access method (zip / directory / network etc.).
 *
 * The parser only depends on this interface, so it becomes pure logic unit-testable on the JVM.
 * All paths are normalized via [normalizePath] to lowercase before indexing/lookup, tolerating
 * inconsistent casing in "dirty" books.
 */
interface EpubResourceReader : AutoCloseable {
    /** All entry paths (already normalized). */
    fun entries(): Sequence<String>

    /**
     * All entry paths with their **original casing**（导出重打包用；[entries] 是归一化键，
     * 写回 ZIP 时不能把 `OEBPS/Images/A.JPG` 写成小写——包里引用是大小写敏感的）。
     *
     * 默认与 [entries] 相同（没有原始名字的来源），ZIP 实现会覆盖。
     */
    fun entryNames(): Sequence<String> = entries()

    /** Read a text entry; null when absent. */
    fun readText(path: String): String?

    /** Read a binary entry (image/font); null when absent. */
    fun readBytes(path: String): ByteArray?

    /**
     * 这份资源的**身份**（路径 + 体积 + 最后修改时间之类），供「按资源内容缓存解析结果」的调用方
     * 判定缓存还认不认。默认 null = 无法判定 ⇒ 调用方不得缓存（宁可不缓存，不可用旧骨架开新书）。
     *
     * 只描述"哪份文件"，不读内容：算它必须远比重解析便宜。
     */
    fun identity(): String? = null

    /** 条目在包里的时间戳（毫秒）；实现对目录/流式来源可回 null。用于没有 `dcterms:modified` 的旧书版本比较。 */
    fun lastModifiedAtMillis(path: String): Long? = null

    /** Unified path normalization: backslashes to forward slashes, strip leading/trailing slashes, lowercase. */
    fun normalizePath(p: String): String = p.replace('\\', '/').trim('/').lowercase()

    /**
     * Resolves a potentially-relative href (e.g. a stylesheet `<link href>`) against the directory of
     * [basePath] and collapses `..`/`.` segments. Returned path keeps the original casing (lookups are
     * case-insensitive via readText), and is relative to the archive root — suitable to pass to
     * [readText].
     */
    fun resolveRelative(basePath: String, relative: String): String {
        val baseDir = basePath.substringBeforeLast('/', "")
        val joined = if (baseDir.isEmpty()) relative else "$baseDir/$relative"
        return collapsePath(joined)
    }

    /** Collapses `.` and `..` segments in a `/`-separated relative path (backslashes → `/`). */
    fun collapsePath(p: String): String {
        val parts = ArrayDeque<String>()
        for (seg in p.replace('\\', '/').split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    override fun close() {}
}

/**
 * The [EpubResourceReader] implementation based on a zip file (okio's KMP readable zip file system).
 *
 * An EPUB is essentially a zip package; this implementation lowercases entry paths for indexing and
 * looks up with lowercase keys, thus supporting both spec paths (`META-INF/container.xml`) and the
 * common "original-file case drift" dirty books. Note: cannot look up the entry path directly (it is
 * case-sensitive; looking up a lowercase name would miss uppercase entries).
 */
class ZipEpubResourceReader(path: String) : EpubResourceReader {
    /** 书文件路径（[identity] 用；也保留给日志）。 */
    private val filePath: String = path

    /** 修过 extra 的临时副本；[close] 时删除。正常 ZIP 为 null，不产生任何拷贝。 */
    private var repairedPath: Path? = null
    private var repairTried = false

    /** Read-only file system view over the zip archive (JVM/Android both include the zip variant). */
    private var zip: FileSystem = run {
        val source = path.toPath()
        try {
            FileSystem.SYSTEM.openZip(source)
        } catch (e: IOException) {
            val repaired = repairZipExtrasToTemp(source)
            if (repaired == null) {
                throw e
            }
            repairedPath = repaired
            repairTried = true
            try {
                FileSystem.SYSTEM.openZip(repaired)
            } catch (t: Throwable) {
                runCatching { FileSystem.SYSTEM.delete(repaired) }
                throw e
            }
        }
    }

    private val root: Path = "/".toPath()

    /** 解压库因畸形 extra 报 bad zip 时，换一份修过 extra 的临时副本重试一次。 */
    private fun reopenRepaired(): Boolean {
        if (repairTried) return false
        repairTried = true
        val repaired = repairZipExtrasToTemp(filePath.toPath()) ?: return false
        return try {
            zip = FileSystem.SYSTEM.openZip(repaired)
            repairedPath = repaired
            Logger.w("Orilumn.EPUB", "zip extra repaired: $filePath")
            true
        } catch (e: IOException) {
            runCatching { FileSystem.SYSTEM.delete(repaired) }
            false
        }
    }

    private fun readEntry(entry: Path): ByteArray =
        zip.source(entry).buffer().use { it.readByteArray() }

    private fun readEntryTolerant(entry: Path): ByteArray =
        try {
            readEntry(entry)
        } catch (e: IOException) {
            if (reopenRepaired()) readEntry(entry) else throw e
        }

    private fun metadataTolerant(entry: Path) =
        try {
            zip.metadataOrNull(entry)
        } catch (e: IOException) {
            if (reopenRepaired()) zip.metadataOrNull(entry) else throw e
        }

    override fun close() {
        repairedPath?.let { p ->
            repairedPath = null
            runCatching { FileSystem.SYSTEM.delete(p) }
        }
    }

    /** Normalized (lowercase) path → real entry. The key to case-insensitive lookup. */
    private val normalized: Map<String, Path> by lazy {
        val m = HashMap<String, Path>()
        // listRecursively yields every entry plus synthesized parent directories; keep plain files only.
        zip.listRecursively(root).forEach { p ->
            if (metadataTolerant(p)?.isDirectory != true) {
                m[normalizePath(p.toString())] = p
            }
        }
        m
    }

    override fun entries(): Sequence<String> = normalized.keys.asSequence()

    /** 真实条目名（保留大小写与路径分隔），供重打包原样写回。 */
    override fun entryNames(): Sequence<String> = normalized.values.asSequence().map { it.toString().trimStart('/') }

    override fun readText(path: String): String? =
        readBytes(path)?.toString(Charsets.UTF_8)

    /**
     * 路径 + 体积 + 最后修改时间：书被重新导入/替换/同名覆盖时三者至少变一项，
     * 旧骨架（书脊 + 目录）随之作废。取不到元数据（文件丢了/无权限）⇒ null（不缓存）。
     */
    override fun identity(): String? {
        val meta = runCatching { FileSystem.SYSTEM.metadataOrNull(filePath.toPath()) }.getOrNull() ?: return null
        val size = meta.size ?: return null
        return "$filePath|$size|${meta.lastModifiedAtMillis ?: 0L}"
    }

    /**
     * 先按调用方给的路径原样直读：`container.xml` 和它指出的 OPF 路径通常与包内条目大小写完全一致，
     * 直接命中就不必扫全包目录建索引。导入前要逐本取指纹，扫目录（每本几百上千个条目）才是大头。
     */
    override fun readBytes(path: String): ByteArray? {
        readDirect(path)?.let { return it }
        val entry = normalized[normalizePath(path)] ?: return null
        return readEntryTolerant(entry)
    }

    /** 按原样读条目；不存在或读不出来（含目录条目）回 null，不碰 [normalized]。 */
    private fun readDirect(path: String): ByteArray? {
        val entry = directEntryPath(path) ?: return null
        val meta = runCatching { metadataTolerant(entry) }.getOrNull() ?: return null
        if (meta.isDirectory) return null
        return runCatching { readEntryTolerant(entry) }.getOrNull()
    }

    private fun directEntryPath(path: String): Path? {
        val trimmed = path.replace('\\', '/').trim('/')
        return if (trimmed.isEmpty()) null else "/$trimmed".toPath()
    }

    override fun lastModifiedAtMillis(path: String): Long? {
        directEntryPath(path)?.let { direct ->
            runCatching { metadataTolerant(direct) }.getOrNull()
                ?.let { return it.lastModifiedAtMillis }
        }
        val entry = normalized[normalizePath(path)] ?: return null
        return runCatching { metadataTolerant(entry)?.lastModifiedAtMillis }.getOrNull()
    }
}