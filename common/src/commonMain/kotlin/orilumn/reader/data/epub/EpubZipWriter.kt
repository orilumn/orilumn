package orilumn.reader.data.epub

import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer

/**
 * 最小 EPUB（ZIP）重打包：逐条读取原包，命中 [replacement] 的条目换成新字节，其余原样写回。
 *
 * [additions] 可追加全新条目（书内附件之类）：写在原条目之后、按名字序，`mimetype` 仍钉第一；
 * 与原包同名的新增（归一化比较）不重复添加——同名替换是 [replacement] 的职责。
 * 追加表按需求值（[writeStreaming] 在写完原条目后才算附件，下载时首包不必等它）。
 *
 * 为什么不用 JVM 的 `ZipOutputStream`：导出要在 common 共享层完成，Android 与桌面共用；
 * 这里按 ZIP 规范手写 STORE（不压缩）条目，避免引入平台差异代码。EPUB 的 `mimetype`
 * 必须是包内第一项且不压缩——排序时单独钉在首位。
 *
 * 属于数据层：只认 [EpubResourceReader] 与字节数组，不解析正文。
 */
object EpubZipWriter {

    fun write(
        reader: EpubResourceReader,
        outputPath: String,
        replacement: (normalizedName: String, realName: String) -> ByteArray? = { _, _ -> null },
        additions: Map<String, ByteArray> = emptyMap(),
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ) {
        val fs = FileSystem.SYSTEM
        val out = outputPath.toPath()
        out.parent?.let { fs.createDirectories(it) }
        fs.sink(out).buffer().use { sink ->
            writeChunks(reader, { sink.write(it) }, replacement, { additions }, onProgress)
        }
    }

    /**
     * 流式写出：每写好一段就交给 [emit]（本地头与条目的字节，可能先于耗时的附件计算到达）。
     * [additions] 在全部原条目写完之后才调用，调用方可以据此延后导出附件的生成。
     */
    fun writeStreaming(
        reader: EpubResourceReader,
        emit: (ByteArray) -> Unit,
        replacement: (normalizedName: String, realName: String) -> ByteArray? = { _, _ -> null },
        additions: () -> Map<String, ByteArray>,
    ) {
        writeChunks(reader, emit, replacement, additions, null)
    }

    private fun writeChunks(
        reader: EpubResourceReader,
        emit: (ByteArray) -> Unit,
        replacement: (normalizedName: String, realName: String) -> ByteArray?,
        additions: () -> Map<String, ByteArray>,
        onProgress: ((done: Int, total: Int) -> Unit)?,
    ) {
        val names = reader.entryNames().toList()
            .sortedBy { if (it.equals(MIMETYPE, ignoreCase = true)) 0 else 1 }
        val originalNormalized = HashSet<String>(names.size)
        for (name in names) originalNormalized += reader.normalizePath(name)
        val central = ArrayList<CentralEntry>(names.size + 1)
        var offset = 0L
        fun emitEntry(nameBytes: ByteArray, bytes: ByteArray) {
            require(bytes.size.toLong() <= 0xFFFFFFFFL) { "EPUB 条目过大" }
            val crc = crc32(bytes)
            val localHeader = localHeader(nameBytes, crc, bytes.size)
            emit(localHeader)
            emit(bytes)
            val start = offset
            offset += localHeader.size + bytes.size
            central += CentralEntry(nameBytes, crc, bytes.size, start)
        }
        for ((index, name) in names.withIndex()) {
            val normalized = reader.normalizePath(name)
            val bytes = replacement(normalized, name)
                ?: reader.readBytes(name)
                ?: throw IllegalStateException("读取 EPUB 条目失败：$name")
            emitEntry(name.encodeToByteArray(), bytes)
            onProgress?.invoke(index + 1, names.size)
        }
        val extraMap = additions()
        require(names.size + extraMap.size <= 0xFFFF) { "EPUB 条目过多：${names.size + extraMap.size}" }
        // 新增条目追加在原条目之后；同名（归一化比较）不添加——含 additions 内部
        // 互相同名（按排序保留第一条，审查 §7.2-2）。
        val extraNames = ArrayList<String>()
        val seenExtra = HashSet<String>()
        for (name in extraMap.keys.sorted()) {
            val normalized = reader.normalizePath(name)
            if (normalized in originalNormalized || !seenExtra.add(normalized)) continue
            extraNames += name
        }
        val extraTotal = names.size + extraNames.size
        for ((index, name) in extraNames.withIndex()) {
            val bytes = extraMap.getValue(name)
            emitEntry(name.encodeToByteArray(), bytes)
            onProgress?.invoke(names.size + index + 1, extraTotal)
        }
        val cdStart = offset
        for (e in central) {
            val header = centralHeader(e)
            emit(header)
            offset += header.size
        }
        emit(endOfCentralDirectory(central.size, offset - cdStart, cdStart))
    }

    private const val MIMETYPE = "mimetype"
    private const val FLAG_UTF8 = 0x0800
    private const val VERSION = 20
    private const val DOS_DATE = 0x0021 // 1980-01-01

    private class CentralEntry(
        val name: ByteArray,
        val crc: Int,
        val size: Int,
        val offset: Long,
    )

    private fun localHeader(name: ByteArray, crc: Int, size: Int): ByteArray {
        val b = Buffer()
        b.writeIntLe(0x04034b50)
        b.writeShortLe(VERSION)
        b.writeShortLe(FLAG_UTF8)
        b.writeShortLe(0) // STORE
        b.writeShortLe(0) // time
        b.writeShortLe(DOS_DATE)
        b.writeIntLe(crc)
        b.writeIntLe(size)
        b.writeIntLe(size)
        b.writeShortLe(name.size)
        b.writeShortLe(0)
        b.write(name)
        return b.readByteArray()
    }

    private fun centralHeader(e: CentralEntry): ByteArray {
        val b = Buffer()
        b.writeIntLe(0x02014b50)
        b.writeShortLe(VERSION)
        b.writeShortLe(VERSION)
        b.writeShortLe(FLAG_UTF8)
        b.writeShortLe(0)
        b.writeShortLe(0)
        b.writeShortLe(DOS_DATE)
        b.writeIntLe(e.crc)
        b.writeIntLe(e.size)
        b.writeIntLe(e.size)
        b.writeShortLe(e.name.size)
        b.writeShortLe(0) // extra
        b.writeShortLe(0) // comment
        b.writeShortLe(0) // disk
        b.writeShortLe(0) // internal attrs
        b.writeIntLe(0) // external attrs
        b.writeIntLe(e.offset.toInt())
        b.write(e.name)
        return b.readByteArray()
    }

    private fun endOfCentralDirectory(count: Int, cdSize: Long, cdOffset: Long): ByteArray {
        val b = Buffer()
        b.writeIntLe(0x06054b50)
        b.writeShortLe(0)
        b.writeShortLe(0)
        b.writeShortLe(count)
        b.writeShortLe(count)
        b.writeIntLe(cdSize.toInt())
        b.writeIntLe(cdOffset.toInt())
        b.writeShortLe(0)
        return b.readByteArray()
    }

    private val crcTable: IntArray by lazy {
        IntArray(256) { n ->
            var c = n
            repeat(8) {
                c = if (c and 1 != 0) 0xEDB88320.toInt() xor (c ushr 1) else c ushr 1
            }
            c
        }
    }

    private fun crc32(bytes: ByteArray): Int {
        var crc = -1
        for (b in bytes) {
            crc = crcTable[(crc xor b.toInt()) and 0xFF] xor (crc ushr 8)
        }
        return crc.inv()
    }
}
