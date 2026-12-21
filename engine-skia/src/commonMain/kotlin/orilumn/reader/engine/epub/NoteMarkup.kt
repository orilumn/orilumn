package orilumn.reader.engine.epub

import orilumn.reader.engine.NotePopup
import orilumn.reader.engine.html.MarkupElement

/**
 * 弹注（脚注）标记文法与章末落位（可行性分析 §3.5，EPUB 3 noteref/footnote）。
 *
 * 文法（EPUB 3 规范 + Apple Books / Moon+ 等阅读器的事实识别依据）：
 * - 引用锚点 `<a class="orilumn-note-ref" id="orilumn-ref-<uuid>" …><sup>[N]</sup></a>`
 *   插在批注区间终点；
 * - 注释容器 `<aside class="orilumn-note" id="orilumn-note-<uuid>" …><p><a …>↩</a>…（可带
 *   `<q>摘录</q>`）批注文字…</p></aside>` 统一放章末（保证与标记同文档，兼容弹窗要求）。
 * - id 用 uuid 派生，天然唯一；回链指回引用锚点。
 *
 * 生成样式是导出产物的书本层装饰（只进章 `<head>` 末尾），只装饰自家类；
 * **不得写 display:none**——Calibre 查看器默认不隐藏 aside，用书内 CSS 隐藏会把弹窗
 * 内容也藏掉（§3.5 阅读器表现表，社区帖已证实）。Orilumn 自己隐藏自家 aside 走 P3-3。
 *
 * 属于排版层（上）的导出侧树操作：纯内存，不碰磁盘、不碰渲染。
 */
internal object NoteMarkup {

    /** 引用锚点类名；兼作幂等守卫记号（章里已有该类 = 插过标记，不再插）。 */
    const val REF_CLASS = "orilumn-note-ref"

    /** 注释容器类名（Orilumn P3-3 只隐藏自家这个类，书自带脚注不动）。 */
    const val NOTE_CLASS = "orilumn-note"

    /** `<head>` 末尾追加的生成样式：只装饰、不隐藏（§3.5）。 */
    const val GENERATED_STYLE =
        "aside.orilumn-note{font-size:smaller;line-height:1.4}" +
        "a.orilumn-note-ref,a.orilumn-note-back{text-decoration:none}"

    /** 引用锚点：`<a class="orilumn-note-ref" …><sup>[N]</sup></a>`。 */
    fun refNode(uuid: String, label: String): MarkupElement = MarkupElement(
        "a",
        attrs = linkedMapOf(
            "class" to REF_CLASS,
            "id" to "orilumn-ref-$uuid",
            "epub:type" to "noteref",
            "role" to "doc-noteref",
            "href" to "#orilumn-note-$uuid",
        ),
        children = listOf(MarkupElement("sup", children = listOf(MarkupElement("#text", text = label)))),
    )

    /** 注释容器：回链 +（可选）摘录 + 批注文字，全部在 `<p>` 内；批注文字原样。 */
    fun asideNode(uuid: String, quote: String?, note: String): MarkupElement {
        val back = MarkupElement(
            "a",
            attrs = linkedMapOf(
                "class" to "orilumn-note-back",
                "href" to "#orilumn-ref-$uuid",
                "role" to "doc-backlink",
            ),
            children = listOf(MarkupElement("#text", text = "↩")),
        )
        val inner = ArrayList<MarkupElement>()
        inner += back
        inner += MarkupElement("#text", text = " ")
        if (quote != null) {
            inner += MarkupElement("q", children = listOf(MarkupElement("#text", text = quote)))
            inner += MarkupElement("#text", text = " ")
        }
        inner += MarkupElement("#text", text = note)
        return MarkupElement(
            "aside",
            attrs = linkedMapOf(
                "class" to NOTE_CLASS,
                "id" to "orilumn-note-$uuid",
                "epub:type" to "footnote",
                "role" to "doc-footnote",
            ),
            children = listOf(MarkupElement("p", children = inner)),
        )
    }

    /**
     * 批注统一追加到章末（根 body 的最后几个孩子）。根是不可变树，按复制惯例出
     * 新根；aside 的 parent 一次链齐（与 [MarkupInsertions] 同规矩）。
     */
    fun withAsides(root: MarkupElement, asides: List<MarkupElement>): MarkupElement {
        if (asides.isEmpty()) return root
        val children = root.children
        val copy = root.copyNode(children = children + asides)
        // 全部孩子重链到新根（与 ChapterAnchorMap 复制惯例同规矩）：旧孩子的 parent
        // 也指向新根，树交给依赖 parent 链的代码时祖先链不断（审查 §7.2-1）。
        for (c in children) c.parent = copy
        for (a in asides) a.parent = copy
        return copy
    }

    /**
     * 是不是自家注释容器：`aside` 且 class 含 [NOTE_CLASS]。排版层的隐藏判定与弹窗识别
     * 共用这一个口径（P3-3：自家 aside 不进正文流；书自带脚注没有这个类，不受影响）。
     */
    fun isOwnNoteAside(el: MarkupElement): Boolean =
        el.tag == "aside" && el.attrs["class"]?.splitToSequence(' ')?.any { it == NOTE_CLASS } == true

    /**
     * 从注释容器抽弹窗内容：跳过回链 `<a>`，`<q>` 作摘录，其余文字拼成批注（去首尾空白）。
     * 摘录与批注都空 → null（没有可弹的东西）。文法外结构按同一口径尽力抽，不猜。
     */
    fun extractNoteContent(aside: MarkupElement): NotePopup? {
        var excerpt: String? = null
        val note = StringBuilder()
        fun textOf(n: MarkupElement) {
            if (n.isText) note.append(n.text)
            else for (c in n.children) textOf(c)
        }
        fun walk(n: MarkupElement) {
            if (n.tag == "a") return // 回链不进弹窗
            if (n.isText) {
                note.append(n.text)
                return
            }
            if (n.tag == "q") {
                val q = StringBuilder()
                fun qText(x: MarkupElement) {
                    if (x.isText) q.append(x.text)
                    else for (c in x.children) qText(c)
                }
                for (c in n.children) qText(c)
                excerpt = q.toString().trim().ifEmpty { null }
                return
            }
            for (c in n.children) walk(c)
        }
        walk(aside)
        val trimmed = note.toString().trim()
        if (trimmed.isEmpty() && excerpt == null) return null
        return NotePopup(excerpt, trimmed)
    }
}