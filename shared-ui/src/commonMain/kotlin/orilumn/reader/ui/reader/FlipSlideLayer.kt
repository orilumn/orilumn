package orilumn.reader.ui.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import orilumn.reader.io.Logger
import orilumn.reader.ui.reader.curl.CurlPageImages

/**
 * 一次翻页会话里滑动层的**帧间隔**统计（用户层·诊断）。
 *
 * 为什么量间隔、不量绘制耗时（`curl/CurlPerf` 量的是后者）：5K 全屏的掉帧是「每帧要传的纹理
 * 撑爆 GPU 缓存」，主线程录制绘制指令本身并不慢 —— 只量绘制耗时看不出问题，只有相邻两帧
 * 绘制之间的间隔是真的（判据与实测见 `docs/桌面翻页动画性能整改-实施方案.md` §9.5）。
 *
 * 只在**贴整页快照**的那些帧上打点（见 [FlipSlideLayer] 的 Canvas），翻完落一行；小页面照旧
 * 平移到屏幕坐标，没有值得测的间隔，因此不会落日志。
 */
private class FlipSlidePerf {
    private var last = 0L
    private var frames = 0
    private var totalNanos = 0L
    private var maxNanos = 0L
    private val samples = FloatArray(MAX_SAMPLES)
    private var sampleCount = 0

    /** 本会话每帧**录制绘制指令**的耗时（不含 GPU 填率），见 [addDraw]。 */
    private var drawNanosTotal = 0L
    private var drawNanosMax = 0L

    fun tick() {
        val now = System.nanoTime()
        val gap = now - last
        last = now
        // 首帧（`last` 还是 0）与空闲之后的一帧都不算间隔：只重新起点，顺带把上一场没落盘的
        // 样本落一行（正常在会话结束时已经落过，这里是兜底）。
        if (gap > IDLE_GAP_NANOS) {
            flush()
            return
        }
        frames++
        totalNanos += gap
        if (gap > maxNanos) maxNanos = gap
        if (sampleCount < MAX_SAMPLES) samples[sampleCount++] = gap / 1_000_000f
    }

    /** 记一帧贴快照的 CPU 录制耗时（与 [tick] 的帧间隔对照：间隔大、CPU 小 ⇒ GPU/合成受限）。 */
    fun addDraw(nanos: Long) {
        drawNanosTotal += nanos
        if (nanos > drawNanosMax) drawNanosMax = nanos
    }

    /** 会话结束：整场汇总落一行，然后清零（`last` 不动，见 [tick]）。 */
    fun flush() {
        if (frames == 0) return
        val sorted = samples.copyOf(sampleCount).apply { sort() }
        fun at(q: Float): Float =
            if (sorted.isEmpty()) 0f else sorted[((sorted.size - 1) * q).toInt()]
        Logger.d(
            "Orilumn.SLIDE",
            "snap frames=$frames avg=${fmt(totalNanos / 1_000_000f / frames)} " +
                "p50=${fmt(at(0.5f))} p90=${fmt(at(0.9f))} max=${fmt(maxNanos / 1_000_000f)} " +
                "cpu=${fmt(drawNanosTotal / 1_000_000f / frames)}" +
                "(max=${fmt(drawNanosMax / 1_000_000f)})",
        )
        frames = 0
        totalNanos = 0L
        maxNanos = 0L
        sampleCount = 0
        drawNanosTotal = 0L
        drawNanosMax = 0L
    }

    private fun fmt(ms: Float): String = (kotlin.math.round(ms * 10f) / 10f).toString()

    private companion object {
        /** 抽样上限：60fps 下够 10 秒，翻页会话远用不到这么多帧。 */
        const val MAX_SAMPLES = 600

        /** 超过这个间隔就当「不是同一次翻页的连续两帧」（空闲动画结束后的一帧）。 */
        const val IDLE_GAP_NANOS = 300_000_000L
    }
}

/**
 * 大页面滑动动画要贴的两张**整页快照**（页栅格 + 覆盖层已经合成一张不透明图）+ 它们的几何。
 *
 * 材料与卷曲同源（见 `curl/CurlPageBake`），只是搬运方式不同：卷曲拿去贴在弯曲的纸上，
 * 滑动整张平移。两张整页图是关键：没有它，5K 全屏下每帧要过 GPU 的是两张页栅格 +
 * 两张覆盖层 ≈ 212MB，填充量远超纹理缓存预算（见
 * `docs/桌面翻页动画性能整改-实施方案.md` §9.5、§9.9）。
 *
 * 纹理在**页槽**（[FlipSlideLayer] 的 `currentImages` / `targetImages`）里：页槽画出来时
 * 顺手发布，没有第二条截图通道；烤图缓存也归它们（每个槽一份，翻完由 [FlipSlideLayer] 清掉）。
 */
class FlipSlideSheets(
    internal val pageHeightPx: Float,
    /** 纸色（烤图的底：整页图必须不透明，见 [CurlPageImages.bake]）。 */
    internal val paperArgb: Int,
    /** 两张页栅格在页坐标里的左上角（正文 = 版心、封面 = 0，见 `FlipCurlLayer` 同名参数）。 */
    internal val currentTex: Offset,
    internal val targetTex: Offset,
)

/**
 * P1 L1 整幅滑动层（用户层）：把「当前页」与「目标页」两张画布并排，按 progress 整幅平移。
 *
 * 为什么单独一层：`ReaderScreen` 已经够长了（手势 + 落位 + 栏 + 面板都在里面），
 * 而双页几何只有一处关心——两页的偏移量。把偏移算式收在这里，翻页数学将来换成
 * 卷曲（P3）时只改这一个 composable，外层不动。
 *
 * 几何（progress 已由 [FlipSession] 归一：正 = 朝目标页翻了这么多页）：
 * ```
 *   当前页 x = -progress * shift          // shift = pageW * direction
 *   目标页 x = (1 - progress) * shift
 * ```
 * 即「下一页」时：当前页从 0 滑到 -pageW（向左出屏），目标页**从右侧 +pageW 屏外**
 * 随它一起向左滑进 0——像粘在当前页右侧一样。上一页（direction=-1）自动镜像。
 *
 * 目标页的符号写反会得到「从左边滑入」的错误观感，且 progress=0 那一刻它已经在
 * 左屏外 ⇒ 静止时若目标页恰好有内容会露出一条。是那种一眼就看出不对、但不会崩的错。
 *
 * [target] 为 null（落位/等图未完成、引擎说没有相邻页）时**只画当前页且保持不动**。
 *
 * 注意是「不动」不是「当前页独自平移」：平移必须有另一页填坑，单页平移会把
 * 身后的阅读面底色露出来，观感是「先拉出一个空白页」。翻页动画的前提是**相邻
 * 两页都就绪**，未就绪时调用方（`ReaderScreen.updateSlide`）也不采纳手指位移，
 * 两边合力保证这一帧画面完全静止。目标页就绪后手指仍在屏幕上，动画无缝接上。
 *
 * ## 为什么目标槽「恒在」而不是 `if (target != null)` 包起来
 *
 * 早先这里按 target 有无**增删**目标槽。代价是整个 `FlipSlideLayer` 的组合结构在
 * 「起手（无 target）→ 落位（有 target）→ 收尾（无 target）」之间来回变，而
 * `ReaderPageCanvas` 内部的 `rememberReaderPageRenderer()`（多页位图缓存的宿主）
 * 是**按组合位置**remember 的：结构一变，渲染器连同整池页位图一起被丢弃重建。
 * 于是一次翻页要重建 3～5 轮，每轮 current/target 各做一次**整页栅格**
 * （真机日志：每次 87ms、`hit=false`、`pool` 恒为 1）——用户看到的就是
 * 「滑一点点、卡一下、目标页冒出来、才能继续滑」。
 *
 * 现在目标槽恒在、target 为 null 时**画空**（空 Box 零成本），组合结构稳定，
 * 渲染器跨整个翻页会话存活 ⇒ 当前页位图始终命中，只目标页首现栅格一次。
 *
 * ## progress 为什么是 `() -> Float` 而不是 `Float`（每帧重组 / 每帧重栅的根因）
 *
 * 早先形参是 `Float`，调用方在组合里读 `ctl.progress.value` 再喂进来。于是
 * **动画期间每一帧 progress 一变，整个阅读面组合作用域就重组一次**：`ReaderPageCanvas`
 * 的形参含 `List<DrawLine>` 这类不稳定集合 ⇒ 不可跳过 ⇒ 两个画布每帧重新组合，
 * `Canvas { }` 的 draw lambda 是新实例 ⇒ 绘制节点失效、**每帧重走 `drawLines`**：
 * 指纹深比较（逐行 data class 相等）+ 位图重贴 + 每帧一条 `SkiaBridge` 日志。
 * 一帧的 CPU 开销就落在这个数量级，和 moon+/多看的「onDraw 贴两张已缓存位图」差出一档。
 *
 * 改成传闭包后，`progress()` 只在 `graphicsLayer { }` 的 **draw 相位**被读：Compose 会
 * 把这次读登记成「层属性依赖」，progress 变化只刷新两张页的平移量，**不触发重组、
 * 不重走 Canvas 绘制**——动画期间只剩 GPU 平移两张已缓存的页位图。
 *
 * 语义不变（调用方闭包内仍含 `slideActive` 守卫）：动画关闭 / 无会话时 progress()
 * 返回 0，画面静止。
 *
 * ## 大页面为什么改贴快照（[sheets] 非 null）
 *
 * 上面那条「只剩 GPU 平移两张已缓存的页位图」只在小页面成立。5K 全屏时每帧要过 GPU 的
 * 是两张页栅格（各约 50MB）+ 两张覆盖层（各约 56MB）≈ 212MB，超出 Skia 的纹理缓存预算，
 * **每帧都被逐出再重传**，一帧 120～170ms（实测日志 `Orilumn.SLIDE`）。这正是读者报的
 * 「全屏翻页卡、窗口放大反而顺」。
 *
 * 有 [sheets] 时两个槽只发布纹理、不再画到屏幕（`drawWithContent` 跳过，见
 * `FlipCurlLayer` 的同名做法），改由本层贴两张**已合成好的整页图**（5K 各约 46MiB，约 0.904）
 * 并平移——与卷曲走同一套材料，只是不做弯曲。组合结构、渲染器、页位图池一概不动。
 */
@Composable
fun FlipSlideLayer(
    direction: Int,
    progress: () -> Float,
    pageWidthPx: Float,
    modifier: Modifier = Modifier,
    target: (@Composable () -> Unit)? = null,
    current: @Composable () -> Unit,
    /** 两个页槽发布的纹理（烤整页快照 + 翻页结束清理，见 [FlipSlideSheets]）。 */
    currentImages: CurlPageImages,
    targetImages: CurlPageImages,
    /** 整页快照（大页面）：非 null 时两个槽只发布、不画，改贴两张平移的整页图。 */
    sheets: FlipSlideSheets? = null,
    /** 本次翻页是否还在飞：会话一结束就把烤图丢掉。 */
    active: () -> Boolean,
) {
    val shift = pageWidthPx * direction
    val perf = remember { FlipSlidePerf() }
    Box(modifier = modifier) {
        // 快照模式下两个槽只发布纹理、不落笔（5K 下这一笔是每帧 106MB 的纹理上传）。
        val covered = sheets != null
        // 读 progress() 的位置是关键：写在 graphicsLayer 的 lambda 里 = draw 相位读，
        // 快照依赖挂在层上而非组合作用域（见本函数 KDoc）。
        //
        // 目标槽的 Box **恒在**（哪怕 target 为 null）：组合结构一变，页槽里的渲染器与
        // 位图池会跟着重建（见上面「目标槽恒在」那一段）。
        Box(
            Modifier.fillMaxSize()
                .graphicsLayer { if (!covered) translationX = (1f - progress()) * shift }
                .drawWithContent { if (!covered) drawContent() },
        ) {
            target?.invoke()
        }
        Box(
            Modifier.fillMaxSize()
                .graphicsLayer { if (!covered) translationX = -progress() * shift }
                .drawWithContent { if (!covered) drawContent() },
        ) {
            current()
        }
        // 这一层**恒在**（哪怕不贴快照）：会话一结束时要有地方把上一次的烤图丢掉。
        Canvas(Modifier.fillMaxSize()) {
            if (!active()) {
                // 一张 5K 整页快照约 46MiB，只服务这一次翻页，翻完立刻丢（见 CurlPageBake.clear）。
                perf.flush()
                currentImages.bake.clear()
                targetImages.bake.clear()
                return@Canvas
            }
            val live = sheets ?: return@Canvas
            perf.tick()
            val t0 = System.nanoTime()
            val p = progress()
            // 先目标页（在下）、再当前页（在上），与两个槽同序。
            drawSlideSheet(pageWidthPx, live, targetImages, live.targetTex, (1f - p) * shift)
            drawSlideSheet(pageWidthPx, live, currentImages, live.currentTex, -p * shift)
            perf.addDraw(System.nanoTime() - t0)
        }
    }
}

/**
 * 贴一张整页快照并整体平移 [dx]。
 *
 * 快照本身不透明（纸色 + 页栅格 + 覆盖层已合成，见 `curl/CurlPageBake`），这里不再垫纸色：
 * 多垫一层反而会在快照边上压出一条接缝（与 `Curl3D.drawBakedPage` 同口径）。
 *
 * 只画**落在画布里的那一条**：两张整页图互为前后景，合起来正好盖满一屏，各画满一遍等于把
 * 每帧的填率翻倍（5K 全屏 2×14.7MP）。裁掉看不见的部分只是省填充，画面一个像素都不变。
 *
 * [CurlPageImages.page] 为空时什么也不画：调用方（`ReaderScreen`）只在两个槽都发布过纹理时
 * 才启用快照，正常情况下走不到这里。
 */
private fun DrawScope.drawSlideSheet(
    pageWidthPx: Float,
    sheets: FlipSlideSheets,
    images: CurlPageImages,
    tex: Offset,
    dx: Float,
) {
    val fullHeight = size.height
    val left = dx.coerceAtLeast(0f)
    val right = (dx + pageWidthPx).coerceAtMost(size.width)
    if (right <= left) return
    // 两张带的边界按 1px 重叠：当前页后画、压在上面，多盖 1px 不会露缝。
    clipRect(
        left = (left - 1f).coerceAtLeast(0f),
        top = 0f,
        right = (right + 1f).coerceAtMost(size.width),
        bottom = fullHeight,
    ) {
        val baked = images.bake.textureOf(
            images = images,
            pageW = pageWidthPx,
            pageH = sheets.pageHeightPx,
            paperArgb = sheets.paperArgb,
            texLeft = tex.x,
            texTop = tex.y,
        ) ?: return@clipRect
        drawRasterCached(
            cache = images.pageRaster,
            texture = baked.texture,
            topLeft = Offset(dx, 0f),
            dstScale = 1f / baked.uvScale,
        )
    }
}
