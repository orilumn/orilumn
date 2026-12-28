package orilumn.reader.io

import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.openZip

/** 从压缩包中解出的一条可导入文件。 */
data class ExtractedArchiveFile(
    val path: String,
    val name: String,
    val sizeBytes: Long,
)

/**
 * 解开压缩包，只把扩展名在 [allowedExtensions] 内的文件提取到 [targetDir]。
 *
 * 目录、隐藏的 `._*`、`__MACOSX` 与不支持的文件静默跳过；文件名清洗后同名自动加序号。
 * 失败时清掉本次已写出的半成品并抛出异常，由调用方决定如何提示。
 */
fun extractArchiveFiles(
    archivePath: String,
    targetDir: String,
    allowedExtensions: Set<String>,
): List<ExtractedArchiveFile> {
    val fs = FileSystem.SYSTEM
    val allowed = allowedExtensions.map { it.lowercase() }.toSet()
    val dir = targetDir.toPath()
    val created = mutableListOf<Path>()
    try {
        fs.createDirectories(dir)
        val zip = fs.openZip(archivePath.toPath())
        val out = mutableListOf<ExtractedArchiveFile>()
        for (entry in zip.listRecursively("/".toPath())) {
            val meta = zip.metadataOrNull(entry) ?: continue
            if (meta.isDirectory) continue
            val rawPath = entry.toString()
            val name = entry.name
            if (name.startsWith("._") || rawPath.split('/').any { it == "__MACOSX" }) continue
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext !in allowed) continue
            val safe = safeArchiveName(name, ext)
            if (safe.isBlank()) continue
            val target = uniqueTarget(fs, dir, safe)
            val source = zip.source(entry).buffer()
            val sink = fs.sink(target).buffer()
            try {
                val buf = ByteArray(1024 * 1024)
                while (true) {
                    val n = source.read(buf)
                    if (n < 0) break
                    if (n > 0) sink.write(buf, 0, n)
                }
            } finally {
                runCatching { source.close() }
                runCatching { sink.close() }
            }
            created += target
            val bytes = fs.metadataOrNull(target)?.size ?: 0L
            out += ExtractedArchiveFile(path = target.toString(), name = target.name, sizeBytes = bytes)
        }
        return out
    } catch (e: Throwable) {
        created.forEach { runCatching { fs.delete(it) } }
        throw e
    }
}

/** 去掉路径分隔符与不支持字符，并保留原扩展名（长书名截断时不能把 `.epub` 截掉）。 */
private fun safeArchiveName(raw: String, ext: String): String {
    val suffix = ".$ext"
    val stem = raw.substringBeforeLast('.', raw)
        .filter { it.isLetterOrDigit() || it in "-_." }
        .ifBlank { "book" }
    return stem.take(maxOf(1, 64 - suffix.length)) + suffix
}

private fun uniqueTarget(fs: FileSystem, dir: Path, base: String): Path {
    var candidate = dir / base
    var n = 1
    while (fs.exists(candidate)) {
        val stem = base.substringBeforeLast('.', base)
        val ext = base.substringAfterLast('.', "")
        candidate = dir / "$stem-$n.$ext"
        n++
    }
    return candidate
}
