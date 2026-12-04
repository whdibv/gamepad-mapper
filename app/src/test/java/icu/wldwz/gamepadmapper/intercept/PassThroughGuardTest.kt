package icu.wldwz.gamepadmapper.intercept

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回注自激抑制 / 速率兜底测试（D1 验收）。
 *
 * 背景：QA 在 MuMu 上实测「按一次 BTN_SOUTH → 41s 内 25,781 条回注」，CPU 打满。
 * 这个类就是那道闸，所以每个分支都必须钉住 —— 它一旦失效，故障形态是**打满 CPU**，
 * 而不是一个不起眼的错误。
 */
class PassThroughGuardTest {

    private val keyA = 96 // KEYCODE_BUTTON_A
    private val keyB = 97 // KEYCODE_BUTTON_B

    private fun guard(
        echoWindowMs: Long = 30L,
        perKeyPerSecond: Int = 20,
        globalPerSecond: Int = 100,
    ) = PassThroughGuard(echoWindowMs, perKeyPerSecond, globalPerSecond)

    // ------------------------------------------------------------ 闸 1：回环抑制

    @Test
    fun `second identical press inside the echo window is suppressed`() {
        val g = guard()
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, isDown = true, nowUptime = 1_000))
        assertEquals(
            PassThroughGuard.Decision.SuppressedEcho,
            g.shouldInject(keyA, isDown = true, nowUptime = 1_010),
        )
        assertEquals(1, g.suppressedEchoCount)
    }

    @Test
    fun `press outside the echo window is allowed again`() {
        val g = guard()
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, isDown = true, nowUptime = 1_000))
        // 恰好等于窗口长度即放行（边界：用 < 判断，不用 <=）
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, isDown = true, nowUptime = 1_030))
        assertEquals(0, g.suppressedEchoCount)
    }

    @Test
    fun `down and up of the same key do not suppress each other`() {
        val g = guard()
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, isDown = true, nowUptime = 1_000))
        // 同一毫秒的 UP 必须放行，否则一次按键只剩 DOWN，系统视角就是卡键
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, isDown = false, nowUptime = 1_000))
        assertEquals(0, g.suppressedEchoCount)
    }

    @Test
    fun `different keys do not suppress each other`() {
        val g = guard()
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, isDown = true, nowUptime = 1_000))
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyB, isDown = true, nowUptime = 1_000))
        assertEquals(0, g.suppressedEchoCount)
    }

    @Test
    fun `echo window of zero lets everything through`() {
        // 边界：窗口 0 表示关掉闸 1，此时完全依赖闸 2
        val g = guard(echoWindowMs = 0L, perKeyPerSecond = 1_000, globalPerSecond = 1_000)
        repeat(5) {
            assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, isDown = true, nowUptime = 1_000))
        }
        assertEquals(0, g.suppressedEchoCount)
    }

    // ------------------------------------------------------------ 闸 2：速率兜底

    @Test
    fun `per key rate limit kicks in`() {
        val g = guard(echoWindowMs = 0L, perKeyPerSecond = 5, globalPerSecond = 1_000)
        repeat(5) { i ->
            assertEquals(
                PassThroughGuard.Decision.Inject,
                g.shouldInject(keyA, isDown = true, nowUptime = 1_000L + i * 10),
            )
        }
        assertEquals(
            PassThroughGuard.Decision.RateLimited,
            g.shouldInject(keyA, isDown = true, nowUptime = 1_050),
        )
        assertEquals(1, g.rateLimitedCount)
    }

    @Test
    fun `per key rate limit window rolls over after one second`() {
        val g = guard(echoWindowMs = 0L, perKeyPerSecond = 2, globalPerSecond = 1_000)
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, true, 1_000))
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, true, 1_010))
        assertEquals(PassThroughGuard.Decision.RateLimited, g.shouldInject(keyA, true, 1_020))
        // 跨过 1 秒窗口后重新计数
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, true, 2_100))
    }

    @Test
    fun `global rate limit kicks in across different keys`() {
        val g = guard(echoWindowMs = 0L, perKeyPerSecond = 1_000, globalPerSecond = 3)
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, true, 1_000))
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyB, true, 1_001))
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(98, true, 1_002))
        assertEquals(PassThroughGuard.Decision.RateLimited, g.shouldInject(99, true, 1_003))
        assertEquals(1, g.rateLimitedCount)
    }

    // ------------------------------------------------------------ 计数 / 复位

    @Test
    fun `counters are exact across mixed decisions`() {
        val g = guard(echoWindowMs = 30L, perKeyPerSecond = 2, globalPerSecond = 1_000)
        // t=0 放行；t=10 窗口内 → 抑制；t=100 放行；t=110 窗口内 → 抑制
        g.shouldInject(keyA, true, 0)
        g.shouldInject(keyA, true, 10)
        g.shouldInject(keyA, true, 100)
        g.shouldInject(keyA, true, 110)
        // 再来两次不同时刻，触发单键限流（1 秒窗口内已放行 2 次）
        assertEquals(PassThroughGuard.Decision.RateLimited, g.shouldInject(keyA, true, 300))

        assertEquals(2, g.suppressedEchoCount)
        assertEquals(1, g.rateLimitedCount)
    }

    @Test
    fun `fresh guard has zero counters`() {
        val g = guard()
        assertEquals(0, g.suppressedEchoCount)
        assertEquals(0, g.rateLimitedCount)
    }

    @Test
    fun `reset clears counters and windows`() {
        val g = guard()
        g.shouldInject(keyA, true, 1_000)
        g.shouldInject(keyA, true, 1_001) // 抑制
        assertTrue(g.suppressedEchoCount > 0)

        g.reset()

        assertEquals(0, g.suppressedEchoCount)
        assertEquals(0, g.rateLimitedCount)
        // 窗口也被清空：同一时刻再按一次应放行
        assertEquals(PassThroughGuard.Decision.Inject, g.shouldInject(keyA, true, 1_001))
    }

    @Test
    fun `default thresholds are the documented values`() {
        assertEquals(30L, PassThroughGuard.DEFAULT_ECHO_WINDOW_MS)
        assertEquals(20, PassThroughGuard.DEFAULT_PER_KEY_PER_SECOND)
        assertEquals(100, PassThroughGuard.DEFAULT_GLOBAL_PER_SECOND)
    }
}
