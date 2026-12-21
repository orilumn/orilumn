package orilumn.reader.engine.epub

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.ChapterStructureCache
import orilumn.reader.engine.chapterTextProjection
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 投影区间 → CFI 生成（可行性分析 §3.2 导出侧、§5 P4-5）。
 *
 * 锁的事——**往返闭环**是核心判据：生成器写出的 (start_cfi, end_cfi, highlighted_text)
 * 喂回 P4-3 解析器，必须还原出同一区间、且摘录校验逐字通过（导出记录读回不降级到摘录兜底）：
 *  1. 同节点 / 跨行内节点 / 跨段：CFI 步数与摘录拼接同解析器口径；
 *  2. 空白折叠 / 叶级裁边：CFI 偏移落原文空间（被折叠/裁掉的空白不进选区）；
 *  3. 表格行叶：归属与步数同 tr 分支；
 *  4. fail-closed：越界 / 零长 / 反向 / 占位叶（img 的 U+FFFC 槽位）回 null；
 *  5. CFI 串形状：前导 [/2/4]、偶数步元素 / 奇数步文本、冒号偏移。
 */
class CalibreCfiGeneratorTest {

    private fun profile() = TypographicProfile.build(ReaderSettings.DEFAULT, density = 1f)

    /** 生成器 + 读回解析器 + 投影文本：同一份 light 建三件（往返闭环用）。 */
    private class Fixtures(
        val gen: CalibreCfiGenerator,
        val resolver: CalibrePositionResolver,
        val projection: String,
    )

    private fun fixtures(html: String): Fixtures {
        val parsed = HtmlTreeConverter(preserveSource = true).convertWithStyles(html)
        assertNotNull("测试 html 必须可解析", parsed)
        val light = BoxChapterLayouter().prepareLight(
            parsed!!.tree, null, profile(), CONTENT_W, ChapterStructureCache(), CONTENT_H,
        )
        return Fixtures(
            CalibreCfiGenerator(light),
            CalibrePositionResolver(light),
            light.chapterTextProjection().text,
        )
    }

    /** 往返闭环：生成 → 解析器读回 → 区间还原且摘录校验通过（读回不降级）。 */
    private fun assertRoundTrip(html: String, charStart: Int, charEnd: Int) {
        val f = fixtures(html)
        val g = f.gen.generate(charStart, charEnd)
        assertNotNull("区间 [$charStart,$charEnd) 应可生成", g)
        val resolved = f.resolver.resolve(g!!.startCfi, g.endCfi, g.highlightedText)
        assertNotNull("读回解析应成功（摘录校验同尺）", resolved)
        assertEquals("往返应还原同一区间", charStart, resolved!!.charStart)
        assertEquals(charEnd, resolved.charEnd)
    }

    @Test
    fun sameNodeRoundTrip() {
        val f = fixtures("<html><body><p>Hello world, beautiful world.</p></body></html>")
        val g = f.gen.generate(6, 11)
        assertNotNull(g)
        assertEquals("/2/4/2/1:6", g!!.startCfi)
        assertEquals("/2/4/2/1:11", g.endCfi)
        assertEquals("world", g.highlightedText)
        assertEquals("world", f.projection.substring(6, 11))
    }

    @Test
    fun crossInlineNodeRoundTrip() {
        // "fghijk"：起点 = 首文本节点偏移 5（'f'），终点 = <b> 内文本偏移 5（"ghijk" 末尾）。
        val f = fixtures("<html><body><p>abcdef<b>ghijk</b>lmnop</p></body></html>")
        val g = f.gen.generate(5, 11)
        assertNotNull(g)
        assertEquals("/2/4/2/1:5", g!!.startCfi)
        assertEquals("<b> 是 p 的第 1 个元素子节点（步 2）、其首文本节点（步 1）", "/2/4/2/2/1:5", g.endCfi)
        assertEquals("fghijk", g.highlightedText)
        assertEquals("fghijk", f.projection.substring(5, 11))
    }

    @Test
    fun crossParagraphRoundTrip() {
        // 投影为纯拼接（无块分隔符）："oo barbaz" = p0 余下 + p1 前段。
        val f = fixtures("<html><body><p>foo bar</p><p>baz qux</p></body></html>")
        val g = f.gen.generate(1, 10)
        assertNotNull(g)
        assertEquals("p1 是 body 的第 2 个元素子节点（步 4）", "/2/4/4/1:3", g!!.endCfi)
        assertEquals("oo barbaz", g.highlightedText)
        assertEquals("oo barbaz", f.projection.substring(1, 10))
    }

    @Test
    fun whitespaceFoldingRoundTrip() {
        // 原文 "a\n  b c"（7 字符）→ 投影 "a b c"（5 字符）：CFI 偏移落原文空间，摘录 = 原文选区。
        val f = fixtures("<html><body><p>a\n  b c</p></body></html>")
        val g = f.gen.generate(0, 5)
        assertNotNull(g)
        assertEquals("/2/4/2/1:0", g!!.startCfi)
        assertEquals("/2/4/2/1:7", g.endCfi)
        assertEquals("a\n  b c", g.highlightedText)
        assertEquals("a b c", f.projection)
    }

    @Test
    fun trimmedLeadingWhitespaceRoundTrip() {
        // 选区从投影 0 起（原文首空白被叶级裁掉）：CFI 起点落到首个可见字符的原文偏移。
        val f = fixtures("<html><body><p>\n  Hello world</p></body></html>")
        val g = f.gen.generate(0, 5)
        assertNotNull(g)
        assertEquals("H 在原文偏移 3", "/2/4/2/1:3", g!!.startCfi)
        assertEquals("Hello", g.highlightedText)
        assertEquals("Hello world", f.projection)
    }

    @Test
    fun collapsedSpaceCharRoundTrip() {
        // 原文 "a  b"（两个空格折成一个）：选区只含空格字 → 摘录 = 原文整段空白（DOM 选区同口径）。
        val f = fixtures("<html><body><p>a  b</p></body></html>")
        val g = f.gen.generate(1, 2)
        assertNotNull(g)
        assertEquals("/2/4/2/1:1", g!!.startCfi)
        assertEquals("/2/4/2/1:3", g.endCfi)
        assertEquals("  ", g.highlightedText)
        assertEquals("a b", f.projection)
    }

    @Test
    fun tableRowLeafRoundTrip() {
        val f = fixtures(
            "<html><body><table><tbody><tr><td>cell text</td></tr></tbody></table></body></html>",
        )
        val g = f.gen.generate(0, 4)
        assertNotNull(g)
        assertEquals("table/tbody/tr/td 各为第 1 元素子节点（步 2），td 首文本（步 1）", "/2/4/2/2/2/2/1:0", g!!.startCfi)
        assertEquals("cell", g.highlightedText)
        assertEquals("cell", f.projection.substring(0, 4))
    }

    @Test
    fun failClosedCases() {
        val f = fixtures("<html><body><p>Hello world</p></body></html>")
        assertNull("越界", f.gen.generate(0, f.projection.length + 1))
        assertNull("零长", f.gen.generate(5, 5))
        assertNull("反向", f.gen.generate(8, 3))
        assertNull("负起点", f.gen.generate(-1, 3))
        // 占位叶（img 占一格 U+FFFC）：无原文字符可挂 → null。
        val img = fixtures("<html><body><p>a<img src=\"x\">b</p></body></html>")
        val imgChar = img.projection.indexOf('\uFFFC')
        assertTrue("行内 img 应在投影占一格", imgChar >= 0)
        assertNull("占位槽不可定位", img.gen.generate(imgChar, imgChar + 1))
    }

    @Test
    fun roundTripMatrix() {
        // 多组区间逐一闭环（生成 → 读回 → 区间还原 + 摘录校验通过）。
        assertRoundTrip("<html><body><p>Hello world, beautiful world.</p></body></html>", 6, 11)
        assertRoundTrip("<html><body><p>Hello world, beautiful world.</p></body></html>", 0, 27)
        assertRoundTrip("<html><body><p>abcdef<b>ghijk</b>lmnop</p></body></html>", 5, 11)
        assertRoundTrip("<html><body><p>abcdef<b>ghijk</b>lmnop</p></body></html>", 0, 14)
        assertRoundTrip("<html><body><p>foo bar</p><p>baz qux</p></body></html>", 1, 10)
        assertRoundTrip("<html><body><p>a\n  b c</p></body></html>", 0, 5)
        assertRoundTrip("<html><body><p>\n  Hello world</p></body></html>", 0, 5)
        assertRoundTrip("<html><body><p>Hello world\n</p></body></html>", 0, 11)
        assertRoundTrip("<html><body><table><tbody><tr><td>cell text</td></tr></tbody></table></body></html>", 0, 4)
    }

    private companion object {
        const val CONTENT_W = 1600
        const val CONTENT_H = 2400
    }
}