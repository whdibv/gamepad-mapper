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
 * 帧协议的**字节级**契约测试（T3 独立验收）。
 *
 * 与 `RawEventFrameTest` 的分工：那边测「写进去再读出来相等」，这边测
 * **每个字节落在哪**。原因是这条通道跨进程（root helper ↔ App），
 * 两端用的是各自编译的同一份 Kotlin 代码，一旦有人改了字段顺序/端序，
 * 往返测试仍会自洽通过，但真实链路上的事件会整体错位（现象：grab 成功但按键全乱）。
 * 只有钉死字节布局才防得住。
 */
class RawEventFrameWireTest {

    private fun encode(block: (DataOutputStream) -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        block(out)
        out.flush()
        return bytes.toByteArray()
    }

    private fun decode(bytes: ByteArray): DataInputStream =
        DataInputStream(ByteArrayInputStream(bytes))

    @Test
    fun `key frame bytes are laid out exactly as documented`() {
        // [0x01][evType int32][evCode int32][evValue int32][uptime int64]，全大端
        val bytes = encode {
            RawEventFrame.writeKey(it, evType = 1, evCode = 0x13C, evValue = 1, uptimeMs = 0x0102030405060708L)
        }

        assertEquals(21, bytes.size)
        assertEquals(0x01, bytes[0].toInt())
        // evType = 1
        assertEquals(listOf<Byte>(0, 0, 0, 1), bytes.slice(1..4))
        // evCode = 0x13C
        assertEquals(listOf<Byte>(0, 0, 1, 0x3C), bytes.slice(5..8))
        // evValue = 1
        assertEquals(listOf<Byte>(0, 0, 0, 1), bytes.slice(9..12))
        // uptime 大端 i64 —— 逐字节钉死，端序写反会立刻变红
        assertEquals(
            listOf<Byte>(1, 2, 3, 4, 5, 6, 7, 8),
            bytes.slice(13..20),
        )
    }

    @Test
    fun `state frame bytes are laid out exactly as documented`() {
        val bytes = encode {
            RawEventFrame.writeState(it, state = RawEventFrame.STATE_FAILED, code = GrabResult.BUSY.code)
        }
        assertEquals(3, bytes.size)
        assertEquals(RawEventFrame.MSG_STATE, bytes[0].toInt())
        assertEquals(RawEventFrame.STATE_FAILED, bytes[1].toInt())
        assertEquals(GrabResult.BUSY.code, bytes[2].toInt())
    }

    @Test
    fun `state frame defaults the code byte to zero`() {
        val bytes = encode { RawEventFrame.writeState(it, RawEventFrame.STATE_RELEASED) }
        assertEquals(3, bytes.size)
        assertEquals(0, bytes[2].toInt())
    }

    @Test
    fun `uptime survives a full int64 range round trip`() {
        for (uptime in listOf(0L, 1L, 0x7FFFFFFF_FFFFFFFFL, -1L, Long.MIN_VALUE)) {
            val bytes = encode { RawEventFrame.writeKey(it, 1, 0xAC, 1, uptime) }
            val frame = RawEventFrame.read(decode(bytes)) as RawEventFrame.Frame.Key
            assertEquals("uptime=$uptime", uptime, frame.uptimeMs)
        }
    }

    @Test
    fun `negative evCode and evValue round trip`() {
        // EV_ABS 的轴值有负数；evCode 理论上非负，但协议是 int32，不该因符号炸掉
        val bytes = encode { RawEventFrame.writeKey(it, evType = 3, evCode = -1, evValue = Int.MIN_VALUE, uptimeMs = 5) }
        val frame = RawEventFrame.read(decode(bytes)) as RawEventFrame.Frame.Key
        assertEquals(3, frame.evType)
        assertEquals(-1, frame.evCode)
        assertEquals(Int.MIN_VALUE, frame.evValue)
    }

    @Test
    fun `truncated key frame always throws EOFException`() {
        // 收到半帧（对端被杀 / socket 提前关闭）必须抛 EOF，绝不能返回一条残缺事件
        val full = encode { RawEventFrame.writeKey(it, 1, 0xAC, 1, 42L) }
        for (cut in 1..20) {
            val truncated = full.copyOf(cut)
            try {
                RawEventFrame.read(decode(truncated))
                throw AssertionError("截断到 $cut 字节竟然没有抛 EOFException")
            } catch (expected: EOFException) {
                // 期望路径
            }
        }
    }

    @Test
    fun `truncated state frame always throws EOFException`() {
        val full = encode { RawEventFrame.writeState(it, RawEventFrame.STATE_GRABBED, 0) }
        for (cut in 1..2) {
            try {
                RawEventFrame.read(decode(full.copyOf(cut)))
                throw AssertionError("截断到 $cut 字节竟然没有抛 EOFException")
            } catch (expected: EOFException) {
                // 期望路径
            }
        }
    }

    @Test
    fun `unknown frame type returns null for both plausible garbage bytes`() {
        assertNull(RawEventFrame.read(decode(byteArrayOf(0x00))))
        assertNull(RawEventFrame.read(decode(byteArrayOf(0x7F))))
        assertNull(RawEventFrame.read(decode(byteArrayOf(0xFF.toByte()))))
    }

    @Test
    fun `unknown frame type consumes exactly one byte`() {
        // 契约：定长帧无法跳过未知类型，因此实现只吃掉类型字节并返回 null，
        // 由调用方判定「流已失步」后断开重连。这条测试把这个契约钉住，
        // 防止有人把它改成「静默跳过 N 字节」而引入更难查的错位。
        val bytes = byteArrayOf(0x7F) + encode {
            RawEventFrame.writeKey(it, 1, 0x130, 1, 7L)
        }
        val input = decode(bytes)
        assertNull(RawEventFrame.read(input))
        val next = RawEventFrame.read(input) as RawEventFrame.Frame.Key
        assertEquals(0x130, next.evCode)
        assertEquals(7L, next.uptimeMs)
    }

    @Test
    fun `state and key frames decode in strict order`() {
        val bytes = encode { out ->
            RawEventFrame.writeState(out, RawEventFrame.STATE_GRABBED, GrabResult.SUCCESS.code)
            RawEventFrame.writeKey(out, 1, 0x13C, 1, 100L)
            RawEventFrame.writeKey(out, 1, 0x13C, 0, 180L)
            RawEventFrame.writeState(out, RawEventFrame.STATE_RELEASED, 0)
        }
        val input = decode(bytes)

        val grabbed = RawEventFrame.read(input) as RawEventFrame.Frame.State
        assertEquals(RawEventFrame.STATE_GRABBED, grabbed.state)
        assertEquals(GrabResult.SUCCESS.code, grabbed.code)

        val down = RawEventFrame.read(input) as RawEventFrame.Frame.Key
        assertEquals(1, down.evValue)
        assertEquals(100L, down.uptimeMs)

        val up = RawEventFrame.read(input) as RawEventFrame.Frame.Key
        assertEquals(0, up.evValue)
        assertEquals(180L, up.uptimeMs)

        val released = RawEventFrame.read(input) as RawEventFrame.Frame.State
        assertEquals(RawEventFrame.STATE_RELEASED, released.state)
        assertTrue("读完之后流必须干净结束", input.available() == 0)
    }

    @Test
    fun `frame sizes are consistent with the constants`() {
        assertEquals(
            RawEventFrame.KEY_FRAME_SIZE,
            encode { RawEventFrame.writeKey(it, 1, 1, 1, 1L) }.size,
        )
        assertEquals(
            RawEventFrame.STATE_FRAME_SIZE,
            encode { RawEventFrame.writeState(it, 1, 1) }.size,
        )
    }
}
