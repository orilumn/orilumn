package orilumn.reader.engine.skia

/**
 * 进程级渲染配置（渲染层·基础设施）：只描述「字形怎么栅格」，不是样式声明。
 *
 * 目前只有 TrueType 强制自动微调一个开关：源自用户层设置 `ReaderSettings.forceAutoHint`
 * （全局、版式字段），宿主在排版前写入本对象；渲染层（[SkParagraphFactory]、[SkiaRunMeasurer]、
 * [GlyphPainter]、[NoteTextLayout]）只读。
 *
 * 为什么不进样式级联：它不改任何 CSS 属性（字族、字重、字号都没变），而是决定同一张字形面
 * 栅格时 Skia 是否对 TrueType 出带微调的字形（`Font.isAutoHintingForced`）。只作用于含
 * `glyf` 表的 TrueType 面；CFF/OTF 字体不受影响。
 *
 * [generation]：值每次**真变**时 +1，供渲染层各处缓存作废（面部 Font 缓存、逐字样式缓存键、
 * 旁注参数身份）。重复写同一值不递增，避免无谓清缓存。
 *
 * 线程：宿主写、排版/渲染线程读，字段用 `@Volatile`；写走同步块保证值与代次一起生效。
 */
object SkiaRenderConfig {

    @Volatile
    private var force: Boolean = false

    @Volatile
    private var gen: Long = 0L

    /** 当前是否对 TrueType 面强制自动微调。 */
    val forceAutoHint: Boolean get() = force

    /** 配置代次：值每变一次 +1。 */
    val generation: Long get() = gen

    /** 宿主写入开关；值真变才推进 [generation]。 */
    fun setForceAutoHint(enabled: Boolean) {
        synchronized(this) {
            if (force == enabled) return
            force = enabled
            gen++
        }
    }
}
