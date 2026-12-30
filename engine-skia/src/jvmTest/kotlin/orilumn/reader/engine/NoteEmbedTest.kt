package orilumn.reader.engine

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.css.ComputedStyle
import orilumn.reader.engine.css.TextDecoration
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批注嵌入的**映射与样式契约**（`docs/批注嵌入段落-实施方案.md` §2.2/§3.2/§8）。
 *
 * ## 锁什么
 *
 * 1. **插入表**：`rendered → display` 是分段平移；点在批注内部钳回锚点；往返一致；
 *    区间起点/末端对「锚在端点上的批注」归属正确（起点不吞掉相邻批注、末端不含自己的批注）；
 * 2. **锚点落位**：原书锚点经结构缓存的**渲染**叶起点二分到叶 + 叶内偏移，越界钳到叶尾；
 *    锚点正好压在叶首时挂到前一叶叶尾（原文后面），不跑到下一段开头；前一叶是表格行 / 无字时例外；
 * 3. **合成样式**：批注不从锚点叶继承痕迹（下划线/缩进/外边距/可见性），字号/内缩/底色/描边
 *    由宿主给的派生输入决定；横向内缩由宿主按有无底色/描边派生（都无时为 0），引擎照单落地
 *    （方案 §8.3，2026-12-26 修订）。
 */
class NoteEmbedTest {

    private val profile = TypographicProfile.build(ReaderSettings())

    private fun text(t: String) = MarkupElement("#text", text = t)

    private fun node(tag: String, children: List<MarkupElement> = emptyList()): MarkupElement {
        val el = MarkupElement(tag, children = children)
        for (c in children) c.parent = el
        return el
    }

    private fun style(fontPx: Float = 7f) = NoteEmbedStyle(
        fontPx = fontPx,
        colorHex = "#ff0000",
        backgroundHex = "#123456",
        borderHex = "#654321",
        borderWidthPx = 1f,
        radiusPx = 3f,
        padPx = 2.5f,
    )

    @Test
    fun `插入表分段平移与钳位`() {
        val specs = listOf(
            NoteSpec(key = 2, text = "批注甲", charStart = 10, charEnd = 20, style = style()),
            NoteSpec(key = 1, text = "乙", charStart = 0, charEnd = 5, style = style()),
        )
        val map = NoteDisplayMap.build(specs) { it }!!
        // 锚点 5 之前不受影响
        assertEquals(4, map.toDisplay(4))
        // 锚点 5 的批注占 [5,6)：严格口径把它算在 5 之后
        assertEquals(5, map.toDisplay(5))
        // 批注占 [5,6)，渲染 6 落在它之后
        assertEquals(7, map.toDisplay(6))
        // 锚点 5 的批注算在起点 5 之前（区间起点不吞它）
        assertEquals(6, map.toDisplayStart(5))
        // 第二个锚点 20：前面已有一条 1 字批注
        assertEquals(20 + 1, map.toDisplay(20))
        assertEquals(21 + 1 + 3, map.toDisplay(21))
        // 展示 → 渲染：批注内部钳回锚点
        assertEquals(5, map.toRender(5))
        assertEquals(5, map.toRender(6))
        // 批注之后扣掉长度
        assertEquals(19, map.toRender(20))
        assertEquals(21, map.toRender(25))
    }

    @Test
    fun `区间端点归属`() {
        val specs = listOf(NoteSpec(7, "注", charStart = 8, charEnd = 10, style = style()))
        val map = NoteDisplayMap.build(specs) { it }!!
        val start = map.toDisplayStart(10)
        val end = map.toDisplay(10)
        assertEquals("自己的批注不进自己的区间", start - 1, end)
    }

    @Test
    fun `嵌入批注文字按展示偏移认出所属批注`() {
        val specs = listOf(
            NoteSpec(key = 7, text = "批注甲", charStart = 8, charEnd = 10, style = style()),
            NoteSpec(key = 9, text = "乙", charStart = 0, charEnd = 4, style = style()),
        )
        val map = NoteDisplayMap.build(specs) { it }!!
        // 锚点 4 的「乙」占展示 [4,5)
        assertEquals(9L, map.keyAt(4))
        // 原字 4 之后、第二条批注之前不是批注字
        assertNull(map.keyAt(5))
        // 锚点 10 前面已有一条 1 字批注 →「批注甲」占展示 [11,14)
        assertEquals(7L, map.keyAt(11))
        assertEquals(7L, map.keyAt(13))
        assertNull(map.keyAt(14))
        assertNull(map.keyAt(-1))
    }

    @Test
    fun `锚点按渲染叶起点落位`() {
        val p1 = node("p", listOf(text("abcdef")))
        val p2 = node("p", listOf(text("ghij")))
        val leaves = listOf(p1, p2)
        val starts = longArrayOf(0, 6)
        // 锚在第二叶第 2 个字之后
        val resolved = resolveNoteAnchors(
            listOf(NoteSpec(1, "注", charStart = 6, charEnd = 8, style = style())),
            leaves, starts, { it },
        )
        assertEquals(p2, resolved.single().leaf)
        assertEquals(2, resolved.single().localOffset)
        // 锚在章末（= 叶尾）
        val tail = resolveNoteAnchors(
            listOf(NoteSpec(2, "尾", charStart = 9, charEnd = 10, style = style())),
            leaves, starts, { it },
        )
        assertEquals(p2, tail.single().leaf)
        assertEquals(4, tail.single().localOffset)
    }

    @Test
    fun `注入表按叶分组且叶长度计数正确`() {
        val p1 = node("p", listOf(text("abc")))
        val p2 = node("p", listOf(text("de")))
        val leaves = listOf(p1, p2)
        val starts = longArrayOf(0, 3)
        val notes = resolveNoteAnchors(
            listOf(
                NoteSpec(1, "甲", charStart = 1, charEnd = 2, style = style()),
                NoteSpec(2, "乙丙", charStart = 3, charEnd = 4, style = style()),
            ),
            leaves, starts, { it },
        )
        val inj = buildNoteInjections(notes, leaves, { null }, profile)
        assertEquals(1, inj.byLeaf.getValue(p1).size)
        assertEquals(1, inj.byLeaf.getValue(p2).size)
        assertEquals(1, inj.injectedPerLeaf[0])
        assertEquals(2, inj.injectedPerLeaf[1])
        // 展示起点 = 渲染起点 + 前面各叶注入量
        val display = inj.displayStarts(starts)
        assertEquals(0L, display[0])
        assertEquals(4L, display[1])
    }

    @Test
    fun `合成样式不继承宿主痕迹且保留横向内缩`() {
        val base = ComputedStyle(
            fontSizePx = 18f,
            lineHeightRatio = 1.6f,
            colorHex = "#111111",
            decoration = TextDecoration.NONE.copy(lines = emptySet()),
            textIndentPx = 32f,
            visibilityHidden = true,
        )
        val st = noteComputedStyle(base, style(), profile)
        assertEquals(7f, st.fontSizePx, 0.001f)
        assertEquals("#ff0000", st.colorHex)
        assertEquals("#123456", st.backgroundColorHex)
        assertEquals("#654321", st.borderColors?.top)
        assertEquals(1f, st.border.left, 0.001f)
        assertEquals(2.5f, st.padding.left, 0.001f)
        assertEquals(2.5f, st.padding.right, 0.001f)
        assertEquals(0f, st.margin.horizontal, 0.001f)
        assertEquals(0f, st.textIndentPx, 0.001f)
        assertFalse(st.decoration.hasLines)
        assertFalse(st.visibilityHidden)
        assertNull(st.backgroundImageUrl)
        assertFalse(st.displayBlock)
    }

    @Test
    fun `内缩只由 padPx 决定，引擎不与底色描边挂钩`() {
        // 宿主在「无底色无描边」时派生 padPx=0（方案 §8.3）：引擎照单落地，不再垫内缩。
        val plain = NoteEmbedStyle(fontPx = 7f, padPx = 0f)
        val st = noteComputedStyle(null, plain, profile)
        assertNull(st.backgroundColorHex)
        assertNull(st.borderColors)
        assertEquals(0f, st.border.left, 0.001f)
        assertEquals("无底色无描边：宿主派生零内缩，引擎照单落地", 0f, st.padding.left, 0.001f)
        assertEquals(0f, st.padding.right, 0.001f)
        // 宿主派生了内缩（有底色 / 描边）就照数落地——引擎不自己把内缩与开关挂钩。
        val padded = noteComputedStyle(null, NoteEmbedStyle(fontPx = 7f, padPx = 2.5f), profile)
        assertEquals("内缩照宿主派生落地", 2.5f, padded.padding.left, 0.001f)
        assertEquals(2.5f, padded.padding.right, 0.001f)
    }

    @Test
    fun `多行批注按锚点叶已解析值换算缩进与段间距，单行归零`() {
        // 锚点叶：字号 20、缩进 40（2em）、上下边距 20（1em）。批注字号 10 → 比例 0.5。
        val base = ComputedStyle(
            fontSizePx = 20f,
            lineHeightRatio = 1.6f,
            textIndentPx = 40f,
            margin = orilumn.reader.engine.css.Edges(top = 20f, bottom = 20f),
        )
        val multi = noteComputedStyle(base, NoteEmbedStyle(fontPx = 10f), profile, multiLine = true)
        assertEquals("缩进按字号比例换算（40×0.5）", 20f, multi.textIndentPx, 0.001f)
        assertEquals("段间距按字号比例换算（20×0.5）", 10f, multi.margin.top, 0.001f)
        // 行高倍率继承锚点叶（相对值，纯批注行高 = 10×1.6 由计划出口算）。
        assertEquals(1.6f, multi.lineHeightRatio, 0.001f)
        val single = noteComputedStyle(base, NoteEmbedStyle(fontPx = 10f), profile, multiLine = false)
        assertEquals("单行批注仍归零", 0f, single.textIndentPx, 0.001f)
        assertEquals(0f, single.margin.top, 0.001f)
    }

    @Test
    fun `同起点嵌套批注按锚点排序`() {
        // [0,100] 与 [0,5]：原书起点相同、终点不同（嵌套标注）。插入表必须按**锚点**升序，
        // 否则展示区间重叠，toDisplay/toRender 的前缀和会把后一条算错位置。
        val specs = listOf(
            NoteSpec(1, "长", charStart = 0, charEnd = 100, style = style()),
            NoteSpec(2, "短", charStart = 0, charEnd = 5, style = style()),
        )
        val map = NoteDisplayMap.build(specs) { it }!!
        // 锚点 5 的批注占 [5,6)，锚点 100 的占 [101,102)
        assertEquals(5, map.toDisplay(5))
        assertEquals(7, map.toDisplay(6))
        assertEquals(101, map.toDisplay(100))
        assertEquals(103, map.toDisplay(101))
        assertEquals(6, map.toDisplayStart(5))
        assertEquals(5, map.toRender(5))
        assertEquals(100, map.toRender(101))
        assertEquals(100, map.toRender(102))
        assertEquals(101, map.toRender(103))
        assertArrayEquals(intArrayOf(5, 101), map.displayOffsets())
        // 注入落位也用同一把尺子：先短后长
        val p = node("p", listOf(text("x".repeat(200))))
        val resolved = resolveNoteAnchors(specs, listOf(p), longArrayOf(0), { it })
        assertEquals(listOf(2L, 1L), resolved.map { it.key })
        assertEquals(listOf(5, 100), resolved.map { it.localOffset })
    }

    @Test
    fun `锚点压在叶首时挂到前一叶尾`() {
        // 修订在这一处拆了段：被标注的「了」是前一叶的末字，后端偏移正好等于下一叶的叶首。
        // 批注必须跟着原文落在前一叶尾（同一行），不能跑到下一段开头。
        val p1 = node("p", listOf(text("他们走了")))
        val p2 = node("p", listOf(text("。下一段")))
        val leaves = listOf(p1, p2)
        val starts = longArrayOf(0, 4)
        val resolved = resolveNoteAnchors(
            listOf(NoteSpec(1, "注", charStart = 3, charEnd = 4, style = style())),
            leaves, starts, { it },
        )
        assertEquals(p1, resolved.single().leaf)
        assertEquals(4, resolved.single().localOffset)
        // 章首（偏移 0）没有「前一叶」：仍然落在第一叶叶首。
        val head = resolveNoteAnchors(
            listOf(NoteSpec(2, "首", charStart = 0, charEnd = 0, style = style())),
            leaves, starts, { it },
        )
        assertEquals(p1, head.single().leaf)
        assertEquals(0, head.single().localOffset)
    }

    @Test
    fun `前一叶是表格行时锚点仍留在后一叶`() {
        // 表格行叶首版不嵌入（方案 §10）：不能为了贴原文把批注塞进表格行，宁可留在后一叶。
        val cell = node("p", listOf(text("格")))
        val row = node("tr", listOf(cell))
        val p2 = node("p", listOf(text("后")))
        val leaves = listOf(cell, p2)
        val starts = longArrayOf(0, 1)
        val resolved = resolveNoteAnchors(
            listOf(NoteSpec(1, "注", charStart = 0, charEnd = 1, style = style())),
            leaves, starts, { it },
        )
        assertEquals(p2, resolved.single().leaf)
        assertEquals(0, resolved.single().localOffset)
        // 反过来（锚点所在叶是表格行）也一样：不为贴原文把批注往前挪进正文段落。
        val p1 = node("p", listOf(text("前")))
        val cell2 = node("p", listOf(text("格")))
        val row2 = node("tr", listOf(cell2))
        val skipped = resolveNoteAnchors(
            listOf(NoteSpec(2, "注", charStart = 0, charEnd = 1, style = style())),
            listOf(p1, cell2), longArrayOf(0, 1), { it },
        )
        assertTrue("表格行里的批注首版不嵌入", skipped.isEmpty())
    }

    @Test
    fun `指纹只认版式字段`() {
        assertEquals(0L, noteEmbedFingerprint(false, listOf(NoteSpec(1, "a", 0, 1, style()))))
        assertEquals(0L, noteEmbedFingerprint(true, emptyList()))
        val a = noteEmbedFingerprint(true, listOf(NoteSpec(1, "a", 0, 1, style())))
        val b = noteEmbedFingerprint(true, listOf(NoteSpec(1, "a", 0, 1, style().copy(backgroundHex = null))))
        assertTrue(a != 0L)
        assertEquals("底色不进版式指纹", a, b)
        val c = noteEmbedFingerprint(true, listOf(NoteSpec(1, "a", 0, 1, style(fontPx = 8f))))
        assertTrue("字号变 ⇒ 版面变", a != c)
        val d = noteEmbedFingerprint(true, listOf(NoteSpec(1, "a", 0, 1, style().copy(padPx = 0f))))
        assertTrue("内缩变 ⇒ 版面变（边框 / 底色跨有无边界）", a != d)
    }
}
