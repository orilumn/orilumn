package orilumn.reader.ui.reader

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import orilumn.reader.engine.NotePopup
import orilumn.reader.ui.theme.AppDialogMaxWidth

/**
 * 书内弹注弹窗（P3-3）：点按自家 noteref 后显示摘录与批注文字。
 *
 * 用户层浮层：引擎只给命中识别与内容抽取（[NotePopup]），本层只画；点弹窗外关闭。
 * 按应用统一对话框口径（[AppDialogMaxWidth]，内容长可滚动）；配色随阅读面板调色板。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NotePopupDialog(popup: NotePopup, palette: Palette, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss) {
        Surface(
            color = palette.cardBg,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.widthIn(max = AppDialogMaxWidth),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                val excerpt = popup.excerpt
                if (excerpt != null) {
                    Text(
                        text = excerpt,
                        color = palette.muted,
                        fontSize = 13.sp,
                        modifier = Modifier.heightIn(max = 96.dp).verticalScroll(rememberScrollState()),
                    )
                    Spacer(Modifier.height(8.dp))
                }
                Text(
                    text = popup.note,
                    color = palette.text,
                    fontSize = 15.sp,
                    modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                )
            }
        }
    }
}