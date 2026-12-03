package orilumn.reader.data.font

/**
 * 一组同族字体面在列表里的字重文案（数据层纯函数）：
 * 按实际字重升序、同档只留最常用名，斜体排在同数值 upright 之后；没有字重名的档显示“默认”。
 *
 * 与字体面板的副标题同一口径（[SubfamilyMetric] 认字重，[SubfamilyMetric.canonicalRank] 同档决胜），
 * 但只返回一段可放在行尾展示的文字，不参与选面。
 */
fun List<FontFace>.weightSummary(): String =
    groupBy { it.cssWeight to SubfamilyMetric.italic(it.subfamily) }
        .entries
        .sortedWith(compareBy({ it.key.first }, { if (it.key.second) 1 else 0 }))
        .map { (_, faces) ->
            faces.map { it.subfamily.trim().ifBlank { "默认" } }
                .minWithOrNull(
                    compareBy(
                        { name -> SubfamilyMetric.canonicalRank(name) },
                        { name -> name.length },
                        { name -> name },
                    ),
                )
                ?: "默认"
        }
        .distinct()
        .joinToString(" / ")

/**
 * 同族字体的代表面（数据层纯函数）：预览/下载优先常规档（400、normal 宽、非斜体），
 * 没有常规档时退到 400，再退首项。与字体面板预览的选面口径一致。
 */
fun List<FontFace>.preferredFace(): FontFace? =
    firstOrNull {
        it.cssWeight == 400 && it.cssWidthClass == 5 && !SubfamilyMetric.italic(it.subfamily)
    } ?: firstOrNull { it.cssWeight == 400 } ?: firstOrNull()
