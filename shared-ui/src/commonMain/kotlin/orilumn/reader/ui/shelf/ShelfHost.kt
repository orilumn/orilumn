package orilumn.reader.ui.shelf

import androidx.compose.ui.graphics.ImageBitmap
import io.github.vinceglb.filekit.PlatformFile

/** 扫描得到的书元数据（用于导入查重；失败返回 null）。 */
data class ScannedShelfBook(
    val title: String,
    val author: String?,
    val uid: String? = null,
    val derivedFromUid: String? = null,
    val derivedEditionId: String? = null,
) {
    fun toImportBookKey(): orilumn.reader.data.epub.ImportBookKey =
        orilumn.reader.data.epub.ImportBookKey(
            title = title,
            author = author,
            uid = uid,
            derivedFromUid = derivedFromUid,
            derivedEditionId = derivedEditionId,
        )
}

/** 一轮导入的结果：成功/失败计数 + 聚合的重复项（title 供提示）。 */
data class ImportOutcome(
    val imported: Int = 0,
    val failed: Int = 0,
    val duplicates: List<Pair<PlatformFile, String>> = emptyList(),
)

/**
 * 宿主能力抽象：shared-ui 只持有协议，实现在各宿主壳（Android/桌面）。
 * 导入/封面读取等平台绑定能力收敛在这里，UI 层其余部分全部通用。
 */
interface ShelfHost {
    /** 解析用户所选文件的元数据（标题/作者），解析失败返回 null（不落库、不拷贝）。 */
    suspend fun scan(file: PlatformFile): ScannedShelfBook?

    /**
     * 导入一本书。`overwrite=true` 时宿主沿用同名旧书记录，替换书文件并合并新文件的书内附件。
     * 返回是否成功。
     */
    suspend fun import(file: PlatformFile, overwrite: Boolean): Boolean

    /**
     * 读取封面：按 [ShelfBook.coverRef] 解码成位图；null 表示无封面或解码失败（UI 回退占位符）。
     *
     * [targetWidthPx] 是当前显示宽度，宿主按它采样解码，避免把整张缩略图/原图解成远大于
     * 书架格子的位图。
     */
    suspend fun loadCover(coverRef: String?, targetWidthPx: Int): ImageBitmap?

    /**
     * 静默补齐存量书的书架缩略图：不阻塞列表、不提示，已有缩略图/无封面直接跳过。
     * 书架每次拿到新的书目列表时调用，宿主自行去重并放到后台做。
     */
    fun ensureCoverThumbnails(books: List<ShelfBook>) = Unit

    /** 打开一本书进入阅读面（宿主负责导航）。 */
    fun openBook(book: ShelfBook)
}