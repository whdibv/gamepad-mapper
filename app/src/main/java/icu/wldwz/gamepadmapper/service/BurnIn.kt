package icu.wldwz.gamepadmapper.service

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 防烧屏游走周期：60s 走完一圈（规格三.3 建议）。1s 刷新一次 → 每步 6°，肉眼近似连续。
 */
const val BURN_IN_PERIOD_MS = 60_000L

/**
 * 防烧屏偏移（T5，规格三.3，**纯函数**）。
 *
 * 角标以基准点为圆心、[radiusPx] 为半径，沿圆轨迹缓慢游走：
 * 像素级固定不动的 UI 长期显示会在 OLED 上烧出残影；让位置每分钟绕一圈，
 * 磨损被摊到一整个圆环上，肉眼几乎不可察觉（半径仅约 8dp）。
 *
 * 设计约束（也是单测断言）：
 * - **确定性**：同一 `(elapsedMs, radiusPx)` 永远得到同一偏移，不依赖真实时钟；
 * - **周期性**：`offset(t) == offset(t + BURN_IN_PERIOD_MS)`；
 * - **有界性**：位移严格不超过 [radiusPx]（分量截断保证 `dx² + dy² ≤ r²`）；
 * - **不越界**：任意大的 `elapsedMs` 都不溢出、不产生 NaN（先取模再进三角函数）。
 *
 * @param elapsedMs 相对锚点（服务启动时刻）的毫秒数，由服务的定时器周期性喂入
 * @param radiusPx 游走半径（像素）；非正数直接返回 (0, 0)
 * @return 基准点的 `(dx, dy)` 偏移，单位像素
 */
fun burnInOffset(elapsedMs: Long, radiusPx: Int): Pair<Int, Int> {
    if (radiusPx <= 0) return 0 to 0
    // floorMod：任意 Long（含负数与 Long.MAX_VALUE 附近的极端值）都安全地落入 [0, period)，
    // 再转 double 进三角函数 —— 避免超大数值直接参与乘法损失精度。
    val phase = Math.floorMod(elapsedMs, BURN_IN_PERIOD_MS)
    val angle = 2.0 * PI * phase / BURN_IN_PERIOD_MS
    // toInt() 向零截断：|dx| ≤ |r·cosθ|、|dy| ≤ |r·sinθ|，因此位移严格 ≤ r。
    val dx = (radiusPx * cos(angle)).toInt()
    val dy = (radiusPx * sin(angle)).toInt()
    return dx to dy
}
