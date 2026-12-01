package orilumn.reader.data.epub

import org.junit.Test
import java.io.File

class FingerprintBenchTest {

    @Test
    fun bench() {
        val dirPath = System.getenv("BENCH_EPUB_DIR") ?: return
        val files = File(dirPath).listFiles { f -> f.extension.lowercase() == "epub" }?.sortedBy { it.length() } ?: return
        repeat(3) { round ->
            for (f in files) {
                val t0 = System.nanoTime()
                val meta = readEpubFingerprint(f.absolutePath)
                val t1 = System.nanoTime()
                println(
                    "BENCH r$round ${f.name} size=${f.length() / 1024}KB " +
                        "fingerprint=${(t1 - t0) / 1_000_000}ms title=${meta?.title}",
                )
            }
        }
    }
}
