package orilumn.reader.desktop

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 桌面窗口几何存档：浮动尺寸/位置逐像素往返，放置态（最大化）单独记，
 * 全屏期间的尺寸不写进存档。
 *
 * 只测读写口径本身（不碰真实窗口）：headless 下取不到屏幕信息，越界校验放行。
 */
class WindowGeometryTest {

    private fun tempStore(): DesktopShelfStore =
        DesktopShelfStore(Files.createTempDirectory("orilumn-win-geom").toFile())

    @Test
    fun `floating geometry round-trips exactly`() {
        val store = tempStore()
        persistWindowGeometry(
            store,
            fullscreen = false,
            placement = WindowPlacement.Floating,
            size = DpSize(777.dp, 555.dp),
            position = WindowPosition.Absolute(120.dp, 80.dp),
        )

        val restored = restoreWindowGeometry(store)

        // 版心是按像素进分页缓存键的，差 1 像素就是整章重排 ⇒ 必须逐像素相同。
        assertEquals(777, restored.widthPx)
        assertEquals(555, restored.heightPx)
        assertEquals(WindowPosition.Absolute(120.dp, 80.dp), restored.position)
        assertEquals(WindowPlacement.Floating, restored.placement)
    }

    @Test
    fun `maximized keeps the floating geometry and is restored as maximized`() {
        val store = tempStore()
        persistWindowGeometry(
            store,
            fullscreen = false,
            placement = WindowPlacement.Floating,
            size = DpSize(800.dp, 600.dp),
            position = WindowPosition.Absolute(10.dp, 20.dp),
        )
        // 最大化时 AWT 报的是工作区尺寸，不该顶掉浮动几何。
        persistWindowGeometry(
            store,
            fullscreen = false,
            placement = WindowPlacement.Maximized,
            size = DpSize(1920.dp, 1080.dp),
            position = WindowPosition.Absolute(0.dp, 0.dp),
        )

        val restored = restoreWindowGeometry(store)

        assertEquals(800, restored.widthPx)
        assertEquals(600, restored.heightPx)
        assertEquals(WindowPosition.Absolute(10.dp, 20.dp), restored.position)
        assertEquals(WindowPlacement.Maximized, restored.placement)
    }

    @Test
    fun `fullscreen never overwrites the archive`() {

        val store = tempStore()
        persistWindowGeometry(
            store,
            fullscreen = false,
            placement = WindowPlacement.Floating,
            size = DpSize(640.dp, 480.dp),
            position = WindowPosition.Absolute(30.dp, 40.dp),
        )
        // Win/Linux 全屏时放置态仍是 Floating，只靠 fullscreen 标记拦住。
        persistWindowGeometry(
            store,
            fullscreen = true,
            placement = WindowPlacement.Floating,
            size = DpSize(2560.dp, 1440.dp),
            position = WindowPosition.Absolute(0.dp, 0.dp),
        )
        // macOS 全屏时放置态是 Fullscreen，同样不记。
        persistWindowGeometry(
            store,
            fullscreen = false,
            placement = WindowPlacement.Fullscreen,
            size = DpSize(2560.dp, 1440.dp),
            position = WindowPosition.Absolute(0.dp, 0.dp),
        )

        val restored = restoreWindowGeometry(store)

        assertEquals(640, restored.widthPx)
        assertEquals(480, restored.heightPx)
        assertEquals(WindowPlacement.Floating, restored.placement)
    }

    // ---- 落盘防污染：恢复没落定时，不许拿最小尺寸覆盖更大的存档 ----

    private val stored647 = RestoredWindowGeometry(
        widthPx = 647,
        heightPx = 954,
        position = WindowPosition.Absolute(462.dp, 403.dp),
        placement = WindowPlacement.Floating,
    )

    @Test
    fun `未证实恢复时最小尺寸不落盘`() {
        // 启动竞态里量到的 240×300 不是读者调的，不能把 647×954 顶掉。
        assertEquals(
            false,
            mayPersistGeometry(DpSize(240.dp, 300.dp), stored647, restoreVerified = false),
        )
    }

    @Test
    fun `未证实恢复时正常尺寸照常落盘`() {
        // 窗口管理器把尺寸钳掉（比存档小、但不是下限）时仍要记，否则读者的调整会丢。
        assertEquals(
            true,
            mayPersistGeometry(DpSize(640.dp, 900.dp), stored647, restoreVerified = false),
        )
    }

    @Test
    fun `恢复已证实时最小尺寸也照记`() {
        // 读者真的把窗口拖到下限：这是合法选择，必须记住。
        assertEquals(
            true,
            mayPersistGeometry(DpSize(240.dp, 300.dp), stored647, restoreVerified = true),
        )
    }

    @Test
    fun `存档本来就在下限时照记`() {
        // 存档已经是小窗（默认值或读者上次的选择），没有「更大的历史值」可保护。
        val stored240 = stored647.copy(widthPx = 240, heightPx = 300)
        assertEquals(
            true,
            mayPersistGeometry(DpSize(240.dp, 300.dp), stored240, restoreVerified = false),
        )
    }

    // ---- 启动期重发存档尺寸：CMP 的 pack 路径 × WM inset 协商会把外框顶偏，见 shouldReassertRestoredSize ----

    @Test
    fun `尺寸被顶偏时重发存档尺寸`() {
        // 实测（KDE XWayland）：存档 990×1428 映射后被顶成 980×1452（宽 −10、高 +24），
        // 不钉回去就会每次启动漂一截。
        assertTrue(
            shouldReassertRestoredSize(
                980, 1452, stored647,
                visible = true, reasserts = 0, fullscreen = false,
            ),
        )
    }

    @Test
    fun `尺寸已落在存档上时不重发`() {
        assertEquals(
            false,
            shouldReassertRestoredSize(
                647, 954, stored647,
                visible = true, reasserts = 0, fullscreen = false,
            ),
        )
    }

    @Test
    fun `窗口未映射时不重发`() {
        // 映射前的「对不上」是中间态：CMP 还没把存档值写上去，或 WM 还没协商完。
        assertEquals(
            false,
            shouldReassertRestoredSize(
                980, 1452, stored647,
                visible = false, reasserts = 0, fullscreen = false,
            ),
        )
    }

    @Test
    fun `重发次数到顶后放弃`() {
        // WM 钳尺寸（存档超屏）时重发无效：到顶放弃，照旧走 2 秒兜底落实际值。
        assertEquals(
            false,
            shouldReassertRestoredSize(
                980, 1452, stored647,
                visible = true, reasserts = MAX_REASSERT, fullscreen = false,
            ),
        )
        assertEquals(
            true,
            shouldReassertRestoredSize(
                980, 1452, stored647,
                visible = true, reasserts = MAX_REASSERT - 1, fullscreen = false,
            ),
        )
    }

    @Test
    fun `全屏期间不重发`() {
        assertEquals(
            false,
            shouldReassertRestoredSize(
                980, 1452, stored647,
                visible = true, reasserts = 0, fullscreen = true,
            ),
        )
    }

    @Test
    fun `最大化存档不重发`() {
        // 最大化的尺寸归 WM 管（工作区），本来也不落盘。
        val maximized = stored647.copy(placement = WindowPlacement.Maximized)
        assertEquals(
            false,
            shouldReassertRestoredSize(
                980, 1452, maximized,
                visible = true, reasserts = 0, fullscreen = false,
            ),
        )
    }
}
