package orilumn.reader

import android.app.Application
import android.content.Context

/**
 * 应用进程入口（平台层·安卓壳）。
 *
 * 只做原生渲染的尽早配置：`attachBaseContext` 早于任何 Activity / Compose / Skia 字体初始化，
 * 在这里打开 FreeType CFF 笔画暗化，见 [AndroidFontRendering]。
 */
class OrilumnApplication : Application() {
    override fun attachBaseContext(base: Context) {
        AndroidFontRendering.enableCffStemDarkening()
        super.attachBaseContext(base)
    }
}
