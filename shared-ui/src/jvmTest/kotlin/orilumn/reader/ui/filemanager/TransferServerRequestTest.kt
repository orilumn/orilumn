package orilumn.reader.ui.filemanager

import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import orilumn.reader.net.TransferDownloadStage
import org.junit.Assert.assertEquals
import org.junit.Test

class TransferServerRequestTest {

    @Test
    fun `每次下载都重新取当前导出设置`() {
        val tempDir = Files.createTempDirectory("transfer_request_test").toFile().absolutePath
        val requests = CopyOnWriteArrayList<FileManagerRequest>()
        var bakeRevisions = false
        val host = object : FileManagerHost {
            override suspend fun roots(): List<FsEntry> = emptyList()
            override suspend fun listDirectory(path: String): List<FsEntry> = emptyList()
            override suspend fun isAccessibleDirectory(path: String): Boolean = true
            override fun loadLastDirectory(mode: FileManagerMode): String? = null
            override fun saveLastDirectory(mode: FileManagerMode, path: String) {}
            override fun transferTempDir(): String = tempDir
            override suspend fun importPaths(
                kind: FileManagerKind,
                paths: List<String>,
                replacePaths: Set<String>,
                onProgress: (done: Int, total: Int) -> Unit,
            ): FileImportOutcome = FileImportOutcome()
            override suspend fun exportSources(
                request: FileManagerRequest,
                destinationDirs: List<String>,
                overwrite: Boolean,
                onProgress: (done: Int, total: Int) -> Unit,
                onStage: (stage: FileExportStage, done: Int, total: Int) -> Unit,
            ): FileExportOutcome = FileExportOutcome()
            override suspend fun sources(request: FileManagerRequest): List<TransferSource> =
                listOf(TransferSource("1", "书.epub", 3))
            override suspend fun sourcePath(request: FileManagerRequest, sourceId: String): String? = null
            override suspend fun streamSource(
                request: FileManagerRequest,
                sourceId: String,
                emit: (ByteArray) -> Unit,
                onProgress: (stage: TransferDownloadStage, done: Long, total: Long) -> Unit,
            ): Boolean {
                requests += request
                emit(byteArrayOf(1, 2, 3))
                return true
            }
        }
        val server = host.createTransferServer(
            kinds = listOf(FileManagerKind.Book),
            requestFor = { kind ->
                FileManagerRequest(
                    mode = FileManagerMode.Export,
                    kind = kind,
                    includeNotes = true,
                    includeRevisions = true,
                    bakeRevisions = bakeRevisions,
                )
            },
        )
        val port = server.bindAndStart("127.0.0.1", 0)
        try {
            download(port, "/download/1")
            bakeRevisions = true
            download(port, "/download/1")

            assertEquals(2, requests.size)
            assertEquals(listOf(false, true), requests.map { it.bakeRevisions })
        } finally {
            server.stop()
        }
    }

    private fun download(port: Int, path: String): ByteArray {
        val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        return try {
            assertEquals(200, conn.responseCode)
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}
