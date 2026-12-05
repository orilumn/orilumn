package orilumn.reader.engine.skia

import kotlinx.serialization.Serializable

/**
 * 一页可视窗口内的盒背景/边框绘制指令（与 [DrawLine]/[PageImage] 同一章节绝对 Y 坐标系，
 * 阅读面做同一平移；顺序即绘制顺序，祖先后代子——父背景永远在子内容之下）。
 *
 * 由盒流 [orilumn.reader.engine.laying.BoxDrawer.drawOnPage] 按页切片产出：跨页撕裂的块已按页
 * 可视带裁剪，推挤到他页的块不再出现。边框已展开成细带矩形，与背景同一填充路径绘制。
 *
 * @property left/right 内容区内水平带（px，border-box 左右缘，与 DrawLine.xLeft 同口径）。
 * @property yTop/yBottom 绝对 Y 带（与 DrawLine 同一坐标系，画布侧同 shift 平移）。
 * @property argb 填充色（packed ARGB Int，hex 解析失败的已在构建侧丢弃）。
 * @property border true = 边框带，false = 背景填充（当前同为填充绘制，保留区分供调试）。
 * @property radii 圆角（px，全零即方形旧路径）。
 * @property alpha 祖先链 opacity 连乘（1 即旧路径）。
 * @property shadow 盒阴影（颜色已解；null 即无）。
 * @property strokeWidthPx 边框环描边宽（>0 即均匀边框圆角环描边；0 即填充带）。
 */
@Serializable
data class PageBackground(
    val left: Int,
    val yTop: Int,
    val yBottom: Int,
    val right: Int,
    val argb: Int,
    val border: Boolean = false,
    val radii: orilumn.reader.engine.css.CornerRadius = orilumn.reader.engine.css.CornerRadius(),
    val alpha: Float = 1f,
    val shadow: orilumn.reader.engine.css.BoxShadow? = null,
    val strokeWidthPx: Float = 0f,
    /** P3-b: 背景图（null＝无图旧路径；`bgSrc` 为章节相对 url，`bgChapterHref` 为解码基准）。 */
    val bgSrc: String? = null,
    val bgChapterHref: String = "",
    val bgRepeat: orilumn.reader.engine.css.BackgroundRepeat = orilumn.reader.engine.css.BackgroundRepeat.REPEAT,
    val bgPosition: orilumn.reader.engine.css.BackgroundPosition = orilumn.reader.engine.css.BackgroundPosition(),
    /** P3-b: `background-size`（auto = 固有尺寸；cover/contain 按页带等比缩放）。 */
    val bgSize: orilumn.reader.engine.css.BackgroundSize = orilumn.reader.engine.css.BackgroundSize(),
    /**
     * P3-b: 背景**定位区**（`background-origin` 解算结果，整盒未裁剪；跨页撕裂仍以整盒原点
     * 平铺）。null = 与本 rect 相同（旧调用方/无图路径）。
     */
    val bgPos: orilumn.reader.engine.laying.BgArea? = null,
    /**
     * P3-b: 背景**绘制区**（`background-clip` 解算结果；底色与背景图都裁在这里）。
     * null = 与本 rect 相同（默认 border-box 的旧路径）。
     */
    val bgClip: orilumn.reader.engine.laying.BgArea? = null,
    /**
     * CSS 2.1 §14.2：根元素背景传播到画布。渲染层把它铺满**整页**（含页边距，页宽 × 页高），
     * 平铺/定位锚点也按整页算，而不是正文行带或 body 的盒宽。
     */
    val pageFill: Boolean = false,
    /**
     * E11：祖先链 `overflow` 裁剪（null = 不裁）；与 [left]/[yTop] 同一坐标系，
     * 渲染层 `save/clipRect/restore` 施加（不做矩形求交，圆角/阴影/平铺原点保持原样）。
     */
    val clip: orilumn.reader.engine.laying.ClipRect? = null,
) {
    /** 背景图解码键（`chapterHref|src`，与宿主图片缓存同口径）。 */
    fun bgKey(): String? = bgSrc?.takeIf { it.isNotBlank() }?.let { "$bgChapterHref|$it" }

    /** 沿 Y 平移（页切片/离屏换算；裁剪区同步平移，漏了即错位）。 */
    fun shiftedBy(dy: Int): PageBackground =
        if (dy == 0) this else copy(
            yTop = yTop + dy,
            yBottom = yBottom + dy,
            // 背景图的两个盒与 yTop/yBottom 同一坐标系（章节绝对 Y），**必须同步平移**：
            // 只移绘制带不移定位区，贴图原点就与盒相差一个 shift，图被盒形裁掉一半（真书
            // 《茅盾文学奖》章首那枚奖章背景只剩底缘一条）。
            bgPos = bgPos?.shifted(dy),
            bgClip = bgClip?.shifted(dy),
            clip = clip?.shifted(dy),
        )

    private fun orilumn.reader.engine.laying.BgArea.shifted(dy: Int): orilumn.reader.engine.laying.BgArea =
        copy(top = top + dy, bottom = bottom + dy)
}

/**
 * 阅读主题对整页底色的取舍（回读层，与绘制模型/分页快照解耦）。
 *
 * 绘制模型（`BoxDrawer.drawOnPage`）总是把 `body` 的底色与背景图一起传播成 [pageFill]，
 * 与主题无关，分页快照因此能跨阅读主题复用。这里再按读者的阅读主题决定是否真的画书的底色：
 *  - [useBookPageColor] = true（阅读主题 = 原书设置）⇒ 原样保留书的 `body` 底色；
 *  - false（读者选了具体阅读主题 / 夜间）⇒ 把 [pageFill] 的填充色清零，让阅读器底色透出来。
 *
 * 背景图（[bgSrc]）不受影响，始终保留；非整页填充（普通盒背景）一律不动。
 */
fun List<PageBackground>.withReaderPageColor(useBookPageColor: Boolean): List<PageBackground> =
    if (useBookPageColor) this
    else map { if (it.pageFill && it.argb != 0) it.copy(argb = 0) else it }
