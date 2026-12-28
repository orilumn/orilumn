package orilumn.reader.data.settings

/**
 * 导入本书私有设置时合并覆盖层：**本地值优先**，只有本地没配（null）的字段才用附件值补。
 * 结果过 [normalized]（与预设相同即不落键）。
 */
fun mergeImportedBookSettings(local: BookSettings, incoming: BookSettings): BookSettings = BookSettings(
    layoutTheme = local.layoutTheme ?: incoming.layoutTheme,
    fontSize = local.fontSize ?: incoming.fontSize,
    fontScale = local.fontScale ?: incoming.fontScale,
    lineSpacing = local.lineSpacing ?: incoming.lineSpacing,
    cjkLatinSpacing = local.cjkLatinSpacing ?: incoming.cjkLatinSpacing,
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
).normalized()
