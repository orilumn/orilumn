package orilumn.reader.data.bookmark

/** 已删书签记录（墓碑，schema v27）：删除传播与防复活用。删书不留墓碑。 */
data class DeletedBookmark(
    val uuid: String,
    val bookId: Long,
    val deletedAt: Long,
)
