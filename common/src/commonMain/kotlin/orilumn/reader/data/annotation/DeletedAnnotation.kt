package orilumn.reader.data.annotation

/**
 * 已删笔记记录（墓碑，schema v23，迁移 22.sqm）：删除后记下身份与删除时间。
 *
 * 删除原本是硬 DELETE 零痕迹，跨端「删除传播」无所凭据。现在删除时写一条墓碑，
 * 导出时写进 EPUB 书内附件（uuid + 删除时间），读回按时间戳合并删本地记录
 * （读回是后续期，见可行性分析 §0.1 第 2、8 条）。
 *
 * 删书不留墓碑：书本身不跨端流转，墓碑没有意义，只清理该书残留
 * （[orilumn.reader.data.db.LibraryDb] 的删书路径）。
 */
data class DeletedAnnotation(
    val uuid: String,
    val bookId: Long,
    val deletedAt: Long,
)