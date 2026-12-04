package icu.wldwz.gamepadmapper.permission

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import android.view.KeyEvent
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 实机唯一授权路径（需求书 2.1）。
 *
 * 通过 Shizuku 申请 shell 级权限，把 [InputInjectorService] 跑在 shell 进程里，
 * 由它反射调用 InputManager.injectInputEvent 完成注入。
 * Shizuku 未绑定 / 未授权 / 服务断开时，isAvailable() 变为 false，由上层触发降级。
 */
class ShizukuAdapter(
    private val context: Context,
) : PermissionAdapter {

    private val tag = "ShizukuAdapter"

    override val tier = PermissionTier.SHIZUKU

    @Volatile private var injector: IInputInjector? = null
    @Volatile private var bound = false
    private var latch: CountDownLatch? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            injector = service?.let { IInputInjector.Stub.asInterface(it) }
            bound = true
            latch?.countDown()
            Log.i(tag, "UserService connected: $name")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            injector = null
            bound = false
            Log.w(tag, "UserService disconnected: $name")
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE && grantResult == PackageManager.PERMISSION_GRANTED) {
            Log.i(tag, "Shizuku permission granted")
            bindService()
        } else {
            Log.w(tag, "Shizuku permission denied (grantResult=$grantResult)")
        }
    }

    init {
        Shizuku.addRequestPermissionResultListener(permissionListener)
    }

    override fun isAvailable(): Boolean =
        injector != null && bound && runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /** 申请权限并绑定 shell 进程服务；同步等待最多 [timeoutMs] 毫秒。 */
    fun requestAndBind(timeoutMs: Long = 3000): Boolean {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            Log.w(tag, "Shizuku binder not alive")
            return false
        }
        if (Shizuku.isPreV11()) {
            Log.w(tag, "Shizuku pre-v11 not supported")
            return false
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(REQUEST_CODE)
            return false // 结果由 permissionListener 异步回调
        }
        return bindService(timeoutMs)
    }

    private fun bindService(timeoutMs: Long = 3000): Boolean {
        if (bound && injector != null) return true
        val wait = CountDownLatch(1)
        latch = wait
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, InputInjectorService::class.java.name),
        )
            .daemon(true)
            .tag("gpm-injector")

        return try {
            Shizuku.bindUserService(args, connection)
            wait.await(timeoutMs, TimeUnit.MILLISECONDS) && injector != null
        } catch (t: Throwable) {
            Log.w(tag, "bindUserService failed", t)
            false
        }
    }

    override fun injectKeyEvent(event: KeyEvent): Boolean {
        val svc = injector ?: return false
        return try {
            svc.injectKeyEvent(event)
        } catch (t: Throwable) {
            Log.w(tag, "injectKeyEvent IPC failed", t)
            false
        }
    }

    override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean {
        val svc = injector ?: return false
        return try {
            svc.injectMotionEvent(action, x, y)
        } catch (t: Throwable) {
            Log.w(tag, "injectMotionEvent IPC failed", t)
            false
        }
    }

    override fun execShell(cmd: String): String? {
        val svc = injector ?: return null
        return try {
            svc.execShell(cmd)
        } catch (t: Throwable) {
            Log.w(tag, "execShell IPC failed", t)
            null
        }
    }

    override fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle {
        val svc = injector ?: return KeyListenerHandle { }
        val cb = object : IInputInjector.IEventCallback.Stub() {
            override fun onRawEvent(type: Int, code: Int, value: Int) {
                if (type != LinuxInputCodes.EV_KEY) return
                val keyCode = EvKeyToAndroidKeyCode.map(code) ?: return
                val action = if (value == 0) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN
                callback(KeyEvent(action, keyCode))
            }
        }
        return try {
            svc.startEventCapture("", cb)
            KeyListenerHandle { runCatching { svc.stopEventCapture() } }
        } catch (t: Throwable) {
            Log.w(tag, "registerKeyListener failed", t)
            KeyListenerHandle { }
        }
    }

    override fun release() {
        runCatching { injector?.stopEventCapture() }
        runCatching {
            Shizuku.unbindUserService(
                Shizuku.UserServiceArgs(
                    ComponentName(context.packageName, InputInjectorService::class.java.name),
                )
                    .daemon(true)
                    .tag("gpm-injector"),
                connection,
                true,
            )
        }
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionListener) }
        injector = null
        bound = false
    }

    companion object {
        const val REQUEST_CODE = 0x5A15
    }
}
