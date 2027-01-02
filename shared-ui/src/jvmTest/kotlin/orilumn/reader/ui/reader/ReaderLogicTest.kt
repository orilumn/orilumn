package orilumn.reader.ui.reader

import orilumn.reader.engine.revision.TableRowInfo
import orilumn.reader.engine.revision.TextEditBlock
import orilumn.reader.engine.skia.DrawLine
import org.junit.Assert.assertEquals
import org.junit.Test

/** S28 阅读面纯逻辑单测（画布窗口平移 / 手势判定 / 进度 / 亮度遮罩 / 字体切换路由）。 */
class ReaderLogicTest {

    private fun line(yTop: Int, yBottom: Int = yTop + 20): DrawLine =
        DrawLine(
            text = "测",
            range = 0..1,
            yTop = yTop,
            yBottom = yBottom,
            alignment = orilumn.reader.engine.css.TextAlign.LEFT,
            fontSizePx = 18f,
            lineHeightRatio = 1.5f,
            tag = null,
            families = emptyList(),
            weight = 400,
            italic = false,
            monospace = false,
            letterSpacingEm = 0f,
            lineWidthPx = 300,
        )

    // ---- 三区点按 ----

    @Test
    fun tapZone_adoptsOldThreeZones() {
        // 左 / 中 / 右三等分：分界就是 w/3 与 2w/3（与平台无关，只看宽度）。
        assertEquals(-1, ReaderMath.tapZone(0f, 900f))
        assertEquals(-1, ReaderMath.tapZone(299f, 900f))
        assertEquals(0, ReaderMath.tapZone(300f, 900f))
        assertEquals(0, ReaderMath.tapZone(600f, 900f))
        assertEquals(1, ReaderMath.tapZone(601f, 900f))
        assertEquals(1, ReaderMath.tapZone(899f, 900f))
        // 换宽度同样是三等分（不按像素写死）。
        assertEquals(-1, ReaderMath.tapZone(333f, 1000f))
        assertEquals(0, ReaderMath.tapZone(334f, 1000f))
        assertEquals(0, ReaderMath.tapZone(666f, 1000f))
        assertEquals(1, ReaderMath.tapZone(667f, 1000f))
    }

    @Test
    fun downInBars_yieldsBarGesturesToBars() {        // 栏隐藏：一切落点都归翻页层。
        assertEquals(false, ReaderMath.downInBars(false, 10f, 800f, 120f, 200f))
        assertEquals(false, ReaderMath.downInBars(false, 790f, 800f, 120f, 200f))
        // 栏显露：顶/底栏带内落点归栏，内容区归翻页层。
        assertEquals(true, ReaderMath.downInBars(true, 10f, 800f, 120f, 200f))
        assertEquals(true, ReaderMath.downInBars(true, 790f, 800f, 120f, 200f))
        assertEquals(false, ReaderMath.downInBars(true, 400f, 800f, 120f, 200f))
        // 未测到栏高（0）即不门控该侧。
        assertEquals(false, ReaderMath.downInBars(true, 10f, 800f, 0f, 0f))
    }

    @Test
    fun keyAction_mapsDesktopKeys() {
        assertEquals(
            ReaderMath.ReaderKeyAction.Prev,
            ReaderMath.keyAction(androidx.compose.ui.input.key.Key.DirectionLeft),
        )
        assertEquals(
            ReaderMath.ReaderKeyAction.Next,
            ReaderMath.keyAction(androidx.compose.ui.input.key.Key.DirectionRight),
        )
        assertEquals(
            ReaderMath.ReaderKeyAction.MiddleTap,
            ReaderMath.keyAction(androidx.compose.ui.input.key.Key.Escape),
        )
        assertEquals(null, ReaderMath.keyAction(androidx.compose.ui.input.key.Key.Enter))
    }

    @Test
    fun barControls_followToolbarVisibilityAndCapabilities() {
        val all = ReaderMath.barControls(
            showBookmark = true, showNote = true, showRevision = true,
            showReview = true, showNight = true,
        )
        assertEquals(
            listOf(
                ReaderMath.BarControl.Back,
                ReaderMath.BarControl.Progress,
                ReaderMath.BarControl.Toc,
                ReaderMath.BarControl.Bookmark,
                ReaderMath.BarControl.Note,
                ReaderMath.BarControl.Revision,
                ReaderMath.BarControl.Review,
                ReaderMath.BarControl.Night,
                ReaderMath.BarControl.Settings,
            ),
            all,
        )
        val minimal = ReaderMath.barControls(
            showBookmark = false, showNote = false, showRevision = false,
            showReview = false, showNight = false,
            hasRevision = false, hasReview = false,
        )
        assertEquals(
            listOf(
                ReaderMath.BarControl.Back,
                ReaderMath.BarControl.Progress,
                ReaderMath.BarControl.Toc,
                ReaderMath.BarControl.Settings,
            ),
            minimal,
        )
        // 宿主没有修订/审阅回调时，即便设置开着开关也不进入焦点环。
        val noHost = ReaderMath.barControls(
            showBookmark = true, showNote = true, showRevision = true,
            showReview = true, showNight = true,
            hasRevision = false, hasReview = false,
        )
        assertEquals(false, ReaderMath.BarControl.Revision in noHost)
        assertEquals(false, ReaderMath.BarControl.Review in noHost)
    }

    @Test
    fun stepBarFocus_cyclesAndWraps() {
        assertEquals(0, ReaderMath.stepBarFocus(null, count = 4, forward = true))
        assertEquals(3, ReaderMath.stepBarFocus(null, count = 4, forward = false))
        assertEquals(1, ReaderMath.stepBarFocus(0, count = 4, forward = true))
        assertEquals(0, ReaderMath.stepBarFocus(3, count = 4, forward = true))
        assertEquals(3, ReaderMath.stepBarFocus(0, count = 4, forward = false))
        assertEquals(2, ReaderMath.stepBarFocus(3, count = 4, forward = false))
        assertEquals(null, ReaderMath.stepBarFocus(0, count = 0, forward = true))
    }

    @Test
    fun stepBarFocusInRow_cyclesOnlyWithinCurrentRow() {
        val controls = ReaderMath.barControls(
            showBookmark = true, showNote = true, showRevision = true,
            showReview = true, showNight = true,
        )
        // 顶栏只有返回：左右键停在原地。
        val back = controls.indexOf(ReaderMath.BarControl.Back)
        assertEquals(back, ReaderMath.stepBarFocusInRow(back, controls, forward = true))
        assertEquals(back, ReaderMath.stepBarFocusInRow(back, controls, forward = false))
        // 进度行整体算一个焦点控件：左右键在行内循环仍停在同一项（动作由界面层换成上一章/下一章）。
        val progress = controls.indexOf(ReaderMath.BarControl.Progress)
        assertEquals(progress, ReaderMath.stepBarFocusInRow(progress, controls, forward = true))
        assertEquals(progress, ReaderMath.stepBarFocusInRow(progress, controls, forward = false))
        // 工具行：首尾循环，不越到其它行。
        val toc = controls.indexOf(ReaderMath.BarControl.Toc)
        val settings = controls.indexOf(ReaderMath.BarControl.Settings)
        assertEquals(settings, ReaderMath.stepBarFocusInRow(toc, controls, forward = false))
        assertEquals(toc, ReaderMath.stepBarFocusInRow(settings, controls, forward = true))
    }

    @Test
    fun stepBarFocusAcrossRows_cyclesThreeRowsAndClampsColumn() {
        val controls = ReaderMath.barControls(
            showBookmark = true, showNote = true, showRevision = true,
            showReview = true, showNight = true,
        )
        val back = controls.indexOf(ReaderMath.BarControl.Back)
        val progress = controls.indexOf(ReaderMath.BarControl.Progress)
        val toc = controls.indexOf(ReaderMath.BarControl.Toc)
        val note = controls.indexOf(ReaderMath.BarControl.Note)
        // 顶栏 → 进度行 → 工具行 → 顶栏。
        assertEquals(progress, ReaderMath.stepBarFocusAcrossRows(back, controls, down = true))
        assertEquals(toc, ReaderMath.stepBarFocusAcrossRows(progress, controls, down = true))
        assertEquals(back, ReaderMath.stepBarFocusAcrossRows(toc, controls, down = true))
        // 向上反向循环。
        assertEquals(toc, ReaderMath.stepBarFocusAcrossRows(back, controls, down = false))
        assertEquals(progress, ReaderMath.stepBarFocusAcrossRows(toc, controls, down = false))
        assertEquals(back, ReaderMath.stepBarFocusAcrossRows(progress, controls, down = false))
        // 同列切换：进度行唯一项落到工具行首项；工具行较右的列升到进度行也钳到唯一项。
        assertEquals(toc, ReaderMath.stepBarFocusAcrossRows(progress, controls, down = true))
        assertEquals(progress, ReaderMath.stepBarFocusAcrossRows(note, controls, down = false))
    }

    @Test
    fun cyclePanelPage_wrapsAcrossTabs() {
        assertEquals(ReaderPanelPage.Bookmarks, cyclePanelPage(ReaderPanelPage.Toc, forward = true))
        assertEquals(ReaderPanelPage.Annotations, cyclePanelPage(ReaderPanelPage.Bookmarks, forward = true))
        assertEquals(ReaderPanelPage.Revisions, cyclePanelPage(ReaderPanelPage.Annotations, forward = true))
        assertEquals(ReaderPanelPage.Toc, cyclePanelPage(ReaderPanelPage.Revisions, forward = true))
        assertEquals(ReaderPanelPage.Revisions, cyclePanelPage(ReaderPanelPage.Toc, forward = false))
        assertEquals(ReaderPanelPage.Toc, cyclePanelPage(ReaderPanelPage.Bookmarks, forward = false))
        assertEquals(ReaderPanelPage.Bookmarks, cyclePanelPage(ReaderPanelPage.Annotations, forward = false))
        assertEquals(ReaderPanelPage.Annotations, cyclePanelPage(ReaderPanelPage.Revisions, forward = false))
    }

    @Test
    fun stepPanelHeaderFocus_cyclesTabsAndCloseWithinRow() {
        val toc = panelTabKeyOf(ReaderPanelPage.Toc)
        val bm = panelTabKeyOf(ReaderPanelPage.Bookmarks)
        val note = panelTabKeyOf(ReaderPanelPage.Annotations)
        val rev = panelTabKeyOf(ReaderPanelPage.Revisions)
        assertEquals(bm, stepPanelHeaderFocus(toc, forward = true))
        assertEquals(note, stepPanelHeaderFocus(bm, forward = true))
        assertEquals(rev, stepPanelHeaderFocus(note, forward = true))
        assertEquals("close", stepPanelHeaderFocus(rev, forward = true))
        // 行内首尾回绕，不跨出顶栏这一行。
        assertEquals(toc, stepPanelHeaderFocus("close", forward = true))
        assertEquals("close", stepPanelHeaderFocus(toc, forward = false))
        assertEquals(bm, stepPanelHeaderFocus(note, forward = false))
        assertEquals(rev, stepPanelHeaderFocus("close", forward = false))
        assertEquals(toc, stepPanelHeaderFocus(null, forward = true))
        assertEquals("close", stepPanelHeaderFocus(null, forward = false))
        assertEquals(true, isPanelHeaderKey("close"))
        assertEquals(true, isPanelHeaderKey(note))
        assertEquals(false, isPanelHeaderKey("filter:All"))
        assertEquals(false, isPanelHeaderKey(null))
    }

    @Test
    fun keyAction_mapsVerticalArrowsPageKeysAndSpace() {
        // 桌面翻页习惯：上/PageUp 上一页，下/PageDown/空格下一页。
        assertEquals(
            ReaderMath.ReaderKeyAction.Prev,
            ReaderMath.keyAction(androidx.compose.ui.input.key.Key.DirectionUp),
        )
        assertEquals(
            ReaderMath.ReaderKeyAction.Prev,
            ReaderMath.keyAction(androidx.compose.ui.input.key.Key.PageUp),
        )
        assertEquals(
            ReaderMath.ReaderKeyAction.Prev,
            ReaderMath.keyAction(androidx.compose.ui.input.key.Key.Backspace),
        )
        assertEquals(
            ReaderMath.ReaderKeyAction.Next,
            ReaderMath.keyAction(androidx.compose.ui.input.key.Key.DirectionDown),
        )
        assertEquals(
            ReaderMath.ReaderKeyAction.Next,
            ReaderMath.keyAction(androidx.compose.ui.input.key.Key.PageDown),
        )
        assertEquals(
            ReaderMath.ReaderKeyAction.Next,
            ReaderMath.keyAction(androidx.compose.ui.input.key.Key.Spacebar),
        )
    }

    // ---- 手势主轴 ----

    @Test
    fun gestureAxis_横向走快速通道_不等slop() {
        // 真机 FLIPLAT 实测：按下→定轴要 67~184ms，而定轴时 dx 只有 22~47px
        // （slop≈20 刚过）。手指「刚要划」到「划出 30px」的物理起动就是几十毫秒，
        // 所以横向不等 slop：只要动了 ≥2px 且纵向不占优就接管（moon+ 的体感）。
        assertEquals(ReaderMath.Axis.HORIZONTAL, ReaderMath.gestureAxis(3f, 0f, slop = 24f))
        assertEquals(ReaderMath.Axis.HORIZONTAL, ReaderMath.gestureAxis(8f, 2f, slop = 24f))
        assertEquals(ReaderMath.Axis.HORIZONTAL, ReaderMath.gestureAxis(40f, 5f, slop = 24f))
        // 纵向占优时不抢手势（否则横滑时轻微纵向抖动会抢走）
        assertEquals(ReaderMath.Axis.NONE, ReaderMath.gestureAxis(26f, 30f, slop = 24f))
        // dx=2 未达快速通道的「占优」要求（2 > 10*1.2 不成立），dy=10 未过 slop
        // ⇒ 双向都未定型，交给点按判定。
        assertEquals(ReaderMath.Axis.NONE, ReaderMath.gestureAxis(2f, 10f, slop = 24f))
        // 纯抖动（0 / 1px）不接管
        assertEquals(ReaderMath.Axis.NONE, ReaderMath.gestureAxis(0f, 0f, slop = 24f))
        assertEquals(ReaderMath.Axis.NONE, ReaderMath.gestureAxis(1f, 0f, slop = 24f))
    }

    @Test
    fun gestureAxis_纵向仍走slop通道防抖() {
        // 纵向亮度手势要的是明确竖划，早判定会让横滑的纵向抖动抢走手势。
        assertEquals(ReaderMath.Axis.VERTICAL, ReaderMath.gestureAxis(5f, 40f, slop = 24f))
        assertEquals(ReaderMath.Axis.VERTICAL, ReaderMath.gestureAxis(2f, 30f, slop = 24f))
        // 未过 slop 的纵向移动不接管
        assertEquals(ReaderMath.Axis.NONE, ReaderMath.gestureAxis(2f, 10f, slop = 24f))
        // 双向都未过/势均力敌 → 未定型（点按）
        assertEquals(ReaderMath.Axis.NONE, ReaderMath.gestureAxis(10f, 10f, slop = 24f))
        assertEquals(ReaderMath.Axis.NONE, ReaderMath.gestureAxis(30f, 30f, slop = 24f))
    }

    @Test
    fun flipDirection_leftDragNext_rightDragPrev() {
        assertEquals(1, ReaderMath.flipDirection(-100f))
        assertEquals(-1, ReaderMath.flipDirection(100f))
        assertEquals(-1, ReaderMath.flipDirection(0f))
    }

    @Test
    fun `sub-slop jitter must not become a committed drag flip`() {
        // 定轴早（2px）是为了跟手，但中区轻点常带 4~17px 手抖：
        // 真机 axis dir=-1 dx=6 dy=1 之后跟着 tap-flip start / rollback，页面闪一下又弹回。
        assertEquals(0, ReaderMath.committedDragDirection(4f, 0f, 1))
        assertEquals(0, ReaderMath.committedDragDirection(6f, 1f, -1))
        assertEquals(0, ReaderMath.committedDragDirection(17f, 0f, -1))
        // 真的挪过 slop 就照旧翻：左滑下一页、右滑上一页。
        assertEquals(1, ReaderMath.committedDragDirection(-40f, 5f, 1))
        assertEquals(-1, ReaderMath.committedDragDirection(40f, 5f, -1))
        // 中区阈值放宽到 3 倍：两侧轻扫仍按普通 slop，中区 42px 漂移仍算点按。
        assertEquals(20f, ReaderMath.swipeThreshold(-1, 20f))
        assertEquals(20f, ReaderMath.swipeThreshold(1, 20f))
        assertEquals(60f, ReaderMath.swipeThreshold(0, 20f))
        assertEquals(0, ReaderMath.committedDragDirection(28f, 0f, -1, 60f))
        assertEquals(0, ReaderMath.committedDragDirection(42f, 0f, -1, 60f))
        assertEquals(-1, ReaderMath.committedDragDirection(70f, 0f, -1, 60f))
    }

    @Test
    fun verticalBrightnessAllowed_onlyInEnabledEdgeZones() {
        assertEquals(true, ReaderMath.verticalBrightnessAllowed(-1, leftEnabled = true, rightEnabled = false))
        assertEquals(true, ReaderMath.verticalBrightnessAllowed(1, leftEnabled = false, rightEnabled = true))
        assertEquals(false, ReaderMath.verticalBrightnessAllowed(-1, leftEnabled = false, rightEnabled = true))
        assertEquals(false, ReaderMath.verticalBrightnessAllowed(0, leftEnabled = true, rightEnabled = true))
        assertEquals(false, ReaderMath.verticalBrightnessAllowed(1, leftEnabled = false, rightEnabled = false))
    }

    @Test
    fun brightnessEdgeZone_fixedEdgeWidthNotOneThird() {
        // 屏宽 2000px、边缘 400px：左/右各 400px 归亮度，中间 1200px 是点按中区。
        assertEquals(-1, ReaderMath.brightnessEdgeZone(0f, 2000f, 400f))
        assertEquals(-1, ReaderMath.brightnessEdgeZone(399f, 2000f, 400f))
        assertEquals(0, ReaderMath.brightnessEdgeZone(400f, 2000f, 400f))
        assertEquals(0, ReaderMath.brightnessEdgeZone(1600f, 2000f, 400f))
        assertEquals(1, ReaderMath.brightnessEdgeZone(1601f, 2000f, 400f))
        assertEquals(1, ReaderMath.brightnessEdgeZone(1999f, 2000f, 400f))
        // 窄窗口：边缘夹到 1/3 屏宽，中区不会被吃光（900px 宽、边缘 800px → 各 300px）。
        assertEquals(-1, ReaderMath.brightnessEdgeZone(299f, 900f, 800f))
        assertEquals(0, ReaderMath.brightnessEdgeZone(300f, 900f, 800f))
        assertEquals(0, ReaderMath.brightnessEdgeZone(600f, 900f, 800f))
        assertEquals(1, ReaderMath.brightnessEdgeZone(601f, 900f, 800f))
        // 宽度未测到：一律中区，不误判亮度。
        assertEquals(0, ReaderMath.brightnessEdgeZone(0f, 0f, 400f))
    }

    @Test
    fun twoFingerBrightnessAllowed_needsSwitchAndNoSystemFollow() {
        assertEquals(true, ReaderMath.twoFingerBrightnessAllowed(twoEnabled = true, followSystem = false))
        // 开关没开：双指不接管（单指左右两侧的老规矩照旧）。
        assertEquals(false, ReaderMath.twoFingerBrightnessAllowed(twoEnabled = false, followSystem = false))
        // 跟随系统时整组亮度手势都禁用，双指也不例外。
        assertEquals(false, ReaderMath.twoFingerBrightnessAllowed(twoEnabled = true, followSystem = true))
    }

    @Test
    fun averagePressedY_usesBothFingers() {
        assertEquals(300f, ReaderMath.averagePressedY(listOf(200f, 400f)), 1e-6f)
        assertEquals(250f, ReaderMath.averagePressedY(listOf(100f, 200f, 450f)), 1e-6f)
        assertEquals(0f, ReaderMath.averagePressedY(emptyList()), 1e-6f)
    }

    @Test
    fun brightnessFrac_upIsPositive_scaledByViewHeight() {
        assertEquals(0.1f, ReaderMath.brightnessFrac(-100f, 1000f), 1e-6f)
        assertEquals(-0.25f, ReaderMath.brightnessFrac(250f, 1000f), 1e-6f)
        assertEquals(0f, ReaderMath.brightnessFrac(123f, 0f), 1e-6f)
    }

    // ---- 亮度手势落位 ----

    @Test
    fun brightnessFromDelta_accumulatesAndClamps() {
        assertEquals(100, ReaderMath.brightnessFromDelta(50, 0.5f))
        assertEquals(75, ReaderMath.brightnessFromDelta(50, 0.25f))
        assertEquals(-50, ReaderMath.brightnessFromDelta(-30, -1f))
        assertEquals(-50, ReaderMath.brightnessFromDelta(-40, -1f))
        assertEquals(100, ReaderMath.brightnessFromDelta(90, 0.3f))
    }

    // ---- 亮度/护眼遮罩 ----

    @Test
    fun dimAlphaOf_mapsNegativeBrightnessToMask() {
        assertEquals(0.8f, ReaderMath.dimAlphaOf(-50), 1e-6f)
        assertEquals(0.5f, ReaderMath.dimAlphaOf(-25), 1e-6f)
        assertEquals(0f, ReaderMath.dimAlphaOf(0), 1e-6f)
        assertEquals(0f, ReaderMath.dimAlphaOf(100), 1e-6f)
    }

    @Test
    fun warmAlphaOf_mapsEyeProtectionLevel() {
        assertEquals(0f, ReaderMath.warmAlphaOf(0), 1e-6f)
        assertEquals(0.22f, ReaderMath.warmAlphaOf(100), 1e-6f)
        assertEquals(0.088f, ReaderMath.warmAlphaOf(40), 1e-6f)
    }

    @Test
    fun warmColor_matchesAndroidColor_rgb() {
        // Android 旧实现 Color.rgb(255, 178, 125) = 0xFFFFB27D
        assertEquals(0xFFFFB27DL, ReaderMath.ReaderWarmColor)
    }

    // ---- 进度百分比 ----

    @Test
    fun progressPercent_roundsDownAndClamps() {
        assertEquals(23, ReaderMath.progressPercent(0.2345f))
        assertEquals(0, ReaderMath.progressPercent(-0.2f))
        assertEquals(100, ReaderMath.progressPercent(2f))
        assertEquals(50, ReaderMath.progressPercent(0.5f))
    }

    // ---- 画布行窗口平移 ----

    @Test
    fun shiftToPageFrame_shiftsAbsoluteYIntoPageFrame() {
        val lines = listOf(line(120), line(140), line(160))
        val shifted = ReaderMath.shiftToPageFrame(lines, shift = 70)
        assertEquals(listOf(50, 70, 90), shifted.map { it.yTop })
        assertEquals(listOf(70, 90, 110), shifted.map { it.yBottom })
    }

    @Test
    fun shiftToPageFrame_zeroOrEmptyIsNoop() {
        assertEquals(emptyList<DrawLine>(), ReaderMath.shiftToPageFrame(emptyList(), shift = 70))
        val lines = listOf(line(120))
        assertEquals(lines, ReaderMath.shiftToPageFrame(lines, shift = 0))
    }

    @Test
    fun shiftToPageFrame_preservesTextFields() {
        val l = line(120, yBottom = 136)
        val shifted = ReaderMath.shiftToPageFrame(listOf(l), shift = 20).single()
        assertEquals(l.text, shifted.text)
        assertEquals(l.range, shifted.range)
        assertEquals(l.fontSizePx, shifted.fontSizePx, 1e-6f)
        assertEquals(l.lineWidthPx, shifted.lineWidthPx)
        assertEquals(100, shifted.yTop)
        assertEquals(116, shifted.yBottom)
    }

    // ---- P4-c2u 点按锚点/行命中 ----

    @Test
    fun pageAnchorY_ignoresBackgroundAndNulls() {
        // 行/图取最小；盒背景不进锚点（只在前两者都缺时兜底），见 PageAnchorTest 的真机回归。
        assertEquals(100, ReaderMath.pageAnchorY(120, 100, null))
        assertEquals(100, ReaderMath.pageAnchorY(120, 100, 90))
        assertEquals(120, ReaderMath.pageAnchorY(120, null, null))
        assertEquals(120, ReaderMath.pageAnchorY(120, null, 90))
        assertEquals(90, ReaderMath.pageAnchorY(null, null, 90))
        assertEquals(null, ReaderMath.pageAnchorY(null, null, null))
    }

    @Test
    fun tapLineAt_hitsLineAndComputesParagraphCoords() {
        val l1 = line(100, 120).copy(xLeft = 10, firstLineIndentPx = 5f)
        val l2 = line(120, 140).copy(xLeft = 10)
        val lines = listOf(l1, l2)
        // 页坐标 y=10 落首行 [0,20)：段落 x = 30-10 = 20（**首行缩进保留在 x 里**，由
        // LineHitTest 交给 Aligner —— 缩进参与 JUSTIFY 拉伸基数），行内 y = 10。
        val hit = ReaderMath.tapLineAt(lines, shift = 100, tapX = 30f, tapY = 10f)
        assertEquals(l1, hit?.first)
        assertEquals(20f, hit?.second ?: Float.NaN, 1e-6f)
        assertEquals(10f, hit?.third ?: Float.NaN, 1e-6f)
        // y=20 是次行起点（含首不含尾）。
        assertEquals(l2, ReaderMath.tapLineAt(lines, shift = 100, tapX = 30f, tapY = 20f)?.first)
    }

    @Test
    fun tapLineAt_picksSideBySideCellByX() {
        // 表格一行：同一 y 上三格并排，每格都是独立的 DrawLine（xLeft / 宽度各不同）。
        // 只按 y 取第一条会永远命中第一格，后面几格点不到（真机「选不到最后一个单元格」）。
        val first = line(0, 20).copy(text = "甲", range = 0..0, xLeft = 0, lineWidthPx = 200)
        val second = line(0, 20).copy(text = "乙", range = 0..0, xLeft = 200, lineWidthPx = 200)
        val third = line(0, 20).copy(text = "丙", range = 0..0, xLeft = 400, lineWidthPx = 200)
        val lines = listOf(first, second, third)

        assertEquals(third, ReaderMath.tapLineAt(lines, 0, 450f, 10f)?.first)
        assertEquals(second, ReaderMath.tapLineAt(lines, 0, 250f, 10f)?.first)
        // 落在格内文字右侧的空白上：仍归这一格（命中侧会把触点贴到行末字）。
        assertEquals(third, ReaderMath.tapLineAt(lines, 0, 580f, 10f)?.first)
        // 落在整行右外侧：取横向最近的最右格。
        assertEquals(third, ReaderMath.tapLineAt(lines, 0, 700f, 10f)?.first)
        // 落在首格左侧：取最近的首格。
        assertEquals(first, ReaderMath.tapLineAt(lines, 0, -30f, 10f)?.first)
    }

    @Test
    fun cellEdgeOffset_clampsOnlyInsideSideBySideRows() {
        // 表格一行并排三格：触点落在格内文字右侧的空白上，贴到该格的行末字。
        val first = line(0, 20).copy(text = "甲", range = 0..0, xLeft = 0, lineWidthPx = 200)
        val second = line(0, 20).copy(text = "乙", range = 0..0, xLeft = 200, lineWidthPx = 200)
        assertEquals(0, cellEdgeOffset(listOf(first, second), first, 180f))
        assertEquals(0, cellEdgeOffset(listOf(first, second), second, -10f))
        // 独占一行的普通段落：右缘外是页边距，不贴边（保持行尾空区不命中）。
        assertEquals(null, cellEdgeOffset(listOf(first), first, 180f))
    }

    @Test
    fun expandTableRowsForEdit_growsOnlyTouchedRowsNotTheWholeTable() {
        // 表格两行 + 尾段：表格区间 100..119，行 100..109 / 110..119，尾段 120..129。
        val row1 = TextEditBlock(
            kind = null,
            startsAtBlockStart = true,
            table = TableRowInfo(emptyList()),
            start = 100,
            endExclusive = 110,
            tableRange = 100..119,
        )
        val row2 = row1.copy(start = 110, endExclusive = 120)
        val para = TextEditBlock(kind = null, startsAtBlockStart = true, start = 120, endExclusive = 130)
        val blocks = listOf(row1, row2, para)

        // 只选中两行里的半截：扩到这两行的整行，不扩到整张表（…119 之外不再长）。
        assertEquals(100 until 120, expandTableRowsForEdit(blocks, 105, 115))
        // 整张表都选上时区间原样（提交侧据此认整表结构修订）。
        assertEquals(100 until 120, expandTableRowsForEdit(blocks, 100, 120))
        // 没碰到表格行：原样返回。
        assertEquals(121 until 125, expandTableRowsForEdit(blocks, 121, 125))
    }

    @Test
    fun tapLineAt_missesGapsAndOutside() {
        val lines = listOf(line(0, 20), line(30, 50))
        assertEquals(null, ReaderMath.tapLineAt(lines, shift = 0, tapX = 10f, tapY = 25f))
        assertEquals(null, ReaderMath.tapLineAt(lines, shift = 0, tapX = 10f, tapY = 60f))
        assertEquals(null, ReaderMath.tapLineAt(lines, shift = 0, tapX = 10f, tapY = -1f))
    }

    @Test
    fun tapLineAt_keepsSignedIndentInParagraphX() {
        // 负缩进（悬挂缩进）同样原样保留：落墨侧 `xs[0] = firstLineIndentPx` 是有符号的，
        // 命中侧一旦钳到 0 就会与墨迹错开一个缩进量。
        val negative = line(0, 20).copy(xLeft = 10, firstLineIndentPx = -3f)
        assertEquals(
            20f,
            ReaderMath.tapLineAt(listOf(negative), shift = 0, tapX = 30f, tapY = 10f)?.second ?: Float.NaN,
            1e-6f,
        )
        val positive = line(0, 20).copy(xLeft = 10, firstLineIndentPx = 40f)
        assertEquals(
            20f,
            ReaderMath.tapLineAt(listOf(positive), shift = 0, tapX = 30f, tapY = 10f)?.second ?: Float.NaN,
            1e-6f,
        )
    }
}