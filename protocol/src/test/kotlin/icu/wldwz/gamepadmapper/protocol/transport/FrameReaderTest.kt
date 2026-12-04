package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.KeyPayload
import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import icu.wldwz.gamepadmapper.protocol.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * 分帧器测试 —— T4 最容易写错、也最容易"看起来过了其实没测到"的地方。
 *
 * 每条用例都**真的**构造出对应的字节流形态：
 * - 半包：用 [OneByteAtATimeInputStream] 把流切成每次 1 字节；
 * - 粘包：把多条消息拼成一个 byte[] 一次喂进去；
 * - 垃圾前缀：在真消息前面塞不含 magic 的噪声；
 * - 超长 payload：手工拼一个 len=10000 的帧头。
 */
class FrameReaderTest {

    private fun keyMessage(seq: Int, keyCode: Int = 0x131, down: Boolean = true) =
        Message(MsgType.KEY, seq, KeyPayload(keyCode, down).toBytes())

    private fun drain(reader: FrameReader): List<Message> {
        val out = mutableListOf<Message>()
        while (true) {
            val message = reader.readMessage() ?: break
            out += message
        }
        return out
    }

    // ---------------------------------------------------------------- 半包 / 粘包

    @Test
    fun `逐字节喂 5 条消息仍能全部解出且顺序不变`() {
        val expected = (1..5).map { keyMessage(it, 0x130 + it, it % 2 == 0) }
        val stream = expected.fold(ByteArray(0)) { acc, m -> acc + m.encode() }

        val reader = FrameReader(OneByteAtATimeInputStream(ByteArrayInputStream(stream)))

        assertEquals(expected, drain(reader))
    }

    @Test
    fun `一次喂入 20 条消息（粘包）逐条解出`() {
        val expected = (1..20).map { keyMessage(it) }
        val stream = expected.fold(ByteArray(0)) { acc, m -> acc + m.encode() }

        val reader = FrameReader(ByteArrayInputStream(stream))

        assertEquals(expected, drain(reader))
    }

    @Test
    fun `粘包时缓冲区里没有多余消费`() {
        val a = keyMessage(1)
        val b = keyMessage(2)
        val stream = a.encode() + b.encode()
        val reader = FrameReader(ByteArrayInputStream(stream))

        assertEquals(a, reader.readMessage())
        assertEquals(
            "第一条解完后，第二条的字节必须还在缓冲区里，不能被丢弃",
            b.encode().size,
            reader.bufferedBytes,
        )
        assertEquals(b, reader.readMessage())
        assertNull(reader.readMessage())
    }

    @Test
    fun `半包中途 EOF 判协议错误而不是静默丢帧`() {
        val encoded = keyMessage(1).encode()
        // 只给帧头和一部分 payload，然后流结束
        val truncated = encoded.copyOfRange(0, encoded.size - 2)
        val reader = FrameReader(ByteArrayInputStream(truncated))

        try {
            reader.readMessage()
            fail("截断的帧必须报错，不能返回 null 冒充'流正常结束'")
        } catch (e: ProtocolException) {
            assertTrue("错误信息要能定位问题：${e.message}", e.message!!.contains("不完整"))
        }
    }

    @Test
    fun `帧头都不完整就 EOF 判协议错误`() {
        val reader = FrameReader(ByteArrayInputStream(byteArrayOf(0x47, 0x50, 0x01)))
        try {
            reader.readMessage()
            fail("残留 3 字节帧头必须报错")
        } catch (e: ProtocolException) {
            assertTrue(e.message!!.contains("帧头"))
        }
    }

    @Test
    fun `空流返回 null`() {
        assertNull(FrameReader(ByteArrayInputStream(ByteArray(0))).readMessage())
    }

    // ---------------------------------------------------------------- 垃圾前缀

    @Test
    fun `垃圾前缀被逐字节跳过并解出后面的真消息`() {
        // 故意在垃圾里放一个 0x47（magic 首字节），验证是"逐字节滑动"而不是"见到 0x47 就当真"
        val garbage = byteArrayOf(0x00, 0x47, 0x11, 0x22, 0x33, 0x47, 0x44)
        val expected = keyMessage(7)
        val reader = FrameReader(ByteArrayInputStream(garbage + expected.encode()))

        assertEquals(expected, reader.readMessage())
    }

    @Test
    fun `垃圾前缀 + 逐字节喂仍能重同步`() {
        val garbage = byteArrayOf(0x47, 0x47, 0x47, 0x00, 0x01)
        val expected = keyMessage(9)
        val stream = garbage + expected.encode()
        val reader = FrameReader(OneByteAtATimeInputStream(ByteArrayInputStream(stream)))

        assertEquals(expected, reader.readMessage())
    }

    // ---------------------------------------------------------------- 非法帧

    @Test
    fun `payload 超长直接判协议错误防 OOM`() {
        // 手工拼帧头：magic + version + type=KEY + seq=1 + len=10000
        val header = byteArrayOf(
            0x47, 0x50, Protocol.VERSION.toByte(), MsgType.KEY.code,
            0x00, 0x00, 0x00, 0x01,
            0x27.toByte(), 0x10.toByte(),
        )
        val reader = FrameReader(ByteArrayInputStream(header), maxPayloadBytes = 4096)
        try {
            reader.readMessage()
            fail("len=10000 超过上限 4096，必须拒绝")
        } catch (e: ProtocolException) {
            assertTrue("错误信息应指出超限：${e.message}", e.message!!.contains("超过上限"))
        }
    }

    @Test
    fun `payload 超长时不会先分配内存`() {
        // 帧头声称 60000 字节，实际一个 payload 字节都不给：
        // 若实现是"先读够再说"，这里会阻塞或 OOM；正确实现是立刻抛错
        val header = byteArrayOf(
            0x47, 0x50, Protocol.VERSION.toByte(), MsgType.KEY.code,
            0x00, 0x00, 0x00, 0x01,
            0xEA.toByte(), 0x60.toByte(), // 60000
        )
        val reader = FrameReader(ByteArrayInputStream(header), maxPayloadBytes = 1024)
        try {
            reader.readMessage()
            fail("应在读 payload 之前就拒绝")
        } catch (e: ProtocolException) {
            assertTrue(e.message!!.contains("超过上限"))
        }
    }

    @Test
    fun `CRC 被破坏判协议错误`() {
        val encoded = keyMessage(3).encode()
        encoded[Message.HEADER_SIZE] = (encoded[Message.HEADER_SIZE].toInt() + 1).toByte()
        val reader = FrameReader(ByteArrayInputStream(encoded))
        try {
            reader.readMessage()
            fail("CRC 不对必须报错")
        } catch (e: ProtocolException) {
            assertTrue("错误信息应指出 CRC：${e.message}", e.message!!.contains("CRC"))
        }
    }

    @Test
    fun `帧版本不匹配判协议错误`() {
        val encoded = keyMessage(4).encode()
        encoded[2] = (Protocol.VERSION + 1).toByte()
        val reader = FrameReader(ByteArrayInputStream(encoded))
        try {
            reader.readMessage()
            fail("版本不匹配必须报错，不能静默降级")
        } catch (e: ProtocolException) {
            assertTrue(e.message!!.contains("版本"))
        }
    }

    @Test
    fun `未知消息类型判协议错误`() {
        val encoded = keyMessage(5).encode()
        encoded[3] = 0x7F
        val reader = FrameReader(ByteArrayInputStream(encoded))
        try {
            reader.readMessage()
            fail("未知类型必须报错")
        } catch (e: ProtocolException) {
            assertTrue(e.message!!.contains("未知消息类型"))
        }
    }

    // ---------------------------------------------------------------- 其它

    @Test
    fun `空 payload 的帧（心跳）也能解出`() {
        val heartbeat = Message(MsgType.HEARTBEAT, 11)
        val reader = FrameReader(ByteArrayInputStream(heartbeat.encode()))
        val decoded = reader.readMessage()
        assertNotNull(decoded)
        assertEquals(MsgType.HEARTBEAT, decoded!!.type)
        assertArrayEquals(ByteArray(0), decoded.payload)
    }

    @Test
    fun `大小混合的帧连续解出`() {
        val touch = Message(
            MsgType.TOUCH,
            1,
            icu.wldwz.gamepadmapper.protocol.TouchPayload(0, 12.5f, 33.25f).toBytes(),
        )
        val stream = touch.encode() + Message(MsgType.HEARTBEAT, 2).encode() + keyMessage(3).encode()
        val reader = FrameReader(OneByteAtATimeInputStream(ByteArrayInputStream(stream)))

        val out = drain(reader)
        assertEquals(3, out.size)
        assertEquals(MsgType.TOUCH, out[0].type)
        assertEquals(MsgType.HEARTBEAT, out[1].type)
        assertEquals(MsgType.KEY, out[2].type)
    }
}
