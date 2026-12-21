package orilumn.reader.data.opds

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import orilumn.reader.io.AppRoot
import java.nio.file.Files

/** [OpdsDownloadStore] 临时文件落盘：成功保留、失败/取消删残、discard 幂等、AppRoot 缺失降级。 */
class OpdsDownloadStoreTest {

    private lateinit var root: Path

    @Before
    fun setUp() {
        AppRoot.cleanForTest()
        root = Files.createTempDirectory("opds-download-test").toString().toPath()
        AppRoot.init(root, FileSystem.SYSTEM)
    }

    @After
    fun tearDown() {
        AppRoot.cleanForTest()
    }

    /** 假传输：把 [body] 写进 sink 后回成功；[failAfterWrite] 大于 0 时先写一半再回失败；[cancel] 时抛取消。 */
    private fun clientWriting(body: ByteArray, failAfterWrite: Int = 0, cancel: Boolean = false) =
        OpdsClient(object : OpdsHttpTransport {
            override suspend fun get(url: String, username: String?, password: String?): OpdsHttpResult =
                OpdsHttpResult.Failure("本用例用不到 get")

            override suspend fun getBytes(url: String, username: String?, password: String?): OpdsBytesResult =
                OpdsBytesResult.Failure("本用例用不到 getBytes")

            override suspend fun post(
                url: String,
                username: String?,
                password: String?,
                body: String,
                contentType: String,
            ): OpdsHttpResult = OpdsHttpResult.Failure("本用例用不到 post")

            override suspend fun download(
                url: String,
                username: String?,
                password: String?,
                sink: okio.BufferedSink,
                onProgress: (Long, Long?) -> Unit,
            ): OpdsDownloadResult {
                if (cancel) throw CancellationException("测试取消")
                if (failAfterWrite > 0) {
                    sink.write(body, 0, failAfterWrite)
                    return OpdsDownloadResult.Failure("404")
                }
                sink.write(body)
                onProgress(body.size.toLong(), body.size.toLong())
                return OpdsDownloadResult.Success(body.size.toLong(), url)
            }
        })

    @Test
    fun successKeepsTempFileWithExactBytes() = runBlocking {
        val body = byteArrayOf(1, 2, 3, 4, 5)
        val href = "http://x/books/1.epub"
        val file = OpdsDownloadStore.tempFileFor(7L, href)!!
        assertFalse(FileSystem.SYSTEM.exists(file))

        val result = OpdsDownloadStore.download(clientWriting(body), href, "u", "p", 7L)

        assertTrue(result is OpdsDownloadResult.Success)
        assertEquals(5L, (result as OpdsDownloadResult.Success).bytes)
        // 文件名按 源id+href 键法，落在 opds-downloads 目录下。
        assertEquals(root / "opds-downloads" / "dl_7_${coverKeyOf(href)}.epub", file)
        assertArrayEquals(body, FileSystem.SYSTEM.read(file) { readByteArray() })
    }

    @Test
    fun failureDeletesPartialFile() = runBlocking {
        val href = "http://x/books/2.epub"
        val file = OpdsDownloadStore.tempFileFor(7L, href)!!
        // 写了一半再失败：残文件必须删掉，不留半本 EPUB。
        val result = OpdsDownloadStore.download(clientWriting(byteArrayOf(9, 9, 9), failAfterWrite = 2), href, null, null, 7L)
        assertTrue(result is OpdsDownloadResult.Failure)
        assertFalse(FileSystem.SYSTEM.exists(file))
    }

    @Test
    fun cancellationDeletesPartialFileAndRethrows() = runBlocking {
        val href = "http://x/books/3.epub"
        val file = OpdsDownloadStore.tempFileFor(7L, href)!!
        val thrown = runCatching {
            OpdsDownloadStore.download(clientWriting(byteArrayOf(1), cancel = true), href, null, null, 7L)
        }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
        assertFalse(FileSystem.SYSTEM.exists(file))
    }

    @Test
    fun discardRemovesFileAndIsIdempotent() = runBlocking {
        val href = "http://x/books/4.epub"
        val file = OpdsDownloadStore.tempFileFor(7L, href)!!
        OpdsDownloadStore.download(clientWriting(byteArrayOf(1)), href, null, null, 7L)
        assertTrue(FileSystem.SYSTEM.exists(file))
        OpdsDownloadStore.discard(7L, href)
        assertFalse(FileSystem.SYSTEM.exists(file))
        // 再删一次、删不存在的源：都不崩。
        OpdsDownloadStore.discard(7L, href)
        OpdsDownloadStore.discard(99L, href)
    }

    @Test
    fun degradesWhenAppRootMissing() = runBlocking {
        AppRoot.cleanForTest()
        val result = OpdsDownloadStore.download(clientWriting(byteArrayOf(1)), "http://x/1.epub", null, null, 1L)
        assertTrue(result is OpdsDownloadResult.Failure)
        // 路径与清理都安全空转。
        assertEquals(null, OpdsDownloadStore.tempFileFor(1L, "http://x/1.epub"))
        OpdsDownloadStore.discard(1L, "http://x/1.epub")
    }
}
