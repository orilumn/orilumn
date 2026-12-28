package orilumn.reader

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import orilumn.reader.data.book.BookImporter
import orilumn.reader.data.font.FontRepository
import orilumn.reader.data.settings.ReaderSettingsStore
import orilumn.reader.host.androidShelfCoverThumbMaxSidePx
import orilumn.reader.host.AndroidDb
import orilumn.reader.host.AndroidFileManagerHost
import orilumn.reader.host.AndroidFontScan
import orilumn.reader.host.FileAccessRequester
import orilumn.reader.host.AndroidShelfHost
import orilumn.reader.host.AndroidShelfRepository
import orilumn.reader.host.NetworkServiceController
import orilumn.reader.io.AppRoot
import orilumn.reader.io.Logger
import orilumn.reader.ui.App
import orilumn.reader.ui.applyBarIconTone
import orilumn.reader.ui.reader.EXTRA_BOOK_ID
import orilumn.reader.ui.reader.EXTRA_BOOK_PATH
import orilumn.reader.ui.reader.ReaderActivity
import orilumn.reader.ui.shelf.decodeTagFilter
import orilumn.reader.ui.shelf.encodeTagFilter
import orilumn.reader.ui.shelf.ShelfScreenClass
import orilumn.reader.ui.shelf.ShelfSort
import orilumn.reader.ui.shelf.ShelfView
import orilumn.reader.ui.theme.ColorThemeMode
import orilumn.reader.ui.theme.OrilumnAppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okio.FileSystem
import okio.Path.Companion.toPath
import java.io.File

/**
 * S31 薄壳：书架 Activity 只做三件事——
 * 1. 真系统级：edge-to-edge + 系统栏图标 + [AppRoot] 路径注入（S30 横切 seam，桌面由 jvmTest 覆盖）；
 * 2. `setContent { App(...) }` 挂载 shared-ui 书架（列表/封面/删除/排序/导入/mpfilepicker/Snackbar 全在通用层）；
 * 3. 壳导航：`onOpenBook` 起 [ReaderActivity]（阅读面 engine/卷曲仍是 Android 专属实现，留壳）。
 *
 * 已移除的内在实现（随 S27–S29 平移进 shared-ui，S31 删除，不再双份维护）：
 * - 书架 Compose（ShelfScreen/ToolItem/CoverThumb/BookCoverGridItem/CoverListRow 全量 ~600 行）；
 * - SAF `OpenMultipleDocuments` launcher + 逐本导入/覆盖聚合（`ShelfImporter` + FileKit 替代）；
 * - `Toast` 反馈（CMP `Snackbar` 替代）；
 * - 排序/视图 SharedPreferences 读写保留在壳内（轻量 prefs，非 UI 逻辑）。
 *
 * 保留项说明（S31-cleanup 已收敛）：
 * - 日志统一走 common `Logger`：`util/FileLogger` 已删除，阅读面/engine/字体池均经 common
 *   `Logger` 落盘 `<filesDir>/logs/`（直启阅读页时 `ReaderActivity` 补 `AppRoot.init` 兜底）；
 * - `WRITE_SETTINGS`/亮度物理背光、`curl` 卷曲、SAF 字体导入均在
 *   `ReaderActivity` 壳内（目标结构「留 androidApp」项），本书架壳不碰。
 */
class MainActivity : ComponentActivity() {

    private val repository by lazy { AndroidDb.repository(this) }
    private val importer by lazy {
        BookImporter(this, repository) { androidShelfCoverThumbMaxSidePx(this) }
    }
    private val fontRepository by lazy { FontRepository(this, AndroidDb.library(this)) }

    /** Reading config; autoContinue decides whether to auto-enter the last read book on shelf launch. */
    private val settingsStore by lazy { ReaderSettingsStore(File(filesDir, "settings").absolutePath) }

    /** Records the primary key of the last opened book for cold-start "open and continue reading" navigation. */
    private val prefs by lazy { getSharedPreferences("reader_prefs", MODE_PRIVATE) }

    /** 常驻网络服务：开关、端口、随应用启动都由它持有，前台服务负责真正跑服务器。 */
    private val networkService by lazy { NetworkServiceController.get(this) }
    private lateinit var notificationPermissionRequester: ActivityResultLauncher<String>

    /** 文件管理器入口的存储权限申请（必须在 onCreate 内、STARTED 之前注册）。 */
    private lateinit var fileAccessRequester: FileAccessRequester

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // S30 横切注入：common Logger/AppRoot 的数据根（只首次生效；桌面壳/测试注入各自临时目录）。
        AppRoot.init(filesDir.absolutePath.toPath(), FileSystem.SYSTEM)
        orilumn.reader.engine.CrashLog.install(filesDir)
        Logger.i(TAG, "shelf onCreate")
        // S33/S34a/S34b：首启把 Room 书目/进度/字体导入 SQLDelight（后台；书架流来自新库，导入完成即推送）。
        lifecycleScope.launch(Dispatchers.IO) {
            AndroidDb.importBooksFromRoomIfNeeded(this@MainActivity)
            // 覆盖导入换下来的旧书文件留到下次启动清理，避免删掉仍在被阅读页读取的路径。
            runCatching {
                importer.removeOrphanBookFiles(repository.allBooks().map { it.filePath })
            }
            AndroidDb.importProgressFromRoomIfNeeded(this@MainActivity)
            AndroidDb.importFontsFromRoomIfNeeded(this@MainActivity)
            // 迁移 22→v23 配套：存量批注回填 uuid（幂等）。
            AndroidDb.backfillAnnotationUuidsIfNeeded(this@MainActivity)
            // 孤儿字体文件自愈（有字节无记录）：书架字体管理页直接受益。
            runCatching {
                FontRepository(this@MainActivity, AndroidDb.library(this@MainActivity)).reconcileOrphanFiles()
            }
            // P1 字体发现·层次二（方案 §2.2）：app 启动一次性系统字体指纹检测（廉价族名枚举）。
            // 指纹变才进共享池 45 档扫；不变什么都不做。进程级单例，与 ReaderActivity 同源。
            runCatching { AndroidFontScan.scanner(this@MainActivity).detectOnStart() }
            // 存量书缩略图后台补齐：自动续读会直接进阅读页、不经过书架，不能只靠书架触发。
            runCatching {
                importer.backfillCoverThumbnails(repository.allBooks().map { it.coverPath })
            }
        }

        if (savedInstanceState == null) maybeContinueLastBook()

        enableEdgeToEdge()
        WindowInsetsControllerCompat(window, window.decorView).applyBarIconTone(true)

        val shelfRepository = AndroidShelfRepository(repository)
        val shelfHost = AndroidShelfHost(this, repository, importer)
        fileAccessRequester = FileAccessRequester(this)
        notificationPermissionRequester = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
        networkService.requestNotificationPermission = {
            notificationPermissionRequester.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val fileManagerHost = AndroidFileManagerHost(this, repository, importer, fontRepository, prefs) { onResult ->
            fileAccessRequester.request(onResult)
        }
        val initialSort = runCatching {
            ShelfSort.valueOf(loadPref(prefs, KEY_SORT_NAME, ShelfSort.Added.name))
        }.getOrDefault(ShelfSort.Added)
        val initialView = runCatching {
            ShelfView.valueOf(loadPref(prefs, KEY_SHELF_VIEW, ShelfView.Grid.name))
        }.getOrDefault(ShelfView.Grid)
        val initialTagFilterIds = decodeTagFilter(prefs.getString(KEY_SHELF_TAG_FILTER, null))
        // 设备类别取「最小屏宽」，横竖屏切换不跳档；桌面窗口缩放的问题只在桌面壳，这里不涉及。
        val shelfScreenClass = if (resources.configuration.smallestScreenWidthDp >= 600) {
            ShelfScreenClass.Tablet
        } else {
            ShelfScreenClass.Phone
        }
        val initialShelfCoverSize = settingsStore.load().shelfCoverSize
        val initialRemoteCoverSize = settingsStore.load().remoteCoverSize
        val initialExportNotes = settingsStore.load().exportNotes
        val initialExportBookSettings = settingsStore.load().exportBookSettings
        val initialExportBookmarks = settingsStore.load().exportBookmarks
        val initialExportRevisions = settingsStore.load().exportRevisions
        val initialExportRevisionsIntoText = settingsStore.load().exportRevisionsIntoText

        setContent {
            var colorTheme by remember { mutableStateOf(ColorThemeMode.fromName(settingsStore.load().colorTheme)) }
            val systemDark = isSystemInDarkTheme()
            LaunchedEffect(colorTheme, systemDark) {
                val dark = colorTheme.resolved(systemDark)
                WindowInsetsControllerCompat(window, window.decorView).applyBarIconTone(!dark)
            }
            OrilumnAppTheme(colorTheme) {
                App(
                    shelfRepository = shelfRepository,
                    shelfHost = shelfHost,
                    initialSort = initialSort,
                    initialView = initialView,
                    onPersistSort = { prefs.edit().putString(KEY_SORT_NAME, it.name).apply() },
                    onPersistView = { prefs.edit().putString(KEY_SHELF_VIEW, it.name).apply() },
                    initialTagFilterIds = initialTagFilterIds,
                    onPersistTagFilterIds = { ids ->
                        prefs.edit().putString(KEY_SHELF_TAG_FILTER, encodeTagFilter(ids)).apply()
                    },
                    onOpenBook = { openReader(it.id, it.filePath) },
                    colorTheme = colorTheme,
                    onColorThemeChange = { mode ->
                        colorTheme = mode
                        settingsStore.save(settingsStore.load().copy(colorTheme = mode.settingName))
                    },
                    screenClass = shelfScreenClass,
                    shelfCoverSize = initialShelfCoverSize,
                    onShelfCoverSizeChange = { size ->
                        settingsStore.save(settingsStore.load().copy(shelfCoverSize = size))
                    },
                    remoteCoverSize = initialRemoteCoverSize,
                    onRemoteCoverSizeChange = { size ->
                        settingsStore.save(settingsStore.load().copy(remoteCoverSize = size))
                    },
                    exportNotes = initialExportNotes,
                    onExportNotesChange = { enabled ->
                        settingsStore.save(settingsStore.load().copy(exportNotes = enabled))
                    },
                    exportBookSettings = initialExportBookSettings,
                    onExportBookSettingsChange = { enabled ->
                        settingsStore.save(settingsStore.load().copy(exportBookSettings = enabled))
                    },
                    exportBookmarks = initialExportBookmarks,
                    onExportBookmarksChange = { enabled ->
                        settingsStore.save(settingsStore.load().copy(exportBookmarks = enabled))
                    },
                    exportRevisions = initialExportRevisions,
                    onExportRevisionsChange = { enabled ->
                        settingsStore.save(settingsStore.load().copy(exportRevisions = enabled))
                    },
                    exportRevisionsIntoText = initialExportRevisionsIntoText,
                    onExportRevisionsIntoTextChange = { enabled ->
                        settingsStore.save(settingsStore.load().copy(exportRevisionsIntoText = enabled))
                    },
                    fileManagerHost = fileManagerHost,
                    networkServiceHost = networkService,
                )
            }
        }
        // “随应用启动”开着就按上次的端口自动开服；冷启动阶段已在应用前台，允许起前台服务。
        networkService.autoStartIfNeeded()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (::fileAccessRequester.isInitialized) fileAccessRequester.onActivityResult(requestCode)
    }

    private fun openReader(bookId: Long, filePath: String) {
        // 最近阅读时间由阅读页真正打开时写入，书架点按阶段不写，避免排序提前变动。
        prefs.edit().putLong(KEY_LAST_BOOK_ID, bookId).apply()
        val i = Intent(this, ReaderActivity::class.java)
            .putExtra(EXTRA_BOOK_PATH, filePath)
            .putExtra(EXTRA_BOOK_ID, bookId)
        startActivity(i)
    }

    /** "Open and continue reading": when enabled and a last-read book is recorded → auto-enter its reader on app start. */
    private fun maybeContinueLastBook() {
        if (!settingsStore.load().autoContinue) return
        val lastId = prefs.getLong(KEY_LAST_BOOK_ID, -1L)
        if (lastId <= 0) return
        lifecycleScope.launch {
            val book = repository.getBook(lastId)
            if (book != null) {
                Logger.i(TAG, "continue last book id=$lastId title=${book.title}")
                openReader(book.id, book.filePath)
            } else {
                prefs.edit().remove(KEY_LAST_BOOK_ID).apply()
            }
        }
    }

    companion object {
        private const val TAG = "Orilumn.Main"
        private const val KEY_LAST_BOOK_ID = "last_book_id"
        private const val KEY_SHELF_VIEW = "shelf_view"
        private const val KEY_SORT_NAME = "shelf_sort_name"
        private const val KEY_SHELF_TAG_FILTER = "shelf_tag_filter"

        /** Persisted shelf view/sort: invalid values fall back to defaults. */
        private fun loadPref(prefs: android.content.SharedPreferences, key: String, default: String) =
            prefs.getString(key, null)?.takeIf { it.isNotEmpty() } ?: default
    }
}
