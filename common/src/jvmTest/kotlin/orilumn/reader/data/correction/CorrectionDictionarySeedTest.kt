package orilumn.reader.data.correction

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import orilumn.reader.data.db.LibraryDb
import orilumn.reader.db.OrilumnDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纠错词典入库：两份随包文本合并去重后落到数据库，候选规则从数据库还原。
 */
class CorrectionDictionarySeedTest {

    private fun freshDb(): LibraryDb {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        OrilumnDb.Schema.create(driver)
        return LibraryDb(OrilumnDb(driver))
    }

    @Test
    fun `bundled and web dictionaries are merged without duplicates`() {
        val entries = CorrectionDictionarySeed.mergedEntries()

        assertTrue(entries.any { it.kind == "word" && it.wrong == "按耐" && it.correct == "按捺" && it.source == "bundled" })
        assertTrue(entries.any { it.kind == "word" && it.wrong == "爱带" && it.correct == "爱戴" && it.source == "web" })
        assertTrue(entries.any { it.kind == "bracket" && it.wrong == "“" && it.correct == "”" && it.source == "bundled" })
        assertTrue(entries.any { it.kind == "bracket" && it.wrong == "‘" && it.correct == "’" && it.source == "bundled" })
        assertEquals(1, entries.count { it.wrong == "甘败下风" && it.correct == "甘拜下风" })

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
        assertTrue(rules.any { it.apply("爱带")?.value == "爱戴" })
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
    fun `new seed entries are added to an already populated database`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        OrilumnDb.Schema.create(driver)
        val db = LibraryDb(OrilumnDb(driver))
        // 模拟老库：弯引号那两行是后来才加进随包表的。
        driver.execute(null, "DELETE FROM correction_dictionary WHERE wrong IN ('“', '‘');", 0)
        assertFalse(db.correctionDictionaryEntries().any { it.wrong == "“" || it.wrong == "‘" })

        CorrectionDictionarySeed.ensureSeeded(db)

        assertTrue(db.correctionDictionaryEntries().any { it.wrong == "“" && it.correct == "”" })
        assertTrue(db.correctionDictionaryEntries().any { it.wrong == "‘" && it.correct == "’" })
    }
}
