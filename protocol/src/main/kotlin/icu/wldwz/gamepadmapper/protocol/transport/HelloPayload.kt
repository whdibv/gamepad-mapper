package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Protocol
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.SecureRandom
import java.util.Locale
import java.util.Random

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
 * 配对码生成器（T4 第二步的安全底线）。
 *
 * 6 位数字，人抄写不会出错；用 [SecureRandom] 而不是 `Random`，
 * 因为它是**唯一**阻止"同网段任何人都能连进来注入按键"的东西，不能被预测。
 */
object PairingCode {

    /** 生成一个 6 位数字配对码，可能以 0 开头（例如 `"003471"`）。 */
    fun generate(random: Random = SecureRandom()): String =
        String.format(Locale.ROOT, "%0${Protocol.PAIRING_CODE_LENGTH}d", random.nextInt(1_000_000))

    /** 是否是合法配对码（纯数字且长度正确）。 */
    fun isValid(code: String): Boolean =
        code.length == Protocol.PAIRING_CODE_LENGTH && code.all { it in '0'..'9' }
}

/**
 * 握手负载：连上之后双方互发的第一条 `HELLO` 里装的东西。
 *
 * 线上格式（大端）：
 * ```
 * | version 2B | role 1B | nameLen 1B | name UTF-8 nameLen 字节 | codeLen 1B | code |
 * ```
 * 用长度前缀而不是 `\0` 结尾：字符串里出现任何字节都不会歧义。
 *
 * **配对码字段是追加的**：旧格式（没有 `codeLen` 那一段）仍能解析出来，
 * 只是 [pairingCode] 为空串 —— 而空码在 [Handshake.validate] 里会被**拒绝**，
 * 所以"旧版客户端连不上"这件事是明确的，不会静默放行。
 *
 * 为什么必须带版本号：版本不匹配时宁可**明确失败**，也不能"能解多少算多少"——
 * 静默降级会变成两端都以为自己连上了、按键却全丢的假成功。
 */
data class HelloPayload(
    val version: Int = Protocol.VERSION,
    val deviceName: String = "unknown",
    val role: Role = Role.SENDER,
    val pairingCode: String = "",
) {

    fun toBytes(): ByteArray {
        val nameBytes = fitUtf8(deviceName, MAX_NAME_BYTES)
        val codeBytes = fitUtf8(pairingCode, MAX_CODE_BYTES)
        val out = ByteArray(HEADER_SIZE + nameBytes.size + 1 + codeBytes.size)
        out[0] = (version shr 8).toByte()
        out[1] = version.toByte()
        out[2] = role.ordinal.toByte()
        out[3] = nameBytes.size.toByte()
        System.arraycopy(nameBytes, 0, out, HEADER_SIZE, nameBytes.size)
        val codeLenOffset = HEADER_SIZE + nameBytes.size
        out[codeLenOffset] = codeBytes.size.toByte()
        System.arraycopy(codeBytes, 0, out, codeLenOffset + 1, codeBytes.size)
        return out
    }

    companion object {
        const val HEADER_SIZE = 4
        const val MAX_NAME_BYTES = 255
        const val MAX_CODE_BYTES = 16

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

            // 旧格式没有配对码段：按空串处理，交给 Handshake 拒绝
            val codeLenOffset = HEADER_SIZE + nameLength
            if (bytes.size <= codeLenOffset) return HelloPayload(version, name, role, "")
            val codeLength = bytes[codeLenOffset].toInt() and 0xFF
            if (bytes.size < codeLenOffset + 1 + codeLength) return null
            val code = String(bytes, codeLenOffset + 1, codeLength, Charsets.UTF_8)
            return HelloPayload(version, name, role, code)
        }

        /** 按 UTF-8 字符边界截断，避免把多字节字符劈成半个（那样对端会看到乱码）。 */
        private fun fitUtf8(text: String, maxBytes: Int): ByteArray {
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.size <= maxBytes) return bytes
            var cut = maxBytes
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
    fun validate(
        localRole: Role,
        localVersion: Int,
        localPairingCode: String,
        remote: HelloPayload,
    ): String? = when {
        remote.version != localVersion ->
            "协议版本不匹配：本端 v$localVersion，对端 v${remote.version}"

        // 两端同角色 = 谁也不会收到数据。宁可当场失败，也不要"显示已连接但一个键都不过"。
        remote.role == localRole ->
            "对端角色与本端相同（都是 ${localRole.label}），互射需要一端发送一端接收"

        // 空码 = 旧版客户端或没填码。宁可拒，也不放行 —— 这是本协议唯一的鉴权手段。
        remote.pairingCode.isEmpty() ->
            "对端未提供配对码（旧版客户端或未填码），已拒绝"

        remote.pairingCode != localPairingCode ->
            "配对码错误（对端发来的码与本机不一致）"

        else -> null
    }
}
