package icu.wldwz.gamepadmapper.protocol.transport

/**
 * 互射链路状态机（T4）。
 *
 * 只描述**链路**，不含业务：收到按键之后干什么由上层决定。
 *
 * ```
 * IDLE ──start()──> CONNECTING ──连上──> HANDSHAKING ──HELLO 通过──> CONNECTED
 *   ^                   ^                     │                        │
 *   │                   │                     └──失败/超时──┐          │ 断开/超时/协议错
 *   │                   └──────RECONNECTING <───────────────┴──────────┘
 *   │                              │（超过最大次数）
 *   └──stop()──────────────────  FAILED(reason)
 * ```
 *
 * [FAILED] 与 [RECONNECTING] 都必须带**原因**：需求书明确要求"不许静默失败"，
 * UI 上"已连接"这三个字只在 [CONNECTED] 时允许出现。
 */
sealed interface ConnectionState {

    /** 给 UI 直接用的诚实文案。 */
    val description: String

    /** 是否处于"用户以为在连着"的活跃区间（决定按钮显示连接还是断开）。 */
    val isActive: Boolean

    /** 尚未启动，或已主动断开。 */
    data object IDLE : ConnectionState {
        override val description: String = "未连接"
        override val isActive: Boolean = false
    }

    /** 正在建立底层连接（TCP connect / accept，UDP bind）。 */
    data object CONNECTING : ConnectionState {
        override val description: String = "正在连接…"
        override val isActive: Boolean = true
    }

    /** 连接已建立，正在交换 HELLO。 */
    data object HANDSHAKING : ConnectionState {
        override val description: String = "握手中…（等待对端 HELLO）"
        override val isActive: Boolean = true
    }

    data object CONNECTED : ConnectionState {
        override val description: String = "已连接"
        override val isActive: Boolean = true
    }

    /**
     * 已断开，正在自动重连。
     *
     * @param attempt 第几次重连（从 1 开始，重连成功后归零）
     * @param reason 上一次断开的原因（必须显示，不许只写"重连中"）
     * @param delayMs 本次退避等待时长
     */
    data class RECONNECTING(
        val attempt: Int,
        val reason: String,
        val delayMs: Long,
    ) : ConnectionState {
        override val description: String
            get() = "已断开（$reason），第 $attempt 次重连将在 ${delayMs}ms 后开始"
        override val isActive: Boolean = true
    }

    /** 彻底失败，不再自动重试。`reason` 必须原样显示给用户。 */
    data class FAILED(val reason: String) : ConnectionState {
        override val description: String = "连接失败：$reason"
        override val isActive: Boolean = false
    }

    /** 用户主动断开。 */
    data object CLOSED : ConnectionState {
        override val description: String = "已断开"
        override val isActive: Boolean = false
    }
}

/**
 * 链路计数器。UI 上"已发送 / 已接收 / 重连次数 / 最近错误"四个数字全部来自这里。
 *
 * 只统计**业务消息**（`KEY`），`HELLO` / `HEARTBEAT` 不计入 ——
 * 否则每秒一次心跳会让数字看着很热闹，反而看不出真实按键量。
 */
data class LinkStats(
    val sentKeys: Int = 0,
    val receivedKeys: Int = 0,
    /** 已发出的连通性测试包数（[icu.wldwz.gamepadmapper.protocol.MsgType.TEST]）。 */
    val sentTests: Int = 0,
    /** 已收到的测试包数。**测试包绝不进注入路径**，只用来证明链路通。 */
    val receivedTests: Int = 0,
    /** 最近一个收到的测试包里的序号（-1 表示还没收到过）。 */
    val lastTestSeq: Int = -1,
    /**
     * 发出过的 HELLO 帧数（含握手首发、握手重发、UDP 握手补发）。
     *
     * 用来在单测里钉住"补发有上限、不会 ping-pong 风暴"这条约束。
     */
    val sentHellos: Int = 0,
    /** 收到过的 HELLO 帧数。 */
    val receivedHellos: Int = 0,
    val reconnectCount: Int = 0,
    /** 被丢弃的坏包 / 重复包数（UDP 专用语义；TCP 上出现即说明协议有问题）。 */
    val droppedFrames: Int = 0,
    /** 最近一次错误原因，成功握手后清空。 */
    val lastError: String? = null,
    /** 对端自报的设备名（握手后才有）。 */
    val peerName: String? = null,
    /** 对端自报的角色（握手后才有）。 */
    val peerRole: Role? = null,
)
