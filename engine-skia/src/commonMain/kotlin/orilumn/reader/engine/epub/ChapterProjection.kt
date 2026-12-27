package orilumn.reader.engine.epub

import orilumn.reader.data.epub.EpubParser
import orilumn.reader.data.epub.EpubResourceReader
import orilumn.reader.data.epub.contentFingerprint
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.ChapterStructureCache
import orilumn.reader.engine.ImportStructures
import orilumn.reader.engine.chapterTextProjection
import orilumn.reader.engine.html.HtmlTreeConverter

/** 一章的原书投影文本与其内容指纹（导出与读回校验同口径）。 */
internal data class ChapterProjection(val text: String, val fingerprint: String)

/**
 * 算一章的原书投影（规范视口 1600×2400、导入 profile，与附件坐标推导同尺）。
 * 章节读不出 / 解析失败回 null。
 */
internal fun epubChapterProjection(reader: EpubResourceReader, href: String): ChapterProjection? {
    val xhtml = reader.readText(href) ?: return null
    val parsed = HtmlTreeConverter(preserveSource = true).convertWithStyles(xhtml) ?: return null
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
        1600,
        ChapterStructureCache(),
        2400,
    )
    val text = light.chapterTextProjection().text
    return ChapterProjection(text, contentFingerprint(text))
}

/**
 * 给宿主开书读回用的章指纹查询：按需计算（只算附件里实际出现的章），按章缓存。
 * 章号不在目录、章节读不出或解析失败回 null（调用方按「整章跳过」保守处理）。
 */
fun chapterFingerprintProvider(reader: EpubResourceReader): (Int) -> String? {
    val spine = runCatching { EpubParser().parse(reader).spine }.getOrNull() ?: return { null }
    val cache = HashMap<Int, String?>()
    return { chapter ->
        if (cache.containsKey(chapter)) {
            cache[chapter]
        } else {
            val href = spine.getOrNull(chapter)?.href
            val fp = if (href == null) {
                null
            } else {
                runCatching { epubChapterProjection(reader, href)?.fingerprint }.getOrNull()
            }
            cache[chapter] = fp
            fp
        }
    }
}
