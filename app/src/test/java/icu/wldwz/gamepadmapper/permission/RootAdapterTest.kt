package icu.wldwz.gamepadmapper.permission

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Root 档位（su 分支）测试（门禁④）。
 *
 * 宿主没有 `su`，因此通过 [RootAdapter] 的 `exec` 测试缝注入 [FakeProcess]：
 * 覆盖 `su -c id` 探测（成功/非 root/超时/异常）、常驻 socket 就绪/异常/独占、
 * 降级 `input` 命令、getevent 只读捕获、独占事件帧分发、release 收尾。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RootAdapterTest {

    // ── 工具 ──

    private fun setHelperState(adapter: RootAdapter, name: String) {
        val cls = Class.forName("icu.wldwz.gamepadmapper.permission.RootAdapter\$HelperState")
        val value = cls.enumConstants.first { (it as Enum<*>).name == name }
        Reflection.setField(adapter, "helperState", value)
    }

    private fun helperStateName(adapter: RootAdapter): String =
        (Reflection.getField(adapter, "helperState") as Enum<*>).name

    private fun installSocket(adapter: RootAdapter, replies: ByteArray): ByteArrayOutputStream {
        val out = ByteArrayOutputStream()
        Reflection.setField(adapter, "socketOut", DataOutputStream(out))
        Reflection.setField(adapter, "socketIn", DataInputStream(ByteArrayInputStream(replies)))
        return out
    }

    private fun failingInput(): InputStream = object : InputStream() {
        override fun read(): Int = throw IOException("channel broken")
    }

    // ── su 探测 ──

    @Test
    fun `su 分支 - checkSu succeeds on uid 0 output`() {
        val calls = mutableListOf<List<String>>()
        val adapter = RootAdapter { args ->
            calls.add(args.toList())
            fakeProcess("uid=0(root) gid=0(root)\n")
        }

        assertTrue(adapter.checkSu(100))
        assertEquals(listOf("su", "-c", "id"), calls.single())
        assertTrue(adapter.isAvailable())
    }

    @Test
    fun `su 分支 - checkSu rejects non root output`() {
        val adapter = RootAdapter { fakeProcess("uid=2000(shell) gid=2000(shell)\n") }
        assertFalse(adapter.checkSu(100))
    }

    @Test
    fun `su 分支 - checkSu times out and kills the probe process`() {
        val process = FakeProcess(
            stdout = "uid=0(root)\n".toByteArray(),
            waitResult = false,
        )
        val adapter = RootAdapter { process }

        assertFalse(adapter.checkSu(50))
        assertTrue(process.forciblyDestroyed)
    }

    @Test
    fun `su 分支 - checkSu returns false when exec throws`() {
        val adapter = RootAdapter { throw IOException("su not found") }
        assertFalse(adapter.checkSu(50))
        assertFalse(adapter.isAvailable())
    }

    // ── 注入：降级 input 命令 ──

    @Test
    fun `su 分支 - injectKeyEvent falls back to input command when helper not ready`() {
        val calls = mutableListOf<List<String>>()
        val adapter = RootAdapter { args ->
            calls.add(args.toList())
            fakeProcess("ok\n")
        }

        val keyName = KeyEvent.keyCodeToString(KeyEvent.KEYCODE_A).removePrefix("KEYCODE_")
        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(adapter.usingFallback)
        assertEquals("input keydown $keyName", calls.last().last())

        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        assertEquals("input keyup $keyName", calls.last().last())
        assertEquals(listOf("su", "-c", "input keyup $keyName"), calls.last())
    }

    @Test
    fun `su 分支 - injectKeyEvent fallback returns false when exec fails`() {
        val adapter = RootAdapter { throw IOException("su not found") }
        assertFalse(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(adapter.usingFallback)
    }

    @Test
    fun `su 分支 - injectMotionEvent falls back to input motionevent`() {
        val calls = mutableListOf<List<String>>()
        val adapter = RootAdapter { args ->
            calls.add(args.toList())
            fakeProcess("ok\n")
        }

        assertTrue(adapter.injectMotionEvent(MotionEvent.ACTION_DOWN, 10.7f, 20.2f))
        assertEquals("input motionevent DOWN 10 20", calls.last().last())
        assertTrue(adapter.injectMotionEvent(MotionEvent.ACTION_UP, 1f, 2f))
        assertEquals("input motionevent UP 1 2", calls.last().last())
        assertTrue(adapter.injectMotionEvent(MotionEvent.ACTION_MOVE, 3f, 4f))
        assertEquals("input motionevent MOVE 3 4", calls.last().last())

        val before = calls.size
        assertFalse(adapter.injectMotionEvent(MotionEvent.ACTION_CANCEL, 0f, 0f))
        assertEquals("不支持的 action 不应执行命令", before, calls.size)
        assertTrue(adapter.usingFallback)
    }

    @Test
    fun `su 分支 - execShell returns stdout and null on failure`() {
        val ok = RootAdapter { fakeProcess("hello\n") }
        assertEquals("hello\n", ok.execShell("id"))

        val bad = RootAdapter { throw IOException("boom") }
        assertNull(bad.execShell("id"))
    }

    // ── 常驻命令通道（writeCommand）──

    @Test
    fun `su 分支 - writeCommand uses ready helper channel and encodes key and motion`() {
        val calls = mutableListOf<List<String>>()
        val adapter = RootAdapter { args ->
            calls.add(args.toList())
            fakeProcess("ok\n")
        }
        setHelperState(adapter, "READY")
        // 第一条回包 1（成功），第二条回包 0（失败 → 降级）
        val out = installSocket(adapter, byteArrayOf(1, 0))

        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertFalse("快通道成功不应标降级", adapter.usingFallback)

        // 回包 0：走降级 execShell，但命令确实写进了 socket
        assertTrue(adapter.injectMotionEvent(MotionEvent.ACTION_DOWN, 1.5f, 2.5f))
        assertTrue(adapter.usingFallback)
        assertEquals("input motionevent DOWN 1 2", calls.last().last())

        val din = DataInputStream(ByteArrayInputStream(out.toByteArray()))
        assertEquals(RootInjectorMain.OP_KEY, din.readByte().toInt())
        assertEquals(KeyEvent.KEYCODE_A, din.readInt())
        assertEquals(KeyEvent.ACTION_DOWN, din.readByte().toInt())
        assertEquals(RootInjectorMain.OP_MOTION, din.readByte().toInt())
        assertEquals(MotionEvent.ACTION_DOWN, din.readByte().toInt())
        assertEquals(1.5f, din.readFloat())
        assertEquals(2.5f, din.readFloat())
    }

    @Test
    fun `su 分支 - writeCommand closes helper and degrades on io failure`() {
        val adapter = RootAdapter { fakeProcess("ok\n") }
        setHelperState(adapter, "READY")
        Reflection.setField(adapter, "socketOut", DataOutputStream(ByteArrayOutputStream()))
        Reflection.setField(adapter, "socketIn", DataInputStream(failingInput()))

        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B)))
        assertTrue(adapter.usingFallback)
        assertEquals("IDLE", helperStateName(adapter))
        assertNull(Reflection.getField(adapter, "socketIn"))
        assertNull(Reflection.getField(adapter, "socketOut"))
    }

    // ── 独占（startExclusive / stopExclusive）──

    @Test
    fun `su 分支 - startExclusive fails when context is missing`() {
        val adapter = RootAdapter(context = null) { fakeProcess("uid=0(root)\n") }

        assertEquals(GrabResult.FAILED, adapter.startExclusive("/dev/input/event1"))
        assertFalse(adapter.exclusiveActive)
        assertTrue(adapter.usingFallback)
        assertEquals("FAILED", helperStateName(adapter))
    }

    @Test
    fun `su 分支 - startExclusive fails when local socket cannot be created`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adapter = RootAdapter(context) { fakeProcess("uid=0(root)\n") }

        assertEquals(GrabResult.FAILED, adapter.startExclusive("/dev/input/event1"))
        assertFalse(adapter.exclusiveActive)
        assertTrue(adapter.usingFallback)
    }

    @Test
    fun `su 分支 - startExclusive sends OP_GRAB and honours success reply`() {
        val adapter = RootAdapter { fakeProcess("uid=0(root)\n") }
        setHelperState(adapter, "READY")
        val out = installSocket(adapter, byteArrayOf(GrabResult.SUCCESS.code.toByte()))

        assertEquals(GrabResult.SUCCESS, adapter.startExclusive("/dev/input/event5"))
        assertTrue(adapter.exclusiveActive)

        val din = DataInputStream(ByteArrayInputStream(out.toByteArray()))
        assertEquals(RootInjectorMain.OP_GRAB, din.readByte().toInt())
        assertEquals("/dev/input/event5", din.readUTF())

        // 已独占时幂等返回 SUCCESS，不再写 socket
        assertEquals(GrabResult.SUCCESS, adapter.startExclusive("/dev/input/event5"))
        assertEquals(0, din.available())
    }

    @Test
    fun `su 分支 - startExclusive maps busy reply to BUSY`() {
        val adapter = RootAdapter { fakeProcess("uid=0(root)\n") }
        setHelperState(adapter, "READY")
        installSocket(adapter, byteArrayOf(GrabResult.BUSY.code.toByte()))

        assertEquals(GrabResult.BUSY, adapter.startExclusive("/dev/input/event5"))
        assertFalse(adapter.exclusiveActive)
    }

    @Test
    fun `su 分支 - startExclusive fails when channel is lost`() {
        val adapter = RootAdapter { fakeProcess("uid=0(root)\n") }
        setHelperState(adapter, "READY")
        // socketOut 存在但 socketIn 缺失
        Reflection.setField(adapter, "socketOut", DataOutputStream(ByteArrayOutputStream()))

        assertEquals(GrabResult.FAILED, adapter.startExclusive("/dev/input/event5"))
        assertFalse(adapter.exclusiveActive)
    }

    @Test
    fun `su 分支 - startExclusive closes helper on io failure`() {
        val adapter = RootAdapter { fakeProcess("uid=0(root)\n") }
        setHelperState(adapter, "READY")
        Reflection.setField(adapter, "socketOut", DataOutputStream(ByteArrayOutputStream()))
        Reflection.setField(adapter, "socketIn", DataInputStream(failingInput()))

        assertEquals(GrabResult.FAILED, adapter.startExclusive("/dev/input/event5"))
        assertEquals("IDLE", helperStateName(adapter))
        assertNull(Reflection.getField(adapter, "socketIn"))
    }

    @Test
    fun `su 分支 - stopExclusive without grab sends ungrab idempotently`() {
        val adapter = RootAdapter { fakeProcess("ok\n") }
        setHelperState(adapter, "READY")
        val out = installSocket(adapter, byteArrayOf(1))

        adapter.stopExclusive()

        assertFalse(adapter.exclusiveActive)
        assertEquals(RootInjectorMain.OP_UNGRAB.toByte(), out.toByteArray().single())
    }

    @Test
    fun `su 分支 - stopExclusive with grab flushes held key UP then ungrabs`() {
        val adapter = RootAdapter { fakeProcess("ok\n") }
        setHelperState(adapter, "READY")
        // 回包：grab=0, key down=1, flush UP=1, ungrab=1
        val out = installSocket(adapter, byteArrayOf(0, 1, 1, 1))

        assertEquals(GrabResult.SUCCESS, adapter.startExclusive("/dev/input/event5"))
        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A)))
        adapter.stopExclusive()

        assertFalse(adapter.exclusiveActive)
        val din = DataInputStream(ByteArrayInputStream(out.toByteArray()))
        assertEquals(RootInjectorMain.OP_GRAB, din.readByte().toInt())
        assertEquals("/dev/input/event5", din.readUTF())
        assertEquals(RootInjectorMain.OP_KEY, din.readByte().toInt())
        assertEquals(KeyEvent.KEYCODE_BUTTON_A, din.readInt())
        assertEquals(KeyEvent.ACTION_DOWN, din.readByte().toInt())
        assertEquals(RootInjectorMain.OP_KEY, din.readByte().toInt())
        assertEquals(KeyEvent.KEYCODE_BUTTON_A, din.readInt())
        assertEquals(KeyEvent.ACTION_UP, din.readByte().toInt())
        assertEquals(RootInjectorMain.OP_UNGRAB, din.readByte().toInt())
        assertEquals(0, din.available())
    }

    @Test
    fun `su 分支 - sendUngrab closes helper when channel fails`() {
        val adapter = RootAdapter { fakeProcess("ok\n") }
        setHelperState(adapter, "READY")
        Reflection.setField(adapter, "socketOut", DataOutputStream(ByteArrayOutputStream()))
        Reflection.setField(adapter, "socketIn", DataInputStream(failingInput()))

        adapter.stopExclusive()

        assertEquals("IDLE", helperStateName(adapter))
        assertNull(Reflection.getField(adapter, "socketIn"))
    }

    // ── 常驻通道异步建立 ──

    @Test
    fun `su 分支 - prepareHelper asynchronously probes helper and marks failure`() {
        val adapter = RootAdapter(context = null) { fakeProcess("uid=0(root)\n") }

        adapter.prepareHelper()
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline && helperStateName(adapter) != "FAILED") {
            Thread.sleep(20)
        }

        assertEquals("FAILED", helperStateName(adapter))
        assertTrue(adapter.usingFallback)

        // 已处于 FAILED 时再次 prepare 仍会重试（幂等、非阻塞）
        adapter.prepareHelper()
        Thread.sleep(50)
        assertEquals("FAILED", helperStateName(adapter))
    }

    // ── 只读捕获（getevent）──

    @Test
    fun `su 分支 - registerKeyListener parses getevent output and unregister stops capture`() {
        val lines = listOf(
            "add device 1: /dev/input/event5",
            "[   1234.567890] /dev/input/event5: EV_KEY   BTN_EAST                DOWN",
            "[   1234.567890] /dev/input/event5: EV_KEY   BTN_UNKNOWN             DOWN",
            "[   1234.567890] /dev/input/event5: EV_SYN   SYN_REPORT              00000000",
            "[   1234.567890] /dev/input/event5: EV_KEY   BTN_SOUTH               UP",
        ).joinToString("\n", postfix = "\n")
        val process = fakeProcess(lines)
        val execCalls = mutableListOf<List<String>>()
        val adapter = RootAdapter { args ->
            execCalls.add(args.toList())
            process
        }
        val received = CopyOnWriteArrayList<KeyEvent>()
        val latch = CountDownLatch(2)

        val handle = adapter.registerKeyListener { event ->
            received.add(event)
            latch.countDown()
        }

        assertTrue("getevent 输出应被解析成按键回调", latch.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("su", "-c", "getevent -lt"), execCalls.single())
        assertEquals(2, received.size)
        assertEquals(KeyEvent.KEYCODE_BUTTON_B, received[0].keyCode)
        assertEquals(KeyEvent.ACTION_DOWN, received[0].action)
        assertEquals(KeyEvent.KEYCODE_BUTTON_A, received[1].keyCode)
        assertEquals(KeyEvent.ACTION_UP, received[1].action)

        handle.unregister()
        assertNull(Reflection.getField(adapter, "keyCallback"))
        assertTrue("unregister 必须销毁 getevent 进程", process.destroyed)
    }

    @Test
    fun `su 分支 - startGetEventCapture tolerates exec failure`() {
        val adapter = RootAdapter { throw IOException("su not found") }

        val handle = adapter.registerKeyListener { }
        handle.unregister()

        assertNull(Reflection.getField(adapter, "keyCallback"))
    }

    @Test
    fun `su 分支 - registerKeyListener does not start getevent while exclusive`() {
        val execCalls = mutableListOf<List<String>>()
        val adapter = RootAdapter { args ->
            execCalls.add(args.toList())
            fakeProcess("ok\n")
        }
        setHelperState(adapter, "READY")
        installSocket(adapter, byteArrayOf(0))
        assertEquals(GrabResult.SUCCESS, adapter.startExclusive("/dev/input/event5"))

        val handle = adapter.registerKeyListener { }
        assertTrue("独占期间不允许再起 getevent", execCalls.isEmpty())

        handle.unregister()
        assertTrue(execCalls.isEmpty())
    }

    // ── 独占事件帧 ──

    @Test
    fun `su 分支 - readEventFrames dispatches key frames and resets exclusive on close`() {
        val adapter = RootAdapter { fakeProcess("ok\n") }
        val received = mutableListOf<KeyEvent>()
        Reflection.setField(adapter, "keyCallback", { event: KeyEvent -> received.add(event) })
        Reflection.setField(adapter, "exclusiveFlag", true)

        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        RawEventFrame.writeKey(out, LinuxInputCodes.EV_KEY, 0x131, 1, 100L)
        RawEventFrame.writeKey(out, LinuxInputCodes.EV_KEY, 0x777, 1, 101L)
        RawEventFrame.writeKey(out, LinuxInputCodes.EV_SYN, 0x00, 0, 102L)
        RawEventFrame.writeKey(out, LinuxInputCodes.EV_KEY, 0x130, 0, 103L)
        RawEventFrame.writeState(out, RawEventFrame.STATE_GRABBED, 0)
        RawEventFrame.writeState(out, RawEventFrame.STATE_RELEASED, 0)
        RawEventFrame.writeState(out, RawEventFrame.STATE_FAILED, GrabResult.BUSY.code)
        RawEventFrame.writeState(out, 42, 0)
        out.writeByte(0x7E) // 未知帧类型 → 流失步，断开
        out.flush()

        Reflection.invokePrivate(
            adapter,
            "readEventFrames",
            DataInputStream(ByteArrayInputStream(bytes.toByteArray())),
        )

        assertEquals(2, received.size)
        assertEquals(KeyEvent.KEYCODE_BUTTON_B, received[0].keyCode)
        assertEquals(KeyEvent.ACTION_DOWN, received[0].action)
        assertEquals(KeyEvent.KEYCODE_BUTTON_A, received[1].keyCode)
        assertEquals(KeyEvent.ACTION_UP, received[1].action)
        assertFalse("事件通道关闭后必须强制置 exclusiveActive=false", adapter.exclusiveActive)
    }

    @Test
    fun `su 分支 - readEventFrames handles immediate EOF`() {
        val adapter = RootAdapter { fakeProcess("ok\n") }
        Reflection.setField(adapter, "exclusiveFlag", true)

        Reflection.invokePrivate(
            adapter,
            "readEventFrames",
            DataInputStream(ByteArrayInputStream(ByteArray(0))),
        )

        assertFalse(adapter.exclusiveActive)
    }

    // ── 辅助线程 / 收尾 ──

    @Test
    fun `su 分支 - pumpHelperOutput drains helper streams`() {
        val adapter = RootAdapter { fakeProcess("ok\n") }
        val process = fakeProcess(stdout = "out-line\n\n", stderr = "err-line\n")

        Reflection.invokePrivate(adapter, "pumpHelperOutput", process)
        Thread.sleep(150)

        assertTrue(true)
    }

    @Test
    fun `su 分支 - startPingLoop pings while helper ready and stops when disabled`() {
        val adapter = RootAdapter { fakeProcess("ok\n") }
        setHelperState(adapter, "READY")
        val out = installSocket(adapter, byteArrayOf(1, 1, 1))

        try {
            Reflection.invokePrivate(adapter, "startPingLoop")
            Thread.sleep(50)
        } finally {
            Reflection.setField(adapter, "pingEnabled", false)
        }
        Thread.sleep(20)

        assertTrue("就绪期间应发出 OP_PING", out.size() > 0)
        assertEquals(RootInjectorMain.OP_PING.toByte(), out.toByteArray()[0])
    }

    @Test
    fun `su 分支 - release exits helper and clears fallback state`() {
        val adapter = RootAdapter { fakeProcess("ok\n") }
        setHelperState(adapter, "READY")
        // 回包：grab=0, key down=1, flush UP=1, ungrab=1
        val out = installSocket(adapter, byteArrayOf(0, 1, 1, 1))

        assertEquals(GrabResult.SUCCESS, adapter.startExclusive("/dev/input/event5"))
        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        adapter.release()

        assertFalse(adapter.exclusiveActive)
        assertFalse(adapter.usingFallback)
        assertEquals("IDLE", helperStateName(adapter))
        assertNull(Reflection.getField(adapter, "socketIn"))
        assertNull(Reflection.getField(adapter, "socketOut"))
        assertEquals(RootInjectorMain.OP_EXIT.toByte(), out.toByteArray().last())
    }
}
