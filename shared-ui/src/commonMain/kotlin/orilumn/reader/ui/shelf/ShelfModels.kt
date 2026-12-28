package orilumn.reader.ui.shelf

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * 书架条目：shared-ui 面向 UI 的书目模型（宿主数据层映射而来，纯数据；对应 app `data/book/Book` 的 UI 侧形态）。
 */
data class ShelfBook(
    val id: Long,
    val title: String,
    val author: String? = null,
    val filePath: String,
    val addedAt: Long = 0L,
    /** 封面本地引用（宿主可读的路径/uri）；null 表示无封面或需占位。 */
    val coverRef: String? = null,
    /** 最近一次打开阅读的时间戳（ms）；用于「阅读优先」排序。 */
    val readTime: Long? = null,
    /** 谱系：原书出版标识（判重用）。 */
    val sourceUid: String? = null,
    /** 谱系：派生自的原书 uid（非派生书为 null）。 */
    val derivedFromUid: String? = null,
    /** 谱系：派生书的独立导出身份 UUID（非派生书为 null）。 */
    val derivedEditionId: String? = null,
) {
    /** 派生版（烘焙修订后导出）：独立成书，不与同名原书互相覆盖。 */
    val isDerived: Boolean
        get() = orilumn.reader.data.epub.isDerivedEdition(derivedFromUid, derivedEditionId)

    /**
     * 是否与「另一本书」算同一本：书名（忽略大小写）且作者一致。
     * null 作者按空串比较，避免「同名不同作者」或「缺作者」误判。
     */
    fun sameBookAs(otherTitle: String, otherAuthor: String?): Boolean =
        title.equals(otherTitle, ignoreCase = true) &&
            (author ?: "").equals(otherAuthor ?: "", ignoreCase = true)

    fun toImportBookKey(): orilumn.reader.data.epub.ImportBookKey =
        orilumn.reader.data.epub.ImportBookKey(
            title = title,
            author = author,
            uid = sourceUid,
            derivedFromUid = derivedFromUid,
            derivedEditionId = derivedEditionId,
        )
}

/**
 * 书架分类（标签）：分类不是文件夹，一本书可以同时挂在多个标签下。
 * 下拉里的「全部 / 未分类」是筛选视图，不是可删除的标签。
 */
data class ShelfTag(
    val id: Long,
    val name: String,
)

/** 书与标签的多对多关联；删标签只清关联，不删书。 */
data class ShelfBookTagLink(
    val bookId: Long,
    val tagId: Long,
)

/** 分类下拉的筛选值：0 = 未分类（一本标签都没有），正数 = 用户分类 id。 */
object ShelfTagFilter {
    const val Untagged = 0L
}

/** 所有可勾选项：未分类 + 用户分类。 */
fun allTagFilterIds(tags: List<ShelfTag>): Set<Long> =
    setOf(ShelfTagFilter.Untagged) + tags.map { it.id }

/**
 * 按勾选的分类筛选书目（纯函数）：命中任一勾选分类即显示；一个都不勾 = 未选中，显示空列表。
 */
fun filterBooksByTag(
    books: List<ShelfBook>,
    tagIdsByBook: Map<Long, Set<Long>>,
    selectedIds: Set<Long>,
): List<ShelfBook> {
    if (selectedIds.isEmpty()) return emptyList()
    return books.filter { book ->
        val bookTags = tagIdsByBook[book.id].orEmpty()
        (ShelfTagFilter.Untagged in selectedIds && bookTags.isEmpty()) ||
            bookTags.any { it in selectedIds }
    }
}

/** 持久化格式：空选写成 `none`，避免和「从未设置」的 null 混淆。 */
fun encodeTagFilter(ids: Set<Long>): String =
    if (ids.isEmpty()) "none" else ids.sorted().joinToString(",")

fun decodeTagFilter(raw: String?): Set<Long>? = when {
    raw.isNullOrEmpty() -> null
    raw == "none" -> emptySet()
    else -> raw.split(',')
        .mapNotNull { it.trim().toLongOrNull() }
        .toSet()
        .takeIf { it.isNotEmpty() }
}

/**
 * 「分类」弹窗里一个标签的三种状态：
 * - Checked：黑勾，给全部选中书加上；
 * - Unchecked：不打勾，从全部选中书移除；
 * - Partial：灰勾，打开时部分选中书带这个分类、另一部分不带，点按时能回到原始灰态。
 *
 * 只有初始就是灰勾的行参与三态循环（灰→全选→清空→灰）；本来整齐的行继续在黑勾/空框间切换。
 * 新分类由「+」按钮显式加入本地列表，确定后才真正建类。
 */
enum class TagSelectState {
    Unchecked,
    Partial,
    Checked;

    fun next(initial: TagSelectState = this): TagSelectState = when {
        initial == Partial -> when (this) {
            Partial -> Checked
            Checked -> Unchecked
            Unchecked -> Partial
        }
        else -> when (this) {
            Checked -> Unchecked
            else -> Checked
        }
    }
}

/** 「分类」弹窗里的一行；所有改动先留在本地，确定时才统一落库。 */
data class TagAssignment(
    val tagId: Long,
    val name: String,
    val state: TagSelectState,
    val initialState: TagSelectState,
    val originalName: String,
    val isNew: Boolean = false,
)

/** 书架排序：导入 / 阅读 / 书名（文案统一两字，避免顶栏分类按钮左右跳动）。 */
enum class ShelfSort { Added, Read, Name }

/** 书架视图：封面网格 ↔ 图片列表。 */
enum class ShelfView { Grid, CoverList }

/**
 * 宿主给出的稳定设备类别（用户层）：只描述设备形态，不描述窗口当前宽度。
 *
 * 书架封面尺寸按这个类别换算，桌面拖窗口时类别不变，封面尺寸也不会跟着变。
 */
enum class ShelfScreenClass { Phone, Tablet, Desktop }

private data class ShelfCoverRange(val minDp: Int, val maxDp: Int)

private val shelfCoverRanges = mapOf(
    ShelfScreenClass.Phone to ShelfCoverRange(96, 168),
    ShelfScreenClass.Tablet to ShelfCoverRange(120, 216),
    ShelfScreenClass.Desktop to ShelfCoverRange(144, 264),
)

/**
 * 把读者的封面档位（0..100）换算成当前设备类别下的封面宽度。
 *
 * 50 落在各设备范围的中点；越界档位一律夹紧，保证旧档或脏档不会画出离谱尺寸。
 * 纯函数，不读窗口尺寸。
 */
fun shelfCoverWidth(screenClass: ShelfScreenClass, size: Int): Dp {
    val range = shelfCoverRanges.getValue(screenClass)
    val clamped = size.coerceIn(0, 100)
    val width = range.minDp + (range.maxDp - range.minDp) * clamped / 100
    return width.dp
}

/**
 * 书架缩略图长边上限（px）：该类设备滑块最大档的封面宽 × 2:3 封面高 × 屏幕密度。
 *
 * 书架只显示缩略图，阅读封面另用原图；缩略图按这个上限一次做好，之后拖窗口/换列数
 * 都只是缩放显示，不会再解码原图。Android 传实际密度，桌面按 Retina 的 2 倍取上限。
 */
fun shelfCoverThumbMaxSidePx(screenClass: ShelfScreenClass, density: Float): Int {
    val maxWidthDp = shelfCoverWidth(screenClass, 100).value
    val maxHeightDp = maxWidthDp * 1.5f
    return (maxHeightDp * density.coerceIn(0.5f, 4f)).roundToInt().coerceAtLeast(1)
}

/** 排序的展示文案。 */
fun ShelfSort.label(): String = when (this) {
    ShelfSort.Added -> "导入时间"
    ShelfSort.Read -> "阅读时间"
    ShelfSort.Name -> "书籍名称"
}

/** 排序循环切换：导入 → 阅读 → 书名 → 导入。 */
fun ShelfSort.next(): ShelfSort = when (this) {
    ShelfSort.Added -> ShelfSort.Read
    ShelfSort.Read -> ShelfSort.Name
    ShelfSort.Name -> ShelfSort.Added
}

/** 单本导入的摘要文案（纯逻辑，对齐原 MainActivity.importSummary）。 */
fun importSummary(ok: Int, fail: Int): String = when {
    ok == 0 && fail == 0 -> "未选择可导入的书籍"
    ok == 0 -> "导入失败：$fail 本未导入"
    fail == 0 -> "已加入书架 $ok 本"
    else -> "导入成功 $ok 本，失败 $fail 本"
}

/** 「跳过重复」时的摘要文案（对齐原 MainActivity.onOverwriteSkip）。 */
fun skipDuplicatesSummary(priorOk: Int, priorFail: Int, skipped: Int): String = buildString {
    append("导入成功 ")
    append(priorOk)
    append(" 本")
    if (priorFail > 0) {
        append("，失败 ")
        append(priorFail)
        append(" 本")
    }
    append("，跳过重复 ")
    append(skipped)
    append(" 本")
}