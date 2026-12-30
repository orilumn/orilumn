package orilumn.reader.data.settings

import kotlin.text.Charsets

/**
 * jvmLikeMain actual —— 一套实现服务 Android + 桌面（与 [orilumn.reader.data.assets.BundledAssets] 同一接缝）。
 * 资源经 classloader 从 `common/src/commonMain/resources/settings/defaults.json` 取。
 */
actual fun readBundledDefaultSettings(): String? =
    BundledDefaultSettings::class.java.classLoader
        ?.getResourceAsStream("settings/defaults.json")
        ?.bufferedReader(Charsets.UTF_8)
        ?.use { it.readText() }
