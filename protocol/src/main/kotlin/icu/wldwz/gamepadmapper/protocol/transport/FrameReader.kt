package icu.wldwz.gamepadmapper.protocol.transport

import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import icu.wldwz.gamepadmapper.protocol.Protocol
import java.io.IOException
import java.io.InputStream

/**
 * 协议级错误：帧头非法、版本不匹配、payload 超长、CRC 失败。
 *
 * 语义上等同于"这条流已经不可信"：TCP 下调用方应断开并走重连；UDP 下只丢弃当前这个包。
 */
class ProtocolException(message: String) : IOException(message)

/**
 * TCP 字节流的**增量分帧读取器**（T4 核心）。
 *
 * [Message.decode] 只能解一条**完整**的消息，它既不知道流在哪、也不会替我们等待剩余字节。
 * 真实 socket 读到的永远是"可能半条、可能多条"的字节块，所以必须有一层状态机：
 *
 * ```
 * 读缓冲: [ ... 已消费 ... | 待解析 ... | 空闲 ... ]
 *                          ↑start      ↑end
 * 1) 待解析不足 10 字节（帧头）→ 继续 read，直到够或 EOF
 * 2) 帧头 magic 不对 → start++ 逐字节滑动重同步（吃掉垃圾前缀）
 * 3) 校验 version / type / payloadLen，其中 payloadLen 超过上限直接判协议错误（防 OOM）
 * 4) 待解析不足 10+len+1 → 继续 read（这就是"半包"）
 * 5) 足够则 decode 出一条，start += 帧长，返回；缓冲区里剩下的字节留给下一次调用（"粘包"）
 * ```
 *
 * 关键点：**缓冲区跨调用保留**。所以即使 [InputStream.read] 每次只给 1 个字节，
 * 或者一次给 100 条消息，行为都一致；读超时（[java.net.SocketTimeoutException]）抛出时
 * 已读字节仍然在缓冲区里，下一次调用接着解，不会丢数据。
 *
 * 本类**不是**线程安全的：一个连接只允许一个读线程（[CrossfireLink] 保证这一点）。
 */
class FrameReader(
    private val input: InputStream,
    private val maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES,
    initialCapacity: Int = DEFAULT_INITIAL_CAPACITY,
) {

    init {
        require(maxPayloadBytes > 0) { "maxPayloadBytes 必须为正数，实际 $maxPayloadBytes" }
        require(initialCapacity > 0) { "initialCapacity 必须为正数，实际 $initialCapacity" }
    }

    /** 读缓冲。容量只会在 [硬上限][hardLimit] 以内增长。 */
    private var buffer = ByteArray(maxOf(initialCapacity, Message.HEADER_SIZE + 1))

    /** 待解析数据起点。 */
    private var start = 0

    /** 待解析数据终点（不含）。 */
    private var end = 0

    /** 流是否已到末尾。 */
    private var eof = false

    /** 当前缓冲区里尚未解析的字节数（便于单测断言"没有多吞"）。 */
    val bufferedBytes: Int get() = end - start

    /**
     * 读下一条完整消息。
     *
     * @return 一条完整消息；`null` 表示流已正常结束（没有残留的半条帧）。
     * @throws ProtocolException 帧结构非法、版本不匹配、payload 超长、CRC 失败。
     * @throws IOException 底层读失败（含 [java.net.SocketTimeoutException]）。
     */
    fun readMessage(): Message? {
        while (true) {
            // 一个字节都没有且已 EOF → 干净结束
            if (!fillAtLeast(1)) return null

            // 连帧头都不够：要么还没读到，要么流断在半条帧上
            if (!fillAtLeast(Message.HEADER_SIZE)) {
                throw ProtocolException("流结束时残留 $bufferedBytes 字节，不足一个 ${Message.HEADER_SIZE} 字节帧头")
            }

            // ---- 1. magic 对齐：不匹配就逐字节滑动，垃圾前缀在这里被吃掉 ----
            if (!magicMatches()) {
                start++
                continue
            }

            // ---- 2. 帧头合法性 ----
            val version = buffer[start + 2].toInt() and 0xFF
            if (version != Protocol.VERSION) {
                throw ProtocolException("帧版本 $version 与本端 v${Protocol.VERSION} 不匹配")
            }
            val typeCode = buffer[start + 3]
            val type = MsgType.fromCode(typeCode)
                ?: throw ProtocolException("未知消息类型 0x${Integer.toHexString(typeCode.toInt() and 0xFF)}")

            // ---- 3. 长度保护：恶意/错乱的长度不许把内存撑爆 ----
            val payloadLength = ((buffer[start + 8].toInt() and 0xFF) shl 8) or
                (buffer[start + 9].toInt() and 0xFF)
            if (payloadLength > maxPayloadBytes) {
                throw ProtocolException(
                    "payload 长度 $payloadLength 超过上限 $maxPayloadBytes（type=$type）",
                )
            }

            // ---- 4. 等齐整帧（半包在此等待，缓冲区内容保留） ----
            val frameLength = Message.HEADER_SIZE + payloadLength + 1
            if (!fillAtLeast(frameLength)) {
                throw ProtocolException(
                    "流结束时残留 $bufferedBytes 字节，帧不完整（需要 $frameLength）",
                )
            }

            // ---- 5. 解码 + CRC ----
            val message = Message.decode(buffer, start)
                ?: throw ProtocolException(
                    "CRC 校验失败（type=$type seq=${readSeqAt(start)} len=$payloadLength）",
                )
            start += frameLength
            return message
        }
    }

    private fun magicMatches(): Boolean =
        (buffer[start].toInt() and 0xFF) == (Message.MAGIC shr 8) &&
            (buffer[start + 1].toInt() and 0xFF) == (Message.MAGIC and 0xFF)

    private fun readSeqAt(offset: Int): Int =
        ((buffer[offset + 4].toInt() and 0xFF) shl 24) or
            ((buffer[offset + 5].toInt() and 0xFF) shl 16) or
            ((buffer[offset + 6].toInt() and 0xFF) shl 8) or
            (buffer[offset + 7].toInt() and 0xFF)

    /**
     * 保证缓冲区里至少有 [needed] 个待解析字节。
     *
     * @return true 表示已凑够；false 表示流已结束且不够。
     */
    private fun fillAtLeast(needed: Int): Boolean {
        while (bufferedBytes < needed) {
            if (eof) return false
            compact()
            ensureCapacity(bufferedBytes + maxOf(needed - bufferedBytes, READ_CHUNK))
            val read = input.read(buffer, end, buffer.size - end)
            if (read < 0) {
                eof = true
            } else {
                end += read
            }
        }
        return true
    }

    /** 把待解析数据搬到缓冲区头部，回收已消费的空间。 */
    private fun compact() {
        if (start == 0) return
        // 正常情况下 start <= end（重同步只在读满帧头之后发生）。
        // coerceAtLeast 是纯防御：万一将来有人改动重同步逻辑，这里也不会算出负数长度。
        val pending = (end - start).coerceAtLeast(0)
        if (pending > 0) System.arraycopy(buffer, start, buffer, 0, pending)
        start = 0
        end = pending
    }

    private fun ensureCapacity(required: Int) {
        if (buffer.size >= required) return
        var capacity = buffer.size
        while (capacity < required) capacity *= 2
        buffer = buffer.copyOf(minOf(capacity, hardLimit))
    }

    /** 缓冲区容量硬上限：最大帧 + 一次读块。任何路径都不允许超过它。 */
    private val hardLimit: Int get() = Message.HEADER_SIZE + maxPayloadBytes + 1 + READ_CHUNK * 2

    companion object {
        /**
         * 单帧 payload 上限。
         *
         * 现有负载最大是 [icu.wldwz.gamepadmapper.protocol.TouchPayload] 的 12 字节，
         * 4KB 已经给了 300 倍余量；再大的帧一定是协议错乱或恶意构造，直接断开比 OOM 好。
         */
        const val DEFAULT_MAX_PAYLOAD_BYTES = 4096

        private const val DEFAULT_INITIAL_CAPACITY = 1024

        /** 每次至少向流里要这么多字节，避免"1 字节 1 次系统调用"的低效。 */
        private const val READ_CHUNK = 512
    }
}
