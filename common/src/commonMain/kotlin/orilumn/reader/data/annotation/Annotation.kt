package orilumn.reader.data.annotation

/**
 * 标注类型。`wire` 是数据库里的稳定字符串；枚举改名不改变已存数据。
 *
 * 只有两类：高亮与划线。**批注不是第三种类型**，它是这两类记录上附带的文字
 * （`note` 非空即「带批注的标注」）——同一段文字只可能有一种墨迹，多一种类型
 * 只会让「这段既有高亮又有批注」变成两条互不相干的记录。
 */
enum class AnnotationKind(val wire: String) {
    Highlight("highlight"),
    Underline("underline"),
    ;

    companion object {
        /**
         * 未知值按高亮处理而不是抛错：老库可能留着已废弃的类型（v2 试验期短暂存过
         * `note`，迁移 9→10 已统一改写成高亮），导入外部数据也不该让整个书架打不开。
         */
        fun fromWire(wire: String): AnnotationKind =
            entries.firstOrNull { it.wire == wire } ?: Highlight
    }
}

/**
 * 划线（[AnnotationKind.Underline]）的线型。`wire` 是数据库里的稳定字符串；
 * 只对划线有效，高亮忽略本字段。
 *
 * - [Straight]：基线下方的实线（默认，也是老数据缺列时的取值）；
 * - [Wavy]：基线下方的波浪线；
 * - [Dashed]：基线下方的虚线。
 *
 * 曾经有过「删除线」一档，因为和审阅视图里表示删字的红色删除线撞脸，已整体移除；
 * 老数据里的 `"strike"` 按未知值落回实线。
 */
enum class AnnotationLineStyle(val wire: String) {
    Straight("straight"),
    Wavy("wavy"),
    Dashed("dashed"),
    ;

    companion object {
        /** 未知 / 空值一律按实线下划线（老数据兼容，不抛错）。 */
        fun fromWire(wire: String?): AnnotationLineStyle =
            entries.firstOrNull { it.wire == wire } ?: Straight
    }
}

/**
 * 文本标注：锚点是「章号 + 章内字符区间 [charStart, charEnd)」，与 PageSlice / ReadingLocator 同源。
 *
 * 颜色是创建当时的 ARGB 快照；改调色板不会回溯已有标注。`note` 供 v2 批注使用。
 * 标注之间不互相引用，也不随排版参数（字号 / 边距 / 主题 / 旋转）漂移。
 */
data class Annotation(
    val id: Long = 0,
    val bookId: Long,
    val chapter: Int,
    val charStart: Int,
    val charEnd: Int,
    val kind: AnnotationKind,
    val color: Int? = null,
    /** 划线线型（实线 / 波浪 / 虚线）；高亮忽略。老数据缺列 = 实线。 */
    val lineStyle: AnnotationLineStyle = AnnotationLineStyle.Straight,
    val note: String? = null,
    /**
     * 创建当时的原文摘录（清单行显示，方案 D-24）。老记录（v1 已有标注）为空，
     * 翻到该章时按章节文本回填一次；仍未回填时清单显示「（无摘录）」。
     */
    val quote: String? = null,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    /**
     * 跨端身份（schema v23）：新建批注赋随机 UUID v4；存量行迁移时按设备本地确定性派生
     * 回填（同一条老笔记在不同终端派生值不同——存量数据的天花板，见可行性分析 §0.1 第 7 条）。
     * 导出附件与跨端合并对账用它；可空仅为兼容未回填的老行，回填后恒非空。
     */
    val uuid: String? = null,
    /**
     * 位置待确认（schema v25）：读回核对（可行性分析 §3.2.1）定不住这条笔记的区间
     * （摘录找不到 / 多处命中置信不足）时标上；清单显示「位置待确认」，旧锚点保留。
     * 核对通过、或用户拖过区间（手动指定）即清；整条替换（读回合并）时随附件清零。
     */
    val positionUnverified: Boolean = false,
) {
    init {
        require(charStart >= 0) { "charStart 不能为负：$charStart" }
        require(charEnd > charStart) { "charEnd 必须大于 charStart：[$charStart, $charEnd)" }
    }
}
