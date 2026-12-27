package orilumn.reader.engine.html

/**
 * [MarkupElement] → XHTML 片段（保真序列化，结构与原文标签往返用）。
 *
 * 解析层会把不认识的标签脱壳、只留白名单属性；渲染只认 `tag` / `attrs`，但保真输出需要把
 * 没改到的结构原样写回去。所以本序列化器优先用解析时记下的 [MarkupElement.sourceTag] /
 * [MarkupElement.sourceAttrs]；新建 / 换过标签的节点没有这两项，退回语义 `tag` / `attrs`。
 *
 * 属于排版层（下）：纯字符串拼装，不碰文件系统，可 JVM 单测。
 */
object MarkupXhtmlWriter {

    /** XHTML 空元素：必须自闭合，不能写成 `<br></br>`。 */
    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr",
    )

    fun writeChildren(parent: MarkupElement): String = buildString {
        for (child in parent.children) writeNode(child)
    }

    /** 把 [node] 写进当前 [StringBuilder]（由 [writeChildren] 创建）。 */
    private fun StringBuilder.writeNode(node: MarkupElement) {
        if (node.tag == "#text") {
            appendEscapedText(node.text)
            return
        }
        // 解析器脱壳的未知标签：tag 为空、原始标签名在 sourceTag。
        val tag = node.sourceTag ?: node.tag
        if (tag.isEmpty()) {
            for (child in node.children) writeNode(child)
            return
        }
        val attrs = node.sourceAttrs ?: node.attrs
        append('<').append(tag)
        for ((key, value) in attrs) {
            if (key.isEmpty()) continue
            append(' ').append(key).append("=\"")
            appendEscapedAttr(value)
            append('"')
        }
        val selfClosing = tag.lowercase() in VOID_TAGS && node.children.isEmpty() && node.text.isEmpty()
        if (selfClosing) {
            append(" />")
            return
        }
        append('>')
        appendEscapedText(node.text)
        for (child in node.children) writeNode(child)
        append("</").append(tag).append('>')
    }

    private fun StringBuilder.appendEscapedText(text: String) {
        for (c in text) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                else -> append(c)
            }
        }
    }

    private fun StringBuilder.appendEscapedAttr(text: String) {
        for (c in text) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(c)
            }
        }
    }
}
