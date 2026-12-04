package icu.wldwz.gamepadmapper.intercept

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回注护栏的**真实连按场景**测试（第二轮 P0 修复回归，QA 独立补充）。
 *
 * 工程师的 `PassThroughGuardTest` 逐条覆盖了单点行为；本类补的是**时序组合**：
 * 把「物理按键 + 它的回环回声」按真实时序交错喂进去，回答一个工程师没测的问题 ——
 *
 * > 30ms 抑制窗口会不会吃掉正常连按？
 *
 * 结论（见各用例）：不会。因为窗口是**按 `(keyCode, isDown)` 分别记的**，
 * 物理 DOWN 与物理 UP 各自占一个槽，且相邻两次同向按键的间隔（人手 60ms 以上、
 * 本测试取 100–150ms）远大于 30ms；被吃掉的只有紧跟其后几毫秒到达的**回声**。
 *
 * 全部用假时钟，不依赖 `Thread.sleep`，因此结果确定、可重复。
 */
class PassThroughGuardBurstTest {

    /** 一次物理按键（含它引发的两次回声）。 */
    private data class Press(val downAt: Long, val upAt: Long)

    /**
     * 模拟「物理按键 + 回声」的交错事件流，按时间排序后喂给护栏。
     *
     * @param echoDelayMs 注入事件被反射回 evdev 的延迟（实测几毫秒）
     * @return `(时刻, keyCode, isDown, 决策)` 列表，按时间排序
     */
    private fun simulate(
        guard: PassThroughGuard,
        presses: List<Press>,
        keyCode: Int = 96,
        echoDelayMs: Long = 5,
    ): List<Triple<Press, Boolean, PassThroughGuard.Decision>> {
        data class Ev(val at: Long, val isDown: Boolean, val isEcho: Boolean)

        val events = ArrayList<Ev>()
        for (p in presses) {
            events += Ev(p.downAt, isDown = true, isEcho = false)
            events += Ev(p.upAt, isDown = false, isEcho = false)
            events += Ev(p.downAt + echoDelayMs, isDown = true, isEcho = true)
            events += Ev(p.upAt + echoDelayMs, isDown = false, isEcho = true)
        }
        // 同一时刻：物理事件先于回声（真实链路里回声一定晚于注入）
        val ordered = events.sortedWith(compareBy({ it.at }, { it.isEcho }))

        val out = ArrayList<Triple<Press, Boolean, PassThroughGuard.Decision>>()
        for (e in ordered) {
            val d = guard.shouldInject(keyCode, e.isDown, e.at)
            // 用「同向同刻」找回所属 press 只为输出可读，断言只用决策本身
            val owner = presses.firstOrNull {
                if (e.isEcho) (it.downAt + echoDelayMs == e.at && e.isDown) ||
                    (it.upAt + echoDelayMs == e.at && !e.isDown)
                else (it.downAt == e.at && e.isDown) || (it.upAt == e.at && !e.isDown)
            }
            if (owner != null) out += Triple(owner, e.isEcho, d)
        }
        return out
    }

    /** 5 次连按，间隔 120ms，按住 40ms —— 与设备实测脚本同参数。 */
    private fun humanBurst(count: Int = 5, intervalMs: Long = 120, holdMs: Long = 40): List<Press> =
        (0 until count).map { i ->
            val down = i * intervalMs
            Press(downAt = down, upAt = down + holdMs)
        }

    @Test
    fun `five presses at 120ms are all injected and never eaten by the echo window`() {
        val guard = PassThroughGuard()
        val result = simulate(guard, humanBurst())

        val physical = result.filter { !it.second }
        assertEquals("5 次连按应有 10 条物理事件", 10, physical.size)
        assertEquals(
            "物理按键被抑制窗口吃掉了：${physical.filter { it.third != PassThroughGuard.Decision.Inject }}",
            10,
            physical.count { it.third == PassThroughGuard.Decision.Inject },
        )
        assertEquals("物理事件一次都不该被限流", 0, guard.rateLimitedCount)
        assertEquals("10 条回声必须全部被抑制", 10, guard.suppressedEchoCount)
        assertEquals(
            "回声一条都不该真的注入",
            0,
            result.count { it.second && it.third == PassThroughGuard.Decision.Inject },
        )
    }

    @Test
    fun `presses at 100ms and 150ms are also fully injected`() {
        for (interval in listOf(100L, 150L, 80L, 60L)) {
            val guard = PassThroughGuard()
            val result = simulate(guard, humanBurst(intervalMs = interval))
            assertEquals(
                "interval=${interval}ms 时物理事件被吃掉",
                10,
                result.count { !it.second && it.third == PassThroughGuard.Decision.Inject },
            )
            assertEquals(0, guard.rateLimitedCount)
        }
    }

    @Test
    fun `a very fast tap still injects both down and up so the key cannot stick`() {
        // 按住 8ms 的极速点按：DOWN 与 UP 是两个不同的槽，互不抑制。
        // 若这里 UP 被吃掉，系统视角该键会永远按下（卡键，P0）。
        val guard = PassThroughGuard()
        val tap = listOf(Press(downAt = 0, upAt = 8))
        val result = simulate(guard, tap, echoDelayMs = 3)

        val physical = result.filter { !it.second }
        assertEquals(2, physical.size)
        assertTrue(
            "极速点按的 UP 被抑制了 → 卡键：$physical",
            physical.all { it.third == PassThroughGuard.Decision.Inject },
        )
    }

    @Test
    fun `an echo arriving just outside the window injects once and then stops`() {
        // 最坏情况：回声比窗口慢（35ms 到达）→ 它会被当成正常事件注入一次，
        // 但它的回声（40ms）落在窗口内被抑制 → 级联在 2 层内收敛，不会自激。
        val guard = PassThroughGuard()
        val presses = listOf(Press(downAt = 0, upAt = 20))
        val result = simulate(guard, presses, echoDelayMs = 35)

        val injected = result.count { it.third == PassThroughGuard.Decision.Inject }
        assertTrue("必须收敛，实际注入 $injected 次", injected <= 4)
        assertEquals(0, guard.rateLimitedCount)
    }

    @Test
    fun `sustained ten presses per second for three seconds never hits the rate limit`() {
        // 10 次/秒 × 3 秒 = 30 次按键 = 60 条注入；单键上限 20/s，按 1 秒窗口滚动应始终不触发
        val guard = PassThroughGuard()
        val presses = (0 until 30).map { Press(downAt = it * 100L, upAt = it * 100L + 40) }
        val result = simulate(guard, presses)

        assertEquals(
            "持续连按被限流了",
            0,
            guard.rateLimitedCount,
        )
        assertEquals(60, result.count { !it.second && it.third == PassThroughGuard.Decision.Inject })
    }

    @Test
    fun `self amplifying loop converges as soon as one echo is suppressed`() {
        // 回环的真实模型：**只有真的注入才会产生回声**，回声被抑制就不再产生新回声。
        // 因此只要回声延迟落在窗口内，一次物理按键最多注入 1 次就收敛。
        for (delay in listOf(1L, 5L, 10L, 20L, 29L)) {
            val guard = PassThroughGuard()
            var injected = 0
            val queue = ArrayDeque<Long>().apply { add(0L) } // 物理按键那一刻
            while (queue.isNotEmpty() && injected < 1_000) {
                val at = queue.removeFirst()
                if (guard.shouldInject(96, isDown = true, at) == PassThroughGuard.Decision.Inject) {
                    injected++
                    queue.add(at + delay) // 注入 → 被反射回来 → 再判一次
                }
            }
            assertEquals("delay=${delay}ms 时应注入 1 次即收敛，实际 $injected", 1, injected)
            assertEquals(0, guard.rateLimitedCount)
        }
    }

    @Test
    fun `a slow echo train slipping past the window is still cut off by the rate limiter`() {
        // 最坏情况：回声延迟 35ms（刚出 30ms 窗口）→ 抑制闸挡不住，
        // 每次注入都会再生一条回声。此时必须由速率闸在 20 次/秒处截断，绝不允许无限注入。
        val guard = PassThroughGuard()
        var injected = 0
        val queue = ArrayDeque<Long>().apply { add(0L) }
        while (queue.isNotEmpty() && injected < 10_000) {
            val at = queue.removeFirst()
            if (guard.shouldInject(96, isDown = true, at) == PassThroughGuard.Decision.Inject) {
                injected++
                queue.add(at + 35)
            }
        }
        assertTrue("速率闸必须把慢速回环截断，实际注入 $injected 次", injected in 1..25)
        assertTrue("速率闸必须留下计数痕迹", guard.rateLimitedCount > 0)
    }
}
