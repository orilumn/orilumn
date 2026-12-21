package orilumn.reader.desktop

/**
 * 等章节文本就绪再取整章全文（desktopApp 测试助手）。
 *
 * 引擎契约：[DesktopReaderHost.textOf] 在 prepare 未就绪时返回 null（`ChapterText.kt`：
 * 「prepare 尚未就绪（未开章/已驱逐）时返回 null，调用方按『暂不可选』处理，不要拿空串冒充成功」）。
 * 整章文本投影由后台协程计算（`BookDocumentController.scheduleChapterTextProjection`，大章还先让
 * 1.2s 给开书排版），所以 open / 提交重排 / 切审阅模式之后有一段「页已出来、整章文本还没就绪」的窗口。
 *
 * 生产调用方对这个窗口都有兜底（复制/修改提示「本章内容尚未就绪」，批注摘录留空等），不是功能缺陷；
 * 但测试拿 `?: ""` 冒充成功就会在空串上报出莫名断言（负载下后台协程被挤后，窗口被拉大，偶发挂）。
 * 这里轮询到就绪为止；超时按失败处理——超时说明真有问题，不是「再等等就好」。
 */
internal fun awaitChapterText(host: DesktopReaderHost, chapter: Int): String {
    val deadlineNanos = System.nanoTime() + 30_000_000_000L
    while (true) {
        val text = host.textOf(chapter, 0, Int.MAX_VALUE)
        if (text != null) return text
        if (System.nanoTime() >= deadlineNanos) error("章节文本 30s 未就绪：chapter=$chapter")
        Thread.sleep(25)
    }
}
