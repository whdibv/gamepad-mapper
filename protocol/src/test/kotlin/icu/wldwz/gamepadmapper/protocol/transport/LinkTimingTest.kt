package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 退避与心跳判定的纯函数测试。
 *
 * 这里不需要真实时间：规则本身与线程无关，用数字直接钉住"上限 3 秒"这条验收判据。
 */
class LinkTimingTest {

    @Test
    fun `退避序列是 300 600 1200 2400 3000 3000`() {
        val delays = (1..6).map {
            Backoff.delayFor(it, Protocol.RECONNECT_BASE_DELAY_MS, Protocol.RECONNECT_MAX_DELAY_MS)
        }
        assertEquals(listOf(300L, 600L, 1200L, 2400L, 3000L, 3000L), delays)
    }

    @Test
    fun `退避永远不超过上限`() {
        for (attempt in 1..100) {
            val delay = Backoff.delayFor(attempt, 300, 3000)
            assertTrue("第 $attempt 次退避 $delay 超过 3000ms 上限", delay <= 3000)
        }
    }

    @Test
    fun `首次重连延迟远小于 3 秒判据`() {
        // 需求书：断开后 3 秒内要重连成功。首次退避必须留出余量给建连与握手
        assertTrue(Backoff.delayFor(1, 300, 3000) <= 1000)
    }

    @Test
    fun `退避在极端参数下不溢出`() {
        assertEquals(0L, Backoff.delayFor(0, 300, 3000))
        assertEquals(3000L, Backoff.delayFor(Int.MAX_VALUE, 300, 3000))
        assertEquals(0L, Backoff.delayFor(5, 300, 0))
    }

    @Test
    fun `心跳按间隔发送`() {
        val interval = 1000L
        // lastSent=0 是"从未发过"的哨兵：立刻发，不等一个完整周期
        assertTrue("从没发过就要立刻发", HeartbeatPolicy.shouldSendHeartbeat(0, 0, interval))
        assertTrue(HeartbeatPolicy.shouldSendHeartbeat(999, 0, interval))
        // 发过之后严格按间隔
        assertFalse(HeartbeatPolicy.shouldSendHeartbeat(1999, 1000, interval))
        assertTrue(HeartbeatPolicy.shouldSendHeartbeat(2000, 1000, interval))
    }

    @Test
    fun `连续 3 个周期收不到任何消息才判超时`() {
        val interval = 1000L
        val miss = 3

        assertFalse("2 个周期没消息还不能判死", HeartbeatPolicy.isTimedOut(2000, 0, interval, miss))
        assertFalse(HeartbeatPolicy.isTimedOut(3000, 0, interval, miss))
        assertTrue("超过 3 个周期必须判超时", HeartbeatPolicy.isTimedOut(3001, 0, interval, miss))
    }

    @Test
    fun `收到任意消息都会把超时计时推后`() {
        val interval = 1000L
        // 第 2500ms 收到过一条按键，那么 4000ms 时不该判超时
        assertFalse(HeartbeatPolicy.isTimedOut(4000, 2500, interval, 3))
        assertTrue(HeartbeatPolicy.isTimedOut(5600, 2500, interval, 3))
    }

    @Test
    fun `非法参数不判超时`() {
        assertFalse(HeartbeatPolicy.isTimedOut(999999, 0, 0, 3))
        assertFalse(HeartbeatPolicy.isTimedOut(999999, 0, 1000, 0))
        assertFalse(HeartbeatPolicy.shouldSendHeartbeat(999999, 0, 0))
    }

    @Test
    fun `状态文案必须带原因且不撒谎`() {
        assertTrue(ConnectionState.FAILED("端口被占用").description.contains("端口被占用"))
        assertTrue(ConnectionState.RECONNECTING(2, "心跳超时", 600).description.contains("心跳超时"))
        assertTrue(ConnectionState.RECONNECTING(2, "心跳超时", 600).description.contains("第 2 次"))
        assertEquals("已连接", ConnectionState.CONNECTED.description)

        assertFalse("FAILED 不能被当成活跃连接", ConnectionState.FAILED("x").isActive)
        assertFalse(ConnectionState.CLOSED.isActive)
        assertFalse(ConnectionState.IDLE.isActive)
        assertTrue(ConnectionState.CONNECTED.isActive)
        assertTrue(ConnectionState.RECONNECTING(1, "x", 100).isActive)
    }
}
