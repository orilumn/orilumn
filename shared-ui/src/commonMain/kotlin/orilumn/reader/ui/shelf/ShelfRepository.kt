package orilumn.reader.ui.shelf

import kotlinx.coroutines.flow.Flow
import orilumn.reader.data.source.BookSource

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

    // ---- 远程书库（书库源链接；共享数据层 BookSource） ----

    /** 已配置的远程书库链接流（按名称忽略大小写排序）。 */
    fun bookSources(): Flow<List<BookSource>>

    /** 新建书库链接；名称空或地址不合法抛 IllegalArgumentException。 */
    suspend fun createBookSource(
        name: String,
        url: String,
        username: String? = null,
        password: String? = null,
    ): BookSource

    /** 编辑书库链接（id 不存在抛 IllegalArgumentException）。 */
    suspend fun updateBookSource(
        id: Long,
        name: String,
        url: String,
        username: String? = null,
        password: String? = null,
    )

    /** 删除书库链接：只删配置，本地书与阅读记录不受影响。 */
    suspend fun deleteBookSource(id: Long)

    /** 记录该源最后使用的目录；再次进入该源时直接到那里。 */
    suspend fun updateSourceLastFeed(sourceId: Long, url: String)

    /** 该远程书库下已导入本地的书的条目 remoteId 集合（随库变化推送；目录条目「已在本地」标记用）。 */
    fun observeSourceRemoteIds(sourceId: Long): Flow<Set<String>>

    /**
     * 远程书下载导入成功后记绑定（remoteId ↔ 本地书 id）；删源或删书时连带清理。
     * `libraryId`/`remoteBookId` 是 Calibre 批注同步要用的库号与书号（从下载链接解出，
     * 解不出为 null——同步入口对该书不可用）。
     */
    suspend fun recordSourceLink(
        bookId: Long,
        sourceId: Long,
        remoteId: String,
        format: String?,
        libraryId: String? = null,
        remoteBookId: String? = null,
    )
}