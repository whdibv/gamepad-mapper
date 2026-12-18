package icu.wldwz.gamepadmapper.permission

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Root 档位适配器 —— **仅模拟器调试桩，禁止进入生产分支**（需求书 2.1 / 6.1）。
 *
 * 注入走两条路：
 * 1. **首选**：`app_process` 以 root 拉起常驻进程 [RootInjectorMain]，进程内反射注入。
 *    实测比 `input` 命令快一个数量级，是满足 P0-1「Root 通道 < 20ms」的可行路径。
 * 2. **降级**：常驻进程起不来时退回 `su -c input ...`，功能可用但延迟超标，
 *    日志与 [usingFallback] 会明确标记，不静默劣化。
 *
 * 捕获同样有两条路（T3）：
 * - 未独占：`getevent -lt`（shell 属于 input 组，root 更没问题）；
 * - **已独占**：常驻进程 grab 住设备后自己成为 reader，经**第二条 socket** 推 [RawEventFrame] 帧。
 *   此时 `getevent` 什么也读不到（这正是 `EVIOCGRAB` 的语义），必须由本类的
 *   事件通道读线程接管回调。
 *
 * 实机不存在 su，任何在实机路径调用本类的分支都视为缺陷。
 */
class RootAdapter(
    private val context: Context? = null,
    private val suPath: String = "su",
    /**
     * 进程执行入口，默认走 [Runtime.getRuntime]；抽成构造参数只为一处可注入的测试缝
     * （单测环境没有 su，su 分支的成功/超时路径必须靠假进程覆盖），不改变任何对外行为。
     */
    private val exec: (Array<String>) -> Process = { Runtime.getRuntime().exec(it) },
) : PermissionAdapter, ExclusiveGrabber {

    private val tag = "RootAdapter"

    override val tier = PermissionTier.ROOT

    // ------------------------------------------------------------ 捕获状态

    private val capturing = AtomicBoolean(false)
    @Volatile private var captureProcess: Process? = null

    /** 按键回调（由 [registerKeyListener] 装入）。getevent 与独占通道共用同一个回调。 */
    @Volatile private var keyCallback: ((KeyEvent) -> Unit)? = null

    // ------------------------------------------------------------ 常驻通道状态

    /** 常驻注入通道；null 表示未建立，[prepareHelper] 会在后台建立。 */
    @Volatile private var socket: LocalSocket? = null
    @Volatile private var socketOut: DataOutputStream? = null
    @Volatile private var socketIn: DataInputStream? = null
    private val socketLock = Any()

    /** 独占事件通道（第二条 socket，helper 反向连入后单向推送帧）。 */
    @Volatile private var eventSocket: LocalSocket? = null
    @Volatile private var eventReaderThread: Thread? = null

    /** 常驻通道状态机：空转 / 启动中 / 就绪 / 失败。 */
    @Volatile private var helperState = HelperState.IDLE
    @Volatile private var suProcess: Process? = null
    private val helperLock = Any()

    @Volatile private var pingEnabled = false
    @Volatile private var released = false

    /** 降级标记，供状态页与日志区分「快通道」与「慢兜底」。 */
    @Volatile
    var usingFallback: Boolean = false
        private set

    // ------------------------------------------------------------ 独占状态

    @Volatile
    private var exclusiveFlag = false

    override val exclusiveActive: Boolean get() = exclusiveFlag

    /** 仍按住的回注键台账：ungrab 前必须补 UP，否则卡键（P0 缺陷）。 */
    private val heldKeys = HeldKeyTracker()

    private enum class HelperState { IDLE, STARTING, READY, FAILED }

    /**
     * 探测 su 是否真正可用。
     *
     * 必须带超时：MuMu 首次调用 su 会弹授权框，不设超时会无限阻塞；
     * 实机上没有 su，进程直接 exec 失败返回 false。
     */
    fun checkSu(timeoutMs: Long = SU_PROBE_TIMEOUT_MS): Boolean = try {
        val p = exec(arrayOf(suPath, "-c", "id"))
        val out = BufferedReader(InputStreamReader(p.inputStream)).readText()
        if (!p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            Log.w(tag, "su probe timed out after ${timeoutMs}ms（可能正在等待授权弹窗）")
            p.destroyForcibly()
            false
        } else {
            out.contains("uid=0")
        }
    } catch (t: Throwable) {
        Log.w(tag, "su probe failed", t)
        false
    }

    override fun isAvailable(): Boolean = checkSu()

    // ------------------------------------------------------------ 注入

    override fun injectKeyEvent(event: KeyEvent): Boolean {
        val ok = writeCommand { out ->
            out.writeByte(RootInjectorMain.OP_KEY)
            out.writeInt(event.keyCode)
            out.writeByte(event.action)
        } || run {
            // 降级：fork input 命令（慢，但保证功能不中断）
            usingFallback = true
            val name = KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_")
            val verb = if (event.action == KeyEvent.ACTION_DOWN) "keydown" else "keyup"
            execShell("input $verb $name") != null
        }
        // 只在独占期间记账：非独占时系统自己维护按键状态，补发 UP 会制造幽灵抬起
        if (ok && exclusiveFlag) heldKeys.record(event.action, event.keyCode)
        return ok
    }

    override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean {
        if (writeCommand { out ->
                out.writeByte(RootInjectorMain.OP_MOTION)
                out.writeByte(action)
                out.writeFloat(x)
                out.writeFloat(y)
            }
        ) return true

        usingFallback = true
        val cmd = when (action) {
            MotionEvent.ACTION_DOWN -> "input motionevent DOWN ${x.toInt()} ${y.toInt()}"
            MotionEvent.ACTION_UP -> "input motionevent UP ${x.toInt()} ${y.toInt()}"
            MotionEvent.ACTION_MOVE -> "input motionevent MOVE ${x.toInt()} ${y.toInt()}"
            else -> return false
        }
        return execShell(cmd) != null
    }

    /**
     * 向常驻进程写一条命令并读回报。
     *
     * 只在通道已就绪时执行，绝不在这里做「启动并等待」——那会把调用方阻塞数秒，
     * 在 UI 线程触发 ANR（本项目踩过）。未就绪时立即返回 false 由调用方降级。
     */
    private inline fun writeCommand(crossinline block: (DataOutputStream) -> Unit): Boolean {
        if (helperState != HelperState.READY) return false
        return synchronized(socketLock) {
            val out = socketOut ?: return false
            val input = socketIn ?: return false
            try {
                block(out)
                out.flush()
                (input.readByte().toInt() and 0xFF) == 1
            } catch (t: Throwable) {
                Log.w(tag, "常驻注入通道异常，关闭并等待重建", t)
                closeHelperLocked()
                helperState = HelperState.IDLE
                false
            }
        }
    }

    // ------------------------------------------------------------ 独占（ExclusiveGrabber）

    /**
     * 独占设备并接管事件读取。
     *
     * 会阻塞到常驻进程就绪（`app_process` 起 JVM 在 MuMu 上约 2–8s），
     * 因此**只能从后台线程调用**。
     */
    override fun startExclusive(devicePath: String): GrabResult {
        if (exclusiveFlag) return GrabResult.SUCCESS
        if (!ensureHelperReady()) {
            Log.w(tag, "常驻进程不可用，无法独占 $devicePath")
            return GrabResult.FAILED
        }

        val raw = synchronized(socketLock) {
            val out = socketOut ?: return@synchronized GRAB_CHANNEL_LOST
            val input = socketIn ?: return@synchronized GRAB_CHANNEL_LOST
            try {
                out.writeByte(RootInjectorMain.OP_GRAB)
                out.writeUTF(devicePath)
                out.flush()
                input.readByte().toInt() and 0xFF
            } catch (t: Throwable) {
                Log.w(tag, "OP_GRAB 失败", t)
                closeHelperLocked()
                helperState = HelperState.IDLE
                GRAB_CHANNEL_LOST
            }
        }

        val result = if (raw == GRAB_CHANNEL_LOST) GrabResult.FAILED else GrabResult.fromCode(raw)
        if (result == GrabResult.SUCCESS) {
            exclusiveFlag = true
            // helper 已是该设备唯一的 reader；继续跑 getevent 只会制造「好像也在读」的错觉
            stopGetEventCapture()
            Log.i(tag, "已独占 $devicePath（事件由 helper 推送，getevent 已停）")
        } else {
            Log.w(tag, "独占失败 $devicePath → $result")
        }
        return result
    }

    /**
     * 解除独占。
     *
     * 顺序是硬要求（设计文档 5.3）：先置 `exclusiveActive=false`（此后上层不再回注）
     * → 补发仍按住的回注键 UP（防卡键）→ 真正 ungrab → 恢复只读捕获。
     */
    override fun stopExclusive() {
        if (!exclusiveFlag) {
            // 幂等；但状态机可能与 helper 不同步，仍补一次 ungrab
            sendUngrab()
            return
        }
        exclusiveFlag = false

        val flushed = heldKeys.flushUps { keyCode ->
            injectKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
        if (flushed > 0) Log.i(tag, "ungrab 前补发 $flushed 个回注键 UP（防卡键）")

        sendUngrab()

        if (!released && keyCallback != null) {
            startGetEventCapture()
        }
    }

    private fun sendUngrab() {
        synchronized(socketLock) {
            val out = socketOut ?: return
            val input = socketIn ?: return
            try {
                out.writeByte(RootInjectorMain.OP_UNGRAB)
                out.flush()
                input.readByte()
                Log.i(tag, "OP_UNGRAB 已确认")
            } catch (t: Throwable) {
                Log.w(tag, "OP_UNGRAB 失败（helper 可能已退出，fd 会随进程结束释放）", t)
                closeHelperLocked()
                helperState = HelperState.IDLE
            }
        }
    }

    // ------------------------------------------------------------ 常驻通道建立

    /**
     * 异步建立常驻通道（幂等、非阻塞）。
     *
     * app_process 起 JVM 在 MuMu 上约需 2–6 秒，必须放到后台线程慢慢等，
     * 期间注入自动走 input 降级，不影响功能。
     */
    fun prepareHelper() {
        if (helperState == HelperState.READY || helperState == HelperState.STARTING) return
        Thread({ ensureHelperReady() }, "gpm-helper-init").apply { isDaemon = true; start() }
    }

    /** 确保常驻通道就绪；必要时同步建立（会阻塞数秒）。 */
    private fun ensureHelperReady(): Boolean {
        if (helperState == HelperState.READY) return true
        synchronized(helperLock) {
            if (helperState == HelperState.READY) return true
            helperState = HelperState.STARTING
            val ok = try {
                connectHelperBlocking()
            } catch (t: Throwable) {
                Log.w(tag, "拉起常驻注入进程失败", t)
                false
            }
            helperState = if (ok) HelperState.READY else HelperState.FAILED
            if (!ok) usingFallback = true
            return ok
        }
    }

    /**
     * 建立两条 socket 通道。
     *
     * 顺序关键：**两个 `LocalServerSocket` 都必须在拉起 helper 之前建好**。
     * helper 连上命令通道后会立刻去连事件通道，晚建就会连不上。
     */
    private fun connectHelperBlocking(): Boolean {
        val ctx = context ?: run {
            Log.w(tag, "缺少 Context，无法定位 APK 路径，常驻通道不可用")
            return false
        }
        val apkPath = runCatching {
            ctx.packageManager.getApplicationInfo(ctx.packageName, 0).sourceDir
        }.getOrNull() ?: return false

        val cmdName = socketName()
        val eventName = cmdName + RootInjectorMain.EVENT_SOCKET_SUFFIX

        // 先由 App 建 server，再拉起常驻进程由它反向连入。
        // 这样不存在「谁先起来」的竞态：进程随时起来都能连上。
        val cmdServer = try {
            LocalServerSocket(cmdName)
        } catch (t: Throwable) {
            Log.w(tag, "无法创建命令 socket $cmdName", t)
            return false
        }
        val eventServer = try {
            LocalServerSocket(eventName)
        } catch (t: Throwable) {
            Log.w(tag, "无法创建事件 socket $eventName", t)
            runCatching { cmdServer.close() }
            return false
        }

        val cmd = "CLASSPATH=$apkPath app_process /system/bin " +
            "${RootInjectorMain::class.java.name} $cmdName $eventName"
        val process = try {
            exec(arrayOf(suPath, "-c", cmd))
        } catch (t: Throwable) {
            Log.w(tag, "拉起常驻注入进程失败", t)
            runCatching { cmdServer.close() }
            runCatching { eventServer.close() }
            return false
        }
        suProcess = process
        pumpHelperOutput(process)

        // accept 本身没有超时参数，用看门狗关掉 server 让它抛出来
        Thread({
            SystemClock.sleep(ACCEPT_TIMEOUT_MS)
            runCatching { cmdServer.close() }
            runCatching { eventServer.close() }
        }, "gpm-helper-accept-watchdog").apply { isDaemon = true; start() }

        val cmdClient = try {
            cmdServer.accept()
        } catch (t: Throwable) {
            Log.w(tag, "等待常驻注入进程连入超时（${ACCEPT_TIMEOUT_MS}ms）: ${t.message}")
            runCatching { cmdServer.close() }
            runCatching { eventServer.close() }
            return false
        }

        val cmdInput = try {
            cmdClient.soTimeout = ACCEPT_TIMEOUT_MS.toInt()
            val input = DataInputStream(cmdClient.inputStream.buffered())
            val out = DataOutputStream(cmdClient.outputStream.buffered())
            // readByte 是有符号的，0xAA 会变成 -86，必须按无符号比较
            if ((input.readByte().toInt() and 0xFF) != RootInjectorMain.HELLO) {
                Log.w(tag, "握手字节不匹配，放弃常驻通道")
                runCatching { cmdClient.close() }
                runCatching { cmdServer.close() }
                runCatching { eventServer.close() }
                return false
            }
            cmdClient.soTimeout = 0
            synchronized(socketLock) {
                socket = cmdClient
                socketIn = input
                socketOut = out
            }
            input
        } catch (t: Throwable) {
            Log.w(tag, "常驻通道握手失败", t)
            runCatching { cmdClient.close() }
            runCatching { cmdServer.close() }
            runCatching { eventServer.close() }
            return false
        }
        // 保持引用，避免编译器把 input 判为未使用；真正的读写都走 socketIn/socketOut
        Log.d(tag, "命令通道就绪（input=${cmdInput.hashCode()}）")

        // 事件通道：helper 连上后单向推送帧，App 只读
        val eventClient = try {
            eventServer.accept()
        } catch (t: Throwable) {
            Log.w(tag, "等待事件通道连入超时（${ACCEPT_TIMEOUT_MS}ms）: ${t.message}")
            runCatching { cmdServer.close() }
            runCatching { eventServer.close() }
            closeHelperLocked()
            return false
        }

        runCatching { cmdServer.close() }
        runCatching { eventServer.close() }
        Log.i(tag, "常驻注入通道已建立（反向连入，命令 + 事件双 socket）")

        attachEventChannel(eventClient)
        startPingLoop()
        usingFallback = false
        return true
    }

    private fun attachEventChannel(client: LocalSocket) {
        eventSocket = client
        val input = DataInputStream(client.inputStream.buffered())
        eventReaderThread = Thread({ readEventFrames(input) }, "gpm-event-reader").apply {
            isDaemon = true
            start()
        }
    }

    /** 读独占事件帧，逐帧翻译成 [KeyEvent] 后回调（与 getevent 路径共用 [keyCallback]）。 */
    private fun readEventFrames(input: DataInputStream) {
        while (true) {
            val frame = try {
                RawEventFrame.read(input)
            } catch (e: EOFException) {
                Log.i(tag, "事件通道已关闭（helper 退出）")
                break
            } catch (t: Throwable) {
                Log.w(tag, "事件通道读取失败", t)
                break
            }
            when (frame) {
                is RawEventFrame.Frame.Key -> dispatchRawKey(frame)
                is RawEventFrame.Frame.State -> dispatchState(frame)
                null -> {
                    Log.w(tag, "事件通道出现未知帧类型，流已失步，断开")
                    break
                }
            }
        }
        // 通道没了，独占必然已经失效：必须立刻置 false，禁止上层继续回注（否则双触发）
        if (exclusiveFlag) {
            Log.w(tag, "事件通道断开但 exclusiveActive=true，强制置 false")
            exclusiveFlag = false
        }
    }

    private fun dispatchRawKey(frame: RawEventFrame.Frame.Key) {
        if (frame.evType != LinuxInputCodes.EV_KEY) return
        val keyCode = EvKeyToAndroidKeyCode.map(frame.evCode)
        if (keyCode == null) {
            // 未映射的键也要留痕：门禁①要求「无漏报」，靠这条日志发现漏报
            Log.d(
                tag,
                "captured evCode=${frame.evCode} (${EvKeyToAndroidKeyCode.evNameOf(frame.evCode)}) → 未映射（忽略）",
            )
            return
        }
        val action = if (frame.evValue == 0) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN
        // 独占通道的实际证据：日志里能看到每个 evCode
        Log.d(
            tag,
            "captured evCode=${frame.evCode} → ${KeyEvent.keyCodeToString(keyCode)} " +
                "value=${frame.evValue} uptime=${frame.uptimeMs} (grab)",
        )
        keyCallback?.invoke(KeyEvent(action, keyCode))
    }

    private fun dispatchState(frame: RawEventFrame.Frame.State) {
        val name = when (frame.state) {
            RawEventFrame.STATE_GRABBED -> "GRABBED"
            RawEventFrame.STATE_RELEASED -> "RELEASED"
            RawEventFrame.STATE_FAILED -> "FAILED"
            else -> "UNKNOWN(${frame.state})"
        }
        Log.i(tag, "MSG_STATE($name) code=${frame.code} → ${GrabResult.fromCode(frame.code)}")
    }

    /** 心跳：helper 侧看门狗靠它判断 App 是否还活着（5s 收不到就 ungrab 退出）。 */
    private fun startPingLoop() {
        if (pingEnabled) return
        pingEnabled = true
        Thread({
            while (pingEnabled) {
                SystemClock.sleep(PING_INTERVAL_MS)
                if (pingEnabled && helperState == HelperState.READY) {
                    writeCommand { it.writeByte(RootInjectorMain.OP_PING) }
                }
            }
        }, "gpm-helper-ping").apply { isDaemon = true; start() }
    }

    /**
     * 把 helper 的 stderr 接进 logcat。
     *
     * 不接的话，`app_process` 启动失败（类找不到、权限不足）只在管道里留一行字，
     * 现象是「独占一直 UNSUPPORTED / FAILED」而毫无线索 —— 本项目已经踩过一次。
     */
    private fun pumpHelperOutput(process: Process) {
        Thread({
            runCatching {
                BufferedReader(InputStreamReader(process.errorStream)).forEachLine { line ->
                    if (line.isNotBlank()) Log.w("$tag/helper", line)
                }
            }
        }, "gpm-helper-stderr").apply { isDaemon = true; start() }
        Thread({
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream)).forEachLine { line ->
                    if (line.isNotBlank()) Log.i("$tag/helper", line)
                }
            }
        }, "gpm-helper-stdout").apply { isDaemon = true; start() }
    }

    private fun socketName(): String =
        RootInjectorMain.DEFAULT_SOCKET + "_" + android.os.Process.myPid()

    private fun closeHelperLocked() {
        runCatching { socket?.close() }
        socket = null
        socketIn = null
        socketOut = null
    }

    // ------------------------------------------------------------ shell

    override fun execShell(cmd: String): String? = try {
        val p = exec(arrayOf(suPath, "-c", cmd))
        val out = BufferedReader(InputStreamReader(p.inputStream)).readText()
        p.waitFor()
        out
    } catch (t: Throwable) {
        Log.w(tag, "execShell failed: $cmd", t)
        null
    }

    // ------------------------------------------------------------ 捕获（只读路径）

    override fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle {
        keyCallback = callback
        // 若已独占，事件由 helper 推过来，不需要也不允许再起 getevent
        if (!exclusiveFlag) startGetEventCapture()
        return KeyListenerHandle {
            keyCallback = null
            stopGetEventCapture()
        }
    }

    private fun startGetEventCapture() {
        if (!capturing.compareAndSet(false, true)) return
        val p = try {
            exec(arrayOf(suPath, "-c", "getevent -lt"))
        } catch (t: Throwable) {
            Log.w(tag, "getevent start failed", t)
            capturing.set(false)
            return
        }
        captureProcess = p
        Thread({
            try {
                BufferedReader(InputStreamReader(p.inputStream)).forEachLine { line ->
                    if (!capturing.get()) return@forEachLine
                    val parsed = InputInjectorService.parseGetEventLine(line) ?: return@forEachLine
                    val (type, code, value) = parsed
                    if (type != LinuxInputCodes.EV_KEY) return@forEachLine
                    val keyCode = EvKeyToAndroidKeyCode.map(code)
                    if (keyCode == null) {
                        // 未映射的键也要留痕：门禁①要求「无漏报」，靠这条日志发现漏报
                        Log.d(tag, "captured evCode=$code → 未映射（忽略）")
                        return@forEachLine
                    }
                    val action = if (value == 0) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN
                    // 捕获通道的实际证据：门禁①要求全键位无漏报，日志里要能看到每个 keyCode
                    Log.d(tag, "captured evCode=$code → ${KeyEvent.keyCodeToString(keyCode)} value=$value")
                    keyCallback?.invoke(KeyEvent(action, keyCode))
                }
            } catch (t: Throwable) {
                Log.w(tag, "getevent loop ended", t)
            } finally {
                capturing.set(false)
            }
        }, "gpm-getevent-root").apply { isDaemon = true; start() }
    }

    private fun stopGetEventCapture() {
        capturing.set(false)
        runCatching { captureProcess?.destroy() }
        captureProcess = null
    }

    override fun release() {
        released = true
        // 先真正 ungrab（内部含卡键补 UP），否则手柄对该用户永久失灵
        stopExclusive()
        pingEnabled = false
        keyCallback = null
        stopGetEventCapture()
        val reader = eventReaderThread
        eventReaderThread = null
        runCatching { eventSocket?.close() }
        eventSocket = null
        if (reader != null && reader !== Thread.currentThread()) {
            runCatching { reader.join(EVENT_READER_JOIN_MS) }
        }
        synchronized(socketLock) {
            runCatching {
                socketOut?.writeByte(RootInjectorMain.OP_EXIT)
                socketOut?.flush()
            }
            closeHelperLocked()
        }
        runCatching { suProcess?.destroy() }
        suProcess = null
        helperState = HelperState.IDLE
        usingFallback = false
    }

    companion object {
        private const val SU_PROBE_TIMEOUT_MS = 1500L

        /** app_process 起 JVM 在 MuMu 上实测约 8s，窗口放到 20s。 */
        private const val ACCEPT_TIMEOUT_MS = 20_000L

        /** 心跳间隔：必须显著小于 helper 侧 5s 的超时。 */
        private const val PING_INTERVAL_MS = 2_000L

        /** `OP_GRAB` 通道已断的哨兵值（真实回包是 0..5）。 */
        private const val GRAB_CHANNEL_LOST = -1

        /** release 时等事件读线程收尾的上限。 */
        private const val EVENT_READER_JOIN_MS = 500L
    }
}
