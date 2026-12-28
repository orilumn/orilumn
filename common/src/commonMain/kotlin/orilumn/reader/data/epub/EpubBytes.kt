package orilumn.reader.data.epub

import okio.FileSystem
import okio.Path.Companion.toPath
import orilumn.reader.io.Logger
import orilumn.reader.time.platformNowMs
import kotlin.random.Random

/**
 * Q1-8 收敛：EPUB 字节的 tmp-parse 模板单源。
 *
 * [ZipEpubResourceReader] 是文件路径制的（okio KMP zip），字节需先落临时文件再读；
 * 平板 `BookImporter.scanBytes/importBytes` 与桌面 `DesktopShelfHost.parseInTmp/readInTmp`
 * 是同一模板（写 tmp→解析门控→删 tmp），收敛至此。调用方只给平台缓存目录与字节，
 * IO 调度（withContext）与落库仍归调用方。
 */
/** 解析字节为书目（门控：无可读正文章节回 null；异常回 null，tmp 必删）。
 *  脏包/加密/截断（预期）与解析器内部 bug（应 fail-fast）在 catch 处只以异常类区分落盘，
 *  不改变回 null 语义——"书打不开"不再靠猜。 */
fun parseEpubBytes(bytes: ByteArray, tmpDirPath: String): EpubBook? {
    val fs = FileSystem.SYSTEM
    val tmp = tmpDirPath.toPath() / tmpFileName("scan")
    return try {
        fs.createDirectories(tmpDirPath.toPath())
        fs.write(tmp) { write(bytes) }
        ZipEpubResourceReader(tmp.toString()).use { EpubParser().parse(it) }.takeUnless { it.isEmpty }
    } catch (e: Exception) {
        Logger.w("Orilumn.EPUB", "parseEpubBytes FAIL ${e::class.simpleName} ${e.message}")
        null
    } finally {
        runCatching { fs.delete(tmp) }
    }
}

/** 从字节读取导入指纹（只读 OPF 元数据；异常回 null，tmp 必删）。 */
fun readEpubFingerprintBytes(bytes: ByteArray, tmpDirPath: String): EpubFingerprint? {
    val fs = FileSystem.SYSTEM
    val tmp = tmpDirPath.toPath() / tmpFileName("fp")
    return try {
        fs.createDirectories(tmpDirPath.toPath())
        fs.write(tmp) { write(bytes) }
        readEpubFingerprint(tmp.toString())
    } catch (e: Exception) {
        Logger.w("Orilumn.EPUB", "readEpubFingerprintBytes FAIL ${e::class.simpleName} ${e.message}")
        null
    } finally {
        runCatching { fs.delete(tmp) }
    }
}

/** 从字节中直读 zip 内某条目（封面等；异常回 null，tmp 必删）。 */
fun readEpubEntry(bytes: ByteArray, tmpDirPath: String, href: String): ByteArray? {
    val fs = FileSystem.SYSTEM
    val tmp = tmpDirPath.toPath() / tmpFileName("entry")
    return try {
        fs.createDirectories(tmpDirPath.toPath())
        fs.write(tmp) { write(bytes) }
        ZipEpubResourceReader(tmp.toString()).use { it.readBytes(href) }
    } catch (e: Exception) {
        Logger.w("Orilumn.EPUB", "readEpubEntry FAIL $href ${e::class.simpleName} ${e.message}")
        null
    } finally {
        runCatching { fs.delete(tmp) }
    }
}

/** 临时文件名：毫秒时间戳会撞车（同一毫秒的两次解析各自把对方的文件删掉），必须再带随机后缀。 */
private fun tmpFileName(prefix: String): String =
    "${prefix}_${platformNowMs()}_${Random.nextLong().toULong().toString(16)}.epub"
