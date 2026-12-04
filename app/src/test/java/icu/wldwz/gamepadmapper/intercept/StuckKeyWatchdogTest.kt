package icu.wldwz.gamepadmapper.intercept

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 卡键看门狗测试（D4）。
 *
 * 要兜住的场景（闸 1 的副作用）：
 * ```
 * 物理 DOWN(t=0)  → 注入 DOWN
 * 物理 UP(t=70)   → 注入 UP
 * 回声 DOWN(t=72) → 注入 DOWN   ← 系统视角这个键按下了
 * 回声 UP(t=74)   → 被判回声抑制 ← 没有 UP 发出去 → 卡键
 * ```
 * 看门狗只负责「兜底补 UP」，不负责提高抑制精度 —— 提高精度就得放大窗口，
 * 那会吃掉正常连按（见 [PassThroughGuard] 注释）。
 */
class StuckKeyWatchdogTest {

    private val keyA = 96 // KEYCODE_BUTTON_A
    private val keyB = 97 // KEYCODE_BUTTON_B

    private fun guard(stuckTimeoutMs: Long = 2_000L) =
        PassThroughGuard(stuckTimeoutMs = stuckTimeoutMs)

    @Test
    fun `down that never gets an up is collected after the timeout`() {
        val g = guard()
        g.onInjected(keyA, isDown = true, nowUptime = 1_000)

        assertTrue("未超时不该收集", g.collectStuckKeys(2_999).isEmpty())
        assertEquals("超时后应收集", listOf(keyA), g.collectStuckKeys(3_000))
        assertEquals(1, g.stuckKeyRepairedCount)
    }

    @Test
    fun `paired down and up never enters the ledger`() {
        val g = guard()
        g.onInjected(keyA, isDown = true, nowUptime = 1_000)
        g.onInjected(keyA, isDown = false, nowUptime = 1_070)

        assertEquals(0, g.heldKeyCount)
        assertTrue(g.collectStuckKeys(10_000).isEmpty())
        assertEquals(0, g.stuckKeyRepairedCount)
    }

    @Test
    fun `boundary equal to the timeout is collected`() {
        // 用 >= 判断：恰好等于 stuckTimeoutMs 就要修，否则会漏掉最典型的那一帧
        val g = guard(stuckTimeoutMs = 2_000)
        g.onInjected(keyA, isDown = true, nowUptime = 1_000)
        assertEquals(listOf(keyA), g.collectStuckKeys(3_000))
    }

    @Test
    fun `repeated down keeps a single ledger entry`() {
        val g = guard()
        g.onInjected(keyA, isDown = true, nowUptime = 1_000)
        g.onInjected(keyA, isDown = true, nowUptime = 1_500)

        assertEquals("同一个键只能有一条台账", 1, g.heldKeyCount)
        // 时间戳刷新为最近一次，所以 2_000 时（距 1_500 才 500ms）不该收集
        assertTrue(g.collectStuckKeys(2_000).isEmpty())
        assertEquals(listOf(keyA), g.collectStuckKeys(3_500))
        assertEquals("只算一次，不能因为重复 DOWN 记两次", 1, g.stuckKeyRepairedCount)
    }

    @Test
    fun `collected key is removed and counted once`() {
        val g = guard()
        g.onInjected(keyA, isDown = true, nowUptime = 1_000)

        assertEquals(listOf(keyA), g.collectStuckKeys(3_000))
        assertEquals("补发后必须移出台账", 0, g.heldKeyCount)
        assertEquals(1, g.stuckKeyRepairedCount)

        assertTrue("第二次不能再收集同一个键", g.collectStuckKeys(4_000).isEmpty())
        assertEquals("计数不能重复递增", 1, g.stuckKeyRepairedCount)
    }

    @Test
    fun `multiple keys are repaired independently`() {
        val g = guard()
        g.onInjected(keyA, isDown = true, nowUptime = 1_000)
        g.onInjected(keyB, isDown = true, nowUptime = 2_000)

        assertEquals("只有 A 超时", listOf(keyA), g.collectStuckKeys(3_000))
        assertEquals("B 还没到时间", 1, g.heldKeyCount)
        assertEquals(listOf(keyB), g.collectStuckKeys(4_000))
        assertEquals(2, g.stuckKeyRepairedCount)
    }

    @Test
    fun `physically held key is not collected even after the timeout`() {
        // 真机长按：用户一直按着，补 UP 会变成「按住 2 秒自动松开」，比卡键更隐蔽
        val g = guard()
        g.onCapturedKey(keyA, isDown = true)
        g.onInjected(keyA, isDown = true, nowUptime = 1_000)

        assertTrue("物理仍按住 → 不许修", g.collectStuckKeys(60_000).isEmpty())
        assertEquals(0, g.stuckKeyRepairedCount)

        // 用户松手（物理 UP 被捕获）之后才允许补
        g.onCapturedKey(keyA, isDown = false)
        assertEquals(listOf(keyA), g.collectStuckKeys(60_000))
    }

    @Test
    fun `captured up alone does not create a repair without an orphan down`() {
        val g = guard()
        g.onCapturedKey(keyA, isDown = true)
        g.onCapturedKey(keyA, isDown = false)
        assertTrue(g.collectStuckKeys(60_000).isEmpty())
        assertEquals(0, g.heldKeyCount)
    }

    @Test
    fun `reset clears the ledger and the repair count`() {
        val g = guard()
        g.onInjected(keyA, isDown = true, nowUptime = 1_000)
        g.collectStuckKeys(3_000)
        assertEquals(1, g.stuckKeyRepairedCount)

        g.onInjected(keyB, isDown = true, nowUptime = 4_000)
        g.onCapturedKey(keyB, isDown = true)
        g.reset()

        assertEquals(0, g.heldKeyCount)
        assertEquals(0, g.stuckKeyRepairedCount)
        // 物理按住集合也被清空，不会把新会话的按键误判成长按
        g.onInjected(keyB, isDown = true, nowUptime = 5_000)
        assertEquals(listOf(keyB), g.collectStuckKeys(7_000))
    }

    @Test
    fun `default stuck timeout is two seconds`() {
        assertEquals(2_000L, PassThroughGuard.DEFAULT_STUCK_TIMEOUT_MS)
    }
}
