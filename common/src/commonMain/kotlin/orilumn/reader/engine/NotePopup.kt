package orilumn.reader.engine

/**
 * 弹注弹窗内容（P3-3，可行性分析 §3.5 / §5）：点按自家 noteref 时从书内 aside 抽出的内容。
 *
 * [excerpt] 是导出时写进 `<q>` 的摘录（可空）；[note] 是批注文字（原样）。
 * 弹窗属用户层（浮层由共享 UI 画），引擎只负责命中识别与内容抽取（分层约束 §3）。
 */
data class NotePopup(val excerpt: String?, val note: String)