package orilumn.reader.data.correction

import orilumn.reader.data.assets.BundledAssets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纠错词表的匹配口径：整段命中才给候选；同音族互指，定向规则不给反方向。
 */
class CorrectionRulesTest {

    /** 候选的提交文字（点下去写进正文的那份）。 */
    private fun values(selection: String, extraRules: List<String> = emptyList()): List<String> =
        CorrectionRules.candidatesFor(selection, extraRules).map { it.value }

    /** 候选的显示形态（操作栏里看到的那份）。 */
    private fun labels(selection: String, extraRules: List<String> = emptyList()): List<String> =
        CorrectionRules.candidatesFor(selection, extraRules).map { it.label }

    @Test
    fun `bundled dictionary loads from resources`() {
        // 词表是随包资源（不在代码里硬编码）：加载不到时这里会是空表。
        assertEquals(listOf("地", "得"), values("的"))
        assertEquals(listOf("再"), values("在"))
        assertEquals(listOf("其他"), values("其它"))
    }

    @Test
    fun `group is symmetric and directional rule stays one-way`() {
        assertEquals(listOf("的", "得"), values("地"))
        // 随包表是易混字词，两边都成立：选中任一个都给另一个。
        assertEquals(listOf("必需"), values("必须"))
        assertEquals(listOf("必须"), values("必需"))
        assertEquals(listOf("其他"), values("其它"))
        // 定向规则仍只认错写那一侧：正确写法不该反过来推荐错写（留给自定义 / 导入词条）。
        val directional = listOf("word 按耐 => 按捺")
        assertTrue(values("按捺", directional).isEmpty())
        assertEquals(listOf("按捺"), values("按耐", directional))
    }

    @Test
    fun `ai interjections are symmetric confusables`() {
        assertEquals(listOf("唉"), values("哎"))
        assertEquals(listOf("哎"), values("唉"))
        assertEquals(listOf("哎呀"), values("唉呀"))
        assertEquals(listOf("唉呀"), values("哎呀"))
        assertEquals(listOf("哎呦"), values("唉呦"))
        assertEquals(listOf("唉呦"), values("哎呦"))
    }

    @Test
    fun `bracket gives quote variants and bare text`() {
        val expected = listOf("“你好”", "‘你好’", "你好")
        assertEquals(expected, values("「你好」"))
        assertEquals(expected, values("『你好』"))
        assertEquals(expected, values("【你好】"))
        assertEquals(expected, values("\"你好\""))
        // 中文弯引号也能当来源；与选区相同的那条会被自动去掉。
        assertEquals(listOf("‘你好’", "你好"), values("“你好”"))
        assertEquals(listOf("“你好”", "你好"), values("‘你好’"))
        // 短内容原样显示：三条候选一眼能看出换成了哪种引号。
        assertEquals(expected, labels("「你好」"))
    }

    @Test
    fun `only rewritten characters are marked as changed`() {
        // 字面量整词替换：整段都是改后。
        assertEquals(listOf(0 until 1), CorrectionRules.candidatesFor("的").first().changedRanges)
        // 正则只换了首尾，中间捕获组照搬：只有首尾上绿。
        val regex = CorrectionRules.candidatesFor("123", listOf("regex ([0-9]+) => 第\$1页")).single()
        assertEquals("第123页", regex.value)
        assertEquals(listOf(0 until 1, 4 until 5), regex.changedRanges)
        assertEquals(regex.changedRanges, regex.collapsedChangedRanges)
    }

    @Test
    fun `bracket candidate keeps content black even when collapsed`() {
        val quoted = CorrectionRules.candidatesFor("「你好」").first()
        assertEquals("“你好”", quoted.value)
        assertEquals(listOf(0 until 1, 3 until 4), quoted.changedRanges)
        assertEquals(listOf(0 until 1, 3 until 4), quoted.collapsedChangedRanges)
        // 去引号那条只剩原文内容，全文都不用改，自然全黑。
        val bare = CorrectionRules.candidatesFor("「你好」").last()
        assertEquals("你好", bare.value)
        assertTrue(bare.changedRanges.isEmpty())
        assertTrue(bare.collapsedChangedRanges.isEmpty())
    }

    @Test
    fun `bracket keeps full label and offers collapsed label`() {
        val selection = "「这是一段很长的内容」"
        val candidates = CorrectionRules.candidatesFor(selection)
        assertEquals(
            listOf("“这是一段很长的内容”", "‘这是一段很长的内容’", "这是一段很长的内容"),
            candidates.map { it.value },
        )
        // 完整显示形态就是提交的文字；内容超过 5 字时收起形态只预览前 3 字加省略号。
        assertEquals(candidates.map { it.value }, candidates.map { it.label })
        assertEquals(
            listOf("\u201c这是一\u2026\u2026\u201d", "\u2018这是一\u2026\u2026\u2019", "这是一\u2026\u2026"),
            candidates.map { it.collapsedLabel },
        )
        // 收起后只有引号是改后部分：首引号在 0、尾引号在收起文字末位。
        assertEquals(listOf(0 until 1, 6 until 7), candidates.first().collapsedChangedRanges)
        assertTrue(candidates.last().collapsedChangedRanges.isEmpty())
        // 5 字及以下不收起：收起形态与完整形态相同（省略号占 2 字，4 字收起反而更长）。
        assertEquals(
            listOf("“甲乙丙丁戊”", "‘甲乙丙丁戊’", "甲乙丙丁戊"),
            CorrectionRules.candidatesFor("「甲乙丙丁戊」").map { it.collapsedLabel },
        )
        // 6 字才收起：预览前 3 字加省略号。
        assertEquals(
            listOf("“甲乙丙……”", "‘甲乙丙……’", "甲乙丙……"),
            CorrectionRules.candidatesFor("「甲乙丙丁戊己」").map { it.collapsedLabel },
        )
    }

    @Test
    fun `preview never splits a run of repeated punctuation`() {
        // 切到 `……` 的一半：补全整串、不补第二个省略号。
        assertEquals(
            listOf("“原来……”", "‘原来……’", "原来……"),
            CorrectionRules.candidatesFor("「原来……如此……」").map { it.collapsedLabel },
        )
        // 预览已含整串 `……`：同样不补第二个。
        assertEquals(
            listOf("“甲……”", "‘甲……’", "甲……"),
            CorrectionRules.candidatesFor("「甲……乙丙丁」").map { it.collapsedLabel },
        )
        // 破折号切到一半：补全整串，再补省略号。
        assertEquals(
            listOf("“甲乙——……”", "‘甲乙——……’", "甲乙——……"),
            CorrectionRules.candidatesFor("「甲乙——丙丁戊」").map { it.collapsedLabel },
        )
        // ASCII 省略号 `...` 切到一半：补全整串、不补第二个。
        assertEquals(
            listOf("“甲乙...”", "‘甲乙...’", "甲乙..."),
            CorrectionRules.candidatesFor("「甲乙...丙丁戊」").map { it.collapsedLabel },
        )
        // 提交的仍是完整文字。
        assertEquals(
            listOf("“原来……如此……”", "‘原来……如此……’", "原来……如此……"),
            CorrectionRules.candidatesFor("「原来……如此……」").map { it.value },
        )
    }

    @Test
    fun `bracket handles regex metacharacters`() {
        assertEquals(
            listOf("“甲”", "‘甲’", "甲"),
            values("[甲]", listOf("bracket [ ]")),
        )
        assertEquals(
            listOf("“甲”", "‘甲’", "甲"),
            values("(甲)", listOf("bracket ( )")),
        )
    }

    @Test
    fun `short word ending with de di de swaps only the last character`() {
        assertEquals(listOf("慢慢的", "慢慢得"), values("慢慢地"))
        assertEquals(listOf("慢慢地", "慢慢得"), values("慢慢的"))
        assertEquals(listOf("慢慢的", "慢慢地"), values("慢慢得"))

        // 前面 0~4 个汉字都命中（单字也算）；5 个汉字或混入非汉字不给候选。
        assertEquals(listOf("地", "得"), values("的"))
        assertEquals(listOf("的", "得"), values("地"))
        assertEquals(listOf("的", "地"), values("得"))
        assertEquals(listOf("好地", "好得"), values("好的"))
        assertEquals(listOf("一二三四地", "一二三四得"), values("一二三四的"))
        assertTrue(values("一二三四五的").isEmpty())
        assertTrue(values("abc的").isEmpty())
        assertTrue(values("一2的").isEmpty())

        // 只把结尾那个字标绿，前面的词保持原样（黑色）。
        val candidates = CorrectionRules.candidatesFor("慢慢地")
        assertEquals(listOf(2 until 3), candidates.first().changedRanges)
        assertEquals(listOf(2 until 3), candidates.last().changedRanges)
        assertEquals(listOf(0 until 1), CorrectionRules.candidatesFor("的").first().changedRanges)
    }

    @Test
    fun `whole selection only`() {
        assertTrue(values("").isEmpty())
        assertTrue(values("「你好」。").isEmpty())
        assertTrue(values("你好").isEmpty())
        assertTrue(values("的的。").isEmpty())
        assertTrue(values("地 得").isEmpty())
    }

    @Test
    fun `extra rules are appended after bundled ones`() {
        val extra = listOf("word 的 => 底", "regex (.)(.) => \$2\$1")
        assertEquals(listOf("地", "得", "底"), values("的", extra))
        assertEquals(listOf("乙甲"), values("甲乙", extra))
    }

    @Test
    fun `bad lines are skipped without killing the table`() {
        val rules = parseRules(
            listOf(
                "regex ([ => x", // 无效正则
                "随便一行没有箭头",
                "group 只有一个词",
                "word 甲 => 乙",
                "# 注释",
                "",
            ),
        )
        assertEquals(1, rules.size)
        assertEquals("乙", rules[0].apply("甲")?.value)
    }

    @Test
    fun `replacement expands groups and keeps unknown references`() {
        val match = Regex("(.+)/(.+)").matchEntire("甲/乙")!!
        assertEquals("乙-甲 \$ 甲", expandReplacement("\$2-\$1 \$\$ \${1}", match))
        assertEquals("\$9", expandReplacement("\$9", match))
        assertEquals("\$x", expandReplacement("\$x", match))
    }

    @Test
    fun `bundled rules never map a word to itself`() {
        val text = BundledAssets.text(CorrectionRules.FILE_NAME)
        assertTrue("缺少随包词表 ${CorrectionRules.FILE_NAME}", text != null)
        val rules = parseRules(text!!.lineSequence().toList())
        assertTrue("随包词表解析为空", rules.isNotEmpty())
        for (rule in rules) {
            if (rule is WordRule) {
                assertTrue("词表里不该有 ${rule.word} => ${rule.replacement}", rule.word != rule.replacement)
            }
        }
    }
}
