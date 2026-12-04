package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import icu.wldwz.gamepadmapper.protocol.Protocol
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Collections

/**
 * 局域网里被发现的一台设备。
 *
 * [key] 用于去重：同一台设备在广播风暴里会重复应答，按 `IP + 设备名` 归并。
 */
data class DiscoveredPeer(
    val deviceName: String,
    val address: String,
    val port: Int,
    val role: Role,
    val version: Int,
    val requiresPairing: Boolean,
) {
    val key: String get() = "$address|$deviceName"

    /** UI 上的一行文案：`设备名 · IP:端口`。 */
    val display: String get() = "$deviceName · $address:$port"
}

/**
 * 发现应答负载。
 *
 * 线上格式（大端）：
 * ```
 * | version 2B | role 1B | port 2B | flags 1B(bit0=需要配对码) | nameLen 1B | name |
 * ```
 */
data class AnnouncePayload(
    val version: Int = Protocol.VERSION,
    val role: Role = Role.RECEIVER,
    val port: Int = Protocol.DEFAULT_TCP_PORT,
    val requiresPairing: Boolean = true,
    val deviceName: String = "unknown",
) {

    fun toBytes(): ByteArray {
        val name = deviceName.toByteArray(Charsets.UTF_8)
        val fitted = if (name.size <= HelloPayload.MAX_NAME_BYTES) {
            name
        } else {
            name.copyOfRange(0, HelloPayload.MAX_NAME_BYTES)
        }
        val out = ByteArray(HEADER_SIZE + fitted.size)
        out[0] = (version shr 8).toByte()
        out[1] = version.toByte()
        out[2] = role.ordinal.toByte()
        out[3] = (port shr 8).toByte()
        out[4] = port.toByte()
        out[5] = if (requiresPairing) 0x01 else 0x00
        out[6] = fitted.size.toByte()
        System.arraycopy(fitted, 0, out, HEADER_SIZE, fitted.size)
        return out
    }

    companion object {
        const val HEADER_SIZE = 7

        fun fromBytes(bytes: ByteArray): AnnouncePayload? {
            if (bytes.size < HEADER_SIZE) return null
            val version = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
            val role = Role.entries.getOrNull(bytes[2].toInt() and 0xFF) ?: return null
            val port = ((bytes[3].toInt() and 0xFF) shl 8) or (bytes[4].toInt() and 0xFF)
            val requiresPairing = (bytes[5].toInt() and 0x01) != 0
            val nameLength = bytes[6].toInt() and 0xFF
            if (bytes.size < HEADER_SIZE + nameLength) return null
            val name = String(bytes, HEADER_SIZE, nameLength, Charsets.UTF_8)
            return AnnouncePayload(version, role, port, requiresPairing, name)
        }
    }
}

/** 发现协议的编解码。与业务帧共用同一套 [Message] 外壳（magic/CRC 都还在）。 */
object DiscoveryProtocol {

    const val DISCOVER_PAYLOAD_SIZE = 2

    fun discoverMessage(seq: Int = 1): Message =
        Message(MsgType.DISCOVER, seq, discoverPayload())

    fun discoverPayload(): ByteArray = byteArrayOf(
        (Protocol.VERSION shr 8).toByte(),
        Protocol.VERSION.toByte(),
    )

    /** @return 版本号；结构不对返回 `null`。 */
    fun parseDiscover(message: Message): Int? {
        if (message.type != MsgType.DISCOVER) return null
        val payload = message.payload
        if (payload.size < DISCOVER_PAYLOAD_SIZE) return null
        return ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
    }

    fun announceMessage(seq: Int, announce: AnnouncePayload): Message =
        Message(MsgType.ANNOUNCE, seq, announce.toBytes())

    fun parseAnnounce(message: Message): AnnouncePayload? {
        if (message.type != MsgType.ANNOUNCE) return null
        return AnnouncePayload.fromBytes(message.payload)
    }
}

/**
 * 广播地址计算。
 *
 * [fromIpAndPrefix] 是**纯函数**（给定 `192.168.0.105/24` 得 `192.168.0.255`），
 * 所以不必真的联网就能把这条最容易算错的东西钉死。
 *
 * [resolve] 优先取网卡的**子网定向广播**地址：不少路由器会拦 `255.255.255.255`
 * 这类全局广播，却放行子网定向广播，所以只在拿不到时才回落全局广播。
 */
object BroadcastAddress {

    const val GLOBAL_BROADCAST = "255.255.255.255"

    /** 由 IP 与前缀长度算出子网定向广播地址；IPv6 或非法输入返回 `null`。 */
    fun fromIpAndPrefix(ip: String, prefixLength: Int): String? {
        if (prefixLength !in 0..32) return null
        val address = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return null
        val bytes = address.address
        if (bytes.size != 4) return null

        var value = 0
        for (byte in bytes) value = (value shl 8) or (byte.toInt() and 0xFF)
        val mask = if (prefixLength == 0) 0 else -1 shl (32 - prefixLength)
        val broadcast = value or mask.inv()
        return "${(broadcast ushr 24) and 0xFF}.${(broadcast ushr 16) and 0xFF}." +
            "${(broadcast ushr 8) and 0xFF}.${broadcast and 0xFF}"
    }

    /** 本机所有可用网卡的广播地址；一个都拿不到时回落 `255.255.255.255`。 */
    fun resolve(): List<InetAddress> {
        val found = LinkedHashSet<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            Collections.list(interfaces).forEach { nif ->
                runCatching NIF@ {
                    if (!nif.isUp || nif.isLoopback) return@NIF
                    nif.interfaceAddresses.forEach { addr ->
                        addr.broadcast?.let { found += it }
                    }
                }
            }
        }
        if (found.isEmpty()) {
            runCatching { found += InetAddress.getByName(GLOBAL_BROADCAST) }
        }
        return found.toList()
    }
}

/**
 * 发现应答器：监听 [port]，收到 `DISCOVER` 就**单播**回一条 `ANNOUNCE`。
 *
 * 必须常驻（不只在互射页）：对端扫描时本机可能停在任意页面，应答器一停就"发现不到"。
 * 单线程 + `soTimeout` 轮询，[close] 最多 500ms 内退出。
 */
class DiscoveryResponder(
    private val port: Int = Protocol.DEFAULT_DISCOVERY_PORT,
    private val onError: (String) -> Unit = {},
    private val announceProvider: () -> AnnouncePayload?,
) : Closeable {

    @Volatile
    private var running = false

    @Volatile
    private var socket: DatagramSocket? = null

    private var thread: Thread? = null

    private val seq = java.util.concurrent.atomic.AtomicInteger(0)

    /** @return 是否成功开始监听（端口被占用等会返回 false 并回调 [onError]）。 */
    fun start(): Boolean {
        if (running) return true
        // 注意：apply 的接收者是 DatagramSocket，它自己也有 `port` 属性（未绑定时为 -1）。
        // 必须先取出类属性，否则 bind 会拿到 -1 —— 这个坑让首次联调白花了十几分钟。
        val bindPort = port
        val bound = try {
            DatagramSocket(null as java.net.SocketAddress?).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(bindPort))
                soTimeout = POLL_MS
            }
        } catch (t: Throwable) {
            onError("发现服务无法监听 $bindPort 端口：${t.message}")
            return false
        }
        socket = bound
        running = true
        thread = Thread({ loop(bound) }, "gpm-discovery-responder").apply {
            isDaemon = true
            start()
        }
        return true
    }

    override fun close() {
        running = false
        runCatching { socket?.close() }
        socket = null
        thread?.interrupt()
        thread = null
    }

    private fun loop(bound: DatagramSocket) {
        val buffer = ByteArray(MAX_DATAGRAM_BYTES)
        while (running) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                bound.receive(packet)
            } catch (e: SocketTimeoutException) {
                continue
            } catch (t: Throwable) {
                break
            }
            val bytes = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
            val message = Message.decode(bytes, 0) ?: continue
            val version = DiscoveryProtocol.parseDiscover(message) ?: continue
            // 版本不一致的探测不回：回了也只会被对方忽略，白白暴露设备信息
            if (version != Protocol.VERSION) continue
            val announce = announceProvider() ?: continue
            val reply = DiscoveryProtocol.announceMessage(seq.incrementAndGet(), announce).encode()
            runCatching { bound.send(DatagramPacket(reply, reply.size, packet.address, packet.port)) }
        }
    }

    private companion object {
        const val POLL_MS = 500
        const val MAX_DATAGRAM_BYTES = 512
    }
}

/**
 * 发现扫描器：向广播地址发 `DISCOVER`，在 [timeoutMs] 内收集 `ANNOUNCE`。
 *
 * 三个容易踩的点，都已经处理：
 * 1. **必须开 `SO_BROADCAST`**（Android 默认禁止，否则 send 直接 `Permission denied`）；
 * 2. 收包必须设超时，不能用无限阻塞，否则扫描永不返回；
 * 3. 无论成功失败都关 socket（`use` 保证），不能泄漏。
 */
class DiscoveryScanner(
    private val port: Int = Protocol.DEFAULT_DISCOVERY_PORT,
    private val targetsProvider: () -> List<InetAddress> = { BroadcastAddress.resolve() },
    private val clock: Clock = Clock.SYSTEM,
) {

    /** @return 去重后的应答列表（按 `IP + 设备名` 归并）。 */
    fun scan(timeoutMs: Long = DEFAULT_SCAN_TIMEOUT_MS): List<DiscoveredPeer> {
        val found = LinkedHashMap<String, DiscoveredPeer>()
        DatagramSocket().use { socket ->
            socket.broadcast = true // SO_BROADCAST，缺了这行广播发不出去
            socket.soTimeout = POLL_MS
            val discover = DiscoveryProtocol.discoverMessage().encode()
            val targets = runCatching { targetsProvider() }.getOrElse { emptyList() }
            targets.forEach { target ->
                runCatching {
                    socket.send(DatagramPacket(discover, discover.size, target, port))
                }
            }

            val deadline = clock.nowMs() + timeoutMs
            while (clock.nowMs() < deadline) {
                val packet = DatagramPacket(ByteArray(MAX_DATAGRAM_BYTES), MAX_DATAGRAM_BYTES)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                } catch (t: Throwable) {
                    break
                }
                val bytes = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                val message = Message.decode(bytes, 0) ?: continue
                val announce = DiscoveryProtocol.parseAnnounce(message) ?: continue
                // 版本不一致的应答直接忽略，不进候选列表
                if (announce.version != Protocol.VERSION) continue
                val peer = DiscoveredPeer(
                    deviceName = announce.deviceName,
                    address = packet.address?.hostAddress ?: continue,
                    port = announce.port,
                    role = announce.role,
                    version = announce.version,
                    requiresPairing = announce.requiresPairing,
                )
                // 同一设备在 3 秒里会重复应答，按 key 归并（保留第一次）
                found.putIfAbsent(peer.key, peer)
            }
        }
        return found.values.toList()
    }

    companion object {
        const val DEFAULT_SCAN_TIMEOUT_MS = 3000L
        private const val POLL_MS = 100
        private const val MAX_DATAGRAM_BYTES = 512
    }
}
