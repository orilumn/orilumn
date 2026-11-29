package orilumn.reader.data.correction

import orilumn.reader.data.assets.BundledAssets
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.io.Logger

/**
 * 纠错词典的种子：把随包词表与网络常见错别字表**合并去重**后写进数据库。
 *
 * 两份表都是同一格式（见 [CorrectionRules] 的文件格式说明）：随包表在前、网络表在后，
 * 同一条规则只留第一次出现的；`group` 展开成多条 `word` 规则，`bracket` 在规则层再扩成三条候选。
 * 只在表为空时灌入，读者以后导入 / 自定义的词条不会被覆盖。
 */
object CorrectionDictionarySeed {

    /** 网络常见错别字表文件名（`resources/text/` 下）。 */
    const val WEB_FILE_NAME = "corrections_web.txt"

    private const val SOURCE_BUNDLED = "bundled"
    private const val SOURCE_WEB = "web"

    /** 合并去重后的词条（按词表顺序；随包表优先）。 */
    fun mergedEntries(): List<CorrectionDictionaryEntry> {
        val out = ArrayList<CorrectionDictionaryEntry>()
        val seen = HashSet<String>()
        listOf(
            SOURCE_BUNDLED to BundledAssets.text(CorrectionRules.FILE_NAME),
            SOURCE_WEB to BundledAssets.text(WEB_FILE_NAME),
        ).forEach { (source, text) ->
            if (text == null) {
                Logger.w(LOG_TAG, "$source 词表缺失，跳过")
                return@forEach
            }
            for (line in text.lineSequence()) addLine(line, source, out, seen)
        }
        return out
    }

    /**
     * 把种子并进表里（重复词条直接忽略）。
     *
     * 不能只在空表时灌：随包词表以后再加新条目（例如新增一对括号），老用户升级后也得拿到。
     * 已存在的行不动，读者自己加的词条不会被覆盖。
     */
    fun ensureSeeded(db: LibraryDb) {
        val entries = mergedEntries()
        db.withDbTransaction {
            for (entry in entries) {
                db.insertCorrectionDictionaryEntry(
                    kind = entry.kind,
                    wrong = entry.wrong,
                    correct = entry.correct,
                    source = entry.source,
                    sortOrder = entry.sortOrder,
                )
            }
        }
        Logger.i(LOG_TAG, "纠错词典种子 ${entries.size} 条已并入")
    }

    /** 从数据库词条还原规则；坏正则跳过，不让一条写错拖垮整张词表。 */
    internal fun rules(db: LibraryDb): List<CorrectionRule> {
        val out = ArrayList<CorrectionRule>()
        for (entry in db.correctionDictionaryEntries()) {
            when (entry.kind) {
                KIND_WORD -> out += WordRule(entry.wrong, entry.correct)
                KIND_REGEX -> {
                    val regex = runCatching { Regex(entry.wrong) }.getOrElse {
                        warn("正则无效：${entry.wrong}（${it.message}）")
                        continue
                    }
                    out += RegexRule(regex, entry.correct)
                }
                KIND_BRACKET -> {
                    val regex = runCatching { Regex(bracketPattern(entry.wrong, entry.correct)) }.getOrElse {
                        warn("括号规则无效：${entry.wrong} ${entry.correct}（${it.message}）")
                        continue
                    }
                    out += BracketRule(regex, "“", "”")
                    out += BracketRule(regex, "‘", "’")
                    out += BracketRule(regex, "", "")
                }
                else -> warn("未知规则种类：${entry.kind}")
            }
        }
        return out
    }

    private fun addLine(
        raw: String,
        source: String,
        out: MutableList<CorrectionDictionaryEntry>,
        seen: MutableSet<String>,
    ) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return
        when {
            line.startsWith("group ") -> {
                val words = line.removePrefix("group ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (words.size < 2) {
                    warn("group 至少要两个词：$line")
                    return
                }
                for (a in words) {
                    for (b in words) {
                        if (a != b) add(KIND_WORD, a, b, source, out, seen)
                    }
                }
            }
            line.startsWith("bracket ") -> {
                val parts = line.removePrefix("bracket ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (parts.size != 2) {
                    warn("bracket 要左右两个符号：$line")
                    return
                }
                add(KIND_BRACKET, parts[0], parts[1], source, out, seen)
            }
            else -> {
                val arrow = line.indexOf("=>")
                if (arrow <= 0) {
                    warn("缺少 =>：$line")
                    return
                }
                val left = line.substring(0, arrow).trim()
                val right = line.substring(arrow + 2).trim()
                if (left.isEmpty() || right.isEmpty()) {
                    warn("=> 两侧不能为空：$line")
                    return
                }
                when {
                    left.startsWith("regex ") -> add(KIND_REGEX, left.removePrefix("regex ").trim(), right, source, out, seen)
                    left.startsWith("word ") -> add(KIND_WORD, left.removePrefix("word ").trim(), right, source, out, seen)
                    else -> add(KIND_WORD, left, right, source, out, seen)
                }
            }
        }
    }

    private fun add(
        kind: String,
        wrong: String,
        correct: String,
        source: String,
        out: MutableList<CorrectionDictionaryEntry>,
        seen: MutableSet<String>,
    ) {
        if (wrong.isEmpty() || correct.isEmpty()) return
        val key = "$kind\u0000$wrong\u0000$correct"
        if (!seen.add(key)) return
        out += CorrectionDictionaryEntry(kind, wrong, correct, source, out.size.toLong())
    }

    private const val KIND_WORD = "word"
    private const val KIND_REGEX = "regex"
    private const val KIND_BRACKET = "bracket"
}

private const val LOG_TAG = "Orilumn.CORRECTION.DB"

private fun warn(message: String) = Logger.w(LOG_TAG, "词表已跳过（$message）")
