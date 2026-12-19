package icu.wldwz.gamepadmapper.crossfire

import icu.wldwz.gamepadmapper.protocol.transport.ConnectionState
import icu.wldwz.gamepadmapper.protocol.transport.CrossfireConfig
import icu.wldwz.gamepadmapper.protocol.transport.LinkStats
import icu.wldwz.gamepadmapper.protocol.transport.Role
import icu.wldwz.gamepadmapper.protocol.transport.TransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 界面文案的纯逻辑测试。
 *
 * 这是"状态文案要诚实"这条要求的唯一可自动化护栏：
 * 只要 `FAILED` 的文案里混进了"已连接"，或者原因被吞掉，这里就会红。
 */
class CrossfireTextTest {

    @Test
    fun `FAILED 必须显示原因且绝不出现已连接`() {
        val state = ConnectionState.FAILED("握手超时：3000ms 内未收到对端 HELLO")
        val line = CrossfireText.statusLine(state, LinkStats())

        assertTrue("必须带上原因：$line", line.contains("握手超时"))
        assertFalse("连接失败时不许出现「已连接」：$line", line.contains("已连接"))
        assertTrue(line.contains("失败"))
    }

    @Test
    fun `CONNECTED 才允许出现已连接`() {
        val line = CrossfireText.statusLine(ConnectionState.CONNECTED, LinkStats())
        assertTrue(line.contains("已连接"))

        // 其它状态一律不许出现"已连接"
        val others = listOf(
            ConnectionState.IDLE,
            ConnectionState.CONNECTING,
            ConnectionState.HANDSHAKING,
            ConnectionState.CLOSED,
            ConnectionState.RECONNECTING(1, "对端关闭连接", 300),
            ConnectionState.FAILED("端口被占用"),
        )
        others.forEach { state ->
            assertFalse(
                "$state 的文案不许出现「已连接」：${state.description}",
                CrossfireText.statusLine(state, LinkStats()).contains("已连接"),
            )
        }
    }

    @Test
    fun `CONNECTED 时显示对端设备名`() {
        val line = CrossfireText.statusLine(
            ConnectionState.CONNECTED,
            LinkStats(peerName = "PC-01", peerRole = Role.RECEIVER),
        )
        assertTrue(line.contains("PC-01"))
    }

    @Test
    fun `RECONNECTING 显示次数与退避时长`() {
        val line = CrossfireText.statusLine(
            ConnectionState.RECONNECTING(3, "心跳超时", 1200),
            LinkStats(reconnectCount = 2),
        )
        assertTrue(line.contains("第 3 次"))
        assertTrue(line.contains("1200ms"))
        assertTrue(line.contains("心跳超时"))
    }

    @Test
    fun `失败提示只在 FAILED 时出现`() {
        assertNull(CrossfireText.failureHint(ConnectionState.CONNECTED, LinkStats()))
        assertNull(CrossfireText.failureHint(ConnectionState.RECONNECTING(1, "x", 100), LinkStats()))
        val hint = CrossfireText.failureHint(ConnectionState.FAILED("连接被拒绝"), LinkStats())
        assertTrue(hint!!.contains("地址"))
    }

    @Test
    fun `失败提示不重复状态行里已有的原因`() {
        val state = ConnectionState.FAILED("连接被拒绝")
        val hint = CrossfireText.failureHint(state, LinkStats(lastError = "连接被拒绝"))!!
        assertFalse("原因重复两遍会让用户以为出了两个错：$hint", hint.contains("最近一次错误"))
    }

    @Test
    fun `端点摘要默认展示 127001 与 19528`() {
        val line = CrossfireText.endpointLine(CrossfireConfig())
        assertTrue(line.contains("127.0.0.1"))
        assertTrue(line.contains("19528"))
        assertTrue(line.contains(Role.SENDER.label))
        assertTrue(line.contains(TransportKind.UDP.label))
    }

    @Test
    fun `端点摘要接受任意主机名（模拟器宿主别名 10022 也能显示）`() {
        val line = CrossfireText.endpointLine(
            CrossfireConfig(peerHost = "10.0.2.2", peerPort = 19528, transport = TransportKind.UDP),
        )
        assertTrue(line.contains("10.0.2.2"))
        assertTrue(line.contains("19528"))
        assertTrue(line.contains("UDP"))
    }

    @Test
    fun `监听模式端点摘要显示监听端口`() {
        val line = CrossfireText.endpointLine(
            CrossfireConfig(
                role = Role.RECEIVER,
                transport = TransportKind.TCP,
                listen = true,
                peerPort = 19527,
            ),
        )
        assertTrue(line.contains("监听 19527"))
        assertTrue(line.contains(Role.RECEIVER.label))
    }

    @Test
    fun `计数器行同时给出收发与重连次数`() {
        val line = CrossfireText.countersLine(
            LinkStats(sentKeys = 12, receivedKeys = 34, reconnectCount = 5),
        )
        assertTrue(line.contains("已发送 12 条"))
        assertTrue(line.contains("已接收 34 条"))
        assertTrue(line.contains("重连 5 次"))
    }

    @Test
    fun `UDP 说明必须写明没有重传`() {
        val hint = CrossfireText.transportHint(TransportKind.UDP)
        assertTrue("不能把 UDP 说成可靠传输：$hint", hint.contains("没有重传"))
    }

    @Test
    fun `默认配置是 UDP 19528 发送端`() {
        val config = CrossfireConfig()
        assertEquals(TransportKind.UDP, config.transport)
        assertEquals(19528, config.effectivePeerPort)
        assertEquals(Role.SENDER, config.role)
        // 默认没有配对码，必须要求填写 —— 这是唯一鉴权，不能默认放行
        assertTrue(config.validate()!!.contains("配对码"))
    }

    @Test
    fun `测试包行与按键行分开`() {
        val line = CrossfireText.countersLine(
            LinkStats(sentKeys = 2, receivedKeys = 3, reconnectCount = 1, sentTests = 5, receivedTests = 4),
        )
        assertTrue(line.contains("按键"))
        assertTrue(line.contains("已接收 3 条"))

        val testLine = CrossfireText.testLine(
            LinkStats(sentTests = 5, receivedTests = 4, lastTestSeq = 42),
        )
        assertTrue(testLine.contains("测试包"))
        assertTrue(testLine.contains("已发送 5 条"))
        assertTrue(testLine.contains("已接收 4 条"))
        assertTrue("最近序号要看得见", testLine.contains("42"))
        assertFalse("测试包行不能混进按键计数", testLine.contains("按键"))
    }

    @Test
    fun `没发过测试包时也要诚实说明`() {
        assertTrue(CrossfireText.testLine(LinkStats()).contains("尚未"))
    }

    @Test
    fun `配对码与发现说明要写清能力边界`() {
        assertTrue(CrossfireText.pairingHint(Role.RECEIVER).contains("告诉发送端"))
        assertTrue(CrossfireText.pairingHint(Role.SENDER).contains("填"))
        assertTrue(CrossfireText.discoveryHint().contains("19529"))
        assertTrue("手动输入不能被发现功能取代", CrossfireText.discoveryHint().contains("手动输入"))
    }

    @Test
    fun `切换传输时端口跟着默认值走`() {
        val udp = CrossfireConfig()
        val tcp = udp.withTransport(TransportKind.TCP)
        assertEquals(19527, tcp.peerPort)

        val back = tcp.withTransport(TransportKind.UDP)
        assertEquals(19528, back.peerPort)

        // 用户手填过端口就不该被覆盖
        val custom = udp.copy(peerPort = 20000).withTransport(TransportKind.TCP)
        assertEquals(20000, custom.peerPort)
    }

    @Test
    fun `配置自检拦住空地址与非法端口`() {
        assertTrue(CrossfireConfig(peerHost = "").validate()!!.contains("地址"))
        assertTrue(CrossfireConfig(peerPort = 70000).validate()!!.contains("端口"))
    }
}
