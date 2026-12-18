package icu.wldwz.gamepadmapper.permission

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileDescriptor

/**
 * root 常驻进程（`app_process` 侧）测试（门禁④，su 分支）。
 *
 * 覆盖 [RootInjectorMain.main] 的连接失败退出、命令循环 [RootInjectorMain.serve] 的全部命令字、
 * [RootInjectorMain.Injector] 反射注入、[RootInjectorMain.Grabber] 的失败上报 / 释放 / 心跳看门狗。
 * 真机专属路径（`EVIOCGRAB` 成功后的读循环）无法在宿主构造，见交付说明。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RootInjectorMainTest {

    // ── 入口 / 连接 ──

    @Test
    fun `su 分支 - main returns after connect retries exhaust`() {
        RootInjectorMain.main(emptyArray())
        RootInjectorMain.main(arrayOf("gpm_test_no_such_cmd_socket"))
        RootInjectorMain.main(arrayOf("gpm_test_no_such_cmd_socket", "gpm_test_no_such_ev_socket"))
        RootInjectorMain.main(arrayOf("gpm_test_no_such_cmd_socket", "   "))
        // 连接失败必须安静退出，不抛异常、不退出宿主进程
        assertTrue(true)
    }

    // ── Injector ──

    @Test
    fun `su 分支 - injector injects key and motion via InputManager reflection`() {
        val injector = RootInjectorMain.Injector()

        val keyResult = injector.key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
        val upResult = injector.key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)
        val motionDown = injector.motion(MotionEvent.ACTION_DOWN, 12f, 34f)
        val motionUp = injector.motion(MotionEvent.ACTION_UP, 12f, 34f)

        assertTrue(keyResult)
        assertTrue(upResult)
        assertTrue(motionDown)
        assertTrue(motionUp)
    }

    // ── Grabber ──

    @Test
    fun `su 分支 - grabber without event channel reports UNSUPPORTED`() {
        val grabber = RootInjectorMain.Grabber(null) { }

        assertFalse(grabber.isGrabbing)
        assertEquals(GrabResult.UNSUPPORTED, grabber.grab("/dev/input/event1"))

        grabber.notePing()
        grabber.checkHeartbeat()
        grabber.ungrab()
        assertFalse(grabber.isGrabbing)
    }

    @Test
    fun `su 分支 - grabber grab failure writes STATE_FAILED frame`() {
        val out = ByteArrayOutputStream()
        val died = mutableListOf<String>()
        val grabber = RootInjectorMain.Grabber(DataOutputStream(out)) { died.add(it) }

        val result = grabber.grab("/dev/input/gpm_no_such_device")

        assertNotEquals(GrabResult.SUCCESS, result)
        assertFalse(grabber.isGrabbing)
        assertTrue(died.isEmpty())

        val bytes = out.toByteArray()
        assertEquals(RawEventFrame.STATE_FRAME_SIZE, bytes.size)
        assertEquals(RawEventFrame.MSG_STATE, bytes[0].toInt())
        assertEquals(RawEventFrame.STATE_FAILED, bytes[1].toInt())
        assertEquals(result.code, bytes[2].toInt())

        // 未独占时看门狗不应触发
        grabber.checkHeartbeat()
        assertTrue(died.isEmpty())
    }

    @Test
    fun `su 分支 - grabber ungrab releases device and notifies app`() {
        val out = ByteArrayOutputStream()
        val strategy = EvdevIoctlTest.FakeStrategy()
        val device = GrabbedDevice(FileDescriptor(), "/dev/input/event5", strategy)
        val grabber = RootInjectorMain.Grabber(DataOutputStream(out)) { }
        Reflection.setField(grabber, "device", device)

        assertTrue(grabber.isGrabbing)
        grabber.ungrab()

        assertFalse(grabber.isGrabbing)
        assertTrue(device.isReleased)
        assertEquals(1, strategy.ungrabCalls)
        val bytes = out.toByteArray()
        assertEquals(RawEventFrame.MSG_STATE, bytes[0].toInt())
        assertEquals(RawEventFrame.STATE_RELEASED, bytes[1].toInt())
    }

    @Test
    fun `su 分支 - grabber heartbeat timeout ungrabs and reports death`() {
        val out = ByteArrayOutputStream()
        val strategy = EvdevIoctlTest.FakeStrategy()
        val device = GrabbedDevice(FileDescriptor(), "/dev/input/event5", strategy)
        val died = mutableListOf<String>()
        val grabber = RootInjectorMain.Grabber(DataOutputStream(out)) { died.add(it) }
        Reflection.setField(grabber, "device", device)
        Reflection.setField(grabber, "lastPingUptime", SystemClock.uptimeMillis() - 10_000L)

        grabber.checkHeartbeat()

        assertEquals(listOf("心跳超时"), died)
        assertTrue(device.isReleased)
        assertFalse(grabber.isGrabbing)
    }

    // ── 命令循环 serve ──

    private fun buildCommands(): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        out.writeByte(RootInjectorMain.OP_KEY)
        out.writeInt(KeyEvent.KEYCODE_A)
        out.writeByte(KeyEvent.ACTION_DOWN)
        out.writeByte(RootInjectorMain.OP_MOTION)
        out.writeByte(MotionEvent.ACTION_DOWN)
        out.writeFloat(1f)
        out.writeFloat(2f)
        out.writeByte(RootInjectorMain.OP_PING)
        out.writeByte(RootInjectorMain.OP_GRAB)
        out.writeUTF("/dev/input/gpm_no_such_device")
        out.writeByte(RootInjectorMain.OP_UNGRAB)
        out.writeByte(RootInjectorMain.OP_STATE)
        out.writeByte(99)
        out.writeByte(RootInjectorMain.OP_EXIT)
        out.flush()
        return bytes.toByteArray()
    }

    @Test
    fun `su 分支 - serve answers key motion ping grab ungrab state and exits`() {
        val eventOut = ByteArrayOutputStream()
        val output = ByteArrayOutputStream()
        val grabber = RootInjectorMain.Grabber(DataOutputStream(eventOut)) { }

        RootInjectorMain.serve(
            DataInputStream(ByteArrayInputStream(buildCommands())),
            DataOutputStream(output),
            RootInjectorMain.Injector(),
            grabber,
        )

        val reply = DataInputStream(ByteArrayInputStream(output.toByteArray()))
        assertEquals(RootInjectorMain.HELLO, reply.readUnsignedByte())
        val keyReply = reply.readUnsignedByte()
        assertTrue(keyReply == 0 || keyReply == 1)
        val motionReply = reply.readUnsignedByte()
        assertTrue(motionReply == 0 || motionReply == 1)
        assertEquals(1, reply.readUnsignedByte()) // OP_PING
        val grabReply = reply.readUnsignedByte()
        assertEquals(GrabResult.fromCode(grabReply).code, grabReply)
        assertEquals(1, reply.readUnsignedByte()) // OP_UNGRAB
        assertEquals(RawEventFrame.STATE_RELEASED, reply.readUnsignedByte()) // OP_STATE
        assertEquals(0, reply.readUnsignedByte()) // 未知命令
        assertEquals("OP_EXIT 后不应再写回包", 0, reply.available())

        // 抓取失败已把 STATE_FAILED 帧写给 App 侧
        val eventBytes = eventOut.toByteArray()
        assertEquals(RawEventFrame.MSG_STATE, eventBytes[0].toInt())
        assertEquals(RawEventFrame.STATE_FAILED, eventBytes[1].toInt())
    }

    @Test
    fun `su 分支 - serve returns on immediate EOF after hello`() {
        val output = ByteArrayOutputStream()
        RootInjectorMain.serve(
            DataInputStream(ByteArrayInputStream(ByteArray(0))),
            DataOutputStream(output),
            RootInjectorMain.Injector(),
            RootInjectorMain.Grabber(null) { },
        )

        assertEquals(RootInjectorMain.HELLO, output.toByteArray()[0].toInt() and 0xFF)
        assertEquals(1, output.size())
    }

    @Test
    fun `su 分支 - serve returns on truncated command body`() {
        val input = ByteArrayOutputStream()
        DataOutputStream(input).apply {
            writeByte(RootInjectorMain.OP_KEY) // 缺 keyCode/action → 读流中断
            flush()
        }
        val output = ByteArrayOutputStream()

        RootInjectorMain.serve(
            DataInputStream(ByteArrayInputStream(input.toByteArray())),
            DataOutputStream(output),
            RootInjectorMain.Injector(),
            RootInjectorMain.Grabber(null) { },
        )

        // 只回了 HELLO，没有回包
        assertEquals(1, output.size())
    }
}
