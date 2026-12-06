package orilumn.reader.engine.skia

import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.FloatSide
import orilumn.reader.engine.css.TextAlign
import kotlin.math.roundToInt

/**
 * 替换叶（`<img>`）的**水平落点偏移**：叶内容盒左缘 → 图片内容左缘。
 *
 * ## 为什么取图几何这一层要自己补
 *
 * 盒流给替换叶的几何只有「内容盒左缘 + 内容宽」，叶自身**恒占满内容宽**
 * （`NormalFlowLayout.buildBoxTree` 的非浮动分支：`boxLeft = left, boxW = contentW`），
 * 图片画多宽、贴哪一侧是取几何时才定的。于是 `text-align` 对**行内级**替换元的作用
 * （CSS 2.1 §16.2：图片是行内内容，`.centered { text-align: center }` 里应当居中）在
 * 盒流里没有任何落点，只能在这里补 —— 与文字行的对齐同属「行内内容怎么摆」，
 * 归渲染/取几何层，不进样式层叠（本书的 `text-align` 已被正确继承到 `<img>` 上，见
 * `ComputedStyle.textAlign`，缺的只是用它）。
 *
 * 真书现场：`<p class="centered"><img style="width:10em"/></p>` 被提升成独图叶后整幅贴版心
 * 左边，而同段的图注（`<h3 class="centered">`）正常居中。
 *
 * ## 两类对齐，互斥
 *
 * - **行内级**（默认）：听 `text-align`（`CENTER` / `RIGHT`）；`LEFT` / `JUSTIFY` 不动。
 *   行内盒上的 `margin: auto` 按 CSS 不计，故不参与。
 * - **块级**（`display: block`）：`text-align` 对块盒无效，只认 `margin-left/right: auto`
 *   （CSS 2.1 §10.3.3：剩余空间进 auto 边），与既有行为一致。
 * - 浮动图恒 0（左右落位已由 `FloatPending` 决定）。
 *
 * 居中基准是图片的**边框盒**：`usedW` 是内容宽，横向 border/padding 由调用方的 `baseX`
 * 先加上（`contentLeft + border.left + padding.left`），故剩余空间要扣掉两边合计。
 *
 * @param leafW 叶自身 border-box 宽（= 包含块内容宽；替换叶恒占满，见 `boxW = contentW`）。
 *   **不要**传 `innerBreakWidth` 的结果 —— 那已经扣掉了图片自己的边，再扣一次会左偏。
 * @param usedW 图片内容宽（`replacedUsedSize` 的第一项）。
 * @return 在 `contentLeft + border.left + padding.left` 之上再加的横向偏移（≥ 0；放不下即 0）。
 */
internal fun replacedImageInsetX(style: ComputedStyle, leafW: Int, usedW: Int): Int {
    if (style.floatSide != FloatSide.NONE) return 0
    val imgBorderBoxW = usedW + (style.border.horizontal + style.padding.horizontal).roundToInt()
    val spare = leafW - imgBorderBoxW
    if (spare <= 0) return 0
    return if (style.displayBlock) {
        when {
            style.marginLeftAuto && style.marginRightAuto -> spare / 2
            style.marginLeftAuto -> spare
            else -> 0
        }
    } else {
        when (style.textAlign) {
            TextAlign.CENTER -> spare / 2
            TextAlign.RIGHT -> spare
            else -> 0
        }
    }
}
