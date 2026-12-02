package orilumn.reader.ui.filemanager

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 平台取到的系统文件夹图标。
 *
 * 桌面取到的是系统当前主题下的原生图标，自带颜色；Android 没有公开的文件夹图标资源，
 * 按 macOS 系统文件夹的样子画一个蓝色文件夹，与桌面端视觉一致，绝不套书架的金色强调色。
 */
internal data class SystemFolderIcon(
    val bitmap: ImageBitmap,
    val tint: Color? = null,
)

/**
 * 平台差异只在最后一跳：按当前主题取系统文件夹图标；取不到返回 null，
 * 由共享 UI 回退到项目内置图标。
 *
 * [dark] 主题变化时重取；[sizePx] 期望的位图边长（像素），平台按需请求或缩放。
 */
internal expect fun loadSystemFolderIcon(dark: Boolean, sizePx: Int): SystemFolderIcon?

/**
 * 取系统文件夹图标：读框架资源 / 系统图标可能碰磁盘与 Swing，放到后台线程，
 * 取不到就是 null，页面照常渲染内置图标。
 */
@Composable
internal fun rememberSystemFolderIcon(dark: Boolean, sizePx: Int): SystemFolderIcon? {
    val icon by produceState<SystemFolderIcon?>(initialValue = null, dark, sizePx) {
        value = withContext(Dispatchers.Default) { loadSystemFolderIcon(dark, sizePx) }
    }
    return icon
}
