package icu.wldwz.gamepadmapper.permission

import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Root 档位适配器 —— **仅模拟器调试桩，禁止进入生产分支**（需求书 2.1 / 6.1）。
 *
 * 通过 su 执行 getevent / input 命令完成捕获与注入，用于加速注入原型开发与单元自测。
 * 实机不存在 su，任何在实机路径调用本类的分支都视为缺陷。
 */
class RootAdapter(
    private val suPath: String = "su",
) : PermissionAdapter {

    private val tag = "RootAdapter"

    override val tier = PermissionTier.ROOT

    private val capturing = AtomicBoolean(false)
    @Volatile private var captureProcess: Process? = null
    @Volatile private var shell: Process? = null
    private val shellLock = Any()

    override fun isAvailable(): Boolean = checkSu()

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

    override fun injectKeyEvent(event: KeyEvent): Boolean {
        val name = KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_")
        val verb = if (event.action == KeyEvent.ACTION_DOWN) "keydown" else "keyup"
        return execShell("input $verb $name") != null
    }

    override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean {
        // 走 input 命令注入，坐标精度为整数像素；细粒度滑动由注入引擎分帧下发
        val cmd = when (action) {
            MotionEvent.ACTION_DOWN -> "input motionevent DOWN ${x.toInt()} ${y.toInt()}"
            MotionEvent.ACTION_UP -> "input motionevent UP ${x.toInt()} ${y.toInt()}"
            MotionEvent.ACTION_MOVE -> "input motionevent MOVE ${x.toInt()} ${y.toInt()}"
            else -> return false
        }
        return execShell(cmd) != null
    }

    override fun execShell(cmd: String): String? = try {
        val p = Runtime.getRuntime().exec(arrayOf(suPath, "-c", cmd))
        val out = BufferedReader(InputStreamReader(p.inputStream)).readText()
        p.waitFor()
        out
    } catch (t: Throwable) {
        Log.w(tag, "execShell failed: $cmd", t)
        null
    }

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
                    val keyCode = EvKeyToAndroidKeyCode.map(code) ?: return@forEachLine
                    val action = if (value == 0) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN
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
        runCatching { shell?.destroy() }
        captureProcess = null
        shell = null
    }

    companion object {
        private const val SU_PROBE_TIMEOUT_MS = 1500L
    }

    /** 保持一个常驻 su shell，供高频注入复用，避免每次 fork。 */
    private fun persistentShell(): DataOutputStream = synchronized(shellLock) {
        val p = shell ?: Runtime.getRuntime().exec(suPath).also { shell = it }
        DataOutputStream(p.outputStream)
    }
}
