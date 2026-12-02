package orilumn.reader.data.font

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 同族字重纠正单测：核心是「只纠正确有旁证的矛盾」，别把中文字体「每档都叫 Regular」
 * 的正常数据误改成同一档。
 */
class FontWeightNormalizerTest {

    private fun face(
        id: Long,
        subfamily: String,
        weight: Int,
        family: String = "TestFam",
        source: String = FontFace.SOURCE_IMPORTED,
        width: Int = 5,
        path: String? = "/fonts/$id.ttf",
    ) = FontFace(
        id = id,
        familyName = family,
        displayName = "$family-$subfamily",
        subfamily = subfamily,
        weightClass = weight,
        widthClass = width,
        source = source,
        path = path,
        lang = "cjk",
    )

    @Test
    fun `sweiSugar Regular takes back 400 from mistaken 200`() {
        // 实机数据：Regular 文件 OS/2=200，与 ExtraLight 撞档；400 空着。
        val faces = listOf(
            face(1, "Black", 900),
            face(2, "Bold", 700),
            face(3, "ExtraLight", 200),
            face(4, "Light", 300),
            face(5, "Medium", 500),
            face(6, "Regular", 200),
            face(7, "SemiBold", 600),
        )
        val normalized = FontWeightNormalizer.normalize(faces)
        val regular = normalized.single { it.subfamily == "Regular" }
        assertEquals(400, regular.weightClass)
        assertEquals(200, normalized.single { it.subfamily == "ExtraLight" }.weightClass)
        // 选面也随纠正后口径走：400 落到 Regular，200 落到 ExtraLight。
        assertEquals("Regular", FontFaceMatcher.choose(normalized, 400, italic = false)?.subfamily)
        assertEquals("ExtraLight", FontFaceMatcher.choose(normalized, 200, italic = false)?.subfamily)
        assertEquals(7, normalized.map { it.weightClass }.distinct().size)
    }

    @Test
    fun `faces all named Regular keep their own OS2 weights`() {
        // 思源黑体一类：每档 nameID 都叫 Regular，真字重只在 OS/2；名字优先会全压成 400。
        val faces = listOf(
            face(1, "Regular", 300),
            face(2, "Regular", 400),
            face(3, "Regular", 700),
        )
        val normalized = FontWeightNormalizer.normalize(faces)
        assertEquals(listOf(300, 400, 700), normalized.map { it.weightClass })
    }

    @Test
    fun `Bold declared as 400 is corrected when Regular proves 400`() {
        val faces = listOf(
            face(1, "Regular", 400),
            face(2, "Bold", 400),
        )
        val normalized = FontWeightNormalizer.normalize(faces)
        assertEquals(700, normalized.single { it.subfamily == "Bold" }.weightClass)
        assertEquals(400, normalized.single { it.subfamily == "Regular" }.weightClass)
    }

    @Test
    fun `whole family reporting one wrong weight is corrected from distinct names`() {
        // 上游常见的另一种坏法：同一族所有文件都写了 200，但名字分别是 Light/Regular/Bold。
        // 不需要认识具体字体，撞档 + 名字给出多个明确档位 + 目标空着即可纠正。
        val faces = listOf(
            face(1, "Light", 200),
            face(2, "Regular", 200),
            face(3, "Bold", 200),
        )
        val normalized = FontWeightNormalizer.normalize(faces)
        assertEquals(listOf(300, 400, 700), normalized.map { it.weightClass })
    }

    @Test
    fun `non-colliding name and OS2 mismatch is left alone`() {
        // 只有一个 Bold 面、OS/2=600：可能是厂商有意标成 600，不因名字写 Bold 就强改成 700。
        val faces = listOf(
            face(1, "Regular", 400),
            face(2, "Bold", 600),
        )
        val normalized = FontWeightNormalizer.normalize(faces)
        assertEquals(600, normalized.single { it.subfamily == "Bold" }.weightClass)
    }

    @Test
    fun `duplicate names at one weight are ambiguous and stay untouched`() {
        // 两个面都叫 Regular 却撞在 200，无法判断谁是 400，保持原值，不瞎猜。
        val faces = listOf(
            face(1, "Regular", 200),
            face(2, "Regular", 200),
            face(3, "Bold", 700),
        )
        val normalized = FontWeightNormalizer.normalize(faces)
        assertEquals(listOf(200, 200, 700), normalized.map { it.weightClass })
    }

    @Test
    fun `collision across width or italic is not a collision`() {
        val faces = listOf(
            face(1, "Regular", 400, width = 5),
            face(2, "Regular", 400, width = 3),
            face(3, "Italic", 400),
        )
        val normalized = FontWeightNormalizer.normalize(faces)
        assertEquals(listOf(400, 400, 400), normalized.map { it.weightClass })
    }

    @Test
    fun `unknown subfamily name never drives a correction`() {
        // 名字没提字重（Soft / 厂商私有后缀）时不能拿来改数值。
        val faces = listOf(
            face(1, "ExtraLight", 200),
            face(2, "Soft", 200),
        )
        val normalized = FontWeightNormalizer.normalize(faces)
        assertEquals(200, normalized.single { it.subfamily == "Soft" }.weightClass)
    }

    @Test
    fun `correction never steals an occupied weight`() {
        // 名字说 400，但同族已有另一面占着 400（名字也认同），不能把 Regular 挤过去。
        val faces = listOf(
            face(1, "ExtraLight", 200),
            face(2, "Regular", 200),
            face(3, "Book", 400),
        )
        val normalized = FontWeightNormalizer.normalize(faces)
        assertEquals(200, normalized.single { it.subfamily == "Regular" }.weightClass)
        assertEquals(400, normalized.single { it.subfamily == "Book" }.weightClass)
    }

    @Test
    fun `system faces are not normalized and untouched entries keep identity`() {
        val system = face(1, "Bold", 200, source = FontFace.SOURCE_SYSTEM, path = null)
        val imported = face(2, "Regular", 200)
        val normalized = FontWeightNormalizer.normalize(listOf(system, imported))
        assertSame(system, normalized[0])
        // 单面没有旁证，同样原样返回。
        assertSame(imported, normalized[1])
    }
}
