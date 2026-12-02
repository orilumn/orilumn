package orilumn.reader.engine.skia

import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.paragraph.FontCollection

/**
 * 用户字库的进程共用 Skia 字体集合（G 阶段铁律的落实点）。
 *
 * 断行（[InhouseParagraphBreaker]）与绘制（[LineWindowDrawer]）的默认集合都取自这里，
 * 保证量与画永远是**同一实例**：用户导入字体只改变字形度量（换行位置会动），两边用不同
 * 集合即错位。空字库时退化为 [SkParagraphFactory.defaultCollection]，行为与此前一致。
 *
 * 线程：宿主在 IO 线程 [setEmbedded]（开书前 + 字库增删后），绘制/排版线程只读 [current]。
 * 集合切换后宿主负责重排（新度量 → 新断行），本对象只管“同一实例”。
 */
object SkiaFontPool {

    /** 一份要装入共用池的字体二进制：族名 + 别名（展示名）都注册，槽位存哪个名池里就认哪个名。 */
    data class EmbeddedFont(
        val familyName: String,
        val bytes: ByteArray,
        val aliases: List<String> = emptyList(),
        /** ttc/otc 集合内的面序号（0 为第一个面）：宿主补装系统 CJK 衬线 ttc 时用它指定 SC/TC 面。 */
        val faceIndex: Int = 0,
        val weight: Int? = null,
        val italic: Boolean? = null,
        /** 字节数固定下来：字体集合建好后 JVM 侧字节可释放，签名不能跟着变成 0。 */
        val byteSize: Int = bytes.size,
    ) {
        companion object {
            /**
             * 按“族名 + 展示名双注册”装配条目（展示名与族名相同时不重复）：级联槽位存哪个名，
             * 池里就得认哪个名——该对应策略归引擎，不在各宿主重复。
             */
            fun forFace(familyName: String, displayName: String, bytes: ByteArray, weight: Int? = null, italic: Boolean? = null): EmbeddedFont =
                EmbeddedFont(
                    familyName = familyName,
                    bytes = bytes,
                    aliases = listOfNotNull(
                        displayName.takeIf { it.isNotBlank() && it != familyName },
                    ),
                    weight = weight,
                    italic = italic,
                )
        }
    }

    @Volatile
    private var fonts: List<EmbeddedFont> = emptyList()

    @Volatile
    private var cached: FontCollection? = null

    /** 与 [cached] 同步构建的 manager 链（逐码本量宽器用，见 [SkiaRunMeasurer]）。 */
    @Volatile
    private var cachedMgrs: List<FontMgr>? = null

    /**
     * 字库代次：[setEmbedded] 实变即 +1（不变不加）。
     *
     * 取面缓存（[SkiaRunMeasurer] 的面表/保底表，键里只有族栈字重字号、没有池身份）
     * 靠它判断过期：池内容变了而缓存不认，就是“换字体/换字重要退出重进才生效”。
     */
    @Volatile
    private var generation = 0L

    /** 当前字库代次（只读）。 */
    fun generation(): Long = generation

    /** 当前共用集合（断行/绘制默认参数都取它）。 */
    fun current(): FontCollection =
        cached ?: synchronized(this) {
            cached ?: build().also {
                cached = it
                // provider 已把字节复制进 Skia（Data.makeFromBytes）；JVM 侧 ByteArray 继续留着
                // 只是在整书重排时白占几十上百 MB，导入大 CJK 字族能直接把 512MB 堆顶到 OOM。
                releaseBytesLocked()
            }
        }

    /** 只清 JVM 侧字节，保留 [EmbeddedFont.byteSize] 供签名与日志继续用。 */
    private fun releaseBytesLocked() {
        if (fonts.none { it.bytes.isNotEmpty() }) return
        fonts = fonts.map { if (it.bytes.isEmpty()) it else it.copy(bytes = ByteArray(0)) }
    }

    /**
     * 当前 manager 链，**顺序即优先级**：内嵌资产端（可空）→ 系统端。
     *
     * 与 [current] 是**同一次 [build] 的两个产物**，共用同一个 provider 实例 —— 逐码本量宽器
     * 自己遍历这条链做「族栈 × manager」的选面（§2.2(d)），若另起一份资产端，
     * 「量宽器解到的面」与「段落解到的面」就可能不是同一张注册表。
     *
     * 遍历语义是**外层族栈、内层本链**（`FontCollection` 的语义），写反实测偏 49.51px
     * （见 `docs/自建断行引擎-测试计划.md` §T8.3）。
     */
    fun managers(): List<FontMgr> =
        cachedMgrs ?: synchronized(this) {
            current()
            cachedMgrs ?: emptyList<FontMgr>().also { cachedMgrs = it }
        }

    /**
     * 刷新内嵌字库（用户导入/删除后调用）。集合变化才重建；无字库回退系统默认。
     * @return 集合是否发生变化（宿主据此决定是否重排）。
     */
    fun setEmbedded(fonts: List<EmbeddedFont>): Boolean {
        // 签名含字节量与字形口径：同名重导新文件也视为变化（只比名会漏）；用 byteSize 而非
        // bytes.size，因为集合建好后字节会从 JVM 堆释放（见 [releaseBytesLocked]）。
        // 字重/斜体/面序号必须入签名：装池会按它们改写注册用的字形二进制（见
        // `embeddedFontProvider`），只比族名+长度会漏掉「同一文件、纠正后字重变了」。
        val sig = fonts.map { it.signature() }
        val cur = this.fonts.map { it.signature() }
        if (sig == cur) return false
        synchronized(this) {
            this.fonts = fonts.toList()
            cached = null
            cachedMgrs = null
            generation++
        }
        return true
    }

    /** 池内容签名：进注册表的每一项（族名、别名、面序号、字形口径、字节量）。 */
    private data class FontSignature(
        val familyName: String,
        val aliases: List<String>,
        val faceIndex: Int,
        val weight: Int?,
        val italic: Boolean?,
        val byteSize: Int,
    )

    private fun EmbeddedFont.signature(): FontSignature =
        FontSignature(familyName, aliases.sorted(), faceIndex, weight, italic, byteSize)

    private fun build(): FontCollection {
        val list = fonts
        val provider = SkParagraphFactory.embeddedFontProvider(list)
        val chain = ArrayList<FontMgr>(2)
        if (provider != null) chain.add(provider)
        chain.add(SkParagraphFactory.defaultFontMgr())
        cachedMgrs = chain
        val collection = SkParagraphFactory.defaultCollection()
        return if (provider == null) collection else collection.setAssetFontManager(provider)
    }
}
