package icu.wldwz.gamepadmapper.permission

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.lang.reflect.Method

/**
 * 以 root 身份常驻的注入 + 独占进程（仅模拟器调试桩，需求书 2.1 RootAdapter）。
 *
 * 为什么要独立进程：Root 档位若每个事件都 `su -c input ...` fork 一次进程，
 * 在 MuMu 上实测单次约 33ms，直接超出 P0-1「模拟器 Root 通道 < 20ms」的门禁。
 * 这里改用 `app_process` 以 root 拉起一个常驻 JVM，进程内反射调用
 * `InputManager.injectInputEvent`，投递成本降到一次 socket 写 + 一次反射调用。
 *
 * ## 两条 socket（不要合并成一条）
 *
 * - **命令通道**（[args]`[0]`）：同步 RPC。App 发一条命令，本进程回 1 字节。
 * - **事件通道**（[args]`[1]`，可选）：独占后由本进程**单向推送** [RawEventFrame] 定长帧。
 *
 * 合并的代价：同步 RPC 与异步事件流混在一条流上，App 侧要么写命令时顺带 drain
 * （事件延迟不可控），要么双线程读同一条流（需自锁且易踩重入）。故分成两条。
 *
 * ## 独占（`EVIOCGRAB`）
 *
 * `EVIOCGRAB` 后其他 reader（含 `getevent`、系统 `InputReader`）读不到事件，
 * 所以 **grab 的进程必须同时是读事件的进程** —— 本进程 grab 后自己成为 reader，
 * 把事件编码成帧推给 App。App 再对「未被拦截的键」做系统级回注。
 *
 * ## 进程级安全阀（必须有，否则 App 一崩手柄对该用户永久失灵）
 *
 * 1. 事件通道写异常（App 进程已死）→ 立即 `EVIOCGRAB(fd, 0)` + `close` + 退出；
 * 2. 命令通道 EOF（App 被 force-stop）→ 同上；
 * 3. 心跳看门狗：独占期间 5s 未收到 `OP_PING` → 同上（App 活着但线程卡死的情况）。
 *
 * 启动方式（由 [RootAdapter] 负责）：
 * ```
 * CLASSPATH=<apk> app_process /system/bin \
 *     icu.wldwz.gamepadmapper.permission.RootInjectorMain <cmdSocket> <eventSocket>
 * ```
 */
object RootInjectorMain {

    const val DEFAULT_SOCKET = "gpm_root_injector"

    /** 事件通道 socket 名后缀，App 侧据此拼出第二对 socket 名。 */
    const val EVENT_SOCKET_SUFFIX = "_ev"

    /** 命令字，与 [RootAdapter] 保持一致。 */
    const val OP_KEY = 1
    const val OP_MOTION = 2
    const val OP_PING = 3
    const val OP_GRAB = 4
    const val OP_UNGRAB = 5
    const val OP_STATE = 6
    const val OP_EXIT = 9

    /** 握手字节：连上后先发这个，App 据此判定通道可用。 */
    const val HELLO = 0xAA

    private const val TAG = "RootInjector"

    private const val INJECT_MODE_ASYNC = 0

    /** `KeyCharacterMap.VIRTUAL_KEYBOARD`：`input keyevent` 用的就是这个 deviceId。 */
    private const val VIRTUAL_KEYBOARD_DEVICE_ID = -1

    private const val CONNECT_RETRIES = 150
    private const val CONNECT_INTERVAL_MS = 100L

    /** 独占期间的心跳超时：App 每 2s 发一次 ping，5s 没收到即视为 App 已死。 */
    private const val PING_TIMEOUT_MS = 5_000L
    private const val WATCHDOG_TICK_MS = 500L

    /** 每推这么多帧就强制 flush 一次，避免设备不发 SYN_REPORT 时事件滞留在缓冲区。 */
    private const val FLUSH_EVERY_FRAMES = 8

    private const val EV_SYN = 0x00
    private const val SYN_REPORT = 0x00

    @JvmStatic
    fun main(args: Array<String>) {
        val cmdSocketName = args.getOrNull(0) ?: DEFAULT_SOCKET
        val eventSocketName = args.getOrNull(1)?.takeIf { it.isNotBlank() }
        val injector = Injector()

        log("启动 cmd=$cmdSocketName ev=${eventSocketName ?: "<无独占>"}")

        // App 可能比本进程晚一点把 server 建起来，这里重试连接
        val cmdSocket = connectWithRetry(cmdSocketName) ?: run {
            log("连接命令通道 $cmdSocketName 失败（$CONNECT_RETRIES 次）")
            return
        }

        // 事件通道是独占的前提；连不上就退化成「只能注入、不能独占」
        val eventOut: DataOutputStream? = eventSocketName?.let { name ->
            connectWithRetry(name)?.let { socket ->
                DataOutputStream(BufferedOutputStream(socket.outputStream, EVENT_BUFFER_BYTES))
            }.also { if (it == null) log("事件通道 $name 不可用，独占将被标记为 UNSUPPORTED") }
        }

        val grabber = Grabber(eventOut) { reason -> safetyShutdown(reason) }
        grabberRef = grabber
        startWatchdog(grabber)

        try {
            serve(cmdSocket, injector, grabber)
        } catch (t: Throwable) {
            log("命令循环异常退出: $t")
        } finally {
            // App 断开 = 没有人再消费事件，必须立刻把手柄还给系统
            grabber.ungrab()
            runCatching { cmdSocket.close() }
            log("进程退出")
        }
    }

    // ------------------------------------------------------------ 命令循环

    /** 供 [safetyShutdown] 引用（避免把 Grabber 传进构造器时自引用）。 */
    @Volatile
    private var grabberRef: Grabber? = null

    private fun serve(client: LocalSocket, injector: Injector, grabber: Grabber) {
        serve(
            input = DataInputStream(client.inputStream.buffered()),
            output = DataOutputStream(client.outputStream.buffered()),
            injector = injector,
            grabber = grabber,
        )
    }

    /**
     * 命令循环本体：只依赖输入/输出流。
     *
     * 与 [serve]（从 [LocalSocket] 取流）拆开是为了让单测能直接驱动全部命令分支；
     * 行为与拆分前逐行等价（先回 HELLO，再逐条读命令字并回 1 字节）。
     */
    internal fun serve(
        input: DataInputStream,
        output: DataOutputStream,
        injector: Injector,
        grabber: Grabber,
    ) {
        output.writeByte(HELLO)
        output.flush()

        while (true) {
            val op = try {
                input.readByte().toInt()
            } catch (_: Throwable) {
                log("命令通道 EOF（App 已退出）")
                return
            }

            val reply: Int = try {
                when (op) {
                    OP_KEY -> {
                        val keyCode = input.readInt()
                        val action = input.readByte().toInt()
                        if (injector.key(action, keyCode)) 1 else 0
                    }

                    OP_MOTION -> {
                        val action = input.readByte().toInt()
                        val x = input.readFloat()
                        val y = input.readFloat()
                        if (injector.motion(action, x, y)) 1 else 0
                    }

                    OP_PING -> {
                        grabber.notePing()
                        1
                    }

                    OP_GRAB -> {
                        val path = input.readUTF()
                        val result = grabber.grab(path)
                        log("OP_GRAB path=$path → $result")
                        result.code
                    }

                    OP_UNGRAB -> {
                        grabber.ungrab()
                        1
                    }

                    OP_STATE -> if (grabber.isGrabbing) RawEventFrame.STATE_GRABBED else RawEventFrame.STATE_RELEASED

                    OP_EXIT -> {
                        log("收到 OP_EXIT")
                        return
                    }

                    else -> {
                        log("未知命令 $op")
                        0
                    }
                }
            } catch (t: Throwable) {
                log("处理命令 $op 时流中断: $t")
                return
            }

            try {
                output.writeByte(reply)
                output.flush()
            } catch (_: Throwable) {
                log("回包失败（App 已退出）")
                return
            }
        }
    }

    // ------------------------------------------------------------ 独占

    /**
     * 独占读循环：独立线程持有 fd 生命周期。
     *
     * 线程模型：`grab()` 在命令线程上完成 open+ioctl（毫秒级），随后起读线程；
     * `ungrab()` 可从任意线程调用（命令线程 / 看门狗 / 读线程自身）。
     */
    internal class Grabber(
        private val eventOut: DataOutputStream?,
        private val onDied: (String) -> Unit,
    ) {

        private val lock = Any()

        @Volatile
        private var device: GrabbedDevice? = null

        @Volatile
        private var reader: Thread? = null

        @Volatile
        private var stopFlag = false

        @Volatile
        private var lastPingUptime = SystemClock.uptimeMillis()

        val isGrabbing: Boolean get() = device != null

        fun notePing() {
            lastPingUptime = SystemClock.uptimeMillis()
        }

        /** 心跳看门狗调用：独占期间长时间无 ping 视为 App 已死。 */
        fun checkHeartbeat() {
            if (!isGrabbing) return
            val idle = SystemClock.uptimeMillis() - lastPingUptime
            if (idle > PING_TIMEOUT_MS) {
                log("看门狗：${idle}ms 未收到 OP_PING，判定 App 已死 → ungrab")
                ungrab()
                onDied("心跳超时")
            }
        }

        /** @return [GrabResult]；已独占时直接返回 SUCCESS（幂等）。 */
        fun grab(path: String): GrabResult {
            synchronized(lock) {
                if (device != null) return GrabResult.SUCCESS
                val out = eventOut ?: return GrabResult.UNSUPPORTED

                val outcome = EvdevIoctl.openAndGrab(path)
                val dev = outcome.device
                if (dev == null) {
                    log("grab 失败 path=$path result=${outcome.result} detail=${outcome.detail}")
                    runCatching {
                        RawEventFrame.writeState(out, RawEventFrame.STATE_FAILED, outcome.result.code)
                        out.flush()
                    }
                    return outcome.result
                }

                device = dev
                stopFlag = false
                lastPingUptime = SystemClock.uptimeMillis()

                // 先告诉 App「已独占」，再开始推事件，保证 App 的状态机不会漏掉
                runCatching {
                    RawEventFrame.writeState(out, RawEventFrame.STATE_GRABBED, GrabResult.SUCCESS.code)
                    out.flush()
                }

                reader = Thread({ pumpLoop(dev, out) }, "gpm-grab-reader").apply {
                    isDaemon = true
                    start()
                }
                log("grab 成功 path=$path shape=${EvdevIoctl.probedShape}")
                return GrabResult.SUCCESS
            }
        }

        fun ungrab() {
            val dev: GrabbedDevice?
            val out = eventOut
            synchronized(lock) {
                dev = device
                device = null
                stopFlag = true
            }
            if (dev == null) return

            // 等读线程从 poll 返回（200ms 超时），避免 close 与 poll/read 并发
            val t = reader
            reader = null
            if (t != null && t !== Thread.currentThread()) {
                runCatching { t.join(POLL_JOIN_TIMEOUT_MS) }
            }

            dev.release()
            runCatching {
                out?.let {
                    RawEventFrame.writeState(it, RawEventFrame.STATE_RELEASED, 0)
                    it.flush()
                }
            }
            log("ungrab 完成")
        }

        /**
         * 读循环 + 帧推送。
         *
         * 写事件通道失败 = App 进程已死，此时**必须**立刻 ungrab，否则手柄对该用户永久失灵。
         */
        private fun pumpLoop(dev: GrabbedDevice, out: DataOutputStream) {
            var pending = 0
            // 与 Shizuku 路径同源：十字键是 EV_ABS 的 HAT 轴，翻译成合成 EV_KEY（BTN_DPAD_*）再推帧
            val hat = DpadHatTranslator()
            val pump = EvdevEventPump(dev) { type, code, value, uptime ->
                val keys = hat.translateEvent(type, code, value)
                for (k in keys) {
                    RawEventFrame.writeKey(out, LinuxInputCodes.EV_KEY, k.evCode, k.value, uptime)
                    pending++
                }
                // 只在批次边界 flush：SYN_REPORT 是一帧的结束，也是最低延迟的 flush 点
                if ((type == EV_SYN && code == SYN_REPORT) || pending >= FLUSH_EVERY_FRAMES) {
                    out.flush()
                    pending = 0
                }
            }
            try {
                pump.run { stopFlag }
                runCatching { out.flush() }
            } catch (t: Throwable) {
                // 安全阀 ①：App 已死
                log("事件通道写入失败，判定 App 已死: $t")
                ungrab()
                onDied("事件通道断开")
            }
        }
    }

    // ------------------------------------------------------------ 看门狗 / 安全阀

    private fun startWatchdog(grabber: Grabber) {
        Thread({
            while (true) {
                SystemClock.sleep(WATCHDOG_TICK_MS)
                runCatching { grabber.checkHeartbeat() }
            }
        }, "gpm-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 安全阀 ②③：任何「App 已经不在了」的判定都走这里。
     *
     * 先确保 ungrab（把设备还给系统），再退出进程。绝不允许在 grab 状态下退出。
     */
    private fun safetyShutdown(reason: String) {
        log("安全阀触发：$reason → ungrab 并退出")
        runCatching { grabberRef?.ungrab() }
        SystemClock.sleep(50)
        exitProcess(0)
    }

    private fun exitProcess(code: Int) {
        runCatching { System.exit(code) }
        // System.exit 在 app_process 的极端情况下可能被挂住，兜底强杀
        Runtime.getRuntime().halt(code)
    }

    // ------------------------------------------------------------ 连接

    private fun connectWithRetry(name: String): LocalSocket? {
        var attempt = 0
        while (attempt < CONNECT_RETRIES) {
            val s = LocalSocket()
            try {
                s.connect(LocalSocketAddress(name))
                return s
            } catch (_: Throwable) {
                runCatching { s.close() }
            }
            attempt++
            SystemClock.sleep(CONNECT_INTERVAL_MS)
        }
        return null
    }

    // ------------------------------------------------------------ 注入

    /** 反射封装。进程已经以 root 运行，具备 INJECT_EVENTS 权限。 */
    internal class Injector {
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

        /**
         * 回注一个按键。
         *
         * `deviceId` 必须是 [VIRTUAL_KEYBOARD_DEVICE_ID](-1)：用 `KeyEvent(action, keyCode)`
         * 得到的 deviceId=0 不是已注册设备，系统会**静默丢弃**（T3 现场实测：
         * 回注 Home 键毫无反应，换 -1 后立刻生效）。规则来源见 [PassThroughEvent]。
         */
        fun key(action: Int, keyCode: Int): Boolean {
            val now = SystemClock.uptimeMillis()
            val event = KeyEvent(
                now, now, action, keyCode, 0, 0, VIRTUAL_KEYBOARD_DEVICE_ID, 0, 0,
                InputDevice.SOURCE_GAMEPAD,
            )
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

    // ------------------------------------------------------------ 日志

    /**
     * app_process 进程的 stdout 会写进 `su` 的管道，App 侧不一定读得到；
     * 这里优先用 logcat（`adb logcat -s RootInjector`），失败再退回 stderr。
     */
    private fun log(message: String) {
        val ok = runCatching { Log.i(TAG, message) }.isSuccess
        if (!ok) System.err.println("$TAG: $message")
    }

    private const val EVENT_BUFFER_BYTES = 8 * 1024
    private const val POLL_JOIN_TIMEOUT_MS = 600L
}
