package orilumn.reader.engine

import okio.Buffer
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.text.Crc32
import orilumn.reader.io.Logger

/**
 * Persisted per-chapter block-structure payload (import-time build, open-time relink).
 *
 * The expensive part of chapter preparation is the per-element display cascade
 * (`computeStructure`: leaf enumeration + char starts + background/avoid owners + generated
 * strings, ~78% of a book's cold-prepare cost on the measured sample). Its output is
 * typography- and viewport-independent — the cascade properties it consumes (display,
 * white-space, background, break-inside, visibility) come from author/UA sheets only — EXCEPT
 * when author CSS uses `@media` (evaluated against the viewport). Hence:
 *
 *  - Media-free chapters (no `@media`, no media-conditioned `@import` in any CSS text) get their
 *    structure computed once at import and persisted here; open re-parses the (cheap) XML tree and
 *    relinks node identities by root→leaf child-index paths, skipping the cascade entirely.
 *  - Chapters with media-affected CSS never get a file; the runtime path is unchanged.
 *
 * Nodes are referenced by child-index paths from the chapter root (the raw converter tree —
 * the importer and the opener must re-parse identically; any relink failure falls back
 * to computing). Text is never stored: the tree is always re-parsed at open, so this payload is
 * small (paths + starts + owners ≈ hundreds of KB per book, not MBs).
 *
 * **Invalidation.** [decode] is the single authority: magic/schema/[STRUCTURE_VERSION] mismatch,
 * chapter-index mismatch, [cssHash] mismatch (author CSS changed), or any malformed/truncated
 * content → null → the caller computes (and overwrites). Filenames carry no key
 * (`<chapterIndex>.bin`), so stale content can never be addressed — it is overwritten in place.
 */
object ChapterStructureCodec {

    private const val MAGIC = 0x43485354 // "CHST"

    /** File/layout version. Bump only when these bytes change shape. */
    private const val VERSION = 4 // 4: payload gains the evaluation-viewport key (was 3: anyFloat flag)

    /**
     * Cascade-semantics version. Bump on ANY change to what the structure means: the converter
     * (tree shape), the display/hidden/caption predicates, char-advance
     * normalization, background/avoid attribution, generated-content strings, or any UA/theme/UI
     * sheet rule touching a structure-consumed property (display/white-space/background/
     * break-inside/visibility/float). Same manual discipline as `PaginationCacheCodec.LAYOUT_VERSION`.
     * 3: `ChapterPreprocessor`（`orilumn-fullwidth-image` 打类）退役，持久化的树少一个 class attr。
     * 4: 匿名 run 的 `<br>` 与源码换行分开，字符数随之为准（`<br>` 不再被折成空格）。
     * 5: 只含 `<br>` 的匿名段也算叶（段落之间单独写的换行不再被丢掉）——叶序多出这一类块，
     *    旧结构（没有它们）与按新叶序落盘的分页表块号整体错位，末页窗口越界即整页空白。
     *    （那次改动落地时版本号仍是 4，漏了 bump：旧结构 9 叶 vs 新表 13 块，真书整理说明末页空白。）
     * 6: 自家弹注注释容器（`aside.orilumn-note`，EPUB 导出附件）判隐藏——叶表/投影不再含它；
     *    旧结构里有这些叶，读回指纹与分页块号都会错位（P3-3）。
     */
    const val STRUCTURE_VERSION = 6

    /** Filename convention: `<chapterIndex>.bin` (keys live inside the content, not the name). */
    fun filename(chapterIndex: Int): String = "$chapterIndex.bin"

    /** Book-level deduped sheets file (hash → flat CSS text, all media-free chapters share it). */
    const val SHEETS_FILENAME = "_sheets.bin"

    /**
     * Tree-semantics version. Bump on ANY change to what the persisted tree means: the converter
     * (node shape/attrs/text) or the
     * post-process contract the relink paths assume. Same manual discipline as [STRUCTURE_VERSION].
     * 2: `ChapterPreprocessor` 退役 —— 持久化的树不再带 `orilumn-fullwidth-image` 类。
     * 3: `body` 直接子级的文字也进树（不再只取元素子节点）。
     * 4: SVG 内嵌位图收成块级 `img`、`body` 内联样式保留（封面章不再空白）。
     *    上一个版本改转换器时漏了 bump，旧结构缓存继续被复用，整章图片叶丢失。
     * 5: 根节点记下 `<html>` 属性，`body` 没写背景时按 CSS 2.1 §14.2 用 html 的整页底色/背景图。
     */
    const val TREE_VERSION = 5

    /** Stable hash over a chapter's flattened CSS texts (`CssBundle.cssTexts`, post-`@import`
     *  resolution — the exact list sheets are parsed from and structures are keyed on). */
    fun cssHashOf(cssTexts: List<String>): Long {
        var crc = Crc32.INIT
        for (t in cssTexts) {
            crc = Crc32.updateString(crc, t)
            crc = Crc32.update4(crc, 0x1FL) // separator: ["a","bc"] ≠ ["ab","c"]
        }
        return Crc32.finish(crc)
    }

    fun encode(p: PersistedChapterStructure): ByteArray {
        val buf = Buffer()
        buf.writeInt(MAGIC)
        buf.writeInt(VERSION)
        buf.writeInt(STRUCTURE_VERSION)
        buf.writeInt(p.chapterIndex)
        buf.writeLong(p.cssHash)
        buf.writeInt(p.leafRefs.size)
        for (i in p.leafRefs.indices) {
            writeLeafRef(buf, p.leafRefs[i])
            buf.writeLong(p.charStarts[i])
        }
        buf.writeInt(p.bgOwners.size)
        for ((leafIdx, ref) in p.bgOwners) {
            buf.writeInt(leafIdx)
            writeLeafRef(buf, ref)
        }
        buf.writeInt(p.avoidOwners.size)
        for ((leafIdx, ref) in p.avoidOwners) {
            buf.writeInt(leafIdx)
            writeLeafRef(buf, ref)
        }
        buf.writeInt(p.genStrings.size)
        for ((ref, pair) in p.genStrings) {
            writeLeafRef(buf, ref)
            writeNullableString(buf, pair.first)
            writeNullableString(buf, pair.second)
        }
        buf.writeInt(if (p.anyFloat) 1 else 0)
        buf.writeLong(p.viewportKey)
        return buf.readByteArray()
    }

    fun decode(bytes: ByteArray): PersistedChapterStructure? {
        if (bytes.isEmpty()) return null
        return try {
            val buf = Buffer().write(bytes)
            if (buf.readInt() != MAGIC) return decodeNull("magic")
            if (buf.readInt() != VERSION) return decodeNull("version")
            if (buf.readInt() != STRUCTURE_VERSION) return decodeNull("structure-version")
            val chapterIndex = buf.readInt()
            val cssHash = buf.readLong()
            val leafCount = buf.readInt()
            if (leafCount < 0 || leafCount > 100_000) return decodeNull("leafCount=$leafCount")
            val leafRefs = ArrayList<LeafRef>(leafCount)
            val charStarts = LongArray(leafCount)
            repeat(leafCount) { i ->
                leafRefs.add(readLeafRef(buf) ?: return decodeNull("leafRef"))
                charStarts[i] = buf.readLong()
            }
            val bgOwners = readOwnerMap(buf) ?: return decodeNull("bgOwners")
            val avoidOwners = readOwnerMap(buf) ?: return decodeNull("avoidOwners")
            val genCount = buf.readInt()
            if (genCount < 0 || genCount > 100_000) return decodeNull("genCount=$genCount")
            val genStrings = ArrayList<Pair<LeafRef, Pair<String?, String?>>>(genCount)
            repeat(genCount) {
                val ref = readLeafRef(buf) ?: return decodeNull("genRef")
                genStrings.add(ref to (readNullableString(buf) to readNullableString(buf)))
            }
            val anyFloatFlag = buf.readInt()
            if (anyFloatFlag != 0 && anyFloatFlag != 1) return decodeNull("anyFloat=$anyFloatFlag")
            val viewportKey = buf.readLong()
            if (!buf.exhausted()) return decodeNull("trailing-bytes")
            PersistedChapterStructure(chapterIndex, cssHash, leafRefs, charStarts, bgOwners, avoidOwners, genStrings, anyFloatFlag == 1, viewportKey)
        } catch (e: Exception) {
            decodeNull("exception ${e.message}")
        }
    }

    private fun writeInts(buf: Buffer, v: IntArray) {
        buf.writeInt(v.size)
        for (x in v) buf.writeInt(x)
    }

    private fun readInts(buf: Buffer): IntArray? {
        val n = buf.readInt()
        if (n < 0 || n > 64) return null // tree depth sanity cap
        return IntArray(n) { buf.readInt() }
    }

    private fun readOwnerMap(buf: Buffer): Map<Int, LeafRef>? {
        val n = buf.readInt()
        if (n < 0 || n > 100_000) return null
        val out = HashMap<Int, LeafRef>(n)
        repeat(n) {
            val leafIdx = buf.readInt()
            val ref = readLeafRef(buf) ?: return null
            out[leafIdx] = ref
        }
        return out
    }

    /**
     * A leaf reference: either a tree member ([syntheticText] null, resolved by [path]) or a
     * `flowChildren` synthetic anonymous run (recreated from the owner [path] + [syntheticText];
     * downstream only reads tag/text/parent, so recreation is exact).
     */
    private fun writeLeafRef(buf: Buffer, ref: LeafRef) {
        if (ref.syntheticText == null) {
            buf.writeInt(0)
            writeInts(buf, ref.path)
        } else {
            buf.writeInt(1)
            writeInts(buf, ref.path)
            writeUtf(buf, ref.syntheticText, MAX_TEXT_LEN)
        }
    }

    private fun readLeafRef(buf: Buffer): LeafRef? {
        return when (buf.readInt()) {
            0 -> LeafRef(readInts(buf) ?: return null, null)
            1 -> {
                val path = readInts(buf) ?: return null
                LeafRef(path, readUtf(buf, MAX_TEXT_LEN) ?: return null)
            }
            else -> null
        }
    }

    private fun writeNullableString(buf: Buffer, s: String?) {
        if (s == null) {
            buf.writeInt(-1)
        } else {
            val bytes = s.encodeToByteArray()
            buf.writeInt(bytes.size)
            buf.write(bytes)
        }
    }

    private fun readNullableString(buf: Buffer): String? {
        val n = buf.readInt()
        if (n < 0) return null
        if (n > 1_000_000) throw IllegalArgumentException("stringLen=$n")
        return buf.readByteArray(n.toLong()).decodeToString()
    }

    private fun decodeNull(reason: String): PersistedChapterStructure? {
        Logger.w("Orilumn.DISK", "chapter-structure decode null ($reason)")
        return null
    }

    // ── v2 chapter file: post-process tree + sheet refs + nested v1 structure ──
    //
    // Layout: [MAGIC][VERSION=3][TREE_VERSION][chapterIndex][cssHash]
    //         [sheetCount][sheetHash…][baseHrefCount][baseHref…]
    //         [tree nodes pre-order][v1-structure-bytes]
    // v3: 每个节点带上 `htmlAttrs`（章根记下的 `<html>` 属性）。漏写它 = 重开书后
    //     整页底色/背景图静默消失，而树本身看起来「没变」，最难查。
    // The nested v1 section reuses [encode]/[decode] verbatim (its own header re-validates magic,
    // schema, cascade semantics, chapter and cssHash). v1 files (VERSION=1 right after MAGIC) are
    // rejected at the version gate and recomputed.

    private const val VERSION_V2 = 3
    private const val MAX_TREE_NODES = 500_000
    private const val MAX_TREE_DEPTH = 256
    private const val MAX_TAG_LEN = 256
    private const val MAX_ATTR_KEY_LEN = 256
    private const val MAX_ATTR_VALUE_LEN = 64 * 1024
    private const val MAX_TEXT_LEN = 16 * 1024 * 1024
    private const val MAX_ATTRS = 1024
    private const val MAX_SHEETS_PER_BOOK = 100_000
    private const val MAX_SHEET_LEN = 2 * 1024 * 1024

    fun encodeFile(f: PersistedChapterFile): ByteArray {
        val buf = Buffer()
        buf.writeInt(MAGIC)
        buf.writeInt(VERSION_V2)
        buf.writeInt(TREE_VERSION)
        buf.writeInt(f.chapterIndex)
        buf.writeLong(f.cssHash)
        buf.writeInt(f.sheetHashes.size)
        for (h in f.sheetHashes) buf.writeLong(h)
        buf.writeInt(f.baseHrefs.size)
        for (h in f.baseHrefs) writeUtf(buf, h, MAX_ATTR_VALUE_LEN)
        writeTree(buf, f.tree, 0)
        buf.write(encode(f.structure))
        return buf.readByteArray()
    }

    fun decodeFile(bytes: ByteArray): PersistedChapterFile? {
        if (bytes.isEmpty()) return null
        return try {
            val buf = Buffer().write(bytes)
            if (buf.readInt() != MAGIC) return fileNull("magic")
            if (buf.readInt() != VERSION_V2) return fileNull("version")
            if (buf.readInt() != TREE_VERSION) return fileNull("tree-version")
            val chapterIndex = buf.readInt()
            val cssHash = buf.readLong()
            val sheetCount = buf.readInt()
            if (sheetCount < 0 || sheetCount > MAX_SHEETS_PER_BOOK) return fileNull("sheetCount=$sheetCount")
            val sheetHashes = LongArray(sheetCount) { buf.readLong() }.toList()
            val hrefCount = buf.readInt()
            if (hrefCount < 0 || hrefCount > MAX_SHEETS_PER_BOOK) return fileNull("hrefCount=$hrefCount")
            if (hrefCount != sheetCount) return fileNull("sheets-hrefs-mismatch")
            val baseHrefs = ArrayList<String>(hrefCount)
            repeat(hrefCount) { baseHrefs.add(readUtf(buf, MAX_ATTR_VALUE_LEN) ?: return fileNull("baseHref")) }
            val tree = readTree(buf, 0) ?: return fileNull("tree")
            val tail = buf.readByteArray()
            val structure = decode(tail) ?: return fileNull("structure")
            if (structure.chapterIndex != chapterIndex || structure.cssHash != cssHash) {
                return fileNull("structure-head-mismatch")
            }
            if (!buf.exhausted()) return fileNull("trailing-bytes")
            PersistedChapterFile(chapterIndex, cssHash, sheetHashes, baseHrefs, tree, structure)
        } catch (e: Exception) {
            fileNull("exception ${e.message}")
        }
    }

    private fun writeTree(buf: Buffer, node: MarkupElement, depth: Int) {
        if (depth > MAX_TREE_DEPTH) throw IllegalArgumentException("tree-depth")
        writeUtf(buf, node.tag, MAX_TAG_LEN)
        if (node.attrs.size > MAX_ATTRS) throw IllegalArgumentException("attrs")
        buf.writeInt(node.attrs.size)
        for ((k, v) in node.attrs) {
            writeUtf(buf, k, MAX_ATTR_KEY_LEN)
            writeUtf(buf, v, MAX_ATTR_VALUE_LEN)
        }
        // v3：章根记下的 `<html>` 属性（CSS 2.1 §14.2 根背景传播的输入）。
        if (node.htmlAttrs.size > MAX_ATTRS) throw IllegalArgumentException("html-attrs")
        buf.writeInt(node.htmlAttrs.size)
        for ((k, v) in node.htmlAttrs) {
            writeUtf(buf, k, MAX_ATTR_KEY_LEN)
            writeUtf(buf, v, MAX_ATTR_VALUE_LEN)
        }
        writeUtf(buf, node.text, MAX_TEXT_LEN)
        if (node.children.size > MAX_TREE_NODES) throw IllegalArgumentException("children")
        buf.writeInt(node.children.size)
        for (c in node.children) writeTree(buf, c, depth + 1)
    }

    private fun readTree(buf: Buffer, depth: Int): MarkupElement? {
        if (depth > MAX_TREE_DEPTH) return null
        val tag = readUtf(buf, MAX_TAG_LEN) ?: return null
        val attrCount = buf.readInt()
        if (attrCount < 0 || attrCount > MAX_ATTRS) return null
        val attrs = HashMap<String, String>(attrCount)
        repeat(attrCount) {
            val k = readUtf(buf, MAX_ATTR_KEY_LEN) ?: return null
            val v = readUtf(buf, MAX_ATTR_VALUE_LEN) ?: return null
            attrs[k] = v
        }
        val htmlAttrCount = buf.readInt()
        if (htmlAttrCount < 0 || htmlAttrCount > MAX_ATTRS) return null
        val htmlAttrs = HashMap<String, String>(htmlAttrCount)
        repeat(htmlAttrCount) {
            val k = readUtf(buf, MAX_ATTR_KEY_LEN) ?: return null
            val v = readUtf(buf, MAX_ATTR_VALUE_LEN) ?: return null
            htmlAttrs[k] = v
        }
        val text = readUtf(buf, MAX_TEXT_LEN) ?: return null
        val childCount = buf.readInt()
        if (childCount < 0 || childCount > MAX_TREE_NODES) return null
        val children = ArrayList<MarkupElement>(childCount.coerceAtMost(1024))
        repeat(childCount) {
            children.add(readTree(buf, depth + 1) ?: return null)
        }
        return MarkupElement(tag, attrs, children, text, htmlAttrs = htmlAttrs)
    }

    private fun writeUtf(buf: Buffer, s: String, maxLen: Int) {
        val bytes = s.encodeToByteArray()
        if (bytes.size > maxLen) throw IllegalArgumentException("utf-too-long ${bytes.size}")
        buf.writeInt(bytes.size)
        buf.write(bytes)
    }

    private fun readUtf(buf: Buffer, maxLen: Int): String? {
        val n = buf.readInt()
        if (n < 0 || n > maxLen) return null
        return buf.readByteArray(n.toLong()).decodeToString()
    }

    private fun fileNull(reason: String): PersistedChapterFile? {
        Logger.w("Orilumn.DISK", "chapter-file decode null ($reason)")
        return null
    }

    // ── book-level deduped sheets: hash → flat CSS text ──

    private const val SHEETS_MAGIC = 0x53485354 // "SHST"
    private const val SHEETS_VERSION = 1

    fun encodeSheets(sheets: Map<Long, String>): ByteArray {
        val buf = Buffer()
        buf.writeInt(SHEETS_MAGIC)
        buf.writeInt(SHEETS_VERSION)
        buf.writeInt(sheets.size)
        for ((h, text) in sheets) {
            buf.writeLong(h)
            writeUtf(buf, text, MAX_SHEET_LEN)
        }
        return buf.readByteArray()
    }

    fun decodeSheets(bytes: ByteArray): Map<Long, String>? {
        if (bytes.isEmpty()) return null
        return try {
            val buf = Buffer().write(bytes)
            if (buf.readInt() != SHEETS_MAGIC) return null
            if (buf.readInt() != SHEETS_VERSION) return null
            val n = buf.readInt()
            if (n < 0 || n > MAX_SHEETS_PER_BOOK) return null
            val out = HashMap<Long, String>(n)
            repeat(n) {
                val h = buf.readLong()
                out[h] = readUtf(buf, MAX_SHEET_LEN) ?: return null
            }
            if (!buf.exhausted()) return null
            out
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Import-built, open-relinked block structure for one chapter. Leaves are [LeafRef]s (tree members
 * by path, or `flowChildren` synthetic anonymous runs by owner path + text); [bgOwners]/
 * [avoidOwners] key leaves by index into [leafRefs]. Parallel arrays:
 * `charStarts[i]` belongs to `leafRefs[i]`.
 *
 * [genStrings] is keyed by a [LeafRef] (not a leaf index): generated content belongs to the
 * element carrying it, which is not necessarily a leaf (e.g. a `tbody` with `::before`).
 */
data class PersistedChapterStructure(
    val chapterIndex: Int,
    val cssHash: Long,
    val leafRefs: List<LeafRef>,
    val charStarts: LongArray,
    val bgOwners: Map<Int, LeafRef>,
    val avoidOwners: Map<Int, LeafRef>,
    val genStrings: List<Pair<LeafRef, Pair<String?, String?>>> = emptyList(),
    /**
     * R26: does the chapter contain any block-level `float`? Persisted alongside the leaf set so
     * the light path can skip a whole-chapter style scan that only answers this question
     * (see `LightPrepare.computeFloatLeads`). Default `true` (i.e. "assume floats, run the
     * scan") so a payload built without it keeps the old, always-correct behavior.
     */
    val anyFloat: Boolean = true,
    /**
     * 求值视口键（`ChapterStructurePersist.viewportKeyOf`）：`0` = 与视口无关
     * （CSS 里没有视口相关的 `@media`/`@import`，结构在任何版心下都成立）；
     * 非 0 = 这份 `leaves`/`charStarts` 是在该版心下求值的，只在同版心复用时才成立。
     * 默认为 0（"与视口无关"），仅当作者 CSS 含视口查询时由 open 回填写入。
     */
    val viewportKey: Long = 0L,
)

/**
 * Reference to one leaf: a tree member ([syntheticText] null → resolve [path] from the root),
 * or a synthetic anonymous run produced by `flowChildren` for a container's own inline content
 * ([path] addresses its owner, [syntheticText] recreates the run verbatim).
 */
data class LeafRef(
    val path: IntArray,
    val syntheticText: String?,
)

/**
 * One chapter's import-built file: post-parse tree, deduped sheet references,
 * and the nested structure payload. Open resolves [sheetHashes] through the book's
 * `_sheets.bin`, rebuilds `CssBundle(texts, [baseHrefs])` (identical to the epub-read path for
 * media-free chapters), and relinks [structure] onto [tree] — no epub text IO.
 */
data class PersistedChapterFile(
    val chapterIndex: Int,
    val cssHash: Long,
    val sheetHashes: List<Long>,
    val baseHrefs: List<String>,
    val tree: MarkupElement,
    val structure: PersistedChapterStructure,
)
