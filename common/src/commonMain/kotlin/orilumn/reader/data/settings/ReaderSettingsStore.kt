package orilumn.reader.data.settings

import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.source
import okio.use
import orilumn.reader.io.Logger

/**
 * 启动极早期（FreeType / FontMgr 初始化之前）读取 OTF/CFF 笔画增强开关。
 * 读不到或文件损坏一律按默认值（开启）；只读一次，不等 UI 启动。
 */
fun readCffStemDarkeningSetting(settingsDir: String): Boolean =
    runCatching { ReaderSettingsStore(settingsDir).load().cffStemDarkening }
        .getOrDefault(ReaderSettings.DEFAULT.cffStemDarkening)

/**
 * Reading configuration user-set read/write: `settingsDir/reader.json`.
 *
 * Responsibilities:
 *  - [load]: read the user set; no file or parse failure → fall back to [ReaderSettings.DEFAULT] (not persisted).
 *  - [save]: persist settings as JSON (atomic write: write a temp file first, then rename).
 *  - [reset]: one-tap reset → delete the user file, after which [load] returns the default set.
 *
 * Thread safety: methods are called from IO threads; recommended to run within coroutine Dispatchers.IO.
 * Platform-agnostic via okio [FileSystem.SYSTEM] (S18: java.io.File → okio, joins commonMain).
 */
class ReaderSettingsStore(settingsDir: String) {

    private val fs = FileSystem.SYSTEM

    private val file: Path = settingsDir.toPath() / FILE_NAME
    private val tmp: Path = settingsDir.toPath() / "$FILE_NAME.tmp"

    /** Read the currently effective settings (user set; default set when absent).
     *  只保留全局项：旧档里的私有键（字号、行距、字体、边距…）读进来即抹回预设，
     *  下一次提交把文件重写成纯全局 JSON。损坏回退保留（设置 best-effort），但损坏本身记 w。 */
    fun load(): ReaderSettings = runCatching {
        val text = if (fs.exists(file)) fs.source(file).buffer().use { it.readUtf8() } else null
        if (text != null) ReaderSettings.fromJson(text).onlyGlobal() else ReaderSettings.DEFAULT
    }.onFailure { Logger.w("Orilumn.SET", "settings load corrupt, fallback DEFAULT ${it.message}") }
        .getOrDefault(ReaderSettings.DEFAULT)

    /** Persist the user set（只写全局项；私有项归 `books/{id}.json`，全局文件里不出现私有键）。 */
    fun save(settings: ReaderSettings) {
        fs.createDirectories(file.parent!!)
        // Atomic write: write the temp file first, then replace, to avoid leaving a half-written JSON on interruption
        fs.writeTextAtomic(file, settings.onlyGlobal().toGlobalJson(2))
    }

    /**
     * One-tap reset: delete the user-set file, after which [load] falls back to the default.
     */
    fun reset() {
        fs.delete(file, mustExist = false)
        fs.delete(tmp, mustExist = false)
    }

    private companion object {
        const val FILE_NAME = "reader.json"
    }
}