package orilumn.reader.host

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import orilumn.reader.ui.network.NetworkServiceHost
import orilumn.reader.ui.network.NetworkServiceState
import kotlin.random.Random

/**
 * 常驻网络服务的应用级控制器（Android 壳）。
 *
 * 页面只跟它打交道：开关/端口/随应用启动都先落到这里，再由前台服务持有真正的服务器。
 * 进程内单例，界面与 [NetworkServiceService] 共用同一份状态。
 */
class NetworkServiceController private constructor(private val appContext: Context) : NetworkServiceHost {

    companion object {
        private const val PREFS = "network_service"
        private const val KEY_PORT = "port"
        private const val KEY_AUTO_START = "auto_start"

        @Volatile
        private var instance: NetworkServiceController? = null

        fun get(context: Context): NetworkServiceController =
            instance ?: synchronized(this) {
                instance ?: NetworkServiceController(context.applicationContext).also { instance = it }
            }
    }

    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(
        NetworkServiceState(
            port = prefs.getInt(KEY_PORT, 0),
            autoStart = prefs.getBoolean(KEY_AUTO_START, false),
        ),
    )
    override val state: StateFlow<NetworkServiceState> = _state

    init {
        // 端口一装好就随机定下来；两个开关都关着时面板里也能看到将来会用的端口。
        if (_state.value.port !in 1024..65535) {
            val port = newRandomPort()
            prefs.edit().putInt(KEY_PORT, port).apply()
            _state.update { it.copy(port = port) }
        }
    }

    /** 申请通知权限（Android 13+）由前台 Activity 注入；不给权限服务也能跑，只是通知不显示。 */
    @Volatile
    var requestNotificationPermission: (() -> Unit)? = null

    /** 首次开门先把端口定下来；之后沿用上次的端口。 */
    private fun ensurePort(): Int {
        val current = _state.value.port
        if (current in 1024..65535) return current
        val port = newRandomPort()
        prefs.edit().putInt(KEY_PORT, port).apply()
        _state.update { it.copy(port = port) }
        return port
    }

    private fun newRandomPort(): Int = Random.nextInt(20000, 60000)

    override fun setRunning(running: Boolean) {
        if (!running) {
            stop()
            return
        }
        if (_state.value.running || _state.value.starting) return
        val port = ensurePort()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission?.invoke()
        }
        _state.update { it.copy(starting = true, error = null) }
        startService(port)
    }

    private fun startService(port: Int) {
        val intent = Intent(appContext, NetworkServiceService::class.java)
            .setAction(NetworkServiceService.ACTION_START)
            .putExtra(NetworkServiceService.EXTRA_PORT, port)
        ContextCompat.startForegroundService(appContext, intent)
    }

    private fun stop() {
        appContext.stopService(Intent(appContext, NetworkServiceService::class.java))
    }

    override fun setAutoStart(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START, enabled).apply()
        _state.update { it.copy(autoStart = enabled) }
    }

    override fun setPort(port: Int) {
        if (port !in 1024..65535) return
        prefs.edit().putInt(KEY_PORT, port).apply()
        _state.update { it.copy(port = port, error = null) }
        // 运行中改端口：直接按新端口重启，旧地址立即失效。
        if (_state.value.running || _state.value.starting) {
            _state.update { it.copy(starting = true, running = false, address = null) }
            startService(port)
        }
    }

    override fun randomPort(): Int {
        val port = newRandomPort()
        setPort(port)
        return port
    }

    override fun openBackgroundSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${appContext.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { appContext.startActivity(intent) }
    }

    override fun openInBrowser(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { appContext.startActivity(intent) }
    }

    override val autoStartLabel: String = "随应用启动"

    override val showsBackgroundSettings: Boolean = true

    override fun hintLines(): List<String> = listOf(
        "网络服务打开后，同一局域网内所有电脑（包括本机）均可通过浏览器管理本机书库，目前仅支持上传和下载。",
        "删除系统通知或退出 Orilumn 后，后台服务也会随之关闭。",
        "为避免在锁屏后或把应用切换到后台时网络服务中断，请在系统的“应用设置”→“电量”中，把电池选项或后台耗电管理改为“允许后台运行”、“不限制”或“允许后台高耗电”（具体名称和位置取决于设备型号）。",
    )

    /** 服务已绑定端口并可用。 */
    fun onStarted(address: String) {
        _state.update { it.copy(running = true, starting = false, address = address, error = null) }
    }

    /** 服务启动失败（端口被占用 / 没有局域网），保留原因供面板显示。 */
    fun onStartFailed(reason: String) {
        _state.update { it.copy(running = false, starting = false, address = null, error = reason) }
    }

    /** 服务主动停止或系统回收后回落为“已停止”；不改动端口与“随应用启动”。 */
    fun onStopped() {
        _state.update { it.copy(running = false, starting = false, address = null) }
    }

    /** 冷启动时按“随应用启动”自动开服。 */
    fun autoStartIfNeeded() {
        if (_state.value.autoStart && !_state.value.running && !_state.value.starting) {
            setRunning(true)
        }
    }
}
