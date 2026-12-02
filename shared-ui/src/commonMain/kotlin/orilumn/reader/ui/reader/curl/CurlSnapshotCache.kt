package orilumn.reader.ui.reader.curl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 翻页动画整页快照的复用缓存（页面大到一页快照超过额度、必须降采样时用，见 [bakeScaleFor]）。
 *
 * ## 为什么需要它
 *
 * 一次翻页要两张快照：**正面**（被翻的那张，当前页）与**露出页**（折页另一侧，目标页）。
 * 一页只烤一次约 300ms（5K 全屏，页栅格 + 覆盖层合成一张整页图），而**下一次翻页的正面
 * 恰好是上一次翻页的露出页**（顺序阅读时），回翻时两张都在缓存里。所以按页身份留下
 * 最近几张，连续翻页每次只需新烤一张，回翻则一张都不用烤。
 *
 * 1.0（不缩）的快照不走这条缓存：那种图一页几十 MB，编码都比重新烤一张慢，只在本次翻页里
 * 留一张（见 [CurlPageBake]）。5K 全屏缩到约 0.904（一页约 46MiB），走缓存；更小的页本来
 * 就在额度内，取 1.0，不编码。
 *
 * ## 为什么按「页身份」而不是按住位图实例
 *
 * 框住页栅格会把 [orilumn.reader.ui.reader.PageRasterStore] 淘汰掉的整页位图（5K 一页约
 * 48MB）一起钉在内存里，7 页就是 300MB 白占。页身份（`PageContent.rasterKey.id`）相同的
 * 页，内容就相同；池里淘汰后重栅格出的新位图照样能命中同一张快照。
 *
 * ## 为什么存 JPEG 字节、不存位图
 *
 * 一张 5K 的全页快照约 46MiB（RGBA，约 0.904）。4 张位图常驻就是 184MiB 级，早把纹理预算挤爆；
 * 压成 JPEG 后一张 1～2MB，**动画期间真正驻留的只有当前这一对解码图**（见 [CurlPageBake]：
 * 解出来的纹理只在本页本次翻页期间活着，[CurlPageBake.clear] 一并丢掉）。
 * 代价是解码落在翻页起手那两帧里（比重新烤一张快）；
 * 顺序翻页时这次解码也被下面的热槽省掉了。
 * Android 不压（见 [packCurlSnapshot]），缓存条目退回位图，平板行为不变。
 *
 * 为了把解码也省掉，缓存另留**最近用过的那一张**（[hotKey] / [hotSheet]）：
 * 一次翻页最后取的是露出页，而下一次翻页的正面恰好就是它 —— 顺序阅读时一张都不用解码。
 * 常驻因此是「4 份字节 + 1 张解码图」，仍远小于 4 张位图。
 *
 * ## 压缩不在翻页路径上
 *
 * 降采样快照实测：一张 JPEG 编码 100ms 级，和烤图本身同量级。同步压在 `put` 里
 * 会把每次翻页的起手死等从约 300ms 拉到约 400ms，所以给了 [scope] 时把编码丢到后台线程，
 * 翻页只看烤图；编码完成前这一页仍由 [hotSheet] 顶着（下一次翻页也用它）。
 *
 * ## 容量
 *
 * 4 张（一张 JPEG 约 1MB，合计约 4MB）：够装「上一页、当前页、下一页、再上一页」，
 * 与页位图池的 7 页定额同一量级；再多也命中不到。
 *
 * 键里已含页尺寸 / 排版版本 / 主题色 / 采样倍率（见 `CurlPageBake.cacheKey`），
 * 所以旋转、调参、换主题都是自然失效，不需要外部清表。
 *
 * @param scope 压缩用的协程作用域（桌面传阅读面的 `rememberCoroutineScope`）。
 *   null = 同步压缩（jvmTest 与没有协程环境的调用方）。
 */
internal class CurlSnapshotCache(
    private val capacity: Int = 4,
    private val scope: CoroutineScope? = null,
) {

    /**
     * 一张快照：优先存压缩字节（桌面 JPEG），平台不压缩时存位图本身（Android）。
     *
     * [uvScale] 跟字节一起留：解码出来的图必须知道自己只有降采样的像素，否则会被当成
     * 原尺寸整页图铺满（见 [CurlSnapshotCodec]）。
     */
    private class Entry(
        val key: String,
        val jpeg: ByteArray?,
        val sheet: CurlMeshTexture?,
        val uvScale: Float,
    )

    /** 命中次数（诊断：翻完一行日志里能看出省了几次烤图）。 */
    internal var hits: Int = 0
        private set

    /** 未命中次数。 */
    internal var misses: Int = 0
        private set

    /** 最近使用的在前（LRU）。 */
    private val entries = ArrayList<Entry>(capacity + 1)

    /**
     * 最近一次取到的那一张（**已解码**，不进字节表）。
     *
     * 一次翻页最后取的是露出页，下一次翻页的正面就是它；顺序阅读时这条捷径让每次翻页
     * 少一次解码。它只是**一条**，与 4 张位图常驻相差一个数量级。
     */
    private var hotKey: String? = null
    private var hotSheet: CurlMeshTexture? = null

    fun get(key: String): CurlMeshTexture? {
        if (key == hotKey) {
            hotSheet?.let {
                hits++
                touch(key)
                return it
            }
        }
        val i = entries.indexOfFirst { it.key == key }
        if (i < 0) {
            misses++
            return null
        }
        val entry = entries[i]
        val sheet = entry.sheet ?: entry.jpeg?.let { unpackCurlSnapshot(it, entry.uvScale) }
        if (sheet == null) {
            // 解不开就当作没命中：留着这一条只会让下次再失败一次。
            entries.removeAt(i)
            misses++
            return null
        }
        hits++
        if (i > 0) entries.add(0, entries.removeAt(i))
        hotKey = key
        hotSheet = sheet
        return sheet
    }

    fun put(key: String, sheet: CurlMeshTexture) {
        // 这一页立刻可复用（下一次翻页的正面就是它）：压缩完成前后都从热槽走。
        hotKey = key
        hotSheet = sheet
        val uvScale = sheet.uvScale
        val worker = scope
        if (worker == null) {
            store(key, packCurlSnapshot(sheet), uvScale, sheet)
        } else {
            // 编码放后台：5K 一张 57～103ms，压在绘制帧里就是一次明显的起手卡顿。
            worker.launch {
                val jpeg = withContext(Dispatchers.Default) { packCurlSnapshot(sheet) }
                store(key, jpeg, uvScale, sheet)
            }
        }
    }

    /**
     * 落表。压缩失败（jpeg == null）时存位图，语义退回「缓存持有它」。
     *
     * 只在 [put] 所在线程（阅读面的主线程）调用；[hotKey] 不在这里改：压缩期间
     * 可能已经翻到别的页了，热槽不能指回旧的。
     */
    private fun store(key: String, jpeg: ByteArray?, uvScale: Float, sheet: CurlMeshTexture) {
        entries.removeAll { it.key == key }
        entries.add(0, Entry(key, jpeg, if (jpeg == null) sheet else null, uvScale))
        while (entries.size > capacity) entries.removeAt(entries.lastIndex)
    }

    /** 把 [key] 挪到最近使用的一头（命中路径用，[hotKey] 捷径也要跟上 LRU）。 */
    private fun touch(key: String) {
        val i = entries.indexOfFirst { it.key == key }
        if (i > 0) entries.add(0, entries.removeAt(i))
    }

    /** 当前缓存张数（诊断用）。 */
    internal val size: Int get() = entries.size
}
