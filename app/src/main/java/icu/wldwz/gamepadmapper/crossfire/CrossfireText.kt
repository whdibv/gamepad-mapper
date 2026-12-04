package icu.wldwz.gamepadmapper.crossfire

import icu.wldwz.gamepadmapper.protocol.transport.ConnectionState
import icu.wldwz.gamepadmapper.protocol.transport.CrossfireConfig
import icu.wldwz.gamepadmapper.protocol.transport.LinkStats
import icu.wldwz.gamepadmapper.protocol.transport.Role
import icu.wldwz.gamepadmapper.protocol.transport.TransportKind

/**
 * 互射界面的**全部文案**，抽成纯函数。
 *
 * 理由有两个：
 * 1. 文案必须诚实（`FAILED` 要显示原因、不能出现"已连接"），这是需求书点名的验收点，
 *    只有抽出来才好在纯 JVM 单测里钉住；
 * 2. Composable 里塞一堆字符串拼接，改文案时很容易把状态判断也改坏。
 */
internal object CrossfireText {

    /** 状态主行：一句话说清"现在到底连上没有"。 */
    fun statusLine(state: ConnectionState, stats: LinkStats): String = when (state) {
        is ConnectionState.FAILED -> state.description
        is ConnectionState.RECONNECTING -> state.description
        ConnectionState.CONNECTED ->
            stats.peerName?.let { "已连接 · $it" } ?: "已连接"

        else -> state.description
    }

    /** 端点摘要：让用户一眼看到"本端是谁、往哪连"。 */
    fun endpointLine(config: CrossfireConfig): String {
        val local = when (config.transport) {
            TransportKind.TCP ->
                if (config.listen) "监听 ${config.effectiveLocalPort}" else "本机端口自动分配"

            TransportKind.UDP -> "本机端口 ${config.effectiveLocalPort}"
        }
        return "${config.role.label} · ${config.transport.label} · $local → " +
            "${config.peerHost}:${config.effectivePeerPort}"
    }

    /** 计数器行：按键与重连次数。测试包单独一行，避免混淆。 */
    fun countersLine(stats: LinkStats): String =
        "按键 已发送 ${stats.sentKeys} 条 · 已接收 ${stats.receivedKeys} 条 · 重连 ${stats.reconnectCount} 次"

    /** 测试包行（连通性自检，绝不触发注入）。 */
    fun testLine(stats: LinkStats): String =
        if (stats.sentTests == 0 && stats.receivedTests == 0) {
            "测试包 尚未发送 / 接收"
        } else {
            val seq = if (stats.lastTestSeq < 0) "—" else stats.lastTestSeq.toString()
            "测试包 已发送 ${stats.sentTests} 条 · 已接收 ${stats.receivedTests} 条 · 最近序号 $seq"
        }

    /**
     * 失败时的补充说明；非失败状态返回 `null`（不占版面）。
     *
     * 注意这里**不重复**原因本身 —— 原因已经在 [statusLine] 里，重复只会让用户以为出了两个错。
     */
    fun failureHint(state: ConnectionState, stats: LinkStats): String? = when (state) {
        is ConnectionState.FAILED -> buildString {
            append("请检查地址、端口，以及对端是否已启动。")
            stats.lastError?.takeIf { it != state.reason }?.let { append("最近一次错误：$it") }
        }

        else -> null
    }

    /** 角色说明：写清"这个角色到底会做什么"，避免选错之后一脸懵。 */
    fun roleHint(role: Role): String = when (role) {
        Role.SENDER -> "把本机被映射的按键发给对端；对端负责注入。"
        Role.RECEIVER -> "接收对端按键并在本机注入；需要 Shizuku / Root 档位才注入得动。"
    }

    /** 传输说明：把 UDP 的可靠性边界写在用户看得见的地方。 */
    fun transportHint(transport: TransportKind): String = when (transport) {
        TransportKind.TCP -> "TCP 有序可靠，丢包会自动重传；默认端口 19527。"
        TransportKind.UDP -> "UDP 延迟更低但没有重传：丢包/乱序/重复都可能发生，只保证坏包不会拖垮链路。默认端口 19528。"
    }

    /** 配对码说明。 */
    fun pairingHint(role: Role): String = when (role) {
        Role.SENDER -> "填对端接收端界面上显示的 6 位数字；填错会被明确拒绝，不会静默连上。"
        Role.RECEIVER -> "把这 6 位数字告诉发送端。每次会话都能「换一个」，旧的连接不会受影响。"
    }

    /** 发现说明。 */
    fun discoveryHint(): String =
        "UDP 19529 端口广播扫描约 3 秒；点结果即填入地址。也可以像上面一样手动输入任意 host:port。"
}
