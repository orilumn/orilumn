package orilumn.reader.data.font

/**
 * CSS 通用族关键字（大小写不敏感）——**全仓唯一一份**。
 *
 * 两处消费者，方向都是「数据层被上层依赖」（`engine.css` 读它做族栈解析；`data.settings`
 * 读它识别「主题写进字体槽的通用族」，见 `BookSettings.fromJson`）：
 * 常量放在 `data.font` 而不是 `engine.css`，是为了让设置层不必反向依赖排版层。
 */
val GENERIC_FONT_FAMILIES: Set<String> = setOf("serif", "sans-serif", "monospace", "cursive", "fantasy")

/** 该族名是不是 CSS 通用族关键字（空/空白一律 false）。 */
fun isGenericFontFamily(name: String?): Boolean {
    if (name.isNullOrBlank()) return false
    return name.trim().lowercase() in GENERIC_FONT_FAMILIES
}

/**
 * 按 CSS 族名识别的排印角色：楷体与仿宋（两者共用同一套映射机制，只是槽位不同）。
 *
 * 识别对象是书里写的字体族名，不要求本机装了该字体，也不靠字体文件内部 name 表或字形分类。
 * 规则（见 `docs/楷体字体统一接管方案.md` §2）：
 * - 中文族名含「楷」→ [KAITI]，含「仿宋」→ [FANGSONG]；
 * - 英文族名含 `KaiTi` / `Kaishu` / `Kaisho`，或词等于 `Kai` / 以 `Kai` 结尾 → [KAITI]；
 *   裸 `contains("kai")` 会误伤 `Kaisei` / `Kailasa` / `Kairos`，故按词边界判定；
 * - 英文族名含 `FangSong`（忽略大小写与空格/连字符/下划线/点）→ [FANGSONG]；
 * - 已知例外白名单：`KaiU` / `DFKaiGB`、日式教科书楷书（`Klee One` / `游教科書体` / `クレーOne`）；
 *   仿宋的 `SimFang` / `FandolFang`（不含 `FangSong` 字样的旧别名）。
 */
enum class FontFamilyRole {
    KAITI,
    FANGSONG,
}

/** 不含角色关键词、但已知属于该角色的族名（比较前已转小写并去空白/分隔符）。 */
private val KAITI_ALIASES: Set<String> = setOf(
    "kaiu",
    "dfkaigb",
    "kleeone",
    "游教科書体",
    "游教科書體",
    "クレーone",
)

private val FANGSONG_ALIASES: Set<String> = setOf(
    "simfang",
    "fandolfang",
)

/**
 * 识别 CSS 族名的排印角色；不命中返回 null。空/空白一律 null。
 *
 * 归一化只覆盖字体族名实际会出现的差异：全角 ASCII → 半角、全角空格 → 空格、去首尾空白、
 * 转小写；再同时看原文与去分隔符（空白 / `-` / `_` / `.`）形式。
 */
fun fontFamilyRoleOf(name: String?): FontFamilyRole? {
    if (name.isNullOrBlank()) return null
    val norm = normalizeFontFamilyForMatch(name)
    if (norm.isEmpty()) return null
    if (norm.contains('楷')) return FontFamilyRole.KAITI
    if (norm.contains("仿宋")) return FontFamilyRole.FANGSONG
    val compact = compactFontFamilyName(norm)
    if (compact in KAITI_ALIASES) return FontFamilyRole.KAITI
    if (compact in FANGSONG_ALIASES) return FontFamilyRole.FANGSONG
    if (compact.contains("fangsong")) return FontFamilyRole.FANGSONG
    if (compact.contains("kaiti") || compact.contains("kaishu") || compact.contains("kaisho")) {
        return FontFamilyRole.KAITI
    }
    if (hasKaiWord(norm)) return FontFamilyRole.KAITI
    return null
}

/** 轻量「全半角 + 小写」归一化（commonMain 不依赖 java.text.Normalizer）。 */
private fun normalizeFontFamilyForMatch(raw: String): String {
    val sb = StringBuilder(raw.length)
    for (c in raw) {
        val mapped = when {
            c in '\uFF01'..'\uFF5E' -> (c.code - 0xFEE0).toChar()
            c == '\u3000' -> ' '
            // 常见拉丁变音/长音折成 ASCII（如 `KaiShō` → `kaisho`），其余字符原样保留。
            c in "āáǎà" -> 'a'
            c in "ēéěè" -> 'e'
            c in "īíǐì" -> 'i'
            c in "ōóǒò" -> 'o'
            c in "ūúǔù" -> 'u'
            c in "ĀÁǍÀ" -> 'A'
            c in "ĒÉĚÈ" -> 'E'
            c in "ĪÍǏÌ" -> 'I'
            c in "ŌÓǑÒ" -> 'O'
            c in "ŪÚǓÙ" -> 'U'
            else -> c
        }
        sb.append(mapped)
    }
    return sb.toString().trim().lowercase()
}

/** 去掉空格与 `-` / `_` / `.` 后的紧凑形式（别名与 `FangSong` / `KaiTi` 匹配用）。 */
private fun compactFontFamilyName(norm: String): String {
    val sb = StringBuilder(norm.length)
    for (c in norm) {
        if (c.isWhitespace() || c == '-' || c == '_' || c == '.') continue
        sb.append(c)
    }
    return sb.toString()
}

/**
 * 英文族名里是否有「独立 `kai` 词」或「以 `kai` 结尾的词」（`SimKai` / `DFKai` / `WenKai` /
 * `Kai` 命中；`Kaisei` / `Kailasa` / `Kairos` 不命中）。按 ASCII 字母数字切词，中文等非 ASCII
 * 字符天然作为分隔符。
 */
private fun hasKaiWord(norm: String): Boolean {
    var i = 0
    val n = norm.length
    while (i < n) {
        while (i < n && !isAsciiAlnum(norm[i])) i++
        val start = i
        while (i < n && isAsciiAlnum(norm[i])) i++
        val end = i
        if (end - start >= 3 &&
            norm[end - 3] == 'k' && norm[end - 2] == 'a' && norm[end - 1] == 'i'
        ) {
            return true
        }
    }
    return false
}

private fun isAsciiAlnum(c: Char): Boolean =
    c in 'a'..'z' || c in '0'..'9'
