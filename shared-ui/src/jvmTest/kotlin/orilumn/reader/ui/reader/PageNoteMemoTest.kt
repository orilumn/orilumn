package orilumn.reader.ui.reader

import androidx.compose.ui.geometry.Rect
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 页缓存的有效性判据（页指纹）：批注不影响正文版面，改一条批注只应作废**它落在的那几页**——
 * 不是整章，更不是邻章。旧口径按「章代数」一刀切：改一条，整章缓存作废，回翻与预热都要白算。
 */
class PageNoteMemoTest {

    /** 章 → 当前标注列表（[PageNoteMemo] 的 [annotationsOf] 就按它问）。 */
    private class Store(var chapters: Map<Int, List<Annotation>>) {
        val memo = PageNoteMemo(annotationsOf = { chapters[it] })
    }

    private fun ann(id: Long, start: Int, end: Int, note: String? = null): Annotation =
        Annotation(
            id = id, bookId = 0, chapter = 0, charStart = start, charEnd = end,
            kind = AnnotationKind.Highlight, note = note,
        )

    private fun bubble(id: Long) = NoteBubble(
        annotationId = id, text = "批注$id", leftPx = 0f, topPx = 0f,
        widthPx = 10f, maxLines = 1, argb = 0, fontPx = 10f,
    )

    private fun fpOf(chapters: Map<Int, List<Annotation>>, chapter: Int, start: Int, end: Int) =
        pageAnnotationFingerprint(chapters[chapter].orEmpty(), start, end)

    @Test
    fun `没变就命中`() {
        val store = Store(mapOf(0 to listOf(ann(1, 10, 20))))
        store.memo.put(0, 0, 100, listOf(bubble(1)), fpOf(store.chapters, 0, 0, 100))
        assertNotNull(store.memo.get(0, 0, 100))
    }

    @Test
    fun `页码障碍变化时旧页缓存不命中`() {
        val store = Store(mapOf(0 to listOf(ann(1, 10, 20))))
        val fp = fpOf(store.chapters, 0, 0, 100)
        val number = Rect(939f, 1388f, 989f, 1415f)
        store.memo.put(0, 0, 100, listOf(bubble(1)), fp)
        assertNotNull("无页码障碍时按默认口径命中", store.memo.get(0, 0, 100))
        assertNull("页码出现后旧布点不能继续命中", store.memo.get(0, 0, 100, listOf(number)))
        assertFalse(store.memo.contains(0, 0, 100, listOf(number)))

        store.memo.put(0, 0, 100, listOf(bubble(1)), fp, listOf(number))
        assertNotNull("页码障碍相同命中", store.memo.get(0, 0, 100, listOf(number)))
        assertNull("页码消失后带障碍的旧缓存不命中", store.memo.get(0, 0, 100))
    }

    @Test
    fun `改别页的批注不作废本页`() {
        val onPage = ann(1, 10, 20)
        val elsewhere = ann(2, 500, 510)
        val store = Store(mapOf(0 to listOf(onPage, elsewhere)))
        store.memo.put(0, 0, 100, listOf(bubble(1)), fpOf(store.chapters, 0, 0, 100))

        // 改 [500,600) 那页的批注：与 [0,100) 不重叠，本页指纹不动 ⇒ 缓存保住（这正是旧口径作废的一整章）。
        store.chapters = mapOf(0 to listOf(onPage, ann(2, 520, 530)))
        assertNotNull(store.memo.get(0, 0, 100))
        // 变的那页自己：必须未命中。
        assertNull(store.memo.get(0, 500, 600))
    }

    @Test
    fun `改别章的批注不作废本章`() {
        val onPage = ann(1, 10, 20)
        val store = Store(mapOf(0 to listOf(onPage), 1 to listOf(ann(9, 0, 5))))
        store.memo.put(0, 0, 100, listOf(bubble(1)), fpOf(store.chapters, 0, 0, 100))

        store.chapters = mapOf(0 to listOf(onPage), 1 to listOf(ann(9, 30, 40)))
        assertNotNull(store.memo.get(0, 0, 100))
    }

    @Test
    fun `改本页的批注作废它`() {
        val onPage = ann(1, 10, 20, note = "初版")
        val store = Store(mapOf(0 to listOf(onPage)))
        store.memo.put(0, 0, 100, listOf(bubble(1)), fpOf(store.chapters, 0, 0, 100))

        store.chapters = mapOf(0 to listOf(onPage.copy(note = "二版")))
        assertNull(store.memo.get(0, 0, 100))
    }

    @Test
    fun `同长度不同文字也要作废`() {
        // 指纹按字哈希：长度一样、字不一样 ⇒ 宽度与折行可能不同，必须重算。
        val onPage = ann(1, 10, 20, note = "ab")
        val store = Store(mapOf(0 to listOf(onPage)))
        store.memo.put(0, 0, 100, listOf(bubble(1)), fpOf(store.chapters, 0, 0, 100))
        store.chapters = mapOf(0 to listOf(onPage.copy(note = "cd")))
        assertNull(store.memo.get(0, 0, 100))
    }

    @Test
    fun `删本页的批注作废它`() {
        val onPage = ann(1, 10, 20)
        val store = Store(mapOf(0 to listOf(onPage)))
        store.memo.put(0, 0, 100, listOf(bubble(1)), fpOf(store.chapters, 0, 0, 100))
        store.chapters = mapOf(0 to emptyList())
        assertNull(store.memo.get(0, 0, 100))
    }

    @Test
    fun `跨章界的批注两页都作废`() {
        val spanning = ann(1, 80, 120)
        val store = Store(mapOf(0 to listOf(spanning)))
        store.memo.put(0, 0, 100, listOf(bubble(1)), fpOf(store.chapters, 0, 0, 100))
        store.memo.put(0, 100, 200, listOf(bubble(1)), fpOf(store.chapters, 0, 100, 200))

        store.chapters = mapOf(0 to listOf(spanning.copy(charEnd = 130)))
        assertNull(store.memo.get(0, 0, 100))
        assertNull(store.memo.get(0, 100, 200))
    }

    @Test
    fun `标注没读回来按未命中`() {
        val store = Store(emptyMap())
        assertFalse(store.memo.contains(0, 0, 100))
        assertNull(store.memo.get(0, 0, 100))
    }

    @Test
    fun `内容相同实例不同照样命中`() {
        // 预读快照摆成当前章：列表换了实例、内容同一份 ⇒ 指纹不动，预热结果不作废。
        val a = ann(1, 10, 20)
        val store = Store(mapOf(0 to listOf(a)))
        store.memo.put(0, 0, 100, listOf(bubble(1)), fpOf(store.chapters, 0, 0, 100))
        store.chapters = mapOf(0 to listOf(a.copy()))
        assertNotNull(store.memo.get(0, 0, 100))
    }

    @Test
    fun `起算前捕获的旧指纹不会把旧结果缓存到新指纹下`() {
        val a = ann(1, 10, 20)
        val store = Store(mapOf(0 to listOf(a)))
        // 车道起算**前**取指纹；算的途中标注变了。
        val fpBefore = fpOf(store.chapters, 0, 0, 100)
        store.chapters = mapOf(0 to listOf(a.copy(note = "变了")))
        store.memo.put(0, 0, 100, listOf(bubble(1)), fpBefore)
        // 结果是按旧列表算的：必须未命中，不能把旧气泡一直端下去。
        assertNull(store.memo.get(0, 0, 100))
    }

    @Test
    fun `摘录与时间戳不进指纹`() {
        // 回填摘录 / 改时间戳不改布点输入：缓存该保住，不该白算。
        val onPage = ann(1, 10, 20)
        val store = Store(mapOf(0 to listOf(onPage)))
        store.memo.put(0, 0, 100, listOf(bubble(1)), fpOf(store.chapters, 0, 0, 100))
        store.chapters = mapOf(
            0 to listOf(
                onPage.copy(quote = "回填的摘录", createdAt = 123, updatedAt = 456),
            ),
        )
        assertNotNull(store.memo.get(0, 0, 100))
    }

    @Test
    fun `超容量淘汰最旧的一页`() {
        val a = ann(1, 0, 1000)
        val store = Store(mapOf(0 to listOf(a)))
        val fp = fpOf(store.chapters, 0, 0, 100)
        repeat(6) { i ->
            store.memo.put(0, i * 100, i * 100 + 100, listOf(bubble(1)), fp)
        }
        // 中间不 get（get 会把那页挪到队尾）：直接再 put 一页，挤掉的应是最旧的 0:0-100。
        store.memo.put(0, 700, 800, listOf(bubble(1)), fp)
        assertNull(store.memo.get(0, 0, 100))
        assertNotNull(store.memo.get(0, 700, 800))
    }

    @Test
    fun `contains 不动最近使用序`() {
        val a = ann(1, 0, 1000)
        val store = Store(mapOf(0 to listOf(a)))
        val fp = fpOf(store.chapters, 0, 0, 100)
        repeat(6) { i ->
            store.memo.put(0, i * 100, i * 100 + 100, listOf(bubble(1)), fp)
        }
        // 只问不取：第 0 页仍是「最旧」，下一次 put 该把它挤掉。
        repeat(6) { i ->
            store.memo.contains(0, i * 100, i * 100 + 100)
        }
        store.memo.put(0, 700, 800, listOf(bubble(1)), fp)
        assertNull(store.memo.get(0, 0, 100))
    }
}
