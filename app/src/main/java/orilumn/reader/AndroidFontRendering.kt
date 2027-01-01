package orilumn.reader

import android.system.Os
import android.util.Log

/**
 * 安卓字体光栅化适配（平台层·安卓壳）。
 *
 * 与桌面 Linux 同因同解：skiko 安卓版把 FreeType 静态编进 `libskiko-android-*.so`，而 FreeType
 * 的 CFF 笔画暗化（stem darkening）默认关闭，思源宋体、Noto Serif CJK 这类 OTF/CFF 字体在安卓上
 * 就显得比 macOS 偏细偏虚。FreeType 只在 `FT_Init_FreeType` 时读一次 `FREETYPE_PROPERTIES`，所以
 * 必须在任何 Skia / FontMgr 初始化之前（[OrilumnApplication.attachBaseContext]）设置。
 *
 * 只影响 CFF 轮廓光栅化时的笔画粗细（TrueType `.ttf/.ttc` 不受影响），不改字号、字重与字形度量，
 * 断行与分页零影响；只改本进程环境，不碰系统配置。桌面 Linux 对应实现在 `LinuxFontRendering`。
 */
internal object AndroidFontRendering {
    private const val TAG = "Orilumn.Font"
    private const val FREETYPE_PROPERTIES = "FREETYPE_PROPERTIES"
    private const val CFF_STEM_DARKENING = "cff:no-stem-darkening=0"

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

    /** 启动时调用一次（在 Skia / FontMgr 初始化之前）；开关默认关闭。 */
    fun enableCffStemDarkening(enabled: Boolean) {
        val existing = runCatching { Os.getenv(FREETYPE_PROPERTIES) }.getOrNull()
        val merged = resolveCffStemDarkening(enabled, existing) ?: return
        val failure = runCatching { Os.setenv(FREETYPE_PROPERTIES, merged, true) }.exceptionOrNull()
        if (failure != null) {
            Log.w(TAG, "android cff stem darkening setenv failed props=$merged", failure)
        }
    }
}
