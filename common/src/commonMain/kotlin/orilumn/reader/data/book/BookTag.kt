package orilumn.reader.data.book

/**
 * 书架分组（标签）：分组不是文件夹，一本书可以同时挂在多个标签下。
 * 标签名大小写不敏感且唯一，由数据层保证；同一本书同一个标签只保留一条关联。
 */
data class BookTag(
    val id: Long,
    val name: String,
)

/** 书与标签的多对多关联（标签删除时只清关联，书本身保留）。 */
data class BookTagLink(
    val bookId: Long,
    val tagId: Long,
)
