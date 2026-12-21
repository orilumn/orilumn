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

    // ---- 带数量的文案 ----
    /** 右上角选中数：与书架编辑栏同一说法，不区分书/字体。 */
    fun selectedCount(count: Int) = "已选 $count"

    fun importing(done: Int, total: Int) = "正在导入（$done/$total）"

    fun exporting(done: Int, total: Int) = "正在导出（$done/$total）"

    fun exportingSources(count: Int, kind: FileManagerKind = FileManagerKind.Book, collection: Boolean = false) =
        "将导出 ${countWithUnit(count, kind, collection)}"

    fun imported(count: Int, kind: FileManagerKind = FileManagerKind.Book) =
        "${countWithUnit(count, kind)}导入成功"

    fun duplicates(count: Int, kind: FileManagerKind = FileManagerKind.Book) =
        "跳过重复 ${countWithUnit(count, kind)}"

    fun importFailed(count: Int, kind: FileManagerKind = FileManagerKind.Book) =
        "${countWithUnit(count, kind)}导入失败"

    fun exported(count: Int, kind: FileManagerKind = FileManagerKind.Book, collection: Boolean = false) =
        "${countWithUnit(count, kind, collection)}导出成功"

    fun exportFailed(count: Int, kind: FileManagerKind = FileManagerKind.Book, collection: Boolean = false) =
        "${countWithUnit(count, kind, collection)}导出失败"

    /** 数量统一带单位：书论「本」，字体论「个字体文件」，批注集合论「份」。 */
    private fun countWithUnit(count: Int, kind: FileManagerKind, collection: Boolean = false): String =
        when {
            collection -> "$count 份批注"
            kind == FileManagerKind.Book -> "$count 本书"
            else -> "$count 个字体文件"
        }

    // ---- 动作按钮 ----
    const val IMPORT = "导入"
    const val EXPORT = "导出"
    const val EXPORT_ANNOTATIONS = "导出批注"
}
