package orilumn.reader.engine.epub

import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.annotation.DeletedAnnotation
import orilumn.reader.data.bookmark.Bookmark
import orilumn.reader.data.bookmark.DeletedBookmark
import orilumn.reader.data.epub.ANNOTATION_ATTACHMENT_ENTRY
import orilumn.reader.data.epub.ANNOTATION_CONTEXT_LENGTH
import orilumn.reader.data.epub.AttachmentAnnotation
import orilumn.reader.data.epub.AttachmentBookInfo
import orilumn.reader.data.epub.AttachmentBookmark
import orilumn.reader.data.epub.AttachmentRevision
import orilumn.reader.data.epub.AttachmentTombstone
import orilumn.reader.data.epub.EpubParser
import orilumn.reader.data.epub.EpubZipWriter
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.epub.buildAnnotationAttachment
import orilumn.reader.data.epub.fileFingerprint
import orilumn.reader.data.revision.DeletedRevision
import orilumn.reader.data.revision.RevisionStyles
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.data.settings.BookSettings
import orilumn.reader.io.Logger

/**
 * 导出书籍副本：把选中的笔记、书签、本书私有设置与正文修订写进书内附件
 * `META-INF/orilumn.json`，再重打包成临时 EPUB。
 *
 * 只追加自有正典附件（不进 OPF manifest，不写 Calibre 兼容附件）；原书各章节、样式表与包内其余资源
 * 一个字节不动。修订只外挂进附件（原书正文不烘焙）；附件坐标一律是原书（导出产物正文）坐标，
 * 章指纹按该章投影文本计算（与读回校验同一口径）。
 *
 * 所有类别都为空（含设置为空）时返回 false，调用方应退回原书路径。
 *
 * 属于排版层（上）+ 数据层的衔接处：章投影走排版层，读包 / 重打包 / 附件序列化走数据层。
 */
object BookEpubExporter {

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
     * @return 是否真的写出了副本；false 时调用方应退回原书路径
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
    ): Boolean {
        val hasSettings = settings != null && !settings.isEmpty
        if (annotations.isEmpty() && removed.isEmpty() && bookmarks.isEmpty() && bookmarkRemoved.isEmpty() &&
            !hasSettings && revisions.isEmpty() && revisionRemoved.isEmpty()
        ) {
            return false
        }
        return runCatching {
            ZipEpubResourceReader(sourcePath).use { reader ->
                val book = EpubParser().parse(reader)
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
                    val projection = runCatching { epubChapterProjection(reader, href) }.getOrNull()
                    if (projection == null) {
                        skippedAnnotations += dropChapter(
                            LOG_CHAPTER_UNREADABLE, chapter, annosByChapter[chapter]?.size ?: 0, "annotations",
                        )
                        skippedBookmarks += dropChapter(
                            LOG_CHAPTER_UNREADABLE, chapter, bookmarksByChapter[chapter]?.size ?: 0, "bookmarks",
                        )
                        skippedRevisions += dropChapter(
                            LOG_CHAPTER_UNREADABLE, chapter, revisionsByChapter[chapter]?.size ?: 0, "revisions",
                        )
                        continue
                    }
                    val originalText = projection.text
                    val fp = projection.fingerprint
                    for (a in annosByChapter[chapter].orEmpty()) {
                        val range = a.charStart until a.charEnd
                        if (range.isEmpty()) {
                            skippedAnnotations++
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
                    for (b in bookmarksByChapter[chapter].orEmpty()) {
                        val quote = (b.quote?.takeIf { it.isNotBlank() }
                            ?: originalText.sliceClamped(b.charStart, b.charEnd).take(200))
                            .ifBlank { null }
                        attachmentBookmarks += AttachmentBookmark(
                            uuid = b.uuid,
                            chapter = chapter,
                            chapterHref = href,
                            charStart = b.charStart,
                            charEnd = b.charEnd,
                            chapterFingerprint = fp,
                            fileFingerprint = fileFp,
                            quote = quote,
                            createdAt = b.createdAt,
                            updatedAt = b.updatedAt.takeIf { it > 0 } ?: b.createdAt,
                        )
                    }
                    for (r in revisionsByChapter[chapter].orEmpty()) {
                        attachmentRevisions += AttachmentRevision(
                            uuid = r.uuid,
                            chapter = chapter,
                            chapterHref = href,
                            charStart = r.charStart,
                            charEnd = r.charEnd,
                            chapterFingerprint = fp,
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
                val additions = mapOf(
                    ANNOTATION_ATTACHMENT_ENTRY to buildAnnotationAttachment(
                        AttachmentBookInfo(book.uid, book.title, book.author, book.spine.size),
                        attachmentAnnotations,
                        removed.map { AttachmentTombstone(it.uuid, it.deletedAt) },
                        bookmarks = attachmentBookmarks,
                        bookmarkRemoved = bookmarkRemoved.map { AttachmentTombstone(it.uuid, it.deletedAt) },
                        settings = settings,
                        revisions = attachmentRevisions,
                        revisionRemoved = revisionRemoved.map { AttachmentTombstone(it.uuid, it.deletedAt) },
                    ),
                )
                EpubZipWriter.write(reader, outputPath, additions = additions)
                true
            }
        }.getOrElse {
            Logger.w(LOG_TAG, "export failed ${it::class.simpleName}: ${it.message}")
            false
        }
    }

    private const val LOG_TAG = "Orilumn.Export"
    private const val LOG_CHAPTER_MISSING = "章不在目录里"
    private const val LOG_CHAPTER_UNREADABLE = "章读不出/解析失败"

    private fun dropChapter(reason: String, chapter: Int, count: Int, category: String): Int {
        if (count > 0) Logger.w(LOG_TAG, "$category skipped ch=$chapter ($reason): $count")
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
}
