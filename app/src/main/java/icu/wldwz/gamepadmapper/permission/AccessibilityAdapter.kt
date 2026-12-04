package icu.wldwz.gamepadmapper.permission

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent

/**
 * 无障碍兜底档位（需求书 2.1）。
 *
 * 用户既没激活 Shizuku 也没 su 时降级到此：触摸用 dispatchGesture，
 * 系统动作用 performGlobalAction。功能受限（无法注入任意 KeyEvent、坐标精度受手势 API 限制），
 * 但保证不崩溃，并给用户激活引导。
 */
class AccessibilityAdapter(
    private val service: AccessibilityService,
) : PermissionAdapter, KeyConsumer {

    private val tag = "AccessibilityAdapter"

    override val tier = PermissionTier.ACCESSIBILITY

    private val handler = Handler(Looper.getMainLooper())

    override fun isAvailable(): Boolean = true // 由 PermissionManager 保证 service 已连接

    override fun injectKeyEvent(event: KeyEvent): Boolean {
        // 无障碍无法注入任意 KeyEvent，只能等效为全局动作
        val globalAction = when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> AccessibilityService.GLOBAL_ACTION_BACK
            KeyEvent.KEYCODE_HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            KeyEvent.KEYCODE_MENU -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            else -> return false
        }
        return if (event.action == KeyEvent.ACTION_DOWN) {
            service.performGlobalAction(globalAction)
        } else {
            true // UP 无需重复触发
        }
    }

    override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean {
        // dispatchGesture 只能表达完整手势，因此按下/抬起各发一次极短点击
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, TAP_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return service.dispatchGesture(gesture, null, handler)
    }

    /** 滑动注入，供摇杆映射使用。 */
    fun injectSwipe(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(fromX, fromY)
            lineTo(toX, toY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return service.dispatchGesture(gesture, null, handler)
    }

    override fun execShell(cmd: String): String? = null // 无障碍档位没有 shell 能力

    override fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle {
        // 无障碍只能通过 onKeyEvent 被动接收，且无法拦截全部按键
        GamepadAccessibilityService.keyCallback = callback
        return KeyListenerHandle { GamepadAccessibilityService.keyCallback = null }
    }

    /**
     * 决定哪些键在分发阶段被「吃掉」。
     *
     * 修 B2：旧实现只要挂了捕获回调就无条件 `return true`，把所有键全吃掉，
     * 与需求「未被拦截的键保持系统原行为」直接冲突（启用无障碍后手柄全部失效）。
     * 现在消费与否由决策函数决定，传 null 恢复系统默认行为。
     */
    override fun setKeyConsumeDecider(decider: ((KeyEvent) -> Boolean)?) {
        GamepadAccessibilityService.consumeDecider = decider
    }

    override fun release() {
        GamepadAccessibilityService.keyCallback = null
        GamepadAccessibilityService.consumeDecider = null
    }

    companion object {
        private const val TAP_DURATION_MS = 1L
    }
}

/** 供 AccessibilityAdapter 挂载回调的宿主服务。 */
class GamepadAccessibilityService : AccessibilityService() {

    private val tag = "GpmA11yService"

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityServiceHolder.service = this
        Log.i(tag, "accessibility service connected")
    }

    override fun onDestroy() {
        AccessibilityServiceHolder.service = null
        keyCallback = null
        consumeDecider = null
        super.onDestroy()
    }

    /**
     * 按键分发入口。
     *
     * 修 B2：捕获（[keyCallback]）与消费（[consumeDecider]）是两件事 ——
     * 捕获照常进行，但**是否吃掉由决策函数说了算**；无决策函数时交还系统。
     * 注意：Home 键由 `PhoneWindowManager` 先处理，基本到不了这里，
     * 所以本档位拦不住 Home（能力边界，UI 需标注）。
     */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        val decider = consumeDecider
        val consume = decider != null && runCatching { decider(event) }.getOrDefault(false)
        // 无论是否消费，都先让捕获方看到这个键（映射仍要生效）
        runCatching { keyCallback?.invoke(event) }
        return consume || super.onKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {
        // 本服务只用于按键捕获与手势注入，不处理无障碍事件
    }

    override fun onInterrupt() {
        Log.i(tag, "accessibility service interrupted")
    }

    companion object {
        /** 全局唯一的回调槽：同一时刻只允许一个监听者。 */
        @Volatile
        var keyCallback: ((KeyEvent) -> Unit)? = null

        /** 按键消费决策：返回 true = 吃掉。null = 全部交还系统（默认）。 */
        @Volatile
        var consumeDecider: ((KeyEvent) -> Boolean)? = null
    }
}
