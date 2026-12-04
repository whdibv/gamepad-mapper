package icu.wldwz.gamepadmapper.protocol

/**
 * 互射协议层（需求书 P0-3）—— Android 与 PC 端共用。
 *
 * 本模块是纯 Kotlin/JVM，不依赖 Android SDK，PC 端可直接复用同一份代码。
 */
object Protocol {
    const val VERSION = 1
    const val DEFAULT_TCP_PORT = 19527
    const val DEFAULT_UDP_PORT = 19528

    /**
     * 局域网发现端口（T4 第二步）。
     *
     * 刻意与业务端口错开：发现走 UDP 广播，业务走 TCP 19527 / UDP 19528，
     * 三者在同一台机器上互不抢端口。
     */
    const val DEFAULT_DISCOVERY_PORT = 19529

    /** 配对码长度（6 位数字，人对人抄写的最短可用长度）。 */
    const val PAIRING_CODE_LENGTH = 6

    /** 心跳间隔与超时：断线后 3 秒内自动重连（P0-3 验收判据）。 */
    const val HEARTBEAT_INTERVAL_MS = 1000L
    const val RECONNECT_DELAY_MS = 1000L
    const val RECONNECT_MAX_ATTEMPTS = 5

    /**
     * 连续多少个心跳周期收不到对端**任何**消息即判超时。
     *
     * 3 个周期 = 3 秒（默认间隔下），与"3 秒内必须发现断线"的判据一致。
     */
    const val HEARTBEAT_TIMEOUT_COUNT = 3

    /**
     * 重连退避：首次 300ms，之后指数翻倍，**上限 3 秒**。
     *
     * 上限的由来：需求书判据是"断开后 3 秒内自动重连成功"，退避间隔一旦超过 3 秒，
     * 即使第一次尝试就能连上，也已经超出判据。序列：300 → 600 → 1200 → 2400 → 3000 → 3000…
     */
    const val RECONNECT_BASE_DELAY_MS = 300L
    const val RECONNECT_MAX_DELAY_MS = 3000L
}

/** 消息类型。 */
enum class MsgType(val code: Byte) {
    HELLO(0x01),
    KEY(0x02),
    AXIS(0x03),
    TOUCH(0x04),
    HEARTBEAT(0x05),
    ACK(0x06),
    BYE(0x07),

    /**
     * 连通性测试包（T4 第二步）。
     *
     * 存在的理由：没有 root 的档位注不进触摸、没有 evdev 的档位捕获不到按键，
     * 那时「链路到底通不通」就无从证明。测试包只走链路、**绝不进注入路径**。
     */
    TEST(0x08),

    /** 局域网发现请求（UDP 广播，端口 19529）。 */
    DISCOVER(0x09),

    /** 发现应答（收到 DISCOVER 后**单播**回给请求方）。 */
    ANNOUNCE(0x0A),
    ;

    companion object {
        fun fromCode(code: Byte): MsgType? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 一条互射消息。
 *
 * 线上格式（全部大端）：
 * ```
 * | magic 2B | version 1B | type 1B | seq 4B | payloadLen 2B | payload NB | crc8 1B |
 * ```
 * 头部固定 10 字节，便于流式拆分与粘包处理。
 */
data class Message(
    val type: MsgType,
    val seq: Int,
    val payload: ByteArray = ByteArray(0),
) {
    fun encode(): ByteArray {
        val out = java.io.ByteArrayOutputStream(HEADER_SIZE + payload.size + 1)
        out.write(MAGIC shr 8); out.write(MAGIC and 0xFF)
        out.write(Protocol.VERSION)
        out.write(type.code.toInt())
        out.writeInt(seq)
        out.writeShort(payload.size)
        out.write(payload)
        out.write(crc8(payload))
        return out.toByteArray()
    }

    override fun equals(other: Any?): Boolean =
        other is Message && type == other.type && seq == other.seq && payload.contentEquals(other.payload)

    override fun hashCode(): Int = (type.hashCode() * 31 + seq) * 31 + payload.contentHashCode()

    companion object {
        const val MAGIC = 0x4750 // "GP"
        const val HEADER_SIZE = 10

        /** 解析一条完整消息；数据不足或不合法时返回 null。 */
        fun decode(buf: ByteArray, offset: Int = 0): Message? {
            if (buf.size - offset < HEADER_SIZE + 1) return null
            if ((buf[offset].toInt() and 0xFF) != (MAGIC shr 8)) return null
            if ((buf[offset + 1].toInt() and 0xFF) != (MAGIC and 0xFF)) return null
            if ((buf[offset + 2].toInt() and 0xFF) != Protocol.VERSION) return null
            val type = MsgType.fromCode(buf[offset + 3]) ?: return null
            val seq = buf.readInt(offset + 4)
            val len = buf.readUnsignedShort(offset + 8)
            val end = offset + HEADER_SIZE + len
            if (buf.size < end + 1) return null
            val payload = buf.copyOfRange(offset + HEADER_SIZE, end)
            if (crc8(payload) != (buf[end].toInt() and 0xFF)) return null
            return Message(type, seq, payload)
        }

        private fun ByteArray.readInt(o: Int): Int =
            ((this[o].toInt() and 0xFF) shl 24) or
                ((this[o + 1].toInt() and 0xFF) shl 16) or
                ((this[o + 2].toInt() and 0xFF) shl 8) or
                (this[o + 3].toInt() and 0xFF)

        private fun ByteArray.readUnsignedShort(o: Int): Int =
            ((this[o].toInt() and 0xFF) shl 8) or (this[o + 1].toInt() and 0xFF)

        private fun java.io.ByteArrayOutputStream.writeInt(v: Int) {
            write(v shr 24); write(v shr 16); write(v shr 8); write(v)
        }

        private fun java.io.ByteArrayOutputStream.writeShort(v: Int) {
            write(v shr 8); write(v)
        }

        /** CRC-8 (poly 0x07)，用于校验 payload 完整性。 */
        fun crc8(data: ByteArray): Int {
            var crc = 0
            for (b in data) {
                crc = crc xor (b.toInt() and 0xFF)
                repeat(8) {
                    crc = if (crc and 0x80 != 0) ((crc shl 1) xor 0x07) and 0xFF else (crc shl 1) and 0xFF
                }
            }
            return crc
        }
    }
}

/** 按键负载：keyCode + action（DOWN/UP）。 */
data class KeyPayload(val keyCode: Int, val isDown: Boolean) {
    fun toBytes(): ByteArray = byteArrayOf(
        (keyCode shr 8).toByte(),
        keyCode.toByte(),
        if (isDown) 1 else 0,
    )

    companion object {
        fun fromBytes(b: ByteArray): KeyPayload? {
            if (b.size < 3) return null
            val keyCode = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
            return KeyPayload(keyCode, b[2].toInt() != 0)
        }
    }
}

/** 触摸负载：action + x + y（各 4 字节大端）。 */
data class TouchPayload(val action: Int, val x: Float, val y: Float) {
    fun toBytes(): ByteArray {
        val bb = java.nio.ByteBuffer.allocate(12).order(java.nio.ByteOrder.BIG_ENDIAN)
        bb.putInt(action); bb.putFloat(x); bb.putFloat(y)
        return bb.array()
    }

    companion object {
        fun fromBytes(b: ByteArray): TouchPayload? {
            if (b.size < 12) return null
            val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.BIG_ENDIAN)
            return TouchPayload(bb.int, bb.float, bb.float)
        }
    }
}
