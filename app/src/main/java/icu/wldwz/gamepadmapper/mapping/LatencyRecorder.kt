package icu.wldwz.gamepadmapper.mapping

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 延迟统计（需求书 P0-1 验收判据、门禁③）。
 *
 * 记录两段：
 * - **注入延迟**：按键事件被捕获 → 注入调用返回。衡量本 App 自身开销。
 * - **落地延迟**：事件被捕获 → 前台应用真正收到 MotionEvent。衡量端到端效果，
 *   由回显面板在 onTouchEvent 里回填，这是需求书要的「指令到落地的时间戳差」。
 *
 * 只用 uptimeMillis，不受系统时间调整影响。
 */
class LatencyRecorder(private val capacity: Int = 500) {

    private val injectSamples = CopyOnWriteArrayList<Long>()
    private val deliverySamples = CopyOnWriteArrayList<Long>()

    /** 待回填的捕获时间戳：注入发生后，等前台应用回执时配对。 */
    @Volatile
    private var pendingCaptureUptime: Long = -1

    fun recordInject(captureUptime: Long, injectUptime: Long) {
        val cost = (injectUptime - captureUptime).coerceAtLeast(0)
        push(injectSamples, cost)
        pendingCaptureUptime = captureUptime
    }

    /**
     * 前台应用收到事件时回填端到端延迟。
     * @param receivedUptime 收到 MotionEvent 的 uptimeMillis
     * @return 端到端延迟；没有待配对样本时返回 null
     */
    fun recordDelivery(receivedUptime: Long): Long? {
        val capture = pendingCaptureUptime
        if (capture < 0) return null
        val total = (receivedUptime - capture).coerceAtLeast(0)
        push(deliverySamples, total)
        pendingCaptureUptime = -1
        return total
    }

    fun injectStats(): Stats = Stats.of(injectSamples)
    fun deliveryStats(): Stats = Stats.of(deliverySamples)

    fun reset() {
        injectSamples.clear()
        deliverySamples.clear()
        pendingCaptureUptime = -1
    }

    private fun push(list: CopyOnWriteArrayList<Long>, v: Long) {
        list.add(v)
        // 环形容量，避免长跑内存无限增长
        while (list.size > capacity) list.removeAt(0)
    }

    data class Stats(
        val count: Int,
        val p50: Long,
        val p95: Long,
        val max: Long,
    ) {
        companion object {
            val EMPTY = Stats(0, 0, 0, 0)

            fun of(samples: List<Long>): Stats {
                if (samples.isEmpty()) return EMPTY
                val sorted = samples.sorted()
                return Stats(
                    count = sorted.size,
                    p50 = nearestRank(sorted, 0.50),
                    p95 = nearestRank(sorted, 0.95),
                    max = sorted.last(),
                )
            }

            /**
             * 标准最近秩法：rank = ceil(p * n)，取 sorted[rank - 1]。
             * 不用 `sorted[(n * p).toInt()]` —— 那个写法在 n=100、p=0.5 时会取到第 51 个样本。
             */
            private fun nearestRank(sorted: List<Long>, p: Double): Long {
                val rank = kotlin.math.ceil(p * sorted.size).toInt().coerceIn(1, sorted.size)
                return sorted[rank - 1]
            }
        }
    }
}
