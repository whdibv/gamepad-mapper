package icu.wldwz.gamepadmapper.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/**
 * 独占事件通道帧编解码测试（T3 T01 验收）。
 *
 * 定长帧是 root 常驻进程与 App 之间的二进制契约，一旦错位，
 * 现象是「grab 成功但按键全是乱的」——所以往返、长度、截断三种情况都要覆盖。
 */
class RawEventFrameTest {

    private fun writer(): Pair<ByteArrayOutputStream, DataOutputStream> {
        val bytes = ByteArrayOutputStream()
        return bytes to DataOutputStream(bytes)
    }

    private fun reader(bytes: ByteArray): DataInputStream =
        DataInputStream(ByteArrayInputStream(bytes))

    @Test
    fun `key frame is exactly 21 bytes`() {
        val (bytes, out) = writer()
        RawEventFrame.writeKey(out, evType = 1, evCode = 0xAC, evValue = 1, uptimeMs = 123456789L)
        out.flush()
        assertEquals(RawEventFrame.KEY_FRAME_SIZE, bytes.size())
    }

    @Test
    fun `state frame is exactly 3 bytes`() {
        val (bytes, out) = writer()
        RawEventFrame.writeState(out, RawEventFrame.STATE_GRABBED, GrabResult.SUCCESS.code)
        out.flush()
        assertEquals(RawEventFrame.STATE_FRAME_SIZE, bytes.size())
    }

    @Test
    fun `key frame round trips`() {
        val (bytes, out) = writer()
        RawEventFrame.writeKey(out, 1, 0x13C, 1, 987654321L)
        out.flush()

        val frame = RawEventFrame.read(reader(bytes.toByteArray()))
        assertTrue(frame is RawEventFrame.Frame.Key)
        val key = frame as RawEventFrame.Frame.Key
        assertEquals(1, key.evType)
        assertEquals(0x13C, key.evCode)
        assertEquals(1, key.evValue)
        assertEquals(987654321L, key.uptimeMs)
    }

    @Test
    fun `state frame round trips`() {
        val (bytes, out) = writer()
        RawEventFrame.writeState(out, RawEventFrame.STATE_RELEASED, 0)
        out.flush()

        val frame = RawEventFrame.read(reader(bytes.toByteArray()))
        assertTrue(frame is RawEventFrame.Frame.State)
        val state = frame as RawEventFrame.Frame.State
        assertEquals(RawEventFrame.STATE_RELEASED, state.state)
        assertEquals(0, state.code)
    }

    @Test
    fun `negative evValue and large uptime survive round trip`() {
        val (bytes, out) = writer()
        // 摇杆轴上报有符号值，必须能往返（这里用 EV_ABS + 负值）
        RawEventFrame.writeKey(out, 3, 0x00, -255, Long.MAX_VALUE)
        out.flush()

        val key = RawEventFrame.read(reader(bytes.toByteArray())) as RawEventFrame.Frame.Key
        assertEquals(3, key.evType)
        assertEquals(0, key.evCode)
        assertEquals(-255, key.evValue)
        assertEquals(Long.MAX_VALUE, key.uptimeMs)
    }

    @Test
    fun `multiple frames decode in order`() {
        val (bytes, out) = writer()
        RawEventFrame.writeState(out, RawEventFrame.STATE_GRABBED, GrabResult.SUCCESS.code)
        RawEventFrame.writeKey(out, 1, 0x130, 1, 1L)
        RawEventFrame.writeKey(out, 0, 0, 0, 2L)
        out.flush()

        val input = reader(bytes.toByteArray())
        assertTrue(RawEventFrame.read(input) is RawEventFrame.Frame.State)
        assertEquals(0x130, (RawEventFrame.read(input) as RawEventFrame.Frame.Key).evCode)
        assertEquals(0, (RawEventFrame.read(input) as RawEventFrame.Frame.Key).evType)
    }

    @Test(expected = EOFException::class)
    fun `empty stream throws EOFException`() {
        RawEventFrame.read(reader(ByteArray(0)))
    }

    @Test(expected = EOFException::class)
    fun `truncated key frame throws EOFException`() {
        val (bytes, out) = writer()
        RawEventFrame.writeKey(out, 1, 0xAC, 1, 42L)
        out.flush()
        val full = bytes.toByteArray()
        // 砍掉尾部 4 字节 → 帧不完整，必须抛 EOF 而不是返回半条事件
        RawEventFrame.read(reader(full.copyOf(full.size - 4)))
    }

    @Test
    fun `unknown frame type returns null so caller can drop the stream`() {
        // 定长帧无法跳过未知类型，返回 null 表示「流已失步」，调用方必须断开重连
        assertNull(RawEventFrame.read(reader(byteArrayOf(0x7F))))
    }

    @Test
    fun `message type constants are distinct`() {
        assertTrue(RawEventFrame.MSG_KEY != RawEventFrame.MSG_STATE)
        assertEquals(1, RawEventFrame.MSG_KEY)
        assertEquals(2, RawEventFrame.MSG_STATE)
    }
}
