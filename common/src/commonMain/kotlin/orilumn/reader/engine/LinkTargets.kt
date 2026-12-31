package orilumn.reader.engine

/**
 * P4-c1: link target resolution (pure JVM).
 *
 * An `<a href>` resolves to either an in-book ([InBook]) target — a (chapterIndex, fragment)
 * pair using the same path semantics the EPUB parser uses ([LinkTargets.normalizePath]/
 * [LinkTargets.resolveRelative]/`..` collapse), so link navigation and TOC jumps agree on
 * chapter identity — or a safe external URL ([External]) such as `http(s):`, `mailto:` or
 * `tel:`. Fragment (the `#id` part) is case-sensitive and never lowercased — only the *path*
 * part is normalized.
 */
sealed interface LinkTarget {
    data class InBook(val chapterIndex: Int, val fragment: String?) : LinkTarget
    data class External(val url: String) : LinkTarget
}

object LinkTargets {

    /** Schemes an EPUB external link may hand to the OS; script/data/file links stay inert. */
    private val EXTERNAL_SCHEMES = setOf("http", "https", "mailto", "tel")

    /**
     * Resolves [href] against the current chapter.
     *
     * @param href raw `href` attribute value.
     * @param currentChapterIndex spine index of the chapter containing the link.
     * @param currentSpineHref spine href of that chapter (e.g. `OEBPS/ch1.xhtml`).
     * @param indexByNormalizedHref normalized spine-href → chapter index (same normalization
     *   as [normalizePath]; build once per book).
     * @return the in-book or external target; null when [href] is blank, uses a non-openable
     *   scheme (e.g. `javascript:`, `data:`, `file:`), or points at an unknown resource.
     */
    fun resolveLinkTarget(
        href: String,
        currentChapterIndex: Int,
        currentSpineHref: String,
        indexByNormalizedHref: Map<String, Int>,
    ): LinkTarget? {
        val h = href.trim()
        if (h.isEmpty()) return null
        val scheme = urlScheme(h)
        if (scheme != null) {
            return if (scheme in EXTERNAL_SCHEMES) LinkTarget.External(h) else null
        }
        val (pathPart, fragment) = splitFragment(h)
        if (pathPart.isEmpty()) return LinkTarget.InBook(currentChapterIndex, fragment)
        val resolved = normalizePath(resolveRelative(currentSpineHref, pathPart))
        val idx = indexByNormalizedHref[resolved] ?: return null
        return LinkTarget.InBook(idx, fragment)
    }

    /** Split `a#b` → (a, b); fragment is null when there is no `#` or it is empty. */
    fun splitFragment(href: String): Pair<String, String?> {
        val idx = href.indexOf('#')
        return if (idx >= 0) href.substring(0, idx) to href.substring(idx + 1).ifEmpty { null }
        else href to null
    }

    /** Unified path normalization (mirrors `EpubParser`/`EpubResourceReader`): `\` → `/`,
     *  strip leading/trailing `/`, lowercase. Applied to the *path* part only. */
    fun normalizePath(p: String): String = p.replace('\\', '/').trim('/').lowercase()

    /** Resolves a possibly-relative [relative] against the directory of [basePath], collapsing
     *  `.`/`..` segments (mirrors `EpubResourceReader.resolveRelative`; keeps original casing —
     *  callers normalize before map lookup). */
    fun resolveRelative(basePath: String, relative: String): String {
        if (relative.startsWith("/")) return collapsePath(relative)
        val baseDir = basePath.substringBeforeLast('/', "")
        val joined = if (baseDir.isEmpty()) relative else "$baseDir/$relative"
        return collapsePath(joined)
    }

    /** Collapses `.` and `..` segments in a `/`-separated path. */
    fun collapsePath(p: String): String {
        val parts = ArrayDeque<String>()
        for (seg in p.replace('\\', '/').split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    /** Lowercased scheme when [href] starts with `xxx:` before any `/`, `?` or `#`, else null. */
    private fun urlScheme(href: String): String? {
        var i = 0
        if (i < href.length && href[i].isLetter()) {
            i++
            while (i < href.length && (href[i].isLetterOrDigit() || href[i] == '+' || href[i] == '-' || href[i] == '.')) i++
            if (i < href.length && href[i] == ':') return href.substring(0, i).lowercase()
        }
        return null
    }
}
