package orilumn.reader.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files

class FileTransferServerTest {

    private fun tempDir(): String = Files.createTempDirectory("file_transfer_test").toFile().absolutePath

    private fun get(port: Int, path: String): Pair<Int, String> {
        val c = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        return try {
            val code = c.responseCode
            val body = (if (code < 400) c.inputStream else c.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            code to body
        } finally {
            c.disconnect()
        }
    }

    private fun post(port: Int, path: String, bytes: ByteArray): Pair<Int, String> {
        val c = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Length", bytes.size.toString())
        c.outputStream.use { it.write(bytes) }
        return try {
            val code = c.responseCode
            val body = (if (code < 400) c.inputStream else c.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            code to body
        } finally {
            c.disconnect()
        }
    }

    private fun header(port: Int, path: String, name: String): String {
        val c = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        return try {
            c.responseCode
            c.getHeaderField(name).orEmpty()
        } finally {
            c.disconnect()
        }
    }

    private fun contentDisposition(port: Int, path: String): String {
        val c = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        return try {
            c.responseCode
            c.getHeaderField("Content-Disposition").orEmpty()
        } finally {
            c.disconnect()
        }
    }

    @Test
    fun `导入页只接受锁定类型的上传并先暂存`() {
        val dir = tempDir()
        val server = FileTransferServer(
            dir, "导入书籍", setOf("epub"), uploadEnabled = true,
            listLibrary = { listOf(TransferItem("b1", "书库里的书", 1, "作者", false)) },
        )
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val (code, body) = get(port, "/")
            assertEquals(200, code)
            assertTrue(body.contains("导入书籍"))
            assertTrue(body.contains("书库里的书"))
            // 标签 id 来自 JSON 是数字，书 id 与「未分类」占位符是字符串：
            // 入口统一转字符串，任何一处写成数字 0 都会静默丢书（接口有书、页面「暂无内容」）。
            assertTrue(body.contains("const UNTAGGED='0'"))
            assertTrue(body.contains("tagFilter=new Set([UNTAGGED,...tags.map(t=>t.id)]);"))
            assertTrue(body.contains("tagFilter.has(UNTAGGED)"))
            assertTrue(body.contains("library=normalizeLibrary(await lr.json())"))
            assertFalse("标签集合里不能再出现数字 0", body.contains("new Set([0,"))
            // 书库随应用内导入变化：页面与列表接口都不能被浏览器缓存。
            assertEquals("no-store", header(port, "/", "Cache-Control"))
            assertEquals("no-store", header(port, "/api/library", "Cache-Control"))
            // 页面加载与切回标签页时都要重新拉一次列表，不能只靠内嵌的首帧数据。
            assertTrue(body.contains("document.addEventListener('visibilitychange'"))
            // 封面长宽比与书架一致（2:3），网格和列表都不能把封面拉宽。
            assertTrue(body.contains(".cover{width:100%;aspect-ratio:2/3"))
            assertTrue(body.contains(".list .cover{width:56px;min-width:56px;aspect-ratio:2/3"))

            val bad = post(port, "/api/upload?name=a.pdf", byteArrayOf(1, 2, 3))
            assertEquals(400, bad.first)

            val name = URLEncoder.encode("book.epub", "UTF-8")
            val ok = post(port, "/api/upload?name=$name", byteArrayOf(1, 2, 3, 4))
            assertEquals(200, ok.first)
            assertTrue(ok.second.contains("book.epub"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `导出页显示书库列表并按 id 下载`() {
        val file = "书名.epub"
        val source = Files.createTempFile("transfer_source", ".epub").toFile()
        source.writeBytes(byteArrayOf(7, 8, 9))
        val server = FileTransferServer(
            tempDir(), "导出书籍", setOf("epub"), uploadEnabled = false,
            listDownloads = { listOf(TransferFile("a1", file, 3)) },
            readDownload = { id -> if (id == "a1") source.absolutePath else null },
            listLibrary = { listOf(TransferItem("a1", file, 3, "作者", false)) },
        )
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val (code, body) = get(port, "/")
            assertEquals(200, code)
            assertTrue(body.contains("书名.epub"))
            assertTrue(body.contains("const EXTS=[\"epub\"];"))
            // 页面用沙箱 iframe + blob: 下载避开浏览器的「不安全下载」拦截。
            assertTrue(body.contains("/api/dl-helper"))
            assertTrue(body.contains("a[download]"))
            assertTrue(body.contains("正在下载《"))
            // 下载入口要从书卡上找到书籍 id，卡片的 data-id 是这条链路的锚点。
            assertTrue(body.contains("\" data-id=\"'+esc(item.id)+'\""))
            // 状态与操作栏吸顶：列表滚到下面时，下载进度仍然看得见。
            assertTrue(body.contains("position:sticky"))

            val (helperCode, helper) = get(port, "/api/dl-helper")
            assertEquals(200, helperCode)
            assertTrue(helper.contains("URL.createObjectURL"))
            assertTrue(helper.contains("parent.postMessage"))

            val (dataCode, data) = get(port, "/download/a1")
            assertEquals(200, dataCode)
            assertEquals(listOf<Byte>(7, 8, 9), data.toByteArray().map { it.toInt().toByte() })

            assertEquals(404, get(port, "/download/nope").first)

            val disposition = contentDisposition(port, "/download/a1")
            assertTrue(disposition, disposition.contains("filename*=UTF-8''%E4%B9%A6%E5%90%8D.epub"))
            assertTrue(disposition, disposition.contains("filename=\"download.epub\""))
        } finally {
            server.stop()
        }
    }
}
