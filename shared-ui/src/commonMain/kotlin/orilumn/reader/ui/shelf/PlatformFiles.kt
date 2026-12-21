package orilumn.reader.ui.shelf

import io.github.vinceglb.filekit.PlatformFile

/**
 * 由绝对路径串构造 [PlatformFile]。
 *
 * filekit 的 common `PlatformFile` 是 expect 类、没有公共构造器，各平台 actual 的构造方式
 * 不同（JVM 系收 `java.io.File`），缝收在这里：下载编排只经手路径串，平台差异留在
 * androidMain/jvmMain 两份 actual 里。
 */
expect fun platformFileOfPath(path: String): PlatformFile
