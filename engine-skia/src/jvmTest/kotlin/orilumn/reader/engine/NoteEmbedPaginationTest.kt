package orilumn.reader.engine

import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.text.TypographicProfile
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 批注嵌入落进**分页表与页面行**（`docs/批注嵌入段落-实施方案.md` §3.4/§5.1）。
 *
 * ## 锁什么
 *
 * 推来批注后，本章要重新分页，并且**屏幕上的行**必须真的带上批注字。只让整章文本投影
 * （`scheduleChapterTextProjection` 那条轻路径）带上批注是不够的：分页表与行窗由整章全量排版
 * 产出，那条路若还走旧的一次性 `layouter.layout()`（内部按无批注 prepare 排），页表字符数会
 * 比投影少掉批注长度，页首字符整体对不上，屏幕上既没有批注字、旁注气泡又已按「已嵌入」让位，
 * 读者看到的就是「批注全没了」。短章（前台整章全量）与大章（锚点临时表）两条路都锁。
 */
class NoteEmbedPaginationTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var controller: BookDocumentController? = null

    @After
    fun tearDown() {
        controller?.close()
    }

    @Test
    fun `短章推批注后页表与页面行都带上批注字`() = runBlocking {
        val c = openBook(paragraphs = 8)
        val unit = c.ensureChapterLayout(0, 0) ?: error("no layout")
        val before = unit.paginationTable ?: error("no table")
        val baseChars = before.totalChars
        val baseText = c.chapterText(0) ?: error("no chapter text")
        assertTrue("探针字不该在推批注之前出现", !baseText.contains(NOTE))

        val anchor = (baseChars / 3).coerceAtLeast(1)
        c.setNoteEmbedEnabled(true)
        val push = c.setChapterNotes(
            0,
            listOf(
                NoteSpec(
                    key = 1, text = NOTE, charStart = (anchor - 1).coerceAtLeast(0), charEnd = anchor,
                    style = NoteEmbedStyle(fontPx = 12f),
                ),
            ),
        )
        assertEquals(NotePush.RELAYOUT, push)

        val landed = c.relayoutAfterNoteChange(0, 0) ?: error("no landing")
        val after = c.unitAt(0)?.paginationTable ?: error("no table after push")
        assertEquals("页表字符数必须含批注长度（否则页首字符与投影错位）", baseChars + NOTE.length, after.totalChars)
        // 覆盖层按这张表让位：它非空 ⇒ 气泡不再画。版式落地后它才该非空。
        assertEquals(setOf(1L), c.embeddedNoteIds(0))
        val lines = c.pageLines(0, landed.second).orEmpty()
        assertTrue("屏幕上的行必须含批注字，实际=[${lines.joinToString("") { it.text }}]",
            lines.joinToString("") { it.text }.contains(NOTE))
        assertTrue(c.chapterText(0)!!.contains(NOTE))
    }

    /**
     * 零宽原书锚点（`charStart == charEnd`）是合法输入：标注落在只有展示字、没有原文对应的
     * 位置时，`shared-ui` 只能给一个插入点（见 `NoteEmbedSpecs.kt`）。
     *
     * 真机 2026-12-14：打开书时换算得到空原书区间，调用方为了凑出一个标注对象把起止写成同一个
     * 数，`Annotation` 的 `require(charEnd > charStart)` 崩在主线程；引擎这边只认 `charEnd`，
     * 零宽锚点必须照常落进正文。
     */
    @Test
    fun `零宽原书锚点也能嵌入批注`() = runBlocking {
        val c = openBook(paragraphs = 8)
        c.ensureChapterLayout(0, 0) ?: error("no layout")
        val anchor = 5
        c.setNoteEmbedEnabled(true)
        val push = c.setChapterNotes(
            0,
            listOf(
                NoteSpec(
                    key = 7, text = NOTE, charStart = anchor, charEnd = anchor,
                    style = NoteEmbedStyle(fontPx = 12f),
                ),
            ),
        )
        assertEquals(NotePush.RELAYOUT, push)
        c.relayoutAfterNoteChange(0, anchor) ?: error("no landing")
        assertEquals(setOf(7L), c.embeddedNoteIds(0))
        assertTrue("零宽锚点的批注字必须进正文", c.chapterText(0)!!.contains(NOTE))
    }

    /**
     * 开关「折叠所有批注」= 批注嵌入总闸翻转：本章文字整体变，重排要几十到几百毫秒。
     * 这段里屏幕必须继续显示**旧页**，不能空一帧。
     *
     * 真机 2026-12-14 用户报「折叠所有批注开关时白屏闪一下」：录屏 30fps 里 4 帧整页无字，
     * 日志恰好是 `note embed -> false` 紧跟 `non-Readback layout ... blank content`。
     * 作废本章版式时把当前这一帧收进绘制回读，新页绑定后自动放掉。
     */
    @Test
    fun `关闭批注嵌入重排期间旧页仍可绘制`() = runBlocking {
        val c = openBook(paragraphs = 8)
        c.ensureChapterLayout(0, 0) ?: error("no layout")
        c.setNoteEmbedEnabled(true)
        c.setChapterNotes(
            0,
            listOf(
                NoteSpec(
                    key = 1, text = NOTE, charStart = 0, charEnd = 5,
                    style = NoteEmbedStyle(fontPx = 12f),
                ),
            ),
        )
        val landed = c.relayoutAfterNoteChange(0, 0) ?: error("no landing")
        val before = c.pageLines(0, landed.second).orEmpty().joinToString("") { it.text }
        assertTrue("嵌入已落地，屏上应有批注字，实际=[$before]", before.contains(NOTE))

        // 关掉总闸：本章内容版本变了、版式当场作废；新页落地前必须还能画旧页。
        c.setNoteEmbedEnabled(false)
        val held = c.pageLines(0, landed.second)
        assertNotNull("重排期间屏上仍须有旧页（否则整页空白）", held)
        assertTrue("旧页内容应保持嵌入时的样子", held!!.joinToString("") { it.text }.contains(NOTE))

        // 按原书锚点重排、新页绑定后，旧帧放掉：画出来的行不再含批注字。
        val relanded = c.relayoutAfterNoteChange(0, 0) ?: error("no relanding")
        val after = c.pageLines(0, relanded.second).orEmpty().joinToString("") { it.text }
        assertFalse("新页绑定后不得继续画旧帧里的批注字，实际=[$after]", after.contains(NOTE))
    }

    @Test
    fun `大章锚点临时页也带上批注字`() = runBlocking {
        // 超过短章阈值（120 块）：走锚点临时表，而不是前台整章全量。
        val c = openBook(paragraphs = 140)
        val unit = c.ensureChapterLayout(0, 0) ?: error("no layout")
        assertTrue("大章应走锚点临时表（没有整章表）", unit.paginationTable == null)
        val baseText = c.chapterText(0).orEmpty()
        assertTrue("探针字不该在推批注之前出现", !baseText.contains(NOTE))

        c.setNoteEmbedEnabled(true)
        val push = c.setChapterNotes(
            0,
            listOf(
                NoteSpec(
                    key = 1, text = NOTE, charStart = 0, charEnd = 5,
                    style = NoteEmbedStyle(fontPx = 12f),
                ),
            ),
        )
        assertEquals(NotePush.RELAYOUT, push)

        val landed = c.relayoutAfterNoteChange(0, 0) ?: error("no landing")
        assertTrue(c.chapterText(0)!!.contains(NOTE))
        val drawn = c.pageLines(0, landed.second).orEmpty().joinToString("") { it.text }
        assertTrue("锚点临时页的行必须含批注字，实际=[$drawn]", drawn.contains(NOTE))
    }

    /**
     * 大章（锚点临时表）同样不许空帧：这一路**没有** `layout`，眼前那一页只在
     * [orilumn.reader.engine.ChapterUnit.tempRenderLayout] 里。
     *
     * 真机 2026-12-14 现场就是这样：ch373 是 14 页的长章，版式由锚点临时表提供；
     * 只按 `layout` 收旧帧的写法拿到 null，开关「折叠所有批注」仍白屏 4 帧以上。
     */
    @Test
    fun `大章关闭批注嵌入重排期间旧页仍可绘制`() = runBlocking {
        val c = openBook(paragraphs = 140)
        val unit = c.ensureChapterLayout(0, 0) ?: error("no layout")
        assertTrue("大章应走锚点临时表（没有整章表）", unit.paginationTable == null)
        c.setNoteEmbedEnabled(true)
        c.setChapterNotes(
            0,
            listOf(
                NoteSpec(
                    key = 1, text = NOTE, charStart = 0, charEnd = 5,
                    style = NoteEmbedStyle(fontPx = 12f),
                ),
            ),
        )
        val landed = c.relayoutAfterNoteChange(0, 0) ?: error("no landing")
        val before = c.pageLines(0, landed.second).orEmpty().joinToString("") { it.text }
        assertTrue("锚点临时页里应有批注字，实际=[$before]", before.contains(NOTE))
        assertNotNull("这一路必须确认眼前页来自 tempRenderLayout（没有整章 layout）", unit.tempRenderLayout)

        // 关掉总闸：临时会话与 tempRenderLayout 一并作废；新页置入前必须还能画旧页。
        c.setNoteEmbedEnabled(false)
        val held = c.pageLines(0, landed.second)
        assertNotNull("大章重排期间屏上仍须有旧页（否则整页空白）", held)
        assertTrue(
            "旧页内容应保持嵌入时的样子，实际=[${held!!.joinToString("") { it.text }}]",
            held.joinToString("") { it.text }.contains(NOTE),
        )

        val relanded = c.relayoutAfterNoteChange(0, 0) ?: error("no relanding")
        val after = c.pageLines(0, relanded.second).orEmpty().joinToString("") { it.text }
        assertFalse("新临时页置入后不得继续画旧帧里的批注字，实际=[$after]", after.contains(NOTE))
    }

    /**
     * 只换批注**颜色**（底色 / 描边 / 字色）：页界一个字都不动，但绘制模型里的颜色必须换新。
     *
     * ## 锁什么
     *
     * 真机 2026-12-14：在设置里打开「显示批注边框」→ 推表返回 `REPAINT` → 页面永久空白
     * （`push=REPAINT` 之后紧跟 `non-Readback ... blank content`，此后再无本章排版记录）。原因有两层：
     *  1. 推表当场把本章版式作废，而**没有谁重塑**（调用方只推了一个重组代际）；
     *  2. 就算重塑，颜色不在内容版本 / 页快照键里，旧色的页快照会被命中而画回旧色。
     *
     * 这里先锁「推表不许把读者眼前这一页弄空」，再锁「重塑后页界不变、颜色真的换了」。
     */
    @Test
    fun `只换批注颜色后原位重塑，页面不空白且换成新色`() = runBlocking {
        val c = openBook(paragraphs = 8)
        c.ensureChapterLayout(0, 0) ?: error("no layout")
        val table = c.unitAt(0)?.paginationTable ?: error("no table")
        val anchor = (table.totalChars / 3).coerceAtLeast(1)
        c.setNoteEmbedEnabled(true)
        fun spec(border: String) = NoteSpec(
            key = 1, text = NOTE, charStart = (anchor - 1).coerceAtLeast(0), charEnd = anchor,
            style = NoteEmbedStyle(fontPx = 12f, borderHex = border, borderWidthPx = 1f),
        )
        fun noteBorder(lines: List<orilumn.reader.engine.skia.DrawLine>): String? =
            lines.asSequence().flatMap { it.inlineBoxRuns.asSequence() }
                .firstOrNull { it.borderColors != null }?.borderColors?.top

        assertEquals(NotePush.RELAYOUT, c.setChapterNotes(0, listOf(spec("#112233"))))
        val landed = c.relayoutAfterNoteChange(0, 0) ?: error("no landing")
        val afterPush = c.unitAt(0)?.paginationTable ?: error("no table after push")
        val before = c.pageLines(0, landed.second) ?: error("page must draw")
        assertEquals("#112233", noteBorder(before))

        // 颜色不进版式指纹：推表只报 REPAINT，且**不许**在这里把读者眼前的版式作废（否则推表到
        // 重塑之间就是白页，重塑一旦被打断就永远白）。
        assertEquals(NotePush.REPAINT, c.setChapterNotes(0, listOf(spec("#abcdef"))))
        assertTrue("纯颜色变化在重塑之前不许把页面弄空", c.pageLines(0, landed.second) != null)

        val repainted = c.repaintAfterNoteChange(0, landed.second.charStart, 0) ?: error("no repaint landing")
        assertEquals("页界不动", landed.second.charStart, repainted.second.charStart)
        assertEquals("页界不动", landed.second.charEnd, repainted.second.charEnd)
        assertEquals("不许重新分页", afterPush.totalChars, c.unitAt(0)?.paginationTable?.totalChars)
        val after = c.pageLines(0, repainted.second).orEmpty()
        assertTrue("重塑后这一页仍要画得出来", after.isNotEmpty())
        assertEquals("描边色必须换成新色（旧色的页快照 / 段落形状不许命中）", "#abcdef", noteBorder(after))
    }

    /**
     * 原位重塑用不了时，重绘必须按**原书**锚点落位，不许拿展示偏移顶上。
     *
     * 真机 2026-12-14：打开批注底色 → 只换色的 `REPAINT` 与一次换插入表的 `RELAYOUT` 撞在一起，
     * 展示偏移在表换过之后已经指向别的字；退路把那个数直接交给 `relayoutTo`，页面整体挪了一截。
     */
    @Test
    fun `重塑快路径用不了时按原书锚点落位`() = runBlocking {
        // 大章只有锚点临时表：`repaintPageInPlace` 必然放弃，走退路。
        val c = openBook(paragraphs = 140)
        c.ensureChapterLayout(0, 0) ?: error("no layout")
        c.setNoteEmbedEnabled(true)
        fun spec(border: String) = NoteSpec(
            key = 1, text = NOTE, charStart = 0, charEnd = 5,
            style = NoteEmbedStyle(fontPx = 12f, borderHex = border, borderWidthPx = 1f),
        )
        assertEquals(NotePush.RELAYOUT, c.setChapterNotes(0, listOf(spec("#112233"))))
        val landed = c.relayoutAfterNoteChange(0, 0) ?: error("no landing")
        assertEquals(NotePush.REPAINT, c.setChapterNotes(0, listOf(spec("#abcdef"))))

        // 展示偏移故意指到章中另一页：按它落位会离开当前页。
        val wrongDisplay = landed.second.charEnd + 3000
        val repainted = c.repaintAfterNoteChange(0, wrongDisplay, originalAnchor = 0)
            ?: error("no repaint landing")
        assertTrue(
            "退路必须按原书锚点（0）落位，实际 charStart=${repainted.second.charStart}",
            repainted.second.charStart < landed.second.charEnd,
        )
        assertTrue("退路落地后这一页仍要画得出来", c.pageLines(0, repainted.second).orEmpty().isNotEmpty())
    }

    @Test
    fun `嵌入批注的首尾与内部硬换行都落成行界`() = runBlocking {
        val c = openBook(paragraphs = 8)
        c.ensureChapterLayout(0, 0) ?: error("no layout")
        c.setNoteEmbedEnabled(true)
        val note = "\n首行\n第二行\n"
        assertEquals(
            NotePush.RELAYOUT,
            c.setChapterNotes(
                0,
                listOf(
                    NoteSpec(
                        key = 1, text = note, charStart = 0, charEnd = 5,
                        style = NoteEmbedStyle(fontPx = 12f),
                    ),
                ),
            ),
        )
        val landed = c.relayoutAfterNoteChange(0, 0) ?: error("no landing")
        assertTrue("展示文本必须保留首尾及内部硬换行", c.chapterText(0)!!.contains(note))
        val lines = c.pageLines(0, landed.second).orEmpty()
        val shown = lines.map { it.text.substring(it.range) }
        val first = shown.indexOfFirst { it.contains("首行") }
        val second = shown.indexOfFirst { it.contains("第二行") }
        assertTrue("两段批注文字都必须出现在页面行中", first >= 0 && second >= 0)
        assertTrue("硬换行后的文字不得与前一段同行", first != second)
        assertTrue(
            "首行前的硬换行必须让原文前缀单独成行，实际=[${shown.joinToString(" | ")}]",
            first > 0 && shown[first - 1].contains("第") && !shown[first - 1].contains("首行"),
        )
        assertTrue(
            "第二行后的硬换行必须让后续原文另起一行，实际=[${shown.joinToString(" | ")}]",
            second + 1 < shown.size &&
                shown[second + 1].contains("1 段") &&
                !shown[second + 1].contains("第二行"),
        )
    }

    @Test
    fun `多行批注的纯批注行降高且段间加到前行`() = runBlocking {
        // 默认主题为原书：p 上下边距取 UA 的 1em（18px），批注字号 12 → 段间换算为 12px。
        // 纯批注行按批注字号 × 行高倍率（12×倍率）排，不按正文 18×倍率。
        val c = openBook(paragraphs = 8)
        c.ensureChapterLayout(0, 0) ?: error("no layout")
        c.setNoteEmbedEnabled(true)
        assertEquals(
            NotePush.RELAYOUT,
            c.setChapterNotes(
                0,
                listOf(
                    NoteSpec(
                        key = 1, text = "\n首行\n第二行\n", charStart = 0, charEnd = 5,
                        style = NoteEmbedStyle(fontPx = 12f),
                    ),
                ),
            ),
        )
        val landed = c.relayoutAfterNoteChange(0, 0) ?: error("no landing")
        val lines = c.pageLines(0, landed.second).orEmpty()
        val shown = lines.map { it.text.substring(it.range) }
        val bodyLine = lines.first { it.text.substring(it.range).contains("这里是") }
        val bodyH = bodyLine.yBottom - bodyLine.yTop
        // 最后一纯批注行（尾换行不产生段间）按批注字号排，低于正文行高；
        // 前面的纯批注行还带下一段的段间，故不拿它断言。
        val lastNote = lines.first { it.text.substring(it.range).contains("第二行") }
        assertTrue(
            "纯批注行必须按批注字号排（低于正文行高），实际 noteH=${lastNote.yBottom - lastNote.yTop} bodyH=$bodyH",
            lastNote.yBottom - lastNote.yTop < bodyH,
        )
        val prefix = lines.first { it.text.substring(it.range).contains("第") && !it.text.substring(it.range).contains("首行") }
        assertTrue(
            "段间距离必须加到前一行（高于正文行高），实际 prefixH=${prefix.yBottom - prefix.yTop} bodyH=$bodyH",
            prefix.yBottom - prefix.yTop > bodyH,
        )
    }

    private suspend fun openBook(paragraphs: Int): BookDocumentController {
        val book = temp.newFile("note-embed-$paragraphs.epub")
        writeEpub(book, paragraphs)
        val c = BookDocumentController(
            reader = ZipEpubResourceReader(book.absolutePath),
            layouter = BoxChapterLayouter(),
            profile = TypographicProfile.build(ReaderSettings.DEFAULT),
        )
        c.cacheRoot = temp.newFolder("cache-$paragraphs").absolutePath.toPath()
        controller = c
        assertTrue(c.open(1L, saved = null))
        c.setViewport(720, 1280)
        return c
    }

    private fun writeEpub(target: File, paragraphs: Int) {
        val container = """<?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                <rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>"""
        val opf = """<?xml version="1.0"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>NOTE</dc:title><dc:identifier id="bookid">urn:test:note-embed</dc:identifier>
                </metadata>
                <manifest>
                    <item id="c1" href="Text/c1.xhtml" media-type="application/xhtml+xml"/>
                </manifest>
                <spine><itemref idref="c1"/></spine>
            </package>"""
        val body = (1..paragraphs).joinToString("\n") { p ->
            "<p>第 $p 段：一二三四五六七八九十，这里是一些用来测量的正文。</p>"
        }
        val html = "<html><body><h1>批注嵌入</h1>$body</body></html>"
        ZipOutputStream(target.outputStream()).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip")
            put("META-INF/container.xml", container)
            put("OEBPS/package.opf", opf)
            put("OEBPS/Text/c1.xhtml", html)
        }
    }

    private companion object {
        const val NOTE = "批注探针"
    }
}
