package orilumn.reader.engine.skia

/**
 * 进程级渲染配置（渲染层·基础设施）：只描述「字形怎么栅格」，不是样式声明。
 *
 * 两个像素级开关：文字覆盖率 LUT（`ReaderSettings.textCoverageLut`）与仅对宋体类字体生效的
 * 横画增强（`ReaderSettings.songtiHorizontalEmbolden` 及幅度 `songtiHorizontalEmboldenStrength`，
 * 实验）。二者都源自用户层设置（全局、非版式字段），宿主在排版前写入本对象；渲染层
 * （[TextCoverageLut]、[GlyphPainter]、[LineWindowDrawer]、[NoteTextLayout]）只读。
 *
 * 为什么不进样式级联：它不改任何 CSS 属性（字族、字重、字号都没变），也不改字体度量/advance，
 * 而是决定同一张字形面栅格后，合成时是否对不透明墨色的抗锯齿覆盖率做查表增强
 * （`TextCoverageLut`）。因此只改像素：断行、分页完全不变。
 *
 * [generation]：值每次**真变**时 +1，供渲染层各处缓存作废（逐字样式缓存键、旁注参数身份、
 * 页栅格键与覆盖层内容）。重复写同一值不递增，避免无谓清缓存。
 *
 * 线程：宿主写、排版/渲染线程读，字段用 `@Volatile`；写走同步块保证值与代次一起生效。
 */
object SkiaRenderConfig {

    @Volatile
    private var coverageLut: Boolean = true

    @Volatile
    private var songtiHorizontalEmbolden: Boolean = false

    @Volatile
    private var songtiStrength: Float = 1f

    @Volatile
    private var gen: Long = 0L

    /** 当前是否开启文字覆盖率 LUT。 */
    val textCoverageLut: Boolean get() = coverageLut

    /** 当前是否开启宋体横画增强（实验，默认关）。 */
    val songtiHorizontalEmboldenEnabled: Boolean get() = songtiHorizontalEmbolden

    /** 当前宋体横画增强幅度倍率（默认 1.0 = 基准幅度）。 */
    val songtiHorizontalEmboldenStrength: Float get() = songtiStrength

    /** 配置代次：值每变一次 +1。 */
    val generation: Long get() = gen

    /** 宿主写入开关；值真变才推进 [generation]。 */
    fun setTextCoverageLut(enabled: Boolean) {
        synchronized(this) {
            if (coverageLut == enabled) return
            coverageLut = enabled
            gen++
        }
    }

    /** 宿主写入宋体横画增强开关；值真变才推进 [generation]。 */
    fun setSongtiHorizontalEmbolden(enabled: Boolean) {
        synchronized(this) {
            if (songtiHorizontalEmbolden == enabled) return
            songtiHorizontalEmbolden = enabled
            gen++
        }
    }

    /** 宿主写入宋体横画增强幅度倍率；值真变才推进 [generation]。非有限值按 0 处理。 */
    fun setSongtiHorizontalEmboldenStrength(strength: Float) {
        val v = if (strength.isFinite()) strength.coerceAtLeast(0f) else 0f
        synchronized(this) {
            if (songtiStrength == v) return
            songtiStrength = v
            gen++
        }
    }
}
