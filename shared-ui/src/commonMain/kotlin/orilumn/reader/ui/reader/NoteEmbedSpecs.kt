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
 * 与覆盖层同一口派生（`PageOverlay` 的 `noteInkArgb` / `drawNoteBubbles`）：
 * 读者关掉底色 / 描边时只少那两个像素，横向内缩恒定（方案 §8.4）⇒ 开关不改版面。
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
        // 横向内缩恒定：有无底色 / 描边都一样，开关不改变断行（方案 §8.4）。
        padPx = fontPx * NOTE_BUBBLE_PAD_RATIO,
    )
}

/**
 * 一章的批注 → 嵌入表（原书锚点 + 派生样式），**去掉空批注**（只有高亮 / 划线的标注不嵌入）。
 *
 * 文字先按正文同一套归一化折叠空白（方案 §4）：批注是读者敲的一段话，换行与连续空格在正文里
 * 没有意义，留着会变成断行机会与实际字位，跟旁边正文不是一个口径。
 */
internal fun noteEmbedSpecsOf(
    annotations: List<Annotation>,
    settings: ReaderSettings,
    profile: TypographicProfile,
    noteSpec: NoteTextSpec,
    density: Float,
    /**
     * 标注坐标 → **原书空间**。阅读面手里的标注是展示空间（宿主 `annotationsForChapter` 已把
     * 落库的原书区间换算过来，见 `TabletReaderHost.toRenderedRange`），而嵌入表的锚点必须回原书
     * 空间（方案 §2.3）：引擎再按修订表把它换算成渲染偏移。少了这一步，批注会按「展示偏移」
     * 当原书偏移插入，前面每有一条批注就整体右移一截。
     */
    toOriginal: (Annotation) -> Annotation = { it },
): List<NoteSpec> {
    val out = ArrayList<NoteSpec>(annotations.size)
    for (a in annotations) {
        val text = normalizeNoteText(a.note) ?: continue
        val anchor = toOriginal(a)
        out.add(
            NoteSpec(
                key = a.id,
                text = text,
                charStart = anchor.charStart,
                charEnd = anchor.charEnd,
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

/** 批注文字归一：折叠全部空白为单个空格、去首尾；全空 → null（不嵌入）。 */
internal fun normalizeNoteText(note: String?): String? {
    if (note.isNullOrEmpty()) return null
    val sb = StringBuilder(note.length)
    var pendingSpace = false
    for (c in note) {
        if (c.isWhitespace()) {
            pendingSpace = sb.isNotEmpty()
            continue
        }
        if (pendingSpace) {
            sb.append(' ')
            pendingSpace = false
        }
        sb.append(c)
    }
    return sb.toString().ifEmpty { null }
}

/** 描边色相对标注色的不透明度（与覆盖层 `drawNoteBubbles` 的 0.5 同式）。 */
private const val NOTE_EMBED_BORDER_ALPHA = 0.5f

/** 旁注框圆角（dp，与覆盖层 `3.dp` 同式）。 */
private const val NOTE_EMBED_RADIUS_DP = 3f

/** 旁注框描边宽（dp，与覆盖层 `1.dp` 同式）。 */
private const val NOTE_EMBED_BORDER_DP = 1f
