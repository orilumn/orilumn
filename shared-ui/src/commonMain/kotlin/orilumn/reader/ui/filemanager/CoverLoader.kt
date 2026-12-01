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

    /** 路径 → 封面图或 [NO_COVER]；按插入顺序淘汰最旧的。 */
    private val cache = LinkedHashMap<String, Any>()

    suspend fun load(path: String): ImageBitmap? {
        val hit = get(path)
        if (hit !== NOT_LOADED) return hit as ImageBitmap?
        return semaphore.withPermit {
            val again = get(path)
            if (again !== NOT_LOADED) {
                again as ImageBitmap?
            } else {
                val bitmap = runCatching {
                    readEpubCoverBytes(path)?.let { sampledImageBitmapOf(it, targetWidth) }
                }.getOrNull()
                put(path, bitmap ?: NO_COVER)
                bitmap
            }
        }
    }

    private fun get(path: String): Any = synchronized(cache) { cache[path] ?: NOT_LOADED }

    private fun put(path: String, value: Any) = synchronized(cache) {
        if (cache.size >= maxEntries) cache.remove(cache.keys.first())
        cache[path] = value
        Unit
    }

    private companion object {
        /** 「还没人读过这个路径」。 */
        val NOT_LOADED = Any()

        /** 「读过了，这本书没有可显示的封面」。 */
        val NO_COVER = Any()
    }
}
