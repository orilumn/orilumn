package orilumn.reader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.NoteSpec
import orilumn.reader.engine.skia.NoteTextSpec
import orilumn.reader.engine.text.TypographicProfile

/**
 * 批注 → 嵌入表的**原书锚点**换算不能把空区间重新塞回 [Annotation]。
 *
 * 真机回归（2026-12-14，平板）：打开书时主线程崩在
 * `charEnd 必须大于 charStart：[4622, 4622)`——调用方对宿主返回的空区间做
 * `a.copy(charStart = r.first, charEnd = r.first)`，撞上 `Annotation` 的不变量。
 *
 * 空区间是合法输入：标注落在只有展示字、没有原文对应的位置时，原书空间里就没有区间可标。
 * 嵌入表只需要一个插入点，`NoteSpec` 允许零宽锚点（引擎只读 `charEnd`）。
 */
class NoteEmbedSpecsOriginalRangeTest {

    private val settings = ReaderSettings.DEFAULT
    private val profile = TypographicProfile.build(settings)
    private val noteSpec = NoteTextSpec(families = emptyList())

    private fun annotation(start: Int, end: Int): Annotation = Annotation(
        bookId = 45,
        chapter = 373,
        charStart = start,
        charEnd = end,
        kind = AnnotationKind.Highlight,
        note = "批注文字",
    )

    private fun specsOf(a: Annotation, toOriginal: (Annotation) -> IntRange?): List<NoteSpec> =
        noteEmbedSpecsOf(listOf(a), settings, profile, noteSpec, 1f, toOriginal)

    @Test
    fun `空原书区间落成零宽锚点，不构造零宽标注`() {
        // 展示坐标 [4620, 4622) 落在批注字里：原书空间换算成 first=4622 的空区间
        // （`last + 1 == first`），与真机崩溃时的取值一致。
        val specs = specsOf(annotation(4620, 4622)) { 4622 until 4622 }
        assertEquals(1, specs.size)
        assertEquals("零宽锚点起点应是换算结果的 first", 4622, specs[0].charStart)
        assertEquals("引擎只认 charEnd 这个插入点，零宽合法", 4622, specs[0].charEnd)
        assertEquals("批注文字不能丢", "批注文字", specs[0].text)
    }

    @Test
    fun `非空原书区间按 last 加一落成半开区间`() {
        val specs = specsOf(annotation(10, 12)) { 100..101 }
        assertEquals(100, specs[0].charStart)
        assertEquals("IntRange.last + 1 才是终点", 102, specs[0].charEnd)
    }

    @Test
    fun `宿主取不到时按同一坐标处理`() {
        val specs = specsOf(annotation(10, 12)) { null }
        assertEquals(10, specs[0].charStart)
        assertEquals(12, specs[0].charEnd)
    }

    @Test
    fun `嵌入批注保留用户写的硬换行`() {
        val note = "首行\n第二行"
        val specs = specsOf(annotation(10, 12).copy(note = note)) { null }
        assertEquals(1, specs.size)
        assertEquals(note, specs[0].text)
    }

    @Test
    fun `嵌入批注仍折叠换行之外的普通空白`() {
        val specs = specsOf(annotation(10, 12).copy(note = "  首行 \t \n  第二行  ")) { null }
        assertEquals(1, specs.size)
        assertEquals("首行\n第二行", specs[0].text)
    }

    @Test
    fun `嵌入批注保留连续换行并忽略全空白`() {
        val note = "首行\n\n第二行"
        val specs = specsOf(annotation(10, 12).copy(note = note)) { null }
        assertEquals(1, specs.size)
        assertEquals(note, specs[0].text)
        val blank = specsOf(annotation(10, 12).copy(note = " \t\n ")) { null }
        assertEquals(0, blank.size)
    }

    @Test
    fun `嵌入批注保留内容首尾换行`() {
        val note = "\n首行\n第二行\n"
        val specs = specsOf(annotation(10, 12).copy(note = note)) { null }
        assertEquals(1, specs.size)
        assertEquals(note, specs[0].text)
    }

    @Test
    fun `保存批注保留首尾硬换行`() {
        assertEquals(
            "\n首行\n第二行\n",
            noteTextForSave(" \n首行\n第二行\n "),
        )
    }

    @Test
    fun `保存纯换行批注仍视为无批注`() {
        assertNull(noteTextForSave(" \n "))
    }
}
