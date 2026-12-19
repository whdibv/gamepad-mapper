package icu.wldwz.gamepadmapper.permission

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shizuku 服务三态（T7 门禁⑥）。
 *
 * 区分「没跑」与「在跑但本 App 未授权」：后者是唯一可以主动弹授权框的状态。
 */
enum class ShizukuState {
    /** binder 不在，或 Shizuku 版本低于 v11（不支持运行时授权）。 */
    NOT_RUNNING,

    /** 服务在跑，但本 App 尚未获得授权，可经 [PermissionManager.requestShizukuPermission] 申请。 */
    NEED_PERMISSION,

    /** 已授权，可直接绑定 UserService 使用。 */
    READY,
}

/**
 * Shizuku 三态判定（纯函数）。
 *
 * 静态 [rikka.shizuku.Shizuku] 调用留在 [EnvironmentProbe.shizukuState] 里，
 * 判定规则抽出来，JVM 单测可直接覆盖三态映射。
 */
internal fun classifyShizukuState(
    binderAlive: Boolean,
    preV11: Boolean,
    permissionGranted: Boolean,
): ShizukuState = when {
    !binderAlive || preV11 -> ShizukuState.NOT_RUNNING
    permissionGranted -> ShizukuState.READY
    else -> ShizukuState.NEED_PERMISSION
}

/**
 * 权限档位管理器（需求书 2.1「运行时检测」）。
 *
 * 按 **Shizuku 可用 > su 可用 > 无障碍已开启** 的顺序自动探测，
 * 选定当前生效档位并对外暴露 StateFlow，主界面徽标据此实时刷新。
 * 上层只通过 [current] 拿适配器，不自己判断环境。
 *
 * T7 门禁⑥：额外暴露 [shizukuState] 三态，并在 NEED_PERMISSION 时提供
 * [requestShizukuPermission] 主动发起授权申请 —— 这是实机唯一的授权路径。
 */
class PermissionManager(
    private val context: Context,
    private val probe: EnvironmentProbe = EnvironmentProbe(),
    private val adapterFactory: AdapterFactory = AdapterFactory(context),
) {

    private val tag = "PermissionManager"

    private val _tier = MutableStateFlow(PermissionTier.NONE)
    val tier: StateFlow<PermissionTier> = _tier.asStateFlow()

    private val _adapter = MutableStateFlow<PermissionAdapter?>(null)
    val adapter: StateFlow<PermissionAdapter?> = _adapter.asStateFlow()

    private val _shizukuState = MutableStateFlow(ShizukuState.NOT_RUNNING)

    /** Shizuku 三态（NOT_RUNNING / NEED_PERMISSION / READY），供 UI 决定是否显示「申请权限」。 */
    val shizukuState: StateFlow<ShizukuState> = _shizukuState.asStateFlow()

    /** 当前生效档位对应的适配器；未授权时为 null。 */
    val current: PermissionAdapter? get() = _adapter.value

    /**
     * 适配器被替换/重建后的回调（[detect] 重建分支在调用线程触发）。
     *
     * 旧适配器 `release()` 会 ungrab、新适配器不继承独占 —— 上层（MappingSession）需重新 sync，
     * 否则会停在「本地 ACTIVE、实际早已 ungrab」的假象里（K40 实测：重探测后按 B 直接返回）。
     * 档位未变且适配器可用时走「保留」分支，不触发本回调。
     */
    @Volatile
    var onAdapterReplaced: (() -> Unit)? = null

    /**
     * 授权申请阶段持有并复用的通道（[ShizukuAdapter] 同时实现 [PermissionAdapter] 与
     * [ShizukuPermissionRequester]）。惰性创建、跨 detect 复用，避免重复注册权限监听器。
     */
    @Volatile
    private var shizukuRequester: ShizukuPermissionRequester? = null

    private val requestGuardLock = Any()

    /** 上次发起授权申请的时刻（0 表示没有进行中的申请），用于忽略弹窗期间的重复点击。 */
    private var lastRequestAtMs = 0L

    /**
     * 重新探测档位。App 启动、Shizuku 状态变化、用户从引导页返回时调用。
     *
     * **先探测、后决定是否重建**：档位没变且现有适配器仍然可用时**保留现有适配器**，
     * 绝不 `releaseCurrent()` —— 那会 `ShizukuAdapter.stopExclusive()` 把正在生效的内核独占
     * 拆掉（K40 实测：点「重新探测」后按 B 直接变系统返回键）。只有档位变化或适配器不可用时
     * 才重建，并触发 [onAdapterReplaced] 让上层重新 sync 独占。
     *
     * **不得在主线程调用**：su 探测要 fork 进程并可能等待授权弹窗。
     * @return 选定的档位
     */
    fun detect(): PermissionTier {
        val shizukuState = probe.shizukuState()
        _shizukuState.value = shizukuState
        if (shizukuState != ShizukuState.NEED_PERMISSION) {
            // 授权已在别处完成或服务已停：清掉申请守卫，后续可重新申请
            clearRequestMark()
        }
        val shizukuAvailable = shizukuState == ShizukuState.READY
        val suAvailable = probe.isSuAvailable()
        val a11yEnabled = probe.isAccessibilityEnabled(context)

        val tier = when {
            shizukuAvailable -> PermissionTier.SHIZUKU
            suAvailable -> PermissionTier.ROOT
            a11yEnabled -> PermissionTier.ACCESSIBILITY
            else -> PermissionTier.NONE
        }

        val existing = _adapter.value
        if (tier == _tier.value && existing != null && existing.isAvailable()) {
            // 档位未变且适配器可用：保留现有适配器，不 release（否则会 ungrab 正在生效的独占）
            Log.i(
                tag,
                "tier=$tier (shizuku=$shizukuState su=$suAvailable a11y=$a11yEnabled)" +
                    "（档位未变且适配器可用，保留现有适配器，不解除独占）",
            )
            return tier
        }

        releaseCurrent()
        _adapter.value = when (tier) {
            PermissionTier.SHIZUKU -> obtainShizukuAdapter()
            PermissionTier.ROOT -> adapterFactory.createRoot()
            PermissionTier.ACCESSIBILITY -> adapterFactory.createAccessibility()
            PermissionTier.NONE -> null
        }
        _tier.value = tier

        Log.i(
            tag,
            "tier=$tier (shizuku=$shizukuState su=$suAvailable a11y=$a11yEnabled)",
        )
        runCatching { onAdapterReplaced?.invoke() }
        return tier
    }

    /**
     * 取得 SHIZUKU 档位适配器。
     *
     * 1. 申请阶段持有的 [shizukuRequester] 若已是可用的 [PermissionAdapter]
     *    （[ShizukuAdapter] 授权回调里已 bind），直接复用 —— 不新建实例，
     *    避免同一 UserServiceArgs 下并存两个连接 / 两份权限监听器；
     * 2. 否则释放旧的申请器，经工厂新建，并在 READY 前提下立刻绑定 UserService
     *    （[ShizukuPermissionRequester.requestAndBind] 已授权分支只做 bind）。
     */
    private fun obtainShizukuAdapter(): PermissionAdapter {
        val held = shizukuRequester
        if (held is PermissionAdapter && held.isAvailable()) return held
        if (held != null) {
            runCatching { (held as? PermissionAdapter)?.release() }
            shizukuRequester = null
        }
        val created = adapterFactory.createShizuku()
        if (created is ShizukuPermissionRequester) {
            val bound = runCatching { created.requestAndBind() }.getOrDefault(false)
            if (!bound) Log.w(tag, "Shizuku 已授权但 UserService 绑定失败")
        }
        return created
    }

    /**
     * 发起 Shizuku 授权申请（T7 门禁⑥）。
     *
     * 可在主线程调用：内部切到后台执行器（探测与 bind 都可能阻塞）。
     * 仅当 [shizukuState] 为 [ShizukuState.NEED_PERMISSION] 时生效：惰性创建并持有
     * [ShizukuPermissionRequester]（[ShizukuAdapter]），调 `requestAndBind()` 弹出系统授权框。
     *
     * 授权结果由 [ShizukuAdapter] 的 `onPermissionResult` 回调送回 [onShizukuPermissionResult]：
     * - 允许 → 重新 [detect]（READY → SHIZUKU，优先于 su）；
     * - 拒绝 → 清掉申请守卫并重新读取三态，按钮保持可点（不卡死）。
     */
    fun requestShizukuPermission() {
        if (_shizukuState.value != ShizukuState.NEED_PERMISSION) {
            Log.i(tag, "requestShizukuPermission skipped: state=${_shizukuState.value}")
            return
        }
        if (!tryMarkRequestStart()) {
            Log.i(tag, "Shizuku 授权申请进行中，忽略重复点击")
            return
        }
        executor.execute {
            runCatching { doRequestShizukuPermission() }
                .onFailure { t ->
                    clearRequestMark()
                    Log.w(tag, "requestShizukuPermission failed", t)
                }
        }
    }

    private fun doRequestShizukuPermission() {
        val state = probe.shizukuState()
        _shizukuState.value = state

        if (state == ShizukuState.READY) {
            // 状态过期（已在别处授权）：直接重探，把档位切到 SHIZUKU
            clearRequestMark()
            Log.i(tag, "Shizuku 已授权，直接重新探测")
            detect()
            return
        }
        if (state != ShizukuState.NEED_PERMISSION) {
            clearRequestMark()
            Log.i(tag, "Shizuku 未运行，无法申请权限 (state=$state)")
            return
        }

        val requester = ensureShizukuRequester()
        Log.i(tag, "发起 Shizuku 授权申请")
        val bound = try {
            requester.requestAndBind()
        } catch (t: Throwable) {
            clearRequestMark()
            Log.w(tag, "requestAndBind 失败", t)
            return
        }
        if (bound) {
            // 理论上不会走到（READY 分支已拦截），兜底：权限已授予且绑定成功
            clearRequestMark()
            detect()
            return
        }
        // 返回 false：授权框已发起，等 onShizukuPermissionResult 回调。
        // 若 binder 刚好断开，回调永远不会来 —— 复核一次状态并放开守卫，避免卡死。
        val after = runCatching { probe.shizukuState() }.getOrDefault(ShizukuState.NOT_RUNNING)
        _shizukuState.value = after
        if (after == ShizukuState.NOT_RUNNING) {
            clearRequestMark()
            Log.w(tag, "Shizuku binder 不可用，授权申请未发出")
        }
    }

    private fun ensureShizukuRequester(): ShizukuPermissionRequester {
        shizukuRequester?.let { return it }
        val created = adapterFactory.createShizukuRequester { granted ->
            onShizukuPermissionResult(granted)
        }
        shizukuRequester = created
        return created
    }

    /**
     * [ShizukuAdapter] 授权结果回调入口（可能在主线程或绑定线程调用）。
     *
     * 只做状态标记 + 投递到单线程执行器，保证与 [detect] 串行。
     */
    private fun onShizukuPermissionResult(granted: Boolean) {
        clearRequestMark()
        if (granted) {
            Log.i(tag, "Shizuku 授权成功，重新探测档位")
            detectAsync()
        } else {
            Log.w(tag, "Shizuku 授权被拒绝，可重新申请")
            executor.execute {
                runCatching { _shizukuState.value = probe.shizukuState() }
            }
        }
    }

    private fun tryMarkRequestStart(): Boolean {
        synchronized(requestGuardLock) {
            val now = System.currentTimeMillis()
            if (lastRequestAtMs != 0L && now - lastRequestAtMs < REQUEST_DEBOUNCE_MS) return false
            lastRequestAtMs = now
            return true
        }
    }

    private fun clearRequestMark() {
        synchronized(requestGuardLock) { lastRequestAtMs = 0L }
    }

    /** 档位是否仍然有效；失效时自动重新探测。 */
    fun refreshIfNeeded(): PermissionTier {
        val a = _adapter.value
        return if (a == null || !a.isAvailable()) {
            Log.i(tag, "refreshIfNeeded：适配器不可用（或为空），重新探测")
            detect()
        } else {
            _tier.value
        }
    }

    /** 在后台线程探测，结果通过 [tier] / [adapter] StateFlow 推送。 */
    fun detectAsync() {
        Log.i(tag, "detectAsync 触发（重新探测）")
        executor.execute { runCatching { detect() } }
    }

    /**
     * 在后台线程**按需**重新探测。
     *
     * 与 [detectAsync] 的区别：档位仍然可用时**不动现有适配器**。
     * 界面每次 `onResume` 都无条件 `detect()` 会 `releaseCurrent()` 掉正在独占的适配器，
     * 把已建立的内核独占顺手拆掉（现象：切回主界面后拦截莫名失效）。
     */
    fun refreshAsync() {
        executor.execute { runCatching { refreshIfNeeded() } }
    }

    /** 释放当前适配器（后台线程调用）。 */
    fun releaseAsync() {
        executor.execute { releaseCurrent() }
    }

    fun releaseCurrent() {
        val current = _adapter.value
        runCatching { current?.release() }
        _adapter.value = null
        // 当前适配器若就是申请阶段持有的那个 ShizukuAdapter：release() 已摘掉权限监听器，
        // 不能再复用它发起下一次申请 —— 丢弃引用，下次按需新建。
        if (current != null && current === shizukuRequester) {
            shizukuRequester = null
        }
    }

    companion object {
        /** 同一波重复点击的忽略窗口；授权回调（允许/拒绝）会立即清除守卫，允许马上重试。 */
        private const val REQUEST_DEBOUNCE_MS = 1000L

        private val executor: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "gpm-permission").apply { isDaemon = true }
            }
    }
}

/** 环境探测，默认实现走真实系统；单测里换成打桩实现。 */
open class EnvironmentProbe {
    /**
     * Shizuku 三态探测（T7 门禁⑥）。
     *
     * binder 不在 / pre-v11 → [ShizukuState.NOT_RUNNING]；
     * 已授权 → [ShizukuState.READY]；在跑但未授权 → [ShizukuState.NEED_PERMISSION]。
     * 任何异常（binder 死亡、隐藏 API 变化、无 Android 环境的 JVM 单测）一律归为
     * NOT_RUNNING，绝不抛出。
     */
    open fun shizukuState(): ShizukuState = try {
        if (!rikka.shizuku.Shizuku.pingBinder()) {
            ShizukuState.NOT_RUNNING
        } else {
            val preV11 = rikka.shizuku.Shizuku.isPreV11()
            val granted = !preV11 && rikka.shizuku.Shizuku.checkSelfPermission() ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            classifyShizukuState(binderAlive = true, preV11 = preV11, permissionGranted = granted)
        }
    } catch (t: Throwable) {
        ShizukuState.NOT_RUNNING
    }

    /** 保持既有语义：只有 READY 才算可用。 */
    open fun isShizukuAvailable(): Boolean = shizukuState() == ShizukuState.READY

    open fun isSuAvailable(): Boolean = RootAdapter().checkSu()

    open fun isAccessibilityEnabled(context: Context): Boolean {
        val expected = "${context.packageName}/${GamepadAccessibilityService::class.java.name}"
        val enabled = android.provider.Settings.Secure.getString(
            context.contentResolver,
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }
}

/** 适配器工厂，集中创建位置便于测试替换。 */
open class AdapterFactory(private val context: Context) {
    open fun createShizuku(): PermissionAdapter = ShizukuAdapter(context)

    /**
     * 创建授权申请通道（T7 门禁⑥）。
     *
     * 与 [createShizuku] 分开：申请阶段 tier 还不是 SHIZUKU，且需要携带授权结果回调；
     * 返回的 [ShizukuAdapter] 同时是 [PermissionAdapter]，授权成功后会被直接复用。
     */
    open fun createShizukuRequester(
        onPermissionResult: (granted: Boolean) -> Unit,
    ): ShizukuPermissionRequester = ShizukuAdapter(context, onPermissionResult)

    open fun createRoot(): PermissionAdapter = RootAdapter(context)
    open fun createAccessibility(): PermissionAdapter? =
        AccessibilityServiceHolder.service?.let { AccessibilityAdapter(it) }
}

/** 持有已连接的无障碍服务实例，供 AdapterFactory 取用。 */
object AccessibilityServiceHolder {
    @Volatile
    var service: GamepadAccessibilityService? = null
}
