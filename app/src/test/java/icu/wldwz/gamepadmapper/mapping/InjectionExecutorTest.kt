package icu.wldwz.gamepadmapper.mapping

import android.view.MotionEvent
import icu.wldwz.gamepadmapper.permission.KeyListenerHandle
import icu.wldwz.gamepadmapper.permission.PermissionAdapter
import icu.wldwz.gamepadmapper.permission.PermissionTier
import icu.wldwz.gamepadmapper.protocol.ActionType
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 注入执行器测试（需求书 P0-1）。
 *
 * 用 [Scheduler.immediate] 让定时动作同步执行，从而在没有真实时钟的情况下验证
 * 「一条按键绑定 → 一串 MotionEvent」的时序形状。
 */
class InjectionExecutorTest {

    private val screen = 1000 to 2000

    private class FakeAdapter : PermissionAdapter {
        override val tier = PermissionTier.ROOT
        val calls = mutableListOf<Triple<Int, Float, Float>>()

        override fun isAvailable() = true
        override fun injectKeyEvent(event: android.view.KeyEvent) = true
        override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean {
            calls.add(Triple(action, x, y))
            return true
        }

        override fun execShell(cmd: String): String? = null
        override fun registerKeyListener(callback: (android.view.KeyEvent) -> Unit) = KeyListenerHandle { }
        override fun release() { }
    }

    private fun executor(
        adapter: PermissionAdapter?,
        metrics: LatencyRecorder = LatencyRecorder(),
        scheduler: Scheduler = Scheduler.immediate(),
    ) = InjectionExecutor(
        injectorProvider = { adapter },
        metrics = metrics,
        screenSizeProvider = { screen },
        scheduler = scheduler,
    )

    private fun profile(vararg bindings: KeyBinding) =
        MappingProfile(id = "p", name = "测试", bindings = bindings.toList())

    // --------------------------------------------------------------- TAP

    @Test
    fun `tap injects down then up at mapped pixel coordinate`() {
        val adapter = FakeAdapter()
        val ex = executor(adapter)
        val p = profile(KeyBinding(keyCode = 96, action = ActionType.TAP, x = 0.25f, y = 0.5f))

        ex.onKeyDown(p, 96, 0L)

        assertEquals(2, adapter.calls.size)
        assertEquals(MotionEvent.ACTION_DOWN, adapter.calls[0].first)
        assertEquals(250f, adapter.calls[0].second, 0.01f)
        assertEquals(1000f, adapter.calls[0].third, 0.01f)
        assertEquals(MotionEvent.ACTION_UP, adapter.calls[1].first)
        assertEquals(250f, adapter.calls[1].second, 0.01f)
    }

    @Test
    fun `tap does not release on key up`() {
        val adapter = FakeAdapter()
        val ex = executor(adapter)
        val p = profile(KeyBinding(keyCode = 96, action = ActionType.TAP, x = 0.1f, y = 0.1f))

        ex.onKeyDown(p, 96, 0L)
        val afterDown = adapter.calls.size
        ex.onKeyUp(96)

        assertEquals("TAP 已定时收尾，keyUp 不应再注入", afterDown, adapter.calls.size)
    }

    // --------------------------------------------------------------- HOLD

    @Test
    fun `hold injects down immediately and up on key up`() {
        val adapter = FakeAdapter()
        val ex = executor(adapter)
        val p = profile(KeyBinding(keyCode = 97, action = ActionType.HOLD, x = 0.8f, y = 0.2f))

        ex.onKeyDown(p, 97, 0L)
        assertEquals(1, adapter.calls.size)
        assertEquals(MotionEvent.ACTION_DOWN, adapter.calls[0].first)
        assertEquals(800f, adapter.calls[0].second, 0.01f)
        assertEquals(400f, adapter.calls[0].third, 0.01f)

        ex.onKeyUp(97)
        assertEquals(2, adapter.calls.size)
        assertEquals(MotionEvent.ACTION_UP, adapter.calls[1].first)
    }

    @Test
    fun `hold key up without prior down is a no-op`() {
        val adapter = FakeAdapter()
        val ex = executor(adapter)
        val p = profile(KeyBinding(keyCode = 97, action = ActionType.HOLD, x = 0.5f, y = 0.5f))

        ex.onKeyUp(97) // 从未按下
        assertTrue(adapter.calls.isEmpty())
    }

    // --------------------------------------------------------------- SWIPE

    @Test
    fun `swipe emits down move then up along the path`() {
        val adapter = FakeAdapter()
        val ex = executor(adapter)
        val p = profile(
            KeyBinding(
                keyCode = 99, action = ActionType.SWIPE,
                x = 0.0f, y = 0.0f, x2 = 1.0f, y2 = 1.0f, durationMs = 200,
            ),
        )

        ex.onKeyDown(p, 99, 0L)

        // 1 个 DOWN + (SWIPE_STEPS-1) 个 MOVE + 1 个 UP
        assertEquals(InjectionExecutor.SWIPE_STEPS + 1, adapter.calls.size)
        assertEquals(MotionEvent.ACTION_DOWN, adapter.calls.first().first)
        assertEquals(MotionEvent.ACTION_UP, adapter.calls.last().first)
        // 终点必须落在 (1.0, 1.0) 归一化位置
        assertEquals(1000f, adapter.calls.last().second, 0.01f)
        assertEquals(2000f, adapter.calls.last().third, 0.01f)
        // 中间事件都是 MOVE
        adapter.calls.drop(1).dropLast(1).forEach {
            assertEquals(MotionEvent.ACTION_MOVE, it.first)
        }
    }

    @Test
    fun `swipe moves monotonically from start to end`() {
        val adapter = FakeAdapter()
        val ex = executor(adapter)
        val p = profile(
            KeyBinding(keyCode = 99, action = ActionType.SWIPE, x = 0f, y = 0f, x2 = 1f, y2 = 0f),
        )

        ex.onKeyDown(p, 99, 0L)

        val xs = adapter.calls.map { it.second }
        assertEquals(xs.sorted(), xs) // 单调不减
    }

    // --------------------------------------------------------------- 边界

    @Test
    fun `unbound key injects nothing`() {
        val adapter = FakeAdapter()
        val ex = executor(adapter)
        val p = profile(KeyBinding(keyCode = 96, x = 0.5f, y = 0.5f))

        ex.onKeyDown(p, 12345, 0L)

        assertTrue(adapter.calls.isEmpty())
    }

    @Test
    fun `null profile injects nothing`() {
        val adapter = FakeAdapter()
        val ex = executor(adapter)

        ex.onKeyDown(null, 96, 0L)

        assertTrue(adapter.calls.isEmpty())
    }

    @Test
    fun `null adapter injects nothing and does not throw`() {
        val ex = executor(null)
        val p = profile(KeyBinding(keyCode = 96, x = 0.5f, y = 0.5f))

        ex.onKeyDown(p, 96, 0L) // 不应抛异常
        ex.onKeyUp(96)
    }

    @Test
    fun `repeated key down does not leak held handles`() {
        val adapter = FakeAdapter()
        val ex = executor(adapter)
        val p = profile(KeyBinding(keyCode = 97, action = ActionType.HOLD, x = 0.5f, y = 0.5f))

        ex.onKeyDown(p, 97, 0L)
        ex.onKeyDown(p, 97, 0L) // 手柄抖动重复 DOWN
        ex.onKeyUp(97)

        // 两次 DOWN + 一次 UP
        assertEquals(3, adapter.calls.size)
        ex.releaseAll() // 不应有残留导致异常
    }

    @Test
    fun `releaseAll cancels pending tap release`() {
        // 用可记录的调度器模拟未触发的定时任务
        val pending = mutableListOf<() -> Unit>()
        val scheduler = object : Scheduler {
            override fun schedule(delayMs: Long, action: () -> Unit): Scheduler.Cancellable {
                pending.add(action)
                return Scheduler.Cancellable { pending.remove(action) }
            }
        }
        val adapter = FakeAdapter()
        val ex = executor(adapter, scheduler = scheduler)
        val p = profile(KeyBinding(keyCode = 96, action = ActionType.TAP, x = 0.5f, y = 0.5f, holdMs = 500))

        ex.onKeyDown(p, 96, 0L)
        assertEquals(1, adapter.calls.size) // 只有 DOWN
        assertEquals(1, pending.size)

        ex.releaseAll()
        assertTrue("releaseAll 应取消未执行的 UP", pending.isEmpty())
    }

    @Test
    fun `latency is recorded on inject`() {
        val adapter = FakeAdapter()
        val metrics = LatencyRecorder()
        val ex = executor(adapter, metrics)

        ex.onKeyDown(profile(KeyBinding(keyCode = 96, x = 0.5f, y = 0.5f)), 96, 0L)

        assertEquals(1, metrics.injectStats().count)
    }
}
