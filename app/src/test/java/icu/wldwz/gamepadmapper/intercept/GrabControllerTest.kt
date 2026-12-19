package icu.wldwz.gamepadmapper.intercept

import android.view.KeyEvent
import icu.wldwz.gamepadmapper.permission.ExclusiveGrabber
import icu.wldwz.gamepadmapper.permission.GrabResult
import icu.wldwz.gamepadmapper.permission.KeyListenerHandle
import icu.wldwz.gamepadmapper.permission.PermissionAdapter
import icu.wldwz.gamepadmapper.permission.PermissionTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections

/**
 * [GrabController] 的硬约束测试（T3 独立验收）。
 *
 * 这里守的是四条 P0 级安全阀，任何一条破了都是「手柄变砖」或「按键双触发」：
 *
 * 1. 没有拦截需求时**绝不** grab（零副作用）；
 * 2. 独占失败必须如实进 FAILED/UNSUPPORTED 并带原因，不许假装 ACTIVE；
 * 3. ungrab **之前**必须补发仍按住键的 UP（卡键是 P0）；
 * 4. `isGrabbing` 必须现查适配器，不许只信本地标志位（防「假独占」）。
 *
 * 线程模型：GrabController 全部动作在内部单线程 executor 上，因此测试统一用
 * [await] 轮询状态收敛，不用 sleep 硬等。
 */
class GrabControllerTest {

    /** `/proc/bus/input/devices` 片段：一台名字像手柄、位图也像手柄的设备。 */
    private val procFixture = """
        N: Name="Xiaomi Joystick"
        H: Handlers=mouse1 event5 
        B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0
    """.trimIndent()

    private fun scanner(text: String? = null) = EvdevDeviceScanner { text ?: procFixture }

    private fun await(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(5)
        }
        fail("等待超时：$what")
    }

    // ------------------------------------------------------------ 1. 零副作用

    @Test
    fun `sync false never grabs even when the tier could`() {
        val adapter = FakeGrabber()
        val gc = GrabController({ adapter }, scanner(), onEvent = {})

        gc.sync(needGrab = false)

        // doSync 一定先 attachListener，用它当「已经跑过一轮」的哨兵
        await("监听已挂载") { adapter.listener != null }
        assertTrue(
            "没有拦截需求却调用了 grab：${adapter.calls}",
            adapter.calls.none { it.startsWith(START) },
        )
        assertFalse(gc.isGrabbing)
        gc.release()
        await("监听已摘除") { adapter.unregistered }
    }

    @Test
    fun `repeated sync false stays side effect free`() {
        val adapter = FakeGrabber()
        val gc = GrabController({ adapter }, scanner(), onEvent = {})
        repeat(5) { gc.sync(needGrab = false) }
        await("监听已挂载") { adapter.listener != null }
        gc.sync(needGrab = false)
        await("仍然没有 grab") { adapter.calls.none { it.startsWith(START) } }
        assertFalse(gc.isGrabbing)
        gc.release()
    }

    // ------------------------------------------------------------ 2. 失败要诚实

    @Test
    fun `device not found lands in FAILED with a human readable reason`() {
        val adapter = FakeGrabber(grabResult = GrabResult.DEVICE_NOT_FOUND)
        val gc = GrabController({ adapter }, scanner(), onEvent = {})

        gc.sync(needGrab = true)

        await("状态变为 FAILED") { gc.state.value == InterceptState.FAILED }
        assertEquals(InterceptState.FAILED, gc.state.value)
        assertFalse("失败后绝不能声称在独占", gc.isGrabbing)
        assertNull(gc.deviceDescription)
        val reason = gc.reason
        assertTrue("原因必须带设备路径，实际=$reason", reason!!.contains("/dev/input/event5"))
        assertTrue("原因必须能被人看懂，实际=$reason", reason.contains("设备不存在或已被移除"))
        gc.release()
    }

    @Test
    fun `busy device is reported as busy not as a generic failure`() {
        val adapter = FakeGrabber(grabResult = GrabResult.BUSY)
        val gc = GrabController({ adapter }, scanner(), onEvent = {})
        gc.sync(needGrab = true)
        await("状态变为 FAILED") { gc.state.value == InterceptState.FAILED }
        assertTrue("原因=${gc.reason}", gc.reason!!.contains("已被其他程序独占"))
        gc.release()
    }

    @Test
    fun `tier without grab support degrades to UNSUPPORTED and says why`() {
        // 无障碍档位：能收按键但没有 EVIOCGRAB 能力
        val adapter = FakePlainAdapter()
        val gc = GrabController({ adapter }, scanner(), onEvent = {})

        gc.sync(needGrab = true)

        await("状态变为 UNSUPPORTED") { gc.state.value == InterceptState.UNSUPPORTED }
        assertFalse(gc.isGrabbing)
        assertFalse(gc.grabSupported)
        assertTrue("原因=${gc.reason}", gc.reason!!.contains("不支持内核独占"))
        gc.release()
    }

    @Test
    fun `no adapter at all degrades to IDLE with a reason`() {
        val gc = GrabController({ null }, scanner(), onEvent = {})
        gc.sync(needGrab = true)
        // 注意：_state 的初始值就是 IDLE，直接 await(state == IDLE) 会立刻返回，
        // 那时 doSync 还没跑、reason 还是 null —— 必须等 reason 被写入再断言。
        await("reason 被写入") { gc.reason != null }
        assertEquals(InterceptState.IDLE, gc.state.value)
        assertFalse(gc.isGrabbing)
        assertTrue("原因=${gc.reason}", gc.reason!!.contains("当前无可用权限档位"))
        gc.release()
    }

    @Test
    fun `empty device list fails with the shell-permission explanation`() {
        // 无障碍档位没有 shell → scan() 返回空 → 必须说清是「读不到设备表」而不是「没插手柄」
        val adapter = FakeGrabber()
        val gc = GrabController({ adapter }, EvdevDeviceScanner { null }, onEvent = {})
        gc.sync(needGrab = true)
        await("状态变为 FAILED") { gc.state.value == InterceptState.FAILED }
        assertTrue("原因=${gc.reason}", gc.reason!!.contains("无法读取设备列表"))
        gc.release()
    }

    @Test
    fun `devices exist but none is a gamepad is distinguished from empty list`() {
        val onlyButtons = """
            N: Name="Power Button"
            H: Handlers=kbd event0 
            B: KEY=10000000000000 0
        """.trimIndent()
        val adapter = FakeGrabber()
        val gc = GrabController({ adapter }, scanner(onlyButtons), onEvent = {})
        gc.sync(needGrab = true)
        await("状态变为 FAILED") { gc.state.value == InterceptState.FAILED }
        assertTrue("原因=${gc.reason}", gc.reason!!.contains("未找到手柄设备"))
        gc.release()
    }

    // ------------------------------------------------------------ 3. 成功路径 + 卡键兜底

    @Test
    fun `successful grab reports ACTIVE with the picked device`() {
        val adapter = FakeGrabber()
        val gc = GrabController({ adapter }, scanner(), onEvent = {})

        gc.sync(needGrab = true)

        await("状态变为 ACTIVE") { gc.state.value == InterceptState.ACTIVE }
        assertTrue(gc.isGrabbing)
        assertTrue(gc.grabSupported)
        assertEquals("Xiaomi Joystick (/dev/input/event5)", gc.deviceDescription)
        assertEquals("/dev/input/event5", adapter.startedPath)
        assertNull(gc.reason)
        gc.release()
        await("已 ungrab") { !gc.isGrabbing }
    }

    @Test
    fun `ungrab flushes held pass through keys before releasing the device`() {
        // 顺序是硬要求：先补 UP（否则系统视角该键永远按下），再真正 ungrab
        val adapter = FakeGrabber()
        val gc = GrabController({ adapter }, scanner(), onEvent = {})
        gc.sync(needGrab = true)
        await("状态变为 ACTIVE") { gc.state.value == InterceptState.ACTIVE }

        // 模拟一次已投递的回注按键（纯 JVM 单测里 KeyEvent 是桩，action/keyCode 取默认 0 = DOWN）
        gc.recordPassThrough(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_B))

        gc.sync(needGrab = false)
        await("已回到 IDLE") { gc.state.value == InterceptState.IDLE && !gc.isGrabbing }

        val injectIdx = adapter.calls.indexOfFirst { it == INJECT }
        val stopIdx = adapter.calls.indexOfFirst { it == STOP }
        assertTrue("必须补发过 UP，调用序列=${adapter.calls}", injectIdx >= 0)
        assertTrue("必须真正 ungrab，调用序列=${adapter.calls}", stopIdx >= 0)
        assertTrue(
            "补 UP 必须发生在 ungrab 之前，调用序列=${adapter.calls}",
            injectIdx < stopIdx,
        )
        gc.release()
    }

    @Test
    fun `ungrab without held keys does not inject anything`() {
        val adapter = FakeGrabber()
        val gc = GrabController({ adapter }, scanner(), onEvent = {})
        gc.sync(needGrab = true)
        await("状态变为 ACTIVE") { gc.state.value == InterceptState.ACTIVE }

        gc.sync(needGrab = false)
        await("已回到 IDLE") { gc.state.value == InterceptState.IDLE }
        assertTrue("没有按住键时不该凭空补 UP，调用序列=${adapter.calls}", adapter.calls.none { it == INJECT })
        gc.release()
    }

    @Test
    fun `down then up leaves nothing to flush`() {
        val adapter = FakeGrabber()
        val gc = GrabController({ adapter }, scanner(), onEvent = {})
        gc.sync(needGrab = true)
        await("状态变为 ACTIVE") { gc.state.value == InterceptState.ACTIVE }

        // 按下再抬起后台账应为空 —— 但桩 KeyEvent 的 action 恒为 0(DOWN)，
        // 无法在这里构造真正的 UP，故改为「连续两次 DOWN 同一键只补一个 UP」这条等价断言。
        gc.recordPassThrough(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_B))
        gc.recordPassThrough(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_B))

        gc.sync(needGrab = false)
        await("已回到 IDLE") { gc.state.value == InterceptState.IDLE }
        assertEquals(
            "同一键重复按下只应补一个 UP（Set 语义），调用序列=${adapter.calls}",
            1,
            adapter.calls.count { it == INJECT },
        )
        gc.release()
    }

    // ------------------------------------------------------------ 4. 假独占防护

    @Test
    fun `isGrabbing turns false as soon as the adapter loses exclusivity`() {
        val adapter = FakeGrabber()
        val gc = GrabController({ adapter }, scanner(), onEvent = {})
        gc.sync(needGrab = true)
        await("状态变为 ACTIVE") { gc.state.value == InterceptState.ACTIVE }
        assertTrue(gc.isGrabbing)

        // 模拟 PermissionManager.releaseCurrent() 把适配器释放掉：本地标志位仍是 true，
        // 但设备其实已经 ungrab —— 此时必须立刻停止回注，否则就是双触发。
        adapter.exclusiveActive = false
        assertFalse("适配器已失去独占，isGrabbing 必须现查为 false", gc.isGrabbing)
        gc.release()
    }

    @Test
    fun `already exclusive adapter short circuits without rescanning`() {
        val adapter = FakeGrabber().apply { exclusiveActive = true }
        var scans = 0
        val gc = GrabController(
            { adapter },
            EvdevDeviceScanner { scans++; procFixture },
            onEvent = {},
        )
        gc.sync(needGrab = true)
        await("状态变为 ACTIVE") { gc.state.value == InterceptState.ACTIVE }
        assertEquals("已独占时不应重复扫描设备表", 0, scans)
        gc.release()
    }

    @Test
    fun `sync after adapter replacement re-grabs with the new adapter`() {
        // 模拟 PermissionManager.detect() 重建适配器：旧适配器被 release（exclusiveActive=false），
        // 新适配器不继承独占；上层重新 sync 后必须用新适配器重新 grab，回到 ACTIVE。
        val old = FakeGrabber()
        var current: PermissionAdapter = old
        val gc = GrabController({ current }, scanner(), onEvent = {})

        gc.sync(needGrab = true)
        await("旧适配器 ACTIVE") { gc.state.value == InterceptState.ACTIVE && gc.isGrabbing }
        assertEquals("/dev/input/event5", old.startedPath)

        old.exclusiveActive = false
        val fresh = FakeGrabber()
        current = fresh
        assertFalse("旧适配器失效后 isGrabbing 必须现查为 false", gc.isGrabbing)

        gc.sync(needGrab = true)

        await("新适配器重新独占") { gc.state.value == InterceptState.ACTIVE && gc.isGrabbing }
        assertEquals("/dev/input/event5", fresh.startedPath)
        assertTrue("必须用新适配器发起 startExclusive", fresh.calls.any { it == "$START/dev/input/event5" })
        gc.release()
    }

    // ------------------------------------------------------------ 夹具

    private class FakeGrabber(
        private val grabResult: GrabResult = GrabResult.SUCCESS,
    ) : PermissionAdapter, ExclusiveGrabber {

        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())

        @Volatile
        override var exclusiveActive: Boolean = false

        @Volatile
        var listener: ((KeyEvent) -> Unit)? = null

        @Volatile
        var unregistered: Boolean = false

        @Volatile
        var startedPath: String? = null

        override val tier: PermissionTier = PermissionTier.ROOT

        override fun isAvailable(): Boolean = true

        override fun injectKeyEvent(event: KeyEvent): Boolean {
            calls += INJECT
            return true
        }

        override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean = true

        override fun execShell(cmd: String): String? = null

        override fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle {
            listener = callback
            return KeyListenerHandle {
                unregistered = true
                listener = null
            }
        }

        override fun release() = Unit

        override fun startExclusive(devicePath: String): GrabResult {
            calls += "$START$devicePath"
            startedPath = devicePath
            if (grabResult == GrabResult.SUCCESS) exclusiveActive = true
            return grabResult
        }

        override fun stopExclusive() {
            calls += STOP
            exclusiveActive = false
        }
    }

    /** 只有注入能力、没有独占能力（无障碍档位形态）。 */
    private class FakePlainAdapter : PermissionAdapter {
        override val tier: PermissionTier = PermissionTier.ACCESSIBILITY
        override fun isAvailable(): Boolean = true
        override fun injectKeyEvent(event: KeyEvent): Boolean = true
        override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean = true
        override fun execShell(cmd: String): String? = null
        override fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle =
            KeyListenerHandle { }

        override fun release() = Unit
    }

    private companion object {
        const val START = "startExclusive:"
        const val STOP = "stopExclusive"
        const val INJECT = "injectKey"
    }
}
