package orilumn.reader.ui.theme

import androidx.compose.ui.unit.dp

/**
 * 应用内对话框的统一最大宽度。
 *
 * Material3 的对话框默认上限是 560dp；窗口很宽时整块面板拉得太开，读者视线要来回扫，
 * 统一收窄到 3/4（420dp）。分类设置与导入确认这类自绘对话框都用它，避免各自写一个宽度。
 */
val AppDialogMaxWidth = 420.dp
