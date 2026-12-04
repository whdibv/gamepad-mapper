package icu.wldwz.gamepadmapper.mapping

import android.util.Log
import icu.wldwz.gamepadmapper.permission.PermissionAdapter
import icu.wldwz.gamepadmapper.protocol.ActionType
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 注入调度器抽象。
 *
 * 单独抽出来是为了让 [InjectionExecutor] 的时间行为在单测里可控 ——
 * 测试用直接执行的实现，线上用 [ScheduledExecutorService]。
 */
interface Scheduler {
    fun schedule(delayMs: Long, action: () -> Unit): Cancellable

    fun interface Cancellable {
        fun cancel()
    }

    companion object {
        fun immediate(): Scheduler = object : Scheduler {
            override fun schedule(delayMs: Long, action: () -> Unit): Cancellable {
                action()
                return Cancellable { }
            }
        }
    }
}

/** 基于单线程定时器的线上实现。 */
class TimerScheduler(
    private val executor: ScheduledExecutorService,
) : Scheduler {
    override fun schedule(delayMs: Long, action: () -> Unit): Scheduler.Cancellable {
        val future: ScheduledFuture<*> = executor.schedule(action, delayMs, TimeUnit.MILLISECONDS)
        return Scheduler.Cancellable { future.cancel(false) }
    }
}

/**
 * 注入执行器 —— T2 的「映射 → 注入」核心链路（需求书 P0-1）。
 *
 * 职责：把一条 [KeyBinding] 翻译成一串 MotionEvent 并按时间轴投递。
 * 按键捕获（getevent）与事件投递（PermissionAdapter）都不在这里，只做编排。
 *
 * 线程模型：全部方法在捕获线程调用；延迟动作交给 [scheduler]，
 * 不阻塞捕获线程（否则连续按键会串行排队）。
 */
class InjectionExecutor(
    private val injectorProvider: () -> PermissionAdapter?,
    private val metrics: LatencyRecorder,
    private val screenSizeProvider: () -> Pair<Int, Int>,
    private val scheduler: Scheduler,
) {

    private val tag = "InjectionExecutor"

    /** 正在按住的键：keyCode → 待释放的取消句柄。 */
    private val held = HashMap<Int, Scheduler.Cancellable>()

    /** 最近一次解析出的绑定，供回显面板展示。 */
    @Volatile
    var lastBinding: KeyBinding? = null
        private set

    /**
     * 按键按下。captureUptime 是 getevent 解析出该事件的时间戳（uptimeMillis），
     * 用来算捕获→注入的耗时。
     */
    fun onKeyDown(profile: MappingProfile?, keyCode: Int, captureUptime: Long) {
        val binding = profile?.find(keyCode) ?: return
        lastBinding = binding

        val adapter = injectorProvider()
        if (adapter == null) {
            Log.w(tag, "无可用注入通道，丢弃 keyCode=$keyCode")
            return
        }

        release(keyCode) // 重复 DOWN（手柄抖动）时先收尾上一次

        val (w, h) = screenSizeProvider()
        val px = binding.x * w
        val py = binding.y * h

        when (binding.action) {
            ActionType.TAP -> {
                adapter.injectMotionEvent(android.view.MotionEvent.ACTION_DOWN, px, py)
                metrics.recordInject(captureUptime, now())
                val endX = px
                val endY = py
                val handle = scheduler.schedule(binding.holdMs) {
                    adapter.injectMotionEvent(android.view.MotionEvent.ACTION_UP, endX, endY)
                }
                held[keyCode] = handle
            }

            ActionType.HOLD -> {
                adapter.injectMotionEvent(android.view.MotionEvent.ACTION_DOWN, px, py)
                metrics.recordInject(captureUptime, now())
                held[keyCode] = Scheduler.Cancellable { } // 由 onKeyUp 释放
            }

            ActionType.SWIPE -> {
                val endX = binding.x2 * w
                val endY = binding.y2 * h
                adapter.injectMotionEvent(android.view.MotionEvent.ACTION_DOWN, px, py)
                metrics.recordInject(captureUptime, now())

                val steps = SWIPE_STEPS
                val stepMs = binding.durationMs / steps
                var pending: Scheduler.Cancellable? = null
                for (i in 1..steps) {
                    val t = i.toFloat() / steps
                    val mx = px + (endX - px) * t
                    val my = py + (endY - py) * t
                    val isLast = i == steps
                    pending = scheduler.schedule(stepMs * i) {
                        if (isLast) {
                            adapter.injectMotionEvent(android.view.MotionEvent.ACTION_UP, mx, my)
                        } else {
                            adapter.injectMotionEvent(android.view.MotionEvent.ACTION_MOVE, mx, my)
                        }
                    }
                }
                held[keyCode] = Scheduler.Cancellable { pending?.cancel() }
            }
        }
    }

    /** 按键抬起。TAP/SWIPE 不需要额外动作（已定时收尾），HOLD 在这里释放。 */
    fun onKeyUp(keyCode: Int) {
        val binding = lastBinding?.takeIf { it.keyCode == keyCode } ?: return
        if (binding.action != ActionType.HOLD) return

        val handle = held.remove(keyCode) ?: return
        handle.cancel()
        val adapter = injectorProvider() ?: return
        val (w, h) = screenSizeProvider()
        adapter.injectMotionEvent(
            android.view.MotionEvent.ACTION_UP,
            binding.x * w,
            binding.y * h,
        )
    }

    /** 释放所有按住状态与定时任务（服务停止、档位切换时调用）。 */
    fun releaseAll() {
        held.values.forEach { runCatching { it.cancel() } }
        held.clear()
    }

    private fun release(keyCode: Int) {
        held.remove(keyCode)?.let { runCatching { it.cancel() } }
    }

    private fun now(): Long = android.os.SystemClock.uptimeMillis()

    companion object {
        /** 滑动插值步数：200ms 下每步约 20ms，足够让游戏识别为连续拖动。 */
        const val SWIPE_STEPS = 10
    }
}
