package icu.wldwz.gamepadmapper.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/**
 * 防烧屏偏移纯函数测试（T5 规格三.3）。
 *
 * 四条规格约束逐一钉死：确定性、周期性、位移不超半径、长时间不越界。
 */
class BurnInOffsetTest {

    /** 半径 8px（对应 8dp 建议值的像素近似），测试主用例。 */
    private val radius = 8

    @Test
    fun `same arguments give identical offsets`() {
        repeat(1000) { i ->
            val t = i * 997L
            assertEquals(burnInOffset(t, radius), burnInOffset(t, radius))
        }
    }

    @Test
    fun `offset is periodic with the declared period`() {
        val t = 12_345L
        assertEquals(BURN_IN_PERIOD_MS, 60_000L)
        assertEquals(burnInOffset(t, radius), burnInOffset(t + BURN_IN_PERIOD_MS, radius))
        assertEquals(burnInOffset(t, radius), burnInOffset(t + 5 * BURN_IN_PERIOD_MS, radius))
        assertEquals(burnInOffset(t, radius), burnInOffset(t + 1_000 * BURN_IN_PERIOD_MS, radius))
    }

    @Test
    fun `displacement never exceeds the radius`() {
        // 一个整周期内高频采样：截断保证 dx²+dy² ≤ r²，逐点验证
        var t = 0L
        while (t < BURN_IN_PERIOD_MS) {
            val (dx, dy) = burnInOffset(t, radius)
            assertTrue("t=$t 出现越界位移 ($dx,$dy)", dx * dx + dy * dy <= radius * radius)
            assertTrue("t=$t 的 dx 超出半径", dx in -radius..radius)
            assertTrue("t=$t 的 dy 超出半径", dy in -radius..radius)
            t += 137
        }
    }

    @Test
    fun `extremely large elapsed values stay bounded and finite`() {
        listOf(
            3_000_000_000_000L,       // ≈95 年
            Long.MAX_VALUE / 2,
            Long.MAX_VALUE,
            -BURN_IN_PERIOD_MS,        // 负值（理论不出现）也不许崩
        ).forEach { t ->
            val (dx, dy) = burnInOffset(t, radius)
            assertTrue(dx * dx + dy * dy <= radius * radius)
        }
    }

    @Test
    fun `non-positive radius collapses to zero offset`() {
        assertEquals(0 to 0, burnInOffset(1_000L, 0))
        assertEquals(0 to 0, burnInOffset(1_000L, -5))
    }

    @Test
    fun `offset actually moves over time`() {
        // 防烧屏的意义在于「动」：一个周期内采样必须出现不同的偏移，
        // 且整体轨迹覆盖范围应接近半径（首点在圆上，相隔半周期的点在对面）。
        val samples = (0 until 60).map { burnInOffset(it * 1_000L, radius) }
        assertTrue("60 个采样点全是同一个位置，防烧屏失效", samples.toSet().size > 30)

        val start = burnInOffset(0L, radius)
        val half = burnInOffset(BURN_IN_PERIOD_MS / 2, radius)
        val spread = sqrt(
            ((start.first - half.first).toDouble() * (start.first - half.first)) +
                ((start.second - half.second).toDouble() * (start.second - half.second)),
        )
        assertTrue("半周期位移 $spread 应接近直径 ${2 * radius}", spread > radius)
    }

    @Test
    fun `zero elapsed sits at the base point of the circle`() {
        // t=0 时角度 0 → (r, 0)（截断后），圆轨迹从基准点正右侧出发
        val (dx, dy) = burnInOffset(0L, radius)
        assertEquals(radius, dx)
        assertEquals(0, dy)
    }
}
