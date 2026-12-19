package icu.wldwz.gamepadmapper.permission

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import android.view.KeyEvent
import icu.wldwz.gamepadmapper.BuildConfig
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Shizuku 授权申请通道（T7 门禁⑥）。
 *
 * [PermissionManager] 在 [ShizukuState.NEED_PERMISSION] 时通过本接口发起系统授权框；
 * 抽成接口是为了让权限管理器的单测不触碰 Shizuku 静态 API。
 */
interface ShizukuPermissionRequester {
    /**
     * 申请权限并绑定 shell 进程服务；同步等待最多 [timeoutMs] 毫秒。
     *
     * - 未授权：调 `Shizuku.requestPermission` 弹授权框并立即返回 false，
     *   结果经 `onPermissionResult` 回调异步通知；
     * - 已授权：直接绑定 UserService，返回是否绑定成功。
     */
    fun requestAndBind(timeoutMs: Long = 3000): Boolean
}

/**
 * 实机唯一授权路径（需求书 2.1）。
 *
 * 通过 Shizuku 申请 shell 级权限，把 [InputInjectorService] 跑在 shell 进程里，
 * 由它反射调用 InputManager.injectInputEvent 完成注入。
 * Shizuku 未绑定 / 未授权 / 服务断开时，isAvailable() 变为 false，由上层触发降级。
 *
 * T3：本类同时实现 [ExclusiveGrabber]。grab 只能发生在**持有 fd 的 shell 进程**里，
 * 因此这里只做 AIDL 转发；事件经既有 `IEventCallback`（oneway）回到本进程，
 * 与 root 档位共用 [EvdevIoctl] / [EvdevEventPump] / [HeldKeyTracker]。
 */
class ShizukuAdapter(
    private val context: Context,
    /** 授权结果回调：true=已允许（已尝试 bind UserService），false=被拒绝。 */
    private val onPermissionResult: ((granted: Boolean) -> Unit)? = null,
) : PermissionAdapter, ExclusiveGrabber, ShizukuPermissionRequester {

    private val tag = "ShizukuAdapter"

    override val tier = PermissionTier.SHIZUKU

    @Volatile private var injector: IInputInjector? = null
    @Volatile private var bound = false
    private var latch: CountDownLatch? = null

    /** 按键回调（由 [registerKeyListener] 装入）。getevent 与独占通道共用。 */
    @Volatile private var keyCallback: ((KeyEvent) -> Unit)? = null

    /** 只读捕获的 AIDL 回调，grab 结束后用它恢复捕获。 */
    @Volatile private var captureCallback: IInputInjector.IEventCallback? = null

    @Volatile private var exclusiveFlag = false
    override val exclusiveActive: Boolean get() = exclusiveFlag

    /** 仍按住的回注键台账：ungrab 前必须补 UP，否则卡键（P0 缺陷）。 */
    private val heldKeys = HeldKeyTracker()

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
            exclusiveFlag = false
            Log.w(tag, "UserService disconnected: $name")
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != REQUEST_CODE) return@OnRequestPermissionResultListener
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            Log.i(tag, "Shizuku permission granted")
            // 回调经 Shizuku 的 MAIN_HANDLER 派发在主线程：bindService 要等 UserService
            // 连接（最长 3s），不能卡主线程 —— 放后台线程绑定，完成后再通知 PermissionManager。
            bindExecutor.execute {
                val boundOk = runCatching { bindService() }.getOrDefault(false)
                Log.i(tag, "Shizuku permission granted, bindUserService=$boundOk")
                runCatching { onPermissionResult?.invoke(true) }
            }
        } else {
            Log.w(tag, "Shizuku permission denied (grantResult=$grantResult)")
            runCatching { onPermissionResult?.invoke(false) }
        }
    }

    init {
        Shizuku.addRequestPermissionResultListener(permissionListener)
    }

    override fun isAvailable(): Boolean =
        injector != null && bound && runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /**
     * 申请权限并绑定 shell 进程服务；同步等待最多 [timeoutMs] 毫秒。
     *
     * 实现 [ShizukuPermissionRequester]：未授权时弹授权框并返回 false，
     * 结果经 [onPermissionResult] 异步回调；已授权时直接 bind。
     */
    override fun requestAndBind(timeoutMs: Long): Boolean {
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

    /**
     * UserService 参数。
     *
     * **`.version(BuildConfig.VERSION_CODE)` 是必须的**：本 UserService 是 `daemon(true)`，
     * 进程（`:gpm`）生命周期长于 App 进程 —— 升级安装 App **不会**杀掉它。Shizuku 官方 javadoc
     * 对 `version()` 的语义是「Use a different version code after upgrade can tell the server to
     * recreate the user service」；version 不变就复用旧进程（Shizuku-API issue #89：「更新了
     * Service 文件，但运行起来还是执行之前的代码逻辑」）。
     *
     * 这个坑踩过两次：T3 给 [IInputInjector] 加 `grabDevice`/`ungrabDevice` 时版本号不变，
     * 调新方法抛 `TransactionException`（风险 R7）；0.1.5 改 [InputInjectorService] 的
     * `pumpLoop`（十字键 HAT 轴翻译）时仍用常量 2，Shizuku 复用 0.1.4 的旧 `:gpm` 进程，
     * 旧 `pumpLoop` 继续只转发 `EV_KEY`，十字键照样被丢（K40 两份日志没有任何 544–547）。
     *
     * 现在绑 [BuildConfig.VERSION_CODE]：项目约定每次出包 versionCode +1，所以**每次发版都会让
     * Shizuku 重建 UserService**，以后再改 UserService 实现也不会跑旧代码。
     *
     * **`.processNameSuffix(...)` 也是必须的**：Shizuku 13.x 里 `daemon(true)` 的
     * UserService 若缺它，`UserServiceArgs.forAdd()` 直接 NPE（`process name suffix must not be null`），
     * 表现为授权成功但 bindUserService 永远失败、SHIZUKU 档位是空的。
     * bind 与 unbind 必须用**同一份**参数，否则 Shizuku 拒绝解绑 —— 两边都走本函数
     * （Shizuku 以 tag 作为连接缓存键）。
     */
    private fun userServiceArgs(): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, InputInjectorService::class.java.name),
        )
            .daemon(true)
            .tag("gpm-injector")
            .version(BuildConfig.VERSION_CODE)
            .processNameSuffix(PROCESS_NAME_SUFFIX)

    private fun bindService(timeoutMs: Long = 3000): Boolean {
        if (bound && injector != null) return true
        val wait = CountDownLatch(1)
        latch = wait
        return try {
            Log.i(tag, "bindUserService：tag=gpm-injector version=${BuildConfig.VERSION_CODE}")
            Shizuku.bindUserService(userServiceArgs(), connection)
            wait.await(timeoutMs, TimeUnit.MILLISECONDS) && injector != null
        } catch (t: Throwable) {
            Log.w(tag, "bindUserService failed", t)
            false
        }
    }

    // ------------------------------------------------------------ 注入

    override fun injectKeyEvent(event: KeyEvent): Boolean {
        val svc = injector ?: return false
        val ok = try {
            svc.injectKeyEvent(event)
        } catch (t: Throwable) {
            Log.w(tag, "injectKeyEvent IPC failed", t)
            false
        }
        // 只在独占期间记账：非独占时系统自己维护按键状态，补发 UP 会制造幽灵抬起
        if (ok && exclusiveFlag) heldKeys.record(event.action, event.keyCode)
        return ok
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

    // ------------------------------------------------------------ 内核独占

    override fun startExclusive(devicePath: String): GrabResult {
        if (exclusiveFlag) return GrabResult.SUCCESS
        val svc = injector ?: run {
            Log.w(tag, "UserService 未连接，无法独占 $devicePath")
            return GrabResult.FAILED
        }

        val callback = object : IInputInjector.IEventCallback.Stub() {
            override fun onRawEvent(type: Int, code: Int, value: Int) {
                dispatchRawEvent(type, code, value)
            }
        }

        val code = try {
            svc.grabDevice(devicePath, callback)
        } catch (t: Throwable) {
            Log.w(tag, "grabDevice IPC failed", t)
            return GrabResult.FAILED
        }

        val result = GrabResult.fromCode(code)
        Log.i(DIAG_TAG, "ShizukuAdapter.startExclusive path=$devicePath code=$code result=$result")
        if (result == GrabResult.SUCCESS) {
            exclusiveFlag = true
            Log.i(tag, "已独占 $devicePath（事件经 AIDL 回调）")
        } else {
            Log.w(tag, "独占失败 $devicePath → $result")
        }
        return result
    }

    /**
     * 解除独占。
     *
     * 顺序（设计文档 5.3）：先置 `exclusiveActive=false` → 补发仍按住的回注键 UP → 真正 ungrab。
     */
    override fun stopExclusive() {
        if (!exclusiveFlag) {
            // 幂等；但状态机可能与 UserService 不同步，仍补一次 ungrab
            runCatching { injector?.ungrabDevice() }
            return
        }
        exclusiveFlag = false

        val flushed = heldKeys.flushUps { keyCode ->
            injectKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
        if (flushed > 0) Log.i(tag, "ungrab 前补发 $flushed 个回注键 UP（防卡键）")

        try {
            injector?.ungrabDevice()
            Log.i(tag, "ungrabDevice 已发出")
        } catch (t: Throwable) {
            Log.w(tag, "ungrabDevice IPC failed（进程死亡时 fd 会随进程关闭自动释放）", t)
        }
    }

    // ------------------------------------------------------------ 捕获

    override fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle {
        keyCallback = callback
        val svc = injector ?: run {
            // 之前这里静默返回空 handle：日志里完全看不出「只读捕获根本没起来」
            Log.w(tag, "registerKeyListener: injector==null（UserService 未连接），未启动只读捕获，按键回调不会触发")
            return KeyListenerHandle { }
        }
        val cb = object : IInputInjector.IEventCallback.Stub() {
            override fun onRawEvent(type: Int, code: Int, value: Int) {
                dispatchRawEvent(type, code, value)
            }
        }
        captureCallback = cb
        return try {
            // 已独占时事件由 grab 通道来，不要再起 getevent
            if (!exclusiveFlag) {
                Log.i(tag, "registerKeyListener: 请求 startEventCapture（只读捕获）")
                svc.startEventCapture("", cb)
                Log.i(tag, "registerKeyListener: startEventCapture 已返回")
            }
            KeyListenerHandle {
                keyCallback = null
                captureCallback = null
                runCatching { svc.stopEventCapture() }
            }
        } catch (t: Throwable) {
            Log.w(tag, "registerKeyListener failed", t)
            KeyListenerHandle { }
        }
    }

    /** evdev 数值 → [KeyEvent] → 上层回调。getevent 路径与独占路径共用。 */
    private fun dispatchRawEvent(type: Int, code: Int, value: Int) {
        if (type != LinuxInputCodes.EV_KEY) return
        val keyCode = EvKeyToAndroidKeyCode.map(code)
        if (keyCode == null) {
            Log.d(tag, "captured evCode=$code → 未映射（忽略）")
            return
        }
        val action = if (value == 0) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN
        Log.d(tag, "captured evCode=$code → ${KeyEvent.keyCodeToString(keyCode)} value=$value")
        keyCallback?.invoke(KeyEvent(action, keyCode))
    }

    override fun release() {
        // 先真正 ungrab（内部含卡键补 UP），否则手柄对该用户永久失灵
        stopExclusive()
        keyCallback = null
        captureCallback = null
        runCatching { injector?.stopEventCapture() }
        runCatching { Shizuku.unbindUserService(userServiceArgs(), connection, true) }
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionListener) }
        injector = null
        bound = false
        exclusiveFlag = false
    }

    companion object {
        const val REQUEST_CODE = 0x5A15

        /** 诊断日志 tag（独立于业务 tag，导出日志时一眼能看到 grab 结果）。 */
        private const val DIAG_TAG = "gpm-diag"

        // UserService version 已改绑 BuildConfig.VERSION_CODE（见 userServiceArgs 的 KDoc）：
        // 常量版本号会让 Shizuku 跨升级复用旧 daemon 进程，跑的还是旧代码。

        /** Shizuku 13.x 要求 daemon UserService 必须带进程名后缀（见 [userServiceArgs]）。 */
        private const val PROCESS_NAME_SUFFIX = "gpm"

        /** 授权回调里的 bind 不占主线程（Shizuku 回调在 MAIN_HANDLER 上派发）。 */
        private val bindExecutor: java.util.concurrent.ExecutorService =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "gpm-shizuku-bind").apply { isDaemon = true }
            }
    }
}
