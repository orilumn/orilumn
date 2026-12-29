package orilumn.reader.data.settings

/**
 * 随包发布的默认设置模板（`common/src/commonMain/resources/settings/defaults.json`）。
 *
 * 这是私有项默认值的**唯一来源**：项目自带一份真实文件，代码不生成、不内联默认值。
 * [DefaultSettingsStore] 在用户目录缺 `defaults.json` 时把这份文件拷过去作为起点；
 * 之后一切以用户目录里的文件为准（「保存为默认设置」直接改写它）。
 */
object BundledDefaultSettings {

    /** 读随包模板的 UTF-8 文本；找不到返回 `null`。 */
    fun text(): String? = readBundledDefaultSettings()
}

/** 平台实现：从 classloader 读 `settings/defaults.json`；找不到返回 `null`。 */
expect fun readBundledDefaultSettings(): String?
