package orilumn.reader.ui.shelf

import io.github.vinceglb.filekit.PlatformFile
import java.io.File

actual fun platformFileOfPath(path: String): PlatformFile = PlatformFile(File(path))
