package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Protocol
import kotlinx.serialization.Serializable

/**
 * 互射配置。整份对象会被持久化成 JSON（Android 侧 `crossfire.json`），
 * PC 端复用同一份代码时也读同一套字段。
 *
 * 默认值即"开箱可用"：UDP（延迟最低）、连本机 19528、本端发送。
 */
@Serializable
data class CrossfireConfig(
    val role: Role = Role.SENDER,
    val transport: TransportKind = TransportKind.UDP,
    /** 对端地址（DIAL 模式）或本机监听地址（LISTEN 模式下仍用于展示）。 */
    val peerHost: String = DEFAULT_PEER_HOST,
    /** 对端端口。UDP 默认 19528（默认传输），TCP 默认 19527。 */
    val peerPort: Int = Protocol.DEFAULT_UDP_PORT,
    /**
     * 本机绑定端口；`0` 表示"跟着 [peerPort] 走"。
     *
     * 为什么需要单独一个字段：UDP 是**对称**的（两端各自 bind 同一个端口号），
     * 在单机上跑双实例测试时必须能分别指定，否则抢同一个端口。
     */
    val localPort: Int = 0,
    /**
     * 本机作为服务端监听，等待对端连入（仅 TCP 有效）。
     *
     * 存在的理由很实际：PC 当发送端时得由手机来听；而且设备侧自测只有这条路径
     * 能配合 `adb forward` + 宿主工具造出真实对端。UDP 无连接语义，此开关被忽略。
     */
    val listen: Boolean = false,
    /** 本端设备名，握手时告知对端，便于用户在 UI 上确认连的是谁。 */
    val deviceName: String = "Android",
    /**
     * 配对码（6 位数字）。
     *
     * 这是本协议**唯一**的鉴权手段：接收端生成并显示，发送端必须原样填进来，
     * 握手时两端比对，不一致直接拒绝连接。
     * 落在 JSON 里也是为了让验收/自动化能用 `run-as` 直接注入，不必在 UI 上敲。
     */
    val pairingCode: String = "",
    val heartbeatIntervalMs: Long = Protocol.HEARTBEAT_INTERVAL_MS,
    val heartbeatTimeoutCount: Int = Protocol.HEARTBEAT_TIMEOUT_COUNT,
    val handshakeTimeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    val reconnectBaseDelayMs: Long = Protocol.RECONNECT_BASE_DELAY_MS,
    val reconnectMaxDelayMs: Long = Protocol.RECONNECT_MAX_DELAY_MS,
    val reconnectMaxAttempts: Int = Protocol.RECONNECT_MAX_ATTEMPTS,
    /** 单帧 payload 上限，超过视为协议错误（与 [FrameReader] 的硬上限配合防 OOM）。 */
    val maxPayloadBytes: Int = FrameReader.DEFAULT_MAX_PAYLOAD_BYTES,
) {

    /** 实际监听的端口：显式配置优先，否则跟随 [peerPort]。 */
    val effectiveLocalPort: Int get() = if (localPort > 0) localPort else peerPort

    /** 实际连接的对端端口（防止 UI 留空导致 0 端口）。 */
    val effectivePeerPort: Int get() = if (peerPort > 0) peerPort else transport.defaultPort

    /**
     * 连接前的自检。返回**给用户看的中文原因**，`null` 表示可以连。
     *
     * 放在这里而不是 UI 里，是为了让 PC 端复用同一套校验、也让单测能直接覆盖。
     */
    fun validate(): String? = when {
        peerHost.isBlank() -> "对端地址不能为空"
        effectivePeerPort !in 1..65535 -> "对端端口 $peerPort 不合法（应为 1–65535）"
        effectiveLocalPort !in 1..65535 -> "本机端口 $localPort 不合法（应为 1–65535）"
        // 配对码是唯一的鉴权手段，没有码就不许连：宁可连不上，也不能裸奔
        pairingCode.isBlank() ->
            if (role == Role.SENDER) {
                "请填写配对码（对端接收端界面上显示的 6 位数字）"
            } else {
                "本机配对码为空，请点「换一个」生成"
            }

        !PairingCode.isValid(pairingCode) -> "配对码必须是 6 位数字，当前是「$pairingCode」"
        heartbeatIntervalMs <= 0 -> "心跳间隔必须为正数"
        heartbeatTimeoutCount <= 0 -> "心跳超时次数必须为正数"
        handshakeTimeoutMs <= 0 -> "握手超时必须为正数"
        reconnectBaseDelayMs <= 0 -> "重连退避基数必须为正数"
        reconnectMaxDelayMs < reconnectBaseDelayMs -> "重连退避上限不能小于基数"
        reconnectMaxAttempts < 0 -> "重连次数不能为负"
        maxPayloadBytes <= 0 -> "payload 上限必须为正数"
        else -> null
    }

    /** 切换传输方式时，若端口还停在另一种传输的默认值上，就跟着换过去。 */
    fun withTransport(next: TransportKind): CrossfireConfig {
        val keepPort = peerPort != transport.defaultPort && peerPort != next.defaultPort
        return copy(
            transport = next,
            peerPort = if (keepPort) peerPort else next.defaultPort,
        )
    }

    companion object {
        const val DEFAULT_PEER_HOST = "127.0.0.1"
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 3000L
        const val DEFAULT_CONNECT_TIMEOUT_MS = 3000
    }
}
