package orilumn.reader.host

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 当前是否已获得按真实路径浏览文件系统所需的系统文件管理权限。
 *
 * Android 11 起看「系统文件管理权限」；更早系统看传统存储读写权限。
 */
fun Context.hasAllFilesAccess(): Boolean = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager()
    else -> checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
        checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
}

/**
 * Android 平台壳：申请浏览真实文件系统所需的系统文件管理权限。
 *
 * 文件管理器入口在打开页面前调用 [request]；未获得权限时不进入管理器。
 * Android 11 起必须跳到系统设置页，该页的开关不会主动回调，所以在页面停留期间轮询；
 * 一旦授权就关掉设置页并把 App 带回前台，读者不需要再手动返回。
 */
class FileAccessRequester(private val activity: ComponentActivity) {

    private var pending: ((Boolean) -> Unit)? = null
    private var pollJob: Job? = null

    private val permissionLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { deliverResult() }

    fun request(onResult: (Boolean) -> Unit) {
        if (activity.hasAllFilesAccess()) {
            onResult(true)
            return
        }
        pending = onResult
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            openSettingsAndWatch()
        } else {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
            )
        }
    }

    /** 旧式结果回调：配置页返回时由 Activity 转发。 */
    fun onActivityResult(requestCode: Int): Boolean {
        if (requestCode != SETTINGS_REQUEST) return false
        deliverResult()
        return true
    }

    @Suppress("DEPRECATION")
    private fun openSettingsAndWatch() {
        val intent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${activity.packageName}"),
        )
        val opened = runCatching {
            activity.startActivityForResult(intent, SETTINGS_REQUEST)
            true
        }.getOrElse {
            runCatching {
                activity.startActivityForResult(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${activity.packageName}"),
                    ),
                    SETTINGS_REQUEST,
                )
                true
            }.getOrDefault(false)
        }
        if (!opened) {
            deliverResult()
            return
        }

        // 设置页的开关不会主动回调；在页面停留期间轮询。授权后立刻关掉设置页，
        // 再把本 Activity 带回前台，读者就能直接看到文件浏览器。
        pollJob?.cancel()
        pollJob = activity.lifecycleScope.launch {
            repeat(1200) {
                if (activity.hasAllFilesAccess()) {
                    pollJob = null
                    val callback = pending
                    pending = null
                    callback?.invoke(true)
                    activity.finishActivity(SETTINGS_REQUEST)
                    bringToFront()
                    return@launch
                }
                delay(250)
            }
        }
    }

    /** 设置页若不在本任务里，finishActivity 不会生效；这里兜底把自己的页面提到前台。 */
    private fun bringToFront() {
        runCatching {
            activity.startActivity(
                Intent(activity, activity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                ),
            )
        }
    }

    private fun deliverResult() {
        pollJob?.cancel()
        pollJob = null
        val callback = pending ?: return
        pending = null
        callback(activity.hasAllFilesAccess())
    }

    private companion object {
        const val SETTINGS_REQUEST = 7301
    }
}
