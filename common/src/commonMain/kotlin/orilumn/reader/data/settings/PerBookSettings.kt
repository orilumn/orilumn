package orilumn.reader.data.settings

/**
 * 设置双层存储的共享实现（以平板逻辑为基准，双端共用）。
 *
 * 归属唯一来源是 [SettingsScope]（2026-10-29 定口）：
 * - **全局**（`settings/reader.json`）：亮度族、阅读主题、笔记族、续读/页码开关、
 *   字体列表隐藏过滤、持久化元数据 —— 与某本书无关的阅读环境与读者印记；
 * - **私有**（`settings/books/{bookId}.json`，稀疏覆盖）：字号/行距/字距/段距/页边距/
 *   字体族与字重/排版主题/翻页开关/首行缩进 —— 每本书默认原书样式。
 *
 * **私有项永不写全局**：本书改字号/行距/字体不传染给别的书，也不被别的书改掉。
 * 这条纪律就是本类存在的理由——两侧各自独立落盘，**没有任何交叉写入**。
 *
 * 读：[effectiveFor] = 全局记忆 + 默认模板 + 本书覆盖层（只叠私有项）。
 * 写：[persist] 两条独立写——全局项只写全局，私有项只写本书（空层即删文件）。
 *
 * **默认模板**（`settings/defaults.json`，稀疏 [BookSettings]）：私有项默认值的唯一来源。
 * 首次启动缺文件时由 [DefaultSettingsStore] 从随包模板（`resources/settings/defaults.json`）播种；
 * 本书某项为 `null`（没单独配）时取模板值。模板只由 [saveAsDefault] 写入，[persist] 绝不触碰它。
 *
 * 平台缝只有三处，本类一概不碰（壳负责）：①系统字体发现；②亮度系统接口；
 * ③键绑定。调用方保证 IO 线程（与两侧 Store 注释一致）。
 */
class PerBookSettings(
    private val globalStore: ReaderSettingsStore,
    private val bookStore: BookSettingsStore,
    private val templateStore: DefaultSettingsStore? = null,
) {
    /** 打开某书时的生效值（bookId 为 null 或负数 → 纯全局）。 */
    fun effectiveFor(bookId: Long?): ReaderSettings {
        val global = globalStore.load()
        if (bookId == null || bookId < 0) return global
        val overlay = bookStore.load(bookId)
        // 落盘后已定死的书是全量快照：直接叠到全局记忆，不再借模板。
        if (overlay.layoutFrozen == true) return global.applyOverlay(overlay)
        // 先把模板与本书合并成一层再叠加：applyOverlay 的 null 语义是「没配」，若连叠两次，
        // 本书层 null 会把模板层已生效的 nullable 项（段间距/首行缩进/字距）冲回没配。
        return global.applyOverlay(overlay.mergeOver(loadTemplate()))
    }

    /**
     * 提交 next（调用方先把 next 作为生效值刷新 UI）。返回写后的全局记忆。
     *
     * 两条独立写，互不影响：
     * 1. **全局侧**：只把 [SettingsScope.GLOBAL] 里的字段写回全局文件；一个私有项都不带
     *    （`withGlobalFrom` 只拷全局字段），所以改一本书的排版永远不会改到别的书；
     * 2. **本书侧**：只把本书的私有层写进 `books/{id}.json`（相对模板的稀疏差异 + 归一），
     *    全局项一个都不带；层为空即删文件（`BookSettingsStore.save`）。
     *
     * 两侧都先比对再写：内容没变就不落盘（拖动滑条回到原值、开关点两下等）。
     */
    fun persist(bookId: Long?, next: ReaderSettings): ReaderSettings {
        val g0 = globalStore.load()
        val g1 = g0.withGlobalFrom(next)
        if (g1 != g0) globalStore.save(g1)

        if (bookId != null && bookId >= 0) {
            val o0 = bookStore.load(bookId)
            val o1 = if (o0.layoutFrozen == true) {
                // 已定死：后续编辑仍写全量私有快照，不按新模板重新稀疏化。
                BookSettings.fromReaderSettings(next, frozen = true)
            } else {
                BookSettings.fromReaderSettings(next, baseline = g0.applyOverlay(loadTemplate()))
            }
            if (o1 != o0) bookStore.save(bookId, o1)
        }
        return g1
    }

    /**
     * 磁盘表分页完成后，把 [next] 的**全量私有排版项**定死进本书文件。
     * 已定死则不重复写，避免后台旧表回调覆盖读者刚改过的设置。
     */
    fun freezeLayout(bookId: Long?, next: ReaderSettings) {
        if (bookId == null || bookId < 0) return
        if (bookStore.load(bookId).layoutFrozen == true) return
        bookStore.save(bookId, BookSettings.fromReaderSettings(next, frozen = true))
    }

    /**
     * 把当前生效值 [next] 的**私有项**写成默认模板（`settings/defaults.json`）。
     *
     * 只取私有项（全局项一个都不取）；模板值相对 [ReaderSettings.DEFAULT] 稀疏归一，
     * 与预设相同即不落键。**不改动本书文件、不改动全局文件**：本书的显式覆盖层原样保留，
     * 之后未单独配置的书（包括新书）按模板生效。
     *
     * 返回写后的模板层（空层即删除文件）。
     */
    fun saveAsDefault(next: ReaderSettings): BookSettings {
        val template = BookSettings.fromReaderSettings(next)
        templateStore?.save(template)
        return template
    }

    /** 当前默认模板层（无模板 → [BookSettings.EMPTY]）。 */
    fun loadTemplate(): BookSettings = templateStore?.load() ?: BookSettings.EMPTY
}
