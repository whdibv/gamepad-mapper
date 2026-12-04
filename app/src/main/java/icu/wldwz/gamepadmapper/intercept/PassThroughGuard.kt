package icu.wldwz.gamepadmapper.intercept

/**
 * PASS_THROUGH 回注的**自激抑制 + 速率兜底**。
 *
 * ## 为什么必须有这一层
 *
 * 回注出去的事件在某些环境里会**被反射回我们独占的 evdev**，形成闭环：
 * ```
 * evdev 读到 304 → route=PASS_THROUGH → injectInputEvent(KEYCODE_BUTTON_A)
 *      → 输入虚拟化层把它写回 /dev/input/event5 → helper 又读到 → 再回注 → …
 * ```
 * QA 实测（MuMu）：按一次 `BTN_SOUTH` 后 41s 内产生 **25,781 条**回注，CPU 打满，
 * 只能 `force-stop` 才能停。真机上 `injectInputEvent` 走 binder 不走 evdev，理论上不会自激，
 * 但「代码零防护」是客观缺口：别的 ROM / 输入法 / root 工具同样可能把注入事件反射回设备。
 *
 * ## 两道闸（顺序固定）
 *
 * 1. **回环抑制**：同一 `(keyCode, isDown)` 在 [echoWindowMs] 内已经注入过一次 → 丢弃。
 *    窗口取 30ms：人类按键的重复间隔远大于它，而回环延迟只有几毫秒，
 *    所以既能挡住自激，又不会吃掉正常连按。**不要为了压回环把窗口调大**，
 *    那会开始吃掉真实的快速连按（宁可让速率兜底接手）。
 * 2. **速率兜底**：单键 1s 内超 [perKeyPerSecond]、或全局超 [globalPerSecond] → 丢弃。
 *    这是防止任何未预料回环把 CPU 打满的最后一道闸。
 *
 * ## 约束
 *
 * 纯逻辑：只吃 `Int` / `Long`，不碰 Android API，可用纯 JUnit 覆盖全部分支。
 * **非线程安全**：只在 `MappingSession.keyDispatcher` 这一个线程上调用。
 */
class PassThroughGuard(
    private val echoWindowMs: Long = DEFAULT_ECHO_WINDOW_MS,
    private val perKeyPerSecond: Int = DEFAULT_PER_KEY_PER_SECOND,
    private val globalPerSecond: Int = DEFAULT_GLOBAL_PER_SECOND,
) {

    sealed interface Decision {
        /** 正常放行。 */
        object Inject : Decision

        /** 判定为回环回声，丢弃。 */
        object SuppressedEcho : Decision

        /** 触发速率上限，丢弃。 */
        object RateLimited : Decision
    }

    /** 已抑制的回环次数（UI 要显示，不许静默）。 */
    var suppressedEchoCount: Int = 0
        private set

    /** 已限流丢弃的次数（UI 要显示）。 */
    var rateLimitedCount: Int = 0
        private set

    /** `(keyCode, isDown)` → 上次放行时刻。keyCode 与 isDown 各占一位，互不影响。 */
    private val lastInjectAt = HashMap<Long, Long>()

    /** 每个键各自的 1 秒窗口计数。 */
    private val perKeyBuckets = HashMap<Int, Bucket>()

    /** 全局 1 秒窗口计数。 */
    private val globalBucket = Bucket()

    /**
     * 判定这次回注要不要真的发出去。
     *
     * @param keyCode Android keyCode
     * @param isDown true = ACTION_DOWN
     * @param nowUptime `SystemClock.uptimeMillis()`
     */
    fun shouldInject(keyCode: Int, isDown: Boolean, nowUptime: Long): Decision {
        val slot = slotOf(keyCode, isDown)

        // 闸 1：回环抑制
        val last = lastInjectAt[slot]
        if (last != null && nowUptime - last < echoWindowMs) {
            suppressedEchoCount++
            return Decision.SuppressedEcho
        }

        // 闸 2：速率兜底。两个计数都要走一遍，否则全局计数会因短路而漏计。
        val perKeyCount = perKeyBuckets.getOrPut(keyCode) { Bucket() }.incrementAndGet(nowUptime)
        val globalCount = globalBucket.incrementAndGet(nowUptime)
        if (perKeyCount > perKeyPerSecond || globalCount > globalPerSecond) {
            rateLimitedCount++
            return Decision.RateLimited
        }

        lastInjectAt[slot] = nowUptime
        return Decision.Inject
    }

    /** 会话重新开始时清空台账与计数，避免上一轮的抑制窗口影响新一轮。 */
    fun reset() {
        lastInjectAt.clear()
        perKeyBuckets.clear()
        globalBucket.reset()
        suppressedEchoCount = 0
        rateLimitedCount = 0
    }

    private fun slotOf(keyCode: Int, isDown: Boolean): Long =
        (keyCode.toLong() shl 1) or (if (isDown) 0L else 1L)

    /** 固定 1 秒窗口的计数器。 */
    private class Bucket {
        private var windowStart = -1L
        private var count = 0

        fun incrementAndGet(now: Long): Int {
            if (windowStart < 0 || now - windowStart >= WINDOW_MS) {
                windowStart = now
                count = 0
            }
            count++
            return count
        }

        fun reset() {
            windowStart = -1L
            count = 0
        }

        companion object {
            private const val WINDOW_MS = 1_000L
        }
    }

    companion object {
        /**
         * 回环抑制窗口。
         *
         * 30ms 的依据：实测回环延迟只有几毫秒；而人手最快连按也在 60–80ms 以上，
         * 所以 30ms 既能挡住自激又不会误伤连按。
         */
        const val DEFAULT_ECHO_WINDOW_MS = 30L

        /** 单键 1 秒上限：正常手柄单键连按不超过 15 次/秒。 */
        const val DEFAULT_PER_KEY_PER_SECOND = 20

        /** 全局 1 秒上限：覆盖「多键同时抖动」的场景，仍远高于真人操作。 */
        const val DEFAULT_GLOBAL_PER_SECOND = 100
    }
}
