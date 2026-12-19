package icu.wldwz.gamepadmapper.permission

import android.os.SystemClock
import android.util.Log
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 跑在 Shizuku shell 进程里的注入实现。
 *
 * 通过反射调用 `InputManager.injectInputEvent(InputEvent, int)` 直接投递事件，
 * 不经过 `input` 命令，避免每次注入 fork 进程带来的延迟（需求书 P0-1 要求 < 40ms）。
 * 反射失败时降级到 `input` 命令，保证功能可用但会慢一些。
 *
 * T3 新增内核独占：[grabDevice] / [ungrabDevice]。
 * `EVIOCGRAB` 后只有 grab 的那个 fd 能读到事件，因此**本进程必须同时是 reader** ——
 * grab 逻辑与 root 常驻进程共用 [EvdevIoctl] / [EvdevEventPump]，差异只在
 * 「谁持有 fd」（本进程）与「用哪条通道送回 App」（既有 AIDL 回调，而不是第二条 socket）。
 */
class InputInjectorService : IInputInjector.Stub() {

    private val tag = "InputInjector"

    private val inputManager: Any? by lazy { resolveInputManager() }
    private val injectMethod: Method? by lazy { resolveInjectMethod(inputManager) }

    private val capturing = AtomicBoolean(false)
    @Volatile private var captureThread: Thread? = null
    @Volatile private var captureProcess: Process? = null

    /** 最近的捕获回调，grab 结束后用于恢复只读捕获。 */
    @Volatile private var captureCallback: IInputInjector.IEventCallback? = null

    // ------------------------------------------------------------ 独占状态

    private val grabLock = Any()
    @Volatile private var grabbedDevice: GrabbedDevice? = null
    @Volatile private var grabThread: Thread? = null
    @Volatile private var grabStop = false

    // ------------------------------------------------------------ 注入

    override fun injectKeyEvent(event: KeyEvent): Boolean {
        // 跨进程传过来的是本地副本。这里统一走 PassThroughEvent.normalize：
        // deviceId=0 的事件会被系统静默丢弃（见 PassThroughEvent 注释），source 也一并补齐。
        val normalized = PassThroughEvent.normalize(event)

        val mgr = inputManager
        val method = injectMethod
        if (mgr != null && method != null) {
            return try {
                method.invoke(mgr, normalized, INJECT_INPUT_EVENT_MODE_ASYNC) as Boolean
            } catch (t: Throwable) {
                Log.w(tag, "injectKeyEvent reflection failed, fallback to input cmd", t)
                fallbackKey(normalized)
            }
        }
        return fallbackKey(normalized)
    }

    override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        return try {
            val mgr = inputManager
            val method = injectMethod
            if (mgr != null && method != null) {
                method.invoke(mgr, event, INJECT_INPUT_EVENT_MODE_ASYNC) as Boolean
            } else {
                fallbackTouch(action, x, y)
            }
        } catch (t: Throwable) {
            Log.w(tag, "injectMotionEvent reflection failed, fallback to input cmd", t)
            fallbackTouch(action, x, y)
        } finally {
            event.recycle()
        }
    }

    override fun execShell(cmd: String): String? = try {
        val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
        val out = BufferedReader(InputStreamReader(p.inputStream)).readText()
        p.waitFor()
        out
    } catch (t: Throwable) {
        Log.w(tag, "execShell failed: $cmd", t)
        null
    }

    // ------------------------------------------------------------ 只读捕获

    override fun startEventCapture(devicePath: String, callback: IInputInjector.IEventCallback) {
        if (!capturing.compareAndSet(false, true)) return
        captureCallback = callback
        captureThread = Thread({
            try {
                // getevent -lt 输出形如: [   1234.567890] /dev/input/event5: EV_KEY BTN_EAST DOWN
                val cmd = if (devicePath.isBlank()) "getevent -lt" else "getevent -lt $devicePath"
                val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
                captureProcess = p
                BufferedReader(InputStreamReader(p.inputStream)).forEachLine { line ->
                    if (!capturing.get()) return@forEachLine
                    parseGetEventLine(line)?.let { (type, code, value) ->
                        try {
                            callback.onRawEvent(type, code, value)
                        } catch (_: Throwable) {
                            // 回调跨进程失败不影响采集线程
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(tag, "event capture stopped", t)
            } finally {
                capturing.set(false)
            }
        }, "gpm-getevent").apply { isDaemon = true; start() }
    }

    override fun stopEventCapture() {
        capturing.set(false)
        runCatching { captureProcess?.destroy() }
        captureThread = null
        captureProcess = null
    }

    // ------------------------------------------------------------ 内核独占

    /**
     * 独占 [devicePath] 并把事件经 [callback] 推回 App。
     *
     * 这里与 root 档位共用 [EvdevIoctl]（open + EVIOCGRAB 三形状反射）与 [EvdevEventPump]
     * （poll + 结构体解析）。**不允许各写一份** —— 那是本项目最容易漂移的地方。
     */
    override fun grabDevice(devicePath: String, callback: IInputInjector.IEventCallback): Int {
        synchronized(grabLock) {
            if (grabbedDevice != null) return GrabResult.SUCCESS.code

            val outcome = EvdevIoctl.openAndGrab(devicePath)
            val device = outcome.device
            if (device == null) {
                Log.w(
                    tag,
                    "grabDevice 失败 path=$devicePath result=${outcome.result} detail=${outcome.detail}",
                )
                return outcome.result.code
            }

            grabbedDevice = device
            grabStop = false
            // helper 已成为唯一 reader：停掉 getevent，避免「两个 reader 都在读」的错觉
            stopEventCapture()
            grabThread = Thread({ pumpLoop(device, callback) }, "gpm-shell-grab").apply {
                isDaemon = true
                start()
            }
            Log.i(tag, "grabDevice 成功 path=$devicePath shape=${EvdevIoctl.probedShape}")
            return GrabResult.SUCCESS.code
        }
    }

    override fun ungrabDevice() {
        val device: GrabbedDevice?
        val thread: Thread?
        synchronized(grabLock) {
            device = grabbedDevice
            grabbedDevice = null
            grabStop = true
            thread = grabThread
            grabThread = null
        }
        if (device == null) return

        // 等读线程从 poll 返回（200ms 超时），避免 close 与 poll/read 并发
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(GRAB_JOIN_TIMEOUT_MS) }
        }
        device.release()
        Log.i(tag, "ungrabDevice 完成")

        // 恢复只读捕获，让停止独占后仍能拿到按键
        val cb = captureCallback
        if (cb != null && !capturing.get()) {
            runCatching { startEventCapture("", cb) }
        }
    }

    /**
     * 独占读循环。
     *
     * 安全阀：回调抛异常（App 进程已死）→ 立即 ungrab，否则手柄对该用户永久失灵。
     *
     * 十字键在 X5 Lite 上是 `EV_ABS` 的 HAT 轴（`ABS_HAT0X/Y`）：只转发 `EV_KEY` 会把它整个
     * 丢掉（K40 实测独占后十字键毫无事件）。这里用 [DpadHatTranslator] 把 HAT 轴转成合成
     * `EV_KEY`（`BTN_DPAD_*`），后续 `captured → route → PASS_THROUGH/SWALLOWED/MAPPED` 原样工作。
     * 翻译器随本循环生命周期（每次 grab 新建，ungrab 后自然丢弃）；仍按住的合成键由
     * `HeldKeyTracker` 在 stopExclusive 时补 UP。
     */
    private fun pumpLoop(device: GrabbedDevice, callback: IInputInjector.IEventCallback) {
        var callbackDead = false
        val hat = DpadHatTranslator()
        try {
            EvdevEventPump(device) { type, code, value, _ ->
                if (callbackDead) return@EvdevEventPump
                val keys = hat.translateEvent(type, code, value)
                for (k in keys) {
                    if (callbackDead) break
                    try {
                        callback.onRawEvent(LinuxInputCodes.EV_KEY, k.evCode, k.value)
                    } catch (t: Throwable) {
                        callbackDead = true
                        Log.w(tag, "事件回调失败（App 可能已死），立即 ungrab", t)
                        ungrabDevice()
                        break
                    }
                }
            }.run { grabStop }
        } catch (t: Throwable) {
            Log.w(tag, "独占读循环异常", t)
            ungrabDevice()
        }
    }

    // ---------------------------------------------------------------- 内部

    private fun fallbackKey(event: KeyEvent): Boolean {
        val name = KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_")
        val verb = if (event.action == KeyEvent.ACTION_DOWN) "keydown" else "keyup"
        return execShell("input $verb $name") != null
    }

    private fun fallbackTouch(action: Int, x: Float, y: Float): Boolean {
        if (action != MotionEvent.ACTION_DOWN) return true // 只在按下时发一次 tap 兜底
        return execShell("input tap ${x.toInt()} ${y.toInt()}") != null
    }

    private fun resolveInputManager(): Any? = try {
        val cls = Class.forName("android.hardware.input.InputManager")
        cls.getMethod("getInstance").invoke(null)
    } catch (t: Throwable) {
        Log.w(tag, "InputManager reflection unavailable", t)
        null
    }

    private fun resolveInjectMethod(mgr: Any?): Method? = try {
        mgr?.javaClass?.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
    } catch (t: Throwable) {
        Log.w(tag, "injectInputEvent not found", t)
        null
    }

    companion object {
        /** InputManager.INJECT_INPUT_EVENT_MODE_ASYNC */
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0

        /** 与 root 档位一致的读线程回收等待上限。 */
        private const val GRAB_JOIN_TIMEOUT_MS = 600L

        private val LINE_REGEX = Regex("""\[\s*[\d.]+\]\s+\S+:\s+(\S+)\s+(\S+)\s+(\S+)""")

        /** 解析 getevent -lt 的一行，返回 (type, code, value)；非事件行返回 null。 */
        internal fun parseGetEventLine(line: String): Triple<Int, Int, Int>? {
            val m = LINE_REGEX.find(line) ?: return null
            val type = evNameToCode(m.groupValues[1])
            val code = evNameToCode(m.groupValues[2])
            val value = when (val v = m.groupValues[3]) {
                "DOWN" -> 1
                "UP" -> 0
                else -> v.toIntOrNull() ?: return null
            }
            if (type < 0 || code < 0) return null
            return Triple(type, code, value)
        }

        /**
         * 把 `EV_KEY` / `BTN_EAST` / `ABS_X` 这类名字转成数值。
         * 走 linux/input-event-codes 常量表，避免依赖 getevent 的 -i 十六进制输出格式。
         */
        private fun evNameToCode(name: String): Int = when (name) {
            "EV_SYN" -> 0x00
            "EV_KEY" -> 0x01
            "EV_REL" -> 0x02
            "EV_ABS" -> 0x03
            "EV_MSC" -> 0x04
            "EV_SW" -> 0x05
            "EV_LED" -> 0x11
            "EV_SND" -> 0x12
            "EV_REP" -> 0x14
            "EV_FF" -> 0x15
            "EV_PWR" -> 0x16
            "EV_FF_STATUS" -> 0x17
            else -> LinuxInputCodes.lookup(name)
        }
    }
}

/**
 * linux/input-event-codes.h 的子集，够覆盖手柄会用到的键位。
 * 只列本项目实际需要的名字，其余返回 -1（上层按未识别处理）。
 */
internal object LinuxInputCodes {
    private val map: Map<String, Int> = buildMap {
        // 数字键（getevent 在某些机型上直接给数字）
        // 按键
        put("BTN_MISC", 0x100); put("BTN_0", 0x100); put("BTN_1", 0x101); put("BTN_2", 0x102)
        put("BTN_3", 0x103); put("BTN_4", 0x104); put("BTN_5", 0x105); put("BTN_6", 0x106)
        put("BTN_7", 0x107); put("BTN_8", 0x108); put("BTN_9", 0x109)
        put("BTN_MOUSE", 0x110); put("BTN_GAMEPAD", 0x130); put("BTN_JOYSTICK", 0x120)
        put("BTN_SOUTH", 0x130); put("BTN_EAST", 0x131); put("BTN_C", 0x132)
        put("BTN_NORTH", 0x133); put("BTN_WEST", 0x134)
        put("BTN_Z", 0x135); put("BTN_TL", 0x136); put("BTN_TR", 0x137)
        put("BTN_TL2", 0x138); put("BTN_TR2", 0x139); put("BTN_SELECT", 0x13a); put("BTN_START", 0x13b)
        put("BTN_MODE", 0x13c); put("BTN_THUMBL", 0x13d); put("BTN_THUMBR", 0x13e)
        put("BTN_DPAD_UP", 0x220); put("BTN_DPAD_DOWN", 0x221)
        put("BTN_DPAD_LEFT", 0x222); put("BTN_DPAD_RIGHT", 0x223)
        put("KEY_SELECT", 0x161); put("KEY_START", 0x162)
        // KEY_HOMEPAGE = 172 = 0xAC（曾误写为 0x172=370，该值不对应任何标准键）
        put("KEY_HOMEPAGE", 0xAC)
        put("KEY_BACK", 0x9e); put("KEY_HOME", 0x66); put("KEY_MENU", 0x8b)
        put("KEY_POWER", 0x74); put("KEY_ENTER", 0x1c); put("KEY_ESC", 0x01)
        // 摇杆轴
        put("ABS_X", 0x00); put("ABS_Y", 0x01); put("ABS_Z", 0x02)
        put("ABS_RX", 0x03); put("ABS_RY", 0x04); put("ABS_RZ", 0x05)
        // HAT 轴（十字键的 ABS 形态）：linux/input-event-codes.h 里是 0x10 / 0x11。
        // 曾误写成 0x08 / 0x09（那是 ABS_WHEEL / ABS_GAS），会让 getevent 文本里的
        // ABS_HAT0X/Y 解析成错误的轴号。
        put("ABS_HAT0X", 0x10); put("ABS_HAT0Y", 0x11)
        put("ABS_GAS", 0x09); put("ABS_BRAKE", 0x0a)
        // 相对轴
        put("REL_X", 0x00); put("REL_Y", 0x01)
        // 同步事件
        put("SYN_REPORT", 0x00); put("SYN_CONFIG", 0x01)
        put("SYN_MT_REPORT", 0x02); put("SYN_DROPPED", 0x03)
        // 杂项
        put("MSC_SERIAL", 0x00); put("MSC_SCAN", 0x04); put("MSC_TIMESTAMP", 0x05)
    }

    fun lookup(name: String): Int = map[name] ?: -1

    /** 是否为需要处理的按键类事件（EV_KEY）。 */
    const val EV_KEY = 0x01
    const val EV_ABS = 0x03
    const val EV_SYN = 0x00

    /** HAT 轴（十字键的 ABS 形态，linux/input-event-codes.h）。 */
    const val ABS_HAT0X = 0x10
    const val ABS_HAT0Y = 0x11

    /** 合成十字键用的 BTN_DPAD_*（与 [EvKeyToAndroidKeyCode] 的 0x220..0x223 对应）。 */
    const val BTN_DPAD_UP = 0x220
    const val BTN_DPAD_DOWN = 0x221
    const val BTN_DPAD_LEFT = 0x222
    const val BTN_DPAD_RIGHT = 0x223
}
