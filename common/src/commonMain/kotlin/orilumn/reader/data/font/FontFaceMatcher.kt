package orilumn.reader.data.font

import kotlin.math.abs

/**
 * Selects the best [FontFace] of a family for a requested CSS weight + style (pure logic, JVM-testable).
 *
 * One family can hold several weight/style files (e.g. Source Han Sans Regular / Bold / Italic).
 * Selection favours an **exact italic match** first, then the **nearest weight class**; this gives a
 * real Bold/Italic file when one exists and a closest-weight fallback (e.g. Medium for a requested
 * 700) when the exact weight is absent. The caller filters by family beforehand.
 */
object FontFaceMatcher {

    /**
     * @param faces candidate faces of one family (same [FontFace.familyName]).
     * @param weight desired CSS numeric weight (e.g. 400 / 700).
     * @param italic desired style flag.
     * @param width desired OS/2 width class (1..9, 5 = normal). The renderer only emits
     *   `FontWidth.NORMAL`, so a width variant must not occupy the normal-width slot: Skia would
     *   skip it and fall back to a different weight entirely (all CJK weights landing on Bold).
     * @return the best [FontFace], or null when [faces] is empty.
     */
    fun choose(faces: List<FontFace>, weight: Int, italic: Boolean, width: Int = 5): FontFace? {
        if (faces.isEmpty()) return null
        // Prefer faces whose italic flag matches the request; if none match, fall back to all faces.
        val exactStyle = faces.filter { SubfamilyMetric.italic(it.subfamily) == italic }
        val pool = exactStyle.ifEmpty { faces }
        // Nearest weight first; then nearest width (Skia matches width separately, so a Wide/
        // Compact face at the exact weight must NOT take the normal slot from a regular face);
        // then prefer the heavier face; finally the canonical name so two files collapsed to the
        // same CSS weight don't win by DB row order (思源黑体 Normal/Regular、阿里巴巴 Heavy/Black)。
        return pool.minWithOrNull(
            compareBy(
                { abs(it.cssWeight - weight) },
                { abs(it.cssWidthClass - width) },
                { -it.cssWeight },
                { SubfamilyMetric.canonicalRank(it.subfamily) },
            ),
        )
    }
}