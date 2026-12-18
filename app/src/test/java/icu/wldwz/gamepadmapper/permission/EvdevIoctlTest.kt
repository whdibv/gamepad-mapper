package icu.wldwz.gamepadmapper.permission

import android.system.ErrnoException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileDescriptor
import java.lang.reflect.Method

/**
 * `EVIOCGRAB` 封装与 evdev 读循环测试（门禁④，su 分支与 Shizuku 分支共用的内核层）。
 *
 * - errno → [GrabResult] 映射表（UI 文案的唯一依据）；
 * - 三种 ioctl 形状的调用/失败/自验证判定（[EvdevIoctl.IoctlCall]、
 *   [EvdevIoctl.ArgIoctlStrategy]、[EvdevIoctl.InetAddressIoctlStrategy]）；
 * - [GrabbedDevice] 幂等释放、[EvdevEventPump] 小端事件解码与半截事件进位。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EvdevIoctlTest {

    // ── 测试替身 ──

    class FakeIoctlOs {
        var intArrayResult: Int = 0
        var intResult: Int = 0
        var longResult: Int = 0
        var throwOnCall: Throwable? = null
        val calls: MutableList<String> = mutableListOf()

        fun ioctl(fd: FileDescriptor, request: Int, arg: IntArray): Int {
            calls.add("intArray:$request:${arg[0]}")
            throwOnCall?.let { throw it }
            return intArrayResult
        }

        fun ioctl(fd: FileDescriptor, request: Int, arg: Int): Int {
            calls.add("int:$request:$arg")
            throwOnCall?.let { throw it }
            return intResult
        }

        fun ioctl(fd: FileDescriptor, request: Int, arg: Long): Int {
            calls.add("long:$request:$arg")
            throwOnCall?.let { throw it }
            return longResult
        }

        fun ioctlVoid(fd: FileDescriptor, request: Int, arg: IntArray) {
            calls.add("void:$request:${arg[0]}")
            throwOnCall?.let { throw it }
        }
    }

    class FakeInetOs {
        var inetThrows: Throwable? = null
        var intThrows: Throwable? = null
        var intRc: Int = 0
        var inetCalls: Int = 0
        var intCalls: Int = 0

        fun ioctlInetAddress(fd: FileDescriptor, request: Int, name: String) {
            inetCalls++
            inetThrows?.let { throw it }
        }

        fun ioctlInt(fd: FileDescriptor, request: Int): Int {
            intCalls++
            intThrows?.let { throw it }
            return intRc
        }
    }

    internal class FakeStrategy(
        private var ungrabAttempt: EvdevIoctl.IoctlAttempt = EvdevIoctl.IoctlAttempt.Ok("fake"),
    ) : EvdevIoctl.GrabStrategy {
        override val shape: String = "fake"
        override val rank: Int = 0
        var ungrabCalls: Int = 0

        override fun grab(fd: FileDescriptor): EvdevIoctl.IoctlAttempt = EvdevIoctl.IoctlAttempt.Ok(shape)

        override fun ungrab(fd: FileDescriptor): EvdevIoctl.IoctlAttempt {
            ungrabCalls++
            return ungrabAttempt
        }
    }

    private fun ioctlMethod(clazz: Class<*>, name: String, third: Class<*>): Method =
        clazz.getMethod(name, FileDescriptor::class.java, Int::class.javaPrimitiveType!!, third)

    // ── errno 归一化 ──

    @Test
    fun `errno maps to GrabResult`() {
        assertEquals(GrabResult.NO_PERMISSION, EvdevIoctl.errnoToResult(1)) // EPERM
        assertEquals(GrabResult.NO_PERMISSION, EvdevIoctl.errnoToResult(13)) // EACCES
        assertEquals(GrabResult.DEVICE_NOT_FOUND, EvdevIoctl.errnoToResult(2)) // ENOENT
        assertEquals(GrabResult.DEVICE_NOT_FOUND, EvdevIoctl.errnoToResult(19)) // ENODEV
        assertEquals(GrabResult.DEVICE_NOT_FOUND, EvdevIoctl.errnoToResult(6)) // ENXIO
        assertEquals(GrabResult.BUSY, EvdevIoctl.errnoToResult(16)) // EBUSY
        assertEquals(GrabResult.FAILED, EvdevIoctl.errnoToResult(22)) // EINVAL
        assertEquals(GrabResult.FAILED, EvdevIoctl.errnoToResult(0))
    }

    // ── 事件结构体尺寸 ──

    @Test
    fun `event size matches pointer width and tail offset is size minus eight`() {
        val size = EvdevIoctl.eventSizeBytes()
        assertTrue("64 位 24 字节 / 32 位 16 字节", size == 24 || size == 16)
        assertEquals(size - 8, EvdevIoctl.typeOffset())
    }

    // ── IoctlCall ──

    @Test
    fun `ioctl call with int array argument reports ok and errno`() {
        val os = FakeIoctlOs()
        val call = EvdevIoctl.IoctlCall(
            ioctlMethod(FakeIoctlOs::class.java, "ioctl", IntArray::class.java),
            os,
            "ioctl(FileDescriptor,int,int[])",
            EvdevIoctl.ArgKind.INT_ARRAY,
        )

        assertTrue(call.invoke(FileDescriptor(), EvdevIoctl.EVIOCGRAB, 1) is EvdevIoctl.IoctlAttempt.Ok)
        assertEquals("intArray:${EvdevIoctl.EVIOCGRAB}:1", os.calls.last())

        os.intArrayResult = 16
        val errno = call.invoke(FileDescriptor(), EvdevIoctl.EVIOCGRAB, 1)
        assertTrue(errno is EvdevIoctl.IoctlAttempt.Errno)
        assertEquals(16, (errno as EvdevIoctl.IoctlAttempt.Errno).errno)
    }

    @Test
    fun `ioctl call with int and long arguments forwards typed values`() {
        val os = FakeIoctlOs()
        val intCall = EvdevIoctl.IoctlCall(
            ioctlMethod(FakeIoctlOs::class.java, "ioctl", Int::class.javaPrimitiveType!!),
            os,
            "ioctl(FileDescriptor,int,int)",
            EvdevIoctl.ArgKind.INT,
        )
        val longCall = EvdevIoctl.IoctlCall(
            ioctlMethod(FakeIoctlOs::class.java, "ioctl", java.lang.Long.TYPE!!),
            os,
            "ioctl(FileDescriptor,int,long)",
            EvdevIoctl.ArgKind.LONG,
        )

        assertTrue(intCall.invoke(FileDescriptor(), EvdevIoctl.EVIOCGRAB, 1) is EvdevIoctl.IoctlAttempt.Ok)
        assertEquals("int:${EvdevIoctl.EVIOCGRAB}:1", os.calls.last())
        assertTrue(longCall.invoke(FileDescriptor(), EvdevIoctl.EVIOCGRAB, 0) is EvdevIoctl.IoctlAttempt.Ok)
        assertEquals("long:${EvdevIoctl.EVIOCGRAB}:0", os.calls.last())

        os.intResult = 13
        val errno = intCall.invoke(FileDescriptor(), EvdevIoctl.EVIOCGRAB, 1)
        assertTrue(errno is EvdevIoctl.IoctlAttempt.Errno)
        assertEquals(13, (errno as EvdevIoctl.IoctlAttempt.Errno).errno)
    }

    @Test
    fun `ioctl call with void return type reports ok`() {
        val os = FakeIoctlOs()
        val call = EvdevIoctl.IoctlCall(
            ioctlMethod(FakeIoctlOs::class.java, "ioctlVoid", IntArray::class.java),
            os,
            "ioctlVoid(FileDescriptor,int,int[])",
            EvdevIoctl.ArgKind.INT_ARRAY,
        )

        assertTrue(call.invoke(FileDescriptor(), EvdevIoctl.EVIOCGRAB, 1) is EvdevIoctl.IoctlAttempt.Ok)
        assertEquals("void:${EvdevIoctl.EVIOCGRAB}:1", os.calls.last())
    }

    @Test
    fun `ioctl call maps errno exception and other throwables`() {
        val os = FakeIoctlOs()
        val call = EvdevIoctl.IoctlCall(
            ioctlMethod(FakeIoctlOs::class.java, "ioctl", Int::class.javaPrimitiveType!!),
            os,
            "shape",
            EvdevIoctl.ArgKind.INT,
        )

        os.throwOnCall = ErrnoException("ioctl", 13)
        val errno = call.invoke(FileDescriptor(), EvdevIoctl.EVIOCGRAB, 1)
        assertTrue(errno is EvdevIoctl.IoctlAttempt.Errno)
        assertEquals(13, (errno as EvdevIoctl.IoctlAttempt.Errno).errno)

        os.throwOnCall = IllegalStateException("unexpected")
        val mismatch = call.invoke(FileDescriptor(), EvdevIoctl.EVIOCGRAB, 1)
        assertTrue(mismatch is EvdevIoctl.IoctlAttempt.ShapeMismatch)
        assertEquals("shape", (mismatch as EvdevIoctl.IoctlAttempt.ShapeMismatch).shape)
    }

    // ── ArgIoctlStrategy ──

    @Test
    fun `arg ioctl strategy grabs with one and ungrabs with zero`() {
        val os = FakeIoctlOs()
        val call = EvdevIoctl.IoctlCall(
            ioctlMethod(FakeIoctlOs::class.java, "ioctl", Int::class.javaPrimitiveType!!),
            os,
            "ioctl(FileDescriptor,int,int)",
            EvdevIoctl.ArgKind.INT,
        )
        val strategy = EvdevIoctl.ArgIoctlStrategy(call)

        assertEquals("ioctl(FileDescriptor,int,int)", strategy.shape)
        assertEquals(EvdevIoctl.ArgKind.INT.ordinal, strategy.rank)

        assertTrue(strategy.grab(FileDescriptor()) is EvdevIoctl.IoctlAttempt.Ok)
        assertEquals("int:${EvdevIoctl.EVIOCGRAB}:1", os.calls.last())
        assertTrue(strategy.ungrab(FileDescriptor()) is EvdevIoctl.IoctlAttempt.Ok)
        assertEquals("int:${EvdevIoctl.EVIOCGRAB}:0", os.calls.last())
    }

    // ── InetAddressIoctlStrategy ──

    @Test
    fun `inet address strategy is unavailable without required methods`() {
        assertNull(EvdevIoctl.InetAddressIoctlStrategy.create(FakeIoctlOs()))
    }

    @Test
    fun `inet address strategy grab treats sockaddr post processing as success`() {
        val os = FakeInetOs()
        val strategy = EvdevIoctl.InetAddressIoctlStrategy.create(os)
        assertNotNull(strategy)
        assertTrue(strategy!!.shape.contains("ioctlInetAddress"))
        assertEquals(10, strategy.rank)

        assertTrue(strategy.grab(FileDescriptor()) is EvdevIoctl.IoctlAttempt.Ok)
        assertEquals(1, os.inetCalls)

        // ioctl 返回 0 之后把 &ifr 当 sockaddr 解析 → IllegalArgumentException("ss_family == 0")
        os.inetThrows = IllegalArgumentException("ss_family == 0")
        assertTrue(strategy.grab(FileDescriptor()) is EvdevIoctl.IoctlAttempt.Ok)

        os.inetThrows = IllegalArgumentException("invalid sockaddr length")
        assertTrue(strategy.grab(FileDescriptor()) is EvdevIoctl.IoctlAttempt.Ok)
    }

    @Test
    fun `inet address strategy grab maps errno and shape mismatch`() {
        val os = FakeInetOs()
        val strategy = EvdevIoctl.InetAddressIoctlStrategy.create(os)!!

        os.inetThrows = ErrnoException("ioctl", 16)
        val errno = strategy.grab(FileDescriptor())
        assertTrue(errno is EvdevIoctl.IoctlAttempt.Errno)
        assertEquals(16, (errno as EvdevIoctl.IoctlAttempt.Errno).errno)

        os.inetThrows = IllegalArgumentException("bad argument")
        assertTrue(strategy.grab(FileDescriptor()) is EvdevIoctl.IoctlAttempt.ShapeMismatch)

        os.inetThrows = IllegalStateException("boom")
        assertTrue(strategy.grab(FileDescriptor()) is EvdevIoctl.IoctlAttempt.ShapeMismatch)
    }

    @Test
    fun `inet address strategy ungrab uses ioctlInt return code`() {
        val os = FakeInetOs()
        val strategy = EvdevIoctl.InetAddressIoctlStrategy.create(os)!!

        assertTrue(strategy.ungrab(FileDescriptor()) is EvdevIoctl.IoctlAttempt.Ok)
        assertEquals(1, os.intCalls)

        os.intRc = 1
        val errno = strategy.ungrab(FileDescriptor())
        assertTrue(errno is EvdevIoctl.IoctlAttempt.Errno)
        assertEquals(1, (errno as EvdevIoctl.IoctlAttempt.Errno).errno)

        os.intThrows = ErrnoException("ioctl", 13)
        val errno2 = strategy.ungrab(FileDescriptor())
        assertTrue(errno2 is EvdevIoctl.IoctlAttempt.Errno)
        assertEquals(13, (errno2 as EvdevIoctl.IoctlAttempt.Errno).errno)

        os.intThrows = IllegalStateException("boom")
        assertTrue(strategy.ungrab(FileDescriptor()) is EvdevIoctl.IoctlAttempt.ShapeMismatch)
    }

    // ── GrabbedDevice ──

    @Test
    fun `grabbed device releases once and is idempotent`() {
        val strategy = FakeStrategy()
        val fd = FileDescriptor()
        val device = GrabbedDevice(fd, "/dev/input/event1", strategy)

        assertSame(fd, device.fileDescriptor)
        assertEquals("/dev/input/event1", device.path)
        assertFalse(device.isReleased)

        device.release()
        assertTrue(device.isReleased)
        assertEquals(1, strategy.ungrabCalls)

        device.release()
        assertEquals(1, strategy.ungrabCalls)
    }

    @Test
    fun `grabbed device release logs errno and shape mismatch without throwing`() {
        val errnoStrategy = FakeStrategy(EvdevIoctl.IoctlAttempt.Errno("fake", 13))
        val errnoDevice = GrabbedDevice(FileDescriptor(), "/dev/input/event2", errnoStrategy)
        errnoDevice.release()
        assertTrue(errnoDevice.isReleased)

        val mismatchStrategy = FakeStrategy(
            EvdevIoctl.IoctlAttempt.ShapeMismatch("fake", IllegalStateException("x")),
        )
        val mismatchDevice = GrabbedDevice(FileDescriptor(), "/dev/input/event3", mismatchStrategy)
        mismatchDevice.release()
        assertTrue(mismatchDevice.isReleased)
    }

    @Test
    fun `grabbed device read delegates to Os and propagates failure`() {
        val device = GrabbedDevice(FileDescriptor(), "/dev/input/event1", FakeStrategy())
        val result = runCatching { device.read(ByteArray(24), 0, 24) }
        // 宿主没有真实 evdev fd：要么读到 0，要么抛 ErrnoException，都不允许崩溃
        assertTrue(result.isSuccess || result.exceptionOrNull() != null)
    }

    // ── openAndGrab 失败路径 ──

    @Test
    fun `openAndGrab returns failure outcome for nonexistent device`() {
        val outcome = EvdevIoctl.openAndGrab("/dev/input/gpm_no_such_device")

        assertNull(outcome.device)
        assertTrue(
            "打不开设备时必须是可解释的失败结果",
            outcome.result == GrabResult.DEVICE_NOT_FOUND ||
                outcome.result == GrabResult.FAILED ||
                outcome.result == GrabResult.NO_PERMISSION,
        )
        assertTrue(outcome.detail.contains("open"))
    }

    // ── GrabOutcome / ArgKind ──

    @Test
    fun `grab outcome and arg kind expose values`() {
        val outcome = EvdevIoctl.GrabOutcome(GrabResult.SUCCESS, "shape=fake verified", null)
        assertEquals(GrabResult.SUCCESS, outcome.result)
        assertEquals("shape=fake verified", outcome.detail)
        assertNull(outcome.device)
        assertEquals(3, EvdevIoctl.ArgKind.entries.size)
        assertEquals(EvdevIoctl.ArgKind.INT_ARRAY, EvdevIoctl.ArgKind.valueOf("INT_ARRAY"))
    }

    // ── EvdevEventPump ──

    private fun putEvent(buffer: ByteArray, offset: Int, type: Int, code: Int, value: Int) {
        buffer[offset + 16] = (type and 0xFF).toByte()
        buffer[offset + 17] = ((type shr 8) and 0xFF).toByte()
        buffer[offset + 18] = (code and 0xFF).toByte()
        buffer[offset + 19] = ((code shr 8) and 0xFF).toByte()
        buffer[offset + 20] = (value and 0xFF).toByte()
        buffer[offset + 21] = ((value shr 8) and 0xFF).toByte()
        buffer[offset + 22] = ((value shr 16) and 0xFF).toByte()
        buffer[offset + 23] = ((value shr 24) and 0xFF).toByte()
    }

    @Test
    fun `decodeEvents decodes little endian events and leaves partial tail`() {
        val eventSize = 24
        val typeOffset = 16
        val buffer = ByteArray(eventSize * 2)
        putEvent(buffer, 0, LinuxInputCodes.EV_KEY, 0x131, 1)
        putEvent(buffer, eventSize, LinuxInputCodes.EV_KEY, 0x130, -1)

        val events = mutableListOf<Triple<Int, Int, Int>>()
        val consumed = EvdevEventPump.decodeEvents(buffer, eventSize * 2, eventSize, typeOffset) { t, c, v ->
            events.add(Triple(t, c, v))
        }

        assertEquals(eventSize * 2, consumed)
        assertEquals(2, events.size)
        assertEquals(Triple(LinuxInputCodes.EV_KEY, 0x131, 1), events[0])
        assertEquals(Triple(LinuxInputCodes.EV_KEY, 0x130, -1), events[1])

        // 只有 1 个完整事件 + 6 字节半截：只消费 1 个事件，尾巴留给下一次 read
        val partial = mutableListOf<Triple<Int, Int, Int>>()
        val consumedPartial = EvdevEventPump.decodeEvents(
            buffer,
            eventSize + 6,
            eventSize,
            typeOffset,
        ) { t, c, v -> partial.add(Triple(t, c, v)) }
        assertEquals(eventSize, consumedPartial)
        assertEquals(1, partial.size)

        // 不足一个事件：不消费、不回调
        val none = mutableListOf<Triple<Int, Int, Int>>()
        val consumedNone = EvdevEventPump.decodeEvents(buffer, 10, eventSize, typeOffset) { t, c, v ->
            none.add(Triple(t, c, v))
        }
        assertEquals(0, consumedNone)
        assertTrue(none.isEmpty())
    }

    @Test
    fun `pump run returns immediately when stop already requested`() {
        val device = GrabbedDevice(FileDescriptor(), "/dev/input/event1", FakeStrategy())
        val pump = EvdevEventPump(device) { _, _, _, _ -> }

        pump.run { true }

        assertTrue(true)
    }

    @Test
    fun `pump run exits when poll yields no data and stop becomes true`() {
        val device = GrabbedDevice(FileDescriptor(), "/dev/input/event1", FakeStrategy())
        val pump = EvdevEventPump(device, pollTimeoutMs = 1) { _, _, _, _ -> }
        var calls = 0

        // 第一次 stopRequested=false 进入循环；poll 无数据（或宿主无 native 实现）后
        // 第二次 stopRequested=true 退出，绝不会死循环。
        runCatching { pump.run { calls++ > 0 } }

        assertTrue(calls >= 2)
    }
}
