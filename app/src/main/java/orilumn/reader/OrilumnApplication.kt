package orilumn.reader

import android.app.Application
import android.content.Context
import orilumn.reader.data.settings.readCffStemDarkeningSetting
import java.io.File

/**
 * 应用进程入口（平台层·安卓壳）。
 *
 * 只做原生渲染的尽早配置：`attachBaseContext` 早于任何 Activity / Compose / Skia 字体初始化，
 * 在这里打开 FreeType CFF 笔画暗化，见 [AndroidFontRendering]。
 */
class OrilumnApplication : Application() {
    override fun attachBaseContext(base: Context) {
        // 必须在 super 与任何 Skia/FontMgr 初始化之前读取落盘设置并写入 FreeType 环境变量；
        // 开关默认开启，运行期切换需重启后生效。
        val settingsDir = File(base.filesDir, "settings").absolutePath
        AndroidFontRendering.enableCffStemDarkening(readCffStemDarkeningSetting(settingsDir))
        super.attachBaseContext(base)
    }
}
