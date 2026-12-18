package icu.wldwz.gamepadmapper.permission

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Shizuku 档位测试（门禁④，Shizuku 分支）。
 *
 * Robolectric 里没有 Shizuku binder（`pingBinder()` 恒为 false），因此：
 * - 用 [FakeInputInjector] 通过反射装入 `injector` 字段，覆盖注入/独占/捕获/释放的完整状态机；
 * - 用 [LocalBinder] + [DelegatingInjectorStub] 走一遍真实 AIDL Proxy → Stub 往返，
 *   覆盖 `ServiceConnection.onServiceConnected` 拿到 binder 的路径；
 * - 授权回调 `permissionListener` 直接触发 granted / denied / 请求码不匹配三分支。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShizukuAdapterTest {

    private lateinit var context: Context
    private lateinit var adapter: ShizukuAdapter
    private val permissionResults = CopyOnWriteArrayList<Boolean>()
    private val permissionLatch = CountDownLatch(2)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        adapter = ShizukuAdapter(context) { granted ->
            permissionResults.add(granted)
            permissionLatch.countDown()
        }
    }

    @After
    fun tearDown() {
        runCatching { adapter.release() }
    }

    // ── 基础 ──

    @Test
    fun `Shizuku 分支 - tier is SHIZUKU and unavailable without injector`() {
        assertEquals(PermissionTier.SHIZUKU, adapter.tier)
        assertFalse(adapter.exclusiveActive)
        assertFalse(adapter.isAvailable())
    }

    @Test
    fun `Shizuku 分支 - isAvailable requires injector bound and alive binder`() {
        Reflection.setField(adapter, "injector", FakeInputInjector())
        assertFalse("未 bound 时不可用", adapter.isAvailable())

        Reflection.setField(adapter, "bound", true)
        // Robolectric 无 Shizuku binder → pingBinder()=false
        assertFalse(adapter.isAvailable())

        Reflection.setField(adapter, "injector", null)
        assertFalse(adapter.isAvailable())
    }

    @Test
    fun `Shizuku 分支 - requestAndBind returns false when binder not alive`() {
        assertFalse(adapter.requestAndBind(50))
    }

    // ── 注入转发 ──

    @Test
    fun `Shizuku 分支 - injectKeyEvent returns false without injector`() {
        assertFalse(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
    }

    @Test
    fun `Shizuku 分支 - injectKeyEvent forwards to injector and handles ipc failure`() {
        val fake = FakeInputInjector()
        Reflection.setField(adapter, "injector", fake)

        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertEquals(1, fake.keyEvents.size)
        assertEquals(KeyEvent.KEYCODE_A, fake.keyEvents[0].keyCode)

        fake.keyResult = false
        assertFalse(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))

        fake.keyThrows = IllegalStateException("binder dead")
        assertFalse(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B)))
    }

    @Test
    fun `Shizuku 分支 - injectMotionEvent returns false without injector and forwards otherwise`() {
        assertFalse(adapter.injectMotionEvent(MotionEvent.ACTION_DOWN, 1f, 2f))

        val fake = FakeInputInjector()
        Reflection.setField(adapter, "injector", fake)
        assertTrue(adapter.injectMotionEvent(MotionEvent.ACTION_DOWN, 3f, 4f))
        assertEquals(Triple(MotionEvent.ACTION_DOWN, 3f, 4f), fake.lastMotion)

        fake.motionResult = false
        assertFalse(adapter.injectMotionEvent(MotionEvent.ACTION_UP, 3f, 4f))

        fake.motionThrows = IllegalStateException("binder dead")
        assertFalse(adapter.injectMotionEvent(MotionEvent.ACTION_UP, 3f, 4f))
    }

    @Test
    fun `Shizuku 分支 - execShell returns null without injector and forwards otherwise`() {
        assertNull(adapter.execShell("id"))

        val fake = FakeInputInjector()
        Reflection.setField(adapter, "injector", fake)
        assertEquals("shell-ok", adapter.execShell("id"))

        fake.shellResult = null
        assertNull(adapter.execShell("id"))

        fake.shellThrows = IllegalStateException("binder dead")
        assertNull(adapter.execShell("id"))
    }

    // ── 独占 ──

    @Test
    fun `Shizuku 分支 - startExclusive fails without injector`() {
        assertEquals(GrabResult.FAILED, adapter.startExclusive("/dev/input/event1"))
        assertFalse(adapter.exclusiveActive)
    }

    @Test
    fun `Shizuku 分支 - startExclusive is idempotent when already exclusive`() {
        Reflection.setField(adapter, "exclusiveFlag", true)
        assertEquals(GrabResult.SUCCESS, adapter.startExclusive("/dev/input/event1"))
        assertTrue(adapter.exclusiveActive)
    }

    @Test
    fun `Shizuku 分支 - startExclusive forwards grabDevice and maps result code`() {
        val fake = FakeInputInjector()
        Reflection.setField(adapter, "injector", fake)

        assertEquals(GrabResult.SUCCESS, adapter.startExclusive("/dev/input/event5"))
        assertTrue(adapter.exclusiveActive)
        assertEquals("/dev/input/event5", fake.lastDevicePath)
        assertNotNull("grab 必须注册事件回调", fake.lastGrabCallback)

        Reflection.setField(adapter, "exclusiveFlag", false)
        fake.grabCode = GrabResult.BUSY.code
        assertEquals(GrabResult.BUSY, adapter.startExclusive("/dev/input/event5"))
        assertFalse(adapter.exclusiveActive)

        fake.grabCode = GrabResult.NO_PERMISSION.code
        assertEquals(GrabResult.NO_PERMISSION, adapter.startExclusive("/dev/input/event5"))

        fake.grabThrows = IllegalStateException("ipc died")
        assertEquals(GrabResult.FAILED, adapter.startExclusive("/dev/input/event5"))
    }

    @Test
    fun `Shizuku 分支 - stopExclusive without grab still sends ungrab`() {
        val fake = FakeInputInjector()
        Reflection.setField(adapter, "injector", fake)

        adapter.stopExclusive()

        assertEquals(1, fake.ungrabCalls)
        assertFalse(adapter.exclusiveActive)
    }

    @Test
    fun `Shizuku 分支 - stopExclusive flushes held keys then ungrabs`() {
        val fake = FakeInputInjector()
        Reflection.setField(adapter, "injector", fake)
        Reflection.setField(adapter, "exclusiveFlag", true)

        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A)))
        assertEquals(1, fake.keyEvents.size)

        adapter.stopExclusive()

        assertFalse(adapter.exclusiveActive)
        assertEquals(2, fake.keyEvents.size)
        assertEquals(KeyEvent.ACTION_UP, fake.keyEvents[1].action)
        assertEquals(KeyEvent.KEYCODE_BUTTON_A, fake.keyEvents[1].keyCode)
        assertEquals(1, fake.ungrabCalls)
    }

    @Test
    fun `Shizuku 分支 - stopExclusive swallows ungrab ipc failure`() {
        val fake = FakeInputInjector()
        fake.ungrabThrows = IllegalStateException("ipc died")
        Reflection.setField(adapter, "injector", fake)
        Reflection.setField(adapter, "exclusiveFlag", true)

        adapter.stopExclusive()

        assertFalse(adapter.exclusiveActive)
        assertEquals(1, fake.ungrabCalls)
    }

    // ── 捕获 / 事件分发 ──

    @Test
    fun `Shizuku 分支 - registerKeyListener without injector returns no-op handle`() {
        val handle = adapter.registerKeyListener { }
        assertNotNull(handle)
        handle.unregister()
    }

    @Test
    fun `Shizuku 分支 - registerKeyListener starts capture and dispatches raw events`() {
        val fake = FakeInputInjector()
        Reflection.setField(adapter, "injector", fake)
        val received = mutableListOf<KeyEvent>()

        val handle = adapter.registerKeyListener { received.add(it) }
        assertEquals(1, fake.captureStarts.size)
        assertEquals("", fake.captureStarts[0].first)
        val callback = fake.captureStarts[0].second
        assertNotNull(callback)

        callback!!.onRawEvent(LinuxInputCodes.EV_KEY, 0x131, 1)
        callback.onRawEvent(LinuxInputCodes.EV_KEY, 0x777, 1) // 未映射
        callback.onRawEvent(LinuxInputCodes.EV_SYN, 0x00, 0) // 非 EV_KEY
        callback.onRawEvent(LinuxInputCodes.EV_KEY, 0x130, 0)

        assertEquals(2, received.size)
        assertEquals(KeyEvent.KEYCODE_BUTTON_B, received[0].keyCode)
        assertEquals(KeyEvent.ACTION_DOWN, received[0].action)
        assertEquals(KeyEvent.KEYCODE_BUTTON_A, received[1].keyCode)
        assertEquals(KeyEvent.ACTION_UP, received[1].action)

        handle.unregister()
        assertEquals(1, fake.stopCaptureCalls)
        assertNull(Reflection.getField(adapter, "keyCallback"))
    }

    @Test
    fun `Shizuku 分支 - registerKeyListener skips capture start while exclusive`() {
        val fake = FakeInputInjector()
        Reflection.setField(adapter, "injector", fake)
        Reflection.setField(adapter, "exclusiveFlag", true)

        val handle = adapter.registerKeyListener { }
        assertTrue("独占期间不应再起 getevent", fake.captureStarts.isEmpty())
        handle.unregister()
        assertEquals(1, fake.stopCaptureCalls)
    }

    @Test
    fun `Shizuku 分支 - registerKeyListener returns no-op handle when capture start throws`() {
        val fake = FakeInputInjector()
        fake.startCaptureThrows = IllegalStateException("ipc died")
        Reflection.setField(adapter, "injector", fake)

        val handle = adapter.registerKeyListener { }
        handle.unregister()
        assertEquals(0, fake.stopCaptureCalls)
    }

    @Test
    fun `Shizuku 分支 - grab callback dispatches raw events to key listener`() {
        val fake = FakeInputInjector()
        Reflection.setField(adapter, "injector", fake)
        val received = mutableListOf<KeyEvent>()
        adapter.registerKeyListener { received.add(it) }

        assertEquals(GrabResult.SUCCESS, adapter.startExclusive("/dev/input/event5"))
        val grabCallback = fake.lastGrabCallback
        assertNotNull(grabCallback)

        grabCallback!!.onRawEvent(LinuxInputCodes.EV_KEY, 0x134, 1)
        assertEquals(1, received.size)
        assertEquals(KeyEvent.KEYCODE_BUTTON_X, received[0].keyCode)
    }

    // ── 释放 ──

    @Test
    fun `Shizuku 分支 - release stops capture unbinds and clears state`() {
        val fake = FakeInputInjector()
        Reflection.setField(adapter, "injector", fake)
        Reflection.setField(adapter, "bound", true)
        Reflection.setField(adapter, "exclusiveFlag", true)
        Reflection.setField(adapter, "captureCallback", null)

        adapter.release()

        assertEquals(1, fake.ungrabCalls)
        assertEquals(1, fake.stopCaptureCalls)
        assertNull(Reflection.getField(adapter, "injector"))
        assertFalse(Reflection.getField(adapter, "bound") as Boolean)
        assertFalse(Reflection.getField(adapter, "exclusiveFlag") as Boolean)
    }

    @Test
    fun `Shizuku 分支 - release without injector is safe`() {
        adapter.release()
        assertNull(Reflection.getField(adapter, "injector"))
    }

    // ── ServiceConnection / 授权回调 ──

    @Test
    fun `Shizuku 分支 - service connection binds proxy injector and disconnects cleanly`() {
        val delegate = FakeInputInjector()
        val binder = LocalBinder(DelegatingInjectorStub(delegate))
        val connection = Reflection.getField(adapter, "connection") as ServiceConnection

        connection.onServiceConnected(ComponentName("icu.wldwz.gamepadmapper", "Svc"), binder)

        assertTrue(Reflection.getField(adapter, "bound") as Boolean)
        val injector = Reflection.getField(adapter, "injector")
        assertNotNull(injector)
        // Proxy → transact → Stub.onTransact → delegate 的完整 AIDL 往返
        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertEquals(1, delegate.keyEvents.size)
        assertTrue(adapter.execShell("id") == "shell-ok")
        assertTrue(adapter.injectMotionEvent(MotionEvent.ACTION_DOWN, 1f, 2f))

        connection.onServiceDisconnected(null)
        assertFalse(Reflection.getField(adapter, "bound") as Boolean)
        assertNull(Reflection.getField(adapter, "injector"))
        assertFalse(adapter.exclusiveActive)
    }

    @Test
    fun `Shizuku 分支 - service connection with null binder keeps bound but no injector`() {
        val connection = Reflection.getField(adapter, "connection") as ServiceConnection

        connection.onServiceConnected(null, null)

        assertTrue(Reflection.getField(adapter, "bound") as Boolean)
        assertNull(Reflection.getField(adapter, "injector"))
    }

    @Test
    fun `Shizuku 分支 - permission listener handles granted denied and foreign request codes`() {
        val fake = FakeInputInjector()
        Reflection.setField(adapter, "injector", fake)
        Reflection.setField(adapter, "bound", true)
        val listener = Reflection.getField(adapter, "permissionListener") as Shizuku.OnRequestPermissionResultListener

        // 非本模块请求码：忽略
        listener.onRequestPermissionResult(0, PackageManager.PERMISSION_GRANTED)
        assertTrue(permissionResults.isEmpty())

        // 拒绝：同步回调 false
        listener.onRequestPermissionResult(ShizukuAdapter.REQUEST_CODE, PackageManager.PERMISSION_DENIED)
        assertEquals(listOf(false), permissionResults.toList())

        // 允许：后台线程 bindService（已 bound → 直接成功）后回调 true
        listener.onRequestPermissionResult(ShizukuAdapter.REQUEST_CODE, PackageManager.PERMISSION_GRANTED)
        assertTrue(permissionLatch.await(3, TimeUnit.SECONDS))
        assertEquals(listOf(false, true), permissionResults.toList())
    }
}
