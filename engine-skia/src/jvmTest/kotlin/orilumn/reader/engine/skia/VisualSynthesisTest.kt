package orilumn.reader.engine.skia

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color
import org.jetbrains.skia.FontSlant
import org.jetbrains.skia.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * **视觉模拟（合成粗体 / 合成斜体）**（渲染层·字体能力）。
 *
 * ## 这锁守的是哪条用户可见的行为
 *
 * 书里声明了 `font-style: italic` / `font-weight: bold`，级联也确实让它赢了 —— 但**中文字体
 * 几乎一个斜体面都没有**（思源黑体 / 思源宋体 / Noto Sans SC / 阿里巴巴普惠体 3.0 实测均 0 个
 * Italic 面），单字重字体更是满书架都是。于是长期断裂的是「**声明赢了、字形没变**」。
 *
 * 这不是层叠问题（声明从来没丢过），是**字体能力**问题。补法与浏览器一致（CSS
 * `font-synthesis: weight style`）：设备画不出就合成。
 *
 * ## 三条必须钉死的不变式
 *
 * 1. **不双重合成**：真有粗体面/斜体面时**绝不**补（否则真斜体被再斜一次）。
 * 2. **零几何影响**：`isEmboldened` 与基线剪切都**不改水平 advance、不改基线** ⇒ 断行与分页
 *    完全不动，也无需为此触发重排。这是「选合成而不是改字形/改度量」的根本理由。
 * 3. **判据必须是「实到那张面」**，不是请求值 —— 否则会把「族里没有那个面」误判成「有」。
 *
 * ## 实测依据（不是 Skia 语义推测）
 *
 * - `Typeface.fontStyle` 读回的是**真实面**：单面族请求 `700/ITALIC` ⇒ 读回 `400/UPRIGHT`。
 * - `Font.isEmboldened` 使墨量 +18.5%（8105 → 9616 px）而 **advance 逐值不变**（263.552 前后同值）。
 * - `Canvas.skew(a, b)` = `x' = x + a·y`、`y' = y + b·x`（**第一个参数**才是 x-by-y 系数）；
 *   画布 y 向下 ⇒ 字顶右倾必须 `a < 0`（Arial 80px 字顶 x：直立 61 / +0.203→49 反斜 / −0.203→72 正斜）。
 * - `Canvas.skew` 在基线处：基线行不动、字顶右移；切在原点则整行平移 |shear|×baseY ≈ 24px。
 */
class VisualSynthesisTest {

    // ---- ① 决策纯函数：阈值取自 CSS 惯例，可直接断言 ----

    @Test
    fun `embolden only when requested is clearly bolder than the face we got`() {
        val up = FontSlant.UPRIGHT
        val f = SkParagraphFactory::synthesisFor
        // 缺面：请求 700 只拿到 400 ⇒ 补。
        assertTrue(f(400, up, 700, false).embolden)
        assertTrue(f(400, up, 600, false).embolden)
        // 正常匹配：500 落到 400 是 CSS 惯例，**不是缺面** ⇒ 不补（否则每个只装 Regular 的族都被糊粗）。
        assertFalse(f(400, up, 500, false).embolden)
        // 缺口未达 EMBOLDEN_MIN_GAP：请求 700 拿到 600，差 100 ⇒ 不补。
        assertFalse(f(600, up, 700, false).embolden)
        // 实到面比请求更粗（请求 600 落到 Black）⇒ 再补就是画蛇添足。
        assertFalse(f(1000, up, 600, false).embolden)
        // 请求本来就轻 ⇒ 永不补。
        assertFalse(f(1000, up, 400, false).embolden)
    }

    @Test
    fun `oblique only when the face we got is not actually italic`() {
        val f = SkParagraphFactory::synthesisFor
        // 要斜体、面是正体 ⇒ 补。
        assertTrue(f(400, FontSlant.UPRIGHT, 400, true).oblique)
        // 要斜体、面**本身就是**斜体面 ⇒ 绝不补（否则双重倾斜）。
        assertFalse(f(400, FontSlant.ITALIC, 400, true).oblique)
        // 不要斜体 ⇒ 永不补。
        assertFalse(f(400, FontSlant.ITALIC, 400, false).oblique)
        assertFalse(f(400, FontSlant.UPRIGHT, 700, false).oblique)
    }

    @Test
    fun `weight and style are decided independently and can both fire`() {
        // 粗 + 斜 都缺 ⇒ 两个都补（规格已拍板：粗斜都合成）。
        val both = SkParagraphFactory.synthesisFor(400, FontSlant.UPRIGHT, 700, true)
        assertTrue(both.embolden)
        assertTrue(both.oblique)
        assertFalse(both.none)
        // 族里有真斜体面 ⇒ 只补粗。
        val wOnly = SkParagraphFactory.synthesisFor(400, FontSlant.ITALIC, 700, true)
        assertTrue(wOnly.embolden)
        assertFalse(wOnly.oblique)
        assertEquals(SkParagraphFactory.FontSynthesis.NONE, SkParagraphFactory.FontSynthesis())
    }

    // ---- ③ 不变式 2：合成零几何影响（量与画都不动） ----

    /**
     * 方向锁（**独立于实现**）：skiko `Canvas.skew(a, b)` = `x' = x + a·y`、`y' = y + b·x`，
     * 画布 y 向下 ⇒ 字顶右倾必须 `a < 0`。若有人把常量符号改回正，这条立刻红。
     *
     * 判据用「矩形在 y=100 处被推到哪里」这种与文字无关的裸几何，不受字形影响。
     */
    @Test
    fun `skew first arg is the x-by-y coefficient so a forward slant needs a negative value`() {
        fun xOf(sx: Float): Int {
            val bmp = Bitmap()
            bmp.allocN32Pixels(300, 300, true)
            val c = Canvas(bmp)
            c.clear(Color.WHITE)
            c.skew(sx, 0f)
            c.drawRect(org.jetbrains.skia.Rect.makeXYWH(100f, 100f, 4f, 4f), Paint().apply { color = Color.BLACK })
            val px = requireNotNull(bmp.peekPixels())
            for (x in 0 until bmp.width) for (y in 0 until bmp.height) {
                if (px.getColor(x, y) != Color.WHITE) return x
            }
            return -1
        }
        // 容差 1px：栅格化有进位（实测 0.25 正向恰为 125、负向 74 而非 75）。
        assertTrue("skew(0.25,0) 应把 x 推到 ≈100+0.25*100=125（实测 ${xOf(0.25f)}）", abs(xOf(0.25f) - 125) <= 1)
        assertTrue("skew(-0.25,0) 应把 x 推到 ≈100-0.25*100=75（实测 ${xOf(-0.25f)}）", abs(xOf(-0.25f) - 75) <= 1)
        assertTrue(
            "合成斜体常量必须为负，否则是反斜（第一版就是这个 bug）",
            SkParagraphFactory.SYNTHETIC_OBLIQUE_SHEAR < 0f,
        )
    }

    // ---- ⑤ 边界：不许有人把合成偷偷改成改级联结果 ----

    @Test
    fun `synthesis does not touch the cascade output`() {
        // 合成是「设备画不画得出」的答案，不是对级联结论的改写：同一请求恒得同一决策（纯函数）。
        assertEquals(
            SkParagraphFactory.synthesisFor(400, FontSlant.UPRIGHT, 700, true),
            SkParagraphFactory.synthesisFor(400, FontSlant.UPRIGHT, 700, true),
        )
        // 映射本身仍是一一对应（上一轮「渲染层不许私自改字重」的锁不许被回退）。
        assertEquals(700, SkParagraphFactory.runFontStyle(700, true).weight)
        assertEquals(FontSlant.ITALIC, SkParagraphFactory.runFontStyle(400, true).slant)
    }
}