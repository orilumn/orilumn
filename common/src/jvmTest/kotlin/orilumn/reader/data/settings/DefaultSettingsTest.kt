package orilumn.reader.data.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 默认设置模板：`settings/defaults.json`（稀疏 [BookSettings]）是私有项默认值的唯一来源。
 * 生效链 全局 → 模板 → 本书：本书 `null` 取模板，显式值压过模板；模板只由
 * [PerBookSettings.saveAsDefault] 写入，[PerBookSettings.persist] 不触碰它。
 */
class DefaultSettingsTest {

    private fun tempDir(): File =
        java.nio.file.Files.createTempDirectory("orilumn-defaults").toFile()

    private fun persist(dir: File) = PerBookSettings(
        ReaderSettingsStore(dir.absolutePath),
        BookSettingsStore(dir.absolutePath),
        DefaultSettingsStore(dir.absolutePath),
    )

    @Test
    fun `saveAsDefault writes private items only and new book inherits template`() {
        val dir = tempDir()
        try {
            val p = persist(dir)
            // 私有项（字号/行距）+ 全局项（亮度）一起改：模板只收私有项。
            p.saveAsDefault(
                ReaderSettings.DEFAULT.copy(fontSize = 22, lineSpacing = 1.6, brightness = 33),
            )
            val template = DefaultSettingsStore(dir.absolutePath).load()
            assertEquals(22, template.fontSize)
            assertEquals(1.6, template.lineSpacing ?: -1.0, 0.001)
            // 全局项不进模板文件。
            assertTrue(!File(dir, "defaults.json").readText().contains("brightness"))
            // 新书（无本书文件）按模板生效。
            val eff = p.effectiveFor(99L)
            assertEquals(22, eff.fontSize)
            assertEquals(1.6, eff.lineSpacing ?: -1.0, 0.001)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `nullable template items inherit for book without override`() {
        val dir = tempDir()
        try {
            val p = persist(dir)
            p.saveAsDefault(
                ReaderSettings.DEFAULT.copy(
                    paragraphSpacing = 0.0,
                    firstLineIndent = 2.0,
                    letterSpacing = 0.5,
                    fontBody = "Noto Serif SC",
                ),
            )
            // 新书（无本书文件）：模板的 nullable 项必须生效，不能被空本书层冲掉。
            val eff = p.effectiveFor(42L)
            assertEquals(0.0, eff.paragraphSpacing ?: -1.0, 0.001)
            assertEquals(2.0, eff.firstLineIndent ?: -1.0, 0.001)
            assertEquals(0.5, eff.letterSpacing ?: -1.0, 0.001)
            assertEquals("Noto Serif SC", eff.fontBody)
            // 本书只显式改段间距，首行缩进/字距仍取模板。
            p.persist(42L, ReaderSettings.DEFAULT.copy(paragraphSpacing = 1.0, firstLineIndent = 2.0, letterSpacing = 0.5, fontBody = "Noto Serif SC"))
            val eff2 = p.effectiveFor(42L)
            assertEquals(1.0, eff2.paragraphSpacing ?: -1.0, 0.001)
            assertEquals(2.0, eff2.firstLineIndent ?: -1.0, 0.001)
            assertEquals(0.5, eff2.letterSpacing ?: -1.0, 0.001)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `existing book null inherits template, explicit value wins`() {
        val dir = tempDir()
        try {
            val p = persist(dir)
            p.saveAsDefault(ReaderSettings.DEFAULT.copy(fontSize = 22, lineSpacing = 1.6))
            // 本书只显式改字号，行距保持模板值（生效值里已含模板）→ 行距取模板。
            p.persist(5L, ReaderSettings.DEFAULT.copy(fontSize = 26, lineSpacing = 1.6))
            val eff = p.effectiveFor(5L)
            assertEquals(26, eff.fontSize)
            assertEquals(1.6, eff.lineSpacing ?: -1.0, 0.001)
            // 本书文件只存相对模板的差异（字号），行距不焊死进本书。
            val overlay = BookSettingsStore(dir.absolutePath).load(5L)
            assertEquals(26, overlay.fontSize)
            assertEquals(null, overlay.lineSpacing)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `persist never touches template`() {
        val dir = tempDir()
        try {
            val p = persist(dir)
            p.saveAsDefault(ReaderSettings.DEFAULT.copy(fontSize = 22))
            p.persist(5L, ReaderSettings.DEFAULT.copy(fontSize = 30))
            assertEquals(22, DefaultSettingsStore(dir.absolutePath).load().fontSize)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `missing template seeds from bundled resource`() {
        val dir = tempDir()
        try {
            val store = DefaultSettingsStore(dir.absolutePath)
            // 首次启动：用户目录没有 defaults.json → 从随包模板播种并落盘。
            val seeded = store.load()
            assertTrue(File(dir, "defaults.json").exists())
            assertEquals(seeded, DefaultSettingsStore(dir.absolutePath).load())
            // 随包模板就是私有项出厂默认：叠到 DEFAULT 上应原样不动。
            assertEquals(ReaderSettings.DEFAULT, ReaderSettings.DEFAULT.applyOverlay(seeded))
            // 播种后新书按模板生效（出厂值）。
            val p = persist(dir)
            assertEquals(ReaderSettings.DEFAULT.fontSize, p.effectiveFor(1L).fontSize)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `legacy factory template upgrades while custom template keeps its flip mode`() {
        val legacy = """
            {
              "layoutTheme": "original",
              "fontSize": 18,
              "fontScale": 51.39,
              "paragraphGap": 100,
              "cjkLatinSpacing": 25.0,
              "marginTop": 100,
              "marginBottom": 60,
              "marginLeft": 50,
              "marginRight": 50,
              "fontBody": "",
              "fontTitle": "",
              "useUserScripts": false,
              "pageAnimationMode": "slide",
              "coverStretch": true,
              "reviewMode": false
            }
        """.trimIndent()
        val dir = tempDir()
        try {
            // 旧出厂模板（页动画 slide）→ 自动换成现行随包模板，走平台默认（桌面无动画）。
            File(dir, "defaults.json").writeText(legacy)
            val upgraded = DefaultSettingsStore(dir.absolutePath).load()
            assertEquals(
                ReaderSettings.DEFAULT.pageAnimationMode,
                ReaderSettings.DEFAULT.applyOverlay(upgraded).pageAnimationMode,
            )
            assertTrue(!File(dir, "defaults.json").readText().contains("pageAnimationMode"))

            // 读者保存过的模板（哪怕含滑动的页动画）原样保留，不得被迁移冲掉。
            val custom = legacy.replace("\"fontSize\": 18", "\"fontSize\": 22")
            File(dir, "defaults.json").writeText(custom)
            val kept = DefaultSettingsStore(dir.absolutePath).load()
            assertEquals("slide", kept.pageAnimationMode)
            assertEquals(22, kept.fontSize)
            assertEquals(custom, File(dir, "defaults.json").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `corrupt template reads empty and is not overwritten`() {
        val dir = tempDir()
        try {
            File(dir, "defaults.json").writeText("{ not json")
            val store = DefaultSettingsStore(dir.absolutePath)
            assertEquals(BookSettings.EMPTY, store.load())
            // 损坏文件保留原样（不静默用随包模板覆盖用户数据）。
            assertEquals("{ not json", File(dir, "defaults.json").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `frozen book keeps its full layout after template changes`() {
        val dir = tempDir()
        try {
            val p = persist(dir)
            p.saveAsDefault(ReaderSettings.DEFAULT.copy(fontSize = 22, lineSpacing = 1.6))
            val paginated = p.effectiveFor(5L)
            p.freezeLayout(5L, paginated)

            val frozen = BookSettingsStore(dir.absolutePath).load(5L)
            assertEquals(true, frozen.layoutFrozen)
            assertEquals(22, frozen.fontSize)
            assertEquals(1.6, frozen.lineSpacing ?: -1.0, 0.001)

            // 别的书改默认模板：已分页的书仍用原来的全套值。
            p.saveAsDefault(ReaderSettings.DEFAULT.copy(fontSize = 30, lineSpacing = 2.0))
            val effective = p.effectiveFor(5L)
            assertEquals(22, effective.fontSize)
            assertEquals(1.6, effective.lineSpacing ?: -1.0, 0.001)
            assertEquals(30, p.effectiveFor(99L).fontSize)
            assertEquals(2.0, p.effectiveFor(99L).lineSpacing ?: -1.0, 0.001)

            // 定死后继续编辑，仍保持全量快照，不被模板稀疏化。
            p.persist(5L, effective.copy(fontSize = 26))
            val edited = p.effectiveFor(5L)
            assertEquals(26, edited.fontSize)
            assertEquals(1.6, edited.lineSpacing ?: -1.0, 0.001)
            assertEquals(true, BookSettingsStore(dir.absolutePath).load(5L).layoutFrozen)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `frozen nullable items stay book-owned instead of following template`() {
        val dir = tempDir()
        try {
            val p = persist(dir)
            p.saveAsDefault(ReaderSettings.DEFAULT.copy(firstLineIndent = 2.0, letterSpacing = 0.5))
            val paginated = p.effectiveFor(5L).copy(firstLineIndent = null, letterSpacing = null)
            p.freezeLayout(5L, paginated)
            p.saveAsDefault(ReaderSettings.DEFAULT.copy(firstLineIndent = 4.0, letterSpacing = 1.0))

            val effective = p.effectiveFor(5L)
            assertEquals(null, effective.firstLineIndent)
            assertEquals(null, effective.letterSpacing)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `freezeLayout ignores invalid ids and is idempotent`() {
        val dir = tempDir()
        try {
            val p = persist(dir)
            p.freezeLayout(null, ReaderSettings.DEFAULT.copy(fontSize = 22))
            p.freezeLayout(-1L, ReaderSettings.DEFAULT.copy(fontSize = 22))
            assertTrue(!File(dir, "books").exists())
            p.freezeLayout(5L, ReaderSettings.DEFAULT.copy(fontSize = 22))
            val first = BookSettingsStore(dir.absolutePath).load(5L)
            // 已定死后第二次调用不覆盖已编辑的新值。
            p.persist(5L, ReaderSettings.DEFAULT.copy(fontSize = 26))
            p.freezeLayout(5L, ReaderSettings.DEFAULT.copy(fontSize = 30))
            val second = BookSettingsStore(dir.absolutePath).load(5L)
            assertEquals(22, first.fontSize)
            assertEquals(26, second.fontSize)
            assertEquals(true, second.layoutFrozen)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `saveAsDefault with preset values deletes template file`() {
        val dir = tempDir()
        try {
            val p = persist(dir)
            p.saveAsDefault(ReaderSettings.DEFAULT.copy(fontSize = 22))
            assertTrue(File(dir, "defaults.json").exists())
            // 全部回到预设 → 模板归一为空 → 文件删除。
            p.saveAsDefault(ReaderSettings.DEFAULT)
            assertTrue(!File(dir, "defaults.json").exists())
            // 删除后下次读重新从随包模板播种（= 恢复出厂默认），不再是空层。
            val reloaded = p.loadTemplate()
            assertEquals(ReaderSettings.DEFAULT, ReaderSettings.DEFAULT.applyOverlay(reloaded))
            assertTrue(File(dir, "defaults.json").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
