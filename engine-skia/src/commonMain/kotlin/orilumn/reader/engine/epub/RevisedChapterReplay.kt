package orilumn.reader.engine.epub

import orilumn.reader.data.revision.TextRevision
import orilumn.reader.engine.BoxChapterLayouter
import orilumn.reader.engine.ChapterStructureCache
import orilumn.reader.engine.css.CssBundle
import orilumn.reader.engine.html.MarkupElement
import orilumn.reader.engine.html.MarkupPaths
import orilumn.reader.engine.revision.BlockKind
import orilumn.reader.engine.revision.ChapterRevisionMap
import orilumn.reader.engine.revision.ChapterRevisionReplay
import orilumn.reader.engine.revision.InlineMarkup
import orilumn.reader.engine.revision.LeafTextEditor
import orilumn.reader.engine.revision.RevisionBlocks
import orilumn.reader.engine.revision.TableRowInfo
import orilumn.reader.engine.text.TypographicProfile

/**
 * 把一章的正文修订重放到**内存副本**上（导出原书修订版 / 派生版用）。
 *
 * 与阅读时的非审阅路径同一套组装口径：跨叶 / 带段界的修订走合并通道，整表结构修订走
 * [ChapterRevisionReplay.TableEdit]，其余按叶落字。导出不画审阅红绿，也不需要实测 delta 修正。
 *
 * 属于排版层（上）：只读章树副本，绝不写回原书 / 书库缓存。
 */
internal object RevisedChapterReplay {

    fun apply(
        tree: MarkupElement,
        revisions: List<TextRevision>,
        layouter: BoxChapterLayouter,
        cssBundle: CssBundle,
        profile: TypographicProfile,
        contentW: Int,
        contentH: Int,
        structure: ChapterStructureCache,
    ): MarkupElement {
        if (revisions.isEmpty()) return tree
        val map = ChapterRevisionMap(revisions)
        val starts = structure.globalCharStarts
        val leaves = structure.leaves
        if (starts.isEmpty() || leaves.isEmpty()) return tree
        val leafPaths = leaves.map { MarkupPaths.nodePath(tree, it) }

        fun leafOfOffset(offset: Int): Int {
            var lo = 0
            var hi = starts.size - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (starts[mid] <= offset) lo = mid else hi = mid - 1
            }
            return lo
        }

        val aOf = HashMap<TextRevision, Int>(map.revisions.size)
        val bOf = HashMap<TextRevision, Int>(map.revisions.size)
        for (r in map.revisions) {
            val a = leafOfOffset(r.charStart)
            aOf[r] = a
            bOf[r] = if (r.originalLength == 0) a else leafOfOffset(r.charEnd - 1)
        }

        // 整表结构修订：整表重建，不能按叶落字。
        val tableEdits = ArrayList<ChapterRevisionReplay.TableEdit>()
        val tableEditIds = HashSet<Long>()
        for (r in map.revisions) {
            if (r.editedBlocks.firstOrNull()?.startsWith("T") != true) continue
            val rows = r.editedBlocks.mapNotNull { TableRowInfo.fromWire(it) }
            var ok = true
            when {
                rows.isEmpty() && r.text.isNotEmpty() -> ok = false
                rows.isNotEmpty() && rows.sumOf { it.textLength } != r.text.length -> ok = false
            }
            val a = aOf.getValue(r)
            val b = bOf.getValue(r)
            val leaf = leaves.getOrNull(a)
            if (!ok || leaf == null || leaf.tag != "tr") {
                tableEditIds += r.id
                continue
            }
            tableEdits += ChapterRevisionReplay.TableEdit(
                firstLeaf = a,
                lastLeaf = b,
                start = r.charStart - starts[a].toInt(),
                endExclusive = r.charEnd - starts[a].toInt(),
                text = r.text,
                rows = rows,
                revisionId = r.id,
                styles = r.styles?.let(InlineMarkup::fromStored),
                rowSources = r.rowSources?.takeIf { it.size == rows.size },
            )
            tableEditIds += r.id
        }

        // 叶内落字时带的块级形态（合并修订随 Merge 走；这里与阅读路径同一口径，
        // 形态记在修订起点那一叶上，真正是否使用由重放决定）。
        val blockOfLeaf = HashMap<Int, BlockKind>(map.revisions.size)
        val needsBlocks = HashMap<TextRevision, Boolean>(map.revisions.size)
        for (r in map.revisions) {
            needsBlocks[r] = aOf.getValue(r) != bOf.getValue(r) ||
                r.text.indexOf(RevisionBlocks.SEPARATOR) >= 0
        }
        val mergeIds = HashSet<Long>()
        val merges = ArrayList<ChapterRevisionReplay.Merge>()
        for (r in map.revisions) {
            if (r.blockKinds.isEmpty()) continue
            val kind = BlockKind.fromWire(r.blockKinds.first()) ?: continue
            blockOfLeaf[aOf.getValue(r)] = kind
        }

        // 叶区间相交的修订归成一组，一次性交给重放；整表修订不参与。
        val grouped = map.revisions.filter { it.id !in tableEditIds }
        val parent = IntArray(grouped.size) { it }
        fun find(i: Int): Int {
            var x = i
            while (parent[x] != x) {
                parent[x] = parent[parent[x]]
                x = parent[x]
            }
            return x
        }
        fun union(i: Int, j: Int) {
            val x = find(i)
            val y = find(j)
            if (x != y) parent[y] = x
        }
        for (i in grouped.indices) {
            for (j in i + 1 until grouped.size) {
                val ri = grouped[i]
                val rj = grouped[j]
                if (aOf.getValue(ri) <= bOf.getValue(rj) && aOf.getValue(rj) <= bOf.getValue(ri)) {
                    union(i, j)
                }
            }
        }
        val groups = LinkedHashMap<Int, MutableList<TextRevision>>()
        for ((i, r) in grouped.withIndex()) {
            groups.getOrPut(find(i)) { ArrayList() }.add(r)
        }
        for (group in groups.values) {
            if (group.none { needsBlocks[it] == true }) continue
            val first = group.minOf { aOf.getValue(it) }
            val last = group.maxOf { bOf.getValue(it) }
            if ((first..last).any {
                    val k = leaves.getOrNull(it)
                    k == null || leafPaths.getOrNull(it) == null || !RevisionBlocks.mergeableLeaf(k)
                }
            ) {
                continue
            }
            for (r in group) {
                val base = starts[first].toInt()
                merges += ChapterRevisionReplay.Merge(
                    firstLeaf = first,
                    lastLeaf = bOf.getValue(r),
                    start = r.charStart - base,
                    endExclusive = r.charEnd - base,
                    text = r.text,
                    revisionId = r.id,
                    styles = r.styles?.let(InlineMarkup::fromStored),
                    kinds = r.blockKinds.takeIf { it.isNotEmpty() }?.map { BlockKind.fromWire(it) },
                )
                mergeIds += r.id
            }
        }

        val rowTargets = HashMap<MarkupElement, TableRowInfo>()
        return layouter.replayRevisions(
            markup = tree,
            cssBundle = cssBundle,
            profile = profile,
            contentW = contentW,
            contentH = contentH,
            structure = structure,
            leafPaths = leafPaths,
            editsForLeaf = { leafIndex, leafStart ->
                val leafEnd = if (leafIndex + 1 < leaves.size) {
                    starts[leafIndex + 1].toInt()
                } else {
                    Int.MAX_VALUE
                }
                val out = ArrayList<LeafTextEditor.Edit>(2)
                for (r in map.revisionsTouching(leafStart, leafEnd)) {
                    if (r.id in mergeIds || r.id in tableEditIds) continue
                    if (r.charEnd > leafEnd) continue
                    out += LeafTextEditor.Edit(
                        start = r.charStart - leafStart,
                        endExclusive = r.charEnd - leafStart,
                        styles = if (r.text.indexOf(RevisionBlocks.SEPARATOR) >= 0) {
                            null
                        } else {
                            r.styles?.let(InlineMarkup::fromStored)
                        },
                        text = r.text.replace(RevisionBlocks.SEPARATOR, '\n'),
                    )
                }
                val leaf = leaves.getOrNull(leafIndex)
                if (leaf != null && leaf.tag == "tr") {
                    val latest = map.revisionsTouching(leafStart, leafEnd)
                        .filter { it.id !in mergeIds && it.id !in tableEditIds }
                        .maxByOrNull { it.id }
                    latest?.editedBlocks
                        ?.firstNotNullOfOrNull { TableRowInfo.fromWire(it) }
                        ?.let { rowTargets[leaf] = it }
                }
                out
            },
            merges = merges,
            blockOfLeaf = { index -> blockOfLeaf[index] },
            tableOfRow = { leaf -> rowTargets[leaf] },
            tableEdits = tableEdits,
        ).root
    }
}
