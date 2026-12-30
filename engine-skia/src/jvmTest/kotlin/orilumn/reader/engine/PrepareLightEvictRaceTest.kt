package orilumn.reader.engine

import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 真机 2026-12-30 开书崩溃回归：`prepareLight`（预填线程）与 `evictParsedState`（开书线程
 * 修订作废）并发时，后者的结构清在锁外穿插进前者的 check-build-read 窗口，把
 * `parsedAuthorSheets` 撕成 null，`prepareLight` 空指针。修复：`evictParsedState` 的结构清
 * 与 `prepareLight` 同锁。本测试让两类操作并发跑，断言不抛异常且结果仍有块。
 */
class PrepareLightEvictRaceTest {

    @Test
    fun `prepareLight 与 evictParsedState 并发不崩`() {
        val profile = TypographicProfile.build(ReaderSettings.DEFAULT)
        val root = HtmlTreeConverter().convert(
            "<html><body><h1>Chapter one</h1>" +
            "<p>Paragraph one: the quick brown fox jumps over the lazy dog. Padding keeps the text flowing.</p>" +
            "<p>Paragraph two with a little more body text so the leaf enumeration has something to work on.</p>" +
            "</body></html>",
        )!!
        val bundle = CssBundle(listOf("body { margin: 0; } p { margin: 0.8em 0; } h1 { margin: 1em 0; }"))
        val unit = ChapterUnit(0)
        val structure = unit.structureCache
        val layouter = BoxChapterLayouter()
        val failure = AtomicReference<Throwable>()
        val threads = listOf(
            thread(name = "prepare") {
                repeat(200) {
                    try {
                        // 交替版心：key 每次都变，逼 `prepareLight` 重解析 + 重算结构，
                        // 把 check-build-read 窗口拉长，锁外清才穿得进来。
                        val light = layouter.prepareLight(root, bundle, profile, if (it % 2 == 0) 720 else 721, structure, 1280)
                        if (light.totalBlocks <= 0) fail("prepareLight 返回零块")
                        if (light.globalCharStarts.size != light.totalBlocks) fail("叶集与起点撕裂：blocks=${light.totalBlocks} starts=${light.globalCharStarts.size}")
                    } catch (e: Throwable) { failure.compareAndSet(null, e) }
                }
            },
            thread(name = "evict") {
                repeat(200) {
                    try { unit.evictParsedState() } catch (e: Throwable) { failure.compareAndSet(null, e) }
                }
            },
        )
        threads.forEach { it.join() }
        if (failure.get() != null) throw failure.get()
        // 清完后还能正常重建。
        val light = layouter.prepareLight(root, bundle, profile, 720, structure, 1280)
        assertTrue(light.totalBlocks > 0)
        assertTrue(light.globalCharStarts.isNotEmpty())
    }
}
