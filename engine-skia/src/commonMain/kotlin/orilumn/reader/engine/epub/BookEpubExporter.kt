package orilumn.reader.engine.epub

import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.DeletedAnnotation
import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.data.bookmark.DeletedBookmark
import orilumn.reader.data.epub.ANNOTATION_ATTACHMENT_ENTRY
import orilumn.reader.data.epub.AttachmentAnnotation
import orilumn.reader.data.epub.AttachmentBookInfo
import orilumn.reader.data.epub.AttachmentBookmark
import orilumn.reader.data.epub.AttachmentRevision
import orilumn.reader.data.epub.AttachmentTombstone
import orilumn.reader.data.epub.EpubBook
import orilumn.reader.data.epub.EpubParser
import orilumn.reader.data.epub.EpubZipWriter
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.epub.buildAnnotationAttachment
import orilumn.reader.data.epub.fileFingerprint
import orilumn.reader.data.revision.DeletedRevision
import orilumn.reader.data.revision.RevisionStyles
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.epub.iso8601Utc
import orilumn.reader.data.epub.newDerivedEditionId
import orilumn.reader.data.settings.BookSettings
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.ChapterStructureCache
import orilumn.reader.engine.ImportStructures
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.html.MarkupXhtmlWriter
import orilumn.reader.engine.revision.ChapterRevisionMap
import orilumn.reader.io.Logger

/**
 * 导出书籍副本：把选中的笔记、书签、本书私有设置与正文修订写进书内附件
 * `META-INF/orilumn.json`，再重打包成临时 EPUB。
 *
 * 只追加自有正典附件（不进 OPF manifest，不写 Calibre 兼容附件）；原书各章节、样式表与包内其余资源
 * 一个字节不动。修订只外挂进附件（原书正文不烘焙）；附件坐标一律是原书（导出产物正文）坐标。
 *
 * 附件只写库内已有字段、spine 的章节路径与整书文件指纹，不做章投影（不解析章节、不算章指纹与
 * 上下文，也不从投影现切摘录）；外部改书后的位置核对推迟到读章时按摘录进行。
 *
 * 所有类别都为空（含设置为空）时返回 false，调用方应退回原书路径。
 *
 * 属于排版层（上）+ 数据层的衔接处：读包 / 重打包 / 附件序列化走数据层，导出本身不依赖排版。
 */
object BookEpubExporter {

    /** 导出处理阶段：准备元数据、烘焙修订章节、重打包写入。 */
    enum class Progress {
        Prepare,
        Bake,
        Package,
    }

    /**
     * @param sourcePath 书库里的原始 EPUB（只读）
     * @param outputPath 导出副本的落盘路径
     * @param annotations 该书全部笔记（空 = 不写笔记条目；原书空间锚点）
     * @param removed 该书全部已删笔记墓碑（uuid + 删除时间）
     * @param bookmarks 该书全部书签
     * @param bookmarkRemoved 该书全部已删书签墓碑
     * @param settings 该书的私有设置覆盖层（空 = 不写 settings 键）
     * @param revisions 该书全部正文修订（只写进附件，不改正文）
     * @param revisionRemoved 该书全部已删修订墓碑
     * @return 是否真的写出了副本；false 时调用方应退回原书路径。
     */
    fun export(
        sourcePath: String,
        outputPath: String,
        annotations: List<Annotation> = emptyList(),
        removed: List<DeletedAnnotation> = emptyList(),
        bookmarks: List<Bookmark> = emptyList(),
        bookmarkRemoved: List<DeletedBookmark> = emptyList(),
        settings: BookSettings? = null,
        revisions: List<TextRevision> = emptyList(),
        revisionRemoved: List<DeletedRevision> = emptyList(),
        bakeRevisions: Boolean = false,
        derivedAtMillis: Long = 0L,
        onProgress: (Progress, Long, Long) -> Unit = { _, _, _ -> },
    ): Boolean {
        if (!hasExportContent(annotations, removed, bookmarks, bookmarkRemoved, settings, revisions, revisionRemoved)) {
            return false
        }
        return runCatching {
            onProgress(Progress.Prepare, 0, 1)
            ZipEpubResourceReader(sourcePath).use { reader ->
                val book = EpubParser().parse(reader)
                val baked = if (bakeRevisions && revisions.isNotEmpty()) {
                    val result = bakeChapters(reader, book, revisions) { done, total ->
                        onProgress(Progress.Bake, done.toLong(), total.toLong())
                    }
                    if (result.failed.isEmpty() && result.chapters.isNotEmpty()) {
                        result.chapters
                    } else {
                        if (result.failed.isNotEmpty()) {
                            Logger.w(
                                LOG_TAG,
                                "bake failed chapters=${result.failed.joinToString(",")}; fallback to attachment export",
                            )
                        }
                        emptyMap()
                    }
                } else {
                    emptyMap()
                }
                val bake = baked.isNotEmpty()
                val attachmentNormalized = reader.normalizePath(ANNOTATION_ATTACHMENT_ENTRY)
                val attachment = buildAttachment(
                    sourcePath, book, annotations, removed, bookmarks, bookmarkRemoved,
                    settings, revisions, revisionRemoved,
                    bake = bake,
                )
                onProgress(Progress.Prepare, 1, 1)
                val packageProgress = { done: Int, total: Int ->
                    onProgress(Progress.Package, done.toLong(), total.toLong())
                }
                if (bake) {
                    val marker = derivedMarkerXml(book.uid, derivedAtMillis)
                    EpubZipWriter.write(
                        reader, outputPath,
                        replacement = { normalizedName, _ ->
                            when {
                                normalizedName == attachmentNormalized -> attachment
                                baked.containsKey(normalizedName) -> baked[normalizedName]
                                normalizedName.endsWith(".opf", ignoreCase = true) ->
                                    injectDerivedMarker(reader, normalizedName, marker)
                                else -> null
                            }
                        },
                        additions = mapOf(ANNOTATION_ATTACHMENT_ENTRY to attachment),
                        onProgress = packageProgress,
                    )
                } else {
                    EpubZipWriter.write(
                        reader,
                        outputPath,
                        replacement = { normalizedName, _ ->
                            if (normalizedName == attachmentNormalized) attachment else null
                        },
                        additions = mapOf(ANNOTATION_ATTACHMENT_ENTRY to attachment),
                        onProgress = packageProgress,
                    )
                }
                true
            }
        }.getOrElse {
            Logger.w(LOG_TAG, "export failed ${it::class.simpleName}: ${it.message}")
            false
        }
    }

    private class BakedChapters(
        val chapters: Map<String, ByteArray>,
        val failed: List<Int>,
    )

    /** 把修订重放并烘焙进各章 XHTML：返回 normalizedName -> 新字节。 */
    private fun bakeChapters(
        reader: ZipEpubResourceReader,
        book: EpubBook,
        revisions: List<TextRevision>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): BakedChapters {
        val out = LinkedHashMap<String, ByteArray>()
        val failed = ArrayList<Int>()
        val converter = HtmlTreeConverter(preserveSource = true)
        val layouter = BoxChapterLayouter()
        val grouped = revisions.groupBy { it.chapter }
        onProgress(0, grouped.size)
        var index = 0
        for ((chapter, chapterRevisions) in grouped) {
            val href = book.spine.getOrNull(chapter)?.href ?: continue
            val ok = runCatching {
                val xhtml = reader.readText(href) ?: return@runCatching false
                val parsed = converter.convertWithStyles(xhtml) ?: return@runCatching false
                val bundle = ImportStructures.collectChapterCssTexts(
                    reader,
                    href,
                    parsed,
                    ImportStructures.IMPORT_VIEWPORT,
                )
                val structure = ChapterStructureCache()
                layouter.prepareLight(
                    parsed.tree,
                    bundle,
                    ImportStructures.IMPORT_PROFILE,
                    CONTENT_W,
                    structure,
                    CONTENT_H,
                    href = href,
                )
                val replayed = RevisedChapterReplay.apply(
                    tree = parsed.tree,
                    revisions = chapterRevisions,
                    layouter = layouter,
                    cssBundle = bundle,
                    profile = ImportStructures.IMPORT_PROFILE,
                    contentW = CONTENT_W,
                    contentH = CONTENT_H,
                    structure = structure,
                )
                val inner = MarkupXhtmlWriter.writeChildren(replayed)
                val replaced = replaceBody(xhtml, inner) ?: return@runCatching false
                // 重打包回调收到的是归一化（小写）名，键必须同样归一化。
                out[reader.normalizePath(href)] = normalizeEncoding(replaced).encodeToByteArray()
                true
            }.getOrElse {
                Logger.w(LOG_TAG, "bake chapter failed ch=$chapter ${it::class.simpleName}: ${it.message}")
                false
            }
            if (!ok) failed += chapter
            index++
            onProgress(index, grouped.size)
        }
        return BakedChapters(out, failed)
    }

    private fun derivedMarkerXml(uid: String, derivedAtMillis: Long): String {
        val sb = StringBuilder()
        sb.append("<meta property=\"orilumn:edition-id\">")
            .append(newDerivedEditionId()).append("</meta>")
        sb.append("<meta property=\"orilumn:derived-from\" refines=\"#id\">")
            .append(uid.xmlEscape()).append("</meta>")
        if (derivedAtMillis > 0) {
            sb.append("<meta property=\"orilumn:derived-at\">")
                .append(iso8601Utc(derivedAtMillis)).append("</meta>")
        }
        return sb.toString()
    }

    private val derivedMetaMarker = Regex(
        """<meta\b[^>]*\bproperty\s*=\s*["']orilumn:(?:edition-id|derived-from|derived-at|revision-set)["'][^>]*>[^<]*</meta\s*>|""" +
            """<meta\b[^>]*\bproperty\s*=\s*["']orilumn:(?:edition-id|derived-from|derived-at|revision-set)["'][^>]*/\s*>""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 替换 OPF 里的派生标记：旧标记先清掉再写新的一整套，
     * 避免对派生版再次烘焙导出时旧的 edition-id 留在前面被先读到。
     * 注入失败必须让整次烘焙导出失败（退回安全路径），不能产出无身份的烘焙正文。
     */
    private fun injectDerivedMarker(reader: ZipEpubResourceReader, normalizedName: String, marker: String): ByteArray {
        val bytes = reader.readBytes(normalizedName)
            ?: error("派生标记注入失败：读取 OPF 失败 $normalizedName")
        val cleaned = derivedMetaMarker.replace(bytes.decodeToString(), "")
        val close = Regex("</metadata\\s*>", RegexOption.IGNORE_CASE).find(cleaned)
            ?: error("派生标记注入失败：OPF 缺少 metadata 结束标签 $normalizedName")
        return (cleaned.substring(0, close.range.first) + marker + cleaned.substring(close.range.first))
            .encodeToByteArray()
    }

    private fun String.xmlEscape(): String = buildString {
        for (c in this@xmlEscape) when (c) {
            '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;")
            '"' -> append("&quot;"); else -> append(c)
        }
    }

    /**
     * 流式导出版：先把原书条目逐段交给 [emit]，再生成并追加书内附件与中央目录。
     * 浏览器/网络下载可据此立刻开始写正文，不必等附件生成。
     * 所有类别都为空时返回 false，且不调用 [emit]；调用方应直接透传原书字节。
     */
    fun exportStreaming(
        sourcePath: String,
        emit: (ByteArray) -> Unit,
        annotations: List<Annotation> = emptyList(),
        removed: List<DeletedAnnotation> = emptyList(),
        bookmarks: List<Bookmark> = emptyList(),
        bookmarkRemoved: List<DeletedBookmark> = emptyList(),
        settings: BookSettings? = null,
        revisions: List<TextRevision> = emptyList(),
        revisionRemoved: List<DeletedRevision> = emptyList(),
    ): Boolean {
        if (!hasExportContent(annotations, removed, bookmarks, bookmarkRemoved, settings, revisions, revisionRemoved)) {
            return false
        }
        return runCatching {
            ZipEpubResourceReader(sourcePath).use { reader ->
                val book = EpubParser().parse(reader)
                val attachmentNormalized = reader.normalizePath(ANNOTATION_ATTACHMENT_ENTRY)
                val hasAttachment = reader.entryNames().any {
                    reader.normalizePath(it) == attachmentNormalized
                }
                if (hasAttachment) {
                    // 原包已有附件：必须走替换通道覆盖旧附件，additions 对同名条目会跳过。
                    val attachment = buildAttachment(
                        sourcePath, book, annotations, removed, bookmarks, bookmarkRemoved,
                        settings, revisions, revisionRemoved,
                    )
                    EpubZipWriter.writeStreaming(
                        reader,
                        emit,
                        replacement = { normalizedName, _ ->
                            if (normalizedName == attachmentNormalized) attachment else null
                        },
                        additions = { emptyMap() },
                    )
                } else {
                    EpubZipWriter.writeStreaming(
                        reader,
                        emit,
                        additions = {
                            mapOf(
                                ANNOTATION_ATTACHMENT_ENTRY to buildAttachment(
                                    sourcePath, book, annotations, removed, bookmarks, bookmarkRemoved,
                                    settings, revisions, revisionRemoved,
                                ),
                            )
                        },
                    )
                }
            }
            true
        }.getOrElse {
            Logger.w(LOG_TAG, "stream export failed ${it::class.simpleName}: ${it.message}")
            false
        }
    }

    private fun hasExportContent(
        annotations: List<Annotation>,
        removed: List<DeletedAnnotation>,
        bookmarks: List<Bookmark>,
        bookmarkRemoved: List<DeletedBookmark>,
        settings: BookSettings?,
        revisions: List<TextRevision>,
        revisionRemoved: List<DeletedRevision>,
    ): Boolean {
        val hasSettings = settings != null && !settings.isEmpty
        return annotations.isNotEmpty() || removed.isNotEmpty() || bookmarks.isNotEmpty() ||
            bookmarkRemoved.isNotEmpty() || hasSettings || revisions.isNotEmpty() || revisionRemoved.isNotEmpty()
    }

    private fun buildAttachment(
        sourcePath: String,
        book: EpubBook,
        annotations: List<Annotation>,
        removed: List<DeletedAnnotation>,
        bookmarks: List<Bookmark>,
        bookmarkRemoved: List<DeletedBookmark>,
        settings: BookSettings?,
        revisions: List<TextRevision>,
        revisionRemoved: List<DeletedRevision>,
        bake: Boolean = false,
    ): ByteArray {
        val annosByChapter = annotations.groupBy { it.chapter }
        val bookmarksByChapter = bookmarks.groupBy { it.chapter }
        val revisionsByChapter = revisions.groupBy { it.chapter }
        val chapterIndices = (annosByChapter.keys + bookmarksByChapter.keys + revisionsByChapter.keys)
            .sorted()
        val attachmentAnnotations = ArrayList<AttachmentAnnotation>()
        val attachmentBookmarks = ArrayList<AttachmentBookmark>()
        val attachmentRevisions = ArrayList<AttachmentRevision>()
        var skippedAnnotations = 0
        var skippedBookmarks = 0
        var skippedRevisions = 0
        val fileFp = if (annotations.isNotEmpty() || bookmarks.isNotEmpty() || revisions.isNotEmpty()) {
            fileFingerprint(sourcePath)
        } else {
            ""
        }
        for (chapter in chapterIndices) {
            val href = book.spine.getOrNull(chapter)?.href
            if (href == null) {
                skippedAnnotations += dropChapter(
                    LOG_CHAPTER_MISSING, chapter, annosByChapter[chapter]?.size ?: 0, "annotations",
                )
                skippedBookmarks += dropChapter(
                    LOG_CHAPTER_MISSING, chapter, bookmarksByChapter[chapter]?.size ?: 0, "bookmarks",
                )
                skippedRevisions += dropChapter(
                    LOG_CHAPTER_MISSING, chapter, revisionsByChapter[chapter]?.size ?: 0, "revisions",
                )
                continue
            }
            val revisionMap = if (bake) {
                revisionsByChapter[chapter]?.takeIf { it.isNotEmpty() }?.let { ChapterRevisionMap(it) }
            } else {
                null
            }
            for (a in annosByChapter[chapter].orEmpty()) {
                val range = if (revisionMap != null) {
                    revisionMap.toRenderedRange(a.charStart, a.charEnd)
                } else {
                    a.charStart until a.charEnd
                }
                if (range.isEmpty()) {
                    skippedAnnotations++
                    continue
                }
                attachmentAnnotations += AttachmentAnnotation(
                    uuid = a.uuid,
                    chapter = chapter,
                    chapterHref = href,
                    charStart = range.first,
                    charEnd = range.last + 1,
                    fileFingerprint = fileFp,
                    kind = a.kind.wire,
                    color = a.color?.let(::argbHex),
                    lineStyle = a.lineStyle.wire,
                    quote = a.quote?.takeIf { it.isNotBlank() },
                    note = a.note,
                    createdAt = a.createdAt,
                    updatedAt = a.updatedAt,
                )
            }
            for (b in bookmarksByChapter[chapter].orEmpty()) {
                val converted = if (revisionMap != null) {
                    revisionMap.toRenderedRange(b.charStart, b.charEnd)
                } else {
                    b.charStart until b.charEnd
                }
                if (converted.isEmpty()) {
                    skippedBookmarks++
                    continue
                }
                attachmentBookmarks += AttachmentBookmark(
                    uuid = b.uuid,
                    chapter = chapter,
                    chapterHref = href,
                    charStart = converted.first,
                    charEnd = converted.last + 1,
                    fileFingerprint = fileFp,
                    quote = b.quote?.takeIf { it.isNotBlank() },
                    createdAt = b.createdAt,
                    updatedAt = b.updatedAt.takeIf { it > 0 } ?: b.createdAt,
                )
            }
            // 烘焙导出：修订已在正文里，附件不再携带修订条目与墓碑。
            for (r in if (bake) emptyList() else revisionsByChapter[chapter].orEmpty()) {
                attachmentRevisions += AttachmentRevision(
                    uuid = r.uuid,
                    chapter = chapter,
                    chapterHref = href,
                    charStart = r.charStart,
                    charEnd = r.charEnd,
                    fileFingerprint = fileFp,
                    text = r.text,
                    originalText = r.originalText,
                    editedText = r.editedText,
                    styles = RevisionStyles.encode(
                        r.styles,
                        r.editedStyles,
                        r.blockKinds,
                        r.editedBlocks,
                        r.rowSources,
                        r.editRange,
                    ),
                    delta = r.delta,
                    groupId = r.groupId,
                    createdAt = r.createdAt,
                    updatedAt = r.updatedAt,
                )
            }
        }
        if (skippedAnnotations > 0) {
            Logger.w(
                LOG_TAG,
                "annotations skipped (empty region / chapter unavailable): $skippedAnnotations",
            )
        }
        if (skippedBookmarks > 0) {
            Logger.w(LOG_TAG, "bookmarks skipped (chapter unavailable): $skippedBookmarks")
        }
        if (skippedRevisions > 0) {
            Logger.w(LOG_TAG, "revisions skipped (chapter unavailable): $skippedRevisions")
        }
        return buildAnnotationAttachment(
            AttachmentBookInfo(book.uid, book.title, book.author, book.spine.size),
            attachmentAnnotations,
            removed.map { AttachmentTombstone(it.uuid, it.deletedAt) },
            bookmarks = attachmentBookmarks,
            bookmarkRemoved = bookmarkRemoved.map { AttachmentTombstone(it.uuid, it.deletedAt) },
            settings = settings,
            revisions = attachmentRevisions,
            revisionRemoved = if (bake) emptyList() else revisionRemoved.map { AttachmentTombstone(it.uuid, it.deletedAt) },
        )
    }

    private const val CONTENT_W = 1600
    private const val CONTENT_H = 2400
    private const val LOG_TAG = "Orilumn.Export"
    private const val LOG_CHAPTER_MISSING = "章不在目录里"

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

    private fun dropChapter(reason: String, chapter: Int, count: Int, category: String): Int {
        if (count > 0) Logger.w(LOG_TAG, "$category skipped ch=$chapter ($reason): $count")
        return count
    }

    /** ARGB 快照 → `#aarrggbb` 十六进制（32 位无符号，负数补码按位取）。 */
    private fun argbHex(argb: Int): String =
        "#" + (argb.toLong() and 0xFFFF_FFFFL).toString(16).padStart(8, '0')
}
