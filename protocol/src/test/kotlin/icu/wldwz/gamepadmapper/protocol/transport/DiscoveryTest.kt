package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import icu.wldwz.gamepadmapper.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * 局域网发现测试。
 *
 * 广播地址计算是纯函数（不联网就能验）；发现流程用**真实 UDP socket** 在
 * 127.0.0.1 上跑，只是把"广播目标"换成回环地址 —— 扫描/应答/去重/版本过滤
 * 这些逻辑与真实广播完全一致，唯一没覆盖的是"路由器是否放行广播"。
 */
class DiscoveryTest {

    private fun announce(
        name: String = "peer-b",
        port: Int = 19527,
        role: Role = Role.RECEIVER,
        version: Int = Protocol.VERSION,
        requiresPairing: Boolean = true,
    ) = AnnouncePayload(version, role, port, requiresPairing, name)

    // ---------------------------------------------------------------- 编解码

    @Test
    fun `ANNOUNCE 往返`() {
        val original = announce(name = "小米 · 手柄", port = 19528, role = Role.SENDER, requiresPairing = false)
        val decoded = AnnouncePayload.fromBytes(original.toBytes())

        assertEquals(original, decoded)
    }

    @Test
    fun `ANNOUNCE 短包返回 null`() {
        assertNull(AnnouncePayload.fromBytes(ByteArray(3)))
    }

    @Test
    fun `DISCOVER 往返并带版本号`() {
        val message = DiscoveryProtocol.discoverMessage()
        assertEquals(MsgType.DISCOVER, message.type)
        assertEquals(Protocol.VERSION, DiscoveryProtocol.parseDiscover(message))
    }

    @Test
    fun `parseDiscover 只认 DISCOVER`() {
        assertNull(DiscoveryProtocol.parseDiscover(Message(MsgType.ANNOUNCE, 1, announce().toBytes())))
        assertNull(DiscoveryProtocol.parseDiscover(Message(MsgType.DISCOVER, 1, ByteArray(1))))
    }

    @Test
    fun `parseAnnounce 只认 ANNOUNCE`() {
        assertNull(DiscoveryProtocol.parseAnnounce(DiscoveryProtocol.discoverMessage()))
        assertNull(DiscoveryProtocol.parseAnnounce(Message(MsgType.ANNOUNCE, 1, ByteArray(2))))
    }

    // ---------------------------------------------------------------- 广播地址（纯函数）

    @Test
    fun `24 位前缀的广播地址是 x x x 255`() {
        assertEquals("192.168.0.255", BroadcastAddress.fromIpAndPrefix("192.168.0.105", 24))
        assertEquals("192.168.0.255", BroadcastAddress.fromIpAndPrefix("192.168.0.106", 24))
    }

    @Test
    fun `其它前缀长度也算得对`() {
        assertEquals("192.168.255.255", BroadcastAddress.fromIpAndPrefix("192.168.0.105", 16))
        assertEquals("192.168.0.127", BroadcastAddress.fromIpAndPrefix("192.168.0.105", 25))
        assertEquals("10.0.0.255", BroadcastAddress.fromIpAndPrefix("10.0.0.7", 24))
        assertEquals("255.255.255.255", BroadcastAddress.fromIpAndPrefix("192.168.0.1", 0))
    }

    @Test
    fun `非法输入返回 null 而不是崩`() {
        assertNull(BroadcastAddress.fromIpAndPrefix("not-an-ip", 24))
        assertNull(BroadcastAddress.fromIpAndPrefix("192.168.0.1", 33))
        assertNull(BroadcastAddress.fromIpAndPrefix("192.168.0.1", -1))
    }

    @Test
    fun `本机广播地址解析不会抛异常且至少有一个`() {
        val resolved = BroadcastAddress.resolve()
        assertTrue("拿不到网卡广播时应回落到 255.255.255.255", resolved.isNotEmpty())
    }

    // ---------------------------------------------------------------- 真实 socket

    @Test
    fun `扫描能发现应答器并带出设备名与端口`() {
        val port = freeUdpPort()
        val responder = DiscoveryResponder(port) { announce(name = "peer-b", port = 19527) }
        assertTrue("应答器应能绑定端口", responder.start())
        try {
            val peers = DiscoveryScanner(
                port = port,
                targetsProvider = { listOf(InetAddress.getLoopbackAddress()) },
            ).scan(timeoutMs = 800)

            assertEquals(1, peers.size)
            val peer = peers.first()
            assertEquals("peer-b", peer.deviceName)
            assertEquals(19527, peer.port)
            assertEquals(Role.RECEIVER, peer.role)
            assertEquals(Protocol.VERSION, peer.version)
            assertTrue(peer.requiresPairing)
            assertEquals("127.0.0.1", peer.address)
            assertTrue("UI 文案应含设备名与 IP:端口", peer.display.contains("peer-b · 127.0.0.1:19527"))
        } finally {
            responder.close()
        }
    }

    @Test
    fun `版本不匹配的应答被忽略`() {
        val port = freeUdpPort()
        val responder = DiscoveryResponder(port) { announce(version = Protocol.VERSION + 1) }
        responder.start()
        try {
            val peers = DiscoveryScanner(
                port = port,
                targetsProvider = { listOf(InetAddress.getLoopbackAddress()) },
            ).scan(timeoutMs = 600)

            assertTrue("版本不同的应答不许进候选列表", peers.isEmpty())
        } finally {
            responder.close()
        }
    }

    @Test
    fun `同一设备重复应答被去重`() {
        val port = freeUdpPort()
        // 一个"话痨"对端：每收到 DISCOVER 就回两条一模一样的 ANNOUNCE
        val chatty = DatagramSocket(null).apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
            soTimeout = 200
        }
        val thread = Thread {
            val buffer = ByteArray(512)
            val deadline = System.currentTimeMillis() + 2000
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    chatty.receive(packet)
                } catch (t: Throwable) {
                    continue
                }
                val reply = DiscoveryProtocol.announceMessage(1, announce(name = "dup")).encode()
                repeat(2) {
                    runCatching {
                        chatty.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val peers = DiscoveryScanner(
                port = port,
                targetsProvider = { listOf(InetAddress.getLoopbackAddress()) },
            ).scan(timeoutMs = 600)

            assertEquals("同一 IP + 设备名只能出现一次", 1, peers.size)
        } finally {
            runCatching { chatty.close() }
            thread.join(500)
        }
    }

    @Test
    fun `应答器被关闭后不再应答`() {
        val port = freeUdpPort()
        val responder = DiscoveryResponder(port) { announce() }
        responder.start()
        responder.close()

        val peers = DiscoveryScanner(
            port = port,
            targetsProvider = { listOf(InetAddress.getLoopbackAddress()) },
        ).scan(timeoutMs = 400)

        assertTrue("关掉之后不该还能被扫到", peers.isEmpty())
    }

    @Test
    fun `应答器没有可宣告内容时保持沉默`() {
        val port = freeUdpPort()
        val responder = DiscoveryResponder(port) { null }
        responder.start()
        try {
            val peers = DiscoveryScanner(
                port = port,
                targetsProvider = { listOf(InetAddress.getLoopbackAddress()) },
            ).scan(timeoutMs = 400)

            assertTrue(peers.isEmpty())
        } finally {
            responder.close()
        }
    }

    @Test
    fun `重复 start 是幂等的`() {
        val port = freeUdpPort()
        val responder = DiscoveryResponder(port) { announce() }
        try {
            assertTrue(responder.start())
            assertTrue("已在运行时再 start 应直接返回 true，不能起第二个线程", responder.start())
        } finally {
            responder.close()
        }
    }

    @Test
    fun `发现消息与业务帧共用同一套外壳`() {
        // 发现帧也必须是合法 Message（magic/CRC 都在），否则 FrameReader 会直接判协议错误
        val encoded = DiscoveryProtocol.discoverMessage().encode()
        val decoded = Message.decode(encoded, 0)
        assertNotNull(decoded)
        assertEquals(MsgType.DISCOVER, decoded!!.type)
    }
}
