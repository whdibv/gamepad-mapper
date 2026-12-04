package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Message
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * 一次 [FrameChannel.receive] 的结果。
 *
 * 把"没数据"和"断了"和"这包是坏的"分成三种**互不混淆**的返回值，
 * 是 UDP 容错的前提：坏包只丢一包，不能当成断线。
 */
sealed interface ReceiveResult {

    /** 收到一条完整消息。 */
    data class Frame(val message: Message) : ReceiveResult

    /** 本轮没有数据（读超时）。链路仍然健康，正是发心跳/查超时的时机。 */
    data object NoData : ReceiveResult

    /** 对端关闭（TCP EOF）或本端已关闭。 */
    data object Closed : ReceiveResult

    /** 收到一个无法解析的包。仅 UDP 会返回；链路**不因此失败**。 */
    data class Corrupt(val reason: String) : ReceiveResult
}

/**
 * 帧通道：把 TCP 与 UDP 的差异全部收敛在这层，[CrossfireLink] 只面向本接口编程。
 *
 * 实现约定：
 * - [receive] 阻塞，最长阻塞时间由底层 socket 的 `soTimeout` 决定；
 * - [receive] 只在**链路级**故障时抛异常（[ProtocolException] / [java.io.IOException]）；
 * - [send] 线程安全（内部对输出流加锁），因为按键转发线程与心跳线程会并发写。
 */
internal interface FrameChannel : Closeable {

    fun receive(): ReceiveResult

    fun send(message: Message)

    override fun close()
}

/**
 * TCP 通道。半包/粘包交给 [FrameReader]，这里只负责"读超时不算错误"。
 */
internal class TcpFrameChannel(
    private val socket: Socket,
    maxPayloadBytes: Int,
) : FrameChannel {

    private val reader = FrameReader(socket.getInputStream(), maxPayloadBytes)
    private val output = socket.getOutputStream()
    private val writeLock = Any()

    override fun receive(): ReceiveResult = try {
        val message = reader.readMessage()
        if (message == null) ReceiveResult.Closed else ReceiveResult.Frame(message)
    } catch (e: SocketTimeoutException) {
        // 读超时是**预期内**的轮询节拍，不是错误：已读字节仍在 FrameReader 缓冲里
        ReceiveResult.NoData
    }

    override fun send(message: Message) {
        val bytes = message.encode()
        synchronized(writeLock) {
            output.write(bytes)
            // 按键转发是交互链路，攒批只会增加延迟；立即 flush
            output.flush()
        }
    }

    override fun close() {
        runCatching { socket.close() }
    }
}

/**
 * UDP 通道。
 *
 * 与 TCP 的三个关键差异：
 * 1. **一个数据报就是一帧**，不需要 [FrameReader]（没有"半包"概念，内核不会把两个包粘在一起）；
 * 2. 坏包/截断包只丢弃当前包，**绝不让链路失败** —— UDP 上出现坏包是常态（校验失败、端口串号）；
 * 3. 对端地址从收到的包学习：首次握手后以对端实际来源地址为准，这样两端端口不对称、
 *    或经过 NAT 时也能正常回发。
 */
internal class UdpFrameChannel(
    private val socket: DatagramSocket,
    initialPeer: InetSocketAddress,
    maxPayloadBytes: Int,
) : FrameChannel {

    /** 收包缓冲按"最大合法帧 + 少量余量"分配：超出的包会被内核截断，从而被 decode 拒掉。 */
    private val rxBuffer = ByteArray(Message.HEADER_SIZE + maxPayloadBytes + 1 + 64)
    private val writeLock = Any()

    @Volatile
    private var peer: InetSocketAddress = initialPeer

    override fun receive(): ReceiveResult {
        val packet = DatagramPacket(rxBuffer, rxBuffer.size)
        try {
            socket.receive(packet)
        } catch (e: SocketTimeoutException) {
            return ReceiveResult.NoData
        }
        // DatagramPacket 复用同一个缓冲，必须按 length 精确切片，
        // 否则会把上一个包的残留字节当成本包内容解出"合法但错误"的帧。
        val bytes = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
        val message = Message.decode(bytes, 0)
            ?: return ReceiveResult.Corrupt("${packet.length} 字节的 UDP 包不是合法帧")
        peer = InetSocketAddress(packet.address, packet.port)
        return ReceiveResult.Frame(message)
    }

    override fun send(message: Message) {
        val bytes = message.encode()
        synchronized(writeLock) {
            socket.send(DatagramPacket(bytes, bytes.size, peer))
        }
    }

    override fun close() {
        runCatching { socket.close() }
    }
}
