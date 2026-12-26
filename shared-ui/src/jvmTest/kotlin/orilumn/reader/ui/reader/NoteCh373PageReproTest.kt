package orilumn.reader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真机 ch=373 那一页的落位回归（桌面日志 2026-12-23 22:58:04）。
 *
 * 现场问题：「这是排比句吧？」（选区「拉动弹簧、扭动弹簧、破坏弹簧」）被顶到上页边距带，
 * 离自己的原文 84px、引线 90px。根因是旧的两阶段竞争里，长批注拿着自己**第 3 格**
 * （区 4 的单区备用）去挤它的**第 1 格**（紧贴原文正上方），挤完自己又升级到名次更高的
 * 跨区扩展框走掉，被挤走的这条回不到原位。
 *
 * 现在每条批注每轮只拿自己候选链的第一格去比，输掉才删掉、后面的依次顶上来——
 * 长批注的第一格是区 16 的扩展框，跟区 4 无冲突，两边各得其所。
 */
class NoteCh373PageReproTest {

    @Test
    fun `紧贴原文正上方的首选位不被远处的批注抢走`() {
        val placed = NoteCh373PageRepro.place()
        val regions = NoteCh373PageRepro.regions
        val chains = NoteCh373PageRepro.chains

        val parallel = placed.getValue(9L)
        assertEquals("落在区 4（第 2 行行带右侧）", 4, parallel.regionId)
        assertEquals("用的是候选链第一格", 0, chains.getValue(9L).indexOfFirst { it === parallel })
        // 框底贴原文上缘：紧贴原文正上方，不再被顶到页边距。
        val source = NoteCh373PageRepro.notes.first { it.annotationId == 9L }.rects.single()
        assertEquals("框底贴住原文上缘", source.top, parallel.rect.bottom, 0.5f)

        val long = placed.getValue(11L)
        assertEquals("长批注落在区 16（自己的扩展框）", 16, long.regionId)
        assertEquals(0, chains.getValue(11L).indexOfFirst { it === long })

        for (note in NoteCh373PageRepro.notes) {
            val choice = placed[note.annotationId]
            assertTrue("「${note.text.take(6)}」要落得下", choice != null)
            val region = regions.getOrNull(choice!!.regionId)
            assertTrue("「${note.text.take(6)}」的区要在", region != null)
            assertTrue(
                "「${note.text.take(6)}」的框要在自己那个区里",
                choice.rect.left >= region!!.rect.left - 0.5f &&
                    choice.rect.right <= region.rect.right + 0.5f,
            )
        }
    }
}
