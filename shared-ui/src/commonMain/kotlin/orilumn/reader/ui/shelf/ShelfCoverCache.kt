package orilumn.reader.ui.shelf

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.ImageBitmap

/**
 * 书架封面位图缓存（用户层）。
 *
 * Lazy 列表离屏后条目会被丢弃，没有缓存时滚回来会先显示「灰底 + 首字」占位，再等一次
 * 磁盘读取与解码。这里按最近使用顺序留存已解好的位图，并按估算内存设上限，避免大书库
 * 把整架封面都压在内存里。
 */
internal class ShelfCoverCache(
    private val maxBytes: Long = 64L * 1024 * 1024,
    private val maxEntries: Int = 96,
) {
    private val entries = mutableStateMapOf<String, ImageBitmap>()
    private val order = ArrayDeque<String>()
    private var bytes = 0L

    /** 只读命中，不改最近使用顺序；给组合初值用。 */
    fun peek(key: String): ImageBitmap? = entries[key]

    /** 命中并标记为最近使用。 */
    fun get(key: String): ImageBitmap? {
        val bitmap = entries[key] ?: return null
        order.remove(key)
        order.addLast(key)
        return bitmap
    }

    fun put(key: String, bitmap: ImageBitmap) {
        entries.put(key, bitmap)?.let { bytes -= sizeOf(it) }
        order.remove(key)
        order.addLast(key)
        bytes += sizeOf(bitmap)
        while ((bytes > maxBytes || entries.size > maxEntries) && order.isNotEmpty()) {
            val oldest = order.removeFirst()
            entries.remove(oldest)?.let { bytes -= sizeOf(it) }
        }
    }

    /** Compose 位图按 ARGB_8888 估算；只用于控制缓存上限，不需要精确到行对齐。 */
    private fun sizeOf(bitmap: ImageBitmap): Long =
        bitmap.width.toLong() * bitmap.height.toLong() * 4L
}
