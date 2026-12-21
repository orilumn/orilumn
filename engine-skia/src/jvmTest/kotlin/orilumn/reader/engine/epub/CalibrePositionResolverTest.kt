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
import org.junit.Test

/**
 * Calibre 批注 → 投影区间（可行性分析 §2.3 / §3.2，P4-3）。
 *
 * 锁的事：
 *  1. 文档基准走位（前导 [2,4] = document → html → body）与 body 基准回退，各自落位；
 *  2. 摘录校验：与文档序重建原文逐字比对，不符回 null（调用方退摘录兜底）；
 *  3. 跨节点 / 跨段：中间文本按文档序拼接，区间落在各自原文上；
 *  4. 空白折叠 / 叶级 trim：两端被折叠/裁掉的空白不进批注区间（起点前落、终点后落）；
 *  5. fail-closed：CFI 解不出、走出界、偏移越界、起点晚于终点、零长区间全回 null；
 *  6. 摘录缺失 → 信结构走位（没有摘录也没有摘录兜底可用）；
 *  7. 表格行叶（tr 归属分支）同样可解析。
 */
class CalibrePositionResolverTest {

    private fun profile() = TypographicProfile.build(ReaderSettings.DEFAULT, density = 1f)

    /** html → (resolver, 投影文本)：与 ChapterAnchorMapTest 同法（preserveSource + prepareLight）。 */
    private fun resolverFor(html: String): Pair<CalibrePositionResolver, String> {
        val parsed = HtmlTreeConverter(preserveSource = true).convertWithStyles(html)
        assertNotNull("测试 html 必须可解析", parsed)
        val light = BoxChapterLayouter().prepareLight(
            parsed!!.tree, null, profile(), CONTENT_W, ChapterStructureCache(), CONTENT_H,
        )
        return Pair(CalibrePositionResolver(light), light.chapterTextProjection().text)
    }

    @Test
    fun documentBasisSameNode() {
        val (r, projection) = resolverFor("<html><body><p>Hello world, beautiful world.</p></body></html>")
        // 前导 /2/4（document→html→body），/2 = body 首元素（p），/1 = p 首文本节点。
        val res = r.resolve("/2/4/2/1:6", "/2/4/2/1:11", "world")
        assertNotNull("文档基准应可解析", res)
        assertEquals(6, res!!.charStart)
        assertEquals(11, res.charEnd)
        assertEquals("world", projection.substring(res.charStart, res.charEnd))
    }

    @Test
    fun bodyBasisFallsBack() {
        val (r, projection) = resolverFor("<html><body><p>Hello world, beautiful world.</p></body></html>")
        // body 基准：/2 = body 首元素（p），/1 = p 首文本节点。文档基准走前导 [2,4] 不符 → 回退。
        val res = r.resolve("/2/1:6", "/2/1:11", "world")
        assertNotNull("body 基准应回退成功", res)
        assertEquals("world", projection.substring(res!!.charStart, res.charEnd))
    }

    @Test
    fun crossNodeHighlight() {
        val (r, projection) = resolverFor("<html><body><p>abcdef<b>ghijk</b>lmnop</p></body></html>")
        // 起点 = 首文本节点偏移 5（'f'），终点 = <b> 内文本偏移 4（"ghij"）；摘录 = 跨节点原文拼接。
        val res = r.resolve("/2/4/2/1:5", "/2/4/2/2/1:4", "fghij")
        assertNotNull("跨节点应可解析", res)
        assertEquals("fghij", projection.substring(res!!.charStart, res.charEnd))
    }

    @Test
    fun crossParagraphHighlight() {
        val (r, projection) = resolverFor("<html><body><p>foo bar</p><p>baz qux</p></body></html>")
        // 投影为纯拼接（无块分隔符）：起点 p0 偏移 1（第二个 o），终点 p1 偏移 3；摘录 = "oo bar" + "baz"。
        val res = r.resolve("/2/4/2/1:1", "/2/4/4/1:3", "oo barbaz")
        assertNotNull("跨段应可解析", res)
        assertEquals("oo barbaz", projection.substring(res!!.charStart, res.charEnd))
    }

    @Test
    fun validationMismatchReturnsNull() {
        val (r, _) = resolverFor("<html><body><p>Hello world, beautiful world.</p></body></html>")
        assertNull("摘录对不上重建原文 → null（两种基准都试）", r.resolve("/2/4/2/1:6", "/2/4/2/1:11", "wrong"))
    }

    @Test
    fun missingCfiReturnsNull() {
        val (r, _) = resolverFor("<html><body><p>Hello world</p></body></html>")
        assertNull(r.resolve(null, "/2/4/2/1:5", "Hello"))
        assertNull(r.resolve("/2/4/2/1:0", null, "Hello"))
    }

    @Test
    fun whitespaceFoldingMapsToOneSpace() {
        // 原文 "a\n  b c"（7 字符）→ 投影 "a b c"（5 字符）：空白段折成一个空格，区间两端照落。
        val (r, projection) = resolverFor("<html><body><p>a\n  b c</p></body></html>")
        val res = r.resolve("/2/4/2/1:0", "/2/4/2/1:7", "a\n  b c")
        assertNotNull("折叠空白应可解析", res)
        assertEquals(0, res!!.charStart)
        assertEquals(5, res.charEnd)
        assertEquals("a b c", projection.substring(res.charStart, res.charEnd))
    }

    @Test
    fun trimmedLeadingWhitespaceSnapsForward() {
        // 选区从原文 0 起（含被叶级裁掉的首空白）：起点前落到首个可见字符。
        val (r, projection) = resolverFor("<html><body><p>\n  Hello world</p></body></html>")
        val res = r.resolve("/2/4/2/1:0", "/2/4/2/1:8", "\n  Hello")
        assertNotNull(res)
        assertEquals("Hello", projection.substring(res!!.charStart, res.charEnd))
    }

    @Test
    fun trimmedTrailingWhitespaceSnapsBackward() {
        // 选区到原文末尾（含被裁掉的尾空白）：终点后落到前一个可见字符末尾。
        val (r, projection) = resolverFor("<html><body><p>Hello world\n</p></body></html>")
        val res = r.resolve("/2/4/2/1:0", "/2/4/2/1:12", "Hello world\n")
        assertNotNull(res)
        assertEquals("Hello world", projection.substring(res!!.charStart, res.charEnd))
    }

    @Test
    fun missingTextTrustsStructuralWalk() {
        val (r, projection) = resolverFor("<html><body><p>Hello world, beautiful world.</p></body></html>")
        val res = r.resolve("/2/4/2/1:6", "/2/4/2/1:11", null)
        assertNotNull("摘录缺失 → 信结构走位", res)
        assertEquals("world", projection.substring(res!!.charStart, res.charEnd))
    }

    @Test
    fun brokenWalksReturnNull() {
        val (r, _) = resolverFor("<html><body><p>Hello world</p></body></html>")
        // body 第 5 个元素子节点不存在（文档基准）；body 基准下 p 无元素子节点也走不出。
        assertNull(r.resolve("/2/4/9/1:0", "/2/4/9/1:3", "lo"))
        // 偏移越过文本节点长度。
        assertNull(r.resolve("/2/4/2/1:0", "/2/4/2/1:99", "Hello world"))
        // 起点晚于终点（同节点）。
        assertNull(r.resolve("/2/4/2/1:6", "/2/4/2/1:2", "world"))
        // 零长区间（摘录为空串、起止同点）。
        assertNull(r.resolve("/2/4/2/1:6", "/2/4/2/1:6", ""))
    }

    @Test
    fun tableRowLeafResolves() {
        val (r, projection) = resolverFor(
            "<html><body><table><tbody><tr><td>cell text</td></tr></tbody></table></body></html>",
        )
        // 前导 [2,4] 后：/2 表、/2 tbody、/2 tr、/2 td、/1 td 首文本节点。
        val res = r.resolve("/2/4/2/2/2/2/1:0", "/2/4/2/2/2/2/1:4", "cell")
        assertNotNull("表格行叶应可解析", res)
        assertEquals("cell", projection.substring(res!!.charStart, res.charEnd))
    }

    private companion object {
        const val CONTENT_W = 1600
        const val CONTENT_H = 2400
    }
}