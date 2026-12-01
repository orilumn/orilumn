package orilumn.reader.ui.filemanager

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap

/** Android 系统文件夹的中性灰（浅色/深色各一档），只给必须着色的单色框架矢量用。 */
private fun folderGray(dark: Boolean): Color =
    if (dark) Color(0xFFA6A6A6) else Color(0xFF5F6368)

/**
 * 用户层·平台适配：Android 没有公开的「系统文件夹图标」资源 ID，只能按名字
 * 运行时查框架内置矢量。`ic_doc_folder` 自带系统灰，`ic_folder_24dp` 是单色矢量，
 * 按当前主题的灰着色；老版本两者都取不到时回退到共享 UI 的内置图标。
 */
internal actual fun loadSystemFolderIcon(dark: Boolean, sizePx: Int): SystemFolderIcon? = runCatching {
    val res = Resources.getSystem()
    val docFolder = res.getIdentifier("ic_doc_folder", "drawable", "android")
    val plainFolder = res.getIdentifier("ic_folder_24dp", "drawable", "android")
    val id = when {
        docFolder != 0 -> docFolder
        plainFolder != 0 -> plainFolder
        else -> return@runCatching null
    }
    val drawable = res.getDrawable(id, null) ?: return@runCatching null
    val size = sizePx.coerceAtLeast(24)
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    drawable.setBounds(0, 0, size, size)
    drawable.draw(canvas)
    SystemFolderIcon(
        bitmap = bitmap.asImageBitmap(),
        tint = if (id == plainFolder) folderGray(dark) else null,
    )
}.getOrNull()
