package orilumn.reader.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [SystemUiFont] 各设置源解析格式的纯逻辑测试。
 *
 * 读取与校验链路（AWT XSETTINGS / kdeglobals 文件 / gsettings 子进程 / fontconfig）依赖真实桌面
 * 环境，不进单测；解析出的族名能否落到字体文件由 fontconfig 校验兜底（校验不过即回默认）。
 */
class SystemUiFontTest {
    @Test
    fun parsesXsettingsAndGsettingsPangoDescription() {
        // XSETTINGS 的 Gtk/FontName 是 Pango 字体描述；本机 xsettingsd 实测值。
        assertEquals(".萍方-简", SystemUiFont.parsePangoFamily(".萍方-简,  11"))
        // gsettings 去引号后的值：族名 + 字号，无逗号。
        assertEquals(".萍方-简", SystemUiFont.parsePangoFamily(".萍方-简  11"))
        // 多词族名 + 字号。
        assertEquals("Noto Sans CJK SC", SystemUiFont.parsePangoFamily("Noto Sans CJK SC 11"))
        // 样式词不进族名。
        assertEquals("Sans", SystemUiFont.parsePangoFamily("Sans Bold 10"))
    }

    @Test
    fun blankOrMissingReturnsNull() {
        assertNull(SystemUiFont.parsePangoFamily(null))
        assertNull(SystemUiFont.parsePangoFamily(""))
        assertNull(SystemUiFont.parsePangoFamily("   "))
    }

    @Test
    fun parsesKdeglobalsGeneralFont() {
        // KDE 设置：[General] 段的 font= 是 Qt 字体串，族名在首个逗号前；别段的 font= 不算。
        val text = """
            [General]
            font=.萍方-简,11,-1,5,50,0,0,0,0,0
            [ColorEffects:Disabled]
            font=Wrong,10
        """.trimIndent()
        assertEquals(".萍方-简", SystemUiFont.parseKdeglobals(text))
    }

    @Test
    fun kdeglobalsIgnoresMissingSectionOrEmptyValue() {
        // 没有 [General] 段（font= 出现在段外）。
        assertNull(SystemUiFont.parseKdeglobals("font=.萍方-简,11\n"))
        // [General] 之前别段的 font= 不算。
        assertNull(SystemUiFont.parseKdeglobals("[KDE]\nfont=Wrong,10\n"))
        // font= 空值。
        assertNull(SystemUiFont.parseKdeglobals("[General]\nfont=\n"))
    }
}