package orilumn.reader.ui.filemanager

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import orilumn.reader.data.epub.readEpubCoverBytes
import orilumn.reader.ui.sampledImageBitmapOf

/**
 * 文件管理器的封面加载器（图标模式用）。
 *
 * 三条约束缺一不可：
 * 1. **缩略图**：只按格子宽度采样解码，不把封面原图（常见 2000×3000）整张解到内存；
 * 2. **限流**：一屏几十本书同时进来，最多两张在解，别把 IO 和解码线程占满（否则整页卡住）；
 * 3. **失败也记账**：解不开 / 书里没封面同样缓存下来，滚动或重组时不再反复重试。
 *
 * 线程安全：网格会从多个协程同时请求，内部状态一律加锁。
 */
class CoverLoader(
    private val targetWidth: Int = 360,
    private val maxEntries: Int = 64,
    permits: Int = 2,
) {
    private val semaphore = Semaphore(permits)

    /**
     * 路径 → 结果槽；**不在表里**才表示「还没读过」。
     *
     * 不能用哨兵对象混在同一个 `Any` 表里：槽里存的本来就是图或「无封面」，
     * 之前把两者都塞成 `Any` 再强转 `ImageBitmap`，读到「无封面」那条就会
     * ClassCastException（字体文件没有封面，第二次请求必崩）。bitmap 为 null 即无封面。
     */
    private val cache = LinkedHashMap<String, Slot>()

    suspend fun load(path: String): ImageBitmap? {
        get(path)?.let { return it.bitmap }
        return semaphore.withPermit {
            // 等锁期间别的协程可能已经读完同一路径：再查一次，别再解一遍。
            get(path)?.let { return@withPermit it.bitmap }
            val bitmap = runCatching {
                readEpubCoverBytes(path)?.let { sampledImageBitmapOf(it, targetWidth) }
            }.getOrNull()
            put(path, Slot(bitmap))
            bitmap
        }
    }

    private fun get(path: String): Slot? = synchronized(cache) { cache[path] }

    private fun put(path: String, slot: Slot) = synchronized(cache) {
        if (cache.size >= maxEntries) cache.remove(cache.keys.first())
        cache[path] = slot
        Unit
    }

    /** bitmap 为 null 表示「读过了，这个路径没有可显示的封面」。 */
    private class Slot(val bitmap: ImageBitmap?)
}
