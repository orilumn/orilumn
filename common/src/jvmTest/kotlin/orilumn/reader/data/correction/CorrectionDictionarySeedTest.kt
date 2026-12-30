package orilumn.reader.data.correction

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.db.OrilumnDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 修订候选词典入库：随包易混字词表展开去重后落到数据库，候选规则从数据库还原；
 * 旧版随包灌入的错别字词条在开库刷新时清掉，读者自定义来源保留。
 */
class CorrectionDictionarySeedTest {

    private fun freshDb(): LibraryDb {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        OrilumnDb.Schema.create(driver)
        return LibraryDb(OrilumnDb(driver))
    }

    @Test
    fun `bundled confusable entries expand without duplicates`() {
        val entries = CorrectionDictionarySeed.bundledEntries()

        assertTrue(entries.any { it.kind == "word" && it.wrong == "必须" && it.correct == "必需" && it.source == "bundled" })
        assertTrue(entries.any { it.kind == "word" && it.wrong == "必需" && it.correct == "必须" && it.source == "bundled" })
        assertTrue(entries.any { it.kind == "regex" && it.correct == "\$1得" && it.source == "bundled" })
        assertTrue(entries.none { it.source == "web" })
        assertTrue(entries.any { it.kind == "bracket" && it.wrong == "“" && it.correct == "”" && it.source == "bundled" })
        assertTrue(entries.any { it.kind == "bracket" && it.wrong == "‘" && it.correct == "’" && it.source == "bundled" })

        val keys = entries.map { "${it.kind}\u0000${it.wrong}\u0000${it.correct}" }
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun `seed is inserted once and rules come back from the database`() {
        val db = freshDb()
        val count = db.correctionDictionaryCount()
        assertTrue("词典条目太少：$count", count > 500)

        CorrectionDictionarySeed.ensureSeeded(db)
        assertEquals(count, db.correctionDictionaryCount())

        val rules = CorrectionDictionarySeed.rules(db)
        assertTrue(rules.any { it.apply("必须")?.value == "必需" })
        assertTrue(rules.any { it.apply("必需")?.value == "必须" })
        assertTrue(rules.any { it.apply("的")?.value == "地" })
        assertTrue(rules.any { it.apply("「你好」")?.value == "“你好”" })
        assertTrue(rules.any { it.apply("“你好”")?.value == "‘你好’" })
        assertTrue(rules.any { it.apply("‘你好’")?.value == "“你好”" })
        val quoted = rules.first { it.apply("「你好」")?.value == "“你好”" }.apply("「你好」")!!
        assertEquals(listOf(0 until 1, 3 until 4), quoted.changedRanges)
        assertTrue(rules.any { it.apply("哎")?.value == "唉" })
        assertTrue(rules.any { it.apply("唉呀")?.value == "哎呀" })
        assertTrue(rules.any { it.apply("唉呦")?.value == "哎呦" })
    }

    @Test
    fun `reseed refreshes bundled entries and drops retired web typo entries`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        OrilumnDb.Schema.create(driver)
        val db = LibraryDb(OrilumnDb(driver))
        // 模拟老库：旧版随包灌入的错别字词条，以及读者自己加的来源。
        db.insertCorrectionDictionaryEntry("word", "爱带", "爱戴", "web", 99999)
        db.insertCorrectionDictionaryEntry("word", "自定义", "自定意", "user", 99998)
        // 旧版曾收过、现已删除的随包词条。
        db.insertCorrectionDictionaryEntry("word", "甘败下风", "甘拜下风", "bundled", 99997)
        // 模拟随包缺了弯引号行，刷新后要补回来。
        driver.execute(null, "DELETE FROM correction_dictionary WHERE wrong IN ('“', '‘');", 0)

        CorrectionDictionarySeed.ensureSeeded(db)

        val entries = db.correctionDictionaryEntries()
        assertFalse(entries.any { it.source == "web" })
        assertFalse(entries.any { it.wrong == "甘败下风" })
        assertTrue(entries.any { it.wrong == "“" && it.correct == "”" })
        assertTrue(entries.any { it.wrong == "‘" && it.correct == "’" })
        assertTrue(entries.any { it.wrong == "自定义" && it.correct == "自定意" && it.source == "user" })
    }
}
