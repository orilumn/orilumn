package orilumn.reader.ui.reader

import orilumn.reader.data.annotation.Annotation
import orilumn.reader.data.settings.ReaderSettings
import orilumn.reader.engine.NoteEmbedStyle
import orilumn.reader.engine.NoteSpec
import orilumn.reader.engine.skia.NoteTextSpec
import orilumn.reader.engine.text.TypographicProfile

/**
 * 批注嵌入段落的**样式派生**（用户层；`docs/批注嵌入段落-实施方案.md` §8）。
 *
 * 归属的理由很直接：底色 / 描边是「标注色 × 纸色」的混色、字号是旁注气泡那套既有比例，
 * 这些只有用户层知道（引擎不认主题纸色、也不该复制一份 `NOTE_BUBBLE_*`）。引擎只负责把这里
 * 算好的 [NoteEmbedStyle] 落成行内 `ComputedStyle` 交给字符流。
 *
 * 颜色与覆盖层同一口派生（`PageOverlay` 的 `noteInkArgb` / `drawNoteBubbles`）；**横向内缩
 * 不同**（2026-12-26 修订，方案 §8.3）：有底色或描边时才留内缩，两者都无时归零——跨这条
 * 边界改断行 ⇒ 版式指纹变 ⇒ 章级重排（阅读面在开关跨边界时作废全部有批注的章，见
 * `BookDocumentController.invalidateAllNoteChapters`）。
 */
internal fun noteEmbedStyleOf(
    settings: ReaderSettings,
    profile: TypographicProfile,
    noteSpec: NoteTextSpec,
    tintArgb: Int,
    density: Float,
): NoteEmbedStyle {
    val fontPx = profile.bodyPx * NOTE_BUBBLE_FONT_RATIO * settings.noteFontScale
    val tint = tintArgb or 0xFF000000.toInt()
    val bgMix = if (settings.noteBackground) {
        ReaderThemeMath.hexOf(blendOver(profile.bgColor, tint, NOTE_BUBBLE_BG_ALPHA))
    } else {
        null
    }
    // 「使用标注同色字体」的墨色按**实际压着的底**算对比度（与覆盖层逐项同式）：
    // 开了底色就是纸面 + 16% 标色的混色，否则就是纸面本身。
    val ink = if (settings.noteTextSameColor) {
        val backdrop = if (settings.noteBackground) {
            blendOver(profile.bgColor, tint, NOTE_BUBBLE_BG_ALPHA)
        } else {
            profile.bgColor
        }
        noteInkColor(tint, backdrop)
    } else {
        profile.fgColor
    }
    return NoteEmbedStyle(
        fontPx = fontPx,
        families = noteSpec.families,
        weight = noteSpec.weight,
        colorHex = ReaderThemeMath.hexOf(ink),
        backgroundHex = bgMix,
        borderHex = if (settings.noteBorder) {
            ReaderThemeMath.hexOf(blendOver(profile.bgColor, tint, NOTE_EMBED_BORDER_ALPHA))
        } else {
            null
        },
        borderWidthPx = if (settings.noteBorder) NOTE_EMBED_BORDER_DP * density else 0f,
        radiusPx = NOTE_EMBED_RADIUS_DP * density,
        // 横向内缩：有底色或描边才留（视觉缝靠盒撑出来）；两者都无时归零，批注字直接贴正文。
        // 跨这条边界改断行 ⇒ 版式指纹变 ⇒ 章级重排（方案 §8.3，2026-12-26 修订）。
        padPx = if (settings.noteBorder || settings.noteBackground) {
            fontPx * NOTE_BUBBLE_PAD_RATIO
        } else {
            0f
        },
    )
}

/**
 * 一章的批注 → 嵌入表（原书锚点 + 派生样式），**去掉空批注**（只有高亮 / 划线的标注不嵌入）。
 *
 * 文字先按正文同一套归一化折叠普通空白；用户写入的硬换行（含首尾）保留，继续参与正文断行。
 */
internal fun noteEmbedSpecsOf(
    annotations: List<Annotation>,
    settings: ReaderSettings,
    profile: TypographicProfile,
    noteSpec: NoteTextSpec,
    density: Float,
    /**
     * 标注坐标 → **原书空间**区间（`first..last`，`last + 1` 是终点）。阅读面手里的标注是展示
     * 空间（宿主 `annotationsForChapter` 已把落库的原书区间换算过来，见
     * `TabletReaderHost.toRenderedRange`），而嵌入表的锚点必须回原书空间（方案 §2.3）：引擎再按
     * 修订表把它换算成渲染偏移。少了这一步，批注会按「展示偏移」当原书偏移插入，前面每有一条
     * 批注就整体右移一截。
     *
     * `null` = 宿主取不到（未实现 / 本章结构未载入），按「同一坐标」处理。
     *
     * 返回**空区间**时给零宽锚点（`charStart == charEnd`）：标注落在只有展示字、没有原文对应的
     * 位置（读者自己补进去的字 / 展示坐标过期落在批注字里），原书空间里就没有可标注的区间。
     * `Annotation` 本身不允许空区间，所以这里必须**绕开它**直接算锚点——以前在调用方用
     * `a.copy(charStart = r.first, charEnd = r.first)` 造零宽标注，`require(charEnd > charStart)`
     * 直接崩在主线程（真机 2026-12-14：打开书，`charEnd 必须大于 charStart：[4622, 4622)`）。
     * 引擎只认 `charEnd` 这个插入点，零宽锚点合法（方案 §2.3 的「删空后退回」同口径）。
     */
    toOriginal: (Annotation) -> IntRange? = { it.charStart until it.charEnd },
): List<NoteSpec> {
    val out = ArrayList<NoteSpec>(annotations.size)
    for (a in annotations) {
        val text = normalizeNoteText(a.note) ?: continue
        val r = toOriginal(a)
        val charStart = r?.first ?: a.charStart
        // 空区间 `last + 1 == first`：零宽锚点，`NoteSpec` 允许（`Annotation` 不允许）。
        val charEnd = r?.let { it.last + 1 } ?: a.charEnd
        out.add(
            NoteSpec(
                key = a.id,
                text = text,
                charStart = charStart,
                charEnd = charEnd,
                style = noteEmbedStyleOf(
                    settings = settings,
                    profile = profile,
                    noteSpec = noteSpec,
                    tintArgb = a.color ?: annotationFallbackColor(a.kind),
                    density = density,
                ),
            ),
        )
    }
    return out
}

/** 批注文字归一：折叠普通空白、保留硬换行（含内容首尾）；全空白 → null（不嵌入）。 */
internal fun normalizeNoteText(note: String?): String? {
    if (note.isNullOrEmpty()) return null
    val sb = StringBuilder(note.length)
    var pendingSpace = false
    for (c in note) {
        if (c == '\n') {
            // 换行两侧的普通空白不再产生字位；连续换行仍保留，形成空行。
            pendingSpace = false
            sb.append('\n')
            continue
        }
        if (c.isWhitespace()) {
            pendingSpace = sb.isNotEmpty() && sb.last() != '\n'
            continue
        }
        if (pendingSpace) {
            sb.append(' ')
            pendingSpace = false
        }
        sb.append(c)
    }
    // 不使用 trim()：嵌入正文时，内容首尾的硬换行也是用户写入的版式。
    // 循环已去掉首尾普通空白；纯空白（含仅换行）仍视为没有批注。
    return sb.toString().ifBlank { null }
}

/** 保存批注：去首尾普通空白、保留硬换行；全空白 → null（不保存）。 */
internal fun noteTextForSave(note: String?): String? {
    if (note.isNullOrEmpty()) return null
    return note.trim { it.isWhitespace() && it != '\n' }.ifBlank { null }
}

/** 描边色相对标注色的不透明度（与覆盖层 `drawNoteBubbles` 的 0.5 同式）。 */
private const val NOTE_EMBED_BORDER_ALPHA = 0.5f

/** 旁注框圆角（dp，与覆盖层 `3.dp` 同式）。 */
private const val NOTE_EMBED_RADIUS_DP = 3f

/** 旁注框描边宽（dp，与覆盖层 `1.dp` 同式）。 */
private const val NOTE_EMBED_BORDER_DP = 1f
