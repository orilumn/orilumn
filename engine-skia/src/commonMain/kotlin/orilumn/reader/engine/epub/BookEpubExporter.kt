package orilumn.reader.engine.epub

import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.DeletedAnnotation
import orilumn.reader.data.epub.ANNOTATION_ATTACHMENT_ENTRY
import orilumn.reader.data.epub.ANNOTATION_CONTEXT_LENGTH
import orilumn.reader.data.epub.AttachmentAnnotation
import orilumn.reader.data.epub.AttachmentBookInfo
import orilumn.reader.data.epub.AttachmentTombstone
import orilumn.reader.data.epub.EpubParser
import orilumn.reader.data.epub.EpubZipWriter
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.epub.buildAnnotationAttachment
import orilumn.reader.data.epub.contentFingerprint
import orilumn.reader.data.epub.fileFingerprint
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.ChapterStructureCache
import orilumn.reader.engine.ImportStructures
import orilumn.reader.engine.LightPrepare
import orilumn.reader.engine.chapterTextProjection
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.html.MarkupXhtmlWriter
import orilumn.reader.engine.revision.ChapterRevisionMap
import orilumn.reader.io.Logger

/**
 * 导出书籍副本：把读者已保存的正文修订重放进章节副本，并把全部笔记写进书内附件，再重打包成临时 EPUB。
 *
 * 两条独立开关（书架设置，互不依赖）：
 * - [revisions] 非空 → 重放修订，只替换有修订的章 XHTML 的 `<body>` 内容；
 * - [annotations] / [removed] 非空 → 写自有正典附件 `META-INF/orilumn-annotations.json`
 *   （可行性分析 §3.4；不进 OPF manifest，不写 Calibre 兼容附件）。带批注文字的笔记
 *   另按 §3.5 文法插弹注标记（noteref 引用锚点 + 章末 aside 注释容器），跟随同一开关；
 *   章里已有标记（再导出已导出书）→ 幂等守卫跳过该章插标记，附件照写。
 *
 * 坐标口径（§3.3 硬约束）：附件里的 `charStart / charEnd` 是**导出产物自身文本坐标**——
 * 未重放的章 = 原书偏移；重放的章 = 经 [ChapterRevisionMap.toRenderedRange] 确定性换算的渲染空间偏移；
 * 插了弹注标记的章 = 再按标记投影长度前缀和重映射到插完标记的文本（§3.5）；
 * 不走 quote 搜索；审阅空间绝不出现在产物里。批注整体落在被删区间（换算退化为空）→ 跳过并计数。
 * 章指纹同口径：插标记的章按插完标记、未含章末 aside 的投影算（读回侧隐藏自家 aside 后精确一致）。
 *
 * 只替换有修订或插了标记的章；有标记的章 `<head>` 末尾追加一段生成样式（书本层装饰，
 * §3.5），原有样式表与包内其余资源一个字节不动；
 * 原始书库文件不会被打开写，调用方给一个临时输出路径即可。
 * 两者皆空时返回 false，调用方应退回原书路径。
 *
 * 属于排版层（上）+ 数据层的衔接处：章结构重建、修订重放与文本投影走排版层，
 * 读包 / 重打包 / 附件序列化走数据层。
 */
object BookEpubExporter {

    /**
     * @param sourcePath 书库里的原始 EPUB（只读）
     * @param outputPath 导出副本的落盘路径
     * @param revisions 该书全部正文修订（空 = 不重放）
     * @param annotations 该书全部笔记（空 = 不写笔记条目；原书空间锚点）
     * @param removed 该书全部已删笔记墓碑（uuid + 删除时间）
     * @return 是否真的写出了副本；false 时调用方应退回原书路径
     */
    fun export(
        sourcePath: String,
        outputPath: String,
        revisions: List<TextRevision> = emptyList(),
        annotations: List<Annotation> = emptyList(),
        removed: List<DeletedAnnotation> = emptyList(),
    ): Boolean {
        val wantRevisions = revisions.isNotEmpty()
        val wantAttachment = annotations.isNotEmpty() || removed.isNotEmpty()
        if (!wantRevisions && !wantAttachment) return false
        return runCatching {
            ZipEpubResourceReader(sourcePath).use { reader ->
                val book = EpubParser().parse(reader)
                val byChapter = revisions.groupBy { it.chapter }
                val annosByChapter = annotations.groupBy { it.chapter }
                val replacements = HashMap<String, ByteArray>()
                val converter = HtmlTreeConverter(preserveSource = true)
                val attachmentAnnotations = ArrayList<AttachmentAnnotation>()
                var skipped = 0
                val fileFp = if (wantAttachment) fileFingerprint(sourcePath) else ""
                for (chapter in (byChapter.keys + annosByChapter.keys).sorted()) {
                    val chapterAnnos = annosByChapter[chapter].orEmpty()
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
                    val chapterRevs = byChapter[chapter].orEmpty()
                    val structure = ChapterStructureCache()
                    val layouter = BoxChapterLayouter()
                    val light = layouter.prepareLight(
                        parsed.tree,
                        bundle,
                        ImportStructures.IMPORT_PROFILE,
                        CONTENT_W,
                        structure,
                        CONTENT_H,
                    )
                    // 重放修订：只在本章有修订时做；失败跳过本章重放（产物未变，笔记退回原书空间）。
                    var replayed: MarkupElement? = null
                    if (chapterRevs.isNotEmpty()) {
                        replayed = runCatching {
                            RevisedChapterReplay.apply(
                                tree = parsed.tree,
                                revisions = chapterRevs,
                                layouter = layouter,
                                cssBundle = bundle,
                                profile = ImportStructures.IMPORT_PROFILE,
                                contentW = CONTENT_W,
                                contentH = CONTENT_H,
                                structure = structure,
                            )
                        }.getOrElse {
                            Logger.w(
                                LOG_TAG,
                                "replay skipped ch=$chapter ${it::class.simpleName}: ${it.message}",
                            )
                            null
                        }
                        if (replayed != null) {
                            val inner = MarkupXhtmlWriter.writeChildren(replayed)
                            val out = replaceBody(xhtml, inner)
                            if (out != null) {
                                replacements[reader.normalizePath(href)] =
                                    normalizeEncoding(out).encodeToByteArray()
                            } else {
                                // body 边界找不到（片段式 / 自闭合 / 畸形章）：重放写不进产物，
                                // 本章整体退回原书空间（笔记偏移恒等、指纹按原投影）——
                                // 绝不能「产物是原文、坐标是重放空间」（审查 §7.1-1）。
                                Logger.w(LOG_TAG, "replay dropped ch=$chapter: body bounds not found in xhtml")
                                replayed = null
                            }
                        }
                    }
                    if (chapterAnnos.isEmpty()) continue
                    // 产物已重放但换算材料不齐：宁可不定位也不错位，本章笔记整体跳过。
                    val revMap = if (replayed != null) {
                        runCatching { ChapterRevisionMap(chapterRevs) }.getOrElse {
                            Logger.w(LOG_TAG, "revision map failed ch=$chapter ${it::class.simpleName}: ${it.message}")
                            null
                        }
                    } else null
                    // 产物空间基准树与其轻排版（与阅读面同一把尺）：重放后 = 重放树，否则 = 原树。
                    var productTree = parsed.tree
                    var productLight = light
                    var productText: String? = null
                    if (replayed != null) {
                        // 产物空间投影：对重放后的树重新轻排版（与阅读面同一把尺）。
                        val replayedLight = runCatching {
                            val structure2 = ChapterStructureCache()
                            val layouter2 = BoxChapterLayouter()
                            layouter2.prepareLight(
                                replayed,
                                bundle,
                                ImportStructures.IMPORT_PROFILE,
                                CONTENT_W,
                                structure2,
                                CONTENT_H,
                            )
                        }.getOrNull()
                        productText = replayedLight
                            ?.let { runCatching { it.chapterTextProjection().text }.getOrNull() }
                        if (replayedLight != null && productText != null) {
                            productTree = replayed
                            productLight = replayedLight
                        }
                    }
                    if (replayed != null && (revMap == null || productText == null)) {
                        skipped += dropChapter(LOG_CONVERSION_UNAVAILABLE, chapter, chapterAnnos.size)
                        continue
                    }
                    val originalText = light.chapterTextProjection().text
                    // 产物空间区间（重放换算或恒等）；标记路径与附件共用同一份。
                    val placed = chapterAnnos.map { a ->
                        a to (revMap?.toRenderedRange(a.charStart, a.charEnd)
                            ?: (a.charStart until a.charEnd))
                    }
                    // 弹注标记路径（§3.5）：带批注文字的笔记插 noteref 标记 + 章末 aside。
                    // 幂等守卫：章里已有标记（再导出已导出书）→ 不动章，附件照写。
                    // 任一环节失败一律退回「无标记」（产物不变、偏移留在产物空间），绝不半套。
                    var markers: NoteMarkers? = null
                    var markerBody: String? = null
                    if (!xhtml.contains(NoteMarkup.REF_CLASS)) {
                        markers = runCatching {
                            buildNoteMarkers(productTree, productLight, bundle, placed)
                        }.getOrNull()
                        // body 换不进去 → 整个标记路径放弃（否则偏移在标记空间、文件还在产物空间）。
                        if (markers != null) {
                            markerBody = replaceBody(xhtml, markers.body)
                            if (markerBody == null) markers = null
                        }
                    }
                    val fp = contentFingerprint(markers?.text ?: productText ?: originalText)
                    for ((a, range) in placed) {
                        if (range.isEmpty()) {
                            // 整体落在被删且无替换文字的区间：产物里没有可挂的原文（§3.3）。
                            skipped++
                            continue
                        }
                        val quote = (a.quote?.takeIf { it.isNotBlank() }
                            ?: originalText.sliceClamped(a.charStart, a.charEnd).take(200))
                            .ifBlank { null }
                        // 插标记改变章文本：附件偏移一律按插完标记后的文本坐标落盘（§3.3）。
                        val placedRange = markers?.let { remappedRange(range.first, range.last + 1, it.shifts) }
                            ?: (range.first until range.last + 1)
                        attachmentAnnotations += AttachmentAnnotation(
                            uuid = a.uuid,
                            chapter = chapter,
                            chapterHref = href,
                            charStart = placedRange.first,
                            charEnd = placedRange.last + 1,
                            chapterFingerprint = fp,
                            fileFingerprint = fileFp,
                            kind = a.kind.wire,
                            color = a.color?.let(::argbHex),
                            lineStyle = a.lineStyle.wire,
                            quote = quote,
                            prefix = originalText
                                .sliceClamped(a.charStart - ANNOTATION_CONTEXT_LENGTH, a.charStart)
                                .ifBlank { null },
                            suffix = originalText
                                .sliceClamped(a.charEnd, a.charEnd + ANNOTATION_CONTEXT_LENGTH)
                                .ifBlank { null },
                            note = a.note,
                            createdAt = a.createdAt,
                            updatedAt = a.updatedAt,
                        )
                    }
                    // 标记路径落地：body 换入 + `<head>` 末尾追加生成样式（书本层装饰，§3.5）。
                    if (markers != null && markerBody != null) {
                        replacements[reader.normalizePath(href)] =
                            normalizeEncoding(injectHeadStyle(markerBody)).encodeToByteArray()
                    }
                }
                val additions = if (wantAttachment) {
                    mapOf(
                        ANNOTATION_ATTACHMENT_ENTRY to buildAnnotationAttachment(
                            AttachmentBookInfo(book.uid, book.title, book.author, book.spine.size),
                            attachmentAnnotations,
                            removed.map { AttachmentTombstone(it.uuid, it.deletedAt) },
                        ),
                    )
                } else {
                    emptyMap()
                }
                if (replacements.isEmpty() && additions.isEmpty()) return@use false
                if (skipped > 0) {
                    Logger.w(LOG_TAG, "annotations skipped (deleted region / chapter unavailable): $skipped")
                }
                EpubZipWriter.write(
                    reader,
                    outputPath,
                    replacement = { normalized, _ -> replacements[normalized] },
                    additions = additions,
                )
                true
            }
        }.getOrElse {
            Logger.w(LOG_TAG, "export failed ${it::class.simpleName}: ${it.message}")
            false
        }
    }

    private const val CONTENT_W = 1600
    private const val CONTENT_H = 2400
    private const val LOG_TAG = "Orilumn.Export"
    private const val LOG_CHAPTER_MISSING = "章不在目录里"
    private const val LOG_CHAPTER_UNREADABLE = "章读不出/解析失败"
    private const val LOG_CONVERSION_UNAVAILABLE = "修订换算不可用"

    private fun dropChapter(reason: String, chapter: Int, count: Int): Int {
        if (count > 0) Logger.w(LOG_TAG, "annotations skipped ch=$chapter ($reason): $count")
        return count
    }

    /** 标记路径产物：序列化好的 `<body>` 内容（含章末 aside）+ 插标记后的投影（不含 aside）+ 标记位移表。 */
    private class NoteMarkers(
        val body: String,
        val text: String,
        /** (插入偏移 e_j, 投影长度 m_j)：每条标记的投影文字恰落在偏移 e_j 处。 */
        val shifts: List<Pair<Int, Int>>,
    )

    /**
     * 本章标记路径（§3.5）：带批注文字的笔记在区间终点插 noteref 标记 + 章末 aside。
     * 纯高亮不插标记（本轮不做 span 标色）；定位不出的 fail-closed 跳过该条（附件照写）；
     * 编号按章内文档序 1..n。无可插标记返回 null；异常由调用方接住退回「无标记」。
     */
    private fun buildNoteMarkers(
        tree: MarkupElement,
        light: LightPrepare,
        bundle: CssBundle,
        placed: List<Pair<Annotation, IntRange>>,
    ): NoteMarkers? {
        val candidates = placed
            .filter { (a, r) -> r.first <= r.last && !a.note.isNullOrBlank() && a.uuid != null }
            .sortedWith(compareBy({ it.second.first }, { it.second.last }, { it.first.uuid.orEmpty() }))
        if (candidates.isEmpty()) return null
        val map = ChapterAnchorMap(light)
        val insertions = ArrayList<MarkerInsertion>()
        val shifts = ArrayList<Pair<Int, Int>>()
        val asides = ArrayList<MarkupElement>()
        var n = 0
        for ((a, r) in candidates) {
            val end = r.last + 1
            val point = map.insertionAt(end)
            if (point == null) {
                // fail-closed：定位不出（合成 run / 生成内容 / 漂移）→ 跳过该条标记。
                Logger.w(LOG_TAG, "note marker skipped (unresolvable) uuid=${a.uuid} offset=$end")
                continue
            }
            n += 1
            val label = "[$n]"
            insertions += MarkerInsertion(point, NoteMarkup.refNode(a.uuid!!, label))
            shifts += end to label.length
            asides += NoteMarkup.asideNode(a.uuid!!, a.quote?.takeIf { it.isNotBlank() }, a.note!!)
        }
        if (insertions.isEmpty()) return null
        val markedTree = MarkupInsertions.apply(tree, insertions) ?: return null
        // 插标记后的树重新轻排版：标记投影文字恰落在其插入偏移处，新投影即指纹与偏移的尺。
        // aside 在投影之后才追加——章指纹不含章末注释文字（读回侧隐藏自家 aside 后精确一致）。
        val markedText = BoxChapterLayouter().prepareLight(
            markedTree,
            bundle,
            ImportStructures.IMPORT_PROFILE,
            CONTENT_W,
            ChapterStructureCache(),
            CONTENT_H,
        ).chapterTextProjection().text
        val body = MarkupXhtmlWriter.writeChildren(NoteMarkup.withAsides(markedTree, asides))
        return NoteMarkers(body, markedText, shifts)
    }

    /**
     * 插标记后的批注区间重映射：标记按投影长度 m 落在偏移 e 处（§3.5），
     * 新区间 = [s + Σ{m: e ≤ s}, e' + Σ{m: e < e'})——恰在终点起的标记不计入右界
     * （它在批注末字之后），恰在起点起的计入左界（它在批注首字之前）。
     */
    private fun remappedRange(start: Int, end: Int, shifts: List<Pair<Int, Int>>): IntRange {
        var addStart = 0
        var addEnd = 0
        for ((e, m) in shifts) {
            if (e <= start) addStart += m
            if (e < end) addEnd += m
        }
        return start + addStart until end + addEnd
    }

    /** ARGB 快照 → `#aarrggbb` 十六进制（32 位无符号，负数补码按位取）。 */
    private fun argbHex(argb: Int): String =
        "#" + (argb.toLong() and 0xFFFF_FFFFL).toString(16).padStart(8, '0')

    /** 越界安全的章文本切片（摘录/上下文用；偏移来自库里，可能越界）。 */
    private fun String.sliceClamped(from: Int, to: Int): String {
        val f = from.coerceIn(0, length)
        val t = to.coerceIn(f, length)
        return substring(f, t)
    }

    private val BODY_OPEN = Regex("<body(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
    private val BODY_CLOSE = Regex("</body\\s*>", RegexOption.IGNORE_CASE)
    private val HEAD_CLOSE = Regex("</head\\s*>", RegexOption.IGNORE_CASE)
    private val XML_DECL = Regex("<\\?xml[^>]*\\?>", RegexOption.IGNORE_CASE)
    private val ENCODING = Regex("(encoding\\s*=\\s*)([\"'])[^\"']*\\2", RegexOption.IGNORE_CASE)

    /** 原样保留 body 标签与 head；只换 `<body>` 内部内容。取不到 body 边界就放弃这一章。 */
    private fun replaceBody(xhtml: String, inner: String): String? {
        val open = BODY_OPEN.find(xhtml) ?: return null
        val close = BODY_CLOSE.findAll(xhtml).lastOrNull() ?: return null
        if (close.range.first < open.range.last) return null
        return xhtml.substring(0, open.range.last + 1) + inner + xhtml.substring(close.range.first)
    }

    /** `<head>` 末尾追加生成样式（给外部阅读器的书本层装饰，§3.5）。取不到 head 边界就不追加（标记照样可用，只是没有装饰）。 */
    private fun injectHeadStyle(xhtml: String): String {
        val close = HEAD_CLOSE.find(xhtml) ?: return xhtml
        val style = "<style id=\"orilumn-note-style\">" + NoteMarkup.GENERATED_STYLE + "</style>"
        return xhtml.substring(0, close.range.first) + style + xhtml.substring(close.range.first)
    }

    /** 重写后统一按 UTF-8 落盘，XML 声明里的旧编码名必须一起改，否则读包方按声明解错。 */
    private fun normalizeEncoding(xhtml: String): String {
        val decl = XML_DECL.find(xhtml) ?: return xhtml
        if (!ENCODING.containsMatchIn(decl.value)) return xhtml
        val fixed = ENCODING.replace(decl.value) { m -> m.groupValues[1] + "\"UTF-8\"" }
        return xhtml.substring(0, decl.range.first) + fixed + xhtml.substring(decl.range.last + 1)
    }
}