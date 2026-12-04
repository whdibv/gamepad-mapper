package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.KeyPayload
import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QA 补充：两端都是完整 [CrossfireLink] 的 UDP 往返。
 *
 * 既有的 UdpLinkTest 只有一端是 CrossfireLink、另一端是简化 UdpTestPeer，
 * 覆盖不到"双方同时互发 HELLO / 各自进入 serve / 各自按心跳节拍"这条真实路径 ——
 * 双机互射恰好就是这条路径。这里用两个真实 UDP socket（127.0.0.1 不同端口）跑完整状态机。
 *
 * 注意：第二条用例当前**失败**，是为双机实测发现的缺陷 D-T4-UDP-1 留的回归证据，
 * 详见 test-reports/t4/qa/QA-REPORT.md。断言写的是期望行为，不是当前行为。
 */
class UdpDualLinkTest {

    @Test
    fun `两端完整链路 UDP 同时启动握手后按键可达`() {
        val portA = freeUdpPort()
        val portB = freeUdpPort()
        val receivedOnB = java.util.concurrent.CopyOnWriteArrayList<Message>()

        val linkA = CrossfireLink(
            testConfig(
                port = portB,
                role = Role.SENDER,
                transport = TransportKind.UDP,
                localPort = portA,
                heartbeatIntervalMs = 300,
            ),
        )
        val linkB = CrossfireLink(
            testConfig(
                port = portA,
                role = Role.RECEIVER,
                transport = TransportKind.UDP,
                localPort = portB,
                heartbeatIntervalMs = 300,
            ),
            onMessage = { receivedOnB += it },
        )
        try {
            linkA.start()
            linkB.start()
            assertTrue(
                "A 应完成 UDP 握手：${linkA.state.value}",
                waitUntil(5000) { linkA.state.value is ConnectionState.CONNECTED },
            )
            assertTrue(
                "B 应完成 UDP 握手：${linkB.state.value}",
                waitUntil(5000) { linkB.state.value is ConnectionState.CONNECTED },
            )
            assertEquals("test-local", linkB.stats.value.peerName)
            assertEquals("test-local", linkA.stats.value.peerName)

            assertTrue("A 应发出按键", linkA.sendKey(0x131, true))
            assertTrue(
                "B 应收到 A 的 UDP 按键",
                waitUntil(3000) { receivedOnB.any { it.type == MsgType.KEY } },
            )
            assertEquals(
                0x131,
                KeyPayload.fromBytes(receivedOnB.first { it.type == MsgType.KEY }.payload)!!.keyCode,
            )
            assertEquals(1, linkB.stats.value.receivedKeys)
        } finally {
            linkA.stop()
            linkB.stop()
        }
    }

    /**
     * 缺陷 D-T4-UDP-1 的回归用例（当前 FAIL，断言的是正确行为）。
     *
     * 场景：A 先绑定并启动，B 晚 600ms 才绑定。A 的首批 HELLO 全丢在 B 未 bind 的端口上；
     * 随后 A 收到 B 的 HELLO 进入 CONNECTED，但 CrossfireLink.serve() 只发 HEARTBEAT、
     * handle(HELLO) 也不回 HELLO —— 于是 B 永远收不到 A 的 HELLO，一直 HANDSHAKING → 超时重连。
     * 双机实测（B 晚 11 秒启动）复现同样症状：B 重连 35 次、已接收 0 条。
     */
    @Test
    fun `UDP 接收端晚启动时两端都必须完成握手`() {
        val portA = freeUdpPort()
        val portB = freeUdpPort()
        val linkA = CrossfireLink(
            testConfig(
                port = portB,
                role = Role.SENDER,
                transport = TransportKind.UDP,
                localPort = portA,
                heartbeatIntervalMs = 200,
                heartbeatTimeoutCount = 3,
            ),
        )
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
            linkA.start()
            Thread.sleep(600) // B 晚启动：A 的首批 HELLO 丢在 B 尚未 bind 的端口上
            linkB.start()
            val aOk = waitUntil(5000) { linkA.state.value is ConnectionState.CONNECTED }
            val bOk = waitUntil(5000) { linkB.state.value is ConnectionState.CONNECTED }
            assertTrue("A 应完成握手：${linkA.state.value}", aOk)
            assertTrue(
                "B 也必须完成握手；对端先启动不应让 B 永远握不上：${linkB.state.value}",
                bOk,
            )
        } finally {
            linkA.stop()
            linkB.stop()
        }
    }
}
