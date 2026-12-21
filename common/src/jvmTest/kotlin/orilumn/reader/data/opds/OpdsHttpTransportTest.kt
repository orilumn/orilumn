package orilumn.reader.data.opds

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

class OpdsHttpTransportTest {

    @Test
    fun jvmTransportFollowsRedirectsWithBasicAuth() = runBlocking {
        val server = ServerSocket(0)
        val port = server.localPort
        val requests = mutableListOf<List<String>>()
        val body = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>主页</title>
              <entry><title>子目录</title><link rel="subsection" href="sub"/></entry>
            </feed>
        """.trimIndent()
        val worker = thread(isDaemon = true, name = "opds-test-server") {
            try {
                repeat(2) { index ->
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val lines = mutableListOf<String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            lines += line
                        }
                        synchronized(requests) { requests += lines }
                        val out = socket.getOutputStream()
                        if (index == 0) {
                            out.write(
                                ("HTTP/1.1 302 Found\r\n" +
                                    "Location: /opds/\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                            )
                        } else {
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            out.write(
                                ("HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/atom+xml; charset=utf-8\r\n" +
                                    "Content-Length: ${bytes.size}\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                            )
                            out.write(bytes)
                        }
                        out.flush()
                    }
                }
            } finally {
                runCatching { server.close() }
            }
        }

        val result = OpdsClient().fetch("http://127.0.0.1:$port/start", "alice", "pw")
        worker.join(5000)

        assertTrue(result is OpdsFetchResult.Success)
        val success = result as OpdsFetchResult.Success
        assertEquals("http://127.0.0.1:$port/opds/", success.finalUrl)
        assertEquals("主页", success.feed.title)
        assertEquals("http://127.0.0.1:$port/opds/sub", success.feed.entries.single().navigationHref)
        assertEquals(2, requests.size)
        assertEquals("GET /start HTTP/1.1", requests[0].first())
        assertEquals("GET /opds/ HTTP/1.1", requests[1].first())
        assertTrue(requests[1].any { it.equals("Authorization: Basic YWxpY2U6cHc=", ignoreCase = true) })
    }

    @Test
    fun jvmTransportgetBytesReturnsImageBytesAndFailureMessages() = runBlocking {
        val server = ServerSocket(0)
        val port = server.localPort
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val worker = thread(isDaemon = true, name = "opds-bytes-test-server") {
            try {
                repeat(2) { index ->
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = socket.getOutputStream()
                        if (index == 0) {
                            out.write(
                                ("HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: image/png\r\n" +
                                    "Content-Length: ${bytes.size}\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                            )
                            out.write(bytes)
                        } else {
                            out.write(
                                ("HTTP/1.1 404 Not Found\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                            )
                        }
                        out.flush()
                    }
                }
            } finally {
                runCatching { server.close() }
            }
        }

        val transport = createOpdsHttpTransport()
        val success = transport.getBytes("http://127.0.0.1:$port/logo.png", null, null)
        val failure = transport.getBytes("http://127.0.0.1:$port/missing.png", null, null)
        worker.join(5000)

        assertTrue(success is OpdsBytesResult.Success)
        val ok = success as OpdsBytesResult.Success
        assertTrue(ok.response.bytes.contentEquals(bytes))
        assertEquals("image/png", ok.response.contentType)
        assertTrue(failure is OpdsBytesResult.Failure)
        assertTrue((failure as OpdsBytesResult.Failure).message.contains("404"))
    }

    @Test
    fun jvmTransportDownloadStreamsBodyWithProgressAndReportsHttpFailure() = runBlocking {
        val server = ServerSocket(0)
        val port = server.localPort
        // 比块大小（64KB）大：强制多块读取、多次进度上报。
        val body = ByteArray(200 * 1024) { (it % 251).toByte() }
        val worker = thread(isDaemon = true, name = "opds-download-test-server") {
            try {
                repeat(2) { index ->
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = socket.getOutputStream()
                        if (index == 0) {
                            out.write(
                                ("HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/epub+zip\r\n" +
                                    "Content-Length: ${body.size}\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                            )
                            out.write(body)
                        } else {
                            out.write(
                                ("HTTP/1.1 404 Not Found\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                            )
                        }
                        out.flush()
                    }
                }
            } finally {
                runCatching { server.close() }
            }
        }

        val transport = createOpdsHttpTransport()
        val progress = mutableListOf<Pair<Long, Long?>>()
        val buffer = okio.Buffer()
        val success = transport.download("http://127.0.0.1:$port/book.epub", null, null, buffer) {
            written, total -> progress += written to total
        }
        val failure = transport.download("http://127.0.0.1:$port/missing.epub", null, null, okio.Buffer()) { _, _ -> }
        worker.join(5000)

        // 成功：字节一不少一不多落进 sink，进度累计到总量、总数即 Content-Length、单调不减。
        assertTrue(success is OpdsDownloadResult.Success)
        val ok = success as OpdsDownloadResult.Success
        assertEquals(body.size.toLong(), ok.bytes)
        assertEquals("http://127.0.0.1:$port/book.epub", ok.finalUrl)
        assertTrue(buffer.readByteArray().contentEquals(body))
        assertTrue(progress.size > 1)
        assertTrue(progress.map { it.first } == progress.map { it.first }.sorted())
        assertEquals(body.size.toLong(), progress.last().first)
        assertTrue(progress.all { it.second == body.size.toLong() })
        // 非 2xx：Failure 带状态码文案，不抛。
        assertTrue(failure is OpdsDownloadResult.Failure)
        assertTrue((failure as OpdsDownloadResult.Failure).message.contains("404"))
    }

    @Test
    fun jvmTransportPostSendsBodyAndResendsWithSameMethod() = runBlocking {
        val server = ServerSocket(0)
        val port = server.localPort
        val requestBody = """{"highlight":[]}"""
        val responseBody = """{"ok":true}"""
        val requests = mutableListOf<List<String>>()
        val bodies = mutableListOf<String>()
        val worker = thread(isDaemon = true, name = "opds-post-test-server") {
            try {
                repeat(2) { index ->
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val lines = mutableListOf<String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            lines += line
                        }
                        val length = lines.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                        val buf = CharArray(length)
                        var read = 0
                        while (read < length) {
                            val n = reader.read(buf, read, length - read)
                            if (n < 0) break
                            read += n
                        }
                        synchronized(requests) {
                            requests += lines
                            bodies += String(buf.copyOfRange(0, read))
                        }
                        val out = socket.getOutputStream()
                        if (index == 0) {
                            out.write(
                                ("HTTP/1.1 302 Found\r\n" +
                                    "Location: /final\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                            )
                        } else {
                            val bytes = responseBody.toByteArray(Charsets.UTF_8)
                            out.write(
                                ("HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/json\r\n" +
                                    "Content-Length: ${bytes.size}\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                            )
                            out.write(bytes)
                        }
                        out.flush()
                    }
                }
            } finally {
                runCatching { server.close() }
            }
        }

        val transport = createOpdsHttpTransport()
        val result = transport.post(
            "http://127.0.0.1:$port/book-update-annotations/lib/42/EPUB",
            "alice", "pw", requestBody, "application/json",
        )
        worker.join(5000)

        // 成功：响应体按文本解出、最终地址是重定向后的。
        assertTrue(result is OpdsHttpResult.Success)
        val ok = result as OpdsHttpResult.Success
        assertEquals(responseBody, ok.response.body)
        assertEquals("http://127.0.0.1:$port/final", ok.response.finalUrl)
        assertEquals(2, requests.size)
        assertEquals("POST /book-update-annotations/lib/42/EPUB HTTP/1.1", requests[0].first())
        // 重定向后按同方法重发（不是 GET）。
        assertEquals("POST /final HTTP/1.1", requests[1].first())
        // 认证两程都带；Content-Type 声明；请求体一字节不差送达（重发也带同体）。
        assertTrue(requests[0].any { it.equals("Authorization: Basic YWxpY2U6cHc=", ignoreCase = true) })
        assertTrue(requests[1].any { it.equals("Authorization: Basic YWxpY2U6cHc=", ignoreCase = true) })
        assertTrue(requests[0].any { it.equals("Content-Type: application/json", ignoreCase = true) })
        assertEquals(requestBody, bodies[0])
        assertEquals(requestBody, bodies[1])
    }

    @Test
    fun jvmTransportPostFailureHasStatusCode() = runBlocking {
        val server = ServerSocket(0)
        val port = server.localPort
        val worker = thread(isDaemon = true, name = "opds-post-fail-server") {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    socket.getOutputStream().write(
                        ("HTTP/1.1 403 Forbidden\r\n" +
                            "Content-Length: 0\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                    )
                    socket.getOutputStream().flush()
                }
            } finally {
                runCatching { server.close() }
            }
        }

        val transport = createOpdsHttpTransport()
        val result = transport.post("http://127.0.0.1:$port/deny", null, null, "{}", "application/json")
        worker.join(5000)

        // 非 2xx（写权限不足等）：Failure 带状态码文案，不抛。
        assertTrue(result is OpdsHttpResult.Failure)
        assertTrue((result as OpdsHttpResult.Failure).message.contains("403"))
    }
}
