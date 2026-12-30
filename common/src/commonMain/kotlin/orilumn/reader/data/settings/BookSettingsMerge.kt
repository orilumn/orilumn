package orilumn.reader.data.settings

/**
 * 导入本书私有设置时合并覆盖层：**本地值优先**，只有本地没配（null）的字段才用附件值补。
 * 结果过 [normalized]（与预设相同即不落键）。
 */
/**
 * 把两层稀疏覆盖层合并成一层：**接收者（本书）优先**，只有接收者没配（null）的字段才用
 * [base]（模板）补。用于生效链 全局 → 模板 → 本书：先合并模板与本书，再一次性
 * [ReaderSettings.applyOverlay]，避免第二层 `null` 把第一层已生效的 nullable 项冲掉。
 */
fun BookSettings.mergeOver(base: BookSettings): BookSettings =
    if (layoutFrozen == true) this else BookSettings(
        layoutTheme = layoutTheme ?: base.layoutTheme,
        fontSize = fontSize ?: base.fontSize,
        fontScale = fontScale ?: base.fontScale,
        lineSpacing = lineSpacing ?: base.lineSpacing,
        cjkLatinSpacing = cjkLatinSpacing ?: base.cjkLatinSpacing,
        adjacentPunctSingleWidth = adjacentPunctSingleWidth ?: base.adjacentPunctSingleWidth,
        firstLineIndent = firstLineIndent ?: base.firstLineIndent,
        paragraphSpacing = paragraphSpacing ?: base.paragraphSpacing,
        paragraphGap = paragraphGap ?: base.paragraphGap,
        letterSpacing = letterSpacing ?: base.letterSpacing,
        marginTop = marginTop ?: base.marginTop,
        marginBottom = marginBottom ?: base.marginBottom,
        marginLeft = marginLeft ?: base.marginLeft,
        marginRight = marginRight ?: base.marginRight,
        fontBody = fontBody ?: base.fontBody,
        fontTitle = fontTitle ?: base.fontTitle,
        useUserScripts = useUserScripts ?: base.useUserScripts,
        pageAnimationMode = pageAnimationMode ?: base.pageAnimationMode,
        coverStretch = coverStretch ?: base.coverStretch,
        reviewMode = reviewMode ?: base.reviewMode,
        fontWeightAnchors = fontWeightAnchors ?: base.fontWeightAnchors,
        fontWeightAnchorsBySlot = fontWeightAnchorsBySlot ?: base.fontWeightAnchorsBySlot,
    )

fun mergeImportedBookSettings(local: BookSettings, incoming: BookSettings): BookSettings {
    if (local.layoutFrozen == true) return local
    val merged = BookSettings(
        layoutTheme = local.layoutTheme ?: incoming.layoutTheme,
        fontSize = local.fontSize ?: incoming.fontSize,
        fontScale = local.fontScale ?: incoming.fontScale,
        lineSpacing = local.lineSpacing ?: incoming.lineSpacing,
        cjkLatinSpacing = local.cjkLatinSpacing ?: incoming.cjkLatinSpacing,
        adjacentPunctSingleWidth = local.adjacentPunctSingleWidth ?: incoming.adjacentPunctSingleWidth,
        firstLineIndent = local.firstLineIndent ?: incoming.firstLineIndent,
        paragraphSpacing = local.paragraphSpacing ?: incoming.paragraphSpacing,
        paragraphGap = local.paragraphGap ?: incoming.paragraphGap,
        letterSpacing = local.letterSpacing ?: incoming.letterSpacing,
        marginTop = local.marginTop ?: incoming.marginTop,
        marginBottom = local.marginBottom ?: incoming.marginBottom,
        marginLeft = local.marginLeft ?: incoming.marginLeft,
        marginRight = local.marginRight ?: incoming.marginRight,
        fontBody = local.fontBody ?: incoming.fontBody,
        fontTitle = local.fontTitle ?: incoming.fontTitle,
        useUserScripts = local.useUserScripts ?: incoming.useUserScripts,
        pageAnimationMode = local.pageAnimationMode ?: incoming.pageAnimationMode,
        coverStretch = local.coverStretch ?: incoming.coverStretch,
        reviewMode = local.reviewMode ?: incoming.reviewMode,
        fontWeightAnchors = local.fontWeightAnchors ?: incoming.fontWeightAnchors,
        fontWeightAnchorsBySlot = local.fontWeightAnchorsBySlot ?: incoming.fontWeightAnchorsBySlot,
        layoutFrozen = incoming.layoutFrozen,
    )
    return if (merged.layoutFrozen == true) merged else merged.normalized()
}
