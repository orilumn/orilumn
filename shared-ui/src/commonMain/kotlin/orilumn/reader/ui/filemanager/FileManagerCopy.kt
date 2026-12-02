package orilumn.reader.ui.filemanager

/**
 * 文件管理器全部界面文案（单一来源）。
 *
 * 调整措辞只改这里，页面与结果摘要不再各自散落字符串；
 * 新增文案也先在这里命名，避免同类提示在不同页面出现不同说法。
 */
object FileManagerCopy {
    // ---- 通用 ----
    const val TAB_LOCAL = "本地"
    const val TAB_WIFI = "局域网"
    const val CLOSE_MANAGER = "关闭文件管理器"
    const val CANCEL = "取消"
    const val CONFIRM_OVERWRITE = "覆盖"
    /** 顶层列的不是某个磁盘根，而是一组可进入的盘符/用户目录/存储，故称「位置」。 */
    const val LOCATIONS = "位置"
    /** 系统内部存储根：Android 上 `/storage/emulated/0` 的末段是 `0`，直接显示没有意义。 */
    const val INTERNAL_STORAGE = "内部存储"
    const val EMPTY_FOLDER = "此文件夹为空"
    const val EMPTY_IMPORT_FOLDER = "此文件夹中没有可导入的内容"
    const val UP = "上一级"
    const val ENTER_FOLDER = "进入文件夹"
    const val VIEW_GRID = "网格"
    const val VIEW_LIST = "列表"
    const val SELECT_ALL = "全选"
    const val INVERT = "反选"

    // ---- 覆盖确认 ----
    const val OVERWRITE_TITLE = "覆盖确认"
    const val OVERWRITE_MESSAGE = "以下文件已存在，是否覆盖？"

    // ---- 本地操作 ----
    const val EXPORTING = "正在导出…"
    const val ACCESS_DENIED = "未获取系统文件管理权限，无法使用文件管理器。"
    const val NOTHING_TO_IMPORT = "所选内容中没有可导入的文件"
    const val NOTHING_IMPORTED = "没有可导入的文件"
    const val NOTHING_EXPORTED = "没有可写入的文件"
    const val CHECKING_LIBRARY = "正在检查书库…"

    // ---- 导入前书库对照 ----
    const val IMPORT_CONFIRM_TITLE = "导入确认"
    const val IMPORT_NEW_BOOKS = "增量导入"
    const val IMPORT_ALL = "全部导入"

    fun importDuplicateSummary(total: Int, duplicate: Int): String =
        "已选中${total}本书，其中${duplicate}本与书库中现有书籍重复；重复导入会丢失已有的笔记、书签和修订。"

    fun importDuplicateGroup(count: Int) = "重复书籍清单"

    fun importFreshGroup(count: Int) = "新书清单"

    fun checkingLibrary(done: Int, total: Int) = "正在检查书库（$done/$total）"

    // ---- Wi-Fi ----
    const val REMOTE_MANAGE = "远程管理"
    const val WIFI_STARTING = "正在启动服务…"
    const val WIFI_REMOTE_HINT = "通过局域网内任何计算机的浏览器远程管理本地书库，目前支持书籍导入和导出。"
    const val WIFI_HINT = "请确保网络畅通，并在浏览器会话活动期间，保持本窗口打开。"
    const val WIFI_ADDRESS_HINT = "请在浏览器地址栏中输入以下地址，并在必要时刷新浏览器页面"
    const val WIFI_START_FAILED = "服务启动失败。请确认设备已连接网络，然后重新进入此页。"

    // ---- 带数量的文案 ----
    /** 右上角选中数：与书架编辑栏同一说法，不区分书/字体。 */
    fun selectedCount(count: Int) = "已选 $count"

    fun importing(done: Int, total: Int) = "正在导入（$done/$total）"

    fun exporting(done: Int, total: Int) = "正在导出（$done/$total）"

    fun exportingSources(count: Int) = "将导出 $count 个文件"

    fun imported(count: Int, kind: FileManagerKind = FileManagerKind.Book) =
        if (kind == FileManagerKind.Book) "成功导入 ${count} 本书籍" else "成功导入 ${count} 个字体"

    fun duplicates(count: Int) = "跳过重复 ${count} 本书"

    fun importFailed(count: Int) = "${count} 本书导入失败"

    fun exported(count: Int) = "成功导出 $count 个"

    fun exportFailed(count: Int) = "导出失败 $count 个"

    fun wifiImportHint(extensions: Set<String>) =
        "请等待浏览器中显示导入完成后，才能关闭本窗口。"

    fun wifiExportHint() = "请等待浏览器中下载结束，才能关闭本窗口。"

    const val WIFI_LAN_HINT = "请等待浏览器显示“导入完成”，或在下载结束后，才能关闭本窗口。"

    fun wifiImported(count: Int) = "已导入 $count 个文件"

    // ---- 动作按钮 ----
    const val IMPORT = "导入"
    const val EXPORT = "导出"
}
