package orilumn.reader.net

import okio.BufferedSink
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer

/**
 * 批量下载用的最小 ZIP 写入器（STORE，不压缩）。
 *
 * 与 EPUB 导出一样在 common 层手写 ZIP，避免为 Android/桌面各引一套平台压缩实现。
 * 文件按块读写，不把整本书读进内存；每个文件读两遍：第一遍算 CRC 与体积，第二遍写数据。
 * 属于网络层：只接收已成对的文件名与磁盘路径。
 */
internal object StoredZipWriter {
    class Entry(val name: String, val path: String)

    fun write(entries: List<Entry>, output: Path) {
        require(entries.size <= 0xFFFF) { "ZIP 条目过多：${entries.size}" }
        val fs = FileSystem.SYSTEM
        output.parent?.let { fs.createDirectories(it) }
        val central = ArrayList<CentralEntry>(entries.size)
        var offset = 0L
        fs.sink(output).buffer().use { sink ->
            for (entry in entries) {
                val path = entry.path.toPath()
                val nameBytes = entry.name.encodeToByteArray()
                val checked = crcAndSize(path)
                require(checked.size <= 0xFFFFFFFFL) { "ZIP 条目过大：${entry.name}" }
                writeLocalHeader(sink, nameBytes, checked.crc, checked.size)
                copyFile(fs, path, sink, checked.size)
                central += CentralEntry(nameBytes, checked.crc, checked.size, offset)
                offset += 30L + nameBytes.size + checked.size
                require(offset <= 0xFFFFFFFFL) { "ZIP 超过 4GB：${entry.name}" }
            }
            val cdStart = offset
            for (e in central) {
                writeCentralHeader(sink, e)
                offset += 46L + e.name.size
            }
            writeEndOfCentralDirectory(sink, central.size, offset - cdStart, cdStart)
        }
    }

    private data class CrcSize(val crc: Int, val size: Long)

    private class CentralEntry(
        val name: ByteArray,
        val crc: Int,
        val size: Long,
        val offset: Long,
    )

    private fun crcAndSize(path: Path): CrcSize {
        var crc = -1
        var size = 0L
        FileSystem.SYSTEM.source(path).buffer().use { source ->
            val buf = ByteArray(BUF)
            while (true) {
                val n = source.read(buf)
                if (n < 0) break
                size += n
                for (i in 0 until n) {
                    crc = crcTable[(crc xor buf[i].toInt()) and 0xFF] xor (crc ushr 8)
                }
            }
        }
        return CrcSize(crc.inv(), size)
    }

    private fun copyFile(fs: FileSystem, path: Path, sink: BufferedSink, size: Long) {
        fs.source(path).buffer().use { source ->
            val buf = ByteArray(BUF)
            var remaining = size
            while (remaining > 0) {
                val n = source.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) throw IllegalStateException("读取文件失败：$path")
                sink.write(buf, 0, n)
                remaining -= n
            }
        }
    }

    private const val FLAG_UTF8 = 0x0800
    private const val VERSION = 20
    private const val DOS_DATE = 0x0021 // 1980-01-01
    private const val BUF = 1 shl 20

    private fun writeLocalHeader(sink: BufferedSink, name: ByteArray, crc: Int, size: Long) {
        sink.writeIntLe(0x04034b50)
        sink.writeShortLe(VERSION)
        sink.writeShortLe(FLAG_UTF8)
        sink.writeShortLe(0) // STORE
        sink.writeShortLe(0) // time
        sink.writeShortLe(DOS_DATE)
        sink.writeIntLe(crc)
        sink.writeIntLe(size.toInt())
        sink.writeIntLe(size.toInt())
        sink.writeShortLe(name.size)
        sink.writeShortLe(0)
        sink.write(name)
    }

    private fun writeCentralHeader(sink: BufferedSink, e: CentralEntry) {
        sink.writeIntLe(0x02014b50)
        sink.writeShortLe(VERSION)
        sink.writeShortLe(VERSION)
        sink.writeShortLe(FLAG_UTF8)
        sink.writeShortLe(0)
        sink.writeShortLe(0)
        sink.writeShortLe(DOS_DATE)
        sink.writeIntLe(e.crc)
        sink.writeIntLe(e.size.toInt())
        sink.writeIntLe(e.size.toInt())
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
        sink: BufferedSink,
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
}
