package orilumn.reader.ui.shelf

import kotlinx.coroutines.flow.Flow

/**
 * 书架数据源抽象：shared-ui 不依赖宿主数据库实现（Android/桌面均由 SQLDelight 的 LibraryDb 按此契约提供）。
 */
interface ShelfRepository {
    /** 书架书目流（按给定排序）。 */
    fun books(sort: ShelfSort): Flow<List<ShelfBook>>

    /** 用户建的标签（分类）流；「全部 / 未分类」是筛选视图，不在其中。 */
    fun tags(): Flow<List<ShelfTag>>

    /** 书与标签的关联流（多对多）。 */
    fun bookTagLinks(): Flow<List<ShelfBookTagLink>>

    /** 新建标签；同名（忽略大小写）已存在时返回原标签。 */
    suspend fun createTag(name: String): ShelfTag

    /** 改名只改标签名；书、阅读记录和已挂的书都不动。 */
    suspend fun renameTag(id: Long, name: String)

    /** 删除标签：只清它挂在书上的关联，书和阅读记录都保留。 */
    suspend fun deleteTag(id: Long)

    /** 覆盖一本书的标签集合（给书打多个标签时逐本调用）。 */
    suspend fun replaceBookTags(bookId: Long, tagIds: Set<Long>)

    /** 一次性返回全库（用于导入查重等非流式场景）。 */
    suspend fun allBooks(): List<ShelfBook>

    /** 从书架删除一本书（含其阅读进度）。 */
    suspend fun delete(id: Long)

    /** 记录一次「打开阅读」时间戳（刷新「阅读优先」排序）。 */
    suspend fun touchRead(id: Long)
}