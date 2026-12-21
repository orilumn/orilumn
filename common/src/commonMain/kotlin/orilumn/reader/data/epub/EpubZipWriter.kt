package orilumn.reader.data.epub

import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer

/**
 * 最小 EPUB（ZIP）重打包：逐条读取原包，命中 [replacement] 的条目换成新字节，其余原样写回。
 *
 * [additions] 可追加全新条目（书内附件之类）：写在原条目之后、按名字序，`mimetype` 仍钉第一；
 * 与原包同名的新增（归一化比较）不重复添加——同名替换是 [replacement] 的职责。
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
    ) {
        val fs = FileSystem.SYSTEM
        val out = outputPath.toPath()
        out.parent?.let { fs.createDirectories(it) }
        val names = reader.entryNames().toList()
            .sortedBy { if (it.equals(MIMETYPE, ignoreCase = true)) 0 else 1 }
        require(names.size + additions.size <= 0xFFFF) { "EPUB 条目过多：${names.size + additions.size}" }
        // 新增条目追加在原条目之后；同名（归一化比较）不添加——含 additions 内部
        // 互相同名（按排序保留第一条，审查 §7.2-2）。
        val originalNormalized = HashSet<String>(names.size)
        for (name in names) originalNormalized += reader.normalizePath(name)
        val extraNames = ArrayList<String>()
        val seenExtra = HashSet<String>()
        for (name in additions.keys.sorted()) {
            val normalized = reader.normalizePath(name)
            if (normalized in originalNormalized || !seenExtra.add(normalized)) continue
            extraNames += name
        }
        val central = ArrayList<CentralEntry>(names.size + extraNames.size)
        var offset = 0L
        fs.sink(out).buffer().use { sink ->
            for (name in names) {
                val normalized = reader.normalizePath(name)
                val bytes = replacement(normalized, name)
                    ?: reader.readBytes(name)
                    ?: throw IllegalStateException("读取 EPUB 条目失败：$name")
                require(bytes.size.toLong() <= 0xFFFFFFFFL) { "EPUB 条目过大：$name" }
                val nameBytes = name.encodeToByteArray()
                val crc = crc32(bytes)
                val localHeader = 30 + nameBytes.size
                writeLocalHeader(sink, nameBytes, crc, bytes.size)
                sink.write(bytes)
                offset += localHeader + bytes.size
                central += CentralEntry(nameBytes, crc, bytes.size, offset - localHeader - bytes.size)
            }
            for (name in extraNames) {
                val bytes = additions.getValue(name)
                require(bytes.size.toLong() <= 0xFFFFFFFFL) { "EPUB 条目过大：$name" }
                val nameBytes = name.encodeToByteArray()
                val crc = crc32(bytes)
                val localHeader = 30 + nameBytes.size
                writeLocalHeader(sink, nameBytes, crc, bytes.size)
                sink.write(bytes)
                offset += localHeader + bytes.size
                central += CentralEntry(nameBytes, crc, bytes.size, offset - localHeader - bytes.size)
            }
            val cdStart = offset
            for (e in central) {
                writeCentralHeader(sink, e)
                offset += 46 + e.name.size
            }
            writeEndOfCentralDirectory(sink, central.size, offset - cdStart, cdStart)
        }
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

    private fun writeLocalHeader(sink: okio.BufferedSink, name: ByteArray, crc: Int, size: Int) {
        sink.writeIntLe(0x04034b50)
        sink.writeShortLe(VERSION)
        sink.writeShortLe(FLAG_UTF8)
        sink.writeShortLe(0) // STORE
        sink.writeShortLe(0) // time
        sink.writeShortLe(DOS_DATE)
        sink.writeIntLe(crc)
        sink.writeIntLe(size)
        sink.writeIntLe(size)
        sink.writeShortLe(name.size)
        sink.writeShortLe(0)
        sink.write(name)
    }

    private fun writeCentralHeader(sink: okio.BufferedSink, e: CentralEntry) {
        sink.writeIntLe(0x02014b50)
        sink.writeShortLe(VERSION)
        sink.writeShortLe(VERSION)
        sink.writeShortLe(FLAG_UTF8)
        sink.writeShortLe(0)
        sink.writeShortLe(0)
        sink.writeShortLe(DOS_DATE)
        sink.writeIntLe(e.crc)
        sink.writeIntLe(e.size)
        sink.writeIntLe(e.size)
        sink.writeShortLe(e.name.size)
        sink.writeShortLe(0) // extra
        sink.writeShortLe(0) // comment
        sink.writeShortLe(0) // disk
        sink.writeShortLe(0) // internal attrs
        sink.writeIntLe(0) // external attrs
        sink.writeIntLe(e.offset.toInt())
        sink.write(e.name)
    }

    private fun writeEndOfCentralDirectory(
        sink: okio.BufferedSink,
        count: Int,
        cdSize: Long,
        cdOffset: Long,
    ) {
        sink.writeIntLe(0x06054b50)
        sink.writeShortLe(0)
        sink.writeShortLe(0)
        sink.writeShortLe(count)
        sink.writeShortLe(count)
        sink.writeIntLe(cdSize.toInt())
        sink.writeIntLe(cdOffset.toInt())
        sink.writeShortLe(0)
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
