package orilumn.reader.data.revision

/** 已删正文修订记录（墓碑，schema v27）：删除传播与防复活用。删书不留墓碑。 */
data class DeletedRevision(
    val uuid: String,
    val bookId: Long,
    val deletedAt: Long,
)
