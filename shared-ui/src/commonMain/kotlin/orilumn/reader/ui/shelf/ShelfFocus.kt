package orilumn.reader.ui.shelf

import androidx.compose.runtime.Immutable

/**
 * 书架桌面键盘焦点目标（用户层·共享）：按 Esc 进入焦点导航后，方向键 / Tab 在当前页
 * 可操作控件间循环，Enter / 空格触发当前控件，Esc 退出。
 *
 * 目标标识与控件显隐同源：列表只收录当前真正渲染且可用的控件，避免焦点落在置灰按钮上。
 */
@Immutable
internal sealed interface ShelfFocusKey {
    // ---- 顶栏 ----
    data object TopBack : ShelfFocusKey
    data object TopRefresh : ShelfFocusKey
    data object TopTagFilter : ShelfFocusKey
    data object TopSort : ShelfFocusKey
    data object PageSwitchLeft : ShelfFocusKey
    data object PageSwitchRight : ShelfFocusKey

    // ---- 底栏 ----
    data object BottomView : ShelfFocusKey
    data object BottomImport : ShelfFocusKey
    data object BottomAddSource : ShelfFocusKey
    data object BottomPrevPage : ShelfFocusKey
    data object BottomSearch : ShelfFocusKey
    data object BottomNextPage : ShelfFocusKey
    data object BottomSettings : ShelfFocusKey
    data object BottomSelectAll : ShelfFocusKey
    data object BottomInvert : ShelfFocusKey
    data object BottomTagManage : ShelfFocusKey
    data object BottomDelete : ShelfFocusKey
    data object BottomExport : ShelfFocusKey

    // ---- 内容区 ----
    data class Book(val id: Long) : ShelfFocusKey
    data class RemoteSource(val id: Long) : ShelfFocusKey
    data class RemoteSourceEdit(val id: Long) : ShelfFocusKey
    data class RemoteEntry(val index: Int) : ShelfFocusKey
    data object RemoteAdd : ShelfFocusKey
    data object RemoteRetry : ShelfFocusKey
}

/** 一次远程书库内容的键盘激活请求：token 保证同一目标连按也能再次触发。 */
internal data class ShelfFocusActivation(val token: Int, val key: ShelfFocusKey)

/** 焦点下标步进：未聚焦从首/尾进入，已聚焦循环回绕（与阅读上下栏同一套口径）。 */
internal fun stepShelfFocusIndex(current: Int?, count: Int, forward: Boolean): Int? {
    if (count <= 0) return null
    if (current == null) return if (forward) 0 else count - 1
    val start = current.coerceIn(0, count - 1)
    return if (forward) (start + 1) % count else (start - 1 + count) % count
}
