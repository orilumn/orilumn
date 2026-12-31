package orilumn.reader.ui.shelf

import androidx.compose.ui.Modifier
import orilumn.reader.ui.filemanager.FileManagerRequest

/**
 * 书架系统拖拽桥（用户层协议，平台壳实现）。
 *
 * 桌面壳提供真正把书拖出窗口的能力；Android/iOS 不支持系统级文件拖出，传 null 即可。
 * 待拖出的书名、导出设置由共享 UI 按当前选中态组装成 [FileManagerRequest]，
 * 平台壳只负责准备导出副本并构造系统拖拽载荷。
 */
interface ShelfDragHost {
    /** 给单本书目套上可拖出窗口的修饰符；实际拖出的书由 [books] 决定（支持多本）。 */
    fun dragOutModifier(books: List<ShelfBook>, request: FileManagerRequest): Modifier
}
