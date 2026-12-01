package orilumn.reader.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files

class FileTransferServerTest {

    private val token = "test-token"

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

    @Test
    fun `无 token 的请求被拒绝`() {
        val server = FileTransferServer(tempDir(), token, "导入书籍", setOf("epub"), uploadEnabled = true)
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            assertEquals(403, get(port, "/").first)
            assertEquals(403, get(port, "/?t=wrong").first)
            assertEquals(403, post(port, "/upload?name=a.epub", byteArrayOf(1)).first)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `导入页只接受锁定类型的上传`() {
        val uploads = mutableListOf<String>()
        val dir = tempDir()
        val server = FileTransferServer(
            dir, token, "导入书籍", setOf("epub"), uploadEnabled = true,
            onUpload = { name, _ -> uploads += name },
        )
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val (code, body) = get(port, "/?t=$token")
            assertEquals(200, code)
            assertTrue(body.contains("导入书籍"))
            assertTrue(body.contains("accept=\".epub\""))

            val bad = post(port, "/upload?t=$token&name=a.pdf", byteArrayOf(1, 2, 3))
            assertEquals(400, bad.first)

            val name = URLEncoder.encode("book.epub", "UTF-8")
            val ok = post(port, "/upload?t=$token&name=$name", byteArrayOf(1, 2, 3, 4))
            assertEquals(200, ok.first)
            assertTrue(uploads.single().endsWith(".epub"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `导出页只列出源条目并按 id 下载`() {
        val file = "书名.epub"
        val source = Files.createTempFile("transfer_source", ".epub").toFile()
        source.writeBytes(byteArrayOf(7, 8, 9))
        val server = FileTransferServer(
            tempDir(), token, "导出书籍", setOf("epub"), uploadEnabled = false,
            listDownloads = { listOf(TransferFile("a1", file, 3)) },
            readDownload = { id -> if (id == "a1") source.absolutePath else null },
        )
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val (code, body) = get(port, "/?t=$token")
            assertEquals(200, code)
            assertTrue(body.contains("书名.epub"))
            assertTrue(body.contains("download/a1?t=$token"))

            val (dataCode, data) = get(port, "/download/a1?t=$token")
            assertEquals(200, dataCode)
            assertEquals(listOf<Byte>(7, 8, 9), data.toByteArray().map { it.toInt().toByte() })

            assertEquals(404, get(port, "/download/nope?t=$token").first)
            assertEquals(403, get(port, "/download/a1").first)
        } finally {
            server.stop()
        }
    }
}
