package orilumn.reader.ui.reader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import orilumn.reader.ui.panel.PanelDrawer
import orilumn.reader.ui.theme.appPalette

/**
 * 左停靠抽屉的四页（D-23）：目录、书签、笔记与修订清单共用一个壳，`☰` 落目录页、`✎` 落笔记页，
 * 页内切换不关面板；当前页由平台壳记忆（会话内）。
 */
enum class ReaderPanelPage { Toc, Bookmarks, Annotations, Revisions }

/** 侧边抽屉四页页签循环：Tab 向后、Shift+Tab 向前，首尾回绕。 */
fun cyclePanelPage(current: ReaderPanelPage, forward: Boolean): ReaderPanelPage {
    val pages = ReaderPanelPage.entries
    val index = pages.indexOf(current).let { if (it >= 0) it else 0 }
    val step = if (forward) 1 else -1
    return pages[(index + step + pages.size) % pages.size]
}

/**
 * 阅读侧边抽屉（用户层·共享 UI）：目录、书签、笔记与修订清单共用右侧设置面板的抽屉外壳，
 * 遮罩、滑入滑出和停靠逻辑不再另起一套；顶部四页控件与 ✕ 由调用方塞进壳的头部。
 * 打开时系统状态栏、标题栏和底部工具栏随上下栏一起整体退场，与设置面板及点屏幕中间收栏一致。
 */
@Composable
fun ReaderSidePanel(
    visible: Boolean,
    page: ReaderPanelPage,
    onPageChange: (ReaderPanelPage) -> Unit,
    scheme: String,
    onDismiss: () -> Unit,
    tocContent: @Composable () -> Unit,
    annotationsContent: @Composable () -> Unit,
    revisionsContent: @Composable () -> Unit = {},
    bookmarksContent: @Composable () -> Unit = {},
) {
    // 抽屉本体配色跟界面外壳；遮罩跟阅读夜间模式（夜间浅、日间深），两者各管各的。
    val p = readerPanelPalette(appPalette().dark)
    PanelDrawer(
        visible = visible,
        onDismiss = onDismiss,
        backgroundColor = p.bg,
        dividerColor = p.borderSoft,
        scrimDarkBackground = scheme == "night",
        drawerFromStart = true,
        drawerModifier = Modifier.onPreviewKeyEvent { event ->
            if (!visible || event.type != KeyEventType.KeyDown || event.key != Key.Tab) {
                return@onPreviewKeyEvent false
            }
            onPageChange(cyclePanelPage(page, forward = !event.isShiftPressed))
            true
        },
        header = {
            Row(
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PageTab("目录", page == ReaderPanelPage.Toc, p) { onPageChange(ReaderPanelPage.Toc) }
                    Text("|", color = p.muted2, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 6.dp))
                    PageTab("书签", page == ReaderPanelPage.Bookmarks, p) {
                        onPageChange(ReaderPanelPage.Bookmarks)
                    }
                    Text("|", color = p.muted2, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 6.dp))
                    PageTab("笔记", page == ReaderPanelPage.Annotations, p) {
                        onPageChange(ReaderPanelPage.Annotations)
                    }
                    Text("|", color = p.muted2, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 6.dp))
                    PageTab("修订", page == ReaderPanelPage.Revisions, p) {
                        onPageChange(ReaderPanelPage.Revisions)
                    }
                }
                Text("✕", color = p.text, fontSize = 18.sp, modifier = Modifier
                    .padding(10.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .systemHover(active = false, shape = RoundedCornerShape(6.dp))
                    .plainClickable(onClick = onDismiss))
            }
        },
        content = {
            when (page) {
                ReaderPanelPage.Toc -> tocContent()
                ReaderPanelPage.Bookmarks -> bookmarksContent()
                ReaderPanelPage.Annotations -> annotationsContent()
                ReaderPanelPage.Revisions -> revisionsContent()
            }
        },
    )
}

/** 顶条分段控件的一页：选中系统强调字加粗，未选中灰字；文件管理器等用户层页面复用同一视觉。 */
@Composable
internal fun PageTab(label: String, selected: Boolean, p: Palette, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (selected) p.focusAccent else p.muted2,
        fontSize = 15.sp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .systemHover(active = false, shape = RoundedCornerShape(6.dp))
            .plainClickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
    )
}
