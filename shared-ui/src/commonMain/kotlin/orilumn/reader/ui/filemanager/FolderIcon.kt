package orilumn.reader.ui.filemanager

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import org.jetbrains.compose.resources.imageResource
import orilumn.reader.ui.generated.resources.Res
import orilumn.reader.ui.generated.resources.file_folder_3d

/**
 * 用户层·共享资源：本地导入/导出文件管理器的文件夹图标，使用 Microsoft Fluent Emoji
 * 的 3D File folder（MIT，https://github.com/microsoft/fluentui-emoji）。
 *
 * 随应用打包为 256×256 透明底位图资源，不再取各平台系统图标——Linux 上 Swing 只能拿到
 * 16×18 的小图标，放大后发糊；Android 框架也只有灰色文档夹。深色主题下保持图标原色。
 */
@Composable
internal fun rememberFolderIcon(): ImageBitmap = imageResource(Res.drawable.file_folder_3d)
