package icu.wldwz.gamepadmapper.intercept

/**
 * PASS_THROUGH 回注的**自激抑制 + 速率兜底 + 卡键看门狗**。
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
 * ## 卡键看门狗（兜住闸 1 的副作用）
 *
 * 闸 1 只按 `(keyCode, isDown)` 分别抑制，所以会出现这种序列：
 * ```
 * 物理 DOWN(t=0)  → 注入 DOWN      ← heldKeys[96]=0
 * 物理 UP(t=70)   → 注入 UP        ← heldKeys 清空
 * 回声 DOWN(t=72) → 注入 DOWN      ← heldKeys[96]=72
 * 回声 UP(t=74)   → 被判回声抑制    ← **没有 UP 发出去，系统视角这个键永远按下**
 * ```
 * 这类「注入了 DOWN 但没注入 UP」的键由 [collectStuckKeys] 兜底补 UP。
 *
 * 判据是「超时」**且**「用户已经松手」两个条件同时成立：
 * - 只看超时会**误伤真机长按** —— 按住开镜/加速超过 [stuckTimeoutMs] 的键会被补一个假 UP，
 *   游戏里表现为「按住 2 秒自动松开」，比卡键更隐蔽、更难查；
 * - 所以额外要求 [onCapturedKey] 报过该键的物理抬起。没接这个信号时（纯单测场景）
 *   退化为纯超时语义。
 *
 * ## 约束
 *
 * 纯逻辑：只吃 `Int` / `Long`，不碰 Android API，可用纯 JUnit 覆盖全部分支。
 * **非线程安全**：只在 `MappingSession.keyDispatcher` 这一个线程上调用
 * （看门狗由 `gpm-inject-timer` 触发，但通过 `keyDispatcher.execute` 回到该线程执行）。
 */
class PassThroughGuard(
    private val echoWindowMs: Long = DEFAULT_ECHO_WINDOW_MS,
    private val perKeyPerSecond: Int = DEFAULT_PER_KEY_PER_SECOND,
    private val globalPerSecond: Int = DEFAULT_GLOBAL_PER_SECOND,
    private val stuckTimeoutMs: Long = DEFAULT_STUCK_TIMEOUT_MS,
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

    /** 看门狗补发 UP 的次数（UI 要显示，不许静默）。 */
    var stuckKeyRepairedCount: Int = 0
        private set

    /** `(keyCode, isDown)` → 上次放行时刻。keyCode 与 isDown 各占一位，互不影响。 */
    private val lastInjectAt = HashMap<Long, Long>()

    /** 每个键各自的 1 秒窗口计数。 */
    private val perKeyBuckets = HashMap<Int, Bucket>()

    /** 全局 1 秒窗口计数。 */
    private val globalBucket = Bucket()

    /** 已注入 DOWN、还没注入 UP 的键：keyCode → 注入 DOWN 的时刻。 */
    private val heldKeys = HashMap<Int, Long>()

    /** 物理上仍被按住的键（由捕获侧 [onCapturedKey] 维护）。 */
    private val physicallyHeld = HashSet<Int>()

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

    /**
     * 记录一次**真的发出去**的回注事件，维护「按下未抬起」台账。
     *
     * 只应在 [shouldInject] 返回 [Decision.Inject] 且注入成功后调用 ——
     * 被抑制/限流的事件不能进台账，否则会凭空造出卡键。
     */
    fun onInjected(keyCode: Int, isDown: Boolean, nowUptime: Long) {
        if (isDown) {
            // 重复 DOWN 只保留一条（值刷新为最近一次，仍算同一个「未配对」条目）
            heldKeys[keyCode] = nowUptime
        } else {
            heldKeys.remove(keyCode)
        }
    }

    /**
     * 记录捕获侧的物理按键状态（由 `MappingSession.onKeyEvent` 对**每一个**捕获事件调用）。
     *
     * 用途只有一个：让 [collectStuckKeys] 知道「用户是不是还按着」，从而不误伤长按。
     * 不调用它时（纯单测场景）看门狗退化为纯超时语义。
     */
    fun onCapturedKey(keyCode: Int, isDown: Boolean) {
        if (isDown) {
            physicallyHeld.add(keyCode)
        } else {
            physicallyHeld.remove(keyCode)
        }
    }

    /**
     * 由看门狗周期调用：收集「注入了 DOWN 但没注入 UP」且已超时的键。
     *
     * 返回的键已从台账移除并计入 [stuckKeyRepairedCount]，调用方负责补发 UP
     * （**不经过** [shouldInject]，否则可能被自己的抑制闸吞掉）。
     *
     * 物理上仍按住的键**不收集** —— 那是用户真的在长按，补 UP 会变成「按住自动松开」。
     */
    fun collectStuckKeys(nowUptime: Long): List<Int> {
        if (heldKeys.isEmpty()) return emptyList()
        val stuck = heldKeys.entries
            .filter { (keyCode, downAt) ->
                nowUptime - downAt >= stuckTimeoutMs && keyCode !in physicallyHeld
            }
            .map { it.key }
        if (stuck.isEmpty()) return emptyList()
        stuck.forEach { heldKeys.remove(it) }
        stuckKeyRepairedCount += stuck.size
        return stuck
    }

    /** 当前「按下未抬起」的键数，供诊断与单测断言。 */
    val heldKeyCount: Int get() = heldKeys.size

    /** 会话重新开始时清空台账与计数，避免上一轮的抑制窗口影响新一轮。 */
    fun reset() {
        lastInjectAt.clear()
        perKeyBuckets.clear()
        globalBucket.reset()
        heldKeys.clear()
        physicallyHeld.clear()
        suppressedEchoCount = 0
        rateLimitedCount = 0
        stuckKeyRepairedCount = 0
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

        /**
         * 卡键看门狗的判定超时。
         *
         * 2 秒的依据：正常「未配对」的回声链在几百毫秒内就结束了，2 秒足够宽松；
         * 而真人长按会持续更久 —— 但长按有物理按住状态兜底（见 [collectStuckKeys]），
         * 不会被误判，所以这里不需要为了长按把超时调大。
         */
        const val DEFAULT_STUCK_TIMEOUT_MS = 2_000L
    }
}
