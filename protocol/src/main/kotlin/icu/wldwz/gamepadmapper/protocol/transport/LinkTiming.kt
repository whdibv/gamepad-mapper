package icu.wldwz.gamepadmapper.protocol.transport

/**
 * 可注入的时钟。
 *
 * 心跳超时、握手超时都走它 —— 单测里换成"能手动推进的假时钟"，
 * 就不用真等 3 秒，也不会因为 CI 机器慢而偶发失败。
 */
fun interface Clock {
    fun nowMs(): Long

    companion object {
        /** 生产用：墙钟毫秒。只做**差值**运算，不依赖绝对时间。 */
        val SYSTEM: Clock = Clock { System.currentTimeMillis() }
    }
}

/**
 * 可注入的等待器。
 *
 * 重连退避必须能在单测里被"立刻返回"，否则一条重连用例就要跑好几秒。
 * 生产实现是 [Thread.sleep]（可被中断），所以 `stop()` 能立刻唤醒退避中的线程。
 */
fun interface Sleeper {
    fun sleep(millis: Long)

    companion object {
        val REAL: Sleeper = Sleeper { millis -> if (millis > 0) Thread.sleep(millis) }
    }
}

/**
 * 指数退避。纯函数，便于把"上限 3 秒"这条验收判据钉成断言。
 */
object Backoff {

    /**
     * 第 [attempt] 次重连前应等待多久（`attempt` 从 1 开始）。
     *
     * 序列（base=300 / max=3000）：300、600、1200、2400、3000、3000…
     */
    fun delayFor(attempt: Int, baseMs: Long, maxMs: Long): Long {
        if (attempt <= 0) return 0L
        if (maxMs <= 0) return 0L
        var delay = baseMs.coerceIn(1L, maxMs)
        var step = 1
        while (step < attempt) {
            if (delay >= maxMs) return maxMs
            delay = if (delay > maxMs / 2) maxMs else delay * 2
            step++
        }
        return delay.coerceAtMost(maxMs)
    }
}

/**
 * 心跳判定。同样是纯函数：**什么时候该发**、**什么时候算超时**与线程无关，
 * 这样"3 个周期收不到消息就断"这条规则可以被逐毫秒地断言。
 */
object HeartbeatPolicy {

    /** 该发心跳了吗（`lastSentMs <= 0` 表示还没发过，立刻发）。 */
    fun shouldSendHeartbeat(nowMs: Long, lastSentMs: Long, intervalMs: Long): Boolean {
        if (intervalMs <= 0) return false
        if (lastSentMs <= 0) return true
        return nowMs - lastSentMs >= intervalMs
    }

    /**
     * 算不算超时。
     *
     * 判据是"连续 [missCount] 个周期**一个字节都没收到**"，而不是"没收到心跳"——
     * 对端正在狂发按键时本来就不该发心跳，那种情况绝不能误判成断线。
     */
    fun isTimedOut(
        nowMs: Long,
        lastReceivedMs: Long,
        intervalMs: Long,
        missCount: Int,
    ): Boolean {
        if (intervalMs <= 0 || missCount <= 0) return false
        return nowMs - lastReceivedMs > intervalMs * missCount
    }
}
