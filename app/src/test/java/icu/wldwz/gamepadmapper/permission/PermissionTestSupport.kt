package icu.wldwz.gamepadmapper.permission

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.view.KeyEvent
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/**
 * 权限适配层单测共用假件（门禁④）。
 *
 * - [FakeProcess]：宿主没有 `su`，su 分支的成功/超时/输出路径必须靠假进程驱动；
 * - [Reflection]：适配器里为「常驻通道已就绪」「独占已生效」等内部状态提供的反射读写，
 *   只读/写状态，不改生产代码行为；
 * - [LocalBinder] / [DelegatingInjectorStub]：把 IBinder.transact 直接转发给本地
 *   AIDL Stub.onTransact，用 Robolectric 的真实 Parcel 走一遍 Stub/Proxy 往返。
 */
internal class FakeProcess(
    private val stdout: ByteArray = ByteArray(0),
    private val stderr: ByteArray = ByteArray(0),
    private val exit: Int = 0,
    private val waitResult: Boolean = true,
) : Process() {

    var destroyed: Boolean = false
    var forciblyDestroyed: Boolean = false
    var waitForCalls: Int = 0

    override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

    override fun getInputStream(): InputStream = ByteArrayInputStream(stdout)

    override fun getErrorStream(): InputStream = ByteArrayInputStream(stderr)

    override fun waitFor(): Int {
        waitForCalls++
        return exit
    }

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        waitForCalls++
        return waitResult
    }

    override fun exitValue(): Int = exit

    override fun destroy() {
        destroyed = true
    }

    override fun destroyForcibly(): Process {
        forciblyDestroyed = true
        return this
    }

    override fun isAlive(): Boolean = false
}

internal fun fakeProcess(
    stdout: String = "",
    stderr: String = "",
    waitResult: Boolean = true,
): FakeProcess = FakeProcess(
    stdout = stdout.toByteArray(Charsets.UTF_8),
    stderr = stderr.toByteArray(Charsets.UTF_8),
    exit = 0,
    waitResult = waitResult,
)

internal object Reflection {

    fun setField(target: Any, name: String, value: Any?) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    fun getField(target: Any, name: String): Any? {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target)
    }

    fun invokePrivate(target: Any, name: String, vararg args: Any?): Any? {
        val method = target.javaClass.declaredMethods.firstOrNull {
            it.name == name && it.parameterTypes.size == args.size
        } ?: error("no method $name/${args.size} on ${target.javaClass.name}")
        method.isAccessible = true
        return method.invoke(target, *args)
    }
}

/** 把 [IBinder.transact] 直接转发给本地 [IInputInjector.Stub.onTransact]，模拟一次 Binder 往返。 */
internal class LocalBinder(private val stub: IInputInjector.Stub) : IBinder {

    override fun getInterfaceDescriptor(): String = IInputInjector.DESCRIPTOR

    override fun pingBinder(): Boolean = true

    override fun isBinderAlive(): Boolean = true

    override fun queryLocalInterface(descriptor: String): IInterface? = null

    override fun dump(fd: FileDescriptor, args: Array<String>?) = Unit

    override fun dumpAsync(fd: FileDescriptor, args: Array<String>?) = Unit

    override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // Robolectric 的 Parcel 读写共用游标：真实 Binder 会在收发两端重置游标，这里等价模拟。
        data.setDataPosition(0)
        val targetReply = reply ?: Parcel.obtain()
        val handled = stub.onTransact(code, data, targetReply, flags)
        if (reply != null) {
            reply.setDataPosition(0)
        } else {
            targetReply.recycle()
        }
        return handled
    }

    override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = Unit

    override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = true
}

/** 回调 AIDL 的本地 IBinder 桥（oneway：调用方 reply 传 null）。 */
internal class LocalCallbackBinder(private val stub: IInputInjector.IEventCallback.Stub) : IBinder {

    override fun getInterfaceDescriptor(): String = IInputInjector.IEventCallback.DESCRIPTOR

    override fun pingBinder(): Boolean = true

    override fun isBinderAlive(): Boolean = true

    override fun queryLocalInterface(descriptor: String): IInterface? = null

    override fun dump(fd: FileDescriptor, args: Array<String>?) = Unit

    override fun dumpAsync(fd: FileDescriptor, args: Array<String>?) = Unit

    override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        data.setDataPosition(0)
        val targetReply = Parcel.obtain()
        val handled = stub.onTransact(code, data, targetReply, flags)
        targetReply.recycle()
        return handled
    }

    override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = Unit

    override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = true
}

/** 可编程的 [IInputInjector] 假实现（Shizuku 分支测试用，不触碰 AIDL/Binder）。 */
internal class FakeInputInjector : IInputInjector {

    var keyResult: Boolean = true
    var keyThrows: Throwable? = null
    val keyEvents: MutableList<KeyEvent> = mutableListOf()

    var motionResult: Boolean = true
    var motionThrows: Throwable? = null
    var lastMotion: Triple<Int, Float, Float>? = null

    var shellResult: String? = "shell-ok"
    var shellThrows: Throwable? = null

    var grabCode: Int = GrabResult.SUCCESS.code
    var grabThrows: Throwable? = null
    var lastGrabCallback: IInputInjector.IEventCallback? = null
    var lastDevicePath: String? = null

    var startCaptureThrows: Throwable? = null
    val captureStarts: MutableList<Pair<String, IInputInjector.IEventCallback?>> = mutableListOf()

    var stopCaptureThrows: Throwable? = null
    var stopCaptureCalls: Int = 0

    var ungrabThrows: Throwable? = null
    var ungrabCalls: Int = 0

    override fun asBinder(): IBinder? = null

    override fun injectKeyEvent(event: KeyEvent?): Boolean {
        keyThrows?.let { throw it }
        if (event != null) keyEvents.add(event)
        return keyResult
    }

    override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean {
        motionThrows?.let { throw it }
        lastMotion = Triple(action, x, y)
        return motionResult
    }

    override fun execShell(cmd: String?): String? {
        shellThrows?.let { throw it }
        return shellResult
    }

    override fun startEventCapture(devicePath: String?, callback: IInputInjector.IEventCallback?) {
        startCaptureThrows?.let { throw it }
        captureStarts.add(devicePath.orEmpty() to callback)
    }

    override fun stopEventCapture() {
        stopCaptureCalls++
        stopCaptureThrows?.let { throw it }
    }

    override fun grabDevice(devicePath: String?, callback: IInputInjector.IEventCallback?): Int {
        grabThrows?.let { throw it }
        lastDevicePath = devicePath
        lastGrabCallback = callback
        return grabCode
    }

    override fun ungrabDevice() {
        ungrabCalls++
        ungrabThrows?.let { throw it }
    }
}

/** 把 [IInputInjector] 实现包装成 AIDL Stub，供 [LocalBinder] 走真实 onTransact 路径。 */
internal class DelegatingInjectorStub(private val delegate: IInputInjector) : IInputInjector.Stub() {

    override fun injectKeyEvent(event: KeyEvent?): Boolean = delegate.injectKeyEvent(event)

    override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean =
        delegate.injectMotionEvent(action, x, y)

    override fun execShell(cmd: String?): String? = delegate.execShell(cmd)

    override fun startEventCapture(devicePath: String?, callback: IInputInjector.IEventCallback?) =
        delegate.startEventCapture(devicePath, callback)

    override fun stopEventCapture() = delegate.stopEventCapture()

    override fun grabDevice(devicePath: String?, callback: IInputInjector.IEventCallback?): Int =
        delegate.grabDevice(devicePath, callback)

    override fun ungrabDevice() = delegate.ungrabDevice()
}
