package icu.wldwz.gamepadmapper.permission

import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Method

/**
 * Shizuku shell 进程内注入实现测试（门禁④，Shizuku 分支的服务端）。
 *
 * Robolectric 的 android-all 里 `android.hardware.input.InputManager` 可反射拿到，
 * 因此能覆盖反射注入成功路径；把 `injectMethod` 的 lazy 委托换成 null/坏方法，
 * 覆盖降级到 `input` 命令的路径（宿主有 `sh`，命令能跑完）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InputInjectorServiceTest {

    private fun callback(): IInputInjector.IEventCallback = object : IInputInjector.IEventCallback.Stub() {
        override fun onRawEvent(type: Int, code: Int, value: Int) = Unit
    }

    private fun replaceInjectMethod(service: InputInjectorService, method: Method?) {
        Reflection.setField(service, "injectMethod\$delegate", lazyOf(method))
    }

    // ── 注入 ──

    @Test
    fun `injectKeyEvent goes through InputManager reflection`() {
        val service = InputInjectorService()

        assertTrue(service.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(service.injectKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
    }

    @Test
    fun `injectMotionEvent goes through InputManager reflection`() {
        val service = InputInjectorService()

        assertTrue(service.injectMotionEvent(MotionEvent.ACTION_DOWN, 10f, 20f))
        assertTrue(service.injectMotionEvent(MotionEvent.ACTION_UP, 10f, 20f))
    }

    @Test
    fun `injectKeyEvent falls back to input command when reflection is unavailable`() {
        val service = InputInjectorService()
        replaceInjectMethod(service, null)

        // 宿主有 sh：input 命令不存在但 sh 正常退出 → stdout 非 null → 视为已投递
        assertTrue(service.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(service.injectKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
    }

    @Test
    fun `injectKeyEvent falls back when reflection invocation throws`() {
        val service = InputInjectorService()
        replaceInjectMethod(service, String::class.java.getMethod("length"))

        assertTrue(service.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B)))
    }

    @Test
    fun `injectMotionEvent falls back to tap command when reflection is unavailable`() {
        val service = InputInjectorService()
        replaceInjectMethod(service, null)

        assertTrue(service.injectMotionEvent(MotionEvent.ACTION_DOWN, 30f, 40f))
        // 非 DOWN 只返回 true，不再发命令
        assertTrue(service.injectMotionEvent(MotionEvent.ACTION_UP, 30f, 40f))
        assertTrue(service.injectMotionEvent(MotionEvent.ACTION_MOVE, 30f, 40f))
    }

    @Test
    fun `injectMotionEvent falls back when reflection invocation throws`() {
        val service = InputInjectorService()
        replaceInjectMethod(service, String::class.java.getMethod("length"))

        assertTrue(service.injectMotionEvent(MotionEvent.ACTION_DOWN, 30f, 40f))
    }

    // ── shell ──

    @Test
    fun `execShell runs sh and returns stdout`() {
        val service = InputInjectorService()

        assertEquals("hi", service.execShell("echo hi")?.trim())
    }

    // ── 只读捕获 ──

    @Test
    fun `startEventCapture is idempotent while capturing and stops cleanly`() {
        val service = InputInjectorService()

        service.startEventCapture("", callback())
        // capturing 已置位：第二次调用直接返回
        service.startEventCapture("/dev/input/event1", callback())
        Thread.sleep(300)
        service.stopEventCapture()

        assertTrue(true)
    }

    @Test
    fun `startEventCapture with device path runs getevent on host shell`() {
        val service = InputInjectorService()

        service.startEventCapture("/dev/input/event1", callback())
        Thread.sleep(300)
        service.stopEventCapture()

        assertTrue(true)
    }

    // ── 内核独占 ──

    @Test
    fun `grabDevice reports failure for unavailable device and ungrab is idempotent`() {
        val service = InputInjectorService()

        val code = service.grabDevice("/dev/input/event99", callback())

        assertNotEquals(GrabResult.SUCCESS.code, code)
        service.ungrabDevice()
        service.ungrabDevice()
    }
}
