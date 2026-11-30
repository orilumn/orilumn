package orilumn.reader.ui.shelf

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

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
) {
    /**
     * 是否与「另一本书」算同一本：书名（忽略大小写）且作者一致。
     * null 作者按空串比较，避免「同名不同作者」或「缺作者」误判。
     */
    fun sameBookAs(otherTitle: String, otherAuthor: String?): Boolean =
        title.equals(otherTitle, ignoreCase = true) &&
            (author ?: "").equals(otherAuthor ?: "", ignoreCase = true)
}

/**
 * 书架分组（标签）：分组不是文件夹，一本书可以同时挂在多个标签下。
 * 下拉里的「全部 / 未分组」是筛选视图，不是可删除的标签。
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

/** 分组下拉的筛选值：-1 = 全部，0 = 未分组（一本标签都没有），正数 = 标签 id。 */
object ShelfTagFilter {
    const val All = -1L
    const val Untagged = 0L
}

/** 按当前分组筛选书目；纯函数，供界面与单测共用。 */
fun filterBooksByTag(
    books: List<ShelfBook>,
    tagIdsByBook: Map<Long, Set<Long>>,
    filterId: Long,
): List<ShelfBook> = when (filterId) {
    ShelfTagFilter.All -> books
    ShelfTagFilter.Untagged -> books.filter { tagIdsByBook[it.id].isNullOrEmpty() }
    else -> books.filter { filterId in tagIdsByBook[it.id].orEmpty() }
}

/**
 * 「分组」弹窗里一个标签的三种状态：
 * - Checked：黑勾，给全部选中书加上；
 * - Unchecked：不打勾，从全部选中书移除；
 * - Partial：灰勾，保持每本书原来的标签不动（打开时部分书带这个标签就是这态）。
 *
 * 点击按「部分 → 全选 → 清空 → 部分」循环。新分组由「+」按钮显式创建后才会出现在列表里。
 */
enum class TagSelectState {
    Unchecked,
    Partial,
    Checked;

    fun next(): TagSelectState = when (this) {
        Partial -> Checked
        Checked -> Unchecked
        Unchecked -> Partial
    }
}

/** 「分组」弹窗里的一行；initial 是打开时的状态，state 是读者当前点到的状态。 */
data class TagAssignment(
    val tagId: Long,
    val name: String,
    val initial: TagSelectState,
    val state: TagSelectState,
)

/** 把弹窗里的勾选变化落到一本书的标签集合上；灰勾一律表示不改原有标签。 */
fun tagsAfterAssignment(
    existing: Set<Long>,
    rows: List<TagAssignment>,
): Set<Long> {
    val result = existing.toMutableSet()
    rows.forEach { row ->
        if (row.state == row.initial) return@forEach
        val id = row.tagId
        when (row.state) {
            TagSelectState.Checked -> result += id
            TagSelectState.Unchecked -> result -= id
            TagSelectState.Partial -> Unit // 灰勾：每本书保持原样
        }
    }
    return result
}

/** 书架排序：导入 / 阅读 / 书名（文案统一两字，避免顶栏分组按钮左右跳动）。 */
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

/** 排序的展示文案（导入/阅读/书名，统一两字）。 */
fun ShelfSort.label(): String = when (this) {
    ShelfSort.Added -> "导入"
    ShelfSort.Read -> "阅读"
    ShelfSort.Name -> "书名"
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