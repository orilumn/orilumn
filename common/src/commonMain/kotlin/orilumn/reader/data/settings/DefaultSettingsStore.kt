package orilumn.reader.data.settings

import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.source
import okio.use

/**
 * 默认设置模板存储：`settings/defaults.json`，结构复用稀疏覆盖层 [BookSettings]。
 *
 * 模板是**私有项默认值的唯一来源**：生效链为 全局（`reader.json`）→ 模板 → 本书覆盖。
 * 本书某私有项为 `null`（没单独配）时取模板值。
 *
 * **随包播种**：项目自带一份真实模板（[BundledDefaultSettings]，`resources/settings/defaults.json`）。
 * 用户目录缺 `defaults.json` 时（首次启动）把随包那份原子拷过来作为起点；之后一切以用户目录
 * 里的文件为准（「保存为默认设置」直接改写它）。代码不生成、不内联默认值。
 *
 * 模板只含私有项（与 [BookSettings] 同口径），全局项（亮度、阅读主题、笔记族…）永不写入。
 * 空模板即删除文件（与 [BookSettingsStore] 同规则）；删除后下次 [load] 会重新从随包模板播种
 * （= 恢复出厂默认）。损坏文件按 [BookSettings.EMPTY] 读且**不覆盖**用户文件。
 */
class DefaultSettingsStore(settingsDir: String) {

    private val fs = FileSystem.SYSTEM
    private val file = settingsDir.toPath() / FILE_NAME

    /** 读模板；缺文件 → 从随包模板播种（原子拷）；损坏 → [BookSettings.EMPTY]（不覆盖）。 */
    fun load(): BookSettings = runCatching {
        if (!fs.exists(file)) seedFromBundle() else upgradeLegacyFactoryTemplate()
        val text = if (fs.exists(file)) fs.source(file).buffer().use { it.readUtf8() } else null
        if (text != null) BookSettings.fromJson(text) else BookSettings.EMPTY
    }.getOrDefault(BookSettings.EMPTY)

    /** 保存模板（原子写）；空层即删文件。 */
    fun save(template: BookSettings) {
        if (template.isEmpty) {
            reset()
            return
        }
        fs.createDirectories(file.parent!!)
        fs.writeTextAtomic(file, template.toJson(2))
    }

    /** 删除模板；下次 [load] 重新从随包模板播种（= 恢复出厂默认）。 */
    fun reset() {
        fs.delete(file, mustExist = false)
        fs.delete(file.withSuffix(".tmp"), mustExist = false)
    }

    /** 把随包模板原子拷到用户目录；随包资源缺失（坏包）则什么都不做。 */
    private fun seedFromBundle() {
        val bundled = readBundledDefaultSettings() ?: return
        fs.createDirectories(file.parent!!)
        fs.writeTextAtomic(file, bundled)
    }

    /**
     * 旧版随包模板曾显式写出 `pageAnimationMode: "slide"`；现行随包模板不再写这一项，
     * 让各平台按自己的预设生效（桌面无动画 / 安卓滑动）。老用户目录里的模板若仍是
     * **原封不动的旧出厂模板**，同样换成现行随包模板；读者自己保存过的模板（哪怕也选了
     * 滑动，但还有别的自定义项）一概不动。
     */
    private fun upgradeLegacyFactoryTemplate() {
        val text = fs.source(file).buffer().use { it.readUtf8() }
        if (BookSettings.fromJson(text) != LEGACY_FACTORY_TEMPLATE) return
        val bundled = readBundledDefaultSettings() ?: return
        fs.writeTextAtomic(file, bundled)
    }

    private companion object {
        const val FILE_NAME = "defaults.json"

        /** 旧版随包 `defaults.json` 的完整解析结果（用于只迁移未改动过的出厂模板）。 */
        val LEGACY_FACTORY_TEMPLATE = BookSettings(
            layoutTheme = "original",
            fontSize = 18,
            fontScale = 51.39,
            paragraphGap = 100.0,
            cjkLatinSpacing = 25.0,
            marginTop = 100,
            marginBottom = 60,
            marginLeft = 50,
            marginRight = 50,
            fontBody = "",
            fontTitle = "",
            useUserScripts = false,
            pageAnimationMode = "slide",
            coverStretch = true,
            reviewMode = false,
        )
    }
}
