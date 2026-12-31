package orilumn.reader.engine.skia

import orilumn.reader.data.font.FontFace
import orilumn.reader.data.font.FontFaceMatcher
import orilumn.reader.data.font.SubfamilyMetric
import orilumn.reader.data.font.cssWeight
import orilumn.reader.data.font.cssWidthClass
import orilumn.reader.engine.css.BookFont
import orilumn.reader.engine.css.FontDemand
import orilumn.reader.engine.text.TypographicProfile
import orilumn.reader.io.Logger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * F4b 用户字库装池共享核（平板/桌面同调，语义逐字沿旧 `ReaderActivity.syncSkiaPool`）：
 * 槽位族 + 按需族 → (族,字重,斜体) 笛卡尔 → [FontFaceMatcher] 选文件 → 读字节 →
 * 内嵌条目 + 书内条目（+ 可选系统衬线）。
 *
 * 两段式（翻页零 IO）：[select] 纯选择（签名用 id + 文件长度，长度由调用方探，
 * common 吃不到 `java.io.File`）；命中旧签名即池已是该集合，直接返回不读字节；
 * [assemble] 读字节装配（失败计数给调用方：有失败的不记名，下次重试）。
 * P2-b：无用户需求时仍保留书内字体（否则翻页回调把书内条目逐出池）。
 */
object FontPoolSync {

    /** [select] 结果：待装载面 + 预签名（含书内部分；调用方拼后与上次比对）。 */
    data class Selection(val selected: List<FontFace>, val sizes: Map<Long, Long>, val sig: String)

    /** (族,字重,斜体) 笛卡尔（槽位默认档 + 按需档共用构造）。 */
    fun triplesFor(families: Set<String>, weights: Set<Int>, italics: Set<Boolean>): Set<Triple<String, Int, Boolean>> =
        families.flatMap { f -> weights.flatMap { w -> italics.map { i -> Triple(f, w, i) } } }.toSet()

    /** [assemble] 结果：进池集合 + 加载失败数（>0 则调用方不记名）。 */
    data class Assembled(val embedded: List<SkiaFontPool.EmbeddedFont>, val failed: Int)

    fun select(
        faces: List<FontFace>,
        slotFamilies: Set<String>,
        demand: FontDemand,
        bookEntries: List<SkiaFontPool.EmbeddedFont>,
        fileSize: (String) -> Long?,
        /**
         * 用户选定的字重（按槽位隔离的键 `"slot|family"`，外加无槽位的旧表）。
         * **只用于把该档面预装进池**——用户在 UI 选的字重经 `ReaderUiSheet` 以 tier-44 声明进级联，
         * 渲染层直接拿到那个值；渲染层无权改写（见 `SkParagraphFactory.runFontStyle`）。
         * 池里必须有这一档面，否则级联选中的字重在设备上无处可取（回落成默认面 ⇒ 用户看着"没反应"）。
         * 只含正文 / 标题两个按书私有的槽：全局字体槽只挑字族、不挑字重。
         */
        anchorsBySlot: Map<String, Int> = emptyMap(),
        anchors: Map<String, Int> = emptyMap(),
    ): Selection {
        val slotAnchorWeights = buildSet {
            for (fam in slotFamilies) {
                anchorsBySlot["fontBody|$fam"]?.let { add(it) }
                anchorsBySlot["fontTitle|$fam"]?.let { add(it) }
                anchors[fam]?.let { add(it) }
            }
            // 恒保 400/700：UA `h1..h6{bold}` 与正文默认 400 在任何书里都会出现，
            // 不装这两档等于连原书基线都画不出来（用户没选字重时也必须有面）。
            add(400); add(700)
        }
        // 槽族也不再无条件双装斜体面：书里没出现斜体时，Sarasa 这类每档另带一个 30MB 斜体
        // 文件的族会被整批白装进池，叠上整书重排直接把 512MB 堆压到 OOM。书里真有斜体时
        // demand.italic=true，斜体面照旧进池（与按需族同一口径）。
        val italics = if (demand.italic) setOf(false, true) else setOf(false)
        val triples = triplesFor(slotFamilies, slotAnchorWeights, italics) +
            triplesFor(demand.families, demand.weights + setOf(400, 700), italics)
        if (triples.isEmpty()) return Selection(emptyList(), emptyMap(), "#" + bookSig(bookEntries))
        val selected = triples.flatMap { (fam, w, i) ->
            val family = faces.filter { it.familyName == fam || it.displayName == fam }
            if (family.isEmpty()) return@flatMap emptyList<FontFace>()
            // 不裁剪池：多档面全部并存，级联选中的任意字重都有对应面可选。
            val pathed = family.filter { it.path != null }
            listOfNotNull(FontFaceMatcher.choose(pathed.ifEmpty { family }, w, i, width = 5))
        }.distinctBy { it.id }
        val sizes = selected.mapNotNull { f ->
            val p = f.path ?: return@mapNotNull null
            val len = fileSize(p) ?: return@mapNotNull null
            f.id to len
        }.toMap()
        val sig = (sizes.map { "${it.key}:${it.value}" }.sorted().joinToString("|")) + "#" + bookSig(bookEntries)
        // 缺文件/无 path（系统行）的面不进装载集：前者下次文件出现即签名变化自动重试
        // （沿旧语义），后者走系统字体集合、无需字节。
        return Selection(selected.filter { sizes.containsKey(it.id) }, sizes, sig)
    }

    fun assemble(
        selected: List<FontFace>,
        fontBytes: (Long) -> ByteArray?,
        bookEntries: List<SkiaFontPool.EmbeddedFont>,
        systemSerif: SkiaFontPool.EmbeddedFont? = null,
        logTag: String = "Orilumn.Font",
    ): Assembled {
        var failed = 0
        val embedded = selected.mapNotNull { f ->
            val bytes = fontBytes(f.id)
            if (bytes == null) {
                failed++
                Logger.w(logTag, "skia fonts skip unreadable id=${f.id} family=${f.familyName}")
                return@mapNotNull null
            }
            // 字重/斜体必须一起交给池：装池时要按这个口径改写字形二进制（见 embeddedFontProvider），
            // 否则 UI 纠正过的字重到 Skia 又变回文件原值，选面与渲染各说各话。
            SkiaFontPool.EmbeddedFont.forFace(
                f.familyName,
                f.displayName,
                bytes,
                weight = f.cssWeight,
                italic = SubfamilyMetric.italic(f.subfamily),
            )
        }
        return Assembled(embedded + bookEntries + listOfNotNull(systemSerif), failed)
    }

    /** 书内签名（用户/系统条目顺序无关，拼进总签名；调用方另拼用户部分）。 */
    fun bookSig(bookEntries: List<SkiaFontPool.EmbeddedFont>): String =
        bookEntries.map { "${it.familyName}:${it.byteSize}" }.sorted().joinToString("|")

    /** [syncPool] 结果：池是否变化 + 调用方应记住的新签名（有失败时沿用旧签名，下次重试）。 */
    data class PoolSyncResult(val changed: Boolean, val sig: String?)

    /**
     * 跨宿主写互斥（公平锁）：桌面换字体重建宿主时，新旧控制器并发追装同一全局池；
     * 无锁即后完成者赢——旧宿主的大文件读完得晚就会盖掉新字，切换时好时坏。
     * 公平锁保证先发起者先落定（旧写完新覆盖），新宿主恒赢；等锁中被取消（旧宿主
     * dispose）即直接掉队不写。单宿主/平板路径无竞争，快照比对后才进锁，零开销。
     */
    private val poolWriteMutex = Mutex()

    /**
     * Q1-5 收敛：两壳装池编排单源（平板 `syncSkiaPool` 与桌面 `topUpSkiaFonts` 同义实现）。
     * 宿主只留 `lastSig`/`bookEntries` 状态与 IO 调度；孤儿自愈→选择→签名比对→装配→落池→日志全在此。
     */
    suspend fun syncPool(
        profile: TypographicProfile,
        demand: FontDemand,
        bookEntries: List<SkiaFontPool.EmbeddedFont>,
        lastSig: String?,
        loadFaces: suspend () -> List<FontFace>?,
        fileSize: (String) -> Long?,
        fontBytes: (Long) -> ByteArray?,
        systemSerif: SkiaFontPool.EmbeddedFont? = null,
        /**
         * **级联之外**仍要保证有面可取的族（族名 → 字重）。
         *
         * 旁注字体就属于这一类：它只作用于覆盖层（不进级联、不影响正文版式），但字形同样
         * 只从共用池取——不进池，引擎解析不到那个族，画出来就是平台默认字体。
         * 权重口径与槽位字重锚点相同：只决定「池里装哪几档面」，不改级联结论。
         */
        extraFamilies: Map<String, Int> = emptyMap(),
        logTag: String = "Orilumn.Font",
    ): PoolSyncResult {
        // 字重锚点**不再**下发给渲染层：级联（UI tier 44）已经决定了请求字重，
        // 渲染层私自改写就是 `Cascade` 决策 6 禁止的 post-hoc mutation。
        // 这里只用它决定"池里要装哪几档面"——不装的话级联选中的字重在设备上无处可取。
        val faces = loadFaces() ?: return PoolSyncResult(false, lastSig)
        // 槽族：正文/标题（按书私有）+ 代码/衬线/无衬线/楷体/仿宋（全局）。通用族替换与
        // 楷体/仿宋映射的目标族必须进池，否则读者选的字体在设备上找不到面。
        val slotFams = (setOf(
            profile.fontBody, profile.fontTitle, profile.fontCode,
            profile.fontSerif, profile.fontSans, profile.fontKaiti, profile.fontFangsong,
        )
            .map { it.trim() }.filter { it.isNotEmpty() }.toSet() + extraFamilies.keys)
        val sel = select(
            faces, slotFams, demand, bookEntries, fileSize,
            // 只有正文 / 标题两个按书私有的槽有用户字重；全局字体槽只挑字族。
            anchorsBySlot = profile.fontWeightAnchorsBySlot,
            anchors = profile.fontWeightAnchors + extraFamilies,
        )
        Logger.i(
            logTag,
            "skia fonts selected " +
                sel.selected.joinToString { "${it.familyName}/${it.subfamily}#${it.id}:${it.cssWeight}/w${it.cssWidthClass}" } +
                " anchors=" + profile.fontWeightAnchorsBySlot,
        )
        if (sel.sig == lastSig) return PoolSyncResult(false, lastSig)
        return poolWriteMutex.withLock {
            val asm = assemble(sel.selected, fontBytes, bookEntries, systemSerif)
            val changed = SkiaFontPool.setEmbedded(asm.embedded)
            val sig = if (asm.failed == 0) sel.sig else lastSig
            if (changed || asm.failed > 0) {
                val mb = asm.embedded.sumOf { it.byteSize } / 1048576
                Logger.w(logTag, "skia fonts refreshed families=${asm.embedded.size} mb=$mb needed=$slotFams failed=${asm.failed}")
            }
            PoolSyncResult(changed, sig)
        }
    }

    /**
     * 书内字体合并（两壳 `syncBookFonts` 同义）：集合无变化回 null（调用方直接 false），
     * 有变化回新集合（调用方替换后走统一合并装载）。
     */
    fun mergeBookFonts(
        current: List<SkiaFontPool.EmbeddedFont>,
        fonts: List<BookFont>,
    ): List<SkiaFontPool.EmbeddedFont>? {
        val entries = fonts.map { SkiaFontPool.EmbeddedFont(it.family, it.bytes, weight = it.weight, italic = it.italic) }
        val sigOf: (List<SkiaFontPool.EmbeddedFont>) -> List<Pair<String, Int>> =
            { list -> list.map { it.familyName to it.byteSize }.sortedBy { it.first } }
        return if (sigOf(entries) == sigOf(current)) null else entries
    }
}
