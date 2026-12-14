package orilumn.reader.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.AnnotationKind
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.NoteEmbedStyle
import orilumn.reader.engine.NotePush
import orilumn.reader.engine.NoteSpec
import orilumn.reader.ui.reader.AnnotationState
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批注嵌入段落之后，落库的原书区间读回阅读面时必须落在**原来那段字**上
 * （`docs/批注嵌入段落-实施方案.md` §2.2/§8.8）。
 *
 * 宿主是唯一的换算层：`annotationsForChapter` 给阅读面的是展示坐标，装饰 / 命中直接拿它画。
 * 批注嵌入让展示坐标整体后移，若换算没算上插入表，整章高亮就偏了。这里用真书走一遍
 * 「读标注（未推表）→ 推表 → 重排 → 再读标注」，把两段标注的框都落回原文。
 */
class NoteAnnotationOffsetDesktopTest {

    private fun sampleBook(): File {
        val all = File("../books")
            .listFiles { f -> f.isFile && f.name.endsWith(".epub", ignoreCase = true) }
            ?.sortedBy { it.name } ?: emptyList()
        org.junit.Assume.assumeTrue("无语料跳过：${File("../books").absolutePath}", all.isNotEmpty())
        return all.first()
    }

    private fun tmpRoot(): File = Files.createTempDirectory("orilumn-note-offset").toFile()

    @Test
    fun `upstream original ranges still frame the same text after notes are pushed`() = runBlocking {
        val root = tmpRoot()
        val store = DesktopShelfStore(root)
        store.load()
        val entry = store.addBook("note offset", null, sampleBook().absolutePath, null)
        val host = DesktopReaderHost(
            bookFile = entry.filePath,
            bookId = entry.id,
            store = store,
            settings = ReaderSettings.DEFAULT,
            density = 1f,
            viewportW = 760,
            viewportH = 1000,
            fontLibrary = store.fontLibrary(),
        )
        try {
            host.open()
            // 章首可能是题记 / 插图页：找一章够长的正文来放两段标注。
            var ch = -1
            var text = ""
            for (i in 0 until 40) {
                if (host.chapterStart(i) == null) continue
                val t = host.textOf(i, 0, Int.MAX_VALUE).orEmpty()
                if (t.length > 400) {
                    ch = i
                    text = t
                    break
                }
            }
            assertTrue("找不到够长的正文，换本书再测", ch >= 0)
            val pos = host.chapterStart(ch) ?: error("章首应有页")

            // 一条带批注的标注（批注就锚在它自己的区间末端）+ 一条纯高亮，都在批注之后。
            val noted = Annotation(
                bookId = entry.id, chapter = ch, charStart = 40, charEnd = 60,
                kind = AnnotationKind.Highlight, note = "批注甲",
            )
            val plain = Annotation(
                bookId = entry.id, chapter = ch, charStart = 200, charEnd = 220,
                kind = AnnotationKind.Highlight,
            )
            val savedNoted = store.addAnnotation(noted)
            val savedPlain = store.addAnnotation(plain)

            // 推表之前读回：插入表为空，展示坐标 = 原书坐标（这一段只是基线）。
            val before = host.annotationsForChapter(ch).associateBy { it.id }
            assertEquals(200, before.getValue(savedPlain.id).charStart)
            assertEquals(220, before.getValue(savedPlain.id).charEnd)

            // 用户层派生（shared-ui 的 noteEmbedSpecsOf 同口径）：阅读面坐标 → 原书锚点。
            val specs = before.values.mapNotNull { a ->
                val note = a.note ?: return@mapNotNull null
                val r = host.originalRangeOf(a.chapter, a.charStart, a.charEnd) ?: return@mapNotNull null
                NoteSpec(
                    key = a.id,
                    text = note,
                    charStart = r.first,
                    charEnd = r.last + 1,
                    style = NoteEmbedStyle(fontPx = 12f),
                )
            }
            assertEquals("应推一条嵌入批注", 1, specs.size)

            host.setNoteEmbedEnabled(true)
            assertEquals(
                "批注文字进了正文 ⇒ 版式变了",
                NotePush.RELAYOUT,
                host.setChapterNotes(ch, specs),
            )
            val originalAnchor =
                host.originalRangeOf(ch, pos.slice.charStart, pos.slice.charEnd)?.first ?: 0
            host.noteEmbedRelayout(ch, originalAnchor)

            // 推表之后读回：装饰按这份展示坐标画，必须仍然圈住当初那两段原文。
            val after = host.annotationsForChapter(ch).associateBy { it.id }
            val displayText = host.textOf(ch, 0, Int.MAX_VALUE).orEmpty()
            fun framedText(id: Long): String {
                val a = after.getValue(id)
                return displayText.substring(a.charStart, a.charEnd)
            }
            assertEquals(text.substring(40, 60), framedText(savedNoted.id))
            assertEquals(text.substring(200, 220), framedText(savedPlain.id))
            assertTrue(
                "批注之后的标注应整体后移（插入表真的生效了）",
                after.getValue(savedPlain.id).charStart > before.getValue(savedPlain.id).charStart,
            )

            // 重读之后再派生一遍推表：锚点必须落回同一处，否则「重读 → 重推 → 再重排」会打转。
            val specsAgain = after.values.mapNotNull { a ->
                val note = a.note ?: return@mapNotNull null
                val r = host.originalRangeOf(a.chapter, a.charStart, a.charEnd) ?: return@mapNotNull null
                NoteSpec(
                    key = a.id,
                    text = note,
                    charStart = r.first,
                    charEnd = r.last + 1,
                    style = NoteEmbedStyle(fontPx = 12f),
                )
            }
            assertEquals(
                "展示坐标换回原书锚点应与上一轮一致（不再重排）",
                NotePush.NONE,
                host.setChapterNotes(ch, specsAgain),
            )
        } finally {
            host.close()
        }
    }

    /**
     * 用户实际撞到的那条路：**邻章预读快照**是在推批注表之前读的，翻过去时按新正文画，
     * 整章高亮 / 划线就偏了。`docs/批注嵌入段落-实施方案.md` §3：插入表一变，展示坐标全部重算。
     */
    @Test
    fun `prefetched snapshot taken before the push would frame the wrong text`() = runBlocking {
        val root = tmpRoot()
        val store = DesktopShelfStore(root)
        store.load()
        val entry = store.addBook("note offset prefetch", null, sampleBook().absolutePath, null)
        val host = DesktopReaderHost(
            bookFile = entry.filePath,
            bookId = entry.id,
            store = store,
            settings = ReaderSettings.DEFAULT,
            density = 1f,
            viewportW = 760,
            viewportH = 1000,
            fontLibrary = store.fontLibrary(),
        )
        try {
            host.open()
            var ch = -1
            var text = ""
            for (i in 0 until 40) {
                if (host.chapterStart(i) == null) continue
                val t = host.textOf(i, 0, Int.MAX_VALUE).orEmpty()
                if (t.length > 400) {
                    ch = i
                    text = t
                    break
                }
            }
            assertTrue("找不到够长的正文，换本书再测", ch >= 0)
            val pos = host.chapterStart(ch) ?: error("章首应有页")

            store.addAnnotation(
                Annotation(
                    bookId = entry.id, chapter = ch, charStart = 40, charEnd = 60,
                    kind = AnnotationKind.Highlight, note = "批注甲",
                ),
            )
            val plain = store.addAnnotation(
                Annotation(
                    bookId = entry.id, chapter = ch, charStart = 200, charEnd = 220,
                    kind = AnnotationKind.Highlight,
                ),
            )

            // 读者还在别的章：这一章的标注进**预读快照**（此时插入表为空，展示坐标 = 原书坐标）。
            val state = AnnotationState(host)
            state.load(if (ch == 0) 1 else 0)
            state.prefetch(ch)
            assertEquals(200, state.annotationsFor(ch)!!.single { it.id == plain.id }.charStart)

            val specs = host.annotationsForChapter(ch).mapNotNull { a ->
                val note = a.note ?: return@mapNotNull null
                val r = host.originalRangeOf(a.chapter, a.charStart, a.charEnd) ?: return@mapNotNull null
                NoteSpec(
                    key = a.id,
                    text = note,
                    charStart = r.first,
                    charEnd = r.last + 1,
                    style = NoteEmbedStyle(fontPx = 12f),
                )
            }
            assertEquals("应推一条嵌入批注", 1, specs.size)
            host.setNoteEmbedEnabled(true)
            host.setChapterNotes(ch, specs)
            val anchor = pos.slice.let { host.originalRangeOf(ch, it.charStart, it.charEnd)?.first ?: 0 }
            host.noteEmbedRelayout(ch, anchor)

            val displayText = host.textOf(ch, 0, Int.MAX_VALUE).orEmpty()
            assertTrue(
                "批注文字应已进正文（否则这条测试测不到偏移）",
                displayText.length > text.length,
            )
            val stale = state.annotationsFor(ch)!!.single { it.id == plain.id }
            assertTrue(
                "旧的预读快照按新正文读，圈的已经不是当初那段字——这正是偏移",
                displayText.substring(stale.charStart, stale.charEnd) != text.substring(200, 220),
            )

            // 修复路径：丢掉旧快照、按新插入表重读。
            state.dropPrefetched(ch)
            state.prefetch(ch)
            val fresh = state.annotationsFor(ch)!!.single { it.id == plain.id }
            assertEquals(text.substring(200, 220), displayText.substring(fresh.charStart, fresh.charEnd))

            // 翻进这一章（load 走预热路径）拿到的也是新坐标。
            state.load(ch)
            val loaded = state.annotations.single { it.id == plain.id }
            assertEquals(text.substring(200, 220), displayText.substring(loaded.charStart, loaded.charEnd))
        } finally {
            host.close()
        }
    }
}
