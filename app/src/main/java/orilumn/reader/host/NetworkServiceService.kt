package orilumn.reader.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import orilumn.reader.MainActivity
import orilumn.reader.R
import orilumn.reader.data.book.BookImporter
import orilumn.reader.data.font.FontRepository
import orilumn.reader.data.settings.ReaderSettingsStore
import orilumn.reader.io.Logger
import orilumn.reader.net.FileTransferServer
import orilumn.reader.ui.filemanager.FileManagerKind
import orilumn.reader.ui.filemanager.createTransferServer
import java.io.File

/**
 * 常驻网络服务（Android 前台服务）：切后台、锁屏后继续提供局域网上传/下载。
 *
 * 服务器实例归服务所有，书架页面只是遥控器；从最近任务划掉应用时随任务停止
 * （manifest 的 `stopWithTask`）。
 */
class NetworkServiceService : Service() {

    companion object {
        private const val TAG = "Orilumn.NetworkService"
        const val ACTION_START = "orilumn.network.action.START"
        const val ACTION_STOP = "orilumn.network.action.STOP"
        const val EXTRA_PORT = "port"

        private const val CHANNEL_ID = "network_service"
        private const val NOTIFICATION_ID = 0x4C41 // "LA"
        private const val REQUEST_OPEN = 1
        private const val REQUEST_STOP = 2
    }

    private val controller by lazy { NetworkServiceController.get(this) }
    private var server: FileTransferServer? = null
    private var failed = false

    /** 服务开着就持有唤醒锁与 Wi-Fi 锁：锁屏/后台时请求不会因休眠卡到超时。 */
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val port = intent?.getIntExtra(EXTRA_PORT, 0)?.takeIf { it > 0 }
            ?: controller.state.value.port
        startServer(port)
        return START_NOT_STICKY
    }

    private fun startServer(port: Int) {
        failed = false
        startForegroundCompat(buildNotification("正在启动…"))
        // 换端口重启时先释放旧端口，再绑新端口；失败直接报错。
        server?.stop()
        server = null
        val context = applicationContext
        val repository = AndroidDb.repository(context)
        val host = AndroidFileManagerHost(
            context = context,
            repository = repository,
            importer = BookImporter(context, repository) { androidShelfCoverThumbMaxSidePx(context) },
            fontRepository = FontRepository(context, AndroidDb.library(context)),
            prefs = context.getSharedPreferences("reader_prefs", Context.MODE_PRIVATE),
            // 常驻服务不申请存储权限：书库在应用私有目录，浏览器导入也写私有暂存。
            requestAccess = { onResult -> onResult(false) },
        )
        val applyRevisions = runCatching {
            ReaderSettingsStore(File(context.filesDir, "settings").absolutePath).load().exportRevisedEpub
        }.getOrDefault(true)
        val srv = host.createTransferServer(
            kind = FileManagerKind.Book,
            applyTextRevisions = applyRevisions,
        )
        when (val result = srv.startOn(port)) {
            is FileTransferServer.StartResult.Ok -> {
                server = srv
                acquireLocks()
                controller.onStarted(result.address)
                notify(buildNotification("http://${result.address}"))
                Logger.i(TAG, "network service listening on ${result.address}")
            }
            FileTransferServer.StartResult.NoLan -> fail("没有可用的局域网连接，请先连接 Wi-Fi")
            FileTransferServer.StartResult.PortUnavailable ->
                fail("端口 $port 已被占用，请换一个端口或点“随机”")
        }
    }

    private fun fail(reason: String) {
        failed = true
        controller.onStartFailed(reason)
        Logger.w(TAG, "network service start failed: $reason")
        stopForegroundCompat()
        stopSelf()
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        releaseLocks()
        if (!failed) controller.onStopped()
        super.onDestroy()
    }

    /** 只持“CPU 保持运行 + Wi-Fi 保持连接”最低限度两把锁，不点屏、不调亮度。 */
    private fun acquireLocks() {
        if (wakeLock == null) {
            wakeLock = runCatching {
                getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orilumn:network-service")
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }.getOrNull()
        }
        if (wifiLock == null) {
            @Suppress("DEPRECATION")
            wifiLock = runCatching {
                applicationContext.getSystemService(WifiManager::class.java)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "orilumn:network-service")
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }.getOrNull()
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "网络服务", NotificationManager.IMPORTANCE_LOW).apply {
                description = "局域网书库服务运行时的常驻通知"
                setShowBadge(false)
            },
        )
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            REQUEST_OPEN,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getBroadcast(
            this,
            REQUEST_STOP,
            Intent(this, NetworkServiceStopReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_network)
            .setContentTitle("网络服务运行中")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(open)
            // Android 14 起常驻通知也能被划掉；划掉等同“停止”，不让服务隐身运行。
            .setDeleteIntent(stop)
            .addAction(R.drawable.ic_stat_network, "停止", stop)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun notify(notification: Notification) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }
}

/** 通知里的“停止”与划掉通知都走这里：停服并让面板开关回到关。 */
class NetworkServiceStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        NetworkServiceController.get(context).setRunning(false)
    }
}
