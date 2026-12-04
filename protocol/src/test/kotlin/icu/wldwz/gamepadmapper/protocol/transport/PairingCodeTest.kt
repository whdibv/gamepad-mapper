package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * 配对码测试。
 *
 * 这是本协议**唯一**的鉴权手段，所以每条拒绝路径都必须被钉死：
 * 错了要拒、没给要拒、旧格式（没有该字段）也要拒。
 */
class PairingCodeTest {

    /** 固定返回 0 的 Random，用来验证前导 0 不会被吃掉。 */
    private object ZeroRandom : Random() {
        override fun next(bits: Int): Int = 0
    }

    @Test
    fun `生成的配对码永远是 6 位数字`() {
        repeat(500) {
            val code = PairingCode.generate()
            assertTrue("非法配对码：$code", PairingCode.isValid(code))
            assertEquals(Protocol.PAIRING_CODE_LENGTH, code.length)
        }
    }

    @Test
    fun `前导 0 必须保留`() {
        assertEquals("000000", PairingCode.generate(ZeroRandom))
        assertTrue(PairingCode.isValid("000123"))
    }

    @Test
    fun `配对码格式校验`() {
        assertTrue(PairingCode.isValid("123456"))
        assertFalse("长度不足", PairingCode.isValid("12345"))
        assertFalse("长度超出", PairingCode.isValid("1234567"))
        assertFalse("含非数字", PairingCode.isValid("12345a"))
        assertFalse("空串", PairingCode.isValid(""))
    }

    @Test
    fun `配对码正确时握手通过`() {
        val remote = HelloPayload(Protocol.VERSION, "pc", Role.SENDER, "246810")
        assertNull(Handshake.validate(Role.RECEIVER, Protocol.VERSION, "246810", remote))
    }

    @Test
    fun `配对码错误时明确拒绝`() {
        val remote = HelloPayload(Protocol.VERSION, "pc", Role.SENDER, "111111")
        val error = Handshake.validate(Role.RECEIVER, Protocol.VERSION, "222222", remote)

        assertNotNull("配对码不一致必须拒绝", error)
        assertTrue("原因要点明配对码：$error", error.orEmpty().contains("配对码"))
    }

    @Test
    fun `对端没给配对码时拒绝而不是放行`() {
        val remote = HelloPayload(Protocol.VERSION, "pc", Role.SENDER, "")
        val error = Handshake.validate(Role.RECEIVER, Protocol.VERSION, "246810", remote)

        assertNotNull("空码绝不能当成匹配", error)
        assertTrue("原因要点明未提供：$error", error.orEmpty().contains("未提供"))
    }

    @Test
    fun `旧格式 HELLO（没有配对码字段）解析为空码并被拒绝`() {
        val name = "legacy".toByteArray(Charsets.UTF_8)
        val oldFormat = ByteArray(HelloPayload.HEADER_SIZE + name.size)
        oldFormat[0] = 0
        oldFormat[1] = Protocol.VERSION.toByte()
        oldFormat[2] = Role.SENDER.ordinal.toByte()
        oldFormat[3] = name.size.toByte()
        System.arraycopy(name, 0, oldFormat, HelloPayload.HEADER_SIZE, name.size)

        val parsed = HelloPayload.fromBytes(oldFormat)
        assertNotNull("旧格式必须还能解析（不能崩）", parsed)
        assertEquals("", parsed!!.pairingCode)

        assertNotNull(
            "旧版客户端连不上必须是明确失败，不能静默放行",
            Handshake.validate(Role.RECEIVER, Protocol.VERSION, "246810", parsed),
        )
    }

    @Test
    fun `带配对码的 HELLO 往返`() {
        val original = HelloPayload(Protocol.VERSION, "phone", Role.RECEIVER, "654321")
        val decoded = HelloPayload.fromBytes(original.toBytes())
        assertEquals(original, decoded)
    }

    @Test
    fun `配对码字段长度被截断保护`() {
        val original = HelloPayload(Protocol.VERSION, "phone", Role.RECEIVER, "9".repeat(64))
        val decoded = HelloPayload.fromBytes(original.toBytes())
        assertNotNull(decoded)
        assertEquals(HelloPayload.MAX_CODE_BYTES, decoded!!.pairingCode.length)
    }
}
