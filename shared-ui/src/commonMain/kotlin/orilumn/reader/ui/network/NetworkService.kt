package orilumn.reader.ui.network

import kotlinx.coroutines.flow.StateFlow

/** 网络服务的当前状态：开关只看运行态，端口与自动启动是持久偏好。 */
data class NetworkServiceState(
    val running: Boolean = false,
    /** 已请求启动、服务还没回报地址。 */
    val starting: Boolean = false,
    /** 服务真正可用时的 `"ip:port"`；未运行为空。 */
    val address: String? = null,
    /** 当前配置的端口；从未配置过时为 0。 */
    val port: Int = 0,
    /** 自动启动：Android 表示随应用启动；桌面表示随系统登录启动。 */
    val autoStart: Boolean = false,
    /** 启动失败的原因（端口被占用、没有局域网），成功启动后清空。 */
    val error: String? = null,
)

/**
 * 书架设置 → 网络服务面板的宿主。
 *
 * 平台壳决定服务怎么常驻（Android 用前台服务；桌面用独立无窗口进程）；
 * 面板只负责显示状态、发指令，不直接持有服务器。
 */
interface NetworkServiceHost {
    val state: StateFlow<NetworkServiceState>

    /** 开/关网络服务；打开即启动，关掉即停服并关闭端口。 */
    fun setRunning(running: Boolean)

    /** 自动启动开关：Android 为随应用启动，桌面为随系统登录启动。 */
    fun setAutoStart(enabled: Boolean)

    /** 改端口；运行中会按新端口重启，失败通过 [NetworkServiceState.error] 反馈。 */
    fun setPort(port: Int)

    /** 生成一个随机端口并落盘（运行中同时重启），返回生成的端口。 */
    fun randomPort(): Int

    /** 自动启动开关的显示文案，由平台决定语义。 */
    val autoStartLabel: String get() = "随应用启动"

    /** 是否显示“打开应用设置/后台设置”入口。 */
    val showsBackgroundSettings: Boolean get() = false

    /**
     * 打开系统里本应用的信息页：电池/后台运行设置在里面。
     * 部分系统会冻结后台服务（如 vivo 的“允许后台高耗电”），需要读者在这里放行一次。
     */
    fun openBackgroundSettings() {}

    /** 用系统浏览器打开访问地址（面板里点链接时调用）。 */
    fun openInBrowser(url: String) {}

    /** 面板底部说明文案，由平台提供真实语义。 */
    fun hintLines(): List<String> = emptyList()
}
