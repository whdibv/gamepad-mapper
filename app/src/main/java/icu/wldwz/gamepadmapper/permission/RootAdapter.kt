package icu.wldwz.gamepadmapper.permission

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStreamReader
import android.net.LocalSocketAddress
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
 * 捕获统一走 `getevent -lt`（shell 属于 input 组，root 更没问题）。
 * 实机不存在 su，任何在实机路径调用本类的分支都视为缺陷。
 */
class RootAdapter(
    private val context: Context? = null,
    private val suPath: String = "su",
) : PermissionAdapter {

    private val tag = "RootAdapter"

    override val tier = PermissionTier.ROOT

    private val capturing = AtomicBoolean(false)
    @Volatile private var captureProcess: Process? = null

    /** 常驻注入通道；null 表示未建立，[prepareHelper] 会在后台建立。 */
    @Volatile private var socket: LocalSocket? = null
    @Volatile private var socketOut: DataOutputStream? = null
    @Volatile private var socketIn: DataInputStream? = null
    private val socketLock = Any()

    /** 常驻通道状态机：空转 / 启动中 / 就绪 / 失败。 */
    @Volatile private var helperState = HelperState.IDLE
    @Volatile private var suProcess: Process? = null

    /** 降级标记，供状态页与日志区分「快通道」与「慢兜底」。 */
    @Volatile
    var usingFallback: Boolean = false
        private set

    private enum class HelperState { IDLE, STARTING, READY, FAILED }

    /**
     * 探测 su 是否真正可用。
     *
     * 必须带超时：MuMu 首次调用 su 会弹授权框，不设超时会无限阻塞；
     * 实机上没有 su，进程直接 exec 失败返回 false。
     */
    fun checkSu(timeoutMs: Long = SU_PROBE_TIMEOUT_MS): Boolean = try {
        val p = Runtime.getRuntime().exec(arrayOf(suPath, "-c", "id"))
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
        val action = event.action
        val keyCode = event.keyCode
        if (writeCommand { out ->
                out.writeByte(RootInjectorMain.OP_KEY)
                out.writeInt(keyCode)
                out.writeByte(action)
            }
        ) return true

        // 降级：fork input 命令（慢，但保证功能不中断）
        usingFallback = true
        val name = KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
        val verb = if (action == KeyEvent.ACTION_DOWN) "keydown" else "keyup"
        return execShell("input $verb $name") != null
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

    /**
     * 异步建立常驻通道（幂等、非阻塞）。
     *
     * app_process 起 JVM 在 MuMu 上约需 2–6 秒，必须放到后台线程慢慢等，
     * 期间注入自动走 input 降级，不影响功能。
     */
    fun prepareHelper() {
        if (!helperState.let { it == HelperState.IDLE }) return
        helperState = HelperState.STARTING
        Thread({
            val ok = try {
                connectHelperBlocking()
            } catch (t: Throwable) {
                Log.w(tag, "拉起常驻注入进程失败", t)
                false
            }
            helperState = if (ok) HelperState.READY else HelperState.FAILED
            if (!ok) usingFallback = true
        }, "gpm-helper-init").apply { isDaemon = true; start() }
    }

    private fun connectHelperBlocking(): Boolean {
        val ctx = context ?: run {
            Log.w(tag, "缺少 Context，无法定位 APK 路径，常驻通道不可用")
            return false
        }
        val apkPath = runCatching {
            ctx.packageManager.getApplicationInfo(ctx.packageName, 0).sourceDir
        }.getOrNull() ?: return false

        val socketName = socketName()

        // 先由 App 建 server，再拉起常驻进程由它反向连入。
        // 这样不存在「谁先起来」的竞态：进程随时起来都能连上。
        val server = try {
            LocalServerSocket(socketName)
        } catch (t: Throwable) {
            Log.w(tag, "无法创建 socket $socketName", t)
            return false
        }

        val cmd = "CLASSPATH=$apkPath app_process /system/bin " +
            "${RootInjectorMain::class.java.name} $socketName"
        try {
            suProcess = Runtime.getRuntime().exec(arrayOf(suPath, "-c", cmd))
        } catch (t: Throwable) {
            Log.w(tag, "拉起常驻注入进程失败", t)
            runCatching { server.close() }
            return false
        }

        // accept 本身没有超时参数，用看门狗关掉 server 让它抛出来
        val watchdog = Thread {
            android.os.SystemClock.sleep(ACCEPT_TIMEOUT_MS)
            runCatching { server.close() }
        }.apply { isDaemon = true; start() }

        val client = try {
            server.accept()
        } catch (t: Throwable) {
            Log.w(tag, "等待常驻注入进程连入超时（${ACCEPT_TIMEOUT_MS}ms）: ${t.message}")
            runCatching { server.close() }
            return false
        }

        return try {
            val input = DataInputStream(client.inputStream.buffered())
            val out = DataOutputStream(client.outputStream.buffered())
            // readByte 是有符号的，0xAA 会变成 -86，必须按无符号比较
            if ((input.readByte().toInt() and 0xFF) == RootInjectorMain.HELLO) {
                synchronized(socketLock) {
                    socket = client
                    socketIn = input
                    socketOut = out
                }
                usingFallback = false
                Log.i(tag, "常驻注入通道已建立（反向连入）")
                true
            } else {
                Log.w(tag, "握手字节不匹配，放弃常驻通道")
                runCatching { client.close() }
                false
            }
        } catch (t: Throwable) {
            Log.w(tag, "常驻通道握手失败", t)
            runCatching { client.close() }
            false
        }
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
        val p = Runtime.getRuntime().exec(arrayOf(suPath, "-c", cmd))
        val out = BufferedReader(InputStreamReader(p.inputStream)).readText()
        p.waitFor()
        out
    } catch (t: Throwable) {
        Log.w(tag, "execShell failed: $cmd", t)
        null
    }

    // ------------------------------------------------------------ 捕获

    override fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle {
        if (!capturing.compareAndSet(false, true)) return KeyListenerHandle { }
        val p = try {
            Runtime.getRuntime().exec(arrayOf(suPath, "-c", "getevent -lt"))
        } catch (t: Throwable) {
            Log.w(tag, "getevent start failed", t)
            capturing.set(false)
            return KeyListenerHandle { }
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
                    callback(KeyEvent(action, keyCode))
                }
            } catch (t: Throwable) {
                Log.w(tag, "getevent loop ended", t)
            } finally {
                capturing.set(false)
            }
        }, "gpm-getevent-root").apply { isDaemon = true; start() }

        return KeyListenerHandle {
            capturing.set(false)
            runCatching { captureProcess?.destroy() }
            captureProcess = null
        }
    }

    override fun release() {
        capturing.set(false)
        runCatching { captureProcess?.destroy() }
        captureProcess = null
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
    }

    companion object {
        private const val SU_PROBE_TIMEOUT_MS = 1500L

        /** app_process 起 JVM 在 MuMu 上实测约 8s，窗口放到 20s。 */
        private const val ACCEPT_TIMEOUT_MS = 20_000L
    }
}
