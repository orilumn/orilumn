package orilumn.reader.data.font

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FontFaceListSummaryTest {

    private fun imported(
        id: Long,
        family: String = "思源黑体",
        subfamily: String = "",
        weight: Int = 0,
        width: Int = 0,
    ) = FontFace(
        id = id,
        familyName = family,
        displayName = family,
        subfamily = subfamily,
        weightClass = weight,
        widthClass = width,
        source = FontFace.SOURCE_IMPORTED,
        path = "/fonts/$id.ttf",
        lang = "cjk",
    )

    @Test
    fun `同族字重按数值排序且同档只留最常用名`() {
        val faces = listOf(
            imported(1, subfamily = "Bold", weight = 700),
            imported(2, subfamily = "Regular", weight = 400),
            imported(3, subfamily = "Black", weight = 900),
            imported(4, subfamily = "Normal", weight = 400),
        )
        assertEquals("Regular / Bold / Black", faces.weightSummary())
    }

    @Test
    fun `没有字重名时显示默认且斜体排在同数值之后`() {
        val faces = listOf(
            imported(1, subfamily = "Italic", weight = 400),
            imported(2),
        )
        assertEquals("默认 / Italic", faces.weightSummary())
    }

    @Test
    fun `代表面优先常规档再退到首项`() {
        val bold = imported(1, subfamily = "Bold", weight = 700)
        val regular = imported(2, subfamily = "Regular", weight = 400)
        val cond = imported(3, subfamily = "Condensed Regular", weight = 400, width = 3)
        assertEquals(regular, listOf(bold, cond, regular).preferredFace())
        assertEquals(bold, listOf(bold).preferredFace())
        assertNull(emptyList<FontFace>().preferredFace())
    }
}
