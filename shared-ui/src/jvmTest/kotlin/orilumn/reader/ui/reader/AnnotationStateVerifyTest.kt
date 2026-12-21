package orilumn.reader.ui.reader

import kotlinx.coroutines.runBlocking
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 进章核对接线（可行性分析 §3.2.1）：`load` 进章时调宿主核对；
 * 区间动了 ⇒ 本章预读快照作废（含在途那轮）并重读库；没动 ⇒ 快照照用；
 * 核对失败按「没动」处理，不阻塞进章。
 */
class AnnotationStateVerifyTest {

    @Test
    fun relocatedChapterInvalidatesPrefetchSnapshot() = runBlocking {
        val host = FakeHost(verifyRelocated = true)
        val state = AnnotationState(host)

        state.load(1)      // 章 1 首读
        state.prefetch(2)  // 预读章 2 快照
        state.load(2)      // 核对移动了区间 → 快照作废，重读库

        assertEquals(3, host.readCount)
        assertTrue(state.loaded)
        assertEquals(2, state.chapter)
    }

    @Test
    fun unchangedChapterKeepsPrefetchSnapshot() = runBlocking {
        val host = FakeHost(verifyRelocated = false)
        val state = AnnotationState(host)

        state.load(1)
        state.prefetch(2)
        state.load(2)      // 核对没动 → 预读快照命中，不重读库

        assertEquals(2, host.readCount)
        assertTrue(state.loaded)
        assertEquals(2, state.chapter)
    }

    @Test
    fun verifyFailureDoesNotBlockChapterEntry() = runBlocking {
        val host = FakeHost(verifyThrows = true)
        val state = AnnotationState(host)

        state.load(1)      // 核对抛错 → 按「没动」处理，进章照旧

        assertEquals(1, host.readCount)
        assertTrue(state.loaded)
        assertEquals(1, state.chapter)
    }

    private class FakeHost(
        private val verifyRelocated: Boolean = false,
        private val verifyThrows: Boolean = false,
    ) : ReaderHost {
        var readCount = 0
        var verifyCalls = 0

        override fun title(): String = "T"
        override fun unitTitle(chapter: Int): String = ""
        override fun pageCount(chapter: Int): Int = 0
        override fun tocIndex(chapter: Int): Int = 0
        override suspend fun open(): ReaderPos? = null
        override suspend fun adjacent(pos: ReaderPos, direction: Int): ReaderPos? = null
        override suspend fun neighborChapterStart(chapter: Int, direction: Int): ReaderPos? = null
        override suspend fun pageAtFraction(fraction: Double): ReaderPos? = null
        override suspend fun chapterStart(index: Int): ReaderPos? = null
        override suspend fun firstContentChapter(): Int? = null
        override fun pageProgress(pos: ReaderPos): Double = 0.0
        override fun pageLines(pos: ReaderPos): List<orilumn.reader.engine.skia.DrawLine>? = null
        override fun onSaveProgress(pos: ReaderPos) {}

        override suspend fun annotationsForChapter(chapter: Int): List<Annotation> {
            readCount++
            return listOf(
                Annotation(
                    id = 7, bookId = 1, chapter = chapter, charStart = 0, charEnd = 2,
                    kind = AnnotationKind.Highlight,
                ),
            )
        }

        override suspend fun verifyChapterAnnotationPositions(chapter: Int): Boolean {
            verifyCalls++
            if (verifyThrows) throw IllegalStateException("核对失败")
            return verifyRelocated
        }

        override suspend fun updateAnnotation(annotation: Annotation): Boolean = true

        override suspend fun backfillAnnotationQuote(id: Long, quote: String): Boolean = true
    }
}