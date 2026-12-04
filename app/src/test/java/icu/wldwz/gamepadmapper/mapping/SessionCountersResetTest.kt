package icu.wldwz.gamepadmapper.mapping

import icu.wldwz.gamepadmapper.intercept.InterceptState
import icu.wldwz.gamepadmapper.permission.PermissionTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D5：会话计数归零口径。
 *
 * 故障形态是「UI 上两个数字对不上」：`passedThroughCount` 跨会话累加（33 次），
 * 而 guard 的 `suppressedEchoCount` 每轮重置（10 次），看的人会误判成「抑制率很低」。
 * 所以所有计数一律按会话统计，`start()` 统一归零。
 */
class SessionCountersResetTest {

    private fun dirtyState() = MappingSession.SessionState(
        running = true,
        tier = PermissionTier.ROOT,
        profileName = "T3-B",
        bindingCount = 1,
        lastKeyCode = 96,
        lastKeyName = "BUTTON_A",
        lastCaptureUptime = 12_345L,
        eventCount = 33,
        lastInjected = true,
        interceptState = InterceptState.ACTIVE,
        interceptDevice = "Xiaomi Joystick (/dev/input/event5)",
        interceptReason = null,
        interceptKeyCount = 2,
        passedThroughCount = 33,
        swallowedCount = 7,
        suppressedEchoCount = 10,
        rateLimitedCount = 3,
        stuckKeyRepairedCount = 2,
    )

    @Test
    fun `resetCounters zeroes every counter`() {
        val r = dirtyState().resetCounters()

        assertEquals(0, r.eventCount)
        assertEquals(0, r.passedThroughCount)
        assertEquals(0, r.swallowedCount)
        assertEquals(0, r.suppressedEchoCount)
        assertEquals(0, r.rateLimitedCount)
        assertEquals(0, r.stuckKeyRepairedCount)
    }

    @Test
    fun `resetCounters clears the last key readout`() {
        val r = dirtyState().resetCounters()

        assertEquals(-1, r.lastKeyCode)
        assertEquals("", r.lastKeyName)
        assertNull(r.lastBinding)
        assertEquals(-1L, r.lastCaptureUptime)
        assertEquals(false, r.lastInjected)
    }

    @Test
    fun `resetCounters keeps session identity and intercept state`() {
        val r = dirtyState().resetCounters()

        assertTrue("running 不能被清零，否则 UI 会以为服务停了", r.running)
        assertEquals(PermissionTier.ROOT, r.tier)
        assertEquals("T3-B", r.profileName)
        assertEquals(1, r.bindingCount)
        assertEquals("独占状态属于链路状态，不是计数", InterceptState.ACTIVE, r.interceptState)
        assertEquals("Xiaomi Joystick (/dev/input/event5)", r.interceptDevice)
        assertEquals(2, r.interceptKeyCount)
    }
}
