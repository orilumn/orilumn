package orilumn.reader.data.correction

/**
 * 数据库里的一行纠错词条（用户层数据，只给修订卡片挑词用）。
 *
 * [kind] 为 `word` / `regex` / `bracket`；[wrong] 是选区整段，[correct] 是提交的文字
 * （bracket 时是右符号，另两条候选由规则层补出）。[source] 记来源是随包表还是网络表，
 * [sortOrder] 保留合并前的词表顺序，决定候选先后。
 */
data class CorrectionDictionaryEntry(
    val kind: String,
    val wrong: String,
    val correct: String,
    val source: String,
    val sortOrder: Long,
)
