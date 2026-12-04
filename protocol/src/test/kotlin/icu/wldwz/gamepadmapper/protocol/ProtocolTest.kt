package icu.wldwz.gamepadmapper.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ProtocolTest {

    @Test
    fun `key payload round trip`() {
        val original = Message(MsgType.KEY, seq = 42, payload = KeyPayload(0x131, true).toBytes())
        val decoded = Message.decode(original.encode())

        assertNotNull(decoded)
        assertEquals(MsgType.KEY, decoded!!.type)
        assertEquals(42, decoded.seq)

        val kp = KeyPayload.fromBytes(decoded.payload)
        assertEquals(0x131, kp!!.keyCode)
        assertEquals(true, kp.isDown)
    }

    @Test
    fun `touch payload round trip`() {
        val original = Message(MsgType.TOUCH, seq = 7, payload = TouchPayload(0, 123.5f, 456.25f).toBytes())
        val decoded = Message.decode(original.encode())

        val tp = TouchPayload.fromBytes(decoded!!.payload)!!
        assertEquals(0, tp.action)
        assertEquals(123.5f, tp.x, 0.001f)
        assertEquals(456.25f, tp.y, 0.001f)
    }

    @Test
    fun `empty payload round trip`() {
        val original = Message(MsgType.HEARTBEAT, seq = 1)
        val decoded = Message.decode(original.encode())

        assertEquals(MsgType.HEARTBEAT, decoded!!.type)
        assertEquals(0, decoded.payload.size)
    }

    @Test
    fun `decode returns null on truncated buffer`() {
        val encoded = Message(MsgType.KEY, 1, KeyPayload(0x131, true).toBytes()).encode()
        assertNull(Message.decode(encoded.copyOfRange(0, 5)))
        assertNull(Message.decode(encoded.copyOfRange(0, encoded.size - 1)))
    }

    @Test
    fun `decode returns null on bad magic`() {
        val encoded = Message(MsgType.KEY, 1).encode()
        encoded[0] = 0x00
        assertNull(Message.decode(encoded))
    }

    @Test
    fun `decode returns null on corrupted payload`() {
        val encoded = Message(MsgType.KEY, 1, KeyPayload(0x131, true).toBytes()).encode()
        encoded[Message.HEADER_SIZE] = (encoded[Message.HEADER_SIZE] + 1).toByte()
        assertNull(Message.decode(encoded))
    }

    @Test
    fun `decode returns null on unknown type`() {
        val encoded = Message(MsgType.KEY, 1).encode()
        encoded[3] = 0x7F
        assertNull(Message.decode(encoded))
    }

    @Test
    fun `decode at offset works for stream splitting`() {
        val a = Message(MsgType.KEY, 1, KeyPayload(0x131, true).toBytes()).encode()
        val b = Message(MsgType.KEY, 2, KeyPayload(0x134, false).toBytes()).encode()
        val stream = a + b

        val first = Message.decode(stream, 0)!!
        val second = Message.decode(stream, a.size)!!

        assertEquals(1, first.seq)
        assertEquals(2, second.seq)
        assertEquals(0x134, KeyPayload.fromBytes(second.payload)!!.keyCode)
    }

    @Test
    fun `crc8 is stable`() {
        assertEquals(Message.crc8(byteArrayOf()), 0)
        val a = Message.crc8(byteArrayOf(1, 2, 3))
        val b = Message.crc8(byteArrayOf(1, 2, 3))
        assertEquals(a, b)
    }

    @Test
    fun `key payload rejects short buffer`() {
        assertNull(KeyPayload.fromBytes(byteArrayOf(1, 2)))
    }

    @Test
    fun `touch payload rejects short buffer`() {
        assertNull(TouchPayload.fromBytes(ByteArray(8)))
    }

    @Test
    fun `all msg types have distinct codes`() {
        val codes = MsgType.entries.map { it.code }
        assertEquals(codes.size, codes.toSet().size)
        codes.forEach { assertNotNull(MsgType.fromCode(it)) }
    }

    @Test
    fun `encoded size matches header plus payload plus crc`() {
        val payload = ByteArray(17)
        val encoded = Message(MsgType.TOUCH, 1, payload).encode()
        assertEquals(Message.HEADER_SIZE + 17 + 1, encoded.size)
    }

    @Test
    fun `key payload bytes are big endian`() {
        val bytes = KeyPayload(0x0131, true).toBytes()
        assertArrayEquals(byteArrayOf(0x01, 0x31, 0x01), bytes)
    }
}
