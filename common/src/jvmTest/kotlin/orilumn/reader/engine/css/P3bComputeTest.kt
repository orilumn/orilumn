package orilumn.reader.engine.css

import orilumn.reader.engine.html.MarkupElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P3-b 计算层 guard：`background-image` url 提取、`background-repeat`、
 * `background-position`、 `background` 简写扫描、HTML `background` 属性下沉。
 */
class P3bComputeTest {

    private fun styles(
        root: MarkupElement,
        author: String,
    ): Map<MarkupElement, ComputedStyle> =
        StyleComputer(rootFontPx = 10f, ua = LightCssParser().parse(""), authorSheets = listOf(LightCssParser().parse(author))).compute(root)

    private fun node(tag: String, attrs: Map<String, String> = emptyMap(), children: List<MarkupElement> = emptyList()): MarkupElement {
        val el = MarkupElement(tag, attrs = attrs, children = children)
        for (c in children) c.parent = el
        return el
    }

    @Test
    fun `image url 提取与 none`() {
        val p = node("p")
        val root = node("body", children = listOf(p))
        val m = styles(root, "p { background-image: url(\"a/b.png\") }")[p]!!
        assertEquals("a/b.png", m.backgroundImageUrl)
        val bare = styles(root, "p { background-image: url(c.png) }")[p]!!
        assertEquals("c.png", bare.backgroundImageUrl)
        val none = styles(root, "p { background-image: none }")[p]!!
        assertNull(none.backgroundImageUrl)
        val off = styles(root, "")[p]!!
        assertNull("默认无图（旧行为）", off.backgroundImageUrl)
        assertEquals(BackgroundRepeat.REPEAT, off.backgroundRepeat)
        assertEquals(BackgroundPosition(), off.backgroundPosition)
    }

    @Test
    fun `repeat 单双值`() {
        val p = node("p")
        val root = node("body", children = listOf(p))
        assertEquals(BackgroundRepeat.REPEAT_X, styles(root, "p { background-repeat: repeat-x }")[p]!!.backgroundRepeat)
        assertEquals(BackgroundRepeat.REPEAT_Y, styles(root, "p { background-repeat: repeat-y }")[p]!!.backgroundRepeat)
        assertEquals(BackgroundRepeat.NO_REPEAT, styles(root, "p { background-repeat: no-repeat }")[p]!!.backgroundRepeat)
        assertEquals(BackgroundRepeat.REPEAT_X, styles(root, "p { background-repeat: repeat no-repeat }")[p]!!.backgroundRepeat)
        assertEquals(BackgroundRepeat.REPEAT_Y, styles(root, "p { background-repeat: no-repeat repeat }")[p]!!.backgroundRepeat)
        assertEquals(BackgroundRepeat.NO_REPEAT, styles(root, "p { background-repeat: no-repeat no-repeat }")[p]!!.backgroundRepeat)
    }

    @Test
    fun `position 关键字与百分比长度`() {
        val p = node("p")
        val root = node("body", children = listOf(p))
        // rootFontPx=10：1em=10px。
        val left = styles(root, "p { background-position: left }")[p]!!.backgroundPosition
        assertEquals(BackgroundPosition(0f, 0.5f, 0f, 0f), left)
        val center = styles(root, "p { background-position: center }")[p]!!.backgroundPosition
        assertEquals(BackgroundPosition(0.5f, 0.5f, 0f, 0f), center)
        val top = styles(root, "p { background-position: top }")[p]!!.backgroundPosition
        assertEquals(BackgroundPosition(0.5f, 0f, 0f, 0f), top)
        val pct = styles(root, "p { background-position: 25% 75% }")[p]!!.backgroundPosition
        assertEquals(0.25f, pct.xPct, 1e-4f)
        assertEquals(0.75f, pct.yPct, 1e-4f)
        val len = styles(root, "p { background-position: 10px 1em }")[p]!!.backgroundPosition
        assertEquals(10f, len.xPx, 1e-4f)
        assertEquals(10f, len.yPx, 1e-4f)
        // 双关键字换序自动归轴。
        val swapped = styles(root, "p { background-position: top left }")[p]!!.backgroundPosition
        assertEquals(BackgroundPosition(0f, 0f, 0f, 0f), swapped)
    }

    @Test
    fun `background 简写组合与颜色共存`() {
        val p = node("p")
        val root = node("body", children = listOf(p))
        val m = styles(root, "p { background: url(t.png) no-repeat center #112233 }")[p]!!
        assertEquals("t.png", m.backgroundImageUrl)
        assertEquals(BackgroundRepeat.NO_REPEAT, m.backgroundRepeat)
        assertEquals(BackgroundPosition(0.5f, 0.5f, 0f, 0f), m.backgroundPosition)
        assertEquals("#ff112233", m.backgroundColorHex)
        // 单属性优先于简写。
        val over = styles(root, "p { background: url(t.png); background-repeat: repeat-x }")[p]!!
        assertEquals("t.png", over.backgroundImageUrl)
        assertEquals(BackgroundRepeat.REPEAT_X, over.backgroundRepeat)
    }

    @Test
    fun `HTML background 属性下沉`() {
        val div = node("div", attrs = mapOf("background" to "bg.png"))
        val root = node("body", children = listOf(div))
        val m = styles(root, "")[div]!!
        assertEquals("bg.png", m.backgroundImageUrl)
        // CSS 恒胜表示层。
        val win = styles(root, "div { background-image: url(css.png) }")[div]!!
        assertEquals("css.png", win.backgroundImageUrl)
    }

    @Test
    fun `body background 属性保留下沉`() {
        val body = node("body", attrs = mapOf("background" to "body-bg.png"))
        val m = styles(body, "")[body]!!
        assertEquals("body-bg.png", m.backgroundImageUrl)
    }

    @Test
    fun `html background feeds the body page fill when body has none`() {
        // CSS 2.1 §14.2：树以 body 为根，html 不建盒；body 没写背景时用 html 的整页背景。
        val p = node("p")
        val root = node("body", children = listOf(p))
        val m = styles(root, "html { background: url(page.png) no-repeat center #112233 }")[root]!!
        assertEquals("page.png", m.backgroundImageUrl)
        assertEquals(BackgroundRepeat.NO_REPEAT, m.backgroundRepeat)
        assertEquals("#ff112233", m.backgroundColorHex)

        // body 自己写了任一背景 ⇒ 维持 body（不拼接两步）。
        val bodyOwn = styles(root, "html { background-color:#111111 } body { background-color:#222222 }")[root]!!
        assertEquals("#ff222222", bodyOwn.backgroundColorHex)
        assertNull(bodyOwn.backgroundImageUrl)
    }

    @Test
    fun `html root selectors and attributes feed the page fill`() {
        // `:root` / `html.class` 与内联 style 都能命中虚拟 html。
        val p1 = node("p")
        val root = node("body", children = listOf(p1))
        val viaRoot = styles(root, ":root { background-color: #334455 }")[root]!!
        assertEquals("#ff334455", viaRoot.backgroundColorHex)

        val p2 = node("p")
        val styled = MarkupElement(
            "body",
            children = listOf(p2),
            htmlAttrs = mapOf("class" to "cover", "style" to "background-color:#667788"),
        ).also { p2.parent = it }
        assertEquals("#ff667788", styles(styled, ".cover { background-color:#aabbcc }")[styled]!!.backgroundColorHex)

        // 表示属性 `bgcolor` 同样下沉。
        val p3 = node("p")
        val bgcolor = MarkupElement(
            "body",
            children = listOf(p3),
            htmlAttrs = mapOf("bgcolor" to "#123456"),
        ).also { p3.parent = it }
        assertEquals("#ff123456", styles(bgcolor, "")[bgcolor]!!.backgroundColorHex)
    }

    @Test
    fun `html color and legacy text attribute reach body when body declares none`() {
        // `color` 是继承属性：html 上写的文字色本该落到 body，树断在 body 处，故补上。
        val p1 = node("p")
        val root = node("body", children = listOf(p1))
        assertEquals("#ffff0000", styles(root, "html { color: #ff0000 }")[root]!!.colorHex)
        // body 自己声明了 color ⇒ 书的 body 值胜出（不叠两层）。
        assertEquals(
            "#ff00ff00",
            styles(root, "html { color:#ff0000 } body { color:#00ff00 }")[root]!!.colorHex,
        )
        // HTML4 遗留 `<body text="…">` 直透为 color。
        val p2 = node("p")
        val legacy = node("body", attrs = mapOf("text" to "#0000ff"), children = listOf(p2))
        assertEquals("#ff0000ff", styles(legacy, "")[legacy]!!.colorHex)
        // html 上的 text 属性同样参与（老 EPUB2 会把整页底色/字色写在外层）。
        val p3 = node("p")
        val viaHtml = MarkupElement(
            "body",
            children = listOf(p3),
            htmlAttrs = mapOf("text" to "#008800"),
        ).also { p3.parent = it }
        assertEquals("#ff008800", styles(viaHtml, "")[viaHtml]!!.colorHex)
    }

    @Test
    fun `background-size 关键字与百分比长度`() {
        val p = node("p")
        val root = node("body", children = listOf(p))
        // 根字号 10px：1em = 10px。
        assertEquals(BackgroundSize(mode = BackgroundSizeMode.COVER), styles(root, "p { background-size: cover }")[p]!!.backgroundSize)
        assertEquals(BackgroundSize(mode = BackgroundSizeMode.CONTAIN), styles(root, "p { background-size: contain }")[p]!!.backgroundSize)
        assertEquals(BackgroundSize(), styles(root, "p { background-size: auto }")[p]!!.backgroundSize)
        // 单值 = 宽，高 auto。
        assertEquals(BackgroundSize(widthPct = 1f), styles(root, "p { background-size: 100% }")[p]!!.backgroundSize)
        assertEquals(BackgroundSize(widthPct = 0.6f), styles(root, "p { background-size: 60% auto }")[p]!!.backgroundSize)
        assertEquals(BackgroundSize(widthPx = 130f), styles(root, "p { background-size: 130px auto }")[p]!!.backgroundSize)
        // 两轴显式。
        assertEquals(BackgroundSize(widthPx = 10f, heightPx = 10f), styles(root, "p { background-size: 1em 1em }")[p]!!.backgroundSize)
        // 非法 token 整条丢弃（浏览器 fail-closed）。
        assertEquals(BackgroundSize(), styles(root, "p { background-size: cover 10px 20px }")[p]!!.backgroundSize)
        assertEquals(BackgroundSize(), styles(root, "p { background-size: big }")[p]!!.backgroundSize)
    }

    @Test
    fun `background-origin 与 background-clip 初值与长属性`() {
        val p = node("p")
        val root = node("body", children = listOf(p))
        // 规范初值：origin = padding-box（定位区）、clip = border-box（绘制区）。
        val init = styles(root, "")[p]!!
        assertEquals(BackgroundBox.PADDING, init.backgroundOrigin)
        assertEquals(BackgroundBox.BORDER, init.backgroundClip)
        assertEquals(BackgroundBox.CONTENT, styles(root, "p { background-origin: content-box }")[p]!!.backgroundOrigin)
        assertEquals(BackgroundBox.PADDING, styles(root, "p { background-clip: padding-box }")[p]!!.backgroundClip)
        assertEquals(BackgroundBox.BORDER, styles(root, "p { background-clip: border-box }")[p]!!.backgroundClip)
        // `text` 不在范围 ⇒ 按初值（不把整条丢掉，避免连带丢其它层）。
        assertEquals(BackgroundBox.BORDER, styles(root, "p { background-clip: text }")[p]!!.backgroundClip)
    }

    @Test
    fun `background 简写的 position 斜杠 size 与 box 关键字`() {
        val p = node("p")
        val root = node("body", children = listOf(p))
        // `position / size`：斜杠后的 1–2 个 token 是 background-size（此前整条忽略）。
        val sized = styles(root, "p { background: url(t.png) no-repeat right bottom / contain }")[p]!!
        assertEquals("t.png", sized.backgroundImageUrl)
        assertEquals(BackgroundRepeat.NO_REPEAT, sized.backgroundRepeat)
        assertEquals(BackgroundPosition(1f, 1f, 0f, 0f), sized.backgroundPosition)
        assertEquals(BackgroundSize(mode = BackgroundSizeMode.CONTAIN), sized.backgroundSize)
        // 无空格写法 `center/cover`：斜杠前的 center 是定位，斜杠后的 cover 是尺寸。
        val tight = styles(root, "p { background: url(t.png) center/cover }")[p]!!
        assertEquals(BackgroundPosition(0.5f, 0.5f, 0f, 0f), tight.backgroundPosition)
        assertEquals(BackgroundSize(mode = BackgroundSizeMode.COVER), tight.backgroundSize)
        // `<box>`：首个 = origin，次个 = clip；只给一个时两者同值（规范 §2.10）。
        val one = styles(root, "p { background: url(t.png) content-box }")[p]!!
        assertEquals(BackgroundBox.CONTENT, one.backgroundOrigin)
        assertEquals(BackgroundBox.CONTENT, one.backgroundClip)
        val two = styles(root, "p { background: url(t.png) padding-box content-box }")[p]!!
        assertEquals(BackgroundBox.PADDING, two.backgroundOrigin)
        assertEquals(BackgroundBox.CONTENT, two.backgroundClip)
        // 长属性优先于简写。
        val over = styles(root, "p { background: url(t.png) content-box; background-clip: border-box }")[p]!!
        assertEquals(BackgroundBox.CONTENT, over.backgroundOrigin)
        assertEquals(BackgroundBox.BORDER, over.backgroundClip)
    }

    @Test
    fun `position 三值与四值写法（边 + 偏移）`() {
        val p = node("p")
        val root = node("body", children = listOf(p))
        // 根字号 10px：1em = 10px。偏移相对所给边（right/bottom 为负号）。
        assertEquals(
            BackgroundPosition(1f, 1f, -10f, -20f),
            styles(root, "p { background-position: right 10px bottom 20px }")[p]!!.backgroundPosition,
        )
        // 百分比偏移相对盒宽/盒高，不是 box−image。
        assertEquals(
            BackgroundPosition(0f, 0f, 0f, 0f, 0.1f, 0f),
            styles(root, "p { background-position: left 10% top }")[p]!!.backgroundPosition,
        )
        // 三值：缺的轴回 center。
        assertEquals(
            BackgroundPosition(1f, 0.5f, -10f, 0f),
            styles(root, "p { background-position: right 10px center }")[p]!!.backgroundPosition,
        )
        // 语法不成立（长度开头）⇒ 交回两值解析（此处 10px = x，top = y）。
        assertEquals(
            BackgroundPosition(0f, 0f, 10f, 0f),
            styles(root, "p { background-position: 10px top }")[p]!!.backgroundPosition,
        )
    }
}
