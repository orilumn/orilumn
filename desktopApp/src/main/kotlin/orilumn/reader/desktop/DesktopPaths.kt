package orilumn.reader.desktop

import orilumn.reader.io.AppRoot
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.io.File

/**
 * S32 桌面数据根：`~/.orilumn/`（XDG 前可先用家目录；Linux/macOS 通用，Windows 由
 * user.home 同理落盘）。
 *
 * 布局（与 Android `filesDir` 语义对齐，见 S31 `MainActivity`）：
 * - `books/`：私有的 EPUB 副本（导入即拷贝，不依赖外部文件存活）；
 * - `covers/`：封面原图（原字节，阅读封面用；不缩放）；
 * - `covers/thumbs/`：书架缩略图（按设备最大封面尺寸缩好、高质量 JPEG，原图不动）；
 * - `progress/`：每书阅读定位 `{id}.json`；
 * - `settings/`：`ReaderSettingsStore` 全局阅读设置；
 * - `cache/`：EPUB 解析临时文件。
 * - `fonts/`：F4b 用户字体私有副本（首版只读：隐藏可用，导入后续加法）；
 * - `instance.lock`：桌面单实例锁与本地转发端口（见 `DesktopOpenPaths.kt`）。
 *
 * 改名迁移：包名 orilum→orilumn 时数据根由 `~/.orilum/` 换到 `~/.orilumn/`；
 * [ensure] 首次发现旧目录且新目录不存在时整体搬过去，老书库/进度/设置不断档。
 */
object DesktopPaths {
    val root: File = File(System.getProperty("user.home"), ".orilumn")
    val booksDir: File = File(root, "books")
    val coversDir: File = File(root, "covers")
    val coverThumbsDir: File = File(coversDir, "thumbs")
    val progressDir: File = File(root, "progress")
    val settingsDir: File = File(root, "settings")
    val cacheDir: File = File(root, "cache")
    val fontsDir: File = File(root, "fonts")

    val okioRoot: Path get() = root.absolutePath.toPath()

    fun ensure() {
        migrateLegacyRoot()
        for (d in listOf(root, booksDir, coversDir, coverThumbsDir, progressDir, settingsDir, cacheDir, fontsDir)) {
            d.mkdirs()
        }
        // S30 横切注入：common Logger/AppRoot 的数据根（只首次生效）。
        AppRoot.init(okioRoot, FileSystem.SYSTEM)
    }

    /** 原图 → `covers/thumbs/<同名>.jpg`；路径为空或无上级目录时返回 null。 */
    fun coverThumb(coverRef: String?): File? {
        if (coverRef.isNullOrBlank()) return null
        val original = File(coverRef)
        val name = original.nameWithoutExtension
        val parent = original.parentFile ?: return null
        if (name.isBlank()) return null
        return File(File(parent, "thumbs"), "$name.jpg")
    }

    /** 改名一次性迁移：`~/.orilum/` → `~/.orilumn/`（新目录已存在则不动）。 */
    private fun migrateLegacyRoot() {
        if (root.exists()) return
        val legacy = File(System.getProperty("user.home"), ".orilum")
        if (legacy.exists()) runCatching { legacy.renameTo(root) }
    }
}
