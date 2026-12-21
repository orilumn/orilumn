package orilumn.reader.engine.html

/**
 * Parsed chapter: the semantic [MarkupElement] body tree plus the CSS sources collected alongside it
 * (pure logic, zero Android dependency, JVM unit-testable).
 *
 * For a reflowable reader the chapter's author CSS is split into embedded `<style>` blocks and
 * linked stylesheets (`<link rel="stylesheet" href>`). Both are surfaced raw here; linked `href`s are
 * resolved relative to the chapter by the caller (e.g. [orilumn.reader.engine.BookDocumentController])
 * through the epub resource reader. The body [tree] is identical to what [HtmlTreeConverter.convert]
 * returns, so rendering code that only needs the tree can keep using the legacy method untouched.
 */
class ParsedChapter(
    val tree: MarkupElement,
    val styles: List<String>,
    val linkHrefs: List<String>,
    /**
     * CFI 生成守卫①（P4-5）：body 树里存在与 DOM 子节点计数分歧的结构——
     * 文本跨注释/CDATA/PI 合并（DOM 拆成两个文本节点、我们并成一个，文本子节点序分叉），
     * 或 body 内 `<style>`/`<script>` 之类被剥丢（DOM 仍计为元素子节点）。
     * 为真时 CFI 生成一律 fail-closed（宁可不定位也不错位）。见 [HtmlTreeConverter]。
     */
    val cfiDivergence: Boolean = false,
    /**
     * CFI 生成守卫②（P4-5）：body 在 html 元素子节点里的 CFI 偶数步（`2*(i+1)`）。
     * 解析器归一化为 head+body → 典型 = 4；文档基准 CFI 前导 `/2/4` 只在它成立时可读
     * （引擎侧 CFI 解析器的文档基准同样定死 [2,4]）。≠4（畸形结构找不到 body，恒 0）
     * → CFI 生成 fail-closed。
     */
    val bodyStep: Int = 0,
)