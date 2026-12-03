package orilumn.reader.desktop

import orilumn.reader.io.Logger
import java.io.File
import java.util.Locale

internal object DesktopAutoStart {
    private const val TAG = "Orilumn.AutoStart"
    private const val WIN_VALUE = "OrilumnNetworkService"
    private const val MAC_LABEL = "com.orilumn.reader.network-service"
    private const val LINUX_DESKTOP = "orilumn-network-service.desktop"

    fun setEnabled(enabled: Boolean): String? = runCatching {
        if (enabled) enable() else disable()
        null
    }.getOrElse { e ->
        Logger.w(TAG, "setEnabled($enabled) failed: ${e.message}")
        e.message ?: "设置随系统启动失败"
    }

    /**
     * 自启项是否已被系统装载、正在等它拉起进程。
     * 目前只有 macOS 能可靠判断（launchd 作业在不在）；其他平台的登录时进程早已起来，
     * 不存在“装载了但还没拉起”的中间态，直接返回 false。
     */
    fun isLaunchPending(): Boolean = runCatching {
        os() == Os.MAC && macPlist().isFile && macJobLoaded()
    }.getOrDefault(false)

    private fun macJobLoaded(): Boolean {
        val proc = ProcessBuilder("launchctl", "list", MAC_LABEL).redirectErrorStream(true).start()
        proc.inputStream.bufferedReader().readText()
        return proc.waitFor() == 0
    }

    private fun macPlist(): File =
        File(File(System.getProperty("user.home"), "Library/LaunchAgents"), "$MAC_LABEL.plist")

    private fun linuxDesktop(): File =
        File(File(System.getProperty("user.home"), ".config/autostart"), LINUX_DESKTOP)

    private fun enable() {
        val cmd = launchCommand()
        when (os()) {
            Os.WINDOWS -> enableWindows(cmd)
            Os.MAC -> enableMac(cmd)
            Os.LINUX -> enableLinux(cmd)
            Os.OTHER -> error("当前系统不支持随系统启动")
        }
    }

    private fun disable() {
        when (os()) {
            Os.WINDOWS -> disableWindows()
            Os.MAC -> disableMac()
            Os.LINUX -> disableLinux()
            Os.OTHER -> {}
        }
    }

    private fun enableWindows(cmd: List<String>) {
        val value = cmd.joinToString(" ") { quoteWindows(it) }
        val proc = ProcessBuilder("reg", "add", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run", "/v", WIN_VALUE, "/t", "REG_SZ", "/d", value, "/f")
            .redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        if (code != 0) error(out.ifBlank { "reg add failed ($code)" })
    }

    private fun disableWindows() {
        val proc = ProcessBuilder("reg", "delete", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run", "/v", WIN_VALUE, "/f")
            .redirectErrorStream(true).start()
        proc.inputStream.bufferedReader().readText()
        proc.waitFor() // missing value is fine
    }

    private fun enableMac(cmd: List<String>) {
        val plist = macPlist()
        plist.parentFile.mkdirs()
        plist.writeText(plistXml(cmd))
    }

    private fun disableMac() {
        val plist = macPlist()
        if (plist.isFile) plist.delete()
        runCatching {
            ProcessBuilder("launchctl", "unload", plist.absolutePath).redirectErrorStream(true).start().waitFor()
        }
    }

    private fun enableLinux(cmd: List<String>) {
        val desktop = linuxDesktop()
        desktop.parentFile.mkdirs()
        val exec = cmd.joinToString(" ") { quoteLinux(it) }
        desktop.writeText(
            """
            [Desktop Entry]
            Type=Application
            Name=Orilumn Network Service
            Exec=$exec
            X-GNOME-Autostart-enabled=true
            NoDisplay=true
            Terminal=false
            """.trimIndent() + "\n"
        )
    }

    private fun disableLinux() {
        val desktop = linuxDesktop()
        if (desktop.isFile) desktop.delete()
    }

    fun launchCommand(): List<String> {
        val command = ProcessHandle.current().info().command().orElse(null)
            ?: error("无法获取当前程序路径")
        val name = File(command).name.lowercase(Locale.ROOT)
        val args = ProcessHandle.current().info().arguments().orElse(emptyArray())
        val isJava = name == "java" || name == "java.exe"
        return if (isJava) {
            val cp = System.getProperty("java.class.path") ?: error("无法获取 classpath")
            buildList {
                add(command)
                add("-cp")
                add(cp)
                add("orilumn.reader.desktop.MainKt")
                add("--headless-network-service")
            }
        } else {
            // Packaged/native launcher: invoke the same executable with a hidden arg.
            buildList {
                add(command)
                add("--headless-network-service")
            }
        }
    }

    private fun plistXml(cmd: List<String>): String {
        val argsXml = cmd.joinToString("\n") { "    <string>${xmlEscape(it)}</string>" }
        return """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>$MAC_LABEL</string>
  <key>ProgramArguments</key>
  <array>
$argsXml
  </array>
  <key>RunAtLoad</key>
  <true/>
  <key>ProcessType</key>
  <string>Background</string>
</dict>
</plist>
"""
    }

    private fun quoteWindows(s: String): String = "\"" + s.replace("\"", "\\\"") + "\""
    private fun quoteLinux(s: String): String = "'" + s.replace("'", "'\\''") + "'"
    private fun xmlEscape(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

    private enum class Os { WINDOWS, MAC, LINUX, OTHER }
    private fun os(): Os {
        val n = System.getProperty("os.name").lowercase(Locale.ROOT)
        return when {
            n.contains("win") -> Os.WINDOWS
            n.contains("mac") || n.contains("darwin") -> Os.MAC
            n.contains("linux") -> Os.LINUX
            else -> Os.OTHER
        }
    }
}
