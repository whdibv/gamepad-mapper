package icu.wldwz.gamepadmapper.mapping

import android.util.Log
import android.view.KeyEvent
import icu.wldwz.gamepadmapper.intercept.GrabController
import icu.wldwz.gamepadmapper.intercept.InterceptRouter
import icu.wldwz.gamepadmapper.intercept.InterceptState
import icu.wldwz.gamepadmapper.intercept.PassThroughGuard
import icu.wldwz.gamepadmapper.intercept.Route
import icu.wldwz.gamepadmapper.permission.KeyConsumer
import icu.wldwz.gamepadmapper.permission.PassThroughEvent
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.permission.PermissionTier
import icu.wldwz.gamepadmapper.protocol.InterceptMode
import icu.wldwz.gamepadmapper.protocol.InterceptPolicy
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** T5：暂停原因 —— 前台服务的息屏 receiver 触发 [MappingSession.pause] 时传入。 */
const val PAUSE_REASON_SCREEN_OFF = "息屏"

/**
 * 映射会话 —— 把「按键捕获」「拦截路由」「注入执行」串起来（需求书 P0-1 / P0-2）。
 *
 * 数据流（T3 后）：
 * ```
 * getevent(root) / UserService(shizuku) / 独占事件通道
 *      → KeyEvent
 *      → InterceptRouter.route(keyCode, grabController.isGrabbing)   ← 唯一决策点
 *          MAPPED       → InjectionExecutor（只注入触摸，不回注）
 *          PASS_THROUGH → adapter.injectKeyEvent（回注给系统，保持原行为）
 *          SWALLOWED    → 丢弃（系统也收不到）
 *          IGNORED      → 什么都不做（系统本来就会收到）
 * ```
 *
 * 这里不持有 Activity，服务在后台也能工作；界面通过 [state] 观察。
 */
class MappingSession(
    private val profileStore: ProfileStore,
    private val permissionManager: PermissionManager,
    private val screenSize: () -> Pair<Int, Int>,
    private val grabController: GrabController,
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

    /** 单一决策点。策略与绑定键集合都是现取，方案切换后下一次按键立刻生效。 */
    private val router = InterceptRouter(
        policyProvider = { activeProfile()?.intercept ?: InterceptPolicy() },
        mappedKeysProvider = { activeProfile()?.mappedKeys() ?: emptySet() },
    )

    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    init {
        // 冷启动闭环（P2-6「映射方案可保存并在下次启动生效」）：
        // 构造时就把磁盘上的当前方案同步进状态，否则未点「开始监听」前状态页一直显示「未选择」。
        // 只同步展示字段（profileName / bindingCount），**不**触发 grabController.sync() 或
        // 任何启动/暂停逻辑 —— 冷启动不得误发起内核独占。
        syncProfileState(activeProfile())
    }

    /**
     * 回注自激抑制 / 速率兜底 / 卡键看门狗（D1 + D4）。
     *
     * 只在 [keyDispatcher] 单线程上使用，因此内部用普通集合即可，无需加锁。
     * 看门狗虽然由 [timer] 触发，但会 `keyDispatcher.execute` 回到该线程执行，不破坏这个前提。
     */
    private val passThroughGuard = PassThroughGuard()

    /** 卡键看门狗句柄：[start] 时装上、[stop] 时撤销。 */
    @Volatile
    private var stuckKeyWatchdog: ScheduledFuture<*>? = null

    /** 无障碍档位的消费决策装到了哪个 adapter 上（停止时要摘掉）。 */
    @Volatile
    private var consumerAdapter: KeyConsumer? = null

    /**
     * T4 互射出口：把「被映射的按键」转发给对端。
     *
     * 为空表示未启用互射（默认），此时整条链路与 T3 完全一致，零副作用。
     * 实现方（[icu.wldwz.gamepadmapper.crossfire.CrossfireSession]）必须自己保证非阻塞 ——
     * 这个回调是在 [keyDispatcher] 上执行的，阻塞会直接拖慢注入。
     */
    @Volatile
    private var crossfireSink: ((keyCode: Int, isDown: Boolean) -> Unit)? = null

    /** 装上/摘掉互射出口。传 `null` 即关闭转发。 */
    fun setCrossfireSink(sink: ((keyCode: Int, isDown: Boolean) -> Unit)?) {
        crossfireSink = sink
    }

    // ------------------------------------------------------------ T5：前台服务生命周期钩子

    /**
     * [start] 成功后的回调。App 层装配它去启动 [icu.wldwz.gamepadmapper.service.MappingForegroundService]，
     * 让「开始监听」的三个入口（状态页、通知按钮恢复、服务自恢复）不必各自拼装服务启动逻辑。
     */
    @Volatile
    var onSessionStarted: (() -> Unit)? = null

    /** [stop] 之后的回调（App 层停止前台服务）。 */
    @Volatile
    var onSessionStopped: (() -> Unit)? = null

    // ------------------------------------------------------------ T5：暂停（只停注入，不停捕获）

    /**
     * 暂停注入。语义（规格二.3）：
     * - **只停注入**：被映射的键不再转成触摸/按键注入，改记 [MappingSession.SessionState.pausedSkippedCount]；
     * - **不停捕获**：拦截路由、事件统计、延迟台账照常 —— 亮屏要立即恢复，日志还能帮助诊断；
     * - **互射转发照常**：对端注入不受本机息屏影响（是否该跟随暂停见交付说明的遗留风险）。
     *
     * 未运行时调用是 no-op（暂停是运行态的属性）；重复暂停幂等，但会更新原因。
     */
    fun pause(reason: String) {
        if (!_state.value.running) {
            Log.d(tag, "pause() 忽略：会话未在运行（reason=$reason）")
            return
        }
        val current = _state.value
        if (current.paused && current.pausedReason == reason) return
        _state.update { it.copy(paused = true, pausedReason = reason) }
        Log.i(tag, "已暂停：$reason（只停注入，捕获与互射照常）")
    }

    /** 恢复注入。未暂停时调用是 no-op。 */
    fun resume() {
        if (!_state.value.paused) return
        _state.update { it.copy(paused = false, pausedReason = null) }
        Log.i(tag, "已恢复注入")
    }

    /** 开始监听。重复调用安全。 */
    fun start(): Boolean {
        if (_state.value.running) return true

        val adapter = permissionManager.current
        if (adapter == null) {
            Log.w(tag, "当前无可用档位，无法开始监听（tier=${permissionManager.tier.value}）")
            _state.value = _state.value.copy(running = false, tier = permissionManager.tier.value)
            return false
        }
        if (adapter.tier == PermissionTier.ACCESSIBILITY) {
            Log.w(tag, "无障碍档位无法监听 HID 按键，只能被动接收 onKeyEvent")
        }

        // 无障碍档位（T04）：只吃 router 判定要拦的键，其余交还系统
        (adapter as? KeyConsumer)?.let { consumer ->
            consumer.setKeyConsumeDecider { event ->
                val route = router.route(event.keyCode, grabController.isGrabbing)
                route == Route.MAPPED || route == Route.SWALLOWED
            }
            consumerAdapter = consumer
        }

        // 捕获回调由 GrabController 统一挂载（它同时负责独占，避免两处 registerKeyListener 打架）
        // 新一轮会话从零开始统计：guard 的抑制台账与 SessionState 的所有计数必须同时归零，
        // 否则 UI 上「已回注 N 次」跨两轮累加、「已抑制回环 M 次」只算本轮，两个数字对不上（D5）
        passThroughGuard.reset()
        _state.update { it.resetCounters() }
        startStuckKeyWatchdog()
        grabController.sync(router.needsExclusiveGrab())

        val profile = activeProfile()
        _state.update {
            it.copy(
                running = true,
                tier = adapter.tier,
                profileName = profile?.name,
                bindingCount = profile?.bindings?.size ?: 0,
                // 新一轮会话不得继承上一轮的暂停态
                paused = false,
                pausedReason = null,
            )
        }
        refreshInterceptState()
        Log.i(
            tag,
            "监听已启动，档位=${adapter.tier} needGrab=${router.needsExclusiveGrab()}",
        )
        onSessionStarted?.let { hook ->
            runCatching { hook() }.onFailure { t -> Log.w(tag, "onSessionStarted 回调失败", t) }
        }
        return true
    }

    fun stop() {
        runCatching { consumerAdapter?.setKeyConsumeDecider(null) }
        consumerAdapter = null
        stopStuckKeyWatchdog()
        // 关键：停止时必须 ungrab（内部含卡键补 UP），否则手柄对该用户永久失灵
        grabController.release()
        executor.releaseAll()
        _state.update {
            it.copy(
                running = false,
                // 暂停是运行态的属性：停了就不存在「暂停中」，但 pausedSkippedCount 归计数口径，
                // 与其他计数一样只在下一次 start() 时归零（D5 一致精神）
                paused = false,
                pausedReason = null,
                interceptState = InterceptState.IDLE,
                interceptDevice = null,
                interceptReason = null,
            )
        }
        Log.i(tag, "监听已停止")
        onSessionStopped?.let { hook ->
            runCatching { hook() }.onFailure { t -> Log.w(tag, "onSessionStopped 回调失败", t) }
        }
    }

    fun release() {
        stop()
        runCatching { timer.shutdownNow() }
        runCatching { keyDispatcher.shutdownNow() }
    }

    /**
     * 捕获线程到达的按键入口（由 [GrabController] 的回调转来）。
     *
     * 统一丢到 [keyDispatcher]，注入不占用 UI 线程，也不占用捕获线程。
     */
    fun dispatchCapturedKey(event: KeyEvent) {
        keyDispatcher.execute { onKeyEvent(event) }
    }

    /**
     * [GrabController] 的状态变化回调。
     *
     * 可能在 grab 线程上调用，因此内部统一走 [MutableStateFlow.update]（原子读改写），
     * 否则会和 keyDispatcher 上的按键计数互相覆盖。
     */
    fun onInterceptStateChanged() {
        refreshInterceptState()
    }

    /** 方案变更后调用，让下一次按键用新配置，并重新评估是否需要独占。 */
    fun onProfileChanged() {
        val profile = activeProfile()
        // T5（规格二.5）：方案切换/编辑保存后，暂停行为立即按新方案生效。
        // 若正因息屏暂停、而新方案明确不要息屏暂停 → 立即恢复（屏幕仍灭着，语义上不该继续暂停）；
        // 反方向无需动作：新方案要求息屏暂停时，等下一次 SCREEN_OFF 才触发。
        if (
            _state.value.paused &&
            _state.value.pausedReason == PAUSE_REASON_SCREEN_OFF &&
            profile?.pauseOnScreenOff == false
        ) {
            Log.i(tag, "新方案 pauseOnScreenOff=false，解除息屏暂停")
            resume()
        }
        syncProfileState(profile)
        grabController.sync(router.needsExclusiveGrab())
        refreshInterceptState()
    }

    /**
     * 权限适配器被替换后的恢复钩子：会话运行中必须立刻重新 sync 独占，
     * 否则独占静默丢失（K40 实测：重探测拆掉独占后按 B 直接变系统返回键）。
     *
     * 由 `PermissionManager.onAdapterReplaced` 在适配器重建时触发；会话未运行时不做事。
     */
    fun onPermissionAdapterChanged() {
        if (!_state.value.running) return
        Log.i(tag, "权限适配器已更换，重新同步独占（needGrab=${router.needsExclusiveGrab()}）")
        grabController.sync(router.needsExclusiveGrab())
    }

    /**
     * 只把当前方案的展示字段（名称 / 绑定数）写入状态，不触发任何副作用。
     *
     * 构造时（冷启动）与 [onProfileChanged] 共用；[start] 还要同时改 running/tier 等字段，
     * 仍走自己的整块 update。
     */
    private fun syncProfileState(profile: MappingProfile?) {
        _state.update {
            it.copy(
                profileName = profile?.name,
                bindingCount = profile?.bindings?.size ?: 0,
            )
        }
    }

    /** 状态页「重新应用」：重新扫描 + 重试独占（ACQUIRING/FAILED 后手动重试的入口）。 */
    fun reapplyIntercept() {
        grabController.sync(router.needsExclusiveGrab())
        refreshInterceptState()
    }

    /** 把 [GrabController] 的状态镜像进 [SessionState]（无按键时 UI 也能看到迁移）。 */
    private fun refreshInterceptState() {
        val count = interceptedKeyCount()
        _state.update {
            it.copy(
                interceptState = grabController.state.value,
                interceptDevice = grabController.deviceDescription,
                interceptReason = grabController.reason,
                interceptKeyCount = count,
            )
        }
    }

    /**
     * 当前策略下「被拦的已知键数」。
     *
     * [InterceptMode.ALL] 无法枚举（语义就是「全部」），返回 `-1` 作哨兵，UI 显示「全部按键」。
     */
    private fun interceptedKeyCount(): Int {
        val policy = router.policy()
        if (policy.mode == InterceptMode.ALL) return -1
        val keys = HashSet<Int>()
        if (policy.mode != InterceptMode.NONE) keys += router.mappedKeys()
        if (policy.mode == InterceptMode.MAPPED_AND_EXTRA) keys += policy.extraKeys
        if (policy.interceptHome) keys += InterceptPolicy.SYSTEM_HOME_KEYS
        if (policy.interceptGamepadBack) keys += InterceptPolicy.GAMEPAD_BACK_KEYS
        return keys.size
    }

    private fun onKeyEvent(event: KeyEvent) {
        val captureUptime = android.os.SystemClock.uptimeMillis()
        val profile = activeProfile()
        val binding = profile?.find(event.keyCode)
        val exclusive = grabController.isGrabbing
        val route = router.route(event.keyCode, exclusive)
        // 让看门狗知道用户是不是还按着这个键 —— 只超时判断会误伤真机长按（见 PassThroughGuard）
        passThroughGuard.onCapturedKey(event.keyCode, event.action == KeyEvent.ACTION_DOWN)
        // 每次分派都留痕：T3 的现场问题几乎都能靠这一行定位（路由 + 是否独占 + 是否回注）
        Log.d(
            tag,
            "route=$route keyCode=${event.keyCode} action=${event.action} exclusive=$exclusive",
        )

        var passed = false
        var swallowed = false
        var pausedSkipped = false
        when (route) {
            Route.MAPPED -> {
                if (_state.value.paused) {
                    // T5：暂停期间不执行注入（规格二.3）。该键既不注入也不回注 ——
                    // 独占下系统本来就收不到，等价于被吞，等亮屏恢复后继续服务。
                    pausedSkipped = true
                    Log.d(
                        tag,
                        "暂停中跳过注入 keyCode=${event.keyCode} action=${event.action}",
                    )
                } else if (event.action == KeyEvent.ACTION_DOWN) {
                    // 被拦 + 有绑定：只注入触摸，**不回注** —— 这就是「系统不再同时响应」
                    executor.onKeyDown(profile, event.keyCode, captureUptime)
                } else {
                    executor.onKeyUp(event.keyCode)
                }
                // T4：同时转给互射对端。只转 MAPPED 是刻意的：
                // PASS_THROUGH 的键在本机已经原样回注给系统，再转出去会让对端重复触发；
                // 而回注回声即使被捕获到，其路由也不是 MAPPED，天然不会被转出去（防自激）。
                // T5：暂停期间转发照常（规格二.3 明确「互射转发照常」）。
                crossfireSink?.invoke(event.keyCode, event.action == KeyEvent.ACTION_DOWN)
            }

            Route.PASS_THROUGH -> {
                passed = passThrough(event) == PassThroughOutcome.INJECTED
            }

            Route.SWALLOWED -> {
                swallowed = true
                Log.d(tag, "swallowed keyCode=${event.keyCode} action=${event.action}")
            }

            Route.IGNORED -> Unit
        }

        val current = _state.value
        _state.update {
            it.copy(
                lastKeyCode = event.keyCode,
                lastKeyName = KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_"),
                lastBinding = binding,
                lastCaptureUptime = captureUptime,
                eventCount = current.eventCount + 1,
                lastInjected = route == Route.MAPPED &&
                    event.action == KeyEvent.ACTION_DOWN &&
                    binding != null &&
                    !pausedSkipped,
                pausedSkippedCount = current.pausedSkippedCount + if (pausedSkipped) 1 else 0,
                passedThroughCount = current.passedThroughCount + if (passed) 1 else 0,
                swallowedCount = current.swallowedCount + if (swallowed) 1 else 0,
                suppressedEchoCount = passThroughGuard.suppressedEchoCount,
                rateLimitedCount = passThroughGuard.rateLimitedCount,
                stuckKeyRepairedCount = passThroughGuard.stuckKeyRepairedCount,
                interceptState = grabController.state.value,
                interceptDevice = grabController.deviceDescription,
                interceptReason = grabController.reason,
            )
        }
    }

    /**
     * 把未拦截键原样回注给系统。
     *
     * 两道防线（顺序固定，见 [PassThroughGuard]）：
     * 1. 回环抑制 —— 注入事件在部分环境会被反射回我们独占的 evdev，不挡住就是无限自激；
     * 2. 速率兜底 —— 任何未预料的高频来源都不许把 CPU 打满。
     *
     * 事件本身必须用 [PassThroughEvent.build] 构造：`deviceId=-1` + `source=SOURCE_GAMEPAD`。
     */
    private fun passThrough(event: KeyEvent): PassThroughOutcome {
        val adapter = permissionManager.current ?: return PassThroughOutcome.FAILED
        val isDown = event.action == KeyEvent.ACTION_DOWN
        val now = android.os.SystemClock.uptimeMillis()

        when (passThroughGuard.shouldInject(event.keyCode, isDown, now)) {
            PassThroughGuard.Decision.SuppressedEcho -> {
                Log.d(tag, "回环抑制 keyCode=${event.keyCode} isDown=$isDown")
                return PassThroughOutcome.SUPPRESSED_ECHO
            }

            PassThroughGuard.Decision.RateLimited -> {
                Log.w(tag, "回注限流 keyCode=${event.keyCode} isDown=$isDown")
                return PassThroughOutcome.RATE_LIMITED
            }

            PassThroughGuard.Decision.Inject -> Unit
        }

        val copy = PassThroughEvent.build(event.action, event.keyCode)
        if (adapter.injectKeyEvent(copy)) {
            grabController.recordPassThrough(copy)
            // 台账只记「真的发出去了」的事件：被抑制/限流的不能进，否则会凭空造出卡键
            passThroughGuard.onInjected(event.keyCode, isDown, now)
            return PassThroughOutcome.INJECTED
        }
        Log.w(tag, "回注失败 keyCode=${event.keyCode} action=${event.action}")
        return PassThroughOutcome.FAILED
    }

    // ------------------------------------------------------------ 卡键看门狗（D4）

    /**
     * 装上看门狗。复用既有的 `gpm-inject-timer`，**不新起线程**；
     * 每 [STUCK_WATCHDOG_PERIOD_MS] 把一次检查丢到 [keyDispatcher]，
     * 保证 [PassThroughGuard] 始终只在单线程上被访问。
     */
    private fun startStuckKeyWatchdog() {
        stuckKeyWatchdog?.cancel(false)
        stuckKeyWatchdog = timer.scheduleWithFixedDelay(
            {
                runCatching {
                    keyDispatcher.execute { runCatching { repairStuckKeys() } }
                }
            },
            STUCK_WATCHDOG_PERIOD_MS,
            STUCK_WATCHDOG_PERIOD_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun stopStuckKeyWatchdog() {
        runCatching { stuckKeyWatchdog?.cancel(false) }
        stuckKeyWatchdog = null
    }

    /**
     * 对「注入过 DOWN 但没注入 UP」且用户已松手的键补发 UP。
     *
     * 为什么需要它：闸 1 只按 `(keyCode, isDown)` 分别抑制，回声链会留下
     * 「回声 DOWN 注入成功、回声 UP 被判回声吞掉」的组合，系统视角该键永远按下。
     *
     * 补发的 UP **不经过** [PassThroughGuard.shouldInject]：否则可能被自己的抑制闸吞掉，
     * 卡键就永远修不掉。
     */
    private fun repairStuckKeys() {
        // 看门狗自愈：本地 ACTIVE 但适配器已失去独占（被 detect 重建 / release 掉）→ 立刻重新 sync。
        // 必须放在 stuck.isEmpty() 早退之前：独占丢了和有没有卡键无关。
        if (_state.value.running && grabController.state.value == InterceptState.ACTIVE && !grabController.isGrabbing) {
            Log.w(tag, "独占态失效（适配器被替换或释放），重新同步")
            grabController.sync(router.needsExclusiveGrab())
        }
        val stuck = passThroughGuard.collectStuckKeys(android.os.SystemClock.uptimeMillis())
        if (stuck.isEmpty()) return
        val adapter = permissionManager.current
        for (keyCode in stuck) {
            Log.w(tag, "看门狗：keyCode=$keyCode 注入过 DOWN 却没有 UP，补发 UP 防卡键")
            if (adapter == null) continue
            val up = PassThroughEvent.build(KeyEvent.ACTION_UP, keyCode)
            if (adapter.injectKeyEvent(up)) {
                grabController.recordPassThrough(up)
            }
        }
        _state.update { it.copy(stuckKeyRepairedCount = passThroughGuard.stuckKeyRepairedCount) }
    }

    private fun activeProfile(): MappingProfile? = profileStore.load().active

    /**
     * 仅调试用：绕过 evdev 直接喂一个按键事件。
     *
     * 目的是在没有实体手柄（或模拟器的输入虚拟化会干扰 evdev 注入）时，
     * 单独验证「按键 → 路由 → 映射 → 注入 → 落地」这一段链路与延迟。
     * 它不覆盖 evdev 捕获那一段，那一段由捕获日志单独取证。
     */
    fun debugFeedKey(keyCode: Int, down: Boolean) {
        val event = KeyEvent(if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, keyCode)
        dispatchCapturedKey(event)
    }

    /**
     * 测试钩子：同步派发一个按键事件并等待其处理完成。
     *
     * [dispatchCapturedKey] 是异步的（丢进 [keyDispatcher] 队列就返回），
     * 单测里没法在紧随其后的断言中读到确定的计数；`submit().get()` 阻塞到
     * [onKeyEvent] 真正跑完，让「暂停跳过 N 次」这类断言无需轮询。
     */
    internal fun dispatchCapturedKeyAndWait(event: KeyEvent) {
        keyDispatcher.submit { onKeyEvent(event) }.get()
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
        // ---- T3 新增 6 字段 ----
        /** 拦截链路状态。 */
        val interceptState: InterceptState = InterceptState.IDLE,
        /** 已独占设备的展示名（`Xiaomi Joystick (/dev/input/event5)`）。 */
        val interceptDevice: String? = null,
        /** 未拦截/失败的人类可读原因，直接上 UI。 */
        val interceptReason: String? = null,
        /** 当前策略下被拦的已知键数；`-1` 表示 [InterceptMode.ALL]（全部，无法枚举）。 */
        val interceptKeyCount: Int = 0,
        /** 已回注给系统的按键事件数（PASS_THROUGH）。 */
        val passedThroughCount: Int = 0,
        /** 被静音的按键事件数（SWALLOWED）。 */
        val swallowedCount: Int = 0,
        /** 被判定为回环回声而丢弃的回注次数（[PassThroughGuard] 闸 1）。 */
        val suppressedEchoCount: Int = 0,
        /** 被速率上限丢弃的回注次数（[PassThroughGuard] 闸 2）。 */
        val rateLimitedCount: Int = 0,
        /** 看门狗补发 UP 的次数（[PassThroughGuard] 卡键兜底）。 */
        val stuckKeyRepairedCount: Int = 0,
        // ---- T5 新增 3 字段 ----
        /** 是否处于暂停（只停注入、不停捕获，规格二.3）。 */
        val paused: Boolean = false,
        /** 暂停原因（如 [PAUSE_REASON_SCREEN_OFF]），直接上 UI 与通知。 */
        val pausedReason: String? = null,
        /** 暂停期间被跳过的注入事件数（DOWN 与 UP 各计一次）。 */
        val pausedSkippedCount: Int = 0,
    ) {

        /**
         * 计数归零（保留 running / tier / 方案信息）。
         *
         * **所有计数一律按会话统计**：`start()` 时统一归零。
         * 否则 UI 上「已回注 N 次」会跨会话累加，而 guard 的「已抑制回环 M 次」只算本轮，
         * 两个数字口径不一致，看的人会误判（D5）。
         */
        fun resetCounters(): SessionState = copy(
            eventCount = 0,
            passedThroughCount = 0,
            swallowedCount = 0,
            suppressedEchoCount = 0,
            rateLimitedCount = 0,
            stuckKeyRepairedCount = 0,
            pausedSkippedCount = 0,
            lastKeyCode = -1,
            lastKeyName = "",
            lastBinding = null,
            lastCaptureUptime = -1,
            lastInjected = false,
        )
    }

    /** 一次回注尝试的结果（用于计数与日志区分，不对外暴露）。 */
    private enum class PassThroughOutcome {
        INJECTED,
        SUPPRESSED_ECHO,
        RATE_LIMITED,
        FAILED,
    }

    private companion object {
        /** 看门狗周期：500ms 足够快（卡键多挂半秒不会有人察觉），又不至于空转耗电。 */
        const val STUCK_WATCHDOG_PERIOD_MS = 500L
    }
}
