package icu.wldwz.gamepadmapper

import android.app.Application
import android.util.Log
import icu.wldwz.gamepadmapper.crossfire.CrossfireConfigStore
import icu.wldwz.gamepadmapper.crossfire.CrossfireSession
import icu.wldwz.gamepadmapper.intercept.EvdevDeviceScanner
import icu.wldwz.gamepadmapper.intercept.GrabController
import icu.wldwz.gamepadmapper.mapping.MappingSession
import icu.wldwz.gamepadmapper.mapping.ProfileStore
import icu.wldwz.gamepadmapper.permission.PermissionManager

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

        // 探测涉及 fork su 进程并可能等待授权弹窗，必须走后台线程，不能阻塞主线程
        permissionManager.detectAsync()
        Log.i(TAG, "已发起档位探测（异步）")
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
