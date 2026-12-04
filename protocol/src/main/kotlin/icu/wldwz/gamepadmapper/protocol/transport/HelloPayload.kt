package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Protocol
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 互射角色。
 *
 * T4 只做**单向**互射（一端发送、一端接收），双向留待后续（见 [CrossfireLink] 的 TODO）。
 */
@Serializable
enum class Role(val label: String) {
    @SerialName("sender")
    SENDER("发送端"),

    @SerialName("receiver")
    RECEIVER("接收端"),
    ;

    /** 本端期望对端是什么角色。互射两端角色必须不同，否则连上也毫无数据流动。 */
    val opposite: Role get() = if (this == SENDER) RECEIVER else SENDER
}

/** 传输方式。 */
@Serializable
enum class TransportKind(val label: String) {
    @SerialName("tcp")
    TCP("TCP"),

    @SerialName("udp")
    UDP("UDP"),
    ;

    /** 该传输的默认端口（TCP 19527 / UDP 19528）。 */
    val defaultPort: Int
        get() = if (this == TCP) Protocol.DEFAULT_TCP_PORT else Protocol.DEFAULT_UDP_PORT
}

/**
 * 握手负载：连上之后双方互发的第一条 `HELLO` 里装的东西。
 *
 * 线上格式（大端）：
 * ```
 * | version 2B | role 1B | nameLen 1B | name UTF-8 nameLen 字节 |
 * ```
 * 用 `nameLen` 而不是 `\0` 结尾：字符串里出现任何字节都不会歧义，也不依赖文本编码约定。
 *
 * 为什么必须带版本号：版本不匹配时宁可**明确失败**，也不能"能解多少算多少"——
 * 静默降级会变成两端都以为自己连上了、按键却全丢的假成功。
 */
data class HelloPayload(
    val version: Int = Protocol.VERSION,
    val deviceName: String = "unknown",
    val role: Role = Role.SENDER,
) {

    fun toBytes(): ByteArray {
        val nameBytes = deviceName.toByteArray(Charsets.UTF_8)
        val fitted = if (nameBytes.size <= MAX_NAME_BYTES) nameBytes else truncateUtf8(nameBytes)
        val out = ByteArray(HEADER_SIZE + fitted.size)
        out[0] = (version shr 8).toByte()
        out[1] = version.toByte()
        out[2] = role.ordinal.toByte()
        out[3] = fitted.size.toByte()
        System.arraycopy(fitted, 0, out, HEADER_SIZE, fitted.size)
        return out
    }

    companion object {
        const val HEADER_SIZE = 4
        const val MAX_NAME_BYTES = 255

        /**
         * 解析握手负载。任何结构问题都返回 `null`（由调用方转成明确的失败原因），
         * **不做**"尽力猜测"。
         */
        fun fromBytes(bytes: ByteArray): HelloPayload? {
            if (bytes.size < HEADER_SIZE) return null
            val version = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
            val role = Role.entries.getOrNull(bytes[2].toInt() and 0xFF) ?: return null
            val nameLength = bytes[3].toInt() and 0xFF
            if (bytes.size < HEADER_SIZE + nameLength) return null
            val name = String(bytes, HEADER_SIZE, nameLength, Charsets.UTF_8)
            return HelloPayload(version, name, role)
        }

        /** 按 UTF-8 字符边界截断，避免把多字节字符劈成半个（那样对端会看到乱码）。 */
        private fun truncateUtf8(bytes: ByteArray): ByteArray {
            var cut = MAX_NAME_BYTES
            // 0b10xxxxxx 是 UTF-8 续字节；往回退到非续字节即为合法边界
            while (cut > 0 && (bytes[cut].toInt() and 0xC0) == 0x80) cut--
            return bytes.copyOfRange(0, cut)
        }
    }
}

/**
 * 握手校验。抽成纯函数是为了能在不碰网络的前提下单测每一条拒绝理由。
 */
object Handshake {

    /**
     * @return `null` 表示握手通过；否则是**给用户看的中文原因**。
     */
    fun validate(localRole: Role, localVersion: Int, remote: HelloPayload): String? = when {
        remote.version != localVersion ->
            "协议版本不匹配：本端 v$localVersion，对端 v${remote.version}"

        // 两端同角色 = 谁也不会收到数据。宁可当场失败，也不要"显示已连接但一个键都不过"。
        remote.role == localRole ->
            "对端角色与本端相同（都是 ${localRole.label}），互射需要一端发送一端接收"

        else -> null
    }
}
