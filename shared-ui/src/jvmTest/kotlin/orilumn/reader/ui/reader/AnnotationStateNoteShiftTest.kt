package orilumn.reader.ui.reader

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.engine.skia.DrawLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 批注嵌入段落：插入表一变，预读快照里的展示坐标就作废（`docs/批注嵌入段落-实施方案.md` §3）。
 *
 * 宿主读标注时把落库的原书区间换算成**展示**坐标，换算用的是当时的插入表；预读若发生在
 * 推表之前，快照里还是没加批注字数的旧坐标，翻过去按它画高亮 / 划线就整章偏掉。
 * [AnnotationState.dropPrefetched] 负责扔掉这份快照，在途那一轮按代作废。
 */
class AnnotationStateNoteShiftTest {

    /** 模拟宿主：每章有一个「批注插入把后面的字抬起多少」的位移，读标注时加到展示坐标上。 */
    private class ShiftHost : ReaderHost {
        val stored = ArrayList<Annotation>()

        /** 章 → 已嵌入批注在 [chapter] 里给其后字符造成的位移（0 = 还没推表）。 */
        val shift = HashMap<Int, Int>()
        val reads = ArrayList<Int>()
        var gate: CompletableDeferred<Unit>? = null
        /** 每次开读前完成；测试在起读之后才换插入表（[load] 也会读，故可重置）。 */
        var readStarted = CompletableDeferred<Unit>()

        override fun title(): String = "book"
        override fun unitTitle(chapter: Int): String = "ch$chapter"
        override fun pageCount(chapter: Int): Int = 0
        override fun tocIndex(chapter: Int): Int = 0
        override suspend fun open(): ReaderPos? = null
        override suspend fun adjacent(pos: ReaderPos, direction: Int): ReaderPos? = null
        override suspend fun neighborChapterStart(chapter: Int, direction: Int): ReaderPos? = null
        override suspend fun pageAtFraction(fraction: Double): ReaderPos? = null
        override suspend fun chapterStart(index: Int): ReaderPos? = null
        override fun pageProgress(pos: ReaderPos): Double = 0.0
        override fun pageLines(pos: ReaderPos): List<DrawLine>? = null
        override suspend fun firstContentChapter(): Int? = null
        override fun onSaveProgress(pos: ReaderPos) = Unit

        override suspend fun annotationsForChapter(chapter: Int): List<Annotation> {
            reads += chapter
            // 抓调用开始那一刻的插入表：await 之后表可能已经换了，那正是要丢弃的「旧表读数」。
            val d = shift[chapter] ?: 0
            val snapshot = stored.filter { it.chapter == chapter }
                .map { it.copy(charStart = it.charStart + d, charEnd = it.charEnd + d) }
            readStarted.complete(Unit)
            gate?.await()
            return snapshot
        }

        override suspend fun addAnnotation(annotation: Annotation): Annotation? = annotation
        override suspend fun updateAnnotation(annotation: Annotation): Boolean = true
        override suspend fun deleteAnnotation(id: Long): Boolean = true
    }

    private fun annotation(id: Long, chapter: Int, start: Int, end: Int) = Annotation(
        id = id,
        bookId = 1,
        chapter = chapter,
        charStart = start,
        charEnd = end,
        kind = AnnotationKind.Highlight,
    )

    @Test
    fun `push table after prefetch drops the old display coordinates`() = runBlocking {
        val host = ShiftHost()
        host.stored += annotation(id = 1, chapter = 3, start = 10, end = 14)
        val state = AnnotationState(host)
        state.load(0)

        // 读的时候还没推批注表：快照是 10..14。
        state.prefetch(3)
        assertEquals(listOf(10, 14), state.annotationsFor(3)!!.single().let { listOf(it.charStart, it.charEnd) })

        // 推表：本章被嵌入了 5 个字，展示坐标整体 +5。
        host.shift[3] = 5
        state.dropPrefetched(3)
        assertNull("旧表的展示坐标不能留着", state.annotationsFor(3))

        // 重读（此时表已是新的），翻过去拿到的就是 +5 后的坐标。
        state.prefetch(3)
        assertEquals(listOf(15, 19), state.annotationsFor(3)!!.single().let { listOf(it.charStart, it.charEnd) })

        state.load(3)
        assertEquals(listOf(15, 19), state.annotations.single().let { listOf(it.charStart, it.charEnd) })
    }

    @Test
    fun `prefetch in flight across the push is discarded`() = runBlocking {
        val host = ShiftHost()
        host.stored += annotation(id = 1, chapter = 3, start = 10, end = 14)
        val state = AnnotationState(host)
        state.load(0)

        val gate = CompletableDeferred<Unit>()
        host.gate = gate
        host.readStarted = CompletableDeferred()
        val job = launch { state.prefetch(3) }
        host.readStarted.await()

        // 读在途时推表（位移 +5）并作废：这一轮读的是旧表。
        host.shift[3] = 5
        state.dropPrefetched(3)
        gate.complete(Unit)
        job.join()

        assertNull("在途那一轮按旧表换算，回来也不许进快照", state.annotationsFor(3))

        host.gate = null
        state.prefetch(3)
        assertEquals(listOf(15, 19), state.annotationsFor(3)!!.single().let { listOf(it.charStart, it.charEnd) })
    }

    @Test
    fun `reload discards a prefetch read in flight`() = runBlocking {
        val host = ShiftHost()
        host.stored += annotation(id = 1, chapter = 3, start = 10, end = 14)
        val state = AnnotationState(host)
        state.load(0)

        val gate = CompletableDeferred<Unit>()
        host.gate = gate
        host.readStarted = CompletableDeferred()
        val job = launch { state.prefetch(3) }
        host.readStarted.await()

        // 当前章重读（批注表变了之后的 `reload`）：邻章在途那一轮读的是旧表，不许落地。
        host.shift[3] = 5
        host.gate = null
        state.reload()
        gate.complete(Unit)
        job.join()

        assertNull("reload 已整批作废预读，在途那一轮也按旧表作废", state.annotationsFor(3))

        state.prefetch(3)
        assertEquals(listOf(15, 19), state.annotationsFor(3)!!.single().let { listOf(it.charStart, it.charEnd) })
    }

    @Test
    fun `dropping the current chapter is left to reload`() = runBlocking {
        val host = ShiftHost()
        host.stored += annotation(id = 1, chapter = 3, start = 1, end = 2)
        val state = AnnotationState(host)
        state.load(3)

        state.dropPrefetched(3)
        // 当前章不走预读快照：调用方要等首读落地后 reload（见 ReaderScreen 的批注嵌入 effect）。
        assertEquals(1, state.annotations.single().charStart)
    }
}
