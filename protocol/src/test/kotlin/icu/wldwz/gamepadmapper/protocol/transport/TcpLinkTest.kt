package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.KeyPayload
import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TCP 真实 socket 往返 + 握手 + 心跳 + 重连。
 *
 * 全部绑 127.0.0.1 的随机端口，**不 mock socket**：
 * 半包怎么切、close 之后 read 返回什么、accept 之后能否再 accept，
 * 这些只有真实 socket 才说得准。
 */
class TcpLinkTest {

    @Test
    fun `100 条 KEY 全部按序到达`() {
        val peer = TestPeer(role = Role.RECEIVER)
        val link = CrossfireLink(testConfig(peer.port), onMessage = {})
        try {
            link.start()
            assertTrue("应完成握手", waitUntil { link.state.value is ConnectionState.CONNECTED })
            assertNotNull("握手后应记录对端设备名", link.stats.value.peerName)
            assertEquals("test-peer", link.stats.value.peerName)

            repeat(100) { index ->
                val keyCode = 0x130 + (index % 8)
                assertTrue("第 ${index + 1} 条应发送成功", link.sendKey(keyCode, index % 2 == 0))
            }

            assertTrue("对端应收到 100 条 KEY", peer.awaitKeys(100))
            val keys = peer.keys()

            assertEquals(100, keys.size)
            assertEquals(
                "TCP 必须保序：seq 应是严格递增的",
                keys.map { it.seq }.sorted(),
                keys.map { it.seq },
            )
            assertEquals(
                "keyCode 顺序不能乱",
                (0..99).map { 0x130 + (it % 8) },
                keys.map { KeyPayload.fromBytes(it.payload)!!.keyCode },
            )
            assertEquals(
                "DOWN/UP 不能错位",
                (0..99).map { it % 2 == 0 },
                keys.map { KeyPayload.fromBytes(it.payload)!!.isDown },
            )
            assertEquals(100, link.stats.value.sentKeys)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `正常握手后进入 CONNECTED 并记录对端角色`() {
        val peer = TestPeer(role = Role.RECEIVER, deviceName = "PC-01")
        val link = CrossfireLink(testConfig(peer.port, role = Role.SENDER))
        try {
            link.start()
            assertTrue(waitUntil { link.state.value is ConnectionState.CONNECTED })
            assertEquals("PC-01", link.stats.value.peerName)
            assertEquals(Role.RECEIVER, link.stats.value.peerRole)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `版本不匹配被拒并给出明确原因`() {
        val peer = TestPeer(role = Role.RECEIVER, version = 99)
        val link = CrossfireLink(testConfig(peer.port))
        try {
            link.start()
            assertTrue(
                "版本不一致应直接 FAILED，而不是重连空转",
                waitUntil { link.state.value is ConnectionState.FAILED },
            )
            val state = link.state.value as ConnectionState.FAILED
            assertTrue("原因必须点明版本：${state.reason}", state.reason.contains("版本不匹配"))
            assertTrue("原因里应带对端版本号", state.reason.contains("99"))
            assertTrue("不许出现'已连接'", !state.description.contains("已连接"))
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `对端不发心跳时按 3 个周期判超时`() {
        // 心跳 100ms、连续 3 个周期（300ms）收不到任何消息即超时；不重连，直接 FAILED 便于断言
        val peer = TestPeer(role = Role.RECEIVER, replyHeartbeat = false)
        val link = CrossfireLink(
            testConfig(
                port = peer.port,
                heartbeatIntervalMs = 100,
                heartbeatTimeoutCount = 3,
                reconnectMaxAttempts = 0,
            ),
        )
        try {
            val startedAt = System.currentTimeMillis()
            link.start()
            assertTrue(
                "应在数秒内判超时（用缩短的间隔，不等真 3 秒）",
                waitUntil(5000) { link.state.value is ConnectionState.FAILED },
            )
            val elapsed = System.currentTimeMillis() - startedAt
            val state = link.state.value as ConnectionState.FAILED
            assertTrue("原因应指明心跳超时：${state.reason}", state.reason.contains("心跳超时"))
            assertTrue("用缩短参数后不该真的等很久，实际 ${elapsed}ms", elapsed < 4000)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `对端主动断开后 3 秒内自动重连成功`() {
        val peer = TestPeer(role = Role.RECEIVER)
        val link = CrossfireLink(
            testConfig(peer.port, reconnectBaseDelayMs = 50, reconnectMaxDelayMs = 200),
        )
        try {
            link.start()
            assertTrue("首次连接", waitUntil { link.state.value is ConnectionState.CONNECTED })
            assertTrue(peer.awaitAccepted(1))

            val dropAt = System.currentTimeMillis()
            peer.dropConnection()

            assertTrue(
                "断开后必须自己重连上（不靠用户点按钮）",
                waitUntil(3000) {
                    peer.acceptedCount.get() >= 2 && link.state.value is ConnectionState.CONNECTED
                },
            )
            val elapsed = System.currentTimeMillis() - dropAt

            assertTrue("需求书判据：3 秒内重连成功，实际 ${elapsed}ms", elapsed <= 3000)
            assertTrue("重连次数应被计数", link.stats.value.reconnectCount >= 1)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `stop 之后状态是 CLOSED 且不再重连`() {
        val peer = TestPeer(role = Role.RECEIVER)
        val link = CrossfireLink(testConfig(peer.port))
        try {
            link.start()
            assertTrue(waitUntil { link.state.value is ConnectionState.CONNECTED })

            link.stop()
            assertEquals(ConnectionState.CLOSED, link.state.value)

            val acceptedAfterStop = peer.acceptedCount.get()
            Thread.sleep(300)
            assertEquals("用户主动断开后不许偷偷重连", acceptedAfterStop, peer.acceptedCount.get())
            assertTrue("停止后发送应失败", !link.sendKey(0x131, true))
        } finally {
            peer.close()
        }
    }

    @Test
    fun `监听模式下等待对端连入并完成握手`() {
        val port = freeTcpPort()
        val link = CrossfireLink(
            testConfig(port = port, role = Role.RECEIVER, listen = true, localPort = port),
        )
        try {
            link.start()
            assertTrue(
                "监听模式应停在 CONNECTING（等待连入）",
                waitUntil(1000) { link.state.value is ConnectionState.CONNECTING },
            )

            // 用真实 socket 当"发送端"连进来，走完整握手。
            // CONNECTING 是在 bind 之前发布的，所以这里要等端口真的开始监听：
            // 这是测试脚手架的启动竞态，不是被测行为，重试连接不算放宽断言。
            var dialer: java.net.Socket? = null
            val dialDeadline = System.currentTimeMillis() + 2000
            while (dialer == null && System.currentTimeMillis() < dialDeadline) {
                try {
                    dialer = java.net.Socket("127.0.0.1", port)
                } catch (e: java.net.ConnectException) {
                    Thread.sleep(20)
                }
            }
            assertNotNull("监听端口应在 2 秒内开始接受连接", dialer)
            dialer!!.use { socket ->
                socket.soTimeout = 1000
                val out = socket.getOutputStream()
                out.write(
                    Message(
                        MsgType.HELLO,
                        1,
                        HelloPayload(1, "dialer", Role.SENDER, TEST_PAIRING_CODE).toBytes(),
                    ).encode(),
                )
                out.flush()

                assertTrue(
                    "监听端应完成握手",
                    waitUntil { link.state.value is ConnectionState.CONNECTED },
                )
                assertEquals("dialer", link.stats.value.peerName)

                // 对端发一条 KEY，链路应投递给上层
                out.write(Message(MsgType.KEY, 2, KeyPayload(0x131, true).toBytes()).encode())
                out.flush()
                assertTrue(
                    "监听端应收到 KEY",
                    waitUntil { link.stats.value.receivedKeys >= 1 },
                )
                assertEquals(1, link.stats.value.receivedKeys)
            }
        } finally {
            link.stop()
        }
    }

    @Test
    fun `onMessage 收到对端 KEY 回调`() {
        val peer = TestPeer(role = Role.SENDER)
        val received = java.util.concurrent.CopyOnWriteArrayList<Message>()
        val link = CrossfireLink(
            testConfig(peer.port, role = Role.RECEIVER),
            onMessage = { received += it },
        )
        try {
            link.start()
            assertTrue(waitUntil { link.state.value is ConnectionState.CONNECTED })
            assertTrue(peer.awaitAccepted(1))

            peer.send(Message(MsgType.KEY, 42, KeyPayload(0x134, false).toBytes()))

            assertTrue("对端的 KEY 应回调到上层", waitUntil { received.isNotEmpty() })
            val key = KeyPayload.fromBytes(received.first().payload)!!
            assertEquals(0x134, key.keyCode)
            assertEquals(false, key.isDown)
            assertEquals(1, link.stats.value.receivedKeys)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `配对码错误时明确拒绝并显示原因`() {
        val peer = TestPeer(role = Role.RECEIVER, pairingCode = "999999")
        val link = CrossfireLink(testConfig(peer.port, pairingCode = "123456"))
        try {
            link.start()
            assertTrue(
                "配对码不一致必须 FAILED，不能连上",
                waitUntil { link.state.value is ConnectionState.FAILED },
            )
            val state = link.state.value as ConnectionState.FAILED
            assertTrue("原因要点明配对码：${state.reason}", state.reason.contains("配对码"))
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `对端没给配对码时拒绝连接`() {
        val peer = TestPeer(role = Role.RECEIVER, pairingCode = "")
        val link = CrossfireLink(testConfig(peer.port, pairingCode = "123456"))
        try {
            link.start()
            assertTrue(waitUntil { link.state.value is ConnectionState.FAILED })
            val state = link.state.value as ConnectionState.FAILED
            assertTrue("空码不能被当成匹配：${state.reason}", state.reason.contains("未提供配对码"))
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `配置里没有配对码时直接 FAILED`() {
        val link = CrossfireLink(testConfig(port = freeTcpPort(), pairingCode = ""))
        link.start()
        val state = link.state.value
        assertTrue("没配对码不许连，否则等于裸奔", state is ConnectionState.FAILED)
        assertTrue((state as ConnectionState.FAILED).reason.contains("配对码"))
    }

    @Test
    fun `测试包能双向计数且绝不进注入路径`() {
        val peer = TestPeer(role = Role.SENDER)
        val injected = java.util.concurrent.CopyOnWriteArrayList<Message>()
        val link = CrossfireLink(
            testConfig(peer.port, role = Role.RECEIVER),
            onMessage = { injected += it },
        )
        try {
            link.start()
            assertTrue(waitUntil { link.state.value is ConnectionState.CONNECTED })
            assertTrue(peer.awaitAccepted(1))

            // 本端发 5 条测试包
            repeat(5) { assertTrue(link.sendTestPacket()) }
            assertEquals(5, link.stats.value.sentTests)
            assertTrue(
                "对端应收到 5 条 TEST",
                waitUntil { peer.received.count { it.type == MsgType.TEST } >= 5 },
            )

            // 对端发 1 条测试包回来：只计数，不投给上层（= 不会触发注入）
            peer.send(Message(MsgType.TEST, 77, java.nio.ByteBuffer.allocate(12).putInt(4242).putLong(0L).array()))
            assertTrue(waitUntil { link.stats.value.receivedTests >= 1 })

            assertEquals(1, link.stats.value.receivedTests)
            assertEquals(4242, link.stats.value.lastTestSeq)
            assertTrue("测试包绝不能进注入回调", injected.isEmpty())
            assertEquals("测试包不该算进按键计数", 0, link.stats.value.receivedKeys)
        } finally {
            link.stop()
            peer.close()
        }
    }

    @Test
    fun `配置非法时直接 FAILED 不启动线程`() {
        val link = CrossfireLink(testConfig(port = 0).copy(peerHost = " "))
        link.start()
        val state = link.state.value
        assertTrue("空地址应被自检拦住", state is ConnectionState.FAILED)
        assertTrue((state as ConnectionState.FAILED).reason.contains("地址"))
    }
}
