package orilumn.reader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.NoteSpec
import orilumn.reader.engine.skia.NoteTextSpec
import orilumn.reader.engine.text.TypographicProfile

/**
 * 嵌入批注的**横向内缩派生**（方案 §8.3，2026-12-26 修订）：
 *
 * 有底色或描边时才留内缩（视觉缝靠盒撑出来）；两者都无时归零，批注字直接贴正文。
 * 跨这条边界会改断行 ⇒ 版式指纹变（[orilumn.reader.engine.NoteEmbedStyle.layoutKey] 混入
 * `padPx`）⇒ 章级重排；阅读面在开关跨边界时作废全部有批注的章
 * （`BookDocumentController.invalidateAllNoteChapters`）。
 */
class NoteEmbedPadTest {

    private val settings = ReaderSettings.DEFAULT
    private val profile = TypographicProfile.build(settings)
    private val noteSpec = NoteTextSpec(families = emptyList())

    private fun specsOf(s: ReaderSettings): List<NoteSpec> = noteEmbedSpecsOf(
        listOf(
            Annotation(
                bookId = 1, chapter = 0, charStart = 0, charEnd = 1,
                kind = AnnotationKind.Highlight, note = "批注",
            ),
        ),
        s, profile, noteSpec, 1f,
    )

    @Test
    fun `无边框无底色时内缩归零`() {
        val specs = specsOf(settings.copy(noteBorder = false, noteBackground = false))
        assertEquals("两者都无：批注字直接贴正文，不留左右内缩", 0f, specs.single().style.padPx, 0.001f)
    }

    @Test
    fun `有边框或有底色时内缩照比例派生，任一个开都留`() {
        val fontPx = profile.bodyPx * NOTE_BUBBLE_FONT_RATIO * settings.noteFontScale
        val expected = fontPx * NOTE_BUBBLE_PAD_RATIO
        for (s in listOf(
            settings.copy(noteBorder = true, noteBackground = false),
            settings.copy(noteBorder = false, noteBackground = true),
            settings.copy(noteBorder = true, noteBackground = true),
        )) {
            val pad = specsOf(s).single().style.padPx
            assertTrue("内缩应为正", pad > 0f)
            assertEquals("内缩 = 批注字号 × 比例", expected, pad, 0.001f)
        }
    }
}