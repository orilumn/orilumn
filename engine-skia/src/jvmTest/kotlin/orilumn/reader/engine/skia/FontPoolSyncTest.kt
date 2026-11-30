package orilumn.reader.engine.skia

import kotlinx.coroutines.runBlocking
import orilumn.reader.data.font.FontFace
import orilumn.reader.data.font.SubfamilyMetric
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.css.FontDemand
import orilumn.reader.engine.text.TypographicProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * F4b 装池共享核单测（沿旧 `ReaderActivity.syncSkiaPool` 语义）：选择→签名→装配，
 * 无需求保书内，缺文件重试。需本机 TTF，缺席即跳过。
 */
class FontPoolSyncTest {

    private val ttf: File? = listOf(
        "/System/Library/Fonts/Supplemental/Arial.ttf",
        "/System/Library/Fonts/Supplemental/Times New Roman.ttf",
    ).map { File(it) }.firstOrNull { it.isFile }

    private fun importedFace(file: File) = FontFace(
        id = 7,
        familyName = "PoolSyncFam",
        displayName = "PoolSyncFam",
        subfamily = "Regular",
        source = FontFace.SOURCE_IMPORTED,
        path = file.absolutePath,
        lang = "latin",
    )

    @Test
    fun selectAssembleRoundTrip() {
        val file = ttf ?: return
        val face = importedFace(file)
        val sizes: (String) -> Long? = { p -> File(p).takeIf { it.isFile }?.length() }
        try {
            val sel = FontPoolSync.select(listOf(face), setOf("PoolSyncFam"), FontDemand.EMPTY, emptyList(), sizes)
            assertEquals(listOf(face), sel.selected)
            assertTrue(sel.sig.isNotBlank())

            val asm = FontPoolSync.assemble(sel.selected, { id -> if (id == face.id) file.readBytes() else null }, emptyList())
            assertEquals(0, asm.failed)
            assertEquals(1, asm.embedded.size)
            assertTrue(SkiaFontPool.setEmbedded(asm.embedded))
            // 同签名二次即命中（调用方比对后跳过，不重建）。
            assertTrue(!SkiaFontPool.setEmbedded(asm.embedded))
        } finally {
            SkiaFontPool.setEmbedded(emptyList())
        }
    }

    @Test
    fun emptyDemandKeepsBookEntries() {
        val book = SkiaFontPool.EmbeddedFont("BookFam", byteArrayOf(1, 2, 3))
        val sel = FontPoolSync.select(emptyList(), emptySet(), FontDemand.EMPTY, listOf(book), fileSize = { null })
        assertTrue(sel.selected.isEmpty())
        val asm = FontPoolSync.assemble(sel.selected, { null }, listOf(book))
        assertEquals(listOf(book), asm.embedded)
        assertEquals(0, asm.failed)
    }

    @Test
    fun missingFileRetries() {
        val face = importedFace(File("/nonexistent/x.ttf"))
        val sel = FontPoolSync.select(listOf(face), setOf("PoolSyncFam"), FontDemand.EMPTY, emptyList(), fileSize = { null })
        assertTrue(sel.selected.isEmpty())
        // 缺文件不进签名：文件出现即签名变化（与有文件时的签名不同）。
        val file = ttf ?: return
        val sel2 = FontPoolSync.select(
            listOf(face.copy(path = file.absolutePath)), setOf("PoolSyncFam"), FontDemand.EMPTY, emptyList(),
            fileSize = { p -> File(p).takeIf { it.isFile }?.length() },
        )
        assertEquals(1, sel2.selected.size)
    }

    @Test
    fun mixedBucketPrefersFaceWithFile() {
        // 实机回归：导入 Sarasa 行（族中文名）与系统 Sarasa 行（displayName 中文向上）
        // 同桶时，旧逻辑按 DB 顺序选到无文件的系统面 → size 探空 → 整桶落空 families=0；
        // 有文件的导入面优先，槽位切换才装得进池。
        val file = ttf ?: return
        val system = FontFace(
            id = 1,
            familyName = "Sarasa Term SC Nerd",
            displayName = "更纱终端书呆黑体-简",
            subfamily = "粗体",
            source = FontFace.SOURCE_SYSTEM,
            path = null,
            lang = "cjk",
        )
        val imported = FontFace(
            id = 2,
            familyName = "更纱终端书呆黑体-简",
            displayName = "更纱终端书呆黑体-简-粗体",
            subfamily = "粗体",
            source = FontFace.SOURCE_IMPORTED,
            path = file.absolutePath,
            lang = "cjk",
        )
        val sizes: (String) -> Long? = { p -> File(p).takeIf { it.isFile }?.length() }
        // 系统行在前（DB 旧行优先）也必须选中导入面。
        val sel = FontPoolSync.select(
            listOf(system, imported), setOf("更纱终端书呆黑体-简"), FontDemand.EMPTY, emptyList(), sizes,
        )
        assertEquals(listOf(2L), sel.selected.map { it.id })
    }

    @Test
    fun noteFontExtraFamilyEntersPoolEvenWhenNotInProfileSlots() = runBlocking {
        // 旁注字体只作用于覆盖层，不在 profile 的五个槽里。若只按槽位族选面，读者挑的批注字体
        // 永远进不了池 ⇒ 引擎解析不到、画出来是平台默认字体（平板实测的「批注字体不对」）。
        val file = ttf ?: return@runBlocking
        val face = importedFace(file)
        val sizes: (String) -> Long? = { p -> File(p).takeIf { it.isFile }?.length() }
        val profile = TypographicProfile.build(ReaderSettings())
        suspend fun sync(extra: Map<String, Int>) = FontPoolSync.syncPool(
            profile = profile,
            demand = FontDemand.EMPTY,
            bookEntries = emptyList(),
            lastSig = null,
            loadFaces = { listOf(face) },
            fileSize = sizes,
            fontBytes = { id -> if (id == face.id) file.readBytes() else null },
            extraFamilies = extra,
            logTag = "test",
        )
        SkiaFontPool.setEmbedded(emptyList())
        try {
            // 没有旁注需求：池里没有可装的面（空池也不变）。
            assertFalse(sync(emptyMap()).changed)
            // 带上旁注族：它必须被选中装池。
            assertTrue(sync(mapOf("PoolSyncFam" to 500)).changed)
        } finally {
            SkiaFontPool.setEmbedded(emptyList())
        }
    }

    @Test
    fun slotFamiliesLoadItalicOnlyWhenTheBookNeedsIt() {
        // 槽族以前无条件 false+true 双装；Sarasa 每档还带一个 30MB 斜体文件，
        // 书里没斜体时白装一整套大字体，叠上整书重排把平板 512MB 堆挤爆。
        fun f(id: Long, sub: String) = FontFace(
            id = id, familyName = "ItalicFam", displayName = "ItalicFam-$sub", subfamily = sub,
            source = FontFace.SOURCE_IMPORTED, path = "/fonts/$id", lang = "cjk",
        )
        val faces = listOf(f(1, "Regular"), f(2, "Bold"), f(3, "Italic"), f(4, "Bold Italic"))
        val sizes: (String) -> Long? = { 1L }
        val upright = FontPoolSync.select(faces, setOf("ItalicFam"), FontDemand.EMPTY, emptyList(), sizes)
        assertTrue(upright.selected.isNotEmpty())
        assertFalse("书里没斜体时不装斜体面", upright.selected.any { SubfamilyMetric.italic(it.subfamily) })

        val withItalic = FontPoolSync.select(
            faces, setOf("ItalicFam"), FontDemand(families = setOf("ItalicFam"), italic = true), emptyList(), sizes,
        )
        assertTrue("书里真有斜体时斜体面仍要进池", withItalic.selected.any { SubfamilyMetric.italic(it.subfamily) })
    }

    @Test
    fun anchorWeightFaceIsLoadedWithoutNarrowingTheBucket() {
        // 用户字重是UI 层（tier 44）声明，级联里就赢 ⇒ 池必须**装得下那一档面**，
        // 但绝不能收窄成单面（旧实现只装锚点档 ⇒ 用户选 700 时 400 的段落回落默认面）。
        val file = ttf ?: return
        val regular = importedFace(file).copy(id = 11, subfamily = "Regular")
        val bold = importedFace(file).copy(id = 12, subfamily = "Bold")
        val sizes: (String) -> Long? = { q -> File(q).takeIf { it.isFile }?.length() }
        val sel = FontPoolSync.select(
            listOf(regular, bold), setOf("PoolSyncFam"), FontDemand.EMPTY, emptyList(), sizes,
            anchors = mapOf("PoolSyncFam" to 700),
        )
        val ids = sel.selected.map { it.id }
        assertTrue("用户选的 700 档面必须在池里（否则级联选中的字重无处可取）", ids.contains(12L))
        assertTrue("400 基线面同时保留（UA h1{bold}/正文 400 任何书都会用到）", ids.contains(11L))
        // 无锚点：400/700 两档基线恒在。
        val sel2 = FontPoolSync.select(
            listOf(regular, bold), setOf("PoolSyncFam"), FontDemand.EMPTY, emptyList(), sizes,
        )
        val ids2 = sel2.selected.map { it.id }
        assertTrue(ids2.contains(11L))
        assertTrue(ids2.contains(12L))
    }
}
