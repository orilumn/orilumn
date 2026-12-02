package orilumn.reader.data.font

/**
 * 数据层：同一族内「字重名字」与「文件自报 OS/2 数值」打架时的保守纠正。
 *
 * ## 为什么需要（狮尾加糖宋体实测）
 *
 * 该族 7 个文件里 `…-Regular.ttf` 的 nameID 17 写 `Regular`，OS/2 `usWeightClass` 却写成
 * **200**（和 `ExtraLight` 同值）——上游打包错误。OS/2 是 CSS 选面的标准字段，项目原先无条件
 * 信它，于是：
 * - UI 按数值合档 ⇒ 7 个文件只显示 6 档，`Regular` 顶着 200 出现；
 * - 选 400 时按数值就近落到 `Medium`（500）⇒ 读者看着「选了字重没反应」；
 * - Skia 注册面时只认字体二进制自己的 OS/2 ⇒ 即使只改数据库，渲染仍按 200 走。
 *
 * 所以纠正必须**同时**覆盖展示/选面口径（[FontFace.cssWeight]）与渲染侧字节
 * （`FontParser.patchWeightClass` 在装池时改内存副本，不动磁盘文件）。
 *
 * ## 不是逐个字体打补丁，而是按同族撞档判定
 *
 * 上游打包错误有无数种写法，不能维护字体清单；能稳定识别的是**同一族里两个面自报同一个
 * 字重，而名字却指向不同档**——这不是设计意图，是文件元数据写坏了。因此按
 * 「同族 + 同宽度 + 同斜体」分组后，只有同时满足下面几条才改：
 * 1. 该族的名字里至少有**两个不同的明确字重**（[SubfamilyMetric.nameWeight]）；全族都叫
 *    `Regular` 的中文字体不满足，真字重仍以 OS/2 为准。
 * 2. 该面当前的 OS/2 数值在这一组里**与别人撞档**（≥2 个面同值）；没有撞档的个别差异不碰。
 * 3. 名字说的那个字重在本组里**只对应这一个面**（不是两个 `Regular` 各说各话），且目标档位
 *    当前空着——纠正不会挤掉现成面，也不会制造新的撞档。
 *
 * 狮尾加糖宋体即为典型：`ExtraLight/200` 与 `Regular/200` 撞档，名字给出 200/400 两个不同
 * 字重，而 400 空着 ⇒ `Regular` 改为 400。反过来，某族只有 `Bold` 一个文件且 OS/2=600、名字
 * 说 700 时不会改（没撞档，可能是厂商有意标成 600）；全族都叫 Regular 时也不会改。
 *
 * 纯函数、只读输入；返回新列表（未受影响的面保持原对象），供 UI 展示与装池选择共用同一口径。
 */
object FontWeightNormalizer {

    fun normalize(faces: List<FontFace>): List<FontFace> {
        val imported = faces.withIndex()
            .filter { (_, f) -> f.source == FontFace.SOURCE_IMPORTED && f.weightClass in 1..900 }
        if (imported.size < 2) return faces

        val out = faces.toMutableList()
        for ((_, familyFaces) in imported.groupBy { it.value.familyName }) {
            // 宽度与斜体是独立轴：同族同字重的 upright/italic 或 normal/condensed 可以并存，
            // 不能算撞档。
            val buckets = familyFaces.groupBy {
                it.value.cssWidthClass to SubfamilyMetric.italic(it.value.subfamily)
            }
            for ((_, members) in buckets) {
                if (members.size < 2) continue
                val idx = members.map { it.index }
                val weights = idx.map { faces[it].weightClass }
                val names = idx.map { SubfamilyMetric.nameWeight(faces[it].subfamily) }

                // 全族都叫 Regular（思源黑体一类）时名字没有区分力，不能拿来改。
                if (names.filterNotNull().distinct().size < 2) continue
                // 只有真撞档（多个面自报同一个数值）才说明元数据写坏了。
                val duplicated = weights.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
                if (duplicated.isEmpty()) continue
                val nameCounts = names.filterNotNull().groupingBy { it }.eachCount()

                val corrections = ArrayList<Pair<Int, Int>>()
                for (k in idx.indices) {
                    val nameWeight = names[k] ?: continue
                    val weight = weights[k]
                    if (nameWeight == weight) continue
                    if (weight !in duplicated) continue
                    // 两个面都叫同一个名字（如两个 Regular）时无法判断谁该去哪档，原样保留。
                    if (nameCounts[nameWeight] != 1) continue
                    // 目标档位必须空着：纠正不能挤掉现成面。
                    if (idx.indices.any { j -> j != k && weights[j] == nameWeight }) continue
                    corrections += idx[k] to nameWeight
                }
                for ((index, newWeight) in corrections) {
                    out[index] = faces[index].copy(weightClass = newWeight)
                }
            }
        }
        return out
    }
}
