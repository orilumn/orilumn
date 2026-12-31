package orilumn.reader.data.font

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 按 CSS 族名识别楷体 / 仿宋角色（`docs/楷体字体统一接管方案.md` §2）：
 * 中文含「楷」/「仿宋」；英文按词/归一化匹配；已知别名白名单；不误伤 Kaisei/Kailasa/Kairos/裸 fang。
 */
class FontFamilyRoleTest {

    @Test
    fun `chinese names classify by keyword`() {
        assertEquals(FontFamilyRole.KAITI, fontFamilyRoleOf("楷体"))
        assertEquals(FontFamilyRole.KAITI, fontFamilyRoleOf("方正楷体简体"))
        assertEquals(FontFamilyRole.KAITI, fontFamilyRoleOf("標楷體"))
        assertEquals(FontFamilyRole.KAITI, fontFamilyRoleOf("华文楷体"))
        assertEquals(FontFamilyRole.FANGSONG, fontFamilyRoleOf("仿宋"))
        assertEquals(FontFamilyRole.FANGSONG, fontFamilyRoleOf("仿宋_GB2312"))
        assertEquals(FontFamilyRole.FANGSONG, fontFamilyRoleOf("方正仿宋简体"))
    }

    @Test
    fun `known kaiti english names and forms classify`() {
        listOf(
            "KaiTi", "KaiTi_GB2312", "STKaiti", "Kaiti SC", "Kaiti TC", "Kai",
            "SimKai", "DFKai-SB", "DFKaiGB", "BiauKai", "AR PL UKai CN", "TW-Kai",
            "FZKai-Z03", "HYKaiTi", "LXGW WenKai", "LXGW ZhenKai", "ChillKai",
            "cwTeXKai", "FandolKai", "KaiU", "KaiShu", "KaiShō", "游教科書体", "クレーOne",
        ).forEach { name ->
            assertEquals("expected KaiTi for $name", FontFamilyRole.KAITI, fontFamilyRoleOf(name))
        }
    }

    @Test
    fun `known fangsong english names and aliases classify`() {
        listOf(
            "FangSong", "FangSong_GB2312", "STFangsong", "FZFangSong-Z02",
            "HYFangSong", "cwTeXFangSong", "SimFang", "FandolFang", "Fang Song", "fang-song",
        ).forEach { name ->
            assertEquals("expected FangSong for $name", FontFamilyRole.FANGSONG, fontFamilyRoleOf(name))
        }
    }

    @Test
    fun `unrelated names are not classified`() {
        listOf(
            "Kaisei Decol", "Kailasa", "Kairos", "Fang", "Fangs", "BookFace", "serif",
            "SimSun", "SimHei", "FangZhengSong", "",
        ).forEach { name ->
            assertNull("unexpected role for $name", fontFamilyRoleOf(name))
        }
        assertNull(fontFamilyRoleOf(null))
        assertNull(fontFamilyRoleOf("   "))
    }

    @Test
    fun `fullwidth ascii case and separators are normalized`() {
        assertEquals(FontFamilyRole.KAITI, fontFamilyRoleOf("ＫＡＩＴＩ"))
        assertEquals(FontFamilyRole.KAITI, fontFamilyRoleOf("kaiti-sc"))
        assertEquals(FontFamilyRole.FANGSONG, fontFamilyRoleOf("ＦＡＮＧＳＯＮＧ"))
        assertEquals(FontFamilyRole.FANGSONG, fontFamilyRoleOf("fang_song"))
        assertEquals(FontFamilyRole.KAITI, fontFamilyRoleOf("  KaiTi  "))
    }
}
