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
import orilumn.reader.engine.chapterTextProjection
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
 *   （可行性分析 §3.4；不进 OPF manifest，不写 Calibre 兼容附件）。
 *
 * 坐标口径（§3.3 硬约束）：附件里的 `charStart / charEnd` 是**导出产物自身文本坐标**——
 * 未重放的章 = 原书偏移；重放的章 = 经 [ChapterRevisionMap.toRenderedRange] 确定性换算的渲染空间偏移；
 * 不走 quote 搜索；审阅空间绝不出现在产物里。批注整体落在被删区间（换算退化为空）→ 跳过并计数。
 * 章指纹同口径：经重放的章按重放后投影算。
 *
 * 只替换有修订的章；原有样式表与包内其余资源一个字节不动；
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
                    val productText: String? = if (replayed != null) {
                        // 产物空间投影：对重放后的树重新轻排版（与阅读面同一把尺）。
                        runCatching {
                            BoxChapterLayouter().prepareLight(
                                replayed,
                                bundle,
                                ImportStructures.IMPORT_PROFILE,
                                CONTENT_W,
                                ChapterStructureCache(),
                                CONTENT_H,
                            ).chapterTextProjection().text
                        }.getOrNull()
                    } else {
                        null
                    }
                    if (replayed != null && (revMap == null || productText == null)) {
                        skipped += dropChapter(LOG_CONVERSION_UNAVAILABLE, chapter, chapterAnnos.size)
                        continue
                    }
                    val originalText = light.chapterTextProjection().text
                    // 产物空间区间（重放换算或恒等）。
                    val placed = chapterAnnos.map { a ->
                        a to (revMap?.toRenderedRange(a.charStart, a.charEnd)
                            ?: (a.charStart until a.charEnd))
                    }
                    val fp = contentFingerprint(productText ?: originalText)
                    for ((a, range) in placed) {
                        if (range.isEmpty()) {
                            // 整体落在被删且无替换文字的区间：产物里没有可挂的原文（§3.3）。
                            skipped++
                            continue
                        }
                        val quote = (a.quote?.takeIf { it.isNotBlank() }
                            ?: originalText.sliceClamped(a.charStart, a.charEnd).take(200))
                            .ifBlank { null }
                        attachmentAnnotations += AttachmentAnnotation(
                            uuid = a.uuid,
                            chapter = chapter,
                            chapterHref = href,
                            charStart = range.first,
                            charEnd = range.last + 1,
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
    private val XML_DECL = Regex("<\\?xml[^>]*\\?>", RegexOption.IGNORE_CASE)
    private val ENCODING = Regex("(encoding\\s*=\\s*)([\"'])[^\"']*\\2", RegexOption.IGNORE_CASE)

    /** 原样保留 body 标签与 head；只换 `<body>` 内部内容。取不到 body 边界就放弃这一章。 */
    private fun replaceBody(xhtml: String, inner: String): String? {
        val open = BODY_OPEN.find(xhtml) ?: return null
        val close = BODY_CLOSE.findAll(xhtml).lastOrNull() ?: return null
        if (close.range.first < open.range.last) return null
        return xhtml.substring(0, open.range.last + 1) + inner + xhtml.substring(close.range.first)
    }

    /** 重写后统一按 UTF-8 落盘，XML 声明里的旧编码名必须一起改，否则读包方按声明解错。 */
    private fun normalizeEncoding(xhtml: String): String {
        val decl = XML_DECL.find(xhtml) ?: return xhtml
        if (!ENCODING.containsMatchIn(decl.value)) return xhtml
        val fixed = ENCODING.replace(decl.value) { m -> m.groupValues[1] + "\"UTF-8\"" }
        return xhtml.substring(0, decl.range.first) + fixed + xhtml.substring(decl.range.last + 1)
    }
}