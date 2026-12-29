package orilumn.reader.engine.css

import kotlinx.serialization.Serializable
import orilumn.reader.data.font.GENERIC_FONT_FAMILIES
import kotlin.math.roundToInt

/**
 * CSS value parsing shared by the cascade/compute layer (pure JVM, unit-testable).
 *
 * Lengths are kept as a small tagged model so they can be resolved against the right context:
 * `em`/`%` for font-size resolve against the **parent** font-size, while for other properties they
 * resolve against the **element's own** font-size; `rem` always resolves against the root font-size.
 * Resolving is done by [StyleComputer], which owns the font-size context ([Length.resolve]).
 */
sealed class Length {
    /** Absolute px. */
    data class Px(val value: Float) : Length()

    /** Multiple of a font-size (contextual), e.g. `1.5em`. */
    data class Em(val value: Float) : Length()

    /** Multiple of the root font-size, e.g. `1.2rem`. */
    data class Rem(val value: Float) : Length()

    /** Percentage, e.g. `80%`. */
    data class Percent(val value: Float) : Length()
}

/**
 * Parses a CSS length token into a [Length]; null when it is not a length (e.g. keywords like
 * `auto`/`inherit` are handled by callers first when relevant). Supports px (int/float), em, rem,
 * %, and unitless (treated as px).
 */
fun parseLength(value: String): Length? {
    val v = value.trim().lowercase()
    if (v.isEmpty()) return null
    return when {
        v.endsWith("px") -> v.removeSuffix("px").trim().toFloatOrNull()?.let { Length.Px(it) }
        // NB: "rem" must be checked before "em" — "1rem" also ends with "em".
        v.endsWith("rem") -> v.removeSuffix("rem").trim().toFloatOrNull()?.let { Length.Rem(it) }
        v.endsWith("em") -> v.removeSuffix("em").trim().toFloatOrNull()?.let { Length.Em(it) }
        v.endsWith("%") -> v.removeSuffix("%").trim().toFloatOrNull()?.let { Length.Percent(it) }
        else -> v.toFloatOrNull()?.let { Length.Px(it) } // unitless ≈ px (simplest zero-length approximation)
    }
}

/**
 * Converts a [Length] to absolute px given the element's font-size ([elementFontPx]), the parent
 * font-size ([parentFontPx]) and the root font-size ([rootFontPx]). `em`/`%` use [elementFontPx];
 * only callers resolving font-size itself pass a context where em/% map to [parentFontPx] instead.
 *
 * [pxScale] 是 **CSS px → 画布物理 px** 的倍率（= 设备密度；见 `TypographicProfile.density`）。
 * CSS px 是**参考像素**（浏览器里 1 CSS px = 1 dp），本引擎的坐标系是物理像素 ⇒ 书里的
 * `px` 长度必须随设备密度放大，否则 2x/3x 屏上 30px 的方块只有 15dp/10dp，相对正文（18dp）
 * 明显偏小 —— 与浏览器/Calibre 的观感不一致。`em`/`rem`/`%` 已经以（同样按密度放大的）
 * 字号/包含块为基准，故只缩放 `px`（含无单位数值）。
 */
fun Length.resolve(
    elementFontPx: Float,
    parentFontPx: Float,
    rootFontPx: Float,
    pxScale: Float = 1f,
): Float = when (this) {
    is Length.Px -> value * pxScale
    is Length.Em -> value * elementFontPx
    is Length.Percent -> value / 100f * elementFontPx
    is Length.Rem -> value * rootFontPx
}

/**
 * One explicitly-colored span inside a shaped leaf text ([start], [endExclusive) index into the
 * exact string the leaf fed the breaker, e.g. [NormalFlowLayout.leafText]). Only spans carrying an
 * author/UA color are listed — unlisted chars paint with the theme ink. Draw-time ink stamping
 * ([DrawLine.inkColor]) never touches these runs.
 *
 * Coordinates are full-text (same space as the leaf text); the drawer clips them to each line range.
 */
@Serializable
data class ColorRun(
    val start: Int,
    val endExclusive: Int,
    /** Packed ARGB Int. */
    val argb: Int,
)

/**
 * One run with a distinct face inside a shaped leaf text ([start], [endExclusive) index into the
 * exact string the leaf fed the breaker, e.g. [orilumn.reader.engine.laying.NormalFlowLayout.leafText]).
 * Carries the run element's computed font — the CSS `font-family` stack in author order, the owning
 * tag (generic-keyword / `code`-like pairing), numeric weight, italic flag and resolved monospace
 * flag — everything the skia paragraph needs to shape that substring under its own face (browser
 * inline-run semantics: `<code>`/`<kbd>` inside prose resolves monospace, `<strong>`/`<em>` bold /
 * italic, because it is exactly what the UA sheet declares and the cascade computed).
 *
 * [fontSizePx] is the run element's **computed** font size (its whole inline size — `font-size`
 * propagates via the cascade/inheritance into this value, e.g. the UA's `sub,sup{font-size:.7em}`
 * / `small{.8em}` / `big{1.2em}` and any author `span{font-size:…}`). The skia paragraph shapes the
 * run substring at this size, matching a browser's inline run. `0f` means "unset — resolve against
 * the leaf's own base font size" (kept for run-less call sites / test fixtures).
 *
 * Only substrings whose face **or font size** differs from the leaf's base face/size get a run;
 * uniform leaves emit no runs (zero run overhead, byte-identical to the base single-style path).
 * Coordinates are full-text (same space as the leaf text); the breaker shapes them and the drawer
 * clips per line.
 */
@Serializable
data class FontRun(
    val start: Int,
    val endExclusive: Int,
    val families: List<String>,
    val tag: String?,
    val weight: Int,
    val italic: Boolean,
    val monospace: Boolean,
    /** Computed CSS font-size (px); 0 = unset, resolve against the leaf base size. */
    val fontSizePx: Float = 0f,
) {
    /** The px to shape at: own size when set (> 0), else the caller's base leaf size. */
    fun fontPxOr(basePx: Float): Float = if (fontSizePx > 0f) fontSizePx else basePx
}

/**
 * Parses a #AARRGGBB/#RRGGBB hex (the [parseCssColor] output shape) into a packed ARGB Int.
 * Null on malformed input — callers drop the run and fall back to theme ink, never crash layout.
 */
fun cssHexToArgb(hex: String): Int? = runCatching {
    val h = hex.trim().removePrefix("#")
    val aarrggbb = when (h.length) {
        6 -> "ff" + h
        8 -> h
        else -> return null
    }
    if (!aarrggbb.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
    val v = aarrggbb.toLong(16)
    (v and 0xFFFFFFFFL).toInt()
}.getOrNull()

/**
 * Parses a CSS color into **8-digit ARGB hex** like `"#ff0000ff"` (Android Color.parseColor native
 * format: `#AARRGGBB`). Returns null when the color cannot be parsed OR resolves to full transparency.
 *
 * Supported input forms:
 *   - `#rgb` / `#rrggbb` / `#rrggbbaa` hex notations (alpha defaults to 1.0 for 3/6-digit forms)
 *   - all 148 CSS named colors (CSS Color 4, incl. rebeccapurple)
 *   - `rgb(r, g, b)` / `rgba(r, g, b, a)` — channels 0–255 or 0%–100%, alpha 0–1 or 0%–100%
 *   - `hsl(h, s%, l%)` / `hsla(h, s%, l%, a)` — hue 0–360
 *   - `transparent` → null
 *
 * Returning `#AARRGGBB` lets every consumer (background fill, border stroke, text color) pipe the
 * result straight into [android.graphics.Color.parseColor], which understands that format natively.
 */
fun parseCssColor(value: String): String? {
    val v = value.trim().lowercase()
    if (v.isEmpty()) return null

    // transparent → no color (CSS: transparent is equivalent to rgba(0,0,0,0))
    if (v == "transparent") return null

    // Hex: #rgb, #rrggbb, #rrggbbaa
    if (v.startsWith("#")) {
        val hex = v.substring(1)
        return when (hex.length) {
            3 -> {
                val r = hex[0].digitToIntOrNull(16)?.times(17) ?: return null
                val g = hex[1].digitToIntOrNull(16)?.times(17) ?: return null
                val b = hex[2].digitToIntOrNull(16)?.times(17) ?: return null
                "#ff%02x%02x%02x".format(r, g, b)
            }
            6 -> if (hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) "#ff$hex" else null
            8 -> { // #rrggbbaa
                if (!hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
                val rgb = hex.substring(0, 6)
                val a = hex.substring(6, 8)
                if (a == "00") null
                else "#$a$rgb"
            }
            else -> null
        }
    }

    // rgb() / rgba() — range 0–255 or 0%–100%
    if (v.startsWith("rgb")) {
        val inner = v.removePrefix("rgba").removePrefix("rgb").trim()
        if (!inner.startsWith("(") || !inner.endsWith(")")) return null
        val args = inner.substring(1, inner.length - 1).split(',')
        if (args.size !in 3..4) return null
        val r = parseChannel(args[0].trim(), 255) ?: return null
        val g = parseChannel(args[1].trim(), 255) ?: return null
        val b = parseChannel(args[2].trim(), 255) ?: return null
        val a = if (args.size == 4) parseAlpha(args[3].trim()) else 1f
        if (a <= 0f) return null // fully transparent → no color
        val ai = (a.coerceIn(0f, 1f) * 255f).roundToInt()
        return "#%02x%02x%02x%02x".format(ai, r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
    }

    // hsl() / hsla() — hue 0–360, sat/light 0%–100%
    if (v.startsWith("hsl")) {
        val inner = v.removePrefix("hsla").removePrefix("hsl").trim()
        if (!inner.startsWith("(") || !inner.endsWith(")")) return null
        val args = inner.substring(1, inner.length - 1).split(',')
        if (args.size !in 3..4) return null
        val h = args[0].trim().toFloatOrNull() ?: return null
        val s = args[1].trim().removeSuffix("%").toFloatOrNull()?.coerceIn(0f, 100f) ?: return null
        val l = args[2].trim().removeSuffix("%").toFloatOrNull()?.coerceIn(0f, 100f) ?: return null
        val a = if (args.size == 4) parseAlpha(args[3].trim()) else 1f
        if (a <= 0f) return null
        val ai = (a.coerceIn(0f, 1f) * 255f).roundToInt()
        val (r, g, b) = hslToRgb(h.coerceIn(0f, 360f), s / 100f, l / 100f)
        return "#%02x%02x%02x%02x".format(ai, r, g, b)
    }

    // Named colors — full alpha
    return NAMED_COLORS[v]?.let { "#ff$it" }
}

/** Parses an rgb() channel: plain number (clamped to 0..255) or percentage (0%..100%). */
private fun parseChannel(raw: String, max: Int): Int? {
    return if (raw.endsWith("%")) {
        val pct = raw.removeSuffix("%").toFloatOrNull() ?: return null
        (pct / 100f * max).roundToInt()
    } else {
        raw.toFloatOrNull()?.roundToInt()
    }
}

/** Parses an alpha value: plain number 0..1 or percentage 0%..100%. */
private fun parseAlpha(raw: String): Float {
    return if (raw.endsWith("%")) {
        (raw.removeSuffix("%").toFloatOrNull() ?: 0f) / 100f
    } else {
        raw.toFloatOrNull() ?: 1f
    }
}

/** Converts HSL to RGB (output 0..255 integer channels). */
private fun hslToRgb(h: Float, s: Float, l: Float): Triple<Int, Int, Int> {
    val c = (1f - kotlin.math.abs(2f * l - 1f)) * s
    val hh = h / 60f
    val x = c * (1f - kotlin.math.abs(hh % 2f - 1f))
    val (r1, g1, b1) = when {
        hh < 1f -> Triple(c, x, 0f)
        hh < 2f -> Triple(x, c, 0f)
        hh < 3f -> Triple(0f, c, x)
        hh < 4f -> Triple(0f, x, c)
        hh < 5f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    val m = l - c / 2f
    return Triple(
        ((r1 + m) * 255f).roundToInt().coerceIn(0, 255),
        ((g1 + m) * 255f).roundToInt().coerceIn(0, 255),
        ((b1 + m) * 255f).roundToInt().coerceIn(0, 255),
    )
}

/** All 148 CSS named colors (CSS Color 4) → 6-digit hex. */
private val NAMED_COLORS: Map<String, String> = mapOf(
    "aliceblue" to "f0f8ff", "antiquewhite" to "faebd7", "aqua" to "00ffff",
    "aquamarine" to "7fffd4", "azure" to "f0ffff", "beige" to "f5f5dc",
    "bisque" to "ffe4c4", "black" to "000000", "blanchedalmond" to "ffebcd",
    "blue" to "0000ff", "blueviolet" to "8a2be2", "brown" to "a52a2a",
    "burlywood" to "deb887", "cadetblue" to "5f9ea0", "chartreuse" to "7fff00",
    "chocolate" to "d2691e", "coral" to "ff7f50", "cornflowerblue" to "6495ed",
    "cornsilk" to "fff8dc", "crimson" to "dc143c", "cyan" to "00ffff",
    "darkblue" to "00008b", "darkcyan" to "008b8b", "darkgoldenrod" to "b8860b",
    "darkgray" to "a9a9a9", "darkgreen" to "006400", "darkgrey" to "a9a9a9",
    "darkkhaki" to "bdb76b", "darkmagenta" to "8b008b", "darkolivegreen" to "556b2f",
    "darkorange" to "ff8c00", "darkorchid" to "9932cc", "darkred" to "8b0000",
    "darksalmon" to "e9967a", "darkseagreen" to "8fbc8f", "darkslateblue" to "483d8b",
    "darkslategray" to "2f4f4f", "darkslategrey" to "2f4f4f", "darkturquoise" to "00ced1",
    "darkviolet" to "9400d3", "deeppink" to "ff1493", "deepskyblue" to "00bfff",
    "dimgray" to "696969", "dimgrey" to "696969", "dodgerblue" to "1e90ff",
    "firebrick" to "b22222", "floralwhite" to "fffaf0", "forestgreen" to "228b22",
    "fuchsia" to "ff00ff", "gainsboro" to "dcdcdc", "ghostwhite" to "f8f8ff",
    "gold" to "ffd700", "goldenrod" to "daa520", "gray" to "808080",
    "green" to "008000", "greenyellow" to "adff2f", "grey" to "808080",
    "honeydew" to "f0fff0", "hotpink" to "ff69b4", "indianred" to "cd5c5c",
    "indigo" to "4b0082", "ivory" to "fffff0", "khaki" to "f0e68c",
    "lavender" to "e6e6fa", "lavenderblush" to "fff0f5", "lawngreen" to "7cfc00",
    "lemonchiffon" to "fffacd", "lightblue" to "add8e6", "lightcoral" to "f08080",
    "lightcyan" to "e0ffff", "lightgoldenrodyellow" to "fafad2", "lightgray" to "d3d3d3",
    "lightgreen" to "90ee90", "lightgrey" to "d3d3d3", "lightpink" to "ffb6c1",
    "lightsalmon" to "ffa07a", "lightseagreen" to "20b2aa", "lightskyblue" to "87cefa",
    "lightslategray" to "778899", "lightslategrey" to "778899", "lightsteelblue" to "b0c4de",
    "lightyellow" to "ffffe0", "lime" to "00ff00", "limegreen" to "32cd32",
    "linen" to "faf0e6", "magenta" to "ff00ff", "maroon" to "800000",
    "mediumaquamarine" to "66cdaa", "mediumblue" to "0000cd", "mediumorchid" to "ba55d3",
    "mediumpurple" to "9370db", "mediumseagreen" to "3cb371", "mediumslateblue" to "7b68ee",
    "mediumspringgreen" to "00fa9a", "mediumturquoise" to "48d1cc", "mediumvioletred" to "c71585",
    "midnightblue" to "191970", "mintcream" to "f5fffa", "mistyrose" to "ffe4e1",
    "moccasin" to "ffe4b5", "navajowhite" to "ffdead", "navy" to "000080",
    "oldlace" to "fdf5e6", "olive" to "808000", "olivedrab" to "6b8e23",
    "orange" to "ffa500", "orangered" to "ff4500", "orchid" to "da70d6",
    "palegoldenrod" to "eee8aa", "palegreen" to "98fb98", "paleturquoise" to "afeeee",
    "palevioletred" to "db7093", "papayawhip" to "ffefd5", "peachpuff" to "ffdab9",
    "peru" to "cd853f", "pink" to "ffc0cb", "plum" to "dda0dd",
    "powderblue" to "b0e0e6", "purple" to "800080", "rebeccapurple" to "663399",
    "red" to "ff0000", "rosybrown" to "bc8f8f", "royalblue" to "4169e1",
    "saddlebrown" to "8b4513", "salmon" to "fa8072", "sandybrown" to "f4a460",
    "seagreen" to "2e8b57", "seashell" to "fff5ee", "sienna" to "a0522d",
    "silver" to "c0c0c0", "skyblue" to "87ceeb", "slateblue" to "6a5acd",
    "slategray" to "708090", "slategrey" to "708090", "snow" to "fffafa",
    "springgreen" to "00ff7f", "steelblue" to "4682b4", "tan" to "d2b48c",
    "teal" to "008080", "thistle" to "d8bfd8", "tomato" to "ff6347",
    "turquoise" to "40e0d0", "violet" to "ee82ee", "wheat" to "f5deb3",
    "white" to "ffffff", "whitesmoke" to "f5f5f5", "yellow" to "ffff00",
    "yellowgreen" to "9acd32",
)

/** Parses font-weight into a bold flag; null when unrecognized. */
fun parseFontWeightBold(value: String): Boolean? = when (value.trim().lowercase()) {
    "bold", "bolder", "600", "700", "800", "900" -> true
    "normal", "lighter", "400", "300", "200", "100", "500" -> false
    else -> value.trim().toIntOrNull()?.let { it >= 600 } ?: null
}

/** Parses font-weight into a numeric CSS weight (100–900); null when unrecognized. */
fun parseFontWeight(value: String): Int? = when (val v = value.trim().lowercase()) {
    "normal" -> 400
    "bold" -> 700
    "bolder" -> 700
    "lighter" -> 300
    else -> v.toIntOrNull()?.let { it.coerceIn(100, 900) }
}

/** Extracts the leading family list from a `font-family` value; null when empty. A concrete family
 *  wins when present ("Times New Roman"), otherwise a single generic keyword is passed through
 *  ("serif", "sans-serif", "monospace", …) so reader theme sheets (传统/现代) can resolve to a real
 *  platform face — Android `Typeface.create("serif"|"sans-serif"|…)` and the Skia paragraph factory
 *  both recognize the generic names. */
fun parseFontFamily(value: String): String? {
    val families = parseFontFamilyList(value)
    return families.firstOrNull { it.lowercase() !in GENERIC_FONT_FAMILIES } ?: families.firstOrNull()
}

/**
 * Parses a `font-family` value into its full ordered stack (quotes stripped, empties dropped,
 * generic keywords kept in place). The whole stack — not just the first name — must reach the
 * font pairing so it can walk down to the `serif`/`sans-serif` fallback instead of dying on an
 * uninstalled first name (e.g. `"思源宋体 VF", …, serif` on a device without that exact family).
 */
fun parseFontFamilyList(value: String): List<String> =
    value.split(',').map { it.trim().trim('\'').trim('"') }.filter { it.isNotEmpty() }

/** Parses font-style; null when unrecognized. */
fun parseFontStyleItalic(value: String): Boolean? = when (value.trim().lowercase()) {
    "italic", "oblique" -> true
    "normal" -> false
    else -> null
}

/** Parses a line-height into a unitless ratio; null when unrecognized (px → ratio relative to [elementFontPx]). */
fun parseLineHeight(value: String, elementFontPx: Float, pxScale: Float = 1f): Float? {
    val plain = value.trim().toFloatOrNull()
    if (plain != null) return if (plain > 0f) plain else null // "1.5" → 1.5x
    val len = parseLength(value) ?: return null
    val px = len.resolve(elementFontPx, elementFontPx, elementFontPx, pxScale)
    return if (px > 0f) px / elementFontPx else null
}