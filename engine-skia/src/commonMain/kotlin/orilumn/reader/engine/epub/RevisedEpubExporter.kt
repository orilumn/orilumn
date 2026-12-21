package orilumn.reader.engine.epub

import orilumn.reader.data.epub.EpubParser
import orilumn.reader.data.epub.EpubZipWriter
import orilumn.reader.data.epub.ZipEpubResourceReader
import orilumn.reader.data.revision.TextRevision
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.ChapterStructureCache
import orilumn.reader.engine.ImportStructures
import orilumn.reader.engine.html.HtmlTreeConverter
import orilumn.reader.engine.html.MarkupXhtmlWriter
import orilumn.reader.io.Logger

/**
 * 导出「修订后的 EPUB」：把读者已保存的正文修订重放进章节副本，再重打包成临时 EPUB。
 *
 * 只替换有修订的章 XHTML 的 `<body>` 内容，`<head>` / 原有样式表 / 包内其余资源一个字节不动；
 * 原始书库文件不会被打开写，调用方给一个临时输出路径即可。
 *
 * 属于排版层（上）+ 数据层的衔接处：章结构重建与修订重放走排版层，读包 / 重打包走数据层。
 */
object RevisedEpubExporter {

    /**
     * @param sourcePath 书库里的原始 EPUB（只读）
     * @param outputPath 修订版临时 EPUB 的落盘路径
     * @param revisions 该书全部正文修订（`TextRevisionStore.textRevisionsForBook`）
     * @return 是否真的写出了修订版；false 时调用方应退回原书路径
     */
    fun export(
        sourcePath: String,
        outputPath: String,
        revisions: List<TextRevision>,
    ): Boolean {
        if (revisions.isEmpty()) return false
        return runCatching {
            ZipEpubResourceReader(sourcePath).use { reader ->
                val book = EpubParser().parse(reader)
                val byChapter = revisions.groupBy { it.chapter }
                val replacements = HashMap<String, ByteArray>(byChapter.size)
                val converter = HtmlTreeConverter(preserveSource = true)
                for ((chapter, chapterRevisions) in byChapter) {
                    val href = book.spine.getOrNull(chapter)?.href ?: continue
                    val xhtml = reader.readText(href) ?: continue
                    val parsed = converter.convertWithStyles(xhtml) ?: continue
                    val bundle = ImportStructures.collectChapterCssTexts(
                        reader,
                        href,
                        parsed,
                        ImportStructures.IMPORT_VIEWPORT,
                    )
                    val structure = ChapterStructureCache()
                    val layouter = BoxChapterLayouter()
                    layouter.prepareLight(
                        parsed.tree,
                        bundle,
                        ImportStructures.IMPORT_PROFILE,
                        CONTENT_W,
                        structure,
                        CONTENT_H,
                    )
                    val replayed = runCatching {
                        RevisedChapterReplay.apply(
                            tree = parsed.tree,
                            revisions = chapterRevisions,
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
                        continue
                    }
                    val inner = MarkupXhtmlWriter.writeChildren(replayed)
                    val out = replaceBody(xhtml, inner) ?: continue
                    replacements[reader.normalizePath(href)] = normalizeEncoding(out).encodeToByteArray()
                }
                if (replacements.isEmpty()) return@use false
                EpubZipWriter.write(reader, outputPath, replacement = { normalized, _ -> replacements[normalized] })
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
