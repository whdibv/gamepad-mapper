package icu.wldwz.gamepadmapper.mapping

import android.util.Log
import android.view.KeyEvent
import icu.wldwz.gamepadmapper.permission.KeyListenerHandle
import icu.wldwz.gamepadmapper.permission.PermissionAdapter
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.permission.PermissionTier
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * 映射会话 —— 把「按键捕获」和「注入执行」串起来（需求书 P0-1 链路）。
 *
 * 数据流：
 * ```
 * getevent(root)/UserService(shizuku) → KeyEvent
 *      → PermissionManager.current（当前档位适配器）
 *      → InjectionExecutor.onKeyDown / onKeyUp
 *      → MotionEvent 注入前台应用
 * ```
 *
 * 这里不持有 Activity，服务在后台也能工作；界面通过 [state] 观察。
 */
class MappingSession(
    private val profileStore: ProfileStore,
    private val permissionManager: PermissionManager,
    private val screenSize: () -> Pair<Int, Int>,
) {

    private val tag = "MappingSession"

    val metrics = LatencyRecorder()

    private val timer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "gpm-inject-timer").apply { isDaemon = true }
    }

    /**
     * 按键调度线程。
     *
     * 注入必须离开主线程：Root 档位的降级路径会 fork `su -c input`（数十到数百毫秒），
     * 若在 UI 线程调用会直接 ANR（本项目实测踩过）。单线程串行也保证了事件顺序。
     */
    private val keyDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gpm-key-dispatch").apply { isDaemon = true }
    }

    private val executor = InjectionExecutor(
        injectorProvider = { permissionManager.current },
        metrics = metrics,
        screenSizeProvider = screenSize,
        scheduler = TimerScheduler(timer),
    )

    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    @Volatile
    private var handle: KeyListenerHandle? = null

    /** 开始监听。重复调用安全。 */
    fun start(): Boolean {
        if (handle != null) return true

        val adapter = permissionManager.current
        if (adapter == null) {
            Log.w(tag, "当前无可用档位，无法开始监听（tier=${permissionManager.tier.value}）")
            _state.value = _state.value.copy(running = false, tier = permissionManager.tier.value)
            return false
        }
        if (adapter.tier == PermissionTier.ACCESSIBILITY) {
            Log.w(tag, "无障碍档位无法监听 HID 按键，只能被动接收 onKeyEvent")
        }

        handle = adapter.registerKeyListener { event ->
            // 捕获线程到达的事件统一丢给调度线程，注入不占用 UI 线程
            keyDispatcher.execute { onKeyEvent(event) }
        }
        // Root 档位预热常驻注入进程（异步，期间自动走 input 降级）
        (adapter as? icu.wldwz.gamepadmapper.permission.RootAdapter)?.prepareHelper()

        _state.value = _state.value.copy(
            running = true,
            tier = adapter.tier,
            profileName = profileStore.load().active?.name,
            bindingCount = profileStore.load().active?.bindings?.size ?: 0,
        )
        Log.i(tag, "监听已启动，档位=${adapter.tier}")
        return true
    }

    fun stop() {
        handle?.unregister()
        handle = null
        executor.releaseAll()
        _state.value = _state.value.copy(running = false)
        Log.i(tag, "监听已停止")
    }

    fun release() {
        stop()
        runCatching { timer.shutdownNow() }
        runCatching { keyDispatcher.shutdownNow() }
    }

    /** 方案变更后调用，让下一次按键用新配置。 */
    fun onProfileChanged() {
        _state.value = _state.value.copy(
            profileName = profileStore.load().active?.name,
            bindingCount = profileStore.load().active?.bindings?.size ?: 0,
        )
    }

    private fun onKeyEvent(event: KeyEvent) {
        val captureUptime = android.os.SystemClock.uptimeMillis()
        val profile = activeProfile()
        val binding = profile?.find(event.keyCode)

        if (event.action == KeyEvent.ACTION_DOWN) {
            executor.onKeyDown(profile, event.keyCode, captureUptime)
        } else {
            executor.onKeyUp(event.keyCode)
        }

        _state.value = _state.value.copy(
            lastKeyCode = event.keyCode,
            lastKeyName = KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_"),
            lastBinding = binding,
            lastCaptureUptime = captureUptime,
            eventCount = _state.value.eventCount + 1,
            lastInjected = event.action == KeyEvent.ACTION_DOWN && binding != null,
        )
    }

    private fun activeProfile(): MappingProfile? = profileStore.load().active

    /**
     * 仅调试用：绕过 getevent 直接喂一个按键事件。
     *
     * 目的是在没有实体手柄（或模拟器的输入虚拟化会干扰 evdev 注入）时，
     * 单独验证「按键 → 映射 → 注入 → 落地」这一段链路与延迟。
     * 它不覆盖 evdev 捕获那一段，那一段由 [icu.wldwz.gamepadmapper.permission.RootAdapter]
     * 的捕获日志单独取证。
     */
    fun debugFeedKey(keyCode: Int, down: Boolean) {
        val event = KeyEvent(if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, keyCode)
        keyDispatcher.execute { onKeyEvent(event) }
    }

    /** 供回显面板读取当前生效绑定。 */
    fun currentBinding(keyCode: Int): KeyBinding? = activeProfile()?.find(keyCode)

    data class SessionState(
        val running: Boolean = false,
        val tier: PermissionTier = PermissionTier.NONE,
        val profileName: String? = null,
        val bindingCount: Int = 0,
        val lastKeyCode: Int = -1,
        val lastKeyName: String = "",
        val lastBinding: KeyBinding? = null,
        val lastCaptureUptime: Long = -1,
        val eventCount: Int = 0,
        val lastInjected: Boolean = false,
    )
}
