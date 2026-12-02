package orilumn.reader.host

import android.content.Context
import orilumn.reader.ui.shelf.ShelfScreenClass
import orilumn.reader.ui.shelf.shelfCoverThumbMaxSidePx

/**
 * 平台壳（用户层）给书架缩略图定长边上限：设备形态取最小屏宽，像素换算用当前显示密度。
 * 数据层的导入/补图只接收这个结果，不反向依赖书架的 UI 档位。
 */
internal fun androidShelfCoverThumbMaxSidePx(context: Context): Int {
    val screenClass = if (context.resources.configuration.smallestScreenWidthDp >= 600) {
        ShelfScreenClass.Tablet
    } else {
        ShelfScreenClass.Phone
    }
    return shelfCoverThumbMaxSidePx(screenClass, context.resources.displayMetrics.density)
}
