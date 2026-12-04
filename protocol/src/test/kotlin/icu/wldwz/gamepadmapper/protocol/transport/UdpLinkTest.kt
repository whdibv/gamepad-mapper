package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.KeyPayload
import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UDP 真实 socket 测试。
 *
 * UDP 的可靠性边界与 TCP 完全不同：没有连接、没有保序、没有重传，坏包与重复包是**常态**。
 * 所以这里要证明的不是"UDP 可靠"，而是"UDP 不会因为一个坏包整体失败"。
 */
class UdpLinkTest {

    /**
     * UDP 用例统一把心跳拉长到 5 秒并关掉对端心跳回声：
     * 避免心跳帧插进被测的 KEY 序列里干扰去重断言。
     */
    private fun udpConfig(
        peerPort: Int,
        localPort: Int,
        role: Role = Role.SENDER,
    ) = testConfig(
        port = peerPort,
        role = role,
        transport = TransportKind.UDP,
        localPort = localPort,
        heartbeatIntervalMs = 5000,
        heartbeatTimeoutCount = 3,
    )

    @Test
    fun `UDP 正常收发 10 条 KEY`() {
        val peerPort = freeUdpPort()
        val localPort = freeUdpPort()
        val peer = UdpTestPeer(peerPort, role = Role.RECEIVER, replyHeartbeat = false)
        val link = CrossfireLink(udpConfig(peerPort, localPort))
        try {
            link.start()
            assertTrue("UDP 也应完成握手", waitUntil { link.state.value is ConnectionState.CONNECTED })

            repeat(10) { index ->
                assertTrue(link.sendKey(0x130 + index, index % 2 == 0))
            }

            assertTrue("对端应收到 10 条", peer.awaitKeys(10))
            assertEquals(
                (0..9).map { 0x130 + it },
                peer.keys().map { KeyPayload.fromBytes(it.payload)!!.keyCode },
            )
            assertEquals(10, link.stats.value.sentKeys)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `UDP 收到坏包只丢这一包，后续消息照常`() {
        val peerPort = freeUdpPort()
        val localPort = freeUdpPort()
        val peer = UdpTestPeer(peerPort, role = Role.SENDER, replyHeartbeat = false)
        val received = java.util.concurrent.CopyOnWriteArrayList<Message>()
        val link = CrossfireLink(
            udpConfig(peerPort, localPort, role = Role.RECEIVER),
            onMessage = { received += it },
        )
        try {
            link.start()
            assertTrue(waitUntil { link.state.value is ConnectionState.CONNECTED })

            // 三个典型坏包：随机字节、只有半条帧、magic 对但 CRC 错
            peer.sendRaw(byteArrayOf(0x01, 0x02, 0x03, 0x04))
            peer.sendRaw(Message(MsgType.KEY, 1, KeyPayload(0x131, true).toBytes()).encode().copyOf(6))
            val brokenCrc = Message(MsgType.KEY, 2, KeyPayload(0x131, true).toBytes()).encode()
            brokenCrc[Message.HEADER_SIZE] = (brokenCrc[Message.HEADER_SIZE].toInt() + 1).toByte()
            peer.sendRaw(brokenCrc)

            assertTrue(
                "坏包应被计数丢弃",
                waitUntil { link.stats.value.droppedFrames >= 3 },
            )

            // 坏包之后必须还能正常收
            peer.send(Message(MsgType.KEY, 100, KeyPayload(0x133, true).toBytes()))
            assertTrue("坏包之后的正常包必须照常投递", waitUntil { received.isNotEmpty() })

            assertEquals(1, link.stats.value.receivedKeys)
            assertEquals(0x133, KeyPayload.fromBytes(received.first().payload)!!.keyCode)
            assertTrue("链路不能因为坏包断掉", link.state.value is ConnectionState.CONNECTED)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `UDP 重复包只投递一次且不崩溃`() {
        val peerPort = freeUdpPort()
        val localPort = freeUdpPort()
        val peer = UdpTestPeer(peerPort, role = Role.SENDER, replyHeartbeat = false)
        val received = java.util.concurrent.CopyOnWriteArrayList<Message>()
        val link = CrossfireLink(
            udpConfig(peerPort, localPort, role = Role.RECEIVER),
            onMessage = { received += it },
        )
        try {
            link.start()
            assertTrue(waitUntil { link.state.value is ConnectionState.CONNECTED })

            val duplicate = Message(MsgType.KEY, 500, KeyPayload(0x134, false).toBytes())
            peer.send(duplicate)
            assertTrue(waitUntil { received.size == 1 })
            peer.send(duplicate) // 同一个 seq 再来一次

            assertTrue(
                "重复包应被识别并计数",
                waitUntil { link.stats.value.droppedFrames >= 1 },
            )
            Thread.sleep(100)
            assertEquals("重复包不能投递两次（否则对端会连按两下）", 1, received.size)
            assertEquals(1, link.stats.value.receivedKeys)
            assertTrue("重复包不能让链路失败", link.state.value is ConnectionState.CONNECTED)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `UDP 收不到任何消息时按心跳超时判断开`() {
        val peerPort = freeUdpPort()
        val localPort = freeUdpPort()
        // 对端只在握手时回一次 HELLO，之后完全静默
        val peer = UdpTestPeer(peerPort, role = Role.RECEIVER, replyHeartbeat = false)
        val link = CrossfireLink(
            testConfig(
                port = peerPort,
                transport = TransportKind.UDP,
                localPort = localPort,
                heartbeatIntervalMs = 100,
                heartbeatTimeoutCount = 3,
                reconnectMaxAttempts = 0,
            ),
        )
        try {
            link.start()
            assertTrue(
                "UDP 没有连接状态，只能靠心跳发现对端已死",
                waitUntil(5000) { link.state.value is ConnectionState.FAILED },
            )
            val state = link.state.value as ConnectionState.FAILED
            assertTrue("原因应指明心跳超时：${state.reason}", state.reason.contains("心跳超时"))
        } finally {
            link.stop()
            peer.close()
        }
    }
}
