package icu.wldwz.gamepadmapper.permission

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.DataInputStream
import java.io.DataOutputStream
import java.lang.reflect.Method

/**
 * 以 root 身份常驻的注入进程（仅模拟器调试桩，需求书 2.1 RootAdapter）。
 *
 * 为什么要独立进程：Root 档位若每个事件都 `su -c input ...` fork 一次进程，
 * 在 MuMu 上实测单次约 33ms，直接超出 P0-1「模拟器 Root 通道 < 20ms」的门禁。
 * 这里改用 `app_process` 以 root 拉起一个常驻 JVM，进程内反射调用
 * `InputManager.injectInputEvent`，投递成本降到一次 socket 写 + 一次反射调用。
 *
 * 连接方向：**由本进程主动去连 App 监听的 socket**。
 *
 * 启动方式（由 [RootAdapter] 负责）：
 * ```
 * CLASSPATH=<apk> app_process /system/bin \
 *     icu.wldwz.gamepadmapper.permission.RootInjectorMain <socketName>
 * ```
 *
 * 协议：App 每发一条命令，本进程回 1 字节状态（1=成功，0=失败）。
 */
object RootInjectorMain {

    const val DEFAULT_SOCKET = "gpm_root_injector"

    /** 命令字，与 [RootAdapter] 保持一致。 */
    const val OP_KEY = 1
    const val OP_MOTION = 2
    const val OP_PING = 3
    const val OP_EXIT = 9

    /** 握手字节：连上后先发这个，App 据此判定通道可用。 */
    const val HELLO = 0xAA

    private const val INJECT_MODE_ASYNC = 0

    private const val CONNECT_RETRIES = 150
    private const val CONNECT_INTERVAL_MS = 100L

    @JvmStatic
    fun main(args: Array<String>) {
        val socketName = args.getOrNull(0) ?: DEFAULT_SOCKET
        val injector = Injector()

        // App 可能比本进程晚一点把 server 建起来，这里重试连接
        var attempt = 0
        while (attempt < CONNECT_RETRIES) {
            val s = LocalSocket()
            try {
                s.connect(LocalSocketAddress(socketName))
                serve(s, injector)
                return
            } catch (_: Throwable) {
                runCatching { s.close() }
            }
            attempt++
            SystemClock.sleep(CONNECT_INTERVAL_MS)
        }
        System.err.println("gpm-injector: 连接 $socketName 失败（$CONNECT_RETRIES 次）")
    }

    private fun serve(client: LocalSocket, injector: Injector) {
        val input = DataInputStream(client.inputStream.buffered())
        val output = DataOutputStream(client.outputStream.buffered())
        output.writeByte(HELLO)
        output.flush()

        while (true) {
            val op = try {
                input.readByte().toInt()
            } catch (_: Throwable) {
                return // App 侧断开
            }
            val ok = when (op) {
                OP_KEY -> {
                    val keyCode = input.readInt()
                    val action = input.readByte().toInt()
                    injector.key(action, keyCode)
                }

                OP_MOTION -> {
                    val action = input.readByte().toInt()
                    val x = input.readFloat()
                    val y = input.readFloat()
                    injector.motion(action, x, y)
                }

                OP_PING -> true
                OP_EXIT -> return
                else -> false
            }
            try {
                output.writeByte(if (ok) 1 else 0)
                output.flush()
            } catch (_: Throwable) {
                return
            }
        }
    }

    /** 反射封装。进程已经以 root 运行，具备 INJECT_EVENTS 权限。 */
    private class Injector {
        private val manager: Any? = runCatching {
            Class.forName("android.hardware.input.InputManager")
                .getMethod("getInstance")
                .invoke(null)
        }.getOrNull()

        private val method: Method? = runCatching {
            manager?.javaClass?.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()

        fun key(action: Int, keyCode: Int): Boolean {
            val event = KeyEvent(action, keyCode)
            return inject(event)
        }

        fun motion(action: Int, x: Float, y: Float): Boolean {
            val now = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(now, now, action, x, y, 0)
            return try {
                inject(event)
            } finally {
                event.recycle()
            }
        }

        private fun inject(event: InputEvent): Boolean {
            val m = method ?: return false
            val mgr = manager ?: return false
            return runCatching { m.invoke(mgr, event, INJECT_MODE_ASYNC) as Boolean }
                .getOrDefault(false)
        }
    }
}
