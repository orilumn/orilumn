package orilumn.reader.engine.epub

import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.epub.CalibreCollectionRecord
import orilumn.reader.data.epub.EpubParser
import orilumn.reader.data.epub.EpubResourceReader
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.epub.buildCalibreCollection
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.ChapterStructureCache
import orilumn.reader.engine.ImportStructures
import orilumn.reader.engine.chapterTextProjection
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.io.Logger

/**
 * 导出 Calibre 离线集合文件（可行性分析 §2.5、§5 P4-5）：把该书全部笔记换算成
 * `calibredb annotations import` 能吃的 JSON 集合字节（用户手工导入 Calibre，不碰网络）。
 *
 * 坐标口径与 [BookEpubExporter] 的关键差别：**落库偏移永远是原书空间**（宿主保存前经
 * `originalOffset` 换算），所以集合导出**不做修订换算、不对修订章 fail-closed**——
 * CFI 从新解析的原章文件生成，与阅读面修订无关。产物也不重打包：只出字节，落盘由调用方决定。
 *
 * 每条笔记的记录（§2.5 契约）：
 * - CFI 定位得出 → 记录带 `start_cfi`/`end_cfi`，`highlighted_text` = 原文空间选区文本
 *   （[CalibreCfiGenerator] 与读回校验同尺，读回摘录校验必过）；
 * - 定位不出（守卫不过 / 占位槽 / 漂移 / 越界）→ 记录照写但省略 CFI，`highlighted_text`
 *   退投影摘录切片（读回侧摘录兜底唯一精确命中仍可定位；Calibre 校验允许无 CFI 记录）；
 * - 定位不出且摘录切片为空 → 整条放弃（没有位置也没有内容证据，宁可不写也不错写）；
 * - 无 uuid → 整条放弃（防御；回填后恒非空，理论上不存在）。
 *
 * 章级放弃（整章笔记丢弃 + 日志）：章不在目录里 / 章读不出 / 解析失败。
 * 守卫不过（`cfiDivergence` / `bodyStep != 4`）只是**章级不生成 CFI**，笔记退摘录照写。
 *
 * 墓碑不写（Calibre 导入见 `removed:true` 整份拒绝；删除传播走自有附件与 P5 服务器
 * ——[exportRecords] 供服务器推送共用本章循环，墓碑由同步编排侧另配）。
 * 笔记为空返回 null（调用方提示「没有可导出的笔记」）。
 *
 * 属于排版层（上）+ 数据层的衔接处：章解析、轻排版与 CFI 生成走排版层，
 * 集合序列化走数据层；读包只读，原始书库文件不会被写。
 */
object CalibreCollectionExporter {

    /**
     * @param sourcePath 书库里的原始 EPUB（只读）
     * @param bookId 本地书号（写进每条记录的 `book_id`；Calibre 导入只拿它做单本书校验）
     * @param annotations 该书全部笔记（原书空间锚点；空 → null）
     * @return 集合文件字节；笔记为空或包读不出回 null（调用方提示失败）
     */
    fun exportCollection(
        sourcePath: String,
        bookId: Long,
        annotations: List<Annotation>,
    ): ByteArray? {
        if (annotations.isEmpty()) return null
        return runCatching {
            ZipEpubResourceReader(sourcePath).use { reader ->
                val book = EpubParser().parse(reader)
                val records = buildRecords(reader, book, annotations)
                buildCalibreCollection(records, bookId)
            }
        }.getOrElse {
            Logger.w(LOG_TAG, "collection export failed book=$bookId ${it::class.simpleName}: ${it.message}")
            null
        }
    }

    /**
     * 服务器推送用（可行性分析 §5 P5-2）：与集合导出**同一把尺**的全量记录列表
     * （章循环、守卫、CFI 生成、摘录兜底、跳过规则全同），墓碑与请求体由同步编排侧
     * （[orilumn.reader.data.annotation.pushCalibreAnnotations]）组装。
     * 笔记为空回空列表（调用方据墓碑有无决定推不推）；包读不出回 null。
     */
    fun exportRecords(
        sourcePath: String,
        annotations: List<Annotation>,
    ): List<CalibreCollectionRecord>? = runCatching {
        ZipEpubResourceReader(sourcePath).use { reader ->
            val book = EpubParser().parse(reader)
            buildRecords(reader, book, annotations)
        }
    }.getOrElse {
        Logger.w(LOG_TAG, "record export failed ${it::class.simpleName}: ${it.message}")
        null
    }

    /** 章循环（两条出口共用）：按章分组 → 解析/轻排版 → 守卫 → 逐条 CFI/摘录 → 记录列表。 */
    private fun buildRecords(
        reader: EpubResourceReader,
        book: orilumn.reader.data.epub.EpubBook,
        annotations: List<Annotation>,
    ): List<CalibreCollectionRecord> {
        val byChapter = annotations.groupBy { it.chapter }
        val converter = HtmlTreeConverter(preserveSource = true)
        val records = ArrayList<CalibreCollectionRecord>()
        var skipped = 0
        for (chapter in byChapter.keys.sorted()) {
            val chapterAnnos = byChapter[chapter].orEmpty()
            val href = book.spine.getOrNull(chapter)?.href
            if (href == null) {
                skipped += dropChapter(LOG_CHAPTER_MISSING, chapter, chapterAnnos.size)
                continue
            }
            val xhtml = reader.readText(href)
            if (xhtml == null) {
                skipped += dropChapter(LOG_CHAPTER_UNREADABLE, chapter, chapterAnnos.size)
                continue
            }
            val parsed = converter.convertWithStyles(xhtml)
            if (parsed == null) {
                skipped += dropChapter(LOG_CHAPTER_UNREADABLE, chapter, chapterAnnos.size)
                continue
            }
            val bundle = ImportStructures.collectChapterCssTexts(
                reader,
                href,
                parsed,
                ImportStructures.IMPORT_VIEWPORT,
            )
            val light = BoxChapterLayouter().prepareLight(
                parsed.tree,
                bundle,
                ImportStructures.IMPORT_PROFILE,
                CONTENT_W,
                ChapterStructureCache(),
                CONTENT_H,
            )
            val projection = light.chapterTextProjection().text
            // 守卫两关都过才生成 CFI；不过只是本章退摘录（笔记照写、无位置）。
            val canCfi = !parsed.cfiDivergence && parsed.bodyStep == 4
            if (!canCfi) {
                Logger.w(
                    LOG_TAG,
                    "cfi guard off ch=$chapter (divergence=${parsed.cfiDivergence} bodyStep=${parsed.bodyStep}): " +
                        "records without position",
                )
            }
            val gen = if (canCfi) CalibreCfiGenerator(light) else null
            for (a in chapterAnnos.sortedWith(compareBy({ it.charStart }, { it.charEnd }, { it.uuid.orEmpty() }))) {
                val uuid = a.uuid
                if (uuid == null) {
                    // 防御：uuid 回填后恒非空；真没有身份就没法对账，弃那条。
                    skipped++
                    Logger.w(LOG_TAG, "record skipped (no uuid) ch=$chapter [$a.charStart,${a.charEnd})")
                    continue
                }
                val g = gen?.generate(a.charStart, a.charEnd)
                val text = g?.highlightedText
                    ?: projection.sliceClamped(a.charStart, a.charEnd)
                if (g == null && text.isBlank()) {
                    // 没有位置也没有内容证据：宁可不写也不错写。
                    skipped++
                    Logger.w(LOG_TAG, "record skipped (no cfi, blank excerpt) uuid=$uuid ch=$chapter")
                    continue
                }
                records += CalibreCollectionRecord(
                    uuid = uuid,
                    chapter = chapter,
                    startCfi = g?.startCfi,
                    endCfi = g?.endCfi,
                    highlightedText = text,
                    note = a.note,
                    kind = a.kind,
                    color = a.color,
                    lineStyle = a.lineStyle,
                    updatedAt = a.updatedAt,
                )
            }
        }
        if (skipped > 0) {
            Logger.w(LOG_TAG, "collection records skipped: $skipped")
        }
        return records
    }

    private const val CONTENT_W = 1600
    private const val CONTENT_H = 2400
    private const val LOG_TAG = "Orilumn.Calibre"
    private const val LOG_CHAPTER_MISSING = "章不在目录里"
    private const val LOG_CHAPTER_UNREADABLE = "章读不出/解析失败"

    private fun dropChapter(reason: String, chapter: Int, count: Int): Int {
        if (count > 0) Logger.w(LOG_TAG, "collection records dropped ch=$chapter ($reason): $count")
        return count
    }

    /** 越界安全的投影切片（定位不出时的摘录兜底；偏移来自库里，可能越界）。 */
    private fun String.sliceClamped(from: Int, to: Int): String {
        val f = from.coerceIn(0, length)
        val t = to.coerceIn(f, length)
        return substring(f, t)
    }
}