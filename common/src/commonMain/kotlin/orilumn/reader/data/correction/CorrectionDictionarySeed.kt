package orilumn.reader.data.correction

import orilumn.reader.data.assets.BundledAssets
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.io.Logger

/**
 * 修订候选词典的种子：把随包易混字词表展开后写进数据库。
 *
 * 词表是 [CorrectionRules] 的文件格式：`group` 展开成多条 `word` 规则，`bracket` 在规则层再扩成
 * 三条候选。每次开库按当前随包词表**整体刷新** `bundled` 来源（旧版误收的 `web` 错别字表一并清掉），
 * 读者以后导入 / 自定义的其他来源词条不会被覆盖。
 */
object CorrectionDictionarySeed {

    private const val SOURCE_BUNDLED = "bundled"

    /** 历史版本随包灌过、现已退役的来源：留着不删会让旧错别字词条继续命中。 */
    private const val LEGACY_SOURCE_WEB = "web"

    /** 随包词表展开去重后的词条（按词表顺序）。 */
    fun bundledEntries(): List<CorrectionDictionaryEntry> {
        val out = ArrayList<CorrectionDictionaryEntry>()
        val seen = HashSet<String>()
        val text = BundledAssets.text(CorrectionRules.FILE_NAME)
        if (text == null) {
            Logger.w(LOG_TAG, "bundled 词表缺失，跳过")
            return out
        }
        for (line in text.lineSequence()) addLine(line, SOURCE_BUNDLED, out, seen)
        return out
    }

    /**
     * 用当前随包词表刷新种子。
     *
     * 不能只在空表时灌：随包词表会增删词条（例如从错别字表改为易混字词表），老用户升级后
     * 既要拿到新条目，也要去掉已经从随包表删除的旧条目。只替换随包来源，读者自己加的词条不动。
     */
    fun ensureSeeded(db: LibraryDb) {
        val entries = bundledEntries()
        db.withDbTransaction {
            db.deleteCorrectionDictionaryBySource(SOURCE_BUNDLED)
            db.deleteCorrectionDictionaryBySource(LEGACY_SOURCE_WEB)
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
        Logger.i(LOG_TAG, "修订候选词典种子 ${entries.size} 条已刷新")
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
