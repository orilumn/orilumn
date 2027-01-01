package orilumn.reader.ui.reader

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import orilumn.reader.data.font.FontEntry
import orilumn.reader.data.font.SubfamilyMetric
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.css.ReaderStylesheets
import orilumn.reader.engine.text.FontSlots
import orilumn.reader.engine.text.TypographicProfile
import kotlin.math.abs

/**
 * 批注字体解析（渲染层·平台缝）：字族名（+ 导入字体的私有文件路径 + 字重）→ Compose 可用的 [FontFamily]。
 *
 * 用于批注浮窗等以 Compose 文本绘制的界面；页上旁注走自研引擎（[noteFontStackOf]），
 * 两边取同一套设置字段，导入字体也按同一份字体清单解析。
 *
 * @param family 字族名（系统族或导入族的族名）
 * @param filePath 导入字体的私有文件路径；系统族传 `null`
 * @param weight 读者在字重页选的那一档（100..900）；`null` = 跟随字族自身默认。
 * @return `null` = 解析失败（调用方回退界面默认字体：批注照样能读，不因缺字丢内容）
 */
internal expect fun composeFontFamily(family: String, filePath: String?, weight: Int?): FontFamily?

/**
 * 设置里的批注字体 → 直接交给 Compose `Text` 的字体。
 *
 * **空串 = 采用正文字体**（读者没给批注单独挑字）：按正文当前的可见字形解析——
 * 1. 正文槽挑过族 → 用那一族（含字重）；
 * 2. 没挑过 → 排版主题给正文声明的通用族（现代 = 无衬线、传统 = 衬线）；
 *    读者在「衬线 / 无衬线（全局）」里挑过族时，与正文同一条通用族替换通道换族；
 * 3. 「原书设置」→ `null`：正文由书的 CSS 决定，沿用基础样式（平台默认字体）。
 */
internal fun noteFontFamilyOf(
    settings: ReaderSettings,
    profile: TypographicProfile,
    entries: List<FontEntry>,
): FontFamily? {
    if (settings.noteFont.isNotBlank()) {
        return familyOf(settings.noteFont, settings.noteFontWeight, entries)
    }
    if (profile.fontBody.isNotBlank()) {
        return familyOf(profile.fontBody, bodyWeightOf(profile), entries)
    }
    val generic = ReaderStylesheets.themeBodyFamily(profile.layoutTheme) ?: return null
    val alias = profile.genericFontAliases[generic]
    if (alias != null) {
        familyOf(alias, THEME_BODY_WEIGHT, entries)?.let { return it }
    }
    return genericFamilyOf(generic)
}

/** 具体族名 → Compose 字体：导入族按文件路径、系统族按族名，字重一起带去做字形面匹配。 */
private fun familyOf(family: String, weight: Int?, entries: List<FontEntry>): FontFamily? {
    val w = weight?.takeIf { it in 100..900 }
    val imported = entries.filterIsInstance<FontEntry.Imported>()
        .filter { it.family == family && !SubfamilyMetric.italic(it.face.subfamily) }
    val chosen = if (w == null) {
        imported.firstOrNull()
    } else {
        imported.minByOrNull { abs(SubfamilyMetric.weight(it.face.subfamily) - w) }
    } ?: entries.firstOrNull { it.family == family }
    val path = (chosen as? FontEntry.Imported)?.face?.path
    return composeFontFamily(family, path, w)
}

/** CSS 通用族关键字 → Compose 的通用族（平台候选链）；不认识的返回 `null`（不覆盖）。 */
private fun genericFamilyOf(generic: String): FontFamily? = when (generic) {
    "serif" -> FontFamily.Serif
    "sans-serif" -> FontFamily.SansSerif
    "monospace" -> FontFamily.Monospace
    else -> null
}

/**
 * 批注字族栈（作者顺序，通用关键字原样保留由引擎展开）；空 = 不覆盖，用平台默认。
 *
 * 批注字体解析（渲染层·平台缝 → 排版层接缝）：批注文字由**自研断行引擎**排
 * （与正文同一个量宽/断行/对齐出口），引擎只认**字族名字符串**、不认平台字体对象。
 * 所以这里只回答「用哪几个族名、哪一档字重」，由引擎在自己的字体池里解析到真实字形面
 * （导入字体已由宿主装进池，见 `FontPoolSync` 的 `extraFamilies`）。
 *
 * 「批注单独挑过字」优先；没挑（`noteFont` 空）时**跟随正文**：正文槽挑过族就用那一族，
 * 否则用排版主题给正文声明的通用族（现代 = 无衬线、传统 = 衬线）；
 * 「原书设置」下正文由书的 CSS 决定，覆盖层无从得知 ⇒ 空栈（引擎用平台默认字体）。
 */
internal fun noteFontStackOf(settings: ReaderSettings, profile: TypographicProfile): List<String> {
    if (settings.noteFont.isNotBlank()) return listOf(settings.noteFont.trim())
    if (profile.fontBody.isNotBlank()) return listOf(profile.fontBody)
    val generic = ReaderStylesheets.themeBodyFamily(profile.layoutTheme) ?: return emptyList()
    // 通用族替换（读者在「全局.衬线字体 / 全局.无衬线字体」里挑的族）。替换族放栈首、原关键字留尾兜底，
    // 与正文那条声明同形（见 `ReaderStylesheets` 的通用族替换）。
    val alias = profile.genericFontAliases[generic]
    return if (alias != null) listOf(alias, generic) else listOf(generic)
}

/**
 * 设置里的批注字重 → 交给引擎的数值字重（100–900）。
 *
 * **批注单独挑过字体时为读者选的那一档；没挑（跟随正文）时与正文同档**——正文槽的字重
 * 锚点，或主题给正文的角色字重（常规 400）。否则会出现「正文是粗体、旁边批注是常规」的错位。
 *
 * 没配（`null`）时给 400：这就是字体自身的默认档，与旧 Compose 路径的 `FontWeight.Normal`
 * 同值，不会因为「不写字重」而落成别的档。
 */
internal fun noteFontWeightIntOf(settings: ReaderSettings, profile: TypographicProfile): Int =
    noteFontWeightOf(settings, profile)?.weight ?: 400

/** 主题给正文声明的角色字重（正文常规）：全局字体槽只挑字族，字重由排版主题决定。 */
private const val THEME_BODY_WEIGHT = 400

/**
 * 设置里的批注字重 → [FontWeight]（`null` = 没配，跟随字体自身默认）。
 *
 * 保留这个中间形态是因为面板与单测都按「有没有配」判语义（`null` ≠ 400）：
 * 面板换字体时把档位清零，不能悄悄变成「显式常规」。
 */
internal fun noteFontWeightOf(settings: ReaderSettings, profile: TypographicProfile): FontWeight? {
    val weight = if (settings.noteFont.isNotBlank()) {
        settings.noteFontWeight.takeIf { it in 100..900 }
    } else {
        bodyWeightOf(profile)
    }
    return weight?.let { FontWeight(it) }
}

/** 正文当前的读者字重（跟随正文时批注照搬）：正文槽锚点，或主题给正文的角色字重。 */
private fun bodyWeightOf(profile: TypographicProfile): Int? {
    if (profile.fontBody.isBlank()) {
        ReaderStylesheets.themeBodyFamily(profile.layoutTheme) ?: return null
        return THEME_BODY_WEIGHT
    }
    return FontSlots.weightOf(
        profile.fontWeightAnchorsBySlot,
        profile.fontWeightAnchors,
        "fontBody",
        profile.fontBody,
    )
}
