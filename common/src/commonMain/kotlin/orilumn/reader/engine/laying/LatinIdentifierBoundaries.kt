package orilumn.reader.engine.laying

/**
 * 拉丁串内部的**结构性边界**（排版层·下，纯函数）——「复合词只在词素之间断」规则的唯一判据。
 *
 * 供两处共用，避免「代码侧认得的边界」与「散文侧认得的边界」长成两套：
 *
 * - [CodeIdentifierBreakSource]：代码标识符按驼峰 / 英文数字交界给断点；
 * - [EnglishHyphenationSource]：散文里的复合词（`PowerShell`、`fooBar`）要**屏蔽** K-L 在词素
 *   内部的音节点，只留结构性边界上的那一个。用户口径：「`Pow` 后面不能断」——`Pow|er` 是
 *   `Power` 这个词的音节点，而 `Power|Shell` 才是两个词之间的边界。
 *
 * 位置口径：返回值是**串内下标**（`1..length-1`），表示「下标之前的字符 / 下标之后的字符之间」。
 * 连续大写不算边界（`HTTPServer` 的 `TP`、`PS` 都不算），与 [CodeIdentifierBreakSource] 既有行为一致。
 */
internal object LatinIdentifierBoundaries {

    /** 小写或数字 → 大写（驼峰交界），`parse|Config|File`。 */
    fun camel(seg: CharSequence, from: Int = 0, until: Int = seg.length): IntArray {
        val out = IntArray(until - from)
        var count = 0
        for (i in (from + 1) until until) {
            val prev = seg[i - 1]
            val next = seg[i]
            if ((prev in 'a'..'z' || prev.isDigit()) && next in 'A'..'Z') {
                out[count++] = i
            }
        }
        return out.copyOf(count)
    }

    /** 字母 ↔ 数字交界（两个方向都算），`abc|123`、`123|abc`。 */
    fun letterDigit(seg: CharSequence, from: Int = 0, until: Int = seg.length): IntArray {
        val out = IntArray(until - from)
        var count = 0
        for (i in (from + 1) until until) {
            val prev = seg[i - 1]
            val next = seg[i]
            val prevLetter = prev in 'a'..'z' || prev in 'A'..'Z'
            val nextLetter = next in 'a'..'z' || next in 'A'..'Z'
            if ((prevLetter && next.isDigit()) || (prev.isDigit() && nextLetter)) {
                out[count++] = i
            }
        }
        return out.copyOf(count)
    }
}
