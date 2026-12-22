package orilumn.reader.desktop

/**
 * Linux 桌面的 UI 密度（平台层·桌面壳）。
 *
 * 为什么需要它：Linux 走 XWayland 时 Java AWT 的 `defaultTransform` 恒为单位矩阵，
 * Compose 的 `LocalDensity` 永远是 1.0 —— 桌面环境的缩放倍率（KDE Wayland 经
 * `Xft.dpi` 传达，200% 写 192）只被 Qt/GTK 读走，Java 读不到，于是倍率旋钮只改窗口
 * 的像素尺寸、不改字形：字号 = dp × density 这条链在 Linux 上断在 density 恒 1。
 *
 * 这里在启动时读一次环境密度（`xrdb -query` 里的 `Xft.dpi` ÷ 96），由桌面壳经
 * `CompositionLocalProvider(LocalDensity provides …)` 注入，让整窗 dp→px 走环境值，
 * 行为对齐 macOS / Windows（倍率旋钮 = 字的大小）。macOS / Windows 的 AWT 本来就会
 * 报正确 transform，沿用 ambient；GNOME Wayland 等写不出 `Xft.dpi` 的环境解析不到，
 * 也沿用 ambient（=1，维持现状）。
 *
 * 倍率改后要重开应用才生效：Xft.dpi 只在启动读一次，运行中不轮询。
 */
object DesktopUiDensity {
    private val XFT_DPI = Regex("""Xft\.dpi:\s*([0-9]+(?:\.[0-9]+)?)""")

    /** 读 X 资源库（KDE 随显示倍率同步写 `Xft.dpi`）；起不了进程或读失败返回空串。 */
    fun xrdbQuery(): String = runCatching {
        val process = ProcessBuilder("xrdb", "-query").start()
        val out = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        out
    }.getOrDefault("")

    /** 从 xrdb 输出解析 Xft.dpi 并换算成密度；没有 / 解析不出返回 null。 */
    fun densityFromXrdb(text: String): Float? =
        XFT_DPI.find(text)?.groupValues?.get(1)?.toFloatOrNull()?.let { it / 96f }

    /**
     * 最终 UI 密度：Linux 取环境密度并钳到 1..4（防畸形 Xft.dpi 把整窗放大到不可用）；
     * 非 Linux 或解析不到取 ambient。
     */
    fun resolve(ambient: Float, xrdbText: String, linux: Boolean): Float {
        if (!linux) return ambient
        val density = densityFromXrdb(xrdbText) ?: return ambient
        return density.coerceIn(1f, 4f)
    }
}
