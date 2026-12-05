package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import icu.wldwz.gamepadmapper.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * D-T4-UDP-1 修复的护栏测试。
 *
 * 缺陷形状：任一端进入 CONNECTED 后停止发 HELLO，晚 bind 的对端就永远握不上，
 * 形成"一端已连接、另一端 0 注入"的假连接。修法是 UDP 下在 CONNECTED 后
 * 短暂继续发 HELLO（回发 + 3 次主动补发），但必须节流、有窗口、且不改状态。
 *
 * 全部用真实 UDP socket（127.0.0.1），不 mock。
 */
class UdpHelloRecoveryTest {

    private val code = TEST_PAIRING_CODE

    /**
     * 一个"顽固对端"：记录链路发来的 HELLO，并可按需要回发/刷屏。
     *
     * 回发使用**固定 seq** 的同一个 HELLO 对象 —— 真实链路重发时也是这么干的，
     * 正好能验证"HELLO 不能被 UDP 弱去重当成重复帧吞掉"。
     */
    private class HelloPeer(port: Int) : AutoCloseable {

        private val socket = DatagramSocket(port, InetAddress.getLoopbackAddress())
        val hellos = CopyOnWriteArrayList<HelloPayload>()
        val helloFrames = CopyOnWriteArrayList<Message>()

        @Volatile
        private var peerAddress: InetSocketAddress? = null

        @Volatile
        private var running = true

        @Volatile
        var autoReply = true

        private val replyHello = Message(
            MsgType.HELLO,
            1000, // 固定 seq，模拟对端重发同一个对象
            HelloPayload(Protocol.VERSION, "stubborn-peer", Role.RECEIVER, TEST_PAIRING_CODE).toBytes(),
        )

        private val thread = Thread({ loop() }, "test-hello-peer").apply { isDaemon = true; start() }

        fun send(message: Message) {
            val target = peerAddress ?: return
            val bytes = message.encode()
            socket.send(DatagramPacket(bytes, bytes.size, target))
        }

        override fun close() {
            running = false
            runCatching { socket.close() }
            thread.join(500)
        }

        private fun loop() {
            val buffer = ByteArray(1024)
            while (running) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (t: Throwable) {
                    break
                }
                val bytes = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                val message = Message.decode(bytes, 0) ?: continue
                peerAddress = InetSocketAddress(packet.address, packet.port)
                if (message.type != MsgType.HELLO) continue
                helloFrames += message
                HelloPayload.fromBytes(message.payload)?.let { hellos += it }
                if (autoReply) send(replyHello)
            }
        }
    }

    private fun udpLink(port: Int, localPort: Int, onMessage: (Message) -> Unit = {}) = CrossfireLink(
        testConfig(
            port = port,
            role = Role.SENDER,
            transport = TransportKind.UDP,
            localPort = localPort,
            heartbeatIntervalMs = 200,
            heartbeatTimeoutCount = 3,
        ),
        onMessage = onMessage,
    )

    @Test
    fun `HELLO 回发有上限 5 秒内不形成风暴`() {
        val peerPort = freeUdpPort()
        val localPort = freeUdpPort()
        val peer = HelloPeer(peerPort)
        val link = udpLink(peerPort, localPort)
        try {
            link.start()
            assertTrue(waitUntil { link.state.value is ConnectionState.CONNECTED })

            // 对端以 50ms 一次的节奏狂发 HELLO（5 秒 = 100 条）。
            // 若没有节流，本端会回 100 条形成 ping-pong 风暴。
            val flood = Message(
                MsgType.HELLO,
                2000,
                HelloPayload(Protocol.VERSION, "flood", Role.RECEIVER, code).toBytes(),
            )
            repeat(100) {
                peer.send(flood)
                Thread.sleep(50)
            }

            val sentHellos = link.stats.value.sentHellos
            assertTrue(
                "5 秒内 HELLO 必须有上限，实际发了 $sentHellos 条（风暴会是 100+）",
                sentHellos <= 15,
            )
            assertTrue("链路不能被 HELLO 洪水打断", link.state.value is ConnectionState.CONNECTED)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `补发的 HELLO 原样保留配对码与设备名`() {
        val peerPort = freeUdpPort()
        val localPort = freeUdpPort()
        val peer = HelloPeer(peerPort)
        val link = udpLink(peerPort, localPort)
        try {
            link.start()
            assertTrue(waitUntil { link.state.value is ConnectionState.CONNECTED })
            // 等补发窗口跑一会儿，收集到若干条 HELLO
            assertTrue(waitUntil(2500) { link.stats.value.sentHellos >= 3 })

            val hellos = peer.hellos
            assertTrue("应至少观察到 3 条 HELLO，实际 ${hellos.size}", hellos.size >= 3)
            hellos.forEach { hello ->
                assertEquals("配对码必须原样复用，不能重新生成", code, hello.pairingCode)
                assertEquals("设备名不能被补发改掉", "test-local", hello.deviceName)
                assertEquals(Role.SENDER, hello.role)
                assertEquals(Protocol.VERSION, hello.version)
            }
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `重复 HELLO 不把 CONNECTED 拖回 HANDSHAKING`() {
        val peerPort = freeUdpPort()
        val localPort = freeUdpPort()
        val peer = HelloPeer(peerPort)
        val link = udpLink(peerPort, localPort)
        try {
            link.start()
            assertTrue(waitUntil { link.state.value is ConnectionState.CONNECTED })

            // 同一 seq 的 HELLO 连发 10 条：既不能被弱去重吞掉导致不回发，
            // 也不能触发任何状态回退。
            val duplicate = Message(
                MsgType.HELLO,
                3000,
                HelloPayload(Protocol.VERSION, "dup", Role.RECEIVER, code).toBytes(),
            )
            repeat(10) { peer.send(duplicate) }
            Thread.sleep(400)

            assertEquals("重复 HELLO 必须幂等", ConnectionState.CONNECTED, link.state.value)
            assertTrue("重复 HELLO 应被计数", link.stats.value.receivedHellos >= 10)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `TCP 路径不发补发 HELLO`() {
        val peer = TestPeer(role = Role.RECEIVER)
        val link = CrossfireLink(testConfig(peer.port, heartbeatIntervalMs = 100))
        try {
            link.start()
            assertTrue(waitUntil { link.state.value is ConnectionState.CONNECTED })
            Thread.sleep(700) // 远超几个心跳周期

            assertEquals(
                "TCP 本来就可靠：握手那 1 条之后不许有任何补发",
                1,
                link.stats.value.sentHellos,
            )
            assertTrue(peer.received.count { it.type == MsgType.HELLO } >= 1)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `晚 bind 场景修复后两端 HELLO 都能被对端收到`() {
        // UdpDualLinkTest 的第二条已覆盖"两端 CONNECTED"；这里额外断言
        // 先启动的一端在 CONNECTED 后确实补发过 HELLO（而不是靠运气/心跳蒙过去）。
        val portA = freeUdpPort()
        val portB = freeUdpPort()
        // 这里两边都是完整 CrossfireLink，不能再额外绑一个 HelloPeer 抢 portB
        val linkA = udpLink(portB, portA)
        try {
            linkA.start()
            Thread.sleep(600)
            val linkB = CrossfireLink(
                testConfig(
                    port = portA,
                    role = Role.RECEIVER,
                    transport = TransportKind.UDP,
                    localPort = portB,
                    heartbeatIntervalMs = 200,
                    heartbeatTimeoutCount = 3,
                ),
            )
            try {
                linkB.start()
                assertTrue(waitUntil(5000) { linkA.state.value is ConnectionState.CONNECTED })
                assertTrue(waitUntil(5000) { linkB.state.value is ConnectionState.CONNECTED })

                // A 收到的 HELLO 里应有 B 的；B 收到的 HELLO 里应有 A 补发的
                assertNotNull(linkB.stats.value.peerName)
                assertEquals("test-local", linkB.stats.value.peerName)
                assertTrue("A 的 HELLO 应被补发到 >=2 条", linkA.stats.value.sentHellos >= 2)
            } finally {
                linkB.stop()
            }
        } finally {
            linkA.stop()
        }
    }
}
