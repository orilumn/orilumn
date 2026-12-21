package orilumn.reader.data.annotation

/**
 * 标注读写接口（共享层唯一入口）。数据库只是它的一个实现；将来若做「可导出的附件」，
 * 可在接口下再挂一个实现，不必改上层。
 *
 * 所有区间都是章内原书字符偏移，与 PageSlice / ReadingLocator 同口径。
 */
interface AnnotationStore {
    /** 本章全部标注，按起点、id 升序（同起点时先加的在前）。 */
    suspend fun annotationsForChapter(bookId: Long, chapter: Int): List<Annotation>

    /** 全书标注，按章序、章内起点、id 升序（标注清单用，不必为远章排版）。 */
    suspend fun annotationsForBook(bookId: Long): List<Annotation>

    /** 命中包含 [charOffset] 的最后一条（同起点时后加的优先）；没有则 null。 */
    suspend fun annotationAt(bookId: Long, chapter: Int, charOffset: Int): Annotation?

    /** 新增并返回带数据库 id 的记录。 */
    suspend fun addAnnotation(annotation: Annotation): Annotation

    /** 按 id 更新类型 / 颜色 / 批注文本；锚点（书/章/区间）不变。 */
    suspend fun updateAnnotation(annotation: Annotation)

    /** 删除并留墓碑（[DeletedAnnotation]）：删除传播靠它（导出附件、读回合并）。 */
    suspend fun deleteAnnotation(id: Long)

    /** 删全书标注；**不留墓碑**（书本身不跨端流转），并清理该书残留的墓碑。 */
    suspend fun deleteAnnotationsForBook(bookId: Long)

    /**
     * 本书全部已删笔记（墓碑，按删除时间序）：导出写 EPUB 书内附件用，
     * 读回按时间戳合并删本地记录（可行性分析 §0.1 第 2、8 条）。
     */
    suspend fun deletedAnnotationsForBook(bookId: Long): List<DeletedAnnotation>

    /**
     * 只回填原文摘录（[Annotation.quote]）：**不碰 updatedAt**。摘录回填不是用户编辑——
     * 走 [updateAnnotation] 会把修改时间刷成「开书那一刻」，对读回合并仲裁是假信号
     * （可行性分析 §1.1 缺口）。
     */
    suspend fun backfillAnnotationQuote(id: Long, quote: String)
}
