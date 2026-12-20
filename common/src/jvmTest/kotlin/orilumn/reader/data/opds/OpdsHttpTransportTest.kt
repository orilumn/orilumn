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
}
