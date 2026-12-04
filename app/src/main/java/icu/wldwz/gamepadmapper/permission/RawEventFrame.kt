package icu.wldwz.gamepadmapper.permission

import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException

/**
 * 独占事件通道的帧格式（root 常驻进程 → App），大端，与既有 `RootInjectorMain` 风格一致。
 *
 * ```
 * KEY   : [0x01][evType int32][evCode int32][evValue int32][uptime int64] = 21B
 * STATE : [0x02][state byte][code byte]                                   = 3B
 * ```
 *
 * 为什么用定长二进制帧而不是文本行：独占后事件密度可能到每秒数百（手柄抖动），
 * 文本协议在 MuMu 上实测解析成本会吃掉 P0-1 的延迟余量（p95 已 19ms，很薄）。
 *
 * 为什么单独开一条 socket 而不是复用命令通道：命令通道是**同步 RPC**
 * （发一条命令等一个字节回包），混入异步事件流后，App 侧要么在写命令时顺带 drain
 * （事件延迟不可控），要么双线程读同一条流（需自锁且易踩重入）。成本高于收益。
 *
 * 本文件被 root 常驻进程（`app_process`）与 App 进程共同引用，
 * 因此**只依赖 java.io**，不得引入任何 Android 专有类型。
 */
object RawEventFrame {

    const val MSG_KEY = 1
    const val MSG_STATE = 2

    /** `1 + 4 + 4 + 4 + 8` */
    const val KEY_FRAME_SIZE = 21

    /** `1 + 1 + 1` */
    const val STATE_FRAME_SIZE = 3

    const val STATE_RELEASED = 0
    const val STATE_GRABBED = 1
    const val STATE_FAILED = 2

    /** 写一帧按键事件。调用方负责 flush（批量推送时只在批次边界 flush 一次）。 */
    fun writeKey(out: DataOutputStream, evType: Int, evCode: Int, evValue: Int, uptimeMs: Long) {
        out.writeByte(MSG_KEY)
        out.writeInt(evType)
        out.writeInt(evCode)
        out.writeInt(evValue)
        out.writeLong(uptimeMs)
    }

    /** 写一帧状态通知（GRABBED / RELEASED / FAILED）。 */
    fun writeState(out: DataOutputStream, state: Int, code: Int = 0) {
        out.writeByte(MSG_STATE)
        out.writeByte(state)
        out.writeByte(code)
    }

    sealed interface Frame {
        /** 一条 evdev 事件（`evType` 为 EV_* 数值，`evCode` 为 Linux 数值键码）。 */
        data class Key(
            val evType: Int,
            val evCode: Int,
            val evValue: Int,
            val uptimeMs: Long,
        ) : Frame

        /** 独占状态变化。`state` 取 `STATE_*`，`code` 取 [GrabResult.code]。 */
        data class State(val state: Int, val code: Int) : Frame
    }

    /**
     * 读一帧。
     *
     * @throws EOFException 流结束（对端关闭）—— 调用方据此判断 helper 已死
     * @throws IOException 读取失败
     * @return 未知帧类型返回 null。**注意**：定长帧无法跳过未知类型，返回 null
     *   意味着流已失步，调用方必须断开重连，不能继续读下去。
     */
    fun read(input: DataInputStream): Frame? {
        val type = input.readUnsignedByte() // 流结束时抛 EOFException
        return when (type) {
            MSG_KEY -> Frame.Key(
                evType = input.readInt(),
                evCode = input.readInt(),
                evValue = input.readInt(),
                uptimeMs = input.readLong(),
            )

            MSG_STATE -> Frame.State(
                state = input.readUnsignedByte(),
                code = input.readUnsignedByte(),
            )

            else -> {
                Log.w("RawEventFrame", "未知帧类型 0x${type.toString(16)}，流已失步")
                null
            }
        }
    }
}
