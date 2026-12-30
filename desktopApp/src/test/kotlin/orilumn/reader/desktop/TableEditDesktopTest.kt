package orilumn.reader.desktop

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.revision.InlineMarkup
import orilumn.reader.engine.revision.TextEditBlock
import orilumn.reader.engine.revision.TextEditPart
import orilumn.reader.engine.revision.tableRowCardOf
import orilumn.reader.engine.skia.DrawLine
import orilumn.reader.ui.reader.TextEditOutcome
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 桌面全管线（开书 → 卡片文本 → 整表修改 → 落库重排 → 再读正文）验证表格结构修改。
 *
 * 走的是与真卡片**同一套入口**：`textEditBlocks` 拿块/格结构 → `InlineMarkup.show` 生成卡片文字
 * （管道行）→ `InlineMarkup.parse` 解析回分段 → `commitTextEdit` 落库并重排。
 * 覆盖：删整行、加整行、每行加一列、删整表，以及网格不自洽时拒绝；合并单元格单独一条。
 */
private const val DEFAULT_BODY = """
<h1>表格测试</h1>
<p>表格前面的段落。</p>
<table>
  <tr><th>甲一</th><th>乙一</th><th>丙一</th></tr>
  <tr><td>甲二</td><td>乙二</td><td>丙二</td></tr>
  <tr><td>甲三</td><td>乙三</td><td>丙三</td></tr>
  <tr><td>甲四</td><td>乙四</td><td>丙四</td></tr>
</table>
<p>表格后面的段落。</p>
"""

private const val MERGED_BODY = """
<h1>合并表格</h1>
<p>合并表格前面的段落。</p>
<table>
  <tr><td colspan="2">合并甲</td><td>合并乙</td></tr>
  <tr><td rowspan="2">跨行甲</td><td>乙二</td><td>丙二</td></tr>
  <tr><td>乙三</td><td>丙三</td></tr>
</table>
<p>合并表格后面的段落。</p>
"""

private const val INLINE_BODY = """
<h1>行内标记</h1>
<p>段落前面有<code>代码</code>，还有<strong>粗体</strong>。</p>
<p>段落后面一段。</p>
"""

private const val CODE_BODY = """
<h1>行内代码</h1>
<p>调用<code>getPriceInEuros()</code>取得价格。</p>
<p>后面一段。</p>
"""

private const val MARKUP_BODY = """
<h1>表格标记</h1>
<p>表格前面的段落。</p>
<table>
  <tr><th>功能</th><th>通过访问</th></tr>
  <tr><td><code>let</code></td><td><code>it</code></td></tr>
  <tr><td><code>run</code></td><td>初始化<em>AND</em>计算结果</td></tr>
</table>
<p>表格后面的段落。</p>
"""

class TableEditDesktopTest {

    private val viewportW = 760
    private val viewportH = 1000

    // ---- 测试书 ----

    private fun writeBook(root: File, bodyHtml: String = DEFAULT_BODY): File {
        val file = File(root, "table-test.epub")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun entry(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry("mimetype", "application/epub+zip")
            entry(
                "META-INF/container.xml",
                """<?xml version="1.0"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf"
                    media-type="application/oebps-package+xml"/></rootfiles>
                </container>""",
            )
            entry(
                "OEBPS/content.opf",
                """<?xml version="1.0"?>
                <package xmlns="http://www.idpf.org/2007/opf" unique-identifier="id" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>表格测试</dc:title><dc:identifier id="id">table-test</dc:identifier>
                    <dc:language>zh-CN</dc:language>
                  </metadata>
                  <manifest><item id="ch" href="ch.xhtml" media-type="application/xhtml+xml"/></manifest>
                  <spine><itemref idref="ch"/></spine>
                </package>""",
            )
            entry(
                "OEBPS/ch.xhtml",
                """<?xml version="1.0"?>
                <html xmlns="http://www.w3.org/1999/xhtml"><head><title>表格</title></head>
                <body>
                $bodyHtml
                </body></html>""",
            )
        }
        return file
    }

    private fun openHost(bookFile: File, root: File, reviewMode: Boolean = false): DesktopReaderHost = runBlocking {
        val store = DesktopShelfStore(root)
        store.load()
        val entry = store.addBook(bookFile.nameWithoutExtension, null, bookFile.absolutePath, null)
        DesktopReaderHost(
            bookFile = entry.filePath,
            bookId = entry.id,
            store = store,
            settings = ReaderSettings.DEFAULT,
            density = 1f,
            viewportW = viewportW,
            viewportH = viewportH,
            cacheRoot = File(root, "cache"),
            initialReviewMode = reviewMode,
            fontLibrary = store.fontLibrary(),
        )
    }

    // ---- 卡片口径 ----

    private fun tableBlocks(
        host: DesktopReaderHost,
        chapter: Int,
        text: String,
        expectedRows: Int = 4,
        probe: String = "乙四",
    ): Pair<IntRange, List<TextEditBlock>> {
        val hit = text.indexOf(probe)
        assertTrue("章节里应找到表格内容", hit >= 0)
        val first = host.textEditBlocks(chapter, hit, hit + 1)?.firstOrNull { it.table != null }
        assertNotNull("选区应命中表格行", first)
        val range = first!!.tableRange
        assertNotNull("表格行应带整表区间", range)
        val blocks = host.textEditBlocks(chapter, range!!.first, range.last + 1)
        assertNotNull(blocks)
        assertEquals("整表区间应覆盖所有行", expectedRows, blocks!!.size)
        assertTrue("整表区间内全是表格行", blocks.all { it.table != null })
        return range to blocks
    }

    private fun cardText(text: String, blocks: List<TextEditBlock>): String {
        val segments = blocks.map { b ->
            InlineMarkup.Segment(text.substring(b.start, b.endExclusive), null, b.table)
        }
        return InlineMarkup.show(segments, emptyList())
    }

    /**
     * 带行内结构的卡片文字：与 `ReaderScreen.setTextEditTarget` 同一条换算（选区上的 span
     * 相对选区起点，块之间要多算一个 `\n`）。
     */
    private fun cardText(
        text: String,
        blocks: List<TextEditBlock>,
        from: Int,
        spans: List<InlineMarkup.StyleSpan>,
    ): String {
        val segments = blocks.map { b ->
            InlineMarkup.Segment(text.substring(b.start, b.endExclusive), null, b.table)
        }
        val innerEnds = blocks.dropLast(1).map { it.endExclusive }
        fun shift(off: Int, atEnd: Boolean): Int {
            var n = 0
            for (end in innerEnds) if (if (atEnd) end < off else end <= off) n++
            return off - from + n
        }
        val mapped = spans.map {
            InlineMarkup.StyleSpan(
                shift(from + it.start, atEnd = false),
                shift(from + it.endExclusive, atEnd = true),
                it.sig,
            )
        }
        return InlineMarkup.show(segments, mapped)
    }

    private fun commit(
        host: DesktopReaderHost,
        chapter: Int,
        range: IntRange,
        card: String,
        currentPage: orilumn.reader.ui.reader.ReaderPos?,
    ): TextEditOutcome {
        val parsed = InlineMarkup.parse(card)
        assertTrue("卡片文字应能解析：${parsed.errors}", parsed.ok)
        return runBlocking {
            host.commitTextEdit(
                chapter = chapter,
                start = range.first,
                endExclusive = range.last + 1,
                text = parsed.text,
                styles = null,
                currentPage = currentPage,
                blocks = parsed.segments,
            )
        }
    }

    private fun body(host: DesktopReaderHost, chapter: Int): String = awaitChapterText(host, chapter)

    private fun lines(card: String): List<String> = card.split('\n')

    /** 把一页的行画成 PNG（桌面同一条 Skia 画线路径），供人眼复核结构修改后的版面。 */
    private fun savePage(lines: List<DrawLine>, file: File) {
        file.parentFile.mkdirs()
        val bmp = Bitmap()
        bmp.allocN32Pixels(viewportW, viewportH, true)
        val canvas = Canvas(bmp)
        canvas.clear(Color.WHITE)
        val base = lines.firstOrNull()?.yTop ?: 0
        orilumn.reader.engine.skia.LineWindowDrawer().drawLines(
            canvas,
            40f,
            lines.map { it.copy(yTop = it.yTop - base + 40, yBottom = it.yBottom - base + 40) },
            null,
        )
        val img = BufferedImage(viewportW, viewportH, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until viewportH) for (x in 0 until viewportW) img.setRGB(x, y, bmp.getColor(x, y))
        ImageIO.write(img, "png", file)
    }

    /**
     * 段落之外的零散文字（`<h1><span style="display:block">…</span>风起云涌</h1>` 里那一截）：
     * 在卡片里敲换行要真的换行。
     *
     * 这条曾经两头都不对：`<br>` 与源码换行在合成原文里分不开，整段归一把它们一起折成空格
     * （敲了换行也不换行，字间距多一个空格），规划层又把它当成「拆成两个块」，
     * 于是被「选区跨到整块图片或表格，不能合并或拆段」拒掉——读者听到的是「含图、块，不让改」。
     */
    @Test
    fun anonRunNewlineThroughCardBreaksLine() {
        for (review in listOf(false, true)) {
            val root = Files.createTempDirectory("orilumn-anon-nl").toFile()
            val host = openHost(
                writeBook(root, "<h1><span style=\"display:block\">第1章</span>风起云涌</h1><p>正文。</p>"),
                root,
                reviewMode = review,
            )
            try {
                val pos = runBlocking { host.open() }!!
                val chapter = pos.chapter
                val before = body(host, chapter)
                assertTrue("前置：零散文字应在正文里：$before", before.contains("风起云涌"))
                val linesBefore = host.pageLines(pos)?.size ?: 0
                val at = before.indexOf("云涌")
                assertNotNull("零散文字也应给得出块信息", host.textEditBlocks(chapter, at, at + 2))
                // 卡片只列选区这一段（宿主按块切，选区在块中间就切半截）。
                val range = at until at + 2
                val outcome = commit(host, chapter, range, "云\n涌", pos)
                assertTrue("敲换行不该被拒：$outcome", outcome is TextEditOutcome.Success)
                val after = body(host, chapter)
                if (review) {
                    // 审阅空间里新插的换行没有字形，断行处上一行末尾补一个绿 ¶（与段界那套同口径）。
                    assertEquals("第1章风起云¶\n涌正文。", after)
                } else {
                    assertEquals("换行真的落成换行（不是空格）", "第1章风起云\n涌正文。", after)
                }
                val success = outcome as TextEditOutcome.Success
                val linesAfter = success.pos?.let { host.pageLines(it)?.size } ?: 0
                assertEquals("版面多出一行", linesBefore + 1, linesAfter)
                val marks = host.reviewMarks(chapter).map { it.start to it.endExclusive }
                if (review) {
                    // 审阅空间里标的是**新敲的那个换行**本身，以及它前面那个绿 ¶。
                    assertEquals(listOf(6 to 8), marks)
                } else {
                    assertTrue("普通视图不留痕迹：$marks", marks.isEmpty())
                }
            } finally {
                host.close()
            }
        }
    }

    /**
     * 重开「只加了一个换行」的修订：卡片按**所在整块**开（带出上下文），直接确定不改正文。
     *
     * 回归：以前按最小修订开卡——原区间为空、替换文本就是那个换行，输入区里只剩行尾一个 `\`，
     * 读者看不出换行落在哪两个词之间。这里验证阅读面选用的「整块 + 当前文字」在两种视图下都恒等。
     */
    @Test
    fun breakOnlyRevisionReopensWithWholeBlock() {
        for (review in listOf(false, true)) {
            val root = Files.createTempDirectory("orilumn-break-reopen").toFile()
            val host = openHost(
                writeBook(root, "<h1><span style=\"display:block\">第1章</span>风起云涌</h1><p>正文。</p>"),
                root,
                reviewMode = review,
            )
            try {
                val pos = runBlocking { host.open() }!!
                val chapter = pos.chapter
                val at = body(host, chapter).indexOf("云涌")
                val edited = commit(host, chapter, at until at + 2, "云\n涌", pos)
                assertTrue("敲换行应成功：$edited", edited is TextEditOutcome.Success)
                val after = body(host, chapter)
                if (review) {
                    // 审阅空间里新插的换行多一个绿 ¶ 痕迹。
                    assertEquals("第1章风起云¶\n涌正文。", after)
                } else {
                    assertEquals("第1章风起云\n涌正文。", after)
                }
                val revision = runBlocking { host.textRevisionsForChapter(chapter) }.single()
                // 阅读面拿到的这条修订是**提交时拖出的整段**（两种视图同尺）：只加一个换行时
                // 最小修订只剩那个换行，按它开卡输入区里一个能看见的字都没有，所以宿主把区间
                // 与文字一起撑到整段。落库的仍是最小修订，见 common 的规划层测试。
                // 审阅空间里新插的那个段界还多排一格绿 ¶（痕迹不进卡片文字，区间仍算它），
                // 整段因此再长一格。
                assertEquals("整段文字（区间与文字必须同尺）", "云\n涌", revision.text)
                assertEquals("整段起点", at, revision.charStart)
                assertEquals("整段终点（含新敲的那个换行）", at + if (review) 4 else 3, revision.charEnd)
                val ends = host.textBlockEndsOf(chapter)
                assertNotNull("应给得出块界", ends)
                var blockStart = 0
                var from = 0
                var blockEnd = 0
                for (end in ends!!) {
                    if (revision.charStart < end) {
                        blockStart = from
                        blockEnd = end
                        break
                    }
                    from = end
                }
                // 卡片文字 = 这一块**去掉痕迹后**的当前文字（读者看到的字）；目标区间仍按显示空间。
                val dropped = host.reviewBreakOffsets(chapter).toHashSet()
                fun plainOf(offset: Int) = offset - dropped.count { it < offset }
                val plainBody = buildString { for (i in after.indices) if (i !in dropped) append(after[i]) }
                val blockText = plainBody.substring(plainOf(blockStart), plainOf(blockEnd))
                assertEquals("卡片要带出的整块当前文字", "风起云\n涌", blockText)
                val again = commit(host, chapter, blockStart until blockEnd, blockText, pos)
                assertTrue("整块上重开卡片直接确定应成功：$again", again is TextEditOutcome.Success)
                assertEquals("整块上直接确定不该动正文", after, body(host, chapter))
            } finally {
                host.close()
            }
        }
    }

    /**
     * 把修订内容改回**原文**：等效于删掉这条修订（2026-11-22 用户报「目前无反应」）。
     *
     * 普通阅读视图里重开一条改字修订、把字改回去，以前会落一条「改后 == 原文」的空修订：
     * 正文看不出变化，清单里却还留着一条。现在规划层认出「结果与原书逐字相同」，
     * 只删旧修订、不落新修订。
     */
    @Test
    fun restoringOriginalTextDeletesTheRevision() {
        val root = Files.createTempDirectory("orilumn-restore-original").toFile()
        val host = openHost(writeBook(root, "<p>原文段落：略微一攥，然后继续。</p>"), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val at = before.indexOf("攥")
            assertTrue("章节里应有待改的字：$before", at >= 0)
            val edited = commit(host, chapter, at until at + 1, "握", pos)
            assertTrue("改字应成功：$edited", edited is TextEditOutcome.Success)
            assertEquals("改后正文", before.replace("攥", "握"), body(host, chapter))
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }.single()
            // 重开这条修订（同长替换，渲染区间 = 原书区间），把内容改回原文。
            val restored = runBlocking {
                host.commitTextEdit(
                    chapter = chapter,
                    start = revision.charStart,
                    endExclusive = revision.charEnd,
                    text = "攥",
                    styles = null,
                    currentPage = pos,
                    blocks = null,
                )
            }
            assertTrue("改回原文应成功：$restored", restored is TextEditOutcome.Success)
            assertEquals("正文应恢复原文", before, body(host, chapter))
            assertTrue(
                "改回原文应等效于删除修订，清单里不该再留着",
                runBlocking { host.textRevisionsForChapter(chapter) }.isEmpty(),
            )
        } finally {
            host.close()
        }
    }

    /**
     * 粗体里的字改回原文：同样等效于删除修订。
     *
     * 卡片重开旧修订时会把选区上的行内结构一起带回来（粗体 / 斜体 / 行内代码），
     * 提交时这些结构原样送回。它们只是原文就有的结构，不算读者这一笔改的样式；
     * 判「改回原文」时不能被它们挡下，否则粗体里改字再改回去仍会留下一条空修订。
     */
    @Test
    fun restoringOriginalTextInBoldDeletesTheRevision() {
        val root = Files.createTempDirectory("orilumn-restore-bold").toFile()
        val host = openHost(writeBook(root, "<p>前面<strong>攥紧</strong>后面。</p>"), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val at = before.indexOf("攥")
            assertTrue("章节里应有待改的字：$before", at >= 0)
            // 卡片第一次改字时就把选区上的行内结构（粗体）一起交上来。
            val boldAt = host.textEditSpans(chapter, at, at + 1)
            assertTrue("前置：改字前选区上应有粗体结构", !boldAt.isNullOrEmpty())
            val edited = runBlocking {
                host.commitTextEdit(
                    chapter = chapter,
                    start = at,
                    endExclusive = at + 1,
                    text = "握",
                    styles = boldAt,
                    currentPage = pos,
                    blocks = null,
                )
            }
            assertTrue("改字应成功：$edited", edited is TextEditOutcome.Success)
            assertEquals("改后正文", before.replace("攥", "握"), body(host, chapter))
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }.single()
            assertTrue("前置：这条修订应记着粗体结构", !revision.styles.isNullOrEmpty())
            // 卡片重开这条修订：行内结构照当前正文带回（粗体）。
            val spans = host.textEditSpans(chapter, revision.charStart, revision.charEnd)
            val restored = runBlocking {
                host.commitTextEdit(
                    chapter = chapter,
                    start = revision.charStart,
                    endExclusive = revision.charEnd,
                    text = "攥",
                    styles = spans,
                    currentPage = pos,
                    blocks = null,
                )
            }
            assertTrue("改回原文应成功：$restored", restored is TextEditOutcome.Success)
            assertEquals("正文应恢复原文", before, body(host, chapter))
            assertTrue(
                "粗体里改回原文同样该删掉修订",
                runBlocking { host.textRevisionsForChapter(chapter) }.isEmpty(),
            )
        } finally {
            host.close()
        }
    }

    /**
     * 在一条修订的**整段末尾**补字（用户复报 2026-11-22）：
     *
     * 「fun 用」这条修订后面补了个「于」，落库的是整段上的一条纯插入，插入点正好是整段终点。
     * 以前整段区间停在插入点之前：重开卡片时绿「于」不在选区里（点它命不中），
     * 删掉它也等于没删（卡片文字比选区多一格，提交是空操作）。现在整段把这条插入算进来。
     */
    @Test
    fun appendingAtTheEndOfARevisionKeepsTheNewTextInItsSegment() {
        for (review in listOf(false, true)) {
            val root = Files.createTempDirectory("orilumn-append-tail").toFile()
            val host = openHost(writeBook(root, "<p>调用 fun 用 一下。</p>"), root, reviewMode = review)
            try {
                val pos = runBlocking { host.open() }!!
                val chapter = pos.chapter
                val before = body(host, chapter)
                val at = before.indexOf("fun 用")
                assertTrue("章节里应找到目标文字：$before", at >= 0)
                // 读者在整段末尾补一个「于」：卡片带出的就是整段改后的文字。
                val appended = commit(host, chapter, at until at + 5, "fun 用于", pos)
                assertTrue("补字应成功：$appended", appended is TextEditOutcome.Success)
                assertEquals(
                    "补上的字进了正文（审阅视图：$review）",
                    before.replace("fun 用", "fun 用于"),
                    body(host, chapter),
                )
                // 重开这条修订：整段（选区 + 卡片文字）必须含刚补的「于」。
                val revision = runBlocking { host.textRevisionsForChapter(chapter) }.single()
                assertEquals("整段文字含补上的字（审阅视图：$review）", "fun 用于", revision.text)
                assertEquals(
                    "整段区间与文字等长，绿字要框得进来（审阅视图：$review）",
                    6,
                    revision.charEnd - revision.charStart,
                )
                assertEquals("整段起点（审阅视图：$review）", at, revision.charStart)
                // 读者把「于」删掉：等效于删除这条修订（恢复原文）。
                val restored = commit(host, chapter, revision.charStart until revision.charEnd, "fun 用", pos)
                assertTrue("删掉补上的字应成功：$restored", restored is TextEditOutcome.Success)
                assertEquals("正文应恢复原文（审阅视图：$review）", before, body(host, chapter))
                assertTrue(
                    "删干净后不该再留着一条空修订（审阅视图：$review）",
                    runBlocking { host.textRevisionsForChapter(chapter) }.isEmpty(),
                )
            } finally {
                host.close()
            }
        }
    }

    /** 零散文字里本来就有 `<br>` 时也要能改（改完换行还在）。 */
    @Test
    fun anonRunWithBrStaysEditable() {
        for (review in listOf(false, true)) {
            val root = Files.createTempDirectory("orilumn-anon-br").toFile()
            val host = openHost(
                writeBook(root, "<h1><span style=\"display:block\">第1章</span>风<br/>起云涌</h1><p>正文。</p>"),
                root,
                reviewMode = review,
            )
            try {
                val pos = runBlocking { host.open() }!!
                val chapter = pos.chapter
                val before = body(host, chapter)
                assertEquals("前置：br 已是真换行", "第1章风\n起云涌正文。", before)
                val at = before.indexOf("云涌")
                assertNotNull("零散文字也应给得出块信息", host.textEditBlocks(chapter, at, at + 2))
                val outcome = commit(host, chapter, at until at + 2, "云海", pos)
                assertTrue("含 br 的零散文字应能改：$outcome", outcome is TextEditOutcome.Success)
                // 审阅空间里原文与新增文字并排（改字 = 划掉旧字、添上新字），普通视图是直接换掉。
                val expected = if (review) "第1章风\n起云涌海正文。" else "第1章风\n起云海正文。"
                assertEquals("改后换行仍在", expected, body(host, chapter))
            } finally {
                host.close()
            }
        }
    }

    /**
     * 删掉书里本来就有的 `<br>`（叶内换行）：审阅视图在断行处留一个红 ¶，两行并成一行。
     * 标题里也一样——这条按字符走，不看块是段落还是标题。
     */
    @Test
    fun deletingBrLeavesRedMarkAndJoinsLines() {
        for (review in listOf(false, true)) {
            val root = Files.createTempDirectory("orilumn-del-br").toFile()
            val host = openHost(
                writeBook(root, "<h1><span style=\"display:block\">第1章</span>风<br/>起云涌</h1><p>正文。</p>"),
                root,
                reviewMode = review,
            )
            try {
                val pos = runBlocking { host.open() }!!
                val chapter = pos.chapter
                val before = body(host, chapter)
                assertEquals("前置：br 已是真换行", "第1章风\n起云涌正文。", before)
                // 卡片里把那一行并回去＝删掉这个叶内换行（卡里的行尾 `\\` 就是它）。
                // 选区是**零散文字那一块** [3,8)：标题的序号是另一块，卡片不会带上它。
                val outcome = commit(host, chapter, 3 until 8, "风起云涌", pos)
                assertTrue("删掉换行应成功：$outcome", outcome is TextEditOutcome.Success)
                if (review) {
                    // 断行处补一个红 ¶；换行本身仍在原处（审阅空间「原文一字不删」），一起标红。
                    assertEquals("原断行处留红 ¶", "第1章风¶\n起云涌正文。", body(host, chapter))
                    assertEquals(
                        "红 ¶ 与它右边那个换行都算在这条修订里",
                        listOf(4 to 6),
                        host.reviewMarks(chapter).map { it.start to it.endExclusive },
                    )
                    assertEquals("痕迹位要给得出来（点按 / 取文字都靠它）", listOf(4), host.reviewBreakOffsets(chapter).toList())
                } else {
                    assertEquals("普通视图直接并成一行", "第1章风起云涌正文。", body(host, chapter))
                    assertTrue("普通视图不留痕迹", host.reviewBreakOffsets(chapter).isEmpty())
                }
            } finally {
                host.close()
            }
        }
    }

    /**
     * 删掉后两段：审阅视图里被删段落仍各成一段（真段界照旧分块），不并成一整段。
     * 只有两边字都保留的单道断行才补红 ¶——这里两道断行两边都有被删的字，
     * 红字本身已经标出删除，不留痕迹符号。
     */
    @Test
    fun deletingTrailingParagraphsKeepsBlockStructureInReview() {
        for (review in listOf(false, true)) {
            val root = Files.createTempDirectory("orilumn-del-paras").toFile()
            val host = openHost(
                writeBook(root, "<p>第一行</p><p>第二行</p><p>第三行</p>"),
                root,
                reviewMode = review,
            )
            try {
                val pos = runBlocking { host.open() }!!
                val chapter = pos.chapter
                assertEquals("前置：三段照排", "第一行第二行第三行", body(host, chapter))
                val outcome = commit(host, chapter, 0 until 9, "第一行", pos)
                assertTrue("删后两段应成功：$outcome", outcome is TextEditOutcome.Success)
                if (review) {
                    // 原文一字不删：三段文字都在，被删的两段红字 + 删除线，各自成段。
                    assertEquals("审阅空间仍是三段文字", "第一行第二行第三行", body(host, chapter))
                    assertEquals(
                        "被删的两段按红字区间标出",
                        listOf(3 to 9),
                        host.reviewMarks(chapter).map { it.start to it.endExclusive },
                    )
                    assertTrue("两道断行都不补 ¶ 痕迹", host.reviewBreakOffsets(chapter).isEmpty())
                    val success = outcome as TextEditOutcome.Success
                    val lines = success.pos?.let { host.pageLines(it) }?.size ?: 0
                    assertEquals("三段仍排成三行", 3, lines)
                } else {
                    assertEquals("普通视图只剩第一段", "第一行", body(host, chapter))
                }
            } finally {
                host.close()
            }
        }
    }

    /**
     * 两段并成一段时只换边界标点（平板原例）：删掉「。」和段界、改成「，」。
     * 左边段只删了边界上的一个字、其余字都保留，不算整段全删，
     * 审阅里段界处仍要补红 ¶，不能仍显示为两段。
     */
    @Test
    fun joiningParagraphsBySwappingBoundaryPunctuationLeavesRedMark() {
        for (review in listOf(false, true)) {
            val root = Files.createTempDirectory("orilumn-join-paras").toFile()
            val host = openHost(
                writeBook(root, "<p>就好比。</p><p>眼前有一根弹簧。</p>"),
                root,
                reviewMode = review,
            )
            try {
                val pos = runBlocking { host.open() }!!
                val chapter = pos.chapter
                assertEquals("前置：两段照排", "就好比。眼前有一根弹簧。", body(host, chapter))
                val outcome = commit(host, chapter, 0 until 12, "就好比，眼前有一根弹簧。", pos)
                assertTrue("两段并成一段应成功：$outcome", outcome is TextEditOutcome.Success)
                if (review) {
                    // 原文一字不删：红「。」、绿「，」、红 ¶ 都在，仍是一段文字。
                    assertEquals("段界处补红 ¶", "就好比。，¶眼前有一根弹簧。", body(host, chapter))
                    assertTrue("红 ¶ 痕迹要给得出来", host.reviewBreakOffsets(chapter).isNotEmpty())
                } else {
                    assertEquals("普通视图并成一段", "就好比，眼前有一根弹簧。", body(host, chapter))
                }
            } finally {
                host.close()
            }
        }
    }

    /**
     * 审阅视图里改过一段，整段重选时卡片不能少字（真书实测：
     * `<h2><span class="sec_num">第十五章</span> 一个不愿意透露姓名的靓仔</h2>`）。
     *
     * 读者在标题后面那段**匿名块**（`display:block` 的章节号之后）里敲一个 `<br>`，审阅视图里
     * 这条修订的区间被撑到整段（两端裁掉的公共字也带上，点哪儿都能开卡），替换文字却只有那个
     * 换行本身。重选整个标题时卡片只剩「第十五章 / `<br>` / …」：匿名块的字一个都不在，读者手里
     * 的卡片和落笔区间对不上，直接确定还会把那一整段字删掉。现在整段的当前文字随区间一起给。
     */
    @Test
    fun reviewRevisionCarriesWholeSegmentText() {
        val html = """
<style>span.sec_num { display: block; font-size: 0.45em; }</style>
<h2><span class="sec_num">第十五章</span> 一个不愿意透露姓名的靓仔</h2>
<p class="calibre2">“咳！咳咳！”</p>
"""
        val cases = listOf(
            "一个不愿意<br>透露姓名的靓仔" to "一个不愿意\n透露姓名的靓仔",
            "一个不愿意透露姓名的帅哥" to "一个不愿意透露姓名的帅哥",
        )
        for ((card, expected) in cases) {
            val root = Files.createTempDirectory("orilumn-segment").toFile()
            val host = openHost(writeBook(root, html), root, reviewMode = true)
            try {
                val pos = runBlocking { host.open() }!!
                val ch = pos.chapter
                val before = body(host, ch)
                val anonAt = before.indexOf("一个不愿意")
                assertTrue("章节里应有标题后面的匿名块：$before", anonAt > 0)
                val anonEnd = anonAt + "一个不愿意透露姓名的靓仔".length
                val out = commit(host, ch, anonAt until anonEnd, card, pos)
                assertTrue("改标题后的匿名块应落库：$out", out is TextEditOutcome.Success)
                val text = body(host, ch)
                val revs = runBlocking { host.textRevisionsForChapter(ch) }
                assertEquals("应只落一条修订", 1, revs.size)
                val r = revs.single()
                // 区间 = 整段（含两端没改的字），文字也必须是这一整段的当前结果。
                assertEquals("卡片区间应从匿名块开头起", anonAt, r.charStart)
                // 审阅空间里区间还带着新写的字 / 痕迹，只会比整段长。
                assertTrue("卡片区间应盖住整个匿名块：${r.charStart}..${r.charEnd}", r.charEnd >= anonEnd)
                assertEquals("卡片文字 = 这一整段的当前结果", expected, r.text)
                // 段内换行在卡片里是 `<br>`（**上一行里的一串字**，不是另起一行）。
                assertEquals(
                    "段内换行写回卡片是 <br>，块不分家",
                    expected.replace("\n", "<br>"),
                    InlineMarkup.show(listOf(InlineMarkup.Segment(r.text)), emptyList()),
                )
                // 重开这条修订、一个字不改直接确定：正文必须原样（之前的实现会删掉整段、还漏进一个 ¶）。
                val again = runBlocking { host.commitTextEdit(ch, r.charStart, r.charEnd, r.text, null, pos, null, null) }
                assertTrue("重开旧修订直接确定应成功：$again", again is TextEditOutcome.Success)
                assertEquals("重开旧修订直接确定必须恒等", text, body(host, ch))
            } finally {
                host.close()
            }
        }
    }

    /** 直接挂在 `<body>` 下的文字不能整段消失（它得先看得见，才谈得上选中、修改）。 */
    @Test
    fun bodyLevelStrayTextIsKept() {
        val root = Files.createTempDirectory("orilumn-body-text").toFile()
        val host = openHost(writeBook(root, "卷首零散文字。<p>正文段落。</p>卷尾零散文字。"), root)
        try {
            val pos = runBlocking { host.open() }!!
            val text = body(host, pos.chapter)
            assertTrue("body 直接子级的文字要进正文：$text", text.contains("卷首零散文字。"))
            assertTrue("body 直接子级的文字要进正文：$text", text.contains("卷尾零散文字。"))
            assertTrue("正文段落照旧", text.contains("正文段落。"))
        } finally {
            host.close()
        }
    }

    /** 真要合并 / 拆段被拒时，提示语说的是**实际挡路的那一叶**，不能一律推给图片、表格。 */
    @Test
    fun mergeRejectionNamesTheRealCulprit() {
        val root = Files.createTempDirectory("orilumn-merge-msg").toFile()
        val host = openHost(
            writeBook(root, "<h1><span style=\"display:block\">第1章</span>风起云涌</h1><p>正文。</p>"),
            root,
        )
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val at = body(host, chapter).indexOf("章风起")
            // 把块叶尾部与零散文字开头拼成一段：真要合并，拒绝并说清楚是「零散文字」挡的路。
            val outcome = runBlocking {
                host.commitTextEdit(
                    chapter = chapter, start = at, endExclusive = at + 3,
                    text = "章风起", styles = null, currentPage = pos,
                )
            }
            assertTrue("应被拒：$outcome", outcome is TextEditOutcome.Rejected)
            val reason = (outcome as TextEditOutcome.Rejected).reason
            assertTrue("提示要指向零散文字，而不是图片、表格：$reason", reason.contains("零散文字"))
            assertFalse("不该再误报图片、表格：$reason", reason.contains("图片") || reason.contains("表格"))
        } finally {
            host.close()
        }
    }

    @Test
    fun wholeTableEditsThroughCard() {
        val root = Files.createTempDirectory("orilumn-table").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }
            assertNotNull("开书应落位", pos)
            val chapter = pos!!.chapter
            val before = body(host, chapter)
            assertTrue(before.contains("甲一") && before.contains("丙四"))
            val shots = File("build/table-edit")
            host.pageLines(pos)?.let { savePage(it, File(shots, "1-before.png")) }

            val (range, blocks) = tableBlocks(host, chapter, before)
            val card = cardText(before, blocks)
            assertTrue("普通表应显示成管道行：$card", card.startsWith("| 甲一 | 乙一 | 丙一 |"))
            assertEquals(4, lines(card).size)

            // 1) 删整行（第二行）。
            val deleted = lines(card).filterNot { it.contains("乙二") }.joinToString("\n")
            val outcome = commit(host, chapter, range, deleted, pos)
            assertTrue("删行应成功：$outcome", outcome is TextEditOutcome.Success)
            val afterDelete = body(host, chapter)
            assertFalse("被删的行应从正文消失", afterDelete.contains("甲二"))
            assertTrue("其余行仍在", afterDelete.contains("甲三") && afterDelete.contains("甲四"))
            assertTrue("表外段落不受影响", afterDelete.contains("表格前面的段落"))
            // 落到页面上：重排后的行里不再有被删那一行（不是只有内存文字变了）。
            val landed = (outcome as TextEditOutcome.Success).pos
            val pageText = landed?.let { host.pageLines(it)?.joinToString("") { l -> l.text } }
            assertNotNull("删行后应拿到重排页", pageText)
            assertFalse("页面上也不应再画出被删的行", pageText!!.contains("甲二"))
            assertTrue("页面仍画着其余行", pageText.contains("甲三"))
            host.pageLines(landed)?.let { savePage(it, File(shots, "2-after-delete-row.png")) }

            // 2) 加整行（补在末尾）。
            val (range2, blocks2) = tableBlocks(host, chapter, afterDelete, expectedRows = 3)
            val card2 = cardText(afterDelete, blocks2)
            val added = card2 + "\n| 新甲 | 新乙 | 新丙 |"
            val outcome2 = commit(host, chapter, range2, added, pos)
            assertTrue("加行应成功：$outcome2", outcome2 is TextEditOutcome.Success)
            val afterAdd = body(host, chapter)
            assertTrue("新行应写进正文", afterAdd.contains("新甲") && afterAdd.contains("新丙"))
            val pageAfterAdd = (outcome2 as TextEditOutcome.Success).pos
                ?.let { host.pageLines(it)?.joinToString("") { l -> l.text } }
            assertTrue("新行应画到页面上", pageAfterAdd?.contains("新甲") == true)

            // 3) 每行加一列（4 行 × 4 格，网格仍自洽）。
            val (range3, blocks3) = tableBlocks(host, chapter, afterAdd)
            val card3 = cardText(afterAdd, blocks3)
            val wide = lines(card3).joinToString("\n") { it.dropLast(1) + "| 新列 |" }
            assertTrue(commit(host, chapter, range3, wide, pos) is TextEditOutcome.Success)
            val afterWide = body(host, chapter)
            assertEquals("每个新格都应落进正文", 4, Regex("新列").findAll(afterWide).count())

            // 4) 网格不自洽（只给某一行删格）→ 规划层拒绝。
            val (range4, blocks4) = tableBlocks(host, chapter, afterWide)
            val card4 = cardText(afterWide, blocks4)
            val broken = lines(card4).mapIndexed { i, l ->
                if (i == 1) "| 甲三 | 乙三 | 丙三 |" else l
            }.joinToString("\n")
            val rejected = commit(host, chapter, range4, broken, pos)
            assertTrue("列数对不齐应拒绝：$rejected", rejected is TextEditOutcome.Rejected)
            assertEquals("拒绝后正文不应变化", afterWide, body(host, chapter))

            // 5) 删整表（卡片清空）。
            val (range5, _) = tableBlocks(host, chapter, afterWide)
            assertTrue(commit(host, chapter, range5, "", pos) is TextEditOutcome.Success)
            val afterRemove = body(host, chapter)
            assertFalse("整张表的字都应消失", afterRemove.contains("甲一") || afterRemove.contains("新甲"))
            assertTrue("表前表后的段落仍在", afterRemove.contains("表格前面的段落") &&
                afterRemove.contains("表格后面的段落"))
        } finally {
            host.close()
        }
    }

    /**
     * 只选中**一行**、把这一行删掉：卡片里只有这一行，提交时把未选中的行一起拼回整张表
     * 再校验 / 重建。这是真机复报「只选一行删不掉」的回归。
     */
    @Test
    fun deletingOneSelectedRowThroughCard() {
        val root = Files.createTempDirectory("orilumn-table-one-row").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            assertTrue(before.contains("甲二"))
            val hit = before.indexOf("甲二")
            val row = host.textEditBlocks(chapter, hit, hit + 1)?.firstOrNull { it.table != null }
            assertNotNull("选区应命中表格行", row)
            // 只给这一行的区间（不是整张表）：卡片只列这一行。
            val rowRange = row!!.start until row.endExclusive
            val card = cardText(before, listOf(row))
            assertEquals("卡片只应有一行", 1, lines(card).size)

            val outcome = commit(host, chapter, rowRange, "", pos)
            assertTrue("只选一行删行应成功：$outcome", outcome is TextEditOutcome.Success)
            val after = body(host, chapter)
            assertFalse("被删的行应从正文消失", after.contains("甲二"))
            assertTrue("其余行仍在", after.contains("甲一") && after.contains("甲三") && after.contains("甲四"))
            assertTrue("表外段落不受影响", after.contains("表格前面的段落"))
            val landed = (outcome as TextEditOutcome.Success).pos
            val page = landed?.let { host.pageLines(it)?.joinToString("") { l -> l.text } }
            assertFalse("页面上也不应再画出被删的行", page?.contains("甲二") == true)
        } finally {
            host.close()
        }
    }

    /** 合并单元格：卡片走基本 HTML 行，改字照常；删行时 rowspan 越过末行必须拒绝。 */
    @Test
    fun mergedCellsRoundTripAndRowspanGuard() {        val root = Files.createTempDirectory("orilumn-table-merged").toFile()
        val host = openHost(writeBook(root, MERGED_BODY), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            assertTrue(before.contains("跨行甲"))
            val (range, blocks) = tableBlocks(host, chapter, before, expectedRows = 3, probe = "乙二")
            val card = cardText(before, blocks)
            assertTrue(
                "合并格应显示成基本 HTML：$card",
                card.contains("<tr>") && card.contains("rowspan=\"2\"") && card.contains("colspan=\"2\""),
            )
            assertTrue("格内文字照旧看得见", card.contains("合并甲") && card.contains("跨行甲"))

            // 改一个格里的字：结构不变，照样走整表通道。
            val edited = card.replace("丙三", "丙三改")
            val editOutcome = commit(host, chapter, range, edited, pos)
            assertTrue("改格内文字应成功：$editOutcome", editOutcome is TextEditOutcome.Success)
            val afterEdit = body(host, chapter)
            assertTrue(afterEdit.contains("丙三改"))
            assertTrue("合并格本身不动", afterEdit.contains("跨行甲") && afterEdit.contains("合并甲"))

            // 删末行但不改 rowspan=2：rowspan 越过末行 ⇒ 拒绝。
            val (range2, blocks2) = tableBlocks(host, chapter, afterEdit, expectedRows = 3, probe = "乙二")
            val card2 = cardText(afterEdit, blocks2)
            val orphan = lines(card2).dropLast(1).joinToString("\n")
            val rejected = commit(host, chapter, range2, orphan, pos)
            assertTrue("rowspan 越过末行应拒绝：$rejected", rejected is TextEditOutcome.Rejected)
            assertEquals("拒绝后正文不变", afterEdit, body(host, chapter))

            // 把 rowspan 收成 1 再删末行：网格自洽，放行。
            val fixed = lines(card2).dropLast(1).joinToString("\n")
                .replace("rowspan=\"2\"", "rowspan=\"1\"")
            val outcome = commit(host, chapter, range2, fixed, pos)
            assertTrue("收掉 rowspan 后应放行：$outcome", outcome is TextEditOutcome.Success)
            val afterDelete = body(host, chapter)
            assertFalse("末行应消失", afterDelete.contains("乙三"))
            assertTrue("其余格仍在", afterDelete.contains("跨行甲") && afterDelete.contains("乙二"))
            val page = (outcome as TextEditOutcome.Success).pos
                ?.let { host.pageLines(it)?.joinToString("") { l -> l.text } }
            assertFalse("页面上也不应再有末行", page?.contains("乙三") == true)
        } finally {
            host.close()
        }
    }

    /**
     * 表头 + 格内行内标记：卡片走管道行时要把 `<code>` / `<em>` 摊成 markdown 语法糖，
     * 表头用 markdown 分隔行往返（提交后仍是 `<th>`），整表区间一直盖到最后一格。
     */
    @Test
    fun tableHeaderAndInlineMarkupRoundTripThroughCard() {
        val root = Files.createTempDirectory("orilumn-table-markup").toFile()
        val host = openHost(writeBook(root, MARKUP_BODY), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val (range, blocks) = tableBlocks(host, chapter, before, expectedRows = 3, probe = "计算结果")
            assertEquals("整表区间应盖到最后一格的最后一个字", range.last + 1, blocks.last().endExclusive)
            assertTrue("最后一格应完整落在整表区间里", blocks.last().endExclusive - blocks.last().start >= "初始化AND计算结果".length)

            val spans = host.textEditSpans(chapter, range.first, range.last + 1)
            assertNotNull("表格行的行内结构应拿得到", spans)
            val card = cardText(before, blocks, range.first, spans!!)
            val cardLines = lines(card)
            assertEquals("表头应是管道行", "| 功能 | 通过访问 |", cardLines[0])
            assertEquals("格内代码应摊成反引号", "| `let` | `it` |", cardLines[1])
            assertTrue("格内斜体应摊成星号：$card", card.contains("初始化*AND*计算结果"))
            assertFalse("不应退回标签形式：$card", card.contains("<code>") || card.contains("<em>"))
            assertTrue("表头格应带 `<th>` 信息", blocks.first().table!!.cells.all { it.header })

            // 改一格的字并提交：表头在管道行里看不见，但提交时按原位补回，`<th>` 不会悄悄变成普通格。
            val edited = card.replace("计算结果", "计算结果改")
            val outcome = commit(host, chapter, range, edited, pos)
            assertTrue("改字应成功：$outcome", outcome is TextEditOutcome.Success)
            val after = body(host, chapter)
            assertTrue("新写的字应落进正文", after.contains("计算结果改"))

            val (range2, blocks2) = tableBlocks(host, chapter, after, expectedRows = 3, probe = "计算结果改")
            val reopened = cardText(after, blocks2)
            assertTrue("改过的字应回显", reopened.contains("计算结果改"))
            assertTrue("表头文字仍在", reopened.startsWith("| 功能 | 通过访问 |"))
            assertTrue("重开卡片仍是管道行（没有多余的分隔行）", lines(reopened).size == 3)
            assertTrue("提交后表头仍是 `<th>`", blocks2.first().table!!.cells.all { it.header })
            assertEquals("整表区间应仍盖到最后一格", range2.last + 1, blocks2.last().endExclusive)
        } finally {
            host.close()
        }
    }

    /**
     * 审阅视图（默认阅读视图在平板）里，整表结构修订必须**显示被删掉的内容**。
     *
     * 删掉一行后切到审阅空间：被删的那一行仍留在表里（红字 + 删除线），没改的行照旧，
     * 整表在审阅空间里比正常视图多出被删文字——与其他文字的审阅显示完全同一套口径。
     */
    @Test
    fun reviewModeKeepsDeletedTableContent() {
        val root = Files.createTempDirectory("orilumn-table-review").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val (range, blocks) = tableBlocks(host, chapter, before)
            val card = cardText(before, blocks)
            val deleted = lines(card).filterNot { it.contains("乙二") }.joinToString("\n")
            assertTrue(commit(host, chapter, range, deleted, pos) is TextEditOutcome.Success)
            val normalText = body(host, chapter)
            assertFalse("正常视图里被删的行已经不在", normalText.contains("乙二"))

            val landed = runBlocking { host.switchReviewMode(true, chapter, 0) }
            assertNotNull("应能切到审阅空间", landed)
            assertTrue(host.isReviewMode())
            val reviewText = body(host, chapter)
            assertTrue("审阅空间里被删的行要留在原处：$reviewText", reviewText.contains("乙二"))
            assertTrue("其余行照旧在", reviewText.contains("甲二") && reviewText.contains("甲四"))
            assertTrue("审阅空间比正常视图长（原文一字不删）", reviewText.length > normalText.length)
            val marks = host.reviewMarks(chapter)
            assertTrue("被删的表内容应标红（红字 + 删除线）", marks.any { it.deleted })
            assertFalse("这次只删了内容，没有新增", marks.any { !it.deleted })
        } finally {
            host.close()
        }
    }

    /**
     * 审阅视图里「点按只认改过的那一行」的前提：改动痕迹只落在真正改到的行里，
     * 一行都没改过的行不在任何痕迹的范围内。
     *
     * 点按命中用它分「修改区域」与「表格其他区域」：前者进修订状态，后者不响应。
     */
    @Test
    fun reviewMarksCoverOnlyChangedTableRow() {
        val root = Files.createTempDirectory("orilumn-table-review-marks").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val (range, blocks) = tableBlocks(host, chapter, before)
            val card = cardText(before, blocks).replace("乙二", "乙二改")
            assertTrue(commit(host, chapter, range, card, pos) is TextEditOutcome.Success)

            assertNotNull(runBlocking { host.switchReviewMode(true, chapter, 0) })
            val reviewText = body(host, chapter)
            val marks = host.reviewMarks(chapter)
            assertTrue("改过的格应带痕迹：$marks", marks.isNotEmpty())

            val changed = reviewText.indexOf("乙二改")
            assertTrue("审阅空间里改过的格是「原文 + 改后」：$reviewText", changed >= 0)
            assertTrue(
                "新写的字要落在痕迹里（绿字）：$marks",
                marks.any { !it.deleted && changed < it.endExclusive && it.start < changed + 3 },
            )
            assertEquals("这次只添了一个字", 1, marks.size)

            // 行级判据（UI 点按命中同一条）：改过的那一行与痕迹相交，别行不相交。
            // 同一行里没改过的格（甲二 / 丙二）也算修改区域——改一格常常只改一两个字，
            // 读者点这一行里其他字同样要开修订卡；没改过的**整行**才不响应。
            fun rowAt(at: Int) = host.textEditBlocks(chapter, at, at + 1)!!.first()
            for (text in listOf("甲一", "丙一", "乙二改", "甲二", "丙二", "甲三", "丙四")) {
                val at = reviewText.indexOf(text)
                assertTrue("审阅空间里应仍有 $text：$reviewText", at >= 0)
                val row = rowAt(at)
                val touched = marks.any { it.start < row.endExclusive && row.start < it.endExclusive }
                if (text in setOf("乙二改", "甲二", "丙二")) {
                    assertTrue("改过的行里 $text 也算修改区域：${row.start}-${row.endExclusive} $marks", touched)
                } else {
                    assertFalse("没改过的行 $text 不该算修改区域：${row.start}-${row.endExclusive} $marks", touched)
                }
            }
        } finally {
            host.close()
        }
    }

    /**
     * 点按「表格里的修改区域」要进修订状态、带出之前的改动（真机复报：点了没反应）。
     *
     * 这里把 UI 点按决策的三步照原样走一遍（`tryOpenReviewEditAt` 用的就是它们）：
     * 1. 点到的字落在本章某条修订的整段里 ⇒ 命中这条修订；
     * 2. 审阅视图里按点到的行开行卡片（`tableRowScope`），卡片文字是**改完的那一行**；
     * 3. 一行都没改过的格：痕迹碰不到它 ⇒ 不进修订卡（连同不翻页由 UI 吞掉这次点按）。
     */
    @Test
    fun reviewTapOnChangedTableRowOpensRowCard() {
        val root = Files.createTempDirectory("orilumn-table-review-tap").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val (range, blocks) = tableBlocks(host, chapter, before)
            val card = cardText(before, blocks).replace("乙二", "乙二改")
            assertTrue(commit(host, chapter, range, card, pos) is TextEditOutcome.Success)

            assertNotNull(runBlocking { host.switchReviewMode(true, chapter, 0) })
            val reviewText = body(host, chapter)
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }
                .single { it.editedBlocks.firstOrNull()?.startsWith("T") == true }
            val marks = host.reviewMarks(chapter)

            /** 点按命中的第一步：这个字在不在某条修订的整段里。 */
            fun hit(at: Int) = at >= revision.charStart && at < revision.charEnd

            fun rowOf(text: String): Pair<Int, TextEditBlock> {
                val at = reviewText.indexOf(text)
                assertTrue("审阅空间里应仍有 $text：$reviewText", at >= 0)
                return at to host.textEditBlocks(chapter, at, at + 1)!!.first()
            }

            // 改过的格：命中修订，按点到的行开卡片，卡片带出改后的内容。
            val (changedAt, _) = rowOf("乙二改")
            assertTrue("点改过的格应命中修订：$changedAt in [${revision.charStart},${revision.charEnd})", hit(changedAt))
            val scope = host.tableRowScope(chapter, revision.id, changedAt, changedAt + 1)
            assertNotNull("改过的那一行应能开行卡片", scope)
            val rowCard = tableRowCardOf(revision, scope!!)
            assertNotNull("行卡片应能拼出来", rowCard)
            assertTrue("卡片带出之前的改动：${rowCard!!.text}", rowCard.text.contains("乙二改"))
            assertFalse("行卡片不是整张表：${rowCard.text}", rowCard.text.contains("甲三"))

            // 没改过的行：也在整条修订的整段里（整张表是一条修订），但痕迹碰不到它 ⇒ 不进修订卡。
            val (plainAt, plainRow) = rowOf("甲三")
            assertTrue("整张表都是同一条修订：$plainAt in [${revision.charStart},${revision.charEnd})", hit(plainAt))
            assertFalse(
                "一行都没改过 ⇒ 不算修改区域：${plainRow.start}-${plainRow.endExclusive} $marks",
                marks.any { it.start < plainRow.endExclusive && plainRow.start < it.endExclusive },
            )
        } finally {
            host.close()
        }
    }

    /**
     * 审阅视图里点「删掉的那一行」：卡片是空白插入位置，正文必须框住那一排红字。
     *
     * 用户定口：卡片空白可以（这一行在上次修改里已经不存在了），但正文不能也跟着空着——
     * 点按命中的那一行块就是选区（`tryOpenReviewEditAt` 用它 `selectRange`），
     * 读者一眼看得出自己正在改哪儿。
     */
    @Test
    fun reviewTapOnDeletedTableRowFramesTheRedRow() {
        val root = Files.createTempDirectory("orilumn-table-review-deleted").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val (range, blocks) = tableBlocks(host, chapter, before)
            val card = cardText(before, blocks)
            val deleted = lines(card).filterNot { it.contains("乙二") }.joinToString("\n")
            assertTrue(commit(host, chapter, range, deleted, pos) is TextEditOutcome.Success)

            assertNotNull(runBlocking { host.switchReviewMode(true, chapter, 0) })
            val reviewText = body(host, chapter)
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }
                .single { it.editedBlocks.firstOrNull()?.startsWith("T") == true }
            val at = reviewText.indexOf("乙二")
            assertTrue("审阅空间里删掉的行仍在（红字）：$reviewText", at >= 0)
            assertTrue("点它应命中修订：$at in [${revision.charStart},${revision.charEnd})", at in revision.charStart until revision.charEnd)

            val row = host.textEditBlocks(chapter, at, at + 1)!!.first()
            assertTrue("删掉的行应是一块正文（选框框得住）：$row", row.endExclusive > row.start)
            assertTrue(
                "选框里的字就是那一排红字：${reviewText.substring(row.start, row.endExclusive)}",
                reviewText.substring(row.start, row.endExclusive).contains("乙二"),
            )

            val scope = host.tableRowScope(chapter, revision.id, at, at + 1)
            assertNotNull("删掉的行应能开行卡片", scope)
            assertTrue("点的是删掉的行 ⇒ 卡片是插入位置", scope!!.isInsertion)
            assertEquals(
                "行卡片空白（这一行在改完的表里已经不存在）",
                "",
                tableRowCardOf(revision, scope)!!.text,
            )
        } finally {
            host.close()
        }
    }

    /**
     * 审阅视图里重开整表结构修订：卡片带出**改完的那张表**，再改一次仍按原书那张表提交。
     *
     * 真机复报：先删过一行（表上压着一条整表结构修订），进审阅视图再清空一行，
     * 整张表连同其余行都没了。根因是审阅分支把选区扩到整条修订的原书区间（整张原始表），
     * 卡片里却只有一行——规划层把「一行清空」当成了「整表删空」。现在重开卡片走的是
     * 改后的整张表，清空一行就是删那一行，其余行原样留下。
     */
    @Test
    fun reviewModeReeditingStructurallyChangedTableKeepsOtherRows() {
        val root = Files.createTempDirectory("orilumn-table-review-row").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val (range, blocks) = tableBlocks(host, chapter, before)
            val card = cardText(before, blocks)
            val deleted = lines(card).filterNot { it.contains("乙二") }.joinToString("\n")
            assertTrue(commit(host, chapter, range, deleted, pos) is TextEditOutcome.Success)

            val landedReview = runBlocking { host.switchReviewMode(true, chapter, 0) }
            assertNotNull("应能切到审阅空间", landedReview)
            assertTrue(host.isReviewMode())
            val reviewText = body(host, chapter)
            assertTrue("其余行还在", reviewText.contains("甲三") && reviewText.contains("甲四"))

            // 点按表上改动痕迹 = 重开这条整表修订：卡片带出改后的整张表（乙二已不在）。
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }
                .first { it.editedBlocks.firstOrNull()?.startsWith("T") == true }
            val segments = orilumn.reader.engine.revision.RevisionBlocks
                .cardSegments(revision.editedText, revision.editedBlocks)
            assertNotNull("整表修订应能还原成表格行", segments)
            val reopened = InlineMarkup.show(segments!!, emptyList())
            assertTrue("重开卡片应显示改后的表：$reopened", reopened.contains("甲一"))
            assertTrue(reopened.contains("甲三") && reopened.contains("甲四"))
            assertFalse("被删的旧行不应出现在改后表里", reopened.contains("乙二"))

            // 再清空一行（甲三）：只删这一行，其余行（甲一 / 甲四）必须还在。
            val cleared = lines(reopened).filterNot { it.contains("甲三") }.joinToString("\n")
            val outcome = commit(host, chapter, revision.charStart until revision.charEnd, cleared, landedReview)
            assertTrue("审阅视图里重改整表应成功：$outcome", outcome is TextEditOutcome.Success)

            val after = body(host, chapter)
            assertTrue("整张表不能消失", after.contains("甲一"))
            assertTrue("其他行仍在", after.contains("甲四"))
            assertTrue("表外段落不受影响", after.contains("表格前面的段落"))
            val back = runBlocking { host.switchReviewMode(false, chapter, 0) }
            assertNotNull("应能切回正常视图", back)
            host.pageLines(back!!)
            // 文本投影在后台回填，刚切完可能还没就绪（与上面普通改字那条一样等一拍）。
            var normalText = body(host, chapter)
            var waited = 0
            while (normalText.isEmpty() && waited < 2_000) {
                Thread.sleep(20)
                waited += 20
                host.pageLines(back)
                normalText = body(host, chapter)
            }
            assertTrue("正常视图里表还在", normalText.contains("甲一") && normalText.contains("甲四"))
            assertFalse("两次删掉的行都不在", normalText.contains("乙二") || normalText.contains("甲三"))
        } finally {
            host.close()
        }
    }

    /**
     * 审阅视图里再改一次整表：留下的行仍指向原书那一行（行 / 格样式、格内行内元素都不丢）。
     *
     * 真机复报的另一半：第一次改过的行对不上原书文字，第二次重开时会被当成「读者新加的行」，
     * 重放按新行处理，`<code>` / `<em>` 这些格内元素就没了。`rowSources` 必须顺着上一条整表修订
     * 折回原书行号。
     */
    @Test
    fun reviewModeReeditingTableKeepsRemainingRowSources() {
        val root = Files.createTempDirectory("orilumn-table-review-source").toFile()
        val host = openHost(writeBook(root, MARKUP_BODY), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val (range, blocks) = tableBlocks(host, chapter, before, expectedRows = 3, probe = "run")
            val card = cardText(before, blocks)
            // 第一次：删掉表头行，留下 let / run 两行。
            val first = lines(card).filterNot { it.contains("功能") }.joinToString("\n")
            assertTrue(commit(host, chapter, range, first, pos) is TextEditOutcome.Success)

            val reviewPos = runBlocking { host.switchReviewMode(true, chapter, 0) }
            assertNotNull("应能切到审阅空间", reviewPos)
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }
                .first { it.editedBlocks.firstOrNull()?.startsWith("T") == true }
            val segments = orilumn.reader.engine.revision.RevisionBlocks
                .cardSegments(revision.editedText, revision.editedBlocks)!!
            val reopened = InlineMarkup.show(segments, emptyList())
            // 第二次：再删掉 run 行，只留 let 行（原书第 2 行，0 起下标 1）。
            val second = lines(reopened).filterNot { it.contains("run") }.joinToString("\n")
            val outcome = commit(host, chapter, revision.charStart until revision.charEnd, second, reviewPos)
            assertTrue("重改整表应成功：$outcome", outcome is TextEditOutcome.Success)

            val fresh = runBlocking { host.textRevisionsForChapter(chapter) }
                .first { it.editedBlocks.firstOrNull()?.startsWith("T") == true }
            assertEquals("留下的 let 行应仍来自原书第 2 行", listOf(1), fresh.rowSources)

            val back = runBlocking { host.switchReviewMode(false, chapter, 0) }!!
            host.pageLines(back)
            var normalText = body(host, chapter)
            var waited = 0
            while (normalText.isEmpty() && waited < 2_000) {
                Thread.sleep(20)
                waited += 20
                host.pageLines(back)
                normalText = body(host, chapter)
            }
            assertTrue("let 行还在", normalText.contains("let"))
            assertFalse("run 行已删", normalText.contains("run"))
            // 格内行内元素仍在：`let` 应仍带 `<code>` 结构（否则重放把它当新行重建了）。
            val hit = normalText.indexOf("let")
            val spans = host.textEditSpans(chapter, hit, hit + 3).orEmpty()
            assertTrue("let 的 code 结构应保留：$spans", spans.any { it.sig.tag == "code" })
        } finally {
            host.close()
        }
    }

    /**
     * 字一个没改、只给一段字整段加粗（用户复报：卡片里只剩普通文字，与审阅视图对不上）。
     *
     * 修改卡重开旧修订时，靠「书里这一段原来有没有这个元素」认出读者这次新写的标记
     * （`FormatTraces.freshSpans` → `splitAmbientSpans`）。这里验宿主这一环能把它取回来：
     * 原来没有行内元素 ⇒ 空表（新写的 `**` 因此必须摊开），而不是 null（取不到，卡片不敢显示）。
     */
    @Test
    fun markupOnlyRevisionExposesTheOriginalSpansToTheCard() {
        val root = Files.createTempDirectory("orilumn-markup-card").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val at = before.indexOf("表格前面的段落。")
            assertTrue("章节里应找到目标段落", at >= 0)
            val parsed = InlineMarkup.parse("**表格**")
            assertTrue("卡片文字应能解析：${parsed.errors}", parsed.ok)
            val outcome = runBlocking {
                host.commitTextEdit(
                    chapter = chapter, start = at, endExclusive = at + 2,
                    text = parsed.text, styles = parsed.spans, currentPage = pos,
                    blocks = parsed.segments,
                )
            }
            assertTrue("只加标记的提交应成功：$outcome", outcome is TextEditOutcome.Success)
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }.single()
            assertEquals("表格", revision.text)
            assertEquals("strong", revision.styles?.single()?.style?.tag)
            val old = host.textRevisionOriginalSpans(chapter, revision.id)
            assertEquals("书里那一段原来没有行内元素", emptyList<InlineMarkup.StyleSpan>(), old)
            // 文字一个没变（只有粗体是新的），重开卡片用的仍是这条修订。
            assertEquals(before, body(host, chapter))
            // 审阅视图（用户复报就在那里）：原书结构同样取得到，且修订区间与修订文字等长——
            // `revisionCardOf` 只有在这两个长度一致时才拿原书结构回比。
            runBlocking { host.switchReviewMode(true, chapter, 0) }!!
            val reviewRevision = runBlocking { host.textRevisionsForChapter(chapter) }.single()
            assertEquals(
                "审阅视图里这条修订也应取到空的原书结构（不是 null）",
                emptyList<InlineMarkup.StyleSpan>(),
                host.textRevisionOriginalSpans(chapter, reviewRevision.id),
            )
        } finally {
            host.close()
        }
    }

    /**
     * `<code>getPriceInEuros()</code>` 里只把 `Price` 加粗（用户复报）。
     *
     * 提交走与 `ReaderScreen.commitTextEdit` 同一条口径：正好盖住整张卡的行内元素是「隐形元素」，
     * 卡里不显示标记、提交时原样套回，读者只写了 `**`。审阅视图里那对绿 `**` 必须排在原位
     * （`get**Price**InEuros()`），不能整段挪到代码后面——早先呈 `getPriceInEuros()****`，
     * 正文的字序也跟着被改掉。
     */
    @Test
    fun boldInsideInlineCodeKeepsTextOrderInReviewSpace() {
        val root = Files.createTempDirectory("orilumn-inline-order").toFile()
        val host = openHost(writeBook(root, CODE_BODY), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val at = before.indexOf("Price")
            assertTrue("章节里应找到目标词：$before", at >= 0)
            val spans = host.textEditSpans(chapter, at, at + 5)
            assertNotNull("选区内应取到 <code> 结构", spans)
            val parsed = InlineMarkup.parse("**Price**")
            assertTrue("卡片文字应能解析：${parsed.errors}", parsed.ok)
            // 隐形元素（整段覆盖、卡片里看不见）原样套回 + 属性补回，与阅读面同一条算法。
            val ambient = spans!!.filter {
                it.start <= 0 && it.endExclusive >= parsed.text.length
            }
            val restored = InlineMarkup.restore(
                spans.filterNot { it in ambient }, parsed.spans, spans,
            )
            val styles = ambient.map {
                InlineMarkup.StyleSpan(0, parsed.text.length, it.sig)
            } + restored
            val outcome = runBlocking {
                host.commitTextEdit(
                    chapter = chapter, start = at, endExclusive = at + 5,
                    text = parsed.text, styles = styles, currentPage = pos,
                    blocks = parsed.segments,
                )
            }
            assertTrue("只加粗的提交应成功：$outcome", outcome is TextEditOutcome.Success)
            assertEquals("正文的字一个都不许挪", before, body(host, chapter))
            // 修订清单的一行取的是同一份审阅空间数据：只改了标记的修订（两端文字一模一样）
            // 按快照做字符差异一条颜色都出不来，清单会显示成普通文字，与审阅视图对不上。
            // 清单是在**普通视图**里打开的，所以不开审阅也要取得到。
            val revision = runBlocking { host.textRevisionsForBook() }.orEmpty()
                .firstOrNull { it.chapter == chapter }
            assertNotNull("提交后应有一条修订", revision)
            val excerpt = host.textRevisionReviewExcerpt(chapter, revision!!.id)
            assertNotNull("清单行应取到审阅空间那一段", excerpt)
            assertEquals("**Price**", excerpt!!.text)
            val green = excerpt.inserted.toList().chunked(2).map { it[0] until it[1] }
            assertEquals(listOf(0 until 2, 7 until 9), green)
            assertNotNull(
                "应能切到审阅空间",
                runBlocking { host.switchReviewMode(true, chapter, 0) },
            )
            val review = body(host, chapter)
            assertTrue(
                "审阅空间的绿标记要排在原词两侧，不能跑到段尾：$review",
                review.contains("调用get**Price**InEuros()取得价格。"),
            )
            // 绿标记的区间也要跟着字走：正好圈住两对 `**`，不能落在别处。
            val origin = review.indexOf("get**Price**InEuros()")
            assertTrue("审阅文字里应找得到原位：$review", origin >= 0)
            val fresh = host.reviewMarks(chapter).filter { !it.deleted }
            for (r in listOf(origin + 3 until origin + 5, origin + 10 until origin + 12)) {
                assertTrue(
                    "绿标记应正好圈住 \"**\"（$r）：$fresh",
                    fresh.any { it.start <= r.first && it.endExclusive >= r.last + 1 },
                )
            }
        } finally {
            host.close()
        }
    }

    /**
     * 反过来：这一段**本来就**在 `<code>` 里（读者在里面改字）。
     *
     * 原书结构里就该看见这个 `code`——修改卡据此把它当「隐形」（整段覆盖、又不是新写的）。
     * 与上面那条合起来是同一个判据的两个方向（见 `FormatTraces.freshSpans`）。
     *
     * 注意这里必须真的改字：原样确认是空操作（不落修订），也就没有「这条修订的原书结构」可查。
     */
    @Test
    fun bookMarkupInsideTheSelectionIsExposedToTheCard() {
        val root = Files.createTempDirectory("orilumn-markup-original").toFile()
        val host = openHost(writeBook(root, INLINE_BODY), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val at = before.indexOf("代码")
            assertTrue("章节里应找到目标文字", at >= 0)
            val spans = host.textEditSpans(chapter, at, at + 2)
            assertNotNull("选区内应取到 <code> 结构", spans)
            val outcome = runBlocking {
                host.commitTextEdit(
                    chapter = chapter, start = at, endExclusive = at + 2,
                    text = "符号", styles = spans, currentPage = pos,
                )
            }
            assertTrue("改字应成功：$outcome", outcome is TextEditOutcome.Success)
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }.single()
            val old = host.textRevisionOriginalSpans(chapter, revision.id)
            assertNotNull("原书结构应取得到", old)
            assertEquals("书里本来就有 <code>", listOf("code"), old!!.map { it.sig.tag })
        } finally {
            host.close()
        }
    }

    @Test
    fun mixedTextAndTablePartsCommitTogether() {
        val root = Files.createTempDirectory("orilumn-mixed-edit").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val (range, blocks) = tableBlocks(host, chapter, before)
            val card = cardText(before, blocks)
            // 先删掉一行，表上压一条整表结构修订（用户走的就是这条路）。
            val deleted = lines(card).filterNot { it.contains("乙二") }.joinToString("\n")
            assertTrue(commit(host, chapter, range, deleted, pos) is TextEditOutcome.Success)

            // 审阅视图里卡片的区间都是**当前显示空间**：表格修订的区间、表外段落的区间同尺。
            val reviewPos = runBlocking { host.switchReviewMode(true, chapter, 0) }!!
            val reviewText = body(host, chapter)
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }
                .first { it.editedBlocks.firstOrNull()?.startsWith("T") == true }
            val tableRange = revision.charStart until revision.charEnd
            val paraBefore = "表格前面的段落。"
            val paraAfter = "表格后面的段落。"
            val beforeAt = reviewText.indexOf(paraBefore)
            val afterAt = reviewText.indexOf(paraAfter)
            assertTrue("章节里应找到表前段落", beforeAt >= 0)
            assertTrue("章节里应找到表后段落", afterAt >= 0)
            assertEquals("表前段落正好接着表格", tableRange.first, beforeAt + paraBefore.length)
            assertEquals("表格后面正好接着表后段落", tableRange.last + 1, afterAt)

            // 表格里拖到的那一行（甲三，没改过的那行）：卡片只列这一行。
            val rowAt = reviewText.indexOf("甲三")
            val scope = host.tableRowScope(chapter, revision.id, rowAt, rowAt + 1)
            assertNotNull("表格里那几行应能开出范围", scope)
            val rowSegments = orilumn.reader.engine.revision.RevisionBlocks
                .cardSegments(revision.editedText, revision.editedBlocks)!!
                .subList(scope!!.firstRow, scope.lastRow + 1)
            val rowCard = InlineMarkup.show(rowSegments, emptyList())
            val parsedRows = InlineMarkup.parse(rowCard)
            assertTrue("行卡片应能解析：${parsedRows.errors}", parsedRows.ok)

            val changedBefore = "表格前面的段落改。"
            val changedAfter = "表格后面的段落改。"
            val parts = listOf(
                TextEditPart(
                    start = beforeAt,
                    endExclusive = tableRange.first,
                    text = changedBefore,
                    blocks = listOf(InlineMarkup.Segment(changedBefore, null)),
                ),
                TextEditPart(
                    start = tableRange.first,
                    endExclusive = tableRange.last + 1,
                    text = parsedRows.text,
                    blocks = parsedRows.segments,
                    rowScope = scope,
                ),
                TextEditPart(
                    start = tableRange.last + 1,
                    endExclusive = afterAt + paraAfter.length,
                    text = changedAfter,
                    blocks = listOf(InlineMarkup.Segment(changedAfter, null)),
                ),
            )
            val outcome = runBlocking { host.commitTextEdits(chapter, parts, reviewPos) }
            assertTrue("混合物提交应成功：$outcome", outcome is TextEditOutcome.Success)

            val after = body(host, chapter)
            assertTrue("表格外的前一段要落进正文：$after", after.contains(changedBefore))
            assertTrue("表格外的后一段要落进正文：$after", after.contains(changedAfter))
            assertTrue("表格其余行还在", after.contains("甲一") && after.contains("甲四"))
            assertTrue("拖到的那一行还在", after.contains("甲三"))
            // 审阅空间里原文照排在位（乙二还是红字），「删掉的行有没有回来」要在正常视图里看。

            // 换回正常视图：两处修改都真的在书里（不只是审阅空间的投影）。
            val back = runBlocking { host.switchReviewMode(false, chapter, 0) }!!
            host.pageLines(back)
            var normalText = body(host, chapter)
            var waited = 0
            while (normalText.isEmpty() && waited < 2_000) {
                Thread.sleep(20)
                waited += 20
                host.pageLines(back)
                normalText = body(host, chapter)
            }
            assertTrue("正常视图里表前段落是改后的字", normalText.contains(changedBefore))
            assertTrue("正常视图里表后段落是改后的字", normalText.contains(changedAfter))
            assertTrue("正常视图里表格还在", normalText.contains("甲一") && normalText.contains("甲三"))
            assertFalse("删掉的表格行不应回来", normalText.contains("乙二"))
        } finally {
            host.close()
        }
    }

    /**
     * 审阅视图里重开一条普通文字修订：卡片带出改后的整段，再改一次是**改同一条记录**
     * （旧记录被吸收，最终只剩一条），不是把改后的字当成新底稿再叠一层。
     */
    @Test
    fun reviewModeReeditingTextReplacesTheSameRecord() {
        val root = Files.createTempDirectory("orilumn-review-text-reedit").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val old = "表格后面的段落"
            val start = before.indexOf(old)
            assertTrue(start >= 0)
            val first = "别的文字"
            val outcome = runBlocking {
                host.commitTextEdit(
                    chapter = chapter,
                    start = start,
                    endExclusive = start + old.length,
                    text = first,
                    styles = null,
                    currentPage = pos,
                    blocks = listOf(InlineMarkup.Segment(first, null)),
                )
            }
            assertTrue("第一次改字应成功：$outcome", outcome is TextEditOutcome.Success)

            val reviewPos = runBlocking { host.switchReviewMode(true, chapter, 0) }
            assertNotNull("应能切到审阅空间", reviewPos)
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }
                .first { r -> r.editedText.contains(first) }
            assertTrue("重开卡片应带出改后的整段：${revision.editedText}", revision.editedText.contains(first))

            val second = "第三次"
            val again = commit(host, chapter, revision.charStart until revision.charEnd, second, reviewPos)
            assertTrue("再改同一条应成功：$again", again is TextEditOutcome.Success)

            val fresh = runBlocking { host.textRevisionsForChapter(chapter) }
            assertEquals("同一处修改只应留一条记录", 1, fresh.size)
            assertEquals(second, fresh.single().editedText)

            val back = runBlocking { host.switchReviewMode(false, chapter, 0) }!!
            host.pageLines(back)
            var normalText = body(host, chapter)
            var waited = 0
            while (normalText.isEmpty() && waited < 2_000) {
                Thread.sleep(20)
                waited += 20
                host.pageLines(back)
                normalText = body(host, chapter)
            }
            assertTrue("最终正文应是最后一次改的字", normalText.contains(second))
            assertFalse("上一次改的字不应残留", normalText.contains(first))
        } finally {
            host.close()
        }
    }

    /** 开书即审阅（桌面默认走这里）：首屏就已经在审阅空间，不用先排正常视图再切。 */
    @Test
    fun opensDirectlyInReviewMode() {        val root = Files.createTempDirectory("orilumn-review-open").toFile()
        val host = openHost(writeBook(root), root, reviewMode = true)
        try {
            val pos = runBlocking { host.open() }
            assertNotNull("开书应落位", pos)
            assertTrue("开书就是审阅视图", host.isReviewMode())
        } finally {
            host.close()
        }
    }

    @Test
    fun reviewModeOneRowSelectionMapsToThatRowOnly() {
        val root = Files.createTempDirectory("orilumn-table-review-one-row").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val (range, blocks) = tableBlocks(host, chapter, before)
            val card = cardText(before, blocks)
            val deleted = lines(card).filterNot { it.contains("乙二") }.joinToString("\n")
            assertTrue(commit(host, chapter, range, deleted, pos) is TextEditOutcome.Success)

            val landedReview = runBlocking { host.switchReviewMode(true, chapter, 0) }!!
            val reviewText = body(host, chapter)
            val hit = reviewText.indexOf("甲三")
            assertTrue("审阅空间应仍有甲三：$reviewText", hit >= 0)
            val one = host.textEditBlocks(chapter, hit, hit + 1)
            assertNotNull("审阅空间里点一行应拿得到块", one)
            assertEquals("审阅空间里点一行只应拿到那一行", 1, one!!.size)
            assertTrue("拿到的应是表格行", one.single().table != null)
        } finally {
            host.close()
        }
    }

    /**
     * 审阅视图里拖选改过的表格中的**一行**：卡片只列那一行，确认后只改这一行，
     * 其余行（连同上一次改过的行）原样保留，仍是一条整表记录。
     */
    @Test
    fun reviewModeRowCardEditsOnlyThatRow() {
        val root = Files.createTempDirectory("orilumn-table-review-row-card").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val (range, blocks) = tableBlocks(host, chapter, before)
            val card = cardText(before, blocks)
            val firstEdit = card.replace("乙二", "乙二改")
            assertTrue(commit(host, chapter, range, firstEdit, pos) is TextEditOutcome.Success)

            val reviewPos = runBlocking { host.switchReviewMode(true, chapter, 0) }!!
            assertNotNull("应能切到审阅空间", reviewPos)
            val reviewText = body(host, chapter)
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }
                .first { it.editedBlocks.firstOrNull()?.startsWith("T") == true }
            val hit = reviewText.indexOf("丙四")
            assertTrue("审阅空间应仍有丙四：$reviewText", hit >= 0)
            val row = host.textEditBlocks(chapter, hit, hit + 1)!!.single()
            val scope = host.tableRowScope(chapter, revision.id, row.start, row.endExclusive)
            assertNotNull("拖选改过的表格里的一行应得到行范围", scope)
            assertEquals("应是改完那张表的最后一行", 3, scope!!.firstRow)
            assertEquals("只应有一行", 3, scope.lastRow)

            val rowCard = tableRowCardOf(revision, scope)!!
            val shown = rowCardText(rowCard)
            assertEquals("卡片只应列出拖到的那一行", "| 甲四 | 乙四 | 丙四 |", shown)

            // 只给这一行加一格：整张表铺不成矩形 ⇒ 拒绝（校验仍按整张表）。
            val wide = InlineMarkup.parse(shown.replace("丙四", "丙四 | 多一"))
            val rejected = runBlocking {
                host.commitTextEdit(
                    chapter = chapter,
                    start = revision.charStart,
                    endExclusive = revision.charEnd,
                    text = wide.text,
                    styles = null,
                    currentPage = reviewPos,
                    blocks = wide.segments,
                    rowScope = scope,
                )
            }
            assertTrue("整表铺不成矩形应拒绝：$rejected", rejected is TextEditOutcome.Rejected)
            assertEquals("拒绝后审阅空间不变", reviewText, body(host, chapter))

            val parsed = InlineMarkup.parse(shown.replace("乙四", "乙四改"))
            assertTrue("卡片文字应能解析：${parsed.errors}", parsed.ok)
            val outcome = runBlocking {
                host.commitTextEdit(
                    chapter = chapter,
                    start = revision.charStart,
                    endExclusive = revision.charEnd,
                    text = parsed.text,
                    styles = null,
                    currentPage = reviewPos,
                    blocks = parsed.segments,
                    rowScope = scope,
                )
            }
            assertTrue("只改一行应成功：$outcome", outcome is TextEditOutcome.Success)

            val fresh = runBlocking { host.textRevisionsForChapter(chapter) }
                .first { it.editedBlocks.firstOrNull()?.startsWith("T") == true }
            assertTrue("上一次改的字应保留：${fresh.editedText}", fresh.editedText.contains("乙二改"))
            assertTrue("这次改的字应落库：${fresh.editedText}", fresh.editedText.contains("乙四改"))
            assertTrue(
                "其余行应原样：${fresh.editedText}",
                fresh.editedText.contains("甲三") && fresh.editedText.contains("丙一"),
            )
            assertEquals("仍应是四行", 4, fresh.editedBlocks.size)
            assertEquals("行来源应仍是原书四行", listOf(0, 1, 2, 3), fresh.rowSources)

            val back = runBlocking { host.switchReviewMode(false, chapter, 0) }!!
            host.pageLines(back)
            var normalText = body(host, chapter)
            var waited = 0
            while (normalText.isEmpty() && waited < 2_000) {
                Thread.sleep(20)
                waited += 20
                host.pageLines(back)
                normalText = body(host, chapter)
            }
            assertTrue("两次改动都应在正文里", normalText.contains("乙二改") && normalText.contains("乙四改"))
            assertTrue(
                "四行都在",
                normalText.contains("甲二") && normalText.contains("甲三") && normalText.contains("甲四"),
            )
        } finally {
            host.close()
        }
    }

    /** 审阅视图里把行范围卡片删空 = 删掉这一行，不是删掉整张表。 */
    @Test
    fun reviewModeRowCardClearingDeletesOnlyThatRow() {
        val root = Files.createTempDirectory("orilumn-table-review-row-clear").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val (range, blocks) = tableBlocks(host, chapter, before)
            val card = cardText(before, blocks).replace("乙二", "乙二改")
            assertTrue(commit(host, chapter, range, card, pos) is TextEditOutcome.Success)

            val reviewPos = runBlocking { host.switchReviewMode(true, chapter, 0) }!!
            val reviewText = body(host, chapter)
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }
                .first { it.editedBlocks.firstOrNull()?.startsWith("T") == true }
            val hit = reviewText.indexOf("丙三")
            val row = host.textEditBlocks(chapter, hit, hit + 1)!!.single()
            val scope = host.tableRowScope(chapter, revision.id, row.start, row.endExclusive)!!

            val outcome = runBlocking {
                host.commitTextEdit(
                    chapter = chapter,
                    start = revision.charStart,
                    endExclusive = revision.charEnd,
                    text = "",
                    styles = null,
                    currentPage = reviewPos,
                    blocks = listOf(InlineMarkup.Segment("", null)),
                    rowScope = scope,
                )
            }
            assertTrue("把这一行删空应成功：$outcome", outcome is TextEditOutcome.Success)
            val fresh = runBlocking { host.textRevisionsForChapter(chapter) }
                .first { it.editedBlocks.firstOrNull()?.startsWith("T") == true }
            assertFalse("被删的那一行应消失：${fresh.editedText}", fresh.editedText.contains("甲三"))
            assertEquals("表还在（少一行）", 3, fresh.editedBlocks.size)
            assertTrue(
                "其余行应原样：${fresh.editedText}",
                fresh.editedText.contains("甲一") && fresh.editedText.contains("甲二") &&
                    fresh.editedText.contains("甲四"),
            )
        } finally {
            host.close()
        }
    }

    /** 行范围卡片在 UI 里的显示文字（与 `editCardOf` 同一条换算）。 */
    private fun rowCardText(card: orilumn.reader.engine.revision.TableRowCard): String =
        InlineMarkup.show(
            orilumn.reader.engine.revision.RevisionBlocks.cardSegments(card.text, card.blocks)!!,
            InlineMarkup.fromStored(card.styles.orEmpty()),
        )

    /** 普通改字在审阅空间里看得见红字与绿字，切回正常视图逐字复原。 */
    @Test
    fun reviewModeShowsTextMarksAndSwitchesBack() {
        val root = Files.createTempDirectory("orilumn-review-text").toFile()
        val host = openHost(writeBook(root), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val before = body(host, chapter)
            val start = before.indexOf("表格后面的段落")
            assertTrue(start >= 0)
            val old = "表格后面的段落"
            val next = "别的文字"
            val outcome = runBlocking {
                host.commitTextEdit(
                    chapter = chapter,
                    start = start,
                    endExclusive = start + old.length,
                    text = next,
                    styles = null,
                    currentPage = pos,
                    blocks = listOf(InlineMarkup.Segment(next, null)),
                )
            }
            assertTrue("改字应成功：$outcome", outcome is TextEditOutcome.Success)
            val normalText = body(host, chapter)
            assertTrue(normalText.contains(next))
            assertFalse(host.isReviewMode())

            val landed = runBlocking { host.switchReviewMode(true, chapter, 0) }
            assertNotNull("应能切到审阅空间", landed)
            assertTrue(host.isReviewMode())
            val reviewText = body(host, chapter)
            assertTrue("原文的字还留在审阅空间", reviewText.contains("段落"))
            assertTrue("新写的字也在审阅空间", reviewText.contains("别") && reviewText.contains("文"))
            assertTrue("审阅空间比正常视图长（原文一字不删）", reviewText.length > normalText.length)
            val marks = host.reviewMarks(chapter)
            assertTrue("应同时有红色删除与绿色新增", marks.any { it.deleted } && marks.any { !it.deleted })
            assertTrue("痕迹区间有效", marks.all { it.endExclusive > it.start })

            val back = runBlocking { host.switchReviewMode(false, chapter, 0) }
            assertNotNull("应能切回正常视图", back)
            assertFalse(host.isReviewMode())
            host.pageLines(back!!)   // 落位后按宿主真实读取路径触发本章重新准备
            // 文本投影按设计在后台回填（选区/复制用），刚切完可能还没就绪：像真实界面那样等它一拍。
            var restored = body(host, chapter)
            var waited = 0
            while (restored.isEmpty() && waited < 2_000) {
                Thread.sleep(20)
                waited += 20
                host.pageLines(back)
                restored = body(host, chapter)
            }
            assertEquals("切回后正文复原", normalText, restored)
            assertTrue("正常视图没有审阅痕迹", host.reviewMarks(chapter).isEmpty())
        } finally {
            host.close()
        }
    }

    /**
     * 用户复报：在一段正文后面另起一行写新内容，普通视图点这段新字能开修改卡，
     * 审阅视图点同一处没反应。绿字画得出来，但点按认的整段区间少算了末尾的新行。
     */
    @Test
    fun appendedLineStaysTappableInReviewMode() {
        val root = Files.createTempDirectory("orilumn-appended-line").toFile()
        val host = openHost(writeBook(root, "<h1>标题</h1><p>甲乙</p>"), root)
        try {
            val pos = runBlocking { host.open() }!!
            val chapter = pos.chapter
            val at = body(host, chapter).indexOf("甲乙")
            assertTrue("前置：应找到这一段", at >= 0)
            val outcome = commit(host, chapter, at until at + 2, "甲乙\n新行", pos)
            assertTrue("另起一行不该被拒：$outcome", outcome is TextEditOutcome.Success)
            assertTrue("普通视图应写入新行", body(host, chapter).contains("新行"))

            val landed = runBlocking { host.switchReviewMode(true, chapter, at) }
            assertNotNull("应能切到审阅空间", landed)
            val reviewText = body(host, chapter)
            assertTrue("审阅视图应画出新行：$reviewText", reviewText.contains("新行"))
            val marks = host.reviewMarks(chapter)
            assertTrue("审阅视图应画出痕迹", marks.isNotEmpty())
            val revision = runBlocking { host.textRevisionsForChapter(chapter) }.single()
            val newLineAt = reviewText.indexOf("新行")
            assertTrue(
                "点新行应落在这条修订的整段区间里：$revision / $reviewText",
                newLineAt in revision.charStart until revision.charEnd,
            )
            assertTrue(
                "新行的痕迹也要能被点按判据认到",
                marks.any { it.start < revision.charEnd && revision.charStart < it.endExclusive },
            )
        } finally {
            host.close()
        }
    }
}

