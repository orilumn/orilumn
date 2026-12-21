package orilumn.reader.data.opds

import okio.FileSystem
import okio.Path
import orilumn.reader.io.AppRoot

/**
 * 书库条目封面落盘（数据层）：`<数据根>/opds-covers/cover_<sourceId>_<key>.img`。
 * [key] 是封面 URL 的 FNV-1a 十六进制（[coverKeyOf]），同源不同封面基本不会撞、撞了也只共一张。
 * 字节原样存，采样解码与 LRU 内存缓存由 UI 层负责。
 * [AppRoot] 未注入数据根时静默降级（load 回 null、save 回 false），不挡浏览主流程。
 */
object OpdsCoverStore {
    private const val DIR_NAME = "opds-covers"

    private fun dirFor(sourceId: Long) = AppRoot.root?.let { root -> root / DIR_NAME }

    private fun fileFor(sourceId: Long, href: String): Path? =
        dirFor(sourceId)?.let { dir -> dir / "cover_${sourceId}_${coverKeyOf(href)}.img" }

    fun load(sourceId: Long, href: String): ByteArray? = runCatching {
        val file = fileFor(sourceId, href) ?: return@runCatching null
        val fs = FileSystem.SYSTEM
        if (!fs.exists(file)) return@runCatching null
        fs.read(file) { readByteArray() }
    }.getOrNull()

    fun save(sourceId: Long, href: String, bytes: ByteArray): Boolean = runCatching {
        val file = fileFor(sourceId, href) ?: return@runCatching false
        val dir = dirFor(sourceId) ?: return@runCatching false
        val fs = FileSystem.SYSTEM
        if (!fs.exists(dir)) fs.createDirectories(dir)
        fs.write(file) { write(bytes) }
        true
    }.getOrDefault(false)

    /** 书库链接删除时调用：清掉该源全部封面（列目录按文件名前缀筛删，okio 无递归删除）。 */
    fun delete(sourceId: Long) {
        runCatching {
            val dir = dirFor(sourceId) ?: return
            val fs = FileSystem.SYSTEM
            if (!fs.exists(dir)) return
            val prefix = "cover_${sourceId}_"
            fs.list(dir).filter { it.name?.startsWith(prefix) == true }.forEach { fs.delete(it) }
        }
    }
}

// FNV-1a 64 位常量：offset basis 0xcbf29ce484222325、prime 0x100000001b3，写成有符号 Long 字面量。
private const val FNV_OFFSET_BASIS = -3750763034362895579L
private const val FNV_PRIME = 1099511628211L

/** FNV-1a 64 位哈希 → 十六进制串：跨平台确定，只当文件名键用（不承担安全语义）。 */
internal fun coverKeyOf(href: String): String {
    var hash = FNV_OFFSET_BASIS
    for (byte in href.encodeToByteArray()) {
        hash = hash xor (byte.toLong() and 0xFF)
        hash *= FNV_PRIME
    }
    return hash.toString(16)
}