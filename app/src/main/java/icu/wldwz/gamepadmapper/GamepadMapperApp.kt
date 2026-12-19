package icu.wldwz.gamepadmapper

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import icu.wldwz.gamepadmapper.crossfire.CrossfireConfigStore
import icu.wldwz.gamepadmapper.crossfire.CrossfireSession
import icu.wldwz.gamepadmapper.intercept.EvdevDeviceScanner
import icu.wldwz.gamepadmapper.intercept.GrabController
import icu.wldwz.gamepadmapper.mapping.MappingSession
import icu.wldwz.gamepadmapper.mapping.ProfileStore
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.service.MappingForegroundService
import icu.wldwz.gamepadmapper.settings.AppSettings
import icu.wldwz.gamepadmapper.settings.SettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * 应用级单例装配（设计文档 §3.5 / T03「改 GamepadMapperApp 组装」）。
 *
 * 装配顺序有讲究：[GrabController] 需要回调到 [MappingSession]，而 [MappingSession]
 * 又需要 [GrabController] 做路由判定，形成循环依赖。这里用 `lateinit` + 闭包打破：
 * 闭包只在运行期（按键/状态变化时）才解引用，那时两个对象都已构造完毕。
 */
class GamepadMapperApp : Application() {

    lateinit var permissionManager: PermissionManager
        private set

    lateinit var profileStore: ProfileStore
        private set

    lateinit var mappingSession: MappingSession
        private set

    lateinit var grabController: GrabController
        private set

    lateinit var crossfireConfigStore: CrossfireConfigStore
        private set

    /** T4 互射会话（SENDER 转发本地按键 / RECEIVER 注入远端按键）。 */
    lateinit var crossfireSession: CrossfireSession
        private set

    /** T5 应用设置持久化（悬浮窗开关与角位）。 */
    lateinit var settingsStore: SettingsStore
        private set

    private val _settings = MutableStateFlow(AppSettings())

    /** 当前设置（内存态）。UI 改动经 [updateSettings] 写入，服务/悬浮窗据此实时刷新。 */
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    /** 设置落盘走单线程后台执行器：主线程只改内存，磁盘 IO 不挡 UI。 */
    private val settingsExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gpm-settings").apply { isDaemon = true }
    }

    override fun onCreate() {
        super.onCreate()
        permissionManager = PermissionManager(this)
        profileStore = ProfileStore(this)

        grabController = GrabController(
            adapterProvider = { permissionManager.current },
            // 设备表读取复用当前档位的 shell 能力：root 走 su，Shizuku 走 UserService，
            // 无障碍档位没有 shell → 扫描为空 → GrabController 诚实降级为 FAILED。
            scanner = EvdevDeviceScanner { cmd -> permissionManager.current?.execShell(cmd) },
            onEvent = { event -> mappingSession.dispatchCapturedKey(event) },
            onStateChanged = { mappingSession.onInterceptStateChanged() },
        )

        mappingSession = MappingSession(
            profileStore = profileStore,
            permissionManager = permissionManager,
            screenSize = ::readScreenSize,
            grabController = grabController,
        )

        // 权限适配器被 detect() 重建（旧适配器 release 会 ungrab、新适配器不继承独占）：
        // 会话运行中必须立刻重新 sync 独占，否则拦截静默失效（K40 实测按 B 返回）。
        permissionManager.onAdapterReplaced = { mappingSession.onPermissionAdapterChanged() }

        // ---- T4 多端互射 ----
        // 互射与映射是两条独立的链路：互射没开启时 setCrossfireSink 保持空实现，
        // T3 的捕获→路由→注入完全不受影响。
        crossfireConfigStore = CrossfireConfigStore(this)
        crossfireSession = CrossfireSession(
            store = crossfireConfigStore,
            adapterProvider = { permissionManager.current },
        )
        mappingSession.setCrossfireSink { keyCode, isDown ->
            crossfireSession.onCapturedKey(keyCode, isDown)
        }

        // ---- T5 应用设置 + 前台服务生命周期挂钩 ----
        settingsStore = SettingsStore(this)
        _settings.value = settingsStore.load()
        mappingSession.onSessionStarted = { startMappingForegroundService() }
        mappingSession.onSessionStopped = { stopMappingForegroundService() }

        // 探测涉及 fork su 进程并可能等待授权弹窗，必须走后台线程，不能阻塞主线程
        permissionManager.detectAsync()
        Log.i(TAG, "已发起档位探测（异步）")
    }

    /** 更新设置：内存立即生效（StateFlow 推给服务/悬浮窗），磁盘异步落盘。 */
    fun updateSettings(next: AppSettings) {
        _settings.value = next
        settingsExecutor.execute { settingsStore.save(next) }
    }

    /**
     * 启动前台服务（T5 规格一.1）。
     *
     * 服务已存活时跳过：START_STICKY 重启路径里，服务自己调 `session.start()` 会再触发本钩子，
     * 而那时再发 startForegroundService 属于后台启动前台服务（Android 12+ 受限），必须省掉。
     * 系统调用本身包在 runCatching 里：任何 ROM 差异都不许把「开始监听」变成崩溃。
     */
    private fun startMappingForegroundService() {
        if (MappingForegroundService.isRunning) return
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, MappingForegroundService::class.java),
            )
        }.onFailure { Log.w(TAG, "启动前台服务失败", it) }
    }

    /** 停止前台服务（T5 规格一.1：session.stop() 时服务随之收摊）。 */
    private fun stopMappingForegroundService() {
        runCatching {
            stopService(Intent(this, MappingForegroundService::class.java))
        }.onFailure { Log.w(TAG, "停止前台服务失败", it) }
    }

    /** 注入坐标系用真实屏幕像素尺寸；用 displayMetrics 而非 Window 尺寸，避免状态栏裁切偏差。 */
    private fun readScreenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    companion object {
        private const val TAG = "GpmApp"
    }
}
