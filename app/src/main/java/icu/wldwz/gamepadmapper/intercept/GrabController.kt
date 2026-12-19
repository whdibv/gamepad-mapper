package icu.wldwz.gamepadmapper.intercept

import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import icu.wldwz.gamepadmapper.permission.EvdevIoctl
import icu.wldwz.gamepadmapper.permission.ExclusiveGrabber
import icu.wldwz.gamepadmapper.permission.GrabResult
import icu.wldwz.gamepadmapper.permission.HeldKeyTracker
import icu.wldwz.gamepadmapper.permission.KeyListenerHandle
import icu.wldwz.gamepadmapper.permission.PermissionAdapter
import icu.wldwz.gamepadmapper.permission.PermissionTier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * 拦截链路的整体状态（对外只暴露这个 + 原因字符串，不暴露 GrabResult 细节）。
 */
enum class InterceptState {
    /** 未独占：要么没有拦截需求，要么还没开始。 */
    IDLE,

    /** 正在独占（扫描设备 / 起 helper / ioctl）。**这段窗口期按键仍会回桌面**，UI 要如实显示。 */
    ACQUIRING,

    /** 独占生效，该设备只服务映射。 */
    ACTIVE,

    /** 本机 ioctl 能力不可用（反射形状全失败）→ 该档位拦不住。 */
    UNSUPPORTED,

    /** 其他失败（设备找不到 / 无权限 / 被占用 / 未知）。 */
    FAILED,
}

/**
 * 设备独占总闸门（设计文档 §3.5）。
 *
 * 职责边界很窄但很关键：**决定要不要独占、去独占、以及在所有退出路径上解除独占**。
 * 它不做按键路由（那是 [InterceptRouter]），也不做注入（那是 PermissionAdapter）。
 *
 * ## 四条硬约束（违反任何一条都是 P0）
 *
 * 1. `needGrab == false` 时**绝不调用 grab**：方案里没绑定就不许动设备，零副作用。
 * 2. `exclusiveActive == false` 时上层**永不回注**（由 [isGrabbing] 暴露给 router 保证）。
 * 3. ungrab **之前**必须把仍按住的回注键补发 UP，否则系统视角该键永远按下（卡键）。
 * 4. 全程在**单线程 executor** 上执行：`su` / `app_process` 起进程要 0.6–8s（T2 实测），
 *    主线程调用必 ANR。
 */
class GrabController(
    private val adapterProvider: () -> PermissionAdapter?,
    private val scanner: EvdevDeviceScanner,
    /** 捕获到的按键回调（装到 adapter 的 registerKeyListener 上）。 */
    private val onEvent: (KeyEvent) -> Unit,
    /** 状态变化回调：让 UI 在**没有按键**时也能看到 ACQUIRING→ACTIVE 的迁移。 */
    private val onStateChanged: () -> Unit = {},
) {

    private val tag = "GrabController"

    /**
     * 单线程执行器：所有 grab/ungrab 串行执行。
     *
     * 串行是必须的 —— 并发 sync 会让「先 grab 后 ungrab」的顺序颠倒，
     * 留下一个永远没人解除的独占（手柄全哑）。
     */
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gpm-grab-control").apply { isDaemon = true }
    }

    private val _state = MutableStateFlow(InterceptState.IDLE)
    val state: StateFlow<InterceptState> = _state.asStateFlow()

    /** 已独占设备的展示名（`Xiaomi Joystick (/dev/input/event5)`）。 */
    @Volatile
    var deviceDescription: String? = null
        private set

    /** 失败原因（人类可读，直接上 UI）。 */
    @Volatile
    var reason: String? = null
        private set

    /**
     * 独占是否真的生效。
     *
     * **这是回注的唯一开关**：false 时上层绝不能回注，否则系统 + 回注双触发。
     *
     * 刻意做成「现查适配器」而不是只读本地标志位：`PermissionManager.detect()` 会
     * `releaseCurrent()` 把旧适配器释放掉（例如用户切回主界面触发重新探测），
     * 此时本地标志位仍是 true 但设备早已 ungrab —— 那种「假独占」会让路由继续按
     * PASS_THROUGH/SWALLOWED 处理，行为完全错误。宁可多一次 volatile 读，也不许撒谎。
     */
    val isGrabbing: Boolean
        get() = exclusiveFlag && (adapterProvider() as? ExclusiveGrabber)?.exclusiveActive == true

    /** 本地标志位：只有 [doSync] 在 grab/ungrab 成功后改写。 */
    @Volatile
    private var exclusiveFlag: Boolean = false

    /** 当前档位是否具备独占能力（用于 UI 区分「档位不支持」与「执行失败」）。 */
    val grabSupported: Boolean
        get() = adapterProvider() is ExclusiveGrabber

    /** 已挂上的监听句柄；null = 未挂。 */
    private var listenerHandle: KeyListenerHandle? = null
    private var listenerAdapter: PermissionAdapter? = null

    /** 仍按住的回注键台账：ungrab 前补 UP，防卡键。 */
    private val heldPassThrough = HeldKeyTracker()

    /**
     * 同步独占状态（幂等、异步）。
     *
     * @param needGrab 由 `InterceptRouter.needsExclusiveGrab()` 给出；false 时若正在独占则解除。
     */
    fun sync(needGrab: Boolean) {
        executor.execute { doSync(needGrab) }
    }

    /**
     * 记账：某个键已经作为 PASS_THROUGH 回注下去了。
     *
     * 由 [icu.wldwz.gamepadmapper.mapping.MappingSession] 在注入成功后调用。
     */
    fun recordPassThrough(event: KeyEvent) {
        heldPassThrough.record(event.action, event.keyCode)
    }

    /** 释放：解除独占 + 摘掉监听。会话停止 / 界面销毁时必须调用。 */
    fun release() {
        executor.execute {
            doSync(needGrab = false)
            detachListener()
        }
    }

    // ------------------------------------------------------------ 内部（全部在 executor 线程）

    private fun doSync(needGrab: Boolean) {
        val adapter = adapterProvider()
        // 诊断日志：真机日志里「没有 grab 线索」时，这一行能区分「适配器为空 / 不支持独占 / 扫描为空 / grab 失败」
        Log.i(
            DIAG_TAG,
            "GrabController.doSync needGrab=$needGrab adapter=${adapter?.tier ?: "null"} " +
                "grabSupported=${adapter is ExclusiveGrabber} currentState=${_state.value} " +
                "exclusiveFlag=$exclusiveFlag device=${deviceDescription ?: "null"}",
        )
        if (adapter == null) {
            if (exclusiveFlag) releaseGrab(adapter = null)
            detachListener()
            transition(InterceptState.IDLE, device = null, reason = "当前无可用权限档位")
            Log.i(DIAG_TAG, "GrabController: adapter=null（无可用权限档位），保持 IDLE")
            return
        }
        attachListener(adapter)

        if (!needGrab) {
            // 硬约束 1：没有拦截需求就绝不 grab；若已在独占则解除
            if (exclusiveFlag) {
                releaseGrab(adapter)
            } else {
                transition(InterceptState.IDLE, device = null, reason = null)
            }
            Log.i(tag, "无需独占（策略没有可拦截的键），保持只读捕获")
            return
        }

        val grabber = adapter as? ExclusiveGrabber
        if (grabber == null) {
            transition(
                InterceptState.UNSUPPORTED,
                device = null,
                reason = "当前档位（${adapter.tier.label}）不支持内核独占，只能被动接收按键",
            )
            Log.w(tag, "档位 ${adapter.tier} 不支持独占")
            return
        }

        if (grabber.exclusiveActive) {
            exclusiveFlag = true
            transition(InterceptState.ACTIVE, device = deviceDescription, reason = null)
            Log.i(DIAG_TAG, "GrabController: 适配器已处于独占态，直接置 ACTIVE（device=${deviceDescription ?: "null"}）")
            return
        }

        transition(InterceptState.ACQUIRING, device = null, reason = null)

        val devices = scanner.scan()
        val device = scanner.pick(devices)
        Log.i(
            DIAG_TAG,
            "GrabController 设备枚举：扫描到 ${devices.size} 个 " +
                "[${devices.joinToString("; ") { "${it.name}@${it.path}${if (it.hasGamepadButtons) "[gp]" else ""}" }.take(600)}] " +
                "→ pick=${device?.displayName ?: "null"}",
        )
        if (device == null) {
            val why = if (devices.isEmpty()) {
                "无法读取设备列表（getevent -pl / dumpsys input / /proc/bus/input/devices 均失败），当前档位可能没有 shell 权限"
            } else {
                "未找到手柄设备（共 ${devices.size} 个输入设备，均被排除或不含手柄按键）"
            }
            transition(InterceptState.FAILED, device = null, reason = why)
            Log.w(tag, why)
            return
        }
        Log.i(tag, "选中设备 ${device.displayName}（共扫描到 ${devices.size} 个）")

        // 先装回调再 grab：T02 的 adapter 在 grab 后会停掉 getevent，改由独占通道喂事件，
        // 回调必须是同一个，否则独占期间按键全丢。
        val result = grabber.startExclusive(device.path)
        Log.i(DIAG_TAG, "GrabController.startExclusive(${device.path}) → $result")
        when (result) {
            GrabResult.SUCCESS -> {
                exclusiveFlag = true
                transition(InterceptState.ACTIVE, device = device.displayName, reason = null)
                Log.i(tag, "独占生效 ${device.displayName}")
            }

            GrabResult.UNSUPPORTED -> {
                exclusiveFlag = false
                transition(
                    InterceptState.UNSUPPORTED,
                    device = null,
                    reason = "本机内核 ioctl 不可用（${EvdevIoctl.probeFailure ?: "反射探测失败"}）",
                )
                Log.w(tag, "独占不可用：UNSUPPORTED")
            }

            else -> {
                exclusiveFlag = false
                transition(
                    InterceptState.FAILED,
                    device = null,
                    reason = describeFailure(result, device.path),
                )
                Log.w(tag, "独占失败 ${device.path} → $result")
            }
        }
    }

    private fun describeFailure(result: GrabResult, path: String): String = when (result) {
        GrabResult.DEVICE_NOT_FOUND -> "设备不存在或已被移除（$path）"
        GrabResult.NO_PERMISSION -> "没有权限打开 $path（SELinux 或组权限）"
        GrabResult.BUSY -> "$path 已被其他程序独占"
        GrabResult.UNSUPPORTED -> "本机不支持内核独占"
        GrabResult.SUCCESS -> ""
        GrabResult.FAILED -> "独占 $path 时发生未知错误"
    }

    /**
     * 解除独占。顺序是硬要求（设计文档 §5.3）：
     * 置 `exclusiveFlag=false`（此后 [isGrabbing] 恒 false，上层不再回注）
     * → 补发仍按住的 UP → 真正 ungrab。
     */
    private fun releaseGrab(adapter: PermissionAdapter?) {
        exclusiveFlag = false
        flushHeldPassThrough(adapter)
        (adapter as? ExclusiveGrabber)?.stopExclusive()
        transition(InterceptState.IDLE, device = null, reason = null)
        Log.i(tag, "已解除独占")
    }

    /**
     * 卡键兜底。
     *
     * 补发的 UP 走 `adapter.injectKeyEvent`，顺带把 adapter 内部那份台账也清掉
     * （adapter 只在独占期间记账，UP 进来就删），所以不会出现「两次 UP」。
     */
    private fun flushHeldPassThrough(adapter: PermissionAdapter?) {
        if (adapter == null) {
            heldPassThrough.clear()
            return
        }
        val count = heldPassThrough.flushUps { keyCode ->
            val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
            runCatching { up.source = InputDevice.SOURCE_GAMEPAD }
            adapter.injectKeyEvent(up)
        }
        if (count > 0) Log.i(tag, "ungrab 前补发 $count 个回注键 UP（防卡键）")
    }

    private fun attachListener(adapter: PermissionAdapter) {
        if (listenerAdapter === adapter && listenerHandle != null) return
        detachListener()
        listenerHandle = adapter.registerKeyListener { event -> onEvent(event) }
        listenerAdapter = adapter
        Log.i(tag, "已挂载按键回调（档位 ${adapter.tier}）")
    }

    private fun detachListener() {
        runCatching { listenerHandle?.unregister() }
        listenerHandle = null
        listenerAdapter = null
    }

    private fun transition(next: InterceptState, device: String?, reason: String?) {
        this.deviceDescription = device
        this.reason = reason
        _state.value = next
        runCatching { onStateChanged() }
    }

    private companion object {
        /** 诊断日志 tag（独立于业务 tag，导出日志时一眼能看到拦截链路）。 */
        const val DIAG_TAG = "gpm-diag"
    }
}
