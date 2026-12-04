package icu.wldwz.gamepadmapper.permission

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * 内核独占（`EVIOCGRAB`）的结果。
 *
 * 用枚举而不是 `Boolean`：把「为什么失败」一路送到 UI，是本项目
 * 「降级但不静默」原则的落地 —— 失败时界面必须显示原因，不许假装拦住了。
 */
enum class GrabResult(
    /** 线上协议编号（helper 进程 → App 的 1 字节回包，AIDL 返回值）。 */
    val code: Int,
) {
    /** ioctl 返回 0，此后只有本进程的 fd 能读到该设备事件。 */
    SUCCESS(0),

    /** 反射三种形状全失败（隐藏 API 变了 / 类不存在）。 */
    UNSUPPORTED(1),

    /** 没扫到手柄型 evdev / `open` 抛 ENOENT。 */
    DEVICE_NOT_FOUND(2),

    /** `open` 抛 EACCES / ioctl 抛 EPERM（SELinux 或组权限）。 */
    NO_PERMISSION(3),

    /** ioctl 抛 EBUSY（别人已 grab）。 */
    BUSY(4),

    /** 其他异常。 */
    FAILED(5),
    ;

    companion object {
        /** 越界编号一律归一化为 [FAILED]，避免协议漂移导致崩溃。 */
        fun fromCode(code: Int): GrabResult = entries.firstOrNull { it.code == code } ?: FAILED
    }
}

/**
 * 具备内核层独占（`EVIOCGRAB`）能力的档位。仅 ROOT / SHIZUKU 实现。
 *
 * 为什么独立接口而不是往 [PermissionAdapter] 里加方法：
 * `PermissionAdapter` 的 5 个方法三档位都成立，而「独占」只有两档成立。
 * 加进主接口会迫使 [AccessibilityAdapter] 写空实现，是典型的接口污染。
 */
interface ExclusiveGrabber {

    /**
     * 独占是否生效。
     *
     * **硬约束**：false 时上层绝不能回注未拦截键 —— 系统本来就会收到这些键，
     * 再回注一次会造成每个键双触发，比不拦截更糟。
     */
    val exclusiveActive: Boolean

    /**
     * 独占 [devicePath] 并开始把该设备的事件经**已注册的 [PermissionAdapter.registerKeyListener] 回调**送给上层。
     *
     * 实现内部负责：`open` → `EVIOCGRAB` → 读循环 → 翻译成 `KeyEvent` → callback。
     * 调用方不必（也不能）再单独起 `getevent`。幂等：已独占时直接返回 [GrabResult.SUCCESS]。
     *
     * **不得在主线程调用**：root 档位可能要等 `app_process` 起 JVM（实测 0.6–8s）。
     */
    fun startExclusive(devicePath: String): GrabResult

    /** 解除独占并关闭 fd。幂等；[PermissionAdapter.release] 必须调用它（否则手柄全哑）。 */
    fun stopExclusive()
}

/**
 * 能在事件分发阶段直接消费按键的档位。仅 ACCESSIBILITY 实现。
 */
interface KeyConsumer {

    /**
     * @param decider 返回 true = 吃掉该键（系统不再处理）；传 null 恢复系统默认行为。
     */
    fun setKeyConsumeDecider(decider: ((KeyEvent) -> Boolean)?)
}

/**
 * 回注（PASS_THROUGH）按键事件的构造规则。
 *
 * ## 为什么统一重建，而不是原样透传
 *
 * 系统侧对 `deviceId` 与 `source` 都有要求，而 `KeyEvent` 的各条构造路径**不保证**这两者正确：
 *
 * - **`deviceId` 必须是 -1**（`KeyCharacterMap.VIRTUAL_KEYBOARD`，与 `input keyevent` 一致）。
 *   `deviceId = 0` 不是任何已注册的输入设备，`PhoneWindowManager` 处理系统键（Home 等）时
 *   会按 deviceId 过滤 → **注入成功（`injectInputEvent` 返回 true）但系统毫无反应**。
 *   T3 现场实测：grab 后回注 `KEYCODE_BUTTON_MODE` 不回桌面，换成 -1 立刻恢复。
 *   注意 2 参构造器 `KeyEvent(action, code)` 在 API 34 上实测已给出 -1，
 *   所以 0 只可能来自 10 参构造器显式传 0、或别的 ROM/调用路径的实现差异 ——
 *   结论不变：**不要依赖默认值，一律显式指定**。
 * - **`source` 必须是 `SOURCE_GAMEPAD`**（风险 R5：部分 App 只认带正确 source 的事件）。
 *   source 错误时同样会被静默忽略，所以校验必须覆盖它，不能只看 deviceId。
 *
 * 因此 [build] 是唯一的构造入口，[normalize] 只负责判断「是否需要重建」。
 */
internal object PassThroughEvent {

    /** `KeyCharacterMap.VIRTUAL_KEYBOARD`：系统认可的虚拟输入设备 id。 */
    const val VIRTUAL_KEYBOARD_DEVICE_ID = -1

    fun build(action: Int, keyCode: Int): KeyEvent {
        val now = SystemClock.uptimeMillis()
        return KeyEvent(
            now,
            now,
            action,
            keyCode,
            0, // repeat
            0, // metaState
            VIRTUAL_KEYBOARD_DEVICE_ID,
            0, // scanCode
            0, // flags
            InputDevice.SOURCE_GAMEPAD,
        )
    }

    /**
     * 是否需要重建。
     *
     * 抽成纯函数（只吃两个 Int）以便纯 JVM 单测覆盖 —— `KeyEvent` 在 JVM 单测里是桩实现，
     * getter 一律返回 0，无法直接断言 `normalize()` 的行为。
     */
    internal fun needsRebuild(deviceId: Int, source: Int): Boolean =
        deviceId != VIRTUAL_KEYBOARD_DEVICE_ID || source != InputDevice.SOURCE_GAMEPAD

    /**
     * 兜底修正跨越 AIDL 传过来的事件。
     *
     * Shizuku 路径收到的是 parceled `KeyEvent`，其 `deviceId`/`source` 由调用方决定；
     * 这里统一校验并重建，避免「同一份策略在两个档位表现不同」。
     */
    fun normalize(event: KeyEvent): KeyEvent =
        if (needsRebuild(event.deviceId, event.source)) {
            build(event.action, event.keyCode)
        } else {
            event
        }
}

/**
 * 「仍按住的回注键」台账 —— ungrab 前必须补发 UP，否则系统视角该键永远按下（卡键）。
 *
 * 卡键是 P0 缺陷（设计文档 Shared Knowledge 第 9 条），因此这段逻辑抽成共用类，
 * Root 与 Shizuku 两个档位**不允许各写一份**（那是最容易漂移的地方）。
 *
 * 只在独占期间记账：非独占时系统自己维护按键状态，补发 UP 反而会制造幽灵抬起。
 */
internal class HeldKeyTracker {

    private val held: MutableSet<Int> =
        Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())

    /** 记录一次已成功投递的回注按键。 */
    fun record(action: Int, keyCode: Int) {
        if (action == KeyEvent.ACTION_DOWN) {
            held.add(keyCode)
        } else {
            held.remove(keyCode)
        }
    }

    /**
     * 对每个仍按住的键调用一次 [injectUp]，随后清空台账。
     *
     * @return 补发的 UP 数量（用于日志留痕）
     */
    fun flushUps(injectUp: (keyCode: Int) -> Unit): Int {
        val snapshot = held.toList()
        held.clear()
        snapshot.forEach { keyCode -> runCatching { injectUp(keyCode) } }
        return snapshot.size
    }

    fun clear() {
        held.clear()
    }

    val size: Int get() = held.size
}
