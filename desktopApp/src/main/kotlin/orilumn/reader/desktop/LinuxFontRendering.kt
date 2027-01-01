package orilumn.reader.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import orilumn.reader.io.Logger

/**
 * Linux 桌面字体光栅化适配（平台层·桌面壳；非 Linux 恒空操作）。
 *
 * ## 为什么补这一层
 *
 * macOS 走 CoreText/CoreGraphics 画字，默认带轮廓平滑/膨胀，思源宋体这类 CFF（OTF）字体看起来
 * 更饱满；Linux 的 skiko 走 FreeType，而 FreeType 的 CFF 笔画暗化（stem darkening）默认关闭
 * （为兼容无 gamma 校正的渲染器），同样的字体在 Linux 上就显得偏细、偏虚。FreeType 本身支持
 * 这项能力，只要在建库前通过 `FREETYPE_PROPERTIES` 打开 `cff:no-stem-darkening=0`。
 *
 * 这只影响 CFF 轮廓光栅化时的笔画粗细（TrueType `.ttf/.ttc` 不受影响），不改字号、字重与
 * 字形度量，断行与分页零影响；也不是对级联结果的改写。
 *
 * ## 为什么是环境变量
 *
 * skiko 把 FreeType 静态编进原生库，没有暴露 `FT_Property_Set`；FreeType 只在 `FT_Init_FreeType`
 * 时读一次 `FREETYPE_PROPERTIES`，所以必须在任何 Skia / FontMgr 初始化之前设置。桌面壳已有 JNA，
 * 直接调 libc `setenv`，只影响本进程，不碰系统配置。
 */
internal object LinuxFontRendering {
    private const val FREETYPE_PROPERTIES = "FREETYPE_PROPERTIES"
    private const val CFF_STEM_DARKENING = "cff:no-stem-darkening=0"

    private interface LibC : Library {
        fun setenv(name: String, value: String, overwrite: Int): Int
    }

    /** 当前进程是否 Linux（panel 平台能力旗标也用这一口径）。 */
    internal val isLinux: Boolean =
        System.getProperty("os.name")?.contains("Linux", ignoreCase = true) == true

    /**
     * 把 CFF 笔画暗化开关并入现有 `FREETYPE_PROPERTIES`（纯函数，便于单测）。
     * 已有 `cff:no-stem-darkening=...` 时尊重显式配置（例如用户手动关掉），不覆盖。
     */
    internal fun withCffStemDarkening(existing: String?): String {
        val trimmed = existing?.trim().orEmpty()
        if (trimmed.isEmpty()) return CFF_STEM_DARKENING
        val hasCffStemDarkening = trimmed.split(Regex("\\s+")).any {
            it.startsWith("cff:no-stem-darkening=")
        }
        return if (hasCffStemDarkening) trimmed else "$trimmed $CFF_STEM_DARKENING"
    }

    /**
     * 计算启动时要写入的 `FREETYPE_PROPERTIES`：关闭或已有显式 cff 配置时返回 null（不写）。
     * 纯函数，便于单测开关分支。
     */
    internal fun resolveCffStemDarkening(enabled: Boolean, existing: String?): String? {
        if (!enabled) return null
        val merged = withCffStemDarkening(existing)
        return merged.takeIf { it != existing?.trim().orEmpty() }
    }

    /** 启动时调用一次（在 Skia / FontMgr 初始化之前）；开关默认关闭，且仅 Linux 生效。 */
    fun enableCffStemDarkening(enabled: Boolean) {
        if (!isLinux) return
        val existing = System.getenv(FREETYPE_PROPERTIES)
        val merged = resolveCffStemDarkening(enabled, existing) ?: return
        val rc = runCatching {
            Native.load("c", LibC::class.java).setenv(FREETYPE_PROPERTIES, merged, 1)
        }.getOrNull()
        if (rc == null || rc != 0) {
            Logger.w("Orilumn.Desktop", "linux cff stem darkening setenv failed rc=$rc props=$merged")
        }
    }
}
