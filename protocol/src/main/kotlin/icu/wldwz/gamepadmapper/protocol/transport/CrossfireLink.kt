package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.KeyPayload
import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import icu.wldwz.gamepadmapper.protocol.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** 链路断开了，但**可以重连**（对端关闭、超时、连接被拒、协议瞬断）。 */
class LinkLostException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * 不可重试的失败（版本不匹配、角色冲突、配置非法）。
 *
 * 这类错误重连一万次也是同样的结果，只会让用户对着"重连中"空等 ——
 * 所以直接进 [ConnectionState.FAILED] 并把原因摆到界面上。
 */
class FatalLinkException(message: String) : IOException(message)

/**
 * 多端互射链路（T4 / 需求书 P0-3）。
 *
 * 职责只有三件：**建连 + 握手 + 心跳**，然后按帧收发；断了自己按退避重连。
 * 收到的业务消息通过 [onMessage] 抛给上层，本类不碰按键、不碰注入。
 *
 * 线程模型（刻意保持简单，只有一个工作线程）：
 * ```
 * worker 线程：connect → handshake → 读循环（读超时用于发心跳/判超时）→ 失败 → 退避 → 重连
 * 任意线程：  sendKey() / send()  → 加锁写 socket
 * ```
 * 读与写分属不同线程但共用 socket，写侧由 [FrameChannel] 内部加锁；
 * 读侧用 `soTimeout` 轮询而不是"读线程 + 心跳线程"，避免两个线程同时操作同一个流。
 *
 * **单向互射**：本端角色决定行为，双向（同时收发业务帧）尚未实现，
 * 见 [CrossfireLink] 文件末尾的 TODO。
 */
class CrossfireLink(
    private val config: CrossfireConfig,
    private val clock: Clock = Clock.SYSTEM,
    private val sleeper: Sleeper = Sleeper.REAL,
    private val onMessage: (Message) -> Unit = {},
) {

    private val seq = AtomicInteger(0)

    /** 状态与 running 的互斥点：保证"停止"之后不会再有线程把状态改回去。 */
    private val stateLock = Any()

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.IDLE)

    /** 对外状态机。UI 直接 collect。 */
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _stats = MutableStateFlow(LinkStats())

    /** 对外计数器（已发送 / 已接收 / 重连次数 / 最近错误）。 */
    val stats: StateFlow<LinkStats> = _stats.asStateFlow()

    @Volatile
    private var running = false

    @Volatile
    private var channel: FrameChannel? = null

    /** LISTEN 模式下用于唤醒 accept 的句柄。 */
    @Volatile
    private var serverSocket: ServerSocket? = null

    private var worker: Thread? = null

    /**
     * 读轮询周期：心跳间隔的一半，夹在 [MIN_POLL_MS, MAX_POLL_MS] 之间。
     *
     * 既保证心跳/超时判定够准时（误差不超过一个周期），又不会把 CPU 空转打满。
     */
    private val pollIntervalMs: Long =
        (config.heartbeatIntervalMs / 2).coerceIn(MIN_POLL_MS, MAX_POLL_MS)

    /**
     * 本会话的 HELLO 帧（含**已校验过的同一份配对码**）。
     *
     * 进入 CONNECTED 后的补发一律**原样复用**这个对象：
     * 既不重新生成码（不会把已连接的对端踢掉），seq 也保持不变（UDP 弱去重按 seq 生效）。
     */
    private var sessionHello: Message? = null

    /** 当前状态快照（非 Flow 访问，便于日志）。 */
    val currentState: ConnectionState get() = _state.value

    /** 启动链路。重复调用安全（已在运行则忽略）。 */
    fun start() {
        config.validate()?.let { reason ->
            _state.value = ConnectionState.FAILED(reason)
            return
        }
        synchronized(stateLock) {
            if (running) return
            running = true
            _state.value = ConnectionState.CONNECTING
        }
        _stats.value = LinkStats()
        val thread = Thread({ runLoop() }, "gpm-crossfire-${config.role.name.lowercase()}")
        thread.isDaemon = true
        worker = thread
        thread.start()
    }

    /**
     * 主动断开。
     *
     * 已经处于 [ConnectionState.FAILED] 时不覆盖状态 —— 失败原因要留在界面上，
     * 不能被一次"断开"擦成"已断开"。
     */
    fun stop() {
        synchronized(stateLock) {
            if (!running) return
            running = false
            _state.value = ConnectionState.CLOSED
        }
        closeChannel()
        // 唤醒还在退避等待里的 worker，让它立刻看到 running=false
        worker?.interrupt()
        worker = null
    }

    /** 释放资源（等价于 [stop]，语义上给"进程退出/Activity 销毁"用）。 */
    fun release() {
        stop()
    }

    /**
     * 发一个按键事件。
     *
     * @return false 表示当前没连上或写失败（调用方不必重试：链路会自己重连）。
     */
    fun sendKey(keyCode: Int, isDown: Boolean): Boolean {
        val ok = writeFrame(Message(MsgType.KEY, nextSeq(), KeyPayload(keyCode, isDown).toBytes()))
        if (ok) _stats.update { it.copy(sentKeys = it.sentKeys + 1) }
        return ok
    }

    /** 发任意消息（供后续扩展 AXIS / TOUCH 用）。 */
    fun send(message: Message): Boolean = writeFrame(message)

    /**
     * 发一个连通性测试包（T4 第二步）。
     *
     * 负载 = `seq i32 + 发送时刻 i64`，对端只计数、**不注入**。
     * 存在的理由：没有 root 的档位注不进触摸、没有 evdev 的档位捕获不到按键，
     * 那时"链路到底通不通"用按键是证明不了的。
     */
    fun sendTestPacket(): Boolean {
        val testSeq = nextSeq()
        val payload = java.nio.ByteBuffer.allocate(TEST_PAYLOAD_SIZE)
            .order(java.nio.ByteOrder.BIG_ENDIAN)
            .putInt(testSeq)
            .putLong(clock.nowMs())
            .array()
        val sent = writeFrame(Message(MsgType.TEST, testSeq, payload))
        if (sent) _stats.update { it.copy(sentTests = it.sentTests + 1) }
        return sent
    }

    // ------------------------------------------------------------ 工作线程

    private fun runLoop() {
        var attempt = 0
        while (running) {
            try {
                val ch = openChannel()
                channel = ch
                handshake(ch)
                attempt = 0
                serve(ch)
                if (!running) break
                throw LinkLostException("对端关闭连接")
            } catch (t: Throwable) {
                closeChannel()
                if (!running) break
                val reason = t.describe()
                _stats.update { it.copy(lastError = reason) }

                if (t is FatalLinkException) {
                    publish(ConnectionState.FAILED(reason))
                    running = false
                    break
                }

                attempt++
                if (attempt > config.reconnectMaxAttempts) {
                    publish(ConnectionState.FAILED("重连 ${config.reconnectMaxAttempts} 次仍失败：$reason"))
                    running = false
                    break
                }
                val delay = Backoff.delayFor(attempt, config.reconnectBaseDelayMs, config.reconnectMaxDelayMs)
                _stats.update { it.copy(reconnectCount = it.reconnectCount + 1) }
                publish(ConnectionState.RECONNECTING(attempt, reason, delay))
                sleepQuietly(delay)
            }
        }
    }

    private fun openChannel(): FrameChannel {
        publish(ConnectionState.CONNECTING)
        return when (config.transport) {
            TransportKind.TCP -> openTcp()
            TransportKind.UDP -> openUdp()
        }
    }

    private fun openTcp(): FrameChannel {
        if (!config.listen) {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(
                InetSocketAddress(config.peerHost, config.effectivePeerPort),
                config.connectTimeoutMs,
            )
            socket.soTimeout = pollIntervalMs.toInt()
            return TcpFrameChannel(socket, config.maxPayloadBytes)
        }

        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(config.effectiveLocalPort))
        server.soTimeout = pollIntervalMs.toInt()
        serverSocket = server
        try {
            while (running) {
                try {
                    val socket = server.accept()
                    socket.tcpNoDelay = true
                    socket.soTimeout = pollIntervalMs.toInt()
                    return TcpFrameChannel(socket, config.maxPayloadBytes)
                } catch (e: SocketTimeoutException) {
                    // 定期醒来看看是不是已经要求停止了
                }
            }
            throw LinkLostException("监听已取消")
        } finally {
            serverSocket = null
            runCatching { server.close() }
        }
    }

    private fun openUdp(): FrameChannel {
        val socket = DatagramSocket(config.effectiveLocalPort)
        // 低延迟：请求 IP 层的 IPTOS_LOWDELAY（0x10），让路由器/驱动优先转发而不是攒批。
        // 不保证一定生效（需要网络栈支持），失败时忽略。
        runCatching { socket.trafficClass = 0x10 }
        socket.soTimeout = pollIntervalMs.toInt()
        val peer = InetSocketAddress(config.peerHost, config.effectivePeerPort)
        return UdpFrameChannel(socket, peer, config.maxPayloadBytes)
    }

    /**
     * 握手：互发 `HELLO`，收到对端 `HELLO` 并校验通过才算连上。
     *
     * 为什么不是"我先听你说"：两端都可能先发，对称实现最简单；
     * UDP 下首包丢失是常态，所以 HELLO 会按心跳间隔重发。
     */
    private fun handshake(ch: FrameChannel) {
        publish(ConnectionState.HANDSHAKING)
        val local = HelloPayload(
            version = Protocol.VERSION,
            deviceName = config.deviceName,
            role = config.role,
            pairingCode = config.pairingCode,
        )
        val hello = Message(MsgType.HELLO, nextSeq(), local.toBytes())
        sessionHello = hello
        sendHello(hello)

        val peer = awaitPeerHello(ch, hello)
        // 版本/角色/配对码不合 = 配置或安全问题，重连没有意义 → Fatal
        Handshake.validate(config.role, Protocol.VERSION, config.pairingCode, peer)
            ?.let { throw FatalLinkException(it) }

        _stats.update {
            it.copy(peerName = peer.deviceName, peerRole = peer.role, lastError = null)
        }
        publish(ConnectionState.CONNECTED)
    }

    /** 等对端 HELLO，期间按心跳间隔重发自己的 HELLO。 */
    private fun awaitPeerHello(ch: FrameChannel, hello: Message): HelloPayload {
        var lastHelloAt = clock.nowMs()
        val deadline = lastHelloAt + config.handshakeTimeoutMs

        while (true) {
            if (!running) throw LinkLostException("已停止")
            val now = clock.nowMs()
            if (now > deadline) {
                throw LinkLostException("握手超时：${config.handshakeTimeoutMs}ms 内未收到对端 HELLO")
            }
            when (val result = ch.receive()) {
                is ReceiveResult.Frame -> when (result.message.type) {
                    MsgType.HELLO -> return HelloPayload.fromBytes(result.message.payload)
                        ?: throw ProtocolException(
                            "对端 HELLO 负载无法解析（${result.message.payload.size} 字节）",
                        )

                    MsgType.BYE -> throw LinkLostException("对端在握手期断开（BYE）")
                    // 握手期的业务帧/心跳一律丢弃：还没有确定对端身份，不能投递给上层
                    else -> Unit
                }

                ReceiveResult.NoData -> {
                    if (now - lastHelloAt >= config.heartbeatIntervalMs) {
                        sendHello(hello)
                        lastHelloAt = now
                    }
                }

                ReceiveResult.Closed -> throw LinkLostException("握手期对端关闭连接")
                is ReceiveResult.Corrupt -> _stats.update {
                    it.copy(droppedFrames = it.droppedFrames + 1)
                }
            }
        }
    }

    /** 已连接后的读循环：投递业务帧、发心跳、判超时。 */
    private fun serve(ch: FrameChannel) {
        var lastReceivedAt = clock.nowMs()
        var lastHeartbeatAt = 0L
        var lastSeq = Int.MIN_VALUE

        // ---- UDP 握手补发的窗口（D-T4-UDP-1）----
        // 进入 CONNECTED 后仍短暂发 HELLO：晚 bind / 重连窗口内漏掉首轮 HELLO 的对端
        // 只有收到我们的 HELLO 才能完成握手，否则它会一直 HANDSHAKING，而我们已经"假连接"。
        val connectedAt = clock.nowMs()
        var lastHelloAt = connectedAt
        var helloBoostLeft = HELLO_BOOST_COUNT

        while (running) {
            val result = ch.receive()

            if (result is ReceiveResult.Frame) {
                val now = clock.nowMs()
                lastReceivedAt = now
                val message = result.message
                // UDP 弱去重：只丢"紧接着重复的同一个 seq"，不做重排序。
                // **HELLO 例外**：晚 bind 的对端会重发同一个 HELLO 对象（seq 不变），
                // 若这里把重复 HELLO 当成重复帧丢掉，我们就永远不会回发，缺陷依旧。
                val duplicate = config.transport == TransportKind.UDP &&
                    message.seq == lastSeq &&
                    message.type != MsgType.HELLO
                lastSeq = message.seq
                if (duplicate) {
                    _stats.update { it.copy(droppedFrames = it.droppedFrames + 1) }
                } else {
                    // 对端还在握手期？回一条自己的 HELLO 帮它完成（UDP 专用、有节流与窗口）。
                    if (config.transport == TransportKind.UDP &&
                        message.type == MsgType.HELLO &&
                        now - connectedAt <= HELLO_REPLY_WINDOW_MS &&
                        now - lastHelloAt >= HELLO_REPLY_THROTTLE_MS
                    ) {
                        val hello = sessionHello
                        if (hello != null && sendHello(hello)) lastHelloAt = now
                    }
                    handle(message)
                }
                continue
            }

            if (result is ReceiveResult.Corrupt) {
                // UDP 坏包：丢这一个包，链路继续。绝不因此断开
                _stats.update {
                    it.copy(
                        droppedFrames = it.droppedFrames + 1,
                        lastError = "坏包已丢弃：${result.reason}",
                    )
                }
                continue
            }

            if (result is ReceiveResult.Closed) throw LinkLostException("对端关闭连接")

            // ---- NoData：轮询节拍，在这里做心跳与超时 ----
            val now = clock.nowMs()
            if (HeartbeatPolicy.isTimedOut(
                    nowMs = now,
                    lastReceivedMs = lastReceivedAt,
                    intervalMs = config.heartbeatIntervalMs,
                    missCount = config.heartbeatTimeoutCount,
                )
            ) {
                val timeoutMs = config.heartbeatIntervalMs * config.heartbeatTimeoutCount
                throw LinkLostException("心跳超时：${timeoutMs}ms 内未收到对端任何消息")
            }
            if (HeartbeatPolicy.shouldSendHeartbeat(now, lastHeartbeatAt, config.heartbeatIntervalMs)) {
                ch.send(Message(MsgType.HEARTBEAT, nextSeq()))
                lastHeartbeatAt = now
            }
            // 额外保险：主动补发 3 个心跳周期的 HELLO，覆盖对端首轮全丢的情况。
            // 与上面的"收到 HELLO 才回"共用 lastHelloAt 节流，因此不会形成风暴。
            if (config.transport == TransportKind.UDP &&
                helloBoostLeft > 0 &&
                now - connectedAt <= HELLO_REPLY_WINDOW_MS &&
                now - lastHelloAt >= config.heartbeatIntervalMs
            ) {
                val hello = sessionHello
                if (hello != null && sendHello(hello)) {
                    lastHelloAt = now
                    helloBoostLeft--
                }
            }
        }
    }

    /** 统一发 HELLO 并计数：补发必须走这里，便于单测断言"有上限、不成风暴"。 */
    private fun sendHello(hello: Message): Boolean {
        val sent = writeFrame(hello)
        if (sent) _stats.update { it.copy(sentHellos = it.sentHellos + 1) }
        return sent
    }

    private fun handle(message: Message) {
        when (message.type) {
            MsgType.HEARTBEAT, MsgType.ACK -> Unit

            MsgType.HELLO -> HelloPayload.fromBytes(message.payload)?.let { peer ->
                // 只更新展示信息，**不改状态**：重复 HELLO 绝不能把 CONNECTED 拖回 HANDSHAKING
                _stats.update {
                    it.copy(
                        peerName = peer.deviceName,
                        peerRole = peer.role,
                        receivedHellos = it.receivedHellos + 1,
                    )
                }
            }

            MsgType.KEY -> {
                _stats.update { it.copy(receivedKeys = it.receivedKeys + 1) }
                onMessage(message)
            }

            MsgType.TEST -> {
                // 只计数、**不投给上层**：测试包绝不能触发注入，否则验收时等于乱按键
                val testSeq = if (message.payload.size >= 4) {
                    java.nio.ByteBuffer.wrap(message.payload)
                        .order(java.nio.ByteOrder.BIG_ENDIAN)
                        .int
                } else {
                    message.seq
                }
                _stats.update {
                    it.copy(receivedTests = it.receivedTests + 1, lastTestSeq = testSeq)
                }
            }

            MsgType.BYE -> throw LinkLostException("对端主动断开（BYE）")

            // 发现协议只走 UDP 19529，不该出现在业务链路上；真收到就忽略
            MsgType.DISCOVER, MsgType.ANNOUNCE -> Unit

            MsgType.AXIS, MsgType.TOUCH -> onMessage(message)
        }
    }

    // ------------------------------------------------------------ 收发与状态

    private fun writeFrame(message: Message): Boolean {
        val ch = channel ?: return false
        return try {
            ch.send(message)
            true
        } catch (t: Throwable) {
            // 写失败说明链路已坏：关掉 socket 让读循环立刻发现并走重连，而不是半死不活地挂着
            _stats.update { it.copy(lastError = "发送失败：${t.describe()}") }
            closeChannel()
            false
        }
    }

    private fun closeChannel() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        val ch = channel
        channel = null
        runCatching { ch?.close() }
    }

    /** 只有 running 时才允许发布状态，避免"停止之后状态又被 worker 改回去"。 */
    private fun publish(next: ConnectionState) {
        synchronized(stateLock) {
            if (running || next is ConnectionState.FAILED) _state.value = next
        }
    }

    private fun sleepQuietly(millis: Long) {
        try {
            sleeper.sleep(millis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun nextSeq(): Int = seq.incrementAndGet()

    private fun Throwable.describe(): String = message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

    private companion object {
        /** 轮询下限：再短就是空转。 */
        const val MIN_POLL_MS = 20L

        /** 轮询上限：再长心跳会明显滞后，3 秒超时判据就守不住了。 */
        const val MAX_POLL_MS = 250L

        /** 测试包负载：seq i32 + 发送时刻 i64。 */
        const val TEST_PAYLOAD_SIZE = 12

        /** UDP 收到 HELLO 后的回发节流：500ms 内不重复回，防 ping-pong 风暴。 */
        const val HELLO_REPLY_THROTTLE_MS = 500L

        /** 只在进入 CONNECTED 后前 5 秒内补发 HELLO，窗口一过彻底安静。 */
        const val HELLO_REPLY_WINDOW_MS = 5000L

        /** 进 CONNECTED 后按心跳周期主动补发的 HELLO 次数（额外保险）。 */
        const val HELLO_BOOST_COUNT = 3
    }
}

// TODO(T4+ 双向互射)：当前一个链路只有一个角色，SENDER 只发、RECEIVER 只收。
//  真正的双向需要：① 握手时允许 role=DUAL；② 收发两个方向各自维护 seq 与去重窗口；
//  ③ 上层按"事件来源"打标，避免 A→B→A 的转发回环。本任务只做单向，接口已按可扩展形状留好
//  （[CrossfireLink.sendKey] 与 [CrossfireLink.onMessage] 本就是对称的两条路）。
