package icu.wldwz.gamepadmapper.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 延迟统计测试（门禁③判定依据）。
 */
class LatencyRecorderTest {

    @Test
    fun `empty recorder has zero stats`() {
        val r = LatencyRecorder()
        assertEquals(LatencyRecorder.Stats.EMPTY, r.injectStats())
        assertEquals(0, r.deliveryStats().count)
    }

    @Test
    fun `inject latency is capture to inject delta`() {
        val r = LatencyRecorder()
        r.recordInject(captureUptime = 1000, injectUptime = 1012)

        val s = r.injectStats()
        assertEquals(1, s.count)
        assertEquals(12, s.p50)
        assertEquals(12, s.max)
    }

    @Test
    fun `negative delta is clamped to zero`() {
        val r = LatencyRecorder()
        r.recordInject(captureUptime = 1000, injectUptime = 990) // 时钟回退的极端情况

        assertEquals(0, r.injectStats().p50)
    }

    @Test
    fun `delivery pairs with last capture and clears pending`() {
        val r = LatencyRecorder()
        r.recordInject(captureUptime = 500, injectUptime = 505)

        val first = r.recordDelivery(receivedUptime = 518)
        assertEquals(18L, first)

        // 已配对，第二次回填不应产生新样本
        assertNull(r.recordDelivery(receivedUptime = 900))
        assertEquals(1, r.deliveryStats().count)
    }

    @Test
    fun `delivery without prior inject returns null`() {
        val r = LatencyRecorder()
        assertNull(r.recordDelivery(receivedUptime = 100))
        assertEquals(0, r.deliveryStats().count)
    }

    @Test
    fun `percentiles are computed on sorted samples`() {
        val r = LatencyRecorder()
        // 样本 1..100，p50≈50、p95≈95、max=100
        for (i in 1..100) {
            r.recordInject(captureUptime = 0, injectUptime = i.toLong())
        }

        val s = r.injectStats()
        assertEquals(100, s.count)
        assertEquals(50, s.p50)
        assertEquals(95, s.p95)
        assertEquals(100, s.max)
    }

    @Test
    fun `capacity is bounded to avoid unbounded growth`() {
        val r = LatencyRecorder(capacity = 10)
        for (i in 1..50) {
            r.recordInject(captureUptime = 0, injectUptime = i.toLong())
        }

        // 只保留最近 10 个（41..50）
        assertEquals(10, r.injectStats().count)
        assertEquals(50, r.injectStats().max)
    }

    @Test
    fun `reset clears everything`() {
        val r = LatencyRecorder()
        r.recordInject(0, 10)
        r.recordDelivery(20)
        r.reset()

        assertEquals(0, r.injectStats().count)
        assertEquals(0, r.deliveryStats().count)
        assertNull(r.recordDelivery(30))
    }

    @Test
    fun `stats of empty list is EMPTY`() {
        assertEquals(LatencyRecorder.Stats.EMPTY, LatencyRecorder.Stats.of(emptyList()))
    }

    @Test
    fun `p95 index is clamped for small samples`() {
        val r = LatencyRecorder()
        r.recordInject(0, 7)
        r.recordInject(0, 9)

        val s = r.injectStats()
        assertEquals(2, s.count)
        assertEquals(9, s.max)
        assertTrue(s.p95 <= s.max)
    }
}
