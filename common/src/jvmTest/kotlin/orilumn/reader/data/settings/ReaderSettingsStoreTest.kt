package orilumn.reader.data.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Store round-trip tests (regression for the "global settings lost on close" bug):
 * [ReaderSettingsStore.save] used to pass its own `.tmp` path to the atomic writer, so the final
 * `reader.json` was never produced — every global setting (brightness, autoContinue, ...) silently
 * fell back to defaults on the next launch. These tests lock the real on-disk layout:
 * save() must leave a loadable `reader.json` (a leftover `.tmp` is not a saved store).
 */
class ReaderSettingsStoreTest {

    private fun tempDir(): String {
        val dir = File(System.getProperty("java.io.tmpdir"), "orilumn-settings-test-${System.nanoTime()}")
        dir.mkdirs()
        return dir.absolutePath
    }

    @Test
    fun `save then load round-trips global settings via the final file`() {
        val dir = tempDir()
        val store = ReaderSettingsStore(dir)
        val custom = ReaderSettings.DEFAULT.copy(
            brightness = 42,
            brightnessFollowSystem = false,
            brightnessOffset = 7,
            eyeProtectionLevel = 60,
            autoContinue = true,
            pageNum = true,
            scheme = "night",
            noteFont = "NoteFace",
        )
        store.save(custom)

        // The target file must exist after save (the regression wrote only reader.json.tmp).
        assertTrue("reader.json should exist after save", File(dir, "reader.json").exists())
        assertEquals("no leftover .tmp from a successful save", false, File(dir, "reader.json.tmp").exists())

        // A fresh store instance (re-opened "later") must see the persisted global values.
        val reread = ReaderSettingsStore(dir).load()
        assertEquals(custom, reread)
    }

    @Test
    fun `private fields never reach the global file`() {
        // 私有项只写 books/{id}.json：save 时抹回预设，load 时旧档残留键也被抹掉。
        val dir = tempDir()
        val store = ReaderSettingsStore(dir)
        store.save(
            ReaderSettings.DEFAULT.copy(
                fontSize = 24,
                lineSpacing = 1.9,
                fontBody = "BodyFace",
                firstLineIndent = 2.0,
                marginTop = 77,
            ),
        )
        val text = File(dir, "reader.json").readText()
        listOf("fontSize", "lineSpacing", "fontBody", "firstLineIndent", "marginTop").forEach {
            assertFalse("全局文件里不得出现私有键 [$it]", text.contains("\"$it\""))
        }
        val loaded = store.load()
        assertEquals(ReaderSettings.DEFAULT.fontSize, loaded.fontSize)
        assertEquals(ReaderSettings.DEFAULT.fontBody, loaded.fontBody)
        assertEquals(ReaderSettings.DEFAULT.marginTop, loaded.marginTop)
        // 旧档残留：手写一份带私有键的全局文件，load 后私有项仍是预设。
        File(dir, "reader.json").writeText("""{"brightness":30,"fontSize":26,"lineSpacing":2.0,"firstLineIndent":2.0}""")
        val migrated = ReaderSettingsStore(dir).load()
        assertEquals(30, migrated.brightness)
        assertEquals(ReaderSettings.DEFAULT.fontSize, migrated.fontSize)
        assertEquals(ReaderSettings.DEFAULT.lineSpacing, migrated.lineSpacing)
        assertEquals(ReaderSettings.DEFAULT.firstLineIndent, migrated.firstLineIndent)
    }

    @Test
    fun `brightness-and-continue are the global fields lost by the bug`() {
        val dir = tempDir()
        ReaderSettingsStore(dir).save(
            ReaderSettings.DEFAULT.copy(brightness = 33, brightnessFollowSystem = false, autoContinue = true),
        )
        val loaded = ReaderSettingsStore(dir).load()
        assertEquals(33, loaded.brightness)
        assertEquals(false, loaded.brightnessFollowSystem)
        assertEquals(true, loaded.autoContinue)
    }

    @Test
    fun `missing file still falls back to default`() {
        val loaded = ReaderSettingsStore(tempDir()).load()
        assertEquals(ReaderSettings.DEFAULT, loaded)
    }

    @Test
    fun `startup cff stem darkening reader follows saved setting`() {
        val dir = tempDir()
        assertFalse("缺文件按默认关闭", readCffStemDarkeningSetting(dir))
        ReaderSettingsStore(dir).save(ReaderSettings.DEFAULT.copy(cffStemDarkening = true))
        assertTrue(readCffStemDarkeningSetting(dir))
        ReaderSettingsStore(dir).save(ReaderSettings.DEFAULT.copy(cffStemDarkening = false))
        assertFalse(readCffStemDarkeningSetting(dir))
        // 损坏文件一律按默认关闭。
        File(dir, "reader.json").writeText("{broken")
        assertFalse(readCffStemDarkeningSetting(dir))
    }

    @Test
    fun `reset clears the store back to defaults`() {
        val dir = tempDir()
        val store = ReaderSettingsStore(dir)
        store.save(ReaderSettings.DEFAULT.copy(autoContinue = true, brightness = 10))
        assertTrue(File(dir, "reader.json").exists())
        store.reset()
        assertFalse(File(dir, "reader.json").exists())
        assertEquals(ReaderSettings.DEFAULT, ReaderSettingsStore(dir).load())
    }
}