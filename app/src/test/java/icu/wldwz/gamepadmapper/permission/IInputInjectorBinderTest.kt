package icu.wldwz.gamepadmapper.permission

import android.os.IBinder
import android.os.Parcel
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * AIDL 生成代码（`IInputInjector` / `IInputInjector.IEventCallback`）的 Stub/Proxy 往返测试（门禁④）。
 *
 * Shizuku 分支的注入、独占、捕获全部走这层 AIDL。用 [LocalBinder] 把 `transact`
 * 直接转发给本地 Stub.onTransact，在 Robolectric 的真实 Parcel 上跑通整条
 * Proxy → transact → onTransact → 实现类 的路径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IInputInjectorBinderTest {

    private class RecordingStub : IInputInjector.Stub() {
        var keyResult: Boolean = true
        var motionResult: Boolean = true
        var shellResult: String? = "ok"
        var grabCode: Int = 3
        val calls: MutableList<String> = mutableListOf()
        var lastEvent: KeyEvent? = null
        var lastCallback: IInputInjector.IEventCallback? = null

        override fun injectKeyEvent(event: KeyEvent?): Boolean {
            calls.add("key")
            lastEvent = event
            return keyResult
        }

        override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean {
            calls.add("motion:$action:$x:$y")
            return motionResult
        }

        override fun execShell(cmd: String?): String? {
            calls.add("shell:$cmd")
            return shellResult
        }

        override fun startEventCapture(devicePath: String?, callback: IInputInjector.IEventCallback?) {
            calls.add("start:$devicePath")
            lastCallback = callback
        }

        override fun stopEventCapture() {
            calls.add("stop")
        }

        override fun grabDevice(devicePath: String?, callback: IInputInjector.IEventCallback?): Int {
            calls.add("grab:$devicePath")
            lastCallback = callback
            return grabCode
        }

        override fun ungrabDevice() {
            calls.add("ungrab")
        }
    }

    private class RecordingCallback : IInputInjector.IEventCallback.Stub() {
        val events: MutableList<Triple<Int, Int, Int>> = mutableListOf()

        override fun onRawEvent(type: Int, code: Int, value: Int) {
            events.add(Triple(type, code, value))
        }
    }

    @Test
    fun `asInterface returns null for null binder`() {
        assertNull(IInputInjector.Stub.asInterface(null))
        assertNull(IInputInjector.IEventCallback.Stub.asInterface(null))
    }

    @Test
    fun `asInterface returns local stub when binder exposes it`() {
        val stub = RecordingStub()
        val local = IInputInjector.Stub.asInterface(stub)

        assertSame(stub, local)
        assertSame(stub, stub.asBinder())
    }

    @Test
    fun `proxy roundtrip forwards every IInputInjector method`() {
        val stub = RecordingStub()
        val proxy = IInputInjector.Stub.asInterface(LocalBinder(stub))
        assertNotNull(proxy)
        assertTrue(proxy.asBinder() is LocalBinder)

        // injectKeyEvent：Parcel 里读写 KeyEvent（非空 + 空两条路径）
        assertTrue(proxy.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertEquals("key", stub.calls.last())
        assertEquals(KeyEvent.KEYCODE_A, stub.lastEvent!!.keyCode)
        assertEquals(KeyEvent.ACTION_DOWN, stub.lastEvent!!.action)

        stub.keyResult = false
        assertFalse(proxy.injectKeyEvent(null))
        assertNull(stub.lastEvent)

        // injectMotionEvent
        assertTrue(proxy.injectMotionEvent(2, 1.5f, 2.5f))
        assertEquals("motion:2:1.5:2.5", stub.calls.last())

        // execShell：非空 + 空
        assertEquals("ok", proxy.execShell("id"))
        assertEquals("shell:id", stub.calls.last())
        stub.shellResult = null
        assertNull(proxy.execShell("id"))

        // startEventCapture：回调经 writeStrongInterface/readStrongBinder 往返
        val callback = RecordingCallback()
        proxy.startEventCapture("", callback)
        assertEquals("start:", stub.calls.last())
        assertNotNull(stub.lastCallback)
        stub.lastCallback!!.onRawEvent(1, 0x131, 1)
        assertEquals(Triple(1, 0x131, 1), callback.events.single())

        proxy.stopEventCapture()
        assertEquals("stop", stub.calls.last())

        // grabDevice / ungrabDevice
        assertEquals(3, proxy.grabDevice("/dev/input/event1", callback))
        assertEquals("grab:/dev/input/event1", stub.calls.last())
        stub.lastCallback!!.onRawEvent(1, 0x130, 0)
        assertEquals(Triple(1, 0x130, 0), callback.events.last())

        proxy.ungrabDevice()
        assertEquals("ungrab", stub.calls.last())
    }

    @Test
    fun `stub onTransact answers interface descriptor transaction`() {
        val stub = RecordingStub()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(IInputInjector.DESCRIPTOR)
            val handled = stub.onTransact(IBinder.INTERFACE_TRANSACTION, data, reply, 0)

            assertTrue(handled)
            reply.setDataPosition(0)
            assertEquals(IInputInjector.DESCRIPTOR, reply.readString())
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    @Test
    fun `stub onTransact falls back to super for unknown code`() {
        val stub = RecordingStub()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            // 999 落在 [FIRST_CALL_TRANSACTION, LAST_CALL_TRANSACTION] 内，需带合法接口 token
            data.writeInterfaceToken(IInputInjector.DESCRIPTOR)
            data.setDataPosition(0)
            val handled = stub.onTransact(999, data, reply, 0)
            assertFalse(handled)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    @Test
    fun `IInputInjector Default implements safe no-op defaults`() {
        val default = IInputInjector.Default()

        assertFalse(default.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertFalse(default.injectMotionEvent(0, 1f, 2f))
        assertNull(default.execShell("id"))
        default.startEventCapture("", null)
        default.stopEventCapture()
        assertEquals(0, default.grabDevice("/dev/input/event1", null))
        default.ungrabDevice()
        assertNull(default.asBinder())
    }

    @Test
    fun `event callback proxy roundtrip delivers raw events`() {
        val callback = RecordingCallback()
        val local = IInputInjector.IEventCallback.Stub.asInterface(callback)
        assertSame(callback, local)

        val proxy = IInputInjector.IEventCallback.Stub.asInterface(LocalCallbackBinder(callback))
        assertNotNull(proxy)
        assertTrue(proxy.asBinder() is LocalCallbackBinder)

        proxy.onRawEvent(1, 0x131, 1)
        proxy.onRawEvent(3, 0x00, 9)
        assertEquals(Triple(1, 0x131, 1), callback.events[0])
        assertEquals(Triple(3, 0x00, 9), callback.events[1])
        assertSame(callback, callback.asBinder())
    }

    @Test
    fun `event callback stub answers interface descriptor and default is noop`() {
        val callback = RecordingCallback()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(IInputInjector.IEventCallback.DESCRIPTOR)
            val handled = callback.onTransact(IBinder.INTERFACE_TRANSACTION, data, reply, 0)
            assertTrue(handled)
            reply.setDataPosition(0)
            assertEquals(IInputInjector.IEventCallback.DESCRIPTOR, reply.readString())
        } finally {
            data.recycle()
            reply.recycle()
        }

        val default = IInputInjector.IEventCallback.Default()
        default.onRawEvent(1, 2, 3)
        assertNull(default.asBinder())
    }
}
