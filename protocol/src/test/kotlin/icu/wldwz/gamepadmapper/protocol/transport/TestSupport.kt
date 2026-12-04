package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import icu.wldwz.gamepadmapper.protocol.Protocol
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 测试用公共工具。
 *
 * 全部走**真实 socket**（绑定 127.0.0.1 的随机端口），不 mock —— 分帧、握手、心跳、重连
 * 这些问题恰恰只在真实字节流上才会暴露（半包怎么切、close 之后 read 返回什么、
 * accept 之后能否再 accept），mock 掉就全测不到。
 */
/** 测试统一使用的配对码。协议里配对码是唯一鉴权手段，所以测试也必须带上。 */
internal const val TEST_PAIRING_CODE = "123456"

internal fun waitUntil(timeoutMs: Long = 3000, pollMs: Long = 5, condition: () -> Boolean): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return true
        Thread.sleep(pollMs)
    }
    return condition()
}

/** 每次 `read` 只吐 1 个字节 —— 最坏情况的半包，专治"假设一次能读满"的分帧器。 */
internal class OneByteAtATimeInputStream(private val delegate: InputStream) : InputStream() {

    override fun read(): Int = delegate.read()

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        return delegate.read(b, off, 1)
    }

    override fun available(): Int = delegate.available()
}

/** 造一个随机空闲 TCP 端口（先绑再放，测试内部使用，冲突概率可忽略）。 */
internal fun freeTcpPort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

/** 造一个随机空闲 UDP 端口。 */
internal fun freeUdpPort(): Int = DatagramSocket(0, InetAddress.getLoopbackAddress()).use { it.localPort }

/** 测试用链路配置：把各种超时压到毫秒级，避免用例跑成"等真 3 秒"。 */
internal fun testConfig(
    port: Int,
    role: Role = Role.SENDER,
    transport: TransportKind = TransportKind.TCP,
    localPort: Int = 0,
    listen: Boolean = false,
    heartbeatIntervalMs: Long = 200,
    heartbeatTimeoutCount: Int = 3,
    reconnectBaseDelayMs: Long = 50,
    reconnectMaxDelayMs: Long = 200,
    reconnectMaxAttempts: Int = 10,
    pairingCode: String = TEST_PAIRING_CODE,
) = CrossfireConfig(
    role = role,
    transport = transport,
    peerHost = "127.0.0.1",
    peerPort = port,
    localPort = localPort,
    listen = listen,
    deviceName = "test-local",
    pairingCode = pairingCode,
    heartbeatIntervalMs = heartbeatIntervalMs,
    heartbeatTimeoutCount = heartbeatTimeoutCount,
    handshakeTimeoutMs = 2000,
    connectTimeoutMs = 1000,
    reconnectBaseDelayMs = reconnectBaseDelayMs,
    reconnectMaxDelayMs = reconnectMaxDelayMs,
    reconnectMaxAttempts = reconnectMaxAttempts,
)

/**
 * 真实 TCP 对端：监听 127.0.0.1 随机端口，可被多次 accept（重连测试需要）。
 *
 * 行为可配置成"正常对端"或"故意不守规矩的对端"（版本不对、不回心跳、握手后消失）。
 */
internal class TestPeer(
    private val role: Role = Role.RECEIVER,
    private val version: Int = Protocol.VERSION,
    private val deviceName: String = "test-peer",
    private val replyHeartbeat: Boolean = true,
    private val pairingCode: String = TEST_PAIRING_CODE,
) : AutoCloseable {

    private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
    val port: Int = server.localPort

    /** 收到的全部帧（含 HELLO / HEARTBEAT），测试自行按类型过滤。 */
    val received = CopyOnWriteArrayList<Message>()

    /** 已 accept 的连接数：重连成功的直接证据。 */
    val acceptedCount = AtomicInteger(0)

    @Volatile
    private var running = true

    @Volatile
    private var socket: Socket? = null

    private val writeLock = Any()

    private val acceptThread = Thread({ acceptLoop() }, "test-peer-accept").apply {
        isDaemon = true
        start()
    }

    fun awaitAccepted(count: Int, timeoutMs: Long = 3000): Boolean =
        waitUntil(timeoutMs) { acceptedCount.get() >= count }

    fun awaitKeys(count: Int, timeoutMs: Long = 3000): Boolean =
        waitUntil(timeoutMs) { received.count { it.type == MsgType.KEY } >= count }

    fun keys(): List<Message> = received.filter { it.type == MsgType.KEY }

    /** 主动断开当前连接（模拟"对端挂了"）。 */
    fun dropConnection() {
        runCatching { socket?.close() }
    }

    fun send(message: Message) {
        synchronized(writeLock) {
            val out = socket?.getOutputStream() ?: return
            out.write(message.encode())
            out.flush()
        }
    }

    override fun close() {
        running = false
        runCatching { socket?.close() }
        runCatching { server.close() }
        acceptThread.join(500)
    }

    private fun acceptLoop() {
        while (running) {
            val accepted = try {
                server.accept()
            } catch (e: Throwable) {
                break
            }
            socket = accepted
            acceptedCount.incrementAndGet()
            try {
                serve(accepted)
            } catch (e: Throwable) {
                // 对端断开/用例结束，继续等下一个连接
            } finally {
                runCatching { accepted.close() }
                if (socket === accepted) socket = null
            }
        }
    }

    private fun serve(accepted: Socket) {
        accepted.soTimeout = 50
        val reader = FrameReader(accepted.getInputStream())
        while (running && !accepted.isClosed) {
            val message = try {
                reader.readMessage()
            } catch (e: java.net.SocketTimeoutException) {
                continue
            } ?: return
            received += message
            when (message.type) {
                MsgType.HELLO -> send(
                    Message(MsgType.HELLO, 0, HelloPayload(version, deviceName, role, pairingCode).toBytes()),
                )
                MsgType.HEARTBEAT -> if (replyHeartbeat) send(Message(MsgType.HEARTBEAT, message.seq))
                else -> Unit
            }
        }
    }
}

/**
 * 真实 UDP 对端。
 *
 * UDP 没有 accept，所以它自己 bind 一个端口，从收到的包里学习对端地址再回发。
 */
internal class UdpTestPeer(
    port: Int,
    private val role: Role = Role.RECEIVER,
    private val version: Int = Protocol.VERSION,
    private val replyHeartbeat: Boolean = true,
    private val pairingCode: String = TEST_PAIRING_CODE,
) : AutoCloseable {

    private val socket = DatagramSocket(port, InetAddress.getLoopbackAddress())
    val port: Int = socket.localPort

    val received = CopyOnWriteArrayList<Message>()

    @Volatile
    private var peerAddress: InetSocketAddress? = null

    @Volatile
    private var running = true

    private val loopThread = Thread({ loop() }, "test-udp-peer").apply {
        isDaemon = true
        start()
    }

    fun awaitKeys(count: Int, timeoutMs: Long = 3000): Boolean =
        waitUntil(timeoutMs) { received.count { it.type == MsgType.KEY } >= count }

    fun keys(): List<Message> = received.filter { it.type == MsgType.KEY }

    /** 发一条合法消息给链路。 */
    fun send(message: Message) {
        val target = peerAddress ?: return
        val bytes = message.encode()
        socket.send(DatagramPacket(bytes, bytes.size, target))
    }

    /** 发一堆垃圾字节，模拟坏包。 */
    fun sendRaw(bytes: ByteArray) {
        val target = peerAddress ?: return
        socket.send(DatagramPacket(bytes, bytes.size, target))
    }

    override fun close() {
        running = false
        runCatching { socket.close() }
        loopThread.join(500)
    }

    private fun loop() {
        val buffer = ByteArray(2048)
        while (running) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (e: Throwable) {
                break
            }
            val bytes = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
            val message = Message.decode(bytes, 0) ?: continue
            val from = InetSocketAddress(packet.address, packet.port)
            peerAddress = from
            if (message.type == MsgType.HELLO) {
                send(Message(MsgType.HELLO, 0, HelloPayload(version, "udp-peer", role, pairingCode).toBytes()))
                continue
            }
            received += message
            if (message.type == MsgType.HEARTBEAT && replyHeartbeat) {
                send(Message(MsgType.HEARTBEAT, message.seq))
            }
        }
    }
}
