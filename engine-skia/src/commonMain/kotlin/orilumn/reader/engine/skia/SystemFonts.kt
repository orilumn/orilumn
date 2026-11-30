package orilumn.reader.engine.skia

import orilumn.reader.data.font.FontParser
import orilumn.reader.data.font.SubfamilyMetric
import orilumn.reader.data.font.SystemFontFace
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontSlant
import org.jetbrains.skia.FontStyle
import kotlin.math.abs

/**
 * 系统字体集合的唯一来源 —— 母文档「架构分层与共享边界」§3 表「系统字体集合」边界的显式接缝
 * （D2：不再散落引擎内部）。所有 [FontCollection]/[org.jetbrains.skia.paragraph.ParagraphStyle]
 * 构造经此取平台系统字体。
 *
 * - jvm：macOS CoreText（skiko `FontMgr.default`）。
 * - android：Android 系统字体（skiko `FontMgr.default`）。
 *
 * 平台字体度量差异是能力边界（§3 说明）：同一 CSS、同一引擎，断行差只源自系统字体集合，
 * 不属工程分叉，不在共享范围内强制像素级。
 *
 * Q1-7 收敛：android/jvm 两份 actual 经核逐字节同义（`checkNotNull(FontMgr.default)`），
 * `FontMgr` 在 commonMain 可用，收为普通 common 函数，不再走 expect/actual。
 */
fun systemFonts(): FontMgr = checkNotNull(FontMgr.default) { "FontMgr.default unavailable" }

/**
 * F1: 平台已装字体族名枚举（字体管理统一列表的系统侧来源；导入侧见
 * `orilumn.reader.data.font.FontFace`）。skiko `FontMgr` 自带族枚举
 * (`familiesCount`/`getFamilyName`)，两端跑同一段 common 代码，无需 expect/actual。
 * 去重 + 排序 + 去空；失败回空列表（调用方把系统区画空，不炸）。
 */
private fun rawSystemFontFamilies(): List<String> = runCatching {
    val mgr = systemFonts()
    val n = mgr.familiesCount.coerceAtLeast(0)
    (0 until n).mapNotNull { i ->
        runCatching { mgr.getFamilyName(i) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }.distinct().sorted()
}.getOrDefault(emptyList())

/**
 * F1 对外族名：平台原始别名按[真实族名 + 宽度]折叠后只留代表名。
 *
 * 扫描器拿这份名单逐族入库、并用它做整族孤儿清理：若继续把 `sans-serif-bold` 这类别名当独立族，
 * 别名折叠后它们已无对应行，却会被「族仍在」判据保住，变成永远不会消失的陈旧行。
 */
fun systemFontFamilies(): List<String> = runCatching {
    val mgr = systemFonts()
    groupedFolds(mgr, rawSystemFontFamilies()).values.mapNotNull { members ->
        chooseRepresentative(members.map { it.lookupFamily to it.styleCount }).takeIf { it.isNotEmpty() }
    }.distinct().sorted()
}.getOrDefault(rawSystemFontFamilies())

/**
 * F 系列：系统字形（族 + 字重名）枚举 —— [systemFontFamilies] 的加细版，**跨平台**。
 *
 * 平台枚举键不总是真实字体族：Android 的 `FontMgr.getFamilyName()` 吐的是
 * `fonts.xml` 里的 family/alias（`sans-serif-bold` 这类），同一份字体会被多个名字列出；
 * fontconfig 也有类似别名。这里统一读首个 typeface 的 name 表族名（平台无关 API），
 * 按「真实族名 + 宽度」把别名折回一族；族名本身仍保留一个平台能解析的枚举名作槽位键
 * （Android 不能用文件族名反查字体），真实族名只用于分组/展示。
 *
 * 字重名同样不盲信 nameID=2：可变字体的子族名恒为 Regular，实际字重取 `FontStyle.weight`。
 */
fun systemFontFaces(): List<SystemFontFace> {
    val families = rawSystemFontFamilies()
    if (families.isEmpty()) return emptyList()
    val mgr = runCatching { systemFonts() }.getOrNull() ?: return families.map { SystemFontFace(it) }
    return foldedRows(mgr, families)
}

/**
 * 单族字形枚举（[systemFontFaces] 的**逐族**形式）：族名 + 字重名列表，解析不出回落"无字重名"单行。
 *
 * 别名折叠后，一个枚举名只代表真实族的一部分字重；这里必须返回**折叠后整族**的所有字重，
 * 否则逐族落库的对账会把同族其他别名刚写入的字重行删掉（见 `LibraryDb.deleteRenamedSystemRows`）。
 */
fun systemFontFacesFor(family: String): List<SystemFontFace> {
    val f = family.trim()
    if (f.isEmpty()) return emptyList()
    val mgr = runCatching { systemFonts() }.getOrNull() ?: return listOf(SystemFontFace(f))
    val fold = foldOf(mgr, f) ?: return listOf(SystemFontFace(f))
    val members = groupedFolds(mgr, rawSystemFontFamilies())[fold.key] ?: return listOf(SystemFontFace(f))
    val styles = members.flatMap { styleNamesOfFamily(mgr, it.lookupFamily) }.distinct()
    val representative = chooseRepresentative(members.map { it.lookupFamily to it.styleCount })
    return if (representative.isEmpty()) listOf(SystemFontFace(f)) else styles.map { SystemFontFace(representative, it) }
}

/** 折叠依据：真实族名来自字体 name 表，宽度来自枚举族名里的宽度词（Android condensed 等）。 */
private data class FamilyFold(
    val realFamily: String,
    val widthClass: Int,
    /** 平台能解析的枚举族名，作落库族名/槽位键。 */
    val lookupFamily: String,
    val styleCount: Int,
) {
    val key: String get() = "$realFamily|$widthClass"
}

/** 折叠缓存：系统字体运行时不变，逐族只读一次 name 表。 */
private val foldCache = HashMap<String, FamilyFold?>()
private val familyParser = FontParser()

private fun foldOf(mgr: FontMgr, family: String): FamilyFold? =
    synchronized(foldCache) { foldCache[family] } ?: runCatching<FamilyFold?> {
        mgr.matchFamily(family).use { set ->
            val count = set.count().coerceAtLeast(0)
            if (count <= 0) return@runCatching null
            val fromNameTable: String? = set.getTypeface(0)?.use { tf ->
                tf.getTableData("name")?.use { data ->
                    familyParser.familyNamesFromNameTable(data.bytes)?.latin
                }
            }
            val real = fromNameTable?.takeIf { it.isNotBlank() } ?: family
            FamilyFold(real, widthClassOf(family), family, count)
        }
    }.getOrNull().also { synchronized(foldCache) { foldCache[family] = it } }

internal fun widthClassOf(family: String): Int = SubfamilyMetric.widthClass(family) ?: 5

internal fun canonicalGroupKey(realFamily: String, family: String): String = "$realFamily|${widthClassOf(family)}"

/** CSS 通用族名是跨平台标准概念（不是具体字体名），别名折叠时优先用它作对外族名。 */
private val GenericFamilyNames = setOf("sans-serif", "serif", "monospace", "cursive", "fantasy", "system-ui")

/** 一个枚举名是组内多少个别名名的基名（`sans-serif` 是 `sans-serif-bold` 的基名）。 */
private fun aliasPrefixCount(name: String, members: List<Pair<String, Int>>): Int =
    members.count { (other, _) -> other != name && other.startsWith("$name-") }

/**
 * 组内代表族：必须从平台实际枚举到的名字里选（Android 不能用文件族名反查）。
 * 通用族名 > 别名基名（覆盖字重多）> 字面数 > 短名，避免 `arial` 抢掉 `sans-serif`。
 */
internal fun chooseRepresentative(members: List<Pair<String, Int>>): String =
    members.maxWithOrNull(
        compareBy(
            { it.first in GenericFamilyNames },
            { aliasPrefixCount(it.first, members) },
            { it.second },
            { -it.first.length },
        ),
    )?.first.orEmpty()

private fun groupedFolds(mgr: FontMgr, families: List<String>): Map<String, List<FamilyFold>> {
    val out = LinkedHashMap<String, MutableList<FamilyFold>>()
    for (family in families) {
        val fold = foldOf(mgr, family) ?: continue
        out.getOrPut(fold.key) { mutableListOf() }.add(fold)
    }
    return out
}

private fun foldedRows(mgr: FontMgr, families: List<String>): List<SystemFontFace> =
    groupedFolds(mgr, families).values.flatMap { members ->
        val representative = chooseRepresentative(members.map { it.lookupFamily to it.styleCount })
        if (representative.isEmpty()) emptyList()
        else members.flatMap { styleNamesOfFamily(mgr, it.lookupFamily) }.distinct()
            .map { SystemFontFace(representative, it) }
    }

/** 单族的字重名列表；解析不出回空（调用方落到"无字重名"单行）。 */
private fun styleNamesOfFamily(mgr: FontMgr, family: String): List<String> =
    styleNameCache(family) ?: runCatching {
        val set = mgr.matchFamily(family)
        set.use { s ->
            (0 until s.count().coerceAtLeast(0)).mapNotNull { j ->
                runCatching {
                    val style = s.getStyle(j)
                    // 字重名同样简体>繁体>日文>英文：逐 style 取 name 表用字体自带记录
                    // （与导入侧同一 [FontParser.localizedName] 口径），无表/无记录回退平台风格名。
                    val raw = styleNameZh(s, j)
                        ?: s.getStyleName(j).trim().ifBlank { styleNameOf(style) }
                    reconcileStyleName(raw, style.weight, style.slant != FontSlant.UPRIGHT)
                        .takeIf { it.isNotEmpty() }
                }.getOrNull()
            }.distinct()
        }
    }.getOrDefault(emptyList()).also { cacheStyleNames(family, it) }

/** 进程内字重名缓存：系统字体运行时不变，逐 style 读表只付一次。 */
private val styleNameCacheMap = HashMap<String, List<String>>()

private fun styleNameCache(family: String): List<String>? =
    synchronized(styleNameCacheMap) { styleNameCacheMap[family] }

private fun cacheStyleNames(family: String, names: List<String>) =
    synchronized(styleNameCacheMap) { styleNameCacheMap[family] = names }

/** 某 style 的中文字重名（nameID 17/2，[FontParser.localizedName] 分级）；无表/失败回 null。 */
private fun styleNameZh(set: org.jetbrains.skia.FontStyleSet, index: Int): String? = runCatching {
    set.getTypeface(index)?.use { tf ->
        tf.getTableData("name")?.use { data ->
            val bytes = data.bytes
            if (bytes.isEmpty()) return@runCatching null
            orilumn.reader.data.font.FontParser.localizedName(bytes, listOf(17, 2))
        }
    }
}.getOrNull()

/**
 * name 表子族名 vs 平台 `FontStyle.weight` 打架时以数值为准：可变字体与 Android 别名族
 * 的 nameID=2 恒为 Regular，实际字重只存在于字体配置/坐标里。名字与数值一致时保留字体
 * 自带的本地化名（中文「粗体」比「Bold」更好）。
 */
internal fun reconcileStyleName(raw: String?, weight: Int, italic: Boolean): String {
    val name = raw?.trim().orEmpty()
    if (name.isEmpty() || abs(SubfamilyMetric.weight(name) - weight) > 50) return styleNameOf(weight, italic)
    return if (italic && !SubfamilyMetric.italic(name)) "$name Italic" else name
}

/** 数字字重 + 倾斜 -> 展示名（name 表缺名/撒谎的回退路径）。 */
private fun styleNameOf(s: FontStyle): String = styleNameOf(s.weight, s.slant != FontSlant.UPRIGHT)

private fun styleNameOf(weight: Int, italic: Boolean): String = buildString {
    // 与 SubfamilyMetric.weight 的关键词档位一一对应，避免 700/800 都叫 Bold 而合不出两个档。
    when {
        weight <= 150 -> append("Thin")
        weight <= 250 -> append("ExtraLight")
        weight <= 350 -> append("Light")
        weight <= 450 -> append("Regular")
        weight <= 550 -> append("Medium")
        weight <= 650 -> append("SemiBold")
        weight <= 750 -> append("Bold")
        weight <= 850 -> append("ExtraBold")
        else -> append("Black")
    }
    if (italic) append(" Italic")
}
/**
 * 字体扫描指纹的 schema 版本：**指纹组成变化时递增**以主动作废既有存档（不必等系统字体变）。
 *
 * v1 → v2：指纹第二分量由「纯族名哈希」变为「族名哈希 ⊕ 平台字体文件环境哈希
 * （见 `SystemFontSource.environmentHash` / `fontFilesEnvironmentHash`）」，以检测
 * 「同族名换文件」（§8-2 加固）。老库存的是 v1 ⇒ 首次启动指纹不匹配、重扫一次。
 *
 * v2 → v3：Linux 桌面改用 fontconfig 枚举（别名族折回基族、字重名只取本族字形），
 * 与 skiko `matchFamily` 口径落库的旧行不兼容（旧行每族挂着全库两百多个假字重名）⇒ 主动作废重扫。
 *
 * v3 → v4：系统字体引入共享语种判据（[orilumn.reader.engine.skia.systemFamilyLang]：读 typeface 的
 * `cmap` 覆盖率，与导入同一 [orilumn.reader.data.font.FontClassifier]）。只保留中文/英文/通用族，
 * 旧库里的按脚本 Noto 族（数百行）要靠一次重扫的收尾清理才会消失 ⇒ 主动作废重扫。
 *
 * v4 → v5：Linux 桌面把「宽度变体」（Condensed/SemiCondensed/ExtraCondensed）按族归位——只要
 * fontconfig 里真有那一族就单列一行，同一族的字重名里不再重复宽度词。落库的族名与字重名都变了 ⇒ 重扫。
 *
 * v5 → v6：别名折叠推广到所有平台：按字体 name 表族名 + 宽度把 `sans-serif-bold` 这类
 * 配置别名折回同一族，字重改取平台 `FontStyle.weight`（可变字体 name 表恒报 Regular）。
 * 落的族名/字重名都变了 ⇒ 重扫。
 *
 * v6 → v7：对外族名集合也改成折叠后的代表族，扫描器据此清孤儿；否则已折叠掉的别名族
 * 会被「平台仍在枚举」误判为存活，旧行永远清不掉 ⇒ 重扫。
 */
const val FONT_SCAN_CACHE_VERSION = 7L

/** 计算系统字体族名集合的哈希（用于判定系统字体是否变化） */
fun systemFontFamilyHash(): Long = systemFontFamilyHashOf(systemFontFamilies())

/**
 * 对**已经枚举好的**族名快照算哈希。
 *
 * 扫描体必须用它与自己实际扫描的 `families` 快照配对写指纹：收尾时再读一次
 * [systemFontFamilies] 可能读到扫描期间变化后的新集合，把旧数据贴上新手印，
 * 下次检测就会误判「已是最新」而跳过，已卸载族的残留行也再没人清。
 */
fun systemFontFamilyHashOf(families: List<String>): Long {
    // 0x9e3779b97f4a7c15（FNV 黄金比例种子）超出 Long.MAX_VALUE，取其二补（两的补码）负字面量。
    var h: Long = -0x61c8864680b583ebL
    for (f in families) {
        h = h xor f.hashCode().toLong()
        h *= 1099511628211L
    }
    return h
}
