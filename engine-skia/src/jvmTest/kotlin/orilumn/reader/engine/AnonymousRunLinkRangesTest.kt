package orilumn.reader.engine

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.css.ColorRun
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.css.DecorationLine
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.laying.hasLine
import orilumn.reader.engine.skia.LayoutReadback
import orilumn.reader.engine.skia.WindowedBookLayout
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归：目录里带子列表的条目（`<li><a href="…">章名</a><ol>…</ol></li>`）所在容器有块级子项，
 * 其链接文字被 `flowChildren` 拍成匿名 `#text` run，行内 `<a>` 祖先丢失，
 * 导致链接文字丢失链接色与下划线（点击命中同源）。
 *
 * 锁：轻路径塑形（`prepareLight` + `tempShape`）、重路径塑形（`prepare` + `fullLayout`）、
 * 持久化结构恢复后的轻路径塑形、以及 canonical 绘制投影（`DrawLineBuilder` 经 `skiaLineWindow`）
 * 都必须还原被拍平的 `<a>` 祖先：链接范围、链接色 run、下划线装饰 run 与普通 `<li><a>` 一致。
 */
class AnonymousRunLinkRangesTest {

    private val profile = TypographicProfile.build(ReaderSettings.DEFAULT)
    private val css = """
        a { color: #0000ff; text-decoration: underline; }
        .calibre3 { display: list-item; }
        .calibre4 { display: block; list-style-type: none; }
    """.trimIndent()
    private val target = "克苏鲁的召唤"
    private val linkHref = "part0005.html#4OIQ0-cd8c5130ce64420aa54d7bd9dc105530"
    private val linkBlue = 0xFF0000FF.toInt()
    private val html = """
        <html><body>
        <nav id="toc">
          <h1>目录</h1>
          <ol>
            <li value="1"><a href="part0008.html#a">第一部</a></li>
            <li value="2" class="calibre3"><a href="$linkHref">$target</a><ol class="calibre4"><li value="1"><a href="part0007.html#c">陶像中的恐怖</a></li></ol></li>
          </ol>
        </nav>
        </body></html>
    """.trimIndent()

    private fun parse() = HtmlTreeConverter().convert(html)!!

    private fun prepareLight(
        layouter: BoxChapterLayouter,
        root: orilumn.reader.engine.html.MarkupElement,
        cache: ChapterStructureCache = ChapterStructureCache(),
    ): LightPrepare = layouter.prepareLight(
        root, CssBundle(listOf(css)), profile, 800, cache, 1000,
    )

    private fun linkLeafIndex(p: LightPrepare): Int {
        val idx = (0 until p.totalBlocks).firstOrNull { i ->
            val start = p.globalCharStarts[i].toInt()
            val end = if (i + 1 < p.totalBlocks) p.globalCharStarts[i + 1].toInt() else p.totalChars
            end - start == target.length && p.linkRangesAt(i).any { it.href == linkHref }
        }
        assertNotNull("链接行必须仍是独立叶且保留 `<a>` 范围", idx)
        return idx!!
    }

    private fun assertLinkStyled(
        text: String,
        colorRuns: List<ColorRun>,
        decorations: List<orilumn.reader.engine.laying.TextDecorationRun>,
        what: String,
    ) {
        assertEquals("$what：叶文本保持整段链接文字", target, text)
        assertEquals(
            "$what：整段文字必须是链接色",
            listOf(ColorRun(0, target.length, linkBlue)),
            colorRuns,
        )
        assertTrue(
            "$what：整段文字必须带下划线",
            decorations.any {
                it.start == 0 && it.endExclusive == target.length &&
                    it.hasLine(DecorationLine.UNDERLINE)
            },
        )
    }

    @Test
    fun `link before nested list keeps its range`() {
        val p = prepareLight(BoxChapterLayouter(), parse())
        val idx = linkLeafIndex(p)
        // Repro of the original defect: the leaf is the synthetic anonymous run (detached from owner.children).
        val el = p.leafElement(idx)
        assertTrue(el.isText)
        assertTrue(el.parent!!.children.none { it === el })

        val ranges = p.linkRangesAt(idx)
        assertEquals(1, ranges.size)
        assertEquals(linkHref, ranges[0].href)
        assertEquals(0, ranges[0].start)
        assertEquals(target.length, ranges[0].endExclusive)
    }

    @Test
    fun `light path shaping restores link color and underline on anonymous run`() {
        val layouter = BoxChapterLayouter()
        val p = prepareLight(layouter, parse())
        val idx = linkLeafIndex(p)
        val shape = layouter.tempShape(null, p, idx, profile)
        assertLinkStyled(shape.shapeText, shape.colorRuns, shape.decorationRuns, "轻路径")
    }

    @Test
    fun `light path temp page drawing restores link color and underline on anonymous run`() {
        val layouter = BoxChapterLayouter()
        val p = prepareLight(layouter, parse())
        val fwd = layouter.shapeTempPageForward(p, profile, 800, 1000, 0, cache = null, startLine = 0)
        assertNotNull("轻路径临时页必须产出", fwd)
        val line = (fwd!!.page.layout as LayoutReadback).skiaLineWindow()!!.values.firstOrNull { dl ->
            dl.text.substring(dl.range.first, dl.range.last + 1) == target
        }
        assertNotNull("轻路径临时页必须为链接行产出 DrawLine", line)
        assertLinkStyled(target, line!!.colorRuns, line.decorationRuns, "轻路径 DrawLine")
    }

    @Test
    fun `heavy path canonical drawing restores link color and underline on anonymous run`() {
        val layouter = BoxChapterLayouter()
        val root = parse()
        val bundle = CssBundle(listOf(css))
        val heavy = layouter.prepare(root, bundle, profile, 800, 1000)
        val product = layouter.fullLayout(heavy, profile, 800, 1000)
        val layout = product.layout as WindowedBookLayout
        val line = layout.skiaLineWindow()!!.values.firstOrNull { dl ->
            dl.text.substring(dl.range.first, dl.range.last + 1) == target
        }
        assertNotNull("canonical 必须为链接行产出 DrawLine", line)
        assertLinkStyled(
            target,
            line!!.colorRuns,
            line.decorationRuns,
            "重路径 DrawLine",
        )
    }

    @Test
    fun `persisted structure relink keeps link styling on anonymous run`() {
        val layouter = BoxChapterLayouter()
        val bundle = CssBundle(listOf(css))
        val root = parse()
        val cache = ChapterStructureCache()
        prepareLight(layouter, root, cache)
        val cssHash = ChapterStructureCodec.cssHashOf(bundle.cssTexts)
        val payload = ChapterStructurePersist.extract(1, cssHash, root, cache) ?: error("extract failed")

        // Fresh tree + fresh cache: synthetic `#text` leaf is recreated as a new node (no identity reuse).
        val freshRoot = parse()
        val relinked = ChapterStructureCache()
        assertTrue(ChapterStructurePersist.apply(freshRoot, payload, cssHash, relinked))
        val p = prepareLight(layouter, freshRoot, relinked)
        val idx = linkLeafIndex(p)
        assertEquals(
            "持久化恢复后链接范围仍须保留",
            listOf(orilumn.reader.engine.layout.LinkRange(0, target.length, linkHref)),
            p.linkRangesAt(idx),
        )
        val shape = layouter.tempShape(null, p, idx, profile)
        assertLinkStyled(shape.shapeText, shape.colorRuns, shape.decorationRuns, "持久化恢复轻路径")
    }

    @Test
    fun `light and heavy text and line geometry agree on anonymous run`() {
        val layouter = BoxChapterLayouter()
        val bundle = CssBundle(listOf(css))
        val light = prepareLight(layouter, parse())
        val heavy = layouter.prepare(parse(), bundle, profile, 800, 1000)
        assertEquals("轻/重两路叶数一致", heavy.totalBlocks, light.totalBlocks)
        assertEquals("轻/重两路总字符一致", heavy.totalChars, light.totalChars)
        val idx = linkLeafIndex(light)
        val lightShape = layouter.tempShape(null, light, idx, profile)
        val heavyLayout = layouter.fullLayout(heavy, profile, 800, 1000).layout as WindowedBookLayout
        val heavyLines = heavyLayout.skiaLineWindow()!!.values.filter { it.text == target }
        assertEquals(target, lightShape.shapeText)
        assertEquals("轻/重两路链接叶行数一致", heavyLines.size, lightShape.lineCount)
        assertEquals(
            "轻/重两路链接叶首行起止一致",
            lightShape.lineStart(0) to lightShape.lineEnd(0),
            heavyLines.single().range.first to (heavyLines.single().range.last + 1),
        )
    }
}
