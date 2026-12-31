package orilumn.reader.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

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

    private fun getBytes(port: Int, path: String): Pair<Int, ByteArray> {
        val c = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        return try {
            val code = c.responseCode
            val body = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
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

    private fun waitForStatus(port: Int, token: String, state: String): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var last = ""
        while (System.nanoTime() < deadline) {
            val (code, body) = get(port, "/api/download-status?token=$token")
            assertEquals(200, code)
            last = body
            if (body.contains("\"state\":\"$state\"")) return body
            Thread.sleep(20)
        }
        throw AssertionError("等待下载状态 $state 超时：$last")
    }

    private fun waitForStatusPart(port: Int, token: String, part: String): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var last = ""
        while (System.nanoTime() < deadline) {
            val (code, body) = get(port, "/api/download-status?token=$token")
            assertEquals(200, code)
            last = body
            if (body.contains(part)) return body
            Thread.sleep(20)
        }
        throw AssertionError("等待下载状态包含 $part 超时：$last")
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

    private fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `单本下载准备时就绪前不给成品并上报步骤`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scope = TransferScope(
            kind = TransferKind("book", "书库", setOf("epub"), itemUnit = "本"),
            listDownloads = { listOf(TransferFile("b1", "慢书.epub", 6)) },
            streamDownload = { _, emit, onProgress ->
                started.countDown()
                onProgress(TransferDownloadStage.Bake, 1, 3)
                release.await(5, TimeUnit.SECONDS)
                emit(byteArrayOf(1, 2, 3, 4, 5, 6))
                true
            },
        )
        val server = FileTransferServer(tempDir(), "书库", listOf(scope), "book")
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val (prepCode, prepBody) = post(
                port,
                "/api/download-prepare?kind=book",
                """{"token":"slow","ids":["b1"],"zip":false}""".toByteArray(),
            )
            assertEquals(200, prepCode)
            assertTrue("应立即返回准备中状态：$prepBody", prepBody.contains("\"state\":\"preparing\""))
            assertTrue("应开始准备下载文件", started.await(2, TimeUnit.SECONDS))
            val (earlyCode, _) = getBytes(port, "/download-ready/slow")
            assertEquals("准备完成前不能提供成品", 409, earlyCode)
            val (statusCode, statusBody) = get(port, "/api/download-status?token=slow")
            assertEquals(200, statusCode)
            assertTrue("准备阶段应显示准备中：$statusBody", statusBody.contains("\"state\":\"preparing\""))
            assertTrue("应显示当前处理步骤：$statusBody", statusBody.contains("正在烘焙修订《慢书》（1/3）"))
            assertTrue("处理中进度应大于零且未满：$statusBody", !statusBody.contains("\"done\":0,"))
            release.countDown()
            val readyBody = waitForStatus(port, "slow", "ready")
            assertTrue("就绪后进度应为 100：$readyBody", readyBody.contains("\"done\":100"))
            val (readyCode, body) = getBytes(port, "/download-ready/slow?kind=book")
            assertEquals(200, readyCode)
            assertEquals(listOf<Byte>(1, 2, 3, 4, 5, 6), body.map { it.toInt().toByte() })
            val disposition = contentDisposition(port, "/download-ready/slow?kind=book")
            assertTrue(disposition, disposition.contains("filename*=UTF-8''%E6%85%A2%E4%B9%A6.epub"))

            assertEquals(
                400,
                post(port, "/api/download-prepare?kind=book", """{"token":"none","ids":["nope"]}""".toByteArray()).first,
            )
            assertEquals(
                400,
                post(port, "/api/download-prepare?kind=book", """{"token":"","ids":["b1"]}""".toByteArray()).first,
            )
            val (unknownCode, unknownBody) = get(port, "/api/download-status?token=missing")
            assertEquals(200, unknownCode)
            assertTrue("未知任务应标 unknown：$unknownBody", unknownBody.contains("\"state\":\"unknown\""))
            assertEquals(404, getBytes(port, "/download-ready/missing").first)
        } finally {
            release.countDown()
            server.stop()
        }
    }

    @Test
    fun `下载准备失败时状态带原因且不提供成品`() {
        val scope = TransferScope(
            kind = TransferKind("book", "书库", setOf("epub")),
            listDownloads = { listOf(TransferFile("b1", "坏书.epub", 3)) },
            streamDownload = { _, _, _ -> false },
        )
        val server = FileTransferServer(tempDir(), "书库", listOf(scope), "book")
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val (code, _) = post(
                port,
                "/api/download-prepare?kind=book",
                """{"token":"bad","ids":["b1"]}""".toByteArray(),
            )
            assertEquals(200, code)
            val failed = waitForStatus(port, "bad", "failed")
            assertTrue("失败状态应带原因：$failed", failed.contains("文件不存在或已被移除"))
            assertEquals(404, getBytes(port, "/download-ready/bad").first)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `多选打包先准备 ZIP 并在就绪后取件`() {
        val first = Files.createTempFile("transfer_zip_a", ".epub").toFile()
        first.writeBytes(byteArrayOf(7, 8, 9))
        val second = Files.createTempFile("transfer_zip_b", ".epub").toFile()
        second.writeBytes(byteArrayOf(4, 5))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scope = TransferScope(
            kind = TransferKind("book", "书库", setOf("epub"), itemUnit = "本"),
            listDownloads = {
                listOf(
                    TransferFile("a1", "书名.epub", 3),
                    TransferFile("a2", "第二本.epub", 2),
                )
            },
            readDownload = { id ->
                when (id) {
                    "a1" -> {
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        first.absolutePath
                    }
                    "a2" -> second.absolutePath
                    else -> null
                }
            },
        )
        val server = FileTransferServer(tempDir(), "书库", listOf(scope), "book")
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val (prepCode, prepBody) = post(
                port,
                "/api/download-prepare?kind=book",
                """{"token":"zip1","ids":["a1","a2"],"zip":true}""".toByteArray(),
            )
            assertEquals(200, prepCode)
            assertTrue("应返回打包准备中：$prepBody", prepBody.contains("\"state\":\"preparing\""))
            assertTrue("应开始打包", started.await(2, TimeUnit.SECONDS))
            val (statusCode, statusBody) = get(port, "/api/download-status?token=zip1")
            assertEquals(200, statusCode)
            assertTrue("准备第一本时应显示当前书名：$statusBody", statusBody.contains("正在准备《书名》"))
            assertTrue("打包准备应标出当前第几本与总数：$statusBody", statusBody.contains("\"itemIndex\":1,\"itemCount\":2"))
            assertEquals(409, getBytes(port, "/download-ready/zip1").first)
            release.countDown()
            val readyBody = waitForStatus(port, "zip1", "ready")
            assertTrue("全部就绪后总进度应到最后一本：$readyBody", readyBody.contains("\"itemIndex\":2,\"itemCount\":2"))
            val (zipCode, zipBytes) = getBytes(port, "/download-ready/zip1?kind=book")
            assertEquals(200, zipCode)
            assertEquals(listOf<Byte>(0x50, 0x4B, 0x03, 0x04), zipBytes.take(4))
            val unzipped = ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                val entries = mutableListOf<Pair<String, List<Byte>>>()
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entries += entry.name to zis.readBytes().map { it.toInt().toByte() }
                }
                entries
            }
            assertEquals(listOf("书名.epub", "第二本.epub"), unzipped.map { it.first })
            assertEquals(listOf<Byte>(7, 8, 9), unzipped[0].second)
            assertEquals(listOf<Byte>(4, 5), unzipped[1].second)
            val disposition = contentDisposition(port, "/download-ready/zip1?kind=book")
            assertTrue(disposition, disposition.contains("filename*=UTF-8''%E4%B9%A6%E5%BA%93.zip"))
        } finally {
            release.countDown()
            server.stop()
        }
    }

    @Test
    fun `多选打包逐本上报准备进度与总本数`() {
        val first = Files.createTempFile("transfer_zip_progress_a", ".epub").toFile()
        first.writeBytes(byteArrayOf(7, 8, 9))
        val second = Files.createTempFile("transfer_zip_progress_b", ".epub").toFile()
        second.writeBytes(byteArrayOf(4, 5))
        val firstStarted = CountDownLatch(1)
        val firstRelease = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondRelease = CountDownLatch(1)
        val scope = TransferScope(
            kind = TransferKind("book", "书库", setOf("epub"), itemUnit = "本"),
            listDownloads = {
                listOf(
                    TransferFile("a1", "书名.epub", 3),
                    TransferFile("a2", "第二本.epub", 2),
                )
            },
            prepareDownload = { id, onProgress ->
                when (id) {
                    "a1" -> {
                        onProgress(TransferDownloadStage.Bake, 1, 2)
                        firstStarted.countDown()
                        firstRelease.await(5, TimeUnit.SECONDS)
                        first.absolutePath
                    }
                    "a2" -> {
                        onProgress(TransferDownloadStage.Bake, 1, 1)
                        secondStarted.countDown()
                        secondRelease.await(5, TimeUnit.SECONDS)
                        second.absolutePath
                    }
                    else -> null
                }
            },
        )
        val server = FileTransferServer(tempDir(), "书库", listOf(scope), "book")
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val (prepCode, _) = post(
                port,
                "/api/download-prepare?kind=book",
                """{"token":"zip2","ids":["a1","a2"],"zip":true}""".toByteArray(),
            )
            assertEquals(200, prepCode)
            assertTrue("应开始准备第一本", firstStarted.await(2, TimeUnit.SECONDS))
            val firstStatus = waitForStatusPart(port, "zip2", "正在烘焙修订《书名》（1/2）")
            assertTrue("第一本准备中应显示当前本与总数：$firstStatus", firstStatus.contains("\"itemIndex\":1,\"itemCount\":2"))
            assertFalse("第一本准备阶段上方进度应已开始走动：$firstStatus", firstStatus.contains("\"done\":0,"))
            assertTrue("第一本准备完成前不能提供成品", getBytes(port, "/download-ready/zip2").first == 409)
            firstRelease.countDown()
            assertTrue("第一本完成后应继续准备第二本", secondStarted.await(2, TimeUnit.SECONDS))
            val secondStatus = waitForStatusPart(port, "zip2", "正在烘焙修订《第二本》（1/1）")
            assertTrue("第二本准备中应切到第 2 本：$secondStatus", secondStatus.contains("\"itemIndex\":2,\"itemCount\":2"))
            secondRelease.countDown()
            val readyBody = waitForStatus(port, "zip2", "ready")
            assertTrue("就绪后上方进度应为 100：$readyBody", readyBody.contains("\"done\":100"))
            assertTrue("就绪后下方进度应保留总数：$readyBody", readyBody.contains("\"itemIndex\":2,\"itemCount\":2"))
            val (zipCode, zipBytes) = getBytes(port, "/download-ready/zip2?kind=book")
            assertEquals(200, zipCode)
            val unzipped = ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                val entries = mutableListOf<Pair<String, List<Byte>>>()
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entries += entry.name to zis.readBytes().map { it.toInt().toByte() }
                }
                entries
            }
            assertEquals(listOf("书名.epub", "第二本.epub"), unzipped.map { it.first })
            assertEquals(listOf<Byte>(7, 8, 9), unzipped[0].second)
            assertEquals(listOf<Byte>(4, 5), unzipped[1].second)
        } finally {
            firstRelease.countDown()
            secondRelease.countDown()
            server.stop()
        }
    }

    @Test
    fun `打包下载可取消并清理临时成品`() {
        val dir = tempDir()
        val first = Files.createTempFile("transfer_zip_cancel_a", ".epub").toFile()
        first.writeBytes(byteArrayOf(1, 2, 3))
        val second = Files.createTempFile("transfer_zip_cancel_b", ".epub").toFile()
        second.writeBytes(byteArrayOf(4, 5))
        val firstStarted = CountDownLatch(1)
        val firstRelease = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val scope = TransferScope(
            kind = TransferKind("book", "书库", setOf("epub"), itemUnit = "本"),
            listDownloads = {
                listOf(
                    TransferFile("c1", "第一本.epub", 3),
                    TransferFile("c2", "第二本.epub", 2),
                )
            },
            prepareDownload = { id, _ ->
                when (id) {
                    "c1" -> {
                        firstStarted.countDown()
                        firstRelease.await(5, TimeUnit.SECONDS)
                        first.absolutePath
                    }
                    "c2" -> {
                        secondStarted.countDown()
                        second.absolutePath
                    }
                    else -> null
                }
            },
        )
        val server = FileTransferServer(dir, "书库", listOf(scope), "book")
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val (prepCode, _) = post(
                port,
                "/api/download-prepare?kind=book",
                """{"token":"zipcancel","ids":["c1","c2"],"zip":true}""".toByteArray(),
            )
            assertEquals(200, prepCode)
            assertTrue("应开始处理第一本", firstStarted.await(2, TimeUnit.SECONDS))
            val (cancelCode, cancelBody) = post(port, "/api/download-cancel?token=zipcancel", ByteArray(0))
            assertEquals(200, cancelCode)
            assertTrue("取消后状态应为 canceled：$cancelBody", cancelBody.contains("\"state\":\"canceled\""))
            assertTrue("取消后应提示已取消：$cancelBody", cancelBody.contains("已取消下载"))
            val (statusCode, statusBody) = get(port, "/api/download-status?token=zipcancel")
            assertEquals(200, statusCode)
            assertTrue("状态接口应保留取消状态：$statusBody", statusBody.contains("\"state\":\"canceled\""))
            assertEquals("取消后不能再提供成品", 404, getBytes(port, "/download-ready/zipcancel").first)
            assertEquals(
                400,
                post(port, "/api/download-cancel?token=", ByteArray(0)).first,
            )
            assertEquals(
                404,
                post(port, "/api/download-cancel?token=missing", ByteArray(0)).first,
            )
            firstRelease.countDown()
            assertFalse("取消后不应继续处理下一本", secondStarted.await(200, TimeUnit.MILLISECONDS))
            var leftovers = true
            val cleanupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < cleanupDeadline) {
                leftovers = Files.list(java.nio.file.Paths.get(dir)).use { stream ->
                    stream.anyMatch { it.fileName.toString().startsWith("download-") }
                }
                if (!leftovers) break
                Thread.sleep(20)
            }
            assertFalse("取消后应删除临时成品文件", leftovers)
            val (_, afterBody) = get(port, "/api/download-status?token=zipcancel")
            assertTrue("取消后不应被完成状态覆盖：$afterBody", afterBody.contains("\"state\":\"canceled\""))
            assertEquals(404, getBytes(port, "/download-ready/zipcancel").first)
        } finally {
            firstRelease.countDown()
            server.stop()
        }
    }

    @Test
    fun `书库导入接受导出的压缩包并按本拆成暂存文件`() {
        val dir = tempDir()
        val inspectedPaths = mutableListOf<List<String>>()
        val bookScope = TransferScope(
            kind = TransferKind(
                "book", "书库", setOf("epub"),
                archiveExtensions = setOf("zip"), categories = true, itemUnit = "本",
            ),
            inspectUploads = { paths, onProgress ->
                inspectedPaths += paths
                onProgress(paths.size, paths.size)
                paths.map { TransferInspectItem(it, "书.epub", null, "fresh") }
            },
        )
        val fontScope = TransferScope(
            kind = TransferKind(
                "font", "字体", setOf("ttf", "otf", "ttc", "otc"),
                archiveExtensions = setOf("zip"), itemUnit = "个", listOnly = true, batchDownload = false,
            ),
        )
        val server = FileTransferServer(dir, "远程管理", listOf(bookScope, fontScope))
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val zip = zipBytes(
                "书名.epub" to byteArrayOf(7, 8, 9),
                "sub/另一本.EPUB" to byteArrayOf(4, 5),
                "readme.txt" to byteArrayOf(1),
                "__MACOSX/._书名.epub" to byteArrayOf(2),
                "dir/" to ByteArray(0),
            )
            val name = URLEncoder.encode("书库.zip", "UTF-8")
            val ok = post(port, "/api/upload?kind=book&name=$name", zip)
            assertEquals(200, ok.first)
            assertTrue(ok.second.contains("\"items\""))
            val paths = Regex("\"path\":\"([^\"]+)\"").findAll(ok.second).map { it.groupValues[1] }.toList()
            assertEquals(2, paths.size)
            assertTrue(paths.any { java.io.File(it).readBytes().contentEquals(byteArrayOf(7, 8, 9)) })
            assertTrue(paths.any { java.io.File(it).readBytes().contentEquals(byteArrayOf(4, 5)) })
            // 压缩包本身与不支持的文件都不落在暂存目录里。
            val staged = java.io.File(dir).listFiles().orEmpty().map { it.name }.sorted()
            assertEquals(2, staged.size)
            assertTrue(staged.none { it.endsWith(".zip") || it.endsWith(".txt") })
            // 取出页面的上传 accept 与解包结果处理，确认浏览器端会接收 .zip 并逐本加入暂存。
            val (pageCode, page) = get(port, "/")
            assertEquals(200, pageCode)
            assertTrue(page.contains("\"archives\":[\"zip\"]"))
            assertTrue(page.contains("accept=\".epub,.zip\""))
            assertTrue(page.contains("data.items"))
            // 解包后的单本路径直接走既有检查/导入接口。
            val pathsJson = paths.joinToString(",", "[", "]") { "\"$it\"" }
            val checked = post(
                port,
                "/api/inspect?kind=book",
                """{"paths":$pathsJson}""".toByteArray(),
            )
            assertEquals(200, checked.first)
            assertEquals(2, inspectedPaths.single().size)

            // 损坏的压缩包与没有可导入条目的压缩包都直接报错。
            val bad = post(port, "/api/upload?kind=book&name=" + URLEncoder.encode("坏.zip", "UTF-8"), byteArrayOf(1, 2, 3))
            assertEquals(400, bad.first)
            val empty = post(
                port,
                "/api/upload?kind=book&name=" + URLEncoder.encode("空.zip", "UTF-8"),
                zipBytes("readme.txt" to byteArrayOf(1)),
            )
            assertEquals(400, empty.first)
            assertTrue(empty.second.contains("压缩包中没有可导入的"))

            // 字体类型不接受书籍压缩包扩展名。
            assertEquals(
                400,
                post(port, "/api/upload?kind=font&name=" + URLEncoder.encode("字体.zip", "UTF-8"), zip).first,
            )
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
            // 单类型页不显示切换标签，但类型元数据仍由页面按同一套逻辑使用。
            assertTrue(body.contains("const DEFAULT_KIND='default';"))
            assertTrue(body.contains("\"extensions\":[\"epub\"]"))
            // 页面用沙箱 iframe 直接发起原生下载，既避开浏览器的「不安全下载」拦截，也不先缓冲整本书。
            assertTrue(body.contains("/api/dl-helper"))
            assertTrue(body.contains("downloadSelectedItems"))
            assertTrue(body.contains("showDirectoryPicker"))
            assertTrue(body.contains("downloadZip"))
            assertTrue(body.contains("下载完成"))
            assertFalse(body.contains("已开始下载"))
            assertFalse(body.contains("请在保存窗口选择目标文件夹"))
            // 下载/导入进度与结果都在进度弹窗里，不再写到操作栏的状态文字。
            assertTrue(body.contains("id=\"progressPanel\""))
            assertTrue(body.contains("id=\"progressFill\""))
            assertTrue("进度弹窗应有第二条总本数进度条", body.contains("id=\"progressItem\""))
            assertTrue(body.contains("id=\"progressItemFill\""))
            assertTrue(body.contains("id=\"progressItemCount\""))
            assertTrue("总本数进度条应标为打包进度", body.contains("<span>打包进度</span>"))
            assertTrue(body.contains("function setItemProgress"))
            assertTrue(body.contains("progressItemCount.textContent=n+'/'+progressItemTotal"))
            assertTrue("下载进度弹窗应有取消按钮", body.contains("id=\"progressCancel\""))
            assertTrue(body.contains("progressCancel.onclick"))
            assertTrue(body.contains("requestDownloadCancel"))
            assertTrue(body.contains("/api/download-cancel"))
            assertTrue(body.contains("function finishCanceledDownload(){ hideProgress(); }"))
            val cancelFnStart = body.indexOf("function requestDownloadCancel(){")
            val cancelFn = body.substring(cancelFnStart, body.indexOf("function finishCanceledDownload", cancelFnStart))
            assertTrue(cancelFn.contains("dlCancelPromise=token?cancelServerDownload(token):Promise.resolve();"))
            assertTrue(cancelFn.contains("hideProgress();"))
            assertTrue(body.contains("/api/progress"))
            assertTrue("只下载页的进度弹窗完成按钮也要能关闭", body.contains("progressDone.onclick=closeProgress;"))
            // 下载入口要从书卡上找到书籍 id，卡片的 data-id 是这条链路的锚点。
            assertTrue(body.contains("\" data-id=\"'+esc(item.id)+'\""))
            // 书卡点击只负责选中/取消，不再直接下载。
            assertTrue(body.contains("row.onclick=function(){ toggleSelection(id); }"))
            // 状态与操作栏吸顶：列表滚到下面时，下载进度仍然看得见。
            assertTrue(body.contains("position:sticky"))

            val (helperCode, helper) = get(port, "/api/dl-helper")
            assertEquals(200, helperCode)
            assertTrue(helper.contains("m.type !== 'url'"))
            assertTrue(helper.contains("a.href = m.url"))
            assertFalse(helper.contains("createObjectURL"))

            val (dataCode, data) = get(port, "/download/a1")
            assertEquals(200, dataCode)
            assertEquals(listOf<Byte>(7, 8, 9), data.toByteArray().map { it.toInt().toByte() })

            assertEquals(404, get(port, "/download/nope").first)
            // 未声明可删除的单类型页（旧构造器）仍然拒绝删除。
            assertEquals(
                403,
                post(port, "/api/delete", """{"ids":["a1"]}""".toByteArray()).first,
            )

            val disposition = contentDisposition(port, "/download/a1")
            assertTrue(disposition, disposition.contains("filename*=UTF-8''%E4%B9%A6%E5%90%8D.epub"))
            assertTrue(disposition, disposition.contains("filename=\"download.epub\""))

            val (prepCode, prepBody) = post(
                port,
                "/api/download-prepare?kind=default",
                """{"token":"single1","ids":["a1"],"zip":false}""".toByteArray(),
            )
            assertEquals(200, prepCode)
            assertTrue(prepBody.contains("\"state\":\"preparing\""))
            waitForStatus(port, "single1", "ready")
            val (singleCode, singleBytes) = getBytes(port, "/download-ready/single1?kind=default")
            assertEquals(200, singleCode)
            assertEquals(listOf<Byte>(7, 8, 9), singleBytes.map { it.toInt().toByte() })

            val (batchCode, batchJob) = post(
                port,
                "/api/download-prepare?kind=default",
                """{"token":"zip1","ids":["a1"],"zip":true}""".toByteArray(),
            )
            assertEquals(200, batchCode)
            assertTrue(batchJob.contains("\"state\":\"preparing\""))
            waitForStatus(port, "zip1", "ready")
            val (zipCode, zipBytes) = getBytes(port, "/download-ready/zip1?kind=default")
            assertEquals(200, zipCode)
            assertEquals(listOf<Byte>(0x50, 0x4B, 0x03, 0x04), zipBytes.take(4))
            val unzipped = ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                assertEquals("书名.epub", zis.nextEntry?.name)
                zis.readBytes()
            }
            assertEquals(listOf<Byte>(7, 8, 9), unzipped.map { it.toInt().toByte() })
        } finally {
            server.stop()
        }
    }

    @Test
    fun `网络服务页可在书库与字体间切换并按类型导入下载`() {
        val fontFile = Files.createTempFile("transfer_font", ".ttf").toFile()
        fontFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        val bookScope = TransferScope(
            kind = TransferKind("book", "书库", setOf("epub"), categories = true, itemUnit = "本", deletable = true),
            listLibrary = { listOf(TransferItem("b1", "书.epub", 1, "作者")) },
            listDownloads = { listOf(TransferFile("b1", "书.epub", 1)) },
            readDownload = { id -> if (id == "b1") fontFile.absolutePath else null },
            deleteItem = { id -> id == "b1" },
        )
        val fontScope = TransferScope(
            kind = TransferKind("font", "字体", setOf("ttf", "otf", "ttc", "otc"), itemUnit = "个", listOnly = true, batchDownload = false, deletable = true),
            listLibrary = {
                listOf(
                    TransferItem("7", "导入字体", 4, "Regular / Bold"),
                    TransferItem("8", "思源黑体", 5, "常规 / 粗体"),
                )
            },
            listDownloads = { listOf(TransferFile("7", "导入字体.ttf", 4)) },
            readDownload = { id -> if (id == "7") fontFile.absolutePath else null },
            inspectUploads = { paths, onProgress ->
                onProgress(paths.size, paths.size)
                paths.map { TransferInspectItem(it, "新字体.ttf", null, "fresh") }
            },
            importUploads = { paths, _, onProgress ->
                onProgress(paths.size, paths.size)
                TransferImportResult(imported = paths.size)
            },
            deleteItem = { id -> id == "7" || id == "8" },
        )
        val server = FileTransferServer(tempDir(), "远程管理", listOf(bookScope, fontScope))
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val (code, body) = get(port, "/")
            assertEquals(200, code)
            assertTrue(body.contains("书库"))
            assertTrue(body.contains("字体"))
            assertTrue(body.contains("id=\"kindTabs\""))
            // 书库/字体切换放在标题右侧，不再单独占一行。
            assertTrue(body.contains("<h1>远程管理</h1><div class=\"tabs\" id=\"kindTabs\"></div>"))
            // 网格/列表按钮移到分类显示左侧；顶部不再有分隔线。
            assertTrue(body.indexOf("id=\"viewBtn\"") > body.indexOf("class=\"bar\""))
            assertTrue(body.indexOf("id=\"viewBtn\"") < body.indexOf("id=\"tagWrap\""))
            assertFalse(body.contains("box-shadow:0 6px 8px -8px"))
            // 字体固定列表视图：不显示网格/列表切换；字体名和字重分两列，字体列固定宽度。
            assertTrue(body.contains("\"listOnly\":true"))
            assertTrue(body.contains("fontItem"))
            assertTrue(body.contains(".fontItem .fontName{flex:0 0 272px;width:272px;min-width:0;line-height:1.5}"))
            assertTrue(body.contains("@media(max-width:560px){.fontItem .fontName{flex:0 0 190px;width:190px}}"))
            assertTrue(body.contains(".fontItem .weights{flex:1 1 0;min-width:0;"))
            // 行内不再有删除按钮；下载/删除入口在“导入”右侧，按选中项批量操作。
            assertTrue(body.indexOf("id=\"downloadSelected\"") > body.indexOf("id=\"pick\""))
            assertTrue(body.indexOf("id=\"downloadSelected\"") < body.indexOf("id=\"deleteSelected\""))
            assertTrue(body.indexOf("id=\"deleteSelected\"") < body.indexOf("id=\"selectAll\""))
            assertTrue(body.indexOf("id=\"selectAll\"") < body.indexOf("id=\"invertSelection\""))
            assertTrue(body.indexOf("id=\"invertSelection\"") < body.indexOf("id=\"msg\""))
            assertTrue(body.contains("downloadSelectedItems"))
            assertTrue(body.contains("deleteSelectedItems"))
            assertTrue(body.contains("selectAllItems"))
            assertTrue(body.contains("invertItems"))
            assertTrue(body.contains("toggleSelection"))
            assertTrue(body.contains("id=\"confirmPanel\""))
            assertTrue(body.contains("askConfirm"))
            assertTrue(body.contains("fontItem.selected"))
            assertTrue(body.contains("card.selected"))
            assertTrue(body.contains("box-shadow:0 0 0 2px var(--accent)"))
            assertTrue(body.contains("clampGridMeta"))
            assertTrue(body.contains("-webkit-line-clamp:3"))
            assertTrue(body.contains("/api/download-prepare"))
            assertTrue(body.contains("function readyUrl"))
            assertTrue(body.contains("'/download-ready/'+encodeURIComponent(token)"))
            assertTrue(body.contains("showProgress('准备下载'"))
            assertTrue(body.contains("finishProgress('准备下载'"))
            assertTrue(body.contains("showProgress('导入'"))
            assertTrue(body.contains("finishProgress('导入'"))
            // 点击下载立刻弹出进度弹窗，服务端准备到 ready 后才交给浏览器或写入文件夹。
            assertTrue(body.contains("正在准备《"))
            assertTrue(body.contains("正在准备打包下载（"))
            assertTrue(body.contains("正在准备（1/"))
            assertTrue(
                "多选文件夹路径也应在弹出文件夹选择框前先显示进度弹窗",
                body.indexOf("showProgress('准备下载','请选择目标文件夹…'") in 0 until body.indexOf("showDirectoryPicker({mode:'readwrite'})"),
            )
            assertTrue(
                "单本应等状态 ready 后再触发浏览器下载",
                body.indexOf("d.state==='ready'") in 0 until body.indexOf("await triggerDownload(readyUrl(k,token)"),
            )
            assertTrue(body.contains("await fetch(readyUrl(k,token)"))
            assertTrue(body.contains("/api/download-status"))
            assertTrue(body.contains("waitDownloadReady"))
            assertTrue(body.contains("showDownloadStatus"))
            assertFalse(body.contains("setMsg('正在上传并检查…')"))
            assertFalse(body.contains("setMsg('正在导入…')"))
            assertFalse(body.contains("setMsg('已取消导入')"))
            assertFalse(body.contains("setMsg('请等当前下载完成'"))
            assertFalse(body.contains("setMsg('正在下载 "))
            assertFalse(body.contains("deleteFont"))
            assertTrue(body.contains("viewBtn.style.display=currentKind().listOnly?'none':''"))

            // 两类内容各自返回自己的列表。
            val (bookCode, bookJson) = get(port, "/api/library?kind=book")
            assertEquals(200, bookCode)
            assertTrue(bookJson.contains("书.epub"))
            val (fontCode, fontJson) = get(port, "/api/library?kind=font")
            assertEquals(200, fontCode)
            assertTrue(fontJson.contains("导入字体"))
            assertTrue(fontJson.contains("\"detail\":\"Regular / Bold\""))

            // 下载按类型路由；字体 id 在书库里查不到。
            assertEquals(
                listOf<Byte>(1, 2, 3, 4),
                get(port, "/download/7?kind=font").second.toByteArray().map { it.toInt().toByte() },
            )
            assertEquals(404, get(port, "/download/7?kind=book").first)

            // 字体页只接受字体扩展名。
            assertEquals(400, post(port, "/api/upload?kind=font&name=wrong.epub", byteArrayOf(1)).first)
            val ok = post(
                port,
                "/api/upload?kind=font&name=" + URLEncoder.encode("新字体.ttf", "UTF-8"),
                byteArrayOf(1, 2, 3),
            )
            assertEquals(200, ok.first)
            assertTrue(ok.second.contains("新字体.ttf"))

            val (inspectCode, inspected) = post(
                port,
                "/api/inspect?kind=font",
                """{"paths":["staged.ttf"]}""".toByteArray(),
            )
            assertEquals(200, inspectCode)
            assertTrue(inspected.contains("\"freshness\":\"fresh\""))

            val (importCode, imported) = post(
                port,
                "/api/import?kind=font",
                """{"paths":["staged.ttf"],"replacePaths":[]}""".toByteArray(),
            )
            assertEquals(200, importCode)
            assertTrue(imported.contains("\"imported\":1"))

            // 进度接口按 token 返回快照；任务结束后 token 不存在时给零进度。
            val (progressCode, progress) = get(port, "/api/progress?token=missing")
            assertEquals(200, progressCode)
            assertTrue(progress.contains("\"done\":0"))
            assertTrue(progress.contains("\"total\":0"))

            // 书库与字体都按选中的 id 批量交给宿主删除。
            assertEquals(
                400,
                post(port, "/api/delete?kind=font", """{"ids":[]}""".toByteArray()).first,
            )
            val (bookDeleteCode, bookDeleted) = post(
                port,
                "/api/delete?kind=book",
                """{"ids":["b1"]}""".toByteArray(),
            )
            assertEquals(200, bookDeleteCode)
            assertTrue(bookDeleted.contains("\"deleted\":1"))
            assertEquals(
                404,
                post(port, "/api/delete?kind=book", """{"ids":["missing"]}""".toByteArray()).first,
            )
            val (deleteCode, deleted) = post(
                port,
                "/api/delete?kind=font",
                """{"ids":["7","8"]}""".toByteArray(),
            )
            assertEquals(200, deleteCode)
            assertTrue(deleted.contains("\"deleted\":2"))
            assertEquals(
                404,
                post(port, "/api/delete?kind=font", """{"ids":["missing"]}""".toByteArray()).first,
            )
        } finally {
            server.stop()
        }
    }

    @Test
    fun `拖出下载单本直出文件多本打包为压缩包`() {
        val first = Files.createTempFile("drag_out_a", ".epub").toFile()
        first.writeBytes(byteArrayOf(1, 2, 3))
        val second = Files.createTempFile("drag_out_b", ".epub").toFile()
        second.writeBytes(byteArrayOf(4, 5, 6, 7))
        val scope = TransferScope(
            kind = TransferKind("book", "书库", setOf("epub"), itemUnit = "本"),
            listDownloads = {
                listOf(
                    TransferFile("a1", "第一本.epub", 3),
                    TransferFile("a2", "第二本.epub", 4),
                )
            },
            readDownload = { id ->
                when (id) {
                    "a1" -> first.absolutePath
                    "a2" -> second.absolutePath
                    else -> null
                }
            },
        )
        val server = FileTransferServer(tempDir(), "书库", listOf(scope), "book")
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            val page = get(port, "/").second
            assertTrue(page.contains("/api/drag-download"))
            assertTrue(page.contains("DownloadURL"))
            assertTrue(page.contains("uploadFiles"))

            val (singleCode, single) = getBytes(port, "/api/drag-download?kind=book&ids=a1")
            assertEquals(200, singleCode)
            assertEquals(listOf<Byte>(1, 2, 3), single.map { it.toInt().toByte() })
            val singleDisp = contentDisposition(port, "/api/drag-download?kind=book&ids=a1")
            assertTrue(singleDisp, singleDisp.contains("filename*=UTF-8''%E7%AC%AC%E4%B8%80%E6%9C%AC.epub"))

            val (zipCode, zip) = getBytes(port, "/api/drag-download?kind=book&ids=a1,a2")
            assertEquals(200, zipCode)
            assertEquals(listOf<Byte>(0x50, 0x4B, 0x03, 0x04), zip.take(4))
            val unzipped = ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
                val entries = mutableListOf<Pair<String, List<Byte>>>()
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entries += entry.name to zis.readBytes().map { it.toInt().toByte() }
                }
                entries
            }
            assertEquals(listOf("第一本.epub", "第二本.epub"), unzipped.map { it.first })
            assertEquals(listOf<Byte>(1, 2, 3), unzipped[0].second)
            assertEquals(listOf<Byte>(4, 5, 6, 7), unzipped[1].second)

            assertEquals(404, getBytes(port, "/api/drag-download?kind=book&ids=missing").first)
        } finally {
            server.stop()
        }
    }
}
