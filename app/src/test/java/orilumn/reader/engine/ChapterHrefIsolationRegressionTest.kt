package orilumn.reader.engine

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.skia.PageImage
import orilumn.reader.engine.skia.PagedLayout
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 章节 href 隔离回归：**本书章不可被别的章的 href 串掉**。
 *
 * 真机事故（《茅盾文学奖全集》第十届图页）：日志里图片按 `2/cover.xhtml` 去解析
 * `2/2/OEBPS/Images/00003.jpeg`（成员文件里根本没有），于是
 *  - 分页拿不到内在尺寸 → 按无信息兜底 2:1 定高，页界整体偏移；
 *  - 绘制侧同样解析失败 → 灰占位，且解码返回 null 后栅格被缓存住，翻走再回来才恢复。
 *
 * 根因是排版器的 `chapterHref` 是可变的**全书共享字段**：后台预排把本章 href 绑上后，
 * 另一章（或文本投影）在塑形/取图之前把它改成自己的 href。修复 = href 随 `prepare`
 * 定格（[ChapterPrepareResult.chapterHref] / `LightPrepare.chapterHref`），下游只读
 * 本章自己的值。本测试把「prepare 后、塑形前字段被改写」这一时序钉死：
 * 无论共享字段此刻是什么，本章产出的图都必须按本章 href 解析。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChapterHrefIsolationRegressionTest {

    private val layouter = BoxChapterLayouter()
    private val converter = HtmlTreeConverter()
    private val contentW = 720
    private val contentH = 640

    private val chapterHref = "2/2/OEBPS/Text/part0028.html"
    private val otherHref = "2/cover.xhtml"

    private val html = """
        <html><body>
          <p>茅盾文学奖作品全集</p>
          <p><img src="../Images/00003.jpeg" /></p>
          <p>第十届获奖作品</p>
        </body></html>
    """.trimIndent()

    private fun profile() = TypographicProfile.build(ReaderSettings.DEFAULT)

    /** 记录每次探图用的 href，并按真实二进制给出内在尺寸。 */
    private val queried = mutableListOf<Pair<String, String>>()
    private val loader = ImageBoundsReader { href, src ->
        queried += href to src
        697 to 862
    }

    private fun markup() = converter.convert(html) ?: error("chapter parse failed")

    private fun assertImagesUseChapterHref(images: List<PageImage>) {
        assertTrue("chapter must produce the img", images.isNotEmpty())
        assertTrue(
            "images must resolve against this chapter, got ${images.map { it.chapterHref }}",
            images.all { it.chapterHref == chapterHref },
        )
        assertFalse(
            "no image may resolve against another chapter: ${queried.filter { it.first != chapterHref }}",
            queried.any { it.first != chapterHref },
        )
    }

    @Test
    fun heavyLayoutKeepsChapterHrefAfterRebind() {
        val prepared = layouter.prepare(
            markup(), CssBundle(listOf("")), profile(), contentW, contentH,
            href = chapterHref,
        )
        assertEquals(chapterHref, prepared.chapterHref)

        // 另一章（或文本投影）此刻把共享字段改成自己的 href —— 塑形/取图发生在这之后。
        layouter.bindChapterContext(otherHref)

        val product = layouter.fullLayout(prepared, profile(), contentW, contentH)
        val layout = product.layout as PagedLayout
        val images = layout.pageImages(0, layout.lineCount)
        assertImagesUseChapterHref(images)
    }

    @Test
    fun lightPrepareAndTempPageKeepChapterHrefAfterRebind() {
        val light = layouter.prepareLight(
            markup(), CssBundle(listOf("")), profile(), contentW, ChapterStructureCache(), contentH,
            href = chapterHref,
        )
        assertEquals(chapterHref, light.chapterHref)

        layouter.bindChapterContext(otherHref)

        val temp = layouter.shapeTempPageForward(light, profile(), contentW, contentH, 0, cache = null)
            ?: error("temp page failed")
        val layout = temp.page.layout as PagedLayout
        val images = layout.pageImages(temp.page.slice.firstLine, temp.page.slice.lastLineExclusive)
        assertImagesUseChapterHref(images)
    }

    @Test
    fun sharedFieldBindingAloneDoesNotDecideResolution() {
        // 未显式传 href 时仍按共享字段（兼容直调/测试），一旦显式传了就以传参为准。
        layouter.bindChapterContext(otherHref)
        val light = layouter.prepareLight(
            markup(), CssBundle(listOf("")), profile(), contentW, ChapterStructureCache(), contentH,
            href = chapterHref,
        )
        assertEquals(chapterHref, light.chapterHref)
        val temp = layouter.shapeTempPageForward(light, profile(), contentW, contentH, 0, cache = null)
            ?: error("temp page failed")
        val layout = temp.page.layout as PagedLayout
        assertImagesUseChapterHref(
            layout.pageImages(temp.page.slice.firstLine, temp.page.slice.lastLineExclusive),
        )
    }
}
