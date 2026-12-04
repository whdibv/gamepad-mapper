package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HelloPayloadTest {

    @Test
    fun `握手负载往返`() {
        val original = HelloPayload(Protocol.VERSION, "Redmi K40", Role.SENDER, "135790")
        val decoded = HelloPayload.fromBytes(original.toBytes())

        assertEquals(original, decoded)
    }

    @Test
    fun `中文设备名按 UTF-8 往返`() {
        val original = HelloPayload(Protocol.VERSION, "小米 · 手柄映射", Role.RECEIVER, "000123")
        val decoded = HelloPayload.fromBytes(original.toBytes())

        assertEquals("小米 · 手柄映射", decoded!!.deviceName)
        assertEquals(Role.RECEIVER, decoded.role)
        assertEquals("配对码可能以 0 开头，不能被吃掉", "000123", decoded.pairingCode)
    }

    @Test
    fun `超长设备名被截断到 255 字节且不劈坏多字节字符`() {
        val longName = "设".repeat(200) // 每个汉字 3 字节 = 600 字节
        val bytes = HelloPayload(Protocol.VERSION, longName, Role.SENDER).toBytes()

        assertTrue(
            "整帧不应超过 帧头 + 255 字节名字 + 1 字节码长 + 码上限",
            bytes.size <= HelloPayload.HEADER_SIZE + 255 + 1 + HelloPayload.MAX_CODE_BYTES,
        )

        val decoded = HelloPayload.fromBytes(bytes)
        assertNotNull(decoded)
        // 截断后的字符串必须是合法 UTF-8（劈坏会变成 U+FFFD 替换字符）
        assertTrue("截断不能产生替换字符", !decoded!!.deviceName.contains('\uFFFD'))
        assertTrue(decoded.deviceName.isNotEmpty())
    }

    @Test
    fun `短于帧头返回 null`() {
        assertNull(HelloPayload.fromBytes(byteArrayOf(0, 1, 0)))
    }

    @Test
    fun `nameLen 声称超过实际长度返回 null`() {
        val bytes = HelloPayload(Protocol.VERSION, "abc", Role.SENDER).toBytes()
        bytes[3] = 100 // nameLen 声称 100，实际只有 3
        assertNull(HelloPayload.fromBytes(bytes))
    }

    @Test
    fun `角色码非法返回 null`() {
        val bytes = HelloPayload(Protocol.VERSION, "abc", Role.SENDER).toBytes()
        bytes[2] = 9
        assertNull(HelloPayload.fromBytes(bytes))
    }

    @Test
    fun `版本号按大端解析`() {
        val bytes = HelloPayload(0x0102, "x", Role.SENDER).toBytes()
        assertEquals(0x01, bytes[0].toInt())
        assertEquals(0x02, bytes[1].toInt())
        assertEquals(0x0102, HelloPayload.fromBytes(bytes)!!.version)
    }

    // ---------------------------------------------------------------- 握手校验

    @Test
    fun `版本不一致被明确拒绝`() {
        val remote = HelloPayload(Protocol.VERSION + 1, "pc", Role.RECEIVER, "123456")
        val error = Handshake.validate(Role.SENDER, Protocol.VERSION, "123456", remote)

        assertNotNull("版本不一致必须失败，不能静默降级", error)
        assertTrue(error!!.contains("版本不匹配"))
        assertTrue("原因里要带双方版本号：$error", error.contains("v${Protocol.VERSION}"))
    }

    @Test
    fun `同角色被拒绝`() {
        val remote = HelloPayload(Protocol.VERSION, "pc", Role.SENDER, "123456")
        val error = Handshake.validate(Role.SENDER, Protocol.VERSION, "123456", remote)

        assertNotNull("两端都是发送端等于没人收，必须拒绝", error)
        assertTrue(error!!.contains("角色"))
    }

    @Test
    fun `版本一致且角色互补时通过`() {
        val remote = HelloPayload(Protocol.VERSION, "pc", Role.RECEIVER, "123456")
        assertNull(Handshake.validate(Role.SENDER, Protocol.VERSION, "123456", remote))
        assertNull(
            Handshake.validate(
                Role.RECEIVER,
                Protocol.VERSION,
                "123456",
                HelloPayload(Protocol.VERSION, "pc", Role.SENDER, "123456"),
            ),
        )
    }

    @Test
    fun `角色 opposite 互为反义`() {
        assertEquals(Role.RECEIVER, Role.SENDER.opposite)
        assertEquals(Role.SENDER, Role.RECEIVER.opposite)
        assertNotEquals(Role.SENDER, Role.SENDER.opposite)
    }

    @Test
    fun `传输方式默认端口与需求书一致`() {
        assertEquals(19527, TransportKind.TCP.defaultPort)
        assertEquals(19528, TransportKind.UDP.defaultPort)
    }
}
